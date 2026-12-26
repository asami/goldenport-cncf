package fixture.documentquery

import io.circe.Json
import cats.~>
import cats.syntax.all.*
import cats.data.NonEmptyVector
import cats.effect.{Ref, SyncIO}
import java.util.Currency
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicInteger
import org.goldenport.Consequence
import org.goldenport.cncf.action.{ActionCall, CommandAction, FunctionalActionCall, QueryAction}
import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentDescriptor, ComponentId, ComponentInstanceId}
import org.goldenport.cncf.config.RuntimeOperationSecurityPolicy
import org.goldenport.cncf.dataintegration.ExchangeDescriptor.*
import org.goldenport.cncf.dataintegration.{DocumentProvider, ImmutableDocument}
import org.goldenport.cncf.directive.Query
import org.goldenport.cncf.datastore.ComponentMutationArguments
import org.goldenport.cncf.entity.aggregate.{AggregateCommandDefinition, AggregateDefinition}
import org.goldenport.cncf.event.{CmlEventCategory, CmlEventDefinition}
import org.goldenport.cncf.display.{DisplayModel, DisplayProjectionV2, DisplayV2Provider}
import org.goldenport.cncf.entity.{EntityConcurrencyPolicy, EntityPersistent, EntityPersistentUpdate, EntityQuery,
  EntityQuerySnapshots, EntityRevisionBinding, EntityRevisionModelKind, EntityRevisionRepresentation, EntitySearchScope, EntitySnapshot,
  EntityVisibilityScope}
import org.goldenport.cncf.entity.runtime.{EntityCollection, EntityDescriptor, EntityLoader, EntityMemoryPolicy,
  EntityRealm, EntityRealmState, EntityRuntimeDescriptor, EntityRuntimePlan, EntityStorage, PartitionStrategy}
import org.goldenport.cncf.operation.{CmlOperationDefinition, CmlOperationField}
import org.goldenport.cncf.security.{OperationAuthorizationProvider, OperationAuthorizationRule, SecuritySubject}
import org.goldenport.cncf.unitofwork.ExecUowM
import org.goldenport.protocol.Request
import org.goldenport.protocol.operation.{OperationRequest, OperationResponse}
import org.goldenport.protocol.spec.OperationDefinition
import org.goldenport.protocol.Protocol
import org.goldenport.protocol.spec.{OperationDefinitionGroup, ParameterDefinition, ServiceDefinition,
  ServiceDefinitionGroup, RequestDefinition, ResponseDefinition}
import org.goldenport.record.Record
import org.goldenport.schema.{DataType, Schema, Column, ValueDomain, Multiplicity, XString}
import org.goldenport.value.BaseContent
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId, EntityRevision}

final class QueryFixtureComponent(runtimeDisplayAbi: Option[String]) extends Component with DocumentProvider.Owner
    with org.goldenport.cncf.dataintegration.DataProductSnapshot.Owner {
  import QueryFixtureEntity.{collection, Order}
  import QueryFixtureEntity.given
  private val _snapshotKeyMode = new java.util.concurrent.atomic.AtomicReference[String]("valid")
  def snapshotKeyMode(mode: String): Unit = _snapshotKeyMode.set(mode)
  def snapshotHandle(executor: java.util.concurrent.ExecutorService,
      allow: java.util.concurrent.atomic.AtomicBoolean, rowAllowed: java.util.concurrent.atomic.AtomicBoolean,
      slow: Boolean = false, short: Boolean = false): org.goldenport.cncf.dataintegration.DataProductSnapshot.Handle = {
    import org.goldenport.cncf.dataintegration.DataProductSnapshot.*
    val descriptor = org.goldenport.cncf.dataintegration.SnapshotFixtureDescriptor.descriptor(this)
    val policy = Policy(_ => Some("tenant-a"), () => "policy-1", (_, _) => true,
      (_, _, _) => allow.get(), row => Consequence.success(Json.fromString(row.getString("owner_id").getOrElse(""))),
      (subject, _, evidence) => rowAllowed.get() && subject.subjectId == "alice" && evidence.asString.contains("alice"))
    data_product_snapshot_provider(descriptor, "consumer", org.goldenport.cncf.datastore.DataStore.CollectionId.EntityStore(collection),
      Operation("sales", operationDefinitions.find(_.name == "sales.snapshot").get), policy,
      Budget(100, 200, 1048576, if (slow) java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200) else java.util.concurrent.TimeUnit.SECONDS.toNanos(5), 8,
        if (short) java.util.concurrent.TimeUnit.SECONDS.toNanos(2) else java.util.concurrent.TimeUnit.MINUTES.toNanos(1)), executor,
      (row, _, fields) => Consequence {
        if (slow) Thread.sleep(10000)
        val root = row.getString("id").get
        Vector((row.getString("first_line_id").get, row.getAny("first_qty").get.toString.toLong, row.getAny("first_price").get.toString.toLong),
          (row.getString("second_line_id").get, row.getAny("second_qty").get.toString.toLong, row.getAny("second_price").get.toString.toLong)).map {
          case (line, quantity, price) =>
            val publicRoot = if (_snapshotKeyMode.get() == "root") "wrong-root" else root
            val publicLine = if (_snapshotKeyMode.get() == "duplicate") "same-line" else line
            val values = Vector("orderId" -> Json.fromString(publicRoot), "lineId" -> Json.fromString(publicLine),
              "quantity" -> Json.obj("amount" -> Json.fromLong(quantity), "unit" -> Json.fromString("EA")), "subtotal" -> Json.obj("amount" -> Json.fromLong(Math.multiplyExact(quantity, price)),
                "currency" -> Json.fromString("JPY"))).filter((name, _) => fields(("SalesFact", name)))
            Fact(Vector(root, line), Json.obj(values*))
        }
      })
  }
  private lazy val _snapshotExecutor = java.util.concurrent.Executors.newSingleThreadExecutor((r: Runnable) => {
    val thread = new Thread(r); thread.setDaemon(true); thread
  })
  private val _snapshotFieldsAllowed = new java.util.concurrent.atomic.AtomicBoolean(true)
  private val _snapshotRowsAllowed = new java.util.concurrent.atomic.AtomicBoolean(true)
  private lazy val _snapshotHandle = snapshotHandle(_snapshotExecutor, _snapshotFieldsAllowed, _snapshotRowsAllowed)
  private lazy val _slowSnapshotHandle = snapshotHandle(_snapshotExecutor, _snapshotFieldsAllowed, _snapshotRowsAllowed, slow = true)
  private lazy val _shortSnapshotHandle = snapshotHandle(_snapshotExecutor, _snapshotFieldsAllowed, _snapshotRowsAllowed, short = true)
  def revokeSnapshotRows(): Unit = _snapshotRowsAllowed.set(false)
  def restoreSnapshotRows(): Unit = _snapshotRowsAllowed.set(true)
  def shortSnapshotBoundary(token: String, context: org.goldenport.cncf.context.ExecutionContext): Boolean =
    org.goldenport.cncf.dataintegration.SnapshotFixtureBoundary.valid(_shortSnapshotHandle, token, context)
  def snapshotPage(token: Option[String], context: org.goldenport.cncf.context.ExecutionContext): Consequence[org.goldenport.cncf.dataintegration.DataProductSnapshot.Page] = {
    import org.goldenport.cncf.dataintegration.DataProductSnapshot
    val fields = Set("orderId", "lineId", "quantity", "subtotal").map(x => ("SalesFact", x))
    token match {
      case Some("slow") => DataProductSnapshot.open(_slowSnapshotHandle, DataProductSnapshot.Request("lines", 1, fields, Map.empty, 1))(using context)
      case Some("short") => DataProductSnapshot.open(_shortSnapshotHandle, DataProductSnapshot.Request("lines", 1, fields, Map.empty, 1))(using context)
      case Some(value) if value.startsWith("short:") => DataProductSnapshot.continue(_shortSnapshotHandle, value.stripPrefix("short:"))(using context)
      case Some(value) if value != "open" => DataProductSnapshot.continue(_snapshotHandle, value)(using context)
      case Some(_) => DataProductSnapshot.open(_snapshotHandle, DataProductSnapshot.Request("lines", 1, fields, Map.empty, 1))(using context)
      case None => DataProductSnapshot.open(_snapshotHandle, DataProductSnapshot.Request("lines", 1, fields, Map.empty, 1))(using context)
    }
  }
  private lazy val _document: (DocumentProvider.Handle, DocumentProvider.Input) = {
    val descriptor = org.goldenport.cncf.dataintegration.DocumentFixtureDescriptor.descriptor(this)
    val operations = Vector("preview", "issue", "reissue", "reprint", "hold", "release", "dispose")
      .map(action => action -> DocumentProvider.Operation("sales", operationDefinitions.find(_.name == s"sales.$action").get)).toMap
    def collection(name: String) = org.goldenport.cncf.datastore.DataStore.CollectionId.EntityStore(
      EntityCollectionId("demo", "sales", name))
    val storage = ImmutableDocument.Storage(collection("document_data"), collection("document_lineage"), collection("document_lifecycle"))
    val policy = DocumentProvider.Policy(s => Some(if (s.subjectId == "bob") "tenant-b" else "tenant-a"), () => "policy-1",
      (_, _, _) => true, (_, _, _, _) => true,
      (s, _, _, _) => s.subjectId == "alice", (s, _, _, _) => s.subjectId == "alice",
      (_, _, _) => true, (_, _, _) => true, (_, _, _) => None, (_, _, _, _) => true)
    val handle = document_provider(descriptor, "consumer", operations, storage, Set("customer"), policy,
      (record, revision, _) => {
        val first = record.getAny("first_qty").get.toString.toLong
        val second = record.getAny("second_qty").get.toString.toLong
        val values = Json.obj("id" -> Json.fromString("SO-001"), "number" -> Json.fromString("SO-001"),
          "revision" -> Json.fromLong(revision.value), "lineCount" -> Json.fromInt(2),
          "total" -> Json.obj("amount" -> Json.fromLong(first * 1200 + second * 500), "currency" -> Json.fromString("JPY")),
          "lines" -> Json.arr(Json.obj("number" -> Json.fromInt(1), "quantity" -> Json.obj("amount" -> Json.fromLong(first), "unit" -> Json.fromString("EA"))),
            Json.obj("number" -> Json.fromInt(2), "quantity" -> Json.obj("amount" -> Json.fromLong(second), "unit" -> Json.fromString("EA")))))
        Consequence.success(DocumentProvider.Frozen(values, Vector.empty, Vector("customer"), Json.obj("source" -> Json.fromString("sqlite"))))
      }, (frozen, _) => Consequence.success(frozen.values.noSpaces.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector),
      () => "fixture-document")
    val input = DocumentProvider.Input("invoice", 1, DocumentProvider.defaultFields(descriptor, "invoice").TAKE,
      "template-1", "renderer-1", "application/json", Json.obj())
    (handle, input)
  }
  def previewDocument(id: EntityId, context: org.goldenport.cncf.context.ExecutionContext): Consequence[DocumentProvider.Preview] = {
    val (handle, input) = _document
    DocumentProvider.preview(handle, id, input)(using context)
  }

  private val _readers = new java.util.concurrent.ConcurrentLinkedQueue[String]()
  private val _mutations = new AtomicInteger()
  def querySubjects: String = _readers.toArray().mkString(",")
  def mutationCount: Int = _mutations.get()
  def observeQuery(subject: String): Unit = { _readers.add(subject); () }
  def observeMutation(): Unit = { _mutations.incrementAndGet(); () }

  private val _synchronous = new (SyncIO ~> cats.Id) {
    def apply[A](io: SyncIO[A]): A = io.unsafeRunSync()
  }
  private val _state = Ref.of[SyncIO, EntityRealmState[Order]](EntityRealmState[Order](Map.empty))
    .unsafeRunSync().mapK(_synchronous)
  private val _realm = new EntityRealm[Order](collection.name, EntityLoader[Order](_ => None), _state)
  private val _plan = EntityRuntimePlan[Order](collection.name, EntityMemoryPolicy.StoreOnly, None,
    partitionStrategy = PartitionStrategy.byOrganizationMonthUTC, maxPartitions = 1, maxEntitiesPerPartition = 1,
    concurrencyPolicy = EntityConcurrencyPolicy.Optimistic)
  entitySpace.registerEntity(collection.name, new EntityCollection(
    EntityDescriptor(collection, _plan, summon[EntityPersistent[Order]],
      Some(EntityRevisionBinding(EntityRevisionRepresentation.Embedded))), EntityStorage(_realm)))

  override def componentDescriptors: Vector[ComponentDescriptor] =
    Vector(ComponentDescriptor(
      entityRuntimeDescriptors = Vector(EntityRuntimeDescriptor(
        entityName = _plan.entityName,
        collectionId = collection,
        memoryPolicy = _plan.memoryPolicy,
        partitionStrategy = _plan.partitionStrategy,
        maxPartitions = _plan.maxPartitions,
        maxEntitiesPerPartition = _plan.maxEntitiesPerPartition,
        revisionModelKind = Some(EntityRevisionModelKind.SimpleEntity),
        revisionRepresentation = Some(EntityRevisionRepresentation.Embedded),
        concurrencyPolicy = Some(_plan.concurrencyPolicy)
      )),
      extensions = runtimeDisplayAbi.map("displayV2Abi" -> _).toMap
    ))

  override def relationshipDefinitions: Vector[org.goldenport.cncf.operation.CmlEntityRelationshipDefinition] = {
    import org.goldenport.cncf.operation.CmlEntityRelationshipDefinition as R
    Vector(R("sales-lines", R.KindComposition, "SalesOrder", "SalesOrderItem",
      targetModelKind = R.TargetModelKindValue, multiplicity = Some("*"),
      storageMode = R.StorageEmbeddedValueObject, valueField = Some("lines")))
  }

  override def aggregateDefinitions: Vector[AggregateDefinition] =
    Vector(AggregateDefinition(name = "sales_order", entityName = "order",
      commands = Vector(AggregateCommandDefinition(name = "changeQuantityWithEvent",
        events = Vector("salesOrderLineQuantityChanged")))))

  override def eventReceptionDefinitions: Vector[CmlEventDefinition] =
    Vector(CmlEventDefinition("salesOrderLineQuantityChanged", CmlEventCategory.ActionEvent, Some("updated")))

  override def operationDefinitions: Vector[CmlOperationDefinition] = Vector("summary", "detail", "preview", "reprint", "issue", "reissue", "hold", "release", "dispose").map { op =>
    CmlOperationDefinition("sales." + op, if (Set("summary", "detail", "preview", "reprint")(op)) "QUERY" else "COMMAND", inputType = "Unit", outputType = "Order",
      inputValueKind = "QUERY_VALUE", resultFields = Vector(CmlOperationField("id", "String"),
        CmlOperationField("number", "String"), CmlOperationField("revision", "Integer"),
        CmlOperationField("total", "Money"), CmlOperationField("lineCount", "Integer"), CmlOperationField("lines", "OrderLine", "1..5")),
      operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true, roles = Vector("reader"))))
  } :+ CmlOperationDefinition("sales.snapshot", "QUERY", inputType = "Unit", outputType = "SalesFact",
    inputValueKind = "QUERY_VALUE", resultFields = Vector(CmlOperationField("orderId", "String"),
      CmlOperationField("lineId", "String"), CmlOperationField("id", "String"), CmlOperationField("lineNo", "Integer"), CmlOperationField("quantity", "Quantity"), CmlOperationField("subtotal", "Money")),
    operationAuthorization = Some(OperationAuthorizationRule(requireAuthenticated = true, roles = Vector("reader"))))
}

final class QueryFixtureFactory extends Component.PrimaryComponentFactory {
  protected def create_Component(params: ComponentCreate): Component = {
    val runtimeAbi = params.componentDescriptors.iterator.flatMap { descriptor =>
      if (descriptor.isCanonicalIdentity) descriptor.extensions.get("fixtureRuntimeDisplayAbi")
      else descriptor.extensions.get("displayV2Abi")
    }.nextOption()
    new QueryFixtureComponent(runtimeAbi)
  }
  protected def create_Core(params: ComponentCreate, comp: Component): Component.Core = {
    val id = ComponentId("org.example.DisplayQueryFixture")
    val response = ResponseDefinition(result = List(DataType.Named("OperationResponse")))
    def parameter(name: String): ParameterDefinition = {
      val datatype = if (name == "limit" || name == "quantity") DataType.Named("Integer") else XString
      ParameterDefinition(content = BaseContent.simple(name), kind = ParameterDefinition.Kind.Property,
        domain = ValueDomain(datatype, Multiplicity.One))
    }
    def operation(name: String, properties: String*): OperationDefinition = {
      val route = ServiceDefinition("sales", name, RequestDefinition(properties.map(parameter).toList), response)
      new QueryFixtureOperation(route.operations.operations.head)
    }
    val combined = ServiceDefinition(name = "sales", operations = OperationDefinitionGroup(NonEmptyVector.of(
      operation("summary", "limit"), operation("detail", "id"), operation("changeQuantity", "orderId", "quantity"),
      operation("changeQuantityWithEvent", "orderId", "quantity", "observedRevision", "requestKey"),
      operation("quantityHistory", "orderId"), operation("preview", "id"), operation("snapshot", "token"), operation("reprint"),
      operation("issue"), operation("reissue"), operation("hold"), operation("release"), operation("dispose"))))
    Component.Core.create(id.name, id, ComponentInstanceId.default(id),
      Protocol(services = ServiceDefinitionGroup(Vector(combined))), this)
  }
}

private final class QueryFixtureOperation(delegate: OperationDefinition)
    extends OperationDefinition with OperationAuthorizationProvider {
  val specification = delegate.specification
  private def _command: Boolean = Set("changeQuantity", "changeQuantityWithEvent", "quantityHistory", "issue", "reissue", "hold", "release", "dispose").contains(specification.name)
  def createOperationRequest(input: Request): Consequence[OperationRequest] =
    if (_command) Consequence.success(new CommandAction {
      val request: Request = input
      def createCall(core: ActionCall.Core): ActionCall = new QueryFixtureCall(core)
    })
    else Consequence.success(new QueryAction {
      val request: Request = input
      def createCall(core: ActionCall.Core): ActionCall = new QueryFixtureCall(core)
    })

  def operationAuthorization(policy: RuntimeOperationSecurityPolicy): OperationAuthorizationRule =
    OperationAuthorizationRule(requireAuthenticated = true, roles = Vector(if (_command) "writer" else "reader"),
      capabilities = Vector("route-read"))
}

private final class QueryFixtureCall(val core: ActionCall.Core) extends FunctionalActionCall {
  import QueryFixtureEntity.*
  import QueryFixtureEntity.given

  private def _fixture = component.get.asInstanceOf[QueryFixtureComponent]
  private def _integer(name: String): Consequence[Int] =
    action_required_property_string(name).flatMap(text =>
      Consequence.fromOption(text.toIntOption, s"Expected integer $name"))

  protected def build_Program: ExecUowM[OperationResponse] = request.operation match {
    case "summary" =>
      for {
        limit <- exec_from(_integer("limit"))
        _ = _fixture.observeQuery(SecuritySubject.current(using executionContext).subjectId)
        query = Query.withControls(Query.fromRecord(Record.empty), Record.dataAuto("limit" -> limit))
        found <- entity_search(EntityQuery[Order](collection, query, EntitySearchScope.Store, Some(EntityVisibilityScope.Owner)))
        snapshots <- exec_from(EntityQuerySnapshots.embeddedC(found))
      } yield OperationResponse.Json(Json.fromValues(snapshots.map(row(_, includeLines = false))))
    case "detail" =>
      for {
        entityId <- exec_from(action_required_property_string("id").flatMap(EntityId.parse))
        _ = _fixture.observeQuery(SecuritySubject.current(using executionContext).subjectId)
        snapshot <- entity_load_snapshot[Order](entityId)
      } yield OperationResponse.Json(row(snapshot, includeLines = true))
    case "preview" =>
      for {
        id <- exec_from(action_required_property_string("id").flatMap(EntityId.parse))
        _ <- exec_from(bind_component_application_datastore_c())
        preview <- exec_from(_fixture.previewDocument(id, executionContext))
      } yield OperationResponse.Json(preview.values)
    case "snapshot" =>
      action_property_string("token") match {
        case Some("revoke") => _fixture.revokeSnapshotRows(); exec_from(Consequence.success[OperationResponse](OperationResponse.Json(Json.True)))
        case Some("restore") => _fixture.restoreSnapshotRows(); exec_from(Consequence.success[OperationResponse](OperationResponse.Json(Json.True)))
        case Some("key-root") => _fixture.snapshotKeyMode("root"); exec_from(Consequence.success[OperationResponse](OperationResponse.Json(Json.True)))
        case Some("key-duplicate") => _fixture.snapshotKeyMode("duplicate"); exec_from(Consequence.success[OperationResponse](OperationResponse.Json(Json.True)))
        case Some("key-valid") => _fixture.snapshotKeyMode("valid"); exec_from(Consequence.success[OperationResponse](OperationResponse.Json(Json.True)))
        case Some(value) if value.startsWith("boundary:") =>
          exec_from(Consequence.success[OperationResponse](OperationResponse.Json(Json.fromBoolean(
            _fixture.shortSnapshotBoundary(value.stripPrefix("boundary:"), executionContext)))))
        case token => for {
          page <- exec_from(_fixture.snapshotPage(token, executionContext))
        } yield OperationResponse.Json(Json.obj(
          "facts" -> Json.fromValues(page.facts.map(f => Json.obj("value" -> f.value, "revision" -> Json.fromLong(f.sourceRevision)))),
          "next" -> page.next.fold(Json.Null)(Json.fromString), "boundary" -> Json.fromString(page.boundary),
          "complete" -> Json.fromBoolean(page.complete)))
      }
    case "quantityHistory" =>
      for {
        id <- exec_from(action_required_property_string("orderId").flatMap(EntityId.parse))
        history <- exec_from(aggregate_committed_event_history_c(id, Vector("salesOrderLineQuantityChanged")))
      } yield OperationResponse.Json(Json.fromValues(history.events.map { event =>
        Json.arr(Json.fromLong(event.sequence), Json.fromString(event.attributes("component.root.id")),
          Json.fromString(event.attributes("component.root.revision")))
      }))
    case "changeQuantityWithEvent" =>
      for {
        id <- exec_from(action_required_property_string("orderId").flatMap(EntityId.parse))
        quantity <- exec_from(_integer("quantity"))
        revision <- exec_from(action_required_property_string("observedRevision").flatMap(EntityRevision.createC))
        key <- exec_from(action_required_property_string("requestKey"))
        snapshot <- exec_from(aggregate_update_observed_with_events_c[Order](
          "sales_order", id, "changeQuantityWithEvent", revision, key,
          ComponentMutationArguments.Integer(quantity.toLong))(Order.createC) { (current, arguments) =>
          arguments match {
            case ComponentMutationArguments.Integer(value) if value > 0 && value <= 99 =>
              Consequence.success(current.copy(first = value.toInt))
            case _ => Consequence.argumentInvalid("Invalid order quantity")
          }
        })
      } yield {
        _fixture.observeMutation()
        OperationResponse.Json(Json.fromLong(snapshot.revision.value))
      }
    case "changeQuantity" =>
      for {
        entityId <- exec_from(action_required_property_string("orderId").flatMap(EntityId.parse))
        quantity <- exec_from(_integer("quantity"))
        current <- entity_load_snapshot[Order](entityId)
        _ <- entity_update(entityId, QuantityChange(quantity), current.revision)
      } yield {
        _fixture.observeMutation()
        OperationResponse.void
      }
    case _ => exec_from(Consequence.operationInvalid("Sales order operation"))
  }
}

object QueryFixtureEntity {
  val collection: EntityCollectionId = EntityCollectionId("demo", "sales", "order")
  final case class Order(id: EntityId, number: String, first: Int, second: Int, revision: EntityRevision, ownerId: String, permission: String)
      extends org.goldenport.record.RecordPresentable {
    def toRecord(): Record = summon[EntityPersistent[Order]].toRecord(this)
  }
  object Order {
    def createC(record: Record): Consequence[Order] = summon[EntityPersistent[Order]].fromRecord(record)
  }
  final case class QuantityChange(value: Int)

  given EntityPersistent[Order] with {
    def id(value: Order): EntityId = value.id
    def toRecord(value: Order): Record = Record.dataAuto("id" -> value.id.value, "number" -> value.number,
      "first_qty" -> value.first, "second_qty" -> value.second, "revision" -> value.revision.value,
      "owner_id" -> value.ownerId, "permission" -> value.permission)
    def fromRecord(record: Record): Consequence[Order] = for {
      identity <- _value(record, "id").flatMap {
        case value: EntityId => Consequence.success(value)
        case value: String => EntityId.parse(value)
        case _ => Consequence.argumentInvalid("Order ID must be an EntityId or canonical String")
      }
      number <- _value(record, "number")
      first <- _value(record, "first_qty")
      second <- _value(record, "second_qty")
      revision <- _value(record, "revision").flatMap(EntityRevision.createC)
      ownerId <- _value(record, "owner_id")
      permission <- _value(record, "permission")
    } yield Order(identity, number.toString, first.toString.toInt, second.toString.toInt, revision,
      ownerId.toString, permission.toString)
  }

  given EntityPersistentUpdate[QuantityChange] with {
    def collection(value: QuantityChange): EntityCollectionId = QueryFixtureEntity.collection
    def toRecord(value: QuantityChange): Record = Record.dataAuto("first_qty" -> value.value)
    def fromRecord(record: Record): Consequence[QuantityChange] =
      _value(record, "first_qty").map(value => QuantityChange(value.toString.toInt))
  }

  private def _value(record: Record, name: String): Consequence[Any] =
    Consequence.fromOption(record.getAny(name), s"Missing order field $name")

  def row(snapshot: EntitySnapshot[Order], includeLines: Boolean): Json = {
    val order = snapshot.entity
    val money = Json.obj("amount" -> Json.fromInt(order.first * 1200 + order.second * 500),
      "currency" -> Json.fromString("JPY"))
    def line(number: Int, quantity: Int): Json = Json.obj(
      "number" -> Json.fromInt(number),
      "quantity" -> Json.obj("amount" -> Json.fromInt(quantity), "unit" -> Json.fromString("EA")))
    val lines = Vector(line(1, order.first), line(2, order.second))
    val fields = Vector("id" -> Json.fromString(order.id.value), "number" -> Json.fromString(order.number),
      "revision" -> Json.fromLong(snapshot.revision.value), "total" -> money, "lineCount" -> Json.fromInt(lines.size))
    Json.fromFields(fields ++ Option.when(includeLines)("lines" -> Json.fromValues(lines)))
  }
}

class QueryFixtureProvider extends DisplayV2Provider {
  import DisplayProjectionV2.*
  private final case class Summary(resource: DisplayModel.Resource, number: String, amount: BigDecimal, lineCount: Int)
  private final case class Detail(summary: Summary, lines: Vector[Line])
  private final case class Line(number: Int, quantity: BigDecimal)
  private val _jpy = Currency.getInstance("JPY")
  protected final def summary_output_type: String = "Order"

  def bindings(component: Component): Consequence[Vector[DisplayV2Provider.Binding]] = {
    val ordercolumns = Vector(_column("id", XString), _column("number", XString),
      _column("revision", DataType.Named("Integer")), _column("total", DataType.Named("Money")),
      _column("lineCount", DataType.Named("Integer")),
      _column("lines", DataType.Named("OrderLine"), Multiplicity.Range(1, 5)))
    val linecolumns = Vector(_column("number", DataType.Named("Integer")), _column("quantity", DataType.Named("Quantity")))
    val shape = ShapeDeclaration("Order", Schema(ordercolumns),
      Vector("id", "number", "revision", "total", "lineCount", "lines").map(name => FieldSelection(name, name)), key = Vector("id"))
    val lineshape = ShapeDeclaration("OrderLine", Schema(linecolumns),
      Vector("number", "quantity").map(name => FieldSelection(name, name)), key = Vector("number"))
    val operations = Vector(OperationBinding("summary", Role.DataProduct, Direction.Output, "sales", "summary", "Order"),
      OperationBinding("detail", Role.Document, Direction.Output, "sales", "detail", "Order"))
    val declaration = Declaration(component.componentId, "order-view", 2, "Order", "tenant",
      SourceSchema("Order", "packaged-fixture", Vector(shape, lineshape)), operations)
    val source = DisplayV2Provider.QuerySource(declaration, "consumer", _ => Some("tenant"), () => "1",
      (subject, _) => subject.subjectId != "projection-denied",
      (subject, _, field) => subject.subjectId != "field-denied" || field.identity != "total",
      (_, _) => true, (subject, _) => subject.subjectId != "row-denied", ForkJoinPool.commonPool(),
      10, 5000000000L)
    val fields = Set("id", "number", "revision", "total", "lineCount").map("Order" -> _)
    val detailfields = fields ++ Set("Order" -> "lines", "OrderLine" -> "number", "OrderLine" -> "quantity")
    val summary = DisplayV2Provider.Query("summary", summary_output_type, fields, _summary_c)
    val detail = DisplayV2Provider.Query("detail", "Order", detailfields, _detail_c)
    val label = Label("order", "Order", Map("ja" -> "受注"))
    val number = FieldBinding[Summary]("number", label, ValueKind.Text, value => Value.Text(value.number))
    val total = FieldBinding[Summary]("total", Label("total", "Total", Map.empty),
      ValueKind.Money, value => Value.Money(value.amount, _jpy))
    val lineCount = FieldBinding[Summary]("lineCount", Label("lineCount", "Line count", Map.empty),
      ValueKind.Number, value => Value.Number(BigDecimal(value.lineCount)))
    val list = ListDefinition("order-list", label, "order-detail", RowBinding[Summary](_.resource, Vector(number, total, lineCount)))
    val detailrow = RowBinding[Detail](_.summary.resource, Vector(number, total, lineCount).map { field =>
      FieldBinding[Detail](field.id, field.label, field.kind, value => field.read(value.summary))
    })
    val quantity = FieldBinding[Line]("quantity", Label("quantity", "Quantity", Map.empty),
      ValueKind.Quantity, line => Value.Quantity(line.quantity, "EA"))
    val group = GroupBinding[Detail, Line]("lines", label, _.lines, _.number, Vector(quantity), None)
    val detailView = DetailDefinition("order-detail", label, detailrow, group)
    Consequence.success(Vector(DisplayV2Provider.queryBinding("order", "Order", definitionIdentity, version,
      source, summary, detail, list, detailView)))
  }

  private def _column(name: String, datatype: DataType, multiplicity: Multiplicity = Multiplicity.One): Column =
    Column(BaseContent.simple(name), ValueDomain(datatype, multiplicity))

  private def _summary_c(row: Json): Consequence[Summary] = Consequence {
    val cursor = row.hcursor
    val id = EntityId.parse(cursor.get[String]("id").toOption.get).toOption.get
    val revision = EntityRevision.createC(cursor.get[Long]("revision").toOption.get).TAKE
    Summary(DisplayModel.Resource(id, revision), cursor.get[String]("number").toOption.get,
      cursor.downField("total").get[BigDecimal]("amount").toOption.get,
      cursor.get[Int]("lineCount").toOption.get)
  }

  private def _detail_c(row: Json): Consequence[Detail] = _summary_c(row).flatMap { summary => Consequence {
    val lines = row.hcursor.get[Vector[Json]]("lines").toOption.get.map { value =>
      val cursor = value.hcursor
      Line(cursor.get[Int]("number").toOption.get, cursor.downField("quantity").get[BigDecimal]("amount").toOption.get)
    }
    Detail(summary, lines)
  } }
}

/** Same generated source-model bytes as generated-sales-order-model-v1.json. */
final class DisplayQueryFixtureDataIntegrationModel extends java.util.function.Supplier[String] {
  def get(): String = """{"version":1,"roots":[{"name":"SalesOrder","key":"id","fields":[{"name":"id","type":"entityid","multiplicity":"1","confidentiality":"public"},{"name":"orderNumber","type":"string","multiplicity":"1","confidentiality":"public"},{"name":"customerReference","type":"string","multiplicity":"?","confidentiality":"public"},{"name":"lines","type":"SalesOrderItem","multiplicity":"*","confidentiality":"public"},{"name":"total","type":"long","multiplicity":"1","confidentiality":"public"}],"lines":[{"member":"lines","name":"SalesOrderItem","key":"lineNo","fields":[{"name":"lineNo","type":"int","multiplicity":"1","confidentiality":"public"},{"name":"sku","type":"string","multiplicity":"1","confidentiality":"public"},{"name":"unitPrice","type":"long","multiplicity":"1","confidentiality":"public","measure":{"kind":"money","unit":"JPY","aggregation":"nonadditive"}},{"name":"quantity","type":"int","multiplicity":"1","confidentiality":"public","measure":{"kind":"quantity","unit":"EA","aggregation":"additive"}},{"name":"subtotal","type":"long","multiplicity":"1","confidentiality":"public","measure":{"kind":"money","unit":"JPY","aggregation":"additive"}}]}]}]}
"""
}
