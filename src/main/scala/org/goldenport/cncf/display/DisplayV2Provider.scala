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
import org.goldenport.protocol.Property
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.protocol.spec.{OperationDefinition, ServiceDefinition}
import org.goldenport.record.io.RecordEncoder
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

  /** Read through registered Query actions of the owning component. */
  final case class QuerySource(
    declaration: ExchangeDescriptor.Declaration,
    grantSource: String,
    tenantFor: SecuritySubject => Option[String],
    policyRevision: () => String,
    permitProjection: (SecuritySubject, String) => Boolean,
    permitField: (SecuritySubject, ExchangeDescriptor.Shape, ExchangeDescriptor.Field) => Boolean,
    permitTenantRow: (SecuritySubject, Json) => Boolean,
    permitRow: (SecuritySubject, Json) => Boolean,
    executor: ExecutorService,
    maxRows: Int,
    maxNanos: Long,
    detailIdProperty: String = "id",
    entityIdField: String = "id"
  )

  sealed trait Binding {
    private[display] def _admit_c(component: Component): Consequence[Admitted]
  }

  def binding[A, B, C](id: String, resourceType: String, definitionIdentity: String, abiVersion: Int,
    source: Source, summary: Query[A], detail: Query[B], list: DisplayProjectionV2.ListDefinition[A],
    detailView: DisplayProjectionV2.DetailDefinition[B, C]): Binding =
    new TypedBinding(id, resourceType, definitionIdentity, abiVersion, Option(source).filter(_.open != null).map { src =>
      ReadSource(src.declaration, src.grantSource, src.tenantFor, src.policyRevision, src.permitProjection, src.permitField,
        src.permitTenantRow, src.permitRow, src.executor, src.maxRows, src.maxNanos, None,
        (_, _, _, binding, resource, deadline, _) => src.open(binding, resource, deadline))
    }, summary, detail, list, detailView)

  def queryBinding[A, B, C](id: String, resourceType: String, definitionIdentity: String, abiVersion: Int,
    source: QuerySource, summary: Query[A], detail: Query[B], list: DisplayProjectionV2.ListDefinition[A],
    detailView: DisplayProjectionV2.DetailDefinition[B, C]): Binding =
    new TypedBinding(id, resourceType, definitionIdentity, abiVersion, Option(source).filter { src =>
      _id_valid(src.detailIdProperty) && _id_valid(src.entityIdField) && src.entityIdField != "revision"
    }.map { src =>
      ReadSource(src.declaration, src.grantSource, src.tenantFor, src.policyRevision, src.permitProjection, src.permitField,
        src.permitTenantRow, src.permitRow, src.executor, src.maxRows, src.maxNanos, Some(src.entityIdField),
        (component, subsystem, target, _, resource, _, context) =>
          _query_cursor(component, subsystem, target, src, resource)(using context))
    }, summary, detail, list, detailView)

  private[display] trait Admitted {
    def id: String
    def resourceType: String
    def listScreen: String
    def detailScreen: String
    def queryC(presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.ListModel]
    def readC(id: EntityId, presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.DetailModel]
  }

  private final case class Target(service: ServiceDefinition, cml: CmlOperationDefinition, operation: OperationDefinition)

  private final case class ReadSource(
    declaration: ExchangeDescriptor.Declaration,
    grantSource: String,
    tenantFor: SecuritySubject => Option[String],
    policyRevision: () => String,
    permitProjection: (SecuritySubject, String) => Boolean,
    permitField: (SecuritySubject, ExchangeDescriptor.Shape, ExchangeDescriptor.Field) => Boolean,
    permitTenantRow: (SecuritySubject, Json) => Boolean,
    permitRow: (SecuritySubject, Json) => Boolean,
    executor: ExecutorService,
    maxRows: Int,
    maxNanos: Long,
    entityIdField: Option[String],
    open: (Component, Subsystem, Target, String, Option[EntityId], Long, ExecutionContext) => Cursor
  )

  private def _query_cursor(component: Component, subsystem: Subsystem, target: Target,
    source: QuerySource, resource: Option[EntityId])(using ExecutionContext): Cursor = {
    val property = resource.fold(Property("limit", source.maxRows, None))(id =>
      Property(source.detailIdProperty, id.value, None))
    val response = subsystem._execute_display_query_c(component, target.service, target.operation, property)
    val rows = response.toOption.flatMap {
      case OperationResponse.Json(value) if resource.isEmpty => value.asArray
      case OperationResponse.Json(value) => Option.when(value.isObject)(Vector(value))
      case OperationResponse.RecordResponse(record) if resource.nonEmpty =>
        RecordEncoder().jsonC(record).toOption.flatMap(io.circe.parser.parse(_).toOption)
          .filter(_.isObject).map(Vector(_))
      case _ => None
    }.getOrElse(throw new IllegalStateException("Display source Query did not return the declared payload"))
    new Cursor {
      private val _rows = rows.iterator
      def next(): Option[Json] = _rows.nextOption()
      def close(): Unit = ()
    }
  }

  private final class TypedBinding[A, B, C](id: String, resourcetype: String, definitionidentity: String,
    abiversion: Int, readsource: Option[ReadSource], summary: Query[A], detail: Query[B], list: DisplayProjectionV2.ListDefinition[A],
    detailview: DisplayProjectionV2.DetailDefinition[B, C]) extends Binding {
    private[display] def _admit_c(component: Component): Consequence[Admitted] = for {
      _ <- _check(_id_valid(id) && _id_valid(resourcetype), "BINDING_INVALID")
      source <- readsource.map(Consequence.success).getOrElse(_invalid_c[ReadSource]("SOURCE_INVALID"))
      _ <- _check(_id_valid(source.grantSource) && source.executor != null &&
        source.maxRows > 0 && source.maxNanos > 0 &&
        Vector(source.tenantFor, source.policyRevision, source.permitProjection, source.permitField,
          source.permitTenantRow, source.permitRow, source.open).forall(_ != null), "SOURCE_INVALID")
      _ <- _check(summary != null && detail != null && summary.operation != detail.operation, "QUERIES_REQUIRED")
      descriptors <- ExchangeDescriptorResolver.resolve(component, Vector(source.declaration))
      descriptor = descriptors.head
      summaryop <- _query_operation_c(component, descriptor, summary)
      detailop <- _query_operation_c(component, descriptor, detail)
      _ <- _check(source.entityIdField.forall(name => Vector(summary, detail).forall { query =>
        val required = Set(name, "revision")
        val fields = descriptor.shape(query.outputType).fields.filter(field => field.required &&
          query.fields(query.outputType -> field.identity))
        required.subsetOf(fields.map(_.name).toSet)
      }), "QUERY_SNAPSHOT_FIELDS_REQUIRED")
      projection <- DisplayProjectionV2.admitC(definitionidentity, abiversion, list, detailview)
    } yield new Projection(id, resourcetype, component, source, descriptor, summary, detail, summaryop, detailop,
      list.screenId, detailview.screenId, projection)
  }

  private final class Projection[A, B, C](val id: String, val resourceType: String, component: Component, source: ReadSource,
    descriptor: ExchangeDescriptor.Descriptor, summary: Query[A], detail: Query[B],
    summaryop: Target, detailop: Target,
    val listScreen: String, val detailScreen: String, projection: DisplayProjectionV2.Admitted[A, B, C]) extends Admitted {
    def queryC(presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.ListModel] =
      _read_c(summary, summaryop, None).flatMap { rows =>
        projection.projectListC(rows.map(_._1), presentation).flatMap { result =>
          if (result.items.size == rows.size && result.items.zip(rows).forall {
            case (item, (_, resource)) => resource.forall(_ == item.resource)
          })
            Consequence.success(result)
          else _denied_c
        }
      }

    def readC(id: EntityId, presentation: PresentationContext)(using ExecutionContext): Consequence[DisplayProjectionV2.DetailModel] =
      _read_c(detail, detailop, Some(id)).flatMap {
        case Vector((row, resource)) => projection.projectDetailC(row, presentation).flatMap { result =>
          if (result.resource.entityId == id && resource.forall(_ == result.resource)) Consequence.success(result)
          else _denied_c
        }
        case _ => _denied_c
      }

    private def _read_c[T](query: Query[T], operation: Target,
      resourceid: Option[EntityId])(using ExecutionContext): Consequence[Vector[(T, Option[DisplayModel.Resource])]] = {
      component.subsystem
        .flatMap(subsystem => subsystem.runtimeOperationSecurityPolicyC.toOption.map(subsystem -> _)) match {
        case Some((subsystem, policy)) => _read_with_policy_c(query, operation, resourceid, subsystem, policy)
        case None => _denied_c
      }
    }

    private def _read_with_policy_c[T](query: Query[T], operation: Target, resourceid: Option[EntityId],
      subsystem: Subsystem, policy: RuntimeOperationSecurityPolicy)
      (using context: ExecutionContext): Consequence[Vector[(T, Option[DisplayModel.Resource])]] = {
      val read = ExchangeAccess.ManagedRead(source.executor, (binding, _, deadline) => {
        val cursor = source.open(component, subsystem, operation, binding.identity, resourceid, deadline, context)
        new ExchangeAccess.Cursor {
          def next(): Option[Json] = cursor.next()
          def close(): Unit = cursor.close()
        }
      })
      val provider = ExchangeAccess.Provider(descriptor, source.grantSource, source.tenantFor,
        Vector(operation.service.name -> operation.cml), source.policyRevision,
        (subject, binding) => _target_permitted(component, operation, subsystem, policy) &&
          source.permitProjection(subject, binding.identity),
        source.permitField, source.permitTenantRow, source.permitRow, _ => None, Some(read),
        ExchangeAccess.Budget(source.maxRows, source.maxNanos))
      val request = ExchangeAccess.Request(descriptor.identity, descriptor.schemaVersion, query.operation, query.fields)
      ExchangeAccess.readInMode(Some(provider), request, policy.operationMode) match {
        case Right(result) if !result.scanLimitReached =>
          result.rows.foldLeft(Consequence.success(Vector.empty[(T, Option[DisplayModel.Resource])])) { (previous, row) =>
            previous.flatMap { values =>
              try {
                query.decode(row).toOption.filter(_ != null) match {
                  case Some(value) => _snapshot_resource_c(row, source.entityIdField, resourceid)
                    .map(resource => values :+ (value -> resource))
                  case None => _denied_c
                }
              } catch { case NonFatal(_) => _denied_c }
            }
          }
        case _ => _denied_c
      }
    }
  }

  private def _snapshot_resource_c(row: Json, field: Option[String],
    requested: Option[EntityId]): Consequence[Option[DisplayModel.Resource]] = field match {
    case None => Consequence.success(None)
    case Some(name) =>
      val snapshot = for {
        text <- row.hcursor.get[String](name).toOption
        id <- EntityId.parse(text).toOption.filter(_.value == text)
        if requested.forall(_ == id)
        revisionValue <- row.hcursor.downField("revision").focus.flatMap(_.asNumber).flatMap(_.toLong)
        if revisionValue > 0
        revision <- org.simplemodeling.model.datatype.EntityRevision.createC(revisionValue).toOption
      } yield DisplayModel.Resource(id, revision)
      snapshot.map(value => Consequence.success(Some(value))).getOrElse(_denied_c)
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
          .flatMap(service => service.operations.operations.toVector.filter(_.name == binding.operation).map(service -> _))
        (operations, routes) match {
          case (Vector(operation), Vector((service, route))) if operation.kind.equalsIgnoreCase("query") &&
              operation.operationAuthorization.nonEmpty && query.decode != null &&
              _fields_match(descriptor, binding.shape, query.fields) =>
            Consequence.success(Target(service, operation, route))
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
    val suffix = s"${target.service.name}.${target.operation.name}"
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
