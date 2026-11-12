package org.goldenport.cncf.workspace

import java.nio.file.{Files, Path, Paths}
import java.util.Comparator
import scala.jdk.CollectionConverters.*
import scala.util.Using
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, ScopeContext, ScopeKind}
import org.goldenport.protocol.Protocol
import org.goldenport.cncf.action.Behavior
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWork, UnitOfWorkInterpreter}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Nov. 12, 2026
 * @version Nov. 12, 2026
 * @author  ASAMI, Tomoharu
 */
final class WorkspaceRootSeparationSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  private val _source_id = WorkspaceId.parseC("source").toOption.get
  private val _destination_id = WorkspaceId.parseC("destination").toOption.get
  private val _owner = ComponentId("org.goldenport.spec.RootOwner")

  "Root separation" should {
    "reject equal, nested and symlink-alias roots while admitting disjoint granted roots" in {
      Given("source and destination bindings and component grants")
      _with_root { root =>
        val source = Files.createDirectory(root.resolve("source"))
        val nested = Files.createDirectory(source.resolve("nested"))
        val other = Files.createDirectory(root.resolve("other"))
        val alias = Files.createSymbolicLink(root.resolve("alias"), source)
        Files.writeString(source.resolve("original"), "untouched")
        def _separate_(destination: Path, permission: WorkspacePermission = WorkspacePermission.Manage) =
          WorkspaceFileExecution.separateRootsC(_context(source, destination, permission), FileTarget(_source_id), FileTarget(_destination_id))
        When("the current pair is admitted before any write")
        val overlaps = Vector(source, nested, alias, root).map(_separate_(_))
        val distinct = _separate_(other)
        val context = _context(source, other, WorkspacePermission.Manage)
        val behavior = new RootBehavior(Behavior.Core(context, None, None))
        val interpreted = new UnitOfWorkInterpreter(new UnitOfWork(context)).run(
          behavior.separate(FileTarget(_source_id), FileTarget(_destination_id)))
        val denied = _separate_(other, WorkspacePermission.ReadOnly)
        Then("only disjoint roots with both grants pass and the source remains untouched")
        overlaps.foreach(_.isFaillure shouldBe true)
        distinct.isSuccess shouldBe true
        interpreted.isSuccess shouldBe true
        denied.isFaillure shouldBe true
        Files.readString(source.resolve("original")) shouldBe "untouched"
        Using.resource(Files.list(source))(_.iterator().asScala.map(_.getFileName.toString).toSet) shouldBe Set("nested", "original")
      }
    }
  }

  private final class RootBehavior(val behaviorCore: Behavior.Core) extends Behavior {
    def separate(source: FileTarget, destination: FileTarget): ExecUowM[FileRootSeparationResult] =
      file_separate_roots(source, destination)
  }

  private def _context(source: Path, destination: Path, permission: WorkspacePermission): ExecutionContext = {
    val execution = ExecutionContext.create()
    val admission = WorkspaceExecutionAdmission.createC(Vector(_source_id -> source, _destination_id -> destination),
      Vector(WorkspaceGrant(_owner, _source_id, WorkspacePermission.ReadOnly), WorkspaceGrant(_owner, _destination_id, permission))).toOption.get
    val runtime = ScopeContext(ScopeKind.Runtime, "roots", None, execution.observability, workspaceExecutionAdmissionOption = Some(admission))
    val component = Component.create(_owner.name, _owner, ComponentInstanceId.default(_owner), Protocol.empty)
    execution.withScope(Component.Context(_owner.name, runtime, component, ComponentOrigin.Unknown))
  }
  private def _with_root(body: Path => Unit): Unit = {
    val base = Files.createDirectories(Paths.get("target", "workspace-root-separation-spec").toAbsolutePath)
    val root = Files.createTempDirectory(base, "case-").toRealPath()
    try body(root) finally Using.resource(Files.walk(root)) { stream =>
      stream.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(path => Files.deleteIfExists(path))
    }
  }
}
