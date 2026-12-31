package org.goldenport.cncf.action

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.{Comparator, HexFormat, Locale}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import cats.syntax.all.*
import io.circe.{Json, JsonObject}
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ConfigurationValue, ResolvedConfiguration}
import org.goldenport.observation.Descriptor
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, IdGenerationContext, Principal, PrincipalId, ScopeContext, ScopeKind, SecurityContext, SubjectKind}
import org.goldenport.cncf.config.ResolvedParameters
import org.goldenport.cncf.effect.ExternalEffectKind
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.security.SecurityAuthenticationProvenance
import org.goldenport.cncf.unitofwork.{UnitOfWork, UnitOfWorkEffectClass, UnitOfWorkInterpreter, UnitOfWorkOp, UnitOfWorkProgramRecorder, UnitOfWorkProgramStubProvider}
import org.goldenport.cncf.workarea.{FileWorkArea, WorkArea, WorkAreaGroup, WorkAreaId, WorkAreaSpace}
import org.goldenport.cncf.workspace.*
import org.goldenport.protocol.Protocol
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Oct. 15, 2026
 *  version Oct. 24, 2026
 *  version Nov. 22, 2026
 * @version Dec. 31, 2026
 * @author  ASAMI, Tomoharu
 */
final class SbtExecutionDslSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import SbtExecutionDslSpec.{CallerContext, ContextCodec, Fixture}

  private val _owner = ComponentId("org.goldenport.spec.BuildOwner")
  private val _workspace_id = WorkspaceId.parseC("project").toOption.get
  private val _compile_capability = ProcessCapabilityId.parseC("project-compile").toOption.get
  private val _test_capability = ProcessCapabilityId.parseC("project-test").toOption.get
  private val _test_only_capability = ProcessCapabilityId.parseC("project-test-only").toOption.get
  private val _fix_check_capability = ProcessCapabilityId.parseC("project-fix-check").toOption.get
  private val _limits = ProcessExecutionLimits(
    Some(5000L), Some(5000L), Some(100L), Some(65536L), Some(65536L), Some(65536L),
    Some(16L), Some(65536L), Some(16L), Some(65536L), Some(65536L)
  )

  "Durable typed SBT completion" should {
    "preserve the original conclusion for refusals before initiating the driver" in {
      Given("a denied Compile, a missing Compile registration and an invalid prepared FixCheck")
      val native = _result(ProcessExecutionTermination.Exited(0))
      val denied = _fixture(native, capabilitygranted = false)
      val missing = _fixture(native, compileoperation = SbtOperation.TestCompile)
      val invalid = _fixture(native)
      val lint = SbtLintInput("shared-profile", "v1", "{")
      val cases = Vector(
        (denied, denied.target, SbtOperation.Compile),
        (missing, missing.target, SbtOperation.Compile),
        (invalid, invalid.target.copy(lintInput = Some(lint)), SbtOperation.FixCheck))
      cases.foreach { case (fixture, target, operation) =>
        val context = _authenticated_context(fixture.context)
        val uow = new UnitOfWork(context)
        val root = fixture.root.resolve("retained")
        val interpreter = new UnitOfWorkInterpreter(uow, Some(new ProcessExecutionCompletionStore(root)))
        val id = _execution_id()
        try {
          val original = SbtExecutionAdmission.resolveC(context, target, operation) match {
            case Consequence.Failure(conclusion) => conclusion
            case Consequence.Success(_) => fail("Expected an admission or preparation refusal")
          }
          When("the caller invokes the durable operation")
          val attempt = interpreter.interpret(_attempt(target, operation, id, "candidate"))
          Then("the original refusal is retained and there are no starts or completion files")
          attempt match {
            case Consequence.Success(SbtDurableExecutionAttempt.PreLaunchRejected(refusal)) =>
              refusal.status shouldBe original.status
              refusal.observation.taxonomy shouldBe original.observation.taxonomy
              refusal.observation.cause.kind shouldBe original.observation.cause.kind
              refusal.observation.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos]) shouldBe
                original.observation.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos])
            case other => fail(s"Expected a durable pre-launch rejection, received $other")
          }
          fixture.profile.driver.executions shouldBe empty
          Files.exists(root) shouldBe false
        } finally { uow.dispose(); _close(fixture.root) }
      }
    }

    "retain ambiguity after driver invocation even if the completion is absent" in {
      Given("an admitted driver whose invocation can return no handle")
      val original = Consequence.serviceUnavailable("fixture did not observe a handle").conclusion
      var starts = 0
      val driver = new ProcessExecutionDriver {
        val safeIdentity = "durable-attempt-driver-fixture"
        def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = {
          starts += 1
          Consequence.Failure(original)
        }
      }
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)), driver = Some(driver))
      val uow = new UnitOfWork(_authenticated_context(fixture.context))
      val interpreter = new UnitOfWorkInterpreter(uow,
        Some(new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))))
      val id = _execution_id()
      try {
        When("the durable request crosses the driver invocation boundary")
        val attempt = interpreter.interpret(_attempt(
          fixture.target, SbtOperation.Compile, id, "candidate"))
        Then("the original failure and execution ID are retained with no inference from missing storage")
        attempt.toOption shouldBe Some(SbtDurableExecutionAttempt.Uncertain(id, original))
        interpreter.interpret(_lookup(id)).toOption shouldBe Some(ProcessCompletionState.Absent)
        starts shouldBe 1
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "seal the structured ADMISSION events before releasing the private work area" in {
      Given("an event-producing build whose console has no ADMISSION markers")
      val console = "[info] interleaved ordinary output\n".getBytes(UTF_8).toVector
      val native = _result(ProcessExecutionTermination.Exited(0)).copy(
        stdout = ProcessExecutionCapture(console, console.size.toLong, truncated = false),
        stderr = ProcessExecutionCapture(Vector.empty, 0L, truncated = false),
        safeProgramIdentity = _test_capability.print)
      val selected = "org.example.SelectedSpec" -> "should run its selected case"
      val cases = Vector(
        true -> SbtExecutionOutcome.Succeeded,
        false -> SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.InvalidReport))
      cases.foreach { case (produced, outcome) =>
        var outputs = Vector.empty[Path]
        val driver = new ProcessExecutionDriver {
          val safeIdentity = "durable-admission-driver-fixture"
          def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = {
            val option = "-Dcncf.sbt.admission.events="
            val output = Paths.get(execution.effectiveArguments.find(_.startsWith(option)).get.stripPrefix(option))
            outputs :+= output
            if (produced) Files.write(output, _admission_events(output.getFileName.toString, selected))
            Consequence.success(new ProcessExecutionHandle {
              def awaitC: Consequence[ProcessExecutionResult] = Consequence.success(native)
              def cancelC: Consequence[Unit] = Consequence.unit
            })
          }
        }
        val fixture = _fixture(native, driver = Some(driver))
        val producer = fixture.root.resolve("checkout").resolve(SbtAdmissionEventCapture.producerPath)
        Files.createDirectories(producer.getParent)
        Files.writeString(producer, "object AdmissionEventReport")
        val context = _authenticated_context(fixture.context)
        val writer = new UnitOfWork(context)
        val reader = new UnitOfWork(context)
        val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
        val id = _execution_id()
        try {
          When("the durable operation completes and a separate reader adopts its record")
          _run_durable(new UnitOfWorkInterpreter(writer, Some(store)), _attempt(
            fixture.target.copy(testScope = SbtTestScope.Admission), SbtOperation.Test, id, "candidate")).isSuccess shouldBe true
          val evidence = _sbt_facts(new UnitOfWorkInterpreter(reader, Some(store)), id).toOption.get.evidence

          Then("the sealed verdict follows the event file and the private file is gone")
          evidence.outcome shouldBe outcome
          evidence.admissionReport.map(_.selected) shouldBe Some(if (produced) Vector(selected) else Vector.empty)
          outputs.size shouldBe 1
          outputs.exists(Files.exists(_)) shouldBe false
        } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
      }
    }

    "expose a driver-confirmed NotStarted result as an observed terminal state" in {
      Given("a driver that returns a retained NotStarted receipt")
      val emptycapture = ProcessExecutionCapture(Vector.empty, 0L, truncated = false)
      val native = ProcessExecutionResult(ProcessExecutionTermination.NotStarted, emptycapture, emptycapture,
        Vector.empty, 0L, _compile_capability.print)
      val fixture = _fixture(native)
      val uow = new UnitOfWork(_authenticated_context(fixture.context))
      val interpreter = new UnitOfWorkInterpreter(uow,
        Some(new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))))
      val id = _execution_id()
      try {
        When("the admitted operation returns its actual terminal result")
        val attempt = interpreter.interpret(_attempt(
          fixture.target, SbtOperation.Compile, id, "candidate"))
        Then("lookup and the attempt preserve the observed NotStarted receipt")
        val state = interpreter.interpret(UnitOfWorkOp.SbtCompletionLookup(id, ProcessCompletionContextCodec.empty)).toOption.get
        attempt.toOption shouldBe Some(SbtDurableExecutionAttempt.Observed(state))
        state.process match {
          case ProcessCompletionState.Completed(completion) =>
            completion.termination shouldBe ProcessExecutionTermination.NotStarted
            state.sbt.map(_.evidence.outcome) shouldBe Some(SbtExecutionOutcome.NotExecuted)
          case other => fail(s"Expected the sealed NotStarted receipt: $other")
        }
        fixture.profile.driver.executions.size shouldBe 1
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "retain typed evidence across a lost acknowledgement and a restart without execution configuration" in {
      Given("an admitted TestOnly operation and its retained execution identity")
      val classes = Vector("org.example.SelectedSpec")
      val stderr = "independent diagnostic".getBytes(UTF_8).toVector
      val native = _selection_process(classes).copy(safeProgramIdentity = _test_only_capability.print,
        stderr = ProcessExecutionCapture(stderr, stderr.size.toLong, truncated = false))
      val fixture = _fixture(native, testclasses = classes)
      val location = fixture.root.resolve("retained")
      val first = new UnitOfWork(_authenticated_context(fixture.context))
      val id = _execution_id()
      val callercontext = CallerContext("phase-17/checks", "compile", 1)
      val contextlookup = UnitOfWorkOp.ProcessCompletionLookup(id, ContextCodec)
      val nohost = _context(None, None, fixture.profile, _owner, driverinstalled = false)
      val restarted = new UnitOfWork(_authenticated_context(nohost))
      val otherowner = _context(None, None, fixture.profile, ComponentId("org.goldenport.spec.Other"),
        driverinstalled = false)
      val unrelated = new UnitOfWork(_authenticated_context(otherowner))
      try {
        val interpreter = new UnitOfWorkInterpreter(first, Some(new ProcessExecutionCompletionStore(location)))
        val behavior = new SbtDslBehavior(Behavior.Core(first.executionContext, None, None))
        interpreter.interpret(contextlookup).toOption shouldBe Some(ProcessCompletionState.Absent)
        When("the UoW fails after sealing but before it acknowledges the result")
        interpreter.run(behavior.failAfterDurable(fixture.target, SbtOperation.TestOnly, id, "candidate-1", Some(callercontext))(using ContextCodec)) match {
          case Consequence.Failure(conclusion) =>
            conclusion.displayMessage should include("Fixture interrupts before the caller receives the result")
          case Consequence.Success(_) => fail("Expected the caller acknowledgement to fail after sealing")
        }
        val ownerkey = HexFormat.of().formatHex(Vector(ComponentInstanceId.default(_owner).canonicalKey,
          "User", "completion-local-user").mkString("\u0000").getBytes(UTF_8))
        Using.resource(Files.list(location)) { entries =>
          entries.iterator().asScala.map(_.getFileName.toString).toVector shouldBe Vector(ownerkey)
        }
        val ownerdirectory = location.resolve(ownerkey)
        Using.resource(Files.list(ownerdirectory)) { entries =>
          entries.iterator().asScala.map(_.getFileName.toString).toVector shouldBe Vector(id.value)
        }
        val directory = ownerdirectory.resolve(id.value)
        Using.resource(Files.list(directory)) { entries =>
          entries.iterator().asScala.map(_.getFileName.toString).toVector.sorted shouldBe
            Vector("stderr", "stdout", "terminal.json")
        }
        val terminal = io.circe.parser.parse(Files.readString(directory.resolve("terminal.json")))
          .fold(error => fail(error.message), identity).hcursor.downField("terminal").downField("provenance")
        terminal.get[String]("executionId").toOption shouldBe Some(id.value)
        terminal.downField("callerContext").get[String]("schema").toOption shouldBe Some(ContextCodec.schema)
        first.dispose()
        _close(fixture.root.resolve("checkout"))
        Then("authorized lookup reads the original typed metadata and bounded streams in a fresh UoW")
        val reader = new UnitOfWorkInterpreter(restarted, Some(new ProcessExecutionCompletionStore(location)))
        val reading = new SbtDslBehavior(Behavior.Core(restarted.executionContext, None, None))
        val completed = reader.interpret(contextlookup).toOption.get match {
          case ProcessCompletionState.Completed(value) => value
          case other => fail(s"Unexpected completion: $other")
        }
        reader.interpret(contextlookup).toOption shouldBe
          Some(ProcessCompletionState.Completed(completed))
        completed.provenance.executionId shouldBe id
        completed.provenance.candidateIdentity shouldBe Some("candidate-1")
        completed.callerContext shouldBe Some(callercontext)
        completed.provenance.workspace.map(_.identity) shouldBe Some(fixture.target.workspaceId.print)
        completed.provenance.operation shouldBe SbtOperation.TestOnly.toString
        completed.provenance.programIdentity shouldBe _test_only_capability.print
        completed.termination shouldBe native.termination
        val facts = reader.interpret(UnitOfWorkOp.SbtCompletionLookup(id, ContextCodec)).toOption.flatMap(_.sbt).get
        facts.target shouldBe SbtCompletionTargetIdentity.from(fixture.target)
        reader.interpret(_lookup(id)).isFaillure shouldBe true
        val typed = facts.evidence
        typed.outcome shouldBe SbtExecutionOutcome.Succeeded
        typed.testSelection shouldBe Some(SbtTestSelectionResult.Verified(classes, 1, 7L))
        reader.run(reading.outputRange(id, ProcessExecutionStream.Stderr, 1L, 5)).toOption shouldBe
          Some(ProcessOutputRange.Bytes(stderr.slice(1, 6)))
        val unauthorized = new UnitOfWorkInterpreter(unrelated, Some(new ProcessExecutionCompletionStore(location)))
        unauthorized.interpret(contextlookup).toOption shouldBe Some(ProcessCompletionState.Absent)
        unauthorized.interpret(UnitOfWorkOp.ProcessOutputRead(completed.stderr.reference, 0L, 1)).isFaillure shouldBe true
        unauthorized.interpret(UnitOfWorkOp.ProcessOutputReadById(id, ProcessExecutionStream.Stderr, 0L, 1)).toOption shouldBe
          Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Absent))
        fixture.profile.driver.executions.size shouldBe 1
      } finally { first.dispose(); restarted.dispose(); unrelated.dispose(); _close(fixture.root) }
    }

    "reject noncanonical IDs and inputs too large for the completion layout" in {
      Given("a registered Compile driver with authenticated callers")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val root = fixture.root.resolve("retained")
      val store = new ProcessExecutionCompletionStore(root)
      val longowner = new UnitOfWork(_authenticated_context(fixture.context, "é" * 100))
      val caller = new UnitOfWork(_authenticated_context(fixture.context))
      val id = _execution_id()
      val operation = _attempt(fixture.target, SbtOperation.Compile, id, "candidate")
      try {
        When("the ID or owner and caller metadata exceed the accepted form")
        val uppercase = "a1b2c3d4-e5f6-4789-abcd-0123456789ab".toUpperCase(Locale.ROOT)
        Vector("phase-17:check:1", uppercase, "1-1-1-1-1", s" ${id.value}", "../unrelated").foreach { value =>
          ProcessExecutionId.parseC(value).isFaillure shouldBe true
        }
        val wrongowner = new UnitOfWorkInterpreter(longowner, Some(store))
        _run_durable(wrongowner, operation).isFaillure shouldBe true
        wrongowner.interpret(_lookup(id)).isFaillure shouldBe true
        val context = CallerContext("é" * 8192, "compile", 1)
        val interpreter = new UnitOfWorkInterpreter(caller, Some(store))
        interpreter.interpret(UnitOfWorkOp.SbtExecDurableAttempt(fixture.target, SbtOperation.Compile, id, "candidate",
          Some(context), ContextCodec)).toOption.get match {
          case SbtDurableExecutionAttempt.PreLaunchRejected(conclusion) =>
            conclusion.displayMessage should include("callerContext")
          case other => fail(s"Expected a caller-context refusal before launch: $other")
        }
        Then("no process starts and no storage is created")
        fixture.profile.driver.executions shouldBe empty
        Files.exists(root) shouldBe false
      } finally { caller.dispose(); longowner.dispose(); _close(fixture.root) }
    }

    "scope completion and range reads to authenticated principals of the same component" in {
      Given("one component with trusted local, provider-authenticated and unauthenticated callers")
      val native = _result(ProcessExecutionTermination.Exited(0)).copy(safeProgramIdentity = _compile_capability.print,
        stdout = ProcessExecutionCapture(Vector[Byte](1, 2), 2L, truncated = false))
      val fixture = _fixture(native)
      val local = _authenticated_context(fixture.context)
      val casevariant = _authenticated_context(fixture.context, "Completion-local-user")
      val service = _authenticated_context(fixture.context, "completion-service", SubjectKind.Service)
      val anonymous = ExecutionContext.withSecurityContext(fixture.context,
        ExecutionContext.create(SecurityContext.Privilege.Anonymous).security)
        .withScope(fixture.context.scope)
      val asserted = ExecutionContext.withSecurityContext(fixture.context, local.security.copy())
        .withScope(fixture.context.scope)
      val root = fixture.root.resolve("retained")
      val uows = Vector(local, service, casevariant, anonymous, fixture.context, asserted).map(new UnitOfWork(_))
      val interpreters = uows.map(new UnitOfWorkInterpreter(_, Some(new ProcessExecutionCompletionStore(root))))
      val id = _execution_id()
      val operation = _attempt(fixture.target, SbtOperation.Compile, id, "candidate")
      val lookup = _lookup(id)
      try {
        When("the authenticated local user invokes the operation")
        val result = _run_durable(interpreters(0), operation).toOption.get match {
          case ProcessCompletionState.Completed(value) => value
          case other => fail(s"Expected an authenticated completion: $other")
        }
        val output = UnitOfWorkOp.ProcessOutputRead(result.stderr.reference, 0L, 1)
        val outputbyid = UnitOfWorkOp.ProcessOutputReadById(id, ProcessExecutionStream.Stderr, 0L, 1)
        Then("the service cannot access the local user's record, even with the same component grants")
        interpreters(1).interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Absent)
        interpreters(1).interpret(output).isFaillure shouldBe true
        interpreters(2).interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Absent)
        interpreters(2).interpret(output).isFaillure shouldBe true
        interpreters.slice(1, 3).foreach { interpreter =>
          interpreter.interpret(outputbyid).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Absent))
        }
        And("anonymous, default and asserted identities cannot launch, look up or read")
        interpreters.drop(3).foreach { interpreter =>
          _run_durable(interpreter, operation).isFaillure shouldBe true
          interpreter.interpret(lookup).isFaillure shouldBe true
          interpreter.interpret(output).isFaillure shouldBe true
          interpreter.interpret(outputbyid).isFaillure shouldBe true
        }
        fixture.profile.driver.executions.size shouldBe 1
        When("the authenticated service uses its own namespace")
        val completion = _run_durable(interpreters(1), operation).toOption.get match {
          case value @ ProcessCompletionState.Completed(_) => value
          case other => fail(s"Expected an authenticated service completion: $other")
        }
        Then("both principals can recover their own result")
        completion.completion.provenance.owner.principal shouldBe "completion-service"
        interpreters(1).interpret(lookup).toOption shouldBe Some(completion)
        interpreters(0).interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Completed(result))
        fixture.profile.driver.executions.size shouldBe 2
      } finally { uows.foreach(_.dispose()); _close(fixture.root) }
    }

    "retain uncertainty when the launched process reaches storage but the terminal record cannot be created" in {
      Given("a local executable and an execution directory with writable streams but no create permission")
      val events = new java.util.concurrent.ConcurrentLinkedQueue[ProcessExecutionProgressEvent]()
      val progress = new ProcessExecutionProgress {
        def report(event: ProcessExecutionProgressEvent): Unit = {
          val _ = events.add(event)
        }
      }
      val driver = new LocalProcessExecutionDriver(progress = progress)
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)), driver = Some(driver))
      val context = _authenticated_context(fixture.context)
      val uow = new UnitOfWork(context)
      val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
      val interpreter = new UnitOfWorkInterpreter(uow, Some(store))
      val id = _execution_id()
      val owner = ProcessExecutionCompletionStore.ownerC(context).toOption.get
      val directory = _record_directory(store, owner, id)
      val directories = PosixFilePermissions.fromString("rwx------")
      val files = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
      try {
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(directories))
        Vector("stdout", "stderr").foreach { name =>
          Files.createFile(directory.resolve(name), files)
          Files.writeString(directory.resolve(name), "old output")
        }
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
        When("the driver's actual process exits and CNCF tries to write its terminal record")
        val attempt = interpreter.interpret(_attempt(
          fixture.target, SbtOperation.Compile, id, "candidate"))
        Then("the process started once and both output files were written before the terminal write failed")
        attempt.toOption match {
          case Some(SbtDurableExecutionAttempt.Uncertain(value, _)) => value shouldBe id
          case other => fail(s"Expected uncertainty for the original execution ID: $other")
        }
        events.asScala.count(_.state == ProcessExecutionProgressState.Started) shouldBe 1
        events.asScala.count(_.state == ProcessExecutionProgressState.Terminal) shouldBe 0
        Files.size(directory.resolve("stdout")) shouldBe 0L
        Files.size(directory.resolve("stderr")) shouldBe 0L
        Files.exists(directory.resolve("terminal.json")) shouldBe false
        interpreter.interpret(_lookup(id)).toOption shouldBe Some(ProcessCompletionState.Partial(None))
        events.asScala.count(_.state == ProcessExecutionProgressState.Started) shouldBe 1
        And("a separate invocation of the same executable can seal and acknowledge its real exit")
        val control = _execution_id()
        interpreter.interpret(_attempt(
          fixture.target, SbtOperation.Compile, control, "candidate")).toOption match {
          case Some(SbtDurableExecutionAttempt.Observed(SbtCompletionState(ProcessCompletionState.Completed(value), _))) =>
            value.termination shouldBe ProcessExecutionTermination.Exited(0)
            value.provenance.executionId shouldBe control
          case other => fail(s"Expected an observed local completion: $other")
        }
        events.asScala.count(_.state == ProcessExecutionProgressState.Started) shouldBe 2
        events.asScala.count(_.state == ProcessExecutionProgressState.Terminal) shouldBe 1
      } finally {
        if (Files.exists(directory)) Files.setPosixFilePermissions(directory, directories)
        uow.dispose()
        driver.close()
        _close(fixture.root)
      }
    }

    "read compiler evidence and original selection independently of current launch grants" in {
      Given("a terminal Compile with compiler evidence requested")
      val emptycapture = ProcessExecutionCapture(Vector.empty, 0L, truncated = false)
      val native = ProcessExecutionResult(ProcessExecutionTermination.Exited(1), emptycapture, emptycapture,
        Vector.empty, 17L, _compile_capability.print)
      val fixture = _fixture(native)
      val denied = _fixture(native, capabilitygranted = false)
      val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
      val writer = new UnitOfWork(_authenticated_context(fixture.context))
      val reader = new UnitOfWork(_authenticated_context(denied.context))
      val executor = new UnitOfWorkInterpreter(writer, Some(store))
      val lookup = new UnitOfWorkInterpreter(reader, Some(store))
      val id = _execution_id()
      val target = fixture.target.copy(compilerEvidenceRequested = true)
      val operation = _attempt(target, SbtOperation.Compile, id, "candidate-1")
      try {
        val observed = _run_durable(executor, operation).toOption.get match {
          case complete @ ProcessCompletionState.Completed(_) => complete
          case other => fail(s"Unexpected completion: $other")
        }
        When("the original checkout has been removed and the caller has no current Compile grant")
        _close(fixture.root.resolve("checkout"))
        val unavailable = operation.copy(executionId = _execution_id())
        _run_durable(lookup, unavailable).isFaillure shouldBe true
        Then("lookup still retains the actual original operation, candidate, physical root, target and evidence")
        lookup.interpret(_lookup(id)).toOption shouldBe Some(observed)
        observed.completion.provenance.operation shouldBe SbtOperation.Compile.toString
        observed.completion.provenance.workspace.map(value => Path.of(value.root).getFileName.toString) shouldBe Some("checkout")
        observed.completion.provenance.candidateIdentity shouldBe Some("candidate-1")
        val facts = _sbt_facts(lookup, id).toOption.get
        facts.target shouldBe SbtCompletionTargetIdentity.from(target)
        facts.evidence.compilerEvidence.map(_.disposition) shouldBe
          Some(SbtCompilerEvidenceDisposition.Missing)
        fixture.profile.driver.executions.size shouldBe 1
        denied.profile.driver.executions shouldBe empty
      } finally { writer.dispose(); reader.dispose(); _close(fixture.root); _close(denied.root) }
    }

    "store each large output once and read bounded ranges" in {
      Given("admitted Compile operations with deterministic 17 and 65 MiB binary stdout")
      Vector(17, 65).foreach { size =>
        val length = size * 1024 * 1024
        val stdout = Vector.fill[Byte](length)(19)
        val stderr = Vector[Byte](3, -12, 100)
        val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(0),
          ProcessExecutionCapture(stdout, length.toLong, truncated = false),
          ProcessExecutionCapture(stderr, stderr.size.toLong, truncated = false),
          Vector.empty, 17L, _compile_capability.print)
        val limits = _limits.copy(stdoutBytes = Some(256L * 1024L * 1024L))
        val fixture = _fixture(process, limits = limits)
        val root = fixture.root.resolve("retained")
        val first = new UnitOfWork(_authenticated_context(fixture.context))
        val second = new UnitOfWork(_authenticated_context(fixture.context))
        try {
          val id = _execution_id()
          val interpreter = new UnitOfWorkInterpreter(first, Some(new ProcessExecutionCompletionStore(root)))
          _run_durable(interpreter, _attempt(fixture.target, SbtOperation.Compile, id, "candidate"))
            .toOption.get shouldBe a[ProcessCompletionState.Completed[?]]
          fixture.profile.driver.executions.head.effectiveLimits.stdoutBytes shouldBe Some(128L * 1024L * 1024L)
          first.dispose()
          When("a fresh interpreter reads two streams independently and checks the durable output ceiling")
          val reader = new UnitOfWorkInterpreter(second, Some(new ProcessExecutionCompletionStore(root)))
          val result = reader.interpret(_lookup(id)).toOption.get match {
            case ProcessCompletionState.Completed(value) => value
            case other => fail(s"Expected a durable completion: $other")
          }
          Then("only the selected bytes are returned and an overlarge request is refused")
          result.stdout.retainedBytes shouldBe length.toLong
          reader.interpret(UnitOfWorkOp.ProcessOutputRead(result.stdout.reference, 65534L, 7)).toOption shouldBe
            Some(ProcessOutputRange.Bytes(Vector.fill[Byte](7)(19)))
          reader.interpret(UnitOfWorkOp.ProcessOutputRead(result.stderr.reference, 1L, 2)).toOption shouldBe
            Some(ProcessOutputRange.Bytes(stderr.drop(1)))
          reader.interpret(UnitOfWorkOp.ProcessOutputRead(result.stdout.reference, 0L, ProcessOutputRange.maximumBytes + 1))
            .isFaillure shouldBe true
          val retained = Using.resource(Files.walk(root)) { entries =>
            entries.iterator().asScala.filter(_.getFileName.toString == "stdout").toVector
          }
          retained.map(path => Files.size(path)) shouldBe Vector(length.toLong)
          fixture.profile.driver.executions.size shouldBe 1
        } finally { first.dispose(); second.dispose(); _close(fixture.root) }
      }
    }

    "retain incomplete process facts without reporting a successful completion" in {
      Given("one process with unconfirmed termination and one with truncated stdout")
      val outcomes = Vector(ProcessExecutionTermination.TerminationUnconfirmed,
        ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout))
      outcomes.foreach { termination =>
        val native = _result(termination).copy(safeProgramIdentity = _compile_capability.print)
        val fixture = _fixture(native)
        val root = fixture.root.resolve("retained")
        val uow = new UnitOfWork(_authenticated_context(fixture.context))
        val interpreter = new UnitOfWorkInterpreter(uow, Some(new ProcessExecutionCompletionStore(root)))
        val id = _execution_id()
        val operation = _attempt(fixture.target, SbtOperation.Compile, id, "candidate")
        try {
          When("the ordinary typed UoW retains the available process facts")
          val status = _run_durable(interpreter, operation).toOption.get
          Then("lookup preserves the disposition without presenting a passing completion")
          val completion = status match {
            case ProcessCompletionState.Unconfirmed(value) => value
            case ProcessCompletionState.Partial(Some(value)) => value
            case other => fail(s"Expected incomplete process evidence: $other")
          }
          completion.termination shouldBe termination
          interpreter.interpret(_lookup(id)).toOption shouldBe Some(status)
          interpreter.interpret(UnitOfWorkOp.ProcessOutputRead(completion.stdout.reference, 0L, 1)).toOption shouldBe
            Some(ProcessOutputRange.Unavailable(status))
          fixture.profile.driver.executions.size shouldBe 1
        } finally { uow.dispose(); _close(fixture.root) }
      }
    }

    "withhold completion when process output contradicts its admitted limit" in {
      Given("a fake process completion with an over-budget capture")
      val native = _result(ProcessExecutionTermination.Exited(1)).copy(safeProgramIdentity = _compile_capability.print)
      val fixture = _fixture(native, limits = _limits.copy(stdoutBytes = Some(1L)))
      val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
      val uow = new UnitOfWork(_authenticated_context(fixture.context))
      val interpreter = new UnitOfWorkInterpreter(uow, Some(store))
      val id = _execution_id()
      val operation = _attempt(fixture.target, SbtOperation.Compile, id, "candidate")
      try {
        When("the admitted driver returns a contradictory capture")
        _run_durable(interpreter, operation).isFaillure shouldBe true
        Then("the invalid capture creates no terminal result and lookup does not start the driver")
        interpreter.interpret(_lookup(id)).toOption shouldBe Some(ProcessCompletionState.Absent)
        fixture.profile.driver.executions.size shouldBe 1
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "withhold the terminal record if the second managed stream cannot be written" in {
      val stdout = ProcessExecutionCapture(Vector[Byte](1, 2), 2L, truncated = false)
      val native = _result(ProcessExecutionTermination.Exited(0)).copy(safeProgramIdentity = _compile_capability.print,
        stdout = stdout)
      val fixture = _fixture(native)
      val context = _authenticated_context(fixture.context)
      val uow = new UnitOfWork(context)
      val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
      val interpreter = new UnitOfWorkInterpreter(uow, Some(store))
      val id = _execution_id()
      val owner = ProcessExecutionCompletionStore.ownerC(context).toOption.get
      val directory = _record_directory(store, owner, id)
      val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
      try {
        val lookup = _lookup(id)
        Files.createDirectories(directory, mode)
        interpreter.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Unfinished)
        Files.createDirectory(directory.resolve("stderr"), mode)
        _run_durable(interpreter, _attempt(fixture.target, SbtOperation.Compile, id, "candidate"))
          .isFaillure shouldBe true
        Files.readAllBytes(directory.resolve("stdout")).toVector shouldBe stdout.content
        Files.exists(directory.resolve("terminal.json")) shouldBe false
        Files.delete(directory.resolve("stderr"))
        interpreter.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Partial(None))
        fixture.profile.driver.executions.size shouldBe 1
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "read a selected stream by execution ID in a fresh owner context while the other file cannot be read" in {
      Given("a sealed completion with distinct stdout and stderr and a restarted owner with no SBT registration")
      val native = _result(ProcessExecutionTermination.Exited(0)).copy(safeProgramIdentity = _compile_capability.print,
        stdout = ProcessExecutionCapture(Vector[Byte](1, 2), 2L, truncated = false))
      val fixture = _fixture(native)
      val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
      val context = _authenticated_context(fixture.context)
      val writer = new UnitOfWork(context)
      val nohost = _context(None, None, fixture.profile, _owner, driverinstalled = false)
      val reader = new UnitOfWork(_authenticated_context(nohost))
      val producer = new UnitOfWorkInterpreter(writer, Some(store))
      val consumer = new UnitOfWorkInterpreter(reader, Some(store))
      val id = _execution_id()
      val owner = ProcessExecutionCompletionStore.ownerC(context).toOption.get
      val directory = _record_directory(store, owner, id)
      val record = directory.resolve("terminal.json")
      val stdout = directory.resolve("stdout")
      val stderr = directory.resolve("stderr")
      try {
        producer.interpret(_attempt(fixture.target, SbtOperation.Compile, id, "candidate"))
          .toOption.get match {
          case SbtDurableExecutionAttempt.Observed(SbtCompletionState(ProcessCompletionState.Completed(value), _)) =>
            value.termination shouldBe ProcessExecutionTermination.Exited(0)
          case other => fail(s"Expected an observed terminal state: $other")
        }
        writer.dispose()
        val body = Files.readString(record)
        // Generic range reads must succeed even when typed SBT evidence contradicts the process record.
        Files.writeString(record, body.replace("\"kind\":\"exited\",\"exit\":0", "\"kind\":\"exited\",\"exit\":1"))
        val readmode = PosixFilePermissions.fromString("r--------")
        val writemode = PosixFilePermissions.fromString("rw-------")
        val cases = Vector(
          (ProcessExecutionStream.Stdout, stdout, native.stdout.content, ProcessExecutionStream.Stderr, stderr),
          (ProcessExecutionStream.Stderr, stderr, native.stderr.content, ProcessExecutionStream.Stdout, stdout))
        cases.foreach { case (stream, path, content, otherstream, otherpath) =>
          val selected = UnitOfWorkOp.ProcessOutputReadById(id, stream, 1L, ProcessOutputRange.maximumBytes)
          val other = UnitOfWorkOp.ProcessOutputReadById(id, otherstream, 0L, 1)
          val original = Files.readAllBytes(otherpath)
          When(s"the physical sibling of $stream is unreadable, short or absent")
          Files.setPosixFilePermissions(path, readmode)
          Files.setPosixFilePermissions(otherpath, PosixFilePermissions.fromString("-w-------"))
          try {
            consumer.interpret(other).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Unreadable))
            consumer.interpret(selected).toOption shouldBe Some(ProcessOutputRange.Bytes(content.drop(1)))
          } finally Files.setPosixFilePermissions(otherpath, writemode)
          Files.write(otherpath, Array.emptyByteArray)
          consumer.interpret(other).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Corrupt))
          consumer.interpret(selected).toOption shouldBe Some(ProcessOutputRange.Bytes(content.drop(1)))
          Files.delete(otherpath)
          Then("only the selected file governs availability and the returned bytes")
          consumer.interpret(other).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Partial(None)))
          consumer.interpret(selected).toOption shouldBe Some(ProcessOutputRange.Bytes(content.drop(1)))
          consumer.interpret(selected.copy(offset = content.size.toLong)).toOption shouldBe Some(ProcessOutputRange.Bytes(Vector.empty))
          consumer.interpret(selected.copy(offset = content.size.toLong + 1L)).toOption shouldBe
            Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Mismatch))
          consumer.interpret(selected.copy(offset = -1L)).isFaillure shouldBe true
          consumer.interpret(selected.copy(length = 0)).isFaillure shouldBe true
          consumer.interpret(selected.copy(length = ProcessOutputRange.maximumBytes + 1)).isFaillure shouldBe true
          Files.createFile(otherpath, PosixFilePermissions.asFileAttribute(writemode))
          Files.write(otherpath, original)
          Files.setPosixFilePermissions(path, writemode)
        }
        val selected = UnitOfWorkOp.ProcessOutputReadById(id, ProcessExecutionStream.Stdout, 0L, 1)
        ProcessExecutionId.parseC("../wrong").isFaillure shouldBe true
        consumer.interpret(selected.copy(executionId = null)).isFaillure shouldBe true
        consumer.interpret(selected.copy(stream = null)).isFaillure shouldBe true
        Files.writeString(record, body.replace(id.value, _execution_id().value))
        consumer.interpret(selected).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Mismatch))
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("-w-------"))
        consumer.interpret(selected).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Unreadable))
        Files.delete(record)
        Files.setPosixFilePermissions(stderr, PosixFilePermissions.fromString("-w-------"))
        consumer.interpret(selected).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Partial(None)))
        fixture.profile.driver.executions.size shouldBe 1
      } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
    }

    "reject contradictory zero-exit TestOnly or ADMISSION evidence at typed adoption" in {
      Given("complete managed captures for a successful TestOnly and an empty ADMISSION")
      val testonly = _selection_process(Vector("org.example.SelectedSpec"))
        .copy(safeProgramIdentity = _test_only_capability.print)
      val bytes = "CNCF-ADMISSION-V1 empty".getBytes(UTF_8).toVector
      val admission = testonly.copy(safeProgramIdentity = _test_capability.print,
        stdout = ProcessExecutionCapture(bytes, bytes.size.toLong, truncated = false))
      val rejected = Json.obj("verified" -> Json.Null,
        "rejected" -> Json.fromString(SbtTestSelectionFailure.SuiteMismatch.toString))
      val emptyverified = Json.obj("verified" ->
        Json.obj("classes" -> Json.arr(), "suites" -> Json.fromInt(0), "tests" -> Json.fromInt(0)),
        "rejected" -> Json.Null)
      val emptyadmission = Json.obj("selected" -> Json.arr(), "disposition" -> Json.Null)
      def _mark_succeeded_(obj: JsonObject): JsonObject =
        obj.add("outcome", Json.fromString("succeeded")).add("reason", Json.Null)
      val testonlychanges: Vector[JsonObject => JsonObject] = Vector(
        _.add("testSelection", Json.Null),
        _.add("testSelection", rejected),
        _.add("testSelection", emptyverified))
      val admissionchanges: Vector[JsonObject => JsonObject] = Vector(
        _mark_succeeded_,
        payload => _mark_succeeded_(payload).add("admission", emptyadmission))
      val cases = Vector(
        (testonly, SbtOperation.TestOnly, SbtTestScope.Full, SbtExecutionOutcome.Succeeded, testonlychanges),
        (admission, SbtOperation.Test, SbtTestScope.Admission,
          SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.ZeroTests), admissionchanges))

      cases.foreach { case (native, operation, scope, outcome, changes) =>
        val fixture = _fixture(native)
        val context = _authenticated_context(fixture.context)
        val writer = new UnitOfWork(context)
        val reader = new UnitOfWork(context)
        val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
        val producer = new UnitOfWorkInterpreter(writer, Some(store))
        val consumer = new UnitOfWorkInterpreter(reader, Some(store))
        val id = _execution_id()
        val lookup = _lookup(id)
        try {
          val completed = _run_durable(producer, _attempt(
            fixture.target.copy(testScope = scope), operation, id, "candidate")).toOption match {
            case Some(ProcessCompletionState.Completed(value)) => value
            case other => fail(s"Unexpected completion: $other")
          }
          val owner = ProcessExecutionCompletionStore.ownerC(context).toOption
            .getOrElse(fail("Could not resolve the fixture owner"))
          val record = _record_directory(store, owner, id).resolve("terminal.json")
          val body = io.circe.parser.parse(Files.readString(record)).fold(error => fail(error.message), identity)
          val range = UnitOfWorkOp.ProcessOutputRead(completed.stdout.reference, 0L, 1)
          _sbt_facts(consumer, id).toOption.map(_.evidence.outcome) shouldBe Some(outcome)
          consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Completed(completed))

          When("only the sealed test selection or outcome fields are changed")
          Then("generic lookup and repeated range reads succeed while SBT adoption rejects the evidence")
          changes.foreach { change =>
            val changed = body.hcursor.downField("terminal").downField("evidence").downField("payload")
              .withFocus(_.mapObject(change)).top.getOrElse(fail("Could not update the stored evidence payload"))
            Files.writeString(record, changed.noSpaces)
            consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Completed(completed))
            _sbt_facts(consumer, id).isFaillure shouldBe true
            (1 to 2).foreach { _ =>
              consumer.interpret(range).toOption shouldBe Some(ProcessOutputRange.Bytes(native.stdout.content.take(1)))
            }
          }
          fixture.profile.driver.executions.size shouldBe 1
        } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
      }
    }

    "reject retained Verified counts that contradict the original TestOnly target or observation" in {
      Given("one exact scenario and a separate estimated selection with only partial suite headings")
      val suite = "org.example.SelectedSpec"
      val other = "org.example.OtherSpec"
      val scenario = SbtScenarioSelection(suite, "selected case")
      val estimate = SbtValidationEstimate("two selected leaves", "source-1",
        Vector(suite, other).map(name => SbtValidationEstimate.Leaf(name, "selected case", 1000000000L, true)),
        SbtValidationEstimate.Preparation(0, 0, 0, 0), BigDecimal("1.5"))
      val cases = Vector(
        (Vector(suite), Some(scenario), None, 1, SbtSuiteNameConfirmation.Complete),
        (Vector(suite, other), None, Some(estimate), 2, SbtSuiteNameConfirmation.Partial))

      def _payload_(body: Json): io.circe.ACursor =
        body.hcursor.downField("terminal").downField("evidence").downField("payload")

      def _change_(cursor: io.circe.ACursor, fields: (String, Json)*): Json =
        cursor.withFocus(_.mapObject(obj => fields.foldLeft(obj) { case (value, (name, field)) =>
          value.add(name, field)
        })).top.getOrElse(fail("Could not update the stored evidence payload"))

      cases.foreach { case (classes, selected, inventory, count, confirmation) =>
        val native = _selection_process(classes, count, Some(Vector(suite)))
          .copy(safeProgramIdentity = _test_only_capability.print)
        val fixture = _fixture(native, testclasses = classes)
        val context = _authenticated_context(fixture.context)
        val writer = new UnitOfWork(context)
        val reader = new UnitOfWork(context)
        val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
        val producer = new UnitOfWorkInterpreter(writer, Some(store))
        val consumer = new UnitOfWorkInterpreter(reader, Some(store))
        val id = _execution_id()
        val lookup = _lookup(id)
        try {
          val target = fixture.target.copy(scenario = selected, validationEstimate = inventory)
          val completed = _run_durable(producer, _attempt(
            target, SbtOperation.TestOnly, id, "candidate")).toOption match {
            case Some(ProcessCompletionState.Completed(value)) => value
            case other => fail(s"Unexpected completion: $other")
          }
          val owner = ProcessExecutionCompletionStore.ownerC(context).toOption
            .getOrElse(fail("Could not resolve the fixture owner"))
          val record = _record_directory(store, owner, id).resolve("terminal.json")
          val body = io.circe.parser.parse(Files.readString(record)).fold(error => fail(error.message), identity)
          val range = UnitOfWorkOp.ProcessOutputRead(completed.stdout.reference, 0L, 1)
          _sbt_facts(consumer, id).toOption.flatMap(_.evidence.testObservation.map(_.nameConfirmation)) shouldBe
            Some(confirmation)
          consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Completed(completed))
          consumer.interpret(range).toOption shouldBe Some(ProcessOutputRange.Bytes(native.stdout.content.take(1)))

          When("the recorded counts disagree with the original request or the observation")
          val verified = _payload_(body).downField("testSelection").downField("verified")
          val observed = _payload_(body).downField("testObservation")
          val highercount = Json.fromInt(count + 1)
          val changedselection = _change_(verified, "tests" -> highercount)
          val matchingchangedobservation = _change_(_payload_(changedselection).downField("testObservation"),
            "testsRun" -> highercount, "succeeded" -> highercount)
          val observationchanges = Vector("testsRun", "succeeded", "completedSuites",
            "abortedSuites", "failed", "canceled").map(name => _change_(observed, name -> highercount))
          val scenariochanges = selected.toVector.map(_ =>
            _change_(verified, "classes" -> Json.arr(Json.fromString(other))))

          Then("SBT adoption rejects every contradiction and authorized output remains readable")
          (Vector(changedselection, matchingchangedobservation) ++ observationchanges ++ scenariochanges)
            .foreach { changed =>
              Files.writeString(record, changed.noSpaces)
              consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Completed(completed))
              _sbt_facts(consumer, id).isFaillure shouldBe true
              consumer.interpret(range).toOption shouldBe Some(ProcessOutputRange.Bytes(native.stdout.content.take(1)))
            }
          fixture.profile.driver.executions.size shouldBe 1
        } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
      }
    }

    "save supplied process results through ordinary UoW and recover both typed and context-free records" in {
      Given("an authenticated component principal and a generic process result")
      val native = _result(ProcessExecutionTermination.Exited(0)).copy(safeProgramIdentity = "generic-fixture",
        stdout = ProcessExecutionCapture(Vector[Byte](7, 8, 9), 3L, truncated = false))
      val fixture = _fixture(native)
      val writer = new UnitOfWork(_authenticated_context(fixture.context))
      val nohost = _context(None, None, fixture.profile, _owner, driverinstalled = false)
      val reader = new UnitOfWork(_authenticated_context(nohost))
      val root = fixture.root.resolve("retained")
      val store = new ProcessExecutionCompletionStore(root)
      val id = _execution_id()
      val noid = _execution_id()
      val context = CallerContext("generic-session", "capture", 2)
      try {
        val producer = new UnitOfWorkInterpreter(writer, Some(store))
        val behavior = new SbtDslBehavior(Behavior.Core(writer.executionContext, None, None))
        val saved = producer.run(behavior.saveCompletion(id, native, Some(context))(using ContextCodec)).toOption.get
        producer.run(behavior.saveCompletion[Unit](noid, native, None)(using ProcessCompletionContextCodec.empty)).isSuccess shouldBe true
        producer.run(behavior.saveCompletion(id, native, Some(context))(using ContextCodec)).isFaillure shouldBe true
        writer.dispose()
        _close(fixture.root.resolve("checkout"))
        When("a fresh UnitOfWork reads the original execution without a driver or workspace registration")
        val consumer = new UnitOfWorkInterpreter(reader, Some(new ProcessExecutionCompletionStore(root)))
        val readerbehavior = new SbtDslBehavior(Behavior.Core(reader.executionContext, None, None))
        val recovered = consumer.run(readerbehavior.completion(id)(using ContextCodec)).toOption.get
        Then("the original facts and bytes are available without claiming SBT evidence or launching a process")
        recovered shouldBe saved
        val completed = recovered.retained.get
        completed.callerContext shouldBe Some(context)
        completed.provenance.origin shouldBe ProcessCompletionOrigin.SuppliedResult
        completed.provenance.workspace shouldBe None
        consumer.interpret(_lookup(noid)).toOption.get.retained.get.callerContext shouldBe None
        consumer.interpret(_lookup(id)).isFaillure shouldBe true
        _sbt_facts(consumer, id).isFaillure shouldBe true
        consumer.interpret(UnitOfWorkOp.ProcessOutputRead(completed.stdout.reference, 1L, 2)).toOption shouldBe
          Some(ProcessOutputRange.Bytes(Vector[Byte](8, 9)))
        fixture.profile.driver.executions shouldBe empty
      } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
    }

    "read the historical v2 UUID representation without changing its key, streams or context" in {
      Given("a runtime-observed Compile result and an authenticated owner")
      val result = _result(ProcessExecutionTermination.Exited(0))
      val native = result.copy(
        stdout = result.stdout.copy(truncated = false),
        safeProgramIdentity = _compile_capability.print
      )
      val fixture = _fixture(native)
      val context = _authenticated_context(fixture.context)
      val uow = new UnitOfWork(context)
      val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
      val interpreter = new UnitOfWorkInterpreter(uow, Some(store))
      val owner = ProcessExecutionCompletionStore.ownerC(context).toOption.get
      val id = _execution_id()
      try {
        val attempt = interpreter.interpret(_attempt(fixture.target, SbtOperation.Compile, id, "candidate"))
        attempt.toOption.get shouldBe a[SbtDurableExecutionAttempt.Observed[?]]
        val source = _record_directory(store, owner, id)
        val sourcebody = Files.readString(source.resolve("terminal.json"))
        val body = io.circe.parser.parse(sourcebody).fold(throw _, identity)
        val originalstdout = Files.readAllBytes(source.resolve("stdout")).toVector
        val originalstderr = Files.readAllBytes(source.resolve("stderr")).toVector
        val callercontext = CallerContext("legacy-session", "compile", 3)
        When("the reader opens two v2 records in the previous producer's wire shape")
        Vector(
          ("a1b2c3d4-e5f6-4789-abcd-0123456789ab", Some(callercontext)),
          ("a1b2c3d4-e5f6-4789-abcd-0123456789ac", None)
        ).foreach { case (uuid, previous) =>
          val key = StoredProcessExecutionId.parseC(uuid).toOption.get
          val directory = _record_directory(store, owner, key)
          val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
          Files.createDirectory(directory, mode)
          Vector("stdout", "stderr").foreach(name => Files.copy(source.resolve(name), directory.resolve(name)))
          val v2 = body.hcursor.downField("terminal").downField("provenance").withFocus(_.mapObject { obj =>
            obj.remove("origin").add("executionId", Json.fromString(uuid))
              .add("callerContext", previous.fold(Json.Null)(value => ContextCodec.encode(value).toOption.get))
          }).top.get.mapObject(_.add("schema", Json.fromString("cncf.process-execution-terminal.v2")))
          val terminal = directory.resolve("terminal.json")
          val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
          Files.createFile(terminal, permissions)
          Files.writeString(terminal, v2.noSpaces)
          val before = Files.readString(terminal)
          val saved = interpreter.interpret(UnitOfWorkOp.SbtCompletionLookup(key, ContextCodec)).toOption.get
          saved.process.retained.get.callerContext shouldBe previous
          saved.process.retained.get.provenance.executionId shouldBe key
          saved.sbt.map(_.evidence.outcome) shouldBe Some(SbtExecutionOutcome.Succeeded)
          interpreter.interpret(UnitOfWorkOp.ProcessOutputReadById(key, ProcessExecutionStream.Stdout, 0L, 1)).toOption shouldBe
            Some(ProcessOutputRange.Bytes(originalstdout.take(1)))
          interpreter.interpret(_lookup(key)).isFaillure shouldBe previous.nonEmpty
          ProcessExecutionId.parseC(uuid).isFaillure shouldBe true
          directory.getFileName.toString shouldBe uuid
          Files.readString(terminal) shouldBe before
          Files.readAllBytes(directory.resolve("stdout")).toVector shouldBe originalstdout
          Files.readAllBytes(directory.resolve("stderr")).toVector shouldBe originalstderr
        }
        Then("readback has no new launch")
        fixture.profile.driver.executions.size shouldBe 1
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "read an estimated TestOnly UUID with out-of-range decimal inputs without relaunching" in {
      import SbtCompletionTargetIdentity.RegisteredInput.*

      Given("a v2 TestOnly terminal with the original UUID, verified selection and nested registered input numbers")
      val suite = "org.example.SelectedSpec"
      val native = _selection_process(Vector(suite), 1).copy(safeProgramIdentity = _test_only_capability.print)
      val fixture = _fixture(native, testclasses = Vector(suite))
      val context = _authenticated_context(fixture.context)
      val writer = new UnitOfWork(context)
      val nohost = _context(None, None, fixture.profile, _owner, driverinstalled = false)
      val reader = new UnitOfWork(_authenticated_context(nohost))
      val root = fixture.root.resolve("retained")
      val store = new ProcessExecutionCompletionStore(root)
      val producer = new UnitOfWorkInterpreter(writer, Some(store))
      val consumer = new UnitOfWorkInterpreter(reader, Some(new ProcessExecutionCompletionStore(root)))
      val owner = ProcessExecutionCompletionStore.ownerC(context).toOption.get
      val sourceid = _execution_id()
      val uuid = "a1b2c3d4-e5f6-4789-abcd-0123456789ad"
      val key = StoredProcessExecutionId.parseC(uuid).toOption.get
      val inputs = io.circe.parser.parse(
        """{"wide":1e2147483650,"nested":[null,true,"label",{"wide":-1.234e-2147483651,"ordinary":1234567890.0123456789}]}"""
      ).fold(throw _, identity)
      val legacyestimate = Json.arr(Json.fromString("selected registration"), Json.fromString("source-1"),
        Json.fromInt(1), Json.fromInt(0), Json.arr(Vector.fill(4)(Json.fromInt(0))*),
        Json.arr(Json.arr(Json.fromString(suite), Json.fromString("selected case"), Json.fromLong(1000000000L),
          Json.fromBoolean(false), inputs)))
      try {
        _run_durable(producer, _attempt(fixture.target, SbtOperation.TestOnly, sourceid, "candidate"))
          .toOption.get shouldBe a[ProcessCompletionState.Completed[?]]
        val source = _record_directory(store, owner, sourceid)
        val directory = _record_directory(store, owner, key)
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        Files.createDirectory(directory, mode)
        Vector("stdout", "stderr").foreach(name => Files.copy(source.resolve(name), directory.resolve(name)))
        val body = io.circe.parser.parse(Files.readString(source.resolve("terminal.json"))).fold(throw _, identity)
        val v2 = body.hcursor.downField("terminal").downField("provenance").withFocus(_.mapObject { obj =>
          val target = obj("target").get.mapObject(_.add("validationEstimate", legacyestimate))
          obj.remove("origin").add("executionId", Json.fromString(uuid)).add("target", target)
        }).top.get.mapObject(_.add("schema", Json.fromString("cncf.process-execution-terminal.v2")))
        val terminal = directory.resolve("terminal.json")
        val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        Files.createFile(terminal, permissions)
        Files.writeString(terminal, v2.noSpaces)
        val before = Files.readString(terminal)

        When("a fresh UnitOfWork reads the stored completion using that UUID")
        val saved = consumer.interpret(UnitOfWorkOp.SbtCompletionLookup(key, ProcessCompletionContextCodec.empty)).toOption.get
        val facts = saved.sbt.get
        Then("the selection and typed inputs remain intact and the old record is unchanged without a new launch")
        saved.process.retained.get.provenance.executionId shouldBe key
        facts.operation shouldBe SbtOperation.TestOnly
        facts.evidence.outcome shouldBe SbtExecutionOutcome.Succeeded
        facts.evidence.testSelection shouldBe Some(SbtTestSelectionResult.Verified(Vector(suite), 1, 1L))
        val nested = ObjectValue(Map("wide" -> DecimalToken("-1.234e-2147483651"),
          "ordinary" -> NumberValue(BigDecimal("1234567890.0123456789"))))
        facts.target.validationEstimate.get.leaves.head.registeredInputs shouldBe Some(Map(
          "wide" -> DecimalToken("1e2147483650"),
          "nested" -> ArrayValue(Vector(NullValue, BooleanValue(true), StringValue("label"), nested))))
        fixture.profile.driver.executions.size shouldBe 1
        Files.readString(terminal) shouldBe before
        Files.readAllBytes(directory.resolve("stdout")).toVector shouldBe native.stdout.content
        Files.readAllBytes(directory.resolve("stderr")).toVector shouldBe native.stderr.content

        When("a new execution projects and stores the same estimate through the typed path")
        val estimate = SbtValidationEstimate("selected registration", "source-1",
          Vector(SbtValidationEstimate.Leaf(suite, "selected case", 1000000000L, false, inputs.asObject.map(_.toMap))),
          SbtValidationEstimate.Preparation(0, 0, 0, 0), BigDecimal(1))
        val target = fixture.target.copy(validationEstimate = Some(estimate))
        val id = _execution_id()
        producer.interpret(_attempt(target, SbtOperation.TestOnly, id, "candidate")).toOption.get shouldBe
          a[SbtDurableExecutionAttempt.Observed[?]]
        Then("the stored target retains numeric tokens and matches both the projected target and the original UUID's target")
        val current = _sbt_facts(consumer, id).toOption.get
        current.target shouldBe SbtCompletionTargetIdentity.from(target)
        current.target shouldBe facts.target
        current.evidence shouldBe facts.evidence
        val stored = Files.readString(_record_directory(store, owner, id).resolve("terminal.json"))
        stored should include("\"wide\":1e2147483650")
        stored should include("\"wide\":-1.234e-2147483651")
        fixture.profile.driver.executions.size shouldBe 2
      } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
    }

    "retain the observed TestOnly target when a programmatic decimal exceeds the wire scale range" in {
      Given("a programmatically constructed registered input whose normalized decimal scale is out of range")
      val suite = "org.example.SelectedSpec"
      val native = _selection_process(Vector(suite), 1).copy(safeProgramIdentity = _test_only_capability.print)
      val fixture = _fixture(native, testclasses = Vector(suite))
      val decimal = BigDecimal("100e2147483647")
      val inputs = Some(Map("boundary" -> Json.fromBigDecimal(decimal)))
      val estimate = SbtValidationEstimate("selected registration", "source-1",
        Vector(SbtValidationEstimate.Leaf(suite, "selected case", 1000000000L, false, inputs)),
        SbtValidationEstimate.Preparation(0, 0, 0, 0), BigDecimal(1))
      val target = fixture.target.copy(validationEstimate = Some(estimate))
      val id = _execution_id()
      val root = fixture.root.resolve("retained")
      val writer = new UnitOfWork(_authenticated_context(fixture.context))
      val nohost = _context(None, None, fixture.profile, _owner, driverinstalled = false)
      val reader = new UnitOfWork(_authenticated_context(nohost))
      val producer = new UnitOfWorkInterpreter(writer, Some(new ProcessExecutionCompletionStore(root)))
      val consumer = new UnitOfWorkInterpreter(reader, Some(new ProcessExecutionCompletionStore(root)))
      try {
        When("the process returns its observed target and a fresh UnitOfWork recovers that execution")
        val observed = producer.interpret(_attempt(target, SbtOperation.TestOnly, id, "candidate")).toOption.get match {
          case SbtDurableExecutionAttempt.Observed(state) => state.sbt.get.target
          case other => fail(s"Expected an observed TestOnly completion: $other")
        }
        fixture.profile.driver.executions.size shouldBe 1
        val recovered = _sbt_facts(consumer, id).toOption.get.target

        Then("the full typed identity matches and recovery does not launch a process")
        recovered shouldBe observed
        recovered.validationEstimate.get.leaves.head.registeredInputs shouldBe Some(Map(
          "boundary" -> SbtCompletionTargetIdentity.RegisteredInput.DecimalToken("1.00E+2147483649")))
        fixture.profile.driver.executions.size shouldBe 1
      } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
    }

    "distinguish crossed identity and inconsistent storage while reading streams independently" in {
      Given("a complete typed Compile and an authorized fresh interpreter")
      val native = _result(ProcessExecutionTermination.Exited(0)).copy(safeProgramIdentity = _compile_capability.print,
        stdout = ProcessExecutionCapture(Vector[Byte](1, 2), 2L, truncated = false))
      val fixture = _fixture(native)
      val root = fixture.root.resolve("retained")
      val writer = new UnitOfWork(_authenticated_context(fixture.context))
      val reader = new UnitOfWork(_authenticated_context(fixture.context))
      val producer = new UnitOfWorkInterpreter(writer, Some(new ProcessExecutionCompletionStore(root)))
      val consumer = new UnitOfWorkInterpreter(reader, Some(new ProcessExecutionCompletionStore(root)))
      val id = _execution_id()
      val lookup = _lookup(id)
      try {
        val completed = _run_durable(producer, _attempt(fixture.target, SbtOperation.Compile, id, "candidate"))
          .toOption.get match {
            case ProcessCompletionState.Completed(value) => value
            case other => fail(s"Unexpected completion: $other")
          }
        writer.dispose()
        val record = Using.resource(Files.walk(root)) { paths =>
          paths.iterator().asScala.find(_.getFileName.toString == "terminal.json").get
        }
        val body = Files.readString(record)
        val stdout = record.resolveSibling("stdout")
        val stderr = record.resolveSibling("stderr")
        val range = UnitOfWorkOp.ProcessOutputRead(completed.stdout.reference, 0L, 1)
        val errorrange = UnitOfWorkOp.ProcessOutputRead(completed.stderr.reference, 0L, 1)
        val bytes = Some(ProcessOutputRange.Bytes(Vector[Byte](1)))
        Files.size(stdout) shouldBe native.stdout.content.size.toLong
        Files.size(stderr) shouldBe native.stderr.content.size.toLong

        When("the terminal record names a different execution")
        Files.writeString(record, body.replace(s"\"executionId\":\"${id.value}\"", s"\"executionId\":\"${_execution_id().value}\""))
        consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Mismatch)
        consumer.interpret(range).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Mismatch))
        Files.writeString(record, body.replace("\"principal\":\"completion-local-user\"", "\"principal\":\"crossed-user\""))
        consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Mismatch)
        consumer.interpret(range).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Mismatch))

        When("the typed SBT outcome contradicts the terminal exit")
        Files.writeString(record, body.replace("\"kind\":\"exited\",\"exit\":0", "\"kind\":\"exited\",\"exit\":1"))
        val recovered = _completed(consumer, lookup)
        recovered.termination shouldBe ProcessExecutionTermination.Exited(1)
        _sbt_facts(consumer, id).isFaillure shouldBe true
        consumer.interpret(range).toOption shouldBe bytes

        When("the terminal encoding itself exceeds its size limit or is invalid")
        Files.write(record, Array.fill[Byte](16 * 1024 * 1024 + 1)(0))
        consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Corrupt)
        consumer.interpret(range).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Corrupt))
        Files.writeString(record, "{")
        consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Corrupt)
        consumer.interpret(range).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Corrupt))
        Files.writeString(record, body)

        When("a required stream is no longer readable under the store access policy")
        val permissions = Files.getPosixFilePermissions(stderr)
        Files.setPosixFilePermissions(stderr, PosixFilePermissions.fromString("-w-------"))
        try {
          consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Unreadable)
          consumer.interpret(errorrange).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Unreadable))
          consumer.interpret(range).toOption shouldBe bytes
        } finally Files.setPosixFilePermissions(stderr, permissions)

        When("the stream becomes shorter than its recorded length")
        Files.write(stderr, Array[Byte](2), StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
        consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Corrupt)
        consumer.interpret(errorrange).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Corrupt))
        consumer.interpret(range).toOption shouldBe bytes

        When("the stream is removed")
        Files.delete(stderr)
        consumer.interpret(lookup).toOption shouldBe Some(ProcessCompletionState.Partial(None))
        consumer.interpret(errorrange).toOption shouldBe Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Partial(None)))
        consumer.interpret(range).toOption shouldBe bytes
        fixture.profile.driver.executions.size shouldBe 1
      } finally { writer.dispose(); reader.dispose(); _close(fixture.root) }
    }
  }

  "Typed SBT internal DSL" should {
    "limit live BSP classpath adjustments to one verified cold physical own output" in {
      Given("ordered compiler inputs with an authoritative absent own output and otherwise distinct dependencies")
      val compiler = Vector("own-output", "main-output", "scala-library")
      val reordered = Vector("main-output", "own-output", "scala-library")
      def _compare_(bsp: Vector[String], cold: Boolean) = SbtExecutionDslSpec._compiler_bsp_classpath_comparison(
        compiler, bsp, Vector(0), bsp.zipWithIndex.collect { case ("own-output", index) => index }, cold)
      When("BSP keeps, repositions or omits that output, without changing other ordered entries")
      Then("exact equality stays exact and only the verified cold output permits an explicit adjustment")
      _compare_(compiler, false) shouldBe Some("exact-ordered-classpath")
      _compare_(reordered, true) shouldBe Some("cold-physical-own-output-repositioned")
      _compare_(Vector("main-output", "scala-library"), true) shouldBe Some("compiler-only-cold-physical-own-output")
      When("the output is not proven cold, repeats, or masks a substantive classpath difference")
      Then("missing verification, duplicate output and reordered, missing or crossed dependencies cannot prove agreement")
      _compare_(reordered, false) shouldBe None
      _compare_(Vector("main-output", "scala-library"), false) shouldBe None
      _compare_(Vector("own-output", "main-output", "own-output", "scala-library"), true) shouldBe None
      _compare_(Vector("scala-library", "own-output", "main-output"), true) shouldBe None
      _compare_(Vector("main-output", "own-output"), true) shouldBe None
      _compare_(Vector("other-checkout-output", "main-output", "scala-library"), true) shouldBe None
      SbtExecutionDslSpec._compiler_bsp_classpath_comparison(compiler, reordered, Vector(0, 1), Vector(1), true) shouldBe None
      SbtExecutionDslSpec._compiler_bsp_classpath_comparison(Vector("main-output", "scala-library"),
        reordered, Vector.empty, Vector(1), true) shouldBe None
    }

    "capture compiler evidence only for an explicitly opted-in build under the same UoW admission" in {
      Given("a normal admitted Compile whose deterministic driver returns an actual synthetic failed capture")
      val native = ProcessExecutionResult(ProcessExecutionTermination.Exited(1), ProcessExecutionCapture(Vector.empty, 0L, false),
        ProcessExecutionCapture(Vector.empty, 0L, false), Vector.empty, 1L, "project-build")
      val fixture = _fixture(native)
      val uow = new UnitOfWork(fixture.context)
      try {
        When("the same interpreter receives legacy and opted-in Compile and an inapplicable FixCheck request")
        val interpreter = new UnitOfWorkInterpreter(uow)
        val legacy = interpreter.interpret(UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Compile)).toOption.get
        val target = fixture.target.copy(compilerEvidenceRequested = true)
        val captured = interpreter.interpret(UnitOfWorkOp.SbtExec(target, SbtOperation.Compile)).toOption.get
        val denied = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.FixCheck)).toOption.get
        Then("ordinary arguments stay fixed, opt-in uses one process, missing observations stay missing, and FixCheck is rejected")
        legacy.compilerEvidence shouldBe None
        legacy.processResult shouldBe native
        captured.processResult shouldBe native
        captured.outcome shouldBe SbtExecutionOutcome.Failed(1)
        captured.compilerEvidence.get.disposition shouldBe SbtCompilerEvidenceDisposition.Missing
        fixture.profile.driver.executions.size shouldBe 2
        fixture.profile.driver.executions.head.effectiveArguments.exists(_.startsWith("set Global / commands")) shouldBe false
        val arguments = fixture.profile.driver.executions.last.effectiveArguments
        val registrations = arguments.filter(_.startsWith("set Global / commands"))
        registrations.size shouldBe 1
        val registration = registrations.head
        Vector("Compile", "Test").foreach { configuration =>
          registration should include("extracted.structure.allProjectRefs.map { ref =>")
          registration should include("(ref / " + configuration + " / compile / compileInputs) ~= { x =>")
          registration should include("extracted.get(ref / " + configuration + " / baseDirectory)")
          registration should not include ".value"
          registration should not include "set every"
        }
        arguments(arguments.indexOf(registration) + 1) shouldBe "cncfCaptureCompilerInputs"
        arguments.last shouldBe "compile"
        denied shouldBe a[SbtExecutionAttempt.AdmissionRejected]
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "preserve existing workspace and component grant rejection for opted-in compiler evidence" in {
      Given("separately absent workspace or exact Compile capability authority")
      val fixtures = Vector(_fixture(_result(ProcessExecutionTermination.Exited(1)), workspacegranted = false),
        _fixture(_result(ProcessExecutionTermination.Exited(1)), capabilitygranted = false))
      fixtures.foreach { fixture =>
        val uow = new UnitOfWork(fixture.context)
        try {
          When("the current UoW receives an opted-in typed Compile")
          val result = new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExecAttempt(
            fixture.target.copy(compilerEvidenceRequested = true), SbtOperation.Compile)).toOption.get
          Then("capture cannot manufacture admission or start a process")
          result shouldBe a[SbtExecutionAttempt.AdmissionRejected]
          fixture.profile.driver.executions shouldBe empty
        } finally { uow.dispose(); _close(fixture.root) }
      }
    }

    "retain FULL compatibility and qualify the fixed Admission receipt" in {
      val token = (value: String) => java.util.Base64.getUrlEncoder.withoutPadding().encodeToString(value.getBytes(UTF_8))
      val marker = "CNCF-ADMISSION-V1 selected " + token("org.example.SelectedSpec") + ":" + token("fixture case")
      val success = "CNCF-ADMISSION-V1 succeeded " + token("org.example.SelectedSpec") + ":" + token("fixture case")
      val report = Vector(marker, success, "[info] org.example.SelectedSpec:", "[info] Total number of tests run: 1",
        "[info] Suites: completed 1, aborted 0", "[info] Tests: succeeded 1, failed 0, canceled 0, ignored 0, pending 0",
        "[info] All tests passed.", "CNCF-ADMISSION-V1 completed").mkString("\n")
      val bytes = report.getBytes(UTF_8).toVector
      val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(0), ProcessExecutionCapture(bytes, bytes.size.toLong, false),
        ProcessExecutionCapture(Vector.empty, 0L, false), Vector.empty, 17L, "project-build")
      for (profile <- SbtLaunchProfile.values) {
        val fixture = _fixture(process, launchprofile = profile)
        try {
          val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
          def inUnitOfWork[A](f: UnitOfWorkInterpreter => A): A = {
            val uow = new UnitOfWork(fixture.context)
            try f(new UnitOfWorkInterpreter(uow)) finally uow.dispose()
          }
          val implicitFull = inUnitOfWork(_.run(behavior.testAttempt(fixture.target)).toOption.get)
          val explicitFull = inUnitOfWork(_.run(behavior.testAttempt(fixture.target, SbtTestScope.Full)).toOption.get)
          implicitFull shouldBe explicitFull
          val admitted = inUnitOfWork(_.run(behavior.testAttempt(fixture.target, SbtTestScope.Admission)).toOption.get)
            .asInstanceOf[SbtExecutionAttempt.Observed].result
          admitted.target.workspaceId shouldBe fixture.target.workspaceId
          admitted.operation shouldBe SbtOperation.Test
          admitted.outcome shouldBe SbtExecutionOutcome.Succeeded
          admitted.admissionTestReport.get.selected shouldBe Vector(("org.example.SelectedSpec", "fixture case"))
          val executions = fixture.profile.driver.executions
          executions.map(_.effectiveArguments.last) shouldBe
            Vector(profile.fullTestCommand, profile.fullTestCommand, "testAdmission")
          val heapbytes = SbtJvmParameters.defaultMaximumHeapMiB * 1024L * 1024L
          val launcherarguments = s"-J-Xmx$heapbytes" +: profile.launcherArguments
          executions.map(_.effectiveArguments.take(launcherarguments.size)) shouldBe
            Vector.fill(3)(launcherarguments)
          val wrong = report.replace(success, "CNCF-ADMISSION-V1 succeeded " + token("org.example.OtherSpec") + ":" + token("fixture case"))
          val wrongBytes = wrong.getBytes(UTF_8).toVector
          admitted.copy(processResult = process.copy(stdout = ProcessExecutionCapture(wrongBytes, wrongBytes.size.toLong, false)))
            .outcome shouldBe SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.InventoryMismatch)
          val empty = process.copy(stdout = ProcessExecutionCapture(Vector.empty, 0L, false))
          admitted.copy(processResult = empty).outcome shouldBe SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.InvalidReport)
          val truncated = process.copy(stdout = process.stdout.copy(truncated = true))
          admitted.copy(processResult = truncated).outcome shouldBe SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.IncompleteCapture)
          def marked(value: String): ProcessExecutionResult = {
            val data = value.getBytes(UTF_8).toVector
            process.copy(stdout = ProcessExecutionCapture(data, data.size.toLong, false))
          }
          admitted.copy(processResult = marked("[error] CNCF-ADMISSION-V1 empty")).admissionTestReport.get.disposition shouldBe Some(SbtTestSelectionFailure.ZeroTests)
          admitted.copy(processResult = marked("[error] CNCF-ADMISSION-V1 unavailable")).admissionTestReport.get.disposition shouldBe Some(SbtTestSelectionFailure.DiscoveryUnavailable)
          val denied = inUnitOfWork(_.interpret(UnitOfWorkOp.SbtExecAttempt(fixture.target.copy(testScope = SbtTestScope.Admission), SbtOperation.Compile)).toOption.get)
          denied shouldBe a[SbtExecutionAttempt.AdmissionRejected]
        } finally _close(fixture.root)
      }
    }

    "compile test classes through one admitted UoW intent without running test bodies" in {
      Given("a host declaration for the fixed TestCompile operation")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)), compileoperation = SbtOperation.TestCompile)
      val uow = new UnitOfWork(fixture.context)
      try {
        val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
        When("the owning UoW evaluates the thin TestCompile DSL")
        val actual = new UnitOfWorkInterpreter(uow).run(behavior.testCompileAttempt(fixture.target))
        Then("the existing driver receives only normal Test / compile with empty request arguments")
        actual.toOption.get shouldBe a[SbtExecutionAttempt.Observed]
        fixture.profile.driver.executions.size shouldBe 1
        val execution = fixture.profile.driver.executions.head
        execution.effectiveArguments.last shouldBe "Test / compile"
        execution.request.arguments shouldBe empty
        execution.effectiveLimits shouldBe _limits
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "apply one selected-leaf deadline inside the UoW and reject a mismatched selection before execution" in {
      Given("seven actual selected leaf estimates, once-only overhead and an explicit host ceiling")
      val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")))
      val uow = new UnitOfWork(fixture.context)
      val estimate = SbtValidationEstimate("changed adapter", "working-source-1",
        (1 to 7).map(i => SbtValidationEstimate.Leaf("org.example.SelectedSpec", "leaf " + i, 100000000L, false)).toVector,
        SbtValidationEstimate.Preparation(100000000L, 0L, 0L, 0L), BigDecimal("1.5"))
      try {
        When("the actual interpreter admits and executes the estimated TestOnly intent")
        val actual = new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(
          fixture.target.copy(validationEstimate = Some(estimate)), SbtOperation.TestOnly))
        Then("the process deadline is 1200 ms, other limits and typed success remain intact")
        actual.toOption.get.outcome shouldBe SbtExecutionOutcome.Succeeded
        fixture.profile.driver.executions.head.effectiveLimits shouldBe _limits.copy(executionTimeoutMillis = Some(1200L))
        val wrong = estimate.copy(leaves = estimate.leaves.map(_.copy(suiteClassName = "org.example.OtherSpec")))
        val denied = new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExecAttempt(
          fixture.target.copy(validationEstimate = Some(wrong)), SbtOperation.TestOnly))
        denied.toOption.get shouldBe a[SbtExecutionAttempt.AdmissionRejected]
        fixture.profile.driver.executions.size shouldBe 1
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "reject TestCompile in the current UoW when workspace or process authority is missing" in {
      Given("a fixed TestCompile declaration and independently missing current grants")
      val fixtures = Vector(
        _fixture(_result(ProcessExecutionTermination.Exited(0)), workspacegranted = false,
          compileoperation = SbtOperation.TestCompile),
        _fixture(_result(ProcessExecutionTermination.Exited(0)), capabilitygranted = false,
          compileoperation = SbtOperation.TestCompile))
      fixtures.foreach { fixture =>
        val uow = new UnitOfWork(fixture.context)
        try {
          When("the thin TestCompile attempt is interpreted with that current authority")
          val actual = new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExecAttempt(
            fixture.target, SbtOperation.TestCompile))
          Then("admission is rejected and no driver execution is allocated")
          actual.toOption.get shouldBe a[SbtExecutionAttempt.AdmissionRejected]
          fixture.profile.driver.executions shouldBe empty
        } finally { uow.dispose(); _close(fixture.root) }
      }
    }

    "retain an observed successful process as unverified when its leaf count differs from the estimate" in {
      val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")))
      val uow = new UnitOfWork(fixture.context)
      val estimate = SbtValidationEstimate("one selected leaf", "source-1",
        Vector(SbtValidationEstimate.Leaf("org.example.SelectedSpec", "leaf", 1000000000L, true)),
        SbtValidationEstimate.Preparation(0, 0, 0, 0), BigDecimal("1.5"))
      try {
        val actual = new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(
          fixture.target.copy(validationEstimate = Some(estimate)), SbtOperation.TestOnly)).toOption.get
        actual.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        actual.outcome shouldBe SbtExecutionOutcome.TestValidationFailed(SbtTestSelectionFailure.InventoryMismatch)
      } finally { uow.dispose(); _close(fixture.root) }
    }
    "record local publication as one External intent and admit it only inside the executing UoW" in {
      Given("a publication DSL built without workspace admission or a driver")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)),
        workspaceinstalled = false, processinstalled = false, driverinstalled = false)
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      val conclusion = Consequence.serviceUnavailable("No current publication workspace").conclusion
      val provider = new UnitOfWorkProgramStubProvider {
        def resultFor[A](ordinal: Int, operation: UnitOfWorkOp[A]): Consequence[A] = operation match {
          case UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.PublishLocal) =>
            Consequence.success(SbtExecutionAttempt.AdmissionRejected(target, SbtOperation.PublishLocal, conclusion))
          case _ => Consequence.notImplemented("Unexpected publication operation")
        }
      }
      val uow = new UnitOfWork(fixture.context)
      try {
        When("the thin program is recorded and the actual owning UoW evaluates it")
        val program = behavior.publishLocalAttempt(fixture.target)
        val recorded = UnitOfWorkProgramRecorder.record(program, provider)
        val actual = new UnitOfWorkInterpreter(uow).run(program)
        Then("one typed External operation is recorded and current-context admission starts no process")
        recorded.occurrences.map(_.operation) shouldBe Vector(UnitOfWorkOp.SbtExecAttempt(fixture.target, SbtOperation.PublishLocal))
        recorded.occurrences.map(_.effectClass) shouldBe Vector(UnitOfWorkEffectClass.External)
        actual.toOption.get shouldBe a[SbtExecutionAttempt.AdmissionRejected]
        fixture.profile.driver.executions shouldBe empty
      } finally { uow.dispose(); _close(fixture.root) }
    }
    "record thin attempt intents as External without retaining construction authority" in {
      Given("an unconfigured construction context and explicit admission-rejection stub data")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)),
        workspaceinstalled = false, processinstalled = false, driverinstalled = false)
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      val conclusion = Consequence.serviceUnavailable("Workspace Execution admission is not configured").conclusion
      val provider = new UnitOfWorkProgramStubProvider {
        def resultFor[A](ordinal: Int, operation: UnitOfWorkOp[A]): Consequence[A] = operation match {
          case UnitOfWorkOp.SbtExecAttempt(target, kind) =>
            Consequence.success(SbtExecutionAttempt.AdmissionRejected(target, kind, conclusion))
          case _ => Consequence.notImplemented("unexpected operation in SBT attempt recording")
        }
      }
      try {
        When("Compile, Test, TestOnly and FixCheck attempt programs are recorded")
        val recordings = Vector(behavior.compileAttempt(fixture.target), behavior.testAttempt(fixture.target),
          behavior.testOnlyAttempt(fixture.target), behavior.fixCheckAttempt(fixture.target))
          .map(UnitOfWorkProgramRecorder.record(_, provider))
        Then("each program contains exactly its one typed External intent with no admission or driver work")
        recordings.map(_.occurrences.map(_.operation)) shouldBe Vector(
          Vector(UnitOfWorkOp.SbtExecAttempt(fixture.target, SbtOperation.Compile)),
          Vector(UnitOfWorkOp.SbtExecAttempt(fixture.target, SbtOperation.Test)),
          Vector(UnitOfWorkOp.SbtExecAttempt(fixture.target, SbtOperation.TestOnly)),
          Vector(UnitOfWorkOp.SbtExecAttempt(fixture.target, SbtOperation.FixCheck)))
        recordings.foreach(_.occurrences.map(_.effectClass) shouldBe Vector(UnitOfWorkEffectClass.External))
        recordings.foreach(_.result.isSuccess shouldBe true)
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "return actual missing-workspace and missing-build-grant admission diagnostics without a process receipt" in {
      Given("current UnitOfWork contexts missing the workspace service or the independent build grant")
      val fixtures = Vector(_fixture(_result(ProcessExecutionTermination.Exited(0)), workspaceinstalled = false),
        _fixture(_result(ProcessExecutionTermination.Exited(0)), capabilitygranted = false))
      val cases = fixtures.flatMap(fixture => Vector(SbtOperation.Test, SbtOperation.FixCheck).map(fixture -> _))
      try {
        val expected = cases.map { case (fixture, operation) => _failure_conclusion(SbtExecutionAdmission.resolveC(
          fixture.context, fixture.target, operation)) }
        When("the actual UnitOfWork interpreter evaluates each Test and FixCheck attempt")
        val results = cases.map { case (fixture, operation) => new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).interpret(
          UnitOfWorkOp.SbtExecAttempt(fixture.target, operation)) }
        Then("successful AdmissionRejected values retain the original structured diagnostic and start no driver")
        results.zip(cases).zip(expected).foreach { case ((result, (fixture, kind)), original) =>
          result.toOption.get match {
            case SbtExecutionAttempt.AdmissionRejected(target, operation, conclusion) =>
              target shouldBe fixture.target
              operation shouldBe kind
              conclusion.status shouldBe original.status
              conclusion.observation.taxonomy shouldBe original.observation.taxonomy
              conclusion.observation.cause.kind shouldBe original.observation.cause.kind
              conclusion.observation.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos]) shouldBe
                original.observation.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos])
            case other => fail(s"Expected admission rejection, received $other")
          }
          fixture.profile.driver.executions shouldBe empty
        }
      } finally fixtures.foreach(fixture => _close(fixture.root))
    }

    "observe admitted Compile, Test, TestOnly and FixCheck through the existing managed result decoder" in {
      Given("an authorized current context and complete test-owned selected-suite output")
      val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")))
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      try {
        When("each thin attempt DSL is interpreted through the owning UnitOfWork")
        val results = Vector(behavior.compileAttempt(fixture.target), behavior.testAttempt(fixture.target),
          behavior.testOnlyAttempt(fixture.target), behavior.fixCheckAttempt(fixture.target)).map(program =>
          new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).run(program))
        Then("actual process facts remain Observed and TestOnly retains its existing report qualification")
        results.map(_.toOption) shouldBe Vector(
          Some(SbtExecutionAttempt.Observed(SbtExecutionResult(fixture.target, SbtOperation.Compile, fixture.result))),
          Some(SbtExecutionAttempt.Observed(SbtExecutionResult(fixture.target, SbtOperation.Test, fixture.result))),
          Some(SbtExecutionAttempt.Observed(SbtExecutionResult(fixture.target, SbtOperation.TestOnly, fixture.result,
            Some(SbtTestSelectionResult.Verified(Vector("org.example.SelectedSpec"), 1, 7L)),
            Some(SbtTestReassessment.assess(Vector("org.example.SelectedSpec"), fixture.result).observation)))),
          Some(SbtExecutionAttempt.Observed(SbtExecutionResult(fixture.target, SbtOperation.FixCheck, fixture.result))))
        fixture.profile.driver.executions should have size 4
      } finally _close(fixture.root)
    }

    "retain start and post-start driver failures as Uncertain without reclassifying admission or replaying" in {
      Given("authorized intents and actual test-owned drivers failing at start or while awaiting a handle")
      val original = Consequence.serviceUnavailable("test-owned driver observation failed").conclusion
      var starts = 0
      val drivers = Vector(false, true).map { admittedhandle => new ProcessExecutionDriver {
        val safeIdentity = "test-owned-failing-sbt"
        def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = {
          starts += 1
          if (!admittedhandle) Consequence.Failure(original)
          else Consequence.success(new ProcessExecutionHandle {
            def awaitC: Consequence[ProcessExecutionResult] = Consequence.Failure(original)
            def cancelC: Consequence[Unit] = Consequence.unit
          })
        }
      } }
      val fixtures = drivers.map(driver => _fixture(_result(ProcessExecutionTermination.Exited(0)), driver = Some(driver)))
      val uows = fixtures.map(fixture => new UnitOfWork(fixture.context))
      try {
        When("actual admitted Test and FixCheck attempts reach each failing driver exactly once")
        val results = fixtures.zip(uows).flatMap { case (fixture, uow) =>
          Vector(SbtOperation.Test, SbtOperation.FixCheck).map(operation =>
            (fixture, operation, new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExecAttempt(fixture.target, operation))))
        }
        Then("each result carries the identical execution failure as Uncertain with no synthetic process result")
        results.foreach { case (fixture, operation, result) =>
          result.toOption shouldBe Some(SbtExecutionAttempt.Uncertain(fixture.target, operation, original))
        }
        starts shouldBe 4
        fixtures.foreach(_.profile.driver.executions shouldBe empty)
      } finally {
        uows.foreach(_.dispose())
        fixtures.foreach(fixture => _close(fixture.root))
      }
    }

    "construct and record one TestOnly intent without runtime services" in {
      Given("a Behavior without workspace, process admission or driver and a deliberate typed selection result")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)),
        workspaceinstalled = false, processinstalled = false, driverinstalled = false)
      val supplied = SbtExecutionResult(fixture.target, SbtOperation.TestOnly, fixture.result,
        Some(SbtTestSelectionResult.Verified(Vector("org.example.SelectedSpec"), 1, 7L)))
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      val provider = new UnitOfWorkProgramStubProvider {
        def resultFor[A](ordinal: Int, operation: UnitOfWorkOp[A]): Consequence[A] = operation match {
          case UnitOfWorkOp.SbtExec(_, SbtOperation.TestOnly) => Consequence.success(supplied)
          case _ => Consequence.notImplemented("unexpected TestOnly recording operation")
        }
      }
      try {
        When("the protected TestOnly program is constructed and recorded")
        val recording = UnitOfWorkProgramRecorder.record(behavior.testOnly(fixture.target), provider)
        Then("exactly one External SbtExec and the supplied value remain without a ProcessExec or driver call")
        recording.result.toOption shouldBe Some(supplied)
        recording.occurrences.map(_.operation) shouldBe Vector(UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.TestOnly))
        recording.occurrences.map(_.ordinal) shouldBe Vector(0)
        recording.occurrences.map(_.effectClass) shouldBe Vector(UnitOfWorkEffectClass.External)
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "resolve TestOnly classes and cwd from actual context B and decode its single execution" in {
      Given("construction context A, a distinct B with its own selected classes, and denied context C")
      val contexta = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val classes = Vector("org.actual.CurrentSpec", "org.actual.OtherSpec")
      val contextb = _fixture(_selection_process(classes), testclasses = classes)
      val contextc = _fixture(_selection_process(classes), capabilitygranted = false, testclasses = classes)
      val behavior = new SbtDslBehavior(Behavior.Core(contexta.context, None, None))
      val program = behavior.testOnly(contexta.target)
      try {
        When("the same logical intent is interpreted under B and denied C")
        val result = new UnitOfWorkInterpreter(new UnitOfWork(contextb.context)).run(program)
        val denied = new UnitOfWorkInterpreter(new UnitOfWork(contextc.context)).run(program)
        Then("B alone runs once with its current trusted selection and shared cwd and retains raw process facts")
        val expected = SbtExecutionResult(contextb.target, SbtOperation.TestOnly, contextb.result,
          Some(SbtTestSelectionResult.Verified(classes, 2, 7L)),
          Some(SbtTestReassessment.assess(classes, contextb.result).observation))
        result.toOption shouldBe Some(expected)
        result.toOption.map(_.outcome) shouldBe Some(SbtExecutionOutcome.Succeeded)
        contextb.profile.driver.executions.map(_.effectiveArguments) shouldBe Vector(Vector(
          "-J-Xmx4294967296", "--batch", "-Dsbt.server.autostart=false", "-Dsbt.supershell=false", "-Dsbt.color=false",
          "testOnly org.actual.CurrentSpec org.actual.OtherSpec"))
        _expect_heap_definitions(contextb.profile.driver.executions, Vector(contextb.definitions.last))
        contextb.workspace.bindingC(_workspace_id).toOption.get.workingDirectoryC.toOption shouldBe Some(contextb.root.resolve("checkout").toRealPath())
        (contextb.workspace.bindingC(_workspace_id).toOption.get eq contexta.workspace.bindingC(_workspace_id).toOption.get) shouldBe false
        contextb.profile.driver.executions.map(_.request.workingDirectory) shouldBe Vector(None)
        contextb.profile.driver.executions.map(_.request.arguments) shouldBe Vector(Vector.empty)
        denied.isFaillure shouldBe true
        contexta.profile.driver.executions shouldBe empty
        contextc.profile.driver.executions shouldBe empty
      } finally {
        _close(contexta.root)
        _close(contextb.root)
        _close(contextc.root)
      }
    }

    "run explicit whole suites through the current typed TestOnly program and retain their selection" in {
      Given("one workspace with an explicitly admitted whole-suite package")
      val classes = Vector("org.example.CurrentSpec", "org.example.nested.OtherSpec")
      val fixture = _fixture(_whole_suite_process(classes.map(_ -> 1)), suitepackage = Some("org.example"))
      val uow = new UnitOfWork(fixture.context)
      val interpreter = new UnitOfWorkInterpreter(uow)
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      val target = fixture.target.copy(suiteClasses = Some(classes))
      try {
        When("the caller supplies the complete suite names to the normal UoW")
        val result = interpreter.run(behavior.testOnly(target)).toOption.get
        Then("the current process definition launches one exact TestOnly and the result identifies both suites")
        fixture.profile.driver.executions.map(_.effectiveArguments.takeRight(2)) shouldBe
          Vector(Vector("testOnly org.example.CurrentSpec", "testOnly org.example.nested.OtherSpec"))
        result.outcome shouldBe SbtExecutionOutcome.Succeeded
        result.testSelection shouldBe Some(SbtTestSelectionResult.Verified(classes, 2, 2L))
        SbtCompletionTargetIdentity.from(result.target).suiteClasses shouldBe Some(classes)
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "bind durable whole-suite evidence to the request across a completion readback" in {
      Given("a typed whole-suite selection and a completion store on the same fixture")
      val classes = Vector("org.example.CurrentSpec", "org.example.OtherSpec")
      val native = _whole_suite_process(classes.map(_ -> 1)).copy(safeProgramIdentity = _test_only_capability.print)
      val fixture = _fixture(native, suitepackage = Some("org.example"))
      val context = _authenticated_context(fixture.context)
      val unit = new UnitOfWork(context)
      val store = new ProcessExecutionCompletionStore(fixture.root.resolve("retained"))
      val interpreter = new UnitOfWorkInterpreter(unit, Some(store))
      val id = _execution_id()
      val target = fixture.target.copy(suiteClasses = Some(classes))
      try {
        When("the caller runs durable TestOnly and reads its saved completion")
        _run_durable(interpreter, _attempt(target, SbtOperation.TestOnly, id, "current-test-tree")).isSuccess shouldBe true
        val facts = _sbt_facts(interpreter, id).toOption.get
        Then("the evidence names the suites requested and observed by one invocation")
        facts.target.suiteClasses shouldBe Some(classes)
        facts.evidence.testSelection shouldBe Some(SbtTestSelectionResult.Verified(classes, 2, 2L))
        facts.evidence.outcome shouldBe SbtExecutionOutcome.Succeeded
        fixture.profile.driver.executions.size shouldBe 1
      } finally { unit.dispose(); _close(fixture.root) }
    }

    "never broaden a fixed suite set or admit an invalid dynamic selection" in {
      Given("fixed and dynamic TestOnly grants on their own workspaces")
      val classes = Vector("org.example.SelectedSpec")
      val fixed = _fixture(_selection_process(classes), testclasses = classes :+ "org.example.OtherSpec")
      val dynamic = _fixture(_whole_suite_process(classes.map(_ -> 1)), suitepackage = Some("org.example"))
      val denied = _fixture(_selection_process(classes), capabilitygranted = false, suitepackage = Some("org.example"))
      val caseonly = _fixture(_selection_process(classes), dynamic = true)
      val fixtures = Vector(fixed, dynamic, denied, caseonly)
      val units = fixtures.map(fixture => new UnitOfWork(fixture.context))
      val interpreters = units.map(unit => new UnitOfWorkInterpreter(unit))
      val selection = dynamic.target.copy(suiteClasses = Some(classes))
      val foreign = WorkspaceId.parseC("foreign").toOption.get
      try {
        When("the caller tries a fixed subset and invalid or unapproved requests")
        val attempted = Vector(
          0 -> selection.copy(suiteClasses = Some(Vector("org.example.UnregisteredSpec"))),
          1 -> selection.copy(workspaceId = foreign),
          1 -> selection.copy(suiteClasses = Some(Vector.empty)),
          1 -> selection.copy(suiteClasses = Some(classes ++ classes)),
          1 -> selection.copy(suiteClasses = Some(Vector("org.example.SelectedSpec;compile"))),
          1 -> selection.copy(suiteClasses = Some(Vector("org.examples.OutsideSpec"))),
          1 -> selection.copy(scenario = Some(SbtScenarioSelection(classes.head, "selected case"))),
          1 -> dynamic.target,
          2 -> selection,
          3 -> selection)
        val refused = attempted.map { case (index, target) =>
          interpreters(index).interpret(UnitOfWorkOp.SbtExec(target, SbtOperation.TestOnly))
        }
        val wrongoperation = interpreters(1).interpret(UnitOfWorkOp.SbtExec(selection, SbtOperation.Compile))
        val before = fixtures.flatMap(_.profile.driver.executions)
        val result = interpreters.head.interpret(UnitOfWorkOp.SbtExec(selection, SbtOperation.TestOnly)).toOption.get
        Then("only the fixed subset launches")
        refused.forall(_.isFaillure) shouldBe true
        wrongoperation.isFaillure shouldBe true
        before shouldBe empty
        result.outcome shouldBe SbtExecutionOutcome.Succeeded
        fixed.profile.driver.executions.map(_.effectiveArguments.last) shouldBe Vector("testOnly org.example.SelectedSpec")
      } finally { units.foreach(_.dispose()); fixtures.foreach(fixture => _close(fixture.root)) }
    }

    "apply the admitted argument count and byte limits to the final whole-suite command" in {
      Given("two admitted suite names and a workspace with smaller execution budgets")
      val classes = Vector("org.example.SelectedSpec", "org.example.OtherSpec")
      val process = _whole_suite_process(classes.map(_ -> 1))
      val tight = Vector(_limits.copy(argumentCount = Some(6L)), _limits.copy(argumentBytes = Some(96L)))
      When("the requested suite commands and JVM options exceed the effective budget")
      val outcomes = tight.map { limits =>
        val fixture = _fixture(process, limits = limits, suitepackage = Some("org.example"))
        val unit = new UnitOfWork(fixture.context)
        try {
          val target = fixture.target.copy(suiteClasses = Some(classes))
          val result = new UnitOfWorkInterpreter(unit).interpret(UnitOfWorkOp.SbtExec(target, SbtOperation.TestOnly))
          result.isFaillure -> fixture.profile.driver.executions.size
        } finally { unit.dispose(); _close(fixture.root) }
      }
      Then("each configured limit refuses before the driver can launch")
      outcomes shouldBe Vector(true -> 0, true -> 0)
    }

    "reject exit zero without positive observed execution of the requested suites" in {
      Given("a successful first suite followed by an empty or absent second suite")
      val classes = Vector("org.example.SelectedSpec", "org.example.OtherSpec")
      val processes = Vector(_whole_suite_process(Vector(classes.head -> 1, classes.last -> 0)),
        _whole_suite_process(Vector(classes.head -> 1)))
      When("each driver reports exit zero for an explicit suite selection")
      val outcomes = processes.map { process =>
        val fixture = _fixture(process, suitepackage = Some("org.example"))
        val unit = new UnitOfWork(fixture.context)
        try {
          val target = fixture.target.copy(suiteClasses = Some(classes))
          new UnitOfWorkInterpreter(unit).interpret(UnitOfWorkOp.SbtExec(target, SbtOperation.TestOnly))
            .toOption.get.outcome
        } finally { unit.dispose(); _close(fixture.root) }
      }
      Then("neither outcome is a successful verification")
      outcomes shouldBe Vector(
        SbtExecutionOutcome.TestValidationFailed(SbtTestSelectionFailure.ZeroTests),
        SbtExecutionOutcome.TestValidationFailed(SbtTestSelectionFailure.SuiteMismatch))
    }

    "deny TestOnly missing services, authority, targets and replaced bindings before execution" in {
      Given("TestOnly fixtures missing each required service or independent authority and an unknown target")
      val process = _selection_process(Vector("org.example.SelectedSpec"))
      val fixtures = Vector(
        _fixture(process, workspaceinstalled = false), _fixture(process, processinstalled = false),
        _fixture(process, driverinstalled = false), _fixture(process, owner = ComponentId("org.example.Other")),
        _fixture(process, workspacegranted = false), _fixture(process, capabilitygranted = false),
        _fixture(process, permission = WorkspacePermission.ReadOnly), _fixture(process), _fixture(process))
      try {
        val replacement = WorkspaceExecutionAdmission.createC(Vector(_workspace_id -> Files.createDirectory(fixtures.last.root.resolve("other"))),
          Vector(WorkspaceGrant(_owner, _workspace_id, WorkspacePermission.Manage))).toOption.get
        val replaced = _context(Some(replacement), Some(fixtures.last.admission), fixtures.last.profile, _owner)
        When("each TestOnly intent is interpreted using its current context")
        val results = fixtures.zipWithIndex.map { case (fixture, index) =>
          val target = if (index == fixtures.size - 2) SbtTarget(WorkspaceId.parseC("unknown").toOption.get) else fixture.target
          val context = if (index == fixtures.size - 1) replaced else fixture.context
          new UnitOfWorkInterpreter(new UnitOfWork(context)).interpret(UnitOfWorkOp.SbtExec(target, SbtOperation.TestOnly))
        }
        Then("all routes fail before any deterministic driver receives an execution")
        results.foreach(_.isFaillure shouldBe true)
        fixtures.foreach(_.profile.driver.executions shouldBe empty)
      } finally fixtures.foreach(x => _close(x.root))
    }

    "reject an internally admitted tagged TestOnly execution through generic ProcessExec" in {
      Given("an internally admitted TestOnly execution and its retained runtime-owned request")
      val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")))
      val execution = SbtExecutionAdmission.resolveC(fixture.context, fixture.target, SbtOperation.TestOnly).toOption.get
      try {
        When("generic interpretation attempts to bypass the logical intent")
        val generic = new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).interpret(UnitOfWorkOp.ProcessExec(execution))
        val overridden = SbtExecutionAdmission.validateRequestC(execution.request.copy(arguments = Vector("testOnly evil.Other")))
        Then("the generic bypass and caller override are denied and the driver remains idle")
        generic.isFaillure shouldBe true
        overridden.isFaillure shouldBe true
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "retain TestOnly terminal facts and refuse success from unsupported zero-exit reports" in {
      Given("all terminal categories, with a positive report present even for nonzero, unexecuted and incomplete outcomes")
      val terminals = Vector(ProcessExecutionTermination.Exited(0), ProcessExecutionTermination.Exited(5),
        ProcessExecutionTermination.NotStarted,
        ProcessExecutionTermination.LaunchFailed, ProcessExecutionTermination.TimedOut, ProcessExecutionTermination.Cancelled,
        ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout),
        ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stderr), ProcessExecutionTermination.ArtifactLimitExceeded)
      val fixtures = terminals.map(x => _fixture(_selection_process(Vector("org.example.SelectedSpec")).copy(termination = x)))
      val unsupported = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      try {
        When("the actual interpreter decodes each once and receives an unsupported zero-exit capture")
        val results = fixtures.map(x => new UnitOfWorkInterpreter(new UnitOfWork(x.context)).interpret(
          UnitOfWorkOp.SbtExec(x.target, SbtOperation.TestOnly)).toOption.get)
        val unverified = new UnitOfWorkInterpreter(new UnitOfWork(unsupported.context)).interpret(
          UnitOfWorkOp.SbtExec(unsupported.target, SbtOperation.TestOnly)).toOption.get
        Then("only the supported zero-exit report succeeds and every original process result remains exact")
        results.map(_.outcome) shouldBe terminals.map {
          case ProcessExecutionTermination.Exited(0) => SbtExecutionOutcome.Succeeded
          case ProcessExecutionTermination.Exited(code) => SbtExecutionOutcome.Failed(code)
          case ProcessExecutionTermination.NotStarted => SbtExecutionOutcome.NotExecuted
          case terminal => SbtExecutionOutcome.Incomplete(terminal)
        }
        results.map(_.processResult) shouldBe fixtures.map(_.result)
        results.map(_.target) shouldBe fixtures.map(_.target)
        results.map(_.operation) shouldBe Vector.fill(fixtures.size)(SbtOperation.TestOnly)
        results.tail.foreach(_.testObservation should not be empty)
        unverified.outcome shouldBe SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.IncompleteCapture)
        unverified.processResult shouldBe unsupported.result
        (fixtures :+ unsupported).foreach(_.profile.driver.executions should have size 1)
      } finally (fixtures :+ unsupported).foreach(x => _close(x.root))
    }

    "interpret typed Compile and Test SbtExec intents exactly once and return the actual result" in {
      Given("a shared Manage workspace, component Build capabilities and a deterministic driver")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      try {
        When("the two protected typed SbtExec programs are interpreted")
        val compiled = new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).run(behavior.compile(fixture.target))
        val tested = new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).run(behavior.test(fixture.target))

        Then("each typed intent executes once with fixed arguments and its retained result")
        compiled.toOption shouldBe Some(SbtExecutionResult(fixture.target, SbtOperation.Compile, fixture.result))
        tested.toOption shouldBe Some(SbtExecutionResult(fixture.target, SbtOperation.Test, fixture.result))
        fixture.profile.driver.executions.map(_.request.capability) shouldBe Vector(_compile_capability, _test_capability)
        fixture.profile.driver.executions.map(_.effectiveArguments.last) shouldBe Vector("compile", "test")
        fixture.profile.driver.executions.map(_.effectiveArguments) shouldBe Vector("compile", "test").map(task =>
          Vector("-J-Xmx4294967296", "--batch", "-Dsbt.server.autostart=false", "-Dsbt.supershell=false", "-Dsbt.color=false", task))
        _expect_heap_definitions(fixture.profile.driver.executions, fixture.definitions.take(2))
        fixture.profile.driver.executions.map(_.request.arguments) shouldBe Vector(Vector.empty, Vector.empty)
        tested.toOption.map(_.effect.kind) shouldBe Some(ExternalEffectKind.Build)
        tested.toOption.map(_.effect.workspaceId) shouldBe Some(_workspace_id)
      } finally _close(fixture.root)
    }

    "construct and record Compile, Test and FixCheck without workspace or process services" in {
      Given("a Behavior whose runtime has no workspace admission, process admission or process driver")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)),
        workspaceinstalled = false, processinstalled = false, driverinstalled = false)
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      val provider = new UnitOfWorkProgramStubProvider {
        def resultFor[A](ordinal: Int, operation: UnitOfWorkOp[A]): Consequence[A] = operation match {
          case UnitOfWorkOp.SbtExec(target, operation) =>
            Consequence.success(SbtExecutionResult(target, operation, fixture.result))
          case _ => Consequence.notImplemented("unexpected operation in typed SBT construction specification")
        }
      }
      try {
        When("Compile, Test and FixCheck are constructed and recorded using only typed stub results")
        val program = for {
          compiled <- behavior.compile(fixture.target)
          tested <- behavior.test(fixture.target)
          checked <- behavior.fixCheck(fixture.target)
        } yield Vector(compiled, tested, checked)
        val recording = UnitOfWorkProgramRecorder.record(program, provider)

        Then("the recorder sees exactly the three logical typed intents with no real admission or driver invocation")
        recording.result shouldBe Consequence.success(Vector(
          SbtExecutionResult(fixture.target, SbtOperation.Compile, fixture.result),
          SbtExecutionResult(fixture.target, SbtOperation.Test, fixture.result),
          SbtExecutionResult(fixture.target, SbtOperation.FixCheck, fixture.result)
        ))
        recording.occurrences.map(_.operation) shouldBe Vector(
          UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Compile),
          UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Test),
          UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.FixCheck)
        )
        recording.occurrences.map(_.ordinal) shouldBe Vector(0, 1, 2)
        recording.occurrences.map(_.effectClass) shouldBe Vector.fill(3)(UnitOfWorkEffectClass.External)
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "deny an intent constructed under authorized context A when actual UoW context B lacks its grant" in {
      Given("an authorized construction context A and a distinct actual context B without the Build capability grant")
      val contexta = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val contextb = _fixture(_result(ProcessExecutionTermination.Exited(0)), capabilitygranted = false)
      val behavior = new SbtDslBehavior(Behavior.Core(contexta.context, None, None))
      val program = behavior.test(contexta.target)
      try {
        When("the program constructed under A is interpreted under B")
        val denied = new UnitOfWorkInterpreter(new UnitOfWork(contextb.context)).run(program)

        Then("B denies admission and neither context starts its driver")
        denied.isFaillure shouldBe true
        contexta.profile.driver.executions shouldBe empty
        contextb.profile.driver.executions shouldBe empty
      } finally {
        _close(contexta.root)
        _close(contextb.root)
      }
    }

    "select actual context B definitions and binding independently of construction context services and roots" in {
      Given("allowed contexts A and B with the same logical ID at different roots and a construction context without services")
      val contexta = _fixture(_result(ProcessExecutionTermination.Exited(3)))
      val contextb = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val absent = _fixture(_result(ProcessExecutionTermination.Exited(4)),
        workspaceinstalled = false, processinstalled = false, driverinstalled = false)
      val allowedbehavior = new SbtDslBehavior(Behavior.Core(contexta.context, None, None))
      val absentbehavior = new SbtDslBehavior(Behavior.Core(absent.context, None, None))
      val compiled = absentbehavior.compile(absent.target)
      val tested = allowedbehavior.test(contexta.target)
      val checked = absentbehavior.fixCheck(absent.target)
      try {
        When("all three programs are interpreted under actual context B")
        val compileresult = new UnitOfWorkInterpreter(new UnitOfWork(contextb.context)).run(compiled)
        val testresult = new UnitOfWorkInterpreter(new UnitOfWork(contextb.context)).run(tested)
        val checkresult = new UnitOfWorkInterpreter(new UnitOfWork(contextb.context)).run(checked)

        Then("only B executes each typed operation once using B definitions and exact shared binding")
        compileresult.toOption shouldBe Some(SbtExecutionResult(contextb.target, SbtOperation.Compile, contextb.result))
        testresult.toOption shouldBe Some(SbtExecutionResult(contextb.target, SbtOperation.Test, contextb.result))
        checkresult.toOption shouldBe Some(SbtExecutionResult(contextb.target, SbtOperation.FixCheck, contextb.result))
        _expect_heap_definitions(contextb.profile.driver.executions, contextb.definitions.take(3))
        contextb.profile.driver.executions.map(_.request.arguments) shouldBe Vector.fill(3)(Vector.empty)
        contextb.profile.driver.executions.last.effectiveArguments shouldBe Vector(
          "-J-Xmx4294967296", "--batch", "-Dsbt.server.autostart=false", "-Dsbt.supershell=false", "-Dsbt.color=false", "fixCheck")
        contexta.workspace.bindingC(_workspace_id).toOption.get should not be theSameInstanceAs(
          contextb.workspace.bindingC(_workspace_id).toOption.get)
        contexta.profile.driver.executions shouldBe empty
        absent.profile.driver.executions shouldBe empty
      } finally {
        _close(contexta.root)
        _close(contextb.root)
        _close(absent.root)
      }
    }

    "defer malformed typed intent checks to interpretation before any driver invocation" in {
      Given("typed SbtExec values with a missing target or operation and installed valid runtime services")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val operations = Vector(
        UnitOfWorkOp.SbtExec(null, SbtOperation.Compile),
        UnitOfWorkOp.SbtExec(fixture.target, null)
      )
      try {
        When("the already constructed malformed intents are interpreted in the current UoW")
        val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(fixture.context))
        val results = operations.map(interpreter.interpret)

        Then("both return structured typed-intent policy failures without allocating a driver execution")
        results.foreach { result =>
          result.isFaillure shouldBe true
          val failures = result match {
            case Consequence.Failure(conclusion) => Vector(conclusion.observation)
            case _ => Vector.empty
          }
          val expected = Consequence.argumentPolicyViolation(
            "sbt", "sbt.execution.intent", "typed target and operation", "invalid").conclusion.observation
          failures.map(_.taxonomy) shouldBe Vector(expected.taxonomy)
          failures.map(_.cause.kind) shouldBe Vector(expected.cause.kind)
          failures.map(_.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos])) shouldBe
            Vector(expected.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos]))
        }
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "deny an internally admitted tagged execution in generic ProcessExec while typed SbtExec executes once" in {
      Given("an internally resolved tagged Test execution and its logical typed intent")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val execution = SbtExecutionAdmission.resolveC(fixture.context, fixture.target, SbtOperation.Test).toOption.get
      try {
        When("generic ProcessExec interpretation attempts to bypass typed SBT admission")
        val denied = new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).interpret(UnitOfWorkOp.ProcessExec(execution))

        Then("the generic tagged operation fails structurally before the driver")
        denied.isFaillure shouldBe true
        val failures = denied match {
          case Consequence.Failure(conclusion) => Vector(conclusion.observation)
          case _ => Vector.empty
        }
        val expected = Consequence.argumentPolicyViolation(
          "sbt", "sbt.execution.typed-intent", "typed UnitOfWork SBT intent", "generic ProcessExec").conclusion.observation
        failures.map(_.taxonomy) shouldBe Vector(expected.taxonomy)
        failures.map(_.cause.kind) shouldBe Vector(expected.cause.kind)
        failures.map(_.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos])) shouldBe
          Vector(expected.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos]))
        fixture.profile.driver.executions shouldBe empty

        When("the equivalent typed SbtExec is interpreted in that same authorized context")
        val result = new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).interpret(
          UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Test))

        Then("the typed route retains its actual result and executes exactly once")
        result.toOption shouldBe Some(SbtExecutionResult(fixture.target, SbtOperation.Test, fixture.result))
        fixture.profile.driver.executions should have size 1
      } finally _close(fixture.root)
    }

    "preserve every terminal result and bounded capture through the typed outcome mapping" in {
      Given("success, nonzero exit, confirmed unexecuted and every incomplete terminal category with bounded captures")
      val cases = Vector(
        ProcessExecutionTermination.Exited(0) -> SbtExecutionOutcome.Succeeded,
        ProcessExecutionTermination.Exited(3) -> SbtExecutionOutcome.Failed(3),
        ProcessExecutionTermination.NotStarted -> SbtExecutionOutcome.NotExecuted,
        ProcessExecutionTermination.LaunchFailed -> SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.LaunchFailed),
        ProcessExecutionTermination.TerminationUnconfirmed -> SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.TerminationUnconfirmed),
        ProcessExecutionTermination.TimedOut -> SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.TimedOut),
        ProcessExecutionTermination.Cancelled -> SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.Cancelled),
        ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout) ->
          SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout)),
        ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stderr) ->
          SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stderr)),
        ProcessExecutionTermination.ArtifactLimitExceeded -> SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.ArtifactLimitExceeded)
      )
      val fixtures = cases.map { case (termination, outcome) => _fixture(_result(termination)) -> outcome }
      try {
        When("the typed Test and FixCheck DSLs consume each deterministic Process terminal result")
        val results = fixtures.flatMap { case (fixture, outcome) =>
          val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
          Vector(behavior.test(fixture.target), behavior.fixCheck(fixture.target)).zip(
            Vector(SbtOperation.Test, SbtOperation.FixCheck)).map { case (program, operation) =>
            (fixture, outcome, operation, new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).run(program))
          }
        }

        Then("the adapter maps only the terminal meaning and preserves all original bounded facts")
        results.foreach { case (fixture, outcome, operation, result) =>
          result.toOption.map(_.outcome) shouldBe Some(outcome)
          result.toOption.map(_.processResult) shouldBe Some(fixture.result)
          result.toOption.map(_.target) shouldBe Some(fixture.target)
          result.toOption.map(_.operation) shouldBe Some(operation)
          result.toOption.get.testSelection shouldBe None
          result.toOption.map(_.processResult.stdout.truncated) shouldBe Some(true)
          result.toOption.map(_.processResult.stderr.byteCount) shouldBe Some(3L)
          fixture.profile.driver.executions should have size 2
        }
      } finally fixtures.foreach { case (fixture, _) => _close(fixture.root) }
    }

    "retain a confirmed unexecuted receipt through one External SbtExec in the owning UnitOfWork" in {
      Given("a typed Test program, its current authorized context and an actual NotStarted process receipt")
      val fixture = _fixture(_result(ProcessExecutionTermination.NotStarted))
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      val program = behavior.test(fixture.target)
      val expected = SbtExecutionResult(fixture.target, SbtOperation.Test, fixture.result)
      val provider = new UnitOfWorkProgramStubProvider {
        def resultFor[A](ordinal: Int, operation: UnitOfWorkOp[A]): Consequence[A] = operation match {
          case UnitOfWorkOp.SbtExec(_, SbtOperation.Test) => Consequence.success(expected)
          case _ => Consequence.notImplemented("unexpected operation in unexecuted SBT recording")
        }
      }
      val uow = new UnitOfWork(fixture.context)
      try {
        When("the program is recorded and interpreted once in its owning UnitOfWork")
        val recording = UnitOfWorkProgramRecorder.record(program, provider)
        val result = new UnitOfWorkInterpreter(uow).run(program)

        Then("one External SbtExec retains target, operation and process facts with no fallback or automatic replay")
        recording.occurrences.map(_.operation) shouldBe Vector(UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Test))
        recording.occurrences.map(_.effectClass) shouldBe Vector(UnitOfWorkEffectClass.External)
        recording.occurrences.map(_.ordinal) shouldBe Vector(0)
        recording.result.toOption shouldBe Some(expected)
        result.toOption shouldBe Some(expected)
        result.toOption.map(_.outcome) shouldBe Some(SbtExecutionOutcome.NotExecuted)
        fixture.profile.driver.executions should have size 1
      } finally _close(fixture.root)
    }

    "interpret generated nonzero exit codes as Failed without discarding the process result" in {
      Given("generated nonzero process exit codes and an immutable typed target")
      val target = SbtTarget(_workspace_id)
      val codes = Gen.choose(-128, 128).suchThat(_ != 0)

      When("the typed result interprets each exited terminal outcome")
      val property = Prop.forAll(codes) { code =>
        val process = _result(ProcessExecutionTermination.Exited(code))
        val result = SbtExecutionResult(target, SbtOperation.Compile, process)
        result.outcome == SbtExecutionOutcome.Failed(code) && result.processResult == process
      }
      val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(24), property)

      Then("each nonzero exit remains a typed failed build with its actual captured facts")
      checked.passed shouldBe true
    }

    "deny missing services, unknown targets, wrong owners, missing grants and ReadOnly before the driver" in {
      Given("typed Build fixtures whose workspace or independent component capability admission is denied")
      val terminal = _result(ProcessExecutionTermination.Exited(0))
      val fixtures = Vector(
        _fixture(terminal, workspaceinstalled = false),
        _fixture(terminal, processinstalled = false),
        _fixture(terminal, owner = ComponentId("org.goldenport.spec.WrongBuildOwner")),
        _fixture(terminal, workspacegranted = false),
        _fixture(terminal, capabilitygranted = false),
        _fixture(terminal, permission = WorkspacePermission.ReadOnly),
        _fixture(terminal)
      )
      try {
        When("typed Test and FixCheck intents are interpreted in each current context including an unregistered logical target")
        val results = fixtures.zipWithIndex.flatMap { case (fixture, index) =>
          val target = if (index == fixtures.size - 1) SbtTarget(WorkspaceId.parseC("unknown").toOption.get) else fixture.target
          Vector(SbtOperation.Test, SbtOperation.FixCheck).map(operation =>
            new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).interpret(UnitOfWorkOp.SbtExec(target, operation)))
        }

        Then("all admissions fail structurally and no driver receives an execution")
        results.foreach(_.isFaillure shouldBe true)
        fixtures.foreach(_.profile.driver.executions shouldBe empty)
      } finally fixtures.foreach(fixture => _close(fixture.root))
    }

    "reject an absent operation and scope-label impersonation even with installed runtime services" in {
      Given("valid typed services and a generic scope carrying the component owner's display label")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val runtime = fixture.context.cncfCore.scope.parent.get.parent.get.parent.get
      val impersonated = fixture.context.withScope(runtime.createChildScope(ScopeKind.Component, _owner.name))
      try {
        When("typed SbtExec interpretation receives an unknown operation or the fabricated component scope")
        val unknown = new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).interpret(
          UnitOfWorkOp.SbtExec(fixture.target, null))
        val denied = new UnitOfWorkInterpreter(new UnitOfWork(impersonated)).interpret(
          UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Test))

        Then("neither case reaches a resolved process or deterministic driver")
        unknown.isFaillure shouldBe true
        denied.isFaillure shouldBe true
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "require the definition to retain the same shared binding object rather than an equal logical ID" in {
      Given("a tagged definition and a replacement shared service using the same logical ID at another root")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val second = Files.createDirectory(fixture.root.resolve("other"))
      val replacement = WorkspaceExecutionAdmission.createC(Vector(_workspace_id -> second),
        Vector(WorkspaceGrant(_owner, _workspace_id, WorkspacePermission.Manage))).toOption.get
      val context = _context(Some(replacement), Some(fixture.admission), fixture.profile, _owner)
      try {
        When("direct typed Test interpretation resolves the replacement logical workspace")
        val denied = new UnitOfWorkInterpreter(new UnitOfWork(context)).interpret(
          UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Test))

        Then("binding identity mismatch is rejected before driver invocation")
        denied.isFaillure shouldBe true
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "reject generic Process requests that select a tagged SBT capability" in {
      Given("tagged Compile, Test, TestOnly and FixCheck capabilities with both component and generic admission services")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val capabilities = Vector(_compile_capability, _test_capability, _test_only_capability, _fix_check_capability)
      val requests = capabilities.map(ProcessExecutionRequest(_))
      val generic = ProcessExecutionAdmission.createC(fixture.policy, capabilities.map(ProcessExecutionGrant(_))).toOption.get
      val behavior = new SbtDslBehavior(Behavior.Core(fixture.context, None, None))
      try {
        When("generic policy, admission and protected process DSL try to resolve the tagged definition")
        val policyresults = requests.map(request => fixture.policy.resolveC(request, ProcessExecutionGrant(request.capability)))
        val admissionresults = requests.map(generic.admitC)
        val dslresults = requests.map(request => new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).run(behavior.generic(request)))

        Then("all generic routes fail even though the typed component grant exists")
        policyresults.foreach(_.isFaillure shouldBe true)
        admissionresults.foreach(_.isFaillure shouldBe true)
        dslresults.foreach(_.isFaillure shouldBe true)
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "reject duplicate workspace-operation definitions" in {
      Given("a trusted Test definition and a second capability for the same workspace and operation")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val duplicate = SbtProgramDefinition.createC(fixture.workspace.bindingC(_workspace_id).toOption.get,
        SbtOperation.Test, ProcessCapabilityId.parseC("second-test").toOption.get, "second-test",
        _sbt_path, _limits, Map.empty).toOption.get
      try {
        When("runtime assembly combines the definitions")
        val denied = ProcessExecutionPolicy.createC(fixture.definitions :+ duplicate)

        Then("the duplicate operation cannot be installed")
        denied.isFaillure shouldBe true
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "validate a normal absolute sbt executable without exposing unavailable locations in failures" in {
      Given("one admitted workspace and relative, missing, directory and non-executable host paths")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val binding = fixture.workspace.bindingC(_workspace_id).toOption.get
      val plainfile = Files.createFile(fixture.root.resolve("not-executable"))
      try {
        When("trusted definition assembly receives invalid host program locations")
        val relative = SbtProgramDefinition.createC(binding, SbtOperation.Test, _test_capability,
          "project-test", Paths.get("bin/sbt"), _limits, Map.empty)
        val missing = SbtProgramDefinition.createC(binding, SbtOperation.Test, _test_capability,
          "project-test", fixture.root.resolve("missing-sbt"), _limits, Map.empty)
        val directory = SbtProgramDefinition.createC(binding, SbtOperation.Test, _test_capability,
          "project-test", fixture.root, _limits, Map.empty)
        val nonexecutable = SbtProgramDefinition.createC(binding, SbtOperation.Test, _test_capability,
          "project-test", plainfile, _limits, Map.empty)

        Then("each definition fails safely before it can reach a process driver")
        Vector(relative, missing, directory, nonexecutable).foreach { result =>
          result.isFaillure shouldBe true
          result.toString should not include fixture.root.toString
        }
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }
  }

  "Fixed check typed intent" should {
    "reject scenarios and generic ProcessExec before the driver" in {
      Given("an admitted FixCheck definition and a target carrying an otherwise valid exact scenario")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val target = fixture.target.copy(scenario = Some(SbtScenarioSelection("org.example.SelectedSpec", "selected case")))
      val execution = SbtExecutionAdmission.resolveC(fixture.context, fixture.target, SbtOperation.FixCheck).toOption.get
      val uow = new UnitOfWork(fixture.context)
      try {
        When("the owning interpreter receives the scenario intent and a directly supplied generic execution")
        val scenario = new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(target, SbtOperation.FixCheck))
        val generic = new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.ProcessExec(execution))
        Then("both fail admission while the approved empty request and fixed metadata remain unchanged")
        scenario.isFaillure shouldBe true
        generic.isFaillure shouldBe true
        execution.request.arguments shouldBe empty
        _expect_heap_definitions(Vector(execution), Vector(fixture.definitions(2)))
        fixture.profile.driver.executions shouldBe empty
      } finally { uow.dispose(); _close(fixture.root) }
    }
  }

  "Ordinary project SBT after installed binding retirement" should {
    "use the unchanged admitted programs for all typed operations without a copied runtime or plugin prerequisite" in {
      Vector(SbtOperation.Compile, SbtOperation.TestCompile).foreach { compileOperation =>
        Given("an admitted ordinary project with retained legacy runtime metadata but no installed manifest")
        val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")), compileoperation = compileOperation)
        val uow = new UnitOfWork(fixture.context)
        fixture.context.runtime.setResolvedParameters(ResolvedParameters.empty())
        val operations = Vector(compileOperation, SbtOperation.Test, SbtOperation.TestOnly, SbtOperation.FixCheck)
        val original = operations.map(operation => SbtExecutionAdmission.resolveC(fixture.context, fixture.target, operation).toOption.get)
        val historical = _runtime_parameters(Some(fixture.root.resolve("absent-runtime-installation.json")),
          Vector(_workspace_id -> ConfigurationValue.StringValue("installed")))
        fixture.context.runtime.setResolvedParameters(historical)
        try {
          When("normal admission resolves and the owning UoW interprets the original typed intents")
          val executions = operations.map(operation => SbtExecutionAdmission.resolveC(fixture.context, fixture.target, operation).toOption.get)
          val results = operations.map(operation => new UnitOfWorkInterpreter(uow).interpret(
            UnitOfWorkOp.SbtExecAttempt(fixture.target, operation)))
          Then("no runtime manifest read, extra -D argument, copied classpath or cozyCheckInstalledRuntime task is introduced")
          _expect_same_execution_values(executions, original)
          executions.foreach { execution =>
            execution.request.arguments shouldBe empty
            execution.effectiveArguments.exists(_.contains("cncf.installed-runtime")) shouldBe false
            execution.effectiveArguments should not contain "cozyCheckInstalledRuntime"
            SbtExecutionAdmission.validateGenericExecutionC(execution).isFaillure shouldBe true
          }
          historical.usedEntries.map(_.key).filter(key =>
            key == "cncf.installed-runtime.manifest" || key.startsWith("cncf.sbt.runtime-binding.")) shouldBe empty
          results.zip(operations).foreach { case (result, operation) =>
            result.toOption match {
              case Some(SbtExecutionAttempt.Observed(actual)) =>
                actual.target shouldBe fixture.target
                actual.operation shouldBe operation
              case other => fail(s"Expected the actual ordinary SBT result, received $other")
            }
          }
          _expect_same_execution_values(fixture.profile.driver.executions, original)
        } finally { uow.dispose(); _close(fixture.root) }
      }
    }

    "retain ordinary workspace and process admission without a legacy runtime-mode interpretation" in {
      Given("ordinary project contexts missing either independent grant")
      val fixtures = Vector(_fixture(_result(ProcessExecutionTermination.Exited(0)), workspacegranted = false),
        _fixture(_result(ProcessExecutionTermination.Exited(0)), capabilitygranted = false))
      fixtures.foreach(_.context.runtime.setResolvedParameters(ResolvedParameters.empty()))
      val denied = fixtures.map(fixture => _failure_conclusion(
        SbtExecutionAdmission.resolveC(fixture.context, fixture.target, SbtOperation.Test)))
      val parameters = Vector(
        _runtime_parameters(None, Vector(_workspace_id -> ConfigurationValue.StringValue("installed"))),
        _runtime_parameters(None, Vector(_workspace_id -> ConfigurationValue.StringValue("unknown"))),
        _runtime_parameters(None, Vector(_workspace_id -> ConfigurationValue.BooleanValue(true))))
      try {
        parameters.foreach { configuration =>
          fixtures.foreach(_.context.runtime.setResolvedParameters(configuration))
          When("typed Test admission encounters retained metadata but the actual runtime grant is absent")
          val results = fixtures.map(fixture =>
            SbtExecutionAdmission.resolveC(fixture.context, fixture.target, SbtOperation.Test))
          Then("the original structured grant failure remains authoritative and no driver starts")
          results.zip(denied).foreach { case (result, previous) =>
            val conclusion = _failure_conclusion(result)
            conclusion.status shouldBe previous.status
            conclusion.observation.taxonomy shouldBe previous.observation.taxonomy
            conclusion.observation.cause.kind shouldBe previous.observation.cause.kind
            conclusion.observation.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos]) shouldBe
              previous.observation.cause.descriptor.facets.filterNot(_.isInstanceOf[Descriptor.Facet.SrcPos])
          }
          fixtures.foreach(_.profile.driver.executions shouldBe empty)
        }
      } finally fixtures.foreach(fixture => _close(fixture.root))
    }
  }


  "E-OUTPUT1 Current SBT test capture defaults" must afterWord(
    "in spec:typed-sbt-execution, example:E-OUTPUT1, rules:TEST-OUTPUT-01,TEST-OUTPUT-02, phase:116") {
    "apply both defaults through the actual Test and TestOnly interpreter" in {
      Given("docs/spec/typed-sbt-execution.md TEST-OUTPUT-01/02 E-OUTPUT1: host ceilings above both defaults")
      val limits = _limits.copy(stdoutBytes = Some(134217728L), stderrBytes = Some(16777216L))
      val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")), limits = limits)
      val uow = new UnitOfWork(fixture.context)
      try {
        When("the current UnitOfWork interprets both typed test operations")
        val results = Vector(SbtOperation.Test, SbtOperation.TestOnly).map(operation =>
          new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(fixture.target, operation)))
        Then("both drivers receive 64 MiB stdout and 8 MiB stderr without other limit changes")
        results.foreach(_.isSuccess shouldBe true)
        fixture.profile.driver.executions.map(_.effectiveLimits) shouldBe Vector.fill(2)(
          limits.copy(stdoutBytes = Some(67108864L), stderrBytes = Some(8388608L)))
        fixture.profile.driver.executions.foreach(_.request.requestedLimits shouldBe ProcessExecutionLimits.empty)
      } finally { uow.dispose(); _close(fixture.root) }
    }
  }

  "E-OUTPUT2 Current-context properties and host ceilings" must afterWord(
    "in spec:typed-sbt-execution, example:E-OUTPUT2, rules:TEST-OUTPUT-01,TEST-OUTPUT-02, phase:116") {
    "apply properties independently without enlarging the explicit host ceiling" in {
      Given("docs/spec/typed-sbt-execution.md TEST-OUTPUT-01/02 E-OUTPUT2: current properties below stdout and above stderr authority")
      val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")))
      val parameters = ResolvedParameters.fromResolvedConfiguration(ResolvedConfiguration(
        Configuration(Map(SbtTestOutputParameters.stdoutKey -> ConfigurationValue.NumberValue(BigDecimal(32768)),
          SbtTestOutputParameters.stderrKey -> ConfigurationValue.NumberValue(BigDecimal(1048576)))), ConfigurationTrace.empty))
      fixture.context.runtime.setResolvedParameters(parameters)
      val uow = new UnitOfWork(fixture.context)
      try {
        When("the actual Test and exact TestOnly scenario run under that current configuration")
        val target = fixture.target.copy(scenario = Some(SbtScenarioSelection("org.example.SelectedSpec", "selected case")))
        val results = Vector(
          new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(fixture.target, SbtOperation.Test)),
          new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(target, SbtOperation.TestOnly)))
        Then("both executions retain the host stderr cap and select the requested smaller stdout cap")
        results.foreach(_.isSuccess shouldBe true)
        fixture.profile.driver.executions.map(_.effectiveLimits) shouldBe Vector.fill(2)(
          _limits.copy(stdoutBytes = Some(32768L)))
        fixture.profile.driver.executions.last.effectiveArguments.last should include("selected case")
      } finally { uow.dispose(); _close(fixture.root) }
    }
  }

  "E-OUTPUT3 Invalid test property admission" must afterWord(
    "in spec:typed-sbt-execution, example:E-OUTPUT3, rules:TEST-OUTPUT-01,TEST-OUTPUT-02, phase:116") {
    "reject invalid Test properties before dispatch while Compile remains usable" in {
      Given("docs/spec/typed-sbt-execution.md TEST-OUTPUT-01/02 E-OUTPUT3: an invalid present numeric test setting")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      fixture.context.runtime.setResolvedParameters(ResolvedParameters.fromResolvedConfiguration(
        ResolvedConfiguration(Configuration(Map(SbtTestOutputParameters.stderrKey ->
          ConfigurationValue.NumberValue(BigDecimal(0)))), ConfigurationTrace.empty)))
      val uow = new UnitOfWork(fixture.context)
      try {
        When("the owning interpreter admits Test and TestOnly")
        val denied = Vector(SbtOperation.Test, SbtOperation.TestOnly).map(operation =>
          new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(fixture.target, operation)))
        Then("both fail before the driver and expose the key rather than a synthetic process receipt")
        denied.foreach(_.isFaillure shouldBe true)
        denied.foreach(_.toString should include(SbtTestOutputParameters.stderrKey))
        fixture.profile.driver.executions shouldBe empty
        When("Compile and FixCheck are interpreted under the same current configuration")
        val builds = Vector(SbtOperation.Compile, SbtOperation.FixCheck).map(operation =>
          new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExec(fixture.target, operation)))
        Then("the test-only configuration does not alter their admitted limits")
        builds.foreach(_.isSuccess shouldBe true)
        fixture.profile.driver.executions.map(_.effectiveLimits) shouldBe Vector.fill(2)(_limits)
      } finally { uow.dispose(); _close(fixture.root) }
    }
  }

  private def _expect_same_execution_values(actual: Vector[ResolvedProcessExecution], expected: Vector[ResolvedProcessExecution]): Unit = {
    actual should have size expected.size
    actual.zip(expected).foreach { case (left, right) =>
      left.request shouldBe right.request
      left.effectiveLimits shouldBe right.effectiveLimits
      left.effectiveArguments shouldBe right.effectiveArguments
      left.definition.capability shouldBe right.definition.capability
      left.definition.safeProgramIdentity shouldBe right.definition.safeProgramIdentity
      left.definition.maximumLimits shouldBe right.definition.maximumLimits
    }
  }

  private def _expect_heap_definitions(executions: Vector[ResolvedProcessExecution], originals: Vector[ProcessProgramDefinition]): Unit = {
    executions should have size originals.size
    executions.zip(originals).foreach { case (execution, original) =>
      execution.definition.capability shouldBe original.capability
      execution.definition.safeProgramIdentity shouldBe original.safeProgramIdentity
      execution.definition.maximumLimits shouldBe original.maximumLimits
      execution.definition.allowedArtifacts shouldBe original.allowedArtifacts
      execution.definition.fixedArguments shouldBe ("-J-Xmx4294967296" +: original.fixedArguments)
    }
  }

  private def _runtime_parameters(
    manifest: Option[Path],
    bindings: Vector[(WorkspaceId, ConfigurationValue)]
  ): ResolvedParameters = {
    val values = manifest.map(path => "cncf.installed-runtime.manifest" ->
      ConfigurationValue.StringValue(path.toString)).toMap ++ bindings.map { case (workspaceid, value) =>
      ("cncf.sbt.runtime-binding." + workspaceid.value) -> value
    }
    ResolvedParameters.fromResolvedConfiguration(
      ResolvedConfiguration(Configuration(values), ConfigurationTrace.empty))
  }

  private def _failure_conclusion[A](result: Consequence[A]): Conclusion = result match {
    case Consequence.Failure(conclusion) => conclusion
    case Consequence.Success(value) => fail(s"Expected admission failure, received success: $value")
  }

  private def _sbt_path: Path = Paths.get("/usr/bin/true")

  private def _selection_process(classes: Vector[String], count: Int = 7,
    headers: Option[Vector[String]] = None): ProcessExecutionResult = {
    val report = (headers.getOrElse(classes).map(x => s"[info] $x:") ++ Vector(
      s"[info] Total number of tests run: $count", s"[info] Suites: completed ${classes.size}, aborted 0",
      s"[info] Tests: succeeded $count, failed 0, canceled 0, ignored 0, pending 0", "[info] All tests passed.")).mkString("\n")
    val bytes = report.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector
    ProcessExecutionResult(ProcessExecutionTermination.Exited(0), ProcessExecutionCapture(bytes, bytes.size.toLong, false),
      ProcessExecutionCapture(Vector.empty, 0L, false), Vector.empty, 17L, "project-build")
  }

  private def _whole_suite_process(reports: Vector[(String, Int)]): ProcessExecutionResult = {
    val first = _selection_process(Vector(reports.head._1), count = reports.head._2)
    val bytes = reports.flatMap { case (name, count) =>
      _selection_process(Vector(name), count = count).stdout.content :+ 10.toByte
    }
    first.copy(stdout = ProcessExecutionCapture(bytes, bytes.size.toLong, false))
  }

  "Typed FixCheck lint input" should {
    "preserve the operational target and result JVM descriptors" in {
      Given("the erased parameter types of the previously published entry points")
      val option = classOf[Option[?]]
      val vector = classOf[Vector[?]]
      val target = Vector(classOf[String], option, option, option, option, java.lang.Boolean.TYPE, vector, option)
      val result = Vector(classOf[SbtTarget], classOf[SbtOperation], classOf[ProcessExecutionResult], option, option, option, option, option)
      When("the JVM constructor, apply and copy parameter types are inspected")
      Then("all old descriptors remain available")
      Vector((classOf[SbtTarget], SbtTarget.getClass, Vector(target.take(3), target.take(7), target)),
        (classOf[SbtExecutionResult], SbtExecutionResult.getClass, Vector(result.take(4), result.take(5), result))).foreach {
        case (value, companion, signatures) => signatures.foreach { signature =>
          value.getConstructors.exists(_.getParameterTypes.toVector == signature) shouldBe true
          value.getMethods.exists(method => method.getName == "copy" && method.getParameterTypes.toVector == signature) shouldBe true
          companion.getMethods.exists(method => method.getName == "apply" && method.getParameterTypes.toVector == signature) shouldBe true
        }
      }
    }
  }

  "E-LINT1 Optional resolved input for fixed FixCheck" must afterWord(
    "in spec:typed-sbt-execution, example:E-LINT1, rules:LINT-INPUT-01, phase:SHARED-SCALA-LINT-SESSION-CHECKOUT-CNCF-01") {
    "run with explicit and omitted input under both compatible host declarations" in {
      Given("docs/spec/typed-sbt-execution.md LINT-INPUT-01 E-LINT1: equally admitted fixed FixCheck programs with the legacy host lint field present or absent")
      val fixtures = Vector(true, false).map(enabled =>
        _fixture(_result(ProcessExecutionTermination.Exited(0)), lintenabled = enabled))
      val input = SbtLintInput("shared-profile", "v1", """{"rules":["Example"],"note":"設計"}""")
      try {
        When("each fixed program runs once with omitted input and once with resolved input")
        val attempts = fixtures.map(fixture => Vector(None, Some(input)).map(value =>
          _sbt_attempt(fixture.context, fixture.target.copy(lintInput = value))))

        Then("only explicit input adds the property and the corresponding observed receipt")
        fixtures.zip(attempts).foreach { case (fixture, results) =>
          results.map(_observed_sbt_result(_).lintInput) shouldBe Vector(None, Some(input))
          val executions = fixture.profile.driver.executions
          executions should have size 2
          val definition = fixture.definitions.find(_.capability == _fix_check_capability).get
          _expect_heap_definitions(executions.take(1), Vector(definition))
          _expect_lint_argument(executions.last.effectiveArguments, executions.head.effectiveArguments, input)
        }
      } finally fixtures.foreach(fixture => _close(fixture.root))
    }

    "reject malformed, oversized or misplaced input before driver execution" in {
      Given("docs/spec/typed-sbt-execution.md LINT-INPUT-01 E-LINT1: admitted FixCheck and Compile declarations and a bounded JSON payload contract")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val input = SbtLintInput("shared-profile", "v1", "{}")
      val multibyte = "設" * 22000
      val surrogate = 0xd800.toChar
      val invalid = Vector[Option[SbtLintInput]](null, Some(null)) ++ Vector(
        input.copy(configJson = "{"),
        input.copy(configJson = "[]"),
        input.copy(configJson = """{"nested":{"rule":true,"rule":false}}"""),
        input.copy(configJson = s"""{"x":"$multibyte"}"""),
        input.copy(configJson = s"""{"x":"$surrogate"}"""),
        input.copy(identity = "bad id"),
        input.copy(revision = "invalid/revision")
      ).map(Some(_))
      try {
        When("the interpreter receives the invalid values or valid input for Compile")
        val rejected = invalid.map(value => _sbt_attempt(fixture.context, fixture.target.copy(lintInput = value))) :+
          _sbt_attempt(fixture.context, fixture.target.copy(lintInput = Some(input)), SbtOperation.Compile)

        Then("each attempt is rejected without invoking the driver")
        rejected.foreach(_ shouldBe a[SbtExecutionAttempt.AdmissionRejected])
        fixture.profile.driver.executions shouldBe empty
      } finally _close(fixture.root)
    }

    "require existing FixCheck grants and keep the final argument vector within admitted limits" in {
      Given("docs/spec/typed-sbt-execution.md LINT-INPUT-01 E-LINT1: a byte ceiling, a tighter capability grant, and independently missing workspace or capability authority")
      val result = _result(ProcessExecutionTermination.Exited(0))
      val bounded = _fixture(result, limits = _limits.copy(argumentBytes = Some(200L)))
      val workspace = _fixture(result, workspacegranted = false)
      val capability = _fixture(result, capabilitygranted = false)
      val capped = _fixture(result)
      val cappedgrant = ProcessExecutionGrant(_fix_check_capability,
        maximumLimits = ProcessExecutionLimits(argumentCount = Some(6L)))
      val admission = ProcessExecutionAdmission.forComponentsC(capped.policy, Map(_owner -> Vector(cappedgrant))).toOption.get
      val context = _context(Some(capped.workspace), Some(admission), capped.profile, _owner)
      val input = SbtLintInput("shared-profile", "v1", "{}")
      val longer = input.copy(configJson = "{\"x\":\"" + ("x" * 200) + "\"}")
      val blocked = Vector((bounded.context, bounded.target, longer), (workspace.context, workspace.target, input),
        (capability.context, capability.target, input), (context, capped.target, input))
      try {
        When("explicit input is supplied in each constrained context and omitted under the count cap")
        val rejected = blocked.map { case (ctx, target, value) =>
          _sbt_attempt(ctx, target.copy(lintInput = Some(value)))
        }
        val ordinary = _sbt_attempt(context, capped.target)

        Then("only the ordinary six-argument FixCheck including its heap flag runs")
        rejected.foreach(_ shouldBe a[SbtExecutionAttempt.AdmissionRejected])
        Vector(bounded, workspace, capability).foreach(_.profile.driver.executions shouldBe empty)
        _observed_sbt_result(ordinary).lintInput shouldBe None
        val executions = capped.profile.driver.executions
        executions should have size 1
        executions.head.effectiveArguments should have size 6
        executions.head.effectiveArguments.head should startWith("-J-Xmx")
      } finally Vector(bounded, workspace, capability, capped).foreach(fixture => _close(fixture.root))
    }
  }

  "E-LINT2 Fixed FixCheck on the retained candidate alias" must afterWord(
    "in spec:typed-sbt-execution, example:E-LINT2, rules:LINT-INPUT-01, phase:SHARED-SCALA-LINT-SESSION-CHECKOUT-CNCF-01") {
    "run the same fixed executable in the selected directory with either input value" in {
      Given("docs/spec/typed-sbt-execution.md LINT-INPUT-01 E-LINT2: separate source, candidate parent and alias bootstrap roots with one fixed FixCheck on the alias")
      val base = Files.createDirectories(Paths.get("target", "sbt-execution-dsl-spec").toAbsolutePath)
      val root = Files.createTempDirectory(base, "candidate-")
      val driver = new LocalProcessExecutionDriver()
      try {
        val source = WorkspaceId.parseC("source").toOption.get
        val parent = WorkspaceId.parseC("candidate-parent").toOption.get
        val alias = WorkspaceId.parseC("candidate-alias").toOption.get
        val checkout = Files.createDirectory(root.resolve("source"))
        val managed = Files.createDirectory(root.resolve("managed"))
        val bootstrap = Files.createDirectory(root.resolve("bootstrap"))
        val roots = Vector(source -> checkout, parent -> managed, alias -> bootstrap)
        val grants = roots.map { case (id, _) => WorkspaceGrant(_owner, id, WorkspacePermission.Manage) }
        val workspace = WorkspaceExecutionAdmission.createC(roots, grants,
          Vector(SessionCandidateWorkspacePolicy(_owner, parent, alias))).toOption.get
        val executable = Files.writeString(root.resolve("record-fix-check"),
          """#!/bin/sh
            |pwd -P
            |printf '%s\n' "$@"
            |""".stripMargin)
        executable.toFile.setExecutable(true) shouldBe true
        val binding = workspace.bindingC(alias).toOption.get
        val environment = Map("SBT_ETC_FILE" -> root.resolve("absent-sbtopts").toString)
        val definition = SbtProgramDefinition.createC(binding, SbtOperation.FixCheck, _fix_check_capability,
          _fix_check_capability.print, executable, _limits, environment).toOption.get
        val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
        val admission = ProcessExecutionAdmission.forComponentsC(policy,
          Map(_owner -> Vector(ProcessExecutionGrant(_fix_check_capability)))).toOption.get
        val host = _context(Some(workspace), Some(admission), ProcessExecutionTestProfile(Map.empty), _owner, driver = Some(driver))
        val input = SbtLintInput("shared-profile", "v1", """{"rules":["Example"]}""")
        val target = SbtTarget(alias)

        When("the typed candidate preparation and reacquisition scope the normal FixCheck attempts")
        val uow = new UnitOfWork(host)
        val prepared = try new UnitOfWorkInterpreter(uow).interpret(
          UnitOfWorkOp.SessionCandidatePrepare(source, parent, alias, "lint-session", "candidate-1")).toOption.get
        finally uow.dispose()
        val record = prepared.reference.record
        val reference = SessionCandidateWorkspaceReference.fromRecordC(record).toOption.get
        val selected = SessionCandidateWorkspace.reacquireC(host, reference, record, SessionCandidateWorkspaceState.Empty).toOption.get
        val explicit = target.copy(lintInput = Some(input))
        val ordinary = _observed_sbt_result(_sbt_attempt(selected.context, target))
        val resolved = _observed_sbt_result(_sbt_attempt(selected.context, explicit))
        val wrong = _sbt_attempt(selected.context, explicit.copy(workspaceId = source))

        Then("the executable observes the same selected cwd and fixed task while only explicit input adds a property and receipt")
        val selectedpath = selected.context.workspaceExecutionAdmissionOption.get.bindingC(alias).toOption.get.workingDirectoryC.toOption.get
        selectedpath.startsWith(managed.toRealPath()) shouldBe true
        selectedpath should not be (checkout.toRealPath())
        selectedpath should not be (bootstrap.toRealPath())
        val captures = Vector(ordinary, resolved).map { observed =>
          observed.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          observed.processResult.safeProgramIdentity shouldBe _fix_check_capability.print
          observed.processResult.stdout.truncated shouldBe false
          val lines = new String(observed.processResult.stdout.content.toArray, UTF_8).linesIterator.toVector
          lines.head shouldBe selectedpath.toString
          lines.tail
        }
        captures.head shouldBe ("-J-Xmx4294967296" +: definition.fixedArguments)
        _expect_lint_argument(captures.last, captures.head, input)
        ordinary.lintInput shouldBe None
        resolved.lintInput shouldBe Some(input)
        wrong shouldBe a[SbtExecutionAttempt.AdmissionRejected]
      } finally {
        try driver.close() finally _close(root)
      }
    }
  }

  private def _sbt_attempt(context: ExecutionContext, target: SbtTarget, operation: SbtOperation = SbtOperation.FixCheck): SbtExecutionAttempt = {
    val uow = new UnitOfWork(context)
    try new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExecAttempt(target, operation)).toOption.get
    finally uow.dispose()
  }

  private def _observed_sbt_result(attempt: SbtExecutionAttempt): SbtExecutionResult = attempt match {
    case SbtExecutionAttempt.Observed(result) => result
    case other => fail(s"Expected observed FixCheck: $other")
  }

  private def _expect_lint_argument(arguments: Vector[String], fixedarguments: Vector[String], input: SbtLintInput): Unit = {
    val prefix = "-Dcncf.sbt.lint.input="
    arguments should have size (fixedarguments.size + 1)
    arguments.patch(arguments.size - 2, Nil, 1) shouldBe fixedarguments
    arguments.last shouldBe "fixCheck"
    val property = arguments(arguments.size - 2)
    property should startWith(prefix)
    val encoded = property.stripPrefix(prefix)
    encoded.matches("[A-Za-z0-9_-]+") shouldBe true
    val json = new String(java.util.Base64.getUrlDecoder.decode(encoded), UTF_8)
    val expected = io.circe.Json.obj("identity" -> io.circe.Json.fromString(input.identity),
      "revision" -> io.circe.Json.fromString(input.revision), "config" -> io.circe.parser.parse(input.configJson).toOption.get)
    io.circe.parser.parse(json).toOption shouldBe Some(expected)
  }

  "Scoped typed SBT transport" should {
    "deliver the explicit consumer input and reject foreign or missing inputs before launch" in {
      Given("an admitted consumer and bounded input with adapter-owned settings")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val uow = new UnitOfWork(fixture.context)
      val relative = WorkspaceRelativePath.parseC("selection.json").toOption.get
      val scoped = SbtScopedInput(_owner, _workspace_id, _workspace_id, "scope-1", "selection-1", relative)
      val input = fixture.root.resolve("checkout/selection.json")
      val json = s"""{"schema":"cncf.scoped-sbt-input.v1","kind":"consumer","component":"${_owner.name}","buildWorkspace":"project","ownerWorkspace":"project","scope":"scope-1","selection":"selection-1","pluginSettings":{"future":true}}"""
      try {
        Files.writeString(input, json)
        val target = fixture.target.copy(scopedInput = Some(scoped))
        val interpreter = new UnitOfWorkInterpreter(uow)
        When("the native interpreter executes an explicit selected compile")
        val observed = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.Compile)).toOption.get
        Then("the exact input is delivered and invalid explicit selections fail before another launch")
        observed match {
          case SbtExecutionAttempt.Observed(result) => result.target.scopedInput shouldBe Some(scoped)
          case other => fail(s"Expected observed compile: $other")
        }
        val args = fixture.profile.driver.executions.head.effectiveArguments
        args should contain ("-Dsm.artifact.selection=" + input.toString)
        args.last shouldBe "compile"
        Files.writeString(input, json.replace("selection-1", "foreign"))
        interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.Compile)).toOption.get
          .isInstanceOf[SbtExecutionAttempt.AdmissionRejected] shouldBe true
        Files.delete(input)
        interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.Compile)).toOption.get
          .isInstanceOf[SbtExecutionAttempt.AdmissionRejected] shouldBe true
        fixture.profile.driver.executions should have size 1
      } finally { uow.dispose(); _close(fixture.root) }
    }

    "transport the selected consumer through typed test operations" in {
      Given("an admitted consumer envelope and separately declared test operations")
      Vector(SbtOperation.TestCompile, SbtOperation.TestOnly).foreach { operation =>
        val fixture = _fixture(_selection_process(Vector("org.example.SelectedSpec")),
          compileoperation = SbtOperation.TestCompile)
        val uow = new UnitOfWork(fixture.context)
        val relative = WorkspaceRelativePath.parseC("selection.json").toOption.get
        val input = fixture.root.resolve("checkout/selection.json")
        val scoped = SbtScopedInput(_owner, _workspace_id, _workspace_id, "scope-1", "selection-1", relative)
        val json = s"""{"schema":"cncf.scoped-sbt-input.v1","kind":"consumer","component":"${_owner.name}","buildWorkspace":"project","ownerWorkspace":"project","scope":"scope-1","selection":"selection-1"}"""
        try {
          Files.writeString(input, json)
          val target = fixture.target.copy(scopedInput = Some(scoped))
          val interpreter = new UnitOfWorkInterpreter(uow)
          When("the owning UoW executes the selected test operation")
          val result = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, operation)).toOption.get
          Then("the exact selection occurs once before the task and a foreign envelope is rejected")
          result shouldBe a[SbtExecutionAttempt.Observed]
          val args = fixture.profile.driver.executions.head.effectiveArguments
          val property = "-Dsm.artifact.selection=" + input.toString
          args.count(_ == property) shouldBe 1
          args.indexOf(property) should be < (args.size - 1)
          args.last shouldBe (if (operation == SbtOperation.TestCompile) "Test / compile" else "testOnly org.example.SelectedSpec")
          Files.writeString(input, json.replace("selection-1", "foreign"))
          interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, operation)).toOption.get shouldBe a[SbtExecutionAttempt.AdmissionRejected]
          fixture.profile.driver.executions should have size 1
        } finally { uow.dispose(); _close(fixture.root) }
      }
    }

    "use the separately granted fixed producer task and retain its process outcome" in {
      Given("a distinct granted producer operation and its owner-local resources")
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(1)), compileoperation = SbtOperation.ScopedPublish)
      val uow = new UnitOfWork(fixture.context)
      val root = fixture.root.resolve("checkout")
      val relative = WorkspaceRelativePath.parseC("input.json").toOption.get
      val repository = WorkspaceRelativePath.parseC("repository").toOption.get
      val staging = WorkspaceRelativePath.parseC("staging").toOption.get
      val scoped = SbtScopedInput(_owner, _workspace_id, _workspace_id, "scope-1", "selection-1", relative,
        Some(SbtScopedPublication("publication-1", repository, staging)))
      try {
        Files.createDirectory(root.resolve("repository"))
        Files.createDirectory(root.resolve("staging"))
        Files.writeString(root.resolve("input.json"), s"""{"schema":"cncf.scoped-sbt-input.v1","kind":"producer","component":"${_owner.name}","buildWorkspace":"project","ownerWorkspace":"project","scope":"scope-1","selection":"selection-1","publication":"publication-1","repository":"repository","staging":"staging"}""")
        val target = fixture.target.copy(scopedInput = Some(scoped))
        val interpreter = new UnitOfWorkInterpreter(uow)
        When("the native interpreter executes the scoped producer and a request without input")
        val observed = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.ScopedPublish)).toOption.get
        Then("the nonzero exit and the fixed task remain visible and missing input is rejected")
        observed match {
          case SbtExecutionAttempt.Observed(result) => result.outcome shouldBe SbtExecutionOutcome.Failed(1)
          case other => fail(s"Expected observed producer: $other")
        }
        fixture.profile.driver.executions.head.effectiveArguments.last shouldBe "smDevelopmentArtifactPublish"
        interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(fixture.target, SbtOperation.ScopedPublish)).toOption.get
          .isInstanceOf[SbtExecutionAttempt.AdmissionRejected] shouldBe true
        fixture.profile.driver.executions should have size 1
      } finally { uow.dispose(); _close(fixture.root) }
    }
  }

  "Scoped producer qualification" should {
    "distinguish an exit-zero scoped task from ordinary publishLocal" in {
      Given("separately granted scoped and ordinary producer capabilities")
      val scopedfixture = _fixture(_result(ProcessExecutionTermination.Exited(0)), compileoperation = SbtOperation.ScopedPublish)
      val ordinaryfixture = _fixture(_result(ProcessExecutionTermination.Exited(0)), compileoperation = SbtOperation.PublishLocal)
      val scopeduow = new UnitOfWork(scopedfixture.context)
      val ordinaryuow = new UnitOfWork(ordinaryfixture.context)
      try {
        val target = _scoped_producer(scopedfixture)
        When("both operations run through the native interpreter")
        val scoped = new UnitOfWorkInterpreter(scopeduow).interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.ScopedPublish)).toOption.get
        val ordinary = new UnitOfWorkInterpreter(ordinaryuow).interpret(UnitOfWorkOp.SbtExecAttempt(ordinaryfixture.target, SbtOperation.PublishLocal)).toOption.get
        Then("both preserve process exit while their fixed tasks and typed operations remain distinct")
        scoped match {
          case SbtExecutionAttempt.Observed(result) =>
            result.operation shouldBe SbtOperation.ScopedPublish
            result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
            result.target.scopedInput shouldBe target.scopedInput
          case other => fail(s"Expected observed scoped process: $other")
        }
        ordinary match {
          case SbtExecutionAttempt.Observed(result) =>
            result.operation shouldBe SbtOperation.PublishLocal
            result.target.scopedInput shouldBe None
          case other => fail(s"Expected observed ordinary process: $other")
        }
        scopedfixture.profile.driver.executions.head.effectiveArguments.last shouldBe "smDevelopmentArtifactPublish"
        ordinaryfixture.profile.driver.executions.head.effectiveArguments.last shouldBe "publishLocal"
      } finally {
        scopeduow.dispose(); ordinaryuow.dispose(); _close(scopedfixture.root); _close(ordinaryfixture.root)
      }
    }

    "retain incomplete process observations and uncertain driver failures" in {
      Given("an admitted producer with a timeout and another whose driver fails before returning a receipt")
      val conclusion = Consequence.serviceUnavailable("test-owned producer driver failed").conclusion
      val driver = new ProcessExecutionDriver {
        val safeIdentity = "test-owned-failing-scoped-sbt"
        def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = Consequence.Failure(conclusion)
      }
      val incomplete = _fixture(_result(ProcessExecutionTermination.TimedOut), compileoperation = SbtOperation.ScopedPublish)
      val uncertain = _fixture(_result(ProcessExecutionTermination.Exited(0)), compileoperation = SbtOperation.ScopedPublish, driver = Some(driver))
      val uows = Vector(new UnitOfWork(incomplete.context), new UnitOfWork(uncertain.context))
      try {
        val targets = Vector(_scoped_producer(incomplete), _scoped_producer(uncertain))
        When("the two typed attempts run")
        val attempts = uows.zip(targets).map { case (uow, target) =>
          new UnitOfWorkInterpreter(uow).interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.ScopedPublish)).toOption.get
        }
        Then("timeout stays incomplete and the driver failure stays uncertain")
        attempts.head match {
          case SbtExecutionAttempt.Observed(result) => result.outcome shouldBe SbtExecutionOutcome.Incomplete(ProcessExecutionTermination.TimedOut)
          case other => fail(s"Expected incomplete observation: $other")
        }
        attempts(1) shouldBe SbtExecutionAttempt.Uncertain(targets(1), SbtOperation.ScopedPublish, conclusion)
      } finally { uows.foreach(_.dispose()); _close(incomplete.root); _close(uncertain.root) }
    }

    "reject unavailable capability, foreign ownership and unavailable or symlinked output before launch" in {
      Given("a normal compile-only host and a separate scoped host with an ungranted resource workspace")
      val nohost = _fixture(_result(ProcessExecutionTermination.Exited(0)))
      val fixture = _fixture(_result(ProcessExecutionTermination.Exited(0)), compileoperation = SbtOperation.ScopedPublish, foreignresource = true)
      val uows = Vector(new UnitOfWork(nohost.context), new UnitOfWork(fixture.context))
      try {
        val nohosttarget = _scoped_producer(nohost)
        val target = _scoped_producer(fixture)
        val scoped = target.scopedInput.get
        val foreign = WorkspaceId.parseC("foreign").toOption.get
        val foreignowner = target.copy(scopedInput = Some(scoped.copy(component = ComponentId("org.example.Foreign"))))
        val foreignresource = target.copy(scopedInput = Some(scoped.copy(ownerWorkspace = foreign)))
        val output = fixture.root.resolve("checkout/staging")
        When("the interpreter admits each invalid operation or input")
        val missinghost = new UnitOfWorkInterpreter(uows.head).interpret(UnitOfWorkOp.SbtExecAttempt(nohosttarget, SbtOperation.ScopedPublish)).toOption.get
        val interpreter = new UnitOfWorkInterpreter(uows(1))
        val rejectedowner = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(foreignowner, SbtOperation.ScopedPublish)).toOption.get
        val rejectedresource = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(foreignresource, SbtOperation.ScopedPublish)).toOption.get
        Files.delete(output)
        val missingoutput = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.ScopedPublish)).toOption.get
        Files.createSymbolicLink(output, fixture.root.resolve("checkout/repository"))
        val linkedoutput = interpreter.interpret(UnitOfWorkOp.SbtExecAttempt(target, SbtOperation.ScopedPublish)).toOption.get
        Then("each rejection is typed and neither process driver starts")
        Vector(missinghost, rejectedowner, rejectedresource, missingoutput, linkedoutput).foreach { attempt =>
          attempt.isInstanceOf[SbtExecutionAttempt.AdmissionRejected] shouldBe true
        }
        nohost.profile.driver.executions shouldBe empty
        fixture.profile.driver.executions shouldBe empty
      } finally { uows.foreach(_.dispose()); _close(nohost.root); _close(fixture.root) }
    }
  }

  private def _scoped_producer(fixture: Fixture): SbtTarget = {
    val root = fixture.root.resolve("checkout")
    Files.createDirectory(root.resolve("repository"))
    Files.createDirectory(root.resolve("staging"))
    Files.writeString(root.resolve("input.json"), s"""{"schema":"cncf.scoped-sbt-input.v1","kind":"producer","component":"${_owner.name}","buildWorkspace":"project","ownerWorkspace":"project","scope":"scope-1","selection":"selection-1","publication":"publication-1","repository":"repository","staging":"staging"}""")
    val path = WorkspaceRelativePath.parseC("input.json").toOption.get
    val repository = WorkspaceRelativePath.parseC("repository").toOption.get
    val staging = WorkspaceRelativePath.parseC("staging").toOption.get
    fixture.target.copy(scopedInput = Some(SbtScopedInput(_owner, _workspace_id, _workspace_id,
      "scope-1", "selection-1", path, Some(SbtScopedPublication("publication-1", repository, staging)))))
  }

  private def _authenticated_context(context: ExecutionContext,
    principalid: String = "completion-local-user", kind: SubjectKind = SubjectKind.User): ExecutionContext = {
    val principal = new Principal {
      val id: PrincipalId = PrincipalId(principalid)
      val attributes: Map[String, String] = Map.empty
    }
    val security = context.security.copy(principal = principal, subjectKind = kind)
    val authenticated = if (kind == SubjectKind.Service) SecurityAuthenticationProvenance.providerAuthenticated(security)
      else SecurityAuthenticationProvenance.trustedLocalAuthenticated(security)
    // Security rebinding selects the runtime scope. Keep the fixture's component and action scopes.
    ExecutionContext.withSecurityContext(context, authenticated).withScope(context.scope)
  }

  private val _id_generation = IdGenerationContext.deterministic(IdGenerationContext.DEFAULT_NAMESPACE, "durable-fixture")

  private def _execution_id(): ProcessExecutionId =
    ProcessExecutionId.generateC(Instant.EPOCH, _id_generation).toOption.getOrElse(fail("Expected a canonical fixture execution ID"))

  private def _record_directory(store: ProcessExecutionCompletionStore, owner: ProcessExecutionOwner,
    id: StoredProcessExecutionId): Path =
    store.recordDirectoryC(owner, id).toOption.getOrElse(fail("Expected a valid completion directory"))

  private def _lookup(id: StoredProcessExecutionId): UnitOfWorkOp.ProcessCompletionLookup[Unit] =
    UnitOfWorkOp.ProcessCompletionLookup(id, ProcessCompletionContextCodec.empty)

  private def _attempt(target: SbtTarget, operation: SbtOperation, id: ProcessExecutionId,
    candidate: String): UnitOfWorkOp.SbtExecDurableAttempt[Unit] =
    UnitOfWorkOp.SbtExecDurableAttempt(target, operation, id, candidate, None, ProcessCompletionContextCodec.empty)

  private def _run_durable(interpreter: UnitOfWorkInterpreter,
    operation: UnitOfWorkOp.SbtExecDurableAttempt[Unit]): Consequence[ProcessCompletionState[Unit]] =
    interpreter.interpret(operation).flatMap {
      case SbtDurableExecutionAttempt.Observed(state) => Consequence.success(state.process)
      case SbtDurableExecutionAttempt.PreLaunchRejected(conclusion) => Consequence.Failure(conclusion)
      case SbtDurableExecutionAttempt.Uncertain(_, conclusion) => Consequence.Failure(conclusion)
    }

  private def _sbt_facts(interpreter: UnitOfWorkInterpreter, id: StoredProcessExecutionId): Consequence[SbtExecutionFacts] =
    interpreter.interpret(UnitOfWorkOp.SbtCompletionLookup(id, ProcessCompletionContextCodec.empty)).map(_.sbt.get)

  private def _completed(interpreter: UnitOfWorkInterpreter,
    lookup: UnitOfWorkOp.ProcessCompletionLookup[Unit]): ProcessExecutionCompletion[Unit] =
    interpreter.interpret(lookup).toOption match {
      case Some(ProcessCompletionState.Completed(value)) => value
      case other => fail(s"Expected a generic completion: $other")
    }

  private def _fixture(
    result: ProcessExecutionResult,
    permission: WorkspacePermission = WorkspacePermission.Manage,
    owner: ComponentId = _owner,
    workspaceinstalled: Boolean = true,
    processinstalled: Boolean = true,
    capabilitygranted: Boolean = true,
    workspacegranted: Boolean = true,
    driverinstalled: Boolean = true,
    testclasses: Vector[String] = Vector("org.example.SelectedSpec"),
    driver: Option[ProcessExecutionDriver] = None,
    workspaceid: WorkspaceId = _workspace_id,
    limits: ProcessExecutionLimits = _limits,
    compileoperation: SbtOperation = SbtOperation.Compile,
    foreignresource: Boolean = false,
    lintenabled: Boolean = false,
    dynamic: Boolean = false,
    suitepackage: Option[String] = None,
    launchprofile: SbtLaunchProfile = SbtLaunchProfile.Default
  ): Fixture = {
    val base = Files.createDirectories(Paths.get("target", "sbt-execution-dsl-spec").toAbsolutePath)
    val root = Files.createTempDirectory(base, "case-")
    val checkout = Files.createDirectory(root.resolve("checkout"))
    val workspacegrants = if (workspacegranted) Vector(WorkspaceGrant(_owner, workspaceid, permission)) else Vector.empty
    val foreignroots = if (foreignresource) Vector(WorkspaceId.parseC("foreign").toOption.get -> Files.createDirectory(root.resolve("foreign"))) else Vector.empty
    val workspace = WorkspaceExecutionAdmission.createC(Vector(workspaceid -> checkout) ++ foreignroots, workspacegrants).toOption.get
    val binding = workspace.bindingC(workspaceid).toOption.get
    val definitions = Vector(
      compileoperation -> _compile_capability, SbtOperation.Test -> _test_capability,
      SbtOperation.FixCheck -> _fix_check_capability,
      SbtOperation.TestOnly -> _test_only_capability
    ).map { case (operation, capability) =>
      val dynamictestonly = operation == SbtOperation.TestOnly && dynamic
      val packagepolicy = suitepackage.filter(_ => operation == SbtOperation.TestOnly)
      val selection = if (operation == SbtOperation.TestOnly && !dynamictestonly && packagepolicy.isEmpty)
        testclasses else Vector.empty
      SbtProgramDefinition.prepareC(operation, capability, capability.print,
        _sbt_path, limits, Map("TEXTUS_BUILD_PROFILE" -> "test"), selection,
        validationMode = Option.when(dynamictestonly)(SbtValidationMode.Binding(Set("develop"), "fixture")),
        discovery = Option.when(dynamictestonly)(
          SbtValidationDiscovery.Binding("project", "project-tests", "1", "org.example")),
        discoveredTests = dynamictestonly, lintEnabled = lintenabled && operation == SbtOperation.FixCheck,
        suitePackage = packagepolicy, launchProfile = launchprofile).flatMap(_.bindC(binding)).toOption.get
    }
    val policy = ProcessExecutionPolicy.createC(definitions).toOption.get
    val grants = if (capabilitygranted) Vector(_compile_capability, _test_capability, _test_only_capability, _fix_check_capability).map(ProcessExecutionGrant(_)) else Vector.empty
    val admission = ProcessExecutionAdmission.forComponentsC(policy, Map(_owner -> grants)).toOption.get
    val profile = ProcessExecutionTestProfile(Map(_compile_capability -> result, _test_capability -> result,
      _test_only_capability -> result, _fix_check_capability -> result))
    val context = _context(if (workspaceinstalled) Some(workspace) else None,
      if (processinstalled) Some(admission) else None, profile, owner, driverinstalled, driver)
    Fixture(root, SbtTarget(workspaceid), result, workspace, definitions, policy, admission, profile, context)
  }

  private def _context(
    workspace: Option[WorkspaceExecutionAdmission],
    admission: Option[ProcessExecutionAdmission],
    profile: ProcessExecutionTestProfile,
    owner: ComponentId,
    driverinstalled: Boolean = true,
    driver: Option[ProcessExecutionDriver] = None
  ): ExecutionContext = {
    val base = Files.createDirectories(Paths.get("target", "sbt-execution-dsl-spec", "workareas").toAbsolutePath)
    val space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(
      WorkAreaId("sbt_spec"), WorkArea.Limit(None, None, None), base
    )))
    GlobalContext.set(GlobalContext(space))
    val execution = ExecutionContext.create()
    val runtime = ScopeContext(ScopeKind.Runtime, "sbt-spec", None, execution.observability,
      processexecutiondriveroption = if (driverinstalled) driver.orElse(Some(profile.driver)) else None,
      processexecutionadmissionoption = admission,
      workspaceExecutionAdmissionOption = workspace)
    val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
    val scope = Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown)
      .createChildScope(ScopeKind.Service, "build").createChildScope(ScopeKind.Action, "test")
    execution.withScope(scope)
  }

  private def _result(termination: ProcessExecutionTermination): ProcessExecutionResult =
    ProcessExecutionResult(termination,
      ProcessExecutionCapture(Vector(1.toByte, 2.toByte), 2L, truncated = true),
      ProcessExecutionCapture(Vector(3.toByte, 4.toByte, 5.toByte), 3L, truncated = false),
      Vector.empty, 17L, "project-build")

  private def _admission_events(invocation: String, selected: (String, String)): Array[Byte] = {
    val bytes = new java.io.ByteArrayOutputStream()
    Using.resource(new java.io.DataOutputStream(bytes)) { stream =>
      stream.writeUTF("cncf.sbt.admission.events.v2")
      stream.writeUTF(invocation)
      stream.writeInt(1)
      stream.writeUTF(selected._1)
      stream.writeUTF(selected._2)
      stream.writeInt(1)
      stream.writeUTF(selected._1)
      stream.writeUTF(selected._2)
      stream.writeUTF("Success")
      stream.writeBoolean(true)
    }
    bytes.toByteArray
  }

  private def _close(root: Path): Unit =
    Using.resource(Files.walk(root)) { stream =>
      stream.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(path => Files.deleteIfExists(path))
    }
}

/*
 * @since   Oct. 15, 2026
 * @version Dec. 31, 2026
 */
object SbtExecutionDslSpec {
  final case class CallerContext(session: String, step: String, attempt: Int)

  object ContextCodec extends ProcessCompletionContextCodec[CallerContext] {
    def schema: String = "test.caller-context.v1"

    def encode(value: CallerContext): Consequence[Json] =
      Consequence.success(Json.obj("session" -> Json.fromString(value.session),
        "step" -> Json.fromString(value.step), "attempt" -> Json.fromInt(value.attempt)))

    def decode(value: Json): Consequence[CallerContext] = Consequence {
      val cursor = value.hcursor
      CallerContext(cursor.get[String]("session").fold(throw _, identity),
        cursor.get[String]("step").fold(throw _, identity), cursor.get[Int]("attempt").fold(throw _, identity))
    }

    override def decodeLegacy(value: JsonObject): Consequence[CallerContext] = decode(Json.fromJsonObject(value))
  }

  // Qualification-only comparison: production evidence and its original ordered inputs stay unchanged.
  private[action] def _compiler_bsp_classpath_comparison(
    compilerclasspath: Vector[String], bspclasspath: Vector[String],
    compileroutput: Vector[Int], bspoutput: Vector[Int], coldoutputverified: Boolean
  ): Option[String] = {
    if (bspclasspath == compilerclasspath) Some("exact-ordered-classpath")
    else if (coldoutputverified && compileroutput.size == 1 && bspoutput.size <= 1) {
      val compilerrest = compilerclasspath.patch(compileroutput.head, Vector.empty[String], 1)
      val bsprest = bspoutput.headOption.fold(bspclasspath)(position => bspclasspath.patch(position, Vector.empty[String], 1))
      if (compilerrest != bsprest) None
      else if (bspoutput.isEmpty) Some("compiler-only-cold-physical-own-output")
      else Some("cold-physical-own-output-repositioned")
    } else None
  }

  private final case class Fixture(
    root: Path,
    target: SbtTarget,
    result: ProcessExecutionResult,
    workspace: WorkspaceExecutionAdmission,
    definitions: Vector[ProcessProgramDefinition],
    policy: ProcessExecutionPolicy,
    admission: ProcessExecutionAdmission,
    profile: ProcessExecutionTestProfile,
    context: ExecutionContext
  )
}

private final class SbtDslBehavior(val behaviorCore: Behavior.Core) extends Behavior {
  def testCompileAttempt(target: SbtTarget) = sbt_test_compile_attempt(target)
  def publishLocalAttempt(target: SbtTarget) = sbt_publish_local_attempt(target)
  def compile(target: SbtTarget) = sbt_compile(target)
  def test(target: SbtTarget) = sbt_test(target)
  def testOnly(target: SbtTarget) = sbt_test_only(target)
  def fixCheck(target: SbtTarget) = sbt_fix_check(target)
  def compileAttempt(target: SbtTarget) = sbt_compile_attempt(target)
  def testAttempt(target: SbtTarget) = sbt_test_attempt(target)
  def testAttempt(target: SbtTarget, scope: SbtTestScope) = sbt_test_attempt(target, scope)
  def testOnlyAttempt(target: SbtTarget) = sbt_test_only_attempt(target)
  def fixCheckAttempt(target: SbtTarget) = sbt_fix_check_attempt(target)
  def failAfterDurable[C](target: SbtTarget, operation: SbtOperation, executionId: ProcessExecutionId,
    candidateIdentity: String, callerContext: Option[C])(using ProcessCompletionContextCodec[C]) =
    sbt_exec_durable_attempt(target, operation, executionId, candidateIdentity, callerContext).flatMap {
      case SbtDurableExecutionAttempt.Observed(_) =>
        exec_from[ProcessCompletionState[C]](Consequence.serviceUnavailable("Fixture interrupts before the caller receives the result"))
      case SbtDurableExecutionAttempt.PreLaunchRejected(conclusion) =>
        exec_from[ProcessCompletionState[C]](Consequence.Failure(conclusion))
      case SbtDurableExecutionAttempt.Uncertain(_, conclusion) =>
        exec_from[ProcessCompletionState[C]](Consequence.Failure(conclusion))
    }
  def saveCompletion[C](executionId: ProcessExecutionId, result: ProcessExecutionResult, callerContext: Option[C])(
    using ProcessCompletionContextCodec[C]
  ) = process_save_completion(executionId, result, callerContext)
  def completion[C](executionId: StoredProcessExecutionId)(using ProcessCompletionContextCodec[C]) =
    process_completion[C](executionId)
  def outputRange(executionId: StoredProcessExecutionId, stream: ProcessExecutionStream, offset: Long, length: Int) =
    process_output_range(executionId, stream, offset, length)
  def generic(request: ProcessExecutionRequest) = process_exec(request)
}

/** Explicit bounded live qualification; never part of ordinary test discovery.
 * @since   Dec. 12, 2026
 * @version Dec. 31, 2026
 */
@org.scalatest.tags.Slow
final class SbtCompilerEvidenceLiveSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "Real typed failed compiler evidence" should {
    "retain same-invocation inputs and compare separately to live BSP on disposable Scala 2 and 3 worktrees" in {
      Given("an explicitly provisioned V10 plan and two disposable worktrees, without a compiler-evidence plugin")
      val manifestpath = Paths.get(sys.props.get("cncf.spec.sbt-compiler-evidence-fixture")
        .orElse(sys.env.get("CNCF_SBT_COMPILER_EVIDENCE_FIXTURE"))
        .getOrElse(fail("An explicit compiler-evidence qualification manifest is required")))
      manifestpath.isAbsolute shouldBe true
      val manifest = io.circe.parser.parse(Files.readString(manifestpath)).toOption.get.hcursor
      val resolvedoutput = manifest.get[Option[Boolean]]("resolvedOutputQualification").toOption.get.contains(true)
      val plan = RuntimeProcessExecutionPlanCodec.decode(ConfigurationValue.StringValue(
        Files.readString(Paths.get(manifest.get[String]("plan").toOption.get)))).toOption.get
      val ids = manifest.get[Vector[String]]("workspaceIds").toOption.get.map(WorkspaceId.parseC(_).toOption.get)
      ids.size shouldBe 2
      ids.distinct.size shouldBe 2
      val roots = ids.map(id => plan.workspaceAdmissionOption.get.bindingC(id).toOption.get.workingDirectoryC.toOption.get)
      val targetroot = Paths.get("target").toAbsolutePath.toRealPath()
      roots.foreach { root =>
        root.startsWith(targetroot) shouldBe true
        Files.readString(root.resolve(".cncf-scala-tool-fixture")).trim shouldBe "CNCF-P34-HARMLESS"
        Files.isRegularFile(root.resolve(".git")) shouldBe true
      }
      roots.distinct.size shouldBe 2
      val base = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "sbt-compiler-evidence-live-spec").toAbsolutePath), "run-")
      val productclass = classOf[SbtExecutionResult]
      val classresource = "/" + productclass.getName.replace('.', '/') + ".class"
      val classbytes = Using.resource(Option(productclass.getResourceAsStream(classresource)).getOrElse(
        fail("Product class bytes are unavailable")))(_.readAllBytes())
      val product = io.circe.Json.obj("className" -> io.circe.Json.fromString(productclass.getName),
        "codeSource" -> io.circe.Json.fromString(Option(productclass.getProtectionDomain.getCodeSource)
          .map(_.getLocation.toExternalForm).getOrElse(fail("Product CodeSource is unavailable"))),
        "classSha256" -> io.circe.Json.fromString(java.security.MessageDigest.getInstance("SHA-256")
          .digest(classbytes).iterator.map(b => f"${b & 255}%02x").mkString))
      val driver = new LocalProcessExecutionDriver()
      val auditreceipts = scala.collection.mutable.ArrayBuffer.empty[ProcessExecutionResult]
      val receipts = scala.collection.mutable.ArrayBuffer.empty[io.circe.Json]
      val recordingdriver = new ProcessExecutionDialogueDriver {
        def safeIdentity: String = driver.safeIdentity
        def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] =
          _record_start_c(execution, driver.startC(execution))
        override def startC(execution: ResolvedProcessExecution, workArea: ProcessExecutionWorkArea): Consequence[ProcessExecutionHandle] =
          _record_start_c(execution, driver.startC(execution, workArea))
        def startDialogueC(execution: ResolvedProcessExecution, workArea: ProcessExecutionWorkArea): Consequence[ProcessExecutionDialogueHandle] =
          driver.startDialogueC(execution, workArea)

        private def _record_start_c(execution: ResolvedProcessExecution,
          started: Consequence[ProcessExecutionHandle]): Consequence[ProcessExecutionHandle] =
          if (!execution.effectiveArguments.contains("cncfAuditCompilerResources")) started
          else started.map { handle =>
            new ProcessExecutionHandle {
              private var _recorded = false
              def cancelC: Consequence[Unit] = handle.cancelC
              def awaitC: Consequence[ProcessExecutionResult] = handle.awaitC.map { result =>
                if (!_recorded) {
                  auditreceipts += result
                  _recorded = true
                }
                result
              }
            }
          }
      }
      val space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(WorkAreaId("sbt_compiler_live"),
        WorkArea.Limit(None, None, None), Files.createDirectory(base.resolve("areas")))))
      GlobalContext.set(GlobalContext(space))
      val execution = ExecutionContext.create()
      val runtime = ScopeContext(ScopeKind.Runtime, "sbt-compiler-live", None, execution.observability,
        processexecutiondriveroption = Some(recordingdriver), processexecutionadmissionoption = Some(plan.admission),
        workspaceExecutionAdmissionOption = plan.workspaceAdmissionOption)
      val owner = ComponentId(manifest.get[String]("component").toOption.get)
      val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
      val context = execution.withScope(Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown)
        .createChildScope(ScopeKind.Service, "qualification").createChildScope(ScopeKind.Action, "compiler-evidence"))
      def _run_c_[A](operation: UnitOfWorkOp[A]): Consequence[A] = {
        val auditstart = auditreceipts.size
        val uow = new UnitOfWork(context)
        try new UnitOfWorkInterpreter(uow).interpret(operation)
        finally {
          try uow.dispose()
          finally if (auditreceipts.size > auditstart && receipts.nonEmpty) {
            val captured = auditreceipts.iterator.drop(auditstart).map(_capture_).toVector
            receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("resolvedOutput" -> io.circe.Json.obj(
              "resourceAuditAttempts" -> io.circe.Json.arr(captured*))))
          }
        }
      }
      def _run_[A](operation: UnitOfWorkOp[A]): A = _run_c_(operation) match {
        case Consequence.Success(value) => value
        case Consequence.Failure(conclusion) =>
          val facets = conclusion.cause.descriptor.facets
          val policy = facets.collectFirst { case Descriptor.Facet.Policy(value) => value }
          val actual = facets.collectFirst { case Descriptor.Facet.Actual(value: String) => value }
          val detail = Vector(policy, actual, conclusion.cause.getMessage).flatten
            .filter(text => text.length <= 128 && text.matches("[A-Za-z0-9._ -]+"))
          val reason = (Vector("status=" + conclusion.status.webCode.code) ++ detail).mkString(" ")
          fail(s"Typed ${operation.getClass.getSimpleName} did not return ($reason)")
      }
      def _capture_(native: ProcessExecutionResult): io.circe.Json = io.circe.Json.obj(
        "termination" -> io.circe.Json.fromString(native.termination.toString), "program" -> io.circe.Json.fromString(native.safeProgramIdentity),
        "stdoutBase64" -> io.circe.Json.fromString(java.util.Base64.getEncoder.encodeToString(native.stdout.content.toArray)),
        "stderrBase64" -> io.circe.Json.fromString(java.util.Base64.getEncoder.encodeToString(native.stderr.content.toArray)),
        "stdoutByteCount" -> io.circe.Json.fromLong(native.stdout.byteCount), "stderrByteCount" -> io.circe.Json.fromLong(native.stderr.byteCount),
        "stdoutTruncated" -> io.circe.Json.fromBoolean(native.stdout.truncated), "stderrTruncated" -> io.circe.Json.fromBoolean(native.stderr.truncated),
        "elapsedMillis" -> io.circe.Json.fromLong(native.elapsedMillis))
      def _observe_cache_(root: Path, relative: WorkspaceRelativePath): io.circe.Json = {
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        val path = Paths.get(relative.value).iterator.asScala.foldLeft(root) { (parent, name) =>
          val child = parent.resolve(name)
          Files.isSymbolicLink(child) shouldBe false
          child
        }
        if (Files.notExists(path, nofollow)) io.circe.Json.Null
        else {
          val observed = Files.readAttributes(path, classOf[java.nio.file.attribute.BasicFileAttributes], nofollow)
          observed.isRegularFile shouldBe true
          observed.size should be <= (16L * 1024 * 1024)
          io.circe.Json.obj(
            "sha256" -> io.circe.Json.fromString(SbtCompilerCapture.fileIdentity(path).sha256),
            "bytes" -> io.circe.Json.fromLong(observed.size),
            "modified" -> io.circe.Json.fromString(observed.lastModifiedTime.toString),
            "fileKey" -> Option(observed.fileKey).fold(io.circe.Json.Null)(key => io.circe.Json.fromString(key.toString)))
        }
      }
      try {
        val cases = manifest.get[Vector[io.circe.Json]]("cases").toOption.get
        cases.size should be >= (if (resolvedoutput) 1 else 6)
        cases.zipWithIndex.foreach { case (entry, index) =>
          val selected = entry.hcursor
          val workspaceindex = selected.get[Int]("workspaceIndex").toOption.getOrElse(0)
          val root = roots(workspaceindex)
          val id = ids(workspaceindex)
          val buildfailure = selected.get[Boolean]("buildFailure").toOption.getOrElse(false)
          val path = if (buildfailure) root.resolve("build.sbt") else root.resolve(selected.get[String]("source").toOption.get)
          path.normalize.startsWith(root) shouldBe true
          val operation = SbtOperation.valueOf(selected.get[String]("operation").toOption.get)
          val testscope = if (selected.get[Boolean]("admission").toOption.contains(true)) SbtTestScope.Admission
            else SbtTestScope.Full
          val suites = selected.get[Vector[String]]("suiteClasses").toOption
          val quickfix = selected.get[String]("metalsActionTitle").toOption
          val needsPreparation = selected.get[Boolean]("expectMetaBuildPreparation").toOption.contains(true)
          val setup = selected.get[Boolean]("prepareMetaBuild").toOption.contains(true)
          if (setup) {
            import org.goldenport.cncf.processexecution.{MetalsPreparationDisposition, MetalsPreparationTarget}
            val setupWorkspace = ScalaToolWorkspaceTarget(id, "metals-preparation-fixture-" + index)
            val profile = manifest.get[String]("profile").toOption.get
            def prepare() = {
              val reference = _run_(UnitOfWorkOp.ScalaToolBind(setupWorkspace))
              _run_(UnitOfWorkOp.MetalsPrepare(MetalsPreparationTarget(reference, profile)))
            }
            locally {
              val typed = MetalsPreparationTarget(_run_(UnitOfWorkOp.ScalaToolBind(setupWorkspace)), profile)
              _run_c_(UnitOfWorkOp.ScalaToolExec(typed, ScalaToolOperation.MetalsPrepare)).isSuccess shouldBe false
              _run_(UnitOfWorkOp.ScalaToolExecAttempt(typed, ScalaToolOperation.MetalsPrepare)) shouldBe
                a[ScalaToolExecutionAttempt.AdmissionRejected]
              ScalaToolLocalPaths.hasSbtMetalsMetaBuild(root) shouldBe false
              val prepared = prepare()
              Files.writeString(base.resolve("metals-setup-" + index + ".json"), io.circe.Json.obj(
                "disposition" -> io.circe.Json.fromString(prepared.disposition.toString),
                "reason" -> io.circe.Json.fromString(prepared.reason),
                "conclusion" -> prepared.conclusion.fold(io.circe.Json.Null)(value => io.circe.Json.fromString(value.show)),
                "created" -> io.circe.Json.arr(prepared.created.map(file => io.circe.Json.obj(
                  "path" -> io.circe.Json.fromString(file.path.value), "sha256" -> io.circe.Json.fromString(file.sha256)))*),
                "native" -> prepared.processResult.fold(io.circe.Json.Null)(_capture_)).spaces2)
              prepared.disposition shouldBe MetalsPreparationDisposition.Prepared
              prepared.requiresFreshCompilerEvidence shouldBe true
              prepared.created.map(_.path.value) shouldBe Vector("project/metals.sbt", "project/project/metals.sbt")
              prepared.processResult.get.termination shouldBe ProcessExecutionTermination.Exited(0)
              val warm = prepare()
              warm.disposition shouldBe MetalsPreparationDisposition.AlreadyPrepared
              warm.created shouldBe empty
              warm.processResult shouldBe None
              val userFile = root.resolve("project/metals.sbt")
              val generated = Files.readAllBytes(userFile)
              val userBytes = generated ++ "\n// bounded authored config control\n".getBytes(UTF_8)
              Files.write(userFile, userBytes)
              try {
                val conflict = prepare()
                conflict.disposition shouldBe MetalsPreparationDisposition.Refused
                conflict.reason shouldBe "metals-sbt-meta-build-existing-content-differs"
                conflict.processResult shouldBe None
                conflict.created shouldBe empty
                Files.readAllBytes(userFile).toVector shouldBe userBytes.toVector
              } finally Files.write(userFile, generated)
            }
          }
          quickfix.foreach { _ =>
            ScalaToolLocalPaths.hasSbtMetalsMetaBuild(root) shouldBe !needsPreparation
          }
          val outputscope = Option.when(resolvedoutput) {
            buildfailure shouldBe false
            selected.get[String]("disposition").toOption.get shouldBe "Authoritative"
            val output = WorkspaceRelativePath.parseC(selected.get[String]("expectedOutputDirectory").toOption.get).toOption.get
            val cache = WorkspaceRelativePath.parseC(selected.get[String]("expectedCachePath").toOption.get).toOption.get
            cache.value.startsWith(output.value + "/") shouldBe true
            (output, cache)
          }
          val protectedresource = selected.get[Option[String]]("protectedResourcePath").toOption.get.map { value =>
            val resource = WorkspaceRelativePath.parseC(value).toOption.get
            val output = outputscope.getOrElse(fail("The declared-resource case requires resolved output qualification"))._1
            resource.value.startsWith(output.value + "/") shouldBe true
            Files.isRegularFile(root.resolve(resource.value), java.nio.file.LinkOption.NOFOLLOW_LINKS) shouldBe true
            resource
          }
          val generatorsentinels = selected.get[Option[Vector[String]]]("generatorSentinels").toOption.flatten
            .getOrElse(Vector.empty).map(value => root.resolve(WorkspaceRelativePath.parseC(value).toOption.get.value))
          generatorsentinels.foreach(path => Files.exists(path) shouldBe false)
          val coldoutput = selected.get[String]("coldClassesDirectory").toOption.map { relative =>
            val value = Paths.get(relative)
            value.isAbsolute shouldBe false
            val output = root.resolve(value).normalize
            output.startsWith(root) shouldBe true
            output.getFileName.toString shouldBe "test-classes"
            root.relativize(output).iterator.asScala.exists(_.toString == "target") shouldBe true
            var physical = root
            root.relativize(output).iterator.asScala.foreach { name =>
              physical = physical.resolve(name)
              Files.isSymbolicLink(physical) shouldBe false
            }
            output
          }
          if (operation == SbtOperation.TestCompile && selected.get[String]("sourceSet").toOption.contains("Test"))
            coldoutput.isDefined shouldBe true
          val original = Files.readAllBytes(path)
          val addition = if (buildfailure) "\nthrow new RuntimeException(\"CNCF bounded bad-build fixture\")\n"
            else if (quickfix.nonEmpty) "\nobject CncfBoundedCompileFailure { val value: AtomicInteger = null }\n"
            else "\nobject CncfBoundedCompileFailure { val value: Int = \"not-an-int\" }\n"
          val outputbackup = base.resolve("cold-output-" + index)
          var outputparked = false
          var coldstarted = false
          try {
            coldoutput.foreach { output =>
              if (Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                Files.isDirectory(output, java.nio.file.LinkOption.NOFOLLOW_LINKS) shouldBe true
                Files.move(output, outputbackup)
                outputparked = true
              }
              Files.notExists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS) shouldBe true
              coldstarted = true
            }
            Files.write(path, original ++ addition.getBytes(UTF_8))
            val target = SbtTarget(id, testScope = testscope, compilerEvidenceRequested = true, suiteClasses = suites)
            val cachebefore = outputscope.map { case (_, cache) => _observe_cache_(root, cache) }
            When("the ordinary typed operation actually fails once on the selected candidate bytes")
            val result = _run_(UnitOfWorkOp.SbtExecAttempt(target, operation)) match {
              case SbtExecutionAttempt.Observed(value) => value
              case other => fail("Real compile did not return an observed native result: " + other)
            }
            val evidence = result.compilerEvidence.get
            val sidecar = result.compilerEvidenceJson.get
            val cacheafter = outputscope.map { case (_, cache) => _observe_cache_(root, cache) }
            val native = io.circe.Json.obj("case" -> entry, "root" -> io.circe.Json.fromString(root.toString),
              "native" -> _capture_(result.processResult), "compilerEvidence" -> io.circe.parser.parse(sidecar).toOption.get,
              "coldOutput" -> coldoutput.map(output => io.circe.Json.obj(
                "path" -> io.circe.Json.fromString(output.toString), "absentBeforeInvocation" -> io.circe.Json.fromBoolean(coldstarted),
                "existingOutputParked" -> io.circe.Json.fromBoolean(outputparked))).getOrElse(io.circe.Json.Null))
            val row = outputscope.fold(native) { case (output, cache) =>
              native.deepMerge(io.circe.Json.obj("resolvedOutput" -> io.circe.Json.obj(
                "directory" -> io.circe.Json.fromString(output.value), "cachePath" -> io.circe.Json.fromString(cache.value),
                "provedDirectories" -> io.circe.Json.arr(evidence.outputScope.toVector.flatMap(_.outputDirectories).map(io.circe.Json.fromString)*),
                "beforeCompile" -> cachebefore.get, "afterCompile" -> cacheafter.get)))
            }
            receipts += row
            Then("the failed process and diagnostic capture remain visible and sidecar retention preserves exact evidence")
            result.outcome shouldBe a[SbtExecutionOutcome.Failed]
            result.processResult.stdout.truncated shouldBe false
            result.processResult.stderr.truncated shouldBe false
            SbtCompilerEvidence.decodeRetainedC(sidecar, result.processResult).toOption shouldBe Some(evidence)
            evidence.disposition.toString shouldBe selected.get[String]("disposition").toOption.get
            outputscope.foreach { case (output, _) =>
              evidence.outputScope.get.outputDirectories should contain (output.value)
              cacheafter.get should not be (io.circe.Json.Null)
              cacheafter should not be (cachebefore)
            }
            if (evidence.disposition == SbtCompilerEvidenceDisposition.Authoritative) {
              val compiler = evidence.configurations.head
              compiler.projectId shouldBe selected.get[String]("projectId").toOption.get
              compiler.sourceSet shouldBe selected.get[String]("sourceSet").toOption.get.toLowerCase
              compiler.scalaVersion shouldBe selected.get[String]("scalaVersion").toOption.get
              evidence.diagnostics.exists(_.source.path == path.toRealPath().toString) shouldBe true
              SbtCompilerEvidence.verifyWorkspaceC(context, id, evidence).isSuccess shouldBe true
              SbtCompilerEvidence.verifyWorkspaceC(context, ids(1 - workspaceindex), evidence).isSuccess shouldBe false
              When("a separate live BSP operation discovers the still-failing source without replacing the compiler receipt")
              val workspace = ScalaToolWorkspaceTarget(id, "failed-compile-candidate-" + index)
              val reference = if (evidence.outputScope.nonEmpty)
                _run_(UnitOfWorkOp.ScalaToolBindCompilerEvidence(workspace, evidence, result.processResult))
              else _run_(UnitOfWorkOp.ScalaToolBind(workspace))
              reference.digest shouldBe evidence.candidateDigest
              outputscope.foreach { _ =>
                val audit = reference.compilerResourceAudit.getOrElse(fail("Resolved output binding did not retain the resource audit receipt"))
                Then("the resolved output binding retains the successful native resource audit")
                audit.termination shouldBe ProcessExecutionTermination.Exited(0)
                receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("resolvedOutput" -> io.circe.Json.obj(
                  "resourceAudit" -> _capture_(audit))))
              }
              if (evidence.outputScope.isEmpty) reference.compilerResourceAudit shouldBe None
              When("a live BSP operation discovers the admitted source")
              val source = WorkspaceRelativePath.parseC(root.relativize(path).toString).toOption.get
              val bsp = _run_(UnitOfWorkOp.ScalaToolExecAttempt(ScalaToolBspDiscoveryTarget(reference,
                manifest.get[String]("profile").toOption.get, source), ScalaToolOperation.BspTargetDiscovery)) match {
                case ScalaToolExecutionAttempt.Observed(value) => value
                case other => fail("Live BSP did not return an actual terminal result: " + other)
              }
              val discovered = bsp.targetDiscovery.get
              def _failure_(failure: Option[Conclusion]): io.circe.Json = failure.fold(io.circe.Json.Null) { value =>
                val detail = value.cause.descriptor.facets.collectFirst { case Descriptor.Facet.Actual(text: String) => text }
                io.circe.Json.obj("summary" -> io.circe.Json.fromString(value.show),
                  "detail" -> detail.fold(io.circe.Json.Null)(io.circe.Json.fromString))
              }
              val bspjson = io.circe.Json.obj("disposition" -> io.circe.Json.fromString(discovered.disposition.toString),
                "reason" -> io.circe.Json.fromString(bsp.observation.reason),
                "workspaceComparisonFailure" -> _failure_(bsp.workspaceComparisonFailure),
                "protocolFailure" -> _failure_(bsp.protocolFailure),
                "sourceUri" -> io.circe.Json.fromString(discovered.sourceUri),
                "processReceipts" -> io.circe.Json.arr(bsp.processReceipts.map(_capture_)*),
                "candidates" -> io.circe.Json.arr(discovered.candidates.map(c => io.circe.Json.obj(
                  "targetUri" -> io.circe.Json.fromString(c.buildTargetUri), "displayName" -> io.circe.Json.fromString(c.displayName),
                  "sourceSet" -> io.circe.Json.fromString(c.sourceSet.toString), "scalaVersion" -> io.circe.Json.fromString(c.scalaVersion),
                  "options" -> io.circe.Json.arr(c.compilerOptions.map(io.circe.Json.fromString)*),
                  "classpath" -> io.circe.Json.arr(c.classpath.map(io.circe.Json.fromString)*)))*))
              receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("bsp" -> bspjson))
              outputscope.foreach { case (_, cache) =>
                receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("resolvedOutput" -> io.circe.Json.obj(
                  "afterBsp" -> _observe_cache_(root, cache), "bspTermination" -> io.circe.Json.fromString(bsp.processResult.termination.toString))))
                bsp.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
                discovered.selection should not be empty
              }
              Then("BSP and the original failure agree on compiler inputs with any verified cold own-output adjustment retained explicitly")
              discovered.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unique
              val bspcompiler = discovered.candidates.head
              bspcompiler.sourceSet.toString.toLowerCase shouldBe compiler.sourceSet
              bspcompiler.scalaVersion shouldBe compiler.scalaVersion
              bspcompiler.compilerOptions shouldBe compiler.scalacOptions
              val bspclasspath = bspcompiler.classpath.map(value =>
                if (value.startsWith("file:")) Paths.get(java.net.URI.create(value)).toString else Paths.get(value).toString)
              val compilerclasspath = compiler.classpath.map(_.path)
              val output = SbtCompilerCapture.canonicalPath(Paths.get(compiler.classesDirectory))
              def _own_output_(paths: Vector[String]): Vector[Int] = paths.zipWithIndex.collect {
                case (value, position) if SbtCompilerCapture.canonicalPath(Paths.get(value)) == output => position
              }
              val bspoutput = _own_output_(bspclasspath)
              val compileroutput = _own_output_(compilerclasspath)
              val absentoutput = compileroutput.size == 1 &&
                compiler.classpath(compileroutput.head).sha256 == SbtCompilerCapture.absentClasspathSha256
              // BSP may initialize the directory: verify the same retained absence still denotes only
              // absence or an empty nonsymlink own output, as well as unchanged candidate and dependencies.
              val workspaceverified = SbtCompilerEvidence.verifyWorkspaceC(context, id, evidence).isSuccess
              workspaceverified shouldBe true
              protectedresource.foreach { resource =>
                val resourcepath = root.resolve(resource.value)
                val bytes = Files.readAllBytes(resourcepath)
                When("a resource declared inside the resolved output changes")
                try {
                  Files.write(resourcepath, bytes ++ "\nchanged input\n".getBytes(UTF_8))
                  Then("the generated output scope still refuses changes to that declared input")
                  SbtCompilerEvidence.verifyWorkspaceC(context, id, evidence).isSuccess shouldBe false
                } finally Files.write(resourcepath, bytes)
                receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("resolvedOutput" -> io.circe.Json.obj(
                  "protectedResourcePath" -> io.circe.Json.fromString(resource.value),
                  "changedResourceRejected" -> io.circe.Json.True)))
              }
              generatorsentinels.foreach(path => Files.exists(path) shouldBe false)
              if (generatorsentinels.nonEmpty)
                receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("resolvedOutput" -> io.circe.Json.obj(
                  "generatorsUnstarted" -> io.circe.Json.True)))
              SbtCompilerEvidence.matchesBspClasspathC(compiler, bspcompiler.classpath).toOption shouldBe Some(true)
              val comparison = if (compilerclasspath == bspclasspath) "exact-ordered-classpath"
                else "ordered-dependencies-own-output-separated"
              receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("classpathComparison" -> io.circe.Json.obj(
                "kind" -> io.circe.Json.fromString(comparison), "physicalClassesDirectory" -> io.circe.Json.fromString(output.toString),
                "compiler" -> io.circe.Json.arr(compilerclasspath.map(io.circe.Json.fromString)*),
                "bsp" -> io.circe.Json.arr(bspclasspath.map(io.circe.Json.fromString)*),
                "bspRaw" -> io.circe.Json.arr(bspcompiler.classpath.map(io.circe.Json.fromString)*),
                "ownOutputDelta" -> io.circe.Json.obj(
                  "compilerIndexes" -> io.circe.Json.arr(compileroutput.map(io.circe.Json.fromInt)*),
                  "bspIndexes" -> io.circe.Json.arr(bspoutput.map(io.circe.Json.fromInt)*),
                  "observedOutputSha256" -> compileroutput.headOption.map(position =>
                    io.circe.Json.fromString(compiler.classpath(position).sha256)).getOrElse(io.circe.Json.Null),
                  "authoritativeAbsentOutput" -> io.circe.Json.fromBoolean(absentoutput),
                  "workspaceVerifiedAfterBsp" -> io.circe.Json.fromBoolean(workspaceverified),
                  "adjusted" -> io.circe.Json.fromBoolean(comparison != "exact-ordered-classpath")))))
              bspcompiler.displayName shouldBe selected.get[String]("displayName").toOption.get
              quickfix.foreach { title =>
                val diagnostic = evidence.diagnostics.find(_.message.contains("Not found: type AtomicInteger")).get
                val line = diagnostic.line.get - 1
                val column = Files.readAllLines(path, UTF_8).get(line).indexOf("AtomicInteger")
                column should be >= 0
                val range = ScalaToolRange(ScalaToolPosition(line, column),
                  ScalaToolPosition(line, column + "AtomicInteger".length))
                val metals = discovered.selection.get.metalsTargetC(ScalaToolDiagnostic(range, diagnostic.message)).toOption.get
                val applytarget = ScalaToolApplyTarget(metals, Vector(source), Some(title))
                _run_(UnitOfWorkOp.ScalaToolExecAttempt(applytarget, ScalaToolOperation.MetalsApply)) match {
                  case ScalaToolExecutionAttempt.AdmissionRejected(_, _, conclusion) if needsPreparation =>
                    val reason = conclusion.show
                    reason should include("metals-sbt-meta-build-preparation-required")
                    ScalaToolLocalPaths.hasSbtMetalsMetaBuild(root) shouldBe false
                    SbtCompilerEvidence.verifyWorkspaceC(context, id, evidence).isSuccess shouldBe true
                    receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("metals" -> io.circe.Json.obj(
                      "reason" -> io.circe.Json.fromString(reason), "processReceipts" -> io.circe.Json.arr())))
                  case ScalaToolExecutionAttempt.Observed(applied) if !needsPreparation =>
                    receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("metals" -> io.circe.Json.obj(
                      "reason" -> io.circe.Json.fromString(applied.observation.reason),
                      "completeEffect" -> io.circe.Json.fromBoolean(applied.effectReceipt.exists(_.complete)),
                      "changedPaths" -> io.circe.Json.arr(applied.effectReceipt.toVector.flatMap(_.changes)
                        .map(change => io.circe.Json.fromString(change.path.value))*),
                      "protocolFailure" -> applied.protocolFailure.fold(io.circe.Json.Null)(value => io.circe.Json.fromString(value.show)),
                      "processReceipts" -> io.circe.Json.arr(applied.processReceipts.map(_capture_)*))))
                    applied.observation.reason shouldBe "applied-code-action"
                    applied.effectReceipt.get.complete shouldBe true
                    val changes = applied.effectReceipt.get.changes
                    changes.map(_.path) shouldBe Vector(source)
                    changes.head.postSha256 shouldBe Some(SbtCompilerCapture.fileIdentity(path).sha256)
                    Files.readString(path) should include("import java.util.concurrent.atomic.AtomicInteger")
                    val recompiled = _run_(UnitOfWorkOp.SbtExecAttempt(SbtTarget(id), SbtOperation.TestCompile)) match {
                      case SbtExecutionAttempt.Observed(value) => value
                      case other => fail("Recompile of the selected edit was not observed: " + other)
                    }
                    receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("recompile" -> _capture_(recompiled.processResult)))
                    recompiled.outcome shouldBe SbtExecutionOutcome.Succeeded
                  case other => fail("Unexpected real Metals attempt: " + other)
                }
              }
              if (quickfix.isEmpty) {
                val build = root.resolve("build.sbt")
                val oldbuild = Files.readAllBytes(build)
                val changedbuildrejected = try {
                  Files.write(build, oldbuild ++ "\n// bounded stale-build control\n".getBytes(UTF_8))
                  !SbtCompilerEvidence.verifyWorkspaceC(context, id, evidence).isSuccess
                } finally Files.write(build, oldbuild)
                changedbuildrejected shouldBe true
                Files.write(path, original)
                val changedsourceRejected = !SbtCompilerEvidence.verifyWorkspaceC(context, id, evidence).isSuccess
                changedsourceRejected shouldBe true
                // As-of retention still represents the original failure even after the candidate changes.
                val retained = SbtCompilerEvidence.decodeRetainedC(sidecar, result.processResult).toOption
                retained shouldBe Some(evidence)
                if (outputscope.nonEmpty)
                  receipts(receipts.size - 1) = receipts.last.deepMerge(io.circe.Json.obj("resolvedOutput" -> io.circe.Json.obj(
                    "changedBuildRejected" -> io.circe.Json.fromBoolean(changedbuildrejected),
                    "changedSourceRejected" -> io.circe.Json.fromBoolean(changedsourceRejected),
                    "readbackAfterChange" -> io.circe.Json.fromBoolean(retained.contains(evidence)))))
              }
            }
          } finally {
            try Files.write(path, original)
            finally if (coldstarted || outputparked) coldoutput.foreach { output =>
              if (Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                Using.resource(Files.walk(output)) { stream =>
                  stream.iterator.asScala.toVector.sortBy(_.getNameCount).reverse.foreach(Files.delete(_))
                }
              }
              if (outputparked) Files.move(outputbackup, output)
            }
          }
        }
      } finally {
        Files.writeString(base.resolve("evidence.json"), io.circe.Json.obj("schema" -> io.circe.Json.fromString("cncf.sbt-compiler-live.v1"),
          "manifest" -> io.circe.Json.fromString(manifestpath.toString), "product" -> product,
          "cases" -> io.circe.Json.arr(receipts.toVector*)).spaces2)
        driver.close()
      }
      driver.terminationConfirmed shouldBe true
    }
  }
}
