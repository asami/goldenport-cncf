package org.goldenport.cncf.dataintegration

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.datastore.DataStore

/** Values stored at issuance, not an authorization or a writer capability. */
object ImmutableDocument {
  final case class Storage(documents: DataStore.CollectionId, lineages: DataStore.CollectionId,
    lifecycle: DataStore.CollectionId)
  final case class Lineage(id: String, expectedHead: Option[String], expectedVersion: Long,
    predecessor: Option[String], reason: Option[String])
  final case class Issue(id: String, sourceCollection: String, source: DataStore.EntryId, sourceRevision: Long,
    lineage: Lineage, contract: String, kind: String, schemaVersion: Int, issuer: String, tenant: String,
    issuedAt: String, templateVersion: String, rendererVersion: String, format: String,
    parameters: Json, fields: Set[(String, String)], frozenSource: Json, references: Json, provenance: Json, content: Vector[Byte])
  final case class Stored(issue: Issue, contentDigest: String, evidenceDigest: String)

  /** Trusted host binds subject and tenant to its current authorization context. */
  final case class Request(key: String, purpose: String, subject: String, tenant: String,
    sourceCollection: String, source: DataStore.EntryId, expectedRevision: Long,
    lineage: Lineage, contract: String, kind: String, schemaVersion: Int, templateVersion: String,
    rendererVersion: String, format: String, parameters: Json, fields: Set[(String, String)])
  final case class Result(document: Stored, replayed: Boolean)
  val EventName = "cncf.document.issued"
  val DocumentIdAttribute = "component.document.id"
  val SourceCollectionAttribute = "component.document.source.collection"
  val ContentDigestAttribute = "component.document.content.sha256"
  val EvidenceDigestAttribute = "component.document.evidence.sha256"

  def requestC(r: Request): Consequence[Json] = {
    val l = if (r == null) null else r.lineage
    if (r == null || !_text(r.key) || !_text(r.subject) || !_text(r.tenant) || !_text(r.sourceCollection) ||
        r.source == null || !_text(r.source.print) || r.expectedRevision <= 0 || l == null || !_text(l.id) ||
        l.expectedHead == null || l.predecessor == null || l.reason == null || l.expectedVersion < 0 ||
        l.expectedVersion == Long.MaxValue ||
        (if (r.purpose == "issue") l.expectedVersion != 0 || l.expectedHead.nonEmpty || l.predecessor.nonEmpty || l.reason.nonEmpty
         else if (r.purpose == "reissue") l.expectedVersion == 0 || !l.expectedHead.exists(_text) ||
           l.predecessor != l.expectedHead || !l.reason.exists(_text) else true) ||
        !_text(r.contract) || !_text(r.kind) || r.schemaVersion <= 0 || !_text(r.templateVersion) || !_text(r.rendererVersion) ||
        !_text(r.format) || r.parameters == null || r.parameters.noSpaces.length > 1048576 || !_fields_valid(r.fields))
      Consequence.argumentInvalid("Invalid document request")
    else Consequence.success(Json.obj("key" -> Json.fromString(r.key), "purpose" -> Json.fromString(r.purpose),
      "subject" -> Json.fromString(r.subject), "tenant" -> Json.fromString(r.tenant),
      "sourceCollection" -> Json.fromString(r.sourceCollection), "source" -> Json.fromString(r.source.print),
      "expectedRevision" -> Json.fromLong(r.expectedRevision), "lineage" -> Json.fromString(l.id),
      "head" -> l.expectedHead.fold(Json.Null)(Json.fromString), "version" -> Json.fromLong(l.expectedVersion),
      "predecessor" -> l.predecessor.fold(Json.Null)(Json.fromString), "reason" -> l.reason.fold(Json.Null)(Json.fromString),
      "contract" -> Json.fromString(r.contract), "kind" -> Json.fromString(r.kind), "schemaVersion" -> Json.fromInt(r.schemaVersion),
      "template" -> Json.fromString(r.templateVersion), "renderer" -> Json.fromString(r.rendererVersion),
      "format" -> Json.fromString(r.format), "parameters" -> r.parameters, "fields" -> _fields_json(r.fields)))
  }

  def matchesRequest(i: Issue, r: Request): Boolean = i != null && r != null &&
    i.sourceCollection == r.sourceCollection && i.source != null && r.source != null && i.source.print == r.source.print && i.sourceRevision == r.expectedRevision &&
    i.lineage == r.lineage && i.contract == r.contract && i.kind == r.kind && i.schemaVersion == r.schemaVersion &&
    i.issuer == r.subject && i.tenant == r.tenant && i.templateVersion == r.templateVersion &&
    i.rendererVersion == r.rendererVersion && i.format == r.format && i.parameters == r.parameters && i.fields == r.fields

  private def _fields_valid(fields: Set[(String, String)]): Boolean = fields != null && fields.nonEmpty &&
    fields.size <= 4096 && fields.forall(x => x != null && _text(x._1) && _text(x._2))
  private def _fields_json(fields: Set[(String, String)]): Json = Json.fromValues(fields.toVector.sorted.map {
    case (shape, field) => Json.arr(Json.fromString(shape), Json.fromString(field))
  })
  private def _text(s: String): Boolean = s != null && s.nonEmpty && s == s.trim && s.length <= 512
  def validateC(i: Issue): Consequence[Unit] = {
    val l = if (i == null) null else i.lineage
    val valid = i != null && _text(i.id) && _text(i.sourceCollection) && i.source != null && _text(i.source.print) && i.sourceRevision > 0 &&
      l != null && _text(l.id) && l.expectedHead != null && l.predecessor != null && l.reason != null &&
      l.expectedVersion >= 0 && l.expectedVersion < Long.MaxValue &&
      (if (l.expectedVersion == 0) l.expectedHead.isEmpty && l.predecessor.isEmpty && l.reason.isEmpty
       else l.expectedHead.exists(_text) && l.predecessor == l.expectedHead && l.reason.exists(_text)) &&
      _text(i.contract) && _text(i.kind) && i.schemaVersion > 0 && _text(i.issuer) && _text(i.tenant) && _text(i.issuedAt) &&
      _text(i.templateVersion) && _text(i.rendererVersion) && _text(i.format) &&
      i.parameters != null && _fields_valid(i.fields) && i.frozenSource != null && i.references != null && i.provenance != null &&
      i.content != null && i.content.size <= 16777216
    if (valid) Consequence.unit else Consequence.argumentInvalid("Invalid immutable document issuance facts")
  }
  private def _digest(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
  private def _evidence(i: Issue): Json = Json.obj(
    "id" -> Json.fromString(i.id), "sourceCollection" -> Json.fromString(i.sourceCollection), "source" -> Json.fromString(i.source.print),
    "sourceRevision" -> Json.fromLong(i.sourceRevision), "lineage" -> Json.fromString(i.lineage.id),
    "lineageVersion" -> Json.fromLong(i.lineage.expectedVersion + 1),
    "predecessor" -> i.lineage.predecessor.fold(Json.Null)(Json.fromString),
    "reason" -> i.lineage.reason.fold(Json.Null)(Json.fromString),
    "contract" -> Json.fromString(i.contract), "kind" -> Json.fromString(i.kind), "schemaVersion" -> Json.fromInt(i.schemaVersion),
    "issuer" -> Json.fromString(i.issuer), "tenant" -> Json.fromString(i.tenant),
    "issuedAt" -> Json.fromString(i.issuedAt), "templateVersion" -> Json.fromString(i.templateVersion),
    "rendererVersion" -> Json.fromString(i.rendererVersion), "format" -> Json.fromString(i.format),
    "parameters" -> i.parameters, "fields" -> _fields_json(i.fields), "sourceValues" -> i.frozenSource, "references" -> i.references,
    "provenance" -> i.provenance)
  def encodeC(i: Issue): Consequence[(String, Stored)] = validateC(i).map { _ =>
    val contentDigest = _digest(i.content.toArray)
    val evidence = _evidence(i)
    val evidenceDigest = _digest(evidence.noSpaces.getBytes(UTF_8))
    val payload = Json.obj("evidence" -> evidence, "content" -> Json.fromString(Base64.getEncoder.encodeToString(i.content.toArray)),
      "contentDigest" -> Json.fromString(contentDigest), "evidenceDigest" -> Json.fromString(evidenceDigest)).noSpaces
    (payload, Stored(i.copy(source = DataStore.StringEntryId(i.source.print), content = i.content.toVector), contentDigest, evidenceDigest))
  }.flatMap { result =>
    if (result._1.length <= 24000000) Consequence.success(result)
    else Consequence.argumentInvalid("Document evidence exceeds storage limit")
  }

  /** Validate stored digests before returning bytes. Decoding does not confer access. */
  def decodeC(payload: String): Consequence[Stored] = Consequence {
    require(payload != null && payload.length <= 24000000, "Document payload exceeds limit")
    val root = io.circe.parser.parse(payload).fold(throw _, identity).hcursor
    val e = root.downField("evidence")
    def text(c: io.circe.HCursor, name: String): String = c.get[String](name).fold(throw _, identity)
    val ec = e.success.getOrElse(throw new IllegalArgumentException("missing document evidence"))
    def optional(name: String): Option[String] = ec.get[Option[String]](name).fold(throw _, identity)
    val version = ec.get[Long]("lineageVersion").fold(throw _, identity)
    val predecessor = optional("predecessor")
    val source = DataStore.StringEntryId(text(ec, "source"))
    val fieldArray = ec.get[Vector[Vector[String]]]("fields").fold(throw _, identity)
    require(fieldArray.forall(_.size == 2))
    val fields = fieldArray.map(x => (x(0), x(1))).toSet
    require(fields.size == fieldArray.size)
    val bytes = Base64.getDecoder.decode(root.get[String]("content").fold(throw _, identity)).toVector
    val issue = Issue(text(ec, "id"), text(ec, "sourceCollection"), source, ec.get[Long]("sourceRevision").fold(throw _, identity),
      Lineage(text(ec, "lineage"), predecessor, version - 1, predecessor, optional("reason")),
      text(ec, "contract"), text(ec, "kind"), ec.get[Int]("schemaVersion").fold(throw _, identity), text(ec, "issuer"),
      text(ec, "tenant"), text(ec, "issuedAt"), text(ec, "templateVersion"), text(ec, "rendererVersion"),
      text(ec, "format"), ec.get[Json]("parameters").fold(throw _, identity), fields,
      ec.get[Json]("sourceValues").fold(throw _, identity), ec.get[Json]("references").fold(throw _, identity),
      ec.get[Json]("provenance").fold(throw _, identity), bytes)
    val (canonical, stored) = encodeC(issue).take
    require(canonical == payload, "Document evidence or content digest differs")
    stored
  }
}
