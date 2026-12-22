package org.goldenport.cncf.event

import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.record.Record

/** Prepares Component stream copies from one fenced legacy inventory. The
  * persistence owner supplies attribution and performs the durable cutover.
  */
private[cncf] object ComponentEventStreamMigration {
  final case class Legacy(
    epoch: String,
    cursor: EventCursorRecordV1,
    events: Vector[(DataStore.EntryId, Record)],
    indexes: Vector[(DataStore.EntryId, Record)]
  )

  final case class Target(owner: ComponentId, epoch: String)
  final case class Position(eventId: EventId, legacySequence: Long, sequence: Long)

  final case class Partition(
    target: Target,
    cursor: EventCursorRecordV1,
    positions: Vector[Position],
    eventRows: Vector[(DataStore.EntryId, Record)],
    indexRows: Vector[(DataStore.EntryId, Record)]
  )

  private val _index_schema_collection = DataStore.CollectionId("event_migration_index")

  def planC(legacy: Legacy, targets: Vector[Target],
    ownership: Map[EventId, ComponentId]): Consequence[Vector[Partition]] = for {
    _ <- _require(legacy != null && legacy.cursor != null && legacy.events != null && legacy.indexes != null &&
      !legacy.events.contains(null) && EventHistoryCorrelation.validText(legacy.epoch, 128),
      "Legacy stream inventory is incomplete")
    _ <- _require(targets != null && targets.nonEmpty && targets.forall(target =>
      target != null && target.owner != null && EventHistoryCorrelation.validText(target.epoch, 128) &&
        target.epoch != legacy.epoch) && targets.map(_.owner).distinct.size == targets.size,
      "Migration requires unique owners and a fresh epoch for each target")
    rows <- _traverse(legacy.events) { case (entry, row) =>
      for {
        event <- EventHistoryCorrelation.admitStoredRowC(row)
        _ <- _require(entry != null && entry.print == event.id.value, "Legacy event identity differs from its stored row")
      } yield event
    }
    bytes = legacy.events.flatMap(_._2.getString("event_json"))
    _ <- _require(bytes.size == rows.size, "Legacy event inventory is incomplete")
    _ <- ManagedEventDuplicateClassifier.classifyC(Vector.empty, legacy.cursor, bytes, legacy.indexes)
    _ <- _require(ownership != null && ownership.keySet == rows.map(_.id).toSet &&
      ownership.values.forall(owner => targets.exists(_.owner == owner)),
      "Legacy inventory does not establish one admitted owner for each event")
    partitions <- _traverse(targets) { target =>
      _partition_c(target, rows.filter(event => ownership(event.id) == target.owner).sortBy(_.sequence))
    }
  } yield partitions

  /** Rollback can be considered only while every activated domain still
    * matches its initial epoch and cursor. The owner must hold the writer
    * fence and verify the preserved legacy source before switching back.
    */
  def validateRollbackObservationC(partitions: Vector[Partition],
    active: Vector[(Target, EventCursorRecordV1)]): Consequence[Unit] =
    _require(partitions != null && active != null && partitions.nonEmpty &&
      !partitions.contains(null) && !active.contains(null) && active.size == partitions.size && partitions.forall(partition =>
        active.count { case (target, cursor) =>
          target == partition.target && cursor != null &&
            cursor.revision == partition.cursor.revision && cursor.lastSequence == partition.cursor.lastSequence
        } == 1), "The active stream inventory no longer permits rollback to the legacy stream")

  private def _partition_c(target: Target, rows: Vector[EventRecord]): Consequence[Partition] = for {
    copied <- _traverse(rows.zipWithIndex) { case (event, index) =>
      val sequence = index.toLong + 1L
      val resequenced = event.copy(sequence = sequence)
      resequenced._delivery_lookup_key = event._delivery_lookup_key
      val entry = DataStore.StringEntryId(event.id.value)
      for {
        bytes <- Consequence(EventRecordJsonV2.encodeStorage(resequenced))
        record <- EventHistoryCorrelation.storedRowC(bytes)
        lookup <- EventDeliveryIndexRecordV1.prepareCreateC(_index_schema_collection, resequenced)
      } yield (Position(event.id, event.sequence, sequence), (entry: DataStore.EntryId) -> record,
        lookup.map(effect => effect.entryId -> effect.record))
    }
    cursor <- EventCursorRecordV1.createC(EventCursorRecordV1.initial.revision, copied.size.toLong)
  } yield Partition(target, cursor, copied.map(_._1), copied.map(_._2), copied.flatMap(_._3))

  private def _require(valid: Boolean, reason: String): Consequence[Unit] =
    if (valid) Consequence.unit else Consequence.stateConflict(reason)

  private def _traverse[A, B](values: Vector[A])(f: A => Consequence[B]): Consequence[Vector[B]] =
    values.foldLeft(Consequence.success(Vector.empty[B])) { (result, value) =>
      result.flatMap(items => f(value).map(items :+ _))
    }
}
