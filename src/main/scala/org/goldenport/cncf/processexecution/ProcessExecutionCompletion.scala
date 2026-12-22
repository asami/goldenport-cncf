package org.goldenport.cncf.processexecution

import java.io.IOException
import java.time.Instant
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{AccessDeniedException, Files, LinkOption, NoSuchFileException, OpenOption, Path, StandardOpenOption}
import java.nio.file.attribute.{PosixFileAttributes, PosixFilePermission, PosixFilePermissions}
import java.util.{HexFormat, UUID}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import io.circe.{Json, JsonObject}
import org.goldenport.id.UniversalId
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.{ExecutionContext, IdGenerationContext, ScopeContext, SecurityContext, SubjectKind}
import org.goldenport.cncf.security.SecurityAuthenticationProvenance

/*
 * @since   Dec. 21, 2026
 * @version Dec. 21, 2026
 */
/** A new execution ID, issued once before launch. Persist its canonical value. */
final class ProcessExecutionId private (idparts: UniversalId.Parts)
  extends UniversalId(idparts.major, idparts.minor, "process_execution", Some(idparts.timestamp), Some(idparts.entropy))
    with StoredProcessExecutionId

object ProcessExecutionId {
  def generateC(timestamp: Instant, idGeneration: IdGenerationContext): Consequence[ProcessExecutionId] =
    Consequence {
      val namespace = idGeneration.namespace
      val entropy = idGeneration.opaqueId("process_execution")
      UniversalId.Parts(namespace.major, namespace.minor, "process_execution", None, timestamp, entropy).value
    }.flatMap(parseC)

  def parseC(value: String): Consequence[ProcessExecutionId] = {
    if (!Option(value).exists(v => v.length <= 255 && v.matches("[a-z0-9_-]+")))
      _invalid_c
    else UniversalId.parseParts(value, "process_execution").flatMap { parts =>
      if (parts.subkind.isEmpty && parts.value == value)
        Consequence.success(new ProcessExecutionId(parts))
      else _invalid_c
    }
  }

  private def _invalid_c: Consequence[ProcessExecutionId] =
    Consequence.argumentFormatError("executionId", "canonical path-safe process_execution UniversalId", "invalid")
}

sealed trait StoredProcessExecutionId derives CanEqual {
  def value: String
}

object StoredProcessExecutionId {
  final case class LegacyUuid private[processexecution] (value: String) extends StoredProcessExecutionId

  def parseC(value: String): Consequence[StoredProcessExecutionId] =
    if (Option(value).exists(_canonical_uuid)) Consequence.success(LegacyUuid(value))
    else ProcessExecutionId.parseC(value)

  private def _canonical_uuid(value: String): Boolean =
    value.length == 36 && (try UUID.fromString(value).toString == value
      catch { case _: IllegalArgumentException => false })
}

/** The caller supplies the schema and boundary conversion for its context. */
trait ProcessCompletionContextCodec[C] {
  def schema: String
  def encode(value: C): Consequence[Json]
  def decode(value: Json): Consequence[C]
  def decodeLegacy(value: JsonObject): Consequence[C] =
    Consequence.argumentFormatError("callerContext", "explicit v2 caller-context decoder", "unavailable")
}

object ProcessCompletionContextCodec {
  val empty: ProcessCompletionContextCodec[Unit] = new ProcessCompletionContextCodec[Unit] {
    def schema: String = "cncf.no-context.v1"
    def encode(value: Unit): Consequence[Json] = _missing_c
    def decode(value: Json): Consequence[Unit] = _missing_c

    private def _missing_c[A]: Consequence[A] =
      Consequence.argumentFormatError("callerContext", "absent caller context", "present")
  }
}

private[processexecution] object ProcessCompletionIdentity {
  def validText(value: String): Boolean =
    value != null && value.nonEmpty && value.length <= 1024 && value == value.trim &&
      !value.exists(_.isControl) && UTF_8.newEncoder().canEncode(value)
}

final case class ProcessExecutionOwner(componentInstance: String, subjectKind: String, principal: String)

object ProcessExecutionOwner {
  /** Encodes the authenticated tuple as lowercase hexadecimal UTF-8 with NUL separators.
    * This is reversible and keeps distinct owners separate on case-insensitive filesystems.
    */
  private[processexecution] def directoryIdC(owner: ProcessExecutionOwner): Consequence[String] = {
    val parts = Vector(owner.componentInstance, owner.subjectKind, owner.principal)
    if (!parts.forall(ProcessCompletionIdentity.validText))
      Consequence.argumentFormatError("ownerId", "valid component instance, subject kind and principal", "invalid")
    else {
      val bytes = parts.mkString("\u0000").getBytes(UTF_8)
      if (bytes.length <= 127) Consequence.success(HexFormat.of().formatHex(bytes))
      else Consequence.argumentFormatError("ownerId", "authenticated owner tuple fitting a 255-byte directory name", "too long")
    }
  }
}

final case class ProcessExecutionWorkspace(identity: String, root: String)

enum ProcessCompletionOrigin {
  case SuppliedResult, IntegratedSbt, LegacyProcess
}

final case class ProcessExecutionProvenance(
  executionId: StoredProcessExecutionId,
  owner: ProcessExecutionOwner,
  programIdentity: String,
  capability: String,
  family: String,
  operation: String,
  workspace: Option[ProcessExecutionWorkspace],
  candidateIdentity: Option[String],
  origin: ProcessCompletionOrigin
)

final case class ProcessOutputReference private[processexecution] (
  executionId: StoredProcessExecutionId,
  stream: ProcessExecutionStream,
  private[processexecution] val owner: ProcessExecutionOwner
)

final case class ProcessCompletionOutput(
  reference: ProcessOutputReference, retainedBytes: Long, byteCount: Long, complete: Boolean
)

final case class ProcessExecutionCompletion[+C](
  provenance: ProcessExecutionProvenance,
  termination: ProcessExecutionTermination,
  stdout: ProcessCompletionOutput,
  stderr: ProcessCompletionOutput,
  artifacts: Vector[ProcessExecutionArtifact],
  elapsedMillis: Long,
  callerContext: Option[C]
)

enum ProcessCompletionState[+C] {
  case Absent, Unfinished, Corrupt, Mismatch, Unreadable
  case Partial(completion: Option[ProcessExecutionCompletion[C]])
  case Unconfirmed(completion: ProcessExecutionCompletion[C])
  case Completed(completion: ProcessExecutionCompletion[C])

  def retained: Option[ProcessExecutionCompletion[C]] = this match {
    case Partial(value) => value
    case Unconfirmed(value) => Some(value)
    case Completed(value) => Some(value)
    case _ => None
  }
}

enum ProcessOutputRange {
  case Bytes(content: Vector[Byte])
  case Unavailable(state: ProcessCompletionState[?])
}

object ProcessOutputRange {
  val maximumBytes: Int = 1024 * 1024
}

/** Each record is <root>/<owner-id>/<execution-id>/{stdout,stderr,terminal.json}.
  * The workflow assigns one writer per execution ID. Write terminal.json after both output
  * files have closed. Reads use the recorded state independent of current launch settings.
  */
private[cncf] final class ProcessExecutionCompletionStore(root: Path) {
  import ProcessCompletionState.*
  import ProcessCompletionWire.*
  import PosixFilePermission.{OWNER_EXECUTE, OWNER_READ, OWNER_WRITE}

  private val _directory_mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
  private val _file_mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
  private val _directory_read = Set(OWNER_READ, OWNER_EXECUTE)
  private val _directory_traverse = Set(OWNER_EXECUTE)
  private val _directory_write = Set(OWNER_WRITE, OWNER_EXECUTE)
  private val _file_read = Set(OWNER_READ)
  private val _file_write = Set(OWNER_WRITE)
  private val _terminal_name = "terminal.json"
  private val _stream_names = Vector("stdout", "stderr")

  def saveC[C](owner: ProcessExecutionOwner, executionId: ProcessExecutionId,
    result: ProcessExecutionResult, callerContext: Option[C], codec: ProcessCompletionContextCodec[C]
  ): Consequence[ProcessCompletionState[C]] = {
    val provenance = ProcessExecutionProvenance(executionId, owner, result.safeProgramIdentity, "",
      "process", "saved-result", None, None, ProcessCompletionOrigin.SuppliedResult)
    prepareSealC(provenance, callerContext, codec, None).flatMap { seal =>
      seal(result, maximumStreamBytes.toLong, maximumStreamBytes.toLong, None)
    }
  }

  def prepareSealC[C](provenance: ProcessExecutionProvenance, callerContext: Option[C],
    codec: ProcessCompletionContextCodec[C], target: Option[SbtCompletionTargetIdentity]
  ): Consequence[(ProcessExecutionResult, Long, Long, Option[SbtCompletionEvidence]) => Consequence[ProcessCompletionState[C]]] =
    for {
      directory <- recordDirectoryC(provenance.owner, provenance.executionId)
      _ <- Consequence {
        val exists = Vector(root.getParent, root, directory.getParent, directory)
          .forall(_directory_exists(_, _directory_traverse))
        if (exists) {
          val terminalpath = directory.resolve(_terminal_name)
          require(_regular(terminalpath, Set.empty).isEmpty, "A terminal record already exists for this execution")
        }
      }
      context <- encodeContextC(callerContext, codec)
    } yield (result, stdoutlimit, stderrlimit, evidence) =>
      _seal_c(directory, provenance, callerContext, context, target, result, stdoutlimit, stderrlimit, evidence)

  private def _seal_c[C](directory: Path, provenance: ProcessExecutionProvenance, callercontext: Option[C],
    context: Option[EncodedContext], target: Option[SbtCompletionTargetIdentity], result: ProcessExecutionResult,
    stdoutlimit: Long, stderrlimit: Long, evidence: Option[SbtCompletionEvidence]
  ): Consequence[ProcessCompletionState[C]] = Consequence {
    val interrupted = Thread.interrupted()
    try {
      require(ProcessCompletionIdentity.validText(result.safeProgramIdentity) &&
        result.safeProgramIdentity == provenance.programIdentity && result.elapsedMillis >= 0L)
      val stdout = _capture(result.stdout, stdoutlimit, result.termination)
      val stderr = _capture(result.stderr, stderrlimit, result.termination)
      val artifacts = result.artifacts.map(value => RetainedArtifact(value.name.value, value.kind.toString, value.byteCount))
      val record = newRecord(provenance, context, target, result.termination, stdout, stderr,
        artifacts, result.elapsedMillis, evidence)
      val status = state(record, provenance, callercontext)
      for (sbttarget <- target; sbtevidence <- evidence; completion <- status.retained) {
        SbtCompletionEvidence.verifyC(completion, sbttarget, sbtevidence).TAKE
      }
      val body = terminalBytes(record)
      require(body.length <= maximumMetadataBytes)

      Vector(root.getParent, root, directory.getParent, directory).foreach(_make_directory)
      val terminalpath = directory.resolve(_terminal_name)
      require(_regular(terminalpath, _file_write).isEmpty, "A terminal record already exists for this execution")
      _write_capture(directory.resolve("stdout"), result.stdout)
      _write_capture(directory.resolve("stderr"), result.stderr)
      _write(terminalpath)(_write_bytes(_, body))
      status
    } finally if (interrupted) Thread.currentThread().interrupt()
  }

  def lookupC[C](owner: ProcessExecutionOwner, executionId: StoredProcessExecutionId,
    codec: ProcessCompletionContextCodec[C]): Consequence[ProcessCompletionState[C]] =
    _lookup_c[C, ProcessCompletionState[C]](owner, executionId, codec)(Consequence.success) {
      (_, status) => Consequence.success(status)
    }

  def sbtLookupC[C](owner: ProcessExecutionOwner, executionId: StoredProcessExecutionId,
    codec: ProcessCompletionContextCodec[C]): Consequence[SbtCompletionState[C]] =
    _lookup_c[C, SbtCompletionState[C]](owner, executionId, codec)(status => Consequence.success(SbtCompletionState(status, None))) {
      (record, status) =>
        status.retained match {
          case Some(completion) => sbtFactsC(record, completion).map(facts => SbtCompletionState(status, Some(facts)))
          case None => Consequence.success(SbtCompletionState(status, None))
        }
    }

  private def _lookup_c[C, A](owner: ProcessExecutionOwner, id: StoredProcessExecutionId,
    codec: ProcessCompletionContextCodec[C])(result: ProcessCompletionState[C] => Consequence[A])(
    read: (TerminalRecord, ProcessCompletionState[C]) => Consequence[A]
  ): Consequence[A] =
    recordDirectoryC(owner, id).flatMap { directory =>
      _read[Consequence[A]](directory, owner, id)(result) { (record, provenance) =>
        val stdout = _has_expected_size(directory.resolve("stdout"), record.stdout)
        val stderr = _has_expected_size(directory.resolve("stderr"), record.stderr)
        if (!stdout || !stderr) result(Partial(None))
        else decodeContextC(record, codec).flatMap(value => read(record, state(record, provenance, value)))
      }
    }

  def readRangeC(owner: ProcessExecutionOwner, reference: ProcessOutputReference, offset: Long,
    length: Int): Consequence[ProcessOutputRange] =
    _validate_range_c(offset, length).flatMap { _ =>
      if (reference == null || reference.stream == null)
        Consequence.argumentFormatError("outputReference", "valid durable process output reference", "invalid")
      else if (reference.owner != owner)
        Consequence.securityPermissionDenied("Process Execution output reference belongs to another owner")
      else _read_range_c(owner, reference.executionId, reference.stream, offset, length, _stream_names)
    }

  def readRangeC(owner: ProcessExecutionOwner, executionId: StoredProcessExecutionId, stream: ProcessExecutionStream,
    offset: Long, length: Int): Consequence[ProcessOutputRange] =
    _validate_range_c(offset, length).flatMap { _ =>
      Option(stream).fold(
        Consequence.argumentFormatError[ProcessOutputRange]("stream", "stdout or stderr", "invalid")
      )(selected => _read_range_c(owner, executionId, selected, offset, length, Vector(_stream_name(selected))))
    }

  private def _validate_range_c(offset: Long, length: Int): Consequence[Unit] =
    if (offset >= 0L && length > 0 && length <= ProcessOutputRange.maximumBytes) Consequence.unit
    else Consequence.argumentFormatError("range", "nonnegative offset and length between 1 and 1048576 bytes", "invalid")

  private def _stream_name(stream: ProcessExecutionStream): String = stream match {
    case ProcessExecutionStream.Stdout => "stdout"
    case ProcessExecutionStream.Stderr => "stderr"
  }

  private def _read_range_c(owner: ProcessExecutionOwner, id: StoredProcessExecutionId, stream: ProcessExecutionStream,
    offset: Long, length: Int, partialfiles: Vector[String]): Consequence[ProcessOutputRange] =
    recordDirectoryC(owner, id).map { directory =>
      _read[ProcessOutputRange](directory, owner, id, partialfiles)(ProcessOutputRange.Unavailable.apply) {
        (record, provenance) =>
          state[Nothing](record, provenance, None) match {
            case Completed(_) =>
              val path = directory.resolve(_stream_name(stream))
              val retained = stream match {
                case ProcessExecutionStream.Stdout => record.stdout
                case ProcessExecutionStream.Stderr => record.stderr
              }
              if (offset > retained.length) ProcessOutputRange.Unavailable(Mismatch)
              else if (_regular(path, _file_read).isEmpty) ProcessOutputRange.Unavailable(Partial(None))
              else {
                val count = math.min(length.toLong, retained.length - offset).toInt
                val content = Using.resource(FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel =>
                  require(channel.size() == retained.length)
                  _read_bytes(channel, offset, count).toVector
                }
                ProcessOutputRange.Bytes(content)
              }
            case status => ProcessOutputRange.Unavailable(status)
          }
      }
    }

  private def _read[A](directory: Path, owner: ProcessExecutionOwner, id: StoredProcessExecutionId,
    partialfiles: Vector[String] = _stream_names)(
    otherwise: ProcessCompletionState[Nothing] => A)(read: (TerminalRecord, ProcessExecutionProvenance) => A
  ): A = {
    try {
      val terminalpath = directory.resolve(_terminal_name)
      if (!Vector(root.getParent, root, directory.getParent, directory).forall(_directory_exists(_, _directory_read)))
        otherwise(Absent)
      else _regular(terminalpath, _file_read) match {
        case None =>
          val partial = partialfiles.exists(name => _regular(directory.resolve(name), _file_read).nonEmpty)
          otherwise(if (partial) Partial(None) else Unfinished)
        case Some(attrs) =>
          val record = readTerminal(_read_metadata(terminalpath, attrs.size()))
          val provenance = readProvenance(record)
          if (provenance.owner != owner || provenance.executionId != id) otherwise(Mismatch)
          else read(record, provenance)
      }
    } catch {
      case _: CharacterCodingException => otherwise(Corrupt)
      case _: IOException => otherwise(Unreadable)
      case NonFatal(_) => otherwise(Corrupt)
    }
  }

  private[cncf] def recordDirectoryC(owner: ProcessExecutionOwner, id: StoredProcessExecutionId): Consequence[Path] =
    for {
      executionid <- StoredProcessExecutionId.parseC(Option(id).fold("")(_.value))
      ownerid <- ProcessExecutionOwner.directoryIdC(owner)
    } yield root.resolve(ownerid).resolve(executionid.value)

  private def _directory_exists(path: Path, rights: Set[PosixFilePermission]): Boolean = try {
    val attrs = Files.readAttributes(path, classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS)
    require(attrs.isDirectory)
    if (path.startsWith(root)) _check_private_access(path, attrs, rights)
    true
  } catch { case _: NoSuchFileException => false }

  private def _make_directory(path: Path): Unit =
    if (!_directory_exists(path, _directory_traverse)) {
      if (path == root.getParent) Files.createDirectories(path, _directory_mode)
      else {
        require(_directory_exists(path.getParent, _directory_write))
        Files.createDirectory(path, _directory_mode)
      }
      require(_directory_exists(path, _directory_traverse))
    }

  private def _regular(path: Path, rights: Set[PosixFilePermission]): Option[PosixFileAttributes] = try {
    val attrs = Files.readAttributes(path, classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS)
    require(attrs.isRegularFile)
    _check_private_access(path, attrs, rights)
    Some(attrs)
  } catch { case _: NoSuchFileException => None }

  private def _check_private_access(path: Path, attrs: PosixFileAttributes, rights: Set[PosixFilePermission]): Unit = {
    val permissions = attrs.permissions()
    if (!rights.forall(permissions.contains) || !_directory_mode.value().containsAll(permissions) ||
      attrs.owner() != Files.getOwner(root.getParent, LinkOption.NOFOLLOW_LINKS))
      throw new AccessDeniedException(path.toString)
  }

  private def _write(path: Path)(write: FileChannel => Unit): Unit = {
    if (_regular(path, _file_write).isEmpty)
      require(_directory_exists(path.getParent, _directory_write))
    Using.resource(FileChannel.open(path,
      Set[OpenOption](StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
        LinkOption.NOFOLLOW_LINKS).asJava, _file_mode))(write)
  }

  private def _write_bytes(channel: FileChannel, bytes: Array[Byte]): Unit = {
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining) channel.write(buffer)
  }

  private def _read_bytes(channel: FileChannel, offset: Long, length: Int): Array[Byte] = {
    val buffer = ByteBuffer.allocate(length)
    while (buffer.hasRemaining)
      require(channel.read(buffer, offset + buffer.position()) > 0)
    buffer.array()
  }

  private def _read_metadata(path: Path, size: Long): String = {
    require(size > 0 && size <= maximumMetadataBytes)
    Using.resource(FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel =>
      val body = _read_bytes(channel, 0, size.toInt)
      require(channel.size() == size)
      UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString
    }
  }

  private def _capture(capture: ProcessExecutionCapture, limit: Long,
    termination: ProcessExecutionTermination): RetainedCapture = {
    require(capture.content.size.toLong <= limit &&
      (capture.truncated || capture.byteCount == capture.content.size.toLong))
    val retained = RetainedCapture(capture.content.size.toLong, capture.byteCount,
      completeCapture(termination) && !capture.truncated)
    validateCapture(retained)
    retained
  }

  private def _write_capture(path: Path, capture: ProcessExecutionCapture): Unit =
    _write(path) { channel =>
      capture.content.grouped(64 * 1024).foreach(chunk => _write_bytes(channel, chunk.toArray))
    }

  private def _has_expected_size(path: Path, capture: RetainedCapture): Boolean =
    _regular(path, _file_read).exists { attrs =>
      require(attrs.size() == capture.length)
      true
    }
}

private[cncf] object ProcessExecutionCompletionStore {
  def systemC: Consequence[ProcessExecutionCompletionStore] = Consequence {
    val home = Path.of(System.getProperty("user.home")).toRealPath()
    new ProcessExecutionCompletionStore(home.resolve(".cncf").resolve("process-completions-v2"))
  }

  def boundLimitsC(limits: ProcessExecutionLimits): Consequence[ProcessExecutionLimits] =
    limits.requireFiniteC.map { _ =>
      val maximum = ProcessCompletionWire.maximumStreamBytes.toLong
      limits.copy(stdoutBytes = limits.stdoutBytes.map(_.min(maximum)),
        stderrBytes = limits.stderrBytes.map(_.min(maximum)))
    }

  def ownerC(context: ExecutionContext): Consequence[ProcessExecutionOwner] =
    _component_c(context.cncfCore.scope).flatMap { component =>
      val security = context.security
      val principal = security.principal.id.value
      val authenticated = SecurityAuthenticationProvenance.isProviderAuthenticated(security) ||
        SecurityAuthenticationProvenance.isTrustedLocalAuthenticated(security)
      if (!authenticated || security.subjectKind == SubjectKind.Anonymous ||
        security.subjectKind == SubjectKind.Unspecified || principal == SecurityContext.Privilege.Anonymous.principalId.value ||
        !ProcessCompletionIdentity.validText(principal))
        Consequence.securityPermissionDenied("Authenticated principal required for Process Execution completion")
      else {
        val owner = ProcessExecutionOwner(component, security.subjectKind.toString, principal)
        ProcessExecutionOwner.directoryIdC(owner).map(_ => owner)
      }
    }

  private def _component_c(scope: ScopeContext): Consequence[String] = scope match {
    case current: Component.Context => Consequence.success(current.component.instanceId.canonicalKey)
    case current => current.parent.map(_component_c).getOrElse(
      Consequence.securityPermissionDenied("Actual component instance required for Process Execution completion"))
  }
}
