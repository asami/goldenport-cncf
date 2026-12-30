package org.goldenport.cncf.finding

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import FindingDispositionV1.*
import FindingReinspection.*

class FindingReinspectionSpec extends AnyWordSpec with Matchers {
  "The bounded Scala source rule" should {
    "Given persisted source, when a member or policy changes, then interpret the observed changes" in {
      val dir = Files.createTempDirectory("cncf-reinspection-")
      try {
        Vector(false, true).foreach { generated =>
          val path = dir.resolve(if (generated) "Generated.scala" else "Handwritten.scala")
          val origin = if (generated) Some(GeneratedOrigin("cml:orders", "cml-1", "generation-1", "example.Orders#count")) else None
          def _write_(member: String): Unit = Files.write(path,
            s"package example\nclass Orders { $member }\n".getBytes(StandardCharsets.UTF_8))
          def _inspect_at_(rev: String, prohibited: Boolean = true): Observation = inspect(
            Selection(path, "example.Orders", "count", rev, rev, prohibited, origin))
          _write_("var count: Int = 1")
          val before = _inspect_at_("r1")
          val key = Key(Rule, Occurrence, Target("scala.member", "example.Orders#count"))
          before.inspection.findings.map(_.key) shouldBe Vector(key)
          before.gaps shouldBe empty
          val accept = Declaration(key, Kind.Accept, "Accepted explicitly", "decision:accept")
          val defer = Declaration(key, Kind.Defer, "Deferred explicitly", "decision:defer")
          interpretC(before.inspection, before.inspection, Vector(accept)).take.results.head.status shouldBe Status.Accepted
          interpretC(before.inspection, before.inspection, Vector(defer)).take.results.head.status shouldBe Status.Deferred
          val configured = _inspect_at_("policy-2", prohibited = false)
          val configure = Declaration(key, Kind.Configure, "Policy changed", "decision:configure")
          val configchange = ChangeEvidence(key, "r1", "policy-2", "policy:change")
          interpretC(before.inspection, configured.inspection, Vector(configure), Vector(configchange)).take.results.head.status shouldBe Status.Configured
          _write_("val count: Int = 1")
          val after = _inspect_at_("r2")
          val fix = Declaration(key, Kind.Fix, "Change member to val", "decision:fix")
          val change = ChangeEvidence(key, "r1", "r2", "diff:r1-r2")
          val report = interpretC(before.inspection, after.inspection, Vector(fix), Vector(change)).take
          report.results.head.status shouldBe Status.Corrected
          report.actionableBacklog shouldBe empty
          after.inspection.findings shouldBe empty
          val missing = inspect(Selection(path, "example.Orders", "absent", "r3", "r3", true, None))
          missing.gaps.head.kind shouldBe GapKind.Unsupported
          val uncovered = after.inspection.copy(coverage = Set.empty)
          interpretC(before.inspection, uncovered, Vector(fix), Vector(change)).take.results.head.status shouldBe Status.Unresolved
        }
      } finally {
        val paths = Files.list(dir)
        try paths.forEach(p => Files.deleteIfExists(p)) finally paths.close()
        Files.deleteIfExists(dir)
      }
    }

    "Given a captured source, when the file changes, then the snapshot retains its own observation and cannot be fabricated" in {
      val path = Files.createTempFile("cncf-capture-", ".scala")
      try {
        Files.writeString(path, "package example\nclass Orders { var count = 1 }\n")
        val selection = Selection(path, "example.Orders", "count", "s1", "i1", true)
        val captured = snapshot(selection).toOption.get
        Files.writeString(path, "package example\nclass Orders { val count = 1 }\n")
        val later = snapshot(selection.copy(sourceRevision = "s2", inspectionRevision = "i2")).toOption.get
        captured.text.contains("var count") shouldBe true
        captured.observation.inspection.findings.map(_.key) shouldBe Vector(
          Key(Rule, Occurrence, Target("scala.member", "example.Orders#count")))
        later.text.contains("val count") shouldBe true
        later.observation.inspection.findings shouldBe empty
        changeEvidence(captured, later, "change:1-2").isRight shouldBe true
        scala.compiletime.testing.typeCheckErrors("""
          import org.goldenport.cncf.finding.FindingReinspection.*
          def fabricate(s: Selection, o: Observation) = new SourceSnapshot(s, "fabricated", o)
        """).nonEmpty shouldBe true
        scala.compiletime.testing.typeCheckErrors("""
          import org.goldenport.cncf.finding.FindingReinspection.*
          def fabricate(s: SourceSnapshot) = s.copy(text = "fabricated")
        """).nonEmpty shouldBe true
      } finally Files.deleteIfExists(path)
    }

    "Given ambiguous or invalid source, when inspected, then report a gap without coverage" in {
      val path = Files.createTempFile("cncf-reinspection-", ".scala")
      try {
        Files.write(path, "package example\nclass Orders { var count = 1; val count = 2 }".getBytes(StandardCharsets.UTF_8))
        val selected = Selection(path, "example.Orders", "count", "s1", "i1", true)
        val ambiguous = inspect(selected)
        ambiguous.gaps.head.kind shouldBe GapKind.Unsupported
        ambiguous.inspection.coverage shouldBe empty
        val badorigin = GeneratedOrigin("cml:orders", "c1", "g1", "example.Other#count")
        inspect(selected.copy(generatedOrigin = Some(badorigin))).gaps.head.kind shouldBe GapKind.Unsupported
        Files.write(path, "not valid Scala {{{".getBytes(StandardCharsets.UTF_8))
        inspect(selected).gaps.head.kind shouldBe GapKind.Failed
      } finally Files.deleteIfExists(path)
    }
    "Given persisted handwritten annotations, when read and reinspected, then V1 retains their decisions" in {
      val path = Files.createTempFile("cncf-declaration-", ".scala")
      try {
        val target = Target("scala.member", "example.Orders#count")
        def _write_(kind: String, member: String): Unit = {
          val annotation = s"""@org.goldenport.cncf.finding.annotation.FindingDisposition(rule = "${Rule}", finding = "${Occurrence}", scope = "scala.member", target = "example.Orders#count", kind = "$kind", reason = "Explicit decision", provenance = "decision:1")"""
          Files.write(path, s"package example\nclass Orders { $annotation $member }\n".getBytes(StandardCharsets.UTF_8))
        }
        def _selection_(source: String, revision: String, policy: Boolean = true): Selection =
          Selection(path, "example.Orders", "count", source, revision, policy)
        _write_("accept", "var count: Int = 1")
        val before = snapshot(_selection_("source-1", "inspection-1")).toOption.get
        val accept = readDeclarations(before.selection).toOption.get
        accept.head.key.target shouldBe target
        interpretC(before.observation.inspection, before.observation.inspection, accept).take.results.head.status shouldBe Status.Accepted
        _write_("defer", "var count: Int = 1")
        val deferred = snapshot(_selection_("source-2", "inspection-2")).toOption.get
        val defer = readDeclarations(deferred.selection).toOption.get
        interpretC(deferred.observation.inspection, deferred.observation.inspection, defer).take.results.head.status shouldBe Status.Deferred
        _write_("fix", "val count: Int = 1")
        val after = snapshot(_selection_("source-3", "inspection-3")).toOption.get
        val fix = readDeclarations(after.selection).toOption.get
        val change = changeEvidence(deferred, after, "source-change:2-3").toOption.get
        interpretC(deferred.observation.inspection, after.observation.inspection, fix, Vector(change)).take.results.head.status shouldBe Status.Corrected
        _write_("configure", "var count: Int = 1")
        val configuredbefore = snapshot(_selection_("source-4", "inspection-4")).toOption.get
        val configuredafter = snapshot(_selection_("source-4", "inspection-5", false)).toOption.get
        val configure = readDeclarations(configuredafter.selection).toOption.get
        val configchange = changeEvidence(configuredbefore, configuredafter, "policy-change:4-5").toOption.get
        interpretC(configuredbefore.observation.inspection, configuredafter.observation.inspection, configure, Vector(configchange)).take.results.head.status shouldBe Status.Configured
        changeEvidence(configuredafter, configuredafter, "policy-change:4-5").isLeft shouldBe true
        _write_("accept", "var count: Int = 1")
        val text = Files.readString(path).replace("example.Orders#count", "example.Orders#other")
        Files.writeString(path, text)
        readDeclarations(_selection_("source-5", "inspection-6")).isLeft shouldBe true
        _write_("accept", "var count: Int = 1")
        val original = Files.readString(path)
        Files.writeString(path, original.replace("reason = \"Explicit decision\"", "reason = nonLiteral"))
        readDeclarations(_selection_("source-6", "inspection-7")).isLeft shouldBe true
        val annotation = original.substring(original.indexOf("@"), original.indexOf(" var count"))
        Files.writeString(path, original.replace(annotation, annotation + " " + annotation))
        readDeclarations(_selection_("source-7", "inspection-8")).isLeft shouldBe true
      } finally Files.deleteIfExists(path)
    }
    "Given retained Cozy output, when selecting its case-class parameter, then inspect that exact member" in {
      val path = sys.props.get("cncf.reinspection.cozy.order").map(java.nio.file.Paths.get(_)).getOrElse {
        cancel("Set cncf.reinspection.cozy.order to the retained Cozy-generated Order.scala")
      }
      val observation = inspect(Selection(path, "org.sample.singlevalueobject.entity.Order", "name",
        "cozy-order-source", "cozy-order-inspection", prohibitMutable = true,
        memberMode = MemberMode.CaseClassParameter))
      observation.gaps shouldBe empty
      observation.inspection.findings shouldBe empty
      observation.inspection.coverage shouldBe Set(Coverage(Rule,
        Target("scala.member", "org.sample.singlevalueobject.entity.Order#name")))
    }
  }
}
