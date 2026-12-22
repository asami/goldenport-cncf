package org.goldenport.cncf.datastore

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class ComponentMutationIdentitySpec extends AnyWordSpec with Matchers {
  "An optimistic component mutation identity" should {
    "distinguish owner, domain, epoch, entity, operation and revision" in {
      def identity(owner: String = "owner", domain: String = "domain", epoch: String = "epoch",
        entity: String = "entity", operation: String = "update", revision: Long = 1L) =
        ComponentMutationIdentity.createC(owner, domain, epoch, entity, operation, revision, "request-1").toOption.get
      val first = identity()
      Vector(identity(owner = "other"), identity(domain = "other"), identity(epoch = "other"),
        identity(entity = "other"), identity(operation = "other"), identity(revision = 2L))
        .foreach(_ should not be first)
      identity() shouldBe first
      ComponentMutationIdentity.createC("owner", "domain", "epoch", "entity", "update", 0L, "request-1").toOption shouldBe None
      ComponentMutationIdentity.createC(" owner", "domain", "epoch", "entity", "update", 1L, "request-1").toOption shouldBe None
    }
    "distinguish the subject and pre-complement canonical patch" in {
      def facts(subject: String, patch: String) =
        ComponentMutationRequestFacts.createC(subject, patch.getBytes("UTF-8").toVector).toOption.get
      facts("alice", "patch") shouldBe facts("alice", "patch")
      facts("bob", "patch") should not be facts("alice", "patch")
      facts("alice", "other") should not be facts("alice", "patch")
      ComponentMutationRequestFacts.createC("", Vector[Byte](1)).toOption shouldBe None
      ComponentMutationRequestFacts.createC("alice", Vector.empty).toOption shouldBe None
    }
  }
}
