package org.goldenport.cncf.processexecution

import java.nio.file.{Files, Path, Paths}
import org.goldenport.Consequence
import org.goldenport.cncf.action.Behavior
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkOp}
import org.goldenport.cncf.workspace.*
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Oct. 26, 2026
 *  version Oct. 27, 2026
 *  version Nov. 17, 2026
 * @version Dec.  2, 2026
 * @author  ASAMI, Tomoharu
 */
final class GitRepositoryExecutionSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import GitExecutionSpecSupport.*

  private val _capability = ProcessCapabilityId.parseC("repository").toOption.get
  private def _plan(fixture: GitSpecFixture, granted: Boolean = true,
    permission: WorkspacePermission = WorkspacePermission.Manage,
    workspacegranted: Boolean = true, selected: Boolean = false, selectedgranted: Boolean = true,
    gitexecutable: Option[Path] = None, environment: Map[String, String] = Map("PATH" -> "/usr/bin:/bin")): Consequence[RuntimeProcessExecutionPlan] = {
    val declarations = if (selected) GitOperationKind.values.toVector.filter(_.selected).map(declaration(_, fixture.endpoint))
      else Vector.empty
    val grants = (if (granted) Vector(ProcessExecutionGrant(_capability)) else Vector.empty) ++
      (if (selectedgranted) declarations.map(x => ProcessExecutionGrant(x.capability)) else Vector.empty)
    RuntimeProcessExecutionPlan.createV5C(Vector.empty, Map(owner -> grants),
      Vector(WorkspaceRuntimeDeclaration(workspaceId, fixture.checkout)),
      if (workspacegranted) Vector(WorkspaceGrant(owner, workspaceId, permission)) else Vector.empty,
      Vector.empty, declarations, Vector(GitRepositoryRuntimeDeclaration(workspaceId, _capability,
        "repository", gitexecutable, branchName, "origin", branchName, fixture.endpoint,
        GitCommitIdentity("Fixture", "fixture@example.invalid"), limits, environment)))
  }

  private def _configured(fixture: GitSpecFixture, plan: RuntimeProcessExecutionPlan,
    driver: ProcessExecutionDriver, component: ComponentId = owner): GitSpecFixture =
    fixture.copy(workspace = plan.workspaceAdmissionOption.get, admission = plan.admission,
      context = contextFor(fixture.root, plan.workspaceAdmissionOption, Some(plan.admission), driver, component))

  private def _managed_plan(fixture: GitSpecFixture, parent: Path, selection: GitManagedWorktreeSelection): RuntimeProcessExecutionPlan = {
    val declarations = Vector(GitOperationKind.CreateManagedWorktree, GitOperationKind.ObserveManagedWorktree,
      GitOperationKind.RetireManagedWorktree, GitOperationKind.ReconnectManagedWorktree)
      .map(kind => declaration(kind, fixture.endpoint).copy(managedWorktree = Some(selection)))
    RuntimeProcessExecutionPlan.createV5C(Vector.empty,
      Map(owner -> (Vector(ProcessExecutionGrant(_capability)) ++ declarations.map(x => ProcessExecutionGrant(x.capability)))),
      Vector(WorkspaceRuntimeDeclaration(workspaceId, fixture.checkout), WorkspaceRuntimeDeclaration(selection.destination, parent)),
      Vector(WorkspaceGrant(owner, workspaceId, WorkspacePermission.Manage),
        WorkspaceGrant(owner, selection.destination, WorkspacePermission.Manage)), Vector.empty, declarations,
      Vector(GitRepositoryRuntimeDeclaration(workspaceId, _capability, "repository", None, branchName, "origin",
        branchName, fixture.endpoint, GitCommitIdentity("Fixture", "fixture@example.invalid"), limits, Map("PATH" -> "/usr/bin:/bin"))))
      .toOption.get
  }

  private def _value[A](fixture: GitSpecFixture, operation: GitOperation[A], prefix: String = "repository"): A = {
    val typed = GitExecutionSpecSupport.execute(fixture, operation).toOption.get
    typed.outcome shouldBe GitExecutionOutcome.Succeeded
    typed.processResult.safeProgramIdentity shouldBe prefix + "-" + operation.kind.wireName
    typed.selectedPaths shouldBe empty
    typed.valueC.toOption.get
  }

  "Worktree metadata" should {
    "bind an explicitly configured provider only to its observed managed instance" in {
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver), baseOverride = Some(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()))
      try {
        initialize(original, Map("tracked.txt" -> "fixture\n"))
        setup(original.root, "init", "--bare", original.endpoint)
        setup(original.checkout, "remote", "add", "origin", original.endpoint)
        setup(original.checkout, "push", original.endpoint, "main:refs/heads/main")
        val parent = Files.createDirectory(original.root.resolve("destinations"))
        val alias = WorkspaceId.parseC("provider").toOption.get
        val selection = GitManagedWorktreeSelection(WorkspaceId.parseC("managed-parent").toOption.get,
          WorkspaceRelativePath.parseC("selected").toOption.get, GitBranchName.parseC("feature").toOption.get)
        val managed = Vector(GitOperationKind.CreateManagedWorktree, GitOperationKind.RetireManagedWorktree,
          GitOperationKind.ReconnectManagedWorktree).map(kind => declaration(kind, original.endpoint).copy(managedWorktree = Some(selection)))
        val providerRoot = declaration(GitOperationKind.Root, original.endpoint).copy(target = alias,
          capability = ProcessCapabilityId.parseC("provider-root").toOption.get, identity = "provider-root")
        val compile = SbtRuntimeDeclaration(alias, SbtOperation.Compile,
          ProcessCapabilityId.parseC("provider-compile").toOption.get, "provider-compile",
          Paths.get("/usr/bin/true"), limits, Map("PATH" -> "/usr/bin:/bin"))
        val grants = Vector(ProcessExecutionGrant(_capability), ProcessExecutionGrant(providerRoot.capability),
          ProcessExecutionGrant(compile.capability)) ++ managed.map(x => ProcessExecutionGrant(x.capability))
        val config = RuntimeProcessExecutionPlanDeclaration(Vector.empty, Map(owner -> grants),
          RuntimeProcessExecutionPlanCodec.SCHEMA_V8,
          Vector(WorkspaceRuntimeDeclaration(workspaceId, original.checkout),
            WorkspaceRuntimeDeclaration(selection.destination, parent), WorkspaceRuntimeDeclaration(alias, parent.resolve("selected"))),
          Vector(workspaceId, selection.destination, alias).map(id => WorkspaceGrant(owner, id, WorkspacePermission.Manage)),
          sbtDeclarations = Vector(compile), gitDeclarations = managed :+ providerRoot,
          gitRepositoryDeclarations = Vector(GitRepositoryRuntimeDeclaration(workspaceId, _capability, "repository", None,
            branchName, "origin", branchName, original.endpoint, GitCommitIdentity("Fixture", "fixture@example.invalid"),
            limits, Map("PATH" -> "/usr/bin:/bin"))),
          candidatePolicies = Vector(SessionCandidateWorkspacePolicy(owner, selection.destination, alias, Some(workspaceId))))
        config.copy(candidatePolicies = Vector.empty).admitC(initialize = true).isFaillure shouldBe true
        val withoutReconnect = grants.filterNot(_.capability == managed.last.capability)
        config.copy(grants = Map(owner -> withoutReconnect)).admitC(initialize = true).isFaillure shouldBe true
        val plan = config.admitC(initialize = true).toOption.get
        def configuredWithFileRuntime(selectedPlan: RuntimeProcessExecutionPlan): GitSpecFixture = {
          val base = _configured(original, selectedPlan, driver)
          val execution = org.goldenport.cncf.context.ExecutionContext.create()
          val runtime = org.goldenport.cncf.context.GlobalRuntimeContext.create(
            "managed-provider-spec", org.goldenport.cncf.config.RuntimeConfig.default,
            org.goldenport.configuration.ResolvedConfiguration(org.goldenport.configuration.Configuration.empty,
              org.goldenport.configuration.ConfigurationTrace.empty),
            execution.observability, org.goldenport.cncf.path.AliasResolver.empty,
            processdriver = Some(driver), processadmission = Some(selectedPlan.admission),
            workspaceAdmission = selectedPlan.workspaceAdmissionOption)
          val component = org.goldenport.cncf.component.Component.create(owner.name, owner,
            org.goldenport.cncf.component.ComponentInstanceId.default(owner), org.goldenport.protocol.Protocol.empty)
          val scope = org.goldenport.cncf.component.Component.Context(owner.name, runtime, component,
            org.goldenport.cncf.component.ComponentOrigin.Unknown)
            .createChildScope(org.goldenport.cncf.context.ScopeKind.Service, "git")
            .createChildScope(org.goldenport.cncf.context.ScopeKind.Action, "execute")
          val context = execution.withScope(scope)
          base.copy(context = org.goldenport.cncf.context.ExecutionContext.withActionScope(context, context.scope))
        }
        val fixture = configuredWithFileRuntime(plan)
        val head = _value(fixture, GitOperation.Head)
        val aliasTarget = GitTarget(alias)
        def root(context: org.goldenport.cncf.context.ExecutionContext) =
          context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.GitExec(aliasTarget, GitOperation.Root))
        def sbt(context: org.goldenport.cncf.context.ExecutionContext) =
          context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.SbtExec(SbtTarget(alias), SbtOperation.Compile))
        def file(context: org.goldenport.cncf.context.ExecutionContext) =
          context.runtime.unitOfWorkInterpreter(UnitOfWorkOp.FileReadText(FileTarget(alias), WorkspaceFilePath.parseC("tracked.txt").toOption.get))
        root(fixture.context).isFaillure shouldBe true
        sbt(fixture.context).isFaillure shouldBe true
        file(fixture.context).isFaillure shouldBe true
        val created = GitExecutionSpecSupport.execute(fixture, GitOperation.CreateIdentifiedManagedWorktree(selection, head)).toOption.get
        created.outcome shouldBe GitExecutionOutcome.Succeeded
        val instance = created.valueC.toOption.get
        root(fixture.context).isFaillure shouldBe true
        val restarted = configuredWithFileRuntime(config.admitC(initialize = true).toOption.get)
        root(restarted.context).isFaillure shouldBe true
        SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance.copy(token = "a" * 64), head).isFaillure shouldBe true
        SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance.copy(source = alias), head).isFaillure shouldBe true
        SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance.copy(selection = selection.copy(
          relativePath = WorkspaceRelativePath.parseC("other").toOption.get)), head).isFaillure shouldBe true
        SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance.copy(selection = selection.copy(
          branch = GitBranchName.parseC("wrong").toOption.get)), head).isFaillure shouldBe true
        SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance, objectId).isFaillure shouldBe true
        val bound = SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance, head).toOption.get
        root(bound).toOption.get.valueC.toOption.get shouldBe parent.resolve("selected").toString
        sbt(bound).toOption.get.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        val fileResult = file(bound)
        withClue(s"FileReadText result: $fileResult") {
          fileResult.isSuccess shouldBe true
          fileResult.toOption.get.text shouldBe Some("fixture\n")
        }
        val gitFile = parent.resolve("selected/.git")
        val admin = Paths.get(Files.readString(gitFile).trim.stripPrefix("gitdir: "))
        val commonFile = admin.resolve("commondir")
        val common = Files.readString(commonFile)
        Files.writeString(commonFile, "..\n")
        root(bound).isFaillure shouldBe true
        sbt(bound).isFaillure shouldBe true
        file(bound).isFaillure shouldBe true
        Files.writeString(commonFile, common)
        root(bound).isSuccess shouldBe true
        val marker = admin.resolve("cncf-managed-instance")
        val markerValue = Files.readString(marker)
        Files.writeString(marker, "0123456789abcdef0123456789abcdef\n")
        root(bound).isFaillure shouldBe true
        Files.writeString(marker, markerValue)
        val adminHead = admin.resolve("HEAD")
        val branch = Files.readString(adminHead)
        Files.writeString(adminHead, "ref: refs/heads/other\n")
        root(bound).isFaillure shouldBe true
        Files.writeString(adminHead, branch)
        root(bound).isSuccess shouldBe true
        val sourceMarker = original.checkout.resolve(".git")
        val savedSourceMarker = original.checkout.resolve(".git-saved")
        Files.move(sourceMarker, savedSourceMarker)
        Files.createSymbolicLink(sourceMarker, savedSourceMarker)
        try root(bound).isFaillure shouldBe true
        finally { Files.delete(sourceMarker); Files.move(savedSourceMarker, sourceMarker) }
        root(bound).isSuccess shouldBe true
        Files.writeString(parent.resolve("selected/tracked.txt"), "next\n")
        setup(parent.resolve("selected"), "add", "tracked.txt")
        setup(parent.resolve("selected"), "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "-m", "later")
        root(bound).isSuccess shouldBe true
        setup(parent.resolve("selected"), "reset", "--hard", head.value)
        val retired = GitExecutionSpecSupport.execute(fixture, GitOperation.RetireManagedWorktree(instance, head)).toOption.get
        retired.outcome shouldBe GitExecutionOutcome.Succeeded
        root(bound).isFaillure shouldBe true
        sbt(bound).isFaillure shouldBe true
        file(bound).isFaillure shouldBe true
        root(fixture.context).isFaillure shouldBe true
        _value(fixture, GitOperation.ReconnectManagedWorktree(instance, head), "git") shouldBe GitManagedWorktreeReconnect.AbsentUnattributed
        SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance, head).isFaillure shouldBe true
        config.admitC(initialize = true).isSuccess shouldBe true
        setup(original.checkout, "worktree", "add", "--", parent.resolve("selected").toString, "feature")
        root(bound).isFaillure shouldBe true
        SessionCandidateWorkspace.bindManagedC(fixture.context, alias, instance, head).isFaillure shouldBe true
      } finally { driver.close(); original.close() }
    }

    "create only the bound branch and reconnect by observation through the typed UoW" in {
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver), baseOverride = Some(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()))
      try {
        initialize(original, Map("tracked.txt" -> "fixture\n"))
        setup(original.root, "init", "--bare", original.endpoint)
        setup(original.checkout, "remote", "add", "origin", original.endpoint)
        setup(original.checkout, "push", original.endpoint, "main:refs/heads/main")
        val parent = Files.createDirectory(original.root.resolve("destinations"))
        val selection = GitManagedWorktreeSelection(WorkspaceId.parseC("managed-parent").toOption.get,
          WorkspaceRelativePath.parseC("selected").toOption.get, GitBranchName.parseC("feature").toOption.get)
        val fixture = _configured(original, _managed_plan(original, parent, selection), driver)
        val head = _value(fixture, GitOperation.Head)
        val linked = original.root.resolve("existing-linked")
        setup(original.checkout, "worktree", "add", "-b", "existing", linked.toString)
        val nested = selection.copy(destination = WorkspaceId.parseC("linked-parent").toOption.get)
        val nestedfixture = _configured(original, _managed_plan(original, linked, nested), driver)
        GitExecutionSpecSupport.execute(nestedfixture, GitOperation.CreateManagedWorktree(nested, head)).isSuccess shouldBe false
        Files.exists(linked.resolve("selected")) shouldBe false
        val createop = GitOperation.CreateManagedWorktree(selection, head)
        GitExecutionSpecSupport.execute(fixture, GitOperation.CreateManagedWorktree(selection, objectId)).isSuccess shouldBe false
        val different = selection.copy(relativePath = WorkspaceRelativePath.parseC("other").toOption.get)
        GitExecutionPreflight.validateC(fixture.context, fixture.target, GitOperation.CreateManagedWorktree(different, head)).isSuccess shouldBe false
        Files.createDirectory(parent.resolve("selected"))
        GitExecutionSpecSupport.execute(fixture, createop).isSuccess shouldBe false
        Files.delete(parent.resolve("selected"))
        setup(original.checkout, "branch", "feature")
        GitExecutionSpecSupport.execute(fixture, createop).isSuccess shouldBe false
        setup(original.checkout, "branch", "-D", "feature")
        val created = GitExecutionSpecSupport.execute(fixture, createop).toOption.get
        created.outcome shouldBe GitExecutionOutcome.Succeeded
        created.valueC.toOption.get shouldBe GitManagedWorktreeObservation(selection, head)
        val observed = GitExecutionSpecSupport.execute(fixture, GitOperation.ObserveManagedWorktree(selection, head)).toOption.get
        observed.valueC.toOption.get shouldBe GitManagedWorktreeObservation(selection, head)
        GitExecutionSpecSupport.execute(fixture, createop).isSuccess shouldBe false
        Files.readString(parent.resolve("selected/tracked.txt")) shouldBe "fixture\n"
      } finally { driver.close(); original.close() }
    }

    "retire only the identified clean instance and reconnect without attributing absence" in {
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver), baseOverride = Some(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()))
      try {
        initialize(original, Map("tracked.txt" -> "fixture\n", ".gitignore" -> "ignored.txt\n"))
        setup(original.root, "init", "--bare", original.endpoint)
        setup(original.checkout, "remote", "add", "origin", original.endpoint)
        setup(original.checkout, "push", original.endpoint, "main:refs/heads/main")
        val parent = Files.createDirectory(original.root.resolve("destinations"))
        val selection = GitManagedWorktreeSelection(WorkspaceId.parseC("managed-parent").toOption.get,
          WorkspaceRelativePath.parseC("selected").toOption.get, GitBranchName.parseC("feature").toOption.get)
        val fixture = _configured(original, _managed_plan(original, parent, selection), driver)
        val head = _value(fixture, GitOperation.Head)
        val behavior = new GitSpecBehavior(Behavior.Core(fixture.context, None, None))
        given UnitOfWork = new UnitOfWork(fixture.context)
        val created = behavior.createIdentifiedManagedWorktreeC(fixture.target, selection, head).toOption.get match {
          case GitIdentifiedManagedWorktreeAttempt.Observed(value) => value.valueC.toOption.get
          case other => fail(s"Expected identified worktree, got $other")
        }
        val path = parent.resolve("selected")
        def reject(instance: GitManagedWorktreeInstance = created, expected: GitObjectId = head): Unit =
          behavior.retireManagedWorktreeC(fixture.target, instance, expected).toOption.get shouldBe a[GitManagedWorktreeRetirementAttempt.Rejected]
        _value(fixture, GitOperation.ReconnectManagedWorktree(created, head), "git") shouldBe GitManagedWorktreeReconnect.Present(created)
        reject(expected = objectId)
        reject(created.copy(source = WorkspaceId.parseC("other-source").toOption.get))
        reject(created.copy(selection = selection.copy(relativePath = WorkspaceRelativePath.parseC("other").toOption.get)))
        reject(created.copy(selection = selection.copy(branch = GitBranchName.parseC("other").toOption.get)))
        reject(created.copy(token = "a" * 64))
        Files.writeString(path.resolve("tracked.txt"), "changed\n")
        reject()
        Files.writeString(path.resolve("tracked.txt"), "fixture\n")
        Files.writeString(path.resolve("untracked.txt"), "user\n")
        reject()
        Files.delete(path.resolve("untracked.txt"))
        Files.writeString(path.resolve("ignored.txt"), "user\n")
        reject()
        Files.delete(path.resolve("ignored.txt"))
        setup(path, "update-index", "--assume-unchanged", "tracked.txt")
        reject()
        setup(path, "update-index", "--no-assume-unchanged", "tracked.txt")
        setup(path, "update-index", "--skip-worktree", "tracked.txt")
        reject()
        setup(path, "update-index", "--no-skip-worktree", "tracked.txt")
        Files.writeString(path.resolve("tracked.txt"), "new commit\n")
        setup(path, "add", "tracked.txt")
        setup(path, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "commit", "-m", "move head")
        reject()
        setup(path, "reset", "--hard", head.value)
        setup(original.checkout, "worktree", "lock", path.toString)
        _value(fixture, GitOperation.ReconnectManagedWorktree(created, head), "git") shouldBe GitManagedWorktreeReconnect.Present(created)
        reject()
        setup(original.checkout, "worktree", "unlock", path.toString)
        behavior.retireManagedWorktreeC(fixture.target, created, head).toOption.get match {
          case GitManagedWorktreeRetirementAttempt.Observed(value) => value.outcome shouldBe GitExecutionOutcome.Succeeded
          case other => fail(s"Expected successful retirement, got $other")
        }
        _value(fixture, GitOperation.ReconnectManagedWorktree(created, head), "git") shouldBe GitManagedWorktreeReconnect.AbsentUnattributed
        // Fixture-only replacement uses the retained branch, never deleting a ref.
        setup(original.checkout, "worktree", "add", "--", path.toString, "feature")
        val link = Files.readString(path.resolve(".git")).trim
        link should startWith ("gitdir: ")
        val admin = Paths.get(link.stripPrefix("gitdir: "))
        Files.writeString(admin.resolve("cncf-managed-instance"), "0123456789abcdef0123456789abcdef\n")
        _value(fixture, GitOperation.ReconnectManagedWorktree(created, head), "git") shouldBe GitManagedWorktreeReconnect.DifferentInstance
        reject()
        Files.exists(path.resolve("tracked.txt")) shouldBe true
        Files.exists(original.checkout.resolve(".git/refs/heads/feature")) shouldBe true
      } finally { driver.close(); original.close() }
    }

    "retain a missing or incomplete removal receipt and never replay during reconnect" in {
      val real = new LocalProcessExecutionDriver()
      val original = create(driver = Some(real), baseOverride = Some(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()))
      try {
        initialize(original, Map("tracked.txt" -> "fixture\n"))
        setup(original.root, "init", "--bare", original.endpoint)
        setup(original.checkout, "remote", "add", "origin", original.endpoint)
        setup(original.checkout, "push", original.endpoint, "main:refs/heads/main")
        val parent = Files.createDirectory(original.root.resolve("destinations"))
        val selection = GitManagedWorktreeSelection(WorkspaceId.parseC("managed-parent").toOption.get,
          WorkspaceRelativePath.parseC("selected").toOption.get, GitBranchName.parseC("feature").toOption.get)
        val plan = _managed_plan(original, parent, selection)
        val fixture = _configured(original, plan, real)
        val head = _value(fixture, GitOperation.Head)
        val initial = new GitSpecBehavior(Behavior.Core(fixture.context, None, None))
        val instance = {
          given UnitOfWork = new UnitOfWork(fixture.context)
          initial.createIdentifiedManagedWorktreeC(fixture.target, selection, head).toOption.get match {
            case GitIdentifiedManagedWorktreeAttempt.Observed(value) => value.valueC.toOption.get
            case other => fail(s"Expected identified worktree, got $other")
          }
        }
        var removals = 0
        var missing = true
        val intercept = new ProcessExecutionDriver {
          val safeIdentity = "managed-retire-interceptor"
          def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = {
            if (execution.effectiveArguments.sliding(2).exists(_ == Vector("worktree", "remove"))) {
              removals += 1
              if (missing) Consequence.serviceUnavailable("fixture missing removal receipt")
              else new DeterministicProcessExecutionDriver(Map(execution.request.capability ->
                result("", ProcessExecutionTermination.TerminationUnconfirmed))).startC(execution)
            } else real.startC(execution)
          }
        }
        val intercepted = _configured(original, plan, intercept)
        val behavior = new GitSpecBehavior(Behavior.Core(intercepted.context, None, None))
        given UnitOfWork = new UnitOfWork(intercepted.context)
        behavior.retireManagedWorktreeC(intercepted.target, instance, head).toOption.get shouldBe a[GitManagedWorktreeRetirementAttempt.Uncertain]
        removals shouldBe 1
        _value(intercepted, GitOperation.ReconnectManagedWorktree(instance, head), "git") shouldBe GitManagedWorktreeReconnect.Present(instance)
        removals shouldBe 1
        // A separate identified worktree exercises an incomplete result; the UNKNOWN
        // first intent above is never dispatched again.
        val other = selection.copy(relativePath = WorkspaceRelativePath.parseC("second").toOption.get,
          branch = GitBranchName.parseC("feature-two").toOption.get)
        val otherPlan = _managed_plan(original, parent, other)
        val otherReal = _configured(original, otherPlan, real)
        val otherBehavior = new GitSpecBehavior(Behavior.Core(otherReal.context, None, None))
        val otherInstance = {
          given UnitOfWork = new UnitOfWork(otherReal.context)
          otherBehavior.createIdentifiedManagedWorktreeC(otherReal.target, other, head).toOption.get match {
            case GitIdentifiedManagedWorktreeAttempt.Observed(value) => value.valueC.toOption.get
            case otherResult => fail(s"Expected second worktree, got $otherResult")
          }
        }
        missing = false
        val otherInterrupted = _configured(original, otherPlan, intercept)
        val otherInterruptedBehavior = new GitSpecBehavior(Behavior.Core(otherInterrupted.context, None, None))
        locally {
          given UnitOfWork = new UnitOfWork(otherInterrupted.context)
          otherInterruptedBehavior.retireManagedWorktreeC(otherInterrupted.target, otherInstance, head).toOption.get match {
            case GitManagedWorktreeRetirementAttempt.Observed(value) => value.outcome shouldBe GitExecutionOutcome.ConflictObservationRequired
            case otherResult => fail(s"Expected incomplete observed receipt, got $otherResult")
          }
        }
        removals shouldBe 2
        _value(otherInterrupted, GitOperation.ReconnectManagedWorktree(otherInstance, head), "git") shouldBe GitManagedWorktreeReconnect.Present(otherInstance)
        removals shouldBe 2
      } finally { real.close(); original.close() }
    }

    "distinguish a missing creation receipt from rejection before launch" in {
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver), baseOverride = Some(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()))
      try {
        initialize(original, Map("tracked.txt" -> "fixture\n"))
        val parent = Files.createDirectory(original.root.resolve("destinations"))
        val selection = GitManagedWorktreeSelection(WorkspaceId.parseC("managed-parent").toOption.get,
          WorkspaceRelativePath.parseC("selected").toOption.get, GitBranchName.parseC("feature").toOption.get)
        val plan = _managed_plan(original, parent, selection)
        val head = _value(_configured(original, plan, driver), GitOperation.Head)
        val listing = result(s"worktree ${original.checkout.toRealPath()}\u0000HEAD ${head.value}\u0000branch refs/heads/main\u0000\u0000")
        // The eighth invocation reaches worktree add but returns no driver receipt.
        val simulated = new GitSelectedCommitSpecDriver(Vector(result(original.checkout.toRealPath().toString + "\n"),
          result(original.endpoint + "\n"), result(head.value + "\trefs/heads/main\n"), result("commit\n"),
          result("", ProcessExecutionTermination.Exited(1)), listing, listing))
        val fixture = _configured(original, plan, simulated)
        val behavior = new GitSpecBehavior(Behavior.Core(fixture.context, None, None))
        given UnitOfWork = new UnitOfWork(fixture.context)
        val attempt = behavior.createManagedWorktreeC(fixture.target, selection, head).toOption.get
        attempt match {
          case GitManagedWorktreeAttempt.Uncertain(target, selected, expected, conclusion) =>
            target shouldBe fixture.target
            selected shouldBe selection
            expected shouldBe head
            conclusion.display should include ("Unexpected selected-commit subprocess")
          case other => fail(s"Expected missing-receipt uncertainty, got $other")
        }
        simulated.executions should have size 8
        simulated.executions.count(_.effectiveArguments.takeRight(7).take(2) == Vector("worktree", "add")) shouldBe 1
        val other = selection.copy(relativePath = WorkspaceRelativePath.parseC("other").toOption.get)
        val rejected = behavior.createManagedWorktreeC(fixture.target, other, head).toOption.get
        rejected shouldBe a[GitManagedWorktreeAttempt.Rejected]
        simulated.executions should have size 8
      } finally { driver.close(); original.close() }
    }

    "require observation after an unconfirmed creation process" in {
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver), baseOverride = Some(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()))
      try {
        initialize(original, Map("tracked.txt" -> "fixture\n"))
        val parent = Files.createDirectory(original.root.resolve("destinations"))
        val selection = GitManagedWorktreeSelection(WorkspaceId.parseC("managed-parent").toOption.get,
          WorkspaceRelativePath.parseC("selected").toOption.get, GitBranchName.parseC("feature").toOption.get)
        val plan = _managed_plan(original, parent, selection)
        val real = _configured(original, plan, driver)
        val head = _value(real, GitOperation.Head)
        val interrupted = result("", ProcessExecutionTermination.TerminationUnconfirmed)
        val listing = result(s"worktree ${original.checkout.toRealPath()}\u0000HEAD ${head.value}\u0000branch refs/heads/main\u0000\u0000")
        val simulated = new GitSelectedCommitSpecDriver(Vector(result(original.checkout.toRealPath().toString + "\n"), result(original.endpoint + "\n"),
          result(head.value + "\trefs/heads/main\n"), result("commit\n"),
          result("", ProcessExecutionTermination.Exited(1)), listing, listing, interrupted))
        val fixture = _configured(original, plan, simulated)
        val answer = GitExecutionSpecSupport.execute(fixture, GitOperation.CreateManagedWorktree(selection, head)).toOption.get
        answer.outcome shouldBe GitExecutionOutcome.ConflictObservationRequired
        answer.processResult shouldBe interrupted
        simulated.executions should have size 8
      } finally { driver.close(); original.close() }
    }
    "observe linked checkouts without changing their refs, index or contents" in {
      Given("a main checkout and a linked branch with spaces in its path")
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver), checkoutName = "main checkout")
      try {
        initialize(original, Map("tracked.txt" -> "original\n"))
        val linked = original.root.resolve("linked checkout")
        setup(original.checkout, "worktree", "add", "-b", "feature", linked.toString)
        Files.writeString(original.checkout.resolve("tracked.txt"), "dirty\n")
        val fixture = _configured(original, _plan(original).toOption.get, driver)
        val head = _value(fixture, GitOperation.Head)
        val index = Files.readAllBytes(original.checkout.resolve(".git/index")).toVector
        When("the admitted read-only Git UoW lists native worktrees")
        val entries = _value(fixture, GitOperation.Worktrees)
        val linkedfixture = original.copy(checkout = linked)
        val linkedentries = _value(_configured(linkedfixture, _plan(linkedfixture).toOption.get, driver), GitOperation.Worktrees)
        Then("both identities are retained and the source state remains unchanged")
        entries.map(x => (x.path, x.branch.map(_.value))).toSet shouldBe
          Set((original.checkout.toRealPath().toString, Some("main")), (linked.toRealPath().toString, Some("feature")))
        linkedentries shouldBe entries
        _value(fixture, GitOperation.Head) shouldBe head
        Files.readAllBytes(original.checkout.resolve(".git/index")).toVector shouldBe index
        Files.readString(original.checkout.resolve("tracked.txt")) shouldBe "dirty\n"
        Files.readString(linked.resolve("tracked.txt")) shouldBe "original\n"
      } finally { driver.close(); original.close() }
    }

    "refuse missing workspace and capability grants" in {
      Given("a repository with independently missing workspace or process authority")
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver))
      try {
        val noaccess = _configured(original, _plan(original, granted = false).toOption.get, driver)
        val noworkspace = _plan(original, workspacegranted = false)
        When("the caller requests the metadata operation")
        val denied = GitExecutionSpecSupport.execute(noaccess, GitOperation.Worktrees)
        val absent = noworkspace
        Then("both requests fail admission")
        denied.isSuccess shouldBe false
        absent.isSuccess shouldBe false
      } finally { driver.close(); original.close() }
    }
  }

  "Run-selected Git data" should {
    "stage and commit actual run paths while preserving unrelated dirty work through the ordinary UoW" in {
      Given("a granted repository family with real files and no configured selected paths or message")
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver))
      try {
        initialize(original, Map("selected.txt" -> "before\n", "unrelated.txt" -> "keep\n"))
        val fixture = _configured(original, _plan(original).toOption.get, driver)
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        Files.writeString(fixture.checkout.resolve("selected.txt"), "after\n")
        Files.writeString(fixture.checkout.resolve("unrelated.txt"), "unrelated edit\n")
        val id = GitSelectionId.parseC("actual-step").toOption.get
        val data = GitSelectionParameters(id, Vector(GitPath.parseC("selected.txt").toOption.get), Some("Actual selected Step"))
        val selected = fixture.copy(target = GitTarget(workspaceId, Some(data)))
        When("a run supplies typed stage, index and commit intents using its actual selected paths")
        GitExecutionSpecSupport.execute(selected, GitOperation.StageSelectedAll(id)).toOption.get.valueC.toOption.get
        val check = GitExecutionSpecSupport.execute(selected, GitOperation.CheckSelectedIndex(id, parent)).toOption.get.valueC.toOption.get
        val changes = GitExecutionSpecSupport.execute(selected, GitOperation.SelectedIndexChanges(id, parent)).toOption.get.valueC.toOption.get
        GitExecutionSpecSupport.execute(selected, GitOperation.CommitSelected(id)).toOption.get.valueC.toOption.get
        val status = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get.valueC.toOption.get
        Then("only the selected path is committed and the unrelated worktree edit remains")
        check.isClean shouldBe true
        changes.map(_.path.value) shouldBe Vector("selected.txt")
        status.map(_.path.value) shouldBe Vector("unrelated.txt")
        Files.readString(fixture.checkout.resolve(".git/logs/HEAD")) should include("commit: Actual selected Step")
      } finally { driver.close(); original.close() }
    }

    "retain both checkpoint grants and their stricter execution limits for a selected commit" in {
      Given("independent creation and installation capabilities with different finite host and grant bounds")
      val fixture = create()
      try {
        val create = declaration(GitOperationKind.CreateCheckpoint, fixture.endpoint)
        val install = declaration(GitOperationKind.InstallCheckpoint, fixture.endpoint)
          .copy(limits = limits.copy(executionTimeoutMillis = Some(1000L)))
        val binding = fixture.workspace.bindingC(workspaceId).toOption.get
        val policy = ProcessExecutionPolicy.createC(Vector(definition(binding, create).toOption.get,
          definition(binding, install).toOption.get)).toOption.get
        def configured(withInstallation: Boolean) = {
          val grants = Vector(ProcessExecutionGrant(create.capability)) ++
            (if (withInstallation) Vector(ProcessExecutionGrant(install.capability,
              ProcessExecutionLimits(stdoutBytes = Some(512L)))) else Vector.empty)
          val admission = ProcessExecutionAdmission.forComponentsC(policy, Map(owner -> grants)).toOption.get
          fixture.copy(admission = admission, context = contextFor(fixture.root, Some(fixture.workspace),
            Some(admission), fixture.profile.driver, owner))
        }
        val granted = configured(true)
        val missing = configured(false)
        val id = GitSelectionId.parseC("actual-step").toOption.get
        val target = GitTarget(workspaceId, Some(GitSelectionParameters(id,
          Vector(GitPath.parseC("selected.txt").toOption.get), Some("Actual selected Step"))))
        When("the ordinary admission resolves the selected commit without starting a process")
        val resolved = GitExecutionAdmission.resolveC(granted.context, target, GitOperation.CommitSelected(id)).toOption.get
        val denied = GitExecutionAdmission.resolveC(missing.context, target, GitOperation.CommitSelected(id))
        Then("creation never substitutes for installation authority or discards the installation bounds")
        resolved.effectiveLimits.executionTimeoutMillis shouldBe Some(1000L)
        resolved.effectiveLimits.stdoutBytes shouldBe Some(512L)
        denied.isSuccess shouldBe false
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "reject a null selection container at the existing typed input boundary" in {
      Given("a granted repository target with an invalid optional selection container")
      val fixture = create()
      try {
        val configured = _configured(fixture, _plan(fixture).toOption.get, fixture.profile.driver)
        When("ordinary typed Git admission receives that target")
        val result = GitExecutionAdmission.resolveC(configured.context, GitTarget(workspaceId, null), GitOperation.Root)
        Then("it returns a typed failure and does not start a process")
        result.isSuccess shouldBe false
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }
  }

  "E1 Repository Git family route" must afterWord(
    "in spec:typed-git-execution, example:E1, rules:R1,R2,R3, phase:GIT-ROUTE-20261026-01") {
    "resolve exactly the current closed 29 nonselected kinds through the existing typed admission" in {
      Given("R1 R2: a single repository declaration with a deliberately closed operation family")
      val fixture = create()
      try {
        val expected = Set("branch", "root", "worktrees", "remote-tip", "head", "tree", "status", "shallow", "replacements",
          "merge-head", "tracking-tip", "relation", "merge-base", "stage-full-state", "index-tree", "unmerged-index",
          "fetch", "fast-forward", "pending-merge", "commit-pending", "push", "create-checkpoint", "install-checkpoint",
          "commit-metadata", "blob-content", "check-pending-index", "pending-diff", "pending-paths", "tree-changes")
        val operations = GitExecutionSpecSupport.operations.filter(operation => expected.contains(operation.kind.wireName))
        val profile = ProcessExecutionTestProfile(operations.map { operation =>
          ProcessCapabilityId.parseC("repository-" + operation.kind.wireName).toOption.get ->
            result(sample(operation.kind, fixture.checkout))
        }.toMap)
        val configured = _configured(fixture, _plan(fixture).toOption.get, profile.driver)
        When("each fixed family member is interpreted using a bounded deterministic process receipt")
        val results = operations.map(operation => GitExecutionSpecSupport.execute(configured, operation))
        Then("all 29 current members retain derived identities and the family contract is explicitly enumerated")
        expected should have size 29
        operations.map(_.kind.wireName).toSet shouldBe expected
        val directOnly = Vector(GitOperation.RepositoryDirectories, GitOperation.CandidateIndexLinks,
          GitOperation.CandidateIndexChanges(objectId), GitOperation.CandidateFilters, GitOperation.CandidateStatus)
        val directOnlyNames = Set("repository-directories", "candidate-index-links", "candidate-index-changes",
          "candidate-filters", "candidate-status")
        directOnly.map(_.kind.wireName).toSet shouldBe directOnlyNames
        GitOperationKind.values.toVector.filterNot(_.selected).map(_.wireName).toSet shouldBe
          (expected ++ directOnlyNames ++ Set("create-managed-worktree", "observe-managed-worktree", "retire-managed-worktree", "reconnect-managed-worktree"))
        directOnly.foreach { operation =>
          GitExecutionAdmission.resolveC(configured.context, GitTarget(workspaceId, None), operation).isFaillure shouldBe true
        }
        val managedSelection = GitManagedWorktreeSelection(workspaceId, WorkspaceRelativePath.parseC("ungranted").toOption.get,
          GitBranchName.parseC("ungranted").toOption.get)
        val ungrantedInstance = GitManagedWorktreeInstance(workspaceId, managedSelection, "a" * 64)
        GitExecutionAdmission.resolveC(configured.context, GitTarget(workspaceId, None),
          GitOperation.RetireManagedWorktree(ungrantedInstance, objectId)).isFaillure shouldBe true
        GitExecutionAdmission.resolveC(configured.context, GitTarget(workspaceId, None),
          GitOperation.ReconnectManagedWorktree(ungrantedInstance, objectId)).isFaillure shouldBe true
        results.foreach(_.toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded)
        profile.driver.executions.map(_.request.capability.print).toSet shouldBe expected.map("repository-" + _)
        profile.driver.executions.foreach { execution =>
          execution.definition.safeProgramIdentity shouldBe execution.request.capability.print
          val metadata = execution.definition._git_metadata.get
          metadata.binding should be theSameInstanceAs configured.workspace.bindingC(workspaceId).toOption.get
          metadata.commitIdentity.isDefined shouldBe metadata.kind.requiresIdentity
          metadata.selectionId shouldBe None
          metadata.selectedPath shouldBe None
          metadata.selectedPaths shouldBe empty
          metadata.commitMessage shouldBe None
        }
      } finally fixture.close()
    }

    "observe and synchronize a local bare remote through one repository declaration and the existing typed UoW" in {
      Given("R1 R2 R3: one host repository family and the actual owner's independent Manage and process grants")
      val driver = new LocalProcessExecutionDriver()
      val original = create(driver = Some(driver))
      try {
        initialize(original, Map("tracked.txt" -> "initial\n"))
        setup(original.root, "init", "--bare", original.endpoint)
        val plan = _plan(original).toOption.get
        val fixture = _configured(original, plan, driver)
        When("the typed Git route observes the checkout, stages full state and installs and pushes a checkpoint")
        val root = _value(fixture, GitOperation.Root)
        val first = _value(fixture, GitOperation.Head)
        _value(fixture, GitOperation.Push(first, branchName))
        val initialtip = _value(fixture, GitOperation.RemoteTip)
        _value(fixture, GitOperation.Fetch)
        Files.writeString(fixture.checkout.resolve("tracked.txt"), "changed\n")
        Files.writeString(fixture.checkout.resolve("added.txt"), "added\n")
        _value(fixture, GitOperation.StageFullState)
        val paths = _value(fixture, GitOperation.PendingPaths(first))
        val check = _value(fixture, GitOperation.CheckPendingIndex(first))
        val diff = _value(fixture, GitOperation.PendingDiff(first))
        val tree = _value(fixture, GitOperation.IndexTree)
        val checkpoint = _value(fixture, GitOperation.CreateCheckpoint(tree, first))
        _value(fixture, GitOperation.InstallCheckpoint(checkpoint, first))
        val head = _value(fixture, GitOperation.Head)
        val metadata = _value(fixture, GitOperation.CommitMetadata(head))
        _value(fixture, GitOperation.Push(head, branchName))
        _value(fixture, GitOperation.Fetch)
        val remotetip = _value(fixture, GitOperation.RemoteTip)
        val tracking = _value(fixture, GitOperation.TrackingTip)
        val relation = _value(fixture, GitOperation.Relation)
        val status = _value(fixture, GitOperation.Status)
        Then("the original admission and lifecycle produce real values with the internally derived program identities")
        root shouldBe fixture.checkout.toRealPath().toString
        initialtip shouldBe GitRemoteTip(branchName, first)
        paths.map(_.value).toSet shouldBe Set("tracked.txt", "added.txt")
        check.isClean shouldBe true
        diff.text should include("+changed")
        head shouldBe checkpoint
        metadata shouldBe GitCommitMetadata(head, tree, Vector(first))
        remotetip shouldBe GitRemoteTip(branchName, checkpoint)
        tracking shouldBe Some(checkpoint)
        relation shouldBe GitHistoryCounts(0, 0)
        status shouldBe empty
        plan.gitDeclarations shouldBe empty
        plan.gitRepositoryDeclarations should have size 1
        plan.grants(owner) shouldBe Vector(ProcessExecutionGrant(_capability))
      } finally { driver.close(); original.close() }
    }
  }

  "E2 Repository Git family authority" must afterWord(
    "in spec:typed-git-execution, example:E2, rules:R2,R3,R4, phase:GIT-ROUTE-20261026-01") {
    "deny another component, missing process authority, missing Manage and undeclared workspaces before launch" in {
      Given("R2 R3 R4: a repository family whose public grant belongs only to its declared actual component")
      val fixture = create()
      try {
        val plan = _plan(fixture).toOption.get
        val other = _configured(fixture, plan, fixture.profile.driver, ComponentId("org.example.Other"))
        val ungranted = _configured(fixture, _plan(fixture, granted = false).toOption.get, fixture.profile.driver)
        val readonly = _plan(fixture, permission = WorkspacePermission.ReadOnly)
        val missing = _plan(fixture, workspacegranted = false)
        val outside = _configured(fixture, plan, fixture.profile.driver).copy(
          target = GitTarget(WorkspaceId.parseC("outside").toOption.get))
        When("each denied interpretation requests the otherwise valid typed Root operation")
        val denied = Vector(other, ungranted, outside).map(GitExecutionSpecSupport.execute(_, GitOperation.Root))
        Then("neither family installation nor workspace existence manufactures caller authority")
        denied.foreach(_.isFaillure shouldBe true)
        readonly.isFaillure shouldBe true
        missing.isFaillure shouldBe true
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "leave all five selected kinds under their independent explicit declarations and grants" in {
      Given("R4: family authority alone and the same family alongside explicit selected declarations")
      val fixture = create()
      try {
        val family = _configured(fixture, _plan(fixture).toOption.get, fixture.profile.driver)
        val ungranted = _configured(fixture, _plan(fixture, selected = true, selectedgranted = false).toOption.get, fixture.profile.driver)
        val explicit = _configured(fixture, _plan(fixture, selected = true).toOption.get, fixture.profile.driver)
        val operations = GitExecutionSpecSupport.operations.filter(_.kind.selected)
        When("typed selected operations resolve through the current actual component")
        val denied = Vector(family, ungranted).flatMap(configured =>
          operations.map(operation => GitExecutionSpecSupport.execute(configured, operation)))
        val admitted = GitExecutionSpecSupport.execute(explicit, GitOperation.StageSelected(selectionId))
        Then("the repository grant cannot resolve selected operations and the old explicit route remains usable")
        denied.foreach(_.isFaillure shouldBe true)
        admitted.toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        fixture.profile.driver.executions.head.definition.safeProgramIdentity shouldBe "git-stage-selected"
        fixture.profile.driver.executions should have size 1
      } finally fixture.close()
    }
  }

  "E4 Repository Git executable selection" must afterWord(
    "in spec:typed-git-execution, example:E4, rules:R3,R5,R6, phase:GIT-ROUTE-20261026-01") {
    "use an omitted executable from effective PATH and honor an explicit override independently of PATH" in {
      Given("R6: ordinary Git available on a configured absolute PATH and an explicit executable with an empty PATH")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      try {
        initialize(fixture, Map("tracked.txt" -> "initial\n"))
        val defaultplan = _plan(fixture).toOption.get
        val overrideplan = _plan(fixture, gitexecutable = Some(Paths.get("/usr/bin/git")), environment = Map("PATH" -> "")).toOption.get
        val nogitoverride = _plan(fixture, gitexecutable = Some(Paths.get("/usr/bin/git")),
          environment = Map("PATH" -> fixture.root.toString)).toOption.get
        val inherited = _plan(fixture, environment = Map.empty).toOption.get
        When("each host-selected route executes the typed Root observation")
        val roots = Vector(defaultplan, overrideplan, nogitoverride, inherited).map(plan =>
          _value(_configured(fixture, plan, driver), GitOperation.Root))
        val profile = ProcessExecutionTestProfile(Map(ProcessCapabilityId.parseC("repository-root").toOption.get ->
          result(sample(GitOperationKind.Root, fixture.checkout))))
        val configured = _configured(fixture, inherited, profile.driver)
        val observed = GitExecutionSpecSupport.execute(configured, GitOperation.Root)
        Then("the original optional public choice is retained and inherited PATH is installed for the child process")
        roots.foreach(_ shouldBe fixture.checkout.toRealPath().toString)
        defaultplan.gitRepositoryDeclarations.head.gitExecutable shouldBe None
        overrideplan.gitRepositoryDeclarations.head.gitExecutable shouldBe Some(Paths.get("/usr/bin/git"))
        inherited.gitRepositoryDeclarations.head.environment shouldBe empty
        observed.toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        profile.driver.executions.head.definition._environment.values("PATH") shouldBe sys.env("PATH")
      } finally { driver.close(); fixture.close() }
    }

    "report unavailable Git honestly and reject invalid overrides without searching a valid PATH" in {
      Given("R6: a PATH with no git, unsafe PATH entries and unavailable or nonexecutable explicit overrides")
      val fixture = create()
      try {
        val plain = Files.writeString(fixture.root.resolve("plain-git"), "not executable\n")
        When("the family creator resolves only its declared executable policy")
        val missing = _plan(fixture, environment = Map("PATH" -> fixture.root.toString))
        val unsafe = Vector("", ":/usr/bin", "/usr/bin:", "relative:/usr/bin").map(path =>
          _plan(fixture, environment = Map("PATH" -> path)))
        val invalid = Vector(fixture.root.resolve("missing-git"), plain, fixture.root).map(path =>
          _plan(fixture, gitexecutable = Some(path)))
        Then("no alternate executable or working-directory search replaces the requested route")
        missing.isFaillure shouldBe true
        missing.toString should include("git")
        missing.toString should include("PATH")
        (unsafe ++ invalid).foreach(_.isFaillure shouldBe true)
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }
  }
}
