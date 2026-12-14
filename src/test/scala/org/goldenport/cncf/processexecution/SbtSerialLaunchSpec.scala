package org.goldenport.cncf.processexecution

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.Base64
import io.circe.Json
import io.circe.parser.parse
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkInterpreter, UnitOfWorkOp}
import org.goldenport.cncf.workarea.{FileWorkArea, WorkArea, WorkAreaGroup, WorkAreaId, WorkAreaSpace}
import org.goldenport.cncf.workspace.{WorkspaceExecutionAdmission, WorkspaceGrant, WorkspaceId, WorkspacePermission}
import org.goldenport.protocol.Protocol
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Dec. 15, 2026
 * @version Dec. 15, 2026
 */
final class SbtSerialLaunchSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _wrapper = Path.of("/bin/sh").toRealPath()
  private val _sbt = Path.of("/usr/bin/true").toRealPath()
  private val _limits = ProcessExecutionLimits(Some(5000), Some(10000), Some(1000),
    Some(1024), Some(65536), Some(65536), Some(32), Some(8192), Some(2), Some(1024), Some(64))
  private val _compile = _take(ProcessCapabilityId.parseC("serial-compile"))
  private val _test = _take(ProcessCapabilityId.parseC("serial-test"))
  private val _workspace_id = _take(WorkspaceId.parseC("serial-checkout"))

  "Runtime-owned SBT serial launch" should {
    "pass the native compile and admission arguments with a fresh delegation for each typed operation" in {
      Given("a managed checkout with separately granted build operations, a wrapper, and a small artifact budget")
      val area = _area()
      val checkout = Files.createDirectory(area.root.resolve("checkout")).toRealPath()
      val work = Files.createDirectory(area.root.resolve("work"))
      var commands = Vector.empty[Vector[String]]
      var delegations = Vector.empty[String]
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process =
          throw new IllegalStateException("local checkout is required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
          workingDirectory shouldBe checkout
          command.take(2) shouldBe Vector(_wrapper.toString, "--cncf-runtime-request")
          val request = Path.of(command(2))
          val json = parse(Files.readString(request)).toOption.get.hcursor
          json.get[String]("schema").toOption shouldBe Some("cncf.sbt.runtime-launch.v1")
          json.get[String]("sbt_executable").toOption shouldBe Some(_sbt.toString)
          json.get[String]("workspace").toOption shouldBe Some(checkout.toString)
          val id = json.get[String]("delegation_id").toOption.get
          commands :+= command.drop(3)
          delegations :+= id
          _write_result(request, id, "terminated", 0, Some(0))
          val output = if (command.last == "testAdmission") _admission_report else "compiled\n"
          new ProcessBuilder("/usr/bin/printf", "%s", output).start()
        }
      }
      val driver = new LocalProcessExecutionDriver("serial-spec", launcher)
      try {
        val context = _context(checkout, work, driver)
        When("the existing interpreter executes Compile and Admission Test in separate UnitOfWorks")
        val compiled = _run(context, SbtTarget(_workspace_id), SbtOperation.Compile)
        val tested = _run(context, SbtTarget(_workspace_id).copy(testScope = SbtTestScope.Admission), SbtOperation.Test)

        Then("the native argument suffix, delegated identities and actual typed observations are retained")
        val prefix = Vector("--", "-J-Xmx4294967296", "--batch", "-Dsbt.server.autostart=false",
          "-Dsbt.supershell=false", "-Dsbt.color=false")
        commands shouldBe Vector(prefix :+ "compile", prefix :+ "testAdmission")
        delegations.distinct.size shouldBe 2
        compiled.outcome shouldBe SbtExecutionOutcome.Succeeded
        new String(compiled.processResult.stdout.content.toArray, UTF_8) shouldBe "compiled\n"
        tested.outcome shouldBe SbtExecutionOutcome.Succeeded
        tested.admissionTestReport.get.selected shouldBe Vector("serial.FixtureSpec" -> "fixture case")
        driver.terminationConfirmed shouldBe true
      } finally {
        driver.close()
        area.close()
      }
    }

    "recognize only matching terminal evidence and keep cancellation and timeout outcomes" in {
      Given("a private handoff for a serial wrapper invocation")
      val area = _area()
      try {
        val launch = _take(SbtSerialLaunch.prepareC(_wrapper, _sbt.toString, area.root, area))
        val request = Path.of(launch.command(Vector("compile"))(2))
        val id = parse(Files.readString(request)).toOption.get.hcursor.get[String]("delegation_id").toOption.get
        import ProcessExecutionTermination.*

        When("actual wrapper exits are interpreted with absent, contradictory or matching receipts")
        val absent = launch.observedTermination(Exited(0))
        _write_result(request, "wrong-delegation", "terminated", 0, Some(0))
        val foreign = launch.observedTermination(Exited(0))
        _write_result(request, id, "terminated", 1, Some(1))
        val contradictory = launch.observedTermination(Exited(2))
        val failed = launch.observedTermination(Exited(1))
        _write_result(request, id, "not-started", 65, None)
        val rejected = launch.observedTermination(Exited(65))
        val cancelled = launch.observedTermination(Cancelled)
        val timedout = launch.observedTermination(TimedOut)

        Then("confirmed preflight refusal and genuine SBT failure stay distinct")
        Vector(absent, foreign, contradictory) shouldBe Vector.fill(3)(TerminationUnconfirmed)
        failed shouldBe Exited(1)
        rejected shouldBe NotStarted
        cancelled shouldBe Cancelled
        timedout shouldBe TimedOut
      } finally area.close()
    }

    "retain the captured output and runtime uncertainty when the wrapper result is a symlink" in {
      Given("a wrapper process that exits after producing output and a non-regular result record")
      val area = _area()
      val checkout = Files.createDirectory(area.root.resolve("checkout")).toRealPath()
      val work = Files.createDirectory(area.root.resolve("work"))
      var control = Option.empty[Path]
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process =
          throw new IllegalStateException("local checkout is required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
          val request = Path.of(command(2))
          control = Some(request.getParent)
          Files.createSymbolicLink(request.resolveSibling(request.getFileName.toString + ".result.json"), request)
          new ProcessBuilder("/usr/bin/printf", "%s", "wrapper output").start()
        }
      }
      val driver = new LocalProcessExecutionDriver("serial-uncertain-spec", launcher)
      try {
        val context = _context(checkout, work, driver)
        When("the typed attempt collects the real exit and the owning WorkArea is reclaimed")
        val result = _run(context, SbtTarget(_workspace_id), SbtOperation.Compile)

        Then("the artifact quota cannot mask uncertainty, and the driver cannot report a confirmed shutdown")
        result.processResult.termination shouldBe ProcessExecutionTermination.TerminationUnconfirmed
        new String(result.processResult.stdout.content.toArray, UTF_8) shouldBe "wrapper output"
        driver.terminationConfirmed shouldBe false
        control.exists(path => Files.notExists(path)) shouldBe true
      } finally {
        if (driver.terminationConfirmed) driver.close()
        else intercept[IllegalStateException](driver.close())
        area.close()
      }
    }

    "run a typed compile directly when the host omits the wrapper" in {
      Given("a typed SBT program and a normal local launcher with no wrapper selection")
      val area = _area()
      val checkout = Files.createDirectory(area.root.resolve("checkout")).toRealPath()
      val work = Files.createDirectory(area.root.resolve("work"))
      var observed = Vector.empty[String]
      val launcher = new LocalProcessLauncher {
        def startBlocking(command: Vector[String]): Process =
          throw new IllegalStateException("local checkout is required")
        override def startBlocking(command: Vector[String], workingDirectory: Path, environment: Map[String, String]): Process = {
          observed = command
          new ProcessBuilder("/usr/bin/printf", "%s", "direct output").start()
        }
      }
      val driver = new LocalProcessExecutionDriver("direct-sbt-spec", launcher)
      try {
        val context = _context(checkout, work, driver, None)
        When("the same owning interpreter runs Compile")
        val result = _run(context, SbtTarget(_workspace_id), SbtOperation.Compile)

        Then("the normal executable receives the fixed native vector and returns its own exit and capture")
        observed shouldBe Vector(_sbt.toString, "-J-Xmx4294967296", "--batch", "-Dsbt.server.autostart=false",
          "-Dsbt.supershell=false", "-Dsbt.color=false", "compile")
        result.outcome shouldBe SbtExecutionOutcome.Succeeded
        new String(result.processResult.stdout.content.toArray, UTF_8) shouldBe "direct output"
      } finally {
        driver.close()
        area.close()
      }
    }
  }

  private def _context(checkout: Path, work: Path, driver: LocalProcessExecutionDriver,
    wrapper: Option[Path] = Some(_wrapper)): ExecutionContext = {
    val owner = ComponentId("org.example.SerialBuild")
    val workspace = _take(WorkspaceExecutionAdmission.createC(Vector(_workspace_id -> checkout),
      Vector(WorkspaceGrant(owner, _workspace_id, WorkspacePermission.Manage))))
    val binding = _take(workspace.bindingC(_workspace_id))
    val sbtopts = Files.writeString(checkout.resolve("test-sbtopts"), "")
    val environment = Map("SBT_ETC_FILE" -> sbtopts.toString)
    val definitions = Vector(SbtOperation.Compile -> _compile, SbtOperation.Test -> _test).map { case (operation, capability) =>
      val prepared = _take(SbtProgramDefinition.prepareC(operation, capability, capability.print, _sbt,
        _limits, environment, Vector.empty, None, None, false, serialWrapper = wrapper))
      _take(prepared.bindC(binding))
    }
    val policy = _take(ProcessExecutionPolicy.createC(definitions))
    val admission = _take(ProcessExecutionAdmission.forComponentsC(policy,
      Map(owner -> Vector(ProcessExecutionGrant(_compile), ProcessExecutionGrant(_test)))))
    val space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(WorkAreaId("serial_spec"),
      WorkArea.Limit(None, None, None), work)))
    GlobalContext.set(GlobalContext(space))
    val base = ExecutionContext.create()
    val runtime = ScopeContext(ScopeKind.Runtime, "serial-spec", None, base.observability,
      processexecutiondriveroption = Some(driver), processexecutionadmissionoption = Some(admission),
      workspaceExecutionAdmissionOption = Some(workspace))
    val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
    base.withScope(Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown))
  }

  private def _run(context: ExecutionContext, target: SbtTarget, operation: SbtOperation): SbtExecutionResult = {
    val uow = new UnitOfWork(context)
    try {
      _take(new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExecAttempt(target, operation))) match {
        case SbtExecutionAttempt.Observed(result) => result
        case other => fail(s"Expected an observed typed result: $other")
      }
    } finally uow.dispose()
  }

  private def _write_result(request: Path, id: String, state: String, wrapperexit: Int, sbtexit: Option[Int]): Unit = {
    val result = request.resolveSibling(request.getFileName.toString + ".result.json")
    val json = Json.obj(
      "schema" -> Json.fromString("cncf.sbt.runtime-launch-result.v1"),
      "delegation_id" -> Json.fromString(id), "wrapper_exit" -> Json.fromInt(wrapperexit),
      "process" -> Json.fromString(state), "sbt_exit" -> sbtexit.fold(Json.Null)(Json.fromInt)
    )
    Files.writeString(result, json.noSpaces)
    ()
  }

  private def _admission_report: String = {
    def _encode_(value: String): String = Base64.getUrlEncoder.withoutPadding().encodeToString(value.getBytes(UTF_8))
    val marker = s"${_encode_("serial.FixtureSpec")}:${_encode_("fixture case")}"
    Vector(s"CNCF-ADMISSION-V1 selected $marker", s"CNCF-ADMISSION-V1 succeeded $marker",
      "[info] serial.FixtureSpec:", "[info] Total number of tests run: 1", "[info] Suites: completed 1, aborted 0",
      "[info] Tests: succeeded 1, failed 0, canceled 0, ignored 0, pending 0",
      "[info] All tests passed.", "CNCF-ADMISSION-V1 completed").mkString("\n")
  }

  private def _area(): ProcessExecutionWorkArea =
    new ProcessExecutionWorkArea(Files.createTempDirectory("cncf-sbt-serial-launch-"))

  private def _take[A](value: Consequence[A]): A =
    value.toOption.getOrElse(fail(value.toString))
}
