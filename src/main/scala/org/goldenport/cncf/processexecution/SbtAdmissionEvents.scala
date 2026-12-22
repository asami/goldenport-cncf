package org.goldenport.cncf.processexecution

import java.io.{ByteArrayInputStream, DataInputStream}
import java.nio.file.{Files, LinkOption, Path}
import java.util.UUID
import scala.util.Using
import scala.util.control.NonFatal
import org.goldenport.Consequence

/** Bytes collected by the runtime from the private output of one admitted SBT invocation. */
final case class SbtAdmissionEventCapture(invocation: String, payload: Vector[Byte]) {
  def valid: Boolean = invocation != null && invocation.matches("cncf-admission-[0-9a-f-]{36}\\.bin") &&
    payload != null && payload.size <= SbtAdmissionEventCapture.maximumBytes
}

object SbtAdmissionEventCapture {
  val maximumBytes = 512 * 1024
  val producerPath = "project/AdmissionEventReport.scala"
}

private[cncf] object SbtAdmissionEvents {
  private val _maximum_rows = 4096

  def prepareC(execution: ResolvedProcessExecution, area: ProcessExecutionWorkArea, admission: Boolean):
      Consequence[(ResolvedProcessExecution, ProcessExecutionResult => ProcessExecutionResult)] = {
    val metadata = execution.definition._sbt_metadata
    if (!admission || metadata.isEmpty) Consequence.success(execution -> ((r: ProcessExecutionResult) => r))
    else metadata.get.binding.workingDirectoryC.flatMap { root =>
      if (!Files.isRegularFile(root.resolve(SbtAdmissionEventCapture.producerPath), LinkOption.NOFOLLOW_LINKS))
        Consequence.success(execution -> ((r: ProcessExecutionResult) => r))
      else {
        val invocation = "cncf-admission-" + UUID.randomUUID().toString + ".bin"
        val output = area.root.resolve(invocation)
        val definition = execution.definition
        val args = Vector("-Dcncf.sbt.admission.events=" + output.toString) ++ definition.fixedArguments
        ProcessProgramDefinition.fromSbtRuntimeC(definition.capability, definition.safeProgramIdentity,
          definition._executable_location, args, definition.maximumLimits, definition._environment.values,
          metadata.get).map { program =>
          execution.copy(definition = program) -> ((result: ProcessExecutionResult) =>
            result.copy(admissionEvents = Some(SbtAdmissionEventCapture(invocation, _collect(output)))))
        }
      }
    }
  }

  private def _collect(path: Path): Vector[Byte] = try {
    val limit = SbtAdmissionEventCapture.maximumBytes
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Vector.empty
    else Using.resource(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { stream =>
      val bytes = stream.readNBytes(limit + 1)
      if (bytes.length <= limit) bytes.toVector else Vector.empty
    }
  } catch {
    case NonFatal(_) => Vector.empty
  }

  def assess(process: ProcessExecutionResult, capture: SbtAdmissionEventCapture): SbtAdmissionTestReport = {
    import SbtTestSelectionFailure.*
    def _rejected_(reason: SbtTestSelectionFailure) = SbtAdmissionTestReport(Vector.empty, Some(reason))

    process.termination match {
      case ProcessExecutionTermination.Exited(code) if code != 0 => _rejected_(FailedTests)
      case ProcessExecutionTermination.Exited(0) if capture.valid => try {
        Using.resource(new DataInputStream(new ByteArrayInputStream(capture.payload.toArray))) { stream =>
          require(stream.readUTF() == "cncf.sbt.admission.events.v2" && stream.readUTF() == capture.invocation)
          def _count_(): Int = {
            val count = stream.readInt()
            require(count >= 0 && count <= _maximum_rows)
            count
          }
          def _identity_(): (String, String) = {
            val suite = stream.readUTF()
            val test = stream.readUTF()
            require(suite.nonEmpty && test.nonEmpty)
            suite -> test
          }
          val selected = Vector.fill(_count_())(_identity_())
          val events = Vector.fill(_count_())(_identity_() -> stream.readUTF())
          val complete = stream.readUnsignedByte() == 1
          require(stream.read() == -1 && complete)
          val observed = events.map(_._1)
          if (selected.isEmpty) _rejected_(ZeroTests)
          else if (selected.distinct != selected || observed.distinct != observed || observed.toSet != selected.toSet)
            _rejected_(InventoryMismatch)
          else if (!events.forall(_._2 == "Success")) SbtAdmissionTestReport(selected, Some(FailedTests))
          else SbtAdmissionTestReport(selected, None)
        }
      } catch {
        case NonFatal(_) => _rejected_(InvalidReport)
      }
      case _ => _rejected_(InvalidReport)
    }
  }
}
