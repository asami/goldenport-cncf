package org.goldenport.cncf.action

import java.nio.file.Path
import java.nio.charset.Charset
import java.time.{Clock, Duration, Instant, ZonedDateTime}
import cats.free.Free
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.processexecution.{MetalsPreparationTarget, MetalsPreparationResult, ScalaToolWorkspaceTarget, ScalaToolWorkspaceReference, ScalaToolTarget, ScalaToolOperation, ScalaToolExecutionResult, ScalaToolExecutionAttempt, ScalaToolBspDiscoveryTarget, MetalsCodeActionsTarget, ScalafixPreviewTarget, ScalafmtPreviewTarget, ScalafmtEffectivePreviewTarget, ScalaToolApplyTarget, ScalaToolEffectReceipt, ScalaToolRestorationResult, SbtCompilerEvidence}
import org.goldenport.ConsequenceT
import org.goldenport.observation.Cause
import org.goldenport.observation.Descriptor
import org.goldenport.id.UniversalId
import org.goldenport.record.Record
import org.goldenport.protocol.Property
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.http.HttpResponse
import org.goldenport.process.{ShellCommand, ShellCommandResult}
import org.goldenport.cncf.context.{
  ExecutionContext,
  ExecutionSchedulerMode,
  GlobalRuntimeContext,
  ScopeContext
}
import org.goldenport.cncf.resource.{
  ResourceContent,
  ResourceReference,
  ResourceTreeLimits,
  ResourceTreeQuery,
  ResourceTreeQueryResult,
  ResourceTreeReference,
  ResourceTreeSnapshot
}
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWork, UnitOfWorkAuthorization}
import org.goldenport.cncf.unitofwork.UnitOfWorkInterpreter
import org.goldenport.cncf.unitofwork.UnitOfWorkOp
import org.goldenport.cncf.embedded.{EmbeddedDataStore, EmbeddedStatement, EmbeddedUpdateResult}
import org.goldenport.cncf.security.{
  AggregateAuthorization,
  EntityAbacCondition,
  EntityAccessMode,
  EntityAccessRelation,
  EntityApplicationDomain,
  EntityAuthorizationProfile,
  EntityOperationKind,
  EntityUsageKind,
  OperationAccessPolicy,
  ServiceOperationModel
}
import org.goldenport.cncf.Program
import org.simplemodeling.model.datatype.{
  EntityCollectionId,
  EntityId,
  EntityRevision
}
import org.goldenport.cncf.datastore.{
  ComponentDataStore,
  DataStore,
  DataStoreComponentOwner
}
import org.goldenport.cncf.entity.{
  EntityConcurrencyPolicy,
  EntityConditionalTransition,
  EntityMutationExecutionPolicy,
  EntityConditionalTransitionResult,
  RevisionPreconditionPolicy,
  EntitySuccessorIntent
}
import org.goldenport.cncf.entity.EntityPersistent
import org.goldenport.cncf.entity.EntityPersistentCreate
import org.goldenport.cncf.entity.EntityPersistentUpdate
import org.goldenport.cncf.entity.EntityRecordSnapshot
import org.goldenport.cncf.entity.EntityRevisionCarrier
import org.goldenport.cncf.entity.EntityRevisionRepresentation
import org.goldenport.cncf.entity.EntitySnapshot
import org.goldenport.cncf.entity.EntityQuery
import org.goldenport.cncf.entity.EntitySearchScope
import org.goldenport.cncf.entity.EntityIdentityScope
import org.goldenport.cncf.entity.EntityVisibilityScope
import org.goldenport.cncf.entity.EntityCreateOptions
import org.goldenport.cncf.entity.CreateResult
import org.goldenport.cncf.entity.EntityStore
import org.goldenport.cncf.entity.SimpleEntityStorageShapePolicy
import org.goldenport.cncf.blob.{
  ContentReferenceAttachResult,
  ContentReferenceContent,
  ContentReferenceNormalizeResult,
  ContentRenderResult,
  InlineImageAttachResult,
  InlineImageContent,
  InlineImageNormalizeResult,
  InlineImageOccurrence
}
import org.goldenport.value.{ContentAttributes, ContentReferenceOccurrence}
import org.goldenport.cncf.directive.Query
import org.goldenport.cncf.directive.SearchResult
import org.goldenport.cncf.entity.aggregate.{
  AggregateEditContext,
  AggregateEditLockScope,
  AggregateEditOwner
}
import org.goldenport.cncf.metrics.EntityAccessMetricsRegistry
import org.goldenport.cncf.cli.RunMode
import org.goldenport.cncf.action.AggregateBehavior
import org.goldenport.cncf.information.InformationSpace
import org.goldenport.cncf.information.entity.Information
import org.goldenport.cncf.information.value.{
  InformationConflict,
  InformationFieldEvent,
  InformationIdentityBinding,
  InformationPublicationStatus,
  InformationResolutionCandidate,
  InformationValidationIssue
}
import org.goldenport.cncf.knowledge.{KnowledgeFrameId, KnowledgeWorkingSetSnapshot}
import org.goldenport.cncf.observability.{
  CallTreeValueSummary,
  ConclusionDiagnostics,
  DslChokepointContext,
  DslChokepointPhase,
  DslChokepointRunner
}
import org.goldenport.configuration.ConfigurationValue
import org.goldenport.configuration.Configuration
import org.goldenport.configuration.ConfigurationTrace
import org.goldenport.configuration.ResolvedConfiguration
import org.goldenport.configuration.source.file.ConfigTextDecoder
import org.goldenport.cncf.config.RuntimeFileConfigLoader
import org.goldenport.cncf.config.{
  ComponentConfigurationAccess,
  ComponentConfigurationKey,
  ComponentConfigurationResolution,
  ComponentConfigurationSources
}
import org.goldenport.cncf.processexecution.{
  GitTarget, GitOperation, GitPurposeRequest, GitPurposeCandidate, GitExecutionResult, GitObjectId, GitPath, GitBranchName, GitSelectionId, GitManagedWorktreeSelection, GitManagedWorktreeObservation, GitManagedWorktreeAttempt, GitManagedWorktreeInstance, GitManagedWorktreeReconnect, GitManagedWorktreeRetirementAttempt, GitIdentifiedManagedWorktreeAttempt,
  GitIgnoreObservation, GitWorktree, GitRemoteTip, GitHistoryCounts, GitCommitMetadata, GitStatusEntry, GitIndexEntry, GitBlobContent, GitDiff, GitIndexCheck, GitTreeChange, GitSelectedTreeEntry,
  ProcessExecutionAdmission,
  ProcessExecutionRequest,
  ProcessExecutionResult,
  HostSourceRead, HostSourceTarget, HostSourcePayload, HostSourceReadResult,
  ResolvedProcessExecution,
  ProcessCompletionContextCodec,
  ProcessCompletionState,
  ProcessExecutionId,
  ProcessExecutionStream,
  ProcessOutputRange,
  ProcessOutputReference,
  SbtCompletionState,
  SbtDurableExecutionAttempt,
  StoredProcessExecutionId,
  SbtExecutionAttempt,
  SbtExecutionResult,
  SbtOperation,
  SbtTarget,
  SbtTestScope
}
import org.goldenport.cncf.processexecution.{ValidationCheckExecutionAttempt, ValidationCheckExecutionResult, ValidationCheckOperation, ValidationCheckTarget}
import org.goldenport.cncf.processexecution.{FlutterAnalyzeTarget, FlutterTestTarget, FlutterBuildTarget, FlutterTarget, FlutterOperation, FlutterExecutionResult, FlutterExecutionAttempt}

/*
 * @since   Sep. 28, 2026
 *  version Oct. 28, 2026
 *  version Nov. 20, 2026
 * @version Dec. 31, 2026
 * @author  ASAMI, Tomoharu
 */
trait BehaviorProcessExecutionPart extends BehaviorFeaturePart { self: Behavior.Core.Holder =>

  protected final def flutter_analyze(target: FlutterAnalyzeTarget): ExecUowM[FlutterExecutionResult] =
    _flutter_exec(target, FlutterOperation.Analyze)
  protected final def flutter_test(target: FlutterTestTarget): ExecUowM[FlutterExecutionResult] =
    _flutter_exec(target, FlutterOperation.Test)
  protected final def flutter_build(target: FlutterBuildTarget): ExecUowM[FlutterExecutionResult] =
    _flutter_exec(target, FlutterOperation.Build)
  protected final def flutter_analyze_attempt(target: FlutterAnalyzeTarget): ExecUowM[FlutterExecutionAttempt] =
    _flutter_attempt(target, FlutterOperation.Analyze)
  protected final def flutter_test_attempt(target: FlutterTestTarget): ExecUowM[FlutterExecutionAttempt] =
    _flutter_attempt(target, FlutterOperation.Test)
  protected final def flutter_build_attempt(target: FlutterBuildTarget): ExecUowM[FlutterExecutionAttempt] =
    _flutter_attempt(target, FlutterOperation.Build)
  private def _flutter_exec(target: FlutterTarget, operation: FlutterOperation): ExecUowM[FlutterExecutionResult] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.FlutterExec(target, operation)))
  private def _flutter_attempt(target: FlutterTarget, operation: FlutterOperation): ExecUowM[FlutterExecutionAttempt] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.FlutterExecAttempt(target, operation)))

  protected final def host_source_read(
    target: HostSourceTarget,
    payload: HostSourcePayload
  ): ExecUowM[HostSourceReadResult] =
    exec_from(HostSourceRead.resolveC(execution_context.cncfCore.scope, target, payload)).flatMap { execution =>
      process_exec(execution).flatMap(result => exec_from(HostSourceRead.decodeC(result)))
    }

  protected final def host_source_read_c(
    target: HostSourceTarget,
    payload: HostSourcePayload
  )(using uow: UnitOfWork): Consequence[HostSourceReadResult] =
    HostSourceRead.resolveC(execution_context.cncfCore.scope, target, payload)
      .flatMap(execution => process_exec_c(execution)).flatMap(HostSourceRead.decodeC)

  protected final def git_branch(target: GitTarget): ExecUowM[GitExecutionResult[String]] =
    _git_exec(target, GitOperation.Branch)

  protected final def git_worktrees(target: GitTarget): ExecUowM[GitExecutionResult[Vector[GitWorktree]]] =
    _git_exec(target, GitOperation.Worktrees)

  protected final def git_create_managed_worktree_c(target: GitTarget, selection: GitManagedWorktreeSelection,
    expected: GitObjectId)(using uow: UnitOfWork): Consequence[GitManagedWorktreeAttempt] =
    Consequence.success(new UnitOfWorkInterpreter(uow).createManagedWorktree(target, selection, expected))

  protected final def git_observe_managed_worktree(target: GitTarget, selection: GitManagedWorktreeSelection,
    expected: GitObjectId): ExecUowM[GitExecutionResult[GitManagedWorktreeObservation]] =
    _git_exec(target, GitOperation.ObserveManagedWorktree(selection, expected))

  protected final def git_create_identified_managed_worktree_c(target: GitTarget, selection: GitManagedWorktreeSelection,
    expected: GitObjectId)(using uow: UnitOfWork): Consequence[GitIdentifiedManagedWorktreeAttempt] =
    Consequence.success(new UnitOfWorkInterpreter(uow).createIdentifiedManagedWorktree(target, selection, expected))

  protected final def git_retire_managed_worktree_c(target: GitTarget, instance: GitManagedWorktreeInstance,
    expected: GitObjectId)(using uow: UnitOfWork): Consequence[GitManagedWorktreeRetirementAttempt] =
    Consequence.success(new UnitOfWorkInterpreter(uow).retireManagedWorktree(target, instance, expected))

  protected final def git_reconnect_managed_worktree(target: GitTarget, instance: GitManagedWorktreeInstance,
    expected: GitObjectId): ExecUowM[GitExecutionResult[GitManagedWorktreeReconnect]] =
    _git_exec(target, GitOperation.ReconnectManagedWorktree(instance, expected))

  protected final def git_root(target: GitTarget): ExecUowM[GitExecutionResult[String]] =
    _git_exec(target, GitOperation.Root)

  protected final def git_remote_tip(target: GitTarget): ExecUowM[GitExecutionResult[GitRemoteTip]] =
    _git_exec(target, GitOperation.RemoteTip)

  protected final def git_head(target: GitTarget): ExecUowM[GitExecutionResult[GitObjectId]] =
    _git_exec(target, GitOperation.Head)

  protected final def git_tree(target: GitTarget): ExecUowM[GitExecutionResult[GitObjectId]] =
    _git_exec(target, GitOperation.Tree)

  protected final def git_status(target: GitTarget): ExecUowM[GitExecutionResult[Vector[GitStatusEntry]]] =
    _git_exec(target, GitOperation.Status)

  protected final def git_shallow(target: GitTarget): ExecUowM[GitExecutionResult[Boolean]] =
    _git_exec(target, GitOperation.Shallow)

  protected final def git_replacements(target: GitTarget): ExecUowM[GitExecutionResult[Vector[GitObjectId]]] =
    _git_exec(target, GitOperation.Replacements)

  protected final def git_merge_head(target: GitTarget): ExecUowM[GitExecutionResult[Option[GitObjectId]]] =
    _git_exec(target, GitOperation.MergeHead)

  protected final def git_tracking_tip(target: GitTarget): ExecUowM[GitExecutionResult[Option[GitObjectId]]] =
    _git_exec(target, GitOperation.TrackingTip)

  protected final def git_relation(target: GitTarget): ExecUowM[GitExecutionResult[GitHistoryCounts]] =
    _git_exec(target, GitOperation.Relation)

  protected final def git_merge_base(target: GitTarget): ExecUowM[GitExecutionResult[Option[GitObjectId]]] =
    _git_exec(target, GitOperation.MergeBase)

  protected final def git_stage_full_state(target: GitTarget): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.StageFullState)

  protected final def git_index_tree(target: GitTarget): ExecUowM[GitExecutionResult[GitObjectId]] =
    _git_exec(target, GitOperation.IndexTree)

  protected final def git_unmerged_index(target: GitTarget): ExecUowM[GitExecutionResult[Vector[GitIndexEntry]]] =
    _git_exec(target, GitOperation.UnmergedIndex)

  protected final def git_fetch(target: GitTarget): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.Fetch)

  protected final def git_fast_forward(target: GitTarget, tip: GitObjectId): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.FastForward(tip))

  protected final def git_pending_merge(target: GitTarget, tip: GitObjectId): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.PendingMerge(tip))

  protected final def git_commit_pending(target: GitTarget): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.CommitPending)

  protected final def git_push(target: GitTarget, tip: GitObjectId, branch: GitBranchName): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.Push(tip, branch))

  protected final def git_create_checkpoint(target: GitTarget, tree: GitObjectId, parent: GitObjectId): ExecUowM[GitExecutionResult[GitObjectId]] =
    _git_exec(target, GitOperation.CreateCheckpoint(tree, parent))

  protected final def git_install_checkpoint(target: GitTarget, commit: GitObjectId, parent: GitObjectId): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.InstallCheckpoint(commit, parent))

  protected final def git_commit_metadata(target: GitTarget, commit: GitObjectId): ExecUowM[GitExecutionResult[GitCommitMetadata]] =
    _git_exec(target, GitOperation.CommitMetadata(commit))

  protected final def git_blob_content(target: GitTarget, blob: GitObjectId): ExecUowM[GitExecutionResult[GitBlobContent]] =
    _git_exec(target, GitOperation.BlobContent(blob))

  protected final def git_check_pending_index(target: GitTarget, parent: GitObjectId): ExecUowM[GitExecutionResult[GitIndexCheck]] =
    _git_exec(target, GitOperation.CheckPendingIndex(parent))

  protected final def git_pending_diff(target: GitTarget, parent: GitObjectId): ExecUowM[GitExecutionResult[GitDiff]] =
    _git_exec(target, GitOperation.PendingDiff(parent))

  protected final def git_pending_paths(target: GitTarget, parent: GitObjectId): ExecUowM[GitExecutionResult[Vector[GitPath]]] =
    _git_exec(target, GitOperation.PendingPaths(parent))

  protected final def git_stage_selected(target: GitTarget, selectionId: GitSelectionId): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.StageSelected(selectionId))

  protected final def git_stage_selected_all(target: GitTarget, selectionId: GitSelectionId): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.StageSelectedAll(selectionId))

  protected final def git_commit_selected(target: GitTarget, selectionId: GitSelectionId): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.CommitSelected(selectionId))

  protected final def git_check_selected_index(target: GitTarget, selectionId: GitSelectionId, parent: GitObjectId): ExecUowM[GitExecutionResult[GitIndexCheck]] =
    _git_exec(target, GitOperation.CheckSelectedIndex(selectionId, parent))

  protected final def git_selected_index_changes(target: GitTarget, selectionId: GitSelectionId, parent: GitObjectId): ExecUowM[GitExecutionResult[Vector[GitTreeChange]]] =
    _git_exec(target, GitOperation.SelectedIndexChanges(selectionId, parent))

  protected final def git_check_ignore(target: GitTarget, selectionId: GitSelectionId): ExecUowM[GitExecutionResult[Vector[GitIgnoreObservation]]] =
    _git_exec(target, GitOperation.CheckIgnore(selectionId))

  protected final def git_tree_entries(target: GitTarget, tree: GitObjectId, selectionId: GitSelectionId): ExecUowM[GitExecutionResult[Vector[GitSelectedTreeEntry]]] =
    _git_exec(target, GitOperation.TreeEntries(tree, selectionId))

  protected final def git_tree_changes(target: GitTarget, before: GitObjectId, after: GitObjectId): ExecUowM[GitExecutionResult[Vector[GitTreeChange]]] =
    _git_exec(target, GitOperation.TreeChanges(before, after))

  protected final def git_prepare_purpose_candidate(target: GitTarget, selectionId: GitSelectionId,
    request: GitPurposeRequest): ExecUowM[GitExecutionResult[GitPurposeCandidate]] =
    _git_exec(target, GitOperation.PreparePurposeCandidate(selectionId, request))

  protected final def git_materialize_purpose_candidate(target: GitTarget, selectionId: GitSelectionId,
    candidate: GitPurposeCandidate, workspace: org.goldenport.cncf.workspace.WorkspaceId): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.MaterializePurposeCandidate(selectionId, candidate, workspace))

  protected final def git_commit_purpose_candidate(target: GitTarget, selectionId: GitSelectionId,
    candidate: GitPurposeCandidate): ExecUowM[GitExecutionResult[Unit]] =
    _git_exec(target, GitOperation.CommitPurposeCandidate(selectionId, candidate))

  private def _git_exec[A](target: GitTarget, operation: GitOperation[A]): ExecUowM[GitExecutionResult[A]] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.GitExec(target, operation)))


  protected final def validation_check(target: ValidationCheckTarget): ExecUowM[ValidationCheckExecutionResult] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ValidationCheckExec(target, ValidationCheckOperation.Run)))

  protected final def validation_check_attempt(target: ValidationCheckTarget): ExecUowM[ValidationCheckExecutionAttempt] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ValidationCheckExecAttempt(target, ValidationCheckOperation.Run)))

  protected final def scala_tool_bind(target: ScalaToolWorkspaceTarget): ExecUowM[ScalaToolWorkspaceReference] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ScalaToolBind(target)))

  protected final def scala_tool_bind(target: ScalaToolWorkspaceTarget, evidence: SbtCompilerEvidence,
    process: ProcessExecutionResult): ExecUowM[ScalaToolWorkspaceReference] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ScalaToolBindCompilerEvidence(target, evidence, process)))

  protected final def scala_bsp_target_discovery(target: ScalaToolBspDiscoveryTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.BspTargetDiscovery)
  protected final def scala_bsp_target_discovery_attempt(target: ScalaToolBspDiscoveryTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.BspTargetDiscovery)
  protected final def metals_code_actions(target: MetalsCodeActionsTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.MetalsCodeActions)
  protected final def scalafix_preview(target: ScalafixPreviewTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.ScalafixPreview)
  protected final def scalafmt_preview(target: ScalafmtPreviewTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.ScalafmtPreview)
  protected final def scalafmt_preview(target: ScalafmtEffectivePreviewTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.ScalafmtEffectivePreview)
  protected final def scalafmt_preview_attempt(target: ScalafmtEffectivePreviewTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.ScalafmtEffectivePreview)
  protected final def metals_code_actions_attempt(target: MetalsCodeActionsTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.MetalsCodeActions)
  protected final def scalafix_preview_attempt(target: ScalafixPreviewTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.ScalafixPreview)
  protected final def scalafmt_preview_attempt(target: ScalafmtPreviewTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.ScalafmtPreview)
  protected final def metals_prepare(target: MetalsPreparationTarget): ExecUowM[MetalsPreparationResult] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.MetalsPrepare(target)))

  protected final def metals_apply(target: ScalaToolApplyTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.MetalsApply)
  protected final def scalafix_apply(target: ScalaToolApplyTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.ScalafixApply)
  protected final def scalafmt_apply(target: ScalaToolApplyTarget): ExecUowM[ScalaToolExecutionResult] =
    _scala_tool_exec(target, ScalaToolOperation.ScalafmtApply)
  protected final def metals_apply_attempt(target: ScalaToolApplyTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.MetalsApply)
  protected final def scalafix_apply_attempt(target: ScalaToolApplyTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.ScalafixApply)
  protected final def scalafmt_apply_attempt(target: ScalaToolApplyTarget): ExecUowM[ScalaToolExecutionAttempt] =
    _scala_tool_attempt(target, ScalaToolOperation.ScalafmtApply)
  protected final def scala_tool_restore(receipt: ScalaToolEffectReceipt): ExecUowM[ScalaToolRestorationResult] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ScalaToolRestore(receipt)))
  private def _scala_tool_exec(target: ScalaToolTarget, operation: ScalaToolOperation): ExecUowM[ScalaToolExecutionResult] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ScalaToolExec(target, operation)))
  private def _scala_tool_attempt(target: ScalaToolTarget, operation: ScalaToolOperation): ExecUowM[ScalaToolExecutionAttempt] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ScalaToolExecAttempt(target, operation)))

  protected final def sbt_compile(target: SbtTarget): ExecUowM[SbtExecutionResult] =
    _sbt_exec(target, SbtOperation.Compile)

  protected final def sbt_test_compile(target: SbtTarget): ExecUowM[SbtExecutionResult] =
    _sbt_exec(target, SbtOperation.TestCompile)

  protected final def sbt_test(target: SbtTarget): ExecUowM[SbtExecutionResult] =
    _sbt_exec(target.copy(testScope = SbtTestScope.Full), SbtOperation.Test)

  protected final def sbt_test(target: SbtTarget, scope: SbtTestScope): ExecUowM[SbtExecutionResult] =
    _sbt_exec(target.copy(testScope = scope), SbtOperation.Test)

  protected final def sbt_test_only(target: SbtTarget): ExecUowM[SbtExecutionResult] =
    _sbt_exec(target, SbtOperation.TestOnly)

  protected final def sbt_fix_check(target: SbtTarget): ExecUowM[SbtExecutionResult] =
    _sbt_exec(target, SbtOperation.FixCheck)

  protected final def sbt_publish_local(target: SbtTarget): ExecUowM[SbtExecutionResult] =
    _sbt_exec(target, SbtOperation.PublishLocal)

  private def _sbt_exec(target: SbtTarget, operation: SbtOperation): ExecUowM[SbtExecutionResult] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.SbtExec(target, operation)))

  protected final def sbt_compile_attempt(target: SbtTarget): ExecUowM[SbtExecutionAttempt] =
    _sbt_exec_attempt(target, SbtOperation.Compile)

  protected final def sbt_test_compile_attempt(target: SbtTarget): ExecUowM[SbtExecutionAttempt] =
    _sbt_exec_attempt(target, SbtOperation.TestCompile)

  protected final def sbt_test_attempt(target: SbtTarget): ExecUowM[SbtExecutionAttempt] =
    _sbt_exec_attempt(target.copy(testScope = SbtTestScope.Full), SbtOperation.Test)

  protected final def sbt_test_attempt(target: SbtTarget, scope: SbtTestScope): ExecUowM[SbtExecutionAttempt] =
    _sbt_exec_attempt(target.copy(testScope = scope), SbtOperation.Test)

  protected final def sbt_test_only_attempt(target: SbtTarget): ExecUowM[SbtExecutionAttempt] =
    _sbt_exec_attempt(target, SbtOperation.TestOnly)

  protected final def sbt_fix_check_attempt(target: SbtTarget): ExecUowM[SbtExecutionAttempt] =
    _sbt_exec_attempt(target, SbtOperation.FixCheck)

  protected final def sbt_publish_local_attempt(target: SbtTarget): ExecUowM[SbtExecutionAttempt] =
    _sbt_exec_attempt(target, SbtOperation.PublishLocal)

  private def _sbt_exec_attempt(target: SbtTarget, operation: SbtOperation): ExecUowM[SbtExecutionAttempt] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.SbtExecAttempt(target, operation)))

  /** Opt in using an identity retained before launch. The workflow owns the single invocation and retry decisions. */
  protected final def sbt_exec_durable_attempt[C](target: SbtTarget, operation: SbtOperation,
    executionId: ProcessExecutionId, candidateIdentity: String, callerContext: Option[C]
  )(using codec: ProcessCompletionContextCodec[C]): ExecUowM[SbtDurableExecutionAttempt[C]] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.SbtExecDurableAttempt(target, operation, executionId,
      candidateIdentity, callerContext, codec)))

  protected final def process_save_completion[C](executionId: ProcessExecutionId, result: ProcessExecutionResult,
    callerContext: Option[C]
  )(using codec: ProcessCompletionContextCodec[C]): ExecUowM[ProcessCompletionState[C]] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ProcessCompletionSave(executionId, result, callerContext, codec)))

  protected final def process_completion[C](executionId: StoredProcessExecutionId
  )(using codec: ProcessCompletionContextCodec[C]): ExecUowM[ProcessCompletionState[C]] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ProcessCompletionLookup(executionId, codec)))

  protected final def sbt_completion[C](executionId: StoredProcessExecutionId
  )(using codec: ProcessCompletionContextCodec[C]): ExecUowM[SbtCompletionState[C]] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.SbtCompletionLookup(executionId, codec)))

  protected final def process_output_range(reference: ProcessOutputReference, offset: Long,
    length: Int): ExecUowM[ProcessOutputRange] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ProcessOutputRead(reference, offset, length)))

  protected final def process_output_range(executionId: StoredProcessExecutionId, stream: ProcessExecutionStream,
    offset: Long, length: Int): ExecUowM[ProcessOutputRange] =
    ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ProcessOutputReadById(executionId, stream, offset, length)))

  /** Resolves a provider's logical request through the runtime-owned admission service before
    * creating the resolved-only UnitOfWork operation.
   */
  protected final def process_exec(
    request: ProcessExecutionRequest
  ): ExecUowM[ProcessExecutionResult] =
    exec_from(ProcessExecutionAdmission.resolveC(execution_context.cncfCore.scope, request)).flatMap(
      process_exec
    )

  protected final def process_exec_c(
    request: ProcessExecutionRequest
  )(using uow: UnitOfWork): Consequence[ProcessExecutionResult] =
    ProcessExecutionAdmission.resolveC(execution_context.cncfCore.scope, request).flatMap(
      execution => process_exec_c(execution)
    )

  protected final def process_exec_or_throw(
    request: ProcessExecutionRequest
  )(using uow: UnitOfWork): ProcessExecutionResult =
    process_exec_c(request).TAKE

  /** Creates a Process Execution intent in the canonical UnitOfWork algebra. The input is already
    * capability-admitted; components never select a host executable or invoke a driver directly.
   */
  protected final def process_exec(
    execution: ResolvedProcessExecution
  ): ExecUowM[ProcessExecutionResult] =
    ConsequenceT.liftF(Free.liftF(_op_process_exec(execution)))

  protected final def process_exec_c(
    execution: ResolvedProcessExecution
  )(using uow: UnitOfWork): Consequence[ProcessExecutionResult] =
    exec_c(_op_process_exec(execution))

  protected final def process_exec_or_throw(
    execution: ResolvedProcessExecution
  )(using uow: UnitOfWork): ProcessExecutionResult =
    exec_or_throw(_op_process_exec(execution))

  /** Same admitted child, bounded byte dialogue; the consumer owns its protocol. */
  protected final def process_dialogue(request: ProcessExecutionRequest)(
    protocol: org.goldenport.cncf.processexecution.ProcessExecutionDialogue => Consequence[Unit]
  ): ExecUowM[org.goldenport.cncf.processexecution.ProcessExecutionDialogueResult] =
    exec_from(ProcessExecutionAdmission.resolveC(execution_context.cncfCore.scope, request)).flatMap { execution =>
      ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.ProcessDialogue(execution, protocol)))
    }

  private def _op_process_exec(
    execution: ResolvedProcessExecution
  ): UnitOfWorkOp[ProcessExecutionResult] =
    UnitOfWorkOp.ProcessExec(execution)
}
