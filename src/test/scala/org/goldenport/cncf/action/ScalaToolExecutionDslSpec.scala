/**
 * @since   Dec. 11, 2026
 * @version Dec. 11, 2026
 */
package org.goldenport.cncf.action

import java.nio.file.{Files, Path, Paths}
import java.nio.charset.StandardCharsets.UTF_8
import scala.jdk.CollectionConverters.*
import scala.util.Using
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
          val document = Vector(8.toByte, 4.toByte) ++ _field_(2, selection.source.value) ++ _field_(4, md5)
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
}

private final class ScalaToolDslBehavior(val behaviorCore: Behavior.Core) extends Behavior {
  def metalsattempt(target: MetalsCodeActionsTarget) = metals_code_actions_attempt(target)
  def fixattempt(target: ScalafixPreviewTarget) = scalafix_preview_attempt(target)
  def formatattempt(target: ScalafmtPreviewTarget) = scalafmt_preview_attempt(target)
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
  compilerOptions: Vector[String] = Vector("-Wunused:all")) extends AutoCloseable {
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
  private val _limits = ProcessExecutionLimits(Some(5000L), Some(20000L), Some(2000L), Some(1048576L),
    Some(1048576L), Some(1048576L), Some(32L), Some(131072L), Some(8L), Some(1048576L), Some(8388608L))
  private val _python = Paths.get("/usr/bin/python3")
  private val _server = "fixture_scala_version = " + Json.fromString(scalaVersion).noSpaces +
    "\nfixture_compiler_options = " + Json.fromValues(compilerOptions.map(Json.fromString)).noSpaces +
    "\n" + ScalaToolSpecServer.source
  private val _declarations = ScalaToolOperation.values.toVector.map { operation =>
    val mode = operation match {
      case ScalaToolOperation.MetalsCodeActions => "metals"
      case ScalaToolOperation.ScalafixPreview => "fix"
      case ScalaToolOperation.ScalafmtPreview => "format"
    }
    ScalaToolRuntimeDeclaration(workspaceId, "local", operation,
      ProcessCapabilityId.parseC("fixture-" + operation.wireName).toOption.get, "fixture-" + operation.wireName,
      _python, Paths.get("/usr/bin/sandbox-exec"), _python,
      Vector("-I", "-B", "-c", _server, mode, root.resolve("src/main/scala/Main.scala").toString),
      Some(_python), Vector("-I", "-B", "-c", _server, "bsp"),
      if (operation == ScalaToolOperation.ScalafixPreview) Vector(ScalaToolRule("FixtureRule", false), ScalaToolRule("SemanticRule", true)) else Vector.empty,
      Vector.empty, _limits, Map("PATH" -> "/usr/bin:/bin", "HOME" -> area.toString))
  }
  private val _declaration = RuntimeProcessExecutionPlanDeclaration(Vector.empty,
    Map(owner -> _declarations.map(d => ProcessExecutionGrant(d.capability))), RuntimeProcessExecutionPlanCodec.SCHEMA_V10,
    Vector(WorkspaceRuntimeDeclaration(workspaceId, root)), Vector(WorkspaceGrant(owner, workspaceId, WorkspacePermission.Manage)),
    scalaToolDeclarations = _declarations)
  // Exercise the ordinary JSON declaration/grant path rather than injecting prepared process admission.
  val plan: RuntimeProcessExecutionPlan = RuntimeProcessExecutionPlanCodec.decode(
    RuntimeProcessExecutionPlanDeclarationCodec.encode(_declaration).toOption.get).toOption.get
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
        sys.stdout.write(file.read_text().replace('n=1', 'n=3' if '-Xsource:3' in options else 'n=2'))
    sys.exit(0)
if mode == 'format':
    file = pathlib.Path(sys.argv[-1])
    excluded = 'Excluded' in file.name
    value = '' if excluded else file.read_text().replace('n=1', 'n = 1')
    print('CNCF-FMT-V1\t' + ('excluded' if excluded else 'changed') + '\t' +
        base64.b64encode(b'fixture-scalafmt-1').decode() + '\t' + base64.b64encode(value.encode()).decode())
    sys.exit(0)
if mode == 'metals':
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
    if method == 'textDocument/didOpen': opened = params['textDocument']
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
