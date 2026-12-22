package org.goldenport.cncf.component

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.jar.{JarEntry, JarOutputStream}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class CarServiceDiscoverySpec extends AnyWordSpec with Matchers {
  private val name = "fixture.display.CarServiceFixture"
  private val entry = name.replace('.', '/') + ".class"

  private def jar(declaration: Option[String]): java.nio.file.Path = {
    val path = Files.createTempFile("car-service-", ".jar")
    val out = new JarOutputStream(Files.newOutputStream(path))
    try {
      out.putNextEntry(new JarEntry(entry))
      val in = getClass.getClassLoader.getResourceAsStream(entry)
      try in.transferTo(out) finally in.close()
      out.closeEntry()
      declaration.foreach { text =>
        out.putNextEntry(new JarEntry("META-INF/services/java.lang.Runnable"))
        out.write(text.getBytes(StandardCharsets.UTF_8))
        out.closeEntry()
      }
    } finally out.close()
    path
  }

  "CAR service discovery" should {
    "load the owner archive declaration and reject duplicates and parent-only classes" in {
      val cases = Vector(Some(name) -> true, Some(name + "\n" + name) -> false,
        Some("java.lang.Thread") -> false, None -> true)
      cases.foreach { case (declaration, succeeds) =>
        val path = jar(declaration)
        val loader = ComponentLocalFirstClassLoader(Seq(path), getClass.getClassLoader)
        try {
          val owner = loader.loadClass(name)
          val result = CarServiceDiscovery.loadC(owner, classOf[Runnable])
          result.isSuccess shouldBe succeeds
          if (succeeds) result.toOption.get.size shouldBe declaration.size
        } finally {
          loader.close()
          Files.deleteIfExists(path)
        }
      }
    }
  }
}
