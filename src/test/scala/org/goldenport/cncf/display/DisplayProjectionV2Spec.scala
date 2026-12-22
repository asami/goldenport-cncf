package org.goldenport.cncf.display

import java.util.Currency
import logicalui.TypedDisplayProjectionFixture
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.validation.ValidationDeclarationProvider
import org.goldenport.cncf.validation.annotation.ValidationSpecification
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class DisplayProjectionV2Admission extends ValidationDeclarationProvider {
  import org.goldenport.cncf.validation.ValidationMetadataV1.*
  import org.goldenport.cncf.workflow.WorkflowProtocolV1.*
  def declaration: Declaration = Declaration(
    purposes = Some(Set(Purpose.ADMISSION, Purpose.FOCUSED, Purpose.FULL)),
    features = Set(FeatureReference("component:goldenport-cncf", "display-projection-v2")),
    durationClass = Some(DurationClass.NORMAL),
    executionRequirement = Some(ExecutionRequirement(Vector.empty,
      RiskLevel("local"), ReasoningLevel.Standard, reviewRequired = false)))
}

private object DisplayProjectionV2Spec {
  final case class Summary(resource: DisplayModel.Resource, number: String, total: BigDecimal)
  final case class Detail(summary: Summary, lines: Vector[Line])
  final case class Line(number: Int, quantity: Int, editable: Boolean)
}

@ValidationSpecification(declaration = classOf[DisplayProjectionV2Admission])
final class DisplayProjectionV2Spec extends AnyWordSpec with Matchers with GivenWhenThen {
  import DisplayProjectionV2.*
  import DisplayProjectionV2Spec.*

  private val _jpy = Currency.getInstance("JPY")
  private val _display_list = Label("list.title", "Orders", Map("ja" -> "受注一覧"))
  private val _display_detail = Label("detail.title", "Order", Map("ja" -> "受注"))
  private val _number = Label("number", "Order number", Map("ja" -> "受注番号"))
  private val _total = Label("total", "Total", Map("ja" -> "合計"))
  private val _quantity = Label("quantity", "Quantity", Map("ja" -> "数量"))
  private val _operation = DisplayBusinessOperation.OperationReference(
    ComponentId("org.goldenport.fixture.Sales"), "sales", "changeLineQuantity")
  private val _japanese = PresentationContext.createC(locale = Some("ja-JP")).TAKE
  private val _english = PresentationContext.createC(locale = Some("en")).TAKE
  private val _summary_fields = Vector[FieldBinding[Summary]](
    FieldBinding("number", _number, ValueKind.Text, x => Value.Text(x.number)),
    FieldBinding("total", _total, ValueKind.Money, x => Value.Money(x.total, _jpy)))
  private val _list = ListDefinition("order-list", _display_list, "order-detail",
    RowBinding[Summary](_.resource, _summary_fields))
  private val _action = ActionBinding[Line]("change-quantity", Label("change", "Change quantity", Map.empty),
    _operation, QuantityInput("EA", 1, 99), line =>
      if (line.editable) DisplayModel.ActionAvailability.Enabled else DisplayModel.ActionAvailability.Disabled)
  private val _detail = DetailDefinition("order-detail", _display_detail,
    RowBinding[Detail](_.summary.resource, _summary_fields.map(field =>
      FieldBinding[Detail](field.id, field.label, field.kind, detail => field.read(detail.summary)))),
    GroupBinding[Detail, Line]("lines", Label("lines", "Line items", Map("ja" -> "明細")),
      _.lines, _.number,
      Vector(FieldBinding("quantity", _quantity, ValueKind.Quantity, x => Value.Quantity(BigDecimal(x.quantity), "EA"))),
      Some(_action)))

  "The v2 Display projection" should {
    "retain typed totals and quantities with localized labels and stable ordered row keys" in {
      Given("independently supplied summary and detail values with one resource and ordered line identity")
      val projection = admitC(definitionIdentity, version, _list, _detail).TAKE
      val resource = TypedDisplayProjectionFixture.resourceC(1, 2).TAKE
      val summary = Summary(resource, "SO-001", BigDecimal(4100))
      val details = Detail(summary, Vector(Line(2, 1, false), Line(1, 3, true)))

      When("the authorized sources are projected without invoking the business operation")
      val list = projection.projectListC(Vector(summary), _japanese).TAKE
      val detail = projection.projectDetailC(details, _japanese).TAKE

      Then("both models retain the resource, numeric amount and requested locale")
      list.title shouldBe "受注一覧"
      list.items.head.resource shouldBe detail.resource
      list.items.head.fields shouldBe detail.fields
      detail.fields.map(_.value) shouldBe Vector(Value.Text("SO-001"), Value.Money(BigDecimal(4100), _jpy))
      detail.fields.last.label shouldBe "合計"
      detail.group.title shouldBe "明細"
      detail.group.rows.map(_.key) shouldBe Vector(RowKey(resource.entityId, 2), RowKey(resource.entityId, 1))
      detail.group.rows.map(_.fields.head.value) shouldBe Vector(
        Value.Quantity(BigDecimal(1), "EA"), Value.Quantity(BigDecimal(3), "EA"))
      val actions = detail.group.rows.flatMap(_.action)
      actions.map(_.operation) shouldBe Vector(_operation, _operation)
      actions.map(_.availability) shouldBe Vector(DisplayModel.ActionAvailability.Disabled,
        DisplayModel.ActionAvailability.Enabled)
      projection.projectDetailC(details, _english).TAKE.group.rows.map(_.key) shouldBe detail.group.rows.map(_.key)
    }

    "keep stale rereads pending until the expected committed revision is visible" in {
      Given("an expected committed resource and independent observations at older and current revisions")
      val projection = admitC(definitionIdentity, version, _list, _detail).TAKE
      val expected = TypedDisplayProjectionFixture.resourceC(1, 2).TAKE
      val prior = TypedDisplayProjectionFixture.resourceC(1, 1).TAKE
      val older = projection.projectDetailC(Detail(Summary(prior, "SO-001", BigDecimal(2900)), Vector.empty),
        _english).TAKE
      val current = projection.projectDetailC(Detail(Summary(expected, "SO-001", BigDecimal(4100)), Vector.empty),
        _english).TAKE

      When("the caller assesses each reread separately")
      val pending = projection.refreshC(expected, older).TAKE
      val ready = projection.refreshC(expected, current).TAKE

      Then("a stale result does not prove success or change the earlier snapshot")
      pending shouldBe Refresh.Pending(expected)
      ready shouldBe Refresh.Ready(current)
      older.fields.last.value shouldBe Value.Money(BigDecimal(2900), _jpy)
      projection.refreshC(TypedDisplayProjectionFixture.resourceC(2, 1).TAKE, current).isSuccess shouldBe false
    }

    "reject wrong ABI, mismatched values and duplicate identities while leaving v1 available" in {
      Given("a valid v1 registration and malformed v2 registrations or sources")
      val fixture = TypedDisplayProjectionFixture
      val v1 = GeneratedLogicalUiAbi.admitC(fixture.definitions).TAKE
      val source = fixture.captureC(1, 2).TAKE
      val summary = Summary(source.resource, "SO-001", BigDecimal(4100))
      val wrong = _list.copy(row = _list.row.copy(fields = Vector(
        FieldBinding("wrong", _total, ValueKind.Money, (_: Summary) => Value.Text("4100")))))

      When("the unrelated v1 registration and the v2 candidates are evaluated")
      val old = fixture.listC(v1).flatMap(_.projectC(Vector(source), None))
      val duplicate = Detail(summary, Vector(Line(1, 1, true), Line(1, 3, true)))
      val projection = admitC(definitionIdentity, version, _list, _detail).TAKE

      Then("v1 still uses its five original kinds and v2 fails closed for ambiguous or unsupported data")
      old.isSuccess shouldBe true
      GeneratedLogicalUiAbi.version shouldBe 1
      GeneratedLogicalUiAbi.ValueKind.values.toVector shouldBe Vector(
        GeneratedLogicalUiAbi.ValueKind.Text, GeneratedLogicalUiAbi.ValueKind.Number,
        GeneratedLogicalUiAbi.ValueKind.Boolean, GeneratedLogicalUiAbi.ValueKind.Timestamp,
        GeneratedLogicalUiAbi.ValueKind.Missing)
      admitC(GeneratedLogicalUiAbi.identity, 1, _list, _detail).isSuccess shouldBe false
      admitC(definitionIdentity, version, wrong, _detail).TAKE
        .projectListC(Vector(summary), _english).isSuccess shouldBe false
      projection.projectDetailC(duplicate, _english).isSuccess shouldBe false
      projection.projectListC(Vector(summary, summary), _english).isSuccess shouldBe false
    }
  }
}
