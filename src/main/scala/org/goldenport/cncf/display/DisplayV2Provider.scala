package org.goldenport.cncf.display

import io.circe.Json
import java.util.concurrent.ExecutorService
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.component.builtin.BuiltinComponentIdentity
import org.goldenport.cncf.config.RuntimeOperationSecurityPolicy
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.dataintegration.{ExchangeAccess, ExchangeDescriptor, ExchangeDescriptorResolver}
import org.goldenport.cncf.operation.CmlOperationDefinition
import org.goldenport.cncf.security.{AdminAuthorizationPolicy, OperationAuthorization, OperationAuthorizationProvider, SecuritySubject}
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.protocol.spec.OperationDefinition
import org.simplemodeling.model.datatype.EntityId
import scala.util.control.NonFatal

/** CAR-local service provider of component-owned Display v2 read bindings. */
trait DisplayV2Provider {
  def bindings(component: Component): Consequence[Vector[DisplayV2Provider.Binding]]
}

object DisplayV2Provider {
  /** Decode a row after applying the caller's row and field restrictions. */
  final case class Query[A](operation: String, outputType: String,
    fields: Set[(String, String)], decode: Json => Consequence[A])

  /** A cursor must honor the monotonic deadline and interruption while
    * opening, advancing and closing.
    */
  trait Cursor extends AutoCloseable {
    def next(): Option[Json]
  }

  final case class Source(
    declaration: ExchangeDescriptor.Declaration,
    grantSource: String,
    tenantFor: SecuritySubject => Option[String],
    policyRevision: () => String,
    permitProjection: (SecuritySubject, String) => Boolean,
    permitField: (SecuritySubject, ExchangeDescriptor.Shape, ExchangeDescriptor.Field) => Boolean,
    permitTenantRow: (SecuritySubject, Json) => Boolean,
    permitRow: (SecuritySubject, Json) => Boolean,
    executor: ExecutorService,
    open: (String, Option[EntityId], Long) => Cursor,
    maxRows: Int,
    maxNanos: Long
  )

  sealed trait Binding {
    private[display] def _admit_c(component: Component): Consequence[Admitted]
  }

  def binding[A, B, C](id: String, resourceType: String, definitionIdentity: String, abiVersion: Int,
    source: Source, summary: Query[A], detail: Query[B], list: DisplayProjectionV2.ListDefinition[A],
    detailView: DisplayProjectionV2.DetailDefinition[B, C]): Binding =
    new TypedBinding(id, resourceType, definitionIdentity, abiVersion, source, summary, detail, list, detailView)

  private[display] trait Admitted {
    def id: String
    def resourceType: String
    def listScreen: String
    def detailScreen: String
    def queryC(presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.ListModel]
    def readC(id: EntityId, presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.DetailModel]
  }

  private final case class Target(service: String, cml: CmlOperationDefinition, operation: OperationDefinition)

  private final class TypedBinding[A, B, C](id: String, resourcetype: String, definitionidentity: String,
    abiversion: Int, source: Source, summary: Query[A], detail: Query[B], list: DisplayProjectionV2.ListDefinition[A],
    detailview: DisplayProjectionV2.DetailDefinition[B, C]) extends Binding {
    private[display] def _admit_c(component: Component): Consequence[Admitted] = for {
      _ <- _check(_id_valid(id) && _id_valid(resourcetype), "BINDING_INVALID")
      _ <- _check(source != null && _id_valid(source.grantSource) && source.executor != null &&
        source.maxRows > 0 && source.maxNanos > 0 &&
        Vector(source.tenantFor, source.policyRevision, source.permitProjection, source.permitField,
          source.permitTenantRow, source.permitRow, source.open).forall(_ != null), "SOURCE_INVALID")
      _ <- _check(summary != null && detail != null && summary.operation != detail.operation, "QUERIES_REQUIRED")
      descriptors <- ExchangeDescriptorResolver.resolve(component, Vector(source.declaration))
      descriptor = descriptors.head
      summaryop <- _query_operation_c(component, descriptor, summary)
      detailop <- _query_operation_c(component, descriptor, detail)
      projection <- DisplayProjectionV2.admitC(definitionidentity, abiversion, list, detailview)
    } yield new Projection(id, resourcetype, component, source, descriptor, summary, detail, summaryop, detailop,
      list.screenId, detailview.screenId, projection)
  }

  private final class Projection[A, B, C](val id: String, val resourceType: String, component: Component, source: Source,
    descriptor: ExchangeDescriptor.Descriptor, summary: Query[A], detail: Query[B],
    summaryop: Target, detailop: Target,
    val listScreen: String, val detailScreen: String, projection: DisplayProjectionV2.Admitted[A, B, C]) extends Admitted {
    def queryC(presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.ListModel] =
      _read_c(summary, summaryop, None).flatMap(projection.projectListC(_, presentation))

    def readC(id: EntityId, presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.DetailModel] =
      _read_c(detail, detailop, Some(id)).flatMap {
        case Vector(row) => projection.projectDetailC(row, presentation).flatMap { result =>
          if (result.resource.entityId == id) Consequence.success(result) else _denied_c
        }
        case _ => _denied_c
      }

    private def _read_c[T](query: Query[T], operation: Target,
      resourceid: Option[EntityId])(using ExecutionContext): Consequence[Vector[T]] = {
      component.subsystem
        .flatMap(subsystem => subsystem.runtimeOperationSecurityPolicyC.toOption.map(subsystem -> _)) match {
        case Some((subsystem, policy)) => _read_with_policy_c(query, operation, resourceid, subsystem, policy)
        case None => _denied_c
      }
    }

    private def _read_with_policy_c[T](query: Query[T], operation: Target, resourceid: Option[EntityId],
      subsystem: Subsystem, policy: RuntimeOperationSecurityPolicy)
      (using ExecutionContext): Consequence[Vector[T]] = {
      val read = ExchangeAccess.ManagedRead(source.executor, (binding, _, deadline) => {
        val cursor = source.open(binding.identity, resourceid, deadline)
        new ExchangeAccess.Cursor {
          def next(): Option[Json] = cursor.next()
          def close(): Unit = cursor.close()
        }
      })
      val provider = ExchangeAccess.Provider(descriptor, source.grantSource, source.tenantFor,
        Vector(operation.service -> operation.cml), source.policyRevision,
        (subject, binding) => _target_permitted(component, operation, subsystem, policy) &&
          source.permitProjection(subject, binding.identity),
        source.permitField, source.permitTenantRow, source.permitRow, _ => None, Some(read),
        ExchangeAccess.Budget(source.maxRows, source.maxNanos))
      val request = ExchangeAccess.Request(descriptor.identity, descriptor.schemaVersion, query.operation, query.fields)
      ExchangeAccess.readInMode(Some(provider), request, policy.operationMode) match {
        case Right(result) if !result.scanLimitReached =>
          result.rows.foldLeft(Consequence.success(Vector.empty[T])) { (previous, row) =>
            previous.flatMap { values =>
              try {
                query.decode(row).toOption.filter(_ != null) match {
                  case Some(value) => Consequence.success(values :+ value)
                  case None => _denied_c
                }
              } catch { case NonFatal(_) => _denied_c }
            }
          }
        case _ => _denied_c
      }
    }
  }

  private def _query_operation_c[A](component: Component, descriptor: ExchangeDescriptor.Descriptor,
    query: Query[A]): Consequence[Target] = {
    import ExchangeDescriptor.*
    descriptor.operations.filter(binding => binding.identity == query.operation &&
        binding.direction == Direction.Output && binding.shape == query.outputType) match {
      case Vector(binding) =>
        val qualified = s"${binding.service}.${binding.operation}"
        val operations = component.operationDefinitions.filter(definition =>
          definition.name == qualified || definition.name == binding.operation)
        val routes = component.protocol.services.services.filter(_.name == binding.service)
          .flatMap(_.operations.operations.toVector.filter(_.name == binding.operation))
        (operations, routes) match {
          case (Vector(operation), Vector(route)) if operation.kind.equalsIgnoreCase("query") &&
              operation.operationAuthorization.nonEmpty && query.decode != null &&
              _fields_match(descriptor, binding.shape, query.fields) =>
            Consequence.success(Target(binding.service, operation, route))
          case _ => _invalid_c("QUERY_INVALID")
        }
      case _ => _invalid_c("QUERY_TYPE_MISMATCH")
    }
  }

  /** A Display read must satisfy the bound route's effective policy as well
    * as the independently required Exchange declaration.
    */
  private def _target_permitted(component: Component, target: Target, subsystem: Subsystem,
    policy: RuntimeOperationSecurityPolicy)(using ExecutionContext): Boolean = {
    val suffix = s"${target.service}.${target.operation.name}"
    val selector = s"${component.componentId.name}.$suffix"
    val displayselector = s"${component.displayName}.$suffix"
    val rule = if (component.componentId == BuiltinComponentIdentity.ADMIN)
      Some(AdminAuthorizationPolicy.operationRule(displayselector, policy))
    else target.operation match {
      case provider: OperationAuthorizationProvider => Some(provider.operationAuthorization(policy))
      case _ =>
        val opname = _normalized_operation(target.operation.name)
        component.operationDefinitions.find(definition => _normalized_operation(definition.name) == opname)
          .flatMap(_.operationAuthorization)
          .orElse(subsystem.descriptor.flatMap(_.operationAuthorizationRule(selector)))
          .orElse(subsystem.descriptor.flatMap(_.operationAuthorizationRule(displayselector)))
    }
    rule.forall(OperationAuthorization.authorizeInMode(selector, _, policy.operationMode).isSuccess)
  }

  private def _normalized_operation(name: String): String =
    Option(name).getOrElse("").replace("-", "").replace("_", "").toLowerCase(java.util.Locale.ROOT)

  private def _fields_match(descriptor: ExchangeDescriptor.Descriptor, root: String,
    fields: Set[(String, String)]): Boolean = {
    def _select_(shape: ExchangeDescriptor.Shape): Option[Set[(String, String)]] = {
      val selected = shape.fields.filter(field => fields(shape.name -> field.identity))
      if (!shape.key.forall(key => selected.exists(_.identity == key))) None
      else selected.foldLeft(Option(Set.empty[(String, String)])) { (acc, field) =>
        val own = shape.name -> field.identity
        acc.flatMap { seen => field.valueType match {
          case ExchangeDescriptor.ValueType.ObjectValue(nested) =>
            _select_(descriptor.shape(nested)).map(value => (seen ++ value) + own)
          case _ => Some(seen + own)
        } }
      }
    }
    fields != null && fields.nonEmpty && _select_(descriptor.shape(root)).contains(fields)
  }

  private[display] def _id_valid(value: String): Boolean =
    value != null && value.nonEmpty && value == value.trim

  private[display] def _invalid_c[A](code: String): Consequence[A] =
    Consequence.configurationInvalid(s"DISPLAY_V2_$code")

  private[display] def _denied_c[A]: Consequence[A] =
    Consequence.securityPermissionDenied("Display v2 read is unavailable")

  private def _check(value: Boolean, code: String): Consequence[Unit] =
    if (value) Consequence.unit else _invalid_c(code)
}
