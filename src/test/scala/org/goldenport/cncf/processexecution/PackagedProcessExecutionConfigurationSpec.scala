package org.goldenport.cncf.processexecution

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.component.repository.ComponentRepository
import org.goldenport.cncf.config.*
import org.goldenport.cncf.subsystem.{GenericSubsystemDescriptor, SystemNode}
import org.goldenport.configuration.*
import org.goldenport.configuration.source.ConfigurationSource
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Dec. 30, 2026
 * @version Dec. 30, 2026
 */
final class PackagedProcessExecutionConfigurationSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _consumer = ComponentId("org.example.Consumer")
  private val _capability = _take(ProcessCapabilityId.parseC("fixture-process"))

  "Packaged process execution" should {
    "bind a selected provider to the importing component using only the Home values" in {
      _fixture { (root, descriptor, repositories, node) =>
        Given("two installed CARs and a project setting trying to replace the Home settings")
        val settings = _bindings(root, Vector(ConfigurationOrigin.Home -> true, ConfigurationOrigin.Project -> false))
        val original = _take(RuntimeProcessExecutionPlan.createC(Vector.empty, Map.empty))
        When("the runtime composes the optional programs on the existing explicit empty plan")
        val plan = _take(PackagedProcessExecutionConfiguration.admitC(Some(original), settings,
          Some(descriptor), repositories, node, Vector(root), root)).get
        Then("the provider archive, fixed Home path, and consumer grant are selected")
        val execution = _take(_resolve(plan, _consumer))
        execution.definition.safeProgramIdentity shouldBe "fixture-process"
        execution.definition.fixedArguments shouldBe Vector("--tool", Path.of("/usr/bin/true").toRealPath().toString)
        val packaged = Path.of(execution.definition._executable_location)
        Files.isExecutable(packaged) shouldBe true
        _resolve(plan, ComponentId("org.example.Other")).isSuccess shouldBe false
        _take(node.shutdownC())
        Files.exists(packaged) shouldBe false
      }
    }

    "honor Home off and keep an explicit program without a grant unavailable" in {
      _fixture { (root, descriptor, repositories, node) =>
        Given("a legacy program definition of the same capability")
        val program = _take(RuntimeProcessExecutionPlanCodec.decodePackagedProgramsC(_programs,
          Set(_capability.value), Map("BRIDGE" -> "/usr/bin/true"), Map("TOOL" -> "/usr/bin/true"), Map.empty)).head
        val original = _take(RuntimeProcessExecutionPlan.createC(Vector(program),
          Map(_consumer -> Vector(ProcessExecutionGrant(_capability)))))
        val denied = _take(RuntimeProcessExecutionPlan.createC(Vector(program), Map.empty))
        When("the runtime reads Home off or an existing definition without a grant")
        val off = _take(PackagedProcessExecutionConfiguration.admitC(Some(original),
          _bindings(root, Vector(ConfigurationOrigin.Home -> false, ConfigurationOrigin.Home -> true)),
          Some(descriptor), repositories, node, Vector(root), root)).get
        val on = _take(PackagedProcessExecutionConfiguration.admitC(Some(denied),
          _bindings(root, Vector(ConfigurationOrigin.Home -> true)),
          Some(descriptor), repositories, node, Vector(root), root)).get
        Then("neither configuration gives the importing component execution authority")
        _resolve(off, _consumer).isSuccess shouldBe false
        _resolve(on, _consumer).isSuccess shouldBe false
      }
    }

    "refuse project-only enablement and an archive outside the installed repository" in {
      _fixture { (root, descriptor, repositories, node) =>
        Given("provider and consumer CARs with fixed program definitions")
        When("enablement comes from Project or the files are outside the trusted repository")
        val project = PackagedProcessExecutionConfiguration.admitC(None,
          _bindings(root, Vector(ConfigurationOrigin.Project -> true)), Some(descriptor), repositories, node, Vector(root), root)
        val outside = PackagedProcessExecutionConfiguration.admitC(None,
          _bindings(root, Vector(ConfigurationOrigin.Home -> true)), Some(descriptor), repositories, node, Vector(root.resolve("other")), root)
        Then("neither configuration mounts a process plan")
        _take(project) shouldBe None
        _take(outside) shouldBe None
      }
    }

    "preserve another program when a Home-enabled executable is not available" in {
      _fixture { (root, descriptor, repositories, node) =>
        Given("another already-granted host program and Home pointing to a missing file")
        val name = "other-process"
        val other = _take(RuntimeProcessExecutionPlanCodec.decodePackagedProgramsC(
          _programs.replace("fixture-process", name), Set(name), Map("BRIDGE" -> "/usr/bin/true"),
          Map("TOOL" -> "/usr/bin/true"), Map.empty)).head
        val initial = _take(RuntimeProcessExecutionPlan.createC(Vector(other),
          Map(_consumer -> Vector(ProcessExecutionGrant(other.capability)))))
        When("the installed program group cannot be initialized")
        val plan = _take(PackagedProcessExecutionConfiguration.admitC(Some(initial),
          _bindings(root, Vector(ConfigurationOrigin.Home -> true), root.resolve("missing").toString),
          Some(descriptor), repositories, node, Vector(root), root)).get
        Then("another program keeps its grant and the optional group is unavailable")
        _resolve(plan, _consumer, other.capability).isSuccess shouldBe true
        _resolve(plan, _consumer).isSuccess shouldBe false
      }
    }

    "withhold grants when two component instances share the importing ComponentId" in {
      _fixture { (root, descriptor, repositories, node) =>
        Given("a selected consumer and a sibling with the same component identity")
        val sibling = descriptor.componentBindings.find(_.componentId.contains(_consumer)).get.copy(instance = Some("other"))
        val ambiguous = descriptor.copy(componentBindings = descriptor.componentBindings :+ sibling)
        When("the operator opts into the installed provider")
        val plan = _take(PackagedProcessExecutionConfiguration.admitC(None,
          _bindings(root, Vector(ConfigurationOrigin.Home -> true)), Some(ambiguous), repositories, node,
          Vector(root), root))
        Then("the existing ComponentId-wide scope cannot acquire an automatic grant")
        plan shouldBe None
        Given("a matching legacy grant and Home explicitly disabling the group")
        val program = _take(RuntimeProcessExecutionPlanCodec.decodePackagedProgramsC(_programs,
          Set(_capability.value), Map("BRIDGE" -> "/usr/bin/true"), Map("TOOL" -> "/usr/bin/true"), Map.empty)).head
        val legacy = _take(RuntimeProcessExecutionPlan.createC(Vector(program),
          Map(_consumer -> Vector(ProcessExecutionGrant(_capability)))))
        When("CNCF applies the operator's disablement in the same ambiguous assembly")
        val off = _take(PackagedProcessExecutionConfiguration.admitC(Some(legacy),
          _bindings(root, Vector(ConfigurationOrigin.Home -> false)), Some(ambiguous), repositories, node,
          Vector(root), root)).get
        Then("the legacy capability is no longer available to that ComponentId")
        _resolve(off, _consumer).isSuccess shouldBe false
      }
    }

    "withhold grants when an earlier component archive overrides the assembly's root CAR" in {
      _fixture { (root, descriptor, repositories, node) =>
        Given("a selected assembly descriptor and an earlier archive of the same consumer and release")
        val shadow = root.resolve("shadow.car")
        Using.resource(new ZipOutputStream(Files.newOutputStream(shadow))) { zip =>
          val replacement = """{"schemaVersion":3,"component":{"namespace":"org.example","id":"Consumer","version":"1.0.0"}}"""
          _entry(zip, "component-descriptor.json", replacement.getBytes(UTF_8))
        }
        val shadowrepository = ComponentRepository.ComponentFileRepository.Specification(shadow)
        When("the existing repository order selects the earlier archive")
        val plan = _take(PackagedProcessExecutionConfiguration.admitC(None,
          _bindings(root, Vector(ConfigurationOrigin.Home -> true)), Some(descriptor),
          shadowrepository +: repositories, node, Vector(root), root))
        Then("the assembly descriptor's CAR cannot grant to that selected replacement")
        plan shouldBe None
      }
    }
  }

  private def _take[A](value: Consequence[A]): A = value match {
    case Consequence.Success(result) => result
    case Consequence.Failure(reason) => fail(reason.show)
  }

  private def _resolve(plan: RuntimeProcessExecutionPlan, owner: ComponentId,
    capability: ProcessCapabilityId = _capability): Consequence[ResolvedProcessExecution] = {
    val fixture = GitExecutionSpecSupport.create(component = owner)
    try {
      val scope = GitExecutionSpecSupport.contextFor(fixture.root, Some(fixture.workspace), Some(plan.admission),
        fixture.profile.driver, owner).cncfCore.scope
      ProcessExecutionAdmission.resolveC(scope, ProcessExecutionRequest(capability))
    } finally fixture.close()
  }

  private def _bindings(root: Path, entries: Vector[(ConfigurationOrigin, Boolean)],
    executable: String = "/usr/bin/true"): ConfigurationBindingCollection[CncfConfigurationTarget] = {
    val selected = _take(SubsystemInstanceId.default("application"))
    val sources = entries.zipWithIndex.map { case ((origin, enabled), index) =>
      val home = if (index == 0 && origin == ConfigurationOrigin.Home) root else root.resolve(s"alternate-$index")
      val path = Files.createDirectories(home.resolve(".textus")).resolve("config.json")
      val key = CncfConfigurationParameterCatalog.PACKAGED_PROCESS_PROGRAMS_KEY
      Files.writeString(path, s"""{"$key":{"org.example.Provider":{"tools":{
        "enabled":$enabled,"paths":{"TOOL":"$executable"}
      }}}}""", UTF_8)
      ConfigurationSource.File(origin = origin, path = path,
        rank = (if (origin == ConfigurationOrigin.Home) ConfigurationSource.Rank.Home else ConfigurationSource.Rank.Project) + index,
        loader = new RuntimeFileConfigLoader)
    }
    val snapshot = _take((new DefaultConfigurationResolver).resolveSnapshot(sources))
    _take(CncfRuntimeConfigurationProjection.forSubsystem(snapshot, selected))
  }

  private val _programs =
    """[{"capability":"fixture-process","identity":"fixture-process","executable":"${BRIDGE}",
      |"fixedArguments":["--tool","${TOOL}"],"argumentTemplates":[[]],
      |"limits":{"launchTimeoutMillis":1000,"executionTimeoutMillis":1000,"terminationGraceMillis":1000,
      |"stdinBytes":64,"stdoutBytes":64,"stderrBytes":64,"argumentCount":8,"argumentBytes":4096,
      |"artifactCount":1,"artifactBytes":1,"workAreaBytes":1024},
      |"environment":{},"allowedArtifacts":[],"allowedInputFiles":{},"allowsWorkingDirectory":false}]""".stripMargin

  private def _fixture(run: (Path, GenericSubsystemDescriptor, Vector[ComponentRepository.Specification], SystemNode) => Unit): Unit = {
    val root = Files.createTempDirectory("packaged-process-fixture-")
    val consumer = root.resolve("consumer.car")
    val provider = root.resolve("provider.car")
    val node = SystemNode.create()
    try {
      val jar = new ByteArrayOutputStream
      Using.resource(new ZipOutputStream(jar)) { zip =>
        _entry(zip, "META-INF/fixture/programs.json", _programs.getBytes(UTF_8))
        _entry(zip, "META-INF/fixture/program", "#!/bin/sh\nexit 0\n".getBytes(UTF_8))
      }
      val assembly = "subsystem: application\ncomponents:\n" +
        "  - namespace: org.example\n    id: Consumer\n    version: 1.0.0\n" +
        "  - namespace: org.example\n    id: Provider\n    version: 1.0.0\n"
      Using.resource(new ZipOutputStream(Files.newOutputStream(consumer))) { zip =>
        val descriptor = """{"schemaVersion":3,"component":{"namespace":"org.example","id":"Consumer","version":"1.0.0"},
          |"extensionBindings":{"processProgramImports":[{"provider":"org.example.Provider","group":"tools",
          |"capabilities":["fixture-process"]}]}}""".stripMargin
        _entry(zip, "component-descriptor.json", descriptor.getBytes(UTF_8))
        _entry(zip, "assembly-descriptor.yaml", assembly.getBytes(UTF_8))
      }
      Using.resource(new ZipOutputStream(Files.newOutputStream(provider))) { zip =>
        val descriptor = """{"schemaVersion":3,"component":{"namespace":"org.example","id":"Provider","version":"1.0.0"},
          |"extensionBindings":{"processProgramExports":{"tools":{"programsResource":"META-INF/fixture/programs.json",
          |"executables":{"BRIDGE":"META-INF/fixture/program"}}}}}""".stripMargin
        _entry(zip, "component-descriptor.json", descriptor.getBytes(UTF_8))
        _entry(zip, "component/main.jar", jar.toByteArray)
      }
      run(root, _take(GenericSubsystemDescriptor.loadComponentArchive(consumer)),
        Vector(consumer, provider).map(ComponentRepository.ComponentFileRepository.Specification.apply), node)
    } finally {
      node.shutdownC()
      Using.resource(Files.walk(root))(_.iterator().asScala.toVector.reverse.foreach(Files.deleteIfExists(_)))
    }
  }

  private def _entry(zip: ZipOutputStream, name: String, bytes: Array[Byte]): Unit = {
    zip.putNextEntry(new ZipEntry(name))
    zip.write(bytes)
    zip.closeEntry()
  }
}
