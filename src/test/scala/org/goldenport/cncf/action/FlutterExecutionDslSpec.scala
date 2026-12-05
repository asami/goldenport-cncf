/**
 * @since   Dec.  4, 2026
 * @version Dec.  5, 2026
 */
package org.goldenport.cncf.action

import org.goldenport.Consequence
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkEffectClass, UnitOfWorkInterpreter, UnitOfWorkOp, UnitOfWorkProgramRecorder, UnitOfWorkProgramStubProvider}
import org.goldenport.cncf.workspace.*
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.workarea.{FileWorkArea, WorkArea, WorkAreaGroup, WorkAreaId, WorkAreaSpace}
import org.goldenport.protocol.Protocol
import java.nio.file.{Files, Paths, Path}
import java.util.Comparator
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

@org.goldenport.cncf.validation.annotation.ValidationSpecification(
  declaration = classOf[org.goldenport.cncf.validation.AdmissionTestDeclaration])
final class FlutterExecutionDslSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "Flutter DSL" should {
    "record each operation as one external intent without performing admission" in {
      Given("the bounded Flutter fixture")
      val behavior = new FlutterDslBehavior(null)
      val workspace = WorkspaceId.parseC("project").toOption.get
      val analyze = FlutterAnalyzeTarget(workspace, "local")
      val test = FlutterTestTarget(workspace, "local")
      val build = FlutterBuildTarget(workspace, "local")
      val missing = Consequence.serviceUnavailable("fixture: no admission").conclusion
      val provider = new UnitOfWorkProgramStubProvider {
        def resultFor[A](ordinal: Int, operation: UnitOfWorkOp[A]): Consequence[A] = operation match {
          case UnitOfWorkOp.FlutterExecAttempt(target, kind) =>
            Consequence.success(FlutterExecutionAttempt.AdmissionRejected(target, kind, missing))
          case _ => Consequence.Failure(missing)
        }
      }
      When("the attempt operations are recorded")
      val attempts = Vector(behavior.analyzeattempt(analyze), behavior.testattempt(test), behavior.buildattempt(build))
        .map(UnitOfWorkProgramRecorder.record(_, provider))
      Then("each attempt records its typed external intent")
      attempts.map(_.occurrences.map(_.operation)) shouldBe Vector(
        Vector(UnitOfWorkOp.FlutterExecAttempt(analyze, FlutterOperation.Analyze)),
        Vector(UnitOfWorkOp.FlutterExecAttempt(test, FlutterOperation.Test)),
        Vector(UnitOfWorkOp.FlutterExecAttempt(build, FlutterOperation.Build)))
      When("the ordinary operations are recorded")
      val ordinary = Vector(behavior.analyze(analyze), behavior.test(test), behavior.build(build))
        .map(UnitOfWorkProgramRecorder.record(_, provider))
      Then("each ordinary operation records its typed external intent")
      ordinary.map(_.occurrences.map(_.operation)) shouldBe Vector(
        Vector(UnitOfWorkOp.FlutterExec(analyze, FlutterOperation.Analyze)),
        Vector(UnitOfWorkOp.FlutterExec(test, FlutterOperation.Test)),
        Vector(UnitOfWorkOp.FlutterExec(build, FlutterOperation.Build)))
      (attempts ++ ordinary).foreach(_.occurrences.map(_.effectClass) shouldBe Vector(UnitOfWorkEffectClass.External))
    }

    "admit only an authorized workspace and capability and retain the driver receipt" in {
      Given("the bounded Flutter fixture")
      val base = Files.createDirectories(Paths.get("target", "flutter-dsl-spec").toAbsolutePath)
      val root = Files.createTempDirectory(base, "fixture-")
      val checkout = Files.createDirectory(root.resolve("checkout"))
      val executable = Files.createSymbolicLink(root.resolve("flutter"), Paths.get("/usr/bin/true"))
      val workspaceid = WorkspaceId.parseC("project").toOption.get
      val owner = ComponentId("org.goldenport.spec.FlutterOwner")
      val capability = ProcessCapabilityId.parseC("flutter-analyze").toOption.get
      val limits = ProcessExecutionLimits(Some(5000L), Some(5000L), Some(100L), Some(65536L),
        Some(65536L), Some(65536L), Some(16L), Some(65536L), Some(16L), Some(65536L), Some(65536L))
      val workspace = WorkspaceExecutionAdmission.createC(Vector(workspaceid -> checkout),
        Vector(WorkspaceGrant(owner, workspaceid, WorkspacePermission.Manage))).toOption.get
      val binding = workspace.bindingC(workspaceid).toOption.get
      val definition = FlutterProgramDefinition.prepareC("local", FlutterOperation.Analyze, capability,
        "fixture-flutter", executable, limits, Map.empty).toOption.get.bindC(binding).toOption.get
      val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
      val receipt = ProcessExecutionResult(ProcessExecutionTermination.Exited(7),
        ProcessExecutionCapture(Vector(1.toByte), 1L, false), ProcessExecutionCapture(Vector.empty, 0L, false),
        Vector.empty, 17L, "fixture-flutter")
      val profile = ProcessExecutionTestProfile(Map(capability -> receipt))
      def context(grant: Boolean, workspaceadmission: Option[WorkspaceExecutionAdmission]): ExecutionContext = {
        val admission = ProcessExecutionAdmission.forComponentsC(policy,
          Map(owner -> (if (grant) Vector(ProcessExecutionGrant(capability)) else Vector.empty))).toOption.get
        val areas = Files.createDirectories(root.resolve("areas"))
        val space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(
          WorkAreaId("flutter_spec"), WorkArea.Limit(None, None, None), areas)))
        GlobalContext.set(GlobalContext(space))
        val execution = ExecutionContext.create()
        val runtime = ScopeContext(ScopeKind.Runtime, "flutter-spec", None, execution.observability,
          processexecutiondriveroption = Some(profile.driver), processexecutionadmissionoption = Some(admission),
          workspaceExecutionAdmissionOption = workspaceadmission)
        val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
        execution.withScope(Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown)
          .createChildScope(ScopeKind.Service, "fixture").createChildScope(ScopeKind.Action, "fixture"))
      }
      try {
        val target = FlutterAnalyzeTarget(workspaceid, "local")
        val contexts = Vector(context(true, Some(workspace)), context(false, Some(workspace)), context(true, None))
        When("the interpreter evaluates the operation in each context")
        val results = contexts.map { current =>
          val uow = new UnitOfWork(current)
          try new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.FlutterExecAttempt(target, FlutterOperation.Analyze)).toOption.get
          finally uow.dispose()
        }
        Then("only the authorized context retains the driver receipt")
        results.head match {
          case FlutterExecutionAttempt.Observed(result) =>
            result.target shouldBe target
            result.processResult shouldBe receipt
            result.output shouldBe FlutterOutput.Unavailable
          case other => fail(s"Expected retained process observation: $other")
        }
        results.tail.foreach(_ shouldBe a[FlutterExecutionAttempt.AdmissionRejected])
        profile.driver.executions.size shouldBe 1
        profile.driver.executions.head.request.arguments shouldBe empty

        Given("missing and malformed workspace identities in an otherwise authorized context")
        val invalidids = Vector(null.asInstanceOf[WorkspaceId], "Invalid Workspace".asInstanceOf[WorkspaceId])
        val invalidtargets = invalidids.flatMap(id => Vector(
          (FlutterAnalyzeTarget(id, "local"), FlutterOperation.Analyze),
          (FlutterTestTarget(id, "local"), FlutterOperation.Test),
          (FlutterBuildTarget(id, "local"), FlutterOperation.Build)))
        val launched = profile.driver.executions.size
        When("the interpreter evaluates each typed attempt")
        val rejected = invalidtargets.map { case (invalidtarget, operation) =>
          val uow = new UnitOfWork(contexts.head)
          try new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.FlutterExecAttempt(invalidtarget, operation)).toOption.get
          finally uow.dispose()
        }
        Then("each attempt is rejected before launching a process")
        rejected.foreach(_ shouldBe a[FlutterExecutionAttempt.AdmissionRejected])
        profile.driver.executions.size shouldBe launched
      } finally Using.resource(Files.walk(root)) { stream =>
        stream.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(path => Files.deleteIfExists(path))
      }
    }
  }
}

private final class FlutterDslBehavior(val behaviorCore: Behavior.Core) extends Behavior {
  def analyze(target: FlutterAnalyzeTarget) = flutter_analyze(target)
  def test(target: FlutterTestTarget) = flutter_test(target)
  def build(target: FlutterBuildTarget) = flutter_build(target)
  def analyzeattempt(target: FlutterAnalyzeTarget) = flutter_analyze_attempt(target)
  def testattempt(target: FlutterTestTarget) = flutter_test_attempt(target)
  def buildattempt(target: FlutterBuildTarget) = flutter_build_attempt(target)
}

/** Host-selected qualification, registered when either required input is present. */
final class FlutterExecutionLiveSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  if (sys.env.contains("CNCF_PHASE117_FLUTTER_FIXTURE") || sys.env.contains("CNCF_PHASE117_FLUTTER_SDK"))
    "The admitted Flutter DSL" should {
    "observe real analysis, selected tests and a fresh Web build through a configured V9 host plan" in {
      Given("a phase-private copy of the prepared offline project and the selected SDK")
      val fixture = Paths.get(sys.env.getOrElse("CNCF_PHASE117_FLUTTER_FIXTURE",
        fail("CNCF_PHASE117_FLUTTER_FIXTURE is required")))
      val sdk = Paths.get(sys.env.getOrElse("CNCF_PHASE117_FLUTTER_SDK",
        fail("CNCF_PHASE117_FLUTTER_SDK is required")))
      fixture.isAbsolute shouldBe true
      sdk.isAbsolute shouldBe true
      val base = Files.createDirectories(Paths.get("target", "phase117-flutter-live").toAbsolutePath)
      val root = Files.createTempDirectory(base, "run-")
      val checkout = Files.createDirectory(root.resolve("project"))
      val home = Files.createDirectory(root.resolve("home"))
      val driver = new LocalProcessExecutionDriver()
      try {
        Vector("pubspec.yaml", "pubspec.lock", ".dart_tool/package_config.json", ".dart_tool/package_graph.json", "lib/main.dart",
          "test/widget_test.dart", "web/index.html").foreach { name =>
          val dest = checkout.resolve(name)
          Files.createDirectories(dest.getParent)
          Files.copy(fixture.resolve(name), dest)
        }
        val workspaceid = WorkspaceId.parseC("project").toOption.get
        val owner = ComponentId("org.goldenport.spec.FlutterLive")
        val limits = ProcessExecutionLimits(Some(30000L), Some(600000L), Some(5000L), Some(65536L),
          Some(4194304L), Some(4194304L), Some(64L), Some(65536L), Some(128L),
          Some(100663296L), Some(134217728L))
        val environment = Map("PATH" -> s"${sdk.getParent}:/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin",
          "HOME" -> home.toString, "CI" -> "true", "FLUTTER_SUPPRESS_ANALYTICS" -> "true")
        val operations = Vector(FlutterOperation.Analyze, FlutterOperation.Test, FlutterOperation.Build)
        val capabilities = operations.map(x => ProcessCapabilityId.parseC(s"flutter-${x.toString.toLowerCase}").toOption.get)
        val definitions = operations.zip(capabilities).map { case (operation, capability) =>
          FlutterRuntimeDeclaration(workspaceid, "local", operation, capability,
            s"phase117-${operation.toString.toLowerCase}", sdk, limits, environment)
        }
        val declaration = RuntimeProcessExecutionPlanDeclaration(Vector.empty,
          Map(owner -> capabilities.map(ProcessExecutionGrant(_))), RuntimeProcessExecutionPlanCodec.SCHEMA_V9,
          Vector(WorkspaceRuntimeDeclaration(workspaceid, checkout)),
          Vector(WorkspaceGrant(owner, workspaceid, WorkspacePermission.Manage)), flutterDeclarations = definitions)
        val plan = RuntimeProcessExecutionPlanCodec.encodeDeclarationC(declaration)
          .flatMap(RuntimeProcessExecutionPlanCodec.decode) match {
          case Consequence.Success(value) => value
          case Consequence.Failure(conclusion) => fail(s"V9 Flutter host plan rejected: $conclusion")
        }
        val areas = Files.createDirectory(root.resolve("areas"))
        val space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(
          WorkAreaId("flutter_live"), WorkArea.Limit(None, None, None), areas)))
        val execution = ExecutionContext.create()
        val configured = ScopeContext(ScopeKind.Runtime, "flutter-live", None, execution.observability,
          processexecutiondriveroption = Some(driver), processexecutionadmissionoption = Some(plan.admission),
          workspaceExecutionAdmissionOption = plan.workspaceAdmissionOption)
        val runtime = new ScopeContext() {
          val core: ScopeContext.Core = configured.core
          override def workAreaSpace: WorkAreaSpace = space
        }
        val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
        val context = execution.withScope(Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown)
          .createChildScope(ScopeKind.Service, "fixture").createChildScope(ScopeKind.Action, "fixture"))
        val behavior = new FlutterDslBehavior(null)
        val file = WorkspaceRelativePath.parseC("test/widget_test.dart").toOption.get
        val selected = FlutterTestTarget(workspaceid, "local", FlutterTestSelection.Files(Vector(file)))
        info(s"Flutter qualification workspace=${checkout.toRealPath()} sdk=${sdk.toRealPath()}")
        def _observed_(attempt: FlutterExecutionAttempt): FlutterExecutionResult = attempt match {
          case FlutterExecutionAttempt.Observed(result) => result
          case other => fail(s"Expected observed Flutter execution: $other")
        }
        def _run_(program: org.goldenport.cncf.unitofwork.ExecUowM[FlutterExecutionAttempt]): FlutterExecutionAttempt = {
          val uow = new UnitOfWork(context)
          try new UnitOfWorkInterpreter(uow).run(program).toOption.get
          finally uow.dispose()
        }
        def _excerpt_(capture: ProcessExecutionCapture): String =
          new String(capture.content.take(2048).toArray, java.nio.charset.StandardCharsets.UTF_8)
            .map(c => if (c.isControl && c != '\n' && c != '\t') ' ' else c)
        def _diagnose_(result: FlutterExecutionResult): Unit =
          info(s"Flutter ${result.operation} termination=${result.processResult.termination} " +
            s"observation=${result.observation} stdout[0..2048]=${_excerpt_(result.processResult.stdout)} " +
            s"stderr[0..2048]=${_excerpt_(result.processResult.stderr)}")
        When("the three typed attempts run against the same admitted project")
        val analysis = _observed_(_run_(behavior.analyzeattempt(FlutterAnalyzeTarget(workspaceid, "local"))))
        _diagnose_(analysis)
        val tests = _observed_(_run_(behavior.testattempt(selected)))
        _diagnose_(tests)
        val build = _observed_(_run_(behavior.buildattempt(FlutterBuildTarget(workspaceid, "local"))))
        _diagnose_(build)
        Then("the process receipts and attributed observations establish each operation")
        Vector(analysis, tests, build).foreach(_.processResult.termination shouldBe ProcessExecutionTermination.Exited(0))
        analysis.observation match {
          case FlutterObservation.Analysis(value) => value.diagnostics shouldBe empty
          case other => fail(s"Expected complete clean analysis: $other")
        }
        tests.observation match {
          case FlutterObservation.Test(value) =>
            value.selection shouldBe selected.selection
            value.selectionCovered shouldBe true
            value.successful shouldBe true
            value.passed shouldBe 2
            value.cases.map(_.name).toSet shouldBe Set("shows the qualification label", "executes a second test case")
          case other => fail(s"Expected complete selected tests: $other")
        }
        build.observation match {
          case FlutterObservation.Build(value) =>
            value.files.map(_.relativePath) should contain allOf ("index.html", "main.dart.js")
            value.files.foreach(x => x.sha256 should fullyMatch regex "[0-9a-f]{64}")
            info(s"Flutter Web artifacts: ${value.files.map(x => s"${x.relativePath}:${x.size}:${x.sha256}").mkString(",")}")
          case other => fail(s"Expected fresh Web artifacts: $other")
        }
        Vector(analysis, tests, build).foreach(x => info(s"Flutter evidence target=${x.target} operation=${x.operation} " +
          s"termination=${x.processResult.termination} elapsedMillis=${x.processResult.elapsedMillis} observation=${x.observation}"))
        Given("a missing explicitly selected test and an invalid source in the private project")
        val missing = FlutterTestTarget(workspaceid, "local", FlutterTestSelection.Files(Vector(
          WorkspaceRelativePath.parseC("test/missing_test.dart").toOption.get)))
        val invalid = checkout.resolve("lib/phase117_invalid.dart")
        Files.writeString(invalid, "void broken( {\n")
        When("the two typed attempts are evaluated")
        val rejected = _run_(behavior.testattempt(missing))
        val failed = _observed_(_run_(behavior.analyzeattempt(FlutterAnalyzeTarget(workspaceid, "local"))))
        _diagnose_(failed)
        Then("selection is rejected before launch and the real analysis reports diagnostics")
        rejected shouldBe a[FlutterExecutionAttempt.AdmissionRejected]
        failed.processResult.termination should not be ProcessExecutionTermination.Exited(0)
        failed.observation match {
          case FlutterObservation.Analysis(value) => value.diagnostics.exists(_.path == "lib/phase117_invalid.dart") shouldBe true
          case other => fail(s"Expected attributed failed analysis: $other")
        }
        info(s"Flutter rejected selection=$rejected; failed analysis termination=${failed.processResult.termination} observation=${failed.observation}")
      } finally {
        driver.close()
        Using.resource(Files.walk(root)) { stream =>
          stream.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(path => Files.deleteIfExists(path))
        }
      }
    }
  }
}
