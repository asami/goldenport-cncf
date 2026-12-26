package org.goldenport.cncf.dsl

import scala.collection.mutable.ListBuffer
import org.goldenport.Consequence
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.protocol.spec as spec
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class OperationDslSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  "Operation DSL registration" should {
    "register explicit and default domains through either entry point" in {
      Given("a DSL component that supplies a default domain and records registrations")
      val fixture = new RecordingDsl

      When("the component defines operations through both overloads of each entry point")
      fixture.defineOperations()

      Then("every operation is registered once with the requested service and domain")
      fixture.registrations shouldBe Vector(
        ("explicit", "service", "current-explicit"),
        ("default-domain", "service", "current-default"),
        ("explicit", "service", "legacy-explicit"),
        ("default-domain", "service", "legacy-default")
      )
    }
  }

  "Operation DSL hooks" should {
    "use the configured domain and registration hook for both entry points" in {
      Given("a DSL component implementing the canonical hooks")
      val fixture = new CanonicalDsl

      When("the component defines one operation through each name")
      fixture.defineOperations()

      Then("both calls reach the canonical hook with the configured domain")
      fixture.registrations shouldBe Vector(
        ("configured", "service", "current"),
        ("configured", "service", "legacy")
      )
    }
  }

  private final class CanonicalDsl extends OperationDsl {
    private val _registrations = ListBuffer.empty[(String, String, String)]

    override protected def dsl_Domain: String = "configured"

    override protected def register_Operation(
      domain: String,
      service: String,
      op: spec.OperationDefinition
    ): Unit = {
      _registrations += ((domain, service, op.name))
    }

    def registrations: Vector[(String, String, String)] = _registrations.toVector

    def defineOperations(): Unit = {
      define_operation("service", "current")(_ => Consequence.success(OperationResponse.void))
      operation("service", "legacy")(_ => Consequence.success(OperationResponse.void))
      ()
    }
  }

  private final class RecordingDsl extends OperationDsl {
    private val _registrations = ListBuffer.empty[(String, String, String)]

    override protected def dslDomain: String = "default-domain"

    override protected def register_operation(
      domain: String,
      service: String,
      op: spec.OperationDefinition
    ): Unit = {
      _registrations += ((domain, service, op.name))
    }

    def registrations: Vector[(String, String, String)] = _registrations.toVector

    def defineOperations(): Unit = {
      define_operation("explicit", "service", "current-explicit")(_ => Consequence.success(OperationResponse.void))
      define_operation("service", "current-default")(_ => Consequence.success(OperationResponse.void))
      operation("explicit", "service", "legacy-explicit")(_ => Consequence.success(OperationResponse.void))
      operation("service", "legacy-default")(_ => Consequence.success(OperationResponse.void))
      ()
    }
  }
}
