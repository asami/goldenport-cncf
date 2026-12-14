package org.goldenport.cncf.entity

import cats.~>
import org.goldenport.Consequence
import org.goldenport.cncf.context.{DataStoreContext, EntitySpaceContext, EntityStoreContext, ExecutionContext, ObservabilityContext, Principal, PrincipalId, RuntimeContext, ScopeContext, ScopeKind, SecurityContext, SecurityLevel, TraceId}
import org.goldenport.cncf.datastore.{DataStore, DataStoreSpace}
import org.goldenport.cncf.entity.runtime.EntitySpace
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

    "import the formal store record and replace the detached revision alias" in {
      Given("a detached collection with a persistent codec whose store record supplies a managed alias")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(datastorespace, entitystorespace)
      given EntityPersistent[StoreStylePersonEntity] = _store_style_person_persistent
      EntityRevisionSpecSupport.registerRevisionBinding(
        summon[ExecutionContext], _store_style_collection_id, _store_style_person_persistent, EntityRevisionRepresentation.Detached
      )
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

      Then("the datastore receives the store record with the canonical initial detached revision")
      stored.map(_.flatMap(_.getString("store_name"))) shouldBe Consequence.success(Some("hanako"))
      stored.map(_.flatMap(_.getString("displayName"))) shouldBe Consequence.success(None)
      stored.map(_.flatMap(_.getAny(EntityConcurrencyMetadata.LOGICAL_FIELD_NAME))) shouldBe Consequence.success(None)
      stored.map(_.flatMap(_.getAny(EntityConcurrencyMetadata.STORAGE_FIELD_NAME))) shouldBe
        Consequence.success(Some(EntityRevision.INITIAL.value))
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

    "initialize and retain the embedded revision of a registered collection" in {
      Given("an embedded collection and a mapped entity carrying its own revision")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      val context = _execution_context(datastorespace, entitystorespace)
      given ExecutionContext = context
      given EntityPersistent[MappedSeedEntity] = _mapped_seed_persistent
      val representation = EntityRevisionRepresentation.Embedded
      EntityRevisionSpecSupport.registerRevisionBinding(context, _collection_id, _mapped_seed_persistent, representation)
      val binding = EntityRevisionBinding(representation)
      val id = org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "embedded", _collection_id, entropy = "embedded")
      val entity = MappedSeedEntity(id, Vector("alpha", "beta"), EntityRevision.createC(12L).get.get)
      val collection = DataStore.CollectionId.EntityStore(_collection_id)
      val entryid = DataStore.EntryId(id)
      val store = datastorespace.dataStore(collection).get.get

      When("importing the entity as a new seed")
      entitystorespace.importSeed(EntityStoreSeed(Vector(EntityStoreSeedEntry(entity)))) shouldBe Consequence.unit
      val initial = store.load(collection, entryid).get.flatten.get

      Then("the normal read returns the initial embedded revision and the encoded payload")
      initial.getAny("cncf_revision") shouldBe None
      initial.getAny("content_references") shouldBe Some("""["alpha","beta"]""")
      binding.revision(initial) shouldBe Consequence.success(EntityRevision.INITIAL)
      entitystorespace.load(UnitOfWorkOp.EntityStoreLoad(id, _mapped_seed_persistent)) shouldBe
        Consequence.success(Some(entity.copy(revision = EntityRevision.INITIAL)))

      When("a later revision exists and the same identity is reseeded with a new payload")
      val current = EntityRevision.createC(7L).get.get
      val existing = binding.withoutManagedRevision(initial) ++
        Record.dataAuto(binding.storageFieldName -> current.value)
      store.save(collection, entryid, existing).get shouldBe defined
      val updated = entity.copy(references = Vector("gamma", "delta"))
      entitystorespace.importSeed(EntityStoreSeed(Vector(EntityStoreSeedEntry(updated)))) shouldBe Consequence.unit

      Then("the new payload can be read with the stored revision")
      val reseeded = store.load(collection, entryid).get.flatten.get
      reseeded.getAny("cncf_revision") shouldBe None
      binding.revision(reseeded) shouldBe Consequence.success(current)
      entitystorespace.load(UnitOfWorkOp.EntityStoreLoad(id, _mapped_seed_persistent)) shouldBe
        Consequence.success(Some(updated.copy(revision = current)))
    }

    "decode the applicable revision before writing a seed and updating the cache" in {
      Given("an embedded collection whose decoder admits different payloads at the initial and advanced revisions")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      val context = _execution_context(datastorespace, entitystorespace)
      given ExecutionContext = context
      val current = EntityRevision.createC(7L).get.get
      val persistent = new EntityPersistent[MappedSeedEntity] {
        override def storeRowMapping: Option[EntityStoreRowMapping] = _mapped_seed_persistent.storeRowMapping
        def id(value: MappedSeedEntity): EntityId = value.id
        def toRecord(value: MappedSeedEntity): Record = _mapped_seed_persistent.toRecord(value)
        def fromRecord(record: Record): Consequence[MappedSeedEntity] =
          _mapped_seed_persistent.fromRecord(record).flatMap { entity =>
            if (entity.revision == current && entity.references == Vector("invalid"))
              Consequence.argumentInvalid("replacement cannot be decoded at the stored revision")
            else if (entity.revision != current && entity.references == Vector("advanced-only"))
              Consequence.argumentInvalid("replacement requires the stored revision")
            else
              Consequence.success(entity)
          }
      }
      val representation = EntityRevisionRepresentation.Embedded
      EntityRevisionSpecSupport.registerRevisionBinding(context, _collection_id, persistent, representation)
      val registered = context.entitySpace.entity[MappedSeedEntity](_collection_id.print)
      val collection = DataStore.CollectionId.EntityStore(_collection_id)
      val id = org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "rejected", _collection_id, entropy = "rejected")
      val entryid = DataStore.EntryId(id)
      val store = datastorespace.dataStore(collection).get.get
      val existing = MappedSeedEntity(id, Vector("previous"), current)
      val row = persistent.toStoreRecordC(_collection_id, existing).get.get
      store.save(collection, entryid, row).get shouldBe defined
      registered.storage.storeRealm.put(existing)

      When("reseeding the same ID with the replacement payload")
      val replacement = MappedSeedEntity(id, Vector("invalid"))
      val seed = EntityStoreSeed(Vector(EntityStoreSeedEntry(replacement)))
      val result = entitystorespace.importSeed(seed, registered.descriptor)(registered.storage.storeRealm.put)

      Then("decoding rejects the replacement before the existing row or cached entity is changed")
      result match {
        case Consequence.Failure(conclusion) =>
          conclusion.show should include("replacement cannot be decoded at the stored revision")
        case Consequence.Success(_) =>
          fail("expected the replacement to fail decoding")
      }
      store.load(collection, entryid) shouldBe Consequence.success(Some(row))
      registered.storage.storeRealm.get(id) shouldBe Some(existing)

      When("reseeding with a payload that requires the advanced revision")
      val advanced = MappedSeedEntity(id, Vector("advanced-only"))
      val reseed = EntityStoreSeed(Vector(EntityStoreSeedEntry(advanced)))
      val accepted = entitystorespace.importSeed(reseed, registered.descriptor)(registered.storage.storeRealm.put)

      Then("the stored revision governs decoding and both read paths expose the replacement")
      val updated = advanced.copy(revision = current)
      accepted shouldBe Consequence.unit
      entitystorespace.load(UnitOfWorkOp.EntityStoreLoad(id, persistent)) shouldBe Consequence.success(Some(updated))
      registered.storage.storeRealm.get(id) shouldBe Some(updated)

      When("the same payload is seeded for an identity with no stored revision")
      val missingid = org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "missing", _collection_id, entropy = "missing")
      val fresh = EntityStoreSeed(Vector(EntityStoreSeedEntry(advanced.copy(id = missingid))))
      val rejected = entitystorespace.importSeed(fresh, registered.descriptor)(registered.storage.storeRealm.put)

      Then("the initial-revision rejection leaves the new identity absent from the store and cache")
      rejected match {
        case Consequence.Failure(conclusion) =>
          conclusion.show should include("replacement requires the stored revision")
        case Consequence.Success(_) =>
          fail("expected a new seed to require decoding at the initial revision")
      }
      store.load(collection, DataStore.EntryId(missingid)) shouldBe Consequence.success(None)
      registered.storage.storeRealm.get(missingid) shouldBe None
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
        entitystore = Some(EntityStoreContext(entitystorespace)),
        entityspace = Some(EntitySpaceContext(new EntitySpace()))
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
          "store_name" -> e.name,
          EntityConcurrencyMetadata.LOGICAL_FIELD_NAME -> 13L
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
  private[cncf] final case class MappedSeedEntity(
    id: EntityId,
    references: Vector[String],
    revision: EntityRevision = EntityRevision.INITIAL
  )

  private[cncf] val _mapped_seed_persistent: EntityPersistent[MappedSeedEntity] =
    new EntityPersistent[MappedSeedEntity] {
      private val _reference_binding = EntityStoreFieldBinding.array(EntityStoreFieldBinding.string)
      private val _revision_binding = EntityStoreFieldBinding.nativeScalar[EntityRevision](
        EntityRevision.DATA_TYPE, EntityStoreScalarRepresentation.Number, "declared:org.simplemodeling.model.datatype.EntityRevision"
      )
      override val storeRowMapping: Option[EntityStoreRowMapping] = Some(EntityStoreRowMapping(
        Vector(
          EntityStoreField(
            "contentReferences", "content_references",
            ValueDomain(_reference_binding.datatype, Multiplicity.ZeroMore), _reference_binding
          ),
          EntityStoreField(
            "revision", "revision",
            ValueDomain(_revision_binding.datatype, Multiplicity.One), _revision_binding
          )
        ),
        Set("id", EntityConcurrencyMetadata.STORAGE_FIELD_NAME)
      ))

      def id(value: MappedSeedEntity): EntityId = value.id

      def toRecord(value: MappedSeedEntity): Record =
        Record.createFull(Vector(
          "id" -> value.id,
          "contentReferences" -> value.references,
          "revision" -> value.revision
        ))

      def fromRecord(record: Record): Consequence[MappedSeedEntity] = {
        val identity = record.getAny("id") match {
          case Some(id: EntityId) => Consequence.success(id)
          case Some(id: String) => EntityId.parse(id)
          case _ => Consequence.argumentInvalid("invalid mapped seed id")
        }
        for {
          id <- identity
          references <- record.getStringVector("contentReferences")
            .map(Consequence.success).getOrElse(Consequence.argumentMissing("contentReferences"))
          revision <- record.getAny("revision") match {
            case Some(value) => EntityRevision.createC(value)
            case None => Consequence.success(EntityRevision.INITIAL)
          }
        } yield MappedSeedEntity(id, references, revision)
      }
    }
}
