package org.goldenport.cncf.display

import io.circe.Json

private[display] object DisplayV2Json {
  import DisplayProjectionV2.*

  def list(model: ListModel): Json = _model("list", model.screenId, model.title,
    "detailScreenId" -> _text(model.detailScreenId),
    "items" -> _array(model.items)(item => Json.obj(
      "resource" -> _resource(item.resource), "fields" -> _array(item.fields)(_field))))

  def detail(model: DetailModel): Json = _model("detail", model.screenId, model.title,
    "resource" -> _resource(model.resource), "fields" -> _array(model.fields)(_field),
    "group" -> Json.obj("id" -> _text(model.group.id), "title" -> _text(model.group.title),
      "rows" -> _array(model.group.rows)(_row)))

  private def _model(kind: String, screenid: String, title: String, members: (String, Json)*): Json =
    Json.fromFields(Vector("schema" -> _text(modelIdentity), "version" -> Json.fromInt(version),
      "type" -> _text(kind), "screenId" -> _text(screenid), "title" -> _text(title)) ++ members)

  private def _resource(resource: DisplayModel.Resource): Json =
    Json.obj("entityId" -> _text(resource.entityId.value), "revision" -> _text(resource.revision.value.toString))

  private def _row(row: GroupRow): Json = Json.fromFields(Vector(
    "key" -> Json.obj("entityId" -> _text(row.key.entityId.value), "lineNumber" -> Json.fromInt(row.key.lineNumber)),
    "fields" -> _array(row.fields)(_field)
  ) ++ row.action.map(action => "action" -> _action(action)))

  private def _action(action: Action): Json = {
    val availability = action.availability match {
      case DisplayModel.ActionAvailability.Enabled => "enabled"
      case DisplayModel.ActionAvailability.Disabled => "disabled"
      case DisplayModel.ActionAvailability.Hidden => "hidden"
    }
    Json.obj("id" -> _text(action.id), "label" -> _text(action.label), "availability" -> _text(availability),
      "operation" -> Json.obj("componentId" -> _text(action.operation.componentId.name),
        "service" -> _text(action.operation.service), "operation" -> _text(action.operation.operation)),
      "input" -> Json.obj("type" -> _text("quantity"), "unit" -> _text(action.quantity.unit),
        "minimum" -> Json.fromInt(action.quantity.minimum), "maximum" -> Json.fromInt(action.quantity.maximum)))
  }

  private def _field(field: Field): Json =
    Json.obj("id" -> _text(field.id), "label" -> _text(field.label), "value" -> _value(field.value))

  private def _value(value: Value): Json = value match {
    case Value.Text(text) => Json.obj("type" -> _text("text"), "text" -> _text(text))
    case Value.Number(number) => Json.obj("type" -> _text("number"), "number" -> _number(number))
    case Value.Money(amount, currency) => Json.obj("type" -> _text("money"),
      "amount" -> _number(amount), "currency" -> _text(currency.getCurrencyCode))
    case Value.Quantity(amount, unit) => Json.obj("type" -> _text("quantity"),
      "amount" -> _number(amount), "unit" -> _text(unit))
  }

  private def _number(value: BigDecimal): Json = _text(value.bigDecimal.toString)

  private def _text(value: String): Json = Json.fromString(value)

  private def _array[A](values: Vector[A])(encode: A => Json): Json = Json.fromValues(values.map(encode))
}
