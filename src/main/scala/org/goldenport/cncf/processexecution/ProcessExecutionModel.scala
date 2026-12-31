package org.goldenport.cncf.processexecution

import org.goldenport.Consequence
import org.goldenport.cncf.context.ScopeContext
import org.goldenport.cncf.resource.{ResourceTreeLimits, ResourceTreeReference, ResourceTreeSnapshot}
import org.goldenport.cncf.workspace.{WorkspaceBinding, WorkspaceExecutionAdmission, WorkspacePermission}

/*
 * @since   Jul. 17, 2026
 *  version Jul. 22, 2026
 *  version Oct. 28, 2026
 *  version Nov. 20, 2026
 * @version Dec. 31, 2026
 * @author  ASAMI, Tomoharu
 */
final case class ProcessCapabilityId private (value: String) {
  def print: String = value
}

object ProcessCapabilityId {
  private val _pattern = "[a-z][a-z0-9-]{0,63}".r

  def parseC(value: String): Consequence[ProcessCapabilityId] = {
    val text = Option(value).map(_.trim.toLowerCase).getOrElse("")
    text match {
      case _pattern() => Consequence.success(ProcessCapabilityId(text))
      case _ => Consequence.argumentFormatError("capability", "lowercase capability name", value)
    }
  }
}

final case class WorkAreaRelativePath private (value: String) {
  def print: String = value
}

object WorkAreaRelativePath {
  def parseC(value: String): Consequence[WorkAreaRelativePath] = {
    val text = Option(value).map(_.trim).getOrElse("")
    val segments = text.split("/", -1).toVector
    if (
      text.isEmpty ||
      text.startsWith("/") ||
      text.contains("\\") ||
      segments.exists(x => x.isEmpty || x == "." || x == "..")
    )
      Consequence.argumentFormatError("path", "safe non-empty WorkArea-relative path", "invalid")
    else
      Consequence.success(WorkAreaRelativePath(text))
  }
}

final case class ProcessArtifactName private (value: String) {
  def print: String = value
}

object ProcessArtifactName {
  private val _pattern = "[a-z][a-z0-9-]{0,63}".r

  def parseC(value: String): Consequence[ProcessArtifactName] = {
    val text = Option(value).map(_.trim.toLowerCase).getOrElse("")
    text match {
      case _pattern() => Consequence.success(ProcessArtifactName(text))
      case _ => Consequence.argumentFormatError("artifact", "lowercase artifact name", value)
    }
  }
}

/** Runtime-owned fixed environment bindings for one admitted program. */
final class ProcessEnvironment private[processexecution] (
  private val _values: Map[String, String]
) {
  def safeNames: Vector[String] = _values.keys.toVector.sorted

  private[processexecution] def values: Map[String, String] = _values
}

object ProcessEnvironment {
  val empty: ProcessEnvironment = new ProcessEnvironment(Map.empty)

  private[processexecution] def fixedC(
    values: Map[String, String]
  ): Consequence[ProcessEnvironment] = {
    val pairs = values.toVector.sortBy { case (name, _) => Option(name).getOrElse("") }
    pairs.foldLeft(Consequence.unit) { case (z, (name, value)) =>
      z.flatMap { _ =>
        if (name == null || !_name_pattern.matches(name))
          Consequence.argumentFormatError("environment", "uppercase environment variable name", name)
        else if (value == null || value.exists(_.isControl))
          Consequence.argumentFormatError("environment", "non-control runtime environment value", "invalid")
        else
          Consequence.unit
      }
    }.map(_ => new ProcessEnvironment(Map.from(values)))
  }

  private val _name_pattern = "[A-Z_][A-Z0-9_]*".r
}

enum ProcessArtifactKind {
  case File
}

sealed trait ProcessExecutionInput {
  def knownByteCount: Option[Long]
}

object ProcessExecutionInput {
  case object Empty extends ProcessExecutionInput {
    def knownByteCount: Option[Long] = Some(0L)
  }

  final case class Bytes(value: Vector[Byte]) extends ProcessExecutionInput {
    def knownByteCount: Option[Long] = Some(value.length.toLong)
  }

  final case class WorkAreaFile(path: WorkAreaRelativePath) extends ProcessExecutionInput {
    def knownByteCount: Option[Long] = None
  }
}

/**
 * A bounded runtime-materialized WorkArea file. Providers use this for fixed
 * capability inputs such as a schema file without receiving a host Path.
 */
final case class ProcessExecutionInputFile private (
  name: ProcessArtifactName,
  path: WorkAreaRelativePath,
  content: Vector[Byte],
  maximumBytes: Long
)

object ProcessExecutionInputFile {
  def createC(
    name: ProcessArtifactName,
    path: WorkAreaRelativePath,
    content: Vector[Byte],
    maximumbytes: Long
  ): Consequence[ProcessExecutionInputFile] =
    if (maximumbytes <= 0L)
      Consequence.argumentLimitExceeded(
        "maximumBytes",
        1L,
        maximumbytes,
        "process.execution.input-file"
      )
    else if (content.length.toLong > maximumbytes)
      Consequence.argumentLimitExceeded(
        "content",
        maximumbytes,
        content.length.toLong,
        "process.execution.input-file"
      )
    else
      Consequence.success(ProcessExecutionInputFile(name, path, content, maximumbytes))
}

/**
 * A logical, already-admitted resource tree to materialize under the
 * runtime-owned Process WorkArea. The component cannot supply a host path or
 * forge the opaque tree snapshot.
 */
final case class ProcessExecutionResourceTreeInput private (
  tree: ResourceTreeSnapshot,
  target: WorkAreaRelativePath,
  requestedLimits: ResourceTreeLimits
)

object ProcessExecutionResourceTreeInput {
  def createC(
    tree: ResourceTreeSnapshot,
    target: WorkAreaRelativePath
  ): Consequence[ProcessExecutionResourceTreeInput] =
    createC(tree, target, tree.limits)

  def createC(
    tree: ResourceTreeSnapshot,
    target: WorkAreaRelativePath,
    requestedlimits: ResourceTreeLimits
  ): Consequence[ProcessExecutionResourceTreeInput] =
    tree.tightenC(requestedlimits).map(_ => ProcessExecutionResourceTreeInput(tree, target, requestedlimits))

  private[processexecution] def fromAdmitted(
    tree: ResourceTreeSnapshot,
    target: WorkAreaRelativePath,
    requestedlimits: ResourceTreeLimits
  ): ProcessExecutionResourceTreeInput =
    ProcessExecutionResourceTreeInput(tree, target, requestedlimits)
}

final case class ProcessExecutionOutputDeclaration private (
  name: ProcessArtifactName,
  path: WorkAreaRelativePath,
  kind: ProcessArtifactKind,
  maximumBytes: Long
)

object ProcessExecutionOutputDeclaration {
  def createC(
    name: ProcessArtifactName,
    path: WorkAreaRelativePath,
    kind: ProcessArtifactKind,
    maximumbytes: Long
  ): Consequence[ProcessExecutionOutputDeclaration] =
    if (maximumbytes <= 0L)
      Consequence.argumentLimitExceeded(
        "maximumBytes",
        1L,
        maximumbytes,
        "process.execution.artifact"
      )
    else
      Consequence.success(ProcessExecutionOutputDeclaration(name, path, kind, maximumbytes))
}

final case class ProcessExecutionLimits(
  launchTimeoutMillis: Option[Long] = None,
  executionTimeoutMillis: Option[Long] = None,
  terminationGraceMillis: Option[Long] = None,
  stdinBytes: Option[Long] = None,
  stdoutBytes: Option[Long] = None,
  stderrBytes: Option[Long] = None,
  argumentCount: Option[Long] = None,
  argumentBytes: Option[Long] = None,
  artifactCount: Option[Long] = None,
  artifactBytes: Option[Long] = None,
  workAreaBytes: Option[Long] = None
) {
  def validateOptionalC: Consequence[Unit] =
    _validate_c(_values)

  def requireFiniteC: Consequence[Unit] =
    for {
      _ <- validateOptionalC
      _ <- _required_c(_values)
    } yield ()

  def tightenC(overridevalue: ProcessExecutionLimits): Consequence[ProcessExecutionLimits] =
    for {
      _ <- validateOptionalC
      _ <- overridevalue.validateOptionalC
      launch <- _tighten_c("launchTimeoutMillis", launchTimeoutMillis, overridevalue.launchTimeoutMillis)
      execution <- _tighten_c("executionTimeoutMillis", executionTimeoutMillis, overridevalue.executionTimeoutMillis)
      grace <- _tighten_c("terminationGraceMillis", terminationGraceMillis, overridevalue.terminationGraceMillis)
      stdin <- _tighten_c("stdinBytes", stdinBytes, overridevalue.stdinBytes)
      stdout <- _tighten_c("stdoutBytes", stdoutBytes, overridevalue.stdoutBytes)
      stderr <- _tighten_c("stderrBytes", stderrBytes, overridevalue.stderrBytes)
      argumentcount <- _tighten_c("argumentCount", argumentCount, overridevalue.argumentCount)
      argumentbytes <- _tighten_c("argumentBytes", argumentBytes, overridevalue.argumentBytes)
      artifactcount <- _tighten_c("artifactCount", artifactCount, overridevalue.artifactCount)
      artifactbytes <- _tighten_c("artifactBytes", artifactBytes, overridevalue.artifactBytes)
      workarea <- _tighten_c("workAreaBytes", workAreaBytes, overridevalue.workAreaBytes)
    } yield ProcessExecutionLimits(
      launch,
      execution,
      grace,
      stdin,
      stdout,
      stderr,
      argumentcount,
      argumentbytes,
      artifactcount,
      artifactbytes,
      workarea
    )

  private def _values: Vector[(String, Option[Long])] = Vector(
    "launchTimeoutMillis" -> launchTimeoutMillis,
    "executionTimeoutMillis" -> executionTimeoutMillis,
    "terminationGraceMillis" -> terminationGraceMillis,
    "stdinBytes" -> stdinBytes,
    "stdoutBytes" -> stdoutBytes,
    "stderrBytes" -> stderrBytes,
    "argumentCount" -> argumentCount,
    "argumentBytes" -> argumentBytes,
    "artifactCount" -> artifactCount,
    "artifactBytes" -> artifactBytes,
    "workAreaBytes" -> workAreaBytes
  )

  private def _validate_c(values: Vector[(String, Option[Long])]): Consequence[Unit] =
    values.foldLeft(Consequence.unit) { case (z, (name, value)) =>
      z.flatMap { _ =>
        value match {
          case Some(x) if x > 0L => Consequence.unit
          case Some(x) => Consequence.argumentLimitExceeded(name, 1L, x, "process.execution.limit")
          case None => Consequence.unit
        }
      }
    }

  private def _required_c(values: Vector[(String, Option[Long])]): Consequence[Unit] =
    values.foldLeft(Consequence.unit) { case (z, (name, value)) =>
      z.flatMap { _ =>
        if (value.nonEmpty)
          Consequence.unit
        else
          Consequence.argumentPolicyViolation(
            name,
            "process.execution.finite-limit",
            "a finite positive limit",
            "absent"
          )
      }
    }

  private def _tighten_c(
    name: String,
    current: Option[Long],
    overridevalue: Option[Long]
  ): Consequence[Option[Long]] =
    (current, overridevalue) match {
      case (Some(limit), Some(value)) if value > limit =>
        Consequence.argumentLimitExceeded(name, limit, value, "process.execution.limit")
      case (Some(limit), Some(value)) => Consequence.success(Some(math.min(limit, value)))
      case (Some(limit), None) => Consequence.success(Some(limit))
      case (None, Some(value)) => Consequence.success(Some(value))
      case (None, None) => Consequence.success(None)
    }
}

object ProcessExecutionLimits {
  val empty: ProcessExecutionLimits = ProcessExecutionLimits()

  def effectiveC(
    maximum: ProcessExecutionLimits,
    grant: ProcessExecutionLimits,
    requested: ProcessExecutionLimits
  ): Consequence[ProcessExecutionLimits] =
    for {
      _ <- maximum.requireFiniteC
      granted <- maximum.tightenC(grant)
      result <- granted.tightenC(requested)
    } yield result
}

final class ProcessProgramDefinition private (
  val capability: ProcessCapabilityId,
  val safeProgramIdentity: String,
  private[processexecution] val _executable_location: String,
  val fixedArguments: Vector[String],
  val argumentPolicy: ProcessArgumentPolicy,
  val maximumLimits: ProcessExecutionLimits,
  val allowedArtifacts: Set[ProcessArtifactName],
  val allowsWorkingDirectory: Boolean,
  val allowedInputFiles: Set[ProcessArtifactName],
  val allowedInputFilePaths: Map[ProcessArtifactName, WorkAreaRelativePath],
  val allowedResourceTrees: Map[ResourceTreeReference, ResourceTreeLimits],
  private[processexecution] val _environment: ProcessEnvironment,
  private[processexecution] val _sbt_metadata: Option[SbtProgramMetadata] = None,
  private[processexecution] val _git_metadata: Option[GitProgramMetadata] = None,
  private[processexecution] val _git_purpose_input: Boolean = false,
  private[processexecution] val _validation_check_metadata: Option[ValidationCheckProgramMetadata] = None,
  private[cncf] val _packaged_scala_tool: Boolean = false,
  private[processexecution] val _flutter_metadata: Option[FlutterProgramMetadata] = None,
  private[cncf] val _scala_tool_metadata: Option[ScalaToolProgramMetadata] = None
) {
  def validateRequestC(
    request: ProcessExecutionRequest,
    limits: ProcessExecutionLimits
  ): Consequence[Unit] =
    for {
      _ <- limits.requireFiniteC
      _ <- _sbt_metadata.fold(Consequence.unit)(_ => SbtExecutionAdmission.validateRequestC(request))
      _ <- _validation_check_metadata.fold(Consequence.unit)(_ => ValidationCheckExecutionAdmission.validateRequestC(request))
      _ <- _flutter_metadata.fold(Consequence.unit)(_ => FlutterExecutionAdmission.validateRequestC(request))
      _ <- _scala_tool_metadata.fold(Consequence.unit)(m => ScalaToolExecutionAdmission.validateRequestC(m, request))
      _ <- validateGitRequestC(request)
      _ <- argumentPolicy.validateC(request.arguments, limits)
      _ <- _validate_working_directory_c(request)
      _ <- _validate_artifacts_c(request)
      _ <- _validate_input_files_c(request, limits)
      _ <- _validate_managed_input_bytes_c(request, limits)
      _ <- _validate_input_c(request.input, limits)
      _ <- _validate_output_limits_c(request.outputs, limits)
    } yield ()

  private[processexecution] def validateGitRequestC(request: ProcessExecutionRequest): Consequence[Unit] =
    if (_git_metadata.exists(_.kind == GitOperationKind.CheckIgnore) &&
      request.input == ProcessExecutionInput.Bytes(GitProgramDefinition.ignoreInput(_git_metadata.get)))
      GitExecutionAdmission.validateRequestC(request.copy(input = ProcessExecutionInput.Empty))
    else if (_git_purpose_input) request.input match {
      case ProcessExecutionInput.Empty | ProcessExecutionInput.Bytes(_) =>
        GitExecutionAdmission.validateRequestC(request.copy(input = ProcessExecutionInput.Empty))
      case _ => GitProgramDefinition.invalidC
    } else _git_metadata.fold(Consequence.unit)(_ => GitExecutionAdmission.validateRequestC(request))

  private def _validate_working_directory_c(request: ProcessExecutionRequest): Consequence[Unit] =
    if (request.workingDirectory.nonEmpty && !allowsWorkingDirectory)
      Consequence.argumentPolicyViolation(
        "workingDirectory",
        "process.execution.working-directory",
        "absent for this capability",
        "requested"
      )
    else
      Consequence.unit

  private def _validate_artifacts_c(request: ProcessExecutionRequest): Consequence[Unit] = {
    val rejected = request.outputs.find(x => !allowedArtifacts.contains(x.name))
    rejected match {
      case Some(_) =>
        Consequence.argumentPolicyViolation(
          "outputs",
          "process.execution.artifact-policy",
          "registered artifact declaration",
          "unapproved"
        )
      case None => Consequence.unit
    }
  }

  def resolveResourceTreesC(
    request: ProcessExecutionRequest,
    grant: ProcessExecutionGrant
  ): Consequence[Vector[ProcessExecutionResourceTreeInput]] =
    request.resourceTrees.foldLeft(Consequence.success(Vector.empty[ProcessExecutionResourceTreeInput])) { (z, input) =>
      z.flatMap { inputs =>
        allowedResourceTrees.get(input.tree.reference) match {
          case Some(maximum) =>
            for {
              requested <- input.tree.tightenC(input.requestedLimits)
              programbounded <- requested.narrowC(maximum)
              grantlimits <- _grant_tree_limits_c(input.tree.reference, grant)
              grantbounded <- grantlimits.fold(Consequence.success(programbounded))(programbounded.narrowC)
            } yield inputs :+ ProcessExecutionResourceTreeInput.fromAdmitted(
              grantbounded,
              input.target,
              grantbounded.limits
            )
          case None =>
            Consequence.argumentPolicyViolation(
              "resourceTrees",
              "process.execution.resource-tree-policy",
              "runtime-declared resource tree",
              input.tree.reference.name
            )
        }
      }
    }

  private def _grant_tree_limits_c(
    reference: ResourceTreeReference,
    grant: ProcessExecutionGrant
  ): Consequence[Option[ResourceTreeLimits]] =
    if (grant.resourceTreeLimits.isEmpty)
      Consequence.success(None)
    else
      grant.resourceTreeLimits.get(reference).map(x => Consequence.success(Some(x))).getOrElse(
        Consequence.argumentPolicyViolation(
          "resourceTrees",
          "process.execution.resource-tree-grant",
          "grant-authorized resource tree",
          reference.name
        )
      )

  private def _validate_input_c(
    input: ProcessExecutionInput,
    limits: ProcessExecutionLimits
  ): Consequence[Unit] =
    input.knownByteCount match {
      case Some(value) if value > limits.stdinBytes.get =>
        Consequence.argumentLimitExceeded(
          "input",
          limits.stdinBytes.get,
          value,
          "process.execution.stdin"
        )
      case _ => Consequence.unit
    }

  private def _validate_input_files_c(
    request: ProcessExecutionRequest,
    limits: ProcessExecutionLimits
  ): Consequence[Unit] = {
    val rejected = request.inputFiles.find(x => !allowedInputFiles.contains(x.name))
    val misplaced = request.inputFiles.find { input =>
      allowedInputFilePaths.get(input.name).exists(_ != input.path)
    }
    rejected match {
      case Some(_) =>
        Consequence.argumentPolicyViolation(
          "inputFiles",
          "process.execution.input-file-policy",
          "registered input-file declaration",
          "unapproved"
        )
      case None => misplaced.fold(Consequence.unit) { _ =>
        Consequence.argumentPolicyViolation(
          "inputFiles",
          "process.execution.input-file-path-policy",
          "runtime-declared WorkArea path",
          "unapproved"
        )
      }
    }
  }

  private def _validate_managed_input_bytes_c(
    request: ProcessExecutionRequest,
    limits: ProcessExecutionLimits
  ): Consequence[Unit] = {
    val fixed = request.inputFiles.foldLeft(BigInt(0))((z, x) => z + BigInt(x.content.length))
    val trees = request.resourceTrees.foldLeft(BigInt(0))((z, x) => z + BigInt(x.tree.totalByteSize))
    val total = fixed + trees
    if (total > BigInt(limits.workAreaBytes.get))
      Consequence.argumentLimitExceeded(
        "resourceTrees",
        limits.workAreaBytes.get,
        total.longValue,
        "process.execution.workarea-bytes"
      )
    else
      Consequence.unit
  }

  private def _validate_output_limits_c(
    outputs: Vector[ProcessExecutionOutputDeclaration],
    limits: ProcessExecutionLimits
  ): Consequence[Unit] = {
    val declared = outputs.foldLeft(BigInt(0))((z, x) => z + BigInt(x.maximumBytes))
    val oversized = outputs.find(_.maximumBytes > limits.artifactBytes.get)
    if (outputs.length.toLong > limits.artifactCount.get)
      Consequence.argumentLimitExceeded(
        "outputs",
        limits.artifactCount.get,
        outputs.length.toLong,
        "process.execution.artifact-count"
      )
    else if (oversized.nonEmpty)
      Consequence.argumentLimitExceeded(
        "outputs.maximumBytes",
        limits.artifactBytes.get,
        oversized.get.maximumBytes,
        "process.execution.artifact-bytes"
      )
    else if (declared > BigInt(limits.workAreaBytes.get))
      Consequence.argumentLimitExceeded(
        "outputs.maximumBytes",
        limits.workAreaBytes.get,
        declared.longValue,
        "process.execution.workarea-bytes"
      )
    else
      Consequence.unit
  }
}

object ProcessProgramDefinition {
  private[processexecution] def markPackagedScalaTool(definition: ProcessProgramDefinition): ProcessProgramDefinition =
    new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
      definition._executable_location, definition.fixedArguments, definition.argumentPolicy,
      definition.maximumLimits, definition.allowedArtifacts, definition.allowsWorkingDirectory,
      definition.allowedInputFiles, definition.allowedInputFilePaths, definition.allowedResourceTrees,
      definition._environment, _packaged_scala_tool = true)

  /** Pre-effect V8 validation covers the complete fixed prefix and every declared template. */
  private[cncf] def validatePreparedArgumentsC(definition: ProcessProgramDefinition): Consequence[Unit] = {
    val fixed = definition.fixedArguments.map(ProcessArgumentSlot.Literal.apply)
    val templates = definition.argumentPolicy.permittedArgumentTemplates.toVector
    val vectors = if (templates.isEmpty) Vector(fixed) else templates.map(t => fixed ++ t.slots)
    vectors.foldLeft(Consequence.unit) { (prior, slots) => prior.flatMap { _ =>
      slots.foldLeft(Consequence.unit)((acc, slot) => acc.flatMap(_ => slot.validateC)).flatMap { _ =>
        val bytes = slots.foldLeft(0L) { (total, slot) => total + (slot match {
          case ProcessArgumentSlot.Literal(value) => value.getBytes("UTF-8").length.toLong
          case ProcessArgumentSlot.LowerHex(lengths, prefix, suffix) =>
            lengths.max.toLong + prefix.getBytes("UTF-8").length + suffix.getBytes("UTF-8").length
        }) }
        val limits = definition.maximumLimits
        if (limits.argumentCount.exists(_ < slots.size.toLong))
          Consequence.argumentLimitExceeded("arguments", limits.argumentCount.get, slots.size.toLong, "process.execution.argument-count")
        else if (limits.argumentBytes.exists(_ < bytes))
          Consequence.argumentLimitExceeded("arguments", limits.argumentBytes.get, bytes, "process.execution.argument-bytes")
        else Consequence.unit
      }
    } }
  }

  /** Attach semantic metadata only after the actual workspace has been admitted. */
  private[processexecution] def bindPrepared(
    definition: ProcessProgramDefinition,
    sbt: Option[SbtProgramMetadata] = None,
    git: Option[GitProgramMetadata] = None,
    check: Option[ValidationCheckProgramMetadata] = None,
    flutter: Option[FlutterProgramMetadata] = None,
    scalaTool: Option[ScalaToolProgramMetadata] = None
  ): ProcessProgramDefinition =
    new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
      definition._executable_location, definition.fixedArguments, definition.argumentPolicy,
      definition.maximumLimits, definition.allowedArtifacts, definition.allowsWorkingDirectory,
      definition.allowedInputFiles, definition.allowedInputFilePaths, definition.allowedResourceTrees,
      definition._environment, sbt, git, _validation_check_metadata = check, _flutter_metadata = flutter, _scala_tool_metadata = scalaTool)

  private val _safe_identity_pattern = "[a-z][a-z0-9-]{0,63}".r

  /** Rebind only already-tagged semantic definitions; all authority and limits are retained. */
  private[processexecution] def rebindWorkspace(
    definition: ProcessProgramDefinition,
    original: WorkspaceBinding,
    replacement: WorkspaceBinding
  ): ProcessProgramDefinition = {
    val sbt = definition._sbt_metadata.map(x => if (x.binding eq original) x.copy(binding = replacement) else x)
    val git = definition._git_metadata.map(x => if (x.binding eq original) x.copy(binding = replacement) else x)
    val check = definition._validation_check_metadata.map(x => if (x.binding eq original) x.copy(binding = replacement) else x)
    val flutter = definition._flutter_metadata.map(x => if (x.binding eq original) x.copy(binding = replacement) else x)
    val scalatool = definition._scala_tool_metadata.map(x => if (x.binding eq original) x.copy(binding = replacement, target = None, input = Vector.empty) else x)
    new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
      definition._executable_location, definition.fixedArguments, definition.argumentPolicy,
      definition.maximumLimits, definition.allowedArtifacts, definition.allowsWorkingDirectory,
      definition.allowedInputFiles, definition.allowedInputFilePaths, definition.allowedResourceTrees,
      definition._environment, sbt, git, definition._git_purpose_input, check,
      definition._packaged_scala_tool, flutter, scalatool)
  }

  private[processexecution] def withoutGitLazyFetch(definition: ProcessProgramDefinition): ProcessProgramDefinition =
    new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
      definition._executable_location, definition.fixedArguments, definition.argumentPolicy,
      definition.maximumLimits, definition.allowedArtifacts, definition.allowsWorkingDirectory,
      definition.allowedInputFiles, definition.allowedInputFilePaths, definition.allowedResourceTrees,
      new ProcessEnvironment(definition._environment.values.updated("GIT_NO_LAZY_FETCH", "1")),
      definition._sbt_metadata, definition._git_metadata, definition._git_purpose_input, definition._validation_check_metadata)

  /** Closed preparation available only after CommitSelected admission. */
  private[processexecution] def gitSelectionProbeC(
    definition: ProcessProgramDefinition
  ): Consequence[ProcessProgramDefinition] =
    _git_selected_metadata_c(definition).map { metadata =>
      val arguments = GitProgramDefinition.prefix ++ Vector("--literal-pathspecs", "diff", "--cached",
        "--no-ext-diff", "--no-textconv", "--no-renames", "--name-only", "-z", "HEAD", "--") ++
        metadata.selectedPaths.map(_.value)
      _git_selected_definition(definition, metadata, arguments)
    }

  private[processexecution] def gitSelectedWorktreeProbeC(
    definition: ProcessProgramDefinition,
    paths: Vector[GitPath]
  ): Consequence[ProcessProgramDefinition] = for {
    metadata <- _git_selected_metadata_c(definition)
    _ <- _validate_git_physical_paths_c(metadata, paths)
    arguments = GitProgramDefinition.prefix ++ Vector("--literal-pathspecs", "diff", "--quiet",
      "--no-ext-diff", "--no-textconv", "--") ++ paths.map(_.value)
  } yield _git_selected_definition(definition, metadata.copy(selectedPaths = paths), arguments)

  private[processexecution] def narrowGitSelectedCommitC(
    definition: ProcessProgramDefinition,
    paths: Vector[GitPath]
  ): Consequence[ProcessProgramDefinition] = for {
    metadata <- _git_selected_metadata_c(definition)
    _ <- _validate_git_physical_paths_c(metadata, paths)
  } yield _git_selected_definition(definition, metadata.copy(selectedPaths = paths),
    GitProgramDefinition.physicalCommitArguments(metadata, paths))

  private def _git_selected_metadata_c(definition: ProcessProgramDefinition): Consequence[GitProgramMetadata] =
    definition._git_metadata.filter(_.kind == GitOperationKind.CommitSelected)
      .map(Consequence.success).getOrElse(GitProgramDefinition.invalidC)

  private def _validate_git_physical_paths_c(metadata: GitProgramMetadata,
    paths: Vector[GitPath]): Consequence[Unit] =
    if (paths.nonEmpty && paths.size <= 256 && paths.distinct.size == paths.size &&
      paths.forall(path => path != null && GitPath.parseC(path.value).isSuccess &&
        metadata.selectedPaths.exists(scope => path == scope || path.value.startsWith(scope.value + "/"))))
      Consequence.unit
    else GitProgramDefinition.invalidC

  private def _git_selected_definition(definition: ProcessProgramDefinition, metadata: GitProgramMetadata,
    arguments: Vector[String]): ProcessProgramDefinition =
    new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
      definition._executable_location, arguments, ProcessArgumentPolicy(arguments),
      definition.maximumLimits, definition.allowedArtifacts, definition.allowsWorkingDirectory,
      definition.allowedInputFiles, definition.allowedInputFilePaths, definition.allowedResourceTrees,
      definition._environment, definition._sbt_metadata, Some(metadata))

  /** Only the admitted purpose owner can lower these closed finite Git steps. */
  private[processexecution] def gitPurposeStepC(definition: ProcessProgramDefinition,
    arguments: Vector[String], index: Option[String] = None): Consequence[ProcessProgramDefinition] = for {
    metadata <- definition._git_metadata.filter(value => GitPurposeCandidateExecution.isPurpose(value.kind) ||
      (GitManagedWorktreeExecution.isManaged(value.kind) &&
        GitManagedWorktreeExecution.admissibleStep(value.kind, arguments) && index.isEmpty))
      .map(Consequence.success).getOrElse(GitProgramDefinition.invalidC)
    environment <- ProcessEnvironment.fixedC(definition._environment.values ++ index.map("GIT_INDEX_FILE" -> _))
  } yield new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
    definition._executable_location, GitProgramDefinition.prefix ++ arguments,
    ProcessArgumentPolicy(GitProgramDefinition.prefix ++ arguments), definition.maximumLimits,
    definition.allowedArtifacts, false, Set.empty, Map.empty, Map.empty, environment,
    definition._sbt_metadata, Some(metadata), true)

  /** Derive only a narrower immutable TestOnly definition after actual grant lookup. */
  private[processexecution] def narrowSbtScenarioC(
    definition: ProcessProgramDefinition,
    scenario: Option[SbtScenarioSelection]
  ): Consequence[ProcessProgramDefinition] = scenario match {
    case None => Consequence.success(definition)
    case _ =>
      for {
        metadata <- definition._sbt_metadata.map(Consequence.success).getOrElse(
          Consequence.argumentPolicyViolation("scenario", "sbt.execution.scenario", "tagged TestOnly definition", "invalid"))
        _ <- SbtScenarioSelection.validateOptionC(scenario, metadata.operation)
        selection <- scenario.map(Consequence.success).getOrElse(
          Consequence.argumentPolicyViolation("scenario", "sbt.execution.scenario", "nonnull optional selection", "invalid"))
        _ <- if (metadata.testClasses.contains(selection.suiteClassName)) Consequence.unit else
          Consequence.argumentPolicyViolation("scenario", "sbt.execution.scenario-allowlist",
            "exact class in current host TestOnly allowlist", "unapproved")
        tokens = SbtScenarioParameters.renderArguments(selection.parameters)
        task = s"testOnly ${selection.suiteClassName} -- -t \"${selection.testName}\""
        arguments = definition.fixedArguments.dropRight(1) :+
          (if (tokens.isEmpty) task else task + " " + tokens.mkString(" "))
      } yield new ProcessProgramDefinition(
        definition.capability, definition.safeProgramIdentity, definition._executable_location,
        arguments, ProcessArgumentPolicy(arguments), definition.maximumLimits, definition.allowedArtifacts,
        definition.allowsWorkingDirectory, definition.allowedInputFiles, definition.allowedInputFilePaths,
        definition.allowedResourceTrees, definition._environment,
        Some(metadata.copy(testClasses = Vector(selection.suiteClassName), scenario = Some(selection))),
        definition._git_metadata)
  }

  private[processexecution] def narrowSbtSuitesC(
    definition: ProcessProgramDefinition,
    suiteclasses: Vector[String]
  ): Consequence[ProcessProgramDefinition] = for {
    _ <- SbtTestSelectionPolicy.validateC(SbtOperation.TestOnly, suiteclasses)
    metadata <- definition._sbt_metadata.filter(_.operation == SbtOperation.TestOnly)
      .map(Consequence.success).getOrElse(Consequence.configurationInvalid("Suite selection requires a typed TestOnly definition"))
    allowed = metadata.suitePackage match {
      case Some(prefix) => suiteclasses.forall(_.startsWith(prefix + "."))
      case None => suiteclasses.forall(metadata.testClasses.contains)
    }
    _ <- if (allowed) Consequence.unit else Consequence.argumentPolicyViolation(
      "suiteClasses", "sbt.execution.test-selection", "exact suite in the current host TestOnly scope", "unapproved")
    arguments = definition.fixedArguments.dropRight(1) ++ suiteclasses.map(name => s"testOnly $name")
    narrowed <- fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity, definition._executable_location,
      arguments, definition.maximumLimits, definition._environment.values, metadata.copy(testClasses = suiteclasses))
  } yield narrowed

  private[processexecution] def withSbtValidationBatchC(
    definition: ProcessProgramDefinition, tasks: Vector[String]
  ): Consequence[ProcessProgramDefinition] = {
    val arguments = definition.fixedArguments.dropRight(1) :+ (";" + tasks.mkString(";"))
    fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity, definition._executable_location,
      arguments, definition.maximumLimits, definition._environment.values, definition._sbt_metadata.get)
  }

  private[processexecution] def withSbtValidationModeC(
    definition: ProcessProgramDefinition, mode: String, provider: String
  ): Consequence[ProcessProgramDefinition] = {
    val arguments = definition.fixedArguments.dropRight(1) :+
      (definition.fixedArguments.last + s" \"-Dcncf.validation.mode=$mode\" \"-Dcncf.validation.provider=$provider\"")
    fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity, definition._executable_location,
      arguments, definition.maximumLimits, definition._environment.values, definition._sbt_metadata.get)
  }

  private[processexecution] def fromGitRuntimeC(
    capability: ProcessCapabilityId,
    safeProgramIdentity: String,
    executableLocation: String,
    fixedArguments: Vector[String],
    argumentPolicy: ProcessArgumentPolicy,
    maximumLimits: ProcessExecutionLimits,
    environment: Map[String, String],
    metadata: GitProgramMetadata
  ): Consequence[ProcessProgramDefinition] =
    fromRuntimeC(capability, safeProgramIdentity, executableLocation, fixedArguments,
      argumentPolicy, maximumLimits, Set.empty, environment = environment).map { definition =>
      new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
        definition._executable_location, definition.fixedArguments, definition.argumentPolicy,
        definition.maximumLimits, definition.allowedArtifacts, definition.allowsWorkingDirectory,
        definition.allowedInputFiles, definition.allowedInputFilePaths, definition.allowedResourceTrees,
        definition._environment, None, Some(metadata))
    }

  private[processexecution] def fromSbtRuntimeC(
    capability: ProcessCapabilityId,
    safeProgramIdentity: String,
    executableLocation: String,
    fixedArguments: Vector[String],
    maximumLimits: ProcessExecutionLimits,
    environment: Map[String, String],
    metadata: SbtProgramMetadata
  ): Consequence[ProcessProgramDefinition] =
    fromRuntimeC(
      capability, safeProgramIdentity, executableLocation, fixedArguments,
      ProcessArgumentPolicy(fixedArguments), maximumLimits, Set.empty, environment = environment
    ).map { definition =>
      new ProcessProgramDefinition(
        definition.capability, definition.safeProgramIdentity, definition._executable_location,
        definition.fixedArguments, definition.argumentPolicy, definition.maximumLimits,
        definition.allowedArtifacts, definition.allowsWorkingDirectory, definition.allowedInputFiles,
        definition.allowedInputFilePaths, definition.allowedResourceTrees, definition._environment,
        Some(metadata)
      )
    }

  private[processexecution] def fromValidationCheckRuntimeC(
    capability: ProcessCapabilityId,
    safeProgramIdentity: String,
    executableLocation: String,
    fixedArguments: Vector[String],
    maximumLimits: ProcessExecutionLimits,
    environment: Map[String, String],
    metadata: ValidationCheckProgramMetadata
  ): Consequence[ProcessProgramDefinition] =
    fromRuntimeC(capability, safeProgramIdentity, executableLocation, fixedArguments,
      ProcessArgumentPolicy(fixedArguments), maximumLimits, Set.empty, environment = environment).map { definition =>
      new ProcessProgramDefinition(definition.capability, definition.safeProgramIdentity,
        definition._executable_location, definition.fixedArguments, definition.argumentPolicy,
        definition.maximumLimits, definition.allowedArtifacts, definition.allowsWorkingDirectory,
        definition.allowedInputFiles, definition.allowedInputFilePaths, definition.allowedResourceTrees,
        definition._environment, _validation_check_metadata = Some(metadata))
    }

  /**
   * Creates a definition during trusted runtime assembly. Component and
   * provider behavior must submit only ProcessExecutionRequest values to an
   * already-installed admission service.
   */
  def fromRuntimeC(
    capability: ProcessCapabilityId,
    safeprogramidentity: String,
    executablelocation: String,
    fixedarguments: Vector[String],
    argumentpolicy: ProcessArgumentPolicy,
    maximumlimits: ProcessExecutionLimits,
    allowedartifacts: Set[ProcessArtifactName],
    allowsworkingdirectory: Boolean = false,
    allowedinputfiles: Set[ProcessArtifactName] = Set.empty,
    allowedinputfilepaths: Map[ProcessArtifactName, WorkAreaRelativePath] = Map.empty,
    allowedresourcetrees: Map[ResourceTreeReference, ResourceTreeLimits] = Map.empty,
    environment: Map[String, String] = Map.empty
  ): Consequence[ProcessProgramDefinition] = {
    val identity = Option(safeprogramidentity).map(_.trim.toLowerCase).getOrElse("")
    val executable = Option(executablelocation).map(_.trim).getOrElse("")
    for {
      _ <- _validate_identity_c(identity)
      _ <- _validate_executable_c(executable)
      _ <- _validate_argument_policy_c(fixedarguments, argumentpolicy)
      _ <- argumentpolicy.validateDeclarationC
      _ <- maximumlimits.requireFiniteC
      _ <- _validate_input_file_paths_c(allowedinputfiles, allowedinputfilepaths)
      _ <- _validate_resource_tree_limits_c(allowedresourcetrees)
      processenvironment <- ProcessEnvironment.fixedC(environment)
    } yield new ProcessProgramDefinition(
      capability,
      identity,
      executable,
      fixedarguments,
      argumentpolicy,
      maximumlimits,
      allowedartifacts,
      allowsworkingdirectory,
      allowedinputfiles,
      allowedinputfilepaths,
      allowedresourcetrees,
      processenvironment
    )
  }

  private def _validate_identity_c(value: String): Consequence[Unit] =
    value match {
      case _safe_identity_pattern() => Consequence.unit
      case _ => Consequence.argumentFormatError("safeProgramIdentity", "safe logical program identity", "invalid")
    }

  private def _validate_executable_c(value: String): Consequence[Unit] =
    if (value.nonEmpty && !value.exists(_.isControl))
      Consequence.unit
    else
      Consequence.argumentFormatError("runtimeExecutable", "runtime-owned executable location", "invalid")

  private def _validate_argument_policy_c(
    fixedarguments: Vector[String],
    argumentpolicy: ProcessArgumentPolicy
  ): Consequence[Unit] =
    if (argumentpolicy.fixedPrefix == fixedarguments)
      Consequence.unit
    else
      Consequence.argumentPolicyViolation(
        "argumentPolicy.fixedPrefix",
        "process.execution.argument-policy-prefix",
        "fixed prefix identical to the runtime-owned fixed arguments",
        "mismatch"
      )

  private def _validate_resource_tree_limits_c(
    trees: Map[ResourceTreeReference, ResourceTreeLimits]
  ): Consequence[Unit] =
    trees.values.foldLeft(Consequence.unit) { (z, limits) =>
      z.flatMap(_ => limits.validateC.map(_ => ()))
    }

  private def _validate_input_file_paths_c(
    files: Set[ProcessArtifactName],
    paths: Map[ProcessArtifactName, WorkAreaRelativePath]
  ): Consequence[Unit] =
    if (paths.keys.forall(files.contains))
      Consequence.unit
    else
      Consequence.argumentPolicyViolation(
        "allowedInputFilePaths",
        "process.execution.input-file-policy",
        "declared input-file name",
        "unapproved"
      )
}

final case class ProcessExecutionGrant(
  capability: ProcessCapabilityId,
  maximumLimits: ProcessExecutionLimits = ProcessExecutionLimits.empty,
  resourceTreeLimits: Map[ResourceTreeReference, ResourceTreeLimits] = Map.empty
)

/**
 * Runtime-installed admission for one component/provider execution scope.
 *
 * Component code submits a logical request. The runtime owns program
 * definitions and grants, and returns the only intent that may enter the
 * UnitOfWork Process Execution operation.
 */
final class ProcessExecutionAdmission private (
  policy: ProcessExecutionPolicy,
  private val grants: Map[ProcessCapabilityId, ProcessExecutionGrant],
  componentadmissions: Option[Map[org.goldenport.cncf.component.ComponentId, ProcessExecutionAdmission]] = None,
  private val _packaged: Map[ProcessCapabilityId, PackagedScalaToolBinding] = Map.empty,
  private val _unavailable_programs: Map[ProcessCapabilityId, String] = Map.empty
) {
  private[cncf] def rebindWorkspaceC(original: WorkspaceBinding,
    replacement: WorkspaceBinding): Consequence[ProcessExecutionAdmission] = for {
    rebound <- policy.rebindWorkspaceC(original, replacement)
    result <- componentadmissions match {
      case Some(values) => Consequence.success(new ProcessExecutionAdmission(rebound, Map.empty,
        Some(values.map { case (owner, admission) =>
          owner -> new ProcessExecutionAdmission(rebound, admission.grants,
            _packaged = admission._packaged, _unavailable_programs = admission._unavailable_programs)
        })))
      case None => Consequence.success(new ProcessExecutionAdmission(rebound, grants,
        _packaged = _packaged, _unavailable_programs = _unavailable_programs))
    }
  } yield result

  private[cncf] def packagedScalaToolExclusions: Set[String] = policy.capabilityNames

  private[cncf] def declaredProgramNames: Set[String] = policy.capabilityNames

  private[cncf] def withPackagedProgramsC(
    owner: org.goldenport.cncf.component.ComponentId,
    programs: Vector[ProcessProgramDefinition],
    disabled: Set[ProcessCapabilityId],
    unavailable: Map[ProcessCapabilityId, String] = Map.empty
  ): Consequence[ProcessExecutionAdmission] = componentadmissions match {
    case None =>
      Consequence.configurationInvalid("Packaged programs require component-scoped process admission")
    case Some(existing) =>
      val added = programs.filterNot(program =>
        disabled(program.capability) || policy.capabilityNames(program.capability.value))
      policy.withProgramsC(added).map { merged =>
        val previous = existing.get(owner)
        val newgrants = added.map(program => program.capability -> ProcessExecutionGrant(program.capability)).toMap
        val updated = existing.map { case (component, admission) =>
          component -> new ProcessExecutionAdmission(merged, admission.grants,
            _packaged = admission._packaged, _unavailable_programs = admission._unavailable_programs)
        }
        val ownergrants = previous.map(_.grants).getOrElse(Map.empty) -- disabled
        val ownerpackaged = previous.map(_._packaged).getOrElse(Map.empty) -- disabled
        val previouslyunavailable = previous.map(_._unavailable_programs).getOrElse(Map.empty) -- disabled -- newgrants.keySet
        val admitowner = new ProcessExecutionAdmission(merged, ownergrants ++ newgrants,
          _packaged = ownerpackaged, _unavailable_programs = previouslyunavailable ++ unavailable)
        new ProcessExecutionAdmission(merged, Map.empty, Some(updated.updated(owner, admitowner)))
      }
  }

  private[cncf] def withPackagedScalaToolsC(
    owner: org.goldenport.cncf.component.ComponentId,
    bindings: Vector[PackagedScalaToolBinding]
  ): Consequence[ProcessExecutionAdmission] =
    if (bindings.isEmpty) Consequence.success(this)
    else componentadmissions match {
      case None => Consequence.configurationInvalid("Packaged Scala tools require component-scoped process admission")
      case Some(existing) =>
        val definitions = bindings.flatMap(_.program)
        val bycapability = bindings.iterator.map(binding => binding.capability -> binding).toMap
        if (bycapability.size != bindings.size || bindings.exists(binding => policy.capabilityNames(binding.capability.value)))
          Consequence.configurationInvalid("Packaged Scala tool conflicts with an existing runtime capability")
        else policy.withProgramsC(definitions).map { merged =>
          val updated = existing.map { case (component, admission) =>
            component -> new ProcessExecutionAdmission(merged, admission.grants,
              _packaged = admission._packaged, _unavailable_programs = admission._unavailable_programs)
          }
          val previous = updated.get(owner).map(_.grants).getOrElse(Map.empty)
          val added = bycapability.keysIterator.map(id => id -> ProcessExecutionGrant(id)).toMap
          new ProcessExecutionAdmission(merged, Map.empty, Some(updated.updated(owner,
            new ProcessExecutionAdmission(merged, previous ++ added, _packaged = bycapability,
              _unavailable_programs = existing.get(owner).map(_._unavailable_programs).getOrElse(Map.empty)))))
        }
    }

  private[cncf] def candidateObservationC(original: WorkspaceBinding,
    replacement: WorkspaceBinding): Consequence[ProcessExecutionAdmission] = for {
    rebound <- policy.candidateObservationC(original, replacement)
    result <- componentadmissions match {
      case Some(values) => ProcessExecutionAdmission.forComponentsC(rebound,
        values.map { case (owner, admission) => owner -> admission.grants.values.toVector })
      case None => ProcessExecutionAdmission.createC(rebound, grants.values.toVector)
    }
  } yield result

  private[cncf] def candidateRecoveryC(source: WorkspaceBinding, original: WorkspaceBinding,
    replacement: WorkspaceBinding, validation: Boolean): Consequence[ProcessExecutionAdmission] = for {
    selected <- policy.candidateRecoveryC(source, original, replacement, validation)
    result <- componentadmissions match {
      case Some(values) => ProcessExecutionAdmission.forComponentsC(selected,
        values.map { case (owner, admission) => owner -> admission.grants.values.toVector })
      case None => ProcessExecutionAdmission.createC(selected, grants.values.toVector)
    }
  } yield result

  private[cncf] def admitValidationCheckForScopeC(
    scope: ScopeContext,
    binding: WorkspaceBinding,
    checkIdentity: ValidationCheckId
  ): Consequence[ResolvedProcessExecution] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    admission <- componentadmissions.flatMap(_.get(owner)).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation("validationCheck", "validation-check.execution.component-grant", "actual component validation check capability grant", "unapproved"))
    definition <- policy.validationCheckDefinitionC(binding, checkIdentity)
    grant <- admission._grant_c(definition.capability)
    execution <- policy.resolveValidationCheckC(definition, grant)
  } yield execution

  private[cncf] def admitGitForScopeC(
    scope: ScopeContext,
    binding: WorkspaceBinding,
    operation: GitOperation[?],
    selection: Option[GitSelectionParameters] = None
  ): Consequence[ResolvedProcessExecution] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    admission <- componentadmissions.flatMap(_.get(owner)).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation("git", "git.execution.component-grant", "actual component Git capability grant", "unapproved"))
    definition <- if (selection.isEmpty) policy.gitDefinitionC(binding, operation.kind, operation.selectionIdOption)
      else policy.gitSelectionDefinitionC(binding, operation.kind, operation.selectionIdOption)
    grant <- admission._grant_c(definition.capability)
    installLimits <- if (selection.nonEmpty && (operation.kind == GitOperationKind.CommitSelected || GitPurposeCandidateExecution.isPurpose(operation.kind))) for {
      install <- policy.gitDefinitionC(binding, GitOperationKind.InstallCheckpoint, None)
      installGrant <- admission._grant_c(install.capability)
      limits <- ProcessExecutionLimits.effectiveC(install.maximumLimits, installGrant.maximumLimits, ProcessExecutionLimits.empty)
    } yield Some(limits) else Consequence.success(Option.empty[ProcessExecutionLimits])
    narrowed <- selection.fold(Consequence.success(definition))(GitProgramDefinition.selectC(definition, operation, _))
    arguments <- GitProgramDefinition.typedArgumentsC(operation, narrowed._git_metadata.get)
    admitted <- policy.resolveGitC(narrowed, grant, arguments)
    execution = installLimits.fold(admitted)(limits => admitted.copy(
      effectiveLimits = GitProgramDefinition.intersectLimits(admitted.effectiveLimits, limits)))
  } yield execution

  private[cncf] def admitScalaToolForScopeC(scope: ScopeContext, binding: WorkspaceBinding,
    target: ScalaToolTarget, operation: ScalaToolOperation): Consequence[ResolvedProcessExecution] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    admission <- componentadmissions.flatMap(_.get(owner)).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.component-grant", "actual component capability grant", "unapproved"))
    definition <- policy.scalaToolDefinitionC(binding, target.profile, operation)
    grant <- admission._grant_c(definition.capability)
    narrowed <- ScalaToolProgramDefinition.specializeC(definition, target)
    result <- policy.resolveScalaToolC(narrowed, grant)
  } yield result

  private[cncf] def authorizeScalaToolRestoreC(scope: ScopeContext, binding: WorkspaceBinding,
    target: ScalaToolTarget, operation: ScalaToolOperation): Consequence[Unit] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    admission <- componentadmissions.flatMap(_.get(owner)).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.component-grant", "actual component capability grant", "unapproved"))
    definition <- policy.scalaToolDefinitionC(binding, target.profile, operation)
    _ <- admission._grant_c(definition.capability)
  } yield ()

  /** Semantic admission requires actual component grants, including for single-scope test services. */
  private[cncf] def admitFlutterForScopeC(scope: ScopeContext, binding: WorkspaceBinding,
    target: FlutterTarget, operation: FlutterOperation): Consequence[ResolvedProcessExecution] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    admission <- componentadmissions.flatMap(_.get(owner)).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation("flutter", "flutter.execution.component-grant", "actual component capability grant", "unapproved"))
    definition <- policy.flutterDefinitionC(binding, target.profile, operation)
    grant <- admission._grant_c(definition.capability)
    narrowed <- FlutterProgramDefinition.specializeC(definition, target, operation)
    result <- policy.resolveFlutterC(narrowed, grant)
  } yield result

  private[cncf] def admitSbtForScopeC(
    scope: ScopeContext,
    binding: WorkspaceBinding,
    operation: SbtOperation,
    scenario: Option[SbtScenarioSelection] = None
  ): Consequence[ResolvedProcessExecution] = admitSbtForScopeC(scope, binding, operation, scenario, None)

  private[cncf] def admitSbtForScopeC(
    scope: ScopeContext,
    binding: WorkspaceBinding,
    operation: SbtOperation,
    scenario: Option[SbtScenarioSelection],
    suiteclasses: Option[Vector[String]]
  ): Consequence[ResolvedProcessExecution] =
    for {
      owner <- WorkspaceExecutionAdmission.componentIdC(scope)
      admission <- componentadmissions.flatMap(_.get(owner)).map(Consequence.success).getOrElse(
        Consequence.argumentPolicyViolation(
          "sbt", "sbt.execution.component-grant", "actual component build capability grant", "unapproved"
        )
      )
      definition <- policy.sbtDefinitionC(binding, operation)
      grant <- admission._grant_c(definition.capability)
      narrowed <- suiteclasses match {
        case Some(classes) => ProcessProgramDefinition.narrowSbtSuitesC(definition, classes)
        case None => ProcessProgramDefinition.narrowSbtScenarioC(definition, scenario)
      }
      execution <- policy.resolveSbtC(narrowed, grant)
    } yield execution

  private[cncf] def admitForScopeC(
    scope: ScopeContext,
    request: ProcessExecutionRequest
  ): Consequence[ResolvedProcessExecution] = componentadmissions match {
    case None => admitC(request)
    case Some(admissions) =>
      def _owner_(current: ScopeContext): Option[org.goldenport.cncf.component.ComponentId] = current match {
        case context: org.goldenport.cncf.component.Component.Context => Some(context.component.componentId)
        case _ => current.parent.flatMap(_owner_)
      }
      Option(scope).flatMap(_owner_).flatMap(admissions.get).fold[Consequence[ResolvedProcessExecution]](
        Consequence.argumentPolicyViolation("capability", "process.execution.component-grant",
          "runtime-authorized component execution scope", "unapproved")
      )(_.admitC(request))
  }

  def admitC(request: ProcessExecutionRequest): Consequence[ResolvedProcessExecution] =
    for {
      grant <- _grant_c(request.capability)
      _ <- _packaged.get(request.capability).fold(Consequence.unit)(binding =>
        request.validateC.flatMap(_ => binding.validateRequestC(request)))
      execution <- policy.resolveC(request, grant)
    } yield execution

  private def _grant_c(capability: ProcessCapabilityId): Consequence[ProcessExecutionGrant] =
    grants.get(capability).map(Consequence.success).getOrElse(_unavailable_programs.get(capability) match {
      case Some(reason) => Consequence.serviceUnavailable(reason)
      case None => Consequence.argumentPolicyViolation(
        "capability",
        "process.execution.capability-grant",
        "runtime-installed capability grant",
        capability.print
      )
    })
}

object ProcessExecutionAdmission {
  /** Host runtime grants are selected by the actual Component.Context, not a scope label. */
  private[cncf] def forComponentsC(
    policy: ProcessExecutionPolicy,
    grants: Map[org.goldenport.cncf.component.ComponentId, Vector[ProcessExecutionGrant]]
  ): Consequence[ProcessExecutionAdmission] =
    grants.foldLeft(Consequence.success(Map.empty[org.goldenport.cncf.component.ComponentId, ProcessExecutionAdmission])) {
      case (acc, (owner, values)) => for {
        installed <- acc
        admission <- createC(policy, values)
      } yield installed.updated(owner, admission)
    }.map(admissions => new ProcessExecutionAdmission(policy, Map.empty, Some(admissions)))

  def createC(
    policy: ProcessExecutionPolicy,
    grants: Vector[ProcessExecutionGrant]
  ): Consequence[ProcessExecutionAdmission] = {
    val capabilities = grants.map(_.capability)
    if (capabilities.distinct.size != capabilities.size)
      Consequence.argumentPolicyViolation(
        "grants",
        "process.execution.capability-grant",
        "unique capability grants",
        "duplicate"
      )
    else
      grants.foldLeft(Consequence.unit) { (z, grant) =>
        z.flatMap { _ =>
          grant.maximumLimits.validateOptionalC.flatMap { _ =>
            grant.resourceTreeLimits.values.foldLeft(Consequence.unit) { (zz, limits) =>
              zz.flatMap(_ => limits.validateC.map(_ => ()))
            }
          }
        }
      }.map(_ => new ProcessExecutionAdmission(policy, grants.map(x => x.capability -> x).toMap))
  }

  /** Resolved requests are values a caller can copy. Rebuild the packaged
    * admission for the actual component before the UoW owns a WorkArea. */
  private[cncf] def revalidatePackagedScalaToolC(
    scope: ScopeContext, execution: ResolvedProcessExecution
  ): Consequence[ResolvedProcessExecution] =
    resolveC(scope, execution.request).flatMap { selected =>
      if ((selected.definition eq execution.definition) && selected.definition._packaged_scala_tool)
        Consequence.success(selected)
      else Consequence.argumentPolicyViolation("capability", "process.execution.packaged-scala-tool",
        "the current component's resolved packaged recipe", "unapproved")
    }

  def resolveC(
    scope: ScopeContext,
    request: ProcessExecutionRequest
  ): Consequence[ResolvedProcessExecution] =
    scope.processExecutionAdmissionOption
      .map(_.admitForScopeC(scope, request))
      .getOrElse(Consequence.serviceUnavailable("Process Execution admission is not configured"))
}

final case class ProcessExecutionRequest(
  capability: ProcessCapabilityId,
  arguments: Vector[String] = Vector.empty,
  input: ProcessExecutionInput = ProcessExecutionInput.Empty,
  workingDirectory: Option[WorkAreaRelativePath] = None,
  outputs: Vector[ProcessExecutionOutputDeclaration] = Vector.empty,
  requestedLimits: ProcessExecutionLimits = ProcessExecutionLimits.empty,
  inputFiles: Vector[ProcessExecutionInputFile] = Vector.empty,
  resourceTrees: Vector[ProcessExecutionResourceTreeInput] = Vector.empty
) {
  def validateC: Consequence[Unit] =
    for {
      _ <- _validate_arguments_c(arguments)
      _ <- _validate_input_files_c(inputFiles)
      _ <- _validate_resource_trees_c(resourceTrees)
      _ <- _validate_outputs_c(outputs)
      _ <- _validate_input_output_paths_c(inputFiles, resourceTrees, workingDirectory, outputs)
      _ <- requestedLimits.validateOptionalC
    } yield ()

  private def _validate_arguments_c(arguments: Vector[String]): Consequence[Unit] =
    if (arguments.forall(x => x != null && !x.contains('\u0000')))
      Consequence.unit
    else
      Consequence.argumentFormatError("arguments", "non-null argument vector without NUL", "invalid")

  private def _validate_outputs_c(outputs: Vector[ProcessExecutionOutputDeclaration]): Consequence[Unit] = {
    val names = outputs.map(_.name)
    val paths = outputs.map(_.path)
    if (names.distinct.size != names.size)
      Consequence.argumentPolicyViolation("outputs", "process.execution.artifact-policy", "unique artifact names", "duplicate")
    else if (paths.distinct.size != paths.size)
      Consequence.argumentPolicyViolation("outputs", "process.execution.artifact-policy", "unique artifact paths", "duplicate")
    else
      Consequence.unit
  }

  private def _validate_input_files_c(files: Vector[ProcessExecutionInputFile]): Consequence[Unit] = {
    val names = files.map(_.name)
    val paths = files.map(_.path)
    if (names.distinct.size != names.size)
      Consequence.argumentPolicyViolation("inputFiles", "process.execution.input-file-policy", "unique input-file names", "duplicate")
    else if (paths.distinct.size != paths.size)
      Consequence.argumentPolicyViolation("inputFiles", "process.execution.input-file-policy", "unique input-file paths", "duplicate")
    else
      Consequence.unit
  }

  private def _validate_resource_trees_c(
    trees: Vector[ProcessExecutionResourceTreeInput]
  ): Consequence[Unit] = {
    val references = trees.map(_.tree.reference)
    val targets = trees.map(_.target)
    if (references.distinct.size != references.size)
      Consequence.argumentPolicyViolation("resourceTrees", "process.execution.resource-tree-policy", "unique tree references", "duplicate")
    else if (_has_overlapping_paths(targets.map(_.value)))
      Consequence.argumentPolicyViolation("resourceTrees", "process.execution.resource-tree-policy", "non-overlapping WorkArea targets", "collision")
    else
      Consequence.unit
  }

  private def _validate_input_output_paths_c(
    files: Vector[ProcessExecutionInputFile],
    trees: Vector[ProcessExecutionResourceTreeInput],
    workingdirectory: Option[WorkAreaRelativePath],
    outputs: Vector[ProcessExecutionOutputDeclaration]
  ): Consequence[Unit] = {
    val outputpaths = outputs.map { output =>
      workingdirectory.fold(output.path.value)(directory => s"${directory.value}/${output.path.value}")
    }.toSet
    val inputpaths = files.map(_.path.value)
    val treepaths = trees.map(_.target.value)
    if (files.exists(file => outputpaths.contains(file.path.value)))
      Consequence.argumentPolicyViolation(
        "inputFiles",
        "process.execution.input-file-policy",
        "input paths distinct from declared output paths",
        "collision"
      )
    else if (treepaths.exists(target => inputpaths.exists(_path_overlap(_, target))))
      Consequence.argumentPolicyViolation(
        "resourceTrees",
        "process.execution.resource-tree-policy",
        "tree targets distinct from fixed input paths",
        "collision"
      )
    else if (treepaths.exists(target => outputpaths.exists(_path_overlap(_, target))))
      Consequence.argumentPolicyViolation(
        "resourceTrees",
        "process.execution.resource-tree-policy",
        "tree targets distinct from declared output paths",
        "collision"
      )
    else
      Consequence.unit
  }

  private def _path_overlap(left: String, right: String): Boolean =
    left == right || left.startsWith(s"${right}/") || right.startsWith(s"${left}/")

  private def _has_overlapping_paths(paths: Vector[String]): Boolean =
    paths.indices.exists { index =>
      paths.drop(index + 1).exists(_path_overlap(paths(index), _))
    }
}

final case class ResolvedProcessExecution(
  request: ProcessExecutionRequest,
  definition: ProcessProgramDefinition,
  effectiveLimits: ProcessExecutionLimits
) {
  def effectiveArguments: Vector[String] =
    definition.fixedArguments ++ request.arguments
}

final class ProcessExecutionPolicy private (
  private val _definitions: Map[ProcessCapabilityId, ProcessProgramDefinition]
) {
  private[processexecution] def capabilityNames: Set[String] =
    _definitions.keySet.map(_.value)

  private[processexecution] def withProgramsC(
    definitions: Vector[ProcessProgramDefinition]
  ): Consequence[ProcessExecutionPolicy] =
    ProcessExecutionPolicy.createC(_definitions.values.toVector ++ definitions)

  private[processexecution] def rebindWorkspaceC(original: WorkspaceBinding,
    replacement: WorkspaceBinding): Consequence[ProcessExecutionPolicy] =
    if (original == null || replacement == null || original.workspaceId != replacement.workspaceId)
      Consequence.configurationInvalid("Candidate binding must retain the eligible workspace identity")
    else ProcessExecutionPolicy.createC(_definitions.values.toVector.map(
      ProcessProgramDefinition.rebindWorkspace(_, original, replacement)))

  private[processexecution] def candidateObservationC(original: WorkspaceBinding,
    replacement: WorkspaceBinding): Consequence[ProcessExecutionPolicy] = {
    val definitions = _definitions.values.filter(_._git_metadata.exists(x =>
      (x.binding eq original) && Set(GitOperationKind.Root, GitOperationKind.Head).contains(x.kind))).toVector
    if (original == null || replacement == null || original.workspaceId != replacement.workspaceId ||
      definitions.size != 2)
      Consequence.serviceUnavailable("Candidate Git root and head observation capabilities are not configured")
    else ProcessExecutionPolicy.createC(definitions.map(
      ProcessProgramDefinition.rebindWorkspace(_, original, replacement)))
  }

  private[processexecution] def candidateRecoveryC(source: WorkspaceBinding, original: WorkspaceBinding,
    replacement: WorkspaceBinding, validation: Boolean): Consequence[ProcessExecutionPolicy] = {
    val sourceprobes = Set(GitOperationKind.Root, GitOperationKind.RepositoryDirectories, GitOperationKind.Worktrees)
    val candidateprobes = Set(GitOperationKind.Root, GitOperationKind.RepositoryDirectories, GitOperationKind.Head,
      GitOperationKind.Tree, GitOperationKind.CandidateIndexLinks, GitOperationKind.CandidateIndexChanges,
      GitOperationKind.CandidateFilters, GitOperationKind.CandidateStatus)
    val definitions = _definitions.values.filter { definition =>
      definition._git_metadata.exists { git =>
        ((git.binding eq source) && sourceprobes.contains(git.kind)) ||
          ((git.binding eq original) && (candidateprobes.contains(git.kind) ||
            (validation && git.kind.permission == WorkspacePermission.ReadOnly)))
      } || (validation && definition._sbt_metadata.exists { sbt =>
        (sbt.binding eq original) && sbt.operation != SbtOperation.PublishLocal && sbt.operation != SbtOperation.ScopedPublish
      }) || (validation && definition._validation_check_metadata.exists(x => x.binding eq original)) ||
        (validation && definition._scala_tool_metadata.exists(x => x.binding eq original))
    }.toVector
    ProcessExecutionPolicy.createC(definitions.map { definition =>
      val rebound = ProcessProgramDefinition.rebindWorkspace(definition, original, replacement)
      if (rebound._git_metadata.nonEmpty) ProcessProgramDefinition.withoutGitLazyFetch(rebound) else rebound
    })
  }

  def resolveC(
    request: ProcessExecutionRequest,
    grant: ProcessExecutionGrant
  ): Consequence[ResolvedProcessExecution] =
    for {
      definition <- _definition_c(request.capability)
      _ <- if (definition._sbt_metadata.isEmpty) Consequence.unit else
        Consequence.argumentPolicyViolation(
          "capability", "sbt.execution.semantic-only", "protected typed SBT admission", "generic request"
        )
      _ <- if (definition._git_metadata.isEmpty) Consequence.unit else
        Consequence.argumentPolicyViolation(
          "capability", "git.execution.semantic-only", "protected typed Git admission", "generic request")
      _ <- if (definition._validation_check_metadata.isEmpty) Consequence.unit else
        Consequence.argumentPolicyViolation(
          "capability", "validation-check.execution.semantic-only", "protected typed validation check admission", "generic request")
      _ <- if (definition._flutter_metadata.isEmpty) Consequence.unit else
        Consequence.argumentPolicyViolation("capability", "flutter.execution.semantic-only", "protected typed Flutter admission", "generic request")
      _ <- if (definition._scala_tool_metadata.isEmpty) Consequence.unit else
        Consequence.argumentPolicyViolation("capability", "scala-tool.execution.semantic-only", "protected typed Scala tool admission", "generic request")
      execution <- _resolve_c(request, grant, definition)
    } yield execution

  private[processexecution] def validationCheckDefinitionC(
    binding: WorkspaceBinding,
    checkIdentity: ValidationCheckId
  ): Consequence[ProcessProgramDefinition] = {
    val definitions = _definitions.values.filter(_._validation_check_metadata.exists(x =>
      (x.binding eq binding) && x.checkIdentity == checkIdentity)).toVector
    definitions match {
      case Vector(definition) => Consequence.success(definition)
      case _ => Consequence.argumentPolicyViolation("validationCheck", "validation-check.execution.program-definition",
        "one definition for the same admitted binding and exact check identity", "unavailable")
    }
  }

  private[processexecution] def resolveValidationCheckC(
    definition: ProcessProgramDefinition,
    grant: ProcessExecutionGrant
  ): Consequence[ResolvedProcessExecution] =
    _resolve_c(ProcessExecutionRequest(definition.capability, arguments = Vector.empty), grant, definition)

  private[processexecution] def sbtDefinitionC(
    binding: WorkspaceBinding,
    operation: SbtOperation
  ): Consequence[ProcessProgramDefinition] = {
    val definitions = _definitions.values.filter(_._sbt_metadata.exists(x =>
      x.binding.workspaceId == binding.workspaceId && x.operation == operation
    )).toVector
    definitions match {
      case Vector(definition) if definition._sbt_metadata.exists(x => x.binding eq binding) =>
        Consequence.success(definition)
      case _ => Consequence.argumentPolicyViolation(
        "sbt", "sbt.execution.program-definition", "one definition for the same admitted binding and operation", "unavailable"
      )
    }
  }

  private[processexecution] def scalaToolDefinitionC(binding: WorkspaceBinding, profile: String,
    operation: ScalaToolOperation): Consequence[ProcessProgramDefinition] =
    _definitions.values.filter(_._scala_tool_metadata.exists(x => (x.binding eq binding) &&
      x.declaration.profile == profile && x.declaration.operation == operation)).toVector match {
      case Vector(definition) => Consequence.success(definition)
      case _ => Consequence.argumentPolicyViolation("scalaTool", "scala-tool.execution.program-definition",
        "one definition for the admitted workspace, profile and operation", "unavailable")
    }

  private[processexecution] def resolveScalaToolC(definition: ProcessProgramDefinition,
    grant: ProcessExecutionGrant): Consequence[ResolvedProcessExecution] =
    _resolve_c(ProcessExecutionRequest(definition.capability,
      input = if (definition._scala_tool_metadata.get.declaration.operation.usesProvisionedLauncher) ProcessExecutionInput.Empty
        else ProcessExecutionInput.Bytes(definition._scala_tool_metadata.get.input)), grant, definition)

  private[processexecution] def flutterDefinitionC(binding: WorkspaceBinding, profile: String,
    operation: FlutterOperation): Consequence[ProcessProgramDefinition] = {
    val found = _definitions.values.filter(_._flutter_metadata.exists(x =>
      (x.binding eq binding) && x.profile == profile && x.operation == operation)).toVector
    found match {
      case Vector(definition) => Consequence.success(definition)
      case _ => Consequence.argumentPolicyViolation("flutter", "flutter.execution.program-definition",
        "one definition for the admitted workspace, profile and operation", "unavailable")
    }
  }

  private[processexecution] def resolveFlutterC(definition: ProcessProgramDefinition,
    grant: ProcessExecutionGrant): Consequence[ResolvedProcessExecution] =
    _resolve_c(ProcessExecutionRequest(definition.capability, arguments = Vector.empty), grant, definition).flatMap { resolved =>
      ProcessArgumentPolicy(Vector.empty, permittedArgumentVectors = Set(resolved.effectiveArguments))
        .validateC(resolved.effectiveArguments, resolved.effectiveLimits).map(_ => resolved)
    }

  private[processexecution] def resolveSbtC(
    definition: ProcessProgramDefinition,
    grant: ProcessExecutionGrant
  ): Consequence[ResolvedProcessExecution] =
    _resolve_c(ProcessExecutionRequest(definition.capability, arguments = Vector.empty), grant, definition)

  private[processexecution] def gitDefinitionC(
    binding: WorkspaceBinding,
    kind: GitOperationKind,
    selectionId: Option[GitSelectionId]
  ): Consequence[ProcessProgramDefinition] = {
    val definitions = _definitions.values.filter(_._git_metadata.exists(x =>
      x.binding.workspaceId == binding.workspaceId && x.kind == kind && x.selectionId == selectionId)).toVector
    definitions match {
      case Vector(definition) if definition._git_metadata.exists(x => x.binding eq binding) => Consequence.success(definition)
      case _ => Consequence.argumentPolicyViolation("git", "git.execution.program-definition",
        "one definition for the same admitted binding, operation and selection", "unavailable")
    }
  }

  /** An existing fixed stage definition is authoritative even when admission
    * refuses it. Only absence permits the established repository-wide route.
    */
  private[processexecution] def gitSelectionDefinitionC(
    binding: WorkspaceBinding,
    kind: GitOperationKind,
    selectionId: Option[GitSelectionId]
  ): Consequence[ProcessProgramDefinition] = {
    val fixedstage = (kind == GitOperationKind.StageSelected || kind == GitOperationKind.StageSelectedAll) &&
      _definitions.values.exists(_._git_metadata.exists(x =>
        x.binding.workspaceId == binding.workspaceId && x.kind == kind && x.selectionId == selectionId))
    if (fixedstage) gitDefinitionC(binding, kind, selectionId)
    else gitDefinitionC(binding, GitProgramDefinition.selectedBaseKind(kind), None)
  }

  private[processexecution] def resolveGitC(
    definition: ProcessProgramDefinition,
    grant: ProcessExecutionGrant,
    typedArguments: Vector[String]
  ): Consequence[ResolvedProcessExecution] =
    _resolve_c(ProcessExecutionRequest(definition.capability, arguments = typedArguments), grant, definition)

  private def _resolve_c(
    request: ProcessExecutionRequest,
    grant: ProcessExecutionGrant,
    definition: ProcessProgramDefinition
  ): Consequence[ResolvedProcessExecution] =
    for {
      _ <- request.validateC
      _ <- _validate_grant_c(request.capability, grant)
      effective <- ProcessExecutionLimits.effectiveC(
        definition.maximumLimits,
        grant.maximumLimits,
        request.requestedLimits
      )
      trees <- definition.resolveResourceTreesC(request, grant)
      admittedrequest = request.copy(resourceTrees = trees)
      _ <- definition.validateRequestC(admittedrequest, effective)
    } yield ResolvedProcessExecution(admittedrequest, definition, effective)

  private def _definition_c(capability: ProcessCapabilityId): Consequence[ProcessProgramDefinition] =
    _definitions.get(capability).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation(
        "capability",
        "process.execution.program-definition",
        "registered process capability",
        capability.print
      )
    )

  private def _validate_grant_c(
    capability: ProcessCapabilityId,
    grant: ProcessExecutionGrant
  ): Consequence[Unit] =
    if (grant.capability == capability)
      grant.maximumLimits.validateOptionalC.flatMap { _ =>
        grant.resourceTreeLimits.values.foldLeft(Consequence.unit) { (z, limits) =>
          z.flatMap(_ => limits.validateC.map(_ => ()))
        }
      }
    else
      Consequence.argumentPolicyViolation(
        "capability",
        "process.execution.capability-grant",
        capability.print,
        grant.capability.print
      )
}

object ProcessExecutionPolicy {
  def createC(
    definitions: Vector[ProcessProgramDefinition]
  ): Consequence[ProcessExecutionPolicy] = {
    val capabilities = definitions.map(_.capability)
    val sbtkeys = definitions.flatMap(_._sbt_metadata.map(x => x.binding.workspaceId -> x.operation))
    val gitkeys = definitions.flatMap(_._git_metadata.map(x => (x.binding.workspaceId, x.kind, x.selectionId)))
    val checkkeys = definitions.flatMap(_._validation_check_metadata.map(x => x.binding.workspaceId -> x.checkIdentity))
    val flutterkeys = definitions.flatMap(_._flutter_metadata.map(x => (x.binding.workspaceId, x.profile, x.operation)))
    if (capabilities.distinct.size != capabilities.size)
      Consequence.argumentPolicyViolation(
        "definitions",
        "process.execution.program-definition",
        "unique capability definitions",
        "duplicate"
      )
    else if (sbtkeys.distinct.size != sbtkeys.size)
      Consequence.argumentPolicyViolation(
        "definitions", "sbt.execution.program-definition", "unique workspace and operation definitions", "duplicate"
      )
    else if (gitkeys.distinct.size != gitkeys.size || definitions.exists(x => x._sbt_metadata.nonEmpty && x._git_metadata.nonEmpty))
      Consequence.argumentPolicyViolation("definitions", "git.execution.program-definition",
        "unique workspace, operation and selection with one semantic tag", "duplicate")
    else if (checkkeys.distinct.size != checkkeys.size || definitions.exists(x =>
        x._validation_check_metadata.nonEmpty && (x._sbt_metadata.nonEmpty || x._git_metadata.nonEmpty)))
      Consequence.argumentPolicyViolation("definitions", "validation-check.execution.program-definition",
        "unique workspace and check identity with one semantic tag", "duplicate")
    else if (flutterkeys.distinct.size != flutterkeys.size || definitions.exists(x =>
        x._flutter_metadata.nonEmpty && (x._sbt_metadata.nonEmpty || x._git_metadata.nonEmpty || x._validation_check_metadata.nonEmpty)))
      Consequence.argumentPolicyViolation("definitions", "flutter.execution.program-definition",
        "unique workspace, profile and operation with one semantic tag", "duplicate")
    else
      Consequence.success(new ProcessExecutionPolicy(definitions.map(x => x.capability -> x).toMap))
  }
}

enum ProcessExecutionStream {
  case Stdout
  case Stderr
}

enum ProcessExecutionTermination {
  case Exited(exitCode: Int)
  case NotStarted
  case LaunchFailed
  case TimedOut
  case Cancelled
  case TerminationUnconfirmed
  case OutputLimitExceeded(stream: ProcessExecutionStream)
  case ArtifactLimitExceeded
}

final case class ProcessExecutionCapture(
  content: Vector[Byte],
  byteCount: Long,
  truncated: Boolean
)

final case class ProcessExecutionArtifact(
  name: ProcessArtifactName,
  kind: ProcessArtifactKind,
  byteCount: Long
)

final case class ProcessExecutionResult(
  termination: ProcessExecutionTermination,
  stdout: ProcessExecutionCapture,
  stderr: ProcessExecutionCapture,
  artifacts: Vector[ProcessExecutionArtifact],
  elapsedMillis: Long,
  safeProgramIdentity: String,
  admissionEvents: Option[SbtAdmissionEventCapture] = None
) {
  def this(termination: ProcessExecutionTermination, stdout: ProcessExecutionCapture,
    stderr: ProcessExecutionCapture, artifacts: Vector[ProcessExecutionArtifact],
    elapsedMillis: Long, safeProgramIdentity: String) =
    this(termination, stdout, stderr, artifacts, elapsedMillis, safeProgramIdentity, None)

  def copy(termination: ProcessExecutionTermination, stdout: ProcessExecutionCapture,
    stderr: ProcessExecutionCapture, artifacts: Vector[ProcessExecutionArtifact],
    elapsedMillis: Long, safeProgramIdentity: String): ProcessExecutionResult =
    new ProcessExecutionResult(termination, stdout, stderr, artifacts, elapsedMillis, safeProgramIdentity, admissionEvents)
}

object ProcessExecutionResult {
  def apply(termination: ProcessExecutionTermination, stdout: ProcessExecutionCapture,
    stderr: ProcessExecutionCapture, artifacts: Vector[ProcessExecutionArtifact],
    elapsedMillis: Long, safeProgramIdentity: String): ProcessExecutionResult =
    new ProcessExecutionResult(termination, stdout, stderr, artifacts, elapsedMillis, safeProgramIdentity)
}

/** Byte transport only. Consumers own framing; no Process, stream, executable or path escapes. */
trait ProcessExecutionDialogue {
  def writeC(bytes: Vector[Byte]): Consequence[Unit]
  /** At most maximumBytes, empty only at observed EOF. */
  def readC(maximumBytes: Int): Consequence[Vector[Byte]]
  def closeInputC: Consequence[Unit]
}
trait ProcessExecutionDialogueHandle extends ProcessExecutionHandle with ProcessExecutionDialogue
/** Opt-in extension: existing drivers remain binary/source compatible and unsupported. */
trait ProcessExecutionDialogueDriver extends ProcessExecutionDriver {
  def startDialogueC(execution: ResolvedProcessExecution,
    workArea: ProcessExecutionWorkArea): Consequence[ProcessExecutionDialogueHandle]
}
final case class ProcessExecutionDialogueResult(processResult: ProcessExecutionResult,
  protocolFailure: Option[org.goldenport.Conclusion])
