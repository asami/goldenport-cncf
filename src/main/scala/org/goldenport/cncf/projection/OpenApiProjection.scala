package org.goldenport.cncf.projection

import org.goldenport.cncf.dataintegration.{ExchangeDescriptor, ExchangeSchemaProjection}
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.naming.NamingConventions
import org.goldenport.datatype.I18nString
import org.goldenport.protocol.spec.{ServiceDefinition, OperationDefinition}

/*
 * @since   Mar.  5, 2026
 *  version May.  8, 2026
 * @version Aug.  8, 2026
 * @author  ASAMI, Tomoharu
 */
object OpenApiProjection {
  private[cncf] def internalExchangeOpenApi(descriptor: ExchangeDescriptor.Descriptor): io.circe.Json =
    ExchangeSchemaProjection.openApi(descriptor)

  import MetaProjectionSupport._

  def projectComponent(component: Component): String = {
    val componentname = component.displayName
    val paths = component.protocol.services.services.flatMap { service =>
      service.operations.operations.toVector.map { op =>
        val path = NamingConventions.toNormalizedPath(componentname, service.name, op.name)
        val method = _infer_method(service.name, op.name)
        val operationid = NamingConventions.toOperationId(componentname, service.name, op.name)
        val summary = _operation_summary(service, op).getOrElse(s"${service.name}.${op.name}")
        val description = _operation_description(service, op)
        s""""${_escape(path)}":{"${method}":{"operationId":"${_escape(operationid)}","summary":"${_escape(summary)}","description":"${_escape(description)}","responses":{"200":{"description":"OK"}}}}"""
      }
    }.mkString(",")
    val aggregates = _json_array_strings(aggregateMetas(component).map(_.name))
    val views = _json_array_views(viewMetas(component))
    val operations = _json_array_operations(operationMetas(component))
    s"""{"openapi":"3.0.0","info":{"title":"${_escape(componentname)} API","version":"0.1.0","x-cncf-aggregate-collections":${aggregates},"x-cncf-view-collections":${views},"x-cncf-operation-definitions":${operations}},"paths":{${paths}}}"""
  }

  private def _trim_i18n(p: Option[I18nString]): Option[String] =
    p.map(_.displayMessage.trim).filter(_.nonEmpty)

  private def _operation_summary(service: ServiceDefinition, op: OperationDefinition): Option[String] =
    _trim_i18n(op.specification.summary).
      orElse(_trim_i18n(op.specification.description)).
      orElse(_trim_i18n(service.specification.summary))

  private def _operation_description(service: ServiceDefinition, op: OperationDefinition): String =
    _trim_i18n(op.specification.description).
      orElse(_trim_i18n(service.specification.description)).
      orElse(_operation_summary(service, op)).
      getOrElse(s"${service.name}.${op.name}")

  private def _infer_method(servicename: String, operationname: String): String = {
    val lowered = operationname.toLowerCase
    if (servicename.toLowerCase == "http" && (lowered == "post" || lowered == "put" || lowered == "delete"))
      lowered
    else if (lowered == "post" || lowered == "put" || lowered == "delete")
      lowered
    else
      "get"
  }

  private def _escape(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

  private def _json_array_strings(xs: Vector[String]): String =
    xs.map(x => s""""${_escape(x)}"""").mkString("[", ",", "]")

  private def _json_array_views(xs: Vector[ViewMeta]): String = {
    val entries = xs.map { x =>
      val names = _json_array_strings(x.viewNames)
      val queries = x.queries.map { q =>
        val expr = q.expression.map(_escape).getOrElse("")
        s"""{"name":"${_escape(q.name)}","expression":"${expr}"}"""
      }.mkString("[", ",", "]")
      val sourceevents = _json_array_strings(x.sourceEvents)
      val searchablefields = _json_array_strings(x.searchableFields)
      val filterfields = _json_array_strings(x.filterFields)
      val sortablefields = _json_array_strings(x.sortableFields)
      val searchmodes = _json_array_strings(x.searchModes)
      val rebuildable = x.rebuildable.getOrElse(false)
      s"""{"name":"${_escape(x.name)}","entityName":"${_escape(x.entityName)}","viewNames":${names},"queries":${queries},"searchableFields":${searchablefields},"filterFields":${filterfields},"sortableFields":${sortablefields},"searchModes":${searchmodes},"defaultSearchMode":"${_escape(x.defaultSearchMode)}","sourceEvents":${sourceevents},"rebuildable":${rebuildable}}"""
    }
    entries.mkString("[", ",", "]")
  }

  private def _json_array_operations(xs: Vector[OperationMeta]): String = {
    val entries = xs.map { x =>
      val parameters = x.parameters.map { p =>
        val required = p.getBoolean("required").getOrElse(false)
        val validation = p.getRecord("validation").map(_json_validation).getOrElse("{}")
        val updatecommands = _json_array_strings(_record_string_vector(p, "updateCommands"))
        val updatevaluecarriers = _json_array_strings(_record_string_vector(p, "updateValueCarriers"))
        s"""{"name":"${_escape(p.getString("name").getOrElse(""))}","datatype":"${_escape(p.getString("datatype").getOrElse(""))}","multiplicity":"${_escape(p.getString("multiplicity").getOrElse(""))}","required":${required},"validation":${validation},"x-textus-confidentiality":"${_escape(p.getString("confidentiality").getOrElse("public"))}","x-textus-update-commands":${updatecommands},"x-textus-update-value-carriers":${updatevaluecarriers}}"""
      }.mkString("[", ",", "]")
      s"""{"name":"${_escape(x.name)}","kind":"${_escape(x.kind)}","inputType":"${_escape(x.inputType)}","outputType":"${_escape(x.outputType)}","inputValueKind":"${_escape(x.inputValueKind)}","parameters":${parameters}}"""
    }
    entries.mkString("[", ",", "]")
  }

  private def _json_validation(p: org.goldenport.record.Record): String = {
    val fields = Vector(
      p.getAny("min").map(x => s"\"min\":${x}"),
      p.getAny("max").map(x => s"\"max\":${x}"),
      p.getAny("step").map(x => s"\"step\":${x}"),
      p.getAny("minLength").map(x => s"\"minLength\":${x}"),
      p.getAny("maxLength").map(x => s"\"maxLength\":${x}"),
      p.getString("pattern").map(x => s"\"pattern\":\"${_escape(x)}\"")
    ).flatten
    fields.mkString("{", ",", "}")
  }

  private def _record_string_vector(
    record: org.goldenport.record.Record,
    key: String
  ): Vector[String] =
    record.getAny(key).toVector.flatMap {
      case xs: Vector[?] => xs.map(_.toString)
      case xs: Seq[?] => xs.toVector.map(_.toString)
      case xs: Array[?] => xs.toVector.map(_.toString)
      case x => Vector(x.toString)
    }
}
