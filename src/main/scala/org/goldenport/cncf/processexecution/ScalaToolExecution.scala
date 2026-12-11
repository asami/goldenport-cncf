/**
 * @since   Dec. 11, 2026
 * @version Dec. 11, 2026
 */
package org.goldenport.cncf.processexecution

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{FileVisitResult, Files, LinkOption, Path, SimpleFileVisitor, StandardOpenOption}
import java.nio.file.attribute.BasicFileAttributes
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import io.circe.Json
import io.circe.jawn.JawnParser
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.workspace.*

enum ScalaToolOperation {
  case MetalsCodeActions, ScalafixPreview, ScalafmtPreview
  def wireName: String = this match {
    case MetalsCodeActions => "metals-code-actions"
    case ScalafixPreview => "scalafix-preview"
    case ScalafmtPreview => "scalafmt-preview"
  }
}

enum ScalaToolSourceSet {
  case Main, Test
}

/** Candidate is the consumer's retained identity, not a replacement Git receipt. */
final case class ScalaToolWorkspaceTarget(workspaceId: WorkspaceId, candidate: String)
final case class ScalaToolSourceIdentity(path: WorkspaceRelativePath, sha256: String)

/** Opaque in-process selection: a caller cannot forge a binding or its source inventory. */
final class ScalaToolWorkspaceReference private[processexecution] (
  val target: ScalaToolWorkspaceTarget,
  val digest: String,
  val sources: Vector[ScalaToolSourceIdentity],
  private[processexecution] val binding: WorkspaceBinding,
  private[processexecution] val files: Vector[ScalaToolSnapshotFile]
)

final case class ScalaToolPosition(line: Int, character: Int)
final case class ScalaToolRange(start: ScalaToolPosition, end: ScalaToolPosition)
final case class ScalaToolDiagnostic(range: ScalaToolRange, message: String,
  code: Option[String] = None, severity: Option[Int] = None)
final case class ScalaToolProjectSelection(source: WorkspaceRelativePath, buildTarget: String,
  sourceSet: ScalaToolSourceSet)
final case class ScalaToolSemanticDb(path: WorkspaceRelativePath, sha256: String)

sealed trait ScalaToolTarget {
  def workspace: ScalaToolWorkspaceReference
  def profile: String
}
final case class MetalsCodeActionsTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  selection: ScalaToolProjectSelection, diagnostic: ScalaToolDiagnostic) extends ScalaToolTarget
final case class ScalafixPreviewTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  selection: ScalaToolProjectSelection, diagnostic: ScalaToolDiagnostic, rule: String,
  semanticDb: Option[ScalaToolSemanticDb] = None) extends ScalaToolTarget
final case class ScalafmtPreviewTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  files: Vector[WorkspaceRelativePath], configuration: WorkspaceRelativePath) extends ScalaToolTarget

final case class ScalaToolTextEdit(path: WorkspaceRelativePath, sourceSha256: String,
  range: ScalaToolRange, newText: String)
final case class ScalaToolCodeAction(title: String, kind: Option[String], edits: Vector[ScalaToolTextEdit])
enum ScalaToolDisposition {
  case Proposed, Empty, Unavailable, Ineligible, TimedOut, Failed, Unverified
}
/** Actual mirror URIs stay separate from the verified original source mapping. */
final case class ScalaToolProjectEvidence(mirrorRoot: String, buildTargetUri: String,
  originalSourceUri: String, mirrorSourceUri: String, sourceSet: ScalaToolSourceSet,
  scalaVersion: String, compilerOptions: Vector[String], classpath: Vector[String])
final case class ScalaToolFilePreview(path: WorkspaceRelativePath, disposition: String,
  sourceSha256: String, proposedText: Option[String])
final case class ScalaToolObservation(disposition: ScalaToolDisposition, reason: String,
  engineVersion: Option[String] = None, project: Option[ScalaToolProjectEvidence] = None,
  actions: Vector[ScalaToolCodeAction] = Vector.empty, files: Vector[ScalaToolFilePreview] = Vector.empty,
  rule: Option[String] = None, configurationSha256: Option[String] = None)
final case class ScalaToolExecutionResult(target: ScalaToolTarget, operation: ScalaToolOperation,
  processResult: ProcessExecutionResult, observation: ScalaToolObservation)
enum ScalaToolExecutionAttempt {
  case Observed(result: ScalaToolExecutionResult)
  case AdmissionRejected(target: ScalaToolTarget, operation: ScalaToolOperation, conclusion: Conclusion)
  case Uncertain(target: ScalaToolTarget, operation: ScalaToolOperation, conclusion: Conclusion)
}

private[cncf] final case class ScalaToolSnapshotFile(path: String, bytes: Vector[Byte], sha256: String)
private[cncf] final case class ScalaToolRule(identity: String, semantic: Boolean)
private[cncf] final case class ScalaToolProgramMetadata(binding: WorkspaceBinding,
  declaration: ScalaToolRuntimeDeclaration, target: Option[ScalaToolTarget] = None,
  input: Vector[Byte] = Vector.empty)
private[cncf] final case class PreparedScalaToolProgram(definition: ProcessProgramDefinition,
  declaration: ScalaToolRuntimeDeclaration) {
  def bindC(binding: WorkspaceBinding): Consequence[ProcessProgramDefinition] =
    Consequence.success(ProcessProgramDefinition.bindPrepared(definition,
      scalaTool = Some(ScalaToolProgramMetadata(binding, declaration))))
}

private[cncf] object ScalaToolWorkspaceSnapshot {
  private val _maximum_files = 16384
  private val _maximum_bytes = 64L * 1024L * 1024L
  private val _omitted = Set(".git", "target", ".metals", ".bloop", ".scala-build")

  def sha256(bytes: Vector[Byte]): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes.toArray).iterator.map(b => f"${b & 255}%02x").mkString

  def bindC(context: ExecutionContext, target: ScalaToolWorkspaceTarget): Consequence[ScalaToolWorkspaceReference] = for {
    _ <- if (target != null && target.candidate != null && target.candidate.nonEmpty &&
      target.candidate.length <= 512 && !target.candidate.exists(_.isControl)) Consequence.unit
      else Consequence.argumentFormatError("candidate", "retained candidate identity", "invalid")
    _ <- WorkspaceId.parseC(target.workspaceId.value)
    workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- workspace.admitC(context.cncfCore.scope, target.workspaceId, WorkspacePermission.Manage)
    files <- inventoryC(binding)
  } yield new ScalaToolWorkspaceReference(target, digest(files),
    files.filter(_.path.endsWith(".scala")).map(x => ScalaToolSourceIdentity(
      WorkspaceRelativePath.parseC(x.path).toOption.get, x.sha256)), binding, files)

  def digest(files: Vector[ScalaToolSnapshotFile]): String = sha256(files.flatMap(x =>
    (x.path + "\u0000" + x.sha256 + "\n").getBytes(UTF_8).toVector))

  def readBoundedC(binding: WorkspaceBinding, path: WorkspaceRelativePath, maximumBytes: Long): Consequence[Vector[Byte]] =
    binding.resolveRelativeC(path).flatMap { resolved => try {
      val before = Files.readAttributes(resolved, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      if (!before.isRegularFile || before.size > maximumBytes || Option(before.fileKey()).isEmpty)
        Consequence.configurationInvalid("Scala tool input is not a bounded identified regular file")
      else {
        val bytes = Using.resource(Files.newByteChannel(resolved, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel =>
          val output = new ByteArrayOutputStream
          val buffer = java.nio.ByteBuffer.allocate(8192)
          var count = channel.read(buffer)
          while (count >= 0) {
            if (output.size().toLong + count > maximumBytes) throw new IllegalArgumentException("Input exceeds bound")
            output.write(buffer.array(), 0, count)
            buffer.clear()
            count = channel.read(buffer)
          }
          output.toByteArray.toVector
        }
        val after = Files.readAttributes(resolved, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        if (!after.isRegularFile || after.fileKey() != before.fileKey() || after.size != before.size ||
          after.lastModifiedTime != before.lastModifiedTime || bytes.size.toLong != before.size)
          Consequence.stateConflict("Scala tool input changed during bounded read")
        else binding.resolveRelativeC(path).map(_ => bytes)
      }
    } catch { case NonFatal(_) => Consequence.configurationInvalid("Scala tool input unavailable during bounded read") } }

  def inventoryC(binding: WorkspaceBinding): Consequence[Vector[ScalaToolSnapshotFile]] =
    binding.workingDirectoryC.flatMap { root => try {
      val builder = Vector.newBuilder[ScalaToolSnapshotFile]
      var count = 0
      var total = 0L
      Files.walkFileTree(root, new SimpleFileVisitor[Path] {
        override def preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
          if (dir != root && _omitted(dir.getFileName.toString)) FileVisitResult.SKIP_SUBTREE
          else if (!attrs.isDirectory || attrs.isSymbolicLink) throw new IllegalArgumentException("Linked project directory")
          else FileVisitResult.CONTINUE
        override def visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult = {
          if (!_omitted(path.getFileName.toString)) {
            if (!attrs.isRegularFile || attrs.isSymbolicLink) throw new IllegalArgumentException("Nonregular project input")
            count += 1
            if (count > _maximum_files || attrs.size > _maximum_bytes - total)
              throw new IllegalArgumentException("Project snapshot exceeds bound")
            val name = root.relativize(path).iterator().asScala.mkString("/")
            val relative = WorkspaceRelativePath.parseC(name).toOption.get
            val bytes = readBoundedC(binding, relative, _maximum_bytes - total).toOption
              .getOrElse(throw new IllegalArgumentException("Project input changed"))
            total += bytes.size
            builder += ScalaToolSnapshotFile(name, bytes, sha256(bytes))
          }
          FileVisitResult.CONTINUE
        }
      })
      val files = builder.result().sortBy(_.path)
      binding.workingDirectoryC.map(_ => files)
    } catch { case NonFatal(_) => Consequence.argumentPolicyViolation("workspace", "scala-tool.execution.snapshot",
      "bounded regular project input without symlinks", "unavailable") } }

  def verifyC(reference: ScalaToolWorkspaceReference): Consequence[Unit] =
    inventoryC(reference.binding).flatMap { files =>
      if (digest(files) == reference.digest) Consequence.unit
      else Consequence.stateConflict("Scala tool candidate source changed since workspace selection")
    }

  def materializeC(metadata: ScalaToolProgramMetadata, area: ProcessExecutionWorkArea): Consequence[Unit] = for {
    target <- metadata.target.map(Consequence.success).getOrElse(Consequence.configurationInvalid("Missing Scala tool intent"))
    _ <- verifyC(target.workspace)
    _ <- if (target.workspace.files.map(_.bytes.size.toLong).sum <= metadata.declaration.limits.workAreaBytes.get)
      Consequence.unit else Consequence.configurationInvalid("Scala tool project exceeds the admitted WorkArea bound")
    _ <- try {
      val root = area.root.resolve("project")
      Files.createDirectory(root)
      target.workspace.files.foreach { file =>
        val path = root.resolve(file.path)
        Files.createDirectories(path.getParent)
        Files.write(path, file.bytes.toArray)
      }
      Consequence.unit
    } catch { case NonFatal(_) => Consequence.serviceUnavailable("Scala tool project snapshot cannot be materialized") }
    _ <- target match {
      case t: ScalafixPreviewTarget => t.semanticDb.fold(Consequence.unit) { semantic =>
        readBoundedC(metadata.binding, semantic.path, 16L * 1024L * 1024L).flatMap { bytes =>
          if (sha256(bytes) != semantic.sha256) Consequence.stateConflict("SemanticDB changed since selection")
          else if (bytes.size.toLong + target.workspace.files.map(_.bytes.size.toLong).sum > metadata.declaration.limits.workAreaBytes.get)
            Consequence.configurationInvalid("SemanticDB and project exceed the admitted WorkArea bound")
          else try {
            val dest = area.root.resolve("project").resolve(semantic.path.value)
            Files.createDirectories(dest.getParent)
            Files.write(dest, bytes.toArray)
            Consequence.unit
          } catch { case NonFatal(_) => Consequence.configurationInvalid("SemanticDB input unavailable") }
        }
      }
      case _ => Consequence.unit
    }
    _ <- verifyC(target.workspace)
  } yield ()
}

private[cncf] object ScalaToolExecutionAdmission {
  def validateC(target: ScalaToolTarget, operation: ScalaToolOperation): Consequence[Unit] = {
    def _diagnostic_(d: ScalaToolDiagnostic): Boolean = d != null && d.message != null && d.message.length <= 8192 &&
      d.range != null && d.range.start != null && d.range.end != null &&
      d.range.start.line >= 0 && d.range.start.character >= 0 && d.range.end.line >= d.range.start.line &&
      d.range.end.character >= 0 && (d.range.end.line > d.range.start.line || d.range.end.character >= d.range.start.character) &&
      d.code.forall(x => x != null && x.length <= 512) && d.severity.forall(x => x >= 1 && x <= 4)
    def _selection_(s: ScalaToolProjectSelection): Boolean = s != null && s.sourceSet != null &&
      s.buildTarget != null && s.buildTarget.nonEmpty && s.buildTarget.length <= 1024 && !s.buildTarget.exists(_.isControl) &&
      target.workspace.sources.exists(_.path == s.source)
    val valid = target != null && target.workspace != null && target.profile != null &&
      target.profile.matches("[a-z][a-z0-9-]{0,63}") && ((target, operation) match {
        case (t: MetalsCodeActionsTarget, ScalaToolOperation.MetalsCodeActions) => _selection_(t.selection) && _diagnostic_(t.diagnostic) && ScalaToolWire.rangeMatches(t.workspace, t.selection.source, t.diagnostic.range)
        case (t: ScalafixPreviewTarget, ScalaToolOperation.ScalafixPreview) => _selection_(t.selection) && _diagnostic_(t.diagnostic) && ScalaToolWire.rangeMatches(t.workspace, t.selection.source, t.diagnostic.range) &&
          t.rule != null && t.rule.matches("[A-Za-z][A-Za-z0-9.]{0,127}") && t.semanticDb.forall(s =>
            s != null && s.path.value.endsWith(".semanticdb") && s.sha256.matches("[0-9a-f]{64}"))
        case (t: ScalafmtPreviewTarget, ScalaToolOperation.ScalafmtPreview) => t.files != null && t.files.nonEmpty &&
          t.files.size <= 128 && t.files.distinct == t.files && t.files.forall(p => target.workspace.sources.exists(_.path == p)) &&
          target.workspace.files.exists(_.path == t.configuration.value)
        case _ => false
      })
    if (valid) Consequence.unit else Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.intent",
      "bounded typed operation with selected candidate sources", "invalid")
  }

  def resolveC(context: ExecutionContext, target: ScalaToolTarget,
    operation: ScalaToolOperation): Consequence[ResolvedProcessExecution] = for {
    _ <- validateC(target, operation)
    workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- workspace.admitC(context.cncfCore.scope, target.workspace.target.workspaceId, WorkspacePermission.Manage)
    _ <- if (binding eq target.workspace.binding) ScalaToolWorkspaceSnapshot.verifyC(target.workspace)
      else Consequence.stateConflict("Scala tool selection belongs to a different physical workspace binding")
    _ <- target match {
      case t: ScalafixPreviewTarget => t.semanticDb.fold(Consequence.unit) { semantic =>
        ScalaToolWorkspaceSnapshot.readBoundedC(binding, semantic.path, 16L * 1024L * 1024L).flatMap { bytes =>
          if (ScalaToolWorkspaceSnapshot.sha256(bytes) == semantic.sha256) Consequence.unit
          else Consequence.stateConflict("SemanticDB changed since selection")
        }
      }
      case _ => Consequence.unit
    }
    admission <- context.cncfCore.scope.processExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Process Execution admission is not configured"))
    execution <- admission.admitScalaToolForScopeC(context.cncfCore.scope, binding, target, operation)
  } yield execution

  def validateRequestC(metadata: ScalaToolProgramMetadata, request: ProcessExecutionRequest): Consequence[Unit] =
    if (metadata.target.nonEmpty && request.arguments.isEmpty && request.workingDirectory.isEmpty && request.outputs.isEmpty &&
      request.inputFiles.isEmpty && request.resourceTrees.isEmpty && request.input == ProcessExecutionInput.Bytes(metadata.input) &&
      request.requestedLimits == ProcessExecutionLimits.empty) ScalaToolWorkspaceSnapshot.verifyC(metadata.target.get.workspace)
    else Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.fixed-intent", "runtime-owned Scala tool intent", "unapproved")
}

private[cncf] object ScalaToolProgramDefinition {
  val SandboxToken = "__CNCF_SCALA_TOOL_SANDBOX__"

  def prepareC(declaration: ScalaToolRuntimeDeclaration): Consequence[PreparedScalaToolProgram] = {
    val paths = Vector(declaration.pythonExecutable, declaration.toolExecutable, declaration.sandboxExecutable) ++
      declaration.bspExecutable.toVector
    val valid = paths.forall(p => p.isAbsolute && Files.isRegularFile(p) && Files.isExecutable(p)) &&
      declaration.pythonExecutable.getFileName.toString.matches("python3(?:\\.[0-9]+)*") &&
      declaration.sandboxExecutable.toString == "/usr/bin/sandbox-exec" &&
      declaration.profile.matches("[a-z][a-z0-9-]{0,63}") &&
      declaration.rules.size <= 64 && declaration.writableCaches.size <= 16 &&
      Vector(declaration.toolArguments, declaration.bspArguments).forall(arguments => arguments.size <= 128 &&
        arguments.forall(a => a != null && !a.exists(c => c.isControl && c != '\t' && c != '\n' && c != '\r')) &&
        arguments.map(_.getBytes(UTF_8).length.toLong).sum <= declaration.limits.argumentBytes.getOrElse(0L)) &&
      declaration.rules.map(_.identity).distinct.size == declaration.rules.size &&
      declaration.rules.forall(_.identity.matches("[A-Za-z][A-Za-z0-9.]{0,127}")) &&
      (declaration.operation == ScalaToolOperation.ScalafmtPreview || declaration.bspExecutable.nonEmpty) &&
      declaration.writableCaches.forall(p => p.isAbsolute && Files.isDirectory(p) && !Files.isSymbolicLink(p))
    for {
      _ <- if (valid) Consequence.unit else Consequence.configurationInvalid("Scala tool requires explicit provisioned executables, supported confinement, BSP and bounded rule policy")
      _ <- declaration.limits.requireFiniteC
      prefix = Vector("-p", SandboxToken, declaration.pythonExecutable.toString, "-I", "-B", "-c", ScalaToolBridge.source)
      definition <- ProcessProgramDefinition.fromRuntimeC(declaration.capability, declaration.identity,
        declaration.sandboxExecutable.toString, prefix, ProcessArgumentPolicy(prefix), declaration.limits,
        Set.empty, environment = declaration.environment)
    } yield PreparedScalaToolProgram(definition, declaration)
  }

  def specializeC(definition: ProcessProgramDefinition, target: ScalaToolTarget): Consequence[ProcessProgramDefinition] = {
    val metadata = definition._scala_tool_metadata.get
    val declaration = metadata.declaration
    val ruleallowed = target match {
      case t: ScalafixPreviewTarget => declaration.rules.find(_.identity == t.rule).exists(r => !r.semantic || t.semanticDb.nonEmpty)
      case _ => true
    }
    for {
      _ <- if (ruleallowed) Consequence.unit else Consequence.argumentPolicyViolation("rule", "scala-tool.execution.rule",
        "explicit admitted rule and required SemanticDB", "unapproved or missing")
      input = ScalaToolWire.input(target, declaration).noSpaces.getBytes(UTF_8).toVector
    } yield ProcessProgramDefinition.bindPrepared(definition, scalaTool = Some(metadata.copy(target = Some(target), input = input)))
  }

  def sandboxC(metadata: ScalaToolProgramMetadata, area: ProcessExecutionWorkArea): Consequence[String] = for {
    original <- metadata.binding.workingDirectoryC
    caches <- metadata.declaration.writableCaches.foldLeft(Consequence.success(Vector.empty[Path])) { (prior, path) => for {
      values <- prior
      real <- try Consequence.success(path.toRealPath()) catch { case NonFatal(_) => Consequence.configurationInvalid("Scala tool cache unavailable") }
      _ <- if (!real.startsWith(original) && !original.startsWith(real) && real != real.getRoot) Consequence.unit
        else Consequence.configurationInvalid("Scala tool cache overlaps candidate source or filesystem root")
    } yield values :+ real }
  } yield {
    def _quote_(p: Path): String = Json.fromString(p.toString).noSpaces
    val writable = (area.root.toRealPath() +: caches).map(p => s"(subpath ${_quote_(p)})").mkString(" ")
    s"(version 1)(allow default)(deny network*)(deny file-write*)(allow file-write* $writable)(deny file-write* (subpath ${_quote_(original)}))"
  }
}

private[cncf] object ScalaToolWire {
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private def _position(p: ScalaToolPosition): Json = Json.obj("line" -> Json.fromInt(p.line), "character" -> Json.fromInt(p.character))
  private def _diagnostic(d: ScalaToolDiagnostic): Json = Json.obj(
    "range" -> Json.obj("start" -> _position(d.range.start), "end" -> _position(d.range.end)),
    "message" -> Json.fromString(d.message), "code" -> d.code.fold(Json.Null)(Json.fromString),
    "severity" -> d.severity.fold(Json.Null)(Json.fromInt))

  def input(target: ScalaToolTarget, declaration: ScalaToolRuntimeDeclaration): Json = {
    val base = Json.obj("schema" -> Json.fromString("cncf.scala-tool.input.v1"),
      "operation" -> Json.fromString(declaration.operation.wireName),
      "candidate" -> Json.fromString(target.workspace.target.candidate), "digest" -> Json.fromString(target.workspace.digest),
      "originalRoot" -> Json.fromString(target.workspace.binding.workingDirectoryC.toOption.get.toString),
      "tool" -> Json.fromValues((declaration.toolExecutable.toString +: declaration.toolArguments).map(Json.fromString)),
      "bsp" -> Json.fromValues((declaration.bspExecutable.toVector.map(_.toString) ++ declaration.bspArguments).map(Json.fromString)),
      "sources" -> Json.obj(target.workspace.sources.map(s => s.path.value -> Json.fromString(s.sha256))*),
      "maximumBytes" -> Json.fromLong(math.min(declaration.limits.stdoutBytes.get, 4L * 1024L * 1024L)),
      "timeoutMillis" -> Json.fromLong(math.max(1L, declaration.limits.executionTimeoutMillis.get - 2000L)))
    def _project_(selection: ScalaToolProjectSelection, diagnostic: ScalaToolDiagnostic): Json = base.mapObject(_
      .add("source", Json.fromString(selection.source.value)).add("buildTarget", Json.fromString(selection.buildTarget))
      .add("sourceSet", Json.fromString(selection.sourceSet.toString.toLowerCase(java.util.Locale.ROOT)))
      .add("diagnostic", _diagnostic(diagnostic)))
    target match {
      case t: MetalsCodeActionsTarget => _project_(t.selection, t.diagnostic)
      case t: ScalafixPreviewTarget => _project_(t.selection, t.diagnostic).mapObject(_
        .add("rule", Json.fromString(t.rule)).add("semantic", Json.fromBoolean(declaration.rules.find(_.identity == t.rule).exists(_.semantic)))
        .add("semanticDb", t.semanticDb.fold(Json.Null)(s => Json.obj(
          "path" -> Json.fromString(s.path.value), "sha256" -> Json.fromString(s.sha256)))))
      case t: ScalafmtPreviewTarget => base.mapObject(_.add("files", Json.fromValues(t.files.map(p => Json.fromString(p.value))))
        .add("configuration", Json.fromString(t.configuration.value))
        .add("configurationSha256", Json.fromString(t.workspace.files.find(_.path == t.configuration.value).get.sha256)))
    }
  }

  def observe(target: ScalaToolTarget, operation: ScalaToolOperation, result: ProcessExecutionResult,
    mirror: Option[Path], unchanged: Boolean): ScalaToolObservation = {
    def _unverified_(reason: String) = ScalaToolObservation(ScalaToolDisposition.Unverified, reason)
    val complete = Vector(result.stdout, result.stderr).forall(c => !c.truncated && c.content.size.toLong == c.byteCount)
    if (!unchanged) _unverified_("candidate-source-changed-or-unavailable")
    else if (!complete) _unverified_("incomplete-process-capture")
    else if (result.termination != ProcessExecutionTermination.Exited(0)) _unverified_("process-did-not-complete-successfully")
    else try {
      val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(result.stdout.content.toArray)).toString
      val json = if (text.endsWith("\n") && text.linesIterator.size == 1) _parser.parse(text).toOption else None
      json.flatMap(j => _decode(target, operation, j, mirror))
        .getOrElse(_unverified_("malformed-or-crossed-tool-evidence"))
    } catch { case NonFatal(_) => _unverified_("invalid-tool-output") }
  }

  private def _decode(target: ScalaToolTarget, operation: ScalaToolOperation, json: Json,
    mirror: Option[Path]): Option[ScalaToolObservation] = {
    val cursor = json.hcursor
    for {
      _ <- Option.when(json.asObject.exists(_.keys.toSet == Set("schema", "digest", "operation", "status", "reason",
        "engineVersion", "project", "actions", "files", "rule", "configurationSha256")))(())
      schema <- cursor.get[String]("schema").toOption.filter(_ == "cncf.scala-tool.result.v1")
      digest <- cursor.get[String]("digest").toOption.filter(_ == target.workspace.digest)
      op <- cursor.get[String]("operation").toOption.filter(_ == operation.wireName)
      status <- cursor.get[String]("status").toOption
      disposition <- Map("proposed" -> ScalaToolDisposition.Proposed, "empty" -> ScalaToolDisposition.Empty,
        "unavailable" -> ScalaToolDisposition.Unavailable, "ineligible" -> ScalaToolDisposition.Ineligible,
        "failed" -> ScalaToolDisposition.Failed, "timed-out" -> ScalaToolDisposition.TimedOut).get(status)
      reason <- cursor.get[String]("reason").toOption.filter(_.length <= 2048)
      version <- cursor.get[Option[String]]("engineVersion").toOption.filter(_.forall(x => x.nonEmpty && x.length <= 512))
      project <- _project_evidence(target, json, mirror, disposition)
      actionvalues <- cursor.get[Vector[Json]]("actions").toOption.filter(_.size <= 64)
      actions <- _sequence(actionvalues.map(_action(target.workspace, _, mirror)))
      filevalues <- cursor.get[Vector[Json]]("files").toOption.filter(_.size <= 128)
      files <- _sequence(filevalues.map(_file(target.workspace, _)))
      rule <- cursor.get[Option[String]]("rule").toOption
      config <- cursor.get[Option[String]]("configurationSha256").toOption
      _ <- Option.when(target match {
        case t: MetalsCodeActionsTarget => files.isEmpty && rule.isEmpty && config.isEmpty &&
          (disposition != ScalaToolDisposition.Proposed || actions.nonEmpty)
        case t: ScalafixPreviewTarget => actions.isEmpty && files.forall(_.path == t.selection.source) &&
          rule.contains(t.rule) && config.isEmpty && (disposition != ScalaToolDisposition.Proposed || files.exists(_.proposedText.nonEmpty))
        case t: ScalafmtPreviewTarget => actions.isEmpty && rule.isEmpty &&
          config.contains(t.workspace.files.find(_.path == t.configuration.value).get.sha256) &&
          (if (files.nonEmpty) files.map(_.path) == t.files else !Set(ScalaToolDisposition.Proposed, ScalaToolDisposition.Empty).contains(disposition)) &&
          (disposition != ScalaToolDisposition.Proposed || files.exists(_.disposition == "changed"))
      })(())
      _ <- Option.when(disposition != ScalaToolDisposition.Empty || actions.isEmpty)(())
    } yield ScalaToolObservation(disposition, reason, version, project, actions, files, rule, config)
  }

  private def _project_evidence(target: ScalaToolTarget, json: Json, mirror: Option[Path],
    disposition: ScalaToolDisposition): Option[Option[ScalaToolProjectEvidence]] = {
    val selection = target match {
      case t: MetalsCodeActionsTarget => Some(t.selection)
      case t: ScalafixPreviewTarget => Some(t.selection)
      case _ => None
    }
    val raw = json.hcursor.downField("project")
    if (raw.focus.contains(Json.Null)) {
      Option.when(selection.isEmpty || !Set(ScalaToolDisposition.Proposed, ScalaToolDisposition.Empty).contains(disposition))(None)
    } else for {
      selected <- selection
      _ <- Option.when(raw.focus.flatMap(_.asObject).exists(_.keys.toSet == Set("mirrorRoot", "buildTargetUri",
        "originalSourceUri", "mirrorSourceUri", "sourceSet", "scalaVersion", "compilerOptions", "classpath")))(())
      root <- mirror
      observedroot <- raw.get[String]("mirrorRoot").toOption.filter(_ == root.toString)
      targeturi <- raw.get[String]("buildTargetUri").toOption.filter(_.length <= 8192)
      sourceuri <- raw.get[String]("mirrorSourceUri").toOption.filter(_ == root.resolve(selected.source.value).toUri.toString)
      original <- raw.get[String]("originalSourceUri").toOption.filter(uri => target.workspace.binding.workingDirectoryC.toOption.exists(root => root.resolve(selected.source.value).toUri.toString == uri))
      sourceset <- raw.get[String]("sourceSet").toOption.filter(_ == selected.sourceSet.toString.toLowerCase(java.util.Locale.ROOT))
      version <- raw.get[String]("scalaVersion").toOption.filter(_.matches("[0-9][A-Za-z0-9.+-]{0,127}"))
      options <- raw.get[Vector[String]]("compilerOptions").toOption.filter(_.size <= 8192)
      classpath <- raw.get[Vector[String]]("classpath").toOption.filter(_.size <= 8192)
    } yield Some(ScalaToolProjectEvidence(observedroot, targeturi, original, sourceuri, selected.sourceSet, version, options, classpath))
  }

  private def _range(json: Json): Option[ScalaToolRange] = {
    def _position_(key: String): Option[ScalaToolPosition] = for {
      _ <- Option.when(json.hcursor.downField(key).focus.flatMap(_.asObject).exists(_.keys.toSet == Set("line", "character")))(())
      line <- json.hcursor.downField(key).get[Int]("line").toOption.filter(_ >= 0)
      character <- json.hcursor.downField(key).get[Int]("character").toOption.filter(_ >= 0)
    } yield ScalaToolPosition(line, character)
    for {
      _ <- Option.when(json.asObject.exists(_.keys.toSet == Set("start", "end")))(())
      start <- _position_("start")
      end <- _position_("end")
      _ <- Option.when(end.line > start.line || (end.line == start.line && end.character >= start.character))(())
    } yield ScalaToolRange(start, end)
  }

  private def _action(reference: ScalaToolWorkspaceReference, json: Json, mirror: Option[Path]): Option[ScalaToolCodeAction] = for {
    _ <- Option.when(json.asObject.exists(_.keys.toSet == Set("title", "kind", "edits")))(())
    title <- json.hcursor.get[String]("title").toOption.filter(x => x.nonEmpty && x.length <= 8192)
    kind <- json.hcursor.get[Option[String]]("kind").toOption
    edits <- json.hcursor.get[Vector[Json]]("edits").toOption.filter(x => x.nonEmpty && x.size <= 256)
    decoded <- _sequence(edits.map { edit => for {
      _ <- Option.when(edit.asObject.exists(_.keys.toSet == Set("path", "sourceSha256", "range", "newText")))(())
      path <- edit.hcursor.get[String]("path").toOption.flatMap(WorkspaceRelativePath.parseC(_).toOption)
      hash <- edit.hcursor.get[String]("sourceSha256").toOption.filter(h => reference.sources.exists(s => s.path == path && s.sha256 == h))
      rangejson <- edit.hcursor.downField("range").focus
      range <- _range(rangejson)
      _ <- _offsets(reference, path, range)
      text <- edit.hcursor.get[String]("newText").toOption.filter(_.length <= 1024 * 1024)
    } yield ScalaToolTextEdit(path, hash, range, text) })
    _ <- Option.when(decoded.groupBy(_.path).forall { case (path, values) =>
      val offsets = values.flatMap(edit => _offsets(reference, path, edit.range))
      offsets.distinct.size == offsets.size && offsets.indices.forall(i => offsets.drop(i + 1).forall { other =>
        offsets(i)._2 <= other._1 || other._2 <= offsets(i)._1
      })
    })(())
  } yield ScalaToolCodeAction(title, kind, decoded)

  def rangeMatches(reference: ScalaToolWorkspaceReference, path: WorkspaceRelativePath, range: ScalaToolRange): Boolean =
    _offsets(reference, path, range).nonEmpty

  private def _offsets(reference: ScalaToolWorkspaceReference, path: WorkspaceRelativePath,
    range: ScalaToolRange): Option[(Int, Int)] = try {
    val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(reference.files.find(_.path == path.value).get.bytes.toArray)).toString
    val lines = text.split("\n", -1).toVector
    def _offset_(position: ScalaToolPosition): Option[Int] = lines.lift(position.line).flatMap { raw =>
      val line = raw.stripSuffix("\r")
      Option.when(position.character <= line.length && (position.character == 0 || position.character == line.length ||
        !Character.isHighSurrogate(line.charAt(position.character - 1)) || !Character.isLowSurrogate(line.charAt(position.character))))(
        lines.take(position.line).map(_.length + 1).sum + position.character)
    }
    for { start <- _offset_(range.start); end <- _offset_(range.end) } yield start -> end
  } catch { case NonFatal(_) => None }

  private def _file(reference: ScalaToolWorkspaceReference, json: Json): Option[ScalaToolFilePreview] = for {
    _ <- Option.when(json.asObject.exists(_.keys.toSet == Set("path", "sourceSha256", "disposition", "proposedText")))(())
    path <- json.hcursor.get[String]("path").toOption.flatMap(WorkspaceRelativePath.parseC(_).toOption)
    hash <- json.hcursor.get[String]("sourceSha256").toOption.filter(h => reference.sources.exists(s => s.path == path && s.sha256 == h))
    status <- json.hcursor.get[String]("disposition").toOption.filter(Set("changed", "unchanged", "excluded", "parse-error"))
    text <- json.hcursor.get[Option[String]]("proposedText").toOption
    _ <- Option.when((status == "changed" && text.exists(t => ScalaToolWorkspaceSnapshot.sha256(t.getBytes(UTF_8).toVector) != hash)) ||
      (status != "changed" && text.isEmpty)) (())
  } yield ScalaToolFilePreview(path, status, hash, text)

  private def _sequence[A](values: Vector[Option[A]]): Option[Vector[A]] =
    values.foldLeft(Option(Vector.empty[A]))((prior, value) => for { xs <- prior; x <- value } yield xs :+ x)
}

/** Fixed local-only protocol adapter. No caller script, executable, argv or cwd enters it. */
private[cncf] object ScalaToolBridge {
  val source: String = """import base64, hashlib, json, os, pathlib, queue, signal, subprocess, sys, threading, time, urllib.parse

request = json.load(sys.stdin)
root = pathlib.Path.cwd().resolve()
area = root.parent
limit = min(request['maximumBytes'], 4194304)
deadline = time.monotonic() + request['timeoutMillis'] / 1000
children = []
rpcs = []
environment = dict(os.environ)
environment['TMPDIR'] = str(area / 'tmp')
(area / 'tmp').mkdir()
environment['COURSIER_MODE'] = 'offline'
environment['JAVA_TOOL_OPTIONS'] = environment.get('JAVA_TOOL_OPTIONS', '') + ' -Djava.io.tmpdir=' + json.dumps(str(area / 'tmp'))

class Unavailable(Exception): pass
class Ineligible(Exception): pass
class ToolFailed(Exception): pass

def remaining():
    value = deadline - time.monotonic()
    if value <= 0: raise TimeoutError('tool-deadline')
    return value

def spawn(command):
    child = subprocess.Popen(command, cwd=root, env=environment, stdin=subprocess.PIPE,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
    children.append(child)
    return child

def close(child):
    # Every subordinate tool has its own group. Do not orphan its BSP/compiler descendants.
    try: os.killpg(child.pid, signal.SIGTERM)
    except ProcessLookupError: pass
    try: child.wait(timeout=1)
    except subprocess.TimeoutExpired:
        os.killpg(child.pid, signal.SIGKILL)
        child.wait(timeout=1)
    try: os.killpg(child.pid, signal.SIGKILL)
    except ProcessLookupError: pass


def bounded_run(command, data=b''):
    child = spawn(command)
    # Drain both pipes concurrently with a hard memory bound, not communicate().
    captures = [bytearray(), bytearray()]
    errors = []
    def drain(stream, capture):
        try:
            while True:
                chunk = stream.read(4096)
                if not chunk: break
                if len(capture) + len(chunk) > limit:
                    errors.append('tool-output-limit')
                    child.kill()
                    break
                capture.extend(chunk)
        except Exception: errors.append('tool-pipe-failure')
    threads = [threading.Thread(target=drain, args=(stream, capture), daemon=True)
        for stream, capture in zip((child.stdout, child.stderr), captures)]
    for thread in threads: thread.start()
    child.stdin.write(data)
    child.stdin.close()
    try: child.wait(timeout=remaining())
    finally:
        close(child)
        for thread in threads: thread.join(timeout=1)
    if errors or any(thread.is_alive() for thread in threads): raise ToolFailed('incomplete-tool-capture')
    if captures[1]: sys.stderr.buffer.write(captures[1]); sys.stderr.buffer.flush()
    return child.returncode, bytes(captures[0]).decode('utf-8', errors='strict')

def path_for(name):
    path = root / name
    if path.is_symlink() or not path.is_file() or root not in path.resolve().parents:
        raise ToolFailed('crossed-or-unavailable-source')
    return path

def source(name):
    data = path_for(name).read_bytes()
    if hashlib.sha256(data).hexdigest() != request['sources'][name]: raise ToolFailed('stale-source')
    return data.decode('utf-8', errors='strict')

def mapped_uri(uri):
    parsed = urllib.parse.urlparse(uri)
    if parsed.scheme != 'file' or parsed.netloc not in ('', 'localhost') or parsed.query or parsed.fragment:
        raise ToolFailed('nonlocal-edit-uri')
    path = pathlib.Path(urllib.parse.unquote(parsed.path))
    try: name = path.relative_to(root).as_posix()
    except ValueError: raise ToolFailed('crossed-edit-uri')
    if name not in request['sources'] or path != path_for(name): raise ToolFailed('unselected-edit-source')
    return name

class Rpc:
    def __init__(self, command):
        self.child = spawn(command)
        self.messages = queue.Queue()
        self.nextid = 1
        self.sent = set()
        self.total = 0
        self.errcapture = bytearray()
        self.pipeerrors = []
        self.closed = False
        self.reader = threading.Thread(target=self.read, daemon=True)
        self.errreader = threading.Thread(target=self.stderr, daemon=True)
        rpcs.append(self)
        self.reader.start()
        self.errreader.start()

    def stderr(self):
        total = 0
        try:
            while True:
                data = self.child.stderr.read(4096)
                if not data: return
                total += len(data)
                if total > limit:
                    self.pipeerrors.append('tool-stderr-limit')
                    self.messages.put(ToolFailed('tool-stderr-limit'))
                    self.child.kill()
                    return
                self.errcapture.extend(data)
        except Exception:
            self.pipeerrors.append('tool-stderr-failure')
            self.messages.put(ToolFailed('tool-stderr-failure'))

    def read(self):
        try:
            while True:
                header = self.child.stdout.readline(8193)
                if not header: raise ToolFailed('rpc-eof')
                if len(header) > 8192 or not header.lower().startswith(b'content-length:'):
                    raise ToolFailed('rpc-header')
                size = int(header.split(b':', 1)[1].strip())
                if size < 0 or size > limit: raise ToolFailed('rpc-frame-limit')
                while True:
                    line = self.child.stdout.readline(8193)
                    if line in (b'\r\n', b'\n'): break
                    if not line or len(line) > 8192: raise ToolFailed('rpc-header')
                data = bytearray()
                while len(data) < size:
                    chunk = self.child.stdout.read(size - len(data))
                    if not chunk: raise ToolFailed('rpc-truncated')
                    data.extend(chunk)
                self.total += len(data)
                if self.total > 16 * limit: raise ToolFailed('rpc-session-limit')
                value = json.loads(data.decode('utf-8', errors='strict'))
                if not isinstance(value, dict) or value.get('jsonrpc') != '2.0': raise ToolFailed('rpc-envelope')
                self.messages.put(value)
        except Exception as error: self.messages.put(error)

    def send(self, value):
        data = json.dumps(dict(jsonrpc='2.0', **value), separators=(',', ':')).encode('utf-8')
        if len(data) > limit: raise ToolFailed('rpc-input-limit')
        self.child.stdin.write(('Content-Length: %d\r\n\r\n' % len(data)).encode('ascii') + data)
        self.child.stdin.flush()

    def notify(self, method, params): self.send(dict(method=method, params=params))

    def call(self, method, params):
        identity = self.nextid
        self.nextid += 1
        self.send(dict(id=identity, method=method, params=params))
        while True:
            value = self.messages.get(timeout=remaining())
            if isinstance(value, Exception): raise value
            if 'method' in value:
                if 'id' in value:
                    # No edit, command, import prompt or arbitrary client request is performed.
                    if value['method'] == 'workspace/applyEdit': result = dict(applied=False, failureReason='preview-only')
                    elif value['method'] == 'workspace/configuration': result = [{} for _ in value.get('params', {}).get('items', [])]
                    else: result = None
                    self.send(dict(id=value['id'], result=result))
                continue
            if value.get('id') != identity or identity in self.sent: raise ToolFailed('crossed-rpc-response')
            self.sent.add(identity)
            if 'error' in value: raise Unavailable('rpc-operation-unavailable')
            if 'result' not in value: raise ToolFailed('rpc-result-missing')
            return value['result']

    def shutdown(self, method, notification):
        try:
            self.call(method, None)
            self.notify(notification, None)
            self.child.stdin.close()
            self.child.wait(timeout=min(1, remaining()))
        finally: self.finish()

    def finish(self):
        if self.closed: return
        try: close(self.child)
        finally:
            for thread in (self.reader, self.errreader): thread.join(timeout=1)
        if self.reader.is_alive() or self.errreader.is_alive(): raise ToolFailed('incomplete-rpc-capture')
        for stream in (self.child.stdin, self.child.stdout, self.child.stderr): stream.close()
        self.closed = True
        # Only the main thread forwards diagnostics, after the readers have ended.
        # A daemon must never hold Python's standard-stream lock during finalization.
        if self.errcapture:
            sys.stderr.buffer.write(self.errcapture)
            sys.stderr.buffer.flush()
        if self.pipeerrors: raise ToolFailed(self.pipeerrors[0])

def prepare_bsp():
    directory = root / '.bsp'
    if directory.exists():
        # The copied project cannot select a second unprovisioned server.
        for path in directory.iterdir():
            if not path.is_file() or path.is_symlink(): raise Ineligible('unsupported-bsp-layout')
            path.unlink()
    else: directory.mkdir()
    (directory / 'cncf.json').write_text(json.dumps(dict(name='cncf', argv=request['bsp'],
        version='1', bspVersion='2.1.0', languages=['scala', 'java'])), encoding='utf-8')

def project():
    selected = path_for(request['source'])
    source(request['source'])
    prepare_bsp()
    bsp = Rpc(request['bsp'])
    try:
        bsp.call('build/initialize', dict(displayName='CNCF Scala tools', version='1', bspVersion='2.1.0',
            rootUri=root.as_uri(), capabilities=dict(languageIds=['scala', 'java'])))
        bsp.notify('build/initialized', {})
        targets = bsp.call('workspace/buildTargets', {})['targets']
        found = [target for target in targets if target.get('displayName') == request['buildTarget']
            and (('test' in target.get('tags', [])) == (request['sourceSet'] == 'test'))]
        if len(found) != 1: raise Unavailable('build-target-not-unique-or-source-set-mismatch')
        target = found[0]
        identity = target['id']
        entries = bsp.call('buildTarget/sources', dict(targets=[identity]))['items']
        if len(entries) != 1 or entries[0]['target'] != identity: raise ToolFailed('crossed-bsp-sources')
        associated = False
        for item in entries[0]['sources']:
            uri = item['uri']
            parsed = urllib.parse.urlparse(uri)
            if parsed.scheme != 'file' or parsed.netloc not in ('', 'localhost'):
                raise Ineligible('unsupported-nonlocal-project-source')
            actual = pathlib.Path(urllib.parse.unquote(parsed.path)).resolve()
            if actual != root and root not in actual.parents:
                raise Ineligible('project-source-outside-snapshot')
            if uri == selected.as_uri() or (item.get('kind') == 2 and selected.as_uri().startswith(uri.rstrip('/') + '/')):
                associated = True
        if not associated: raise Unavailable('source-not-in-build-target')
        options = bsp.call('buildTarget/scalacOptions', dict(targets=[identity]))['items']
        if len(options) != 1 or options[0]['target'] != identity: raise ToolFailed('crossed-bsp-options')
        data = target.get('data', {})
        version = data.get('scalaVersion')
        if not isinstance(version, str): raise Unavailable('scala-target-metadata-unavailable')
        evidence = dict(mirrorRoot=str(root), buildTargetUri=identity['uri'],
            originalSourceUri=(pathlib.Path(request['originalRoot']) / request['source']).as_uri(),
            mirrorSourceUri=selected.as_uri(), sourceSet=request['sourceSet'], scalaVersion=version,
            compilerOptions=options[0]['options'], classpath=options[0]['classpath'])
        return evidence
    finally: bsp.shutdown('build/shutdown', 'build/exit')

def edits(value):
    result = []
    intervals_by_path = {}
    if not isinstance(value, dict): raise ToolFailed('invalid-workspace-edit')
    if any(key not in ('changes', 'documentChanges', 'changeAnnotations') for key in value): raise Ineligible('unsupported-edit-shape')
    changes = list(value.get('changes', {}).items())
    for entry in value.get('documentChanges', []):
        if set(entry) != {'textDocument', 'edits'}: raise Ineligible('resource-operation-not-previewable')
        version = entry['textDocument'].get('version')
        if version not in (None, 1): raise ToolFailed('stale-edit-version')
        changes.append((entry['textDocument']['uri'], entry['edits']))
    for uri, values in changes:
        name = mapped_uri(uri)
        text = source(name)
        lines = text.splitlines(keepends=True) or ['']
        if text.endswith(('\n', '\r')): lines.append('')
        def offset(position):
            line, character = position['line'], position['character']
            if not isinstance(line, int) or not isinstance(character, int) or line < 0 or line >= len(lines) or character < 0:
                raise ToolFailed('invalid-edit-position')
            content = lines[line].rstrip('\r\n')
            encoded = content.encode('utf-16-le')
            if character * 2 > len(encoded): raise ToolFailed('edit-outside-source')
            # Also reject a split surrogate pair.
            encoded[:character * 2].decode('utf-16-le', errors='strict')
            return sum(len(x.encode('utf-16-le')) // 2 for x in lines[:line]) + character
        intervals = intervals_by_path.setdefault(name, [])
        for edit in values:
            start = offset(edit['range']['start'])
            end = offset(edit['range']['end'])
            if end < start or (start, end) in intervals or any(start < oldend and oldstart < end for oldstart, oldend in intervals):
                raise ToolFailed('overlapping-edit')
            intervals.append((start, end))
            result.append(dict(path=name, sourceSha256=request['sources'][name], range=edit['range'], newText=edit['newText']))
    if len(result) > 256: raise ToolFailed('edit-count-limit')
    return result

def metals(observed):
    lsp = Rpc(request['tool'])
    try:
        initialized = lsp.call('initialize', dict(processId=os.getpid(), rootUri=root.as_uri(),
            workspaceFolders=[dict(uri=root.as_uri(), name='cncf-preview')],
            initializationOptions=dict(statusBarProvider='off', isHttpEnabled=False),
            capabilities=dict(general=dict(positionEncodings=['utf-16']), workspace=dict(applyEdit=False, workspaceEdit=dict(documentChanges=True)),
                textDocument=dict(codeAction=dict(codeActionLiteralSupport=dict(codeActionKind=dict(valueSet=['quickfix'])))))))
        capabilities = initialized.get('capabilities', {})
        if capabilities.get('positionEncoding', 'utf-16') != 'utf-16' or not capabilities.get('codeActionProvider'):
            raise Unavailable('metals-capabilities-unavailable')
        version = initialized.get('serverInfo', {}).get('version')
        if not isinstance(version, str): raise Unavailable('metals-version-unavailable')
        lsp.notify('initialized', {})
        # The sole provisioned BSP connection is explicit and local; no build import command is admitted.
        lsp.call('workspace/executeCommand', dict(command='build-connect', arguments=[]))
        targets = lsp.call('workspace/executeCommand', dict(command='list-build-targets', arguments=[]))
        if not isinstance(targets, list) or targets.count(request['buildTarget']) != 1:
            raise Unavailable('metals-build-target-not-ready')
        uri = (root / request['source']).as_uri()
        lsp.notify('textDocument/didOpen', dict(textDocument=dict(uri=uri, languageId='scala', version=1, text=source(request['source']))))
        diagnostic = {key: value for key, value in request['diagnostic'].items() if value is not None}
        actions = lsp.call('textDocument/codeAction', dict(textDocument=dict(uri=uri), range=diagnostic['range'],
            context=dict(diagnostics=[diagnostic], only=['quickfix'])))
        if actions is None: actions = []
        if not isinstance(actions, list) or len(actions) > 64: raise ToolFailed('invalid-code-actions')
        proposed = []
        unsupported = False
        for action in actions:
            if not isinstance(action, dict): raise ToolFailed('invalid-code-action')
            if action.get('disabled'): continue
            if 'edit' not in action and 'data' in action:
                action = lsp.call('codeAction/resolve', action)
            if 'edit' not in action:
                unsupported = True
                continue
            changes = edits(action['edit'])
            if changes: proposed.append(dict(title=action['title'], kind=action.get('kind'), edits=changes))
        if proposed: return dict(status='proposed', reason='bounded-code-actions', engineVersion=version, actions=proposed)
        if unsupported: return dict(status='unavailable', reason='command-only-actions-not-executed', engineVersion=version)
        return dict(status='empty', reason='no-code-actions', engineVersion=version)
    finally: lsp.shutdown('shutdown', 'exit')

def protobuf_fields(data):
    def varint(index):
        value = 0
        for shift in range(0, 70, 7):
            if index >= len(data): raise ToolFailed('malformed-semanticdb')
            byte = data[index]; index += 1
            value |= (byte & 127) << shift
            if byte < 128: return value, index
        raise ToolFailed('malformed-semanticdb')
    index = 0
    while index < len(data):
        key, index = varint(index)
        kind = key & 7
        if key >> 3 == 0: raise ToolFailed('malformed-semanticdb')
        if kind == 0: value, index = varint(index)
        elif kind in (1, 5):
            size = 8 if kind == 1 else 4
            value = data[index:index+size]; index += size
        elif kind == 2:
            size, index = varint(index)
            value = data[index:index+size]; index += size
        else: raise ToolFailed('malformed-semanticdb')
        if index > len(data): raise ToolFailed('malformed-semanticdb')
        yield key >> 3, value

def semanticdb():
    selection = request['semanticDb']
    if selection is None: raise Ineligible('semanticdb-required')
    path = path_for(selection['path'])
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != selection['sha256']: raise ToolFailed('stale-semanticdb-bytes')
    documents = [value for field, value in protobuf_fields(data) if field == 1]
    matching = []
    for document in documents:
        fields = list(protobuf_fields(document))
        if [value for field, value in fields if field == 1] != [4]: raise Ineligible('unsupported-semanticdb-schema')
        values = {key: [value for field, value in fields if field == key] for key in (2, 3, 4)}
        if len(values[2]) != 1: raise ToolFailed('semanticdb-document-uri')
        uri = values[2][0].decode('utf-8')
        if urllib.parse.unquote(uri) != request['source']: continue
        text = source(request['source'])
        md5 = hashlib.md5(text.encode('utf-8')).hexdigest()
        hastext = len(values[3]) == 1 and values[3][0].decode('utf-8') == text
        hasmd5 = len(values[4]) == 1 and values[4][0].decode('ascii').lower() == md5
        if not (hastext or hasmd5) or (values[3] and not hastext) or (values[4] and not hasmd5) or len(values[3]) > 1 or len(values[4]) > 1:
            raise Ineligible('stale-semanticdb-source')
        matching.append(uri)
    if len(matching) != 1: raise Ineligible('semanticdb-source-not-unique')
    parts = path.parts
    try: marker = parts.index('META-INF')
    except ValueError: raise Ineligible('semanticdb-layout')
    if parts[marker + 1] != 'semanticdb': raise Ineligible('semanticdb-layout')
    return str(pathlib.Path(*parts[:marker]))

def scalafix(observed):
    semantic = semanticdb() if request['semantic'] else None
    code, version = bounded_run(request['tool'] + ['--version'])
    if code != 0 or not version.strip(): raise Unavailable('scalafix-version-unavailable')
    args = ['--rules', request['rule'], '--stdout', '--scala-version', observed['scalaVersion'],
        '--files', str(root / request['source'])]
    # Keep the compiler binary version separate from its effective source dialect.
    # Repeated equals-form values preserve each exact BSP option, including leading '-'.
    args += ['--scalac-options=' + option for option in observed['compilerOptions']]
    if semantic:
        args += ['--semanticdb-targetroots', semantic, '--classpath', os.pathsep.join(observed['classpath'])]
    code, output = bounded_run(request['tool'] + args)
    if code != 0: return dict(status='failed', reason='scalafix-nonzero', engineVersion=version.strip(), rule=request['rule'])
    original = source(request['source'])
    changed = output != original
    preview = dict(path=request['source'], sourceSha256=request['sources'][request['source']],
        disposition='changed' if changed else 'unchanged', proposedText=output if changed else None)
    return dict(status='proposed' if changed else 'empty', reason='scalafix-preview',
        engineVersion=version.strip(), rule=request['rule'], files=[preview])

formatter_source = r'''
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.io.*;
import java.lang.reflect.*;
import java.util.Base64;
class CncfScalafmtPreview {
  public static void main(String[] args) throws Exception {
    PrintStream protocol = System.out;
    System.setOut(System.err);
    final String[] version = {""};
    Class<?> api = Class.forName("org.scalafmt.interfaces.Scalafmt");
    Class<?> reporter = Class.forName("org.scalafmt.interfaces.ScalafmtReporter");
    Object listener = Proxy.newProxyInstance(reporter.getClassLoader(), new Class<?>[]{reporter}, (proxy, method, values) -> {
      switch (method.getName()) {
        case "parsedConfig": version[0] = (String)values[1]; return null;
        case "error":
          // formatOrError reports a parse failure before returning its typed error.
          // Retain diagnostics without interrupting that return path.
          System.err.println("formatter-diagnostic: " + values[0]);
          for (int i = 1; i < values.length; i++) {
            if (values[i] instanceof Throwable) ((Throwable)values[i]).printStackTrace(System.err);
            else System.err.println(String.valueOf(values[i]));
          }
          return null;
        case "downloadWriter": return new PrintWriter(System.err);
        case "downloadOutputStreamWriter": return new OutputStreamWriter(System.err);
        case "toString": return "CNCF preview reporter";
        case "hashCode": return System.identityHashCode(proxy);
        case "equals": return proxy == values[0];
        default: return null;
      }
    });
    Object engine = api.getMethod("create", ClassLoader.class).invoke(null, api.getClassLoader());
    engine = api.getMethod("withReporter", reporter).invoke(engine, listener);
    engine = api.getMethod("withRespectProjectFilters", boolean.class).invoke(engine, true);
    Object session = api.getMethod("createSession", Path.class).invoke(engine, Paths.get(args[0]));
    Class<?> sessionapi = Class.forName("org.scalafmt.interfaces.ScalafmtSession");
    Path file = Paths.get(args[1]);
    String status, output = "";
    if ((boolean)sessionapi.getMethod("isGitOnly").invoke(session)) status = "ineligible";
    else if (!(boolean)sessionapi.getMethod("matchesProjectFilters", Path.class).invoke(session, file)) status = "excluded";
    else {
      String input = Files.readString(file, StandardCharsets.UTF_8);
      Object result = sessionapi.getMethod("formatOrError", Path.class, String.class).invoke(session, file, input);
      Class<?> resultapi = Class.forName("org.scalafmt.interfaces.ScalafmtResult");
      Throwable error = (Throwable)resultapi.getField("exception").get(result);
      if (error != null) status = "parse-error";
      else { output = (String)resultapi.getField("value").get(result); status = output.equals(input) ? "unchanged" : "changed"; }
    }
    api.getMethod("clear").invoke(engine);
    Base64.Encoder encoder = Base64.getEncoder();
    protocol.println("CNCF-FMT-V1\t" + status + "\t" + encoder.encodeToString(version[0].getBytes(StandardCharsets.UTF_8)) + "\t" + encoder.encodeToString(output.getBytes(StandardCharsets.UTF_8)));
  }
}
'''

def scalafmt():
    configuration = path_for(request['configuration'])
    if hashlib.sha256(configuration.read_bytes()).hexdigest() != request['configurationSha256']: raise ToolFailed('stale-formatter-configuration')
    helper = area / 'CncfScalafmtPreview.java'
    helper.write_text(formatter_source, encoding='utf-8')
    previews = []
    versions = set()
    for name in request['files']:
        source(name)
        code, output = bounded_run(request['tool'] + [str(helper), str(configuration), str(root / name)])
        if code != 0: return dict(status='failed', reason='formatter-engine-failure', configurationSha256=request['configurationSha256'])
        fields = output.rstrip('\n').split('\t')
        if len(fields) != 4 or fields[0] != 'CNCF-FMT-V1': raise ToolFailed('invalid-formatter-result')
        status = fields[1]
        if status == 'ineligible': raise Ineligible('formatter-git-only-requires-original-git-state')
        if status not in ('excluded', 'unchanged', 'changed', 'parse-error'): raise ToolFailed('invalid-formatter-disposition')
        version = base64.b64decode(fields[2], validate=True).decode('utf-8')
        if not version: raise Unavailable('formatter-version-unavailable')
        versions.add(version)
        formatted = base64.b64decode(fields[3], validate=True).decode('utf-8')
        previews.append(dict(path=name, sourceSha256=request['sources'][name], disposition=status,
            proposedText=formatted if status == 'changed' else None))
    if len(versions) != 1: raise ToolFailed('inconsistent-formatter-version')
    failed = any(value['disposition'] == 'parse-error' for value in previews)
    changed = any(value['disposition'] == 'changed' for value in previews)
    return dict(status='failed' if failed else ('proposed' if changed else 'empty'), reason='formatter-preview',
        engineVersion=next(iter(versions)), files=previews, configurationSha256=request['configurationSha256'])

result = dict(schema='cncf.scala-tool.result.v1', digest=request['digest'], operation=request['operation'],
    status='failed', reason='uninitialized', engineVersion=None, project=None, actions=[], files=[], rule=None,
    configurationSha256=request.get('configurationSha256'))
if request['operation'] == 'scalafix-preview': result['rule'] = request['rule']
try:
    if request['operation'] == 'scalafmt-preview': result.update(scalafmt())
    else:
        observed = project()
        result['project'] = observed
        result.update(metals(observed) if request['operation'] == 'metals-code-actions' else scalafix(observed))
except Ineligible as error: result.update(status='ineligible', reason=str(error))
except Unavailable as error: result.update(status='unavailable', reason=str(error))
except (TimeoutError, queue.Empty, subprocess.TimeoutExpired): result.update(status='timed-out', reason='tool-protocol-timeout')
except Exception: result.update(status='failed', reason='tool-protocol-failure')
finally:
    for child in reversed(children):
        try: close(child)
        except Exception: result.update(status='failed', reason='tool-shutdown-incomplete')
    for rpc in reversed(rpcs):
        try: rpc.finish()
        except Exception: result.update(status='failed', reason='tool-shutdown-incomplete')
encoded = json.dumps(result, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
if len(encoded) > limit: raise ToolFailed('proposal-output-limit')
sys.stdout.buffer.write(encoded + b'\n')
sys.stdout.buffer.flush()
"""
}
