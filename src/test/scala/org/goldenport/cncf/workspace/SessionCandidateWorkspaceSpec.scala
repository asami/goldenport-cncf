package org.goldenport.cncf.workspace

import java.nio.file.{Files, Paths}
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkEffectClass, UnitOfWorkInterpreter, UnitOfWorkOp, UnitOfWorkOperationClassifier}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class SessionCandidateWorkspaceSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "Session candidate workspace" should {
    "require host policy and preserve the retained logical selection across reacquisition" in {
      val driver = new LocalProcessExecutionDriver()
      val fixture = GitExecutionSpecSupport.create(driver = Some(driver))
      val support = GitExecutionSpecSupport
      val parent = WorkspaceId.parseC("candidate-parent").toOption.get
      val alias = WorkspaceId.parseC("candidate-alias").toOption.get
      val managed = Files.createDirectory(fixture.root.resolve("managed"))
      val grants = Vector(support.workspaceId, parent, alias).map(id => WorkspaceGrant(support.owner, id, WorkspacePermission.Manage))
      val roots = Vector(support.workspaceId -> fixture.checkout, parent -> managed, alias -> fixture.checkout)
      val admission = WorkspaceExecutionAdmission.createC(roots, grants,
        Vector(SessionCandidateWorkspacePolicy(support.owner, parent, alias))).toOption.get
      val context = support.contextFor(fixture.root, Some(admission), Some(fixture.admission), driver)
      val op = UnitOfWorkOp.SessionCandidatePrepare(support.workspaceId, parent, alias, "session", "candidate")
      def prepare(ctx: org.goldenport.cncf.context.ExecutionContext) = {
        val uow = new UnitOfWork(ctx)
        try new UnitOfWorkInterpreter(uow).interpret(op) finally uow.dispose()
      }
      try {
        UnitOfWorkOperationClassifier.classify(op) shouldBe UnitOfWorkEffectClass.External
        prepare(fixture.context).isFaillure shouldBe true
        val selected = prepare(context).toOption.get
        val record = selected.reference.record
        val restored = SessionCandidateWorkspaceReference.fromRecordC(record).toOption.get
        val fresh = support.contextFor(fixture.root, Some(admission), Some(fixture.admission), driver)
        SessionCandidateWorkspace.reacquireC(fresh, restored, record, SessionCandidateWorkspaceState.Empty).isSuccess shouldBe true
        SessionCandidateWorkspace.reacquireC(fresh, restored, record.copy(session = "other"), SessionCandidateWorkspaceState.Empty).isFaillure shouldBe true
        SessionCandidateWorkspace.reacquireC(fresh, restored, record.copy(candidate = "other"), SessionCandidateWorkspaceState.Empty).isFaillure shouldBe true
        SessionCandidateWorkspace.reacquireC(fresh, restored, record, SessionCandidateWorkspaceState.Unknown).isFaillure shouldBe true
        prepare(fresh).isFaillure shouldBe true
        val path = selected.context.workspaceExecutionAdmissionOption.get.bindingC(alias).toOption.get.workingDirectoryC.toOption.get
        Files.writeString(path.resolve("foreign"), "occupied")
        SessionCandidateWorkspace.reacquireC(fresh, restored, record, SessionCandidateWorkspaceState.Empty).isFaillure shouldBe true
        Files.delete(path.resolve("foreign"))
        Files.delete(path)
        Files.createSymbolicLink(path, fixture.checkout)
        SessionCandidateWorkspace.reacquireC(fresh, restored, record, SessionCandidateWorkspaceState.Empty).isFaillure shouldBe true
      } finally {
        driver.close()
        fixture.close()
      }
    }

    "recover only a clean detached worktree of the admitted source without changing its index" in {
      Given("an admitted candidate alias and a detached worktree with no retained materialization result")
      val driver = new LocalProcessExecutionDriver()
      val support = GitExecutionSpecSupport
      val fixture = support.create(driver = Some(driver))
      try {
        support.initialize(fixture, Map("tracked.txt" -> "original\n", ".gitignore" -> "ignored.txt\ntarget/\n"))
        val linkedcommit = support.execute(fixture, GitOperation.Head).toOption.get.value.get
        support.setup(fixture.checkout, "update-index", "--add", "--cacheinfo", s"160000,${linkedcommit.value},nested")
        support.setup(fixture.checkout, "commit", "-m", "fixture gitlink")
        val commit = support.execute(fixture, GitOperation.Head).toOption.get.value.get
        val tree = support.execute(fixture, GitOperation.Tree).toOption.get.value.get
        val parent = WorkspaceId.parseC("recovery-parent").toOption.get
        val alias = WorkspaceId.parseC("recovery-alias").toOption.get
        val managed = Files.createDirectory(fixture.root.resolve("managed"))
        val grants = Vector(support.workspaceId, parent, alias).map(id => WorkspaceGrant(support.owner, id, WorkspacePermission.Manage))
        val workspace = WorkspaceExecutionAdmission.createC(
          Vector(support.workspaceId -> fixture.checkout, parent -> managed, alias -> fixture.checkout), grants,
          Vector(SessionCandidateWorkspacePolicy(support.owner, parent, alias))).toOption.get
        val sourcekinds = Vector(GitOperationKind.Root, GitOperationKind.RepositoryDirectories, GitOperationKind.Worktrees)
        val aliaskinds = Vector(GitOperationKind.Root, GitOperationKind.RepositoryDirectories, GitOperationKind.Head,
          GitOperationKind.Tree, GitOperationKind.CandidateIndexChanges, GitOperationKind.CandidateStatus,
          GitOperationKind.CandidateIndexLinks, GitOperationKind.CandidateFilters, GitOperationKind.StageFullState)
        def _programs_(id: WorkspaceId, kinds: Vector[GitOperationKind], prefix: String) = kinds.map { kind =>
          val identity = prefix + kind.wireName
          val declaration = support.declaration(kind, fixture.endpoint).copy(target = id,
            capability = ProcessCapabilityId.parseC(identity).toOption.get, identity = identity)
          support.definition(workspace.bindingC(id).toOption.get, declaration).toOption.get
        }
        val compiler = Files.writeString(fixture.root.resolve("fixture-sbt"),
          "#!/bin/sh\nset -eu\nfor arg do task=$arg; done\n[ \"$task\" = compile ]\n/bin/mkdir -p target\nprintf generated > target/compiled\n")
        Files.setPosixFilePermissions(compiler, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        val validation = Vector(SbtOperation.Compile -> "compile", SbtOperation.PublishLocal -> "publish").map { (operation, name) =>
          val identity = "candidate-sbt-" + name
          SbtProgramDefinition.createC(workspace.bindingC(alias).toOption.get, operation,
            ProcessCapabilityId.parseC(identity).toOption.get, identity, compiler,
            support.limits, Map.empty).toOption.get
        }
        val check = ValidationCheckId.parseC("validation-cwd").toOption.get
        val checks = Vector(support.workspaceId -> "source-validation-cwd", alias -> "alias-validation-cwd").map {
          case (workspaceid, identity) =>
            ValidationCheckProgramDefinition.createC(workspace.bindingC(workspaceid).toOption.get, check,
              ValidationCheckPurpose.Behavior, "fixed-process", ProcessCapabilityId.parseC(identity).toOption.get,
              identity, Paths.get("/bin/pwd"), Vector.empty, support.limits, Map.empty).toOption.get
        }
        val definitions = _programs_(support.workspaceId, sourcekinds, "source-") ++
          _programs_(alias, aliaskinds, "alias-") ++ validation ++ checks
        def _context_(programs: Vector[ProcessProgramDefinition]) = {
          val policy = ProcessExecutionPolicy.createC(programs).toOption.get
          val admission = ProcessExecutionAdmission.forComponentsC(policy,
            Map(support.owner -> programs.map(p => ProcessExecutionGrant(p.capability)))).toOption.get
          support.contextFor(fixture.root, Some(workspace), Some(admission), driver)
        }
        val context = _context_(definitions)
        val owner = new UnitOfWork(context)
        val prepared = try new UnitOfWorkInterpreter(owner).interpret(UnitOfWorkOp.SessionCandidatePrepare(
          support.workspaceId, parent, alias, "session", "repair")).toOption.get finally owner.dispose()
        val path = prepared.context.workspaceExecutionAdmissionOption.get.bindingC(alias).toOption.get.workingDirectoryC.toOption.get
        val record = prepared.reference.record
        val reference = SessionCandidateWorkspaceReference.fromRecordC(record).toOption.get
        def _observe_() = SessionCandidateWorkspace.observeMaterializedC(context, reference, record, commit, tree)
        def _recover_() = SessionCandidateWorkspace.reacquireObservedC(context, reference, record, commit, tree)

        When("the candidate is absent or its host declaration is missing")
        _observe_().isFaillure shouldBe true
        support.setup(fixture.checkout, "worktree", "add", "--detach", path.toString, commit.value)
        SessionCandidateWorkspace.observeMaterializedC(_context_(definitions.filterNot(_.safeProgramIdentity ==
          "alias-candidate-index-links")), reference, record, commit, tree).isFaillure shouldBe true

        Then("repeated observation and reacquisition preserve the Git index and the worktree registry")
        val gitdir = Paths.get(Files.readString(path.resolve(".git")).stripPrefix("gitdir: ").trim)
        val index = gitdir.resolve("index")
        val before = Files.readAllBytes(index).toVector -> Files.getLastModifiedTime(index)
        val worktrees = support.execute(fixture, GitOperation.Worktrees).toOption.get.value.get
        _observe_().toOption.get shouldBe SessionCandidateWorkspaceObservation(record, commit, tree)
        _observe_().isSuccess shouldBe true
        val selected = _recover_().toOption.get
        selected.context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.GitExec(GitTarget(alias), GitOperation.Head))
          .toOption.get.value shouldBe Some(commit)
        selected.context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.GitExec(GitTarget(alias), GitOperation.StageFullState))
          .isFaillure shouldBe true
        SbtExecutionAdmission.resolveC(selected.context, SbtTarget(alias), SbtOperation.Compile).toOption.get
          .request.capability.value shouldBe "candidate-sbt-compile"
        SbtExecutionAdmission.resolveC(selected.context, SbtTarget(alias), SbtOperation.PublishLocal).isFaillure shouldBe true

        When("the registered fixed validation runs against the recovered candidate")
        val target = ValidationCheckTarget(alias, check)
        val observed = selected.context.runtime.unitOfWorkInterpreter(
          UnitOfWorkOp.ValidationCheckExec(target, ValidationCheckOperation.Run)).toOption.get
        Then("it runs from the candidate directory and only the alias validation is admitted")
        observed.outcome shouldBe ValidationCheckExecutionOutcome.Succeeded
        observed.processResult.safeProgramIdentity shouldBe "alias-validation-cwd"
        Paths.get(new String(observed.processResult.stdout.content.toArray, java.nio.charset.StandardCharsets.UTF_8).trim)
          .toRealPath() shouldBe path.toRealPath()
        ValidationCheckExecutionAdmission.resolveC(selected.context, ValidationCheckTarget(support.workspaceId, check),
          ValidationCheckOperation.Run).isFaillure shouldBe true
        val observation = SessionCandidateWorkspace.observationContextC(context, reference, record).toOption.get
        ValidationCheckExecutionAdmission.resolveC(observation, target, ValidationCheckOperation.Run).isFaillure shouldBe true
        (Files.readAllBytes(index).toVector -> Files.getLastModifiedTime(index)) shouldBe before
        support.execute(fixture, GitOperation.Worktrees).toOption.get.value.get shouldBe worktrees

        When("the typed Compile fixture creates an explicitly retained ignored output on that candidate")
        val compiled = selected.context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.SbtExec(SbtTarget(alias), SbtOperation.Compile))
          .toOption.get
        compiled.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        Files.readString(path.resolve("target/compiled")) shouldBe "generated"
        val output = WorkspaceRelativePath.parseC("target").toOption.get
        def _after_compile_() = SessionCandidateWorkspace.reacquireObservedAfterValidationC(context, reference,
          record, commit, tree, Vector(output))
        Then("only reattachment with that output declaration may retain it across checks")
        _recover_().isFaillure shouldBe true
        _after_compile_().isSuccess shouldBe true
        Files.writeString(path.resolve("ignored.txt"), "undeclared\n")
        _after_compile_().isFaillure shouldBe true
        Files.delete(path.resolve("ignored.txt"))
        support.setup(path, "add", "-f", "--", "target/compiled")
        _after_compile_().isFaillure shouldBe true
        support.setup(path, "restore", "--staged", "--", "target/compiled")
        Files.delete(path.resolve("target/compiled"))
        Files.delete(path.resolve("target"))

        And("a different reference, intent, index, worktree, or branch is rejected")
        SessionCandidateWorkspace.observeMaterializedC(context, reference, record.copy(candidate = "different"), commit, tree)
          .isFaillure shouldBe true
        SessionCandidateWorkspace.observeMaterializedC(context, reference, record, support.objectId, tree).isFaillure shouldBe true
        SessionCandidateWorkspace.observeMaterializedC(context, reference, record, commit, support.objectId).isFaillure shouldBe true
        Files.writeString(path.resolve("untracked.txt"), "unexpected\n")
        _recover_().isFaillure shouldBe true
        Files.delete(path.resolve("untracked.txt"))
        Files.writeString(path.resolve("ignored.txt"), "unexpected\n")
        _recover_().isFaillure shouldBe true
        Files.delete(path.resolve("ignored.txt"))
        Files.createDirectories(path.resolve("nested"))
        Files.writeString(path.resolve("nested/unexpected"), "unexpected\n")
        _recover_().isFaillure shouldBe true
        Files.delete(path.resolve("nested/unexpected"))
        support.setup(fixture.checkout, "config", "filter.fixture.clean", "cat")
        _recover_().isFaillure shouldBe true
        support.setup(fixture.checkout, "config", "--unset", "filter.fixture.clean")
        Files.writeString(path.resolve("tracked.txt"), "changed\n")
        _recover_().isFaillure shouldBe true
        support.setup(path, "add", "--", "tracked.txt")
        _recover_().isFaillure shouldBe true
        support.setup(path, "restore", "--source=HEAD", "--staged", "--worktree", "--", "tracked.txt")
        support.setup(path, "update-index", "--assume-unchanged", "--", "tracked.txt")
        _recover_().isFaillure shouldBe true
        support.setup(path, "update-index", "--no-assume-unchanged", "--", "tracked.txt")
        support.setup(path, "update-index", "--split-index")
        val backing = scala.util.Using.resource(Files.newDirectoryStream(gitdir, "sharedindex.*"))(_.iterator().next())
        val mtime = Files.getLastModifiedTime(backing)
        _recover_().isFaillure shouldBe true
        Files.getLastModifiedTime(backing) shouldBe mtime
        support.setup(path, "update-index", "--no-split-index")
        Files.deleteIfExists(backing)
        support.setup(path, "switch", "-c", "foreign-branch")
        _recover_().isFaillure shouldBe true
        support.setup(path, "switch", "--detach", commit.value)

        val sibling = fixture.root.resolve("sibling")
        support.setup(fixture.checkout, "worktree", "add", "--detach", sibling.toString, commit.value)
        val marker = path.resolve(".git")
        val originalmarker = Files.readString(marker)
        Files.writeString(marker, Files.readString(sibling.resolve(".git")))
        try _recover_().isFaillure shouldBe true finally Files.writeString(marker, originalmarker)

        support.setup(fixture.checkout, "worktree", "remove", path.toString)
        _recover_().isFaillure shouldBe true
        val foreign = Files.createDirectory(fixture.root.resolve("foreign"))
        support.setup(fixture.checkout, "clone", "--no-hardlinks", fixture.checkout.toString, foreign.toString)
        support.setup(foreign, "worktree", "add", "--detach", path.toString, commit.value)
        _recover_().isFaillure shouldBe true
      } finally {
        driver.close()
        fixture.close()
      }
    }
  }
}
