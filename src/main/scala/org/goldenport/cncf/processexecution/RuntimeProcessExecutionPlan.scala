package org.goldenport.cncf.processexecution

import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import java.nio.file.{Files, Path, Paths}
import scala.util.control.NonFatal
import org.goldenport.cncf.workspace.*

/** Immutable host configuration. Parsing does not install a driver or grant caller authority. */
/*
 * @since   Oct.  7, 2026
 *  version Oct. 28, 2026
 *  version Nov. 20, 2026
 * @version Dec. 31, 2026
 * @author  ASAMI, Tomoharu
 */
private[cncf] final case class WorkspaceRuntimeDeclaration(identity: WorkspaceId, root: Path)

private[cncf] final case class ScalaToolRuntimeDeclaration(target: WorkspaceId, profile: String,
  operation: ScalaToolOperation, capability: ProcessCapabilityId, identity: String,
  pythonExecutable: Path, sandboxExecutable: Path, toolExecutable: Path, toolArguments: Vector[String],
  bspExecutable: Option[Path], bspArguments: Vector[String], rules: Vector[ScalaToolRule],
  writableCaches: Vector[Path], limits: ProcessExecutionLimits, environment: Map[String, String],
  bspHostJavaAlias: Option[Path] = None) {
  def usesHostJava: Boolean =
    toolExecutable == HostJava.executableSelector || bspExecutable.contains(HostJava.executableSelector)
}

private[cncf] final case class FlutterRuntimeDeclaration(target: WorkspaceId, profile: String,
  operation: FlutterOperation, capability: ProcessCapabilityId, identity: String,
  executable: Path, limits: ProcessExecutionLimits, environment: Map[String, String])

private[cncf] final case class ValidationCheckRuntimeDeclaration(
  target: WorkspaceId,
  checkIdentity: ValidationCheckId,
  purpose: ValidationCheckPurpose,
  adapter: String,
  capability: ProcessCapabilityId,
  identity: String,
  executable: Path,
  fixedArguments: Vector[String],
  limits: ProcessExecutionLimits,
  environment: Map[String, String]
)

private[cncf] final case class SbtRuntimeDeclaration(
  target: WorkspaceId,
  operation: SbtOperation,
  capability: ProcessCapabilityId,
  identity: String,
  sbtExecutable: Path,
  limits: ProcessExecutionLimits,
  environment: Map[String, String],
  testClasses: Vector[String] = Vector.empty,
  validationMode: Option[SbtValidationMode.Binding] = None,
  validationDiscovery: Option[SbtValidationDiscovery.Binding] = None, discoveredTests: Boolean = false,
  lintInput: Boolean = false,
  serialWrapper: Option[Path] = None,
  useHostJava: Boolean = false,
  suitePackage: Option[String] = None,
  launchProfile: SbtLaunchProfile = SbtLaunchProfile.Default
)

private[cncf] final case class GitRuntimeDeclaration(
  target: WorkspaceId,
  operation: GitOperationKind,
  capability: ProcessCapabilityId,
  identity: String,
  gitExecutable: Path,
  localBranch: GitBranchName,
  remote: String,
  remoteBranch: GitBranchName,
  endpoint: String,
  commitIdentity: Option[GitCommitIdentity],
  selectionId: Option[GitSelectionId],
  selectedPath: Option[GitPath],
  commitMessage: Option[String],
  limits: ProcessExecutionLimits,
  environment: Map[String, String],
  selectedPaths: Vector[GitPath] = Vector.empty,
  managedWorktree: Option[GitManagedWorktreeSelection] = None
)

private[cncf] final case class GitRepositoryRuntimeDeclaration(
  target: WorkspaceId,
  capability: ProcessCapabilityId,
  identity: String,
  gitExecutable: Option[Path],
  localBranch: GitBranchName,
  remote: String,
  remoteBranch: GitBranchName,
  endpoint: String,
  commitIdentity: GitCommitIdentity,
  limits: ProcessExecutionLimits,
  environment: Map[String, String]
)

private[cncf] final class RuntimeProcessExecutionPlan private (
  val programs: Vector[ProcessProgramDefinition],
  val grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
  val admission: ProcessExecutionAdmission,
  val schemaVersion: String,
  val workspaceDeclarations: Vector[WorkspaceRuntimeDeclaration],
  val workspaceGrants: Vector[WorkspaceGrant],
  val sbtDeclarations: Vector[SbtRuntimeDeclaration],
  val gitDeclarations: Vector[GitRuntimeDeclaration],
  val gitRepositoryDeclarations: Vector[GitRepositoryRuntimeDeclaration],
  val workspaceAdmissionOption: Option[WorkspaceExecutionAdmission],
  private[cncf] val _io_default_omissions: Map[(String, Int), Set[String]] = Map.empty,
  val validationCheckDeclarations: Vector[ValidationCheckRuntimeDeclaration] = Vector.empty,
  val candidatePolicies: Vector[SessionCandidateWorkspacePolicy] = Vector.empty,
  val workspaceInitializations: Vector[WorkspaceRootInitialization] = Vector.empty,
  val flutterDeclarations: Vector[FlutterRuntimeDeclaration] = Vector.empty,
  val scalaToolDeclarations: Vector[ScalaToolRuntimeDeclaration] = Vector.empty
) {
  /** Packaged defaults are active admission only. The host plan codec keeps its own declarations. */
  private[cncf] def withPackagedScalaToolsC(owner: ComponentId,
    bindings: Vector[PackagedScalaToolBinding]): Consequence[RuntimeProcessExecutionPlan] =
    admission.withPackagedScalaToolsC(owner, bindings).map { updated =>
      new RuntimeProcessExecutionPlan(programs, grants, updated, schemaVersion,
        workspaceDeclarations, workspaceGrants, sbtDeclarations, gitDeclarations, gitRepositoryDeclarations,
        workspaceAdmissionOption, _io_default_omissions, validationCheckDeclarations, candidatePolicies,
        workspaceInitializations, flutterDeclarations, scalaToolDeclarations)
    }

  private[cncf] def withPackagedProgramsC(
    owner: ComponentId,
    programs: Vector[ProcessProgramDefinition],
    disabled: Set[ProcessCapabilityId],
    unavailable: Map[ProcessCapabilityId, String] = Map.empty
  ): Consequence[RuntimeProcessExecutionPlan] =
    admission.withPackagedProgramsC(owner, programs, disabled, unavailable).map { updated =>
      new RuntimeProcessExecutionPlan(this.programs, grants, updated, schemaVersion,
        workspaceDeclarations, workspaceGrants, sbtDeclarations, gitDeclarations, gitRepositoryDeclarations,
        workspaceAdmissionOption, _io_default_omissions, validationCheckDeclarations, candidatePolicies,
        workspaceInitializations, flutterDeclarations, scalaToolDeclarations)
    }

  private[cncf] def _with_io_default_omissions(
    omissions: Map[(String, Int), Set[String]]
  ): RuntimeProcessExecutionPlan =
    new RuntimeProcessExecutionPlan(programs, grants, admission, schemaVersion,
      workspaceDeclarations, workspaceGrants, sbtDeclarations, gitDeclarations,
      gitRepositoryDeclarations, workspaceAdmissionOption, omissions, validationCheckDeclarations, candidatePolicies, workspaceInitializations, flutterDeclarations, scalaToolDeclarations)
}

private[cncf] object RuntimeProcessExecutionPlan {
  // Deliberately closed: a future Git kind requires an explicit family contract update.
  private val _repository_kinds = Vector(
    GitOperationKind.Branch, GitOperationKind.Root, GitOperationKind.Worktrees, GitOperationKind.RemoteTip, GitOperationKind.Head,
    GitOperationKind.Tree, GitOperationKind.Status, GitOperationKind.Shallow, GitOperationKind.Replacements,
    GitOperationKind.MergeHead, GitOperationKind.TrackingTip, GitOperationKind.Relation, GitOperationKind.MergeBase,
    GitOperationKind.StageFullState, GitOperationKind.IndexTree, GitOperationKind.UnmergedIndex, GitOperationKind.Fetch,
    GitOperationKind.FastForward, GitOperationKind.PendingMerge, GitOperationKind.CommitPending, GitOperationKind.Push,
    GitOperationKind.CreateCheckpoint, GitOperationKind.InstallCheckpoint, GitOperationKind.CommitMetadata,
    GitOperationKind.BlobContent, GitOperationKind.CheckPendingIndex, GitOperationKind.PendingDiff,
    GitOperationKind.PendingPaths, GitOperationKind.TreeChanges)

  // Recovery may add these exact source observations without granting them to the family.
  private val _repository_recovery_observations = Set(GitOperationKind.RepositoryDirectories,
    GitOperationKind.CandidateIndexChanges)

  def createC(
    programs: Vector[ProcessProgramDefinition],
    grants: Map[ComponentId, Vector[ProcessExecutionGrant]]
  ): Consequence[RuntimeProcessExecutionPlan] = {
    val capabilities = programs.map(_.capability).toSet
    for {
      _ <- programs.foldLeft(Consequence.unit) { (prior, definition) =>
        prior.flatMap(_ => ProcessExternalEffectPolicy.validateGenericDefinitionC(definition))
      }
      policy <- ProcessExecutionPolicy.createC(programs)
      _ <- if (programs.forall(p => p._sbt_metadata.isEmpty && p._git_metadata.isEmpty && p._validation_check_metadata.isEmpty &&
          p.argumentPolicy.admission == ProcessArgumentAdmission.Template &&
          p.allowedInputFiles == p.allowedInputFilePaths.keySet && p.allowedResourceTrees.isEmpty) &&
          grants.values.flatten.forall(g => g.maximumLimits == ProcessExecutionLimits.empty && g.resourceTreeLimits.isEmpty))
        Consequence.unit
      else Consequence.configurationInvalid("Runtime process V1 requires complete templates and path declarations without resource-tree or grant-limit extensions")
      _ <- if (grants.values.flatten.forall(g => capabilities.contains(g.capability))) Consequence.unit
        else Consequence.configurationInvalid("Process grants require declared runtime programs")
      admission <- ProcessExecutionAdmission.forComponentsC(policy, grants)
    } yield new RuntimeProcessExecutionPlan(programs, grants, admission,
      RuntimeProcessExecutionPlanCodec.SCHEMA, Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, None)
  }

  def createV2C(
    programs: Vector[ProcessProgramDefinition],
    grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
    workspaceDeclarations: Vector[WorkspaceRuntimeDeclaration],
    workspaceGrants: Vector[WorkspaceGrant],
    sbtDeclarations: Vector[SbtRuntimeDeclaration]
  ): Consequence[RuntimeProcessExecutionPlan] =
    _create_semantic_c(programs, grants, workspaceDeclarations, workspaceGrants, sbtDeclarations,
      Vector.empty, RuntimeProcessExecutionPlanCodec.SCHEMA_V2)

  def createV3C(
    programs: Vector[ProcessProgramDefinition],
    grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
    workspaceDeclarations: Vector[WorkspaceRuntimeDeclaration],
    workspaceGrants: Vector[WorkspaceGrant],
    sbtDeclarations: Vector[SbtRuntimeDeclaration],
    gitDeclarations: Vector[GitRuntimeDeclaration]
  ): Consequence[RuntimeProcessExecutionPlan] =
    _create_semantic_c(programs, grants, workspaceDeclarations, workspaceGrants, sbtDeclarations,
      gitDeclarations, RuntimeProcessExecutionPlanCodec.SCHEMA_V3)

  def createV5C(
    programs: Vector[ProcessProgramDefinition],
    grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
    workspaceDeclarations: Vector[WorkspaceRuntimeDeclaration],
    workspaceGrants: Vector[WorkspaceGrant],
    sbtDeclarations: Vector[SbtRuntimeDeclaration],
    gitDeclarations: Vector[GitRuntimeDeclaration],
    gitRepositoryDeclarations: Vector[GitRepositoryRuntimeDeclaration]
  ): Consequence[RuntimeProcessExecutionPlan] =
    _create_semantic_c(programs, grants, workspaceDeclarations, workspaceGrants, sbtDeclarations,
      gitDeclarations, RuntimeProcessExecutionPlanCodec.SCHEMA_V5, gitRepositoryDeclarations)

  def createV6C(
    programs: Vector[ProcessProgramDefinition],
    grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
    workspaceDeclarations: Vector[WorkspaceRuntimeDeclaration],
    workspaceGrants: Vector[WorkspaceGrant],
    sbtDeclarations: Vector[SbtRuntimeDeclaration],
    gitDeclarations: Vector[GitRuntimeDeclaration],
    gitRepositoryDeclarations: Vector[GitRepositoryRuntimeDeclaration],
    validationCheckDeclarations: Vector[ValidationCheckRuntimeDeclaration]
  ): Consequence[RuntimeProcessExecutionPlan] =
    _create_semantic_c(programs, grants, workspaceDeclarations, workspaceGrants, sbtDeclarations,
      gitDeclarations, RuntimeProcessExecutionPlanCodec.SCHEMA_V6, gitRepositoryDeclarations, validationCheckDeclarations)

  def createV7C(programs: Vector[ProcessProgramDefinition], grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
    workspaceDeclarations: Vector[WorkspaceRuntimeDeclaration], workspaceGrants: Vector[WorkspaceGrant],
    sbtDeclarations: Vector[SbtRuntimeDeclaration], gitDeclarations: Vector[GitRuntimeDeclaration],
    gitRepositoryDeclarations: Vector[GitRepositoryRuntimeDeclaration],
    validationCheckDeclarations: Vector[ValidationCheckRuntimeDeclaration],
    candidatePolicies: Vector[SessionCandidateWorkspacePolicy]): Consequence[RuntimeProcessExecutionPlan] =
    _create_semantic_c(programs, grants, workspaceDeclarations, workspaceGrants, sbtDeclarations,
      gitDeclarations, RuntimeProcessExecutionPlanCodec.SCHEMA_V7, gitRepositoryDeclarations,
      validationCheckDeclarations, candidatePolicies)

  private def _create_semantic_c(
    programs: Vector[ProcessProgramDefinition],
    grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
    workspacedeclarations: Vector[WorkspaceRuntimeDeclaration],
    workspacegrants: Vector[WorkspaceGrant],
    sbtdeclarations: Vector[SbtRuntimeDeclaration],
    gitdeclarations: Vector[GitRuntimeDeclaration],
    schema: String,
    gitrepositories: Vector[GitRepositoryRuntimeDeclaration] = Vector.empty,
    validationchecks: Vector[ValidationCheckRuntimeDeclaration] = Vector.empty,
    candidatepolicies: Vector[SessionCandidateWorkspacePolicy] = Vector.empty
  ): Consequence[RuntimeProcessExecutionPlan] =
    prepareSemanticC(RuntimeProcessExecutionPlanDeclaration(programs, grants, schema,
      workspacedeclarations, workspacegrants, sbtdeclarations, gitdeclarations, gitrepositories,
      validationchecks, candidatepolicies)).flatMap(bindPreparedC)

  def prepareSemanticC(declaration: RuntimeProcessExecutionPlanDeclaration,
    configuredJavaHome: Option[String] = None,
    environmentJavaHome: Option[String] = sys.env.get("JAVA_HOME")): Consequence[RuntimeSemanticPreparation] = {
    val programs = declaration.programs
    val grants = declaration.grants
    val workspacedeclarations = declaration.workspaceDeclarations
    val workspacegrants = declaration.workspaceGrants
    val sbtdeclarations = declaration.sbtDeclarations
    val gitdeclarations = declaration.gitDeclarations
    val gitrepositories = declaration.gitRepositoryDeclarations
    val validationchecks = declaration.validationCheckDeclarations
    val flutterdeclarations = declaration.flutterDeclarations
    val scalatooldeclarations = declaration.scalaToolDeclarations
    val candidatepolicies = declaration.candidatePolicies
    val schema = declaration.schemaVersion
    for {
    // Generic restrictions apply to generic declarations alone, before the
    // semantic tags are combined with the existing process policy.
    _ <- programs.foldLeft(Consequence.unit)((prior, definition) =>
      prior.flatMap(_ => ProcessExternalEffectPolicy.validateGenericDefinitionC(definition)))
    _ <- if (programs.forall(p => p._sbt_metadata.isEmpty && p._git_metadata.isEmpty && p._validation_check_metadata.isEmpty &&
        p.argumentPolicy.admission == ProcessArgumentAdmission.Template &&
        p.allowedInputFiles == p.allowedInputFilePaths.keySet && p.allowedResourceTrees.isEmpty)) Consequence.unit
      else Consequence.configurationInvalid("Runtime process V1 requires complete templates and path declarations without resource-tree or grant-limit extensions")
    _ <- if (schema == RuntimeProcessExecutionPlanCodec.SCHEMA_V11 || sbtdeclarations.forall(_.serialWrapper.isEmpty))
      Consequence.unit else Consequence.configurationInvalid("SBT serial wrapper selection requires runtime process schema v11")
    _ <- if (schema == RuntimeProcessExecutionPlanCodec.SCHEMA_V11 ||
        sbtdeclarations.forall(_.launchProfile == SbtLaunchProfile.Default))
      Consequence.unit else Consequence.configurationInvalid("SBT launch profile selection requires runtime process schema v11")
    _ <- if (!declaration.usesHostJava || schema == RuntimeProcessExecutionPlanCodec.SCHEMA_V11)
      Consequence.unit else Consequence.configurationInvalid("Host Java selection requires runtime process schema v11")
    _ <- if (scalatooldeclarations.forall(tool => !tool.usesHostJava || tool.operation.usesProvisionedLauncher))
      Consequence.unit else Consequence.configurationInvalid("Host Java selection requires direct Scala tool operations")
    _ <- if (!Set(RuntimeProcessExecutionPlanCodec.SCHEMA_V8, RuntimeProcessExecutionPlanCodec.SCHEMA_V9, RuntimeProcessExecutionPlanCodec.SCHEMA_V10, RuntimeProcessExecutionPlanCodec.SCHEMA_V11).contains(schema) || programs.forall { p =>
      val path = Paths.get(p._executable_location)
      path.isAbsolute && Files.isRegularFile(path) && Files.isExecutable(path)
    }) Consequence.unit else Consequence.configurationInvalid("Runtime executable is unavailable")
    expanded <- _expand_repositories_c(programs, grants, sbtdeclarations, gitdeclarations, gitrepositories,
      workspacegrants, validationchecks, flutterdeclarations, scalatooldeclarations)
    allgit = gitdeclarations ++ expanded
    effectivegrants = grants.map { case (owner, values) => owner -> values.flatMap { grant =>
      gitrepositories.find(_.capability == grant.capability) match {
        case Some(repository) => expanded.filter(_.target == repository.target).map(x => ProcessExecutionGrant(x.capability))
        case None => Vector(grant)
      }
    } }
    _ <- if (programs.forall(p => p._sbt_metadata.isEmpty && p._git_metadata.isEmpty && p._validation_check_metadata.isEmpty) &&
        sbtdeclarations.map(x => x.target -> x.operation).distinct.size == sbtdeclarations.size &&
        gitdeclarations.map(x => (x.target, x.operation, x.selectionId)).distinct.size == gitdeclarations.size &&
        validationchecks.map(x => x.target -> x.checkIdentity).distinct.size == validationchecks.size &&
        flutterdeclarations.map(x => (x.target, x.profile, x.operation)).distinct.size == flutterdeclarations.size &&
        scalatooldeclarations.map(x => (x.target, x.profile, x.operation)).distinct.size == scalatooldeclarations.size &&
        grants.keys.forall(owner => owner != null && ComponentId.parseC(owner.name).isSuccess) &&
        workspacedeclarations.forall(x => WorkspaceId.parseC(x.identity.value).isSuccess) &&
        workspacegrants.forall(g => g.componentId != null && ComponentId.parseC(g.componentId.name).isSuccess) &&
        grants.values.forall(gs => gs.map(_.capability).distinct.size == gs.size) &&
        grants.values.flatten.forall(g => g.maximumLimits == ProcessExecutionLimits.empty && g.resourceTreeLimits.isEmpty))
      Consequence.unit else Consequence.configurationInvalid("Invalid or duplicate runtime authority declaration")
    _ <- if (gitdeclarations.groupBy(_.target).values.forall { declarations =>
      declarations.count(_.operation == GitOperationKind.StageSelected) <= 128 &&
      declarations.count(_.operation == GitOperationKind.StageSelectedAll) <= 256 &&
      declarations.count(_.operation == GitOperationKind.CommitSelected) <= 64 &&
      declarations.count(_.operation == GitOperationKind.CheckSelectedIndex) <= 64 &&
      declarations.count(_.operation == GitOperationKind.SelectedIndexChanges) <= 64 &&
      declarations.count(_.operation == GitOperationKind.TreeEntries) <= 64 &&
      declarations.count(_.operation == GitOperationKind.CheckIgnore) <= 64 &&
      declarations.count(_.operation == GitOperationKind.PreparePurposeCandidate) <= 64 &&
      declarations.count(_.operation == GitOperationKind.MaterializePurposeCandidate) <= 64 &&
      declarations.count(_.operation == GitOperationKind.CommitPurposeCandidate) <= 64
    }) Consequence.unit else Consequence.configurationInvalid("Git selection declarations exceed the per-workspace bounds")
    _ <- if (gitdeclarations.filter(x => x.operation match {
      case GitOperationKind.CommitSelected | GitOperationKind.CheckSelectedIndex | GitOperationKind.SelectedIndexChanges | GitOperationKind.TreeEntries | GitOperationKind.CheckIgnore |
          GitOperationKind.PreparePurposeCandidate | GitOperationKind.MaterializePurposeCandidate | GitOperationKind.CommitPurposeCandidate => true
      case _ => false
    }).groupBy(x => x.target -> x.selectionId).values.forall(_.map(_.selectedPaths).distinct.size == 1))
      Consequence.unit else Consequence.configurationInvalid("Git selection declarations require identical ordered selected paths for each workspace and selection ID")
    _ <- WorkspaceExecutionAdmission.validateDeclarationsC(workspacedeclarations.map(x => x.identity -> x.root), workspacegrants, candidatepolicies)
    _ <- candidatepolicies.filter(_.managedSource.nonEmpty).foldLeft(Consequence.unit) { (prior, managed) => prior.flatMap { _ =>
      val roots = workspacedeclarations.map(x => x.identity -> x.root).toMap
      val source = managed.managedSource.get
      val matches = allgit.filter(g => g.target == source && g.managedWorktree.exists { selection =>
        selection.destination == managed.parent && roots.get(managed.parent).exists(parent =>
          roots.get(managed.alias).contains(parent.resolve(selection.relativePath.value).normalize()))
      })
      val selections = matches.flatMap(_.managedWorktree).distinct
      val allowed = effectivegrants.getOrElse(managed.componentId, Vector.empty).map(_.capability).toSet
      val physical = try {
        val parent = roots(managed.parent).toRealPath()
        val sourceRoot = roots(source).toRealPath()
        parent == roots(managed.parent) && !parent.startsWith(sourceRoot) && !sourceRoot.startsWith(parent)
      } catch { case NonFatal(_) => false }
      val valid = physical && Set(RuntimeProcessExecutionPlanCodec.SCHEMA_V8, RuntimeProcessExecutionPlanCodec.SCHEMA_V9, RuntimeProcessExecutionPlanCodec.SCHEMA_V10, RuntimeProcessExecutionPlanCodec.SCHEMA_V11).contains(schema) && selections.size == 1 &&
        matches.exists(g => g.operation == GitOperationKind.ReconnectManagedWorktree && allowed.contains(g.capability)) &&
        !validationchecks.exists(_.target == managed.alias) &&
        !declaration.workspaceInitializations.exists(x => x.alias == managed.alias || x.parent == managed.alias) &&
        roots.get(managed.alias).exists(a => roots.forall { case (id, root) =>
          if (id == managed.alias || id == managed.parent) true
          else try {
            val actual = root.toRealPath()
            !a.startsWith(actual) && !actual.startsWith(a) && !a.startsWith(root) && !root.startsWith(a)
          } catch { case NonFatal(_) => false }
        })
      if (valid) Consequence.unit else Consequence.configurationInvalid("Invalid managed provider source, alias, selection or grant")
    } }
    _ <- if ((sbtdeclarations.map(_.target) ++ allgit.map(_.target) ++ validationchecks.map(_.target) ++ flutterdeclarations.map(_.target) ++ scalatooldeclarations.map(_.target))
        .forall(id => workspacedeclarations.exists(_.identity == id))) Consequence.unit
      else Consequence.argumentPolicyViolation("workspaceId", "workspace.execution.binding", "registered logical workspace", "unknown")
    hostjava <- if (declaration.usesHostJava) HostJava.resolveC(configuredJavaHome, environmentJavaHome).map(Some(_))
      else Consequence.success(None)
    sbttagged <- sbtdeclarations.foldLeft(Consequence.success(Vector.empty[(WorkspaceId, PreparedSbtProgram)])) { (prior, declaration) => for {
      values <- prior
      discovery <- if (!declaration.discoveredTests) Consequence.success(declaration.validationDiscovery)
        else sbtdeclarations.filter(d => d.target == declaration.target && d.operation == SbtOperation.TestCompile)
          .flatMap(_.validationDiscovery) match {
            case Vector(value) if declaration.validationDiscovery.isEmpty => Consequence.success(Some(value))
            case _ => Consequence.configurationInvalid("Dynamic TestOnly requires exactly one same-workspace opted-in TestCompile owner")
          }
      java = hostjava.filter(_ => declaration.useHostJava)
      definition <- SbtProgramDefinition.prepareC(declaration.operation, declaration.capability,
        declaration.identity, declaration.sbtExecutable, declaration.limits,
        java.fold(declaration.environment)(_.sbtEnvironment(declaration.environment)),
        declaration.testClasses,
        declaration.validationMode, discovery, declaration.discoveredTests, declaration.lintInput, declaration.serialWrapper,
        java.map(_.home), declaration.suitePackage, declaration.launchProfile)
    } yield values :+ (declaration.target -> definition) }
    gittagged <- allgit.foldLeft(Consequence.success(Vector.empty[(WorkspaceId, PreparedGitProgram)])) { (prior, declaration) => for {
      values <- prior
      definition <- GitProgramDefinition.prepareC(declaration.operation, declaration.capability,
        declaration.identity, declaration.gitExecutable, declaration.localBranch, declaration.remote,
        declaration.remoteBranch, declaration.endpoint, declaration.commitIdentity, declaration.selectionId,
        declaration.selectedPath, declaration.commitMessage, declaration.limits, declaration.environment, declaration.selectedPaths,
        declaration.managedWorktree)
    } yield values :+ (declaration.target -> definition) }
    checktagged <- validationchecks.foldLeft(Consequence.success(Vector.empty[(WorkspaceId, PreparedValidationCheckProgram)])) { (prior, declaration) => for {
      values <- prior
      _ <- WorkspaceId.parseC(declaration.target.value)
      definition <- ValidationCheckProgramDefinition.prepareC(declaration.checkIdentity, declaration.purpose, declaration.adapter,
        declaration.capability, declaration.identity, declaration.executable, declaration.fixedArguments,
        declaration.limits, declaration.environment)
    } yield values :+ (declaration.target -> definition) }
    fluttertagged <- flutterdeclarations.foldLeft(Consequence.success(Vector.empty[(WorkspaceId, PreparedFlutterProgram)])) { (prior, declaration) => for {
      values <- prior
      definition <- FlutterProgramDefinition.prepareC(declaration.profile, declaration.operation, declaration.capability,
        declaration.identity, declaration.executable, declaration.limits, declaration.environment)
    } yield values :+ (declaration.target -> definition) }
    scalatooltagged <- scalatooldeclarations.foldLeft(Consequence.success(Vector.empty[(WorkspaceId, PreparedScalaToolProgram)])) { (prior, declaration) => for {
      values <- prior
      _ <- if (declaration.writableCaches.forall { cache => workspacedeclarations.forall { workspace =>
        try {
          val actual = cache.toRealPath()
          val root = if (Files.exists(workspace.root)) workspace.root.toRealPath() else workspace.root.toAbsolutePath.normalize()
          !actual.startsWith(root) && !root.startsWith(actual)
        } catch { case NonFatal(_) => false }
      } }) Consequence.unit else Consequence.configurationInvalid("Scala tool caches must be outside every admitted workspace")
      definition <- ScalaToolProgramDefinition.prepareC(
        hostjava.filter(_ => declaration.usesHostJava).fold(declaration)(_.scalaTool(declaration)))
    } yield values :+ (declaration.target -> definition) }
    tagged = sbttagged.map(_._2.definition) ++ gittagged.map(_._2.definition) ++ checktagged.map(_._2.definition) ++ fluttertagged.map(_._2.definition) ++ scalatooltagged.map(_._2.definition)
    _ <- if (Set(RuntimeProcessExecutionPlanCodec.SCHEMA_V8, RuntimeProcessExecutionPlanCodec.SCHEMA_V9, RuntimeProcessExecutionPlanCodec.SCHEMA_V10, RuntimeProcessExecutionPlanCodec.SCHEMA_V11).contains(schema))
      (programs ++ tagged).foldLeft(Consequence.unit)((prior, definition) =>
        prior.flatMap(_ => ProcessProgramDefinition.validatePreparedArgumentsC(definition)))
      else Consequence.unit
    _ <- if (!Set(RuntimeProcessExecutionPlanCodec.SCHEMA_V6, RuntimeProcessExecutionPlanCodec.SCHEMA_V7, RuntimeProcessExecutionPlanCodec.SCHEMA_V8, RuntimeProcessExecutionPlanCodec.SCHEMA_V9, RuntimeProcessExecutionPlanCodec.SCHEMA_V10, RuntimeProcessExecutionPlanCodec.SCHEMA_V11).contains(schema) ||
        (programs ++ tagged).map(_.safeProgramIdentity).distinct.size == (programs ++ tagged).size)
      Consequence.unit else Consequence.configurationInvalid("Runtime process safe identities must be unique across all program families")
    policy <- ProcessExecutionPolicy.createC(programs ++ tagged)
    _ <- if (effectivegrants.values.flatten.forall(g => (programs ++ tagged).exists(_.capability == g.capability)))
      Consequence.unit else Consequence.configurationInvalid("Process grants require declared runtime programs")
    _ <- if (grants.forall { case (owner, values) => values.forall { grant =>
      sbtdeclarations.filter(_.capability == grant.capability).forall { declaration =>
        workspacegrants.exists(g => g.componentId == owner && g.workspaceId == declaration.target &&
          g.permission == WorkspacePermission.Manage)
      } && validationchecks.filter(_.capability == grant.capability).forall { declaration =>
        workspacegrants.exists(g => g.componentId == owner && g.workspaceId == declaration.target &&
          g.permission == WorkspacePermission.Manage)
      } && flutterdeclarations.filter(_.capability == grant.capability).forall { declaration =>
        workspacegrants.exists(g => g.componentId == owner && g.workspaceId == declaration.target &&
          g.permission == WorkspacePermission.Manage)
      } && scalatooldeclarations.filter(_.capability == grant.capability).forall { declaration =>
        workspacegrants.exists(g => g.componentId == owner && g.workspaceId == declaration.target &&
          g.permission == WorkspacePermission.Manage)
      } && gitdeclarations.filter(_.capability == grant.capability).forall { declaration =>
        workspacegrants.exists(g => g.componentId == owner && g.workspaceId == declaration.target &&
          (g.permission == WorkspacePermission.Manage || g.permission == declaration.operation.permission))
      }
    } }) Consequence.unit else Consequence.configurationInvalid("Build process grants require the same owner's Manage workspace grant")
  } yield RuntimeSemanticPreparation(declaration, effectivegrants, sbttagged, gittagged, checktagged, fluttertagged, scalatooltagged)
  }

  def bindPreparedC(prepared: RuntimeSemanticPreparation): Consequence[RuntimeProcessExecutionPlan] =
    bindPreparedC(prepared, false)

  def bindPreparedC(prepared: RuntimeSemanticPreparation, retainAbsent: Boolean): Consequence[RuntimeProcessExecutionPlan] = {
    val declaration = prepared.declaration
    def _bind_c_[A](values: Vector[(WorkspaceId, A)], workspace: WorkspaceExecutionAdmission,
      bind: (A, WorkspaceBinding) => Consequence[ProcessProgramDefinition]): Consequence[Vector[ProcessProgramDefinition]] =
      values.foldLeft(Consequence.success(Vector.empty[ProcessProgramDefinition])) { (prior, entry) => for {
        previous <- prior
        binding <- workspace.bindingC(entry._1)
        definition <- bind(entry._2, binding)
      } yield previous :+ definition }
    for {
      workspace <- WorkspaceExecutionAdmission.createC(declaration.workspaceDeclarations.map(x => x.identity -> x.root),
        declaration.workspaceGrants, declaration.candidatePolicies, retainAbsent)
      sbt <- _bind_c_(prepared.sbt, workspace, (program: PreparedSbtProgram, binding: WorkspaceBinding) =>
        if (!binding.isDormant && !binding.isUnavailable) program.bindC(binding)
        else Consequence.success(ProcessProgramDefinition.bindPrepared(program.definition,
          sbt = Some(SbtProgramMetadata(binding, program.operation, program.testclasses,
            validationMode = program.validationmode, discovery = program.discovery,
            discoveredTests = program.discoveredtests, lintEnabled = program.lintenabled,
            serialWrapper = program.serialwrapper, suitePackage = program.suitepackage,
            launchProfile = program.launchprofile)))))
      git <- _bind_c_(prepared.git, workspace, (program: PreparedGitProgram, binding: WorkspaceBinding) =>
        if (!binding.isDormant && !binding.isUnavailable) program.bindC(binding)
        else Consequence.success(ProcessProgramDefinition.bindPrepared(program.definition, git = Some(program.parameters.bind(binding)))))
      checks <- _bind_c_(prepared.checks, workspace, (program: PreparedValidationCheckProgram, binding: WorkspaceBinding) =>
        if (!binding.isUnavailable) program.bindC(binding)
        else Consequence.success(ProcessProgramDefinition.bindPrepared(program.definition,
          check = Some(ValidationCheckProgramMetadata(binding, program.checkidentity, program.purpose)))))
      flutter <- _bind_c_(prepared.flutter, workspace, (program: PreparedFlutterProgram, binding: WorkspaceBinding) => program.bindC(binding))
      scalatools <- _bind_c_(prepared.scalaTools, workspace, (program: PreparedScalaToolProgram, binding: WorkspaceBinding) => program.bindC(binding))
      policy <- ProcessExecutionPolicy.createC(declaration.programs ++ sbt ++ git ++ checks ++ flutter ++ scalatools)
      admission <- ProcessExecutionAdmission.forComponentsC(policy, prepared.effectivegrants)
    } yield new RuntimeProcessExecutionPlan(declaration.programs, declaration.grants, admission,
      declaration.schemaVersion, declaration.workspaceDeclarations, declaration.workspaceGrants,
      declaration.sbtDeclarations, declaration.gitDeclarations, declaration.gitRepositoryDeclarations, Some(workspace),
      validationCheckDeclarations = declaration.validationCheckDeclarations, candidatePolicies = declaration.candidatePolicies,
      workspaceInitializations = declaration.workspaceInitializations, flutterDeclarations = declaration.flutterDeclarations, scalaToolDeclarations = declaration.scalaToolDeclarations)
  }

  private def _expand_repositories_c(
    programs: Vector[ProcessProgramDefinition],
    grants: Map[ComponentId, Vector[ProcessExecutionGrant]],
    sbtdeclarations: Vector[SbtRuntimeDeclaration],
    gitdeclarations: Vector[GitRuntimeDeclaration],
    repositories: Vector[GitRepositoryRuntimeDeclaration],
    workspacegrants: Vector[WorkspaceGrant],
    validationchecks: Vector[ValidationCheckRuntimeDeclaration],
    flutterdeclarations: Vector[FlutterRuntimeDeclaration],
    scalatooldeclarations: Vector[ScalaToolRuntimeDeclaration]
  ): Consequence[Vector[GitRuntimeDeclaration]] = for {
    _ <- if (repositories.forall(x => x.capability != null &&
        x.capability.print.matches("[a-z][a-z0-9-]{0,31}") && x.identity != null &&
        x.identity.matches("[a-z][a-z0-9-]{0,31}") && x.commitIdentity != null) &&
        repositories.map(_.target).distinct.size == repositories.size &&
        !repositories.exists(x => gitdeclarations.exists(g => g.target == x.target && !g.operation.selected &&
          !_repository_recovery_observations.contains(g.operation) &&
          !GitManagedWorktreeExecution.isManaged(g.operation))))
      Consequence.unit else Consequence.configurationInvalid("Invalid, duplicate or overlapping Git repository declaration")
    expanded <- repositories.foldLeft(Consequence.success(Vector.empty[GitRuntimeDeclaration])) { (prior, repository) => for {
      previous <- prior
      executable <- _repository_executable_c(repository)
      expanded <- _repository_kinds.foldLeft(Consequence.success(previous)) { (acc, kind) => for {
        values <- acc
        capability <- ProcessCapabilityId.parseC(repository.capability.print + "-" + kind.wireName)
      } yield values :+ GitRuntimeDeclaration(repository.target, kind, capability,
        repository.identity + "-" + kind.wireName, executable._1, repository.localBranch,
        repository.remote, repository.remoteBranch, repository.endpoint,
        if (kind.requiresIdentity) Some(repository.commitIdentity) else None,
        None, None, None, repository.limits, executable._2) }
    } yield expanded }
    declaredcapabilities = programs.map(_.capability) ++ sbtdeclarations.map(_.capability) ++
      gitdeclarations.map(_.capability) ++ validationchecks.map(_.capability) ++ flutterdeclarations.map(_.capability) ++ scalatooldeclarations.map(_.capability) ++
      repositories.map(_.capability)
    capabilities = declaredcapabilities ++ expanded.map(_.capability)
    identities = programs.map(_.safeProgramIdentity) ++ sbtdeclarations.map(_.identity) ++
      gitdeclarations.map(_.identity) ++ validationchecks.map(_.identity) ++ flutterdeclarations.map(_.identity) ++ scalatooldeclarations.map(_.identity) ++
      repositories.map(_.identity) ++ expanded.map(_.identity)
    publiccapabilities = declaredcapabilities.toSet
    _ <- if (repositories.isEmpty || (capabilities.distinct.size == capabilities.size && identities.distinct.size == identities.size))
      Consequence.unit else Consequence.configurationInvalid("Git repository capability or identity collision")
    _ <- if (grants.values.flatten.forall(g => publiccapabilities.contains(g.capability))) Consequence.unit
      else Consequence.configurationInvalid("Process grants require declared public capabilities")
    _ <- if (grants.forall { case (owner, values) => values.forall { grant =>
      repositories.filter(_.capability == grant.capability).forall { repository =>
        workspacegrants.exists(g => g.componentId == owner && g.workspaceId == repository.target &&
          g.permission == WorkspacePermission.Manage)
      }
    } }) Consequence.unit else Consequence.configurationInvalid("Git repository grants require the same owner's Manage workspace grant")
  } yield expanded

  private def _repository_executable_c(
    repository: GitRepositoryRuntimeDeclaration
  ): Consequence[(Path, Map[String, String])] = repository.gitExecutable match {
    // Explicit overrides are validated by GitProgramDefinition, without PATH fallback.
    case Some(path) => Consequence.success(path -> repository.environment)
    case None => try {
      val path = Option(repository.environment).flatMap(_.get("PATH")).orElse(sys.env.get("PATH"))
      val directories = path.toVector.flatMap(_.split(java.io.File.pathSeparator, -1)).map(Paths.get(_))
      if (repository.environment == null || directories.isEmpty ||
          directories.exists(x => x.toString.isEmpty || !x.isAbsolute))
        Consequence.configurationInvalid("Git repository requires git on an absolute, nonempty PATH")
      else directories.iterator.map(_.resolve("git")).find(x => Files.isRegularFile(x) && Files.isExecutable(x)) match {
        case Some(executable) => Consequence.success(executable.toRealPath() -> (repository.environment + ("PATH" -> path.get)))
        case None => Consequence.configurationInvalid("Git repository executable git is unavailable on PATH")
      }
    } catch { case NonFatal(_) => Consequence.configurationInvalid("Git repository executable git is unavailable on a valid PATH") }
    case null => Consequence.configurationInvalid("Invalid Git repository executable override")
  }
}
