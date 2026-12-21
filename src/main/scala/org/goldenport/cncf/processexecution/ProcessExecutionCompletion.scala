package org.goldenport.cncf.processexecution

import java.io.IOException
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
import io.circe.{Decoder, Encoder, Json, JsonObject}
import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
import io.circe.jawn.JawnParser
import org.goldenport.Consequence
import org.goldenport.cncf.component.Component
import org.goldenport.cncf.context.{ExecutionContext, ScopeContext, SecurityContext, SubjectKind}
import org.goldenport.cncf.security.SecurityAuthenticationProvenance

/*
 * @since   Dec. 21, 2026
 * @version Dec. 21, 2026
 */
/** The caller retains a UUID before launch, for example from UUID.randomUUID().toString. */
final case class ProcessExecutionId private (value: String)

object ProcessExecutionId {
  def parseC(value: String): Consequence[ProcessExecutionId] =
    if (Option(value).exists(_canonical_uuid)) Consequence.success(new ProcessExecutionId(value))
    else Consequence.argumentFormatError("executionId", "canonical lowercase UUID", "invalid")

  private[cncf] def validateC(id: ProcessExecutionId): Consequence[ProcessExecutionId] =
    parseC(Option(id).map(_.value).getOrElse(""))

  private def _canonical_uuid(value: String): Boolean =
    value.length == 36 && (try UUID.fromString(value).toString == value
      catch { case _: IllegalArgumentException => false })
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

/** Original admitted intent. The optional caller context is opaque JSON limited to 16 KiB in UTF-8. */
final case class ProcessExecutionProvenance(
  executionId: ProcessExecutionId,
  owner: ProcessExecutionOwner,
  programIdentity: String,
  capability: String,
  family: String,
  operation: String,
  workspace: Option[ProcessExecutionWorkspace],
  candidateIdentity: Option[String],
  target: Json,
  callerContext: Option[JsonObject] = None
)

final case class ProcessOutputReference private[processexecution] (
  executionId: ProcessExecutionId,
  stream: ProcessExecutionStream,
  private[processexecution] val owner: ProcessExecutionOwner
)

final case class ProcessCompletionOutput(
  reference: ProcessOutputReference, retainedBytes: Long, byteCount: Long, complete: Boolean
)

/** The typed operation owns the interpretation of its versioned extension. */
final case class ProcessCompletionEvidence(schema: String, payload: Json)

final case class ProcessExecutionCompletion(
  provenance: ProcessExecutionProvenance,
  termination: ProcessExecutionTermination,
  stdout: ProcessCompletionOutput,
  stderr: ProcessCompletionOutput,
  artifacts: Vector[ProcessExecutionArtifact],
  elapsedMillis: Long,
  evidence: Option[ProcessCompletionEvidence]
)

enum ProcessCompletionState {
  case Absent, Unfinished, Corrupt, Mismatch, Unreadable
  case Partial(completion: Option[ProcessExecutionCompletion])
  case Unconfirmed(completion: ProcessExecutionCompletion)
  case Completed(completion: ProcessExecutionCompletion)
}

enum ProcessOutputRange {
  case Bytes(content: Vector[Byte])
  case Unavailable(state: ProcessCompletionState)
}

object ProcessOutputRange {
  val maximumBytes: Int = 1024 * 1024
}

/** Each record is <root>/<owner-id>/<execution-uuid>/{stdout,stderr,terminal.json}.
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

  def sealC(provenance: ProcessExecutionProvenance, result: ProcessExecutionResult, limits: ProcessExecutionLimits,
    evidence: Option[ProcessCompletionEvidence],
    verify: ProcessExecutionCompletion => Boolean = _ => true): Consequence[ProcessCompletionState] =
    recordDirectoryC(provenance.owner, provenance.executionId).flatMap { directory =>
      Consequence {
        val interrupted = Thread.interrupted()
        try {
          require(result.safeProgramIdentity == provenance.programIdentity && result.elapsedMillis >= 0L)
          val stdout = _capture(result.stdout, limits.stdoutBytes.get, result.termination)
          val stderr = _capture(result.stderr, limits.stderrBytes.get, result.termination)
          val artifacts = result.artifacts.map(value => RetainedArtifact(value.name.value, value.kind.toString, value.byteCount))
          val record = TerminalRecord(provenance, terminal(result.termination), stdout, stderr,
            artifacts, result.elapsedMillis, evidence)
          val (status, completion) = state(record)
          require(verify(completion))
          val body = terminalEvidence(record).noSpaces.getBytes(UTF_8)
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
    }

  def lookupC(owner: ProcessExecutionOwner, executionId: ProcessExecutionId): Consequence[ProcessCompletionState] =
    recordDirectoryC(owner, executionId).map { directory =>
      _read[ProcessCompletionState](directory, owner, executionId)(identity) { (record, status) =>
        val stdout = _has_expected_size(directory.resolve("stdout"), record.stdout)
        val stderr = _has_expected_size(directory.resolve("stderr"), record.stderr)
        if (stdout && stderr) status else Partial(None)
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

  def readRangeC(owner: ProcessExecutionOwner, executionId: ProcessExecutionId, stream: ProcessExecutionStream,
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

  private def _read_range_c(owner: ProcessExecutionOwner, id: ProcessExecutionId, stream: ProcessExecutionStream,
    offset: Long, length: Int, partialfiles: Vector[String]): Consequence[ProcessOutputRange] =
    recordDirectoryC(owner, id).map { directory =>
      _read[ProcessOutputRange](directory, owner, id, partialfiles)(ProcessOutputRange.Unavailable.apply) {
        case (record, Completed(_)) =>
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
        case (_, status) => ProcessOutputRange.Unavailable(status)
      }
    }

  private def _read[A](directory: Path, owner: ProcessExecutionOwner, id: ProcessExecutionId,
    partialfiles: Vector[String] = _stream_names)(
    otherwise: ProcessCompletionState => A)(read: (TerminalRecord, ProcessCompletionState) => A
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
          if (record.provenance.owner != owner || record.provenance.executionId != id) otherwise(Mismatch)
          else read(record, state(record)._1)
      }
    } catch {
      case _: CharacterCodingException => otherwise(Corrupt)
      case _: IOException => otherwise(Unreadable)
      case NonFatal(_) => otherwise(Corrupt)
    }
  }

  private[cncf] def recordDirectoryC(owner: ProcessExecutionOwner, id: ProcessExecutionId): Consequence[Path] =
    for {
      executionid <- ProcessExecutionId.validateC(id)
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

  private def _read_metadata(path: Path, size: Long): Json = {
    require(size > 0 && size <= maximumMetadataBytes)
    Using.resource(FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel =>
      val body = _read_bytes(channel, 0, size.toInt)
      require(channel.size() == size)
      parse(UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString)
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

private[processexecution] object ProcessCompletionWire {
  val maximumMetadataBytes: Int = 16 * 1024 * 1024
  val maximumStreamBytes: Int = 128 * 1024 * 1024
  private val _maximum_caller_context_bytes = 16 * 1024
  private val _parser = JawnParser(allowDuplicateKeys = false)

  final case class RetainedCapture(length: Long, byteCount: Long, complete: Boolean)

  final case class Terminal(kind: String, exit: Option[Int] = None, stream: Option[String] = None)
  final case class RetainedArtifact(name: String, kind: String, byteCount: Long)
  final case class TerminalRecord(provenance: ProcessExecutionProvenance, termination: Terminal, stdout: RetainedCapture,
    stderr: RetainedCapture, artifacts: Vector[RetainedArtifact], elapsedMillis: Long,
    evidence: Option[ProcessCompletionEvidence])

  private given Encoder[ProcessExecutionId] = Encoder.encodeString.contramap(_.value)
  private given Decoder[ProcessExecutionId] = Decoder.decodeString.emap(value =>
    ProcessExecutionId.parseC(value).toOption.toRight("Invalid Process Execution ID"))
  private given Encoder[ProcessExecutionOwner] = deriveEncoder
  private given Decoder[ProcessExecutionOwner] = deriveDecoder
  private given Encoder[ProcessExecutionWorkspace] = deriveEncoder
  private given Decoder[ProcessExecutionWorkspace] = deriveDecoder
  private given Encoder[ProcessExecutionProvenance] = deriveEncoder
  private given Decoder[ProcessExecutionProvenance] = deriveDecoder
  private given Encoder[RetainedCapture] = deriveEncoder
  private given Decoder[RetainedCapture] = deriveDecoder
  private given Encoder[Terminal] = deriveEncoder
  private given Decoder[Terminal] = deriveDecoder
  private given Encoder[ProcessCompletionEvidence] = deriveEncoder
  private given Decoder[ProcessCompletionEvidence] = deriveDecoder
  private given Encoder[RetainedArtifact] = deriveEncoder
  private given Decoder[RetainedArtifact] = deriveDecoder
  private given Encoder[TerminalRecord] = deriveEncoder
  private given Decoder[TerminalRecord] = deriveDecoder

  def validCallerContext(value: Option[JsonObject]): Boolean =
    value.forall(context => Json.fromJsonObject(context).noSpaces.getBytes(UTF_8).length <= _maximum_caller_context_bytes)

  def parse(text: String): Json = _parser.parse(text).toOption.get

  def completeCapture(value: ProcessExecutionTermination): Boolean = value match {
    case ProcessExecutionTermination.Exited(_) | ProcessExecutionTermination.NotStarted => true
    case _ => false
  }

  def validateCapture(value: RetainedCapture): Unit =
    require(value.length >= 0L && value.length <= maximumStreamBytes && value.byteCount >= value.length &&
      (!value.complete || value.length == value.byteCount))

  def terminalEvidence(record: TerminalRecord): Json =
    Json.obj("schema" -> Json.fromString("cncf.process-execution-terminal.v2"), "terminal" ->
      summon[Encoder[TerminalRecord]].apply(record))

  def readTerminal(json: Json): TerminalRecord = {
    val cursor = json.hcursor
    require(cursor.get[String]("schema").toOption.contains("cncf.process-execution-terminal.v2"))
    val record = cursor.get[TerminalRecord]("terminal").toOption.get
    require(record.elapsedMillis >= 0L)
    record
  }

  def terminal(value: ProcessExecutionTermination): Terminal = value match {
    case ProcessExecutionTermination.Exited(code) => Terminal("exited", exit = Some(code))
    case ProcessExecutionTermination.OutputLimitExceeded(stream) => Terminal("output-limit", stream = Some(stream.toString))
    case ProcessExecutionTermination.ArtifactLimitExceeded => Terminal("artifact-limit")
    case ProcessExecutionTermination.NotStarted => Terminal("not-started")
    case ProcessExecutionTermination.LaunchFailed => Terminal("launch-failed")
    case ProcessExecutionTermination.TimedOut => Terminal("timed-out")
    case ProcessExecutionTermination.Cancelled => Terminal("cancelled")
    case ProcessExecutionTermination.TerminationUnconfirmed => Terminal("unconfirmed")
  }

  def state(record: TerminalRecord): (ProcessCompletionState, ProcessExecutionCompletion) = {
    val provenance = record.provenance
    require(validCallerContext(provenance.callerContext))
    validateCapture(record.stdout)
    validateCapture(record.stderr)
    def _output_(stream: ProcessExecutionStream, capture: RetainedCapture) =
      ProcessCompletionOutput(ProcessOutputReference(provenance.executionId, stream, provenance.owner),
        capture.length, capture.byteCount, capture.complete)
    val termination = record.termination match {
      case Terminal("exited", Some(code), None) => ProcessExecutionTermination.Exited(code)
      case Terminal("output-limit", None, Some(stream)) =>
        ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.valueOf(stream))
      case Terminal("artifact-limit", None, None) => ProcessExecutionTermination.ArtifactLimitExceeded
      case Terminal("not-started", None, None) => ProcessExecutionTermination.NotStarted
      case Terminal("launch-failed", None, None) => ProcessExecutionTermination.LaunchFailed
      case Terminal("timed-out", None, None) => ProcessExecutionTermination.TimedOut
      case Terminal("cancelled", None, None) => ProcessExecutionTermination.Cancelled
      case Terminal("unconfirmed", None, None) => ProcessExecutionTermination.TerminationUnconfirmed
      case _ => throw new IllegalArgumentException("Invalid retained termination")
    }
    require(completeCapture(termination) || (!record.stdout.complete && !record.stderr.complete))
    if (termination == ProcessExecutionTermination.NotStarted)
      require(record.stdout.byteCount == 0L && record.stderr.byteCount == 0L && record.artifacts.isEmpty)
    val artifacts = record.artifacts.map { value =>
      require(value.byteCount >= 0L)
      ProcessExecutionArtifact(ProcessArtifactName.parseC(value.name).toOption.get,
        ProcessArtifactKind.valueOf(value.kind), value.byteCount)
    }
    val completion = ProcessExecutionCompletion(provenance, termination,
      _output_(ProcessExecutionStream.Stdout, record.stdout), _output_(ProcessExecutionStream.Stderr, record.stderr),
      artifacts, record.elapsedMillis, record.evidence)
    val status = termination match {
      case ProcessExecutionTermination.TerminationUnconfirmed | ProcessExecutionTermination.LaunchFailed =>
        ProcessCompletionState.Unconfirmed(completion)
      case _ if !record.stdout.complete || !record.stderr.complete => ProcessCompletionState.Partial(Some(completion))
      case _ => ProcessCompletionState.Completed(completion)
    }
    status -> completion
  }
}
