import java.io.File
import java.net.URLClassLoader
import java.util.Optional
import scala.jdk.CollectionConverters.*
import sbt.*
import sbt.Keys.*
import scalafix.interfaces.{Scalafix, ScalafixArguments, ScalafixMainMode}

object CncfScalafixBuild {
  val Tool = config("cncfScalafixTool").hide
  val scalafixVersion = "0.14.10"
  private val jgitVersion = "8.0.0.202612020050-r"

  val cncfScalafixConfig = settingKey[File]("Select the project Scalafix configuration.")
  val cncfScalafixCheck = taskKey[Unit]("Check this configuration's Scala sources with Scalafix.")
  val cncfScalafixFix = taskKey[Unit]("Apply Scalafix to this configuration's Scala sources.")
  private val toolClasspath = taskKey[Seq[File]]("Resolve the isolated Scalafix CLI.")
  private val input = taskKey[Input]("Select the current Scala sources and Scalafix arguments.")
  private val needsCompilation = taskKey[Boolean]("Identify whether the configured rules use SemanticDB.")

  private case class Input(
    root: File,
    sources: Seq[File],
    configFile: File,
    scalaVersion: String,
    scalacOptions: Seq[String]
  ) {
    def arguments(scalafix: Scalafix): ScalafixArguments =
      scalafix.newArguments()
        .withWorkingDirectory(root.toPath)
        .withSourceroot(root.toPath)
        .withPaths(sources.map(_.toPath).asJava)
        .withConfig(Optional.of(configFile.toPath))
        .withScalaVersion(scalaVersion)
        .withScalacOptions(scalacOptions.asJava)
  }

  val settings: Seq[Def.Setting[?]] = Seq(
    cncfScalafixConfig := baseDirectory.value / ".scalafix.conf",
    libraryDependencies += "ch.epfl.scala" % s"scalafix-cli_${scalaVersion.value}" % scalafixVersion % Tool.name,
    dependencyOverrides += "org.eclipse.jgit" % "org.eclipse.jgit" % jgitVersion,
    toolClasspath := Def.uncached {
      update.value.select(configurationFilter(Tool.name))
    }
  ) ++ inConfig(Compile)(scopeSettings) ++ inConfig(Test)(scopeSettings)

  private def scopeSettings: Seq[Def.Setting[?]] = Seq(
    input := Def.uncached {
      Input(
        baseDirectory.value,
        unmanagedSources.value.filter(_.getName.endsWith(".scala")),
        cncfScalafixConfig.value,
        scalaVersion.value,
        scalacOptions.value
      )
    },
    needsCompilation := Def.uncached {
      val selected = input.value
      val jars = toolClasspath.value
      selected.sources.nonEmpty && withEngine(jars) { (engine, _) =>
        selected.arguments(engine).rulesThatWillRun().asScala.exists(_.kind().isSemantic())
      }
    },
    cncfScalafixCheck := execute(ScalafixMainMode.CHECK).value,
    cncfScalafixFix := execute(ScalafixMainMode.IN_PLACE).value
  )

  private def execute(mode: ScalafixMainMode): Def.Initialize[Task[Unit]] = Def.taskDyn {
    if (needsCompilation.value) Def.task {
      val converter = fileConverter.value
      val classpath = fullClasspath.value.map(entry => converter.toPath(entry.data).toFile)
      run(toolClasspath.value, input.value, mode, classpath, Some(semanticdbTargetRoot.value), streams.value.log)
    }
    else Def.task {
      run(toolClasspath.value, input.value, mode, Nil, None, streams.value.log)
    }
  }

  private def withEngine[A](jars: Seq[File])(body: (Scalafix, ClassLoader) => A): A = {
    if (java.lang.Runtime.version().feature() < 25)
      sys.error("CNCF Scalafix requires Java 25 or newer to load its selected JGit.")
    val api = classOf[Scalafix].getClassLoader
    val parent = new ClassLoader(ClassLoader.getPlatformClassLoader) {
      override protected def loadClass(name: String, resolve: Boolean): Class[?] =
        if (name.startsWith("scalafix.interfaces.") || name.startsWith("coursierapi."))
          api.loadClass(name)
        else super.loadClass(name, resolve)
    }
    val loader = new URLClassLoader(jars.map(_.toURI.toURL).toArray, parent)
    try body(Scalafix.classloadInstance(loader), loader)
    finally loader.close()
  }

  private def run(
    jars: Seq[File],
    selected: Input,
    mode: ScalafixMainMode,
    classpath: Seq[File],
    semanticdbRoot: Option[File],
    log: Logger
  ): Unit = {
    if (selected.sources.nonEmpty) withEngine(jars) { (engine, loader) =>
      val jgit = loader.loadClass("org.eclipse.jgit.diff.DiffFormatter").getProtectionDomain.getCodeSource.getLocation
      log.info(s"Scalafix ${engine.scalafixVersion()} ${mode.name()} on ${selected.sources.size} Scala sources using JGit $jgit")
      val arguments = selected.arguments(engine).withMode(mode)
      val errors = semanticdbRoot.fold(arguments) { root =>
        arguments.withClasspath(classpath.map(_.toPath).asJava)
          .withSemanticdbTargetroots(java.util.List.of(root.toPath))
      }.run()
      if (errors.nonEmpty) sys.error(s"Scalafix ${mode.name()} failed: ${errors.mkString(", ")}")
    }
  }
}
