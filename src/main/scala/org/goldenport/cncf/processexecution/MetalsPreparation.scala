package org.goldenport.cncf.processexecution

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, LinkOption, Path, StandardOpenOption}
import java.nio.file.attribute.BasicFileAttributes
import scala.util.Using
import scala.util.control.NonFatal
import io.circe.Json
import io.circe.jawn.JawnParser
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.cncf.workspace.WorkspaceRelativePath

/*
 * @since   Dec. 31, 2026
 * @version Dec. 31, 2026
 * @author  ASAMI, Tomoharu
 */
enum MetalsPreparationDisposition {
  case AlreadyPrepared, Prepared, Refused, Failed
}

final case class MetalsPreparationFile(path: WorkspaceRelativePath, sha256: String)

final case class MetalsPreparationResult(
  disposition: MetalsPreparationDisposition,
  reason: String,
  created: Vector[MetalsPreparationFile],
  processResult: Option[ProcessExecutionResult],
  conclusion: Option[Conclusion],
  createdDirectories: Vector[WorkspaceRelativePath] = Vector.empty,
  unconfirmedPaths: Vector[WorkspaceRelativePath] = Vector.empty
) {
  def requiresFreshCompilerEvidence: Boolean =
    created.nonEmpty || createdDirectories.nonEmpty || unconfirmedPaths.nonEmpty
}

/** The LSP server sees only the runtime's minimal sbt project. */
private[cncf] object MetalsPreparation {
  private val _maximum_file_bytes = 16384
  private val _meta_build_names = Vector("project/metals.sbt", "project/project/metals.sbt")
  private val _sbt_version = """sbt[.]version\s*=\s*([0-9]+[.][0-9]+[.][0-9]+(?:[-.][A-Za-z0-9]+)*)""".r
  private val _parser = JawnParser(allowDuplicateKeys = false)

  def validLauncher(declaration: ScalaToolRuntimeDeclaration): Boolean =
    declaration.toolExecutable.getFileName.toString == "java" &&
      declaration.toolArguments.lastOption.contains("scala.meta.metals.Main") &&
      _classpath(declaration).exists(paths => paths.nonEmpty && paths.forall(_.isAbsolute)) &&
      !declaration.toolArguments.exists(arg => arg.startsWith("@") || arg.startsWith("-Dos.name=") ||
        arg == ScalaToolProgramDefinition.SetupHomeArgument) &&
      !declaration.environment.contains("XDG_DATA_HOME") &&
      !Vector("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").flatMap(declaration.environment.get)
        .exists(options => options.contains("user.home") || options.contains("os.name") || options.contains("@"))

  private def _arguments(declaration: ScalaToolRuntimeDeclaration): Vector[String] =
    declaration.toolArguments.filterNot(_.startsWith("-Duser.home="))

  private def _classpath(declaration: ScalaToolRuntimeDeclaration): Option[Vector[Path]] = {
    val flags = Set("-cp", "-classpath", "--class-path")
    try declaration.toolArguments.sliding(2).collect { case Vector(flag, value) if flags(flag) => value }.toVector match {
      case Vector(value) => Some(value.split(java.io.File.pathSeparator, -1).toVector.map(Path.of(_)))
      case _ => None
    } catch { case NonFatal(_) => None }
  }

  final case class LauncherEntry(path: Path, size: Long, modified: java.nio.file.attribute.FileTime, fileKey: Option[AnyRef])
  def launcherStampC(declaration: ScalaToolRuntimeDeclaration): Consequence[Vector[LauncherEntry]] = try {
    val paths = Vector(declaration.toolExecutable) ++ declaration.bspExecutable.toVector ++ _classpath(declaration).get
    val entries = paths.map { path =>
      val resolved = path.toRealPath()
      val attributes = Files.readAttributes(resolved, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
      require(attributes.isRegularFile, "A provisioned Metals classpath entry is not a regular file")
      LauncherEntry(resolved, attributes.size(), attributes.lastModifiedTime(), Option(attributes.fileKey()))
    }
    Consequence.success(entries)
  } catch { case NonFatal(_) => Consequence.configurationInvalid("The provisioned Metals launch inputs are unavailable") }

  final class TemplateCache {
    private var _verified = Option.empty[(String, Vector[LauncherEntry], Templates)]
    def get(version: String, stamp: Vector[LauncherEntry]): Option[Templates] = synchronized {
      _verified.collect { case (sbt, launcher, files) if sbt == version && launcher == stamp => files }
    }
    def remember(version: String, stamp: Vector[LauncherEntry], files: Templates): Unit = synchronized {
      _verified = Some((version, stamp, files))
    }
  }

  def sameLauncher(preparation: ScalaToolRuntimeDeclaration, application: ScalaToolRuntimeDeclaration): Boolean =
    preparation.toolExecutable == application.toolExecutable && _arguments(preparation) == _arguments(application) &&
      preparation.bspExecutable == application.bspExecutable && preparation.bspArguments == application.bspArguments &&
      preparation.environment == application.environment

  def sbtVersionC(root: Path): Consequence[String] = for {
    _ <- ScalaToolLocalPaths.compilerScopePathC(root, root.resolve("project").toUri.toString, Some(true))
    properties <- _read_c(root, "project/build.properties")
    version <- properties.flatMap { bytes =>
      val lines = new String(bytes.toArray, UTF_8).linesIterator.map(_.trim)
        .filter(line => line.nonEmpty && !line.startsWith("#") && !line.startsWith("!")).toVector
      lines match {
        case Vector(_sbt_version(value)) if value.length <= 80 => Some(value)
        case _ => None
      }
    }.map(Consequence.success).getOrElse(Consequence.configurationInvalid(
      "Metals setup requires a literal sbt.version in project/build.properties"))
  } yield version

  def scratchC(area: ProcessExecutionWorkArea, version: String,
    declaration: ScalaToolRuntimeDeclaration, limits: ProcessExecutionLimits): Consequence[Unit] = try {
    val root = area.root.resolve("project")
    val descriptor = Json.obj(
      "name" -> Json.fromString("sbt"),
      "version" -> Json.fromString(version),
      "bspVersion" -> Json.fromString("2.1.0"),
      "languages" -> Json.arr(Json.fromString("scala")),
      "argv" -> Json.fromValues((declaration.bspExecutable.toVector.map(_.toString) ++ declaration.bspArguments)
        .map(Json.fromString))
    ).noSpaces
    val files = Vector("build.sbt" -> "", "project/build.properties" -> s"sbt.version=$version\n", ".bsp/sbt.json" -> descriptor)
    if (files.map(_._2.getBytes(UTF_8).length.toLong).sum > limits.workAreaBytes.get)
      Consequence.configurationInvalid("Metals setup exceeds the WorkArea limit")
    else {
      Files.createDirectory(area.root.resolve("home"))
      files.foreach { case (name, contents) =>
        val path = root.resolve(name)
        Files.createDirectories(path.getParent)
        Files.writeString(path, contents, UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
      }
      Consequence.unit
    }
  } catch { case NonFatal(e) => Consequence.Failure(Conclusion.from(e)) }

  def dialogueC(area: ProcessExecutionWorkArea, limits: ProcessExecutionLimits,
    channel: ProcessExecutionDialogue): Consequence[Unit] = {
    val rpc = new ScalaToolApplication.Rpc(channel, _parser, limits.stdoutBytes.get, limits.stdinBytes.get)
    val root = area.root.resolve("project").toUri.toString
    val body = Consequence.run {
      rpc.onMessageRequest = { params =>
        val cursor = params.hcursor
        val title = cursor.get[String]("message").toOption match {
          case Some("New sbt workspace detected, would you like to import the build?") => Some("Not now")
          case Some("Multiple build servers detected, which one do you want to use?") => Some("sbt")
          case _ => None
        }
        cursor.get[Vector[Json]]("actions").toOption.toVector.flatten
          .filter(action => title.exists(action.hcursor.get[String]("title").toOption.contains)) match {
          case Vector(action) => action
          case _ => Json.Null
        }
      }
      val initialized = rpc.call("initialize", Json.obj(
        "processId" -> Json.fromLong(ProcessHandle.current().pid()),
        "rootUri" -> Json.fromString(root),
        "workspaceFolders" -> Json.arr(Json.obj("uri" -> Json.fromString(root), "name" -> Json.fromString("cncf-metals-setup"))),
        "initializationOptions" -> Json.obj("isHttpEnabled" -> Json.False),
        "capabilities" -> Json.obj("workspace" -> Json.obj("applyEdit" -> Json.False))))
      val commands = initialized.hcursor.downField("capabilities").downField("executeCommandProvider")
        .get[Vector[String]]("commands").toOption.getOrElse(Vector.empty)
      if (!initialized.hcursor.downField("serverInfo").get[String]("name").toOption.exists(_.equalsIgnoreCase("metals")) ||
          !Set("bsp-switch", "list-build-targets").forall(commands.contains))
        Consequence.configurationInvalid("The provisioned Metals server has no supported sbt selection")
      else {
        def command(name: String): Json = rpc.call("workspace/executeCommand",
          Json.obj("command" -> Json.fromString(name), "arguments" -> Json.arr()))
        rpc.notify("initialized", Json.obj())
        command("bsp-switch")
        // The installed writer runs asynchronously when the registered sbt connection is selected.
        // Pump the channel for server requests and stop once both fixed files are present.
        val project = area.root.resolve("project")
        var attempts = 0
        while (!ScalaToolLocalPaths.hasSbtMetalsMetaBuild(project) && attempts < 240) {
          command("list-build-targets")
          if (!ScalaToolLocalPaths.hasSbtMetalsMetaBuild(project)) Thread.sleep(250L)
          attempts += 1
        }
        if (ScalaToolLocalPaths.hasSbtMetalsMetaBuild(project)) Consequence.unit
        else Consequence.configurationInvalid("The provisioned Metals server did not generate its sbt setup")
      }
    }
    val shutdown = Consequence.run {
      rpc.call("shutdown", Json.Null)
      rpc.notify("exit", Json.Null)
      Consequence.unit
    }
    (body, shutdown) match {
      case (Consequence.Failure(primary), Consequence.Failure(cleanup)) => Consequence.Failure(primary ++ cleanup)
      case (Consequence.Failure(primary), _) => Consequence.Failure(primary)
      case (_, result) => result
    }
  }

  type Templates = Vector[(String, Vector[Byte])]

  def templatesC(area: ProcessExecutionWorkArea): Consequence[Templates] =
    _observe_c(area.root.resolve("project")).flatMap { files =>
      if (files.forall(_._2.exists(_.nonEmpty))) Consequence.success(files.collect { case (name, Some(bytes)) => name -> bytes })
      else Consequence.configurationInvalid("Metals setup did not produce both complete files")
    }

  def installC(target: MetalsPreparationTarget, templates: Templates, process: Option[ProcessExecutionResult],
    writeMissing: Boolean): Consequence[MetalsPreparationResult] = for {
    _ <- ScalaToolWorkspaceSnapshot.verifyC(target.workspace)
    root <- target.workspace.binding.workingDirectoryC
    files <- _observe_c(root)
  } yield {
    def result(disposition: MetalsPreparationDisposition, reason: String, created: Vector[MetalsPreparationFile] = Vector.empty,
      conclusion: Option[Conclusion] = None) = MetalsPreparationResult(disposition, reason, created, process, conclusion)

    val expected = templates.toMap
    val missing = files.collect { case (name, None) => name }
    if (files.exists { case (name, bytes) => bytes.exists(_ != expected(name)) })
      result(MetalsPreparationDisposition.Refused, "metals-sbt-meta-build-existing-content-differs")
    else if (missing.isEmpty)
      result(MetalsPreparationDisposition.AlreadyPrepared, "metals-sbt-meta-build-matches-installed-tool")
    else if (!writeMissing)
      result(MetalsPreparationDisposition.Refused, "metals-sbt-meta-build-preparation-required")
    else {
      var created = Vector.empty[MetalsPreparationFile]
      var directories = Vector.empty[WorkspaceRelativePath]
      var unconfirmed = Vector.empty[WorkspaceRelativePath]
      try {
        missing.foreach { name =>
          val relative = WorkspaceRelativePath.parseC(name).toOption.get
          val file = root.resolve(name)
          val parent = file.getParent
          if (Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(parent)
            val name = root.relativize(parent).toString
            directories :+= WorkspaceRelativePath.parseC(name).toOption.get
          }
          val path = target.workspace.binding.resolveRelativeC(relative).toOption.filter(_ == file)
            .getOrElse(throw new java.io.IOException("Metals setup destination is no longer admitted"))
          val staging = Files.createTempFile(parent, ".cncf-metals-setup-", ".tmp")
          try {
            Files.write(staging, expected(name).toArray, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            val checked = target.workspace.binding.resolveRelativeC(relative).toOption.filter(_ == path)
              .getOrElse(throw new java.io.IOException("Metals setup destination changed before creation"))
            // A hard link here publishes the complete image atomically and fails if another writer
            // has created the destination. An atomic rename can replace an existing path.
            Files.createLink(checked, staging)
            created :+= MetalsPreparationFile(relative, ScalaToolWorkspaceSnapshot.sha256(expected(name)))
          } finally {
            try Files.delete(staging) catch {
              case NonFatal(e) =>
                unconfirmed :+= WorkspaceRelativePath.parseC(root.relativize(staging).toString).toOption.get
                throw e
            }
          }
        }
        MetalsPreparationResult(MetalsPreparationDisposition.Prepared, "metals-sbt-meta-build-created",
          created, process, None, directories)
      } catch {
        case NonFatal(e) => MetalsPreparationResult(MetalsPreparationDisposition.Failed, "metals-sbt-meta-build-create-failed",
          created, process, Some(Conclusion.from(e)), directories, unconfirmed)
      }
    }
  }

  private def _observe_c(root: Path): Consequence[Vector[(String, Option[Vector[Byte]])]] =
    if (Vector("project/.git", "project/project/.git").exists(name =>
      !Files.notExists(root.resolve(name), LinkOption.NOFOLLOW_LINKS)))
      Consequence.stateConflict("Metals setup cannot cross a nested repository")
    else _meta_build_names.foldLeft(Consequence.success(Vector.empty[(String, Option[Vector[Byte]])])) { (prior, name) =>
      for { values <- prior; bytes <- _read_c(root, name) } yield values :+ (name -> bytes)
    }

  private def _read_c(root: Path, name: String): Consequence[Option[Vector[Byte]]] =
    ScalaToolLocalPaths.compilerScopePathC(root, root.resolve(name).toUri.toString, Some(false)).flatMap {
      case (_, None) => Consequence.success(None)
      case (path, Some(_)) => try {
        val bytes = Using.resource(Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))(
          _.readNBytes(_maximum_file_bytes + 1).toVector)
        if (bytes.size > _maximum_file_bytes) Consequence.configurationInvalid("Metals setup file exceeds the read limit")
        else Consequence.success(Some(bytes))
      } catch { case NonFatal(e) => Consequence.Failure(Conclusion.from(e)) }
    }
}
