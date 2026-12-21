package org.goldenport.cncf.dataintegration

import io.circe.Json
import org.goldenport.record.Record

private[cncf] object ExchangeSchemaProjection {
  import ExchangeDescriptor.*

  def schema(descriptor: Descriptor): Record = {
    val shapeindices = descriptor.shapes.zipWithIndex.map { case (shape, index) => shape.name -> index.toString }.toMap
    Record.data(
      "provider" -> descriptor.provider.name,
      "identity" -> descriptor.identity,
      "schemaVersion" -> descriptor.schemaVersion,
      "subject" -> descriptor.subject,
      "tenantScope" -> descriptor.tenantScope,
      "sourceSchema" -> descriptor.sourceIdentity,
      "sourceProvenance" -> descriptor.sourceProvenance,
      "operations" -> descriptor.operations.map(binding => Record.data(
        "identity" -> binding.identity, "role" -> binding.role.toString, "direction" -> binding.direction.toString,
        "service" -> binding.service, "operation" -> binding.operation, "shape" -> binding.shape
      )),
      "shapes" -> descriptor.shapes.map(shape => Record.data(
        "name" -> shape.name,
        "key" -> shape.key,
        "fields" -> shape.fields.map(field => Record.data(
          "identity" -> field.identity,
          "source" -> field.source,
          "name" -> field.name,
          "required" -> field.required,
          "confidentiality" -> field.confidentiality.label,
          "schema" -> _record_value(_field(field, "#/shapes/", shapeindices))
        ))
      ))
    )
  }

  def openApi(descriptor: Descriptor): Json = {
    val prefix = "#/components/schemas/"
    Json.obj(
      "openapi" -> Json.fromString("3.1.0"),
      "info" -> Json.obj("title" -> Json.fromString(descriptor.identity), "version" -> Json.fromString(descriptor.schemaVersion.toString)),
      "paths" -> Json.obj(),
      "x-cncf-exchange-operations" -> Json.arr(descriptor.operations.map(binding =>
        _operation(binding, _reference(binding.shape, prefix))
      )*),
      "components" -> Json.obj("schemas" -> Json.obj(descriptor.shapes.map(shape =>
        shape.name -> _object(shape, prefix))*))
    )
  }

  def mcp(descriptor: Descriptor): Json = {
    val prefix = "#/$defs/"
    val bindings = descriptor.operations.groupBy(x => (x.service, x.operation)).toVector.sortBy(_._1)
    Json.arr(bindings.map { case ((service, operation), entries) =>
      val schemas = entries.sortBy(_.identity).map { binding =>
        val root = descriptor.shape(binding.shape)
        val key = if (binding.direction == Direction.Input) "inputSchema" else "outputSchema"
        val schema = _object(root, prefix).deepMerge(Json.obj(
          "$defs" -> Json.obj(_reachable(descriptor, root).filterNot(_.name == root.name).map(shape =>
            shape.name -> _object(shape, prefix))*)
        ))
        key -> schema
      }
      Json.obj((Vector(
        "name" -> Json.fromString(s"${descriptor.provider.name}.$service.$operation")
      ) ++ schemas)*)
    }*)
  }

  private def _record_value(json: Json): Any =
    json.fold(
      None,
      flag => flag,
      number => number.toBigDecimal.get,
      text => text,
      _.map(_record_value),
      obj => Record.create(obj.toVector.map { case (key, value) => key -> _record_value(value) })
    )

  private def _reachable(descriptor: Descriptor, root: Shape): Vector[Shape] = {
    val pending = scala.collection.mutable.Queue(root)
    val visited = scala.collection.mutable.Set.empty[String]
    while (pending.nonEmpty) {
      val shape = pending.dequeue()
      if (visited.add(shape.name)) {
        shape.fields.foreach { field =>
          field.valueType match {
            case ValueType.ObjectValue(target) => pending.enqueue(descriptor.shape(target))
            case _ => ()
          }
        }
      }
    }
    descriptor.shapes.filter(shape => visited(shape.name))
  }

  private def _operation(binding: OperationBinding, schema: Json): Json = {
    val direction = binding.direction match {
      case Direction.Input => "requestBody"
      case Direction.Output => "response"
    }
    Json.obj(
      "identity" -> Json.fromString(binding.identity),
      "service" -> Json.fromString(binding.service),
      "operation" -> Json.fromString(binding.operation),
      "role" -> Json.fromString(binding.role.toString),
      direction -> Json.obj("content" -> Json.obj("application/json" -> Json.obj("schema" -> schema)))
    )
  }

  private def _object(shape: Shape, prefix: String): Json =
    _closed_object(shape.fields.map(field => field.name -> _field(field, prefix)),
      shape.fields.filter(_.required).map(_.name)).deepMerge(Json.obj(
      "x-cncf-key" -> Json.arr(shape.key.map(Json.fromString)*)
    ))

  private def _field(field: Field, prefix: String, referencenames: Map[String, String] = Map.empty): Json = {
    val hints = field.constraints
    val constraints = Vector(
      hints.min.map("minimum" -> Json.fromBigDecimal(_)),
      hints.max.map("maximum" -> Json.fromBigDecimal(_)),
      hints.step.map("multipleOf" -> Json.fromBigDecimal(_)),
      hints.minLength.map("minLength" -> Json.fromInt(_)),
      hints.maxLength.map("maxLength" -> Json.fromInt(_))
    ).flatten
    val scalar = _type(field.valueType, prefix, referencenames).deepMerge(Json.obj(constraints*))
    val value = field.cardinality match {
      case Cardinality.Ordered(min, max) => Json.obj((Vector(
        "type" -> Json.fromString("array"),
        "items" -> scalar,
        "minItems" -> Json.fromInt(min)
      ) ++ max.map("maxItems" -> Json.fromInt(_)))*)
      case _ => scalar
    }
    value.deepMerge(Json.obj("x-cncf-field-id" -> Json.fromString(field.identity)))
  }

  private def _type(value: ValueType, prefix: String, referencenames: Map[String, String]): Json = value match {
    case ValueType.Text => _scalar("string")
    case ValueType.BooleanValue => _scalar("boolean")
    case ValueType.Integer => _scalar("integer")
    case ValueType.Decimal => _scalar("number")
    case ValueType.Date => _format("date")
    case ValueType.Instant => _format("date-time")
    case ValueType.Money => _tagged("money", "amount", _scalar("number"), "currency",
      Json.obj("type" -> Json.fromString("string"), "pattern" -> Json.fromString("^[A-Z]{3}$")))
    case ValueType.Quantity => _tagged("quantity", "amount", _scalar("number"), "unit", _nonempty_text)
    case ValueType.Code(system) => _tagged("code", "code", _nonempty_text, "system", _literal(system))
    case ValueType.Reference(target) => _tagged("reference", "id", _nonempty_text, "target", _literal(target))
    case ValueType.ObjectValue(shape) => _reference(referencenames.getOrElse(shape, shape), prefix)
  }

  private def _tagged(kind: String, value: String, schema: Json, tag: String, tagschema: Json): Json =
    _closed_object(Vector(value -> schema, tag -> tagschema), Vector(value, tag))
      .deepMerge(Json.obj("x-cncf-value-type" -> Json.fromString(kind)))

  private def _closed_object(fields: Vector[(String, Json)], required: Vector[String]): Json =
    Json.obj(
      "type" -> Json.fromString("object"),
      "properties" -> Json.obj(fields*),
      "required" -> Json.arr(required.map(Json.fromString)*),
      "additionalProperties" -> Json.False
    )

  private def _literal(value: String): Json =
    Json.obj("type" -> Json.fromString("string"), "const" -> Json.fromString(value))

  private def _nonempty_text: Json =
    Json.obj("type" -> Json.fromString("string"), "minLength" -> Json.fromInt(1))

  private def _format(format: String): Json =
    Json.obj("type" -> Json.fromString("string"), "format" -> Json.fromString(format))

  private def _reference(name: String, prefix: String): Json =
    Json.obj("$ref" -> Json.fromString(prefix + name))

  private def _scalar(name: String): Json = Json.obj("type" -> Json.fromString(name))
}
