package org.goldenport.cncf.workspace

import java.io.{ByteArrayOutputStream, IOException, OutputStream}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.nio.file.{FileAlreadyExistsException, Files, LinkOption, NoSuchFileException, Path, StandardCopyOption, StandardOpenOption}
import java.nio.file.attribute.{BasicFileAttributes, PosixFileAttributeView}
import java.util.zip.{CRC32, GZIPOutputStream, Inflater}
import scala.util.Using
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.effect.{ExternalEffect, ExternalEffectKind}
import org.goldenport.cncf.resource.{ResourceReadAcquisition, ResourceReadLimits, ResourceTreeAccess, ResourceTreeEntry, ResourceTreeSelection, ResourceTreeQueryLimits}

/*
 * @since   Oct. 15, 2026
 *  version Oct. 21, 2026
 *  version Oct. 29, 2026
 *  version Oct. 31, 2026
 *  version Nov. 21, 2026
 * @version Dec. 20, 2026
 * @author  ASAMI, Tomoharu
 */
final case class FileTarget(workspaceId: WorkspaceId)

/** Finite File snapshot admission; generic resource-tree defaults stay unchanged. */
object FileSnapshotLimits {
  val maximum: ResourceTreeQueryLimits = ResourceTreeQueryLimits(
    maxDepth = 64, maxVisitedDirectories = 100000, maxEntries = 65536,
    maxEntryBytes = 16L * 1024L * 1024L, maxTotalBytes = 128L * 1024L * 1024L)
  val default: ResourceTreeQueryLimits = maximum
}

/** Complete immutable selected bytes from one admitted workspace root.
  * The target is the authority-bound logical root, never a physical host path.
  */
final case class FileReadSnapshotResult(target: FileTarget, selection: ResourceTreeSelection,
  limits: ResourceTreeQueryLimits, entries: Vector[ResourceTreeEntry]) {
  def totalByteSize: Long = entries.foldLeft(0L)(_ + _.byteSize)
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileRead, target.workspaceId)
  override def toString: String = s"FileReadSnapshotResult($target,FileRead)"
}

/** Explicit finite budgets carry no workspace authority. */
final case class FileReadPolicy(limits: ResourceReadLimits) {
  require(limits != null, "File read limits are required")
}

final case class FileWritePolicy(limits: ResourceReadLimits) {
  require(limits != null, "File write limits are required")
}

enum FileRepresentation {
  case Identity, Gzip
}

enum FileDeleteOutcome {
  case Deleted, Absent, Conflict, Failed
}

final case class FileDeleteResult(target: FileTarget, path: WorkspaceFilePath, outcome: FileDeleteOutcome) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileWrite, target.workspaceId)
  override def toString: String = s"FileDeleteResult($target,$outcome,FileWrite)"
}

enum FilePrepareDirectoryOutcome {
  case Created, AlreadyPresent, Conflict
}

final case class FilePrepareDirectoryResult(target: FileTarget, path: WorkspaceFilePath, outcome: FilePrepareDirectoryOutcome) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileWrite, target.workspaceId)
  override def toString: String = s"FilePrepareDirectoryResult($target,$outcome,FileWrite)"
}

final case class FileReadBytesResult(target: FileTarget, path: WorkspaceFilePath, representation: FileRepresentation, bytes: Option[Vector[Byte]]) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileRead, target.workspaceId)
  override def toString: String = s"FileReadBytesResult($target,$representation,FileRead)"
}

/** Metadata is an observation of the path, not a certificate of byte identity. */
final class FileSourceIncarnation private[workspace] (private val _key: AnyRef) {
  override def equals(other: Any): Boolean = other match {
    case that: FileSourceIncarnation => _key == that._key
    case _ => false
  }
  override def hashCode: Int = _key.hashCode
  override def toString: String = "FileSourceIncarnation"
}
final case class FileSourceVersion(incarnation: Option[FileSourceIncarnation], size: Long, modifiedMillis: Long, createdMillis: Long)
enum FileSourceStability {
  case Changed, Unknown
}
final case class FileObservedReadResult(target: FileTarget, path: WorkspaceFilePath,
  bytes: Option[Vector[Byte]], before: Option[FileSourceVersion], after: Option[FileSourceVersion],
  stability: FileSourceStability) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileRead, target.workspaceId)
  override def toString: String = s"FileObservedReadResult($target,$stability,FileRead)"
}
final case class FileRootSeparationResult(source: FileTarget, destination: FileTarget) {
  override def toString: String = s"FileRootSeparationResult($source,$destination)"
}

final case class FileWriteBytesResult(target: FileTarget, path: WorkspaceFilePath, representation: FileRepresentation, outcome: FileWriteOutcome) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileWrite, target.workspaceId)
  override def toString: String = s"FileWriteBytesResult($target,$representation,$outcome,FileWrite)"
}

/** Literal POSIX relative filename; interpretation revalidates even copied values. */
final case class WorkspaceFilePath private (value: String) {
  override def toString: String = "WorkspaceFilePath"
}

object WorkspaceFilePath {
  def parseC(value: String): Consequence[WorkspaceFilePath] = {
    val text = Option(value).getOrElse("")
    val segments = text.split("/", -1).toVector
    try {
      val path = Path.of(text)
      if (text.isEmpty || text.indexOf('\u0000') >= 0 || text.startsWith("/") ||
          text.matches("(?s)[A-Za-z]:[/\\\\].*") || text.startsWith("\\\\") ||
          segments.exists(x => x.isEmpty || x == "." || x == "..") ||
          path.isAbsolute || path.normalize().startsWith(".."))
        _invalid_c
      else
        Consequence.success(new WorkspaceFilePath(text))
    } catch {
      case NonFatal(_) => _invalid_c
    }
  }

  private def _invalid_c: Consequence[WorkspaceFilePath] =
    Consequence.argumentFormatError("path", "literal workspace-relative filename", "invalid")
}

final case class FileReadTextResult(target: FileTarget, path: WorkspaceFilePath, text: Option[String]) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileRead, target.workspaceId)
  override def toString: String = s"FileReadTextResult($target,FileRead)"
}

enum FileWriteMode {
  case CreateNew
  case UpdateExisting(expectedText: String)

  override def toString: String = this match {
    case CreateNew => "CreateNew"
    case UpdateExisting(_) => "UpdateExisting"
  }
}

enum FileWriteConflict {
  case AlreadyExists, Missing, Changed
}

enum FileWriteOutcome {
  case Created, Updated
  case Conflict(reason: FileWriteConflict)
}

final case class FileWriteTextResult(target: FileTarget, path: WorkspaceFilePath, outcome: FileWriteOutcome) {
  def effect: ExternalEffect = ExternalEffect(ExternalEffectKind.FileWrite, target.workspaceId)
  override def toString: String = s"FileWriteTextResult($target,$outcome,FileWrite)"
}

/** Direct adapter owned by the current UoW, using the shared trusted workspace binding. */
private[cncf] object WorkspaceFileExecution {
  def readSnapshotC(context: ExecutionContext, target: FileTarget,
    selection: ResourceTreeSelection, requested: ResourceTreeQueryLimits): Consequence[FileReadSnapshotResult] =
    if (target == null || selection == null || requested == null)
      _invalid_intent_c
    else for {
      _ <- WorkspaceId.parseC(target.workspaceId.value)
      _ <- selection.validateC
      _ <- FileSnapshotLimits.maximum.tightenC(requested)
      admission <- Option(context).flatMap(_.workspaceExecutionAdmissionOption)
        .map(Consequence.success).getOrElse(Consequence.serviceUnavailable("Workspace execution service is unavailable"))
      binding <- admission.admitC(context.cncfCore.scope, target.workspaceId, WorkspacePermission.ReadOnly)
      readlimits <- context.resourceReadLimitsC
      effective = requested.copy(maxEntryBytes = math.min(requested.maxEntryBytes, readlimits.maximumBytes.toLong))
      root <- binding.workingDirectoryC
      entries <- ResourceTreeAccess.selectedSnapshotC(root, selection, effective, (relative, maximum) => for {
        path <- WorkspaceFilePath.parseC(relative)
        resolved <- binding.resolveFileC(path)
        bytes <- _guard_c(_read_bytes_c(resolved, ResourceReadLimits(math.max(1, maximum))))
        present <- bytes.map(Consequence.success).getOrElse(Consequence.resourceInvalid("selected resource tree file disappeared"))
      } yield present)
      after <- binding.workingDirectoryC
      _ <- if (root == after) Consequence.unit else _unavailable_c
    } yield FileReadSnapshotResult(target, selection, effective, entries)

  /** Portable NIO cannot bind path metadata to the opened descriptor; equality remains Unknown. */
  def readObservedC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    policy: FileReadPolicy): Consequence[FileObservedReadResult] =
    readObservedWithHookC(context, target, path, policy, () => ())

  private[workspace] def readObservedWithHookC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    policy: FileReadPolicy, afterRead: () => Unit): Consequence[FileObservedReadResult] =
    if (target == null || policy == null || policy.limits == null || afterRead == null) _invalid_intent_c
    else _admit_c(context, target, path, WorkspacePermission.ReadOnly).flatMap { case (binding, _, validpath) =>
      _guard_c {
        for {
          resolved <- binding.resolveFileC(validpath)
          before <- _attributes_c(resolved)
          bytes <- _read_bytes_c(resolved, policy.limits)
          _ = afterRead()
          resolvedafter <- binding.resolveFileC(validpath)
          after <- _attributes_c(resolvedafter)
          beforeversion = before.map(_source_version)
          afterversion = after.map(_source_version)
          stability = observationStability(beforeversion, afterversion, bytes.map(_.size.toLong))
        } yield FileObservedReadResult(target, validpath, bytes, beforeversion, afterversion, stability)
      }
    }

  private[workspace] def observationStability(before: Option[FileSourceVersion], after: Option[FileSourceVersion],
    byteSize: Option[Long]): FileSourceStability =
    if (before != after || byteSize.isDefined != before.isDefined || byteSize.exists(x => before.exists(_.size != x)))
      FileSourceStability.Changed else FileSourceStability.Unknown

  private def _source_version(attributes: BasicFileAttributes): FileSourceVersion =
    FileSourceVersion(Option(attributes.fileKey()).map(x => new FileSourceIncarnation(x)),
      attributes.size(), attributes.lastModifiedTime().toMillis, attributes.creationTime().toMillis)

  /** Check current real roots and filesystem aliases, after both grants are admitted. */
  def separateRootsC(context: ExecutionContext, source: FileTarget, destination: FileTarget): Consequence[FileRootSeparationResult] =
    if (source == null || destination == null) _invalid_intent_c
    else for {
      _ <- WorkspaceId.parseC(source.workspaceId.value)
      _ <- WorkspaceId.parseC(destination.workspaceId.value)
      admission <- Option(context).flatMap(_.workspaceExecutionAdmissionOption)
        .map(Consequence.success).getOrElse(Consequence.serviceUnavailable("Workspace execution service is unavailable"))
      src <- admission.admitC(context.cncfCore.scope, source.workspaceId, WorkspacePermission.ReadOnly)
      dst <- admission.admitC(context.cncfCore.scope, destination.workspaceId, WorkspacePermission.Manage)
      result <- _guard_c {
        for {
          a <- src.workingDirectoryC
          b <- dst.workingDirectoryC
          _ <- if (_roots_overlap(a, b)) _unavailable_c[Unit] else Consequence.unit
          againa <- src.workingDirectoryC
          againb <- dst.workingDirectoryC
          _ <- if (a == againa && b == againb) Consequence.unit else _unavailable_c[Unit]
        } yield FileRootSeparationResult(source, destination)
      }
    } yield result

  private def _roots_overlap(a: Path, b: Path): Boolean = {
    def _ancestors_(p: Path): Vector[Path] =
      Iterator.iterate(p)(_.getParent).takeWhile(_ != null).toVector
    a.startsWith(b) || b.startsWith(a) ||
      _ancestors_(a).exists(Files.isSameFile(_, b)) || _ancestors_(b).exists(Files.isSameFile(_, a))
  }

  def prepareDirectoryC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath): Consequence[FilePrepareDirectoryResult] =
    _admit_c(context, target, path, WorkspacePermission.Manage).flatMap { case (binding, _, validpath) =>
      binding.synchronized {
        _guard_c {
          _prepare_directory_c(binding, validpath).map(outcome => FilePrepareDirectoryResult(target, validpath, outcome))
        }
      }
    }

  def deleteC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath): Consequence[FileDeleteResult] =
    _admit_workspace_c(context, target, path, WorkspacePermission.Manage).flatMap { case (binding, validpath) =>
      binding.synchronized {
        // Initial resolution and parent checks reject unsafe paths before any effect.
        for {
          root <- binding.workingDirectoryC
          rootattrs <- _directory_identity_c(root)
          destination <- binding.resolveFileC(validpath)
          parents <- _delete_parents_c(binding, validpath)
        } yield {
          val outcome = try {
            def _stable_(): Boolean = {
              val currentroot = binding.workingDirectoryC.toOption
              val currentpath = binding.resolveFileC(validpath).toOption
              val rootkey = _directory_identity_c(root).toOption
              val currentparents = _delete_parents_c(binding, validpath).toOption
              currentroot.contains(root) && currentpath.contains(destination) &&
                rootkey.contains(rootattrs) && currentparents.contains(parents)
            }
            def _leaf_(): Option[BasicFileAttributes] =
              try Some(Files.readAttributes(destination, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS))
              catch { case _: NoSuchFileException => None }
            val first = _leaf_()
            first match {
              case Some(a) if a.isSymbolicLink => FileDeleteOutcome.Conflict
              case Some(a) if !a.isRegularFile => FileDeleteOutcome.Conflict
              case Some(a) if a.fileKey() == null => FileDeleteOutcome.Conflict
              case None =>
                if (_leaf_().nonEmpty || !_stable_()) FileDeleteOutcome.Conflict else FileDeleteOutcome.Absent
              case Some(a) =>
                if (!_stable_()) FileDeleteOutcome.Conflict
                else _leaf_() match {
                  case Some(b) if b.isRegularFile && !b.isSymbolicLink && b.fileKey() != null &&
                      a.fileKey() == b.fileKey() && a.size() == b.size() &&
                      a.lastModifiedTime() == b.lastModifiedTime() && a.creationTime() == b.creationTime() && _stable_() =>
                    try { Files.delete(destination); FileDeleteOutcome.Deleted }
                    catch { case _: NoSuchFileException => FileDeleteOutcome.Conflict }
                  case _ => FileDeleteOutcome.Conflict
                }
            }
          } catch { case NonFatal(_) => FileDeleteOutcome.Failed }
          FileDeleteResult(target, validpath, outcome)
        }
      }
    }

  private def _directory_identity_c(path: Path): Consequence[AnyRef] = try {
    val attrs = Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    if (attrs.isDirectory && !attrs.isSymbolicLink && attrs.fileKey() != null)
      Consequence.success(attrs.fileKey())
    else _unavailable_c
  } catch { case NonFatal(_) => _unavailable_c }

  private def _delete_parents_c(binding: WorkspaceBinding, path: WorkspaceFilePath): Consequence[Vector[(WorkspaceFilePath, AnyRef)]] = {
    val parts = path.value.split("/", -1).toVector.dropRight(1)
    parts.indices.foldLeft(Consequence.success(Vector.empty[(WorkspaceFilePath, AnyRef)])) { (acc, index) =>
      for {
        previous <- acc
        prefix <- WorkspaceFilePath.parseC(parts.take(index + 1).mkString("/"))
        identity <- binding.directoryIdentityC(prefix)
        key <- identity.map(Consequence.success).getOrElse(_unavailable_c[AnyRef])
      } yield previous :+ (prefix -> key)
    }
  }

  def readBytesC(
    context: ExecutionContext,
    target: FileTarget,
    path: WorkspaceFilePath,
    representation: FileRepresentation
  ): Consequence[FileReadBytesResult] = _read_bytes_with_policy_c(context, target, path, representation, None)

  def readBytesC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    representation: FileRepresentation, policy: FileReadPolicy): Consequence[FileReadBytesResult] =
    if (policy == null || policy.limits == null) _invalid_intent_c
    else _read_bytes_with_policy_c(context, target, path, representation, Some(policy))

  private def _read_bytes_with_policy_c(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    representation: FileRepresentation, policy: Option[FileReadPolicy]): Consequence[FileReadBytesResult] =
    _admit_c(context, target, path, WorkspacePermission.ReadOnly).flatMap { case (binding, genericlimits, validpath) =>
      val limits = policy.map(_.limits).getOrElse(genericlimits)
      if (representation == null) _invalid_intent_c
      else _guard_c {
        for {
          resolved <- binding.resolveFileC(validpath)
          stored <- _read_bytes_c(resolved, limits)
          decoded <- stored match {
            case None => Consequence.success(None)
            case Some(bytes) => representation match {
              case FileRepresentation.Identity => Consequence.success(Some(bytes))
              case FileRepresentation.Gzip =>
                _decode_gzip_c(bytes, limits).map(Some(_))
            }
          }
        } yield FileReadBytesResult(target, validpath, representation, decoded)
      }
    }

  def writeBytesC(
    context: ExecutionContext,
    target: FileTarget,
    path: WorkspaceFilePath,
    bytes: Vector[Byte],
    representation: FileRepresentation
  ): Consequence[FileWriteBytesResult] = _write_bytes_with_policy_c(context, target, path, bytes, representation, None)

  def writeBytesC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath, bytes: Vector[Byte],
    representation: FileRepresentation, policy: FileWritePolicy): Consequence[FileWriteBytesResult] =
    if (policy == null || policy.limits == null) _invalid_intent_c
    else _write_bytes_with_policy_c(context, target, path, bytes, representation, Some(policy))

  private def _write_bytes_with_policy_c(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    bytes: Vector[Byte], representation: FileRepresentation, policy: Option[FileWritePolicy]): Consequence[FileWriteBytesResult] =
    for {
      admitted <- _admit_c(context, target, path, WorkspacePermission.Manage)
      (binding, _, validpath) = admitted
      genericlimits <- context.resourceWriteLimitsC
      limits = policy.map(_.limits).getOrElse(genericlimits)
      _ <- if (bytes == null || representation == null) _invalid_intent_c[Unit]
        else if (bytes.size > limits.maximumBytes) _overflow_c[Unit]
        else if (representation == FileRepresentation.Gzip && limits.maximumBytes < 20) _overflow_c[Unit]
        else Consequence.unit
      outcome <- binding.synchronized {
        _guard_c {
          binding.resolveFileC(validpath).flatMap { destination =>
            _attributes_c(destination).flatMap {
              case Some(_) => Consequence.success(FileWriteOutcome.Conflict(FileWriteConflict.AlreadyExists))
              case None => _with_staging_c(destination) { channel =>
                val output = new BoundedFileOutput(channel, limits.maximumBytes)
                representation match {
                  case FileRepresentation.Identity => output.write(bytes.toArray)
                  case FileRepresentation.Gzip =>
                    Using.resource(new GZIPOutputStream(output))(_.write(bytes.toArray))
                }
              } { staged => _install_new_c(binding, validpath, staged) }
            }
          }
        }
      }
    } yield FileWriteBytesResult(target, validpath, representation, outcome)

  def readTextC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath): Consequence[FileReadTextResult] =
    _read_text_with_policy_c(context, target, path, None)

  def readTextC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    policy: FileReadPolicy): Consequence[FileReadTextResult] =
    if (policy == null || policy.limits == null) _invalid_intent_c
    else _read_text_with_policy_c(context, target, path, Some(policy))

  private def _read_text_with_policy_c(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    policy: Option[FileReadPolicy]): Consequence[FileReadTextResult] =
    _admit_c(context, target, path, WorkspacePermission.ReadOnly).flatMap { case (binding, genericlimits, validpath) =>
      val limits = policy.map(_.limits).getOrElse(genericlimits)
      _guard_c {
        binding.resolveFileC(validpath).flatMap(_read_c(_, limits))
          .map(text => FileReadTextResult(target, validpath, text))
      }
    }

  def writeTextC(
    context: ExecutionContext,
    target: FileTarget,
    path: WorkspaceFilePath,
    text: String,
    mode: FileWriteMode
  ): Consequence[FileWriteTextResult] = _write_text_with_policy_c(context, target, path, text, mode, None)

  def writeTextC(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath, text: String,
    mode: FileWriteMode, policy: FileWritePolicy): Consequence[FileWriteTextResult] =
    if (policy == null || policy.limits == null) _invalid_intent_c
    else _write_text_with_policy_c(context, target, path, text, mode, Some(policy))

  private def _write_text_with_policy_c(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    text: String, mode: FileWriteMode, policy: Option[FileWritePolicy]): Consequence[FileWriteTextResult] =
    for {
      admitted <- _admit_c(context, target, path, WorkspacePermission.Manage)
      (binding, limits, validpath) = admitted
      genericwritelimits <- context.resourceWriteLimitsC
      writelimits = policy.map(_.limits).getOrElse(genericwritelimits)
      bytes <- _text_bytes_c(text, writelimits)
      _ <- mode match {
        case FileWriteMode.CreateNew => Consequence.unit
        case FileWriteMode.UpdateExisting(expected) => _text_bytes_c(expected, limits).map(_ => ())
        case null => _invalid_intent_c
      }
      outcome <- binding.synchronized {
        _guard_c {
          for {
            destination <- binding.resolveFileC(validpath)
            result <- mode match {
              case FileWriteMode.CreateNew => _attributes_c(destination).flatMap {
                case Some(_) => Consequence.success(FileWriteOutcome.Conflict(FileWriteConflict.AlreadyExists))
                case None => _with_staged_c(destination, bytes) { staged =>
                  binding.resolveFileC(validpath).flatMap { resolved =>
                    _install_new_at_c(resolved, staged)
                  }
                }
              }
              case FileWriteMode.UpdateExisting(expected) => _read_c(destination, limits).flatMap { current => _conflict(current, expected) match {
                case Some(reason) => Consequence.success(FileWriteOutcome.Conflict(reason))
                case None => _with_staged_c(destination, bytes) { staged =>
                  val view = Files.getFileAttributeView(destination, classOf[PosixFileAttributeView], LinkOption.NOFOLLOW_LINKS)
                  if (view != null) Files.setPosixFilePermissions(staged, view.readAttributes().permissions())
                  for {
                    resolved <- binding.resolveFileC(validpath)
                    latest <- _read_c(resolved, limits)
                    result <- _conflict(latest, expected) match {
                      case Some(reason) => Consequence.success(FileWriteOutcome.Conflict(reason))
                      case None =>
                        Files.move(staged, resolved, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        Consequence.success(FileWriteOutcome.Updated)
                    }
                  } yield result
                }
              } }
              case null => _invalid_intent_c
            }
          } yield result
        }
      }
    } yield FileWriteTextResult(target, validpath, outcome)

  private def _admit_workspace_c(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    permission: WorkspacePermission): Consequence[(WorkspaceBinding, WorkspaceFilePath)] =
    if (target == null || path == null || WorkspaceId.parseC(target.workspaceId.value).isFaillure)
      _invalid_intent_c
    else for {
      validpath <- WorkspaceFilePath.parseC(path.value)
      admission <- Option(context).flatMap(_.workspaceExecutionAdmissionOption)
        .map(Consequence.success).getOrElse(Consequence.serviceUnavailable("Workspace execution service is unavailable"))
      binding <- admission.admitC(context.cncfCore.scope, target.workspaceId, permission)
    } yield (binding, validpath)

  private def _admit_c(context: ExecutionContext, target: FileTarget, path: WorkspaceFilePath,
    permission: WorkspacePermission): Consequence[(WorkspaceBinding, ResourceReadLimits, WorkspaceFilePath)] =
    for {
      admitted <- _admit_workspace_c(context, target, path, permission)
      (binding, validpath) = admitted
      limits <- context.resourceReadLimitsC
    } yield (binding, limits, validpath)

  private def _attributes_c(path: Path): Consequence[Option[BasicFileAttributes]] = {
    val parent = Files.readAttributes(path.getParent, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    if (!parent.isDirectory || parent.isSymbolicLink)
      _unavailable_c
    else {
      val attributes = try {
        Some(Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS))
      } catch {
        case _: NoSuchFileException => None
      }
      attributes match {
        case None => Consequence.success(None)
        case Some(value) if value.isRegularFile && !value.isSymbolicLink => Consequence.success(Some(value))
        case _ => _unavailable_c
      }
    }
  }

  private def _prepare_directory_c(binding: WorkspaceBinding, path: WorkspaceFilePath): Consequence[FilePrepareDirectoryOutcome] = {
    val segments = path.value.split("/", -1).toVector
    def _check_(checked: Vector[(WorkspaceFilePath, Option[AnyRef])]): Consequence[Unit] =
      checked.foldLeft(Consequence.unit) { case (acc, (previous, key)) =>
        acc.flatMap { _ => binding.directoryIdentityC(previous).flatMap { current =>
          if (current == key) Consequence.unit else WorkspaceBinding.unavailableC
        } }
      }
    def _prepare_(index: Int, checked: Vector[(WorkspaceFilePath, Option[AnyRef])]): Consequence[FilePrepareDirectoryOutcome] =
      for {
        _ <- _check_(checked)
        prefix <- WorkspaceFilePath.parseC(segments.take(index + 1).mkString("/"))
        resolved <- binding.resolveFileC(prefix)
        result <- {
          val before = _directory_attributes(resolved)
          var created = false
          if (before.isEmpty) {
            try {
              Files.createDirectory(resolved)
              created = true
            }
            catch { case _: FileAlreadyExistsException => () }
          }
          val attributes = _directory_attributes(resolved)
          attributes match {
            case Some(value) if before.exists(previous =>
                Option(previous.fileKey()) != Option(value.fileKey()) ||
                  previous.isDirectory != value.isDirectory || previous.isRegularFile != value.isRegularFile) =>
              _unavailable_c
            case Some(value) if value.isDirectory && !value.isSymbolicLink =>
              for {
                current <- binding.directoryIdentityC(prefix)
                outcome <- if (current != Option(value.fileKey()) ||
                    before.exists(previous => Option(previous.fileKey()) != current)) WorkspaceBinding.unavailableC
                  else if (index + 1 < segments.size) _prepare_(index + 1, checked :+ (prefix -> current))
                  else _check_(checked :+ (prefix -> current)).map { _ =>
                    if (created) FilePrepareDirectoryOutcome.Created
                    else FilePrepareDirectoryOutcome.AlreadyPresent
                  }
              } yield outcome
            case Some(value) if value.isRegularFile && !value.isSymbolicLink =>
              Consequence.success(FilePrepareDirectoryOutcome.Conflict)
            case _ => _unavailable_c
          }
        }
      } yield result
    _prepare_(0, Vector.empty)
  }

  private def _directory_attributes(path: Path): Option[BasicFileAttributes] =
    try Some(Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS))
    catch { case _: NoSuchFileException => None }

  private def _read_bytes_c(path: Path, limits: ResourceReadLimits): Consequence[Option[Vector[Byte]]] =
    _attributes_c(path).flatMap {
      case None => Consequence.success(None)
      case Some(_) => ResourceReadAcquisition.readC(
        Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS), limits
      ).map(Some(_))
    }

  /** Validate every member and all stored bytes before exposing the combined payload. */
  private def _decode_gzip_c(bytes: Vector[Byte], limits: ResourceReadLimits): Consequence[Vector[Byte]] = {
    val stored = bytes.toArray
    if (stored.isEmpty) throw new IOException("invalid workspace gzip")
    val output = new ByteArrayOutputStream()
    val buffer = new Array[Byte](math.min(8192, limits.maximumBytes + 1))
    var offset = 0
    while (offset < stored.length) {
      val content = _gzip_header_end(stored, offset)
      val inflater = new Inflater(true)
      val crc = new CRC32()
      var expanded = 0L
      try {
        inflater.setInput(stored, content, stored.length - content)
        while (!inflater.finished()) {
          val before = inflater.getBytesRead()
          val count = inflater.inflate(buffer, 0, math.min(buffer.length, limits.maximumBytes - output.size() + 1))
          if (count > limits.maximumBytes - output.size()) return _overflow_c
          if (count > 0) {
            output.write(buffer, 0, count)
            crc.update(buffer, 0, count)
            expanded += count
          } else if (!inflater.finished() &&
              (inflater.needsInput() || inflater.needsDictionary() || inflater.getBytesRead() == before)) {
            throw new IOException("invalid workspace gzip")
          }
        }
        val trailer = stored.length - inflater.getRemaining()
        _require_gzip_bytes(stored, trailer, 8)
        if (_gzip_unsigned32(stored, trailer) != crc.getValue() ||
            _gzip_unsigned32(stored, trailer + 4) != (expanded & 0xffffffffL))
          throw new IOException("invalid workspace gzip")
        offset = trailer + 8
      } finally inflater.end()
    }
    Consequence.success(output.toByteArray.toVector)
  }

  private def _gzip_header_end(bytes: Array[Byte], start: Int): Int = {
    _require_gzip_bytes(bytes, start, 10)
    val flags = bytes(start + 3) & 0xff
    if ((bytes(start) & 0xff) != 0x1f || (bytes(start + 1) & 0xff) != 0x8b ||
        bytes(start + 2) != 8 || (flags & 0xe0) != 0)
      throw new IOException("invalid workspace gzip")
    var offset = start + 10
    if ((flags & 4) != 0) {
      _require_gzip_bytes(bytes, offset, 2)
      val length = (bytes(offset) & 0xff) | ((bytes(offset + 1) & 0xff) << 8)
      offset += 2
      _require_gzip_bytes(bytes, offset, length)
      offset += length
    }
    if ((flags & 8) != 0) offset = _gzip_string_end(bytes, offset)
    if ((flags & 16) != 0) offset = _gzip_string_end(bytes, offset)
    if ((flags & 2) != 0) {
      _require_gzip_bytes(bytes, offset, 2)
      val crc = new CRC32()
      crc.update(bytes, start, offset - start)
      val expected = (bytes(offset) & 0xff) | ((bytes(offset + 1) & 0xff) << 8)
      if ((crc.getValue() & 0xffffL) != expected) throw new IOException("invalid workspace gzip")
      offset += 2
    }
    offset
  }

  private def _gzip_string_end(bytes: Array[Byte], start: Int): Int = {
    var offset = start
    while (offset < bytes.length && bytes(offset) != 0) offset += 1
    _require_gzip_bytes(bytes, offset, 1)
    offset + 1
  }

  private def _require_gzip_bytes(bytes: Array[Byte], offset: Int, length: Int): Unit =
    if (offset < 0 || length > bytes.length - offset) throw new IOException("invalid workspace gzip")

  private def _gzip_unsigned32(bytes: Array[Byte], offset: Int): Long =
    (bytes(offset).toLong & 0xffL) | ((bytes(offset + 1).toLong & 0xffL) << 8) |
      ((bytes(offset + 2).toLong & 0xffL) << 16) | ((bytes(offset + 3).toLong & 0xffL) << 24)

  private def _install_new_c(binding: WorkspaceBinding, path: WorkspaceFilePath, staged: Path): Consequence[FileWriteOutcome] =
    binding.resolveFileC(path).flatMap(_install_new_at_c(_, staged))

  private def _install_new_at_c(destination: Path, staged: Path): Consequence[FileWriteOutcome] =
    _attributes_c(destination).flatMap {
      case Some(_) => Consequence.success(FileWriteOutcome.Conflict(FileWriteConflict.AlreadyExists))
      case None =>
        try {
          Files.createLink(destination, staged)
          Consequence.success(FileWriteOutcome.Created)
        } catch {
          case _: FileAlreadyExistsException => _attributes_c(destination).flatMap {
            case Some(_) => Consequence.success(FileWriteOutcome.Conflict(FileWriteConflict.AlreadyExists))
            case None => _unavailable_c
          }
        }
    }

  private def _read_c(path: Path, limits: ResourceReadLimits): Consequence[Option[String]] =
    _attributes_c(path).flatMap {
      case None => Consequence.success(None)
      case Some(_) =>
          ResourceReadAcquisition.readC(
            Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS), limits
          ).flatMap { bytes =>
            val decoder = StandardCharsets.UTF_8.newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            try Consequence.success(Some(decoder.decode(ByteBuffer.wrap(bytes.toArray)).toString))
            catch { case NonFatal(_) => Consequence.resourceInvalid("workspace file is not valid UTF-8 text") }
          }
    }

  private def _text_bytes_c(text: String, limits: ResourceReadLimits): Consequence[Vector[Byte]] =
    if (text == null) _invalid_intent_c
    else org.goldenport.cncf.resource.ResourceTextPreflight.inspect(text, limits) match {
      case _: org.goldenport.cncf.resource.ResourceTextPreflight.Accepted =>
        Consequence.success(text.getBytes(StandardCharsets.UTF_8).toVector)
      case _: org.goldenport.cncf.resource.ResourceTextPreflight.SizeExceeded =>
        Consequence.resourceInvalid("resource exceeds the runtime byte limit")
      case _: org.goldenport.cncf.resource.ResourceTextPreflight.InvalidText =>
        Consequence.resourceInvalid("workspace file is not valid UTF-8 text")
    }

  private def _conflict(current: Option[String], expected: String): Option[FileWriteConflict] = current match {
    case None => Some(FileWriteConflict.Missing)
    case Some(value) if value != expected => Some(FileWriteConflict.Changed)
    case _ => None
  }

  private def _with_staged_c(
    destination: Path,
    bytes: Vector[Byte]
  )(install: Path => Consequence[FileWriteOutcome]): Consequence[FileWriteOutcome] =
    _with_staging_c(destination) { channel =>
      val buffer = ByteBuffer.wrap(bytes.toArray)
      while (buffer.hasRemaining) channel.write(buffer)
    }(install)

  private def _with_staging_c(
    destination: Path
  )(write: FileChannel => Unit)(install: Path => Consequence[FileWriteOutcome]): Consequence[FileWriteOutcome] = {
    val staged = Files.createTempFile(destination.getParent, ".cncf-file-", ".tmp")
    try {
      Using.resource(FileChannel.open(staged, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { channel =>
        write(channel)
        channel.force(true)
      }
      install(staged)
    } finally Files.deleteIfExists(staged)
  }

  /** Bounds every compressed output chunk, including the gzip header and trailer. */
  private final class BoundedFileOutput(channel: FileChannel, maximumbytes: Int) extends OutputStream {
    private var _count = 0L

    override def write(value: Int): Unit = write(Array(value.toByte), 0, 1)

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      if (_count + length > maximumbytes) throw new IOException("workspace file byte limit")
      val buffer = ByteBuffer.wrap(bytes, offset, length)
      while (buffer.hasRemaining) channel.write(buffer)
      _count += length
    }
  }

  private def _overflow_c[A]: Consequence[A] =
    Consequence.resourceInvalid("resource exceeds the runtime byte limit")

  private def _guard_c[A](body: => Consequence[A]): Consequence[A] =
    try body catch { case NonFatal(_) => _unavailable_c }

  private def _invalid_intent_c[A]: Consequence[A] =
    Consequence.argumentPolicyViolation("file", "file.workspace.intent", "typed target, path, content and operation", "invalid")

  private def _unavailable_c[A]: Consequence[A] =
    Consequence.resourceInvalid("workspace file operation is unavailable")
}
