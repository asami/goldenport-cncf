package fixture.packagedentity {
  import cats.data.NonEmptyVector
  import cats.syntax.all.*
  import fixture.packagedentity.entity.SalesOrder
  import org.goldenport.Consequence
  import org.goldenport.cncf.action.{ActionCall, CommandAction, FunctionalActionCall}
  import org.goldenport.cncf.component.{Component, ComponentCreate, ComponentDescriptor, ComponentId, ComponentInit,
    ComponentInstanceId}
  import org.goldenport.cncf.config.ComponentParameterKey
  import org.goldenport.cncf.entity.EntityRevisionModelKind
  import org.goldenport.cncf.entity.aggregate.AggregateDefinition
  import org.goldenport.cncf.entity.runtime.{EntityMemoryPolicy, EntityRuntimeDescriptor, PartitionStrategy}
  import org.goldenport.cncf.unitofwork.ExecUowM
  import org.goldenport.protocol.{Protocol, Request}
  import org.goldenport.protocol.operation.{OperationRequest, OperationResponse}
  import org.goldenport.protocol.spec.{OperationDefinition, OperationDefinitionGroup, ParameterDefinition,
    RequestDefinition, ResponseDefinition, ServiceDefinition, ServiceDefinitionGroup}
  import org.goldenport.schema.{DataType, Multiplicity, ValueDomain, XString}
  import org.goldenport.value.BaseContent
  import org.simplemodeling.model.datatype.{EntityId, EntityRevision}

  /** Has the shape of generated code: the class overrides componentDescriptors
    * with model metadata only and does not know the packaged collection policy.
    */
  final class PackagedEntityComponent extends Component {
    private var _limit: Option[Int] = None
    def packagedLimit: Int = _limit.getOrElse(0)

    override protected def initialize_component_c(params: ComponentInit): Consequence[Unit] =
      params.initializationParameters.resolve(PackagedEntityFactory.LIMIT_KEY).map { resolution =>
        _limit = resolution.value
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
          revisionModelKind = Some(EntityRevisionModelKind.NonSimpleEntity)
        ))
      ))

    override def aggregateDefinitions: Vector[AggregateDefinition] =
      Vector(AggregateDefinition(name = "sales_order", entityName = "sales_order"))
  }

  object PackagedEntityFactory {
    val LIMIT_KEY: ComponentParameterKey[Int] = ComponentParameterKey.requiredInt("fixture.limit")
  }

  final class PackagedEntityFactory extends Component.PrimaryComponentFactory {
    override def initializationParameterDeclarations: Vector[ComponentParameterKey[?]] =
      Vector(PackagedEntityFactory.LIMIT_KEY)

    protected def create_Component(params: ComponentCreate): Component =
      new PackagedEntityComponent

    protected def create_Core(params: ComponentCreate, comp: Component): Component.Core = {
      val id = ComponentId("org.example.PackagedEntityFixture")
      val parameters = Vector("orderId", "total", "observedRevision").map { name =>
        ParameterDefinition(
          content = BaseContent.simple(name),
          kind = ParameterDefinition.Kind.Property,
          domain = ValueDomain(XString, Multiplicity.One)
        )
      }
      val route = ServiceDefinition("sales", "changeTotal", RequestDefinition(parameters.toList),
        ResponseDefinition(result = List(DataType.Named("OperationResponse"))))
      val service = ServiceDefinition(
        name = "sales",
        operations = OperationDefinitionGroup(NonEmptyVector.of(new ChangeTotalOperation(route.operations.operations.head)))
      )
      Component.Core.create(id.name, id, ComponentInstanceId.default(id),
        Protocol(services = ServiceDefinitionGroup(Vector(service))), this)
    }
  }

  private final class ChangeTotalOperation(delegate: OperationDefinition) extends OperationDefinition {
    val specification = delegate.specification
    def createOperationRequest(input: Request): Consequence[OperationRequest] =
      Consequence.success(new CommandAction {
        val request: Request = input
        def createCall(core: ActionCall.Core): ActionCall = new ChangeTotalCall(core)
      })
  }

  private final class ChangeTotalCall(val core: ActionCall.Core) extends FunctionalActionCall {
    protected def build_Program: ExecUowM[OperationResponse] =
      for {
        id <- exec_from(action_required_property_string("orderId").flatMap(EntityId.parse))
        total <- exec_from(action_required_property_string("total").map(_.toLong))
        revision <- exec_from(action_required_property_string("observedRevision").flatMap(EntityRevision.createC))
        _ <- aggregate_command_observed[entity.aggregate.SalesOrder]("sales_order", id, "changeTotal", revision)(
          current => Consequence.success(current.copy(total = total)))
      } yield OperationResponse.void
  }
}

package fixture.packagedentity.entity {
  import org.goldenport.Consequence
  import org.goldenport.cncf.entity.{EntityPersistable, EntityPersistent}
  import org.goldenport.record.Record
  import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId}

  final case class SalesOrder(id: EntityId, number: String, total: Long) extends EntityPersistable {
    def toRecord(): Record = Record.dataAuto("id" -> id, "number" -> number, "total" -> total)
  }

  object SalesOrder {
    val collectionId: EntityCollectionId = EntityCollectionId("major", "minor", "sales_order")

    given EntityPersistent[SalesOrder] with {
      def id(value: SalesOrder): EntityId = value.id
      def toRecord(value: SalesOrder): Record = value.toRecord()
      override def toStoreRecord(value: SalesOrder): Record =
        Record.dataAuto("id" -> value.id.value, "number" -> value.number, "total" -> value.total)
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
      } yield SalesOrder(id, number.toString, total.toString.toLong)

    private def _value(record: Record, name: String): Consequence[Any] =
      Consequence.fromOption(record.getAny(name), s"Missing order field $name")
  }
}

package fixture.packagedentity.entity.aggregate {
  import org.goldenport.Consequence
  import org.goldenport.record.{Record, RecordPresentable}
  import org.simplemodeling.model.datatype.EntityId

  final case class SalesOrder(id: EntityId, number: String, total: Long) extends RecordPresentable {
    def toRecord(): Record = Record.dataAuto("id" -> id, "number" -> number, "total" -> total)
  }

  object SalesOrder {
    def createC(record: Record): Consequence[SalesOrder] =
      fixture.packagedentity.entity.SalesOrder.createC(record).map(x => SalesOrder(x.id, x.number, x.total))
  }
}
