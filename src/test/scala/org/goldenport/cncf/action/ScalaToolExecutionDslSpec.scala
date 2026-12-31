/**
 * @since   Dec. 11, 2026
 * @version Dec. 31, 2026
 */
package org.goldenport.cncf.action

import java.nio.file.{Files, Path, Paths}
import java.nio.charset.StandardCharsets.UTF_8
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.observation.Descriptor
import org.goldenport.cncf.processexecution.*
import org.goldenport.cncf.unitofwork.*
import org.goldenport.cncf.workspace.*
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.workarea.{FileWorkArea, WorkArea, WorkAreaGroup, WorkAreaId, WorkAreaSpace}
import org.goldenport.protocol.Protocol
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

@org.goldenport.cncf.validation.annotation.ValidationSpecification(
  declaration = classOf[org.goldenport.cncf.validation.AdmissionTestDeclaration])
final class ScalaToolExecutionDslSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private def _supported(): Unit = {
    assume(Files.isExecutable(Paths.get("/usr/bin/sandbox-exec")), "Darwin confinement is required for local fixture execution")
    assume(Files.isExecutable(Paths.get("/usr/bin/python3")), "The local Python fixture prerequisite is required")
  }
  private def _path(text: String): WorkspaceRelativePath = WorkspaceRelativePath.parseC(text).toOption.get
  private val _diagnostic = ScalaToolDiagnostic(ScalaToolRange(ScalaToolPosition(0, 0), ScalaToolPosition(0, 6)), "fixture diagnostic")
  private def _observed(value: ScalaToolExecutionAttempt): ScalaToolExecutionResult = value match {
    case ScalaToolExecutionAttempt.Observed(result) => result
    case other => fail(s"Expected actual typed fixture observation, got $other")
  }
  private def _workspace_comparison_detail(result: ScalaToolExecutionResult): String =
    result.workspaceComparisonFailure.flatMap(_.cause.descriptor.facets.collectFirst {
      case Descriptor.Facet.Actual(text: String) => text
    }).getOrElse(fail("Expected structured workspace comparison evidence"))

  private def _fixture_resource_audit(): ProcessExecutionResult = {
    val empty = ProcessExecutionCapture(Vector.empty, 0L, false)
    ProcessExecutionResult(ProcessExecutionTermination.Exited(0), empty, empty, Vector.empty, 1L, "fixture-resource-audit")
  }

  private def _compiler_evidence(fixture: ScalaToolSpecFixture,
    receiptWorkspace: WorkspaceId): (SbtCompilerEvidence, ProcessExecutionResult) = {
    val root = fixture.root.toRealPath()
    val module = root.resolve("modules/consumer-input")
    val binding = WorkspaceBinding.createC(receiptWorkspace, root).toOption.get
    val original = ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(binding).toOption.get
    val scope = SbtCompilerOutputScope(original.digest, Vector("modules/consumer-input/target"), Vector.empty,
      ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(original).toOption.get)
    val projection = ScalaToolWorkspaceSnapshot.projectOutputScopeC(original, scope).toOption.get
    val invocation = "scope-v8:fixture-compiler-invocation"
    val operation = SbtOperation.Compile
    val configuration = SbtCompilerConfiguration("fixture-compiler-main", root.toUri.toString, "root",
      root.toString, "main", "3.3.8", Vector.empty, Vector.empty,
      Vector(SbtCompilerCapture.fileIdentity(root.resolve("src/main/scala/Main.scala"))),
      root.resolve("target/classes").toString)
    val diagnostic = SbtCompilerDiagnostic(configuration.identity, configuration.sources.head, Some(1), "fixture diagnostic")
    val anchor = SbtCompilerCapture.captureBindingToken(receiptWorkspace.print,
      SbtCompilerCaptureContext(invocation, root, Some(original)), operation)
    def _module_(identity: String, path: Path, source: Path): Json =
      Json.obj("build" -> Json.fromString(root.toUri.toString), "project" -> Json.fromString(identity),
        "base" -> Json.fromString(path.toString), "target" -> Json.fromString(path.resolve("target").toString),
        "protectedDirectories" -> Json.arr(Json.fromString(source.toString)))
    def _marker_(kind: String, value: Json): String = {
      val bytes = Json.obj("kind" -> Json.fromString(kind), "value" -> value, "binding" -> Json.fromString(anchor))
        .noSpaces.getBytes(UTF_8)
      s"CNCF-COMPILER-V1 $invocation " + java.util.Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)
    }
    val sourceDirectory = root.resolve("src/main/scala")
    val bytes = Vector(
      _marker_("layout", Json.arr(_module_("root", root, sourceDirectory), _module_("consumerInput", module, sourceDirectory))),
      _marker_("inputs", SbtCompilerEvidence.configurationJson(configuration)),
      _marker_("error", SbtCompilerEvidence.diagnosticJson(diagnostic))).mkString("\n").getBytes(UTF_8).toVector
    val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(1),
      ProcessExecutionCapture(bytes, bytes.size.toLong, false), ProcessExecutionCapture(Vector.empty, 0L, false),
      Vector.empty, 1L, "fixture-compile")
    val evidence = SbtCompilerEvidence(SbtCompilerEvidenceDisposition.Authoritative, "same-invocation-zinc-inputs-and-reporter",
      receiptWorkspace.print, root.toString, projection.digest, invocation, operation, Vector(configuration), Vector(diagnostic),
      SbtCompilerCapture.processDigest(process), Some(scope))
    evidence -> process
  }

  "Resolved Scalafmt execution" should {
    "reject an application-wrapped effective preview before any driver entry" in {
      Given("a preview-capable V10 host and a driver recording all attempted starts")
      var starts = 0
      val nostart = new ProcessExecutionDialogueDriver {
        def safeIdentity: String = "resolved-preview-no-start"
        def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = {
          starts += 1
          Consequence.serviceUnavailable("Unexpected start from read-only wrapped preview")
        }
        def startDialogueC(execution: ResolvedProcessExecution,
          workArea: ProcessExecutionWorkArea): Consequence[ProcessExecutionDialogueHandle] = {
          starts += 1
          Consequence.serviceUnavailable("Unexpected dialogue from read-only wrapped preview")
        }
      }
      val fixture = new ScalaToolSpecFixture(application = true, processDriver = Some(nostart))
      try {
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val selected = Vector(_path("src/main/scala/Main.scala"))
        val configuration = ScalafmtResolvedConfiguration.createC(reference, selected, "version=3.8.6\n".getBytes(UTF_8).toVector).toOption.get
        val target = ScalafmtEffectivePreviewTarget(reference, "local", selected, configuration)
        val wrapped = ScalaToolApplyTarget(target, selected)
        When("an application wrapper is offered to the read-only operation")
        Vector(wrapped, ScalaToolApplyTarget(wrapped, selected)).foreach { intent =>
          fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(intent, ScalaToolOperation.ScalafmtEffectivePreview)) shouldBe
            a[ScalaToolExecutionAttempt.AdmissionRejected]
        }
        Then("no child starts and the original candidate snapshot remains valid")
        starts shouldBe 0
        ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      } finally fixture.close()
    }

    "preview through a separately granted direct operation and apply the same exact configuration without Python" in {
      Given("a no-Python V10 host, selected source preimages and a conflicting checked-in formatter policy")
      val fixture = new ScalaToolSpecFixture(application = true)
      try {
        val path = _path("src/main/scala/Main.scala")
        val selected = Vector(path, _path("src/main/scala/Excluded.scala"))
        val originalconfig = Files.readAllBytes(fixture.root.resolve(".scalafmt.conf")).toVector
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "resolved-candidate")))
        val bytes = "version=3.8.6\nrunner.dialect=scala3\n".getBytes(UTF_8).toVector
        val configuration = ScalafmtResolvedConfiguration.createC(reference, selected, bytes).toOption.get
        val target = ScalafmtEffectivePreviewTarget(reference, "local", selected, configuration)
        When("the public DSL executes read-only preview with its own exact capability")
        val preview = _observed(fixture.runProgram(fixture.behavior.formatattempt(target)))
        Then("actual version and selection receipts are retained without a source effect or mutation")
        preview.operation shouldBe ScalaToolOperation.ScalafmtEffectivePreview
        preview.observation.disposition shouldBe ScalaToolDisposition.Proposed
        preview.observation.files.map(_.disposition) shouldBe Vector("changed", "excluded")
        preview.observation.configurationSha256 shouldBe Some(configuration.sha256)
        preview.observation.engineVersion shouldBe Some("3.8.6")
        preview.effectReceipt shouldBe None
        preview.processReceipts.size shouldBe 3
        preview.processReceipts.head.termination shouldBe ProcessExecutionTermination.Exited(0)
        ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
        fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafmtPreview)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        When("the same selected input is explicitly wrapped for actual-worktree application")
        val application = ScalaToolApplyTarget(target, selected)
        val applied = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(application, ScalaToolOperation.ScalafmtApply)))
        Then("independent disk readback retains the original bytes, diff and matching postimage")
        applied.observation.disposition shouldBe ScalaToolDisposition.Proposed
        applied.observation.configurationSha256 shouldBe preview.observation.configurationSha256
        applied.effectReceipt.get.complete shouldBe true
        applied.effectReceipt.get.changes.map(_.path) shouldBe Vector(path)
        applied.effectReceipt.get.changes.head.originalBytes should not be empty
        applied.effectReceipt.get.changes.head.appliedDiff should include("+object Main")
        Files.readAllBytes(fixture.root.resolve(".scalafmt.conf")).toVector shouldBe originalconfig
        When("the old input is reused after a change")
        fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(application, ScalaToolOperation.ScalafmtApply)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(applied.effectReceipt.get)).disposition shouldBe ScalaToolRestorationDisposition.Restored
        ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
        When("the input pins a different engine than the provisioned CLI")
        val restoredReference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "resolved-candidate")))
        val mismatching = ScalafmtResolvedConfiguration.createC(restoredReference, selected, "version=3.8.3\n".getBytes(UTF_8).toVector).toOption.get
        val refused = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target.copy(workspace = restoredReference, configuration = mismatching), ScalaToolOperation.ScalafmtEffectivePreview)))
        Then("the actual version-only invocation is retained and no source operation follows")
        refused.observation.disposition shouldBe ScalaToolDisposition.Unavailable
        refused.observation.engineVersion shouldBe Some("3.8.6")
        refused.observation.configurationSha256 shouldBe Some(mismatching.sha256)
        refused.processReceipts.size shouldBe 1
        ScalaToolWorkspaceSnapshot.verifyC(restoredReference).isSuccess shouldBe true
      } finally fixture.close()
    }

    "reject cross-worktree and missing read-only capability without borrowing an application grant" in {
      Given("a host that grants apply but omits the separate effective preview capability")
      val fixture = new ScalaToolSpecFixture(application = true, effectivePreviewEnabled = false)
      val other = new ScalaToolSpecFixture(application = true)
      try {
        val selected = Vector(_path("src/main/scala/Main.scala"))
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val configuration = ScalafmtResolvedConfiguration.createC(reference, selected, "version=3.8.6\n".getBytes(UTF_8).toVector).toOption.get
        val target = ScalafmtEffectivePreviewTarget(reference, "local", selected, configuration)
        When("preview is requested and the same reference is offered to another checkout")
        val refused = fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafmtEffectivePreview))
        val crossed = other.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(ScalaToolApplyTarget(target, selected), ScalaToolOperation.ScalafmtApply))
        Then("both are rejected before any process is represented or source written")
        refused shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        crossed shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      } finally { fixture.close(); other.close() }
    }

    val manifest = Paths.get("target", "scala-tool-scalafmt-effective-live", "fixture.json").toAbsolutePath
    if (Files.isRegularFile(manifest)) {
      "qualify resolved effective configuration with the explicitly provisioned real formatter" in {
        val fixture = new ScalaToolApplicationFixture("scalafmt-effective", Some(manifest))
        val effects = scala.collection.mutable.ArrayBuffer.empty[ScalaToolEffectReceipt]
        var primary = Option.empty[Throwable]
        try {
          Given("two marked physical worktrees and an exact real CLI recipe with separate preview/apply grants")
          val reference = fixture.reference(0)
          val other = fixture.reference(1)
          val selected = Vector(fixture.path("formatEligible"), fixture.path("formatExcluded"), fixture.path("formatOverride"))
          val configuration = ScalafmtResolvedConfiguration.createC(reference, selected,
            fixture.text("effectiveConfigurationUtf8").getBytes(UTF_8).toVector).toOption.get
          val target = ScalafmtEffectivePreviewTarget(reference, fixture.profile, selected, configuration)
          val projectconfig = fixture.readBytes(fixture.path("formatterConfig"))
          When("the new public read-only operation uses exact effective bytes with physical source paths")
          val preview = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafmtEffectivePreview)))
          Then("the eligible and path-override proposals are nonempty and the excluded control stays distinct")
          preview.observation.disposition shouldBe ScalaToolDisposition.Proposed
          preview.observation.files.map(_.disposition) shouldBe Vector("changed", "excluded", "changed")
          preview.observation.files.last.proposedText.get should include("      val x = 1")
          preview.observation.engineVersion shouldBe Some(configuration.engineVersion)
          preview.observation.configurationSha256 shouldBe Some(configuration.sha256)
          preview.effectReceipt shouldBe None
          ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
          val crossed = target.copy(workspace = other)
          fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(crossed, ScalaToolOperation.ScalafmtEffectivePreview)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
          When("explicit application writes the selected proposal in the real worktree")
          val application = ScalaToolApplyTarget(target, selected)
          val applied = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(application, ScalaToolOperation.ScalafmtApply)))
          applied.effectReceipt.foreach(effects += _)
          Then("the actual recoverable diff matches the preview and the checked-in policy remains byte-identical")
          applied.observation.disposition shouldBe ScalaToolDisposition.Proposed
          applied.observation.files shouldBe preview.observation.files
          applied.effectReceipt.get.complete shouldBe true
          applied.effectReceipt.get.changes.map(_.path).toSet shouldBe Set(selected.head, selected.last)
          fixture.readBytes(fixture.path("formatterConfig")) shouldBe projectconfig
          ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
          fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(application, ScalaToolOperation.ScalafmtApply)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
          When("fresh selected hashes are captured for a clean second pass")
          val fresh = fixture.reference(0)
          val freshconfig = ScalafmtResolvedConfiguration.createC(fresh, selected, configuration.utf8Bytes).toOption.get
          val freshformat = target.copy(workspace = fresh, configuration = freshconfig)
          val second = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(
            ScalaToolApplyTarget(freshformat, selected), ScalaToolOperation.ScalafmtApply)))
          second.observation.disposition shouldBe ScalaToolDisposition.Empty
          second.observation.files.map(_.disposition) shouldBe Vector("unchanged", "excluded", "unchanged")
          second.effectReceipt.get.changes shouldBe empty
          When("a version mismatch and malformed Scala are independently selected")
          val mismatchconfig = ScalafmtResolvedConfiguration.createC(fresh, selected,
            fixture.text("mismatchingConfigurationUtf8").getBytes(UTF_8).toVector).toOption.get
          val mismatch = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(
            freshformat.copy(configuration = mismatchconfig), ScalaToolOperation.ScalafmtEffectivePreview)))
          mismatch.observation.disposition shouldBe ScalaToolDisposition.Unavailable
          mismatch.observation.engineVersion shouldBe Some(configuration.engineVersion)
          mismatch.processReceipts.size shouldBe 1
          val malformedpaths = Vector(fixture.path("formatMalformed"))
          val malformedconfig = ScalafmtResolvedConfiguration.createC(fresh, malformedpaths, configuration.utf8Bytes).toOption.get
          val malformed = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(
            ScalafmtEffectivePreviewTarget(fresh, fixture.profile, malformedpaths, malformedconfig), ScalaToolOperation.ScalafmtEffectivePreview)))
          Then("the failed parse preserves real termination and configuration identity without source effects")
          malformed.observation.disposition shouldBe ScalaToolDisposition.Failed
          malformed.observation.files.map(_.disposition) shouldBe Vector("parse-error")
          malformed.observation.engineVersion shouldBe Some(configuration.engineVersion)
          malformed.observation.configurationSha256 shouldBe Some(configuration.sha256)
          malformed.processReceipts.last.termination shouldBe ProcessExecutionTermination.Exited(2)
          ScalaToolWorkspaceSnapshot.verifyC(fresh).isSuccess shouldBe true
          ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
        } catch { case NonFatal(e) => primary = Some(e); throw e }
        finally ScalaToolFixtureCleanup.complete(primary, effects.reverse.toVector.map(receipt =>
          () => { fixture.run(UnitOfWorkOp.ScalaToolRestore(receipt)).disposition shouldBe ScalaToolRestorationDisposition.Restored; () }) :+
          (() => fixture.close()))
      }
    }
  }

  "Read-only BSP target discovery" should {
    "reconcile only the primary EOF with its own dialogue termination" in {
      Given("an admitted discovery and deterministic dialogue results")
      val fixture = new ScalaToolSpecFixture(application = true)
      try {
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        val execution = ScalaToolExecutionAdmission.resolveC(fixture.context, target, ScalaToolOperation.BspTargetDiscovery).toOption.get
        val capture = ProcessExecutionCapture(Vector.empty, 0L, false)
        def attempt(termination: ProcessExecutionTermination, failFirstWrite: Boolean = false) = {
          var writes = 0
          val channel = new ProcessExecutionDialogue {
            def writeC(bytes: Vector[Byte]): Consequence[Unit] = {
              writes += 1
              if (failFirstWrite && writes == 1) throw new IllegalStateException("distinct primary failure")
              Consequence.unit
            }
            def readC(maximumBytes: Int): Consequence[Vector[Byte]] = Consequence.success(Vector.empty)
            def closeInputC: Consequence[Unit] = Consequence.unit
          }
          val native = ProcessExecutionResult(termination, capture, capture, Vector.empty, 1L, "deterministic-dialogue")
          ScalaToolApplication.executeAttemptC(target, ScalaToolOperation.BspTargetDiscovery, execution, (_, protocol) => {
            val outcome = protocol.get(channel)
            val failure = outcome match {
              case Consequence.Failure(c) => Some(c)
              case _ => None
            }
            Consequence.success(ProcessExecutionDialogueResult(native, failure))
          }).toOption.get
        }
        When("EOF is paired with the same dialogue's confirmed timeout")
        val timeout = _observed(attempt(ProcessExecutionTermination.TimedOut))
        timeout.observation.disposition shouldBe ScalaToolDisposition.TimedOut
        timeout.observation.reason shouldBe "tool-protocol-timeout"
        timeout.processResult.termination shouldBe ProcessExecutionTermination.TimedOut
        timeout.protocolFailure should not be empty
        When("EOF accompanies an ordinary exit or unconfirmed termination")
        val ordinary = _observed(attempt(ProcessExecutionTermination.Exited(0)))
        ordinary.observation.disposition shouldBe ScalaToolDisposition.Failed
        ordinary.observation.reason shouldBe "rpc-eof"
        val uncertain = _observed(attempt(ProcessExecutionTermination.TerminationUnconfirmed))
        uncertain.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unverified
        When("a distinct primary failure precedes shutdown EOF and a timeout")
        val distinct = _observed(attempt(ProcessExecutionTermination.TimedOut, failFirstWrite = true))
        distinct.observation.disposition shouldBe ScalaToolDisposition.Failed
        distinct.observation.reason shouldBe "direct-tool-protocol-failure"
        val missing = ScalaToolApplication.executeAttemptC(target, ScalaToolOperation.BspTargetDiscovery, execution,
          (_, _) => Consequence.serviceUnavailable("terminal result unavailable")).toOption.get
        missing shouldBe a[ScalaToolExecutionAttempt.Uncertain]
        ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      } finally fixture.close()
    }

    "reject application-wrapped discovery through the public UoW before either driver entry starts" in {
      Given("an admitted discovery workspace and a driver that records starts without launching a child")
      var starts = 0
      var dialogues = 0
      val nostart = new ProcessExecutionDialogueDriver {
        def safeIdentity: String = "fixture-no-start"
        def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = {
          starts += 1
          Consequence.serviceUnavailable("Unexpected one-shot start in rejected discovery")
        }
        def startDialogueC(execution: ResolvedProcessExecution,
          workArea: ProcessExecutionWorkArea): Consequence[ProcessExecutionDialogueHandle] = {
          dialogues += 1
          Consequence.serviceUnavailable("Unexpected dialogue start in rejected discovery")
        }
      }
      val fixture = new ScalaToolSpecFixture(application = true, processDriver = Some(nostart))
      try {
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        val wrapped = ScalaToolApplyTarget(target, Vector(target.source))
        val before = reference.digest
        When("single and nested application wrappers are supplied to the public discovery operation")
        Vector(wrapped, ScalaToolApplyTarget(wrapped, Vector(target.source))).foreach { intent =>
          val attempt = fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(intent, ScalaToolOperation.BspTargetDiscovery))
          Then("the original malformed intent is returned as AdmissionRejected without a process observation")
          attempt match {
            case ScalaToolExecutionAttempt.AdmissionRejected(actual, operation, _) =>
              actual shouldBe intent
              operation shouldBe ScalaToolOperation.BspTargetDiscovery
            case other => fail(s"Expected prelaunch admission rejection, got $other")
          }
        }
        starts shouldBe 0
        dialogues shouldBe 0
        fixture.evaluate(UnitOfWorkOp.ScalaToolBind(reference.target)).digest shouldBe before
      } finally fixture.close()
    }

    "discover source membership before display-name selection and retain terminal evidence without writing sources" in {
      Given("a no-Python V10 fixture with independent discovery and Metals grants")
      val fixture = new ScalaToolSpecFixture(application = true)
      try {
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "discovery-candidate")))
        val before = reference.digest
        When("the public discovery intent is evaluated for main and test")
        Vector(("src/main/scala/Main.scala", "main", ScalaToolSourceSet.Main),
          ("src/test/scala/MainSpec.scala", "test", ScalaToolSourceSet.Test)).foreach { case (file, name, sourceset) =>
          val target = ScalaToolBspDiscoveryTarget(reference, "local", _path(file))
          val result = _observed(fixture.runProgram(fixture.behavior.discoveryattempt(target)))
          val discovery = result.targetDiscovery.get
          Then("the unique target carries live BSP identity and an opaque source-bound Metals selection")
          discovery.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unique
          discovery.candidates.map(_.displayName) shouldBe Vector(name)
          discovery.candidates.head.sourceSet shouldBe sourceset
          discovery.candidates.head.scalaVersion shouldBe "3.3.8"
          discovery.source.sha256 shouldBe reference.sources.find(_.path == target.source).get.sha256
          discovery.sourceUri shouldBe fixture.root.resolve(file).toRealPath().toUri.toString
          val discoveredtool = discovery.selection.get.metalsTargetC(_diagnostic).toOption.get
          ScalaToolExecutionAdmission.validateC(ScalaToolApplyTarget(discoveredtool, Vector(target.source)),
            ScalaToolOperation.MetalsApply).isSuccess shouldBe true
          result.processReceipts.map(_.termination) shouldBe Vector(ProcessExecutionTermination.Exited(0))
          new String(result.processReceipts.head.stderr.content.toArray, UTF_8) should include ("shutdown-tail:bsp")
          result.effectReceipt shouldBe None
        }
        fixture.evaluate(UnitOfWorkOp.ScalaToolBind(reference.target)).digest shouldBe before
      } finally fixture.close()
    }

    "preserve shared-source ambiguity and report an absent source without inventing a target" in {
      Vector((Vector("fixture-shared"), "src/main/scala/Main.scala", ScalaToolBspDiscoveryDisposition.Ambiguous, 2),
        (Vector("fixture-no-targets"), "src/main/scala/Main.scala", ScalaToolBspDiscoveryDisposition.Absent, 0),
        (Vector("fixture-same-display"), "src/test/scala/MainSpec.scala", ScalaToolBspDiscoveryDisposition.Unique, 1)).foreach {
        case (options, file, expected, count) =>
          Given("a provisioned BSP with explicitly controlled target membership")
          val fixture = new ScalaToolSpecFixture(compilerOptions = options, application = true)
          try {
            val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
            When("discovery resolves the actual source against all targets")
            val target = ScalaToolBspDiscoveryTarget(reference, "local", _path(file))
            val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
            Then("membership determines absence or ambiguity before a display name could disambiguate it")
            result.targetDiscovery.get.disposition shouldBe expected
            result.targetDiscovery.get.candidates.size shouldBe count
            result.targetDiscovery.get.selection.nonEmpty shouldBe (expected == ScalaToolBspDiscoveryDisposition.Unique)
            result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          } finally fixture.close()
      }
    }

    "refuse crossed and duplicated BSP identities" in {
      Vector("fixture-crossed-sources", "fixture-duplicate-target").foreach { scenario =>
        Given("a fixed BSP executable whose response contains a crossed or duplicate identity")
        val fixture = new ScalaToolSpecFixture(compilerOptions = Vector(scenario), application = true)
        try {
          val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
          When("the admitted discovery operation obtains its real process result")
          val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
          val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
          Then("no invalid observation can construct a usable selection")
          result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Failed
          result.targetDiscovery.get.selection shouldBe None
          result.protocolFailure should not be empty
          result.workspaceComparisonFailure shouldBe None
          result.processReceipts should not be empty
        } finally fixture.close()
      }
    }

    "name a changed build input after a successful BSP exchange" in {
      Given("a fixed BSP executable and an admitted build input it will change")
      val fixture = new ScalaToolSpecFixture(compilerOptions = Vector("fixture-mutate-build"), application = true)
      try {
        Files.writeString(fixture.root.resolve("build.sbt"), "// original build input\n")
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        When("the admitted discovery receives valid target metadata and the build input changes")
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
        Then("the process exit is retained but confirmed drift identifies the relative build input and suppresses selection")
        result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Stale
        result.targetDiscovery.get.reason shouldBe "stale-workspace-after-bsp-discovery"
        result.targetDiscovery.get.selection shouldBe None
        result.protocolFailure shouldBe None
        val detail = io.circe.parser.parse(_workspace_comparison_detail(result)).toOption.get
        detail.hcursor.get[Vector[Json]]("changes").toOption.get shouldBe Vector(
          Json.obj("path" -> Json.fromString("build.sbt"), "kind" -> Json.fromString("input-changed")))
      } finally fixture.close()
    }

    "omit a supplementary Unicode format control in a changed path while reporting safe paths" in {
      Given("an admitted workspace with a build input and a filename containing U+E0001")
      val fixture = new ScalaToolSpecFixture(
        compilerOptions = Vector("fixture-mutate-build", "fixture-mutate-format-control-file"), application = true)
      try {
        val filename = ScalaToolSpecCommand.FORMAT_CONTROL_FILE
        val supported = try {
          Files.writeString(fixture.root.resolve(filename), "original control file")
          Using.resource(Files.list(fixture.root))(_.anyMatch(path => path.getFileName.toString == filename))
        } catch {
          case _: java.nio.file.InvalidPathException => false
          case e: java.nio.file.FileSystemException if e.getReason == "Invalid argument" => false
        }
        assume(supported, "The fixture filesystem must preserve supplementary Unicode format controls in names")
        Files.writeString(fixture.root.resolve("build.sbt"), "// original build input\n")
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        When("the BSP process changes both files during discovery")
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
        Then("confirmed drift identifies only the safe path and counts the omitted change")
        result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Stale
        result.targetDiscovery.get.selection shouldBe None
        val actual = _workspace_comparison_detail(result)
        actual should not include (filename)
        val detail = io.circe.parser.parse(actual).toOption.get
        detail.hcursor.get[Vector[Json]]("changes").toOption.get shouldBe Vector(
          Json.obj("path" -> Json.fromString("build.sbt"), "kind" -> Json.fromString("input-changed")))
        detail.hcursor.get[Int]("omitted").toOption shouldBe Some(1)
      } finally fixture.close()
    }

    "identify an observed module cache change when the module has only external sources" in {
      Given("a root build declaring a nested module without local sources or its own build definition")
      val fixture = new ScalaToolSpecFixture(compilerOptions = Vector("fixture-mutate-module-cache"), application = true)
      try {
        Files.writeString(fixture.root.resolve("build.sbt"),
          """lazy val consumerInput = project.in(file("modules/consumer-input"))
            |  .settings(Compile / unmanagedSourceDirectories +=
            |    baseDirectory.value / ".." / ".." / "src" / "main" / "scala")
            |""".stripMargin)
        val relative = "modules/consumer-input/target/scala-3.3.8/update/update_cache_3/inputs"
        val cache = fixture.root.resolve(relative)
        Files.createDirectories(cache.getParent)
        Files.writeString(cache, "original cache")
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        When("the fixed BSP executable updates that module's cache during discovery")
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
        Then("the existing candidate scope reports the changed cache path and suppresses selection")
        result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Stale
        result.targetDiscovery.get.selection shouldBe None
        result.protocolFailure shouldBe None
        val detail = io.circe.parser.parse(_workspace_comparison_detail(result)).toOption.get
        detail.hcursor.get[Vector[Json]]("changes").toOption.get shouldBe Vector(
          Json.obj("path" -> Json.fromString(relative), "kind" -> Json.fromString("input-changed")))
      } finally fixture.close()
    }

    "bind the retained compiler output scope for a validation alias of the same admitted workspace" in {
      Given("a typed Scala tool host, a fixture compiler receipt and a module with only external sources")
      val fixture = new ScalaToolSpecFixture(compilerOptions = Vector("fixture-mutate-module-cache", "fixture-confirm-module-scope", "fixture-retained-compiler-target"),
        application = true, compilerEvidenceAliases = true)
      try {
        Files.writeString(fixture.root.resolve("build.sbt"),
          """lazy val consumerInput = project.in(file("modules/consumer-input"))
            |  .settings(Compile / unmanagedSourceDirectories +=
            |    baseDirectory.value / ".." / ".." / "src" / "main" / "scala")
            |""".stripMargin)
        val cache = fixture.root.resolve("modules/consumer-input/target/scala-3.3.8/update/update_cache_3/inputs")
        Files.createDirectories(cache.getParent)
        Files.writeString(cache, "original cache")
        val (evidence, process) = _compiler_evidence(fixture, fixture.validationWorkspaceId)
        val target = ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")
        When("the exact failed Compile receipt identifies a candidate but the fixture has no admitted Compile program")
        val pending = ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, target, evidence, process).toOption.get
        val source = _path("src/main/scala/Main.scala")
        val unchecked = ScalaToolBspDiscoveryTarget(pending, "local", source)
        Then("neither the public binding nor BSP can use the candidate without native audit authority")
        pending.compilerResourceAudit shouldBe None
        fixture.evaluateC(UnitOfWorkOp.ScalaToolBindCompilerEvidence(target, evidence, process)).isSuccess shouldBe false
        fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(unchecked, ScalaToolOperation.BspTargetDiscovery)) shouldBe
          a[ScalaToolExecutionAttempt.AdmissionRejected]
        When("a fixture-only resource audit confirms the scope and the runtime BSP child updates only its proved cache")
        val audit = _fixture_resource_audit()
        val reference = ScalaToolWorkspaceSnapshot.confirmCompilerResourcesC(pending, Vector.empty, audit).toOption.get
        val discovery = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(discovery, ScalaToolOperation.BspTargetDiscovery)))
        Then("the matching physical candidate keeps its digest and yields a real typed selection")
        evidence.workspaceId shouldBe fixture.validationWorkspaceId.print
        target.workspaceId should not be fixture.validationWorkspaceId
        reference.compilerResourceAudit shouldBe Some(audit)
        reference.digest shouldBe evidence.candidateDigest
        Files.readString(cache) shouldBe "updated BSP cache input"
        result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unique
        result.targetDiscovery.get.selection should not be empty
        result.workspaceComparisonFailure shouldBe None
        When("the receipt is crossed to another root, an ungranted logical alias or a different native result")
        val (ungranted, ungrantedProcess) = _compiler_evidence(fixture, fixture.readOnlyWorkspaceId)
        val wrongRoot = target.copy(workspaceId = fixture.unrelatedWorkspaceId)
        val wrongGrant = target.copy(workspaceId = fixture.readOnlyWorkspaceId)
        Then("both logical admissions and the exact native receipt remain required")
        ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, wrongRoot, evidence, process).isSuccess shouldBe false
        ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, wrongGrant, evidence, process).isSuccess shouldBe false
        ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, target, ungranted, ungrantedProcess).isSuccess shouldBe false
        ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, target, evidence, process.copy(elapsedMillis = 2L)).isSuccess shouldBe false
        When("the selected fixture source changes")
        Files.writeString(fixture.root.resolve("src/main/scala/Main.scala"), "object Drift")
        Then("the original receipt cannot be used to bind that candidate")
        ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, target, evidence, process).isSuccess shouldBe false
      } finally fixture.close()
    }

    "withhold a selection when live BSP cannot confirm the saved output" in {
      val cases = Vector(
        "fixture-mismatch-module-base" -> "compiler-output-bsp-module-mismatch",
        "fixture-mismatch-module-output" -> "compiler-output-bsp-output-mismatch")
      cases.foreach { case (variant, reason) =>
        Given("a consistent saved compiler receipt and a provisioned BSP with an independent scope observation")
        val fixture = new ScalaToolSpecFixture(compilerOptions = Vector("fixture-confirm-module-scope", variant),
          application = true, compilerEvidenceAliases = true)
        try {
          val output = Files.createDirectories(fixture.root.resolve("modules/consumer-input/target"))
          Files.writeString(output.resolve("custom.asset"), "untracked output")
          val (evidence, process) = _compiler_evidence(fixture, fixture.validationWorkspaceId)
          val target = ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")
          val pending = ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, target, evidence, process).toOption.get
          val reference = ScalaToolWorkspaceSnapshot.confirmCompilerResourcesC(pending, Vector.empty,
            _fixture_resource_audit()).toOption.get
          val discovery = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
          When("a live BSP operation checks the saved scope before passing on the source selection")
          val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(discovery, ScalaToolOperation.BspTargetDiscovery)))
          Then("a successful protocol exchange that did not substantiate the scope supplies no selected target")
          result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unverified
          result.targetDiscovery.get.reason shouldBe reason
          result.targetDiscovery.get.selection shouldBe None
          result.protocolFailure shouldBe None
          result.workspaceComparisonFailure shouldBe None
          When("a formatter requests execution using the same compiler scope")
          val format = ScalafmtPreviewTarget(reference, "local", Vector(discovery.source), _path(".scalafmt.conf"))
          val application = ScalaToolApplyTarget(format, Vector(discovery.source))
          val rejected = fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(application, ScalaToolOperation.ScalafmtApply))
          Then("the formatter cannot use an output scope it does not check through BSP")
          rejected shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        } finally fixture.close()
      }
    }

    "reject a declared resource omitted from the admitted compiler output scope" in {
      Given("an exact compiler receipt whose covered output includes a resource path not otherwise protected")
      val fixture = new ScalaToolSpecFixture(application = true, compilerEvidenceAliases = true)
      try {
        val output = Files.createDirectories(fixture.root.resolve("modules/consumer-input/target"))
        val resource = Files.writeString(output.resolve("custom.asset"), "selected unmanaged resource")
        val retained = Files.writeString(output.resolve("kept.properties"), "value=true")
        val (evidence, process) = _compiler_evidence(fixture, fixture.validationWorkspaceId)
        val target = ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")
        val pending = ScalaToolWorkspaceSnapshot.bindCompilerEvidenceC(fixture.context, target, evidence, process).toOption.get
        val audit = _fixture_resource_audit()
        When("a settings audit reports the declared resource below the proposed output")
        val checked = ScalaToolWorkspaceSnapshot.confirmCompilerResourcesC(pending, Vector(resource.toString), audit)
        Then("the scope is refused for its unguarded resource and the candidate stays unconfirmed")
        val reason = checked match {
          case Consequence.Failure(conclusion) => conclusion.cause.descriptor.facets.collectFirst {
            case Descriptor.Facet.Actual(value: String) => value
          }
          case _ => fail("Expected an unguarded resource to refuse the compiler scope")
        }
        reason shouldBe Some("compiler-output-resource-unprotected")
        pending.compilerResourceAudit shouldBe None
        When("the reported resource is already protected by the same candidate proof")
        val protectedreference = ScalaToolWorkspaceSnapshot.confirmCompilerResourcesC(pending, Vector(retained.toString), audit)
        Then("the same output scope can retain that audit receipt")
        protectedreference.toOption.flatMap(_.compilerResourceAudit) shouldBe Some(audit)
      } finally fixture.close()
    }

    "retain a failed workspace observation separately from any RPC refusal" in {
      Vector(false, true).foreach { refusal =>
        Given("an admitted BSP executable that introduces a nested Git boundary with indeterminate index membership")
        val options = Vector("fixture-indeterminate-nested-git") ++ Option.when(refusal)("fixture-refuse-sources")
        val fixture = new ScalaToolSpecFixture(compilerOptions = options, application = true)
        try {
          val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
          val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
          When("BSP discovery completes with the new boundary and optionally refuses the source query")
          val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
          Then("the unavailable comparison and any RPC refusal are each visible and no selection is issued")
          result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unverified
          result.targetDiscovery.get.reason shouldBe "workspace-observation-unavailable-after-bsp-discovery"
          result.targetDiscovery.get.selection shouldBe None
          _workspace_comparison_detail(result) shouldBe "unknown-index-at-nested-git-boundary"
          if (refusal)
            result.protocolFailure.flatMap(_.getException).map(_.getMessage) shouldBe Some("rpc-operation-unavailable")
          else result.protocolFailure shouldBe None
        } finally fixture.close()
      }
    }

    "report unavailable comparison when Git index coverage changes without workspace file changes" in {
      Given("a workspace with a readable empty Git index and a BSP process that removes it")
      val fixture = new ScalaToolSpecFixture(compilerOptions = Vector("fixture-remove-index"), application = true)
      try {
        val index = Files.createDirectory(fixture.root.resolve(".git")).resolve("index")
        val header = java.nio.ByteBuffer.allocate(12).putInt(0x44495243).putInt(2).putInt(0).array()
        val checksum = java.security.MessageDigest.getInstance("SHA-1").digest(header)
        Files.write(index, header ++ checksum)
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        When("target discovery completes with the fixture index unavailable")
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
        val indexmissing = Files.notExists(index)
        Then("the successful process receipt is retained and discovery reports an unverified comparison without a selection")
        indexmissing shouldBe true
        result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        result.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unverified
        result.targetDiscovery.get.reason shouldBe "workspace-observation-unavailable-after-bsp-discovery"
        result.targetDiscovery.get.selection shouldBe None
        result.protocolFailure shouldBe None
        _workspace_comparison_detail(result) shouldBe "index-membership-coverage-changed"
      } finally fixture.close()
    }

    "require fresh source and physical binding for discovered Metals and keep missing BSP distinct from a process result" in {
      Given("two physical workspaces with equal source bytes and separate V10 admissions")
      val fixtures = Vector(new ScalaToolSpecFixture(application = true), new ScalaToolSpecFixture(application = true))
      try {
        val first = fixtures.head
        val reference = first.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(first.workspaceId, "candidate")))
        val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("src/main/scala/Main.scala"))
        val result = _observed(first.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
        val selection = result.targetDiscovery.get.selection.get
        val tool = selection.metalsTargetC(_diagnostic).toOption.get
        val application = ScalaToolApplyTarget(tool, Vector(target.source))
        When("the other checkout tries to use this runtime-created selection")
        val crossed = fixtures(1).evaluate(UnitOfWorkOp.ScalaToolExecAttempt(application, ScalaToolOperation.MetalsApply))
        Then("physical workspace identity refuses before any edit")
        crossed.isInstanceOf[ScalaToolExecutionAttempt.AdmissionRejected] shouldBe true
        When("the original build inputs change after discovery")
        Files.writeString(first.root.resolve("build.sbt"), "// changed\n")
        selection.metalsTargetC(_diagnostic).isSuccess shouldBe false
        val stale = first.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(application, ScalaToolOperation.MetalsApply))
        stale.isInstanceOf[ScalaToolExecutionAttempt.AdmissionRejected] shouldBe true
        Files.delete(first.root.resolve("build.sbt"))
        When("the fixed BSP connection is missing before a fresh selection")
        Files.delete(first.root.resolve(".bsp/cncf.json"))
        val fresh = first.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(first.workspaceId, "fresh-candidate")))
        val unavailable = first.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target.copy(workspace = fresh), ScalaToolOperation.BspTargetDiscovery))
        Then("unavailability is typed without a synthetic successful or failed process")
        unavailable match {
          case ScalaToolExecutionAttempt.DiscoveryNotStarted(observation, _) =>
            observation.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unavailable
            observation.selection shouldBe None
          case other => fail(s"Expected prelaunch BSP unavailability, got $other")
        }
      } finally fixtures.reverse.foreach(_.close())
    }
  }

  "The Scala tool DSL" should {
    "record one external typed intent per operation without opening a process" in {
      Given("a fixture workspace selection and a recorder")
      _supported()
      val fixture = new ScalaToolSpecFixture
      try {
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate-a")))
        val selection = ScalaToolProjectSelection(_path("src/main/scala/Main.scala"), "main", ScalaToolSourceSet.Main)
        val targets = Vector[ScalaToolTarget](MetalsCodeActionsTarget(reference, "local", selection, _diagnostic),
          ScalafixPreviewTarget(reference, "local", selection, _diagnostic, "FixtureRule"),
          ScalafmtPreviewTarget(reference, "local", Vector(selection.source), _path(".scalafmt.conf")))
        val behavior = new ScalaToolDslBehavior(null)
        val rejected = Consequence.serviceUnavailable("fixture recorder").conclusion
        val provider = new UnitOfWorkProgramStubProvider {
          def resultFor[A](ordinal: Int, operation: UnitOfWorkOp[A]): Consequence[A] = operation match {
            case UnitOfWorkOp.ScalaToolExecAttempt(target, kind) =>
              Consequence.success(ScalaToolExecutionAttempt.AdmissionRejected(target, kind, rejected))
            case _ => Consequence.Failure(rejected)
          }
        }
        When("the three preview intents are recorded")
        val programs = Vector(behavior.metalsattempt(targets(0).asInstanceOf[MetalsCodeActionsTarget]),
          behavior.fixattempt(targets(1).asInstanceOf[ScalafixPreviewTarget]),
          behavior.formatattempt(targets(2).asInstanceOf[ScalafmtPreviewTarget]))
        val recorded = programs.map(UnitOfWorkProgramRecorder.record(_, provider))
        Then("the recorder has exactly the tool-specific external intent for each operation")
        recorded.map(_.occurrences.map(_.operation)) shouldBe targets.zip(Vector(
          ScalaToolOperation.MetalsCodeActions, ScalaToolOperation.ScalafixPreview, ScalaToolOperation.ScalafmtPreview)).map {
          case (target, operation) => Vector(UnitOfWorkOp.ScalaToolExecAttempt(target, operation))
        }
        recorded.foreach(_.occurrences.map(_.effectClass) shouldBe Vector(UnitOfWorkEffectClass.External))
        fixture.driver.terminationConfirmed shouldBe true
      } finally fixture.close()
    }

    "initialize real fixture BSP and LSP processes for main and test in two distinct physical workspaces" in {
      Given("two checkouts of the same project and independently admitted v10 plans")
      _supported()
      val fixtures = Vector(new ScalaToolSpecFixture, new ScalaToolSpecFixture)
      try {
        val references = fixtures.map(f => f.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(f.workspaceId, "same-candidate"))))
        When("Metals previews are requested for main and test in each checkout")
        val results = fixtures.zip(references).flatMap { case (fixture, reference) =>
          Vector(("src/main/scala/Main.scala", "main", ScalaToolSourceSet.Main),
            ("src/test/scala/MainSpec.scala", "test", ScalaToolSourceSet.Test)).map { case (file, name, sourceset) =>
            val target = MetalsCodeActionsTarget(reference, "local", ScalaToolProjectSelection(_path(file), name, sourceset), _diagnostic)
            fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsCodeActions))
          }
        }.map(_observed)
        Then("every actual process terminates and reports the actual mirror target and verified original mapping")
        results.foreach { result =>
          val stderr = new String(result.processResult.stderr.content.toArray, UTF_8)
          withClue(s"Actual bridge stderr: $stderr") {
            result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          }
          result.observation.disposition shouldBe ScalaToolDisposition.Proposed
          result.observation.engineVersion shouldBe Some("fixture-metals-1")
          result.observation.project.get.scalaVersion shouldBe "3.3.8"
          result.observation.actions.head.edits should not be empty
          result.observation.project.get.mirrorSourceUri should not be result.observation.project.get.originalSourceUri
          stderr should include("write-denied")
          And("both protocol readers have drained their shutdown tails before bridge termination")
          Vector("bsp", "metals").foreach { mode =>
            stderr.sliding(s"shutdown-tail:$mode".length).count(_ == s"shutdown-tail:$mode") shouldBe 1
          }
        }
        results.map(_.observation.project.get.mirrorRoot).distinct.size shouldBe 4
        fixtures.foreach(f => Files.readString(f.root.resolve("src/main/scala/Main.scala")) shouldBe "object Main{val n=1}\n")
        When("a held reference from the other checkout and a stale source selection are attempted")
        val crossed = MetalsCodeActionsTarget(references.head, "local", ScalaToolProjectSelection(
          _path("src/main/scala/Main.scala"), "main", ScalaToolSourceSet.Main), _diagnostic)
        Then("physical binding identity refuses cross-worktree use before launch")
        fixtures(1).evaluate(UnitOfWorkOp.ScalaToolExecAttempt(crossed, ScalaToolOperation.MetalsCodeActions)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        Files.writeString(fixtures.head.root.resolve("src/main/scala/Main.scala"), "object Drifted\n")
        fixtures.head.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(crossed, ScalaToolOperation.MetalsCodeActions)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        fixtures.foreach(_.driver.terminationConfirmed shouldBe true)
      } finally fixtures.foreach(_.close())
    }

    "keep grants and generic execution separate and retain unavailable and empty tool outcomes" in {
      Given("an ordinary configured Scala tool runtime")
      _supported()
      val fixture = new ScalaToolSpecFixture
      try {
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val selection = ScalaToolProjectSelection(_path("src/main/scala/Main.scala"), "main", ScalaToolSourceSet.Main)
        val target = MetalsCodeActionsTarget(reference, "local", selection, _diagnostic)
        val resolved = ScalaToolExecutionAdmission.resolveC(fixture.context, target, ScalaToolOperation.MetalsCodeActions).toOption.get
        When("the typed capability is used through the generic route or an unrelated owner")
        Then("neither route acquires a tool grant")
        fixture.plan.admission.admitC(ProcessExecutionRequest(resolved.definition.capability)).isSuccess shouldBe false
        fixture.evaluateC(UnitOfWorkOp.ProcessExec(resolved)).isSuccess shouldBe false
        val other = ScopeContext(ScopeKind.Runtime, "unowned", None, fixture.context.observability)
        fixture.plan.admission.admitScalaToolForScopeC(other, fixture.plan.workspaceAdmissionOption.get.bindingC(fixture.workspaceId).toOption.get, target, ScalaToolOperation.MetalsCodeActions).isSuccess shouldBe false
        When("a nonexistent target or an action-free diagnostic is selected")
        val unavailable = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(
          target.copy(selection = selection.copy(buildTarget = "missing")), ScalaToolOperation.MetalsCodeActions)))
        val empty = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(
          target.copy(diagnostic = _diagnostic.copy(message = "empty")), ScalaToolOperation.MetalsCodeActions)))
        Then("absence of a build target and an observed empty action list stay distinct")
        unavailable.observation.disposition shouldBe ScalaToolDisposition.Unavailable
        empty.observation.disposition shouldBe ScalaToolDisposition.Empty
      } finally fixture.close()
    }

    "preview only admitted Scalafix rules and formatter files without writing candidate source" in {
      Given("explicit rule policy and eligible and excluded formatter sources")
      _supported()
      val fixture = new ScalaToolSpecFixture
      try {
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val selection = ScalaToolProjectSelection(_path("src/main/scala/Main.scala"), "main", ScalaToolSourceSet.Main)
        val fix = ScalafixPreviewTarget(reference, "local", selection, _diagnostic, "FixtureRule")
        val format = ScalafmtPreviewTarget(reference, "local", Vector(selection.source,
          _path("src/main/scala/Excluded.scala")), _path(".scalafmt.conf"))
        When("both typed preview operations execute their provisioned local fixture adapters")
        val fixed = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(fix, ScalaToolOperation.ScalafixPreview)))
        val formatted = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(format, ScalaToolOperation.ScalafmtPreview)))
        Then("proposals and excluded controls are retained while original bytes remain unchanged")
        fixed.observation.disposition shouldBe ScalaToolDisposition.Proposed
        fixed.observation.rule shouldBe Some("FixtureRule")
        formatted.observation.disposition shouldBe ScalaToolDisposition.Proposed
        formatted.observation.files.map(_.disposition) shouldBe Vector("changed", "excluded")
        formatted.observation.files.last.proposedText shouldBe None
        Files.readString(fixture.root.resolve(selection.source.value)) shouldBe "object Main{val n=1}\n"
        Files.readString(fixture.root.resolve("src/main/scala/Excluded.scala")) shouldBe "object Excluded{val n=1}\n"
        When("an unapproved rule or a semantic rule without required data is requested")
        Then("admission refuses each before invoking a process")
        Vector("OtherRule", "SemanticRule").foreach { rule =>
          fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(fix.copy(rule = rule), ScalaToolOperation.ScalafixPreview)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        }
        When("a changed SemanticDB file is supplied with an old digest")
        val semanticpath = _path("target/classes/META-INF/semanticdb/src/main/scala/Main.scala.semanticdb")
        Files.createDirectories(fixture.root.resolve(semanticpath.value).getParent)
        Files.writeString(fixture.root.resolve(semanticpath.value), "malformed data")
        val stale = fix.copy(rule = "SemanticRule", semanticDb = Some(ScalaToolSemanticDb(semanticpath, "0" * 64)))
        Then("the typed attempt cannot turn stale semantic bytes into a proposal")
        fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(stale, ScalaToolOperation.ScalafixPreview)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]

        def _field_(number: Int, text: String): Vector[Byte] = {
          val bytes = text.getBytes(UTF_8).toVector
          Vector(((number << 3) | 2).toByte, bytes.size.toByte) ++ bytes
        }
        def _document_(md5: String): Vector[Byte] = {
          val document = Vector(8.toByte, 4.toByte) ++ _field_(2, selection.source.value) ++ _field_(11, md5)
          Vector(10.toByte, document.size.toByte) ++ document
        }
        val sourcemd5 = java.security.MessageDigest.getInstance("MD5").digest("object Main{val n=1}\n".getBytes(UTF_8))
          .iterator.map(b => f"${b & 255}%02x").mkString
        val currentdata = _document_(sourcemd5)
        def _semantic_(bytes: Vector[Byte]): ScalaToolExecutionResult = {
          Files.write(fixture.root.resolve(semanticpath.value), bytes.toArray)
          val target = fix.copy(rule = "SemanticRule", semanticDb = Some(ScalaToolSemanticDb(semanticpath,
            ScalaToolWorkspaceSnapshot.sha256(bytes))))
          _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafixPreview)))
        }
        When("the SemanticDB document agrees with current source and then becomes stale, duplicated or malformed")
        val current = _semantic_(currentdata)
        val refused = Vector(_document_("0" * 32), currentdata ++ currentdata, currentdata.dropRight(1)).map(_semantic_)
        Then("only the attributable current document can reach a semantic rule proposal")
        current.observation.disposition shouldBe ScalaToolDisposition.Proposed
        refused.foreach { result =>
          Set(ScalaToolDisposition.Ineligible, ScalaToolDisposition.Failed) should contain(result.observation.disposition)
          result.observation.files shouldBe empty
        }
      } finally fixture.close()
    }

    "bind the effective Scalafix source dialect separately from the compiler binary version" in {
      Given("Scala 2 BSP targets with and without the Scala 3 source dialect option")
      _supported()
      val options = Vector(Vector("-deprecation"), Vector("-deprecation", "-Xsource:3"))
      val fixtures = options.map(value => new ScalaToolSpecFixture("2.13.14", value))
      try {
        When("the same admitted rule is previewed for each target")
        val results = fixtures.map { fixture =>
          val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "dialect-candidate")))
          val target = ScalafixPreviewTarget(reference, "local", ScalaToolProjectSelection(
            _path("src/main/scala/Main.scala"), "main", ScalaToolSourceSet.Main), _diagnostic, "FixtureRule")
          _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafixPreview)))
        }
        Then("the fixture accepts only the exact ordered compiler options alongside the unchanged binary version")
        results.foreach(_.observation.disposition shouldBe ScalaToolDisposition.Proposed)
        results.map(_.observation.project.get.scalaVersion) shouldBe Vector("2.13.14", "2.13.14")
        results.map(_.observation.project.get.compilerOptions) shouldBe options
        results.map(_.observation.files.head.proposedText) shouldBe Vector(
          Some("object Main{val n=2}\n"), Some("object Main{val n=3}\n"))
      } finally fixtures.foreach(_.close())
    }
  }

  "Generic process dialogue" should {
    "exchange two messages through the public DSL on one non-Scala child and retain one-shot behavior" in {
      Given("an admitted awk line protocol, with two rounds counted by one child")
      assume(Files.isExecutable(Paths.get("/usr/bin/awk")))
      val fixture = new ScalaToolSpecFixture(application = true)
      try {
        val behavior = fixture.behavior
        var replies = Vector.empty[String]
        var leaked = Option.empty[ProcessExecutionDialogue]
        val protocol: ProcessExecutionDialogue => Consequence[Unit] = channel => {
          leaked = Some(channel)
          Vector("first", "second").foldLeft(Consequence.unit) { (previous, message) => previous.flatMap { _ =>
            channel.writeC((message + "\n").getBytes(UTF_8).toVector).flatMap { _ =>
              def _line_(bytes: Vector[Byte]): Consequence[Vector[Byte]] = channel.readC(1).flatMap { next =>
                if (next.isEmpty) Consequence.serviceUnavailable("Unexpected fixture EOF")
                else if (next.head == 10.toByte) Consequence.success(bytes) else _line_(bytes ++ next)
              }
              _line_(Vector.empty).map { bytes => replies :+= new String(bytes.toArray, UTF_8); () }
            }
          }}
        }
        When("the normal DSL exchanges two frames before awaiting the same process")
        val result = fixture.runProgram(behavior.dialogue(ProcessExecutionRequest(fixture.dialogueCapability), protocol))
        Then("the child retained its round counter, and native capture and termination remain available")
        replies shouldBe Vector("1:first", "2:second")
        result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        new String(result.processResult.stdout.content.toArray, UTF_8) shouldBe "1:first\n2:second\n"
        result.protocolFailure shouldBe None
        leaked.get.isInstanceOf[ProcessExecutionHandle] shouldBe false
        leaked.get.writeC(Vector(1.toByte)).isSuccess shouldBe false
        When("the same declared executable uses the unchanged one-shot API")
        val ordinary = fixture.runProgram(behavior.oneshot(ProcessExecutionRequest(fixture.dialogueCapability,
          input = ProcessExecutionInput.Bytes("single\n".getBytes(UTF_8).toVector))))
        Then("fixed-input stdin still closes and the ordinary terminal receipt is retained")
        ordinary.termination shouldBe ProcessExecutionTermination.Exited(0)
        new String(ordinary.stdout.content.toArray, UTF_8) shouldBe "1:single\n"
      } finally fixture.close()
    }
  }

  "Owned qualification cleanup" should {
    "attempt every remaining cleanup and retain failures beneath the primary failure" in {
      Given("a primary qualification failure and reverse cleanup containing no-change, failure and an earlier changed receipt")
      val primary = new IllegalStateException("primary readiness failure")
      val conflict = new IllegalStateException("restoration conflict")
      var visited = Vector.empty[String]
      When("all owned cleanup actions run despite the restoration failure")
      ScalaToolFixtureCleanup.complete(Some(primary), Vector(
        () => { visited :+= "no-change" },
        () => { visited :+= "conflict"; throw conflict },
        () => { visited :+= "restore-earlier-change" }))
      Then("the earlier change is still visited and the original failure retains the cleanup conflict")
      visited shouldBe Vector("no-change", "conflict", "restore-earlier-change")
      primary.getSuppressed.toVector shouldBe Vector(conflict)
    }

    "report cleanup failure after all attempts when the qualification body succeeded" in {
      Given("two failed cleanup actions and a later successful action without a primary failure")
      val first = new IllegalStateException("first cleanup conflict")
      val second = new IllegalStateException("second cleanup uncertainty")
      var completed = false
      When("the cleanup sequence finishes all actions before reporting its failure")
      val failure = intercept[IllegalStateException] {
        ScalaToolFixtureCleanup.complete(None, Vector(() => throw first, () => throw second, () => { completed = true }))
      }
      Then("both failures remain attributable and the final action has completed")
      failure shouldBe first
      failure.getSuppressed.toVector shouldBe Vector(second)
      completed shouldBe true
    }
  }

  "Typed worktree application" should {
    "wait for the same Metals child to publish targets after an initially empty list" in {
      Given("an exact BSP association and a Metals child whose first two readiness lists are empty")
      val fixture = new ScalaToolSpecFixture(application = true, metalsTargetResponses = Vector(
        Json.arr(), Json.arr(), Json.arr(Json.fromString("main"), Json.fromString("test"))))
      try {
        val path = _path("src/test/scala/MainSpec.scala")
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolApplyTarget(MetalsCodeActionsTarget(reference, "local",
          ScalaToolProjectSelection(path, "test", ScalaToolSourceSet.Test), _diagnostic), Vector(path))
        When("the admitted operation waits for readiness before requesting the test Quick Fix")
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsApply)))
        Then("the same child's third readiness reply permits the actual edit and ordinary restoration")
        result.observation.disposition shouldBe ScalaToolDisposition.Proposed
        result.observation.project.get.sourceSet shouldBe ScalaToolSourceSet.Test
        result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
        new String(result.processResult.stderr.content.toArray, UTF_8) should include("readiness-query:3")
        fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(result.effectReceipt.get)).disposition shouldBe ScalaToolRestorationDisposition.Restored
      } finally fixture.close()
    }

    "refuse malformed, ambiguous and foreign readiness lists without retrying or source changes" in {
      Given("valid BSP association followed by a non-transient invalid LSP target response")
      val malformed = Vector(Json.Null, Json.arr(Json.fromInt(1)), Json.arr(Json.fromString("main"), Json.fromString("main")))
      val cases = malformed.map(_ -> ScalaToolDisposition.Unverified) :+
        (Json.arr(Json.fromString("foreign")) -> ScalaToolDisposition.Ineligible)
      cases.foreach { case (response, expected) =>
        val fixture = new ScalaToolSpecFixture(application = true, metalsTargetResponses = Vector(response))
        try {
          val path = _path("src/main/scala/Main.scala")
          val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
          val target = ScalaToolApplyTarget(MetalsCodeActionsTarget(reference, "local",
            ScalaToolProjectSelection(path, "main", ScalaToolSourceSet.Main), _diagnostic), Vector(path))
          When("the admitted child returns the invalid or foreign readiness list")
          val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsApply)))
          Then("the refusal and real termination are retained and no Quick Fix changes the source")
          result.observation.disposition shouldBe expected
          result.observation.reason shouldBe (if (expected == ScalaToolDisposition.Unverified) "metals-build-target-invalid"
            else "metals-build-target-mismatch")
          result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          result.effectReceipt.get.changes shouldBe empty
          val stderr = new String(result.processResult.stderr.content.toArray, UTF_8)
          stderr should include("readiness-query:1")
          stderr should not include "readiness-query:2"
          ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
          fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(result.effectReceipt.get)).disposition shouldBe ScalaToolRestorationDisposition.NoChange
        } finally fixture.close()
      }
    }

    "retain the real process deadline when Metals never becomes ready" in {
      Given("a Metals child returning empty readiness lists beyond its admitted process deadline")
      val fixture = new ScalaToolSpecFixture(application = true, metalsTargetResponses = Vector(Json.arr()), processTimeoutMillis = 3000L)
      try {
        val path = _path("src/main/scala/Main.scala")
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolApplyTarget(MetalsCodeActionsTarget(reference, "local",
          ScalaToolProjectSelection(path, "main", ScalaToolSourceSet.Main), _diagnostic), Vector(path))
        When("readiness remains pending while the driver owns the timeout and cleanup")
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsApply)))
        Then("the actual timeout, unchanged source and confirmed owned-process termination remain observable")
        result.observation.disposition shouldBe ScalaToolDisposition.TimedOut
        result.observation.reason shouldBe "tool-protocol-timeout"
        result.processResult.termination shouldBe ProcessExecutionTermination.TimedOut
        result.processReceipts.last.termination shouldBe ProcessExecutionTermination.TimedOut
        result.effectReceipt.get.changes shouldBe empty
        ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
        fixture.driver.terminationConfirmed shouldBe true
      } finally fixture.close()
    }

    "apply selected Metals actions in place and restore only matching postimages" in {
      Given("two separately admitted worktrees, a root instruction link and only explicit application grants")
      assume(Files.isExecutable(Paths.get(System.getProperty("java.home"), "bin", "java")))
      val fixture = new ScalaToolSpecFixture(application = true)
      val other = new ScalaToolSpecFixture(application = true)
      try {
        Files.createSymbolicLink(fixture.root.resolve("AGENTS.md"), Paths.get("ai/directive/core/AGENT.md"))
        val path = _path("src/main/scala/Main.scala")
        val original = Files.readString(fixture.root.resolve(path.value))
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "apply-candidate")))
        val target = ScalaToolApplyTarget(MetalsCodeActionsTarget(reference, "local",
          ScalaToolProjectSelection(path, "main", ScalaToolSourceSet.Main), _diagnostic), Vector(path))
        When("the typed write operation obtains the unique matching diagnostic and action")
        val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsApply)))
        Then("the actual source changed and the receipt retains preimage, diff and postimage")
        result.observation.disposition shouldBe ScalaToolDisposition.Proposed
        result.observation.project.get.mirrorSourceUri shouldBe fixture.root.resolve(path.value).toUri.toString
        val input = result.directInputEvidence.get
        input.workspace shouldBe reference.target
        input.workspaceRoot shouldBe fixture.root.toRealPath().toString
        input.workspaceDigest shouldBe reference.digest
        input.source shouldBe reference.sources.find(_.path == path).get
        input.sourceUri shouldBe fixture.root.resolve(path.value).toRealPath().toUri.toString
        input.buildTarget.displayName shouldBe "main"
        input.buildTarget.buildTargetUri shouldBe result.observation.project.get.buildTargetUri
        input.buildTarget.compilerOptions shouldBe result.observation.project.get.compilerOptions
        input.scalafix shouldBe None
        val receipt = result.effectReceipt.get
        receipt.complete shouldBe true
        receipt.changes.map(_.path) shouldBe Vector(path)
        receipt.changes.head.originalBytes shouldBe Some(original.getBytes(UTF_8).toVector)
        receipt.changes.head.postSha256 shouldBe Some(ScalaToolWorkspaceSnapshot.sha256(Files.readAllBytes(fixture.root.resolve(path.value)).toVector))
        input.source.sha256 shouldBe receipt.changes.head.originalSha256.get
        input.source.sha256 should not be receipt.changes.head.postSha256.get
        val ScalaToolExecutionResult(retainedtarget, retainedoperation, native, observation) = result
        retainedtarget shouldBe target
        retainedoperation shouldBe ScalaToolOperation.MetalsApply
        native shouldBe result.processResult
        observation shouldBe result.observation
        result.copy().productArity shouldBe 4
        receipt.changes.head.appliedDiff should include("+object Main")
        Files.readString(other.root.resolve(path.value)) shouldBe original
        Files.isSymbolicLink(fixture.root.resolve("AGENTS.md")) shouldBe true
        When("sm-workflow explicitly restores the matching effect")
        fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(receipt)).disposition shouldBe ScalaToolRestorationDisposition.Restored
        Files.readString(fixture.root.resolve(path.value)) shouldBe original
        When("a concurrent edit replaces the postimage before a later restoration")
        Files.writeString(fixture.root.resolve(path.value), "object Concurrent\n")
        val conflict = fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(receipt))
        Then("the conflicting file remains intact and cross-worktree restoration refuses")
        conflict.disposition shouldBe ScalaToolRestorationDisposition.Conflict
        Files.readString(fixture.root.resolve(path.value)) shouldBe "object Concurrent\n"
        other.evaluateC(UnitOfWorkOp.ScalaToolRestore(receipt)).isSuccess shouldBe false
      } finally { fixture.close(); other.close() }
    }

    "keep preview grants separate and reject stale identities and unprovisioned BSP recipes before source writes" in {
      Given("application and preview hosts for separate physical roots")
      assume(Files.isExecutable(Paths.get(System.getProperty("java.home"), "bin", "java")))
      val fixture = new ScalaToolSpecFixture(application = true)
      try {
        val path = _path("src/main/scala/Main.scala")
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val raw = MetalsCodeActionsTarget(reference, "local", ScalaToolProjectSelection(path, "main", ScalaToolSourceSet.Main), _diagnostic)
        val target = ScalaToolApplyTarget(raw, Vector(path))
        When("a preview capability is requested from an application-only host")
        fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(raw, ScalaToolOperation.MetalsCodeActions)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(raw, ScalaToolOperation.MetalsApply)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        When("the source changes after binding")
        Files.writeString(fixture.root.resolve(path.value), "object Changed\n")
        fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsApply)) shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        When("the generated descriptor is replaced after the new source is bound")
        val fresh = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "new-candidate")))
        Files.delete(fixture.root.resolve(".bsp/cncf.json"))
        val recipe = "{\"argv\":[\"/unprovisioned/executable\"],\"languages\":[\"scala\",\"java\"]}"
        Files.writeString(fixture.root.resolve(".bsp/foreign.json"), recipe)
        val result = fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target.copy(tool = raw.copy(workspace = fresh)), ScalaToolOperation.MetalsApply))
        Then("the original connection and source remain untouched")
        result shouldBe a[ScalaToolExecutionAttempt.AdmissionRejected]
        Files.readString(fixture.root.resolve(".bsp/foreign.json")) shouldBe recipe
        Files.readString(fixture.root.resolve(path.value)) shouldBe "object Changed\n"

      } finally fixture.close()
    }

    "retain incomplete observed effects when the first invoked process has no terminal evidence" in {
      Given("an admitted application and a first invocation that changes source before result capture fails")
      val fixture = new ScalaToolSpecFixture(application = true)
      try {
        val path = _path("src/main/scala/Main.scala")
        val original = Files.readAllBytes(fixture.root.resolve(path.value)).toVector
        val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val target = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
        val execution = ScalaToolExecutionAdmission.resolveC(fixture.context, target, ScalaToolOperation.ScalafmtApply).toOption.get
        var invocations = 0
        When("the invoked process changes the admitted source but returns no native result")
        val attempt = ScalaToolApplication.executeAttemptC(target, ScalaToolOperation.ScalafmtApply, execution, (_, _) => {
          invocations += 1
          Files.writeString(fixture.root.resolve(path.value), "object Partial\n")
          Consequence.serviceUnavailable("Fixture terminal evidence unavailable")
        }).toOption.get
        Then("the public uncertain attempt retains the real preimage, delta and postimage without a synthetic process receipt")
        invocations shouldBe 1
        attempt match {
          case ScalaToolExecutionAttempt.UncertainEffects(actual, operation, _, receipt, processes) =>
            actual shouldBe target
            operation shouldBe ScalaToolOperation.ScalafmtApply
            processes shouldBe empty
            receipt.complete shouldBe false
            receipt.changes.map(_.path) shouldBe Vector(path)
            receipt.changes.head.originalBytes shouldBe Some(original)
            receipt.changes.head.appliedDiff should include("+object Partial")
            receipt.changes.head.postSha256 shouldBe Some(ScalaToolWorkspaceSnapshot.sha256("object Partial\n".getBytes(UTF_8).toVector))
            fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(receipt)).disposition shouldBe ScalaToolRestorationDisposition.Uncertain
          case other => fail("Missing uncertain effect evidence: " + other)
        }
      } finally fixture.close()
    }

    "retain verified semantic inputs before a direct Scalafix edit and refuse stale or malformed data without a rule claim" in {
      Given("a no-Python admitted semantic rule and its source-matched SemanticDB")
      val fixture = new ScalaToolSpecFixture(scalaVersion = "2.13.14", compilerOptions = Vector("-Xsource:3"), application = true)
      try {
        val path = _path("src/main/scala/Main.scala")
        val semanticpath = _path("target/classes/META-INF/semanticdb/src/main/scala/Main.scala.semanticdb")
        val original = Files.readString(fixture.root.resolve(path.value))
        val sourcemd5 = java.security.MessageDigest.getInstance("MD5").digest(original.getBytes(UTF_8))
          .iterator.map(b => f"${b & 255}%02x").mkString
        def _field_(number: Int, text: String): Vector[Byte] = {
          val bytes = text.getBytes(UTF_8).toVector
          Vector(((number << 3) | 2).toByte, bytes.size.toByte) ++ bytes
        }
        def _data_(md5: String): Vector[Byte] = {
          val document = Vector(8.toByte, 4.toByte) ++ _field_(2, path.value) ++ _field_(11, md5)
          Vector(10.toByte, document.size.toByte) ++ document
        }
        Files.createDirectories(fixture.root.resolve(semanticpath.value).getParent)
        def _execute_(bytes: Vector[Byte]): ScalaToolExecutionResult = {
          Files.write(fixture.root.resolve(semanticpath.value), bytes.toArray)
          val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "semantic-candidate")))
          val semantic = ScalaToolSemanticDb(semanticpath, ScalaToolWorkspaceSnapshot.sha256(bytes))
          val target = ScalaToolApplyTarget(ScalafixPreviewTarget(reference, "local",
            ScalaToolProjectSelection(path, "main", ScalaToolSourceSet.Main), _diagnostic, "SemanticRule", Some(semantic)), Vector(path))
          _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafixApply)))
        }
        When("the semantic rule is actually invoked on the verified bytes")
        val bytes = _data_(sourcemd5)
        val result = _execute_(bytes)
        Then("the old source identity, effective source dialect inputs and verified semantic document survive the edit")
        result.observation.disposition shouldBe ScalaToolDisposition.Proposed
        val input = result.directInputEvidence.get
        val fix = input.scalafix.get
        input.source.sha256 shouldBe result.effectReceipt.get.changes.head.originalSha256.get
        fix.rule shouldBe "SemanticRule"
        fix.termination shouldBe ProcessExecutionTermination.Exited(0)
        fix.dialect shouldBe ScalaToolDialectEvidence("2.13.14", Vector("-Xsource:3"))
        fix.classpath shouldBe input.buildTarget.classpath
        fix.semanticDb.get shouldBe ScalaToolVerifiedSemanticDb(
          ScalaToolSemanticDb(semanticpath, ScalaToolWorkspaceSnapshot.sha256(bytes)),
          fixture.root.resolve("target/classes").toRealPath().toString, path.value, sourcemd5)
        result.processReceipts.size shouldBe 3
        fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(result.effectReceipt.get)).disposition shouldBe ScalaToolRestorationDisposition.Restored
        When("the source association is stale, duplicated or malformed")
        Vector(_data_("0" * 32), bytes ++ bytes, bytes.dropRight(1)).foreach { bad =>
          val refused = _execute_(bad)
          Then("no CLI rule invocation or semantic proof is invented")
          refused.directInputEvidence.get.scalafix shouldBe None
          refused.effectReceipt.get.changes shouldBe empty
          refused.processReceipts.size shouldBe 1
          Files.readString(fixture.root.resolve(path.value)) shouldBe original
        }
      } finally fixture.close()
    }

    "apply Scalafix and Scalafmt while distinguishing excluded controls, no-op and explicit restoration" in {
      Given("bounded application declarations without an installed sandbox executable")
      assume(Files.isExecutable(Paths.get(System.getProperty("java.home"), "bin", "java")))
      val fixture = new ScalaToolSpecFixture(application = true)
      try {
        val path = _path("src/main/scala/Main.scala")
        val excluded = _path("src/main/scala/Excluded.scala")
        def _bind_() = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
        val reference = _bind_()
        val fix = ScalaToolApplyTarget(ScalafixPreviewTarget(reference, "local",
          ScalaToolProjectSelection(path, "main", ScalaToolSourceSet.Main), _diagnostic, "FixtureRule"), Vector(path))
        When("the selected Scalafix rule writes its source")
        val fixed = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(fix, ScalaToolOperation.ScalafixApply)))
        Then("the real file contains the fix, and only explicit restoration reverses it")
        fixed.observation.disposition shouldBe ScalaToolDisposition.Proposed
        val input = fixed.directInputEvidence.get
        input.workspace shouldBe reference.target
        input.source shouldBe reference.sources.find(_.path == path).get
        input.buildTarget.sourceSet shouldBe ScalaToolSourceSet.Main
        input.scalafix shouldBe Some(ScalaToolScalafixInputEvidence("FixtureRule",
          ScalaToolDialectEvidence("3.3.8", Vector("-Wunused:all")), Vector.empty, None, ProcessExecutionTermination.Exited(0)))
        Files.readString(fixture.root.resolve(path.value)) should include("n=2")
        fixture.evaluate(UnitOfWorkOp.ScalaToolRestore(fixed.effectReceipt.get)).disposition shouldBe ScalaToolRestorationDisposition.Restored
        When("the formatter applies to an eligible file and an excluded control")
        val format = ScalaToolApplyTarget(ScalafmtPreviewTarget(_bind_(), "local", Vector(path, excluded), _path(".scalafmt.conf")), Vector(path, excluded))
        val formatted = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(format, ScalaToolOperation.ScalafmtApply)))
        Then("only the eligible source changes and a fresh second application is a no-op")
        formatted.observation.files.map(_.disposition) shouldBe Vector("changed", "excluded")
        formatted.effectReceipt.get.changes.map(_.path) shouldBe Vector(path)
        Files.readString(fixture.root.resolve(excluded.value)) shouldBe "object Excluded{val n=1}\n"
        val again = format.copy(tool = format.tool.asInstanceOf[ScalafmtPreviewTarget].copy(workspace = _bind_()))
        val noop = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(again, ScalaToolOperation.ScalafmtApply)))
        noop.observation.disposition shouldBe ScalaToolDisposition.Empty
        noop.effectReceipt.get.changes shouldBe empty
      } finally fixture.close()
    }
  }

  "Direct worktree qualification" should {
    if (sys.env.contains("CNCF_SCALA_TOOL_DIRECT_SCOPE_FIXTURE")) {
    "bind the large worktree and discover its main source through the admitted BSP" in {
      val location = sys.env("CNCF_SCALA_TOOL_DIRECT_SCOPE_FIXTURE")
        val fixture = new ScalaToolApplicationFixture("large-worktree", Some(Paths.get(location)))
        var primary = Option.empty[Throwable]
        val effects = scala.collection.mutable.ArrayBuffer.empty[ScalaToolEffectReceipt]
        try {
          val (bytes, links) = fixture.worktreeShape
          withClue(s"large worktree bytes=$bytes nested links=$links: ") {
            bytes should be > (64L * 1024L * 1024L)
            links should be > 0
          }
          fixture.requireProvisionedMetaBuild()
          val streams = fixture.moduleStreamPaths
          if (streams.nonEmpty) {
            fixture.failedCompileEvidence() // warm the real sbt outputs before candidate binding
            val warmTarget = ScalaToolBspDiscoveryTarget(fixture.reference(0), fixture.profile, fixture.path("mainSource"))
            val warm = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(warmTarget, ScalaToolOperation.BspTargetDiscovery)))
            require(warm.processReceipts.nonEmpty && warm.processReceipts.forall(_.termination == ProcessExecutionTermination.Exited(0)),
              "Warm BSP must actually terminate successfully")
            fixture.awaitFixtureSbtIdle("warm-bsp", warm)
          }
          val other = fixture.reference(1)
          val reference = fixture.reference(0)
          val compileScopeBefore = fixture.scopedObservation()
          val failedCompile = fixture.failedCompileEvidence()
          fixture.recordScopedChanges("failed-compile", compileScopeBefore, fixture.scopedObservation())
          withClue(s"failed Compile evidence=$failedCompile: ") {
            failedCompile.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
            failedCompile.candidateDigest shouldBe reference.digest
          }
          val source = fixture.path("mainSource")
          val sourceFile = fixture.physicalSource(source)
          val diagnostic = failedCompile.diagnostics.filter(d => d.source.path == sourceFile.toString &&
            d.message == fixture.diagnostic.message)
          diagnostic.size shouldBe 1
          diagnostic.head.source.sha256 shouldBe ScalaToolWorkspaceSnapshot.sha256(fixture.readBytes(source))
          val target = ScalaToolBspDiscoveryTarget(reference, fixture.profile, source)
          withClue("candidate remains valid before BSP discovery: ") {
            ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
          }
          val beforeStreams = fixture.moduleStreamObservations(streams)
          val bspScopeBefore = fixture.scopedObservation()
          val result = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)))
          val afterStreams = fixture.moduleStreamObservations(streams)
          fixture.recordScopedChanges("bsp-discovery", bspScopeBefore, fixture.scopedObservation())
          if (streams.nonEmpty) fixture.recordModuleStreamObservations(beforeStreams, afterStreams)
          val discovery = result.targetDiscovery.get
          withClue(s"BSP discovery=$discovery receipts=${result.processReceipts}: ") {
            discovery.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unique
          }
          discovery.source.path shouldBe source
          discovery.selection should not be empty
          discovery.selection.get.target.workspace.digest shouldBe failedCompile.candidateDigest
          discovery.selection.get.source.sha256 shouldBe diagnostic.head.source.sha256
          result.processReceipts.map(_.termination).distinct shouldBe Vector(ProcessExecutionTermination.Exited(0))
          if (streams.nonEmpty) fixture.awaitFixtureSbtIdle("counted-bsp", result)
          ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
          val metals = discovery.selection.get.metalsTargetC(fixture.diagnostic).toOption.get
          val action = ScalaToolApplyTarget(metals, Vector(source), fixture.optionalText("metalsActionTitle"))
          action.actionTitle should not be empty
          if (streams.nonEmpty) fixture.provisionMetalsChoice(action)
          def _metalsAttempt_(): ScalaToolExecutionResult = {
            val result = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(action, ScalaToolOperation.MetalsApply)))
            result.effectReceipt.foreach(effects += _)
            result
          }
          var fixed = _metalsAttempt_()
          var attempts = 1
          def _safeToRetry_(result: ScalaToolExecutionResult): Boolean =
            result.observation.disposition == ScalaToolDisposition.Unavailable &&
              result.observation.reason == "action-selection-ambiguous-or-missing" &&
              result.processReceipts.nonEmpty &&
              result.processReceipts.forall(_.termination == ProcessExecutionTermination.Exited(0)) &&
              result.protocolFailure.isEmpty &&
              result.effectReceipt.exists(receipt => receipt.complete && receipt.changes.isEmpty) &&
              ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess
          while (attempts < 3 && _safeToRetry_(fixed)) {
            fixed = _metalsAttempt_()
            attempts += 1
          }
          withClue(s"Metals observation=${fixed.observation} receipts=${fixed.processReceipts}: ") {
            fixed.observation.disposition shouldBe ScalaToolDisposition.Proposed
            fixed.observation.actions.count(_.title == action.actionTitle.get) shouldBe 1
          }
          fixed.effectReceipt.get.complete shouldBe true
          fixed.effectReceipt.get.changes.map(_.path) shouldBe Vector(source)
          fixture.validate(SbtOperation.Compile, effects.toVector)
          val semanticpath = fixture.semanticDbPath
          val semantic = ScalaToolSemanticDb(semanticpath, ScalaToolWorkspaceSnapshot.sha256(fixture.readBytes(semanticpath)))
          val fixsource = fixture.path("semanticSource")
          val fixdiagnostic = ScalaToolDiagnostic(ScalaToolRange(
            ScalaToolPosition(fixture.int("semanticDiagnosticLine", 0), fixture.int("semanticDiagnosticStart", 0)),
            ScalaToolPosition(fixture.int("semanticDiagnosticLine", 0), fixture.int("semanticDiagnosticEnd", 0))),
            fixture.text("semanticDiagnosticMessage"))
          val fixtarget = ScalaToolApplyTarget(ScalafixPreviewTarget(fixture.reference(0), fixture.profile,
            ScalaToolProjectSelection(fixsource, fixture.text("mainTarget"), ScalaToolSourceSet.Main),
            fixdiagnostic, fixture.text("scalafixRule"), Some(semantic)), Vector(fixsource))
          val fix = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(fixtarget, ScalaToolOperation.ScalafixApply)))
          fix.effectReceipt.foreach(effects += _)
          withClue(s"Scalafix observation=${fix.observation} receipts=${fix.processReceipts}: ") {
            fix.observation.disposition shouldBe ScalaToolDisposition.Proposed
          }
          fix.observation.rule shouldBe Some(fixture.text("scalafixRule"))
          val files = Vector(fixture.path("formatEligible"), fixture.path("formatExcluded"))
          val formatter = ScalaToolApplyTarget(ScalafmtPreviewTarget(fixture.reference(0), fixture.profile,
            files, fixture.path("formatterConfig")), files)
          val formatted = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(formatter, ScalaToolOperation.ScalafmtApply)))
          formatted.effectReceipt.foreach(effects += _)
          withClue(s"Scalafmt observation=${formatted.observation} receipts=${formatted.processReceipts}: ") {
            formatted.observation.files.map(_.disposition) shouldBe Vector("changed", "excluded")
          }
          fixture.validate(SbtOperation.Compile, effects.toVector)
          ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
        } catch { case NonFatal(e) => primary = Some(e); throw e }
        finally ScalaToolFixtureCleanup.complete(primary, effects.reverseIterator.map(receipt => () => {
          val restored = fixture.run(UnitOfWorkOp.ScalaToolRestore(receipt))
          require(Set(ScalaToolRestorationDisposition.Restored, ScalaToolRestorationDisposition.NoChange).contains(restored.disposition))
          ()
        }).toVector :+ (() => fixture.close()))
    }
    }
  }
}

private final class ScalaToolDslBehavior(val behaviorCore: Behavior.Core) extends Behavior {
  def discoveryattempt(target: ScalaToolBspDiscoveryTarget) = scala_bsp_target_discovery_attempt(target)
  def metalsattempt(target: MetalsCodeActionsTarget) = metals_code_actions_attempt(target)
  def fixattempt(target: ScalafixPreviewTarget) = scalafix_preview_attempt(target)
  def formatattempt(target: ScalafmtPreviewTarget) = scalafmt_preview_attempt(target)
  def formatattempt(target: ScalafmtEffectivePreviewTarget) = scalafmt_preview_attempt(target)
  def dialogue(request: ProcessExecutionRequest, protocol: ProcessExecutionDialogue => Consequence[Unit]) = process_dialogue(request)(protocol)
  def oneshot(request: ProcessExecutionRequest) = process_exec(request)
}

/** Explicit TestOnly qualification with a fresh Metals database and real sbt BSP. */
@org.scalatest.tags.Slow
final class ScalaToolMetalsAutomaticLiveSpec extends AnyWordSpec with Matchers {
  "The real Metals operation" should {
    "connect to the registered sbt server, apply one Quick Fix and compile the resulting bytes" in {
      val location = sys.env.getOrElse("CNCF_SCALA_TOOL_AUTOMATIC_METALS_FIXTURE",
        fail("Provide a disposable real sbt fixture with no preselected Metals build server"))
      val fixture = new ScalaToolApplicationFixture("automatic-metals", Some(Paths.get(location)))
      val effects = scala.collection.mutable.ArrayBuffer.empty[ScalaToolEffectReceipt]
      var primary = Option.empty[Throwable]
      try {
        fixture.requireProvisionedMetaBuild()
        val source = fixture.path("mainSource")
        val root = fixture.workspaceRoot
        Files.notExists(root.resolve(".metals")) shouldBe true
        val (compiler, process) = fixture.failedCompileCapture()
        compiler.disposition shouldBe SbtCompilerEvidenceDisposition.Authoritative
        fixture.optionalText("expectedJavaHome").foreach { home =>
          val output = new String((process.stdout.content ++ process.stderr.content).toArray, UTF_8)
          output should include(s"P17-16 JAVA_HOME readback: ${home}")
        }
        val other = fixture.reference(1)
        val binding = fixture.reference(0)
        val reference = fixture.run(UnitOfWorkOp.ScalaToolBindCompilerEvidence(binding.target, compiler, process))
        val discovered = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(
          ScalaToolBspDiscoveryTarget(reference, fixture.profile, source), ScalaToolOperation.BspTargetDiscovery)))
        discovered.targetDiscovery.get.disposition shouldBe ScalaToolBspDiscoveryDisposition.Unique
        discovered.processReceipts.map(_.termination) shouldBe Vector(ProcessExecutionTermination.Exited(0))
        fixture.awaitFixtureSbtIdle("automatic-metals-discovery", discovered)
        val metals = discovered.targetDiscovery.get.selection.get.metalsTargetC(fixture.diagnostic).toOption.get
        val action = ScalaToolApplyTarget(metals, Vector(source), fixture.optionalText("metalsActionTitle"))
        fixture.optionalText("wrongBspExecutable").foreach { wrong =>
          val descriptor = root.resolve(".bsp/sbt.json")
          val original = Files.readAllBytes(descriptor)
          val json = io.circe.parser.parse(new String(original, UTF_8)).toOption.get
          val argv = json.hcursor.get[Vector[String]]("argv").toOption.get
          try {
            Files.writeString(descriptor, json.mapObject(_.add("argv",
              Json.fromValues((wrong +: argv.drop(1)).map(Json.fromString)))).noSpaces)
            fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(action, ScalaToolOperation.MetalsApply)) match {
              case ScalaToolExecutionAttempt.AdmissionRejected(_, _, failure) =>
                failure.show should include("unprovisioned-existing-bsp-connection")
              case other => fail(s"An unrelated BSP Java alias must be rejected before launch: ${other}")
            }
          } finally Files.write(descriptor, original)
        }
        val second = root.resolve(".bsp/alternate.json")
        val alternate = Json.obj("name" -> Json.fromString("sbt"), "version" -> Json.fromString("1"),
          "bspVersion" -> Json.fromString("2.1.0"), "languages" -> Json.arr(Json.fromString("scala")),
          "argv" -> Json.arr(Json.fromString("/usr/bin/false")))
        Files.writeString(second, alternate.noSpaces)
        try fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(action, ScalaToolOperation.MetalsApply)) match {
          case ScalaToolExecutionAttempt.AdmissionRejected(_, _, failure) => failure.show should include("ambiguous-bsp-connection")
          case other => fail(s"Same-name BSP descriptors must be rejected before launch: $other")
        }
        finally Files.writeString(second, alternate.mapObject(_.add("name", Json.fromString("fixture-other-bsp"))).noSpaces)
        val first = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(
          action.copy(actionTitle = Some("CNCF deliberately absent Quick Fix")), ScalaToolOperation.MetalsApply)))
        withClue(s"Fresh automatic selection: ${first.observation}, ${first.protocolFailure.map(_.show)}: ") {
          first.observation.reason shouldBe "action-selection-ambiguous-or-missing"
          first.observation.actions.map(_.title) should contain(action.actionTitle.get)
          first.effectReceipt.get.complete shouldBe true
          first.effectReceipt.get.changes shouldBe empty
          first.processReceipts.map(_.termination) shouldBe Vector.fill(2)(ProcessExecutionTermination.Exited(0))
        }
        val result = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(action, ScalaToolOperation.MetalsApply)))
        result.effectReceipt.foreach(effects += _)
        fixture.optionalText("expectedJavaHome").foreach { home =>
          val output = result.processReceipts.map(process => new String(process.stderr.content.toArray, UTF_8)).mkString
          output should include(s"java.home = ${home}")
        }
        withClue(s"${result.observation}, ${result.protocolFailure.map(_.show)}: ") {
          result.observation.disposition shouldBe ScalaToolDisposition.Proposed
          result.processReceipts.map(_.termination) shouldBe Vector.fill(2)(ProcessExecutionTermination.Exited(0))
          result.effectReceipt.get.changes.map(_.path) shouldBe Vector(source)
          result.effectReceipt.get.complete shouldBe true
        }
        fixture.validate(SbtOperation.Compile, effects.toVector)
        ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
      } catch { case NonFatal(e) => primary = Some(e); throw e }
      finally ScalaToolFixtureCleanup.complete(primary, effects.reverseIterator.map(receipt => () => {
        val restored = fixture.run(UnitOfWorkOp.ScalaToolRestore(receipt))
        restored.disposition shouldBe ScalaToolRestorationDisposition.Restored
        ()
      }).toVector :+ (() => fixture.close()))
    }
  }
}

/** Explicit TestOnly qualification. The host supplies harmless prepared projects and provisioned real tools. */
@org.scalatest.tags.Slow
final class ScalaToolExecutionLiveSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "The provisioned real Scala tools" should {
    "observe main and test targets in two admitted workspaces and retain actual preview receipts" in {
      Given("a retained v10 host plan and two explicitly marked harmless projects")
      val fixturepath = Paths.get(sys.env.getOrElse("CNCF_SCALA_TOOL_LIVE_FIXTURE",
        fail("Missing live qualification prerequisite: CNCF_SCALA_TOOL_LIVE_FIXTURE must name an absolute prepared fixture JSON")))
      fixturepath.isAbsolute shouldBe true
      val fixture = io.circe.parser.parse(Files.readString(fixturepath)).toOption.get.hcursor
      def _text_(name: String): String = fixture.get[String](name).toOption.getOrElse(fail(s"Missing live fixture $name"))
      def _path_(name: String): WorkspaceRelativePath = WorkspaceRelativePath.parseC(_text_(name)).toOption.get
      val planpath = Paths.get(_text_("plan"))
      planpath.isAbsolute shouldBe true
      val plan = RuntimeProcessExecutionPlanCodec.decode(org.goldenport.configuration.ConfigurationValue.StringValue(
        Files.readString(planpath))).toOption.getOrElse(fail("Live host plan admission failed"))
      plan.schemaVersion shouldBe RuntimeProcessExecutionPlanCodec.SCHEMA_V10
      val ids = fixture.get[Vector[String]]("workspaceIds").toOption.get.map(WorkspaceId.parseC(_).toOption.get)
      ids.distinct.size shouldBe 2
      ids.size shouldBe 2
      val owner = ComponentId(_text_("component"))
      val base = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "scala-tool-live-spec").toAbsolutePath), "run-")
      val targetroot = Paths.get("target").toAbsolutePath.toRealPath()
      ids.foreach { id =>
        val path = plan.workspaceAdmissionOption.get.bindingC(id).toOption.get.workingDirectoryC.toOption.get
        path.startsWith(targetroot) shouldBe true
        Files.readString(path.resolve(".cncf-scala-tool-fixture")).trim shouldBe "CNCF-P34-HARMLESS"
      }
      val driver = new LocalProcessExecutionDriver()
      val receipts = scala.collection.mutable.ArrayBuffer.empty[Json]
      val space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(WorkAreaId("scala_tools_live"),
        WorkArea.Limit(None, None, None), Files.createDirectory(base.resolve("areas")))))
      GlobalContext.set(GlobalContext(space))
      val execution = ExecutionContext.create()
      val runtime = ScopeContext(ScopeKind.Runtime, "scala-tool-live", None, execution.observability,
        processexecutiondriveroption = Some(driver), processexecutionadmissionoption = Some(plan.admission),
        workspaceExecutionAdmissionOption = plan.workspaceAdmissionOption)
      val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
      val context = execution.withScope(Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown)
        .createChildScope(ScopeKind.Service, "qualification").createChildScope(ScopeKind.Action, "preview"))
      def _run_[A](operation: UnitOfWorkOp[A]): A = {
        val uow = new UnitOfWork(context)
        try new UnitOfWorkInterpreter(uow).interpret(operation).toOption.getOrElse(fail("Typed live operation failed before a result"))
        finally uow.dispose()
      }
      def _observed_(attempt: ScalaToolExecutionAttempt): ScalaToolExecutionResult = attempt match {
        case ScalaToolExecutionAttempt.Observed(result) =>
          def _base64_(bytes: Vector[Byte]): Json = Json.fromString(java.util.Base64.getEncoder.encodeToString(bytes.toArray))
          receipts += Json.obj("workspace" -> Json.fromString(result.target.workspace.target.workspaceId.value),
            "sourceDigest" -> Json.fromString(result.target.workspace.digest), "operation" -> Json.fromString(result.operation.wireName),
            "termination" -> Json.fromString(result.processResult.termination.toString),
            "stdoutBase64" -> _base64_(result.processResult.stdout.content), "stderrBase64" -> _base64_(result.processResult.stderr.content),
            "stdoutBytes" -> Json.fromLong(result.processResult.stdout.byteCount), "stderrBytes" -> Json.fromLong(result.processResult.stderr.byteCount),
            "stdoutTruncated" -> Json.fromBoolean(result.processResult.stdout.truncated), "stderrTruncated" -> Json.fromBoolean(result.processResult.stderr.truncated),
            "elapsedMillis" -> Json.fromLong(result.processResult.elapsedMillis), "observation" -> Json.fromString(result.observation.toString))
          info(s"Real typed ${result.operation.wireName}: ${result.processResult.termination}, ${result.observation}")
          result.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          result
        case other => fail(s"Real tool qualification did not produce an execution receipt: $other")
      }
      try {
        val references = ids.map(id => _run_(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(id, "qualification-source-snapshot"))))
        val diagnostic = ScalaToolDiagnostic(ScalaToolRange(ScalaToolPosition(
          fixture.get[Int]("diagnosticLine").toOption.get, fixture.get[Int]("diagnosticStart").toOption.get),
          ScalaToolPosition(fixture.get[Int]("diagnosticLine").toOption.get, fixture.get[Int]("diagnosticEnd").toOption.get)),
          _text_("diagnosticMessage"), fixture.get[Option[String]]("diagnosticCode").toOption.flatten)
        val profile = _text_("profile")
        When("Metals is connected to each actual snapshot's provisioned BSP for main and test")
        references.foreach { reference =>
          Vector(("mainSource", "mainTarget", ScalaToolSourceSet.Main),
            ("testSource", "testTarget", ScalaToolSourceSet.Test)).foreach { case (file, name, sourceset) =>
            val target = MetalsCodeActionsTarget(reference, profile, ScalaToolProjectSelection(_path_(file), _text_(name), sourceset), diagnostic)
            val result = _observed_(_run_(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsCodeActions)))
            Then("the real Metals engine returns a source-bound proposal and target metadata")
            result.observation.disposition shouldBe ScalaToolDisposition.Proposed
            result.observation.actions should not be empty
            result.observation.project.get.sourceSet shouldBe sourceset
            result.observation.engineVersion.get.toLowerCase should not include ("fixture")
          }
        }
        When("an explicit rule and two selected formatter files are previewed")
        val reference = references.head
        val semantic = fixture.get[Option[Json]]("semanticDb").toOption.flatten.map { value =>
          ScalaToolSemanticDb(WorkspaceRelativePath.parseC(value.hcursor.get[String]("path").toOption.get).toOption.get,
            value.hcursor.get[String]("sha256").toOption.get)
        }
        val fix = ScalafixPreviewTarget(reference, profile, ScalaToolProjectSelection(_path_("mainSource"),
          _text_("mainTarget"), ScalaToolSourceSet.Main), diagnostic, _text_("scalafixRule"), semantic)
        val fixed = _observed_(_run_(UnitOfWorkOp.ScalaToolExecAttempt(fix, ScalaToolOperation.ScalafixPreview)))
        fixed.observation.disposition shouldBe ScalaToolDisposition.Proposed
        fixed.observation.files.head.proposedText should not be empty
        val format = ScalafmtPreviewTarget(reference, profile, Vector(_path_("formatEligible"), _path_("formatExcluded")), _path_("formatterConfig"))
        val formatted = _observed_(_run_(UnitOfWorkOp.ScalaToolExecAttempt(format, ScalaToolOperation.ScalafmtPreview)))
        Then("the real engines produce a nonempty eligible proposal and retain the excluded control")
        formatted.observation.disposition shouldBe ScalaToolDisposition.Proposed
        formatted.observation.files.map(_.disposition) shouldBe Vector("changed", "excluded")
        When("the same real formatter sees malformed Scala and a separately invalid configuration")
        val malformed = _observed_(_run_(UnitOfWorkOp.ScalaToolExecAttempt(
          format.copy(files = Vector(_path_("formatMalformed"))), ScalaToolOperation.ScalafmtPreview)))
        val invalidconfig = _observed_(_run_(UnitOfWorkOp.ScalaToolExecAttempt(
          format.copy(files = Vector(_path_("formatEligible")), configuration = _path_("invalidFormatterConfig")),
          ScalaToolOperation.ScalafmtPreview)))
        Then("parse errors retain a per-file observation and diagnostics while configuration failure remains an engine failure")
        malformed.observation.disposition shouldBe ScalaToolDisposition.Failed
        malformed.observation.reason shouldBe "formatter-preview"
        malformed.observation.files.map(_.disposition) shouldBe Vector("parse-error")
        malformed.observation.files.head.proposedText shouldBe None
        new String(malformed.processResult.stderr.content.toArray, UTF_8) should include("formatter-diagnostic:")
        invalidconfig.observation.disposition shouldBe ScalaToolDisposition.Failed
        invalidconfig.observation.reason shouldBe "formatter-engine-failure"
        invalidconfig.observation.files shouldBe empty
        references.foreach(reference => ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true)
      } finally {
        val origin = Option(classOf[ScalaToolExecutionLiveSpec].getProtectionDomain.getCodeSource).map(_.getLocation.toString)
        Files.writeString(base.resolve("evidence.json"), Json.obj("fixture" -> Json.fromString(fixturepath.toString),
          "plan" -> Json.fromString(planpath.toString), "testCodeOrigin" -> origin.fold(Json.Null)(Json.fromString),
          "receipts" -> Json.fromValues(receipts.toVector)).spaces2)
        info(s"Real tool qualification evidence: ${base.resolve("evidence.json")}")
        driver.close()
      }
    }


  }
}

private final class ScalaToolSpecFixture(scalaVersion: String = "3.3.8",
  compilerOptions: Vector[String] = Vector("-Wunused:all"), application: Boolean = false,
  metalsTargetResponses: Vector[Json] = Vector(Json.arr(Json.fromString("main"), Json.fromString("test"))),
  processTimeoutMillis: Long = 20000L, processDriver: Option[ProcessExecutionDriver] = None,
  effectivePreviewEnabled: Boolean = true, compilerEvidenceAliases: Boolean = false) extends AutoCloseable {
  val workspaceId: WorkspaceId = WorkspaceId.parseC("project").toOption.get
  val validationWorkspaceId: WorkspaceId = WorkspaceId.parseC("project-validation").toOption.get
  val unrelatedWorkspaceId: WorkspaceId = WorkspaceId.parseC("unrelated-project").toOption.get
  val readOnlyWorkspaceId: WorkspaceId = WorkspaceId.parseC("project-read-only").toOption.get
  val owner: ComponentId = ComponentId("org.goldenport.spec.ScalaToolOwner")
  val area: Path = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "scala-tool-dsl-spec").toAbsolutePath), "fixture-")
  val root: Path = Files.createDirectory(area.resolve("project"))
  Vector("src/main/scala/Main.scala" -> "object Main{val n=1}\n",
    "src/test/scala/MainSpec.scala" -> "object MainSpec{val n=1}\n",
    "src/main/scala/Excluded.scala" -> "object Excluded{val n=1}\n",
    ".scalafmt.conf" -> "version = 3.8.6\nproject.excludeFilters = [\".*Excluded.*\"]\n").foreach { case (name, text) =>
      Files.createDirectories(root.resolve(name).getParent)
      Files.writeString(root.resolve(name), text)
    }
  val driver = new LocalProcessExecutionDriver()
  private val _limits = ProcessExecutionLimits(Some(5000L), Some(processTimeoutMillis), Some(2000L), Some(1048576L),
    Some(1048576L), Some(1048576L), Some(32L), Some(131072L), Some(8L), Some(1048576L), Some(8388608L))
  private val _python = Paths.get("/usr/bin/python3")
  private val _server = "fixture_scala_version = " + Json.fromString(scalaVersion).noSpaces +
    "\nfixture_application = " + (if (application) "True" else "False") +
    "\nfixture_compiler_options = " + Json.fromValues(compilerOptions.map(Json.fromString)).noSpaces +
    "\n" + ScalaToolSpecServer.source
  private val _declarations = ScalaToolOperation.values.toVector.filter(op => op.usesDirectWorkspace == application &&
    op != ScalaToolOperation.MetalsPrepare &&
    (effectivePreviewEnabled || op != ScalaToolOperation.ScalafmtEffectivePreview)).map { operation =>
    val mode = operation.previewOperation match {
      case ScalaToolOperation.BspTargetDiscovery => "bsp"
      case ScalaToolOperation.MetalsCodeActions => "metals"
      case ScalaToolOperation.ScalafixPreview => "fix"
      case ScalaToolOperation.ScalafmtPreview => "format"
      case _ => throw new IllegalArgumentException("Expected normalized preview operation")
    }
    ScalaToolRuntimeDeclaration(workspaceId, "local", operation,
      ProcessCapabilityId.parseC("fixture-" + operation.wireName).toOption.get, "fixture-" + operation.wireName,
      Paths.get(if (application) "/missing/python-not-selected" else _python.toString), Paths.get(if (application) "/missing/not-required-sandbox" else "/usr/bin/sandbox-exec"),
      if (application) ScalaToolSpecCommand.javaExecutable else _python,
      if (application) ScalaToolSpecCommand.prefix ++ Vector(mode, scalaVersion, Json.fromValues(compilerOptions.map(Json.fromString)).noSpaces,
        Json.fromValues(metalsTargetResponses).noSpaces)
        else Vector("-I", "-B", "-c", _server, mode, root.resolve("src/main/scala/Main.scala").toString),
      Some(if (application) ScalaToolSpecCommand.javaExecutable else _python),
      if (application) ScalaToolSpecCommand.prefix ++ Vector("bsp", scalaVersion, Json.fromValues(compilerOptions.map(Json.fromString)).noSpaces,
        Json.fromValues(metalsTargetResponses).noSpaces)
        else Vector("-I", "-B", "-c", _server, "bsp"),
      if (operation.previewOperation == ScalaToolOperation.ScalafixPreview) Vector(ScalaToolRule("FixtureRule", false), ScalaToolRule("SemanticRule", true)) else Vector.empty,
      Vector.empty, _limits, Map("PATH" -> "/usr/bin:/bin", "HOME" -> area.toString))
  }
  if (application) {
    Files.createDirectory(root.resolve(".bsp"))
    val bsp = _declarations.find(_.operation == ScalaToolOperation.MetalsApply).get
    Files.writeString(root.resolve(".bsp/cncf.json"), Json.obj("argv" -> Json.fromValues(
      (bsp.bspExecutable.toVector.map(_.toString) ++ bsp.bspArguments).map(Json.fromString)),
      "languages" -> Json.arr(Json.fromString("scala"), Json.fromString("java"))).noSpaces)
  }
  val dialogueCapability: ProcessCapabilityId = ProcessCapabilityId.parseC("fixture-dialogue").toOption.get
  private val _genericargs = Vector("""{ print NR ":" $0; fflush(); if (NR == 2) exit }""")
  private val _generic = ProcessProgramDefinition.fromRuntimeC(dialogueCapability, "fixture-dialogue", "/usr/bin/awk",
    _genericargs, ProcessArgumentPolicy(_genericargs, admission = ProcessArgumentAdmission.Template,
      permittedArgumentTemplates = Set(ProcessArgumentTemplate(Vector.empty))), _limits, Set.empty).toOption.get
  private val _workspace_aliases = if (compilerEvidenceAliases) Vector(
    WorkspaceRuntimeDeclaration(validationWorkspaceId, root),
    WorkspaceRuntimeDeclaration(unrelatedWorkspaceId, Files.createDirectory(area.resolve("unrelated-project"))),
    WorkspaceRuntimeDeclaration(readOnlyWorkspaceId, root)) else Vector.empty
  private val _workspace_grants = Vector(WorkspaceGrant(owner, workspaceId, WorkspacePermission.Manage)) ++
    (if (compilerEvidenceAliases) Vector(
      WorkspaceGrant(owner, validationWorkspaceId, WorkspacePermission.Manage),
      WorkspaceGrant(owner, unrelatedWorkspaceId, WorkspacePermission.Manage),
      WorkspaceGrant(owner, readOnlyWorkspaceId, WorkspacePermission.ReadOnly)) else Vector.empty)
  private val _declaration = RuntimeProcessExecutionPlanDeclaration(Vector(_generic),
    Map(owner -> (_declarations.map(d => ProcessExecutionGrant(d.capability)) :+ ProcessExecutionGrant(dialogueCapability))), RuntimeProcessExecutionPlanCodec.SCHEMA_V10,
    Vector(WorkspaceRuntimeDeclaration(workspaceId, root)) ++ _workspace_aliases, _workspace_grants,
    scalaToolDeclarations = _declarations)
  // Exercise the ordinary JSON declaration/grant path rather than injecting prepared process admission.
  val plan: RuntimeProcessExecutionPlan = RuntimeProcessExecutionPlanDeclarationCodec.encode(_declaration)
    .flatMap(RuntimeProcessExecutionPlanCodec.decode) match {
      case Consequence.Success(value) => value
      case Consequence.Failure(conclusion) => throw new IllegalStateException("Scala tool fixture host admission failed: " + conclusion)
    }
  private val _space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(WorkAreaId("scala_tools_fixture"),
    WorkArea.Limit(None, None, None), Files.createDirectory(area.resolve("areas")))))
  GlobalContext.set(GlobalContext(_space))
  private val _execution = ExecutionContext.create()
  private val _runtime = ScopeContext(ScopeKind.Runtime, "scala-tool-spec", None, _execution.observability,
    processexecutiondriveroption = Some(processDriver.getOrElse(driver)), processexecutionadmissionoption = Some(plan.admission),
    workspaceExecutionAdmissionOption = plan.workspaceAdmissionOption)
  private val _component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
  val context: ExecutionContext = _execution.withScope(Component.Context(owner.name, _runtime, _component, ComponentOrigin.Unknown)
    .createChildScope(ScopeKind.Service, "fixture").createChildScope(ScopeKind.Action, "fixture"))
  def runProgram[A](program: org.goldenport.cncf.unitofwork.ExecUowM[A]): A = {
    val uow = new UnitOfWork(context)
    try new UnitOfWorkInterpreter(uow).run(program).toOption.get finally uow.dispose()
  }
  def behavior: ScalaToolDslBehavior = new ScalaToolDslBehavior(Behavior.Core(context, None, None))
  def evaluateC[A](operation: UnitOfWorkOp[A]): Consequence[A] = {
    val uow = new UnitOfWork(context)
    try new UnitOfWorkInterpreter(uow).interpret(operation)
    finally uow.dispose()
  }
  def evaluate[A](operation: UnitOfWorkOp[A]): A = evaluateC(operation).toOption.get
  def close(): Unit = {
    driver.close()
    Using.resource(Files.walk(area)) { stream =>
      stream.sorted(java.util.Comparator.reverseOrder[Path]()).iterator().asScala.foreach(path => Files.deleteIfExists(path))
    }
  }
}

private object ScalaToolSpecServer {
  val source: String = """import base64, json, pathlib, sys
mode = sys.argv[1]
root = pathlib.Path.cwd()
if mode == 'fix':
    if '--version' in sys.argv: print('fixture-scalafix-1')
    else:
        options = [value[len('--scalac-options='):] for value in sys.argv if value.startswith('--scalac-options=')]
        if options != fixture_compiler_options or sys.argv[sys.argv.index('--scala-version') + 1] != fixture_scala_version:
            print('compiler-configuration-not-bound', file=sys.stderr)
            sys.exit(7)
        file = pathlib.Path(sys.argv[sys.argv.index('--files') + 1])
        output = file.read_text().replace('n=1', 'n=3' if '-Xsource:3' in options else 'n=2')
        if '--stdout' in sys.argv: sys.stdout.write(output)
        else: file.write_text(output)
    sys.exit(0)
if mode == 'format':
    file = pathlib.Path(sys.argv[-1])
    excluded = 'Excluded' in file.name
    value = '' if excluded else file.read_text().replace('n=1', 'n = 1')
    print('CNCF-FMT-V1\t' + ('excluded' if excluded else ('unchanged' if value == file.read_text() else 'changed')) + '\t' +
        base64.b64encode(b'fixture-scalafmt-1').decode() + '\t' + base64.b64encode(value.encode()).decode())
    sys.exit(0)
if mode == 'metals' and not fixture_application:
    try:
        pathlib.Path(sys.argv[2]).write_text('ILLEGAL MUTATION')
        sys.exit(9)
    except PermissionError: print('write-denied', file=sys.stderr, flush=True)
def send(identity, result):
    data = json.dumps(dict(jsonrpc='2.0', id=identity, result=result)).encode()
    sys.stdout.buffer.write(('Content-Length: %d\r\n\r\n' % len(data)).encode() + data)
    sys.stdout.buffer.flush()
opened = None
while True:
    header = sys.stdin.buffer.readline()
    if not header: break
    size = int(header.split(b':')[1])
    while sys.stdin.buffer.readline().strip(): pass
    message = json.loads(sys.stdin.buffer.read(size))
    method = message.get('method')
    params = message.get('params') or {}
    if method in ('exit', 'build/exit'): break
    if method == 'textDocument/didOpen':
        opened = params['textDocument']
        data = json.dumps(dict(jsonrpc='2.0', method='textDocument/publishDiagnostics', params=dict(uri=opened['uri'], version=1,
            diagnostics=[dict(range=dict(start=dict(line=0, character=0), end=dict(line=0, character=6)), message='fixture diagnostic')]))).encode()
        sys.stdout.buffer.write(('Content-Length: %d\r\n\r\n' % len(data)).encode() + data)
        sys.stdout.buffer.flush()
    if 'id' not in message: continue
    result = None
    if method == 'initialize': result = dict(capabilities=dict(codeActionProvider=True), serverInfo=dict(version='fixture-metals-1'))
    elif method == 'build/initialize': result = dict(displayName='fixture-bsp', version='1', bspVersion='2.1.0', capabilities={})
    elif method == 'workspace/buildTargets': result = dict(targets=[dict(id=dict(uri=root.as_uri() + '#' + name), displayName=name,
        tags=['test'] if name == 'test' else ['library'], data=dict(scalaVersion=fixture_scala_version)) for name in ('main', 'test')])
    elif method == 'buildTarget/sources': result = dict(items=[dict(target=target, sources=[dict(uri=(root / ('src/test/scala' if target['uri'].endswith('#test') else 'src/main/scala')).as_uri() + '/', kind=2)]) for target in params['targets']])
    elif method == 'buildTarget/scalacOptions': result = dict(items=[dict(target=target, options=fixture_compiler_options, classpath=[]) for target in params['targets']])
    elif method == 'workspace/executeCommand': result = ['main', 'test'] if params['command'] == 'list-build-targets' else None
    elif method == 'textDocument/codeAction':
        diagnostic = params['context']['diagnostics'][0]
        result = [] if diagnostic['message'] == 'empty' else [dict(title='Fixture edit', kind='quickfix', edit=dict(changes={opened['uri']:[dict(range=dict(start=dict(line=0, character=0), end=dict(line=0, character=len(opened['text'].rstrip('\n')))), newText=opened['text'].replace('n=1','n = 1'))]}))]
    if method in ('shutdown', 'build/shutdown'):
        # Smaller than a reader chunk: EOF must drain this last buffered diagnostic.
        print('shutdown-tail:' + mode, file=sys.stderr, flush=True)
    send(message['id'], result)
"""
}

private object ScalaToolFixtureCleanup {
  def complete(primaryFailure: Option[Throwable], actions: Vector[() => Unit]): Unit = {
    val failures = actions.flatMap { action =>
      try { action(); None } catch { case NonFatal(e) => Some(e) }
    }
    val retained = primaryFailure.orElse(failures.headOption)
    retained.foreach { failure => failures.filterNot(_ eq failure).foreach(failure.addSuppressed) }
    if (primaryFailure.isEmpty) retained.foreach(throw _)
  }
}

/** Explicit TestOnly qualification against caller-provisioned real sbt BSP and disposable Git worktrees. */
@org.scalatest.tags.Slow
final class ScalaToolBspDiscoveryLiveSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "Real read-only BSP discovery" should {
    "resolve the Scala 2 and 3 main, test, shared and absent matrix without changing either checkout" in {
      Given("a V10 plan and two marked disposable worktrees with an actual fixed BSP connection")
      val manifestpath = Paths.get(sys.env.getOrElse("CNCF_SCALA_TOOL_BSP_FIXTURE",
        fail("CNCF_SCALA_TOOL_BSP_FIXTURE must name an absolute real-BSP manifest")))
      manifestpath.isAbsolute shouldBe true
      val manifest = io.circe.parser.parse(Files.readString(manifestpath)).toOption.get.hcursor
      val planpath = Paths.get(manifest.get[String]("plan").toOption.get)
      planpath.isAbsolute shouldBe true
      val plan = RuntimeProcessExecutionPlanCodec.decode(org.goldenport.configuration.ConfigurationValue.StringValue(
        Files.readString(planpath))).toOption.getOrElse(fail("Real BSP V10 plan was not admitted"))
      plan.schemaVersion shouldBe RuntimeProcessExecutionPlanCodec.SCHEMA_V10
      val ids = manifest.get[Vector[String]]("workspaceIds").toOption.get.map(WorkspaceId.parseC(_).toOption.get)
      ids.size shouldBe 2
      ids.distinct.size shouldBe 2
      val roots = ids.map(id => plan.workspaceAdmissionOption.get.bindingC(id).toOption.get.workingDirectoryC.toOption.get)
      roots.distinct.size shouldBe 2
      val targetroot = Paths.get("target").toAbsolutePath.toRealPath()
      roots.foreach { root =>
        root.startsWith(targetroot) shouldBe true
        Files.readString(root.resolve(".cncf-scala-tool-fixture")).trim shouldBe "CNCF-P34-HARMLESS"
        Files.isRegularFile(root.resolve(".git")) shouldBe true
      }
      val owner = ComponentId(manifest.get[String]("component").toOption.get)
      val profile = manifest.get[String]("profile").toOption.get
      val base = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "scala-tool-bsp-live-spec").toAbsolutePath), "run-")
      val driver = new LocalProcessExecutionDriver()
      val receipts = scala.collection.mutable.ArrayBuffer.empty[Json]
      val space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(WorkAreaId("scala_bsp_live"),
        WorkArea.Limit(None, None, None), Files.createDirectory(base.resolve("areas")))))
      GlobalContext.set(GlobalContext(space))
      val execution = ExecutionContext.create()
      val runtime = ScopeContext(ScopeKind.Runtime, "scala-tool-bsp-live", None, execution.observability,
        processexecutiondriveroption = Some(driver), processexecutionadmissionoption = Some(plan.admission),
        workspaceExecutionAdmissionOption = plan.workspaceAdmissionOption)
      val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
      val context = execution.withScope(Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown)
        .createChildScope(ScopeKind.Service, "qualification").createChildScope(ScopeKind.Action, "discovery"))
      def _run_[A](operation: UnitOfWorkOp[A]): A = {
        val uow = new UnitOfWork(context)
        try new UnitOfWorkInterpreter(uow).interpret(operation).toOption.getOrElse(fail("Typed real BSP operation failed: " + operation))
        finally uow.dispose()
      }
      def _capture_(native: ProcessExecutionResult): Json = Json.obj(
        "termination" -> Json.fromString(native.termination.toString), "program" -> Json.fromString(native.safeProgramIdentity),
        "stdoutBase64" -> Json.fromString(java.util.Base64.getEncoder.encodeToString(native.stdout.content.toArray)),
        "stderrBase64" -> Json.fromString(java.util.Base64.getEncoder.encodeToString(native.stderr.content.toArray)),
        "stdoutByteCount" -> Json.fromLong(native.stdout.byteCount), "stderrByteCount" -> Json.fromLong(native.stderr.byteCount),
        "stdoutTruncated" -> Json.fromBoolean(native.stdout.truncated), "stderrTruncated" -> Json.fromBoolean(native.stderr.truncated),
        "elapsedMillis" -> Json.fromLong(native.elapsedMillis))
      val references = ids.map(id => _run_(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(id, "real-bsp-discovery-candidate"))))
      val unique = scala.collection.mutable.ArrayBuffer.empty[ScalaToolBspTargetSelection]
      val diagnostic = ScalaToolDiagnostic(ScalaToolRange(ScalaToolPosition(0, 0), ScalaToolPosition(0, 0)), "qualification")
      try {
        When("the public typed operation queries every supplied source in each workspace")
        val cases = manifest.get[Vector[Json]]("cases").toOption.get
        cases.size should be >= 6
        references.zipWithIndex.foreach { case (reference, index) => cases.foreach { entry =>
          val expected = entry.hcursor
          val source = WorkspaceRelativePath.parseC(expected.get[String]("source").toOption.get).toOption.get
          val target = ScalaToolBspDiscoveryTarget(reference, profile, source)
          val attempt = _run_(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery))
          val result = attempt match {
            case ScalaToolExecutionAttempt.Observed(value) => value
            case other => fail("Real BSP did not return actual terminal evidence: " + other)
          }
          val observed = result.targetDiscovery.get
          receipts += Json.obj("workspace" -> Json.fromString(ids(index).value), "root" -> Json.fromString(roots(index).toString),
            "candidate" -> Json.fromString(reference.target.candidate), "inputDigest" -> Json.fromString(reference.digest),
            "source" -> Json.fromString(source.value), "sourceSha256" -> Json.fromString(observed.source.sha256),
            "sourceUri" -> Json.fromString(observed.sourceUri), "disposition" -> Json.fromString(observed.disposition.toString),
            "reason" -> Json.fromString(observed.reason), "candidates" -> Json.fromValues(observed.candidates.map(value => Json.obj(
              "uri" -> Json.fromString(value.buildTargetUri), "displayName" -> Json.fromString(value.displayName),
              "sourceSet" -> Json.fromString(value.sourceSet.toString), "scalaVersion" -> Json.fromString(value.scalaVersion),
              "compilerOptions" -> Json.fromValues(value.compilerOptions.map(Json.fromString)),
              "classpath" -> Json.fromValues(value.classpath.map(Json.fromString))))),
            "processReceipts" -> Json.fromValues(result.processReceipts.map(_capture_)),
            "protocolFailure" -> result.protocolFailure.fold(Json.Null)(value => Json.fromString(value.toString)))
          Then("BSP identities, membership, source sets and compiler evidence match the declared matrix")
          observed.disposition.toString shouldBe expected.get[String]("disposition").toOption.get
          expected.get[Int]("targetCount").toOption.foreach(value => observed.candidates.size shouldBe value)
          if (observed.disposition == ScalaToolBspDiscoveryDisposition.Unique) {
            observed.candidates.head.displayName shouldBe expected.get[String]("displayName").toOption.get
            observed.candidates.head.sourceSet.toString shouldBe expected.get[String]("sourceSet").toOption.get
            observed.candidates.head.scalaVersion should startWith (expected.get[String]("scalaVersionPrefix").toOption.get)
            observed.sourceUri shouldBe roots(index).resolve(source.value).toRealPath().toUri.toString
            observed.selection should not be empty
            if (index == 0) unique += observed.selection.get
          } else observed.selection shouldBe None
          result.processReceipts.map(_.termination).distinct shouldBe Vector(ProcessExecutionTermination.Exited(0))
          result.processReceipts.foreach { value => value.stdout.truncated shouldBe false; value.stderr.truncated shouldBe false }
          result.effectReceipt shouldBe None
          ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
        }}
        unique should not be empty
        val selected = unique.head
        val tool = selected.metalsTargetC(diagnostic).toOption.get
        val crossed = new ScalaToolDiscoveredMetalsTarget(new ScalaToolBspTargetSelection(
          selected.target.copy(workspace = references(1)), selected.source, selected.sourceUri, selected.evidence), diagnostic)
        When("a discovered identity is crossed to the second checkout or held after build inputs change")
        // Even a runtime-internal crossed test object cannot pass the live BSP URI/source recheck.
        val crossattempt = _run_(UnitOfWorkOp.ScalaToolExecAttempt(ScalaToolApplyTarget(crossed, Vector(selected.source.path)), ScalaToolOperation.MetalsApply))
        crossattempt match {
          case ScalaToolExecutionAttempt.Observed(value) =>
            value.observation.reason shouldBe "stale-bsp-target-selection"
            value.effectReceipt.get.changes shouldBe empty
            receipts += Json.obj("crossedSelection" -> Json.fromString(value.observation.reason),
              "processReceipts" -> Json.fromValues(value.processReceipts.map(_capture_)))
          case other => fail("Crossed selection must be rejected by fresh BSP before Metals starts: " + other)
        }
        val build = roots.head.resolve(WorkspaceRelativePath.parseC(manifest.get[String]("staleBuildInput").toOption.get).toOption.get.value)
        val before = Files.readAllBytes(build)
        try {
          Files.writeString(build, new String(before, UTF_8) + "\n// bounded stale discovery qualification\n")
          selected.metalsTargetC(diagnostic).isSuccess shouldBe false
          val stale = _run_(UnitOfWorkOp.ScalaToolExecAttempt(ScalaToolApplyTarget(tool, Vector(selected.source.path)), ScalaToolOperation.MetalsApply))
          stale.isInstanceOf[ScalaToolExecutionAttempt.AdmissionRejected] shouldBe true
          receipts += Json.obj("staleSelection" -> Json.fromString(stale.toString), "processStarted" -> Json.False)
        } finally Files.write(build, before)
        Then("both exact input inventories are unchanged and no discovery or crossed selection writes a source")
        references.foreach(value => ScalaToolWorkspaceSnapshot.verifyC(value).isSuccess shouldBe true)
      } finally {
        try Files.writeString(base.resolve("evidence.json"), Json.obj("manifest" -> Json.fromString(manifestpath.toString),
          "plan" -> Json.fromString(planpath.toString), "codeOrigin" -> Json.fromString(classOf[ScalaToolBspDiscoveryLiveSpec].getProtectionDomain.getCodeSource.getLocation.toString),
          "receipts" -> Json.fromValues(receipts)).spaces2)
        finally driver.close()
      }
    }
  }
}

/** Independently selectable real-tool milestones; never a fixture-server success claim. */
@org.scalatest.tags.Slow
final class ScalaToolApplicationLiveSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private def _with_fixture(name: String)(body: ScalaToolApplicationFixture => Unit): Unit = {
    val fixture = new ScalaToolApplicationFixture(name)
    var primary = Option.empty[Throwable]
    try body(fixture) catch { case NonFatal(e) => primary = Some(e); throw e }
    finally ScalaToolFixtureCleanup.complete(primary, Vector(() => fixture.close()))
  }

  "Real worktree Metals application" should {
    "apply a selected main and test Quick Fix and preserve the second worktree" in _with_fixture("metals") { fixture =>
      Given("two marked real worktrees and provisioned Metals and BSP in the ordinary V10 plan")
      val other = fixture.reference(1)
      val effects = scala.collection.mutable.ArrayBuffer.empty[ScalaToolEffectReceipt]
      var primary = Option.empty[Throwable]
      try {
        Vector(("mainSource", "mainTarget", ScalaToolSourceSet.Main),
          ("testSource", "testTarget", ScalaToolSourceSet.Test)).foreach { case (file, targetname, sourceset) =>
          val reference = fixture.reference(0)
          val path = fixture.path(file)
          val target = ScalaToolApplyTarget(MetalsCodeActionsTarget(reference, fixture.profile,
            ScalaToolProjectSelection(path, fixture.text(targetname), sourceset), fixture.diagnostic),
            Vector(path), fixture.optionalText("metalsActionTitle"))
          if (sourceset == ScalaToolSourceSet.Main) {
            When("the consumer explicitly selects a title absent from the actual offered actions")
            val unavailable = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(
              target.copy(actionTitle = Some("CNCF deliberately absent Quick Fix")), ScalaToolOperation.MetalsApply)))
            Then("the unresolved diagnostic and available actions return without mutation")
            unavailable.observation.disposition shouldBe ScalaToolDisposition.Unavailable
            unavailable.observation.reason shouldBe "action-selection-ambiguous-or-missing"
            unavailable.observation.actions should not be empty
            unavailable.target shouldBe target.copy(actionTitle = Some("CNCF deliberately absent Quick Fix"))
            unavailable.effectReceipt.get.complete shouldBe true
            unavailable.effectReceipt.get.changes shouldBe empty
            ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
          }
          When("the fixed Metals operation resolves the matching diagnostic on the actual source URI")
          val result = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsApply)))
          // Register every actually observed effect before assertions, including partial failure.
          result.effectReceipt.foreach(effects += _)
          Then("the source has an actual recoverable change in the selected worktree")
          result.observation.disposition shouldBe ScalaToolDisposition.Proposed
          result.observation.project.get.originalSourceUri shouldBe result.observation.project.get.mirrorSourceUri
          result.observation.project.get.sourceSet shouldBe sourceset
          val receipt = result.effectReceipt.get
          receipt.complete shouldBe true
          receipt.changes.map(_.path) shouldBe Vector(path)
          receipt.changes.head.originalBytes should not be empty
          receipt.changes.head.postSha256 should not be receipt.changes.head.originalSha256
          receipt.changes.head.appliedDiff should include("@@ -")
          ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
          When("the validation owner compiles the actual corrected bytes without restoring the main source first")
          fixture.validate(if (sourceset == ScalaToolSourceSet.Main) SbtOperation.Compile else SbtOperation.TestCompile, effects.toVector)
          ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
        }
      } catch { case NonFatal(e) => primary = Some(e); throw e }
      finally ScalaToolFixtureCleanup.complete(primary, effects.reverseIterator.map { receipt => () => {
        val restored = fixture.run(UnitOfWorkOp.ScalaToolRestore(receipt))
        withClue(s"Restoration of ${receipt.changes.map(_.path.value)}: $restored") {
          Set(ScalaToolRestorationDisposition.Restored, ScalaToolRestorationDisposition.NoChange) should contain(restored.disposition)
        }
        ()
      }}.toVector)
    }
  }

  "Real worktree Scalafix application" should {
    "apply the selected semantic rule using current compiler-produced SemanticDB" in _with_fixture("scalafix") { fixture =>
      Given("the exact source and digest of real compiler-produced SemanticDB")
      val reference = fixture.reference(0)
      val other = fixture.reference(1)
      val path = fixture.path("semanticSource")
      val semantic = fixture.semanticDb
      val diagnostic = ScalaToolDiagnostic(ScalaToolRange(ScalaToolPosition(fixture.int("semanticDiagnosticLine", 0),
        fixture.int("semanticDiagnosticStart", 0)), ScalaToolPosition(fixture.int("semanticDiagnosticLine", 0),
        fixture.int("semanticDiagnosticEnd", 0))), fixture.text("semanticDiagnosticMessage"))
      val target = ScalaToolApplyTarget(ScalafixPreviewTarget(reference, fixture.profile,
        ScalaToolProjectSelection(path, fixture.text("mainTarget"), ScalaToolSourceSet.Main),
        diagnostic, fixture.text("scalafixRule"), Some(semantic)), Vector(path))
      When("the selected admitted rule runs in write mode")
      val result = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafixApply)))
      Then("the actual changed source, engine and rule remain attributable")
      result.observation.disposition shouldBe ScalaToolDisposition.Proposed
      result.observation.rule shouldBe Some(fixture.text("scalafixRule"))
      result.observation.engineVersion.get.toLowerCase should not include("fixture")
      val input = result.directInputEvidence.get
      input.workspace shouldBe reference.target
      input.workspaceDigest shouldBe reference.digest
      input.source shouldBe reference.sources.find(_.path == path).get
      input.sourceUri shouldBe Paths.get(input.workspaceRoot).resolve(path.value).toRealPath().toUri.toString
      input.scalafix.get.rule shouldBe fixture.text("scalafixRule")
      input.scalafix.get.dialect shouldBe ScalaToolDialectEvidence(input.buildTarget.scalaVersion, input.buildTarget.compilerOptions)
      input.scalafix.get.semanticDb.get.identity shouldBe semantic
      input.scalafix.get.semanticDb.get.documentUri shouldBe path.value
      input.source.sha256 shouldBe result.effectReceipt.get.changes.head.originalSha256.get
      result.effectReceipt.get.changes.map(_.path) shouldBe Vector(path)
      ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
      fixture.run(UnitOfWorkOp.ScalaToolRestore(result.effectReceipt.get)).disposition shouldBe ScalaToolRestorationDisposition.Restored
    }
  }

  "Real worktree Scalafmt application" should {
    "change eligible source, preserve exclusions and retain parse and engine failures" in _with_fixture("scalafmt") { fixture =>
      Given("effective formatter configuration and an excluded control")
      val reference = fixture.reference(0)
      val other = fixture.reference(1)
      val selected = Vector(fixture.path("formatEligible"), fixture.path("formatExcluded"))
      val target = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, fixture.profile,
        selected, fixture.path("formatterConfig")), selected)
      When("the real formatter applies only the eligible change")
      val result = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.ScalafmtApply)))
      Then("the effect receipt contains only the actual changed file")
      result.observation.disposition shouldBe ScalaToolDisposition.Proposed
      result.observation.files.map(_.disposition) shouldBe Vector("changed", "excluded")
      result.effectReceipt.get.changes.map(_.path) shouldBe Vector(fixture.path("formatEligible"))
      ScalaToolWorkspaceSnapshot.verifyC(other).isSuccess shouldBe true
      fixture.run(UnitOfWorkOp.ScalaToolRestore(result.effectReceipt.get)).disposition shouldBe ScalaToolRestorationDisposition.Restored
      When("the same tool sees malformed Scala and independently invalid settings")
      val malformedpath = fixture.path("formatMalformed")
      val malformed = ScalaToolApplyTarget(ScalafmtPreviewTarget(fixture.reference(0), fixture.profile,
        Vector(malformedpath), fixture.path("formatterConfig")), Vector(malformedpath))
      val badsource = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(malformed, ScalaToolOperation.ScalafmtApply)))
      badsource.observation.disposition shouldBe ScalaToolDisposition.Failed
      badsource.observation.files.map(_.disposition) shouldBe Vector("parse-error")
      val invalid = ScalaToolApplyTarget(ScalafmtPreviewTarget(fixture.reference(0), fixture.profile,
        Vector(fixture.path("formatEligible")), fixture.path("invalidFormatterConfig")), Vector(fixture.path("formatEligible")))
      val badconfig = fixture.observed(fixture.run(UnitOfWorkOp.ScalaToolExecAttempt(invalid, ScalaToolOperation.ScalafmtApply)))
      badconfig.observation.disposition shouldBe ScalaToolDisposition.Failed
      badconfig.processResult.termination should not be ProcessExecutionTermination.NotStarted
      badconfig.processReceipts should not be empty
    }
  }
}

private final class ScalaToolApplicationFixture(name: String, fixturePath: Option[Path] = None) extends AutoCloseable {
  private val _fixture_path = fixturePath.getOrElse(Paths.get(sys.env.getOrElse("CNCF_SCALA_TOOL_APPLY_FIXTURE",
    throw new IllegalArgumentException("Missing CNCF_SCALA_TOOL_APPLY_FIXTURE; real marked worktrees and provisioned tools are required"))))
  require(_fixture_path.isAbsolute)
  private val _fixture = io.circe.parser.parse(Files.readString(_fixture_path)).toOption.get.hcursor
  def text(field: String): String = _fixture.get[String](field).toOption.get
  def optionalText(field: String): Option[String] = _fixture.get[Option[String]](field).toOption.flatten
  def moduleStreamPaths: Vector[String] = _fixture.get[Option[Vector[String]]]("moduleStreamPaths").toOption.flatten.getOrElse(Vector.empty)
  def moduleStreamObservations(paths: Vector[String]): Vector[Json] = paths.map { name =>
    val relative = WorkspaceRelativePath.parseC(name).toOption.get
    val root = _root.toRealPath()
    val path = root.resolve(relative.value).normalize()
    val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
    require(path.startsWith(root))
    val components = Paths.get(relative.value).iterator().asScala.toVector.scanLeft(root)((parent, part) => parent.resolve(part)).tail
    components.foreach { component =>
      require(!Files.isSymbolicLink(component), "linked module output path")
      require(Files.exists(component, nofollow) || Files.notExists(component, nofollow), "indeterminate module output path")
    }
    if (Files.notExists(path, nofollow)) Json.obj("path" -> Json.fromString(name), "state" -> Json.fromString("missing"))
    else {
      val attrs = Files.readAttributes(path, classOf[java.nio.file.attribute.BasicFileAttributes], nofollow)
      require(attrs.isRegularFile && attrs.size <= 1024 * 1024 && !Files.isSymbolicLink(path))
      val bytes = Files.readAllBytes(path)
      val after = Files.readAttributes(path, classOf[java.nio.file.attribute.BasicFileAttributes], nofollow)
      require(after.isRegularFile && after.fileKey() == attrs.fileKey() && after.size == attrs.size &&
        after.lastModifiedTime() == attrs.lastModifiedTime() && bytes.length.toLong == attrs.size)
      Json.obj("path" -> Json.fromString(name), "sha256" -> Json.fromString(ScalaToolWorkspaceSnapshot.sha256(bytes.toVector)),
        "fileKey" -> Json.fromString(Option(attrs.fileKey()).get.toString), "size" -> Json.fromLong(attrs.size),
        "mtime" -> Json.fromString(attrs.lastModifiedTime.toString),
        "ctime" -> Json.fromString(Files.getAttribute(path, "unix:ctime", nofollow).toString))
    }
  }
  def recordModuleStreamObservations(before: Vector[Json], after: Vector[Json]): Unit = {
    _receipts += Json.obj("moduleStreamsBefore" -> Json.fromValues(before), "moduleStreamsAfter" -> Json.fromValues(after))

  }

  def scopedObservation(): Option[ScalaToolScopedObservation] =
    ScalaToolWorkspaceSnapshot.scopedObservationC(_plan.workspaceAdmissionOption.get.bindingC(_ids.head).toOption.get).toOption

  def recordScopedChanges(stage: String, before: Option[ScalaToolScopedObservation], after: Option[ScalaToolScopedObservation]): Unit = {
    val old = before.toVector.flatMap(_.entries).map(x => x.path -> x).toMap
    val current = after.toVector.flatMap(_.entries).map(x => x.path -> x).toMap
    val changes = (old.keySet ++ current.keySet).toVector.sorted.flatMap { path =>
      val a = old.get(path)
      val b = current.get(path)
      val fields = (a, b) match {
        case (Some(x), Some(y)) => Vector(
          "kind" -> (x.kind != y.kind), "fileKey" -> (x.fileKey != y.fileKey),
          "size" -> (x.size != y.size), "modified" -> (x.modified != y.modified),
          "changed" -> (x.changed != y.changed), "contentSha256" -> (x.contentSha256 != y.contentSha256)
        ).collect { case (field, true) => field }
        case (None, Some(_)) => Vector("added")
        case (Some(_), None) => Vector("removed")
        case _ => Vector.empty
      }
      Option.when(fields.nonEmpty)(Json.obj("path" -> Json.fromString(path),
        "changedFields" -> Json.fromValues(fields.map(Json.fromString))))
    }
    _receipts += Json.obj("scopedStage" -> Json.fromString(stage),
      "beforeDigest" -> before.fold(Json.Null)(x => Json.fromString(x.digest)),
      "afterDigest" -> after.fold(Json.Null)(x => Json.fromString(x.digest)),
      "changes" -> Json.fromValues(changes))
  }

  def int(field: String, default: Int): Int = _fixture.get[Int](field).toOption.getOrElse(default)
  def path(field: String): WorkspaceRelativePath = WorkspaceRelativePath.parseC(text(field)).toOption.get
  val profile: String = text("profile")
  lazy val diagnostic: ScalaToolDiagnostic = ScalaToolDiagnostic(ScalaToolRange(
    ScalaToolPosition(int("diagnosticLine", 0), int("diagnosticStart", 0)),
    ScalaToolPosition(int("diagnosticLine", 0), int("diagnosticEnd", 0))), text("diagnosticMessage"), optionalText("diagnosticCode"))
  def semanticDb: ScalaToolSemanticDb = {
    val value = _fixture.downField("semanticDb")
    ScalaToolSemanticDb(WorkspaceRelativePath.parseC(value.get[String]("path").toOption.get).toOption.get,
      value.get[String]("sha256").toOption.get)
  }
  def semanticDbPath: WorkspaceRelativePath =
    WorkspaceRelativePath.parseC(_fixture.downField("semanticDb").get[String]("path").toOption.get).toOption.get
  private val _plan_path = Paths.get(text("plan"))
  require(_plan_path.isAbsolute)
  private val _plan = RuntimeProcessExecutionPlanCodec.decode(org.goldenport.configuration.ConfigurationValue.StringValue(
    Files.readString(_plan_path))).toOption.get
  private val _ids = _fixture.get[Vector[String]]("workspaceIds").toOption.get.map(WorkspaceId.parseC(_).toOption.get)
  require(_ids.size == 2 && _ids.distinct.size == 2)
  private val _target_root = Paths.get("target").toAbsolutePath.toRealPath()
  _ids.foreach { id =>
    val root = _plan.workspaceAdmissionOption.get.bindingC(id).toOption.get.workingDirectoryC.toOption.get
    require(root.startsWith(_target_root) && Files.readString(root.resolve(".cncf-scala-tool-fixture")).trim == "CNCF-P34-HARMLESS")
    val git = root.resolve(".git")
    val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
    require(Files.isRegularFile(git, nofollow) ||
      (Files.isDirectory(git, nofollow) && Files.isRegularFile(git.resolve("index"), nofollow)))
  }
  private val _base = Files.createTempDirectory(Files.createDirectories(Paths.get("target", "scala-tool-apply-live-spec").toAbsolutePath), name + "-")
  private val _driver = new LocalProcessExecutionDriver()
  private val _receipts = scala.collection.mutable.ArrayBuffer.empty[Json]
  private val _space = new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(WorkAreaId("scala_tools_apply_live"),
    WorkArea.Limit(None, None, None), Files.createDirectory(_base.resolve("areas")))))
  GlobalContext.set(GlobalContext(_space))
  private val _execution = ExecutionContext.create()
  private val _owner = ComponentId(text("component"))
  private val _runtime = ScopeContext(ScopeKind.Runtime, "scala-tool-apply-live", None, _execution.observability,
    processexecutiondriveroption = Some(_driver), processexecutionadmissionoption = Some(_plan.admission),
    workspaceExecutionAdmissionOption = _plan.workspaceAdmissionOption)
  private val _component = Component.create(_owner.name, _owner, ComponentInstanceId.default(_owner), Protocol.empty)
  private val _context = _execution.withScope(Component.Context(_owner.name, _runtime, _component, ComponentOrigin.Unknown)
    .createChildScope(ScopeKind.Service, "qualification").createChildScope(ScopeKind.Action, "application"))
  /** Observe only the server endpoint attributed to this marked fixture's completed BSP. */
  def awaitFixtureSbtIdle(stage: String, result: ScalaToolExecutionResult): Unit = {
    val started = System.nanoTime()
    var mode = "unresolved"
    var endpoint = Option.empty[String]
    var failure = Option.empty[String]
    var rpcErrorCode = Option.empty[Int]
    var rpcErrorMessage = Option.empty[String]
    try {
      require(result.processReceipts.nonEmpty && result.processReceipts.forall(_.termination == ProcessExecutionTermination.Exited(0)),
        "Idle observation requires completed native BSP receipts")
      val root = _root.toRealPath()
      val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
      val marker = root.resolve(".cncf-scala-tool-fixture")
      require(Files.isRegularFile(marker, nofollow) && Files.readString(marker).trim == "CNCF-P34-HARMLESS")
      val active = root.resolve("project/target/active.json")
      require(!Files.isSymbolicLink(root.resolve("project")) && !Files.isSymbolicLink(active.getParent) && !Files.isSymbolicLink(active))
      val fromReceipt = result.processReceipts.flatMap { receipt =>
        Vector(receipt.stdout, receipt.stderr).flatMap { capture =>
          require(!capture.truncated, "Truncated BSP capture cannot attribute the server")
          "local://[^\\s\\\"']+/sock".r.findAllIn(new String(capture.content.toArray, UTF_8)).toVector
        }
      }.distinct
      def activeUri(): Option[String] = {
        if (!Files.exists(active, nofollow)) {
          require(Files.notExists(active, nofollow), "Unable to observe sbt owner marker")
          None
        } else {
          require(Files.isRegularFile(active, nofollow) && Files.size(active) <= 4096, "Invalid sbt owner marker")
          val json = io.circe.parser.parse(Files.readString(active)).toOption.getOrElse(throw new IllegalArgumentException("Malformed sbt owner marker"))
          Some(json.hcursor.get[String]("uri").toOption.getOrElse(throw new IllegalArgumentException("Missing sbt owner URI")))
        }
      }
      val markerUri = activeUri()
      val candidates = (fromReceipt ++ markerUri.toVector).distinct
      require(candidates.size == 1, s"Ambiguous or unavailable fixture sbt endpoint: $candidates")
      val uri = new java.net.URI(candidates.head)
      require(uri.getScheme == "local" && uri.getAuthority == null && uri.getQuery == null && uri.getFragment == null)
      val socket = Paths.get(uri.getPath).toAbsolutePath.normalize()
      val serverRoot = Paths.get(System.getProperty("user.home"), ".sbt", "1.0", "server").toAbsolutePath.normalize()
      val relative = serverRoot.relativize(socket)
      require(socket.startsWith(serverRoot) && relative.getNameCount == 2 &&
        relative.getName(0).toString.matches("[0-9a-f]+") && relative.getName(1).toString == "sock")
      val components = socket.iterator().asScala.toVector.scanLeft(socket.getRoot)((p, part) => p.resolve(part)).tail
      require(!components.exists(Files.isSymbolicLink(_)), "Linked sbt server endpoint")
      endpoint = Some(uri.toString)
      // A receipt must identify the endpoint independently of the mutable owner marker.
      require(fromReceipt.contains(uri.toString), "BSP receipt does not identify the fixture endpoint")
      val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
      val socketKey = if (Files.exists(socket, nofollow)) {
        val attrs = Files.readAttributes(socket, classOf[java.nio.file.attribute.BasicFileAttributes], nofollow)
        require(attrs.isOther && attrs.fileKey() != null, "Invalid or unattributable sbt socket")
        Some(attrs.fileKey())
      } else {
        require(Files.notExists(socket, nofollow), "Unable to observe sbt socket")
        None
      }
      def checkIdentity(): Option[String] = {
        require(Files.isRegularFile(marker, nofollow) && Files.readString(marker).trim == "CNCF-P34-HARMLESS",
          "Fixture identity changed")
        require(!components.exists(Files.isSymbolicLink(_)) && !Files.isSymbolicLink(root.resolve("project")) &&
          !Files.isSymbolicLink(active.getParent) && !Files.isSymbolicLink(active), "Linked sbt endpoint or owner marker")
        if (Files.exists(socket, nofollow)) {
          val attrs = Files.readAttributes(socket, classOf[java.nio.file.attribute.BasicFileAttributes], nofollow)
          require(attrs.isOther && socketKey.contains(attrs.fileKey()), "sbt socket identity changed")
        } else require(Files.notExists(socket, nofollow), "Unable to observe sbt socket")
        val owner = activeUri()
        require(owner.forall(_ == uri.toString), "Fixture sbt owner marker changed")
        owner
      }
      def absent(): Boolean = {
        val present = Files.exists(socket, nofollow)
        require(present || Files.notExists(socket, nofollow), "Unable to observe sbt socket")
        !present
      }
      def connect(): Option[java.nio.channels.SocketChannel] = {
        val channel = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)
        try {
          channel.configureBlocking(false)
          channel.connect(java.net.UnixDomainSocketAddress.of(socket))
          while (!channel.finishConnect()) {
            require(System.nanoTime() < deadline, "sbt socket connection timed out")
            Thread.sleep(20)
          }
          Some(channel)
        } catch {
          case e: java.net.ConnectException if Option(e.getMessage).exists(_.toLowerCase(java.util.Locale.ROOT).contains("connection refused")) =>
            channel.close()
            None
          case NonFatal(e) => channel.close(); throw e
        }
      }
      def exchange(channel: java.nio.channels.SocketChannel, value: Json, id: String): Json = {
        val body = value.noSpaces.getBytes(UTF_8)
        val frame = (s"Content-Length: ${body.length}\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII) ++ body)
        val output = java.nio.ByteBuffer.wrap(frame)
        while (output.hasRemaining) {
          require(System.nanoTime() < deadline, "sbt shutdown write timed out")
          if (channel.write(output) == 0) Thread.sleep(10)
        }
        var bytes = Vector.empty[Byte]
        val buffer = java.nio.ByteBuffer.allocate(4096)
        while (System.nanoTime() < deadline) {
          val n = channel.read(buffer)
          if (n < 0) throw new java.io.EOFException("sbt closed before response")
          if (n == 0) Thread.sleep(10)
          else {
            buffer.flip()
            val chunk = new Array[Byte](buffer.remaining())
            buffer.get(chunk); buffer.clear()
            bytes = bytes ++ chunk
            require(bytes.size <= 1024 * 1024, "sbt shutdown response exceeds limit")
            var parsing = true
            while (parsing) {
              val headerEnd = bytes.sliding(4).indexWhere(_ == Vector[Byte](13, 10, 13, 10))
              if (headerEnd < 0) parsing = false
              else {
                val header = new String(bytes.take(headerEnd).toArray, java.nio.charset.StandardCharsets.US_ASCII)
                val lengths = header.split("\r\n").toVector.filter(_.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                require(lengths.size == 1, "Invalid sbt response framing")
                val length = lengths.head.substring(lengths.head.indexOf(':') + 1).trim.toInt
                require(length >= 0 && length <= 1024 * 1024, "Invalid sbt response length")
                if (bytes.size < headerEnd + 4 + length) parsing = false
                else {
                  val payload = bytes.slice(headerEnd + 4, headerEnd + 4 + length)
                  bytes = bytes.drop(headerEnd + 4 + length)
                  val json = io.circe.parser.parse(new String(payload.toArray, UTF_8)).toOption.getOrElse(
                    throw new IllegalArgumentException("Invalid sbt response JSON"))
                  if (json.hcursor.get[String]("id").toOption.contains(id)) {
                    val error = json.hcursor.downField("error")
                    if (error.focus.nonEmpty) {
                      rpcErrorCode = error.get[Int]("code").toOption
                      rpcErrorMessage = Some("sbt RPC returned an error")
                      throw new IllegalStateException("sbt RPC returned an error")
                    }
                    require(json.hcursor.downField("result").focus.nonEmpty, "sbt response lacks result")
                    return json
                  }
                }
              }
            }
          }
        }
        throw new IllegalStateException("sbt shutdown response timed out")
      }
      def awaitExited(): Unit = {
        var idle = false
        while (!idle && System.nanoTime() < deadline) {
          val current = checkIdentity()
          if (current.isEmpty) {
            if (absent()) idle = checkIdentity().isEmpty
            else connect() match {
              case None => idle = checkIdentity().isEmpty
              case Some(probe) => probe.close(); throw new IllegalStateException("Live endpoint has no owner marker")
            }
          }
          if (!idle) Thread.sleep(100)
        }
        require(idle, "Fixture sbt marker or endpoint did not become inactive within deadline")
      }
      val owner = checkIdentity()
      if (absent()) {
        awaitExited()
        mode = "socket-already-absent"
      } else connect() match {
        case None =>
          awaitExited()
          mode = "socket-connection-refused"
        case Some(channel) =>
          try {
            require(owner.contains(uri.toString) && checkIdentity().contains(uri.toString),
              "Live sbt endpoint has no matching fixture owner marker")
            val init = Json.obj("jsonrpc" -> Json.fromString("2.0"), "id" -> Json.fromString("cncf-fixture-initialize"),
              "method" -> Json.fromString("initialize"), "params" -> Json.obj(
                "processId" -> Json.Null, "rootUri" -> Json.fromString(root.toUri.toString),
                "capabilities" -> Json.obj(), "initializationOptions" -> Json.obj("skipAnalysis" -> Json.fromBoolean(true))))
            val initialized = exchange(channel, init, "cncf-fixture-initialize")
            require(initialized.hcursor.downField("result").focus.exists(_.isObject), "Invalid sbt initialize result")
            require(checkIdentity().contains(uri.toString), "sbt owner changed before shutdown")
            try exchange(channel, Json.obj("jsonrpc" -> Json.fromString("2.0"), "id" -> Json.fromString("cncf-fixture-shutdown"),
              "method" -> Json.fromString("sbt/exec"), "params" -> Json.obj("commandLine" -> Json.fromString("shutdown"))), "cncf-fixture-shutdown")
            catch { case _: java.io.EOFException => () }
            mode = "graceful-shutdown-requested"
          } finally channel.close()
          var idle = false
          while (!idle && System.nanoTime() < deadline) {
            val current = checkIdentity()
            if (current.isEmpty) {
              if (absent()) idle = true
              else connect() match {
                case None => idle = checkIdentity().isEmpty
                case Some(probe) => probe.close()
              }
            }
            if (!idle) Thread.sleep(100)
          }
          require(idle, "Fixture sbt server did not shut down within deadline")
          mode = "graceful-shutdown-confirmed"
      }
    } catch { case NonFatal(e) => failure = Some(e.toString); throw e }
    finally _receipts += Json.obj("fixtureSbtIdleStage" -> Json.fromString(stage),
      "workspaceRoot" -> Json.fromString(_root.toString), "endpoint" -> endpoint.fold(Json.Null)(Json.fromString),
      "mode" -> Json.fromString(mode), "elapsedMillis" -> Json.fromLong((System.nanoTime() - started) / 1000000L),
      "failure" -> failure.fold(Json.Null)(Json.fromString),
      "rpcErrorCode" -> rpcErrorCode.fold(Json.Null)(Json.fromInt),
      "rpcErrorMessage" -> rpcErrorMessage.fold(Json.Null)(Json.fromString))
  }
  /** Select only the already-admitted sbt server in the disposable live fixture. */
  def provisionMetalsChoice(target: ScalaToolApplyTarget): Unit = {
    val descriptor = _root.resolve(".bsp/sbt.json")
    require(!Files.isSymbolicLink(descriptor.getParent) && Files.isRegularFile(descriptor, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
      !Files.isSymbolicLink(descriptor) && descriptor.toRealPath().startsWith(_root.toRealPath()))
    val before = Files.readAllBytes(descriptor).toVector
    val execution = ScalaToolExecutionAdmission.resolveC(_context, target, ScalaToolOperation.MetalsApply).toOption.get
    val declaration = execution.definition._scala_tool_metadata.get.declaration
    val bsp = io.circe.parser.parse(new String(before.toArray, UTF_8)).toOption.get.hcursor
    require(bsp.get[String]("name").toOption.contains("sbt") &&
      bsp.get[Vector[String]]("argv").toOption.contains(declaration.bspExecutable.toVector.map(_.toString) ++ declaration.bspArguments))
    val area = ProcessExecutionWorkArea.allocateC(_space).toOption.get
    var handle = Option.empty[ProcessExecutionDialogueHandle]
    var result = Option.empty[ProcessExecutionResult]
    var selected = false
    var selectionPrompts = 0
    var importPrompts = 0
    var targets = Json.Null
    var failure = Option.empty[String]
    try {
      require(area.materializeInputsC(execution).isSuccess && area.prepareOutputsC(execution).isSuccess)
      val channel = _driver.startDialogueC(execution, area).toOption.get
      handle = Some(channel)
      var buffer = Vector.empty[Byte]
      var total = 0L
      def send(value: Json): Unit = {
        val bytes = value.mapObject(_.add("jsonrpc", Json.fromString("2.0"))).noSpaces.getBytes(UTF_8).toVector
        require(bytes.size <= 1024 * 1024)
        val header = s"Content-Length: ${bytes.size}\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII).toVector
        require(channel.writeC(header ++ bytes).isSuccess)
      }
      def receive(): Json = {
        val delimiter = Vector[Byte](13, 10, 13, 10)
        def more(): Unit = {
          val bytes = channel.readC(8192).toOption.get
          require(bytes.nonEmpty, "Metals closed before setup completed")
          total += bytes.size
          require(total <= 16L * 1024 * 1024)
          buffer ++= bytes
        }
        var end = buffer.indexOfSlice(delimiter)
        while (end < 0) { require(buffer.size <= 8192); more(); end = buffer.indexOfSlice(delimiter) }
        require(end <= 8192)
        val headers = new String(buffer.take(end).toArray, java.nio.charset.StandardCharsets.US_ASCII).split("\r\n").toVector
        val lengths = headers.filter(_.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
        require(lengths.size == 1 && headers.forall(_.contains(":")))
        val size = lengths.head.split(":", 2)(1).trim.toInt
        require(size > 0 && size <= 1024 * 1024)
        buffer = buffer.drop(end + 4)
        while (buffer.size < size) more()
        val value = io.circe.parser.parse(new String(buffer.take(size).toArray, UTF_8)).toOption.get
        buffer = buffer.drop(size)
        require(value.hcursor.get[String]("jsonrpc").toOption.contains("2.0"))
        value
      }
      def call(id: Int, method: String, params: Json): Json = {
        send(Json.obj("id" -> Json.fromInt(id), "method" -> Json.fromString(method), "params" -> params))
        var answer = Option.empty[Json]
        var count = 0
        while (answer.isEmpty) {
          count += 1
          require(count <= 16384)
          val value = receive()
          val cursor = value.hcursor
          cursor.get[String]("method").toOption match {
            case Some(incoming) => cursor.downField("id").focus.foreach { identity =>
              val p = cursor.downField("params").focus.getOrElse(Json.obj()).hcursor
              val response = incoming match {
                case "workspace/configuration" => Json.fromValues(p.get[Vector[Json]]("items").toOption.getOrElse(Vector.empty).map(_ => Json.obj()))
                case "workspace/applyEdit" => Json.obj("applied" -> Json.False, "failureReason" -> Json.fromString("fixture server selection only"))
                case "window/showMessageRequest" if p.get[String]("message").toOption.contains("Multiple build servers detected, which one do you want to use?") =>
                  val matches = p.get[Vector[Json]]("actions").toOption.get.filter { action =>
                    action.hcursor.get[String]("title").toOption.exists(Set("sbt", "sbt (currently using)"))
                  }
                  selectionPrompts += 1
                  require(matches.size == 1 && selectionPrompts <= 3, "Ambiguous or repeated BSP server selection")
                  selected = true
                  matches.head
                case "window/showMessageRequest" if p.get[String]("message").toOption.contains("New sbt workspace detected, would you like to import the build?") =>
                  val actions = p.get[Vector[Json]]("actions").toOption.getOrElse(Vector.empty)
                  val matches = actions.filter(_.hcursor.get[String]("title").toOption.contains("Not now"))
                  importPrompts += 1
                  require(matches.size == 1 && importPrompts <= 3,
                    s"Ambiguous or repeated sbt import prompt: ${Json.fromValues(actions).noSpaces.take(512)}")
                  matches.head // Do not import a build. Only the admitted BSP connection is provisioned here.
                case "window/showMessageRequest" =>
                  val message = p.downField("message").focus.getOrElse(Json.Null).noSpaces.take(512)
                  val actions = p.downField("actions").focus.getOrElse(Json.Null).noSpaces.take(512)
                  throw new IllegalArgumentException(s"Unexpected Metals setup prompt: message=$message actions=$actions")
                case _ => Json.Null
              }
              send(Json.obj("id" -> identity, "result" -> response))
            }
            case None =>
              require(cursor.get[Int]("id").toOption.contains(id) && cursor.downField("error").focus.isEmpty)
              answer = cursor.downField("result").focus
          }
        }
        answer.get
      }
      val uri = _root.toRealPath().toUri.toString.stripSuffix("/") + "/"
      val init = call(1, "initialize", Json.obj("processId" -> Json.fromLong(ProcessHandle.current().pid()),
        "rootUri" -> Json.fromString(uri), "workspaceFolders" -> Json.arr(Json.obj("uri" -> Json.fromString(uri), "name" -> Json.fromString("p17-harmless"))),
        "initializationOptions" -> Json.obj("statusBarProvider" -> Json.fromString("off"), "isHttpEnabled" -> Json.False),
        "capabilities" -> Json.obj("workspace" -> Json.obj("applyEdit" -> Json.False))))
      send(Json.obj("method" -> Json.fromString("initialized"), "params" -> Json.obj()))
      call(2, "workspace/executeCommand", Json.obj("command" -> Json.fromString("bsp-switch"), "arguments" -> Json.arr()))
      var id = 3
      def targetsReady: Boolean = targets.asArray.exists { items =>
        val names = items.flatMap(_.asString)
        names.contains("app") && names.contains("model")
      }
      while (id <= 122 && !targetsReady) {
        targets = call(id, "workspace/executeCommand", Json.obj("command" -> Json.fromString("list-build-targets"), "arguments" -> Json.arr()))
        if (!targetsReady) Thread.sleep(250)
        id += 1
      }
      require(targetsReady, "sbt app and model targets were not ready")
      call(123, "shutdown", Json.Null)
      send(Json.obj("method" -> Json.fromString("exit"), "params" -> Json.Null))
      require(channel.closeInputC.isSuccess)
      result = channel.awaitC.toOption
      require(result.exists(_.termination == ProcessExecutionTermination.Exited(0)))
      _receipts += Json.obj("metalsSetupServer" -> init.hcursor.downField("serverInfo").focus.getOrElse(Json.Null))
    } catch { case NonFatal(e) => failure = Some(e.toString); handle.foreach(_.cancelC); throw e }
    finally {
      if (result.isEmpty) handle.foreach(h => result = h.awaitC.toOption)
      _receipts += Json.obj("metalsSetupSelection" -> Json.fromBoolean(selected), "targets" -> targets,
        "failure" -> failure.fold(Json.Null)(Json.fromString),
        "termination" -> result.fold(Json.Null)(r => Json.fromString(r.termination.toString)),
        "stdoutBase64" -> result.fold(Json.Null)(r => Json.fromString(java.util.Base64.getEncoder.encodeToString(r.stdout.content.toArray))),
        "stdoutTruncated" -> result.fold(Json.Null)(r => Json.fromBoolean(r.stdout.truncated)),
        "stderrTruncated" -> result.fold(Json.Null)(r => Json.fromBoolean(r.stderr.truncated)),
        "stderrBase64" -> result.fold(Json.Null)(r => Json.fromString(java.util.Base64.getEncoder.encodeToString(r.stderr.content.toArray))))
      area.close()
    }
    require(Files.readAllBytes(descriptor).toVector == before, "BSP descriptor changed during setup")
    require(ScalaToolWorkspaceSnapshot.verifyC(target.workspace).isSuccess, "Candidate changed during Metals setup")
  }
  def reference(index: Int): ScalaToolWorkspaceReference = run(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(_ids(index), "retained-live-source")))
  private def _root: Path = _plan.workspaceAdmissionOption.get.bindingC(_ids.head).toOption.get.workingDirectoryC.toOption.get
  def workspaceRoot: Path = _root
  def requireProvisionedMetaBuild(): Unit = {
    val directory = _root.resolve("project/project/project")
    require(Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
      directory.toRealPath().startsWith(_root.toRealPath()),
      "Prepare the harmless fixture meta-build directory project/project/project before qualification")
  }
  def physicalSource(path: WorkspaceRelativePath): Path =
    _plan.workspaceAdmissionOption.get.bindingC(_ids.head).toOption.get.resolveRelativeC(path).toOption.get.toRealPath()
  def worktreeShape: (Long, Int) = {
    val root = _plan.workspaceAdmissionOption.get.bindingC(_ids.head).toOption.get.workingDirectoryC.toOption.get
    Using.resource(Files.walk(root)) { paths =>
      paths.iterator().asScala.foldLeft((0L, 0)) { case ((bytes, links), path) =>
        if (Files.isSymbolicLink(path)) (bytes, links + (if (root.relativize(path).getNameCount > 1) 1 else 0))
        else if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) (bytes + Files.size(path), links)
        else (bytes, links)
      }
    }
  }
  def readBytes(path: WorkspaceRelativePath): Vector[Byte] = ScalaToolWorkspaceSnapshot.readBoundedC(
    _plan.workspaceAdmissionOption.get.bindingC(_ids.head).toOption.get, path, 65536).toOption.get
  def failedCompileEvidence(): SbtCompilerEvidence = failedCompileCapture()._1
  def failedCompileCapture(): (SbtCompilerEvidence, ProcessExecutionResult) = {
    run(UnitOfWorkOp.SbtExecAttempt(SbtTarget(_ids.head).copy(compilerEvidenceRequested = true), SbtOperation.Compile)) match {
      case SbtExecutionAttempt.Observed(result) =>
        val native = result.processResult
        val evidence = result.compilerEvidence.getOrElse(throw new IllegalStateException("Failed Compile omitted compiler evidence"))
        _receipts += Json.obj("validationOperation" -> Json.fromString("failed-Compile-with-compiler-evidence"),
          "outcome" -> Json.fromString(result.outcome.toString), "termination" -> Json.fromString(native.termination.toString),
          "stdoutBase64" -> Json.fromString(java.util.Base64.getEncoder.encodeToString(native.stdout.content.toArray)),
          "stderrBase64" -> Json.fromString(java.util.Base64.getEncoder.encodeToString(native.stderr.content.toArray)),
          "stdoutTruncated" -> Json.fromBoolean(native.stdout.truncated), "stderrTruncated" -> Json.fromBoolean(native.stderr.truncated),
          "compilerEvidence" -> io.circe.parser.parse(SbtCompilerEvidence.encode(evidence)).toOption.get)
        require(result.outcome.isInstanceOf[SbtExecutionOutcome.Failed], "Expected actual failed Compile")
        evidence -> native
      case other => throw new IllegalStateException("Failed Compile did not yield a native result: " + other)
    }
  }
  def run[A](operation: UnitOfWorkOp[A]): A = {
    val uow = new UnitOfWork(_context)
    val result = try new UnitOfWorkInterpreter(uow).interpret(operation) finally uow.dispose()
    _receipts += Json.obj("typedOperation" -> Json.fromString(operation.toString.take(8192)),
      "outcome" -> Json.fromString(result.toString.take(32768)))
    result.toOption.getOrElse(throw new IllegalStateException("Typed real tool operation did not return a value"))
  }
  def validate(operation: SbtOperation, effects: Vector[ScalaToolEffectReceipt]): Unit = {
    val binding = _plan.workspaceAdmissionOption.get.bindingC(_ids.head).toOption.get
    val hashes = effects.flatMap(_.changes).map { effect =>
      val bytes = ScalaToolWorkspaceSnapshot.readBoundedC(binding, effect.path, 64L * 1024L * 1024L).toOption.get
      val hash = ScalaToolWorkspaceSnapshot.sha256(bytes)
      require(effect.postSha256.contains(hash), "Changed source no longer matches the registered effect")
      Json.obj("path" -> Json.fromString(effect.path.value), "postSha256" -> Json.fromString(hash))
    }
    _receipts += Json.obj("validationInput" -> Json.fromString(operation.toString),
      "workspace" -> Json.fromString(_ids.head.value), "candidate" -> Json.fromString("retained-live-source"),
      "changedFiles" -> Json.fromValues(hashes))
    run(UnitOfWorkOp.SbtExecAttempt(SbtTarget(_ids.head), operation)) match {
      case SbtExecutionAttempt.Observed(result) =>
        val native = result.processResult
        def _base64_(bytes: Vector[Byte]): Json = Json.fromString(java.util.Base64.getEncoder.encodeToString(bytes.toArray))
        _receipts += Json.obj("validationOperation" -> Json.fromString(operation.toString),
          "workspace" -> Json.fromString(result.target.workspaceId.value), "outcome" -> Json.fromString(result.outcome.toString),
          "termination" -> Json.fromString(native.termination.toString), "program" -> Json.fromString(native.safeProgramIdentity),
          "stdoutBase64" -> _base64_(native.stdout.content), "stderrBase64" -> _base64_(native.stderr.content),
          "stdoutByteCount" -> Json.fromLong(native.stdout.byteCount), "stderrByteCount" -> Json.fromLong(native.stderr.byteCount),
          "stdoutTruncated" -> Json.fromBoolean(native.stdout.truncated), "stderrTruncated" -> Json.fromBoolean(native.stderr.truncated),
          "elapsedMillis" -> Json.fromLong(native.elapsedMillis), "changedFiles" -> Json.fromValues(hashes))
        require(result.outcome == SbtExecutionOutcome.Succeeded, "Validation of actual changed source failed")
      case other => throw new IllegalStateException("Validation did not yield a native result: " + other)
    }
  }
  def observed(attempt: ScalaToolExecutionAttempt): ScalaToolExecutionResult = attempt match {
    case ScalaToolExecutionAttempt.Observed(result) =>
      def _base64_(bytes: Vector[Byte]): Json = Json.fromString(java.util.Base64.getEncoder.encodeToString(bytes.toArray))
      val effects = result.effectReceipt.toVector.flatMap(_.changes).map { effect => Json.obj(
        "path" -> Json.fromString(effect.path.value), "originalBase64" -> effect.originalBytes.fold(Json.Null)(_base64_),
        "originalSha256" -> effect.originalSha256.fold(Json.Null)(Json.fromString),
        "postSha256" -> effect.postSha256.fold(Json.Null)(Json.fromString), "appliedDiff" -> Json.fromString(effect.appliedDiff)) }
      val input = result.directInputEvidence.fold(Json.Null) { value =>
        def _strings_(values: Vector[String]): Json = Json.fromValues(values.map(Json.fromString))
        Json.obj("workspace" -> Json.fromString(value.workspace.workspaceId.value),
          "candidate" -> Json.fromString(value.workspace.candidate), "root" -> Json.fromString(value.workspaceRoot),
          "workspaceDigest" -> Json.fromString(value.workspaceDigest), "source" -> Json.fromString(value.source.path.value),
          "sourceSha256" -> Json.fromString(value.source.sha256), "sourceUri" -> Json.fromString(value.sourceUri),
          "buildTarget" -> Json.obj("uri" -> Json.fromString(value.buildTarget.buildTargetUri),
            "displayName" -> Json.fromString(value.buildTarget.displayName), "sourceSet" -> Json.fromString(value.buildTarget.sourceSet.toString),
            "scalaVersion" -> Json.fromString(value.buildTarget.scalaVersion),
            "compilerOptions" -> _strings_(value.buildTarget.compilerOptions), "classpath" -> _strings_(value.buildTarget.classpath)),
          "scalafix" -> value.scalafix.fold(Json.Null) { fix => Json.obj("rule" -> Json.fromString(fix.rule),
            "scalaVersion" -> Json.fromString(fix.dialect.scalaVersion), "compilerOptions" -> _strings_(fix.dialect.compilerOptions),
            "classpath" -> _strings_(fix.classpath), "termination" -> Json.fromString(fix.termination.toString),
            "semanticDb" -> fix.semanticDb.fold(Json.Null) { semantic =>
              Json.obj("path" -> Json.fromString(semantic.identity.path.value), "sha256" -> Json.fromString(semantic.identity.sha256),
                "targetRoot" -> Json.fromString(semantic.targetRoot), "documentUri" -> Json.fromString(semantic.documentUri),
                "sourceMd5" -> Json.fromString(semantic.sourceMd5)) }) })
      }
      _receipts += Json.obj("workspace" -> Json.fromString(result.target.workspace.target.workspaceId.value),
        "candidate" -> Json.fromString(result.target.workspace.target.candidate), "inputDigest" -> Json.fromString(result.target.workspace.digest),
        "root" -> Json.fromString(_plan.workspaceAdmissionOption.get.bindingC(result.target.workspace.target.workspaceId).toOption.get.workingDirectoryC.toOption.get.toString),
        "operation" -> Json.fromString(result.operation.wireName), "termination" -> Json.fromString(result.processResult.termination.toString),
        "stdoutBase64" -> _base64_(result.processResult.stdout.content), "stderrBase64" -> _base64_(result.processResult.stderr.content),
        "stdoutTruncated" -> Json.fromBoolean(result.processResult.stdout.truncated), "stderrTruncated" -> Json.fromBoolean(result.processResult.stderr.truncated),
        "elapsedMillis" -> Json.fromLong(result.processResult.elapsedMillis), "observation" -> Json.fromString(result.observation.toString),
        "effectComplete" -> Json.fromBoolean(result.effectReceipt.exists(_.complete)), "effects" -> Json.fromValues(effects),
        "directInputEvidence" -> input,
        "protocolFailure" -> result.protocolFailure.fold(Json.Null)(c => Json.fromString(c.toString)),
        "processReceipts" -> Json.fromValues(result.processReceipts.map(native => Json.obj(
          "program" -> Json.fromString(native.safeProgramIdentity), "termination" -> Json.fromString(native.termination.toString),
          "stdoutBase64" -> _base64_(native.stdout.content), "stderrBase64" -> _base64_(native.stderr.content),
          "stdoutByteCount" -> Json.fromLong(native.stdout.byteCount), "stderrByteCount" -> Json.fromLong(native.stderr.byteCount),
          "stdoutTruncated" -> Json.fromBoolean(native.stdout.truncated), "stderrTruncated" -> Json.fromBoolean(native.stderr.truncated),
          "elapsedMillis" -> Json.fromLong(native.elapsedMillis)))))
      result
    case other => throw new IllegalStateException("Real tool did not yield a process receipt: " + other)
  }
  def close(): Unit = try {
    val productclass = classOf[ScalafmtResolvedConfiguration]
    val productresource = "/" + productclass.getName.replace('.', '/') + ".class"
    val producthash = Using.resource(Option(productclass.getResourceAsStream(productresource))
      .getOrElse(throw new IllegalStateException("Loaded product class bytes are unavailable: " + productresource))) { stream =>
      ScalaToolWorkspaceSnapshot.sha256(stream.readAllBytes().toVector)
    }
    Files.writeString(_base.resolve("evidence.json"), Json.obj("fixture" -> Json.fromString(_fixture_path.toString),
      "plan" -> Json.fromString(_plan_path.toString), "milestone" -> Json.fromString(name),
      "codeOrigin" -> Json.fromString(classOf[ScalaToolApplicationLiveSpec].getProtectionDomain.getCodeSource.getLocation.toString),
      "productCodeSource" -> Json.fromString(productclass.getProtectionDomain.getCodeSource.getLocation.toString),
      "productClassSha256" -> Json.fromString(producthash),
      "receipts" -> Json.fromValues(_receipts.toVector)).spaces2)
  } finally _driver.close()
}

/** Harmless independently provisioned test executable; never selected by production runtime. */
object ScalaToolSpecCommand {
  val FORMAT_CONTROL_FILE = "fixture-" + new String(Character.toChars(0xe0001)) + ".txt"
  val javaExecutable: Path = Paths.get(System.getProperty("java.home"), "bin", "java").toRealPath()
  lazy val prefix: Vector[String] = {
    val urls = scala.collection.mutable.ArrayBuffer.empty[java.net.URL]
    var loader = getClass.getClassLoader
    while (loader != null) {
      loader match { case value: java.net.URLClassLoader => urls ++= value.getURLs; case _ => () }
      loader = loader.getParent
    }
    val code = Vector(getClass, classOf[io.circe.Json], classOf[scala.Option[?]]).map(_.getProtectionDomain.getCodeSource.getLocation)
    val paths = (code ++ urls).filter(_.getProtocol == "file").map(url => Paths.get(url.toURI).toRealPath().toString).distinct
    val system = System.getProperty("java.class.path").split(java.io.File.pathSeparator).toVector
      .filter(_.nonEmpty).map(path => Paths.get(path).toAbsolutePath.normalize().toString)
    Vector("-cp", (paths ++ system).distinct.mkString(java.io.File.pathSeparator), "org.goldenport.cncf.action.ScalaToolSpecCommand")
  }
  def main(args: Array[String]): Unit = {
    val mode = args(0)
    val version = args(1)
    val options = io.circe.parser.parse(args(2)).toOption.get.asArray.get.toVector.flatMap(_.asString)
    val readiness = io.circe.parser.parse(args(3)).toOption.get.asArray.get.toVector
    require(readiness.nonEmpty)
    val arguments = args.drop(4).toVector
    def _option_(name: String): String = arguments(arguments.indexOf(name) + 1)
    if (mode == "fix") {
      if (arguments.contains("--version")) println("fixture-scalafix-1")
      else {
        require(_option_("--scala-version") == version)
        require(arguments.filter(_.startsWith("--scalac-options=")).map(_.stripPrefix("--scalac-options=")) == options)
        val path = Paths.get(_option_("--files"))
        Files.writeString(path, Files.readString(path).replace("n=1", if (options.contains("-Xsource:3")) "n=3" else "n=2"))
      }
    } else if (mode == "format") {
      if (arguments.contains("--version")) println("scalafmt 3.8.6")
      else {
        val configindex = arguments.indexOf("--config")
        val paths = arguments.drop(configindex + 2).map(Paths.get(_))
        val selected = paths.filterNot(_.getFileName.toString.contains("Excluded"))
        if (selected.isEmpty) {
          System.err.println("Exception in thread \"main\" org.scalafmt.Error$NoMatchingFiles$: No files formatted/tested. Verify include/exclude filters and command line arguments.")
          System.exit(1)
        }
        selected.foreach { path =>
          val output = Files.readString(path).replace("n=1", "n = 1")
          if (arguments.contains("--stdout")) print(output) else Files.writeString(path, output)
        }
      }
    } else {
      val input = new java.io.BufferedInputStream(System.in)
      def _line_(): String = {
        val output = new java.io.ByteArrayOutputStream
        var byte = input.read()
        while (byte >= 0 && byte != 10) { output.write(byte); byte = input.read() }
        if (byte < 0 && output.size == 0) throw new java.io.EOFException
        new String(output.toByteArray, UTF_8).stripSuffix("\r")
      }
      def _send_(value: Json): Unit = {
        val bytes = value.mapObject(_.add("jsonrpc", Json.fromString("2.0"))).noSpaces.getBytes(UTF_8)
        System.out.write(s"Content-Length: ${bytes.length}\r\n\r\n".getBytes(UTF_8)); System.out.write(bytes); System.out.flush()
      }
      def _str_(value: String): Json = Json.fromString(value)
      val root = Paths.get("").toAbsolutePath.toRealPath()
      var opened = Json.Null
      var active = true
      var readinessqueries = 0
      while (active) {
        val length = _line_().stripPrefix("Content-Length: ").toInt
        while (_line_().nonEmpty) ()
        val message = io.circe.parser.parse(new String(input.readNBytes(length), UTF_8)).toOption.get
        val method = message.hcursor.get[String]("method").toOption.get
        val params = message.hcursor.downField("params").focus.getOrElse(Json.Null)
        if (method == "exit" || method == "build/exit") active = false
        else if (method == "textDocument/didOpen") {
          opened = params.hcursor.downField("textDocument").focus.get
          _send_(Json.obj("method" -> _str_("textDocument/publishDiagnostics"), "params" -> Json.obj(
            "uri" -> opened.hcursor.downField("uri").focus.get, "version" -> Json.fromInt(1), "diagnostics" -> Json.arr(Json.obj(
              "range" -> Json.obj("start" -> Json.obj("line" -> Json.fromInt(0), "character" -> Json.fromInt(0)),
                "end" -> Json.obj("line" -> Json.fromInt(0), "character" -> Json.fromInt(6))), "message" -> _str_("fixture diagnostic"))))))
        } else message.hcursor.downField("id").focus.foreach { id =>
          val targets = if (options.contains("fixture-no-targets")) Vector.empty[String]
            else if (options.contains("fixture-shared")) Vector("main", "test", "shared")
            else if (options.contains("fixture-duplicate-target")) Vector("main", "main") else Vector("main", "test")
          val retainedCompilerTarget = options.contains("fixture-retained-compiler-target")
          val result = method match {
            case "initialize" => Json.obj("capabilities" -> Json.obj("codeActionProvider" -> Json.True), "serverInfo" -> Json.obj("version" -> _str_("fixture-metals-1")))
            case "build/initialize" => Json.obj("displayName" -> _str_("fixture-bsp"), "version" -> _str_("1"), "bspVersion" -> _str_("2.1.0"), "capabilities" -> Json.obj())
            case "workspace/buildTargets" =>
              val selected = if (retainedCompilerTarget) Vector("root/Compile", "consumerInput/Compile") else targets
              Json.obj("targets" -> Json.fromValues(selected.map { name =>
                val useNestedModule = if (retainedCompilerTarget) name == "consumerInput/Compile"
                  else options.contains("fixture-confirm-module-scope") && !options.contains("fixture-mismatch-module-base")
                val base = if (useNestedModule) root.resolve("modules/consumer-input") else root
                Json.obj("id" -> Json.obj("uri" -> _str_(root.toUri.toString + "#" + name)),
                  "displayName" -> _str_(if (options.contains("fixture-same-display")) "same" else name),
                  "baseDirectory" -> _str_(base.toUri.toString),
                  "tags" -> Json.arr(_str_(if (name == "test") "test" else "library")), "data" -> Json.obj("scalaVersion" -> _str_(version)))
              }))
            case "buildTarget/outputPaths" =>
              if (retainedCompilerTarget && options.contains("fixture-mutate-module-cache"))
                Files.writeString(root.resolve("modules/consumer-input/target/scala-3.3.8/update/update_cache_3/inputs"),
                  "updated BSP cache input")
              val output = if (options.contains("fixture-mismatch-module-output")) root.resolve("other/target")
                else root.resolve("modules/consumer-input/target")
              Json.obj("items" -> Json.fromValues(params.hcursor.get[Vector[Json]]("targets").toOption.get.map { target =>
                Json.obj("target" -> target, "outputPaths" -> Json.arr(Json.obj("uri" -> _str_(output.toUri.toString),
                  "kind" -> Json.fromInt(2))))
              }))
            case "buildTarget/resources" => throw new IllegalStateException("BSP discovery must not query resource tasks")
            case "buildTarget/sources" =>
              require(!retainedCompilerTarget, "Retained compiler evidence must supply source membership")
              if (options.contains("fixture-mutate-build")) Files.writeString(root.resolve("build.sbt"), "// unexpected BSP mutation\n")
              if (options.contains("fixture-mutate-format-control-file"))
                Files.writeString(root.resolve(FORMAT_CONTROL_FILE), "updated supplementary control file")
              if (options.contains("fixture-mutate-module-cache")) Files.writeString(
                root.resolve("modules/consumer-input/target/scala-3.3.8/update/update_cache_3/inputs"), "updated BSP cache input")
              if (options.contains("fixture-indeterminate-nested-git")) {
                Files.createDirectories(root.resolve(".git"))
                Files.createDirectories(root.resolve("src/main/.git"))
              }
              if (options.contains("fixture-remove-index")) Files.deleteIfExists(root.resolve(".git/index"))
              Json.obj("items" -> Json.fromValues(params.hcursor.get[Vector[Json]]("targets").toOption.get.map { target =>
                val test = target.hcursor.get[String]("uri").toOption.get.endsWith("#test")
                val uri = root.resolve(if (test) "src/test/scala" else "src/main/scala").toUri.toString.replace("file:///", "file:/")
                val absent = root.resolve(if (test) "src/test/scala-3" else "src/main/scala-3").toUri.toString
                Json.obj("target" -> (if (options.contains("fixture-crossed-sources")) Json.obj("uri" -> _str_("file:///crossed")) else target), "sources" -> Json.arr(
                  Json.obj("uri" -> _str_(uri), "kind" -> Json.fromInt(2)),
                  Json.obj("uri" -> _str_(absent), "kind" -> Json.fromInt(2))))
              }))
            case "buildTarget/scalacOptions" => Json.obj("items" -> Json.fromValues(params.hcursor.get[Vector[Json]]("targets").toOption.get.map(target =>
              Json.obj("target" -> target, "options" -> Json.fromValues(if (retainedCompilerTarget) Vector.empty else options.map(_str_)),
                "classpath" -> Json.arr(), "classDirectory" -> _str_(root.resolve("target/classes").toUri.toString)))))
            case "workspace/executeCommand" => if (params.hcursor.get[String]("command").toOption.contains("list-build-targets")) {
              val reply = readiness(math.min(readinessqueries, readiness.size - 1))
              readinessqueries += 1
              System.err.println("readiness-query:" + readinessqueries)
              reply
            } else Json.Null
            case "textDocument/codeAction" =>
              val text = opened.hcursor.get[String]("text").toOption.get.stripSuffix("\n")
              Json.arr(Json.obj("title" -> _str_("Fixture edit"), "kind" -> _str_("quickfix"), "edit" -> Json.obj("changes" -> Json.obj(
                opened.hcursor.get[String]("uri").toOption.get -> Json.arr(Json.obj(
                  "range" -> Json.obj("start" -> Json.obj("line" -> Json.fromInt(0), "character" -> Json.fromInt(0)),
                    "end" -> Json.obj("line" -> Json.fromInt(0), "character" -> Json.fromInt(text.length))),
                  "newText" -> _str_(text.replace("n=1", "n = 1"))))))))
            case "shutdown" | "build/shutdown" => System.err.println("shutdown-tail:" + mode); Json.Null
            case _ => Json.Null
          }
          if (method == "buildTarget/sources" && options.contains("fixture-refuse-sources"))
            _send_(Json.obj("id" -> id, "error" -> Json.obj("code" -> Json.fromInt(-32603), "message" -> _str_("Fixture refusal"))))
          else _send_(Json.obj("id" -> id, "result" -> result))
        }
      }
    }
  }
}
