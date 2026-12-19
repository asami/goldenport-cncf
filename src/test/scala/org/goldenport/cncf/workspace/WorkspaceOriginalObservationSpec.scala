package org.goldenport.cncf.workspace

import java.nio.file.{Files, Path, Paths}
import java.util.Comparator
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, GlobalRuntimeContext}
import org.goldenport.cncf.config.RuntimeConfig
import org.goldenport.cncf.path.AliasResolver
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ResolvedConfiguration}
import org.goldenport.cncf.resource.ResourceReadLimits
import org.goldenport.cncf.action.Behavior
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWork, UnitOfWorkInterpreter}
import org.goldenport.protocol.Protocol
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Nov. 12, 2026
 * @version Nov. 12, 2026
 * @author  ASAMI, Tomoharu
 */
final class WorkspaceOriginalObservationSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _id = WorkspaceId.parseC("original").toOption.get
  private val _target = FileTarget(_id)
  private val _owner = ComponentId("org.goldenport.spec.OriginalOwner")

  "Observed original reads" should {
    "read the actual catalog and report sizes under explicit finite budgets" in {
      Given("admitted files of the catalog and report sizes")
      _with_root { root =>
        val sizes = Vector(36931060, 2678958)
        sizes.zipWithIndex.foreach { case (size, index) =>
          Files.write(root.resolve(s"file$index"), Array.fill[Byte](size)(42))
        }
        val context = _context(root, _owner)
        When("each complete file is read with its exact budget and the catalog with a smaller budget")
        val results = sizes.zipWithIndex.map { case (size, index) =>
          WorkspaceFileExecution.readObservedC(context, _target, _path(s"file$index"), FileReadPolicy(ResourceReadLimits(size)))
        }
        val refused = WorkspaceFileExecution.readObservedC(context, _target, _path("file0"), FileReadPolicy(ResourceReadLimits(sizes.head - 1)))
        Then("both returned payloads are complete and an undersized budget refuses the read")
        results.zip(sizes).foreach { case (result, size) =>
          val value = result.toOption.get
          value.bytes.get.size shouldBe size
          value.bytes.get.forall(_ == 42.toByte) shouldBe true
          value.before.get.size shouldBe size.toLong
          value.after.get.size shouldBe size.toLong
          value.stability shouldBe FileSourceStability.Unknown
        }
        refused.isFaillure shouldBe true
      }
    }

    "never interpret equal observations without a provider identity as verified" in {
      Given("generated nonnegative sizes with unavailable provider identities")
      val sizes = Gen.choose(0L, 1000000L)
      When("matching before and after metadata accompanies complete bytes")
      val property = Prop.forAll(sizes) { size =>
        val version = FileSourceVersion(None, size, 1, 1)
        WorkspaceFileExecution.observationStability(Some(version), Some(version), Some(size)) == FileSourceStability.Unknown
      }
      val result = Test.check(Test.Parameters.default.withMinSuccessfulTests(100), property)
      Then("every generated observation remains unknown")
      result.passed shouldBe true
    }

    "interpret the additive operation alongside the existing read API" in {
      Given("a component with a read grant and an original file")
      _with_root { root =>
        Files.writeString(root.resolve("item"), "bytes")
        val context = _context(root, _owner)
        val behavior = new OriginalBehavior(Behavior.Core(context, None, None))
        val interpreter = new UnitOfWorkInterpreter(new UnitOfWork(context))
        When("the component executes observed and existing typed reads")
        val observed = interpreter.run(behavior.observed(_target, _path("item"))).toOption.get
        val existing = interpreter.run(behavior.existing(_target, _path("item"))).toOption.get
        Then("both return the same complete bytes and the observation remains conservative")
        observed.bytes shouldBe existing.bytes
        observed.stability shouldBe FileSourceStability.Unknown
      }
    }

    "report replacement, disappearance, missing identity and denied access honestly" in {
      Given("an original file and a deterministic change after its complete read")
      _with_root { root =>
        val file = root.resolve("item")
        Files.writeString(file, "old")
        val context = _context(root, _owner)
        val policy = FileReadPolicy(ResourceReadLimits(32))
        When("the path is replaced, removed, absent, or read by an ungranted component")
        val replaced = WorkspaceFileExecution.readObservedWithHookC(context, _target, _path("item"), policy, () => {
          Files.delete(file)
          Files.writeString(file, "replacement")
        }).toOption.get
        val removed = WorkspaceFileExecution.readObservedWithHookC(context, _target, _path("item"), policy, () => Files.delete(file)).toOption.get
        val missing = WorkspaceFileExecution.readObservedC(context, _target, _path("item"), policy).toOption.get
        val denied = WorkspaceFileExecution.readObservedC(_context(root, ComponentId("org.goldenport.spec.Other")), _target, _path("item"), policy)
        val nokey = FileSourceVersion(None, 3, 1, 1)
        Then("returned bytes are the acquired bytes, changes are explicit, and absent observations never mean unchanged")
        new String(replaced.bytes.get.toArray, "UTF-8") shouldBe "old"
        replaced.stability shouldBe FileSourceStability.Changed
        removed.stability shouldBe FileSourceStability.Changed
        removed.after shouldBe None
        missing.bytes shouldBe None
        missing.stability shouldBe FileSourceStability.Unknown
        WorkspaceFileExecution.observationStability(Some(nokey), Some(nokey), Some(3L)) shouldBe FileSourceStability.Unknown
        denied.isFaillure shouldBe true
      }
    }
  }

  private final class OriginalBehavior(val behaviorCore: Behavior.Core) extends Behavior {
    def observed(target: FileTarget, path: WorkspaceFilePath): ExecUowM[FileObservedReadResult] =
      file_read_observed(target, path, FileReadPolicy(ResourceReadLimits(32)))
    def existing(target: FileTarget, path: WorkspaceFilePath): ExecUowM[FileReadBytesResult] =
      file_read_bytes(target, path, FileRepresentation.Identity)
  }

  private def _path(value: String): WorkspaceFilePath = WorkspaceFilePath.parseC(value).toOption.get
  private def _context(root: Path, owner: ComponentId): ExecutionContext = {
    val execution = ExecutionContext.create()
    val admission = WorkspaceExecutionAdmission.createC(Vector(_id -> root), Vector(WorkspaceGrant(_owner, _id, WorkspacePermission.ReadOnly))).toOption.get
    val runtime = GlobalRuntimeContext.create("original-spec", RuntimeConfig.default,
      ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty), execution.observability, AliasResolver.empty,
      workspaceAdmission = Some(admission))
    val component = Component.create(owner.name, owner, ComponentInstanceId.default(owner), Protocol.empty)
    execution.withScope(Component.Context(owner.name, runtime, component, ComponentOrigin.Unknown))
  }
  private def _with_root(body: Path => Unit): Unit = {
    val base = Files.createDirectories(Paths.get("target", "workspace-original-observation-spec").toAbsolutePath)
    val root = Files.createTempDirectory(base, "case-").toRealPath()
    try body(root) finally Using.resource(Files.walk(root)) { stream =>
      stream.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(path => Files.deleteIfExists(path))
    }
  }
}
