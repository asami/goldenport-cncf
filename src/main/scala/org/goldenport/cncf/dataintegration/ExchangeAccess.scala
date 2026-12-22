package org.goldenport.cncf.dataintegration

import io.circe.Json
import org.goldenport.cncf.config.OperationMode
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.record.Record
import org.goldenport.cncf.operation.CmlOperationDefinition
import org.goldenport.cncf.importer.ExchangeRecordMapping
import org.goldenport.cncf.security.{OperationAuthorization, SecuritySubject}
import scala.util.control.NonFatal
import java.util.concurrent.{ExecutorService, TimeUnit, TimeoutException}

/** Provider-owned boundary for exchange reads. Bindings and continuation lookup must
  * be supplied by the hosting component, never decoded from a request.
  */
private[cncf] object ExchangeAccess {
  import ExchangeDescriptor.*

  final case class Request(contract: String, version: Int, operation: String,
    fields: Set[(String, String)], continuation: Option[String] = None)
  final case class Scope(provider: String, contract: String, version: Int,
    operation: String, subject: String, tenant: String, source: String,
    fields: Set[(String, String)], policyRevision: String)
  final case class Continuation(scope: Scope, position: String)
  final case class Budget(maxRows: Int, maxNanos: Long)
  final case class Result(schema: Record, openApi: Json, mcp: Json, rows: Vector[Json], scanLimitReached: Boolean)
  case object Denied

  /** The host supplies a managed executor and a cooperative provider cursor. The
    * cursor must honor interruption and its deadline, including during open and
    * close. Cancellation requests interruption; it cannot stop uncooperative code.
    * Each next call examines at most one provider row and None means exhaustion.
    */
  trait Cursor extends AutoCloseable {
    def next(): Option[Json]
  }
  final case class ManagedRead(executor: ExecutorService,
    open: (OperationBinding, Option[String], Long) => Cursor)

  /** All functions here are trusted provider inputs, evaluated anew per call. */
  final case class Provider(
    descriptor: Descriptor,
    source: String,
    tenantFor: SecuritySubject => Option[String],
    operations: Vector[(String, CmlOperationDefinition)],
    policyRevision: () => String,
    permitOperation: (SecuritySubject, OperationBinding) => Boolean,
    permitField: (SecuritySubject, Shape, Field) => Boolean,
    permitTenantRow: (SecuritySubject, Json) => Boolean,
    permitProviderRow: (SecuritySubject, Json) => Boolean,
    lookup: String => Option[Continuation],
    read: Option[ManagedRead],
    budget: Budget,
    nanoTime: () => Long = () => System.nanoTime()
  )

  def read(provider: Option[Provider], request: Request)(using ctx: ExecutionContext): Either[Denied.type, Result] =
    readInMode(provider, request, ctx.operationMode)

  def readInMode(provider: Option[Provider], request: Request, mode: OperationMode)
    (using ctx: ExecutionContext): Either[Denied.type, Result] =
    try provider.toRight(Denied).flatMap(p => _read(p, request, mode))
    catch { case NonFatal(_) => Left(Denied) }

  private def _read(p: Provider, request: Request, mode: OperationMode)(using ctx: ExecutionContext): Either[Denied.type, Result] = {
    val start = p.nanoTime()
    val wallStart = System.nanoTime()
    val d = p.descriptor
    val subject = SecuritySubject.current
    val tenant = p.tenantFor(subject).filter(_.trim.nonEmpty).getOrElse(return Left(Denied))
    val candidates = d.operations.filter(x => x.identity == request.operation && x.direction == Direction.Output)
    val bindings = candidates.flatMap { b =>
      p.operations.collect { case (service, x) if service == b.service &&
        (x.name == b.operation || x.name == s"${b.service}.${b.operation}") => b -> x }
    }
    if (!subject.isAuthenticated || p.source.trim.isEmpty ||
        request.contract != d.identity || request.version != d.schemaVersion || bindings.size != 1 ||
        !subject.hasServiceGrant(Some(p.source), Some(d.provider.name)) ||
        p.budget.maxRows <= 0 || p.budget.maxNanos <= 0) return Left(Denied)
    val revision = p.policyRevision()
    if (revision.trim.isEmpty) return Left(Denied)
    val (binding, operation) = bindings.head
    val rule = operation.operationAuthorization.getOrElse(return Left(Denied))
    if (OperationAuthorization.authorizeInMode("exchange", rule, mode).toOption.isEmpty ||
        !p.permitOperation(subject, binding)) return Left(Denied)
    val scope = Scope(d.provider.name, d.identity, d.schemaVersion, binding.identity,
      subject.subjectId, tenant, p.source, request.fields, revision)
    val position = request.continuation match {
      case None => None
      case Some(token) =>
        val state = p.lookup(token).getOrElse(return Left(Denied))
        if (state.scope != scope) return Left(Denied)
        Some(state.position)
    }
    val shapeMap = d.shapes.map(x => x.name -> x).toMap
    val selected = scala.collection.mutable.Map.empty[String, Shape]
    def restrict(name: String, visiting: Set[String]): Boolean = {
      if (visiting(name)) return false
      val shape = shapeMap.getOrElse(name, return false)
      val fields = shape.fields.filter(f => request.fields((name, f.identity)) && p.permitField(subject, shape, f))
      if (shape.key.exists(k => !fields.exists(_.identity == k))) return false
      if (fields.exists(f => f.valueType match {
        case ValueType.ObjectValue(n) => !restrict(n, visiting + name)
        case _ => false
      })) return false
      selected.update(name, shape.copy(fields = fields))
      true
    }
    if (!restrict(binding.shape, Set.empty)) return Left(Denied)
    val admittedFields = selected.valuesIterator.flatMap(s => s.fields.map(f => (s.name, f.identity))).toSet
    if (admittedFields != request.fields) return Left(Denied)
    val restricted = new Descriptor(d.provider, d.identity, d.schemaVersion, d.subject, d.tenantScope,
      d.sourceIdentity, d.sourceProvenance, Vector(binding), d.shapes.filter(s => selected.contains(s.name)).map(s => selected(s.name)))
    def tagged(value: Json, names: Set[String]): Option[Json] = value.asObject.flatMap { obj =>
      if (obj.keys.toSet != names || obj.values.exists(x => x.isObject || x.isArray || x.isNull)) None
      else Some(value)
    }
    def project(name: String, value: Json): Option[Json] = value.asObject.flatMap { obj =>
      val shape = selected(name)
      val out = Vector.newBuilder[(String, Json)]
      val ok = shape.fields.forall { field =>
        obj(field.name) match {
          case None => !field.required
          case Some(v) =>
            def scalar(item: Json): Option[Json] = field.valueType match {
              case ValueType.ObjectValue(n) => project(n, item)
              case ValueType.Money => tagged(item, Set("amount", "currency"))
              case ValueType.Quantity => tagged(item, Set("amount", "unit"))
              case ValueType.Code(_) => tagged(item, Set("code", "system"))
              case ValueType.Reference(_) => tagged(item, Set("id", "target"))
              case _ => if (item.isObject || item.isArray || item.isNull) None else Some(item)
            }
            val projected = field.cardinality match {
              case Cardinality.Ordered(min, max) => v.asArray.flatMap { xs =>
                val mapped = xs.map(scalar)
                if (xs.size >= min && max.forall(xs.size <= _) && mapped.forall(_.isDefined))
                  Some(Json.arr(mapped.flatten*)) else None
              }
              case _ => scalar(v)
            }
            projected match { case Some(x) => out += field.name -> x; true; case None => false }
        }
      }
      if (ok) Some(Json.obj(out.result()*)) else None
    }
    val managed = p.read.getOrElse(return Left(Denied))
    def remaining: Long = p.budget.maxNanos - (System.nanoTime() - wallStart)
    val available = remaining
    if (available <= 0 || p.nanoTime() - start >= p.budget.maxNanos) return Left(Denied)
    // Monotonic timestamps may wrap; compare deadline and current time by subtraction.
    val deadline = wallStart + p.budget.maxNanos
    val task = managed.executor.submit(new java.util.concurrent.Callable[(Vector[Json], Boolean)] {
      def call(): (Vector[Json], Boolean) = {
        if (remaining <= 0 || Thread.currentThread().isInterrupted) throw new InterruptedException()
        val cursor = managed.open(binding, position, deadline)
        try {
          val rows = Vector.newBuilder[Json]
          var scanned = 0
          var done = false
          while (!done && scanned < p.budget.maxRows) {
            if (remaining <= 0 || Thread.currentThread().isInterrupted) throw new InterruptedException()
            cursor.next() match {
              case Some(row) => rows += row; scanned += 1
              case None => done = true
            }
          }
          (rows.result(), !done && scanned == p.budget.maxRows)
        } finally cursor.close()
      }
    })
    val (rows, scanLimitReached) = try {
      val left = remaining
      if (left <= 0) throw new TimeoutException()
      task.get(left, TimeUnit.NANOSECONDS)
    } catch {
      case _: InterruptedException => task.cancel(true); Thread.currentThread().interrupt(); return Left(Denied)
      case NonFatal(_) => task.cancel(true); return Left(Denied)
    }
    if (remaining <= 0 || p.nanoTime() - start >= p.budget.maxNanos) return Left(Denied)
    val visible = rows.filter(row => p.permitTenantRow(subject, row) && p.permitProviderRow(subject, row)).map(row => project(binding.shape, row))
    if (visible.exists(_.forall(row => !ExchangeRecordMapping.importRecord(restricted, binding.identity, row).isSuccess)))
      return Left(Denied)
    val schema = ExchangeSchemaProjection.schema(restricted)
    val openApi = ExchangeSchemaProjection.openApi(restricted)
    val mcp = ExchangeSchemaProjection.mcp(restricted)
    val currentRevision = p.policyRevision()
    val currentTenant = p.tenantFor(subject)
    if (visible.exists(_.isEmpty) || currentRevision != revision || currentTenant != Some(tenant) ||
        remaining <= 0 || p.nanoTime() - start >= p.budget.maxNanos) Left(Denied)
    else Right(Result(schema, openApi, mcp, visible.flatten, scanLimitReached))
  }
}
