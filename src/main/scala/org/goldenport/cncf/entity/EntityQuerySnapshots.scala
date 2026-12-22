package org.goldenport.cncf.entity

import org.goldenport.Consequence
import org.goldenport.cncf.directive.SearchResult

/** Pairs an authorized search result with the revision already carried by each returned Entity. */
object EntityQuerySnapshots {
  def embeddedC[A](rows: SearchResult[A])(using persistent: EntityPersistent[A]): Consequence[Vector[EntitySnapshot[A]]] = {
    val binding = EntityRevisionBinding(EntityRevisionRepresentation.Embedded)
    rows.data.foldLeft(Consequence.success(Vector.empty[EntitySnapshot[A]])) { (previous, entity) =>
      previous.flatMap { snapshots =>
        binding.revision(persistent.toRecord(entity)).map { revision =>
          snapshots :+ EntitySnapshot(entity, revision)
        }
      }
    }
  }
}
