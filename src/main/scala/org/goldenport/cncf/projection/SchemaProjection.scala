package org.goldenport.cncf.projection

import org.goldenport.cncf.dataintegration.{ExchangeDescriptor, ExchangeSchemaProjection}
import org.goldenport.record.Record
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.naming.NamingConventions

/*
 * @since   Mar.  5, 2026
 *  version May.  7, 2026
 * @version Jul. 23, 2026
 * @author  ASAMI, Tomoharu
 */
object SchemaProjection {
  private[cncf] def internalExchangeSchema(descriptor: ExchangeDescriptor.Descriptor): Record =
    ExchangeSchemaProjection.schema(descriptor)

  import MetaProjectionSupport._

  def project(base: Component, selector: Option[String] = None): Record =
    resolve(base, selector) match {
      case Target.Subsystem(components, name) =>
        Record.data(
          "type" -> "schema",
          "name" -> name,
          "authorizationPolicies" -> AuthorizationPolicyProjection.project(components, name),
          "ruleSets" -> RuleSetProjectionSupport.ruleSets(components),
          "components" -> components.map { component =>
            project(base, Some(component.name))
          }
        )
      case Target.ComponentTarget(component) =>
        val services = component.protocol.services.services.sortBy(_.name)
        val artifact = artifact_record(component)
        val aggregates = aggregateMetas(component).map { x =>
          Record.data(
            "name" -> x.name,
            "entityName" -> x.entityName
          )
        }
        val views = viewMetas(component).map { x =>
          Record.data(
            "name" -> x.name,
            "entityName" -> x.entityName,
            "viewNames" -> x.viewNames,
            "queries" -> x.queries.map(q => Record.data("name" -> q.name, "expression" -> q.expression.getOrElse(""))),
            "searchableFields" -> x.searchableFields,
            "filterFields" -> x.filterFields,
            "sortableFields" -> x.sortableFields,
            "searchModes" -> x.searchModes,
            "defaultSearchMode" -> x.defaultSearchMode,
            "sourceEvents" -> x.sourceEvents,
            "rebuildable" -> x.rebuildable.getOrElse(false)
          )
        }
        val operationdefs = operationMetas(component).map { x =>
          Record.data(
            "name" -> x.name,
            "kind" -> x.kind,
            "inputType" -> x.inputType,
            "outputType" -> x.outputType,
            "inputValueKind" -> x.inputValueKind,
            "visibility" -> x.visibility,
            "commandKind" -> x.commandKind,
            "commandExecutionProperties" -> x.commandExecutionProperties,
            "commandExecutionPolicy" -> x.commandExecutionPolicy,
            "effectiveCommandExecutionMode" -> x.effectiveCommandExecutionMode,
            "commandExecutionPolicySource" -> x.commandExecutionPolicySource,
            "jobDefinitionRef" -> x.jobDefinitionRef,
            "evaluation" -> x.evaluation,
            "parameters" -> x.parameters
          )
        }
        val entitycollections = entityCollectionRecords(component)
        Record.data(
          "type" -> "schema",
          "targetType" -> "component",
          "name" -> component.name,
          "origin" -> user_origin_label(component.origin.label),
          "artifact" -> artifact,
          "services" -> services.map { service =>
            project(base, Some(s"${component.name}.${service.name}"))
          },
          "entityCollections" -> entitycollections,
          "aggregateCollections" -> aggregates,
          "viewCollections" -> views,
          "authorizationPolicies" -> AuthorizationPolicyProjection.project(Vector(component), component.subsystem.map(_.name).getOrElse(component.name)),
          "operationDefinitions" -> operationdefs
        )
      case Target.ServiceTarget(component, service) =>
        val operations = service.operations.operations.toVector.sortBy(_.name)
        Record.data(
          "type" -> "schema",
          "targetType" -> "service",
          "name" -> s"${component.name}.${service.name}",
          "operations" -> operations.map { op =>
            project(base, Some(s"${component.name}.${service.name}.${op.name}"))
          }
        )
      case Target.OperationTarget(component, service, operation) =>
        Record.dataAuto(
          "type" -> "schema",
          "targetType" -> "operation",
          "name" -> s"${component.name}.${service.name}.${operation.name}",
          "request" -> Record.data(
            "parameters" -> operation_parameter_records(component, operation)
          ),
          "response" -> Record.data(
            "result" -> render_operation_returns(operation)
          ),
          "evaluation" -> component.operationDefinitions
            .find(x => NamingConventions.equivalentByNormalized(x.name, operation.name))
            .flatMap(_.evaluation)
            .map(_.toRecord)
        )
      case Target.NotFound(target) =>
        Record.data(
          "type" -> "error",
          "name" -> target.getOrElse("unknown"),
          "summary" -> "target not found"
        )
    }
}
