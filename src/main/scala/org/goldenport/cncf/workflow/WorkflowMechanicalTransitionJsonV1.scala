package org.goldenport.cncf.workflow

import java.nio.charset.StandardCharsets.UTF_8
import io.circe.Json
import io.circe.parser.parse
import scala.util.control.NonFatal
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.workflow.WorkflowMechanicalTransition.*
import org.goldenport.cncf.workflow.WorkflowProtocolV1.TypedValue
import org.goldenport.cncf.workflow.WorkflowResultJsonV1.{PayloadCodec, _required_fields, _string, _expect}

/**
 * Separate closed mechanical receipt schema, never a ContinuationResult.
 * @since   Oct.  2, 2026
 * @version Oct. 21, 2026
 */
object WorkflowMechanicalTransitionJsonV1 {
  val schemaVersion = "cncf.workflow-mechanical-transition.v1"
  def encodeC[A](receipt: Receipt[A], codec: PayloadCodec[A]): Consequence[String] =
    encodeC(receipt, codec, WorkflowMechanicalReceiptLimits.default)

  def encodeC[A](receipt: Receipt[A], codec: PayloadCodec[A],
    limits: WorkflowMechanicalReceiptLimits): Consequence[String] = _guarded {
    if (receipt == null) Consequence.stateConflict("Mechanical receipt is missing")
    else for {
      current <- WorkflowInstanceRecordJsonV1.encodeC(receipt.current)
      next <- WorkflowInstanceRecordJsonV1.encodeC(receipt.next)
      text <- _format_c(receipt, codec, current, next, limits)
    } yield text
  }

  /** Precondition: current was consumed by native load and next was constructed
    * by the incremental append in this call chain.
    */
  private[workflow] def _encode_c_unchecked[A](receipt: Receipt[A], codec: PayloadCodec[A],
    limits: WorkflowMechanicalReceiptLimits): Consequence[String] =
    _guarded {
      _format_c(receipt, codec, WorkflowInstanceRecordJsonV1._encode_unchecked(receipt.current),
        WorkflowInstanceRecordJsonV1._encode_unchecked(receipt.next), limits)
    }

  private def _format_c[A](receipt: Receipt[A], codec: PayloadCodec[A], current: String,
    next: String, limits: WorkflowMechanicalReceiptLimits): Consequence[String] = for {
    currentjson <- _json_c(current)
    nextjson <- _json_c(next)
    text <- _encode_envelope_c(receipt, codec, schemaVersion, Vector("current" -> currentjson, "next" -> nextjson), limits)
  } yield text

  private[workflow] def _encode_envelope_c[A](receipt: Receipt[A], codec: PayloadCodec[A], version: String,
    instancefields: Vector[(String, Json)], limits: WorkflowMechanicalReceiptLimits): Consequence[String] = _guarded {
    if (!_valid_codec(codec) || receipt == null || receipt.reference == null ||
        receipt.component == null || !canonical(receipt.component.name) || receipt.operation == null ||
        !canonical(receipt.operation.service) || !canonical(receipt.operation.operation) || receipt.payload == null ||
        receipt.payload.typeIdentity != codec.typeIdentity)
      Consequence.stateConflict("Mechanical receipt payload codec is incompatible")
    else for {
      _ <- keyC(receipt.reference)
      accepted = receipt
      prefix = Vector("schemaVersion" -> Json.fromString(version),
        "reference" -> Json.obj("identity" -> Json.fromString(accepted.reference.identity),
          "revision" -> Json.fromString(accepted.reference.revision)),
        "component" -> Json.fromString(accepted.component.name),
        "operation" -> Json.obj("service" -> Json.fromString(accepted.operation.service),
          "operation" -> Json.fromString(accepted.operation.operation)))
      payload = "payload" -> Json.obj("typeIdentity" -> Json.fromString(codec.typeIdentity),
        "value" -> codec.encode(accepted.payload.value))
      text = Json.obj((prefix ++ instancefields :+ payload)*).noSpaces
      _ <- _bounded_c(text, limits)
    } yield text
  }

  def decodeC[A](text: String, catalog: WorkflowInstanceRecordJsonV1.Catalog,
    codec: PayloadCodec[A]): Consequence[Receipt[A]] =
    decodeC(text, catalog, codec, WorkflowMechanicalReceiptLimits.default)

  def decodeC[A](text: String, catalog: WorkflowInstanceRecordJsonV1.Catalog,
    codec: PayloadCodec[A], limits: WorkflowMechanicalReceiptLimits): Consequence[Receipt[A]] =
    _parse_bounded_c(text, limits).flatMap(_decode_json_c(_, catalog, codec))

  private[workflow] def _parse_bounded_c(text: String, limits: WorkflowMechanicalReceiptLimits): Consequence[Json] =
    _guarded(_bounded_c(text, limits).flatMap(_ => _json_c(text)))

  private[workflow] def _decode_json_c[A](json: Json, catalog: WorkflowInstanceRecordJsonV1.Catalog,
    codec: PayloadCodec[A]): Consequence[Receipt[A]] = _guarded {
    if (catalog == null) Consequence.stateConflict("Mechanical receipt catalog is missing")
    else for {
      fields <- _envelope_c(json, schemaVersion, Set("current", "next"), codec)
      (root, reference, component, operation, payload) = fields
      current <- WorkflowInstanceRecordJsonV1.decodeC(root("current").noSpaces, catalog)
      next <- WorkflowInstanceRecordJsonV1.decodeC(root("next").noSpaces, catalog)
    } yield Receipt(reference, component, operation, current, next, payload)
  }

  private[workflow] def _envelope_c[A](json: Json, schema: String, instancefields: Set[String], codec: PayloadCodec[A]):
      Consequence[(Map[String, Json], Reference, ComponentId, StateMachineOperationIdentity, TypedValue[A])] = _guarded {
    if (!_valid_codec(codec)) Consequence.stateConflict("Mechanical receipt codec is missing")
    else {
      val fields = for {
        root <- _required_fields(json, instancefields ++ Set("schemaVersion", "reference", "component", "operation", "payload"))
        version <- _string(root, "schemaVersion")
        _ <- _expect(version == schema, "Unsupported mechanical receipt schema")
        ref <- _required_fields(root("reference"), Set("identity", "revision"))
        id <- _string(ref, "identity")
        revision <- _string(ref, "revision")
        component <- _string(root, "component")
        op <- _required_fields(root("operation"), Set("service", "operation"))
        service <- _string(op, "service")
        operation <- _string(op, "operation")
        _ <- _expect(Vector(component, service, operation).forall(canonical), "Mechanical receipt owner or operation is noncanonical")
        payload <- _required_fields(root("payload"), Set("typeIdentity", "value"))
        kind <- _string(payload, "typeIdentity")
        _ <- _expect(kind == codec.typeIdentity, "Incompatible mechanical receipt payload type")
        value <- codec.decode(payload("value"))
        _ <- _expect(value != null, "Null mechanical receipt payload")
      } yield (root, Reference(id, revision), ComponentId(component),
        StateMachineOperationIdentity(service, operation), TypedValue(kind, value))
      fields.fold(Consequence.stateConflict(_), result => keyC(result._2).map(_ => result))
    }
  }

  private def _valid_codec[A](codec: PayloadCodec[A]): Boolean =
    codec != null && canonical(codec.typeIdentity)
  private def _bounded_c(text: String, limits: WorkflowMechanicalReceiptLimits): Consequence[Unit] = {
    if (limits == null)
      Consequence.configurationInvalid("Mechanical receipt limits are missing")
    else if (text == null || text.getBytes(UTF_8).length > limits.maxBytes)
      Consequence.stateConflict("Mechanical receipt encoding is absent or exceeds its bound")
    else Consequence.unit
  }
  private def _json_c(text: String): Consequence[Json] =
    parse(text).fold(_ => Consequence.stateConflict("Invalid mechanical instance encoding"), Consequence.success)
  private def _guarded[A](body: => Consequence[A]): Consequence[A] = {
     try body catch {
    case e: InterruptedException => Thread.currentThread().interrupt(); throw e
    case NonFatal(e) => Consequence.Failure(Conclusion.from(e))
  }
  }
}
