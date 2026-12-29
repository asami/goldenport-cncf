package org.goldenport.cncf.processexecution

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import scala.util.control.NonFatal
import io.circe.{Decoder, Encoder, Json, JsonNumber}
import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
import io.circe.jawn.JawnParser
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.validation.ValidationExecutionModeV1.Observation
import org.goldenport.cncf.workspace.{WorkspaceId, WorkspaceRelativePath}

/*
 * @since   Dec. 21, 2026
 * @version Dec. 21, 2026
 */
/** Versioned terminal encoding. Operation-specific values stay at the wire boundary until requested. */
private[processexecution] object ProcessCompletionWire {
  val maximumMetadataBytes: Int = 16 * 1024 * 1024
  val maximumStreamBytes: Int = 128 * 1024 * 1024
  private val _maximum_caller_context_bytes = 16 * 1024
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _v2 = "cncf.process-execution-terminal.v2"
  private val _v3 = "cncf.process-execution-terminal.v3"

  final case class RetainedCapture(length: Long, byteCount: Long, complete: Boolean)
  final case class Terminal(kind: String, exit: Option[Int] = None, stream: Option[String] = None)
  final case class RetainedArtifact(name: String, kind: String, byteCount: Long)
  final case class EncodedContext(schema: String, payload: Json)
  final case class Extension(schema: String, payload: Json)
  final case class Provenance(executionId: String, owner: ProcessExecutionOwner, programIdentity: String,
    capability: String, family: String, operation: String, workspace: Option[ProcessExecutionWorkspace],
    candidateIdentity: Option[String], target: Option[Json], callerContext: Option[Json], origin: Option[String])
  final case class TerminalRecord(provenance: Provenance, termination: Terminal, stdout: RetainedCapture,
    stderr: RetainedCapture, artifacts: Vector[RetainedArtifact], elapsedMillis: Long, evidence: Option[Json],
    schema: Option[String] = None)

  private given Encoder[ProcessExecutionOwner] = deriveEncoder
  private given Decoder[ProcessExecutionOwner] = deriveDecoder
  private given Encoder[ProcessExecutionWorkspace] = deriveEncoder
  private given Decoder[ProcessExecutionWorkspace] = deriveDecoder
  private given Encoder[Provenance] = deriveEncoder
  private given Decoder[Provenance] = deriveDecoder
  private given Encoder[RetainedCapture] = deriveEncoder
  private given Decoder[RetainedCapture] = deriveDecoder
  private given Encoder[Terminal] = deriveEncoder
  private given Decoder[Terminal] = deriveDecoder
  private given Encoder[RetainedArtifact] = deriveEncoder
  private given Decoder[RetainedArtifact] = deriveDecoder
  private given Encoder[EncodedContext] = deriveEncoder
  private given Decoder[EncodedContext] = deriveDecoder
  private given Encoder[Extension] = deriveEncoder
  private given Decoder[Extension] = deriveDecoder
  private given Encoder[TerminalRecord] = deriveEncoder
  private given Decoder[TerminalRecord] = deriveDecoder

  def parse(text: String): Json = _parser.parse(text).fold(throw _, identity)

  def encodeContextC[C](value: Option[C], codec: ProcessCompletionContextCodec[C]): Consequence[Option[EncodedContext]] =
    value match {
      case None => Consequence.success(None)
      case Some(context) =>
        _context_conversion_c {
          val schema = codec.schema
          if (!ProcessCompletionIdentity.validText(schema)) _invalid_context_c
          else codec.encode(context).flatMap { payload =>
            if (_bounded_context(payload)) Consequence.success(Some(EncodedContext(schema, payload)))
            else _invalid_context_c
          }
        }
    }

  def decodeContextC[C](record: TerminalRecord, codec: ProcessCompletionContextCodec[C]): Consequence[Option[C]] =
    record.provenance.callerContext match {
      case None => Consequence.success(None)
      case Some(encoded) =>
        _context_conversion_c {
          if (record.schema.contains(_v2)) {
            require(_bounded_context(encoded))
            codec.decodeLegacy(encoded.asObject.get).map(Some(_))
          } else {
            val context = encoded.as[EncodedContext].fold(throw _, identity)
            if (context.schema != codec.schema || !_bounded_context(context.payload))
              _invalid_context_c
            else codec.decode(context.payload).map(Some(_))
          }
        }
    }

  private def _bounded_context(payload: Json): Boolean =
    payload.noSpaces.getBytes(UTF_8).length <= _maximum_caller_context_bytes

  private def _context_conversion_c[A](result: => Consequence[A]): Consequence[A] =
    try result catch { case NonFatal(_) => _invalid_context_c }

  private def _invalid_context_c[A]: Consequence[A] =
    Consequence.argumentFormatError("callerContext", "decodable matching schema and at most 16384 UTF-8 bytes", "invalid")

  def completeCapture(value: ProcessExecutionTermination): Boolean = value match {
    case ProcessExecutionTermination.Exited(_) | ProcessExecutionTermination.NotStarted => true
    case _ => false
  }

  def validateCapture(value: RetainedCapture): Unit =
    require(value.length >= 0L && value.length <= maximumStreamBytes && value.byteCount >= value.length &&
      (!value.complete || value.length == value.byteCount))

  def newRecord(provenance: ProcessExecutionProvenance, context: Option[EncodedContext],
    target: Option[SbtCompletionTargetIdentity], termination: ProcessExecutionTermination,
    stdout: RetainedCapture, stderr: RetainedCapture, artifacts: Vector[RetainedArtifact],
    elapsedMillis: Long, evidence: Option[SbtCompletionEvidence]): TerminalRecord = {
    val wire = Provenance(provenance.executionId.value, provenance.owner, provenance.programIdentity,
      provenance.capability, provenance.family, provenance.operation, provenance.workspace,
      provenance.candidateIdentity, target.map(SbtCompletionWire.targetJson),
      context.map(summon[Encoder[EncodedContext]].apply), Some(provenance.origin.toString))
    TerminalRecord(wire, terminal(termination), stdout, stderr, artifacts, elapsedMillis,
      evidence.map(value => summon[Encoder[Extension]].apply(SbtCompletionWire.encode(value))))
  }

  def terminalBytes(record: TerminalRecord): Array[Byte] = {
    val body = summon[Encoder[TerminalRecord]].apply(record).mapObject(_.remove("schema"))
    Json.obj("schema" -> Json.fromString(_v3), "terminal" -> body).noSpaces.getBytes(UTF_8)
  }

  def readTerminal(text: String): TerminalRecord = {
    val cursor = parse(text).hcursor
    val schema = cursor.get[String]("schema").fold(throw _, identity)
    require(schema == _v2 || schema == _v3)
    val record = cursor.get[TerminalRecord]("terminal").fold(throw _, identity)
    require(record.elapsedMillis >= 0L)
    record.copy(schema = Some(schema))
  }

  def readProvenance(record: TerminalRecord): ProcessExecutionProvenance = {
    val wire = record.provenance
    val id = StoredProcessExecutionId.parseC(wire.executionId).toOption.get
    val origin = if (record.schema.contains(_v2)) {
      require(id.isInstanceOf[StoredProcessExecutionId.LegacyUuid])
      if (wire.family == "sbt") ProcessCompletionOrigin.IntegratedSbt else ProcessCompletionOrigin.LegacyProcess
    } else {
      require(id.isInstanceOf[ProcessExecutionId])
      ProcessCompletionOrigin.valueOf(wire.origin.get)
    }
    ProcessExecutionProvenance(id, wire.owner, wire.programIdentity, wire.capability,
      wire.family, wire.operation, wire.workspace, wire.candidateIdentity, origin)
  }

  def sbtFactsC[C](record: TerminalRecord, completion: ProcessExecutionCompletion[C]): Consequence[SbtExecutionFacts] = {
    val provenance = completion.provenance
    try {
      require(provenance.origin == ProcessCompletionOrigin.IntegratedSbt && provenance.family == "sbt")
      val target = SbtCompletionWire.readTarget(record.provenance.target.get)
      val evidence = SbtCompletionWire.decode(record.evidence.get.as[Extension].fold(throw _, identity),
        completion.termination, target.workspaceId)
      SbtCompletionEvidence.verifyC(completion, target, evidence)
    } catch {
      case NonFatal(_) => Consequence.argumentFormatError("sbtEvidence", "matching sealed SBT interpretation", "unavailable or invalid")
    }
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

  def state[C](record: TerminalRecord, provenance: ProcessExecutionProvenance,
    context: Option[C]): ProcessCompletionState[C] = {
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
      artifacts, record.elapsedMillis, context)
    termination match {
      case ProcessExecutionTermination.TerminationUnconfirmed | ProcessExecutionTermination.LaunchFailed =>
        ProcessCompletionState.Unconfirmed(completion)
      case _ if !record.stdout.complete || !record.stderr.complete => ProcessCompletionState.Partial(Some(completion))
      case _ => ProcessCompletionState.Completed(completion)
    }
  }
}

/** Decodes the existing SBT wire schema directly into typed selection and operation evidence. */
private[processexecution] object SbtCompletionWire {
  import ProcessCompletionWire.Extension
  import SbtCompletionTargetIdentity.RegisteredInput

  private val _schema = "cncf.sbt-completion-evidence.v1"

  private final case class Selection(classes: Vector[String], suites: Int, tests: Long)
  private final case class TestSelection(verified: Option[Selection], rejected: Option[String])
  private final case class Mode(observed: Option[Observation], unverified: Option[String])
  private final case class DiscoveryBuild(binding: SbtValidationDiscovery.Binding, products: Vector[String],
    classpath: Vector[String])
  private final case class Discovery(available: Option[DiscoveryBuild], unavailable: Option[String])
  private final case class CaseResult(selected: Json, status: String, observation: Option[Observation])
  private given Encoder[Selection] = deriveEncoder
  private given Decoder[Selection] = deriveDecoder
  private given Encoder[TestSelection] = deriveEncoder
  private given Decoder[TestSelection] = deriveDecoder
  private given Encoder[Observation] = deriveEncoder
  private given Decoder[Observation] = deriveDecoder
  private given Encoder[Mode] = deriveEncoder
  private given Decoder[Mode] = deriveDecoder
  private given Encoder[SbtValidationDiscovery.Binding] = deriveEncoder
  private given Decoder[SbtValidationDiscovery.Binding] = deriveDecoder
  private given Encoder[DiscoveryBuild] = deriveEncoder
  private given Decoder[DiscoveryBuild] = deriveDecoder
  private given Encoder[Discovery] = deriveEncoder
  private given Decoder[Discovery] = deriveDecoder
  private given Encoder[CaseResult] = deriveEncoder
  private given Decoder[CaseResult] = deriveDecoder
  private given Encoder[SbtSuiteNameConfirmation] = Encoder.encodeString.contramap(_.toString)
  private given Decoder[SbtSuiteNameConfirmation] = Decoder.decodeString.emap(value =>
    SbtSuiteNameConfirmation.values.find(_.toString == value).toRight("Invalid suite-name confirmation"))
  private given Encoder[SbtTestObservation] = deriveEncoder
  private given Decoder[SbtTestObservation] = deriveDecoder

  private given Encoder[SbtTestSelectionFailure] = Encoder.encodeString.contramap(_.toString)
  private given Decoder[SbtTestSelectionFailure] = _enum_decoder(SbtTestSelectionFailure.values)
  private given Encoder[SbtAdmissionTestReport] = deriveEncoder
  private given Decoder[SbtAdmissionTestReport] = deriveDecoder
  private given Encoder[SbtFullTestReport] = deriveEncoder
  private given Decoder[SbtFullTestReport] = deriveDecoder

  private final case class RetainedEvidence(
    outcome: String, reason: Option[SbtTestSelectionFailure], exitCode: Option[Int],
    testSelection: Option[TestSelection], testObservation: Option[SbtTestObservation],
    admission: Option[SbtAdmissionTestReport], full: Option[SbtFullTestReport],
    fullFailure: Option[SbtTestSelectionFailure], validationMode: Option[Mode], discovery: Option[Discovery],
    batch: Option[Vector[CaseResult]], lintIdentity: Option[(String, String)], compilerEvidence: Option[Json]
  )
  private val _encoder: Encoder[RetainedEvidence] = deriveEncoder
  private val _decoder: Decoder[RetainedEvidence] = deriveDecoder

  def decode(extension: Extension, termination: ProcessExecutionTermination,
    workspace: WorkspaceId): SbtCompletionEvidence = {
    require(extension.schema == _schema)
    val retained = _decoder.decodeJson(extension.payload).fold(throw _, identity)
    val outcome = (retained.outcome, retained.reason, retained.exitCode) match {
      case ("succeeded", None, None) => SbtExecutionOutcome.Succeeded
      case ("not-executed", None, None) => SbtExecutionOutcome.NotExecuted
      case ("incomplete", None, None) => SbtExecutionOutcome.Incomplete(termination)
      case ("failed", None, Some(code)) => SbtExecutionOutcome.Failed(code)
      case ("unverified-tests", Some(reason), None) => SbtExecutionOutcome.UnverifiedTests(reason)
      case ("test-validation-failed", Some(reason), None) => SbtExecutionOutcome.TestValidationFailed(reason)
      case _ => throw new IllegalArgumentException("Invalid retained SBT outcome")
    }
    val selection = retained.testSelection.map {
      case TestSelection(Some(value), None) => SbtTestSelectionResult.Verified(value.classes, value.suites, value.tests)
      case TestSelection(None, Some(reason)) => SbtTestSelectionResult.Rejected(SbtTestSelectionFailure.valueOf(reason))
      case _ => throw new IllegalArgumentException("Invalid retained SBT selection")
    }
    val full: Option[Either[SbtTestSelectionFailure, SbtFullTestReport]] = (retained.full, retained.fullFailure) match {
      case (Some(value), None) => Some(Right(value))
      case (None, Some(reason)) => Some(Left(reason))
      case (None, None) => None
      case _ => throw new IllegalArgumentException("Invalid retained SBT FULL report")
    }
    val mode = retained.validationMode.map {
      case Mode(Some(value), None) => SbtValidationMode.Result.Observed(value)
      case Mode(None, Some(reason)) => SbtValidationMode.Result.Unverified(reason)
      case _ => throw new IllegalArgumentException("Invalid retained SBT validation mode")
    }
    val discovery = retained.discovery.map {
      case Discovery(Some(value), None) => SbtValidationDiscovery.Result.Available(
        SbtValidationDiscovery.Build(workspace, value.binding, value.products.map(Path.of(_)), value.classpath.map(Path.of(_))))
      case Discovery(None, Some(reason)) => SbtValidationDiscovery.Result.Unavailable(reason)
      case _ => throw new IllegalArgumentException("Invalid retained SBT discovery")
    }
    val batch = retained.batch.map(_.map(row =>
      SbtValidationMode.CaseResult(_read_case(row.selected), row.status, row.observation)))
    val compiler = retained.compilerEvidence.map(json => SbtCompilerEvidence.decodeSealedC(json.noSpaces).toOption.get)
    SbtCompletionEvidence(outcome, selection, retained.testObservation,
      retained.admission, full, mode, discovery, batch, retained.lintIdentity, compiler)
  }

  def encode(value: SbtCompletionEvidence): Extension = {
    val outcome = value.outcome match {
      case SbtExecutionOutcome.Succeeded => ("succeeded", None, None)
      case SbtExecutionOutcome.NotExecuted => ("not-executed", None, None)
      case SbtExecutionOutcome.Incomplete(_) => ("incomplete", None, None)
      case SbtExecutionOutcome.Failed(exit) => ("failed", None, Some(exit))
      case SbtExecutionOutcome.UnverifiedTests(reason) => ("unverified-tests", Some(reason), None)
      case SbtExecutionOutcome.TestValidationFailed(reason) => ("test-validation-failed", Some(reason), None)
    }
    val full = value.fullReport
    val retained = RetainedEvidence(outcome._1, outcome._2, outcome._3, value.testSelection.map {
      case SbtTestSelectionResult.Verified(classes, suites, tests) => TestSelection(Some(Selection(classes, suites, tests)), None)
      case SbtTestSelectionResult.Rejected(reason) => TestSelection(None, Some(reason.toString))
    }, value.testObservation, value.admissionReport, full.flatMap(_.toOption), full.flatMap(_.left.toOption),
      value.validationMode.map {
        case SbtValidationMode.Result.Observed(observation) => Mode(Some(observation), None)
        case SbtValidationMode.Result.Unverified(reason) => Mode(None, Some(reason))
      }, value.discovery.map {
        case SbtValidationDiscovery.Result.Available(build) =>
          Discovery(Some(DiscoveryBuild(build.binding, build.products.map(_.toString), build.fullClasspath.map(_.toString))), None)
        case SbtValidationDiscovery.Result.Unavailable(reason) => Discovery(None, Some(reason))
      }, value.batch.map(_.map(row => CaseResult(_case_json(row.selected), row.status, row.observation))),
      value.lintIdentity,
      value.compilerEvidence.map(evidence => ProcessCompletionWire.parse(SbtCompilerEvidence.encode(evidence))))
    Extension(_schema, _encoder(retained))
  }

  def readTarget(json: Json): SbtCompletionTargetIdentity = {
    val cursor = json.hcursor
    val workspace = WorkspaceId.parseC(cursor.get[String]("workspace").fold(throw _, identity)).toOption.get
    val scope = SbtTestScope.valueOf(cursor.get[String]("testScope").fold(throw _, identity))
    val scenario = cursor.get[Option[Json]]("scenario").fold(throw _, identity).map(_read_scenario)
    val estimate = cursor.get[Option[Json]]("validationEstimate").fold(throw _, identity).map(_read_estimate)
    val mode = cursor.get[Option[String]]("validationMode").fold(throw _, identity)
    val provider = cursor.get[Option[String]]("validationProvider").fold(throw _, identity)
    val discovery = cursor.get[Boolean]("validationDiscovery").fold(throw _, identity)
    val batch = cursor.get[Vector[Json]]("validationBatch").fold(throw _, identity).map(_read_case)
    val scoped = cursor.get[Option[Json]]("scopedInput").fold(throw _, identity).map(_read_scoped)
    val lint = cursor.get[Option[Vector[String]]]("lintInput").fold(throw _, identity).map {
      case Vector(identity, revision) => identity -> revision
      case _ => throw new IllegalArgumentException("Invalid retained SBT lint identity")
    }
    val compiler = cursor.get[Boolean]("compilerEvidenceRequested").fold(throw _, identity)
    val classes = cursor.get[Option[Vector[String]]]("suiteClasses").fold(throw _, identity)
    SbtCompletionTargetIdentity(workspace, scenario, estimate, mode, provider, discovery, batch, scoped, lint,
      scope, compiler, classes)
  }

  private def _read_scoped(json: Json): SbtScopedInput = {
    val fields = json.asArray.get
    require(fields.size == 7)
    val publication = Option.when(!fields(6).isNull) {
      val values = fields(6).asArray.get
      require(values.size == 3)
      SbtScopedPublication(values(0).asString.get, WorkspaceRelativePath.parseC(values(1).asString.get).toOption.get,
        WorkspaceRelativePath.parseC(values(2).asString.get).toOption.get)
    }
    SbtScopedInput(ComponentId(fields(0).asString.get), WorkspaceId.parseC(fields(1).asString.get).toOption.get,
      WorkspaceId.parseC(fields(2).asString.get).toOption.get, fields(3).asString.get, fields(4).asString.get,
      WorkspaceRelativePath.parseC(fields(5).asString.get).toOption.get, publication)
  }

  private def _read_estimate(json: Json): SbtCompletionTargetIdentity.Estimate = {
    import SbtCompletionTargetIdentity.{Estimate, Leaf}
    val fields = json.asArray.get
    require(fields.size == 6)
    val costs = fields(4).asArray.get.map(_.asNumber.flatMap(_.toLong).get)
    require(costs.size == 4)
    val leaves = fields(5).asArray.get.map { leaf =>
      val entries = leaf.asArray.get
      require(entries.size == 5)
      val inputs = entries(4).asObject.map(_.toMap.view.mapValues(registeredInput).toMap)
      require(entries(4).isNull || inputs.nonEmpty)
      Leaf(entries(0).asString.get, entries(1).asString.get, entries(2).asNumber.flatMap(_.toLong).get,
        entries(3).asBoolean.get, inputs)
    }
    Estimate(fields(0).asString.get, fields(1).asString.get, leaves,
      SbtValidationEstimate.Preparation(costs(0), costs(1), costs(2), costs(3)),
      fields(2).asNumber.flatMap(_.toBigDecimal).get, fields(3).asNumber.flatMap(_.toLong).get)
  }

  def registeredInput(json: Json): SbtCompletionTargetIdentity.RegisteredInput = {
    import SbtCompletionTargetIdentity.RegisteredInput.*
    json.fold[RegisteredInput](NullValue, BooleanValue.apply,
      number => {
        // Classify the decimal as it will be read from the terminal record.
        val token = number.toString
        JsonNumber.fromDecimalStringUnsafe(token).toBigDecimal
          .fold[RegisteredInput](DecimalToken(token))(NumberValue.apply)
      },
      StringValue.apply, values => ArrayValue(values.map(registeredInput)),
      fields => ObjectValue(fields.toMap.view.mapValues(registeredInput).toMap))
  }

  private def _registered_input_json(value: SbtCompletionTargetIdentity.RegisteredInput): Json = {
    import SbtCompletionTargetIdentity.RegisteredInput.*
    value match {
      case NullValue => Json.Null
      case BooleanValue(data) => Json.fromBoolean(data)
      case NumberValue(data) => Json.fromBigDecimal(data)
      case DecimalToken(data) => Json.fromJsonNumber(JsonNumber.fromDecimalStringUnsafe(data))
      case StringValue(data) => Json.fromString(data)
      case ArrayValue(values) => Json.fromValues(values.map(_registered_input_json))
      case ObjectValue(fields) => Json.obj(fields.toVector.sortBy(_._1).map { (key, data) => key -> _registered_input_json(data) }*)
    }
  }

  private def _enum_decoder[A](values: Array[A]): Decoder[A] =
    Decoder.decodeString.emap(value => values.find(_.toString == value).toRight("Invalid retained enum value"))

  private def _case_json(selected: SbtValidationMode.Case): Json =
    Json.arr(_scenario(selected.selector), Json.fromString(selected.mode), _optional(selected.requiredProvider)(Json.fromString))

  private def _read_case(json: Json): SbtValidationMode.Case = {
    val fields = json.asArray.get
    require(fields.size == 3)
    SbtValidationMode.Case(_read_scenario(fields(0)), fields(1).asString.get, fields(2).asString)
  }

  private def _read_scenario(json: Json): SbtScenarioSelection = {
    val fields = json.asArray.get
    require(fields.size == 3)
    val parameters = fields(2).asObject.get.toIterable.map { (key, value) =>
      val parameter = value.asString.map(SbtScenarioParameters.Value.Text.apply)
        .orElse(value.asBoolean.map(SbtScenarioParameters.Value.BooleanValue.apply))
        .orElse(value.asNumber.flatMap(_.toLong).map(SbtScenarioParameters.Value.Integer.apply)).get
      key -> parameter
    }.toMap
    SbtScenarioSelection(fields(0).asString.get, fields(1).asString.get, parameters)
  }

  private def _optional[A](value: Option[A])(encode: A => Json): Json = value.fold(Json.Null)(encode)
  private def _strings(values: Vector[String]): Json = Json.arr(values.map(Json.fromString)*)

  def targetJson(value: SbtCompletionTargetIdentity): Json = Json.obj(
    "workspace" -> Json.fromString(value.workspaceId.print),
    "scenario" -> _optional(value.scenario)(_scenario),
    "validationEstimate" -> _optional(value.validationEstimate)(_estimate),
    "validationMode" -> _optional(value.validationMode)(Json.fromString),
    "validationProvider" -> _optional(value.validationProvider)(Json.fromString),
    "validationDiscovery" -> Json.fromBoolean(value.validationDiscovery),
    "validationBatch" -> Json.arr(value.validationBatch.map(_case_json)*),
    "scopedInput" -> _optional(value.scopedInput)(input => Json.arr(Json.fromString(input.component.name),
      Json.fromString(input.buildWorkspace.print), Json.fromString(input.ownerWorkspace.print),
      Json.fromString(input.scope), Json.fromString(input.selection), Json.fromString(input.input.value),
      _optional(input.publication)(publication => _strings(Vector(publication.publication,
        publication.repository.value, publication.staging.value))))),
    "lintInput" -> _optional(value.lintIdentity)(input => _strings(Vector(input._1, input._2))),
    "testScope" -> Json.fromString(value.testScope.toString),
    "compilerEvidenceRequested" -> Json.fromBoolean(value.compilerEvidenceRequested)).mapObject { fields =>
    value.suiteClasses.fold(fields)(classes => fields.add("suiteClasses", _strings(classes)))
  }

  private def _scenario(value: SbtScenarioSelection): Json = Json.arr(
    Json.fromString(value.suiteClassName), Json.fromString(value.testName),
    Json.obj(value.parameters.toVector.sortBy(_._1).map { (key, data) =>
      key -> (data match {
        case SbtScenarioParameters.Value.Text(text) => Json.fromString(text)
        case SbtScenarioParameters.Value.BooleanValue(boolean) => Json.fromBoolean(boolean)
        case SbtScenarioParameters.Value.Integer(integer) => Json.fromLong(integer)
      })
    }*))

  private def _estimate(value: SbtCompletionTargetIdentity.Estimate): Json = Json.arr(
    Json.fromString(value.selectionReason), Json.fromString(value.sourceRevision), Json.fromBigDecimal(value.multiplier),
    Json.fromLong(value.completedPreparationNanos), Json.arr(value.preparation.values.map(Json.fromLong)*),
    Json.arr(value.leaves.map(leaf => Json.arr(Json.fromString(leaf.suiteClassName), Json.fromString(leaf.testName),
      Json.fromLong(leaf.expectedNanos), Json.fromBoolean(leaf.usedDefault),
      _optional(leaf.registeredInputs)(inputs => Json.obj(inputs.toVector.sortBy(_._1).map { (key, data) => key -> _registered_input_json(data) }*))))*))
}
