package org.goldenport.cncf.unitofwork

import cats.~>
import scala.collection.mutable.ListBuffer
import org.goldenport.Consequence
import org.goldenport.cncf.context.{Capability, CorrelationId, DataStoreContext, EntityStoreContext, ExecutionContext, ObservabilityContext, Principal, PrincipalId, RuntimeContext, ScopeContext, ScopeKind, SecurityContext, SecurityLevel, TraceId}
import org.goldenport.cncf.datastore.{DataStore, DataStoreSpace}
import org.goldenport.cncf.datastore.sql.SqlDataStore
import org.goldenport.cncf.directive.{Query, SearchResult}
import org.goldenport.cncf.entity.{EntityOwnerReference, EntityPersistent, EntityPersistentCreate, EntityQuery, EntitySearchScope, EntityStore, EntityStoreField, EntityStoreFieldBinding, EntityStoreRowMapping, EntityStoreSpace, EntityVisibilityScope, SimpleEntityStorageShapePolicy}
import org.goldenport.cncf.http.FakeHttpDriver
import org.goldenport.cncf.testutil.EntityRevisionFixture
import org.goldenport.cncf.log.{LogBackend, LogBackendHolder}
import org.goldenport.cncf.security.{AuthenticationProviderIdentity, EntityAbacCondition, EntityAccessMode, EntityAccessRelation, OperationAccessPolicy, SecurityAuthenticationProvenance}
import org.goldenport.datatype.PathName
import org.goldenport.record.Record
import org.goldenport.schema.{ValueDomain, XString}
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId}
import org.simplemodeling.model.directive.Condition
import org.simplemodeling.model.value.SecurityAttributes
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Apr.  7, 2026
 *  version Jul. 25, 2026
 * @version Sep. 17, 2026
 * @author  ASAMI, Tomoharu
 */
final class UnitOfWorkSearchAuthorizationSpec
  extends AnyWordSpec
  with Matchers
  with GivenWhenThen {

  private val _cid = EntityCollectionId("test", "auth", "person")

  "Exact owner entity store" should {
    "authorize a mapped SQLite row using its own provider-issued owner after reopen" in {
      Given("an opted-in SQLite collection and a generated-style mapping which cannot carry framework owner metadata")
      val cid = EntityCollectionId("test", "owner", "mapped_owner_fixture")
      val id = org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "owner", cid, entropy = "mapped")
      val collection = DataStore.CollectionId.EntityStore(cid)
      val entry = DataStore.EntryId(id)
      val db = java.nio.file.Files.createTempFile("cncf-mapped-owner", ".db")
      val binding = AuthenticationProviderIdentity("binding", "provider", "component")
      val config = SqlDataStore.Config(exactOwnerCollections = Set(cid.print))
      val store = EntityStore.standard()
      val space = new EntityStoreSpace().addEntityStore(store)
      val managed = SimpleEntityStorageShapePolicy.managementLogicalFields ++
        SimpleEntityStorageShapePolicy.securityIdentityLogicalFields ++ Vector("id", "name", "permission")
      val mapping = EntityStoreRowMapping(
        Vector(EntityStoreField("title", "mapped_title", ValueDomain(XString), EntityStoreFieldBinding.string)),
        managed.flatMap(name => Vector(name, SimpleEntityStorageShapePolicy.targetName(name))).toSet)
      val persistent = new EntityPersistent[OwnerRow] {
        override def storeRowMapping: Option[EntityStoreRowMapping] = Some(mapping)
        def id(e: OwnerRow): EntityId = org.simplemodeling.model.datatype.EntityId.parse(e.record.getString("id").get).TAKE
        def toRecord(e: OwnerRow): Record = e.record
        def fromRecord(record: Record): Consequence[OwnerRow] =
          if (record.fields.exists(field => EntityOwnerReference.isField(field.key)))
            Consequence.configurationInvalid("Owner metadata reached the application decoder")
          else Consequence.success(OwnerRow(EntityPersistent.withoutSecurityAttributes(record)))
      }
      val create = EntityPersistentCreate.fromPersistent(persistent)
      val entity = OwnerRow(Record.dataAuto("id" -> id.print, "title" -> "visible to its owner"))
      val search = EntityQuery[OwnerRow](cid, Query.plan(Record.empty, includeTotal = true),
        EntitySearchScope.Store, Some(EntityVisibilityScope.Admin))
      val authorization = UnitOfWorkAuthorization(resourceFamily = "domain", resourceType = Some(cid.name),
        accessKind = "search/list")
      def _context_(data: DataStoreSpace, principal: String, provider: Option[AuthenticationProviderIdentity]): ExecutionContext = {
        val base = _execution_context(data, space, principal,
          principalattributes = if (provider.nonEmpty) Map("authenticated" -> "true") else Map("anonymous" -> "true"))
        val security = base.security.copy(subjectKind = if (provider.nonEmpty)
          org.goldenport.cncf.context.SubjectKind.User else org.goldenport.cncf.context.SubjectKind.Anonymous)
        provider.foreach { identity =>
          SecurityAuthenticationProvenance.providerAuthenticated(security)
          SecurityAuthenticationProvenance.withProviderIdentity(security, identity)
        }
        ExecutionContext.withSecurityContext(base, security)
      }
      def _search_(context: ExecutionContext): SearchResult[OwnerRow] =
        new UnitOfWorkInterpreter(new UnitOfWork(context)).execute(
          UnitOfWorkOp.EntityStoreSearchDirect(search, persistent, Some(authorization)))
      val first = SqlDataStore.sqlite(db.toString, config = config)
      try {
        val data = new DataStoreSpace().addDataStore(first)
        given ExecutionContext = _context_(data, "123", Some(binding))
        When("the normal store writes the entity and the SQLite connection is closed")
        store.create(entity)(using create, summon[ExecutionContext]).isSuccess shouldBe true
        val row = first.load(collection, entry).toOption.flatten.get
        row.getAny(EntityOwnerReference.field) shouldBe Some(EntityOwnerReference.V1(id.print, binding, "123"))
        val updated = OwnerRow(entity.record.upsertSingle("title", "visible to its owner after update"))
        val update = UnitOfWorkOp.EntityStoreSaveManaged(updated, persistent,
          Some(authorization.copy(accessKind = "update", targetId = Some(id), collectionName = Some(cid.name))))
        new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext])).interpret(update).isSuccess shouldBe true
        first.load(collection, entry).toOption.flatten.get.getAny(EntityOwnerReference.field) shouldBe
          row.getAny(EntityOwnerReference.field)
        val otherbinding = _context_(data, "123", Some(binding.copy(bindingName = "other")))
        val forbidden = update.copy(entity = OwnerRow(entity.record.upsertSingle("title", "forbidden overwrite")))
        new UnitOfWorkInterpreter(new UnitOfWork(otherbinding)).interpret(forbidden) match {
          case Consequence.Failure(conclusion) => conclusion.status.webCode.code shouldBe 403
          case Consequence.Success(_) => fail("A different provider binding overwrote the mapped row")
        }
        first.update(collection, entry, Record.dataAuto("cncfOwnerReferenceV1" -> "unadmitted")).isSuccess shouldBe false
      } finally first.closeC()
      val reopened = SqlDataStore.sqlite(db.toString, config = config)
      try {
        val data = new DataStoreSpace().addDataStore(reopened)
        val owner = _context_(data, "123", Some(binding))
        Then("only the exact authenticated provider owner can read the mapped data, with no metadata in the entity")
        val visible = _search_(owner)
        visible.totalCount shouldBe Some(1)
        visible.data.map(_.record.getString("title")) shouldBe Vector(Some("visible to its owner after update"))
        visible.data.flatMap(_.record.fields.map(_.key)).exists(EntityOwnerReference.isField) shouldBe false
        OperationAccessPolicy.filterVisibleSearchResult(authorization, visible, persistent)(using owner)
          .toOption.get.data shouldBe empty
        val denied = Vector(
          _context_(data, "other", Some(binding)),
          _context_(data, "id_123", Some(binding)),
          _context_(data, "123", Some(binding.copy(bindingName = "other"))),
          _context_(data, "123", Some(binding.copy(providerName = "other"))),
          _context_(data, "123", Some(binding.copy(componentName = "other"))),
          _context_(data, "123", None))
        denied.foreach(context => _search_(context).data shouldBe empty)
        val load = UnitOfWorkOp.EntityStoreLoad(id, persistent,
          Some(authorization.copy(accessKind = "read", targetId = Some(id), collectionName = Some(cid.name))),
          Some(EntityVisibilityScope.Owner))
        new UnitOfWorkInterpreter(new UnitOfWork(owner)).execute(load).map(persistent.id) shouldBe Some(id)
        denied.foreach { context =>
          new UnitOfWorkInterpreter(new UnitOfWork(context)).interpret(load) match {
            case Consequence.Success(None) => succeed
            case Consequence.Failure(conclusion) =>
              Set(401, 403).contains(conclusion.status.webCode.code) shouldBe true
            case Consequence.Success(Some(_)) => fail("Non-owner load returned the stored entity")
          }
        }
        When("the exact owner is cleared, leaving only the ambiguous historical scalar")
        given ExecutionContext = owner
        reopened.update(collection, entry,
          Record.dataAuto(EntityOwnerReference.field -> org.simplemodeling.model.directive.Update.SetNull)).isSuccess shouldBe true
        Then("the historical scalar establishes no owner authority")
        _search_(owner).data shouldBe empty
      } finally {
        reopened.closeC()
        java.nio.file.Files.deleteIfExists(db)
      }
    }

    "create, update, reopen and filter the exact provider subject" in {
      import org.goldenport.cncf.datastore.sql.SqlDataStore
      import org.goldenport.cncf.entity.{EntityPersistentCreate, EntitySearchScope, EntityVisibilityScope}
      import org.goldenport.cncf.security.AuthenticationProviderIdentity
      val cid = EntityCollectionId("test", "owner", "owner_store_fixture")
      val entityId = org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "owner", cid, entropy = "owner")
      val db = java.nio.file.Files.createTempFile("cncf-owner-store", ".db")
      val config = SqlDataStore.Config(exactOwnerCollections = Set(cid.print))
      val provider = AuthenticationProviderIdentity("binding", "provider", "component")
      val store = EntityStore.standard()
      val space = new EntityStoreSpace().addEntityStore(store)
      val sql = SqlDataStore.sqlite(db.toString, config = config)
      val data = new DataStoreSpace().addDataStore(sql)
      def context(subject: String, binding: AuthenticationProviderIdentity = provider): ExecutionContext = {
        val base = _execution_context(data, space, subject, principalattributes = Map("authenticated" -> "true"))
        val security = base.security.copy(subjectKind = org.goldenport.cncf.context.SubjectKind.User)
        org.goldenport.cncf.security.SecurityAuthenticationProvenance.providerAuthenticated(security)
        org.goldenport.cncf.security.SecurityAuthenticationProvenance.withProviderIdentity(security, binding)
        ExecutionContext.withSecurityContext(base, security)
      }
      val owner = context("123")
      val literal = context("id_123")
      val otherProvider = context("123", provider.copy(bindingName = "other"))
      val persistent = new EntityPersistent[OwnerRow] {
        def id(e: OwnerRow): EntityId = entityId
        def toRecord(e: OwnerRow): Record = e.record
        def fromRecord(record: Record): Consequence[OwnerRow] = Consequence.success(OwnerRow(record))
      }
      val create = new EntityPersistentCreate[OwnerRow] {
        def id(e: OwnerRow): Option[EntityId] = Some(entityId)
        def collection(e: OwnerRow): EntityCollectionId = cid
        def toRecord(e: OwnerRow): Record = e.record
      }
      val query = EntityQuery[OwnerRow](cid, Query.plan(Record.empty, includeTotal = true),
        EntitySearchScope.Store, Some(EntityVisibilityScope.Owner))
      try {
        store.create(OwnerRow(Record.dataAuto("name" -> "first")))(using create, owner).toOption should not be empty
        val loaded = store.load(entityId)(using persistent, owner).toOption.flatten.get
        import org.goldenport.cncf.entity.runtime.*
        val realm = new EntityRealm[OwnerRow]("owner", EntityLoader[OwnerRow](_ => None),
          new _OwnerRef(EntityRealmState[OwnerRow](Map.empty)))(using persistent)
        realm.put(loaded)
        val descriptor = EntityDescriptor(cid, EntityRuntimePlan[OwnerRow]("owner",
          EntityMemoryPolicy.StoreOnly, None, partitionStrategy = PartitionStrategy.byOrganizationMonthUTC,
          maxPartitions = 4, maxEntitiesPerPartition = 16), persistent)
        val entitySpaceCollection = new EntityCollection[OwnerRow](descriptor, EntityStorage(realm))
        entitySpaceCollection.search(query)(using owner).toOption.get.data.size shouldBe 1
        entitySpaceCollection.search(query)(using literal).toOption.get.data shouldBe empty
        entitySpaceCollection.search(query)(using otherProvider).toOption.get.data shouldBe empty
        store.save(OwnerRow(loaded.record.upsertSingle("name", "updated")))(using persistent, owner).toOption should not be empty
        store.search(query)(using persistent, owner).toOption.get.data.size shouldBe 1
        store.search(query)(using persistent, literal).toOption.get.data shouldBe empty
        store.search(query)(using persistent, otherProvider).toOption.get.data shouldBe empty
      } finally sql.closeC()
      val reopened = SqlDataStore.sqlite(db.toString, config = config)
      try {
        val data2 = new DataStoreSpace().addDataStore(reopened)
        val base = _execution_context(data2, space, "123", principalattributes = Map("authenticated" -> "true"))
        val security = base.security.copy(subjectKind = org.goldenport.cncf.context.SubjectKind.User)
        org.goldenport.cncf.security.SecurityAuthenticationProvenance.providerAuthenticated(security)
        org.goldenport.cncf.security.SecurityAuthenticationProvenance.withProviderIdentity(security, provider)
        val reopenedOwner = ExecutionContext.withSecurityContext(base, security)
        val loaded = store.load(entityId)(using persistent, reopenedOwner).toOption.flatten.get
        loaded.record.getString("name") shouldBe Some("updated")
        store.search(query)(using persistent, reopenedOwner).toOption.get.data.size shouldBe 1
        val spoofed = OwnerRow(loaded.record.upsertSingle("cncfOwnerReferenceV1", "forged"))
        store.save(spoofed)(using persistent, reopenedOwner).toOption should not be empty
        val preserved = store.load(entityId)(using persistent, reopenedOwner).toOption.flatten.get
        preserved.record.getAny(org.goldenport.cncf.entity.EntityOwnerReference.field) shouldBe
          loaded.record.getAny(org.goldenport.cncf.entity.EntityOwnerReference.field)
        val reassigned = OwnerRow(preserved.record.upsertSingle("owner_id", "alice"))
        store.save(reassigned)(using persistent, reopenedOwner).toOption should not be empty
        val after = store.load(entityId)(using persistent, reopenedOwner).toOption.flatten.get
        after.record.getAny(org.goldenport.cncf.entity.EntityOwnerReference.field) shouldBe None
        store.search(query)(using persistent, reopenedOwner).toOption.get.data shouldBe empty
      } finally {
        reopened.closeC()
        java.nio.file.Files.deleteIfExists(db)
      }
    }
  }

  "UnitOfWork search authorization" should {
    "filter search results to owner-visible entities for general user" in {
      Given("a general user with two stored entities owned by different principals")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "owner-1"
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "a", _cid, entropy = "a"), "taro", "owner-1")
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "b", _cid, entropy = "b"), "hanako", "owner-2")
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching through UnitOfWorkInterpreter with domain search authorization metadata")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list"
            )
          )
        )
      )

      Then("only owner-visible entity remains")
      result.data.map(_.id) shouldBe Vector(p1.id)
      result.totalCount shouldBe Some(1)
      result.fetchedCount shouldBe 1
    }

    "keep all search results for manager" in {
      Given("a manager principal")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "manager-1",
        capabilities = Vector(Capability("content_manager"))
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "m1", _cid, entropy = "m1"), "taro", "owner-1")
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "m2", _cid, entropy = "m2"), "hanako", "owner-2")
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching through UnitOfWorkInterpreter")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list"
            )
          )
        )
      )

      Then("all entities remain visible")
      result.data.map(_.id).toSet shouldBe Set(p1.id, p2.id)
      result.totalCount shouldBe Some(2)
      result.fetchedCount shouldBe 2
    }

    "allow group-visible entities for matching group principal" in {
      Given("a user whose group matches entity security_attributes.group_id")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "group-user",
        principalattributes = Map("group_id" -> "team-a")
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "g1", _cid, entropy = "g1"), "taro", "owner-x", groupId = Some("team-a"))
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "g2", _cid, entropy = "g2"), "hanako", "owner-y", groupId = Some("team-b"))
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching through UnitOfWorkInterpreter")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list"
            )
          )
        )
      )

      Then("group-visible entity remains visible")
      result.data.map(_.id) shouldBe Vector(p1.id)
      result.totalCount shouldBe Some(1)
    }

    "allow privilege-visible entities for matching privilege principal" in {
      Given("a user whose privilege matches entity security_attributes.privilege_id")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "priv-user",
        principalattributes = Map("privilege" -> "vip-access")
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "p1", _cid, entropy = "p1"), "taro", "owner-x", privilegeId = Some("vip-access"))
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "p2", _cid, entropy = "p2"), "hanako", "owner-y", privilegeId = Some("other-access"))
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching through UnitOfWorkInterpreter")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list"
            )
          )
        )
      )

      Then("privilege-visible entity remains visible")
      result.data.map(_.id) shouldBe Vector(p1.id)
      result.totalCount shouldBe Some(1)
    }

    "resolve search visibility from the stored raw record when projected entity omits security attributes" in {
      Given("an owner and a projected entity whose in-memory shape does not carry security attributes")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "reader-1"
      )
      given EntityPersistent[PublicEntity] = _public_persistent

      val p1 = PublicEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "public1", _cid, entropy = "public1"), "private-post")
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(
              DataStore.CollectionId.EntityStore(_cid),
              Record.dataAuto(
                "id" -> p1.id,
                "name" -> p1.name,
                "security_attributes" -> Record.dataAuto(
                  "owner_id" -> "reader-1",
                  "group_id" -> "reader-1",
                  "privilege_id" -> "reader-1",
                  "rights" -> Record.dataAuto(
                    "owner" -> Record.dataAuto("read" -> true, "write" -> true, "execute" -> true),
                    "group" -> Record.dataAuto("read" -> false, "write" -> false, "execute" -> false),
                    "other" -> Record.dataAuto("read" -> false, "write" -> false, "execute" -> false)
                  )
                )
              )
            )
          )
        )
      )

      When("filtering entity-space search results")
      val result = OperationAccessPolicy.filterVisibleSearchResult(
        UnitOfWorkAuthorization(
          resourceFamily = "domain",
          resourceType = Some("PublicEntity"),
          accessKind = "search/list"
        ),
        SearchResult(
          query = Query.plan(PublicQuery.any, includeTotal = true),
          data = Vector(p1),
          totalCount = Some(1),
          fetchedCount = 1
        ),
        summon[EntityPersistent[PublicEntity]]
      ).toOption.getOrElse(fail("visibility filtering should succeed"))

      Then("the stored security attributes are used for the visibility decision")
      result.data.map(_.id) shouldBe Vector(p1.id)
      result.totalCount shouldBe Some(1)
      result.fetchedCount shouldBe 1
    }

    "resolve search visibility from typed security access when entity record omits security attributes" in {
      Given("an owner and an entity whose record shape intentionally omits security attributes")
      given ExecutionContext = _execution_context(
        DataStoreSpace.default(),
        new EntityStoreSpace().addEntityStore(EntityStore.standard()),
        principalid = "typed-owner"
      )
      given EntityPersistent[TypedSecurityEntity] = _typed_security_persistent

      val p1 = TypedSecurityEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "typed1", _cid, entropy = "typed1"), "typed-visible", "typed-owner")
      val p2 = TypedSecurityEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "typed2", _cid, entropy = "typed2"), "typed-hidden", "other-owner")

      When("filtering search results through OperationAccessPolicy")
      val result = OperationAccessPolicy.filterVisibleSearchResult(
        UnitOfWorkAuthorization(
          resourceFamily = "domain",
          resourceType = Some("TypedSecurityEntity"),
          accessKind = "search/list"
        ),
        SearchResult(
          query = Query.plan(TypedSecurityQuery.any, includeTotal = true),
          data = Vector(p1, p2),
          totalCount = Some(2),
          fetchedCount = 2
        ),
        summon[EntityPersistent[TypedSecurityEntity]]
      ).toOption.getOrElse(fail("visibility filtering should succeed"))

      Then("typed security attributes are used instead of record-path security attributes")
      result.data.map(_.id) shouldBe Vector(p1.id)
      result.totalCount shouldBe Some(1)
      result.fetchedCount shouldBe 1
    }

    "deny audit-derived ownership during search visibility" in {
      Given("a record with owner-only rights and an audit creator but no explicit owner")
      given ExecutionContext = _execution_context(
        DataStoreSpace.default(),
        new EntityStoreSpace().addEntityStore(EntityStore.standard()),
        principalid = "auditowner"
      )
      val entityId = org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "audit1", _cid, entropy = "audit1")
      val record = Record.create(SecurityAttributes.privateOwnedBy("auditowner").toRecord.asMap.toVector.filterNot {
        case (key, _) => Set("ownerId", "owner_id", "groupId", "group_id", "privilegeId", "privilege_id").contains(key)
      } ++ Vector("created_by" -> "auditowner", "group_id" -> "unrelated-group", "privilege_id" -> "unrelated-privilege"))
      val persistent = new EntityPersistent[OwnerRow] {
        def id(e: OwnerRow): EntityId = entityId
        def toRecord(e: OwnerRow): Record = e.record
        def fromRecord(r: Record): Consequence[OwnerRow] = Consequence.success(OwnerRow(r))
      }
      val row = OwnerRow(record)
      persistent.securityAttributes(row).map(_.ownerId.id.value) shouldBe Some("auditowner")

      When("filtering the entity through the internal search visibility route")
      val result = OperationAccessPolicy.filterVisibleSearchResult(
        UnitOfWorkAuthorization(resourceFamily = "domain", resourceType = Some("OwnerRow"), accessKind = "search/list"),
        SearchResult(query = Query.plan(PublicQuery.any, includeTotal = true), data = Vector(row),
          totalCount = Some(1), fetchedCount = 1),
        persistent
      ).toOption.getOrElse(fail("visibility filtering should succeed"))

      Then("the inferred audit creator does not grant owner access")
      result.data shouldBe empty
    }

    "emit diagnostics when natural condition filters search results" in {
      Given("a search/list authorization with a publication window condition")
      val backend = new MemoryBackend
      LogBackendHolder.reset()
      LogBackendHolder.install(backend)
      try {
        val datastorespace = DataStoreSpace.default()
        val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
        given ExecutionContext = _execution_context(
          datastorespace,
          entitystorespace,
          principalid = "reader"
        )
        given EntityPersistent[PersonEntity] = _person_persistent

        val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "n1", _cid, entropy = "n1"), "published", "reader", publishAt = Some("2000-01-01T00:00:00Z"))
        val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "n2", _cid, entropy = "n2"), "future", "reader", publishAt = Some("2999-01-01T00:00:00Z"))
        val _ = datastorespace.inject(
          DataStoreSpace.Seed(
            Vector(
              EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
              EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord())
            )
          )
        )
        val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

        When("searching through UnitOfWorkInterpreter")
        val result = interpreter.execute(
          UnitOfWorkOp.EntityStoreSearch(
            query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
            tc = summon[EntityPersistent[PersonEntity]],
            authorization = Some(
              UnitOfWorkAuthorization(
                resourceFamily = "domain",
                resourceType = Some("Person"),
                accessKind = "search/list",
                naturalConditions = EntityAbacCondition.parseList("publishAt<=now:search/list")
              )
            )
          )
        )

        Then("the future entity is filtered and an ABAC filter event is emitted")
        result.data.map(_.id) shouldBe Vector(p1.id)
        result.totalCount shouldBe Some(1)
        backend.lines.exists(_.contains("authorization.abac.filter")) shouldBe true
      } finally {
        LogBackendHolder.reset()
      }
    }

    "emit audit event when system search bypasses permission filtering" in {
      Given("a system-mode search across entities owned by different principals")
      val backend = new MemoryBackend
      LogBackendHolder.reset()
      LogBackendHolder.install(backend)
      try {
        val datastorespace = DataStoreSpace.default()
        val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
        given ExecutionContext = _execution_context(
          datastorespace,
          entitystorespace,
          principalid = "system-principal"
        )
        given EntityPersistent[PersonEntity] = _person_persistent

        val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "sys_n1", _cid, entropy = "sys_n1"), "visible", "owner-1")
        val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "sys_n2", _cid, entropy = "sys_n2"), "otherwise-hidden", "owner-2")
        val _ = datastorespace.inject(
          DataStoreSpace.Seed(
            Vector(
              EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
              EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord())
            )
          )
        )
        val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

        When("the system principal searches with permission filtering bypassed")
        val result = interpreter.execute(
          UnitOfWorkOp.EntityStoreSearch(
            query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
            tc = summon[EntityPersistent[PersonEntity]],
            authorization = Some(
              UnitOfWorkAuthorization(
                resourceFamily = "domain",
                resourceType = Some("Person"),
                accessKind = "search/list",
                accessMode = EntityAccessMode.System
              )
            )
          )
        )

        Then("all entities are returned and the bypass is audited")
        result.data.map(_.id) shouldBe Vector(p1.id, p2.id)
        backend.lines.exists(_.contains("authorization.permission.bypass")) shouldBe true
      } finally {
        LogBackendHolder.reset()
      }
    }

    "filter search results by relation rule" in {
      Given("a principal whose customer and account relations each match one entity")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "customer-user",
        principalattributes = Map(
          "customer_id" -> "customer-a",
          "account_id" -> "account-a"
        )
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "r1", _cid, entropy = "r1"), "customer-a-record", "owner-x", customerId = Some("customer-a"))
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "r2", _cid, entropy = "r2"), "account-a-record", "owner-y", customerId = Some("customer-b"), accountId = Some("account-a"))
      val p3 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "r3", _cid, entropy = "r3"), "unrelated-record", "owner-z")
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p3.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching with customer and account relation rules")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list",
              relationRules = Vector(
                EntityAccessRelation("customerId", "customerId", Set("search/list")),
                EntityAccessRelation("accountId", "accountId", Set("search/list"))
              )
            )
          )
        )
      )

      Then("customer or account related entities remain visible")
      result.data.map(_.id).toSet shouldBe Set(p1.id, p2.id)
      result.totalCount shouldBe Some(2)
      result.fetchedCount shouldBe 2
    }

    "ignore relation rule whose access kinds do not include search list" in {
      Given("a relation rule that only grants read")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "customer-user",
        principalattributes = Map("customer_id" -> "customer-a")
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "rk1", _cid, entropy = "rk1"), "customer-a-record", "owner-x", customerId = Some("customer-a"))
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching with a read-only relation rule")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list",
              relationRules = Vector(EntityAccessRelation("customerId", "customerId", Set("read")))
            )
          )
        )
      )

      Then("the relation rule does not make the entity visible for search")
      result.data shouldBe Vector.empty
      result.totalCount shouldBe Some(0)
      result.fetchedCount shouldBe 0
    }

    "filter search results by principal id relation rule" in {
      Given("a principal whose id matches an entity owner id relation")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "principal-owner"
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "rp1", _cid, entropy = "rp1"), "principal-record", "principal-owner")
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "rp2", _cid, entropy = "rp2"), "other-record", "other-owner")
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching with a principal id relation rule")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list",
              relationRules = Vector(EntityAccessRelation("ownerId", "subjectId", Set("search/list")))
            )
          )
        )
      )

      Then("only the principal-related entity remains")
      result.data.map(_.id) shouldBe Vector(p1.id)
      result.totalCount shouldBe Some(1)
      result.fetchedCount shouldBe 1
    }

    "filter search results by tenant and organization relation rules" in {
      Given("a principal whose tenant and organization match only one entity")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "tenant-user",
        principalattributes = Map(
          "tenant_id" -> "tenant-a",
          "organization_id" -> "org-a"
        )
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "rt1", _cid, entropy = "rt1"), "tenant-org-record", "owner-x", tenantId = Some("tenant-a"), organizationId = Some("org-a"))
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "rt2", _cid, entropy = "rt2"), "tenant-only-record", "owner-y", tenantId = Some("tenant-a"), organizationId = Some("org-b"))
      val p3 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "rt3", _cid, entropy = "rt3"), "organization-only-record", "owner-z", tenantId = Some("tenant-b"), organizationId = Some("org-a"))
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p3.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching with tenant and organization relation rules")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list",
              relationRules = Vector(
                EntityAccessRelation("tenantId", "tenantId", Set("search/list")),
                EntityAccessRelation("organizationId", "organizationId", Set("search/list"))
              )
            )
          )
        )
      )

      Then("entities matching either relation rule remain visible")
      result.data.map(_.id).toSet shouldBe Set(p1.id, p2.id, p3.id)
      result.totalCount shouldBe Some(3)
      result.fetchedCount shouldBe 3
    }

    "filter search results by assignee and participant relation rules" in {
      Given("a principal assigned to one entity and participating in another")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "work-user"
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "ra1", _cid, entropy = "ra1"), "assigned-record", "owner-x", assigneeId = Some("work-user"))
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "ra2", _cid, entropy = "ra2"), "participant-record", "owner-y", participantId = Some("work-user"))
      val p3 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "ra3", _cid, entropy = "ra3"), "unrelated-record", "owner-z", assigneeId = Some("other-user"), participantId = Some("another-user"))
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p3.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching with assignee and participant relation rules")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list",
              relationRules = Vector(
                EntityAccessRelation("assigneeId", "subjectId", Set("search/list")),
                EntityAccessRelation("participantId", "subjectId", Set("search/list"))
              )
            )
          )
        )
      )

      Then("assigned or participating entities remain visible")
      result.data.map(_.id).toSet shouldBe Set(p1.id, p2.id)
      result.totalCount shouldBe Some(2)
      result.fetchedCount shouldBe 2
    }

    "filter search results by business boundary natural conditions" in {
      Given("a principal whose business boundary attributes match only one entity")
      val datastorespace = DataStoreSpace.default()
      val entitystorespace = new EntityStoreSpace().addEntityStore(EntityStore.standard())
      given ExecutionContext = _execution_context(
        datastorespace,
        entitystorespace,
        principalid = "boundary-user",
        principalattributes = Map(
          "tenant_id" -> "tenant-a",
          "organization_id" -> "org-a",
          "account_id" -> "account-a",
          "customer_id" -> "customer-a"
        )
      )
      given EntityPersistent[PersonEntity] = _person_persistent

      val p1 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "bn1", _cid, entropy = "bn1"), "boundary-record", "boundary-user", customerId = Some("customer-a"), accountId = Some("account-a"), tenantId = Some("tenant-a"), organizationId = Some("org-a"))
      val p2 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "bn2", _cid, entropy = "bn2"), "wrong-customer-record", "boundary-user", customerId = Some("customer-b"), accountId = Some("account-a"), tenantId = Some("tenant-a"), organizationId = Some("org-a"))
      val p3 = PersonEntity(org.goldenport.cncf.EntityIdFixtureBridge.fromParts("test", "bn3", _cid, entropy = "bn3"), "wrong-tenant-record", "boundary-user", customerId = Some("customer-a"), accountId = Some("account-a"), tenantId = Some("tenant-b"), organizationId = Some("org-a"))
      val _ = datastorespace.inject(
        DataStoreSpace.Seed(
          Vector(
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p1.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p2.toRecord()),
            EntityRevisionFixture.entitySeed(DataStore.CollectionId.EntityStore(_cid), p3.toRecord())
          )
        )
      )
      val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(summon[ExecutionContext]))

      When("searching with business boundary natural conditions")
      val result = interpreter.execute(
        UnitOfWorkOp.EntityStoreSearch(
          query = EntityQuery(_cid, Query.plan(PersonQuery.any, includeTotal = true)),
          tc = summon[EntityPersistent[PersonEntity]],
          authorization = Some(
            UnitOfWorkAuthorization(
              resourceFamily = "domain",
              resourceType = Some("Person"),
              accessKind = "search/list",
              naturalConditions = EntityAbacCondition.parseList(
                "tenantId=subject.tenantId:search/list;organizationId=subject.organizationId:search/list;accountId=subject.accountId:search/list;customerId=subject.customerId:search/list"
              )
            )
          )
        )
      )

      Then("only the entity matching every boundary remains visible")
      result.data.map(_.id) shouldBe Vector(p1.id)
      result.totalCount shouldBe Some(1)
      result.fetchedCount shouldBe 1
    }
  }

  private def _execution_context(
    datastorespace: DataStoreSpace,
    entitystorespace: EntityStoreSpace,
    principalid: String,
    capabilities: Vector[Capability] = Vector.empty,
    principalattributes: Map[String, String] = Map.empty
  ): ExecutionContext = {
    val observability = ObservabilityContext(
      traceId = TraceId("test", "runtime"),
      spanId = None,
      correlationId = Some(CorrelationId("test", "runtime"))
    )
    val driver = FakeHttpDriver.okText("nop")
    lazy val context: ExecutionContext = ExecutionContext.create(runtime)
    lazy val runtime: RuntimeContext = new RuntimeContext(
      core = ScopeContext.Core(
        kind = ScopeKind.Runtime,
        name = "uow-search-authorization-spec-runtime",
        parent = None,
        observabilityContext = observability,
        httpDriverOption = Some(driver),
        datastore = Some(DataStoreContext(datastorespace)),
        entitystore = Some(EntityStoreContext(entitystorespace))
      ),
      unitofworksupplier = () => new UnitOfWork(context),
      unitofworkinterpreterfn = new (UnitOfWorkOp ~> Consequence) {
        def apply[A](fa: UnitOfWorkOp[A]): Consequence[A] =
          throw new UnsupportedOperationException("unitOfWorkInterpreter is not used in test context")
      },
      commitaction = uow => {
        val _ = uow.commit()
        ()
      },
      abortaction = uow => {
        val _ = uow.rollback()
        ()
      },
      disposeaction = _ => (),
      token = "uow-search-authorization-spec-runtime"
    )
    context match {
      case i: ExecutionContext.Instance =>
        val principal = new Principal {
          def id: PrincipalId = PrincipalId(principalid)
          def attributes: Map[String, String] = principalattributes
        }
        i.copy(
          cncfCore = i.cncfCore.copy(
            security = SecurityContext(
              principal = principal,
              capabilities = capabilities.toSet,
              level = SecurityLevel("test")
            )
          )
        )
      case _ =>
        context
    }
  }

  private final class _OwnerRef[A](initial: A) extends cats.effect.Ref[cats.Id, A] {
    private var value = initial
    def get: A = synchronized(value)
    def set(a: A): Unit = synchronized { value = a }
    override def getAndSet(a: A): A = synchronized { val old = value; value = a; old }
    def access: (A, A => Boolean) = synchronized {
      val old = value
      (old, (next: A) => synchronized { if (value == old) { value = next; true } else false })
    }
    override def tryUpdate(f: A => A): Boolean = synchronized { value = f(value); true }
    override def tryModify[B](f: A => (A, B)): Option[B] = synchronized {
      val (next, out) = f(value); value = next; Some(out)
    }
    def update(f: A => A): Unit = synchronized { value = f(value) }
    def modify[B](f: A => (A, B)): B = synchronized { val (next, out) = f(value); value = next; out }
    override def modifyState[B](state: cats.data.State[A, B]): B = synchronized {
      val (next, out) = state.run(value).value; value = next; out
    }
    override def tryModifyState[B](state: cats.data.State[A, B]): Option[B] = synchronized {
      val (next, out) = state.run(value).value; value = next; Some(out)
    }
  }

  private final case class OwnerRow(record: Record)

  private final case class PersonEntity(
    id: EntityId,
    name: String,
    ownerId: String,
    groupId: Option[String] = None,
    privilegeId: Option[String] = None,
    publishAt: Option[String] = None,
    customerId: Option[String] = None,
    accountId: Option[String] = None,
    tenantId: Option[String] = None,
    organizationId: Option[String] = None,
    assigneeId: Option[String] = None,
    participantId: Option[String] = None
  ) {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "name" -> name,
        "publishAt" -> publishAt,
        "customerId" -> customerId,
        "accountId" -> accountId,
        "tenantId" -> tenantId,
        "organizationId" -> organizationId,
        "assigneeId" -> assigneeId,
        "participantId" -> participantId,
        "security_attributes" -> Record.dataAuto(
          "owner_id" -> ownerId,
          "group_id" -> groupId,
          "privilege_id" -> privilegeId,
          "rights" -> Record.dataAuto(
            "owner" -> Record.dataAuto("read" -> true, "write" -> true, "execute" -> true),
            "group" -> Record.dataAuto("read" -> true, "write" -> false, "execute" -> false),
            "other" -> Record.dataAuto("read" -> false, "write" -> false, "execute" -> false)
          )
        )
      )
  }

  private object PersonQuery {
    val any = PersonQuery(
      id = Condition.any[EntityId],
      name = Condition.any[String]
    )
  }

  private object PublicQuery {
    val any = PublicQuery(
      id = Condition.any[EntityId],
      name = Condition.any[String]
    )
  }

  private final case class PublicQuery(
    id: Condition[EntityId],
    name: Condition[String]
  ) {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "name" -> name
      )
  }

  private final case class PublicEntity(
    id: EntityId,
    name: String
  ) {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "name" -> name
      )
  }

  private object TypedSecurityQuery {
    val any = TypedSecurityQuery(
      id = Condition.any[EntityId],
      name = Condition.any[String]
    )
  }

  private final case class TypedSecurityQuery(
    id: Condition[EntityId],
    name: Condition[String]
  )

  private final case class TypedSecurityEntity(
    id: EntityId,
    name: String,
    ownerId: String
  ) {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "name" -> name,
        "security_attributes" -> _security_record("stale-owner")
      )
  }

  private final case class PersonQuery(
    id: Condition[EntityId],
    name: Condition[String]
  ) {
    def toRecord(): Record =
      Record.dataAuto(
        "id" -> id,
        "name" -> name
      )
  }

  private val _person_persistent: EntityPersistent[PersonEntity] = new EntityPersistent[PersonEntity] {
    def id(e: PersonEntity): EntityId = e.id
    def toRecord(e: PersonEntity): Record = e.toRecord()
    def fromRecord(r: Record): Consequence[PersonEntity] =
      (
        r.getAs[EntityId]("id"),
        r.getString("name"),
        r.getString(PathName(Vector("security_attributes", "owner_id"))),
        r.getString(PathName(Vector("security_attributes", "group_id"))),
        r.getString(PathName(Vector("security_attributes", "privilege_id"))),
        r.getString("publishAt").orElse(r.getString("publish_at")),
        r.getString("customerId").orElse(r.getString("customer_id")),
        r.getString("accountId").orElse(r.getString("account_id")),
        r.getString("tenantId").orElse(r.getString("tenant_id")),
        r.getString("organizationId").orElse(r.getString("organization_id")),
        r.getString("assigneeId").orElse(r.getString("assignee_id")),
        r.getString("participantId").orElse(r.getString("participant_id"))
      ) match
        case (Some(entityId), Some(entityName), Some(entityOwnerId), entityGroupId, entityPrivilegeId, publishAt, customerId, accountId, tenantId, organizationId, assigneeId, participantId) =>
          Consequence.success(PersonEntity(entityId, entityName, entityOwnerId, entityGroupId, entityPrivilegeId, publishAt, customerId, accountId, tenantId, organizationId, assigneeId, participantId))
        case _ =>
          Consequence.argumentInvalid("invalid person record")
  }

  private val _public_persistent: EntityPersistent[PublicEntity] = new EntityPersistent[PublicEntity] {
    def id(e: PublicEntity): EntityId = e.id
    def toRecord(e: PublicEntity): Record = e.toRecord()
    def fromRecord(r: Record): Consequence[PublicEntity] =
      (
        r.getAs[EntityId]("id"),
        r.getString("name")
      ) match
        case (Some(entityId), Some(entityName)) =>
          Consequence.success(PublicEntity(entityId, entityName))
        case _ =>
          Consequence.argumentInvalid("invalid public entity record")
  }

  private val _typed_security_persistent: EntityPersistent[TypedSecurityEntity] = new EntityPersistent[TypedSecurityEntity] {
    def id(e: TypedSecurityEntity): EntityId = e.id
    def toRecord(e: TypedSecurityEntity): Record = e.toRecord()
    def fromRecord(r: Record): Consequence[TypedSecurityEntity] =
      Consequence.notImplemented("not used in this spec")
    override def securityAttributes(e: TypedSecurityEntity): Option[SecurityAttributes] =
      Some(SecurityAttributes.ownedBy(e.ownerId))
  }

  private def _security_record(ownerid: String): Record =
    SecurityAttributes.ownedBy(ownerid).toRecord

  private final class MemoryBackend extends LogBackend {
    private val _lines = ListBuffer.empty[String]

    def lines: Vector[String] = _lines.synchronized {
      _lines.toVector
    }

    override def writeLine(line: String): Unit = _lines.synchronized {
      _lines += line
    }
  }
}
