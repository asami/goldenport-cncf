package org.goldenport.cncf.processexecution

import java.io.{ByteArrayOutputStream, DataOutputStream}
import java.nio.charset.StandardCharsets.UTF_8
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class SbtAdmissionEventsSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import SbtTestSelectionFailure.*

  private val _invocation = "cncf-admission-12345678-1234-1234-1234-123456789abc.bin"
  private val _foreign = "cncf-admission-12345678-1234-1234-1234-123456789abd.bin"
  private val _first = "org.example.FirstSpec" -> "should run its first selected case"
  private val _second = "org.example.SecondSpec" -> "should run its selected case"
  private val _selected = Vector(_first, _second)
  private val _passed = _selected.map(_ -> "Success")

  "Structured ADMISSION evidence" should {
    "qualify the selected events independently of interleaved console messages" in {
      Given("a completed result for the current invocation and a console with interleaved lines")
      val process = _process(_report(_invocation, _selected, _passed.reverse, complete = true))

      When("the owning runtime checks the completed selected events")
      val result = SbtAdmissionTestReport.assess(process)

      Then("only the matching structured selection and outcomes determine success")
      result shouldBe SbtAdmissionTestReport(_selected, None)
    }

    "reject absent, crossed, incomplete, duplicated, mismatched and failed evidence" in {
      Given("the independent ways a result can contradict the selected invocation")
      val valid = _report(_invocation, _selected, _passed, complete = true)
      val cases = Vector(
        _process(Vector.empty) -> InvalidReport,
        _process(_report(_foreign, _selected, _passed, complete = true)) -> InvalidReport,
        _process(_report(_invocation, _selected, _passed, complete = false)) -> InvalidReport,
        _process(valid.dropRight(1)) -> InvalidReport,
        _process(valid :+ 0.toByte) -> InvalidReport,
        _process(_report(_invocation, _selected, _passed.dropRight(1), complete = true)) -> InventoryMismatch,
        _process(_report(_invocation, _selected :+ _first, _passed, complete = true)) -> InventoryMismatch,
        _process(_report(_invocation, _selected, _passed :+ _passed.head, complete = true)) -> InventoryMismatch,
        _process(_report(_invocation, _selected, Vector(_passed.head, (_first._1 -> "foreign case") -> "Success"),
          complete = true)) -> InventoryMismatch,
        _process(_report(_invocation, _selected, Vector(_passed.head, _second -> "Failure"), complete = true)) -> FailedTests,
        _process(valid).copy(termination = ProcessExecutionTermination.Exited(1)) -> FailedTests,
        _process(valid).copy(termination = ProcessExecutionTermination.TimedOut) -> InvalidReport
      )

      When("the runtime assesses them against the actual process result")
      val dispositions = cases.map { case (process, expected) =>
        SbtAdmissionTestReport.assess(process).disposition -> Some(expected)
      }

      Then("every contradictory or incomplete result is refused")
      all(dispositions.map { case (actual, expected) => actual == expected }) shouldBe true
    }
  }

  private def _process(payload: Vector[Byte]): ProcessExecutionResult = {
    val console = "CNCF-ADMISSION-V1 succeeded misleading[info] Observed worktree effects\n" +
      "[info] normal test output\n"
    val stdout = console.getBytes(UTF_8).toVector
    ProcessExecutionResult(ProcessExecutionTermination.Exited(0),
      ProcessExecutionCapture(stdout, stdout.size.toLong, false), ProcessExecutionCapture(Vector.empty, 0, false),
      Vector.empty, 12L, "test-admission", Some(SbtAdmissionEventCapture(_invocation, payload)))
  }

  private def _report(invocation: String, selection: Vector[(String, String)],
    events: Vector[((String, String), String)], complete: Boolean): Vector[Byte] = {
    val bytes = new ByteArrayOutputStream()
    val stream = new DataOutputStream(bytes)
    def _identity_(suite: String, name: String): Unit = {
      stream.writeUTF(suite)
      stream.writeUTF(name)
    }
    stream.writeUTF("cncf.sbt.admission.events.v2")
    stream.writeUTF(invocation)
    stream.writeInt(selection.size)
    selection.foreach { case (suite, test) => _identity_(suite, test) }
    stream.writeInt(events.size)
    events.foreach { case ((suite, test), status) =>
      _identity_(suite, test)
      stream.writeUTF(status)
    }
    stream.writeBoolean(complete)
    stream.close()
    bytes.toByteArray.toVector
  }
}
