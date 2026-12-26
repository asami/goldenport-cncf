package fixture.displayv2

import io.circe.Json
import cats.data.NonEmptyVector
import java.util.Currency
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicInteger
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentId, ComponentInstanceId}
import org.goldenport.cncf.config.RuntimeOperationSecurityPolicy
import org.goldenport.cncf.dataintegration.ExchangeDescriptor.*
import org.goldenport.cncf.display.{DisplayModel, DisplayProjectionV2, DisplayV2Provider}
import org.goldenport.cncf.operation.{CmlOperationDefinition, CmlOperationField}
import org.goldenport.cncf.security.{OperationAuthorizationProvider, OperationAuthorizationRule}
import org.goldenport.protocol.Request
import org.goldenport.protocol.operation.OperationRequest
import org.goldenport.protocol.spec.OperationDefinition
import org.goldenport.protocol.Protocol
import org.goldenport.protocol.spec.{OperationDefinitionGroup, ServiceDefinition, ServiceDefinitionGroup, RequestDefinition, ResponseDefinition}
import org.goldenport.schema.{DataType, Schema, Column, ValueDomain, Multiplicity, XString}
import org.goldenport.value.BaseContent
import org.simplemodeling.model.datatype.{EntityId, EntityRevision}

final class FixtureComponent extends Component {
  private val _queries = new AtomicInteger()
  def queryCount: Int = _queries.get()
  def observeQuery(): Unit = { _queries.incrementAndGet(); () }

  override def operationDefinitions: Vector[CmlOperationDefinition] = Vector("summary", "detail").map { op =>
    CmlOperationDefinition("sales." + op, "QUERY", inputType = "Unit", outputType = "Order",
      inputValueKind = "QUERY_VALUE", resultFields = Vector(CmlOperationField("id", "String"),
        CmlOperationField("number", "String"), CmlOperationField("revision", "Integer"),
        CmlOperationField("total", "Money"), CmlOperationField("lines", "OrderLine", "1..5")),
      operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true, roles = Vector("reader"))))
  }
}

final class FixtureFactory extends Component.PrimaryComponentFactory {
  protected def create_Component(params: ComponentCreate): Component = new FixtureComponent
  protected def create_Core(params: ComponentCreate, comp: Component): Component.Core = {
    val id = ComponentId("org.example.DisplayFixture")
    val response = ResponseDefinition(result = List(DataType.Named("OperationResponse")))
    val service = ServiceDefinition("sales", "summary", RequestDefinition(), response)
    val detail = ServiceDefinition("sales", "detail", RequestDefinition(), response)
    val combined = ServiceDefinition(name = "sales", operations = OperationDefinitionGroup(NonEmptyVector.of(
      new RouteProtectedOperation(service.operations.operations.head), detail.operations.operations.head)))
    Component.Core.create(id.name, id, ComponentInstanceId.default(id),
      Protocol(services = ServiceDefinitionGroup(Vector(combined))), this)
  }
}

private final class RouteProtectedOperation(delegate: OperationDefinition)
    extends OperationDefinition with OperationAuthorizationProvider {
  val specification = delegate.specification
  def createOperationRequest(request: Request): Consequence[OperationRequest] =
    delegate.createOperationRequest(request)
  def operationAuthorization(policy: RuntimeOperationSecurityPolicy): OperationAuthorizationRule =
    OperationAuthorizationRule(requireAuthenticated = true, roles = Vector("reader"), capabilities = Vector("route-read"))
}

class FixtureProvider extends DisplayV2Provider {
  import DisplayProjectionV2.*
  private final case class Summary(resource: DisplayModel.Resource, number: String, amount: BigDecimal)
  private final case class Detail(summary: Summary, lines: Vector[Line])
  private final case class Line(number: Int, quantity: BigDecimal)
  private val _jpy = Currency.getInstance("JPY")
  protected def summary_output_Type: String = "Order"

  def bindings(component: Component): Consequence[Vector[DisplayV2Provider.Binding]] = {
    val id = "single-global-entity-ec1_6_textus_8_artscene_8_facility-0-stable"
    val row = Json.obj("id" -> Json.fromString(id), "number" -> Json.fromString("SO-001"),
      "revision" -> Json.fromInt(2),
      "total" -> Json.obj("amount" -> Json.fromInt(4100), "currency" -> Json.fromString("JPY")),
      "lines" -> Json.arr(_line(1, 3), _line(2, 1)))
    val ordercolumns = Vector(_column("id", XString), _column("number", XString),
      _column("revision", DataType.Named("Integer")), _column("total", DataType.Named("Money")),
      _column("lines", DataType.Named("OrderLine"), Multiplicity.Range(1, 5)))
    val linecolumns = Vector(_column("number", DataType.Named("Integer")), _column("quantity", DataType.Named("Quantity")))
    val shape = ShapeDeclaration("Order", Schema(ordercolumns),
      Vector("id", "number", "revision", "total", "lines").map(name => FieldSelection(name, name)), key = Vector("id"))
    val lineshape = ShapeDeclaration("OrderLine", Schema(linecolumns),
      Vector("number", "quantity").map(name => FieldSelection(name, name)), key = Vector("number"))
    val operations = Vector(OperationBinding("summary", Role.DataProduct, Direction.Output, "sales", "summary", "Order"),
      OperationBinding("detail", Role.Document, Direction.Output, "sales", "detail", "Order"))
    val declaration = Declaration(component.componentId, "order-view", 2, "Order", "tenant",
      SourceSchema("Order", "packaged-fixture", Vector(shape, lineshape)), operations)
    val source = DisplayV2Provider.Source(declaration, "consumer", _ => Some("tenant"), () => "1",
      (subject, _) => subject.subjectId != "projection-denied",
      (subject, _, field) => subject.subjectId != "field-denied" || field.identity != "total",
      (_, _) => true, (subject, _) => subject.subjectId != "row-denied", ForkJoinPool.commonPool(),
      (_, resourceid, _) => new DisplayV2Provider.Cursor {
        component.asInstanceOf[FixtureComponent].observeQuery()
        private var _pending = resourceid.forall(_.value == id)
        def next(): Option[Json] = if (_pending) { _pending = false; Some(row) } else None
        def close(): Unit = ()
      }, 10, 1000000000L)
    val fields = Set("id", "number", "revision", "total").map("Order" -> _)
    val detailfields = fields ++ Set("Order" -> "lines", "OrderLine" -> "number", "OrderLine" -> "quantity")
    val summary = DisplayV2Provider.Query("summary", summary_output_Type, fields, _summary_c)
    val detail = DisplayV2Provider.Query("detail", "Order", detailfields, _detail_c)
    val label = Label("order", "Order", Map("ja" -> "受注"))
    val number = FieldBinding[Summary]("number", label, ValueKind.Text, value => Value.Text(value.number))
    val total = FieldBinding[Summary]("total", Label("total", "Total", Map.empty),
      ValueKind.Money, value => Value.Money(value.amount, _jpy))
    val list = ListDefinition("order-list", label, "order-detail", RowBinding[Summary](_.resource, Vector(number, total)))
    val detailrow = RowBinding[Detail](_.summary.resource, Vector(number, total).map { field =>
      FieldBinding[Detail](field.id, field.label, field.kind, value => field.read(value.summary))
    })
    val quantity = FieldBinding[Line]("quantity", Label("quantity", "Quantity", Map.empty),
      ValueKind.Quantity, line => Value.Quantity(line.quantity, "EA"))
    val group = GroupBinding[Detail, Line]("lines", label, _.lines, _.number, Vector(quantity), None)
    val detailView = DetailDefinition("order-detail", label, detailrow, group)
    Consequence.success(Vector(DisplayV2Provider.binding("order", "Order", definitionIdentity, version,
      source, summary, detail, list, detailView)))
  }

  private def _column(name: String, datatype: DataType, multiplicity: Multiplicity = Multiplicity.One): Column =
    Column(BaseContent.simple(name), ValueDomain(datatype, multiplicity))

  private def _line(number: Int, quantity: Int): Json =
    Json.obj("number" -> Json.fromInt(number), "quantity" -> Json.obj(
      "amount" -> Json.fromInt(quantity), "unit" -> Json.fromString("EA")))

  private def _summary_c(row: Json): Consequence[Summary] = Consequence {
    val cursor = row.hcursor
    val id = EntityId.parse(cursor.get[String]("id").toOption.get).toOption.get
    val revision = EntityRevision.createC(cursor.get[Long]("revision").toOption.get).TAKE
    Summary(DisplayModel.Resource(id, revision), cursor.get[String]("number").toOption.get,
      cursor.downField("total").get[BigDecimal]("amount").toOption.get)
  }

  private def _detail_c(row: Json): Consequence[Detail] = _summary_c(row).flatMap { summary => Consequence {
    val lines = row.hcursor.get[Vector[Json]]("lines").toOption.get.map { value =>
      val cursor = value.hcursor
      Line(cursor.get[Int]("number").toOption.get, cursor.downField("quantity").get[BigDecimal]("amount").toOption.get)
    }
    Detail(summary, lines)
  } }
}

final class WrongTypeFixtureProvider extends FixtureProvider {
  override protected def summary_output_Type: String = "OrderLine"
}

final class DuplicateFixtureProvider extends FixtureProvider {
  override def bindings(component: Component): Consequence[Vector[DisplayV2Provider.Binding]] =
    super.bindings(component).map(bindings => bindings ++ bindings)
}

final class ValidFirstFixtureProvider extends FixtureProvider {
  override def bindings(component: Component): Consequence[Vector[DisplayV2Provider.Binding]] =
    super.bindings(component).flatMap(valid => new WrongTypeFixtureProvider().bindings(component).map(invalid => valid ++ invalid))
}

final class InvalidFirstFixtureProvider extends FixtureProvider {
  override def bindings(component: Component): Consequence[Vector[DisplayV2Provider.Binding]] =
    super.bindings(component).flatMap(valid => new WrongTypeFixtureProvider().bindings(component).map(invalid => invalid ++ valid))
}
