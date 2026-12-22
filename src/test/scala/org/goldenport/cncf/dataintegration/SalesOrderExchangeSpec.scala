package org.goldenport.cncf.dataintegration

import io.circe.Json
import java.util.concurrent.{Executors, TimeUnit}
import org.goldenport.cncf.context.{Capability, ExecutionContext, Principal, PrincipalId, SecurityContext}
import org.goldenport.cncf.entity.{EntityObservedDeleteCanonicalFixture, EntityObservedDeleteCanonicalProviderFixture, EntityRevisionRepresentation}
import org.goldenport.cncf.event.{EventEngine, EventId, EventLane, EventRecord, EventStore, ReceptionDomainEvent}
import org.goldenport.Consequence
import scala.util.control.NonFatal
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.security.{OperationAuthorizationRule, SecuritySubject}
import org.goldenport.cncf.display.{DisplayProjectionV2, SalesOrderDisplayFixture}
import org.goldenport.cncf.unitofwork.UnitOfWork
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SalesOrderExchangeAdmission extends org.goldenport.cncf.validation.ValidationDeclarationProvider {
  import org.goldenport.cncf.validation.ValidationMetadataV1.*
  import org.goldenport.cncf.workflow.WorkflowProtocolV1.*
  def declaration: Declaration = Declaration(
    purposes = Some(Set(Purpose.ADMISSION, Purpose.FOCUSED, Purpose.FULL)),
    features = Set(FeatureReference("component:goldenport-cncf", "sales-order-exchange")),
    durationClass = Some(DurationClass.NORMAL),
    executionRequirement = Some(ExecutionRequirement(Vector.empty,
      RiskLevel("local"), ReasoningLevel.Standard, reviewRequired = false)))
}

/** Immutable values decoded only after the exchange boundary has admitted a row. */
private[cncf] object SalesOrderExchangeViews {
  import org.simplemodeling.model.datatype.{EntityId, EntityRevision}
  final case class Line(number: Int, sku: String, unitPrice: Long, quantity: Int, subtotal: Long)
  final case class Summary(id: EntityId, revision: EntityRevision, number: String, lineCount: Int, total: Long)
  final case class Detail(summary: Summary, lines: Vector[Line])
  def summary(row: Json, expectedId: EntityId): Option[Summary] = for {
    identity <- row.hcursor.get[String]("orderId").toOption if identity == expectedId.value
    number <- row.hcursor.get[String]("number").toOption
    revisionValue <- row.hcursor.get[Long]("revision").toOption
    revision <- EntityRevision.createC(revisionValue).toOption
    lineCount <- row.hcursor.get[Int]("lineCount").toOption
    total <- row.hcursor.downField("total").get[Long]("amount").toOption
    currency <- row.hcursor.downField("total").get[String]("currency").toOption if currency == "JPY"
  } yield Summary(expectedId, revision, number, lineCount, total)
  def detail(row: Json, expectedId: EntityId): Option[Detail] = for {
    header <- summary(row, expectedId)
    values <- row.hcursor.get[Vector[Json]]("lines").toOption
    lines <- values.foldLeft(Option(Vector.empty[Line])) { (result, value) => for {
      existing <- result
      numberText <- value.hcursor.get[String]("lineId").toOption
      number <- numberText.toIntOption
      sku <- value.hcursor.get[String]("sku").toOption
      price <- value.hcursor.downField("unitPrice").get[Long]("amount").toOption
      priceCurrency <- value.hcursor.downField("unitPrice").get[String]("currency").toOption if priceCurrency == "JPY"
      quantity <- value.hcursor.downField("quantity").get[Int]("amount").toOption
      unit <- value.hcursor.downField("quantity").get[String]("unit").toOption if unit == "EA"
      subtotal <- value.hcursor.downField("subtotal").get[Long]("amount").toOption
      currency <- value.hcursor.downField("subtotal").get[String]("currency").toOption if currency == "JPY"
    } yield existing :+ Line(number, sku, price, quantity, subtotal) }
    if lines.size == header.lineCount && lines.forall(_.number > 0) && lines.map(_.number).distinct.size == lines.size
  } yield Detail(header, lines)
}

/** Local synthetic producer. No Cozy-generated metadata or durable event atomicity is claimed. */
@org.goldenport.cncf.validation.annotation.ValidationSpecification(declaration = classOf[SalesOrderExchangeAdmission])
final class SalesOrderExchangeSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import ExchangeAccess.*
  import ExchangeDescriptor.*
  import ExchangeSchemaFixture.{component, provider}
  import org.goldenport.cncf.operation.{CmlOperationDefinition, CmlOperationField}
  import org.goldenport.schema.{Column, DataType, Multiplicity, Schema, ValueDomain, XString}
  import org.goldenport.value.BaseContent
  import EntityObservedDeleteCanonicalFixture.{fixture, revision}

  private enum CommandOutcome { case Rejected, Committed, Uncertain }

  private case class Line(number: Int, sku: String, price: Long, quantity: Int) {
    def subtotal: Long = Math.multiplyExact(price, quantity.toLong)
  }
  private case class Value(id: String, number: String, revision: Long, lines: Vector[Line]) {
    def total: Long = lines.foldLeft(0L)((x, y) => Math.addExact(x, y.subtotal))
    def encode: String = (number +: lines.map(x => s"${x.number},${x.sku},${x.price},${x.quantity}")).mkString("|")
  }

  private def _security(base: ExecutionContext, user: String, grant: Boolean = true): ExecutionContext = {
    val s = ExecutionContext.create(SecurityContext.Privilege.User).security.copy(
      principal = new Principal { val id = PrincipalId(user); val attributes = Map("authenticated" -> "true") },
      capabilities = Option.when(grant)(Capability(s"service-grant:consumer:${provider.name}")).toSet)
    ExecutionContext.withSecurityContext(base, s)
  }

  private def _column(name: String, kind: DataType, multiplicity: Multiplicity = Multiplicity.One): Column =
    Column(BaseContent.simple(name), ValueDomain(kind, multiplicity))

  private val _fields = Vector(
    CmlOperationField("id", "String"), CmlOperationField("number", "String"),
    CmlOperationField("revision", "Integer"), CmlOperationField("lineCount", "Integer"),
    CmlOperationField("total", "Money"), CmlOperationField("lines", "SalesLine", "1..5"))
  private val _definitions = Vector(
    CmlOperationDefinition("preview", "QUERY", inputType = "Unit", outputType = "SalesOrder",
      inputValueKind = "QUERY_VALUE", resultFields = _fields),
    CmlOperationDefinition("sales.snapshot", "QUERY", inputType = "Unit", outputType = "SalesOrder",
      inputValueKind = "QUERY_VALUE", resultFields = _fields))

  private def _descriptor: Descriptor = {
    val root = ShapeDeclaration("SalesOrder", Schema(Vector(
      _column("id", XString), _column("number", XString), _column("revision", DataType.Named("Integer")),
      _column("lineCount", DataType.Named("Integer")), _column("total", DataType.Named("Money")),
      _column("lines", DataType.Named("SalesLine"), Multiplicity.Range(1, 5)))),
      Vector(FieldSelection("sales-order-id", "id", Some("orderId")), FieldSelection("number", "number"),
        FieldSelection("revision", "revision"), FieldSelection("lineCount", "lineCount"),
        FieldSelection("total", "total"), FieldSelection("lines", "lines")), key = Vector("sales-order-id"))
    val line = ShapeDeclaration("SalesLine", Schema(Vector(_column("id", XString), _column("sku", XString),
      _column("unitPrice", DataType.Named("Money")), _column("quantity", DataType.Named("Quantity")),
      _column("subtotal", DataType.Named("Money")))),
      Vector(FieldSelection("line-id", "id", Some("lineId")), FieldSelection("sku", "sku"),
        FieldSelection("unitPrice", "unitPrice"), FieldSelection("quantity", "quantity"),
        FieldSelection("subtotal", "subtotal")), key = Vector("line-id"))
    val source = SourceSchema("SalesOrder", "local-sales-order-fixture", Vector(root, line))
    val contract = Declaration(provider, "sales-order-view", 2, "SalesOrder", "tenant", source,
      Vector(OperationBinding("sales-list", Role.DataProduct, Direction.Output, "sales", "snapshot", "SalesOrder"),
        OperationBinding("sales-detail", Role.Document, Direction.Output, "sales", "preview", "SalesOrder")))
    ExchangeDescriptorResolver.resolve(component(_definitions), Vector(contract)).TAKE.head
  }

  private def _json(value: Value): Json = Json.obj(
    "orderId" -> Json.fromString(value.id), "number" -> Json.fromString(value.number),
    "revision" -> Json.fromLong(value.revision), "lineCount" -> Json.fromInt(value.lines.size),
    "total" -> Json.obj("amount" -> Json.fromLong(value.total), "currency" -> Json.fromString("JPY")),
    "lines" -> Json.arr(value.lines.map(x => Json.obj(
      "lineId" -> Json.fromString(x.number.toString), "sku" -> Json.fromString(x.sku),
      "unitPrice" -> Json.obj("amount" -> Json.fromLong(x.price), "currency" -> Json.fromString("JPY")),
      "quantity" -> Json.obj("amount" -> Json.fromInt(x.quantity), "unit" -> Json.fromString("EA")),
      "subtotal" -> Json.obj("amount" -> Json.fromLong(x.subtotal), "currency" -> Json.fromString("JPY"))))*))

  "SalesOrder provider and exchange" should {
    "read committed managed values through independently authorized list and detail bindings" in {
      Given("a managed SalesOrder root and a separate SQLite provider reader")
      EntityObservedDeleteCanonicalProviderFixture.withSqlite { database =>
        val reader = database.open()
        val setup = fixture(token = "sales_order_exchange", provider = database.open(),
          representation = EntityRevisionRepresentation.Embedded)
        setup.seed()
        val id = setup.id.value
        val initial = Value(id, "SO-001", 1L, Vector(Line(1, "SKU-1", 1200, 2), Line(2, "SKU-2", 500, 1)))
        setup.updateC(initial.encode).isSuccess shouldBe true
        def _observe_(): Value = {
          val record = setup.rawC(store = reader).TAKE.get
          val bits = record.getString("title").get.split("\\|").toVector
          val lines = bits.tail.map { bit =>
            val parts = bit.split(",")
            Line(parts(0).toInt, parts(1), parts(2).toLong, parts(3).toInt)
          }
          Value(id, bits.head, org.simplemodeling.model.datatype.EntityRevision.createC(record.getAny("revision").get).TAKE.value, lines)
        }
        val executor = Executors.newSingleThreadExecutor((r: Runnable) => { val t = new Thread(r); t.setDaemon(true); t })
        try {
          val descriptor = _descriptor
          val summaryfields = Set(("SalesOrder", "sales-order-id"), ("SalesOrder", "number"),
            ("SalesOrder", "revision"), ("SalesOrder", "lineCount"), ("SalesOrder", "total"))
          val detailfields = summaryfields ++ Set(("SalesOrder", "lines"), ("SalesLine", "line-id"),
            ("SalesLine", "quantity"), ("SalesLine", "sku"), ("SalesLine", "unitPrice"), ("SalesLine", "subtotal"))
          var calls = 0
          var allowfield = true
          val p = Provider(descriptor, "consumer", _ => Some("tenant-a"),
            _definitions.map(x => "sales" -> x.copy(operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true)))),
            () => "policy-1", (_, _) => true, (_, _, _) => allowfield, (_, _) => true, (_, _) => true,
            _ => None, Some(ManagedRead(executor, (_, _, _) => new Cursor {
              private var consumed = false
              def next(): Option[Json] = if (consumed) None else { consumed = true; calls += 1; Some(_json(_observe_())) }
              def close(): Unit = ()
            })), Budget(4, TimeUnit.SECONDS.toNanos(3)))
          given ExecutionContext = _security(setup.context, "alice")
          def _read_(operation: String, fields: Set[(String, String)]) =
            ExchangeAccess.read(Some(p), Request(descriptor.identity, descriptor.schemaVersion, operation, fields))
          def _list_() = _read_("sales-list", summaryfields).toOption.get.rows.head
          def _detail_() = _read_("sales-detail", detailfields).toOption.get.rows.head
          val before = _observe_()
          val oldlist = _list_()
          val olddetail = _detail_()
          oldlist.hcursor.downField("total").get[Long]("amount").toOption shouldBe Some(2900L)
          olddetail.hcursor.get[Long]("revision").toOption shouldBe Some(before.revision)
          val oldsummary = SalesOrderExchangeViews.summary(oldlist, setup.id).get
          val olddetails = SalesOrderExchangeViews.detail(olddetail, setup.id).get
          val (_, oldmodel) = SalesOrderDisplayFixture.projectC(oldsummary, olddetails, "ja-JP").TAKE
          val action = oldmodel.group.rows.head.action.get
          val backingStore = EventStore.inMemory
          var failAppend = false
          var appendAttempts = 0
          var receipt = Vector.empty[EventRecord]
          val eventstore = new EventStore {
            def append(records: Seq[EventRecord]): Consequence[Vector[EventRecord]] = {
              appendAttempts += 1
              if (failAppend) Consequence.configurationInvalid("injected append failure")
              else backingStore.append(records).map { stored => receipt = stored; stored }
            }
            def load(id: EventId) = backingStore.load(id)
            def query(q: EventStore.Query) = backingStore.query(q)
            def replay(q: EventStore.Query) = backingStore.replay(q)
          }
          val eventquery = EventStore.Query(lane = Some(EventLane.Transactional))
          def _change_line_quantity_(orderid: String, line: Int, quantity: Int, expected: Long)
            (using ExecutionContext): CommandOutcome = {
            val subject = SecuritySubject.current
            if (!subject.isAuthenticated || !subject.hasServiceGrant(Some("consumer"), Some(provider.name)) ||
                orderid != id) return CommandOutcome.Rejected
            val current = _observe_()
            if (expected != current.revision || quantity < 1 || quantity > 99 ||
                !current.lines.exists(_.number == line)) return CommandOutcome.Rejected
            val updated = current.copy(lines = current.lines.map(x => if (x.number == line) x.copy(quantity = quantity) else x))
            try { val _ = updated.total } catch { case _: ArithmeticException => return CommandOutcome.Rejected }
            receipt = Vector.empty
            try {
            if (!setup.updateC(updated.encode, revision(expected)).isSuccess) return CommandOutcome.Uncertain
            val engine = EventEngine.noop(DataStore.noop(), eventstore = eventstore)
            val uow = new UnitOfWork(setup.context, engine)
            val event = ReceptionDomainEvent("SalesOrderLineQuantityChanged", "sales-order",
              Map("orderId" -> id, "lineNumber" -> line, "quantity" -> quantity, "revision" -> (expected + 1)),
              Map.empty, EntityObservedDeleteCanonicalFixture.instant)
            uow.stageEvent(event)
            val committed = uow.commit().isSuccess
            val expectedPayload = Map("orderId" -> id, "lineNumber" -> line, "quantity" -> quantity, "revision" -> (expected + 1))
            if (committed && receipt.size == 1 && receipt.head.name == "SalesOrderLineQuantityChanged" &&
                receipt.head.kind == "sales-order" && receipt.head.payload == expectedPayload &&
                eventstore.load(receipt.head.id).toOption.flatten.contains(receipt.head)) CommandOutcome.Committed
            else CommandOutcome.Uncertain
            } catch { case NonFatal(_) => CommandOutcome.Uncertain }
          }
          When("the direct business action rejects invalid inputs and an unauthorized caller")
          action.operation.operation shouldBe "changeLineQuantity"
          _change_line_quantity_(id, 1, 3, before.revision)(
            using _security(setup.context, "bob", grant = false)) shouldBe CommandOutcome.Rejected
          _change_line_quantity_(id, 3, 3, before.revision) shouldBe CommandOutcome.Rejected
          _change_line_quantity_(id, 1, 0, before.revision) shouldBe CommandOutcome.Rejected
          _change_line_quantity_(id, 1, 100, before.revision) shouldBe CommandOutcome.Rejected
          _observe_() shouldBe before
          eventstore.query(eventquery).TAKE shouldBe empty
          And("the authorized actor executes the action once using the displayed resource and row key")
          _change_line_quantity_(oldmodel.resource.entityId.value, oldmodel.group.rows.head.key.lineNumber,
            3, oldmodel.resource.revision.value) shouldBe CommandOutcome.Committed
          val events = eventstore.query(eventquery).TAKE
          events.map(_.name) shouldBe Vector("SalesOrderLineQuantityChanged")
          events.head.payload shouldBe Map("orderId" -> id, "lineNumber" -> 1, "quantity" -> 3,
            "revision" -> (before.revision + 1))
          val current = _observe_()
          current.revision shouldBe before.revision + 1
          current.total shouldBe 4100L
          _change_line_quantity_(id, 1, 2, before.revision) shouldBe CommandOutcome.Rejected
          _observe_() shouldBe current
          Then("both views and Displays carry the committed revision and values")
          val newlist = _list_()
          val newdetail = _detail_()
          newlist.hcursor.downField("total").get[Long]("amount").toOption shouldBe Some(4100L)
          newdetail.hcursor.get[Long]("revision").toOption shouldBe Some(current.revision)
          val summaryview = SalesOrderExchangeViews.summary(newlist, setup.id).get
          val detailview = SalesOrderExchangeViews.detail(newdetail, setup.id).get
          summaryview shouldBe detailview.summary
          summaryview.total shouldBe 4100L
          summaryview.lineCount shouldBe 2
          detailview.lines.map(x => (x.number, x.sku, x.unitPrice, x.quantity)) shouldBe
            Vector((1, "SKU-1", 1200L, 3), (2, "SKU-2", 500L, 1))
          val (listmodel, detailmodel) = SalesOrderDisplayFixture
            .projectC(summaryview, detailview, locale = "ja-JP").TAKE
          listmodel.items.head.resource shouldBe detailmodel.resource
          detailmodel.group.rows.map(_.key.lineNumber) shouldBe Vector(1, 2)
          detailmodel.group.rows.foreach(_.action.get.operation.operation shouldBe "changeLineQuantity")
          detailview.lines.map(_.subtotal) shouldBe Vector(3600L, 500L)
          SalesOrderDisplayFixture.refreshC(detailmodel.resource, oldmodel).TAKE shouldBe
            DisplayProjectionV2.Refresh.Pending(detailmodel.resource)
          SalesOrderDisplayFixture.refreshC(detailmodel.resource, detailmodel).TAKE shouldBe
            DisplayProjectionV2.Refresh.Ready(detailmodel)
          oldlist.hcursor.downField("total").get[Long]("amount").toOption shouldBe Some(2900L)
          _list_() shouldBe newlist
          _detail_() shouldBe newdetail
          val excluded = ExchangeAccess.read(Some(p.copy(permitTenantRow = (_, _) => false)),
            Request(descriptor.identity, descriptor.schemaVersion, "sales-list", summaryfields)).toOption.get
          excluded.rows shouldBe empty
          val callsbeforedenial = calls
          allowfield = false
          _read_("sales-list", summaryfields) shouldBe Left(Denied)
          calls shouldBe callsbeforedenial
          _observe_() shouldBe current
          val overflow = current.copy(lines = current.lines.updated(0, Line(1, "SKU-1", Long.MaxValue, 1)))
          setup.updateC(overflow.encode, revision(current.revision)).isSuccess shouldBe true
          val overflowbefore = _observe_()
          _change_line_quantity_(id, 1, 2, overflowbefore.revision) shouldBe CommandOutcome.Rejected
          _observe_() shouldBe overflowbefore
          eventstore.query(eventquery).TAKE shouldBe events
          And("an append failure after the root write yields uncertainty without replay")
          setup.updateC(current.encode, revision(overflowbefore.revision)).isSuccess shouldBe true
          val failureBefore = _observe_()
          val attemptsBeforeFailure = appendAttempts
          failAppend = true
          _change_line_quantity_(id, 2, 2, failureBefore.revision) shouldBe CommandOutcome.Uncertain
          val afterFailure = _observe_()
          afterFailure shouldBe failureBefore.copy(revision = failureBefore.revision + 1,
            lines = failureBefore.lines.updated(1, failureBefore.lines(1).copy(quantity = 2)))
          eventstore.query(eventquery).TAKE shouldBe events
          appendAttempts shouldBe attemptsBeforeFailure + 1
        } finally executor.shutdownNow()
      }
    }

    "preserve the committed provider snapshot after a rejected SQLite commit" in {
      Given("a writer whose SQLite commit is rejected and an independent connection to the same file")
      EntityObservedDeleteCanonicalProviderFixture.withSqlite { database =>
        val reader = database.open()
        val setup = fixture(token = "sales_order_commit_rejection", provider = database.open(failCommit = true),
          representation = EntityRevisionRepresentation.Embedded)
        setup.seed()
        val before = setup.snapshot(reader)

        When("the managed writer attempts a change with the observed revision")
        val result = setup.updateC("SO-001|1,SKU-1,1200,3|2,SKU-2,500,1")

        Then("the failure leaves the independently read provider snapshot intact")
        result.isSuccess shouldBe false
        setup.snapshot(reader) shouldBe before
      }
    }
  }
}
