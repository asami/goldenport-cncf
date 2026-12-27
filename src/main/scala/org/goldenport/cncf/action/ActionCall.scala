package org.goldenport.cncf.action

import org.goldenport.{Consequence, ConsequenceT}
import org.goldenport.protocol.*
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.datatype.PathName
import org.goldenport.record.Record
import org.goldenport.schema.DataConfidentiality
import org.goldenport.text.Presentable
import org.goldenport.util.StringUtils.objectToSnakeName
import org.goldenport.cncf.context.{CorrelationId, ExecutionContext}
import org.goldenport.cncf.unitofwork.ExecUowM
import org.goldenport.cncf.unitofwork.UnitOfWork
import org.goldenport.cncf.unitofwork.UnitOfWorkOp
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.component.CollaboratorComponent
import org.goldenport.cncf.backend.collaborator.Collaborator
import org.goldenport.cncf.operation.OperationConfidentiality
import org.goldenport.cncf.security.SecuritySubject
import org.goldenport.cncf.Program

/*
 * @since   Apr. 11, 2025
 *  version Apr. 14, 2025
 *  version Dec. 31, 2025
 *  version Jan.  1, 2026
 *  version Jan.  2, 2026
 *  version Jan. 22, 2026
 *  version Feb. 21, 2026
 *  version Apr. 28, 2026
 *  version May. 23, 2026
 * @version Aug.  1, 2026
 * @author  ASAMI, Tomoharu
 */
abstract class ActionCall()
  extends ActionBehavior
  with Presentable {
  def name: String = objectToSnakeName("ActionCall", this)
  def accesses: Vector[ResourceAccess] = Vector.empty
  def authorize()(using ExecutionContext): Consequence[Unit] =
    _authorize_usage().flatMap { _ =>
      _authorize_authentication_requirement()
    }.flatMap { _ =>
      val delegatedaccess = if (_framework_access_policy.isDefined) None else _declared_access
      delegatedaccess.fold(
        _declared_entities match
          case Vector() => Consequence.unit
          case xs =>
            getFactory[Component.Factory].map { factory =>
              xs.foldLeft(Consequence.unit) { (z, entityname) =>
                z.flatMap(_ => factory.authorizeOperationEntity(action, entityname, core).getOrElse(Consequence.unit))
              }
            } getOrElse {
              Consequence.serviceUnavailable(s"Operation entity authorization is declared but no factory authorizer is available: ${action.name}")
            }
      ) { access =>
        getFactory[Component.Factory].flatMap(_.authorizeOperationAccess(action, access, core)) getOrElse {
          Consequence.serviceUnavailable(s"Operation access is declared but no factory authorizer is available: ${action.name}")
        }
      }
    }

  def execute(): Consequence[OperationResponse]

  /** Projects a public response only after the UnitOfWork commit has succeeded. */
  def afterCommitResponseC(response: OperationResponse): Consequence[OperationResponse] =
    Consequence.success(response)

  def commit(): Consequence[UnitOfWork.CommitResult] = {
    val uow = executionContext.runtime.unitOfWork
    uow.record("ActionCall.commit")
    uow.commit()
  }

  override def print: String = s"ActionCall(${action.display})"
  override def display: String = action.display
  override def show: String = correlationId.fold(display)(cid => s"$display@${cid.show}")

  def request = action.request
  def arguments: List[Argument] = action.arguments
  def switches: List[Switch] = action.switches
  def properties: List[Property] = action.properties
  def args: List[String] = action.args
  def fieldConfidentiality: Map[String, DataConfidentiality] =
    component
      .map(OperationConfidentiality.request(_, action.request.operation))
      .getOrElse(Map.empty)

  def resultFieldConfidentiality: Map[String, DataConfidentiality] =
    component
      .map(OperationConfidentiality.response(_, action.request.operation))
      .getOrElse(Map.empty)

  def allFieldConfidentiality: Map[String, DataConfidentiality] =
    fieldConfidentiality ++ resultFieldConfidentiality

  /** Includes the Entity attributes that the Operation can read, for a failure only. */
  def disclosureConfidentiality: Map[String, DataConfidentiality] =
    component
      .map(OperationConfidentiality.withEntities(_, allFieldConfidentiality))
      .getOrElse(allFieldConfidentiality)

  private def _declared_access =
    _declared_operation.flatMap(_.access)

  private def _declared_entities =
    _declared_operation.map { op =>
      if (op.entityNames.nonEmpty) op.entityNames else op.entityName.toVector
    }.getOrElse(Vector.empty)

  private def _declared_operation =
    component.flatMap { c =>
      val actionnames = Vector(action.request.operation, action.name)
        .map(_normalize_name)
        .filter(_.nonEmpty)
        .toSet
      c.operationDefinitions.find { operation =>
        val operationname = _normalize_name(operation.name)
        actionnames.contains(operationname)
      }
    }

  private def _normalize_name(p: String): String =
    Option(p).getOrElse("").toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "")

  private def _authorize_usage()(using ExecutionContext): Consequence[Unit] = {
    val subject = SecuritySubject.current
    val componentname = _component_name
    val operationname = action.name
    val componentdecision =
      componentname match
        case Some(name) if subject.hasUsageCapability("component", name, "use") => Consequence.unit
        case _ => Consequence.unit
    val operationdecision =
      if (operationname.nonEmpty && subject.hasUsageCapability("operation", operationname, "invoke"))
        Consequence.unit
      else
        Consequence.unit
    componentdecision.flatMap(_ => operationdecision)
  }

  private def _authorize_authentication_requirement()(using ExecutionContext): Consequence[Unit] =
    _framework_access_policy match
      case Some("authenticated_only") | Some("authenticated-only") =>
        if (SecuritySubject.current.isAuthenticated)
          Consequence.unit
        else
          Consequence.securityAuthenticationRequired(s"Authenticated user is required: ${action.name}")
      case Some("anonymous_only") | Some("anonymous-only") =>
        if (SecuritySubject.current.isAnonymous)
          Consequence.unit
        else
          Consequence.securityPermissionDenied(s"Anonymous user is required: ${action.name}")
      case _ =>
        Consequence.unit

  private def _framework_access_policy: Option[String] =
    _declared_access.flatMap(x => Option(x.policy).map(_.trim.toLowerCase(java.util.Locale.ROOT))).collect {
      case m @ ("public" | "authenticated_only" | "authenticated-only" | "anonymous_only" | "anonymous-only") => m
    }

  private def _component_name: Option[String] =
    component.flatMap(_.componentDefinitionRecords.headOption).flatMap(_record_name).orElse(
      component.map(_.getClass.getSimpleName.stripSuffix("Component"))
    )

  private def _record_name(record: Record): Option[String] =
    record.getString("name").orElse(record.getString(PathName(Vector("name"))))
}

abstract class FunctionalActionCall extends ActionCall {
  protected def build_Program: ExecUowM[OperationResponse]

  protected final def use_component_application_datastore(
    name: String = "application"
  ): ExecUowM[Unit] =
    ConsequenceT.fromConsequence[[X] =>> Program[UnitOfWorkOp, X], Unit](
      bind_component_application_datastore_c(name)
    )

  final override def execute(): Consequence[OperationResponse] =
    val datastorespace = executionContext.dataStoreSpace
    val datastorebinding = datastorespace.captureBinding()
    try {
      build_Program.value.foldMap(executionContext.runtime.unitOfWorkInterpreter).flatMap(identity)
    } finally {
      datastorespace.restoreBinding(datastorebinding)
    }
}

abstract class ProcedureActionCall extends ActionCall {
  override def execute(): Consequence[OperationResponse]

  protected final def executeProgram[A](program: ExecUowM[A]): Consequence[A] =
    program.value.foldMap(executionContext.runtime.unitOfWorkInterpreter).flatMap(identity)
}

object ActionCall {
  final case class Core(
    action: Action,
    executionContext: ExecutionContext,
    component: Option[Component],
    correlationId: Option[CorrelationId]
  ) {
    def getFactory[A <: Component.Factory]: Option[A] =
      component.flatMap(_.factoryOption).map(_.asInstanceOf[A])

    def getCollaborator: Option[Collaborator] = component.flatMap {
      case m: CollaboratorComponent => Some(m.collaborator)
      case _ => None
    }

    inline def collaborator: Collaborator = getCollaborator getOrElse {
      Consequence.uninitializedState.RAISE
    }

    def createCollaboratorActionCallCore(opname: String): CollaboratorActionCall.Core =
      CollaboratorActionCall.Core(collaborator, opname)
  }
  object Core {
    trait Holder extends Behavior.Core.Holder {
      def core: Core

      override def behaviorCore: Behavior.Core =
        Behavior.Core(executionContext, component, correlationId)

      def action: Action = core.action
      override def executionContext: ExecutionContext = core.executionContext
      override def component: Option[Component] = core.component
      override def correlationId: Option[CorrelationId] = core.correlationId
      def getFactory[A <: Component.Factory]: Option[A] = core.getFactory[A]
    }
  }
}
