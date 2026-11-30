package org.goldenport.cncf.processexecution

import java.nio.file.{Files, LinkOption, Path}
import scala.util.control.NonFatal
import io.circe.jawn.JawnParser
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
 *  version Nov. 28, 2026
 * @version Nov. 30, 2026
 * @author  ASAMI, Tomoharu
 */
final case class SbtTarget(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection] = None,
  validationEstimate: Option[SbtValidationEstimate] = None,
  validationMode: Option[String] = None,
  validationProvider: Option[String] = None,
  validationDiscovery: Boolean = false, validationBatch: Vector[SbtValidationMode.Case] = Vector.empty,
  scopedInput: Option[SbtScopedInput] = None, lintInput: Option[SbtLintInput] = None,
  testScope: SbtTestScope = SbtTestScope.Full) {
  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput]) =
    this(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, SbtTestScope.Full)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case],
    scopedInput: Option[SbtScopedInput], lintInput: Option[SbtLintInput]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope)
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
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope)

  // Retain the operational three-field JVM entries without adding overloaded defaults.
  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate]) =
    this(workspaceId, scenario, validationEstimate, None, None, false, Vector.empty, None)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode,
      validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope)

  def this(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case]) =
    this(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, None)

  def copy(workspaceId: WorkspaceId, scenario: Option[SbtScenarioSelection],
    validationEstimate: Option[SbtValidationEstimate], validationMode: Option[String],
    validationProvider: Option[String], validationDiscovery: Boolean, validationBatch: Vector[SbtValidationMode.Case]): SbtTarget =
    new SbtTarget(workspaceId, scenario, validationEstimate, validationMode, validationProvider, validationDiscovery, validationBatch, scopedInput, lintInput, testScope)
}
object SbtTarget {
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
  lintInput: Option[SbtLintInput] = None
) {
  def this(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]]) =
    this(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch, None)

  def copy(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation],
    validationMode: Option[SbtValidationMode.Result], discovery: Option[SbtValidationDiscovery.Result],
    batch: Option[Vector[SbtValidationMode.CaseResult]]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation, validationMode, discovery, batch, lintInput)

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
      validationMode, discovery, batch, lintInput)

  def copy(target: SbtTarget, operation: SbtOperation, processResult: ProcessExecutionResult,
    testSelection: Option[SbtTestSelectionResult], testObservation: Option[SbtTestObservation]): SbtExecutionResult =
    new SbtExecutionResult(target, operation, processResult, testSelection, testObservation,
      validationMode, discovery, batch, lintInput)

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
  lintEnabled: Boolean = false, lintInput: Option[SbtLintInput] = None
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
      lintInput = metadata.flatMap(_.lintInput))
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
    } yield lint.copy(effectiveLimits = estimated)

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
