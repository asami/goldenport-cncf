package org.goldenport.cncf.display

import java.util.Currency
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.dataintegration.SalesOrderExchangeViews.{Detail, Line, Summary}

/** Hand-written producer registration for the local Phase 126 acceptance fixture. */
private[cncf] object SalesOrderDisplayFixture {
  import DisplayProjectionV2.*

  private val _jpy = Currency.getInstance("JPY")
  private val _number = Label("sales-order.number", "Order number", Map("ja" -> "受注番号"))
  private val _count = Label("sales-order.line-count", "Line count", Map("ja" -> "明細数"))
  private val _total = Label("sales-order.total", "Total", Map("ja" -> "合計"))
  private val _fields = Vector[FieldBinding[Summary]](
    FieldBinding("order-number", _number, ValueKind.Text, x => Value.Text(x.number)),
    FieldBinding("line-count", _count, ValueKind.Number, x => Value.Number(BigDecimal(x.lineCount))),
    FieldBinding("total", _total, ValueKind.Money, x => Value.Money(BigDecimal(x.total), _jpy)))
  private val _line_fields = Vector[FieldBinding[Line]](
    FieldBinding("line-number", Label("sales-order.line-number", "Line number", Map("ja" -> "行番号")),
      ValueKind.Number, x => Value.Number(BigDecimal(x.number))),
    FieldBinding("sku", Label("sales-order.sku", "SKU", Map.empty), ValueKind.Text, x => Value.Text(x.sku)),
    FieldBinding("unit-price", Label("sales-order.unit-price", "Unit price", Map("ja" -> "単価")),
      ValueKind.Money, x => Value.Money(BigDecimal(x.unitPrice), _jpy)),
    FieldBinding("quantity", Label("sales-order.quantity", "Quantity", Map("ja" -> "数量")),
      ValueKind.Quantity, x => Value.Quantity(BigDecimal(x.quantity), "EA")),
    FieldBinding("subtotal", Label("sales-order.subtotal", "Subtotal", Map("ja" -> "小計")),
      ValueKind.Money, x => Value.Money(BigDecimal(x.subtotal), _jpy)))

  def projectC(summary: Summary, detail: Detail, locale: String): Consequence[(ListModel, DetailModel)] =
    for {
      context <- PresentationContext.createC(locale = Some(locale))
      projection <- _projection_c
      listmodel <- projection.projectListC(Vector(summary), context)
      detailmodel <- projection.projectDetailC(detail, context)
    } yield listmodel -> detailmodel

  def refreshC(expected: DisplayModel.Resource, observed: DetailModel): Consequence[Refresh] =
    _projection_c.flatMap(_.refreshC(expected, observed))

  private def _resource(value: Summary): DisplayModel.Resource =
    DisplayModel.Resource(value.id, value.revision)

  private def _projection_c: Consequence[Admitted[Summary, Detail, Line]] = {
    val list = ListDefinition("sales-order-list", Label("sales-order.list", "Orders", Map("ja" -> "受注一覧")),
      "sales-order-detail", RowBinding[Summary](_resource, _fields))
    val details = RowBinding[Detail](x => _resource(x.summary), _fields.map(field =>
      FieldBinding[Detail](field.id, field.label, field.kind, x => field.read(x.summary))))
    val action = ActionBinding[Line]("change-line-quantity",
      Label("sales-order.change-quantity", "Change quantity", Map("ja" -> "数量を変更")),
      DisplayBusinessOperation.OperationReference(ComponentId("org.goldenport.fixture.Sales"),
        "sales", "changeLineQuantity"), QuantityInput("EA", 1, 99),
      _ => DisplayModel.ActionAvailability.Enabled)
    val group = GroupBinding[Detail, Line]("lines", Label("sales-order.lines", "Line items", Map("ja" -> "明細")),
      _.lines, _.number, _line_fields, Some(action))
    val detail = DetailDefinition("sales-order-detail", Label("sales-order.detail", "Order", Map("ja" -> "受注")),
      details, group)
    admitC(definitionIdentity, version, list, detail)
  }
}
