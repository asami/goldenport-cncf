package org.goldenport.cncf.processexecution

import java.nio.file.attribute.{BasicFileAttributes, PosixFilePermissions}
import java.nio.file.{FileVisitResult, Files, LinkOption, Path, SimpleFileVisitor}
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.workarea.WorkAreaSpace

/*
 * @since   Jul. 17, 2026
 *  version Dec. 12, 2026
 * @version Dec. 15, 2026
 * @author  ASAMI, Tomoharu
 */
/**
 * Runtime-owned filesystem boundary for one Process Execution invocation.
 * Components receive only logical WorkAreaRelativePath values and never this
 * host path wrapper.
 */
final class ProcessExecutionWorkArea private[processexecution] (
  private val _root: Path
) extends AutoCloseable {
  private var _closed = false
  private var _scala_tool_socket_root = Option.empty[Path]
  private var _sbt_serial_control_root = Option.empty[Path]

  /** Driver-owned control records are outside caller artifact traversal and quotas. */
  private[processexecution] def sbtSerialControlRootC: Consequence[Path] = synchronized {
    if (_closed) Consequence.serviceUnavailable("Process WorkArea has closed")
    else _sbt_serial_control_root.map(Consequence.success).getOrElse {
      try {
        val permissions = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        val root = Files.createTempDirectory("cncf-sbt-control-", permissions)
        _sbt_serial_control_root = Some(root)
        Consequence.success(root)
      } catch {
        case NonFatal(_) => Consequence.serviceUnavailable("SBT serial wrapper control area is unavailable")
      }
    }
  }

  /** Short Unix socket root, owned and removed by this invocation's UoW resource. */
  private[cncf] def scalaToolSocketRootC: Consequence[Path] = synchronized {
    if (_closed) Consequence.serviceUnavailable("Scala tool WorkArea has closed")
    else _scala_tool_socket_root.map(Consequence.success).getOrElse {
      try {
        val path = Files.createTempDirectory(java.nio.file.Paths.get("/tmp").toRealPath(), "cncf-st-")
        _scala_tool_socket_root = Some(path)
        Consequence.success(path)
      } catch { case NonFatal(_) => Consequence.serviceUnavailable("Scala tool socket scratch unavailable") }
    }
  }

  def root: Path = _root

  def workingDirectoryC(path: Option[WorkAreaRelativePath]): Consequence[Path] =
    path match {
      case Some(value) =>
        _ensure_directory_c(value)
      case None => Consequence.success(_root)
    }

  def inputPathC(path: WorkAreaRelativePath): Consequence[Path] =
    _resolve_c(path, createparents = false).flatMap { resolved =>
      if (Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS))
        Consequence.success(resolved)
      else
        Consequence.operationIllegal("process_exec", "WorkArea input file is not available")
    }

  /** Materializes only policy-admitted bounded inputs before process launch. */
  def materializeInputsC(execution: ResolvedProcessExecution): Consequence[Unit] =
    _materialize_input_files_c(execution).flatMap(_ => _materialize_resource_trees_c(execution))

  private def _materialize_input_files_c(execution: ResolvedProcessExecution): Consequence[Unit] =
    execution.request.inputFiles.foldLeft(Consequence.unit) { (z, input) =>
      z.flatMap { _ =>
        _write_c(input.path, input.content)
      }
    }

  private def _materialize_resource_trees_c(execution: ResolvedProcessExecution): Consequence[Unit] =
    execution.request.resourceTrees.foldLeft(Consequence.unit) { (z, input) =>
      z.flatMap { _ =>
        input.tree.entries.foldLeft(Consequence.unit) { (zz, entry) =>
          zz.flatMap { _ =>
            _tree_entry_path_c(input.target, entry.relativePath).flatMap(_write_c(_, entry.bytes))
          }
        }
      }
    }

  private def _tree_entry_path_c(
    target: WorkAreaRelativePath,
    relativepath: String
  ): Consequence[WorkAreaRelativePath] =
    WorkAreaRelativePath.parseC(s"${target.value}/${relativepath}")

  private def _write_c(
    path: WorkAreaRelativePath,
    content: Vector[Byte]
  ): Consequence[Unit] =
    _resolve_c(path, createparents = true).flatMap { resolved =>
      try {
        Files.write(resolved, content.toArray)
        Consequence.unit
      } catch {
        case _: java.io.IOException =>
          Consequence.operationIllegal("process_exec", "WorkArea input file is unavailable")
      }
    }

  /**
   * Creates only the parents of declared output paths. The child process
   * remains responsible for creating the declared artifact itself.
   */
  def prepareOutputsC(execution: ResolvedProcessExecution): Consequence[Unit] =
    execution.request.outputs.foldLeft(Consequence.unit) { (z, declaration) =>
      z.flatMap { _ =>
        _output_path_c(execution, declaration.path, createparents = true).map(_ => ())
      }
    }

  def collectArtifactsC(
    execution: ResolvedProcessExecution
  ): Consequence[ProcessExecutionArtifactCollection] =
    _work_area_limit_exceeded_c(execution.effectiveLimits.workAreaBytes.get).flatMap {
      case true => Consequence.success(ProcessExecutionArtifactCollection(Vector.empty, limitExceeded = true))
      case false => _collect_declared_artifacts_c(execution)
    }

  private def _collect_declared_artifacts_c(
    execution: ResolvedProcessExecution
  ): Consequence[ProcessExecutionArtifactCollection] = {
    val countlimit = execution.effectiveLimits.artifactCount.get
    val totallimit = execution.effectiveLimits.artifactBytes.get
    if (execution.request.outputs.size > countlimit)
      Consequence.success(ProcessExecutionArtifactCollection(Vector.empty, limitExceeded = true))
    else {
      execution.request.outputs.foldLeft(Consequence.success((Vector.empty[ProcessExecutionArtifact], 0L, false))) {
        case (z, declaration) =>
          z.flatMap { case (artifacts, total, exceeded) =>
            if (exceeded)
              Consequence.success((artifacts, total, exceeded))
            else
            _output_path_c(execution, declaration.path, createparents = false).flatMap { resolved =>
              if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS))
                Consequence.success((artifacts, total, false))
              else if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS))
                Consequence.operationIllegal("process_exec", "declared artifact is not a regular file")
              else {
                val bytes = Files.size(resolved)
                if (bytes > declaration.maximumBytes || bytes > totallimit - total)
                  Consequence.success((artifacts, total, true))
                else
                  Consequence.success(
                    (artifacts :+ ProcessExecutionArtifact(declaration.name, declaration.kind, bytes), total + bytes, false)
                  )
              }
            }
          }
      }.map { case (artifacts, _, exceeded) =>
        ProcessExecutionArtifactCollection(artifacts, exceeded)
      }
    }
  }

  private def _work_area_limit_exceeded_c(limit: Long): Consequence[Boolean] =
    try {
      var bytes = 0L
      var invalid = false
      Files.walkFileTree(_root, new SimpleFileVisitor[Path] {
        override def visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult = {
          if (attributes.isSymbolicLink)
            invalid = true
          else if (attributes.isRegularFile)
            bytes = math.addExact(bytes, attributes.size())
          FileVisitResult.CONTINUE
        }
      })
      if (invalid)
        Consequence.operationIllegal("process_exec", "WorkArea symbolic links are not allowed")
      else
        Consequence.success(bytes > limit)
    } catch {
      case _: java.lang.ArithmeticException => Consequence.success(true)
      case _: java.io.IOException =>
        Consequence.operationIllegal("process_exec", "WorkArea is unavailable")
    }

  def close(): Unit = synchronized {
    if (!_closed) {
      _closed = true
      try {
        (_scala_tool_socket_root.toVector ++ _sbt_serial_control_root :+ _root).foreach { root =>
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS))
          Files.walkFileTree(root, new SimpleFileVisitor[Path] {
            override def visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult = {
              Files.deleteIfExists(file)
              FileVisitResult.CONTINUE
            }

            override def postVisitDirectory(directory: Path, error: java.io.IOException): FileVisitResult = {
              if (error != null) throw error
              Files.deleteIfExists(directory)
              FileVisitResult.CONTINUE
            }
          })
        }
      } catch {
        case NonFatal(e) =>
          _closed = false
          throw e
      }
    }
  }

  private def _resolve_c(
    path: WorkAreaRelativePath,
    createparents: Boolean
  ): Consequence[Path] =
    try {
      val candidate = _root.resolve(path.value).normalize
      if (!candidate.startsWith(_root))
        Consequence.operationIllegal("process_exec", "WorkArea path escapes its execution root")
      else if (createparents)
        _create_parent_directories_c(candidate).flatMap(_ => _verify_no_symlink_c(candidate).map(_ => candidate))
      else
        _verify_no_symlink_c(candidate).map(_ => candidate)
    } catch {
      case _: java.io.IOException =>
        Consequence.operationIllegal("process_exec", "WorkArea path is unavailable")
    }

  private def _output_path_c(
    execution: ResolvedProcessExecution,
    path: WorkAreaRelativePath,
    createparents: Boolean
  ): Consequence[Path] = {
    val relative = execution.request.workingDirectory match {
      case Some(workingdirectory) => s"${workingdirectory.value}/${path.value}"
      case None => path.value
    }
    WorkAreaRelativePath.parseC(relative).flatMap(_resolve_c(_, createparents))
  }

  private def _verify_no_symlink_c(candidate: Path): Consequence[Unit] = {
    val relative = _root.relativize(candidate)
    val elements = relative.iterator()
    var current = _root
    var escaped = false
    while (elements.hasNext && !escaped) {
      current = current.resolve(elements.next())
      if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current))
        escaped = true
    }
    if (escaped)
      Consequence.operationIllegal("process_exec", "WorkArea symlink paths are not allowed")
    else
      Consequence.unit
  }

  private def _ensure_directory_c(path: WorkAreaRelativePath): Consequence[Path] =
    _resolve_c(path, createparents = true).flatMap { candidate =>
      try {
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
          if (Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS))
            Consequence.operationIllegal("process_exec", "WorkArea working directory is not available")
          else
            Consequence.success(candidate)
        } else {
          Files.createDirectory(candidate)
          Consequence.success(candidate)
        }
      } catch {
        case _: java.io.IOException =>
          Consequence.operationIllegal("process_exec", "WorkArea working directory is not available")
      }
    }

  private def _create_parent_directories_c(candidate: Path): Consequence[Unit] =
    try {
      val parent = Option(candidate.getParent).getOrElse(_root)
      val elements = _root.relativize(parent).iterator()
      var current = _root
      var available = true
      while (elements.hasNext && available) {
        current = current.resolve(elements.next())
        if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
          if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS))
            available = false
        } else {
          Files.createDirectory(current)
        }
      }
      if (available)
        Consequence.unit
      else
        Consequence.operationIllegal("process_exec", "WorkArea path is not available")
    } catch {
      case _: java.io.IOException =>
        Consequence.operationIllegal("process_exec", "WorkArea path is not available")
    }
}

object ProcessExecutionWorkArea {
  def allocateC(space: WorkAreaSpace): Consequence[ProcessExecutionWorkArea] =
    space.createTempDir("process-exec").flatMap { root =>
      try {
        Consequence.success(new ProcessExecutionWorkArea(root.toRealPath()))
      } catch {
        case _: java.io.IOException =>
          Consequence.operationIllegal("process_exec", "execution WorkArea is unavailable")
      }
    }
}

final case class ProcessExecutionArtifactCollection(
  artifacts: Vector[ProcessExecutionArtifact],
  limitExceeded: Boolean
)
