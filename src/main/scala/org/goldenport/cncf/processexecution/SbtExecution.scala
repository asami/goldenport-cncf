package org.goldenport.cncf.processexecution

import java.nio.file.{Files, LinkOption, Path}
import scala.util.control.NonFatal
import io.circe.{Json, JsonObject}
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
 * @version Dec. 21, 2026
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

/** The start boundary determines how a refusal can be used by a caller holding a durable execution ID. */
enum SbtDurableExecutionAttempt {
  case PreLaunchRejected(conclusion: Conclusion)
  case Observed(state: ProcessCompletionState)
  case Uncertain(executionId: ProcessExecutionId, conclusion: Conclusion)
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

  def outcome: SbtExecutionOutcome =
    SbtExecutionResult.classifyOutcome(target, operation, processResult.termination, admissionTestReport,
      testSelection, validationMode, discovery, batch)

  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.Build, target.workspaceId)
}

object SbtExecutionResult {
  private[processexecution] def classifyOutcome(
    target: SbtTarget,
    operation: SbtOperation,
    termination: ProcessExecutionTermination,
    admissionReport: => Option[SbtAdmissionTestReport],
    testSelection: Option[SbtTestSelectionResult],
    validationMode: Option[SbtValidationMode.Result],
    discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]]
  ): SbtExecutionOutcome = termination match {
    case ProcessExecutionTermination.NotStarted => SbtExecutionOutcome.NotExecuted
    case ProcessExecutionTermination.Exited(0) if target.testScope == SbtTestScope.Admission =>
      val report = admissionReport.getOrElse(throw new IllegalArgumentException("Missing SBT ADMISSION report"))
      report.disposition match {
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
    case ProcessExecutionTermination.Exited(0) if target.validationMode.exists { expected =>
          !validationMode.exists {
            case SbtValidationMode.Result.Observed(value) => value.mode == expected &&
              target.validationProvider.forall(_ == value.provider)
            case _ => false
          }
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
    case other => SbtExecutionOutcome.Incomplete(other)
  }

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
  compilerCapture: Option[SbtCompilerCaptureContext] = None,
  compilerResourceAudit: Option[SbtCompilerResourceAuditContext] = None,
  serialWrapper: Option[Path] = None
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
  lintenabled: Boolean,
  serialwrapper: Option[Path]
) {
  def bindC(binding: WorkspaceBinding): Consequence[ProcessProgramDefinition] =
    if (binding == null) WorkspaceBinding.unavailableC
    else binding.workingDirectoryC.map(_ => ProcessProgramDefinition.bindPrepared(definition,
      sbt = Some(SbtProgramMetadata(binding, operation, testclasses,
        validationMode = validationmode, discovery = discovery, discoveredTests = discoveredtests,
        lintEnabled = lintenabled, serialWrapper = serialwrapper))))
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
    discoveredTests: Boolean, lintEnabled: Boolean = false, serialWrapper: Option[Path] = None,
    hostJavaHome: Option[Path] = None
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
      wrapper <- _serial_wrapper_c(serialWrapper, executable)
      basearguments = Vector("--batch") ++ hostJavaHome.toVector.flatMap(home => Vector("-java-home", home.toString)) ++ Vector(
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
    } yield PreparedSbtProgram(definition, operation, testClasses, validationMode, discovery, discoveredTests, lintEnabled, wrapper)

  private def _serial_wrapper_c(wrapper: Option[Path], sbt: Path): Consequence[Option[Path]] =
    wrapper match {
      case None => Consequence.success(None)
      case Some(path) if path != null && path.isAbsolute && path == path.normalize() =>
        try {
          val executable = path.toRealPath()
          if (executable != sbt && Files.isRegularFile(executable) && Files.isExecutable(executable))
            Consequence.success(Some(executable))
          else Consequence.configurationInvalid("SBT serial wrapper must be a distinct available executable")
        } catch {
          case NonFatal(_) => Consequence.configurationInvalid("SBT serial wrapper executable is unavailable")
        }
      case _ => Consequence.configurationInvalid("SBT serial wrapper requires an absolute normalized path")
    }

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
    boundC(context, target, operation).flatMap(prepareC(context, target, operation, _))

  def boundC(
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
    } yield execution

  def prepareC(context: ExecutionContext, target: SbtTarget, operation: SbtOperation,
    execution: ResolvedProcessExecution): Consequence[ResolvedProcessExecution] =
    for {
      workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
        Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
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

/** Resolved sbt output directories and protected inputs reported for the admitted workspace.
 * Retained JSON decoding checks consistency with the supplied process capture. Direct Scala tools
 * independently check the reported scope against the provisioned BSP before relying on it.
 */
final case class SbtCompilerOutputScope(preparationDigest: String, outputDirectories: Vector[String],
  protectedDirectories: Vector[String], preparationObservation: String)

final case class SbtCompilerEvidence(disposition: SbtCompilerEvidenceDisposition, reason: String,
  workspaceId: String, workspaceRoot: String, candidateDigest: String, invocationId: String,
  operation: SbtOperation, configurations: Vector[SbtCompilerConfiguration], diagnostics: Vector[SbtCompilerDiagnostic],
  processDigest: String, outputScope: Option[SbtCompilerOutputScope] = None) {
  def this(disposition: SbtCompilerEvidenceDisposition, reason: String, workspaceId: String, workspaceRoot: String,
    candidateDigest: String, invocationId: String, operation: SbtOperation,
    configurations: Vector[SbtCompilerConfiguration], diagnostics: Vector[SbtCompilerDiagnostic], processDigest: String) =
    this(disposition, reason, workspaceId, workspaceRoot, candidateDigest, invocationId, operation, configurations,
      diagnostics, processDigest, None)

  def copy(disposition: SbtCompilerEvidenceDisposition, reason: String, workspaceId: String, workspaceRoot: String,
    candidateDigest: String, invocationId: String, operation: SbtOperation,
    configurations: Vector[SbtCompilerConfiguration], diagnostics: Vector[SbtCompilerDiagnostic],
    processDigest: String): SbtCompilerEvidence =
    new SbtCompilerEvidence(disposition, reason, workspaceId, workspaceRoot, candidateDigest, invocationId,
      operation, configurations, diagnostics, processDigest, outputScope)
}

/** Explicit retained representation. Historical absence means missing evidence, never agreement. */
object SbtCompilerEvidence {
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _schema_prefix = "cncf.sbt-compiler-evidence.v"
  private val _scoped_schema_v8 = _schema_prefix + "8"
  private val _scoped_schema_v10 = _schema_prefix + "10"

  def apply(disposition: SbtCompilerEvidenceDisposition, reason: String, workspaceId: String, workspaceRoot: String,
    candidateDigest: String, invocationId: String, operation: SbtOperation, configurations: Vector[SbtCompilerConfiguration],
    diagnostics: Vector[SbtCompilerDiagnostic], processDigest: String): SbtCompilerEvidence =
    new SbtCompilerEvidence(disposition, reason, workspaceId, workspaceRoot, candidateDigest, invocationId,
      operation, configurations, diagnostics, processDigest, None)

  private def _version_(invocation: String): Option[Int] =
    (2 to 8).find(version => invocation.startsWith(s"scope-v$version:"))

  private def _schema_(invocation: String): String = _schema_prefix +
    _version_(invocation).map(version => if (version == 8) 9 else version).getOrElse(1)

  private def _scoped_schema_(invocation: String): String =
    if (SbtCompilerCapture.historicalBsp(invocation)) _scoped_schema_v8 else _scoped_schema_v10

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

  private def _scope_json_(scope: SbtCompilerOutputScope): Json = Json.obj(
    "preparationDigest" -> Json.fromString(scope.preparationDigest),
    "outputDirectories" -> Json.arr(scope.outputDirectories.map(Json.fromString)*),
    "protectedDirectories" -> Json.arr(scope.protectedDirectories.map(Json.fromString)*),
    "preparationObservation" -> Json.fromString(scope.preparationObservation))

  def encode(evidence: SbtCompilerEvidence): String = Json.obj(
    "schema" -> Json.fromString(if (evidence.outputScope.nonEmpty) _scoped_schema_(evidence.invocationId) else _schema_(evidence.invocationId)),
    "disposition" -> Json.fromString(evidence.disposition.toString),
    "reason" -> Json.fromString(evidence.reason), "workspaceId" -> Json.fromString(evidence.workspaceId),
    "workspaceRoot" -> Json.fromString(evidence.workspaceRoot), "candidateDigest" -> Json.fromString(evidence.candidateDigest),
    "invocationId" -> Json.fromString(evidence.invocationId), "operation" -> Json.fromString(evidence.operation.toString),
    "configurations" -> Json.arr(evidence.configurations.map(configurationJson)*),
    "diagnostics" -> Json.arr(evidence.diagnostics.map(diagnosticJson)*),
    "processDigest" -> Json.fromString(evidence.processDigest))
    .mapObject(obj => evidence.outputScope.fold(obj)(scope => obj.add("outputScope", _scope_json_(scope)))).noSpaces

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
    _ <- if (root.toString == evidence.workspaceRoot) Consequence.unit
      else Consequence.stateConflict("Compiler evidence workspace or candidate inputs changed")
    digest <- if (!evidence.candidateDigest.matches("[0-9a-f]{64}"))
      Consequence.stateConflict("Compiler evidence has an unknown workspace observation")
    else evidence.outputScope match {
      case Some(scope) => ScalaToolWorkspaceSnapshot.outputObservationC(binding, scope,
        SbtCompilerCapture.historicalBsp(evidence.invocationId)).map(_.digest)
      case None if SbtCompilerCapture.strictBsp(evidence) =>
        ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(binding).map(_.digest)
      case None => SbtCompilerCapture.observationDigestC(binding, evidence.invocationId)
    }
    _ <- if (digest == evidence.candidateDigest)
      Consequence.unit else Consequence.stateConflict("Compiler evidence workspace or candidate inputs changed")
    _ <- Consequence(evidence.configurations.forall(SbtCompilerCapture.configurationUnchanged)).flatMap(valid =>
        if (valid) Consequence.unit else Consequence.stateConflict("Compiler evidence source or classpath changed"))
  } yield ()

  /** As-of consistency check against the supplied process capture. Callers retain process provenance separately. */
  def decodeRetainedC(json: String, process: ProcessExecutionResult): Consequence[SbtCompilerEvidence] = try {
    decodeSealedC(json).flatMap { evidence =>
      if (evidence.processDigest == SbtCompilerCapture.processDigest(process) &&
        (evidence.disposition != SbtCompilerEvidenceDisposition.Authoritative ||
          SbtCompilerCapture.verifyRetainedEvents(evidence, process))) Consequence.success(evidence)
      else Consequence.argumentFormatError("compilerEvidence", "complete matching retained process evidence", "invalid")
    }
  } catch { case NonFatal(_) => Consequence.argumentFormatError("compilerEvidence", "complete matching retained process evidence", "invalid") }

  // Internal decoding of the interpretation already tied to the sealed process files.
  private[processexecution] def decodeSealedC(json: String): Consequence[SbtCompilerEvidence] = try {
    require(json.length <= 16 * 1024 * 1024)
    val value = _parser.parse(json).toOption.get
    def _text_(key: String): String = value.hcursor.get[String](key).toOption.get
    val schema = _text_("schema")
    val scopeValue = value.hcursor.downField("outputScope").focus
    require(scopeValue.nonEmpty == Set(_scoped_schema_v8, _scoped_schema_v10).contains(schema))
    val scope = scopeValue.map { value =>
      val c = value.hcursor
      SbtCompilerOutputScope(c.get[String]("preparationDigest").toOption.get,
        c.get[Vector[String]]("outputDirectories").toOption.get,
        c.get[Vector[String]]("protectedDirectories").toOption.get,
        c.get[String]("preparationObservation").toOption.get)
    }
    val evidence = SbtCompilerEvidence(SbtCompilerEvidenceDisposition.valueOf(_text_("disposition")), _text_("reason"),
      _text_("workspaceId"), _text_("workspaceRoot"), _text_("candidateDigest"), _text_("invocationId"),
      SbtOperation.valueOf(_text_("operation")),
      value.hcursor.get[Vector[Json]]("configurations").toOption.get.map(readConfiguration),
      value.hcursor.get[Vector[Json]]("diagnostics").toOption.get.map(readDiagnostic), _text_("processDigest"), scope)
    val disposition = evidence.disposition
    val invocation = evidence.invocationId
    require(_version_(invocation).forall(version => invocation.length > s"scope-v$version:".length))
    require(if (scope.nonEmpty) _version_(invocation).exists(_ >= 7) && schema == _scoped_schema_(invocation) &&
      disposition == SbtCompilerEvidenceDisposition.Authoritative
      else _schema_(invocation) == schema)
    require(evidence.operation == SbtOperation.Compile || evidence.operation == SbtOperation.TestCompile)
    require(evidence.disposition != SbtCompilerEvidenceDisposition.Authoritative ||
      (evidence.candidateDigest.matches("[0-9a-f]{64}") && evidence.invocationId.nonEmpty &&
        evidence.configurations.size == 1 && evidence.diagnostics.nonEmpty && evidence.diagnostics.forall(d =>
          d.configuration == evidence.configurations.head.identity && evidence.configurations.head.sources.contains(d.source))))
    Consequence.success(evidence)
  } catch { case NonFatal(_) => Consequence.argumentFormatError("compilerEvidence", "complete matching v1 through v10 retained evidence", "invalid") }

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
  observation: Option[ScalaToolScopedObservation]) {
  def snapshot: Option[String] = observation.map(_.digest)
}

private[cncf] final case class SbtCompilerResourceAuditContext(nonce: String, binding: String)

/** Read loaded resource and target settings with the existing admitted SBT program. */
private[cncf] object SbtCompilerResourceAudit {
  private val _command_name = "cncfAuditCompilerResources"
  private val _prefix = "CNCF-COMPILER-RESOURCES-V1 "
  private val _maximum_projects = 256
  private val _maximum_resources = 16384
  private val _maximum_path = 4096
  private val _maximum_payload = 2 * 1024 * 1024
  private val _parser = JawnParser(allowDuplicateKeys = false)

  def prepareC(context: ExecutionContext, evidence: SbtCompilerEvidence): Consequence[ResolvedProcessExecution] = for {
    _ <- _eligible_c(evidence)
    workspace <- WorkspaceId.parseC(evidence.workspaceId)
    original <- SbtExecutionAdmission.resolveC(context, SbtTarget(workspace), evidence.operation)
    prepared <- prepareExecutionC(evidence, original)
  } yield prepared

  private[processexecution] def prepareExecutionC(evidence: SbtCompilerEvidence,
    execution: ResolvedProcessExecution): Consequence[ResolvedProcessExecution] = for {
    _ <- _eligible_c(evidence)
    original = execution.definition
    metadata <- original._sbt_metadata.filter(tag => tag.operation == evidence.operation &&
      tag.binding.workspaceId.print == evidence.workspaceId && tag.compilerCapture.isEmpty &&
      tag.compilerResourceAudit.isEmpty).map(Consequence.success).getOrElse(
      Consequence.stateConflict("Compiler resource audit requires the original admitted SBT operation and workspace"))
    root <- metadata.binding.workingDirectoryC
    _ <- if (root.toString == evidence.workspaceRoot) Consequence.unit
      else Consequence.stateConflict("Compiler resource audit workspace changed")
    commands = if (evidence.operation == SbtOperation.Compile) Vector("compile")
      else if (metadata.discovery.nonEmpty) SbtValidationDiscovery.tasks else Vector("Test / compile")
    _ <- if (original.fixedArguments.endsWith(commands)) Consequence.unit
      else Consequence.stateConflict("Compiler resource audit requires the fixed compiler command")
    audit = SbtCompilerResourceAuditContext(java.util.UUID.randomUUID().toString, _binding(evidence))
    arguments = original.fixedArguments.dropRight(commands.size) ++ Vector(_registration(audit), _command_name)
    definition <- ProcessProgramDefinition.fromSbtRuntimeC(original.capability, original.safeProgramIdentity,
      original._executable_location, arguments, original.maximumLimits, original._environment.values,
      metadata.copy(compilerResourceAudit = Some(audit)))
  } yield execution.copy(definition = definition)

  def readC(evidence: SbtCompilerEvidence, execution: ResolvedProcessExecution,
    result: ProcessExecutionResult): Consequence[Vector[String]] = try {
    val metadata = execution.definition._sbt_metadata.get
    val audit = metadata.compilerResourceAudit.get
    require(_eligible_c(evidence).isSuccess && metadata.operation == evidence.operation &&
      metadata.binding.workspaceId.print == evidence.workspaceId && audit.binding == _binding(evidence) &&
      execution.definition.fixedArguments.takeRight(2) == Vector(_registration(audit), _command_name))
    require(result.termination == ProcessExecutionTermination.Exited(0) &&
      result.safeProgramIdentity == execution.definition.safeProgramIdentity)
    require(Vector(result.stdout, result.stderr).forall(capture =>
      !capture.truncated && capture.byteCount == capture.content.size.toLong))
    val marker = _marker(audit)
    require(!_capture_text(result.stderr).contains(_prefix))
    val records = _capture_text(result.stdout).linesIterator.filter(_.contains(_prefix)).take(2).toVector
    require(records.size == 1 && records.head.startsWith(marker))
    val encoded = records.head.substring(marker.length)
    require(encoded.length <= (_maximum_payload + 2) / 3 * 4)
    val payload = java.util.Base64.getUrlDecoder.decode(encoded)
    require(payload.length <= _maximum_payload && java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(payload) == encoded)
    val record = _parser.parse(_utf8(payload)).toOption.get
    require(record.asObject.exists(_.keys.toSet == Set("status", "targets", "resourceDirectories")))
    val cursor = record.hcursor
    val targets = _paths(record, "targets", _maximum_projects)
    val directories = _paths(record, "resourceDirectories", _maximum_resources)
    cursor.get[String]("status").toOption.get match {
      case "unprotected" if targets.isEmpty && directories.isEmpty =>
        Consequence.stateConflict("compiler-output-sbt-settings-unavailable")
      case "accepted" if targets.nonEmpty =>
        val root = Path.of(evidence.workspaceRoot)
        val claimed = evidence.outputScope.get.outputDirectories
        if ((claimed.nonEmpty || !SbtCompilerCapture.historicalBsp(evidence.invocationId)) &&
          claimed.forall(WorkspaceRelativePath.parseC(_).isSuccess) &&
          claimed.map(root.resolve(_).toString).forall(targets.contains)) Consequence.success(directories)
        else Consequence.stateConflict("compiler-output-sbt-target-mismatch")
      case _ => Consequence.stateConflict("Compiler resource audit returned an invalid settings result")
    }
  } catch { case NonFatal(_) =>
    Consequence.stateConflict("Compiler resource audit did not yield a complete result from the admitted SBT query")
  }

  private def _eligible_c(evidence: SbtCompilerEvidence): Consequence[Unit] =
    if (evidence != null && evidence.disposition == SbtCompilerEvidenceDisposition.Authoritative &&
      evidence.outputScope.nonEmpty && Set(SbtOperation.Compile, SbtOperation.TestCompile).contains(evidence.operation))
      Consequence.unit
    else Consequence.stateConflict("Compiler resource audit requires scoped compiler evidence")

  private def _paths(record: Json, field: String, maximum: Int): Vector[String] = {
    val paths = record.hcursor.get[Vector[String]](field).toOption.get
    require(paths.size <= maximum && paths == paths.distinct.sorted && paths.forall { value =>
      val path = Path.of(value)
      value.length <= _maximum_path && !value.exists(_.isControl) && path.isAbsolute &&
        path.normalize.toString == value
    })
    paths
  }

  private def _binding(evidence: SbtCompilerEvidence): String =
    SbtCompilerCapture.bindingToken(evidence.workspaceId, evidence.workspaceRoot,
      evidence.candidateDigest, evidence.invocationId, evidence.operation)

  private def _marker(audit: SbtCompilerResourceAuditContext): String =
    s"${_prefix}${audit.nonce} ${audit.binding} "

  private def _capture_text(capture: ProcessExecutionCapture): String =
    _utf8(capture.content.toArray)

  private def _utf8(bytes: Array[Byte]): String =
    UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
      .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
      .decode(java.nio.ByteBuffer.wrap(bytes)).toString

  private def _registration(audit: SbtCompilerResourceAuditContext): String = {
    """set Global / commands += Command.command("@@COMMAND@@") { state =>
      def _quote_(value: String): String = "\"" + value.flatMap {
        case '"' => "\\\""
        case '\\' => "\\\\"
        case c => c.toString
      } + "\""
      def _array_(values: Seq[String]): String = values.distinct.sorted.map(_quote_).mkString("[", ",", "]")
      def _emit_(status: String, targets: Seq[String], directories: Seq[String]): Unit = {
        val payload = ("{\"status\":" + _quote_(status) + ",\"targets\":" + _array_(targets) +
          ",\"resourceDirectories\":" + _array_(directories) + "}").getBytes("UTF-8")
        require(payload.length <= @@PAYLOAD@@)
        System.out.println("@@MARKER@@" + java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(payload))
      }
      def _check_(condition: Boolean, label: String): Unit =
        if (!condition) throw new IllegalArgumentException(label)
      try {
        val extracted = Project.extract(state)
        val refs = extracted.structure.allProjectRefs
        _check_(refs.nonEmpty && refs.size <= @@PROJECTS@@, "project-refs")
        def _path_(file: java.io.File): String = {
          val path = file.toPath.toAbsolutePath.normalize.toString
          _check_(path.length <= @@PATH@@ && !path.exists(_.isControl), "path")
          path
        }
        val targets = refs.map(ref => _path_(extracted.get(ref / target)))
        val directories = Vector.newBuilder[String]
        var count = 0
        for (ref <- refs; configuration <- Seq(Compile, Test)) {
          val resolved = (@@RESOURCE_DIRECTORIES@@).distinct
          count += resolved.size
          _check_(count <= @@RESOURCES@@, "resource-directories")
          directories ++= resolved.map(_path_)
        }
        _emit_("accepted", targets, directories.result())
      } catch {
        case scala.util.control.NonFatal(_) =>
          System.err.println("CNCF compiler resource audit could not verify loaded settings")
          _emit_("unprotected", Nil, Nil)
      }
      state
    }""".replace("@@COMMAND@@", _command_name)
      .replace("@@RESOURCE_DIRECTORIES@@", SbtCompilerCapture.resourceDirectorySettings("configuration"))
      .replace("@@PROJECTS@@", _maximum_projects.toString)
      .replace("@@RESOURCES@@", _maximum_resources.toString)
      .replace("@@PATH@@", _maximum_path.toString)
      .replace("@@PAYLOAD@@", _maximum_payload.toString)
      .replace("@@MARKER@@", _marker(audit))
  }
}

/** Fixed session settings, without a plugin, subsequent query or tracked build edit. */
private[cncf] object SbtCompilerCapture {
  private[processexecution] def resourceDirectorySettings(configuration: String): String =
    Vector("unmanagedResourceDirectories", "managedResourceDirectories", "resourceDirectories")
      .map(key => s"extracted.getOpt(ref / $configuration / $key).getOrElse(Nil)")
      .appended(s"extracted.getOpt(ref / $configuration / resourceManaged).toSeq")
      .mkString(" ++ ")

  private val _prefix = "CNCF-COMPILER-V1 "
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _maximum_layout_modules = 256
  private val _maximum_layout_directories = 512
  private val _maximum_layout_path = 4096
  private val _maximum_layout_bytes = 512 * 1024
  private val _maximum_relative_path = 512
  private val _maximum_baseline_bytes = 8 * 1024 * 1024
  val absentClasspathSha256: String = ScalaToolWorkspaceSnapshot.sha256(
    "cncf.sbt-compiler-classpath-absent.v1\u0000".getBytes(UTF_8).toVector)
  private val _empty_sha256 = ScalaToolWorkspaceSnapshot.sha256(Vector.empty)

  private final case class LayoutModule(build: String, project: String, base: Path, target: Path,
    protectedDirectories: Vector[Path])

  private def _layout_(records: Vector[Json]): Option[Vector[LayoutModule]] = {
    val layouts = records.filter(_.hcursor.get[String]("kind").toOption.contains("layout"))
    require(layouts.size <= 1 && layouts.headOption.forall(records.head == _))
    layouts.headOption.map { event =>
      require(event.noSpaces.getBytes(UTF_8).length <= _maximum_layout_bytes + 8192)
      val modules = event.hcursor.get[Vector[Json]]("value").toOption.get
      require(modules.nonEmpty && modules.size <= _maximum_layout_modules)
      val layout = modules.map { value =>
        val c = value.hcursor
        def _text_(key: String): String = {
          val text = c.get[String](key).toOption.get
          require(text.nonEmpty && text.length <= _maximum_layout_path && !text.exists(_.isControl))
          text
        }
        def _path_(text: String): Path = {
          require(text.nonEmpty && text.length <= _maximum_layout_path && !text.exists(_.isControl))
          val path = Path.of(text)
          require(path.isAbsolute && path.normalize.toString == text)
          path
        }
        val protectedDirectories = c.get[Vector[String]]("protectedDirectories").toOption.get
        require(protectedDirectories.size <= _maximum_layout_directories &&
          protectedDirectories.distinct == protectedDirectories)
        LayoutModule(_text_("build"), _text_("project"), _path_(_text_("base")), _path_(_text_("target")),
          protectedDirectories.map(_path_))
      }
      require(layout.map(m => (m.build, m.project)).distinct.size == layout.size)
      require(layout.map(_.protectedDirectories.size).sum <= _maximum_layout_directories)
      layout
    }
  }

  private def _layout_unavailable(records: Vector[Json], invocation: String, haslayout: Boolean): Option[Json] = {
    val markers = records.filter { record =>
      val cursor = record.hcursor
      cursor.get[String]("kind").toOption.contains("unavailable") &&
        cursor.downField("value").get[String]("stage").toOption.contains("output-layout")
    }
    require(markers.size <= 1)
    markers.headOption.map { marker =>
      val value = marker.hcursor.downField("value")
      require(requiresExactScopedDigest(invocation) && !haslayout && records.head == marker &&
        value.focus.flatMap(_.asObject).exists(_.keys.toSet == Set("stage", "reason")) &&
        value.get[String]("reason").toOption.contains("capture-unavailable"))
      marker
    }
  }

  private def _contains_(parent: String, child: String): Boolean = {
    def _key_(text: String): String =
      java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).toLowerCase(java.util.Locale.ROOT)
    val parentkey = _key_(parent)
    val childkey = _key_(child)
    childkey == parentkey || childkey.startsWith(parentkey + "/")
  }

  private def _matches_layout_(layout: Vector[LayoutModule], configurations: Vector[SbtCompilerConfiguration]): Boolean =
    configurations.forall(c => layout.exists(m => m.build == c.buildUri && m.project == c.projectId &&
      m.base == Path.of(c.moduleRoot)))

  private def _output_scope_(root: Path, layout: Vector[LayoutModule], baseline: ScalaToolScopedObservation,
    proof: String, physical: Boolean): Option[SbtCompilerOutputScope] = {
    require(root.isAbsolute && root.normalize == root)
    def _relative_(path: Path): String = {
      val value = path.subpath(root.getNameCount, path.getNameCount).iterator.asScala.mkString("/")
      require(value.length <= _maximum_relative_path && WorkspaceRelativePath.parseC(value).isSuccess)
      value
    }
    def _build_root_(module: LayoutModule): Option[Path] =
      Option(java.net.URI.create(module.build)).filter(_.getScheme == "file").map(Path.of(_))

    val candidates = layout.filter { module =>
      _build_root_(module).exists(build => build.startsWith(root) && module.base.startsWith(build)) &&
        module.target == module.base.resolve("target") && module.base.startsWith(root) &&
        !root.relativize(module.base).iterator.asScala.exists { component =>
          val name = component.toString.toLowerCase(java.util.Locale.ROOT)
          name == "src" || name == "resources" || name.startsWith(".")
        }
    }
    val directories = ScalaToolWorkspaceSnapshot.newCompilerOutputDirectories(baseline,
      candidates.map(module => _relative_(module.target)).distinct.sorted)
    val outputs = directories.map(root.resolve(_))
    val prospective = outputs ++ Option.when(!baseline.historicalBsp)(root.resolve(ScalaToolWorkspaceSnapshot.bspOutputDirectory))
    val protectedInputs = layout.flatMap(_.protectedDirectories).distinct.flatMap { input =>
      if (prospective.exists(output => _contains_(output.toString, input.toString))) Vector(input)
      else prospective.filter(output => _contains_(input.toString, output.toString))
    }.distinct
    if (directories.isEmpty && protectedInputs.isEmpty) None
    else {
      val relevantModules = candidates.filter(m => outputs.contains(m.target))
      if (physical) {
        val required = outputs ++ relevantModules.flatMap(module => _build_root_(module).toVector :+ module.base) ++ protectedInputs
        require(required.distinct.forall(path => canonicalPath(path) == path &&
          (Files.notExists(path, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))))
      }
      val protectedDirectories = protectedInputs.map(_relative_).distinct.sorted
      require(protectedDirectories.size <= _maximum_layout_directories)
      Some(SbtCompilerOutputScope(baseline.digest, directories, protectedDirectories, proof))
    }
  }

  /** Select the same observation for initial reconciliation and retained readback. */
  private[processexecution] def historicalBsp(invocation: String): Boolean = invocation.startsWith("scope-v7:")

  private val _authoritative_reason = "same-invocation-zinc-inputs-and-reporter"
  private val _strict_bsp_reason = _authoritative_reason + "-strict-bsp"

  private[processexecution] def strictBsp(evidence: SbtCompilerEvidence): Boolean =
    evidence.invocationId.startsWith("scope-v8:") && evidence.reason == _strict_bsp_reason

  private[processexecution] def requiresExactScopedDigest(invocation: String): Boolean =
    historicalBsp(invocation) || invocation.startsWith("scope-v8:")

  private[cncf] def observationDigestC(binding: WorkspaceBinding, invocation: String): Consequence[String] = {
    val versions = Vector("scope-v2:", "scope-v3:", "scope-v4:", "scope-v5:", "scope-v6:", "scope-v7:", "scope-v8:")
    versions.find(invocation.startsWith) match {
      case Some(prefix) if invocation.length == prefix.length =>
        Consequence.stateConflict("Compiler evidence has an unknown workspace observation")
      case Some("scope-v8:") => ScalaToolWorkspaceSnapshot.scopedObservationC(binding).map(_.digest)
      case Some("scope-v7:") => ScalaToolWorkspaceSnapshot.scopedObservationV7C(binding).map(_.digest)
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
          val observation = ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(metadata.binding).toOption
          val capture = SbtCompilerCaptureContext("scope-v8:" + java.util.UUID.randomUUID().toString, root, observation)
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
        val layout = _layout_(records)
        val layoutunavailable = _layout_unavailable(records, current.invocation, layout.nonEmpty)
        val inputs = records.filter(_.hcursor.get[String]("kind").toOption.contains("inputs"))
          .map(x => SbtCompilerEvidence.readConfiguration(x.hcursor.downField("value").focus.get))
        val errors = records.filter(_.hcursor.get[String]("kind").toOption.contains("error"))
          .map(x => SbtCompilerEvidence.readDiagnostic(x.hcursor.downField("value").focus.get))
        val unavailable = records.filter(record =>
          record.hcursor.get[String]("kind").toOption.contains("unavailable") && !layoutunavailable.contains(record))
        val stages = unavailable.flatMap { record =>
          val value = record.hcursor.downField("value").focus.get
          if (value.isNull) None else {
            val stage = value.hcursor.get[String]("stage").toOption.get
            require(Set("scala-version", "sources", "classpath", "configuration", "diagnostic-source").contains(stage) &&
              value.hcursor.get[String]("reason").toOption.contains("capture-unavailable"))
            Some(stage)
          }
        }.distinct
        require(records.size == inputs.size + errors.size + unavailable.size + layout.size + layoutunavailable.size)
        require(inputs.map(_.identity).distinct.size == inputs.size)
        require(errors.forall(d => inputs.exists(c => c.identity == d.configuration && c.sources.contains(d.source))))
        require(layout.forall(_matches_layout_(_, inputs)))
        val observed = base.copy(configurations = inputs, diagnostics = errors)
        val plannedScope = for {
          modules <- layout
          baseline <- current.observation
          candidate <- _output_scope_(current.root, modules, baseline, "", physical = true)
        } yield candidate
        val scope = for {
          candidate <- plannedScope
          baseline <- current.observation
          proof <- ScalaToolWorkspaceSnapshot.encodeOutputBaselineC(baseline).toOption
          if proof.getBytes(UTF_8).length <= _maximum_baseline_bytes
        } yield candidate.copy(preparationObservation = proof)
        val strictBsp = !historicalBsp(current.invocation) && layout.isEmpty
        val (before, after) = scope match {
          case Some(value) =>
            val preceding = current.observation.flatMap(x =>
              ScalaToolWorkspaceSnapshot.projectOutputScopeC(x, value).toOption.map(_.digest))
            val following = ScalaToolWorkspaceSnapshot.outputObservationC(metadata.binding, value,
              historicalBsp(current.invocation)).toOption.map(_.digest)
            (preceding, following)
          case None if strictBsp =>
            (current.snapshot, ScalaToolWorkspaceSnapshot.compilerPreparationObservationC(metadata.binding).toOption.map(_.digest))
          case None =>
            (current.observation.map(ScalaToolWorkspaceSnapshot.compilerUnscopedObservation).map(_.digest),
              observationDigestC(metadata.binding, current.invocation).toOption)
        }
        val observedroot = metadata.binding.workingDirectoryC.toOption
        if (current.snapshot.isEmpty || unavailable.nonEmpty) observed.copy(reason =
          "compiler-input-capture-unavailable" + (if (stages.size == 1) "-" + stages.head else ""))
        else if (!_complete_event_groups(inputs, errors))
          observed.copy(disposition = SbtCompilerEvidenceDisposition.Invalid, reason = "incomplete-compiler-event-group")
        else if (plannedScope.nonEmpty && scope.isEmpty)
          observed.copy(reason = "compiler-output-scope-receipt-limit")
        else if (before.isEmpty || after.isEmpty || observedroot.isEmpty)
          observed.copy(reason = if (scope.nonEmpty) "compiler-output-scope-unavailable"
            else "compiler-workspace-observation-unavailable")
        else if (before != after || !observedroot.contains(current.root))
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
        else {
          val authoritative = observed.copy(disposition = SbtCompilerEvidenceDisposition.Authoritative,
            reason = if (strictBsp) _strict_bsp_reason else _authoritative_reason,
            candidateDigest = before.get, outputScope = scope)
          if (scope.nonEmpty && SbtCompilerEvidence.encode(authoritative).length > 16 * 1024 * 1024)
            observed.copy(reason = "compiler-output-scope-receipt-limit")
          else authoritative
        }
      }
    } catch { case NonFatal(_) => base.copy(disposition = SbtCompilerEvidenceDisposition.Invalid, reason = "invalid-compiler-input-evidence") }
  }

  private[cncf] def bindingToken(workspace: String, root: String, candidate: String,
    invocation: String, operation: SbtOperation): String = java.util.Base64.getUrlEncoder.withoutPadding
    .encodeToString(Vector(workspace, root, candidate, invocation, operation.toString).mkString("\u0000").getBytes(UTF_8))

  private[cncf] def captureBindingToken(workspace: String, capture: SbtCompilerCaptureContext,
    operation: SbtOperation): String = {
    def token(digest: String): String = bindingToken(workspace, capture.root.toString, digest, capture.invocation, operation)
    val raw = token(capture.snapshot.getOrElse(""))
    if (!capture.invocation.startsWith("scope-v8:")) raw
    else {
      val projected = capture.observation.map(ScalaToolWorkspaceSnapshot.compilerUnscopedObservation).map(_.digest)
      raw + "." + token(projected.getOrElse(""))
    }
  }

  // Inputs are emitted inside an error callback; every emitted group must finish.
  private def _complete_event_groups(inputs: Vector[SbtCompilerConfiguration], errors: Vector[SbtCompilerDiagnostic]): Boolean =
    inputs.map(_.identity).distinct.size == inputs.size &&
      errors.forall(d => inputs.exists(c => c.identity == d.configuration && c.sources.contains(d.source))) &&
      inputs.forall(c => errors.exists(_.configuration == c.identity))

  private[cncf] def verifyRetainedEvents(evidence: SbtCompilerEvidence, process: ProcessExecutionResult): Boolean = try {
    val records = recordsFor(evidence, process)
    val layout = _layout_(records)
    val layoutunavailable = _layout_unavailable(records, evidence.invocationId, layout.nonEmpty)
    val inputs = records.filter(_.hcursor.get[String]("kind").toOption.contains("inputs"))
      .map(x => SbtCompilerEvidence.readConfiguration(x.hcursor.downField("value").focus.get))
    val errors = records.filter(_.hcursor.get[String]("kind").toOption.contains("error"))
      .map(x => SbtCompilerEvidence.readDiagnostic(x.hcursor.downField("value").focus.get))
    inputs == evidence.configurations && errors == evidence.diagnostics &&
      _complete_event_groups(inputs, errors) &&
      records.size == inputs.size + errors.size + layout.size + layoutunavailable.size &&
      layout.forall(_matches_layout_(_, inputs)) &&
      (historicalBsp(evidence.invocationId) || !evidence.invocationId.startsWith("scope-v8:") ||
        evidence.outputScope.nonEmpty || layout.forall { modules =>
          val bsp = Path.of(evidence.workspaceRoot).resolve(ScalaToolWorkspaceSnapshot.bspOutputDirectory).toString
          !modules.iterator.flatMap(_.protectedDirectories).exists { path =>
            _contains_(bsp, path.toString) || _contains_(path.toString, bsp)
          }
        }) &&
      evidence.outputScope.forall { scope =>
        val proof = scope.preparationObservation
        require(proof.getBytes(UTF_8).length <= _maximum_baseline_bytes)
        val root = Path.of(evidence.workspaceRoot)
        val baseline = ScalaToolWorkspaceSnapshot.decodeOutputBaselineC(proof, historicalBsp(evidence.invocationId)).toOption.get
        baseline.digest == scope.preparationDigest &&
          _output_scope_(root, layout.get, baseline, proof, physical = false).contains(scope) &&
          ScalaToolWorkspaceSnapshot.projectOutputScopeC(baseline, scope).toOption
            .exists(_.digest == evidence.candidateDigest)
      } &&
      process.termination != ProcessExecutionTermination.Exited(0) &&
      process.termination.isInstanceOf[ProcessExecutionTermination.Exited] &&
      evidence.configurations.forall(c => Path.of(java.net.URI.create(c.buildUri)).startsWith(Path.of(evidence.workspaceRoot)) &&
        Path.of(c.moduleRoot).startsWith(Path.of(evidence.workspaceRoot)) &&
        c.sources.forall(s => Path.of(s.path).startsWith(Path.of(evidence.workspaceRoot)))) &&
      (if (evidence.invocationId.startsWith("scope-v8:") && layout.isEmpty)
        evidence.reason == _strict_bsp_reason
      else evidence.reason == _authoritative_reason)
  } catch { case NonFatal(_) => false }

  private[cncf] def recordsFor(evidence: SbtCompilerEvidence, process: ProcessExecutionResult): Vector[Json] = {
    require(Vector(process.stdout, process.stderr).forall(c => !c.truncated && c.byteCount == c.content.size.toLong))
    def _text_(capture: ProcessExecutionCapture): String = UTF_8.newDecoder()
      .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
      .decode(java.nio.ByteBuffer.wrap(capture.content.toArray)).toString
    require(!_text_(process.stderr).contains(_prefix))
    val records = _text_(process.stdout).linesIterator.filter(_.contains(_prefix)).map { line =>
      require(line.startsWith(_prefix + evidence.invocationId + " "))
      val token = line.stripPrefix(_prefix + evidence.invocationId + " ")
      val bytes = java.util.Base64.getUrlDecoder.decode(token)
      require(java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(bytes) == token)
      val record = _parser.parse(UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString).toOption.get
      val preparation = evidence.outputScope.fold(evidence.candidateDigest)(_.preparationDigest)
      val expected = bindingToken(evidence.workspaceId, evidence.workspaceRoot, preparation, evidence.invocationId, evidence.operation)
      val actual = record.hcursor.get[String]("binding").toOption.get
      if (evidence.invocationId.startsWith("scope-v8:")) {
        val parts = actual.split("\\.", -1)
        require(parts.length == 2 && parts.forall(part => part.nonEmpty && part.matches("[A-Za-z0-9_-]+")))
        val projected = evidence.disposition == SbtCompilerEvidenceDisposition.Authoritative &&
          evidence.outputScope.isEmpty && !strictBsp(evidence)
        require(parts(if (projected) 1 else 0) == expected)
      } else require(actual == expected)
      record
    }.toVector
    require(records.map(_.hcursor.get[String]("binding").toOption.get).distinct.size <= 1)
    records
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
      def layoutQuote(s: String): String = "\"" + s.flatMap { case '"' => "\\\""; case '\\' => "\\\\"; case c if c < ' ' => "\\u%04x".format(c.toInt); case c => c.toString } + "\""
      def layoutObject(xs: (String, String)*): String = xs.map { case (k, v) => layoutQuote(k) + ":" + v }.mkString("{", ",", "}")
      def layoutArray(xs: Seq[String]): String = xs.mkString("[", ",", "]")
      def emitLayout(kind: String, value: String): Unit = System.out.synchronized {
        val json = layoutObject("kind" -> layoutQuote(kind), "value" -> value, "binding" -> layoutQuote("@@BINDING@@"))
        System.out.println("@@PREFIX@@@@INVOCATION@@ " + java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(json.getBytes("UTF-8")))
      }
      try {
        def bounded(value: String): String = {
          require(value.nonEmpty && value.length <= @@MAX_PATH@@ && !value.exists(_.isControl))
          value
        }
        def pathname(value: java.io.File): String = bounded(value.toPath.toAbsolutePath.normalize.toString)
        val refs = extracted.structure.allProjectRefs
        require(refs.nonEmpty && refs.size <= @@MAX_MODULES@@)
        var count = 0
        val modules = refs.map { ref =>
          val protectedDirectories = (
            extracted.getOpt(ref / Compile / unmanagedSourceDirectories).getOrElse(Nil) ++
            extracted.getOpt(ref / Test / unmanagedSourceDirectories).getOrElse(Nil) ++
            extracted.getOpt(ref / Compile / sourceDirectories).getOrElse(Nil) ++
            extracted.getOpt(ref / Test / sourceDirectories).getOrElse(Nil) ++
            @@COMPILE_RESOURCE_DIRECTORIES@@ ++
            @@TEST_RESOURCE_DIRECTORIES@@).distinct.iterator
            .take(@@MAX_DIRECTORIES@@ + 1).map(pathname).toVector
          count += protectedDirectories.size
          require(count <= @@MAX_DIRECTORIES@@)
          layoutObject("build" -> layoutQuote(bounded(ref.build.toString)),
            "project" -> layoutQuote(bounded(ref.project)),
            "base" -> layoutQuote(pathname(extracted.get(ref / baseDirectory))),
            "target" -> layoutQuote(pathname(extracted.get(ref / target))),
            "protectedDirectories" -> layoutArray(protectedDirectories.distinct.sorted.map(layoutQuote)))
        }
        val layout = layoutArray(modules)
        require(layout.getBytes("UTF-8").length <= @@MAX_BYTES@@)
        emitLayout("layout", layout)
      } catch { case scala.util.control.NonFatal(_) =>
        emitLayout("unavailable", layoutObject("stage" -> layoutQuote("output-layout"), "reason" -> layoutQuote("capture-unavailable")))
      }
      val settings = @@SETTINGS@@
      extracted.appendWithSession(settings, state)
    }""".replace("@@SETTINGS@@", settings).replace("@@PREFIX@@", _prefix)
      .replace("@@COMPILE_RESOURCE_DIRECTORIES@@", resourceDirectorySettings("Compile"))
      .replace("@@TEST_RESOURCE_DIRECTORIES@@", resourceDirectorySettings("Test"))
      .replace("@@MAX_MODULES@@", _maximum_layout_modules.toString)
      .replace("@@MAX_DIRECTORIES@@", _maximum_layout_directories.toString)
      .replace("@@MAX_PATH@@", _maximum_layout_path.toString)
      .replace("@@MAX_BYTES@@", _maximum_layout_bytes.toString)
      .replace("@@COMMAND@@", commandname)
      .replace("@@ABSENT@@", absentClasspathSha256)
      .replace("@@INVOCATION@@", capture.invocation)
      .replace("@@BINDING@@", captureBindingToken(metadata.binding.workspaceId.print, capture, metadata.operation))
    Vector(registration, commandname)
  }
}

/** Typed interpretation sealed from the actual live capture. */
final case class SbtCompletionEvidence(
  outcome: SbtExecutionOutcome,
  testSelection: Option[SbtTestSelectionResult],
  testObservation: Option[SbtTestObservation],
  admissionReport: Option[SbtAdmissionTestReport],
  fullReport: Option[Either[SbtTestSelectionFailure, SbtFullTestReport]],
  validationMode: Option[SbtValidationMode.Result],
  discovery: Option[SbtValidationDiscovery.Result],
  batch: Option[Vector[SbtValidationMode.CaseResult]],
  lintIdentity: Option[(String, String)],
  compilerEvidence: Option[SbtCompilerEvidence]
)

object SbtCompletionEvidence {
  import io.circe.{Decoder, Encoder}
  import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
  import org.goldenport.cncf.validation.ValidationExecutionModeV1.Observation

  private val _schema = "cncf.sbt-completion-evidence.v1"

  private final case class Selection(classes: Vector[String], suites: Int, tests: Long)
  private final case class TestSelection(verified: Option[Selection], rejected: Option[String])
  private final case class Mode(observed: Option[Observation], unverified: Option[String])
  private final case class DiscoveryBuild(binding: SbtValidationDiscovery.Binding, products: Vector[String],
    classpath: Vector[String])
  private final case class Discovery(available: Option[DiscoveryBuild], unavailable: Option[String])
  private final case class CaseResult(selected: Json, status: String, observation: Option[Observation])
  private given Encoder[Selection] = deriveEncoder
  private given Decoder[Selection] = deriveDecoder
  private given Encoder[TestSelection] = deriveEncoder
  private given Decoder[TestSelection] = deriveDecoder
  private given Encoder[Observation] = deriveEncoder
  private given Decoder[Observation] = deriveDecoder
  private given Encoder[Mode] = deriveEncoder
  private given Decoder[Mode] = deriveDecoder
  private given Encoder[SbtValidationDiscovery.Binding] = deriveEncoder
  private given Decoder[SbtValidationDiscovery.Binding] = deriveDecoder
  private given Encoder[DiscoveryBuild] = deriveEncoder
  private given Decoder[DiscoveryBuild] = deriveDecoder
  private given Encoder[Discovery] = deriveEncoder
  private given Decoder[Discovery] = deriveDecoder
  private given Encoder[CaseResult] = deriveEncoder
  private given Decoder[CaseResult] = deriveDecoder
  private given Encoder[SbtSuiteNameConfirmation] = Encoder.encodeString.contramap(_.toString)
  private given Decoder[SbtSuiteNameConfirmation] = Decoder.decodeString.emap(value =>
    SbtSuiteNameConfirmation.values.find(_.toString == value).toRight("Invalid suite-name confirmation"))
  private given Encoder[SbtTestObservation] = deriveEncoder
  private given Decoder[SbtTestObservation] = deriveDecoder

  private given Encoder[SbtTestSelectionFailure] = Encoder.encodeString.contramap(_.toString)
  private given Decoder[SbtTestSelectionFailure] = _enum_decoder(SbtTestSelectionFailure.values)
  private given Encoder[SbtAdmissionTestReport] = deriveEncoder
  private given Decoder[SbtAdmissionTestReport] = deriveDecoder
  private given Encoder[SbtFullTestReport] = deriveEncoder
  private given Decoder[SbtFullTestReport] = deriveDecoder

  private final case class RetainedEvidence(
    outcome: String, reason: Option[SbtTestSelectionFailure], exitCode: Option[Int],
    testSelection: Option[TestSelection], testObservation: Option[SbtTestObservation],
    admission: Option[SbtAdmissionTestReport], full: Option[SbtFullTestReport],
    fullFailure: Option[SbtTestSelectionFailure], validationMode: Option[Mode], discovery: Option[Discovery],
    batch: Option[Vector[CaseResult]], lintIdentity: Option[(String, String)], compilerEvidence: Option[Json]
  )
  private val _encoder: Encoder[RetainedEvidence] = deriveEncoder
  private val _decoder: Decoder[RetainedEvidence] = deriveDecoder

  def fromC(completion: ProcessExecutionCompletion): Consequence[SbtCompletionEvidence] = {
    val provenance = completion.provenance
    completion.evidence match {
      case Some(extension) if provenance.family == "sbt" && extension.schema == _schema =>
        try {
          val workspace = WorkspaceId.parseC(provenance.workspace.get.identity).toOption.get
          val operation = SbtOperation.valueOf(provenance.operation)
          val targetcursor = provenance.target.hcursor
          require(targetcursor.get[String]("workspace").toOption.contains(workspace.print))
          val target = (for {
            mode <- targetcursor.get[Option[String]]("validationMode")
            provider <- targetcursor.get[Option[String]]("validationProvider")
            discovery <- targetcursor.get[Boolean]("validationDiscovery")
            batch <- targetcursor.get[Vector[Json]]("validationBatch")
            scope <- targetcursor.get[String]("testScope")
          } yield SbtTarget(workspace, validationMode = mode, validationProvider = provider,
            validationDiscovery = discovery, validationBatch = batch.map(_read_case),
            testScope = SbtTestScope.valueOf(scope))).fold(throw _, identity)
          val retained = _decoder.decodeJson(extension.payload).toOption.get
          val outcome = (retained.outcome, retained.reason, retained.exitCode) match {
            case ("succeeded", None, None) => SbtExecutionOutcome.Succeeded
            case ("not-executed", None, None) => SbtExecutionOutcome.NotExecuted
            case ("incomplete", None, None) => SbtExecutionOutcome.Incomplete(completion.termination)
            case ("failed", None, Some(code)) => SbtExecutionOutcome.Failed(code)
            case ("unverified-tests", Some(reason), None) => SbtExecutionOutcome.UnverifiedTests(reason)
            case ("test-validation-failed", Some(reason), None) => SbtExecutionOutcome.TestValidationFailed(reason)
            case _ => throw new IllegalArgumentException("Invalid retained SBT outcome")
          }
          val selection = retained.testSelection.map {
            case TestSelection(Some(value), None) =>
              require(SbtTestSelectionPolicy.validClasses(value.classes) &&
                value.suites == value.classes.size && value.tests > 0)
              if (operation == SbtOperation.TestOnly) {
                val scenario = targetcursor.get[Json]("scenario").fold(throw _, identity)
                val estimate = targetcursor.get[Json]("validationEstimate").fold(throw _, identity)
                if (!scenario.isNull) {
                  val selected = _read_scenario(scenario)
                  require(value.classes == Vector(selected.suiteClassName) && value.tests == 1L)
                }
                if (!estimate.isNull) {
                  val fields = estimate.asArray.get
                  require(fields.size == 6 && fields(5).asArray.exists(_.size.toLong == value.tests))
                }
                require(retained.testObservation.exists(observation =>
                  observation.testsRun.contains(value.tests) && observation.succeeded.contains(value.tests) &&
                    observation.completedSuites.contains(value.suites.toLong) && observation.abortedSuites.contains(0L) &&
                    observation.failed.contains(0L) && observation.canceled.contains(0L)))
              }
              SbtTestSelectionResult.Verified(value.classes, value.suites, value.tests)
            case TestSelection(None, Some(reason)) => SbtTestSelectionResult.Rejected(SbtTestSelectionFailure.valueOf(reason))
            case _ => throw new IllegalArgumentException("Invalid retained SBT selection")
          }
          require(retained.admission.forall { report =>
            report.disposition.nonEmpty || (report.selected.nonEmpty && report.selected.distinct == report.selected &&
              report.selected.forall { case (suite, name) => suite.nonEmpty && name.nonEmpty })
          })
          val full: Option[Either[SbtTestSelectionFailure, SbtFullTestReport]] = (retained.full, retained.fullFailure) match {
            case (Some(value), None) => Some(Right(value))
            case (None, Some(reason)) => Some(Left(reason))
            case (None, None) => None
            case _ => throw new IllegalArgumentException("Invalid retained SBT FULL report")
          }
          val mode = retained.validationMode.map {
            case Mode(Some(value), None) => SbtValidationMode.Result.Observed(value)
            case Mode(None, Some(reason)) => SbtValidationMode.Result.Unverified(reason)
            case _ => throw new IllegalArgumentException("Invalid retained SBT validation mode")
          }
          val discovery = retained.discovery.map {
            case Discovery(Some(value), None) => SbtValidationDiscovery.Result.Available(
              SbtValidationDiscovery.Build(workspace, value.binding, value.products.map(Path.of(_)), value.classpath.map(Path.of(_))))
            case Discovery(None, Some(reason)) => SbtValidationDiscovery.Result.Unavailable(reason)
            case _ => throw new IllegalArgumentException("Invalid retained SBT discovery")
          }
          val batch = retained.batch.map(_.map(row =>
            SbtValidationMode.CaseResult(_read_case(row.selected), row.status, row.observation)))
          val termination = completion.termination
          val complete = completion.stdout.complete && completion.stderr.complete
          require(!complete || ProcessCompletionWire.completeCapture(termination))
          val expected = if (complete)
            SbtExecutionResult.classifyOutcome(target, operation, termination, retained.admission,
              selection, mode, discovery, batch)
          else SbtExecutionOutcome.Incomplete(termination)
          require(outcome == expected)
          val compiler = retained.compilerEvidence.map(json => SbtCompilerEvidence.decodeSealedC(json.noSpaces).toOption.get)
          require(compiler.forall(evidence => evidence.operation == operation &&
            evidence.workspaceId == workspace.print && provenance.workspace.exists(_.root == evidence.workspaceRoot)))
          Consequence.success(SbtCompletionEvidence(outcome, selection, retained.testObservation,
            retained.admission, full, mode, discovery, batch, retained.lintIdentity, compiler))
        } catch {
          case NonFatal(_) => Consequence.argumentFormatError("sbtEvidence", "matching sealed SBT interpretation", "invalid")
        }
      case _ => Consequence.argumentFormatError("sbtEvidence", "sealed SBT interpretation", "unavailable")
    }
  }

  private[cncf] def provenanceC(owner: ProcessExecutionOwner, executionId: ProcessExecutionId,
    candidateIdentity: String, target: SbtTarget, operation: SbtOperation,
    execution: ResolvedProcessExecution, callerContext: Option[JsonObject]): Consequence[ProcessExecutionProvenance] =
    for {
      id <- ProcessExecutionId.validateC(executionId)
      _ <- if (ProcessCompletionIdentity.validText(candidateIdentity)) Consequence.unit
        else Consequence.argumentFormatError("candidateIdentity", "bounded exact candidate identity", "invalid")
      _ <- if (ProcessCompletionWire.validCallerContext(callerContext)) Consequence.unit
        else Consequence.argumentFormatError("callerContext", "JSON object of at most 16384 UTF-8 bytes", "too large")
      metadata <- execution.definition._sbt_metadata.map(Consequence.success).getOrElse(
        Consequence.configurationInvalid("Typed SBT completion requires admitted SBT metadata"))
      workspace <- metadata.binding.workingDirectoryC
    } yield {
      val definition = execution.definition
      ProcessExecutionProvenance(id, owner, definition.safeProgramIdentity,
        definition.capability.print, "sbt", operation.toString,
        Some(ProcessExecutionWorkspace(target.workspaceId.print, workspace.toString)),
        Some(candidateIdentity), targetIdentity(target), callerContext)
    }

  private[cncf] def sealEvidence(result: SbtExecutionResult): ProcessCompletionEvidence = {
    val process = result.processResult
    val capturecomplete = ProcessCompletionWire.completeCapture(process.termination) &&
      Vector(process.stdout, process.stderr).forall(capture =>
        !capture.truncated && capture.byteCount == capture.content.size.toLong)
    val effective = if (capturecomplete) result.outcome else SbtExecutionOutcome.Incomplete(process.termination)
    val outcome = effective match {
      case SbtExecutionOutcome.Succeeded => ("succeeded", None, None)
      case SbtExecutionOutcome.NotExecuted => ("not-executed", None, None)
      case SbtExecutionOutcome.Incomplete(_) => ("incomplete", None, None)
      case SbtExecutionOutcome.Failed(exit) => ("failed", None, Some(exit))
      case SbtExecutionOutcome.UnverifiedTests(reason) => ("unverified-tests", Some(reason), None)
      case SbtExecutionOutcome.TestValidationFailed(reason) => ("test-validation-failed", Some(reason), None)
    }
    val full = Option.when(result.operation == SbtOperation.Test && result.target.testScope == SbtTestScope.Full)(
      SbtTestReassessment.assessFull(result.processResult))
    val retained = RetainedEvidence(outcome._1, outcome._2, outcome._3, result.testSelection.map {
      case SbtTestSelectionResult.Verified(classes, suites, tests) => TestSelection(Some(Selection(classes, suites, tests)), None)
      case SbtTestSelectionResult.Rejected(reason) => TestSelection(None, Some(reason.toString))
    }, result.testObservation, result.admissionTestReport, full.flatMap(_.toOption), full.flatMap(_.left.toOption),
      result.validationMode.map {
        case SbtValidationMode.Result.Observed(observation) => Mode(Some(observation), None)
        case SbtValidationMode.Result.Unverified(reason) => Mode(None, Some(reason))
      }, result.discovery.map {
        case SbtValidationDiscovery.Result.Available(build) =>
          Discovery(Some(DiscoveryBuild(build.binding, build.products.map(_.toString), build.fullClasspath.map(_.toString))), None)
        case SbtValidationDiscovery.Result.Unavailable(reason) => Discovery(None, Some(reason))
      }, result.batch.map(_.map(row => CaseResult(_case_json(row.selected), row.status, row.observation))),
      result.lintInput.map(input => (input.identity, input.revision)),
      result.compilerEvidenceJson.map(ProcessCompletionWire.parse))
    ProcessCompletionEvidence(_schema, _encoder(retained))
  }

  private def _enum_decoder[A](values: Array[A]): Decoder[A] =
    Decoder.decodeString.emap(value => values.find(_.toString == value).toRight("Invalid retained enum value"))

  private def _case_json(selected: SbtValidationMode.Case): Json =
    Json.arr(_scenario(selected.selector), Json.fromString(selected.mode), _optional(selected.requiredProvider)(Json.fromString))

  private def _read_case(json: Json): SbtValidationMode.Case = {
    val fields = json.asArray.get
    require(fields.size == 3)
    SbtValidationMode.Case(_read_scenario(fields(0)), fields(1).asString.get, fields(2).asString)
  }

  private def _read_scenario(json: Json): SbtScenarioSelection = {
    val fields = json.asArray.get
    require(fields.size == 3)
    val parameters = fields(2).asObject.get.toIterable.map { (key, value) =>
      val parameter = value.asString.map(SbtScenarioParameters.Value.Text.apply)
        .orElse(value.asBoolean.map(SbtScenarioParameters.Value.BooleanValue.apply))
        .orElse(value.asNumber.flatMap(_.toLong).map(SbtScenarioParameters.Value.Integer.apply)).get
      key -> parameter
    }.toMap
    SbtScenarioSelection(fields(0).asString.get, fields(1).asString.get, parameters)
  }

  private def _optional[A](value: Option[A])(encode: A => Json): Json = value.fold(Json.Null)(encode)
  private def _strings(values: Vector[String]): Json = Json.arr(values.map(Json.fromString)*)

  /** The original typed target identity contains no launcher configuration or resolved lint payload. */
  def targetIdentity(value: SbtTarget): Json = Json.obj(
    "workspace" -> Json.fromString(value.workspaceId.print),
    "scenario" -> _optional(value.scenario)(_scenario),
    "validationEstimate" -> _optional(value.validationEstimate)(_estimate),
    "validationMode" -> _optional(value.validationMode)(Json.fromString),
    "validationProvider" -> _optional(value.validationProvider)(Json.fromString),
    "validationDiscovery" -> Json.fromBoolean(value.validationDiscovery),
    "validationBatch" -> Json.arr(value.validationBatch.map(_case_json)*),
    "scopedInput" -> _optional(value.scopedInput)(input => Json.arr(Json.fromString(input.component.name),
      Json.fromString(input.buildWorkspace.print), Json.fromString(input.ownerWorkspace.print),
      Json.fromString(input.scope), Json.fromString(input.selection), Json.fromString(input.input.value),
      _optional(input.publication)(publication => _strings(Vector(publication.publication,
        publication.repository.value, publication.staging.value))))),
    "lintInput" -> _optional(value.lintInput)(input => _strings(Vector(input.identity, input.revision))),
    "testScope" -> Json.fromString(value.testScope.toString),
    "compilerEvidenceRequested" -> Json.fromBoolean(value.compilerEvidenceRequested))

  private def _scenario(value: SbtScenarioSelection): Json = Json.arr(
    Json.fromString(value.suiteClassName), Json.fromString(value.testName),
    Json.obj(value.parameters.toVector.sortBy(_._1).map { (key, data) =>
      key -> (data match {
        case SbtScenarioParameters.Value.Text(text) => Json.fromString(text)
        case SbtScenarioParameters.Value.BooleanValue(boolean) => Json.fromBoolean(boolean)
        case SbtScenarioParameters.Value.Integer(integer) => Json.fromLong(integer)
      })
    }*))

  private def _estimate(value: SbtValidationEstimate): Json = Json.arr(
    Json.fromString(value.selectionReason), Json.fromString(value.sourceRevision), Json.fromBigDecimal(value.multiplier),
    Json.fromLong(value.completedPreparationNanos), Json.arr(value.preparation.values.map(Json.fromLong)*),
    Json.arr(value.leaves.map(leaf => Json.arr(Json.fromString(leaf.suiteClassName), Json.fromString(leaf.testName),
      Json.fromLong(leaf.expectedNanos), Json.fromBoolean(leaf.usedDefault),
      _optional(leaf.registeredInputs)(inputs => Json.obj(inputs.toVector.sortBy(_._1)*))))*))
}
