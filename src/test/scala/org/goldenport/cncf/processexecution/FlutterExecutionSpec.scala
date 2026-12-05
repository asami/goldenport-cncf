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

  "Flutter output observations" should {
    "attribute complete reports and refuse malformed or incomplete evidence" in {
      Given("a workspace and captured Flutter output")
      val root = java.nio.file.Path.of("/tmp/flutter-observation").toAbsolutePath
      def capture(s: String) = ProcessExecutionCapture(s.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector,
        s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong, false)
      def receipt(s: String, code: Int = 0) = ProcessExecutionResult(ProcessExecutionTermination.Exited(code),
        capture(s), capture(""), Vector.empty, 1L, "fixture")
      val target = FlutterAnalyzeTarget(_workspace, "local")
      val report = s"[warning] unused (${root.resolve("lib/a.dart")}:3:2)"
      val summary = "1 issue found. (ran in 1.2s)\n"
      val clean = "No issues found! (ran in 0.1s)\n"
      When("fresh analysis bytes are decoded")
      val observed = FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze,
        receipt(summary), FlutterOutput.AnalysisReport(report.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)), root)
      Then("the location is relative and unspecified fields remain absent")
      observed match {
        case FlutterObservation.Analysis(value) =>
          value.diagnostics.map(_.path) shouldBe Vector("lib/a.dart")
          value.diagnostics.head.code shouldBe None
          value.diagnostics.head.length shouldBe None
        case other => fail(s"unexpected observation: $other")
      }
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, receipt(summary),
        FlutterOutput.AnalysisReport("bad".getBytes.toVector)), root).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, receipt(clean),
        FlutterOutput.AnalysisReport(Vector.empty)), root) shouldBe FlutterObservation.Analysis(FlutterAnalysisObservation(FlutterDiagnosticPolicy.Default, Vector.empty))
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, receipt("2 issues found. (ran in 1.2s)\n"),
        FlutterOutput.AnalysisReport(report.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)), root).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, receipt(summary + summary),
        FlutterOutput.AnalysisReport(report.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)), root).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, receipt(summary.stripSuffix("\n")),
        FlutterOutput.AnalysisReport(report.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)), root).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      val errbytes = summary.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector
      val stderrreceipt = receipt("").copy(stderr = ProcessExecutionCapture(errbytes, errbytes.size, false))
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, stderrreceipt,
        FlutterOutput.AnalysisReport(report.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)), root) shouldBe observed
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, receipt(summary + "Failed to save output to file\n"),
        FlutterOutput.AnalysisReport(report.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)), root).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      val truncated = receipt("").copy(stdout = ProcessExecutionCapture(Vector.empty, 1L, true))
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, truncated,
        FlutterOutput.AnalysisReport(Vector.empty)), root).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Analyze, receipt("")), root)
        .isInstanceOf[FlutterObservation.Unverified] shouldBe true
    }

    "correlate visible cases and reject late events or mismatched completion" in {
      Given("a machine stream with a hidden loader and an explicitly selected file")
      val root = java.nio.file.Path.of("/tmp/flutter-observation")
      val target = FlutterTestTarget(_workspace, "local", FlutterTestSelection.Files(Vector(_path("test/a.dart"))))
      val lines = Vector(
        """{"type":"start","protocolVersion":"0.1.1"}""",
        s"""{"type":"suite","suite":{"id":0,"path":"${root.resolve("test/a.dart")}"}}""",
        """{"type":"allSuites","count":1}""",
        """{"type":"testStart","test":{"id":1,"suiteID":0,"name":"loading","groupIDs":[]}}""",
        """[{"event":"test.startedProcess","params":{"vmServiceUri":null}}]""",
        """{"type":"testDone","testID":1,"result":"success","skipped":false,"hidden":true}""",
        """{"type":"testStart","test":{"id":2,"suiteID":0,"name":"one","groupIDs":[]}}""",
        """{"type":"testDone","testID":2,"result":"success","skipped":false,"hidden":false}""",
        """{"type":"done","success":true}""")
      def observe(s: String, exit: Int = 0): FlutterObservation = {
        val bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector
        val empty = ProcessExecutionCapture(Vector.empty, 0, false)
        val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(exit), ProcessExecutionCapture(bytes, bytes.size, false), empty, Vector.empty, 1L, "fixture")
        FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Test, process), root)
      }
      When("the stream is decoded")
      val stream = lines.mkString("", "\n", "\n")
      val result = observe(stream)
      Then("only the visible selected case is counted")
      result match {
        case FlutterObservation.Test(value) =>
          value.passed shouldBe 1
          value.cases.map(_.name) shouldBe Vector("one")
          value.selectionCovered shouldBe true
        case other => fail(s"unexpected observation: $other")
      }
      observe(stream + lines.last + "\n").isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream, 1).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.stripSuffix("\n")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(lines.dropRight(1).mkString("", "\n", "\n")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace("\"testID\":2", "\"testID\":9")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace("\"count\":1", "\"count\":2")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace("test/a.dart", "test/foreign.dart")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace("\"name\":\"one\"", "\"name\":\"" + ("x" * 8193) + "\""))
        .isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace(lines(7) + "\n", lines(7) + "\n" + lines(7) + "\n")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace(lines(7), "not-json")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace("\"groupIDs\":[]", "\"groupIDs\":[99]")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      val group = """{"type":"group","group":{"id":3,"suiteID":0,"parentID":null,"testCount":1}}"""
      val grouped = stream.replace(lines(6), group + "\n" + lines(6).replace("\"groupIDs\":[]", "\"groupIDs\":[3]"))
      observe(grouped).isInstanceOf[FlutterObservation.Test] shouldBe true
      observe(grouped.replace("\"testCount\":1", "\"testCount\":2")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(grouped.replace(",\"testCount\":1", "")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(grouped.replace("\"testCount\":1", "\"testCount\":\"1\"")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(grouped.replace("\"groupIDs\":[3]", "\"groupIDs\":[\"3\"]")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(grouped.replace("\"testCount\":1", "\"testCount\":-1")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      val secondStart = lines(6).replace("\"id\":2", "\"id\":4").replace("\"one\"", "\"two\"")
        .replace("\"groupIDs\":[]", "\"groupIDs\":[3]")
      val secondDone = lines(7).replace("\"testID\":2", "\"testID\":4")
      val two = grouped.replace("\"testCount\":1", "\"testCount\":2")
        .replace(lines.last, secondStart + "\n" + secondDone + "\n" + lines.last)
      observe(two).isInstanceOf[FlutterObservation.Test] shouldBe true
      observe(two.replace(secondStart + "\n" + secondDone + "\n", "")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      val nested = """{"type":"group","group":{"id":5,"suiteID":0,"parentID":3,"testCount":1}}"""
      val nestedStream = two.replace(secondStart, nested + "\n" + secondStart.replace("[3]", "[3,5]"))
      observe(nestedStream).isInstanceOf[FlutterObservation.Test] shouldBe true
      observe(nestedStream.replace("[3,5]", "[5]")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(nestedStream.replace("\"parentID\":3", "\"parentID\":99")).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      val lateerror = """{"type":"error","testID":2,"error":"late"}"""
      observe(stream + lateerror + "\n").isInstanceOf[FlutterObservation.Unverified] shouldBe true
      observe(stream.replace(lines(7), lateerror + "\n" + lines(7))).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      val zero = Vector(lines.head, """{"type":"allSuites","count":0}""", lines.last).mkString("", "\n", "\n")
      observe(zero) match {
        case FlutterObservation.Test(value) =>
          value.cases shouldBe empty
          value.selectionCovered shouldBe false
        case other => fail(s"unexpected observation: $other")
      }
      val skipped = stream.replace("\"testID\":2,\"result\":\"success\",\"skipped\":false", "\"testID\":2,\"result\":\"success\",\"skipped\":true")
      observe(skipped) match {
        case FlutterObservation.Test(value) => value.skipped shouldBe 1
        case other => fail(s"unexpected observation: $other")
      }
      val failed = stream.replace("\"testID\":2,\"result\":\"success\"", "\"testID\":2,\"result\":\"failure\"")
        .replace("\"success\":true}", "\"success\":false}")
      observe(failed, 1) match {
        case FlutterObservation.Test(value) => value.failed shouldBe 1
        case other => fail(s"unexpected observation: $other")
      }
      val failedline = lines(7).replace("\"result\":\"success\"", "\"result\":\"failure\"")
      observe(failed.replace(failedline, lateerror + "\n" + failedline), 1) match {
        case FlutterObservation.Test(value) => value.successful shouldBe false
        case other => fail(s"unexpected observation: $other")
      }
    }

    "report only bounded fresh build capture" in {
      Given("a fresh invocation work area containing one generated file")
      val base = java.nio.file.Files.createDirectories(java.nio.file.Path.of("target", "flutter-output-fixtures").toAbsolutePath)
      val root = java.nio.file.Files.createTempDirectory(base, "build-")
      val area = new ProcessExecutionWorkArea(root)
      val limits = ProcessExecutionLimits(artifactBytes = Some(1024L), workAreaBytes = Some(1024L), artifactCount = Some(8L))
      val target = FlutterBuildTarget(_workspace, "local")
      val capture = ProcessExecutionCapture(Vector.empty, 0L, false)
      val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(0), capture, capture, Vector.empty, 1L, "fixture")
      try {
        When("the output is captured before and after creation")
        val missing = FlutterOutputCapture.capture(area, FlutterOperation.Build, limits)
        val dir = java.nio.file.Files.createDirectory(root.resolve(FlutterOutputCapture.BuildName))
        java.nio.file.Files.writeString(dir.resolve("index.html"), "fixture")
        val output = FlutterOutputCapture.capture(area, FlutterOperation.Build, limits)
        Then("missing output is unverified and the fresh file has its own digest")
        missing shouldBe FlutterOutput.Unavailable
        FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Build, process, output), root) match {
          case FlutterObservation.Build(value) =>
            value.files.map(_.relativePath) shouldBe Vector("index.html")
            value.files.head.size shouldBe 7L
            value.files.head.sha256 should fullyMatch regex "[0-9a-f]{64}"
          case other => fail(s"unexpected observation: $other")
        }
        FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Build,
          process.copy(termination = ProcessExecutionTermination.Exited(1)), output), root)
          .isInstanceOf[FlutterObservation.Unverified] shouldBe true
        FlutterOutputDecoder.observe(FlutterExecutionResult(target, FlutterOperation.Build,
          process.copy(termination = ProcessExecutionTermination.TimedOut), output), root)
          .isInstanceOf[FlutterObservation.Unverified] shouldBe true
        FlutterOutputCapture.capture(area, FlutterOperation.Build, limits.copy(artifactBytes = Some(1L))) shouldBe FlutterOutput.Unavailable
        java.nio.file.Files.createSymbolicLink(dir.resolve("link"), dir.resolve("index.html"))
        FlutterOutputCapture.capture(area, FlutterOperation.Build, limits) shouldBe FlutterOutput.Unavailable
        val summary = "1 issue found. (ran in 0.1s)\n".getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector
        val report = s"[info] link (${dir.resolve("link")}:1:1)".getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector
        val analysisprocess = process.copy(stdout = ProcessExecutionCapture(summary, summary.size, false))
        FlutterOutputDecoder.observe(FlutterExecutionResult(FlutterAnalyzeTarget(_workspace, "local"), FlutterOperation.Analyze,
          analysisprocess, FlutterOutput.AnalysisReport(report)), root).isInstanceOf[FlutterObservation.Unverified] shouldBe true
      } finally {
        area.close()
      }
    }
  }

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

        Given("the admitted analysis binding and retained raw process evidence")
        val ordinary = apolicy.resolveFlutterC(selected, grant).toOption.get
        val diagnostic = s"[info] fixture (${checkout.resolve("lib/main.dart")}:1:1)"
        val summary = "1 issue found. (ran in 0.1s)\n".getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector
        val empty = ProcessExecutionCapture(Vector.empty, 0L, false)
        val raw = ProcessExecutionResult(ProcessExecutionTermination.Exited(0), ProcessExecutionCapture(summary, summary.size, false),
          empty, Vector.empty, 1L, "fixture")
        When("the interpreter attributes the report through that binding")
        val attributed = FlutterExecutionAdmission.observe(ordinary, FlutterExecutionResult(FlutterAnalyzeTarget(_workspace, "local"),
          FlutterOperation.Analyze, raw, FlutterOutput.AnalysisReport(diagnostic.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)))
        Then("the raw process is unchanged and the location is workspace relative")
        attributed.processResult shouldBe raw
        attributed.observation match {
          case FlutterObservation.Analysis(value) => value.diagnostics.head.path shouldBe "lib/main.dart"
          case other => fail(s"unexpected observation: $other")
        }
        Given("an admitted SDK that becomes unavailable")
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
