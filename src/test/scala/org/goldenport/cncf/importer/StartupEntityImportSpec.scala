package org.goldenport.cncf.importer

import cats.~>
import cats.effect.Ref
import java.net.InetSocketAddress
import java.nio.file.{Files, Path}
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import org.goldenport.Consequence
import org.goldenport.cncf.bootstrap.{BootstrapConfig, CncfBootstrap}
import org.goldenport.cncf.cli.CncfRuntime
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentInit, ComponentOrigin}
import org.goldenport.cncf.context.{DataStoreContext, EntitySpaceContext, EntityStoreContext, ExecutionContext, ObservabilityContext, RuntimeContext, ScopeContext, ScopeKind, TraceId}
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.directive.Query
import org.goldenport.cncf.entity.{EntityPersistent, EntityQuery, EntityRevisionBinding, EntityRevisionRepresentation, EntitySearchScope, EntityStoreSpace}
import org.goldenport.cncf.entity.EntityStoreImportSeedSpec.{MappedSeedEntity, _mapped_seed_persistent}
import org.goldenport.cncf.entity.runtime.{EntityCollection, EntityDescriptor, EntityLoader, EntityMemoryPolicy, EntityRealm, EntityRealmState, EntitySpace, EntityStorage, EntityRuntimePlan, PartitionedMemoryRealm, PartitionStrategy}
import org.goldenport.cncf.unitofwork.UnitOfWorkOp
import org.goldenport.cncf.http.FakeHttpDriver
import org.goldenport.protocol.Protocol
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId, EntityRevision}

/*
 * @since   Mar. 27, 2026
 *  version Apr. 10, 2026
 *  version Apr. 14, 2026
 *  version Aug. 11, 2026
 *  version Oct. 17, 2026
 * @version Dec. 15, 2026
 * @author  ASAMI, Tomoharu
 */
final class StartupEntityImportSpec
  extends AnyWordSpec
  with Matchers
  with GivenWhenThen {

  private val _collection_id = EntityCollectionId("test", "a", "person")
  private val _p1_id_text = "test-a-entity-ec1_4_test_1_a_6_person-1742198400000-abcd1234"
  private val _p2_id_text = "test-a-entity-ec1_4_test_1_a_6_person-1742198400000-abcd1235"
  private val _p1_id = _parse_entity_id(_p1_id_text)
  private val _p2_id = _parse_entity_id(_p2_id_text)

  "Startup import for cncf.import.entity.file" should {
    "agree on the embedded seed revision in the working set and SQLite across restarts" in {
      Given("an embedded entity collection, a seed with ordered content references and a fresh SQLite database")
      val cwd = Files.createTempDirectory("cncf-startup-mapped-seed")
      val file = cwd.resolve("seed.yaml")
      Files.writeString(file, s"""entitystore:
        |  - collection: test.a.person
        |    records:
        |      - id: $_p1_id_text
        |        contentReferences:
        |          - alpha
        |          - beta
        |""".stripMargin)
      val expected = MappedSeedEntity(_p1_id, Vector("alpha", "beta"))
      val advanced = EntityRevision.createC(7L).get.get
      val binding = EntityRevisionBinding(EntityRevisionRepresentation.Embedded)

      def _with_startup_[A](args: Array[String])(
        use: (EntityCollection[MappedSeedEntity], ExecutionContext) => A
      ): A = {
        val handle = CncfBootstrap.initialize(BootstrapConfig(
          cwd = cwd,
          args = args,
          extraComponents = _entity_components(_, _mapped_seed_persistent, Some(binding))
        )) match {
          case Consequence.Success(value) => value
          case Consequence.Failure(conclusion) => fail(conclusion.show)
        }
        try {
          val subsystem = handle.subsystem
          val config = subsystem.globalRuntimeContext.config
          val component = subsystem.components.find(_.entitySpace.entityOption(_collection_id).isDefined)
            .getOrElse(fail("startup seed collection is not registered"))
          val context = _execution_context(config.dataStoreSpace, config.entityStoreSpace, Some(component.entitySpace))
          use(component.entitySpace.entity[MappedSeedEntity]("person"), context)
        } finally {
          handle.close()
        }
      }

      def _listed_(using context: ExecutionContext): Consequence[Vector[MappedSeedEntity]] = {
        val query = EntityQuery[MappedSeedEntity](_collection_id, Query.plan(Record.empty), EntitySearchScope.Store)
        context.entityStoreSpace.search(UnitOfWorkOp.EntityStoreSearch(query, _mapped_seed_persistent)).map(_.data)
      }

      When("starting the runtime with the import file")
      _with_startup_(_args(cwd, file.toString)) { (collection, context) =>
        given ExecutionContext = context

        Then("the normal EntityStore list and working set return the initial embedded revision")
        _listed_ shouldBe Consequence.success(Vector(expected))
        collection.storage.memoryRealm.flatMap(_.get(_p1_id)) shouldBe Some(expected)

        When("advancing the stored revision before reseeding")
        val collectionid = DataStore.CollectionId.EntityStore(_collection_id)
        val entryid = DataStore.EntryId(_p1_id)
        val store = context.dataStoreSpace.dataStore(collectionid).get.get
        val row = store.load(collectionid, entryid).get.flatten.get
        store.save(collectionid, entryid, row.upsertSingle(binding.storageFieldName, advanced.value)).get shouldBe defined
      }

      val reseeded = _with_startup_(_args(cwd, file.toString)) { (collection, context) =>
        given ExecutionContext = context
        _listed_ -> collection.resolveScoped(_p1_id)
      }

      Then("reseeding refreshes the working set with the same advanced revision seen by the normal list")
      val preserved = expected.copy(revision = advanced)
      reseeded shouldBe (Consequence.success(Vector(preserved)) -> Consequence.success(preserved))

      When("starting a new runtime against the same SQLite file without an import")
      val reopened = _with_startup_(_args(cwd)) { (_, context) =>
        given ExecutionContext = context
        _listed_
      }

      Then("the normal list still returns the content references and advanced revision from the persisted row")
      reopened shouldBe Consequence.success(Vector(preserved))
    }

    "import entities from a URL via startup reading helper" in {
      Given("a bootstrap URL source served over HTTP")
      val cwd = Files.createTempDirectory("cncf-startup-entity-url")
      val server = _http_server(
        "/entity.yaml",
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p1_id_text
          |        name: url-entity
          |        age: 20
          |""".stripMargin
      )
      server.start()

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val url = s"http://127.0.0.1:${server.getAddress.getPort}/entity.yaml"
        val subsystem = runtime.initializeForEmbedding(
          cwd = cwd,
          args = Array(
            s"--cncf.datastore.sqlite.path=${cwd.resolve("startup-import.sqlite").toString}",
            s"--cncf.runtime.http.driver=real",
            s"--cncf.import.entity.file=${url}"
          ),
          extraComponents = _extra_components
        ) match {
          case Consequence.Success(subsystem) => subsystem
          case Consequence.Failure(conclusion) => fail(conclusion.show)
        }
        given ExecutionContext = _execution_context(
          subsystem.globalRuntimeContext.config.dataStoreSpace,
          subsystem.globalRuntimeContext.config.entityStoreSpace
        )

        Then("the URL content is imported")
        val space = subsystem.globalRuntimeContext.config.entityStoreSpace
        val entity = _person(_p1_id, "url-entity", 20)
        space.load(UnitOfWorkOp.EntityStoreLoad(entity.id, _persistent)) shouldBe
          Consequence.success(Some(entity))
      } finally {
        runtime.closeEmbedding()
        server.stop(0)
      }
    }

    "import an entity URL configured in a cwd file without a Component HTTP grant" in {
      Given("a cwd configuration file with an entity URL and no Component HTTP plan")
      val cwd = Files.createTempDirectory("cncf-startup-entity-config-url")
      val configdir = Files.createDirectories(cwd.resolve(".textus"))
      val server = _http_server(
        "/entity.yaml",
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p1_id_text
          |        name: config-url-entity
          |        age: 20
          |""".stripMargin
      )
      server.start()
      val runtime = new CncfRuntime()
      try {
        val url = s"http://127.0.0.1:${server.getAddress.getPort}/entity.yaml"
        Files.writeString(
          configdir.resolve("config.json"),
          s"""{"textus.import.entity.file":"${url}"}"""
        )

        When("bootstrapping the runtime without an import URL CLI argument")
        val subsystem = runtime.initializeForEmbedding(
          cwd = cwd,
          args = Array(
            s"--cncf.datastore.sqlite.path=${cwd.resolve("startup-import.sqlite").toString}",
            "--cncf.runtime.http.driver=real"
          ),
          extraComponents = _extra_components
        ) match {
          case Consequence.Success(subsystem) => subsystem
          case Consequence.Failure(conclusion) => fail(conclusion.show)
        }
        given ExecutionContext = _execution_context(
          subsystem.globalRuntimeContext.config.dataStoreSpace,
          subsystem.globalRuntimeContext.config.entityStoreSpace
        )

        Then("the configured URL entity is imported")
        val space = subsystem.globalRuntimeContext.config.entityStoreSpace
        val entity = _person(_p1_id, "config-url-entity", 20)
        space.load(UnitOfWorkOp.EntityStoreLoad(entity.id, _persistent)) shouldBe
          Consequence.success(Some(entity))
      } finally {
        runtime.closeEmbedding()
        server.stop(0)
      }
    }

    "import a default entity directory at bootstrap when no explicit config is set" in {
      Given("a bootstrap cwd with a default entity.d directory")
      val cwd = Files.createTempDirectory("cncf-startup-entity-default")
      val dir = Files.createDirectories(cwd.resolve("entity.d"))
      val file = dir.resolve("a.yaml")
      Files.writeString(
        file,
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p1_id_text
          |        name: default-entity
          |        age: 20
          |""".stripMargin
      )

      When("bootstrapping the runtime without explicit import config")
      val runtime = new CncfRuntime()
      try {
        val subsystem = _initialize(runtime, cwd, None)
        given ExecutionContext = _execution_context(
          subsystem.globalRuntimeContext.config.dataStoreSpace,
          subsystem.globalRuntimeContext.config.entityStoreSpace
        )

        Then("the default entity directory is imported")
        val space = subsystem.globalRuntimeContext.config.entityStoreSpace
        val entity = _person(_p1_id, "default-entity", 20)
        space.load(UnitOfWorkOp.EntityStoreLoad(entity.id, _persistent)) shouldBe
          Consequence.success(Some(entity))
      } finally {
        runtime.closeEmbedding()
      }
    }

    "import a single yaml file at bootstrap" in {
      Given("a bootstrap config that points to one entity yaml file")
      val cwd = Files.createTempDirectory("cncf-startup-entity-single")
      val file = cwd.resolve("entity.yaml")
      Files.writeString(
        file,
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p1_id_text
          |        name: taro
          |        age: 20
          |""".stripMargin
      )

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val subsystem = _initialize(runtime, cwd, Some(file.toString))
        given ExecutionContext = _execution_context(
          subsystem.globalRuntimeContext.config.dataStoreSpace,
          subsystem.globalRuntimeContext.config.entityStoreSpace
        )

        Then("the entity is available through the entity-store route")
        val space = subsystem.globalRuntimeContext.config.entityStoreSpace
        val entity = _person(_p1_id, "taro", 20)
        space.load(UnitOfWorkOp.EntityStoreLoad(entity.id, _persistent)) shouldBe
          Consequence.success(Some(entity))
      } finally {
        runtime.closeEmbedding()
      }
    }

    "import yaml files from a directory recursively in deterministic order" in {
      Given("a bootstrap config that points to a directory with nested entity yaml files")
      val cwd = Files.createTempDirectory("cncf-startup-entity-dir")
      val nested = Files.createDirectories(cwd.resolve("a"))
      val later = cwd.resolve("b.yaml")
      val earlier = nested.resolve("a.yaml")
      Files.writeString(
        earlier,
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p1_id_text
          |        name: nested-first
          |        age: 10
          |""".stripMargin
      )
      Files.writeString(
        later,
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p2_id_text
          |        name: root-second
          |        age: 11
          |""".stripMargin
      )

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val subsystem = _initialize(runtime, cwd, Some(cwd.toString))
        given ExecutionContext = _execution_context(
          subsystem.globalRuntimeContext.config.dataStoreSpace,
          subsystem.globalRuntimeContext.config.entityStoreSpace
        )

        Then("all entities are available through the entity-store route")
        val space = subsystem.globalRuntimeContext.config.entityStoreSpace
        val first = _person(_p1_id, "nested-first", 10)
        val second = _person(_p2_id, "root-second", 11)
        space.load(UnitOfWorkOp.EntityStoreLoad(first.id, _persistent)) shouldBe
          Consequence.success(Some(first))
        space.load(UnitOfWorkOp.EntityStoreLoad(second.id, _persistent)) shouldBe
          Consequence.success(Some(second))
      } finally {
        runtime.closeEmbedding()
      }
    }

    "fail when a selected yaml file has an unknown collection" in {
      Given("a bootstrap config that points to an entity yaml file with an unknown collection")
      val cwd = Files.createTempDirectory("cncf-startup-entity-unknown")
      val file = cwd.resolve("entity.yaml")
      Files.writeString(
        file,
        """entitystore:
          |  - collection: unknown.a.person
          |    records:
          |      - id: p1
          |        name: taro
          |        age: 20
          |""".stripMargin
      )

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val result = runtime.initializeForEmbedding(
          cwd = cwd,
          args = _args(cwd, file.toString)
        )

        Then("startup import fails explicitly")
        result match {
          case Consequence.Success(_) =>
            fail("expected startup import to fail")
          case Consequence.Failure(conclusion) =>
            conclusion.show should include("startup entity import collection is not registered")
        }
      } finally {
        runtime.closeEmbedding()
      }
    }

    "fail when a selected yaml file has no entitystore section" in {
      Given("a bootstrap config that points to a yaml file without entitystore")
      val cwd = Files.createTempDirectory("cncf-startup-entity-empty")
      val file = cwd.resolve("empty.yaml")
      Files.writeString(
        file,
        """datastore:
          |  - collection: startup_people
          |    records:
          |      - id: p1
          |        name: taro
          |""".stripMargin
      )

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val result = runtime.initializeForEmbedding(
          cwd = cwd,
          args = _args(cwd, file.toString)
        )

        Then("startup import fails explicitly")
        result match {
          case Consequence.Success(_) =>
            fail("expected startup import to fail")
          case Consequence.Failure(conclusion) =>
            conclusion.show should include("startup import file has no entitystore entries")
        }
      } finally {
        runtime.closeEmbedding()
      }
    }

    "fail when a selected yaml file has an empty entitystore section" in {
      Given("a bootstrap config that points to a yaml file with an empty entitystore section")
      val cwd = Files.createTempDirectory("cncf-startup-entity-empty-list")
      val file = cwd.resolve("empty-list.yaml")
      Files.writeString(
        file,
        """entitystore: []
          |""".stripMargin
      )

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val result = runtime.initializeForEmbedding(
          cwd = cwd,
          args = _args(cwd, file.toString)
        )

        Then("startup import fails explicitly")
        result match {
          case Consequence.Success(_) =>
            fail("expected startup import to fail")
          case Consequence.Failure(conclusion) =>
            conclusion.show should include("startup import file has no entitystore entries")
        }
      } finally {
        runtime.closeEmbedding()
      }
    }

    "import both explicit entity config and the default entity directory" in {
      Given("a bootstrap cwd with both explicit entity config and a default entity.d directory")
      val cwd = Files.createTempDirectory("cncf-startup-entity-override")
      val dir = Files.createDirectories(cwd.resolve("entity.d"))
      val defaultfile = dir.resolve("default.yaml")
      val explicitfile = cwd.resolve("explicit.yaml")
      Files.writeString(
        defaultfile,
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p2_id_text
          |        name: default-entity
          |        age: 20
          |""".stripMargin
      )
      Files.writeString(
        explicitfile,
        s"""entitystore:
          |  - collection: test.a.person
          |    records:
          |      - id: $_p1_id_text
          |        name: explicit-entity
          |        age: 21
          |""".stripMargin
      )

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val subsystem = _initialize(runtime, cwd, Some(explicitfile.toString))
        given ExecutionContext = _execution_context(
          subsystem.globalRuntimeContext.config.dataStoreSpace,
          subsystem.globalRuntimeContext.config.entityStoreSpace
        )

        Then("both sources are imported in deterministic order")
        val space = subsystem.globalRuntimeContext.config.entityStoreSpace
        val explicit = _person(_p1_id, "explicit-entity", 21)
        val default = _person(_p2_id, "default-entity", 20)
        space.load(UnitOfWorkOp.EntityStoreLoad(explicit.id, _persistent)) shouldBe
          Consequence.success(Some(explicit))
        space.load(UnitOfWorkOp.EntityStoreLoad(default.id, _persistent)) shouldBe
          Consequence.success(Some(default))
      } finally {
        runtime.closeEmbedding()
      }
    }

    "do nothing when no explicit config and no default entity directory exist" in {
      Given("a bootstrap cwd without explicit config or entity.d")
      val cwd = Files.createTempDirectory("cncf-startup-entity-none")

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val subsystem = _initialize(runtime, cwd, None)
        given ExecutionContext = _execution_context(
          subsystem.globalRuntimeContext.config.dataStoreSpace,
          subsystem.globalRuntimeContext.config.entityStoreSpace
        )

        Then("startup succeeds without importing any entities")
        val space = subsystem.globalRuntimeContext.config.entityStoreSpace
        space.load(UnitOfWorkOp.EntityStoreLoad(_p1_id, _persistent)) shouldBe Consequence.success(None)
      } finally {
        runtime.closeEmbedding()
      }
    }

    "fail when an entity URL fetch fails" in {
      Given("a bootstrap URL source whose fetch returns an error")
      val cwd = Files.createTempDirectory("cncf-startup-entity-url-fail")
      val server = _http_server("/entity.yaml", "not-found", 404)
      server.start()

      When("bootstrapping the runtime")
      val runtime = new CncfRuntime()
      try {
        val url = s"http://127.0.0.1:${server.getAddress.getPort}/entity.yaml"
        val result = runtime.initializeForEmbedding(
          cwd = cwd,
          args = Array(
            s"--cncf.datastore.sqlite.path=${cwd.resolve("startup-import.sqlite").toString}",
            s"--cncf.runtime.http.driver=real",
            s"--cncf.import.entity.file=${url}"
          ),
          extraComponents = _extra_components
        )

        Then("startup import fails explicitly")
        result match {
          case Consequence.Success(_) =>
            fail("expected startup import to fail")
          case Consequence.Failure(conclusion) =>
            conclusion.show should include("startup import URL fetch failed")
        }
      } finally {
        runtime.closeEmbedding()
        server.stop(0)
      }
    }
  }

  private def _initialize(
    runtime: CncfRuntime,
    cwd: Path,
    importpath: Option[String]
  ) = {
    val args = importpath match {
      case Some(path) => _args(cwd, path)
      case None => _args(cwd)
    }
    val result = runtime.initializeForEmbedding(
      cwd = cwd,
      args = args,
      extraComponents = _extra_components
    )
    result match {
      case Consequence.Success(subsystem) =>
        subsystem
      case Consequence.Failure(conclusion) =>
        fail(conclusion.show)
    }
  }

  private def _args(
    cwd: Path,
    importpath: String = ""
  ): Array[String] =
    if (importpath.isEmpty)
      Array(
        s"--cncf.datastore.sqlite.path=${cwd.resolve("startup-import.sqlite").toString}"
      )
    else
      Array(
        s"--cncf.datastore.sqlite.path=${cwd.resolve("startup-import.sqlite").toString}",
        s"--cncf.import.entity.file=${importpath}"
      )

  private def _http_server(
    path: String,
    body: String,
    status: Int = 200
  ): HttpServer = {
    val server = HttpServer.create(new InetSocketAddress(0), 0)
    server.createContext(path, new HttpHandler {
      def handle(exchange: HttpExchange): Unit = {
        val bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        exchange.sendResponseHeaders(status, bytes.length.toLong)
        val os = exchange.getResponseBody
        try os.write(bytes)
        finally os.close()
      }
    })
    server
  }

  private def _extra_components(
    subsystem: org.goldenport.cncf.subsystem.Subsystem
  ): Seq[Component] =
    _entity_components(subsystem, _persistent)

  private def _entity_components[E](
    subsystem: org.goldenport.cncf.subsystem.Subsystem,
    persistent: EntityPersistent[E],
    binding: Option[EntityRevisionBinding] = None
  ): Seq[Component] = {
    val component = new Component() {}
    val name = "startup_entity_registry"
    val componentid = org.goldenport.cncf.testutil.TestComponentFactory.componentId(name)
    val core = Component.Core.create(
      componentid.name,
      componentid,
      ComponentInstanceId.default(componentid),
      Protocol.Builder().build()
    )
    component.initialize(
      ComponentInit(
        subsystem = subsystem,
        core = core,
        origin = ComponentOrigin.Embed
      )
    )
    component.entitySpace.registerEntity("person", _collection(persistent, binding))
    Seq(component)
  }

  private def _collection[E](
    persistent: EntityPersistent[E],
    binding: Option[EntityRevisionBinding]
  ): EntityCollection[E] = {
    given EntityPersistent[E] = persistent
    val storerealm = new EntityRealm[E](
      entityName = "person",
      loader = EntityLoader[E](_ => None),
      state = new IdRef[EntityRealmState[E]](EntityRealmState(Map.empty))
    )
    val descriptor = EntityDescriptor(
      collectionId = _collection_id,
      plan = EntityRuntimePlan(
        entityName = "person",
        memoryPolicy = if (binding.isDefined) EntityMemoryPolicy.LoadToMemory else EntityMemoryPolicy.StoreOnly,
        workingSet = None,
        partitionStrategy = PartitionStrategy.byOrganizationMonthUTC,
        maxPartitions = 4,
        maxEntitiesPerPartition = 16
      ),
      persistent = persistent,
      revisionBinding = binding
    )
    new EntityCollection[E](
      descriptor = descriptor,
      storage = EntityStorage(storerealm, binding.map(_ =>
        new PartitionedMemoryRealm[E](strategy = PartitionStrategy.byOrganizationMonthUTC, idOf = persistent.id)
      ))
    )
  }

  private def _person(
    id: EntityId,
    name: String,
    age: Int
  ): PersonEntity =
    PersonEntity(id, name, age)

  private def _persistent: EntityPersistent[PersonEntity] =
    new EntityPersistent[PersonEntity] {
      def id(e: PersonEntity): EntityId = e.id
      def toRecord(e: PersonEntity): Record = e.toRecord()
      def fromRecord(r: Record): Consequence[PersonEntity] = {
        val m = r.asMap
        (m.get("id"), m.get("name"), m.get("age")) match {
          case (Some(id), Some(name), Some(age)) =>
            val entityid = EntityId.parse(id.toString)
            val agevalue = age match {
              case n: Number => Consequence.success(n.intValue())
              case x =>
                scala.util.Try(x.toString.toInt).toOption match {
                  case Some(n) => Consequence.success(n)
                  case None => Consequence.argumentInvalid("invalid person record")
                }
            }
            (entityid, agevalue) match {
              case (Consequence.Success(parsed), Consequence.Success(parsedage)) =>
                Consequence.success(PersonEntity(parsed, name.toString, parsedage))
              case (Consequence.Failure(conclusion), _) =>
                Consequence.operationInvalid(conclusion.show)
              case (_, Consequence.Failure(conclusion)) =>
                Consequence.operationInvalid(conclusion.show)
            }
          case _ =>
            Consequence.argumentInvalid("invalid person record")
        }
      }
    }

  private def _parse_entity_id(text: String): EntityId =
    EntityId.parse(text) match {
      case Consequence.Success(id) =>
        id
      case Consequence.Failure(conclusion) =>
        fail(conclusion.show)
    }

  private def _execution_context(
    datastorespace: org.goldenport.cncf.datastore.DataStoreSpace,
    entitystorespace: org.goldenport.cncf.entity.EntityStoreSpace,
    entityspace: Option[EntitySpace] = None
  ): ExecutionContext = {
    val observability = ObservabilityContext(
      traceId = TraceId("test", "startup_entity_import"),
      spanId = None,
      correlationId = None
    )
    lazy val context: ExecutionContext = ExecutionContext.create(runtime)
    lazy val runtime: RuntimeContext = new RuntimeContext(
      core = ScopeContext.Core(
        kind = ScopeKind.Runtime,
        name = "startup_entity_import_runtime",
        parent = None,
        observabilityContext = observability,
        httpDriverOption = Some(FakeHttpDriver.okText("nop")),
        datastore = Some(DataStoreContext(datastorespace)),
        entitystore = Some(EntityStoreContext(entitystorespace)),
        entityspace = entityspace.map(EntitySpaceContext(_))
      ),
      unitofworksupplier = () => new org.goldenport.cncf.unitofwork.UnitOfWork(context),
      unitofworkinterpreterfn = new (org.goldenport.cncf.unitofwork.UnitOfWorkOp ~> Consequence) {
        def apply[A](fa: org.goldenport.cncf.unitofwork.UnitOfWorkOp[A]): Consequence[A] =
          throw new UnsupportedOperationException("startup entity import test does not use unit of work")
      },
      commitaction = _ => (),
      abortaction = _ => (),
      disposeaction = _ => (),
      token = "startup_entity_import_test"
    )
    context
  }

  private final case class PersonEntity(
    id: EntityId,
    name: String,
    age: Int
  ) extends org.goldenport.cncf.entity.EntityPersistable {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "name" -> name,
        "age" -> age
      )
  }

  private final class IdRef[A](initial: A) extends Ref[cats.Id, A] {
    private var _value: A = initial
    def get: A = _value
    def set(a: A): Unit = _value = a
    override def getAndSet(a: A): A = { val p = _value; _value = a; p }
    def access: (A, A => Boolean) = {
      val snapshot = _value
      (snapshot, (next: A) => { _value = next; true })
    }
    override def tryUpdate(f: A => A): Boolean = { _value = f(_value); true }
    override def tryModify[B](f: A => (A, B)): Option[B] = {
      val (next, out) = f(_value)
      _value = next
      Some(out)
    }
    def update(f: A => A): Unit = _value = f(_value)
    def modify[B](f: A => (A, B)): B = {
      val (next, out) = f(_value)
      _value = next
      out
    }
    override def modifyState[B](state: cats.data.State[A, B]): B = {
      val (next, out) = state.run(_value).value
      _value = next
      out
    }
    override def tryModifyState[B](state: cats.data.State[A, B]): Option[B] = Some(modifyState(state))
    }
  }
