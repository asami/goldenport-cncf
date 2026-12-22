package org.goldenport.cncf.datastore

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentEventDomain
import org.goldenport.record.{Field, Record}
import org.simplemodeling.model.datatype.EntityRevision

/** Internal facts, never an admission token. The host owns authority binding. */
private[cncf] object ComponentManagedMutation {
  final case class Result(record: Record, revision: EntityRevision, changed: Boolean, replayed: Boolean)
  val RootIdAttribute = "component.root.id"
  val RevisionAttribute = "component.root.revision"

  private def digest(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  def historyNamespace(domain: ComponentEventDomain): String = {
    val framed = Json.arr(Json.fromString(domain.owner.canonicalKey), Json.fromString(domain.storeName),
      Json.fromString(domain.epoch)).noSpaces
    "cncf.component.v1." + digest(framed.getBytes(UTF_8))
  }

  private def identityJson(identity: ComponentMutationIdentity, subject: String): Json = Json.arr(
    Json.fromString(identity.owner), Json.fromString(identity.domain), Json.fromString(identity.epoch),
    Json.fromString(identity.entityId), Json.fromString(identity.operation),
    Json.fromString(subject), Json.fromString(identity.requestKey))

  def receiptId(identity: ComponentMutationIdentity, facts: ComponentMutationRequestFacts): DataStore.StringEntryId =
    DataStore.StringEntryId("mutation-v1-" + digest(identityJson(identity, facts.subject).noSpaces.getBytes(UTF_8)))

  def requestJson(identity: ComponentMutationIdentity, facts: ComponentMutationRequestFacts,
      names: Vector[String]): Json = Json.obj(
    "identity" -> identityJson(identity, facts.subject), "expectedRevision" -> Json.fromLong(identity.expectedRevision),
    "arguments" -> Json.fromString(Base64.getEncoder.encodeToString(facts.canonicalPatch.toArray)),
    "events" -> Json.fromValues(names.map(Json.fromString)))

  /** Bounded exact physical SQLite snapshot for receipt comparison, never a
    * lossy toString conversion. Unsupported values make the transaction fail.
    */
  def snapshotRecordC(json: Json): Consequence[Record] = Consequence {
    require(json != null && json.noSpaces.getBytes(UTF_8).length <= 1048576)
    val fields = json.asArray.getOrElse(throw new IllegalArgumentException("snapshot array required"))
    require(fields.size <= 4096)
    val decoded = fields.map { item =>
      val pair = item.asArray.getOrElse(throw new IllegalArgumentException("snapshot field required"))
      require(pair.size == 2)
      val key = pair(0).asString.getOrElse(throw new IllegalArgumentException("snapshot key required"))
      val encoded = pair(1).asArray.getOrElse(throw new IllegalArgumentException("snapshot scalar required"))
      val tag = encoded.headOption.flatMap(_.asString).getOrElse(throw new IllegalArgumentException("snapshot tag required"))
      val value: Any = tag match {
        case "null" if encoded.size == 1 => null
        case "text" if encoded.size == 2 => encoded(1).asString.get
        case "integer" if encoded.size == 2 => encoded(1).asNumber.flatMap(_.toLong).get
        case "real" if encoded.size == 2 =>
          val n = java.lang.Double.valueOf(encoded(1).asString.get)
          require(java.lang.Double.isFinite(n.doubleValue()))
          n
        case "blob" if encoded.size == 2 => Base64.getDecoder.decode(encoded(1).asString.get)
        case _ => throw new IllegalArgumentException("invalid snapshot scalar")
      }
      Field(key, Field.Value.Single(value))
    }
    require(decoded.map(_.key).distinct.size == decoded.size)
    Record(decoded)
  }.flatMap { record => snapshotC(record).flatMap { roundtrip =>
    if (roundtrip == json) Consequence.success(record)
    else Consequence.stateConflict("Component receipt snapshot is not canonical")
  }}

  def snapshotC(record: Record): Consequence[Json] = Consequence {
    require(record != null && record.fields.size <= 4096 &&
      record.fields.map(_.key).distinct.size == record.fields.size)
    def scalar(value: Any): Json = value match {
      case None | null => Json.arr(Json.fromString("null"))
      case Some(x) => scalar(x)
      case x: String => Json.arr(Json.fromString("text"), Json.fromString(x))
      case x: java.lang.Integer => Json.arr(Json.fromString("integer"), Json.fromLong(x.longValue))
      case x: java.lang.Long => Json.arr(Json.fromString("integer"), Json.fromLong(x.longValue))
      case x: java.lang.Short => Json.arr(Json.fromString("integer"), Json.fromLong(x.longValue))
      case x: java.lang.Double if java.lang.Double.isFinite(x.doubleValue()) =>
        Json.arr(Json.fromString("real"), Json.fromString(java.lang.Double.toHexString(x.doubleValue())))
      case x: Array[Byte] => Json.arr(Json.fromString("blob"), Json.fromString(Base64.getEncoder.encodeToString(x)))
      case _ => throw new IllegalArgumentException("unsupported SQLite physical scalar")
    }
    val encoded = Json.fromValues(record.fields.sortBy(_.key).map { field =>
      Json.arr(Json.fromString(field.key), scalar(field.value.single))
    })
    require(encoded.noSpaces.getBytes(UTF_8).length <= 1048576)
    encoded
  }
}
