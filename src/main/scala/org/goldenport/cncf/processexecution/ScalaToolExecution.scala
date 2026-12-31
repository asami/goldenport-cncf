/**
 * @since   Dec. 11, 2026
 * @version Dec. 31, 2026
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
  case MetalsCodeActions, ScalafixPreview, ScalafmtPreview, MetalsApply, ScalafixApply, ScalafmtApply, BspTargetDiscovery, ScalafmtEffectivePreview, MetalsPrepare
  def wireName: String = this match {
    case ScalafmtEffectivePreview => "scalafmt-effective-preview"
    case BspTargetDiscovery => "bsp-target-discovery"
    case MetalsCodeActions => "metals-code-actions"
    case ScalafixPreview => "scalafix-preview"
    case ScalafmtPreview => "scalafmt-preview"
    case MetalsApply => "metals-apply"
    case MetalsPrepare => "metals-prepare"
    case ScalafixApply => "scalafix-apply"
    case ScalafmtApply => "scalafmt-apply"
  }
  def isApplication: Boolean = this == MetalsApply || this == ScalafixApply || this == ScalafmtApply
  def usesDirectWorkspace: Boolean = isApplication || this == BspTargetDiscovery || this == ScalafmtEffectivePreview
  private[cncf] def usesProvisionedLauncher: Boolean = usesDirectWorkspace || this == MetalsPrepare
  def previewOperation: ScalaToolOperation = this match {
    case MetalsApply => MetalsCodeActions
    case ScalafixApply => ScalafixPreview
    case ScalafmtApply | ScalafmtEffectivePreview => ScalafmtPreview
    case other => other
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
  private val initialSources: Vector[ScalaToolSourceIdentity],
  private[processexecution] val binding: WorkspaceBinding,
  private[processexecution] val files: Vector[ScalaToolSnapshotFile],
  private[processexecution] val scoped: Option[ScalaToolScopedObservation],
  private[processexecution] val compilerOutputScope: Option[SbtCompilerOutputScope],
  val compilerResourceAudit: Option[ProcessExecutionResult],
  private[processexecution] val compilerConfiguration: Option[SbtCompilerConfiguration]
 ) {
  private val selectedSources = scala.collection.mutable.Map.empty[WorkspaceRelativePath, ScalaToolSourceIdentity]
  private[cncf] def sourceOption(path: WorkspaceRelativePath): Option[ScalaToolSourceIdentity] = synchronized {
    if (path.value == null || !path.value.endsWith(".scala")) None
    else if (scoped.isEmpty) initialSources.find(_.path == path)
    else selectedSources.get(path).orElse {
      ScalaToolWorkspaceSnapshot.inputBytesC(this, path).toOption.map { bytes =>
        val identity = ScalaToolSourceIdentity(path, ScalaToolWorkspaceSnapshot.sha256(bytes))
        selectedSources.update(path, identity)
        identity
      }
    }
  }
  /** Legacy callers may explicitly enumerate sources; direct operations select paths individually. */
  lazy val sources: Vector[ScalaToolSourceIdentity] = if (scoped.isEmpty) initialSources else
    scoped.toVector.flatMap(_.entries).filter(e => e.kind == "file" && e.path.endsWith(".scala"))
      .flatMap(e => WorkspaceRelativePath.parseC(e.path).toOption.flatMap(sourceOption))
  private[processexecution] def this(target: ScalaToolWorkspaceTarget, digest: String,
    sources: Vector[ScalaToolSourceIdentity], binding: WorkspaceBinding, files: Vector[ScalaToolSnapshotFile]) =
    this(target, digest, sources, binding, files, None, None, None, None)

  private[processexecution] def this(target: ScalaToolWorkspaceTarget, digest: String,
    sources: Vector[ScalaToolSourceIdentity], binding: WorkspaceBinding, files: Vector[ScalaToolSnapshotFile],
    scoped: Option[ScalaToolScopedObservation]) =
    this(target, digest, sources, binding, files, scoped, None, None, None)

  private[processexecution] def this(target: ScalaToolWorkspaceTarget, digest: String,
    sources: Vector[ScalaToolSourceIdentity], binding: WorkspaceBinding, files: Vector[ScalaToolSnapshotFile],
    scoped: Option[ScalaToolScopedObservation], outputScope: Option[SbtCompilerOutputScope],
    resourceAudit: Option[ProcessExecutionResult]) =
    this(target, digest, sources, binding, files, scoped, outputScope, resourceAudit, None)
}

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
final case class MetalsPreparationTarget(workspace: ScalaToolWorkspaceReference, profile: String) extends ScalaToolTarget
final case class MetalsCodeActionsTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  selection: ScalaToolProjectSelection, diagnostic: ScalaToolDiagnostic) extends ScalaToolTarget
final case class ScalafixPreviewTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  selection: ScalaToolProjectSelection, diagnostic: ScalaToolDiagnostic, rule: String,
  semanticDb: Option[ScalaToolSemanticDb] = None) extends ScalaToolTarget
sealed trait ScalaToolScalafmtTarget extends ScalaToolTarget {
  def files: Vector[WorkspaceRelativePath]
}
/** The original workspace-file constructor, extractor and copy contract is unchanged. */
final case class ScalafmtPreviewTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  files: Vector[WorkspaceRelativePath], configuration: WorkspaceRelativePath) extends ScalaToolScalafmtTarget

/** Exact resolved UTF-8 input, bound to one physical candidate snapshot and selected preimages. */
final class ScalafmtResolvedConfiguration private[processexecution] (
  val utf8Bytes: Vector[Byte], val sha256: String, val engineVersion: String,
  val sources: Vector[ScalaToolSourceIdentity],
  private[processexecution] val workspace: ScalaToolWorkspaceReference
)
object ScalafmtResolvedConfiguration {
  val MAXIMUM_BYTES: Int = 65536

  def createC(workspace: ScalaToolWorkspaceReference, files: Vector[WorkspaceRelativePath],
    utf8Bytes: Vector[Byte]): Consequence[ScalafmtResolvedConfiguration] = for {
    _ <- if (files.nonEmpty && files.size <= 128 && files.distinct == files &&
      files.forall(path => workspace.sourceOption(path).nonEmpty) && utf8Bytes.nonEmpty && utf8Bytes.size <= MAXIMUM_BYTES)
      Consequence.unit else Consequence.argumentPolicyViolation("configuration", "scala-tool.scalafmt.resolved-input",
        "bounded UTF-8 configuration and exact selected Scala sources", "invalid")
    _ <- ScalaToolWorkspaceSnapshot.verifyC(workspace)
    version <- ScalaToolFormatterConfiguration.versionC(utf8Bytes, requireResolved = true)
  } yield new ScalafmtResolvedConfiguration(utf8Bytes, ScalaToolWorkspaceSnapshot.sha256(utf8Bytes), version,
    files.map(path => workspace.sourceOption(path).get), workspace)

  private[cncf] def verifyC(target: ScalafmtEffectivePreviewTarget): Consequence[Unit] = {
    val configuration = target.configuration
    if (configuration.utf8Bytes.nonEmpty && configuration.utf8Bytes.size <= MAXIMUM_BYTES &&
      (configuration.workspace eq target.workspace) &&
      configuration.sources == target.files.flatMap(path => target.workspace.sourceOption(path)) &&
      ScalaToolWorkspaceSnapshot.sha256(configuration.utf8Bytes) == configuration.sha256)
      ScalaToolFormatterConfiguration.versionC(configuration.utf8Bytes, requireResolved = true).flatMap { version =>
        if (version == configuration.engineVersion) Consequence.unit
        else Consequence.stateConflict("Resolved formatter version changed since selection")
      }
    else Consequence.stateConflict("Resolved formatter configuration belongs to another candidate or source selection")
  }
}
final case class ScalafmtEffectivePreviewTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  files: Vector[WorkspaceRelativePath], configuration: ScalafmtResolvedConfiguration) extends ScalaToolScalafmtTarget

private[cncf] object ScalaToolFormatterConfiguration {
  def versionC(bytes: Vector[Byte], requireResolved: Boolean = false): Consequence[String] = try {
    val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toArray)).toString
    val includer = new com.typesafe.config.ConfigIncluder with com.typesafe.config.ConfigIncluderFile
      with com.typesafe.config.ConfigIncluderURL with com.typesafe.config.ConfigIncluderClasspath {
      def withFallback(fallback: com.typesafe.config.ConfigIncluder): com.typesafe.config.ConfigIncluder = this
      private def _reject(): Nothing = throw new IllegalArgumentException("Formatter includes are not resolved input")
      def include(context: com.typesafe.config.ConfigIncludeContext, what: String): com.typesafe.config.ConfigObject = _reject()
      def includeFile(context: com.typesafe.config.ConfigIncludeContext, file: java.io.File): com.typesafe.config.ConfigObject = _reject()
      def includeURL(context: com.typesafe.config.ConfigIncludeContext, url: java.net.URL): com.typesafe.config.ConfigObject = _reject()
      def includeResources(context: com.typesafe.config.ConfigIncludeContext, resource: String): com.typesafe.config.ConfigObject = _reject()
    }
    val parsed = com.typesafe.config.ConfigFactory.parseString(text,
      com.typesafe.config.ConfigParseOptions.defaults().setIncluder(includer))
    if (requireResolved && !parsed.isResolved) throw new IllegalArgumentException("Formatter input contains substitutions")
    val settings = parsed.resolve(com.typesafe.config.ConfigResolveOptions.noSystem())
    val version = settings.getString("version")
    if (version.matches("[0-9][A-Za-z0-9.+-]{0,127}") && settings.entrySet().asScala.forall(entry =>
      !entry.getKey.endsWith(".version") || entry.getValue.unwrapped() == version)) Consequence.success(version)
    else Consequence.configurationInvalid("Formatter configuration must pin one engine version")
  } catch { case NonFatal(_) => Consequence.configurationInvalid("Formatter configuration requires bounded valid UTF-8 HOCON without includes or unresolved substitutions") }
}

/** Read-only discovery does not require the caller to guess a BSP display name. */
final case class ScalaToolBspDiscoveryTarget(workspace: ScalaToolWorkspaceReference, profile: String,
  source: WorkspaceRelativePath) extends ScalaToolTarget

enum ScalaToolBspDiscoveryDisposition {
  case Unique, Absent, Ambiguous, Unavailable, Stale, Failed, TimedOut, Unverified
}
final case class ScalaToolBspTargetEvidence(buildTargetUri: String, displayName: String,
  sourceSet: ScalaToolSourceSet, scalaVersion: String, compilerOptions: Vector[String], classpath: Vector[String])
/** Runtime-created selection, bound to the exact physical workspace, input inventory and BSP evidence. */
final class ScalaToolBspTargetSelection private[cncf] (
  val target: ScalaToolBspDiscoveryTarget, val source: ScalaToolSourceIdentity,
  val sourceUri: String, val evidence: ScalaToolBspTargetEvidence
) {
  def metalsTargetC(diagnostic: ScalaToolDiagnostic): Consequence[ScalaToolDiscoveredMetalsTarget] =
    ScalaToolWorkspaceSnapshot.verifyC(target.workspace).map(_ => new ScalaToolDiscoveredMetalsTarget(this, diagnostic))
}
final class ScalaToolDiscoveredMetalsTarget private[cncf] (
  val selection: ScalaToolBspTargetSelection, val diagnostic: ScalaToolDiagnostic
) extends ScalaToolTarget {
  def workspace: ScalaToolWorkspaceReference = selection.target.workspace
  def profile: String = selection.target.profile
  private[cncf] def metalsTarget: MetalsCodeActionsTarget = MetalsCodeActionsTarget(workspace, profile,
    ScalaToolProjectSelection(selection.source.path, selection.evidence.displayName, selection.evidence.sourceSet), diagnostic)
}
final case class ScalaToolBspDiscoveryObservation(target: ScalaToolBspDiscoveryTarget,
  disposition: ScalaToolBspDiscoveryDisposition, reason: String, source: ScalaToolSourceIdentity,
  sourceUri: String, candidates: Vector[ScalaToolBspTargetEvidence], selection: Option[ScalaToolBspTargetSelection])

/** Separate write intent: preview targets and grants never authorize application. */
final case class ScalaToolApplyTarget(tool: ScalaToolTarget, authorizedPaths: Vector[WorkspaceRelativePath],
  actionTitle: Option[String] = None) extends ScalaToolTarget {
  def workspace: ScalaToolWorkspaceReference = tool.workspace
  def profile: String = tool.profile
}
final case class ScalaToolFileEffect(path: WorkspaceRelativePath, originalBytes: Option[Vector[Byte]],
  originalSha256: Option[String], postSha256: Option[String], appliedDiff: String)
/** A known preimage whose post-state could not be read; absence is never inferred from a read failure. */
final case class ScalaToolUnobservedFile(path: WorkspaceRelativePath, originalBytes: Vector[Byte], originalSha256: String)
/** The constructor is runtime-owned; original bytes remain available even after WorkArea disposal. */
final class ScalaToolEffectReceipt private[cncf] (
  val target: ScalaToolApplyTarget, val operation: ScalaToolOperation,
  val changes: Vector[ScalaToolFileEffect], val complete: Boolean,
  private[cncf] val binding: WorkspaceBinding,
  val unobservedFiles: Vector[ScalaToolUnobservedFile] = Vector.empty
)
enum ScalaToolRestorationDisposition { case Restored, NoChange, Conflict, Uncertain }
final case class ScalaToolRestorationResult(disposition: ScalaToolRestorationDisposition,
  restoredPaths: Vector[WorkspaceRelativePath], conflictPaths: Vector[WorkspaceRelativePath])

private[cncf] object ScalaToolTargets {
  def underlying(target: ScalaToolTarget): ScalaToolTarget = target match {
    case t: ScalaToolApplyTarget => underlying(t.tool)
    case t: ScalaToolDiscoveredMetalsTarget => t.metalsTarget
    case other => other
  }
}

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
/** Effective dialect inputs passed to the CLI; compiler options retain source-dialect overrides. */
final case class ScalaToolDialectEvidence(scalaVersion: String, compilerOptions: Vector[String])
/** Parsed and source-matched SemanticDB, retained independently of the subsequent source edit. */
final case class ScalaToolVerifiedSemanticDb(identity: ScalaToolSemanticDb, targetRoot: String,
  documentUri: String, sourceMd5: String)
/** Present only after the selected CLI invocation returned an actual process receipt. */
final case class ScalaToolScalafixInputEvidence(rule: String, dialect: ScalaToolDialectEvidence,
  classpath: Vector[String], semanticDb: Option[ScalaToolVerifiedSemanticDb], termination: ProcessExecutionTermination)
/** Input context observed on the admitted physical worktree before any source edit. */
final case class ScalaToolDirectInputEvidence(workspace: ScalaToolWorkspaceTarget, workspaceRoot: String,
  workspaceDigest: String, source: ScalaToolSourceIdentity, sourceUri: String,
  buildTarget: ScalaToolBspTargetEvidence, scalafix: Option[ScalaToolScalafixInputEvidence] = None)
final case class ScalaToolFilePreview(path: WorkspaceRelativePath, disposition: String,
  sourceSha256: String, proposedText: Option[String])
final case class ScalaToolObservation(disposition: ScalaToolDisposition, reason: String,
  engineVersion: Option[String] = None, project: Option[ScalaToolProjectEvidence] = None,
  actions: Vector[ScalaToolCodeAction] = Vector.empty, files: Vector[ScalaToolFilePreview] = Vector.empty,
  rule: Option[String] = None, configurationSha256: Option[String] = None)
/** The original four-field preview constructor, extractor and copy contract is retained. */
case class ScalaToolExecutionResult(target: ScalaToolTarget, operation: ScalaToolOperation,
  processResult: ProcessExecutionResult, observation: ScalaToolObservation) {
  def targetDiscovery: Option[ScalaToolBspDiscoveryObservation] = None
  def directInputEvidence: Option[ScalaToolDirectInputEvidence] = None
  def effectReceipt: Option[ScalaToolEffectReceipt] = None
  def processReceipts: Vector[ProcessExecutionResult] = Vector(processResult)
  def protocolFailure: Option[Conclusion] = None
  def workspaceComparisonFailure: Option[Conclusion] = None
}
private[cncf] final class ScalaToolDirectPreviewExecutionResult(target: ScalaToolTarget, operation: ScalaToolOperation,
  processResult: ProcessExecutionResult, observation: ScalaToolObservation,
  override val processReceipts: Vector[ProcessExecutionResult], override val protocolFailure: Option[Conclusion])
  extends ScalaToolExecutionResult(target, operation, processResult, observation)
private[cncf] final class ScalaToolDiscoveryExecutionResult(target: ScalaToolBspDiscoveryTarget,
  processResult: ProcessExecutionResult, observation: ScalaToolObservation,
  discovery: ScalaToolBspDiscoveryObservation, override val processReceipts: Vector[ProcessExecutionResult],
  override val protocolFailure: Option[Conclusion], override val workspaceComparisonFailure: Option[Conclusion])
  extends ScalaToolExecutionResult(target, ScalaToolOperation.BspTargetDiscovery, processResult, observation) {
  override val targetDiscovery: Option[ScalaToolBspDiscoveryObservation] = Some(discovery)
}
private[cncf] final class ScalaToolAppliedExecutionResult(target: ScalaToolTarget, operation: ScalaToolOperation,
  processResult: ProcessExecutionResult, observation: ScalaToolObservation, receipt: ScalaToolEffectReceipt,
  override val processReceipts: Vector[ProcessExecutionResult] = Vector.empty,
  override val protocolFailure: Option[Conclusion] = None,
  override val directInputEvidence: Option[ScalaToolDirectInputEvidence] = None)
  extends ScalaToolExecutionResult(target, operation, processResult, observation) {
  override val effectReceipt: Option[ScalaToolEffectReceipt] = Some(receipt)
}
object ScalaToolExecutionResult {
  private[cncf] def withEffects(target: ScalaToolTarget, operation: ScalaToolOperation,
    processResult: ProcessExecutionResult, observation: ScalaToolObservation,
    effects: Option[ScalaToolEffectReceipt]): ScalaToolExecutionResult = effects match {
    case Some(receipt) => new ScalaToolAppliedExecutionResult(target, operation, processResult, observation, receipt)
    case None => ScalaToolExecutionResult(target, operation, processResult, observation)
  }
}

enum ScalaToolExecutionAttempt {
  case Observed(result: ScalaToolExecutionResult)
  case AdmissionRejected(target: ScalaToolTarget, operation: ScalaToolOperation, conclusion: Conclusion)
  case Uncertain(target: ScalaToolTarget, operation: ScalaToolOperation, conclusion: Conclusion)
  /** No terminal result is invented when an invoked process has unavailable evidence. */
  case UncertainEffects(target: ScalaToolApplyTarget, operation: ScalaToolOperation, conclusion: Conclusion,
    effectReceipt: ScalaToolEffectReceipt, processReceipts: Vector[ProcessExecutionResult])
  case DiscoveryNotStarted(observation: ScalaToolBspDiscoveryObservation, conclusion: Conclusion)
}

private[cncf] final case class ScalaToolSnapshotFile(path: String, bytes: Vector[Byte], sha256: String)

/** A metadata guard is an effect signal, not proof of the contents of unselected files. */
private[cncf] final case class ScalaToolScopedEntry(path: String, kind: String, fileKey: String,
  size: Long, modified: String, changed: String, contentSha256: Option[String])
private[cncf] final case class ScalaToolScopedObservation(entries: Vector[ScalaToolScopedEntry], digest: String,
  trackedPaths: Option[Set[String]], historicalBsp: Boolean = false, strictBsp: Boolean = false,
  metalsMetaBuild: Boolean = false) {
  def trackingKnown: Boolean = trackedPaths.isDefined
}
private[processexecution] enum ScalaToolWorkspaceComparison {
  case Unchanged
  case Changed(conclusion: Conclusion)
}
private[cncf] final case class ScalaToolRule(identity: String, semantic: Boolean)
private[cncf] final case class ScalaToolProgramMetadata(binding: WorkspaceBinding,
  declaration: ScalaToolRuntimeDeclaration, target: Option[ScalaToolTarget] = None,
  input: Vector[Byte] = Vector.empty,
  metalsTemplates: MetalsPreparation.TemplateCache = new MetalsPreparation.TemplateCache)
private[cncf] final case class PreparedScalaToolProgram(definition: ProcessProgramDefinition,
  declaration: ScalaToolRuntimeDeclaration) {
  def bindC(binding: WorkspaceBinding): Consequence[ProcessProgramDefinition] =
    Consequence.success(ProcessProgramDefinition.bindPrepared(definition,
      scalaTool = Some(ScalaToolProgramMetadata(binding, declaration))))
}

private[cncf] object ScalaToolWorkspaceSnapshot {
  private val _maximum_files = 16384
  private val _maximum_bytes = 64L * 1024L * 1024L
  private val _maximum_scoped_entries = 65536
  private val _maximum_output_baseline_bytes = 8 * 1024 * 1024
  private val _output_scope_parser = JawnParser(allowDuplicateKeys = false)
  private val _v7_observation_domain = "cncf.scala-tool.scoped-observation.v7\u0000"
  private val _current_observation_domain = "cncf.scala-tool.scoped-observation.v9\u0000"
  private[processexecution] val bspOutputDirectory = ".bsp"
  private[processexecution] val metalsMetaBuildOutputDirectory = "project/project/project/target"
  private[processexecution] def hasMetalsMetaBuild(observation: ScalaToolScopedObservation): Boolean =
    observation.trackingKnown && Vector("project/metals.sbt", "project/project/metals.sbt").forall(name =>
      observation.entries.exists(entry => entry.path == name && entry.kind == "file"))

  private val _generated_directories = Set("target", "project/target", "project/project/target",
    ".metals", ".bloop", ".scala-build")
  private val _non_display_path_categories = Set(Character.FORMAT.toInt, Character.LINE_SEPARATOR.toInt,
    Character.PARAGRAPH_SEPARATOR.toInt)
  private final class ScopedLimit(val reason: String) extends RuntimeException(reason)
  private final class ScopedUnavailable(val reason: String) extends RuntimeException(reason)
  private val _omitted = Set(".git", "target", ".metals", ".bloop", ".scala-build")

  def sha256(bytes: Vector[Byte]): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes.toArray).iterator.map(b => f"${b & 255}%02x").mkString

  private def _admit_c(context: ExecutionContext, target: ScalaToolWorkspaceTarget): Consequence[WorkspaceBinding] = for {
    _ <- if (target != null && target.candidate != null && target.candidate.nonEmpty &&
      target.candidate.length <= 512 && !target.candidate.exists(_.isControl)) Consequence.unit
      else Consequence.argumentFormatError("candidate", "retained candidate identity", "invalid")
    _ <- WorkspaceId.parseC(target.workspaceId.value)
    workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- workspace.admitC(context.cncfCore.scope, target.workspaceId, WorkspacePermission.Manage)
  } yield binding

  def bindC(context: ExecutionContext, target: ScalaToolWorkspaceTarget): Consequence[ScalaToolWorkspaceReference] = for {
    binding <- _admit_c(context, target)
    observation <- scopedObservationC(binding)
  } yield new ScalaToolWorkspaceReference(target, observation.digest, Vector.empty, binding, Vector.empty, Some(observation))

  def bindCompilerEvidenceC(context: ExecutionContext, target: ScalaToolWorkspaceTarget, evidence: SbtCompilerEvidence,
    process: ProcessExecutionResult): Consequence[ScalaToolWorkspaceReference] = for {
    binding <- _admit_c(context, target)
    encoded <- Consequence(SbtCompilerEvidence.encode(evidence))
    retained <- SbtCompilerEvidence.decodeRetainedC(encoded, process)
    receiptWorkspace <- WorkspaceId.parseC(retained.workspaceId)
    root <- binding.workingDirectoryC
    _ <- if (root.toString == retained.workspaceRoot) Consequence.unit
      else Consequence.stateConflict("Compiler evidence belongs to a different physical workspace")
    _ <- SbtCompilerEvidence.verifyWorkspaceC(context, receiptWorkspace, retained)
    historicalBsp = SbtCompilerCapture.historicalBsp(retained.invocationId)
    observation <- retained.outputScope.fold(
      if (historicalBsp) scopedObservationV7C(binding)
      else if (SbtCompilerCapture.strictBsp(retained)) compilerPreparationObservationC(binding).map(_.copy(strictBsp = true))
      else scopedObservationC(binding))(outputObservationC(binding, _, historicalBsp,
        SbtCompilerCapture.metalsMetaBuild(retained.invocationId)))
    _ <- if (observation.digest == retained.candidateDigest ||
      (retained.outputScope.isEmpty && !SbtCompilerCapture.requiresExactScopedDigest(retained.invocationId))) Consequence.unit
      else Consequence.stateConflict("Compiler evidence candidate changed during Scala tool binding")
  } yield new ScalaToolWorkspaceReference(target, observation.digest, Vector.empty, binding, Vector.empty,
    Some(observation), retained.outputScope, None, retained.configurations.headOption)

  private[cncf] def confirmCompilerResourcesC(reference: ScalaToolWorkspaceReference,
    auditedResourceAbsolutePaths: Vector[String], result: ProcessExecutionResult): Consequence[ScalaToolWorkspaceReference] = for {
    scope <- reference.compilerOutputScope.map(Consequence.success).getOrElse(
      _scoped_unavailable("missing-compiler-resource-audit-scope"))
    observation <- reference.scoped.map(Consequence.success).getOrElse(
      _scoped_unavailable("missing-compiler-resource-audit-observation"))
    _ <- if (result.termination == ProcessExecutionTermination.Exited(0)) Consequence.unit
      else _scoped_unavailable("compiler-resource-audit-did-not-complete")
    root <- reference.binding.workingDirectoryC
    _ <- _confirm_audited_resources_c(root, scope, observation, auditedResourceAbsolutePaths)
    _ <- verifyC(reference)
  } yield new ScalaToolWorkspaceReference(reference.target, reference.digest, Vector.empty, reference.binding, reference.files,
    reference.scoped, reference.compilerOutputScope, Some(result), reference.compilerConfiguration)

  private def _confirm_audited_resources_c(root: Path, scope: SbtCompilerOutputScope,
    observation: ScalaToolScopedObservation, paths: Vector[String]): Consequence[Unit] = try {
    val outputs = (scope.outputDirectories ++ Option.when(!observation.historicalBsp)(bspOutputDirectory)).map(root.resolve(_))
    val protecteddirs = scope.protectedDirectories.map(root.resolve(_))
    val retainedfiles = observation.entries.iterator.filter(_.kind == "file").map(e => root.resolve(e.path)).toSet
    val covered = paths.forall { value =>
      val path = Path.of(value)
      require(path.isAbsolute && path.normalize() == path)
      if (!path.startsWith(root)) {
        if (SbtCompilerCapture.canonicalPath(path) != path)
          throw new ScopedUnavailable("compiler-resource-audit-path-unavailable")
        true
      } else {
        val (checked, present) = ScalaToolLocalPaths.compilerScopePathC(root, path.toUri.toString, None)
          .toOption.getOrElse(throw new ScopedUnavailable("compiler-resource-audit-path-unavailable"))
        val related = outputs.filter(output => checked.startsWith(output) ||
          (present.contains(true) && output.startsWith(checked)))
        related.forall { output =>
          val guarded = if (checked.startsWith(output)) checked else output
          protecteddirs.exists(guarded.startsWith(_)) || (present.contains(false) && retainedfiles.contains(checked))
        }
      }
    }
    if (covered) Consequence.unit else _scoped_unavailable("compiler-output-resource-unprotected")
  } catch {
    case e: ScopedUnavailable => _scoped_unavailable(e.reason)
    case NonFatal(_) => _scoped_unavailable("compiler-resource-audit-path-unavailable")
  }

  def digest(files: Vector[ScalaToolSnapshotFile]): String = sha256(files.flatMap(x =>
    (x.path + "\u0000" + x.sha256 + "\n").getBytes(UTF_8).toVector))

  /**
   * Direct-workspace observation. It does not retain file bodies or follow links.
   * A nested Git checkout is an ownership boundary. Only selected source and
   * build-control classes are read; all other regular files contribute metadata.
   * Failure to obtain stable identity or ctime is a rejection, not an empty guard.
   */
  def scopedObservationV2C(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = true)

  def scopedObservationV3C(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false, historical = true)

  def scopedObservationV4C(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false, v4 = true)

  def scopedObservationV5C(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false, v5 = true)

  def scopedObservationV6C(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false, v6 = true)

  def scopedObservationV7C(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false)

  private[cncf] def compilerPreparationObservationC(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false, historicalBsp = false)

  def scopedObservationC(binding: WorkspaceBinding): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false, historicalBsp = false, transientBsp = true)

  private[cncf] def scopedObservationWithLimitsC(binding: WorkspaceBinding, entries: Int, controlBytes: Long): Consequence[ScalaToolScopedObservation] =
    _scopedObservationC(binding, legacy = false, entryLimit = entries, controlLimit = controlBytes,
      historicalBsp = false, transientBsp = true)

  private def _scopedObservationC(binding: WorkspaceBinding, legacy: Boolean, historical: Boolean = false, v4: Boolean = false, v5: Boolean = false, v6: Boolean = false,
    entryLimit: Int = _maximum_scoped_entries, controlLimit: Long = _maximum_bytes,
    historicalBsp: Boolean = true, transientBsp: Boolean = false): Consequence[ScalaToolScopedObservation] =
    binding.workingDirectoryC.flatMap { root => try {
      val entries = Vector.newBuilder[ScalaToolScopedEntry]
      var count = 0
      var controlBytes = 0L
      val current = !legacy && !historical && !v4
      val tracked = if (current) _trackedPaths(root) else Some(Set.empty[String])
      val trackedKeys = tracked.map(_.map(_tracking_key))
      val modulePrefixes = _tracked_modules(trackedKeys)
      def transientBspFile(name: String): Boolean =
        name.startsWith(bspOutputDirectory + "/") && !_generated_input(name, current = true) &&
          trackedKeys.exists(!_.contains(_tracking_key(name)))
      // Only the observed sbt stream leaves in a single top-level module are
      // content guarded. Unknown index membership never grants this exception.
      val moduleStreamLeaves = Set(
        "target/streams/compile/externalDependencyClasspath/_global/streams/export",
        "target/streams/compile/managedClasspath/_global/streams/export",
        "target/streams/compile/unmanagedClasspath/_global/streams/export",
        "target/streams/compile/unmanagedJars/_global/streams/export",
        "target/streams/_global/ivyConfiguration/_global/streams/out")
      def stableModuleStream(name: String): Boolean = {
        val slash = name.indexOf('/')
        if (slash <= 0) false
        else {
          val module = name.substring(0, slash)
          module != "target" && module != "project" && !module.startsWith(".") &&
            moduleStreamLeaves(name.substring(slash + 1)) &&
            trackedKeys.exists(keys => !keys.contains(_tracking_key(name)))
        }
      }
      def record(path: Path, attrs: BasicFileAttributes, kind: String): Unit = {
        count += 1
        if (legacy && count > 65536) throw new IllegalArgumentException("Too many project entries")
        if (current && count > entryLimit) throw new ScopedLimit("scoped-metadata-entry-limit")
        val name = root.relativize(path).iterator().asScala.mkString("/")
        val relative = WorkspaceRelativePath.parseC(name).toOption.getOrElse(throw new ScopedUnavailable("invalid-relative-entry"))
        val key = Option(attrs.fileKey()).map(_.toString).getOrElse(throw new ScopedUnavailable("missing-entry-identity"))
        val changed = Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS).toString
        val stream = current && v6 && kind == "file" && stableModuleStream(name)
        val bspcontrol = name.startsWith(bspOutputDirectory + "/") && (historicalBsp || !transientBspFile(name))
        val control = kind == "file" && (stream || bspcontrol || (legacy &&
          (name.endsWith(".scala") || name.endsWith(".java") || name.endsWith(".sbt") ||
           name.endsWith(".sc") || name.endsWith(".properties") || name == ".scalafmt.conf")))
        if (current && control) {
          if (attrs.size < 0 || attrs.size > controlLimit - controlBytes) throw new ScopedLimit("scoped-control-byte-limit")
          controlBytes += attrs.size
        }
        val content = if (control) Some(_scoped_digest(binding, relative, if (current) attrs.size else _maximum_bytes)) else None
        val after = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        val afterchanged = Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS).toString
        if (Option(after.fileKey()).map(_.toString) != Some(key) || after.size != attrs.size ||
          after.lastModifiedTime != attrs.lastModifiedTime || afterchanged != changed ||
          after.isRegularFile != attrs.isRegularFile || after.isDirectory != attrs.isDirectory ||
          after.isSymbolicLink != attrs.isSymbolicLink) throw new ScopedUnavailable("concurrent-entry-change")
        val directory = kind == "directory" || kind == "git-boundary"
        // Content-identified inputs may be atomically rewritten with identical bytes
        // by build tools. Their kind and digest, not their inode or timestamps, bind
        // the candidate. The reads above still check identity while hashing.
        val identified = content.nonEmpty
        val mode = if (stream) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS).toString else ""
        if (stream) {
          val finalAttrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
          if (Option(finalAttrs.fileKey()).map(_.toString) != Some(key) ||
            finalAttrs.size != attrs.size || finalAttrs.lastModifiedTime != attrs.lastModifiedTime ||
            Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS).toString != changed ||
            Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS).toString != mode)
            throw new ScopedUnavailable("concurrent-entry-change")
        }
        entries += ScalaToolScopedEntry(name, kind, if (stream) key + ":" + mode else if (identified) "" else key,
          if (stream) attrs.size else if (directory || identified) 0L else attrs.size,
          if (directory || identified) "" else attrs.lastModifiedTime.toString,
          if (directory || identified) "" else changed, content)
      }
      def relativeName(path: Path): String = root.relativize(path).iterator().asScala.mkString("/")
      def legacyGeneratedPath(name: String): Boolean = _generated_directories.exists(_at_or_below(name, _))
      // A module is evidenced by tracked conventional inputs, not merely by a
      // directory name. Never treat a target below a source tree as output.
      def generatedPath(name: String): Boolean = if (legacy || historical || v4 || v5 || v6) legacyGeneratedPath(name) else {
        val parts = name.split("/").toVector
        parts.indices.exists { i =>
          val target = parts.take(i + 1).mkString("/")
          _generated_directory(target, modulePrefixes) && Files.isDirectory(root.resolve(target), LinkOption.NOFOLLOW_LINKS)
        }
      }
      Files.walkFileTree(root, new SimpleFileVisitor[Path] {
        override def preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = {
          val name = relativeName(dir)
          if (dir == root) FileVisitResult.CONTINUE
          else if ((legacy || historical) && _omitted(dir.getFileName.toString)) FileVisitResult.SKIP_SUBTREE
          else if (!legacy && !historical && name == ".git") FileVisitResult.SKIP_SUBTREE
          // Generated roots are traversed without following links. Source and build
          // inputs below them remain guarded; transient artifact directories do not.
          else if (current && {
            val marker = dir.resolve(".git")
            if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) true
            else if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) false
            else throw new ScopedUnavailable("indeterminate-nested-git-marker")
          }) {
            if (trackedKeys.isEmpty) throw new ScopedUnavailable("unknown-index-at-nested-git-boundary")
            if (trackedKeys.exists(_.exists(_.startsWith(_tracking_key(name) + "/"))))
              throw new ScopedUnavailable("tracked-input-inside-nested-git-boundary")
            record(dir, attrs, "git-boundary"); FileVisitResult.SKIP_SUBTREE
          }
          else if (!legacy && !historical && generatedPath(name)) FileVisitResult.CONTINUE
          else if (Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) {
            record(dir, attrs, "git-boundary"); FileVisitResult.SKIP_SUBTREE
          } else { record(dir, attrs, "directory"); FileVisitResult.CONTINUE }
        }
        override def visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult = {
          val name = relativeName(path)
          if (!legacy && !historical && !v4 && !v5 && !v6 && !attrs.isRegularFile && !attrs.isSymbolicLink)
            throw new ScopedUnavailable("nonregular-entry")
          val include = if (legacy || historical) !_omitted(path.getFileName.toString)
            else name != ".git" && (!generatedPath(name) || attrs.isSymbolicLink ||
              _generated_input(name, !legacy && !historical && !v4 && !v5 && !v6) ||
              (!v4 && trackedKeys.forall(_.contains(_tracking_key(name)))))
          if (include && !(transientBsp && attrs.isRegularFile && transientBspFile(name))) {
            if (attrs.isSymbolicLink) record(path, attrs, "link")
            else if (attrs.isRegularFile) record(path, attrs, "file")
            else throw new ScopedUnavailable("nonregular-entry")
          }
          FileVisitResult.CONTINUE
        }
      })
      if (!legacy && !historical && !v4 && tracked != _trackedPaths(root))
        throw new ScopedUnavailable("concurrent-tracking-change")
      val collected = entries.result().sortBy(_.path)
      val observed = if (transientBsp) _project_generated(collected, trackedKeys, Vector(bspOutputDirectory), Vector.empty)
        else collected
      val encoded = if (legacy || historical || v4) _entry_encoding(observed) else _observation_encoding(observed, tracked)
      binding.workingDirectoryC.map { _ =>
        val domain = if (legacy) "cncf.scala-tool.scoped-observation.v1\u0000"
          else if (historical) "cncf.scala-tool.scoped-observation.v3\u0000"
          else if (v4) "cncf.scala-tool.scoped-observation.v4\u0000"
          else if (v5) "cncf.scala-tool.scoped-observation.v5\u0000"
          else if (v6) "cncf.scala-tool.scoped-observation.v6\u0000"
          else _preparation_domain(historicalBsp)
        ScalaToolScopedObservation(observed, sha256((domain + encoded).getBytes(UTF_8).toVector), tracked, historicalBsp)
      }
    } catch {
      case e: ScopedLimit => Consequence.argumentPolicyViolation("workspace", "scala-tool.execution." + e.reason,
        "bounded scoped project observation", "exhausted")
      case e: ScopedUnavailable => _scoped_unavailable(e.reason)
      case _: java.nio.file.AccessDeniedException | _: SecurityException => _scoped_unavailable("entry-access-denied")
      case _: java.nio.file.NoSuchFileException => _scoped_unavailable("entry-disappeared")
      case NonFatal(_) => _scoped_unavailable("unavailable")
    } }

  private def _at_or_below(path: String, directory: String): Boolean =
    path == directory || path.startsWith(directory + "/")

  private def _tracking_key(name: String): String = java.text.Normalizer.normalize(name,
    java.text.Normalizer.Form.NFD).toLowerCase(java.util.Locale.ROOT)

  private def _tracked_modules(keys: Option[Set[String]]): Set[String] =
    keys.toVector.flatten.flatMap { key =>
      val parts = key.split("/").toVector
      val source = parts.indexOf("src")
      val fromSource = Option.when(source > 0)(parts.take(source).mkString("/"))
      val fromBuild = Option.when(parts.size > 1 && Set("build.sbt", "build.sc").contains(parts.last))(
        parts.dropRight(1).mkString("/"))
      fromSource.toVector ++ fromBuild
    }.toSet

  private def _module_output(path: String): Boolean = {
    val parts = path.split("/").toVector
    parts.size > 1 && parts.last == "target" &&
      !parts.dropRight(1).exists(p => p == "src" || p == "resources" || p.startsWith("."))
  }

  private def _compiler_module_output(path: String): Boolean =
    _module_output(path) && _module_output(_tracking_key(path))

  private def _generated_directory(path: String, modules: Set[String]): Boolean =
    _generated_directories.contains(path) || (_module_output(path) &&
      modules.contains(_tracking_key(path.stripSuffix("/target"))))

  private def _generated_input(path: String, current: Boolean): Boolean = {
    val leaf = path.substring(path.lastIndexOf('/') + 1)
    path.endsWith(".scala") || path.endsWith(".java") || path.endsWith(".sc") ||
      path.endsWith(".sbt") || path.endsWith(".properties") ||
      leaf == ".scalafmt.conf" || leaf == ".scalafix.conf" || leaf == "build.sc" ||
      (current && (leaf == "application.conf" || leaf == "reference.conf"))
  }

  private def _ancestors(path: String): Vector[String] =
    path.indices.collect { case i if path.charAt(i) == '/' => path.substring(0, i) }.toVector

  private def _strings_encoding(paths: Vector[String]): String =
    Json.arr(paths.map(Json.fromString)*).noSpaces

  private def _entry_encoding(entries: Vector[ScalaToolScopedEntry]): String =
    Json.arr(entries.map { e => Json.arr(Json.fromString(e.path), Json.fromString(e.kind),
      Json.fromString(e.fileKey), Json.fromLong(e.size), Json.fromString(e.modified), Json.fromString(e.changed),
      e.contentSha256.fold(Json.Null)(Json.fromString)) }*).noSpaces

  private def _observation_encoding(entries: Vector[ScalaToolScopedEntry], tracked: Option[Set[String]]): String =
    _entry_encoding(entries) + "\u0000" + tracked.fold("unknown")(p => _strings_encoding(p.toVector.sorted))

  private def _within_baseline_bound(text: String): Boolean =
    text.length <= _maximum_output_baseline_bytes && text.getBytes(UTF_8).length <= _maximum_output_baseline_bytes

  private def _preparation_domain(historicalBsp: Boolean): String =
    if (historicalBsp) _v7_observation_domain else _current_observation_domain

  private[cncf] def compilerUnscopedObservation(observation: ScalaToolScopedObservation): ScalaToolScopedObservation =
    if (observation.historicalBsp) observation
    else {
      val entries = _project_generated(observation.entries, observation.trackedPaths.map(_.map(_tracking_key)),
        Vector(bspOutputDirectory), Vector.empty)
      val encoded = _observation_encoding(entries, observation.trackedPaths)
      observation.copy(entries = entries, digest = sha256((_current_observation_domain + encoded).getBytes(UTF_8).toVector))
    }

  /** Retain the original observation that was bound into the native compiler marker. */
  private[cncf] def encodeOutputBaselineC(observation: ScalaToolScopedObservation): Consequence[String] = {
    val encoded = _observation_encoding(observation.entries, observation.trackedPaths)
    if (observation.trackingKnown && _within_baseline_bound(encoded) &&
      observation.digest == sha256((_preparation_domain(observation.historicalBsp) + encoded).getBytes(UTF_8).toVector))
      Consequence.success(encoded)
    else _scoped_unavailable("compiler-output-baseline-unavailable")
  }

  private[cncf] def encodeOutputAdditionsC(entries: Vector[ScalaToolScopedEntry]): Consequence[String] = {
    val encoded = _observation_encoding(entries, Some(Set.empty))
    if (entries.nonEmpty && _within_baseline_bound(encoded)) Consequence.success(encoded)
    else _scoped_unavailable("compiler-output-additions-unavailable")
  }

  private[cncf] def decodeOutputAdditionsC(encoded: String): Consequence[Vector[ScalaToolScopedEntry]] =
    decodeOutputBaselineC(encoded).flatMap { observation =>
      if (observation.trackedPaths.contains(Set.empty) && observation.entries.nonEmpty)
        Consequence.success(observation.entries)
      else _scoped_unavailable("invalid-compiler-output-additions")
    }

  private[cncf] def mergeOutputAdditionsC(baseline: ScalaToolScopedObservation,
    additions: Vector[ScalaToolScopedEntry]): Consequence[ScalaToolScopedObservation] = {
    val entries = (baseline.entries ++ additions).distinct.sortBy(_.path)
    if (entries.size <= _maximum_scoped_entries && entries.map(_.path).distinct.size == entries.size)
      Consequence.success(baseline.copy(entries = entries))
    else _scoped_unavailable("compiler-output-additions-limit")
  }

  private[cncf] def decodeOutputBaselineC(encoded: String, historicalBsp: Boolean = false): Consequence[ScalaToolScopedObservation] = try {
    require(encoded != null && _within_baseline_bound(encoded))
    val boundary = encoded.indexOf('\u0000')
    require(boundary > 0 && boundary == encoded.lastIndexOf('\u0000'))
    val entryValues = _output_scope_parser.parse(encoded.substring(0, boundary)).toOption.get.asArray.get
    val trackingValues = _output_scope_parser.parse(encoded.substring(boundary + 1)).toOption.get.asArray.get
    require(entryValues.size <= _maximum_scoped_entries)
    def _path_(value: Json): String = {
      val path = value.asString.get
      require(path.length <= 4096 && WorkspaceRelativePath.parseC(path).isSuccess)
      path
    }
    def _metadata_(value: Json): String = {
      val text = value.asString.get
      require(text.length <= 1024)
      text
    }
    val entries = entryValues.map { entry =>
      val fields = entry.asArray.get
      require(fields.size == 7)
      val kind = fields(1).asString.get
      require(Set("file", "directory", "git-boundary", "link").contains(kind))
      val size = fields(3).asNumber.flatMap(_.toLong).get
      require(size >= 0)
      val hash = Option.unless(fields(6).isNull)(fields(6).asString.get)
      require(hash.forall(_.matches("[0-9a-f]{64}")))
      ScalaToolScopedEntry(_path_(fields(0)), kind, _metadata_(fields(2)), size,
        _metadata_(fields(4)), _metadata_(fields(5)), hash)
    }
    val paths = entries.map(_.path)
    val tracked = trackingValues.map(_path_)
    require(paths == paths.distinct.sorted && tracked == tracked.distinct.sorted)
    val membership = Some(tracked.toSet)
    require(encoded == _observation_encoding(entries, membership))
    val digest = sha256((_preparation_domain(historicalBsp) + encoded).getBytes(UTF_8).toVector)
    Consequence.success(ScalaToolScopedObservation(entries, digest, membership, historicalBsp))
  } catch {
    case NonFatal(_) => _scoped_unavailable("invalid-compiler-output-baseline")
  }

  private[cncf] def newCompilerOutputDirectories(observation: ScalaToolScopedObservation,
    directories: Vector[String]): Vector[String] = {
    val modules = _tracked_modules(observation.trackedPaths.map(_.map(_tracking_key)))
    val olderoutputs = modules.iterator.map(_ + "/target").filter(_module_output).map(_tracking_key).toVector
    directories.distinct.sorted.filter(path => _compiler_module_output(path) &&
      !(path +: _ancestors(path)).exists(_generated_directory(_, modules)) &&
      !olderoutputs.exists(_at_or_below(_, _tracking_key(path))))
  }

  private def _scope_paths_c(scope: SbtCompilerOutputScope, historicalBsp: Boolean): Consequence[Unit] = {
    def _valid_(paths: Vector[String], limit: Int): Boolean =
      paths != null && paths.size <= limit &&
        paths.forall(p => p != null && p.length <= 512 && WorkspaceRelativePath.parseC(p).isSuccess) &&
        paths == paths.distinct.sorted
    if (scope != null && _valid_(scope.outputDirectories, 256) && _valid_(scope.protectedDirectories, 512) &&
      (scope.outputDirectories.nonEmpty ||
        (!historicalBsp && scope.protectedDirectories.exists(_at_or_below(_, bspOutputDirectory)))) &&
      scope.outputDirectories.forall(_compiler_module_output))
      Consequence.unit
    else _scoped_unavailable("invalid-compiler-output-scope")
  }

  private[cncf] def projectOutputScopeC(observation: ScalaToolScopedObservation,
    scope: SbtCompilerOutputScope, metalsMetaBuild: Boolean = false): Consequence[ScalaToolScopedObservation] = for {
    _ <- _scope_paths_c(scope, observation.historicalBsp)
    _ <- if (!metalsMetaBuild || !scope.outputDirectories.contains(metalsMetaBuildOutputDirectory) ||
      hasMetalsMetaBuild(observation)) Consequence.unit
      else _scoped_unavailable("compiler-metals-meta-build-changed")
    tracked <- observation.trackedPaths.map(Consequence.success).getOrElse(
      _scoped_unavailable("compiler-output-index-unavailable"))
    _ <- if (newCompilerOutputDirectories(observation, scope.outputDirectories) == scope.outputDirectories)
      Consequence.unit else _scoped_unavailable("compiler-output-coverage-changed")
  } yield {
    val outputs = scope.outputDirectories ++ Option.when(!observation.historicalBsp)(bspOutputDirectory)
    val retained = _project_generated(observation.entries, Some(tracked.map(_tracking_key)), outputs, scope.protectedDirectories)
    val shell = metalsMetaBuildOutputDirectory.stripSuffix("/target")
    val projected = if (!metalsMetaBuild || !outputs.contains(metalsMetaBuildOutputDirectory) ||
      retained.exists(entry => entry.path.startsWith(shell + "/"))) retained
    else retained.filterNot(entry => entry.path == shell && entry.kind == "directory")
    val domain = if (observation.historicalBsp) "cncf.scala-tool.scoped-observation.v8\u0000"
      else "cncf.scala-tool.scoped-observation.v10\u0000"
    val encoded = domain +
      _strings_encoding(scope.outputDirectories) + "\u0000" + _strings_encoding(scope.protectedDirectories) + "\u0000" +
      _observation_encoding(projected, Some(tracked))
    observation.copy(entries = projected, digest = sha256(encoded.getBytes(UTF_8).toVector), metalsMetaBuild = metalsMetaBuild)
  }

  private def _project_generated(entries: Vector[ScalaToolScopedEntry], trackedKeys: Option[Set[String]],
    outputs: Vector[String], protectedDirectories: Vector[String]): Vector[ScalaToolScopedEntry] = {
    val protectedKeys = protectedDirectories.map(_tracking_key)
    val kept = entries.filter { entry =>
      val key = _tracking_key(entry.path)
      val output = outputs.exists(_at_or_below(entry.path, _))
      !output || (entry.kind != "file" && entry.kind != "directory") ||
        (entry.path == bspOutputDirectory && entry.kind != "directory") ||
        _generated_input(entry.path, current = true) || trackedKeys.forall(_.contains(key)) ||
        protectedKeys.exists(_at_or_below(key, _))
    }
    val ancestors = (kept.iterator.map(_.path) ++ trackedKeys.iterator.flatten)
      .flatMap(_ancestors).map(_tracking_key).toSet
    val keptPaths = kept.iterator.map(_.path).toSet
    entries.filter(entry => keptPaths.contains(entry.path) ||
      (entry.kind == "directory" && ancestors.contains(_tracking_key(entry.path))))
  }

  private def _validate_output_paths_c(binding: WorkspaceBinding,
    scope: SbtCompilerOutputScope): Consequence[Unit] =
    binding.workingDirectoryC.flatMap { root =>
      try {
        def _physical_(path: String): Boolean = {
          val prefixes = _ancestors(path) :+ path
          prefixes.forall { prefix =>
            val directory = root.resolve(prefix)
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) true
            else {
              val attributes = Files.readAttributes(directory, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
              attributes.isDirectory && directory.toRealPath() == directory &&
                Files.notExists(directory.resolve(".git"), LinkOption.NOFOLLOW_LINKS)
            }
          }
        }
        if ((scope.outputDirectories ++ scope.protectedDirectories).forall(_physical_)) Consequence.unit
        else _scoped_unavailable("compiler-output-path-unavailable")
      } catch {
        case NonFatal(_) => _scoped_unavailable("compiler-output-path-unavailable")
      }
    }

  private[cncf] def outputObservationC(binding: WorkspaceBinding,
    scope: SbtCompilerOutputScope, historicalBsp: Boolean = false,
    metalsMetaBuild: Boolean = false): Consequence[ScalaToolScopedObservation] = for {
    _ <- _scope_paths_c(scope, historicalBsp)
    _ <- _validate_output_paths_c(binding, scope)
    observed <- if (historicalBsp) scopedObservationV7C(binding) else compilerPreparationObservationC(binding)
    _ <- _validate_output_paths_c(binding, scope)
    projected <- projectOutputScopeC(observed, scope, metalsMetaBuild)
  } yield projected

  private[processexecution] def observationForC(reference: ScalaToolWorkspaceReference): Consequence[ScalaToolScopedObservation] = {
    val historical = reference.scoped.exists(_.historicalBsp)
    reference.compilerOutputScope.fold(
      if (historical) scopedObservationV7C(reference.binding)
      else if (reference.scoped.exists(_.strictBsp)) compilerPreparationObservationC(reference.binding).map(_.copy(strictBsp = true))
      else scopedObservationC(reference.binding))(
      outputObservationC(reference.binding, _, historical, reference.scoped.exists(_.metalsMetaBuild)))
  }

  private def _scoped_unavailable[A](reason: String): Consequence.Failure[A] =
    Consequence.argumentPolicyViolation("workspace", "scala-tool.execution.scoped-observation",
      "stable bounded project metadata and selected inputs", reason)

  private def _stableMetadata(path: Path, limit: Long): Array[Byte] = {
    val before = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    val ctime = Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS)
    if (!before.isRegularFile || before.fileKey() == null || before.size > limit)
      throw new IllegalArgumentException("unavailable metadata")
    val bytes = Using.resource(Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel =>
      val out = new ByteArrayOutputStream
      val buffer = java.nio.ByteBuffer.allocate(8192)
      var total = 0L
      var n = channel.read(buffer)
      while (n >= 0) {
        total += n
        if (total > limit) throw new IllegalArgumentException("metadata exceeds bound")
        buffer.flip(); val chunk = new Array[Byte](buffer.remaining()); buffer.get(chunk); out.write(chunk); buffer.clear()
        n = channel.read(buffer)
      }
      out.toByteArray
    }
    val after = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    if (!after.isRegularFile || before.fileKey() != after.fileKey() || before.size != after.size ||
      before.lastModifiedTime != after.lastModifiedTime || bytes.length != before.size ||
      Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS) != ctime)
      throw new IllegalArgumentException("metadata changed")
    bytes
  }

  private def _physicalDirectories(path: Path): Boolean = {
    val absolute = path.toAbsolutePath.normalize()
    var current = absolute.getRoot
    absolute.iterator().asScala.forall { part =>
      current = current.resolve(part)
      Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(current)
    }
  }

  private def _gitDirectory(found: Path): Option[Path] = try {
    val marker = found.resolve(".git").toAbsolutePath.normalize()
    if (!_physicalDirectories(found)) None
    else if (Files.isDirectory(marker, LinkOption.NOFOLLOW_LINKS)) Some(marker)
    else {
      val markerText = new String(_stableMetadata(marker, 8192), UTF_8)
      if (!markerText.startsWith("gitdir: ") || !markerText.endsWith("\n") || markerText.dropRight(1).contains('\n')) None
      else {
        val value = markerText.substring(8, markerText.length - 1)
        val raw = java.nio.file.Paths.get(value)
        val admin = (if (raw.isAbsolute) raw else found.resolve(raw)).toAbsolutePath.normalize()
        val worktrees = admin.getParent
        val common = if (worktrees == null) null else worktrees.getParent
        if (common == null || worktrees.getFileName.toString != "worktrees" ||
          common.getFileName.toString != ".git" || !_physicalDirectories(admin)) None
        else {
          val backlink = new String(_stableMetadata(admin.resolve("gitdir"), 8192), UTF_8)
          val expected = marker.toString + "\n"
          if (backlink != expected || new String(_stableMetadata(marker, 8192), UTF_8) != markerText) None
          else Some(admin)
        }
      }
    }
  } catch { case NonFatal(_) => None }

  // None means unknown: observe every file, never infer an empty index from an
  // unsupported or unstable repository. No Git process or index refresh is used.
  private def _trackedPaths(root: Path): Option[Set[String]] = try {
    var parent: Path = root
    var found: Path = null
    while (parent != null && found == null) {
      val marker = parent.resolve(".git")
      if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) found = parent
      else if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) parent = parent.getParent
      else throw new IllegalArgumentException("ambiguous Git marker")
    }
    if (found == null) Some(Set.empty)
    else {
      val selectedGit = _gitDirectory(found)
      if (selectedGit.isEmpty) None
      else {
        val git = selectedGit.get
        val bytes = _stableMetadata(git.resolve("index"), _maximum_bytes)
        if (bytes.length < 32 || _gitDirectory(found) != selectedGit ||
          !java.util.Arrays.equals(MessageDigest.getInstance("SHA-1").digest(bytes.dropRight(20)), bytes.takeRight(20))) None
        else {
            val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.BIG_ENDIAN)
            if (b.getInt() != 0x44495243) None
            else {
              val version = b.getInt(); val count = b.getInt()
              if ((version != 2 && version != 3) || count < 0 || count > 1000000) None
              else {
                val paths = Set.newBuilder[String]
                val prefix = found.relativize(root).iterator().asScala.mkString("/")
                var i = 0
                while (i < count) {
                  val start = b.position(); if (start + 62 > bytes.length - 20) throw new IllegalArgumentException("short index")
                  b.position(start + 60); val flags = b.getShort() & 0xffff
                  if ((flags & 0x4000) != 0) { if (version != 3) throw new IllegalArgumentException("extended flags"); b.getShort() }
                  val pathStart = b.position(); var end = pathStart
                  while (end < bytes.length - 20 && bytes(end) != 0) end += 1
                  if (end == bytes.length - 20) throw new IllegalArgumentException("unterminated path")
                  val decoder = UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                  val path = decoder.decode(java.nio.ByteBuffer.wrap(bytes, pathStart, end - pathStart)).toString
                  if (path.isEmpty || path.startsWith("/") || path.split("/", -1).exists(p => p.isEmpty || p == "." || p == "..")) throw new IllegalArgumentException("invalid path")
                  if (prefix.isEmpty) paths += path else if (path.startsWith(prefix + "/")) paths += path.substring(prefix.length + 1)
                  val next = start + (((end - start + 1) + 7) & ~7)
                  if (next > bytes.length - 20) throw new IllegalArgumentException("short padding")
                  b.position(next); i += 1
                }
                // Optional uppercase extensions do not alter membership. Mandatory,
                // split-index and sparse-index extensions are not safely supported.
                var supported = true
                while (b.position() < bytes.length - 20 && supported) {
                  if (b.remaining() < 28) throw new IllegalArgumentException("short extension")
                  val signature = new Array[Byte](4); b.get(signature)
                  val size = b.getInt()
                  if (size < 0 || size > bytes.length - 20 - b.position()) throw new IllegalArgumentException("short extension body")
                  if (signature(0) < 'A'.toByte || signature(0) > 'Z'.toByte) supported = false
                  else b.position(b.position() + size)
                }
                if (!supported || b.position() != bytes.length - 20) None else Some(paths.result())
              }
            }
          }
        }
    }
  } catch { case NonFatal(_) => None }

  private def _scoped_digest(binding: WorkspaceBinding, path: WorkspaceRelativePath, maximumbytes: Long): String = {
    val resolved = binding.resolveRelativeC(path).toOption.getOrElse(throw new ScopedUnavailable("control-input-unavailable"))
    val before = Files.readAttributes(resolved, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    val ctime = Files.getAttribute(resolved, "unix:ctime", LinkOption.NOFOLLOW_LINKS)
    if (!before.isRegularFile) throw new ScopedUnavailable("nonregular-entry")
    if (Option(before.fileKey()).isEmpty) throw new ScopedUnavailable("missing-entry-identity")
    if (before.size > maximumbytes) throw new ScopedLimit("scoped-control-byte-limit")
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    Using.resource(Files.newByteChannel(resolved, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel =>
      val buffer = java.nio.ByteBuffer.allocate(8192)
      var count = channel.read(buffer)
      while (count >= 0) {
        total += count
        if (total > maximumbytes) throw new ScopedLimit("scoped-control-byte-limit")
        buffer.flip()
        digest.update(buffer)
        buffer.clear()
        count = channel.read(buffer)
      }
    }
    val after = Files.readAttributes(resolved, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    if (!after.isRegularFile || after.fileKey() != before.fileKey() || after.size != before.size ||
      after.lastModifiedTime != before.lastModifiedTime || total != before.size ||
      Files.getAttribute(resolved, "unix:ctime", LinkOption.NOFOLLOW_LINKS) != ctime)
      throw new ScopedUnavailable("concurrent-entry-change")
    if (!binding.resolveRelativeC(path).isSuccess)
      throw new ScopedUnavailable("control-input-unavailable")
    digest.digest().iterator.map(b => f"${b & 255}%02x").mkString
  }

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
          val instruction = attrs.isSymbolicLink && path.getParent == root &&
            Map("AGENT.md" -> "ai/directive/core/AGENT.md", "AGENTS.md" -> "ai/directive/core/AGENT.md",
              "RULE.md" -> "ai/directive/core/RULE.md").get(path.getFileName.toString)
              .contains(Files.readSymbolicLink(path).toString)
          if (!_omitted(path.getFileName.toString) && !instruction) {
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
    (reference.scoped match {
      case Some(_) => observationForC(reference).map(_.digest)
      case None => inventoryC(reference.binding).map(digest)
    }).flatMap { observed =>
      if (observed == reference.digest) Consequence.unit
      else Consequence.argumentPolicyViolation("workspace", "scala-tool.execution.stale-candidate",
        "unchanged admitted candidate observation", "changed")
    }

  private[processexecution] def compareC(reference: ScalaToolWorkspaceReference): Consequence[ScalaToolWorkspaceComparison] = {
    import ScalaToolWorkspaceComparison.*
    def _changed_(detail: String): ScalaToolWorkspaceComparison =
      Changed(Consequence.argumentPolicyViolation("workspace", "scala-tool.execution.stale-candidate",
        "unchanged admitted candidate observation", detail).conclusion)
    reference.scoped match {
      case Some(before) => observationForC(reference).flatMap { after =>
        if (before.trackingKnown != after.trackingKnown) _scoped_unavailable("index-membership-coverage-changed")
        else if (after.digest == reference.digest) Consequence.success(Unchanged)
        else Consequence.success(_changed_(_scoped_change_detail(before, after)))
      }
      case None => inventoryC(reference.binding).map { files =>
        if (digest(files) == reference.digest) Unchanged
        else _changed_("digest-changed-without-prior-scoped-paths")
      }
    }
  }

  private def _scoped_change_detail(before: ScalaToolScopedObservation, after: ScalaToolScopedObservation): String = {
    val previous = before.entries.map(entry => entry.path -> entry).toMap
    val observed = after.entries.map(entry => entry.path -> entry).toMap
    val changes = Vector.newBuilder[Json]
    var included = 0
    var omitted = 0
    val paths = (previous.keySet ++ observed.keySet).toVector.sorted
    paths.foreach { path =>
      val prior = previous.get(path)
      val current = observed.get(path)
      if (prior != current) {
        if (included < 24 && path.length <= 256 && WorkspaceRelativePath.parseC(path).isSuccess &&
          !path.codePoints().anyMatch(codepoint => _non_display_path_categories.contains(Character.getType(codepoint)))) {
          val kind = (prior, current) match {
            case (None, Some(_)) => "added"
            case (Some(_), None) => "removed"
            case (Some(left), Some(right)) if left.kind != right.kind => "kind-changed"
            case _ => "input-changed"
          }
          changes += Json.obj("path" -> Json.fromString(path), "kind" -> Json.fromString(kind))
          included += 1
        } else omitted += 1
      }
    }
    if (included == 0 && omitted == 0) "digest-changed-without-visible-path-differences"
    else Json.obj("changes" -> Json.arr(changes.result()*), "omitted" -> Json.fromInt(omitted)).noSpaces
  }

  def inputBytesC(reference: ScalaToolWorkspaceReference, path: WorkspaceRelativePath): Consequence[Vector[Byte]] =
    reference.files.find(_.path == path.value) match {
      case None if reference.scoped.nonEmpty =>
        val baseline = reference.scoped.get.entries.find(e => e.path == path.value && e.kind == "file")
        def current: Option[ScalaToolScopedEntry] = observationForC(reference).toOption
          .flatMap(_.entries.find(_.path == path.value))
        if (baseline.isEmpty || current != baseline) Consequence.stateConflict("Input was not bound to the selected candidate")
        else readBoundedC(reference.binding, path, _maximum_bytes).flatMap { bytes =>
          if (current == baseline) Consequence.success(bytes)
          else Consequence.stateConflict("Input changed while selected")
        }
      case None => Consequence.stateConflict("Input was not bound to the selected candidate")
      case Some(file) if reference.scoped.isEmpty => Consequence.success(file.bytes)
      case Some(file) => readBoundedC(reference.binding, path, _maximum_bytes).flatMap { bytes =>
        if (sha256(bytes) == file.sha256) Consequence.success(bytes)
        else Consequence.stateConflict("Input changed since workspace selection")
      }
    }

  def materializeC(metadata: ScalaToolProgramMetadata, area: ProcessExecutionWorkArea): Consequence[Unit] = for {
    target <- metadata.target.map(Consequence.success).getOrElse(Consequence.configurationInvalid("Missing Scala tool intent"))
    _ <- verifyC(target.workspace)
    files <- if (metadata.declaration.operation.usesDirectWorkspace) Consequence.success(Vector.empty[ScalaToolSnapshotFile])
      else if (target.workspace.scoped.isDefined) inventoryC(target.workspace.binding)
      else Consequence.success(target.workspace.files)
    _ <- if (files.map(_.bytes.size.toLong).sum <= metadata.declaration.limits.workAreaBytes.get)
      Consequence.unit else Consequence.configurationInvalid("Scala tool project exceeds the admitted WorkArea bound")
    _ <- if (metadata.declaration.operation.usesDirectWorkspace) Consequence.unit else try {
      val root = area.root.resolve("project")
      Files.createDirectory(root)
      files.foreach { file =>
        val path = root.resolve(file.path)
        Files.createDirectories(path.getParent)
        Files.write(path, file.bytes.toArray)
      }
      Consequence.unit
    } catch { case NonFatal(_) => Consequence.serviceUnavailable("Scala tool project snapshot cannot be materialized") }
    _ <- ScalaToolTargets.underlying(target) match {
      case t: ScalafixPreviewTarget if !metadata.declaration.operation.usesDirectWorkspace => t.semanticDb.fold(Consequence.unit) { semantic =>
        readBoundedC(metadata.binding, semantic.path, 16L * 1024L * 1024L).flatMap { bytes =>
          if (sha256(bytes) != semantic.sha256) Consequence.stateConflict("SemanticDB changed since selection")
          else if (bytes.size.toLong + files.map(_.bytes.size.toLong).sum > metadata.declaration.limits.workAreaBytes.get)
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

/** Collect effects from disk independently of the tool's reported success. */
private[cncf] object ScalaToolEffects {
  def observeScoped(target: ScalaToolApplyTarget, operation: ScalaToolOperation,
    preimages: Vector[ScalaToolSnapshotFile]): ScalaToolEffectReceipt = {
    val baseline = target.workspace.scoped.get
    val after = ScalaToolWorkspaceSnapshot.observationForC(target.workspace).toOption
    val selected = target.authorizedPaths.map(_.value).toSet
    val beforeOther = baseline.entries.filterNot(e => selected(e.path))
    val afterOther = after.toVector.flatMap(_.entries).filterNot(e => selected(e.path))
    val unknown = Vector.newBuilder[ScalaToolUnobservedFile]
    val changes = preimages.flatMap { old =>
      val path = WorkspaceRelativePath.parseC(old.path).toOption.get
      ScalaToolWorkspaceSnapshot.readBoundedC(target.workspace.binding, path, 64L * 1024L * 1024L).toOption match {
        case Some(bytes) =>
          val current = ScalaToolSnapshotFile(old.path, bytes, ScalaToolWorkspaceSnapshot.sha256(bytes))
          Option.when(current.sha256 != old.sha256)(_file_effect(old.path, Some(old), Some(current)))
        case None =>
          val absent = target.workspace.binding.resolveRelativeC(path).toOption
            .exists(actual => Files.notExists(actual, LinkOption.NOFOLLOW_LINKS))
          if (absent) Some(_file_effect(old.path, Some(old), None))
          else { unknown += ScalaToolUnobservedFile(path, old.bytes, old.sha256); None }
      }
    }
    val unobserved = unknown.result()
    val comparable = after.exists(o => target.workspace.compilerOutputScope.isEmpty || baseline.trackedPaths == o.trackedPaths)
    new ScalaToolEffectReceipt(target, operation, changes,
      comparable && beforeOther == afterOther && unobserved.isEmpty, target.workspace.binding, unobserved)
  }

  def observe(target: ScalaToolApplyTarget, operation: ScalaToolOperation): ScalaToolEffectReceipt = {
    val prior = target.workspace.files.map(f => f.path -> f).toMap
    ScalaToolWorkspaceSnapshot.inventoryC(target.workspace.binding).toOption match {
      case None =>
        val unknown = Vector.newBuilder[ScalaToolUnobservedFile]
        var remaining = 64L * 1024L * 1024L
        val observed = prior.values.toVector.sortBy(_.path).flatMap { old =>
          val path = WorkspaceRelativePath.parseC(old.path).toOption.get
          val current = ScalaToolWorkspaceSnapshot.readBoundedC(target.workspace.binding, path, remaining).toOption
          current match {
            case Some(bytes) =>
              remaining -= bytes.size
              val after = ScalaToolSnapshotFile(old.path, bytes, ScalaToolWorkspaceSnapshot.sha256(bytes))
              if (old.sha256 == after.sha256) None else Some(_file_effect(old.path, Some(old), Some(after)))
            case None =>
              val absent = target.workspace.binding.resolveRelativeC(path).toOption
                .exists(actual => Files.notExists(actual, LinkOption.NOFOLLOW_LINKS))
              if (absent) Some(_file_effect(old.path, Some(old), None))
              else {
                unknown += ScalaToolUnobservedFile(path, old.bytes, old.sha256)
                None
              }
          }
        }
        new ScalaToolEffectReceipt(target, operation, observed, false, target.workspace.binding, unknown.result())
      case Some(files) =>
        val after = files.map(f => f.path -> f).toMap
        val names = (prior.keySet ++ after.keySet).toVector.sorted.filter(p => prior.get(p).map(_.sha256) != after.get(p).map(_.sha256))
        val changes = names.map(name => _file_effect(name, prior.get(name), after.get(name)))
        new ScalaToolEffectReceipt(target, operation, changes,
          names.forall(p => target.authorizedPaths.exists(_.value == p)), target.workspace.binding)
    }
  }

  private def _file_effect(name: String, old: Option[ScalaToolSnapshotFile], current: Option[ScalaToolSnapshotFile]): ScalaToolFileEffect = {
    def _text_(value: Option[ScalaToolSnapshotFile]): String = value.fold("")(f => new String(f.bytes.toArray, UTF_8))
    def _lines_(value: Option[ScalaToolSnapshotFile], prefix: String): String =
      _text_(value).linesIterator.map(prefix + _ + "\n").mkString +
        (if (_text_(value).nonEmpty && !_text_(value).endsWith("\n")) "\\ No newline at end of file\n" else "")
    val oldcount = _text_(old).linesIterator.size
    val newcount = _text_(current).linesIterator.size
    val hunk = s"@@ -${if (oldcount == 0) 0 else 1},$oldcount +${if (newcount == 0) 0 else 1},$newcount @@\n"
    val oldname = if (old.isEmpty) "/dev/null" else s"a/$name"
    val newname = if (current.isEmpty) "/dev/null" else s"b/$name"
    ScalaToolFileEffect(WorkspaceRelativePath.parseC(name).toOption.get, old.map(_.bytes), old.map(_.sha256),
      current.map(_.sha256), s"--- $oldname\n+++ $newname\n" + hunk + _lines_(old, "-") + _lines_(current, "+"))
  }

  def corresponds(receipt: ScalaToolEffectReceipt, observation: ScalaToolObservation): Boolean = {
    if (observation.disposition == ScalaToolDisposition.Empty) receipt.changes.isEmpty
    else if (observation.disposition != ScalaToolDisposition.Proposed) true
    else {
      val expected = ScalaToolTargets.underlying(receipt.target) match {
        case _: MetalsCodeActionsTarget =>
          val selected = observation.actions.filter(a => receipt.target.actionTitle.forall(_ == a.title))
          if (selected.size != 1) None else {
            selected.head.edits.groupBy(_.path).toVector.foldLeft(Option(Vector.empty[(WorkspaceRelativePath, String)])) {
              case (prior, (path, edits)) => for {
                values <- prior
                original <- receipt.changes.find(_.path == path).flatMap(_.originalBytes)
                text <- ScalaToolWire.editedText(original, edits)
              } yield values :+ (path -> ScalaToolWorkspaceSnapshot.sha256(text.getBytes(UTF_8).toVector))
            }
          }
        case _ => Some(observation.files.filter(_.disposition == "changed").flatMap(f =>
          f.proposedText.map(text => f.path -> ScalaToolWorkspaceSnapshot.sha256(text.getBytes(UTF_8).toVector))))
      }
      expected.exists { values =>
        values.nonEmpty && values.size == receipt.changes.size && values.forall { case (path, hash) =>
          receipt.changes.exists(effect => effect.path == path && effect.postSha256.contains(hash))
        }
      }
    }
  }

  def restoreC(context: ExecutionContext, receipt: ScalaToolEffectReceipt): Consequence[ScalaToolRestorationResult] = for {
    _ <- if (receipt != null && receipt.operation.isApplication) Consequence.unit
      else Consequence.argumentFormatError("receipt", "runtime-owned Scala tool effect receipt", "invalid")
    workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- workspace.admitC(context.cncfCore.scope, receipt.target.workspace.target.workspaceId, WorkspacePermission.Manage)
    _ <- if (binding eq receipt.binding) Consequence.unit else Consequence.stateConflict("Restoration belongs to another physical workspace binding")
    admission <- context.cncfCore.scope.processExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Process Execution admission is not configured"))
    _ <- admission.authorizeScalaToolRestoreC(context.cncfCore.scope, binding, receipt.target, receipt.operation)
    result <- restoreBoundC(receipt)
  } yield result

  private[cncf] def restoreBoundC(receipt: ScalaToolEffectReceipt): Consequence[ScalaToolRestorationResult] = {
    if (!receipt.complete) return Consequence.success(ScalaToolRestorationResult(
      ScalaToolRestorationDisposition.Uncertain, Vector.empty, receipt.changes.map(_.path)))
    val conflicts = receipt.changes.filter { effect =>
      val current = ScalaToolWorkspaceSnapshot.readBoundedC(receipt.binding, effect.path, 64L * 1024L * 1024L).toOption
      val absent = effect.postSha256.isEmpty && receipt.binding.resolveRelativeC(effect.path).toOption
        .exists(path => Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
      (!absent && (effect.postSha256.isEmpty || current.map(ScalaToolWorkspaceSnapshot.sha256) != effect.postSha256)) ||
        effect.originalBytes.isEmpty || effect.originalBytes.map(ScalaToolWorkspaceSnapshot.sha256) != effect.originalSha256
    }.map(_.path)
    if (conflicts.nonEmpty) Consequence.success(ScalaToolRestorationResult(
      ScalaToolRestorationDisposition.Conflict, Vector.empty, conflicts))
    else {
      val restored = Vector.newBuilder[WorkspaceRelativePath]
      var conflict = Vector.empty[WorkspaceRelativePath]
      var uncertain = false
      receipt.changes.foreach { effect => if (!uncertain && conflict.isEmpty) {
        try {
          val path = receipt.binding.resolveRelativeC(effect.path).toOption.get
          if (effect.postSha256.isEmpty) {
            Using.resource(Files.newByteChannel(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { channel =>
              val content = java.nio.ByteBuffer.wrap(effect.originalBytes.get.toArray)
              while (content.hasRemaining) channel.write(content)
            }
            val readback = ScalaToolWorkspaceSnapshot.readBoundedC(receipt.binding, effect.path, 64L * 1024L * 1024L)
              .toOption.map(ScalaToolWorkspaceSnapshot.sha256)
            if (readback != effect.originalSha256) throw new IllegalStateException("Restoration readback mismatch")
            restored += effect.path
          } else {
          val before = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
          Using.resource(Files.newByteChannel(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { channel =>
            val bytes = new ByteArrayOutputStream
            val buffer = java.nio.ByteBuffer.allocate(8192)
            var count = channel.read(buffer)
            while (count >= 0) {
              if (bytes.size.toLong + count > 64L * 1024L * 1024L) throw new IllegalArgumentException("Restoration input bound")
              bytes.write(buffer.array(), 0, count); buffer.clear(); count = channel.read(buffer)
            }
            val after = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
            if (!before.isRegularFile || before.fileKey != after.fileKey ||
              ScalaToolWorkspaceSnapshot.sha256(bytes.toByteArray.toVector) != effect.postSha256.get ||
              !receipt.binding.resolveRelativeC(effect.path).isSuccess) conflict = Vector(effect.path)
            else {
              channel.position(0)
              val content = java.nio.ByteBuffer.wrap(effect.originalBytes.get.toArray)
              while (content.hasRemaining) channel.write(content)
              channel.truncate(effect.originalBytes.get.size.toLong)
              channel.position(0)
              val readback = java.nio.ByteBuffer.allocate(effect.originalBytes.get.size)
              while (readback.hasRemaining && channel.read(readback) >= 0) ()
              if (readback.hasRemaining || ScalaToolWorkspaceSnapshot.sha256(readback.array().toVector) != effect.originalSha256.get)
                throw new IllegalStateException("Restoration readback mismatch")
              restored += effect.path
            }
          }
          }
        } catch {
          case _: java.nio.file.FileAlreadyExistsException => conflict = Vector(effect.path)
          case NonFatal(_) => uncertain = true
        }
      }}
      val paths = restored.result()
      Consequence.success(ScalaToolRestorationResult(
        if (uncertain) ScalaToolRestorationDisposition.Uncertain
        else if (conflict.nonEmpty) ScalaToolRestorationDisposition.Conflict
        else if (paths.isEmpty) ScalaToolRestorationDisposition.NoChange else ScalaToolRestorationDisposition.Restored,
        paths, conflict))
    }
  }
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
      target.workspace.sourceOption(s.source).nonEmpty
    if (operation == ScalaToolOperation.ScalafmtEffectivePreview && !target.isInstanceOf[ScalafmtEffectivePreviewTarget])
      return Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.intent",
        "direct read-only resolved formatter target", "invalid")
    if (operation == ScalaToolOperation.BspTargetDiscovery && !target.isInstanceOf[ScalaToolBspDiscoveryTarget])
      return Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.intent",
        "direct read-only BSP discovery target", "invalid")
    if (operation.isApplication) return target match {
      case t: ScalaToolApplyTarget if t.tool != null && !t.tool.isInstanceOf[ScalaToolApplyTarget] &&
        t.authorizedPaths != null && t.authorizedPaths.nonEmpty && t.authorizedPaths.size <= 128 &&
        t.authorizedPaths.distinct == t.authorizedPaths && t.authorizedPaths.forall(p => t.workspace.sourceOption(p).nonEmpty) &&
        t.actionTitle.forall(x => x != null && x.nonEmpty && x.length <= 8192) =>
        val selected = ScalaToolTargets.underlying(t.tool) match {
          case x: MetalsCodeActionsTarget => t.authorizedPaths.contains(x.selection.source)
          case x: ScalafixPreviewTarget => t.authorizedPaths == Vector(x.selection.source) && t.actionTitle.isEmpty
          case x: ScalaToolScalafmtTarget => t.authorizedPaths == x.files && t.actionTitle.isEmpty
          case _ => false
        }
        if (selected) validateC(t.tool, t.tool match {
          case _: ScalafmtEffectivePreviewTarget if operation == ScalaToolOperation.ScalafmtApply => ScalaToolOperation.ScalafmtEffectivePreview
          case _ => operation.previewOperation
        })
        else Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.write-scope", "exact selected Scala sources", "invalid")
      case _ => Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.write-intent", "explicit application target", "invalid")
    }
    val valid = target != null && target.workspace != null && target.profile != null &&
      target.profile.matches("[a-z][a-z0-9-]{0,63}") && ((ScalaToolTargets.underlying(target), operation) match {
        case (t: ScalaToolBspDiscoveryTarget, ScalaToolOperation.BspTargetDiscovery) => Option(t.source.value).nonEmpty && t.workspace.sourceOption(t.source).nonEmpty
        case (t: MetalsPreparationTarget, ScalaToolOperation.MetalsPrepare) => t.workspace.compilerConfiguration.isEmpty
        case (t: MetalsCodeActionsTarget, ScalaToolOperation.MetalsCodeActions) => _selection_(t.selection) && _diagnostic_(t.diagnostic) && ScalaToolWire.rangeMatches(t.workspace, t.selection.source, t.diagnostic.range)
        case (t: ScalafixPreviewTarget, ScalaToolOperation.ScalafixPreview) => _selection_(t.selection) && _diagnostic_(t.diagnostic) && ScalaToolWire.rangeMatches(t.workspace, t.selection.source, t.diagnostic.range) &&
          t.rule != null && t.rule.matches("[A-Za-z][A-Za-z0-9.]{0,127}") && t.semanticDb.forall(s =>
            s != null && s.path.value.endsWith(".semanticdb") && s.sha256.matches("[0-9a-f]{64}"))
        case (t: ScalafmtEffectivePreviewTarget, ScalaToolOperation.ScalafmtEffectivePreview) =>
          t.files.nonEmpty && t.files.size <= 128 && t.files.distinct == t.files &&
          t.files.forall(p => target.workspace.sourceOption(p).nonEmpty) && ScalafmtResolvedConfiguration.verifyC(t).isSuccess
        case (t: ScalafmtPreviewTarget, ScalaToolOperation.ScalafmtPreview) => t.files != null && t.files.nonEmpty &&
          t.files.size <= 128 && t.files.distinct == t.files && t.files.forall(p => target.workspace.sourceOption(p).nonEmpty) &&
          ScalaToolWorkspaceSnapshot.inputBytesC(target.workspace, t.configuration).isSuccess
        case _ => false
      })
    if (valid) Consequence.unit else Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.intent",
      "bounded typed operation with selected candidate sources", "invalid")
  }

  def resolveC(context: ExecutionContext, target: ScalaToolTarget,
    operation: ScalaToolOperation): Consequence[ResolvedProcessExecution] = for {
    _ <- if (target != null && target.workspace != null) Consequence.unit
      else Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.intent", "typed workspace target", "missing")
    _ <- if (target != null && target.workspace != null && target.workspace.scoped.nonEmpty) {
      val paths = ScalaToolTargets.underlying(target) match {
        case t: ScalaToolBspDiscoveryTarget => Vector(t.source)
        case t: MetalsCodeActionsTarget => Option(t.selection).toVector.map(_.source)
        case t: ScalafixPreviewTarget => Option(t.selection).toVector.map(_.source)
        case t: ScalafmtPreviewTarget => Option(t.files).getOrElse(Vector.empty) :+ t.configuration
        case t: ScalafmtEffectivePreviewTarget => Option(t.files).getOrElse(Vector.empty)
        case _ => Vector.empty
      }
      val selected = paths ++ (target match { case t: ScalaToolApplyTarget => Option(t.authorizedPaths).getOrElse(Vector.empty); case _ => Vector.empty })
      if (selected.forall(p => Option(p).exists(path => target.workspace.scoped.get.entries.exists(e => e.path == path.value && e.kind == "file"))))
        Consequence.unit else Consequence.argumentPolicyViolation("workspace", "scala-tool.execution.selected-path",
          "bound nonlinked project files", "missing or linked")
    } else Consequence.unit
    workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- workspace.admitC(context.cncfCore.scope, target.workspace.target.workspaceId, WorkspacePermission.Manage)
    _ <- if (binding eq target.workspace.binding) ScalaToolWorkspaceSnapshot.verifyC(target.workspace)
      else Consequence.stateConflict("Scala tool selection belongs to a different physical workspace binding")
    _ <- validateC(target, operation)
    _ <- ScalaToolTargets.underlying(target) match {
      case t: ScalafmtEffectivePreviewTarget => ScalafmtResolvedConfiguration.verifyC(t)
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
      request.inputFiles.isEmpty && request.resourceTrees.isEmpty && request.input == (if (metadata.declaration.operation.usesProvisionedLauncher) ProcessExecutionInput.Empty else ProcessExecutionInput.Bytes(metadata.input)) &&
      request.requestedLimits == ProcessExecutionLimits.empty) ScalaToolWorkspaceSnapshot.verifyC(metadata.target.get.workspace)
    else Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.fixed-intent", "runtime-owned Scala tool intent", "unapproved")
}

private[cncf] object ScalaToolProgramDefinition {
  val SandboxToken = "__CNCF_SCALA_TOOL_SANDBOX__"
  val WorkAreaToken = "__CNCF_SCALA_TOOL_WORKAREA__"
  val SocketRootToken = "__CNCF_SCALA_TOOL_SOCKET_ROOT__"
  val SetupHomeArgument = "-Duser.home=__CNCF_METALS_SETUP_HOME__"
  private def _metals_setup_args(declaration: ScalaToolRuntimeDeclaration): Vector[String] =
    SetupHomeArgument +: declaration.toolArguments.filterNot(_.startsWith("-Duser.home="))


  def prepareC(declaration: ScalaToolRuntimeDeclaration): Consequence[PreparedScalaToolProgram] = {
    val paths = Vector(declaration.toolExecutable) ++
      (if (declaration.operation.usesProvisionedLauncher) Vector.empty else Vector(declaration.pythonExecutable)) ++
      (if (declaration.operation.usesProvisionedLauncher) Vector.empty else Vector(declaration.sandboxExecutable)) ++
      declaration.bspExecutable.toVector
    val valid = paths.forall(p => p.isAbsolute && Files.isRegularFile(p) && Files.isExecutable(p)) &&
      (declaration.operation.usesProvisionedLauncher || declaration.pythonExecutable.getFileName.toString.matches("python3(?:\\.[0-9]+)*")) &&
      (declaration.operation.usesProvisionedLauncher || declaration.sandboxExecutable.toString == "/usr/bin/sandbox-exec") &&
      (declaration.operation != ScalaToolOperation.MetalsPrepare || MetalsPreparation.validLauncher(declaration)) &&
      declaration.profile.matches("[a-z][a-z0-9-]{0,63}") &&
      declaration.rules.size <= 64 && declaration.writableCaches.size <= 16 &&
      Vector(declaration.toolArguments, declaration.bspArguments).forall(arguments => arguments.size <= 128 &&
        arguments.forall(a => a != null && !a.exists(c => c.isControl && c != '\t' && c != '\n' && c != '\r')) &&
        arguments.map(_.getBytes(UTF_8).length.toLong).sum <= declaration.limits.argumentBytes.getOrElse(0L)) &&
      declaration.rules.map(_.identity).distinct.size == declaration.rules.size &&
      declaration.rules.forall(_.identity.matches("[A-Za-z][A-Za-z0-9.]{0,127}")) &&
      (declaration.operation.previewOperation == ScalaToolOperation.ScalafmtPreview || declaration.bspExecutable.nonEmpty) &&
      declaration.writableCaches.forall(p => p.isAbsolute && Files.isDirectory(p) && !Files.isSymbolicLink(p))
    for {
      _ <- if (valid) Consequence.unit else Consequence.configurationInvalid("Scala tool requires explicit provisioned executables, supported confinement, BSP and bounded rule policy")
      _ <- declaration.limits.requireFiniteC
      prefix = if (declaration.operation == ScalaToolOperation.MetalsPrepare) _metals_setup_args(declaration)
        else if (declaration.operation.usesDirectWorkspace) declaration.toolArguments
        else Vector("-p", SandboxToken, declaration.pythonExecutable.toString, "-I", "-B", "-c", ScalaToolBridge.source)
      executable = if (declaration.operation.usesProvisionedLauncher) declaration.toolExecutable else declaration.sandboxExecutable
      definition <- ProcessProgramDefinition.fromRuntimeC(declaration.capability, declaration.identity,
        executable.toString, prefix, ProcessArgumentPolicy(prefix), declaration.limits,
        Set.empty, environment = declaration.environment)
    } yield PreparedScalaToolProgram(definition, declaration)
  }

  def specializeC(definition: ProcessProgramDefinition, target: ScalaToolTarget): Consequence[ProcessProgramDefinition] = {
    val metadata = definition._scala_tool_metadata.get
    val declaration = metadata.declaration
    val ruleallowed = ScalaToolTargets.underlying(target) match {
      case t: ScalafixPreviewTarget => declaration.rules.find(_.identity == t.rule).exists(r => !r.semantic || t.semanticDb.nonEmpty)
      case _ => true
    }
    for {
      _ <- if (target.workspace.compilerOutputScope.isEmpty || target.workspace.compilerResourceAudit.nonEmpty) Consequence.unit
        else Consequence.stateConflict("Scala tool compiler output scope has no native resource audit")
      _ <- if (target.workspace.compilerOutputScope.isEmpty || Set(ScalaToolOperation.BspTargetDiscovery,
        ScalaToolOperation.MetalsApply, ScalaToolOperation.ScalafixApply).contains(declaration.operation)) Consequence.unit
        else Consequence.argumentPolicyViolation("workspace", "scala-tool.execution.compiler-output-scope",
          "direct operation that confirms the scope through live BSP", "unsupported operation")
      _ <- if (ruleallowed) Consequence.unit else Consequence.argumentPolicyViolation("rule", "scala-tool.execution.rule",
        "explicit admitted rule and required SemanticDB", "unapproved or missing")
      input = if (declaration.operation.usesProvisionedLauncher) Vector.empty[Byte]
        else ScalaToolWire.input(target, declaration).noSpaces.getBytes(UTF_8).toVector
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
    val paths = ScalaToolTargets.underlying(target) match {
      case t: ScalaToolBspDiscoveryTarget => Vector(t.source)
      case t: MetalsCodeActionsTarget => Vector(t.selection.source)
      case t: ScalafixPreviewTarget => Vector(t.selection.source)
      case t: ScalaToolScalafmtTarget => t.files
      case _ => Vector.empty
    }
    val selected = paths ++ (target match { case t: ScalaToolApplyTarget => t.authorizedPaths; case _ => Vector.empty })
    val sources = if (declaration.operation.usesDirectWorkspace)
      selected.distinct.flatMap(target.workspace.sourceOption) else target.workspace.sources
    val base = Json.obj("schema" -> Json.fromString("cncf.scala-tool.input.v1"),
      "operation" -> Json.fromString(declaration.operation.wireName),
      "candidate" -> Json.fromString(target.workspace.target.candidate), "digest" -> Json.fromString(target.workspace.digest),
      "originalRoot" -> Json.fromString(target.workspace.binding.workingDirectoryC.toOption.get.toString),
      "tool" -> Json.fromValues((declaration.toolExecutable.toString +: declaration.toolArguments).map(Json.fromString)),
      "bsp" -> Json.fromValues((declaration.bspExecutable.toVector.map(_.toString) ++ declaration.bspArguments).map(Json.fromString)),
      "sources" -> Json.obj(sources.map(s => s.path.value -> Json.fromString(s.sha256))*),
      "maximumBytes" -> Json.fromLong(math.min(declaration.limits.stdoutBytes.get, 4L * 1024L * 1024L)),
      "timeoutMillis" -> Json.fromLong(math.max(1L, declaration.limits.executionTimeoutMillis.get - 2000L)))
    def _project_(selection: ScalaToolProjectSelection, diagnostic: ScalaToolDiagnostic): Json = base.mapObject(_
      .add("source", Json.fromString(selection.source.value)).add("buildTarget", Json.fromString(selection.buildTarget))
      .add("sourceSet", Json.fromString(selection.sourceSet.toString.toLowerCase(java.util.Locale.ROOT)))
      .add("diagnostic", _diagnostic(diagnostic)))
    val application = target match {
      case t: ScalaToolApplyTarget => Some(t)
      case _ => None
    }
    val prepared = ScalaToolTargets.underlying(target) match {
      case t: ScalaToolBspDiscoveryTarget => base.mapObject(_.add("source", Json.fromString(t.source.value)))
      case t: MetalsCodeActionsTarget => _project_(t.selection, t.diagnostic)
      case t: ScalafixPreviewTarget => _project_(t.selection, t.diagnostic).mapObject(_
        .add("rule", Json.fromString(t.rule)).add("semantic", Json.fromBoolean(declaration.rules.find(_.identity == t.rule).exists(_.semantic)))
        .add("semanticDb", t.semanticDb.fold(Json.Null)(s => Json.obj(
          "path" -> Json.fromString(s.path.value), "sha256" -> Json.fromString(s.sha256)))))
      case t: ScalafmtEffectivePreviewTarget => base.mapObject(_
        .add("files", Json.fromValues(t.files.map(p => Json.fromString(p.value))))
        .add("configurationSha256", Json.fromString(t.configuration.sha256)))
      case t: ScalafmtPreviewTarget => base.mapObject(_.add("files", Json.fromValues(t.files.map(p => Json.fromString(p.value))))
        .add("configuration", Json.fromString(t.configuration.value))
        .add("configurationSha256", Json.fromString(ScalaToolWorkspaceSnapshot.sha256(
          ScalaToolWorkspaceSnapshot.inputBytesC(t.workspace, t.configuration).toOption.get))))
      case _ => throw new IllegalArgumentException("Unsupported nested Scala tool target")
    }
    application.fold(prepared)(a => prepared.mapObject(_.add("apply", Json.fromBoolean(true))
      .add("authorizedPaths", Json.fromValues(a.authorizedPaths.map(p => Json.fromString(p.value))))
      .add("actionTitle", a.actionTitle.fold(Json.Null)(Json.fromString))))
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
      actions <- _sequence(actionvalues.map(decodeAction(target.workspace, _, mirror)))
      filevalues <- cursor.get[Vector[Json]]("files").toOption.filter(_.size <= 128)
      files <- _sequence(filevalues.map(_file(target.workspace, _)))
      rule <- cursor.get[Option[String]]("rule").toOption
      config <- cursor.get[Option[String]]("configurationSha256").toOption
      _ <- Option.when(ScalaToolTargets.underlying(target) match {
        case t: MetalsCodeActionsTarget => files.isEmpty && rule.isEmpty && config.isEmpty &&
          (disposition != ScalaToolDisposition.Proposed || actions.nonEmpty)
        case t: ScalafixPreviewTarget => actions.isEmpty && files.forall(_.path == t.selection.source) &&
          rule.contains(t.rule) && config.isEmpty && (disposition != ScalaToolDisposition.Proposed || files.exists(_.proposedText.nonEmpty))
        case t: ScalafmtPreviewTarget => actions.isEmpty && rule.isEmpty &&
          config == ScalaToolWorkspaceSnapshot.inputBytesC(t.workspace, t.configuration).toOption.map(ScalaToolWorkspaceSnapshot.sha256) &&
          (if (files.nonEmpty) files.map(_.path) == t.files else !Set(ScalaToolDisposition.Proposed, ScalaToolDisposition.Empty).contains(disposition)) &&
          (disposition != ScalaToolDisposition.Proposed || files.exists(_.disposition == "changed"))
        case _ => false
      })(())
      _ <- Option.when(disposition != ScalaToolDisposition.Empty || actions.isEmpty)(())
    } yield ScalaToolObservation(disposition, reason, version, project, actions, files, rule, config)
  }

  private def _project_evidence(target: ScalaToolTarget, json: Json, mirror: Option[Path],
    disposition: ScalaToolDisposition): Option[Option[ScalaToolProjectEvidence]] = {
    val selection = ScalaToolTargets.underlying(target) match {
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

  private[cncf] def decodeAction(reference: ScalaToolWorkspaceReference, json: Json, mirror: Option[Path]): Option[ScalaToolCodeAction] = for {
    _ <- Option.when(json.asObject.exists(_.keys.toSet == Set("title", "kind", "edits")))(())
    title <- json.hcursor.get[String]("title").toOption.filter(x => x.nonEmpty && x.length <= 8192)
    kind <- json.hcursor.get[Option[String]]("kind").toOption
    edits <- json.hcursor.get[Vector[Json]]("edits").toOption.filter(x => x.nonEmpty && x.size <= 256)
    decoded <- _sequence(edits.map { edit => for {
      _ <- Option.when(edit.asObject.exists(_.keys.toSet == Set("path", "sourceSha256", "range", "newText")))(())
      path <- edit.hcursor.get[String]("path").toOption.flatMap(WorkspaceRelativePath.parseC(_).toOption)
      hash <- edit.hcursor.get[String]("sourceSha256").toOption.filter(h => reference.sourceOption(path).exists(_.sha256 == h))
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

  def editedText(reference: ScalaToolWorkspaceReference, path: WorkspaceRelativePath,
    edits: Vector[ScalaToolTextEdit]): Option[String] =
    ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).toOption.flatMap(editedText(_, edits))

  def editedText(original: Vector[Byte], edits: Vector[ScalaToolTextEdit]): Option[String] = try {
    val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(original.toArray)).toString
    val offsets = edits.map(edit => _offsetsText(text, edit.range).map { case (start, end) => (start, end, edit.newText) })
    _sequence(offsets).map(_.sortBy(_._1).reverse.foldLeft(text) { case (current, (start, end, value)) =>
      current.substring(0, start) + value + current.substring(end)
    })
  } catch { case NonFatal(_) => None }

  private def _offsets(reference: ScalaToolWorkspaceReference, path: WorkspaceRelativePath,
    range: ScalaToolRange): Option[(Int, Int)] = try {
    val bytes = ScalaToolWorkspaceSnapshot.inputBytesC(reference, path).toOption.get
    val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toArray)).toString
    _offsetsText(text, range)
  } catch { case NonFatal(_) => None }

  private def _offsetsText(text: String, range: ScalaToolRange): Option[(Int, Int)] = try {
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
    hash <- json.hcursor.get[String]("sourceSha256").toOption.filter(h => reference.sourceOption(path).exists(_.sha256 == h))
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
root_identity = (root.stat().st_dev, root.stat().st_ino)
application = request.get('apply', False)
area = pathlib.Path(sys.argv[1]).resolve() if application else root.parent
limit = min(request['maximumBytes'], 4194304)
deadline = time.monotonic() + request['timeoutMillis'] / 1000
children = []
rpcs = []
environment = dict(os.environ)
environment['TMPDIR'] = str(area / 'tmp')
(area / 'tmp').mkdir()
environment['COURSIER_MODE'] = 'offline'
# Both sbt's boot and steady-state IPC need a short local socket directory.
socket_area = pathlib.Path(sys.argv[2]).resolve() if application else None
if socket_area is not None:
    environment['XDG_RUNTIME_DIR'] = str(socket_area)
    environment['SBT_GLOBAL_SERVER_DIR'] = str(socket_area)
    environment['TMPDIR'] = str(socket_area)
environment['JAVA_TOOL_OPTIONS'] = environment.get('JAVA_TOOL_OPTIONS', '') + ' -Djava.io.tmpdir=' + (str(socket_area) if application else json.dumps(str(area / 'tmp')))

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
    if application:
        sys.stderr.write('CNCF-SCALA-TOOL-CHILD exited=' + str(child.returncode) + '\n')
        if child.returncode != 0 and captures[0]: sys.stderr.buffer.write(captures[0])
        sys.stderr.flush()
    return child.returncode, bytes(captures[0]).decode('utf-8', errors='strict')

def path_for(name):
    if (root.stat().st_dev, root.stat().st_ino) != root_identity:
        raise ToolFailed('workspace-root-replaced')
    path = root / name
    current = root
    for part in path.relative_to(root).parts:
        current = current / part
        if current.is_symlink(): raise ToolFailed('linked-source-path')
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
        self.diagnostics = {}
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
                if value.get('method') == 'textDocument/publishDiagnostics':
                    params = value.get('params', {})
                    if isinstance(params.get('uri'), str): self.diagnostics[params['uri']] = params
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
        if application and self.diagnostics:
            sys.stderr.write('CNCF-SCALA-TOOL-DIAGNOSTICS ' + json.dumps(self.diagnostics, separators=(',', ':')) + '\n')
            sys.stderr.flush()
        if self.pipeerrors: raise ToolFailed(self.pipeerrors[0])

created_bsp = None
created_bsp_directory = False
def prepare_bsp():
    global created_bsp, created_bsp_directory
    directory = root / '.bsp'
    if application:
        if directory.is_symlink(): raise Ineligible('linked-bsp-directory')
        if directory.exists():
            entries = list(directory.iterdir())
            if len(entries) > 1: raise Ineligible('ambiguous-existing-bsp-connections')
            if entries:
                path = entries[0]
                if path.is_symlink() or not path.is_file(): raise Ineligible('unsupported-bsp-layout')
                value = json.loads(path.read_text(encoding='utf-8'))
                languages = value.get('languages')
                if value.get('argv') != request['bsp'] or not isinstance(languages, list) or 'scala' not in languages or len(languages) != len(set(languages)) or not set(languages).issubset({'scala', 'java'}):
                    raise Ineligible('unprovisioned-existing-bsp-connection')
                return
        else:
            directory.mkdir()
            created_bsp_directory = True
        created_bsp = directory / 'cncf.json'
        with created_bsp.open('x', encoding='utf-8') as output:
            json.dump(dict(name='cncf', argv=request['bsp'], version='1', bspVersion='2.1.0', languages=['scala', 'java']), output)
        return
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
    if not application: prepare_bsp()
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
        if application: prepare_bsp()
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

def apply_text(name, text):
    if name not in request['authorizedPaths']: raise Ineligible('edit-outside-authorized-paths')
    path = path_for(name)
    source(name)  # compare original digest immediately before mutation
    before = path.stat(follow_symlinks=False)
    with os.fdopen(os.open(path, os.O_RDWR | os.O_NOFOLLOW), 'r+b') as output:
        current = os.fstat(output.fileno())
        if (current.st_dev, current.st_ino) != (before.st_dev, before.st_ino): raise ToolFailed('source-identity-changed')
        if hashlib.sha256(output.read()).hexdigest() != request['sources'][name]: raise ToolFailed('source-changed-before-apply')
        output.seek(0); output.write(text.encode('utf-8')); output.truncate(); output.flush(); os.fsync(output.fileno())

def apply_action(action):
    grouped = {}
    for edit in action['edits']:
        if edit['path'] not in request['authorizedPaths']: raise Ineligible('edit-outside-authorized-paths')
        grouped.setdefault(edit['path'], []).append(edit)
    outputs = {}
    for name, values in grouped.items():
        text = source(name)
        lines = text.splitlines(keepends=True) or ['']
        if text.endswith(('\n', '\r')): lines.append('')
        def position(value):
            return sum(len(line.encode('utf-16-le')) for line in lines[:value['line']]) + value['character'] * 2
        encoded = text.encode('utf-16-le')
        for edit in sorted(values, key=lambda x: position(x['range']['start']), reverse=True):
            start, end = position(edit['range']['start']), position(edit['range']['end'])
            encoded = encoded[:start] + edit['newText'].encode('utf-16-le') + encoded[end:]
        outputs[name] = encoded.decode('utf-16-le')
    changed = [(name, text) for name, text in outputs.items() if text != source(name)]
    for name, text in changed: apply_text(name, text)
    return bool(changed)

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
        if application:
            while True:
                if lsp.pipeerrors: raise ToolFailed('diagnostic-capture-failure')
                publication = lsp.diagnostics.get(uri, {})
                if publication.get('version') not in (None, 1): raise Ineligible('stale-diagnostic-version')
                found = [d for d in publication.get('diagnostics', []) if all(d.get(k) == v for k, v in diagnostic.items())]
                if len(found) > 1: raise Ineligible('diagnostic-not-current-or-ambiguous')
                if len(found) == 1: break
                time.sleep(min(0.05, remaining()))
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
        if proposed:
            if application:
                selected = [a for a in proposed if request['actionTitle'] is None or a['title'] == request['actionTitle']]
                if len(selected) != 1:
                    return dict(status='unavailable', reason='action-selection-ambiguous-or-missing', engineVersion=version, actions=proposed)
                if not apply_action(selected[0]):
                    return dict(status='empty', reason='selected-action-noop', engineVersion=version)
            return dict(status='proposed', reason='applied-code-action' if application else 'bounded-code-actions', engineVersion=version, actions=proposed)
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
        values = {key: [value for field, value in fields if field == key] for key in (2, 3, 11)}
        if len(values[2]) != 1: raise ToolFailed('semanticdb-document-uri')
        uri = values[2][0].decode('utf-8')
        if urllib.parse.unquote(uri) != request['source']: continue
        text = source(request['source'])
        md5 = hashlib.md5(text.encode('utf-8')).hexdigest()
        hastext = len(values[3]) == 1 and values[3][0].decode('utf-8') == text
        hasmd5 = len(values[11]) == 1 and values[11][0].decode('ascii').lower() == md5
        if not (hastext or hasmd5) or (values[3] and not hastext) or (values[11] and not hasmd5) or len(values[3]) > 1 or len(values[11]) > 1:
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
    original = source(request['source'])
    args = ['--rules', request['rule'], '--scala-version', observed['scalaVersion'],
        '--files', str(root / request['source'])]
    if not application: args += ['--stdout']
    # Keep the compiler binary version separate from its effective source dialect.
    # Repeated equals-form values preserve each exact BSP option, including leading '-'.
    args += ['--scalac-options=' + option for option in observed['compilerOptions']]
    if semantic:
        args += ['--semanticdb-targetroots', semantic, '--classpath', os.pathsep.join(observed['classpath'])]
    code, output = bounded_run(request['tool'] + args)
    if code != 0: return dict(status='failed', reason='scalafix-nonzero', engineVersion=version.strip(), rule=request['rule'])
    if application: output = path_for(request['source']).read_text(encoding='utf-8')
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
        if application and status == 'changed': apply_text(name, formatted)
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
if request['operation'] in ('scalafix-preview', 'scalafix-apply'): result['rule'] = request['rule']
try:
    if request['operation'] in ('scalafmt-preview', 'scalafmt-apply'): result.update(scalafmt())
    else:
        observed = project()
        result['project'] = observed
        result.update(metals(observed) if request['operation'] in ('metals-code-actions', 'metals-apply') else scalafix(observed))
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
if created_bsp is not None:
    try:
        value = json.loads(created_bsp.read_text(encoding='utf-8'))
        if created_bsp.is_symlink() or value.get('argv') != request['bsp']: raise ToolFailed('bsp-connection-replaced')
        created_bsp.unlink()
        if created_bsp_directory: created_bsp.parent.rmdir()
    except Exception: result.update(status='failed', reason='bsp-connection-cleanup-conflict')
encoded = json.dumps(result, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
if len(encoded) > limit: raise ToolFailed('proposal-output-limit')
sys.stdout.buffer.write(encoded + b'\n')
sys.stdout.buffer.flush()
"""
}

/** Application consumes the existing command driver; it is never a child launcher. */
private[cncf] object ScalaToolApplication {
  private final class Stop(val disposition: ScalaToolDisposition, val reason: String,
    val causeConclusion: Option[Conclusion] = None) extends RuntimeException(reason)
  private final class CompilerOutputUnverified(val reason: String) extends RuntimeException(reason)
  private final case class BspConnection(path: Path, name: Option[String], argv: Vector[String],
    languages: Vector[String])
  private def _stop(reason: String, disposition: ScalaToolDisposition = ScalaToolDisposition.Failed): Nothing =
    throw new Stop(disposition, reason)
  private def _take[A](value: Consequence[A]): A = value match {
    case Consequence.Success(x) => x
    case Consequence.Failure(c) => throw new Stop(ScalaToolDisposition.Failed, "process-transport-or-admission-failure", Some(c))
  }
  private def _text(value: Json, name: String): String = value.hcursor.get[String](name).toOption.getOrElse(_stop("missing-" + name))
  private def _array(value: Json, name: String): Vector[Json] = value.hcursor.get[Vector[Json]](name).toOption.getOrElse(_stop("missing-" + name))
  private def _strings(value: Json, name: String): Vector[String] = value.hcursor.get[Vector[String]](name).toOption
    .filter(_.size <= 8192).getOrElse(_stop("invalid-" + name))
  private def _obj(values: (String, Json)*): Json = Json.obj(values*)
  private def _string(value: String): Json = Json.fromString(value)
  private def _list(values: Vector[String]): Json = Json.fromValues(values.map(_string))

  def executeC(target: ScalaToolTarget, operation: ScalaToolOperation, execution: ResolvedProcessExecution,
    run: (ResolvedProcessExecution, Option[ProcessExecutionDialogue => Consequence[Unit]]) => Consequence[ProcessExecutionDialogueResult],
    verifyMetals: (ScalaToolTarget, ResolvedProcessExecution) => Consequence[MetalsPreparationResult] =
      (_, _) => Consequence.configurationInvalid("Metals setup verification is unavailable")
  ): Consequence[ScalaToolExecutionResult] = executeAttemptC(target, operation, execution, run, verifyMetals).flatMap {
    case ScalaToolExecutionAttempt.Observed(result) => Consequence.success(result)
    case ScalaToolExecutionAttempt.DiscoveryNotStarted(_, conclusion) => Consequence.Failure(conclusion)
    case ScalaToolExecutionAttempt.UncertainEffects(_, _, conclusion, _, _) => Consequence.Failure(conclusion)
    case ScalaToolExecutionAttempt.Uncertain(_, _, conclusion) => Consequence.Failure(conclusion)
    case ScalaToolExecutionAttempt.AdmissionRejected(_, _, conclusion) => Consequence.Failure(conclusion)
  }

  /** Complete JSON equality applies within a single already URI/version-checked publication only. */
  def matchingDiagnostics(diagnostics: Vector[Json], selected: Json): Vector[Json] = diagnostics.distinct.filter(value =>
    selected.asObject.exists(_.toVector.forall { case (key, expected) => value.hcursor.downField(key).focus.contains(expected) }))

  def executeAttemptC(target: ScalaToolTarget, operation: ScalaToolOperation, execution: ResolvedProcessExecution,
    run: (ResolvedProcessExecution, Option[ProcessExecutionDialogue => Consequence[Unit]]) => Consequence[ProcessExecutionDialogueResult],
    verifyMetals: (ScalaToolTarget, ResolvedProcessExecution) => Consequence[MetalsPreparationResult] =
      (_, _) => Consequence.configurationInvalid("Metals setup verification is unavailable")
  ): Consequence[ScalaToolExecutionAttempt] = {
    val application = if (operation.isApplication) target match {
      case value: ScalaToolApplyTarget => Some(value)
      case _ => None
    } else None
    val scopedPreimages = application.filter(_.workspace.scoped.nonEmpty).map { selected =>
      selected.authorizedPaths.foldLeft(Consequence.success(Vector.empty[ScalaToolSnapshotFile])) { (prior, path) => for {
        files <- prior
        bytes <- ScalaToolWorkspaceSnapshot.inputBytesC(selected.workspace, path)
        _ <- if (files.map(_.bytes.size.toLong).sum + bytes.size <= 64L * 1024L * 1024L) Consequence.unit
          else Consequence.argumentPolicyViolation("workspace", "scala-tool.execution.preimage-limit",
            "bounded authorized source preimages", "exceeded")
      } yield files :+ ScalaToolSnapshotFile(path.value, bytes, ScalaToolWorkspaceSnapshot.sha256(bytes)) }.flatMap { files =>
        ScalaToolWorkspaceSnapshot.verifyC(selected.workspace).map(_ => files)
      }
    }
    scopedPreimages match {
      case Some(Consequence.Failure(c)) =>
        return Consequence.success(ScalaToolExecutionAttempt.AdmissionRejected(target, operation, c))
      case _ => ()
    }
    var discovery = Option.empty[ScalaToolBspDiscoveryObservation]
    val receipts = scala.collection.mutable.ArrayBuffer.empty[ProcessExecutionResult]
    var protocolfailure = Option.empty[Conclusion]
    var timedoutPrimaryEof = Option.empty[Stop]
    var observed = ScalaToolObservation(ScalaToolDisposition.Failed, "application-not-started")
    var project = Option.empty[ScalaToolProjectEvidence]
    var inputevidence = Option.empty[ScalaToolDirectInputEvidence]
    var failure = Option.empty[Conclusion]
    var executionuncertain = false
    var scopeconfirmed = target.workspace.compilerOutputScope.isEmpty
    var formatterversion = Option.empty[String]
    val formatterdigest = ScalaToolTargets.underlying(target) match {
      case value: ScalafmtEffectivePreviewTarget => Some(value.configuration.sha256)
      case value: ScalafmtPreviewTarget => ScalaToolWorkspaceSnapshot.inputBytesC(value.workspace, value.configuration).toOption.map(ScalaToolWorkspaceSnapshot.sha256)
      case _ => None
    }
    var temporaryconfiguration = Option.empty[Path]
    val metadata = execution.definition._scala_tool_metadata.get
    val declaration = metadata.declaration
    if (declaration.operation != operation) return Consequence.argumentPolicyViolation("scalaTool",
      "scala-tool.execution.fixed-intent", "matching admitted operation", "crossed")
    val root = _take(metadata.binding.workingDirectoryC)
    val parser = JawnParser(allowDuplicateKeys = false)
    def _record_(command: ResolvedProcessExecution, protocol: Option[ProcessExecutionDialogue => Consequence[Unit]]): ProcessExecutionResult = {
      val result = run(command, protocol) match {
        case Consequence.Success(value) => value
        case Consequence.Failure(c) =>
          executionuncertain = true
          throw new Stop(ScalaToolDisposition.Unverified, "process-result-unavailable", Some(c))
      }
      receipts += result.processResult
      result.protocolFailure.foreach(c => protocolfailure = Some(protocolfailure.fold(c)(_ ++ c)))
      result.processResult
    }
    def _command_(phase: String, suffix: Vector[String] = Vector.empty,
      jvmOptions: Vector[String] = Vector.empty): ResolvedProcessExecution = {
      _take(ScalaToolWorkspaceSnapshot.verifyC(target.workspace))
      temporaryconfiguration.foreach { path =>
        val before = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        if (!before.isRegularFile || before.size > ScalafmtResolvedConfiguration.MAXIMUM_BYTES)
          _stop("formatter-temporary-configuration-changed")
        val bytes = Using.resource(Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))(
          _.readNBytes(ScalafmtResolvedConfiguration.MAXIMUM_BYTES + 1).toVector)
        val after = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        if (!after.isRegularFile || before.fileKey != after.fileKey ||
          ScalaToolWorkspaceSnapshot.sha256(bytes) != formatterdigest.get) _stop("formatter-temporary-configuration-changed")
      }
      val bsp = phase == "bsp"
      val executable = if (bsp) declaration.bspExecutable.getOrElse(_stop("bsp-not-provisioned")) else declaration.toolExecutable
      val arguments = jvmOptions ++ (if (bsp) declaration.bspArguments else declaration.toolArguments) ++ suffix
      _take(ProcessArgumentPolicy(arguments).validateC(Vector.empty, execution.effectiveLimits))
      val base = _take(ProcessProgramDefinition.fromRuntimeC(declaration.capability, declaration.identity,
        executable.toString, arguments, ProcessArgumentPolicy(arguments), execution.effectiveLimits,
        Set.empty, environment = declaration.environment))
      ResolvedProcessExecution(execution.request.copy(input = ProcessExecutionInput.Empty),
        ProcessProgramDefinition.bindPrepared(base, scalaTool = Some(metadata)), execution.effectiveLimits)
    }
    def _complete_(result: ProcessExecutionResult): Unit = {
      if (Vector(result.stdout, result.stderr).exists(c => c.truncated || c.content.size.toLong != c.byteCount)) _stop("incomplete-tool-capture")
      result.termination match {
        case ProcessExecutionTermination.Exited(0) => ()
        case ProcessExecutionTermination.TimedOut => _stop("tool-protocol-timeout", ScalaToolDisposition.TimedOut)
        case ProcessExecutionTermination.NotStarted => _stop("tool-not-started", ScalaToolDisposition.Unavailable)
        case _ => _stop("tool-process-not-successful")
      }
    }
    def _source_(path: WorkspaceRelativePath): String = {
      val bytes = _take(ScalaToolWorkspaceSnapshot.readBoundedC(metadata.binding, path, 64L * 1024L * 1024L))
      if (!target.workspace.sourceOption(path).exists(_.sha256 == ScalaToolWorkspaceSnapshot.sha256(bytes))) _stop("stale-source")
      UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toArray)).toString
    }
    def _local_(uri: String): Path =
      _take(ScalaToolLocalPaths.sourceC(root, uri, directory = false)).getOrElse(_stop("unavailable-source-uri"))
    def _name_(uri: String): WorkspaceRelativePath = {
      val path = _local_(uri)
      val name = _take(WorkspaceRelativePath.parseC(root.relativize(path).iterator().asScala.mkString("/")))
      val allowed = application.map(_.authorizedPaths).getOrElse(ScalaToolTargets.underlying(target) match {
        case t: MetalsCodeActionsTarget => Vector(t.selection.source)
        case t: ScalafixPreviewTarget => Vector(t.selection.source)
        case t: ScalaToolScalafmtTarget => t.files
        case _ => Vector.empty
      })
      if (!allowed.contains(name) || target.workspace.sourceOption(name).isEmpty) _stop("unselected-edit-source")
      name
    }
    def _write_(path: WorkspaceRelativePath, text: String): Unit = {
      if (!application.get.authorizedPaths.contains(path)) _stop("edit-outside-authorized-paths", ScalaToolDisposition.Ineligible)
      _source_(path)
      val actual = _take(metadata.binding.resolveRelativeC(path))
      val before = Files.readAttributes(actual, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      Using.resource(Files.newByteChannel(actual, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { channel =>
        val bytes = new ByteArrayOutputStream
        val buffer = java.nio.ByteBuffer.allocate(8192)
        var count = channel.read(buffer)
        while (count >= 0) {
          if (bytes.size.toLong + count > 64L * 1024L * 1024L) _stop("source-input-limit")
          bytes.write(buffer.array(), 0, count); buffer.clear(); count = channel.read(buffer)
        }
        val after = Files.readAttributes(actual, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        if (!before.isRegularFile || before.fileKey != after.fileKey ||
          !target.workspace.sourceOption(path).exists(_.sha256 == ScalaToolWorkspaceSnapshot.sha256(bytes.toByteArray.toVector)))
          _stop("source-changed-before-apply")
        _take(metadata.binding.resolveRelativeC(path))
        channel.position(0)
        val output = java.nio.ByteBuffer.wrap(text.getBytes(UTF_8))
        while (output.hasRemaining) channel.write(output)
        channel.truncate(text.getBytes(UTF_8).length.toLong)
      }
    }
    def _dialogue_[A](command: ResolvedProcessExecution, shutdown: String, exit: String)(body: Rpc => A): A = {
      var answer = Option.empty[A]
      var primary = Option.empty[Throwable]
      var bodyfailure = Option.empty[Throwable]
      val native = _record_(command, Some { channel =>
        val rpc = new Rpc(channel, parser, execution.effectiveLimits.stdoutBytes.get,
          execution.effectiveLimits.stdinBytes.get)
        try answer = Some(body(rpc)) catch { case NonFatal(e) => bodyfailure = Some(e); primary = Some(e) }
        try { rpc.call(shutdown, Json.Null); rpc.notify(exit, Json.Null) }
        catch { case NonFatal(e) =>
          val conclusion = Conclusion.from(e)
          protocolfailure = Some(protocolfailure.fold(conclusion)(_ ++ conclusion))
          if (primary.isEmpty) primary = Some(e)
        }
        // Protocol failure stays separate from a genuine successful process exit.
        // If shutdown failed, return its real failure so the driver cancels/awaits the child.
        if (protocolfailure.nonEmpty) Consequence.Failure(protocolfailure.get) else Consequence.unit
      })
      // Only the result of this exact dialogue can qualify its primary EOF.
      bodyfailure.collect { case stop: Stop if stop.reason == "rpc-eof" &&
        native.termination == ProcessExecutionTermination.TimedOut => stop }.foreach { stop =>
        timedoutPrimaryEof = Some(stop)
      }
      primary.foreach(throw _)
      _complete_(native)
      answer.getOrElse(_stop("missing-protocol-result"))
    }
    def _scope_path_(uri: String, directory: Option[Boolean]): (Path, Option[Boolean]) =
      ScalaToolLocalPaths.compilerScopePathC(root, uri, directory).toOption.getOrElse(
        throw new CompilerOutputUnverified("compiler-output-bsp-path-unavailable"))
    def _confirm_outputs_(rpc: Rpc, targets: Vector[(Json, Json)], outputs: Vector[Path]): Unit = {
      val bases = targets.map { case (value, identity) =>
        val base = value.hcursor.get[String]("baseDirectory").toOption.getOrElse(
          throw new CompilerOutputUnverified("compiler-output-bsp-base-unavailable"))
        val (path, exists) = _scope_path_(base, Some(true))
        if (exists.isEmpty) throw new CompilerOutputUnverified("compiler-output-bsp-base-unavailable")
        identity -> path
      }
      val moduleOutputs = outputs.filterNot(output => target.workspace.scoped.exists(_.metalsMetaBuild) &&
        output == root.resolve(ScalaToolWorkspaceSnapshot.metalsMetaBuildOutputDirectory) &&
        !bases.exists(_._2 == output.getParent))
      val relevant = bases.filter { case (_, base) => moduleOutputs.exists(_.getParent == base) }
      if (!moduleOutputs.forall(output => relevant.exists(_._2 == output.getParent)))
        throw new CompilerOutputUnverified("compiler-output-bsp-module-mismatch")
      if (relevant.isEmpty) return
      val items = _scope_items_(rpc, "buildTarget/outputPaths", relevant.map(_._1))
      val reported = relevant.map { case (identity, base) =>
        val paths = _array(items(identity), "outputPaths")
        if (paths.size > 8192) throw new CompilerOutputUnverified("compiler-output-bsp-path-limit")
        val directories = paths.flatMap { item =>
          val kind = item.hcursor.get[Int]("kind").toOption.filter(Set(1, 2)).getOrElse(
            throw new CompilerOutputUnverified("compiler-output-bsp-path-kind"))
          val (path, _) = _scope_path_(_text(item, "uri"), Some(kind == 2))
          Option.when(kind == 2)(path)
        }
        base -> directories
      }
      if (!moduleOutputs.forall(output => reported.exists { case (base, directories) =>
        base == output.getParent && directories.exists(_.startsWith(output))
      })) throw new CompilerOutputUnverified("compiler-output-bsp-output-mismatch")
    }
    def _scope_items_(rpc: Rpc, method: String, identities: Vector[Json]): Map[Json, Json] = {
      val items = _array(rpc.call(method, _obj("targets" -> Json.arr(identities*))), "items")
      val observations = items.map(item => item.hcursor.downField("target").focus.getOrElse(
        throw new CompilerOutputUnverified("compiler-output-bsp-target-mismatch")) -> item)
      if (observations.size != identities.size || observations.map(_._1).toSet != identities.toSet)
        throw new CompilerOutputUnverified("compiler-output-bsp-target-mismatch")
      observations.toMap
    }
    def _verify_compiler_inputs_(changed: String): Unit = target.workspace.compilerConfiguration.foreach { configuration =>
      val unchanged = try SbtCompilerCapture.configurationUnchanged(configuration) catch {
        case NonFatal(_) => throw new CompilerOutputUnverified("compiler-input-observation-unavailable")
      }
      if (!unchanged) throw new CompilerOutputUnverified(changed)
    }
    def _targets_(source: WorkspaceRelativePath): Vector[ScalaToolBspTargetEvidence] = {
      _bsp_connection_()
      val sourcepath = root.resolve(source.value).toRealPath()
      _source_(source)
      val compiler = target.workspace.compilerConfiguration
      compiler.foreach { configuration =>
        if (!configuration.sources.exists(_.path == sourcepath.toString))
          throw new CompilerOutputUnverified("compiler-bsp-source-not-in-failed-configuration")
      }
      val compilerscope = target.workspace.compilerOutputScope
      val outputs = compilerscope.toVector.flatMap(_.outputDirectories).map(root.resolve(_))
      val comparisonoutputs = outputs ++ Option.when(target.workspace.scoped.exists(!_.historicalBsp))(
        root.resolve(ScalaToolWorkspaceSnapshot.bspOutputDirectory))
      val protecteddirectories = compilerscope.toVector.flatMap(_.protectedDirectories).map(root.resolve(_))
      val protectedfiles = compilerscope.fold(Set.empty[Path]) { _ =>
        target.workspace.scoped.iterator.flatMap(_.entries).filter(_.kind == "file")
          .map(entry => root.resolve(entry.path)).toSet
      }
      def _check_input_(uri: String, directory: Option[Boolean], reason: String): Unit = {
        val (path, exists) = _scope_path_(uri, directory)
        val isdirectory = exists.orElse(directory).contains(true)
        val intersects = comparisonoutputs.filter(output => path.startsWith(output) || (isdirectory && output.startsWith(path)))
        if (intersects.nonEmpty && (exists.nonEmpty || directory.contains(true))) {
          val covered = if (isdirectory) intersects.forall { output =>
            val relevant = if (path.startsWith(output)) path else output
            protecteddirectories.exists(relevant.startsWith(_))
          } else protectedfiles.contains(path) || protecteddirectories.exists(path.startsWith(_))
          if (!covered) throw new CompilerOutputUnverified(reason)
        }
      }
      val candidates = _dialogue_(_command_("bsp"), "build/shutdown", "build/exit") { rpc =>
        val initialized = rpc.call("build/initialize", _obj("displayName" -> _string("CNCF Scala tools"), "version" -> _string("1"),
          "bspVersion" -> _string("2.1.0"), "rootUri" -> _string(root.toUri.toString),
          "capabilities" -> _obj("languageIds" -> _list(Vector("scala", "java")))))
        if (_text(initialized, "bspVersion").isEmpty) _stop("bsp-initialization-unavailable", ScalaToolDisposition.Unavailable)
        rpc.notify("build/initialized", Json.obj())
        val targets = _array(rpc.call("workspace/buildTargets", Json.obj()), "targets")
        if (targets.size > 512) _stop("bsp-target-limit")
        val identities = targets.map(value => value.hcursor.downField("id").focus.getOrElse(_stop("missing-target-id")))
        val uris = identities.map(value => _text(value, "uri"))
        if (uris.exists(value => value.isEmpty || value.length > 8192 || value.exists(_.isControl)) || uris.distinct.size != uris.size)
          _stop("duplicate-or-invalid-bsp-target")
        // sbt's BSP resources query evaluates managedResources. The settings audit already checked declared resource roots.
        if (outputs.nonEmpty) _confirm_outputs_(rpc, targets.zip(identities), outputs)
        val associated = compiler match {
          case Some(configuration) =>
            val matched = targets.zip(identities).filter { case (value, identity) =>
              ScalaToolLocalPaths.sbtTargetMatches(root, _text(identity, "uri"),
                value.hcursor.get[String]("baseDirectory").toOption.getOrElse(""),
                _strings(value, "tags").contains("test"), configuration)
            }
            if (matched.size != 1) throw new CompilerOutputUnverified("compiler-bsp-target-not-unique")
            matched
          case None => targets.zip(identities).filter { case (_, identity) =>
            val params = _obj("targets" -> Json.arr(identity))
            val sources = _array(rpc.call("buildTarget/sources", params), "items")
            if (sources.size != 1 || !sources.head.hcursor.downField("target").focus.contains(identity)) _stop("crossed-bsp-sources")
            val entries = _array(sources.head, "sources")
            if (entries.size > 16384) _stop("bsp-source-limit")
            entries.map { item =>
              val kind = item.hcursor.get[Int]("kind").toOption.filter(Set(1, 2)).getOrElse(_stop("invalid-bsp-source-kind"))
              val uri = _text(item, "uri")
              if (compilerscope.nonEmpty) _check_input_(uri, Some(kind == 2), "compiler-output-bsp-source-unprotected")
              val actual = _take(ScalaToolLocalPaths.sourceC(root, uri, directory = kind == 2))
              actual.exists(path => path == sourcepath || (kind == 2 && sourcepath.startsWith(path)))
            }.contains(true)
          }
        }
        associated.map { case (value, identity) =>
          val displayname = _text(value, "displayName")
          if (displayname.isEmpty || displayname.length > 1024 || displayname.exists(_.isControl)) _stop("invalid-bsp-display-name")
          val params = _obj("targets" -> Json.arr(identity))
          val options = _array(rpc.call("buildTarget/scalacOptions", params), "items")
          if (options.size != 1 || !options.head.hcursor.downField("target").focus.contains(identity)) _stop("crossed-bsp-options")
          val version = value.hcursor.downField("data").get[String]("scalaVersion").toOption
            .filter(_.matches("[0-9][A-Za-z0-9.+-]{0,127}")).getOrElse(_stop("scala-target-metadata-unavailable", ScalaToolDisposition.Unavailable))
          val classpath = _strings(options.head, "classpath")
          if (classpath.exists(value => value.isEmpty || value.length > 32768 || value.exists(_.isControl))) _stop("invalid-bsp-classpath")
          val scalacoptions = _strings(options.head, "options")
          compiler.foreach { configuration =>
            if (version != configuration.scalaVersion || scalacoptions != configuration.scalacOptions ||
              !ScalaToolLocalPaths.sbtCompilerOptionsMatch(root, configuration, classpath,
                _text(options.head, "classDirectory")))
              throw new CompilerOutputUnverified("compiler-bsp-options-mismatch")
          }
          ScalaToolBspTargetEvidence(_text(identity, "uri"), displayname,
            if (_strings(value, "tags").contains("test")) ScalaToolSourceSet.Test else ScalaToolSourceSet.Main,
            version, scalacoptions, classpath)
        }
      }
      _verify_compiler_inputs_("compiler-bsp-inputs-changed-after-discovery")
      scopeconfirmed = true
      candidates
    }
    def _project_(selection: ScalaToolProjectSelection): ScalaToolProjectEvidence = {
      val candidates = _targets_(selection.source).filter(value => value.displayName == selection.buildTarget && value.sourceSet == selection.sourceSet)
      if (candidates.size != 1) _stop("build-target-not-unique-or-source-set-mismatch", ScalaToolDisposition.Unavailable)
      val selected = candidates.head
      val sourceuri = root.resolve(selection.source.value).toRealPath().toUri.toString
      val retained = application.map(_.tool).getOrElse(target) match {
        case value: ScalaToolDiscoveredMetalsTarget => Some(value.selection)
        case _ => None
      }
      retained.foreach { value =>
        if (!(value.target.workspace eq target.workspace) || value.source.path != selection.source ||
          value.sourceUri != sourceuri || !target.workspace.sourceOption(value.source.path).contains(value.source) || value.evidence != selected)
          _stop("stale-bsp-target-selection", ScalaToolDisposition.Ineligible)
      }
      _take(ScalaToolWorkspaceSnapshot.verifyC(target.workspace))
      inputevidence = Some(ScalaToolDirectInputEvidence(target.workspace.target, root.toString,
        target.workspace.digest, target.workspace.sourceOption(selection.source).get, sourceuri, selected))
      ScalaToolProjectEvidence(root.toString, selected.buildTargetUri, sourceuri, sourceuri,
        selected.sourceSet, selected.scalaVersion, selected.compilerOptions, selected.classpath)
    }
    def _discover_(selected: ScalaToolBspDiscoveryTarget): ScalaToolObservation = {
      val source = selected.workspace.sourceOption(selected.source).get
      val sourceuri = root.resolve(selected.source.value).toRealPath().toUri.toString
      val candidates = _targets_(selected.source)
      val disposition = if (candidates.isEmpty) ScalaToolBspDiscoveryDisposition.Absent
        else if (candidates.size == 1) ScalaToolBspDiscoveryDisposition.Unique else ScalaToolBspDiscoveryDisposition.Ambiguous
      val unique = Option.when(candidates.size == 1)(new ScalaToolBspTargetSelection(selected, source, sourceuri, candidates.head))
      discovery = Some(ScalaToolBspDiscoveryObservation(selected, disposition, "bsp-source-membership", source, sourceuri, candidates, unique))
      ScalaToolObservation(if (unique.nonEmpty) ScalaToolDisposition.Proposed else ScalaToolDisposition.Empty,
        "bsp-source-" + disposition.toString.toLowerCase(java.util.Locale.ROOT))
    }
    def _bsp_catalog_(directory: Path): Vector[BspConnection] = try {
      val nofollow = LinkOption.NOFOLLOW_LINKS
      if (Files.notExists(directory, nofollow)) Vector.empty
      else {
        val attrs = Files.readAttributes(directory, classOf[BasicFileAttributes], nofollow)
        if (!attrs.isDirectory || directory.toRealPath() != directory ||
          !Files.notExists(directory.resolve(".git"), nofollow))
          _stop("linked-or-foreign-bsp-catalog", ScalaToolDisposition.Ineligible)
        def entries(): Vector[Path] = {
          val listing = Using.resource(Files.list(directory))(_.iterator().asScala.take(257).toVector)
          if (listing.size > 256) _stop("bsp-catalog-entry-limit", ScalaToolDisposition.Unverified)
          listing.filter(_.getFileName.toString.endsWith(".json")).sortBy(_.toString)
        }
        val files = entries()
        if (files.size > 64) _stop("bsp-catalog-entry-limit", ScalaToolDisposition.Unverified)
        val observed = files.map { file =>
          val descriptor = Files.readAttributes(file, classOf[BasicFileAttributes], nofollow)
          if (!descriptor.isRegularFile || descriptor.fileKey() == null)
            _stop("linked-or-nonregular-bsp-descriptor", ScalaToolDisposition.Ineligible)
          if (descriptor.size() > 256 * 1024L) _stop("bsp-connection-input-limit", ScalaToolDisposition.Unverified)
          val contents = Using.resource(Files.newInputStream(file, nofollow))(_.readNBytes(256 * 1024 + 1))
          val current = Files.readAttributes(file, classOf[BasicFileAttributes], nofollow)
          if (!current.isRegularFile || descriptor.fileKey() != current.fileKey() ||
            descriptor.size() != contents.length || descriptor.lastModifiedTime() != current.lastModifiedTime())
            _stop("bsp-connection-observation-unavailable", ScalaToolDisposition.Unverified)
          val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(contents)).toString
          val value = parser.parse(text).toOption.filter(_.isObject)
            .getOrElse(_stop("malformed-bsp-connection", ScalaToolDisposition.Ineligible))
          BspConnection(file, value.hcursor.get[String]("name").toOption, _strings(value, "argv"), _strings(value, "languages"))
        }
        val after = Files.readAttributes(directory, classOf[BasicFileAttributes], nofollow)
        if (attrs.fileKey() == null || attrs.fileKey() != after.fileKey() || attrs.lastModifiedTime() != after.lastModifiedTime() ||
          entries() != files)
          _stop("bsp-connection-observation-unavailable", ScalaToolDisposition.Unverified)
        observed
      }
    } catch {
      case stop: Stop => throw stop
      case _: java.nio.charset.CharacterCodingException => _stop("malformed-bsp-connection", ScalaToolDisposition.Ineligible)
      case NonFatal(_) => _stop("bsp-connection-observation-unavailable", ScalaToolDisposition.Unverified)
    }
    def _registered_bsp_(entries: Vector[BspConnection]): BspConnection = {
      if (entries.isEmpty) _stop("provisioned-bsp-connection-required", ScalaToolDisposition.Unavailable)
      val expected = declaration.bspExecutable.toVector.map(_.toString) ++ declaration.bspArguments
      def matches(entry: BspConnection): Boolean = declaration.bspHostJavaAlias match {
        case None => entry.argv == expected
        case Some(alias) =>
          entry.argv.drop(1) == declaration.bspArguments && entry.argv.headOption.exists { observed =>
            declaration.bspExecutable.exists(HostJava.matchesBspExecutable(_, alias, observed))
          }
      }
      val eligible = entries.filter(entry => matches(entry) && entry.languages.contains("scala") &&
        entry.languages.distinct == entry.languages && entry.languages.forall(Set("scala", "java")))
      if (eligible.isEmpty) _stop("unprovisioned-existing-bsp-connection", ScalaToolDisposition.Ineligible)
      if (eligible.size != 1 || eligible.head.name.exists(name => entries.count(_.name.contains(name)) != 1))
        _stop("ambiguous-bsp-connection", ScalaToolDisposition.Ineligible)
      eligible.head
    }
    def _bsp_connection_(): BspConnection =
      _registered_bsp_(_bsp_catalog_(root.resolve(ScalaToolWorkspaceSnapshot.bspOutputDirectory)))
    def _metals_home_(connection: BspConnection): Option[Path] =
      (declaration.toolExecutable.getFileName.toString, declaration.toolArguments, connection.name) match {
        case ("java", arguments, Some("sbt")) if arguments.lastOption.contains("scala.meta.metals.Main") =>
          val environment = declaration.environment
          // The last explicit JVM argument and the standard JVM option variables
          // can change the discovery roots independently of the process HOME.
          val optionenv = Vector("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").flatMap(environment.get)
          if (optionenv.exists(text => text.contains("user.home") || text.contains("os.name") || text.contains("@")) ||
            arguments.exists(arg => arg.startsWith("@") || arg.startsWith("-Dos.name=")))
            _stop("metals-bsp-global-catalog-location-unverified", ScalaToolDisposition.Unverified)
          val selected = arguments.reverseIterator.find(_.startsWith("-Duser.home=")).map(_.stripPrefix("-Duser.home="))
          val home = selected.orElse(environment.get("HOME")).orElse(Option(System.getProperty("user.home"))).filter(_.nonEmpty)
            .map(Path.of(_)).filter(p => p.isAbsolute && p.normalize() == p && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
            .getOrElse(_stop("metals-bsp-home-unavailable", ScalaToolDisposition.Unverified))
          Some(home.toRealPath())
        case (_, _, Some("sbt")) =>
          _stop("metals-bsp-launcher-catalog-unverified", ScalaToolDisposition.Unverified)
        case _ => None
      }
    def _metals_catalog_(connection: BspConnection, home: Path): Unit = try {
      val local = _bsp_catalog_(connection.path.getParent)
      val current = _registered_bsp_(local)
      val binding = if (declaration.bspHostJavaAlias.nonEmpty) current.copy(argv = connection.argv) else current
      if (binding != connection) _stop("metals-bsp-connection-changed", ScalaToolDisposition.Ineligible)
      val os = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT)
      val data = if (os.contains("mac")) home.resolve("Library/Application Support")
        else if (os == "linux") declaration.environment.get("XDG_DATA_HOME").filter(_.nonEmpty)
          .map(Path.of(_)).getOrElse(home.resolve(".local/share"))
        else _stop("metals-bsp-global-catalog-unsupported", ScalaToolDisposition.Unverified)
      if (!data.isAbsolute || data.normalize() != data)
        _stop("metals-bsp-global-catalog-unavailable", ScalaToolDisposition.Unverified)
      val other = _bsp_catalog_(data.resolve("bsp"))
      val conflicting = (local ++ other).filterNot(_ == current).exists(_.name.exists(
        Set("sbt", "sbt (currently using)")))
      if (conflicting)
        _stop("ambiguous-metals-sbt-connection", ScalaToolDisposition.Ineligible)
    } catch {
      case stop: Stop => throw stop
      case NonFatal(_) => _stop("metals-bsp-global-catalog-unavailable", ScalaToolDisposition.Unverified)
    }
    def _edits_(value: Json): Vector[ScalaToolTextEdit] = {
      if (!value.asObject.exists(_.keys.toSet.subsetOf(Set("changes", "documentChanges", "changeAnnotations")))) _stop("unsupported-edit-shape")
      val changes = value.hcursor.downField("changes").focus.filterNot(_.isNull).map(_.asObject.getOrElse(_stop("invalid-edit-changes")))
        .toVector.flatMap(_.toVector)
      val documents = value.hcursor.get[Vector[Json]]("documentChanges").toOption.getOrElse(Vector.empty).map { entry =>
        if (!entry.asObject.exists(_.keys.toSet == Set("textDocument", "edits"))) _stop("resource-operation-not-admitted", ScalaToolDisposition.Ineligible)
        val document = entry.hcursor.downField("textDocument").focus.getOrElse(_stop("missing-edit-document"))
        if (!document.hcursor.get[Option[Int]]("version").toOption.exists(_.forall(_ == 1))) _stop("stale-edit-version")
        _text(document, "uri") -> Json.fromValues(_array(entry, "edits"))
      }
      val encoded = (changes ++ documents).flatMap { case (uri, edits) =>
        val name = _name_(uri)
        _source_(name)
        edits.asArray.getOrElse(_stop("invalid-text-edits")).map { edit =>
          _obj("path" -> _string(name.value), "sourceSha256" -> _string(target.workspace.sourceOption(name).get.sha256),
            "range" -> edit.hcursor.downField("range").focus.getOrElse(_stop("missing-edit-range")), "newText" -> _string(_text(edit, "newText")))
        }
      }
      if (encoded.isEmpty) Vector.empty
      else ScalaToolWire.decodeAction(target.workspace, _obj("title" -> _string("bounded edits"), "kind" -> Json.Null,
        "edits" -> Json.fromValues(encoded)), Some(root)).map(_.edits).getOrElse(_stop("invalid-or-overlapping-text-edits"))
    }
    def _metals_(selection: MetalsCodeActionsTarget): ScalaToolObservation = {
      val connection = _bsp_connection_()
      val home = _metals_home_(connection)
      if (home.nonEmpty && !ScalaToolLocalPaths.hasSbtMetalsMetaBuild(root))
        _stop("metals-sbt-meta-build-preparation-required", ScalaToolDisposition.Ineligible)
      if (home.nonEmpty) {
        val verified = _take(verifyMetals(target, execution))
        verified.processResult.foreach(receipts += _)
        if (verified.disposition != MetalsPreparationDisposition.AlreadyPrepared)
          throw new Stop(ScalaToolDisposition.Ineligible, verified.reason, verified.conclusion)
      }
      val evidence = _project_(selection.selection)
      project = Some(evidence)
      val jvmOptions = if (declaration.toolArguments.exists(_.startsWith("-Duser.home="))) Vector.empty
        else home.toVector.map(path => "-Duser.home=" + path)
      _dialogue_(_command_("tool", jvmOptions = jvmOptions), "shutdown", "exit") { rpc =>
        val codeaction = _obj("codeActionLiteralSupport" -> _obj("codeActionKind" -> _obj("valueSet" -> _list(Vector("quickfix")))))
        val initializeparams = _obj("processId" -> Json.fromLong(ProcessHandle.current().pid()),
          "rootUri" -> _string(root.toUri.toString),
          "workspaceFolders" -> Json.arr(_obj("uri" -> _string(root.toUri.toString), "name" -> _string("cncf-worktree"))),
          "initializationOptions" -> _obj("statusBarProvider" -> _string("off"), "isHttpEnabled" -> Json.False,
            "doctorProvider" -> _string("json"), "executeClientCommandProvider" -> Json.True),
          "capabilities" -> _obj("general" -> _obj("positionEncodings" -> _list(Vector("utf-16"))),
            "workspace" -> _obj("applyEdit" -> Json.False, "workspaceEdit" -> _obj("documentChanges" -> Json.True)),
            "textDocument" -> _obj("codeAction" -> codeaction)))
        val initialized = rpc.call("initialize", initializeparams)
        val capabilities = initialized.hcursor.downField("capabilities")
        if (!capabilities.get[String]("positionEncoding").toOption.forall(_ == "utf-16") ||
          capabilities.downField("codeActionProvider").focus.forall(x => x.isNull || x == Json.False))
          _stop("metals-capabilities-unavailable", ScalaToolDisposition.Unavailable)
        val version = initialized.hcursor.downField("serverInfo").get[String]("version").toOption
          .filter(_.nonEmpty).getOrElse(_stop("metals-version-unavailable", ScalaToolDisposition.Unavailable))
        val serverName = initialized.hcursor.downField("serverInfo").get[String]("name").toOption
        if (home.isEmpty && serverName.exists(_.equalsIgnoreCase("metals")))
          _stop("metals-bsp-registered-sbt-identity-required", ScalaToolDisposition.Unverified)
        val controls = capabilities.downField("executeCommandProvider").get[Vector[String]]("commands").toOption
          .filter(_.size <= 1024).getOrElse(Vector.empty)
        val automatic = home.nonEmpty
        if (automatic && !Set("bsp-switch", "list-build-targets", "doctor-run").forall(controls.contains))
          _stop("metals-bsp-identity-protocol-unavailable", ScalaToolDisposition.Unavailable)
        var selectedConnection = false
        var declinedImport = false
        var chooserFailure = Option.empty[String]
        var selectingConnection = false
        var doctorReport = Option.empty[Json]
        rpc.onClientCommand = { params =>
          val cursor = params.hcursor
          if (cursor.get[String]("command").toOption.contains("metals-doctor-run")) {
            val json = cursor.get[Vector[String]]("arguments").toOption.collect {
              case Vector(value) if value.length <= 1024 * 1024 => parser.parse(value).toOption
            }.flatten
            if (doctorReport.nonEmpty || json.isEmpty)
              _stop("metals-bsp-identity-report-invalid", ScalaToolDisposition.Unverified)
            doctorReport = json
          }
        }
        if (automatic) rpc.onMessageRequest = { params =>
          val cursor = params.hcursor
          val actions = cursor.get[Vector[Json]]("actions").toOption.filter(_.size <= 32).getOrElse(Vector.empty)
          def action(titles: Set[String]): Option[Json] = actions.filter(value =>
            value.hcursor.get[String]("title").toOption.exists(titles)) match {
            case Vector(value) => Some(value)
            case _ => None
          }
          cursor.get[String]("message").toOption match {
            case Some("Multiple build servers detected, which one do you want to use?")
                if selectingConnection && !selectedConnection && chooserFailure.isEmpty =>
              val option = action(Set("sbt", "sbt (currently using)"))
              val checked = try { _metals_catalog_(connection, home.get); option }
                catch { case stop: Stop => chooserFailure = Some(stop.reason); None }
              if (checked.isEmpty && chooserFailure.isEmpty) chooserFailure = Some("metals-bsp-chooser-ambiguous")
              selectedConnection = checked.nonEmpty
              checked.getOrElse(Json.Null)
            case Some("New sbt workspace detected, would you like to import the build?") if !declinedImport =>
              declinedImport = true
              action(Set("Not now")).getOrElse(Json.Null)
            case Some("Multiple build servers detected, which one do you want to use?") if selectingConnection =>
              chooserFailure = Some("metals-bsp-chooser-repeated")
              Json.Null
            // Build-tool/import choices and advisory prompts cannot authorize
            // another operation. Only the BSP chooser may select a server.
            case _ => Json.Null
          }
        }
        def command(name: String): Json =
          rpc.call("workspace/executeCommand", _obj("command" -> _string(name), "arguments" -> Json.arr()))
        def targets(): Vector[String] = command("list-build-targets")
          .as[Vector[String]].toOption.filter(values => values.size <= 8192 && values.distinct == values &&
            values.forall(value => value.nonEmpty && !value.exists(_.isControl)))
          .getOrElse(_stop("metals-build-target-invalid", ScalaToolDisposition.Unverified))
        if (automatic) _metals_catalog_(connection, home.get)
        else if (_bsp_connection_() != connection) _stop("metals-bsp-connection-changed", ScalaToolDisposition.Ineligible)
        rpc.notify("initialized", Json.obj())
        if (!automatic) command("build-connect")
        val initial = targets()
        if (automatic && initial.isEmpty) {
          selectingConnection = true
          command("bsp-switch")
          selectingConnection = false
        }
        // The connection command can complete before this LSP child publishes its targets.
        // Only an empty valid list is transient; the already checked BSP association
        // never authorizes a malformed, ambiguous or different LSP target list.
        var names = initial
        var attempts = 0
        while (names.isEmpty && attempts < 240) {
          chooserFailure.foreach(reason => _stop(reason, ScalaToolDisposition.Unverified))
          names = targets()
          attempts += 1
          if (names.isEmpty && attempts < 240) Thread.sleep(250L)
        }
        if (names.isEmpty) _stop(if (automatic && !selectedConnection) "metals-bsp-chooser-unavailable"
          else "metals-build-target-not-ready", ScalaToolDisposition.Unavailable)
        if (!names.contains(selection.selection.buildTarget))
          _stop("metals-build-target-mismatch", ScalaToolDisposition.Ineligible)
        if (automatic) {
          command("doctor-run")
          if (doctorReport.isEmpty) rpc.receiveNotification()
          val report = doctorReport.getOrElse(_stop("metals-bsp-identity-report-unavailable", ScalaToolDisposition.Unverified))
          val folders = _array(report, "folders")
          val folder = folders match {
            case Vector(value) if value.hcursor.get[String]("folder").toOption.contains("cncf-worktree") => value
            case _ => _stop("metals-bsp-identity-workspace-mismatch", ScalaToolDisposition.Unverified)
          }
          val header = folder.hcursor.downField("header")
          val connected = header.get[String]("buildServer").toOption.getOrElse(
            _stop("metals-bsp-identity-report-invalid", ScalaToolDisposition.Unverified))
          if (!connected.matches("Build server currently being used is sbt v[0-9][A-Za-z0-9.+-]{0,127}\\."))
            _stop("metals-bsp-connected-server-mismatch", ScalaToolDisposition.Ineligible)
          if (header.get[Boolean]("isBuildServerResponsive").toOption.contains(false))
            _stop("metals-bsp-connected-server-unresponsive", ScalaToolDisposition.Unavailable)
        }
        val uri = root.resolve(selection.selection.source.value).toUri.toString
        rpc.notify("textDocument/didOpen", _obj("textDocument" -> _obj("uri" -> _string(uri), "languageId" -> _string("scala"),
          "version" -> Json.fromInt(1), "text" -> _string(_source_(selection.selection.source)))))
        val diagnostic = ScalaToolWire.input(target, declaration).hcursor.downField("diagnostic").focus.get
          .mapObject(obj => io.circe.JsonObject.fromIterable(obj.toVector.filterNot(_._2.isNull)))
        var matched = false
        while (!matched) {
          val publications = rpc.diagnostics.filter { value => _local_(_text(value, "uri")) == root.resolve(selection.selection.source.value).toRealPath() }
          if (publications.nonEmpty) {
            val publication = publications.last
            if (!publication.hcursor.get[Option[Int]]("version").toOption.exists(_.forall(_ == 1))) _stop("stale-diagnostic-version", ScalaToolDisposition.Ineligible)
            val matching = matchingDiagnostics(_array(publication, "diagnostics"), diagnostic)
            if (matching.size > 1) _stop("diagnostic-not-current-or-ambiguous", ScalaToolDisposition.Ineligible)
            matched = matching.size == 1
          }
          if (!matched) rpc.receiveNotification()
        }
        val raw = rpc.call("textDocument/codeAction", _obj("textDocument" -> _obj("uri" -> _string(uri)),
          "range" -> diagnostic.hcursor.downField("range").focus.get,
          "context" -> _obj("diagnostics" -> Json.arr(diagnostic), "only" -> _list(Vector("quickfix")))))
        val actions = if (raw.isNull) Vector.empty else raw.asArray.map(_.toVector).getOrElse(_stop("invalid-code-actions"))
        if (actions.size > 64) _stop("code-action-count-limit")
        var unsupported = false
        val proposed = actions.flatMap { original =>
          if (original.hcursor.downField("disabled").focus.exists(x => !x.isNull && x != Json.False)) None
          else {
            val action = if (original.hcursor.downField("edit").focus.isEmpty && original.hcursor.downField("data").focus.nonEmpty)
              rpc.call("codeAction/resolve", original) else original
            action.hcursor.downField("edit").focus match {
              case Some(edit) =>
                val edits = _edits_(edit)
                if (edits.isEmpty) None else Some(ScalaToolCodeAction(_text(action, "title"), action.hcursor.get[String]("kind").toOption, edits))
              case _ => unsupported = true; None
            }
          }
        }
        val selected = proposed.filter(a => application.get.actionTitle.forall(_ == a.title))
        if (proposed.isEmpty) ScalaToolObservation(if (unsupported) ScalaToolDisposition.Unavailable else ScalaToolDisposition.Empty,
          if (unsupported) "command-only-actions-not-executed" else "no-code-actions", Some(version), project)
        else if (selected.size != 1) ScalaToolObservation(ScalaToolDisposition.Unavailable, "action-selection-ambiguous-or-missing", Some(version), project, proposed)
        else {
          chooserFailure.foreach(reason => _stop(reason, ScalaToolDisposition.Unverified))
          if (automatic) _metals_catalog_(connection, home.get)
          else if (_bsp_connection_() != connection) _stop("metals-bsp-connection-changed", ScalaToolDisposition.Ineligible)
          val outputs = selected.head.edits.groupBy(_.path).toVector.map { case (path, edits) =>
            if (!application.get.authorizedPaths.contains(path)) _stop("edit-outside-authorized-paths", ScalaToolDisposition.Ineligible)
            path -> ScalaToolWire.editedText(target.workspace, path, edits).getOrElse(_stop("invalid-edited-source"))
          }
          val changed = outputs.filter { case (path, text) => text != _source_(path) }
          if (changed.nonEmpty && target.workspace.compilerConfiguration.nonEmpty) {
            _take(ScalaToolWorkspaceSnapshot.verifyC(target.workspace))
            _verify_compiler_inputs_("compiler-inputs-changed-before-metals-edit")
          }
          changed.foreach { case (path, text) => _write_(path, text) }
          ScalaToolObservation(if (changed.isEmpty) ScalaToolDisposition.Empty else ScalaToolDisposition.Proposed,
            if (changed.isEmpty) "selected-action-noop" else "applied-code-action", Some(version), project,
            if (changed.isEmpty) Vector.empty else proposed)
        }
      }
    }
    def _semantic_(selection: ScalafixPreviewTarget): ScalaToolVerifiedSemanticDb = {
      val selected = selection.semanticDb.getOrElse(_stop("semanticdb-required", ScalaToolDisposition.Ineligible))
      val bytes = _take(ScalaToolWorkspaceSnapshot.readBoundedC(metadata.binding, selected.path, 16L * 1024L * 1024L))
      if (ScalaToolWorkspaceSnapshot.sha256(bytes) != selected.sha256) _stop("stale-semanticdb-bytes", ScalaToolDisposition.Ineligible)
      def _fields_(data: Vector[Byte]): Vector[(Int, Either[Long, Vector[Byte]])] = {
        var index = 0
        def _varint_(): Long = {
          var value = 0L
          var shift = 0
          var more = true
          while (more && shift < 70) {
            if (index >= data.size) _stop("malformed-semanticdb")
            val byte = data(index) & 255; index += 1
            if (shift == 63 && (byte & 254) != 0) _stop("malformed-semanticdb")
            value |= (byte & 127).toLong << shift
            more = (byte & 128) != 0; shift += 7
          }
          if (more) _stop("malformed-semanticdb")
          value
        }
        val result = Vector.newBuilder[(Int, Either[Long, Vector[Byte]])]
        while (index < data.size) {
          val key = _varint_()
          if (key <= 0 || (key >>> 3) > Int.MaxValue) _stop("malformed-semanticdb")
          val value = (key & 7).toInt match {
            case 0 => Left(_varint_())
            case kind @ (1 | 2 | 5) =>
              val size = if (kind == 1) 8L else if (kind == 5) 4L else _varint_()
              if (size < 0 || size > data.size - index) _stop("malformed-semanticdb")
              val slice = data.slice(index, index + size.toInt); index += size.toInt
              Right(slice)
            case _ => _stop("malformed-semanticdb")
          }
          result += ((key >>> 3).toInt -> value)
        }
        result.result()
      }
      val text = _source_(selection.selection.source)
      val md5 = MessageDigest.getInstance("MD5").digest(text.getBytes(UTF_8)).iterator.map(b => f"${b & 255}%02x").mkString
      val documents = _fields_(bytes).collect { case (1, Right(data)) => _fields_(data) }
      val matching = documents.filter { fields =>
        if (fields.collect { case (1, value) => value } != Vector(Left(4L))) _stop("unsupported-semanticdb-schema", ScalaToolDisposition.Ineligible)
        def _values_(field: Int): Vector[String] = fields.collect { case (`field`, Right(value)) =>
          UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(value.toArray)).toString }
        val uris = _values_(2)
        if (uris.size != 1) _stop("semanticdb-document-uri")
        // TextDocument URI is a project-relative URI, not an arbitrary filesystem path.
        val uri = new java.net.URI(uris.head)
        if (uri.isAbsolute || uri.getQuery != null || uri.getFragment != null) _stop("semanticdb-document-uri")
        if (uri.getPath != selection.selection.source.value) false
        else {
          val texts = _values_(3)
          val hashes = _values_(11)
          if (texts.size > 1 || hashes.size > 1 || (texts.isEmpty && hashes.isEmpty) ||
            texts.exists(_ != text) || hashes.exists(_.toLowerCase(java.util.Locale.ROOT) != md5))
            _stop("stale-semanticdb-source", ScalaToolDisposition.Ineligible)
          true
        }
      }
      if (matching.size != 1) _stop("semanticdb-source-not-unique", ScalaToolDisposition.Ineligible)
      val path = _take(metadata.binding.resolveRelativeC(selected.path))
      val parts = path.iterator().asScala.map(_.toString).toVector
      val marker = parts.indexOf("META-INF")
      if (marker < 0 || parts.lift(marker + 1) != Some("semanticdb")) _stop("semanticdb-layout", ScalaToolDisposition.Ineligible)
      ScalaToolVerifiedSemanticDb(selected, path.getRoot.resolve(parts.take(marker).mkString(java.io.File.separator)).toString,
        selection.selection.source.value, md5)
    }
    def _fix_(selection: ScalafixPreviewTarget): ScalaToolObservation = {
      val evidence = _project_(selection.selection)
      project = Some(evidence)
      val semantic = if (declaration.rules.find(_.identity == selection.rule).exists(_.semantic)) Some(_semantic_(selection)) else None
      val protectedflags = Vector("--rules", "--files", "--scala-version", "--scalac-options", "--semanticdb-targetroots", "--classpath", "--stdout", "--check", "--test")
      if (declaration.toolArguments.exists(a => protectedflags.exists(p => a == p || a.startsWith(p + "=")))) _stop("conflicting-provisioned-scalafix-options", ScalaToolDisposition.Ineligible)
      val versionresult = _record_(_command_("version", Vector("--version")), None)
      _complete_(versionresult)
      val version = new String(versionresult.stdout.content.toArray, UTF_8).trim
      if (version.isEmpty || version.length > 512 || version.exists(_.isControl)) _stop("scalafix-version-unavailable", ScalaToolDisposition.Unavailable)
      val original = _source_(selection.selection.source)
      val originalClasspath = target.workspace.compilerConfiguration.fold(evidence.classpath)(_.classpath.map(_.path))
      val classpath = if (semantic.nonEmpty) originalClasspath.map(value => _take(ScalaToolLocalPaths.classpathC(value)).toString)
        else Vector.empty
      val arguments = Vector("--rules", selection.rule, "--scala-version", evidence.scalaVersion,
        "--files", root.resolve(selection.selection.source.value).toString) ++ evidence.compilerOptions.map("--scalac-options=" + _) ++
        semantic.toVector.flatMap(value => Vector("--semanticdb-targetroots", value.targetRoot, "--classpath",
          classpath.mkString(java.io.File.pathSeparator)))
      val result = _record_(_command_("tool", arguments), None)
      if (result.termination != ProcessExecutionTermination.NotStarted && result.termination != ProcessExecutionTermination.LaunchFailed)
        inputevidence = inputevidence.map(_.copy(scalafix = Some(ScalaToolScalafixInputEvidence(selection.rule,
          ScalaToolDialectEvidence(evidence.scalaVersion, evidence.compilerOptions), classpath, semantic, result.termination))))
      _complete_(result)
      val post = _take(ScalaToolWorkspaceSnapshot.readBoundedC(metadata.binding, selection.selection.source, 64L * 1024L * 1024L))
      val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(post.toArray)).toString
      val changed = text != original
      ScalaToolObservation(if (changed) ScalaToolDisposition.Proposed else ScalaToolDisposition.Empty, "direct-scalafix",
        Some(version), project, files = Vector(ScalaToolFilePreview(selection.selection.source,
          if (changed) "changed" else "unchanged", target.workspace.sourceOption(selection.selection.source).get.sha256,
          Option.when(changed)(text))), rule = Some(selection.rule))
    }
    def _format_(selection: ScalaToolScalafmtTarget): ScalaToolObservation = {
      val configbytes = selection match {
        case value: ScalafmtEffectivePreviewTarget =>
          _take(ScalafmtResolvedConfiguration.verifyC(value))
          value.configuration.utf8Bytes
        case value: ScalafmtPreviewTarget =>
          val bytes = _take(ScalaToolWorkspaceSnapshot.readBoundedC(metadata.binding, value.configuration, 64L * 1024L * 1024L))
          if (ScalaToolWorkspaceSnapshot.sha256(bytes) != formatterdigest.get) _stop("stale-formatter-configuration")
          bytes
      }
      val protectedflags = Vector("--files", "--config", "--config-str", "--stdin", "--stdout", "--test", "--check", "--diff", "--mode", "--exclude", "--list", "--non-interactive", "--respect-project-filters", "--debug", "--version")
      if (declaration.toolArguments.exists(a => protectedflags.exists(p => a == p || a.startsWith(p + "=")))) _stop("conflicting-provisioned-scalafmt-options", ScalaToolDisposition.Ineligible)
      val versionresult = _record_(_command_("version", Vector("--version")), None)
      _complete_(versionresult)
      val versiontext = new String(versionresult.stdout.content.toArray, UTF_8)
      val version = "scalafmt ([0-9][A-Za-z0-9.+-]*)\n".r.findFirstMatchIn(versiontext)
        .filter(_.matched == versiontext).map(_.group(1)).getOrElse(_stop("formatter-cli-version-unavailable", ScalaToolDisposition.Unavailable))
      formatterversion = Some(version)
      val expectedversion = _take(ScalaToolFormatterConfiguration.versionC(configbytes))
      if (expectedversion != version) _stop("formatter-dynamic-engine-version-unverified", ScalaToolDisposition.Unavailable)
      val configpath = selection match {
        case value: ScalafmtPreviewTarget => _take(metadata.binding.resolveRelativeC(value.configuration))
        case _: ScalafmtEffectivePreviewTarget =>
          if (configbytes.size.toLong > execution.effectiveLimits.workAreaBytes.get) _stop("formatter-configuration-workarea-limit", ScalaToolDisposition.Ineligible)
          val parent = Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
          if (parent.startsWith(root)) _stop("formatter-temporary-configuration-overlaps-workspace", ScalaToolDisposition.Ineligible)
          val path = Files.createTempFile(parent, "cncf-scalafmt-effective-", ".conf").toRealPath()
          temporaryconfiguration = Some(path)
          if (path.startsWith(root)) _stop("formatter-temporary-configuration-overlaps-workspace", ScalaToolDisposition.Ineligible)
          Files.write(path, configbytes.toArray, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
          if (Files.readAllBytes(path).toVector != configbytes) _stop("formatter-configuration-readback-mismatch")
          path
      }
      val configidentity = formatterdigest
      val nofiles = "Exception in thread \"main\" org.scalafmt.Error$NoMatchingFiles$: No files formatted/tested. Verify include/exclude filters and command line arguments."
      val files = selection.files.map { path =>
        val original = _source_(path)
        val arguments = Vector("--stdout", "--respect-project-filters", "--config", configpath.toString,
          root.resolve(path.value).toString)
        val native = _record_(_command_("tool", arguments), None)
        if (Vector(native.stdout, native.stderr).exists(c => c.truncated || c.content.size.toLong != c.byteCount)) _stop("incomplete-tool-capture")
        val output = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(native.stdout.content.toArray)).toString
        val diagnostics = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(native.stderr.content.toArray)).toString
        _take(ScalaToolWorkspaceSnapshot.verifyC(target.workspace))
        val errlines = diagnostics.linesIterator.toVector
        // JDK 25 can prepend this Scala LazyVals warning to the exact Scalafmt exclusion diagnostic.
        val formatterlines = errlines.take(4) match {
          case Vector("WARNING: A terminally deprecated method in sun.misc.Unsafe has been called", caller,
              "WARNING: Please consider reporting this to the maintainers of class scala.runtime.LazyVals$",
              "WARNING: sun.misc.Unsafe::objectFieldOffset will be removed in a future release")
              if caller.startsWith("WARNING: sun.misc.Unsafe::objectFieldOffset has been called by scala.runtime.LazyVals$ (file:") && caller.endsWith(".jar)") => errlines.drop(4)
          case _ => errlines
        }
        val excluded = native.termination == ProcessExecutionTermination.Exited(1) && output.isEmpty &&
          formatterlines.headOption.contains(nofiles) && formatterlines.drop(1).forall(line => line.startsWith("\tat ") || line.isEmpty)
        val parseerror = native.termination == ProcessExecutionTermination.Exited(2) && output.isEmpty &&
          errlines.exists(line => line.startsWith(root.resolve(path.value).toString + ":") && line.contains("error: [dialect "))
        val hash = target.workspace.sourceOption(path).get.sha256
        if (excluded) ScalaToolFilePreview(path, "excluded", hash, None)
        else if (parseerror) ScalaToolFilePreview(path, "parse-error", hash, None)
        else {
          _complete_(native)
          val changed = output != original
          ScalaToolFilePreview(path, if (changed) "changed" else "unchanged", hash, Option.when(changed)(output))
        }
      }
      if (files.exists(_.disposition == "parse-error"))
        ScalaToolObservation(ScalaToolDisposition.Failed, "formatter-parse-error", Some(version), files = files, configurationSha256 = configidentity)
      else {
        val changes = files.filter(_.disposition == "changed")
        if (changes.nonEmpty && operation.isApplication && application.nonEmpty) {
          _take(ScalaToolWorkspaceSnapshot.verifyC(target.workspace))
          val written = _record_(_command_("tool", Vector("--respect-project-filters", "--config", configpath.toString) ++
            changes.map(file => root.resolve(file.path.value).toString)), None)
          _complete_(written)
          changes.foreach { file =>
            val bytes = _take(ScalaToolWorkspaceSnapshot.readBoundedC(metadata.binding, file.path, 64L * 1024L * 1024L))
            if (bytes != file.proposedText.get.getBytes(UTF_8).toVector) _stop("formatter-postimage-disagrees-with-selected-output")
          }
        }
        ScalaToolObservation(if (changes.nonEmpty) ScalaToolDisposition.Proposed else ScalaToolDisposition.Empty,
          "direct-scalafmt", Some(version), files = files, configurationSha256 = configidentity)
      }
    }

    try {
      observed = ScalaToolTargets.underlying(target) match {
        case value: ScalaToolBspDiscoveryTarget => _discover_(value)
        case value: MetalsCodeActionsTarget => _metals_(value)
        case value: ScalafixPreviewTarget => _fix_(value)
        case value: ScalaToolScalafmtTarget => _format_(value)
        case _ => _stop("unsupported-application-target")
      }
    } catch {
      case stop: CompilerOutputUnverified =>
        if (receipts.isEmpty) failure = Some(Conclusion.from(stop))
        observed = ScalaToolObservation(ScalaToolDisposition.Unverified, stop.reason, project = project)
      case stop: Stop =>
        failure = stop.causeConclusion.orElse(Some(Conclusion.from(stop)))
        val timedout = timedoutPrimaryEof.exists(_ eq stop)
        observed = ScalaToolObservation(if (timedout) ScalaToolDisposition.TimedOut else stop.disposition,
          if (timedout) "tool-protocol-timeout" else stop.reason, engineVersion = formatterversion,
          project = project, configurationSha256 = formatterdigest)
      case NonFatal(e) =>
        failure = Some(Conclusion.from(e))
        observed = ScalaToolObservation(ScalaToolDisposition.Failed, "direct-tool-protocol-failure", engineVersion = formatterversion,
          project = project, configurationSha256 = formatterdigest)
    }
    // A still-running or unobserved child may retain the file; never unlink its input early.
    if (!executionuncertain && !receipts.exists(_.termination == ProcessExecutionTermination.TerminationUnconfirmed))
      temporaryconfiguration.foreach { path => try Files.deleteIfExists(path) catch {
        case NonFatal(e) =>
          failure = Some(failure.fold(Conclusion.from(e))(_ ++ Conclusion.from(e)))
          observed = observed.copy(disposition = ScalaToolDisposition.Unverified, reason = "formatter-configuration-cleanup-failed")
      }}
    if (operation == ScalaToolOperation.ScalafmtEffectivePreview) {
      val unchanged = ScalaToolWorkspaceSnapshot.verifyC(target.workspace).isSuccess
      if (!unchanged) observed = observed.copy(disposition = ScalaToolDisposition.Unverified, reason = "candidate-source-changed-during-preview")
      else if (receipts.exists(_.termination == ProcessExecutionTermination.TerminationUnconfirmed))
        observed = observed.copy(disposition = ScalaToolDisposition.Unverified, reason = "formatter-termination-unconfirmed")
      val failures = failure.toVector ++ protocolfailure.toVector
      val conclusion = failures.reduceOption(_ ++ _).getOrElse(Conclusion.from(new IllegalStateException("No formatter process started")))
      if (executionuncertain) return Consequence.success(ScalaToolExecutionAttempt.Uncertain(target, operation, conclusion))
      if (receipts.isEmpty) return Consequence.Failure(conclusion)
      return Consequence.success(ScalaToolExecutionAttempt.Observed(new ScalaToolDirectPreviewExecutionResult(
        target, operation, receipts.last, observed, receipts.toVector, failures.reduceOption(_ ++ _))))
    }
    // Always observe actual partial effects, including nonzero, interrupted and malformed-output cases.
    if (receipts.lastOption.exists(_.termination == ProcessExecutionTermination.TimedOut) &&
      observed.reason == "process-transport-or-admission-failure")
      observed = observed.copy(disposition = ScalaToolDisposition.TimedOut, reason = "tool-protocol-timeout")
    if (operation == ScalaToolOperation.BspTargetDiscovery) {
      val selected = target.asInstanceOf[ScalaToolBspDiscoveryTarget]
      val workspaceissue = ScalaToolWorkspaceSnapshot.compareC(selected.workspace) match {
        case Consequence.Success(ScalaToolWorkspaceComparison.Unchanged) => None
        case Consequence.Success(ScalaToolWorkspaceComparison.Changed(c)) =>
          Some((ScalaToolBspDiscoveryDisposition.Stale, "stale-workspace-after-bsp-discovery", c))
        case Consequence.Failure(c) =>
          Some((ScalaToolBspDiscoveryDisposition.Unverified, "workspace-observation-unavailable-after-bsp-discovery", c))
      }
      val source = selected.workspace.sourceOption(selected.source).get
      val unsettled = executionuncertain || receipts.exists(_.termination == ProcessExecutionTermination.TerminationUnconfirmed)
      val disposition = workspaceissue.map(_._1).getOrElse {
        if (unsettled) ScalaToolBspDiscoveryDisposition.Unverified
        else observed.disposition match {
          case ScalaToolDisposition.Unavailable => ScalaToolBspDiscoveryDisposition.Unavailable
          case ScalaToolDisposition.Unverified => ScalaToolBspDiscoveryDisposition.Unverified
          case ScalaToolDisposition.TimedOut => ScalaToolBspDiscoveryDisposition.TimedOut
          case _ => ScalaToolBspDiscoveryDisposition.Failed
        }
      }
      val retained = if (workspaceissue.isEmpty && !unsettled && failure.isEmpty && protocolfailure.isEmpty) discovery else None
      val detail = retained.getOrElse(ScalaToolBspDiscoveryObservation(selected, disposition,
        workspaceissue.map(_._2).getOrElse(observed.reason), source,
        root.resolve(selected.source.value).toUri.toString, Vector.empty, None))
      val failures = failure.toVector ++ protocolfailure.toVector
      val workspacefailure = workspaceissue.map(_._3)
      val allfailures = workspacefailure.toVector ++ failures
      if (executionuncertain) return Consequence.success(ScalaToolExecutionAttempt.Uncertain(target, operation,
        allfailures.reduceOption(_ ++ _).getOrElse(Conclusion.from(new IllegalStateException("BSP process result unavailable")))))
      if (receipts.isEmpty) return Consequence.success(ScalaToolExecutionAttempt.DiscoveryNotStarted(detail,
        allfailures.reduceOption(_ ++ _).getOrElse(Conclusion.from(new IllegalStateException("No BSP process started")))))
      val protocol = failures.reduceOption(_ ++ _)
      val finaldisposition = workspaceissue.map(_._1) match {
        case Some(ScalaToolBspDiscoveryDisposition.Stale) => ScalaToolDisposition.Failed
        case Some(ScalaToolBspDiscoveryDisposition.Unverified) => ScalaToolDisposition.Unverified
        case _ => observed.disposition
      }
      return Consequence.success(ScalaToolExecutionAttempt.Observed(new ScalaToolDiscoveryExecutionResult(selected,
        receipts.last, observed.copy(disposition = finaldisposition, reason = detail.reason), detail, receipts.toVector,
        protocol, workspacefailure)))
    }
    val applytarget = application.get
    val effects = scopedPreimages.flatMap(_.toOption) match {
      case Some(preimages) => ScalaToolEffects.observeScoped(applytarget, operation, preimages)
      case None => ScalaToolEffects.observe(applytarget, operation)
    }
    val finaleffects = if (!scopeconfirmed || executionuncertain || receipts.exists(_.termination == ProcessExecutionTermination.TerminationUnconfirmed)) {
      new ScalaToolEffectReceipt(applytarget, operation, effects.changes, false, effects.binding, effects.unobservedFiles)
    } else {
      effects
    }
    if (scopeconfirmed && (!finaleffects.complete || !ScalaToolEffects.corresponds(finaleffects, observed)))
      observed = observed.copy(disposition = ScalaToolDisposition.Unverified, reason = "tool-result-does-not-match-observed-effect")
    val failures = failure.toVector ++ protocolfailure.toVector
    val conclusion = failures.reduceOption(_ ++ _).getOrElse(Conclusion.from(new IllegalStateException("No tool process started")))
    if (executionuncertain) Consequence.success(ScalaToolExecutionAttempt.UncertainEffects(
      applytarget, operation, conclusion, finaleffects, receipts.toVector))
    else if (receipts.isEmpty && operation == ScalaToolOperation.MetalsApply)
      Consequence.success(ScalaToolExecutionAttempt.AdmissionRejected(target, operation, conclusion))
    else if (receipts.isEmpty) Consequence.Failure(conclusion)
    else Consequence.success(ScalaToolExecutionAttempt.Observed(new ScalaToolAppliedExecutionResult(
      target, operation, receipts.last, observed, finaleffects, receipts.toVector, failures.reduceOption(_ ++ _), inputevidence)))
  }

  /** Framing and server requests are owned by this consumer, never by the generic driver. */
  private[processexecution] final class Rpc(channel: ProcessExecutionDialogue, parser: JawnParser, outputlimit: Long, inputlimit: Long) {
    private var _buffer = Vector.empty[Byte]
    private var _identity = 0
    private var _total = 0L
    private var _notifications = 0
    private var _diagnostics = Vector.empty[Json]
    var onMessageRequest: Json => Json = _ => Json.Null
    var onClientCommand: Json => Unit = _ => ()
    def diagnostics: Vector[Json] = _diagnostics
    private def _send(value: Json): Unit = {
      val bytes = value.mapObject(_.add("jsonrpc", Json.fromString("2.0"))).noSpaces.getBytes(UTF_8).toVector
      if (bytes.size > inputlimit) _stop("rpc-input-limit")
      val header = s"Content-Length: ${bytes.size}\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII).toVector
      _take(channel.writeC(header ++ bytes))
    }
    def notify(method: String, params: Json): Unit = _send(Json.obj("method" -> Json.fromString(method), "params" -> params))
    private def _more(): Unit = {
      val bytes = _take(channel.readC(8192))
      if (bytes.isEmpty) _stop("rpc-eof")
      _total += bytes.size
      if (_total > outputlimit) _stop("rpc-output-limit")
      _buffer ++= bytes
    }
    private def _message(): Json = {
      val delimiter = Vector[Byte](13, 10, 13, 10)
      var end = _buffer.indexOfSlice(delimiter)
      while (end < 0) {
        if (_buffer.size > 8192) _stop("rpc-header-limit")
        _more(); end = _buffer.indexOfSlice(delimiter)
      }
      if (end > 8192) _stop("rpc-header-limit")
      val header = new String(_buffer.take(end).toArray, java.nio.charset.StandardCharsets.US_ASCII)
      val headers = header.split("\r\n").toVector
      val lengths = headers.filter(_.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
      if (lengths.size != 1 || headers.exists(line => !line.contains(":"))) _stop("rpc-header")
      val size = lengths.head.drop(lengths.head.indexOf(':') + 1).trim.toLongOption
        .filter(x => x > 0 && x <= outputlimit && x <= Int.MaxValue).getOrElse(_stop("rpc-frame-limit")).toInt
      _buffer = _buffer.drop(end + 4)
      while (_buffer.size < size) _more()
      val bytes = _buffer.take(size); _buffer = _buffer.drop(size)
      val text = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toArray)).toString
      val value = parser.parse(text).toOption.getOrElse(_stop("malformed-rpc-json"))
      if (!value.hcursor.get[String]("jsonrpc").toOption.contains("2.0") || value.asObject.isEmpty) _stop("rpc-envelope")
      value
    }
    private def _notification(value: Json): Unit = {
      _notifications += 1
      if (_notifications > 16384) _stop("rpc-notification-limit")
      val method = _text(value, "method")
      val params = value.hcursor.downField("params").focus.getOrElse(Json.Null)
      if (method == "textDocument/publishDiagnostics") {
        val uri = _text(params, "uri")
        _diagnostics = _diagnostics.filterNot(_.hcursor.get[String]("uri").toOption.contains(uri)) :+ params
      }
      if (method == "metals/executeClientCommand") onClientCommand(params)
      value.hcursor.downField("id").focus.foreach { id =>
        val result = method match {
          case "workspace/applyEdit" => Json.obj("applied" -> Json.False, "failureReason" -> Json.fromString("runtime selects explicit edits only"))
          case "workspace/configuration" => Json.fromValues(params.hcursor.get[Vector[Json]]("items").toOption.getOrElse(Vector.empty).map(_ => Json.obj()))
          case "window/showMessageRequest" => onMessageRequest(params)
          case _ => Json.Null
        }
        _send(Json.obj("id" -> id, "result" -> result))
      }
    }
    def receiveNotification(): Unit = {
      val value = _message()
      if (value.hcursor.downField("method").focus.isEmpty) _stop("unexpected-rpc-response")
      _notification(value)
    }
    def call(method: String, params: Json): Json = {
      _identity += 1
      val id = _identity
      _send(Json.obj("id" -> Json.fromInt(id), "method" -> Json.fromString(method), "params" -> params))
      var answer = Option.empty[Json]
      while (answer.isEmpty) {
        val value = _message()
        if (value.hcursor.downField("method").focus.nonEmpty) _notification(value)
        else {
          if (!value.hcursor.get[Int]("id").toOption.contains(id)) _stop("crossed-rpc-response")
          if (value.hcursor.downField("error").focus.nonEmpty) _stop("rpc-operation-unavailable", ScalaToolDisposition.Unavailable)
          answer = Some(value.hcursor.downField("result").focus.getOrElse(_stop("missing-rpc-result")))
        }
      }
      answer.get
    }
  }
}


/** Local BSP URI interpretation; missing directory declarations are never membership evidence. */
private[cncf] object ScalaToolLocalPaths {
  private[cncf] def hasSbtMetalsMetaBuild(root: Path): Boolean =
    Vector("project/metals.sbt", "project/project/metals.sbt").forall { name =>
      compilerScopePathC(root, root.resolve(name).toUri.toString, Some(false)).toOption
        .exists(_._2.contains(false))
    }

  /** sbt BuildTarget IDs encode the ProjectRef and Configuration.id in the fragment. */
  private[processexecution] def sbtTargetMatches(root: Path, id: String, base: String, test: Boolean,
    configuration: SbtCompilerConfiguration): Boolean = try {
    val uri = new java.net.URI(id)
    val expected = if (configuration.sourceSet == "test") "Test" else "Compile"
    uri.getRawFragment == s"${configuration.projectId}/$expected" &&
      test == (expected == "Test") &&
      compilerScopePathC(root, id.takeWhile(_ != '#'), Some(true)).toOption.exists { case (build, present) =>
        present.contains(true) && build == _uri_path(configuration.buildUri)
      } &&
      compilerScopePathC(root, base, Some(true)).toOption.exists { case (module, present) =>
        present.contains(true) && module.toString == configuration.moduleRoot
      }
  } catch { case NonFatal(_) => false }

  private[processexecution] def sbtCompilerOptionsMatch(root: Path, configuration: SbtCompilerConfiguration,
    classpath: Vector[String], classes: String): Boolean =
    compilerScopePathC(root, classes, Some(true)).toOption.exists(_._1.toString == configuration.classesDirectory) &&
      SbtCompilerEvidence.matchesBspClasspathC(configuration, classpath).toOption.contains(true)

  private[processexecution] def sbtClasspathPath(entry: String): Path = {
    val path = if (entry.startsWith("file:")) _uri_path(entry) else Path.of(entry)
    require(path.isAbsolute && path.normalize() == path)
    SbtCompilerCapture.canonicalPath(path)
  }

  private def _uri_path(value: String): Path = {
    val uri = new java.net.URI(value)
    if (uri.getScheme != "file" || Option(uri.getAuthority).exists(_ != "localhost") ||
      uri.getQuery != null || uri.getFragment != null || uri.getPath == null || uri.getPath.isEmpty)
      throw new IllegalArgumentException("Nonlocal or malformed file URI")
    val path = Path.of(uri.getPath)
    if (!path.isAbsolute || path.normalize() != path) throw new IllegalArgumentException("Noncanonical absolute file URI")
    path
  }

  private[processexecution] def compilerScopePathC(root: Path, uri: String,
    directory: Option[Boolean]): Consequence[(Path, Option[Boolean])] = try {
    require(uri.length <= 8192 && !uri.exists(_.isControl))
    val path = _uri_path(uri)
    require(path.startsWith(root) && !Files.isSymbolicLink(root) && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
    val parts = root.relativize(path).iterator().asScala.toVector
    var current = root
    var present = Option(true)
    parts.zipWithIndex.foreach { case (part, index) =>
      current = current.resolve(part)
      if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) present = None
      else {
        val attrs = Files.readAttributes(current, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        require(present.nonEmpty && !attrs.isSymbolicLink && current.toRealPath() == current)
        require(if (index < parts.size - 1) attrs.isDirectory else attrs.isDirectory || attrs.isRegularFile)
        present = Some(attrs.isDirectory)
      }
    }
    require(directory.forall(kind => present.forall(_ == kind)))
    Consequence.success(path -> present)
  } catch { case NonFatal(_) => Consequence.configurationInvalid("BSP scope path is malformed, linked, foreign or unavailable") }

  def sourceC(root: Path, uri: String, directory: Boolean): Consequence[Option[Path]] = try {
    val path = _uri_path(uri)
    if (!path.startsWith(root) || Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
      throw new IllegalArgumentException("Source URI outside the admitted physical root")
    var current = root
    val parts = root.relativize(path).iterator().asScala.toVector
    var missing = false
    parts.zipWithIndex.foreach { case (part, index) =>
      current = current.resolve(part)
      if (Files.isSymbolicLink(current)) throw new IllegalArgumentException("Linked source URI")
      if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
        if (missing || !current.toRealPath().startsWith(root) ||
          (index < parts.size - 1 && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)))
          throw new IllegalArgumentException("Invalid existing source ancestor")
      } else if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) missing = true
      else throw new IllegalArgumentException("Unknown source ancestor state")
    }
    if (missing) {
      if (directory) Consequence.success(None)
      else Consequence.configurationInvalid("BSP source file is unavailable")
    } else if (directory && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
      Consequence.configurationInvalid("BSP directory declaration names a non-directory")
    else Consequence.success(Some(path.toRealPath()))
  } catch { case NonFatal(_) => Consequence.configurationInvalid("BSP source URI is malformed, linked, foreign or unavailable") }

  /** Classpath dependencies may be outside the workspace, but CLI list separators cannot be embedded. */
  def classpathC(value: String): Consequence[Path] = try {
    if (value == null || value.isEmpty || value.exists(_.isControl)) throw new IllegalArgumentException("Invalid classpath input")
    val path = if (value.startsWith("file:")) _uri_path(value) else {
      val candidate = Path.of(value)
      if (!candidate.isAbsolute || candidate.normalize() != candidate) throw new IllegalArgumentException("Nonlocal classpath input")
      candidate
    }
    val actual = path.toRealPath()
    if (path.toString.contains(java.io.File.pathSeparator) || actual.toString.contains(java.io.File.pathSeparator))
      throw new IllegalArgumentException("Ambiguous classpath separator")
    Consequence.success(actual)
  } catch { case NonFatal(_) => Consequence.configurationInvalid("BSP classpath requires an unambiguous available absolute local path") }
}
