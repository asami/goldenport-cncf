package org.goldenport.cncf.datastore

import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class ComponentMutationArgumentsAdmission extends org.goldenport.cncf.validation.ValidationDeclarationProvider {
  import org.goldenport.cncf.validation.ValidationMetadataV1.*
  def declaration: Declaration = Declaration(
    purposes = Some(Set(Purpose.ADMISSION, Purpose.FOCUSED, Purpose.FULL)),
    features = Set(FeatureReference("component:goldenport-cncf", "component-mutation-arguments")),
    durationClass = Some(DurationClass.NORMAL)
  )
}

@org.goldenport.cncf.validation.annotation.ValidationSpecification(declaration = classOf[ComponentMutationArgumentsAdmission])
final class ComponentMutationArgumentsSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import ComponentMutationArguments._

  "Canonical command arguments" should {
    "ignore object field order while preserving types, names and sequence order" in {
      Given("equivalent command objects and distinct typed values")
      def encode(v: Value) = canonicalC(v).toOption.get
      val first = ObjectValue(Vector("a" -> Integer(1), "b" -> Sequence(Vector(Text("x"), Bool(true)))))
      val reordered = ObjectValue(Vector("b" -> Sequence(Vector(Text("x"), Bool(true))), "a" -> Integer(1)))
      When("canonical encoding is requested")
      val canonical = encode(first)
      Then("object order is immaterial but types and sequence order remain significant")
      canonical shouldBe encode(reordered)
      encode(first) should not be encode(ObjectValue(Vector("a" -> Text("1"), "b" -> Sequence(Vector(Text("x"), Bool(true))))))
      encode(first) should not be encode(ObjectValue(Vector("a" -> Integer(1), "b" -> Sequence(Vector(Bool(true), Text("x"))))))
      encode(ObjectValue(Vector("ab" -> Text("c")))) should not be encode(ObjectValue(Vector("a" -> Text("bc"))))
    }
    "bind the authenticated subject and typed arguments into distinct request facts" in {
      Given("an authenticated subject and typed arguments")
      def facts(subject: String, value: Value) =
        ComponentMutationRequestFacts.fromArgumentsC(subject, value).toOption.get
      When("request facts are constructed")
      val first = facts("alice", Integer(1))
      Then("subject and argument differences remain distinguishable")
      first shouldBe facts("alice", Integer(1))
      facts("alice", Integer(1)) should not be facts("bob", Integer(1))
      facts("alice", Integer(1)) should not be facts("alice", Integer(2))
      ComponentMutationRequestFacts.fromArgumentsC("", Integer(1)).toOption shouldBe None
    }
    "reject ambiguous, malformed and oversized values" in {
      Given("ambiguous and malformed input")
      When("it is encoded")
      Then("it is rejected")
      canonicalC(ObjectValue(Vector("a" -> Integer(1), "a" -> Integer(2)))).toOption shouldBe None
      canonicalC(Text("\ud800")).toOption shouldBe None
      canonicalC(Sequence(Vector(null))).toOption shouldBe None
      canonicalC(Text("x" * (1024 * 1024 + 1))).toOption shouldBe None
      val deep = (1 to 34).foldLeft[Value](NullValue)((v, _) => Sequence(Vector(v)))
      canonicalC(deep).toOption shouldBe None
    }
  }
}
