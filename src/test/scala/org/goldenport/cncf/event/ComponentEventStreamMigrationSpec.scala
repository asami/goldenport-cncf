package org.goldenport.cncf.event

import java.time.Instant
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.validation.ValidationDeclarationProvider
import org.goldenport.cncf.validation.annotation.ValidationSpecification
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class ComponentEventStreamMigrationAdmission extends ValidationDeclarationProvider {
  import org.goldenport.cncf.validation.ValidationMetadataV1.*
  def declaration: Declaration = Declaration(
    purposes = Some(Set(Purpose.ADMISSION, Purpose.FOCUSED, Purpose.FULL)),
    features = Set(FeatureReference("component:goldenport-cncf", "component-event-stream-migration")),
    durationClass = Some(DurationClass.NORMAL)
  )
}

@ValidationSpecification(declaration = classOf[ComponentEventStreamMigrationAdmission])
final class ComponentEventStreamMigrationSpec extends AnyWordSpec with Matchers {
  import ComponentEventStreamMigration.*

  private val _time = Instant.parse("2026-12-22T00:00:00Z")
  private val _sales = Target(ComponentId("org.example.Sales"), "sales-v2")
  private val _orders = Target(ComponentId("org.example.Orders"), "orders-v2")

  private def _event(name: String, sequence: Long): EventRecord =
    EventRecord(EventId("test", "migration", Some(_time), Some(name)), "fact", "fact",
      Map("value" -> name), Map.empty, _time, true, EventRecord.Status.Stored, EventLane.Transactional, sequence)

  private def _legacy(events: EventRecord*): Legacy = {
    val rows = events.toVector.map { event =>
      DataStore.StringEntryId(event.id.value) ->
        EventHistoryCorrelation.storedRowC(EventRecordJsonV2.encodeStorage(event)).TAKE
    }
    Legacy("shared-v1", EventCursorRecordV1.createC(8L, 10L).TAKE, rows, Vector.empty)
  }

  "Component EventStore migration planning" should {
    "partition the complete inventory in legacy order and retain the old positions" in {
      val first = _event("first", 4L)
      val second = _event("second", 7L)
      val third = _event("third", 9L)
      val source = _legacy(third, first, second)
      val attribution = Map(first.id -> _sales.owner, second.id -> _orders.owner, third.id -> _sales.owner)
      val result = planC(source, Vector(_sales, _orders), attribution).TAKE

      result.map(_.target) shouldBe Vector(_sales, _orders)
      result.head.positions shouldBe Vector(Position(first.id, 4L, 1L), Position(third.id, 9L, 2L))
      result.last.positions shouldBe Vector(Position(second.id, 7L, 1L))
      result.map(_.cursor.lastSequence) shouldBe Vector(2L, 1L)
      result.head.eventRows.map(row => EventHistoryCorrelation.admitStoredRowC(row._2).TAKE.sequence) shouldBe
        Vector(1L, 2L)
      source.events.map(row => EventHistoryCorrelation.admitStoredRowC(row._2).TAKE.sequence) shouldBe
        Vector(9L, 4L, 7L)
    }

    "reject unattributed events, physical identity mismatches, and reused legacy epochs" in {
      val first = _event("first", 4L)
      val source = _legacy(first)
      val attribution = Map(first.id -> _sales.owner)
      planC(source, Vector(_sales), Map.empty).isSuccess shouldBe false
      val crossed = source.copy(events = source.events.map { case (_, record) =>
        DataStore.StringEntryId("another-entry") -> record
      })
      planC(crossed, Vector(_sales), attribution).isSuccess shouldBe false
      planC(source, Vector(_sales.copy(epoch = source.epoch)), attribution).isSuccess shouldBe false
    }

    "reject a rollback observation once a target cursor advances or its epoch changes" in {
      val first = _event("first", 4L)
      val partitions = planC(_legacy(first), Vector(_sales), Map(first.id -> _sales.owner)).TAKE
      val cursor = partitions.head.cursor
      validateRollbackObservationC(partitions, Vector(_sales -> cursor)).isSuccess shouldBe true
      val advanced = cursor.proposeC(1).TAKE.get.next
      validateRollbackObservationC(partitions, Vector(_sales -> advanced)).isSuccess shouldBe false
      validateRollbackObservationC(partitions, Vector(_sales.copy(epoch = "sales-v3") -> cursor)).isSuccess shouldBe false
    }
  }
}
