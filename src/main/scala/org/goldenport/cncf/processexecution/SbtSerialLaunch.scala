package org.goldenport.cncf.processexecution

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import io.circe.Json
import io.circe.jawn.JawnParser
import org.goldenport.Consequence
import scala.util.Using
import scala.util.control.NonFatal

/*
 * @since   Dec. 15, 2026
 * @version Dec. 15, 2026
 */
private[processexecution] final class SbtSerialLaunch private (
  wrapper: Path,
  request: Path,
  result: Path,
  delegationid: String
) {
  def command(arguments: Vector[String]): Vector[String] =
    Vector(wrapper.toString, "--cncf-runtime-request", request.toString, "--") ++ arguments

  def observedTermination(actual: ProcessExecutionTermination): ProcessExecutionTermination =
    actual match {
      case ProcessExecutionTermination.Exited(exit) =>
        _result(exit).getOrElse(ProcessExecutionTermination.TerminationUnconfirmed)
      case _ => actual
    }

  private def _result(exit: Int): Option[ProcessExecutionTermination] = try {
    if (!Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS)) None
    else {
      val max = 4096
      val bytes = Using.resource(Files.newInputStream(result, LinkOption.NOFOLLOW_LINKS))(_.readNBytes(max + 1))
      if (bytes.length > max) None
      else for {
        json <- SbtSerialLaunch._parser.parse(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString).toOption
        cursor = json.hcursor
        fields <- cursor.keys if fields.toSet == SbtSerialLaunch._result_fields
        schema <- cursor.get[String]("schema").toOption if schema == "cncf.sbt.runtime-launch-result.v1"
        id <- cursor.get[String]("delegation_id").toOption if id == delegationid
        code <- cursor.get[Int]("wrapper_exit").toOption if code == exit
        state <- cursor.get[String]("process").toOption
        child <- cursor.get[Option[Int]]("sbt_exit").toOption
        termination <- (state, child) match {
          case ("terminated", Some(value)) if value == exit => Some(ProcessExecutionTermination.Exited(value))
          case ("not-started", None) if exit != 0 => Some(ProcessExecutionTermination.NotStarted)
          case _ => None
        }
      } yield termination
    }
  } catch {
    case NonFatal(_) => None
  }
}

private[processexecution] object SbtSerialLaunch {
  private val _parser = JawnParser(allowDuplicateKeys = false)
  private val _result_fields = Set("schema", "delegation_id", "wrapper_exit", "process", "sbt_exit")

  def prepareC(
    wrapper: Path,
    executable: String,
    workspace: Path,
    workarea: ProcessExecutionWorkArea
  ): Consequence[SbtSerialLaunch] = workarea.sbtSerialControlRootC.flatMap { root =>
    try {
      val delegationid = s"cncf-native-${UUID.randomUUID()}"
      val request = Files.createTempFile(root, "sbt-runtime-", ".json",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
      val result = request.resolveSibling(request.getFileName.toString + ".result.json")
      val document = Json.obj(
        "schema" -> Json.fromString("cncf.sbt.runtime-launch.v1"),
        "delegation_id" -> Json.fromString(delegationid),
        "sbt_executable" -> Json.fromString(executable),
        "workspace" -> Json.fromString(workspace.toString)
      )
      Files.writeString(request, document.noSpaces, UTF_8)
      Consequence.success(new SbtSerialLaunch(wrapper, request, result, delegationid))
    } catch {
      case NonFatal(_) => Consequence.serviceUnavailable("SBT serial wrapper request could not be prepared")
    }
  }
}
