package org.goldenport.cncf.dataintegration

import java.nio.charset.StandardCharsets.UTF_8
import java.security.SecureRandom
import java.util.concurrent.{Callable, ExecutorService, TimeUnit}
import scala.util.control.NonFatal
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.{ComponentDataStore, DataStore}
import org.goldenport.cncf.entity.EntityPersistent
import org.goldenport.cncf.importer.ExchangeRecordMapping
import org.goldenport.cncf.operation.CmlOperationDefinition
import org.goldenport.cncf.security.{OperationAuthorization, OperationAuthorizationProvider, SecuritySubject}
import org.goldenport.record.{Field as RecordField, Record}
import org.simplemodeling.model.datatype.{EntityId, EntityRevision}

/** Component-owned, bounded materialized cuts. Handles and positions carry no
  * authority: every disclosure rechecks caller policy and current ownership. */
object DataProductSnapshot {
  import ExchangeDescriptor.*

  final case class Request(product: String, version: Int, fields: Set[(String, String)],
    filter: Map[String, String], pageSize: Int, asOf: Option[String] = None)
  final case class Fact(key: Vector[String], value: Json)
  final case class SnapshotFact(value: Json, sourceRevision: Long)
  final case class Page(schema: Record, facts: Vector[SnapshotFact], next: Option[String],
    boundary: String, complete: Boolean)
  final case class Budget(maxRows: Int, maxFacts: Int, maxBytes: Long, maxNanos: Long,
    maxSnapshots: Int, lifetimeNanos: Long)
  final case class Policy(tenant: SecuritySubject => Option[String], revision: () => String,
    operation: (SecuritySubject, OperationBinding) => Boolean,
    field: (SecuritySubject, Shape, Field) => Boolean,
    evidence: Record => Consequence[Json], row: (SecuritySubject, String, Json) => Boolean)
  final case class Operation(service: String, definition: CmlOperationDefinition)

  private final case class Scope(subject: SecuritySubject, tenant: String, revision: String,
    request: Request, descriptor: Descriptor, binding: OperationBinding)
  private final case class CapturedFact(key: Vector[String], value: Json, revision: Long)
  private final case class Entry(evidence: Json, facts: Vector[CapturedFact])
  private final case class State(scope: Scope, schema: Record, entries: Vector[Entry],
    facts: Vector[CapturedFact], resource: AnyRef, owner: String, store: String, epoch: String,
    sequence: Long, created: Long, lifetime: Long, boundary: String, tokens: Vector[String])

  private final class Provider(val component: Component, val descriptor: Descriptor, val source: String,
    val root: DataStore.CollectionId, val operation: Operation, val policy: Policy, val budget: Budget,
    val executor: ExecutorService,
    val project: (Record, EntityRevision, Set[(String, String)]) => Consequence[Vector[Fact]],
    val units: Map[String, String]) {
    val random = new SecureRandom()
    var states = Map.empty[String, State]
    var boundaries = Map.empty[String, State]
    def token(): String = { val b = new Array[Byte](32); random.nextBytes(b); java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(b) }
    def cleanup(now: Long): Unit = {
      def alive(s: State) = now - s.created < s.lifetime
      states = states.filter((_, s) => alive(s)); boundaries = boundaries.filter((_, s) => alive(s))
    }
  }
  final class Handle private[DataProductSnapshot] (private[DataProductSnapshot] val provider: Provider)
  trait Owner { self: Component =>
    protected final def data_product_snapshot_provider(descriptor: Descriptor, source: String,
      root: DataStore.CollectionId, operation: Operation, policy: Policy, budget: Budget,
      executor: ExecutorService,
      project: (Record, EntityRevision, Set[(String, String)]) => Consequence[Vector[Fact]]): Handle =
      new Handle(new Provider(this, descriptor, source, root, operation, policy, budget, executor, project, Map.empty))

    /** Bind the exact descriptor and unit semantics returned by CAR model derivation. */
    protected final def data_product_snapshot_provider_with_units(derived: DefaultLineProduct.Derived, source: String,
      root: DataStore.CollectionId, operation: Operation, policy: Policy, budget: Budget,
      executor: ExecutorService,
      project: (Record, EntityRevision, Set[(String, String)]) => Consequence[Vector[Fact]]): Handle =
      new Handle(new Provider(this, derived.descriptor, source, root, operation, policy, budget, executor, project, derived.units))
  }
  private def denied[A]: Consequence[A] = Consequence.operationInvalid("data-product.snapshot", "Data Product snapshot unavailable")
  private def opaque[A](f: => Consequence[A]): Consequence[A] =
    try f match { case s: Consequence.Success[A] => s; case _ => denied } catch { case NonFatal(_) => denied }
  private def valid(s: String): Boolean = s != null && s.nonEmpty && s == s.trim && s.length <= 512
  private def bound(p: Provider)(using ctx: ExecutionContext): Boolean = {
    @annotation.tailrec def owner(s: org.goldenport.cncf.context.ScopeContext): Option[Component] = s match {
      case c: Component.Context => Some(c.component)
      case _ => s.parent match { case Some(x) => owner(x); case _ => None }
    }
    ctx != null && owner(ctx.cncfCore.scope).exists(_ eq p.component)
  }
  private def scope(p: Provider, request: Request)(using ctx: ExecutionContext): Consequence[(Scope, Record)] = {
    if (p == null || p.component == null || p.descriptor == null || p.root == null || p.operation == null ||
        p.operation.definition == null || p.policy == null || p.budget == null || p.executor == null || p.project == null ||
        request == null || request.fields == null || request.filter == null || request.asOf == null || request.asOf.nonEmpty ||
        request.pageSize <= 0 || request.pageSize > 1000 || p.budget.maxRows <= 0 || p.budget.maxRows > 100000 ||
        p.budget.maxFacts <= 0 || p.budget.maxFacts > 100000 || p.budget.maxBytes <= 0 || p.budget.maxBytes > 67108864L ||
        p.budget.maxNanos <= 0 || p.budget.maxNanos > TimeUnit.MINUTES.toNanos(1) ||
        p.budget.maxSnapshots <= 0 || p.budget.maxSnapshots > 1024 || p.budget.lifetimeNanos <= 0 ||
        p.budget.lifetimeNanos > TimeUnit.HOURS.toNanos(1) || !valid(p.source) || !bound(p) ||
        p.descriptor.provider != p.component.core.instanceId.componentId || request.version != p.descriptor.schemaVersion)
      return denied
    val subject = SecuritySubject.current
    val tenant = p.policy.tenant(subject).filter(valid).getOrElse(return denied)
    val policyRevision = p.policy.revision()
    val bindings = p.descriptor.operations.filter(x => x.identity == request.product && x.role == Role.DataProduct && x.direction == Direction.Output)
    if (!subject.isAuthenticated || !valid(subject.subjectId) || !valid(policyRevision) || bindings.size != 1 ||
        !subject.hasServiceGrant(Some(p.source), Some(p.descriptor.provider.name))) return denied
    val binding = bindings.head
    val op = p.operation
    if (op.service != binding.service || op.definition.kind != "QUERY" ||
        op.definition.name != s"${binding.service}.${binding.operation}" || !p.policy.operation(subject, binding) ||
        p.component.operationDefinitions.count(_ == op.definition) != 1) return denied
    val services = p.component.protocol.services.services.filter(_.name == op.service)
    val routes = services.flatMap(_.operations.operations.toVector).filter(x => x.name == binding.operation || x.name == op.definition.name)
    if (services.size != 1 || routes.size != 1 || op.definition.operationAuthorization.isEmpty ||
        OperationAuthorization.authorize("snapshot", op.definition.operationAuthorization.get).toOption.isEmpty) return denied
    routes.head match {
      case r: OperationAuthorizationProvider =>
        val mode = p.component.subsystem.flatMap(_.runtimeOperationSecurityPolicyC.toOption).getOrElse(return denied)
        if (OperationAuthorization.authorizeInMode("snapshot", r.operationAuthorization(mode), mode.operationMode).toOption.isEmpty) return denied
      case _ => ()
    }
    val shapes = p.descriptor.shapes.map(s => s.name -> s).toMap
    val selected = scala.collection.mutable.Map.empty[String, Shape]
    def select(name: String, seen: Set[String]): Boolean = {
      if (seen(name)) return false
      val shape = shapes.getOrElse(name, return false)
      val fields = shape.fields.filter(f => request.fields((name, f.identity)) && p.policy.field(subject, shape, f))
      if (shape.key.exists(k => !fields.exists(_.identity == k))) return false
      if (fields.exists(f => f.valueType match { case ValueType.ObjectValue(n) => !select(n, seen + name); case _ => false })) return false
      selected.update(name, shape.copy(fields = fields)); true
    }
    if (!select(binding.shape, Set.empty) || selected.valuesIterator.flatMap(s => s.fields.map(f => (s.name, f.identity))).toSet != request.fields)
      return denied
    val restricted = new Descriptor(p.descriptor.provider, p.descriptor.identity, p.descriptor.schemaVersion,
      p.descriptor.subject, p.descriptor.tenantScope, p.descriptor.sourceIdentity, p.descriptor.sourceProvenance,
      Vector(binding), p.descriptor.shapes.filter(s => selected.contains(s.name)).map(s => selected(s.name)))
    val rootFields = selected(binding.shape).fields.map(_.name).toSet
    if (!request.filter.forall((k, v) => rootFields(k) && valid(v))) return denied
    // Reuse the exchange admission contract before opening the collection.
    val access = ExchangeAccess.Provider(p.descriptor, p.source, p.policy.tenant,
      Vector(op.service -> op.definition), p.policy.revision, p.policy.operation, p.policy.field,
      (_, _) => true, (_, _) => true, _ => None,
      Some(ExchangeAccess.ManagedRead(p.executor, (_, _, _) => new ExchangeAccess.Cursor {
        def next(): Option[Json] = None
        def close(): Unit = ()
      })), ExchangeAccess.Budget(1, p.budget.maxNanos))
    ExchangeAccess.read(Some(access), ExchangeAccess.Request(p.descriptor.identity, request.version,
      request.product, request.fields)) match {
      case Right(result) => Consequence.success((Scope(subject, tenant, policyRevision, request, restricted, binding), result.schema))
      case _ => denied
    }
  }

  private def worker[A](p: Provider)(f: => Consequence[A]): Consequence[A] = {
    val task = p.executor.submit(new Callable[Consequence[A]] { def call(): Consequence[A] = f })
    try task.get(p.budget.maxNanos, TimeUnit.NANOSECONDS)
    catch {
      case _: InterruptedException => task.cancel(true); Thread.currentThread().interrupt(); denied
      case NonFatal(_) => task.cancel(true); denied
    }
  }
  private def withCollection[A](p: Provider)(f: (org.goldenport.cncf.subsystem.Subsystem.ComponentCollectionSnapshotAdmission,
      org.goldenport.cncf.component.ComponentEventDomain, org.goldenport.cncf.datastore.sql.SqlDataStore,
      ExecutionContext) => Consequence[A])
      (using ctx: ExecutionContext): Consequence[A] = {
    val subsystem = p.component.subsystem.getOrElse(return denied)
    val environment = ComponentDataStore.componentEnvironment(Some(p.component), ctx.runtime.resolvedParameters)
    val request = ComponentDataStore.Request.forComponent(p.component.core.instanceId.componentId, "application")
    subsystem._with_managed_datastore_lease_c { _ =>
      subsystem.resolveManagedComponentDataStoreC(environment, request).flatMap { store =>
        ExecutionContext.withManagedDataStoreC(ctx, store) { scoped =>
          subsystem.withComponentCollectionSnapshotC(p.component, p.root) { (admission, domain, sql) =>
            f(admission, domain, sql, scoped)
          }(using scoped)
        }
      }
    }
  }
  private def strictValue(d: Descriptor, shapeName: String, value: Json): Boolean = {
    val shape = d.shape(shapeName)
    value.asObject.exists { obj =>
      obj.keys.toSet.subsetOf(shape.fields.map(_.name).toSet) && shape.fields.forall { field =>
        obj(field.name) match {
          case None => !field.required
          case Some(json) =>
            def item(x: Json): Boolean = field.valueType match {
              case ValueType.ObjectValue(name) => strictValue(d, name, x)
              case ValueType.Money => x.asObject.exists(_.keys.toSet == Set("amount", "currency"))
              case ValueType.Quantity => x.asObject.exists(_.keys.toSet == Set("amount", "unit"))
              case ValueType.Code(_) => x.asObject.exists(_.keys.toSet == Set("code", "system"))
              case ValueType.Reference(_) => x.asObject.exists(_.keys.toSet == Set("id", "target"))
              case _ => !x.isArray && !x.isObject && !x.isNull
            }
            field.cardinality match {
              case Cardinality.Ordered(min, max) => json.asArray.exists(xs => xs.size >= min && max.forall(xs.size <= _) && xs.forall(item))
              case _ => item(json)
            }
        }
      }
    }
  }
  private[dataintegration] def unitsMatch(d: Descriptor, shapeName: String, value: Json, units: Map[String, String]): Boolean = {
    val fields = d.shape(shapeName).fields
    units.forall { case (name, unit) =>
      fields.find(_.name == name).exists { field =>
        val member = field.valueType match {
          case ValueType.Money => Some("currency")
          case ValueType.Quantity => Some("unit")
          case _ => None
        }
        member.exists { key => value.hcursor.downField(name).focus match {
          case None => true // Field selection may omit this measure.
          case Some(v) => v.hcursor.get[String](key).toOption.contains(unit)
        }}
      }
    }
  }
  // The descriptor key contains field identities; JSON uses their public names.
  // Only text and exact integral JSON numbers have a supported string key form.
  private[dataintegration] def publicKey(d: Descriptor, shapeName: String, value: Json): Option[Vector[String]] = {
    val shape = d.shape(shapeName)
    val result = shape.key.map { identity =>
      shape.fields.find(_.identity == identity).flatMap { field =>
        value.hcursor.downField(field.name).focus.flatMap { json =>
          json.asString.orElse(json.asNumber.flatMap(_.toBigDecimal).flatMap { number =>
            if (number.signum == 0) Some("0")
            else {
              val integerDigits = number.precision.toLong - number.scale.toLong
              if (integerDigits < 1L || integerDigits > 512L) None
              else number.toBigIntExact.map(_.toString)
            }
          }).filter(valid)
        }
      }
    }
    if (result.size == 2 && result.forall(_.nonEmpty)) Some(result.flatten) else None
  }
  private def bytes(x: Json): Long = x.noSpaces.getBytes(UTF_8).length.toLong
  private def capture(p: Provider, s: Scope, schema: Record)(using ctx: ExecutionContext): Consequence[State] = {
    val started = System.nanoTime()
    val deadline = started + p.budget.maxNanos
    worker(p) {
      withCollection(p) { (admission, domain, store, scoped) =>
        val resource = store.managedResourceOption.map(_.asInstanceOf[AnyRef])
        var used = 0L
        var expanded = 0
        val collection = p.root match { case DataStore.CollectionId.EntityStore(id) => Some(id); case _ => None }
        val persistent = collection.flatMap(id => p.component.entitySpace.entityOption(id)).map(_.descriptor.persistent)
        if (persistent.isEmpty || collection.isEmpty) denied else EntityPersistent._validate_provider_mapping(persistent.get, collection.get)(using scoped).flatMap { _ =>
        val mapping = persistent.get.storeRowMapping
        val aliases = mapping.toVector.flatMap(_.fields).map(f => store.recordKey(f.storageName) -> f.storageName).toMap
        def logical(row: Record): Consequence[Record] = {
          val renamed = Record(row.fields.map(f => RecordField(aliases.getOrElse(f.key, f.key), f.value)))
          mapping match {
            case Some(_) => persistent.get.admitStoreRecordC(collection.get, renamed)
            case None => persistent.get.admitStoreRecord(renamed)
          }
        }
        store.captureComponentCollectionC(admission, domain, p.root, p.budget.maxRows, p.budget.maxBytes, deadline) {
          (id, physical, revision) =>
            if (!EntityId.parse(id).toOption.exists(_.collection == collection.get)) denied
            else logical(physical).flatMap { row => p.policy.evidence(row).flatMap { evidence =>
            if (evidence == null) denied
            else if (!p.policy.row(s.subject, s.tenant, evidence)) Consequence.success(None)
            else for {
            facts <- p.project(row, revision, s.request.fields)
            _ <- if (facts != null && facts.size <= p.budget.maxFacts - expanded && facts.forall(f => f != null &&
              f.key != null && f.key.size == 2 && f.key.head == id && f.key.forall(valid) && f.value != null &&
              publicKey(s.descriptor, s.binding.shape, f.value).contains(f.key) &&
              strictValue(s.descriptor, s.binding.shape, f.value) &&
              unitsMatch(p.descriptor, s.binding.shape, f.value, p.units) &&
              ExchangeRecordMapping.importRecord(s.descriptor, s.binding.identity, f.value).isSuccess)) Consequence.unit else denied
            added <- Consequence {
              val jsonBytes = (evidence +: facts.map(_.value)).foldLeft(0L) { (n, x) => Math.addExact(n, bytes(x)) }
              facts.flatMap(_.key).foldLeft(jsonBytes) { (n, key) => Math.addExact(n, key.getBytes(UTF_8).length.toLong) }
            }
            _ <- if (added <= p.budget.maxBytes - used) Consequence.unit else denied
            } yield {
              used += added; expanded += facts.size
              Some(Entry(evidence, facts.map(f => CapturedFact(f.key, f.value, revision.value))))
            }
          }}
        }.flatMap { cut =>
          val entries = cut.rows.flatten
          val all = entries.flatMap(_.facts)
          if (all.map(_.key).distinct.size != all.size) denied
          else if (resource.isEmpty) denied
          else {
            val filtered = all.filter(f => s.request.filter.forall { case (key, value) =>
              f.value.hcursor.get[String](key).toOption.contains(value)
            }).sortBy(f => (f.key(0), f.key(1)))
            Consequence.success(State(s, schema, entries, filtered, resource.get, cut.owner, cut.store, cut.epoch,
              cut.lastSequence, started, p.budget.lifetimeNanos, "", Vector.empty))
          }
        }}
      }
    }
  }
  private def current(p: Provider, state: State)(using ExecutionContext): Consequence[Unit] = for {
    now <- scope(p, state.scope.request)
    _ <- if (now._1 == state.scope && state.entries.forall(e => p.policy.row(now._1.subject, now._1.tenant, e.evidence))) Consequence.unit else denied
    _ <- worker(p) { withCollection(p) { (admission, domain, store, _) =>
      if (!store.managedResourceOption.exists(_ eq state.resource)) denied
      else store.verifyComponentCollectionCutC(admission, domain, p.root, state.owner, state.store, state.epoch, state.sequence)
    }}
    after <- scope(p, state.scope.request)
    _ <- if (after._1 == state.scope && state.entries.forall(e => p.policy.row(after._1.subject, after._1.tenant, e.evidence))) Consequence.unit else denied
    _ <- if (System.nanoTime() - state.created < state.lifetime) Consequence.unit else denied
  } yield ()

  private def page(state: State, index: Int): Page = {
    val start = index * state.scope.request.pageSize
    val end = math.min(start + state.scope.request.pageSize, state.facts.size)
    val done = end == state.facts.size
    Page(state.schema, state.facts.slice(start, end).map(f => SnapshotFact(f.value, f.revision)),
      if (done) None else Some(state.tokens(index)), state.boundary, done)
  }
  def open(handle: Handle, request: Request)(using ctx: ExecutionContext): Consequence[Page] = {
    // Capability disclosure follows the same provider and collection admission
    // as a live request, without reading rows or opening a snapshot.
    if (request != null && request.asOf != null && request.asOf.nonEmpty) {
      val admitted = opaque {
        if (handle == null) denied else {
          val p = handle.provider
          val liveRequest = request.copy(asOf = None)
          for {
            before <- scope(p, liveRequest)
            _ <- worker(p) { withCollection(p) { (admission, domain, store, _) =>
              store.verifyComponentCollectionCutC(admission, domain, p.root,
                domain.owner.canonicalKey, domain.storeName, domain.epoch, 0L)
            }}
            after <- scope(p, liveRequest)
            _ <- if (before._1 == after._1) Consequence.unit else denied
          } yield ()
        }
      }
      admitted match {
        case Consequence.Success(_) => Consequence.operationInvalid("data-product.snapshot", "Historical Data Product snapshots are unsupported")
        case _ => denied
      }
    } else opaque {
      if (handle == null) denied else {
        val p = handle.provider
        for {
          scoped <- scope(p, request)
          candidate <- capture(p, scoped._1, scoped._2)
          _ <- current(p, candidate)
          result <- p.synchronized {
            val now = System.nanoTime()
            p.cleanup(now)
            if (p.boundaries.size >= p.budget.maxSnapshots || now - candidate.created >= p.budget.lifetimeNanos) denied
            else {
              val count = math.max(1, (candidate.facts.size + request.pageSize - 1) / request.pageSize)
              val boundary = p.token()
              val tokens = Vector.fill(count - 1)(p.token())
              val state = candidate.copy(boundary = boundary, tokens = tokens)
              if (p.boundaries.contains(boundary) || tokens.distinct.size != tokens.size || tokens.exists(p.states.contains)) denied
              else {
                // The change boundary retains only reauthorization evidence and
                // outlives the page cache; it never substitutes a fresh scan.
                val boundaryState = state.copy(entries = state.entries.map(e => e.copy(facts = Vector.empty)),
                  facts = Vector.empty, tokens = Vector.empty,
                  lifetime = math.min(TimeUnit.HOURS.toNanos(2),
                    math.max(p.budget.lifetimeNanos * 2, p.budget.lifetimeNanos + TimeUnit.MINUTES.toNanos(5))))
                p.boundaries += boundary -> boundaryState
                p.states ++= tokens.map(_ -> state)
                Consequence.success(page(state, 0))
              }
            }
          }
        } yield result
      }
    }
  }
  def continue(handle: Handle, token: String)(using ctx: ExecutionContext): Consequence[Page] = opaque {
    if (handle == null || !valid(token)) denied else {
      val p = handle.provider
      val state = p.synchronized { p.cleanup(System.nanoTime()); p.states.get(token) }
      state match {
        case None => denied
        case Some(s) => current(p, s).map(_ => page(s, s.tokens.indexOf(token) + 1))
      }
    }
  }
  /** Internal continuation for the subsequent pull step. No progress is changed. */
  private[cncf] def resolveBoundary(handle: Handle, token: String)(using ctx: ExecutionContext): Consequence[(String, String, String, Long)] = opaque {
    if (handle == null || !valid(token)) denied else {
      val p = handle.provider
      val state = p.synchronized { p.cleanup(System.nanoTime()); p.boundaries.get(token) }
      state match {
        case None => denied
        case Some(s) => current(p, s).map(_ => (s.owner, s.store, s.epoch, s.sequence))
      }
    }
  }
}
