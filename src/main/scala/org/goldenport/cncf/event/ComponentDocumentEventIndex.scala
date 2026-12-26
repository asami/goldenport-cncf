package org.goldenport.cncf.event

import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.datastore.{DataStore, EntityVersionedSideEffect}
import org.goldenport.cncf.dataintegration.ImmutableDocument
import org.goldenport.record.Record

/** One durable index per issued document, distinct even at the same root revision. */
private[cncf] object ComponentDocumentEventIndex {
  def createC(collection: DataStore.CollectionId, event: EventRecord, envelope: String): Consequence[EntityVersionedSideEffect.Create] =
    EventDeliveryIndexRecordV1.safely {
      require(collection != null && event != null && envelope != null && event.persistent &&
        event.lane == EventLane.Transactional && event.sequence > 0 && event.name == ImmutableDocument.EventName &&
        event._delivery_lookup_key.isEmpty)
      val namespace = event.attributes(EventHistoryCorrelation.namespaceAttribute)
      val root = event.attributes(EventHistoryCorrelation.keyAttribute)
      val document = event.attributes(ImmutableDocument.DocumentIdAttribute)
      val sourceCollection = event.attributes(ImmutableDocument.SourceCollectionAttribute)
      val content = event.attributes(ImmutableDocument.ContentDigestAttribute)
      val evidence = event.attributes(ImmutableDocument.EvidenceDigestAttribute)
      require(EventHistoryCorrelation(namespace, root).validateC.toOption.nonEmpty &&
        document.nonEmpty && document.length <= 512 && sourceCollection.nonEmpty && sourceCollection.length <= 512 &&
        content.matches("[0-9a-f]{64}") && evidence.matches("[0-9a-f]{64}"))
      val key = Json.arr(Json.fromString(namespace), Json.fromString(sourceCollection), Json.fromString(root),
        Json.fromString(document), Json.fromString(content), Json.fromString(evidence)).noSpaces
      EntityVersionedSideEffect.Create(collection,
        DataStore.StringEntryId("document-event-v1-" + EventDeliveryIndexRecordV1.digest(key)),
        Record.dataAuto("index_schema" -> "cncf.component-document-event-index.v1", "lookup_key" -> key,
          "event_reference" -> EventDeliveryIndexRecordV1.reference(event.id),
          "sequence" -> event.sequence.toString, "event_body_digest" -> EventDeliveryIndexRecordV1.digest(envelope)))
    }
}
