package org.goldenport.cncf.dataintegration

import java.time.Instant
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.{ComponentMutationArguments, DataStore, EntityVersionedMutationFailure}
import org.goldenport.observation.{Descriptor as ObservationDescriptor}
import org.goldenport.cncf.importer.ExchangeRecordMapping
import org.goldenport.cncf.operation.CmlOperationDefinition
import org.goldenport.cncf.security.{OperationAuthorization, OperationAuthorizationProvider, SecuritySubject}
import org.goldenport.record.Record
import org.simplemodeling.model.datatype.{EntityId, EntityRevision}
import scala.util.control.NonFatal

/** Host-installed provider. Policies and callbacks are trusted configuration;
  * request values never supply a caller, tenant, physical row or rendered issue.
  */
object DocumentProvider {
  import ExchangeDescriptor.*
  final case class Operation(service: String, definition: CmlOperationDefinition)
  final case class Reference(identity: String, value: Json, observedAt: Instant,
    provenance: String, version: Option[String])
  final case class Frozen(values: Json, references: Vector[Reference], unavailable: Vector[String], provenance: Json)
  final case class Preview(values: Json, references: Vector[Reference], unavailable: Vector[String], sourceRevision: Long)
  final case class Input(kind: String, schemaVersion: Int, fields: Set[(String, String)],
    templateVersion: String, rendererVersion: String, format: String, parameters: Json)
  final case class IssueInput(input: Input, requestKey: String, expectedRevision: Long, lineage: ImmutableDocument.Lineage)

  /** Every function is supplied by the owning Component, not decoded from a request. */
  final case class Policy(tenant: SecuritySubject => Option[String], revision: () => String,
    operation: (SecuritySubject, String, OperationBinding) => Boolean,
    field: (SecuritySubject, String, Shape, Field) => Boolean,
    row: (SecuritySubject, String, EntityId, Record) => Boolean,
    stored: (SecuritySubject, String, EntityId, ImmutableDocument.Stored) => Boolean,
    reference: (SecuritySubject, String, Reference) => Boolean,
    unavailableReference: (SecuritySubject, String, String) => Boolean,
    retention: (SecuritySubject, String, ImmutableDocument.Stored) => Option[Instant],
    lifecycle: (SecuritySubject, String, String, ImmutableDocument.Stored) => Boolean)
  private[cncf] final case class Provider(component: Component, descriptor: Descriptor, source: String,
    operations: Map[String, Operation], storage: ImmutableDocument.Storage,
    requiredReferences: Set[String], policy: Policy,
    freeze: (Record, EntityRevision, Set[(String, String)]) => Consequence[Frozen],
    render: (Frozen, Input) => Consequence[Vector[Byte]], newId: () => String)

  /** A bound handle has no public constructor or mutable configuration. Only
    * the owning Component can create one, and only for itself. */
  final class Handle private[DocumentProvider] (private[DocumentProvider] val provider: Provider)

  trait Owner { self: Component =>
    protected final def document_provider(descriptor: Descriptor, source: String,
        operations: Map[String, Operation], storage: ImmutableDocument.Storage,
        requiredReferences: Set[String], policy: Policy,
        freeze: (Record, EntityRevision, Set[(String, String)]) => Consequence[Frozen],
        render: (Frozen, Input) => Consequence[Vector[Byte]], newId: () => String): Handle =
      new Handle(Provider(this, descriptor, source, operations, storage, requiredReferences, policy, freeze, render, newId))
  }

  private def _bound[A](handle: Handle)(body: Provider => Consequence[A])(using ctx: ExecutionContext): Consequence[A] = {
    @annotation.tailrec
    def owner(scope: org.goldenport.cncf.context.ScopeContext): Option[Component] = scope match {
      case c: Component.Context => Some(c.component)
      case _ => scope.parent match {
        case Some(parent) => owner(parent)
        case None => None
      }
    }
    if (handle == null || ctx == null || !owner(ctx.cncfCore.scope).exists(_ eq handle.provider.component)) _denied
    else body(handle.provider)
  }
  def preview(handle: Handle, target: EntityId, in: Input)(using ExecutionContext): Consequence[Preview] =
    _bound(handle)(preview(_, target, in))
  def issue(handle: Handle, target: EntityId, in: IssueInput)(using ExecutionContext): Consequence[ImmutableDocument.Result] =
    _bound(handle)(issue(_, target, in))
  def reissue(handle: Handle, target: EntityId, in: IssueInput)(using ExecutionContext): Consequence[ImmutableDocument.Result] =
    _bound(handle)(reissue(_, target, in))
  def reprint(handle: Handle, target: EntityId, in: Input, id: String)(using ExecutionContext): Consequence[ImmutableDocument.Stored] =
    _bound(handle)(reprint(_, target, in, id))
  def hold(handle: Handle, target: EntityId, in: Input, id: String, holdId: String, reason: String)(using ExecutionContext): Consequence[Unit] =
    _bound(handle)(hold(_, target, in, id, holdId, reason))
  def releaseHold(handle: Handle, target: EntityId, in: Input, id: String, holdId: String, reason: String)(using ExecutionContext): Consequence[Unit] =
    _bound(handle)(releaseHold(_, target, in, id, holdId, reason))
  def dispose(handle: Handle, target: EntityId, in: Input, id: String, reason: String)(using ExecutionContext): Consequence[Unit] =
    _bound(handle)(dispose(_, target, in, id, reason))

  private final case class Scope(subject: SecuritySubject, tenant: String, policyRevision: String,
    binding: OperationBinding, restricted: Descriptor)
  private def _valid(s: String): Boolean = s != null && s.nonEmpty && s == s.trim && s.length <= 512
  private def _denied[A]: Consequence[A] = Consequence.operationInvalid("Document operation unavailable")
  private def _opaque[A](body: => Consequence[A]): Consequence[A] =
    try body match {
      case s: Consequence.Success[A] => s
      case Consequence.Failure(c) if c.observation.cause.descriptor.facets.exists {
          case ObservationDescriptor.Facet.Reason("transaction-indeterminate") => true
          case _ => false
        } => EntityVersionedMutationFailure.transactionIndeterminate[A]("Document outcome is unknown; retry the same request")
      case _ => _denied[A]
    }
    catch { case NonFatal(_) => _denied[A] }

  private def _scope(p: Provider, action: String, in: Input)(using ctx: ExecutionContext): Consequence[Scope] = {
    if (p == null || p.component == null || p.descriptor == null || p.policy == null || in == null ||
        p.operations == null || p.storage == null || p.requiredReferences == null || p.freeze == null ||
        p.render == null || p.newId == null || !_valid(p.source) || !_valid(in.kind) ||
        !_valid(in.templateVersion) || !_valid(in.rendererVersion) || !_valid(in.format) ||
        in.parameters == null || in.fields == null || in.fields.isEmpty ||
        p.descriptor.provider != p.component.core.instanceId.componentId || in.schemaVersion != p.descriptor.schemaVersion)
      return _denied
    val subject = SecuritySubject.current
    val tenant = p.policy.tenant(subject).filter(_valid).getOrElse(return _denied)
    val policyRevision = p.policy.revision()
    val candidates = p.descriptor.operations.filter(b => b.identity == in.kind && b.role == Role.Document && b.direction == Direction.Output)
    val op = p.operations.getOrElse(action, return _denied)
    if (candidates.size != 1 || op == null || op.definition == null || !subject.isAuthenticated ||
        !_valid(subject.subjectId) || !_valid(policyRevision) ||
        !subject.hasServiceGrant(Some(p.source), Some(p.descriptor.provider.name))) return _denied
    val binding = candidates.head
    val expectedName = s"${binding.service}.$action"
    val expectedKind = if (action == "preview" || action == "reprint") "QUERY" else "COMMAND"
    if (op.service != binding.service || op.definition.name != expectedName ||
        op.definition.kind != expectedKind || !p.policy.operation(subject, action, binding)) return _denied
    val definitions = p.component.operationDefinitions.filter(_.name == op.definition.name)
    val services = p.component.protocol.services.services.filter(_.name == op.service)
    val shortName = op.definition.name.stripPrefix(op.service + ".")
    val routes = services.flatMap(_.operations.operations.toVector).filter(x => x.name == shortName || x.name == op.definition.name)
    if (definitions.size != 1 || definitions.head != op.definition || services.size != 1 || routes.size != 1) return _denied
    val rule = op.definition.operationAuthorization.getOrElse(return _denied)
    if (OperationAuthorization.authorize("document", rule).toOption.isEmpty) return _denied
    routes.head match {
      case route: OperationAuthorizationProvider =>
        val securityPolicy = p.component.subsystem.flatMap(_.runtimeOperationSecurityPolicyC.toOption).getOrElse(return _denied)
        if (OperationAuthorization.authorizeInMode("document", route.operationAuthorization(securityPolicy), securityPolicy.operationMode).toOption.isEmpty)
          return _denied
      case _ => ()
    }
    val shapeMap = p.descriptor.shapes.map(s => s.name -> s).toMap
    val selected = scala.collection.mutable.Map.empty[String, Shape]
    def select(name: String, ancestors: Set[String]): Boolean = {
      if (ancestors(name)) return false
      val shape = shapeMap.getOrElse(name, return false)
      val fields = shape.fields.filter(f => in.fields((name, f.identity)) && p.policy.field(subject, action, shape, f))
      if (shape.key.exists(k => !fields.exists(_.identity == k))) return false
      if (fields.exists(f => f.valueType match {
        case ValueType.ObjectValue(child) => !select(child, ancestors + name)
        case _ => false
      })) return false
      selected.update(name, shape.copy(fields = fields)); true
    }
    if (!select(binding.shape, Set.empty) ||
        selected.valuesIterator.flatMap(s => s.fields.map(f => (s.name, f.identity))).toSet != in.fields) return _denied
    val restricted = new Descriptor(p.descriptor.provider, p.descriptor.identity, p.descriptor.schemaVersion,
      p.descriptor.subject, p.descriptor.tenantScope, p.descriptor.sourceIdentity, p.descriptor.sourceProvenance,
      Vector(binding), p.descriptor.shapes.filter(s => selected.contains(s.name)).map(s => selected(s.name)))
    Consequence.success(Scope(subject, tenant, policyRevision, binding, restricted))
  }

  private def _reauthorize(p: Provider, action: String, in: Input, original: Scope)(using ExecutionContext): Consequence[Unit] =
    _scope(p, action, in).flatMap { current =>
      if (current.subject == original.subject && current.tenant == original.tenant && current.policyRevision == original.policyRevision)
        Consequence.unit else _denied
    }

  private def _references(p: Provider, scope: Scope, refs: Vector[Reference], now: Instant,
      unavailable: Vector[String] = Vector.empty, preview: Boolean = false, requireAll: Boolean = true): Consequence[Unit] = {
    val valid = refs != null && refs.size <= 4096 && refs.forall(r => r != null && _valid(r.identity) &&
      r.value != null && r.observedAt != null && !r.observedAt.isAfter(now) && _valid(r.provenance) &&
      r.version != null && r.version.forall(_valid) && p.policy.reference(scope.subject, scope.tenant, r)) &&
      refs.map(_.identity).distinct.size == refs.size && unavailable != null && unavailable.size <= 4096 &&
      unavailable.distinct.size == unavailable.size && unavailable.forall(id => _valid(id) &&
        p.policy.unavailableReference(scope.subject, scope.tenant, id)) &&
      (refs.map(_.identity).toSet intersect unavailable.toSet).isEmpty &&
      (if (preview) p.requiredReferences.subsetOf(refs.map(_.identity).toSet ++ unavailable.toSet)
       else unavailable.isEmpty && (!requireAll || p.requiredReferences.subsetOf(refs.map(_.identity).toSet)))
    if (valid) Consequence.unit else _denied
  }
  private def _reference_json(refs: Vector[Reference]): Json = Json.fromValues(refs.map(r => Json.obj(
    "identity" -> Json.fromString(r.identity), "value" -> r.value, "observedAt" -> Json.fromString(r.observedAt.toString),
    "provenance" -> Json.fromString(r.provenance), "version" -> r.version.fold(Json.Null)(Json.fromString))))
  private def _decode_references(value: Json): Consequence[Vector[Reference]] = Consequence {
    value.asArray.get.map { json =>
      val c = json.hcursor
      Reference(c.get[String]("identity").fold(throw _, identity), c.get[Json]("value").fold(throw _, identity),
        Instant.parse(c.get[String]("observedAt").fold(throw _, identity)), c.get[String]("provenance").fold(throw _, identity),
        c.get[Option[String]]("version").fold(throw _, identity))
    }.toVector
  }
  private def _frozen(p: Provider, action: String, in: Input, target: EntityId, scope: Scope,
      row: Record, revision: EntityRevision)(using ctx: ExecutionContext): Consequence[Frozen] = for {
    _ <- _reauthorize(p, action, in, scope)
    _ <- if (p.policy.row(scope.subject, scope.tenant, target, row)) Consequence.unit else _denied
    frozen <- p.freeze(row, revision, in.fields)
    _ <- if (frozen != null && frozen.values != null && frozen.provenance != null && frozen.provenance.asObject.exists(_.nonEmpty)) Consequence.unit else _denied
    _ <- ExchangeRecordMapping.importRecord(scope.restricted, scope.binding.identity, frozen.values).map(_ => ())
    _ <- _references(p, scope, frozen.references, ctx.clock.instant(), frozen.unavailable, action == "preview")
    _ <- _reauthorize(p, action, in, scope)
    _ <- if (p.policy.row(scope.subject, scope.tenant, target, row)) Consequence.unit else _denied
  } yield frozen

  private def _stored(p: Provider, action: String, in: Input, target: EntityId, scope: Scope,
      doc: ImmutableDocument.Stored)(using ctx: ExecutionContext): Consequence[Unit] = for {
    _ <- _reauthorize(p, action, in, scope)
    _ <- if (doc != null && doc.issue.contract == p.descriptor.identity && doc.issue.kind == in.kind && doc.issue.schemaVersion == in.schemaVersion &&
      doc.issue.tenant == scope.tenant && doc.issue.fields == in.fields && p.policy.stored(scope.subject, scope.tenant, target, doc))
      Consequence.unit else _denied
    refs <- _decode_references(doc.issue.references)
    _ <- _references(p, scope, refs, ctx.clock.instant(), requireAll = false)
    _ <- _reauthorize(p, action, in, scope)
  } yield ()

  /** The default selects the resolved descriptor's reachable fields; it does
    * not invent a second document schema. Access is still checked per call. */
  def defaultFields(descriptor: Descriptor, kind: String): Consequence[Set[(String, String)]] = _opaque {
    if (descriptor == null || !_valid(kind)) _denied
    else {
      val bindings = descriptor.operations.filter(b => b.identity == kind && b.role == Role.Document && b.direction == Direction.Output)
      val shapes = descriptor.shapes.map(s => s.name -> s).toMap
      def collect(name: String, visiting: Set[String]): Option[Set[(String, String)]] =
        if (visiting(name)) None else shapes.get(name).flatMap { shape =>
          shape.fields.foldLeft(Option(Set.empty[(String, String)])) { (acc, field) =>
            val children = field.valueType match {
              case ValueType.ObjectValue(child) => collect(child, visiting + name)
              case _ => Some(Set.empty[(String, String)])
            }
            for { a <- acc; b <- children } yield a ++ b + ((name, field.identity))
          }
        }
      if (bindings.size != 1) _denied
      else collect(bindings.head.shape, Set.empty).filter(_.nonEmpty).map(Consequence.success).getOrElse(_denied)
    }
  }

  private[cncf] def preview(p: Provider, target: EntityId, in: Input)(using ctx: ExecutionContext): Consequence[Preview] = _opaque {
    for {
      _ <- if (target != null && target.collection != null) Consequence.unit else _denied
      scope <- _scope(p, "preview", in)
      subsystem <- Consequence.fromOption(p.component.subsystem, "Document host unavailable")
      result <- subsystem.withComponentDocumentWriterC(p.component, target) { (admission, domain, store, root, entry) =>
        store.previewComponentDocumentSourceC(admission, domain, root, entry) { (row, revision) =>
          _frozen(p, "preview", in, target, scope, row, revision).map(f => Preview(f.values, f.references, f.unavailable, revision.value))
        }
      }
    } yield result
  }

  private[cncf] def issue(p: Provider, target: EntityId, input: IssueInput)(using ctx: ExecutionContext): Consequence[ImmutableDocument.Result] =
    _issue(p, target, input, "issue")
  private[cncf] def reissue(p: Provider, target: EntityId, input: IssueInput)(using ctx: ExecutionContext): Consequence[ImmutableDocument.Result] =
    _issue(p, target, input, "reissue")
  private def _issue(p: Provider, target: EntityId, input: IssueInput, action: String)(using ctx: ExecutionContext): Consequence[ImmutableDocument.Result] = _opaque {
    for {
      _ <- if (target != null && target.collection != null && input != null && input.input != null) Consequence.unit else _denied
      in = input.input
      scope <- _scope(p, action, in)
      subsystem <- Consequence.fromOption(p.component.subsystem, "Document host unavailable")
      result <- subsystem.withComponentDocumentWriterC(p.component, target) { (admission, domain, store, root, entry) =>
        val request = ImmutableDocument.Request(input.requestKey, action, s"${ctx.security.subjectKind}:${scope.subject.subjectId}",
          scope.tenant, root.print, entry, input.expectedRevision, input.lineage, p.descriptor.identity, in.kind, in.schemaVersion,
          in.templateVersion, in.rendererVersion, in.format, in.parameters, in.fields)
        store.issueComponentDocumentC(admission, domain, root, p.storage, request) { row => for {
          _ <- _reauthorize(p, action, in, scope)
          _ <- if (p.policy.row(scope.subject, scope.tenant, target, row)) Consequence.unit else _denied
        } yield () } { doc => _stored(p, action, in, target, scope, doc) } { doc =>
          _reauthorize(p, action, in, scope).map(_ => p.policy.retention(scope.subject, scope.tenant, doc))
        } { (row, revision) =>
          ComponentMutationArguments.withReadOnlyResolutionC { for {
            frozen <- _frozen(p, action, in, target, scope, row, revision)
            bytes <- p.render(frozen, in)
            _ <- _references(p, scope, frozen.references, ctx.clock.instant(), frozen.unavailable)
            _ <- _reauthorize(p, action, in, scope)
            _ <- if (p.policy.row(scope.subject, scope.tenant, target, row)) Consequence.unit else _denied
            id = p.newId()
          } yield ImmutableDocument.Issue(id, root.print, entry, revision.value, input.lineage,
            p.descriptor.identity, in.kind, in.schemaVersion, request.subject, scope.tenant, ctx.clock.instant().toString,
            in.templateVersion, in.rendererVersion, in.format, in.parameters, in.fields, frozen.values,
            _reference_json(frozen.references), frozen.provenance, bytes) }
        }
      }
    } yield result
  }

  private[cncf] def reprint(p: Provider, target: EntityId, in: Input, documentId: String)(using ctx: ExecutionContext): Consequence[ImmutableDocument.Stored] = _opaque {
    for {
      _ <- if (target != null && target.collection != null) Consequence.unit else _denied
      scope <- _scope(p, "reprint", in)
      subsystem <- Consequence.fromOption(p.component.subsystem, "Document host unavailable")
      result <- subsystem.withComponentDocumentWriterC(p.component, target) { (admission, domain, store, root, entry) =>
        store.reprintComponentDocumentC(admission, domain, root, entry, p.storage, documentId) { doc =>
          _stored(p, "reprint", in, target, scope, doc)
        }
      }
    } yield result
  }
  private[cncf] def hold(p: Provider, target: EntityId, in: Input, documentId: String, holdId: String, reason: String)
      (using ctx: ExecutionContext): Consequence[Unit] = _transition(p, target, in, documentId, "hold", holdId, reason)
  private[cncf] def releaseHold(p: Provider, target: EntityId, in: Input, documentId: String, holdId: String, reason: String)
      (using ctx: ExecutionContext): Consequence[Unit] = _transition(p, target, in, documentId, "release", holdId, reason)
  private[cncf] def dispose(p: Provider, target: EntityId, in: Input, documentId: String, reason: String)
      (using ctx: ExecutionContext): Consequence[Unit] = _transition(p, target, in, documentId, "dispose", "", reason)

  private def _transition(p: Provider, target: EntityId, in: Input, documentId: String,
      action: String, holdId: String, reason: String)(using ctx: ExecutionContext): Consequence[Unit] = _opaque {
    for {
      _ <- if (target != null && target.collection != null) Consequence.unit else _denied
      scope <- _scope(p, action, in)
      subsystem <- Consequence.fromOption(p.component.subsystem, "Document host unavailable")
      result <- subsystem.withComponentDocumentWriterC(p.component, target) { (admission, domain, store, root, entry) =>
        store.transitionComponentDocumentC(admission, domain, root, entry, p.storage, documentId,
          action, holdId, s"${ctx.security.subjectKind}:${scope.subject.subjectId}", reason) { document => for {
            _ <- _stored(p, action, in, target, scope, document)
            _ <- if (p.policy.lifecycle(scope.subject, scope.tenant, action, document)) Consequence.unit else _denied
          } yield () } { document => for {
            _ <- _reauthorize(p, action, in, scope)
            _ <- if (p.policy.lifecycle(scope.subject, scope.tenant, action, document)) Consequence.unit else _denied
          } yield p.policy.retention(scope.subject, scope.tenant, document) }
      }
    } yield result
  }

}
