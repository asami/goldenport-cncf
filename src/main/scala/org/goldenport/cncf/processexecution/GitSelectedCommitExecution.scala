package org.goldenport.cncf.processexecution

import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext

/*
 * @since   Oct. 24, 2026
 *  version Oct. 29, 2026
 * @version Nov. 21, 2026
 * @author  ASAMI, Tomoharu
 */
private[cncf] object GitSelectedCommitExecution {
  def executeC[A](context: ExecutionContext, target: GitTarget, operation: GitOperation[A],
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[GitExecutionResult[A]] =
    GitExecutionAdmission.resolveC(context, target, operation).flatMap { execution =>
      if (GitManagedWorktreeExecution.isManaged(operation.kind))
        GitManagedWorktreeExecution.executeC(context, target, operation, execution, run)
      else if (GitPurposeCandidateExecution.isPurpose(operation.kind))
        GitPurposeCandidateExecution.executeC(context, target, operation, execution, run)
      else if (operation.kind == GitOperationKind.CheckIgnore) {
        val request = execution.request.copy(input = ProcessExecutionInput.Bytes(
          GitProgramDefinition.ignoreInput(execution.definition._git_metadata.get)))
        val selected = execution.copy(request = request)
        for {
          _ <- request.validateC
          _ <- selected.definition.validateRequestC(request, selected.effectiveLimits)
          result <- run(selected)
        } yield GitExecutionAdmission.decode(target, operation, selected, result)
      } else if (operation.kind != GitOperationKind.CommitSelected)
        run(execution).map(GitExecutionAdmission.decode(target, operation, execution, _))
      else for {
        probe <- ProcessProgramDefinition.gitSelectionProbeC(execution.definition)
        receipt <- _run_c(execution, probe, run)
        result <- _prepare_c(target, operation, execution, receipt, run)
      } yield result
    }

  private def _prepare_c[A](target: GitTarget, operation: GitOperation[A], execution: ResolvedProcessExecution,
    receipt: ProcessExecutionResult, run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]
  ): Consequence[GitExecutionResult[A]] = {
    val parsed = for {
      _ <- _complete_success(receipt)
      paths <- GitOutputParser.parsePaths(receipt.stdout).left.map(GitExecutionOutcome.InvalidOutput.apply)
      _ <- Either.cond(paths.nonEmpty && paths.size <= 256, (),
        GitExecutionOutcome.InvalidOutput("Expected one to 256 changed Git filenames"))
      scopes = execution.definition._git_metadata.get.selectedPaths
      _ <- Either.cond(paths.forall(path => scopes.exists(scope =>
        path == scope || path.value.startsWith(scope.value + "/"))), (),
        GitExecutionOutcome.InvalidOutput("Changed Git filename outside admitted selection"))
    } yield paths
    parsed match {
      case Left(outcome) => Consequence.success(GitExecutionResult[A](target, operation, outcome, None, receipt, Vector.empty))
      case Right(paths) => for {
        clean <- ProcessProgramDefinition.gitSelectedWorktreeProbeC(execution.definition, paths)
        checked <- _run_c(execution, clean, run)
        result <- _complete_success(checked).flatMap { _ =>
          Either.cond(checked.stdout.content.isEmpty && checked.stderr.content.isEmpty, (),
            GitExecutionOutcome.InvalidOutput("Unexpected Git worktree-check output"))
        } match {
          case Left(outcome) => Consequence.success(GitExecutionResult[A](target, operation, outcome, None, checked, paths))
          case Right(_) => for {
            narrowed <- ProcessProgramDefinition.narrowGitSelectedCommitC(execution.definition, paths)
            admitted = execution.copy(definition = narrowed, request = execution.request.copy(arguments = Vector.empty))
            committed <- _run_c(execution, narrowed, run)
          } yield GitExecutionAdmission.decode(target, operation, admitted, committed)
        }
      } yield result
    }
  }

  private def _run_c(execution: ResolvedProcessExecution, definition: ProcessProgramDefinition,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[ProcessExecutionResult] = {
    val narrowed = execution.copy(definition = definition, request = execution.request.copy(arguments = Vector.empty))
    for {
      _ <- narrowed.request.validateC
      _ <- ProcessArgumentTemplate(narrowed.effectiveArguments.map(ProcessArgumentSlot.Literal.apply)).validateC
      _ <- definition.validateRequestC(narrowed.request, narrowed.effectiveLimits)
      // Fixed runtime arguments retain the inherited finite count/byte ceilings too.
      _ <- ProcessArgumentPolicy(Vector.empty, permittedArgumentVectors = Set(narrowed.effectiveArguments))
        .validateC(narrowed.effectiveArguments, narrowed.effectiveLimits)
      result <- run(narrowed)
    } yield result
  }

  private def _complete_success(result: ProcessExecutionResult): Either[GitExecutionOutcome, Unit] =
    result.termination match {
      case ProcessExecutionTermination.Exited(code) =>
        if (result.stdout.truncated || result.stdout.byteCount != result.stdout.content.size.toLong ||
          result.stderr.truncated || result.stderr.byteCount != result.stderr.content.size.toLong)
          Left(GitExecutionOutcome.InvalidOutput("Incomplete Git selected-commit preparation capture"))
        else if (code != 0) Left(GitExecutionOutcome.Failed(code))
        else Right(())
      case termination => Left(GitExecutionOutcome.Incomplete(termination))
    }
}

/** A fixed host-declared destination; retries after a mutation require observation. */
private[cncf] object GitManagedWorktreeExecution {
  import java.nio.file.{Files, LinkOption, Path, Paths}
  import org.goldenport.cncf.workspace.WorkspacePermission
  import org.goldenport.cncf.workspace.WorkspaceRelativePath.*

  def isManaged(kind: GitOperationKind): Boolean =
    kind == GitOperationKind.CreateManagedWorktree || kind == GitOperationKind.ObserveManagedWorktree ||
      kind == GitOperationKind.RetireManagedWorktree || kind == GitOperationKind.ReconnectManagedWorktree

  def admissibleStep(kind: GitOperationKind, args: Vector[String]): Boolean = {
    val read = args match {
      case Vector("rev-parse", "--show-toplevel") | Vector("worktree", "list", "--porcelain", "-z") |
          Vector("rev-parse", "--path-format=absolute", "--git-common-dir") => true
      case Vector("-C", _, "rev-parse", "--path-format=absolute", "--git-common-dir", "--absolute-git-dir") |
          Vector("--no-optional-locks", "-C", _, "-c", "core.fileMode=true", "status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignored=matching", "--ignore-submodules=none") |
          Vector("--no-optional-locks", "-C", _, "ls-files", "-v", "--stage", "-z") |
          Vector("-C", _, "rev-parse", "--show-toplevel") |
          Vector("-C", _, "rev-parse", "--path-format=absolute", "--git-common-dir") |
          Vector("-C", _, "symbolic-ref", "--quiet", "HEAD") |
          Vector("-C", _, "rev-parse", "--verify", "HEAD^{commit}") => true
      case _ => false
    }
    val create = args match {
      case Vector("remote", "get-url", "--all", _) | Vector("ls-remote", "--exit-code", "--heads", "--", _, _) |
          Vector("cat-file", "-t", _) | Vector("show-ref", "--verify", "--quiet", _) |
          Vector("worktree", "add", "-b", _, "--", _, _) => true
      case _ => false
    }
    val remove = args match {
      case Vector("worktree", "remove", "--", _) => true
      case _ => false
    }
    isManaged(kind) && (read || (kind == GitOperationKind.CreateManagedWorktree && create) ||
      (kind == GitOperationKind.RetireManagedWorktree && remove))
  }

  def executeC[A](context: ExecutionContext, target: GitTarget, operation: GitOperation[A],
    execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[GitExecutionResult[A]] = {
    operation match {
      case op: GitOperation.CreateIdentifiedManagedWorktree =>
        return _create_identified_c(context, target, op, execution, run).asInstanceOf[Consequence[GitExecutionResult[A]]]
      case op: GitOperation.RetireManagedWorktree =>
        return _retire_c(context, target, op, execution, run).asInstanceOf[Consequence[GitExecutionResult[A]]]
      case op: GitOperation.ReconnectManagedWorktree =>
        return _reconnect_c(context, target, op, execution, run).asInstanceOf[Consequence[GitExecutionResult[A]]]
      case _ => ()
    }
    val (selection, expected, create) = operation match {
      case GitOperation.CreateManagedWorktree(s, oid) => (s, oid, true)
      case GitOperation.ObserveManagedWorktree(s, oid) => (s, oid, false)
      case _ => return GitProgramDefinition.invalidC
    }
    val metadata = execution.definition._git_metadata.get
    for {
      admission <- context.workspaceExecutionAdmissionOption.map(Consequence.success)
        .getOrElse(Consequence.serviceUnavailable("Managed worktree workspace admission unavailable"))
      parent <- admission.admitC(context.cncfCore.scope, selection.destination,
        if (create) WorkspacePermission.Manage else WorkspacePermission.ReadOnly)
      source <- metadata.binding.workingDirectoryC
      root <- parent.workingDirectoryC
      destination <- parent.resolveRelativeC(selection.relativePath)
      _ <- _admit_path_c(source, root, destination, selection)
      rootreceipt <- _good_c(execution, run, Vector("rev-parse", "--show-toplevel"))
      _ <- _require_c(_text(rootreceipt).contains(source.toString + "\n"), "Managed worktree source is not the admitted repository root")
      result <- if (!create) _observe_c(execution, run, source, destination, selection, expected).map { receipt =>
        GitExecutionResult(target, operation, GitExecutionOutcome.Succeeded,
          Some(GitManagedWorktreeObservation(selection, expected).asInstanceOf[A]), receipt)
      } else for {
        configured <- _good_c(execution, run, Vector("remote", "get-url", "--all", metadata.remote))
        _ <- _require_c(_text(configured).contains(metadata.endpoint + "\n"), "Managed worktree remote configuration differs")
        remote <- _good_c(execution, run, Vector("ls-remote", "--exit-code", "--heads", "--", metadata.endpoint,
          s"refs/heads/${metadata.remoteBranch.value}"))
        _ <- _require_c(_text(remote).contains(s"${expected.value}\trefs/heads/${metadata.remoteBranch.value}\n"),
          "Managed worktree remote tip differs from the expected commit")
        obj <- _good_c(execution, run, Vector("cat-file", "-t", expected.value))
        _ <- _require_c(_text(obj).contains("commit\n"), "Managed worktree base is not an available commit")
        ref <- _step_c(execution, run, Vector("show-ref", "--verify", "--quiet", s"refs/heads/${selection.branch.value}"))
        _ <- _require_c(_complete(ref) && ref.termination == ProcessExecutionTermination.Exited(1),
          "Managed worktree branch exists or cannot be checked")
        _ <- _disjoint_c(execution, run, destination)
        _ <- _no_repository_ancestors_c(destination)
        _ <- _absent_c(destination)
        _ <- parent.workingDirectoryC
        checked <- parent.resolveRelativeC(selection.relativePath)
        _ <- _require_c(checked == destination, "Managed worktree destination changed")
        _ <- _disjoint_c(execution, run, destination)
        _ <- _no_repository_ancestors_c(destination)
        _ <- _absent_c(destination)
        receipt <- _mutation_c(execution, run, target, selection, expected, Vector("worktree", "add", "-b", selection.branch.value,
          "--", destination.toString, expected.value))
      } yield {
        val observed = if (_success(receipt)) parent.workingDirectoryC.flatMap(_ =>
          _observe_c(execution, run, source, destination, selection, expected)).toOption else None
        if (observed.nonEmpty) GitExecutionResult(target, operation, GitExecutionOutcome.Succeeded,
          Some(GitManagedWorktreeObservation(selection, expected).asInstanceOf[A]), receipt)
        else GitExecutionResult[A](target, operation, GitExecutionOutcome.ConflictObservationRequired, None, receipt)
      }
    } yield result
  }


  // The marker belongs to the private Git administrative directory, never the worktree.
  private val _instance_marker = "cncf-managed-instance"
  private val _busy_files = Vector("locked", "index.lock", "HEAD.lock", "MERGE_HEAD", "CHERRY_PICK_HEAD",
    "REVERT_HEAD", "REBASE_HEAD", "BISECT_LOG", "sequencer", "rebase-merge", "rebase-apply")

  private def _managed_paths_c(context: ExecutionContext, execution: ResolvedProcessExecution,
    selection: GitManagedWorktreeSelection, permission: WorkspacePermission,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[(Path, Path)] = for {
    admission <- context.workspaceExecutionAdmissionOption.map(Consequence.success)
      .getOrElse(Consequence.serviceUnavailable("Managed worktree workspace admission unavailable"))
    parent <- admission.admitC(context.cncfCore.scope, selection.destination, permission)
    source <- execution.definition._git_metadata.get.binding.workingDirectoryC
    root <- parent.workingDirectoryC
    destination <- parent.resolveRelativeC(selection.relativePath)
    _ <- _admit_path_c(source, root, destination, selection)
    sourceRoot <- _good_c(execution, run, Vector("rev-parse", "--show-toplevel"))
    _ <- _require_c(_text(sourceRoot).contains(source.toString + "\n"), "Managed worktree source differs")
  } yield (source, destination)

  private def _entries_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[(Vector[GitWorktree], ProcessExecutionResult)] = for {
    receipt <- _good_c(execution, run, Vector("worktree", "list", "--porcelain", "-z"))
    entries <- GitOutputParser.parse(GitOperation.Worktrees, execution.definition._git_metadata.get, receipt.stdout, 0) match {
      case Right(value) => Consequence.success(value)
      case Left(_) => Consequence.stateConflict("Managed worktree listing is incomplete or invalid")
    }
  } yield (entries, receipt)

  private def _directories_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], destination: Path): Consequence[GitRepositoryDirectories] = for {
    receipt <- _good_c(execution, run, Vector("-C", destination.toString, "rev-parse", "--path-format=absolute", "--git-common-dir", "--absolute-git-dir"))
    dirs <- GitOutputParser.parse(GitOperation.RepositoryDirectories, execution.definition._git_metadata.get, receipt.stdout, 0) match {
      case Right(value) => Consequence.success(value)
      case Left(_) => Consequence.stateConflict("Managed worktree directories are incomplete or invalid")
    }
  } yield dirs

  private def _link_c(path: Path, prefix: String): Consequence[Path] = try {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Consequence.stateConflict("Managed worktree link is unavailable")
    else {
      val stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
      val bytes = try stream.readNBytes(4097) finally stream.close()
      val text = java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString.stripSuffix("\n")
      if (bytes.length > 4096 || !text.startsWith(prefix) || text.exists(_.isControl))
        Consequence.stateConflict("Managed worktree link is invalid")
      else Consequence.success(path.getParent.resolve(text.drop(prefix.length)).normalize())
    }
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed worktree link is unavailable") }

  private def _linked_c(source: Path, destination: Path, dirs: GitRepositoryDirectories,
    execution: ResolvedProcessExecution, run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[Unit] = for {
    common <- _good_c(execution, run, Vector("rev-parse", "--path-format=absolute", "--git-common-dir"))
    _ <- _require_c(_text(common).contains(dirs.common.toString + "\n"), "Managed worktree common directory differs")
    _ <- try _require_c(dirs.common.toRealPath() == dirs.common && dirs.worktree.toRealPath() == dirs.worktree &&
      dirs.worktree.getParent == dirs.common.resolve("worktrees") && source.toRealPath() == source &&
      Files.isRegularFile(dirs.worktree.resolve("index"), LinkOption.NOFOLLOW_LINKS), "Managed worktree administrative directory differs")
      catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed worktree administration unavailable") }
    forward <- _link_c(destination.resolve(".git"), "gitdir: ")
    back <- _link_c(dirs.worktree.resolve("gitdir"), "")
    _ <- _require_c(forward == dirs.worktree && back == destination.resolve(".git"), "Managed worktree linkage differs")
  } yield ()

  private def _marker_value_c(path: Path): Consequence[String] = try {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Consequence.stateConflict("Managed instance marker unavailable")
    else {
      val stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
      val bytes = try stream.readNBytes(34) finally stream.close()
      val value = new String(bytes, java.nio.charset.StandardCharsets.US_ASCII)
      if (value.matches("[0-9a-f]{32}\n")) Consequence.success(value)
      else Consequence.stateConflict("Managed instance marker malformed")
    }
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed instance marker unavailable") }

  private def _token_c(source: Path, destination: Path, dirs: GitRepositoryDirectories): Consequence[String] = try {
    val marker = dirs.worktree.resolve(_instance_marker)
    _marker_value_c(marker).flatMap { nonce =>
      val paths = Vector(source, dirs.common, dirs.worktree, destination, destination.resolve(".git"),
        dirs.worktree.resolve("gitdir"), marker)
      val keys = paths.map { path =>
        val attrs = Files.readAttributes(path, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        Option(attrs.fileKey()).map(_.toString)
      }
      if (keys.exists(_.isEmpty)) Consequence.stateConflict("Managed instance file identity unavailable")
      else {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val value = (Vector("cncf-managed-worktree-v1", nonce) ++ paths.map(_.toString) ++ keys.flatten)
          .map(x => s"${x.getBytes(java.nio.charset.StandardCharsets.UTF_8).length}:$x").mkString
        Consequence.success(digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)).map(x => f"${x & 0xff}%02x").mkString)
      }
    }
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed instance identity unavailable") }

  /** Recheck the physical identity on every scoped use without launching Git. */
  private[cncf] def verifyBoundC(source: org.goldenport.cncf.workspace.WorkspaceBinding,
    parent: org.goldenport.cncf.workspace.WorkspaceBinding, destination: Path,
    instance: GitManagedWorktreeInstance): Consequence[Unit] = try {
    for {
    sourceRoot <- source.workingDirectoryC
    selected <- parent.resolveRelativeC(instance.selection.relativePath)
    _ <- _require_c(selected == destination && Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS) &&
      destination.toRealPath() == destination, "Managed provider root differs")
    admin <- _link_c(destination.resolve(".git"), "gitdir: ")
    _ <- _require_c(admin.getParent != null && admin.getParent.getFileName.toString == "worktrees",
      "Managed provider administration differs")
    common = admin.getParent.getParent
    _ <- _require_c(common != null && admin.toRealPath() == admin && common.toRealPath() == common &&
      Files.isRegularFile(admin.resolve("index"), LinkOption.NOFOLLOW_LINKS), "Managed provider administration unavailable")
    back <- _link_c(admin.resolve("gitdir"), "")
    _ <- _require_c(back == destination.resolve(".git"), "Managed provider backlink differs")
    commonLink <- _link_c(admin.resolve("commondir"), "")
    _ <- _require_c(commonLink == common, "Managed provider common directory differs")
    sourceAdmin <- _source_admin_c(sourceRoot)
    _ <- _require_c(sourceAdmin.toRealPath() == sourceAdmin, "Managed source administration differs")
    sourceCommon <- if (Files.exists(sourceAdmin.resolve("commondir"), LinkOption.NOFOLLOW_LINKS))
      _link_c(sourceAdmin.resolve("commondir"), "") else Consequence.success(sourceAdmin)
    _ <- _require_c(sourceCommon == common, "Managed source common directory differs")
    token <- _token_c(sourceRoot, destination, GitRepositoryDirectories(common, admin))
    _ <- _require_c(token == instance.token, "Managed provider instance differs")
    branch <- try {
      val in = Files.newInputStream(admin.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS)
      val bytes = try in.readNBytes(4097) finally in.close()
      if (bytes.length > 4096) Consequence.stateConflict("Managed provider HEAD is invalid")
      else Consequence.success(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
    } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed provider HEAD unavailable") }
    _ <- _require_c(branch == s"ref: refs/heads/${instance.selection.branch.value}\n", "Managed provider branch differs")
    _ <- source.workingDirectoryC.map(_ => ())
    _ <- parent.workingDirectoryC.map(_ => ())
    } yield ()
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed provider identity unavailable") }

  private def _source_admin_c(root: Path): Consequence[Path] = {
    val marker = root.resolve(".git")
    if (Files.isDirectory(marker, LinkOption.NOFOLLOW_LINKS)) Consequence.success(marker)
    else _link_c(marker, "gitdir: ")
  }

  private[cncf] def boundGuardC(source: org.goldenport.cncf.workspace.WorkspaceBinding,
    parent: org.goldenport.cncf.workspace.WorkspaceBinding, destination: Path,
    instance: GitManagedWorktreeInstance): Consequence[() => Consequence[Unit]] = try {
    for {
      root <- source.workingDirectoryC
      marker = root.resolve(".git")
      attrs = Files.readAttributes(marker, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      key <- Option(attrs.fileKey()).map(Consequence.success).getOrElse(Consequence.stateConflict("Managed source identity unavailable"))
      admin <- _source_admin_c(root)
      adminAttrs = Files.readAttributes(admin, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      adminKey <- Option(adminAttrs.fileKey()).map(Consequence.success).getOrElse(Consequence.stateConflict("Managed source administration unavailable"))
      _ <- verifyBoundC(source, parent, destination, instance)
    } yield () => try {
      val current = Files.readAttributes(marker, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      val currentAdmin = _source_admin_c(root)
      val sameAdmin = currentAdmin.toOption.contains(admin) &&
        Option(Files.readAttributes(admin, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS).fileKey()).contains(adminKey)
      if (Option(current.fileKey()).contains(key) && sameAdmin) verifyBoundC(source, parent, destination, instance)
      else Consequence.stateConflict("Managed source identity changed")
    } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed source identity unavailable") }
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed source identity unavailable") }

  private def _stamp_c(dirs: GitRepositoryDirectories): Consequence[Unit] = try {
    val marker = dirs.worktree.resolve(_instance_marker)
    val value = java.util.UUID.randomUUID().toString.replace("-", "") + "\n"
    val out = Files.newOutputStream(marker, java.nio.file.StandardOpenOption.CREATE_NEW,
      java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    try out.write(value.getBytes(java.nio.charset.StandardCharsets.US_ASCII)) finally out.close()
    Consequence.unit
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed instance could not be stamped") }

  private def _safe_metadata_c(dirs: GitRepositoryDirectories): Consequence[Unit] = try {
    _require_c(_busy_files.forall(x => Files.notExists(dirs.worktree.resolve(x), LinkOption.NOFOLLOW_LINKS)) &&
      Files.notExists(dirs.common.resolve("config.lock"), LinkOption.NOFOLLOW_LINKS) &&
      Files.notExists(dirs.common.resolve("packed-refs.lock"), LinkOption.NOFOLLOW_LINKS), "Managed worktree is locked or in use")
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed worktree lock state unavailable") }

  private def _inspected_c(context: ExecutionContext, execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], instance: GitManagedWorktreeInstance,
    expected: GitObjectId, permission: WorkspacePermission, requireSafe: Boolean): Consequence[(Path, Path, GitRepositoryDirectories, String, ProcessExecutionResult)] = for {
    paths <- _managed_paths_c(context, execution, instance.selection, permission, run)
    (source, destination) = paths
    listing <- _entries_c(execution, run)
    _ <- _require_c(listing._1.exists(x => Paths.get(x.path) == destination && (!requireSafe || !x.locked) && !x.prunable), "Managed worktree registration is missing or locked")
    observed <- _observe_c(execution, run, source, destination, instance.selection, expected)
    dirs <- _directories_c(execution, run, destination)
    _ <- _linked_c(source, destination, dirs, execution, run)
    _ <- if (requireSafe) _safe_metadata_c(dirs) else Consequence.unit
    token <- _token_c(source, destination, dirs)
  } yield (source, destination, dirs, token, observed)

  private def _create_identified_c(context: ExecutionContext, target: GitTarget,
    op: GitOperation.CreateIdentifiedManagedWorktree, execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[GitExecutionResult[GitManagedWorktreeInstance]] = {
    val original = GitOperation.CreateManagedWorktree(op.selection, op.expected)
    executeC(context, target, original, execution, run).map { created =>
      val identity = if (created.outcome == GitExecutionOutcome.Succeeded) (for {
        paths <- _managed_paths_c(context, execution, op.selection, WorkspacePermission.Manage, run)
        (source, destination) = paths
        _ <- _observe_c(execution, run, source, destination, op.selection, op.expected)
        dirs <- _directories_c(execution, run, destination)
        _ <- _linked_c(source, destination, dirs, execution, run)
        _ <- _safe_metadata_c(dirs)
        _ <- _stamp_c(dirs)
        token <- _token_c(source, destination, dirs)
      } yield GitManagedWorktreeInstance(target.workspaceId, op.selection, token)).toOption else None
      val outcome = if (identity.nonEmpty) GitExecutionOutcome.Succeeded else GitExecutionOutcome.ConflictObservationRequired
      GitExecutionResult(target, op, outcome, identity, created.processResult)
    }
  }

  private def _reconnect_c(context: ExecutionContext, target: GitTarget,
    op: GitOperation.ReconnectManagedWorktree, execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[GitExecutionResult[GitManagedWorktreeReconnect]] = for {
    paths <- _managed_paths_c(context, execution, op.instance.selection, WorkspacePermission.ReadOnly, run)
    listing <- _entries_c(execution, run)
    result <- if (!listing._1.exists(x => Paths.get(x.path) == paths._2)) {
      _require_c(Files.notExists(paths._2, LinkOption.NOFOLLOW_LINKS), "Managed worktree path exists without registration")
        .map(_ => GitExecutionResult[GitManagedWorktreeReconnect](target, op, GitExecutionOutcome.Succeeded, Some(GitManagedWorktreeReconnect.AbsentUnattributed), listing._2))
    } else for {
      _ <- _require_c(listing._1.exists(x => Paths.get(x.path) == paths._2 && !x.bare && !x.prunable),
        "Managed worktree registration is invalid")
      _ <- try _require_c(Files.isDirectory(paths._2, LinkOption.NOFOLLOW_LINKS) && paths._2.toRealPath() == paths._2,
        "Managed worktree root unavailable") catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed worktree root unavailable") }
      root <- _good_c(execution, run, Vector("-C", paths._2.toString, "rev-parse", "--show-toplevel"))
      _ <- _require_c(_text(root).contains(paths._2.toString + "\n"), "Managed worktree root differs")
      dirs <- _directories_c(execution, run, paths._2)
      _ <- _linked_c(paths._1, paths._2, dirs, execution, run)
      token <- _token_c(paths._1, paths._2, dirs)
      answer <- if (token != op.instance.token) Consequence.success(
        GitExecutionResult[GitManagedWorktreeReconnect](target, op, GitExecutionOutcome.Succeeded,
          Some(GitManagedWorktreeReconnect.DifferentInstance), listing._2))
      else _observe_c(execution, run, paths._1, paths._2, op.instance.selection, op.expected).map(receipt =>
        GitExecutionResult[GitManagedWorktreeReconnect](target, op, GitExecutionOutcome.Succeeded,
          Some(GitManagedWorktreeReconnect.Present(op.instance)), receipt))
    } yield answer
  } yield result

  private def _retire_c(context: ExecutionContext, target: GitTarget,
    op: GitOperation.RetireManagedWorktree, execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[GitExecutionResult[Unit]] = for {
    first <- _inspected_c(context, execution, run, op.instance, op.expected, WorkspacePermission.Manage, true)
    _ <- _require_c(first._4 == op.instance.token, "Managed worktree instance differs")
    index <- _good_c(execution, run, Vector("--no-optional-locks", "-C", first._2.toString, "ls-files", "-v", "--stage", "-z"))
    _ <- _require_c(index.stderr.content.isEmpty, "Managed worktree index observation produced diagnostics")
    _ <- GitOutputParser.parse(GitOperation.CandidateIndexLinks, execution.definition._git_metadata.get, index.stdout, 0) match {
      case Right(_) => Consequence.unit
      case Left(_) => Consequence.stateConflict("Managed worktree index is hidden or ambiguous")
    }
    status <- _good_c(execution, run, Vector("--no-optional-locks", "-C", first._2.toString, "-c", "core.fileMode=true", "status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignored=matching", "--ignore-submodules=none"))
    _ <- _require_c(status.stdout.content.isEmpty && status.stderr.content.isEmpty, "Managed worktree contains changes, untracked files or diagnostics")
    last <- _inspected_c(context, execution, run, op.instance, op.expected, WorkspacePermission.Manage, true)
    _ <- _require_c(last._2 == first._2 && last._3 == first._3 && last._4 == op.instance.token, "Managed worktree identity changed")
    narrowed <- _prepare_step_c(execution, Vector("worktree", "remove", "--", last._2.toString))
    receipt <- {
      val result = try run(narrowed) catch { case scala.util.control.NonFatal(error) => Consequence.Failure(org.goldenport.Conclusion.fromThrowable(error)) }
      result match {
        case success @ Consequence.Success(_) => success
        case Consequence.Failure(original) => Consequence.Failure(org.goldenport.Conclusion.fromThrowable(
          new GitManagedWorktreeRetirementMissingReceipt(target, op.instance, op.expected, original)))
      }
    }
  } yield {
    val absent = if (_success(receipt)) try _entries_c(execution, run).toOption.exists { x =>
      !x._1.exists(e => Paths.get(e.path) == last._2) && Files.notExists(last._2, LinkOption.NOFOLLOW_LINKS) &&
        Files.notExists(last._3.worktree, LinkOption.NOFOLLOW_LINKS)
    } catch { case scala.util.control.NonFatal(_) => false } else false
    val outcome = if (absent) GitExecutionOutcome.Succeeded else GitExecutionOutcome.ConflictObservationRequired
    GitExecutionResult(target, op, outcome, if (absent) Some(()) else None, receipt)
  }

  private def _observe_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], source: Path, destination: Path,
    selection: GitManagedWorktreeSelection, expected: GitObjectId): Consequence[ProcessExecutionResult] = for {
    actualsource <- execution.definition._git_metadata.get.binding.workingDirectoryC
    _ <- _require_c(actualsource == source, "Managed worktree source binding changed")
    list <- _good_c(execution, run, Vector("worktree", "list", "--porcelain", "-z"))
    entries <- GitOutputParser.parse(GitOperation.Worktrees, execution.definition._git_metadata.get, list.stdout, 0) match {
      case Right(value) => Consequence.success(value)
      case Left(_) => Consequence.stateConflict("Managed worktree listing is incomplete or invalid")
    }
    _ <- _require_c(entries.exists(x => Paths.get(x.path) == destination && !x.bare && !x.prunable && !x.detached &&
      x.branch.contains(selection.branch) && x.head.contains(expected)), "Managed worktree identity differs")
    _ <- try _require_c(Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS) &&
      destination.toRealPath() == destination, "Managed worktree root is unavailable")
      catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed worktree root is unavailable") }
    root <- _good_c(execution, run, Vector("-C", destination.toString, "rev-parse", "--show-toplevel"))
    _ <- _require_c(_text(root).contains(destination.toString + "\n"), "Managed worktree root differs")
    common <- _good_c(execution, run, Vector("rev-parse", "--path-format=absolute", "--git-common-dir"))
    targetcommon <- _good_c(execution, run, Vector("-C", destination.toString, "rev-parse", "--path-format=absolute", "--git-common-dir"))
    _ <- _require_c(_text(common).nonEmpty && _text(common) == _text(targetcommon), "Managed worktree repository linkage differs")
    branch <- _good_c(execution, run, Vector("-C", destination.toString, "symbolic-ref", "--quiet", "HEAD"))
    _ <- _require_c(_text(branch).contains(s"refs/heads/${selection.branch.value}\n"), "Managed worktree branch differs")
    head <- _good_c(execution, run, Vector("-C", destination.toString, "rev-parse", "--verify", "HEAD^{commit}"))
    _ <- _require_c(_text(head).contains(expected.value + "\n"), "Managed worktree HEAD differs")
  } yield head

  private def _admit_path_c(source: Path, parent: Path, destination: Path,
    selection: GitManagedWorktreeSelection): Consequence[Unit] = {
    val segments = selection.relativePath.value.split("/").toVector
    _require_c(segments.forall(_ != ".git") && destination.startsWith(parent) && destination != parent &&
      !destination.startsWith(source) && !source.startsWith(destination), "Invalid managed worktree destination")
  }

  private def _absent_c(path: Path): Consequence[Unit] = try {
    _require_c(Files.notExists(path, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(path.getParent, LinkOption.NOFOLLOW_LINKS),
      "Managed worktree destination is occupied or its parent is unavailable")
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed worktree destination unavailable") }

  private def _disjoint_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], destination: Path): Consequence[Unit] = for {
    list <- _good_c(execution, run, Vector("worktree", "list", "--porcelain", "-z"))
    entries <- GitOutputParser.parse(GitOperation.Worktrees, execution.definition._git_metadata.get, list.stdout, 0) match {
      case Right(value) => Consequence.success(value)
      case Left(_) => Consequence.stateConflict("Managed worktree listing is incomplete or invalid")
    }
    _ <- _require_c(entries.forall { entry =>
      val path = Paths.get(entry.path).normalize()
      !destination.startsWith(path) && !path.startsWith(destination)
    }, "Managed worktree destination overlaps an existing worktree")
  } yield ()

  private def _no_repository_ancestors_c(destination: Path): Consequence[Unit] = try {
    val parents = Iterator.iterate(destination.getParent)(_.getParent).takeWhile(_ != null)
    _require_c(parents.forall(path => Files.notExists(path.resolve(".git"), LinkOption.NOFOLLOW_LINKS)),
      "Managed worktree destination is inside an existing repository")
  } catch { case scala.util.control.NonFatal(_) => Consequence.stateConflict("Managed worktree ancestors unavailable") }

  private def _require_c(value: Boolean, message: String): Consequence[Unit] =
    if (value) Consequence.unit else Consequence.stateConflict(message)

  private def _complete(result: ProcessExecutionResult): Boolean =
    !result.stdout.truncated && result.stdout.byteCount == result.stdout.content.size.toLong &&
      !result.stderr.truncated && result.stderr.byteCount == result.stderr.content.size.toLong
  private def _success(result: ProcessExecutionResult): Boolean =
    _complete(result) && result.termination == ProcessExecutionTermination.Exited(0)
  private def _text(result: ProcessExecutionResult): Option[String] = GitOutputParser.utf8(result.stdout.content)
  private def _good_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], arguments: Vector[String]): Consequence[ProcessExecutionResult] = for {
    result <- _step_c(execution, run, arguments)
    _ <- _require_c(_success(result), "Managed worktree Git observation was unsuccessful or incomplete")
  } yield result
  private def _mutation_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], target: GitTarget,
    selection: GitManagedWorktreeSelection, expected: GitObjectId,
    arguments: Vector[String]): Consequence[ProcessExecutionResult] =
    _prepare_step_c(execution, arguments).flatMap { narrowed =>
      val result = try run(narrowed) catch {
        case scala.util.control.NonFatal(error) => Consequence.Failure(org.goldenport.Conclusion.fromThrowable(error))
      }
      result match {
        case success @ Consequence.Success(_) => success
        case Consequence.Failure(original) => Consequence.Failure(org.goldenport.Conclusion.fromThrowable(
          new GitManagedWorktreeMissingReceipt(target, selection, expected, original)))
      }
    }
  private def _step_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], arguments: Vector[String]): Consequence[ProcessExecutionResult] =
    _prepare_step_c(execution, arguments).flatMap(run)

  private def _prepare_step_c(execution: ResolvedProcessExecution,
    arguments: Vector[String]): Consequence[ResolvedProcessExecution] = for {
    definition <- ProcessProgramDefinition.gitPurposeStepC(execution.definition, arguments)
    request = execution.request.copy(arguments = Vector.empty, input = ProcessExecutionInput.Empty)
    narrowed = execution.copy(definition = definition, request = request)
    _ <- definition.validateRequestC(request, execution.effectiveLimits)
    _ <- ProcessArgumentPolicy(Vector.empty, permittedArgumentVectors = Set(narrowed.effectiveArguments))
      .validateC(narrowed.effectiveArguments, execution.effectiveLimits)
  } yield narrowed

}

/** Closed purpose preparation and installation within the existing Git UoW.
  * Temporary indexes and merge inputs are execution resources, not an authority
  * or recovery ledger. Only native Git objects outlive successful preparation.
  */
private[cncf] object GitPurposeCandidateExecution {
  import cats.data.EitherT
  import cats.syntax.all.*
  import java.nio.charset.StandardCharsets.UTF_8
  import java.nio.file.{Files, LinkOption, Path}
  import scala.jdk.CollectionConverters.*
  import org.goldenport.cncf.workspace.{WorkspaceId, WorkspacePermission}

  private final case class Failure(outcome: GitExecutionOutcome, receipt: ProcessExecutionResult)
  private type Program[A] = EitherT[Consequence, Failure, A]
  private final case class Entry(mode: String, blob: GitObjectId)
  private final case class Projection(path: GitPath, mode: String, content: Option[String], indexed: Option[String])
  private final case class Trees(tree: GitObjectId, index: GitObjectId, worktreebefore: GitObjectId, worktreeafter: GitObjectId)

  def isPurpose(kind: GitOperationKind): Boolean = Set(GitOperationKind.PreparePurposeCandidate,
    GitOperationKind.MaterializePurposeCandidate, GitOperationKind.CommitPurposeCandidate)(kind)

  def executeC[A](context: ExecutionContext, target: GitTarget, operation: GitOperation[A],
    execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult]): Consequence[GitExecutionResult[A]] = for {
    root <- execution.definition._git_metadata.get.binding.workingDirectoryC
    area <- ProcessExecutionWorkArea.allocateC(context.cncfCore.scope.workAreaSpace)
    directory = area.root
    result <- {
      val metadata = execution.definition._git_metadata.get
      val paths = metadata.selectedPaths
      val selected = operation match {
        case GitOperation.PreparePurposeCandidate(_, request) => for {
          trees <- _build_c(execution, run, root, directory, request)
          message <- _admit_c(_message_c(metadata))
          commit <- _oid_c(execution, run, _identity(metadata) ++ Vector("commit-tree", "--no-gpg-sign",
            "-m", message, trees.tree.value, "-p", request.parent.value))
          receipt <- _step_c(execution, run, Vector("rev-parse", "--verify", "HEAD"))
        } yield GitPurposeCandidate(request, commit, trees.tree, trees.index, message, Some(trees.worktreebefore), Some(trees.worktreeafter)).asInstanceOf[A] -> receipt
        case GitOperation.MaterializePurposeCandidate(_, candidate, workspace) => for {
          _ <- _candidate_c(execution, run, root, directory, candidate)
          destination <- _admit_c(_destination_c(context, metadata, workspace))
          receipt <- _step_c(execution, run, Vector("worktree", "add", "--detach", "--",
            destination.toString, candidate.commit.value))
        } yield ().asInstanceOf[A] -> receipt
        case GitOperation.CommitPurposeCandidate(_, candidate) => for {
          _ <- _candidate_c(execution, run, root, directory, candidate)
          _ <- if (candidate.worktreeBefore == candidate.worktreeAfter) _success(()) else for {
            _ <- _step_c(execution, run, Vector("read-tree", candidate.worktreeBefore.get.value),
              index = Some(directory.resolve("installation-index").toString))
            installationindex = Some(directory.resolve("installation-index").toString)
            present = candidate.request.changes.filter(_.expectedWorktree.nonEmpty).map(_.path.value)
            // Tree-loaded entries lack the stat data required by Git's safe
            // worktree update. Refresh only selected files in this private index.
            _ <- if (present.isEmpty) _success(()) else
              _step_c(execution, run, Vector("update-index", "--add", "--") ++ present,
                index = installationindex).map(_ => ())
            refreshed <- _oid_c(execution, run, Vector("write-tree"), index = installationindex)
            _ <- _admit_c(if (candidate.worktreeBefore.contains(refreshed)) Consequence.unit
              else Consequence.stateConflict("Purpose selected worktree changed before repair installation"))
            _ <- _step_c(execution, run, Vector("read-tree", "-m", "-u", candidate.worktreeBefore.get.value, candidate.worktreeAfter.get.value),
              index = installationindex)
          } yield ()
          _ <- _step_c(execution, run, Vector("update-ref", "-m", candidate.message,
            "HEAD", candidate.commit.value, candidate.request.parent.value))
          _ <- _step_c(execution, run, Vector("read-tree", candidate.projectedIndex.value))
          actual <- _oid_c(execution, run, Vector("write-tree"))
          _ <- _admit_c(if (actual == candidate.projectedIndex) Consequence.unit
            else Consequence.stateConflict("Purpose commit installed but projected index observation differs; collect actual effect, do not replay"))
          receipt <- _step_c(execution, run, Vector("rev-parse", "--verify", "HEAD"))
        } yield ().asInstanceOf[A] -> receipt
        case _ => _admit_c[(A, ProcessExecutionResult)](GitProgramDefinition.invalidC)
      }
      val settled = selected.flatMap { answer =>
        _admit_c(area.collectArtifactsC(execution).flatMap(value =>
          if (!value.limitExceeded) Consequence.unit else Consequence.argumentLimitExceeded(
            "purposeWorkArea", execution.effectiveLimits.workAreaBytes.get,
            execution.effectiveLimits.workAreaBytes.get + 1, "git.purpose-candidate"))).map(_ => answer)
      }.value
      // Lifted admission/resource failures settle in the outer Consequence too.
      // Only an actual unconfirmed process can still own these private inputs.
      val keep = settled.toOption.exists(_.left.toOption.exists(
        _.receipt.termination == ProcessExecutionTermination.TerminationUnconfirmed))
      if (!keep) area.close()
      settled.map { value =>
        value match {
          case Right((answer, receipt)) => GitExecutionResult(target, operation,
            GitExecutionOutcome.Succeeded, Some(answer), receipt, paths)
          case Left(failure) => GitExecutionResult[A](target, operation,
            failure.outcome, None, failure.receipt, paths)
        }
      }
    }
  } yield result

  private def _build_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], root: Path, directory: Path,
    request: GitPurposeRequest): Program[Trees] = for {
    _ <- _admit_c(_validate_c(execution, request))
    head <- _oid_c(execution, run, Vector("rev-parse", "--verify", "HEAD"))
    index <- _oid_c(execution, run, Vector("write-tree"))
    branch <- _text_c(execution, run, Vector("symbolic-ref", "--quiet", "--short", "HEAD"))
    _ <- _admit_c(if (head == request.parent && index == request.index &&
        branch == execution.definition._git_metadata.get.localBranch.value + "\n") Consequence.unit
      else Consequence.stateConflict("Purpose candidate expected HEAD/index/branch differs from its actual source"))
    previouscandidate <- request match {
      case repair: GitPurposeRepairRequest => for {
        candidate <- _admit_c(if (repair.priorCandidate != null && repair.priorCandidate.request != null)
          Consequence.success(repair.priorCandidate) else GitProgramDefinition.invalidC)
        _ <- _admit_c(_validate_c(execution, candidate.request))
        _ <- _admit_c(if (request.baselineTree.contains(candidate.tree) && candidate.request.parent == request.parent &&
            candidate.request.index == request.index && candidate.request.changes.forall(old =>
              request.changes.exists(current => current.path == old.path && current.expectedWorktree == old.expectedWorktree)))
          Consequence.unit else Consequence.stateConflict("Purpose repair prior candidate is not bound to the current source"))
        _ <- _candidate_c(execution, run, root, directory, candidate)
      } yield Some(candidate)
      case _ => _success(None)
    }
    projections <- request.changes.foldLeft(_success(Vector.empty[Projection])) { (prior, change) => for {
      values <- prior
      worktree <- _admit_c(_worktree_c(root, change.path, execution.effectiveLimits.workAreaBytes.get / 8))
      _ <- _admit_c(if (worktree == change.expectedWorktree) Consequence.unit
        else Consequence.stateConflict("Purpose candidate selected worktree content differs from its expected source"))
      original <- _entry_c(execution, run, request.parent, change.path)
      staged <- _entry_c(execution, run, request.index, change.path)
      _ <- _admit_c(if (original.toVector.map(_.mode).toSet.union(staged.toVector.map(_.mode).toSet).size <= 1)
        Consequence.unit else Consequence.stateConflict("Purpose candidate mode changes require explicit semantic resolution"))
      before <- _content_c(execution, run, original)
      indexed <- _content_c(execution, run, staged)
      baseline <- request.baselineTree match {
        case None => _success(None)
        case Some(tree) => _entry_c(execution, run, tree, change.path).flatMap(_content_c(execution, run, _))
      }
      previous = previouscandidate.filter(_.request.changes.exists(_.path == change.path))
      remainder <- previous match {
        case Some(candidate) => for {
          projected <- _entry_c(execution, run, candidate.projectedIndex, change.path).flatMap(_content_c(execution, run, _))
          result <- _project_c(execution, run, directory, baseline, projected, change.content)
        } yield result
        case None =>
          val remainderbase = if (baseline.nonEmpty && baseline == indexed && baseline == worktree) baseline else before
          _project_c(execution, run, directory, remainderbase, indexed, change.content,
            wholeselected = change.content.exists(_.nonEmpty) && change.content == change.expectedWorktree)
      }
      mode = original.orElse(staged).fold("100644")(_.mode)
    } yield values :+ Projection(change.path, mode, change.content, remainder) }
    tree <- _tree_c(execution, run, directory.resolve("candidate-index"), request.parent, projections, false)
    projected <- _tree_c(execution, run, directory.resolve("remainder-index"), request.index, projections, true)
    working <- request.changes.foldLeft(_success(Vector.empty[Projection])) { (prior, change) => for {
      values <- prior
      original <- _entry_c(execution, run, request.parent, change.path)
      baseline <- request.baselineTree match {
        case None => _success(change.content)
        case Some(tree) => _entry_c(execution, run, tree, change.path).flatMap(_content_c(execution, run, _))
      }
      after <- change.worktreeProjection match {
        case Some(projection) => _success(projection.content)
        case None if request.baselineTree.isEmpty => _success(change.expectedWorktree)
        case None => previouscandidate.filter(_.request.changes.exists(_.path == change.path)) match {
          case Some(candidate) => candidate.worktreeAfter match {
            case Some(tree) => for {
              projected <- _entry_c(execution, run, tree, change.path).flatMap(_content_c(execution, run, _))
              result <- _project_c(execution, run, directory, baseline, projected, change.content)
            } yield result
            case None => _admit_c(GitProgramDefinition.invalidC)
          }
          case None => _project_c(execution, run, directory, baseline, change.expectedWorktree, change.content)
        }
      }
    } yield values :+ Projection(change.path, original.fold("100644")(_.mode), change.expectedWorktree, after) }
    beforeworktree <- _tree_c(execution, run, directory.resolve("worktree-before-index"), request.parent, working, false)
    afterworktree <- _tree_c(execution, run, directory.resolve("worktree-after-index"), request.parent, working, true)
    originaltree <- _oid_c(execution, run, Vector("rev-parse", "--verify", request.parent.value + "^{tree}"))
    _ <- _admit_c(if (tree != originaltree) Consequence.unit
      else Consequence.stateConflict("Purpose candidate has no actual content change"))
    _ <- _step_c(execution, run, Vector("diff-tree", "--no-commit-id", "--no-ext-diff", "--no-textconv",
      "--check", "-r", request.parent.value, tree.value, "--"))
  } yield Trees(tree, projected, beforeworktree, afterworktree)

  private def _candidate_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], root: Path, directory: Path,
    candidate: GitPurposeCandidate): Program[Unit] = for {
    _ <- _admit_c(if (candidate != null && candidate.commit != null && candidate.tree != null &&
        candidate.projectedIndex != null && candidate.worktreeBefore != null && candidate.worktreeAfter != null &&
        candidate.worktreeBefore.nonEmpty && candidate.worktreeAfter.nonEmpty) Consequence.unit else GitProgramDefinition.invalidC)
    message <- _admit_c(_message_c(execution.definition._git_metadata.get))
    _ <- _admit_c(if (candidate.message == message) Consequence.unit else GitProgramDefinition.invalidC)
    trees <- _build_c(execution, run, root, directory, candidate.request)
    _ <- _admit_c(if (trees.tree == candidate.tree && trees.index == candidate.projectedIndex &&
        candidate.worktreeBefore.contains(trees.worktreebefore) && candidate.worktreeAfter.contains(trees.worktreeafter))
      Consequence.unit else Consequence.stateConflict("Purpose candidate tree or staged remainder differs from its actual inputs"))
    commit <- _text_c(execution, run, Vector("cat-file", "commit", candidate.commit.value))
    _ <- _admit_c(if (commit.startsWith("tree " + candidate.tree.value + "\nparent " + candidate.request.parent.value + "\n") &&
        commit.takeWhile(_ != '\u0000').split("\n\n", 2).toVector.lastOption.contains(message + "\n") &&
        commit.split("\n\n", 2).head.split("\n").count(_.startsWith("parent ")) == 1)
      Consequence.unit else Consequence.stateConflict("Purpose candidate commit does not match its tree, parent and message"))
  } yield ()

  private def _validate_c(execution: ResolvedProcessExecution, request: GitPurposeRequest): Consequence[Unit] = {
    val metadata = execution.definition._git_metadata.get
    val valid = request != null && request.parent != null && request.index != null && request.baselineTree != null &&
      request.baselineTree.forall(_ != null) &&
      request.changes != null && request.changes.nonEmpty && request.changes.size <= 256 &&
      request.changes.forall(change => change != null && change.path != null &&
        GitPath.parseC(change.path.value).isSuccess && change.expectedWorktree != null && change.content != null &&
        change.worktreeProjection != null && change.worktreeProjection.forall(projection =>
          projection != null && projection.content != null && request.baselineTree.nonEmpty) &&
        (Vector(change.expectedWorktree, change.content) ++ change.worktreeProjection.map(_.content)).flatten.forall(text => text != null &&
          !text.contains('\u0000') && UTF_8.newEncoder().canEncode(text)) &&
        metadata.selectedPaths.exists(scope => change.path == scope || change.path.value.startsWith(scope.value + "/"))) &&
      request.changes.map(_.path).distinct.size == request.changes.size
    if (!valid) GitProgramDefinition.invalidC else Consequence.unit
  }

  private def _message_c(metadata: GitProgramMetadata): Consequence[String] = metadata.commitMessage match {
    case Some(message) if message.nonEmpty && message == message.trim => Consequence.success(message)
    case _ => GitProgramDefinition.invalidC
  }

  private def _entry_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], tree: GitObjectId,
    path: GitPath): Program[Option[Entry]] = for {
    text <- _text_c(execution, run, Vector("--literal-pathspecs", "ls-tree", "--full-tree", "-z", tree.value, "--", path.value))
    entry <- _admit_c(if (text.isEmpty) Consequence.success(Option.empty[Entry]) else {
      val fields = text.stripSuffix("\u0000").split("\t", 2)
      val header = fields.head.split(" ", -1)
      if (text.endsWith("\u0000") && text.count(_ == '\u0000') == 1 && fields.length == 2 && fields(1) == path.value &&
          header.length == 3 && Set("100644", "100755")(header(0)) && header(1) == "blob")
        GitObjectId.parseC(header(2)).map(blob => Some(Entry(header(0), blob)))
      else Consequence.stateConflict("Purpose candidate requires exact regular-file tree entries")
    })
  } yield entry

  private def _content_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], entry: Option[Entry]): Program[Option[String]] = entry match {
    case None => _success(None)
    case Some(value) => _text_c(execution, run, Vector("cat-file", "blob", value.blob.value)).flatMap { text =>
      _admit_c(if (!text.contains('\u0000')) Consequence.success(Some(text))
        else Consequence.stateConflict("Binary purpose input remains unexamined")) }
  }

  private def _project_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], directory: Path,
    before: Option[String], indexed: Option[String], content: Option[String],
    wholeselected: Boolean = false): Program[Option[String]] =
    if (wholeselected && before.isEmpty && indexed.nonEmpty && content.exists(_.nonEmpty)) _success(content)
    else if (indexed == before || indexed == content) _success(content)
    else if (content == before) _success(indexed)
    else (before, indexed, content) match {
      case (Some(base), Some(staged), Some(selected)) => for {
        _ <- _admit_c(_write_merge_c(directory, selected, base, staged))
        merged <- _text_c(execution, run, Vector("merge-file", "-p", "--",
          directory.resolve("selected").toString, directory.resolve("base").toString,
          directory.resolve("staged").toString))
      } yield Some(merged)
      case _ => _admit_c(Consequence.stateConflict("Purpose deletion/addition has an inseparable staged remainder; explicit grouping is required"))
    }

  private def _tree_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], index: Path,
    base: GitObjectId, projections: Vector[Projection], remainder: Boolean): Program[GitObjectId] = for {
    _ <- _step_c(execution, run, Vector("read-tree", base.value), index = Some(index.toString))
    entries <- projections.foldLeft(_success(Vector.empty[String])) { (prior, projection) => for {
      values <- prior
      blob <- ((if (remainder) projection.indexed else projection.content): Option[String]) match {
        case Some(text) => _oid_c(execution, run, Vector("hash-object", "-w", "--no-filters", "--stdin"),
          text.getBytes(UTF_8).toVector).map(value => projection.mode + " " + value.value)
        case None => _success("0 " + ("0" * base.value.length))
      }
    } yield values :+ (blob + "\t" + projection.path.value + "\u0000") }
    _ <- _step_c(execution, run, Vector("update-index", "-z", "--index-info"),
      entries.mkString.getBytes(UTF_8).toVector, Some(index.toString))
    tree <- _oid_c(execution, run, Vector("write-tree"), index = Some(index.toString))
  } yield tree

  private def _step_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], arguments: Vector[String],
    input: Vector[Byte] = Vector.empty, index: Option[String] = None): Program[ProcessExecutionResult] = EitherT(for {
    definition <- ProcessProgramDefinition.gitPurposeStepC(execution.definition, arguments, index)
    request = execution.request.copy(arguments = Vector.empty,
      input = if (input.isEmpty) ProcessExecutionInput.Empty else ProcessExecutionInput.Bytes(input))
    narrowed = execution.copy(definition = definition, request = request)
    _ <- definition.validateRequestC(request, execution.effectiveLimits)
    _ <- ProcessArgumentPolicy(Vector.empty, permittedArgumentVectors = Set(narrowed.effectiveArguments))
      .validateC(narrowed.effectiveArguments, execution.effectiveLimits)
    receipt <- run(narrowed)
  } yield receipt.termination match {
    case ProcessExecutionTermination.Exited(code) if receipt.stdout.truncated || receipt.stderr.truncated ||
        receipt.stdout.byteCount != receipt.stdout.content.size.toLong || receipt.stderr.byteCount != receipt.stderr.content.size.toLong =>
      Left(Failure(GitExecutionOutcome.InvalidOutput("Incomplete purpose Git capture"), receipt))
    case ProcessExecutionTermination.Exited(0) => Right(receipt)
    case ProcessExecutionTermination.Exited(code) => Left(Failure(GitExecutionOutcome.Failed(code), receipt))
    case termination => Left(Failure(GitExecutionOutcome.Incomplete(termination), receipt))
  })

  private def _text_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], arguments: Vector[String],
    input: Vector[Byte] = Vector.empty, index: Option[String] = None): Program[String] =
    _step_c(execution, run, arguments, input, index).flatMap(receipt =>
      EitherT.fromEither[Consequence](GitOutputParser.utf8(receipt.stdout.content)
        .toRight(Failure(GitExecutionOutcome.InvalidOutput("Purpose Git output is not complete UTF-8 text"), receipt))))

  private def _oid_c(execution: ResolvedProcessExecution,
    run: ResolvedProcessExecution => Consequence[ProcessExecutionResult], arguments: Vector[String],
    input: Vector[Byte] = Vector.empty, index: Option[String] = None): Program[GitObjectId] =
    _text_c(execution, run, arguments, input, index).flatMap(text => _admit_c(GitObjectId.parseC(text.stripSuffix("\n"))))

  private def _admit_c[A](value: Consequence[A]): Program[A] = EitherT.liftF(value)
  private def _success[A](value: A): Program[A] = EitherT.rightT[Consequence, Failure](value)

  private def _identity(metadata: GitProgramMetadata): Vector[String] = metadata.commitIdentity.toVector.flatMap(value =>
    Vector("-c", "user.name=" + value.name, "-c", "user.email=" + value.email))

  private def _write_merge_c(directory: Path, selected: String, base: String, staged: String): Consequence[Unit] = try {
    Files.writeString(directory.resolve("selected"), selected, UTF_8)
    Files.writeString(directory.resolve("base"), base, UTF_8)
    Files.writeString(directory.resolve("staged"), staged, UTF_8)
    Consequence.unit
  } catch { case scala.util.control.NonFatal(_) => Consequence.serviceUnavailable("Purpose Git merge resources unavailable") }

  private def _worktree_c(root: Path, path: GitPath, maximum: Long): Consequence[Option[String]] = try {
    val file = root.resolve(path.value)
    val parents = Iterator.iterate(file)(_.getParent).takeWhile(_ != root).toVector
    if (parents.exists(value => Files.isSymbolicLink(value)))
      Consequence.stateConflict("Purpose input symlinks are unsupported")
    else if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) Consequence.success(None)
    else if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > maximum)
      Consequence.stateConflict("Purpose input is not a bounded regular text file")
    else GitOutputParser.utf8(Files.readAllBytes(file).toVector).filterNot(_.contains('\u0000')) match {
      case Some(text) => Consequence.success(Some(text))
      case None => Consequence.stateConflict("Binary purpose input remains unexamined")
    }
  } catch { case scala.util.control.NonFatal(_) => Consequence.serviceUnavailable("Purpose worktree observation unavailable") }

  private def _destination_c(context: ExecutionContext, metadata: GitProgramMetadata,
    workspace: WorkspaceId): Consequence[Path] = for {
    _ <- WorkspaceId.parseC(workspace.value).map(_ => ())
    admission <- context.workspaceExecutionAdmissionOption.map(Consequence.success)
      .getOrElse(Consequence.serviceUnavailable("Purpose validation workspace admission unavailable"))
    binding <- admission.admitC(context.cncfCore.scope, workspace, WorkspacePermission.Manage)
    destination <- binding.workingDirectoryC
    source <- metadata.binding.workingDirectoryC
    _ <- try {
      val files = Files.list(destination)
      val empty = try !files.findAny().isPresent finally files.close()
      if (destination != source && !destination.startsWith(source) && !source.startsWith(destination) && empty)
        Consequence.unit else Consequence.stateConflict("Purpose validation requires a distinct admitted empty workspace")
    } catch { case scala.util.control.NonFatal(_) => Consequence.serviceUnavailable("Purpose validation workspace observation unavailable") }
  } yield destination

}
