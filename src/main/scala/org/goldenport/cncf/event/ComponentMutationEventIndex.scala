package org.goldenport.cncf.event

import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.datastore.{ComponentManagedMutation, DataStore, EntityVersionedSideEffect}
import org.goldenport.record.Record

/** Commit correlation for an Aggregate event within its owner's domain. */
private[cncf] object ComponentMutationEventIndex {
  private val Schema = "cncf.component-aggregate-event-index.v1"

  def createC(
    collection: DataStore.CollectionId,
    event: EventRecord,
    storedEnvelope: String
  ): Consequence[EntityVersionedSideEffect.Create] =
    EventDeliveryIndexRecordV1.safely {
      require(collection != null && event != null && storedEnvelope != null &&
        event.persistent && event.lane == EventLane.Transactional && event.sequence > 0 &&
        event._delivery_lookup_key.isEmpty)
      val fields = event.attributes
      val correlation = EventHistoryCorrelation(fields(EventHistoryCorrelation.namespaceAttribute),
        fields(EventHistoryCorrelation.keyAttribute))
      require(correlation.validateC.toOption.nonEmpty &&
        fields(ComponentManagedMutation.RootIdAttribute) == correlation.key &&
        EventHistoryCorrelation.validText(event.name, 128))
      val revision = fields(ComponentManagedMutation.RevisionAttribute)
      require(revision.toLongOption.exists(n => n > 0 && n.toString == revision))
      val key = Json.arr(Json.fromString(correlation.namespace), Json.fromString(correlation.key),
        Json.fromString(revision), Json.fromString(event.name)).noSpaces
      val id = DataStore.StringEntryId("component-event-v1-" + EventDeliveryIndexRecordV1.digest(key))
      EntityVersionedSideEffect.Create(collection, id, Record.dataAuto(
        "index_schema" -> Schema,
        "lookup_key" -> key,
        "event_reference" -> EventDeliveryIndexRecordV1.reference(event.id),
        "sequence" -> event.sequence.toString,
        "event_body_digest" -> EventDeliveryIndexRecordV1.digest(storedEnvelope)
      ))
    }
}
