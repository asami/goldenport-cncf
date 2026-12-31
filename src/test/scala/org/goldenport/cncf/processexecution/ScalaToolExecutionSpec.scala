/**
 * @since   Dec. 11, 2026
 * @version Dec. 31, 2026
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
  private def _scopedReference(root: Path): ScalaToolWorkspaceReference = {
    val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
    val scope = ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get
    val files = scope.entries.flatMap(e => e.contentSha256.map(h => ScalaToolSnapshotFile(e.path, Vector.empty, h)))
    new ScalaToolWorkspaceReference(ScalaToolWorkspaceTarget(_workspace, "retained-candidate"), scope.digest,
      files.filter(_.path.endsWith(".scala")).map(f => ScalaToolSourceIdentity(_path(f.path), f.sha256)), binding, files, Some(scope))
  }
  private def _index(root: Path, paths: Vector[String]): Unit = {
    val git = Files.createDirectories(root.resolve(".git"))
    val out = new java.io.ByteArrayOutputStream
    val data = new java.io.DataOutputStream(out)
    data.writeInt(0x44495243); data.writeInt(2); data.writeInt(paths.size)
    paths.sorted.foreach { path =>
      val bytes = path.getBytes(UTF_8)
      data.write(new Array[Byte](60)); data.writeShort(math.min(bytes.length, 4095)); data.write(bytes); data.writeByte(0)
      val size = 62 + bytes.length + 1
      data.write(new Array[Byte]((8 - size % 8) % 8))
    }
    data.flush()
    val body = out.toByteArray
    Files.write(git.resolve("index"), body ++ java.security.MessageDigest.getInstance("SHA-1").digest(body))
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

  "Compiler-evidenced sbt BSP selection" should {
    "identify the same build, project, source set and ordered classpath" in {
      Given("an admitted failed Test compiler configuration with external source directories")
      val root = _root().toRealPath()
      val module = Files.createDirectories(root.resolve("modules/app"))
      val classes = Files.createDirectories(module.resolve("target/test-classes"))
      val first = Files.writeString(root.resolve("first.jar"), "first")
      val second = Files.writeString(root.resolve("second.jar"), "second")
      val configuration = SbtCompilerConfiguration("capture", root.toUri.toString, "app", module.toString,
        "test", "3.3.8", Vector("-deprecation"),
        Vector(first, second).map(SbtCompilerCapture.fileIdentity), Vector.empty, classes.toString)
      val base = module.toUri.toString
      val target = root.toUri.toString + "#app/"
      When("the BSP metadata and compiler options are corroborated without a sources task")
      Then("a crossed configuration, module, project, classpath or output directory is rejected")
      ScalaToolLocalPaths.sbtTargetMatches(root, target + "Test", base, true, configuration) shouldBe true
      ScalaToolLocalPaths.sbtTargetMatches(root, target + "Compile", base, false, configuration) shouldBe false
      ScalaToolLocalPaths.sbtTargetMatches(root, target + "Test", root.toUri.toString, true, configuration) shouldBe false
      ScalaToolLocalPaths.sbtTargetMatches(root, root.toUri.toString + "#other/Test", base, true, configuration) shouldBe false
      val cp = Vector(first, second).map(_.toUri.toString)
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, configuration, cp, classes.toUri.toString) shouldBe true
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, configuration, cp.reverse, classes.toUri.toString) shouldBe false
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, configuration, cp, base) shouldBe false
      val ownuri = classes.toUri.toString
      val ownfile = SbtCompilerCapture.fileIdentity(classes)
      val warm = configuration.copy(classpath = ownfile +: configuration.classpath)
      val duplicate = warm.copy(classpath = ownfile +: warm.classpath)
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, configuration, ownuri +: cp, ownuri) shouldBe true
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, warm, cp, ownuri) shouldBe true
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, warm, cp :+ ownuri, ownuri) shouldBe true
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, warm, cp.reverse :+ ownuri, ownuri) shouldBe false
      ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, duplicate, Vector(ownuri, ownuri) ++ cp, ownuri) shouldBe false
    }
  }

  "Scoped project observation" should {
    "keep tracked and explicitly declared inputs inside BSP output" in {
      val root = _root()
      val bsp = Files.createDirectories(root.resolve(".bsp"))
      val declared = Files.createDirectory(bsp.resolve("declared"))
      val input = Files.writeString(declared.resolve("input.asset"), "original")
      val tracked = Files.writeString(bsp.resolve("checked-in.json"), "{}")
      val generated = Files.writeString(bsp.resolve("sbt.json"), "{}")
      _index(root, Vector(".bsp/checked-in.json"))
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val original = ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(binding).toOption.get
      val scope = SbtCompilerOutputScope(original.digest, Vector.empty, Vector(".bsp/declared"),
        ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(original).toOption.get)
      val before = ScalaToolWorkspaceSnapshot.projectOutputScopeC(original, scope).toOption.get
      def current = ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).toOption.get
      Files.writeString(generated, "{ \"generated\": true }")
      current.digest shouldBe before.digest
      Files.writeString(input, "changed resource")
      current.digest should not be before.digest
      val beforeTracked = current.digest
      Files.writeString(tracked, "{ \"tracked\": true }")
      current.digest should not be beforeTracked
    }

    "ignore generated BSP directory churn while detecting changed inputs and outside effects" in {
      val root = _root()
      val source = root.resolve("Main.scala")
      val bsp = Files.createDirectories(root.resolve(".bsp")).resolve("sbt.json")
      Files.writeString(source, "object Main\n")
      Files.writeString(bsp, "{\"name\":\"sbt\"}\n")
      Files.writeString(root.resolve("other.txt"), "before\n")
      val reference = _scopedReference(root)
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val legacy = ScalaToolWorkspaceSnapshot.scopedObservationV7C(binding).toOption.get.digest
      val path = _path("Main.scala")
      val original = ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).toOption.get
      val before = ScalaToolSnapshotFile(path.value, original, ScalaToolWorkspaceSnapshot.sha256(original))
      val intent = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
      val replacement = Files.createTempFile(root, "replacement", ".tmp")
      Files.write(replacement, Files.readAllBytes(bsp))
      Files.move(replacement, bsp, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe true
      Files.writeString(bsp, "{ \"name\": \"sbt\" }\n")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      ScalaToolWorkspaceSnapshot.scopedObservationV7C(binding).toOption.get.digest should not be legacy
      ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe true
      Files.delete(bsp)
      Files.delete(bsp.getParent)
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      Files.createSymbolicLink(bsp.getParent, root.resolve("other.txt"))
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      Files.delete(bsp.getParent)
      Files.writeString(root.resolve("other.txt"), "outside\n")
      ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe false
      Files.delete(source)
      Files.createSymbolicLink(source, bsp)
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
    }

    "keep exact selected preimages and report an outside effect as incomplete" in {
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      Files.writeString(root.resolve("other.txt"), "before\n")
      val reference = _scopedReference(root)
      val path = _path("Main.scala")
      val original = ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).toOption.get
      val before = ScalaToolSnapshotFile(path.value, original, ScalaToolWorkspaceSnapshot.sha256(original))
      val intent = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
      Files.writeString(root.resolve("Main.scala"), "object Changed\n")
      val receipt = ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before))
      receipt.complete shouldBe true
      receipt.changes.head.originalBytes shouldBe Some(original)
      ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).isSuccess shouldBe false
      Files.writeString(root.resolve("other.txt"), "outside\n")
      ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe false
    }

    "observe ordinary names outside exact generated directories and reject outside edits" in {
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val other = Files.createDirectories(root.resolve("src/main/scala/target")).resolve("Other.scala")
      Files.writeString(other, "object Other\n")
      val ordinary = Files.createDirectories(root.resolve("src/main/scala/.metals"))
      Files.writeString(ordinary.resolve("ordinary"), "before\n")
      Files.writeString(root.resolve("src/main/scala/.bloop"), "file before\n")
      Vector("target", "project/target", "project/project/target", ".metals", ".bloop", ".scala-build")
        .foreach(p => Files.writeString(Files.createDirectories(root.resolve(p)).resolve("generated"), "before\n"))
      val trackedOutput = root.resolve("target/Tracked.scala")
      Files.writeString(trackedOutput, "object Tracked\n")
      val reference = _scopedReference(root)
      val path = _path("Main.scala")
      val original = ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).toOption.get
      val before = ScalaToolSnapshotFile(path.value, original, ScalaToolWorkspaceSnapshot.sha256(original))
      val intent = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
      Vector("target", "project/target", "project/project/target", ".metals", ".bloop", ".scala-build")
        .foreach(p => Files.writeString(root.resolve(p).resolve("generated"), "after\n"))
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe true
      Files.writeString(trackedOutput, "object TrackedChanged\n")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe false
      val outputChanged = _scopedReference(root)
      Files.writeString(other, "object Changed\n")
      ScalaToolWorkspaceSnapshot.verifyC(outputChanged).isSuccess shouldBe false
      val next = _scopedReference(root)
      Files.writeString(root.resolve("src/main/scala/.bloop"), "file after\n")
      ScalaToolWorkspaceSnapshot.verifyC(next).isSuccess shouldBe false
      val nextAgain = _scopedReference(root)
      Files.writeString(ordinary.resolve("ordinary"), "after\n")
      ScalaToolWorkspaceSnapshot.verifyC(nextAgain).isSuccess shouldBe false
    }

    "project nested sbt Metals output only through current compiler evidence and retain explicit resources" in {
      val root = _root()
      val project = Files.createDirectories(root.resolve("project/project"))
      Files.writeString(root.resolve("project/metals.sbt"), "// root plugin\n")
      Files.writeString(project.resolve("metals.sbt"), "// meta-build plugin\n")
      _index(root, Vector.empty)
      val workspace = WorkspaceBinding.createC(_workspace, root).toOption.get
      val original = ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(workspace).toOption.get
      val output = "project/project/project/target"
      val protectedPath = output + "/declared"
      val scope = SbtCompilerOutputScope(original.digest, Vector(output), Vector(protectedPath),
        ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(original).toOption.get)
      val priorDigest = SbtCompilerCapture.observationDigestC(workspace, "scope-v8:recorded").toOption.get
      val projected = ScalaToolWorkspaceSnapshot.projectOutputScopeC(original, scope, metalsMetaBuild = true).toOption.get
      val generated = Files.createDirectories(root.resolve(output))
      Files.writeString(generated.resolve("cache"), "generated\n")
      def current = ScalaToolWorkspaceSnapshot.outputObservationC(workspace, scope, metalsMetaBuild = true).toOption.get
      current.digest shouldBe projected.digest
      SbtCompilerCapture.observationDigestC(workspace, "scope-v8:recorded").toOption.get should not be priorDigest

      val resource = Files.createDirectories(root.resolve(protectedPath)).resolve("resource.asset")
      Files.writeString(resource, "input\n")
      val declared = current
      declared.entries.exists(_.path == protectedPath + "/resource.asset") shouldBe true
      Files.writeString(generated.resolve("cache"), "changed cache only\n")
      current.digest shouldBe declared.digest
      Files.writeString(resource, "changed explicit input\n")
      current.digest should not be declared.digest
      val changedResource = current
      Files.writeString(project.resolve("metals.sbt"), "// user replacement\n")
      current.digest should not be changedResource.digest
    }

    "exclude untracked module outputs while guarding real inputs and legacy observations" in {
      val root = _root()
      val app = Files.createDirectories(root.resolve("app/src/main/scala")).resolve("Main.scala")
      val nested = Files.createDirectories(root.resolve("group/model/src/main/scala")).resolve("Model.scala")
      Files.writeString(app, "object Main\n")
      Files.writeString(nested, "object Model\n")
      val output = Files.createDirectories(root.resolve("app/target/cache"))
      val nestedOutput = Files.createDirectories(root.resolve("group/model/target/cache"))
      val first = Files.writeString(output.resolve("arbitrary"), "before")
      val second = Files.writeString(nestedOutput.resolve("arbitrary"), "before")
      val tracked = Files.writeString(output.resolve("tracked.bin"), "tracked")
      _index(root, Vector("app/src/main/scala/Main.scala", "group/model/src/main/scala/Model.scala", "app/target/cache/tracked.bin"))
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val old = ScalaToolWorkspaceSnapshot.scopedObservationV6C(binding).toOption.get.digest
      val reference = _scopedReference(root)
      Files.writeString(first, "different bytes")
      Files.delete(second)
      Files.writeString(nestedOutput.resolve("new"), "new")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      val historical = ScalaToolWorkspaceSnapshot.scopedObservationV6C(binding).toOption.get.digest
      historical should not be old
      val current = ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get.digest
      SbtCompilerCapture.observationDigestC(binding, "scope-v8:invocation").toOption.get shouldBe current
      SbtCompilerCapture.observationDigestC(binding, "scope-v7:invocation").toOption.get shouldBe
        ScalaToolWorkspaceSnapshot.scopedObservationV7C(binding).toOption.get.digest
      SbtCompilerCapture.observationDigestC(binding, "scope-v6:invocation").toOption.get shouldBe historical
      current should not be historical
      Vector("scope-v2:", "scope-v3:", "scope-v4:", "scope-v5:", "scope-v6:", "scope-v7:", "scope-v8:").foreach { prefix =>
        SbtCompilerCapture.observationDigestC(binding, prefix).isSuccess shouldBe false
      }
      SbtCompilerCapture.observationDigestC(binding, "legacy-invocation").toOption.get shouldBe
        ScalaToolWorkspaceSnapshot.digest(ScalaToolWorkspaceSnapshot.inventoryC(binding).toOption.get)
      Files.writeString(tracked, "changed")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      val generatedSource = Files.writeString(output.resolve("Generated.scala"), "object Generated")
      val sourceRef = _scopedReference(root)
      Files.writeString(generatedSource, "object Changed")
      ScalaToolWorkspaceSnapshot.verifyC(sourceRef).isSuccess shouldBe false
      val config = Files.writeString(output.resolve("build.sbt"), "name := \"x\"")
      val configRef = _scopedReference(root)
      Files.writeString(config, "name := \"y\"")
      ScalaToolWorkspaceSnapshot.verifyC(configRef).isSuccess shouldBe false
      val appConfig = Files.writeString(output.resolve("application.conf"), "setting = 1")
      val appConfigRef = _scopedReference(root)
      Files.writeString(appConfig, "setting = 2")
      ScalaToolWorkspaceSnapshot.verifyC(appConfigRef).isSuccess shouldBe false
      val linkRef = _scopedReference(root)
      Files.createSymbolicLink(output.resolve("linked"), app)
      ScalaToolWorkspaceSnapshot.verifyC(linkRef).isSuccess shouldBe false
    }

    "project only the proved outputs of a module whose sources live outside its base" in {
      Given("an indexed project, a nested module with external sources, and its resolved sbt output scope")
      val root = _root()
      val module = "modules/consumer-input"
      val output = s"$module/target"
      val resources = s"$output/resources"
      val source = "fixtures/input/Sample.scala"
      val build = Files.writeString(root.resolve("build.sbt"), "lazy val nested = project.in(file(\"modules/consumer-input\"))")
      Files.createDirectories(root.resolve(source).getParent)
      Files.writeString(root.resolve(source), "object Sample")
      Files.createDirectories(root.resolve(module))
      Files.createDirectories(root.resolve(resources))
      val tracked = Files.writeString(root.resolve(s"$output/tracked.bin"), "tracked input")
      val generatedSource = Files.writeString(root.resolve(s"$output/Generated.scala"), "object Generated")
      val generatedConfig = Files.writeString(Files.createDirectories(root.resolve("target/sbt-cozy"))
        .resolve("generation-state.properties"), "state=first")
      val resource = Files.writeString(root.resolve(s"$resources/input.data"), "resolved resource")
      _index(root, Vector("build.sbt", source, s"$output/tracked.bin"))
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val before = ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get
      val encoded = ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(before).toOption.get
      val scope = SbtCompilerOutputScope(before.digest, Vector(output), Vector(resources), encoded)
      val projection = ScalaToolWorkspaceSnapshot.projectOutputScopeC(before, scope).toOption.get
      When("the same sbt output acquires, replaces and removes a cache with no corresponding source change")
      val cache = Files.createDirectories(root.resolve(s"$output/scala-3.3.8/update/update_cache_3")).resolve("inputs")
      def currentDigest(): String =
        ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).toOption.get.digest
      Files.writeString(cache, "cache")
      val created = currentDigest()
      Files.writeString(cache, "new cache content")
      val replaced = currentDigest()
      Files.delete(cache)
      val removed = currentDigest()
      Then("the proved candidate stays stable and unproved or protected inputs remain guarded")
      ScalaToolWorkspaceSnapshot.decodeOutputBaselineC(encoded).toOption shouldBe Some(before)
      ScalaToolWorkspaceSnapshot.decodeOutputBaselineC(" " + encoded).isSuccess shouldBe false
      ScalaToolWorkspaceSnapshot.newCompilerOutputDirectories(before, Vector(output, "project/target", "target")) shouldBe Vector(output)
      Vector(created, replaced, removed).distinct shouldBe Vector(projection.digest)
      ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get.digest should not be before.digest
      Vector(tracked, generatedSource, generatedConfig, resource, root.resolve(source), build).foreach { input =>
        val prior = currentDigest()
        Files.writeString(input, "different input bytes")
        currentDigest() should not be prior
      }
      val priorToLink = currentDigest()
      val linked = Files.createSymbolicLink(root.resolve(s"$output/linked"), root.resolve(source))
      currentDigest() should not be priorToLink
      Files.delete(linked)
      val boundary = Files.createDirectories(root.resolve(s"$output/foreign/.git"))
      val fresh = ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).toOption.get
      fresh.entries.find(_.path == s"$output/foreign").map(_.kind) shouldBe Some("git-boundary")
      Files.delete(boundary)
    }

    "refuse linked output roots and unavailable Git membership before projection" in {
      Given("an admitted module with an initially absent output directory and a readable Git index")
      val root = _root()
      val module = Files.createDirectories(root.resolve("modules/consumer-input"))
      val outside = _root()
      _index(root, Vector.empty)
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val before = ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get
      val scope = SbtCompilerOutputScope(before.digest, Vector("modules/consumer-input/target"), Vector.empty,
        ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(before).toOption.get)
      When("a new symbolic link occupies the resolved output path")
      Files.createSymbolicLink(module.resolve("target"), outside)
      Then("the effect can no longer use that scope")
      ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).isSuccess shouldBe false
      Files.delete(module.resolve("target"))
      When("the Git index becomes unreadable")
      Files.delete(root.resolve(".git/index"))
      Then("untracked status cannot authorize any exclusion")
      ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).isSuccess shouldBe false
    }

    "refuse a new scope that would enclose an older excluded output with mixed-case module names" in {
      Given("an indexed nested sbt module with a v7 output inside a newly proposed mixed-case outer output")
      val root = _root()
      val outer = "Modules/Consumer-Input/target"
      val nested = s"$outer/Embedded"
      val source = s"$nested/src/main/scala/Sample.scala"
      Files.createDirectories(root.resolve(source).getParent)
      Files.writeString(root.resolve(source), "object Sample")
      val omitted = Files.createDirectories(root.resolve(s"$nested/target")).resolve("cache")
      Files.writeString(omitted, "old unobserved output")
      _index(root, Vector(source))
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val before = ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get
      val scope = SbtCompilerOutputScope(before.digest, Vector(outer), Vector(s"$nested/target"),
        ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(before).toOption.get)
      When("the saved v7 observation is projected under the enclosing claim")
      val candidates = ScalaToolWorkspaceSnapshot.newCompilerOutputDirectories(before, Vector(outer))
      val projected = ScalaToolWorkspaceSnapshot.projectOutputScopeC(before, scope)
      Then("the new claim cannot treat data omitted by the saved observation as guarded")
      before.entries.exists(_.path == s"$nested/target/cache") shouldBe false
      candidates shouldBe empty
      projected.isSuccess shouldBe false
    }

    "keep the candidate stable when a cold sbt invocation creates only cache paths beside absent managed inputs" in {
      Given("an admitted module with no output yet and configured managed source and resource directories")
      val root = _root()
      val module = "modules/consumer-input"
      Files.createDirectories(root.resolve(module))
      _index(root, Vector.empty)
      val output = s"$module/target"
      val scopedversion = s"$output/scala-3.3.8"
      val sources = s"$scopedversion/src_managed/main"
      val resources = s"$scopedversion/resource_managed/main"
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val before = ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get
      val scope = SbtCompilerOutputScope(before.digest, Vector(output), Vector(resources, sources),
        ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(before).toOption.get)
      val projected = ScalaToolWorkspaceSnapshot.projectOutputScopeC(before, scope).toOption.get
      When("the sbt cache creates the ancestors shared by the still absent managed directories")
      val cache = Files.createDirectories(root.resolve(s"$scopedversion/update/update_cache_3"))
      Files.writeString(cache.resolve("inputs"), "first cache")
      val after = ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).toOption.get
      Then("the cache and newly created output ancestors leave the projected candidate unchanged")
      after.digest shouldBe projected.digest
      after.entries.exists(_.path == output) shouldBe false
      When("a file appears in a protected managed resource directory")
      val resource = Files.createDirectories(root.resolve(resources)).resolve("generated.asset")
      Files.writeString(resource, "effective resource")
      val guarded = ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope).toOption.get
      Then("the projection retains the file and its output ancestors")
      guarded.digest should not be projected.digest
      guarded.entries.map(_.path) should contain allOf (s"$resources/generated.asset", output, scopedversion)
    }

    "guard tracked generated-root inputs and stop at nested Git boundaries" in {
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val output = Files.createDirectories(root.resolve("target"))
      val config = Files.writeString(output.resolve("application.conf"), "original\n")
      val generated = Files.writeString(output.resolve("generated.bin"), "first\n")
      val nested = Files.createDirectories(output.resolve("nested"))
      Files.createDirectory(nested.resolve(".git"))
      Files.writeString(nested.resolve("Nested.scala"), "object Nested\n")
      _index(root, Vector("Main.scala", "target/application.conf"))
      val reference = _scopedReference(root)
      val path = _path("Main.scala")
      val original = ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).toOption.get
      val before = ScalaToolSnapshotFile(path.value, original, ScalaToolWorkspaceSnapshot.sha256(original))
      val intent = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
      reference.scoped.get.entries.find(_.path == "target/nested").map(_.kind) shouldBe Some("git-boundary")
      reference.scoped.get.entries.exists(_.path == "target/nested/Nested.scala") shouldBe false
      Files.writeString(generated, "second\n")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      Files.writeString(config, "changed\n")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe false
      val changed = _scopedReference(root)
      Files.delete(config)
      ScalaToolWorkspaceSnapshot.verifyC(changed).isSuccess shouldBe false
      _index(root, Vector("Main.scala", "target/nested/Nested.scala"))
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      ScalaToolWorkspaceSnapshot.scopedObservationC(binding).isSuccess shouldBe false
    }

    "reject unknown index membership at nested boundaries on bind and reobservation" in {
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val nested = Files.createDirectories(root.resolve("target/nested"))
      val nestedInput = Files.writeString(nested.resolve("Nested.scala"), "object Nested\n")
      _index(root, Vector("Main.scala", "target/nested/Nested.scala"))
      val reference = _scopedReference(root)
      val path = _path("Main.scala")
      val original = ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).toOption.get
      val before = ScalaToolSnapshotFile(path.value, original, ScalaToolWorkspaceSnapshot.sha256(original))
      val intent = ScalaToolApplyTarget(ScalafmtPreviewTarget(reference, "local", Vector(path), _path(".scalafmt.conf")), Vector(path))
      Files.createDirectory(nested.resolve(".git"))
      Files.writeString(nestedInput, "object Changed\n")
      val index = root.resolve(".git/index")
      val indexBytes = Files.readAllBytes(index)
      val body = indexBytes.dropRight(20)
      java.nio.ByteBuffer.wrap(body).putInt(4, 4)
      Files.write(index, body ++ java.security.MessageDigest.getInstance("SHA-1").digest(body))
      def rejected(): Unit = {
        ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
        ScalaToolEffects.observeScoped(intent, ScalaToolOperation.ScalafmtApply, Vector(before)).complete shouldBe false
        val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
        ScalaToolWorkspaceSnapshot.scopedObservationC(binding).isSuccess shouldBe false
      }
      rejected()
      Files.delete(index)
      rejected()
    }

    "bound scoped metadata and aggregate BSP control bytes independently" in {
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val bsp = Files.createDirectories(root.resolve(".bsp"))
      Files.writeString(bsp.resolve("one.json"), "1234")
      Files.writeString(bsp.resolve("two.json"), "5678")
      _index(root, Vector(".bsp/one.json", ".bsp/two.json"))
      val unrelated = new java.io.RandomAccessFile(root.resolve("large.data").toFile, "rw")
      try unrelated.setLength(65L * 1024L * 1024L) finally unrelated.close()
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      ScalaToolWorkspaceSnapshot.scopedObservationWithLimitsC(binding, 20, 8).isSuccess shouldBe true
      ScalaToolWorkspaceSnapshot.scopedObservationWithLimitsC(binding, 2, 8).isSuccess shouldBe false
      ScalaToolWorkspaceSnapshot.scopedObservationWithLimitsC(binding, 20, 7).isSuccess shouldBe false
    }

    "use a reciprocally linked worktree index and fail closed for a wrong backlink" in {
      val root = _root()
      val repository = _root()
      _index(repository, Vector("target/application.conf"))
      val admin = Files.createDirectories(repository.resolve(".git/worktrees/candidate"))
      Files.copy(repository.resolve(".git/index"), admin.resolve("index"))
      Files.writeString(root.resolve(".git"), "gitdir: " + admin.toAbsolutePath.normalize() + "\n")
      Files.writeString(admin.resolve("gitdir"), root.resolve(".git").toAbsolutePath.normalize().toString + "\n")
      val output = Files.createDirectories(root.resolve("target"))
      val tracked = Files.writeString(output.resolve("application.conf"), "before")
      val generated = Files.writeString(output.resolve("generated.bin"), "before")
      val reference = _scopedReference(root)
      Files.writeString(generated, "after")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe true
      Files.writeString(tracked, "after")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
      Files.writeString(admin.resolve("gitdir"), repository.resolve("wrong").toAbsolutePath.toString + "\n")
      val conservative = _scopedReference(root)
      Files.writeString(generated, "again")
      ScalaToolWorkspaceSnapshot.verifyC(conservative).isSuccess shouldBe false
    }

    "guard ordinary outputs when index membership is unavailable" in {
      val root = _root()
      Files.createDirectories(root.resolve(".git"))
      Files.writeString(root.resolve(".git/index"), "unsupported")
      val file = Files.writeString(Files.createDirectories(root.resolve("target")).resolve("output.bin"), "before")
      val reference = _scopedReference(root)
      Files.writeString(file, "after")
      ScalaToolWorkspaceSnapshot.verifyC(reference).isSuccess shouldBe false
    }

    "select exact source bytes without reading oversized unrelated Scala artifacts" in {
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val artifacts = Files.createDirectories(root.resolve(".textus/work.d"))
      val large = new java.io.RandomAccessFile(artifacts.resolve("unrelated.scala").toFile, "rw")
      try large.setLength(65L * 1024L * 1024L) finally large.close()
      (1 to 256).foreach(i => Files.writeString(artifacts.resolve(s"artifact-$i.properties"), "x"))
      val ref = _scopedReference(root)
      val path = _path("Main.scala")
      ref.sourceOption(path).map(_.sha256) shouldBe Some(
        ScalaToolWorkspaceSnapshot.sha256("object Main\n".getBytes(UTF_8).toVector))
      ref.scoped.get.entries.find(_.path.endsWith("unrelated.scala")).flatMap(_.contentSha256) shouldBe None
      ScalaToolWorkspaceSnapshot.verifyC(ref).isSuccess shouldBe true
      Files.writeString(root.resolve("Main.scala"), "object Changed\n")
      ScalaToolWorkspaceSnapshot.verifyC(ref).isSuccess shouldBe false
      ScalaToolWorkspaceSnapshot.inputBytesC(ref, path).isSuccess shouldBe false
      val link = root.resolve("linked.scala")
      Files.createSymbolicLink(link, root.resolve("Main.scala"))
      _scopedReference(root).sourceOption(_path("linked.scala")) shouldBe None
    }

    "avoid reading large unrelated files and stop at links and nested Git roots" in {
      val root = _root()
      Files.writeString(root.resolve("Main.scala"), "object Main\n")
      val large = root.resolve("unrelated.data")
      val file = new java.io.RandomAccessFile(large.toFile, "rw")
      try file.setLength(65L * 1024L * 1024L) finally file.close()
      val nested = Files.createDirectories(root.resolve("nested"))
      Files.createDirectory(nested.resolve(".git"))
      Files.createSymbolicLink(nested.resolve("external"), root.resolve("missing"))
      Files.createSymbolicLink(root.resolve("unrelated-link"), root.resolve("missing"))
      val binding = WorkspaceBinding.createC(_workspace, root).toOption.get
      val first = ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get
      first.entries.find(_.path == "Main.scala").flatMap(_.contentSha256) shouldBe None
      first.entries.find(_.path == "unrelated.data").flatMap(_.contentSha256) shouldBe None
      first.entries.find(_.path == "nested").map(_.kind) shouldBe Some("git-boundary")
      first.entries.exists(_.path == "nested/external") shouldBe false
      first.entries.find(_.path == "unrelated-link").map(_.kind) shouldBe Some("link")
      ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get.digest shouldBe first.digest
      Files.writeString(root.resolve("Main.scala"), "object Other\n")
      ScalaToolWorkspaceSnapshot.scopedObservationC(binding).toOption.get.digest should not be first.digest
    }
  }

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
