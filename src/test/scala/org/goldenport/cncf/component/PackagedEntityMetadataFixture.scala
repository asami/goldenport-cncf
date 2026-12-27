package fixture.packagedentity {
  import cats.data.NonEmptyVector
  import cats.syntax.all.*
  import fixture.packagedentity.entity.SalesOrder
  import org.goldenport.Consequence
  import org.goldenport.cncf.action.{ActionCall, CommandAction, FunctionalActionCall}
  import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentDescriptor, ComponentId, ComponentInit,
    ComponentInstanceId}
  import org.goldenport.cncf.config.ComponentParameterKey
  import org.goldenport.cncf.entity.{EntityRevisionModelKind, EntityRevisionRepresentation}
  import org.goldenport.cncf.entity.aggregate.{AggregateCommandDefinition, AggregateDefinition}
  import org.goldenport.cncf.datastore.ComponentMutationArguments
  import org.goldenport.cncf.event.{CmlEventCategory, CmlEventDefinition}
  import org.goldenport.cncf.entity.runtime.{EntityMemoryPolicy, EntityRuntimeDescriptor, PartitionStrategy}
  import org.goldenport.cncf.unitofwork.ExecUowM
  import org.goldenport.protocol.{Protocol, Request}
  import org.goldenport.protocol.operation.{OperationRequest, OperationResponse}
  import org.goldenport.protocol.spec.{OperationDefinition, OperationDefinitionGroup, ParameterDefinition,
    RequestDefinition, ResponseDefinition, ServiceDefinition, ServiceDefinitionGroup}
  import org.goldenport.schema.{DataType, Multiplicity, ValueDomain, XString}
  import org.goldenport.value.BaseContent
  import org.simplemodeling.model.datatype.{EntityId, EntityRevision}

  /*
   * @since   Dec. 23, 2026
   * @version Dec. 27, 2026
   * @author  ASAMI, Tomoharu
   */
  /** Has the shape of generated code: the class overrides componentDescriptors
    * with model metadata only and does not know the packaged collection policy.
    */
  final class PackagedEntityComponent(embedded: Boolean, registerProjection: Boolean = false) extends Component {
    private var _limit: Option[Int] = None
    def packagedLimit: Int = _limit.getOrElse(0)

    override protected def initialize_component_c(params: ComponentInit): Consequence[Unit] =
      params.initializationParameters.resolve(PackagedEntityFactory.LIMIT_KEY).map { resolution =>
        _limit = resolution.value
        if (registerProjection) {
          import cats.~>
          import cats.effect.{Ref, SyncIO}
          import org.goldenport.cncf.entity.EntityPersistent
          import org.goldenport.cncf.entity.runtime.{EntityCollection, EntityDescriptor, EntityLoader, EntityRealm, EntityRealmState,
            EntityRuntimePlan, EntityStorage}
          import SalesOrder.given
          val id = org.simplemodeling.model.datatype.EntityCollectionId("major", "minor", "order_projection")
          val sync = new (SyncIO ~> cats.Id) {
            def apply[A](io: SyncIO[A]): A = io.unsafeRunSync()
          }
          val state = Ref.of[SyncIO, EntityRealmState[SalesOrder]](EntityRealmState[SalesOrder](Map.empty))
            .unsafeRunSync().mapK(sync)
          val realm = new EntityRealm[SalesOrder](id.name, EntityLoader[SalesOrder](_ => None), state)
          val plan = EntityRuntimePlan[SalesOrder](id.name, EntityMemoryPolicy.StoreOnly, None,
            partitionStrategy = PartitionStrategy.byOrganizationMonthUTC, maxPartitions = 1, maxEntitiesPerPartition = 1)
          entitySpace.registerEntity(id.name, new EntityCollection(
            EntityDescriptor(id, plan, summon[EntityPersistent[SalesOrder]]), EntityStorage(realm)))
        }
      }

    override def componentDescriptors: Vector[ComponentDescriptor] =
      Vector(ComponentDescriptor(
        name = Some("PackagedEntityFixture"),
        componentName = Some("PackagedEntityFixture"),
        entityRuntimeDescriptors = Vector(EntityRuntimeDescriptor(
          entityName = "SalesOrder",
          collectionId = SalesOrder.collectionId,
          memoryPolicy = EntityMemoryPolicy.LoadToMemory,
          partitionStrategy = PartitionStrategy.byOrganizationMonthUTC,
          maxPartitions = 64,
          maxEntitiesPerPartition = 10000,
          viewNames = Vector("summary"),
          revisionRepresentation = Option.when(embedded)(EntityRevisionRepresentation.Embedded),
          revisionModelKind = Some(if (embedded) EntityRevisionModelKind.SimpleEntity else EntityRevisionModelKind.NonSimpleEntity)
        ))
      ))

    override def aggregateDefinitions: Vector[AggregateDefinition] =
      Vector(AggregateDefinition(name = "sales_order", entityName = "sales_order",
        commands = Vector(AggregateCommandDefinition(name = "changeTotalWithEvent", events = Vector("orderTotalChanged")))))

    override def eventReceptionDefinitions: Vector[CmlEventDefinition] =
      Vector(CmlEventDefinition("orderTotalChanged", CmlEventCategory.ActionEvent, Some("updated")))
  }

  object PackagedEntityFactory {
    val LIMIT_KEY: ComponentParameterKey[Int] = ComponentParameterKey.requiredInt("fixture.limit")
  }

  final class PackagedEntityFactory extends Component.PrimaryComponentFactory {
    override def initializationParameterDeclarations: Vector[ComponentParameterKey[?]] =
      Vector(PackagedEntityFactory.LIMIT_KEY)

    protected def create_Component(params: ComponentCreate): Component =
      new PackagedEntityComponent(params.componentDescriptors.exists(_.config.get("fixture.embedded").contains("true")),
        params.componentDescriptors.exists(_.config.get("fixture.register-projection").contains("true")))

    protected def create_Core(params: ComponentCreate, comp: Component): Component.Core = {
      val id = ComponentId("org.example.PackagedEntityFixture")
      val parameters = Vector("orderId", "total", "observedRevision").map { name =>
        ParameterDefinition(
          content = BaseContent.simple(name),
          kind = ParameterDefinition.Kind.Property,
          domain = ValueDomain(XString, Multiplicity.One)
        )
      }
      val operations = Vector("changeTotal", "changeTotalWithEvent", "legacyChangeWithEvent", "totalHistory").map { name =>
        val params = if (name == "totalHistory") parameters.take(1)
          else if (name == "changeTotalWithEvent") parameters :+ ParameterDefinition(
            content = BaseContent.simple("requestKey"), kind = ParameterDefinition.Kind.Property,
            domain = ValueDomain(XString, Multiplicity.One))
          else parameters
        val route = ServiceDefinition("sales", name, RequestDefinition(params.toList),
          ResponseDefinition(result = List(DataType.Named("OperationResponse"))))
        new ChangeTotalOperation(route.operations.operations.head, name)
      }
      val service = ServiceDefinition(
        name = "sales",
        operations = OperationDefinitionGroup(NonEmptyVector.fromVectorUnsafe(operations))
      )
      Component.Core.create(id.name, id, ComponentInstanceId.default(id),
        Protocol(services = ServiceDefinitionGroup(Vector(service))), this)
    }
  }

  private final class ChangeTotalOperation(delegate: OperationDefinition, operationName: String) extends OperationDefinition {
    val specification = delegate.specification
    def createOperationRequest(input: Request): Consequence[OperationRequest] =
      Consequence.success(new CommandAction {
        val request: Request = input
        def createCall(core: ActionCall.Core): ActionCall = new ChangeTotalCall(core, operationName)
      })
  }

  private final class ChangeTotalCall(val core: ActionCall.Core, name: String) extends FunctionalActionCall {
    protected def build_Program: ExecUowM[OperationResponse] =
      if (name == "totalHistory")
        for {
          id <- exec_from(action_required_property_string("orderId").flatMap(EntityId.parse))
          snapshot <- exec_from(aggregate_committed_event_history_c(id, Vector("orderTotalChanged")))
        } yield OperationResponse.Json(io.circe.Json.fromValues(snapshot.events.map { event =>
          io.circe.Json.arr(io.circe.Json.fromLong(event.sequence),
            io.circe.Json.fromString(event.attributes("component.root.id")),
            io.circe.Json.fromString(event.attributes("component.root.revision")))
        }))
      else for {
        id <- exec_from(action_required_property_string("orderId").flatMap(EntityId.parse))
        total <- exec_from(action_required_property_string("total").map(_.toLong))
        revision <- exec_from(action_required_property_string("observedRevision").flatMap(EntityRevision.createC))
        response <- if (name == "changeTotal" || name == "legacyChangeWithEvent")
          aggregate_command_observed[entity.aggregate.SalesOrder]("sales_order", id,
            if (name == "changeTotal") name else "changeTotalWithEvent", revision)(
            current => Consequence.success(current.copy(total = total))).map(_ => OperationResponse.void)
        else exec_from {
          action_required_property_string("requestKey").flatMap { key =>
          aggregate_update_observed_with_events_c[entity.aggregate.SalesOrder](
            "sales_order", id, name, revision, key, ComponentMutationArguments.Integer(total)
          )(entity.aggregate.SalesOrder.createC) { (current, arguments) =>
            val counterKey = "cncf.fixture.aggregate.invocations." + key
            System.getProperties.synchronized {
              val count = Option(System.getProperty(counterKey)).fold(0)(_.toInt)
              System.setProperty(counterKey, (count + 1).toString)
            }
            arguments match {
              case ComponentMutationArguments.Integer(-2L) =>
                val collection = org.goldenport.cncf.datastore.DataStore.CollectionId.EntityStore(id.collection)
                executionContext.dataStoreSpace.dataStore(collection).map(_ => current)
              case ComponentMutationArguments.Integer(value) if value > 0 =>
                Consequence.success(current.copy(total = value))
              case _ => Consequence.argumentInvalid("Order total must be positive")
            }
          }.map(snapshot => OperationResponse.Json(io.circe.Json.fromLong(snapshot.revision.value)))
          }
        }
      } yield response

  }
}

package fixture.packagedentity.entity {
  import org.goldenport.Consequence
  import org.goldenport.cncf.entity.{EntityPersistable, EntityPersistent}
  import org.goldenport.record.Record
  import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId, EntityRevision}

  final case class SalesOrder(id: EntityId, number: String, total: Long, revision: Option[EntityRevision]) extends EntityPersistable {
    def toRecord(): Record = {
      val fields = Record.dataAuto("id" -> id, "number" -> number, "total" -> total)
      revision.fold(fields)(value => fields.upsertSingle("revision", value.value))
    }
  }

  object SalesOrder {
    val collectionId: EntityCollectionId = EntityCollectionId("major", "minor", "sales_order")

    given EntityPersistent[SalesOrder] with {
      def id(value: SalesOrder): EntityId = value.id
      def toRecord(value: SalesOrder): Record = value.toRecord()
      override def toStoreRecord(value: SalesOrder): Record =
        value.toRecord().upsertSingle("id", value.id.value)
      def fromRecord(record: Record): Consequence[SalesOrder] = createC(record)
    }

    def createC(record: Record): Consequence[SalesOrder] =
      for {
        id <- _value(record, "id").flatMap {
          case value: EntityId => Consequence.success(value)
          case value => EntityId.parse(value.toString)
        }
        number <- _value(record, "number")
        total <- _value(record, "total")
        revision <- record.getAny("revision") match {
          case Some(value) => EntityRevision.createC(value).map(Some(_))
          case None => Consequence.success(None)
        }
      } yield SalesOrder(id, number.toString, total.toString.toLong, revision)

    private def _value(record: Record, name: String): Consequence[Any] =
      Consequence.fromOption(record.getAny(name), s"Missing order field $name")
  }
}

package fixture.packagedentity.entity.aggregate {
  import org.goldenport.Consequence
  import org.goldenport.record.{Record, RecordPresentable}
  import org.simplemodeling.model.datatype.{EntityId, EntityRevision}

  final case class SalesOrder(id: EntityId, number: String, total: Long, revision: Option[EntityRevision]) extends RecordPresentable {
    def toRecord(): Record = {
      val fields = Record.dataAuto("id" -> id, "number" -> number, "total" -> total)
      revision.fold(fields)(value => fields.upsertSingle("revision", value.value))
    }
  }

  object SalesOrder {
    def createC(record: Record): Consequence[SalesOrder] =
      fixture.packagedentity.entity.SalesOrder.createC(record).map(x => SalesOrder(x.id, x.number, x.total, x.revision))
  }
}
