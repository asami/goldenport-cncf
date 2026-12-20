package org.goldenport.cncf.processexecution

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.Comparator
import scala.jdk.CollectionConverters.*
import scala.util.Using
import cats.free.Free
import org.goldenport.{Consequence, ConsequenceT}
import org.goldenport.configuration.{Configuration, ConfigurationValue}
import org.goldenport.cncf.action.Behavior
import org.goldenport.cncf.component.{Component, ComponentId, ComponentInstanceId, ComponentOrigin}
import org.goldenport.cncf.context.{ExecutionContext, GlobalContext, ScopeContext, ScopeKind}
import org.goldenport.cncf.config.ResolvedParameters
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWork, UnitOfWorkInterpreter, UnitOfWorkOp}
import org.goldenport.cncf.workarea.{FileWorkArea, WorkArea, WorkAreaGroup, WorkAreaId, WorkAreaSpace}
import org.goldenport.cncf.workspace.*
import org.goldenport.protocol.Protocol
import org.scalacheck.{Gen, Prop, Test}
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/*
 * @since   Oct. 15, 2026
 *  version Oct. 28, 2026
 *  version Nov. 21, 2026
 * @version Dec. 20, 2026
 * @author  ASAMI, Tomoharu
 */
final class GitExecutionSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import GitExecutionSpecSupport.*

  private val _purpose_limits = limits.copy(executionTimeoutMillis = Some(30000L),
    stdinBytes = Some(1048576L), stdoutBytes = Some(1048576L),
    artifactBytes = Some(16777216L), workAreaBytes = Some(67108864L))

  "E1 Purpose content uses distinct actual streams" should afterWord(
    "in spec:process-execution-runtime, example:E1, rules:R6, phase:sync-runtime-20261103-01") {
    "prepare and install an ordinary payload whose before and selected sum exceeds either stream budget" in {
      Given("docs/spec/process-execution-runtime.md R6 E1: a real local Git repository and finite one MiB streams")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver), purposeLimits = _purpose_limits)
      val text = "完全な本文を保持する\n" * 25000
      val original = "既" + text.drop(1)
      try {
        initialize(fixture, Map("selected.txt" -> original))
        Files.writeString(fixture.checkout.resolve("selected.txt"), text)
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(
          GitPath.parseC("selected.txt").toOption.get, Some(text), Some(text))))
        val payloadbytes = text.getBytes(StandardCharsets.UTF_8).length.toLong
        payloadbytes shouldBe 775000L
        payloadbytes should be < _purpose_limits.stdinBytes.get
        original.getBytes(StandardCharsets.UTF_8).length.toLong should be < _purpose_limits.stdoutBytes.get
        (payloadbytes * 2L) should be > _purpose_limits.stdinBytes.get
        (payloadbytes * 2L) should be > _purpose_limits.stdoutBytes.get
        When("the owning typed Git UoW prepares the selected purpose")
        val prepared = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request)).toOption.get
        Then("actual bounded streams admit the candidate while preparation conserves HEAD and index bytes")
        prepared.outcome shouldBe GitExecutionOutcome.Succeeded
        val candidate = prepared.valueC.toOption.get
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        When("the owning typed Git UoW separately installs that candidate")
        val installed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get
        Then("the real commit and projected index contain the complete selected content")
        installed.outcome shouldBe GitExecutionOutcome.Succeeded
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(candidate.commit)
        GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption shouldBe Some(candidate.projectedIndex)
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe text
      } finally { driver.close(); fixture.close() }
    }
  }

  "E2 Purpose input retains its actual stdin ceiling" should afterWord(
    "in spec:process-execution-runtime, example:E2, rules:R6, phase:sync-runtime-20261103-01") {
    "reject a selected hash-object input larger than its stream grant while preserving HEAD and index" in {
      Given("docs/spec/process-execution-runtime.md R6 E2: a real local Git purpose with a smaller finite stdin grant")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver), purposeLimits = _purpose_limits.copy(stdinBytes = Some(65536L)))
      val text = "完全な本文を保持する\n" * 25000
      try {
        initialize(fixture, Map("selected.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), text)
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(
          GitPath.parseC("selected.txt").toOption.get, Some(text), Some(text))))
        When("the owning typed Git UoW reaches the actual selected blob input")
        val rejected = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request))
        Then("actual stdin admission refuses the request without changing source staging or HEAD")
        rejected.isFaillure shouldBe true
        rejected match {
          case Consequence.Failure(conclusion) =>
            val diagnostic = org.goldenport.cncf.observability.ConclusionDiagnostics.classify(conclusion)
            diagnostic.policy shouldBe Some("process.execution.stdin")
            diagnostic.parameter shouldBe Some("input")
          case _ => fail("Expected actual purpose stdin admission failure")
        }
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe text
      } finally { driver.close(); fixture.close() }
    }
  }

  "E3 Purpose output retains its actual stdout ceiling" should afterWord(
    "in spec:process-execution-runtime, example:E3, rules:R6, phase:sync-runtime-20261103-01") {
    "reject truncated actual cat-file output without producing a candidate or changing HEAD and index" in {
      Given("docs/spec/process-execution-runtime.md R6 E3: a real large committed blob and a smaller finite stdout grant")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver), purposeLimits = _purpose_limits.copy(stdoutBytes = Some(65536L)))
      val original = "完全な本文を保持する\n" * 25000
      val text = "既" + original.drop(1)
      try {
        initialize(fixture, Map("selected.txt" -> original))
        Files.writeString(fixture.checkout.resolve("selected.txt"), text)
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(
          GitPath.parseC("selected.txt").toOption.get, Some(text), Some(text))))
        When("the owning typed Git UoW reads the actual committed blob through cat-file")
        val rejected = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request)).toOption.get
        Then("the incomplete actual capture cannot become a successful candidate")
        rejected.outcome should not be GitExecutionOutcome.Succeeded
        rejected.value shouldBe None
        rejected.valueC.isFaillure shouldBe true
        rejected.processResult.stdout.truncated shouldBe true
        rejected.processResult.stdout.content.size should be <= 65536
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe text
      } finally { driver.close(); fixture.close() }
    }
  }

  "E6 Same-hunk repair of a complete staged candidate" should afterWord(
    "in spec:typed-git-execution, example:E6, rules:Purpose-specific-candidates") {
    "install the repaired candidate and preserve independent work" in {
      Given("a fully staged failed candidate and unrelated staged and unstaged changes")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      val prior = "candidate broken\n"
      val repaired = "candidate repaired\n"
      val path = GitPath.parseC("selected.txt").toOption.get
      try {
        initialize(fixture, Map("selected.txt" -> "original\n", "unrelated.txt" -> "base\n", "ongoing.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), prior)
        Files.writeString(fixture.checkout.resolve("unrelated.txt"), "independent staged\n")
        setup(fixture.checkout, "add", "--", "selected.txt", "unrelated.txt")
        Files.writeString(fixture.checkout.resolve("ongoing.txt"), "independent unstaged\n")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val initial = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId,
          GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some(prior), Some(prior)))))).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        When("the same-hunk repair is prepared against the actual prior candidate")
        val candidate = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId,
          GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some(prior), Some(repaired))), Some(initial.tree))))
          .toOption.get.valueC.toOption.get
        Then("preparation leaves HEAD, the index and worktree unchanged")
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe prior
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "independent staged\n"
        Files.readString(fixture.checkout.resolve("ongoing.txt")) shouldBe "independent unstaged\n"
        When("the repaired candidate is installed")
        GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        Then("the commit and index contain the repair and independent work remains")
        val entry = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeEntries(candidate.tree, selectionId))
          .toOption.get.valueC.toOption.get.find(_.path == path).get.entry.get
        GitExecutionSpecSupport.execute(fixture, GitOperation.BlobContent(entry.blob)).toOption.get.valueC.toOption.get.text shouldBe Some(repaired)
        GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption shouldBe Some(candidate.projectedIndex)
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe repaired
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "independent staged\n"
        Files.readString(fixture.checkout.resolve("ongoing.txt")) shouldBe "independent unstaged\n"
        val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get.valueC.toOption.get
        remaining.map(_.path.value).toSet shouldBe Set("unrelated.txt", "ongoing.txt")
        remaining.find(_.path.value == "unrelated.txt").get.indexCode shouldBe 'M'
        remaining.find(_.path.value == "ongoing.txt").get.worktreeCode shouldBe 'M'
      } finally { driver.close(); fixture.close() }
    }
  }

  "E5 Complete selection of a staged addition" should afterWord(
    "in spec:typed-git-execution, example:E5, rules:Purpose-specific-candidates, phase:RS-PREP-01") {
    "install the complete added file while retaining unrelated staged and worktree content" in {
      Given("docs/spec/typed-git-execution.md E5: an older staged addition, its complete current text and unrelated staged, unstaged and untracked work")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      val staged = "original addition\n"
      val complete = staged + "selected append\n"
      val path = GitPath.parseC("selected.txt").toOption.get
      try {
        initialize(fixture, Map("unrelated.txt" -> "base\n", "ongoing.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), staged)
        Files.writeString(fixture.checkout.resolve("unrelated.txt"), "excluded staged\n")
        setup(fixture.checkout, "add", "--", "selected.txt", "unrelated.txt")
        Files.writeString(fixture.checkout.resolve("selected.txt"), complete)
        Files.writeString(fixture.checkout.resolve("ongoing.txt"), "excluded unstaged\n")
        Files.writeString(fixture.checkout.resolve("untracked.txt"), "excluded untracked\n")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some(complete), Some(complete))))
        When("the typed Git UoW prepares the explicitly selected complete addition")
        val prepared = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request)).toOption.get
        Then("preparation succeeds while the source HEAD, index bytes and worktree remain unchanged")
        prepared.outcome shouldBe GitExecutionOutcome.Succeeded
        val candidate = prepared.valueC.toOption.get
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe complete
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "excluded staged\n"
        Files.readString(fixture.checkout.resolve("ongoing.txt")) shouldBe "excluded unstaged\n"
        Files.readString(fixture.checkout.resolve("untracked.txt")) shouldBe "excluded untracked\n"
        When("the separate typed Git UoW installs the prepared complete addition")
        val installed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get
        Then("the commit and projected index contain the complete file and preserve every unrelated change")
        installed.outcome shouldBe GitExecutionOutcome.Succeeded
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(candidate.commit)
        GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption shouldBe Some(candidate.projectedIndex)
        val entry = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeEntries(candidate.tree, selectionId))
          .toOption.get.valueC.toOption.get.find(_.path == path).get.entry.get
        GitExecutionSpecSupport.execute(fixture, GitOperation.BlobContent(entry.blob)).toOption.get.valueC.toOption.get.text shouldBe Some(complete)
        val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get.valueC.toOption.get
        remaining.map(_.path.value).toSet shouldBe Set("unrelated.txt", "ongoing.txt", "untracked.txt")
        remaining.find(_.path.value == "unrelated.txt").get.indexCode shouldBe 'M'
        remaining.find(_.path.value == "unrelated.txt").get.worktreeCode shouldBe ' '
        remaining.find(_.path.value == "ongoing.txt").get.indexCode shouldBe ' '
        remaining.find(_.path.value == "ongoing.txt").get.worktreeCode shouldBe 'M'
        val pending = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(candidate.commit)).toOption.get.valueC.toOption.get.text
        pending should include("+excluded staged")
        pending should not include("selected.txt")
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe complete
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "excluded staged\n"
        Files.readString(fixture.checkout.resolve("ongoing.txt")) shouldBe "excluded unstaged\n"
        Files.readString(fixture.checkout.resolve("untracked.txt")) shouldBe "excluded untracked\n"
      } finally { driver.close(); fixture.close() }
    }

    "refuse a partial selection of the same staged addition without changing source HEAD or index" in {
      Given("docs/spec/typed-git-execution.md E5: a staged addition and a distinct partial purpose in its current worktree")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      val staged = "original addition\n"
      val selected = "selected append\n"
      val complete = staged + selected
      try {
        initialize(fixture, Map("unrelated.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), staged)
        Files.writeString(fixture.checkout.resolve("unrelated.txt"), "excluded staged\n")
        setup(fixture.checkout, "add", "--", "selected.txt", "unrelated.txt")
        Files.writeString(fixture.checkout.resolve("selected.txt"), complete)
        Files.writeString(fixture.checkout.resolve("untracked.txt"), "excluded untracked\n")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(
          GitPath.parseC("selected.txt").toOption.get, Some(complete), Some(selected))))
        When("the typed Git UoW prepares only the partial purpose from the added file")
        val rejected = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request))
        Then("the typed refusal preserves HEAD, the exact live index and all current content")
        rejected.isFaillure shouldBe true
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption shouldBe Some(index)
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe complete
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "excluded staged\n"
        Files.readString(fixture.checkout.resolve("untracked.txt")) shouldBe "excluded untracked\n"
      } finally { driver.close(); fixture.close() }
    }
  }

  "Purpose-specific native candidates" should {
    "commit originally unstaged shared-file content before independent staged content without changing excluded work" in {
      Given("independent staged and unstaged purposes in one file and unrelated staged, unstaged and untracked work")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      val original = "one\ntwo\nthree\nfour\nfive\nsix\nseven\n"
      val staged = original.replace("one", "staged purpose")
      val selected = original.replace("seven", "unstaged purpose")
      val complete = staged.replace("seven", "unstaged purpose")
      try {
        initialize(fixture, Map("selected.txt" -> original, "unrelated.txt" -> "base\n", "ongoing.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), staged)
        Files.writeString(fixture.checkout.resolve("unrelated.txt"), "excluded staged\n")
        setup(fixture.checkout, "add", "--", "selected.txt", "unrelated.txt")
        Files.writeString(fixture.checkout.resolve("selected.txt"), complete)
        Files.writeString(fixture.checkout.resolve("ongoing.txt"), "excluded unstaged\n")
        Files.writeString(fixture.checkout.resolve("untracked.txt"), "excluded untracked\n")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val originalindex = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(
          GitPath.parseC("selected.txt").toOption.get, Some(complete), Some(selected))))
        When("the typed UoW prepares the originally unstaged purpose without staging the live worktree")
        val candidate = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request))
          .toOption.get.valueC.toOption.get
        Then("preparation creates native candidate objects but preserves the original index bytes and HEAD")
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe originalindex
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        When("an owning consumer installs that candidate through the separate typed operation")
        val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get
        Then("the actual first commit contains only the unstaged purpose and the original staged purpose remains staged")
        committed.outcome shouldBe GitExecutionOutcome.Succeeded
        val first = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        first shouldBe candidate.commit
        val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(first)).toOption.get.valueC.toOption.get.text
        remaining should include("+staged purpose")
        remaining should include("+excluded staged")
        remaining should not include("+unstaged purpose")
        val nextindex = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val next = GitPurposeRequest(first, nextindex, Vector(GitPurposeChange(
          GitPath.parseC("selected.txt").toOption.get, Some(complete), Some(complete))))
        When("the second independent purpose is prepared and installed after its actual predecessor")
        val second = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, next))
          .toOption.get.valueC.toOption.get
        GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, second)).toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        Then("the selected file is clean and all excluded content and staging intent survive both commits")
        val dirty = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get.valueC.toOption.get
        dirty.map(_.path.value).toSet shouldBe Set("unrelated.txt", "ongoing.txt", "untracked.txt")
        dirty.find(_.path.value == "unrelated.txt").get.indexCode shouldBe 'M'
        dirty.find(_.path.value == "ongoing.txt").get.worktreeCode shouldBe 'M'
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe complete
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "excluded staged\n"
        Files.readString(fixture.checkout.resolve("ongoing.txt")) shouldBe "excluded unstaged\n"
        Files.readString(fixture.checkout.resolve("untracked.txt")) shouldBe "excluded untracked\n"
        When("a completed candidate is supplied again")
        GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, second)).isSuccess shouldBe false
        Then("its old parent cannot create a duplicate commit")
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(second.commit)
      } finally { driver.close(); fixture.close() }
    }

    "project an admitted repair delta into the selected worktree while preserving independent staged meaning" in {
      Given("an actual prepared B candidate and an independent staged A remainder")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      val original = "one\ntwo\nthree\nfour\nfive\nsix\nseven\n"
      val staged = original.replace("one", "staged A")
      val selected = original.replace("seven", "broken B")
      val complete = staged.replace("seven", "broken B")
      val repaired = selected.replace("broken B", "repaired B")
      try {
        initialize(fixture, Map("selected.txt" -> original, "unrelated.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), staged)
        setup(fixture.checkout, "add", "--", "selected.txt")
        Files.writeString(fixture.checkout.resolve("selected.txt"), complete)
        Files.writeString(fixture.checkout.resolve("unrelated.txt"), "ongoing excluded\n")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val path = GitPath.parseC("selected.txt").toOption.get
        val initial = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId,
          GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some(complete), Some(selected)))))).toOption.get.valueC.toOption.get
        When("the consumer supplies the actual prior candidate tree as the repair baseline")
        val candidate = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId,
          GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some(complete), Some(repaired))), Some(initial.tree))))
          .toOption.get.valueC.toOption.get
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe complete
        GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        Then("only the repair delta changes the original worktree and A remains staged against the accepted repaired B")
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe complete.replace("broken B", "repaired B")
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "ongoing excluded\n"
        val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(candidate.commit)).toOption.get.valueC.toOption.get.text
        remaining should include("+staged A")
        remaining should not include("+broken B")
      } finally { driver.close(); fixture.close() }
    }

    "retain the prior projection through a second repair of the first purpose" in {
      Given("two fully staged paths, a first repair and an unrelated staged file")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver), selectedScopes = Vector("selected.txt", "test.txt"))
      try {
        initialize(fixture, Map("selected.txt" -> "old source\n", "test.txt" -> "old test\n", "other.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), "staged source\n")
        Files.writeString(fixture.checkout.resolve("test.txt"), "staged test\n")
        Files.writeString(fixture.checkout.resolve("other.txt"), "independent\n")
        setup(fixture.checkout, "add", "--", "selected.txt", "test.txt", "other.txt")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val source = GitPath.parseC("selected.txt").toOption.get
        val test = GitPath.parseC("test.txt").toOption.get
        val first = Vector(GitPurposeChange(source, Some("staged source\n"), Some("staged source\n")),
          GitPurposeChange(test, Some("staged test\n"), Some("staged test\n")))
        def _prepare_(request: GitPurposeRequest) = GitExecutionSpecSupport.execute(fixture,
          GitOperation.PreparePurposeCandidate(selectionId, request))
        val initial = _prepare_(GitPurposeRequest(parent, index, first)).toOption.get.valueC.toOption.get
        val corrected = Vector(first(0).copy(content = Some("fixed source\n")), first(1).copy(content = Some("fixed test\n")))
        val prior = _prepare_(GitPurposeRequest(parent, index, corrected, Some(initial.tree))).toOption.get.valueC.toOption.get
        val latest = corrected.updated(1, corrected(1).copy(content = Some("fixed test again\n")))
        val plain = GitPurposeRequest(parent, index, latest, Some(prior.tree))
        val before = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        When("the same source is prepared through the retained prior candidate")
        _prepare_(plain).toOption.get.outcome should not be GitExecutionOutcome.Succeeded
        val request = GitPurposeRepairRequest(plain, prior)
        val candidate = _prepare_(request).toOption.get.valueC.toOption.get
        val third = latest.updated(1, latest(1).copy(content = Some("fixed test third\n")))
        val nested = GitPurposeRepairRequest(GitPurposeRequest(parent, index, third, Some(candidate.tree)), candidate)
        _prepare_(nested).toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        Then("preparation leaves the live checkout intact and rejects misbound projected facts")
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe before
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe "staged source\n"
        Files.readString(fixture.checkout.resolve("test.txt")) shouldBe "staged test\n"
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        _prepare_(GitPurposeRepairRequest(plain, prior.copy(projectedIndex = index))).isSuccess shouldBe false
        val wrong = plain.copy(baselineTree = Some(initial.tree))
        _prepare_(GitPurposeRepairRequest(wrong, prior)).isSuccess shouldBe false
        When("the normal typed commit installs the verified projection")
        GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        Then("both repairs are installed and independent staging survives")
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe "fixed source\n"
        Files.readString(fixture.checkout.resolve("test.txt")) shouldBe "fixed test again\n"
        val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(candidate.commit)).toOption.get.valueC.toOption.get.text
        remaining should include("+independent")
        remaining should not include("staged source")
        remaining should not include("staged test")
      } finally { driver.close(); fixture.close() }
    }

    "preserve disjoint same-path remainder and refuse a subsequent overlapping repair or source drift" in {
      Given("a selected purpose with separate staged and worktree changes")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      val original = "one\ntwo\nthree\nfour\nfive\nsix\nseven\neight\nnine\nten\neleven\ntwelve\nthirteen\n"
      val staged = original.replace("one\n", "staged\n")
      val selected = original.replace("seven\n", "broken\n")
      val captured = staged.replace("seven\n", "broken\n").replace("thirteen\n", "worktree\n")
      try {
        initialize(fixture, Map("selected.txt" -> original))
        Files.writeString(fixture.checkout.resolve("selected.txt"), staged)
        setup(fixture.checkout, "add", "--", "selected.txt")
        Files.writeString(fixture.checkout.resolve("selected.txt"), captured)
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val path = GitPath.parseC("selected.txt").toOption.get
        def _request_(content: String, baseline: Option[GitObjectId] = None) =
          GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some(captured), Some(content))), baseline)
        def _prepare_(value: GitPurposeRequest) = GitExecutionSpecSupport.execute(fixture,
          GitOperation.PreparePurposeCandidate(selectionId, value))
        val initial = _prepare_(_request_(selected)).toOption.get.valueC.toOption.get
        val first = selected.replace("broken", "first")
        val prior = _prepare_(_request_(first, Some(initial.tree))).toOption.get.valueC.toOption.get
        val second = first.replace("first", "second")
        val valid = GitPurposeRepairRequest(_request_(second, Some(prior.tree)), prior)
        val candidate = _prepare_(valid).toOption.get.valueC.toOption.get
        When("a repair also changes the independently staged hunk")
        val overlap = GitPurposeRepairRequest(_request_(second.replace("one\n", "overlap\n"), Some(prior.tree)), prior)
        _prepare_(overlap).toOption.get.outcome should not be GitExecutionOutcome.Succeeded
        When("the captured source drifts")
        Files.writeString(fixture.checkout.resolve("selected.txt"), captured + "drift\n")
        _prepare_(valid).isSuccess shouldBe false
        Files.writeString(fixture.checkout.resolve("selected.txt"), captured)
        GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        Then("the committed correction and both independent deltas survive")
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe captured.replace("broken", "second")
        val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(candidate.commit)).toOption.get.valueC.toOption.get.text
        remaining should include("+staged")
        remaining should not include("+worktree")
      } finally { driver.close(); fixture.close() }
    }

    "materialize the actual candidate into a distinct admitted empty validation workspace" in {
      Given("a fixed separately granted validation workspace and excluded dirty source content")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver), validationWorkspace = true)
      try {
        initialize(fixture, Map("selected.txt" -> "base\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), "candidate\nexcluded remainder\n")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(GitPath.parseC("selected.txt").toOption.get,
          Some("candidate\nexcluded remainder\n"), Some("candidate\n"))))
        val candidate = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request))
          .toOption.get.valueC.toOption.get
        When("the typed purpose operation materializes only the actual native candidate")
        val materialized = GitExecutionSpecSupport.execute(fixture, GitOperation.MaterializePurposeCandidate(selectionId,
          candidate, WorkspaceId.parseC("purpose-validation").toOption.get)).toOption.get
        Then("normal product checks can consume candidate content while source work and staging remain intact")
        materialized.outcome shouldBe GitExecutionOutcome.Succeeded
        Files.readString(fixture.root.resolve("validation/selected.txt")) shouldBe "candidate\n"
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe "candidate\nexcluded remainder\n"
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption shouldBe Some(index)
        val workareas = fixture.root.resolve("workareas")
        def _retained_paths_(): Set[Path] = Using.resource(Files.walk(workareas))(_.iterator().asScala.toSet)
        val retained = _retained_paths_()
        When("materialization repeatedly reconstructs private indexes before refusing the occupied workspace")
        (1 to 3).foreach { _ =>
          GitExecutionSpecSupport.execute(fixture, GitOperation.MaterializePurposeCandidate(selectionId,
            candidate, WorkspaceId.parseC("purpose-validation").toOption.get)).isSuccess shouldBe false
          Then("each settled refusal releases its allocated work area and private candidate inputs")
          _retained_paths_() shouldBe retained
        }
        Then("existing validation content is preserved rather than cleaned indiscriminately")
        Files.readString(fixture.root.resolve("validation/selected.txt")) shouldBe "candidate\n"
      } finally { driver.close(); fixture.close() }
    }

    "refuse stale selected content and binary input before changing source HEAD or index" in {
      Given("a real dirty file and actual parent/index facts")
      Vector("stale", "binary").foreach { kind =>
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver))
        try {
          initialize(fixture, Map("selected.txt" -> "base\n"))
          val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
          val bytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
          val content = if (kind == "binary") "binary\u0000input" else "actual changed\n"
          Files.writeString(fixture.checkout.resolve("selected.txt"), content)
          val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(GitPath.parseC("selected.txt").toOption.get,
            Some("different expected content\n"), Some("purpose\n"))))
          When("preparation observes unsupported or different actual worktree content")
          GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request)).isSuccess shouldBe false
          Then("no source commit, staging or cleanup discards the original work")
          GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
          Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe bytes
          Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe content
        } finally { driver.close(); fixture.close() }
      }
    }
  }

  "Worktree porcelain" should {
    "preserve no-main, ambiguous and unavailable observations and reject incomplete records" in {
      Given("NUL-delimited worktree identities including paths with spaces")
      val fixture = GitExecutionSpecSupport.create(checkoutName = "source checkout")
      try {
        val source = fixture.checkout.toRealPath().toString
        val oid = GitExecutionSpecSupport.objectId.value
        val prefix = s"worktree $source\u0000HEAD $oid\u0000branch refs/heads/feature\u0000\u0000"
        val main = s"worktree /tmp/main checkout\u0000HEAD $oid\u0000branch refs/heads/main\u0000prunable missing\u0000\u0000"
        val other = s"worktree /tmp/other\u0000HEAD $oid\u0000branch refs/heads/main\u0000\u0000"
        When("the parser observes no main, stale main or multiple candidates")
        val none = GitExecutionSpecSupport.parse(fixture, GitOperation.Worktrees, prefix).toOption.get
        val stale = GitExecutionSpecSupport.parse(fixture, GitOperation.Worktrees, prefix + main).toOption.get
        val ambiguous = GitExecutionSpecSupport.parse(fixture, GitOperation.Worktrees, prefix + main + other).toOption.get
        Then("the caller receives each distinct observation without an invented selection")
        none.count(_.branch.exists(_.value == "main")) shouldBe 0
        stale.last.prunable shouldBe true
        ambiguous.count(_.branch.exists(_.value == "main")) shouldBe 2
        GitExecutionSpecSupport.parse(fixture, GitOperation.Worktrees, prefix.dropRight(1)).isLeft shouldBe true
        GitExecutionSpecSupport.parse(fixture, GitOperation.Worktrees, main).isLeft shouldBe true
      } finally fixture.close()
    }
  }

  "E4 Explicit same-hunk Purpose worktree projection" should afterWord(
    "in spec:typed-git-execution, example:E4, rules:Purpose-specific-candidates, phase:sync-runtime-20261104-08") {
    "keep the current candidate separate from an explicitly integrated later-purpose worktree" in {
      Given("a prior candidate and a later-purpose edit overlapping the repaired assertion in the same hunk")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver), validationWorkspace = true)
      val original = "mode=original\nactual shouldBe initial\n"
      val prior = "mode=current\nactual shouldBe initial\n"
      val captured = "mode=current\nactual shouldBe initial // independently intended later purpose\n"
      val corrected = "mode=current\nactual shouldBe expected\n"
      val integrated = "mode=current\nactual shouldBe expected // independently intended later purpose\n"
      try {
        initialize(fixture, Map("selected.txt" -> original, "unrelated.txt" -> "excluded original\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), captured)
        Files.writeString(fixture.checkout.resolve("unrelated.txt"), "excluded ongoing work\n")
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val path = GitPath.parseC("selected.txt").toOption.get
        val baseline = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId,
          GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some(captured), Some(prior))))))
          .toOption.get.valueC.toOption.get
        val change = GitPurposeChange(path, Some(captured), Some(corrected),
          Some(GitPurposeWorktreeProjection(Some(integrated))))
        When("the owning UoW prepares and materializes the current correction with its distinct explicit root projection")
        val candidate = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId,
          GitPurposeRequest(parent, index, Vector(change), Some(baseline.tree)))).toOption.get.valueC.toOption.get
        val materialized = GitExecutionSpecSupport.execute(fixture, GitOperation.MaterializePurposeCandidate(selectionId,
          candidate, WorkspaceId.parseC("purpose-validation").toOption.get)).toOption.get
        Then("normal candidate validation sees only the current purpose and the source remains untouched")
        candidate.request.changes shouldBe Vector(change)
        materialized.outcome shouldBe GitExecutionOutcome.Succeeded
        Files.readString(fixture.root.resolve("validation/selected.txt")) shouldBe corrected
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe captured
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "excluded ongoing work\n"
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        When("the separate typed commit installs the exact reconstructed request")
        val installed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get
        Then("HEAD contains the current correction while the original worktree retains the integrated later meaning")
        installed.outcome shouldBe GitExecutionOutcome.Succeeded
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(candidate.commit)
        GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption shouldBe Some(candidate.projectedIndex)
        val entry = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeEntries(candidate.tree, selectionId))
          .toOption.get.valueC.toOption.get.find(_.path == path).get.entry.get
        GitExecutionSpecSupport.execute(fixture, GitOperation.BlobContent(entry.blob)).toOption.get.valueC.toOption.get.text shouldBe Some(corrected)
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe integrated
        Files.readString(fixture.checkout.resolve("unrelated.txt")) shouldBe "excluded ongoing work\n"
        val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get.valueC.toOption.get
        remaining.find(_.path == path).get.worktreeCode shouldBe 'M'
      } finally { driver.close(); fixture.close() }
    }

    "refuse missing baselines and malformed explicit text without changing the observed source" in {
      Given("a current candidate and malformed explicit projection requests over one admitted path")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      try {
        initialize(fixture, Map("selected.txt" -> "original\n"))
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val path = GitPath.parseC("selected.txt").toOption.get
        Files.writeString(fixture.checkout.resolve("selected.txt"), "captured\n")
        val change = GitPurposeChange(path, Some("captured\n"), Some("corrected\n"))
        val malformed = Vector(
          change.copy(worktreeProjection = null),
          change.copy(worktreeProjection = Some(null)),
          change.copy(worktreeProjection = Some(GitPurposeWorktreeProjection(null))),
          change.copy(worktreeProjection = Some(GitPurposeWorktreeProjection(Some(null)))),
          change.copy(worktreeProjection = Some(GitPurposeWorktreeProjection(Some("binary\u0000text")))),
          change.copy(worktreeProjection = Some(GitPurposeWorktreeProjection(Some(new String(Array(0xd800.toChar)))))))
        val requests = malformed.map(value => GitPurposeRequest(parent, index, Vector(value), Some(index))) :+
          GitPurposeRequest(parent, index, Vector(change.copy(worktreeProjection =
            Some(GitPurposeWorktreeProjection(Some("integrated\n"))))))
        When("the typed preparation receives each malformed request or an explicit projection without a baseline")
        requests.foreach { request =>
          GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request)).isSuccess shouldBe false
        }
        Then("none can produce a candidate or mutate the actual source observations")
        GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe "captured\n"
      } finally { driver.close(); fixture.close() }
    }

    "refuse actual source drift and preserve a same-hunk staged conflict despite an explicit worktree resolution" in {
      Given("independent actual drift and staged-conflict scenarios with otherwise valid explicit root projections")
      Vector("drift", "staged-conflict").foreach { kind =>
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver))
        try {
          initialize(fixture, Map("selected.txt" -> "original\n"))
          val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          if (kind == "staged-conflict") {
            Files.writeString(fixture.checkout.resolve("selected.txt"), "independent staged meaning\n")
            setup(fixture.checkout, "add", "--", "selected.txt")
          }
          val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
          val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
          val actual = if (kind == "drift") "changed after capture\n" else "captured later meaning\n"
          Files.writeString(fixture.checkout.resolve("selected.txt"), actual)
          val change = GitPurposeChange(GitPath.parseC("selected.txt").toOption.get,
            Some("captured later meaning\n"), Some("current correction\n"),
            Some(GitPurposeWorktreeProjection(Some("integrated later meaning\n"))))
          When("normal preparation checks actual source facts and projects the independent staged remainder")
          val prepared = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId,
            GitPurposeRequest(parent, index, Vector(change), Some(index))))
          Then("an explicit root projection cannot bypass either refusal or modify source work")
          if (kind == "drift") prepared.isSuccess shouldBe false
          else {
            val result = prepared.toOption.get
            result.outcome shouldBe GitExecutionOutcome.Failed(1)
            result.processResult.termination shouldBe ProcessExecutionTermination.Exited(1)
            result.value shouldBe None
          }
          GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption shouldBe Some(parent)
          Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe indexbytes
          Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe actual
        } finally { driver.close(); fixture.close() }
      }
    }

    "distinguish explicit root deletion from an absent projection" in {
      Given("an existing selected file and an explicitly accepted root deletion after a current-purpose correction")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      try {
        initialize(fixture, Map("selected.txt" -> "original\n"))
        val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val index = GitExecutionSpecSupport.execute(fixture, GitOperation.IndexTree).toOption.get.valueC.toOption.get
        val path = GitPath.parseC("selected.txt").toOption.get
        Files.writeString(fixture.checkout.resolve("selected.txt"), "captured\n")
        val request = GitPurposeRequest(parent, index, Vector(GitPurposeChange(path, Some("captured\n"), Some("corrected\n"),
          Some(GitPurposeWorktreeProjection(None)))), Some(index))
        When("the owning UoW prepares and separately installs the explicit deletion")
        val candidate = GitExecutionSpecSupport.execute(fixture, GitOperation.PreparePurposeCandidate(selectionId, request))
          .toOption.get.valueC.toOption.get
        Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe "captured\n"
        val installed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitPurposeCandidate(selectionId, candidate)).toOption.get
        Then("only the installed worktree is deleted while the accepted current candidate still contains its correction")
        installed.outcome shouldBe GitExecutionOutcome.Succeeded
        Files.exists(fixture.checkout.resolve("selected.txt")) shouldBe false
        val entry = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeEntries(candidate.tree, selectionId))
          .toOption.get.valueC.toOption.get.find(_.path == path).get.entry.get
        GitExecutionSpecSupport.execute(fixture, GitOperation.BlobContent(entry.blob)).toOption.get.valueC.toOption.get.text shouldBe Some("corrected\n")
      } finally { driver.close(); fixture.close() }
    }
  }

  "Selected committed-tree observations" should {
    "observe literal regular entries and absence in selection order independently of live index and worktree changes" in {
      Given("a committed tree with equal-content regular files, an executable and literal Unicode, TAB, LF and pathspec-like names")
      val names = Vector("missing.txt", "run.sh", "nested/leaf", "[x].txt", "日本\t語\n.txt")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(permission = WorkspacePermission.ReadOnly, driver = Some(driver), selectedScopes = names)
      try {
        initialize(fixture, names.tail.map(_ -> "same bytes\n").toMap ++ Map("x.txt" -> "outside\n"))
        setup(fixture.checkout, "update-index", "--chmod=+x", "run.sh")
        setup(fixture.checkout, "commit", "-m", "executable fixture")
        val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val metadata = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitMetadata(head)).toOption.get.valueC.toOption.get
        Files.writeString(fixture.checkout.resolve("run.sh"), "staged live bytes\n")
        setup(fixture.checkout, "add", "--", "run.sh")
        Files.writeString(fixture.checkout.resolve("run.sh"), "unstaged live bytes\n")
        Files.writeString(fixture.checkout.resolve("missing.txt"), "live only\n")
        val index = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        When("the ordinary typed UoW requests only the host's selection from the observed committed tree")
        val observed = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeEntries(metadata.tree, selectionId)).toOption.get
        val entries = observed.valueC.toOption.get
        val blobs = entries.flatMap(_.entry.map(_.blob))
        val content = GitExecutionSpecSupport.execute(fixture, GitOperation.BlobContent(blobs.head)).toOption.get
        Then("missing committed paths remain absent and every selected regular mode/blob retains its exact identity and order")
        observed.outcome shouldBe GitExecutionOutcome.Succeeded
        observed.selectedPaths.map(_.value) shouldBe names
        entries.map(_.path.value) shouldBe names
        entries.head.entry shouldBe None
        entries.tail.map(_.entry.get.mode) shouldBe Vector("100755", "100644", "100644", "100644")
        blobs.distinct should have size 1
        content.valueC.toOption.get.bytes shouldBe "same bytes\n".getBytes(StandardCharsets.UTF_8).toVector
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe index
        Files.readString(fixture.checkout.resolve("run.sh")) shouldBe "unstaged live bytes\n"
        Files.readString(fixture.checkout.resolve("missing.txt")) shouldBe "live only\n"
      } finally { driver.close(); fixture.close() }
    }

    "observe actual ignore rules for tracked literal filenames without modifying the index" in {
      Given("tracked literal paths and a read-only selected Git operation")
      val driver = new LocalProcessExecutionDriver()
      val names = Vector(".scalafix.conf", ":literal")
      val fixture = create(driver = Some(driver), permission = WorkspacePermission.ReadOnly, selectedScopes = names)
      try {
        initialize(fixture, names.map(_ -> "tracked\n").toMap)
        val index = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        When("the same selected paths are checked with no rule, an exclusion, and an exception")
        val none = GitExecutionSpecSupport.execute(fixture, GitOperation.CheckIgnore(selectionId)).toOption.get
        Files.writeString(fixture.checkout.resolve(".gitignore"), ".*\n")
        val excluded = GitExecutionSpecSupport.execute(fixture, GitOperation.CheckIgnore(selectionId)).toOption.get
        Files.writeString(fixture.checkout.resolve(".gitignore"), ".*\n!/.scalafix.conf\n")
        val included = GitExecutionSpecSupport.execute(fixture, GitOperation.CheckIgnore(selectionId)).toOption.get
        Then("the result preserves the exact ordered paths and reported rule while the index remains unchanged")
        none.valueC.toOption.get.map(_.disposition) shouldBe Vector.fill(2)(GitIgnoreDisposition.NoRule)
        excluded.valueC.toOption.get.head.disposition shouldBe GitIgnoreDisposition.Excluded(GitIgnoreRule(".gitignore", 1, ".*"))
        included.valueC.toOption.get.head.disposition shouldBe GitIgnoreDisposition.IncludedByException(GitIgnoreRule(".gitignore", 2, "!/.scalafix.conf"))
        included.valueC.toOption.get.map(_.path.value) shouldBe names
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe index
      } finally { driver.close(); fixture.close() }
    }

    "deny ignore observations outside the exact declared selection and authority" in {
      Given("the selected operation, an unknown selection, dynamic paths, and missing grants")
      val fixture = create()
      val denied = create(capabilityGranted = false)
      val workspace = create(workspaceGranted = false)
      try {
        val unknown = GitOperation.CheckIgnore(GitSelectionId.parseC("unknown").toOption.get)
        val dynamic = fixture.target.copy(selection = Some(GitSelectionParameters(selectionId,
          Vector(GitPath.parseC("outside").toOption.get))))
        When("admission is requested for each unauthorized intent")
        val results = Vector(GitExecutionAdmission.resolveC(fixture.context, fixture.target, unknown),
          GitExecutionAdmission.resolveC(fixture.context, dynamic, GitOperation.CheckIgnore(selectionId)),
          GitExecutionAdmission.resolveC(denied.context, denied.target, GitOperation.CheckIgnore(selectionId)),
          GitExecutionAdmission.resolveC(workspace.context, workspace.target, GitOperation.CheckIgnore(selectionId)))
        Then("none is admitted and no process starts")
        results.foreach(_.isFaillure shouldBe true)
        fixture.profile.driver.executions shouldBe empty
        denied.profile.driver.executions shouldBe empty
        workspace.profile.driver.executions shouldBe empty
      } finally { fixture.close(); denied.close(); workspace.close() }
    }

    "reject incomplete malformed failed and unconfirmed ignore observations" in {
      Given("a host selected path and receipts that cannot support a positive observation")
      val valid = result(".gitignore\u00001\u0000.*\u0000./selected.txt\u0000")
      val receipts = Vector(result(".gitignore\u00001\u0000.*\u0000./foreign\u0000"),
        result(".gitignore\u00001\u0000.*\u0000./selected.txt"),
        result(".gitignore\u00001\u0000.*\u0000./selected.txt\u0000.gitignore\u00001\u0000.*\u0000./selected.txt\u0000"),
        result(".gitignore\u00001\u0000.*\u0000./selected.txt\u0000", ProcessExecutionTermination.Exited(1)),
        valid.copy(stdout = valid.stdout.copy(truncated = true)),
        valid.copy(stderr = valid.stderr.copy(truncated = true)),
        result("", ProcessExecutionTermination.Exited(128)),
        result("", ProcessExecutionTermination.TerminationUnconfirmed))
      val fixtures = receipts.map(raw => create(outputs = Map(GitOperationKind.CheckIgnore -> raw)))
      try {
        When("the typed UoW consumes each receipt")
        val observed = fixtures.map(GitExecutionSpecSupport.execute(_, GitOperation.CheckIgnore(selectionId)).toOption.get)
        Then("none exposes a typed value")
        observed.foreach(_.value shouldBe None)
        observed.take(6).foreach(_.outcome shouldBe a[GitExecutionOutcome.InvalidOutput])
        observed(6).outcome shouldBe GitExecutionOutcome.Failed(128)
        observed(7).outcome shouldBe GitExecutionOutcome.Incomplete(ProcessExecutionTermination.TerminationUnconfirmed)
      } finally fixtures.foreach(_.close())
    }

    "refuse real directories symlinks and gitlinks rather than projecting them as regular files or absence" in {
      Given("ordinary committed trees containing each unsupported entry kind at the exact selected path")
      Vector("directory", "symlink", "gitlink").foreach { kind =>
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver), selectedScopes = Vector("unsupported"))
        try {
          initialize(fixture, Map("keep.txt" -> "keep\n"))
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          kind match {
            case "directory" =>
              Files.createDirectory(fixture.checkout.resolve("unsupported"))
              Files.writeString(fixture.checkout.resolve("unsupported/file"), "nested\n")
              setup(fixture.checkout, "add", "--", "unsupported")
            case "symlink" =>
              Files.createSymbolicLink(fixture.checkout.resolve("unsupported"), Paths.get("keep.txt"))
              setup(fixture.checkout, "add", "--", "unsupported")
            case _ => setup(fixture.checkout, "update-index", "--add", "--cacheinfo", "160000", head.value, "unsupported")
          }
          setup(fixture.checkout, "commit", "-m", "unsupported entry fixture")
          val tree = GitExecutionSpecSupport.execute(fixture, GitOperation.Tree).toOption.get.valueC.toOption.get
          When("the typed selected observation reads that actual committed entry")
          val observed = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeEntries(tree, selectionId)).toOption.get
          Then("the complete successful Git process is retained but no regular-entry vector is exposed")
          observed.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          observed.outcome shouldBe a[GitExecutionOutcome.InvalidOutput]
          observed.value shouldBe None
        } finally { driver.close(); fixture.close() }
      }
    }

    "project complete SHA-1 and SHA-256 records while refusing malformed unexpected duplicate or incomplete observations" in {
      Given("a finite literal selection and complete native record shapes for both object ID lengths")
      val names = Vector("missing", "日本\t語\n.txt", "[literal]")
      val fixture = create(selectedScopes = names)
      try {
        Vector(40, 64).foreach { length =>
          val tree = GitObjectId.parseC("a" * length).toOption.get
          val blob = GitObjectId.parseC("b" * length).toOption.get
          val operation = GitOperation.TreeEntries(tree, selectionId)
          val row = s"100644 blob ${blob.value}\t${names(1)}\u0000"
          val executable = s"100755 blob ${blob.value}\t${names(2)}\u0000"
          val malformed = Vector(row.dropRight(1), row + row, row + "extra\u0000", row.replace("100644", "120000"),
            row.replace("100644", "040000"), row.replace("100644", "160000"), row.replace("100644", "100664"),
            row.replace("blob", "tree"), row.replace("blob", "commit"), row.replace("blob", "blob extra"),
            row.replace(blob.value, "0" * length), row.replace(blob.value, "B" * length),
            row.replace(blob.value, "b" * (if (length == 40) 64 else 40)),
            row.replace(names(1), "../escape"), row.replace(names(1), "outside"), row.replace("\t", " "))
          When("the selected parser receives native-order records, complete empty output and malformed records")
          val valid = parse(fixture, operation, executable + row)
          val empty = parse(fixture, operation, "")
          val rejected = malformed.map(parse(fixture, operation, _))
          val metadata = fixture.definitions.find(_._git_metadata.get.kind == operation.kind).get._git_metadata.get
          val damaged = Vector(result(row, truncated = true).stdout, result(row).stdout.copy(byteCount = 1L),
            ProcessExecutionCapture(Vector[Byte](-61, 40), 2L, false)).map(GitOutputParser.parse(operation, metadata, _, 0))
          Then("only complete regular observations produce exactly one result per selected path in host order")
          valid.toOption shouldBe Some(Vector(GitSelectedTreeEntry(GitPath.parseC(names.head).toOption.get, None),
            GitSelectedTreeEntry(GitPath.parseC(names(1)).toOption.get, Some(GitRegularTreeEntry("100644", blob))),
            GitSelectedTreeEntry(GitPath.parseC(names(2)).toOption.get, Some(GitRegularTreeEntry("100755", blob)))))
          empty.toOption shouldBe Some(names.map(name => GitSelectedTreeEntry(GitPath.parseC(name).toOption.get, None)))
          (rejected ++ damaged).foreach(_.isLeft shouldBe true)
        }
      } finally fixture.close()
    }

    "preserve explicit absence and host order for generated subsets of complete selected records" in {
      Given("twelve finite selected paths with independently generated presence and executable modes")
      val names = Vector.tabulate(12)(n => s"path$n")
      val fixture = create(selectedScopes = names)
      val observations = for {
        length <- Gen.oneOf(40, 64)
        states <- Gen.listOfN(names.size, Gen.oneOf(0, 1, 2))
      } yield length -> states
      try {
        When("complete records arrive in reverse selection order for each generated committed tree")
        val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(48), Prop.forAll(observations) { case (length, states) =>
          val tree = GitObjectId.parseC("a" * length).toOption.get
          val blob = GitObjectId.parseC("b" * length).toOption.get
          val expected = names.zip(states).map { case (name, state) =>
            GitSelectedTreeEntry(GitPath.parseC(name).toOption.get,
              if (state == 0) None else Some(GitRegularTreeEntry(if (state == 1) "100644" else "100755", blob)))
          }
          val records = expected.reverse.flatMap(value => value.entry.map(entry =>
            s"${entry.mode} blob ${entry.blob.value}\t${value.path.value}\u0000")).mkString
          parse(fixture, GitOperation.TreeEntries(tree, selectionId), records).toOption.contains(expected)
        })
        Then("every generated observation projects exactly the selected order with no invented regular entry")
        withClue(checked.toString) { checked.passed shouldBe true }
      } finally fixture.close()
    }

    "enforce the admitted stdout ceiling during a real selected-tree process" in {
      Given("two committed long literal filenames whose ls-tree output exceeds the explicit 128-byte host ceiling")
      val driver = new LocalProcessExecutionDriver()
      val names = Vector("a" * 200, "b" * 200)
      val fixture = create(driver = Some(driver), selectedScopes = names, treeStdoutBytes = 128L)
      try {
        initialize(fixture, names.map(_ -> "same\n").toMap)
        val tree = GitExecutionSpecSupport.execute(fixture, GitOperation.Tree).toOption.get.valueC.toOption.get
        When("the typed UoW reads the selected tree through the ordinary bounded local driver")
        val observed = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeEntries(tree, selectionId)).toOption.get
        Then("the retained bounded capture stays incomplete and cannot become regular entries or absence")
        observed.value shouldBe None
        observed.outcome shouldBe GitExecutionOutcome.Incomplete(observed.processResult.termination)
        observed.processResult.stdout.truncated shouldBe true
        observed.processResult.stdout.content.size should be <= 128
      } finally {
        try {
          if (driver.terminationConfirmed) driver.close()
          else intercept[IllegalStateException](driver.close())
        } finally fixture.close()
      }
    }

    "retain incomplete failed and overflow receipts without turning unusable execution into absent entries" in {
      Given("selected-tree receipts with damaged captures and unsuccessful process completion")
      val complete = result(s"100644 blob ${objectId.value}\tselected.txt\u0000")
      val invalid = Vector(complete.copy(stdout = complete.stdout.copy(truncated = true)),
        complete.copy(stdout = complete.stdout.copy(byteCount = 1L)),
        complete.copy(stderr = complete.stderr.copy(truncated = true)),
        complete.copy(stderr = complete.stderr.copy(byteCount = 1L)))
      val terminals = Vector(ProcessExecutionTermination.TimedOut, ProcessExecutionTermination.Cancelled,
        ProcessExecutionTermination.TerminationUnconfirmed, ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout))
      val receipts = invalid ++ Vector(result("", ProcessExecutionTermination.Exited(128))) ++ terminals.map(result("", _))
      val fixtures = receipts.map(raw => create(outputs = Map(GitOperationKind.TreeEntries -> raw)))
      try {
        When("the ordinary UoW consumes each actual selected-tree receipt")
        val observed = fixtures.map(GitExecutionSpecSupport.execute(_, GitOperation.TreeEntries(objectId, selectionId)).toOption.get)
        Then("no unusable observation has a value and each result retains its exact process receipt")
        observed.take(invalid.size).foreach(_.outcome shouldBe a[GitExecutionOutcome.InvalidOutput])
        observed(invalid.size).outcome shouldBe GitExecutionOutcome.Failed(128)
        observed.takeRight(terminals.size).map(_.outcome) shouldBe terminals.map(GitExecutionOutcome.Incomplete.apply)
        observed.zip(receipts).foreach { case (typed, raw) =>
          typed.value shouldBe None
          typed.processResult shouldBe raw
          typed.selectedPaths.map(_.value) shouldBe Vector("selected.txt")
        }
      } finally fixtures.foreach(_.close())
    }
  }

  "Read-only typed Git preflight" should {
    "admit fixed directory narrowing without a broad stage program and with zero native effects" in {
      Given("only fixed selected stage authority, a dirty child and an untracked sibling")
      val fixture = create(selectedPath = "owned", excludedOperations = Set(GitOperationKind.StageFullState))
      try {
        initialize(fixture, Map("owned/child.txt" -> "initial\n"))
        Files.writeString(fixture.checkout.resolve("owned/child.txt"), "changed\n")
        Files.writeString(fixture.checkout.resolve("owned/sibling.txt"), "excluded\n")
        val index = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val head = Files.readAllBytes(fixture.checkout.resolve(".git/refs/heads/main")).toVector
        val child = Files.readAllBytes(fixture.checkout.resolve("owned/child.txt")).toVector
        val sibling = Files.readAllBytes(fixture.checkout.resolve("owned/sibling.txt")).toVector
        val target = GitTarget(workspaceId, Some(GitSelectionParameters(selectionId,
          Vector(GitPath.parseC("owned/child.txt").toOption.get))))
        When("public preflight checks each fixed stage operation with the concrete child selection")
        val admitted = Vector(GitOperation.StageSelected(selectionId), GitOperation.StageSelectedAll(selectionId))
          .map(GitExecutionPreflight.validateC(fixture.context, target, _))
        Then("both admit without launching a process or changing HEAD, index, selected or excluded bytes")
        admitted.foreach(_.toOption shouldBe Some(()))
        fixture.definitions.exists(_._git_metadata.exists(_.kind == GitOperationKind.StageFullState)) shouldBe false
        fixture.profile.driver.executions shouldBe empty
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe index
        Files.readAllBytes(fixture.checkout.resolve(".git/refs/heads/main")).toVector shouldBe head
        Files.readAllBytes(fixture.checkout.resolve("owned/child.txt")).toVector shouldBe child
        Files.readAllBytes(fixture.checkout.resolve("owned/sibling.txt")).toVector shouldBe sibling
      } finally fixture.close()
    }

    "never bypass fixed path or grant refusals through a simultaneously registered broad stage" in {
      Given("both fixed and broad stage programs and component grants varied only for the fixed capability")
      val fixture = create(selectedPath = "owned")
      val operation = GitOperation.StageSelectedAll(selectionId)
      val fixedcapability = capability(operation.kind)
      val target = GitTarget(workspaceId, Some(GitSelectionParameters(selectionId,
        Vector(GitPath.parseC("owned/child.txt").toOption.get))))
      val deniedgrants = fixture.definitions.filterNot(_.capability == fixedcapability).map(x => ProcessExecutionGrant(x.capability))
      val incompatiblegrants = fixture.definitions.map(x => ProcessExecutionGrant(x.capability,
        if (x.capability == fixedcapability) limits.copy(argumentCount = Some(limits.argumentCount.get + 1L)) else ProcessExecutionLimits.empty))
      try {
        When("preflight and UoW encounter absent or incompatible fixed grants while the base remains granted")
        val grantrefusals = Vector(deniedgrants, incompatiblegrants).map { grants =>
          val admission = ProcessExecutionAdmission.forComponentsC(fixture.policy, Map(owner -> grants)).toOption.get
          val context = contextFor(fixture.root, Some(fixture.workspace), Some(admission), fixture.profile.driver)
          val preflight = GitExecutionPreflight.validateC(context, target, operation)
          val executed = GitExecutionSpecSupport.execute(fixture.copy(context = context, target = target), operation)
          preflight.isFaillure && executed.isFaillure
        }
        val outside = Vector("owned-other/child.txt", "outside.txt").map { name =>
          val crossed = GitTarget(workspaceId, Some(GitSelectionParameters(selectionId, Vector(GitPath.parseC(name).toOption.get))))
          GitExecutionPreflight.validateC(fixture.context, crossed, operation).isFaillure &&
            GitExecutionSpecSupport.execute(fixture.copy(target = crossed), operation).isFaillure
        }
        Then("the fixed denial is final for both routes and no driver invocation uses the broader authority")
        grantrefusals shouldBe Vector(true, true)
        outside shouldBe Vector(true, true)
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "retain current workspace and component authority when fixed stage selection data is supplied" in {
      Given("fixed directory programs under missing grants, read-only workspaces and a foreign component")
      val fixtures = Vector(() => create(selectedPath = "owned", capabilityGranted = false),
        () => create(selectedPath = "owned", workspaceGranted = false),
        () => create(selectedPath = "owned", permission = WorkspacePermission.ReadOnly),
        () => create(selectedPath = "owned", component = ComponentId("org.goldenport.spec.OtherGitOwner")))
      fixtures.foreach { make =>
        val fixture = make()
        val target = GitTarget(workspaceId, Some(GitSelectionParameters(selectionId,
          Vector(GitPath.parseC("owned/child.txt").toOption.get))))
        try {
          When("the fixed child intent enters public preflight and the actual UoW")
          val preflight = GitExecutionPreflight.validateC(fixture.context, target, GitOperation.StageSelectedAll(selectionId))
          val executed = GitExecutionSpecSupport.execute(fixture.copy(target = target), GitOperation.StageSelectedAll(selectionId))
          Then("per-call data carries no workspace, write or component authority")
          preflight.isFaillure shouldBe true
          executed.isFaillure shouldBe true
          fixture.profile.driver.executions shouldBe empty
        } finally fixture.close()
      }
      Given("an admitted owning workspace and a target for a foreign workspace")
      val fixture = create(selectedPath = "owned")
      try {
        val target = GitTarget(WorkspaceId.parseC("foreign-project").toOption.get,
          Some(GitSelectionParameters(selectionId, Vector(GitPath.parseC("owned/child.txt").toOption.get))))
        When("the selected child is addressed through another workspace")
        val refused = GitExecutionPreflight.validateC(fixture.context, target, GitOperation.StageSelectedAll(selectionId))
        Then("the workspace crossing refuses before any process")
        refused.isFaillure shouldBe true
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "admit the current selection without executing or changing native source state" in {
      Given("an ordinary local fixture with an admitted component, workspace and selected Git program")
      val fixture = create()
      try {
        initialize(fixture, Map("selected.txt" -> "initial\n"))
        Files.writeString(fixture.checkout.resolve("selected.txt"), "later\n")
        val index = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
        val head = Files.readAllBytes(fixture.checkout.resolve(".git/refs/heads/main")).toVector
        val source = Files.readAllBytes(fixture.checkout.resolve("selected.txt")).toVector
        When("the public preflight checks the exact same typed StageSelectedAll intent")
        val admitted = GitExecutionPreflight.validateC(fixture.context, fixture.target,
          GitOperation.StageSelectedAll(selectionId))
        Then("it returns only Unit, starts no process and preserves index, HEAD and source bytes")
        admitted.toOption shouldBe Some(())
        fixture.profile.driver.executions shouldBe empty
        Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector shouldBe index
        Files.readAllBytes(fixture.checkout.resolve(".git/refs/heads/main")).toVector shouldBe head
        Files.readAllBytes(fixture.checkout.resolve("selected.txt")).toVector shouldBe source
      } finally fixture.close()
    }

    "refuse absent or crossed execution authority and malformed intent without a process" in {
      Given("fixtures missing workspace, component or capability authority")
      val fixtures = Vector(() => create(workspaceInstalled = false), () => create(processInstalled = false),
        () => create(capabilityGranted = false), () => create(workspaceGranted = false),
        () => create(permission = WorkspacePermission.ReadOnly),
        () => create(component = ComponentId("org.goldenport.spec.OtherGitOwner")))
      When("preflight delegates each current scope to ordinary framework admission")
      val observations = fixtures.map { make =>
        val fixture = make()
        try {
          val admitted = GitExecutionPreflight.validateC(fixture.context, fixture.target,
            GitOperation.StageSelectedAll(selectionId)).isSuccess
          (admitted, fixture.profile.driver.executions.isEmpty)
        } finally fixture.close()
      }
      Then("every missing or crossed authority refuses without a process")
      observations.foreach { case (admitted, idle) =>
        admitted shouldBe false
        idle shouldBe true
      }
      Given("an otherwise admitted fixture and invalid or foreign typed intent")
      val fixture = create()
      try {
        When("public preflight receives null fields or another workspace")
        val operation = GitOperation.StageSelectedAll(selectionId)
        val wrongtarget = GitTarget(WorkspaceId.parseC("foreign-project").toOption.get)
        val refusals = Vector(GitExecutionPreflight.validateC(null, fixture.target, operation),
          GitExecutionPreflight.validateC(fixture.context, null, operation),
          GitExecutionPreflight.validateC[Unit](fixture.context, fixture.target, null),
          GitExecutionPreflight.validateC(fixture.context, fixture.target, GitOperation.StageSelectedAll(null)),
          GitExecutionPreflight.validateC(fixture.context, wrongtarget, operation))
        Then("invalid values and foreign workspaces return typed failures without launching Git")
        refusals.forall(!_.isSuccess) shouldBe true
        When("generated unknown selections enter the same public admission route")
        val selectors = Gen.chooseNum(1, 100000).map(n => GitSelectionId.parseC("unregistered-" + n).toOption.get)
        val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(32), Prop.forAll(selectors) { selection =>
          !GitExecutionPreflight.validateC(fixture.context, fixture.target,
            GitOperation.StageSelectedAll(selection)).isSuccess && fixture.profile.driver.executions.isEmpty
        })
        Then("all generated selectors are refused and no process starts")
        withClue(checked.toString) { checked.passed shouldBe true }
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "keep actual UnitOfWork execution subject to its current component authority" in {
      Given("a successful preflight in the owning component scope")
      val fixture = create()
      try {
        GitExecutionPreflight.validateC(fixture.context, fixture.target,
          GitOperation.StageSelectedAll(selectionId)).isSuccess shouldBe true
        val context = contextFor(fixture.root, Some(fixture.workspace), Some(fixture.admission),
          fixture.profile.driver, ComponentId("org.goldenport.spec.OtherGitOwner"))
        When("the ordinary typed UnitOfWork executes the same intent under another component")
        val denied = GitExecutionSpecSupport.execute(fixture.copy(context = context), GitOperation.StageSelectedAll(selectionId))
        Then("the old Unit observation conveys no authority and no process starts")
        denied.isSuccess shouldBe false
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }
  }

  "Typed Git protocol" should {
    "E1 Existing five-argument result creation" should afterWord(
      "in spec:typed-git-result-selection, example:E1, rules:R1, phase:CC-02") {
      "preserve source creation and the five-argument JVM entry points with empty selection metadata" in {
        Given("R1: existing callers construct a typed result without selection metadata")
        val target = GitTarget(workspaceId)
        val raw = result("main\n")
        When("the existing companion apply and constructor receive their original five arguments")
        val applied = GitExecutionResult(target, GitOperation.Branch, GitExecutionOutcome.Succeeded, Some("main"), raw)
        val constructed = new GitExecutionResult(target, GitOperation.Branch, GitExecutionOutcome.Succeeded, Some("main"), raw)
        Then("both retain their original values and JVM signatures while exposing an empty selected path vector")
        Vector(applied, constructed).foreach { typed =>
          typed.valueC.toOption shouldBe Some("main")
          typed.processResult shouldBe raw
          typed.selectedPaths shouldBe empty
        }
        classOf[GitExecutionResult[?]].getConstructors.exists(_.getParameterCount == 5) shouldBe true
        GitExecutionResult.getClass.getMethods.exists(method => method.getName == "apply" && method.getParameterCount == 5) shouldBe true
      }
    }

    "E2 Failed selected Git commit" should afterWord(
      "in spec:typed-git-result-selection, example:E2, rules:R2, phase:CC-02") {
      "refuse an empty physical selection without dispatching a commit for a missing future path" in {
        Given("R2: an ordinary repository with an initial commit and a host-selected path absent from that repository")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver), selectedPath = "missing.txt")
        try {
          setup(fixture.checkout, "init", "--initial-branch=main")
          setup(fixture.checkout, "config", "user.name", "Fixture")
          setup(fixture.checkout, "config", "user.email", "fixture@example.invalid")
          Files.writeString(fixture.checkout.resolve("tracked.txt"), "initial\n")
          setup(fixture.checkout, "add", "--", "tracked.txt")
          setup(fixture.checkout, "commit", "-m", "fixture initial")
          val operation = GitOperation.CommitSelected(selectionId)
          val before = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          When("the owning typed UoW derives the physical selection through ordinary Git")
          val committed = GitExecutionSpecSupport.execute(fixture, operation)
          val after = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          Then("the typed failure retains the actual empty probe receipt and leaves HEAD unchanged")
          committed.isSuccess shouldBe true
          val typed = committed.toOption.get
          typed.operation shouldBe operation
          typed.outcome shouldBe a[GitExecutionOutcome.InvalidOutput]
          typed.selectedPaths shouldBe empty
          typed.value shouldBe None
          typed.valueC.isFaillure shouldBe true
          typed.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          typed.processResult.stdout.content shouldBe empty
          typed.processResult.stderr.truncated shouldBe false
          typed.processResult.stderr.byteCount shouldBe typed.processResult.stderr.content.size.toLong
          val stderr = new String(typed.processResult.stderr.content.toArray, StandardCharsets.UTF_8)
          stderr shouldBe empty
          after shouldBe before
        } finally { driver.close(); fixture.close() }
      }
    }

    "DC-P65-CLOSURE-SELECTION-001 Physical selected commits" should {
      "commit only actual staged changes within declared scopes and preserve unrelated index and worktree bytes" in {
        Given("a logical directory scope, unchanged tracked files, a future missing file and unrelated staged and unstaged work")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver), selectedPath = "scope",
          selectedScopes = Vector("scope", "unchanged.txt", ".scalafix.conf"))
        try {
          initialize(fixture, Map("scope/changed.txt" -> "old\n", "scope/deleted.txt" -> "deleted\n",
            "scope/old.txt" -> "renamed\n", "scope/untouched.txt" -> "same\n", "unchanged.txt" -> "same\n",
            "unrelated-staged.txt" -> "old\n", "unrelated-worktree.txt" -> "old\n"))
          val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          Files.writeString(fixture.checkout.resolve("scope/changed.txt"), "changed\n")
          Files.delete(fixture.checkout.resolve("scope/deleted.txt"))
          Files.move(fixture.checkout.resolve("scope/old.txt"), fixture.checkout.resolve("scope/new.txt"))
          Files.writeString(fixture.checkout.resolve("scope/added.txt"), "added\n")
          Files.writeString(fixture.checkout.resolve("unrelated-staged.txt"), "staged\n")
          setup(fixture.checkout, "add", "--all", "--", ".")
          Files.writeString(fixture.checkout.resolve("unrelated-staged.txt"), "staged plus unstaged\n")
          Files.writeString(fixture.checkout.resolve("unrelated-worktree.txt"), "unstaged\n")
          val statusbefore = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get.valueC.toOption.get
            .filterNot(_.path.value.startsWith("scope/"))
          When("the typed UoW prepares and executes CommitSelected")
          val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitSelected(selectionId)).toOption.get
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val tree = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeChanges(parent, head)).toOption.get.valueC.toOption.get
          val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingPaths(head)).toOption.get.valueC.toOption.get
          val statusafter = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get.valueC.toOption.get
          Then("additions, deletions and both rename endpoints are committed while declarations and unrelated work stay out")
          val expected = Vector("scope/added.txt", "scope/changed.txt", "scope/deleted.txt", "scope/new.txt", "scope/old.txt")
          committed.outcome shouldBe GitExecutionOutcome.Succeeded
          committed.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          committed.selectedPaths.map(_.value) shouldBe expected
          tree.map(_.path.value) shouldBe expected
          tree.filter(_.status == "D").map(_.path.value).toSet shouldBe Set("scope/deleted.txt", "scope/old.txt")
          tree.filter(_.status == "A").map(_.path.value).toSet shouldBe Set("scope/added.txt", "scope/new.txt")
          remaining.map(_.value) shouldBe Vector("unrelated-staged.txt")
          statusafter shouldBe statusbefore
          Files.readString(fixture.checkout.resolve("unrelated-staged.txt")) shouldBe "staged plus unstaged\n"
          Files.readString(fixture.checkout.resolve("unrelated-worktree.txt")) shouldBe "unstaged\n"
          Files.exists(fixture.checkout.resolve(".scalafix.conf")) shouldBe false
        } finally { driver.close(); fixture.close() }
      }

      "refuse a selected path with staged and unstaged changes before mutating its index or creating a commit" in {
        Given("a selected file whose staged content differs from its worktree content")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver))
        try {
          initialize(fixture, Map("selected.txt" -> "initial\n"))
          Files.writeString(fixture.checkout.resolve("selected.txt"), "staged\n")
          setup(fixture.checkout, "add", "--", "selected.txt")
          Files.writeString(fixture.checkout.resolve("selected.txt"), "unstaged\n")
          val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val before = GitExecutionSpecSupport.execute(fixture, GitOperation.SelectedIndexChanges(selectionId, parent)).toOption.get.valueC.toOption.get
          When("the typed UoW checks selected worktree cleanliness before the closed commit")
          val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitSelected(selectionId)).toOption.get
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val after = GitExecutionSpecSupport.execute(fixture, GitOperation.SelectedIndexChanges(selectionId, parent)).toOption.get.valueC.toOption.get
          Then("the actual diff exit refuses the commit and the staged blob, worktree and HEAD remain intact")
          committed.outcome shouldBe GitExecutionOutcome.Failed(1)
          committed.processResult.termination shouldBe ProcessExecutionTermination.Exited(1)
          committed.value shouldBe None
          committed.selectedPaths.map(_.value) shouldBe Vector("selected.txt")
          head shouldBe parent
          after shouldBe before
          before should have size 1
          Files.readString(fixture.checkout.resolve("selected.txt")) shouldBe "unstaged\n"
        } finally { driver.close(); fixture.close() }
      }

      "keep a staged rename endpoint outside the selection out of the selected commit" in {
        Given("a staged rename from an admitted directory into an unrelated directory")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver), selectedPath = "scope")
        try {
          initialize(fixture, Map("scope/old.txt" -> "same\n", "outside/keep.txt" -> "keep\n"))
          val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          Files.move(fixture.checkout.resolve("scope/old.txt"), fixture.checkout.resolve("outside/new.txt"))
          setup(fixture.checkout, "add", "--all", "--", ".")
          When("CommitSelected derives no-rename physical changes inside its admitted scope")
          val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitSelected(selectionId)).toOption.get
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val tree = GitExecutionSpecSupport.execute(fixture, GitOperation.TreeChanges(parent, head)).toOption.get.valueC.toOption.get
          val remaining = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingPaths(head)).toOption.get.valueC.toOption.get
          Then("only the admitted deletion commits and the outside addition remains staged")
          committed.outcome shouldBe GitExecutionOutcome.Succeeded
          committed.selectedPaths.map(_.value) shouldBe Vector("scope/old.txt")
          tree.map(change => change.path.value -> change.status) shouldBe Vector("scope/old.txt" -> "D")
          remaining.map(_.value) shouldBe Vector("outside/new.txt")
          Files.readString(fixture.checkout.resolve("outside/new.txt")) shouldBe "same\n"
        } finally { driver.close(); fixture.close() }
      }

      "stop at malformed incomplete failed empty or out-of-scope probes without dispatching another process" in {
        Given("bounded probe receipts with invalid paths, record boundaries, byte counts, terminals and selection sizes")
        val valid = result("selected.txt\u0000")
        val receipts = Vector(result(), result("selected.txt"), result("selected.txt\u0000selected.txt\u0000"),
          result("../escape\u0000"), result("outside.txt\u0000"), result("selected.txt/child\u0000outside\u0000"),
          result(Vector.tabulate(257)(n => s"scope/file$n\u0000").mkString),
          valid.copy(stdout = valid.stdout.copy(truncated = true)),
          valid.copy(stdout = valid.stdout.copy(byteCount = 100L)),
          valid.copy(stderr = valid.stderr.copy(truncated = true)),
          valid.copy(stdout = ProcessExecutionCapture(Vector[Byte](-61, 40), 2L, false)),
          result("", ProcessExecutionTermination.Exited(128)),
          result("", ProcessExecutionTermination.TerminationUnconfirmed))
        receipts.foreach { raw =>
          val fixture = create(outputs = Map(GitOperationKind.CommitSelected -> raw))
          try {
            When("the actual UoW processes the bounded selection-probe receipt")
            val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitSelected(selectionId)).toOption.get
            Then("no usable commit value or broad selection is manufactured and the actual receipt remains intact")
            committed.value shouldBe None
            committed.outcome should not be GitExecutionOutcome.Succeeded
            committed.processResult shouldBe raw
            committed.selectedPaths shouldBe empty
            fixture.profile.driver.executions should have size 1
            fixture.profile.driver.executions.head.effectiveArguments shouldBe
              GitProgramDefinition.prefix ++ Vector("--literal-pathspecs", "diff", "--cached", "--no-ext-diff",
                "--no-textconv", "--no-renames", "--name-only", "-z", "HEAD", "--", "selected.txt")
          } finally fixture.close()
        }
      }

      "retain physical paths and inherited authority for actual selected commit failures" in {
        Given("an actual staged selected change and an unchanged declaration, with a Git index lock preventing commit")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver), selectedScopes = Vector("selected.txt", "future.txt"))
        try {
          initialize(fixture, Map("selected.txt" -> "initial\n"))
          Files.writeString(fixture.checkout.resolve("selected.txt"), "staged\n")
          setup(fixture.checkout, "add", "--", "selected.txt")
          val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val before = GitExecutionSpecSupport.execute(fixture, GitOperation.SelectedIndexChanges(selectionId, parent)).toOption.get.valueC.toOption.get
          Files.writeString(fixture.checkout.resolve(".git/index.lock"), "fixture lock\n")
          When("the probes complete and ordinary Git refuses the physical selected commit")
          val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitSelected(selectionId)).toOption.get
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val after = GitExecutionSpecSupport.execute(fixture, GitOperation.SelectedIndexChanges(selectionId, parent)).toOption.get.valueC.toOption.get
          Then("the commit failure retains actual physical selection and stderr while HEAD and staged blobs stay intact")
          committed.outcome shouldBe GitExecutionOutcome.Failed(128)
          committed.processResult.termination shouldBe ProcessExecutionTermination.Exited(128)
          committed.selectedPaths.map(_.value) shouldBe Vector("selected.txt")
          committed.value shouldBe None
          new String(committed.processResult.stderr.content.toArray, StandardCharsets.UTF_8) should include("index.lock")
          head shouldBe parent
          after shouldBe before
        } finally { driver.close(); fixture.close() }
      }

      "stop on unusable worktree-check receipts and preserve inherited execution policy on all closed subprocesses" in {
        Given("a complete physical probe followed by worktree refusal, incomplete capture, unexpected output or uncertain termination")
        val selection = result("scope/changed.txt\u0000")
        val receipts = Vector(result("", ProcessExecutionTermination.Exited(1)), result("unexpected"),
          result().copy(stderr = result("warning").stdout), result(truncated = true),
          result().copy(stderr = ProcessExecutionCapture(Vector.empty, 1L, false)),
          result("", ProcessExecutionTermination.TerminationUnconfirmed))
        receipts.foreach { raw =>
          val driver = new GitSelectedCommitSpecDriver(Vector(selection, raw))
          val fixture = create(driver = Some(driver), selectedPath = "scope",
            selectedScopes = Vector("scope", "future.txt"))
          try {
            val original = GitExecutionAdmission.resolveC(fixture.context, fixture.target,
              GitOperation.CommitSelected(selectionId)).toOption.get
            When("the same UoW executes the fixed selection and clean-worktree probes")
            val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitSelected(selectionId)).toOption.get
            Then("no commit launches and both subprocesses inherit the admitted capability, binding, environment and limits")
            committed.value shouldBe None
            committed.outcome should not be GitExecutionOutcome.Succeeded
            committed.processResult shouldBe raw
            committed.selectedPaths.map(_.value) shouldBe Vector("scope/changed.txt")
            driver.executions should have size 2
            driver.executions.foreach { execution =>
              execution.request.capability shouldBe original.request.capability
              execution.definition.capability shouldBe original.definition.capability
              execution.definition._executable_location shouldBe original.definition._executable_location
              execution.definition._environment shouldBe original.definition._environment
              execution.definition._git_metadata.get.binding should be theSameInstanceAs original.definition._git_metadata.get.binding
              execution.definition.maximumLimits shouldBe original.definition.maximumLimits
              execution.effectiveLimits shouldBe original.effectiveLimits
              execution.request shouldBe original.request
              GitExecutionAdmission.validateGenericExecutionC(execution).isFaillure shouldBe true
            }
            driver.executions(1).effectiveArguments shouldBe GitProgramDefinition.prefix ++
              Vector("--literal-pathspecs", "diff", "--quiet", "--no-ext-diff", "--no-textconv", "--", "scope/changed.txt")
          } finally fixture.close()
        }
      }

      "deny every selected-commit launch without both the actual component capability and Manage workspace grant" in {
        Given("a selected commit with either absent component capability, absent workspace grant or ReadOnly workspace permission")
        val fixtures = Vector(create(capabilityGranted = false), create(workspaceGranted = false),
          create(permission = WorkspacePermission.ReadOnly), create(component = ComponentId("org.other.Owner")))
        try {
          When("the current typed UoW interprets CommitSelected")
          val attempts = fixtures.map(GitExecutionSpecSupport.execute(_, GitOperation.CommitSelected(selectionId)))
          Then("admission fails before any preparation or commit subprocess starts")
          attempts.foreach(_.isFaillure shouldBe true)
          fixtures.foreach(_.profile.driver.executions shouldBe empty)
        } finally fixtures.foreach(_.close())
      }
    }

    "E3 GIT-DIAG-01 Safe Git failure diagnostics" should afterWord(
      "in spec:typed-git-execution, example:E3, rules:GIT-DIAG-01, phase:CC-04") {
      "present bounded typed failure metadata while preserving the raw receipt and selection" in {
        Given("closed Git failure outcomes and actual process receipts containing private output and identity text")
        val target = GitTarget(workspaceId)
        val selection = GitSelectionId.parseC("secret-selection-token").toOption.get
        val paths = Vector(GitPath.parseC("secret-selected-path.txt").toOption.get)
        val operation = GitOperation.CommitSelected(selection)
        val stdout = "secret-stdout-diagnostic" + ("s" * 4096)
        val stderr = "secret-stderr-diagnostic" + ("e" * 4096)
        val reason = "secret-invalid-output-diagnostic"
        val identity = "secret-program-identity"
        val cases = Vector(
          (GitExecutionOutcome.Failed(128), ProcessExecutionTermination.Exited(128),
            "failed(exitCode=128)", "exited(exitCode=128)"),
          (GitExecutionOutcome.Incomplete(ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout)),
            ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout),
            "incomplete(output-limit-exceeded(stream=stdout))", "output-limit-exceeded(stream=stdout)"),
          (GitExecutionOutcome.Incomplete(ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stderr)),
            ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stderr),
            "incomplete(output-limit-exceeded(stream=stderr))", "output-limit-exceeded(stream=stderr)"),
          (GitExecutionOutcome.Incomplete(ProcessExecutionTermination.TerminationUnconfirmed),
            ProcessExecutionTermination.TerminationUnconfirmed, "incomplete(termination-unconfirmed)", "termination-unconfirmed"),
          (GitExecutionOutcome.InvalidOutput(reason), ProcessExecutionTermination.Exited(0), "invalid-output", "exited(exitCode=0)"),
          (GitExecutionOutcome.ConflictObservationRequired, ProcessExecutionTermination.Exited(1),
            "conflict-observation-required", "exited(exitCode=1)"),
          (GitExecutionOutcome.Succeeded, ProcessExecutionTermination.Exited(0), "succeeded-without-value", "exited(exitCode=0)"))
        cases.foreach { case (outcome, termination, outcometag, terminationtag) =>
          val raw = result(stdout, termination).copy(stderr = result(stderr).stdout, safeProgramIdentity = identity)
          val typed = GitExecutionResult(target, operation, outcome, None, raw, paths)
          When("the caller requests an unavailable typed value")
          val failure = typed.valueC
          val presentation = failure.toString
          Then("the structured failure includes only deterministic operation, outcome, termination and capture metadata")
          failure.isFaillure shouldBe true
          presentation should include("git.execution.result")
          presentation should include("complete successful typed Git value")
          presentation should include("operation=commit-selected")
          presentation should include(s"outcome=$outcometag;")
          presentation should include(s"termination=$terminationtag;")
          presentation should include(s"stdout={byteCount=${raw.stdout.byteCount},retainedBytes=${raw.stdout.content.size},truncated=false}")
          presentation should include(s"stderr={byteCount=${raw.stderr.byteCount},retainedBytes=${raw.stderr.content.size},truncated=false}")
          presentation.length should be < 1024
          presentation shouldBe typed.valueC.toString
          Vector("secret-stdout-diagnostic", "secret-stderr-diagnostic", reason, identity,
            selection.value, paths.head.value, workspaceId.value).foreach { secret =>
            presentation should not include secret
          }
          And("the original operation, failed outcome, absent value, receipt and ordered selection remain unchanged")
          typed.target shouldBe target
          typed.operation shouldBe operation
          typed.outcome shouldBe outcome
          typed.value shouldBe None
          typed.processResult shouldBe raw
          typed.processResult should be theSameInstanceAs raw
          typed.selectedPaths shouldBe paths
          typed.selectedPaths should be theSameInstanceAs paths
        }
      }

      "retain termination uncertainty alongside output overflow evidence" in {
        Given("an unconfirmed PendingDiff termination with a truncated capture and a larger observed byte count")
        val raw = result("secret-pending-diff", ProcessExecutionTermination.TerminationUnconfirmed, truncated = true)
          .copy(stdout = ProcessExecutionCapture("secret-pending-diff".getBytes(StandardCharsets.UTF_8).toVector, 142652L, true))
        val outcome = GitExecutionOutcome.Incomplete(ProcessExecutionTermination.TerminationUnconfirmed)
        val typed = GitExecutionResult(GitTarget(workspaceId), GitOperation.PendingDiff(objectId), outcome, None, raw)
        When("the caller requests the unavailable diff value")
        val failure = typed.valueC
        val presentation = failure.toString
        Then("the diagnostic reports both facts without settling the termination or exposing the retained diff")
        failure.isFaillure shouldBe true
        presentation should include("operation=pending-diff")
        presentation should include("outcome=incomplete(termination-unconfirmed);")
        presentation should include("termination=termination-unconfirmed;")
        presentation should include(s"stdout={byteCount=142652,retainedBytes=${raw.stdout.content.size},truncated=true}")
        presentation should include("stderr={byteCount=0,retainedBytes=0,truncated=false}")
        Vector("output-limit-exceeded", "not-executed", "not-started", "secret-pending-diff").foreach { absent =>
          presentation should not include absent
        }
        typed.outcome shouldBe outcome
        typed.processResult should be theSameInstanceAs raw
        typed.processResult.termination shouldBe ProcessExecutionTermination.TerminationUnconfirmed
        typed.processResult.stdout.byteCount shouldBe 142652L
        typed.processResult.stdout.truncated shouldBe true
        typed.selectedPaths shouldBe empty
      }

      "return the identical successful typed value without failure diagnostics" in {
        Given("a complete successful Branch result with its original raw receipt")
        val raw = result("main\n")
        val typed = GitExecutionResult(GitTarget(workspaceId), GitOperation.Branch,
          GitExecutionOutcome.Succeeded, Some("main"), raw)
        When("the caller requests the successful typed value")
        val value = typed.valueC
        Then("the existing successful Consequence and raw result remain identical")
        value shouldBe Consequence.success("main")
        value.toOption shouldBe Some("main")
        typed.processResult should be theSameInstanceAs raw
        typed.selectedPaths shouldBe empty
      }
    }

    "E4 CAND-BUDGET-01 Pending diff admission" should afterWord(
      "in spec:typed-git-execution, example:E4, rules:CAND-BUDGET-01, phase:CC-04") {
      "tighten only stdout to the smaller of the selected property and explicit host ceiling" in {
        Given("admitted host ceilings above and below independently selected ordinary diff properties")
        val cases = Vector((1048576L, None, 1048576L),
          (1048576L, Some(262144L), 262144L), (131072L, Some(1048576L), 131072L),
          (1048576L, Some(1L), 1L), (16777216L, None, 1048576L),
          (16777216L, Some(16777216L), 16777216L), (16777216L, Some(1048577L), 1048577L),
          (2097152L, Some(16777216L), 2097152L), (1048576L, Some(16777216L), 1048576L))
        cases.foreach { case (hostbytes, selectedbytes, expectedbytes) =>
          val fixture = create(diffStdoutBytes = hostbytes)
          try {
            val values = selectedbytes.map(bytes => GitDiffParameters.key -> ConfigurationValue.NumberValue(BigDecimal(bytes))).toMap
            fixture.context.runtime.setResolvedParameters(ResolvedParameters.fromComponentConfiguration(
              Configuration(values), "git-diff-spec", None))
            When("typed UoW admission resolves PendingDiff and the unrelated Branch operation")
            val diff = GitExecutionAdmission.resolveC(fixture.context, fixture.target, GitOperation.PendingDiff(objectId)).toOption.get
            val branch = GitExecutionAdmission.resolveC(fixture.context, fixture.target, GitOperation.Branch).toOption.get
            Then("PendingDiff cannot widen host authority and every other limit and operation remains unchanged")
            diff.effectiveLimits shouldBe limits.copy(stdoutBytes = Some(expectedbytes))
            diff.definition.maximumLimits shouldBe limits.copy(stdoutBytes = Some(hostbytes))
            branch.effectiveLimits shouldBe limits
            fixture.context.resolvedParameters.usedEntries.map(_.key) shouldBe selectedbytes.toVector.map(_ => GitDiffParameters.key)
            fixture.profile.driver.executions shouldBe empty
          } finally fixture.close()
        }
      }

      "refuse an invalid PendingDiff property before launching while preserving unrelated operations" in {
        Given("an admitted PendingDiff host declaration and an explicitly invalid ordinary property")
        val fixture = create(diffStdoutBytes = 1048576L)
        try {
          fixture.context.runtime.setResolvedParameters(ResolvedParameters.fromComponentConfiguration(
            Configuration(Map(GitDiffParameters.key -> ConfigurationValue.NullValue)), "git-diff-spec", None))
          When("the owning UoW requests the diff with invalid configuration")
          val diff = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(objectId))
          Then("the configuration fails before any process-driver launch")
          diff.isFaillure shouldBe true
          diff.toString should include(GitDiffParameters.key)
          fixture.profile.driver.executions shouldBe empty
          When("the same owning UoW requests an unrelated Branch observation")
          val branch = GitExecutionSpecSupport.execute(fixture, GitOperation.Branch)
          Then("the unrelated operation retains its existing typed result and admitted limits")
          branch.toOption.get.valueC.toOption shouldBe Some("main")
          fixture.profile.driver.executions.map(_.effectiveLimits) shouldBe Vector(limits)
        } finally fixture.close()
      }

      "retain a complete diff larger than the historical 128 KiB ceiling under an admitted one MiB host limit" in {
        Given("a complete 142652-byte diff receipt and an explicit one MiB PendingDiff host declaration")
        val text = "diff\n" + ("x" * 142647)
        val raw = result(text)
        val fixture = create(outputs = Map(GitOperationKind.PendingDiff -> raw), diffStdoutBytes = 1048576L)
        try {
          fixture.context.runtime.setResolvedParameters(ResolvedParameters.empty())
          When("the owning UoW consumes the complete receipt under the absent-property default")
          val diff = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(objectId)).toOption.get
          Then("the original complete diff and raw process evidence remain available within the selected one MiB bound")
          diff.outcome shouldBe GitExecutionOutcome.Succeeded
          diff.valueC.toOption.get.text shouldBe text
          diff.processResult shouldBe raw
          diff.processResult.stdout.byteCount shouldBe 142652L
          diff.processResult.stdout.truncated shouldBe false
          fixture.profile.driver.executions.map(_.effectiveLimits) shouldBe Vector(limits.copy(stdoutBytes = Some(1048576L)))
        } finally fixture.close()
      }

      "reject either incomplete diff stream without exposing its private content or changing the receipt" in {
        Given("exited diff receipts with truncated or count-inconsistent stdout and stderr")
        val secret = "secret-incomplete-diff-output"
        val complete = result(secret).copy(stderr = result(secret).stdout)
        val invalid = Vector(complete.copy(stdout = complete.stdout.copy(truncated = true)),
          complete.copy(stdout = complete.stdout.copy(byteCount = complete.stdout.byteCount + 1L)),
          complete.copy(stderr = complete.stderr.copy(truncated = true)),
          complete.copy(stderr = complete.stderr.copy(byteCount = complete.stderr.byteCount + 1L)))
        val fixtures = invalid.map(raw => create(outputs = Map(GitOperationKind.PendingDiff -> raw)))
        try {
          When("the owning UoW decodes each incomplete diff receipt")
          val decoded = fixtures.map(fixture => GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(objectId)).toOption.get)
          Then("every incomplete stream produces a typed failure retaining the exact actual capture")
          decoded.zip(invalid).foreach { case (typed, raw) =>
            typed.outcome shouldBe GitExecutionOutcome.InvalidOutput("Incomplete Git diff capture")
            typed.value shouldBe None
            typed.valueC.isFaillure shouldBe true
            typed.valueC.toString should not include secret
            typed.outcome.toString should not include secret
            typed.processResult should be theSameInstanceAs raw
            typed.selectedPaths shouldBe empty
          }
        } finally fixtures.foreach(_.close())
      }

      "retain a real diff above one MiB only with an explicit larger property and host ceiling" in {
        Given("an isolated staged textual diff above one MiB under an explicit sixteen MiB host declaration")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver), diffStdoutBytes = 16777216L)
        try {
          setup(fixture.checkout, "init", "--initial-branch=main")
          setup(fixture.checkout, "config", "user.name", "Fixture")
          setup(fixture.checkout, "config", "user.email", "fixture@example.invalid")
          Files.writeString(fixture.checkout.resolve("tracked.txt"), "initial\n")
          setup(fixture.checkout, "add", "--", "tracked.txt")
          setup(fixture.checkout, "commit", "-m", "fixture initial")
          val tailmarker = "diff-cap-sixteen-mib-tail-marker"
          val text = (1 to 20000).map(index =>
            s"line-$index-0123456789012345678901234567890123456789012345678901234567890123456789\n")
            .mkString + tailmarker + "\n"
          Files.writeString(fixture.checkout.resolve("tracked.txt"), text)
          setup(fixture.checkout, "add", "--", "tracked.txt")
          val parameters = ResolvedParameters.fromComponentConfiguration(Configuration(Map(
            GitDiffParameters.key -> ConfigurationValue.NumberValue(BigDecimal(16777216)))), "git-diff-large-spec", None)
          fixture.context.runtime.setResolvedParameters(parameters)
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          When("the owning UoW reads the actual staged diff with an explicit sixteen MiB property")
          val complete = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(head)).toOption.get
          Then("the successful complete capture exceeds one MiB and includes the final staged line")
          complete.outcome shouldBe GitExecutionOutcome.Succeeded
          complete.valueC.toOption.get.text should include(tailmarker)
          complete.processResult.stdout.byteCount should be > 1048576L
          complete.processResult.stdout.byteCount should be < 16777216L
          complete.processResult.stdout.content.size.toLong shouldBe complete.processResult.stdout.byteCount
          complete.processResult.stdout.truncated shouldBe false
          complete.processResult.stderr.truncated shouldBe false
          complete.processResult.stderr.byteCount shouldBe complete.processResult.stderr.content.size.toLong
          parameters.usedEntries.map(_.key) shouldBe Vector(GitDiffParameters.key)
          And("the staged diff and sixteen MiB host authority remain unchanged while the property is absent")
          fixture.context.runtime.setResolvedParameters(ResolvedParameters.empty())
          When("the owning UoW reads the same diff under the one MiB default")
          val bounded = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(head)).toOption.get
          Then("read-time truncation retains at most one MiB without a value or a stronger termination claim")
          bounded.value shouldBe None
          bounded.valueC.isFaillure shouldBe true
          bounded.outcome shouldBe GitExecutionOutcome.Incomplete(bounded.processResult.termination)
          bounded.processResult.stdout.truncated shouldBe true
          bounded.processResult.stdout.byteCount shouldBe 1048576L
          bounded.processResult.stdout.content.size.toLong shouldBe bounded.processResult.stdout.byteCount
        } finally {
          try {
            if (driver.terminationConfirmed) driver.close()
            else intercept[IllegalStateException](driver.close())
          } finally fixture.close()
        }
      }

      "apply the selected ceiling while the ordinary Git driver reads a large pending diff" in {
        Given("a real staged diff above 128 KiB under an explicit one MiB host declaration")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver), diffStdoutBytes = 1048576L)
        try {
          setup(fixture.checkout, "init", "--initial-branch=main")
          setup(fixture.checkout, "config", "user.name", "Fixture")
          setup(fixture.checkout, "config", "user.email", "fixture@example.invalid")
          Files.writeString(fixture.checkout.resolve("tracked.txt"), "initial\n")
          setup(fixture.checkout, "add", "--", "tracked.txt")
          setup(fixture.checkout, "commit", "-m", "fixture initial")
          Files.writeString(fixture.checkout.resolve("tracked.txt"), "line-012345678901234567890123456789\n" * 5000)
          setup(fixture.checkout, "add", "--", "tracked.txt")
          val parameters = ResolvedParameters.fromComponentConfiguration(Configuration(Map(
            GitDiffParameters.key -> ConfigurationValue.NumberValue(BigDecimal(1048576)))), "git-diff-spec", None)
          fixture.context.runtime.setResolvedParameters(parameters)
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          When("ordinary typed Git execution reads the staged diff with the selected one MiB ceiling")
          val complete = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(head)).toOption.get
          Then("the actual complete capture exceeds the historical bound and retains the selected ordinary parameter provenance")
          complete.outcome shouldBe GitExecutionOutcome.Succeeded
          complete.valueC.toOption.get.text.nonEmpty shouldBe true
          complete.processResult.stdout.byteCount should be > 131072L
          complete.processResult.stdout.byteCount should be < 1048576L
          complete.processResult.stdout.content.size.toLong shouldBe complete.processResult.stdout.byteCount
          complete.processResult.stdout.truncated shouldBe false
          complete.processResult.stderr.truncated shouldBe false
          complete.processResult.stderr.byteCount shouldBe complete.processResult.stderr.content.size.toLong
          parameters.usedEntries.map(_.key) shouldBe Vector(GitDiffParameters.key)
          parameters.usedEntries.head.source shouldBe org.goldenport.cncf.config.ResolvedParameter.Source.Component("git-diff-spec")
          And("the same admitted host authority remains fixed while the ordinary property selects 128 KiB")
          val lower = ResolvedParameters.fromComponentConfiguration(Configuration(Map(
            GitDiffParameters.key -> ConfigurationValue.NumberValue(BigDecimal(131072)))), "git-diff-lower-spec", None)
          fixture.context.runtime.setResolvedParameters(lower)
          When("the same ordinary typed Git execution reads the unchanged diff under the lower selected ceiling")
          val bounded = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(head)).toOption.get
          Then("capture-time enforcement produces typed failure and bounded retained bytes without settling uncertain termination")
          bounded.value shouldBe None
          bounded.valueC.isFaillure shouldBe true
          bounded.outcome shouldBe a[GitExecutionOutcome.Incomplete]
          bounded.processResult.stdout.truncated shouldBe true
          bounded.processResult.stdout.byteCount shouldBe 131072L
          bounded.processResult.stdout.content.size.toLong shouldBe bounded.processResult.stdout.byteCount
          lower.usedEntries.map(_.key) shouldBe Vector(GitDiffParameters.key)
        } finally {
          try {
            if (driver.terminationConfirmed) driver.close()
            else intercept[IllegalStateException](driver.close())
          } finally fixture.close()
        }
      }
    }

    "classify only exact EOF blank-line findings with unambiguous literal paths" in {
      Given("actual-shaped EOF diagnostics with literal colons, repeated keys and source context")
      val first = "C:notes.txt:2: new blank line at EOF."
      val second = "other.txt:14: new blank line at EOF."
      val paths = Set("C:notes.txt", "other.txt").map(x => GitPath.parseC(x).toOption.get)
      When("the shared stored-receipt parser observes an exact exit-two EOF-only finding set")
      val findings = GitIndexCheck.parseStoredC(2, s"$first\n+\n$second\n$first\n", "")
      Then("opaque keys remain intact and exact typed paths accompany the EOF-only fact")
      findings.toOption shouldBe Some(GitIndexCheck(Set(first, second), paths, true))
      findings.toOption.get.isClean shouldBe false
      Given("mixed, trailing-space, quoted, escaped, invalid-path and nonpositive-line diagnostics")
      val ordinary = Vector(s"$first\nx:1: trailing whitespace.\n", s"$first \n",
        "\"quoted\\tname\":2: new blank line at EOF.\n", "escaped\\tname:2: new blank line at EOF.\n",
        "../escape:2: new blank line at EOF.\n", "x:0: new blank line at EOF.\n",
        "x:01: new blank line at EOF.\n", "x:2: new blank line at EOF.\r\n")
      When("the same parser observes those completed findings and an empty clean check")
      val decoded = ordinary.map(GitIndexCheck.parseStoredC(2, _, "")) :+ GitIndexCheck.parseStoredC(0, "", "")
      Then("each keeps its ordinary cleanliness and keys without granting EOF-only classification")
      decoded.foreach { value =>
        value.toOption.get.onlyEofBlankLines shouldBe false
        value.toOption.get.eofBlankLinePaths shouldBe empty
      }
      decoded.last.toOption.get.isClean shouldBe true
    }

    "decode selected checks through the owning UoW with complete actual stdout and stderr" in {
      Given("a selected EOF-only observation plus contradictory, incomplete, failed and invalid-text receipts")
      val diagnostic = "selected.txt:2: new blank line at EOF.\n"
      val findings = result(diagnostic, ProcessExecutionTermination.Exited(2))
      val invalid = Vector(findings.copy(stdout = findings.stdout.copy(truncated = true)),
        findings.copy(stderr = findings.stderr.copy(truncated = true)),
        findings.copy(stdout = findings.stdout.copy(byteCount = 1L)),
        findings.copy(stderr = findings.stderr.copy(byteCount = 1L)),
        findings.copy(stderr = result("warning").stdout), result(diagnostic), result("", ProcessExecutionTermination.Exited(2)),
        result("+context\n", ProcessExecutionTermination.Exited(2))) ++
        Vector(Vector[Byte](-61, 40), Vector[Byte](0)).flatMap { bytes =>
          val capture = ProcessExecutionCapture(bytes, bytes.size.toLong, false)
          Vector(findings.copy(stdout = capture), findings.copy(stderr = capture))
        }
      val failed = result(diagnostic, ProcessExecutionTermination.Exited(1))
      val incomplete = result(diagnostic, ProcessExecutionTermination.TimedOut)
      val receipts = Vector(result(), findings) ++ invalid ++ Vector(failed, incomplete)
      val fixtures = receipts.map(raw => create(outputs = Map(GitOperationKind.CheckSelectedIndex -> raw)))
      try {
        When("the owning interpreter consumes each actual selected check receipt")
        val decoded = fixtures.map(GitExecutionSpecSupport.execute(_, GitOperation.CheckSelectedIndex(selectionId, objectId)).toOption.get)
        Then("clean and EOF-only findings are distinct typed observations and every unusable capture retains no value")
        decoded.take(2).map(_.outcome) shouldBe Vector.fill(2)(GitExecutionOutcome.Succeeded)
        decoded.head.valueC.toOption shouldBe Some(GitIndexCheck(Set.empty))
        decoded(1).valueC.toOption shouldBe Some(GitIndexCheck(Set(diagnostic.dropRight(1)),
          Set(GitPath.parseC("selected.txt").toOption.get), true))
        decoded.slice(2, 2 + invalid.size).foreach(_.outcome shouldBe a[GitExecutionOutcome.InvalidOutput])
        decoded.takeRight(2).map(_.outcome) shouldBe Vector(GitExecutionOutcome.Failed(1),
          GitExecutionOutcome.Incomplete(ProcessExecutionTermination.TimedOut))
        decoded.drop(2).foreach(_.value shouldBe None)
        decoded.zip(receipts).foreach { case (typed, raw) => typed.processResult shouldBe raw }
        fixtures.foreach(_.profile.driver.executions should have size 1)
      } finally fixtures.foreach(_.close())
    }

    "parse raw add modify delete and type-change records with literal filenames and native object lengths" in {
      Given("complete NUL raw diffs with exact five-field metadata and literal colon, backslash and LF paths")
      val fixture = create()
      val names = Vector("C:new\\name\n.txt", "modified", "deleted", "type")
      val paths = names.map(x => GitPath.parseC(x).toOption.get)
      val operations = Vector(GitOperation.SelectedIndexChanges(selectionId, objectId), GitOperation.TreeChanges(objectId, objectId))
      try {
        Vector(40, 64).foreach { length =>
          val oldid = GitObjectId.parseC("a" * length).toOption.get
          val newid = GitObjectId.parseC("b" * length).toOption.get
          val zero = "0" * length
          val raw = s":000000 100644 $zero ${newid.value} A\u0000${names(0)}\u0000" +
            s":100644 100644 ${oldid.value} ${newid.value} M\u0000${names(1)}\u0000" +
            s":100644 000000 ${oldid.value} $zero D\u0000${names(2)}\u0000" +
            s":100644 120000 ${oldid.value} ${newid.value} T\u0000${names(3)}\u0000"
          When("each raw-result operation interprets the complete native Git protocol")
          val decoded = operations.map(parse(fixture, _, raw))
          val empty = operations.map(parse(fixture, _, ""))
          Then("typed records preserve ordered modes, absence, status and exact filename bytes; empty output has no changes")
          val expected = Vector(GitTreeChange("000000", "100644", None, Some(newid), "A", paths(0)),
            GitTreeChange("100644", "100644", Some(oldid), Some(newid), "M", paths(1)),
            GitTreeChange("100644", "000000", Some(oldid), None, "D", paths(2)),
            GitTreeChange("100644", "120000", Some(oldid), Some(newid), "T", paths(3)))
          decoded.foreach(_.toOption shouldBe Some(expected))
          empty.foreach(_.toOption shouldBe Some(Vector.empty))
        }
      } finally fixture.close()
    }

    "reject malformed raw diff metadata paths and incomplete or invalid UTF8 captures" in {
      Given("raw diff rows with inconsistent absence, modes, statuses, fields, OIDs, NUL records and paths")
      val fixture = create()
      val oid = objectId.value
      val zero = "0" * 40
      val row = s":100644 100644 $oid $oid M\u0000literal\u0000"
      val malformed = Vector(row.replace(":100644", ":10064"), row.replace("100644", "100648"),
        row.replace(s"$oid $oid", s"$zero $oid"), row.replace(s"$oid $oid", s"$oid $zero"),
        row.replace(":100644", ":000000"), row.replace(":100644 100644", ":100644 000000"),
        row.replace(" M\u0000", " A\u0000"), row.replace(" M\u0000", " D\u0000"),
        row.replace(" M\u0000", " U\u0000"), row.replace(" M\u0000", " R100\u0000"),
        row.replace(" M\u0000", " C\u0000"), row.replace(" M\u0000", " M100\u0000"),
        row.replace(" M\u0000", " M extra\u0000"), row.replace(" M\u0000", "\u0000"),
        row.replace(s"$oid $oid", s"${"A" * 40} $oid"), row.replace(s"$oid $oid", s"$oid ${"b" * 64}"),
        row.replace("literal", ""), row.replace("literal", "../escape"), row.replace("literal", ".git/config"),
        row.dropRight(1), row + "extra\u0000", row + row,
        s":000000 000000 $zero $zero A\u0000x\u0000", s":000000 000000 $zero $zero D\u0000x\u0000")
      val operations = Vector(GitOperation.SelectedIndexChanges(selectionId, objectId), GitOperation.TreeChanges(objectId, objectId))
      try {
        When("both raw parsers receive malformed text and damaged actual bounded captures")
        val decoded = operations.flatMap(op => malformed.map(parse(fixture, op, _)))
        val captures = Vector(result(row, truncated = true).stdout, result(row).stdout.copy(byteCount = 1L),
          ProcessExecutionCapture(Vector[Byte](-61, 40), 2L, false))
        val damaged = operations.flatMap { op =>
          val metadata = fixture.definitions.find(_._git_metadata.get.kind == op.kind).get._git_metadata.get
          captures.map(GitOutputParser.parse(op, metadata, _, 0))
        }
        Then("none yields usable raw changes")
        (decoded ++ damaged).foreach(_.isLeft shouldBe true)
      } finally fixture.close()
    }

    "require bounded explicit selected path vectors and preserve selected-observation argument limits" in {
      Given("four bounded host kinds, an ordinary kind and a shared admitted workspace")
      val fixture = create()
      val binding = fixture.workspace.bindingC(workspaceId).toOption.get
      val kinds = Vector(GitOperationKind.CommitSelected, GitOperationKind.CheckSelectedIndex, GitOperationKind.SelectedIndexChanges, GitOperationKind.TreeEntries)
      val path = GitPath.parseC("selected.txt").toOption.get
      val many = Vector.tabulate(257)(n => GitPath.parseC(s"file$n").toOption.get)
      val invalid = kinds.flatMap { kind =>
        val declared = declaration(kind, fixture.endpoint)
        Vector(declared.copy(selectedPaths = null), declared.copy(selectedPaths = Vector.empty),
          declared.copy(selectedPaths = Vector(path, path)), declared.copy(selectedPaths = Vector(null)),
          declared.copy(selectedPaths = many))
      } :+ declaration(GitOperationKind.Head, fixture.endpoint).copy(selectedPaths = Vector(path))
      try {
        When("host definition assembly applies path bounds and typed resolution applies the unchanged finite argument limit")
        val rejected = invalid.map(definition(binding, _))
        val bounded = kinds.map(kind => definition(binding, declaration(kind, fixture.endpoint).copy(
          selectedPaths = many.take(256), limits = limits.copy(argumentCount = Some(512L)))))
        val limited = Vector(GitOperation.CheckSelectedIndex(selectionId, objectId), GitOperation.SelectedIndexChanges(selectionId, objectId), GitOperation.TreeEntries(objectId, selectionId)).map { op =>
          val declared = definition(binding, declaration(op.kind, fixture.endpoint).copy(selectedPaths = many.take(256))).toOption.get
          val policy = ProcessExecutionPolicy.createC(Vector(declared)).toOption.get
          val arguments = GitProgramDefinition.typedArgumentsC(op, declared._git_metadata.get).toOption.get
          policy.resolveGitC(declared, ProcessExecutionGrant(declared.capability), arguments)
        }
        val commit = declaration(GitOperationKind.CommitSelected, fixture.endpoint)
        val olddefault = GitProgramDefinition.createC(binding, commit.operation, commit.capability, commit.identity,
          commit.gitExecutable, commit.localBranch, commit.remote, commit.remoteBranch, commit.endpoint,
          commit.commitIdentity, commit.selectionId, commit.selectedPath, commit.commitMessage, commit.limits, commit.environment)
        Then("only explicit valid vectors within both limits are admitted and an old unbounded commit remains rejected")
        rejected.foreach(_.isFaillure shouldBe true)
        bounded.foreach(_.isSuccess shouldBe true)
        limited.foreach(_.isFaillure shouldBe true)
        olddefault.isFaillure shouldBe true
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "decode clean and diagnostic stored index-check receipts with exact opaque keys" in {
      Given("ordinary stored receipt fields with duplicate diagnostics, literal colons, CR and plus-prefixed context")
      val first = " C:literal:name.txt:2: trailing whitespace.\r"
      val second = "other.txt:4: new blank line at EOF."
      val stdout = s"$first\n+source with spaces  \n\n$second\n$first\n"
      When("the pure stored codec decodes clean receipts and findings with or without a final LF")
      val clean = GitIndexCheck.parseStoredC(0, "", "")
      val findings = Vector(stdout, stdout.dropRight(1)).map(GitIndexCheck.parseStoredC(2, _, ""))
      Then("clean has no keys and findings preserve exact diagnostic characters as a set without context or duplicates")
      clean.toOption shouldBe Some(GitIndexCheck(Set.empty))
      clean.toOption.get.isClean shouldBe true
      findings.foreach { decoded =>
        decoded.toOption shouldBe Some(GitIndexCheck(Set(first, second)))
        decoded.toOption.get.isClean shouldBe false
      }
    }

    "reject contradictory stored index-check receipt facts" in {
      Given("contradictory exit/output combinations, unsupported exits, nulls, NUL and malformed Unicode in either stream")
      val diagnostic = "selected.txt:1: trailing whitespace.\n"
      val receipts = Vector((0, diagnostic, ""), (0, "", "warning"), (2, "", ""),
        (2, "+context\n\n+more\n", ""), (2, diagnostic, "warning")) ++
        Vector(1, 7, 128, -1).map(code => (code, diagnostic, "")) ++
        Vector(null, "\u0000", 0xd800.toChar.toString, 0xdc00.toChar.toString).flatMap(text => Vector((2, text, ""), (2, diagnostic, text)))
      When("only the pure historical receipt codec interprets those stored fields")
      val decoded = receipts.map { case (code, out, err) => GitIndexCheck.parseStoredC(code, out, err) }
      Then("no contradictory or invalid historical receipt yields typed findings or a clean check")
      decoded.foreach(_.isFaillure shouldBe true)
    }

    "retain clean and findings observations but reject incomplete invalid and unsupported live index-check captures within owning UoW" in {
      Given("typed index-check intents with both-stream capture faults, contradictory observations and incomplete or failed terminals")
      val diagnostic = "C:selected.txt:1: trailing whitespace.\n"
      val clean = result()
      val findings = result(diagnostic + "+changed  \n", ProcessExecutionTermination.Exited(2))
      val invalid = Vector(clean, findings).flatMap { raw =>
        Vector(raw.copy(stdout = raw.stdout.copy(truncated = true)),
          raw.copy(stderr = raw.stderr.copy(truncated = true)),
          raw.copy(stdout = raw.stdout.copy(byteCount = raw.stdout.byteCount + 1)),
          raw.copy(stderr = raw.stderr.copy(byteCount = raw.stderr.byteCount + 1))) ++
          Vector(Vector[Byte](-61, 40), Vector[Byte](0)).flatMap { bytes =>
            val capture = ProcessExecutionCapture(bytes, bytes.size.toLong, false)
            Vector(raw.copy(stdout = capture), raw.copy(stderr = capture))
          }
      } ++ Vector(result(diagnostic), clean.copy(stderr = result("warning").stdout),
        result("", ProcessExecutionTermination.Exited(2)), result("+context\n", ProcessExecutionTermination.Exited(2)),
        findings.copy(stderr = result("warning").stdout))
      val terminals = Vector(ProcessExecutionTermination.TimedOut, ProcessExecutionTermination.Cancelled,
        ProcessExecutionTermination.LaunchFailed, ProcessExecutionTermination.OutputLimitExceeded(ProcessExecutionStream.Stdout),
        ProcessExecutionTermination.ArtifactLimitExceeded)
      val failed = Vector(1, 7, 128).map(code => result(diagnostic, ProcessExecutionTermination.Exited(code)))
      val incomplete = terminals.map(termination => result(diagnostic, termination))
      val receipts = Vector(clean, findings) ++ invalid ++ failed ++ incomplete
      val fixtures = receipts.map(raw => create(outputs = Map(GitOperationKind.CheckPendingIndex -> raw)))
      try {
        When("the actual owning UoW executes and decodes each check using its actual stdout and stderr")
        val decoded = fixtures.map(GitExecutionSpecSupport.execute(_, GitOperation.CheckPendingIndex(objectId)).toOption.get)
        val parserfacts = Vector("", diagnostic).zip(Vector(0, 2)).map { case (out, code) =>
          parse(fixtures.head, GitOperation.CheckPendingIndex(objectId), out, code)
        }
        Then("only the clean and findings observations yield distinct typed facts while every original receipt remains unchanged")
        decoded.take(2).map(_.outcome) shouldBe Vector.fill(2)(GitExecutionOutcome.Succeeded)
        decoded.take(2).map(_.valueC.toOption.get) shouldBe Vector(GitIndexCheck(Set.empty), GitIndexCheck(Set(diagnostic.dropRight(1))))
        decoded.take(2).map(_.valueC.toOption.get.isClean) shouldBe Vector(true, false)
        decoded(1).processResult.termination shouldBe ProcessExecutionTermination.Exited(2)
        parserfacts.map(_.toOption.get) shouldBe decoded.take(2).map(_.valueC.toOption.get)
        decoded.slice(2, 2 + invalid.size).foreach(_.outcome shouldBe a[GitExecutionOutcome.InvalidOutput])
        decoded.slice(2 + invalid.size, 2 + invalid.size + failed.size).map(_.outcome) shouldBe
          Vector(1, 7, 128).map(GitExecutionOutcome.Failed.apply)
        decoded.takeRight(incomplete.size).map(_.outcome) shouldBe terminals.map(GitExecutionOutcome.Incomplete.apply)
        decoded.drop(2).foreach { typed =>
          typed.value shouldBe None
          typed.valueC.isFaillure shouldBe true
        }
        decoded.zip(receipts).foreach { case (typed, raw) => typed.processResult shouldBe raw }
        fixtures.foreach(_.profile.driver.executions should have size 1)
      } finally fixtures.foreach(_.close())
    }

    "refuse unavailable executables, nonfinite limits and ambient Git environment overrides at trusted definition assembly" in {
      Given("a shared workspace and a valid fixed Head declaration")
      val fixture = create()
      val binding = fixture.workspace.bindingC(workspaceId).toOption.get
      val valid = declaration(GitOperationKind.Head, fixture.endpoint)
      val invalid = Vector(valid.copy(gitExecutable = Paths.get("git")), valid.copy(gitExecutable = fixture.root.resolve("missing")),
        valid.copy(gitExecutable = fixture.root), valid.copy(limits = limits.copy(stdoutBytes = None)),
        valid.copy(environment = Map("GIT_DIR" -> "/other")), valid.copy(environment = Map("GIT_CONFIG_GLOBAL" -> "/other")),
        valid.copy(environment = Map("LC_ALL" -> "C")), valid.copy(environment = Map("PATH" -> "bad\npath")))
      try {
        When("trusted host assembly attempts to create each invalid definition")
        val results = invalid.map(definition(binding, _))
        Then("all declarations fail safely before a driver can receive them")
        results.foreach(_.isFaillure shouldBe true)
        results.mkString should not include fixture.root.toString
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "render the complete thirty-four-operation table with only fixed host inputs and canonical OID slots" in {
      Given("one admitted workspace and all thirty-four fixed runtime Git declarations")
      val fixture = create()
      val oid = objectId.value
      val tracking = "refs/remotes/origin/main"
      val expected = Vector(
        Vector("symbolic-ref", "--quiet", "--short", "HEAD"), Vector("rev-parse", "--show-toplevel"),
        Vector("worktree", "list", "--porcelain", "-z"),
        Vector("ls-remote", "--exit-code", "--heads", "--", fixture.endpoint, "refs/heads/main"),
        Vector("rev-parse", "--verify", "HEAD^{commit}"), Vector("rev-parse", "--verify", "HEAD^{tree}"),
        Vector("status", "--porcelain=v1", "-z", "--untracked-files=all"), Vector("rev-parse", "--is-shallow-repository"),
        Vector("replace", "--list"), Vector("rev-parse", "--verify", "--quiet", "MERGE_HEAD"),
        Vector("rev-parse", "--verify", "--quiet", s"$tracking^{commit}"),
        Vector("rev-list", "--left-right", "--count", s"HEAD...$tracking"), Vector("merge-base", "--all", "HEAD", tracking),
        Vector("add", "--all", "--", "."), Vector("write-tree"), Vector("ls-files", "--unmerged", "-z"),
        Vector("fetch", "--no-tags", "--no-write-fetch-head", "--no-recurse-submodules", "--no-auto-maintenance",
          "--no-write-commit-graph", "--no-prune", "--refmap=", "--", fixture.endpoint, s"refs/heads/main:$tracking"),
        Vector("merge", "--ff-only", "--no-edit", "--no-autostash", "--no-verify", "--no-gpg-sign", "--", oid),
        identityArguments ++ Vector("merge", "--no-ff", "--no-commit", "--no-edit", "--no-autostash", "--no-verify", "--no-gpg-sign", "--", oid),
        identityArguments ++ Vector("commit", "--no-verify", "--no-gpg-sign", "--no-edit"),
        Vector("push", "--porcelain", "--no-verify", "--no-follow-tags", "--recurse-submodules=no", "--", fixture.endpoint, s"$oid:refs/heads/main"),
        identityArguments ++ Vector("commit-tree", "--no-gpg-sign", "-m", GitProgramDefinition.checkpointMessage, oid, "-p", oid),
        Vector("update-ref", "--no-deref", "--create-reflog", "-m", GitProgramDefinition.checkpointMessage, "refs/heads/main", oid, oid),
        Vector("show", "--no-patch", "--no-show-signature", "--format=%H%n%T%n%P", oid, "--"), Vector("cat-file", "blob", oid),
        Vector("diff", "--cached", "--no-ext-diff", "--no-textconv", "--check", oid, "--"),
        Vector("diff", "--cached", "--no-ext-diff", "--no-textconv", "--no-color", "--no-renames", oid, "--"),
        Vector("diff", "--cached", "--no-ext-diff", "--no-textconv", "--no-renames", "--name-only", "-z", oid, "--"),
        Vector("--literal-pathspecs", "add", "--", "selected.txt"), Vector("--literal-pathspecs", "add", "--all", "--", "selected.txt"),
        identityArguments ++ Vector("--literal-pathspecs", "commit", "--only", "--no-verify", "--no-gpg-sign", "-m", "selected checkpoint", "--", "selected.txt"),
        Vector("--literal-pathspecs", "diff", "--cached", "--no-ext-diff", "--no-textconv", "--check", oid, "--", "selected.txt"),
        Vector("--literal-pathspecs", "diff", "--cached", "--no-ext-diff", "--no-textconv", "--raw", "--no-abbrev", "--no-renames", "-z", oid, "--", "selected.txt"),
        Vector("diff-tree", "--no-commit-id", "--no-ext-diff", "--no-textconv", "--raw", "--no-abbrev", "--no-renames", "-r", "-z", oid, oid, "--"))
      try {
        When("trusted typed admission resolves every operation without launching a process")
        val admitted = operations.map(op => GitExecutionAdmission.resolveC(fixture.context, fixture.target, op).toOption.get)
        Then("each exact normal Git vector and fixed environment matches its closed protocol")
        admitted.map(_.effectiveArguments) shouldBe expected.map(GitProgramDefinition.prefix ++ _)
        admitted.map(_.definition._executable_location).distinct shouldBe Vector(Paths.get("/usr/bin/git").toRealPath().toString)
        admitted.foreach { execution =>
          execution.definition._environment.values shouldBe Map("PATH" -> "/usr/bin:/bin") ++ GitProgramDefinition.fixedEnvironment
          execution.effectiveLimits.requireFiniteC.isSuccess shouldBe true
          execution.request.workingDirectory shouldBe None
        }
        fixture.profile.driver.executions shouldBe empty
      } finally fixture.close()
    }

    "interpret porcelain directory markers within strict path admission" which {
      "observe a real untracked nested repository without changing parent HEAD or index bytes" in {
        Given("CNCF-GIT-STATUS-DIRECTORY-01: a committed parent and a new committed Git repository at ai/directive")
        val driver = new LocalProcessExecutionDriver()
        val fixture = create(driver = Some(driver))
        try {
          initialize(fixture, Map("selected.txt" -> "parent content\n"))
          val nested = Files.createDirectories(fixture.checkout.resolve("ai/directive"))
          setup(nested, "init", "--initial-branch=main")
          setup(nested, "config", "user.name", "Fixture")
          setup(nested, "config", "user.email", "fixture@example.invalid")
          Files.writeString(nested.resolve("directive.txt"), "nested content\n")
          setup(nested, "add", "--", "directive.txt")
          setup(nested, "commit", "-m", "nested fixture initial")
          val parent = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val indexbytes = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
          When("the owning typed Status observes Git's actual directory-marked porcelain output")
          val status = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get
          val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
          val indexafter = Files.readAllBytes(fixture.checkout.resolve(".git/index")).toVector
          Then("Status succeeds with canonical ai/directive and untracked codes while parent repository state is conserved")
          status.outcome shouldBe GitExecutionOutcome.Succeeded
          status.processResult.termination shouldBe ProcessExecutionTermination.Exited(0)
          new String(status.processResult.stdout.content.toArray, StandardCharsets.UTF_8) shouldBe "?? ai/directive/\u0000"
          val entries = status.valueC.toOption.get
          entries shouldBe Vector(GitStatusEntry('?', '?', GitPath.parseC("ai/directive").toOption.get, None))
          entries.map(_.unmerged) shouldBe Vector(false)
          head shouldBe parent
          indexafter shouldBe indexbytes
        } finally { driver.close(); fixture.close() }
      }

      "remove exactly one untracked or ignored directory marker while preserving every literal name character" in {
        Given("safe relative directory names including whitespace, newlines and backslashes, with either directory status pair")
        val fixture = create()
        val pairs = Vector("??", "!!")
        val names = Vector("ai/directive", " leading /trailing ", "literal\\name\n")
        val segments = Gen.choose(1, 12).flatMap(length =>
          Gen.listOfN(length, Gen.oneOf("abc012 -_\\\n\t".toSeq)).map(chars => "part" + chars.mkString))
        val paths = Gen.choose(1, 4).flatMap(depth => Gen.listOfN(depth, segments).map(_.mkString("/")))
        try {
          When("complete marked and unmarked records are interpreted by the typed Status parser")
          val observations = for { pair <- pairs; name <- names } yield {
            val expected = Vector(GitStatusEntry(pair(0), pair(1), GitPath.parseC(name).toOption.get, None))
            (parse(fixture, GitOperation.Status, s"$pair $name/\u0000"),
              parse(fixture, GitOperation.Status, s"$pair $name\u0000"), expected)
          }
          val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(48), Prop.forAll(paths) { name =>
            pairs.forall { pair =>
              val expected = Vector(GitStatusEntry(pair(0), pair(1), GitPath.parseC(name).toOption.get, None))
              parse(fixture, GitOperation.Status, s"$pair $name/\u0000").toOption.contains(expected) &&
                parse(fixture, GitOperation.Status, s"$pair $name\u0000").toOption.contains(expected) &&
                GitPath.parseC(name + "/").isFaillure
            }
          })
          Then("only the porcelain marker is removed and the general GitPath parser remains strict")
          observations.foreach { case (marked, unmarked, expected) =>
            marked.toOption shouldBe Some(expected)
            unmarked.toOption shouldBe Some(expected)
            marked.toOption.get.map(_.unmerged) shouldBe Vector(false)
          }
          withClue(checked.toString) { checked.passed shouldBe true }
        } finally fixture.close()
      }

      "reject unsafe directory names and every tracked or rename terminal slash" in {
        Given("empty, absolute, traversal, metadata and repeated-separator paths plus tracked and rename directory markers")
        val fixture = create()
        val unsafe = Vector("", "/", "//", "/absolute/", "../outside/", "dir/../outside/", "./dir/",
          "dir/./nested/", ".git/", "dir/.git/config/", "dir//nested/", "dir//", "dir///")
        val directoryrows = for { pair <- Vector("??", "!!"); name <- unsafe } yield s"$pair $name\u0000"
        val trackedrows = Vector(" M", "M ", "D ", "T ", "UU", "AM").map(pair => s"$pair tracked/\u0000")
        val renamerows = Vector("R ", "C ", " R", " C").flatMap(pair =>
          Vector(s"$pair destination/\u0000source\u0000", s"$pair destination\u0000source/\u0000"))
        try {
          When("each complete record is interpreted without collapsing separators or changing tracked filename semantics")
          val rejected = (directoryrows ++ trackedrows ++ renamerows).map(parse(fixture, GitOperation.Status, _))
          Then("no unsafe path or tracked directory marker becomes a usable status entry")
          rejected.foreach(_.isLeft shouldBe true)
        } finally fixture.close()
      }
    }

    "preserve literal newline and backslash filenames, type changes and all seven unmerged status pairs" in {
      Given("porcelain v1 NUL records with rename destination before source and legal status pairs")
      val fixture = create()
      val pairs = Vector("M ", "MT", "AM", "R ", "C ", "T ", "D ", " A", " M", " T", " D", " R", " C", "??", "!!") ++ GitOutputParser.unmergedPairs.toVector.sorted
      val rows = pairs.map(pair => pair + " " + "literal\\name\n.txt\u0000" +
        (if (pair.exists(c => c == 'R' || c == 'C')) "old\nname\\.txt\u0000" else "")).mkString
      try {
        When("the CNCF porcelain parser interprets the complete bounded capture")
        val result = parse(fixture, GitOperation.Status, rows)
        Then("filenames and rename direction are preserved and only the exact unmerged pairs carry conflict facts")
        result.toOption.get.map(_.path.value).distinct shouldBe Vector("literal\\name\n.txt")
        result.toOption.get.filter(_.renamedFrom.nonEmpty).map(_.renamedFrom.get.value).distinct shouldBe Vector("old\nname\\.txt")
        result.toOption.get.filter(_.unmerged).map(x => s"${x.indexCode}${x.worktreeCode}").toSet shouldBe GitOutputParser.unmergedPairs
      } finally fixture.close()
    }

    "preserve every ordered path in a complete bounded status capture with 4096 records" in {
      Given("4096 unique untracked file records within the fixed 64 KiB capture limit")
      val paths = Vector.tabulate(4096)(n => s"file$n")
      val rows = paths.map(path => s"?? $path\u0000").mkString
      val fixture = create(outputs = Map(GitOperationKind.Status -> result(rows)))
      try {
        When("the owning typed UoW interprets the complete status capture")
        val status = GitExecutionSpecSupport.execute(fixture, GitOperation.Status).toOption.get
        Then("all exact paths retain their order and every record remains unmerged false")
        rows.getBytes(StandardCharsets.UTF_8).length should be <= (64 * 1024)
        status.outcome shouldBe GitExecutionOutcome.Succeeded
        val entries = status.valueC.toOption.get
        entries.map(_.path.value) shouldBe paths
        entries.map(_.unmerged) shouldBe Vector.fill(4096)(false)
        fixture.profile.driver.executions should have size 1
      } finally fixture.close()
    }

    "reject malformed status, duplicate index stages, duplicate changed paths and incomplete protocol records" in {
      Given("invalid porcelain, ls-files stage and changed-path NUL vectors")
      val fixture = create()
      val row = s"100644 ${objectId.value} 1\tx\u0000"
      try {
        When("each malformed complete capture is interpreted by its typed parser")
        val statuses = Vector("  x\u0000", "ZZ x\u0000", "MDx\u0000", "R  new\u0000", " M x", " M ../x\u0000", " D x\u0000garbage\u0000").map(parse(fixture, GitOperation.Status, _))
        val indices = Vector(row + row, row.replace(" 1\t", " 0\t"), row.replace("100644", "10064"), row.dropRight(1)).map(parse(fixture, GitOperation.UnmergedIndex, _))
        val paths = parse(fixture, GitOperation.PendingPaths(objectId), "x\u0000x\u0000")
        Then("no malformed record becomes usable status, index or changed-path data")
        statuses.foreach(_.isLeft shouldBe true)
        indices.foreach(_.isLeft shouldBe true)
        paths.isLeft shouldBe true
      } finally fixture.close()
    }

    "parse exact index stages, optional not-found, history counts and commit metadata" in {
      Given("complete ls-files, optional-ref, merge-base, counts and commit-format output")
      val fixture = create()
      val oid = objectId.value
      try {
        When("the typed parsers interpret success and exact empty exit-one observations")
        val index = parse(fixture, GitOperation.UnmergedIndex, (1 to 3).map(n => s"100644 $oid $n\tname\n\\.txt\u0000").mkString)
        val optional = Vector(GitOperation.MergeHead, GitOperation.TrackingTip, GitOperation.MergeBase).map(op => parse(fixture, op, "", 1))
        val counts = parse(fixture, GitOperation.Relation, "12\t34\n")
        val metadata = parse(fixture, GitOperation.CommitMetadata(objectId), s"$oid\n$oid\n$oid $oid\n")
        val invalid = Vector(parse(fixture, GitOperation.MergeBase, s"$oid\n$oid\n"),
          parse(fixture, GitOperation.MergeBase, s"$oid\n", 1), parse(fixture, GitOperation.Relation, "9223372036854775808\t0\n"),
          parse(fixture, GitOperation.Relation, "-1\t0\n"), parse(fixture, GitOperation.Head, oid.toUpperCase + "\n"),
          parse(fixture, GitOperation.RemoteTip, s"$oid\trefs/heads/other\n"), parse(fixture, GitOperation.Shallow, "TRUE\n"))
        Then("stages and typed facts remain exact while ambiguous, overflowing or noncanonical observations fail")
        index.toOption.get.map(_.stage) shouldBe Vector(GitIndexStage.Base, GitIndexStage.Local, GitIndexStage.Remote)
        optional.foreach(_.toOption shouldBe Some(None))
        counts.toOption shouldBe Some(GitHistoryCounts(12, 34))
        metadata.toOption shouldBe Some(GitCommitMetadata(objectId, objectId, Vector(objectId, objectId)))
        invalid.foreach(_.isLeft shouldBe true)
      } finally fixture.close()
    }

    "retain binary bytes and require complete capture before any blob or text result is usable" in {
      Given("binary and invalid UTF-8 blobs, truncated and inconsistent capture counts")
      val fixture = create()
      val binary = Vector[Byte](0, -1, 10)
      val malformed = Vector[Byte](-61, 40)
      val metadata = fixture.definitions.find(_._git_metadata.get.kind == GitOperationKind.BlobContent).get._git_metadata.get
      try {
        When("blob and text decoding applies the bounded-capture gate")
        val blobs = Vector(binary, malformed).map(bytes => GitOutputParser.parse(GitOperation.BlobContent(objectId), metadata,
          ProcessExecutionCapture(bytes, bytes.size.toLong, false), 0))
        val incomplete = Vector(ProcessExecutionCapture(binary, binary.size.toLong, true), ProcessExecutionCapture(binary, 20L, false))
          .map(GitOutputParser.parse(GitOperation.BlobContent(objectId), metadata, _, 0))
        val diff = parse(fixture, GitOperation.PendingDiff(objectId), "Binary files a/x and b/x differ\n")
        Then("complete binary payloads preserve bytes without invented text and incomplete payloads never succeed")
        blobs.map(_.toOption.get.bytes) shouldBe Vector(binary, malformed)
        blobs.foreach(_.toOption.get.text shouldBe None)
        incomplete.foreach(_.isLeft shouldBe true)
        diff.toOption shouldBe Some(GitDiff("Binary files a/x and b/x differ\n", true))
      } finally fixture.close()
    }

    "remove exactly one root LF and compare the preserved absolute root with the admitted binding" in {
      Given("a workspace whose actual directory name contains an embedded LF")
      val fixture = create(checkoutName = "checkout\nname")
      try {
        When("root results with a valid terminator, a different root and no terminator are parsed")
        val good = parse(fixture, GitOperation.Root, fixture.checkout.toRealPath().toString + "\n")
        val wrong = parse(fixture, GitOperation.Root, fixture.root.toString + "\n")
        val missing = parse(fixture, GitOperation.Root, fixture.checkout.toString)
        Then("the exact preserved root succeeds and neither mismatch nor incomplete root is accepted")
        good.toOption shouldBe Some(fixture.checkout.toRealPath().toString)
        wrong.isLeft shouldBe true
        missing.isLeft shouldBe true
      } finally fixture.close()
    }

    "validate opaque object, filename, branch and selection values without normalizing actual Git filenames" in {
      Given("generated canonical object IDs and unsafe path, reference and selector strings")
      val ids = Gen.oneOf(40, 64).flatMap(n => Gen.listOfN(n, Gen.oneOf("0123456789abcdef".toSeq)).map(_.mkString))
      When("the public parsers interpret generated and malformed values")
      val checked = Test.check(Test.Parameters.default.withMinSuccessfulTests(32), Prop.forAll(ids)(x => GitObjectId.parseC(x).toOption.map(_.value).contains(x)))
      val paths = Vector("", "/x", "x/../y", "x/.git/config", "x\u0000", "./x").map(GitPath.parseC)
      val branches = Vector("-x", "@", "a..b", "a//b", "x.lock", "a/../b", "a\\b", "a b", "a@{x").map(GitBranchName.parseC)
      val selectors = Vector("X", "a/b", "x" * 65).map(GitSelectionId.parseC)
      val colon = GitPath.parseC("C:notes")
      val literal = GitPath.parseC("a\\b\nc")
      Then("canonical IDs round-trip and unsafe selectors fail without changing legitimate path bytes")
      checked.passed shouldBe true
      paths.foreach(_.isFaillure shouldBe true)
      branches.foreach(_.isFaillure shouldBe true)
      selectors.foreach(_.isFaillure shouldBe true)
      colon.toOption.map(_.value) shouldBe Some("C:notes")
      literal.toOption.map(_.value) shouldBe Some("a\\b\nc")
    }

    "use actual normal Git through the typed UoW for cwd, selected staging, commit, diff, history and fixed local remote" in {
      Given("a temporary repository and bare remote initialized only by fixture setup")
      val driver = new LocalProcessExecutionDriver()
      val fixture = create(driver = Some(driver))
      setup(fixture.checkout, "init", "--initial-branch=main")
      setup(fixture.checkout, "config", "user.name", "Fixture")
      setup(fixture.checkout, "config", "user.email", "fixture@example.invalid")
      Files.writeString(fixture.checkout.resolve("selected.txt"), "initial\n")
      setup(fixture.checkout, "add", "--", "selected.txt")
      setup(fixture.checkout, "commit", "-m", "fixture initial")
      setup(fixture.root, "init", "--bare", fixture.endpoint)
      try {
        When("the actual owning typed DSL observes, stages and commits the selected change")
        val first = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val root = GitExecutionSpecSupport.execute(fixture, GitOperation.Root)
        val branch = GitExecutionSpecSupport.execute(fixture, GitOperation.Branch)
        val cleancheck = GitExecutionSpecSupport.execute(fixture, GitOperation.CheckSelectedIndex(selectionId, first))
        val cleanchanges = GitExecutionSpecSupport.execute(fixture, GitOperation.SelectedIndexChanges(selectionId, first))
        Files.writeString(fixture.checkout.resolve("selected.txt"), "changed\n")
        val status = GitExecutionSpecSupport.execute(fixture, GitOperation.Status)
        val staged = GitExecutionSpecSupport.execute(fixture, GitOperation.StageSelected(selectionId))
        val paths = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingPaths(first))
        val diff = GitExecutionSpecSupport.execute(fixture, GitOperation.PendingDiff(first))
        val committed = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitSelected(selectionId))
        val head = GitExecutionSpecSupport.execute(fixture, GitOperation.Head).toOption.get.valueC.toOption.get
        val pushed = GitExecutionSpecSupport.execute(fixture, GitOperation.Push(head, branchName))
        val fetched = GitExecutionSpecSupport.execute(fixture, GitOperation.Fetch)
        val tip = GitExecutionSpecSupport.execute(fixture, GitOperation.RemoteTip)
        val tracking = GitExecutionSpecSupport.execute(fixture, GitOperation.TrackingTip)
        val relation = GitExecutionSpecSupport.execute(fixture, GitOperation.Relation)
        val metadata = GitExecutionSpecSupport.execute(fixture, GitOperation.CommitMetadata(head))
        Then("actual typed values identify the canonical cwd and selected changes and the configured temporary remote converges")
        root.toOption.get.valueC.toOption shouldBe Some(fixture.checkout.toRealPath().toString)
        branch.toOption.get.valueC.toOption shouldBe Some("main")
        root.toOption.get.selectedPaths shouldBe empty
        branch.toOption.get.selectedPaths shouldBe empty
        cleancheck.toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        cleancheck.toOption.get.valueC.toOption shouldBe Some(GitIndexCheck(Set.empty))
        cleanchanges.toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded
        cleanchanges.toOption.get.valueC.toOption shouldBe Some(Vector.empty)
        cleancheck.toOption.get.selectedPaths.map(_.value) shouldBe Vector("selected.txt")
        cleanchanges.toOption.get.selectedPaths.map(_.value) shouldBe Vector("selected.txt")
        committed.toOption.get.selectedPaths.map(_.value) shouldBe Vector("selected.txt")
        status.toOption.get.valueC.toOption.get.map(_.path.value) shouldBe Vector("selected.txt")
        Vector(staged, committed, pushed, fetched).foreach(_.toOption.get.outcome shouldBe GitExecutionOutcome.Succeeded)
        paths.toOption.get.valueC.toOption.get.map(_.value) shouldBe Vector("selected.txt")
        diff.toOption.get.valueC.toOption.get.text should include("+changed")
        tip.toOption.get.valueC.toOption shouldBe Some(GitRemoteTip(branchName, head))
        tracking.toOption.get.valueC.toOption shouldBe Some(Some(head))
        relation.toOption.get.valueC.toOption shouldBe Some(GitHistoryCounts(0, 0))
        metadata.toOption.get.valueC.toOption.get.parents shouldBe Vector(first)
      } finally { driver.close(); fixture.close() }
    }
  }
}

private[cncf] final case class GitSpecFixture(
  root: Path,
  checkout: Path,
  endpoint: String,
  target: GitTarget,
  workspace: WorkspaceExecutionAdmission,
  definitions: Vector[ProcessProgramDefinition],
  policy: ProcessExecutionPolicy,
  admission: ProcessExecutionAdmission,
  profile: ProcessExecutionTestProfile,
  context: ExecutionContext
) {
  def close(): Unit = Using.resource(Files.walk(root)) { stream =>
    stream.sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(path => Files.deleteIfExists(path))
  }
}

private[cncf] final class GitSelectedCommitSpecDriver(receipts: Vector[ProcessExecutionResult]) extends ProcessExecutionDriver {
  private var _executions = Vector.empty[ResolvedProcessExecution]
  val safeIdentity: String = "git-selected-commit-spec"
  def executions: Vector[ResolvedProcessExecution] = _executions
  def startC(execution: ResolvedProcessExecution): Consequence[ProcessExecutionHandle] = {
    val index = _executions.size
    _executions = _executions :+ execution
    receipts.lift(index).map { receipt =>
      new DeterministicProcessExecutionDriver(Map(execution.request.capability -> receipt)).startC(execution)
    }.getOrElse(Consequence.serviceUnavailable("Unexpected selected-commit subprocess"))
  }
}

private[cncf] object GitExecutionSpecSupport {
  val owner = ComponentId("org.goldenport.spec.GitOwner")
  val workspaceId = WorkspaceId.parseC("git-project").toOption.get
  val objectId = GitObjectId.parseC("a" * 40).toOption.get
  val branchName = GitBranchName.parseC("main").toOption.get
  val selectionId = GitSelectionId.parseC("chosen").toOption.get
  val limits = ProcessExecutionLimits(Some(5000L), Some(5000L), Some(100L), Some(65536L), Some(65536L),
    Some(65536L), Some(32L), Some(65536L), Some(16L), Some(65536L), Some(65536L))
  val identityArguments = Vector("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "-c", "user.useConfigOnly=true")
  val operations: Vector[GitOperation[?]] = Vector(GitOperation.Branch, GitOperation.Root, GitOperation.Worktrees, GitOperation.RemoteTip,
    GitOperation.Head, GitOperation.Tree, GitOperation.Status, GitOperation.Shallow, GitOperation.Replacements,
    GitOperation.MergeHead, GitOperation.TrackingTip, GitOperation.Relation, GitOperation.MergeBase, GitOperation.StageFullState,
    GitOperation.IndexTree, GitOperation.UnmergedIndex, GitOperation.Fetch, GitOperation.FastForward(objectId),
    GitOperation.PendingMerge(objectId), GitOperation.CommitPending, GitOperation.Push(objectId, branchName),
    GitOperation.CreateCheckpoint(objectId, objectId), GitOperation.InstallCheckpoint(objectId, objectId),
    GitOperation.CommitMetadata(objectId), GitOperation.BlobContent(objectId), GitOperation.CheckPendingIndex(objectId),
    GitOperation.PendingDiff(objectId), GitOperation.PendingPaths(objectId), GitOperation.StageSelected(selectionId),
    GitOperation.StageSelectedAll(selectionId), GitOperation.CommitSelected(selectionId),
    GitOperation.CheckSelectedIndex(selectionId, objectId), GitOperation.SelectedIndexChanges(selectionId, objectId),
    GitOperation.TreeChanges(objectId, objectId))

  def capability(kind: GitOperationKind): ProcessCapabilityId = ProcessCapabilityId.parseC("git-" + kind.wireName).toOption.get

  def declaration(kind: GitOperationKind, endpoint: String): GitRuntimeDeclaration = GitRuntimeDeclaration(
    workspaceId, kind, capability(kind), "git-" + kind.wireName, Paths.get("/usr/bin/git"), branchName, "origin", branchName,
    endpoint, if (kind.requiresIdentity) Some(GitCommitIdentity("Fixture", "fixture@example.invalid")) else None,
    if (kind.selected) Some(selectionId) else None,
    if (kind == GitOperationKind.StageSelected || kind == GitOperationKind.StageSelectedAll) Some(GitPath.parseC("selected.txt").toOption.get) else None,
    if (kind == GitOperationKind.CommitSelected || GitPurposeCandidateExecution.isPurpose(kind)) Some("selected checkpoint") else None, limits, Map("PATH" -> "/usr/bin:/bin"),
    if (Set(GitOperationKind.CommitSelected, GitOperationKind.CheckSelectedIndex, GitOperationKind.SelectedIndexChanges, GitOperationKind.TreeEntries, GitOperationKind.CheckIgnore, GitOperationKind.PreparePurposeCandidate, GitOperationKind.MaterializePurposeCandidate, GitOperationKind.CommitPurposeCandidate).contains(kind))
      Vector(GitPath.parseC("selected.txt").toOption.get) else Vector.empty)

  def definition(binding: WorkspaceBinding, declaration: GitRuntimeDeclaration): Consequence[ProcessProgramDefinition] =
    GitProgramDefinition.createC(binding, declaration.operation, declaration.capability, declaration.identity,
      declaration.gitExecutable, declaration.localBranch, declaration.remote, declaration.remoteBranch, declaration.endpoint,
      declaration.commitIdentity, declaration.selectionId, declaration.selectedPath, declaration.commitMessage,
      declaration.limits, declaration.environment, declaration.selectedPaths)

  def result(text: String = "", termination: ProcessExecutionTermination = ProcessExecutionTermination.Exited(0),
    truncated: Boolean = false): ProcessExecutionResult = {
    val bytes = text.getBytes(StandardCharsets.UTF_8).toVector
    ProcessExecutionResult(termination, ProcessExecutionCapture(bytes, bytes.size.toLong, truncated),
      ProcessExecutionCapture(Vector.empty, 0L, false), Vector.empty, 1L, "git-spec")
  }

  def sample(kind: GitOperationKind, checkout: Path): String = kind match {
    case GitOperationKind.Branch => "main\n"
    case GitOperationKind.Root => checkout.toRealPath().toString + "\n"
    case GitOperationKind.Worktrees => s"worktree ${checkout.toRealPath()}\u0000HEAD ${objectId.value}\u0000branch refs/heads/main\u0000\u0000"
    case GitOperationKind.RemoteTip => objectId.value + "\trefs/heads/main\n"
    case GitOperationKind.Head | GitOperationKind.Tree | GitOperationKind.IndexTree | GitOperationKind.CreateCheckpoint |
        GitOperationKind.MergeHead | GitOperationKind.TrackingTip | GitOperationKind.MergeBase => objectId.value + "\n"
    case GitOperationKind.Status => " M selected.txt\u0000"
    case GitOperationKind.Shallow => "false\n"
    case GitOperationKind.Relation => "0\t0\n"
    case GitOperationKind.CommitMetadata => s"${objectId.value}\n${objectId.value}\n\n"
    case GitOperationKind.BlobContent => "blob\n"
    case GitOperationKind.PendingDiff => "diff\n"
    case GitOperationKind.PendingPaths => "selected.txt\u0000"
    case GitOperationKind.SelectedIndexChanges | GitOperationKind.TreeChanges =>
      s":000000 100644 ${"0" * 40} ${objectId.value} A\u0000selected.txt\u0000"
    case GitOperationKind.TreeEntries => s"100644 blob ${objectId.value}\tselected.txt\u0000"
    case _ => ""
  }

  def create(
    permission: WorkspacePermission = WorkspacePermission.Manage,
    component: ComponentId = owner,
    workspaceInstalled: Boolean = true,
    processInstalled: Boolean = true,
    capabilityGranted: Boolean = true,
    workspaceGranted: Boolean = true,
    driver: Option[ProcessExecutionDriver] = None,
    outputs: Map[GitOperationKind, ProcessExecutionResult] = Map.empty,
    checkoutName: String = "checkout",
    selectedPath: String = "selected.txt",
    diffStdoutBytes: Long = limits.stdoutBytes.get,
    selectedScopes: Vector[String] = Vector.empty,
    treeStdoutBytes: Long = limits.stdoutBytes.get,
    validationWorkspace: Boolean = false,
    excludedOperations: Set[GitOperationKind] = Set.empty,
    purposeLimits: ProcessExecutionLimits = limits,
    baseOverride: Option[Path] = None
  ): GitSpecFixture = {
    val base = baseOverride.getOrElse(Files.createDirectories(Paths.get("target", "git-execution-spec").toAbsolutePath))
    val root = Files.createTempDirectory(base, "case-")
    val checkout = Files.createDirectory(root.resolve(checkoutName))
    val endpoint = root.resolve("remote.git").toString
    val validationid = WorkspaceId.parseC("purpose-validation").toOption.get
    val validation = if (validationWorkspace) Vector(validationid -> Files.createDirectory(root.resolve("validation"))) else Vector.empty
    val workspace = WorkspaceExecutionAdmission.createC(Vector(workspaceId -> checkout) ++ validation,
      if (workspaceGranted) Vector(WorkspaceGrant(owner, workspaceId, permission)) ++
        validation.map(pair => WorkspaceGrant(owner, pair._1, WorkspacePermission.Manage)) else Vector.empty).toOption.get
    val binding = workspace.bindingC(workspaceId).toOption.get
    val definitions = GitOperationKind.values.toVector.filterNot(kind => excludedOperations(kind) ||
      GitManagedWorktreeExecution.isManaged(kind)).map { kind =>
      val declared = declaration(kind, endpoint)
      val selected = declared.copy(
        limits = if (kind == GitOperationKind.PendingDiff) declared.limits.copy(stdoutBytes = Some(diffStdoutBytes))
          else if (kind == GitOperationKind.TreeEntries) declared.limits.copy(stdoutBytes = Some(treeStdoutBytes))
          else if (GitPurposeCandidateExecution.isPurpose(kind)) purposeLimits else declared.limits,
        selectedPath = if (declared.selectedPath.nonEmpty) Some(GitPath.parseC(selectedPath).toOption.get) else None,
        selectedPaths = if (declared.selectedPaths.nonEmpty)
          (if (selectedScopes.isEmpty) Vector(selectedPath) else selectedScopes).map(GitPath.parseC(_).toOption.get)
          else Vector.empty)
      definition(binding, selected).toOption.get
    }
    val policy = ProcessExecutionPolicy.createC(definitions).toOption.get
    val grants = if (capabilityGranted) definitions.map(x => ProcessExecutionGrant(x.capability)) else Vector.empty
    val admission = ProcessExecutionAdmission.forComponentsC(policy, Map(owner -> grants)).toOption.get
    val profile = ProcessExecutionTestProfile(GitOperationKind.values.map(kind => capability(kind) ->
      outputs.getOrElse(kind, result(sample(kind, checkout)))).toMap)
    val context = contextFor(root, if (workspaceInstalled) Some(workspace) else None,
      if (processInstalled) Some(admission) else None, driver.getOrElse(profile.driver), component)
    GitSpecFixture(root, checkout, endpoint, GitTarget(workspaceId), workspace, definitions, policy, admission, profile, context)
  }

  def contextFor(root: Path, workspace: Option[WorkspaceExecutionAdmission], admission: Option[ProcessExecutionAdmission],
    driver: ProcessExecutionDriver, component: ComponentId = owner): ExecutionContext = {
    val area = Files.createDirectories(root.resolve("workareas"))
    GlobalContext.set(GlobalContext(new WorkAreaSpace(WorkAreaGroup(new FileWorkArea(WorkAreaId("git_spec"),
      WorkArea.Limit(None, None, None), area)))))
    val execution = ExecutionContext.create()
    val runtime = ScopeContext(ScopeKind.Runtime, "git-spec", None, execution.observability,
      processexecutiondriveroption = Some(driver), processexecutionadmissionoption = admission,
      workspaceExecutionAdmissionOption = workspace)
    val owning = Component.create(component.name, component, ComponentInstanceId.default(component), Protocol.empty)
    execution.withScope(Component.Context(component.name, runtime, owning, ComponentOrigin.Unknown)
      .createChildScope(ScopeKind.Service, "git").createChildScope(ScopeKind.Action, "execute"))
  }

  def execute[A](fixture: GitSpecFixture, operation: GitOperation[A]): Consequence[GitExecutionResult[A]] =
    new UnitOfWorkInterpreter(new UnitOfWork(fixture.context)).run(
      new GitSpecBehavior(Behavior.Core(fixture.context, None, None)).program(fixture.target, operation))

  def parse[A](fixture: GitSpecFixture, operation: GitOperation[A], text: String, exitCode: Int = 0): Either[String, A] = {
    val metadata = fixture.definitions.find(_._git_metadata.get.kind == operation.kind).get._git_metadata.get
    GitOutputParser.parse(operation, metadata, result(text).stdout, exitCode)
  }

  def initialize(fixture: GitSpecFixture, files: Map[String, String]): Unit = {
    setup(fixture.checkout, "init", "--initial-branch=main")
    setup(fixture.checkout, "config", "user.name", "Fixture")
    setup(fixture.checkout, "config", "user.email", "fixture@example.invalid")
    files.foreach { case (name, content) =>
      val path = fixture.checkout.resolve(name)
      Files.createDirectories(path.getParent)
      Files.writeString(path, content)
    }
    setup(fixture.checkout, "add", "--all", "--", ".")
    setup(fixture.checkout, "commit", "-m", "fixture initial")
  }

  /** Fixture initialization only; subject operations always use the owning typed UoW DSL. */
  def setup(directory: Path, arguments: String*): Unit = {
    val builder = new ProcessBuilder((Vector("/usr/bin/git") ++ arguments)*).directory(directory.toFile).redirectErrorStream(true)
    builder.environment().put("GIT_CONFIG_NOSYSTEM", "1")
    builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null")
    val process = builder.start()
    val output = Using.resource(process.getInputStream)(_.readAllBytes())
    if (process.waitFor() != 0) throw new IllegalStateException("Git fixture initialization failed: " + new String(output, StandardCharsets.UTF_8))
  }
}

private[cncf] final class GitSpecBehavior(val behaviorCore: Behavior.Core) extends Behavior {
  def createManagedWorktreeC(target: GitTarget, selection: GitManagedWorktreeSelection,
    expected: GitObjectId)(using uow: UnitOfWork): Consequence[GitManagedWorktreeAttempt] =
    git_create_managed_worktree_c(target, selection, expected)

  def createIdentifiedManagedWorktreeC(target: GitTarget, selection: GitManagedWorktreeSelection,
    expected: GitObjectId)(using uow: UnitOfWork): Consequence[GitIdentifiedManagedWorktreeAttempt] =
    git_create_identified_managed_worktree_c(target, selection, expected)

  def retireManagedWorktreeC(target: GitTarget, instance: GitManagedWorktreeInstance,
    expected: GitObjectId)(using uow: UnitOfWork): Consequence[GitManagedWorktreeRetirementAttempt] =
    git_retire_managed_worktree_c(target, instance, expected)

  def program[A](target: GitTarget, operation: GitOperation[A]): ExecUowM[GitExecutionResult[A]] = operation match {
    case GitOperation.Branch => git_branch(target)
    case GitOperation.Root => git_root(target)
    case GitOperation.Worktrees => git_worktrees(target)
    case GitOperation.RemoteTip => git_remote_tip(target)
    case GitOperation.Head => git_head(target)
    case GitOperation.Tree => git_tree(target)
    case GitOperation.Status => git_status(target)
    case GitOperation.Shallow => git_shallow(target)
    case GitOperation.Replacements => git_replacements(target)
    case GitOperation.MergeHead => git_merge_head(target)
    case GitOperation.TrackingTip => git_tracking_tip(target)
    case GitOperation.Relation => git_relation(target)
    case GitOperation.MergeBase => git_merge_base(target)
    case GitOperation.StageFullState => git_stage_full_state(target)
    case GitOperation.IndexTree => git_index_tree(target)
    case GitOperation.UnmergedIndex => git_unmerged_index(target)
    case GitOperation.Fetch => git_fetch(target)
    case GitOperation.FastForward(tip) => git_fast_forward(target, tip)
    case GitOperation.PendingMerge(tip) => git_pending_merge(target, tip)
    case GitOperation.CommitPending => git_commit_pending(target)
    case GitOperation.Push(tip, branch) => git_push(target, tip, branch)
    case GitOperation.CreateCheckpoint(tree, parent) => git_create_checkpoint(target, tree, parent)
    case GitOperation.InstallCheckpoint(commit, parent) => git_install_checkpoint(target, commit, parent)
    case GitOperation.CommitMetadata(commit) => git_commit_metadata(target, commit)
    case GitOperation.BlobContent(blob) => git_blob_content(target, blob)
    case GitOperation.CheckPendingIndex(parent) => git_check_pending_index(target, parent)
    case GitOperation.PendingDiff(parent) => git_pending_diff(target, parent)
    case GitOperation.PendingPaths(parent) => git_pending_paths(target, parent)
    case GitOperation.StageSelected(selectionId) => git_stage_selected(target, selectionId)
    case GitOperation.StageSelectedAll(selectionId) => git_stage_selected_all(target, selectionId)
    case GitOperation.CommitSelected(selectionId) => git_commit_selected(target, selectionId)
    case GitOperation.CheckSelectedIndex(selectionid, parent) => git_check_selected_index(target, selectionid, parent)
    case GitOperation.SelectedIndexChanges(selectionid, parent) => git_selected_index_changes(target, selectionid, parent)
    case GitOperation.TreeChanges(before, after) => git_tree_changes(target, before, after)
    case GitOperation.TreeEntries(tree, selectionid) => git_tree_entries(target, tree, selectionid)
    case GitOperation.CheckIgnore(selectionid) => git_check_ignore(target, selectionid)
    case GitOperation.RepositoryDirectories | GitOperation.CandidateIndexLinks | GitOperation.CandidateIndexChanges(_) |
        GitOperation.CandidateFilters | GitOperation.CandidateStatus =>
      ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.GitExec(target, operation)))
    case GitOperation.PreparePurposeCandidate(id, request) => git_prepare_purpose_candidate(target, id, request)
    case GitOperation.MaterializePurposeCandidate(id, candidate, workspace) => git_materialize_purpose_candidate(target, id, candidate, workspace)
    case GitOperation.CommitPurposeCandidate(id, candidate) => git_commit_purpose_candidate(target, id, candidate)
    case GitOperation.CreateManagedWorktree(_, _) | GitOperation.CreateIdentifiedManagedWorktree(_, _) |
        GitOperation.RetireManagedWorktree(_, _) | GitOperation.ReconnectManagedWorktree(_, _) =>
      ConsequenceT.liftF(Free.liftF(UnitOfWorkOp.GitExec(target, operation)))
    case GitOperation.ObserveManagedWorktree(selection, expected) => git_observe_managed_worktree(target, selection, expected)
  }
}
