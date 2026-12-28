package org.goldenport.cncf.entity

import io.circe.Json
import io.circe.parser.parse
import org.goldenport.cncf.context.{ExecutionContext, SubjectKind}
import org.goldenport.cncf.security.{AuthenticationProviderIdentity, SecuritySubject}
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.datastore.sql.SqlDataStore
import org.simplemodeling.model.datatype.EntityCollectionId
import org.goldenport.record.Record
import org.simplemodeling.model.datatype.EntityId

/** A persisted owner is qualified by the selected authentication provider and row.
  * The encoded form is data, not authority: only an admitted datastore read may
  * turn it into a reference used for authorization.
  *
  * @since   Nov. 20, 2026
  * @version Dec. 20, 2026
  * @author  ASAMI, Tomoharu
  */
private[cncf] object EntityOwnerReference {
  val field = "cncf_owner_reference_v1"
  val declaredType = "CNCF_ENTITY_OWNER_REFERENCE_V1_TEXT"
  private[cncf] case object DdlType
  private[cncf] case object Invalid
  private final case class MappedRead(value: V1 | Invalid.type)
  def isField(name: String): Boolean =
    name != null && name.filter(_.isLetterOrDigit).equalsIgnoreCase("cncfownerreferencev1")

  final case class V1(
    entityId: String,
    provider: AuthenticationProviderIdentity,
    principalId: String
  ) {
    def encode: String = Json.obj(
      "version" -> Json.fromInt(1),
      "entityId" -> Json.fromString(entityId),
      "binding" -> Json.fromString(provider.bindingName),
      "provider" -> Json.fromString(provider.providerName),
      "component" -> Json.fromString(provider.componentName),
      "subjectKind" -> Json.fromString("User"),
      "principalId" -> Json.fromString(principalId)
    ).noSpaces
  }

  def selected(collection: DataStore.CollectionId, configured: Set[String]): Boolean = collection match {
    case DataStore.CollectionId.EntityStore(id) =>
      configured.contains(id.print) || configured.contains(s"entity:${id.major}.${id.minor}.${id.name}")
    case _ => false
  }

  def selectedPhysicalTable(name: String, configured: Set[String]): Boolean =
    configured.exists { value =>
      val parsed = if (value.startsWith("entity:")) {
        value.stripPrefix("entity:").split("\\.", -1).toVector match {
          case Vector(major, minor, collection) =>
            scala.util.Try(EntityCollectionId(major, minor, collection)).toOption
          case _ => None
        }
      } else EntityCollectionId.parse(value).toOption
      parsed.exists(_.name == name)
    }

  def enabled(collection: EntityCollectionId)(using ctx: ExecutionContext): Boolean =
    ctx.dataStoreSpace.dataStore(DataStore.CollectionId.EntityStore(collection)).toOption.exists {
      case sql: SqlDataStore => sql.exactOwnerCollection(DataStore.CollectionId.EntityStore(collection))
      case _ => false
    }

  def withoutField(record: Record): Record =
    Record(record.fields.filterNot(f => isField(f.key)))

  private def marker(record: Record): Option[Any] =
    record.fields.find(f => isField(f.key)).map(_.value.single)

  /** Keep the provider's disposition outside the application mapping and its hooks. */
  def retainMappedRead(logical: Record, physical: Record): Record = {
    val admitted: Option[V1 | Invalid.type] = marker(physical).map {
      case value: V1 => value
      case _ => Invalid
    }
    val clean = withoutField(logical)
    admitted.fold(clean)(value => clean ++ Record.dataAuto(field -> MappedRead(value)))
  }

  def isMappedRead(record: Record): Boolean =
    marker(record).exists(_.isInstanceOf[MappedRead])

  def mappedReadConsistent(source: Record, id: EntityId): Boolean =
    marker(source) match {
      case Some(MappedRead(value)) =>
        val admitted = Record.dataAuto(field -> value)
        consistent(admitted, projected(Record.empty, admitted, id), id)
      case _ => false
    }

  def mappedAuthorizationRecord(base: Record, source: Record, id: EntityId): Record = {
    val value = marker(source).map {
      case MappedRead(admitted) => admitted
      case admitted: V1 => admitted
      case _ => Invalid
    }
    val owner = value.fold(Record.empty)(x => Record.dataAuto(field -> x))
    val attributes = SimpleEntityStorageShapePolicy.securityAttributesFromRecord(source).toVector.flatMap { security =>
      Vector[(String, Any)](
        "group_id" -> security.groupId.id.value,
        "privilege_id" -> security.privilegeId.id.value,
        "permission" -> SimpleEntityStorageShapePolicy.permissionJson(security.rights))
    }
    val scalar = explicitOwner(source).toVector.map("owner_id" -> _)
    projected(SimpleEntityStorageShapePolicy.withoutSecurityFields(base), owner, id) ++
      Record.dataAuto((attributes ++ scalar)*)
  }

  def consistent(source: Record, roundtrip: => Record, id: EntityId): Boolean =
    marker(source) match {
      case Some(value: V1) => value.entityId == id.print && marker(roundtrip).contains(value)
      case Some(Invalid) => marker(roundtrip).contains(Invalid)
      case Some(_) => false
      case None => true
    }

  def projected(base: Record, source: Record, id: EntityId): Record = {
    val clean = withoutField(base)
    val admitted = marker(source).map {
      case ref: V1 if ref.entityId == id.print => ref
      case _ => Invalid
    }
    admitted.map { value =>
      val withId = if (clean.getAny("id").isDefined) clean else clean ++ Record.dataAuto("id" -> id.print)
      withId ++ Record.dataAuto(field -> value)
    }.getOrElse(clean)
  }

  def explicitOwner(record: Record): Option[String] =
    SimpleEntityStorageShapePolicy.stringValue(record, "ownerId").orElse {
      Vector("securityAttributes", "security_attributes").iterator.flatMap(record.getAny).flatMap {
        case nested: Record => SimpleEntityStorageShapePolicy.stringValue(nested, "ownerId")
        case attributes: org.simplemodeling.model.value.SecurityAttributes => Some(attributes.ownerId.id.value)
        case _ => None
      }.toVector.headOption
    }

  def normalizedLegacyAllowed(record: Record)(using ctx: ExecutionContext): Boolean =
    record.getAny("id").flatMap {
      case id: EntityId => Some(id)
      case value: String => EntityId.parse(value).toOption
      case _ => None
    }.exists(id => !enabled(id.collection))

  def matchesRecord(record: Record, legacyOwner: Option[String], normalizedLegacy: Boolean = false)(using ctx: ExecutionContext): Boolean = {
    val subject = SecuritySubject.current
    marker(record) match {
      case Some(reference: V1) =>
        record.getAny("id").exists {
          case id: EntityId => id.print == reference.entityId
          case id: String => id == reference.entityId
          case _ => false
        } && matches(reference)
      case Some(_) => false
      case None => explicitOwner(record).orElse(legacyOwner).exists { owner =>
        val ambiguous = owner.toLowerCase(java.util.Locale.ROOT).matches("id[_-][0-9].*")
        !ambiguous && (owner == subject.subjectId ||
          (normalizedLegacy && SecuritySubject.normalize(owner) == SecuritySubject.normalize(subject.subjectId)))
      }
    }
  }

  def current(id: EntityId)(using ctx: ExecutionContext): Option[V1] =
    if (ctx.security.subjectKind != SubjectKind.User) None
    else ctx.security.authenticatedProvider.filter(_valid_provider).flatMap { provider =>
      val principal = ctx.security.principal.id.value
      if (_valid(principal) && _valid(id.print)) Some(V1(id.print, provider, principal)) else None
    }

  def decode(text: String, actualId: String): Option[V1] =
    parse(text).toOption.flatMap { json =>
      val expected = Set("version", "entityId", "binding", "provider", "component", "subjectKind", "principalId")
      json.asObject.filter(_.keys.toSet == expected).flatMap { _ =>
        val c = json.hcursor
        for {
          version <- c.get[Int]("version").toOption.filter(_ == 1)
          entity <- c.get[String]("entityId").toOption.filter(x => _valid(x) && x == actualId)
          binding <- c.get[String]("binding").toOption.filter(_valid)
          provider <- c.get[String]("provider").toOption.filter(_valid)
          component <- c.get[String]("component").toOption.filter(_valid)
          kind <- c.get[String]("subjectKind").toOption.filter(_ == "User")
          principal <- c.get[String]("principalId").toOption.filter(_valid)
        } yield V1(entity, AuthenticationProviderIdentity(binding, provider, component), principal)
      }.filter(_.encode == text)
    }

  def matches(reference: V1)(using ctx: ExecutionContext): Boolean =
    ctx.security.subjectKind == SubjectKind.User &&
      ctx.security.authenticatedProvider.contains(reference.provider) &&
      ctx.security.principal.id.value == reference.principalId

  private def _valid(value: String): Boolean = value != null && value.nonEmpty
  private def _valid_provider(value: AuthenticationProviderIdentity): Boolean =
    _valid(value.bindingName) && _valid(value.providerName) && _valid(value.componentName)
}
