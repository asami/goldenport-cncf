package org.goldenport.cncf.display

import cats.data.NonEmptyVector
import org.goldenport.Consequence
import org.goldenport.cncf.action.{ActionCall, ProcedureActionCall, QueryAction}
import org.goldenport.cncf.component.Component
import org.goldenport.http.HttpRequest
import org.goldenport.protocol.{Property, Request}
import org.goldenport.protocol.operation.{OperationRequest, OperationResponse}
import org.goldenport.protocol.spec.{OperationDefinition, OperationDefinitionGroup, ParameterDefinition, RequestDefinition, ResponseDefinition, ServiceDefinition}
import org.goldenport.schema.{DataType, Multiplicity, ValueDomain, XString}
import org.goldenport.value.BaseContent
import org.simplemodeling.model.datatype.EntityId
import scala.util.control.NonFatal

/** Read operations installed only after the component's complete v2 binding set is admitted. */
private[cncf] object DisplayV2Service {
  import DisplayV2Provider.*

  private val _name = "display-v2"

  def prepareC(component: Component, provider: DisplayV2Provider): Consequence[ServiceDefinition] = try {
    provider.bindings(component).flatMap { bindings =>
      if (bindings == null || bindings.isEmpty || bindings.contains(null)) _invalid_c("BINDINGS_REQUIRED")
      else bindings.foldLeft(Consequence.success(Vector.empty[Admitted])) { (acc, binding) =>
        acc.flatMap(previous => binding._admit_c(component).map(previous :+ _))
      }.flatMap { entries =>
        val ids = entries.map(_.id)
        val screens = entries.flatMap(entry => Vector(entry.listScreen, entry.detailScreen))
        if (ids.distinct != ids || screens.distinct != screens) _invalid_c("BINDING_DUPLICATE")
        else Consequence.success(ServiceDefinition(name = _name,
          operations = OperationDefinitionGroup(NonEmptyVector.of[OperationDefinition](
            new ReadOperation(component.componentId.name, entries, false),
            new ReadOperation(component.componentId.name, entries, true)))))
      }
    }
  } catch { case NonFatal(_) => _invalid_c("PROVIDER_INVALID") }

  private final class ReadOperation(componentname: String, entries: Vector[Admitted],
    detail: Boolean) extends DisplayHttpOperation {
    private val _operation = if (detail) "read" else "query"
    private val _properties = Vector("resourceType", "screenId") ++ Option.when(detail)("resourceId")

    val specification: OperationDefinition.Specification = OperationDefinition.Specification(
      name = _operation,
      request = RequestDefinition(_properties.map { name =>
        ParameterDefinition(content = BaseContent.simple(name), kind = ParameterDefinition.Kind.Property,
          domain = ValueDomain(XString, Multiplicity.One))
      }.toList),
      response = ResponseDefinition(result = List(DataType.Named("OperationResponse")))
    )

    private[cncf] def _encode_http_request_c(request: HttpRequest): Consequence[Request] =
      DisplayService._http_shape_c(request, _properties).map { _ =>
        val properties = request.query.fields.filter(field => _properties.contains(field.key))
          .map(field => Property(field.key, field.value.single, None)).toList
        Request.ofHttpRequest(request, componentname, _name, _operation, properties = properties)
      }

    def createOperationRequest(request: Request): Consequence[OperationRequest] = for {
      _ <- DisplayService._request_shape_c(request, componentname, _operation, _properties, _name)
      resourcetype <- DisplayService._property_c(request, "resourceType")
      screen <- DisplayService._property_c(request, "screenId")
      entry <- entries.find(candidate => candidate.resourceType == resourcetype &&
        (if (detail) candidate.detailScreen == screen else candidate.listScreen == screen))
        .map(Consequence.success).getOrElse(_invalid_c("SCREEN_UNDECLARED"))
      resource <- if (detail) DisplayService._property_c(request, "resourceId").flatMap { value =>
        EntityId.parse(value).toOption.filter(_.value == value)
          .map(id => Consequence.success(Some(id))).getOrElse(Consequence.argumentInvalid("DISPLAY_V2_ID_INVALID"))
      } else Consequence.success(None)
    } yield new ReadAction(request, entry, resource)
  }

  private final class ReadAction(val request: Request, entry: Admitted, resource: Option[EntityId]) extends QueryAction {
    def createCall(core: ActionCall.Core): ActionCall = new ReadCall(core, entry, resource)
  }

  private final class ReadCall(val core: ActionCall.Core, entry: Admitted,
    resource: Option[EntityId]) extends ProcedureActionCall {
    def execute(): Consequence[OperationResponse] = for {
      _ <- bind_component_application_datastore_c()
      presentation <- PresentationContextRuntime.project(executionContext)
        .map(Consequence.success).getOrElse(PresentationContext.createC())
      response <- resource match {
        case Some(id) => entry.readC(id, presentation)(using executionContext).map(DisplayV2Json.detail)
        case None => entry.queryC(presentation)(using executionContext).map(DisplayV2Json.list)
      }
    } yield OperationResponse.Json(response)
  }
}
