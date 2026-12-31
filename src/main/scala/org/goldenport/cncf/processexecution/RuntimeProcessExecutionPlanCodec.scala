package org.goldenport.cncf.processexecution

import java.nio.file.Paths
import scala.util.control.NonFatal
import io.circe.{Json, JsonObject}
import io.circe.jawn.JawnParser
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.config.IoDefaultParameters
import org.goldenport.cncf.workspace.*
import org.goldenport.cncf.workspace.WorkspaceRelativePath.*
import org.goldenport.configuration.{ConfigurationValue, ConfigurationValueCodec}

/** Host wire contract: complete literal/lower-hex vectors only, never arbitrary shell text. */
/*
 * @since   Oct.  7, 2026
 *  version Oct. 28, 2026
 *  version Nov. 20, 2026
 * @version Dec. 31, 2026
 * @author  ASAMI, Tomoharu
 */
private[cncf] object RuntimeProcessExecutionPlanCodec extends ConfigurationValueCodec[RuntimeProcessExecutionPlan] {
  val SCHEMA = "cncf.runtime-process-execution.v1"
  val SCHEMA_V2 = "cncf.runtime-process-execution.v2"
  val SCHEMA_V3 = "cncf.runtime-process-execution.v3"
  val SCHEMA_V5 = "cncf.runtime-process-execution.v5"
  val SCHEMA_V6 = "cncf.runtime-process-execution.v6"
  val SCHEMA_V7 = "cncf.runtime-process-execution.v7"
  val SCHEMA_V8 = "cncf.runtime-process-execution.v8"
  val SCHEMA_V9 = "cncf.runtime-process-execution.v9"
  val SCHEMA_V10 = "cncf.runtime-process-execution.v10"
  val SCHEMA_V11 = "cncf.runtime-process-execution.v11"
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _limit_names = Vector("launchTimeoutMillis", "executionTimeoutMillis", "terminationGraceMillis",
    "stdinBytes", "stdoutBytes", "stderrBytes", "argumentCount", "argumentBytes", "artifactCount", "artifactBytes", "workAreaBytes")
  private val _io_limit_names = Set("stdinBytes", "stdoutBytes", "stderrBytes")
  private val _io_program_names = Vector("programs", "sbtPrograms", "gitPrograms", "gitRepositories", "validationChecks", "flutterPrograms", "scalaToolPrograms")

  def decode(value: ConfigurationValue): Consequence[RuntimeProcessExecutionPlan] =
    decodeDeclarationC(value).flatMap(_admit_declaration_c)

  /** Resolve a selected CAR's fixed program records. Only whole values in
    * executable, fixed argv and environment can refer to a binding.
    */
  private[cncf] def decodePackagedProgramsC(
    text: String,
    capabilities: Set[String],
    executables: Map[String, String],
    paths: Map[String, String],
    environment: Map[String, String]
  ): Consequence[Vector[ProcessProgramDefinition]] = {
    def _bind_(value: String, select: String => Option[String]): Either[String, String] =
      if (!value.contains("${")) Right(value)
      else if (value.matches("""\$\{[A-Z][A-Z0-9_]*\}"""))
        select(value.substring(2, value.length - 1)).toRight("Unbound packaged process value")
      else Left("Packaged process substitutions require a whole value")

    def _definition_(record: JsonObject): Either[String, ProcessProgramDefinition] = for {
      executable <- _string(record, "executable")
      resolvedexecutable <- if (executable.startsWith("${"))
        _bind_(executable, executables.get)
      else Left("Packaged process executable requires a provider resource")
      arguments <- _string_array(record, "fixedArguments")
      resolvedarguments <- _sequence(arguments.map(value => _bind_(value, paths.get)))
      variables <- _string_map(record("environment").getOrElse(Json.Null))
      resolvedvariables <- _sequence(variables.toVector.map { (key, value) =>
        _bind_(value, slot => if (key == slot) environment.get(slot) else None)
          .map(key -> _)
      })
      program <- _program(Json.fromJsonObject(record
        .add("executable", Json.fromString(resolvedexecutable))
        .add("fixedArguments", Json.fromValues(resolvedarguments.map(Json.fromString)))
        .add("environment", Json.obj(resolvedvariables.map { (key, value) => key -> Json.fromString(value) }*))))
      _ <- _valid(ProcessProgramDefinition.validatePreparedArgumentsC(program))
    } yield program

    val result = for {
      json <- _parser.parse(text).left.map(_ => "Invalid packaged process JSON")
      entries <- json.asArray.toRight("Packaged process programs require an array")
      _ <- Either.cond(entries.size <= 64, (), "Too many packaged process definitions")
      named <- _sequence(entries.map(_.asObject.toRight("Invalid packaged process definition")
        .flatMap(record => _string(record, "capability").map(_ -> record))))
      _ <- Either.cond(named.map(_._1).distinct.size == named.size, (), "Duplicate packaged process capability")
      _ <- Either.cond(capabilities.subsetOf(named.map(_._1).toSet), (), "Packaged import references an unknown capability")
      programs <- _sequence(named.collect { case (name, record) if capabilities(name) => _definition_(record) })
    } yield programs
    result.fold(Consequence.configurationInvalid, Consequence.success)
  }

  private def _admit_declaration_c(declaration: RuntimeProcessExecutionPlanDeclaration): Consequence[RuntimeProcessExecutionPlan] = {
    val result = declaration.admitC(initialize = false)
    val validated = if (declaration.schemaVersion == SCHEMA_V5) _valid_v5(result) else _valid(result)
    validated.fold(Consequence.configurationInvalid, Consequence.success)
  }

  def decodeDeclarationC(value: ConfigurationValue): Consequence[RuntimeProcessExecutionPlanDeclaration] = value match {
    case ConfigurationValue.StringValue(text) =>
      val result = for {
        json <- try _parser.parse(text).left.map(_ => "Invalid runtime process JSON")
          catch { case NonFatal(_) => Left("Invalid runtime process JSON") }
        schema <- json.hcursor.get[String]("schema").left.map(_ => "Runtime schema requires a string")
        names <- schema match {
          case SCHEMA => Right(Set("schema", "programs", "grants"))
          case SCHEMA_V2 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms"))
          case SCHEMA_V3 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms", "gitPrograms"))
          case SCHEMA_V5 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms", "gitPrograms", "gitRepositories"))
          case SCHEMA_V6 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms", "gitPrograms", "gitRepositories", "validationChecks"))
          case SCHEMA_V7 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms", "gitPrograms", "gitRepositories", "validationChecks", "sessionCandidateWorkspaces"))
          case SCHEMA_V8 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms", "gitPrograms", "gitRepositories", "validationChecks", "sessionCandidateWorkspaces", "workspaceInitializations"))
          case SCHEMA_V9 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms", "gitPrograms", "gitRepositories", "validationChecks", "sessionCandidateWorkspaces", "workspaceInitializations", "flutterPrograms"))
          case SCHEMA_V10 | SCHEMA_V11 => Right(Set("schema", "programs", "grants", "workspaces", "workspaceGrants", "sbtPrograms", "gitPrograms", "gitRepositories", "validationChecks", "sessionCandidateWorkspaces", "workspaceInitializations", "flutterPrograms", "scalaToolPrograms"))
          case _ => Left("Unsupported runtime process schema")
        }
        root <- _fields(json, names)
        programvalues <- _array(root, "programs")
        programs <- _sequence(programvalues.map(_program))
        grantvalues <- _array(root, "grants")
        grants <- _sequence(grantvalues.map(_grant))
        _ <- Either.cond(grants.map(_._1).distinct.size == grants.size, (), "Duplicate process grant owner")
        plan <- if (schema == SCHEMA) Right(RuntimeProcessExecutionPlanDeclaration(programs, grants.toMap, schema))
          else for {
            workspacevalues <- _array(root, "workspaces")
            workspaces <- _sequence(workspacevalues.map(x => _workspace(x, Set(SCHEMA_V3, SCHEMA_V5, SCHEMA_V6, SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema))))
            workspacegrantvalues <- _array(root, "workspaceGrants")
            workspacegrants <- _sequence(workspacegrantvalues.map(_workspace_grant))
            sbtvalues <- _array(root, "sbtPrograms")
            sbt <- _sequence(sbtvalues.map(_sbt_program(_, schema == SCHEMA_V11)))
            git <- if (Set(SCHEMA_V3, SCHEMA_V5, SCHEMA_V6, SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema)) _array(root, "gitPrograms").flatMap(xs => _sequence(xs.map(_git_program)))
              else Right(Vector.empty[GitRuntimeDeclaration])
            repositories <- if (Set(SCHEMA_V5, SCHEMA_V6, SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema)) _array(root, "gitRepositories").flatMap(xs => _sequence(xs.map(_git_repository)))
              else Right(Vector.empty[GitRepositoryRuntimeDeclaration])
            checks <- if (Set(SCHEMA_V6, SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema)) _array(root, "validationChecks").flatMap(xs => _sequence(xs.map(_validation_check)))
              else Right(Vector.empty[ValidationCheckRuntimeDeclaration])
            candidates <- if (Set(SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema)) _array(root, "sessionCandidateWorkspaces").flatMap(xs => _sequence(xs.map(x => _candidate_policy(x, Set(SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema)))))
              else Right(Vector.empty[SessionCandidateWorkspacePolicy])
            initializations <- if (Set(SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema))
              _array(root, "workspaceInitializations").flatMap(xs => _sequence(xs.map(_workspace_initialization)))
              else Right(Vector.empty[WorkspaceRootInitialization])
            flutter <- if (Set(SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(schema)) _array(root, "flutterPrograms").flatMap(xs => _sequence(xs.map(_flutter_program)))
              else Right(Vector.empty[FlutterRuntimeDeclaration])
            scalatools <- if (Set(SCHEMA_V10, SCHEMA_V11).contains(schema)) _array(root, "scalaToolPrograms").flatMap(xs => _sequence(xs.map(_scala_tool_program(_, schema == SCHEMA_V11))))
              else Right(Vector.empty[ScalaToolRuntimeDeclaration])
          } yield RuntimeProcessExecutionPlanDeclaration(programs, grants.toMap, schema, workspaces, workspacegrants,
            sbt, git, repositories, checks, candidates, initializations, flutterDeclarations = flutter, scalaToolDeclarations = scalatools)
      } yield plan.copy(_io_default_omissions = _io_omissions(json))
      result.fold(Consequence.configurationInvalid, Consequence.success)
    case _ => Consequence.configurationInvalid("Runtime process plan requires a JSON string")
  }

  def encode(plan: RuntimeProcessExecutionPlan): Consequence[ConfigurationValue] =
    encodeDeclarationC(RuntimeProcessExecutionPlanDeclaration.fromPlan(plan))

  def encodeDeclarationC(plan: RuntimeProcessExecutionPlanDeclaration): Consequence[ConfigurationValue] = {
    if (plan.schemaVersion != SCHEMA_V11 && plan.sbtDeclarations.exists(_.serialWrapper.nonEmpty))
      return Consequence.configurationInvalid("SBT serial wrapper selection requires runtime process schema v11")
    if (plan.schemaVersion != SCHEMA_V11 && plan.sbtDeclarations.exists(_.launchProfile != SbtLaunchProfile.Default))
      return Consequence.configurationInvalid("SBT launch profile selection requires runtime process schema v11")
    if (plan.schemaVersion != SCHEMA_V11 && plan.usesHostJava)
      return Consequence.configurationInvalid("Host Java selection requires runtime process schema v11")
    val programs = plan.programs.map { p => Json.obj(
      "capability" -> Json.fromString(p.capability.print), "identity" -> Json.fromString(p.safeProgramIdentity),
      "executable" -> Json.fromString(p._executable_location), "fixedArguments" -> _strings(p.fixedArguments),
      "argumentTemplates" -> Json.fromValues(p.argumentPolicy.permittedArgumentTemplates.toVector.map(t =>
        Json.fromValues(t.slots.map {
          case ProcessArgumentSlot.Literal(value) => Json.obj("literal" -> Json.fromString(value))
          case ProcessArgumentSlot.LowerHex(lengths, prefix, suffix) => Json.obj(
            "lowerHex" -> Json.fromValues(lengths.toVector.sorted.map(Json.fromInt)),
            "prefix" -> Json.fromString(prefix), "suffix" -> Json.fromString(suffix))
        }))),
      "limits" -> _limits_json(p.maximumLimits),
      "environment" -> Json.obj(p._environment.values.toVector.map { case (k, v) => k -> Json.fromString(v) }*),
      "allowedArtifacts" -> _strings(p.allowedArtifacts.toVector.map(_.value)),
      "allowedInputFiles" -> Json.obj(p.allowedInputFilePaths.toVector.map { case (name, path) =>
        name.value -> Json.fromString(path.value) }*),
      "allowsWorkingDirectory" -> Json.fromBoolean(p.allowsWorkingDirectory)) }
    val grants = plan.grants.toVector.map { case (owner, values) => Json.obj(
      "componentId" -> Json.fromString(owner.name), "capabilities" -> _strings(values.map(_.capability.print))) }
    val generic = Json.obj("schema" -> Json.fromString(plan.schemaVersion),
      "programs" -> Json.fromValues(programs), "grants" -> Json.fromValues(grants))
    val semantic = if (plan.schemaVersion == SCHEMA) generic else generic.mapObject(_.add("workspaces",
      Json.fromValues(plan.workspaceDeclarations.map(x => Json.obj(
        "identity" -> Json.fromString(x.identity.print), "root" -> Json.fromString(x.root.toString)))))
      .add("workspaceGrants", Json.fromValues(plan.workspaceGrants.map(x => Json.obj(
        "componentId" -> Json.fromString(x.componentId.name), "workspaceId" -> Json.fromString(x.workspaceId.print),
        "access" -> Json.fromString(x.permission match {
          case WorkspacePermission.ReadOnly => "read-only"
          case WorkspacePermission.Manage => "manage"
        })))))
      .add("sbtPrograms", Json.fromValues(plan.sbtDeclarations.map(_sbt_json))))
    val gitroot = if (Set(SCHEMA_V3, SCHEMA_V5, SCHEMA_V6, SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(plan.schemaVersion))
      semantic.mapObject(_.add("gitPrograms", Json.fromValues(plan.gitDeclarations.map(_git_json)))) else semantic
    val repositoryroot = if (Set(SCHEMA_V5, SCHEMA_V6, SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(plan.schemaVersion))
      gitroot.mapObject(_.add("gitRepositories", Json.fromValues(plan.gitRepositoryDeclarations.map(_git_repository_json)))) else gitroot
    val checksroot = if (Set(SCHEMA_V6, SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(plan.schemaVersion))
      repositoryroot.mapObject(_.add("validationChecks", Json.fromValues(plan.validationCheckDeclarations.map(_validation_check_json)))) else repositoryroot
    val candidatesroot = if (Set(SCHEMA_V7, SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(plan.schemaVersion)) checksroot.mapObject(_.add("sessionCandidateWorkspaces",
      Json.fromValues(plan.candidatePolicies.map { x =>
        val base = Json.obj("componentId" -> Json.fromString(x.componentId.name),
          "parent" -> Json.fromString(x.parent.print), "alias" -> Json.fromString(x.alias.print))
        x.managedSource.fold(base)(id => base.mapObject(_.add("managedSource", Json.fromString(id.print))))
      }))) else checksroot
    val initialized = if (Set(SCHEMA_V8, SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(plan.schemaVersion)) candidatesroot.mapObject(_.add("workspaceInitializations",
      Json.fromValues(plan.workspaceInitializations.map(_workspace_initialization_json)))) else candidatesroot
    val flutterroot = if (Set(SCHEMA_V9, SCHEMA_V10, SCHEMA_V11).contains(plan.schemaVersion)) initialized.mapObject(_.add("flutterPrograms", Json.fromValues(plan.flutterDeclarations.map(_flutter_json)))) else initialized
    val root = if (Set(SCHEMA_V10, SCHEMA_V11).contains(plan.schemaVersion)) flutterroot.mapObject(_.add("scalaToolPrograms", Json.fromValues(plan.scalaToolDeclarations.map(_scala_tool_json)))) else flutterroot
    val declared = _map_io_limits(root, (name, index, limits) =>
      plan._io_default_omissions.getOrElse(name -> index, Set.empty).foldLeft(limits)((obj, field) => obj.remove(field)))
    val encoded = ConfigurationValue.StringValue(declared.noSpaces)
    Consequence.success(encoded)
  }

  private def _workspace_initialization(json: Json): Either[String, WorkspaceRootInitialization] = for {
    obj <- _fields(json, Set("componentId", "anchor", "sources", "parent", "alias", "parentPath", "aliasPath"))
    ownertext <- _string(obj, "componentId")
    owner <- _valid(ComponentId.parseC(ownertext))
    anchortext <- _string(obj, "anchor")
    anchor <- _absolute_path(anchortext)
    sourcetexts <- _string_array(obj, "sources")
    sources <- _sequence(sourcetexts.map(x => _valid(WorkspaceId.parseC(x))))
    _ <- Either.cond(sources.nonEmpty && sources.distinct.size == sources.size, (), "Initialization requires distinct explicit sources")
    parenttext <- _string(obj, "parent")
    parent <- _valid(WorkspaceId.parseC(parenttext))
    aliastext <- _string(obj, "alias")
    alias <- _valid(WorkspaceId.parseC(aliastext))
    parenttextpath <- _string(obj, "parentPath")
    parentpath <- _valid(WorkspaceRelativePath.parseC(parenttextpath))
    aliastextpath <- _string(obj, "aliasPath")
    aliaspath <- _valid(WorkspaceRelativePath.parseC(aliastextpath))
  } yield WorkspaceRootInitialization(owner, anchor, sources, parent, alias, parentpath, aliaspath)

  private def _workspace_initialization_json(value: WorkspaceRootInitialization): Json = Json.obj(
    "componentId" -> Json.fromString(value.componentId.name), "anchor" -> Json.fromString(value.anchor.toString),
    "sources" -> _strings(value.sources.map(_.print)), "parent" -> Json.fromString(value.parent.print),
    "alias" -> Json.fromString(value.alias.print), "parentPath" -> Json.fromString(value.parentPath.value),
    "aliasPath" -> Json.fromString(value.aliasPath.value))

  private def _candidate_policy(json: Json, managedAllowed: Boolean): Either[String, SessionCandidateWorkspacePolicy] = {
    val hasManaged = json.asObject.exists(_.contains("managedSource"))
    for {
    _ <- Either.cond(!hasManaged || managedAllowed, (), "Managed provider requires V8")
    obj <- _fields(json, Set("componentId", "parent", "alias") ++ (if (hasManaged) Set("managedSource") else Set.empty[String]))
    ownertext <- _string(obj, "componentId")
    owner <- _valid(ComponentId.parseC(ownertext))
    parenttext <- _string(obj, "parent")
    parent <- _valid(WorkspaceId.parseC(parenttext))
    aliastext <- _string(obj, "alias")
    alias <- _valid(WorkspaceId.parseC(aliastext))
    source <- if (hasManaged) _string(obj, "managedSource").flatMap(x => _valid(WorkspaceId.parseC(x))).map(Some(_)) else Right(None)
    } yield SessionCandidateWorkspacePolicy(owner, parent, alias, source)
  }

  def resolveIoDefaultsC(plan: RuntimeProcessExecutionPlan, commonBytes: Long): Consequence[RuntimeProcessExecutionPlan] =
    resolveDeclarationIoDefaultsC(RuntimeProcessExecutionPlanDeclaration.fromPlan(plan), commonBytes)
      .flatMap(_admit_declaration_c)

  def resolveDeclarationIoDefaultsC(plan: RuntimeProcessExecutionPlanDeclaration,
    commonBytes: Long): Consequence[RuntimeProcessExecutionPlanDeclaration] =
    IoDefaultParameters.codec.encode(commonBytes).flatMap { _ =>
      encodeDeclarationC(plan).flatMap {
        case ConfigurationValue.StringValue(text) =>
          val parsed = _parser.parse(text).left.map(_ => "Invalid runtime process JSON")
          parsed.fold(Consequence.configurationInvalid, json => {
            val resolved = _map_io_limits(json, (_, _, limits) =>
              _io_limit_names.foldLeft(limits) { (obj, name) =>
                if (obj.contains(name)) obj else obj.add(name, Json.fromLong(commonBytes))
              })
            decodeDeclarationC(ConfigurationValue.StringValue(resolved.noSpaces))
          })
        case _ => Consequence.configurationInvalid("Runtime process plan requires a JSON string")
      }
    }

  private def _io_omissions(json: Json): Map[(String, Int), Set[String]] =
    _io_program_names.flatMap { name =>
      json.hcursor.downField(name).focus.flatMap(_.asArray).toVector.flatten.zipWithIndex.flatMap {
        case (entry, index) => entry.hcursor.downField("limits").focus.flatMap(_.asObject).flatMap { limits =>
          val omitted = _io_limit_names -- limits.keys.toSet
          Option.when(omitted.nonEmpty)((name -> index) -> omitted)
        }
      }
    }.toMap

  private def _map_io_limits(json: Json, transform: (String, Int, JsonObject) => JsonObject): Json =
    _io_program_names.foldLeft(json) { (root, name) =>
      root.asObject.flatMap(_(name)).flatMap(_.asArray).fold(root) { entries =>
        root.mapObject(_.add(name, Json.fromValues(entries.zipWithIndex.map { case (entry, index) =>
          entry.mapObject { obj => obj("limits").flatMap(_.asObject).fold(obj) { limits =>
            obj.add("limits", Json.fromJsonObject(transform(name, index, limits)))
          } }
        })))
      }
    }

  private def _scala_tool_program(json: Json, allowHostJava: Boolean): Either[String, ScalaToolRuntimeDeclaration] = {
    // Direct-workspace operations do not consume deprecated bridge fields. Preserve the old wire shape.
    val normalized = if (json.hcursor.get[String]("operation").toOption.exists(name =>
      ScalaToolOperation.values.exists(op => op.usesProvisionedLauncher && op.wireName == name)))
      json.mapObject { obj =>
        val python = if (obj("pythonExecutable").forall(_.isNull)) obj.add("pythonExecutable", Json.fromString("/unused/legacy-python")) else obj
        if (python("sandboxExecutable").isEmpty) python.add("sandboxExecutable", Json.Null) else python
      } else json
    for {
    obj <- _fields(normalized, Set("target", "profile", "operation", "capability", "identity", "pythonExecutable",
      "sandboxExecutable", "toolExecutable", "toolArguments", "bspExecutable", "bspArguments", "rules", "writableCaches", "limits", "environment"))
    targettext <- _string(obj, "target")
    target <- _valid(WorkspaceId.parseC(targettext))
    profile <- _string(obj, "profile")
    operationtext <- _string(obj, "operation")
    operation <- ScalaToolOperation.values.find(_.wireName == operationtext).toRight("Unsupported Scala tool operation")
    capabilitytext <- _string(obj, "capability")
    capability <- _valid(ProcessCapabilityId.parseC(capabilitytext))
    _ <- Either.cond(capability.print == capabilitytext, (), "Noncanonical Scala tool capability")
    identity <- _string(obj, "identity")
    pythontext <- _string(obj, "pythonExecutable")
    python <- _absolute_path(pythontext)
    sandbox <- obj("sandboxExecutable") match {
      case Some(value) if value.isNull && operation.usesProvisionedLauncher => Right(python)
      case Some(value) => value.asString.toRight("Sandbox requires an absolute path for preview; null is allowed only for operations using provisioned launchers").flatMap(_absolute_path)
      case _ => Left("Missing Scala tool sandbox field")
    }
    tooltext <- _string(obj, "toolExecutable")
    tool <- _scala_tool_executable(tooltext, allowHostJava && operation.usesProvisionedLauncher)
    arguments <- _string_array(obj, "toolArguments")
    bsp <- obj("bspExecutable") match {
      case Some(value) if value.isNull => Right(None)
      case Some(value) => value.asString.toRight("BSP executable requires a path or null")
        .flatMap(_scala_tool_executable(_, allowHostJava && operation.usesProvisionedLauncher)).map(Some(_))
      case _ => Left("Missing BSP executable")
    }
    bsparguments <- _string_array(obj, "bspArguments")
    rulevalues <- _array(obj, "rules")
    rules <- _sequence(rulevalues.map { value => for {
      rule <- _fields(value, Set("identity", "semantic"))
      name <- _string(rule, "identity")
      semantic <- rule("semantic").flatMap(_.asBoolean).toRight("Rule semantic requires a boolean")
    } yield ScalaToolRule(name, semantic) })
    cachetexts <- _string_array(obj, "writableCaches")
    caches <- _sequence(cachetexts.map(_absolute_path))
    limits <- _decode_limits(obj("limits").get)
    environment <- _string_map(obj("environment").get)
  } yield ScalaToolRuntimeDeclaration(target, profile, operation, capability, identity, python, sandbox,
    tool, arguments, bsp, bsparguments, rules, caches, limits, environment)
  }

  private def _scala_tool_executable(value: String, allowHostJava: Boolean) =
    if (allowHostJava && value == HostJava.executableSelector.toString) Right(HostJava.executableSelector)
    else _absolute_path(value)

  private def _scala_tool_json(x: ScalaToolRuntimeDeclaration): Json = Json.obj(
    "target" -> Json.fromString(x.target.print), "profile" -> Json.fromString(x.profile),
    "operation" -> Json.fromString(x.operation.wireName), "capability" -> Json.fromString(x.capability.print),
    "identity" -> Json.fromString(x.identity), "pythonExecutable" -> Json.fromString(x.pythonExecutable.toString),
    "sandboxExecutable" -> Json.fromString(x.sandboxExecutable.toString), "toolExecutable" -> Json.fromString(x.toolExecutable.toString),
    "toolArguments" -> _strings(x.toolArguments), "bspExecutable" -> x.bspExecutable.fold(Json.Null)(p => Json.fromString(p.toString)),
    "bspArguments" -> _strings(x.bspArguments), "rules" -> Json.fromValues(x.rules.map(r =>
      Json.obj("identity" -> Json.fromString(r.identity), "semantic" -> Json.fromBoolean(r.semantic)))),
    "writableCaches" -> _strings(x.writableCaches.map(_.toString)), "limits" -> _limits_json(x.limits),
    "environment" -> Json.obj(x.environment.toVector.map { case (k, v) => k -> Json.fromString(v) }*))

  private def _flutter_program(json: Json): Either[String, FlutterRuntimeDeclaration] = for {
    obj <- _fields(json, Set("target", "profile", "operation", "capability", "identity", "executable", "limits", "environment"))
    targettext <- _string(obj, "target")
    target <- _valid(WorkspaceId.parseC(targettext))
    profile <- _string(obj, "profile")
    _ <- Either.cond(profile.matches("[a-z][a-z0-9-]{0,63}"), (), "Invalid Flutter profile")
    operationtext <- _string(obj, "operation")
    operation <- operationtext match {
      case "analyze" => Right(FlutterOperation.Analyze)
      case "test" => Right(FlutterOperation.Test)
      case "build" => Right(FlutterOperation.Build)
      case _ => Left("Unsupported Flutter operation")
    }
    capabilitytext <- _string(obj, "capability")
    capability <- _valid(ProcessCapabilityId.parseC(capabilitytext))
    _ <- Either.cond(capability.print == capabilitytext, (), "Noncanonical Flutter capability")
    identity <- _string(obj, "identity")
    executabletext <- _string(obj, "executable")
    executable <- _absolute_path(executabletext)
    limits <- _decode_limits(obj("limits").get)
    environment <- _string_map(obj("environment").get)
  } yield FlutterRuntimeDeclaration(target, profile, operation, capability, identity, executable, limits, environment)

  private def _flutter_json(x: FlutterRuntimeDeclaration): Json = Json.obj(
    "target" -> Json.fromString(x.target.print), "profile" -> Json.fromString(x.profile),
    "operation" -> Json.fromString(x.operation.toString.toLowerCase(java.util.Locale.ROOT)),
    "capability" -> Json.fromString(x.capability.print), "identity" -> Json.fromString(x.identity),
    "executable" -> Json.fromString(x.executable.toString), "limits" -> _limits_json(x.limits),
    "environment" -> Json.obj(x.environment.toVector.map { case (k, v) => k -> Json.fromString(v) }*))

  private def _validation_check(json: Json): Either[String, ValidationCheckRuntimeDeclaration] = for {
    obj <- _fields(json, Set("target", "checkIdentity", "purpose", "adapter", "capability", "identity", "executable", "fixedArguments", "limits", "environment"))
    targettext <- _string(obj, "target")
    target <- _valid(WorkspaceId.parseC(targettext))
    checktext <- _string(obj, "checkIdentity")
    check <- _valid(ValidationCheckId.parseC(checktext))
    purposetext <- _string(obj, "purpose")
    purpose <- ValidationCheckPurpose.values.find(_.wireName == purposetext).toRight("Unsupported validation check purpose")
    adapter <- _string(obj, "adapter")
    _ <- Either.cond(adapter == ValidationCheckProgramDefinition.ADAPTER, (), "Unsupported validation check adapter")
    capabilitytext <- _string(obj, "capability")
    capability <- _valid(ProcessCapabilityId.parseC(capabilitytext))
    _ <- Either.cond(capability.print == capabilitytext, (), "Noncanonical validation check capability")
    identity <- _string(obj, "identity")
    executabletext <- _string(obj, "executable")
    executable <- _absolute_path(executabletext)
    arguments <- _string_array(obj, "fixedArguments")
    limits <- _decode_limits(obj("limits").get)
    environment <- _string_map(obj("environment").get)
  } yield ValidationCheckRuntimeDeclaration(target, check, purpose, adapter, capability, identity, executable, arguments, limits, environment)

  private def _validation_check_json(x: ValidationCheckRuntimeDeclaration): Json = Json.obj(
    "target" -> Json.fromString(x.target.print), "checkIdentity" -> Json.fromString(x.checkIdentity.print),
    "purpose" -> Json.fromString(x.purpose.wireName),
    "adapter" -> Json.fromString(x.adapter), "capability" -> Json.fromString(x.capability.print),
    "identity" -> Json.fromString(x.identity), "executable" -> Json.fromString(x.executable.toString),
    "fixedArguments" -> _strings(x.fixedArguments), "limits" -> _limits_json(x.limits),
    "environment" -> Json.obj(x.environment.toVector.map { case (k, v) => k -> Json.fromString(v) }*))

  private def _sbt_json(x: SbtRuntimeDeclaration): Json = {
    val base = Json.obj(
        "target" -> Json.fromString(x.target.print), "operation" -> Json.fromString(x.operation match {
          case SbtOperation.Compile => "compile"
          case SbtOperation.TestCompile => "test-compile"
          case SbtOperation.Test => "test"
          case SbtOperation.TestOnly => "test-only"
          case SbtOperation.FixCheck => "fix-check"
          case SbtOperation.PublishLocal => "publish-local"
          case SbtOperation.ScopedPublish => "scoped-publish"
        }), "capability" -> Json.fromString(x.capability.print), "identity" -> Json.fromString(x.identity),
        "sbtExecutable" -> Json.fromString(x.sbtExecutable.toString), "limits" -> _limits_json(x.limits),
        "environment" -> Json.obj(x.environment.toVector.map { case (k, v) => k -> Json.fromString(v) }*))
    val classes = if (x.operation == SbtOperation.TestOnly) base.mapObject(_.add("testClasses", _strings(x.testClasses))) else base
    val modes = x.validationMode.fold(classes)(mode => classes.mapObject(_.add("validationMode", Json.obj(
      "modes" -> _strings(mode.modes.toVector.sorted), "provider" -> Json.fromString(mode.provider),
      "livePrerequisites" -> _strings(mode.livePrerequisites)))))
    val discovery = x.validationDiscovery.fold(modes)(binding => modes.mapObject(_.add("validationDiscovery", Json.obj(
      "componentIdentity" -> Json.fromString(binding.componentIdentity), "artifactIdentity" -> Json.fromString(binding.artifactIdentity),
      "artifactRevision" -> Json.fromString(binding.artifactRevision), "packagePrefix" -> Json.fromString(binding.packagePrefix)))))
    val dynamic = if (x.discoveredTests) discovery.mapObject(_.add("discoveredTests", Json.True)) else discovery
    val lint = if (x.lintInput) dynamic.mapObject(_.add("lintInput", Json.True)) else dynamic
    val wrapped = x.serialWrapper.fold(lint)(path => lint.mapObject(_.add("serialWrapper", Json.fromString(path.toString))))
    val java = if (x.useHostJava) wrapped.mapObject(_.add("useHostJava", Json.True)) else wrapped
    val selected = x.suitePackage.fold(java)(name => java.mapObject(_.add("suitePackage", Json.fromString(name))))
    x.launchProfile match {
      case SbtLaunchProfile.Default => selected
      case SbtLaunchProfile.Sbt2Foreground => selected.mapObject(_.add("launchProfile", Json.fromString("sbt2-foreground")))
    }
  }

  private def _workspace(json: Json, gitroot: Boolean): Either[String, WorkspaceRuntimeDeclaration] = for {
    obj <- _fields(json, Set("identity", "root"))
    text <- _string(obj, "identity")
    identity <- _valid(WorkspaceId.parseC(text))
    roottext <- _string(obj, "root")
    root <- if (gitroot) try {
      val path = Paths.get(roottext)
      Either.cond(path.isAbsolute, path, "Runtime location must be absolute")
    } catch { case NonFatal(_) => Left("Invalid runtime location") } else _absolute_path(roottext)
  } yield WorkspaceRuntimeDeclaration(identity, root)

  private def _workspace_grant(json: Json): Either[String, WorkspaceGrant] = for {
    obj <- _fields(json, Set("componentId", "workspaceId", "access"))
    ownertext <- _string(obj, "componentId")
    owner <- _valid(ComponentId.parseC(ownertext))
    targettext <- _string(obj, "workspaceId")
    target <- _valid(WorkspaceId.parseC(targettext))
    access <- _string(obj, "access")
    permission <- access match {
      case "read-only" => Right(WorkspacePermission.ReadOnly)
      case "manage" => Right(WorkspacePermission.Manage)
      case _ => Left("Invalid workspace permission")
    }
  } yield WorkspaceGrant(owner, target, permission)

  private def _sbt_program(json: Json, allowv11fields: Boolean): Either[String, SbtRuntimeDeclaration] = for {
    operationtext <- json.hcursor.get[String]("operation").left.map(_ => "Invalid typed build operation")
    names = Set("target", "operation", "capability", "identity", "sbtExecutable", "limits", "environment") ++
      (if (operationtext == "test-only") Set("testClasses") else Set.empty[String]) ++
      (if (json.asObject.exists(_.contains("validationMode"))) Set("validationMode") else Set.empty[String]) ++
      (Set("validationDiscovery", "discoveredTests", "lintInput", "suitePackage") ++
        (if (allowv11fields) Set("serialWrapper", "useHostJava", "launchProfile") else Set.empty[String]))
        .filter(name => json.asObject.exists(_.contains(name)))
    obj <- _fields(json, names)
    targettext <- _string(obj, "target")
    target <- _valid(WorkspaceId.parseC(targettext))
    operation <- operationtext match {
      case "compile" => Right(SbtOperation.Compile)
      case "test-compile" => Right(SbtOperation.TestCompile)
      case "test" => Right(SbtOperation.Test)
      case "test-only" => Right(SbtOperation.TestOnly)
      case "fix-check" => Right(SbtOperation.FixCheck)
      case "publish-local" => Right(SbtOperation.PublishLocal)
      case "scoped-publish" => Right(SbtOperation.ScopedPublish)
      case _ => Left("Invalid typed build operation")
    }
    capabilitytext <- _string(obj, "capability")
    capability <- _valid(ProcessCapabilityId.parseC(capabilitytext))
    identity <- _string(obj, "identity")
    executabletext <- _string(obj, "sbtExecutable")
    executable <- if (executabletext == "sbt") Right(Paths.get("sbt")) else _absolute_path(executabletext)
    wrapper <- obj("serialWrapper") match {
      case None => Right(None)
      case Some(_) => _string(obj, "serialWrapper").flatMap(_absolute_path).map(Some(_))
    }
    usehostjava <- obj("useHostJava") match {
      case None => Right(false)
      case Some(value) => value.asBoolean.filter(_ == true).toRight("useHostJava must be absent or true")
    }
    profile <- obj("launchProfile") match {
      case None => Right(SbtLaunchProfile.Default)
      case Some(value) if value.asString.contains("sbt2-foreground") => Right(SbtLaunchProfile.Sbt2Foreground)
      case _ => Left("Invalid SBT launch profile")
    }
    limits <- _decode_limits(obj("limits").get)
    environment <- _string_map(obj("environment").get)
    classes <- if (operation == SbtOperation.TestOnly) _string_array(obj, "testClasses") else Right(Vector.empty[String])
    dynamic <- obj("discoveredTests") match {
      case None => Right(false)
      case Some(value) => value.asBoolean.filter(_ == true).toRight("discoveredTests must be absent or true")
    }
    suitepackage <- obj("suitePackage") match {
      case None => Right(None)
      case Some(_) => _string(obj, "suitePackage").map(Some(_))
    }
    _ <- if ((dynamic || suitepackage.nonEmpty) && operation == SbtOperation.TestOnly && classes.isEmpty) Right(())
      else _valid(SbtTestSelectionPolicy.validateC(operation, classes))
    lint <- obj("lintInput") match {
      case None => Right(false)
      case Some(value) => value.asBoolean.filter(_ == true).filter(_ => operation == SbtOperation.FixCheck)
        .toRight("lintInput requires true and FixCheck")
    }
    discovery <- obj("validationDiscovery") match {
      case None => Right(None)
      case Some(value) => for {
        fields <- _fields(value, Set("componentIdentity", "artifactIdentity", "artifactRevision", "packagePrefix"))
        component <- _string(fields, "componentIdentity")
        artifact <- _string(fields, "artifactIdentity")
        revision <- _string(fields, "artifactRevision")
        prefix <- _string(fields, "packagePrefix")
        binding <- _valid(SbtValidationDiscovery.Binding(component, artifact, revision, prefix).validateC)
      } yield Some(binding)
    }
    mode <- obj("validationMode") match {
      case None => Right(None)
      case Some(value) => for {
        fields <- _fields(value, Set("modes", "provider", "livePrerequisites"))
        modes <- _string_array(fields, "modes")
        provider <- _string(fields, "provider")
        prerequisites <- _string_array(fields, "livePrerequisites")
        binding <- _valid(SbtValidationMode.Binding(modes.toSet, provider, prerequisites).validateC)
        _ <- Either.cond(modes == modes.distinct.sorted, (), "Noncanonical execution mode set")
      } yield Some(binding)
    }
  } yield SbtRuntimeDeclaration(target, operation, capability, identity, executable, limits,
    environment, classes, mode, discovery, dynamic, lint, wrapper, usehostjava, suitepackage, profile)

  private def _git_program(json: Json): Either[String, GitRuntimeDeclaration] = for {
    operationtext <- json.hcursor.get[String]("operation").left.map(_ => "Invalid typed Git operation")
    operation <- GitOperationKind.values.find(_.wireName == operationtext).toRight("Invalid typed Git operation")
    bounded = Set(GitOperationKind.CommitSelected, GitOperationKind.CheckSelectedIndex, GitOperationKind.SelectedIndexChanges, GitOperationKind.TreeEntries, GitOperationKind.CheckIgnore, GitOperationKind.PreparePurposeCandidate, GitOperationKind.MaterializePurposeCandidate, GitOperationKind.CommitPurposeCandidate).contains(operation)
    names = Set("target", "operation", "capability", "identity", "gitExecutable", "localBranch",
      "remote", "remoteBranch", "endpoint", "commitIdentity", "selectionId", "selectedPath", "commitMessage", "limits", "environment") ++
      (if (bounded) Set("selectedPaths") else Set.empty[String]) ++
      (if (json.asObject.exists(_.contains("managedWorktree"))) Set("managedWorktree") else Set.empty[String])
    obj <- _fields(json, names)
    targettext <- _string(obj, "target")
    target <- _valid(WorkspaceId.parseC(targettext))
    capabilitytext <- _string(obj, "capability")
    capability <- _valid(ProcessCapabilityId.parseC(capabilitytext))
    _ <- Either.cond(capability.print == capabilitytext, (), "Noncanonical Git capability")
    identity <- _string(obj, "identity")
    executabletext <- _string(obj, "gitExecutable")
    executable <- _absolute_path(executabletext)
    localtext <- _string(obj, "localBranch")
    localbranch <- _valid(GitBranchName.parseC(localtext))
    remote <- _string(obj, "remote")
    remotetext <- _string(obj, "remoteBranch")
    remotebranch <- _valid(GitBranchName.parseC(remotetext))
    endpoint <- _string(obj, "endpoint")
    commitidentity <- _optional(obj("commitIdentity").get, _commit_identity)
    selection <- _optional(obj("selectionId").get, x => x.asString.toRight("Invalid Git selection").flatMap(s => _valid(GitSelectionId.parseC(s))))
    path <- _optional(obj("selectedPath").get, x => x.asString.toRight("Invalid Git path").flatMap(s => _valid(GitPath.parseC(s))))
    message <- _optional(obj("commitMessage").get, _.asString.toRight("Invalid Git message"))
    limits <- _decode_limits(obj("limits").get)
    environment <- _string_map(obj("environment").get)
    pathtexts <- if (bounded) _string_array(obj, "selectedPaths") else Right(Vector.empty[String])
    paths <- _sequence(pathtexts.map(x => _valid(GitPath.parseC(x))))
    managed <- obj("managedWorktree") match {
      case None => Right(None)
      case Some(value) => for {
        fields <- _fields(value, Set("destination", "relativePath", "branch"))
        destinationtext <- _string(fields, "destination")
        destination <- _valid(WorkspaceId.parseC(destinationtext))
        relativetext <- _string(fields, "relativePath")
        relative <- _valid(WorkspaceRelativePath.parseC(relativetext))
        branchtext <- _string(fields, "branch")
        branch <- _valid(GitBranchName.parseC(branchtext))
      } yield Some(GitManagedWorktreeSelection(destination, relative, branch))
    }
  } yield GitRuntimeDeclaration(target, operation, capability, identity, executable, localbranch, remote,
    remotebranch, endpoint, commitidentity, selection, path, message, limits, environment, paths, managed)

  private def _optional[A](json: Json, decode: Json => Either[String, A]): Either[String, Option[A]] =
    if (json.isNull) Right(None) else decode(json).map(Some(_))

  private def _git_repository(json: Json): Either[String, GitRepositoryRuntimeDeclaration] = {
    val names = Set("target", "capability", "identity", "localBranch", "remote",
      "remoteBranch", "endpoint", "commitIdentity", "limits", "environment")
    for {
    obj <- _fields(json, names ++ (if (json.asObject.exists(_.contains("gitExecutable"))) Set("gitExecutable") else Set.empty[String]))
    targettext <- _string(obj, "target")
    target <- _valid(WorkspaceId.parseC(targettext))
    capabilitytext <- _string(obj, "capability")
    capability <- _valid(ProcessCapabilityId.parseC(capabilitytext))
    _ <- Either.cond(capability.print == capabilitytext, (), "Noncanonical Git repository capability")
    identity <- _string(obj, "identity")
    executable <- if (obj.contains("gitExecutable"))
      _string(obj, "gitExecutable").flatMap(_absolute_path).map(Some(_)) else Right(None)
    localtext <- _string(obj, "localBranch")
    localbranch <- _valid(GitBranchName.parseC(localtext))
    remote <- _string(obj, "remote")
    remotetext <- _string(obj, "remoteBranch")
    remotebranch <- _valid(GitBranchName.parseC(remotetext))
    endpoint <- _string(obj, "endpoint")
    commitidentity <- _commit_identity(obj("commitIdentity").get)
    limits <- _decode_limits(obj("limits").get)
    environment <- _string_map(obj("environment").get)
  } yield GitRepositoryRuntimeDeclaration(target, capability, identity, executable, localbranch, remote,
    remotebranch, endpoint, commitidentity, limits, environment)
  }

  private def _git_repository_json(value: GitRepositoryRuntimeDeclaration): Json = {
    val base = Json.obj(
    "target" -> Json.fromString(value.target.print), "capability" -> Json.fromString(value.capability.print),
    "identity" -> Json.fromString(value.identity),
    "localBranch" -> Json.fromString(value.localBranch.value), "remote" -> Json.fromString(value.remote),
    "remoteBranch" -> Json.fromString(value.remoteBranch.value), "endpoint" -> Json.fromString(value.endpoint),
    "commitIdentity" -> Json.obj("name" -> Json.fromString(value.commitIdentity.name), "email" -> Json.fromString(value.commitIdentity.email)),
    "limits" -> _limits_json(value.limits),
    "environment" -> Json.obj(value.environment.toVector.map { case (k, v) => k -> Json.fromString(v) }*))
    value.gitExecutable.fold(base)(x => base.mapObject(_.add("gitExecutable", Json.fromString(x.toString))))
  }

  private def _commit_identity(json: Json): Either[String, GitCommitIdentity] = for {
    obj <- _fields(json, Set("name", "email"))
    name <- _string(obj, "name")
    email <- _string(obj, "email")
  } yield GitCommitIdentity(name, email)

  private def _git_json(value: GitRuntimeDeclaration): Json = {
    val base = Json.obj(
    "target" -> Json.fromString(value.target.print), "operation" -> Json.fromString(value.operation.wireName),
    "capability" -> Json.fromString(value.capability.print), "identity" -> Json.fromString(value.identity),
    "gitExecutable" -> Json.fromString(value.gitExecutable.toString), "localBranch" -> Json.fromString(value.localBranch.value),
    "remote" -> Json.fromString(value.remote), "remoteBranch" -> Json.fromString(value.remoteBranch.value),
    "endpoint" -> Json.fromString(value.endpoint),
    "commitIdentity" -> value.commitIdentity.fold(Json.Null)(x => Json.obj("name" -> Json.fromString(x.name), "email" -> Json.fromString(x.email))),
    "selectionId" -> value.selectionId.fold(Json.Null)(x => Json.fromString(x.value)),
    "selectedPath" -> value.selectedPath.fold(Json.Null)(x => Json.fromString(x.value)),
    "commitMessage" -> value.commitMessage.fold(Json.Null)(Json.fromString),
    "limits" -> _limits_json(value.limits), "environment" -> Json.obj(value.environment.toVector.map { case (k, v) => k -> Json.fromString(v) }*))
    val selected = if (Set(GitOperationKind.CommitSelected, GitOperationKind.CheckSelectedIndex, GitOperationKind.SelectedIndexChanges, GitOperationKind.TreeEntries, GitOperationKind.CheckIgnore, GitOperationKind.PreparePurposeCandidate, GitOperationKind.MaterializePurposeCandidate, GitOperationKind.CommitPurposeCandidate).contains(value.operation))
      base.mapObject(_.add("selectedPaths", _strings(value.selectedPaths.map(_.value)))) else base
    value.managedWorktree.fold(selected)(x => selected.mapObject(_.add("managedWorktree", Json.obj(
      "destination" -> Json.fromString(x.destination.print), "relativePath" -> Json.fromString(x.relativePath.value),
      "branch" -> Json.fromString(x.branch.value)))))
  }

  private def _absolute_path(text: String): Either[String, java.nio.file.Path] =
    try {
      val path = Paths.get(text)
      Either.cond(path.isAbsolute && !text.exists(_.isControl), path, "Runtime location must be absolute")
    } catch { case NonFatal(_) => Left("Invalid runtime location") }

  private def _program(json: Json): Either[String, ProcessProgramDefinition] = for {
    obj <- _fields(json, Set("capability", "identity", "executable", "fixedArguments", "argumentTemplates",
      "limits", "environment", "allowedArtifacts", "allowedInputFiles", "allowsWorkingDirectory"))
    capabilitytext <- _string(obj, "capability")
    capability <- _valid(ProcessCapabilityId.parseC(capabilitytext))
    identity <- _string(obj, "identity")
    executable <- _string(obj, "executable")
    _ <- try Either.cond(Paths.get(executable).isAbsolute, (), "Runtime executable must be absolute")
      catch { case NonFatal(_) => Left("Invalid runtime executable") }
    prefix <- _string_array(obj, "fixedArguments")
    templatevalues <- _array(obj, "argumentTemplates")
    templates <- _sequence(templatevalues.map(_template))
    limits <- _decode_limits(obj("limits").get)
    environment <- _string_map(obj("environment").get)
    artifacttexts <- _string_array(obj, "allowedArtifacts")
    artifacts <- _sequence(artifacttexts.map(x => _valid(ProcessArtifactName.parseC(x))))
    filetexts <- _string_map(obj("allowedInputFiles").get)
    files <- _sequence(filetexts.toVector.map { case (name, path) => for {
      namevalue <- _valid(ProcessArtifactName.parseC(name))
      pathvalue <- _valid(WorkAreaRelativePath.parseC(path))
    } yield namevalue -> pathvalue })
    directory <- obj("allowsWorkingDirectory").flatMap(_.asBoolean).toRight("Working-directory policy requires a boolean")
    definition <- _valid(ProcessProgramDefinition.fromRuntimeC(capability, identity, executable, prefix,
      ProcessArgumentPolicy(prefix, admission = ProcessArgumentAdmission.Template, permittedArgumentTemplates = templates.toSet),
      limits, artifacts.toSet, allowsworkingdirectory = directory, allowedinputfiles = files.map(_._1).toSet,
      allowedinputfilepaths = files.toMap, environment = environment))
  } yield definition

  private def _template(json: Json): Either[String, ProcessArgumentTemplate] =
    json.asArray.toRight("Process template requires an ordered array").flatMap { values =>
      _sequence(values.map(_slot)).map(ProcessArgumentTemplate.apply)
    }
  private def _slot(json: Json): Either[String, ProcessArgumentSlot] = json.asObject match {
    case Some(obj) if obj.keys.toSet == Set("literal") => _string(obj, "literal").map(ProcessArgumentSlot.Literal.apply)
    case Some(obj) if obj.keys.toSet == Set("lowerHex", "prefix", "suffix") => for {
      values <- _array(obj, "lowerHex")
      lengths <- _sequence(values.map(_.asNumber.flatMap(_.toInt).toRight("Lower-hex lengths require integers")))
      prefix <- _string(obj, "prefix")
      suffix <- _string(obj, "suffix")
    } yield ProcessArgumentSlot.LowerHex(lengths.toSet, prefix, suffix)
    case _ => Left("Invalid process argument slot")
  }
  private def _grant(json: Json): Either[String, (ComponentId, Vector[ProcessExecutionGrant])] = for {
    obj <- _fields(json, Set("componentId", "capabilities"))
    ownertext <- _string(obj, "componentId")
    owner <- _valid(ComponentId.parseC(ownertext))
    texts <- _string_array(obj, "capabilities")
    capabilities <- _sequence(texts.map(x => _valid(ProcessCapabilityId.parseC(x))))
    _ <- Either.cond(capabilities.distinct.size == capabilities.size, (), "Duplicate process grant")
  } yield owner -> capabilities.map(ProcessExecutionGrant(_))
  private def _decode_limits(json: Json): Either[String, ProcessExecutionLimits] = for {
    obj <- json.asObject.filter(_.keys.toSet.subsetOf(_limit_names.toSet))
      .toRight("Invalid runtime process object fields")
    values <- _sequence(_limit_names.map(name => obj(name).orElse(
      Option.when(_io_limit_names.contains(name))(
        Json.fromLong(IoDefaultParameters.BUILTIN_MAXIMUM_BYTES.toLong)))
      .flatMap(_.asNumber).flatMap(_.toLong)
      .filter(_ > 0L).toRight("Process limits require finite positive integers")))
  } yield ProcessExecutionLimits(Some(values(0)), Some(values(1)), Some(values(2)), Some(values(3)), Some(values(4)),
    Some(values(5)), Some(values(6)), Some(values(7)), Some(values(8)), Some(values(9)), Some(values(10)))
  private def _limits_json(l: ProcessExecutionLimits): Json = {
    val values = Vector(l.launchTimeoutMillis, l.executionTimeoutMillis, l.terminationGraceMillis, l.stdinBytes,
      l.stdoutBytes, l.stderrBytes, l.argumentCount, l.argumentBytes, l.artifactCount, l.artifactBytes, l.workAreaBytes)
    Json.obj(_limit_names.zip(values).map { case (name, value) => name -> Json.fromLong(value.get) }*)
  }
  private def _fields(json: Json, names: Set[String]): Either[String, JsonObject] =
    json.asObject.filter(_.keys.toSet == names).toRight("Invalid runtime process object fields")
  private def _string(obj: JsonObject, name: String): Either[String, String] =
    obj(name).flatMap(_.asString).toRight("Process field requires a string")
  private def _array(obj: JsonObject, name: String): Either[String, Vector[Json]] =
    obj(name).flatMap(_.asArray).toRight("Process field requires an array")
  private def _string_array(obj: JsonObject, name: String): Either[String, Vector[String]] =
    _array(obj, name).flatMap(values => _sequence(values.map(_.asString.toRight("Process array requires strings"))))
  private def _string_map(json: Json): Either[String, Map[String, String]] =
    json.asObject.toRight("Process field requires an object").flatMap(obj =>
      _sequence(obj.toVector.map { case (k, v) => v.asString.toRight("Process map requires strings").map(k -> _) }).map(_.toMap))
  private def _strings(values: Vector[String]): Json = Json.fromValues(values.map(Json.fromString))
  private def _valid[A](value: Consequence[A]): Either[String, A] = value match {
    case Consequence.Success(result) => Right(result)
    case Consequence.Failure(conclusion) if SbtExecutableLocation.isUnavailable(conclusion) =>
      Left(SbtExecutableLocation.unavailableMessage)
    case _ => Left("Invalid runtime process declaration")
  }
  private def _valid_v5[A](value: Consequence[A]): Either[String, A] = value match {
    case Consequence.Success(result) => Right(result)
    case Consequence.Failure(conclusion) => Left(conclusion.toString)
  }
  private def _sequence[A](values: Vector[Either[String, A]]): Either[String, Vector[A]] =
    values.foldLeft[Either[String, Vector[A]]](Right(Vector.empty)) { (acc, next) => for {
      prior <- acc
      value <- next
    } yield prior :+ value }
}
