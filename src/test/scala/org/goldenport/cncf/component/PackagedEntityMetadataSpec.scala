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
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{ExecutionContext, Principal, PrincipalId, SecurityContext}
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.entity.{EntityConcurrencyPolicy, EntityRevisionModelKind, EntityRevisionRepresentation}
import org.goldenport.cncf.entity.runtime.{EntityKind, EntityMemoryPolicy, EntityRuntimeDescriptor, PartitionStrategy, WorkingSetPolicy}
import org.goldenport.cncf.security.{EntityApplicationDomain, EntityOperationKind, EntityUsageKind}
import org.goldenport.cncf.subsystem.{GenericSubsystemComponentBinding, GenericSubsystemDescriptor, GenericSubsystemFactory, Subsystem}
import org.goldenport.cncf.testutil.RuntimeBindingAdmissionFixture
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.observation.{Descriptor, Taxonomy}
import org.goldenport.protocol.{Property, Request}
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.model.datatype.EntityCollectionId

/*
 * @since   Dec. 22, 2026
 * @version Dec. 22, 2026
 * @author  ASAMI, Tomoharu
 */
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

  private def _change(orderid: String, total: Long, revision: Long): Request =
    Request.of(component = _id.name, service = "sales", operation = "changeTotal", properties = List(
      Property("orderId", orderid, None),
      Property("total", total.toString, None),
      Property("observedRevision", revision.toString, None),
      Property("textus.runtime.command.execution-mode", "sync-direct-no-job", None)
    ))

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

  private def _revision_column: String =
    "\"" + EntityRevisionRepresentation.Detached.storageFieldName + "\""

  private def _seed_order(database: Path): String = {
    val id = EntityIdFixtureBridge.fromParts("single", "global", _collection, entropy = "so001").value
    val permission = """{"owner":{"read":true,"write":true,"execute":true},"group":{"read":false,"write":false,"execute":false},"other":{"read":false,"write":false,"execute":false}}"""
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        statement.execute(s"""CREATE TABLE ${_table} (
          id TEXT PRIMARY KEY, number TEXT NOT NULL, total INTEGER NOT NULL, ${_revision_column} INTEGER NOT NULL,
          deletedAt TEXT, deleted_at TEXT, deleted_by TEXT, aliveness TEXT, owner_id TEXT, group_id TEXT,
          privilege_id TEXT, permission TEXT, created_at TEXT, created_by TEXT, updated_at TEXT, updated_by TEXT,
          short_id TEXT, name TEXT, stage TEXT, post_status TEXT, trace_id TEXT, correlation_id TEXT)""")
      }
      Using.resource(connection.prepareStatement(s"""INSERT INTO ${_table}
        (id, number, total, ${_revision_column}, aliveness, owner_id, permission, created_by, post_status)
        VALUES (?, 'SO-001', 2900, 7, 'alive', 'alice', ?, 'alice', 'published')""")) { statement =>
        statement.setString(1, id)
        statement.setString(2, permission)
        statement.executeUpdate() shouldBe 1
      }
    }
    id
  }

  private def _stored(database: Path, id: String): (Long, Long) =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.prepareStatement(
        s"SELECT total, ${_revision_column} FROM ${_table} WHERE id = ?")) { statement =>
        statement.setString(1, id)
        Using.resource(statement.executeQuery()) { rows =>
          rows.next() shouldBe true
          (rows.getLong(1), rows.getLong(2))
        }
      }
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

  private def _with_car[A](entity: Map[String, Json])(run: Path => A): A = {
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
        "config" -> Json.obj("fixture.limit" -> Json.fromString("17")),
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
