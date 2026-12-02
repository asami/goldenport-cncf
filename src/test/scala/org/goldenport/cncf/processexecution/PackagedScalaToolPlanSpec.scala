package org.goldenport.cncf.processexecution

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.Consequence
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since Dec. 3, 2026
 * @version Dec. 3, 2026
 */
final class PackagedScalaToolPlanSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _metals = "sm-workflow-metals"
  private val _scalafix = "sm-workflow-scalafix-preview"
  private val _tokens = Vector("metals-path-v1", "scalafix-preview-path-v1")
  private val _metals_script = "print('fixed Metals bridge')\n"
  private val _scalafix_script = "print('fixed Scalafix bridge')\n"

  "Packaged Scala tool admission" should {
    "preserve Git and distinguish a missing tool from the available sibling and unauthorized requests" in {
      Given("one admitted Git scope, a selected CAR and an absolute PATH with just the Scalafix tool")
      val fixture = GitExecutionSpecSupport.create(selectedPath = "owned")
      try _with_car { (root, car) =>
        val python = _new_executable(root, "python3")
        val scalafix = _new_executable(root, "scalafix")
        val admitted = ProcessExecutionAdmission.forComponentsC(fixture.policy,
          Map(GitExecutionSpecSupport.owner -> fixture.definitions.map(x => ProcessExecutionGrant(x.capability)))).TAKE
        val scope = fixture.context.cncfCore.scope
        val git = fixture.workspace.bindingC(GitExecutionSpecSupport.workspaceId).TAKE
        When("the launcher installs both fixed recipes for the actual component")
        val prepared = PackagedScalaToolPlan.prepareC(car, _tokens, Set.empty, root.toString).TAKE
        val merged = admitted.withPackagedScalaToolsC(GitExecutionSpecSupport.owner, prepared).TAKE
        Then("the missing Metals executable is an owned nonstart, while Git and Scalafix remain admitted")
        _missing(merged.admitForScopeC(scope, _request(_metals))) shouldBe Some("metals")
        val result = merged.admitForScopeC(scope, _request(_scalafix)).TAKE
        val bound = GitExecutionSpecSupport.contextFor(fixture.root, Some(fixture.workspace), Some(merged),
          fixture.profile.driver, GitExecutionSpecSupport.owner)
        val boundscope = bound.cncfCore.scope
        val changed = result.copy(request = result.request.copy(arguments = Vector("unexpected")))
        ProcessExecutionAdmission.revalidatePackagedScalaToolC(boundscope, changed).isFaillure shouldBe true
        val widened = result.copy(effectiveLimits = ProcessExecutionLimits.empty)
        ProcessExecutionAdmission.revalidatePackagedScalaToolC(boundscope, widened).TAKE.effectiveLimits shouldBe
          result.effectiveLimits
        fixture.profile.driver.executions shouldBe empty
        result.definition._executable_location shouldBe python.toString
        result.effectiveArguments shouldBe Vector("-I", "-B", "-c", _scalafix_script, "--tool", "scalafix",
          "--scalafix-executable", scalafix.toString)
        result.definition._environment.values shouldBe Map("PATH" -> root.toString)
        merged.admitGitForScopeC(scope, git, GitOperation.Head).isSuccess shouldBe true
        val invalid = merged.admitForScopeC(scope, _request(_metals).copy(arguments = Vector("caller-program")))
        invalid.isFaillure shouldBe true
        _missing(invalid) shouldBe None
        val unapproved = admitted.withPackagedScalaToolsC(
          org.goldenport.cncf.component.ComponentId.parseC("org.example.Other").TAKE, prepared).TAKE
          .admitForScopeC(scope, _request(_scalafix))
        unapproved.isFaillure shouldBe true
        _missing(unapproved) shouldBe None
        Files.delete(scalafix)
        val disappeared = merged.admitForScopeC(scope, _request(_scalafix))
        disappeared.isFaillure shouldBe true
        _missing(disappeared) shouldBe None
        Files.createSymbolicLink(root.resolve("metals"), Path.of("/bin/sh"))
        val bad = PackagedScalaToolPlan.prepareC(car, _tokens, Set.empty, root.toString).TAKE
        val invalidtool = admitted.withPackagedScalaToolsC(GitExecutionSpecSupport.owner, bad).TAKE
          .admitForScopeC(scope, _request(_metals))
        invalidtool.isFaillure shouldBe true
        _missing(invalidtool) shouldBe None
      } finally fixture.close()
    }

    "leave an explicitly registered tool without a grant denied" in {
      Given("an explicitly registered Metals program")
      val fixture = GitExecutionSpecSupport.create(selectedPath = "owned")
      try _with_car { (root, car) =>
        val python = _new_executable(root, "host-metals-command")
        _new_executable(root, "metals")
        val host = ProcessProgramDefinition.fromRuntimeC(_request(_metals).capability, "host-metals",
          python.toString, Vector.empty, ProcessArgumentPolicy(Vector.empty,
            admission = ProcessArgumentAdmission.Template, permittedArgumentTemplates = Set(ProcessArgumentTemplate(Vector.empty))),
          fixture.definitions.head.maximumLimits, Set.empty).TAKE
        val hostplan = RuntimeProcessExecutionPlan.createC(Vector(host),
          Map(GitExecutionSpecSupport.owner -> Vector.empty)).TAKE
        When("the CAR also opts in to discovery")
        val fallback = PackagedScalaToolPlan.prepareC(car, _tokens,
          hostplan.admission.packagedScalaToolExclusions, root.toString).TAKE
        val effective = hostplan.withPackagedScalaToolsC(GitExecutionSpecSupport.owner, fallback).TAKE
        Then("the Metals definition remains ungranted and the fallback does not replace it")
        fallback.map(_.capability.value) shouldBe Vector(_scalafix)
        val denied = effective.admission.admitForScopeC(fixture.context.cncfCore.scope, _request(_metals))
        denied.isFaillure shouldBe true
        _missing(denied) shouldBe None
      } finally fixture.close()
    }

    "ignore relative path entries and reject arbitrary recipe strings" in {
      Given("a CAR with a closed versioned selector")
      _with_car { (root, car) =>
        When("the launch path supplies relative entries or a selector asks for an arbitrary executable")
        val missing = PackagedScalaToolPlan.prepareC(car, _tokens, Set.empty, ":.:relative").TAKE
        Then("relative entries never resolve tools and command strings never become capabilities")
        missing.map(_.program) shouldBe Vector(None, None)
        PackagedScalaToolPlan.prepareC(car, Vector("/bin/sh"), Set.empty, root.toString).isFaillure shouldBe true
      }
    }
  }

  private def _request(capability: String): ProcessExecutionRequest =
    ProcessExecutionRequest(ProcessCapabilityId.parseC(capability).TAKE)

  private def _missing(result: Consequence[ResolvedProcessExecution]): Option[String] = result match {
    case Consequence.Failure(reason) => PackagedScalaToolUnavailable.missingExecutable(reason)
    case _ => None
  }

  private def _new_executable(root: Path, name: String): Path = {
    val path = Files.writeString(root.resolve(name), "#!/bin/sh\nexit 0\n")
    path.toFile.setExecutable(true) shouldBe true
    path.toRealPath()
  }

  private def _with_car(f: (Path, Path) => Unit): Unit = {
    val root = Files.createTempDirectory("packaged-scala-tool-spec").toRealPath()
    def _entry_(out: ZipOutputStream, name: String, bytes: Array[Byte]): Unit = {
      out.putNextEntry(new ZipEntry(name))
      out.write(bytes)
      out.closeEntry()
    }
    try {
      val binary = new ByteArrayOutputStream
      Using.resource(new ZipOutputStream(binary)) { out =>
        _entry_(out, "META-INF/sm-workflow/sm-workflow-metals-bridge.py", _metals_script.getBytes(UTF_8))
        _entry_(out, "META-INF/sm-workflow-runtime/sm-workflow-scala-tool-bridge.py", _scalafix_script.getBytes(UTF_8))
      }
      val car = root.resolve("fixture.car")
      Using.resource(new ZipOutputStream(Files.newOutputStream(car)))(
        _entry_(_, "component/main.jar", binary.toByteArray))
      f(root, car)
    } finally Using.resource(Files.walk(root))(_.iterator().asScala.toVector.reverse.foreach(Files.delete))
  }
}
