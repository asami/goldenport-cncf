addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
addSbtPlugin("com.eed3si9n" % "sbt-assembly" % "2.5.0")

libraryDependencies += "ch.epfl.scala" % "scalafix-interfaces" % "0.14.10"

// Keep assembly's bytecode tools in the sbt meta-build.
dependencyOverrides ++= Seq(
  "com.eed3si9n.jarjar" % "jarjar" % "1.18.1",
  "com.eed3si9n.jarjarabrams" %% "jarjar-abrams-core" % "1.18.1",
  "org.ow2.asm" % "asm" % "9.11.1",
  "org.ow2.asm" % "asm-commons" % "9.11.1",
  "org.ow2.asm" % "asm-tree" % "9.11.1"
)

// Align the transitive support libraries of the selected sbt plugins.
dependencyOverrides ++= Seq(
  "com.github.sbt" % "sbt2-compat_sbt2_3" % "0.2.0",
  "io.get-coursier" % "interface" % "1.0.31",
  "org.scala-lang" % "scala-reflect" % "2.13.18",
  "org.scala-lang.modules" %% "scala-parallel-collections" % "1.3.0",
  "org.scalameta" %% "scalafmt-dynamic-core" % "3.11.5",
  "org.scalameta" %% "scalafmt-sysops" % "3.11.5",
  "org.scalameta" % "scalafmt-interfaces" % "3.11.5"
)
