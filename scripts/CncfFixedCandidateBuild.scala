import java.io.File
import java.nio.file.{Files, LinkOption, Path}
import java.security.MessageDigest
import scala.collection.JavaConverters._

object CncfFixedCandidateBuild {
  def recordArtifact(kind: String, artifact: File, manifestSha256: String): File = {
    println(s"CNCF-CANDIDATE-OUTPUT $kind ${_sha256(artifact.toPath)} $manifestSha256")
    artifact
  }

  def sources(buildDirectory: File, dependencies: Seq[File], descriptor: File, manifestSha256: String): Seq[File] = {
    val build = buildDirectory.toPath.toRealPath()
    val root = build.getParent
    val manifest = _verify(root, "inputs/build-inputs.tsv", manifestSha256)
    val entries = Files.readAllLines(manifest).asScala.map { line =>
      val fields = line.split("\t", -1)
      require(fields.length == 3, "Invalid candidate input manifest")
      (fields(0), fields(1), fields(2))
    }
    def _entries_for_(kind: String): Map[String, String] = {
      val selected = entries.collect { case (category, name, hash) if category == kind => name -> hash }
      require(selected.nonEmpty && selected.toMap.size == selected.size, s"Invalid candidate manifest section: $kind")
      selected.toMap
    }
    val product = _entries_for_("product")
    val paths = _entries_for_("scala")
    val locked = _entries_for_("dependency")
    val descriptors = _entries_for_("descriptor")
    require(descriptors.keySet == Set("runtime.yaml"), "Invalid candidate descriptor selection")
    val mainsources = _walk_files(build.resolve("src/main"))
    val mainpaths = mainsources.map(p => build.relativize(p).toString).toSet
    require(mainpaths == product.keySet.filter(_.startsWith("src/main/")), "Candidate product source inventory differs")
    product.foreach { case (name, hash) => _verify(build, name, hash) }
    _verify(descriptor.toPath.getParent, descriptor.getName, descriptors("runtime.yaml"))
    val sources = root.resolve("inputs/generated")
    val actual = _walk_files(sources).map(x => sources.relativize(x).toString).toSet
    require(actual == paths.keySet, "Candidate Scala inventory differs")
    val original = paths.toVector.sortBy(_._1).map { case (name, hash) => name -> _verify(sources, name, hash) }
    val classpath = dependencies.map { file =>
      require(file.isFile && file.getName.endsWith(".jar") && !file.getName.toLowerCase(java.util.Locale.ROOT).contains("snapshot"),
        s"Unfixed candidate dependency: $file")
      file -> _sha256(file.toPath)
    }
    locked.foreach { case (name, hash) =>
      require(classpath.collect { case (file, actual) if file.getName == name => actual } == Seq(hash),
        s"Candidate compiler dependency differs: $name")
    }
    val output = Files.createDirectories(build.resolve("target"))
    require(output.toRealPath() == output, "Invalid candidate compiler output path")
    val compileinputs = Files.createTempDirectory(output, "candidate-generated-")
    val selected = original.map { case (name, file) =>
      val copy = compileinputs.resolve(name)
      Files.createDirectories(copy.getParent)
      Files.copy(file, copy)
      _verify(compileinputs, name, paths(name)).toFile
    }
    val report = output.resolve("candidate-dependencies.tsv")
    Files.write(report, classpath.map { case (file, hash) => s"${file.getCanonicalPath}\t$hash" }.asJava)
    recordArtifact("classpath", report.toFile, manifestSha256)
    selected
  }

  private def _walk_files(root: Path): Vector[Path] = {
    val files = Files.walk(root)
    try files.iterator.asScala.filterNot(p => Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).toVector
    finally files.close()
  }

  private def _verify(root: Path, name: String, expected: String): Path = {
    val selected = root.resolve(name)
    require(selected == selected.normalize && selected.startsWith(root) &&
      Files.isRegularFile(selected, LinkOption.NOFOLLOW_LINKS) && selected.toRealPath() == selected,
      s"Invalid candidate input path: $name")
    require(_sha256(selected) == expected, s"Candidate input digest differs: $name")
    selected
  }

  private def _sha256(path: Path): String = {
    val digest = MessageDigest.getInstance("SHA-256")
    val input = Files.newInputStream(path)
    try {
      val buffer = new Array[Byte](65536)
      var size = input.read(buffer)
      while (size >= 0) {
        digest.update(buffer, 0, size)
        size = input.read(buffer)
      }
    } finally input.close()
    digest.digest.map(x => f"${x & 0xff}%02x").mkString
  }
}
