package org.goldenport.cncf.processexecution

import java.io.{ByteArrayOutputStream, IOException}
import java.nio.file.{Files, Path, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.{ZipFile, ZipInputStream}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.subsystem.SystemNode

/*
 * @since   Dec. 30, 2026
 * @version Dec. 30, 2026
 */
private[cncf] object PackagedProcessProgramResources {
  private val _max_resource_bytes = 1024 * 1024
  private val _max_jar_bytes = 256L * 1024 * 1024

  def readC(archive: Path, resources: Set[String]): Consequence[Map[String, Array[Byte]]] =
    try {
      val payload = Using.resource(new ZipFile(archive.toFile)) { car =>
        val mains = car.entries().asScala.filter(_.getName == "component/main.jar").toVector
        if (mains.size != 1 || mains.head.isDirectory || mains.head.getSize <= 0 ||
          mains.head.getSize > _max_jar_bytes)
          throw new IOException("Invalid component JAR")
        Using.resource(new ZipInputStream(car.getInputStream(mains.head))) { jar =>
          val bytes = new Array[Byte](8192)
          val found = mutable.Map.empty[String, Array[Byte]]
          var total = 0L
          var entry = jar.getNextEntry
          while (entry != null) {
            val name = entry.getName
            val selected = resources(name)
            if (selected && (entry.isDirectory || found.contains(name)))
              throw new IOException("Invalid or duplicate program resource")
            val retained = Option.when(selected)(new ByteArrayOutputStream)
            var size = jar.read(bytes)
            while (size > 0) {
              total += size
              if (total > _max_jar_bytes)
                throw new IOException("Expanded component JAR exceeds the limit")
              retained.foreach { output =>
                if (output.size() + size > _max_resource_bytes)
                  throw new IOException("Packaged program resource exceeds the limit")
                output.write(bytes, 0, size)
              }
              size = jar.read(bytes)
            }
            retained.foreach(output => found.update(name, output.toByteArray))
            entry = jar.getNextEntry
          }
          found.toMap
        }
      }
      if (payload.keySet == resources && payload.values.forall(_.nonEmpty))
        Consequence.success(payload)
      else Consequence.configurationInvalid("Required packaged process resources are missing or empty")
    } catch {
      case NonFatal(_) => Consequence.configurationInvalid("Cannot read packaged process resources from the selected CAR")
    }

  def installExecutableC(bytes: Array[Byte], node: SystemNode): Consequence[Path] =
    try {
      val permissions = PosixFilePermissions.fromString("rwx------")
      val directory = Files.createTempDirectory("cncf-program-", PosixFilePermissions.asFileAttribute(permissions))
      val executable = directory.resolve("program")
      val cleanup = new AutoCloseable {
        override def close(): Unit =
          try Files.deleteIfExists(executable)
          finally Files.deleteIfExists(directory)
      }
      try {
        Files.write(executable, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        Files.setPosixFilePermissions(executable, permissions)
        node.ownRuntimeResourceC(cleanup) match {
          case Consequence.Success(_) => Consequence.success(executable)
          case Consequence.Failure(conclusion) =>
            cleanup.close()
            Consequence.Failure(conclusion)
        }
      } catch {
        case NonFatal(error) =>
          cleanup.close()
          throw error
      }
    } catch {
      case NonFatal(_) => Consequence.configurationInvalid("Cannot install the packaged process executable")
    }
}
