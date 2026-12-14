package org.goldenport.cncf.workspace

import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.BasicFileAttributes
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.component.{Component, ComponentId}
import org.goldenport.cncf.context.ScopeContext

/*
 * @since   Oct. 15, 2026
 *  version Oct. 21, 2026
 * @version Nov. 16, 2026
 * @author  ASAMI, Tomoharu
 */
opaque type WorkspaceId = String

object WorkspaceId {
  private val _pattern = "[a-z][a-z0-9-]{0,63}".r

  def parseC(value: String): Consequence[WorkspaceId] =
    Option(value) match {
      case Some(_pattern()) => Consequence.success(value)
      case _ => Consequence.argumentFormatError("workspaceId", "safe logical workspace ID", "invalid")
    }

  extension (workspaceId: WorkspaceId) {
    def value: String = workspaceId
    def print: String = workspaceId
  }
}

opaque type WorkspaceRelativePath = String

object WorkspaceRelativePath {
  def parseC(value: String): Consequence[WorkspaceRelativePath] = {
    val text = Option(value).getOrElse("")
    val segments = text.split("/", -1).toVector
    if (text.isEmpty || text.startsWith("/") || text.matches("[A-Za-z]:.*") ||
      text.contains("\\") || text.exists(_.isControl) ||
      segments.exists(x => x.isEmpty || x == "." || x == ".."))
      Consequence.argumentFormatError("path", "normalized workspace-relative path", "invalid")
    else
      Consequence.success(text)
  }

  extension (path: WorkspaceRelativePath) {
    def value: String = path
    def print: String = path
  }
}

private[cncf] enum WorkspacePermission {
  case ReadOnly, Manage
}

private[cncf] final case class WorkspaceGrant(
  componentId: ComponentId,
  workspaceId: WorkspaceId,
  permission: WorkspacePermission
)

private[cncf] final case class SessionCandidateWorkspacePolicy(
  componentId: ComponentId,
  parent: WorkspaceId,
  alias: WorkspaceId,
  managedSource: Option[WorkspaceId] = None
)

/** One trusted binding, shared by semantic tools. Host paths never reach CAR data. */
private[cncf] final class WorkspaceBinding private (
  val workspaceId: WorkspaceId,
  private val _configured_root: Path,
  private val _canonical_root: Path,
  private val _file_key: Option[AnyRef],
  private val _dormant: Boolean = false,
  private val _guard: () => Consequence[Unit] = () => Consequence.unit,
  private val _unavailable: Boolean = false
) {
  /** Recheck configured symlinks and the canonical directory identity before use. */
  def workingDirectoryC: Consequence[Path] =
    if (_dormant || _unavailable) WorkspaceBinding.unavailableC else try {
      val current = _configured_root.toRealPath()
      val attributes = Files.readAttributes(current, classOf[BasicFileAttributes])
      if (current == _canonical_root && attributes.isDirectory &&
        Option(attributes.fileKey()) == _file_key)
        _guard().map(_ => _canonical_root)
      else
        WorkspaceBinding.unavailableC
    } catch {
      case NonFatal(_) => WorkspaceBinding.unavailableC
    }

  private[cncf] def isDormant: Boolean = _dormant
  private[cncf] def isUnavailable: Boolean = _unavailable
  private[cncf] def configuredRoot: Path = _configured_root

  /** Resolution seam only; no file content is read, written or enumerated here. */
  def resolveRelativeC(path: WorkspaceRelativePath): Consequence[Path] =
    _resolve_c(path.value)

  private[cncf] def resolveFileC(path: WorkspaceFilePath): Consequence[Path] =
    WorkspaceFilePath.parseC(path.value).flatMap(valid => _resolve_c(valid.value))

  /** Ordinary directory identity for cooperating nested-directory preparation. */
  private[cncf] def directoryIdentityC(path: WorkspaceFilePath): Consequence[Option[AnyRef]] =
    resolveFileC(path).flatMap { resolved =>
      try {
        val attributes = Files.readAttributes(resolved, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        if (attributes.isDirectory && !attributes.isSymbolicLink)
          workingDirectoryC.map(_ => Option(attributes.fileKey()))
        else WorkspaceBinding.unavailableC
      } catch {
        case NonFatal(_) => WorkspaceBinding.unavailableC
      }
    }

  private def _resolve_c(path: String): Consequence[Path] =
    workingDirectoryC.flatMap { root =>
      try {
        val candidate = root.resolve(path).normalize()
        val elements = root.relativize(candidate).iterator()
        var current = root
        var linked = false
        while (elements.hasNext && !linked) {
          current = current.resolve(elements.next())
          linked = Files.isSymbolicLink(current)
        }
        if (candidate.startsWith(root) && !linked)
          Consequence.success(candidate)
        else
          WorkspaceBinding.unavailableC
      } catch {
        case NonFatal(_) => WorkspaceBinding.unavailableC
      }
    }

  override def toString: String = s"WorkspaceBinding(${workspaceId.print})"
}

private[cncf] object WorkspaceBinding {
  def createC(workspaceId: WorkspaceId, root: Path): Consequence[WorkspaceBinding] =
    try {
      if (root == null || !root.isAbsolute)
        unavailableC
      else {
        val configured = root.normalize()
        val canonical = configured.toRealPath()
        val attributes = Files.readAttributes(canonical, classOf[BasicFileAttributes])
        if (attributes.isDirectory)
          Consequence.success(new WorkspaceBinding(
            workspaceId, configured, canonical, Option(attributes.fileKey())
          ))
        else
          unavailableC
      }
    } catch {
      case NonFatal(_) => unavailableC
    }

  def dormantC(workspaceId: WorkspaceId, root: Path): Consequence[WorkspaceBinding] =
    if (root == null || !root.isAbsolute || root.normalize() != root) unavailableC
    else Consequence.success(new WorkspaceBinding(workspaceId, root, root, None, true))

  def bindRuntimeC(workspaceId: WorkspaceId, root: Path, retainAbsent: Boolean): Consequence[WorkspaceBinding] =
    if (retainAbsent && root != null && root.isAbsolute && root.normalize() == root &&
        Files.notExists(root, LinkOption.NOFOLLOW_LINKS))
      Consequence.success(new WorkspaceBinding(workspaceId, root, root, None, _unavailable = true))
    else createC(workspaceId, root)

  def guardedC(workspaceId: WorkspaceId, root: Path, guard: () => Consequence[Unit]): Consequence[WorkspaceBinding] =
    createC(workspaceId, root).flatMap { binding =>
      if (binding._file_key.isEmpty) unavailableC
      else {
        val result = new WorkspaceBinding(workspaceId, binding._configured_root, binding._canonical_root, binding._file_key, false, guard)
        result.workingDirectoryC.map(_ => result)
      }
    }

  def unavailableC[A]: Consequence[A] =
    Consequence.argumentPolicyViolation(
      "workspace", "workspace.execution.root", "unchanged admitted directory", "unavailable"
    )
}

private[cncf] final class WorkspaceExecutionAdmission private (
  private val _bindings: Map[WorkspaceId, WorkspaceBinding],
  private val _grants: Map[(ComponentId, WorkspaceId), WorkspacePermission],
  private val _candidate_policies: Vector[SessionCandidateWorkspacePolicy]
) {
  private[cncf] def managedPolicyC(scope: ScopeContext, alias: WorkspaceId): Consequence[SessionCandidateWorkspacePolicy] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    policy <- _candidate_policies.find(p => p.componentId == owner && p.alias == alias && p.managedSource.nonEmpty)
      .map(Consequence.success).getOrElse(WorkspaceBinding.unavailableC)
    _ <- grantC(scope, alias, WorkspacePermission.Manage)
    _ <- grantC(scope, policy.parent, WorkspacePermission.Manage)
    _ <- grantC(scope, policy.managedSource.get, WorkspacePermission.Manage)
  } yield policy

  private[cncf] def managedBindingC(scope: ScopeContext, policy: SessionCandidateWorkspacePolicy, binding: WorkspaceBinding): Consequence[WorkspaceExecutionAdmission] = for {
    actual <- managedPolicyC(scope, policy.alias)
    original <- bindingC(policy.alias)
    _ <- if (actual == policy && original.isDormant && binding.workspaceId == policy.alias &&
      binding.configuredRoot == original.configuredRoot) binding.workingDirectoryC.map(_ => ()) else WorkspaceBinding.unavailableC
  } yield new WorkspaceExecutionAdmission(_bindings.updated(policy.alias, binding), _grants, _candidate_policies)

  private[cncf] def candidatePolicyC(scope: ScopeContext, parent: WorkspaceId,
    alias: WorkspaceId): Consequence[SessionCandidateWorkspacePolicy] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    policy <- _candidate_policies.find(x => x.componentId == owner && x.parent == parent && x.alias == alias && x.managedSource.isEmpty)
      .map(Consequence.success).getOrElse(Consequence.serviceUnavailable("Session candidate workspace host policy is not configured"))
    _ <- admitC(scope, parent, WorkspacePermission.Manage)
    _ <- admitC(scope, alias, WorkspacePermission.Manage)
  } yield policy

  private[cncf] def candidateBindingC(scope: ScopeContext, policy: SessionCandidateWorkspacePolicy,
    binding: WorkspaceBinding, observation: Boolean): Consequence[WorkspaceExecutionAdmission] = for {
    actual <- candidatePolicyC(scope, policy.parent, policy.alias)
    _ <- if (actual == policy) Consequence.unit else WorkspaceBinding.unavailableC
    selected <- if (binding != null && binding.workspaceId == policy.alias) binding.workingDirectoryC
      else WorkspaceBinding.unavailableC
    parent <- admitC(scope, policy.parent, WorkspacePermission.Manage).flatMap(_.workingDirectoryC)
    _ <- if (selected != parent && selected.startsWith(parent)) Consequence.unit else WorkspaceBinding.unavailableC
  } yield new WorkspaceExecutionAdmission(_bindings.updated(policy.alias, binding),
    if (observation) _grants.map { case (key, _) => key -> WorkspacePermission.ReadOnly }
    else _grants, _candidate_policies)

  def bindingC(workspaceId: WorkspaceId): Consequence[WorkspaceBinding] =
    _bindings.get(workspaceId).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation(
        "workspaceId", "workspace.execution.binding", "registered logical workspace", "unknown"
      )
    )

  private[cncf] def grantC(scope: ScopeContext, workspaceId: WorkspaceId, permission: WorkspacePermission): Consequence[Unit] = for {
    owner <- WorkspaceExecutionAdmission.componentIdC(scope)
    _ <- _grants.get(owner -> workspaceId) match {
      case Some(WorkspacePermission.Manage) => Consequence.unit
      case Some(WorkspacePermission.ReadOnly) if permission == WorkspacePermission.ReadOnly => Consequence.unit
      case _ => Consequence.argumentPolicyViolation("workspaceId", "workspace.execution.component-grant", "component workspace permission", "unapproved")
    }
  } yield ()

  def admitC(
    scope: ScopeContext,
    workspaceId: WorkspaceId,
    permission: WorkspacePermission
  ): Consequence[WorkspaceBinding] =
    for {
      binding <- bindingC(workspaceId)
      owner <- WorkspaceExecutionAdmission.componentIdC(scope)
      _ <- _grants.get(owner -> workspaceId) match {
        case Some(WorkspacePermission.Manage) => Consequence.unit
        case Some(WorkspacePermission.ReadOnly) if permission == WorkspacePermission.ReadOnly => Consequence.unit
        case _ => Consequence.argumentPolicyViolation(
          "workspaceId", "workspace.execution.component-grant", "component workspace permission", "unapproved"
        )
      }
      _ <- binding.workingDirectoryC
    } yield binding
}

private[cncf] object WorkspaceExecutionAdmission {
  def createC(roots: Vector[(WorkspaceId, Path)], grants: Vector[WorkspaceGrant]): Consequence[WorkspaceExecutionAdmission] =
    createC(roots, grants, Vector.empty)

  def createC(
    roots: Vector[(WorkspaceId, Path)],
    grants: Vector[WorkspaceGrant],
    candidatePolicies: Vector[SessionCandidateWorkspacePolicy]
  ): Consequence[WorkspaceExecutionAdmission] =
    createC(roots, grants, candidatePolicies, false)

  def createC(
    roots: Vector[(WorkspaceId, Path)],
    grants: Vector[WorkspaceGrant],
    candidatePolicies: Vector[SessionCandidateWorkspacePolicy],
    retainAbsent: Boolean
  ): Consequence[WorkspaceExecutionAdmission] =
    validateDeclarationsC(roots, grants, candidatePolicies).flatMap { _ =>
      roots.foldLeft(Consequence.success(Map.empty[WorkspaceId, WorkspaceBinding])) {
        case (acc, (id, root)) => for {
          bindings <- acc
          binding <- if (candidatePolicies.exists(p => p.alias == id && p.managedSource.nonEmpty)) WorkspaceBinding.dormantC(id, root)
            else WorkspaceBinding.bindRuntimeC(id, root, retainAbsent)
        } yield bindings.updated(id, binding)
      }.map(bindings => new WorkspaceExecutionAdmission(
        bindings, grants.map(x => (x.componentId -> x.workspaceId) -> x.permission).toMap, candidatePolicies
      ))
    }

  def validateDeclarationsC(
    roots: Vector[(WorkspaceId, Path)],
    grants: Vector[WorkspaceGrant],
    candidatePolicies: Vector[SessionCandidateWorkspacePolicy]
  ): Consequence[Unit] = {
    val ids = roots.map(_._1)
    val owners = grants.map(x => x.componentId -> x.workspaceId)
    if (ids.distinct.size != ids.size || owners.distinct.size != owners.size)
      Consequence.argumentPolicyViolation(
        "workspace", "workspace.execution.configuration", "unique bindings and component grants", "duplicate"
      )
    else if (grants.exists(x => x.componentId == null || x.permission == null || !ids.contains(x.workspaceId)))
      Consequence.argumentPolicyViolation(
        "workspace", "workspace.execution.configuration", "known workspace and actual component grant", "invalid"
      )
    else if (candidatePolicies == null || candidatePolicies.exists(p => p == null || p.componentId == null ||
      p.parent == p.alias || !ids.contains(p.parent) || !ids.contains(p.alias) ||
      !grants.contains(WorkspaceGrant(p.componentId, p.parent, WorkspacePermission.Manage)) ||
      !grants.contains(WorkspaceGrant(p.componentId, p.alias, WorkspacePermission.Manage))) ||
      candidatePolicies.map(p => (p.componentId, p.alias)).distinct.size != candidatePolicies.size ||
      candidatePolicies.filter(_.managedSource.nonEmpty).exists(p =>
        candidatePolicies.exists(q => (q != p && (q.alias == p.alias || q.parent == p.alias || q.managedSource.contains(p.alias))))) ||
      candidatePolicies.exists(p => p.managedSource.nonEmpty && grants.exists(g => g.workspaceId == p.alias && g.componentId != p.componentId)) ||
      candidatePolicies.exists(p => p.managedSource.exists(s => s == p.parent || s == p.alias || !ids.contains(s) ||
        !grants.contains(WorkspaceGrant(p.componentId, s, WorkspacePermission.Manage)))))
      Consequence.configurationInvalid("Candidate workspace policy requires distinct registered parent and alias with component Manage grants")
    else Consequence.unit
  }

  /** Labels and ScopeKind.Component alone are never component identity. */
  def componentIdC(scope: ScopeContext): Consequence[ComponentId] = {
    def _owner_(current: ScopeContext): Option[ComponentId] = current match {
      case context: Component.Context => Some(context.component.componentId)
      case _ => current.parent.flatMap(_owner_)
    }
    Option(scope).flatMap(_owner_).map(Consequence.success).getOrElse(
      Consequence.argumentPolicyViolation(
        "component", "workspace.execution.component-owner", "actual Component.Context ancestry", "absent"
      )
    )
  }
}
