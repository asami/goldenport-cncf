/**
 * @since   Dec.  4, 2026
 * @version Dec.  5, 2026
 */
package org.goldenport.cncf.processexecution

/** Raw invocation-owned output; interpretation is separate from process termination. */
enum FlutterOutput {
  case Unavailable
  case AnalysisReport(bytes: Vector[Byte])
  case BuildFiles(files: Vector[FlutterBuildFile])
}

final case class FlutterBuildFile(relativePath: String, size: Long, sha256: String)

private[cncf] object FlutterOutputCapture {
  val ReportName = "flutter-analysis.txt"
  val BuildName = "flutter-build"

  private def _read_bounded(path: java.nio.file.Path, limit: Long, retain: Boolean): Option[(Vector[Byte], Long, String)] = {
    import java.nio.file.{Files, LinkOption, StandardOpenOption}
    if (limit < 0 || (retain && limit > Int.MaxValue) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) None
    else {
      val input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
      try {
        val bytes = new java.io.ByteArrayOutputStream()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = new Array[Byte](8192)
        var count = 0L
        var n = input.read(buffer)
        while (n >= 0 && count <= limit) {
          count += n
          if (count <= limit) {
            digest.update(buffer, 0, n)
            if (retain) bytes.write(buffer, 0, n)
            n = input.read(buffer)
          }
        }
        if (count > limit) None
        else Some((if (retain) bytes.toByteArray.toVector else Vector.empty, count,
          digest.digest().map(b => f"${b & 0xff}%02x").mkString))
      } finally input.close()
    }
  }

  def capture(workspace: ProcessExecutionWorkArea, operation: FlutterOperation,
    limits: ProcessExecutionLimits): FlutterOutput = try {
    import java.nio.file.{Files, LinkOption}
    import scala.jdk.CollectionConverters.*
    val root = workspace.root
    val bytelimit = math.min(limits.artifactBytes.get, limits.workAreaBytes.get)
    operation match {
      case FlutterOperation.Analyze => _read_bounded(root.resolve(ReportName), bytelimit, true)
        .map(x => FlutterOutput.AnalysisReport(x._1)).getOrElse(FlutterOutput.Unavailable)
      case FlutterOperation.Build =>
        val output = root.resolve(BuildName)
        if (!Files.isDirectory(output, LinkOption.NOFOLLOW_LINKS)) FlutterOutput.Unavailable
        else {
          val stream = Files.walk(output)
          try {
            val iterator = stream.iterator.asScala
            val files = Vector.newBuilder[FlutterBuildFile]
            var entries = 0L
            var remaining = bytelimit
            var valid = true
            while (iterator.hasNext && valid) {
              val path = iterator.next()
              if (path != output) entries += 1
              if (entries > limits.artifactCount.get || Files.isSymbolicLink(path)) valid = false
              else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                _read_bounded(path, remaining, false) match {
                  case Some((_, size, hash)) =>
                    remaining -= size
                    files += FlutterBuildFile(output.relativize(path).toString.replace('\\', '/'), size, hash)
                  case None => valid = false
                }
              } else if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) valid = false
            }
            if (valid) FlutterOutput.BuildFiles(files.result()) else FlutterOutput.Unavailable
          } finally stream.close()
        }
      case FlutterOperation.Test => FlutterOutput.Unavailable
    }
  } catch { case scala.util.control.NonFatal(_) => FlutterOutput.Unavailable }
}
