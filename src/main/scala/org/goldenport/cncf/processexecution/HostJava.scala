package org.goldenport.cncf.processexecution

import java.nio.file.{Files, Path}
import scala.util.control.NonFatal
import org.goldenport.Consequence

/*
 * @since   Dec. 20, 2026
 * @version Dec. 20, 2026
 */
private[cncf] final case class HostJava private (home: Path, executable: Path, configuredExecutable: Path) {
  def sbtEnvironment(environment: Map[String, String]): Map[String, String] =
    environment.updated("JAVA_HOME", home.toString).updated("JAVACMD", executable.toString)

  def scalaTool(declaration: ScalaToolRuntimeDeclaration): ScalaToolRuntimeDeclaration = {
    val tool = if (declaration.toolExecutable == HostJava.executableSelector) executable else declaration.toolExecutable
    val bsp = declaration.bspExecutable.contains(HostJava.executableSelector)
    declaration.copy(
      toolExecutable = tool,
      bspExecutable = if (bsp) Some(executable) else declaration.bspExecutable,
      environment = declaration.environment.updated("JAVA_HOME", home.toString),
      bspHostJavaAlias = Option.when(bsp)(configuredExecutable)
    )
  }
}

private[cncf] object HostJava {
  val property = "textus.subsystem.process-execution.java-home"
  val executableSelector: Path = Path.of("host-java")

  def resolveC(configured: Option[String], environment: Option[String]): Consequence[HostJava] = {
    val source = if (configured.nonEmpty) property else "JAVA_HOME"
    configured.orElse(environment) match {
      case None => Consequence.configurationInvalid(s"Host Java is missing. Set ${property} or export JAVA_HOME.")
      case Some(value) =>
        def invalid = Consequence.configurationInvalid(
          s"Host Java from ${source} must be an absolute JDK home with an executable bin/java.")
        try {
          val selected = Path.of(value)
          if (!selected.isAbsolute || selected.normalize() != selected) invalid
          else {
            val home = selected.toRealPath()
            val executable = home.resolve("bin/java")
            if (Files.isRegularFile(executable) && Files.isExecutable(executable))
              Consequence.success(HostJava(home, executable, selected.resolve("bin/java")))
            else invalid
          }
        } catch {
          case NonFatal(_) => invalid
        }
    }
  }

  def matchesBspExecutable(registered: Path, configuredAlias: Path, observed: String): Boolean =
    (observed == registered.toString || observed == configuredAlias.toString) && (try {
      val path = Path.of(observed)
      Files.isRegularFile(path) && Files.isExecutable(path) && path.toRealPath() == registered.toRealPath()
    } catch {
      case NonFatal(_) => false
    })
}
