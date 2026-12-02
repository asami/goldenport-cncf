package org.goldenport.cncf.processexecution

import java.io.{ByteArrayOutputStream, IOException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path}
import java.util.zip.{ZipFile, ZipInputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.observation.{Cause, Descriptor}

/*
 * @since Dec. 3, 2026
 * @version Dec. 3, 2026
 */
/** Identifies a confirmed configuration failure before process submission. */
object PackagedScalaToolUnavailable {
  val policy = "process.execution.packaged-scala-tool-executable"
  val reason = "not-on-path"

  def missingExecutable(conclusion: Conclusion): Option[String] = {
    val cause = conclusion.observation.cause
    val facets = cause.descriptor.facets
    if (cause.kind.contains(Cause.Kind.Capability) &&
      facets.contains(Descriptor.Facet.Policy(policy)) && facets.contains(Descriptor.Facet.Reason(reason)))
      facets.collectFirst { case Descriptor.Facet.Name(name) => name }
    else None
  }

  private[processexecution] def missingC[A](executable: String): Consequence[A] =
    Consequence.configurationInvalid(s"Packaged Scala tool executable $executable is unavailable on PATH",
      Cause.Kind.Capability, Vector(Descriptor.Facet.Policy(policy), Descriptor.Facet.Reason(reason),
        Descriptor.Facet.Name(executable)))
}

private[cncf] enum PackagedScalaExecutable {
  case Selected(path: Path)
  case NotOnPath
  case Invalid
}

private[cncf] final case class PackagedScalaToolBinding(
  capability: ProcessCapabilityId,
  program: Option[ProcessProgramDefinition],
  executables: Vector[(String, PackagedScalaExecutable)]
) {
  private[processexecution] def validateRequestC(request: ProcessExecutionRequest): Consequence[Unit] =
    if (request.arguments.nonEmpty || request.workingDirectory.nonEmpty || request.outputs.nonEmpty ||
      request.inputFiles.nonEmpty || request.resourceTrees.nonEmpty ||
      request.input.isInstanceOf[ProcessExecutionInput.WorkAreaFile])
      Consequence.argumentPolicyViolation("request", "process.execution.packaged-scala-tool",
        "fixed arguments and bounded stdin in the Process WorkArea", "unapproved")
    else {
      val invalid = executables.find { case (_, location) => location match {
        case PackagedScalaExecutable.Invalid => true
        case PackagedScalaExecutable.Selected(path) => !PackagedScalaToolPlan.executable(path)
        case PackagedScalaExecutable.NotOnPath => false
      } }
      invalid match {
        case Some((name, _)) => Consequence.configurationInvalid(s"Packaged Scala tool executable $name is invalid")
        case None => executables.collectFirst { case (name, PackagedScalaExecutable.NotOnPath) => name }
          .fold(Consequence.unit)(PackagedScalaToolUnavailable.missingC(_))
      }
    }
}

private[cncf] object PackagedScalaToolPlan {
  val owner = "org.simplemodeling.textus.SmWorkflow"

  private enum Recipe(val token: String, val capability: String, val executable: String, val resource: String) {
    case Metals extends Recipe("metals-path-v1", "sm-workflow-metals", "metals",
      "META-INF/sm-workflow/sm-workflow-metals-bridge.py")
    case Scalafix extends Recipe("scalafix-preview-path-v1", "sm-workflow-scalafix-preview", "scalafix",
      "META-INF/sm-workflow-runtime/sm-workflow-scala-tool-bridge.py")
  }

  private val _bridge_maximum_bytes = 64 * 1024
  private val _jar_maximum_bytes = 256L * 1024 * 1024
  private val _limits = ProcessExecutionLimits(
    launchTimeoutMillis = Some(5000L), executionTimeoutMillis = Some(70000L),
    terminationGraceMillis = Some(1000L), stdinBytes = Some(1048576L), stdoutBytes = Some(1048576L),
    stderrBytes = Some(65536L), argumentCount = Some(16L), argumentBytes = Some(_bridge_maximum_bytes.toLong + 4096),
    artifactCount = Some(1L), artifactBytes = Some(1L), workAreaBytes = Some(4194304L))

  def prepareC(archive: Path, tokens: Vector[String], excluded: Set[String], path: String)
      : Consequence[Vector[PackagedScalaToolBinding]] = {
    val identifiers = Recipe.values.map(_.token).toSet
    if (tokens.distinct != tokens || !tokens.forall(identifiers.contains))
      Consequence.configurationInvalid("Packaged Scala tools require distinct versioned recipe identifiers")
    else {
      val recipes = tokens.flatMap(token => Recipe.values.find(_.token == token)).filterNot(r => excluded(r.capability))
      val directories = path.split(java.io.File.pathSeparator).toVector
        .filter(text => text.nonEmpty && !text.exists(_.isControl))
        .flatMap(text => scala.util.Try(Path.of(text)).toOption.filter(_.isAbsolute))
      val python = _on_path("python3", directories)
      val selected = recipes.map(recipe => recipe -> _on_path(recipe.executable, directories))
      val required = recipes.map(_.resource).toSet
      for {
        scripts <- if (required.isEmpty) Consequence.success(Map.empty[String, String]) else _scripts_c(archive, required)
        bindings <- selected.foldLeft(Consequence.success(Vector.empty[PackagedScalaToolBinding])) {
          (prior, entry) => for {
            values <- prior
            binding <- _binding_c(entry._1, python, entry._2, scripts, directories)
          } yield values :+ binding
        }
      } yield bindings
    }
  }

  private def _binding_c(recipe: Recipe, python: PackagedScalaExecutable, tool: PackagedScalaExecutable, scripts: Map[String, String],
    directories: Vector[Path]): Consequence[PackagedScalaToolBinding] = for {
    capability <- ProcessCapabilityId.parseC(recipe.capability)
    program <- (python, tool) match {
      case (PackagedScalaExecutable.Selected(interpreter), PackagedScalaExecutable.Selected(executable)) =>
        // -I isolates the interpreter. The source bytes are selected from exactly
        // the owning CAR and are always part of the fixed launch prefix.
        val prefix = Vector("-I", "-B", "-c", scripts(recipe.resource)) ++
          (if (recipe == Recipe.Scalafix) Vector("--tool", "scalafix", "--scalafix-executable", executable.toString)
            else Vector.empty)
        val path = Map("PATH" -> directories.mkString(java.io.File.pathSeparator))
        val environment = if (recipe == Recipe.Metals) path.updated("SM_WORKFLOW_METALS_SERVER", executable.toString) else path
        ProcessProgramDefinition.fromRuntimeC(capability, s"packaged-${recipe.capability}", interpreter.toString,
          prefix, ProcessArgumentPolicy(prefix, admission = ProcessArgumentAdmission.Template,
            permittedArgumentTemplates = Set(ProcessArgumentTemplate(Vector.empty))),
          _limits, Set.empty, environment = environment).flatMap { definition =>
          ProcessProgramDefinition.validatePreparedArgumentsC(definition)
            .map(_ => Some(ProcessProgramDefinition.markPackagedScalaTool(definition)))
        }
      case _ => Consequence.success(None)
    }
  } yield PackagedScalaToolBinding(capability, program, Vector("python3" -> python, recipe.executable -> tool))

  private[processexecution] def executable(path: Path): Boolean =
    Files.isRegularFile(path) && Files.isExecutable(path)

  private def _on_path(name: String, directories: Vector[Path]): PackagedScalaExecutable = {
    val paths = directories.map(_.resolve(name))
    val eligible = paths.iterator.flatMap(path => scala.util.Try(path.toRealPath()).toOption.filter { resolved =>
      val basename = resolved.getFileName.toString
      val matches = if (name == "python3") basename.matches("python3(?:\\.[0-9]+)*") else basename == name
      matches && executable(resolved)
    })
    eligible.nextOption() match {
      case Some(value) => PackagedScalaExecutable.Selected(value)
      case None if paths.forall(path => Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) =>
        PackagedScalaExecutable.NotOnPath
      case None => PackagedScalaExecutable.Invalid
    }
  }

  private def _scripts_c(archive: Path, entries: Set[String]): Consequence[Map[String, String]] =
    try {
      val scripts = Using.resource(new ZipFile(archive.toFile)) { car =>
        val jars = car.entries().asScala.filter(_.getName == "component/main.jar").toVector
        if (jars.size != 1 || jars.head.isDirectory || jars.head.getSize <= 0 ||
          jars.head.getSize > _jar_maximum_bytes)
          throw new IOException("Invalid component JAR")
        Using.resource(new ZipInputStream(car.getInputStream(jars.head))) { jar =>
          val buffer = new Array[Byte](8192)
          var total = 0L
          var result = Map.empty[String, String]
          var entry = jar.getNextEntry
          while (entry != null) {
            val name = entry.getName
            val selected = entries(name)
            if (selected && (entry.isDirectory || result.contains(name)))
              throw new IOException("Duplicate or invalid bridge resource")
            val output = if (selected) Some(new ByteArrayOutputStream) else None
            var size = jar.read(buffer)
            while (size > 0) {
              total += size
              if (total > _jar_maximum_bytes)
                throw new IOException("Expanded component JAR exceeds the bound")
              output.foreach { bytes =>
                if (bytes.size + size > _bridge_maximum_bytes)
                  throw new IOException("Bridge resource exceeds the bound")
                bytes.write(buffer, 0, size)
              }
              size = jar.read(buffer)
            }
            output.foreach { bytes =>
              val script = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray)).toString
              if (script.isEmpty || script.contains('\u0000'))
                throw new IOException("Invalid bridge source")
              result += name -> script
            }
            entry = jar.getNextEntry
          }
          result
        }
      }
      if (entries == scripts.keySet) Consequence.success(scripts)
      else Consequence.configurationInvalid("Required fixed Scala tool bridge is absent from the selected CAR")
    } catch {
      case NonFatal(_) => Consequence.configurationInvalid("Cannot read the fixed Scala tool bridge from the selected CAR")
    }
}
