package org.goldenport.cncf.processexecution

import java.nio.ByteBuffer
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path, Paths}
import scala.util.control.NonFatal
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.workspace.{WorkspaceBinding, WorkspaceId, WorkspacePermission, WorkspaceRelativePath}
import org.goldenport.cncf.workspace.WorkspaceRelativePath.*

/*
 * @since   Oct. 15, 2026
 *  version Oct. 28, 2026
 * @version Nov. 21, 2026
 * @author  ASAMI, Tomoharu
 */
/** Per-call selected data within an already granted program's fixed scope.
  * It supplies no executable, environment, capability, workspace or authority.
  */
final case class GitSelectionParameters(identity: GitSelectionId, paths: Vector[GitPath], message: Option[String] = None)
final case class GitTarget(workspaceId: WorkspaceId, selection: Option[GitSelectionParameters] = None) {
  // Retain the fixed-target JVM entry points for already compiled callers.
  def this(workspaceId: WorkspaceId) = this(workspaceId, None)
  def copy(workspaceId: WorkspaceId): GitTarget = new GitTarget(workspaceId, selection)
}
object GitTarget {
  def apply(workspaceId: WorkspaceId): GitTarget = new GitTarget(workspaceId, None)
}

final case class GitManagedWorktreeSelection(destination: WorkspaceId, relativePath: WorkspaceRelativePath, branch: GitBranchName)
final case class GitManagedWorktreeObservation(selection: GitManagedWorktreeSelection, head: GitObjectId)

/** Persist this identity with the caller's retirement intent. The nonce is minted
  * only for a newly created and verified worktree; an observation cannot adopt one.
  */
final case class GitManagedWorktreeInstance(
  source: WorkspaceId, selection: GitManagedWorktreeSelection, token: String
)

enum GitManagedWorktreeReconnect {
  case Present(instance: GitManagedWorktreeInstance)
  case AbsentUnattributed
  case DifferentInstance
}

enum GitIdentifiedManagedWorktreeAttempt {
  case Observed(result: GitExecutionResult[GitManagedWorktreeInstance])
  case Rejected(conclusion: Conclusion)
  case Uncertain(target: GitTarget, selection: GitManagedWorktreeSelection, expected: GitObjectId, conclusion: Conclusion)
}
object GitIdentifiedManagedWorktreeAttempt {
  def fromC(result: Consequence[GitExecutionResult[GitManagedWorktreeInstance]]): GitIdentifiedManagedWorktreeAttempt = result match {
    case Consequence.Success(value) => Observed(value)
    case Consequence.Failure(conclusion) => conclusion.getException match {
      case Some(marker: GitManagedWorktreeMissingReceipt) =>
        Uncertain(marker.target, marker.selection, marker.expected, marker.original)
      case _ => Rejected(conclusion)
    }
  }
}

enum GitManagedWorktreeRetirementAttempt {
  case Observed(result: GitExecutionResult[Unit])
  case Rejected(conclusion: Conclusion)
  case Uncertain(target: GitTarget, instance: GitManagedWorktreeInstance, expected: GitObjectId, conclusion: Conclusion)
}
object GitManagedWorktreeRetirementAttempt {
  def fromC(result: Consequence[GitExecutionResult[Unit]]): GitManagedWorktreeRetirementAttempt = result match {
    case Consequence.Success(value) => Observed(value)
    case Consequence.Failure(conclusion) => conclusion.getException match {
      case Some(marker: GitManagedWorktreeRetirementMissingReceipt) =>
        Uncertain(marker.target, marker.instance, marker.expected, marker.original)
      case _ => Rejected(conclusion)
    }
  }
}
private[cncf] final class GitManagedWorktreeRetirementMissingReceipt(
  val target: GitTarget, val instance: GitManagedWorktreeInstance, val expected: GitObjectId,
  val original: Conclusion
) extends RuntimeException("Managed worktree removal has no process receipt; reconnect without retry")

/** A missing mutation receipt is distinct from rejection before the mutation. */
enum GitManagedWorktreeAttempt {
  case Observed(result: GitExecutionResult[GitManagedWorktreeObservation])
  case Rejected(conclusion: Conclusion)
  case Uncertain(target: GitTarget, selection: GitManagedWorktreeSelection, expected: GitObjectId, conclusion: Conclusion)
}

object GitManagedWorktreeAttempt {
  def fromC(result: Consequence[GitExecutionResult[GitManagedWorktreeObservation]]): GitManagedWorktreeAttempt = result match {
    case Consequence.Success(value) => Observed(value)
    case Consequence.Failure(conclusion) => conclusion.getException match {
      case Some(marker: GitManagedWorktreeMissingReceipt) =>
        Uncertain(marker.target, marker.selection, marker.expected, marker.original)
      case _ => Rejected(conclusion)
    }
  }
}

private[cncf] final class GitManagedWorktreeMissingReceipt(
  val target: GitTarget, val selection: GitManagedWorktreeSelection, val expected: GitObjectId,
  val original: Conclusion
) extends RuntimeException("Managed worktree creation has no process receipt; observe before retry")

/** Read-only admission of an existing typed Git intent in the current execution scope.
  * Uses the ordinary workspace, component, capability and selected-program admission.
  * Runs no process and changes no repository, index or workflow state. The result
  * is a current observation, not a ticket or authority for a later execution;
  * the ordinary UnitOfWork Git execution must independently admit the intent again.
  * Missing or invalid context, target or operation is a typed failure.
  * @since   Oct. 27, 2026
  *  version Oct. 28, 2026
  * @version Nov. 16, 2026
  */
object GitExecutionPreflight {
  def validateC[A](context: ExecutionContext, target: GitTarget, operation: GitOperation[A]): Consequence[Unit] =
    if (context == null || target == null || operation == null)
      Consequence.argumentFormatError("gitPreflight", "valid execution context and typed Git intent", "invalid")
    else GitExecutionAdmission.resolveC(context, target, operation).map(_ => ())
}

final case class GitObjectId private (value: String)
object GitObjectId {
  def parseC(value: String): Consequence[GitObjectId] =
    if (value != null && value.matches("(?:[0-9a-f]{40}|[0-9a-f]{64})"))
      Consequence.success(GitObjectId(value))
    else Consequence.argumentFormatError("objectId", "canonical lower hexadecimal Git object ID", "invalid")
}

final case class GitPath private (value: String)
object GitPath {
  def parseC(value: String): Consequence[GitPath] = {
    val parts = Option(value).getOrElse("").split("/", -1)
    if (value == null || value.isEmpty || value.startsWith("/") ||
      value.contains('\u0000') || parts.exists(x => x.isEmpty || x == "." || x == ".." || x == ".git"))
      Consequence.argumentFormatError("gitPath", "relative Git filename without traversal or Git metadata", "invalid")
    else Consequence.success(GitPath(value))
  }
}

final case class GitBranchName private (value: String)
object GitBranchName {
  def parseC(value: String): Consequence[GitBranchName] =
    if (value == null || value.isEmpty || value.startsWith("-") || value.startsWith("/") ||
      value.endsWith("/") || value.endsWith(".") || value.contains("..") || value.contains("//") ||
      value.contains("@{") || value == "@" || value.exists(c => c <= ' ' || c == 127 || "~^:?*[\\".contains(c)) ||
      value.split("/", -1).exists(x => x.startsWith(".") || x.endsWith(".lock")))
      Consequence.argumentFormatError("branch", "strict Git reference part", "invalid")
    else Consequence.success(GitBranchName(value))
}

final case class GitSelectionId private (value: String)
object GitSelectionId {
  def parseC(value: String): Consequence[GitSelectionId] =
    if (value != null && value.matches("[a-z][a-z0-9-]{0,63}")) Consequence.success(GitSelectionId(value))
    else Consequence.argumentFormatError("selectionId", "safe lowercase selection ID", "invalid")
}

enum GitOperationKind(val wireName: String) {
  case Branch extends GitOperationKind("branch")
  case Root extends GitOperationKind("root")
  case RemoteTip extends GitOperationKind("remote-tip")
  case Head extends GitOperationKind("head")
  case Tree extends GitOperationKind("tree")
  case Status extends GitOperationKind("status")
  case Shallow extends GitOperationKind("shallow")
  case Replacements extends GitOperationKind("replacements")
  case MergeHead extends GitOperationKind("merge-head")
  case TrackingTip extends GitOperationKind("tracking-tip")
  case Relation extends GitOperationKind("relation")
  case MergeBase extends GitOperationKind("merge-base")
  case StageFullState extends GitOperationKind("stage-full-state")
  case IndexTree extends GitOperationKind("index-tree")
  case UnmergedIndex extends GitOperationKind("unmerged-index")
  case Fetch extends GitOperationKind("fetch")
  case FastForward extends GitOperationKind("fast-forward")
  case PendingMerge extends GitOperationKind("pending-merge")
  case CommitPending extends GitOperationKind("commit-pending")
  case Push extends GitOperationKind("push")
  case CreateCheckpoint extends GitOperationKind("create-checkpoint")
  case InstallCheckpoint extends GitOperationKind("install-checkpoint")
  case CommitMetadata extends GitOperationKind("commit-metadata")
  case BlobContent extends GitOperationKind("blob-content")
  case CheckPendingIndex extends GitOperationKind("check-pending-index")
  case PendingDiff extends GitOperationKind("pending-diff")
  case PendingPaths extends GitOperationKind("pending-paths")
  case StageSelected extends GitOperationKind("stage-selected")
  case StageSelectedAll extends GitOperationKind("stage-selected-all")
  case CommitSelected extends GitOperationKind("commit-selected")
  case CheckSelectedIndex extends GitOperationKind("check-selected-index")
  case SelectedIndexChanges extends GitOperationKind("selected-index-changes")
  case TreeChanges extends GitOperationKind("tree-changes")
  case TreeEntries extends GitOperationKind("tree-entries")
  case PreparePurposeCandidate extends GitOperationKind("prepare-purpose-candidate")
  case MaterializePurposeCandidate extends GitOperationKind("materialize-purpose-candidate")
  case CommitPurposeCandidate extends GitOperationKind("commit-purpose-candidate")
  case Worktrees extends GitOperationKind("worktrees")
  case CheckIgnore extends GitOperationKind("check-ignore")
  case RepositoryDirectories extends GitOperationKind("repository-directories")
  case CandidateIndexLinks extends GitOperationKind("candidate-index-links")
  case CandidateIndexChanges extends GitOperationKind("candidate-index-changes")
  case CandidateFilters extends GitOperationKind("candidate-filters")
  case CandidateStatus extends GitOperationKind("candidate-status")
  case CreateManagedWorktree extends GitOperationKind("create-managed-worktree")
  case ObserveManagedWorktree extends GitOperationKind("observe-managed-worktree")
  case RetireManagedWorktree extends GitOperationKind("retire-managed-worktree")
  case ReconnectManagedWorktree extends GitOperationKind("reconnect-managed-worktree")

  private[cncf] def permission: WorkspacePermission = this match {
    case StageFullState | IndexTree | Fetch | FastForward | PendingMerge | CommitPending | Push |
        CreateCheckpoint | InstallCheckpoint | StageSelected | StageSelectedAll | CommitSelected |
        PreparePurposeCandidate | MaterializePurposeCandidate | CommitPurposeCandidate | CreateManagedWorktree | RetireManagedWorktree => WorkspacePermission.Manage
    case _ => WorkspacePermission.ReadOnly
  }

  private[cncf] def requiresIdentity: Boolean = this match {
    case PendingMerge | CommitPending | CreateCheckpoint | CommitSelected | PreparePurposeCandidate |
        MaterializePurposeCandidate | CommitPurposeCandidate => true
    case _ => false
  }

  private[cncf] def selected: Boolean = this match {
    case StageSelected | StageSelectedAll | CommitSelected | CheckSelectedIndex | SelectedIndexChanges | TreeEntries | CheckIgnore |
        PreparePurposeCandidate | MaterializePurposeCandidate | CommitPurposeCandidate => true
    case _ => false
  }
}

enum GitOperation[A] {
  case Branch extends GitOperation[String]
  case Root extends GitOperation[String]
  case RemoteTip extends GitOperation[GitRemoteTip]
  case Head extends GitOperation[GitObjectId]
  case Tree extends GitOperation[GitObjectId]
  case Status extends GitOperation[Vector[GitStatusEntry]]
  case Shallow extends GitOperation[Boolean]
  case Replacements extends GitOperation[Vector[GitObjectId]]
  case MergeHead extends GitOperation[Option[GitObjectId]]
  case TrackingTip extends GitOperation[Option[GitObjectId]]
  case Relation extends GitOperation[GitHistoryCounts]
  case MergeBase extends GitOperation[Option[GitObjectId]]
  case StageFullState extends GitOperation[Unit]
  case IndexTree extends GitOperation[GitObjectId]
  case UnmergedIndex extends GitOperation[Vector[GitIndexEntry]]
  case Fetch extends GitOperation[Unit]
  case FastForward(tip: GitObjectId) extends GitOperation[Unit]
  case PendingMerge(tip: GitObjectId) extends GitOperation[Unit]
  case CommitPending extends GitOperation[Unit]
  case Push(tip: GitObjectId, branch: GitBranchName) extends GitOperation[Unit]
  case CreateCheckpoint(tree: GitObjectId, parent: GitObjectId) extends GitOperation[GitObjectId]
  case InstallCheckpoint(commit: GitObjectId, parent: GitObjectId) extends GitOperation[Unit]
  case CommitMetadata(commit: GitObjectId) extends GitOperation[GitCommitMetadata]
  case BlobContent(blob: GitObjectId) extends GitOperation[GitBlobContent]
  case CheckPendingIndex(parent: GitObjectId) extends GitOperation[GitIndexCheck]
  case PendingDiff(parent: GitObjectId) extends GitOperation[GitDiff]
  case PendingPaths(parent: GitObjectId) extends GitOperation[Vector[GitPath]]
  case StageSelected(selectionId: GitSelectionId) extends GitOperation[Unit]
  case StageSelectedAll(selectionId: GitSelectionId) extends GitOperation[Unit]
  case CommitSelected(selectionId: GitSelectionId) extends GitOperation[Unit]
  case CheckSelectedIndex(selectionId: GitSelectionId, parent: GitObjectId) extends GitOperation[GitIndexCheck]
  case SelectedIndexChanges(selectionId: GitSelectionId, parent: GitObjectId) extends GitOperation[Vector[GitTreeChange]]
  case TreeChanges(before: GitObjectId, after: GitObjectId) extends GitOperation[Vector[GitTreeChange]]
  case TreeEntries(tree: GitObjectId, selectionId: GitSelectionId) extends GitOperation[Vector[GitSelectedTreeEntry]]

  case PreparePurposeCandidate(selectionId: GitSelectionId, request: GitPurposeRequest) extends GitOperation[GitPurposeCandidate]
  case MaterializePurposeCandidate(selectionId: GitSelectionId, candidate: GitPurposeCandidate, workspace: WorkspaceId) extends GitOperation[Unit]
  case CommitPurposeCandidate(selectionId: GitSelectionId, candidate: GitPurposeCandidate) extends GitOperation[Unit]
  case Worktrees extends GitOperation[Vector[GitWorktree]]
  case CheckIgnore(selectionId: GitSelectionId) extends GitOperation[Vector[GitIgnoreObservation]]
  case RepositoryDirectories extends GitOperation[GitRepositoryDirectories]
  case CandidateIndexLinks extends GitOperation[Vector[GitPath]]
  case CandidateIndexChanges(tree: GitObjectId) extends GitOperation[Vector[GitPath]]
  case CandidateFilters extends GitOperation[Boolean]
  case CandidateStatus extends GitOperation[Vector[GitStatusEntry]]
  case CreateManagedWorktree(selection: GitManagedWorktreeSelection, expected: GitObjectId) extends GitOperation[GitManagedWorktreeObservation]
  case ObserveManagedWorktree(selection: GitManagedWorktreeSelection, expected: GitObjectId) extends GitOperation[GitManagedWorktreeObservation]
  case CreateIdentifiedManagedWorktree(selection: GitManagedWorktreeSelection, expected: GitObjectId) extends GitOperation[GitManagedWorktreeInstance]
  case RetireManagedWorktree(instance: GitManagedWorktreeInstance, expected: GitObjectId) extends GitOperation[Unit]
  case ReconnectManagedWorktree(instance: GitManagedWorktreeInstance, expected: GitObjectId) extends GitOperation[GitManagedWorktreeReconnect]

  def kind: GitOperationKind = this match {
    case Branch => GitOperationKind.Branch
    case Root => GitOperationKind.Root
    case RepositoryDirectories => GitOperationKind.RepositoryDirectories
    case CandidateIndexLinks => GitOperationKind.CandidateIndexLinks
    case CandidateIndexChanges(_) => GitOperationKind.CandidateIndexChanges
    case CandidateFilters => GitOperationKind.CandidateFilters
    case CandidateStatus => GitOperationKind.CandidateStatus
    case CreateManagedWorktree(_, _) => GitOperationKind.CreateManagedWorktree
    case ObserveManagedWorktree(_, _) => GitOperationKind.ObserveManagedWorktree
    case CreateIdentifiedManagedWorktree(_, _) => GitOperationKind.CreateManagedWorktree
    case RetireManagedWorktree(_, _) => GitOperationKind.RetireManagedWorktree
    case ReconnectManagedWorktree(_, _) => GitOperationKind.ReconnectManagedWorktree
    case Worktrees => GitOperationKind.Worktrees
    case RemoteTip => GitOperationKind.RemoteTip
    case Head => GitOperationKind.Head
    case Tree => GitOperationKind.Tree
    case Status => GitOperationKind.Status
    case Shallow => GitOperationKind.Shallow
    case Replacements => GitOperationKind.Replacements
    case MergeHead => GitOperationKind.MergeHead
    case TrackingTip => GitOperationKind.TrackingTip
    case Relation => GitOperationKind.Relation
    case MergeBase => GitOperationKind.MergeBase
    case StageFullState => GitOperationKind.StageFullState
    case IndexTree => GitOperationKind.IndexTree
    case UnmergedIndex => GitOperationKind.UnmergedIndex
    case Fetch => GitOperationKind.Fetch
    case FastForward(_) => GitOperationKind.FastForward
    case PendingMerge(_) => GitOperationKind.PendingMerge
    case CommitPending => GitOperationKind.CommitPending
    case Push(_, _) => GitOperationKind.Push
    case CreateCheckpoint(_, _) => GitOperationKind.CreateCheckpoint
    case InstallCheckpoint(_, _) => GitOperationKind.InstallCheckpoint
    case CommitMetadata(_) => GitOperationKind.CommitMetadata
    case BlobContent(_) => GitOperationKind.BlobContent
    case CheckPendingIndex(_) => GitOperationKind.CheckPendingIndex
    case PendingDiff(_) => GitOperationKind.PendingDiff
    case PendingPaths(_) => GitOperationKind.PendingPaths
    case StageSelected(_) => GitOperationKind.StageSelected
    case StageSelectedAll(_) => GitOperationKind.StageSelectedAll
    case CommitSelected(_) => GitOperationKind.CommitSelected
    case CheckSelectedIndex(_, _) => GitOperationKind.CheckSelectedIndex
    case SelectedIndexChanges(_, _) => GitOperationKind.SelectedIndexChanges
    case TreeChanges(_, _) => GitOperationKind.TreeChanges
    case TreeEntries(_, _) => GitOperationKind.TreeEntries
    case CheckIgnore(_) => GitOperationKind.CheckIgnore
    case PreparePurposeCandidate(_, _) => GitOperationKind.PreparePurposeCandidate
    case MaterializePurposeCandidate(_, _, _) => GitOperationKind.MaterializePurposeCandidate
    case CommitPurposeCandidate(_, _) => GitOperationKind.CommitPurposeCandidate
  }

  private[cncf] def selectionIdOption: Option[GitSelectionId] = this match {
    case StageSelected(id) => Some(id)
    case StageSelectedAll(id) => Some(id)
    case CommitSelected(id) => Some(id)
    case CheckSelectedIndex(id, _) => Some(id)
    case SelectedIndexChanges(id, _) => Some(id)
    case TreeEntries(_, id) => Some(id)
    case CheckIgnore(id) => Some(id)
    case PreparePurposeCandidate(id, _) => Some(id)
    case MaterializePurposeCandidate(id, _, _) => Some(id)
    case CommitPurposeCandidate(id, _) => Some(id)
    case _ => None
  }
}

/** Purpose content is data within an independently admitted finite path selection.
  * Expected native facts describe the candidate source; they are not authority.
  * Preparation never changes the source index, HEAD or worktree. The projected
  * index preserves the original staged delta after the accepted purpose commit.
  */
final case class GitPurposeWorktreeProjection(content: Option[String])
final case class GitPurposeChange(path: GitPath, expectedWorktree: Option[String], content: Option[String],
  worktreeProjection: Option[GitPurposeWorktreeProjection] = None) {
  // Retain the three-argument JVM entry points for already compiled callers.
  def this(path: GitPath, expectedWorktree: Option[String], content: Option[String]) =
    this(path, expectedWorktree, content, None)
  def copy(path: GitPath, expectedWorktree: Option[String], content: Option[String]): GitPurposeChange =
    new GitPurposeChange(path, expectedWorktree, content, worktreeProjection)
}
object GitPurposeChange {
  def apply(path: GitPath, expectedWorktree: Option[String], content: Option[String]): GitPurposeChange =
    new GitPurposeChange(path, expectedWorktree, content, None)
}
sealed case class GitPurposeRequest(parent: GitObjectId, index: GitObjectId, changes: Vector[GitPurposeChange], baselineTree: Option[GitObjectId] = None) {
  override def canEqual(other: Any): Boolean = other != null && other.getClass == classOf[GitPurposeRequest]
  override def equals(other: Any): Boolean = other match {
    case that: GitPurposeRequest => that.canEqual(this) && canEqual(that) && parent == that.parent &&
      index == that.index && changes == that.changes && baselineTree == that.baselineTree
    case _ => false
  }
  override def hashCode: Int = scala.util.hashing.MurmurHash3.productHash(this)
}

final class GitPurposeRepairRequest private (request: GitPurposeRequest, val priorCandidate: GitPurposeCandidate)
  extends GitPurposeRequest(request.parent, request.index, request.changes, request.baselineTree) {
  override def copy(parent: GitObjectId, index: GitObjectId, changes: Vector[GitPurposeChange],
    baselineTree: Option[GitObjectId]): GitPurposeRepairRequest =
    GitPurposeRepairRequest(GitPurposeRequest(parent, index, changes, baselineTree), priorCandidate)
  override def canEqual(other: Any): Boolean = other.isInstanceOf[GitPurposeRepairRequest]
  override def equals(other: Any): Boolean = other match {
    case that: GitPurposeRepairRequest => parent == that.parent && index == that.index && changes == that.changes &&
      baselineTree == that.baselineTree && priorCandidate == that.priorCandidate
    case _ => false
  }
  override def hashCode: Int = 31 * super.hashCode + priorCandidate.##
}
object GitPurposeRepairRequest {
  def apply(request: GitPurposeRequest, priorCandidate: GitPurposeCandidate): GitPurposeRepairRequest =
    new GitPurposeRepairRequest(request, priorCandidate)
}
final case class GitPurposeCandidate(request: GitPurposeRequest, commit: GitObjectId, tree: GitObjectId,
  projectedIndex: GitObjectId, message: String, worktreeBefore: Option[GitObjectId] = None, worktreeAfter: Option[GitObjectId] = None)

final case class GitRemoteTip(branch: GitBranchName, tip: GitObjectId)
final case class GitHistoryCounts(localAhead: Long, remoteAhead: Long)
final case class GitRegularTreeEntry(mode: String, blob: GitObjectId)
final case class GitSelectedTreeEntry(path: GitPath, entry: Option[GitRegularTreeEntry])
final case class GitIgnoreRule(source: String, line: Int, pattern: String)
enum GitIgnoreDisposition {
  case NoRule
  case IncludedByException(rule: GitIgnoreRule)
  case Excluded(rule: GitIgnoreRule)
}
final case class GitIgnoreObservation(path: GitPath, disposition: GitIgnoreDisposition)
final case class GitCommitMetadata(commit: GitObjectId, tree: GitObjectId, parents: Vector[GitObjectId])
final case class GitStatusEntry(indexCode: Char, worktreeCode: Char, path: GitPath, renamedFrom: Option[GitPath]) {
  def unmerged: Boolean = GitOutputParser.unmergedPairs.contains(s"$indexCode$worktreeCode")
}
enum GitIndexStage {
  case Merged, Base, Local, Remote
}
/** Native Git worktree observation; prunable entries may refer to unavailable paths. */
final case class GitWorktree(path: String, head: Option[GitObjectId], branch: Option[GitBranchName],
  bare: Boolean, detached: Boolean, locked: Boolean, prunable: Boolean)

final case class GitRepositoryDirectories(common: Path, worktree: Path)

final case class GitIndexEntry(mode: String, blob: GitObjectId, stage: GitIndexStage, path: GitPath)
final case class GitBlobContent(bytes: Vector[Byte], text: Option[String])
final case class GitDiff(text: String, isBinary: Boolean)
final case class GitTreeChange(oldMode: String, newMode: String, oldBlob: Option[GitObjectId],
  newBlob: Option[GitObjectId], status: String, path: GitPath)
final case class GitIndexCheck(findingKeys: Set[String], eofBlankLinePaths: Set[GitPath] = Set.empty,
  onlyEofBlankLines: Boolean = false) {
  def isClean: Boolean = findingKeys.isEmpty
}
object GitIndexCheck {
  /** Pure legacy Receipt decoding; the caller retains completion and capture-bound admission. */
  def parseStoredC(exitCode: Int, stdout: String, stderr: String): Consequence[GitIndexCheck] =
    parseText(exitCode, stdout, stderr) match {
      case Right(value) => Consequence.success(value)
      case Left(_) => Consequence.argumentFormatError("gitIndexCheck", "consistent Git index-check receipt", "invalid")
    }

  private[cncf] def parseText(exitCode: Int, stdout: String, stderr: String): Either[String, GitIndexCheck] = {
    if (!_valid_text(stdout) || !_valid_text(stderr)) Left("Invalid Git index-check text")
    else if (exitCode == 0)
      Either.cond(stdout.isEmpty && stderr.isEmpty, GitIndexCheck(Set.empty), "Unexpected clean Git index-check output")
    else if (exitCode == 2) {
      val keys = stdout.split("\n", -1).filter(line => line.nonEmpty && !line.startsWith("+")).toSet
      val paths = keys.toVector.map(_eof_blank_line_path)
      val eofonly = keys.nonEmpty && paths.forall(_.isDefined)
      Either.cond(stderr.isEmpty && keys.nonEmpty,
        GitIndexCheck(keys, if (eofonly) paths.flatten.toSet else Set.empty, eofonly),
        "Missing or contradictory Git index-check findings")
    } else Left("Unsupported Git index-check exit")
  }

  private def _valid_text(text: String): Boolean =
    text != null && !text.contains('\u0000') && StandardCharsets.UTF_8.newEncoder().canEncode(text)

  private def _eof_blank_line_path(line: String): Option[GitPath] = {
    val diagnostic = "^(.+):[1-9][0-9]*: new blank line at EOF\\.$".r
    line match {
      case diagnostic(path) if !path.exists(c => c.isControl || c == '"' || c == '\\') => GitPath.parseC(path).toOption
      case _ => None
    }
  }
}

enum GitExecutionOutcome {
  case Succeeded
  case Failed(exitCode: Int)
  case Incomplete(termination: ProcessExecutionTermination)
  case InvalidOutput(reason: String)
  case ConflictObservationRequired
}

final case class GitExecutionResult[A](
  target: GitTarget,
  operation: GitOperation[A],
  outcome: GitExecutionOutcome,
  value: Option[A],
  processResult: ProcessExecutionResult,
  selectedPaths: Vector[GitPath] = Vector.empty
) {
  def this(target: GitTarget, operation: GitOperation[A], outcome: GitExecutionOutcome,
    value: Option[A], processResult: ProcessExecutionResult) =
    this(target, operation, outcome, value, processResult, Vector.empty)

  def valueC: Consequence[A] = (outcome, value) match {
    case (GitExecutionOutcome.Succeeded, Some(result)) => Consequence.success(result)
    case _ => Consequence.argumentPolicyViolation("git", "git.execution.result", "complete successful typed Git value", _failure_diagnostic)
  }

  private def _failure_diagnostic: String =
    s"operation=${operation.kind.wireName};outcome=${_outcome_diagnostic};" +
      s"termination=${_termination_diagnostic(processResult.termination)};" +
      s"stdout=${_capture_diagnostic(processResult.stdout)};stderr=${_capture_diagnostic(processResult.stderr)}"

  private def _outcome_diagnostic: String = outcome match {
    case GitExecutionOutcome.Succeeded => "succeeded-without-value"
    case GitExecutionOutcome.Failed(exitcode) => s"failed(exitCode=$exitcode)"
    case GitExecutionOutcome.Incomplete(termination) => s"incomplete(${_termination_diagnostic(termination)})"
    case GitExecutionOutcome.InvalidOutput(_) => "invalid-output"
    case GitExecutionOutcome.ConflictObservationRequired if operation.kind == GitOperationKind.CreateManagedWorktree =>
      "managed-worktree-observation-required"
    case GitExecutionOutcome.ConflictObservationRequired => "conflict-observation-required"
  }

  private def _termination_diagnostic(termination: ProcessExecutionTermination): String = termination match {
    case ProcessExecutionTermination.Exited(exitcode) => s"exited(exitCode=$exitcode)"
    case ProcessExecutionTermination.NotStarted => "not-started"
    case ProcessExecutionTermination.LaunchFailed => "launch-failed"
    case ProcessExecutionTermination.TimedOut => "timed-out"
    case ProcessExecutionTermination.Cancelled => "cancelled"
    case ProcessExecutionTermination.TerminationUnconfirmed => "termination-unconfirmed"
    case ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout) => "output-limit-exceeded(stream=stdout)"
    case ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stderr) => "output-limit-exceeded(stream=stderr)"
    case ProcessExecutionTermination.ArtifactLimitExceeded => "artifact-limit-exceeded"
  }

  private def _capture_diagnostic(capture: ProcessExecutionCapture): String =
    s"{byteCount=${capture.byteCount},retainedBytes=${capture.content.size},truncated=${capture.truncated}}"
}
object GitExecutionResult {
  def apply[A](target: GitTarget, operation: GitOperation[A], outcome: GitExecutionOutcome,
    value: Option[A], processResult: ProcessExecutionResult): GitExecutionResult[A] =
    new GitExecutionResult(target, operation, outcome, value, processResult, Vector.empty)
}

private[cncf] final case class GitCommitIdentity(name: String, email: String)

private[cncf] final case class GitProgramMetadata(
  binding: WorkspaceBinding,
  kind: GitOperationKind,
  selectionId: Option[GitSelectionId],
  localBranch: GitBranchName,
  remote: String,
  remoteBranch: GitBranchName,
  endpoint: String,
  commitIdentity: Option[GitCommitIdentity],
  selectedPath: Option[GitPath],
  commitMessage: Option[String],
  selectedPaths: Vector[GitPath] = Vector.empty,
  managedWorktree: Option[GitManagedWorktreeSelection] = None
) {
  def trackingRef: String = s"refs/remotes/$remote/${remoteBranch.value}"
}

private[cncf] final case class GitProgramParameters(
  kind: GitOperationKind,
  selectionid: Option[GitSelectionId],
  localbranch: GitBranchName,
  remote: String,
  remotebranch: GitBranchName,
  endpoint: String,
  commitidentity: Option[GitCommitIdentity],
  selectedpath: Option[GitPath],
  commitmessage: Option[String],
  selectedpaths: Vector[GitPath],
  managedWorktree: Option[GitManagedWorktreeSelection] = None
) {
  def trackingRef: String = s"refs/remotes/$remote/${remotebranch.value}"
  def bind(binding: WorkspaceBinding): GitProgramMetadata =
    GitProgramMetadata(binding, kind, selectionid, localbranch, remote, remotebranch, endpoint,
      commitidentity, selectedpath, commitmessage, selectedpaths, managedWorktree)
}

private[cncf] final case class PreparedGitProgram(
  definition: ProcessProgramDefinition,
  parameters: GitProgramParameters
) {
  def bindC(binding: WorkspaceBinding): Consequence[ProcessProgramDefinition] =
    if (binding == null) GitProgramDefinition.invalidC
    else binding.workingDirectoryC.map(_ => ProcessProgramDefinition.bindPrepared(definition,
      git = Some(parameters.bind(binding))))
}

private[cncf] object GitProgramDefinition {
  val checkpointMessage = "sm-workflow full-state checkpoint"
  val fixedEnvironment = Map("GIT_TERMINAL_PROMPT" -> "0", "GIT_CONFIG_NOSYSTEM" -> "1",
    "GIT_CONFIG_GLOBAL" -> "/dev/null", "LC_ALL" -> "C")
  val prefix = Vector("--no-optional-locks", "--no-replace-objects", "-c", "core.hooksPath=/dev/null",
    "-c", "core.fsmonitor=false", "-c", "credential.helper=", "-c", "gc.auto=0", "-c", "maintenance.auto=false")

  def createC(
    binding: WorkspaceBinding,
    kind: GitOperationKind,
    capability: ProcessCapabilityId,
    safeProgramIdentity: String,
    gitExecutable: Path,
    localBranch: GitBranchName,
    remote: String,
    remoteBranch: GitBranchName,
    endpoint: String,
    commitIdentity: Option[GitCommitIdentity],
    selectionId: Option[GitSelectionId],
    selectedPath: Option[GitPath],
    commitMessage: Option[String],
    limits: ProcessExecutionLimits,
    environment: Map[String, String],
    selectedPaths: Vector[GitPath] = Vector.empty
  ): Consequence[ProcessProgramDefinition] =
    prepareC(kind, capability, safeProgramIdentity, gitExecutable, localBranch, remote, remoteBranch,
      endpoint, commitIdentity, selectionId, selectedPath, commitMessage, limits, environment, selectedPaths)
      .flatMap(_.bindC(binding))

  def prepareC(
    kind: GitOperationKind,
    capability: ProcessCapabilityId,
    safeProgramIdentity: String,
    gitExecutable: Path,
    localBranch: GitBranchName,
    remote: String,
    remoteBranch: GitBranchName,
    endpoint: String,
    commitIdentity: Option[GitCommitIdentity],
    selectionId: Option[GitSelectionId],
    selectedPath: Option[GitPath],
    commitMessage: Option[String],
    limits: ProcessExecutionLimits,
    environment: Map[String, String],
    selectedPaths: Vector[GitPath],
    managedWorktree: Option[GitManagedWorktreeSelection] = None
  ): Consequence[PreparedGitProgram] = for {
    _ <- if (kind != null) Consequence.unit else invalidC
    _ <- if (safeProgramIdentity != null && safeProgramIdentity.matches("[a-z][a-z0-9-]{0,63}") &&
      capability != null && capability.value.matches("[a-z][a-z0-9-]{0,63}")) Consequence.unit else invalidC
    _ <- _validate_host_c(kind, localBranch, remote, remoteBranch, endpoint, commitIdentity, selectionId, selectedPath, commitMessage, selectedPaths)
    _ <- validateManagedWorktreeC(kind, localBranch, remoteBranch, managedWorktree)
    executable <- _executable_c(gitExecutable)
    _ <- if (environment != null && environment.keySet.subsetOf(Set("PATH", "SSH_AUTH_SOCK", "TMPDIR"))) Consequence.unit else invalidC
    parameters = GitProgramParameters(kind, selectionId, localBranch, remote, remoteBranch, endpoint,
      commitIdentity, selectedPath, commitMessage, selectedPaths, managedWorktree)
    slots = _slots(parameters)
    boundary = slots.indexWhere { case _: ProcessArgumentSlot.LowerHex => true; case _ => false }
    fixed = if (boundary < 0) slots.map { case ProcessArgumentSlot.Literal(text) => text; case _ => "" }
      else slots.take(boundary).map { case ProcessArgumentSlot.Literal(text) => text; case _ => "" }
    dynamic = if (boundary < 0) Vector.empty else slots.drop(boundary)
    definition <- ProcessProgramDefinition.fromRuntimeC(capability, safeProgramIdentity, executable.toString,
      fixed, ProcessArgumentPolicy(fixed, admission = ProcessArgumentAdmission.Template,
        permittedArgumentTemplates = Set(ProcessArgumentTemplate(dynamic))), limits, Set.empty, environment = environment ++ fixedEnvironment)
  } yield PreparedGitProgram(definition, parameters)

  private[processexecution] def selectedBaseKind(kind: GitOperationKind): GitOperationKind = kind match {
    case GitOperationKind.StageSelected | GitOperationKind.StageSelectedAll => GitOperationKind.StageFullState
    case GitOperationKind.CommitSelected | GitOperationKind.PreparePurposeCandidate |
        GitOperationKind.MaterializePurposeCandidate | GitOperationKind.CommitPurposeCandidate => GitOperationKind.CreateCheckpoint
    case GitOperationKind.CheckSelectedIndex => GitOperationKind.CheckPendingIndex
    case GitOperationKind.SelectedIndexChanges => GitOperationKind.PendingDiff
    case GitOperationKind.TreeEntries => GitOperationKind.Tree
    case other => other
  }

  private[processexecution] def intersectLimits(left: ProcessExecutionLimits,
    right: ProcessExecutionLimits): ProcessExecutionLimits = {
    def minimum(a: Option[Long], b: Option[Long]): Option[Long] = (a,b) match {
      case (Some(x), Some(y)) => Some(math.min(x,y))
      case (Some(x), None) => Some(x)
      case (None, value) => value
    }
    ProcessExecutionLimits(minimum(left.launchTimeoutMillis, right.launchTimeoutMillis),
      minimum(left.executionTimeoutMillis, right.executionTimeoutMillis),
      minimum(left.terminationGraceMillis, right.terminationGraceMillis), minimum(left.stdinBytes, right.stdinBytes),
      minimum(left.stdoutBytes, right.stdoutBytes), minimum(left.stderrBytes, right.stderrBytes),
      minimum(left.argumentCount, right.argumentCount), minimum(left.argumentBytes, right.argumentBytes),
      minimum(left.artifactCount, right.artifactCount), minimum(left.artifactBytes, right.artifactBytes),
      minimum(left.workAreaBytes, right.workAreaBytes))
  }

  /** Narrow a granted repository-wide intent or one fixed stage scope; never
    * change its operation, selection identity or granted ownership.
    */
  private[processexecution] def selectC(definition: ProcessProgramDefinition,
    operation: GitOperation[?], selection: GitSelectionParameters): Consequence[ProcessProgramDefinition] = for {
    metadata <- definition._git_metadata.map(Consequence.success).getOrElse(invalidC)
    _ <- if (selection != null && operation.kind.selected && operation.selectionIdOption.contains(selection.identity) &&
        selection.paths != null && selection.paths.nonEmpty && selection.paths.size <= 256 &&
        selection.paths.distinct.size == selection.paths.size && selection.paths.forall(path => path != null && GitPath.parseC(path.value).isSuccess) &&
        selection.message != null)
      Consequence.unit else invalidC
    stage = Set(GitOperationKind.StageSelected, GitOperationKind.StageSelectedAll)(operation.kind)
    _ <- if (!stage || selection.paths.size == 1) Consequence.unit else invalidC
    base = metadata.kind == selectedBaseKind(operation.kind) && metadata.selectionId.isEmpty
    fixedstage = stage && metadata.kind == operation.kind && metadata.selectionId.contains(selection.identity) &&
      metadata.selectedPath.exists(scope => selection.paths.forall(path =>
        path.value == scope.value || path.value.startsWith(scope.value + "/")))
    _ <- if (base || fixedstage) Consequence.unit else invalidC
    selected <- createC(metadata.binding, operation.kind, definition.capability, definition.safeProgramIdentity,
      Paths.get(definition._executable_location), metadata.localBranch, metadata.remote, metadata.remoteBranch, metadata.endpoint,
      if (operation.kind.requiresIdentity) metadata.commitIdentity else None, Some(selection.identity),
      if (stage) selection.paths.headOption else None,
      if (operation.kind == GitOperationKind.CommitSelected || GitPurposeCandidateExecution.isPurpose(operation.kind)) selection.message else None,
      definition.maximumLimits, definition._environment.values.filter((key, _) => Set("PATH", "SSH_AUTH_SOCK", "TMPDIR")(key)),
      if (stage) Vector.empty else selection.paths)
  } yield selected

  private def _validate_host_c(kind: GitOperationKind, localbranch: GitBranchName, remote: String,
    remotebranch: GitBranchName, endpoint: String, identity: Option[GitCommitIdentity],
    selection: Option[GitSelectionId], path: Option[GitPath], message: Option[String], paths: Vector[GitPath]): Consequence[Unit] = for {
    _ <- if (localbranch != null && remotebranch != null) Consequence.unit else invalidC
    _ <- GitBranchName.parseC(localbranch.value)
    _ <- GitBranchName.parseC(remotebranch.value)
    _ <- GitBranchName.parseC(remote)
    _ <- if (!remote.contains("/") && endpoint != null && endpoint.nonEmpty && !endpoint.startsWith("-") &&
      !endpoint.exists(_.isControl)) Consequence.unit else invalidC
    _ <- if (identity != null && selection != null && path != null && message != null &&
      identity.isDefined == kind.requiresIdentity && selection.isDefined == kind.selected &&
      path.isDefined == (kind == GitOperationKind.StageSelected || kind == GitOperationKind.StageSelectedAll) &&
      message.isDefined == (kind == GitOperationKind.CommitSelected || GitPurposeCandidateExecution.isPurpose(kind))) Consequence.unit else invalidC
    _ <- identity.fold(Consequence.unit)(x => if (x != null && _identity_text(x.name) && _identity_text(x.email)) Consequence.unit else invalidC)
    _ <- selection.fold(Consequence.unit)(x => if (x == null) invalidC else GitSelectionId.parseC(x.value).map(_ => ()))
    _ <- path.fold(Consequence.unit)(x => if (x == null) invalidC else GitPath.parseC(x.value).map(_ => ()))
    _ <- if (paths != null && (kind match {
      case GitOperationKind.CommitSelected | GitOperationKind.CheckSelectedIndex | GitOperationKind.SelectedIndexChanges | GitOperationKind.TreeEntries | GitOperationKind.CheckIgnore |
          GitOperationKind.PreparePurposeCandidate | GitOperationKind.MaterializePurposeCandidate | GitOperationKind.CommitPurposeCandidate =>
        paths.nonEmpty && paths.size <= 256 && paths.distinct.size == paths.size &&
          paths.forall(x => x != null && GitPath.parseC(x.value).isSuccess)
      case _ => paths.isEmpty
    })) Consequence.unit else invalidC
    _ <- message.fold(Consequence.unit)(x => if (x != null && !x.contains('\u0000') && x.getBytes(StandardCharsets.UTF_8).length <= 4096 &&
      x.nonEmpty) Consequence.unit else invalidC)
  } yield ()

  private def _identity_text(text: String): Boolean = text != null && text.trim.nonEmpty && !text.exists(_.isControl)

  private[cncf] def validateManagedWorktreeC(kind: GitOperationKind, local: GitBranchName,
    remote: GitBranchName, selection: Option[GitManagedWorktreeSelection]): Consequence[Unit] = {
    val managed = GitManagedWorktreeExecution.isManaged(kind)
    if (selection == null || selection.isDefined != managed) invalidC
    else selection match {
      case None => Consequence.unit
      case Some(value) if value != null && value.branch != null => for {
        _ <- WorkspaceId.parseC(value.destination.value)
        _ <- WorkspaceRelativePath.parseC(value.relativePath.value)
        _ <- GitBranchName.parseC(value.branch.value)
        _ <- if (value.branch != local && value.branch != remote) Consequence.unit else invalidC
      } yield ()
      case _ => invalidC
    }
  }

  private def _executable_c(path: Path): Consequence[Path] = try {
    if (path == null || !path.isAbsolute || path.toString.exists(_.isControl)) invalidC
    else {
      val real = path.toRealPath()
      if (Files.isRegularFile(real) && Files.isExecutable(real)) Consequence.success(real) else invalidC
    }
  } catch { case NonFatal(_) => invalidC }

  private def _slots(metadata: GitProgramParameters): Vector[ProcessArgumentSlot] = {
    import ProcessArgumentSlot.{Literal, LowerHex}
    def _l_(texts: String*): Vector[ProcessArgumentSlot] = texts.toVector.map(Literal.apply)
    val oid = LowerHex(Set(40, 64))
    val identity = metadata.commitidentity.toVector.flatMap(x => _l_("-c", s"user.name=${x.name.trim}",
      "-c", s"user.email=${x.email.trim}", "-c", "user.useConfigOnly=true"))
    val command = metadata.kind match {
      case GitOperationKind.CreateManagedWorktree | GitOperationKind.ObserveManagedWorktree | GitOperationKind.RetireManagedWorktree | GitOperationKind.ReconnectManagedWorktree => _l_("rev-parse", "--show-toplevel")
      case GitOperationKind.PreparePurposeCandidate | GitOperationKind.MaterializePurposeCandidate | GitOperationKind.CommitPurposeCandidate => _l_("rev-parse", "--verify", "HEAD")
      case GitOperationKind.Branch => _l_("symbolic-ref", "--quiet", "--short", "HEAD")
      case GitOperationKind.Root => _l_("rev-parse", "--show-toplevel")
      case GitOperationKind.RepositoryDirectories => _l_("rev-parse", "--path-format=absolute", "--git-common-dir", "--absolute-git-dir")
      case GitOperationKind.CandidateIndexLinks => _l_("ls-files", "-v", "--stage", "-z")
      case GitOperationKind.CandidateIndexChanges => _l_("diff", "--cached", "--no-ext-diff", "--no-textconv",
        "--ignore-submodules=none", "--ita-visible-in-index", "--no-renames", "--name-only", "-z") ++ Vector(oid, Literal("--"))
      case GitOperationKind.CandidateFilters => _l_("config", "--includes", "--name-only", "--null", "--get-regexp",
        "^filter\\..*\\.(clean|process)$")
      case GitOperationKind.CandidateStatus => _l_("-c", "core.fileMode=true", "status", "--porcelain=v1", "-z",
        "--untracked-files=all", "--ignored=matching", "--ignore-submodules=all")
      case GitOperationKind.Worktrees => _l_("worktree", "list", "--porcelain", "-z")
      case GitOperationKind.RemoteTip => _l_("ls-remote", "--exit-code", "--heads", "--", metadata.endpoint, s"refs/heads/${metadata.remotebranch.value}")
      case GitOperationKind.Head => _l_("rev-parse", "--verify", "HEAD^{commit}")
      case GitOperationKind.Tree => _l_("rev-parse", "--verify", "HEAD^{tree}")
      case GitOperationKind.Status => _l_("status", "--porcelain=v1", "-z", "--untracked-files=all")
      case GitOperationKind.Shallow => _l_("rev-parse", "--is-shallow-repository")
      case GitOperationKind.Replacements => _l_("replace", "--list")
      case GitOperationKind.MergeHead => _l_("rev-parse", "--verify", "--quiet", "MERGE_HEAD")
      case GitOperationKind.TrackingTip => _l_("rev-parse", "--verify", "--quiet", s"${metadata.trackingRef}^{commit}")
      case GitOperationKind.Relation => _l_("rev-list", "--left-right", "--count", s"HEAD...${metadata.trackingRef}")
      case GitOperationKind.MergeBase => _l_("merge-base", "--all", "HEAD", metadata.trackingRef)
      case GitOperationKind.StageFullState => _l_("add", "--all", "--", ".")
      case GitOperationKind.IndexTree => _l_("write-tree")
      case GitOperationKind.UnmergedIndex => _l_("ls-files", "--unmerged", "-z")
      case GitOperationKind.Fetch => _l_("fetch", "--no-tags", "--no-write-fetch-head", "--no-recurse-submodules",
        "--no-auto-maintenance", "--no-write-commit-graph", "--no-prune", "--refmap=", "--", metadata.endpoint,
        s"refs/heads/${metadata.remotebranch.value}:${metadata.trackingRef}")
      case GitOperationKind.FastForward => _l_("merge", "--ff-only", "--no-edit", "--no-autostash", "--no-verify", "--no-gpg-sign", "--") :+ oid
      case GitOperationKind.PendingMerge => identity ++ _l_("merge", "--no-ff", "--no-commit", "--no-edit", "--no-autostash", "--no-verify", "--no-gpg-sign", "--") :+ oid
      case GitOperationKind.CommitPending => identity ++ _l_("commit", "--no-verify", "--no-gpg-sign", "--no-edit")
      case GitOperationKind.Push => _l_("push", "--porcelain", "--no-verify", "--no-follow-tags", "--recurse-submodules=no", "--", metadata.endpoint) :+
        LowerHex(Set(40, 64), suffix = s":refs/heads/${metadata.remotebranch.value}")
      case GitOperationKind.CreateCheckpoint => identity ++ _l_("commit-tree", "--no-gpg-sign", "-m", checkpointMessage) ++ Vector(oid, Literal("-p"), oid)
      case GitOperationKind.InstallCheckpoint => _l_("update-ref", "--no-deref", "--create-reflog", "-m", checkpointMessage,
        s"refs/heads/${metadata.localbranch.value}") ++ Vector(oid, oid)
      case GitOperationKind.CommitMetadata => _l_("show", "--no-patch", "--no-show-signature", "--format=%H%n%T%n%P") ++ Vector(oid, Literal("--"))
      case GitOperationKind.BlobContent => _l_("cat-file", "blob") :+ oid
      case GitOperationKind.CheckPendingIndex => _l_("diff", "--cached", "--no-ext-diff", "--no-textconv", "--check") ++ Vector(oid, Literal("--"))
      case GitOperationKind.PendingDiff => _l_("diff", "--cached", "--no-ext-diff", "--no-textconv", "--no-color", "--no-renames") ++ Vector(oid, Literal("--"))
      case GitOperationKind.PendingPaths => _l_("diff", "--cached", "--no-ext-diff", "--no-textconv", "--no-renames", "--name-only", "-z") ++ Vector(oid, Literal("--"))
      case GitOperationKind.StageSelected => _l_("--literal-pathspecs", "add", "--", metadata.selectedpath.get.value)
      case GitOperationKind.StageSelectedAll => _l_("--literal-pathspecs", "add", "--all", "--", metadata.selectedpath.get.value)
      case GitOperationKind.CommitSelected => identity ++ _l_("--literal-pathspecs", "commit", "--only", "--no-verify", "--no-gpg-sign", "-m", metadata.commitmessage.get, "--") ++
        metadata.selectedpaths.map(x => Literal(x.value))
      case GitOperationKind.CheckSelectedIndex => _l_("--literal-pathspecs", "diff", "--cached", "--no-ext-diff", "--no-textconv", "--check") ++
        Vector(oid, Literal("--")) ++ metadata.selectedpaths.map(x => Literal(x.value))
      case GitOperationKind.SelectedIndexChanges => _l_("--literal-pathspecs", "diff", "--cached", "--no-ext-diff", "--no-textconv", "--raw", "--no-abbrev", "--no-renames", "-z") ++
        Vector(oid, Literal("--")) ++ metadata.selectedpaths.map(x => Literal(x.value))
      case GitOperationKind.TreeChanges => _l_("diff-tree", "--no-commit-id", "--no-ext-diff", "--no-textconv", "--raw", "--no-abbrev", "--no-renames", "-r", "-z") ++
        Vector(oid, oid, Literal("--"))
      case GitOperationKind.CheckIgnore => _l_("check-ignore", "--no-index", "--verbose", "--non-matching", "-z", "--stdin")
      case GitOperationKind.TreeEntries => _l_("--literal-pathspecs", "ls-tree", "--full-tree", "-z") ++
        Vector(oid, Literal("--")) ++ metadata.selectedpaths.map(x => Literal(x.value))
    }
    prefix.map(Literal.apply) ++ command
  }

  private[processexecution] def ignoreInput(metadata: GitProgramMetadata): Vector[Byte] =
    metadata.selectedPaths.flatMap(path => ("./" + path.value + "\u0000").getBytes(StandardCharsets.UTF_8).toVector)

  private[processexecution] def physicalCommitArguments(metadata: GitProgramMetadata,
    paths: Vector[GitPath]): Vector[String] =
    _slots(GitProgramParameters(metadata.kind, metadata.selectionId, metadata.localBranch,
      metadata.remote, metadata.remoteBranch, metadata.endpoint, metadata.commitIdentity,
      metadata.selectedPath, metadata.commitMessage, paths)).collect { case ProcessArgumentSlot.Literal(text) => text }

  private[cncf] def typedArgumentsC(operation: GitOperation[?], metadata: GitProgramMetadata): Consequence[Vector[String]] = {
    def _oid_(value: GitObjectId): Consequence[String] =
      if (value == null) invalidC else GitObjectId.parseC(value.value).map(_.value)
    operation match {
      case GitOperation.CreateManagedWorktree(selection, expected) => for {
        _ <- if (metadata.managedWorktree.contains(selection)) _oid_(expected).map(_ => ()) else invalidC
      } yield Vector.empty
      case GitOperation.ObserveManagedWorktree(selection, expected) => for {
        _ <- if (metadata.managedWorktree.contains(selection)) _oid_(expected).map(_ => ()) else invalidC
      } yield Vector.empty
      case GitOperation.CreateIdentifiedManagedWorktree(selection, expected) => for {
        _ <- if (metadata.managedWorktree.contains(selection)) _oid_(expected).map(_ => ()) else invalidC
      } yield Vector.empty
      case GitOperation.RetireManagedWorktree(instance, expected) => _managed_instance_c(instance, expected, metadata)
      case GitOperation.ReconnectManagedWorktree(instance, expected) => _managed_instance_c(instance, expected, metadata)
      case GitOperation.FastForward(tip) => _oid_(tip).map(Vector(_))
      case GitOperation.PendingMerge(tip) => _oid_(tip).map(Vector(_))
      case GitOperation.Push(tip, branch) => for {
        oid <- _oid_(tip)
        _ <- if (branch != null) GitBranchName.parseC(branch.value).map(_ => ()) else invalidC
        _ <- if (branch == metadata.remoteBranch) Consequence.unit else invalidC
      } yield Vector(s"$oid:refs/heads/${metadata.remoteBranch.value}")
      case GitOperation.CreateCheckpoint(tree, parent) => for { t <- _oid_(tree); p <- _oid_(parent) } yield Vector(t, "-p", p)
      case GitOperation.InstallCheckpoint(commit, parent) => for { c <- _oid_(commit); p <- _oid_(parent) } yield Vector(c, p)
      case GitOperation.CommitMetadata(commit) => _oid_(commit).map(x => Vector(x, "--"))
      case GitOperation.BlobContent(blob) => _oid_(blob).map(Vector(_))
      case GitOperation.CheckPendingIndex(parent) => _oid_(parent).map(x => Vector(x, "--"))
      case GitOperation.PendingDiff(parent) => _oid_(parent).map(x => Vector(x, "--"))
      case GitOperation.PendingPaths(parent) => _oid_(parent).map(x => Vector(x, "--"))
      case GitOperation.CandidateIndexChanges(tree) => _oid_(tree).map(x => Vector(x, "--"))
      case GitOperation.CheckSelectedIndex(_, parent) => _oid_(parent).map(x => Vector(x, "--") ++ metadata.selectedPaths.map(_.value))
      case GitOperation.SelectedIndexChanges(_, parent) => _oid_(parent).map(x => Vector(x, "--") ++ metadata.selectedPaths.map(_.value))
      case GitOperation.TreeChanges(before, after) => for { b <- _oid_(before); a <- _oid_(after) } yield Vector(b, a, "--")
      case GitOperation.TreeEntries(tree, _) => _oid_(tree).map(x => Vector(x, "--") ++ metadata.selectedPaths.map(_.value))
      case _ => Consequence.success(Vector.empty)
    }
  }

  private def _managed_instance_c(instance: GitManagedWorktreeInstance, expected: GitObjectId,
    metadata: GitProgramMetadata): Consequence[Vector[String]] = {
    val valid = instance != null && instance.selection != null && expected != null &&
      metadata.managedWorktree.contains(instance.selection) && instance.source == metadata.binding.workspaceId &&
      GitObjectId.parseC(expected.value).isSuccess && instance.token != null && instance.token.matches("[0-9a-f]{64}")
    if (valid) Consequence.success(Vector.empty) else invalidC
  }

  private[cncf] def invalidC[A]: Consequence[A] =
    Consequence.argumentPolicyViolation("git", "git.execution.fixed-intent", "valid closed typed Git declaration", "invalid")
}

private[cncf] object GitExecutionAdmission {
  def resolveC[A](context: ExecutionContext, target: GitTarget, operation: GitOperation[A]): Consequence[ResolvedProcessExecution] = for {
    _ <- if (target != null && operation != null && target.selection != null) Consequence.unit else GitProgramDefinition.invalidC
    _ <- WorkspaceId.parseC(target.workspaceId.value)
    _ <- operation.selectionIdOption.fold(Consequence.unit)(x => if (x == null) GitProgramDefinition.invalidC else GitSelectionId.parseC(x.value).map(_ => ()))
    workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- workspace.admitC(context.cncfCore.scope, target.workspaceId, operation.kind.permission)
    _ <- operation match {
      case GitOperation.CreateIdentifiedManagedWorktree(selection, _) if selection != null && target.selection.isEmpty =>
        workspace.admitC(context.cncfCore.scope, selection.destination, WorkspacePermission.Manage).map(_ => ())
      case GitOperation.RetireManagedWorktree(instance, _) if instance != null && instance.selection != null && target.selection.isEmpty =>
        workspace.admitC(context.cncfCore.scope, instance.selection.destination, WorkspacePermission.Manage).map(_ => ())
      case GitOperation.ReconnectManagedWorktree(instance, _) if instance != null && instance.selection != null && target.selection.isEmpty =>
        workspace.admitC(context.cncfCore.scope, instance.selection.destination, WorkspacePermission.ReadOnly).map(_ => ())
      case GitOperation.CreateIdentifiedManagedWorktree(_, _) | GitOperation.RetireManagedWorktree(_, _) | GitOperation.ReconnectManagedWorktree(_, _) => GitProgramDefinition.invalidC
      case GitOperation.CreateManagedWorktree(selection, _) if selection != null && target.selection.isEmpty =>
        workspace.admitC(context.cncfCore.scope, selection.destination, WorkspacePermission.Manage).map(_ => ())
      case GitOperation.ObserveManagedWorktree(selection, _) if selection != null && target.selection.isEmpty =>
        workspace.admitC(context.cncfCore.scope, selection.destination, WorkspacePermission.ReadOnly).map(_ => ())
      case GitOperation.CreateManagedWorktree(_, _) | GitOperation.ObserveManagedWorktree(_, _) => GitProgramDefinition.invalidC
      case _ => Consequence.unit
    }
    admission <- context.cncfCore.scope.processExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Process Execution admission is not configured"))
    execution <- admission.admitGitForScopeC(context.cncfCore.scope, binding, operation, target.selection)
    _ <- if (operation.kind == GitOperationKind.CheckIgnore && target.selection.nonEmpty) GitProgramDefinition.invalidC else Consequence.unit
    bounded <- if (operation.kind == GitOperationKind.PendingDiff)
      GitDiffParameters.resolveC(context).map { bytes =>
        execution.copy(effectiveLimits = execution.effectiveLimits.copy(
          stdoutBytes = execution.effectiveLimits.stdoutBytes.map(_.min(bytes))))
      }
    else Consequence.success(execution)
  } yield bounded

  def validateGenericExecutionC(execution: ResolvedProcessExecution): Consequence[Unit] =
    if (execution.definition._git_metadata.isEmpty) Consequence.unit else
      Consequence.argumentPolicyViolation("git", "git.execution.typed-intent", "typed UnitOfWork Git intent", "generic ProcessExec")

  def validateRequestC(request: ProcessExecutionRequest): Consequence[Unit] =
    if (request.workingDirectory.isEmpty && request.input == ProcessExecutionInput.Empty && request.inputFiles.isEmpty &&
      request.resourceTrees.isEmpty && request.outputs.isEmpty && request.requestedLimits == ProcessExecutionLimits.empty)
      Consequence.unit
    else GitProgramDefinition.invalidC

  def decode[A](target: GitTarget, operation: GitOperation[A], execution: ResolvedProcessExecution,
    result: ProcessExecutionResult): GitExecutionResult[A] = {
    val metadata = execution.definition._git_metadata.get
    val decoded: (GitExecutionOutcome, Option[A]) = result.termination match {
      case ProcessExecutionTermination.Exited(code) =>
        if (Set(GitOperationKind.PendingDiff, GitOperationKind.TreeEntries).contains(operation.kind) &&
            (result.stdout.truncated || result.stdout.byteCount != result.stdout.content.size.toLong ||
              result.stderr.truncated || result.stderr.byteCount != result.stderr.content.size.toLong))
          GitExecutionOutcome.InvalidOutput(if (operation.kind == GitOperationKind.PendingDiff)
            "Incomplete Git diff capture" else "Incomplete Git tree-entry capture") -> None
        else if (operation.kind == GitOperationKind.CheckIgnore && (code == 0 || code == 1))
          GitOutputParser.parseIgnore(result.stdout, result.stderr, metadata.selectedPaths, code) match {
            case Right(value) => GitExecutionOutcome.Succeeded -> Some(value.asInstanceOf[A])
            case Left(reason) => GitExecutionOutcome.InvalidOutput(reason) -> None
          }
        else if ((operation.kind == GitOperationKind.CheckPendingIndex || operation.kind == GitOperationKind.CheckSelectedIndex) && (code == 0 || code == 2))
          GitOutputParser.parseIndexCheck(result.stdout, result.stderr, code) match {
            case Right(value) => GitExecutionOutcome.Succeeded -> Some(value.asInstanceOf[A])
            case Left(reason) => GitExecutionOutcome.InvalidOutput(reason) -> None
          }
        else if (code == 1 && operation.kind == GitOperationKind.PendingMerge)
          GitExecutionOutcome.ConflictObservationRequired -> None
        else if (code != 0 && !(code == 1 && Set(GitOperationKind.MergeHead, GitOperationKind.TrackingTip, GitOperationKind.MergeBase,
          GitOperationKind.CandidateFilters).contains(operation.kind)))
          GitExecutionOutcome.Failed(code) -> None
        else GitOutputParser.parse(operation, metadata, result.stdout, code) match {
          case Right(value) => GitExecutionOutcome.Succeeded -> Some(value)
          case Left(reason) => GitExecutionOutcome.InvalidOutput(reason) -> None
        }
      case termination => GitExecutionOutcome.Incomplete(termination) -> None
    }
    GitExecutionResult(target, operation, decoded._1, decoded._2, result, metadata.selectedPaths)
  }
}

private[cncf] object GitOutputParser {
  val unmergedPairs = Set("DD", "AU", "UD", "UA", "DU", "AA", "UU")

  def utf8(bytes: Vector[Byte]): Option[String] = try {
    Some(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toArray)).toString)
  } catch { case NonFatal(_) => None }

  def parse[A](operation: GitOperation[A], metadata: GitProgramMetadata, capture: ProcessExecutionCapture,
    exitCode: Int): Either[String, A] = {
    val complete = !capture.truncated && capture.byteCount == capture.content.size.toLong
    val result: Either[String, Any] = if (operation.kind == GitOperationKind.CheckPendingIndex || operation.kind == GitOperationKind.CheckSelectedIndex)
        parseIndexCheck(capture, ProcessExecutionCapture(Vector.empty, 0L, false), exitCode)
      else if (!complete) Left("Incomplete Git stdout capture")
      else if (operation.kind == GitOperationKind.BlobContent && exitCode == 0) {
        val text = utf8(capture.content).filterNot(_.contains('\u0000'))
        Right(GitBlobContent(capture.content, text))
      } else utf8(capture.content).toRight("Invalid UTF-8 Git stdout").flatMap { text =>
        if (operation.kind == GitOperationKind.CandidateFilters)
          Either.cond((exitCode == 0 && text.endsWith("\u0000")) || (exitCode == 1 && text.isEmpty), exitCode == 0,
            "Invalid Git filter observation")
        else if (exitCode == 1) Either.cond(text.isEmpty, None, "Unexpected optional Git output")
        else operation match {
          case GitOperation.TreeEntries(tree, _) => _tree_entries(text, metadata.selectedPaths, tree.value.length)
          case _ => _parse_text(operation.kind, metadata, text)
        }
      }
    result.map(_.asInstanceOf[A])
  }

  def parseIgnore(stdout: ProcessExecutionCapture, stderr: ProcessExecutionCapture,
    paths: Vector[GitPath], exitCode: Int): Either[String, Vector[GitIgnoreObservation]] = for {
    _ <- Either.cond(!stdout.truncated && stdout.byteCount == stdout.content.size.toLong &&
      !stderr.truncated && stderr.byteCount == stderr.content.size.toLong && stderr.content.isEmpty,
      (), "Incomplete or unexpected Git ignore capture")
    text <- utf8(stdout.content).toRight("Invalid UTF-8 Git ignore output")
    fields <- _nul_fields(text)
    _ <- Either.cond(fields.size == paths.size * 4, (), "Invalid Git ignore record count")
    rows <- _sequence(fields.grouped(4).toVector.zip(paths).map { (row, path) =>
      for {
        _ <- Either.cond(row(3) == "./" + path.value, (), "Unexpected Git ignore path")
        disposition <- if (row(0).isEmpty && row(1).isEmpty && row(2).isEmpty)
          Right(GitIgnoreDisposition.NoRule)
        else for {
          _ <- Either.cond(row(0).nonEmpty && row(2).nonEmpty && row(1).matches("[1-9][0-9]*"), (), "Invalid Git ignore rule")
          line <- scala.util.Try(row(1).toInt).toOption.toRight("Invalid Git ignore line")
          rule = GitIgnoreRule(row(0), line, row(2))
        } yield if (row(2).startsWith("!")) GitIgnoreDisposition.IncludedByException(rule) else GitIgnoreDisposition.Excluded(rule)
      } yield GitIgnoreObservation(path, disposition)
    })
    _ <- Either.cond((exitCode == 1) == rows.forall(_.disposition == GitIgnoreDisposition.NoRule), (), "Inconsistent Git ignore exit")
  } yield rows

  def parseIndexCheck(stdout: ProcessExecutionCapture, stderr: ProcessExecutionCapture,
    exitCode: Int): Either[String, GitIndexCheck] = for {
    _ <- Either.cond(!stdout.truncated && stdout.byteCount == stdout.content.size.toLong &&
      !stderr.truncated && stderr.byteCount == stderr.content.size.toLong, (), "Incomplete Git index-check capture")
    out <- utf8(stdout.content).toRight("Invalid UTF-8 Git index-check stdout")
    err <- utf8(stderr.content).toRight("Invalid UTF-8 Git index-check stderr")
    value <- GitIndexCheck.parseText(exitCode, out, err)
  } yield value

  def parsePaths(capture: ProcessExecutionCapture): Either[String, Vector[GitPath]] = for {
    _ <- Either.cond(!capture.truncated && capture.byteCount == capture.content.size.toLong,
      (), "Incomplete Git filename capture")
    text <- utf8(capture.content).toRight("Invalid UTF-8 Git filenames")
    paths <- _paths(text)
  } yield paths

  private def _paths(text: String): Either[String, Vector[GitPath]] = for {
    fields <- _nul_fields(text)
    paths <- _sequence(fields.map(_path))
    _ <- Either.cond(paths.distinct.size == paths.size, (), "Duplicate changed Git filename")
  } yield paths

  private def _oid(text: String): Either[String, GitObjectId] = GitObjectId.parseC(text).toOption.toRight("Invalid Git object ID")
  private def _path(text: String): Either[String, GitPath] = GitPath.parseC(text).toOption.toRight("Invalid Git filename")
  private def _line(text: String): Either[String, String] =
    Either.cond(text.endsWith("\n") && !text.dropRight(1).contains('\n') && !text.contains('\r') && !text.contains('\u0000'),
      text.dropRight(1), "Expected one Git output line")
  private def _lines(text: String): Either[String, Vector[String]] =
    if (text.isEmpty) Right(Vector.empty)
    else if (text.endsWith("\n")) Right(text.dropRight(1).split("\n", -1).toVector)
    else Left("Missing Git line terminator")
  private def _nul_fields(text: String): Either[String, Vector[String]] =
    if (text.isEmpty) Right(Vector.empty)
    else if (text.endsWith("\u0000")) Right(text.dropRight(1).split("\u0000", -1).toVector)
    else Left("Missing Git NUL terminator")
  private def _sequence[A](values: Vector[Either[String, A]]): Either[String, Vector[A]] =
    values.foldLeft[Either[String, Vector[A]]](Right(Vector.empty))((prior, next) => for { p <- prior; n <- next } yield p :+ n)

  private def _worktrees(text: String, metadata: GitProgramMetadata): Either[String, Vector[GitWorktree]] = for {
    fields <- _nul_fields(text)
    _ <- Either.cond(fields.nonEmpty && fields.last == "", (), "Missing worktree record terminator")
    records = fields.foldLeft(Vector(Vector.empty[String])) { (acc, field) =>
      if (field.isEmpty) acc :+ Vector.empty else acc.init :+ (acc.last :+ field)
    }
    _ <- Either.cond(records.last.isEmpty && records.dropRight(1).forall(_.nonEmpty), (), "Invalid worktree records")
    entries <- _sequence(records.dropRight(1).map(_worktree))
    admitted <- metadata.binding.workingDirectoryC.toOption.toRight("Unavailable Git workspace")
    _ <- Either.cond(entries.map(_.path).distinct.size == entries.size &&
      entries.exists(entry => Paths.get(entry.path) == admitted && !entry.prunable), (), "Git workspace missing from worktrees")
  } yield entries

  private def _worktree(fields: Vector[String]): Either[String, GitWorktree] = {
    def _flag_(name: String): Boolean = fields.exists(x => x == name || x.startsWith(name + " "))
    val paths = fields.filter(_.startsWith("worktree ")).map(_.substring(9))
    val heads = fields.filter(_.startsWith("HEAD ")).map(_.substring(5))
    val branches = fields.filter(_.startsWith("branch ")).map(_.substring(7))
    val bare = fields.contains("bare")
    val detached = fields.contains("detached")
    val known = fields.forall(x => x.startsWith("worktree ") || x.startsWith("HEAD ") ||
      x.startsWith("branch ") || x == "bare" || x == "detached" || x == "locked" ||
      x.startsWith("locked ") || x == "prunable" || x.startsWith("prunable "))
    for {
      _ <- Either.cond(known && paths.size == 1 && fields.head == "worktree " + paths.head &&
        heads.size <= 1 && branches.size <= 1 && fields.count(_ == "bare") <= 1 &&
        fields.count(_ == "detached") <= 1 && fields.count(x => x == "locked" || x.startsWith("locked ")) <= 1 &&
        fields.count(x => x == "prunable" || x.startsWith("prunable ")) <= 1, (), "Invalid worktree fields")
      _ <- try Either.cond(paths.head.nonEmpty && Paths.get(paths.head).isAbsolute, (), "Invalid worktree path")
        catch { case NonFatal(_) => Left("Invalid worktree path") }
      head <- heads.headOption match {
        case Some(value) => _oid(value).map(Some(_))
        case None => Right(None)
      }
      branch <- branches.headOption match {
        case Some(value) if value.startsWith("refs/heads/") =>
          GitBranchName.parseC(value.substring(11)).toOption.map(Some(_)).toRight("Invalid worktree branch")
        case Some(_) => Left("Invalid worktree branch")
        case None => Right(None)
      }
      _ <- Either.cond(if (bare) head.isEmpty && branch.isEmpty && !detached
        else head.nonEmpty && (branch.nonEmpty != detached), (), "Inconsistent worktree identity")
    } yield GitWorktree(paths.head, head, branch, bare, detached, _flag_("locked"), _flag_("prunable"))
  }

  private def _parse_text(kind: GitOperationKind, metadata: GitProgramMetadata, text: String): Either[String, Any] = kind match {
    case GitOperationKind.CreateManagedWorktree | GitOperationKind.ObserveManagedWorktree | GitOperationKind.RetireManagedWorktree | GitOperationKind.ReconnectManagedWorktree => Left("Managed worktree executor unavailable")
    case GitOperationKind.Branch => _line(text).flatMap(x => GitBranchName.parseC(x).toOption.map(_.value).toRight("Invalid Git branch"))
    case GitOperationKind.Root => for {
      _ <- Either.cond(text.endsWith("\n"), (), "Missing Git root terminator")
      root = text.dropRight(1)
      admitted <- metadata.binding.workingDirectoryC.toOption.toRight("Unavailable Git workspace")
      _ <- try Either.cond(root.nonEmpty && Paths.get(root).isAbsolute && Paths.get(root) == admitted, (), "Git root mismatch")
        catch { case NonFatal(_) => Left("Invalid Git root") }
    } yield root
    case GitOperationKind.RepositoryDirectories => for {
      paths <- _lines(text)
      _ <- Either.cond(paths.size == 2, (), "Invalid Git directory observation")
      common <- _git_directory(paths(0))
      worktree <- _git_directory(paths(1))
    } yield GitRepositoryDirectories(common, worktree)
    case GitOperationKind.CandidateIndexLinks => _candidate_index_links(text)
    case GitOperationKind.Worktrees => _worktrees(text, metadata)
    case GitOperationKind.Head | GitOperationKind.Tree | GitOperationKind.IndexTree | GitOperationKind.CreateCheckpoint => _line(text).flatMap(_oid)
    case GitOperationKind.RemoteTip => for {
      line <- _line(text)
      fields = line.split("\t", -1)
      _ <- Either.cond(fields.length == 2 && fields(1) == s"refs/heads/${metadata.remoteBranch.value}", (), "Unexpected Git remote reference")
      oid <- _oid(fields(0))
    } yield GitRemoteTip(metadata.remoteBranch, oid)
    case GitOperationKind.Shallow => _line(text).flatMap {
      case "true" => Right(true)
      case "false" => Right(false)
      case _ => Left("Invalid shallow observation")
    }
    case GitOperationKind.Replacements => _lines(text).flatMap(xs => _sequence(xs.map(_oid)))
    case GitOperationKind.MergeHead | GitOperationKind.TrackingTip | GitOperationKind.MergeBase => _line(text).flatMap(_oid).map(Some(_))
    case GitOperationKind.Relation => for {
      line <- _line(text)
      parts = line.split("\t", -1)
      counts <- try {
        if (parts.length == 2 && parts.forall(_.matches("[0-9]+"))) Right(GitHistoryCounts(parts(0).toLong, parts(1).toLong))
        else Left("Invalid history counts")
      } catch { case NonFatal(_) => Left("History count overflow") }
    } yield counts
    case GitOperationKind.Status => _status(text)
    case GitOperationKind.CandidateStatus => _status(text, ignoredDirectories = true)
    case GitOperationKind.UnmergedIndex => _index(text)
    case GitOperationKind.SelectedIndexChanges | GitOperationKind.TreeChanges => _tree_changes(text)
    case GitOperationKind.CommitMetadata => for {
      lines <- _lines(text)
      _ <- Either.cond(lines.size == 3, (), "Invalid commit metadata")
      commit <- _oid(lines(0))
      tree <- _oid(lines(1))
      parents <- if (lines(2).isEmpty) Right(Vector.empty) else _sequence(lines(2).split(" ", -1).toVector.map(_oid))
    } yield GitCommitMetadata(commit, tree, parents)
    case GitOperationKind.PendingPaths | GitOperationKind.CandidateIndexChanges => _paths(text)
    case GitOperationKind.PendingDiff => Right(GitDiff(text, text.linesIterator.exists(x => x.startsWith("Binary files ") || x == "GIT binary patch")))
    case GitOperationKind.BlobContent => Left("Unexpected blob decoder")
    case GitOperationKind.TreeEntries => Left("Unexpected tree-entry decoder")
    case _ => Right(())
  }

  private def _git_directory(value: String): Either[String, Path] = try {
    val path = Paths.get(value)
    Either.cond(path.isAbsolute && Files.isDirectory(path) && path.toRealPath() == path, path,
      "Noncanonical Git directory")
  } catch { case NonFatal(_) => Left("Invalid Git directory") }

  private def _candidate_index_links(text: String): Either[String, Vector[GitPath]] = for {
    rows <- _nul_fields(text)
    entries <- _sequence(rows.map { row =>
      val tab = row.indexOf('\t')
      val fields = row.take(tab.max(0)).split(" ", -1)
      for {
        _ <- Either.cond(tab >= 0 && fields.length == 4 && fields(0) == "H" && fields(3) == "0" &&
          Set("100644", "100755", "120000", "160000").contains(fields(1)), (), "Unsupported candidate Git index entry")
        _ <- _oid(fields(2))
        path <- _path(row.drop(tab + 1))
      } yield (fields(1), path)
    })
    _ <- Either.cond(entries.map(_._2).distinct.size == entries.size, (), "Duplicate candidate Git index path")
  } yield entries.collect { case ("160000", path) => path }

  private def _tree_entries(text: String, paths: Vector[GitPath], oidlength: Int): Either[String, Vector[GitSelectedTreeEntry]] = for {
    fields <- _nul_fields(text)
    _ <- Either.cond(fields.size <= paths.size, (), "Unexpected Git tree-entry count")
    entries <- _sequence(fields.map { row =>
      val tab = row.indexOf('\t')
      if (tab < 0) Left("Missing Git tree-entry separator")
      else {
        val header = row.take(tab).split(" ", -1)
        for {
          _ <- Either.cond(header.length == 3 && Set("100644", "100755").contains(header(0)) &&
            header(1) == "blob", (), "Unsupported Git tree-entry metadata")
          blob <- _oid(header(2))
          _ <- Either.cond(blob.value.length == oidlength && !blob.value.forall(_ == '0'), (), "Invalid Git tree-entry object ID")
          path <- _path(row.drop(tab + 1))
          _ <- Either.cond(paths.contains(path), (), "Unexpected Git tree-entry path")
        } yield path -> GitRegularTreeEntry(header(0), blob)
      }
    })
    _ <- Either.cond(entries.map(_._1).distinct.size == entries.size, (), "Duplicate Git tree-entry path")
    present = entries.toMap
  } yield paths.map(path => GitSelectedTreeEntry(path, present.get(path)))

  private def _status(text: String, ignoredDirectories: Boolean = false): Either[String, Vector[GitStatusEntry]] = _nul_fields(text).flatMap { fields =>
    @scala.annotation.tailrec
    def _loop_(remaining: Vector[String], entries: Vector[GitStatusEntry]): Either[String, Vector[GitStatusEntry]] =
      if (remaining.isEmpty) Right(entries)
      else {
        val header = remaining.head
        if (header.length < 4 || header(2) != ' ') Left("Invalid porcelain status header")
        else {
          val pair = header.take(2)
          val valid = unmergedPairs.contains(pair) || pair == "??" || pair == "!!" || pair == "D " ||
            ("MTARC".contains(pair(0)) && " MTD".contains(pair(1))) ||
            (pair(0) == ' ' && "AMTDRC".contains(pair(1)))
          val renamed = pair.exists(c => c == 'R' || c == 'C')
          val entry = for {
            _ <- Either.cond(valid && (!renamed || remaining.size >= 2), (), "Invalid porcelain status pair")
            raw = header.drop(3)
            path <- _path(if (ignoredDirectories && pair == "!!") raw.stripSuffix("/") else raw)
            source <- if (renamed) _path(remaining(1)).map(Some(_)) else Right(None)
          } yield GitStatusEntry(pair(0), pair(1), path, source)
          entry match {
            case Left(error) => Left(error)
            case Right(value) => _loop_(remaining.drop(if (renamed) 2 else 1), entries :+ value)
          }
        }
      }
    _loop_(fields, Vector.empty)
  }

  private def _index(text: String): Either[String, Vector[GitIndexEntry]] = for {
    fields <- _nul_fields(text)
    entries <- _sequence(fields.map { row =>
      val tab = row.indexOf('\t')
      if (tab < 0) Left("Missing unmerged index separator")
      else {
        val header = row.take(tab).split(" ", -1)
        for {
          _ <- Either.cond(header.length == 3 && header(0).matches("[0-7]{6}") && Set("1", "2", "3").contains(header(2)), (), "Invalid unmerged index header")
          blob <- _oid(header(1))
          path <- _path(row.drop(tab + 1))
          stage = header(2) match { case "1" => GitIndexStage.Base; case "2" => GitIndexStage.Local; case _ => GitIndexStage.Remote }
        } yield GitIndexEntry(header(0), blob, stage, path)
      }
    })
    _ <- Either.cond(entries.map(x => x.path -> x.stage).distinct.size == entries.size, (), "Duplicate unmerged index stage")
  } yield entries

  private def _tree_changes(text: String): Either[String, Vector[GitTreeChange]] = for {
    fields <- _nul_fields(text)
    _ <- Either.cond(fields.size % 2 == 0, (), "Incomplete Git raw diff record")
    entries <- _sequence(fields.grouped(2).map { record =>
      val header = record(0).split(" ", -1)
      for {
        _ <- Either.cond(header.length == 5 && header(0).matches(":[0-7]{6}") && header(1).matches("[0-7]{6}") &&
          Set("A", "D", "M", "T").contains(header(4)), (), "Invalid Git raw diff metadata")
        oldid <- _oid(header(2))
        newid <- _oid(header(3))
        _ <- Either.cond(oldid.value.length == newid.value.length, (), "Mixed Git raw diff object lengths")
        oldmode = header(0).drop(1)
        newmode = header(1)
        oldzero = oldid.value.forall(_ == '0')
        newzero = newid.value.forall(_ == '0')
        _ <- Either.cond(oldzero == (oldmode == "000000") && newzero == (newmode == "000000"), (), "Inconsistent Git raw diff absent object")
        _ <- Either.cond(header(4) match {
          case "A" => oldzero && !newzero
          case "D" => !oldzero && newzero
          case _ => !oldzero && !newzero
        }, (), "Inconsistent Git raw diff status")
        path <- _path(record(1))
      } yield GitTreeChange(oldmode, newmode, if (oldzero) None else Some(oldid),
        if (newzero) None else Some(newid), header(4), path)
    }.toVector)
    _ <- Either.cond(entries.map(_.path).distinct.size == entries.size, (), "Duplicate Git raw diff filename")
  } yield entries
}
