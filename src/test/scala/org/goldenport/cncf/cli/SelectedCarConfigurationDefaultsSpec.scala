package org.goldenport.cncf.cli

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.zip.{ZipEntry, ZipOutputStream}
import scala.util.Using
import org.goldenport.Consequence
import org.goldenport.configuration.*
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.config.*
import org.goldenport.cncf.processexecution.{GitExecutionSpecSupport, PackagedScalaToolUnavailable, ProcessCapabilityId, ProcessExecutionAdmission, ProcessExecutionRequest, RuntimeProcessExecutionPlanDeclarationCodec}
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.event.*
import org.goldenport.cncf.subsystem.*
import org.goldenport.record.Record
import org.simplemodeling.model.datatype.EntityCollectionId
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Selected CAR defaults are ordinary source provenance, not a copied-file seal.
  * @since Oct. 27, 2026
  * @version Nov. 16, 2026
  */
final class SelectedCarConfigurationDefaultsSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private def _take[A](value: Consequence[A]): A = value match {
    case Consequence.Success(result) => result
    case other => fail(s"CAR defaults failed: $other")
  }
  private val _selected = _take(SubsystemInstanceId.default("application"))
  private val _owner = ComponentId("org.example.Application")
  private val _storage_key = CncfConfigurationParameterCatalog.SUBSYSTEM_STORAGE_PLAN_KEY
  private val _process_key = CncfConfigurationParameterCatalog.SUBSYSTEM_PROCESS_EXECUTION_PLAN_KEY
  private def _collection(name: String) = DataStore.CollectionId.EntityStore(EntityCollectionId("test", "defaults", name))
  private val _persistence = _take(EventStorePersistenceDeclaration.createC("events", _collection("cursor"),
    _collection("events"), _collection("index"), Vector(EventStorePersistenceDeclaration.WorkflowGrant(
      _owner, "workflow", _collection("instances"), _collection("continuations")))))
  private val _policy = _take(EventPersistencePolicy.createC("v1", Vector(
    EventPersistencePolicy.Rule(EventTypeId("retained"), EventPersistencePolicy.Mode.Persist))))
  private val _storage = _take(SubsystemStoragePlanCodec.encode(_take(SubsystemStoragePlan.createC(_policy, _persistence, None))))
    .asInstanceOf[ConfigurationValue.StringValue].value
  private val _process = """{"schema":"cncf.runtime-process-execution.v1","programs":[],"grants":[]}"""
  private val _values = Map(_storage_key -> _storage, _process_key -> _process,
    "application.path" -> "${runtime.root}/state", "application.json" -> """{"path":"${runtime.root}/input"}""")
  private def _with_car[A](run: GenericSubsystemDescriptor => A): A = {
    val path = Files.createTempFile("selected-car-defaults-", ".car")
    try {
      Using.resource(new ZipOutputStream(Files.newOutputStream(path))) { zip =>
        val descriptor = """{"schemaVersion":3,"component":{"namespace":"org.example","id":"Application","version":"0.1.0"}}"""
        val assembly = "subsystem: application\ncomponents:\n  - namespace: org.example\n    id: Application\n    version: 0.1.0\nconfig:\n" + _values.toVector.sortBy(_._1)
          .map((key,value) => s"  $key: '${value.replace("'", "''")}'\n").mkString
        Vector("component-descriptor.json" -> descriptor, "assembly-descriptor.yaml" -> assembly).foreach { (name,text) =>
          zip.putNextEntry(new ZipEntry(name)); zip.write(text.getBytes(UTF_8)); zip.closeEntry()
        }
      }
      run(_take(GenericSubsystemDescriptor.loadComponentArchive(path)))
    } finally Files.deleteIfExists(path)
  }
  private def _with_scala_tools_car(run: GenericSubsystemDescriptor => Unit,
    recipes: String = """["metals-path-v1","scalafix-preview-path-v1"]""",
    archiveId: String = "SmWorkflow", components: Vector[String] = Vector("SmWorkflow")): Unit = {
    val path = Files.createTempFile("selected-scala-tool-defaults-", ".car")
    val key = CncfConfigurationParameterCatalog.PACKAGED_SCALA_TOOLS_KEY
    try {
      val jar = new java.io.ByteArrayOutputStream
      Using.resource(new ZipOutputStream(jar)) { zip =>
        Vector("META-INF/sm-workflow/sm-workflow-metals-bridge.py",
          "META-INF/sm-workflow-runtime/sm-workflow-scala-tool-bridge.py").foreach { name =>
          zip.putNextEntry(new ZipEntry(name))
          zip.write("pass\n".getBytes(UTF_8))
          zip.closeEntry()
        }
      }
      Using.resource(new ZipOutputStream(Files.newOutputStream(path))) { zip =>
        zip.putNextEntry(new ZipEntry("component/main.jar"))
        zip.write(jar.toByteArray)
        zip.closeEntry()
        val descriptor = s"""{"schemaVersion":3,"component":{"namespace":"org.simplemodeling.textus","id":"$archiveId","version":"0.1.0"}}"""
        val bindings = components.map(id => s"  - namespace: org.simplemodeling.textus\n    id: $id\n    version: 0.1.0\n")
        val assembly = "subsystem: application\ncomponents:\n" + bindings.mkString +
          "config:\n" + s"  $key: '$recipes'\n" +
          s"  ${_process_key}: '${_process}'\n"
        Vector("component-descriptor.json" -> descriptor, "assembly-descriptor.yaml" -> assembly).foreach { (name, text) =>
          zip.putNextEntry(new ZipEntry(name))
          zip.write(text.getBytes(UTF_8))
          zip.closeEntry()
        }
      }
      run(_take(GenericSubsystemDescriptor.loadComponentArchive(path)))
    } finally Files.deleteIfExists(path)
  }

  private def _bindings(descriptor: GenericSubsystemDescriptor) = {
    val candidates = _take(CncfDiscoveredAssemblyConfigurationProjection.candidates(Map.empty, None, Some(descriptor), _selected))
    val context = _take(CncfConfigurationResolutionContext.forSubsystem(_selected))
    _take(ConfigurationBindingResolver.resolve(candidates, context.generic))
  }
  private def _empty_snapshot = _take(ConfigurationResolver.default.resolveSnapshot(Vector.empty))

  "Selected CAR configuration defaults" should {
    "admit optional missing Scala tools from the selected SmWorkflow CAR without dropping its process plan" in
      _with_scala_tools_car { descriptor =>
        Given("a CAR with a valid fixed recipe list and an ordinary process plan")
        val bindings = _bindings(descriptor)
        When("preflight uses a launcher PATH without Scala tool executables")
        val admission = SubsystemProcessExecutionConfiguration.admitWithPackagedScalaToolsC(
          bindings, _selected, 1048576, Some(descriptor), "")
        Then("it retains Process Execution with the original plan and the selected component recipes")
        _take(admission).get.schemaVersion shouldBe "cncf.runtime-process-execution.v1"
        _take(admission).get.programs shouldBe empty
      }

    "keep a surviving CAR recipe declaration when assembly and file plans are explicitly configured" in
      _with_scala_tools_car { descriptor =>
        Given("an external assembly override and an explicit file plan with a Metals program and grant")
        val merged = _take(GenericSubsystemDescriptor.applyAssemblyOverrideC(descriptor,
          GenericSubsystemAssemblyDescriptorSource(Record.data("version" -> "0.1.0"), "external",
            Some(descriptor.path.resolveSibling(".textus/assembly.yaml")))))
        val owner = "org.simplemodeling.textus.SmWorkflow"
        val program = """{"capability":"sm-workflow-metals","identity":"existing-metals","executable":"/usr/bin/true","fixedArguments":[],"argumentTemplates":[[]],"limits":{"launchTimeoutMillis":1000,"executionTimeoutMillis":1000,"terminationGraceMillis":1000,"stdinBytes":64,"stdoutBytes":64,"stderrBytes":64,"argumentCount":8,"argumentBytes":1024,"artifactCount":1,"artifactBytes":1,"workAreaBytes":1024},"environment":{},"allowedArtifacts":[],"allowedInputFiles":{},"allowsWorkingDirectory":false}"""
        val plan = s"""{"schema":"cncf.runtime-process-execution.v1","programs":[$program],"grants":[{"componentId":"$owner","capabilities":["sm-workflow-metals"]}]}"""
        val field = ConfigurationDocument.Field(_process_key, ConfigurationDocument.Scalar(ConfigurationValue.StringValue(plan)))
        val file = _take(ConfigurationSourceAdmission.create[ConfigurationDocument](ConfigurationOrigin.Project,
          "project", ".textus/config.json", 10, "project", () => Consequence.success(
            ConfigurationDocument.Object(Vector(field))), Some("file")))
        val target = _take(CncfConfigurationTarget.SubsystemInstance.create(_selected))
        val explicit = _take(CncfConfigurationCandidateDecoder.decodeCatalog(Vector(
          CncfConfigurationDocumentBatch(new CncfConfigurationDocumentLocation.SubsystemInstance(target), file))))
        val car = _take(CncfDiscoveredAssemblyConfigurationProjection.candidates(Map.empty, None, Some(merged), _selected))
        val candidates = _take(ConfigurationBindingCandidates.from(car.bindings ++ explicit.bindings))
        val context = _take(CncfConfigurationResolutionContext.forSubsystem(_selected))
        val bindings = _take(ConfigurationBindingResolver.resolve(candidates, context.generic))
        When("the configured host admits its effective commands without an installed PATH tool")
        val admitted = _take(SubsystemProcessExecutionConfiguration.admitWithPackagedScalaToolsC(
          bindings, _selected, 1048576, Some(merged), "")).get
        Then("the unrelated external assembly preserves CAR provenance and the file program and grant stay authoritative")
        admitted.programs.map(_.safeProgramIdentity) shouldBe Vector("existing-metals")
        admitted.grants.values.flatten.map(_.capability.value).toVector shouldBe Vector("sm-workflow-metals")
        val fixture = GitExecutionSpecSupport.create(component = ComponentId(owner))
        try {
          val selected = GitExecutionSpecSupport.contextFor(fixture.root, Some(fixture.workspace), Some(admitted.admission),
            fixture.profile.driver, ComponentId(owner)).cncfCore.scope
          def _resolve_(name: String) = ProcessExecutionAdmission.resolveC(selected,
            ProcessExecutionRequest(_take(ProcessCapabilityId.parseC(name))))
          _take(_resolve_("sm-workflow-metals")).definition.safeProgramIdentity shouldBe "existing-metals"
          _resolve_("sm-workflow-scalafix-preview") match {
            case Consequence.Failure(reason) => PackagedScalaToolUnavailable.missingExecutable(reason) shouldBe Some("python3")
            case _ => fail("The missing packaged sibling must be distinguishable from a grant denial")
          }
        } finally fixture.close()
      }

    "use the CAR's canonical owner independently of the assembly component order" in {
      Given("a foreign CAR listing SmWorkflow first and a SmWorkflow CAR listing its dependency first")
      _with_scala_tools_car(descriptor => {
        When("the foreign CAR's recipes are admitted")
        val result = SubsystemProcessExecutionConfiguration.admitWithPackagedScalaToolsC(
          _bindings(descriptor), _selected, 1048576, Some(descriptor), "")
        Then("the foreign CAR cannot opt in")
        result.isFaillure shouldBe true
      }, archiveId = "OtherTool", components = Vector("SmWorkflow", "OtherTool"))
      _with_scala_tools_car(descriptor => {
        When("the SmWorkflow CAR's recipes are admitted")
        val result = SubsystemProcessExecutionConfiguration.admitWithPackagedScalaToolsC(
          _bindings(descriptor), _selected, 1048576, Some(descriptor), "")
        Then("the dependent component's position does not block the selected CAR")
        _take(result).get.schemaVersion shouldBe "cncf.runtime-process-execution.v1"
      }, components = Vector("OtherTool", "SmWorkflow"))
    }

    "refuse a stale recipe list after same-release CAR replacement" in _with_scala_tools_car { descriptor =>
      Given("a retained descriptor from the initially selected CAR")
      val bindings = _bindings(descriptor)
      _with_scala_tools_car(replacement => {
        When("the same component and release is replaced by a CAR disabling discovery before admission")
        Files.copy(replacement.path, descriptor.path, StandardCopyOption.REPLACE_EXISTING)
        val result = SubsystemProcessExecutionConfiguration.admitWithPackagedScalaToolsC(
          bindings, _selected, 1048576, Some(descriptor), "")
        Then("the unpinned stale selector cannot authorize the replacement CAR")
        result.isFaillure shouldBe true
      }, "[]")
    }

    "refuse external opt-in and allow an explicit empty recipe override" in _with_scala_tools_car { descriptor =>
      Given("a selected SmWorkflow CAR and an external assembly override")
      val key = CncfConfigurationParameterCatalog.PACKAGED_SCALA_TOOLS_KEY
      def _override_(value: String) = _take(GenericSubsystemDescriptor.applyAssemblyOverrideC(descriptor,
        GenericSubsystemAssemblyDescriptorSource(Record.data("config" -> Record.data(key -> value)), "external")))
      val external = _override_("""["metals-path-v1"]""")
      val disabled = _override_("[]")
      When("the same selected subsystem attempts to interpret the override")
      val unsafe = SubsystemProcessExecutionConfiguration.admitWithPackagedScalaToolsC(
        _bindings(external), _selected, 1048576, Some(external), "")
      val retained = SubsystemProcessExecutionConfiguration.admitWithPackagedScalaToolsC(
        _bindings(disabled), _selected, 1048576, Some(disabled), "")
      Then("external configuration cannot grant a packaged recipe, but can disable discovery")
      unsafe.isFaillure shouldBe true
      _take(retained).get.admission.packagedScalaToolExclusions shouldBe empty
    }

    "roundtrip the catalog's parsed process declaration before selected runtime admission" in _with_car { descriptor =>
      Given("a selected CAR whose catalog value is declaration data")
      val result = _bindings(descriptor)
      val declaration = _take(result.binding(CncfConfigurationParameterCatalog.subsystemProcessExecutionPlan)).get.value
      When("the catalog declaration codec re-encodes and decodes the value")
      val encoded = _take(RuntimeProcessExecutionPlanDeclarationCodec.encode(declaration))
      val restored = _take(RuntimeProcessExecutionPlanDeclarationCodec.decode(encoded))
      Then("the private catalog remains roundtrippable without carrying an admitted runtime plan")
      restored.schemaVersion shouldBe "cncf.runtime-process-execution.v1"
      restored.programs shouldBe empty
      encoded shouldBe ConfigurationValue.StringValue(_process)
    }

    "preserve packaged defaults through ordinary runtime resolution and final descriptor admission" in _with_car { descriptor =>
      Given("a selected CAR and an actual runtime root with no user configuration")
      val configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
      val root = Path.of("/tmp/defaults-runtime")
      val policy = RepositoryBootstrapPolicy(componentFiles = Vector(descriptor.path.toString),
        baseDirectory = root, defaultRepositoriesEnabled = false)
      When("the normal runtime resolves and admits its selected descriptor")
      val resolved = _take(GenericSubsystemFactory.runtimeResolveDescriptorC(configuration, Some(policy))).get
      val admitted = _take(GenericSubsystemFactory.runtimeAdmitDescriptorC(resolved, configuration, Some(policy)))
      Then("the CAR's own assembly is not mistaken for an external override and its root is resolved")
      admitted.componentDefaultSources.keySet should contain(_storage_key)
      admitted.config("application.path") shouldBe root.resolve("state").toString
      _take(SubsystemStorageConfiguration.admitC(_bindings(admitted), _selected, _empty_snapshot)).nonEmpty shouldBe true
      _take(SubsystemProcessExecutionConfiguration.admitC(_bindings(admitted), _selected)).nonEmpty shouldBe true
    }

    "admit its storage and process declarations for the selected Subsystem" in _with_car { descriptor =>
      Given("an actual selected CAR containing its own standard declarations and no user file")
      When("ordinary discovery projects and admits its typed configuration")
      val result = _bindings(descriptor)
      val stored = _take(SubsystemStorageConfiguration.admitC(result, _selected, _empty_snapshot)).get
      val commands = _take(SubsystemProcessExecutionConfiguration.admitC(result, _selected)).get
      Then("CAR provenance is preserved and no second file snapshot is required")
      stored.binding.provenance.origin shouldBe ConfigurationOrigin.Resource
      stored.binding.provenance.sourceType shouldBe Some("component-car-defaults")
      _take(SubsystemStoragePlanCodec.encode(stored.binding.value)) shouldBe ConfigurationValue.StringValue(_storage)
      commands.programs shouldBe empty
    }

    "keep external assembly overrides separate from CAR-owned defaults" in _with_car { descriptor =>
      Given("a CAR and an external assembly overriding its process declaration")
      val source = GenericSubsystemAssemblyDescriptorSource(Record.data("config" -> Record.data(_process_key -> _process)), "external")
      When("normal assembly merging and typed projection run")
      val merged = _take(GenericSubsystemDescriptor.applyAssemblyOverrideC(descriptor, source))
      val result = _bindings(merged)
      Then("the override retains ordinary assembly provenance while untouched CAR storage is admitted")
      merged.componentDefaultSources.contains(_process_key) shouldBe false
      _take(result.binding(CncfConfigurationParameterCatalog.subsystemProcessExecutionPlan)).get
        .provenance.sourceType shouldBe Some("assembly-descriptor")
      SubsystemProcessExecutionConfiguration.admitC(result, _selected).isSuccess shouldBe false
      _take(SubsystemStorageConfiguration.admitC(result, _selected, _empty_snapshot)).nonEmpty shouldBe true
    }

    "derive paths from RuntimeRoot only for surviving CAR defaults" in _with_car { descriptor =>
      Given("CAR path templates and an explicit descriptor overriding one path")
      val overrideDescriptor = GenericSubsystemDescriptor(Path.of("external.yaml"), "application",
        config = Map("application.path" -> "${runtime.root}/explicit"))
      val merged = GenericSubsystemDescriptor.mergeComponentDefaults(descriptor, overrideDescriptor)
      val root = Path.of("/tmp/runtime root \"quoted\"")
      When("the owning runtime resolves its effective descriptor defaults")
      val resolved = merged.withComponentDefaultRuntimeRoot(root)
      Then("explicit values stay literal and JSON paths remain valid even for quoted root names")
      resolved.config("application.path") shouldBe "${runtime.root}/explicit"
      io.circe.parser.parse(resolved.config("application.json")).toOption.get.hcursor
        .get[String]("path").toOption.get shouldBe root.resolve("input").toString
      resolved.configuration.values("application.json") shouldBe ConfigurationValue.StringValue(resolved.config("application.json"))
    }

    "retain selected-Subsystem scope for CAR storage and process defaults" in _with_car { descriptor =>
      Given("CAR defaults projected for one selected Subsystem")
      val result = _bindings(descriptor)
      val other = _take(SubsystemInstanceId.default("other"))
      When("another Subsystem tries to use those bindings")
      val stored = SubsystemStorageConfiguration.admitC(result, other, _empty_snapshot)
      val commands = SubsystemProcessExecutionConfiguration.admitC(result, other)
      Then("neither accepts a different owning Subsystem")
      stored.isSuccess shouldBe false
      commands.isSuccess shouldBe false
    }
  }
}
