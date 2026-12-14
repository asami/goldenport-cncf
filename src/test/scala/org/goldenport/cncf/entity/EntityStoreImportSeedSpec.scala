package org.goldenport.cncf.entity

import cats.~>
import org.goldenport.Consequence
import org.goldenport.cncf.context.{DataStoreContext, EntityStoreContext, ExecutionContext, ObservabilityContext, Principal, PrincipalId, RuntimeContext, ScopeContext, ScopeKind, SecurityContext, SecurityLevel, TraceId}
import org.goldenport.cncf.datastore.{DataStore, DataStoreSpace}
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkOp}
import org.goldenport.record.Record
import org.goldenport.schema.{Multiplicity, ValueDomain}
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId, EntityRevision}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Mar. 27, 2026
 *  version Apr. 10, 2026
 *  version Apr. 14, 2026
 *  version Apr. 26, 2026
 *  version Sep. 28, 2026
 * @version Dec. 15, 2026
 * @author  ASAMI, Tomoharu
 */
final class EntityStoreImportSeedSpec
  extends AnyWordSpec
  with Matchers
  with GivenWhenThen {
  import EntityStoreImportSeedSpec.{MappedSeedEntity, _mapped_seed_persistent}

  private val _collection_id = EntityCollectionId("test", "a", "import_seed_person")

  "EntityStoreSpace.importSeed" should {
    "import entities and make them loadable through the entity-store route" in {
      Given("an in-memory entity-store space and a matching persistent codec")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(datastorespace, entitystorespace)
      given EntityPersistent[PersonEntity] = _person_persistent
      val e1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "p1", _collection_id, entropy = "p1"), "taro")

      val seed = EntityStoreSeed(
        Vector(
          EntityStoreSeedEntry(e1)
        )
      )

      When("importing the seed")
      val imported = entitystorespace.importSeed(seed)

      Then("the entities can be loaded through the entity-store route")
      imported shouldBe Consequence.unit
      entitystorespace.load(
        UnitOfWorkOp.EntityStoreLoad(e1.id, summon[EntityPersistent[PersonEntity]])
      ) shouldBe Consequence.success(Some(e1))
    }

    "import entities using the formal store record shape" in {
      Given("a persistent codec whose view record differs from its store record")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(datastorespace, entitystorespace)
      given EntityPersistent[StoreStylePersonEntity] = _store_style_person_persistent
      val e1 = StoreStylePersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "s1", _store_style_collection_id, entropy = "s1"), "hanako")

      When("importing the seed")
      val imported = entitystorespace.importSeed(EntityStoreSeed(Vector(EntityStoreSeedEntry(e1))))
      val stored = for {
        _ <- imported
        ds <- datastorespace.dataStore(DataStore.CollectionId.EntityStore(_store_style_collection_id))
        rec <- ds.load(
          DataStore.CollectionId.EntityStore(_store_style_collection_id),
          DataStore.EntryId(e1.id)
        )
      } yield rec

      Then("the datastore receives the DB record, not the view record")
      stored.map(_.flatMap(_.getString("store_name"))) shouldBe Consequence.success(Some("hanako"))
      stored.map(_.flatMap(_.getString("displayName"))) shouldBe Consequence.success(None)
      entitystorespace.load(
        UnitOfWorkOp.EntityStoreLoad(e1.id, summon[EntityPersistent[StoreStylePersonEntity]])
      ) shouldBe Consequence.success(Some(e1))
    }

    "store mapped seed values as provider text and keep the revision on reseed" in {
      Given("a seeded entity with an ordered list mapped to a physical text column")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(datastorespace, entitystorespace)
      given EntityPersistent[MappedSeedEntity] = _mapped_seed_persistent
      val id = org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "mapped", _collection_id, entropy = "mapped")
      val entity = MappedSeedEntity(id, Vector("alpha", "beta"))
      val collection = DataStore.CollectionId.EntityStore(_collection_id)
      val entryid = DataStore.EntryId(id)
      val store = datastorespace.dataStore(collection).get.get

      When("importing and reading the seed through the datastore and entity APIs")
      entitystorespace.importSeed(EntityStoreSeed(Vector(EntityStoreSeedEntry(entity)))) shouldBe Consequence.unit
      val initial = store.load(collection, entryid).get.flatten.get

      Then("the datastore has the encoded text and normal reads reconstruct the entity")
      initial.getAny("content_references") shouldBe Some("""["alpha","beta"]""")
      initial.getAny("contentReferences") shouldBe None
      EntityConcurrencyMetadata.revision(initial) shouldBe Consequence.success(EntityRevision.INITIAL)
      entitystorespace.load(UnitOfWorkOp.EntityStoreLoad(id, _mapped_seed_persistent)) shouldBe
        Consequence.success(Some(entity))

      When("reseeding the same identity after its stored revision has advanced")
      val existing = EntityConcurrencyMetadata.withoutManagedField(initial) ++
        Record.dataAuto(EntityConcurrencyMetadata.STORAGE_FIELD_NAME -> 7L)
      store.save(collection, entryid, existing).get shouldBe defined
      val updated = entity.copy(references = Vector("gamma", "delta"))
      entitystorespace.importSeed(EntityStoreSeed(Vector(EntityStoreSeedEntry(updated)))) shouldBe Consequence.unit

      Then("the new payload uses the same mapping and keeps the existing revision")
      val reseeded = store.load(collection, entryid).get.flatten.get
      reseeded.getAny("content_references") shouldBe Some("""["gamma","delta"]""")
      EntityConcurrencyMetadata.revision(reseeded) shouldBe EntityRevision.createC(7L)
      entitystorespace.load(UnitOfWorkOp.EntityStoreLoad(id, _mapped_seed_persistent)) shouldBe
        Consequence.success(Some(updated))
    }
  }

  private def _execution_context(
    datastorespace: DataStoreSpace,
    entitystorespace: EntityStoreSpace
  ): ExecutionContext = {
    val observability = ObservabilityContext(
      traceId = TraceId("test", "seed"),
      spanId = None,
      correlationId = None
    )
    lazy val context: ExecutionContext = ExecutionContext.create(runtime)
    lazy val runtime: RuntimeContext = new RuntimeContext(
      core = ScopeContext.Core(
        kind = ScopeKind.Runtime,
        name = "entity-store-import-seed-runtime",
        parent = None,
        observabilityContext = observability,
        httpDriverOption = None,
        datastore = Some(DataStoreContext(datastorespace)),
        entitystore = Some(EntityStoreContext(entitystorespace))
      ),
      unitofworksupplier = () => new UnitOfWork(context),
      unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
        def apply[A](fa: UnitOfWorkOp[A]): Consequence[A] = {
          val _ = fa
          throw new UnsupportedOperationException("unitOfWorkInterpreter is not used in this spec")
        }
      },
      commitaction = _ => (),
      abortaction = _ => (),
      disposeaction = _ => (),
      token = "entity-store-import-seed-runtime-context"
    )
    val _ = context
    context
  }

  private final case class PersonEntity(
    id: EntityId,
    name: String
  ) extends EntityPersistable {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "name" -> name
      )
  }

  private def _person_persistent: EntityPersistent[PersonEntity] =
    new EntityPersistent[PersonEntity] {
      def id(e: PersonEntity): EntityId = e.id
      def toRecord(e: PersonEntity): Record = e.toRecord()
      def fromRecord(r: Record): Consequence[PersonEntity] = {
        val m = r.asMap
        (m.get("id"), m.get("name")) match {
          case (Some(id: EntityId), Some(name: String)) =>
            Consequence.success(PersonEntity(id, name))
          case _ =>
            Consequence.argumentInvalid("invalid person record")
        }
      }
    }

  private val _store_style_collection_id = EntityCollectionId("test", "a", "import_seed_store_style_person")

  private final case class StoreStylePersonEntity(
    id: EntityId,
    name: String
  ) extends EntityPersistable {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "displayName" -> name
      )
  }

  private def _store_style_person_persistent: EntityPersistent[StoreStylePersonEntity] =
    new EntityPersistent[StoreStylePersonEntity] {
      def id(e: StoreStylePersonEntity): EntityId = e.id
      def toRecord(e: StoreStylePersonEntity): Record = e.toRecord()
      def fromRecord(r: Record): Consequence[StoreStylePersonEntity] =
        Consequence.argumentInvalid("view record decoder must not be used for store records")
      override def toStoreRecord(e: StoreStylePersonEntity): Record =
        Record.dataAuto(
          "id" -> e.id,
          "store_name" -> e.name
        )
      override def fromStoreRecord(r: Record): Consequence[StoreStylePersonEntity] = {
        val m = r.asMap
        (m.get("id"), m.get("store_name")) match {
          case (Some(id: EntityId), Some(name: String)) =>
            Consequence.success(StoreStylePersonEntity(id, name))
          case _ =>
            Consequence.argumentInvalid("invalid store style person record")
        }
      }
    }
}

object EntityStoreImportSeedSpec {
  private[cncf] final case class MappedSeedEntity(id: EntityId, references: Vector[String])

  private[cncf] val _mapped_seed_persistent: EntityPersistent[MappedSeedEntity] =
    new EntityPersistent[MappedSeedEntity] {
      private val _reference_binding = EntityStoreFieldBinding.array(EntityStoreFieldBinding.string)
      override val storeRowMapping: Option[EntityStoreRowMapping] = Some(EntityStoreRowMapping(
        Vector(EntityStoreField(
          "contentReferences",
          "content_references",
          ValueDomain(_reference_binding.datatype, Multiplicity.ZeroMore),
          _reference_binding
        )),
        Set("id", EntityConcurrencyMetadata.STORAGE_FIELD_NAME)
      ))

      def id(value: MappedSeedEntity): EntityId = value.id

      def toRecord(value: MappedSeedEntity): Record =
        Record.createFull(Vector("id" -> value.id, "contentReferences" -> value.references))

      def fromRecord(record: Record): Consequence[MappedSeedEntity] =
        (record.getAny("id"), record.getStringVector("contentReferences")) match {
          case (Some(id: EntityId), Some(references)) =>
            Consequence.success(MappedSeedEntity(id, references))
          case (Some(id: String), Some(references)) =>
            EntityId.parse(id).map(MappedSeedEntity(_, references))
          case _ => Consequence.argumentInvalid("invalid mapped seed record")
        }
    }
}
