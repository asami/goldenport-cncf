package org.goldenport.cncf.dataintegration

import java.time.{Instant, LocalDate}
import org.goldenport.Consequence
import org.goldenport.cncf.component.*
import org.goldenport.cncf.operation.{CmlOperationDefinition, CmlOperationField}
import org.goldenport.cncf.testutil.TestComponentFactory
import org.goldenport.protocol.{Protocol, Request}
import org.goldenport.protocol.operation.OperationRequest
import org.goldenport.protocol.spec.*
import org.goldenport.record.Record
import org.goldenport.schema.{Column, DataType, Multiplicity, Schema, ValueDomain, WebColumn, WebValidationHints, XString}
import org.goldenport.value.BaseContent

private[dataintegration] object ExchangeSchemaFixture {
  import ExchangeDescriptor.*

  val provider: ComponentId = ComponentId("org.goldenport.fixture.Sales")
  val amount: BigDecimal = BigDecimal("2900.00010000000000000000001")
  val orderDate: LocalDate = LocalDate.parse("2026-12-22")
  val observedAt: Instant = Instant.parse("2026-12-22T23:15:30.123456789Z")

  private val _order_id_constraints = WebValidationHints(minLength = Some(1), maxLength = Some(20))

  private val _order = ShapeDeclaration(
    "SalesOrder",
    Schema(Vector(
      _column("id", XString, hints = _order_id_constraints),
      _column("total", DataType.Named("Money")),
      _column("orderDate", DataType.Named("LocalDate")),
      _column("observedAt", DataType.Named("Instant")),
      _column("status", DataType.Named("Code")),
      _column("customer", DataType.Named("Reference")),
      _column("memo", XString, Multiplicity.ZeroOne),
      _column("lines", DataType.Named("SalesLine"), Multiplicity.Range(1, 5)),
      _column("privateNote", XString),
      _column("undeclaredField", XString)
    )),
    Vector(
      FieldSelection("sales-order-id", "id", Some("orderId")),
      FieldSelection("total", "total"),
      FieldSelection("order-date", "orderDate"),
      FieldSelection("observed-at", "observedAt"),
      FieldSelection("status", "status", semanticType = Some(ValueType.Code("sales-order-status"))),
      FieldSelection("customer", "customer", semanticType = Some(ValueType.Reference("sales.Customer"))),
      FieldSelection("memo", "memo"),
      FieldSelection("lines", "lines"),
      FieldSelection("note", "privateNote")
    ),
    exclusions = Vector("privateNote"),
    key = Vector("sales-order-id")
  )

  private val _line = ShapeDeclaration(
    "SalesLine",
    Schema(Vector(_column("id", XString), _column("quantity", DataType.Named("Quantity")))),
    Vector(FieldSelection("line-id", "id", Some("lineId")), FieldSelection("quantity", "quantity")),
    key = Vector("line-id")
  )

  val declaration: Declaration = Declaration(
    provider, "sales-order-exchange", 2, "SalesOrder", "tenant",
    SourceSchema("SalesOrder", "phase-126-synthetic-schema", Vector(_order, _line)),
    Vector(
      OperationBinding("document-preview", Role.Document, Direction.Output, "sales", "preview", "SalesOrder"),
      OperationBinding("document-preview-request", Role.Document, Direction.Input, "sales", "preview", "SalesOrder"),
      OperationBinding("product-snapshot", Role.DataProduct, Direction.Output, "sales", "snapshot", "SalesOrder")
    )
  )

  val source: Record = Record.data(
    "id" -> "SO-001",
    "total" -> Record.data("amount" -> amount, "currency" -> "JPY"),
    "orderDate" -> orderDate,
    "observedAt" -> observedAt,
    "status" -> Record.data("code" -> "OPEN", "system" -> "sales-order-status"),
    "customer" -> Record.data("id" -> "C-014", "target" -> "sales.Customer"),
    "lines" -> Vector(
      Record.data("id" -> "002", "quantity" -> Record.data("amount" -> BigDecimal("1"), "unit" -> "EA")),
      Record.data("id" -> "001", "quantity" -> Record.data("amount" -> BigDecimal("2.50"), "unit" -> "EA"))
    ),
    "privateNote" -> "excluded",
    "undeclaredField" -> "internal"
  )

  private val _cml_fields = Vector(
    CmlOperationField("id", "String", validation = _order_id_constraints),
    CmlOperationField("total", "Money"),
    CmlOperationField("orderDate", "Date"),
    CmlOperationField("observedAt", "Instant"),
    CmlOperationField("status", "Code"),
    CmlOperationField("customer", "Reference"),
    CmlOperationField("memo", "String", "?"),
    CmlOperationField("lines", "SalesLine", "1..5"),
    CmlOperationField("privateNote", "String", confidentiality = Some("secret")),
    CmlOperationField("undeclaredField", "String", confidentiality = Some("internal"))
  )

  val definitions: Vector[CmlOperationDefinition] = Vector(
    CmlOperationDefinition("preview", "QUERY", inputType = "SalesOrder", outputType = "SalesOrder",
      inputValueKind = "QUERY_VALUE", parameters = _cml_fields, resultFields = _cml_fields),
    CmlOperationDefinition("sales.snapshot", "QUERY", inputType = "Unit", outputType = "SalesOrder",
      inputValueKind = "QUERY_VALUE", resultFields = _cml_fields)
  )

  def component(operations: Vector[CmlOperationDefinition] = definitions): Component = {
    val subsystem = TestComponentFactory.emptySubsystem("sales")
    val factory = new Component.SinglePrimaryBundleFactory {
      override protected def create_Component(params: ComponentCreate): Component =
        new Component {
          override def operationDefinitions: Vector[CmlOperationDefinition] = operations
        }

      override protected def create_Core(params: ComponentCreate, comp: Component): Component.Core =
        Component.Core.create(
          provider.name, provider, ComponentInstanceId.default(provider),
          Protocol(services = ServiceDefinitionGroup(Vector(SalesService))), this
        )
    }
    factory.create(ComponentCreate(subsystem = subsystem, origin = ComponentOrigin.Repository("synthetic"))).primary
  }

  private def _column(
    name: String,
    datatype: DataType,
    multiplicity: Multiplicity = Multiplicity.One,
    hints: WebValidationHints = WebValidationHints.empty
  ): Column =
    Column(BaseContent.simple(name), ValueDomain(datatype, multiplicity), web = WebColumn(validation = hints))

  private object SalesService extends ServiceDefinition {
    val specification = ServiceDefinition.Specification.Builder("sales")
      .operation(new ExchangeOperation("preview"))
      .operation(new ExchangeOperation("snapshot"))
      .build()
  }

  private final class ExchangeOperation(operationname: String) extends OperationDefinition {
    val specification = OperationDefinition.Specification.Builder(operationname).build()

    override def createOperationRequest(req: Request): Consequence[OperationRequest] =
      Consequence.notImplemented("schema fixture has no operation implementation")
  }
}
