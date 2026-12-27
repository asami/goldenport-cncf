package org.goldenport.cncf.component

import io.circe.Json
import java.nio.file.{Files, Path, Paths}
import java.sql.DriverManager
import java.util.jar.JarFile
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.Consequence
import org.goldenport.cncf.EntityIdFixtureBridge
import org.goldenport.cncf.component.testutil.CarArchiveFixture
import org.goldenport.cncf.cli.{CncfRuntime, RunMode}
import org.goldenport.cncf.config.{CncfConfigurationParameterCatalog, RuntimeConfig}
import org.goldenport.cncf.context.{Capability, ExecutionContext, Principal, PrincipalId, SecurityContext}
import org.goldenport.cncf.datastore.{ComponentDataStore, DataStore}
import org.goldenport.cncf.entity.{EntityConcurrencyPolicy, EntityRevisionBinding, EntityRevisionModelKind, EntityRevisionRepresentation}
import org.goldenport.cncf.entity.runtime.{EntityKind, EntityMemoryPolicy, EntityRuntimeDescriptor, PartitionStrategy, WorkingSetPolicy}
import org.goldenport.cncf.security.{EntityApplicationDomain, EntityOperationKind, EntityUsageKind}
import org.goldenport.cncf.subsystem.{GenericSubsystemComponentBinding, GenericSubsystemDescriptor, GenericSubsystemFactory, Subsystem, SubsystemStoragePlan, SubsystemStoragePlanCodec}
import org.goldenport.cncf.testutil.RuntimeBindingAdmissionFixture
import org.goldenport.cncf.validation.ValidationDeclarationProvider
import org.goldenport.cncf.validation.annotation.ValidationSpecification
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.observation.{Descriptor, Taxonomy}
import org.goldenport.protocol.{Property, Request}
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.record.Record
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.model.datatype.EntityCollectionId

/*
 * @since   Dec. 22, 2026
 * @version Dec. 26, 2026
 * @author  ASAMI, Tomoharu
 */
final class PackagedEntityMetadataAdmission extends ValidationDeclarationProvider {
  import org.goldenport.cncf.validation.ValidationMetadataV1.*
  def declaration: Declaration = Declaration(
    purposes = Some(Set(Purpose.ADMISSION, Purpose.FOCUSED, Purpose.FULL)),
    features = Set(FeatureReference("component:goldenport-cncf", "packaged-aggregate-events")),
    durationClass = Some(DurationClass.NORMAL)
  )
}

@ValidationSpecification(declaration = classOf[PackagedEntityMetadataAdmission])
final class PackagedEntityMetadataSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _id = ComponentId("org.example.PackagedEntityFixture")
  private val _collection = fixture.packagedentity.entity.SalesOrder.collectionId
  private val _optimistic = Map(
    "concurrencyPolicy" -> Json.fromString("optimistic"),
    "revisionRepresentation" -> Json.fromString("detached")
  )

  "Entity metadata packaged in a CAR" should {
    "bind to a component instance whose generated descriptor leaves it open" in {
      Given("a CAR that selects optimistic concurrency, a partition limit and a parameter default")
      _with_car(_optimistic + ("maxPartitions" -> Json.fromInt(7))) { car =>
        When("the subsystem creates its own instance of the packaged component")
        _with_subsystem(car) { subsystem =>
          val component = _component(subsystem)
          val plan = component.entitySpace.entity[Any]("sales_order").descriptor

          Then("the runtime plan and the effective descriptor carry the packaged values")
          plan.plan.concurrencyPolicy shouldBe EntityConcurrencyPolicy.Optimistic
          plan.plan.maxPartitions shouldBe 7
          plan.revisionBinding.map(_.representation) shouldBe Some(EntityRevisionRepresentation.Detached)
          val Vector(descriptor) = component.effectiveComponentDescriptors: @unchecked
          val Vector(entity) = descriptor.entityRuntimeDescriptors: @unchecked
          entity.concurrencyPolicy shouldBe Some(EntityConcurrencyPolicy.Optimistic)
          entity.maxPartitions shouldBe 7

          And("the generated model facts and the packaged component metadata remain available")
          entity.collectionId shouldBe _collection
          entity.revisionModelKind shouldBe Some(EntityRevisionModelKind.NonSimpleEntity)
          entity.viewNames shouldBe Vector("summary")
          descriptor.componentId shouldBe Some(_id)
          descriptor.extensions.get("fixture") shouldBe Some("packaged")
          component.getClass.getMethod("packagedLimit").invoke(component) shouldBe Int.box(17)
        }
      }
    }

    "accept a current revision and refuse a stale one without changing the stored order" in {
      Given("an order of 2,900 stored at revision 7 and a CAR that selects optimistic concurrency")
      _with_car(_optimistic) { car =>
        val database = _database(car)
        val orderid = _seed_order(database)
        _with_subsystem(car) { subsystem =>
          When("the aggregate command observes the current revision")
          subsystem.executeOperationResponseInContext(_change(orderid, 4100L, 7L), _caller).TAKE

          Then("the order and its revision advance once")
          _stored(database, orderid) shouldBe (4100L, 8L)

          When("another command still observes the previous revision")
          val stale = subsystem.executeOperationResponseInContext(_change(orderid, 9900L, 7L), _caller)

          Then("the command reports a revision conflict and the stored order is unchanged")
          stale match {
            case Consequence.Failure(conclusion) =>
              conclusion.observation.taxonomy.symptom shouldBe Taxonomy.Symptom.Conflict
              conclusion.observation.cause.descriptor.facets should contain(
                Descriptor.Facet.Reason("stale-entity-revision"))
            case Consequence.Success(_) => fail("a stale revision was accepted")
          }
          _stored(database, orderid) shouldBe (4100L, 8L)
        }
      }
    }

    "start and reopen the configured event domain for an ordinary packaged CAR" in {
      Given("a packaged Aggregate, a host file and a new SQLite database with one seeded order")
      def _stream_(name: String) =
        DataStore.CollectionId.EntityStore(EntityCollectionId("major", "minor", name))
      val owner = ComponentInstanceId.default(_id)
      val root = DataStore.CollectionId.EntityStore(_collection)
      val domain = ComponentEventDomain.createC(owner, "application", "fixture-epoch",
        Vector(ComponentEventDomain.Root(root, EntityRevisionBinding(EntityRevisionRepresentation.Embedded))),
        _stream_("order_cursor"), _stream_("order_events"), _stream_("order_event_index"), _stream_("order_receipts")).TAKE
      val embedded = _optimistic.updated("revisionRepresentation", Json.fromString("embedded"))
      _with_car(embedded) { car =>
        val database = _database(car)
        val orderid = _seed_order(database, "revision")
        def _request_(total: Long, revision: Long, key: String = "original") =
          _change(orderid, total, revision, "changeTotalWithEvent", Some(key))
        val history = Request.of(component = _id.name, service = "sales", operation = "totalHistory",
          properties = List(Property("orderId", orderid, None),
            Property("textus.runtime.command.execution-mode", "sync-direct-no-job", None)))
        val app = _caller
        val observer = ExecutionContext.withSecurityContext(app,
          app.security.copy(capabilities = app.security.capabilities + Capability("event_view")))
        val denied = ExecutionContext.create(SecurityContext.Privilege.Anonymous)

        _runtime_config(car, domain)
        When("startup is attempted with an existing table that aliases an event stream by case")
        _with_aliased_stream(database, domain.eventCollection) {
          Consequence(_with_configured_subsystem(car)(_ => ())) match {
            case Consequence.Failure(conclusion) => conclusion.display should include("aliases an existing SQLite table")
            case _ => fail("startup accepted an existing case-variant event table")
          }
          _stream_count(database, Vector(domain.eventCollection)) shouldBe Vector(0L)
        }

        When("the standard runtime initializes the component domain from its host file")
        _with_configured_subsystem(car) { subsystem =>
          Then("authorization, replay and rollback preserve a single committed event and authoritative root revision")
          subsystem.executeOperationResponseInContext(_request_(4100L, 7L), denied).toOption shouldBe None
          val legacy = _change(orderid, 4100L, 7L, "legacyChangeWithEvent")
          subsystem.executeOperationResponseInContext(legacy, observer) match {
            case Consequence.Failure(conclusion) =>
              conclusion.display should include("transaction-bound root resolution")
            case _ => fail("legacy Aggregate path bypassed the component event writer")
          }
          subsystem.executeOperationResponseInContext(_request_(-1L, 7L), observer).toOption shouldBe None
          val nested = subsystem.executeOperationResponseInContext(_request_(-2L, 7L, "nested"), observer)
          nested match {
            case Consequence.Failure(conclusion) =>
              conclusion.display should include("can only use the supplied transaction root")
            case _ => fail("nested datastore acquisition was accepted")
          }
          _stored(database, orderid, "revision") shouldBe (2900L, 7L)

          val streamtables = Vector(domain.eventCollection, domain.deliveryIndexCollection,
            domain.receiptCollection, domain.cursorCollection)
          val before = _stream_count(database, streamtables)
          val writetargets = Vector(domain.eventCollection -> "INSERT", domain.deliveryIndexCollection -> "INSERT",
            domain.cursorCollection -> "UPDATE", domain.receiptCollection -> "INSERT")
          writetargets.foreach { case (collection, operation) =>
            withClue(s"$operation on ${collection.collectionName}: ") {
              _with_abort_on_write(database, collection, operation) {
                subsystem.executeOperationResponseInContext(_request_(4100L, 7L), observer).toOption shouldBe None
                _stored(database, orderid, "revision") shouldBe (2900L, 7L)
                _stream_count(database, streamtables) shouldBe before
                subsystem.componentEventDomainStorageC(owner, install = false)(using observer).TAKE.lastSequence shouldBe 0L
              }
            }
          }

          val committed = subsystem.executeOperationResponseInContext(_request_(4100L, 7L), observer).TAKE
          committed shouldBe OperationResponse.Json(Json.fromLong(8L))
          subsystem.executeOperationResponseInContext(_request_(4100L, 7L), observer).TAKE shouldBe committed
          subsystem.executeOperationResponseInContext(_request_(5000L, 7L), observer).toOption shouldBe None
          subsystem.executeOperationResponseInContext(_request_(5000L, 6L, "stale"), observer).toOption shouldBe None
          subsystem.executeOperationResponseInContext(_request_(4100L, 8L, "noop"), observer).TAKE shouldBe committed
          _stored(database, orderid, "revision") shouldBe (4100L, 8L)
          subsystem.executeOperationResponseInContext(history, app).toOption shouldBe None
          val expected = OperationResponse.Json(Json.arr(Json.arr(Json.fromLong(1L),
            Json.fromString(orderid), Json.fromString("8"))))
          subsystem.executeOperationResponseInContext(history, observer).TAKE shouldBe expected
        }
        And("a second start reopens the retained stream and receipt")
        _with_configured_subsystem(car) { reopened =>
          reopened.componentEventDomainStorageC(owner, install = false)(using observer).TAKE.lastSequence shouldBe 1L
          _stored(database, orderid, "revision") shouldBe (4100L, 8L)
          val expected = OperationResponse.Json(Json.arr(Json.arr(Json.fromLong(1L),
            Json.fromString(orderid), Json.fromString("8"))))
          reopened.executeOperationResponseInContext(history, observer).TAKE shouldBe expected
          reopened.executeOperationResponseInContext(_request_(5000L, 8L, "after-noop"), observer).TAKE shouldBe
            OperationResponse.Json(Json.fromLong(9L))
          reopened.executeOperationResponseInContext(_request_(4100L, 7L), observer).TAKE shouldBe
            OperationResponse.Json(Json.fromLong(8L))
          _stored(database, orderid, "revision") shouldBe (5000L, 9L)
          reopened.componentEventDomainStorageC(owner, install = false)(using observer).TAKE.lastSequence shouldBe 2L
        }
        And("a configuration with a different epoch fails without rewriting durable history")
        val wrongepoch = ComponentEventDomain.createC(owner, domain.storeName, "different-epoch", domain.roots,
          domain.cursorCollection, domain.eventCollection, domain.deliveryIndexCollection, domain.receiptCollection).TAKE
        _runtime_config(car, wrongepoch)
        Consequence(_with_configured_subsystem(car)(_ => ())) match {
          case Consequence.Failure(conclusion) => conclusion.display should include("owner and epoch")
          case _ => fail("startup accepted a different event domain epoch")
        }
        _stored(database, orderid, "revision") shouldBe (5000L, 9L)
      }
    }

    "keep refusing observed commands when the CAR does not select optimistic concurrency" in {
      Given("the same component packaged without a concurrency policy")
      _with_car(Map("revisionRepresentation" -> Json.fromString("detached"))) { car =>
        val database = _database(car)
        val orderid = _seed_order(database)
        _with_subsystem(car) { subsystem =>
          When("an observed aggregate command runs")
          val result = subsystem.executeOperationResponseInContext(_change(orderid, 4100L, 7L), _caller)

          Then("the policy check rejects it before any write")
          result match {
            case Consequence.Failure(conclusion) =>
              conclusion.display should include("requires Optimistic concurrency policy")
            case Consequence.Success(_) => fail("an observed command ran without optimistic concurrency")
          }
          _stored(database, orderid) shouldBe (2900L, 7L)
        }
      }
    }

    "seed event roots into the dedicated SQLite store and refuse ordinary infrastructure writes" in {
      Given("a distinct application SQLite file and startup inputs for the registered root")
      def stream(name: String) = DataStore.CollectionId.EntityStore(EntityCollectionId("major", "minor", name))
      val root = DataStore.CollectionId.EntityStore(_collection)
      val domain = ComponentEventDomain.createC(ComponentInstanceId.default(_id), "application", "seed-test",
        Vector(ComponentEventDomain.Root(root, EntityRevisionBinding(EntityRevisionRepresentation.Embedded))),
        stream("seed_cursor"), stream("seed_events"), stream("seed_index"), stream("seed_receipts")).TAKE
      val embedded = _optimistic.updated("revisionRepresentation", Json.fromString("embedded"))
      _with_car(embedded) { car =>
        val database = _database(car)
        val shared = car.getParent.resolve("shared.db")
        val typedid = EntityIdFixtureBridge.fromParts("single", "global", _collection, entropy = "seed01").value
        val rawid = EntityIdFixtureBridge.fromParts("single", "global", _collection, entropy = "seed02").value
        _runtime_config(car, domain, Some(shared))
        def writeSeed(directory: String, key: String, collection: String, record: Json): Path = {
          val file = Files.createDirectories(car.getParent.resolve(directory)).resolve("order.json")
          Files.writeString(file, Json.obj(key -> Json.arr(Json.obj(
            "collection" -> Json.fromString(collection), "records" -> Json.arr(record)))).noSpaces)
        }
        def order(id: String, total: Int): Json = Json.obj(
          "id" -> Json.fromString(id), "number" -> Json.fromString("SO-Seed"), "total" -> Json.fromInt(total))
        val typedseed = writeSeed("entity.d", "entitystore", "major.minor.sales_order", order(typedid, 200))
        val rawseed = writeSeed("data.d", "datastore", "entity:major.minor.sales_order",
          order(rawid, 300).deepMerge(Json.obj("revision" -> Json.fromInt(7))))

        When("the runtime imports the data and entity records")
        _with_configured_subsystem(car) { subsystem =>
          Then("both seeds are in the application provider, with their expected revisions")
          _stored(database, typedid, "revision") shouldBe (200L, 1L)
          _stored(database, rawid, "revision") shouldBe (300L, 7L)
          _sqlite_table_count(shared, root.collectionName) shouldBe 0L
          val environment = ComponentDataStore.Environment(
            org.goldenport.cncf.config.ResolvedParameters.fromResolvedConfiguration(subsystem.configuration), Some(subsystem.configuration))
          val request = ComponentDataStore.Request.forComponent(_id, "application")
          val alternate = ComponentDataStore.Request.forComponent(_id, "fixture-peer")
          val rejected = subsystem.withManagedNamedDataStoreC(environment, request) { primary =>
            subsystem.withManagedNamedDataStoreC(environment, alternate) { store =>
              val left = primary.asInstanceOf[org.goldenport.cncf.datastore.sql.SqlDataStore].managedResourceOption.get
              val right = store.asInstanceOf[org.goldenport.cncf.datastore.sql.SqlDataStore].managedResourceOption.get
              (left eq right) shouldBe false
              store.save(DataStore.CollectionId("SEED_EVENTS"), DataStore.StringEntryId("invalid"),
                Record.dataAuto("unexpected" -> "ordinary write"))(using _caller)
            }
          }
          _assert_startup_failure(rejected, "Component event infrastructure requires its domain operation")
          _stream_count(database, Vector(domain.eventCollection)) shouldBe Vector(0L)
        }
        Files.delete(typedseed)
        Files.delete(rawseed)
        writeSeed("data.d", "datastore", "SEED_EVENTS", order(rawid, 300))
        And("a raw startup seed targeting a case alias is rejected")
        _assert_startup_failure(Consequence(_with_configured_subsystem(car)(_ => ())),
          "Component event infrastructure requires its domain operation")
        _stream_count(database, Vector(domain.eventCollection)) shouldBe Vector(0L)
      }
    }

    "reject registered Entity names that alias infrastructure before installing tables" in {
      def stream(name: String) = DataStore.CollectionId.EntityStore(EntityCollectionId("major", "minor", name))
      val domain = ComponentEventDomain.createC(ComponentInstanceId.default(_id), "application", "collision-test",
        Vector(ComponentEventDomain.Root(DataStore.CollectionId.EntityStore(_collection),
          EntityRevisionBinding(EntityRevisionRepresentation.Embedded))),
        stream("collision_cursor"), stream("ORDER_PROJECTION"), stream("collision_index"), stream("collision_receipts")).TAKE
      _with_car(_optimistic.updated("revisionRepresentation", Json.fromString("embedded")), registerProjection = true) { car =>
        _runtime_config(car, domain)
        _assert_startup_failure(Consequence(_with_configured_subsystem(car)(_ => ())),
          "Component domain infrastructure aliases a registered Entity collection")
        _sqlite_table_count(_database(car), domain.cursorCollection.collectionName) shouldBe 0L
      }
    }

    "refuse optimistic concurrency without a managed revision representation" in {
      Given("a non-SimpleEntity whose CAR selects only the concurrency policy")
      _with_car(_optimistic - "revisionRepresentation") { car =>
        When("the subsystem starts")
        val result = Consequence(_start(car))

        Then("assembly fails with the missing declaration instead of ignoring the packaged policy")
        result match {
          case Consequence.Failure(conclusion) =>
            conclusion.display should include("requires a managed revision representation")
          case Consequence.Success(subsystem) =>
            subsystem.shutdown()
            fail("an incomplete optimistic declaration was admitted")
        }
      }
    }
  }

  "The packaged and generated Entity descriptor merge" should {
    "select each packaged value and otherwise retain the generated value" in {
      Given("arbitrary generated descriptors and packaged descriptors in which each field may be left open")
      val property = Prop.forAll(_entity("generated_id"), _entity("sys_default")) { (generated, packaged) =>
        val merged = ComponentDescriptorMerge.mergeEntity(packaged, generated)
        def _follows_[A](field: EntityRuntimeDescriptor => A, open: A): Boolean =
          field(merged) == (if (field(packaged) == open) field(generated) else field(packaged))
        _follows_(_.memoryPolicy, EntityMemoryPolicy.LoadToMemory) &&
          _follows_(_.maxPartitions, 64) &&
          _follows_(_.maxEntitiesPerPartition, 10000) &&
          _follows_(_.usageKind, EntityUsageKind.default) &&
          _follows_(_.applicationDomain, EntityApplicationDomain.default) &&
          _follows_(_.workingSetPolicy, None) &&
          _follows_(_.revisionRepresentation, None) &&
          _follows_(_.concurrencyPolicy, None) &&
          (!packaged.entityKindExplicit || merged.entityKind == packaged.entityKind) &&
          (!packaged.operationKindExplicit || merged.operationKind == packaged.operationKind) &&
          merged.collectionId == generated.collectionId &&
          merged.entityName == generated.entityName
      }

      When("the merge law is checked for the generated descriptor pairs")
      val result = Test.check(Test.Parameters.default.withMinSuccessfulTests(200), property)

      Then("every field follows the same precedence and generated model facts are never replaced")
      withClue(result.status.toString) { result.passed shouldBe true }
    }

    "adopt packaged Entities unknown to the class only for the component that owns the CAR" in {
      Given("a packaged declaration for an Entity that the generated class does not declare")
      val generated = Vector(ComponentDescriptor(name = Some("sales"), entityRuntimeDescriptors = Vector(_plain("order"))))
      val packaged = Vector(ComponentDescriptor(name = Some("sales"), entityRuntimeDescriptors = Vector(_plain("invoice"))))

      When("it is merged for the primary component and for a componentlet")
      val primary = ComponentDescriptorMerge.merge(packaged, generated, true)
      val componentlet = ComponentDescriptorMerge.merge(packaged, generated, false)

      Then("only the primary component receives the additional Entity")
      primary.flatMap(_.entityRuntimeDescriptors.map(_.entityName)) shouldBe Vector("order", "invoice")
      componentlet.flatMap(_.entityRuntimeDescriptors.map(_.entityName)) shouldBe Vector("order")
    }
  }

  private def _plain(name: String): EntityRuntimeDescriptor =
    EntityRuntimeDescriptor(
      entityName = name,
      collectionId = EntityCollectionId("test", "merge", name),
      memoryPolicy = EntityMemoryPolicy.LoadToMemory,
      partitionStrategy = PartitionStrategy.byOrganizationMonthUTC,
      maxPartitions = 64,
      maxEntitiesPerPartition = 10000
    )

  private def _entity(major: String): Gen[EntityRuntimeDescriptor] =
    for {
      memory <- Gen.oneOf[EntityMemoryPolicy](EntityMemoryPolicy.LoadToMemory, EntityMemoryPolicy.StoreOnly)
      partitions <- Gen.oneOf(Gen.const(64), Gen.choose(1, 128))
      entities <- Gen.oneOf(Gen.const(10000), Gen.choose(1, 20000))
      usage <- Gen.oneOf(EntityUsageKind.values.toVector)
      domain <- Gen.oneOf(EntityApplicationDomain.values.toVector)
      kind <- Gen.oneOf(EntityKind.Task, EntityKind.Master)
      kindexplicit <- Gen.oneOf(true, false)
      operation <- Gen.oneOf(EntityOperationKind.Task, EntityOperationKind.Resource)
      operationexplicit <- Gen.oneOf(true, false)
      workingset <- Gen.option(Gen.const(WorkingSetPolicy.Disabled))
      representation <- Gen.option(Gen.oneOf(EntityRevisionRepresentation.Embedded, EntityRevisionRepresentation.Detached))
      concurrency <- Gen.option(Gen.oneOf(EntityConcurrencyPolicy.None, EntityConcurrencyPolicy.Optimistic))
    } yield _plain("order").copy(
      collectionId = EntityCollectionId(major, "merge", "order"),
      memoryPolicy = memory,
      maxPartitions = partitions,
      maxEntitiesPerPartition = entities,
      usageKind = usage,
      applicationDomain = domain,
      entityKind = kind,
      entityKindExplicit = kindexplicit,
      operationKind = operation,
      operationKindExplicit = operationexplicit,
      workingSetPolicy = workingset,
      revisionRepresentation = representation,
      concurrencyPolicy = concurrency
    )

  private def _component(subsystem: Subsystem): Component =
    subsystem.components.find(_.componentId == _id).get

  private def _change(orderid: String, total: Long, revision: Long, operation: String = "changeTotal", requestKey: Option[String] = None): Request =
    Request.of(component = _id.name, service = "sales", operation = operation, properties = List(
      Property("orderId", orderid, None),
      Property("total", total.toString, None),
      Property("observedRevision", revision.toString, None),
      Property("textus.runtime.command.execution-mode", "sync-direct-no-job", None)
    ) ++ requestKey.toList.map(Property("requestKey", _, None)))

  private def _caller: ExecutionContext = {
    val base = ExecutionContext.create(SecurityContext.Privilege.User)
    val security = base.security.copy(principal = new Principal {
      val id = PrincipalId("alice")
      val attributes = Map("authenticated" -> "true", "roles" -> "content_manager")
    })
    ExecutionContext.withSecurityContext(base, security)
  }

  private def _database(car: Path): Path =
    car.getParent.resolve("application.db")

  private def _table: String =
    "\"" + DataStore.CollectionId.EntityStore(_collection).collectionName + "\""

  private def _seed_order(database: Path,
    revisionColumn: String = EntityRevisionRepresentation.Detached.storageFieldName): String = {
    val id = EntityIdFixtureBridge.fromParts("single", "global", _collection, entropy = "so001").value
    val permission = """{"owner":{"read":true,"write":true,"execute":true},"group":{"read":false,"write":false,"execute":false},"other":{"read":false,"write":false,"execute":false}}"""
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        statement.execute(s"""CREATE TABLE ${_table} (
          id TEXT PRIMARY KEY, number TEXT NOT NULL, total INTEGER NOT NULL, "${revisionColumn}" INTEGER NOT NULL,
          deletedAt TEXT, deleted_at TEXT, deleted_by TEXT, aliveness TEXT, owner_id TEXT, group_id TEXT,
          privilege_id TEXT, permission TEXT, created_at TEXT, created_by TEXT, updated_at TEXT, updated_by TEXT,
          short_id TEXT, name TEXT, stage TEXT, post_status TEXT, trace_id TEXT, correlation_id TEXT)""")
      }
      Using.resource(connection.prepareStatement(s"""INSERT INTO ${_table}
        (id, number, total, "${revisionColumn}", aliveness, owner_id, permission, created_by, post_status)
        VALUES (?, 'SO-001', 2900, 7, 'alive', 'alice', ?, 'alice', 'published')""")) { statement =>
        statement.setString(1, id)
        statement.setString(2, permission)
        statement.executeUpdate() shouldBe 1
      }
    }
    id
  }

  private def _stored(database: Path, id: String,
    revisionColumn: String = EntityRevisionRepresentation.Detached.storageFieldName): (Long, Long) =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.prepareStatement(
        s"""SELECT total, "${revisionColumn}" FROM ${_table} WHERE id = ?""")) { statement =>
        statement.setString(1, id)
        Using.resource(statement.executeQuery()) { rows =>
          rows.next() shouldBe true
          (rows.getLong(1), rows.getLong(2))
        }
      }
    }

  private def _with_aliased_stream[A](database: Path, collection: DataStore.CollectionId)(run: => A): A =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        val alias = collection.collectionName.toUpperCase(java.util.Locale.ROOT)
        statement.execute(s"""CREATE TABLE "$alias" (id TEXT PRIMARY KEY)""")
        try run finally statement.execute(s"""DROP TABLE "$alias"""")
      }
    }

  private def _with_abort_on_write[A](
    database: Path, collection: DataStore.CollectionId, operation: String
  )(run: => A): A =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        statement.execute(s"""CREATE TRIGGER fixture_abort BEFORE $operation ON "${collection.collectionName}"
          BEGIN SELECT RAISE(ABORT, 'fixture rollback'); END""")
        try run finally statement.execute("DROP TRIGGER fixture_abort")
      }
    }

  private def _stream_count(database: Path, collections: Vector[DataStore.CollectionId]): Vector[Long] =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        collections.map { collection =>
          Using.resource(statement.executeQuery(s"""SELECT COUNT(*) FROM "${collection.collectionName}"""")) { rows =>
            rows.next() shouldBe true
            rows.getLong(1)
          }
        }
      }
    }

  private def _sqlite_table_count(database: Path, name: String): Long =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.prepareStatement("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = ? COLLATE NOCASE")) { statement =>
        statement.setString(1, name)
        Using.resource(statement.executeQuery()) { rows =>
          rows.next() shouldBe true
          rows.getLong(1)
        }
      }
    }

  private def _assert_startup_failure(result: Consequence[Unit], message: String): Unit = result match {
    case Consequence.Failure(conclusion) => conclusion.display should include(message)
    case _ => fail(s"expected startup or datastore rejection: $message")
  }

  private def _runtime_config(car: Path, domain: ComponentEventDomain, shared: Option[Path] = None): Unit = {
    val plan = SubsystemStoragePlan.forComponentDomainsC(Vector(domain)).TAKE
    val ConfigurationValue.StringValue(storage) = SubsystemStoragePlanCodec.encode(plan).TAKE: @unchecked
    val directory = Files.createDirectories(car.getParent.resolve(".textus"))
    Files.writeString(car.getParent.resolve("assembly.yaml"),
      """subsystem: packaged-entity-fixture
        |version: 0.1.0
        |components:
        |  - namespace: org.example
        |    id: PackagedEntityFixture
        |    version: 0.1.0
        |""".stripMargin)
    Files.writeString(car.getParent.resolve("runtime-test.yaml"),
      """kind: test-descriptor
        |execution:
        |  profile: controlled
        |  key: packaged-entity-fixture
        |  time:
        |    mode: manual
        |    start-at: '2026-12-26T00:00:00Z'
        |  random:
        |    mode: seeded
        |    seed: packaged-entity-fixture
        |  ids:
        |    mode: deterministic
        |  scheduler:
        |    mode: manual
        |  ordering:
        |    mode: deterministic
        |""".stripMargin)
    val settings = Vector(
      CncfConfigurationParameterCatalog.SUBSYSTEM_STORAGE_PLAN_KEY -> Json.fromString(storage),
      "textus.component.datastores.application.policy" -> Json.fromString("external-required"),
      "textus.datastore.kind" -> Json.fromString("sqlite"),
      "textus.datastore.sqlite.path" -> Json.fromString(shared.getOrElse(_database(car)).toString)
    )
    val dedicated = shared.toVector.flatMap { _ =>
      val selector = ComponentDataStore.Request.forComponent(_id, "application").canonicalComponentSelector.get
      Vector(
        s"textus.component.$selector.datastores.application.policy" -> Json.fromString("local-only"),
        s"textus.local-data.$selector.application.path" -> Json.fromString(_database(car).toString),
        s"textus.component.$selector.datastores.fixture-peer.policy" -> Json.fromString("local-only"),
        s"textus.component.$selector.datastores.fixture-peer.sql.normalize-column-names" -> Json.fromBoolean(true),
        s"textus.local-data.$selector.fixture-peer.path" -> Json.fromString(_database(car).toString))
    }
    Files.writeString(directory.resolve("config.json"), Json.obj((settings ++ dedicated)*).noSpaces)
  }

  private def _with_configured_subsystem[A](car: Path)(run: Subsystem => A): A = {
    val runtime = new CncfRuntime()
    try {
      val subsystem = runtime.initializeForEmbedding(car.getParent,
        Array("--no-default-components", s"--textus.component.file=$car",
          s"--textus.assembly.descriptor=${car.getParent.resolve("assembly.yaml")}",
          s"--textus.test.descriptor=${car.getParent.resolve("runtime-test.yaml")}"), Some(RunMode.Command)).TAKE
      try run(subsystem)
      finally Subsystem.shutdownOwned(subsystem)
    } finally runtime.closeEmbedding()
  }

  private def _with_subsystem[A](car: Path)(run: Subsystem => A): A = {
    val subsystem = _start(car)
    try run(subsystem) finally subsystem.shutdown()
  }

  private def _start(car: Path): Subsystem = {
    val descriptor = GenericSubsystemDescriptor(path = car, subsystemName = "packaged-entity-fixture",
      componentBindings = Vector(GenericSubsystemComponentBinding(_id.name, version = Some("0.1.0"), componentId = Some(_id))))
    val settings = Map(
      RuntimeConfig.componentFileKey -> car.toString,
      "textus.component.datastores.application.policy" -> "external-required",
      "textus.datastore.kind" -> "sqlite",
      "textus.datastore.sqlite.path" -> _database(car).toString
    )
    val configuration = ResolvedConfiguration(
      Configuration(settings.view.mapValues(ConfigurationValue.StringValue(_)).toMap), ConfigurationTrace.empty)
    val created = GenericSubsystemFactory.default(descriptor, configuration = configuration)
    Subsystem.withStartupCleanup(created) { RuntimeBindingAdmissionFixture.admit(created) }
  }

  private def _with_car[A](entity: Map[String, Json], registerProjection: Boolean = false)(run: Path => A): A = {
    val packagepath = "fixture/packagedentity"
    val root = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "packaged-entity-car")), "fixture-")
      .toAbsolutePath
    try {
      val jar = root.resolve("main.jar")
      val classes = Paths.get(
        classOf[fixture.packagedentity.PackagedEntityFactory].getProtectionDomain.getCodeSource.getLocation.toURI)
      Using.resource(new ZipOutputStream(Files.newOutputStream(jar))) { out =>
        if (Files.isDirectory(classes))
          Using.resource(Files.walk(classes.resolve(packagepath))) { paths =>
            paths.iterator.asScala.filter(Files.isRegularFile(_)).foreach { file =>
              out.putNextEntry(new ZipEntry(classes.relativize(file).toString.replace('\\', '/')))
              Files.copy(file, out)
              out.closeEntry()
            }
          }
        else
          Using.resource(new JarFile(classes.toFile)) { testjar =>
            testjar.entries().asScala.filter(entry => !entry.isDirectory &&
              entry.getName.startsWith(packagepath + "/")).foreach { entry =>
              out.putNextEntry(new ZipEntry(entry.getName))
              Using.resource(testjar.getInputStream(entry))(_.transferTo(out))
              out.closeEntry()
            }
          }
      }
      val descriptor = root.resolve("component-descriptor.json")
      val entities = Json.fromFields(Vector(
        "entityName" -> Json.fromString("SalesOrder"),
        "collectionMajor" -> Json.fromString("major"),
        "collectionMinor" -> Json.fromString("minor"),
        "collectionName" -> Json.fromString("sales_order")
      ) ++ entity)
      Files.writeString(descriptor, Json.obj(
        "schemaVersion" -> Json.fromInt(3),
        "component" -> Json.obj(
          "namespace" -> Json.fromString("org.example"),
          "id" -> Json.fromString("PackagedEntityFixture"),
          "version" -> Json.fromString("0.1.0")
        ),
        "extensions" -> Json.obj("fixture" -> Json.fromString("packaged")),
        "config" -> Json.obj("fixture.limit" -> Json.fromString("17"),
          "fixture.register-projection" -> Json.fromString(registerProjection.toString),
          "fixture.embedded" -> Json.fromString(entity.get("revisionRepresentation").flatMap(_.asString).contains("embedded").toString)),
        "entities" -> Json.arr(entities)
      ).noSpaces)
      val car = root.resolve("packaged-entity-fixture.car")
      CarArchiveFixture.write(car, Seq("component/main.jar" -> jar, "component-descriptor.json" -> descriptor))
      run(car)
    } finally {
      Using.resource(Files.walk(root)) { paths =>
        paths.sorted(java.util.Comparator.reverseOrder[Path]()).iterator.asScala.foreach(Files.deleteIfExists(_))
      }
    }
  }
}
