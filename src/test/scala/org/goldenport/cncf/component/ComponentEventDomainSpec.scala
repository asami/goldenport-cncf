package org.goldenport.cncf.component

import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.entity.{EntityRevisionBinding, EntityRevisionRepresentation}
import org.simplemodeling.model.datatype.EntityCollectionId
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class ComponentEventDomainSpec extends AnyWordSpec with Matchers {
  private def collection(name: String) = DataStore.CollectionId.EntityStore(EntityCollectionId("test", "domain", name))
  private val owner = ComponentInstanceId("test.example.Domain", "one")
  private val embedded = EntityRevisionBinding(EntityRevisionRepresentation.Embedded)
  private val detached = EntityRevisionBinding(EntityRevisionRepresentation.Detached)
  private val root = collection("root")
  private val cursor = collection("cursor")
  private val event = collection("event")
  private val index = collection("index")
  private val receipt = collection("receipt")
  private def create(roots: Vector[ComponentEventDomain.Root] = Vector(ComponentEventDomain.Root(root, embedded)),
    cursorCollection: DataStore.CollectionId = cursor, epoch: String = "epoch") =
    ComponentEventDomain.createC(owner, "application", epoch, roots, cursorCollection, event, index, receipt)

  "A component event domain declaration" should {
    "admit only the exact instance and resolved embedded roots" in {
      val domain = create().toOption.get
      domain.admitC(owner, Map(root -> embedded)).toOption shouldBe Some(())
      domain.admitC(ComponentInstanceId("test.example.Domain", "two"), Map(root -> embedded)).toOption shouldBe None
      domain.admitC(owner, Map(root -> detached)).toOption shouldBe None
      domain.admitC(owner, Map.empty).toOption shouldBe None
      domain.admitC(owner, Map(root -> embedded, collection("other") -> embedded)).toOption shouldBe None
    }
    "reject detached roots, duplicate physical collections and missing epochs" in {
      create(roots = Vector(ComponentEventDomain.Root(root, detached))).toOption shouldBe None
      create(cursorCollection = root).toOption shouldBe None
      create(roots = Vector.empty).toOption shouldBe None
      create(epoch = "").toOption shouldBe None
      val alias = DataStore.CollectionId.EntityStore(EntityCollectionId("other", "domain", "root"))
      create(cursorCollection = alias).toOption shouldBe None
    }
  }
}
