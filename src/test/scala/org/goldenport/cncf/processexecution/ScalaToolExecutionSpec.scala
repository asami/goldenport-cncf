/**
 * @since   Dec. 11, 2026
 * @version Dec. 11, 2026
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
}
