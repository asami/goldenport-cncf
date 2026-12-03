package org.goldenport.cncf.datastore

import java.nio.file.{Files, Path, Paths}
import java.time.{Clock, Instant, ZoneOffset}
import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit, TimeoutException}
import org.goldenport.Consequence
import org.goldenport.cncf.EntityIdFixtureBridge
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInit, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.config.ResolvedParameters
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.entity.{EntityConcurrencyPolicy, EntityMutationExecutionPolicy, EntityPersistent, EntityPersistentCreate, EntityRevisionRepresentation, EntityRevisionSpecSupport, RevisionPreconditionPolicy, StandardEntityStore}
import org.goldenport.cncf.subsystem.Subsystem
import org.goldenport.cncf.unitofwork.{UnitOfWorkResource, UnitOfWorkTermination}
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.protocol.Protocol
import org.goldenport.record.Record
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId}

/*
 * @since   Dec.  3, 2026
 * @version Dec.  3, 2026
 */
final class ManagedComponentDataStoreSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _component_id = ComponentId("org.example.LedgerProvider")
  private val _store_name = "daily-allowance"
  private val _policy_key = "cncf.component.org.example.ledger-provider.datastores.daily-allowance.policy"
  private val _path_key = "cncf.local-data.org.example.ledger-provider.daily-allowance.path"
  private val _collection = EntityCollectionId("test", "provider", "allowance")
  private val _entity_id = EntityIdFixtureBridge.fromParts("test", "provider", _collection, entropy = "daily")
  private val _marker_collection = DataStore.CollectionId("workflow_marker")
  private val _marker_id = DataStore.StringEntryId("state")

  "A managed named component datastore" should {
    "reserve, inspect and settle a detached revision through separate provider borrows" in {
      Given("a configured component-owned store and independent workflow contexts")
      _with_directory { root =>
        val database = root.resolve("allowance.db")
        _with_provider(Map(_policy_key -> "local-only", _path_key -> database.toString)) { (provider, owner) =>
          val binding = provider.bindC().TAKE
          val clock = Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC)
          val first = ExecutionContext.create(clock)
          val second = ExecutionContext.create()
          val wrongpath = root.resolve("workflow-override.db")
          second.runtime.setResolvedParameters(ResolvedParameters.fromResolvedConfiguration(
            _configuration(Map(_policy_key -> "local-only", _path_key -> wrongpath.toString))
          ))
          val workflowstore = first.dataStoreSpace.dataStore(_marker_collection).TAKE
          workflowstore.create(_marker_collection, _marker_id, Record.data("label" -> "workflow"))(using first).isSuccess shouldBe true
          val store = new StandardEntityStore()
          val executor = Executors.newSingleThreadExecutor()
          try {
            When("the reservation runs on its worker and a separate context observes and settles it")
            val reserved = executor.submit(new Callable[Consequence[Unit]] {
              def call(): Consequence[Unit] = binding.useC(first) { scoped =>
                scoped.core should be theSameInstanceAs first.core
                scoped.security should be theSameInstanceAs first.security
                scoped.observability should be theSameInstanceAs first.observability
                scoped.scope should be theSameInstanceAs first.scope
                scoped.clock shouldBe clock
                scoped.dataStoreSpace should not be theSameInstanceAs(first.dataStoreSpace)
                scoped.entitySpace should not be theSameInstanceAs(first.entitySpace)
                _register(scoped)
                store.create(Ledger(_entity_id, "reserved"))(using summon[EntityPersistentCreate[Ledger]], scoped).map(_ => ())
              }
            }).get(10, TimeUnit.SECONDS)
            val settled = binding.useC(second) { scoped =>
              scoped.entitySpace.entityOption(_collection) shouldBe None
              _register(scoped)
              given ExecutionContext = scoped
              store.loadDetached[Ledger](_entity_id).flatMap {
                case Some(previous) =>
                  val policy = EntityMutationExecutionPolicy(
                    concurrencyPolicy = EntityConcurrencyPolicy.Optimistic,
                    preconditionPolicy = RevisionPreconditionPolicy.ObservedRequired,
                    observedRevision = Some(previous.revision)
                  )
                  previous.entity.state shouldBe "reserved"
                  store.updateDetached(previous.entity.copy(state = "settled"), Some(previous.revision), policy)
                case None => fail("The named store lost the reservation")
              }
            }
            val observed = binding.useC(first) { scoped =>
              _register(scoped)
              given ExecutionContext = scoped
              store.loadDetached[Ledger](_entity_id)
            }

            Then("both contexts reach the same durable record while the caller's workflow state stays intact")
            reserved shouldBe Consequence.unit
            settled.TAKE.revision.value shouldBe 2L
            observed.TAKE.map(_.entity.state) shouldBe Some("settled")
            first.entitySpace.entityOption(_collection) shouldBe None
            first.dataStoreSpace.dataStore(_marker_collection).TAKE should be theSameInstanceAs workflowstore
            workflowstore.load(_marker_collection, _marker_id)(using first).TAKE.flatMap(_.getString("label")) shouldBe Some("workflow")
            Files.exists(wrongpath) shouldBe false
            owner.systemNode.activeLeaseCount shouldBe 0
          } finally executor.shutdown()
        }
        _with_provider(Map(_policy_key -> "local-only", _path_key -> database.toString)) { (provider, _) =>
          val reopened = provider.bindC().TAKE.useC(ExecutionContext.create()) { scoped =>
            given ExecutionContext = scoped
            _register(scoped)
            new StandardEntityStore().loadDetached[Ledger](_entity_id)
          }
          reopened.TAKE.map(_.entity.state) shouldBe Some("settled")
        }
      }
    }

    "refuse missing and unavailable named stores during component initialization" in {
      Given("a generic workflow store and a dedicated path whose parent is a file")
      _with_directory { root =>
        val generic = root.resolve("workflow.db")
        val invalidparent = Files.createFile(root.resolve("bad-parent"))
        val settings = Map("cncf.datastore.sqlite.path" -> generic.toString)

        When("the owner initializes a provider that requires the named store")
        _with_owner(settings) { owner =>
          val provider = new LedgerProvider(requireStore = true)
          provider.initializeC(ComponentInit(owner, provider.core, ComponentOrigin.Builtin)).isSuccess shouldBe false
          owner.systemNode.activeLeaseCount shouldBe 0
        }
        _with_owner(settings ++ Map(_policy_key -> "local-only", _path_key -> invalidparent.resolve("ledger.db").toString)) { owner =>
          val provider = new LedgerProvider(requireStore = true)
          provider.initializeC(ComponentInit(owner, provider.core, ComponentOrigin.Builtin)).isSuccess shouldBe false
          owner.systemNode.activeLeaseCount shouldBe 0
        }

        Then("the generic store was never opened")
        Files.exists(generic) shouldBe false
      }
    }

    "retain the worker's lease through caller timeout and reject an expired borrow" in {
      Given("a worker holding its provider callback open after acquisition")
      _with_directory { root =>
        _with_provider(Map(_policy_key -> "local-only", _path_key -> root.resolve("allowance.db").toString)) { (provider, owner) =>
          val binding = provider.bindC().TAKE
          val caller = ExecutionContext.create()
          val entered = new CountDownLatch(1)
          val release = new CountDownLatch(1)
          val finished = new CountDownLatch(1)
          val retained = new java.util.concurrent.atomic.AtomicReference[ExecutionContext]()
          val result = new java.util.concurrent.atomic.AtomicReference[Consequence[Unit]]()
          val disposed = new java.util.concurrent.atomic.AtomicInteger()
          val resource = new UnitOfWorkResource {
            def releaseC(termination: UnitOfWorkTermination): Consequence[Unit] = {
              termination shouldBe UnitOfWorkTermination.Disposed
              owner.systemNode.activeLeaseCount shouldBe 1
              disposed.incrementAndGet()
              Consequence.unit
            }
          }
          val executor = Executors.newSingleThreadExecutor()
          try {
            val worker = executor.submit(new Runnable {
              def run(): Unit = try {
                result.set(binding.useC(caller) { scoped =>
                  scoped.unitOfWork should not be theSameInstanceAs(caller.unitOfWork)
                  scoped.unitOfWork.registerResourceC(resource).isSuccess shouldBe true
                  retained.set(scoped)
                  entered.countDown()
                  release.await(10, TimeUnit.SECONDS) shouldBe true
                  scoped.dataStoreSpace.dataStore(_marker_collection).flatMap(
                    _.create(_marker_collection, _marker_id, Record.data("label" -> "allowance"))(using scoped))
                })
              } finally finished.countDown()
            })
            entered.await(10, TimeUnit.SECONDS) shouldBe true

            When("the caller stops waiting without interrupting the worker")
            intercept[TimeoutException] { worker.get(1, TimeUnit.MILLISECONDS) }
            worker.cancel(false) shouldBe true
            owner.systemNode.activeLeaseCount shouldBe 1
            release.countDown()
            finished.await(10, TimeUnit.SECONDS) shouldBe true

            Then("the worker finishes normally and the expired scoped view never falls back to the workflow DB")
            result.get() shouldBe Consequence.unit
            disposed.get() shouldBe 1
            owner.systemNode.activeLeaseCount shouldBe 0
            val expired = retained.get()
            val denied = expired.dataStoreSpace.dataStore(_marker_collection).flatMap(
              _.load(_marker_collection, _marker_id)(using expired))
            denied.isSuccess shouldBe false
            caller.dataStoreSpace.dataStore(_marker_collection).flatMap(
              _.load(_marker_collection, _marker_id)(using caller)).TAKE shouldBe None
            val failed = binding.useC(caller) { scoped =>
              scoped.unitOfWork.registerResourceC(resource).isSuccess shouldBe true
              throw new IllegalStateException("fixture exception")
            }
            failed.isSuccess shouldBe false
            disposed.get() shouldBe 2
            owner.systemNode.activeLeaseCount shouldBe 0
          } finally {
            release.countDown()
            executor.shutdown()
            executor.awaitTermination(10, TimeUnit.SECONDS)
          }
        }
      }
    }
  }

  private final case class Ledger(id: EntityId, state: String)

  private given EntityPersistent[Ledger] with {
    def id(entity: Ledger): EntityId = entity.id
    def toRecord(entity: Ledger): Record = Record.dataAuto("id" -> entity.id, "state" -> entity.state)
    def fromRecord(record: Record): Consequence[Ledger] =
      record.getString("state").map(value => Consequence.success(Ledger(_entity_id, value)))
        .getOrElse(Consequence.argumentMissing("state"))
  }

  private given EntityPersistentCreate[Ledger] with {
    def id(entity: Ledger): Option[EntityId] = Some(entity.id)
    def collection(entity: Ledger): EntityCollectionId = _collection
    def toRecord(entity: Ledger): Record = summon[EntityPersistent[Ledger]].toRecord(entity)
  }

  private def _register(context: ExecutionContext): Unit =
    EntityRevisionSpecSupport.registerRevisionBinding(context, _collection, summon[EntityPersistent[Ledger]],
      EntityRevisionRepresentation.Detached, EntityConcurrencyPolicy.Optimistic)

  private def _configuration(values: Map[String, String]): ResolvedConfiguration =
    ResolvedConfiguration(Configuration(values.view.mapValues(ConfigurationValue.StringValue.apply).toMap),
      ConfigurationTrace.empty)

  private def _with_owner(values: Map[String, String])(f: Subsystem => Unit): Unit = {
    val owner = new Subsystem(name = "named-store-fixture", configuration = _configuration(values))
    try f(owner)
    finally Subsystem.shutdownOwned(owner)
  }

  private def _with_provider(values: Map[String, String])(f: (LedgerProvider, Subsystem) => Unit): Unit =
    _with_owner(values) { owner =>
      val provider = new LedgerProvider(requireStore = false)
      provider.initialize(ComponentInit(owner, provider.core, ComponentOrigin.Builtin))
      f(provider, owner)
    }

  private def _with_directory(f: Path => Unit): Unit = {
    val work = Files.createDirectories(Paths.get("target", "cncf-test", "work")).toAbsolutePath
    val directory = Files.createTempDirectory(work, "named-provider-store-")
    try f(directory)
    finally {
      val paths = Files.walk(directory)
      try paths.sorted(java.util.Comparator.reverseOrder[Path]()).forEach(Files.deleteIfExists(_))
      finally paths.close()
    }
  }

  private final class LedgerProvider(requireStore: Boolean) extends Component {
    override val core: Component.Core = Component.Core.create(
      name = _component_id.name,
      componentId = _component_id,
      instanceId = ComponentInstanceId.default(_component_id),
      protocol = Protocol.empty
    )

    def bindC(): Consequence[ManagedComponentDataStore] = bind_managed_named_datastore_c(_store_name)

    override protected def initialize_component_c(params: ComponentInit): Consequence[Unit] =
      if (requireStore) bindC().map(_ => ()) else Consequence.unit
  }
}
