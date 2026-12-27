package org.goldenport.cncf.dataintegration

import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path, Paths}
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Instant
import java.util.zip.{ZipFile, ZipInputStream}
import scala.util.Using
import org.goldenport.Consequence
import org.goldenport.cncf.component.{ComponentId, ComponentLocalFirstClassLoader}
import org.goldenport.cncf.observability.ConclusionDiagnostics
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{Capability, ExecutionContext, Principal, PrincipalId, SecurityContext, SessionContext, SubjectKind}
import org.goldenport.cncf.subsystem.{GenericSubsystemComponentBinding, GenericSubsystemDescriptor, GenericSubsystemFactory}
import org.goldenport.cncf.testutil.RuntimeBindingAdmissionFixture
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.protocol.{Property, Request}
import org.goldenport.protocol.operation.OperationResponse
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId}
import org.scalatest.Tag
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Exercises the real producer archive; no provider or descriptor is supplied by this test. */
final class GeneratedSalesOrderCarSpec extends AnyWordSpec with Matchers {
  private val manual = Tag("org.goldenport.tags.ManualSpec")
  private val componentId = ComponentId("org.example.fixture.SalesOrderCqrs")
  private val expectedDigest = "49562b46f939bafd1bea1798f25b0750b3c912f6e9baaf2b26b843a0f4b0a334"
  private def sha256(path: Path): String = MessageDigest.getInstance("SHA-256")
    .digest(Files.readAllBytes(path)).map(x => f"${x & 0xff}%02x").mkString

  "The Cozy-generated SalesOrder CAR" should {
    "load and dispatch its registered reads without changing persisted state" taggedAs manual in {
      val car = Paths.get(sys.props.getOrElse("cncf.generatedSalesOrder.car",
        "../cozy/src/test/fixtures/sales-order-cqrs/display-v2/target/fixture-sales-order-cqrs-0.1.0-SNAPSHOT.car"))
      withClue(s"Missing generated CAR: $car. Supply cncf.generatedSalesOrder.car with the recorded artifact. ") {
        Files.isRegularFile(car) shouldBe true
      }
      sha256(car) shouldBe expectedDigest
      Using.resource(new ZipFile(car.toFile)) { zip =>
        val descriptorEntry = zip.getEntry("component-descriptor.json")
        descriptorEntry should not be null
        val descriptorJson = parse(new String(zip.getInputStream(descriptorEntry).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).toOption.get
        descriptorJson.hcursor.downField("extensions").get[String]("displayV2Abi").toOption shouldBe Some("2")
        val jar = zip.getEntry("component/main.jar")
        jar should not be null
        val stream = new ZipInputStream(zip.getInputStream(jar))
        try {
          var entry = stream.getNextEntry
          var provider = false
          var declaration = false
          while (entry != null) {
            if (entry.getName == "salesorder/logicalui/SalesOrderCqrsDisplayV2Provider.class") provider = true
            if (entry.getName == "META-INF/services/org.goldenport.cncf.display.DisplayV2Provider") {
              val content = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
              declaration = content.linesIterator.map(_.trim).contains("salesorder.logicalui.SalesOrderCqrsDisplayV2Provider")
            }
            entry = stream.getNextEntry
          }
          provider shouldBe true
          declaration shouldBe true
        } finally stream.close()
      }
      val root = Files.createTempDirectory("generated-sales-order-")
      val db = root.resolve("orders.sqlite3")
      val descriptor = GenericSubsystemDescriptor(path = car, subsystemName = "generated-sales-order",
        componentBindings = Vector(GenericSubsystemComponentBinding(componentId.name,
          version = Some("0.1.0-SNAPSHOT"), componentId = Some(componentId))))
      val settings = Map(RuntimeConfig.componentFileKey -> car.toString,
        "textus.component.datastores.application.policy" -> "external-required",
        "textus.datastore.kind" -> "sqlite", "textus.datastore.sqlite.path" -> db.toString)
      val config = ResolvedConfiguration(Configuration(settings.map { case (k, v) =>
        k -> ConfigurationValue.StringValue(v)
      }), ConfigurationTrace.empty)
      val created = GenericSubsystemFactory.default(descriptor, configuration = config)
      try {
        val system = RuntimeBindingAdmissionFixture.admit(created)
        val component = system.components.find(_.componentId == componentId).get
        component.getClass.getClassLoader shouldBe a[ComponentLocalFirstClassLoader]
        component.artifactMetadata.map(_.sourceType) shouldBe Some("car")
        val loader = component.getClass.getClassLoader
        val itemClass = Class.forName("salesorder.value.SalesOrderItem", true, loader)
        itemClass.getClassLoader shouldBe loader
        info(s"Generated component code source: ${component.getClass.getProtectionDomain.getCodeSource.getLocation}")
        info(s"CNCF runtime code source: ${classOf[org.goldenport.cncf.display.DisplayV2Provider].getProtectionDomain.getCodeSource.getLocation}")
        val ctor = itemClass.getConstructors.find(_.getParameterCount == 5).get
        def item(n: Int, sku: String, price: Long, quantity: Int, subtotal: Long): Any =
          itemClass.getMethod("toRecord").invoke(ctor.newInstance(Int.box(n), sku, Long.box(price), Int.box(quantity), Long.box(subtotal)))
        val id = EntityId.restore("major", "minor", EntityCollectionId("major", "minor", "sales_order"), Instant.EPOCH, "one").TAKE
        val caller = _caller(granted = true)
        val create = Request.of(component = componentId.name, service = "entity", operation = "createSalesOrder",
          properties = List(Property("id", id, None), Property("orderNumber", "SO-001", None),
            Property("lines", Vector(item(2, "SKU-2", 500L, 1, 500L), item(1, "SKU-1", 1200L, 2, 2400L)), None),
            Property("total", 2900L, None), Property("textus.runtime.command.execution-mode", "sync-direct-no-job", None)))
        system.executeOperationResponseInContext(create, caller).TAKE
        def request(op: String, screen: String, resource: Option[String] = None): Request =
          Request.of(component = componentId.name, service = "display-v2", operation = op,
            properties = List(Property("resourceType", "SalesOrder", None), Property("screenId", screen, None)) ++
              resource.map(x => Property("resourceId", x, None)))
        val list = request("query", "sales-order-v2-list")
        val detail = request("read", "sales-order-v2-detail", Some(id.value))
        def json(r: Request): Json = system.executeOperationResponseInContext(r, caller).TAKE match {
          case OperationResponse.Json(value) => value
          case other => fail(s"Expected Display JSON: ${other.show}")
        }
        final case class PersistedLine(lineNo: Int, sku: String, unitPrice: Long, quantity: Int, subtotal: Long)
        final case class PersistedState(number: String, total: Long, revision: Long, lines: Vector[PersistedLine])
        def state(): PersistedState = Using.resource(DriverManager.getConnection(s"jdbc:sqlite:file:$db?mode=ro")) { c =>
          Using.resource(c.prepareStatement("SELECT orderNumber, total, revision, lines FROM sales_order WHERE id = ?")) { q =>
            q.setString(1, id.value)
            Using.resource(q.executeQuery()) { rows =>
              rows.next() shouldBe true
              val decoded = parse(rows.getString(4)).toOption.get.asArray.get.map { value =>
                val line = value.hcursor
                PersistedLine(line.get[Int]("lineNo").toOption.get, line.get[String]("sku").toOption.get,
                  line.get[Long]("unitPrice").toOption.get, line.get[Int]("quantity").toOption.get,
                  line.get[Long]("subtotal").toOption.get)
              }.toVector
              PersistedState(rows.getString(1), rows.getLong(2), rows.getLong(3), decoded)
            }
          }
        }
        def events(): Option[Long] = Using.resource(DriverManager.getConnection(s"jdbc:sqlite:file:$db?mode=ro")) { c =>
          val exists = Using.resource(c.prepareStatement("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'events'")) { q =>
            Using.resource(q.executeQuery()) { rows => rows.next(); rows.getLong(1) == 1L }
          }
          if (!exists) None else Some(Using.resource(c.prepareStatement("SELECT count(*) FROM events")) { q =>
            Using.resource(q.executeQuery()) { rows => rows.next(); rows.getLong(1) }
          })
        }
        val eventBefore = events()
        val before = state()
        before.number shouldBe "SO-001"
        before.total shouldBe 2900L
        before.revision should be > 0L
        before.lines shouldBe Vector(PersistedLine(2, "SKU-2", 500L, 1, 500L),
          PersistedLine(1, "SKU-1", 1200L, 2, 2400L))
        val listResponse = json(list)
        val listModel = listResponse.hcursor.get[Vector[Json]]("items").toOption.get
        listModel.size shouldBe 1
        val detailModel = json(detail)
        val resource = detailModel.hcursor.downField("resource")
        resource.get[String]("entityId").toOption shouldBe Some(id.value)
        resource.get[String]("revision").toOption shouldBe Some(before.revision.toString)
        listModel.head.hcursor.downField("resource").focus shouldBe resource.focus
        Vector(listModel.head, detailModel).foreach { model =>
          val total = model.hcursor.get[Vector[Json]]("fields").toOption.get.find(_.hcursor.get[String]("id").toOption.contains("total")).get
          total.hcursor.downField("value").get[String]("amount").toOption shouldBe Some(before.total.toString)
          total.hcursor.downField("value").get[String]("currency").toOption shouldBe Some("JPY")
        }
        val rows = detailModel.hcursor.downField("group").get[Vector[Json]]("rows").toOption.get
        rows.map(_.hcursor.downField("key").get[Int]("lineNumber").toOption.get) shouldBe before.lines.map(_.lineNo)
        rows.foreach(_.hcursor.downField("key").get[String]("entityId").toOption shouldBe Some(id.value))
        rows.zip(before.lines.map(_.quantity.toString)).foreach { case (row, expected) =>
          val fields = row.hcursor.get[Vector[Json]]("fields").toOption.get
          val quantity = fields.find(_.hcursor.get[String]("id").toOption.contains("quantity")).get.hcursor.downField("value")
          quantity.get[String]("amount").toOption shouldBe Some(expected)
          quantity.get[String]("unit").toOption shouldBe Some("EA")
        }
        val summary = Request.of(component = componentId.name, service = "SalesOrderService", operation = "readSummary",
          properties = List(Property("orderId", id, None)))
        val readDetail = Request.of(component = componentId.name, service = "SalesOrderService", operation = "readDetail",
          properties = List(Property("orderId", id, None)))
        def generatedRecord(name: String, arguments: Seq[AnyRef]): AnyRef = {
          val cls = Class.forName("salesorder.value." + name, true, loader)
          cls.getClassLoader shouldBe loader
          cls.getMethod("toRecord").invoke(cls.getConstructors.find(_.getParameterCount == arguments.size).get
            .newInstance(arguments*))
        }
        def record(r: Request): AnyRef = system.executeOperationResponseInContext(r, caller).TAKE match {
          case OperationResponse.RecordResponse(value) => value
          case other => fail(s"Expected generated read record: ${other.show}")
        }
        val expectedSummary = generatedRecord("SalesOrderSummary", Seq(id, before.number, Int.box(before.lines.size), Long.box(before.total)))
        // The generated detail constructor accepts generated line values, not their records.
        val lineClass = Class.forName("salesorder.value.SalesOrderDetailLine", true, loader)
        def detailLine(n: Int, sku: String, price: Long, qty: Int, subtotal: Long): AnyRef =
          lineClass.getConstructors.find(_.getParameterCount == 5).get.newInstance(Int.box(n), sku, Long.box(price), Int.box(qty), Long.box(subtotal))
        val expectedDetail = generatedRecord("SalesOrderDetail", Seq(id, before.number, Long.box(before.total), Long.box(before.revision),
          before.lines.map(x => detailLine(x.lineNo, x.sku, x.unitPrice, x.quantity, x.subtotal))))
        record(summary) shouldBe expectedSummary
        record(readDetail) shouldBe expectedDetail
        json(detail) shouldBe detailModel
        json(list) shouldBe listResponse
        record(summary) shouldBe expectedSummary
        record(readDetail) shouldBe expectedDetail
        Vector(list, detail, summary, readDetail).foreach { r =>
          system.executeOperationResponseInContext(r, ExecutionContext.create()) match {
            case Consequence.Failure(conclusion) =>
              ConclusionDiagnostics.classify(conclusion).webStatus shouldBe 403
              val diagnostic = conclusion.display
              Vector(before.number, "SKU-1", "SKU-2", before.total.toString, "2400", "1200", "500").foreach { protectedValue =>
                diagnostic should not include protectedValue
              }
            case Consequence.Success(_) => fail("An unauthorized caller received a protected read result")
          }
        }
        system.executeOperationResponseInContext(request("read", "sales-order-v2-detail", Some("unknown")), caller).isSuccess shouldBe false
        val missingId = EntityId.restore("major", "minor", EntityCollectionId("major", "minor", "sales_order"), Instant.EPOCH, "missing").TAKE
        Vector("readSummary", "readDetail").foreach { operation =>
          val missing = Request.of(component = componentId.name, service = "SalesOrderService", operation = operation,
            properties = List(Property("orderId", missingId, None)))
          system.executeOperationResponseInContext(missing, caller).isSuccess shouldBe false
        }
        state() shouldBe before
        events() shouldBe eventBefore
      } finally created.shutdown()
    }
  }

  "The frozen proposed model matrices" should {
    "keep model-specific keys, arithmetic, outputs and exclusions distinct" taggedAs manual in {
      val stream = getClass.getResourceAsStream("/component-data-integration/generated-sales-order/expected.json")
      stream should not be null
      val data = Using.resource(stream)(s => parse(new String(s.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)).toOption.get)
      Vector(("salesOrder", "lines", "lineNo", "unitPriceJPY", "quantityEA", 2900L),
        ("shipment", "parcels", "parcelSeq", "rateYen", "units", 1350L)).foreach {
        case (name, collection, key, rate, quantity, total) =>
          val model = data.hcursor.downField(name)
          val input = if (name == "salesOrder") model.downField("initial") else model
          val children = input.get[Vector[Json]](collection).toOption.get
          val keys = children.map(_.hcursor.get[Int](key).toOption.get)
          keys.distinct.size shouldBe keys.size
          children.foreach { child =>
            val row = child.hcursor
            row.get[Long](rate).toOption.get * row.get[Long](quantity).toOption.get shouldBe row.get[Long]("subtotalJPY").toOption.get
          }
          children.map(_.hcursor.get[Long]("subtotalJPY").toOption.get).sum shouldBe total
          val outputs = model.downField("expectedOutputs")
          outputs.downField("summary").get[Int]("childCount").toOption shouldBe Some(children.size)
          outputs.downField("summary").get[Long]("totalJPY").toOption shouldBe Some(total)
          Vector("detail", "display").foreach(x => outputs.downField(x).get[Vector[Int]]("orderedKeys").toOption shouldBe Some(keys))
          outputs.downField("lineProduct").get[Vector[String]]("grain").toOption shouldBe Some(Vector("persistedRootId", key))
          outputs.downField("lineProduct").get[Vector[String]]("exclude").toOption.get should contain allOf ("repeated parent total", "private references", "presentation actions")
          outputs.get[Vector[String]]("negative").toOption.get should contain allOf (
            "duplicate child keys rejected", "denied reads disclose no protected data", "non-entry creates no issue",
            "repeat observation creates no issue", "rejected changes create no issue")
          val document = outputs.downField("stateEntryDocument")
          document.get[String]("original").toOption shouldBe Some("immutable")
          document.get[String]("reissue").toOption shouldBe Some("new issue linked to original")
          if (name == "salesOrder") {
            val documents = model.downField("documents")
            Vector(("original", "initial", "D1", 2900L), ("reissue", "afterChange", "D2", 4100L)).foreach {
              case (issue, source, version, amount) =>
                val frozen = documents.downField(issue)
                frozen.get[String]("status").toOption shouldBe Some("proposed only")
                frozen.get[String]("issueVersion").toOption shouldBe Some(version)
                frozen.get[String]("sourceRevision").toOption shouldBe Some(source)
                frozen.get[Long]("totalJPY").toOption shouldBe Some(amount)
                frozen.get[Vector[Json]]("lines").toOption shouldBe model.downField(source).get[Vector[Json]]("lines").toOption
            }
            documents.downField("reissue").get[String]("predecessor").toOption shouldBe Some("D1")
          } else {
            val frozen = document.downField("example")
            frozen.get[String]("status").toOption shouldBe Some("proposed only")
            frozen.get[String]("issueVersion").toOption shouldBe Some("S1")
            frozen.get[String]("shipmentNo").toOption shouldBe Some("SH-001")
            frozen.get[Long]("totalJPY").toOption shouldBe Some(1350L)
            frozen.get[Vector[Json]]("parcels").toOption shouldBe Some(children)
          }
          outputs.downField("lineProduct").get[Vector[String]]("additive").toOption shouldBe Some(Vector("quantity EA", "subtotal JPY"))
      }
    }
  }

  private def _caller(granted: Boolean): ExecutionContext = {
    val base = ExecutionContext.create(SecurityContext.Privilege.User)
    val security = base.security.copy(principal = new Principal {
      val id = PrincipalId("alice")
      val attributes = Map("authenticated" -> "true", "roles" -> "content_manager")
    }, capabilities = if (granted) Set(Capability(s"service-grant:consumer:${componentId.name}")) else Set.empty,
      subjectKind = SubjectKind.User, session = Some(SessionContext(sessionId = Some("fixture-session"))))
    ExecutionContext.withSecurityContext(base, security)
  }
}
