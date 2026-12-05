/**
 * @since   Dec.  4, 2026
 * @version Dec.  5, 2026
 */
package org.goldenport.cncf.processexecution

import org.goldenport.cncf.workspace.{WorkspaceId, WorkspaceRelativePath}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

@org.goldenport.cncf.validation.annotation.ValidationSpecification(
  declaration = classOf[org.goldenport.cncf.validation.AdmissionTestDeclaration])
final class FlutterExecutionSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _workspace = WorkspaceId.parseC("project").toOption.get
  private def _path(s: String) = WorkspaceRelativePath.parseC(s).toOption.get

  "Flutter execution boundaries" should {
    "reject oversized effective arguments and retain owner-observed prelaunch outcomes" in {
      Given("a disposable SDK, admitted workspace and bounded host and grant")
      val base = java.nio.file.Files.createDirectories(java.nio.file.Path.of("target", "flutter-boundary").toAbsolutePath)
      val root = java.nio.file.Files.createTempDirectory(base, "fixture-")
      val executable = root.resolve("flutter")
      java.nio.file.Files.copy(java.nio.file.Path.of("/usr/bin/true"), executable)
      executable.toFile.setExecutable(true)
      val checkout = java.nio.file.Files.createDirectory(root.resolve("checkout"))
      val owner = org.goldenport.cncf.component.ComponentId("org.goldenport.spec.Flutter")
      val admission = org.goldenport.cncf.workspace.WorkspaceExecutionAdmission.createC(Vector(_workspace -> checkout),
        Vector(org.goldenport.cncf.workspace.WorkspaceGrant(owner, _workspace, org.goldenport.cncf.workspace.WorkspacePermission.Manage))).toOption.get
      val binding = admission.bindingC(_workspace).toOption.get
      val capability = ProcessCapabilityId.parseC("flutter-test").toOption.get
      val limits = ProcessExecutionLimits(Some(5000L), Some(5000L), Some(100L), Some(65536L),
        Some(65536L), Some(65536L), Some(16L), Some(65536L), Some(16L), Some(65536L), Some(65536L))
      val definition = FlutterProgramDefinition.prepareC("local", FlutterOperation.Test, capability,
        "fixture", executable, limits, Map.empty).toOption.get.bindC(binding).toOption.get
      val target = FlutterTestTarget(_workspace, "local", FlutterTestSelection.Files(Vector(_path("test/a.dart"))))
      val narrowed = FlutterProgramDefinition.specializeC(definition, target, FlutterOperation.Test).toOption.get
      val policy = ProcessExecutionPolicy.createC(Vector(narrowed)).toOption.get
      val grant = ProcessExecutionGrant(capability)
      val area = new ProcessExecutionWorkArea(java.nio.file.Files.createDirectory(root.resolve("area")))
      val driver = new LocalProcessExecutionDriver()
      try {
        When("a tighter grant and long explicit selections exceed effective limits")
        val count = policy.resolveFlutterC(narrowed, grant.copy(maximumLimits = ProcessExecutionLimits(argumentCount = Some(3L))))
        val bytes = policy.resolveFlutterC(narrowed, grant.copy(maximumLimits = ProcessExecutionLimits(argumentBytes = Some(10L))))
        Then("both are refused before a process is launched")
        count.toOption shouldBe None
        bytes.toOption shouldBe None

        Given("an admitted analysis command whose output path expands in its work area")
        val analyze = FlutterProgramDefinition.prepareC("local", FlutterOperation.Analyze, capability,
          "fixture", executable, limits, Map.empty).toOption.get.bindC(binding).toOption.get
        val selected = FlutterProgramDefinition.specializeC(analyze, FlutterAnalyzeTarget(_workspace, "local"), FlutterOperation.Analyze).toOption.get
        val apolicy = ProcessExecutionPolicy.createC(Vector(selected)).toOption.get
        val alimit = selected.fixedArguments.map(_.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong).sum
        val resolved = apolicy.resolveFlutterC(selected, grant.copy(maximumLimits = ProcessExecutionLimits(argumentBytes = Some(alimit)))).toOption.get
        When("the work area expands the output token")
        val expanded = driver.startC(resolved, area).flatMap(_.awaitC)
        Then("the driver records a known no-launch result")
        expanded.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.NotStarted)

        Given("an admitted SDK that becomes unavailable")
        val ordinary = apolicy.resolveFlutterC(selected, grant).toOption.get
        java.nio.file.Files.delete(executable)
        When("the driver observes the missing executable")
        val missing = driver.startC(ordinary, area).flatMap(_.awaitC)
        Then("it retains NotStarted")
        missing.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.NotStarted)
        java.nio.file.Files.copy(java.nio.file.Path.of("/usr/bin/true"), executable)
        executable.toFile.setExecutable(false, false)
        driver.startC(ordinary, area).flatMap(_.awaitC).toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.NotStarted)
        executable.toFile.setExecutable(true)
        Given("a launcher that fails after the submission boundary")
        val failing = new LocalProcessExecutionDriver("uncertain", new LocalProcessLauncher {
          def startBlocking(command: Vector[String]): Process = throw new java.io.IOException("fixture")
          override def startBlocking(command: Vector[String], workingDirectory: java.nio.file.Path, environment: Map[String, String]): Process =
            throw new java.io.IOException("fixture")
        })
        try {
          When("launcher submission fails")
          val failed = failing.startC(ordinary, area).flatMap(_.awaitC)
          Then("the result remains LaunchFailed rather than a no-launch claim")
          failed.toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.LaunchFailed)
        } finally {
          intercept[IllegalStateException] { failing.close() }
        }
        driver.close()
        driver.startC(ordinary, area).flatMap(_.awaitC).toOption.map(_.termination) shouldBe Some(ProcessExecutionTermination.NotStarted)
      } finally {
        driver.close()
        area.close()
        val stream = java.nio.file.Files.walk(root)
        try { import scala.jdk.CollectionConverters.*; stream.sorted(java.util.Comparator.reverseOrder[java.nio.file.Path]()).iterator().asScala.foreach(java.nio.file.Files.deleteIfExists(_)) }
        finally stream.close()
      }
    }
  }

  "Flutter typed intent validation" should {
    "accept the three bounded intents and reject mismatched operations" in {
      Given("three bounded Flutter intents")
      val analyze = FlutterAnalyzeTarget(_workspace, "local")
      val test = FlutterTestTarget(_workspace, "local", FlutterTestSelection.Files(Vector(_path("test/main_test.dart"))))
      val build = FlutterBuildTarget(_workspace, "local")
      When("the matching and mismatched operations are validated")
      val analyzevalid = FlutterIntentValidation.validateC(analyze, FlutterOperation.Analyze).toOption.isDefined
      val testvalid = FlutterIntentValidation.validateC(test, FlutterOperation.Test).toOption.isDefined
      val buildvalid = FlutterIntentValidation.validateC(build, FlutterOperation.Build).toOption.isDefined
      val mismatchvalid = FlutterIntentValidation.validateC(analyze, FlutterOperation.Test).toOption.isDefined
      Then("matching operations are accepted and the mismatch is rejected")
      analyzevalid shouldBe true
      testvalid shouldBe true
      buildvalid shouldBe true
      mismatchvalid shouldBe false
    }

    "reject empty, duplicate and excessive explicit selections and invalid profiles" in {
      Given("a test file and bounded selection validation")
      val file = _path("test/main_test.dart")
      def valid(selection: FlutterTestSelection) =
        FlutterIntentValidation.validateC(FlutterTestTarget(_workspace, "local", selection), FlutterOperation.Test).toOption.isDefined
      When("invalid selections, a profile and a relative path are validated")
      val emptyvalid = valid(FlutterTestSelection.Files(Vector.empty))
      val duplicatevalid = valid(FlutterTestSelection.Files(Vector(file, file)))
      val excessivevalid = valid(FlutterTestSelection.Files((1 to 257).map(i => _path(s"test/test_$i.dart")).toVector))
      val profilevalid = FlutterIntentValidation.validateC(FlutterBuildTarget(_workspace, "../bad"), FlutterOperation.Build).toOption.isDefined
      val pathvalid = WorkspaceRelativePath.parseC("../outside.dart").toOption.isDefined
      Then("each invalid input is rejected")
      emptyvalid shouldBe false
      duplicatevalid shouldBe false
      excessivevalid shouldBe false
      profilevalid shouldBe false
      pathvalid shouldBe false
    }
  }
}
