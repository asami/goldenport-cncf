package org.goldenport.cncf.workspace

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path}
import scala.util.Using
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.context.{ExecutionContext, ScopeContext}
import org.goldenport.cncf.processexecution.{GitExecutionOutcome, GitExecutionResult, GitManagedWorktreeExecution, GitManagedWorktreeInstance, GitManagedWorktreeReconnect, GitObjectId, GitOperation, GitPath, GitRepositoryDirectories, GitTarget, ProcessExecutionTermination}
import org.goldenport.cncf.unitofwork.UnitOfWorkOp

/*
 * @since   Nov. 12, 2026
 * @version Dec.  2, 2026
 * @author  ASAMI, Tomoharu
 */
/** Pure logical record retained by the workflow runtime, without host paths. */
final case class SessionCandidateWorkspaceRecord(component: String, source: String, parent: String,
  alias: String, session: String, candidate: String)

/** The record identifies a selection; it does not grant host authority. */
final class SessionCandidateWorkspaceReference private[workspace] (
  val record: SessionCandidateWorkspaceRecord
)

object SessionCandidateWorkspaceReference {
  def fromRecordC(record: SessionCandidateWorkspaceRecord): Consequence[SessionCandidateWorkspaceReference] = for {
    _ <- if (record != null) Consequence.unit else Consequence.configurationInvalid("Missing candidate reference")
    _ <- ComponentId.parseC(record.component)
    source <- WorkspaceId.parseC(record.source)
    parent <- WorkspaceId.parseC(record.parent)
    alias <- WorkspaceId.parseC(record.alias)
    _ <- if (source != parent && source != alias && parent != alias) Consequence.unit
      else Consequence.configurationInvalid("Candidate reference requires distinct logical workspaces")
    _ <- SessionCandidateWorkspace.validIdentityC(record.session)
    _ <- SessionCandidateWorkspace.validIdentityC(record.candidate)
  } yield new SessionCandidateWorkspaceReference(record)
}

/** Effect knowledge is supplied by the runtime's retained native Git result. */
enum SessionCandidateWorkspaceState {
  case Empty
  case Materialized(result: GitExecutionResult[Unit], root: GitExecutionResult[String], head: GitExecutionResult[GitObjectId])
  case Unknown
}

final case class SessionCandidateWorkspaceSelection(
  reference: SessionCandidateWorkspaceReference,
  context: ExecutionContext,
  alias: WorkspaceId
)

/** An observed checkout, independent of any prior materialization process result. */
final case class SessionCandidateWorkspaceObservation(
  record: SessionCandidateWorkspaceRecord,
  commit: GitObjectId,
  tree: GitObjectId
)

object SessionCandidateWorkspace {
  /** Bind a configured provider only after a fresh typed identity observation.
    * The returned context is scoped; the original host remains dormant.
    */
  def bindManagedC(context: ExecutionContext, alias: WorkspaceId, instance: GitManagedWorktreeInstance,
    expected: GitObjectId): Consequence[ExecutionContext] = for {
    _ <- if (context != null && instance != null && instance.selection != null && expected != null) Consequence.unit else _invalid_c
    admission <- _admission_c(context)
    scope = context.cncfCore.scope
    policy <- admission.managedPolicyC(scope, alias)
    _ <- if (policy.managedSource.contains(instance.source) && policy.parent == instance.selection.destination)
      Consequence.unit else _invalid_c
    original <- admission.bindingC(alias)
    _ <- if (original.isDormant) Consequence.unit else _invalid_c
    source <- admission.admitC(scope, instance.source, WorkspacePermission.Manage)
    parent <- admission.admitC(scope, policy.parent, WorkspacePermission.Manage)
    selected <- parent.resolveRelativeC(instance.selection.relativePath)
    _ <- if (selected == original.configuredRoot) Consequence.unit else _invalid_c
    operation = GitOperation.ReconnectManagedWorktree(instance, expected)
    result <- context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.GitExec(GitTarget(instance.source), operation))
    _ <- if (result.outcome == GitExecutionOutcome.Succeeded &&
      result.value.contains(GitManagedWorktreeReconnect.Present(instance)) && result.processResult != null &&
      result.processResult.termination == ProcessExecutionTermination.Exited(0)) Consequence.unit
      else Consequence.stateConflict("Managed provider identity is not confirmed")
    guard <- GitManagedWorktreeExecution.boundGuardC(source, parent, selected, instance)
    binding <- WorkspaceBinding.guardedC(alias, selected, guard)
    workspace <- admission.managedBindingC(scope, policy, binding)
    process <- scope.processExecutionAdmissionOption.map(Consequence.success)
      .getOrElse(Consequence.serviceUnavailable("Managed provider process admission is not configured"))
    selectedProcess <- process.rebindWorkspaceC(original, binding)
    scoped = ScopeContext.Instance(scope.core.copy(parent = Some(scope),
      workspaceExecutionAdmissionOption = Some(workspace), processExecutionAdmissionOption = Some(selectedProcess)))
  } yield ExecutionContext.withActionScope(context, scoped)

  /** Allocate exclusively under the configured parent; existing candidates are never adopted here. */
  private[cncf] def prepareC(context: ExecutionContext, source: WorkspaceId, parent: WorkspaceId, alias: WorkspaceId,
    session: String, candidate: String): Consequence[SessionCandidateWorkspaceSelection] = for {
    _ <- validIdentityC(session)
    _ <- validIdentityC(candidate)
    _ <- if (source.value != null && source != alias && source != parent) Consequence.unit else _invalid_c
    admission <- _admission_c(context)
    scope = context.cncfCore.scope
    _ <- scope.processExecutionAdmissionOption.map(_ => Consequence.unit)
      .getOrElse(Consequence.serviceUnavailable("Candidate process admission is not configured"))
    _ <- admission.candidatePolicyC(scope, parent, alias)
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    parentbinding <- admission.admitC(scope, parent, WorkspacePermission.Manage)
    root <- parentbinding.workingDirectoryC
    sourcebinding <- admission.admitC(scope, source, WorkspacePermission.Manage)
    sourceroot <- sourcebinding.workingDirectoryC
    _ <- if (!root.startsWith(sourceroot) && !sourceroot.startsWith(root)) Consequence.unit
      else Consequence.stateConflict("Candidate parent must be separate from the source workspace")
    _ <- _create_c(root, owner.name, session, candidate)
    _ <- parentbinding.workingDirectoryC
    reference <- SessionCandidateWorkspaceReference.fromRecordC(SessionCandidateWorkspaceRecord(owner.name,
      source.value, parent.value, alias.value, session, candidate))
    selection <- _select_c(context, reference, SessionCandidateWorkspaceState.Empty)
  } yield selection

  /** Reacquire only a runtime-retained reference and an explicitly known effect state. */
  def reacquireC(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    expected: SessionCandidateWorkspaceRecord, state: SessionCandidateWorkspaceState): Consequence[SessionCandidateWorkspaceSelection] = for {
    _ <- _expected_c(reference, expected)
    selection <- _select_c(context, reference, state)
  } yield selection

  /** An observation-only context permits the host-granted Git Root and Head intents. */
  def observationContextC(context: ExecutionContext,
    reference: SessionCandidateWorkspaceReference, expected: SessionCandidateWorkspaceRecord): Consequence[ExecutionContext] = for {
    _ <- _expected_c(reference, expected)
    scoped <- _scoped_c(context, reference, true)
  } yield scoped

  /** Check an already-materialized checkout without creating or modifying it. */
  def observeMaterializedC(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    expected: SessionCandidateWorkspaceRecord, commit: GitObjectId, tree: GitObjectId):
      Consequence[SessionCandidateWorkspaceObservation] =
    _observe_materialized_c(context, reference, expected, commit, tree, Vector.empty).map(_._1)

  /** Repeat observation against retained intent before granting candidate validation. */
  def reacquireObservedC(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    expected: SessionCandidateWorkspaceRecord, commit: GitObjectId, tree: GitObjectId):
      Consequence[SessionCandidateWorkspaceSelection] =
    _reacquire_observed_c(context, reference, expected, commit, tree, Vector.empty)

  /** The trusted workflow supplies exact ignored SBT output roots for this
    * candidate from its retained validation, after a strict initial observation.
    */
  def reacquireObservedAfterValidationC(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    expected: SessionCandidateWorkspaceRecord, commit: GitObjectId, tree: GitObjectId,
    outputRoots: Vector[WorkspaceRelativePath]): Consequence[SessionCandidateWorkspaceSelection] =
    if (outputRoots == null || outputRoots.size > 64 || outputRoots.distinct != outputRoots ||
        !outputRoots.forall(p => p.value != null && WorkspaceRelativePath.parseC(p.value).isSuccess &&
          p.value.split('/').last == "target")) _invalid_c
    else _reacquire_observed_c(context, reference, expected, commit, tree, outputRoots)

  private def _reacquire_observed_c(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    expected: SessionCandidateWorkspaceRecord, commit: GitObjectId, tree: GitObjectId,
    outputs: Vector[WorkspaceRelativePath]): Consequence[SessionCandidateWorkspaceSelection] = for {
    verified <- _observe_materialized_c(context, reference, expected, commit, tree, outputs)
    (_, policy, source, binding) = verified
    scoped <- _recovery_scope_c(context, policy, source, binding, validation = true)
  } yield SessionCandidateWorkspaceSelection(reference, scoped, policy.alias)

  private def _observe_materialized_c(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    expected: SessionCandidateWorkspaceRecord, commit: GitObjectId, tree: GitObjectId, outputs: Vector[WorkspaceRelativePath]):
      Consequence[(SessionCandidateWorkspaceObservation, SessionCandidateWorkspacePolicy, WorkspaceBinding, WorkspaceBinding)] = for {
    _ <- _expected_c(reference, expected)
    _ <- if (commit != null && tree != null) Consequence.unit else _invalid_c
    _ <- GitObjectId.parseC(commit.value)
    _ <- GitObjectId.parseC(tree.value)
    id <- WorkspaceId.parseC(expected.source)
    admission <- _admission_c(context)
    source <- admission.admitC(context.cncfCore.scope, id, WorkspacePermission.Manage)
    selected <- _binding_c(context, reference)
    (policy, binding) = selected
    path <- binding.workingDirectoryC
    _ <- _observed_c(Files.isRegularFile(path.resolve(".git"), LinkOption.NOFOLLOW_LINKS))
    scoped <- _recovery_scope_c(context, policy, source, binding, validation = false)
    input = GitTarget(id)
    output = GitTarget(policy.alias)
    _ <- _read_git_c(scoped, input, GitOperation.Root)
    sourcegit <- _read_git_c(scoped, input, GitOperation.RepositoryDirectories)
    root <- _read_git_c(scoped, output, GitOperation.Root)
    linked <- _read_git_c(scoped, output, GitOperation.RepositoryDirectories)
    _ <- _observed_c(root == path.toString && linked.common == sourcegit.common)
    _ <- _linked_worktree_c(path, linked)
    originalhead <- _read_git_c(scoped, output, GitOperation.Head)
    _ <- _observed_c(originalhead == commit)
    filters <- _read_git_c(scoped, output, GitOperation.CandidateFilters)
    _ <- _observed_c(!filters)
    links <- _read_git_c(scoped, output, GitOperation.CandidateIndexLinks)
    indexchanges <- _read_git_c(scoped, output, GitOperation.CandidateIndexChanges(tree))
    _ <- _output_roots_c(binding, outputs)
    changes <- _read_git_c(scoped, output, GitOperation.CandidateStatus)
    _ <- _observed_c(indexchanges.isEmpty && changes.forall(change => change.indexCode == '!' &&
      change.worktreeCode == '!' && outputs.exists(p => change.path.value == p.value ||
        change.path.value.startsWith(p.value + "/"))))
    actualhead <- _read_git_c(scoped, output, GitOperation.Head)
    actualtree <- _read_git_c(scoped, output, GitOperation.Tree)
    worktrees <- _read_git_c(scoped, input, GitOperation.Worktrees)
    lastlink <- _read_git_c(scoped, output, GitOperation.RepositoryDirectories)
    _ <- _observed_c(actualhead == commit && actualtree == tree && lastlink == linked &&
      worktrees.exists(x => x.path == root && x.detached && !x.bare && !x.prunable && x.head.contains(commit)))
    _ <- _uninitialized_gitlinks_c(binding, links)
    _ <- _linked_worktree_c(path, linked)
    _ <- _output_roots_c(binding, outputs)
    _ <- binding.workingDirectoryC
    _ <- source.workingDirectoryC
  } yield (SessionCandidateWorkspaceObservation(expected, commit, tree), policy, source, binding)

  private def _read_git_c[A](context: ExecutionContext, target: GitTarget, operation: GitOperation[A]): Consequence[A] =
    context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.GitExec(target, operation)).flatMap { result =>
      val stderr = result.processResult.stderr
      val exited = result.processResult.termination == ProcessExecutionTermination.Exited(0) ||
        (operation == GitOperation.CandidateFilters && result.processResult.termination == ProcessExecutionTermination.Exited(1))
      _observed_c(exited &&
        !stderr.truncated && stderr.byteCount == 0L && stderr.content.isEmpty).flatMap(_ => result.valueC)
    }

  private def _linked_worktree_c(root: Path, git: GitRepositoryDirectories): Consequence[Unit] = try {
    val metadata = git.worktree
    val marker = root.resolve(".git")
    val parent = git.common.resolve("worktrees")
    if (metadata.getParent != parent || !Files.isRegularFile(metadata.resolve("index"), LinkOption.NOFOLLOW_LINKS)) _observed_c(false)
    else for {
      gitdir <- _read_link_c(marker, "gitdir: ")
      back <- _read_link_c(metadata.resolve("gitdir"), "")
      _ <- _observed_c(gitdir == metadata && back == marker)
      _ <- Using.resource(Files.newDirectoryStream(metadata, "sharedindex.*")) { backing =>
        _observed_c(!backing.iterator().hasNext)
      }
    } yield ()
  } catch { case NonFatal(_) => _observed_c(false) }

  private def _read_link_c(path: Path, prefix: String): Consequence[Path] = try {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) _invalid_c
    else {
      val bytes = Using.resource(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))(_.readNBytes(4097))
      val text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString.stripSuffix("\n")
      if (bytes.length > 4096 || !text.startsWith(prefix) || text.exists(_.isControl)) _invalid_c
      else Consequence.success(path.getParent.resolve(text.drop(prefix.length)).normalize())
    }
  } catch { case NonFatal(_) => _invalid_c }

  private def _uninitialized_gitlinks_c(binding: WorkspaceBinding, links: Vector[GitPath]): Consequence[Unit] =
    links.foldLeft(Consequence.unit) { (prior, link) => for {
      _ <- prior
      relative <- WorkspaceRelativePath.parseC(link.value)
      path <- binding.resolveRelativeC(relative)
      _ <- try {
        val empty = Files.notExists(path, LinkOption.NOFOLLOW_LINKS) ||
          (path == path.toRealPath() && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) &&
            Using.resource(Files.list(path))(!_.findAny().isPresent))
        _observed_c(empty)
      } catch { case NonFatal(_) => _observed_c(false) }
    } yield () }

  private def _output_roots_c(binding: WorkspaceBinding, outputs: Vector[WorkspaceRelativePath]): Consequence[Unit] =
    outputs.foldLeft(Consequence.unit) { (prior, output) => for {
      _ <- prior
      path <- binding.resolveRelativeC(output)
      _ <- _observed_c(Files.notExists(path, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
    } yield () }

  private def _observed_c(matches: Boolean): Consequence[Unit] =
    if (matches) Consequence.unit else Consequence.stateConflict("Observed candidate does not match the retained Git selection")

  private def _recovery_scope_c(context: ExecutionContext, policy: SessionCandidateWorkspacePolicy,
    source: WorkspaceBinding, binding: WorkspaceBinding, validation: Boolean): Consequence[ExecutionContext] = for {
    admission <- _admission_c(context)
    scope = context.cncfCore.scope
    original <- admission.admitC(scope, policy.alias, WorkspacePermission.Manage)
    workspace <- admission.candidateBindingC(scope, policy, binding, observation = !validation)
    process <- scope.processExecutionAdmissionOption.map(Consequence.success)
      .getOrElse(Consequence.serviceUnavailable("Candidate process admission is not configured"))
    selected <- process.candidateRecoveryC(source, original, binding, validation)
    scoped = ScopeContext.Instance(scope.core.copy(parent = Some(scope),
      workspaceExecutionAdmissionOption = Some(workspace), processExecutionAdmissionOption = Some(selected)))
  } yield ExecutionContext.withActionScope(context, scoped)

  private def _expected_c(reference: SessionCandidateWorkspaceReference,
    expected: SessionCandidateWorkspaceRecord): Consequence[Unit] =
    if (reference != null && expected != null && reference.record == expected) Consequence.unit
    else Consequence.stateConflict("Candidate reference does not match the retained selection")

  private def _select_c(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    state: SessionCandidateWorkspaceState): Consequence[SessionCandidateWorkspaceSelection] = for {
    _ <- if (reference != null && state != null) Consequence.unit else _invalid_c
    selected <- _binding_c(context, reference)
    (policy, binding) = selected
    path <- binding.workingDirectoryC
    _ <- _state_c(reference, path, state)
    scoped <- _scoped_c(context, reference, false)
  } yield SessionCandidateWorkspaceSelection(reference, scoped, policy.alias)

  private def _scoped_c(context: ExecutionContext, reference: SessionCandidateWorkspaceReference,
    observation: Boolean): Consequence[ExecutionContext] = for {
    _ <- if (reference != null) Consequence.unit else _invalid_c
    admission <- _admission_c(context)
    scope = context.cncfCore.scope
    selected <- _binding_c(context, reference)
    (policy, binding) = selected
    original <- admission.admitC(scope, policy.alias, WorkspacePermission.Manage)
    scopedworkspace <- admission.candidateBindingC(scope, policy, binding, observation)
    process <- scope.processExecutionAdmissionOption.map(Consequence.success)
      .getOrElse(Consequence.serviceUnavailable("Candidate process admission is not configured"))
    scopedprocess <- if (observation) process.candidateObservationC(original, binding)
      else process.rebindWorkspaceC(original, binding)
    scoped = ScopeContext.Instance(scope.core.copy(parent = Some(scope),
      workspaceExecutionAdmissionOption = Some(scopedworkspace), processExecutionAdmissionOption = Some(scopedprocess)))
  } yield ExecutionContext.withActionScope(context, scoped)

  private def _binding_c(context: ExecutionContext, reference: SessionCandidateWorkspaceReference):
      Consequence[(SessionCandidateWorkspacePolicy, WorkspaceBinding)] = for {
    _ <- if (reference != null) Consequence.unit else _invalid_c
    record = reference.record
    admission <- _admission_c(context)
    scope = context.cncfCore.scope
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    _ <- if (owner.name == record.component) Consequence.unit else _invalid_c
    source <- WorkspaceId.parseC(record.source)
    parent <- WorkspaceId.parseC(record.parent)
    alias <- WorkspaceId.parseC(record.alias)
    policy <- admission.candidatePolicyC(scope, parent, alias)
    parentbinding <- admission.admitC(scope, parent, WorkspacePermission.Manage)
    root <- parentbinding.workingDirectoryC
    sourcebinding <- admission.admitC(scope, source, WorkspacePermission.Manage)
    sourceroot <- sourcebinding.workingDirectoryC
    _ <- if (!root.startsWith(sourceroot) && !sourceroot.startsWith(root)) Consequence.unit
      else Consequence.stateConflict("Candidate parent must be separate from the source workspace")
    path <- _existing_c(root, owner.name, record.session, record.candidate)
    _ <- parentbinding.workingDirectoryC
    binding <- WorkspaceBinding.createC(alias, path)
  } yield policy -> binding

  private def _state_c(reference: SessionCandidateWorkspaceReference, path: Path,
    state: SessionCandidateWorkspaceState): Consequence[Unit] = state match {
    case SessionCandidateWorkspaceState.Empty => try {
      val entries = Files.list(path)
      val empty = try !entries.findAny().isPresent finally entries.close()
      if (empty) Consequence.unit else Consequence.stateConflict("Candidate workspace is occupied")
    } catch { case NonFatal(_) => WorkspaceBinding.unavailableC }
    case SessionCandidateWorkspaceState.Materialized(result, root, head) =>
      if (result != null && result.target != null && result.target.workspaceId.value == reference.record.source &&
        result.outcome == GitExecutionOutcome.Succeeded && result.value.contains(()) &&
        result.processResult != null && result.processResult.termination == ProcessExecutionTermination.Exited(0) &&
        (result.operation match {
          case GitOperation.MaterializePurposeCandidate(_, candidate, destination) =>
            destination.value == reference.record.alias && candidate != null &&
              root != null && root.target != null && root.target.workspaceId == destination && root.operation == GitOperation.Root &&
              root.outcome == GitExecutionOutcome.Succeeded && root.value.contains(path.toString) &&
              root.processResult != null && root.processResult.termination == ProcessExecutionTermination.Exited(0) &&
              head != null && head.target != null && head.target.workspaceId == destination && head.operation == GitOperation.Head &&
              head.outcome == GitExecutionOutcome.Succeeded && head.value.contains(candidate.commit) &&
              head.processResult != null && head.processResult.termination == ProcessExecutionTermination.Exited(0)
          case _ => false
        }) && Files.isRegularFile(path.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) Consequence.unit
      else Consequence.stateConflict("Candidate materialization result is unavailable or foreign")
    case SessionCandidateWorkspaceState.Unknown => Consequence.stateConflict("Candidate effect state is unknown")
  }

  private def _admission_c(context: ExecutionContext): Consequence[WorkspaceExecutionAdmission] =
    if (context == null) _invalid_c else context.workspaceExecutionAdmissionOption.map(Consequence.success)
      .getOrElse(Consequence.serviceUnavailable("Session candidate workspace admission is not configured"))

  private[workspace] def validIdentityC(value: String): Consequence[Unit] =
    if (value != null && value.nonEmpty && value.length <= 1024 &&
      StandardCharsets.UTF_8.newEncoder().canEncode(value)) Consequence.unit else _invalid_c

  private def _segments(value: String): Vector[String] =
    value.getBytes(StandardCharsets.UTF_8).map(x => f"${x & 0xff}%02x").mkString.grouped(120).toVector

  private def _parts(owner: String, session: String, candidate: String): Vector[String] =
    Vector("component") ++ _segments(owner) ++ Vector("session") ++ _segments(session) ++
      Vector("candidate") ++ _segments(candidate) ++ Vector("entry")

  private def _existing_c(root: Path, owner: String, session: String, candidate: String): Consequence[Path] = try {
    val result = _parts(owner, session, candidate).foldLeft(root) { (path, part) =>
      val next = path.resolve(part)
      if (!Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(next))
        throw new IllegalStateException("candidate unavailable")
      next
    }
    Consequence.success(result)
  } catch { case NonFatal(_) => WorkspaceBinding.unavailableC }

  private def _create_c(root: Path, owner: String, session: String, candidate: String): Consequence[Path] = try {
    val parts = _parts(owner, session, candidate)
    var current = root
    parts.dropRight(1).foreach { part =>
      current = current.resolve(part)
      try Files.createDirectory(current) catch { case _: java.nio.file.FileAlreadyExistsException => () }
      if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(current))
        throw new IllegalStateException("unavailable candidate parent")
    }
    Consequence.success(Files.createDirectory(current.resolve(parts.last)))
  } catch {
    case _: java.nio.file.FileAlreadyExistsException => Consequence.stateConflict("Candidate workspace is occupied")
    case NonFatal(_) => Consequence.serviceUnavailable("Candidate workspace parent is unavailable")
  }

  private def _invalid_c[A]: Consequence[A] =
    Consequence.argumentPolicyViolation("candidate", "workspace.session-candidate", "valid retained candidate selection", "invalid")
}
