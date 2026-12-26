package org.goldenport.cncf.dataintegration

import io.circe.Json
import java.nio.charset.StandardCharsets.UTF_8
import java.io.PrintWriter
import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.{Connection, SQLException}
import java.util.logging.Logger
import javax.sql.DataSource
import java.nio.file.{Files, Path, Paths}
import java.sql.DriverManager
import java.time.Instant
import java.util.concurrent.{Callable, Executors}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.jar.JarFile
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.Consequence
import org.goldenport.cncf.EntityIdFixtureBridge
import org.goldenport.cncf.component.{Component, ComponentEventDomain, ComponentId, ComponentInstanceId}
import org.goldenport.cncf.component.testutil.CarArchiveFixture
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.context.{Capability, ExecutionContext, Principal, PrincipalId, SecurityContext}
import org.goldenport.cncf.datastore.{ComponentDataStore, DataStore, ManagedComponentDataStore}
import org.goldenport.cncf.datastore.sql.{ManagedSqlDataStoreResource, SqlDataStore, SqlDataStoreIdentity}
import org.goldenport.cncf.subsystem.{SystemNode, SystemNodeConstruction}
import org.goldenport.observation.{Descriptor as ObservationDescriptor}
import org.goldenport.cncf.entity.{EntityRevisionBinding, EntityRevisionRepresentation}
import org.goldenport.cncf.security.{OperationAuthorization, OperationAuthorizationProvider, SecuritySubject}
import org.goldenport.cncf.importer.ExchangeRecordMapping
import org.goldenport.cncf.subsystem.{GenericSubsystemComponentBinding, GenericSubsystemDescriptor, GenericSubsystemFactory, Subsystem, SubsystemStoragePlan}
import org.goldenport.cncf.testutil.RuntimeBindingAdmissionFixture
import org.goldenport.cncf.validation.annotation.ValidationSpecification
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.protocol.{Property, Request}
import org.goldenport.record.Record
import org.goldenport.schema.{Column, DataType, Multiplicity, Schema, ValueDomain, XString}
import org.goldenport.value.BaseContent
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId}

object DocumentFixtureDescriptor {
  import ExchangeDescriptor.*
  private def _column(name: String, datatype: DataType, multiplicity: Multiplicity = Multiplicity.One): Column =
    Column(BaseContent.simple(name), ValueDomain(datatype, multiplicity))
  def descriptor(component: Component): Descriptor = {
    val order = ShapeDeclaration("Order", Schema(Vector(_column("id", XString), _column("number", XString),
      _column("revision", DataType.Named("Integer")), _column("total", DataType.Named("Money")),
      _column("lineCount", DataType.Named("Integer")), _column("lines", DataType.Named("OrderLine"), Multiplicity.Range(1, 5)))),
      Vector("id", "number", "revision", "total", "lineCount", "lines").map(x => FieldSelection(x, x)), key = Vector("id"))
    val line = ShapeDeclaration("OrderLine", Schema(Vector(_column("number", DataType.Named("Integer")),
      _column("quantity", DataType.Named("Quantity")))), Vector("number", "quantity").map(x => FieldSelection(x, x)), key = Vector("number"))
    val declaration = Declaration(component.componentId, "sales-document", 1, "Order", "tenant",
      SourceSchema("Order", "managed-sqlite-fixture", Vector(order, line)),
      Vector(OperationBinding("invoice", Role.Document, Direction.Output, "sales", "preview", "Order")))
    ExchangeDescriptorResolver.resolve(component, Vector(declaration)).TAKE.head
  }
}

@ValidationSpecification(declaration = classOf[SalesOrderExchangeAdmission])
final class DocumentProviderSqliteSpec extends AnyWordSpec with Matchers {
  import DocumentProvider.*
  import ExchangeDescriptor.*
  private val _component = ComponentId("org.example.DisplayQueryFixture")
  private val _root = DataStore.CollectionId.EntityStore(fixture.documentquery.QueryFixtureEntity.collection)
  private def _collection(name: String) = DataStore.CollectionId.EntityStore(EntityCollectionId("demo", "sales", name))
  private val _domain = ComponentEventDomain.createC(ComponentInstanceId.default(_component), "application", "document-fixture",
    Vector(ComponentEventDomain.Root(_root, EntityRevisionBinding(EntityRevisionRepresentation.Embedded))),
    _collection("document_cursor"), _collection("document_events"), _collection("document_index"), _collection("document_receipts")).TAKE
  private val _storage = ImmutableDocument.Storage(_collection("document_data"), _collection("document_lineage"), _collection("document_lifecycle"))
  private val _plan = SubsystemStoragePlan.forComponentDomainsC(Vector(_domain)).TAKE

  private def _context(component: Component, name: String = "alice", role: String = "reader writer", grant: Boolean = true): ExecutionContext = {
    val base = component.logic.executionContext()
    val security = ExecutionContext.create(SecurityContext.Privilege.User).security.copy(
      principal = new Principal { val id = PrincipalId(name); val attributes = Map("authenticated" -> "true", "roles" -> role) },
      capabilities = Option.when(grant)(Capability(s"service-grant:consumer:${_component.name}")).toSet + Capability("route-read"))
    ExecutionContext.withSecurityContext(base, security)
  }
  private def _provider(component: Component, referenceAvailable: AtomicBoolean, allowField: AtomicBoolean,
      retention: AtomicReference[Option[Instant]], counter: AtomicInteger): Provider = {
    val descriptor = DocumentFixtureDescriptor.descriptor(component)
    val operations = Vector("preview", "issue", "reissue", "reprint", "hold", "release", "dispose")
      .map(action => action -> Operation("sales", component.operationDefinitions.find(_.name == s"sales.$action").get)).toMap
    val policy = Policy(s => Some(if (s.subjectId == "bob") "tenant-b" else "tenant-a"), () => "policy-1",
      (_, _, _) => true, (_, _, _, _) => allowField.get(),
      (s, _, _, _) => s.subjectId == "alice", (s, _, _, _) => s.subjectId == "alice",
      (_, _, _) => true, (_, _, _) => true,
      (_, _, _) => retention.get(), (_, _, _, _) => true)
    Provider(component, descriptor, "consumer", operations, _storage, Set("customer"), policy,
      (record, revision, _) => {
        val first = record.getAny("first_qty").get.toString.toLong
        val second = record.getAny("second_qty").get.toString.toLong
        val json = Json.obj("id" -> Json.fromString("SO-001"), "number" -> Json.fromString("SO-001"),
          "revision" -> Json.fromLong(revision.value), "lineCount" -> Json.fromInt(2),
          "total" -> Json.obj("amount" -> Json.fromLong(first * 1200 + second * 500), "currency" -> Json.fromString("JPY")),
          "lines" -> Json.arr(Json.obj("number" -> Json.fromInt(1), "quantity" -> Json.obj("amount" -> Json.fromLong(first), "unit" -> Json.fromString("EA"))),
            Json.obj("number" -> Json.fromInt(2), "quantity" -> Json.obj("amount" -> Json.fromLong(second), "unit" -> Json.fromString("EA")))))
        val refs = if (referenceAvailable.get()) Vector(Reference("customer", Json.fromString("customer-1"), Instant.EPOCH, "fixture", Some("1"))) else Vector.empty
        Consequence.success(Frozen(json, refs, if (referenceAvailable.get()) Vector.empty else Vector("customer"), Json.obj("source" -> Json.fromString("sqlite"))))
      }, (frozen, _) => Consequence.success(frozen.values.noSpaces.getBytes(UTF_8).toVector),
      () => s"D-${counter.incrementAndGet()}")
  }
  private def _input(provider: Provider): Input = Input("invoice", 1, defaultFields(provider.descriptor, "invoice").TAKE,
    "template-1", "renderer-1", "application/json", Json.obj())
  private def _issue(in: Input, key: String, revision: Long, lineage: ImmutableDocument.Lineage): IssueInput =
    IssueInput(in, key, revision, lineage)

  // Each call borrows on its executing thread, as a component action does.
  private def _managed[A](p: Provider, ctx: ExecutionContext)(f: ExecutionContext => Consequence[A]): Consequence[A] = {
    val subsystem = p.component.subsystem.get
    val environment = ComponentDataStore.componentEnvironment(Some(p.component), ctx.runtime.resolvedParameters)
    val request = ComponentDataStore.Request.forComponent(p.component.core.instanceId.componentId, "application")
    subsystem._with_managed_datastore_lease_c { _ =>
      subsystem.resolveManagedComponentDataStoreC(environment, request).flatMap(store =>
        ExecutionContext.withManagedDataStoreC(ctx, store)(f))
    }
  }
  private def preview(p: Provider, id: EntityId, in: Input)(using ctx: ExecutionContext) =
    _managed(p, ctx)(c => DocumentProvider.preview(p, id, in)(using c))
  private def issue(p: Provider, id: EntityId, in: IssueInput)(using ctx: ExecutionContext) =
    _managed(p, ctx)(c => DocumentProvider.issue(p, id, in)(using c))
  private def reissue(p: Provider, id: EntityId, in: IssueInput)(using ctx: ExecutionContext) =
    _managed(p, ctx)(c => DocumentProvider.reissue(p, id, in)(using c))
  private def reprint(p: Provider, id: EntityId, in: Input, document: String)(using ctx: ExecutionContext) =
    _managed(p, ctx)(c => DocumentProvider.reprint(p, id, in, document)(using c))
  private def hold(p: Provider, id: EntityId, in: Input, document: String, holdId: String, reason: String)(using ctx: ExecutionContext) =
    _managed(p, ctx)(c => DocumentProvider.hold(p, id, in, document, holdId, reason)(using c))
  private def releaseHold(p: Provider, id: EntityId, in: Input, document: String, holdId: String, reason: String)(using ctx: ExecutionContext) =
    _managed(p, ctx)(c => DocumentProvider.releaseHold(p, id, in, document, holdId, reason)(using c))
  private def dispose(p: Provider, id: EntityId, in: Input, document: String, reason: String)(using ctx: ExecutionContext) =
    _managed(p, ctx)(c => DocumentProvider.dispose(p, id, in, document, reason)(using c))

  // Trusted fixture diagnostics: locate a failed prerequisite without changing
  // the provider's deliberately opaque public error or bypassing its checks.
  private def _assertPrerequisites(p: Provider, id: EntityId, in: Input, action: String)
      (using ctx: ExecutionContext): Unit = {
    val subject = SecuritySubject.current
    withClue("authenticated fixture subject: ") { subject.isAuthenticated shouldBe true }
    withClue("fixture service grant: ") {
      subject.hasServiceGrant(Some(p.source), Some(p.descriptor.provider.name)) shouldBe true
    }
    val op = p.operations(action)
    withClue("declared operation authorization: ") {
      OperationAuthorization.authorize("fixture", op.definition.operationAuthorization.get).TAKE
    }
    val routes = p.component.protocol.services.services.filter(_.name == op.service)
      .flatMap(_.operations.operations.toVector).filter(_.name == action)
    withClue("fixture route: ") { routes.size shouldBe 1 }
    val route = routes.head.asInstanceOf[OperationAuthorizationProvider]
    val runtimePolicy = p.component.subsystem.get.runtimeOperationSecurityPolicyC.TAKE
    withClue("route authorization: ") {
      OperationAuthorization.authorizeInMode("fixture", route.operationAuthorization(runtimePolicy), runtimePolicy.operationMode).TAKE
    }
    withClue("managed source admission and projection: ") {
      _managed(p, ctx) { scoped =>
        p.component.subsystem.get.withComponentDocumentWriterC(p.component, id) { (admission, domain, store, root, entry) =>
        store.previewComponentDocumentSourceC(admission, domain, root, entry) { (row, revision) =>
          withClue("physical source fields: ") {
            row.getAny("first_qty").isDefined shouldBe true
            row.getAny("second_qty").isDefined shouldBe true
          }
          p.freeze(row, revision, in.fields).flatMap { frozen =>
            ExchangeRecordMapping.importRecord(p.descriptor, in.kind, frozen.values).map(_ => ())
          }
        }
        }(using scoped)
      }.TAKE
    }
  }

  "The document provider on managed SQLite" should {
    "preview without allocation, issue and replay immutable content, then reissue after a real aggregate change" in _fixture { (car, db, id, settings) =>
      val available = new AtomicBoolean(false); val field = new AtomicBoolean(true)
      val retention = new AtomicReference[Option[Instant]](None); val counter = new AtomicInteger()
      var system = _start(car, settings)
      try {
        def component = system.components.find(_.componentId == _component).get
        def provider = _provider(component, available, field, retention, counter)
        val first = provider; val in = _input(first)
        given ExecutionContext = _context(component)
        val before = _snapshot(db)
        val routedPreview = Request.of(component = _component.name, service = "sales", operation = "preview",
          properties = List(Property("id", id.value, None)))
        val routed = system.executeOperationResponseInContext(routedPreview, _context(component)).TAKE
        routed.toString should include ("2900")
        system.executeOperationResponseInContext(routedPreview, _context(component, grant = false)).isSuccess shouldBe false
        _snapshot(db) shouldBe before
        _assertPrerequisites(first, id, in, "preview")
        val previewed = preview(first, id, in).TAKE
        previewed.values.hcursor.downField("total").get[Long]("amount").toOption shouldBe Some(2900L)
        previewed.unavailable shouldBe Vector("customer")
        _snapshot(db) shouldBe before
        val d1Request = _issue(in, "request-1", 7, ImmutableDocument.Lineage("invoice-1", None, 0, None, None))
        issue(first, id, d1Request).isSuccess shouldBe false
        _snapshot(db) shouldBe before
        available.set(true)
        val actionDenied = first.copy(policy = first.policy.copy(operation = (_, action, _) => action != "issue"))
        issue(actionDenied, id, d1Request).isSuccess shouldBe false
        val borrowedRule = first.copy(operations = first.operations.updated("issue", first.operations("preview")))
        issue(borrowedRule, id, d1Request).isSuccess shouldBe false
        _snapshot(db) shouldBe before
        val duplicateWorkers = Executors.newFixedThreadPool(2)
        val duplicateStart = new java.util.concurrent.CountDownLatch(1)
        val duplicates = try {
          val tasks = Vector.fill(2)(duplicateWorkers.submit(new Callable[Consequence[ImmutableDocument.Result]] {
            def call() = { duplicateStart.await(); issue(first, id, d1Request)(using _context(component)) }
          }))
          duplicateStart.countDown()
          tasks.map(_.get(15, java.util.concurrent.TimeUnit.SECONDS).TAKE)
        } finally duplicateWorkers.shutdownNow()
        duplicates.count(_.replayed) shouldBe 1
        duplicates.map(_.document.issue.id).distinct.size shouldBe 1
        val d1 = duplicates.find(!_.replayed).get
        val afterIssue = _snapshot(db)
        _count(db, _domain.eventCollection) shouldBe 1L
        _count(db, _domain.deliveryIndexCollection) shouldBe 1L
        _count(db, _domain.receiptCollection) shouldBe 2L // domain metadata plus issuance receipt
        _count(db, _storage.documents) shouldBe 2L // storage metadata plus D1
        _count(db, _storage.lineages) shouldBe 2L
        _count(db, _storage.lifecycle) shouldBe 2L
        val retry = issue(first, id, d1Request).TAKE
        retry.replayed shouldBe true
        retry.document.issue.id shouldBe d1.document.issue.id
        _snapshot(db) shouldBe afterIssue
        val change = Request.of(component = _component.name, service = "sales", operation = "changeQuantityWithEvent",
          properties = List(Property("orderId", id.value, None), Property("quantity", 3, None),
            Property("observedRevision", "7", None), Property("requestKey", "change-1", None)))
        system.executeOperationResponseInContext(change, _context(component, role = "writer")).TAKE
        val changedDependencies = first.copy(
          freeze = (row, rev, fields) => first.freeze(row, rev, fields).map(f =>
            f.copy(references = f.references.map(_.copy(value = Json.fromString("customer-2"), version = Some("2"))))),
          render = (_, _) => Consequence.success("new renderer".getBytes(UTF_8).toVector))
        val preserved = reprint(changedDependencies, id, in, d1.document.issue.id).TAKE
        preserved shouldBe d1.document
        val next = _issue(in, "request-2", 8, ImmutableDocument.Lineage("invoice-1", Some(d1.document.issue.id), 1,
          Some(d1.document.issue.id), Some("quantity changed")))
        val d2 = reissue(first, id, next).TAKE
        new String(d2.document.issue.content.toArray, UTF_8) should include("4100")
        d2.document.issue.sourceRevision shouldBe 8L
        d2.document.issue.lineage.predecessor shouldBe Some(d1.document.issue.id)
        val nextChange = Request.of(component = _component.name, service = "sales", operation = "changeQuantityWithEvent",
          properties = List(Property("orderId", id.value, None), Property("quantity", 4, None),
            Property("observedRevision", "8", None), Property("requestKey", "change-2", None)))
        system.executeOperationResponseInContext(nextChange, _context(component, role = "writer")).TAKE
        val d3 = reissue(first, id, _issue(in, "request-3", 9, ImmutableDocument.Lineage("invoice-1",
          Some(d2.document.issue.id), 2, Some(d2.document.issue.id), Some("later correction")))).TAKE
        val stable = _snapshot(db)
        val confirmed = reissue(first, id, next).TAKE
        confirmed.replayed shouldBe true
        confirmed.document shouldBe d2.document
        val changes = Vector(
          next.copy(expectedRevision = 9),
          next.copy(lineage = next.lineage.copy(reason = Some("different reason"))),
          next.copy(lineage = next.lineage.copy(predecessor = Some(d2.document.issue.id))),
          next.copy(lineage = next.lineage.copy(expectedHead = Some(d2.document.issue.id))),
          next.copy(lineage = next.lineage.copy(expectedVersion = 2)),
          next.copy(lineage = next.lineage.copy(id = "other-lineage")),
          next.copy(input = in.copy(templateVersion = "template-2")),
          next.copy(input = in.copy(rendererVersion = "renderer-2")),
          next.copy(input = in.copy(format = "text/plain")),
          next.copy(input = in.copy(parameters = Json.obj("changed" -> Json.True))))
        changes.foreach(x => reissue(first, id, x).isSuccess shouldBe false)
        _snapshot(db) shouldBe stable
        val staleSource = _issue(in, "stale-source", 7, ImmutableDocument.Lineage("invoice-1", Some(d3.document.issue.id),
          3, Some(d3.document.issue.id), Some("stale revision")))
        reissue(first, id, staleSource).isSuccess shouldBe false
        issue(first, id, d1Request.copy(expectedRevision = 8)).isSuccess shouldBe false
        reissue(first, id, next.copy(requestKey = "stale-head")).isSuccess shouldBe false
        field.set(false); reprint(first, id, in, d1.document.issue.id).isSuccess shouldBe false; field.set(true)
        _snapshot(db) shouldBe stable
        system.shutdown()
        system = _start(car, settings)
        val reopened = provider
        val caller = _context(component)
        reprint(reopened, id, in, d1.document.issue.id)(using caller).TAKE.issue.content shouldBe d1.document.issue.content
        issue(reopened, id, d1Request)(using caller).TAKE.document.issue.id shouldBe d1.document.issue.id
      } finally system.shutdown()
    }
  }

  "Document concurrency, rollback and retention" should {
    "serialize competing successors, roll back a failed event and enforce holds across restart" in _fixture { (car, db, id, settings) =>
      val available = new AtomicBoolean(true); val field = new AtomicBoolean(true)
      val retention = new AtomicReference[Option[Instant]](None); val counter = new AtomicInteger()
      var system = _start(car, settings)
      val workers = Executors.newFixedThreadPool(2)
      try {
        def component = system.components.find(_.componentId == _component).get
        def provider = _provider(component, available, field, retention, counter)
        val p = provider; val in = _input(p); val caller = _context(component)
        val initial = _issue(in, "first", 7, ImmutableDocument.Lineage("chain", None, 0, None, None))
        _assertPrerequisites(p, id, in, "issue")(using caller)
        // Admission binds the actual Component, writer, domain, root and entry,
        // and expires as soon as the callback leaves its borrowed lease.
        var expiredCheck: () => Boolean = () => true
        val otherDb = db.resolveSibling("other-writer.db")
        Files.copy(db, otherDb)
        val otherSystem = _start(car, settings.updated("textus.datastore.sqlite.path", otherDb.toString))
        try {
          val otherComponent = otherSystem.components.find(_.componentId == _component).get
          val otherProvider = _provider(otherComponent, available, field, retention, counter)
          _managed(p, caller) { scoped =>
            component.subsystem.get.withComponentDocumentWriterC(otherComponent, id) {
              (_, _, _, _, _) => Consequence.unit
            }(using scoped)
          }.isSuccess shouldBe false
          _managed(p, caller) { scoped =>
            component.subsystem.get.withComponentDocumentWriterC(component, id) { (admission, domain, store, root, entry) =>
              _managed(otherProvider, _context(otherComponent)) { otherScoped =>
                otherSystem.withComponentDocumentWriterC(otherComponent, id) { (_, _, otherStore, _, _) =>
                  (otherStore eq store) shouldBe false
                  admission.verifyC(otherStore, domain, root, entry).isSuccess shouldBe false
                  Consequence.unit
                }(using otherScoped)
              }
            }(using scoped)
          }.TAKE
        } finally otherSystem.shutdown()
        _managed(p, caller) { scoped =>
          component.subsystem.get.withComponentDocumentWriterC(component, id) { (admission, domain, store, root, entry) =>
            val otherDomain = ComponentEventDomain.createC(ComponentInstanceId.default(_component), "application", "other-domain",
              Vector(ComponentEventDomain.Root(_root, EntityRevisionBinding(EntityRevisionRepresentation.Embedded))),
              _collection("other_cursor"), _collection("other_events"), _collection("other_index"), _collection("other_receipts")).TAKE
            admission.verifyC(store, domain, root, entry).isSuccess shouldBe true
            admission.verifyC(null, domain, root, entry).isSuccess shouldBe false
            admission.verifyC(store, otherDomain, root, entry).isSuccess shouldBe false
            admission.verifyC(store, domain, _collection("other_root"), entry).isSuccess shouldBe false
            admission.verifyC(store, domain, root, DataStore.StringEntryId("other-entry")).isSuccess shouldBe false
            expiredCheck = () => admission.verifyC(store, domain, root, entry).isSuccess
            Consequence.unit
          }(using scoped)
        }.TAKE
        expiredCheck() shouldBe false
        val d1 = issue(p, id, initial)(using caller).TAKE
        val initialRows = _snapshot(db)
        dispose(p, id, in, d1.document.issue.id, "no retention policy")(using caller).isSuccess shouldBe false
        _snapshot(db) shouldBe initialRows
        val wrong = _context(component, name = "bob")
        reprint(p, id, in, d1.document.issue.id)(using wrong).isSuccess shouldBe false
        preview(p, id, in)(using _context(component, grant = false)).isSuccess shouldBe false
        preview(p, id, in.copy(schemaVersion = 999))(using caller).isSuccess shouldBe false
        _snapshot(db) shouldBe initialRows

        retention.set(Some(Instant.EPOCH))
        dispose(p, id, in, d1.document.issue.id, "default remains retain")(using caller).isSuccess shouldBe false
        _snapshot(db) shouldBe initialRows
        val lineage = ImmutableDocument.Lineage("chain", Some(d1.document.issue.id), 1, Some(d1.document.issue.id), Some("correction"))
        val latch = new java.util.concurrent.CountDownLatch(1)
        val keys = Vector("race-a", "race-b")
        val futures = keys.map { key => workers.submit(new Callable[Consequence[ImmutableDocument.Result]] {
          def call(): Consequence[ImmutableDocument.Result] = {
            latch.await()
            reissue(p, id, _issue(in, key, 7, lineage))(using _context(component))
          }
        }) }
        latch.countDown()
        val outcomes = futures.map(_.get(15, java.util.concurrent.TimeUnit.SECONDS))
        outcomes.count(_.isSuccess) shouldBe 1
        val winner = outcomes.indexWhere(_.isSuccess)
        val successor = outcomes(winner).toOption.get.document.issue.id
        val afterRace = _snapshot(db)
        _count(db, _storage.documents) shouldBe 3L
        _count(db, _domain.eventCollection) shouldBe 2L
        _count(db, _domain.deliveryIndexCollection) shouldBe 2L
        _count(db, _domain.receiptCollection) shouldBe 3L
        // A fresh request with the lost head must leave every table unchanged.
        reissue(p, id, _issue(in, "race-late", 7, lineage))(using caller).isSuccess shouldBe false
        _snapshot(db) shouldBe afterRace

        Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$db")) { c =>
          Using.resource(c.createStatement())(_.execute(s"""CREATE TRIGGER document_test_failure BEFORE INSERT ON "${_domain.eventCollection.collectionName}" BEGIN SELECT RAISE(ABORT, 'fixture failure'); END"""))
        }
        val doomed = _issue(in, "fault", 7, ImmutableDocument.Lineage("separate", None, 0, None, None))
        issue(p, id, doomed)(using caller).isSuccess shouldBe false
        _snapshot(db) shouldBe afterRace
        Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$db")) { c =>
          Using.resource(c.createStatement())(_.execute("DROP TRIGGER document_test_failure"))
        }
        hold(p, id, in, successor, "legal-1", "case one")(using caller).TAKE
        hold(p, id, in, successor, "legal-2", "case two")(using caller).TAKE
        dispose(p, id, in, successor, "expired")(using caller).isSuccess shouldBe false
        releaseHold(p, id, in, successor, "legal-1", "released")(using wrong).isSuccess shouldBe false
        releaseHold(p, id, in, successor, "legal-1", "released")(using caller).TAKE
        dispose(p, id, in, successor, "expired")(using caller).isSuccess shouldBe false
        releaseHold(p, id, in, successor, "legal-2", "released")(using caller).TAKE
        val disposalRace = new java.util.concurrent.CountDownLatch(1)
        val holdRace = workers.submit(new Callable[Consequence[Unit]] { def call() = {
          disposalRace.await(); hold(p, id, in, successor, "race-hold", "concurrent hold")(using _context(component))
        } })
        val disposeRace = workers.submit(new Callable[Consequence[Unit]] { def call() = {
          disposalRace.await(); dispose(p, id, in, successor, "concurrent disposal")(using _context(component))
        } })
        disposalRace.countDown()
        val holdResult = holdRace.get(15, java.util.concurrent.TimeUnit.SECONDS)
        val disposeResult = disposeRace.get(15, java.util.concurrent.TimeUnit.SECONDS)
        if (holdResult.isSuccess) {
          disposeResult.isSuccess shouldBe false
          releaseHold(p, id, in, successor, "race-hold", "race completed")(using caller).TAKE
        }
        if (!disposeResult.isSuccess) dispose(p, id, in, successor, "expired")(using caller).TAKE
        reprint(p, id, in, successor)(using caller).isSuccess shouldBe false
        reissue(p, id, _issue(in, keys(winner), 7, lineage))(using caller).isSuccess shouldBe false
        system.shutdown(); system = _start(car, settings)
        val reopened = provider; val newCaller = _context(component)
        reprint(reopened, id, in, successor)(using newCaller).isSuccess shouldBe false
        reprint(reopened, id, in, d1.document.issue.id)(using newCaller).isSuccess shouldBe true
      } finally { workers.shutdownNow(); system.shutdown() }
    }
  }


  "Document issuance with a lost commit acknowledgement" should {
    "recover only from complete committed evidence without issuing again" in {
      Vector(false, true).foreach { corrupt =>
        withClue(s"corrupt index=$corrupt: ") {
          _fixture { (car, db, id, settings) =>
            val fault = new LostCommitAck
            _withFaultSubsystem(car, db, settings, fault) { system =>
              val component = system.components.find(_.componentId == _component).get
              val renders = new AtomicInteger()
              val base = _provider(component, new AtomicBoolean(true), new AtomicBoolean(true),
                new AtomicReference[Option[Instant]](None), new AtomicInteger())
              val p = base.copy(render = (frozen, input) => {
                renders.incrementAndGet()
                base.render(frozen, input)
              })
              val request = _issue(_input(p), "lost-ack", 7,
                ImmutableDocument.Lineage("lost-ack-chain", None, 0, None, None))
              val caller = _context(component)
              val before = _snapshot(db)
              val deleteIndex = s"DELETE FROM \"${_domain.deliveryIndexCollection.collectionName}\""
              fault.arm(Option.when(corrupt)(deleteIndex))
              val result = issue(p, id, request)(using caller)
              fault.fired.get() shouldBe true
              renders.get() shouldBe 1
              val committed = _snapshot(db)
              committed should not be before
              _count(db, _storage.documents) shouldBe 2L
              _count(db, _domain.eventCollection) shouldBe 1L
              _count(db, _domain.deliveryIndexCollection) shouldBe (if (corrupt) 0L else 1L)
              _count(db, _domain.receiptCollection) shouldBe 2L
              if (corrupt) {
                result match {
                  case Consequence.Failure(conclusion) =>
                    conclusion.observation.cause.descriptor.facets should contain(
                      ObservationDescriptor.Facet.Reason("transaction-indeterminate"))
                  case _ => fail("incomplete committed evidence was accepted")
                }
                issue(p, id, request)(using caller).isSuccess shouldBe false
              } else {
                val original = result.TAKE
                original.replayed shouldBe false
                val retry = issue(p, id, request)(using caller).TAKE
                retry.replayed shouldBe true
                retry.document shouldBe original.document
              }
              renders.get() shouldBe 1
              _snapshot(db) shouldBe committed // includes cursor, receipt, lineage, document and event
            }
          }
        }
      }
    }
  }

  private final class LostCommitAck {
    private val armed = new AtomicBoolean(false)
    val fired = new AtomicBoolean(false)
    @volatile private var corruption: Option[String] = None
    def arm(sql: Option[String]): Unit = { corruption = sql; armed.set(true) }
    def connection(underlying: Connection): Connection =
      Proxy.newProxyInstance(classOf[Connection].getClassLoader, Array(classOf[Connection]), new InvocationHandler {
        def invoke(proxy: Any, method: Method, args: Array[AnyRef]): AnyRef = {
          val result = try method.invoke(underlying, Option(args).getOrElse(Array.empty[AnyRef])*) catch {
            case error: InvocationTargetException => throw error.getCause
          }
          if (method.getName == "commit" && armed.compareAndSet(true, false)) {
            fired.set(true)
            corruption.foreach { sql =>
              Using.resource(underlying.createStatement())(_.executeUpdate(sql))
              underlying.commit()
            }
            throw new SQLException("fixture: acknowledgement lost after actual commit")
          }
          result
        }
      }).asInstanceOf[Connection]
  }
  private final class FaultSource(source: DataSource, fault: LostCommitAck) extends DataSource {
    def getConnection(): Connection = fault.connection(source.getConnection())
    def getConnection(user: String, password: String): Connection = fault.connection(source.getConnection(user, password))
    def getLogWriter(): PrintWriter = source.getLogWriter()
    def setLogWriter(writer: PrintWriter): Unit = source.setLogWriter(writer)
    def getLoginTimeout(): Int = source.getLoginTimeout()
    def setLoginTimeout(seconds: Int): Unit = source.setLoginTimeout(seconds)
    def getParentLogger(): Logger = source.getParentLogger()
    def unwrap[T](iface: Class[T]): T = source.unwrap(iface)
    def isWrapperFor(iface: Class[?]): Boolean = source.isWrapperFor(iface)
  }
  private def _withFaultSubsystem[A](car: Path, database: Path, settings: Map[String, String], fault: LostCommitAck)
      (run: Subsystem => A): A = {
    val node = SystemNode.create()
    val binding = node.bind()
    val lease = binding.acquireLeaseC().TAKE
    val identity = SqlDataStoreIdentity.sqliteC(database.toString,
      SqlDataStoreIdentity.Credential.reference("sqlite", "no-credential"), node.hmacKey,
      properties = Map("normalize-column-names" -> "false")).TAKE
    val original = SqlDataStore.managedSqliteResourceC(database.toString).TAKE
    val decorated = ManagedSqlDataStoreResource.hikari(new FaultSource(original.datasource, fault),
      () => original.closeC().TAKE)
    try {
      node.resolveC(lease, identity)(Consequence.success(decorated)).TAKE
      val system = SystemNodeConstruction.withNode(node) { _start(car, settings) }
      try run(system) finally system.shutdown()
    } finally {
      binding.release()
      node.shutdownC().TAKE
    }
  }

  private def _fixture(run: (Path, Path, EntityId, Map[String, String]) => Unit): Unit = {
    val root = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "document-provider")), "fixture-")
    try {
      val classes = Paths.get(classOf[fixture.documentquery.QueryFixtureFactory].getProtectionDomain.getCodeSource.getLocation.toURI)
      val jar = root.resolve("main.jar")
      Using.resource(new ZipOutputStream(Files.newOutputStream(jar))) { out =>
        if (Files.isDirectory(classes)) Using.resource(Files.walk(classes.resolve("fixture/documentquery"))) { paths =>
          paths.iterator.asScala.filter(Files.isRegularFile(_)).foreach { file =>
            out.putNextEntry(new ZipEntry(classes.relativize(file).toString.replace('\\', '/')))
            Files.copy(file, out); out.closeEntry()
          }
        } else Using.resource(new JarFile(classes.toFile)) { archive =>
          archive.entries().asScala.filter(x => !x.isDirectory && x.getName.startsWith("fixture/documentquery/")).foreach { entry =>
            out.putNextEntry(new ZipEntry(entry.getName))
            Using.resource(archive.getInputStream(entry))(_.transferTo(out)); out.closeEntry()
          }
        }
        out.putNextEntry(new ZipEntry("META-INF/services/org.goldenport.cncf.display.DisplayV2Provider"))
        out.write("fixture.documentquery.QueryFixtureProvider\n".getBytes(UTF_8)); out.closeEntry()
      }
      val descriptor = root.resolve("component-descriptor.json")
      Files.writeString(descriptor, Json.obj("schemaVersion" -> Json.fromInt(3),
        "extensions" -> Json.obj("displayV2Abi" -> Json.fromString("2")), "component" -> Json.obj(
          "namespace" -> Json.fromString("org.example"), "id" -> Json.fromString(_component.localId.value()),
          "version" -> Json.fromString("0.1.0"))).noSpaces)
      val car = root.resolve("fixture.car")
      CarArchiveFixture.write(car, Seq("component/main.jar" -> jar, "component-descriptor.json" -> descriptor))
      val database = root.resolve("application.db")
      val id = EntityIdFixtureBridge.fromParts("single", "global", fixture.documentquery.QueryFixtureEntity.collection, entropy = "so001")
      val permission = """{"owner":{"read":true,"write":true,"execute":false},"group":{"read":false,"write":false,"execute":false},"other":{"read":false,"write":false,"execute":false}}"""
      Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { c =>
        Using.resource(c.createStatement()) { s => s.execute(s"""CREATE TABLE "${_root.collectionName}" (
          id TEXT PRIMARY KEY, number TEXT NOT NULL, first_qty INTEGER NOT NULL, second_qty INTEGER NOT NULL,
          revision INTEGER NOT NULL, deletedAt TEXT, deleted_at TEXT, deleted_by TEXT, aliveness TEXT,
          owner_id TEXT, group_id TEXT, privilege_id TEXT, permission TEXT, created_at TEXT, created_by TEXT,
          updated_at TEXT, updated_by TEXT, short_id TEXT, name TEXT, stage TEXT, post_status TEXT,
          trace_id TEXT, correlation_id TEXT)""") }
        Using.resource(c.prepareStatement(s"""INSERT INTO "${_root.collectionName}"
          (id, number, first_qty, second_qty, revision, aliveness, owner_id, permission, created_by, post_status)
          VALUES (?, 'SO-001', 2, 1, 7, 'alive', 'alice', ?, 'alice', 'published')""")) { q =>
          q.setString(1, id.value); q.setString(2, permission); q.executeUpdate() shouldBe 1
        }
      }
      run(car, database, id, Map("textus.component.datastores.application.policy" -> "external-required",
        "textus.datastore.kind" -> "sqlite", "textus.datastore.sqlite.path" -> database.toString))
    } finally Using.resource(Files.walk(root)) { paths =>
      paths.sorted(java.util.Comparator.reverseOrder[Path]()).iterator.asScala.foreach(Files.deleteIfExists(_))
    }
  }
  private def _start(car: Path, settings: Map[String, String]): Subsystem = {
    val descriptor = GenericSubsystemDescriptor(path = car, subsystemName = "document-fixture",
      componentBindings = Vector(GenericSubsystemComponentBinding(_component.name, version = Some("0.1.0"), componentId = Some(_component))))
    val properties = settings + (RuntimeConfig.componentFileKey -> car.toString)
    val configuration = ResolvedConfiguration(Configuration(properties.view.mapValues(ConfigurationValue.StringValue(_)).toMap), ConfigurationTrace.empty)
    val created = _plan.withConstruction(GenericSubsystemFactory.default(descriptor, configuration = configuration))
    Subsystem.withStartupCleanup(created) {
      val admitted = RuntimeBindingAdmissionFixture.admit(created)
      admitted.prepareConfiguredComponentEventDomainsC().TAKE
      admitted
    }
  }
  private def _count(database: Path, collection: DataStore.CollectionId): Long =
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
      Using.resource(connection.createStatement()) { statement =>
        Using.resource(statement.executeQuery(s"""SELECT COUNT(*) FROM "${collection.collectionName}"""")) { rows =>
          rows.next() shouldBe true
          rows.getLong(1)
        }
      }
    }
  private def _snapshot(database: Path): Vector[String] = Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$database")) { connection =>
    val tables = Vector(_root, _domain.cursorCollection, _domain.eventCollection, _domain.deliveryIndexCollection,
      _domain.receiptCollection, _storage.documents, _storage.lineages, _storage.lifecycle)
    tables.map { collection =>
      val name = collection.collectionName
      val exists = Using.resource(connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) { q =>
        q.setString(1, name); Using.resource(q.executeQuery())(_.next())
      }
      if (!exists) s"$name:missing"
      else Using.resource(connection.createStatement()) { statement =>
        Using.resource(statement.executeQuery(s"""SELECT * FROM "$name" ORDER BY id""")) { rows =>
          val metadata = rows.getMetaData
          val result = Vector.newBuilder[String]
          while (rows.next()) result += (1 to metadata.getColumnCount).map(i => Option(rows.getObject(i)).fold("<null>")(_.toString)).mkString("|")
          s"$name:" + result.result().mkString(";")
        }
      }
    }
  }
}
