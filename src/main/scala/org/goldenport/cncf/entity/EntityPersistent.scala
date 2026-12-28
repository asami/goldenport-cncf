package org.goldenport.cncf.entity

import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.Consequence
import org.goldenport.id.Identified
import org.goldenport.id.Identifiable
import org.goldenport.record.Record
import org.goldenport.record.RecordEncoder
import org.goldenport.record.RecordCodex
import org.goldenport.record.RecordPresentable
import org.goldenport.observation.Descriptor
import org.simplemodeling.model.datatype.EntityId
import org.simplemodeling.model.datatype.EntityCollectionId
import org.simplemodeling.model.value.SecurityAttributes

/*
 * @since   Feb. 22, 2026
 *  version Feb. 27, 2026
 *  version Mar. 24, 2026
 *  version Apr. 26, 2026
 *  version Jul. 30, 2026
 *  version Sep.  1, 2026
 * @version Oct. 18, 2026
 * @author  ASAMI, Tomoharu
 */
trait EntityPersistent[E] extends RecordCodex[E]
    with Identified[E, EntityId] {
  def storeRowMapping: Option[EntityStoreRowMapping] = None

  def toLogicalStoreRecord(e: E): Consequence[Record] = {
    Consequence.success(toRecord(e))
  }

  def admitLogicalStoreRecord(r: Record): Consequence[Record] = {
    Consequence.success(r)
  }

  def decodeAdmittedLogicalStoreRecord(r: Record): Consequence[E] = {
    fromRecord(r)
  }

  def toStoreRecordC(collection: EntityCollectionId, e: E): Consequence[Record] = {
    EntityStorePersistenceStage._encode(collection, storeRowMapping, toLogicalStoreRecord(e))
  }

  def admitStoreRecordC(collection: EntityCollectionId, r: Record): Consequence[Record] = {
    EntityStorePersistenceStage._admit(collection, storeRowMapping, r)(admitLogicalStoreRecord)
  }

  def decodeAdmittedStoreRecordC(collection: EntityCollectionId, r: Record): Consequence[E] = {
    EntityStorePersistenceStage._decode_admitted(collection, storeRowMapping, r)(decodeAdmittedLogicalStoreRecord)
  }

  def fromStoreRecordC(collection: EntityCollectionId, r: Record): Consequence[E] = {
    admitStoreRecordC(collection, r).flatMap(decodeAdmittedStoreRecordC(collection, _))
  }

  def toStoreRecord(e: E): Record =
    toRecord(e)

  private[cncf] def admitStoreRecord(r: Record): Consequence[Record] =
    Consequence.success(r)

  private[cncf] def decodeAdmittedStoreRecord(r: Record): Consequence[E] =
    fromStoreRecord(r)

  def fromStoreRecord(r: Record): Consequence[E] =
    fromRecord(r)

  def storeFieldName(logicalName: String): String =
    logicalName

  def toViewRecord(e: E, view: String, fields: Vector[String]): Record = {
    val fallback = toRecord(e)
    if (fields.isEmpty)
      fallback
    else
      e match {
        case displayable: EntityDisplayable => displayable.toDisplayRecord(view, fields)
        case _ => EntityPersistent.filterViewRecord(fallback, fields)
      }
  }

  def securityAttributes(e: E): Option[SecurityAttributes] =
    SimpleEntityStorageShapePolicy.securityAttributesFromRecord(toStoreRecord(e))

  def authorizationRecord(e: E): Record = {
    val base = toRecord(e)
    authorizationRecord(e, base)
  }

  def authorizationRecord(e: E, base: Record): Record =
    securityAttributes(e) match {
      case Some(attributes) =>
        val stored = toStoreRecord(e)
        val decodedOwner = SimpleEntityStorageShapePolicy.securityAttributesFromRecord(stored)
          .map(_.ownerId.id.value)
        val typedOwner = attributes.ownerId.id.value
        // Only an owner distinct from the default decoder can establish an
        // independent typed owner; the decoder may infer one from audit data.
        val owner = if (!decodedOwner.contains(typedOwner)) Some(typedOwner)
          else EntityOwnerReference.explicitOwner(base).orElse(EntityOwnerReference.explicitOwner(stored))
        val security = Vector[(String, Any)](
          "group_id" -> attributes.groupId.id.value,
          "privilege_id" -> attributes.privilegeId.id.value,
          "permission" -> SimpleEntityStorageShapePolicy.permissionJson(attributes.rights)
        ) ++ owner.toVector.map("owner_id" -> _)
        EntityOwnerReference.projected(EntityPersistent.withoutSecurityAttributes(base), stored, id(e)) ++ Record.dataAuto(security*)
      case None =>
        EntityOwnerReference.projected(base, toStoreRecord(e), id(e))
    }
}

object EntityPersistent {
  private[cncf] def _mapped_owner_enabled[E](persistent: EntityPersistent[E], collection: EntityCollectionId)
      (using ExecutionContext): Boolean =
    persistent.storeRowMapping.nonEmpty && EntityOwnerReference.enabled(collection)

  private[cncf] def _authorization_record_from_provider[E](
    persistent: EntityPersistent[E], entity: E, row: Record
  )(using ExecutionContext): Record = {
    val id = persistent.id(entity)
    if (_mapped_owner_enabled(persistent, id.collection)) {
      val base = persistent.authorizationRecord(entity, EntityOwnerReference.withoutField(row))
      EntityOwnerReference.mappedAuthorizationRecord(base, row, id)
    } else persistent.authorizationRecord(entity, row)
  }

  private[cncf] def _validate_provider_mapping[E](persistent: EntityPersistent[E], collection: EntityCollectionId)
      (using ctx: ExecutionContext): Consequence[Unit] =
    EntityStorePersistenceStage._validate_provider(collection, persistent.storeRowMapping)

  private[cncf] def _admit_provider_record[E](persistent: EntityPersistent[E], collection: EntityCollectionId,
    record: Record)(using ctx: ExecutionContext): Consequence[Record] =
    _validate_provider_mapping(persistent, collection)
      .flatMap(_ => EntityStorePersistenceStage._provider_row(collection, persistent.storeRowMapping, record))
      .flatMap { row =>
        if (_mapped_owner_enabled(persistent, collection))
          _admit_store_record(persistent, collection, EntityOwnerReference.withoutField(row))
            .map(EntityOwnerReference.retainMappedRead(_, row))
        else _admit_store_record(persistent, collection, row)
      }

  private[cncf] def _decode_provider_record[E](persistent: EntityPersistent[E], collection: EntityCollectionId,
    record: Record)(using ctx: ExecutionContext): Consequence[E] =
    if (_mapped_owner_enabled(persistent, collection))
      _admit_provider_record(persistent, collection, record)
        .flatMap(_decode_admitted_store_record(persistent, collection, _))
    else _validate_provider_mapping(persistent, collection)
      .flatMap(_ => EntityStorePersistenceStage._provider_row(collection, persistent.storeRowMapping, record))
      .flatMap(_decode_store_record(persistent, collection, _))

  private[cncf] def _to_provider_record[E](persistent: EntityPersistent[E], collection: EntityCollectionId,
    entity: E)(using ctx: ExecutionContext): Consequence[Record] =
    _validate_provider_mapping(persistent, collection)
      .flatMap(_ => _to_store_record(persistent, collection, entity))

  private[cncf] def _to_store_record[E](persistent: EntityPersistent[E], collection: EntityCollectionId,
    entity: E): Consequence[Record] = persistent.storeRowMapping match {
    case None => Consequence(persistent.toStoreRecord(entity))
    case _ => persistent.toStoreRecordC(collection, entity)
  }

  private[cncf] def _validate_store_mapping[E](persistent: EntityPersistent[E], collection: EntityCollectionId): Consequence[Unit] =
    persistent.storeRowMapping match {
      case None => Consequence.unit
      case mapping => EntityStorePersistenceStage._validate(collection, mapping)
    }

  private[cncf] def _admit_store_record[E](persistent: EntityPersistent[E], collection: EntityCollectionId,
    record: Record): Consequence[Record] = persistent.storeRowMapping match {
    case None => persistent.admitStoreRecord(record)
    case _ => persistent.admitStoreRecordC(collection, record)
  }

  private[cncf] def _decode_store_record[E](
    persistent: EntityPersistent[E],
    collectionid: EntityCollectionId,
    record: Record
  ): Consequence[E] =
    (persistent.storeRowMapping match {
      case None => persistent.fromStoreRecord(record)
      case _ => persistent.fromStoreRecordC(collectionid, record)
    }).flatMap { entity =>
        val actual = persistent.id(entity).collection
        if (actual != collectionid)
          _collection_mismatch(actual, collectionid)
        else if (!EntityOwnerReference.consistent(record, persistent.toStoreRecord(entity), persistent.id(entity)))
          Consequence.configurationInvalid("Entity codec did not preserve the admitted owner reference")
        else Consequence.success(entity)
      }

  private[cncf] def _decode_admitted_store_record[E](
    persistent: EntityPersistent[E],
    collectionid: EntityCollectionId,
    record: Record
  ): Consequence[E] = {
    val managed = persistent.storeRowMapping.nonEmpty && EntityOwnerReference.isMappedRead(record)
    (persistent.storeRowMapping match {
      case None => persistent.decodeAdmittedStoreRecord(record)
      case _ if managed =>
        persistent.decodeAdmittedStoreRecordC(collectionid, EntityOwnerReference.withoutField(record))
      case _ => persistent.decodeAdmittedStoreRecordC(collectionid, record)
    }).flatMap { entity =>
        val actual = persistent.id(entity).collection
        if (actual != collectionid)
          _collection_mismatch(actual, collectionid)
        else if (!(if (managed) EntityOwnerReference.mappedReadConsistent(record, persistent.id(entity))
            else EntityOwnerReference.consistent(record, persistent.toStoreRecord(entity), persistent.id(entity))))
          Consequence.configurationInvalid("Entity codec did not preserve the admitted owner reference")
        else Consequence.success(entity)
      }
  }

  private[cncf] def _require_exact_collection[E](
    entity: E,
    id: EntityId,
    expected: EntityCollectionId
  ): Consequence[E] =
    if (id.collection == expected)
      Consequence.success(entity)
    else
      Consequence.stateInvalid(
        "Entity codec requires regeneration for exact collection identity",
        Vector(
          Descriptor.Facet.Policy("entity.persistence.collection"),
          Descriptor.Facet.Reason(
            "entity-persistence-exact-collection-required"
          ),
          Descriptor.Facet.Expected(expected.print),
          Descriptor.Facet.Actual(id.collection.print)
        )
      )

  private[cncf] def _collection_mismatch[E](
    actual: EntityCollectionId,
    expected: EntityCollectionId
  ): Consequence[E] =
    Consequence.stateInvalid(
      "Entity codec collection does not match the requested collection",
      Vector(
        Descriptor.Facet.Policy("entity.persistence.collection"),
        Descriptor.Facet.Reason("entity-codec-collection-mismatch"),
        Descriptor.Facet.Expected(expected.print),
        Descriptor.Facet.Actual(actual.print)
      )
    )

  def withoutSecurityAttributes(record: Record): Record =
    SimpleEntityStorageShapePolicy.withoutSecurityFields(record)

  def derived[E <: EntityPersistable](
    from: Record => Consequence[E]
  ): EntityPersistent[E] = new EntityPersistent[E] {
    def id(e: E) = e.id
    def toRecord(e: E) = e.toRecord()
    def fromRecord(r: Record) = from(r)
  }

  def filterViewRecord(
    record: Record,
    fields: Vector[String]
  ): Record = {
    val source = record.asMap
    val rows = fields.flatMap { field =>
      source.find { case (key, _) => _normalized_field_name(key) == _normalized_field_name(field) }
        .map { case (_, value) => field -> value }
    }
    Record.dataAuto(rows*)
  }

  private def _normalized_field_name(name: String): String =
    name.filter(_.isLetterOrDigit).toLowerCase(java.util.Locale.ROOT)
}

trait EntityPersistentCreate[E] extends RecordEncoder[E]
    with Identifiable[E, EntityId] {
  def collection(e: E): EntityCollectionId

  def storeRowMapping: Option[EntityStoreRowMapping] = None

  def toLogicalStoreRecord(e: E): Consequence[Record] = {
    Consequence.success(toRecord(e))
  }

  def toStoreRecordC(collection: EntityCollectionId, e: E): Consequence[Record] = {
    EntityStorePersistenceStage._encode(collection, storeRowMapping, toLogicalStoreRecord(e))
  }

  def toStoreRecord(e: E): Record =
    toRecord(e)

  def storeFieldName(logicalName: String): String =
    logicalName
}

object EntityPersistentCreate {
  private[cncf] def _to_provider_record[E](persistent: EntityPersistentCreate[E], collection: EntityCollectionId,
    entity: E)(using ctx: ExecutionContext): Consequence[Record] =
    EntityStorePersistenceStage._validate_provider(collection, persistent.storeRowMapping)
      .flatMap(_ => _to_store_record(persistent, collection, entity))

  private[cncf] def _to_store_record[E](persistent: EntityPersistentCreate[E], collection: EntityCollectionId,
    entity: E): Consequence[Record] = persistent.storeRowMapping match {
    case None => Consequence(persistent.toStoreRecord(entity))
    case _ => persistent.toStoreRecordC(collection, entity)
  }

  def derived[E <: EntityPersistableCreate](
      collectionId: EntityCollectionId
  ): EntityPersistentCreate[E] = new EntityPersistentCreate[E] {
    def id(e: E): Option[EntityId] = e.id
    def toRecord(e: E) = e.toRecord()
    def collection(e: E): EntityCollectionId = collectionId
  }

  def fromPersistent[E](
      persistent: EntityPersistent[E]
  ): EntityPersistentCreate[E] =
    new EntityPersistentCreate[E] {
      def id(entity: E): Option[EntityId] =
        Some(persistent.id(entity))
      def collection(entity: E): EntityCollectionId =
        persistent.id(entity).collection
      def toRecord(entity: E): Record =
        persistent.toRecord(entity)
      override def storeRowMapping: Option[EntityStoreRowMapping] = {
        persistent.storeRowMapping
      }
      override def toLogicalStoreRecord(e: E): Consequence[Record] = {
        persistent.toLogicalStoreRecord(e)
      }
      override def toStoreRecord(entity: E): Record =
        persistent.toStoreRecord(entity)
  }
}

trait EntityPersistentQuery[E] extends RecordCodex[E] {
  def collection(e: E): EntityCollectionId

  def toStoreRecord(e: E): Record =
    toRecord(e)

  def fromStoreRecord(r: Record): Consequence[E] =
    fromRecord(r)

  def storeFieldName(logicalName: String): String =
    logicalName
}

object EntityPersistentQuery {
  def derived[E <: EntityPersistableQuery](
    from: Record => Consequence[E],
      collectionId: EntityCollectionId
  ): EntityPersistentQuery[E] = new EntityPersistentQuery[E] {
    def toRecord(e: E) = e.toRecord()
    def fromRecord(r: Record) = from(r)
    def collection(e: E): EntityCollectionId = collectionId
  }
}

trait EntityPersistable extends RecordPresentable {
  def id: EntityId
}

trait EntityDisplayable extends RecordPresentable {
  def toDisplayRecord(view: String, fields: Vector[String]): Record
}

trait EntityPersistableCreate extends RecordPresentable {
  def id: Option[EntityId]
}
object EntityPersistableCreate {
  // given entityPersistentCreate: EntityPersistentCreate[EntityPersistableCreate] = new EntityPersistentCreate[EntityPersistableCreate] {
  //   def id(e: EntityPersistableCreate): Option[EntityId] = e.id
  //   def collection(e: EntityPersistableCreate): CollectionId = e.collecionId
  //   def toRecord(e: EntityPersistableCreate) = e.toRecord
  // }
}

trait EntityPersistableQuery extends RecordPresentable

trait EntityPersistentUpdate[E] extends RecordCodex[E] {
  def collection(e: E): EntityCollectionId

  def storeRowMapping: Option[EntityStoreRowMapping] = None

  def toLogicalStoreRecord(e: E): Consequence[Record] = {
    Consequence.success(toRecord(e))
  }

  def toStoreChangesRecordC(collection: EntityCollectionId, e: E): Consequence[Record] = {
    EntityStorePersistenceStage._encode_changes(collection, storeRowMapping, toLogicalStoreRecord(e))
  }

  def toStoreRecord(e: E): Record =
    toRecord(e)

  def fromStoreRecord(r: Record): Consequence[E] =
    fromRecord(r)

  def storeFieldName(logicalName: String): String =
    logicalName
}

object EntityPersistentUpdate {
  private[cncf] def _to_provider_changes_record[E](persistent: EntityPersistentUpdate[E], collection: EntityCollectionId,
    entity: E)(using ctx: ExecutionContext): Consequence[Record] =
    EntityStorePersistenceStage._validate_provider(collection, persistent.storeRowMapping)
      .flatMap(_ => _to_store_changes_record(persistent, collection, entity))

  private[cncf] def _to_store_changes_record[E](persistent: EntityPersistentUpdate[E], collection: EntityCollectionId,
    entity: E): Consequence[Record] = persistent.storeRowMapping match {
    case None => Consequence(org.simplemodeling.model.directive.Update.toChangesRecord(persistent.toStoreRecord(entity)))
    case _ => persistent.toStoreChangesRecordC(collection, entity)
  }

  def derived[E <: EntityPersistableUpdate](
    from: Record => Consequence[E],
      collectionId: EntityCollectionId
  ): EntityPersistentUpdate[E] = new EntityPersistentUpdate[E] {
    def toRecord(e: E) = e.toRecord()
    def fromRecord(r: Record) = from(r)
    def collection(e: E): EntityCollectionId = collectionId
  }
}

trait EntityPersistableUpdate extends RecordPresentable
