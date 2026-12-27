package org.goldenport.cncf.component

import io.circe.Json
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.sql.DriverManager
import java.util.jar.JarFile
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.Consequence
import org.goldenport.cncf.EntityIdFixtureBridge
import org.goldenport.cncf.component.testutil.CarArchiveFixture
import org.goldenport.cncf.component.repository.ComponentRepository
import org.goldenport.cncf.testutil.TestComponentFactory
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{Capability, ExecutionContext, Principal, PrincipalId, SecurityContext}
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.entity.{EntityRevisionBinding, EntityRevisionRepresentation}
import org.goldenport.cncf.subsystem.SubsystemStoragePlan
import org.simplemodeling.model.datatype.EntityCollectionId
import org.goldenport.cncf.display.DisplayProjectionV2Admission
import org.goldenport.cncf.subsystem.{GenericSubsystemComponentBinding, GenericSubsystemDescriptor, GenericSubsystemFactory, Subsystem}
import org.goldenport.cncf.testutil.RuntimeBindingAdmissionFixture
import org.goldenport.cncf.validation.annotation.ValidationSpecification
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.protocol.{Property, Request}
import org.goldenport.protocol.operation.OperationResponse
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Dec. 22, 2026
 * @version Dec. 27, 2026
 * @author  ASAMI, Tomoharu
 */
@ValidationSpecification(declaration = classOf[DisplayProjectionV2Admission])
final class PackagedDisplayV2Spec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _id = ComponentId("org.example.DisplayFixture")
  private val _provider = "fixture.displayv2.FixtureProvider"
  private val _resource = "single-global-entity-ec1_6_textus_8_artscene_8_facility-0-stable"
  private val _queryid = ComponentId("org.example.DisplayQueryFixture")

  "A packaged Display v2 provider" should {
    "bootstrap and dispatch authorized list and detail requests through the subsystem" in {
      Given("a canonical CAR with a Display v2 declaration in the component's main JAR")
      _with_car(Some("2"), Some(_provider)) { car =>
        When("the subsystem loads the CAR and processes normal display-v2 requests")
        val subsystem = _start(car)
        try {
          val component = subsystem.components.find(_.componentId == _id).get
          component.getClass.getClassLoader shouldBe a[ComponentLocalFirstClassLoader]
          component.artifactMetadata.map(_.sourceType) shouldBe Some("car")

          val query = _request("query", "order-list")
          val read = _request("read", "order-detail", Some(_resource))
          val allowed = _caller("alice")
          val list = _json(subsystem.executeOperationResponseInContext(query, allowed).TAKE)
          val detail = _json(subsystem.executeOperationResponseInContext(read, allowed).TAKE)

          Then("the models preserve the same resource, amount and revision and the ordered detail keys")
          list.hcursor.get[String]("schema").toOption shouldBe Some("cncf.display-model.v2")
          detail.hcursor.get[Int]("version").toOption shouldBe Some(2)
          val item = list.hcursor.get[Vector[Json]]("items").toOption.get.head
          item.hcursor.downField("resource").focus shouldBe detail.hcursor.downField("resource").focus
          detail.hcursor.downField("resource").get[String]("revision").toOption shouldBe Some("2")
          detail.noSpaces should include("SO-001")
          val total = detail.hcursor.get[Vector[Json]]("fields").toOption.get.last.hcursor.downField("value")
          total.get[String]("type").toOption shouldBe Some("money")
          total.get[String]("amount").toOption shouldBe Some("4100")
          total.get[String]("currency").toOption shouldBe Some("JPY")
          val rows = detail.hcursor.downField("group").get[Vector[Json]]("rows").toOption.get
          rows.map(_.hcursor.downField("key").get[Int]("lineNumber").toOption.get) shouldBe Vector(1, 2)
          _read_count(component) shouldBe 2

          When("the same service receives callers lacking a required permission")
          val rejected = Vector(ExecutionContext.create(), _caller("no-grant", granted = false),
            _caller("no-operation", role = "other"), _caller("projection-denied"), _caller("field-denied"))
          rejected.foreach { caller =>
            subsystem.executeOperationResponseInContext(query, caller).isSuccess shouldBe false
            subsystem.executeOperationResponseInContext(read, caller).isSuccess shouldBe false
          }

          subsystem.executeOperationResponseInContext(query, _caller("alice", route = false)).isSuccess shouldBe false

          Then("the checks stop protected query invocation, and a row restriction excludes the resource")
          _read_count(component) shouldBe 2
          val hidden = _caller("row-denied")
          val filtered = _json(subsystem.executeOperationResponseInContext(query, hidden).TAKE)
          filtered.hcursor.get[Vector[Json]]("items").toOption shouldBe Some(Vector.empty)
          subsystem.executeOperationResponseInContext(read, hidden).isSuccess shouldBe false
          _json(subsystem.executeOperationResponseInContext(read, allowed).TAKE) shouldBe detail
        } finally subsystem.shutdown()
      }
    }

    "leave the loaded component unchanged when mixed bindings fail in either order" in {
      Given("both orders of a valid binding and a binding with an incompatible query type")
      Vector("fixture.displayv2.ValidFirstFixtureProvider", "fixture.displayv2.InvalidFirstFixtureProvider").foreach { provider =>
        _with_car(Some("2"), Some(provider)) { car =>
          val owner = TestComponentFactory.emptySubsystem("display-v2-atomic")
          try {
            val cache = Files.createDirectory(car.getParent.resolve("cache"))
            val params = ComponentCreate(owner, ComponentOrigin.Repository("component-file")).withManagedCacheRoot(cache)
            val repository = new ComponentRepository.ComponentFileRepository(car, params, ComponentRepository.resolvePackagePrefixes())
            val component = repository.discover().find(_.componentId == _id).get
            val protocol = component.protocol
            val services = component.services
            When("normal component bootstrap examines the loaded binding set")
            val result = new ComponentFactory().bootstrapC(component)
            Then("query admission fails and the same instance has its original services and protocol")
            result match {
              case Consequence.Failure(conclusion) => conclusion.display should include("DISPLAY_V2_QUERY_TYPE_MISMATCH")
              case Consequence.Success(_) => fail("mixed bindings were admitted")
            }
            component.protocol shouldBe protocol
            component.services shouldBe services
          } finally owner.shutdown()
        }
      }
    }

    "read one persisted order when generated entity descriptors override the packaged descriptors" in {
      val provider = "fixture.displayquery.QueryFixtureProvider"
      _with_car(Some("2"), Some(provider), _queryid, classOf[fixture.displayquery.QueryFixtureFactory],
        "fixture/displayquery") { car =>
        val database = car.getParent.resolve("application.db")
        val persistedId = _seed_order(database)
        val subsystem = _start(car, _queryid, Map(
          "textus.component.datastores.application.policy" -> "external-required",
          "textus.datastore.kind" -> "sqlite",
          "textus.datastore.sqlite.path" -> database.toString
        ))
        try {
          val component = subsystem.components.find(_.componentId == _queryid).get
          component.getClass.getClassLoader shouldBe a[ComponentLocalFirstClassLoader]
          component.artifactMetadata.map(_.sourceType) shouldBe Some("car")
          component.artifactMetadata.flatMap(_.effectiveExtensions.get("displayV2Abi")) shouldBe Some("2")
          component._archive_display_v2_abi_marker shouldBe Some("2")
          component.componentDescriptors.flatMap(_.entityRuntimeDescriptors.map(_.collectionId)) shouldBe
            Vector(fixture.displayquery.QueryFixtureEntity.collection)
          component.componentDescriptors.flatMap(_.extensions.get("displayV2Abi")) shouldBe empty
          val reader = _caller("alice", id = _queryid)
          val writer = _caller("alice", role = "writer", id = _queryid)

          val query = _request("query", "order-list", id = _queryid)
          def listItem(): Json = {
            val list = _json(subsystem.executeOperationResponseInContext(query, reader).TAKE)
            val items = list.hcursor.get[Vector[Json]]("items").toOption.get
            items.size shouldBe 1
            items.head
          }
          val beforeList = listItem()
          val entityId = beforeList.hcursor.downField("resource").get[String]("entityId").toOption.get
          entityId shouldBe persistedId
          val read = _request("read", "order-detail", Some(entityId), id = _queryid)
          def detail(): Json =
            _json(subsystem.executeOperationResponseInContext(read, reader).TAKE)
          def revision(list: Json, detail: Json, amount: String, quantity: String): Long = {
            list.noSpaces should include("SO-001")
            detail.noSpaces should include("SO-001")
            list.hcursor.downField("resource").focus shouldBe detail.hcursor.downField("resource").focus
            Vector(list, detail).foreach { model =>
              val values = model.hcursor.get[Vector[Json]]("fields").toOption.get
              val total = values.find(_.hcursor.get[String]("id").toOption.contains("total")).get
              total.hcursor.downField("value").get[String]("amount").toOption shouldBe Some(amount)
              total.hcursor.downField("value").get[String]("currency").toOption shouldBe Some("JPY")
              val count = values.find(_.hcursor.get[String]("id").toOption.contains("lineCount")).get
              count.hcursor.downField("value").get[String]("number").toOption shouldBe Some("2")
            }
            val lines = detail.hcursor.downField("group").get[Vector[Json]]("rows").toOption.get
            lines.map(_.hcursor.downField("key").get[Int]("lineNumber").toOption.get) shouldBe Vector(1, 2)
            val fields = lines.head.hcursor.get[Vector[Json]]("fields").toOption.get
            val selected = fields.find(_.hcursor.get[String]("id").toOption.contains("quantity")).get
            selected.hcursor.downField("value").get[String]("amount").toOption shouldBe Some(quantity)
            detail.hcursor.downField("resource").get[String]("revision").toOption.get.toLong
          }

          val before = revision(beforeList, detail(), "2900", "2")
          val change = Request.of(component = _queryid.name, service = "sales", operation = "changeQuantity",
            properties = List(Property("orderId", entityId, None), Property("quantity", 3, None)))
          subsystem.executeOperationResponseInContext(change, writer).TAKE
          val after = revision(listItem(), detail(), "4100", "3")
          after shouldBe before + 1L
          revision(listItem(), detail(), "4100", "3") shouldBe after
          component.getClass.getMethod("mutationCount").invoke(component) shouldBe Int.box(1)
          component.getClass.getMethod("querySubjects").invoke(component) shouldBe Vector.fill(6)("alice").mkString(",")
          val outsider = _caller("bob", id = _queryid)
          val filtered = _json(subsystem.executeOperationResponseInContext(query, outsider).TAKE)
          filtered.hcursor.get[Vector[Json]]("items").toOption shouldBe Some(Vector.empty)
          subsystem.executeOperationResponseInContext(read, outsider).isSuccess shouldBe false

          val denied = Vector(ExecutionContext.create(), _caller("no-grant", granted = false, id = _queryid),
            _caller("wrong-role", role = "other", id = _queryid))
          for (caller <- denied; request <- Vector(query, read)) {
            subsystem.executeOperationResponseInContext(request, caller) match {
              case Consequence.Failure(conclusion) =>
                conclusion.display should not include "SO-001"
                conclusion.display should not include entityId
              case Consequence.Success(_) => fail("An unauthorized caller received a Display result")
            }
          }
        } finally subsystem.shutdown()
      }
    }

    "commit an event with a packaged quantity command and independently read both views after restart" in {
      val provider = "fixture.displayquery.QueryFixtureProvider"
      _with_car(Some("2"), Some(provider), _queryid, classOf[fixture.displayquery.QueryFixtureFactory],
        "fixture/displayquery") { car =>
        val database = car.getParent.resolve("application.db")
        val entityId = _seed_order(database)
        val owner = ComponentInstanceId.default(_queryid)
        val root = DataStore.CollectionId.EntityStore(fixture.displayquery.QueryFixtureEntity.collection)
        def stream(name: String) = DataStore.CollectionId.EntityStore(EntityCollectionId("demo", "sales", name))
        val domain = ComponentEventDomain.createC(owner, "application", "quantity-fixture-epoch",
          Vector(ComponentEventDomain.Root(root, EntityRevisionBinding(EntityRevisionRepresentation.Embedded))),
          stream("quantity_cursor"), stream("quantity_events"), stream("quantity_index"), stream("quantity_receipts")).TAKE
        val plan = SubsystemStoragePlan.forComponentDomainsC(Vector(domain)).TAKE
        val settings = Map(
          "textus.component.datastores.application.policy" -> "external-required",
          "textus.datastore.kind" -> "sqlite", "textus.datastore.sqlite.path" -> database.toString)
        val reader = _caller("alice", id = _queryid)
        val writerBase = _caller("alice", role = "writer", id = _queryid)
        val writer = ExecutionContext.withSecurityContext(writerBase,
          writerBase.security.copy(capabilities = writerBase.security.capabilities + Capability("event_view")))
        val list = _request("query", "order-list", id = _queryid)
        val detail = _request("read", "order-detail", Some(entityId), id = _queryid)
        val history = Request.of(component = _queryid.name, service = "sales", operation = "quantityHistory",
          properties = List(Property("orderId", entityId, None)))
        def change(quantity: Int, revision: Long, key: String) = Request.of(component = _queryid.name,
          service = "sales", operation = "changeQuantityWithEvent", properties = List(
            Property("orderId", entityId, None), Property("quantity", quantity, None),
            Property("observedRevision", revision.toString, None), Property("requestKey", key, None)))
        def raw(): (Long, Long, Long) = Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { c =>
          val table = root.collectionName
          Using.resource(c.prepareStatement(s"""SELECT first_qty, second_qty, revision FROM "$table" WHERE id = ?""")) { q =>
            q.setString(1, entityId)
            Using.resource(q.executeQuery()) { rows =>
              rows.next() shouldBe true
              (rows.getLong(1), rows.getLong(2), rows.getLong(3))
            }
          }
        }
        def views(system: Subsystem, amount: String, quantity: String, revision: Long): Unit = {
          val item = _json(system.executeOperationResponseInContext(list, reader).TAKE)
            .hcursor.get[Vector[Json]]("items").toOption.get.head
          val model = _json(system.executeOperationResponseInContext(detail, reader).TAKE)
          item.hcursor.downField("resource").focus shouldBe model.hcursor.downField("resource").focus
          model.hcursor.downField("resource").get[String]("revision").toOption shouldBe Some(revision.toString)
          Vector(item, model).foreach { result =>
            val fields = result.hcursor.get[Vector[Json]]("fields").toOption.get
            fields.find(_.hcursor.get[String]("id").toOption.contains("total")).get
              .hcursor.downField("value").get[String]("amount").toOption shouldBe Some(amount)
            fields.find(_.hcursor.get[String]("id").toOption.contains("lineCount")).get
              .hcursor.downField("value").get[String]("number").toOption shouldBe Some("2")
          }
          val rows = model.hcursor.downField("group").get[Vector[Json]]("rows").toOption.get
          rows.size shouldBe 2
          rows.head.hcursor.get[Vector[Json]]("fields").toOption.get
            .find(_.hcursor.get[String]("id").toOption.contains("quantity")).get
            .hcursor.downField("value").get[String]("amount").toOption shouldBe Some(quantity)
        }
        val expectedHistory = OperationResponse.Json(Json.arr(Json.arr(Json.fromLong(1L),
          Json.fromString(entityId), Json.fromString("8"))))
        val first = _start(car, _queryid, settings, Some(plan))
        try {
          raw() shouldBe (2L, 1L, 7L)
          views(first, "2900", "2", 7L)
          first.executeOperationResponseInContext(change(3, 7L, "quantity-1"), writer).TAKE shouldBe
            OperationResponse.Json(Json.fromLong(8L))
          raw() shouldBe (3L, 1L, 8L)
          first.executeOperationResponseInContext(history, writer).TAKE shouldBe expectedHistory
          views(first, "4100", "3", 8L)
          first.executeOperationResponseInContext(change(3, 7L, "quantity-1"), writer).TAKE shouldBe
            OperationResponse.Json(Json.fromLong(8L))
          first.executeOperationResponseInContext(change(4, 7L, "stale"), writer).isSuccess shouldBe false
          first.executeOperationResponseInContext(change(0, 8L, "invalid"), writer).isSuccess shouldBe false
          first.executeOperationResponseInContext(change(4, 8L, "denied"), ExecutionContext.create()).isSuccess shouldBe false
          raw() shouldBe (3L, 1L, 8L)
          first.executeOperationResponseInContext(history, writer).TAKE shouldBe expectedHistory
        } finally first.shutdown()
        val reopened = _start(car, _queryid, settings, Some(plan))
        try {
          raw() shouldBe (3L, 1L, 8L)
          views(reopened, "4100", "3", 8L)
          reopened.executeOperationResponseInContext(history, writer).TAKE shouldBe expectedHistory
          reopened.executeOperationResponseInContext(change(3, 7L, "quantity-1"), writer).TAKE shouldBe
            OperationResponse.Json(Json.fromLong(8L))
          raw() shouldBe (3L, 1L, 8L)
          reopened.executeOperationResponseInContext(history, writer).TAKE shouldBe expectedHistory
        } finally reopened.shutdown()
      }
    }

    "reject a generated runtime marker that conflicts with the packaged marker" in {
      _with_car(Some("2"), Some("fixture.displayquery.QueryFixtureProvider"), _queryid,
        classOf[fixture.displayquery.QueryFixtureFactory], "fixture/displayquery",
        additionalExtensions = Map("fixtureRuntimeDisplayAbi" -> "3")) { car =>
        Consequence(_start(car, _queryid)) match {
          case Consequence.Failure(conclusion) => conclusion.display should include("Unsupported or ambiguous Display v2 ABI")
          case Consequence.Success(system) =>
            system.shutdown()
            fail("conflicting Display v2 markers were admitted")
        }
      }
    }

    "refuse missing, duplicate and incompatible declarations before exposing any Display v2 route" in {
      Given("the test classpath also contains the provider and the packaged component class")
      val invalid = Vector(
        (Some("2"), None),
        (Some("2"), Some(_provider + "\n" + _provider)),
        (Some("2"), Some("fixture.displayv2.FixtureComponent")),
        (Some("2"), Some("fixture.displayv2.WrongTypeFixtureProvider")),
        (Some("2"), Some("fixture.displayv2.DuplicateFixtureProvider")),
        (Some("3"), Some(_provider)))
      When("each CAR is bootstrapped using its own descriptor")
      val outcomes = invalid.map { case (abi, provider) =>
        _with_car(abi, provider) { car => Consequence(_start(car)) }
      }
      Then("admission fails with an attributable Display v2 diagnostic")
      outcomes.foreach { result =>
        result match {
          case org.goldenport.Consequence.Failure(conclusion) => conclusion.display.toLowerCase should include("display")
          case org.goldenport.Consequence.Success(system) =>
            system.shutdown()
            fail("invalid packaged Display v2 provider was admitted")
        }
      }
    }
  }

  private def _seed_order(database: Path): String = {
    val collection = fixture.displayquery.QueryFixtureEntity.collection
    val id = EntityIdFixtureBridge.fromParts("single", "global", collection, entropy = "so001").value
    val table = "\"" + DataStore.CollectionId.EntityStore(collection).collectionName + "\""
    val permission = """{"owner":{"read":true,"write":true,"execute":false},"group":{"read":false,"write":false,"execute":false},"other":{"read":false,"write":false,"execute":false}}"""
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        statement.execute(s"""CREATE TABLE $table (
          id TEXT PRIMARY KEY, number TEXT NOT NULL, first_qty INTEGER NOT NULL, second_qty INTEGER NOT NULL,
          revision INTEGER NOT NULL, deletedAt TEXT, deleted_at TEXT, deleted_by TEXT, aliveness TEXT,
          owner_id TEXT, group_id TEXT, privilege_id TEXT, permission TEXT, created_at TEXT, created_by TEXT,
          updated_at TEXT, updated_by TEXT, short_id TEXT, name TEXT, stage TEXT, post_status TEXT,
          trace_id TEXT, correlation_id TEXT)""")
      }
      Using.resource(connection.prepareStatement(s"""INSERT INTO $table
        (id, number, first_qty, second_qty, revision, aliveness, owner_id, permission, created_by, post_status)
        VALUES (?, 'SO-001', 2, 1, 7, 'alive', 'alice', ?, 'alice', 'published')""")) { statement =>
        statement.setString(1, id)
        statement.setString(2, permission)
        statement.executeUpdate() shouldBe 1
      }
    }
    id
  }

  private def _with_car[A](abi: Option[String], provider: Option[String], id: ComponentId = _id,
    factory: Class[?] = classOf[fixture.displayv2.FixtureFactory],
    packagepath: String = "fixture/displayv2",
    additionalExtensions: Map[String, String] = Map.empty)(run: Path => A): A = {
    val root = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "display-v2-car")), "fixture-")
    try {
      val jar = root.resolve("main.jar")
      val classes = Paths.get(factory.getProtectionDomain.getCodeSource.getLocation.toURI)
      Using.resource(new ZipOutputStream(Files.newOutputStream(jar))) { out =>
        if (Files.isDirectory(classes)) {
          Using.resource(Files.walk(classes.resolve(packagepath))) { paths =>
            paths.iterator.asScala.filter(Files.isRegularFile(_)).foreach { file =>
              out.putNextEntry(new ZipEntry(classes.relativize(file).toString.replace('\\', '/')))
              Files.copy(file, out)
              out.closeEntry()
            }
          }
        } else {
          Using.resource(new JarFile(classes.toFile)) { testjar =>
            testjar.entries().asScala.filter(entry => !entry.isDirectory &&
              entry.getName.startsWith(packagepath + "/")).foreach { entry =>
              out.putNextEntry(new ZipEntry(entry.getName))
              Using.resource(testjar.getInputStream(entry))(_.transferTo(out))
              out.closeEntry()
            }
          }
        }
        provider.foreach { name =>
          out.putNextEntry(new ZipEntry("META-INF/services/org.goldenport.cncf.display.DisplayV2Provider"))
          out.write((name + "\n").getBytes(StandardCharsets.UTF_8))
          out.closeEntry()
        }
      }
      val descriptor = root.resolve("component-descriptor.json")
      val extensions = additionalExtensions ++ abi.map("displayV2Abi" -> _)
      val extension = Json.obj(extensions.toVector.map { case (name, value) => name -> Json.fromString(value) }*)
      Files.writeString(descriptor, Json.obj("schemaVersion" -> Json.fromInt(3), "extensions" -> extension,
        "component" -> Json.obj("namespace" -> Json.fromString("org.example"),
          "id" -> Json.fromString(id.localId.value()), "version" -> Json.fromString("0.1.0"))).noSpaces)
      val car = root.resolve("display-fixture.car")
      CarArchiveFixture.write(car, Seq("component/main.jar" -> jar, "component-descriptor.json" -> descriptor))
      run(car)
    } finally {
      Using.resource(Files.walk(root)) { paths =>
        paths.sorted(java.util.Comparator.reverseOrder[Path]()).iterator.asScala.foreach(Files.deleteIfExists(_))
      }
    }
  }

  private def _caller(subject: String, granted: Boolean = true, role: String = "reader", route: Boolean = true,
    id: ComponentId = _id): ExecutionContext = {
    val base = ExecutionContext.create(SecurityContext.Privilege.User)
    val security = base.security.copy(principal = new Principal {
      val id = PrincipalId(subject)
      val attributes = Map("authenticated" -> "true", "roles" -> role)
    }, capabilities = Option.when(granted)(Capability(s"service-grant:consumer:${id.name}")).toSet ++
      Option.when(route)(Capability("route-read")).toSet)
    ExecutionContext.withSecurityContext(base, security)
  }

  private def _request(operation: String, screen: String, resource: Option[String] = None,
    id: ComponentId = _id): Request = Request.of(
    component = id.name, service = "display-v2", operation = operation,
    properties = List(Property("resourceType", "Order", None), Property("screenId", screen, None)) ++
      resource.map(value => Property("resourceId", value, None)))

  private def _json(response: OperationResponse): Json = response match {
    case OperationResponse.Json(value) => value
    case _ => fail("expected Display v2 JSON")
  }

  private def _read_count(component: Component): Int =
    component.getClass.getMethod("queryCount").invoke(component).asInstanceOf[Int]

  private def _start(car: Path, id: ComponentId = _id, settings: Map[String, String] = Map.empty,
    plan: Option[SubsystemStoragePlan] = None): Subsystem = {
    val descriptor = GenericSubsystemDescriptor(path = car, subsystemName = "display-v2-fixture",
      componentBindings = Vector(GenericSubsystemComponentBinding(id.name, version = Some("0.1.0"), componentId = Some(id))))
    val properties = settings + (RuntimeConfig.componentFileKey -> car.toString)
    val configuration = ResolvedConfiguration(Configuration(properties.view.mapValues(ConfigurationValue.StringValue(_))
      .toMap), ConfigurationTrace.empty)
    def create(): Subsystem = GenericSubsystemFactory.default(descriptor, configuration = configuration)
    val created = plan.fold(create())(_.withConstruction(create()))
    Subsystem.withStartupCleanup(created) {
      val admitted = RuntimeBindingAdmissionFixture.admit(created)
      if (plan.nonEmpty) admitted.prepareConfiguredComponentEventDomainsC(RuntimeConfig.create(configuration).TAKE).TAKE
      admitted
    }
  }
}
