package org.goldenport.cncf.entity

import org.goldenport.Consequence
import org.goldenport.cncf.directive.{Query, SearchResult}
import org.goldenport.cncf.display.DisplayProjectionV2Admission
import org.goldenport.cncf.validation.annotation.ValidationSpecification
import org.goldenport.record.Record
import org.simplemodeling.model.datatype.EntityId
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

@ValidationSpecification(declaration = classOf[DisplayProjectionV2Admission])
final class EntityQuerySnapshotsSpec extends AnyWordSpec with Matchers {
  private final case class Row(id: EntityId, record: Record)
  private val _id = EntityId.parse("single-global-entity-ec1_6_textus_8_artscene_8_facility-0-stable").toOption.get

  private given EntityPersistent[Row] with {
    def id(row: Row): EntityId = row.id
    def toRecord(row: Row): Record = row.record
    def fromRecord(record: Record): Consequence[Row] = Consequence.success(Row(_id, record))
  }

  private def _result(records: Record*): SearchResult[Row] =
    SearchResult(Query.fromRecord(Record.empty), records.toVector.map(Row(_id, _)))

  "Embedded query snapshots" should {
    "pair each selected entity with the revision and values from that selection" in {
      val selected = _result(Record.dataAuto("revision" -> 4L, "quantity" -> 2),
        Record.dataAuto("revision" -> 9L, "quantity" -> 1))
      val snapshots = EntityQuerySnapshots.embeddedC(selected).TAKE
      snapshots.map(_.entity) shouldBe selected.data
      snapshots.map(_.revision.value) shouldBe Vector(4L, 9L)
      EntityQuerySnapshots.embeddedC(_result()).TAKE shouldBe empty
    }

    "reject absent, detached and invalid revisions without returning a partial list" in {
      val valid = Record.dataAuto("revision" -> 4L)
      val invalid = Vector(Record.empty, Record.dataAuto("cncf_revision" -> 5L),
        Record.dataAuto("revision" -> 5L, "cncf_revision" -> 5L),
        Record.dataAuto("revision" -> 0L), Record.dataAuto("revision" -> "5.5"))
      invalid.foreach { record =>
        EntityQuerySnapshots.embeddedC(_result(valid, record)).isSuccess shouldBe false
      }
    }
  }
}
