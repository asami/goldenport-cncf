/**
 * @since   Dec. 11, 2026
 * @version Dec. 12, 2026
 */
package org.goldenport.cncf.processexecution

import java.nio.file.{Files, Path, Paths}
import java.nio.charset.StandardCharsets.UTF_8
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.workspace.*
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

@org.goldenport.cncf.validation.annotation.ValidationSpecification(
  declaration = classOf[org.goldenport.cncf.validation.AdmissionTestDeclaration])
final class ScalaToolExecutionSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _workspace = WorkspaceId.parseC("project").toOption.get
  private def _path(text: String): WorkspaceRelativePath = WorkspaceRelativePath.parseC(text).toOption.get
  private def _root(): Path = Files.createTempDirectory(Files.createDirectories(
    Paths.get("target", "scala-tool-spec").toAbsolutePath), "project-")
  private def _reference(root: Path): ScalaToolWorkspaceReference = {
    val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
    val files = ScalaToolWorkspaceSnapshot.inventoryC(binding).toOption.get
    new ScalaToolWorkspaceReference(ScalaToolWorkspaceTarget(_workspace, "retained-candidate"),
      ScalaToolWorkspaceSnapshot.digest(files), files.filter(_.path.endsWith(".scala")).map(f =>
        ScalaToolSourceIdentity(_path(f.path), f.sha256)), binding, files)
  }
  private def _capture(text: String): ProcessExecutionCapture = {
    val bytes = text.getBytes(UTF_8).toVector
    ProcessExecutionCapture(bytes, bytes.size.toLong, false)
  }
  private def _receipt(text: String): ProcessExecutionResult = ProcessExecutionResult(
    ProcessExecutionTermination.Exited(0), _capture(text), _capture(""), Vector.empty, 7L, "fixture")
  private def _format_json(reference: ScalaToolWorkspaceReference, status: String, text: Option[String]): Json = Json.obj(
    "schema" -> Json.fromString("cncf.scala-tool.result.v1"), "digest" -> Json.fromString(reference.digest),
    "operation" -> Json.fromString("scalafmt-preview"), "status" -> Json.fromString(status),
    "reason" -> Json.fromString("fixture"), "engineVersion" -> Json.fromString("fixture-version"),
    "project" -> Json.Null, "actions" -> Json.arr(), "rule" -> Json.Null,
    "configurationSha256" -> Json.fromString(reference.files.find(_.path == ".scalafmt.conf").get.sha256),
    "files" -> Json.arr(Json.obj("path" -> Json.fromString("Main.scala"),
      "sourceSha256" -> Json.fromString(reference.sources.head.sha256),
      "disposition" -> Json.fromString(if (text.nonEmpty) "changed" else "unchanged"),
      "proposedText" -> text.fold(Json.Null)(Json.fromString))))

  "Resolved formatter configuration" should {
    "bind exact UTF-8 bytes and ordered source preimages without changing the legacy target ABI" in {
      Given("a captured candidate and an unrelated physical checkout with equal source bytes")
      val roots = Vector(_root(), _root())
      roots.foreach(root => Files.writeString(root.resolve("Main.scala"), "object Main{val x=1}\n"))
      val reference = _reference(roots.head)
      val other = _reference(roots(1))
      val selected = Vector(_path("Main.scala"))
      val text = "# exact caller bytes\nversion = 3.8.6\nrunner.dialect = scala3\n"
      When("the resolved configuration is created and matched against its selected target")
      val configuration = ScalafmtResolvedConfiguration.createC(reference, selected, text.getBytes(UTF_8).toVector).toOption.get
      val target = ScalafmtEffectivePreviewTarget(reference, "local", selected, configuration)
      Then("the byte digest and physical snapshot selection are retained separately from file configuration")
      configuration.utf8Bytes shouldBe text.getBytes(UTF_8).toVector
      configuration.sha256 shouldBe ScalaToolWorkspaceSnapshot.sha256(configuration.utf8Bytes)
      configuration.engineVersion shouldBe "3.8.6"
      configuration.sources shouldBe reference.sources
      ScalafmtResolvedConfiguration.verifyC(target).isSuccess shouldBe true
      ScalaToolExecutionAdmission.validateC(target, ScalaToolOperation.ScalafmtEffectivePreview).isSuccess shouldBe true
      ScalaToolExecutionAdmission.validateC(target, ScalaToolOperation.ScalafmtPreview).isSuccess shouldBe false
      ScalafmtResolvedConfiguration.verifyC(target.copy(workspace = other)).isSuccess shouldBe false
      ScalafmtResolvedConfiguration.verifyC(target.copy(files = Vector.empty)).isSuccess shouldBe false
      val crossedcandidate = new ScalaToolWorkspaceReference(reference.target.copy(candidate = "another-candidate"),
        reference.digest, reference.sources, reference.binding, reference.files)
      ScalafmtResolvedConfiguration.verifyC(target.copy(workspace = crossedcandidate)).isSuccess shouldBe false
      val forged = new ScalafmtResolvedConfiguration(configuration.utf8Bytes :+ 32.toByte, configuration.sha256,
        configuration.engineVersion, configuration.sources, reference)
      ScalafmtResolvedConfiguration.verifyC(target.copy(configuration = forged)).isSuccess shouldBe false
      val legacy = ScalafmtPreviewTarget(reference, "local", selected, _path(".scalafmt.conf"))
      val ScalafmtPreviewTarget(workspace, profile, files, path) = legacy.copy()
      (workspace, profile, files, path) shouldBe ((reference, "local", selected, _path(".scalafmt.conf")))
      classOf[ScalafmtPreviewTarget].getConstructors.map(_.getParameterCount).toVector should contain(4)
      legacy.productArity shouldBe 4
      When("source changes after configuration selection")
      Files.writeString(roots.head.resolve("Main.scala"), "object Changed\n")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      ScalafmtResolvedConfiguration.createC(reference, selected, configuration.utf8Bytes).isSuccess shouldBe false
    }

    "reject unbounded or malformed text and all unresolved, ambient and include inputs" in {
      Given("one fixed candidate source and a bounded resolved-input factory")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val reference = _reference(root)
      val selected = Vector(_path("Main.scala"))
      val invalid = Vector(Vector.empty[Byte], Vector(0xc3.toByte, 0x28.toByte),
        ("version=3.8.6\n" + " " * ScalafmtResolvedConfiguration.MAXIMUM_BYTES).getBytes(UTF_8).toVector) ++
        Vector("version = ${?CNCF_FMT_UNSET}", "version=3.8.6\nmaxColumn=${?HOME}",
          "version=3.8.6\nmaxColumn=${missing}", "version=3.8.6\nx=1\nmaxColumn=${x}",
          "version=3.8.6\ninclude \"missing.conf\"", "version=3.8.6\ninclude file(\"/tmp/outside.conf\")",
          "version=3.8.6\nfileOverride { \"glob:**/Main.scala\" {version=3.8.3} }", "version=[broken")
          .map(_.getBytes(UTF_8).toVector)
      When("each invalid input is supplied without any process or writable external path")
      val outcomes = invalid.map(ScalafmtResolvedConfiguration.createC(reference, selected, _).isSuccess)
      Then("none produces a configuration capability")
      outcomes shouldBe Vector.fill(invalid.size)(false)
      ScalafmtResolvedConfiguration.createC(reference, Vector.empty, "version=3.8.6".getBytes(UTF_8).toVector).isSuccess shouldBe false
      ScalafmtResolvedConfiguration.createC(reference, selected ++ selected, "version=3.8.6".getBytes(UTF_8).toVector).isSuccess shouldBe false
      val padding = Gen.choose(0, 256).map(size => "#" + "x" * size + "\nversion=3.8.6\n")
      Test.check(Test.Parameters.default.withMinSuccessfulTests(40), Prop.forAll(padding) { text =>
        val bytes = text.getBytes(UTF_8).toVector
        ScalafmtResolvedConfiguration.createC(reference, selected, bytes).toOption.exists(value =>
          value.utf8Bytes == bytes && value.sha256 == ScalaToolWorkspaceSnapshot.sha256(bytes))
      }).passed shouldBe true
    }
  }

  "Local BSP source and classpath evidence" should {
    "keep nonexistent directory declarations separate from positive source membership" in {
      Given("a real selected source, an absent in-root source directory and a separately owned root")
      val root = _root().toRealPath()
      val source = root.resolve("src/main/scala/Main.scala")
      Files.createDirectories(source.getParent)
      Files.writeString(source, "object Main\n")
      val missing = root.resolve("src/main/scala-3")
      val outside = _root().toRealPath()
      When("BSP declares existing and absent directories using equivalent local URI spellings")
      val actual = ScalaToolLocalPaths.sourceC(root, source.getParent.toUri.toString.replace("file:///", "file:/"), directory = true)
      val absent = ScalaToolLocalPaths.sourceC(root, missing.toUri.toString, directory = true)
      Then("only the existing directory supplies membership evidence and a missing file still refuses")
      actual.toOption.get shouldBe Some(source.getParent)
      actual.toOption.get.exists(source.startsWith(_)) shouldBe true
      absent.toOption.get shouldBe None
      ScalaToolLocalPaths.sourceC(root, missing.toUri.toString, directory = false).isSuccess shouldBe false
      ScalaToolLocalPaths.sourceC(root, outside.resolve("absent").toUri.toString, directory = true).isSuccess shouldBe false
      When("an existing ancestor is a link or an entry is foreign, relative or malformed")
      Files.createSymbolicLink(root.resolve("linked"), outside)
      val rejected = Vector(root.resolve("linked/absent").toUri.toString, "file:relative", "https://example.invalid/source",
        "file://foreign-host" + missing.toString, missing.toUri.toString + "?query=1", missing.toUri.toString + "#fragment",
        "file:///bad%zz", root.toUri.toString + "src/../absent")
      Then("none can supply source membership even as an absent directory declaration")
      rejected.foreach(uri => ScalaToolLocalPaths.sourceC(root, uri, directory = true).isSuccess shouldBe false)
    }

    "convert observed local classpath URIs into unambiguous CLI paths without a workspace-only restriction" in {
      Given("an actual dependency outside the source root with a space in its filename")
      val dependency = _root().toRealPath().resolve("dependency with space.jar")
      Files.write(dependency, Vector[Byte](1, 2, 3).toArray)
      When("the authenticated BSP classpath contains a local URI or absolute filesystem spelling")
      val inputs = Vector(dependency.toUri.toString, dependency.toString)
      Then("the CLI receives the actual local path rather than a file URI joined with path separators")
      inputs.foreach(value => ScalaToolLocalPaths.classpathC(value).toOption.get shouldBe dependency)
      val rejected = Vector("relative.jar", "https://example.invalid/dependency.jar", "file://foreign-host" + dependency.toString,
        dependency.toUri.toString + "#fragment", dependency.toUri.toString + "?query=1", "file:relative.jar", "file:///bad%zz",
        dependency.toString + java.io.File.pathSeparator + dependency.toString)
      rejected.foreach(value => ScalaToolLocalPaths.classpathC(value).isSuccess shouldBe false)
    }
  }

  "BSP discovery intent" should {
    "require a captured Scala source and keep discovery separate from each preview and write intent" in {
      Given("a captured candidate with one Scala source and its build input")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      Files.writeString(root.resolve("build.sbt"), "scalaVersion := \"3.3.8\"\n")
      val reference = _reference(root)
      val target = ScalaToolBspDiscoveryTarget(reference, "local", _path("Main.scala"))
      When("the read-only intent is validated without a display name")
      ScalaToolExecutionAdmission.validateC(target, ScalaToolOperation.BspTargetDiscovery).isSuccess shouldBe true
      Then("a source outside the snapshot, a build file or a substituted operation cannot authorize discovery")
      Vector("Other.scala", "build.sbt").foreach { file =>
        ScalaToolExecutionAdmission.validateC(target.copy(source = _path(file)), ScalaToolOperation.BspTargetDiscovery).isSuccess shouldBe false
      }
      ScalaToolOperation.values.filterNot(_ == ScalaToolOperation.BspTargetDiscovery).foreach { operation =>
        ScalaToolExecutionAdmission.validateC(target, operation).isSuccess shouldBe false
      }
      ScalaToolOperation.BspTargetDiscovery.isApplication shouldBe false
      ScalaToolOperation.BspTargetDiscovery.usesDirectWorkspace shouldBe true
    }
  }

  "Scala tool workspace snapshots" should {
    "prune generated directories, preserve configuration and reject source drift and symlinks" in {
      Given("a project with source, build configuration and generated output")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      Files.writeString(root.resolve("build.sbt"), "scalaVersion := \"3.3.8\"\n")
      Files.createDirectories(root.resolve("target/nested"))
      Files.createSymbolicLink(root.resolve("target/nested/ignored-link"), root.resolve("Main.scala"))
      When("an immutable workspace selection is captured")
      val reference = _reference(root)
      Then("generated paths are not traversed or used as source inputs")
      reference.sources.map(_.path.value) shouldBe Vector("Main.scala")
      reference.files.map(_.path) shouldBe Vector("Main.scala", "build.sbt")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      When("a source changes and later becomes a link")
      Files.writeString(root.resolve("Main.scala"), "object Changed\n")
      Then("the held selection refuses the new source")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      Files.delete(root.resolve("Main.scala"))
      Files.createSymbolicLink(root.resolve("Main.scala"), root.resolve("build.sbt"))
      ScalaToolWorkspaceSnapshot.inventoryC(reference.binding).isSuccess shouldBe false
    }

    "reject replacement roots and oversized individual inputs without loading their bytes" in {
      Given("a bounded snapshot and a regular project input")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val reference = _reference(root)
      When("the configured root is replaced by a different physical directory")
      val moved = root.resolveSibling(root.getFileName.toString + "-old")
      Files.move(root, moved)
      Files.createDirectory(root)
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      Then("identical source bytes cannot substitute for the admitted physical directory")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      ScalaToolWorkspaceSnapshot.readBoundedC(binding, _path("Main.scala"), 1L).isSuccess shouldBe false
    }
  }

  "Current Metals diagnostic identity" should {
    "collapse only completely identical entries within the same selected publication" in {
      Given("the observed sbt diagnostic repeated twice and distinct diagnostic variants")
      val selected = io.circe.parser.parse("""{"range":{"start":{"line":0,"character":33},"end":{"line":0,"character":39}},"message":"Not found: Future"}""").toOption.get
      val observed = selected.mapObject(_.add("severity", Json.fromInt(1)).add("code", Json.fromString("6"))
        .add("source", Json.fromString("sbt")).add("relatedInformation", Json.arr()))
      val different = observed.mapObject(_.add("code", Json.fromString("other")))
      When("complete JSON-equal entries are compared after the publication URI/version check")
      val repeated = ScalaToolApplication.matchingDiagnostics(Vector(observed, observed), selected)
      Then("one observation remains, while a distinct complete diagnostic remains ambiguous")
      repeated shouldBe Vector(observed)
      ScalaToolApplication.matchingDiagnostics(Vector(observed, different, observed), selected) shouldBe Vector(observed, different)
      ScalaToolApplication.matchingDiagnostics(Vector(different), observed) shouldBe empty
      ScalaToolApplication.matchingDiagnostics(Vector.empty, selected) shouldBe empty
    }
  }

  "Scala tool output admission" should {
    "retain actual nonempty previews and refuse crossed, duplicated, truncated and changed evidence" in {
      Given("one source and its effective formatter configuration")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main{val n=1}\n")
      Files.writeString(root.resolve(".scalafmt.conf"), "version = 3.8.6\n")
      val reference = _reference(root)
      val target = ScalafmtPreviewTarget(reference, "local", Vector(_path("Main.scala")), _path(".scalafmt.conf"))
      val json = _format_json(reference, "proposed", Some("object Main { val n = 1 }\n"))
      val text = json.noSpaces + "\n"
      def _observe_(result: ProcessExecutionResult, unchanged: Boolean = true): ScalaToolObservation =
        ScalaToolWire.observe(target, ScalaToolOperation.ScalafmtPreview, result, None, unchanged)
      When("a complete bounded result is observed")
      val observed = _observe_(_receipt(text))
      Then("the actual proposed source is retained separately from the process receipt")
      observed.disposition shouldBe ScalaToolDisposition.Proposed
      observed.files.head.proposedText shouldBe Some("object Main { val n = 1 }\n")
      val invalid = Vector(text + text, text.stripSuffix("\n"), text.replace(reference.digest, "0" * 64),
        text.replace("Main.scala", "Other.scala"), text.replace("\"proposedText\":", "\"proposedText\":null,\"proposedText\":"))
      invalid.foreach(value => _observe_(_receipt(value)).disposition shouldBe ScalaToolDisposition.Unverified)
      _observe_(_receipt(text).copy(stdout = _capture(text).copy(truncated = true))).disposition shouldBe ScalaToolDisposition.Unverified
      Vector(ProcessExecutionTermination.Exited(1), ProcessExecutionTermination.NotStarted,
        ProcessExecutionTermination.LaunchFailed, ProcessExecutionTermination.TimedOut, ProcessExecutionTermination.Cancelled,
        ProcessExecutionTermination.TerminationUnconfirmed).foreach { termination =>
        val receipt = _receipt(text).copy(termination = termination)
        _observe_(receipt).disposition shouldBe ScalaToolDisposition.Unverified
        receipt.termination shouldBe termination
      }
      _observe_(_receipt(text), false).disposition shouldBe ScalaToolDisposition.Unverified
      Files.readString(root.resolve("Main.scala")) shouldBe "object Main{val n=1}\n"
    }

    "keep every foreign candidate digest unverified" in {
      Given("a candidate-bound formatter result")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      Files.writeString(root.resolve(".scalafmt.conf"), "version = 3.8.6\n")
      val reference = _reference(root)
      val target = ScalafmtPreviewTarget(reference, "local", Vector(_path("Main.scala")), _path(".scalafmt.conf"))
      val json = _format_json(reference, "empty", None)
      When("arbitrary other digests are presented")
      val property = Prop.forAll(Gen.listOfN(64, Gen.oneOf('0', '1', 'a', 'f')).map(_.mkString).suchThat(_ != reference.digest)) { digest =>
        val crossed = json.mapObject(_.add("digest", Json.fromString(digest)))
        ScalaToolWire.observe(target, ScalaToolOperation.ScalafmtPreview, _receipt(crossed.noSpaces + "\n"), None, true)
          .disposition == ScalaToolDisposition.Unverified
      }
      Then("none of them is interpreted as this candidate's result")
      Test.check(Test.Parameters.default.withMinSuccessfulTests(40), property).passed shouldBe true
    }
  }

  "Observed worktree effects" should {
    "retain original bytes and a unified delta and reject every different concurrent postimage" in {
      Given("an explicit formatter write intent and its immutable source preimage")
      val root = _root()
      val path = _path("Main.scala")
      val original = "object Main{val n=1}\n"
      val formatted = "object Main { val n = 1 }\n"
      Files.writeString(root.resolve(path.value), original)
      Files.writeString(root.resolve(".scalafmt.conf"), "version = 3.8.6\n")
      val reference = _reference(root)
      val target = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
      When("the runtime observes the actual changed bytes")
      Files.writeString(root.resolve(path.value), formatted)
      val receipt = ScalaToolEffects.observe(target, ScalaToolOperation.ScalafmtApply)
      Then("the receipt is recoverable and explicitly restores the matching postimage")
      receipt.complete shouldBe true
      receipt.changes.head.originalBytes shouldBe Some(original.getBytes(UTF_8).toVector)
      receipt.changes.head.appliedDiff should include("@@ -1,1 +1,1 @@")
      ScalaToolEffects.restoreBoundC(receipt).toOption.get.disposition shouldBe ScalaToolRestorationDisposition.Restored
      Files.readString(root.resolve(path.value)) shouldBe original
      When("an interrupted tool deletes the selected file")
      val fresh = _reference(root)
      val deleteintent = ScalaToolApplyTarget(ScalafmtPreviewTarget(fresh, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
      Files.delete(root.resolve(path.value))
      val deleted = ScalaToolEffects.observe(deleteintent, ScalaToolOperation.ScalafmtApply)
      deleted.changes.head.postSha256 shouldBe None
      ScalaToolEffects.restoreBoundC(deleted).toOption.get.disposition shouldBe ScalaToolRestorationDisposition.Restored
      Files.readString(root.resolve(path.value)) shouldBe original
      When("arbitrary later source edits precede another restore request")
      val property = Prop.forAll(Gen.alphaNumStr.suchThat(_ != formatted)) { current =>
        Files.writeString(root.resolve(path.value), current)
        val result = ScalaToolEffects.restoreBoundC(receipt).toOption.get
        result.disposition == ScalaToolRestorationDisposition.Conflict && Files.readString(root.resolve(path.value)) == current
      }
      Then("no mismatching postimage is overwritten")
      Test.check(Test.Parameters.default.withMinSuccessfulTests(40), property).passed shouldBe true
    }

    "retain observable modifications and deletion when an unrelated entry prevents full inventory" in {
      Given("two admitted sources, a build file and their recoverable preimages")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Before\n")
      Files.writeString(root.resolve("Deleted.scala"), "object Deleted\n")
      Files.writeString(root.resolve("build.sbt"), "original build\n")
      Files.writeString(root.resolve(".scalafmt.conf"), "version = 3.8.6\n")
      val reference = _reference(root)
      val paths = Vector(_path("Main.scala"), _path("Deleted.scala"))
      val target = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", paths, _path(".scalafmt.conf")), paths)
      When("a tool changes one source, deletes another and leaves an unreadable linked build entry")
      Files.writeString(root.resolve("Main.scala"), "object After\n")
      Files.delete(root.resolve("Deleted.scala"))
      Files.delete(root.resolve("build.sbt"))
      Files.createSymbolicLink(root.resolve("build.sbt"), root.resolve("Main.scala"))
      val receipt = ScalaToolEffects.observe(target, ScalaToolOperation.ScalafmtApply)
      Then("known effects retain actual bounded unified deltas and unknown post-state is distinct from absence")
      receipt.complete shouldBe false
      receipt.changes.map(_.path.value).toSet shouldBe Set("Main.scala", "Deleted.scala")
      val changed = receipt.changes.find(_.path.value == "Main.scala").get
      changed.originalBytes shouldBe Some("object Before\n".getBytes(UTF_8).toVector)
      changed.appliedDiff should include("-object Before\n+object After\n")
      changed.postSha256 shouldBe Some(ScalaToolWorkspaceSnapshot.sha256("object After\n".getBytes(UTF_8).toVector))
      val deleted = receipt.changes.find(_.path.value == "Deleted.scala").get
      deleted.originalBytes shouldBe Some("object Deleted\n".getBytes(UTF_8).toVector)
      deleted.postSha256 shouldBe None
      deleted.appliedDiff should include("--- a/Deleted.scala\n+++ /dev/null\n")
      deleted.appliedDiff should include("@@ -1,1 +0,0 @@\n-object Deleted\n")
      receipt.unobservedFiles.map(_.path.value) shouldBe Vector("build.sbt")
      receipt.unobservedFiles.head.originalBytes shouldBe "original build\n".getBytes(UTF_8).toVector
      ScalaToolEffects.restoreBoundC(receipt).toOption.get.disposition shouldBe ScalaToolRestorationDisposition.Uncertain
      Files.notExists(root.resolve("Deleted.scala")) shouldBe true
      Files.isSymbolicLink(root.resolve("build.sbt")) shouldBe true
    }

    "retain out-of-scope partial effects as uncertain and refuse restoration" in {
      Given("a selected Scala file and an independently owned build file")
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      Files.writeString(root.resolve("build.sbt"), "original\n")
      Files.writeString(root.resolve(".scalafmt.conf"), "version = 3.8.6\n")
      val reference = _reference(root)
      val target = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(_path("Main.scala")), _path(".scalafmt.conf")), Vector(_path("Main.scala")))
      When("a tool failure leaves both admitted and unadmitted effects")
      Files.writeString(root.resolve("Main.scala"), "object Partial\n")
      Files.writeString(root.resolve("build.sbt"), "concurrent\n")
      val receipt = ScalaToolEffects.observe(target, ScalaToolOperation.ScalafmtApply)
      Then("every observed delta is retained and no automatic rollback is attempted")
      receipt.complete shouldBe false
      receipt.changes.map(_.path.value).toSet shouldBe Set("Main.scala", "build.sbt")
      ScalaToolEffects.restoreBoundC(receipt).toOption.get.disposition shouldBe ScalaToolRestorationDisposition.Uncertain
      Files.readString(root.resolve("build.sbt")) shouldBe "concurrent\n"
    }
  }

}
