package org.goldenport.cncf.processexecution

import java.nio.file.{Files, LinkOption, Path}
import scala.util.control.NonFatal
import io.circe.Json
import io.circe.jawn.JawnParser
import java.nio.charset.StandardCharsets.UTF_8
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.cncf.component.ComponentId
import org.goldenport.{Consequence, Conclusion}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.effect.{ExternalEffect, ExternalEffectKind}
import org.goldenport.cncf.workspace.{WorkspaceBinding, WorkspaceId, WorkspacePermission, WorkspaceRelativePath, WorkspaceExecutionAdmission}

enum SbtTestScope {
  case Full, Admission
}

/*
 * @since   Oct. 15, 2026
 *  version Oct. 24, 2026
 *  version Nov. 30, 2026
 * @version Dec. 14, 2026
 * @author  ASAMI, Tomoharu
 */
final case class SbtTarget(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection] = None,
  validationEstimate: Option[SbtValidationEstimate] = None,
  validationMode: Option[String] = None,
  validationProvider: Option[String] = None,
  validationDiscovery: Boolean = false, validationBatch: Vector[SbtValidationMode.Case] = Vector.empty,
  scopedInput: Option[SbtScopedInput] = None, lintInput: Option[SbtLintInput] = None,
  testScope: SbtTestScope = SbtTestScope.Full, compilerEvidenceRequested: Boolean = false) {
  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput], testScope: SbtTestScope) =
    this(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery,
      validationBatch, scopedInput, lintInput, testScope, false)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput], testScope: SbtTestScope): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery,
      validationBatch, scopedInput, lintInput, testScope, compilerEvidenceRequested)

  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput]) =
    this(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, SbtTestScope.Full)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope, compilerEvidenceRequested)
  // Retain the former eight-field JVM entries.
  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput]) =
    this(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, None)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope, compilerEvidenceRequested)

  // Retain the operational three-field JVM entries without adding overloaded defaults.
  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate]) =
    this(workspaceId, scenario, validationEstimate, None, None, false, Vector.empty, None)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode,
      validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope, compilerEvidenceRequested)

  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case]) =
    this(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, None)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope, compilerEvidenceRequested)
}
object SbtTarget {
  def apply(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput], testScope: SbtTestScope): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery,
      validationBatch, scopedInput, lintInput, testScope)

  def apply(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput)

  def apply(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput)

  def apply(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch)

  def apply(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate)
}

/** Exact upstream-resolved JSON object; CNCF neither resolves nor merges it. */
final case class SbtLintInput(identity: String, revision: String, configJson: String)

final case class SbtScopedPublication(publication: String, repository: WorkspaceRelativePath, staging: WorkspaceRelativePath)

final case class SbtScopedInput(component: ComponentId, buildWorkspace: WorkspaceId,
  ownerWorkspace: WorkspaceId, scope: String, selection: String, input: WorkspaceRelativePath,
  publication: Option[SbtScopedPublication] = None)

enum SbtOperation {
  case Compile, TestCompile, Test, TestOnly, FixCheck, PublishLocal, ScopedPublish
}

/** Evidence from the versioned build-owned admission selection and retained reports. */
final case class SbtAdmissionTestReport(selected: Vector[(String, String)], disposition: Option[SbtTestSelectionFailure])
object SbtAdmissionTestReport {
  private val prefix = "CNCF-ADMISSION-V1 selected "
  private val completed = "CNCF-ADMISSION-V1 completed"
  private val succeeded = "CNCF-ADMISSION-V1 succeeded "
  // ScalaTest's informational narrative can start before the success reporter writes its newline.
  private val _joined_success = "([A-Za-z0-9_-]+:[A-Za-z0-9_-]+)\\[info\\] +\\+ ([^\\s\\p{Cntrl}][^\\p{Cntrl}]*)".r

  private def _success_identity(payload: String): String = payload match {
    case _joined_success(identity, narrative) if !narrative.contains("CNCF-ADMISSION-V1") &&
        !narrative.contains("[info]") && !narrative.contains("[warn]") && !narrative.contains("[error]") =>
      identity
    case other => other
  }

  def assess(result: ProcessExecutionResult): SbtAdmissionTestReport = {
    def rejected(rows: Vector[(String, String)], reason: SbtTestSelectionFailure) = SbtAdmissionTestReport(rows, Some(reason))
    try {
      val captures = Vector(result.stdout, result.stderr)
      if (captures.exists(c => c == null || c.content == null || c.truncated || c.byteCount != c.content.size.toLong))
        rejected(Vector.empty, SbtTestSelectionFailure.IncompleteCapture)
      else {
        def decode(c: ProcessExecutionCapture): String = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(c.content.toArray)).toString
        def normalized(line: String): String = line.stripPrefix("[info] ").stripPrefix("[error] ")
        val lines = decode(result.stdout).linesIterator.map(normalized).toVector
        val stderr = decode(result.stderr)
        val failures = (lines ++ stderr.linesIterator.map(normalized)).filter(line =>
          line == "CNCF-ADMISSION-V1 empty" || line == "CNCF-ADMISSION-V1 unavailable")
        val selectedLines = lines.zipWithIndex.filter(_._1.startsWith(prefix))
        val ends = lines.zipWithIndex.filter(_._1 == completed)
        def token(s: String): String = {
          val bytes = java.util.Base64.getUrlDecoder.decode(s)
          val value = java.nio.charset.StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString
          require(java.util.Base64.getUrlEncoder.withoutPadding().encodeToString(bytes) == s && value.nonEmpty)
          value
        }
        val rows = if (selectedLines.size == 1) selectedLines.head._1.stripPrefix(prefix).split(",", -1).toVector.map { item =>
          val pair = item.split(":", -1); require(pair.length == 2); (token(pair(0)), token(pair(1)))
        } else Vector.empty
        val eventLines = lines.zipWithIndex.filter(_._1.startsWith(succeeded))
        val events = eventLines.map { case (line, index) =>
          val pair = _success_identity(line.stripPrefix(succeeded)).split(":", -1)
          require(pair.length == 2)
          index -> (token(pair(0)), token(pair(1)))
        }
        val observed = events.map(_._2)
        val markersValid = rows.nonEmpty && rows.distinct == rows && ends.size == 1 && selectedLines.size == 1 &&
          selectedLines.head._2 < ends.head._2 && !stderr.contains("CNCF-ADMISSION-V1 ") &&
          lines.count(_.startsWith("CNCF-ADMISSION-V1 ")) == 2 + eventLines.size &&
          eventLines.forall { case (_, i) => i > selectedLines.head._2 && i < ends.head._2 } &&
          lines.zipWithIndex.filter(_._1 == "All tests passed.").forall { case (_, i) => i > selectedLines.head._2 && i < ends.head._2 }
        if (failures == Vector("CNCF-ADMISSION-V1 empty")) rejected(rows, SbtTestSelectionFailure.ZeroTests)
        else if (failures == Vector("CNCF-ADMISSION-V1 unavailable")) rejected(rows, SbtTestSelectionFailure.DiscoveryUnavailable)
        else if (failures.nonEmpty || !markersValid) rejected(rows, SbtTestSelectionFailure.InvalidReport)
        else SbtTestSelectionDecoder.assessAdmissionReports(result, events, selectedLines.head._2, ends.head._2) match {
          case Right(()) if observed.distinct == observed && observed.toSet == rows.toSet => SbtAdmissionTestReport(rows, None)
          case Right(()) => rejected(rows, SbtTestSelectionFailure.InventoryMismatch)
          case Left(reason) => rejected(rows, reason)
        }
      }
    } catch { case NonFatal(_) => rejected(Vector.empty, SbtTestSelectionFailure.InvalidReport) }
  }
}

/** Admission failure carries no process receipt; admitted failures never imply safe replay. */
enum SbtExecutionAttempt {
  case Observed(result: SbtExecutionResult)
  case AdmissionRejected(target: SbtTarget, operation: SbtOperation, conclusion: Conclusion)
  case Uncertain(target: SbtTarget, operation: SbtOperation, conclusion: Conclusion)
}

enum SbtExecutionOutcome {
  case Succeeded
  case NotExecuted
  case Failed(exitCode: Int)
  case Incomplete(termination: ProcessExecutionTermination)
  case UnverifiedTests(reason: SbtTestSelectionFailure)
  case TestValidationFailed(reason: SbtTestSelectionFailure)
}

final case class SbtExecutionResult(
  target: SbtTarget,
  operation: SbtOperation,
  processResult: ProcessExecutionResult,
  testSelection: Option[SbtTestSelectionResult] = None,
  testObservation: Option[SbtTestObservation] = None,
  validationMode: Option[SbtValidationMode.Result] = None,
  discovery: Option[SbtValidationDiscovery.Result] = None,
  batch: Option[Vector[SbtValidationMode.CaseResult]] = None,
  lintInput: Option[SbtLintInput] = None,
  compilerEvidence: Option[SbtCompilerEvidence] = None
) {
  // Preserve the previous complete nine-field JVM constructor/copy entries.
  def this(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]], lintInput: Option[SbtLintInput]) =
    this(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch, lintInput, None)

  def copy(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]], lintInput: Option[SbtLintInput]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch, lintInput, compilerEvidence)

  /** Versioned sidecar; retain alongside the original native process capture. */
  def compilerEvidenceJson: Option[String] = compilerEvidence.map(SbtCompilerEvidence.encode)

  def this(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]]) =
    this(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch, None)

  def copy(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch, lintInput, compilerEvidence)

  // The legacy fifth field is reporter observation, never B2 mode evidence.
  def this(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult]) =
    this(target, operation, processResult, testSelection, None, None, None, None)

  def this(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation]) =
    this(target, operation, processResult, testSelection, testObservation, None, None, None)

  def copy(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation,
      validationMode, discovery, batch, lintInput, compilerEvidence)

  def copy(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation,
      validationMode, discovery, batch, lintInput, compilerEvidence)

  def admissionTestReport: Option[SbtAdmissionTestReport] =
    Option.when(target.testScope == SbtTestScope.Admission)(SbtAdmissionTestReport.assess(processResult))

  def outcome: SbtExecutionOutcome = processResult.termination match {
    case ProcessExecutionTermination.NotStarted => SbtExecutionOutcome.NotExecuted
    case ProcessExecutionTermination.Exited(0) if target.testScope == SbtTestScope.Admission =>
      admissionTestReport.get.disposition match {
        case Some(reason) => SbtExecutionOutcome.UnverifiedTests(reason)
        case None => SbtExecutionOutcome.Succeeded
      }
    case ProcessExecutionTermination.Exited(0) if target.validationDiscovery &&
        !discovery.exists(_.isInstanceOf[SbtValidationDiscovery.Result.Available]) =>
      SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.DiscoveryUnavailable)
    case ProcessExecutionTermination.Exited(0) if target.validationBatch.nonEmpty =>
      if (batch.exists(values => values.map(_.selected) == target.validationBatch && values.forall(_.status == "passed")))
        SbtExecutionOutcome.Succeeded
      else SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.BatchSelectionMismatch)
    case ProcessExecutionTermination.Exited(0) if target.validationMode.nonEmpty &&
        !validationMode.exists {
          case SbtValidationMode.Result.Observed(value) => value.mode == target.validationMode.get &&
            target.validationProvider.forall(_ == value.provider)
          case _ => false
        } =>
      SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.ModeObservationMismatch)
    case ProcessExecutionTermination.Exited(0) if operation == SbtOperation.TestOnly => testSelection match {
      case Some(SbtTestSelectionResult.Verified(_, _, _)) => SbtExecutionOutcome.Succeeded
      case Some(SbtTestSelectionResult.Rejected(reason)) => reason match {
        case SbtTestSelectionFailure.FailedTests | SbtTestSelectionFailure.ZeroTests |
             SbtTestSelectionFailure.SuiteMismatch | SbtTestSelectionFailure.ScenarioMismatch |
             SbtTestSelectionFailure.InventoryMismatch => SbtExecutionOutcome.TestValidationFailed(reason)
        case _ => SbtExecutionOutcome.UnverifiedTests(reason)
      }
      case None => SbtExecutionOutcome.UnverifiedTests(SbtTestSelectionFailure.MissingSelection)
    }
    case ProcessExecutionTermination.Exited(0) => SbtExecutionOutcome.Succeeded
    case ProcessExecutionTermination.Exited(code) => SbtExecutionOutcome.Failed(code)
    case termination => SbtExecutionOutcome.Incomplete(termination)
  }

  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.Build, target.workspaceId)
}

object SbtExecutionResult {
  def apply(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]], lintInput: Option[SbtLintInput]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch, lintInput)

  def apply(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch)

  def apply(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection)

  def apply(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation)
}

/** Immutable runtime tag: neither a request selector nor a separate tool registry. */
private[cncf] final case class SbtProgramMetadata(
  binding: WorkspaceBinding,
  operation: SbtOperation,
  testClasses: Vector[String] = Vector.empty,
  scenario: Option[SbtScenarioSelection] = None,
  validationMode: Option[SbtValidationMode.Binding] = None,
  discovery: Option[SbtValidationDiscovery.Binding] = None, discoveredTests: Boolean = false,
  lintEnabled: Boolean = false, lintInput: Option[SbtLintInput] = None,
  compilerCapture: Option[SbtCompilerCaptureContext] = None
) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.Build, binding.workspaceId)
}

private[cncf] final case class PreparedSbtProgram(
  definition: ProcessProgramDefinition,
  operation: SbtOperation,
  testclasses: Vector[String],
  validationmode: Option[SbtValidationMode.Binding],
  discovery: Option[SbtValidationDiscovery.Binding],
  discoveredtests: Boolean,
  lintenabled: Boolean
) {
  def bindC(binding: WorkspaceBinding): Consequence[ProcessProgramDefinition] =
    if (binding == null) WorkspaceBinding.unavailableC
    else binding.workingDirectoryC.map(_ => ProcessProgramDefinition.bindPrepared(definition,
      sbt = Some(SbtProgramMetadata(binding, operation, testclasses,
        validationMode = validationmode, discovery = discovery, discoveredTests = discoveredtests, lintEnabled = lintenabled))))
}

private[cncf] object SbtProgramDefinition {
  def createC(
    binding: WorkspaceBinding,
    operation: SbtOperation,
    capability: ProcessCapabilityId,
    safeProgramIdentity: String,
    sbtExecutable: Path,
    limits: ProcessExecutionLimits,
    environment: Map[String, String],
    testClasses: Vector[String] = Vector.empty,
    validationMode: Option[SbtValidationMode.Binding] = None,
    discovery: Option[SbtValidationDiscovery.Binding] = None, discoveredTests: Boolean = false, lintEnabled: Boolean = false
  ): Consequence[ProcessProgramDefinition] =
    prepareC(operation, capability, safeProgramIdentity, sbtExecutable, limits, environment,
      testClasses, validationMode, discovery, discoveredTests, lintEnabled).flatMap(_.bindC(binding))

  def prepareC(
    operation: SbtOperation,
    capability: ProcessCapabilityId,
    safeProgramIdentity: String,
    sbtExecutable: Path,
    limits: ProcessExecutionLimits,
    environment: Map[String, String],
    testClasses: Vector[String],
    validationMode: Option[SbtValidationMode.Binding],
    discovery: Option[SbtValidationDiscovery.Binding],
    discoveredTests: Boolean, lintEnabled: Boolean = false
  ): Consequence[PreparedSbtProgram] =
    for {
      _ <- if (operation != null) Consequence.unit else _invalid_operation_c
      _ <- if (discoveredTests && operation == SbtOperation.TestOnly && testClasses.isEmpty && discovery.nonEmpty) Consequence.unit
        else SbtTestSelectionPolicy.validateC(operation, testClasses)
      _ <- if (discovery == null || discovery.exists(_ == null)) Consequence.configurationInvalid("Invalid ordinary discovery binding")
        else discovery.fold(Consequence.unit)(_.validateC.map(_ => ()))
      _ <- if ((!discoveredTests || (operation == SbtOperation.TestOnly && discovery.nonEmpty && validationMode.nonEmpty)) &&
          (discovery.isEmpty || operation == SbtOperation.TestCompile || discoveredTests)) Consequence.unit
        else Consequence.configurationInvalid("Discovery requires opted-in TestCompile and independently declared dynamic TestOnly mode authority")
      _ <- if (validationMode == null || validationMode.exists(_ == null)) Consequence.configurationInvalid("Invalid optional mode binding")
        else validationMode.fold(Consequence.unit)(_.validateC.map(_ => ()))
      _ <- if (validationMode.isEmpty || operation == SbtOperation.TestOnly) Consequence.unit
        else Consequence.configurationInvalid("Mode binding requires exact TestOnly selection")
      _ <- if (!lintEnabled || operation == SbtOperation.FixCheck) Consequence.unit else Consequence.configurationInvalid("Lint input binding requires FixCheck")
      executable <- SbtExecutableLocation.resolveC(sbtExecutable, environment)
      basearguments = Vector(
        "--batch",
        "-Dsbt.server.autostart=false",
        "-Dsbt.supershell=false",
        "-Dsbt.color=false",
        operation match {
          case SbtOperation.Compile => "compile"
          case SbtOperation.TestCompile => "Test / compile"
          case SbtOperation.Test => "test"
          case SbtOperation.TestOnly => "testOnly " + testClasses.mkString(" ")
          case SbtOperation.FixCheck => "fixCheck"
          case SbtOperation.PublishLocal => "publishLocal"
          case SbtOperation.ScopedPublish => "smDevelopmentArtifactPublish"
        }
      )
      arguments = if (operation == SbtOperation.TestCompile && discovery.nonEmpty)
        basearguments.dropRight(1) ++ SbtValidationDiscovery.tasks else basearguments
      definition <- ProcessProgramDefinition.fromRuntimeC(
        capability, safeProgramIdentity, executable.toString, arguments,
        ProcessArgumentPolicy(arguments), limits, Set.empty, environment = environment
      )
    } yield PreparedSbtProgram(definition, operation, testClasses, validationMode, discovery, discoveredTests, lintEnabled)

  private def _invalid_operation_c: Consequence[Unit] =
    Consequence.argumentPolicyViolation("operation", "sbt.execution.operation", "Compile, TestCompile, Test, TestOnly, FixCheck or PublishLocal", "unknown")
}

private[cncf] object SbtExecutionAdmission {
  def decode(
    target: SbtTarget,
    operation: SbtOperation,
    execution: ResolvedProcessExecution,
    result: ProcessExecutionResult
  ): SbtExecutionResult = {
    val metadata = execution.definition._sbt_metadata
    val assessed = Option.when(target.validationBatch.isEmpty && operation == SbtOperation.TestOnly)(
      SbtTestReassessment.reassess(target, metadata.map(_.testClasses).getOrElse(Vector.empty), result))
    val discovery = Option.when(target.validationDiscovery)(metadata.flatMap(_.discovery)
      .map(binding => SbtValidationDiscovery.decode(target.workspaceId, binding, result))
      .getOrElse(SbtValidationDiscovery.Result.Unavailable("ordinary discovery binding is unavailable")))
    val batch = Option.when(target.validationBatch.nonEmpty)(SbtValidationMode.decodeBatch(target.validationBatch, result, metadata.flatMap(_.validationMode).map(_.provider)))
    SbtExecutionResult(target, operation, result, assessed.flatMap(_.testSelection), assessed.flatMap(_.testObservation),
      validationMode = SbtValidationMode.decode(target, execution, result), discovery = discovery, batch = batch,
      lintInput = metadata.flatMap(_.lintInput),
      compilerEvidence = Option.when(target.compilerEvidenceRequested)(
        SbtCompilerCapture.assess(target, operation, execution, result)))
  }

  def validateGenericExecutionC(execution: ResolvedProcessExecution): Consequence[Unit] =
    if (execution.definition._sbt_metadata.nonEmpty)
      Consequence.argumentPolicyViolation(
        "sbt", "sbt.execution.typed-intent", "typed UnitOfWork SBT intent", "generic ProcessExec"
      )
    else
      Consequence.unit

  def resolveC(
    context: ExecutionContext,
    target: SbtTarget,
    operation: SbtOperation
  ): Consequence[ResolvedProcessExecution] =
    for {
      _ <- if (target != null && operation != null) Consequence.unit else
        Consequence.argumentPolicyViolation("sbt", "sbt.execution.intent", "typed target and operation", "invalid")
      _ <- if (target.testScope != null && (target.testScope == SbtTestScope.Full || operation == SbtOperation.Test)) Consequence.unit
        else Consequence.configurationInvalid("Admission scope requires typed Test")
      _ <- if (!target.compilerEvidenceRequested || operation == SbtOperation.Compile || operation == SbtOperation.TestCompile)
        Consequence.unit else Consequence.configurationInvalid("Compiler evidence requires Compile or TestCompile")
      _ <- SbtScenarioSelection.validateOptionC(target.scenario, operation)
      workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
        Consequence.serviceUnavailable("Workspace Execution admission is not configured")
      )
      binding <- workspace.admitC(context.cncfCore.scope, target.workspaceId, WorkspacePermission.Manage)
      admission <- context.cncfCore.scope.processExecutionAdmissionOption.map(Consequence.success).getOrElse(
        Consequence.serviceUnavailable("Process Execution admission is not configured")
      )
      execution <- admission.admitSbtForScopeC(context.cncfCore.scope, binding, operation, target.scenario)
      scopedTest <- if (target.testScope == SbtTestScope.Full) Consequence.success(execution) else {
        val definition = execution.definition
        if (definition.fixedArguments.lastOption != Some("test")) Consequence.serviceUnavailable("Admission requires the fixed Test definition")
        else ProcessProgramDefinition.fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity,
          definition._executable_location, definition.fixedArguments.dropRight(1) :+ "testAdmission",
          definition.maximumLimits, definition._environment.values, definition._sbt_metadata.get).map(value => execution.copy(definition = value))
      }
      _ <- SbtValidationDiscovery.admitC(target, operation, scopedTest)
      batched <- SbtValidationMode.specializeBatchC(scopedTest, target, operation)
      mode <- SbtValidationMode.specializeC(batched, target)
      scoped <- SbtScopedInputAdmission.applyC(context, workspace, target, operation, mode)
      jvm <- SbtJvmParameters.applyC(context.resolvedParameters, scoped)
      lint <- SbtLintInputAdmission.applyC(target, operation, jvm)
      limits <- SbtTestOutputParameters.applyC(context.resolvedParameters, operation, lint.effectiveLimits)
      estimated <- SbtValidationEstimate.applyC(target, operation,
        lint.definition._sbt_metadata.map(_.testClasses).getOrElse(Vector.empty), limits)
      captured <- SbtCompilerCapture.prepareC(lint.copy(effectiveLimits = estimated), target.compilerEvidenceRequested)
    } yield captured

  /** Tagged executions have no WorkArea projections or caller-provided process input. */
  def validateRequestC(request: ProcessExecutionRequest): Consequence[Unit] =
    if (request.arguments.isEmpty && request.workingDirectory.isEmpty && request.outputs.isEmpty &&
      request.inputFiles.isEmpty && request.resourceTrees.isEmpty &&
      request.input == ProcessExecutionInput.Empty && request.requestedLimits == ProcessExecutionLimits.empty)
      Consequence.unit
    else
      Consequence.argumentPolicyViolation(
        "sbt", "sbt.execution.fixed-intent", "runtime-owned Compile/Test/TestOnly/FixCheck without request overrides", "unapproved"
      )
}

/** Validate logical references and current input before adding the fixed property. */
private[cncf] object SbtScopedInputAdmission {
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private def _valid_id(p: String): Boolean = p != null && p.matches("[A-Za-z0-9_.-]{1,128}")
  private def _invalid_c[A]: Consequence[A] = Consequence.configurationInvalid("Invalid scoped SBT execution input")

  def applyC(context: ExecutionContext, workspace: WorkspaceExecutionAdmission, target: SbtTarget,
    operation: SbtOperation, execution: ResolvedProcessExecution): Consequence[ResolvedProcessExecution] = {
    if (target.scopedInput == null) _invalid_c
    else target.scopedInput match {
      case None => if (operation == SbtOperation.ScopedPublish) _invalid_c else Consequence.success(execution)
      case Some(input) if input == null => _invalid_c
      case Some(input) => for {
        owner <- WorkspaceExecutionAdmission.componentIdC(context.cncfCore.scope)
        _ <- if (input.component == owner && input.buildWorkspace == target.workspaceId &&
          _valid_id(input.scope) && _valid_id(input.selection) && input.input.value != null &&
          input.publication != null && !input.publication.exists(_ == null) &&
          ((Set(SbtOperation.Compile, SbtOperation.TestCompile, SbtOperation.TestOnly).contains(operation) && input.publication.isEmpty) ||
           (operation == SbtOperation.ScopedPublish && input.publication.nonEmpty))) Consequence.unit else _invalid_c
        binding <- workspace.admitC(context.cncfCore.scope, input.ownerWorkspace,
          if (input.publication.nonEmpty) WorkspacePermission.Manage else WorkspacePermission.ReadOnly)
        relative <- WorkspaceRelativePath.parseC(input.input.value)
        path <- binding.resolveRelativeC(relative)
        _ <- input.publication.fold(Consequence.unit) { p => for {
          _ <- if (_valid_id(p.publication) && p.repository.value != null && p.staging.value != null && p.repository != p.staging) Consequence.unit else _invalid_c
          repositoryRelative <- WorkspaceRelativePath.parseC(p.repository.value)
          stagingRelative <- WorkspaceRelativePath.parseC(p.staging.value)
          repository <- binding.resolveRelativeC(repositoryRelative)
          staging <- binding.resolveRelativeC(stagingRelative)
          _ <- if (Files.isDirectory(repository, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS) &&
            !repository.startsWith(staging) && !staging.startsWith(repository)) Consequence.unit else _invalid_c
        } yield () }
        _ <- _validate_file_c(path, input)
        definition = execution.definition
        updated <- ProcessProgramDefinition.fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity,
          definition._executable_location, Vector("-Dsm.artifact.selection=" + path.toString) ++ definition.fixedArguments,
          definition.maximumLimits, definition._environment.values, definition._sbt_metadata.get)
      } yield execution.copy(definition = updated)
    }
  }

  private def _validate_file_c(path: Path, input: SbtScopedInput): Consequence[Unit] = try {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 65536) _invalid_c
    else {
      val stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
      val bytes = try stream.readNBytes(65537) finally stream.close()
      if (bytes.length > 65536) _invalid_c
      else {
        val text = java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString
        val values = Vector("schema" -> "cncf.scoped-sbt-input.v1",
          "kind" -> (if (input.publication.nonEmpty) "producer" else "consumer"),
          "component" -> input.component.name, "buildWorkspace" -> input.buildWorkspace.print,
          "ownerWorkspace" -> input.ownerWorkspace.print, "scope" -> input.scope, "selection" -> input.selection) ++
          input.publication.toVector.flatMap(p => Vector("publication" -> p.publication,
            "repository" -> p.repository.print, "staging" -> p.staging.print))
        val valid = _parser.parse(text).toOption.exists(json => json.isObject &&
          values.forall { case (key, value) => json.hcursor.get[String](key).toOption.contains(value) } &&
          (input.publication.nonEmpty || Vector("publication", "repository", "staging").forall(k => !json.hcursor.downField(k).succeeded)))
        if (valid) Consequence.unit else _invalid_c
      }
    }
  } catch { case NonFatal(_) => _invalid_c }
}

/** Specialize an admitted fixed FixCheck only when it carries explicit lint input. */
private[cncf] object SbtLintInputAdmission {
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private def _invalid_c[A]: Consequence[A] = Consequence.configurationInvalid("Invalid or unavailable typed lint input")

  def applyC(target: SbtTarget, operation: SbtOperation, execution: ResolvedProcessExecution): Consequence[ResolvedProcessExecution] = {
    if (target.lintInput == null) _invalid_c
    else target.lintInput match {
      case None => Consequence.success(execution)
      case Some(input) if operation == SbtOperation.FixCheck && input != null =>
        val valid = input.identity != null && input.identity.matches("[A-Za-z0-9_.-]{1,128}") &&
          input.revision != null && input.revision.matches("[A-Za-z0-9_.-]{1,128}") &&
          input.configJson != null && java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(input.configJson) &&
          input.configJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 65536 &&
          _parser.parse(input.configJson).toOption.exists(_.isObject)
        if (!valid) _invalid_c
        else {
          val envelope = io.circe.Json.obj("identity" -> io.circe.Json.fromString(input.identity),
            "revision" -> io.circe.Json.fromString(input.revision),
            "config" -> _parser.parse(input.configJson).toOption.get).noSpaces
          val encoded = java.util.Base64.getUrlEncoder.withoutPadding().encodeToString(envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8))
          val definition = execution.definition
          val arguments = definition.fixedArguments.dropRight(1) ++ Vector("-Dcncf.sbt.lint.input=" + encoded, definition.fixedArguments.last)
          val bytes = arguments.map(_.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong).sum
          val limits = execution.effectiveLimits
          if (limits.argumentCount.exists(arguments.size.toLong > _) || limits.argumentBytes.exists(bytes > _)) _invalid_c
          else ProcessProgramDefinition.fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity,
            definition._executable_location, arguments, definition.maximumLimits, definition._environment.values,
            definition._sbt_metadata.get.copy(lintInput = Some(input))).map(value => execution.copy(definition = value))
        }
      case _ => _invalid_c
    }
  }
}

/** A compiler configuration observed at Zinc's actual compileInputs boundary. */
enum SbtCompilerEvidenceDisposition {
  case Authoritative, Missing, Ambiguous, Stale, Invalid
}
final case class SbtCompilerFileIdentity(path: String, sha256: String)
final case class SbtCompilerConfiguration(identity: String, buildUri: String, projectId: String,
  moduleRoot: String, sourceSet: String, scalaVersion: String, scalacOptions: Vector[String],
  classpath: Vector[SbtCompilerFileIdentity], sources: Vector[SbtCompilerFileIdentity], classesDirectory: String)
final case class SbtCompilerDiagnostic(configuration: String, source: SbtCompilerFileIdentity,
  line: Option[Int], message: String)
final case class SbtCompilerEvidence(disposition: SbtCompilerEvidenceDisposition, reason: String,
  workspaceId: String, workspaceRoot: String, candidateDigest: String, invocationId: String,
  operation: SbtOperation, configurations: Vector[SbtCompilerConfiguration], diagnostics: Vector[SbtCompilerDiagnostic],
  processDigest: String)

/** Explicit retained representation. Historical absence means missing evidence, never agreement. */
object SbtCompilerEvidence {
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _schema = "cncf.sbt-compiler-evidence.v1"
  private val _scoped_schema = "cncf.sbt-compiler-evidence.v2"
  private val _scoped_schema_v3 = "cncf.sbt-compiler-evidence.v3"
  private val _scoped_schema_v4 = "cncf.sbt-compiler-evidence.v4"
  private val _scoped_schema_v7 = "cncf.sbt-compiler-evidence.v7"
  private val _scoped_schema_v6 = "cncf.sbt-compiler-evidence.v6"
  private val _scoped_schema_v5 = "cncf.sbt-compiler-evidence.v5"
  private[cncf] def fileJson(file: SbtCompilerFileIdentity): Json =
    Json.obj("path" -> Json.fromString(file.path), "sha256" -> Json.fromString(file.sha256))
  private[cncf] def configurationJson(value: SbtCompilerConfiguration): Json = Json.obj(
    "identity" -> Json.fromString(value.identity), "buildUri" -> Json.fromString(value.buildUri),
    "projectId" -> Json.fromString(value.projectId), "moduleRoot" -> Json.fromString(value.moduleRoot),
    "sourceSet" -> Json.fromString(value.sourceSet), "scalaVersion" -> Json.fromString(value.scalaVersion),
    "scalacOptions" -> Json.arr(value.scalacOptions.map(Json.fromString)*),
    "classpath" -> Json.arr(value.classpath.map(fileJson)*), "sources" -> Json.arr(value.sources.map(fileJson)*),
    "classesDirectory" -> Json.fromString(value.classesDirectory))
  private[cncf] def diagnosticJson(value: SbtCompilerDiagnostic): Json = Json.obj(
    "configuration" -> Json.fromString(value.configuration), "source" -> fileJson(value.source),
    "line" -> value.line.map(Json.fromInt).getOrElse(Json.Null), "message" -> Json.fromString(value.message))

  def encode(evidence: SbtCompilerEvidence): String = Json.obj(
    "schema" -> Json.fromString(if (evidence.invocationId.startsWith("scope-v7:")) _scoped_schema_v7 else if (evidence.invocationId.startsWith("scope-v6:")) _scoped_schema_v6 else if (evidence.invocationId.startsWith("scope-v5:")) _scoped_schema_v5 else if (evidence.invocationId.startsWith("scope-v4:")) _scoped_schema_v4 else if (evidence.invocationId.startsWith("scope-v3:")) _scoped_schema_v3 else if (evidence.invocationId.startsWith("scope-v2:")) _scoped_schema else _schema), "disposition" -> Json.fromString(evidence.disposition.toString),
    "reason" -> Json.fromString(evidence.reason), "workspaceId" -> Json.fromString(evidence.workspaceId),
    "workspaceRoot" -> Json.fromString(evidence.workspaceRoot), "candidateDigest" -> Json.fromString(evidence.candidateDigest),
    "invocationId" -> Json.fromString(evidence.invocationId), "operation" -> Json.fromString(evidence.operation.toString),
    "configurations" -> Json.arr(evidence.configurations.map(configurationJson)*),
    "diagnostics" -> Json.arr(evidence.diagnostics.map(diagnosticJson)*),
    "processDigest" -> Json.fromString(evidence.processDigest)).noSpaces

  /** Fresh read-only comparison under the current component's existing Manage admission. */
  def verifyWorkspaceC(context: ExecutionContext, workspaceId: WorkspaceId,
    evidence: SbtCompilerEvidence): Consequence[Unit] = for {
    _ <- if (evidence.disposition == SbtCompilerEvidenceDisposition.Authoritative &&
      evidence.workspaceId == workspaceId.print) Consequence.unit
      else Consequence.stateConflict("Compiler evidence is not authoritative for the selected workspace")
    admission <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- admission.admitC(context.cncfCore.scope, workspaceId, WorkspacePermission.Manage)
    root <- binding.workingDirectoryC
    digest <- if (!evidence.candidateDigest.matches("[0-9a-f]{64}"))
      Consequence.stateConflict("Compiler evidence has an unknown workspace observation")
    else SbtCompilerCapture.observationDigestC(binding, evidence.invocationId)
    _ <- if (root.toString == evidence.workspaceRoot && digest == evidence.candidateDigest)
      Consequence.unit else Consequence.stateConflict("Compiler evidence workspace or candidate inputs changed")
    _ <- Consequence(evidence.configurations.forall(SbtCompilerCapture.configurationUnchanged)).flatMap(valid =>
        if (valid) Consequence.unit else Consequence.stateConflict("Compiler evidence source or classpath changed"))
  } yield ()

  /** As-of decoding does not query a later workspace or replace the retained process. */
  def decodeRetainedC(json: String, process: ProcessExecutionResult): Consequence[SbtCompilerEvidence] = try {
    require(json.length <= 16 * 1024 * 1024)
    val value = _parser.parse(json).toOption.get
    def _text_(key: String): String = value.hcursor.get[String](key).toOption.get
    val schema = _text_("schema")
    require(schema == _schema || schema == _scoped_schema || schema == _scoped_schema_v3 || schema == _scoped_schema_v4 || schema == _scoped_schema_v5 || schema == _scoped_schema_v6 || schema == _scoped_schema_v7)
    val evidence = SbtCompilerEvidence(SbtCompilerEvidenceDisposition.valueOf(_text_("disposition")), _text_("reason"),
      _text_("workspaceId"), _text_("workspaceRoot"), _text_("candidateDigest"), _text_("invocationId"),
      SbtOperation.valueOf(_text_("operation")),
      value.hcursor.get[Vector[Json]]("configurations").toOption.get.map(readConfiguration),
      value.hcursor.get[Vector[Json]]("diagnostics").toOption.get.map(readDiagnostic), _text_("processDigest"))
    require(if (schema == _scoped_schema_v7) evidence.invocationId.startsWith("scope-v7:") &&
      evidence.invocationId.length > "scope-v7:".length
      else if (schema == _scoped_schema_v6) evidence.invocationId.startsWith("scope-v6:") &&
      evidence.invocationId.length > "scope-v6:".length
      else if (schema == _scoped_schema_v5) evidence.invocationId.startsWith("scope-v5:") &&
      evidence.invocationId.length > "scope-v5:".length
      else if (schema == _scoped_schema_v4) evidence.invocationId.startsWith("scope-v4:") &&
      evidence.invocationId.length > "scope-v4:".length
      else if (schema == _scoped_schema_v3) evidence.invocationId.startsWith("scope-v3:") &&
      evidence.invocationId.length > "scope-v3:".length
      else if (schema == _scoped_schema) evidence.invocationId.startsWith("scope-v2:") &&
        evidence.invocationId.length > "scope-v2:".length
      else !evidence.invocationId.startsWith("scope-v2:") && !evidence.invocationId.startsWith("scope-v3:") && !evidence.invocationId.startsWith("scope-v4:") && !evidence.invocationId.startsWith("scope-v5:") && !evidence.invocationId.startsWith("scope-v6:") && !evidence.invocationId.startsWith("scope-v7:"))
    require(evidence.operation == SbtOperation.Compile || evidence.operation == SbtOperation.TestCompile)
    require(evidence.processDigest == SbtCompilerCapture.processDigest(process))
    require(evidence.disposition != SbtCompilerEvidenceDisposition.Authoritative ||
      (evidence.candidateDigest.matches("[0-9a-f]{64}") && evidence.invocationId.nonEmpty &&
        evidence.configurations.size == 1 && evidence.diagnostics.nonEmpty && evidence.diagnostics.forall(d =>
          d.configuration == evidence.configurations.head.identity && evidence.configurations.head.sources.contains(d.source)) &&
        SbtCompilerCapture.verifyRetainedEvents(evidence, process)))
    Consequence.success(evidence)
  } catch { case NonFatal(_) => Consequence.argumentFormatError("compilerEvidence", "complete matching v1 through v7 retained evidence", "invalid") }

  private[cncf] def readFile(value: Json): SbtCompilerFileIdentity = {
    val file = SbtCompilerFileIdentity(value.hcursor.get[String]("path").toOption.get,
      value.hcursor.get[String]("sha256").toOption.get)
    require(Path.of(file.path).isAbsolute && file.sha256.matches("[0-9a-f]{64}"))
    file
  }
  private[cncf] def readConfiguration(value: Json): SbtCompilerConfiguration = {
    def _text_(key: String): String = value.hcursor.get[String](key).toOption.get
    val configuration = SbtCompilerConfiguration(_text_("identity"), _text_("buildUri"), _text_("projectId"),
      _text_("moduleRoot"), _text_("sourceSet"), _text_("scalaVersion"),
      value.hcursor.get[Vector[String]]("scalacOptions").toOption.get,
      value.hcursor.get[Vector[Json]]("classpath").toOption.get.map(readFile),
      value.hcursor.get[Vector[Json]]("sources").toOption.get.map(readFile), _text_("classesDirectory"))
    require(configuration.identity.nonEmpty && configuration.projectId.nonEmpty && configuration.scalaVersion.nonEmpty &&
      Set("main", "test").contains(configuration.sourceSet) && Path.of(configuration.moduleRoot).isAbsolute &&
      Path.of(configuration.classesDirectory).isAbsolute &&
      configuration.sources.map(_.path).distinct.size == configuration.sources.size &&
      configuration.sources.forall(_.sha256 != SbtCompilerCapture.absentClasspathSha256))
    configuration
  }
  private[cncf] def readDiagnostic(value: Json): SbtCompilerDiagnostic = {
    val diagnostic = SbtCompilerDiagnostic(value.hcursor.get[String]("configuration").toOption.get,
      readFile(value.hcursor.downField("source").focus.get), value.hcursor.get[Option[Int]]("line").toOption.get,
      value.hcursor.get[String]("message").toOption.get)
    require(diagnostic.configuration.nonEmpty && diagnostic.line.forall(_ > 0))
    diagnostic
  }
}

private[cncf] final case class SbtCompilerCaptureContext(invocation: String, root: Path,
  snapshot: Option[String])

/** Fixed session settings, without a plugin, subsequent query or tracked build edit. */
private[cncf] object SbtCompilerCapture {
  private val _prefix = "CNCF-COMPILER-V1 "
  private val _parser = JawnParser(allowDuplicateKeys = false)
  val absentClasspathSha256: String = ScalaToolWorkspaceSnapshot.sha256(
    "cncf.sbt-compiler-classpath-absent.v1\u0000".getBytes(UTF_8).toVector)
  private val _empty_sha256 = ScalaToolWorkspaceSnapshot.sha256(Vector.empty)

  /** Select the same observation for initial reconciliation and retained readback. */
  private[cncf] def observationDigestC(binding: WorkspaceBinding, invocation: String): Consequence[String] = {
    val versions = Vector("scope-v2:", "scope-v3:", "scope-v4:", "scope-v5:", "scope-v6:", "scope-v7:")
    versions.find(invocation.startsWith) match {
      case Some(prefix) if invocation.length == prefix.length =>
        Consequence.stateConflict("Compiler evidence has an unknown workspace observation")
      case Some("scope-v7:") => ScalaToolWorkspaceSnapshot.scopedObservationC(binding).map(_.digest)
      case Some("scope-v6:") => ScalaToolWorkspaceSnapshot.scopedObservationV6C(binding).map(_.digest)
      case Some("scope-v5:") => ScalaToolWorkspaceSnapshot.scopedObservationV5C(binding).map(_.digest)
      case Some("scope-v4:") => ScalaToolWorkspaceSnapshot.scopedObservationV4C(binding).map(_.digest)
      case Some("scope-v3:") => ScalaToolWorkspaceSnapshot.scopedObservationV3C(binding).map(_.digest)
      case Some("scope-v2:") => ScalaToolWorkspaceSnapshot.scopedObservationV2C(binding).map(_.digest)
      case Some(_) => Consequence.stateConflict("Compiler evidence has an unknown workspace observation")
      case None => ScalaToolWorkspaceSnapshot.inventoryC(binding).map(ScalaToolWorkspaceSnapshot.digest)
    }
  }

  /** Resolve an absent suffix through an existing physical parent without creating it. */
  def canonicalPath(path: Path): Path = {
    var parent = path.toAbsolutePath.normalize
    var suffix = Vector.empty[String]
    while (Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
      suffix = parent.getFileName.toString +: suffix
      parent = parent.getParent
      require(parent != null)
    }
    require(Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(parent))
    val physical = parent.toRealPath()
    require(suffix.isEmpty || Files.isDirectory(physical, LinkOption.NOFOLLOW_LINKS))
    val canonical = suffix.foldLeft(physical)((base, name) => base.resolve(name))
    require(suffix.isEmpty || Files.notExists(canonical, LinkOption.NOFOLLOW_LINKS))
    canonical
  }

  /** Absence is an observed classpath state, distinct from an empty directory. */
  def classpathIdentity(path: Path): SbtCompilerFileIdentity = {
    val canonical = canonicalPath(path)
    if (Files.notExists(canonical, LinkOption.NOFOLLOW_LINKS))
      SbtCompilerFileIdentity(canonical.toString, absentClasspathSha256)
    else fileIdentity(canonical)
  }

  def configurationUnchanged(configuration: SbtCompilerConfiguration): Boolean =
    configuration.sources.forall(f => fileIdentity(Path.of(f.path)) == f) &&
      configuration.classpath.forall { observed =>
        val current = classpathIdentity(Path.of(observed.path))
        current == observed || (observed.sha256 == absentClasspathSha256 &&
          observed.path == canonicalPath(Path.of(configuration.classesDirectory)).toString &&
          current.path == observed.path && current.sha256 == _empty_sha256 &&
          Files.isDirectory(Path.of(current.path), LinkOption.NOFOLLOW_LINKS) &&
          Using.resource(Files.list(Path.of(current.path)))(_.findAny().isEmpty))
      }

  def processDigest(result: ProcessExecutionResult): String = ScalaToolWorkspaceSnapshot.sha256(
    (result.termination.toString + "\u0000" + result.safeProgramIdentity + "\u0000" + result.elapsedMillis + "\u0000" +
      result.artifacts.map(a => a.name.toString + ":" + a.kind.toString + ":" + a.byteCount).mkString("|") + "\u0000" +
      result.stdout.byteCount + ":" + result.stdout.truncated + "\u0000" + result.stderr.byteCount + ":" + result.stderr.truncated + "\u0000")
      .getBytes(UTF_8).toVector ++ result.stdout.content ++ result.stderr.content)

  def prepareC(execution: ResolvedProcessExecution, requested: Boolean): Consequence[ResolvedProcessExecution] = {
    val definition = execution.definition
    definition._sbt_metadata match {
      case Some(metadata) if requested && (metadata.operation == SbtOperation.Compile || metadata.operation == SbtOperation.TestCompile) =>
        metadata.binding.workingDirectoryC.flatMap { root =>
          val snapshot = ScalaToolWorkspaceSnapshot.scopedObservationC(metadata.binding).toOption.map(_.digest)
          val capture = SbtCompilerCaptureContext("scope-v7:" + java.util.UUID.randomUUID().toString, root, snapshot)
          val commands = _command(capture, metadata)
          val tasks = if (metadata.discovery.nonEmpty) SbtValidationDiscovery.tasks.size else 1
          val arguments = definition.fixedArguments.dropRight(tasks) ++ commands ++ definition.fixedArguments.takeRight(tasks)
          ProcessProgramDefinition.fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity,
            definition._executable_location, arguments, definition.maximumLimits, definition._environment.values,
            metadata.copy(compilerCapture = Some(capture))).map(value => execution.copy(definition = value))
        }
      case _ => Consequence.success(execution)
    }
  }

  /** Hash canonical regular files or directory contents in stable relative-path order. */
  def fileIdentity(path: Path): SbtCompilerFileIdentity = {
    val canonical = path.toRealPath()
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    var count = 0L
    def _read_(file: Path): Unit = {
      require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(file))
      val before = Files.readAttributes(file, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      Using.resource(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) { input =>
        val buffer = new Array[Byte](8192)
        var n = input.read(buffer)
        while (n >= 0) {
          count += n
          require(count <= 512L * 1024L * 1024L)
          digest.update(buffer, 0, n)
          n = input.read(buffer)
        }
      }
      val after = Files.readAttributes(file, classOf[java.nio.file.attribute.BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      require(before.fileKey == after.fileKey && before.size == after.size && before.lastModifiedTime == after.lastModifiedTime)
    }
    require(!Files.isSymbolicLink(path))
    if (Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)) Using.resource(Files.walk(canonical)) { stream =>
      val entries = stream.iterator.asScala.toVector.sortBy(p => canonical.relativize(p).toString)
      require(entries.size <= 100000 && !entries.exists(Files.isSymbolicLink(_)))
      entries.filter(p => Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).foreach { file =>
        digest.update((canonical.relativize(file).toString + "\u0000").getBytes(UTF_8)); _read_(file)
      }
    } else _read_(canonical)
    SbtCompilerFileIdentity(canonical.toString, digest.digest().iterator.map(b => f"${b & 255}%02x").mkString)
  }

  def assess(target: SbtTarget, operation: SbtOperation, execution: ResolvedProcessExecution,
    process: ProcessExecutionResult): SbtCompilerEvidence = {
    val metadata = execution.definition._sbt_metadata.get
    val context = metadata.compilerCapture
    val base = SbtCompilerEvidence(SbtCompilerEvidenceDisposition.Missing, "compiler-input-capture-missing",
      target.workspaceId.print, context.map(_.root.toString).getOrElse(""), context.flatMap(_.snapshot).getOrElse(""),
      context.map(_.invocation).getOrElse(""), operation, Vector.empty, Vector.empty, processDigest(process))
    if (context.isEmpty) base else try {
      val current = context.get
      if (Vector(process.stdout, process.stderr).exists(c => c.truncated || c.byteCount != c.content.size.toLong))
        base.copy(disposition = SbtCompilerEvidenceDisposition.Invalid, reason = "incomplete-process-capture")
      else {
        val records = recordsFor(base, process)
        val inputs = records.filter(_.hcursor.get[String]("kind").toOption.contains("inputs"))
          .map(x => SbtCompilerEvidence.readConfiguration(x.hcursor.downField("value").focus.get))
        val errors = records.filter(_.hcursor.get[String]("kind").toOption.contains("error"))
          .map(x => SbtCompilerEvidence.readDiagnostic(x.hcursor.downField("value").focus.get))
        val unavailable = records.filter(_.hcursor.get[String]("kind").toOption.contains("unavailable"))
        val stages = unavailable.flatMap { record =>
          val value = record.hcursor.downField("value").focus.get
          if (value.isNull) None else {
            val stage = value.hcursor.get[String]("stage").toOption.get
            require(Set("scala-version", "sources", "classpath", "configuration", "diagnostic-source").contains(stage) &&
              value.hcursor.get[String]("reason").toOption.contains("capture-unavailable"))
            Some(stage)
          }
        }.distinct
        require(records.size == inputs.size + errors.size + records.count(_.hcursor.get[String]("kind").toOption.contains("unavailable")))
        require(inputs.map(_.identity).distinct.size == inputs.size)
        require(errors.forall(d => inputs.exists(c => c.identity == d.configuration && c.sources.contains(d.source))))
        val observed = base.copy(configurations = inputs, diagnostics = errors)
        val snapshot = observationDigestC(metadata.binding, current.invocation).toOption
        if (current.snapshot.isEmpty || unavailable.nonEmpty) observed.copy(reason =
          "compiler-input-capture-unavailable" + (if (stages.size == 1) "-" + stages.head else ""))
        else if (!_complete_event_groups(inputs, errors))
          observed.copy(disposition = SbtCompilerEvidenceDisposition.Invalid, reason = "incomplete-compiler-event-group")
        else if (!snapshot.contains(current.snapshot.get) || !metadata.binding.workingDirectoryC.toOption.contains(current.root))
          observed.copy(disposition = SbtCompilerEvidenceDisposition.Stale, reason = "workspace-inputs-changed")
        else if (inputs.isEmpty || errors.isEmpty) observed
        else if (!process.termination.isInstanceOf[ProcessExecutionTermination.Exited] ||
          process.termination == ProcessExecutionTermination.Exited(0))
          observed.copy(disposition = SbtCompilerEvidenceDisposition.Invalid, reason = "compiler-error-without-failed-exit")
        else if (!inputs.forall(c => Path.of(java.net.URI.create(c.buildUri)).toRealPath().startsWith(current.root) &&
          Path.of(c.moduleRoot).startsWith(current.root) && c.sources.forall(s => Path.of(s.path).startsWith(current.root))))
          observed.copy(disposition = SbtCompilerEvidenceDisposition.Invalid, reason = "compiler-input-outside-workspace")
        else if (!inputs.forall(configurationUnchanged))
          observed.copy(disposition = SbtCompilerEvidenceDisposition.Stale, reason = "compiler-input-identity-changed")
        else if (inputs.size != 1) observed.copy(disposition = SbtCompilerEvidenceDisposition.Ambiguous, reason = "multiple-failing-compiler-targets")
        else observed.copy(disposition = SbtCompilerEvidenceDisposition.Authoritative, reason = "same-invocation-zinc-inputs-and-reporter")
      }
    } catch { case NonFatal(_) => base.copy(disposition = SbtCompilerEvidenceDisposition.Invalid, reason = "invalid-compiler-input-evidence") }
  }

  private[cncf] def bindingToken(workspace: String, root: String, candidate: String,
    invocation: String, operation: SbtOperation): String = java.util.Base64.getUrlEncoder.withoutPadding
    .encodeToString(Vector(workspace, root, candidate, invocation, operation.toString).mkString("\u0000").getBytes(UTF_8))

  // Inputs are emitted inside an error callback; every emitted group must finish.
  private def _complete_event_groups(inputs: Vector[SbtCompilerConfiguration], errors: Vector[SbtCompilerDiagnostic]): Boolean =
    inputs.map(_.identity).distinct.size == inputs.size &&
      errors.forall(d => inputs.exists(c => c.identity == d.configuration && c.sources.contains(d.source))) &&
      inputs.forall(c => errors.exists(_.configuration == c.identity))

  private[cncf] def verifyRetainedEvents(evidence: SbtCompilerEvidence, process: ProcessExecutionResult): Boolean = try {
    val records = recordsFor(evidence, process)
    val inputs = records.filter(_.hcursor.get[String]("kind").toOption.contains("inputs"))
      .map(x => SbtCompilerEvidence.readConfiguration(x.hcursor.downField("value").focus.get))
    val errors = records.filter(_.hcursor.get[String]("kind").toOption.contains("error"))
      .map(x => SbtCompilerEvidence.readDiagnostic(x.hcursor.downField("value").focus.get))
    inputs == evidence.configurations && errors == evidence.diagnostics &&
      _complete_event_groups(inputs, errors) &&
      records.size == inputs.size + errors.size &&
      process.termination != ProcessExecutionTermination.Exited(0) &&
      process.termination.isInstanceOf[ProcessExecutionTermination.Exited] &&
      evidence.configurations.forall(c => Path.of(java.net.URI.create(c.buildUri)).startsWith(Path.of(evidence.workspaceRoot)) &&
        Path.of(c.moduleRoot).startsWith(Path.of(evidence.workspaceRoot)) &&
        c.sources.forall(s => Path.of(s.path).startsWith(Path.of(evidence.workspaceRoot)))) &&
      evidence.reason == "same-invocation-zinc-inputs-and-reporter"
  } catch { case NonFatal(_) => false }

  private[cncf] def recordsFor(evidence: SbtCompilerEvidence, process: ProcessExecutionResult): Vector[Json] = {
    require(Vector(process.stdout, process.stderr).forall(c => !c.truncated && c.byteCount == c.content.size.toLong))
    def _text_(capture: ProcessExecutionCapture): String = UTF_8.newDecoder()
      .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
      .decode(java.nio.ByteBuffer.wrap(capture.content.toArray)).toString
    require(!_text_(process.stderr).contains(_prefix))
    _text_(process.stdout).linesIterator.filter(_.contains(_prefix)).map { line =>
      require(line.startsWith(_prefix + evidence.invocationId + " "))
      val token = line.stripPrefix(_prefix + evidence.invocationId + " ")
      val bytes = java.util.Base64.getUrlDecoder.decode(token)
      require(java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(bytes) == token)
      val record = _parser.parse(UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString).toOption.get
      require(record.hcursor.get[String]("binding").toOption.contains(bindingToken(evidence.workspaceId,
        evidence.workspaceRoot, evidence.candidateDigest, evidence.invocationId, evidence.operation)))
      record
    }.toVector
  }

  private def _command(capture: SbtCompilerCaptureContext, metadata: SbtProgramMetadata): Vector[String] = {
    val commandname = "cncfCaptureCompilerInputs"
    // This text is runtime-owned; no caller path, option, diagnostic or code is interpolated.
    // `set every` relocates the RHS to Global and cannot preserve scoped original Inputs.
    val transform = """extracted.structure.allProjectRefs.map { ref =>
        val module = extracted.get(ref / @@CONFIG@@ / baseDirectory).getCanonicalPath
        (ref / @@CONFIG@@ / compile / compileInputs) ~= { x =>
      val id = java.util.UUID.randomUUID().toString
      def q(s: String): String = "\"" + s.flatMap { case '"' => "\\\""; case '\\' => "\\\\"; case c if c < ' ' => "\\u%04x".format(c.toInt); case c => c.toString } + "\""
      def obj(xs: (String, String)*): String = xs.map { case (k, v) => q(k) + ":" + v }.mkString("{", ",", "}")
      def arr(xs: Seq[String]): String = xs.mkString("[", ",", "]")
      def emit(kind: String, value: String): Unit = System.out.synchronized { System.out.println("@@PREFIX@@@@INVOCATION@@ " + java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(obj("kind" -> q(kind), "value" -> value, "binding" -> q("@@BINDING@@")).getBytes("UTF-8"))) }
      def _unavailable_(stage: String): Unit = emit("unavailable", obj("stage" -> q(stage), "reason" -> q("capture-unavailable")))
      def path(v: xsbti.VirtualFile): java.nio.file.Path = if (x.options.converter.isPresent) x.options.converter.get.toPath(v) else java.nio.file.Paths.get(v.id)
      def _canonical_(p: java.nio.file.Path): java.nio.file.Path = {
        var parent = p.toAbsolutePath.normalize
        var suffix = Vector.empty[String]
        while (java.nio.file.Files.notExists(parent, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { suffix = parent.getFileName.toString +: suffix; parent = parent.getParent; require(parent != null) }
        require(java.nio.file.Files.exists(parent, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !java.nio.file.Files.isSymbolicLink(parent))
        val physical = parent.toRealPath()
        require(suffix.isEmpty || java.nio.file.Files.isDirectory(physical, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        val result = suffix.foldLeft(physical)((base, name) => base.resolve(name))
        require(suffix.isEmpty || java.nio.file.Files.notExists(result, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        result
      }
      def file(p: java.nio.file.Path, missing: Boolean = false): String = {
        val root = _canonical_(p)
        if (missing && java.nio.file.Files.notExists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) obj("path" -> q(root.toString), "sha256" -> q("@@ABSENT@@"))
        else {
        val d = java.security.MessageDigest.getInstance("SHA-256")
        var count = 0L
        def read(f: java.nio.file.Path): Unit = {
          require(java.nio.file.Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS))
          val before = java.nio.file.Files.readAttributes(f, classOf[java.nio.file.attribute.BasicFileAttributes], java.nio.file.LinkOption.NOFOLLOW_LINKS)
          val in = java.nio.file.Files.newInputStream(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)
          try { val b = new Array[Byte](8192); var n = in.read(b); while (n >= 0) { count += n; require(count <= 536870912L); d.update(b, 0, n); n = in.read(b) } } finally in.close()
          val after = java.nio.file.Files.readAttributes(f, classOf[java.nio.file.attribute.BasicFileAttributes], java.nio.file.LinkOption.NOFOLLOW_LINKS)
          require(before.fileKey == after.fileKey && before.size == after.size && before.lastModifiedTime == after.lastModifiedTime)
        }
        if (java.nio.file.Files.isDirectory(root)) {
          val walk = java.nio.file.Files.walk(root)
          try { import scala.collection.JavaConverters._; val entries = walk.iterator.asScala.toVector.sortBy(f => root.relativize(f).toString); require(entries.size <= 100000 && !entries.exists(java.nio.file.Files.isSymbolicLink(_))); entries.filter(f => java.nio.file.Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)).foreach { f => d.update((root.relativize(f).toString + 0.toChar.toString).getBytes("UTF-8")); read(f) } } finally walk.close()
        } else read(root)
        obj("path" -> q(root.toString), "sha256" -> q(d.digest.map(b => "%02x".format(b & 255)).mkString))
        }
      }
      var stage = "scala-version"
      val snapshot = try {
        val version = x.compilers.scalac.scalaInstance.actualVersion
        stage = "sources"
        val src = x.options.sources.toVector.map(v => file(path(v)))
        stage = "classpath"
        val cp = x.options.classpath.toVector.map(v => file(path(v), true))
        stage = "configuration"
        Some(obj("identity" -> q(id), "buildUri" -> q(ref.build.toString), "projectId" -> q(ref.project), "moduleRoot" -> q(module), "sourceSet" -> q("@@SOURCESET@@"), "scalaVersion" -> q(version), "scalacOptions" -> arr(x.options.scalacOptions.toVector.map(q)), "classpath" -> arr(cp), "sources" -> arr(src), "classesDirectory" -> q(_canonical_(x.options.classesDirectory).toString)))
      } catch { case scala.util.control.NonFatal(_) => None }
        val previous = x.setup.reporter
        val reporter = new xsbti.Reporter {
          private var _inputs_emitted = false
          def reset(): Unit = previous.reset()
          def hasErrors(): Boolean = previous.hasErrors()
          def hasWarnings(): Boolean = previous.hasWarnings()
          def printSummary(): Unit = previous.printSummary()
          def problems(): Array[xsbti.Problem] = previous.problems()
          def comment(p: xsbti.Position, message: String): Unit = previous.comment(p, message)
          def log(p: xsbti.Problem): Unit = {
            try { this.synchronized { if (p.severity == xsbti.Severity.Error) { snapshot match {
              case Some(inputs) =>
              if (!_inputs_emitted) { emit("inputs", inputs); _inputs_emitted = true }
              val pos = p.position
              val source = if (pos.sourceFile.isPresent) pos.sourceFile.get.toPath else java.nio.file.Paths.get(pos.sourcePath.get)
              emit("error", obj("configuration" -> q(id), "source" -> file(source), "line" -> (if (pos.line.isPresent) pos.line.get.toString else "null"), "message" -> q(p.message)))
              case None => _unavailable_(stage)
            } } } } catch { case scala.util.control.NonFatal(_) => _unavailable_("diagnostic-source") }
            previous.log(p)
          }
        }
        x.withSetup(x.setup.withReporter(reporter))
        }
      }"""
    // appendWithSession does not retain these transient settings in session.mergeSettings.
    // Install both scopes together and do not reapply settings before the final task.
    val settings = Vector("Compile", "Test").map { configuration =>
      transform.replace("@@CONFIG@@", configuration)
        .replace("@@SOURCESET@@", if (configuration == "Compile") "main" else "test")
    }.mkString(" ++ ")
    val registration = """set Global / commands += Command.command("@@COMMAND@@") { state =>
      val extracted = Project.extract(state)
      val settings = @@SETTINGS@@
      extracted.appendWithSession(settings, state)
    }""".replace("@@SETTINGS@@", settings).replace("@@PREFIX@@", _prefix)
      .replace("@@COMMAND@@", commandname)
      .replace("@@ABSENT@@", absentClasspathSha256)
      .replace("@@INVOCATION@@", capture.invocation)
      .replace("@@BINDING@@", bindingToken(metadata.binding.workspaceId.print, capture.root.toString,
        capture.snapshot.getOrElse(""), capture.invocation, metadata.operation))
    Vector(registration, commandname)
  }
}
