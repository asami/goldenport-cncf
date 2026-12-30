package org.goldenport.cncf.finding

import java.nio.ByteBuffer
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path}
import scala.meta.*
import scala.util.control.NonFatal
import FindingDispositionV1.*

/** A deliberately bounded, opt-in source rule, not a CAR lint or Scalafix runner. */
object FindingReinspection {
  val Rule = "cncf.scala.mutable-member.v1"
  val Occurrence = "mutable-member"

  final case class GeneratedOrigin(cmlIdentity: String, cmlRevision: String,
    generationRevision: String, generatedSymbol: String)
  enum MemberMode { case Body, CaseClassParameter }
  final case class Selection(path: Path, owner: String, member: String,
    sourceRevision: String, inspectionRevision: String, prohibitMutable: Boolean,
    generatedOrigin: Option[GeneratedOrigin] = None, memberMode: MemberMode = MemberMode.Body)
  enum GapKind { case Unsupported, Failed }
  final case class Gap(rule: String, target: Target, kind: GapKind, detail: String)
  final case class Observation(inspection: Inspection, sourceRevision: String,
    generatedOrigin: Option[GeneratedOrigin], gaps: Vector[Gap])

  private val _identifier = "[A-Za-z_][A-Za-z0-9_]*".r
  private def _valid_name(s: String): Boolean = s != null && _identifier.matches(s)
  private def _valid_text(s: String): Boolean = s != null && s.nonEmpty && s == s.trim && !s.exists(_.isControl)
  private def _valid_owner(s: String): Boolean = s != null && s.split("\\.", -1).toVector.forall(_valid_name)

  /** Reads the persisted file exactly once. Revisions and origin are trusted caller facts;
    * callers must bind them to the bytes and generation provenance themselves. */
  def inspect(selection: Selection): Observation =
    _inspect(selection, () => _read_source(selection.path))

  private def _read_source(path: Path): String = {
    val decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    decoder.decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString
  }

  private def _inspect(selection: Selection, read: () => String): Observation = {
    require(selection != null, "selection is required")
    val target = Target("scala.member", s"${selection.owner}#${selection.member}")
    def _gap_(kind: GapKind, detail: String) = Observation(
      Inspection(Option(selection.inspectionRevision).getOrElse(""), Vector.empty, Set.empty),
      selection.sourceRevision, selection.generatedOrigin, Vector(Gap(Rule, target, kind, detail)))
    val originvalid = selection.generatedOrigin != null && selection.generatedOrigin.forall(o => o != null &&
      _valid_text(o.cmlIdentity) && _valid_text(o.cmlRevision) && _valid_text(o.generationRevision) &&
      o.generatedSymbol == s"${selection.owner}#${selection.member}")
    if (selection.path == null || !_valid_owner(selection.owner) || !_valid_name(selection.member) ||
      !_valid_text(selection.sourceRevision) || !_valid_text(selection.inspectionRevision) || !originvalid)
      _gap_(GapKind.Unsupported, "invalid selection, revisions or generated origin")
    else try {
      val input = read()
      implicit val dialect: Dialect = dialects.Scala3
      input.parse[Source] match {
        case Parsed.Error(_, _, _) => _gap_(GapKind.Failed, "Scala 3 parse failed")
        case Parsed.Success(source) =>
          // Only a single simple package and top-level class/trait/object is supported.
          val parts = selection.owner.split("\\.").toVector
          val pkg = parts.dropRight(1).mkString(".")
          val owner = parts.last
          val stats = if (pkg.isEmpty) Some(source.stats) else source.stats match {
            case List(p: Pkg) if p.ref.syntax.replace("`", "") == pkg => Some(p.stats)
            case _ => None
          }
          val owners = stats.toVector.flatten.collect {
            case x: Defn.Class if x.name.value == owner => x
          }
          val bodies = stats.toVector.flatten.collect {
            case x: Defn.Class if x.name.value == owner => x.templ.stats
            case x: Defn.Trait if x.name.value == owner => x.templ.stats
            case x: Defn.Object if x.name.value == owner => x.templ.stats
          }
          val selected = selection.memberMode match {
            case MemberMode.Body if bodies.size == 1 => Some(bodies.head)
            case MemberMode.CaseClassParameter if owners.size == 1 &&
                owners.head.mods.exists(_.isInstanceOf[Mod.Case]) => Some(owners.head.templ.stats)
            case _ => None
          }
          if (selected.isEmpty) _gap_(GapKind.Unsupported, "owner is absent, ambiguous or outside supported package form")
          else {
            val matches = selection.memberMode match {
              case MemberMode.Body => selected.get.flatMap {
                case x: Defn.Var if x.pats.exists(_.syntax == selection.member) => Some((true, x.pats.size == 1 && x.pats.head.isInstanceOf[Pat.Var]))
                case x: Defn.Val if x.pats.exists(_.syntax == selection.member) => Some((false, x.pats.size == 1 && x.pats.head.isInstanceOf[Pat.Var]))
                case x: Decl.Var if x.pats.exists(_.syntax == selection.member) => Some((true, x.pats.size == 1 && x.pats.head.isInstanceOf[Pat.Var]))
                case x: Decl.Val if x.pats.exists(_.syntax == selection.member) => Some((false, x.pats.size == 1 && x.pats.head.isInstanceOf[Pat.Var]))
                case _ => None
              }
              case MemberMode.CaseClassParameter => owners.head.ctor.paramss.flatten.filter(_.name.value == selection.member).map { p =>
                (p.mods.exists(_.isInstanceOf[Mod.VarParam]), true)
              }
            }
            val methodcollision = selected.get.exists {
              case x: Defn.Def => x.name.value == selection.member
              case x: Decl.Def => x.name.value == selection.member
              case _ => false
            }
            if (methodcollision || matches.size != 1 || !matches.head._2)
              _gap_(GapKind.Unsupported, "member is absent, ambiguous or not a simple single binding")
            else {
              val findings = if (selection.prohibitMutable && matches.head._1)
                Vector(Finding(Key(Rule, Occurrence, target), "Mutable member is prohibited by the selected policy"))
              else Vector.empty
              Observation(Inspection(selection.inspectionRevision, findings, Set(Coverage(Rule, target))),
                selection.sourceRevision, selection.generatedOrigin, Vector.empty)
            }
          }
      }
    } catch { case NonFatal(_) => _gap_(GapKind.Failed, "source read or UTF-8 decoding failed") }
  }
  /** A host-bound snapshot; the revision remains an explicit caller fact. */
  final class SourceSnapshot private[FindingReinspection] (
    val selection: Selection, val text: String, val observation: Observation)

  def snapshot(selection: Selection): Either[String, SourceSnapshot] = try {
    if (selection == null || selection.path == null) Left("selection and source path are required")
    else {
      val text = _read_source(selection.path)
      val observation = _inspect(selection, () => text)
      if (observation.gaps.nonEmpty) Left("inspection did not complete")
      else Right(new SourceSnapshot(selection, text, observation))
    }
  } catch { case NonFatal(_) => Left("source read or UTF-8 decoding failed") }

  /** Change evidence reflects observed source or policy differences; admission remains external. */
  def changeEvidence(before: SourceSnapshot, after: SourceSnapshot, reference: String): Either[String, ChangeEvidence] = {
    if (before == null || after == null || !_valid_text(reference)) Left("snapshots and change reference are required")
    else if (before.selection.owner != after.selection.owner || before.selection.member != after.selection.member ||
      before.selection.memberMode != after.selection.memberMode || before.selection.path != after.selection.path)
      Left("snapshots must select the same source member")
    else if (before.observation.gaps.nonEmpty || after.observation.gaps.nonEmpty ||
      before.selection.inspectionRevision == after.selection.inspectionRevision)
      Left("completed observations with distinct inspection revisions are required")
    else if (before.text == after.text && before.selection.prohibitMutable == after.selection.prohibitMutable)
      Left("no observed source or policy change")
    else if (before.text != after.text && before.selection.sourceRevision == after.selection.sourceRevision)
      Left("changed source requires a distinct source revision")
    else Right(ChangeEvidence(Key(Rule, Occurrence, Target("scala.member", s"${before.selection.owner}#${before.selection.member}")),
      before.selection.inspectionRevision, after.selection.inspectionRevision, reference))
  }

  /** Reads only fully-qualified V1 annotations with literal named arguments on a direct body member. */
  def readDeclarations(selection: Selection): Either[String, Vector[Declaration]] = try {
    if (selection == null || selection.path == null || !_valid_owner(selection.owner) ||
      !_valid_name(selection.member) || selection.memberMode != MemberMode.Body || selection.generatedOrigin.nonEmpty)
      Left("handwritten body member selection required")
    else {
      val text = _read_source(selection.path)
      implicit val dialect: Dialect = dialects.Scala3
      text.parse[Source] match {
        case Parsed.Error(_, _, _) => Left("Scala 3 parse failed")
        case Parsed.Success(source) =>
          val parts = selection.owner.split("\\.").toVector
          val pkg = parts.dropRight(1).mkString(".")
          val stats = if (pkg.isEmpty) Some(source.stats) else source.stats match {
            case List(p: Pkg) if p.ref.syntax.replace("`", "") == pkg => Some(p.stats)
            case _ => None
          }
          val bodies = stats.toVector.flatten.collect {
            case x: Defn.Class if x.name.value == parts.last => x.templ.stats
            case x: Defn.Trait if x.name.value == parts.last => x.templ.stats
            case x: Defn.Object if x.name.value == parts.last => x.templ.stats
          }
          if (bodies.size != 1) Left("owner absent or ambiguous")
          else {
            val members = bodies.head.collect {
              case x: Defn.Var if x.pats.size == 1 && x.pats.head.syntax == selection.member => x.mods
              case x: Defn.Val if x.pats.size == 1 && x.pats.head.syntax == selection.member => x.mods
              case x: Decl.Var if x.pats.size == 1 && x.pats.head.syntax == selection.member => x.mods
              case x: Decl.Val if x.pats.size == 1 && x.pats.head.syntax == selection.member => x.mods
            }
            if (members.size != 1 || _inspect(selection, () => text).gaps.nonEmpty) Left("member absent, ambiguous or unsupported")
            else {
              val annotations = members.head.collect { case x: Mod.Annot if x.init.tpe.syntax.endsWith("FindingDisposition") => x }
              val target = Target("scala.member", s"${selection.owner}#${selection.member}")
              annotations.foldLeft[Either[String, Vector[Declaration]]](Right(Vector.empty)) { (prior, annotation) =>
                prior.flatMap { values =>
                  if (annotation.init.tpe.syntax != "org.goldenport.cncf.finding.annotation.FindingDisposition")
                    Left("annotation must use the fully qualified V1 name")
                  else {
                    val args = annotation.init.argss.flatten
                    val pairs = args.collect {
                      case Term.Assign(Term.Name(name), Lit.String(value)) => name -> value
                      case Term.Assign(Term.Name("abiVersion"), Lit.Int(value)) => "abiVersion" -> value.toString
                    }
                    val fields = pairs.toMap
                    val names = Set("rule", "finding", "scope", "target", "kind", "reason", "provenance")
                    if (pairs.size != args.size || pairs.map(_._1).distinct.size != pairs.size ||
                      !names.subsetOf(fields.keySet) || !fields.keySet.subsetOf(names + "abiVersion"))
                      Left("annotation requires distinct literal named V1 fields")
                    else {
                      val version = fields.get("abiVersion").map(_.toInt).getOrElse(1)
                      val properties = FindingDispositionRepresentation.Properties(version, fields("rule"), fields("finding"),
                        fields("scope"), fields("target"), fields("kind"), fields("reason"), fields("provenance"))
                      val decoded = FindingDispositionRepresentation.decodeC(properties)
                      if (!decoded.isSuccess) Left("invalid V1 annotation")
                      else {
                        val declaration = decoded.take
                        if (declaration.key.target != target) Left("annotation does not bind to selected target")
                        else if (values.exists(_.key == declaration.key)) Left("duplicate annotation finding binding")
                        else Right(values :+ declaration)
                      }
                    }
                  }
                }
              }
            }
          }
      }
    }
  } catch { case NonFatal(_) => Left("unreadable or malformed source declaration") }

}
