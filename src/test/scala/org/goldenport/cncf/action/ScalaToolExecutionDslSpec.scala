/**
 * @since   Dec. 11, 2026
 * @version Dec. 12, 2026
 */
package org.goldenport.cncf.action

import java.nio.file.{Files, Path, Paths}
import java.nio.charset.StandardCharsets.UTF_8
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import io.circe.Json
import org.goldenport.Consequence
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
        recorded.map(_.occurrences.map(_.operation)) shouldBe targets.zip(ScalaToolOperation.values.toVector).map {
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
      Vector(Json.Null, Json.arr(Json.fromInt(1)), Json.arr(Json.fromString("main"), Json.fromString("main")),
        Json.arr(Json.fromString("foreign"))).foreach { response =>
        val fixture = new ScalaToolSpecFixture(application = true, metalsTargetResponses = Vector(response))
        try {
          val path = _path("src/main/scala/Main.scala")
          val reference = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "candidate")))
          val target = ScalaToolApplyTarget(MetalsCodeActionsTarget(reference, "local",
            ScalaToolProjectSelection(path, "main", ScalaToolSourceSet.Main), _diagnostic), Vector(path))
          When("the admitted child returns the invalid or foreign readiness list")
          val result = _observed(fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.MetalsApply)))
          Then("the refusal and real termination are retained and no Quick Fix changes the source")
          result.observation.disposition shouldBe ScalaToolDisposition.Unavailable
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
        result.processResult.termination shouldBe ProcessExecutionTermination.TimedOut
        result.processReceipts.last.termination shouldBe ProcessExecutionTermination.TimedOut
        result.effectReceipt.get.changes shouldBe empty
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
        val receipt = result.effectReceipt.get
        receipt.complete shouldBe true
        receipt.changes.map(_.path) shouldBe Vector(path)
        receipt.changes.head.originalBytes shouldBe Some(original.getBytes(UTF_8).toVector)
        receipt.changes.head.postSha256 shouldBe Some(ScalaToolWorkspaceSnapshot.sha256(Files.readAllBytes(fixture.root.resolve(path.value)).toVector))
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
        When("a foreign BSP recipe is present on a newly bound source")
        Files.delete(fixture.root.resolve(".bsp/cncf.json"))
        val recipe = "{\"argv\":[\"/unprovisioned/executable\"],\"languages\":[\"scala\",\"java\"]}"
        Files.writeString(fixture.root.resolve(".bsp/foreign.json"), recipe)
        val fresh = fixture.evaluate(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(fixture.workspaceId, "new-candidate")))
        val result = fixture.evaluate(UnitOfWorkOp.ScalaToolExecAttempt(target.copy(tool = raw.copy(workspace = fresh)), ScalaToolOperation.MetalsApply))
        Then("the original connection and source remain untouched")
        result shouldBe a[ScalaToolExecutionAttempt.Uncertain]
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

}

private final class ScalaToolDslBehavior(val behaviorCore: Behavior.Core) extends Behavior {
  def metalsattempt(target: MetalsCodeActionsTarget) = metals_code_actions_attempt(target)
  def fixattempt(target: ScalafixPreviewTarget) = scalafix_preview_attempt(target)
  def formatattempt(target: ScalafmtPreviewTarget) = scalafmt_preview_attempt(target)
  def dialogue(request: ProcessExecutionRequest, protocol: ProcessExecutionDialogue => Consequence[Unit]) = process_dialogue(request)(protocol)
  def oneshot(request: ProcessExecutionRequest) = process_exec(request)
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
  processTimeoutMillis: Long = 20000L) extends AutoCloseable {
  val workspaceId: WorkspaceId = WorkspaceId.parseC("project").toOption.get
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
  private val _declarations = ScalaToolOperation.values.toVector.filter(_.isApplication == application).map { operation =>
    val mode = operation.previewOperation match {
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
  private val _declaration = RuntimeProcessExecutionPlanDeclaration(Vector(_generic),
    Map(owner -> (_declarations.map(d => ProcessExecutionGrant(d.capability)) :+ ProcessExecutionGrant(dialogueCapability))), RuntimeProcessExecutionPlanCodec.SCHEMA_V10,
    Vector(WorkspaceRuntimeDeclaration(workspaceId, root)), Vector(WorkspaceGrant(owner, workspaceId, WorkspacePermission.Manage)),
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
    processexecutiondriveroption = Some(driver), processexecutionadmissionoption = Some(plan.admission),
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

private final class ScalaToolApplicationFixture(name: String) extends AutoCloseable {
  private val _fixture_path = Paths.get(sys.env.getOrElse("CNCF_SCALA_TOOL_APPLY_FIXTURE",
    throw new IllegalArgumentException("Missing CNCF_SCALA_TOOL_APPLY_FIXTURE; real marked worktrees and provisioned tools are required")))
  require(_fixture_path.isAbsolute)
  private val _fixture = io.circe.parser.parse(Files.readString(_fixture_path)).toOption.get.hcursor
  def text(field: String): String = _fixture.get[String](field).toOption.get
  def optionalText(field: String): Option[String] = _fixture.get[Option[String]](field).toOption.flatten
  def int(field: String, default: Int): Int = _fixture.get[Int](field).toOption.getOrElse(default)
  def path(field: String): WorkspaceRelativePath = WorkspaceRelativePath.parseC(text(field)).toOption.get
  val profile: String = text("profile")
  val diagnostic: ScalaToolDiagnostic = ScalaToolDiagnostic(ScalaToolRange(
    ScalaToolPosition(int("diagnosticLine", 0), int("diagnosticStart", 0)),
    ScalaToolPosition(int("diagnosticLine", 0), int("diagnosticEnd", 0))), text("diagnosticMessage"), optionalText("diagnosticCode"))
  def semanticDb: ScalaToolSemanticDb = {
    val value = _fixture.downField("semanticDb")
    ScalaToolSemanticDb(WorkspaceRelativePath.parseC(value.get[String]("path").toOption.get).toOption.get,
      value.get[String]("sha256").toOption.get)
  }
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
    require(Files.isRegularFile(root.resolve(".git"))) // actual Git worktree marker; linkage is retained by fixture provisioning.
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
  def reference(index: Int): ScalaToolWorkspaceReference = run(UnitOfWorkOp.ScalaToolBind(ScalaToolWorkspaceTarget(_ids(index), "retained-live-source")))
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
      _receipts += Json.obj("workspace" -> Json.fromString(result.target.workspace.target.workspaceId.value),
        "candidate" -> Json.fromString(result.target.workspace.target.candidate), "inputDigest" -> Json.fromString(result.target.workspace.digest),
        "root" -> Json.fromString(_plan.workspaceAdmissionOption.get.bindingC(result.target.workspace.target.workspaceId).toOption.get.workingDirectoryC.toOption.get.toString),
        "operation" -> Json.fromString(result.operation.wireName), "termination" -> Json.fromString(result.processResult.termination.toString),
        "stdoutBase64" -> _base64_(result.processResult.stdout.content), "stderrBase64" -> _base64_(result.processResult.stderr.content),
        "stdoutTruncated" -> Json.fromBoolean(result.processResult.stdout.truncated), "stderrTruncated" -> Json.fromBoolean(result.processResult.stderr.truncated),
        "elapsedMillis" -> Json.fromLong(result.processResult.elapsedMillis), "observation" -> Json.fromString(result.observation.toString),
        "effectComplete" -> Json.fromBoolean(result.effectReceipt.exists(_.complete)), "effects" -> Json.fromValues(effects),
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
    Files.writeString(_base.resolve("evidence.json"), Json.obj("fixture" -> Json.fromString(_fixture_path.toString),
      "plan" -> Json.fromString(_plan_path.toString), "milestone" -> Json.fromString(name),
      "codeOrigin" -> Json.fromString(classOf[ScalaToolApplicationLiveSpec].getProtectionDomain.getCodeSource.getLocation.toString),
      "receipts" -> Json.fromValues(_receipts.toVector)).spaces2)
  } finally _driver.close()
}

/** Harmless independently provisioned test executable; never selected by production runtime. */
object ScalaToolSpecCommand {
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
          val targets = Vector("main", "test")
          val result = method match {
            case "initialize" => Json.obj("capabilities" -> Json.obj("codeActionProvider" -> Json.True), "serverInfo" -> Json.obj("version" -> _str_("fixture-metals-1")))
            case "build/initialize" => Json.obj("displayName" -> _str_("fixture-bsp"), "version" -> _str_("1"), "bspVersion" -> _str_("2.1.0"), "capabilities" -> Json.obj())
            case "workspace/buildTargets" => Json.obj("targets" -> Json.fromValues(targets.map(name => Json.obj(
              "id" -> Json.obj("uri" -> _str_(root.toUri.toString + "#" + name)), "displayName" -> _str_(name),
              "tags" -> Json.arr(_str_(if (name == "test") "test" else "library")), "data" -> Json.obj("scalaVersion" -> _str_(version))))))
            case "buildTarget/sources" => Json.obj("items" -> Json.fromValues(params.hcursor.get[Vector[Json]]("targets").toOption.get.map { target =>
              val test = target.hcursor.get[String]("uri").toOption.get.endsWith("#test")
              val uri = root.resolve(if (test) "src/test/scala" else "src/main/scala").toUri.toString.replace("file:///", "file:/")
              val absent = root.resolve(if (test) "src/test/scala-3" else "src/main/scala-3").toUri.toString
              Json.obj("target" -> target, "sources" -> Json.arr(
                Json.obj("uri" -> _str_(uri), "kind" -> Json.fromInt(2)),
                Json.obj("uri" -> _str_(absent), "kind" -> Json.fromInt(2))))
            }))
            case "buildTarget/scalacOptions" => Json.obj("items" -> Json.fromValues(params.hcursor.get[Vector[Json]]("targets").toOption.get.map(target =>
              Json.obj("target" -> target, "options" -> Json.fromValues(options.map(_str_)), "classpath" -> Json.arr()))))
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
          _send_(Json.obj("id" -> id, "result" -> result))
        }
      }
    }
  }
}
