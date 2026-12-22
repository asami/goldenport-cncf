package org.goldenport.cncf.projection

import org.goldenport.record.Record
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.naming.NamingConventions

/*
 * @since   Mar.  5, 2026
 *  version May. 31, 2026
 * @version Jul. 23, 2026
 * @author  ASAMI, Tomoharu
 */
object DescribeProjection {
  import MetaProjectionSupport._

  def project(base: Component, selector: Option[String] = None): Record =
    resolve(base, selector) match {
      case Target.Subsystem(components, name) =>
        Record.data(
          "type" -> "subsystem",
          "name" -> name,
          "authorizationPolicies" -> AuthorizationPolicyProjection.project(components, name),
          "ruleSets" -> RuleSetProjectionSupport.ruleSets(components),
          "components" -> components.map(component_record)
        )
      case Target.ComponentTarget(component) =>
        val services = component.protocol.services.services.sortBy(_.name)
        val artifact = artifact_record(component)
        val componentlets = component.effectiveComponentDescriptors
          .flatMap(_.componentlets)
          .sortBy(_.name)
          .map { x =>
            Record.data(
              "name" -> x.name,
              "kind" -> x.kind.getOrElse(""),
              "isPrimary" -> x.isPrimary.getOrElse(false),
              "archiveScope" -> x.archiveScope.getOrElse(""),
              "implementationClass" -> x.implementationClass.getOrElse(""),
              "factoryObject" -> x.factoryObject.getOrElse("")
            )
          }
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
          Record.dataAuto(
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
            "parameters" -> x.parameters,
            "childEntityBindings" -> x.childEntityBindings,
            "associationBinding" -> x.associationBinding,
            "imageBinding" -> x.imageBinding
          )
        }
        val relationships = component.relationshipDefinitions.map(relationship_definition_record).sortBy(_.getString("name").getOrElse(""))
        val entitycollections = entityCollectionRecords(component)
        Record.data(
          "type" -> "component",
          "name" -> component.name,
          "origin" -> user_origin_label(component.origin.label),
          "artifact" -> artifact,
          "summary" -> s"Component ${component.name}",
          "componentlets" -> componentlets,
          "services" -> services.map(service_record),
          "aggregates" -> aggregates,
          "views" -> views,
          "relationshipDefinitions" -> relationships,
          "entityCollections" -> entitycollections,
          "authorizationPolicies" -> AuthorizationPolicyProjection.project(Vector(component), component.subsystem.map(_.name).getOrElse(component.name)),
          "operationDefinitions" -> operationdefs
        )
      case Target.ServiceTarget(component, service) =>
        val operations = service.operations.operations.toVector.sortBy(_.name)
        Record.data(
          "type" -> "service",
          "name" -> s"${component.name}.${service.name}",
          "summary" -> s"Service ${service.name}",
          "operations" -> operations.map(operation_record(service, _))
        )
      case Target.OperationTarget(component, service, operation) =>
        val childentitybindings = operation_child_entity_bindings(component, operation).map(child_entity_binding_record)
        val associationbinding = operation_association_binding(component, operation).map(association_binding_record)
        val imagebinding = operation_image_binding(component, operation).map(image_binding_record)
        Record.dataAuto(
          "type" -> "operation",
          "name" -> s"${component.name}.${service.name}.${operation.name}",
          "summary" -> s"Operation ${service.name}.${operation.name}",
          "arguments" -> operation_parameter_records(component, operation),
          "returns" -> render_operation_returns(operation),
          "commandExecution" -> component.operationDefinitions
            .find(x => NamingConventions.equivalentByNormalized(x.name, operation.name))
            .map(x => Record.data(
              "commandKind" -> x.commandKind,
              "commandExecutionProperties" -> x.commandExecutionProperties,
              "commandExecutionPolicy" -> x.commandExecutionPolicyRecord,
              "effectiveCommandExecutionMode" -> x.effectiveCommandExecutionPolicy.modeLabel,
              "jobDefinitionRef" -> x.jobDefinitionRef
            )),
          "evaluation" -> component.operationDefinitions
            .find(x => NamingConventions.equivalentByNormalized(x.name, operation.name))
            .flatMap(_.evaluation)
            .map(_.toRecord),
          "childEntityBindings" -> childentitybindings,
          "associationBinding" -> associationbinding,
          "imageBinding" -> imagebinding
        )
      case Target.NotFound(target) =>
        Record.data(
          "type" -> "error",
          "name" -> target.getOrElse("unknown"),
          "summary" -> "target not found"
        )
    }
}

private[projection] object RuleSetProjectionSupport {
  def ruleSets(components: Vector[Component]): Vector[Record] =
    components.headOption
      .flatMap(_.subsystem)
      .flatMap(_.descriptor)
      .map(_.ruleSets.map(RuleProjection.project))
      .getOrElse(Vector.empty)
}
