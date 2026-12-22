package org.goldenport.cncf.processexecution

import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import org.goldenport.cncf.context.IdGenerationContext
import org.goldenport.Consequence
import org.goldenport.cncf.resource.{
  ResourceTreeAccess,
  ResourceTreeEntry,
  ResourceTreeLimits,
  ResourceTreeReference
}
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * Executable specification for Phase 34 Process Execution capability admission
 * and runtime-owned program-policy models.
 *
 * @since   Jul. 17, 2026
 *  version Jul. 22, 2026
 *  version Nov.  2, 2026
 * @version Dec. 21, 2026
 * @author  ASAMI, Tomoharu
 */
final class ProcessExecutionModelSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _capabilities =
    Gen.nonEmptyListOf(Gen.alphaLowerChar).map(_.mkString.take(24))

  "Process execution identity" should {
    "round-trip allocated IDs and keep legacy UUIDs separate from launch identities" in {
      Given("a context generator in a fixed namespace and a supplied instant")
      val time = Instant.ofEpochMilli(1767225600123L)
      val ids = Vector.fill(3)(ProcessExecutionId.generateC(time, _id_generation).toOption.get)
      When("the issued IDs are parsed from their canonical string values")
      Then("kind, timestamp and namespace round-trip without replacing any execution key")
      ids.distinct shouldBe ids
      ids.foreach { id =>
        id.parts.kind shouldBe "process_execution"
        id.parts.timestamp shouldBe time
        id.parts.major shouldBe IdGenerationContext.DEFAULT_NAMESPACE.major
        ProcessExecutionId.parseC(id.value).toOption shouldBe Some(id)
        StoredProcessExecutionId.parseC(id.value).toOption shouldBe Some(id)
      }
      val value = ids.head.value
      Vector(value.replace("process_execution", "job"), value + "/.", value + "A", value + "-",
        value.replace("-1767225600123-", "-01767225600123-"), value + "_".repeat(256)).foreach { unsafe =>
        StoredProcessExecutionId.parseC(unsafe).isFaillure shouldBe true
      }
      val uuid = "a1b2c3d4-e5f6-4789-abcd-0123456789ab"
      StoredProcessExecutionId.parseC(uuid).toOption.get shouldBe a[StoredProcessExecutionId.LegacyUuid]
      ProcessExecutionId.parseC(uuid).isFaillure shouldBe true
    }
  }

  "Process Execution completion storage" should {
    "withhold the terminal record until both streams have been written" in {
      val base = Files.createDirectories(Path.of("target", "process-completion-model-spec"))
      val root = Files.createTempDirectory(base, "case-").toAbsolutePath
      val cleanup = new ProcessExecutionWorkArea(root)
      val owner = ProcessExecutionOwner("fixture@default", "User", "principal")
      val storepath = root.resolve("store")
      val store = new ProcessExecutionCompletionStore(storepath)
      val id = _execution_id()
      val directory = store.recordDirectoryC(owner, id).toOption.getOrElse(fail("Expected a valid completion directory"))
      val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
      val stdout = Vector[Byte](0, -1, 13, 10)
      val stderr = Vector[Byte](2, 0, -127)
      val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(0),
        ProcessExecutionCapture(stdout, stdout.size.toLong, truncated = false),
        ProcessExecutionCapture(stderr, stderr.size.toLong, truncated = false),
        Vector.empty, 11L, "model-fixture")
      try {
        store.lookupC(owner, id, _empty_codec).toOption shouldBe Some(ProcessCompletionState.Absent)
        Files.createDirectories(directory, mode)
        store.lookupC(owner, id, _empty_codec).toOption shouldBe Some(ProcessCompletionState.Unfinished)
        Files.createDirectory(directory.resolve("stderr"), mode)
        store.saveC(owner, id, process, None, _empty_codec).isFaillure shouldBe true
        Files.readAllBytes(directory.resolve("stdout")).toVector shouldBe stdout
        Files.exists(directory.resolve("terminal.json")) shouldBe false
        Files.delete(directory.resolve("stderr"))
        store.lookupC(owner, id, _empty_codec).toOption shouldBe Some(ProcessCompletionState.Partial(None))

        val complete = _execution_id()
        val status = store.saveC(owner, complete, process, None, _empty_codec).toOption.get
        val result = status match {
          case ProcessCompletionState.Completed(value) => value
          case other => fail(s"Expected a terminal record: $other")
        }
        val reopened = new ProcessExecutionCompletionStore(storepath)
        reopened.lookupC(owner, complete, _empty_codec).toOption shouldBe Some(status)
        reopened.readRangeC(owner, result.stdout.reference, 0L, 4).toOption shouldBe Some(ProcessOutputRange.Bytes(stdout))
        reopened.readRangeC(owner, result.stderr.reference, 1L, 3).toOption shouldBe Some(ProcessOutputRange.Bytes(stderr.drop(1)))
        reopened.readRangeC(owner, result.stderr.reference, 3L, 1).toOption shouldBe Some(ProcessOutputRange.Bytes(Vector.empty))
        reopened.readRangeC(owner, result.stderr.reference, 4L, 1).toOption shouldBe
          Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Mismatch))
        reopened.readRangeC(owner, result.stdout.reference, -1L, 1).isFaillure shouldBe true
        reopened.readRangeC(owner, result.stdout.reference, 0L, 0).isFaillure shouldBe true
      } finally cleanup.close()
    }

    "separate private creation modes from the rights needed to read and write" in {
      Given("a store with distinct read and write fixtures below a private test directory")
      val base = Files.createDirectories(Path.of("target", "process-completion-model-spec"))
      val root = Files.createTempDirectory(base, "access-").toAbsolutePath
      val cleanup = new ProcessExecutionWorkArea(root)
      val owner = ProcessExecutionOwner("fixture@default", "User", "principal")
      val storepath = root.resolve("store")
      val store = new ProcessExecutionCompletionStore(storepath)
      val id = _execution_id()
      val writer = _execution_id()
      val directory = store.recordDirectoryC(owner, id).toOption.get
      val writable = store.recordDirectoryC(owner, writer).toOption.get
      val capture = ProcessExecutionCapture(Vector[Byte](3, 4, 5), 3L, truncated = false)
      val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(0), capture, capture,
        Vector.empty, 11L, "model-fixture")
      val dirs = Vector(storepath, directory.getParent, directory)
      val files = Vector("terminal.json", "stdout", "stderr").map(directory.resolve(_))
      try {
        val status = store.saveC(owner, id, process, None, _empty_codec).toOption.get
        val result = status match {
          case ProcessCompletionState.Completed(value) => value
          case other => fail(s"Expected completion: $other")
        }
        Then("newly written directory and file entries are private by default")
        dirs.map(path => PosixFilePermissions.toString(Files.getPosixFilePermissions(path))).distinct shouldBe Vector("rwx------")
        files.map(path => PosixFilePermissions.toString(Files.getPosixFilePermissions(path))).distinct shouldBe Vector("rw-------")

        When("the terminal and both streams are read-only under private read and traverse directories")
        dirs.foreach(path => _set_mode(path, "r-x------"))
        files.foreach(path => _set_mode(path, "r--------"))
        val reference = result.stdout.reference
        Then("lookup and range reads succeed without write permissions")
        store.lookupC(owner, id, _empty_codec).toOption shouldBe Some(status)
        store.readRangeC(owner, reference, 1L, 2).toOption shouldBe Some(ProcessOutputRange.Bytes(Vector[Byte](4, 5)))
        store.saveC(owner, writer, process, None, _empty_codec).isFaillure shouldBe true
        Files.exists(writable) shouldBe false
        _set_mode(writable.getParent, "rwx------")
        _set_mode(directory, "rwx------")
        Files.createDirectory(writable, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val existing = Files.createFile(writable.resolve("stdout"))
        _set_mode(existing, "r--------")
        store.saveC(owner, writer, process, None, _empty_codec).isFaillure shouldBe true
        Files.exists(writable.resolve("terminal.json")) shouldBe false
        _set_mode(existing, "-w-------")
        _set_mode(writable, "-wx------")
        store.saveC(owner, writer, process, None, _empty_codec).toOption.get shouldBe a[ProcessCompletionState.Completed[?]]
        _set_mode(writable, "rwx------")
        store.lookupC(owner, writer, _empty_codec).toOption shouldBe Some(ProcessCompletionState.Unreadable)
        _set_mode(existing, "rw-------")
        store.lookupC(owner, writer, _empty_codec).toOption.get shouldBe a[ProcessCompletionState.Completed[?]]

        When("a managed path lacks required owner rights or grants group or other access")
        Then("both lookup and selected ranges refuse access")
        val denied = Some(ProcessCompletionState.Unreadable)
        val unavailable = Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Unreadable))
        Vector("r--------", "--x------", "r-xr-x---", "r-x-----x").foreach { mode =>
          _set_mode(directory, mode)
          store.lookupC(owner, id, _empty_codec).toOption shouldBe denied
          store.readRangeC(owner, reference, 0L, 1).toOption shouldBe unavailable
        }
        _set_mode(directory, "rwx------")
        Vector("-w-------", "r--r-----", "r-----r--").foreach { mode =>
          _set_mode(directory.resolve("stdout"), mode)
          store.lookupC(owner, id, _empty_codec).toOption shouldBe denied
          store.readRangeC(owner, reference, 0L, 1).toOption shouldBe unavailable
        }
      } finally {
        dirs.filter(Files.isDirectory(_)).foreach(path => _set_mode(path, "rwx------"))
        if (Files.isDirectory(writable)) _set_mode(writable, "rwx------")
        cleanup.close()
      }
    }

    "refuse links in the managed directory and stream paths" in {
      Given("a complete record and an ordinary file with the same bytes outside its stream paths")
      val base = Files.createDirectories(Path.of("target", "process-completion-model-spec"))
      val root = Files.createTempDirectory(base, "links-").toAbsolutePath
      val cleanup = new ProcessExecutionWorkArea(root)
      val owner = ProcessExecutionOwner("fixture@default", "User", "principal")
      val store = new ProcessExecutionCompletionStore(root.resolve("store"))
      val id = _execution_id()
      val capture = ProcessExecutionCapture(Vector[Byte](4), 1L, truncated = false)
      val process = ProcessExecutionResult(ProcessExecutionTermination.Exited(0), capture, capture,
        Vector.empty, 11L, "model-fixture")
      val directory = store.recordDirectoryC(owner, id).toOption.get
      try {
        val result = store.saveC(owner, id, process, None, _empty_codec).toOption.get match {
          case ProcessCompletionState.Completed(value) => value
          case other => fail(s"Expected completion: $other")
        }
        When("a stream entry is replaced with a link to the original file")
        val stdout = directory.resolve("stdout")
        val displaced = Files.move(stdout, root.resolve("displaced-stdout"))
        Files.createSymbolicLink(stdout, displaced)
        Then("neither lookup nor the range operation follows the link")
        val corrupt = Some(ProcessCompletionState.Corrupt)
        val unavailable = Some(ProcessOutputRange.Unavailable(ProcessCompletionState.Corrupt))
        store.lookupC(owner, id, _empty_codec).toOption shouldBe corrupt
        store.readRangeC(owner, result.stdout.reference, 0L, 1).toOption shouldBe unavailable
        Files.delete(stdout)
        Files.move(displaced, stdout)

        When("the record directory itself links to the original record")
        val moved = Files.move(directory, root.resolve("displaced-execution"))
        Files.createSymbolicLink(directory, moved)
        Then("both operations again refuse to follow it")
        store.lookupC(owner, id, _empty_codec).toOption shouldBe corrupt
        store.readRangeC(owner, result.stdout.reference, 0L, 1).toOption shouldBe unavailable
      } finally cleanup.close()
    }
  }

  private def _set_mode(path: Path, mode: String): Unit = {
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
  }

  private val _empty_codec = ProcessCompletionContextCodec.empty
  private val _id_generation = IdGenerationContext.deterministic(IdGenerationContext.DEFAULT_NAMESPACE, "completion-model")

  private def _execution_id(): ProcessExecutionId =
    ProcessExecutionId.generateC(Instant.EPOCH, _id_generation).toOption.getOrElse(fail("Expected a canonical fixture execution ID"))


  "Fixed selected Git stage programs" should {
    "apply the fixed capability's actual grant while the broader capability is also granted" in {
      Given("both fixed and broad programs with a tighter stdout limit on the fixed capability grant")
      val fixture = GitExecutionSpecSupport.create(selectedPath = "owned")
      val identity = GitExecutionSpecSupport.selectionId
      val operation = GitOperation.StageSelectedAll(identity)
      val original = fixture.definitions.find(_._git_metadata.exists(_.kind == operation.kind)).get
      val grantlimits = ProcessExecutionLimits.empty.copy(stdoutBytes = Some(128L))
      val grants = fixture.definitions.map(x => ProcessExecutionGrant(x.capability,
        if (x.capability == original.capability) grantlimits else ProcessExecutionLimits.empty))
      val admission = ProcessExecutionAdmission.forComponentsC(fixture.policy,
        Map(GitExecutionSpecSupport.owner -> grants)).toOption.get
      val binding = fixture.workspace.bindingC(GitExecutionSpecSupport.workspaceId).toOption.get
      val selection = GitSelectionParameters(identity, Vector(GitPath.parseC("owned/child.txt").toOption.get))
      try {
        When("the owning component admits the concrete child against its fixed program")
        val admitted = admission.admitGitForScopeC(fixture.context.cncfCore.scope, binding,
          operation, Some(selection)).toOption.get
        Then("the original fixed capability and identity retain the actual grant restriction and binding")
        admitted.request.capability shouldBe original.capability
        admitted.definition.safeProgramIdentity shouldBe original.safeProgramIdentity
        admitted.definition._git_metadata.get.binding should be theSameInstanceAs binding
        admitted.definition._git_metadata.get.selectionId shouldBe Some(identity)
        admitted.definition.maximumLimits shouldBe original.maximumLimits
        admitted.effectiveLimits shouldBe original.maximumLimits.copy(stdoutBytes = Some(128L))
        admitted.definition._environment.values shouldBe original._environment.values
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "narrow only the literal path while preserving the complete registered authority" in {
      Given("fixed directory stage definitions and generated safe descendants")
      val fixture = GitExecutionSpecSupport.create(selectedPath = "owned")
      val operations = Vector(GitOperation.StageSelected(GitExecutionSpecSupport.selectionId),
        GitOperation.StageSelectedAll(GitExecutionSpecSupport.selectionId))
      val paths = Gen.oneOf(Gen.const("owned"), Gen.nonEmptyListOf(Gen.alphaLowerChar)
        .map(chars => "owned/" + chars.mkString.take(24) + "/[literal]:file.txt"))
      try {
        When("each operation narrows its own fixed selection to one exact path")
        val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(32), Prop.forAll(paths) { name =>
          operations.forall { operation =>
            val original = fixture.definitions.find(_._git_metadata.exists(_.kind == operation.kind)).get
            val path = GitPath.parseC(name).toOption.get
            val selected = GitProgramDefinition.selectC(original, operation,
              GitSelectionParameters(GitExecutionSpecSupport.selectionId, Vector(path))).toOption.get
            selected.capability == original.capability && selected.safeProgramIdentity == original.safeProgramIdentity &&
              selected._executable_location == original._executable_location && selected._environment.values == original._environment.values &&
              selected.maximumLimits == original.maximumLimits &&
              selected._git_metadata.get == original._git_metadata.get.copy(selectedPath = Some(path)) &&
              (selected._git_metadata.get.binding eq original._git_metadata.get.binding) &&
              selected.fixedArguments.last == name && selected.fixedArguments.contains("--literal-pathspecs")
          }
        })
        Then("binding, operation, selection, capability, identity, executable, environment, limits and host settings are unchanged")
        withClue(checked.toString) { checked.passed shouldBe true }
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "refuse scope expansion, malformed paths, selection changes and operation crossing" in {
      Given("one fixed selected stage scope and otherwise valid typed selection data")
      val fixture = GitExecutionSpecSupport.create(selectedPath = "owned")
      val identity = GitExecutionSpecSupport.selectionId
      val operation = GitOperation.StageSelectedAll(identity)
      val original = fixture.definitions.find(_._git_metadata.exists(_.kind == operation.kind)).get
      val path = GitPath.parseC("owned/child.txt").toOption.get
      val selection = GitSelectionParameters(identity, Vector(path))
      val invalidpaths = Vector("owned/../outside", "/owned/file",
        "owned//file", "owned/./file", "owned/.git/config", "owned/", "", "owned/zero\u0000", null)
      val invalid = Vector("owned-other/file", "outside").map(name =>
        selection.copy(paths = Vector(GitPath.parseC(name).toOption.get))) ++
        Vector(null, selection.copy(identity = null), selection.copy(paths = null), selection.copy(message = null),
          selection.copy(paths = Vector(null)), selection.copy(paths = Vector.empty),
          selection.copy(paths = Vector(path, GitPath.parseC("owned/second.txt").toOption.get)),
          selection.copy(identity = GitSelectionId.parseC("other").toOption.get))
      try {
        When("invalid narrowing or another stage or selected operation uses that definition")
        val rejectedpaths = invalidpaths.map(GitPath.parseC)
        val refusals = invalid.map(GitProgramDefinition.selectC(original, operation, _)) ++ Vector(
          GitProgramDefinition.selectC(original, GitOperation.StageSelected(identity), selection),
          GitProgramDefinition.selectC(original, GitOperation.CommitSelected(identity), selection))
        Then("none can widen the host path, change its selection or borrow another operation")
        rejectedpaths.foreach(_.isFaillure shouldBe true)
        refusals.foreach(_.isFaillure shouldBe true)
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "distinguish absent fixed definitions from wrong binding identity and duplicate definitions" in {
      Given("both a fixed stage and its broader base, plus another admission for the same workspace ID")
      val fixture = GitExecutionSpecSupport.create(selectedPath = "owned")
      val binding = fixture.workspace.bindingC(GitExecutionSpecSupport.workspaceId).toOption.get
      val foreign = org.goldenport.cncf.workspace.WorkspaceExecutionAdmission.createC(
        Vector(GitExecutionSpecSupport.workspaceId -> fixture.checkout), Vector.empty).toOption.get
        .bindingC(GitExecutionSpecSupport.workspaceId).toOption.get
      val kind = GitOperationKind.StageSelectedAll
      val fixed = fixture.definitions.find(_._git_metadata.exists(_.kind == kind)).get
      val base = fixture.definitions.find(_._git_metadata.exists(_.kind == GitOperationKind.StageFullState)).get
      val absent = ProcessExecutionPolicy.createC(Vector(base)).toOption.get
      val crossed = GitExecutionSpecSupport.definition(foreign,
        GitExecutionSpecSupport.declaration(kind, fixture.endpoint)).toOption.get
      val wrongbinding = ProcessExecutionPolicy.createC(Vector(base, crossed)).toOption.get
      val duplicate = GitExecutionSpecSupport.definition(binding,
        GitExecutionSpecSupport.declaration(kind, fixture.endpoint).copy(
          capability = ProcessCapabilityId.parseC("duplicate-stage").toOption.get, identity = "duplicate-stage")).toOption.get
      try {
        When("selection lookup sees a present definition, true absence, a crossed binding or ambiguity")
        val present = fixture.policy.gitSelectionDefinitionC(binding, kind, Some(GitExecutionSpecSupport.selectionId))
        val fallback = absent.gitSelectionDefinitionC(binding, kind, Some(GitExecutionSpecSupport.selectionId))
        val refused = wrongbinding.gitSelectionDefinitionC(binding, kind, Some(GitExecutionSpecSupport.selectionId))
        val ambiguous = ProcessExecutionPolicy.createC(Vector(base, fixed, duplicate))
        Then("only true absence returns the old base and binding refusal or ambiguity remains a failure")
        present.toOption.get should be theSameInstanceAs fixed
        fallback.toOption.get should be theSameInstanceAs base
        refused.isFaillure shouldBe true
        ambiguous.isFaillure shouldBe true
      } finally fixture.close()
    }
  }

  "Process Execution capability model" should {
    "identify capabilities and resolve runtime policy" which {
      "canonicalize valid capability names while rejecting unsafe logical identifiers" in {
        Given("generated lower-case capability names and invalid capability input")
        val property = Prop.forAll(_capabilities) { value =>
          ProcessCapabilityId.parseC(value.toUpperCase).toOption.exists(_.print == value)
        }
        val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(48), property)
        val invalid = Vector("", "../shell", "shell_exec", "shell command", "A/B")

        When("the capability parser receives the values")
        val rejected = invalid.map(ProcessCapabilityId.parseC)

        Then("only canonical logical capability identifiers are admitted")
        checked.passed shouldBe true
        rejected.forall(_.isFaillure) shouldBe true
      }

      "accept only safe WorkArea-relative paths and declared artifact metadata" in {
        Given("a safe output declaration and invalid host-oriented paths")
        val name = ProcessArtifactName.parseC("result-json").toOption.get
        val path = WorkAreaRelativePath.parseC("output/result.json").toOption.get
        val output =
          ProcessExecutionOutputDeclaration.createC(name, path, ProcessArtifactKind.File, 128L)
        val invalid =
          Vector("/tmp/result", "../result", "output/../../result", "output\\result", "")

        When("the paths are parsed for a Process Execution request")
        val rejected = invalid.map(WorkAreaRelativePath.parseC)
        val display = rejected.head match {
          case Consequence.Failure(conclusion) => conclusion.display
          case _                               => ""
        }

        Then("the model retains only declared WorkArea-confined output intent")
        output.toOption.map(_.path.print) shouldBe Some("output/result.json")
        rejected.forall(_.isFaillure) shouldBe true
        display should not include "/tmp/result"
      }

      "resolve only a granted registered capability before any driver exists" in {
        Given("one registered runtime program definition and a matching request")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val definition = _definition(capability)
        val policy     = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
        val request    = ProcessExecutionRequest(capability, arguments = Vector("--json"))
        val grant      = ProcessExecutionGrant(capability)
        val unknown    = ProcessCapabilityId.parseC("unknown-cli").toOption.get

        When("the policy resolves matching, unknown, and ungranted requests")
        val resolved = policy.resolveC(request, grant)
        val missing =
          policy.resolveC(request.copy(capability = unknown), ProcessExecutionGrant(unknown))
        val denied = policy.resolveC(request, ProcessExecutionGrant(unknown))

        Then("only the matching capability reaches a resolved execution intent")
        resolved.toOption.map(_.definition.safeProgramIdentity) shouldBe Some("codex-cli")
        resolved.toOption.map(_.effectiveArguments) shouldBe Some(Vector("exec", "--json"))
        missing.isFaillure shouldBe true
        denied.isFaillure shouldBe true
      }

      "tighten runtime limits monotonically and reject widening overrides" in {
        Given("finite runtime limits with tighter grant and request limits")
        val maximum = _limits(100L)
        val grant   = _limits(90L)
        val request = _limits(80L)

        When("the effective policy is resolved")
        val effective = ProcessExecutionLimits.effectiveC(maximum, grant, request)
        val widening =
          ProcessExecutionLimits.effectiveC(maximum, ProcessExecutionLimits.empty, _limits(101L))

        Then("the strictest limits survive and widening is rejected")
        effective.toOption.flatMap(_.stdoutBytes) shouldBe Some(80L)
        effective.toOption.flatMap(_.workAreaBytes) shouldBe Some(80L)
        widening.isFaillure shouldBe true
      }
    }

    "admit arguments and managed inputs" which {
      "apply the effective grant limit to input and declared artifacts before execution" in {
        Given("a registered output with a grant tighter than the runtime maximum")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val name       = ProcessArtifactName.parseC("result").toOption.get
        val path       = WorkAreaRelativePath.parseC("output/result.json").toOption.get
        val output = ProcessExecutionOutputDeclaration.createC(
          name,
          path,
          ProcessArtifactKind.File,
          11L
        ).toOption.get
        val definition = _definition(capability, Set(name))
        val policy     = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
        val grant      = ProcessExecutionGrant(capability, _limits(10L))
        val input      = ProcessExecutionInput.Bytes(Vector.fill(11)(0.toByte))

        When("the request exceeds the grant through input or declared output size")
        val inputrejected =
          policy.resolveC(ProcessExecutionRequest(capability, input = input), grant)
        val outputrejected =
          policy.resolveC(ProcessExecutionRequest(capability, outputs = Vector(output)), grant)

        Then("the policy rejects both requests before a driver is selected")
        inputrejected.isFaillure shouldBe true
        outputrejected.isFaillure shouldBe true
      }

      "admit only runtime-declared bounded input files before a driver is selected" in {
        Given("a runtime program definition that declares one schema input file")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val schema     = ProcessArtifactName.parseC("schema").toOption.get
        val unknown    = ProcessArtifactName.parseC("unknown").toOption.get
        val path       = WorkAreaRelativePath.parseC("schema.json").toOption.get
        val input =
          ProcessExecutionInputFile.createC(schema, path, Vector(1.toByte), 16L).toOption.get
        val rejectedinput =
          ProcessExecutionInputFile.createC(unknown, path, Vector(1.toByte), 16L).toOption.get
        val definition = _definition(capability, allowedinputfiles = Set(schema))
        val policy     = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
        val grant      = ProcessExecutionGrant(capability)

        When("a request supplies declared and undeclared WorkArea input files")
        val admitted =
          policy.resolveC(ProcessExecutionRequest(capability, inputFiles = Vector(input)), grant)
        val rejected = policy.resolveC(
          ProcessExecutionRequest(capability, inputFiles = Vector(rejectedinput)),
          grant
        )

        Then("only the registered logical input file is admitted")
        admitted.toOption.map(_.request.inputFiles.map(_.name.print)) shouldBe Some(
          Vector("schema")
        )
        rejected.isFaillure shouldBe true
      }

      "enforce declared argument vectors and input-file paths before a driver is selected" in {
        Given("a runtime capability with two exact argument forms and one schema path")
        val capability    = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val schema        = ProcessArtifactName.parseC("schema").toOption.get
        val schemapath    = WorkAreaRelativePath.parseC("schema.json").toOption.get
        val alternatepath = WorkAreaRelativePath.parseC("other-schema.json").toOption.get
        val input =
          ProcessExecutionInputFile.createC(schema, schemapath, Vector(1.toByte), 16L).toOption.get
        val alternate = ProcessExecutionInputFile.createC(
          schema,
          alternatepath,
          Vector(1.toByte),
          16L
        ).toOption.get
        val definition = ProcessProgramDefinition.fromRuntimeC(
          capability,
          "codex-cli",
          "/opt/cncf/bin/codex",
          Vector("exec"),
          ProcessArgumentPolicy(
            Vector("exec"),
            Set("-", "--output-schema", "schema.json"),
            Set(Vector("-"), Vector("--output-schema", "schema.json", "-"))
          ),
          _limits(100L),
          Set.empty,
          allowedinputfiles = Set(schema),
          allowedinputfilepaths = Map(schema -> schemapath)
        ).toOption.get
        val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
        val grant  = ProcessExecutionGrant(capability)

        When("a provider submits an admitted form, a reordered form, and a relocated input")
        val admitted = policy.resolveC(
          ProcessExecutionRequest(
            capability,
            Vector("--output-schema", "schema.json", "-"),
            inputFiles = Vector(input)
          ),
          grant
        )
        val reordered = policy.resolveC(
          ProcessExecutionRequest(capability, Vector("-", "--output-schema", "schema.json")),
          grant
        )
        val relocated = policy.resolveC(
          ProcessExecutionRequest(capability, Vector("-"), inputFiles = Vector(alternate)),
          grant
        )

        Then("only the runtime-declared protocol reaches a resolved execution")
        admitted.toOption.map(_.effectiveArguments) shouldBe Some(Vector(
          "exec",
          "--output-schema",
          "schema.json",
          "-"
        ))
        reordered.isFaillure shouldBe true
        relocated.isFaillure shouldBe true
      }

      "reject an argument policy whose prefix differs from the runtime invocation" in {
        Given("a runtime definition whose argument policy declares a different fixed prefix")
        val capability = ProcessCapabilityId.parseC("agent-cli").toOption.get

        When("the trusted runtime constructs the program definition")
        val rejected = ProcessProgramDefinition.fromRuntimeC(
          capability,
          "agent-cli",
          "/opt/cncf/bin/agent",
          Vector("--print"),
          ProcessArgumentPolicy(
            Vector("--execute"),
            admission = ProcessArgumentAdmission.BoundedText
          ),
          _limits(32L),
          Set.empty
        )

        Then("construction fails before component text can reach an unintended argument position")
        rejected.isFaillure shouldBe true
        rejected.toString should not include "--print"
        rejected.toString should not include "--execute"
      }

      "admit bounded dynamic text arguments only for an explicitly declared capability" in {
        Given("a shell-less capability that admits one bounded multiline text argument")
        val capability = ProcessCapabilityId.parseC("agent-cli").toOption.get
        val limits     = _limits(32L).copy(argumentCount = Some(1L), argumentBytes = Some(32L))
        val definition = ProcessProgramDefinition.fromRuntimeC(
          capability,
          "agent-cli",
          "/opt/cncf/bin/agent",
          Vector("--print"),
          ProcessArgumentPolicy(
            Vector("--print"),
            admission = ProcessArgumentAdmission.BoundedText
          ),
          limits,
          Set.empty
        ).toOption.get
        val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
        val grant  = ProcessExecutionGrant(capability)

        When(
          "multiline, absent, blank, excess, oversized, and unsafe-control text arguments are submitted"
        )
        val admitted =
          policy.resolveC(ProcessExecutionRequest(capability, Vector("line one\nline two")), grant)
        val absent = policy.resolveC(ProcessExecutionRequest(capability), grant)
        val blank  = policy.resolveC(ProcessExecutionRequest(capability, Vector("  \n")), grant)
        val excess =
          policy.resolveC(ProcessExecutionRequest(capability, Vector("one", "two")), grant)
        val oversized =
          policy.resolveC(ProcessExecutionRequest(capability, Vector("x" * 33)), grant)
        val unsafe =
          policy.resolveC(ProcessExecutionRequest(capability, Vector("text\u001bescape")), grant)

        Then("only bounded safe text reaches the resolved shell-less execution")
        admitted.toOption.map(_.effectiveArguments) shouldBe Some(Vector(
          "--print",
          "line one\nline two"
        ))
        absent.isFaillure shouldBe true
        blank.isFaillure shouldBe true
        excess.isFaillure shouldBe true
        oversized.isFaillure shouldBe true
        unsafe.isFaillure shouldBe true
      }
    }

    "confine resource trees and WorkArea paths" which {
      "admit only program-declared opaque resource trees under narrowing limits" in {
        Given(
          "an admitted logical resource tree, a declared Process capability, and a smaller program cap"
        )
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val reference  = ResourceTreeReference.parseC("fixtures").toOption.get
        val target     = WorkAreaRelativePath.parseC("fixtures").toOption.get
        val entry =
          ResourceTreeEntry.createC("schema.json", Vector(1.toByte, 2.toByte)).toOption.get
        val sourceLimits =
          ResourceTreeLimits(maxDepth = 2, maxEntries = 4, maxFileBytes = 8L, maxTotalBytes = 8L)
        val snapshot = ResourceTreeAccess.inMemory(Map(reference -> Vector(entry))).snapshot(
          reference,
          sourceLimits
        ).toOption.get
        val requested =
          ResourceTreeLimits(maxDepth = 1, maxEntries = 1, maxFileBytes = 2L, maxTotalBytes = 2L)
        val input =
          ProcessExecutionResourceTreeInput.createC(snapshot, target, requested).toOption.get
        val definition = _definition(capability, allowedresourcetrees = Map(reference -> requested))
        val policy     = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get
        val grant =
          ProcessExecutionGrant(capability, resourceTreeLimits = Map(reference -> requested))

        When("the request supplies the declared tree and an undeclared tree identity")
        val admitted =
          policy.resolveC(ProcessExecutionRequest(capability, resourceTrees = Vector(input)), grant)
        val unknown = ResourceTreeReference.parseC("unknown").toOption.get
        val unknownsnapshot = ResourceTreeAccess.inMemory(Map(unknown -> Vector(entry))).snapshot(
          unknown,
          sourceLimits
        ).toOption.get
        val rejectedinput =
          ProcessExecutionResourceTreeInput.createC(unknownsnapshot, target).toOption.get
        val rejected = policy.resolveC(
          ProcessExecutionRequest(capability, resourceTrees = Vector(rejectedinput)),
          grant
        )

        Then(
          "admission retains the narrowed snapshot and rejects undeclared tree identities before a driver exists"
        )
        admitted.toOption.map(_.request.resourceTrees.head.tree.limits) shouldBe Some(requested)
        rejected.isFaillure shouldBe true
      }

      "leave tree limits unchanged when a capability grant has no tree-specific restriction" in {
        Given("an admitted tree whose declared depth exceeds the generic resource-tree default")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val reference  = ResourceTreeReference.parseC("deep-fixtures").toOption.get
        val target     = WorkAreaRelativePath.parseC("fixtures").toOption.get
        val path       = Vector.fill(17)("nested").mkString("/") + "/input.txt"
        val limits =
          ResourceTreeLimits(maxDepth = 20, maxEntries = 2, maxFileBytes = 8L, maxTotalBytes = 8L)
        val entry = ResourceTreeEntry.createC(path, Vector(1.toByte)).toOption.get
        val snapshot = ResourceTreeAccess.inMemory(Map(reference -> Vector(entry))).snapshot(
          reference,
          limits
        ).toOption.get
        val input      = ProcessExecutionResourceTreeInput.createC(snapshot, target).toOption.get
        val definition = _definition(capability, allowedresourcetrees = Map(reference -> limits))
        val policy     = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get

        When("the matching capability grant omits a tree-specific restriction")
        val admitted = policy.resolveC(
          ProcessExecutionRequest(capability, resourceTrees = Vector(input)),
          ProcessExecutionGrant(capability)
        )

        Then("program policy remains the effective cap rather than an unrelated default")
        admitted.toOption.map(_.request.resourceTrees.head.tree.limits.maxDepth) shouldBe Some(20)
      }

      "reject resource-tree limit widening and WorkArea path collisions before filesystem access" in {
        Given(
          "an admitted tree with a bounded source policy and a fixed input path beneath its target"
        )
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val reference  = ResourceTreeReference.parseC("fixtures").toOption.get
        val target     = WorkAreaRelativePath.parseC("input").toOption.get
        val entry      = ResourceTreeEntry.createC("schema.json", Vector(1.toByte)).toOption.get
        val limits =
          ResourceTreeLimits(maxDepth = 1, maxEntries = 1, maxFileBytes = 4L, maxTotalBytes = 4L)
        val snapshot = ResourceTreeAccess.inMemory(Map(reference -> Vector(entry))).snapshot(
          reference,
          limits
        ).toOption.get
        val widened =
          ProcessExecutionResourceTreeInput.createC(snapshot, target, ResourceTreeLimits.default)
        val schema    = ProcessArtifactName.parseC("schema").toOption.get
        val inputpath = WorkAreaRelativePath.parseC("input/schema.json").toOption.get
        val fixed =
          ProcessExecutionInputFile.createC(schema, inputpath, Vector(1.toByte), 4L).toOption.get
        val tree = ProcessExecutionResourceTreeInput.createC(snapshot, target).toOption.get
        val definition = _definition(
          capability,
          allowedinputfiles = Set(schema),
          allowedresourcetrees = Map(reference -> limits)
        )
        val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get

        When("the component requests broader tree limits or a fixed-file collision")
        val collision = policy.resolveC(
          ProcessExecutionRequest(
            capability,
            inputFiles = Vector(fixed),
            resourceTrees = Vector(tree)
          ),
          ProcessExecutionGrant(capability)
        )

        Then(
          "the request is rejected without accepting broader limits or overlapping WorkArea intent"
        )
        widened.isFaillure shouldBe true
        collision.isFaillure shouldBe true
      }

      "reject nested resource-tree targets before a WorkArea can be materialized" in {
        Given("two admitted trees whose distinct targets overlap as parent and child paths")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val first      = ResourceTreeReference.parseC("first-tree").toOption.get
        val second     = ResourceTreeReference.parseC("second-tree").toOption.get
        val limits =
          ResourceTreeLimits(maxDepth = 1, maxEntries = 1, maxFileBytes = 4L, maxTotalBytes = 4L)
        val entry = ResourceTreeEntry.createC("input.txt", Vector(1.toByte)).toOption.get
        val firstsnapshot = ResourceTreeAccess.inMemory(Map(first -> Vector(entry))).snapshot(
          first,
          limits
        ).toOption.get
        val secondsnapshot = ResourceTreeAccess.inMemory(Map(second -> Vector(entry))).snapshot(
          second,
          limits
        ).toOption.get
        val firstinput = ProcessExecutionResourceTreeInput.createC(
          firstsnapshot,
          WorkAreaRelativePath.parseC("fixtures").toOption.get
        ).toOption.get
        val secondinput = ProcessExecutionResourceTreeInput.createC(
          secondsnapshot,
          WorkAreaRelativePath.parseC("fixtures/schema").toOption.get
        ).toOption.get
        val definition =
          _definition(capability, allowedresourcetrees = Map(first -> limits, second -> limits))
        val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get

        When("the Process request is admitted before any driver or WorkArea exists")
        val rejected = policy.resolveC(
          ProcessExecutionRequest(capability, resourceTrees = Vector(firstinput, secondinput)),
          ProcessExecutionGrant(capability)
        )

        Then("the overlapping logical targets are rejected deterministically")
        rejected.isFaillure shouldBe true
      }

      "reject input files whose WorkArea paths collide with declared outputs" in {
        Given("a runtime definition with one allowed schema file and one output artifact")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val schema     = ProcessArtifactName.parseC("schema").toOption.get
        val result     = ProcessArtifactName.parseC("result").toOption.get
        val directory  = WorkAreaRelativePath.parseC("input").toOption.get
        val inputpath  = WorkAreaRelativePath.parseC("input/schema.json").toOption.get
        val outputpath = WorkAreaRelativePath.parseC("schema.json").toOption.get
        val input =
          ProcessExecutionInputFile.createC(schema, inputpath, Vector(1.toByte), 16L).toOption.get
        val output = ProcessExecutionOutputDeclaration.createC(
          result,
          outputpath,
          ProcessArtifactKind.File,
          16L
        ).toOption.get
        val definition =
          _definition(capability, Set(result), Set(schema), allowsworkingdirectory = true)
        val policy = ProcessExecutionPolicy.createC(Vector(definition)).toOption.get

        When("the selected output directory makes the input and output paths equal")
        val rejected = policy.resolveC(
          ProcessExecutionRequest(
            capability,
            workingDirectory = Some(directory),
            outputs = Vector(output),
            inputFiles = Vector(input)
          ),
          ProcessExecutionGrant(capability)
        )

        Then("admission rejects the request before a driver can project input as output")
        rejected.isFaillure shouldBe true
      }
    }

    "preserve compatibility and runtime metadata boundaries" which {
      "retain legacy positional construction while defaulting input files to empty" in {
        Given("the Process Execution request shape before managed input files")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get

        When("a caller constructs the request with its original positional fields")
        val request = ProcessExecutionRequest(
          capability,
          Vector.empty,
          ProcessExecutionInput.Empty,
          None,
          Vector.empty,
          ProcessExecutionLimits.empty
        )

        Then("the new managed input collection preserves the empty default")
        request.inputFiles shouldBe Vector.empty
      }

      "reject unsafe runtime metadata without reflecting raw executable locations" in {
        Given("a malformed safe program identity and a raw host executable location")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val rawpath    = "/private/runtime/credentials/codex"

        When("the runtime program definition is constructed")
        val rejected = ProcessProgramDefinition.fromRuntimeC(
          capability,
          rawpath,
          rawpath,
          Vector("exec"),
          ProcessArgumentPolicy(Vector("exec"), Set.empty),
          _limits(100L),
          Set.empty
        )
        val display = rejected match {
          case Consequence.Failure(conclusion) => conclusion.display
          case _                               => ""
        }

        Then("only a safe logical identity is accepted and diagnostics omit the raw path")
        rejected.isFaillure shouldBe true
        display should not include rawpath
      }

      "reject invalid fixed environment values without reflecting their content" in {
        Given("a runtime program definition with an invalid confidential environment value")
        val capability = ProcessCapabilityId.parseC("codex-cli").toOption.get
        val secret     = "confidential\nvalue"

        When("the runtime constructs the fixed environment policy")
        val rejected = ProcessProgramDefinition.fromRuntimeC(
          capability,
          "codex-cli",
          "runtime-owned-test-location",
          Vector.empty,
          ProcessArgumentPolicy(Vector.empty, Set.empty),
          _limits(100L),
          Set.empty,
          environment = Map("TOOL_TOKEN" -> secret)
        )
        val display = rejected match {
          case Consequence.Failure(conclusion) => conclusion.display
          case _                               => ""
        }
        val nullname = ProcessProgramDefinition.fromRuntimeC(
          capability,
          "codex-cli",
          "runtime-owned-test-location",
          Vector.empty,
          ProcessArgumentPolicy(Vector.empty, Set.empty),
          _limits(100L),
          Set.empty,
          environment = Map(null.asInstanceOf[String] -> "runtime")
        )

        Then("malformed values and names are structured without exposing the value")
        rejected.isFaillure shouldBe true
        display should not include secret
        nullname.isFaillure shouldBe true
      }

      "keep executable and shell selection outside the component request shape" in {
        Given("the public Process Execution request type")
        val fields = classOf[ProcessExecutionRequest].getDeclaredFields.map(_.getName).toSet

        When("the caller-visible request fields are inspected")
        val forbidden = Set("executable", "command", "shell", "environment")

        Then("the request expresses a capability and never raw host execution")
        fields should contain("capability")
        fields.intersect(forbidden) shouldBe empty
      }
    }
  }

  private def _definition(
      capability: ProcessCapabilityId,
      artifacts: Set[ProcessArtifactName] = Set.empty,
      allowedinputfiles: Set[ProcessArtifactName] = Set.empty,
      allowsworkingdirectory: Boolean = false,
      allowedresourcetrees: Map[ResourceTreeReference, ResourceTreeLimits] = Map.empty
  ): ProcessProgramDefinition =
    ProcessProgramDefinition.fromRuntimeC(
      capability,
      "codex-cli",
      "/opt/cncf/bin/codex",
      Vector("exec"),
      ProcessArgumentPolicy(Vector("exec"), Set("--json")),
      _limits(100L),
      artifacts,
      allowsworkingdirectory = allowsworkingdirectory,
      allowedinputfiles = allowedinputfiles,
      allowedresourcetrees = allowedresourcetrees
    ).toOption.get

  private def _limits(value: Long): ProcessExecutionLimits =
    ProcessExecutionLimits(
      Some(value),
      Some(value),
      Some(value),
      Some(value),
      Some(value),
      Some(value),
      Some(value),
      Some(value),
      Some(value),
      Some(value),
      Some(value)
    )
}
