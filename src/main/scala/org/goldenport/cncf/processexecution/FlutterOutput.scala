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

/** Decoded evidence does not make an acceptance decision about the invocation. */
final case class FlutterDiagnostic(severity: String, message: String, path: String,
  line: Int, column: Int, length: Option[Int] = None, code: Option[String] = None)
final case class FlutterAnalysisObservation(policy: FlutterDiagnosticPolicy, diagnostics: Vector[FlutterDiagnostic])
final case class FlutterTestCase(file: String, name: String, result: String)
final case class FlutterTestObservation(selection: FlutterTestSelection, cases: Vector[FlutterTestCase],
  passed: Int, failed: Int, skipped: Int, selectionCovered: Boolean, successful: Boolean)
final case class FlutterBuildObservation(target: FlutterBuildTargetKind, mode: FlutterBuildMode,
  files: Vector[FlutterBuildFile])

enum FlutterObservation {
  case Analysis(value: FlutterAnalysisObservation)
  case Test(value: FlutterTestObservation)
  case Build(value: FlutterBuildObservation)
  case Unverified(reason: String)
}

/** Called with the admitted binding's actual working directory, never a caller-selected root. */
private[cncf] object FlutterOutputDecoder {
  import java.nio.ByteBuffer
  import java.nio.charset.{CodingErrorAction, StandardCharsets}
  import java.nio.file.{Path, Paths}
  import scala.util.control.NonFatal
  import io.circe.Json
  import io.circe.parser.parse

  private def _text(bytes: Vector[Byte]): Option[String] = try {
    Some(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toArray)).toString)
  } catch { case NonFatal(_) => None }
  private def _complete(c: ProcessExecutionCapture): Boolean = !c.truncated && c.byteCount == c.content.size.toLong
  private def _relative(root: Path, value: String): Option[String] = try {
    require(value != null && value.getBytes(StandardCharsets.UTF_8).length <= 32768)
    val base = root.toAbsolutePath.normalize
    val path = Paths.get(value)
    val full = (if (path.isAbsolute) path else base.resolve(path)).normalize
    val result = base.relativize(full).toString.replace('\\', '/')
    val components = base.relativize(full).iterator()
    var current = base
    var safe = true
    while (components.hasNext && safe) {
      current = current.resolve(components.next())
      if (java.nio.file.Files.isSymbolicLink(current)) safe = false
    }
    Option.when(full.startsWith(base) && result.nonEmpty &&
      safe &&
      org.goldenport.cncf.workspace.WorkspaceRelativePath.parseC(result).toOption.isDefined)(result)
  } catch { case NonFatal(_) => None }

  def observe(result: FlutterExecutionResult, root: Path): FlutterObservation = {
    val p = result.processResult
    if (root == null || !root.isAbsolute || !_complete(p.stdout) || !_complete(p.stderr) ||
        !p.termination.isInstanceOf[ProcessExecutionTermination.Exited])
      FlutterObservation.Unverified("incomplete process evidence")
    else (result.target, result.output) match {
      case (target: FlutterAnalyzeTarget, FlutterOutput.AnalysisReport(bytes)) if result.operation == FlutterOperation.Analyze =>
        _analysis(root, target, bytes, p.stdout.content, p.stderr.content).fold(FlutterObservation.Unverified.apply, FlutterObservation.Analysis.apply)
      case (target: FlutterTestTarget, _) if result.operation == FlutterOperation.Test =>
        _tests(root, target, p.stdout.content, p.termination).fold(FlutterObservation.Unverified.apply, FlutterObservation.Test.apply)
      case (target: FlutterBuildTarget, FlutterOutput.BuildFiles(files)) if result.operation == FlutterOperation.Build && p.termination == ProcessExecutionTermination.Exited(0) && files.nonEmpty &&
          files.size <= 100000 && files.map(_.relativePath).distinct.size == files.size && files.forall(f => f.size >= 0 &&
            f.relativePath.getBytes(StandardCharsets.UTF_8).length <= 32768 &&
            f.sha256.matches("[0-9a-f]{64}") && org.goldenport.cncf.workspace.WorkspaceRelativePath.parseC(f.relativePath).toOption.isDefined) =>
        FlutterObservation.Build(FlutterBuildObservation(target.target, target.mode, files))
      case _ => FlutterObservation.Unverified("output unavailable or incomplete")
    }
  }

  private val _diagnostic = "^\\[(error|warning|info)\\] (.+) \\((.+):([0-9]+):([0-9]+)\\)$".r
  private val _summary = "^([0-9]+) issues? found\\. \\(ran in [0-9]+(?:\\.[0-9]+)?s\\)$".r
  private val _clean_summary = "^No issues found! \\(ran in [0-9]+(?:\\.[0-9]+)?s\\)$".r
  private def _analysis(root: Path, target: FlutterAnalyzeTarget, bytes: Vector[Byte],
    stdout: Vector[Byte], stderr: Vector[Byte]): Either[String, FlutterAnalysisObservation] = {
    val decoded = for {
      report <- _text(bytes).toRight("invalid analysis encoding")
      out <- _text(stdout).toRight("invalid analysis stdout")
      err <- _text(stderr).toRight("invalid analysis stderr")
    } yield (report, out, err)
    decoded.flatMap { case (s, out, err) =>
      val lines = s.linesIterator.toVector
      val parsed = lines.map {
        case _diagnostic(severity, message, path, line, column) =>
          for {
            name <- _relative(root, path)
            l <- line.toIntOption.filter(_ > 0)
            c <- column.toIntOption.filter(_ > 0)
            if message.getBytes(StandardCharsets.UTF_8).length <= 32768
          } yield FlutterDiagnostic(severity, message, name, l, c)
        case _ => None
      }
      val outputlines = (out.linesIterator ++ err.linesIterator).map(_.trim).toVector
      val summaries = outputlines.flatMap { line =>
        line.trim match {
          case _summary(n) => Some(n.toIntOption)
          case _clean_summary() => Some(Some(0))
          case _ => None
        }
      }.toVector
      val summarylines = outputlines.count(x => x.contains("issue") && (x.contains(" found") || x.contains("found!")))
      val completeoutput = (out.isEmpty || out.endsWith("\n")) && (err.isEmpty || err.endsWith("\n"))
      if (completeoutput && !out.contains("Failed to save output to") && !err.contains("Failed to save output to") &&
          parsed.size <= 100000 && parsed.forall(_.isDefined) && parsed.flatten.distinct.size == parsed.size &&
          summarylines == 1 && summaries == Vector(Some(parsed.size)))
        Right(FlutterAnalysisObservation(target.diagnosticPolicy, parsed.flatten))
      else Left("malformed or unattributable analysis report")
    }
  }

  private def _tests(root: Path, target: FlutterTestTarget, bytes: Vector[Byte],
    termination: ProcessExecutionTermination): Either[String, FlutterTestObservation] = {
    val source = _text(bytes).toRight("invalid test encoding")
    source.flatMap { s =>
      var suites = Map.empty[Int, String]
      var starts = Map.empty[Int, (Int, String, Vector[Int])]
      var ends = Map.empty[Int, (String, Boolean, Boolean)]
      var started = false
      var done: Option[Boolean] = None
      var allsuites: Option[Int] = None
      var errors = Set.empty[Int]
      // Counts include descendants; every test reports its complete ancestry.
      var groups = Map.empty[Int, (Int, Option[Int], Int)]
      var events = 0
      var invalid = false
      def int(j: Json, key: String): Option[Int] = j.hcursor.downField(key).focus.flatMap(_.asNumber.flatMap(_.toInt))
      def str(j: Json, key: String): Option[String] = j.hcursor.get[String](key).toOption
      def bool(j: Json, key: String): Option[Boolean] = j.hcursor.get[Boolean](key).toOption
      s.linesIterator.filter(_.trim.nonEmpty).foreach { line =>
        events += 1
        if (events > 100000) invalid = true
        parse(line) match {
          case Left(_) => invalid = true
          case Right(j) if j.isArray =>
            val valid = j.asArray.exists(_.size == 1) && j.asArray.flatMap(_.headOption).exists { x =>
              str(x, "event").contains("test.startedProcess") && x.hcursor.downField("params").focus.exists(_.isObject)
            }
            if (!valid || !started || done.nonEmpty) invalid = true
          case Right(j) =>
            val kind = str(j, "type")
            if (done.nonEmpty || kind.isEmpty) invalid = true
            else kind.get match {
              case "start" => if (started || str(j, "protocolVersion").isEmpty) invalid = true else started = true
              case "suite" =>
                val item = j.hcursor.downField("suite").focus
                val pair = for { x <- item; id <- int(x, "id").filter(_ >= 0); path <- str(x, "path"); file <- _relative(root, path) } yield id -> file
                pair match { case Some((id, file)) if started && !suites.contains(id) && !suites.values.toSet(file) => suites += id -> file; case _ => invalid = true }
              case "allSuites" => int(j, "count") match {
                case Some(n) if started && n >= 0 && allsuites.isEmpty => allsuites = Some(n)
                case _ => invalid = true
              }
              case "group" =>
                val group = j.hcursor.downField("group").focus
                val id = group.flatMap(int(_, "id")).filter(_ >= 0)
                val suite = group.flatMap(int(_, "suiteID"))
                val parent = group.flatMap(_.hcursor.downField("parentID").focus)
                val parentid = parent.flatMap(_.asNumber.flatMap(_.toInt))
                val count = group.flatMap(int(_, "testCount")).filter(n => n >= 0 && n <= 100000)
                val validparent = parent.exists(_.isNull) || parentid.exists(p => groups.get(p).exists(_._1 == suite.getOrElse(-1)))
                if (!started || id.isEmpty || id.exists(groups.contains) || suite.forall(id => !suites.contains(id)) ||
                    count.isEmpty || !validparent || parentid.exists(p => groups(p)._3 < count.get)) invalid = true
                else groups += id.get -> ((suite.get, parentid, count.get))
              case "testStart" =>
                val item = j.hcursor.downField("test").focus
                val entry = for {
                  x <- item
                  id <- int(x, "id").filter(_ >= 0)
                  suite <- int(x, "suiteID")
                  name <- str(x, "name").filter(x => x.nonEmpty && x.getBytes(StandardCharsets.UTF_8).length <= 8192)
                  groupids <- x.hcursor.downField("groupIDs").focus.flatMap(_.asArray).flatMap { values =>
                    val ids = values.map(_.asNumber.flatMap(_.toInt))
                    Option.when(ids.forall(_.isDefined))(ids.flatten)
                  }
                  if groupids.distinct.size == groupids.size && groupids.zipWithIndex.forall { case (gid, i) =>
                    groups.get(gid).exists(g => g._1 == suite && g._2 == (if (i == 0) None else Some(groupids(i - 1))))
                  }
                } yield (id, suite, name, groupids)
                entry match { case Some((id, suite, name, gids)) if started && suites.contains(suite) && !starts.contains(id) => starts += id -> (suite, name, gids); case _ => invalid = true }
              case "testDone" =>
                val entry = for { id <- int(j, "testID"); result <- str(j, "result").filter(Set("success", "failure", "error").contains); skipped <- bool(j, "skipped"); hidden <- bool(j, "hidden") } yield (id, result, skipped, hidden)
                entry match { case Some((id, value, skipped, hidden)) if starts.contains(id) && !ends.contains(id) && (!skipped || value == "success") => ends += id -> (value, skipped, hidden); case _ => invalid = true }
              case "done" => bool(j, "success") match { case Some(value) if started => done = Some(value); case _ => invalid = true }
              case "print" => if (!started || int(j, "testID").forall(id => !starts.contains(id) || ends.contains(id)) || str(j, "message").isEmpty) invalid = true
              case "error" => int(j, "testID") match {
                case Some(id) if started && starts.contains(id) && !ends.contains(id) && !errors.contains(id) && str(j, "error").isDefined => errors += id
                case _ => invalid = true
              }
              case _ => invalid = true
            }
        }
      }
      val values = starts.toVector.sortBy(_._1).flatMap { case (id, (suite, name, _)) => ends.get(id).filterNot(_._3).map { case (value, skipped, _) =>
        FlutterTestCase(suites(suite), name, if (skipped) "skipped" else value)
      }}
      val identities = values.map(x => x.file -> x.name)
      val passed = values.count(_.result == "success")
      val failed = values.count(x => x.result == "failure" || x.result == "error")
      val skipped = values.count(_.result == "skipped")
      val covered = target.selection match {
        case FlutterTestSelection.All => true
        case FlutterTestSelection.Files(paths) => paths.map(_.value).toSet == values.map(_.file).toSet
      }
      val foreign = target.selection match {
        case FlutterTestSelection.Files(paths) => suites.values.exists(x => !paths.exists(_.value == x))
        case _ => false
      }
      val exitsuccess = termination match { case ProcessExecutionTermination.Exited(code) => code == 0; case _ => false }
      val errormismatch = errors.exists(id => ends.get(id).forall(x => x._1 == "success" || x._2))
      val hiddenfailure = ends.values.exists(x => x._3 && (x._1 != "success" || x._2))
      val visiblecounts = scala.collection.mutable.Map.empty[Int, Int].withDefaultValue(0)
      starts.foreach { case (id, (_, _, gids)) =>
        if (ends.get(id).exists(x => !x._3))
          gids.foreach(gid => visiblecounts.update(gid, visiblecounts(gid) + 1))
      }
      val countmismatch = groups.exists { case (gid, (_, _, count)) => visiblecounts(gid) != count }
      if (invalid || foreign || !s.endsWith("\n") || !started || done.isEmpty || allsuites != Some(suites.size) || starts.keySet != ends.keySet ||
          identities.distinct.size != identities.size || errormismatch || hiddenfailure || countmismatch ||
          done.contains(true) != exitsuccess || (done.contains(true) && (failed > 0 || errors.nonEmpty))) Left("incomplete or inconsistent test event stream")
      else Right(FlutterTestObservation(target.selection, values, passed, failed, skipped, covered, done.get))
    }
  }
}
