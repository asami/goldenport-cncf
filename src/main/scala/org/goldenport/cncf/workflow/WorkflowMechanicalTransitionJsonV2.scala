package org.goldenport.cncf.workflow

import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.workflow.WorkflowInstancePersistence.{InstanceIdentity, InstanceRevision}
import org.goldenport.cncf.workflow.WorkflowMechanicalTransition.{Receipt, Reference}
import org.goldenport.cncf.workflow.WorkflowProtocolV1.TypedValue
import org.goldenport.cncf.workflow.WorkflowResultJsonV1.{PayloadCodec, _string}

/** The authoritative instance history supplies the two exact revision projections. */
private[workflow] object WorkflowMechanicalTransitionJsonV2 {
  val schemaVersion = "cncf.workflow-mechanical-transition.v2"

  final case class Stored[A](reference: Reference, component: ComponentId,
    operation: StateMachineOperationIdentity, instance: InstanceIdentity,
    previous: InstanceRevision, next: InstanceRevision, payload: TypedValue[A])

  /** Only the native writer calls this with a freshly admitted transition. */
  def encodeC[A](receipt: Receipt[A], codec: PayloadCodec[A], limits: WorkflowMechanicalReceiptLimits): Consequence[String] =
    WorkflowMechanicalTransitionJsonV1._encode_envelope_c(receipt, codec, schemaVersion,
      Vector("instance" -> Json.fromString(receipt.current.identity.value),
        "previousRevision" -> Json.fromLong(receipt.current.revision.value),
        "nextRevision" -> Json.fromLong(receipt.next.revision.value)), limits)

  def decodeC[A](json: Json, codec: PayloadCodec[A]): Consequence[Stored[A]] = for {
    fields <- WorkflowMechanicalTransitionJsonV1._envelope_c(json, schemaVersion,
      Set("instance", "previousRevision", "nextRevision"), codec)
    (root, reference, component, operation, payload) = fields
    identity <- _string(root, "instance").fold(Consequence.stateConflict(_), Consequence.success)
    previous = root("previousRevision").asNumber.flatMap(_.toLong)
    next = root("nextRevision").asNumber.flatMap(_.toLong)
    adjacent <- (previous, next) match {
      case (Some(a), Some(b)) if a > 0L && a < Long.MaxValue && b == a + 1L =>
        Consequence.success(InstanceRevision(a) -> InstanceRevision(b))
      case _ => Consequence.stateConflict("Invalid mechanical receipt revision pair")
    }
  } yield Stored(reference, component, operation, InstanceIdentity(identity), adjacent._1, adjacent._2, payload)
}
