/**
 * @since   Dec.  4, 2026
 * @version Dec.  5, 2026
 */
package org.goldenport.cncf.processexecution

import org.goldenport.{Conclusion, Consequence}
import org.goldenport.cncf.workspace.{WorkspaceId, WorkspaceRelativePath}
import org.goldenport.cncf.workspace.{WorkspaceBinding, WorkspacePermission}
import org.goldenport.cncf.context.ExecutionContext
import java.nio.file.{Files, Path}
import scala.util.control.NonFatal

/** Component-facing intent. Executables and process settings are host-owned. */
enum FlutterOperation {
  case Analyze, Test, Build
}

enum FlutterDiagnosticPolicy {
  case Default
}

enum FlutterTestSelection {
  case All
  case Files(paths: Vector[WorkspaceRelativePath])
}

enum FlutterBuildTargetKind {
  case Web
}

enum FlutterBuildMode {
  case Release
}

sealed trait FlutterTarget {
  def workspaceId: WorkspaceId
  def profile: String
}

final case class FlutterAnalyzeTarget(workspaceId: WorkspaceId, profile: String,
  diagnosticPolicy: FlutterDiagnosticPolicy = FlutterDiagnosticPolicy.Default) extends FlutterTarget
final case class FlutterTestTarget(workspaceId: WorkspaceId, profile: String,
  selection: FlutterTestSelection = FlutterTestSelection.All) extends FlutterTarget
final case class FlutterBuildTarget(workspaceId: WorkspaceId, profile: String,
  target: FlutterBuildTargetKind = FlutterBuildTargetKind.Web,
  mode: FlutterBuildMode = FlutterBuildMode.Release) extends FlutterTarget

/** A raw process receipt is distinct from an interpreted or accepted result. */
final case class FlutterExecutionResult(target: FlutterTarget, operation: FlutterOperation,
  processResult: ProcessExecutionResult, output: FlutterOutput = FlutterOutput.Unavailable,
  observation: FlutterObservation = FlutterObservation.Unverified("not attributed"))

enum FlutterExecutionAttempt {
  case Observed(result: FlutterExecutionResult)
  case AdmissionRejected(target: FlutterTarget, operation: FlutterOperation, conclusion: Conclusion)
  case Uncertain(target: FlutterTarget, operation: FlutterOperation, conclusion: Conclusion)
}

private[cncf] object FlutterIntentValidation {
  private val _max_files = 256
  private val _max_path_bytes = 32768

  def validateC(target: FlutterTarget, operation: FlutterOperation): Consequence[Unit] = {
    val validprofile = target != null && target.profile != null &&
      target.profile.matches("[a-z][a-z0-9-]{0,63}")
    val validoperation = (target, operation) match {
      case (x: FlutterAnalyzeTarget, FlutterOperation.Analyze) => x.diagnosticPolicy != null
      case (x: FlutterBuildTarget, FlutterOperation.Build) => x.target == FlutterBuildTargetKind.Web && x.mode == FlutterBuildMode.Release
      case (x: FlutterTestTarget, FlutterOperation.Test) => x.selection match {
        case FlutterTestSelection.All => true
        case FlutterTestSelection.Files(paths) =>
          paths != null && paths.nonEmpty && paths.size <= _max_files && !paths.contains(null) &&
            paths.distinct.size == paths.size && paths.map(_.value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong).sum <= _max_path_bytes &&
            paths.forall(p => WorkspaceRelativePath.parseC(p.value).toOption.isDefined)
        case _ => false
      }
      case _ => false
    }
    if (validprofile && validoperation) Consequence.unit
    else Consequence.argumentPolicyViolation("flutter", "flutter.execution.intent", "valid bounded typed Flutter intent", "invalid")
  }
}

private[cncf] final case class FlutterProgramMetadata(binding: WorkspaceBinding, profile: String,
  operation: FlutterOperation, testPaths: Vector[WorkspaceRelativePath] = Vector.empty)

private[cncf] final case class PreparedFlutterProgram(definition: ProcessProgramDefinition,
  profile: String, operation: FlutterOperation) {
  def bindC(binding: WorkspaceBinding): Consequence[ProcessProgramDefinition] =
    binding.workingDirectoryC.map(_ => ProcessProgramDefinition.bindPrepared(definition,
      flutter = Some(FlutterProgramMetadata(binding, profile, operation))))
}

private[cncf] object FlutterProgramDefinition {
  // These tokens are replaced only by the local driver with paths in its fresh WorkArea.
  val ReportToken = "__CNCF_FLUTTER_REPORT__"
  val BuildToken = "__CNCF_FLUTTER_BUILD__"

  def prepareC(profile: String, operation: FlutterOperation, capability: ProcessCapabilityId,
    identity: String, executable: Path, limits: ProcessExecutionLimits,
    environment: Map[String, String]): Consequence[PreparedFlutterProgram] = {
    val location = try {
      if (executable == null || !executable.isAbsolute || executable.getFileName.toString != "flutter") None
      else {
        val real = executable.toRealPath()
        Option.when(Files.isRegularFile(real) && Files.isExecutable(real))(real)
      }
    } catch { case NonFatal(_) => None }
    for {
      _ <- if (profile != null && profile.matches("[a-z][a-z0-9-]{0,63}") && operation != null)
        Consequence.unit else Consequence.configurationInvalid("Invalid Flutter profile or operation")
      path <- location.map(Consequence.success).getOrElse(Consequence.configurationInvalid("Flutter SDK executable unavailable"))
      definition <- ProcessProgramDefinition.fromRuntimeC(capability, identity, path.toString,
        Vector.empty, ProcessArgumentPolicy(Vector.empty), limits, Set.empty, environment = environment)
    } yield PreparedFlutterProgram(definition, profile, operation)
  }

  def specializeC(definition: ProcessProgramDefinition, target: FlutterTarget,
    operation: FlutterOperation): Consequence[ProcessProgramDefinition] = {
    val args = (target, operation) match {
      case (_: FlutterAnalyzeTarget, FlutterOperation.Analyze) => Vector("analyze", "--no-pub", "--write", ReportToken)
      case (x: FlutterTestTarget, FlutterOperation.Test) =>
        Vector("test", "--no-pub", "--machine") ++ (x.selection match {
          case FlutterTestSelection.All => Vector.empty
          case FlutterTestSelection.Files(paths) => paths.map(p => "./" + p.value)
        })
      case (_: FlutterBuildTarget, FlutterOperation.Build) => Vector("build", "web", "--release", "--no-pub", "--output", BuildToken)
    }
    ProcessProgramDefinition.fromRuntimeC(definition.capability, definition.safeProgramIdentity,
      definition._executable_location, args, ProcessArgumentPolicy(args), definition.maximumLimits,
      Set.empty, environment = definition._environment.values).map(d =>
        ProcessProgramDefinition.bindPrepared(d, flutter = definition._flutter_metadata.map(_.copy(testPaths = target match {
          case FlutterTestTarget(_, _, FlutterTestSelection.Files(paths)) => paths
          case _ => Vector.empty
        }))))
  }
}

private[cncf] object FlutterExecutionAdmission {
  def observe(execution: ResolvedProcessExecution, result: FlutterExecutionResult): FlutterExecutionResult = {
    val root = execution.definition._flutter_metadata.flatMap(_.binding.workingDirectoryC.toOption)
    result.copy(observation = root.map(FlutterOutputDecoder.observe(result, _))
      .getOrElse(FlutterObservation.Unverified("admitted workspace unavailable")))
  }
  def resolveC(context: ExecutionContext, target: FlutterTarget, operation: FlutterOperation): Consequence[ResolvedProcessExecution] = for {
    _ <- FlutterIntentValidation.validateC(target, operation)
    _ <- WorkspaceId.parseC(Option(target.workspaceId).map(_.value).orNull)
    workspace <- context.workspaceExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Workspace Execution admission is not configured"))
    binding <- workspace.admitC(context.cncfCore.scope, target.workspaceId, WorkspacePermission.Manage)
    _ <- target match {
      case FlutterTestTarget(_, _, FlutterTestSelection.Files(paths)) => binding.workingDirectoryC.flatMap { root =>
        val valid = try paths.forall { p =>
          val actual = root.resolve(p.value).toRealPath()
          actual.startsWith(root) && Files.isRegularFile(actual)
        } catch { case NonFatal(_) => false }
        if (valid) Consequence.unit else Consequence.argumentPolicyViolation("selection", "flutter.execution.test-path",
          "existing test files within admitted workspace", "unavailable or escaping")
      }
      case _ => Consequence.unit
    }
    admission <- context.cncfCore.scope.processExecutionAdmissionOption.map(Consequence.success).getOrElse(
      Consequence.serviceUnavailable("Process Execution admission is not configured"))
    result <- admission.admitFlutterForScopeC(context.cncfCore.scope, binding, target, operation)
  } yield result

  def validateRequestC(request: ProcessExecutionRequest): Consequence[Unit] =
    if (request.arguments.isEmpty && request.workingDirectory.isEmpty && request.outputs.isEmpty &&
        request.inputFiles.isEmpty && request.resourceTrees.isEmpty && request.input == ProcessExecutionInput.Empty &&
        request.requestedLimits == ProcessExecutionLimits.empty) Consequence.unit
    else Consequence.argumentPolicyViolation("flutter", "flutter.execution.fixed-intent", "runtime-owned Flutter intent", "unapproved")
}
