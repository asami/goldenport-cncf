package org.goldenport.cncf.component

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.util.jar.JarFile
import org.goldenport.Consequence
import scala.util.control.NonFatal

/** Reads a service declaration from the owner's code source, never from the
  * parent classpath or another URL installed in the component loader. */
private[component] object CarServiceDiscovery {
  def loadC[A](owner: Class[?], service: Class[A]): Consequence[Vector[A]] = {
    try {
      val origin = Option(owner.getProtectionDomain).flatMap(x => Option(x.getCodeSource))
        .flatMap(x => Option(x.getLocation)).getOrElse(throw new IllegalArgumentException("owner origin"))
      val path = Paths.get(origin.toURI).toRealPath()
      val resource = "META-INF/services/" + service.getName
      val text = if (Files.isDirectory(path)) {
        val file = path.resolve(resource)
        if (Files.isRegularFile(file)) {
          val real = file.toRealPath()
          if (!real.startsWith(path)) throw new IllegalArgumentException("service origin")
          Some(Files.readString(real, StandardCharsets.UTF_8))
        } else None
      } else {
        val jar = new JarFile(path.toFile)
        try Option(jar.getJarEntry(resource)).map { entry =>
          val stream = jar.getInputStream(entry)
          try new String(stream.readAllBytes(), StandardCharsets.UTF_8) finally stream.close()
        } finally jar.close()
      }
      val names = text.toVector.flatMap(_.linesIterator.map(_.takeWhile(_ != '#').trim).filter(_.nonEmpty))
      if (names.distinct.size != names.size) throw new IllegalArgumentException("duplicate provider")
      val instances = names.map { name =>
        val klass = Class.forName(name, false, owner.getClassLoader)
        val providerOrigin = Option(klass.getProtectionDomain).flatMap(x => Option(x.getCodeSource))
          .flatMap(x => Option(x.getLocation)).map(x => Paths.get(x.toURI).toRealPath())
        if (klass.getClassLoader != owner.getClassLoader || !providerOrigin.contains(path) ||
            !service.isAssignableFrom(klass)) throw new IllegalArgumentException("provider origin or type")
        service.cast(klass.getDeclaredConstructor().newInstance())
      }
      Consequence.success(instances)
    } catch {
      case NonFatal(e) => Consequence.configurationInvalid(s"Invalid CAR service declaration for ${service.getName}: ${e.getClass.getSimpleName}")
    }
  }
}
