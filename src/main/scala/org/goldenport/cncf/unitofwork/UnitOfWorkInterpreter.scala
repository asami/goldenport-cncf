package org.goldenport.cncf.unitofwork

import java.nio.file.{Files, Path, Paths}
import cats.free.Free
import cats.~>
import scala.util.DynamicVariable
import scala.util.control.NonFatal
import org.goldenport.{Consequence, Conclusion, ConsequenceT}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.oauth.OAuthConnectionRuntime
import org.goldenport.cncf.blob.{
  BlobInlineImageWorkflow,
  ContentReferenceWorkflow,
  ContentRenderWorkflow
}
import org.goldenport.cncf.config.ConfigurationAccess
import org.goldenport.cncf.http.{HttpDriver, HttpExecutionAdmission, HttpExecutionMethod, RuntimeDashboardMetrics}
import org.goldenport.cncf.datastore.*
import org.goldenport.cncf.embedded.{EmbeddedDataStore, EmbeddedDataStoreRunner}
import org.goldenport.cncf.entity.*
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId}
import org.goldenport.cncf.directive.SearchResult
import org.goldenport.cncf.observability.{
  CallTreeContext,
  CallTreeValueSummary,
  ConclusionDiagnostics,
  EntityConditionalTransitionObservation
}
import org.goldenport.cncf.statemachine.TransitionValidationHook
import org.goldenport.cncf.workflow.{ActionExecution, Continuation, ProviderExecutionRequest, ProviderIdentity, StateMachineDeterministicProvider, StateMachineProgramProvider, StateMachineProvider, StateMachineProvidedApiDispatcher, StateMachineProvidedApiRequest}
import org.goldenport.cncf.security.{EntityAccessMode, OperationAccessPolicy}
import org.goldenport.cncf.metrics.EntityAccessMetricsRegistry
import org.goldenport.cncf.processexecution.{
  ProcessExecutionAdmission,
  LocalProcessExecutionDriver,
  ProcessExecutionDriver,
  ProcessExecutionHandle,
  ProcessExecutionResult,
  ProcessExecutionTermination,
  ProcessExecutionWorkArea,
  ProcessExternalEffectPolicy,
  ResolvedProcessExecution,
  SbtCompilerResourceAudit,
  ProcessCompletionContextCodec,
  ProcessExecutionId,
  ProcessExecutionCompletionStore,
  SbtCompletionEvidence,
  SbtCompletionState,
  SbtCompletionTargetIdentity,
  SbtExecutionFacts,
  SbtDurableExecutionAttempt,
  SbtExecutionAdmission,
  SbtExecutionAttempt,
  SbtExecutionResult,
  SbtOperation,
  SbtTarget,
  ValidationCheckExecutionAdmission,
  ValidationCheckExecutionAttempt,
  GitExecutionAdmission, GitTarget, GitManagedWorktreeSelection, GitObjectId, GitManagedWorktreeAttempt, GitManagedWorktreeInstance, GitManagedWorktreeRetirementAttempt, GitIdentifiedManagedWorktreeAttempt, GitOperation
}
import org.goldenport.cncf.processexecution.{MetalsPreparation, MetalsPreparationDisposition, MetalsPreparationResult, MetalsPreparationTarget, ScalaToolWorkspaceSnapshot, ScalaToolExecutionAdmission, ScalaToolExecutionAttempt, ScalaToolExecutionResult, ScalaToolTarget, ScalaToolOperation, ScalaToolWire, ScalaToolApplyTarget, ScalaToolEffects, ScalaToolEffectReceipt}
import org.goldenport.cncf.processexecution.{FlutterExecutionAdmission, FlutterExecutionAttempt, FlutterExecutionResult, FlutterOperation, FlutterOutput, FlutterOutputCapture, FlutterTarget}
import org.goldenport.configuration.ConfigurationValue
import org.goldenport.record.Record
import org.goldenport.record.io.RecordEncoder
import org.simplemodeling.model.directive.Update

/*
 * Interpreter for UnitOfWorkOp.
 *
 * This bridges declarative UoW programs (Free) and
 * concrete UnitOfWork execution.
 * @since   Jan. 10, 2026
 *  version Jan. 21, 2026
 *  version Feb. 25, 2026
 *  version Mar. 29, 2026
 *  version Apr. 29, 2026
 *  version May. 11, 2026
 *  version Aug.  1, 2026
 *  version Sep. 19, 2026
 *  version Oct. 27, 2026
 *  version Oct. 29, 2026
 *  version Nov. 21, 2026
 * @version Dec. 31, 2026
 * @author  ASAMI, Tomoharu
 */
final class UnitOfWorkInterpreter private[cncf] (uow: UnitOfWork, completionStore: Option[ProcessExecutionCompletionStore]) {
  def this(uow: UnitOfWork) = this(uow, None)
  given ExecutionContext = uow.executionContext

  private type StateMachineProviderInvocationKey =
    (
      ProviderExecutionRequest,
      ProviderIdentity
    )

  private val _state_machine_provider_maximum_depth = 64
  private val _state_machine_provider_call_stack =
    new DynamicVariable[List[StateMachineProviderInvocationKey]](Nil)
  private val _state_machine_provided_api_call_stack =
    new DynamicVariable[List[StateMachineProvidedApiRequest]](Nil)

  private val _step: UnitOfWorkOp ~> Consequence =
    new (UnitOfWorkOp ~> Consequence) {
      def apply[A](op: UnitOfWorkOp[A]): Consequence[A] =
        _execute(op)
    }

  def run[R](program: ExecUowM[R]): Consequence[R] = {
    val result =
      try
        program.value.foldMap(_step)
      catch {
        case e: Throwable =>
          return _abort_failure_c(Conclusion.from(e))
      }
    result match {
      case Consequence.Success(inner) =>
        inner match {
          case Consequence.Success(value) =>
            uow.commit().map(_ => value)
          case Consequence.Failure(primary) =>
            _abort_failure_c(primary)
        }
      case Consequence.Failure(primary) =>
        _abort_failure_c(primary)
    }
  }

  /** Interpret a typed program in this UnitOfWork without committing it.
    * The caller owns commit or abort after inspecting the outcome.
    */
  def evaluateInActiveUnitOfWorkC[R](program: ExecUowM[R]): Consequence[R] =
    if (program == null)
      Consequence.stateConflict("UnitOfWork program is missing")
    else try program.value.foldMap(_step).flatMap(identity)
    catch {
      case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
    }

  private def _abort_failure_c[R](primary: Conclusion): Consequence[R] =
    uow.abort() match {
      case Consequence.Failure(cleanup) =>
        Consequence.Failure(cleanup ++ primary)
      case _ =>
        Consequence.Failure(primary)
    }

  // def this(uow: UnitOfWork, http: HttpDriver) = {
  //   this(uow.withHttpDriver(Some(http)))
  // }

  def execute[A](op: UnitOfWorkOp[A]): A =
    run(ConsequenceT.liftF(Free.liftF(op))).TAKE

  def interpret[A](op: UnitOfWorkOp[A]): Consequence[A] =
    _execute(op)

  def createManagedWorktree(target: GitTarget, selection: GitManagedWorktreeSelection,
    expected: GitObjectId): GitManagedWorktreeAttempt =
    GitManagedWorktreeAttempt.fromC(interpret(UnitOfWorkOp.GitExec(target, GitOperation.CreateManagedWorktree(selection, expected))))

  def createIdentifiedManagedWorktree(target: GitTarget, selection: GitManagedWorktreeSelection,
    expected: GitObjectId): GitIdentifiedManagedWorktreeAttempt =
    GitIdentifiedManagedWorktreeAttempt.fromC(interpret(UnitOfWorkOp.GitExec(target, GitOperation.CreateIdentifiedManagedWorktree(selection, expected))))

  def retireManagedWorktree(target: GitTarget, instance: GitManagedWorktreeInstance,
    expected: GitObjectId): GitManagedWorktreeRetirementAttempt =
    GitManagedWorktreeRetirementAttempt.fromC(interpret(UnitOfWorkOp.GitExec(target, GitOperation.RetireManagedWorktree(instance, expected))))

  /** Stage a Provided Operation for a caller that owns the UnitOfWork commit.
    * The returned outcome must not be exposed externally before that commit succeeds.
    */
  def stageProvidedForExternalCommitC(request: StateMachineProvidedApiRequest): Consequence[ActionExecution] =
    _stage_provided_for_external_commit_c(
      request, (component, continuation) => component.continuationRuntime.stageSuspensionC(uow, continuation)
    )

  /** Persist a suspension prerequisite after commit, before publishing its Continuation. */
  def stageProvidedForExternalCommitC(
    request: StateMachineProvidedApiRequest,
    beforePublish: Continuation => Consequence[Unit]
  ): Consequence[ActionExecution] =
    if (beforePublish == null)
      Consequence.stateConflict("StateMachine Provided API suspension prerequisite is missing")
    else
      _stage_provided_for_external_commit_c(
        request,
        (component, continuation) => component.continuationRuntime.stageSuspensionAfterC(
          uow, continuation, () => beforePublish(continuation)
        )
      )

  private def _stage_provided_for_external_commit_c(
    request: StateMachineProvidedApiRequest,
    stageSuspension: (Component, Continuation) => Consequence[Unit]
  ): Consequence[ActionExecution] =
    _component_required.flatMap { component =>
      val dispatcher = component.stateMachineProvidedApiDispatcher
      _evaluate_state_machine_provided_api_c(request, dispatcher)
        .flatMap(dispatcher.admitCommittingOutcomeC(request, _))
        .map(outcome => (component, outcome))
    }.flatMap {
      case (component, ActionExecution.Suspended(continuation)) =>
        stageSuspension(component, continuation).map(_ => ActionExecution.Suspended(continuation))
      case (_, completed: ActionExecution.Completed) => Consequence.success(completed)
      case (_, ActionExecution.Failed(failure)) =>
        Consequence.stateConflict(s"StateMachine Provided API failed: ${Option(failure).map(_.code).getOrElse("unknown")}")
    }

  /** Explicit Provided Operation ingress; suspension is returned only after persistence succeeds. */
  def runProvidedCommittingC(request: StateMachineProvidedApiRequest): Consequence[ActionExecution] =
    stageProvidedForExternalCommitC(request) match {
      case Consequence.Success(outcome) => _commit_provided_c(outcome)
      case Consequence.Failure(primary) => _abort_failure_c(primary)
    }

  private def _commit_provided_c(outcome: ActionExecution): Consequence[ActionExecution] =
    try uow.commit().map(_ => outcome)
    catch {
      case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
    }

  private def _execute[A](
    op: UnitOfWorkOp[A]
  ): Consequence[A] =
    org.goldenport.cncf.datastore.ComponentMutationArguments.verifyOutsideResolutionC
      .flatMap(_ => uow.executionOperationAdmissionC)
      .flatMap(_ => _admit_observed_delete(op))
      .flatMap(_ => _validate_entity_collection_resolution(op))
      .flatMap(_ => _execute_validated(op))

  private def _admit_observed_delete[A](op: UnitOfWorkOp[A]): Consequence[Unit] =
    op match {
      case null => Consequence.argumentMissing("operation")
      case deletion: UnitOfWorkOp.EntityStoreDeleteObserved =>
        EntityStore._admit_observed_delete(deletion.id, deletion.expectedRevision)
      case deletion: UnitOfWorkOp.EntityStoreDeleteObservedOutcome =>
        _admit_capture_authorization(deletion.authorization).flatMap { _ =>
          EntityStore._admit_observed_delete(deletion.id, deletion.expectedrevision)
        }
      case creation: UnitOfWorkOp.EntityStoreCreateOutcome[?] =>
        if (creation.entity == null) Consequence.argumentMissing("entity")
        else if (creation.tc == null) Consequence.argumentMissing("persistent")
        else if (creation.options == null) Consequence.argumentMissing("options")
        else if (creation.options.defaultProfiles == null) Consequence.argumentMissing("options.defaultProfiles")
        else if (creation.options.defaultValues == null) Consequence.argumentMissing("options.defaultValues")
        else _admit_capture_authorization(creation.authorization)
      case mutation: UnitOfWorkOp.EntityStoreSaveSnapshotOutcome[?] =>
        _admit_versioned_save_capture(mutation.entity, mutation.tc, mutation.expectedrevision,
          mutation.executionpolicy, mutation.authorization)
      case mutation: UnitOfWorkOp.EntityStoreSaveDetachedOutcome[?] =>
        _admit_versioned_save_capture(mutation.entity, mutation.tc, mutation.expectedrevision,
          mutation.executionpolicy, mutation.authorization)
      case mutation: UnitOfWorkOp.EntityStoreUpdateRecordSnapshotOutcome[?] =>
        _admit_versioned_patch_capture(mutation.id, mutation.patch, mutation.tc, mutation.expectedrevision,
          mutation.executionpolicy, mutation.authorization)
      case mutation: UnitOfWorkOp.EntityStoreUpdateRecordDetachedOutcome[?] =>
        _admit_versioned_patch_capture(mutation.id, mutation.patch, mutation.tc, mutation.expectedrevision,
          mutation.executionpolicy, mutation.authorization)
      case _ => Consequence.unit
    }

  private def _admit_versioned_save_capture[T](
    entity: T, persistent: EntityPersistent[T], expectedrevision: Option[org.simplemodeling.model.datatype.EntityRevision],
    executionpolicy: EntityMutationExecutionPolicy, authorization: Option[UnitOfWorkAuthorization]
  ): Consequence[Unit] =
    if (entity == null) Consequence.argumentMissing("entity")
    else if (persistent == null) Consequence.argumentMissing("persistent")
    else for {
      id <- Consequence(persistent.id(entity))
      _ <- EntityStore._admit_versioned_outcome_c(id, expectedrevision, executionpolicy)
      _ <- _admit_capture_authorization(authorization)
    } yield ()

  private def _admit_versioned_patch_capture[P](
    id: EntityId, patch: P, persistent: EntityPersistentUpdate[P],
    expectedrevision: Option[org.simplemodeling.model.datatype.EntityRevision],
    executionpolicy: EntityMutationExecutionPolicy, authorization: Option[UnitOfWorkAuthorization]
  ): Consequence[Unit] =
    if (patch == null) Consequence.argumentMissing("patch")
    else if (persistent == null) Consequence.argumentMissing("persistent")
    else EntityStore._admit_versioned_outcome_c(id, expectedrevision, executionpolicy)
      .flatMap(_ => _admit_capture_authorization(authorization))

  private def _admit_capture_authorization(authorization: Option[UnitOfWorkAuthorization]): Consequence[Unit] =
    if (authorization == null) Consequence.argumentMissing("authorization")
    else if (authorization.exists(_ == null))
      Consequence.argumentInvalid("authorization", "nonnull authorization", "null authorization")
    else Consequence.unit

  private def _execute_validated[A](
    op: UnitOfWorkOp[A]
  ): Consequence[A] = op match {
    case UnitOfWorkOp.StageWorkflowClosingLocalIntent(_) =>
      Consequence.stateConflict("Closing local intent requires its managed preparation interpreter")
    case UnitOfWorkOp.Authorize(authorization) =>
      _with_calltree("uow:authorize") {
        _authorize(Some(authorization))
      }

    case UnitOfWorkOp.StageOperationEvaluationSupplemental(intent) =>
      _with_calltree(
        "uow:operation-evaluation:stage",
        Map("fact_kind" -> intent.fact.factKind.token)
      ) {
        uow.stageOperationEvaluationSupplementalC(intent)
      }

    case UnitOfWorkOp.StateMachineProviderExecute(request) =>
      _with_calltree("uow:state-machine:provider:execute") {
        _admit_state_machine_provider_request_c(request).flatMap { admitted =>
          _component_required.flatMap { component =>
            component.stateMachineProviderResolver
              .resolve(admitted.requiredOperation.identity)
              .flatMap(provider => _invoke_state_machine_provider_c(admitted, provider))
          }
        }
      }

    case UnitOfWorkOp.StateMachineProvidedApiExecute(request) =>
      _with_calltree("uow:state-machine:provided-api:execute") {
        _component_required.flatMap { component =>
          val dispatcher = component.stateMachineProvidedApiDispatcher
          _evaluate_state_machine_provided_api_c(request, dispatcher)
            .flatMap(dispatcher.admitResultC(request, _))
        }
      }

    case UnitOfWorkOp.ReadOperationalObservations(limit) =>
      val capability = uow.executionContext.cncfCore.scope.operationalObservationRuntimeOption
        .getOrElse(org.goldenport.cncf.operationalobservation.OperationalObservationRuntime.unconfigured)
      capability.readC(limit, uow.executionContext, _step)

    case UnitOfWorkOp.OAuthConnectionExecute(request) =>
      _with_calltree("uow:oauth:connection") {
        if (request == null || request.connectionId == null ||
            !request.connectionId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
          Consequence.argumentInvalid("OAuth connection request is invalid")
        else _component_option match {
          case Some(runtime: org.goldenport.cncf.filestore.GoogleDriveConnectionRuntime)
              if request.isDriveAuthorization && runtime.googleDriveServiceAccount.isDefined =>
            val account = runtime.googleDriveServiceAccount.get
            if (account.connectionId != request.connectionId)
              Consequence.resourceNotFound("Google Drive service account connection is not configured")
            else account.authorizationC(uow).asInstanceOf[Consequence[A]]
          case Some(runtime: OAuthConnectionRuntime) => runtime.oauthConnection match {
            case Some(connection) if connection.configuration.connectionId == request.connectionId =>
              request.executeC(connection, uow)
            case _ => Consequence.resourceNotFound("OAuth connection is not configured")
          }
          case _ => Consequence.serviceUnavailable("OAuth connection runtime is unavailable")
        }
      }

    case UnitOfWorkOp.HttpGet(path, headers, properties) =>
      _with_calltree("uow:http:get") {
        HttpExecutionAdmission.resolveC(uow.executionContext, HttpExecutionMethod.Get, path, properties).flatMap { admitted =>
          Consequence(_http_driver.get(admitted.absoluteUrl, headers, admitted.properties))
        }
      }

    case UnitOfWorkOp.HttpPost(path, body, headers, properties) =>
      _with_calltree("uow:http:post") {
        HttpExecutionAdmission.resolveC(uow.executionContext, HttpExecutionMethod.Post, path, properties).flatMap { admitted =>
          Consequence(_http_driver.post(admitted.absoluteUrl, body, headers, admitted.properties))
        }
      }

    case UnitOfWorkOp.HttpPostObserved(path, body, headers, properties) =>
      _with_calltree("uow:http:post-observed") {
        HttpExecutionAdmission.resolveC(uow.executionContext, HttpExecutionMethod.Post, path, properties) match {
          case Consequence.Failure(_) => Consequence.success(UnitOfWorkOp.ObservedHttpPostResult.NotDispatched)
          case Consequence.Success(admitted) =>
            try Consequence.success(UnitOfWorkOp.ObservedHttpPostResult.Response(
              _http_driver.post(admitted.absoluteUrl, body, headers, admitted.properties)))
            catch { case NonFatal(_) => Consequence.success(UnitOfWorkOp.ObservedHttpPostResult.PossiblyDispatched) }
        }
      }

    case UnitOfWorkOp.HttpPostBag(path, body, headers, properties) =>
      _with_calltree("uow:http:post") {
        HttpExecutionAdmission.resolveC(uow.executionContext, HttpExecutionMethod.Post, path, properties).flatMap { admitted =>
          Consequence(_http_driver.postBag(admitted.absoluteUrl, body, headers, admitted.properties))
        }
      }

    case UnitOfWorkOp.HttpPut(path, body, headers, properties) =>
      _with_calltree("uow:http:put") {
        HttpExecutionAdmission.resolveC(uow.executionContext, HttpExecutionMethod.Put, path, properties).flatMap { admitted =>
          Consequence(_http_driver.put(admitted.absoluteUrl, body, headers, admitted.properties))
        }
      }

    case UnitOfWorkOp.HttpPutBag(path, body, headers, properties) =>
      _with_calltree("uow:http:put") {
        HttpExecutionAdmission.resolveC(uow.executionContext, HttpExecutionMethod.Put, path, properties).flatMap { admitted =>
          Consequence(_http_driver.putBag(admitted.absoluteUrl, body, headers, admitted.properties))
        }
      }

    case UnitOfWorkOp.DataStoreLoad(id) =>
      _with_calltree("uow:datastore:load") {
        Consequence.dataStoreUnavailable("DataStore not wired: DataStoreLoad")
      }

    case UnitOfWorkOp.DataStoreSave(id, record) =>
      _with_calltree("uow:datastore:save") {
        Consequence.dataStoreUnavailable("DataStore not wired: DataStoreSave")
      }

    case UnitOfWorkOp.DataStoreDelete(id) =>
      _with_calltree("uow:datastore:delete") {
        Consequence.dataStoreUnavailable("DataStore not wired: DataStoreDelete")
      }

    case UnitOfWorkOp.LocalDataDir(componentname) =>
      _with_calltree("uow:local-data:dir", Map("component" -> componentname)) {
        _local_data_dir(componentname)
      }

    case UnitOfWorkOp.EmbeddedDataStoreOpen(componentname, name, path) =>
      _with_calltree(
        "uow:embedded-datastore:open",
        Map("component" -> componentname, "name" -> name)
      ) {
        _embedded_datastore(componentname, name, path)
      }

    case UnitOfWorkOp.EmbeddedDataStoreRead(store, statement) =>
      _with_calltree(
        "uow:embedded-datastore:read",
        Map("component" -> store.componentName, "name" -> store.name)
      ) {
        EmbeddedDataStoreRunner.read(store, statement)
      }

    case UnitOfWorkOp.EmbeddedDataStoreUpdate(store, statement) =>
      _with_calltree(
        "uow:embedded-datastore:update",
        Map("component" -> store.componentName, "name" -> store.name)
      ) {
        EmbeddedDataStoreRunner.update(store, statement)
      }

    case UnitOfWorkOp.EmbeddedDataStoreMigrate(store, statements) =>
      _with_calltree(
        "uow:embedded-datastore:migrate",
        Map(
          "component"  -> store.componentName,
          "name"       -> store.name,
          "statements" -> statements.size.toString
        )
      ) {
        EmbeddedDataStoreRunner.migrate(store, statements)
      }

    case m: (UnitOfWorkOp.EntityStoreCreateOutcome[t] @unchecked) =>
      _with_calltree("uow:entitystore:create-outcome") {
        _authorize(m.authorization).flatMap { _ =>
          for {
            collection <- Consequence(m.tc.collection(m.entity))
            _ <- if (collection == null) Consequence.argumentMissing("collection") else Consequence.unit
            expectedid <- Consequence(m.tc.id(m.entity))
            _ <- if (expectedid == null) Consequence.argumentMissing("id")
              else if (expectedid.exists(_ == null)) Consequence.argumentInvalid("id", "nonnull identity", "null identity")
              else if (expectedid.exists(_.collection == null)) Consequence.argumentMissing("id.collection")
              else expectedid match {
                case Some(id) if id.collection != collection => EntityPersistent._collection_mismatch(id.collection, collection)
                case _ => Consequence.unit
              }
            binding <- uow.executionContext.entitySpace.entityOption(collection)
              .flatMap(_.descriptor.revisionBinding).filter(binding => binding != null && binding.representation != null) match {
                case Some(binding) => Consequence.success(binding)
                case None => Consequence.operationInvalid("entity-revision-representation", Vector(
                  org.goldenport.observation.Descriptor.Facet.Policy("entity.revision.representation"),
                  org.goldenport.observation.Descriptor.Facet.Expected("embedded-or-detached"),
                  org.goldenport.observation.Descriptor.Facet.Actual("unmanaged")))
              }
            created <- _entity_store_space.create(UnitOfWorkOp.EntityStoreCreate(m.entity, m.tc, m.options, m.authorization))
            outcome <- EntityCreateMutationOutcome._from_created_c(collection, expectedid, created, binding) { () =>
              _view_space_invalidate_all()
              _entity_space_evict(created.id)
              _entity_space_put_persisted_record(created.id, created.record, capturecoherence = true)
            }
          } yield outcome
        }
      }

    case m: (UnitOfWorkOp.EntityStoreCreate[t] @unchecked) =>
      _with_calltree("uow:entitystore:create") {
        _authorize(m.authorization).flatMap(_ =>
          _entity_store_space.create(m).flatMap { r =>
            _entity_space_put_persisted_record(r.id, r.record).map { _ =>
              _view_space_invalidate_all()
              r
            }
          }
        )
      }

    case m: (UnitOfWorkOp.EntityStoreClaimOrLoad[c, p] @unchecked) =>
      _with_calltree("uow:entitystore:claim-or-load") {
        _authorize(m.createAuthorization).flatMap { _ =>
          _entity_store_space.claimOrLoad(m).flatMap {
            case claimed: org.goldenport.cncf.entity.EntityStore.EntityClaimResult.Claimed[
                  c
                ] @unchecked =>
              _entity_space_put_persisted_record(
                claimed.id,
                claimed.created.record
              ).map { _ =>
                _view_space_invalidate_all()
                claimed
              }
            case loaded: org.goldenport.cncf.entity.EntityStore.EntityClaimResult.Loaded[
                  p
                ] @unchecked =>
              val loadrecord =
                () => Consequence.success(Some(m.persisted.authorizationRecord(loaded.entity)))
              _authorize(m.loadAuthorization, Some(loadrecord)).map(_ => loaded)
          }
        }
      }

    case m: (UnitOfWorkOp.EntityStoreUpsert[t] @unchecked) =>
      val id = m.id
      val admitted = m.copy(id = id)
      val result = _with_calltree("uow:entitystore:upsert-versioned") {
        _entity_store_space.upsertVersioned(admitted) { existing =>
          existing match {
            case Some(record) =>
              val loadrecord =
                () => Consequence.success(Some(record))
              _authorize(admitted.updateAuthorization, Some(loadrecord))
            case None =>
              _authorize(admitted.createAuthorization)
          }
        }.flatMap { created =>
          _entity_space_put_persisted_record(created.id, created.record).map { _ =>
            _view_space_invalidate_all()
            created
          }
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreLoad[t] @unchecked) =>
      val op = m
      _with_calltree(
        "uow:entityspace:load",
        _entity_calltree_attributes(op.id, "entity-space", realio = !_working_set_enabled)
      ) {
        if (EntityPersistent._mapped_owner_enabled(op.tc, op.id.collection))
          _entity_store_space._load_with_mapped_owner(op,
            row => _authorize(op.authorization, Some(() => Consequence.success(row))))
        else _authorize(op.authorization, Some(() => _load_record(op.id))).flatMap { _ =>
          val loaded =
            if (
              _working_set_enabled &&
              op.useEntitySpace &&
              _entity_space_persistent_matches(op.id.collection, op.tc)
            )
              _entity_space_load(op)
            else
              _entity_store_space.load(op)
          loaded.map(_.filter(entity =>
            org.goldenport.cncf.entity.EntityAccessScopePolicy.visibilityRecordVisible(
              op.id.collection,
              op.tc.toRecord(entity),
              op.visibilityScope
            )
          ))
        }
      }

    case m: (UnitOfWorkOp.EntityStoreLoadDirect[t] @unchecked) =>
      val id = m.id
      _with_calltree(
        "uow:entitystore:load:direct",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        _entity_store_space.load(UnitOfWorkOp.EntityStoreLoad(id, m.tc))
      }

    case m: (UnitOfWorkOp.EntityStoreLoadSnapshot[t] @unchecked) =>
      val id = m.id
      _with_calltree(
        "uow:entitystore:load-snapshot",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        val loaded =
          if (EntityPersistent._mapped_owner_enabled(m.tc, id.collection))
            _entity_store_space._load_snapshot(id, m.tc,
              Some(row => _authorize(m.authorization, Some(() => Consequence.success(row)))))
          else _authorize(m.authorization, Some(() => _load_record(id))).flatMap { _ =>
            _entity_store_space.loadSnapshot(id, m.tc)
          }
        loaded.map { result =>
          result.foreach(snapshot => _entity_space_put(snapshot.entity, m.tc))
          result
        }
      }

    case m: (UnitOfWorkOp.EntityStoreLoadDetached[t] @unchecked) =>
      val id = m.id
      _with_calltree(
        "uow:entitystore:load-detached",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        val loaded =
          if (EntityPersistent._mapped_owner_enabled(m.tc, id.collection))
            _entity_store_space._load_detached(id, m.tc,
              Some(row => _authorize(m.authorization, Some(() => Consequence.success(row)))))
          else _authorize(m.authorization, Some(() => _load_record(id))).flatMap { _ =>
            _entity_store_space.loadDetached(id, m.tc)
          }
        loaded.map { result =>
          result.foreach(carrier => _entity_space_put(carrier.entity, m.tc))
          result
        }
      }

    case m: (UnitOfWorkOp.EntityStoreSave[t] @unchecked) =>
      val id = m.tc.id(m.entity)
      _with_calltree(
        "uow:entitystore:save-versioned",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        val loadrecord = () =>
          _load_record(id).map { existing =>
            Some(
              existing
                .map(record => EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record))
                .getOrElse(m.tc.authorizationRecord(m.entity))
            )
          }
        val result =
          if (_transition_validation_hook ne TransitionValidationHook.noop)
            for {
              current <- _load_record(id)
              currentloadrecord = () =>
                Consequence.success(
                  Some(
                    current
                      .map(record => EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record))
                      .getOrElse(m.tc.authorizationRecord(m.entity))
                  )
                )
              _ <- _authorize(m.authorization, Some(currentloadrecord))
              _ <- current match {
                case Some(record) =>
                  _transition_validation_hook.beforeSave[t](
                    m.entity,
                    m.tc,
                    record,
                    m.tc.toStoreRecord(m.entity)
                  )
                case None =>
                  _transition_validation_hook.beforeSave[t](m.entity, m.tc)
              }
              snapshot <- _entity_store_space.save(m)
            } yield {
              _entity_space_evict(id)
              _entity_space_put(snapshot.entity, m.tc)
              _view_space_invalidate_all()
              snapshot
            }
          else
            _authorize(m.authorization, Some(loadrecord)).flatMap(_ =>
              _transition_validation_hook
                .beforeSave[t](m.entity, m.tc)
                .flatMap(_ => _entity_store_space.save(m))
                .map { snapshot =>
                  _entity_space_evict(id)
                  _entity_space_put(snapshot.entity, m.tc)
                  _view_space_invalidate_all()
                  snapshot
                }
            )
        _reconcile_versioned_failure(id, result)
      }

    case m: (UnitOfWorkOp.EntityStoreSaveDetached[t] @unchecked) =>
      val id = m.tc.id(m.entity)
      _with_calltree(
        "uow:entitystore:save-detached",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        val loadrecord = () =>
          _load_record(id).map { existing =>
            Some(
              existing
                .map(record => EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record))
                .getOrElse(m.tc.authorizationRecord(m.entity))
            )
          }
        val result =
          if (_transition_validation_hook ne TransitionValidationHook.noop)
            for {
              current <- _load_record(id)
              currentloadrecord = () =>
                Consequence.success(
                  Some(
                    current
                      .map(record => EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record))
                      .getOrElse(m.tc.authorizationRecord(m.entity))
                  )
                )
              _ <- _authorize(m.authorization, Some(currentloadrecord))
              _ <- current match {
                case Some(record) =>
                  _transition_validation_hook.beforeSave[t](
                    m.entity,
                    m.tc,
                    record,
                    m.tc.toStoreRecord(m.entity)
                  )
                case None =>
                  _transition_validation_hook.beforeSave[t](m.entity, m.tc)
              }
              carrier <- _entity_store_space.saveDetached(m)
            } yield {
              _entity_space_evict(id)
              _entity_space_put(carrier.entity, m.tc)
              _view_space_invalidate_all()
              carrier
            }
          else
            _authorize(m.authorization, Some(loadrecord)).flatMap(_ =>
              _transition_validation_hook
                .beforeSave[t](m.entity, m.tc)
                .flatMap(_ => _entity_store_space.saveDetached(m))
                .map { carrier =>
                  _entity_space_evict(id)
                  _entity_space_put(carrier.entity, m.tc)
                  _view_space_invalidate_all()
                  carrier
                }
            )
        _reconcile_versioned_failure(id, result)
      }

    case m: (UnitOfWorkOp.EntityStoreSaveSnapshotOutcome[t] @unchecked) =>
      Consequence(m.tc.id(m.entity)).flatMap { id =>
        val result = _with_calltree("uow:entitystore:save-snapshot-outcome",
          _entity_calltree_attributes(id, "entity-store", realio = true)) {
          _authorize_and_validate_versioned_save_capture(id, m.entity, m.tc,
            _rebind_capture_authorization(id, m.authorization)).flatMap { _ =>
            _entity_store_space._save_snapshot_outcome_c(m.entity, m.tc, m.expectedrevision, m.executionpolicy)
          }.flatMap { outcome =>
            _capture_versioned_outcome_c(id, outcome) { snapshot =>
              _entity_space_put(snapshot.entity, m.tc)
              Consequence.unit
            }
          }
        }
        _reconcile_versioned_failure(id, result)
      }

    case m: (UnitOfWorkOp.EntityStoreSaveDetachedOutcome[t] @unchecked) =>
      Consequence(m.tc.id(m.entity)).flatMap { id =>
        val result = _with_calltree("uow:entitystore:save-detached-outcome",
          _entity_calltree_attributes(id, "entity-store", realio = true)) {
          _authorize_and_validate_versioned_save_capture(id, m.entity, m.tc,
            _rebind_capture_authorization(id, m.authorization)).flatMap { _ =>
            _entity_store_space._save_detached_outcome_c(m.entity, m.tc, m.expectedrevision, m.executionpolicy)
          }.flatMap { outcome =>
            _capture_versioned_outcome_c(id, outcome) { carrier =>
              _entity_space_put(carrier.entity, m.tc)
              Consequence.unit
            }
          }
        }
        _reconcile_versioned_failure(id, result)
      }

    case m: (UnitOfWorkOp.EntityStoreSaveManaged[t] @unchecked) =>
      val id = m.tc.id(m.entity)
      _with_calltree(
        "uow:entitystore:save-managed",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        val loadrecord = () =>
          _load_record(id).map { existing =>
            Some(
              existing
                .map(record => EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record))
                .getOrElse(m.tc.authorizationRecord(m.entity))
            )
          }
        val result =
          if (_transition_validation_hook ne TransitionValidationHook.noop)
            for {
              current <- _load_record(id)
              currentloadrecord = () =>
                Consequence.success(
                  Some(
                    current
                      .map(record => EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record))
                      .getOrElse(m.tc.authorizationRecord(m.entity))
                  )
                )
              _ <- _authorize(m.authorization, Some(currentloadrecord))
              _ <- current match {
                case Some(record) =>
                  _transition_validation_hook.beforeSave[t](
                    m.entity,
                    m.tc,
                    record,
                    m.tc.toStoreRecord(m.entity)
                  )
                case None =>
                  _transition_validation_hook.beforeSave[t](m.entity, m.tc)
              }
              saved <- _entity_store_space.saveManaged(
                m.entity,
                m.tc,
                m.executionPolicy
              )
            } yield {
              _entity_space_evict(id)
              _entity_space_put(saved, m.tc)
              _view_space_invalidate_all()
              saved
            }
          else
            _authorize(m.authorization, Some(loadrecord)).flatMap(_ =>
              _transition_validation_hook
                .beforeSave[t](m.entity, m.tc)
                .flatMap(_ =>
                  _entity_store_space.saveManaged(
                    m.entity,
                    m.tc,
                    m.executionPolicy
                  )
                )
                .map { saved =>
                  _entity_space_evict(id)
                  _entity_space_put(saved, m.tc)
                  _view_space_invalidate_all()
                  saved
                }
            )
        _reconcile_versioned_failure(id, result)
      }

    case m: (UnitOfWorkOp.EntityStoreSaveUnversioned[t] @unchecked) =>
      _with_calltree("uow:entitystore:save-unversioned") {
        _authorize_unversioned(m.authorization, m.purpose).flatMap { _ =>
          _entity_store_space.saveUnversioned(m).map { result =>
            _entity_space_evict(m.tc.id(m.entity))
            _view_space_invalidate_all()
            result
          }
        }
      }

    case m: (UnitOfWorkOp.EntityStoreUpsertUnversioned[t] @unchecked) =>
      val id = m.id
      val op = m.copy(id = id)
      _with_calltree("uow:entitystore:upsert-unversioned") {
        _authorize_unversioned_pair(
          op.createAuthorization,
          op.updateAuthorization,
          op.purpose
        ).flatMap { _ =>
        _entity_store_space.upsert(op)(
            authorize = _ => Consequence.unit,
          onsaved = { result =>
            _entity_space_put_persisted_record(
              result.id,
              result.record
            ).map { _ =>
              _view_space_invalidate_all()
              ()
            }
          }
        )
      }
      }

    case m: (UnitOfWorkOp.EntityStoreUpdate[t] @unchecked) =>
      val id = m.tc.id(m.entity)
      val result = _with_calltree(
        "uow:entitystore:update-versioned",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        for {
          current <- _load_record(id)
          loadrecord = () =>
            Consequence.success(
              Some(
                current
                  .map(record => EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record))
                  .getOrElse(m.tc.authorizationRecord(m.entity))
              )
            )
          _ <- _authorize(m.authorization, Some(loadrecord))
          _ <- current match {
            case Some(record) =>
              _transition_validation_hook.beforeUpdate[t](
                m.entity,
                m.tc,
                record,
                m.tc.toStoreRecord(m.entity)
              )
            case None =>
              _transition_validation_hook.beforeUpdate[t](m.entity, m.tc)
          }
          r <- _entity_store_space.update(m)
        } yield {
          _entity_space_evict(id)
          _entity_space_put(r.entity, m.tc)
          _view_space_invalidate_all()
          r
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreUpdateDetached[t] @unchecked) =>
      val id = m.tc.id(m.entity)
      val result = _with_calltree(
        "uow:entitystore:update-detached",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        for {
          current <- _load_record(id)
          loadrecord = () =>
            Consequence.success(
              Some(
                current
                  .map(record =>
                    EntityPersistent._authorization_record_from_provider(m.tc, m.entity, record)
                  )
                  .getOrElse(m.tc.authorizationRecord(m.entity))
              )
            )
          _ <- _authorize(m.authorization, Some(loadrecord))
          pendingeventscheckpoint = uow.pendingEventsCheckpoint
          _ <- current match {
            case Some(record) =>
              _transition_validation_hook.beforeUpdate[t](
                m.entity,
                m.tc,
                record,
                m.tc.toStoreRecord(m.entity)
              )
            case None =>
              _transition_validation_hook.beforeUpdate[t](m.entity, m.tc)
          }
          carrier <- _restore_pending_events_on_persistence_failure(
            pendingeventscheckpoint
          )(
            _entity_store_space.updateDetached(m)
          )
        } yield {
          _entity_space_evict(id)
          _entity_space_put(carrier.entity, m.tc)
          _view_space_invalidate_all()
          carrier
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreUpdateById[t] @unchecked) =>
      val id = m.id
      val op = m.copy(id = id)
      val result = _with_calltree(
        "uow:entitystore:update:patch",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        for {
          managedbase <- _authorize_and_validate_patch(
            op.id,
            op.patch,
            op.tc,
            op.authorization
          )
          mutation <-
            _entity_store_space.updateByIdManagedAuthoritative(
              op,
              managedbase
            )
          _ = _entity_space_evict(op.id)
          _ <- _entity_space_put_persisted_record(
            op.id,
            Some(mutation.authoritativeRecord)
          ).recoverWith(EntityConcurrencyMetadata.committedProjectionFailure)
        } yield {
          _view_space_invalidate_all()
          mutation.record
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreUpdateByIdObserved[t] @unchecked) =>
      val id = m.id
      val op = m.copy(id = id)
      val result = _with_calltree(
        "uow:entitystore:update-observed:patch",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        for {
          _ <- _authorize_and_validate_patch(
            op.id,
            op.patch,
            op.tc,
            op.authorization
          )
          snapshot <- _entity_store_space.updateByIdObserved(op)
          _ = _entity_space_evict(op.id)
          _ <- _entity_space_put_persisted_record(op.id, Some(snapshot.record))
        } yield {
          _view_space_invalidate_all()
          snapshot
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreUpdateByIdDetached[t] @unchecked) =>
      val id = m.id
      val op = m.copy(id = id)
      val result = _with_calltree(
        "uow:entitystore:update-by-id-detached",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        for {
          _ <- _authorize_and_validate_patch(
            op.id,
            op.patch,
            op.tc,
            op.authorization
          )
          carrier <- _entity_store_space.updateByIdDetached(op)
          _ = _entity_space_evict(op.id)
          _ <- _entity_space_put_domain_record(op.id, Some(carrier.entity))
        } yield {
          _view_space_invalidate_all()
          carrier
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreUpdateRecordSnapshotOutcome[p] @unchecked) =>
      val id = m.id
      val result = _with_calltree("uow:entitystore:update-record-snapshot-outcome",
        _entity_calltree_attributes(id, "entity-store", realio = true)) {
        _authorize_and_validate_patch(id, m.patch, m.tc,
          _rebind_capture_authorization(id, m.authorization)).flatMap { _ =>
          _entity_store_space._update_record_snapshot_outcome_c(id, m.patch, m.tc, m.expectedrevision, m.executionpolicy)
        }.flatMap { outcome =>
          _capture_versioned_outcome_c(id, outcome) { snapshot =>
            _entity_space_put_persisted_record(id, Some(snapshot.record), capturecoherence = true)
          }
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreUpdateRecordDetachedOutcome[p] @unchecked) =>
      val id = m.id
      val result = _with_calltree("uow:entitystore:update-record-detached-outcome",
        _entity_calltree_attributes(id, "entity-store", realio = true)) {
        _authorize_and_validate_patch(id, m.patch, m.tc,
          _rebind_capture_authorization(id, m.authorization)).flatMap { _ =>
          _entity_store_space._update_record_detached_outcome_c(id, m.patch, m.tc, m.expectedrevision, m.executionpolicy)
        }.flatMap { outcome =>
          _capture_versioned_outcome_c(id, outcome) { carrier =>
            _entity_space_put_domain_record(id, Some(carrier.entity), capturecoherence = true)
          }
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: (UnitOfWorkOp.EntityStoreConditionalTransition[r, p, s] @unchecked) =>
      val rootid = m.request.rootId
      val successorintent = m.request.successor match {
        case create: EntitySuccessorIntent.Create[c, s] @unchecked =>
          create
        case bind: EntitySuccessorIntent.Bind[s] @unchecked =>
          new EntitySuccessorIntent.Bind(
            bind.id,
            bind.persisted
          )
      }
      val result = _with_calltree(
        "uow:entitystore:conditional-transition",
        _entity_calltree_attributes(
          rootid,
          "entity-store",
          realio = true
        )
      ) {
        for {
          request <- EntityConditionalTransition.create(
            rootid,
            m.request.expectation,
            m.request.rootPatch,
            successorintent
          )(using m.request.patchPersistent)
          currentoption <- _load_record(rootid)
          current <- Consequence.successOrEntityNotFound(currentoption)(rootid)
          _ <- _authorize(
            m.rootReadAuthorization,
            Some(() => Consequence.success(Some(current)))
          )
          _ <- _authorize(
            m.rootUpdateAuthorization,
            Some(() => Consequence.success(Some(current)))
          )
          bound <- _conditional_successor_evidence(
            successorintent,
            m.successorAuthorization
          )
          changes =
            Update.toChangesRecord(
              request.patchPersistent.toStoreRecord(request.rootPatch)
            )
          proposed = _overlay_record(current, changes)
          _ <- _transition_validation_hook.beforeUpdateById[p](
            rootid,
            request.rootPatch,
            request.patchPersistent,
            current,
            proposed
          )
          execution <- _entity_store_space.conditionalTransition(
            EntityConditionalTransitionCommand(
              request,
              m.componentOwner,
              current,
              bound
            )
          )
          response <- execution match {
            case transitioned: EntityConditionalTransitionExecutionResult.Transitioned[r, s] @unchecked =>
              _entity_space_evict(rootid)
              _entity_space_evict(
                successorintent.persisted.id(
                  transitioned.result.successor.entity
                )
              )
              _entity_space_put(
                transitioned.result.root.entity,
                request.rootPersistent
              )
              _entity_space_put(
                transitioned.result.successor.entity,
                successorintent.persisted
              )
              _view_space_invalidate_all()
              Consequence.success(transitioned.result)
            case notmatched: EntityConditionalTransitionExecutionResult.NotMatched[r] @unchecked =>
              _entity_space_evict(rootid)
              _authorize(
                m.rootReadAuthorization,
                Some(() => Consequence.success(Some(notmatched.rootRecord)))
              ).map { _ =>
                _entity_space_put(
                  notmatched.result.existing.entity,
                  request.rootPersistent
                )
                notmatched.result
              }
          }
        } yield response
      }
      val reconciled = _reconcile_conditional_transition_failure(
        rootid,
        successorintent,
        result
      )
      EntityConditionalTransitionObservation.observe(
        EntityConditionalTransitionObservation.context(
          _component_option.flatMap(_.coreOption.map(_.name)),
          rootid,
          successorintent,
          reconciled
        ),
        reconciled
      )(using uow.executionContext)

    case m: (UnitOfWorkOp.EntityStoreUpdateUnversioned[t] @unchecked) =>
      _with_calltree("uow:entitystore:update-unversioned") {
        _authorize_unversioned(m.authorization, m.purpose).flatMap { _ =>
          _entity_store_space.updateUnversioned(m).map { result =>
            _entity_space_evict(m.tc.id(m.entity))
            _view_space_invalidate_all()
            result
          }
        }
      }

    case m: (UnitOfWorkOp.EntityStoreUpdateByIdUnversioned[t] @unchecked) =>
      val id = m.id
      val op = m.copy(id = id)
      _with_calltree("uow:entitystore:update-unversioned:patch") {
        _authorize_unversioned(m.authorization, m.purpose).flatMap { _ =>
          _entity_store_space.updateByIdUnversioned(op).map { result =>
            _entity_space_evict(id)
            _view_space_invalidate_all()
            result
          }
        }
      }

    case m: UnitOfWorkOp.EntityStoreDeleteObservedOutcome =>
      val id = m.id
      val authorization = m.authorization.map(_.copy(
        targetId = Some(id),
        collectionName = Some(id.collection.name),
        accessKind = "delete"
      ))
      val op = UnitOfWorkOp.EntityStoreDeleteObserved(id, m.expectedrevision, authorization)
      val result = _with_calltree(
        "uow:entitystore:delete-observed-outcome",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        _authorize(authorization, Some(() => _load_record(id))).flatMap { _ =>
          _entity_store_space.deleteObserved(op).flatMap { deleted =>
            EntityDeleteMutationOutcome._from_deleted_c(id, m.expectedrevision, deleted) { () =>
              _view_space_invalidate_all()
              _entity_space_evict(id)
              Consequence.unit
            }
          }
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: UnitOfWorkOp.EntityStoreDeleteObserved =>
      val id = m.id
      val authorization = m.authorization.map(_.copy(
        targetId = Some(id),
        collectionName = Some(id.collection.name),
        accessKind = "delete"
      ))
      val op = m.copy(authorization = authorization)
      val result = _with_calltree(
        "uow:entitystore:delete-observed",
        _entity_calltree_attributes(id, "entity-store", realio = true)
      ) {
        _authorize(authorization, Some(() => _load_record(id))).flatMap { _ =>
          _entity_store_space.deleteObserved(op).map { deleted =>
            _entity_space_evict(id)
            _view_space_invalidate_all()
            deleted
          }
        }
      }
      _reconcile_versioned_failure(id, result)

    case m: UnitOfWorkOp.EntityStoreDelete =>
      _with_calltree("uow:entitystore:delete") {
        val id = m.id
        val op = m.copy(id = id)
        _authorize(op.authorization, Some(() => _load_record(op.id))).flatMap(_ =>
          _entity_store_space.delete(op).map { r =>
            _entity_space_evict(op.id)
            _view_space_invalidate_all()
            r
          }
        )
      }

    case m: UnitOfWorkOp.EntityStoreRestore =>
      _with_calltree("uow:entitystore:restore") {
        val id = m.id
        val op = m.copy(id = id)
        _authorize(op.authorization, Some(() => _load_record(op.id))).flatMap(_ =>
          _entity_store_space.restore(op).map { result =>
            _entity_space_evict(op.id)
            _view_space_invalidate_all()
            result
          }
        )
      }

    case m: UnitOfWorkOp.EntityStoreDeleteHard =>
      _with_calltree("uow:entitystore:delete:hard") {
        val id = m.id
        val op = m.copy(id = id)
        _entity_store_space.deleteHard(op).map { r =>
          _entity_space_evict(op.id)
          _view_space_invalidate_all()
          r
        }
      }

    case m: (UnitOfWorkOp.EntityStoreSearch[t] @unchecked) =>
      val op: UnitOfWorkOp.EntityStoreSearch[t] = m
      _with_calltree(
        "uow:entityspace:search",
        _entity_search_calltree_attributes(op.query, "entity-space", realio = !_working_set_enabled)
      ) {
        _authorize(op.authorization).flatMap { _ =>
          if (_working_set_enabled)
            _entity_space_search(op)
          else
            _entity_store_space._search_authorized(op)
        }
      }

    case m: (UnitOfWorkOp.EntityStoreSearchDirect[t] @unchecked) =>
      val op: UnitOfWorkOp.EntityStoreSearch[t] =
        UnitOfWorkOp.EntityStoreSearch(m.query, m.tc, m.authorization)
      _with_calltree(
        "uow:entitystore:search:direct",
        _entity_search_calltree_attributes(op.query, "entity-store", realio = true)
      ) {
        _authorize(op.authorization).flatMap { _ =>
          _entity_store_space._search_authorized(op)
        }
      }

    case m: (UnitOfWorkOp.EntityStoreSearchInternal[t] @unchecked) =>
      val op: UnitOfWorkOp.EntityStoreSearchInternal[t] = m
      _with_calltree(
        "uow:entitystore:search:internal",
        _entity_search_calltree_attributes(op.query, "entity-store", realio = true)
      ) {
        _entity_store_space.searchInternal(op)
      }

    case m: (UnitOfWorkOp.EntityStoreUniqueValueExists[t] @unchecked) =>
      val op: UnitOfWorkOp.EntityStoreUniqueValueExists[t] =
        m
      _with_calltree("uow:entitystore:unique-value-exists") {
        _entity_space_unique_value_exists(op).flatMap {
          case true => Consequence.success(true)
          case false => _entity_store_space.uniqueValueExists(op)
        }
      }

    case m: (UnitOfWorkOp.EntityStoreResolveIdentity[t] @unchecked) =>
      val op: UnitOfWorkOp.EntityStoreResolveIdentity[t] =
        m
      _with_calltree("uow:entitystore:resolve-identity") {
        _entity_space_resolve_identity(op).flatMap {
          case Some(id) =>
            Consequence.success(Some(id))
          case None =>
            _entity_store_space
              .resolveIdentity(op)
              .map(identity)
        }
      }

    case UnitOfWorkOp.BlobNormalizeInlineImages(content) =>
      _with_calltree("uow:blob:inline-image:normalize") {
        _component_required.flatMap { component =>
          BlobInlineImageWorkflow(component).normalize(content)
        }
      }

    case UnitOfWorkOp.BlobAttachInlineImages(source, occurrences) =>
      _with_calltree("uow:blob:inline-image:attach") {
        _component_required.flatMap { component =>
          BlobInlineImageWorkflow(component).attachInlineImages(source, occurrences).map { result =>
            _view_space_invalidate_all()
            result
          }
        }
      }

    case UnitOfWorkOp.ContentNormalizeReferences(content) =>
      _with_calltree("uow:content:references:normalize") {
        _component_required.flatMap { component =>
          ContentReferenceWorkflow(component).normalize(content)
        }
      }

    case UnitOfWorkOp.ContentAttachReferences(source, references) =>
      _with_calltree("uow:content:references:attach") {
        _component_required.flatMap { component =>
          ContentReferenceWorkflow(component).attachReferences(source, references).map { result =>
            _view_space_invalidate_all()
            result
          }
        }
      }

    case UnitOfWorkOp.ContentValidateReferences(references) =>
      _with_calltree("uow:content:references:validate") {
        _component_required.flatMap { component =>
          ContentReferenceWorkflow(component).validateInlineReferences(references)
        }
      }

    case UnitOfWorkOp.ContentSyncInlineReferences(source, references) =>
      _with_calltree("uow:content:references:sync-inline") {
        _component_required.flatMap { component =>
          ContentReferenceWorkflow(component).syncInlineReferences(source, references).map {
            result =>
            _view_space_invalidate_all()
            result
          }
        }
      }

    case UnitOfWorkOp.ContentRenderHtml(content) =>
      _with_calltree("uow:content:render:html") {
        _component_required.flatMap { component =>
          ContentRenderWorkflow(component).renderHtml(content)
        }
      }

    case UnitOfWorkOp.ShellCommandExec(_) =>
      _with_calltree("uow:shell:exec") {
        ProcessExternalEffectPolicy.rejectOrdinaryShellC
      }

    case UnitOfWorkOp.ProcessDialogue(execution, protocol) =>
      if (execution.definition._scala_tool_metadata.nonEmpty || execution.definition._packaged_scala_tool)
        Consequence.operationIllegal("process_dialogue", "Scala tools require their typed UoW operation")
      else SbtExecutionAdmission.validateGenericExecutionC(execution).flatMap(_ =>
        GitExecutionAdmission.validateGenericExecutionC(execution)).flatMap(_ =>
        ValidationCheckExecutionAdmission.validateGenericExecutionC(execution)).flatMap(_ =>
        ProcessExternalEffectPolicy.validateGenericDefinitionC(execution.definition)).flatMap { _ =>
        _execute_process_dialogue_c(execution, (channel, _) => protocol(channel))
      }

    case UnitOfWorkOp.ProcessExec(execution) if execution.definition._packaged_scala_tool =>
      ProcessExecutionAdmission.revalidatePackagedScalaToolC(uow.executionContext.cncfCore.scope, execution)
        .flatMap { admitted =>
          _with_process_execution_calltree(admitted) {
            _execute_process_c(admitted)
          }
        }

    case UnitOfWorkOp.ProcessExec(execution) if execution.definition._scala_tool_metadata.nonEmpty =>
      Consequence.operationIllegal("process_exec", "Scala tools require their typed UoW operation")

    case UnitOfWorkOp.ProcessExec(execution) =>
      SbtExecutionAdmission.validateGenericExecutionC(execution).flatMap(_ =>
        GitExecutionAdmission.validateGenericExecutionC(execution)).flatMap(_ =>
        ValidationCheckExecutionAdmission.validateGenericExecutionC(execution)).flatMap(_ =>
        ProcessExternalEffectPolicy.validateGenericDefinitionC(execution.definition)).flatMap { _ =>
        _with_process_execution_calltree(execution) {
          _execute_process_c(execution)
        }
      }

    case UnitOfWorkOp.FileReadObserved(target, path, policy) =>
      _with_calltree("uow:file:read-observed") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.readObservedC(uow.executionContext, target, path, policy)
      }

    case UnitOfWorkOp.FileSeparateRoots(source, destination) =>
      _with_calltree("uow:file:separate-roots") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.separateRootsC(uow.executionContext, source, destination)
      }

    case UnitOfWorkOp.FileReadSnapshot(target, selection, limits) =>
      _with_calltree("uow:file:read-snapshot") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.readSnapshotC(uow.executionContext, target, selection, limits)
      }

    case UnitOfWorkOp.SessionCandidatePrepare(source, parent, alias, session, candidate) =>
      _with_calltree("uow:workspace:prepare-session-candidate") {
        org.goldenport.cncf.workspace.SessionCandidateWorkspace.prepareC(uow.executionContext, source, parent, alias, session, candidate)
      }

    case UnitOfWorkOp.FileDelete(target, path) =>
      _with_calltree("uow:file:delete") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.deleteC(uow.executionContext, target, path)
      }

    case UnitOfWorkOp.FilePrepareDirectory(target, path) =>
      _with_calltree("uow:file:prepare-directory") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.prepareDirectoryC(uow.executionContext, target, path)
      }

    case UnitOfWorkOp.FileWriteBytes(target, path, bytes, representation) =>
      _with_calltree("uow:file:write-bytes") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.writeBytesC(uow.executionContext, target, path, bytes, representation)
      }

    case UnitOfWorkOp.FileReadBytes(target, path, representation) =>
      _with_calltree("uow:file:read-bytes") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.readBytesC(uow.executionContext, target, path, representation)
      }

    case UnitOfWorkOp.FileReadText(target, path) =>
      _with_calltree("uow:file:read-text") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.readTextC(uow.executionContext, target, path)
      }

    case UnitOfWorkOp.FileWriteText(target, path, text, mode) =>
      _with_calltree("uow:file:write-text") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.writeTextC(uow.executionContext, target, path, text, mode)
      }

    case UnitOfWorkOp.FileReadBytesWithPolicy(target, path, representation, policy) =>
      _with_calltree("uow:file:read-bytes") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.readBytesC(uow.executionContext, target, path, representation, policy)
      }

    case UnitOfWorkOp.FileReadTextWithPolicy(target, path, policy) =>
      _with_calltree("uow:file:read-text") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.readTextC(uow.executionContext, target, path, policy)
      }

    case UnitOfWorkOp.FileWriteBytesWithPolicy(target, path, bytes, representation, policy) =>
      _with_calltree("uow:file:write-bytes") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.writeBytesC(uow.executionContext, target, path, bytes, representation, policy)
      }

    case UnitOfWorkOp.FileWriteTextWithPolicy(target, path, text, mode, policy) =>
      _with_calltree("uow:file:write-text") {
        org.goldenport.cncf.workspace.WorkspaceFileExecution.writeTextC(uow.executionContext, target, path, text, mode, policy)
      }

    case UnitOfWorkOp.ValidationCheckExec(target, operation) =>
      _with_calltree("uow:validation-check:execute") {
        ValidationCheckExecutionAdmission.resolveC(uow.executionContext, target, operation).flatMap { execution =>
          _with_process_execution_calltree(execution) {
            _execute_process_c(execution)
          }.map(result => ValidationCheckExecutionAdmission.decode(target, operation, execution, result))
        }
      }

    case UnitOfWorkOp.ValidationCheckExecAttempt(target, operation) =>
      _with_calltree("uow:validation-check:attempt") {
        ValidationCheckExecutionAdmission.resolveC(uow.executionContext, target, operation) match {
          case Consequence.Failure(conclusion) =>
            Consequence.success[ValidationCheckExecutionAttempt](ValidationCheckExecutionAttempt.AdmissionRejected(target, operation, conclusion))
          case Consequence.Success(execution) =>
            _with_process_execution_calltree(execution) {
              _execute_process_c(execution)
            }.map[ValidationCheckExecutionAttempt](result =>
              ValidationCheckExecutionAttempt.Observed(ValidationCheckExecutionAdmission.decode(target, operation, execution, result))
            ).recoverWith(conclusion =>
              Consequence.success[ValidationCheckExecutionAttempt](ValidationCheckExecutionAttempt.Uncertain(target, operation, conclusion)))
        }
      }

    case UnitOfWorkOp.SbtExec(target, operation) =>
      _with_calltree("uow:sbt:execute") {
        SbtExecutionAdmission.resolveC(uow.executionContext, target, operation).flatMap { execution =>
          _with_process_execution_calltree(execution) {
            _execute_process_c(execution, sbtadmission = target.testScope == org.goldenport.cncf.processexecution.SbtTestScope.Admission)
          }.map(result => SbtExecutionAdmission.decode(target, operation, execution, result))
        }
      }

    case UnitOfWorkOp.ScalaToolRestore(receipt) =>
      _with_calltree("uow:scala-tool:restore") { ScalaToolEffects.restoreC(uow.executionContext, receipt) }

    case UnitOfWorkOp.ScalaToolBind(target) =>
      _with_calltree("uow:scala-tool:bind") { ScalaToolWorkspaceSnapshot.bindC(uow.executionContext, target) }

    case UnitOfWorkOp.ScalaToolBindCompilerEvidence(target, evidence, process) =>
      _with_calltree("uow:scala-tool:bind-compiler-evidence") {
        ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(uow.executionContext, target, evidence, process).flatMap { reference =>
          if (evidence.outputScope.isEmpty) Consequence.success(reference)
          else for {
            execution <- SbtCompilerResourceAudit.prepareC(uow.executionContext, evidence)
            native <- _with_process_execution_calltree(execution) { _execute_process_c(execution) }
            paths <- SbtCompilerResourceAudit.readC(evidence, execution, native)
            confirmed <- ScalaToolWorkspaceSnapshot.confirmCompilerResourcesC(reference, paths, native)
          } yield confirmed
        }
      }

    case UnitOfWorkOp.MetalsPrepare(target) =>
      _with_calltree("uow:metals:prepare") {
        _prepare_metals_c(target, application = None)
      }

    case UnitOfWorkOp.ScalaToolExec(_, ScalaToolOperation.MetalsPrepare) =>
      Consequence.operationIllegal("scala_tool", "Use the dedicated Metals preparation operation")

    case UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsPrepare) =>
      Consequence.success(ScalaToolExecutionAttempt.AdmissionRejected(target, ScalaToolOperation.MetalsPrepare,
        Conclusion.from(new IllegalArgumentException("Use the dedicated Metals preparation operation"))))

    case UnitOfWorkOp.ScalaToolExec(target, operation) =>
      _with_calltree("uow:scala-tool:execute") {
        ScalaToolExecutionAdmission.resolveC(uow.executionContext, target, operation)
          .flatMap(_execute_scala_tool_c(target, operation, _))
      }

    case UnitOfWorkOp.ScalaToolExecAttempt(target, operation) =>
      _with_calltree("uow:scala-tool:attempt") {
        ScalaToolExecutionAdmission.resolveC(uow.executionContext, target, operation) match {
          case Consequence.Failure(conclusion) =>
            Consequence.success[ScalaToolExecutionAttempt](ScalaToolExecutionAttempt.AdmissionRejected(target, operation, conclusion))
          case Consequence.Success(execution) =>
            val attempt = if (operation.usesDirectWorkspace)
              org.goldenport.cncf.processexecution.ScalaToolApplication.executeAttemptC(
                target, operation, execution, _execute_scala_tool_command_c, _verify_metals_setup_c)
            else _execute_scala_tool_c(target, operation, execution)
              .map[ScalaToolExecutionAttempt](ScalaToolExecutionAttempt.Observed(_))
            attempt.recoverWith(conclusion => Consequence.success[ScalaToolExecutionAttempt](ScalaToolExecutionAttempt.Uncertain(target, operation, conclusion)))
        }
      }

    case UnitOfWorkOp.FlutterExec(target, operation) =>
      _with_calltree("uow:flutter:execute") {
        FlutterExecutionAdmission.resolveC(uow.executionContext, target, operation).flatMap { execution =>
          _execute_flutter_c(target, operation, execution)
        }
      }

    case UnitOfWorkOp.FlutterExecAttempt(target, operation) =>
      _with_calltree("uow:flutter:attempt") {
        FlutterExecutionAdmission.resolveC(uow.executionContext, target, operation) match {
          case Consequence.Failure(conclusion) =>
            Consequence.success[FlutterExecutionAttempt](FlutterExecutionAttempt.AdmissionRejected(target, operation, conclusion))
          case Consequence.Success(execution) =>
            _execute_flutter_c(target, operation, execution)
              .map[FlutterExecutionAttempt](FlutterExecutionAttempt.Observed(_))
              .recoverWith(conclusion => Consequence.success[FlutterExecutionAttempt](FlutterExecutionAttempt.Uncertain(target, operation, conclusion)))
        }
      }

    case UnitOfWorkOp.SbtExecAttempt(target, operation) =>
      _with_calltree("uow:sbt:attempt") {
        SbtExecutionAdmission.resolveC(uow.executionContext, target, operation) match {
          case Consequence.Failure(conclusion) =>
            Consequence.success[SbtExecutionAttempt](SbtExecutionAttempt.AdmissionRejected(target, operation, conclusion))
          case Consequence.Success(execution) =>
            _with_process_execution_calltree(execution) {
              _execute_process_c(execution, sbtadmission = target.testScope == org.goldenport.cncf.processexecution.SbtTestScope.Admission)
            }.map[SbtExecutionAttempt](result =>
              SbtExecutionAttempt.Observed(SbtExecutionAdmission.decode(target, operation, execution, result))
            ).recoverWith(conclusion =>
              Consequence.success[SbtExecutionAttempt](SbtExecutionAttempt.Uncertain(target, operation, conclusion)))
        }
      }

    case UnitOfWorkOp.SbtExecDurableAttempt(target, operation, executionid, candidate, callercontext, codec) =>
      Consequence.success(_sbt_durable_attempt(target, operation, executionid, candidate, callercontext, codec))

    case UnitOfWorkOp.ProcessCompletionSave(executionid, result, callercontext, codec) =>
      _with_calltree("uow:process:completion-save") {
        for {
          store <- _completion_store_c
          owner <- ProcessExecutionCompletionStore.ownerC(uow.executionContext)
          state <- store.saveC(owner, executionid, result, callercontext, codec)
        } yield state
      }

    case UnitOfWorkOp.ProcessCompletionLookup(executionid, codec) =>
      _with_calltree("uow:process:completion-lookup") {
        _completion_store_c.flatMap { store =>
          ProcessExecutionCompletionStore.ownerC(uow.executionContext).flatMap(store.lookupC(_, executionid, codec))
        }
      }

    case UnitOfWorkOp.SbtCompletionLookup(executionid, codec) =>
      _with_calltree("uow:sbt:completion-lookup") {
        _completion_store_c.flatMap { store =>
          ProcessExecutionCompletionStore.ownerC(uow.executionContext).flatMap(store.sbtLookupC(_, executionid, codec))
        }
      }

    case UnitOfWorkOp.ProcessOutputRead(reference, offset, length) =>
      _with_calltree("uow:process:output-read") {
        _completion_store_c.flatMap { store =>
          ProcessExecutionCompletionStore.ownerC(uow.executionContext).flatMap(store.readRangeC(_, reference, offset, length))
        }
      }

    case UnitOfWorkOp.ProcessOutputReadById(executionid, stream, offset, length) =>
      _with_calltree("uow:process:output-read") {
        _completion_store_c.flatMap { store =>
          ProcessExecutionCompletionStore.ownerC(uow.executionContext)
            .flatMap(store.readRangeC(_, executionid, stream, offset, length))
        }
      }

    case UnitOfWorkOp.GitExec(target, operation) =>
      _with_calltree("uow:git:execute") {
        org.goldenport.cncf.processexecution.GitSelectedCommitExecution.executeC(
          uow.executionContext, target, operation, execution =>
          _with_process_execution_calltree(execution) {
            _execute_process_c(execution)
          })
      }
  }

  private def _invoke_state_machine_provider_c(
    request: ProviderExecutionRequest,
    provider: StateMachineProvider
  ): Consequence[ActionExecution] =
    _with_state_machine_provider_guard_c(request, provider) {
      provider match {
        case programprovider: StateMachineProgramProvider =>
          val result =
            try
              programprovider.program(request).value.foldMap(_step).flatMap(identity)
            catch {
              case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
            }
          result.flatMap(_admit_state_machine_provider_result_c(request, _))
        case directprovider: StateMachineDeterministicProvider =>
          val result =
            try Consequence.success(directprovider.execute(request))
            catch {
              case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
            }
          result.flatMap(_admit_state_machine_provider_result_c(request, _))
        case _ =>
          Consequence.stateConflict(
            "State-machine direct Provider must declare deterministic execution"
          )
      }
    }

  private def _evaluate_state_machine_provided_api_c(
    request: StateMachineProvidedApiRequest,
    dispatcher: StateMachineProvidedApiDispatcher
  ): Consequence[ActionExecution] =
    dispatcher.resolveC(request).flatMap { program =>
      val active = _state_machine_provided_api_call_stack.value
      if (active.contains(request))
        Consequence.stateConflict("StateMachine Provided API invocation cycle detected")
      else if (active.size >= 64)
        Consequence.stateConflict("StateMachine Provided API invocation nesting exceeds 64 active calls")
      else
        _state_machine_provided_api_call_stack.withValue(request :: active) {
          try program.program(request).value.foldMap(_step).flatMap(identity)
          catch {
            case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
          }
        }
    }

  private def _with_state_machine_provider_guard_c(
    request: ProviderExecutionRequest,
    provider: StateMachineProvider
  )(
    body: => Consequence[ActionExecution]
  ): Consequence[ActionExecution] = {
    val invocationkey =
      (
        request,
        provider.identity
      )
    val activecalls = _state_machine_provider_call_stack.value
    if (activecalls.contains(invocationkey))
      Consequence.stateConflict(
        s"State-machine Provider invocation cycle detected for ${request.requiredOperation.identity} and ${provider.identity}"
      )
    else if (activecalls.size >= _state_machine_provider_maximum_depth)
      Consequence.stateConflict(
        s"State-machine Provider invocation nesting exceeds ${_state_machine_provider_maximum_depth} active calls"
      )
    else
      _state_machine_provider_call_stack.withValue(invocationkey :: activecalls)(body)
  }

  // private def _http_driver_(): HttpDriver =
  //   uow.http_driver.getOrElse {
  //     throw new IllegalStateException("http driver not configured")
  //   }

  private def _http_driver: HttpDriver = uow.httpDriver

  private def _transition_validation_hook: TransitionValidationHook =
    uow.executionContext.runtime.transitionValidationHook

  private def _data_store_space: DataStoreSpace = uow.executionContext.dataStoreSpace

  private def _entity_store_space: EntityStoreSpace = uow.executionContext.entityStoreSpace

  private def _local_data_dir(
    componentname: String
  ): Consequence[Path] =
    try {
      val normalized = _normalized_local_data_component(componentname)
      val path = _configured_path(Vector(
        s"cncf.local-data.$normalized.dir",
        s"textus.local-data.$normalized.dir"
      )).getOrElse {
        val root = _configured_path(Vector(
          "cncf.local-data.root",
          "textus.local-data.root"
        )).getOrElse(Paths.get(System.getProperty("user.home"), ".cncf"))
        root.resolve(normalized)
      }.toAbsolutePath.normalize
      Files.createDirectories(path)
      Consequence.success(path)
    } catch {
      case e: Throwable => Consequence.Failure(Conclusion.from(e))
    }

  private def _embedded_datastore(
    componentname: String,
    name: String,
    path: Option[Path]
  ): Consequence[EmbeddedDataStore] =
    _local_data_dir(componentname).map { dir =>
      val normalizedcomponent = _normalized_local_data_component(componentname)
      val normalizedname = _normalized_embedded_datastore_name(name)
      val effectivepath =
        path
          .orElse(_configured_path(Vector(
            s"cncf.local-data.$normalizedcomponent.$normalizedname.path",
            s"textus.local-data.$normalizedcomponent.$normalizedname.path"
          )))
          .getOrElse(dir.resolve(s"$normalizedname.db"))
          .toAbsolutePath
          .normalize
      EmbeddedDataStore(normalizedcomponent, normalizedname, effectivepath)
    }

  private def _configured_path(
    keys: Vector[String]
  ): Option[Path] =
    keys.iterator.flatMap(_configuration_string).map(Paths.get(_)).find(_.toString.nonEmpty)

  private def _configuration_string(
    key: String
  ): Option[String] =
    _component_option
      .flatMap(_.subsystem)
      .flatMap(s => ConfigurationAccess.getString(s.configuration, key))
      .orElse(
        uow.executionContext.runtime.resolvedParameters.get(key)
          .flatMap(parameter => _configuration_value_string(parameter.value))
      )

  private def _configuration_value_string(
    value: ConfigurationValue
  ): Option[String] =
    value match {
      case ConfigurationValue.StringValue(v) => Option(v).map(_.trim).filter(_.nonEmpty)
      case ConfigurationValue.NumberValue(v) => Some(v.toString)
      case ConfigurationValue.BooleanValue(v) => Some(v.toString)
      case _ => None
    }

  private def _normalized_local_data_component(
    value: String
  ): String = {
    val normalized = value.trim.toLowerCase(java.util.Locale.ROOT).map {
      case c if c.isLetterOrDigit || c == '-' || c == '_' => c
      case _ => '-'
    }.mkString.replaceAll("-+", "-").stripPrefix("-").stripSuffix("-")
    if (normalized.nonEmpty) normalized else "default"
  }

  private def _normalized_embedded_datastore_name(
    value: String
  ): String = {
    val normalized = value.trim.toLowerCase(java.util.Locale.ROOT).map {
      case c if c.isLetterOrDigit || c == '-' || c == '_' => c
      case _ => '-'
    }.mkString.replaceAll("-+", "-").stripPrefix("-").stripSuffix("-")
    if (normalized.nonEmpty) normalized else "main"
  }

  private def _validate_entity_collection_resolution[A](
    op: UnitOfWorkOp[A]
  ): Consequence[Unit] =
    _component_option match {
      case Some(component) =>
        _entity_collection_ids(op).foldLeft(Consequence.unit) {
          case (result, collectionid) =>
            result.flatMap { _ =>
              component.entitySpace
                .canonicalCollectionIdC(collectionid)
                .map(_ => ())
                .recoverWith { conclusion =>
                  if (_is_entity_not_found(conclusion))
                    Consequence.unit
                  else
                    Consequence.Failure(conclusion)
                }
            }
        }
      case None =>
        Consequence.unit
    }

  private def _entity_collection_ids[A](
    op: UnitOfWorkOp[A]
  ): Vector[EntityCollectionId] =
    op match {
      case m: UnitOfWorkOp.EntityStoreLoad[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreLoadSnapshot[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreLoadDetached[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreLoadDirect[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreUpsertUnversioned[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreUpsert[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreUpdateById[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreUpdateByIdObserved[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreUpdateByIdDetached[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreUpdateRecordSnapshotOutcome[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreUpdateRecordDetachedOutcome[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreConditionalTransition[?, ?, ?] =>
        val successorids =
          m.request.successor match {
            case bind: EntitySuccessorIntent.Bind[?] =>
              Vector(bind.id.collection)
            case _: EntitySuccessorIntent.Create[?, ?] =>
              Vector.empty
          }
        m.request.rootId.collection +: successorids
      case m: UnitOfWorkOp.EntityStoreUpdateByIdUnversioned[?] =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreDelete =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreDeleteObserved =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreDeleteObservedOutcome =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreRestore =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreDeleteHard =>
        Vector(m.id.collection)
      case m: UnitOfWorkOp.EntityStoreSearch[?] =>
        Vector(m.query.collection)
      case m: UnitOfWorkOp.EntityStoreSearchDirect[?] =>
        Vector(m.query.collection)
      case m: UnitOfWorkOp.EntityStoreSearchInternal[?] =>
        Vector(m.query.collection)
      case m: UnitOfWorkOp.EntityStoreUniqueValueExists[?] =>
        m.collection +: m.excludeId.map(_.collection).toVector
      case m: UnitOfWorkOp.EntityStoreResolveIdentity[?] =>
        Vector(m.collection)
      case _ =>
        Vector.empty
    }

  private def _entity_space_load[T](
    op: UnitOfWorkOp.EntityStoreLoad[T]
  ): Consequence[Option[T]] = {
    _component_option
      .flatMap { component =>
        component.entitySpace.entityOption(op.id.collection).map(
          _.asInstanceOf[org.goldenport.cncf.entity.runtime.EntityCollection[T]]
        )
      } match {
      case Some(collection) =>
        collection.resolveScoped(op.id) match {
          case Consequence.Success(entity) =>
            Consequence.success(Some(entity))
          case Consequence.Failure(conclusion) if _is_entity_not_found(conclusion) =>
            _entity_store_space.load(op).map { loaded =>
              loaded.foreach(_entity_space_put_loaded(collection, _))
              loaded
            }
          case Consequence.Failure(conclusion) =>
            Consequence.Failure(conclusion)
        }
      case None =>
        _entity_store_space.load(op)
    }
  }

  private def _entity_space_search[T](
    op: UnitOfWorkOp.EntityStoreSearch[T]
  ): Consequence[SearchResult[T]] = {
    _component_option
      .flatMap { component =>
        component.entitySpace.entityOption(op.query.collection).map(
          _.asInstanceOf[org.goldenport.cncf.entity.runtime.EntityCollection[T]]
        )
      } match {
      case Some(collection) =>
        if (
          op.query.scope == EntitySearchScope.WorkingSet && !collection.hasEffectiveWorkingSetPolicy
        ) {
          _emit_entity_search_fallback(op.query.collection.name)
          return _entity_store_space._search_authorized(op)
        }
        if (collection.shouldFallbackToStoreForWorkingSet(op.query)) {
          _emit_entity_search_fallback(op.query.collection.name)
          if (collection.workingSetStatus.isInitializing)
            _emit_working_set_loading_fallback(
              op.query.collection.name,
              collection.workingSetStatus.state.label
            )
          return _entity_store_space._search_authorized(op)
        }
        collection.search(op.query).flatMap { result =>
          if (
            result.data.nonEmpty || collection.storage.storeRealm.values
              .nonEmpty || collection.storage.memoryRealm.exists(_.values.nonEmpty)
          )
            _filter_search_result(op, result)
          else
            _entity_store_space._search_authorized(op).map { visible =>
              visible.data.foreach(_entity_space_put_loaded(collection, _))
              visible
            }
        }
      case None =>
        _entity_store_space._search_authorized(op)
    }
  }

  private def _entity_space_unique_value_exists[T](
    op: UnitOfWorkOp.EntityStoreUniqueValueExists[T]
  ): Consequence[Boolean] =
    Consequence.success(
      _component_option.exists { component =>
        component.entitySpace.uniqueValueExists[T](
          op.collection,
          op.fieldName,
          op.value,
          op.excludeId,
          op.scope,
          op.includeEntityIdEntropy
        )
      }
    )

  private def _entity_space_resolve_identity[T](
    op: UnitOfWorkOp.EntityStoreResolveIdentity[T]
  ): Consequence[Option[EntityId]] =
    Consequence.success(
      _component_option.flatMap { component =>
        component.entitySpace.resolveIdentity[T](
          op.collection,
          op.value,
          op.fieldNames,
          op.includeEntityIdEntropy,
          op.scope
        )
      }
    )

  private def _working_set_enabled: Boolean =
    uow.executionContext.framework.workingSetEnabled &&
      !org.goldenport.cncf.context.GlobalRuntimeContext.current.exists { global =>
        global.runtimeMode == org.goldenport.cncf.cli.RunMode.Command ||
          global.runtimeMode == org.goldenport.cncf.cli.RunMode.Client
      }

  private def _entity_space_put_loaded[T](
    collection: org.goldenport.cncf.entity.runtime.EntityCollection[T],
    entity: T
  ): Unit =
    try
      collection.putScoped(entity)(using uow.executionContext)
    catch {
      case e: IllegalStateException
          if e.getMessage != null && e.getMessage.contains(
            "Entity must implement EntityPersistable"
          ) =>
        ()
    }

  private def _emit_working_set_loading_fallback(
    entityname: String,
    state: String
  ): Unit =
    EntityAccessMetricsRegistry.shared.record(
      "entity.search.fallback.working-set-loading",
      Record.dataAuto(
        "entity" -> entityname,
        "source" -> "entity-store",
        "outcome" -> "fallback",
        "reason" -> "working-set-loading",
        "workingSetState" -> state
      )
    )

  private def _emit_entity_search_fallback(
    entityname: String
  ): Unit =
    EntityAccessMetricsRegistry.shared.record(
      "entity.search.fallback.entity-store",
      Record.dataAuto(
        "entity" -> entityname,
        "source" -> "entity-store",
        "outcome" -> "fallback"
      )
    )

  private def _entity_space_evict(
    id: EntityId
  ): Unit = {
    val entityspace =
      _component_option
        .map(_.entitySpace)
        .getOrElse(uow.executionContext.entitySpace)
    entityspace
      .entityOption(id.collection)
      .map(
        _.asInstanceOf[org.goldenport.cncf.entity.runtime.EntityCollection[Any]]
      )
      .foreach(_.evict(id))
  }

  private def _entity_space_put[T](
    entity: T,
    tc: org.goldenport.cncf.entity.EntityPersistent[T]
  ): Unit = {
    val id = tc.id(entity)
    _component_option
      .flatMap { component =>
        component.entitySpace.entityOption(id.collection).map(
          _.asInstanceOf[org.goldenport.cncf.entity.runtime.EntityCollection[Any]]
        ).filter(collection =>
          collection.descriptor.persistent.asInstanceOf[AnyRef] eq
            tc.asInstanceOf[AnyRef]
        ).map(
          _.asInstanceOf[org.goldenport.cncf.entity.runtime.EntityCollection[T]]
        )
      }
      .foreach(_.putScoped(entity)(using uow.executionContext))
  }

  private def _entity_space_persistent_matches[T](
    collectionid: org.simplemodeling.model.datatype.EntityCollectionId,
    persistent: org.goldenport.cncf.entity.EntityPersistent[T]
  ): Boolean =
    _component_option
      .flatMap(_.entitySpace.entityOption(collectionid))
      .exists(collection =>
        collection.descriptor.persistent.asInstanceOf[AnyRef] eq
          persistent.asInstanceOf[AnyRef]
      )

  private def _entity_space_put_persisted_record(
    id: EntityId,
    record: Option[org.goldenport.record.Record],
    capturecoherence: Boolean = false
  ): Consequence[Unit] =
    _entity_space_put_record(id, record, persistedrecord = true, capturecoherence = capturecoherence)

  private def _entity_space_put_domain_record(
    id: EntityId,
    record: Option[org.goldenport.record.Record],
    capturecoherence: Boolean = false
  ): Consequence[Unit] =
    _entity_space_put_record(id, record, persistedrecord = false, capturecoherence = capturecoherence)

  private def _entity_space_put_record(
    id: EntityId,
    record: Option[org.goldenport.record.Record],
    persistedrecord: Boolean,
    capturecoherence: Boolean = false
  ): Consequence[Unit] = {
    given ExecutionContext = uow.executionContext
    (for {
      r <- record
      collection <- _component_option.flatMap { component =>
        component.entitySpace.entityOption(id.collection).map(
          _.asInstanceOf[org.goldenport.cncf.entity.runtime.EntityCollection[Any]]
        )
      }
      if collection.storage.memoryRealm.isDefined
    } yield {
      val persistent = collection.descriptor.persistent
      val decoded =
        if (persistedrecord)
          collection.descriptor.revisionBinding match {
            case Some(binding) =>
              binding.decodeEntity(r)(
                EntityPersistent._decode_provider_record(
                  persistent,
                  collection.descriptor.collectionId,
                  _
                )
              )
            case None =>
              EntityPersistent._decode_provider_record(
                persistent,
                collection.descriptor.collectionId,
                r
              )
          }
        else
          EntityPersistent._decode_store_record(
            persistent,
            collection.descriptor.collectionId,
            r
          )
      val result = decoded.map(collection.putScoped(_)(using uow.executionContext))
      result match {
        case Consequence.Failure(null) if capturecoherence => result
        case _ => result.recoverWith {
          case c if _is_not_implemented(c) => Consequence.unit
          case c => Consequence.Failure[Unit](c)
        }
      }
    }).getOrElse(Consequence.unit)
  }

  private def _view_space_invalidate_all(): Unit =
    _component_option.foreach(_.viewSpace.invalidateAll())

  private def _authorize(
    authorization: Option[UnitOfWorkAuthorization],
    loadrecord: Option[() => Consequence[Option[org.goldenport.record.Record]]] = None
  ): Consequence[Unit] =
    authorization.fold(Consequence.unit) { a =>
      val loader: EntityId => Consequence[Option[org.goldenport.record.Record]] = id =>
        loadrecord match {
          case Some(f) => f()
          case None => _load_record(id)
        }
      OperationAccessPolicy.authorizeUnitOfWorkDefault(a, loader).flatMap { _ =>
        _component_option
          .flatMap(_.factoryOption)
          .flatMap(_.authorizeUnitOfWork(a, uow))
          .getOrElse(Consequence.unit)
      }
    }

  private def _authorize_unversioned(
      authorization: Option[UnitOfWorkAuthorization],
      purpose: EntityUnversionedMutationPurpose
  ): Consequence[Unit] =
    authorization match {
      case Some(value) if value.accessMode == EntityAccessMode.System =>
        _authorize(Some(value))
      case _ =>
        Consequence.operationInvalid(
          s"Unversioned Entity mutation purpose ${purpose} requires explicit System access"
        )
    }

  private def _authorize_unversioned_pair(
      createauthorization: Option[UnitOfWorkAuthorization],
      updateauthorization: Option[UnitOfWorkAuthorization],
      purpose: EntityUnversionedMutationPurpose
  ): Consequence[Unit] =
    for {
      _ <- _authorize_unversioned(createauthorization, purpose)
      _ <- _authorize_unversioned(updateauthorization, purpose)
    } yield ()

  private def _conditional_successor_evidence[S](
    successor: EntitySuccessorIntent[S],
    authorization: Option[UnitOfWorkAuthorization]
  ): Consequence[Option[EntityBoundSuccessorEvidence]] =
    successor match {
      case _: EntitySuccessorIntent.Create[?, S] =>
        _authorize(authorization).map(_ => None)
      case bind: EntitySuccessorIntent.Bind[S] =>
        for {
          recordoption <- _load_record(bind.id)
          record <-
            Consequence.successOrEntityNotFound(recordoption)(bind.id)
          _ <- _authorize(
            authorization,
            Some(() => Consequence.success(Some(record)))
          )
          binding <- _conditional_revision_binding(bind.id.collection)
          revision <- binding.revision(record)
        } yield Some(EntityBoundSuccessorEvidence(bind.id, revision))
    }

  private def _conditional_revision_binding(
    collection: org.simplemodeling.model.datatype.EntityCollectionId
  ): Consequence[EntityRevisionBinding] =
    uow.executionContext.entitySpace
      .entityOption(collection)
      .flatMap(_.descriptor.revisionBinding)
      .map(Consequence.success)
      .getOrElse(
        Consequence.operationInvalid(
          "entity-revision-representation",
          Vector(
            org.goldenport.observation.Descriptor.Facet.Policy(
              "entity.revision.representation"
            ),
            org.goldenport.observation.Descriptor.Facet.Expected(
              "embedded-or-detached"
            ),
            org.goldenport.observation.Descriptor.Facet.Actual("unmanaged")
          )
        )
      )

  private def _reconcile_conditional_transition_failure[R, P, S](
    rootid: EntityId,
    successor: EntitySuccessorIntent[S],
    result: Consequence[EntityConditionalTransitionResult[R, S]]
  ): Consequence[EntityConditionalTransitionResult[R, S]] = {
    result match {
      case failure: Consequence.Failure[
            EntityConditionalTransitionResult[R, S]
          ] =>
        ConclusionDiagnostics.classify(failure.conclusion).reason match {
          case Some("committed-entity-projection-failure") =>
            _entity_space_evict(rootid)
            successor match {
              case bind: EntitySuccessorIntent.Bind[S] =>
                _entity_space_evict(bind.id)
              case _ =>
                ()
            }
            _view_space_invalidate_all()
          case _ =>
            ()
        }
      case _ =>
        ()
    }
    result
  }

  private def _reconcile_versioned_failure[A](
      id: EntityId,
      result: Consequence[A]
  ): Consequence[A] = {
    result match {
      case failure: Consequence.Failure[A] =>
        ConclusionDiagnostics.classify(failure.conclusion).reason match {
          case Some("stale-entity-revision") =>
            _entity_space_evict(id)
          case Some("committed-entity-projection-failure") =>
            _entity_space_evict(id)
            _view_space_invalidate_all()
          case Some("entity-mutation-target-not-found") =>
            _entity_space_evict(id)
          case _ =>
            ()
        }
      case _ =>
        ()
    }
    result
  }

  private def _restore_pending_events_on_persistence_failure[A](
      checkpoint: Vector[org.goldenport.cncf.event.DomainEvent]
  )(
      persistence: => Consequence[A]
  ): Consequence[A] =
    try {
      persistence match {
        case failure: Consequence.Failure[A] =>
          uow.restorePendingEvents(checkpoint)
          failure
        case result =>
          result
      }
    } catch {
      case e: Throwable =>
        uow.restorePendingEvents(checkpoint)
        throw e
    }

  private def _load_record(
    id: EntityId
  ): Consequence[Option[org.goldenport.record.Record]] =
    (for {
      cid <- uow.executionContext.entityStoreSpace.dataStoreCollection(id)
      dsid <- uow.executionContext.entityStoreSpace.dataStoreEntryId(id)
      ds <- uow.executionContext.dataStoreSpace.dataStore(cid)
      rec <- ds.load(cid, dsid)
    } yield rec).recoverWith {
      case conclusion =>
        if (_is_not_found(conclusion))
          Consequence.success(None)
        else
          Consequence.Failure(conclusion)
    }

  private def _rebind_capture_authorization(
    id: EntityId, authorization: Option[UnitOfWorkAuthorization]
  ): Option[UnitOfWorkAuthorization] =
    authorization.map(_.copy(targetId = Some(id), collectionName = Some(id.collection.name)))

  private def _authorize_and_validate_versioned_save_capture[T](
    id: EntityId, entity: T, persistent: EntityPersistent[T], authorization: Option[UnitOfWorkAuthorization]
  ): Consequence[Unit] = {
    val loadrecord = () => _load_record(id).map { existing =>
      Some(existing.map(record => EntityPersistent._authorization_record_from_provider(persistent, entity, record))
        .getOrElse(persistent.authorizationRecord(entity)))
    }
    if (_transition_validation_hook ne TransitionValidationHook.noop)
      for {
        current <- _load_record(id)
        currentloadrecord = () => Consequence.success(Some(
          current.map(record => EntityPersistent._authorization_record_from_provider(persistent, entity, record))
            .getOrElse(persistent.authorizationRecord(entity))))
        _ <- _authorize(authorization, Some(currentloadrecord))
        _ <- current match {
          case Some(record) => _transition_validation_hook.beforeSave(entity, persistent, record, persistent.toStoreRecord(entity))
          case None => _transition_validation_hook.beforeSave(entity, persistent)
        }
      } yield ()
    else _authorize(authorization, Some(loadrecord))
      .flatMap(_ => _transition_validation_hook.beforeSave(entity, persistent))
  }

  private def _capture_versioned_outcome_c[A](
    id: EntityId, outcome: EntityVersionedMutationOutcome[A]
  )(put: A => Consequence[Unit]): Consequence[EntityVersionedMutationCaptureOutcome[A]] =
    EntityVersionedMutationCaptureOutcome._from_outcome_c(id, outcome) { () =>
      _view_space_invalidate_all()
      _entity_space_evict(id)
      outcome.projection match {
        case Consequence.Success(value) => put(value)
        case Consequence.Failure(_) => Consequence.unit
      }
    }

  private def _authorize_and_validate_patch[P](
    id: EntityId,
    patch: P,
    persistent: EntityPersistentUpdate[P],
    authorization: Option[UnitOfWorkAuthorization]
  ): Consequence[EntityStore.ManagedMutationBase] =
    if (_patch_validation_requires_current(authorization))
      for {
        current <- _load_record(id)
        _ <- _authorize(
          authorization,
          Some(() => Consequence.success(current))
        )
        _ <- current match {
          case Some(record) =>
            val changes =
              Update.toChangesRecord(persistent.toStoreRecord(patch))
            val proposed = _overlay_record(record, changes)
            _transition_validation_hook.beforeUpdateById(
              id,
              patch,
              persistent,
              record,
              proposed
            )
          case None =>
            _transition_validation_hook.beforeUpdateById(
              id,
              patch,
              persistent
            )
        }
      } yield EntityStore.ManagedMutationBase.Resolved(current)
    else
      for {
        _ <- _authorize(authorization)
        _ <- _transition_validation_hook.beforeUpdateById(id, patch, persistent)
      } yield EntityStore.ManagedMutationBase.Unresolved

  private def _patch_validation_requires_current(
    authorization: Option[UnitOfWorkAuthorization]
  ): Boolean =
    authorization.exists(
      _.accessMode == EntityAccessMode.UserPermission
    ) ||
      (_transition_validation_hook ne TransitionValidationHook.noop)

  private def _overlay_record(base: Record, changes: Record): Record =
    changes.fields.foldLeft(base) { (z, field) =>
      z.upsertSingle(field.key, field.value.single)
    }

  private def _is_not_found(conclusion: Conclusion): Boolean = {
    val symptom = conclusion.observation.taxonomy.symptom
    symptom == org.goldenport.observation.Taxonomy.Symptom.NotFound ||
      conclusion.status.webCode.code == 404
  }

  private def _filter_search_result[T](
    op: UnitOfWorkOp.EntityStoreSearch[T],
    result: SearchResult[T]
  ): Consequence[SearchResult[T]] =
    op.authorization.fold(Consequence.success(result)) { auth =>
      OperationAccessPolicy.filterVisibleSearchResult(auth, result, op.tc)
    }

  private def _component_option: Option[Component] = {
    @annotation.tailrec
    def _go_(scope: org.goldenport.cncf.context.ScopeContext): Option[Component] =
      scope match {
        case m: Component.Context => Some(m.component)
        case _ =>
          scope.parent match {
            case Some(p) => _go_(p)
            case None => None
          }
      }
    _go_(uow.executionContext.cncfCore.scope)
  }

  private def _component_required: Consequence[Component] =
    _component_option
      .map(Consequence.success)
      .getOrElse(Consequence.serviceUnavailable(
        "component context is required for blob inline image operations"
      ))

  private def _admit_state_machine_provider_request_c(
    request: ProviderExecutionRequest
  ): Consequence[ProviderExecutionRequest] =
    if (request == null || request.runId == null || request.requiredOperation == null ||
        request.requiredOperation.identity == null || request.context == null || request.executionRequirement == null)
      Consequence.stateConflict("StateMachine Provider request is incomplete")
    else request.executionRequirement match {
      case Some(requirement) if requirement == null =>
        Consequence.stateConflict("StateMachine Provider execution requirement is incomplete")
      case Some(requirement) => requirement.validateC.map(_ => request)
      case None => Consequence.success(request)
    }

  private def _admit_state_machine_provider_result_c(
    request: ProviderExecutionRequest,
    execution: ActionExecution
  ): Consequence[ActionExecution] =
    execution match {
      case ActionExecution.Completed(result)
          if result == null || result.typeReference == null || result.contextReference == null =>
        Consequence.stateConflict("StateMachine Provider completed result is incomplete")
      case ActionExecution.Completed(result)
          if request.requiredOperation.resultType.exists(_ != result.typeReference) =>
        Consequence.stateConflict("StateMachine Provider completed result type is incompatible")
      case ActionExecution.Suspended(continuation)
          if continuation == null || continuation.runId != request.runId ||
            continuation.requiredOperation != request.requiredOperation ||
            continuation.context != request.context =>
        Consequence.stateConflict("StateMachine Provider continuation does not match the request")
      case ActionExecution.Failed(null) | null =>
        Consequence.stateConflict("StateMachine Provider execution outcome is incomplete")
      case valid =>
        Consequence.success(valid)
    }

  private def _is_entity_not_found(
    conclusion: org.goldenport.Conclusion
  ): Boolean = {
    val symptom = conclusion.observation.taxonomy.symptom
    symptom == org.goldenport.observation.Taxonomy.Symptom.NotFound ||
      conclusion.status.webCode.code == 404
  }

  private def _is_not_implemented(
    conclusion: org.goldenport.Conclusion
  ): Boolean =
    conclusion.observation.taxonomy.symptom == org.goldenport.observation.Taxonomy.Symptom.NotImplemented

  private def _calltree_context: CallTreeContext =
    uow.executionContext.observability.callTreeContext

  private def _entity_calltree_attributes(
    id: EntityId,
    layer: String,
    realio: Boolean
  ): Map[String, String] =
    Map(
      "entity" -> id.collection.name,
      "collection_id" -> id.collection.print,
      "id" -> id.value,
      "cache_layer" -> layer,
      "real_io" -> realio.toString,
      "working_set_enabled" -> _working_set_enabled.toString
    )

  private def _entity_search_calltree_attributes(
    query: EntityQuery[?],
    layer: String,
    realio: Boolean
  ): Map[String, String] =
    Map(
      "entity" -> query.collection.name,
      "collection_id" -> query.collection.print,
      "cache_layer" -> layer,
      "real_io" -> realio.toString,
      "working_set_enabled" -> _working_set_enabled.toString,
      "query" -> _calltree_entity_query_json(query)
    )

  private def _calltree_entity_query_json(
    query: EntityQuery[?]
  ): String =
    _truncate_calltree_text(
      RecordEncoder.json(CallTreeValueSummary.recordSummary(
        Record.dataAuto(
      "collection" -> query.collection.name,
      "scope" -> query.scope.toString,
      "visibility_scope" -> query.visibilityScope.map(_.toString),
      "query" -> query.query.toRecord()
        ),
        includeInline = true
      )),
      4000
    )

  private def _truncate_calltree_text(
    value: String,
    limit: Int
  ): String =
    if (value.length <= limit) value else value.take(limit) + "..."

  private def _with_calltree[A](
    label: String,
    attributes: Map[String, String] = Map.empty
  )(body: => Consequence[A]): Consequence[A] = {
    val ctx = _calltree_context
    if (ctx.isEnabled) {
      ctx.enter(
        label,
        attributes ++ Map(
        "calltree_kind" -> "uow"
        )
      )
      try {
        val result = body
        result match {
          case success: Consequence.Success[A] =>
            ctx.leave(
              Map("outcome" -> "success") ++ CallTreeValueSummary.resultAttributes(success.result)
            )
            success
          case failure: Consequence.Failure[A] =>
            ctx.leave(
              Map("outcome" -> "failure") ++
                CallTreeValueSummary.failureAttributes(failure.conclusion)
            )
            failure
        }
      } catch {
        case e: Throwable =>
          ctx.leave(Map(
            "outcome" -> "exception",
            "exception_type" -> e.getClass.getName
          ))
          throw e
      }
    } else {
      body
    }
  }

  private def _with_process_execution_calltree(
    execution: ResolvedProcessExecution
  )(
    body: => Consequence[ProcessExecutionResult]
  ): Consequence[ProcessExecutionResult] = {
    val ctx = _calltree_context
    if (ctx.isEnabled) {
      ctx.enter(
        "uow:process-exec",
        Map(
        "calltree_kind" -> "uow",
        "process.capability" -> execution.request.capability.print,
        "process.program" -> execution.definition.safeProgramIdentity
        )
      )
      try {
        val result = body
        result match {
          case success: Consequence.Success[ProcessExecutionResult] =>
            ctx.leave(
              _process_execution_result_attributes(success.result) + ("outcome" -> "success")
            )
            success
          case failure: Consequence.Failure[ProcessExecutionResult] =>
            ctx.leave(Map(
              "outcome" -> "failure",
              "status" -> failure.conclusion.status.webCode.code.toString
            ))
            failure
        }
      } catch {
        case e: Throwable =>
          ctx.leave()
          throw e
      }
    } else {
      body
    }
  }

  private def _process_execution_result_attributes(
    result: ProcessExecutionResult
  ): Map[String, String] =
    Map(
      "process.termination" -> result.termination.toString,
      "process.elapsed_millis" -> result.elapsedMillis.toString,
      "process.stdout_bytes" -> result.stdout.byteCount.toString,
      "process.stderr_bytes" -> result.stderr.byteCount.toString,
      "process.artifact_count" -> result.artifacts.size.toString,
      "process.program" -> result.safeProgramIdentity
    )

  private def _completion_store_c: Consequence[ProcessExecutionCompletionStore] =
    completionStore.fold(ProcessExecutionCompletionStore.systemC)(Consequence.success(_))

  private def _sbt_durable_attempt[C](
    target: SbtTarget,
    operation: SbtOperation,
    executionid: ProcessExecutionId,
    candidate: String,
    callercontext: Option[C],
    codec: ProcessCompletionContextCodec[C]
  ): SbtDurableExecutionAttempt[C] = {
    var startattempted = false
    val result =
      try _with_calltree("uow:sbt:durable-execution") {
        val context = uow.executionContext
        for {
          store <- _completion_store_c
          owner <- ProcessExecutionCompletionStore.ownerC(context)
          bound <- SbtExecutionAdmission.boundC(context, target, operation)
          provenance <- SbtCompletionEvidence.provenanceC(owner, executionid, candidate, target, operation, bound)
          prepared <- SbtExecutionAdmission.prepareC(context, target, operation, bound)
          limits <- ProcessExecutionCompletionStore.boundLimitsC(prepared.effectiveLimits)
          identity = SbtCompletionTargetIdentity.from(target)
          seal <- store.prepareSealC(provenance, callercontext, codec, Some(identity))
          execution = prepared.copy(effectiveLimits = limits)
          state <- _execute_durable_process_c(execution, () => startattempted = true,
            target.testScope == org.goldenport.cncf.processexecution.SbtTestScope.Admission) { native =>
            val evidence = SbtCompletionEvidence.observe(SbtExecutionAdmission.decode(target, operation, execution, native))
            seal(native, limits.stdoutBytes.get, limits.stderrBytes.get, Some(evidence)).map { process =>
              SbtCompletionState(process, Some(SbtExecutionFacts(identity, operation, evidence)))
            }
          }
        } yield state
      } catch { case NonFatal(e) => Consequence.Failure(Conclusion.from(e)) }
    result match {
      case Consequence.Success(state) => SbtDurableExecutionAttempt.Observed(state)
      case Consequence.Failure(conclusion) if startattempted => SbtDurableExecutionAttempt.Uncertain(executionid, conclusion)
      case Consequence.Failure(conclusion) => SbtDurableExecutionAttempt.PreLaunchRejected(conclusion)
    }
  }

  private def _execute_durable_process_c[C](
    execution: ResolvedProcessExecution,
    beforestart: () => Unit,
    sbtadmission: Boolean
  )(seal: ProcessExecutionResult => Consequence[SbtCompletionState[C]]): Consequence[SbtCompletionState[C]] = {
    var sealedstate = Option.empty[SbtCompletionState[C]]
    _with_process_execution_calltree(execution) {
      _execute_process_c(execution, Some { result =>
        val interrupted = Thread.interrupted()
        try seal(result).map { state =>
          sealedstate = Some(state)
        } finally if (interrupted) Thread.currentThread().interrupt()
      }, beforestart, sbtadmission)
    }.flatMap { _ =>
      sealedstate.map(Consequence.success).getOrElse(
        Consequence.serviceUnavailable("Owned Process Execution did not seal its completion"))
    }
  }

  private def _execute_process_in_workspace_c(
    driver: ProcessExecutionDriver,
    execution: ResolvedProcessExecution,
    workspace: ProcessExecutionWorkArea,
    beforeclose: (ProcessExecutionWorkArea, ProcessExecutionResult) => Unit = (_, _) => (),
    seal: Option[ProcessExecutionResult => Consequence[Unit]] = None,
    beforestart: () => Unit = () => (),
    finish: ProcessExecutionResult => ProcessExecutionResult = identity
  ): Consequence[ProcessExecutionResult] = {
    var registration = Option.empty[UnitOfWorkResourceRegistration]
    try
      for {
        _ <- workspace.materializeInputsC(execution)
        _ <- workspace.prepareOutputsC(execution)
        handle <- {
          beforestart()
          driver match {
            case local: LocalProcessExecutionDriver if seal.nonEmpty => local.startDurableC(execution, workspace)
            case _ => driver.startC(execution, workspace)
          }
        }
        result <- {
        val jobregistration = uow.executionContext.jobContext.cancellationScope.map(
          _.register(handle.cancelC)
        )
          try
          uow.registerResourceC(_process_execution_resource(handle, workspace)).flatMap { value =>
            registration = Some(value)
            handle.awaitC.flatMap { result =>
              // The private event file lives in the work area, so collect it before the durable seal.
              val completed = finish(result)
              seal.fold(Consequence.unit)(_(completed)).flatMap { _ =>
                if (seal.nonEmpty) driver match {
                  case local: LocalProcessExecutionDriver => local.observeDurableSeal(execution, completed)
                  case _ => ()
                }
                try {
                  beforeclose(workspace, completed)
                  workspace.close()
                  value.close()
                  registration = None
                  Consequence.success(completed)
                } catch {
                  case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
                }
              }
            }
          }
          finally
          jobregistration.foreach(_.close())
        }
      } yield result
    finally
      if (registration.isEmpty)
        workspace.close()
    }

  private def _process_execution_resource(
    handle: ProcessExecutionHandle,
    workspace: ProcessExecutionWorkArea
  ): UnitOfWorkResource =
    new UnitOfWorkResource {
      def releaseC(termination: UnitOfWorkTermination): Consequence[Unit] = {
        val _ = termination
        val cancelled = _attempt_cleanup_c(handle.cancelC)
        val awaited = _attempt_cleanup_c(handle.awaitC.map(_ => ()))
        val closed = _attempt_cleanup_c {
          workspace.close()
          Consequence.unit
        }
        _combine_cleanup_c(Vector(cancelled, awaited, closed))
      }
    }

  private def _attempt_cleanup_c(
    cleanup: => Consequence[Unit]
  ): Consequence[Unit] =
    try
      cleanup
    catch {
      case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
    }

  private def _combine_cleanup_c(
    results: Vector[Consequence[Unit]]
  ): Consequence[Unit] = {
    val failures = results.collect { case Consequence.Failure(conclusion) => conclusion }
    failures.reduceOption(_ ++ _).map(Consequence.Failure(_)).getOrElse(Consequence.unit)
  }

  private def _execute_process_c(
    execution: ResolvedProcessExecution,
    seal: Option[ProcessExecutionResult => Consequence[Unit]] = None,
    beforestart: () => Unit = () => (),
    sbtadmission: Boolean = false
  ): Consequence[ProcessExecutionResult] = {
    val startednanos = System.nanoTime()
    var driver = Option.empty[ProcessExecutionDriver]
    val result =
      try
      ProcessExecutionDriver.resolveC(uow.executionContext.cncfCore.scope).flatMap { resolved =>
        driver = Some(resolved)
        ProcessExecutionWorkArea.allocateC(uow.executionContext.cncfCore.scope.workAreaSpace).flatMap { area =>
          org.goldenport.cncf.processexecution.SbtAdmissionEvents.prepareC(execution, area, sbtadmission) match {
            case Consequence.Success((program, finish)) =>
              _execute_process_in_workspace_c(resolved, program, area, seal = seal, beforestart = beforestart,
                finish = finish)
            case Consequence.Failure(conclusion) =>
              area.close()
              Consequence.Failure(conclusion)
          }
        }
      }
      catch {
      case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
    }
    _record_process_execution(execution, driver, result, startednanos)
    result
  }

  private def _execute_process_dialogue_c(execution: ResolvedProcessExecution,
    protocol: (org.goldenport.cncf.processexecution.ProcessExecutionDialogue, ProcessExecutionWorkArea) => Consequence[Unit],
    prepare: ProcessExecutionWorkArea => Consequence[Unit] = _ => Consequence.unit,
    observe: (ProcessExecutionResult, ProcessExecutionWorkArea) => Unit = (_, _) => ()
  ): Consequence[org.goldenport.cncf.processexecution.ProcessExecutionDialogueResult] = {
    import org.goldenport.cncf.processexecution.{ProcessExecutionDialogueDriver, ProcessExecutionDialogueResult}
    val started = System.nanoTime()
    var driver = Option.empty[ProcessExecutionDriver]
    var protocolfailure = Option.empty[Conclusion]
    val process = _with_process_execution_calltree(execution) {
      ProcessExecutionDriver.resolveC(uow.executionContext.cncfCore.scope).flatMap {
        case resolved: ProcessExecutionDialogueDriver =>
          driver = Some(resolved)
          ProcessExecutionWorkArea.allocateC(uow.executionContext.cncfCore.scope.workAreaSpace).flatMap { area =>
            var registration = Option.empty[UnitOfWorkResourceRegistration]
            try for {
              _ <- area.materializeInputsC(execution)
              _ <- area.prepareOutputsC(execution)
              _ <- prepare(area)
              handle <- resolved.startDialogueC(execution, area)
              result <- {
                val jobregistration = uow.executionContext.jobContext.cancellationScope.map(_.register(handle.cancelC))
                try uow.registerResourceC(_process_execution_resource(handle, area)).recoverWith { c =>
                  handle.cancelC; handle.awaitC
                  Consequence.Failure(c)
                }.flatMap { resource =>
                  registration = Some(resource)
                  val channel = new org.goldenport.cncf.processexecution.ProcessExecutionDialogue {
                    def writeC(bytes: Vector[Byte]): Consequence[Unit] = handle.writeC(bytes)
                    def readC(maximumBytes: Int): Consequence[Vector[Byte]] = handle.readC(maximumBytes)
                    def closeInputC: Consequence[Unit] = handle.closeInputC
                  }
                  val observed = try protocol(channel, area) catch { case NonFatal(e) => Consequence.Failure(Conclusion.from(e)) }
                  observed match {
                    case Consequence.Failure(c) => protocolfailure = Some(c); handle.cancelC
                    case _ => ()
                  }
                  handle.closeInputC match {
                    case Consequence.Failure(c) => protocolfailure = Some(protocolfailure.fold(c)(_ ++ c)); handle.cancelC
                    case _ => ()
                  }
                  handle.awaitC.flatMap { native =>
                    try observe(native, area) finally {
                      area.close()
                      resource.close()
                      registration = None
                    }
                    Consequence.success(native)
                  }
                } finally jobregistration.foreach(_.close())
              }
            } yield result
            finally if (registration.isEmpty) area.close()
          }
        case _ => Consequence.serviceUnavailable("Process Execution driver does not support bounded dialogue")
      }
    }
    _record_process_execution(execution, driver, process, started)
    process.map(result => ProcessExecutionDialogueResult(result, protocolfailure))
  }

  private def _verify_metals_setup_c(target: ScalaToolTarget,
    application: ResolvedProcessExecution): Consequence[MetalsPreparationResult] =
    ScalaToolWorkspaceSnapshot.bindC(uow.executionContext, target.workspace.target).flatMap { reference =>
      _prepare_metals_c(MetalsPreparationTarget(reference, target.profile), Some(application))
    }

  private def _prepare_metals_c(target: MetalsPreparationTarget,
    application: Option[ResolvedProcessExecution]): Consequence[MetalsPreparationResult] = for {
    execution <- ScalaToolExecutionAdmission.resolveC(uow.executionContext, target, ScalaToolOperation.MetalsPrepare)
    metadata = execution.definition._scala_tool_metadata.get
    declaration = metadata.declaration
    _ <- if (application.forall(a => MetalsPreparation.sameLauncher(declaration, a.definition._scala_tool_metadata.get.declaration)))
      Consequence.unit else Consequence.configurationInvalid("Metals prepare and apply must use the same provisioned tool and sbt launch")
    root <- metadata.binding.workingDirectoryC
    version <- MetalsPreparation.sbtVersionC(root)
    stamp <- MetalsPreparation.launcherStampC(declaration)
    result <- metadata.metalsTemplates.get(version, stamp) match {
      case Some(files) => MetalsPreparation.installC(target, files, None, application.isEmpty)
      case None =>
        var collected = Option.empty[Consequence[MetalsPreparation.Templates]]
        _execute_process_dialogue_c(execution,
          (channel, area) => MetalsPreparation.dialogueC(area, execution.effectiveLimits, channel),
          area => MetalsPreparation.scratchC(area, version, declaration, execution.effectiveLimits),
          (_, area) => collected = Some(area.collectArtifactsC(execution).flatMap { artifacts =>
            if (artifacts.limitExceeded) Consequence.configurationInvalid("Metals setup exceeded the WorkArea limit")
            else MetalsPreparation.templatesC(area)
          })).flatMap { attempt =>
          val native = attempt.processResult
          val complete = Vector(native.stdout, native.stderr).forall(output => !output.truncated &&
            output.content.size.toLong == output.byteCount)
          if (native.termination != ProcessExecutionTermination.Exited(0) || !complete || attempt.protocolFailure.nonEmpty)
            Consequence.success(MetalsPreparationResult(MetalsPreparationDisposition.Failed,
              "metals-sbt-setup-did-not-complete", Vector.empty, Some(native), attempt.protocolFailure))
          else collected.getOrElse(Consequence.configurationInvalid("Missing Metals setup output")) match {
            case Consequence.Failure(conclusion) =>
              Consequence.success(MetalsPreparationResult(MetalsPreparationDisposition.Failed,
                "metals-sbt-setup-output-unavailable", Vector.empty, Some(native), Some(conclusion)))
            case Consequence.Success(files) =>
              MetalsPreparation.launcherStampC(declaration).flatMap { after =>
                if (after != stamp) Consequence.stateConflict("Provisioned Metals launch changed during setup")
                else {
                  metadata.metalsTemplates.remember(version, stamp, files)
                  MetalsPreparation.installC(target, files, Some(native), application.isEmpty)
                }
              }.recoverWith(c => Consequence.success(MetalsPreparationResult(MetalsPreparationDisposition.Refused,
                "metals-sbt-setup-destination-or-launcher-changed", Vector.empty, Some(native), Some(c))))
          }
        }
    }
  } yield result

  private def _execute_scala_tool_command_c(command: ResolvedProcessExecution,
    protocol: Option[org.goldenport.cncf.processexecution.ProcessExecutionDialogue => Consequence[Unit]]
  ): Consequence[org.goldenport.cncf.processexecution.ProcessExecutionDialogueResult] = protocol match {
    case Some(value) => _execute_process_dialogue_c(command, (channel, _) => value(channel))
    case None => _with_process_execution_calltree(command) { _execute_process_c(command) }
      .map(result => org.goldenport.cncf.processexecution.ProcessExecutionDialogueResult(result, None))
  }

  private def _execute_scala_tool_c(target: ScalaToolTarget, operation: ScalaToolOperation,
    execution: ResolvedProcessExecution): Consequence[ScalaToolExecutionResult] = {
    if (operation.usesDirectWorkspace) return org.goldenport.cncf.processexecution.ScalaToolApplication.executeC(
      target, operation, execution, _execute_scala_tool_command_c, _verify_metals_setup_c)
    val started = System.nanoTime()
    var driver = Option.empty[ProcessExecutionDriver]
    var unchanged = false
    var mirror = Option.empty[java.nio.file.Path]
    var effects = Option.empty[ScalaToolEffectReceipt]
    val process = _with_process_execution_calltree(execution) {
      try ProcessExecutionDriver.resolveC(uow.executionContext.cncfCore.scope).flatMap { resolved =>
        driver = Some(resolved)
        ProcessExecutionWorkArea.allocateC(uow.executionContext.cncfCore.scope.workAreaSpace).flatMap { area =>
          ScalaToolWorkspaceSnapshot.materializeC(execution.definition._scala_tool_metadata.get, area) match {
            case Consequence.Failure(conclusion) => area.close(); Consequence.Failure(conclusion)
            case Consequence.Success(_) =>
              mirror = if (operation.isApplication) execution.definition._scala_tool_metadata.get.binding.workingDirectoryC.toOption else Some(area.root.resolve("project"))
              _execute_process_in_workspace_c(resolved, execution, area, (_, _) => {
                if (operation.isApplication) {
                  effects = Some(ScalaToolEffects.observe(target.asInstanceOf[ScalaToolApplyTarget], operation))
                  unchanged = effects.exists(_.complete)
                } else unchanged = ScalaToolWorkspaceSnapshot.verifyC(target.workspace).isSuccess
              })
          }
        }
      } catch { case NonFatal(e) => Consequence.Failure(Conclusion.from(e)) }
    }
    _record_process_execution(execution, driver, process, started)
    process.map { result =>
      if (result.termination == ProcessExecutionTermination.TerminationUnconfirmed)
        effects = effects.map(e => new ScalaToolEffectReceipt(e.target, e.operation, e.changes, false, e.binding, e.unobservedFiles))
      val observation = ScalaToolWire.observe(target, operation, result, mirror, unchanged)
      val consistent = effects.forall(e => ScalaToolEffects.corresponds(e, observation))
      ScalaToolExecutionResult.withEffects(target, operation, result,
        if (consistent) observation else org.goldenport.cncf.processexecution.ScalaToolObservation(
          org.goldenport.cncf.processexecution.ScalaToolDisposition.Unverified, "tool-result-does-not-match-observed-effect"), effects)
    }
  }

  private def _execute_flutter_c(target: FlutterTarget, operation: FlutterOperation,
    execution: ResolvedProcessExecution): Consequence[FlutterExecutionResult] = {
    val started = System.nanoTime()
    var driver = Option.empty[ProcessExecutionDriver]
    var output: FlutterOutput = FlutterOutput.Unavailable
    val process = _with_process_execution_calltree(execution) { try ProcessExecutionDriver.resolveC(uow.executionContext.cncfCore.scope).flatMap { resolved =>
      driver = Some(resolved)
      ProcessExecutionWorkArea.allocateC(uow.executionContext.cncfCore.scope.workAreaSpace).flatMap { workspace =>
        _execute_process_in_workspace_c(resolved, execution, workspace,
          (area, result) => result.termination match {
            case org.goldenport.cncf.processexecution.ProcessExecutionTermination.Exited(_) =>
              output = FlutterOutputCapture.capture(area, operation, execution.effectiveLimits)
            case _ => ()
          })
      }
    } catch { case NonFatal(e) => Consequence.Failure(Conclusion.from(e)) } }
    _record_process_execution(execution, driver, process, started)
    process.map(result => FlutterExecutionAdmission.observe(execution,
      FlutterExecutionResult(target, operation, result, output)))
  }

  private def _record_process_execution(
    execution: ResolvedProcessExecution,
    driver: Option[ProcessExecutionDriver],
    result: Consequence[ProcessExecutionResult],
    startednanos: Long
  ): Unit = {
    val elapsedmillis = math.max(0L, (System.nanoTime() - startednanos) / 1000000L)
    val driveridentity = driver.map(_.safeIdentity).getOrElse("unresolved")
    result match {
      case success: Consequence.Success[ProcessExecutionResult] =>
        RuntimeDashboardMetrics.recordProcessExecution(
          capability = execution.request.capability.print,
          driver = driveridentity,
          termination = Some(success.result.termination.toString),
          elapsedMillis = Some(elapsedmillis)
        )
      case failure: Consequence.Failure[ProcessExecutionResult] =>
        val diagnostic = ConclusionDiagnostics.classify(failure.conclusion)
        RuntimeDashboardMetrics.recordProcessExecution(
          capability = execution.request.capability.print,
          driver = driveridentity,
          error = true,
          diagnosticKey = Some(diagnostic.diagnosticKey),
          diagnosticRecord = Some(diagnostic.toRecord),
          elapsedMillis = Some(elapsedmillis)
        )
    }
  }
}
