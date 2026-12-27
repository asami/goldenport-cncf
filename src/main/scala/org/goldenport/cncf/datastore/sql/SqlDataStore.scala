package org.goldenport.cncf.datastore.sql

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import scala.util.control.NonFatal
import javax.sql.DataSource
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.record.{Field, Record}
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.component.ComponentEventDomain
import org.goldenport.cncf.event.{EventCursorRecordV1, EventHistoryCorrelation, EventStorePersistenceDeclaration, ManagedEventHistory, EventId, EventLane, EventRecord, EventRecordJsonV2, ComponentMutationEventIndex}
import org.goldenport.cncf.datastore.{
  DataStore,
  ComponentManagedMutation,
  ComponentMutationArguments,
  ComponentMutationIdentity,
  ComponentMutationRequestFacts,
  DataStoreSpace,
  DataStoreObservationTarget,
  EntityObservationDataStore,
  DataStoreConditionalMultiGuardPlan,
  DataStoreMultiGuardAcknowledgement,
  DataStoreMultiGuardReadback,
  DataStoreMultiGuardRecord,
  DataStoreConditionalRoot,
  DataStoreConditionalSuccessor,
  DataStoreConditionalTransitionCheckpoint,
  DataStoreConditionalTransitionFailure,
  DataStoreConditionalTransitionPlan,
  DataStoreConditionalTransitionResult,
  EntityConditionalUpdateDataStore,
  EntityVerifiedMultiGuardDataStore,
  EntityRetainedEventDataStore,
  EntityTransientEventDataStore,
  EntityConditionalTransitionSupport,
  EntityCreateCheckpoint,
  EntityCreateDataStore,
  EntityCreatePlan,
  EntityCreateResult,
  EntityCreateSupport,
  EntityCompareAndSetMutationPlan,
  EntityCompareAndDeletePlan,
  EntityCompareAndDeleteResult,
  EntityDeleteRootMutation,
  EntityDirectMutationPlan,
  EntityMutationExclusionGuard,
  EntityMutationProviderCapabilities,
  EntityMutationProviderFeature,
  EntityMutationProviderReadback,
  EntityMutationProviderResult,
  EntityMutationReadbackRequirement,
  EntityNativeMutationSupport,
  EntityObservedDeleteSupport,
  EntityVersionedMutationCheckpoint,
  EntityVersionedMutationDataStore,
  EntityVersionedMutationFailure,
  EntityVersionedMutationPlan,
  EntityVersionedMutationResult,
  EntityVersionedRootMutation,
  EntityVersionedMutationSupport,
  EntityVersionedSideEffect,
  OrderDirection,
  Query,
  QueryDirective,
  QueryLimit,
  QueryOrder,
  QueryProjection,
  ResultRange,
  SearchResult,
  SearchableDataStore,
  TotalCountCapability
}
import org.goldenport.cncf.entity.{
  EntityConcurrencyPolicy,
  EntityWritePolicy,
  RevisionPreconditionPolicy,
  SimpleEntityStorageShapePolicy
}
import org.goldenport.cncf.unitofwork.{CommitRecorder, PrepareResult, TransactionContext}
import org.goldenport.cncf.directive.{Query as EntityQuery}
import org.goldenport.observation.Descriptor
import org.simplemodeling.model.datatype.EntityRevision
import org.simplemodeling.model.directive.Update

/*
 * @since   Mar. 12, 2026
 *  version Mar. 19, 2026
 *  version Mar. 31, 2026
 *  version May.  8, 2026
 *  version May. 26, 2026
 *  version Jul. 26, 2026
 *  version Sep. 29, 2026
 *  version Oct. 31, 2026
 * @version Dec. 27, 2026
 * @author  ASAMI, Tomoharu
 */
class SqlDataStore(
  dialect: SqlDialectDriver,
  datasource: DataSource,
  recorder: CommitRecorder = CommitRecorder.noop,
  config: SqlDataStore.Config = SqlDataStore.Config()
) extends DataStore
    with SearchableDataStore
    with EntityVersionedMutationDataStore
    with EntityCreateDataStore
    with EntityConditionalUpdateDataStore
    with ManagedEventHistory.Provider {
  import DataStore.*
  private val _record_codec = new SqlDataStoreRecordCodec(config, dialect eq PostgreSqlDialectDriver)
  private val _event_history_columns = Vector("id", "event_json", EventHistoryCorrelation.namespaceField,
    EventHistoryCorrelation.keyField, EventHistoryCorrelation.nameField, EventHistoryCorrelation.sequenceField)
  @volatile private var _managed_resource: Option[ManagedSqlDataStoreResource] = None
  @volatile private var _managed_borrow_resource: Option[ManagedSqlDataStoreResource] = None
  @volatile private var _managed_borrow_admission: Option[() => Consequence[Unit]] = None
  private var _component_event_infrastructure: CollectionId => Boolean = _ => false

  /**
   * Closes a datasource only when its ownership was explicitly transferred by
   * a factory or infrastructure caller. Constructor-injected datasources stay
   * caller-owned for binary and lifecycle compatibility.
   */
  def closeC(): Consequence[Unit] =
    _managed_resource.fold(Consequence.unit)(_.closeC())

  private[sql] def adoptManagedResource(resource: ManagedSqlDataStoreResource): Unit =
    _managed_resource match {
      case Some(_) => throw new IllegalStateException("SQL datastore datasource ownership is already assigned")
      case None => _managed_resource = Some(resource)
    }

  private[sql] def useManagedResource(
    resource: ManagedSqlDataStoreResource,
    admission: () => Consequence[Unit]
  ): Unit = {
    _managed_borrow_resource = Some(resource)
    _managed_borrow_admission = Some(admission)
  }

  private[cncf] def managedResourceOption: Option[ManagedSqlDataStoreResource] =
    _managed_borrow_resource.orElse(_managed_resource)

  private[cncf] def _probe_connection_c(): Consequence[Unit] =
    _with_connection(_ => Consequence.unit)

  /** Narrow first-install path, reached only through the trusted captured host.
    * Fixed schemas and a real initial cursor share the existing transaction.
    * No exemplar Record/Event, arbitrary schema or observation-time DDL.
    */
  private[cncf] def _initialize_event_storage_c(
    declaration: EventStorePersistenceDeclaration
  )(using ExecutionContext): Consequence[EventCursorRecordV1] =
    if (declaration == null || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("EventStore installation requires captured authority and borrowed managed SQLite")
    else _with_conditional_transition { connection =>
      val schemas = _event_storage_schemas(declaration)
      for {
        _ <- _managed_borrow_admission.get.apply()
        // Complete validation precedes every CREATE/INSERT, including tables
        // that happen to exist from an earlier empty schema installation.
        _ <- schemas.foldLeft(Consequence.unit) { case (previous, (collection, columns)) =>
          previous.flatMap(_ => _validate_event_storage_schema(connection, collection, columns))
            .flatMap(_ => _require_empty_event_storage(connection, collection))
        }
        _ <- schemas.foldLeft(Consequence.unit) { case (previous, (collection, columns)) =>
          previous.flatMap(_ => _managed_borrow_admission.get.apply()).flatMap(_ => _table_exists(connection, collection).flatMap {
            case true => Consequence.unit
            case false => _create_table(connection, collection, columns)
          })
        }
        _ <- _managed_borrow_admission.get.apply()
        _ <- _insert(connection, declaration.cursorCollection, declaration.cursorEntryId,
          _record_columns(EventCursorRecordV1.initial.toRecord))
        physical <- _select(connection, declaration.cursorCollection, declaration.cursorEntryId)
        cursor <- physical match {
          case Some(record) if record.fields.count(_.key == "id") == 1 &&
              record.getString("id").contains(declaration.cursorEntryId.print) =>
            EventCursorRecordV1.decodeC(Record(record.fields.filterNot(_.key == "id")))
          case _ => Consequence.stateConflict("EventStore initial cursor readback differs from its declared identity")
        }
        _ <- if (cursor.revision == 1L && cursor.lastSequence == 0L) Consequence.unit
          else Consequence.stateConflict("EventStore initial cursor readback differs from the initial state")
        _ <- _managed_borrow_admission.get.apply()
      } yield cursor
    }

  private def _event_storage_schemas(declaration: EventStorePersistenceDeclaration):
      Vector[(CollectionId, Vector[(String, Any)])] =
    _event_storage_schemas(declaration.cursorCollection, declaration.eventCollection, declaration.deliveryIndexCollection)

  private def _event_storage_schemas(cursor: CollectionId, event: CollectionId, index: CollectionId):
      Vector[(CollectionId, Vector[(String, Any)])] = Vector(
    cursor -> Vector("cursor_schema" -> "", "revision" -> 0L, "last_sequence" -> ""),
    event -> Vector("event_json" -> "", EventHistoryCorrelation.namespaceField -> "",
      EventHistoryCorrelation.keyField -> "", EventHistoryCorrelation.nameField -> "",
      EventHistoryCorrelation.sequenceField -> 0L),
    index -> Vector("index_schema" -> "", "lookup_key" -> "",
      "event_reference" -> "", "sequence" -> "", "event_body_digest" -> ""))

  private val _component_domain_metadata_id = DataStore.StringEntryId("__cncf_domain_metadata_v1")
  private val _component_domain_cursor_id = DataStore.StringEntryId("global")
  private val _legacy_migration_fence_id = DataStore.StringEntryId("__cncf_legacy_migration_fence_v1")
  private val _legacy_migration_activation_id = DataStore.StringEntryId("__cncf_legacy_migration_activation_v1")

  /** Host-only fence installation. The marker is deliberately permanent until a
    * future cutover/rollback operation can prove that reopening is safe. Host
    * attestation is not a substitute for the transaction-time check below.
    */
  private[cncf] def fenceLegacyEventWritersC(
    declaration: EventStorePersistenceDeclaration,
    inventory: org.goldenport.cncf.event.ComponentEventStreamMigration.HostInventory
  )(using ExecutionContext): Consequence[Unit] = {
    val migration = org.goldenport.cncf.event.ComponentEventStreamMigration
    if (declaration == null || inventory == null || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty ||
        declaration.cursorEntryId == _legacy_migration_fence_id)
      Consequence.configurationInvalid("Legacy writer fence requires the captured managed SQLite host")
    else for {
      _ <- migration.validateHostInventoryC(inventory, inventory.legacyEpoch)
      _ <- if (inventory.writers.map(_.id).toSet == declaration.workflowGrants.map(_.componentId.name).toSet)
        Consequence.unit else Consequence.configurationInvalid("Legacy writer coverage differs from the captured host declaration")
      _ <- _with_conditional_transition { connection => for {
        _ <- _managed_borrow_admission.get.apply()
        storage <- Consequence {
          val statement = connection.createStatement()
          try {
            val rows = statement.executeQuery("PRAGMA database_list")
            try {
              var main: Option[String] = None
              while (rows.next()) if (rows.getString("name") == "main") main = Option(rows.getString("file"))
              main.filter(_.nonEmpty).map(path => new java.io.File(path).getCanonicalPath)
            } finally rows.close()
          } finally statement.close()
        }
        _ <- if (storage.contains(inventory.storageId)) Consequence.unit
          else Consequence.configurationInvalid("Legacy inventory storage identity differs from the managed SQLite database")
        _ <- _validate_event_storage_schema(connection, declaration.cursorCollection,
          Vector("cursor_schema" -> "", "revision" -> 0L, "last_sequence" -> ""))
        cursor <- _select(connection, declaration.cursorCollection, declaration.cursorEntryId)
        _ <- cursor match {
          case Some(row) => EventCursorRecordV1.decodeC(Record(row.fields.filterNot(_.key == "id"))).map(_ => ())
          case None => Consequence.stateConflict("Legacy cursor is missing")
        }
        existing <- _select(connection, declaration.cursorCollection, _legacy_migration_fence_id)
        _ <- if (existing.isEmpty) Consequence.unit else Consequence.stateConflict("Legacy migration fence already exists")
        _ <- _insert(connection, declaration.cursorCollection, _legacy_migration_fence_id,
          Vector("cursor_schema" -> "cncf.legacy-migration-fence.v1", "revision" -> 1L,
            "last_sequence" -> inventory.inventoryId))
        // SQLite enforces this even for an older process that does not know
        // about the application-level marker. DDL and marker commit together.
        _ <- Consequence {
          val collections = Vector(declaration.cursorCollection, declaration.eventCollection,
            declaration.deliveryIndexCollection)
          val tables = collections.map(_table_name)
          require(tables.map(_.toLowerCase(java.util.Locale.ROOT)).distinct.size == tables.size,
            "Legacy event tables must have distinct physical names")
          val statement = connection.createStatement()
          try collections.foreach { collection =>
            val table = _table_name(collection)
            Vector("INSERT", "UPDATE", "DELETE").foreach { operation =>
              val trigger = dialect.quoteIdentifier("__cncf_migration_fence_" + table + "_" + operation.toLowerCase(java.util.Locale.ROOT))
              val target = dialect.quoteIdentifier(table)
              statement.execute(s"CREATE TRIGGER $trigger BEFORE $operation ON $target BEGIN SELECT RAISE(ABORT, 'legacy event stream fenced'); END")
            }
          } finally statement.close()
        }
        _ <- _managed_borrow_admission.get.apply()
      } yield () }
    } yield ()
  }

  /** Internal migration primitive. The caller must have admitted every target
    * domain and established that they share this borrowed physical resource.
    * A failed transaction leaves both target tables and activation unchanged.
    */
  private[cncf] def copyFencedLegacyEventsC(
    declaration: EventStorePersistenceDeclaration,
    inventory: org.goldenport.cncf.event.ComponentEventStreamMigration.HostInventory,
    domains: Vector[ComponentEventDomain],
    roots: Map[org.goldenport.cncf.event.EventId, org.goldenport.cncf.event.ComponentEventStreamMigration.RootAttribution]
  )(using ExecutionContext): Consequence[Vector[org.goldenport.cncf.event.ComponentEventStreamMigration.Partition]] = {
    val migration = org.goldenport.cncf.event.ComponentEventStreamMigration
    if (declaration == null || inventory == null || domains == null || domains.isEmpty || domains.contains(null) ||
        roots == null || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Migration requires admitted domains and borrowed managed SQLite")
    else {
      val collections = Vector(declaration.cursorCollection, declaration.eventCollection, declaration.deliveryIndexCollection) ++
        domains.flatMap(domain => _component_domain_schemas(domain).map(_._1))
      val physical = collections.map(collection => _table_name(collection).toLowerCase(java.util.Locale.ROOT))
      if (physical.distinct.size != physical.size ||
          domains.map(_.owner.componentId).distinct.size != domains.size)
        Consequence.configurationInvalid("Legacy and target domains require distinct physical storage and owners")
      else _with_conditional_transition { connection => for {
        _ <- _managed_borrow_admission.get.apply()
        _ <- migration.validateHostInventoryC(inventory, inventory.legacyEpoch)
        _ <- if (inventory.writers.map(_.id).toSet == declaration.workflowGrants.map(_.componentId.name).toSet)
          Consequence.unit else Consequence.configurationInvalid("Legacy writer coverage differs from the captured host declaration")
        identity <- Consequence {
          val statement = connection.createStatement()
          try {
            val rows = statement.executeQuery("PRAGMA database_list")
            try {
              var main: Option[String] = None
              while (rows.next()) if (rows.getString("name") == "main") main = Option(rows.getString("file"))
              main.filter(_.nonEmpty).map(path => new java.io.File(path).getCanonicalPath)
            } finally rows.close()
          } finally statement.close()
        }
        _ <- if (identity.contains(inventory.storageId)) Consequence.unit
          else Consequence.configurationInvalid("Legacy inventory storage identity differs from the managed SQLite database")
        fence <- _select(connection, declaration.cursorCollection, _legacy_migration_fence_id)
        _ <- fence match {
          case Some(row) if row.getString("cursor_schema").contains("cncf.legacy-migration-fence.v1") &&
              row.getString("last_sequence").contains(inventory.inventoryId) => Consequence.unit
          case _ => Consequence.stateConflict("Matching durable legacy fence is missing")
        }
        _ <- Consequence {
          val statement = connection.prepareStatement("SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = ?")
          try Vector(declaration.cursorCollection, declaration.eventCollection, declaration.deliveryIndexCollection).foreach { collection =>
            val table = _table_name(collection)
            Vector("INSERT", "UPDATE", "DELETE").foreach { operation =>
              val name = "__cncf_migration_fence_" + table + "_" + operation.toLowerCase(java.util.Locale.ROOT)
              val expected = s"CREATE TRIGGER ${dialect.quoteIdentifier(name)} BEFORE $operation ON ${dialect.quoteIdentifier(table)} BEGIN SELECT RAISE(ABORT, 'legacy event stream fenced'); END"
              statement.setString(1, name)
              val rows = statement.executeQuery()
              try require(rows.next() && rows.getString(1) == expected && !rows.next(), "Legacy fence trigger is missing or differs")
              finally rows.close()
            }
          } finally statement.close()
        }
        active <- _select(connection, declaration.eventCollection, _legacy_migration_activation_id)
        _ <- if (active.isEmpty) Consequence.unit else Consequence.stateConflict("Legacy stream is already migrated")
        cursorRow <- _multi_guard_logical_record(connection, declaration.cursorCollection, declaration.cursorEntryId)
        cursor <- EventCursorRecordV1.decodeC(cursorRow)
        events <- _migration_rows_c(connection, declaration.eventCollection)
        indexes <- _migration_rows_c(connection, declaration.deliveryIndexCollection)
        legacy = migration.Legacy(inventory.legacyEpoch, cursor, events, indexes)
        partitions <- migration.planOwnerHistoryC(legacy, domains, inventory, roots)
        _ <- partitions.zip(domains).foldLeft(Consequence.unit) { case (previous, (partition, domain)) => previous.flatMap { _ => for {
          _ <- _managed_borrow_admission.get.apply()
          _ <- _prepare_pristine_migration_domain_c(connection, domain)
          _ <- partition.eventRows.foldLeft(Consequence.unit) { case (acc, (id, row)) =>
            acc.flatMap(_ => _insert(connection, domain.eventCollection, id, _record_columns(row)))
          }
          _ <- partition.indexRows.foldLeft(Consequence.unit) { case (acc, (id, row)) =>
            acc.flatMap(_ => _insert(connection, domain.deliveryIndexCollection, id, _record_columns(row)))
          }
          _ <- _update(connection, domain.cursorCollection, _component_domain_cursor_id, _record_columns(partition.cursor.toRecord))
          copiedCursor <- _verify_component_domain(connection, domain)
          _ <- if (copiedCursor.revision == partition.cursor.revision && copiedCursor.lastSequence == partition.cursor.lastSequence)
            Consequence.unit else Consequence.stateConflict("Migrated cursor readback differs")
          copiedEvents <- _migration_rows_c(connection, domain.eventCollection)
          copiedIndexes <- _migration_rows_c(connection, domain.deliveryIndexCollection)
          _ <- _require_migration_rows_c(copiedEvents, partition.eventRows)
          _ <- _require_migration_rows_c(copiedIndexes, partition.indexRows)
        } yield () }}
        // SQLite DDL is transactional: no other writer can pass the trigger
        // gap, and rollback restores the original fence on failure.
        _ <- Consequence {
          val table = _table_name(declaration.eventCollection)
          val trigger = dialect.quoteIdentifier("__cncf_migration_fence_" + table + "_insert")
          val statement = connection.createStatement()
          try statement.execute(s"DROP TRIGGER $trigger") finally statement.close()
        }
        _ <- _insert(connection, declaration.eventCollection, _legacy_migration_activation_id,
          Vector("event_json" -> inventory.inventoryId))
        _ <- Consequence {
          val table = _table_name(declaration.eventCollection)
          val trigger = dialect.quoteIdentifier("__cncf_migration_fence_" + table + "_insert")
          val target = dialect.quoteIdentifier(table)
          val statement = connection.createStatement()
          try statement.execute(s"CREATE TRIGGER $trigger BEFORE INSERT ON $target BEGIN SELECT RAISE(ABORT, 'legacy event stream fenced'); END")
          finally statement.close()
        }
        _ <- _managed_borrow_admission.get.apply()
      } yield partitions }
    }
  }

  private def _migration_rows_c(connection: Connection, collection: CollectionId):
      Consequence[Vector[(DataStore.EntryId, Record)]] = for {
    ids <- Consequence {
      val statement = connection.createStatement()
      try {
        val rows = statement.executeQuery(s"SELECT id FROM ${dialect.quoteIdentifier(_table_name(collection))} ORDER BY id")
        try {
          val values = Vector.newBuilder[String]
          while (rows.next()) values += rows.getString(1)
          values.result()
        } finally rows.close()
      } finally statement.close()
    }
    _ <- if (ids.size <= 1024 && !ids.contains(null) && ids.distinct.size == ids.size) Consequence.unit
      else Consequence.stateConflict("Migration inventory is unbounded or has invalid identities")
    rows <- ids.foldLeft(Consequence.success(Vector.empty[(DataStore.EntryId, Record)])) { (previous, value) => for {
      collected <- previous
      id = DataStore.StringEntryId(value)
      row <- _multi_guard_logical_record(connection, collection, id)
    } yield collected :+ ((id: DataStore.EntryId) -> row) }
  } yield rows

  /** Restore the legacy stream only from a fully verified fenced inventory.
    * If activation occurred, every target must still equal its initial copy;
    * its metadata is revoked in the same transaction as legacy reactivation.
    */
  private[cncf] def recoverFencedLegacyEventsC(
    declaration: EventStorePersistenceDeclaration,
    inventory: org.goldenport.cncf.event.ComponentEventStreamMigration.HostInventory,
    domains: Vector[ComponentEventDomain],
    roots: Map[org.goldenport.cncf.event.EventId, org.goldenport.cncf.event.ComponentEventStreamMigration.RootAttribution]
  )(using ExecutionContext): Consequence[Unit] = {
    val migration = org.goldenport.cncf.event.ComponentEventStreamMigration
    if (declaration == null || inventory == null || domains == null || domains.isEmpty || domains.contains(null) ||
        roots == null || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Legacy recovery requires admitted domains and borrowed managed SQLite")
    else _with_conditional_transition { connection => for {
      _ <- _managed_borrow_admission.get.apply()
      _ <- migration.validateHostInventoryC(inventory, inventory.legacyEpoch)
      collections = Vector(declaration.cursorCollection, declaration.eventCollection, declaration.deliveryIndexCollection) ++
        domains.flatMap(domain => _component_domain_schemas(domain).map(_._1))
      names = collections.map(collection => _table_name(collection).toLowerCase(java.util.Locale.ROOT))
      _ <- if (names.distinct.size == names.size && domains.map(_.owner.componentId).distinct.size == domains.size)
        Consequence.unit else Consequence.configurationInvalid("Recovery requires distinct physical domains and owners")
      _ <- if (inventory.writers.map(_.id).toSet == declaration.workflowGrants.map(_.componentId.name).toSet)
        Consequence.unit else Consequence.configurationInvalid("Legacy writer coverage differs from host declaration")
      path <- Consequence {
        val statement = connection.createStatement()
        try {
          val rows = statement.executeQuery("PRAGMA database_list")
          try {
            var value: Option[String] = None
            while (rows.next()) if (rows.getString("name") == "main") value = Option(rows.getString("file"))
            value.filter(_.nonEmpty).map(x => new java.io.File(x).getCanonicalPath)
          } finally rows.close()
        } finally statement.close()
      }
      _ <- if (path.contains(inventory.storageId)) Consequence.unit
        else Consequence.configurationInvalid("Legacy recovery database identity differs")
      fence <- _select(connection, declaration.cursorCollection, _legacy_migration_fence_id)
      _ <- fence match {
        case Some(row) if row.getString("cursor_schema").contains("cncf.legacy-migration-fence.v1") &&
            row.getString("last_sequence").contains(inventory.inventoryId) => Consequence.unit
        case _ => Consequence.stateConflict("Matching legacy fence is missing")
      }
      _ <- Consequence {
        val statement = connection.prepareStatement("SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = ?")
        try Vector(declaration.cursorCollection, declaration.eventCollection, declaration.deliveryIndexCollection).foreach { collection =>
          val table = _table_name(collection)
          Vector("INSERT", "UPDATE", "DELETE").foreach { operation =>
            val name = "__cncf_migration_fence_" + table + "_" + operation.toLowerCase(java.util.Locale.ROOT)
            val expected = s"CREATE TRIGGER ${dialect.quoteIdentifier(name)} BEFORE $operation ON ${dialect.quoteIdentifier(table)} BEGIN SELECT RAISE(ABORT, 'legacy event stream fenced'); END"
            statement.setString(1, name)
            val rows = statement.executeQuery()
            try require(rows.next() && rows.getString(1) == expected && !rows.next(), "Legacy fence trigger differs")
            finally rows.close()
          }
        } finally statement.close()
      }
      marker <- _select(connection, declaration.eventCollection, _legacy_migration_activation_id)
      _ <- marker match {
        case None => Consequence.unit
        case Some(row) if row.getString("event_json").contains(inventory.inventoryId) => Consequence.unit
        case _ => Consequence.stateConflict("Legacy activation belongs to a different migration")
      }
      cursorRow <- _multi_guard_logical_record(connection, declaration.cursorCollection, declaration.cursorEntryId)
      cursor <- EventCursorRecordV1.decodeC(cursorRow)
      events <- _migration_rows_c(connection, declaration.eventCollection)
      indexes <- _migration_rows_c(connection, declaration.deliveryIndexCollection)
      original = events.filterNot(_._1.print == _legacy_migration_activation_id.print)
      partitions <- migration.planOwnerHistoryC(migration.Legacy(inventory.legacyEpoch, cursor, original, indexes),
        domains, inventory, roots)
      _ <- partitions.zip(domains).foldLeft(Consequence.unit) { case (previous, (partition, domain)) => previous.flatMap { _ =>
        marker match {
          case None => for {
            _ <- _prepare_pristine_migration_domain_c(connection, domain)
            _ <- _update(connection, domain.receiptCollection, _component_domain_metadata_id,
              Vector("epoch" -> ("revoked:" + domain.epoch),
                "receipt_json" -> _legacy_reversion_binding(domain, declaration)))
          } yield ()
          case Some(_) => for {
            current <- _verify_component_domain(connection, domain)
            _ <- migration.validateRollbackObservationC(Vector(partition), Vector(partition.target -> current))
            actualEvents <- _migration_rows_c(connection, domain.eventCollection)
            actualIndexes <- _migration_rows_c(connection, domain.deliveryIndexCollection)
            receipts <- _migration_rows_c(connection, domain.receiptCollection)
            _ <- _require_migration_rows_c(actualEvents, partition.eventRows)
            _ <- _require_migration_rows_c(actualIndexes, partition.indexRows)
            _ <- if (receipts.map(_._1.print) == Vector(_component_domain_metadata_id.print)) Consequence.unit
              else Consequence.stateConflict("Target has receipts beyond its initial migration state")
            // This makes all pre-existing target handles fail domain admission.
            _ <- _update(connection, domain.receiptCollection, _component_domain_metadata_id,
              Vector("epoch" -> ("revoked:" + domain.epoch),
                "receipt_json" -> _legacy_reversion_binding(domain, declaration)))
            revoked <- _select(connection, domain.receiptCollection, _component_domain_metadata_id)
            _ <- if (revoked.flatMap(_.getString("epoch")).contains("revoked:" + domain.epoch)) Consequence.unit
              else Consequence.stateConflict("Target epoch revocation did not persist")
          } yield ()
        }
      }}
      _ <- Consequence {
        val statement = connection.createStatement()
        try Vector(declaration.cursorCollection, declaration.eventCollection, declaration.deliveryIndexCollection).foreach { collection =>
          val table = _table_name(collection)
          Vector("INSERT", "UPDATE", "DELETE").foreach { operation =>
            val name = "__cncf_migration_fence_" + table + "_" + operation.toLowerCase(java.util.Locale.ROOT)
            statement.execute(s"DROP TRIGGER ${dialect.quoteIdentifier(name)}")
          }
        } finally statement.close()
      }
      _ <- marker match {
        case Some(_) => _delete(connection, declaration.eventCollection, _legacy_migration_activation_id)
        case None => Consequence.unit
      }
      _ <- _delete(connection, declaration.cursorCollection, _legacy_migration_fence_id)
      _ <- _managed_borrow_admission.get.apply()
    } yield () }
  }

  private def _prepare_pristine_migration_domain_c(connection: Connection,
      domain: ComponentEventDomain): Consequence[Unit] = for {
    count <- _component_domain_schemas(domain).foldLeft(Consequence.success(0)) { case (previous, (collection, _)) =>
      previous.flatMap(n => _table_exists(connection, collection).map(exists => if (exists) n + 1 else n))
    }
    _ <- if (count == 0) _install_component_domain(connection, domain).map(_ => ())
      else if (count == _component_domain_schemas(domain).size) for {
        cursor <- _verify_component_domain(connection, domain)
        _ <- if (cursor.revision == 1L && cursor.lastSequence == 0L) Consequence.unit
          else Consequence.stateConflict("Migration target cursor is not pristine")
        _ <- _require_empty_event_storage(connection, domain.eventCollection)
        _ <- _require_empty_event_storage(connection, domain.deliveryIndexCollection)
        receipts <- _migration_rows_c(connection, domain.receiptCollection)
        _ <- if (receipts.map(_._1.print) == Vector(_component_domain_metadata_id.print)) Consequence.unit
          else Consequence.stateConflict("Migration target already has receipts")
      } yield ()
      else Consequence.stateConflict("Migration target infrastructure is partial")
  } yield ()

  private def _legacy_reversion_binding(domain: ComponentEventDomain,
      declaration: EventStorePersistenceDeclaration): String =
    io.circe.Json.arr(io.circe.Json.fromString("cncf.legacy-reversion.v1"),
      io.circe.Json.fromString(domain.owner.canonicalKey), io.circe.Json.fromString(domain.epoch),
      io.circe.Json.fromString(declaration.storeName),
      io.circe.Json.fromString(declaration.cursorCollection.print),
      io.circe.Json.fromString(declaration.cursorEntryId.print),
      io.circe.Json.fromString(declaration.eventCollection.print),
      io.circe.Json.fromString(declaration.deliveryIndexCollection.print)).noSpaces

  private[cncf] def hasRevertedComponentDomainC(domain: ComponentEventDomain): Consequence[Boolean] =
    if (domain == null || _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Reversion check requires the captured managed resource")
    else _with_connection { connection => for {
      _ <- _managed_borrow_admission.get.apply()
      exists <- _table_exists(connection, domain.receiptCollection)
      metadata <- if (exists) _select(connection, domain.receiptCollection, _component_domain_metadata_id)
        else Consequence.success(None)
      _ <- _managed_borrow_admission.get.apply()
    } yield metadata.exists(_.getString("epoch").contains("revoked:" + domain.epoch)) }

  /** A revoked target can be skipped only after proving the exact bound legacy
    * declaration is active on this same borrowed SQLite resource. All other
    * metadata continues through the normal, fail-closed domain verification.
    */
  private[cncf] def revertedComponentDomainC(domain: ComponentEventDomain,
      declaration: EventStorePersistenceDeclaration)(using ExecutionContext): Consequence[Boolean] =
    if (domain == null || declaration == null || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Reversion check requires the captured managed SQLite host")
    else _with_connection { connection =>
      val autoCommit = connection.getAutoCommit
      connection.setAutoCommit(false)
      try for {
        _ <- _managed_borrow_admission.get.apply()
        exists <- _table_exists(connection, domain.receiptCollection)
        metadata <- if (exists) _select(connection, domain.receiptCollection, _component_domain_metadata_id)
          else Consequence.success(None)
        reverted <- metadata match {
          case Some(row) if row.getString("epoch").contains("revoked:" + domain.epoch) => for {
            _ <- if (row.getString("owner_key").contains(domain.owner.canonicalKey) &&
                row.getString("receipt_json").contains(_legacy_reversion_binding(domain, declaration))) Consequence.unit
              else Consequence.stateConflict("Revoked target does not match the captured legacy declaration")
            _ <- _event_storage_schemas(declaration).foldLeft(Consequence.unit) { case (previous, (collection, columns)) =>
              previous.flatMap(_ => _table_exists(connection, collection)).flatMap {
                case true => _validate_event_storage_schema(connection, collection, columns)
                case false => Consequence.stateConflict("Reverted legacy infrastructure is missing")
              }
            }
            cursor <- _select(connection, declaration.cursorCollection, declaration.cursorEntryId)
            _ <- cursor match {
              case Some(value) if value.getString("id").contains(declaration.cursorEntryId.print) =>
                EventCursorRecordV1.decodeC(Record(value.fields.filterNot(_.key == "id"))).map(_ => ())
              case _ => Consequence.stateConflict("Reverted legacy cursor is missing")
            }
            fence <- _select(connection, declaration.cursorCollection, _legacy_migration_fence_id)
            activation <- _select(connection, declaration.eventCollection, _legacy_migration_activation_id)
            _ <- if (fence.isEmpty && activation.isEmpty) Consequence.unit
              else Consequence.stateConflict("Reverted legacy authority remains fenced or activated")
            _ <- Consequence {
              val statement = connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND name = ?")
              try Vector(declaration.cursorCollection, declaration.eventCollection, declaration.deliveryIndexCollection).foreach { collection =>
                Vector("insert", "update", "delete").foreach { operation =>
                  statement.setString(1, "__cncf_migration_fence_" + _table_name(collection) + "_" + operation)
                  val rows = statement.executeQuery()
                  try require(!rows.next(), "Reverted legacy writer remains fenced") finally rows.close()
                }
              } finally statement.close()
            }
            _ <- _managed_borrow_admission.get.apply()
          } yield true
          case _ => Consequence.success(false)
        }
      } yield reverted
      finally {
        try connection.rollback()
        finally connection.setAutoCommit(autoCommit)
      }
    }

  private def _require_migration_rows_c(actual: Vector[(DataStore.EntryId, Record)],
      expected: Vector[(DataStore.EntryId, Record)]): Consequence[Unit] =
    if (actual.map(_._1.print).sorted == expected.map(_._1.print).sorted && expected.forall { case (id, row) =>
        actual.find(_._1.print == id.print).exists(_._2.fields.sortBy(_.key) == row.fields.sortBy(_.key))
      }) Consequence.unit else Consequence.stateConflict("Migrated rows differ from the verified candidate")

  private def _component_domain_schemas(domain: ComponentEventDomain): Vector[(CollectionId, Vector[(String, Any)])] =
    _event_storage_schemas(domain.cursorCollection, domain.eventCollection, domain.deliveryIndexCollection) :+
      (domain.receiptCollection -> Vector("owner_key" -> "", "epoch" -> "", "receipt_json" -> ""))

  /** Installs isolated domain infrastructure only; it grants no mutation capability. */
  private[cncf] def installComponentEventDomainC(domain: ComponentEventDomain)(using ExecutionContext): Consequence[EventCursorRecordV1] =
    _with_component_event_domain_transaction_c(domain)(_install_component_domain(_, domain))

  /** The existence check and first installation share one SQLite transaction.
    * Partial infrastructure is evidence of a mismatch, never a fresh domain.
    */
  private[cncf] def prepareComponentEventDomainC(domain: ComponentEventDomain)(using ExecutionContext): Consequence[EventCursorRecordV1] =
    _with_component_event_domain_transaction_c(domain) { connection =>
      val tables = _component_domain_schemas(domain).map(_._1)
      tables.foldLeft(Consequence.success(0)) { (checked, collection) =>
        checked.flatMap { count =>
          _resolve_create_table(connection, collection).flatMap { address =>
            if (address.table != _table_name(collection))
              Consequence.stateConflict("Component domain infrastructure aliases an existing SQLite table")
            else Consequence.success(if (address.exists) count + 1 else count)
          }
        }
      }.flatMap {
        case 0 => _install_component_domain(connection, domain)
        case count if count == tables.size => _verify_component_domain(connection, domain)
        case _ => Consequence.stateConflict("Component domain infrastructure is partial")
      }
    }

  private[cncf] def withComponentEventInfrastructure(reserved: CollectionId => Boolean): SqlDataStore = {
    _component_event_infrastructure = reserved
    this
  }

  private def _ordinary_component_table_c(collection: CollectionId): Consequence[Unit] =
    if (dialect.name == SqliteDialectDriver.name && _component_event_infrastructure(collection))
      Consequence.operationInvalid("Component event infrastructure requires its domain operation")
    else Consequence.unit

  private def _install_component_domain(connection: Connection, domain: ComponentEventDomain): Consequence[EventCursorRecordV1] = {
    val schemas = _component_domain_schemas(domain)
    for {
      _ <- schemas.foldLeft(Consequence.unit) { case (previous, (collection, columns)) =>
        previous.flatMap(_ => _validate_event_storage_schema(connection, collection, columns))
          .flatMap(_ => _require_empty_event_storage(connection, collection))
      }
      _ <- schemas.foldLeft(Consequence.unit) { case (previous, (collection, columns)) =>
        previous.flatMap(_ => _managed_borrow_admission.get.apply()).flatMap(_ => _table_exists(connection, collection)).flatMap {
          case true => Consequence.unit
          case false => _create_table(connection, collection, columns)
        }
      }
      _ <- _insert(connection, domain.cursorCollection, _component_domain_cursor_id,
        _record_columns(EventCursorRecordV1.initial.toRecord))
      _ <- _insert(connection, domain.receiptCollection, _component_domain_metadata_id,
        Vector("owner_key" -> domain.owner.canonicalKey, "epoch" -> domain.epoch, "receipt_json" -> ""))
      cursor <- _verify_component_domain(connection, domain)
      _ <- if (cursor.revision == 1L && cursor.lastSequence == 0L) Consequence.unit
        else Consequence.stateConflict("Component domain initial cursor differs from initial state")
    } yield cursor
  }

  // These helpers are used only inside the issuer's existing transaction. A
  // failed result MUST abort that transaction; none of them commits or opens a
  // connection. The enclosing issuer also owns authorization and event/receipt
  // publication, neither of which is implied by these storage operations.
  private val _document_columns = Vector("owner_key" -> "", "domain_key" -> "", "epoch" -> "", "source_collection" -> "", "source_entry" -> "", "payload" -> "")
  private val _document_lineage_columns = Vector("owner_key" -> "", "domain_key" -> "", "epoch" -> "", "source_collection" -> "", "source_entry" -> "", "head" -> "", "version" -> 0L)
  private val _document_lifecycle_columns = Vector("owner_key" -> "", "domain_key" -> "", "epoch" -> "",
    "source_collection" -> "", "source_entry" -> "", "document_id" -> "", "row_kind" -> "", "hold_key" -> "",
    "state" -> "", "actor" -> "", "reason" -> "", "observed_at" -> "", "deadline" -> "", "active" -> 0L, "version" -> 0L)
  private val _document_metadata_id = DataStore.StringEntryId("__cncf_document_metadata_v1")
  private def _document_version(record: Record): Option[Long] = _document_number(record, "version")
  private def _document_number(record: Record, name: String): Option[Long] =
    record.fields.find(_.key == name).flatMap { field =>
      val value = field.value.single match { case Some(x) => x; case x => x }
      value match { case x: Long => Some(x); case x: Int => Some(x.toLong); case _ => None }
    }

  private def _prepare_document_storage_c(connection: Connection, domain: ComponentEventDomain,
      storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage, create: Boolean): Consequence[Unit] = {
    val collections = if (storage == null) Vector.empty else Vector(storage.documents, storage.lineages, storage.lifecycle)
    val reserved = domain.roots.map(_.collection) ++ Vector(domain.cursorCollection, domain.eventCollection,
      domain.deliveryIndexCollection, domain.receiptCollection)
    val all = collections ++ reserved
    if (collections.size != 3 || collections.exists(_ == null) ||
        all.map(x => _table_name(x).toLowerCase(java.util.Locale.ROOT)).distinct.size != all.size)
      Consequence.configurationInvalid("Document storage requires distinct physical namespaces")
    else for {
      addresses <- collections.foldLeft(Consequence.success(Vector.empty[SqlDataStore.EntityCreateAddress])) {
        (z, c) => z.flatMap(xs => _resolve_create_table(connection, c).map(xs :+ _))
      }
      _ <- if (addresses.zip(collections).forall { case (a, c) => a.table == _table_name(c) }) Consequence.unit
        else Consequence.stateConflict("Document storage aliases an existing table")
      _ <- addresses.map(_.exists) match {
        case Vector(false, false, false) if create => for {
          _ <- _create_table(connection, storage.documents, _document_columns)
          _ <- _create_table(connection, storage.lineages, _document_lineage_columns)
          _ <- _create_table(connection, storage.lifecycle, _document_lifecycle_columns)
          _ <- _insert(connection, storage.documents, _document_metadata_id,
            Vector("owner_key" -> domain.owner.canonicalKey, "domain_key" -> domain.storeName, "epoch" -> domain.epoch, "source_collection" -> "", "source_entry" -> "", "payload" -> ""))
          _ <- _insert(connection, storage.lineages, _document_metadata_id,
            Vector("owner_key" -> domain.owner.canonicalKey, "domain_key" -> domain.storeName, "epoch" -> domain.epoch, "source_collection" -> "", "source_entry" -> "", "head" -> "", "version" -> 0L))
          _ <- _insert(connection, storage.lifecycle, _document_metadata_id,
            Vector("owner_key" -> domain.owner.canonicalKey, "domain_key" -> domain.storeName, "epoch" -> domain.epoch,
              "source_collection" -> "", "source_entry" -> "", "document_id" -> "", "row_kind" -> "metadata",
              "hold_key" -> "", "state" -> "", "actor" -> "", "reason" -> "", "observed_at" -> "", "deadline" -> "", "active" -> 0L, "version" -> 0L))
        } yield ()
        case Vector(true, true, true) => Consequence.unit
        case _ => Consequence.stateConflict("Document storage is partial")
      }
      _ <- _validate_event_storage_schema(connection, storage.documents, _document_columns)
      _ <- _validate_event_storage_schema(connection, storage.lineages, _document_lineage_columns)
      _ <- _validate_event_storage_schema(connection, storage.lifecycle, _document_lifecycle_columns)
      lifemeta <- _select(connection, storage.lifecycle, _document_metadata_id)
      docmeta <- _select(connection, storage.documents, _document_metadata_id)
      linmeta <- _select(connection, storage.lineages, _document_metadata_id)
      _ <- if (docmeta.exists(x => x.getString("owner_key").contains(domain.owner.canonicalKey) &&
          x.getString("domain_key").contains(domain.storeName) && x.getString("epoch").contains(domain.epoch) && x.getString("source_collection").contains("") && x.getString("source_entry").contains("") && x.getString("payload").contains("")) &&
          linmeta.exists(x => x.getString("owner_key").contains(domain.owner.canonicalKey) &&
          x.getString("domain_key").contains(domain.storeName) && x.getString("epoch").contains(domain.epoch) && x.getString("source_collection").contains("") && x.getString("source_entry").contains("") && x.getString("head").contains("") &&
          _document_version(x).contains(0L)) && lifemeta.exists(x =>
          x.getString("owner_key").contains(domain.owner.canonicalKey) && x.getString("domain_key").contains(domain.storeName) &&
          x.getString("epoch").contains(domain.epoch) && x.getString("row_kind").contains("metadata") &&
          x.getString("source_collection").contains("") && x.getString("source_entry").contains("") &&
          x.getString("document_id").contains("") && x.getString("hold_key").contains("") &&
          x.getString("state").contains("") && x.getString("actor").contains("") && x.getString("reason").contains("") &&
          x.getString("observed_at").contains("") && x.getString("deadline").contains("") &&
          _document_number(x, "active").contains(0L) && _document_version(x).contains(0L))) Consequence.unit
        else Consequence.stateConflict("Document storage owner or epoch differs")
    } yield ()
  }

  private def _document_entry_id(id: String): EntryId = DataStore.StringEntryId("document:" + id)
  private def _document_lineage_id(id: String): EntryId = DataStore.StringEntryId("lineage:" + id)

  /** Verify exact admitted source and revision on this connection, then stage an
    * immutable issue and a conditional lineage advance. Caller must roll back on
    * every failure and publish event/index/cursor/receipt before commit. */
  private def _stage_component_document_c(connection: Connection,
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentDocumentWriterAdmission,
      domain: ComponentEventDomain, root: CollectionId,
      storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage,
      issue: org.goldenport.cncf.dataintegration.ImmutableDocument.Issue)
      (authorize: Record => Consequence[Unit]): Consequence[org.goldenport.cncf.dataintegration.ImmutableDocument.Stored] = {
    import org.goldenport.cncf.dataintegration.ImmutableDocument
    if (dialect.name != SqliteDialectDriver.name || _managed_borrow_resource.isEmpty ||
        _managed_borrow_admission.isEmpty || admission == null || domain == null || root == null ||
        issue == null || authorize == null || !domain.roots.exists(_.collection == root))
      Consequence.configurationInvalid("Document issuance requires an admitted managed SQLite source")
    else for {
      _ <- ImmutableDocument.validateC(issue)
      _ <- if (issue.sourceCollection == root.print) Consequence.unit else Consequence.stateConflict("Document source collection differs")
      _ <- admission.verifyC(this, domain, root, issue.source)
      _ <- _managed_borrow_admission.get.apply()
      _ <- _verify_component_domain(connection, domain)
      physical <- _required_record(connection, root, issue.source)
      _ <- authorize(physical)
      binding = domain.roots.find(_.collection == root).get.revisionBinding
      actual <- EntityVersionedMutationSupport.revision(physical, binding.storageFieldName)
      _ <- if (actual.value == issue.sourceRevision) Consequence.unit
        else Consequence.stateConflict("Document source revision is stale")
      _ <- _prepare_document_storage_c(connection, domain, storage, create = true)
      encoded <- ImmutableDocument.encodeC(issue)
      lid = _document_lineage_id(issue.lineage.id)
      prior <- _select(connection, storage.lineages, lid)
      _ <- if (issue.lineage.expectedVersion == 0 && prior.isEmpty) Consequence.unit
        else if (issue.lineage.expectedVersion > 0 && prior.exists(x =>
          x.getString("owner_key").contains(domain.owner.canonicalKey) && x.getString("domain_key").contains(domain.storeName) && x.getString("epoch").contains(domain.epoch) &&
          x.getString("source_collection").contains(root.print) && x.getString("source_entry").contains(issue.source.print) && x.getString("head") == issue.lineage.expectedHead && _document_version(x).contains(issue.lineage.expectedVersion))) Consequence.unit
        else Consequence.stateConflict("Document lineage head or version is stale")
      _ <- issue.lineage.predecessor match {
        case None => Consequence.unit
        case Some(id) => _read_component_document_c(connection, admission, domain, root, issue.source, storage, id).flatMap { previous =>
          if (previous.issue.lineage.id == issue.lineage.id &&
              previous.issue.lineage.expectedVersion + 1 == issue.lineage.expectedVersion) Consequence.unit
          else Consequence.stateConflict("Document predecessor does not match lineage")
        }
      }
      _ <- _insert(connection, storage.documents, _document_entry_id(issue.id), Vector(
        "owner_key" -> domain.owner.canonicalKey, "domain_key" -> domain.storeName, "epoch" -> domain.epoch, "source_collection" -> root.print, "source_entry" -> issue.source.print, "payload" -> encoded._1))
      _ <- if (issue.lineage.expectedVersion == 0)
        _insert(connection, storage.lineages, lid, Vector("owner_key" -> domain.owner.canonicalKey,
          "domain_key" -> domain.storeName, "epoch" -> domain.epoch, "source_collection" -> root.print, "source_entry" -> issue.source.print, "head" -> issue.id, "version" -> 1L))
      else _advance_document_lineage_c(connection, storage.lineages, lid, domain, issue)
      _ <- admission.verifyC(this, domain, root, issue.source)
      _ <- _managed_borrow_admission.get.apply()
    } yield encoded._2
  }

  private def _advance_document_lineage_c(connection: Connection, collection: CollectionId, id: EntryId,
      domain: ComponentEventDomain, issue: org.goldenport.cncf.dataintegration.ImmutableDocument.Issue): Consequence[Unit] =
    Consequence {
      val table = dialect.quoteIdentifier(_table_name(collection))
      val statement = connection.prepareStatement(s"UPDATE $table SET head = ?, version = ? WHERE id = ? AND owner_key = ? AND domain_key = ? AND epoch = ? AND source_collection = ? AND source_entry = ? AND head = ? AND version = ?")
      try {
        statement.setString(1, issue.id); statement.setLong(2, issue.lineage.expectedVersion + 1)
        statement.setString(3, id.print); statement.setString(4, domain.owner.canonicalKey)
        statement.setString(5, domain.storeName); statement.setString(6, domain.epoch)
        statement.setString(7, issue.sourceCollection); statement.setString(8, issue.source.print)
        statement.setString(9, issue.lineage.expectedHead.get); statement.setLong(10, issue.lineage.expectedVersion)
        statement.executeUpdate()
      } finally statement.close()
    }.flatMap(count => if (count == 1) Consequence.unit else Consequence.stateConflict("Document lineage advance lost"))

  /** Read within the live lease; caller must authorize the stored material. */
  private def _read_component_document_c(connection: Connection,
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentDocumentWriterAdmission,
      domain: ComponentEventDomain, root: CollectionId, source: EntryId,
      storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage, id: String): Consequence[org.goldenport.cncf.dataintegration.ImmutableDocument.Stored] =
    if (admission == null || domain == null || root == null || source == null || id == null || id.isEmpty ||
        dialect.name != SqliteDialectDriver.name || _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Document read requires an admitted managed source")
    else for {
      _ <- admission.verifyC(this, domain, root, source)
      _ <- _managed_borrow_admission.get.apply()
      _ <- _verify_component_domain(connection, domain)
      _ <- _prepare_document_storage_c(connection, domain, storage, create = false)
      state <- _document_lifecycle_state_c(connection, domain, root, source, storage, id)
      _ <- if (state.getString("state").contains("retained")) Consequence.unit
        else Consequence.stateConflict("Document content is unavailable")
      row <- _select(connection, storage.documents, _document_entry_id(id)).flatMap {
        case Some(x) if x.getString("owner_key").contains(domain.owner.canonicalKey) &&
            x.getString("domain_key").contains(domain.storeName) && x.getString("epoch").contains(domain.epoch) &&
            x.getString("source_collection").contains(root.print) && x.getString("source_entry").contains(source.print) => Consequence.success(x)
        case _ => Consequence.stateConflict("Document missing or owner/source differs")
      }
      payload <- row.getString("payload").map(Consequence.success).getOrElse(Consequence.stateConflict("Document payload missing"))
      stored <- org.goldenport.cncf.dataintegration.ImmutableDocument.decodeC(payload)
      _ <- if (stored.issue.id == id && stored.issue.sourceCollection == root.print && stored.issue.source.print == source.print)
        Consequence.unit else Consequence.stateConflict("Document identity or source differs")
      _ <- admission.verifyC(this, domain, root, source)
      _ <- _managed_borrow_admission.get.apply()
    } yield stored

  private def _document_lifecycle_id(id: String): EntryId = DataStore.StringEntryId("state:" + id)
  private def _document_lifecycle_hash(parts: String*): String = {
    val framed = io.circe.Json.fromValues(parts.map(io.circe.Json.fromString)).noSpaces
    java.security.MessageDigest.getInstance("SHA-256").digest(framed.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x").mkString
  }
  private def _document_lifecycle_row(domain: ComponentEventDomain, root: CollectionId, source: EntryId,
      document: String, kind: String, hold: String, state: String, actor: String, reason: String,
      at: String, deadline: String, active: Long, version: Long): Vector[(String, Any)] = Vector(
    "owner_key" -> domain.owner.canonicalKey, "domain_key" -> domain.storeName, "epoch" -> domain.epoch,
    "source_collection" -> root.print, "source_entry" -> source.print, "document_id" -> document,
    "row_kind" -> kind, "hold_key" -> hold, "state" -> state, "actor" -> actor, "reason" -> reason,
    "observed_at" -> at, "deadline" -> deadline, "active" -> active, "version" -> version)

  private def _initialize_document_lifecycle_c(connection: Connection, domain: ComponentEventDomain,
      root: CollectionId, source: EntryId, storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage,
      id: String, deadline: Option[java.time.Instant]): Consequence[Unit] =
    if (deadline == null || deadline.exists(_ == null)) Consequence.configurationInvalid("Invalid document retention policy")
    else _insert(connection, storage.lifecycle, _document_lifecycle_id(id),
      _document_lifecycle_row(domain, root, source, id, "document", "", "retained", "", "", "",
        deadline.fold("")(_.toString), 0L, 1L))

  private def _document_lifecycle_state_c(connection: Connection, domain: ComponentEventDomain, root: CollectionId,
      source: EntryId, storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage, id: String): Consequence[Record] =
    _required_record(connection, storage.lifecycle, _document_lifecycle_id(id)).flatMap { row =>
      if (row.getString("owner_key").contains(domain.owner.canonicalKey) && row.getString("domain_key").contains(domain.storeName) &&
          row.getString("epoch").contains(domain.epoch) && row.getString("source_collection").contains(root.print) &&
          row.getString("source_entry").contains(source.print) && row.getString("document_id").contains(id) &&
          row.getString("row_kind").contains("document") && row.getString("hold_key").contains("") &&
          row.getString("state").exists(x => x == "retained" || x == "disposed") &&
          row.getString("deadline").isDefined && _document_number(row, "active").exists(_ >= 0) &&
          _document_version(row).exists(_ > 0)) Consequence.success(row)
      else Consequence.stateConflict("Document lifecycle metadata differs")
    }

  private def _document_active_holds_c(connection: Connection, domain: ComponentEventDomain, root: CollectionId,
      source: EntryId, storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage, id: String): Consequence[Long] = Consequence {
    val table = dialect.quoteIdentifier(_table_name(storage.lifecycle))
    val statement = connection.prepareStatement(s"SELECT owner_key, domain_key, epoch, source_collection, source_entry, hold_key, state FROM $table WHERE document_id = ? AND row_kind = 'hold'")
    try {
      statement.setString(1, id)
      val rows = statement.executeQuery()
      try {
        var count = 0L
        while (rows.next()) {
          require(rows.getString(1) == domain.owner.canonicalKey && rows.getString(2) == domain.storeName &&
            rows.getString(3) == domain.epoch && rows.getString(4) == root.print && rows.getString(5) == source.print &&
            Option(rows.getString(6)).exists(_.nonEmpty), "Document hold scope differs")
          rows.getString(7) match {
            case "active" => count = Math.addExact(count, 1L)
            case "released" => ()
            case _ => throw new IllegalStateException("Invalid document hold state")
          }
        }
        count
      } finally rows.close()
    } finally statement.close()
  }

  /** Serialize holds and disposal on the admitted writer. Supplied actor and
    * policy callbacks are bound by the host to the current authenticated context.
    * All changes and the append-only transition audit commit together. */
  private[cncf] def transitionComponentDocumentC(
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentDocumentWriterAdmission,
      domain: ComponentEventDomain, root: CollectionId, source: EntryId,
      storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage, id: String,
      action: String, hold: String, actor: String, reason: String)
      (authorize: org.goldenport.cncf.dataintegration.ImmutableDocument.Stored => Consequence[Unit])
      (currentDeadline: org.goldenport.cncf.dataintegration.ImmutableDocument.Stored => Consequence[Option[java.time.Instant]])
      (using context: ExecutionContext): Consequence[Unit] = {
    def valid(x: String): Boolean = x != null && x.nonEmpty && x == x.trim && x.length <= 512
    if (admission == null || domain == null || root == null || source == null || storage == null ||
        !valid(id) || !valid(actor) || !valid(reason) || authorize == null || currentDeadline == null ||
        !Set("hold", "release", "dispose")(action) ||
        ((action == "hold" || action == "release") && !valid(hold)) ||
        (action == "dispose" && hold != "") || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Document lifecycle requires admitted source and valid transition")
    else _with_versioned_mutation { connection => for {
      _ <- admission.verifyC(this, domain, root, source)
      _ <- _managed_borrow_admission.get.apply()
      _ <- _verify_component_domain(connection, domain)
      document <- _read_component_document_c(connection, admission, domain, root, source, storage, id)
      _ <- authorize(document)
      state <- _document_lifecycle_state_c(connection, domain, root, source, storage, id)
      active = _document_number(state, "active").get
      version = _document_version(state).get
      actualHolds <- _document_active_holds_c(connection, domain, root, source, storage, id)
      _ <- if (actualHolds == active) Consequence.unit else Consequence.stateConflict("Document hold count differs")
      _ <- if (version < Long.MaxValue && (action != "hold" || active < Long.MaxValue)) Consequence.unit
        else Consequence.stateConflict("Document lifecycle counter exhausted")
      holdId = DataStore.StringEntryId("hold:" + _document_lifecycle_hash(id, hold))
      now = context.clock.instant()
      _ <- action match {
        case "hold" => _select(connection, storage.lifecycle, holdId).flatMap {
          case None => _insert(connection, storage.lifecycle, holdId,
            _document_lifecycle_row(domain, root, source, id, "hold", hold, "active", actor, reason, now.toString, "", 0L, 1L))
          case _ => Consequence.stateConflict("Document hold identity already exists")
        }
        case "release" => for {
          existing <- _required_record(connection, storage.lifecycle, holdId)
          _ <- if (existing.getString("owner_key").contains(domain.owner.canonicalKey) &&
            existing.getString("domain_key").contains(domain.storeName) && existing.getString("epoch").contains(domain.epoch) &&
            existing.getString("source_collection").contains(root.print) && existing.getString("source_entry").contains(source.print) &&
            existing.getString("document_id").contains(id) && existing.getString("row_kind").contains("hold") &&
            existing.getString("hold_key").contains(hold) && existing.getString("state").contains("active") && active > 0)
              Consequence.unit else Consequence.stateConflict("Document hold is not active")
          count <- _update_count(connection, storage.lifecycle, holdId, Vector("state" -> "released"))
          _ <- if (count == 1) Consequence.unit else Consequence.stateConflict("Document hold release lost")
        } yield ()
        case "dispose" => for {
          configured <- currentDeadline(document)
          _ <- if (configured != null) Consequence.unit else Consequence.stateConflict("Retention policy unavailable")
          persisted = state.getString("deadline").getOrElse("")
          oldDeadline <- Consequence { java.time.Instant.parse(persisted) }
          _ <- if (active == 0 && configured.exists(t => t != null && !now.isBefore(t)) && !now.isBefore(oldDeadline))
            Consequence.unit else Consequence.stateConflict("Document is retained")
          _ <- _dispose_document_content_c(connection, domain, root, source, storage, document)
        } yield ()
      }
      nextActive = if (action == "hold") active + 1 else if (action == "release") active - 1 else active
      nextState = if (action == "dispose") "disposed" else "retained"
      afterHolds <- _document_active_holds_c(connection, domain, root, source, storage, id)
      _ <- if (afterHolds == nextActive) Consequence.unit else Consequence.stateConflict("Document holds changed")
      _ <- authorize(document)
      _ <- if (action == "dispose") currentDeadline(document).flatMap { deadline =>
        if (deadline != null && deadline.exists(t => t != null && !now.isBefore(t))) Consequence.unit
        else Consequence.stateConflict("Current document retention policy denies disposal")
      } else Consequence.unit
      _ <- _document_lifecycle_cas_c(connection, domain, root, source, storage, id, version, active, nextState, nextActive)
      auditId = DataStore.StringEntryId("audit:" + _document_lifecycle_hash(id, (version + 1).toString))
      _ <- _insert(connection, storage.lifecycle, auditId, _document_lifecycle_row(domain, root, source,
        id, "audit", hold, action, actor, reason, now.toString, state.getString("deadline").getOrElse(""), nextActive, version + 1))
      _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.BeforePublish)
      _ <- admission.verifyC(this, domain, root, source)
      _ <- _managed_borrow_admission.get.apply()
    } yield () }
  }

  private def _document_lifecycle_cas_c(connection: Connection, domain: ComponentEventDomain, root: CollectionId,
      source: EntryId, storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage,
      id: String, version: Long, active: Long, state: String, nextActive: Long): Consequence[Unit] = Consequence {
    val table = dialect.quoteIdentifier(_table_name(storage.lifecycle))
    val statement = connection.prepareStatement(s"UPDATE $table SET state = ?, active = ?, version = ? WHERE id = ? AND owner_key = ? AND domain_key = ? AND epoch = ? AND source_collection = ? AND source_entry = ? AND document_id = ? AND row_kind = 'document' AND state = 'retained' AND active = ? AND version = ?")
    try {
      statement.setString(1, state); statement.setLong(2, nextActive); statement.setLong(3, version + 1)
      statement.setString(4, _document_lifecycle_id(id).print); statement.setString(5, domain.owner.canonicalKey)
      statement.setString(6, domain.storeName); statement.setString(7, domain.epoch); statement.setString(8, root.print)
      statement.setString(9, source.print); statement.setString(10, id); statement.setLong(11, active); statement.setLong(12, version)
      statement.executeUpdate()
    } finally statement.close()
  }.flatMap(n => if (n == 1) Consequence.unit else Consequence.stateConflict("Document lifecycle transition lost"))

  private def _dispose_document_content_c(connection: Connection, domain: ComponentEventDomain, root: CollectionId,
      source: EntryId, storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage,
      document: org.goldenport.cncf.dataintegration.ImmutableDocument.Stored): Consequence[Unit] = for {
    encoded <- org.goldenport.cncf.dataintegration.ImmutableDocument.encodeC(document.issue)
    original = encoded._1
    parsed <- io.circe.parser.parse(original).toOption.map(Consequence.success).getOrElse(Consequence.stateConflict("Invalid document evidence"))
    evidence <- parsed.hcursor.get[io.circe.Json]("evidence").toOption.map(Consequence.success).getOrElse(Consequence.stateConflict("Missing document evidence"))
    tombstone = io.circe.Json.obj("schema" -> io.circe.Json.fromString("cncf.document-disposed.v1"), "evidence" -> evidence,
      "contentDigest" -> io.circe.Json.fromString(document.contentDigest), "evidenceDigest" -> io.circe.Json.fromString(document.evidenceDigest)).noSpaces
    count <- Consequence {
      val table = dialect.quoteIdentifier(_table_name(storage.documents))
      val statement = connection.prepareStatement(s"UPDATE $table SET payload = ? WHERE id = ? AND owner_key = ? AND domain_key = ? AND epoch = ? AND source_collection = ? AND source_entry = ? AND payload = ?")
      try {
        statement.setString(1, tombstone); statement.setString(2, _document_entry_id(document.issue.id).print)
        statement.setString(3, domain.owner.canonicalKey); statement.setString(4, domain.storeName)
        statement.setString(5, domain.epoch); statement.setString(6, root.print); statement.setString(7, source.print)
        statement.setString(8, original); statement.executeUpdate()
      } finally statement.close()
    }
    _ <- if (count == 1) Consequence.unit else Consequence.stateConflict("Document disposal lost")
  } yield ()

  private def _document_receipt_id(domain: ComponentEventDomain, request: org.goldenport.cncf.dataintegration.ImmutableDocument.Request): EntryId = {
    val identity = io.circe.Json.arr(io.circe.Json.fromString(domain.owner.canonicalKey), io.circe.Json.fromString(domain.storeName),
      io.circe.Json.fromString(domain.epoch), io.circe.Json.fromString(request.sourceCollection),
      io.circe.Json.fromString(request.source.print), io.circe.Json.fromString(request.subject),
      io.circe.Json.fromString(request.tenant), io.circe.Json.fromString(request.purpose), io.circe.Json.fromString(request.key)).noSpaces
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x").mkString
    DataStore.StringEntryId("document-receipt-v1-" + hash)
  }

  /** Admitted issuer. The host binds request identity to the authenticated caller,
    * authorizes both callbacks under current policy, and renders only from the
    * supplied in-transaction physical row. No callback receives a Connection. */
  private[cncf] def issueComponentDocumentC(
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentDocumentWriterAdmission,
      domain: ComponentEventDomain, root: CollectionId,
      storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage,
      request: org.goldenport.cncf.dataintegration.ImmutableDocument.Request)
      (authorizeSource: Record => Consequence[Unit])
      (authorizeStored: org.goldenport.cncf.dataintegration.ImmutableDocument.Stored => Consequence[Unit])
      (retention: org.goldenport.cncf.dataintegration.ImmutableDocument.Stored => Consequence[Option[java.time.Instant]])
      (render: (Record, EntityRevision) => Consequence[org.goldenport.cncf.dataintegration.ImmutableDocument.Issue])
      (using context: ExecutionContext): Consequence[org.goldenport.cncf.dataintegration.ImmutableDocument.Result] = {
    import org.goldenport.cncf.dataintegration.ImmutableDocument
    if (admission == null || domain == null || root == null || request == null || storage == null ||
        authorizeSource == null || authorizeStored == null || retention == null || render == null || request.source == null ||
        request.sourceCollection != root.print || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty ||
        !domain.roots.exists(_.collection == root))
      Consequence.configurationInvalid("Document issuer requires admitted managed source and callbacks")
    else ImmutableDocument.requestC(request).flatMap { facts =>
      admission.verifyC(this, domain, root, request.source).flatMap { _ =>
        var staged = false
        val outcome = _with_versioned_mutation { connection => for {
          _ <- admission.verifyC(this, domain, root, request.source)
          _ <- _managed_borrow_admission.get.apply()
          cursor <- _verify_component_domain(connection, domain)
          receipt <- _select(connection, domain.receiptCollection, _document_receipt_id(domain, request))
          result <- receipt match {
            case Some(row) => _document_replay_c(connection, admission, domain, root, storage, request, facts, row, cursor, authorizeStored)
            case None => for {
              physical <- _required_record(connection, root, request.source)
              _ <- authorizeSource(physical)
              binding = domain.roots.find(_.collection == root).get.revisionBinding
              revision <- EntityVersionedMutationSupport.revision(physical, binding.storageFieldName)
              _ <- if (revision.value == request.expectedRevision) Consequence.unit else Consequence.stateConflict("Document source revision is stale")
              _ <- request.lineage.predecessor match {
                case None => Consequence.unit
                case Some(id) => _read_component_document_c(connection, admission, domain, root, request.source, storage, id)
                  .flatMap(authorizeStored)
              }
              issue <- render(physical, revision)
              _ <- if (ImmutableDocument.matchesRequest(issue, request)) Consequence.unit
                else Consequence.stateConflict("Rendered document differs from admitted request")
              document <- _stage_component_document_c(connection, admission, domain, root, storage, issue)(authorizeSource)
              _ <- request.lineage.predecessor match {
                case None => Consequence.unit
                case Some(id) => _read_component_document_c(connection, admission, domain, root, request.source, storage, id)
                  .flatMap(authorizeStored)
              }
              deadline <- retention(document)
              _ <- _initialize_document_lifecycle_c(connection, domain, root, request.source, storage, document.issue.id, deadline)
              proposalOption <- cursor.proposeC(1)
              proposal <- proposalOption.map(Consequence.success).getOrElse(Consequence.stateConflict("Missing document cursor proposal"))
              now = context.clock.instant()
              event = EventRecord(EventId.create(ImmutableDocument.EventName, now), ImmutableDocument.EventName,
                ImmutableDocument.EventName, Map.empty, Map(
                  EventHistoryCorrelation.namespaceAttribute -> ComponentManagedMutation.historyNamespace(domain),
                  EventHistoryCorrelation.keyAttribute -> request.source.print,
                  ComponentManagedMutation.RootIdAttribute -> request.source.print,
                  ComponentManagedMutation.RevisionAttribute -> revision.value.toString,
                  ImmutableDocument.DocumentIdAttribute -> issue.id,
                  ImmutableDocument.SourceCollectionAttribute -> root.print,
                  ImmutableDocument.ContentDigestAttribute -> document.contentDigest,
                  ImmutableDocument.EvidenceDigestAttribute -> document.evidenceDigest), now, true, EventRecord.Status.Stored, EventLane.Transactional)
              created <- EventRecordJsonV2.prepareCreateC(domain.eventCollection, event, proposal.sequences.head)
              envelope <- created._2.record.getString("event_json").map(Consequence.success)
                .getOrElse(Consequence.stateConflict("Missing document event envelope"))
              index <- org.goldenport.cncf.event.ComponentDocumentEventIndex.createC(domain.deliveryIndexCollection, created._1, envelope)
              _ <- _insert(connection, domain.eventCollection, created._2.entryId, _record_columns(created._2.record))
              _ <- _insert(connection, domain.deliveryIndexCollection, index.entryId, _record_columns(index.record))
              _ <- _advance_document_cursor_c(connection, domain, cursor, proposal.next)
              body = io.circe.Json.obj("schema" -> io.circe.Json.fromString("cncf.document-receipt.v1"), "request" -> facts,
                "document" -> io.circe.Json.fromString(issue.id), "contentDigest" -> io.circe.Json.fromString(document.contentDigest),
                "evidenceDigest" -> io.circe.Json.fromString(document.evidenceDigest),
                "event" -> io.circe.Json.fromString(created._2.entryId.print),
                "sequence" -> io.circe.Json.fromLong(proposal.sequences.head)).noSpaces
              _ <- if (body.length <= 2097152) Consequence.unit else Consequence.configurationInvalid("Document receipt exceeds bound")
              _ <- _insert(connection, domain.receiptCollection, _document_receipt_id(domain, request),
                Vector("owner_key" -> domain.owner.canonicalKey, "epoch" -> domain.epoch, "receipt_json" -> body))
              _ <- authorizeStored(document)
              _ = staged = true
              _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.BeforePublish)
              _ <- admission.verifyC(this, domain, root, request.source)
              _ <- _managed_borrow_admission.get.apply()
            } yield ImmutableDocument.Result(document, replayed = false)
          }
          _ <- admission.verifyC(this, domain, root, request.source)
          _ <- _managed_borrow_admission.get.apply()
        } yield result }
        outcome match {
          case failure @ Consequence.Failure(conclusion) if conclusion.observation.cause.descriptor.facets.exists {
              case Descriptor.Facet.Reason("transaction-indeterminate") => true
              case _ => false
            } =>
            val recovered = _with_connection { connection =>
              val original = connection.getAutoCommit
              connection.setAutoCommit(false)
              try for {
                _ <- admission.verifyC(this, domain, root, request.source)
                _ <- _managed_borrow_admission.get.apply()
                cursor <- _verify_component_domain(connection, domain)
                row <- _required_record(connection, domain.receiptCollection, _document_receipt_id(domain, request))
                result <- _document_replay_c(connection, admission, domain, root, storage, request, facts, row, cursor, authorizeStored)
              } yield result.copy(replayed = !staged)
              finally { try connection.rollback() finally connection.setAutoCommit(original) }
            }
            recovered match { case Consequence.Success(result) => Consequence.success(result); case _ => failure }
          case other => other
        }
      }
    }
  }

  private def _advance_document_cursor_c(connection: Connection, domain: ComponentEventDomain,
      before: EventCursorRecordV1, next: EventCursorRecordV1): Consequence[Unit] = Consequence {
    val table = dialect.quoteIdentifier(_table_name(domain.cursorCollection))
    val statement = connection.prepareStatement(s"UPDATE $table SET revision = ?, last_sequence = ? WHERE id = ? AND cursor_schema = ? AND revision = ? AND last_sequence = ?")
    try {
      statement.setLong(1, next.revision); statement.setString(2, next.lastSequence.toString)
      statement.setString(3, _component_domain_cursor_id.print); statement.setString(4, EventCursorRecordV1.schema)
      statement.setLong(5, before.revision); statement.setString(6, before.lastSequence.toString)
      statement.executeUpdate()
    } finally statement.close()
  }.flatMap(n => if (n == 1) Consequence.unit else Consequence.stateConflict("Document cursor advance lost"))

  private def _document_replay_c(connection: Connection,
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentDocumentWriterAdmission,
      domain: ComponentEventDomain, root: CollectionId,
      storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage,
      request: org.goldenport.cncf.dataintegration.ImmutableDocument.Request, facts: io.circe.Json,
      row: Record, cursor: EventCursorRecordV1,
      authorize: org.goldenport.cncf.dataintegration.ImmutableDocument.Stored => Consequence[Unit]): Consequence[org.goldenport.cncf.dataintegration.ImmutableDocument.Result] = {
    import org.goldenport.cncf.dataintegration.ImmutableDocument
    for {
      _ <- if (row.getString("owner_key").contains(domain.owner.canonicalKey) && row.getString("epoch").contains(domain.epoch))
        Consequence.unit else Consequence.stateConflict("Document receipt owner differs")
      body <- row.getString("receipt_json").filter(_.length <= 2097152).flatMap(s => io.circe.parser.parse(s).toOption)
        .flatMap(_.asObject).map(Consequence.success).getOrElse(Consequence.stateConflict("Invalid document receipt"))
      _ <- if (body.keys.toSet == Set("schema", "request", "document", "contentDigest", "evidenceDigest", "event", "sequence") &&
        body("schema").flatMap(_.asString).contains("cncf.document-receipt.v1") && body("request").contains(facts))
        Consequence.unit else Consequence.stateConflict("Document receipt request differs")
      id <- body("document").flatMap(_.asString).map(Consequence.success).getOrElse(Consequence.stateConflict("Missing document identity"))
      document <- _read_component_document_c(connection, admission, domain, root, request.source, storage, id)
      _ <- authorize(document)
      _ <- request.lineage.predecessor match {
        case None => Consequence.unit
        case Some(previous) => _read_component_document_c(connection, admission, domain, root, request.source, storage, previous)
          .flatMap(authorize)
      }
      _ <- if (ImmutableDocument.matchesRequest(document.issue, request) &&
        body("contentDigest").flatMap(_.asString).contains(document.contentDigest) &&
        body("evidenceDigest").flatMap(_.asString).contains(document.evidenceDigest)) Consequence.unit
        else Consequence.stateConflict("Document receipt evidence differs")
      eventId <- body("event").flatMap(_.asString).map(Consequence.success).getOrElse(Consequence.stateConflict("Missing document event"))
      sequence <- body("sequence").flatMap(_.asNumber).flatMap(_.toLong).filter(n => n > 0 && n <= cursor.lastSequence)
        .map(Consequence.success).getOrElse(Consequence.stateConflict("Invalid document event sequence"))
      eventRow <- _required_record(connection, domain.eventCollection, DataStore.StringEntryId(eventId))
      event <- EventHistoryCorrelation.admitStoredRowC(Record(eventRow.fields.filterNot(_.key == "id")))
      envelope <- eventRow.getString("event_json").map(Consequence.success).getOrElse(Consequence.stateConflict("Missing event envelope"))
      _ <- if (event.id.value == eventId && event.name == ImmutableDocument.EventName && event.sequence == sequence &&
        event.attributes.get(EventHistoryCorrelation.namespaceAttribute).contains(ComponentManagedMutation.historyNamespace(domain)) &&
        event.attributes.get(EventHistoryCorrelation.keyAttribute).contains(request.source.print) &&
        event.attributes.get(ComponentManagedMutation.RootIdAttribute).contains(request.source.print) &&
        event.attributes.get(ComponentManagedMutation.RevisionAttribute).contains(request.expectedRevision.toString) &&
        event.attributes.get(ImmutableDocument.DocumentIdAttribute).contains(id) &&
        event.attributes.get(ImmutableDocument.SourceCollectionAttribute).contains(root.print) &&
        event.attributes.get(ImmutableDocument.ContentDigestAttribute).contains(document.contentDigest) &&
        event.attributes.get(ImmutableDocument.EvidenceDigestAttribute).contains(document.evidenceDigest)) Consequence.unit
        else Consequence.stateConflict("Document event correlation differs")
      index <- org.goldenport.cncf.event.ComponentDocumentEventIndex.createC(domain.deliveryIndexCollection, event, envelope)
      actualIndex <- _required_record(connection, domain.deliveryIndexCollection, index.entryId)
      _ <- if (actualIndex.fields.filterNot(_.key == "id").sortBy(_.key) == index.record.fields.sortBy(_.key)) Consequence.unit
        else Consequence.stateConflict("Document event index differs")
      _ <- admission.verifyC(this, domain, root, request.source)
      _ <- _managed_borrow_admission.get.apply()
    } yield ImmutableDocument.Result(document, replayed = true)
  }

  /** Read-only preview input: no Document storage, identity, cursor or receipt. */
  private[cncf] def previewComponentDocumentSourceC[A](
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentDocumentWriterAdmission,
      domain: ComponentEventDomain, root: CollectionId, source: EntryId)
      (read: (Record, EntityRevision) => Consequence[A]): Consequence[A] =
    if (admission == null || domain == null || root == null || source == null || read == null ||
        dialect.name != SqliteDialectDriver.name || _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty ||
        !domain.roots.exists(_.collection == root))
      Consequence.configurationInvalid("Document preview requires an admitted managed source")
    else _with_connection { connection =>
      val original = connection.getAutoCommit
      connection.setAutoCommit(false)
      try for {
        _ <- admission.verifyC(this, domain, root, source)
        _ <- _managed_borrow_admission.get.apply()
        _ <- _verify_component_domain(connection, domain)
        row <- _required_record(connection, root, source)
        revision <- EntityVersionedMutationSupport.revision(row, domain.roots.find(_.collection == root).get.revisionBinding.storageFieldName)
        result <- ComponentMutationArguments.withReadOnlyResolutionC { read(row, revision) }
        _ <- admission.verifyC(this, domain, root, source)
        _ <- _managed_borrow_admission.get.apply()
      } yield result
      finally { try connection.rollback() finally connection.setAutoCommit(original) }
    }

  /** Stored bytes are read in a coherent borrowed snapshot and authorized anew. */
  private[cncf] def reprintComponentDocumentC(
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentDocumentWriterAdmission,
      domain: ComponentEventDomain, root: CollectionId, source: EntryId,
      storage: org.goldenport.cncf.dataintegration.ImmutableDocument.Storage, id: String)
      (authorize: org.goldenport.cncf.dataintegration.ImmutableDocument.Stored => Consequence[Unit]): Consequence[org.goldenport.cncf.dataintegration.ImmutableDocument.Stored] =
    if (authorize == null) Consequence.configurationInvalid("Document read requires authorization")
    else _with_connection { connection =>
      val original = connection.getAutoCommit
      connection.setAutoCommit(false)
      try for {
        document <- _read_component_document_c(connection, admission, domain, root, source, storage, id)
        _ <- authorize(document)
        _ <- admission.verifyC(this, domain, root, source)
        _ <- _managed_borrow_admission.get.apply()
      } yield document
      finally { try connection.rollback() finally connection.setAutoCommit(original) }
    }

  /** Host admission supplies owner and command authority; the provider rechecks
    * the borrowed lease and durable domain before reading or mutating records. */
  private[cncf] def mutateComponentAggregateC(
    admission: org.goldenport.cncf.subsystem.Subsystem.ComponentAggregateWriterAdmission,
    domain: ComponentEventDomain, identity: ComponentMutationIdentity,
    facts: ComponentMutationRequestFacts, collection: CollectionId, entry: EntryId,
    expected: org.simplemodeling.model.datatype.EntityRevision, eventNames: Vector[String]
  )(authorize: Record => Consequence[Unit])
   (prepare: Record => Consequence[EntityVersionedMutationPlan])
   (using context: ExecutionContext): Consequence[ComponentManagedMutation.Result] = {
    val root = if (domain == null || collection == null) None else domain.roots.find(_.collection == collection)
    if (dialect.name != SqliteDialectDriver.name || _managed_borrow_resource.isEmpty ||
        _managed_borrow_admission.isEmpty || admission == null || domain == null || identity == null || facts == null ||
        entry == null || expected == null || root.isEmpty || authorize == null || prepare == null ||
        identity.owner != domain.owner.canonicalKey || identity.domain != domain.storeName ||
        identity.epoch != domain.epoch || identity.entityId != entry.print ||
        identity.expectedRevision != expected.value || eventNames == null || eventNames.isEmpty ||
        eventNames.size > 32 || eventNames.distinct.size != eventNames.size ||
        !eventNames.forall(n => EventHistoryCorrelation.validText(n, 512) && n.length <= 128))
      Consequence.configurationInvalid("Component mutation requires exact admitted owner, root and events")
    else admission.verifyC(this, domain, collection, eventNames).flatMap { _ =>
      EventHistoryCorrelation(ComponentManagedMutation.historyNamespace(domain), entry.print).validateC.flatMap { _ =>
      var stagedNew = false
      val outcome = _with_versioned_mutation { connection =>
        val receiptId = ComponentManagedMutation.receiptId(identity, facts)
        val request = ComponentManagedMutation.requestJson(identity, facts, eventNames)
        val field = root.get.revisionBinding.storageFieldName
        for {
          _ <- admission.verifyC(this, domain, collection, eventNames)
          _ <- _managed_borrow_admission.get.apply()
          cursor <- _verify_component_domain(connection, domain)
          physical <- _required_record(connection, collection, entry)
          _ <- authorize(physical)
          _ <- _managed_borrow_admission.get.apply()
          receipt <- _select(connection, domain.receiptCollection, receiptId)
          result <- receipt match {
            case Some(row) => _component_replay_c(connection, domain, row, request, physical, field, eventNames, cursor)
            case None => for {
              actual <- EntityVersionedMutationSupport.revision(physical, field)
              _ <- if (actual == expected) Consequence.unit
                else org.goldenport.cncf.entity.EntityConcurrencyMetadata.staleMutation[Unit](expected, actual)
              plan <- prepare(physical)
              _ <- if (plan != null && plan.collection == collection && plan.entryId == entry &&
                  plan.revisionField == field && plan.expectedRevision == Some(expected) &&
                  plan.concurrencyPolicy == org.goldenport.cncf.entity.EntityConcurrencyPolicy.Optimistic &&
                  plan.writePolicy == org.goldenport.cncf.entity.EntityWritePolicy.WriteIfChanged &&
                  plan.preconditionPolicy == org.goldenport.cncf.entity.RevisionPreconditionPolicy.ObservedRequired &&
                  plan.sideEffects != null && plan.sideEffects.isEmpty)
                EntityVersionedMutationSupport.validate(plan)
              else Consequence.configurationInvalid("Prepared component mutation differs from admitted root")
              _ <- _managed_borrow_admission.get.apply()
              mutation <- _versioned_mutation(connection, plan, deferBeforePublish = true)
              result <- mutation match {
                case EntityVersionedMutationResult.Applied(record) => for {
                  revision <- EntityVersionedMutationSupport.revision(record, field)
                  next <- expected.nextC
                  _ <- if (revision == next && record.getString("id").contains(entry.print)) Consequence.unit
                    else Consequence.stateConflict("Authoritative component root differs")
                  proposalOption <- cursor.proposeC(eventNames.size)
                  proposal <- proposalOption.map(Consequence.success).getOrElse(Consequence.stateConflict("Missing cursor proposal"))
                  refs <- eventNames.zip(proposal.sequences).foldLeft(Consequence.success(Vector.empty[io.circe.Json])) {
                    case (acc, (name, sequence)) => for {
                      previous <- acc
                      now = context.clock.instant()
                      event = EventRecord(EventId.create(name, now), name, name, Map.empty,
                        Map(EventHistoryCorrelation.namespaceAttribute -> ComponentManagedMutation.historyNamespace(domain),
                          EventHistoryCorrelation.keyAttribute -> entry.print,
                          ComponentManagedMutation.RootIdAttribute -> entry.print,
                          ComponentManagedMutation.RevisionAttribute -> revision.value.toString),
                        now, true, EventRecord.Status.Stored, EventLane.Transactional)
                      created <- EventRecordJsonV2.prepareCreateC(domain.eventCollection, event, sequence)
                      bytes <- created._2.record.getString("event_json").map(Consequence.success)
                        .getOrElse(Consequence.stateConflict("Prepared component event has no envelope"))
                      index <- ComponentMutationEventIndex.createC(domain.deliveryIndexCollection, created._1, bytes)
                      _ <- _insert(connection, domain.eventCollection, created._2.entryId, _record_columns(created._2.record))
                      _ <- _insert(connection, domain.deliveryIndexCollection, index.entryId, _record_columns(index.record))
                    } yield previous :+ io.circe.Json.obj("id" -> io.circe.Json.fromString(created._2.entryId.print),
                      "name" -> io.circe.Json.fromString(name), "sequence" -> io.circe.Json.fromLong(sequence))
                  }
                  count <- _update_count(connection, domain.cursorCollection, _component_domain_cursor_id,
                    _record_columns(proposal.next.toRecord))
                  _ <- if (count == 1) Consequence.unit else Consequence.stateConflict("Component cursor update failed")
                  _ <- _component_receipt_c(connection, domain, receiptId, request, record, revision, true, refs)
                  _ = stagedNew = true
                  _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.BeforePublish)
                  _ <- _managed_borrow_admission.get.apply()
                } yield ComponentManagedMutation.Result(record, revision, changed = true, replayed = false)
                case EntityVersionedMutationResult.NoOp(record) => for {
                  revision <- EntityVersionedMutationSupport.revision(record, field)
                  _ <- if (revision == expected && record.getString("id").contains(entry.print)) Consequence.unit
                    else Consequence.stateConflict("Component no-op root differs")
                  _ <- _component_receipt_c(connection, domain, receiptId, request, record, revision, false, Vector.empty)
                  _ = stagedNew = true
                  _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.BeforePublish)
                  _ <- _managed_borrow_admission.get.apply()
                } yield ComponentManagedMutation.Result(record, revision, changed = false, replayed = false)
                case _ => Consequence.stateConflict("Component mutation result is invalid")
              }
            } yield result
          }
          _ <- admission.verifyC(this, domain, collection, eventNames)
          _ <- _managed_borrow_admission.get.apply()
        } yield result
      }
      outcome match {
        case failure @ Consequence.Failure(conclusion) if conclusion.observation.cause.descriptor.facets.exists {
            case Descriptor.Facet.Reason("transaction-indeterminate") => true
            case _ => false
          } =>
          val recovered = _with_connection { connection =>
            val original = connection.getAutoCommit
            connection.setAutoCommit(false)
            try for {
              _ <- admission.verifyC(this, domain, collection, eventNames)
              _ <- _managed_borrow_admission.get.apply()
              cursor <- _verify_component_domain(connection, domain)
              current <- _required_record(connection, collection, entry)
              _ <- authorize(current)
              receipt <- _required_record(connection, domain.receiptCollection, ComponentManagedMutation.receiptId(identity, facts))
              result <- _component_replay_c(connection, domain, receipt,
                ComponentManagedMutation.requestJson(identity, facts, eventNames), current,
                root.get.revisionBinding.storageFieldName, eventNames, cursor)
              _ <- admission.verifyC(this, domain, collection, eventNames)
              _ <- _managed_borrow_admission.get.apply()
            } yield result.copy(replayed = !stagedNew)
            finally { try connection.rollback() finally connection.setAutoCommit(original) }
          }
          recovered match {
            case Consequence.Success(result) => Consequence.success(result)
            case _ => failure
          }
        case other => other
      }
      }
    }
  }

  private def _component_receipt_c(connection: Connection, domain: ComponentEventDomain,
      id: EntryId, request: io.circe.Json, record: Record,
      revision: org.simplemodeling.model.datatype.EntityRevision, changed: Boolean,
      refs: Vector[io.circe.Json]): Consequence[Unit] = for {
    snapshot <- ComponentManagedMutation.snapshotC(record)
    body = io.circe.Json.obj("schema" -> io.circe.Json.fromString("cncf.component-mutation-receipt.v1"),
      "request" -> request, "snapshot" -> snapshot, "revision" -> io.circe.Json.fromLong(revision.value),
      "changed" -> io.circe.Json.fromBoolean(changed), "events" -> io.circe.Json.fromValues(refs)).noSpaces
    _ <- if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 3145728) Consequence.unit
      else Consequence.configurationInvalid("Component receipt exceeds the storage bound")
    _ <- _insert(connection, domain.receiptCollection, id,
      Vector("owner_key" -> domain.owner.canonicalKey, "epoch" -> domain.epoch, "receipt_json" -> body))
  } yield ()

  private def _component_replay_c(connection: Connection, domain: ComponentEventDomain,
      row: Record, request: io.circe.Json, physical: Record, field: String,
      names: Vector[String], cursor: EventCursorRecordV1): Consequence[ComponentManagedMutation.Result] = for {
    _ <- if (row.getString("owner_key").contains(domain.owner.canonicalKey) && row.getString("epoch").contains(domain.epoch))
      Consequence.unit else Consequence.stateConflict("Receipt owner or epoch differs")
    body <- row.getString("receipt_json").filter(_.length <= 3145728)
      .filter(_.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 3145728)
      .flatMap(s => io.circe.parser.parse(s).toOption).flatMap(_.asObject)
      .map(Consequence.success).getOrElse(Consequence.stateConflict("Invalid component receipt"))
    _ <- if (body.keys.toSet == Set("schema", "request", "snapshot", "revision", "changed", "events") &&
      body("schema").flatMap(_.asString).contains("cncf.component-mutation-receipt.v1") && body("request").contains(request))
      Consequence.unit else Consequence.stateConflict("Component mutation request differs")
    stored <- body("snapshot").map(Consequence.success).getOrElse(Consequence.stateConflict("Missing retained snapshot"))
    snapshot <- ComponentManagedMutation.snapshotRecordC(stored)
    revision <- EntityVersionedMutationSupport.revision(snapshot, field)
    currentRevision <- EntityVersionedMutationSupport.revision(physical, field)
    currentSnapshot <- ComponentManagedMutation.snapshotC(physical)
    _ <- if (snapshot.getString("id") == physical.getString("id") && snapshot.getString("id").nonEmpty &&
      body("revision").flatMap(_.asNumber).flatMap(_.toLong).contains(revision.value) &&
      currentRevision.value >= revision.value && (currentRevision != revision || currentSnapshot == stored)) Consequence.unit
      else Consequence.stateConflict("Retained snapshot identity or revision differs")
    changed <- body("changed").flatMap(_.asBoolean).map(Consequence.success).getOrElse(Consequence.stateConflict("Missing result"))
    refs <- body("events").flatMap(_.asArray).map(Consequence.success).getOrElse(Consequence.stateConflict("Missing events"))
    sequences = refs.flatMap(_.asObject.flatMap(_("sequence")).flatMap(_.asNumber).flatMap(_.toLong))
    _ <- if ((!changed && refs.isEmpty) || (changed && refs.size == names.size &&
      sequences.size == refs.size && sequences.distinct.size == sequences.size &&
      sequences.zip(sequences.drop(1)).forall { case (a, b) => a < b })) Consequence.unit
      else Consequence.stateConflict("Retained event count or order differs")
    _ <- refs.zip(names).foldLeft(Consequence.unit) { case (acc, (ref, name)) => acc.flatMap { _ => for {
      obj <- ref.asObject.map(Consequence.success).getOrElse(Consequence.stateConflict("Invalid event reference"))
      id <- obj("id").flatMap(_.asString).map(Consequence.success).getOrElse(Consequence.stateConflict("Missing event id"))
      sequence <- obj("sequence").flatMap(_.asNumber).flatMap(_.toLong).map(Consequence.success)
        .getOrElse(Consequence.stateConflict("Missing event sequence"))
      _ <- if (obj.keys.toSet == Set("id", "name", "sequence") && obj("name").flatMap(_.asString).contains(name) &&
        sequence > 0 && sequence <= cursor.lastSequence) Consequence.unit else Consequence.stateConflict("Invalid event facts")
      eventRow <- _required_record(connection, domain.eventCollection, DataStore.StringEntryId(id))
      event <- EventHistoryCorrelation.admitStoredRowC(Record(eventRow.fields.filterNot(_.key == "id")))
      bytes <- eventRow.getString("event_json").map(Consequence.success).getOrElse(Consequence.stateConflict("Missing event envelope"))
      index <- ComponentMutationEventIndex.createC(domain.deliveryIndexCollection, event, bytes)
      actualIndex <- _required_record(connection, domain.deliveryIndexCollection, index.entryId)
      _ <- if (actualIndex.fields.filterNot(_.key == "id").sortBy(_.key) == index.record.fields.sortBy(_.key)) Consequence.unit
        else Consequence.stateConflict("Retained component event index differs")
      _ <- if (event.id.value == id && event.name == name && event.sequence == sequence &&
        event.attributes.get(EventHistoryCorrelation.namespaceAttribute).contains(ComponentManagedMutation.historyNamespace(domain)) &&
        event.attributes.get(EventHistoryCorrelation.keyAttribute).contains(physical.getString("id").getOrElse("")) &&
        event.attributes.get(ComponentManagedMutation.RootIdAttribute).contains(physical.getString("id").getOrElse("")) &&
        event.attributes.get(ComponentManagedMutation.RevisionAttribute).contains(revision.value.toString)) Consequence.unit
        else Consequence.stateConflict("Retained event differs")
    } yield () }}
  } yield ComponentManagedMutation.Result(snapshot, revision, changed, replayed = true)

  private[cncf] def readComponentAggregateHistoryRowsC(domain: ComponentEventDomain,
      query: ManagedEventHistory.Query): Consequence[Vector[Record]] =
    if (domain == null || query == null || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty ||
        query.correlationNamespace != ComponentManagedMutation.historyNamespace(domain))
      Consequence.configurationInvalid("Component history requires the admitted domain")
    else ManagedEventHistory.directiveC(query).flatMap { directive => _with_connection { connection =>
      SqlDataStore.readSnapshotC(connection) { for {
        _ <- _managed_borrow_admission.get.apply()
        _ <- _verify_component_domain(connection, domain)
        _ <- _event_history_schema_c(connection, domain.eventCollection)
        rows <- _read_event_history_c(connection, domain.eventCollection, directive, query.limit + 1)
        _ <- _managed_borrow_admission.get.apply()
      } yield rows }
    }}

  /** Capture the durable stream position and exact physical root rows on one
    * read transaction. This is an internal primitive, not an authorization or
    * disclosure API. The mapper is trusted host code and cannot access the
    * connection. A caller must authorize before capture and before disclosure. */
  private[cncf] def captureComponentCollectionC[A](
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentCollectionSnapshotAdmission,
      domain: ComponentEventDomain, root: CollectionId, maxRows: Int, maxBytes: Long,
      deadlineNanos: Long)(map: (String, Record, EntityRevision) => Consequence[A]):
      Consequence[SqlDataStore.ComponentCollectionCut[A]] = {
    val binding = if (domain == null) None else domain.roots.find(_.collection == root)
    if (admission == null || root == null || binding.isEmpty || map == null ||
        maxRows <= 0 || maxRows > 100000 || maxBytes <= 0 ||
        dialect.name != SqliteDialectDriver.name || _managed_borrow_resource.isEmpty ||
        _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Snapshot requires an admitted bounded managed collection")
    else _with_connection { connection =>
      SqlDataStore.readDeferredCollectionSnapshotC(connection) {
        def current: Consequence[Unit] =
          if (Thread.currentThread().isInterrupted || System.nanoTime() - deadlineNanos >= 0L)
            Consequence.stateConflict("Snapshot budget exhausted")
          else admission.verifyC(this, domain, root).flatMap(_ => _managed_borrow_admission.get.apply())
        val table = dialect.quoteIdentifier(_table_name(root))
        for {
          _ <- current
          cursor <- _verify_component_domain(connection, domain)
          columns <- _create_query(connection, s"PRAGMA table_info($table)", Vector.empty) { rs =>
            val result = Vector.newBuilder[String]
            while (rs.next()) result += rs.getString("name")
            result.result()
          }
          _ <- if (columns.nonEmpty && columns.size <= 1024 && columns.forall(_ != null)) Consequence.unit
               else Consequence.configurationInvalid("Snapshot collection schema is unavailable")
          // Size checking precedes materialization of SQL values into JVM objects.
          sizes <- Consequence {
            val lengths = columns.map(c => s"coalesce(length(cast(${dialect.quoteIdentifier(c)} as blob)),0)").mkString(" + ")
            val statement = connection.prepareStatement(s"SELECT $lengths FROM $table LIMIT ?")
            try {
              statement.setInt(1, maxRows + 1)
              val rows = statement.executeQuery()
              try {
                var count = 0
                var bytes = 0L
                while (rows.next()) {
                  if (!current.isSuccess) throw new IllegalStateException("Snapshot admission or budget expired")
                  val size = rows.getLong(1)
                  if (size < 0 || bytes > maxBytes - size || count >= maxRows)
                    throw new IllegalStateException("Snapshot budget exhausted")
                  bytes += size
                  count += 1
                }
                count
              } finally rows.close()
            } finally statement.close()
          }
          rows <- Consequence.run {
            val statement = connection.prepareStatement(s"SELECT * FROM $table LIMIT ?")
            try {
              statement.setInt(1, maxRows + 1)
              val rs = statement.executeQuery()
              try {
                var result = Vector.empty[A]
                var status: Consequence[Unit] = Consequence.unit
                val identities = scala.collection.mutable.Set.empty[String]
                while (status.isSuccess && rs.next()) {
                  status = for {
                    _ <- current
                    physical <- _record_from_result_set(root, rs)
                    id <- Consequence.fromOption(physical.getString("id").filter(x => x.nonEmpty && x == x.trim), "Snapshot root ID unavailable")
                    _ <- if (identities.add(id) && result.size < maxRows) Consequence.unit
                         else Consequence.stateConflict("Snapshot root identity or budget invalid")
                    revision <- EntityVersionedMutationSupport.revision(physical, binding.get.revisionBinding.storageFieldName)
                    value <- ComponentMutationArguments.withReadOnlyResolutionC { map(id, physical, revision) }
                  } yield { result = result :+ value; () }
                }
                status.flatMap { _ =>
                  if (result.size == sizes) Consequence.success(result)
                  else Consequence.stateConflict("Snapshot collection changed during capture")
                }
              } finally rs.close()
            } finally statement.close()
          }
          _ <- current
        } yield SqlDataStore.ComponentCollectionCut(domain.owner.canonicalKey, domain.storeName,
          domain.epoch, cursor.lastSequence, rows)
      }
    }
  }

  /** Verify current ownership for a retained cut without resampling it. */
  private[cncf] def verifyComponentCollectionCutC(
      admission: org.goldenport.cncf.subsystem.Subsystem.ComponentCollectionSnapshotAdmission,
      domain: ComponentEventDomain, root: CollectionId, owner: String, storeName: String,
      epoch: String, lastSequence: Long): Consequence[Unit] =
    if (admission == null || domain == null || root == null || owner == null || storeName == null ||
        epoch == null || lastSequence < 0 || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty ||
        domain.owner.canonicalKey != owner || domain.storeName != storeName || domain.epoch != epoch ||
        !domain.roots.exists(_.collection == root))
      Consequence.configurationInvalid("Snapshot boundary is not owned by this domain")
    else _with_connection { connection =>
      SqlDataStore.readDeferredCollectionSnapshotC(connection) { for {
        _ <- admission.verifyC(this, domain, root)
        _ <- _managed_borrow_admission.get.apply()
        cursor <- _verify_component_domain(connection, domain)
        _ <- if (cursor.lastSequence >= lastSequence) Consequence.unit
             else Consequence.stateConflict("Snapshot boundary is ahead of the owned stream")
        _ <- admission.verifyC(this, domain, root)
        _ <- _managed_borrow_admission.get.apply()
      } yield () }
    }

  /** Read-only verification of retained infrastructure; missing tables never create storage. */
  private[cncf] def reopenComponentEventDomainC(domain: ComponentEventDomain)(using ExecutionContext): Consequence[EventCursorRecordV1] =
    _with_component_event_domain_transaction_c(domain)(_verify_component_domain(_, domain))

  private def _with_component_event_domain_transaction_c(
    domain: ComponentEventDomain
  )(use: Connection => Consequence[EventCursorRecordV1]): Consequence[EventCursorRecordV1] =
    if (domain == null || dialect.name != SqliteDialectDriver.name ||
        _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Component domain requires borrowed managed SQLite")
    else _with_conditional_transition { connection =>
      for {
        _ <- _managed_borrow_admission.get.apply()
        cursor <- use(connection)
        _ <- _managed_borrow_admission.get.apply()
      } yield cursor
    }

  private def _verify_component_domain(connection: Connection, domain: ComponentEventDomain): Consequence[EventCursorRecordV1] = for {
    _ <- _component_domain_schemas(domain).foldLeft(Consequence.unit) { case (previous, (collection, columns)) =>
      previous.flatMap(_ => _table_exists(connection, collection)).flatMap {
        case true => _validate_event_storage_schema(connection, collection, columns)
        case false => Consequence.stateConflict("Component domain infrastructure table is missing")
      }
    }
    metadata <- _select(connection, domain.receiptCollection, _component_domain_metadata_id)
    _ <- metadata match {
      case Some(record) if record.getString("id").contains(_component_domain_metadata_id.print) &&
          record.getString("owner_key").contains(domain.owner.canonicalKey) &&
          record.getString("epoch").contains(domain.epoch) && record.getString("receipt_json").contains("") => Consequence.unit
      case _ => Consequence.stateConflict("Component domain metadata is missing or differs from owner and epoch")
    }
    physical <- _select(connection, domain.cursorCollection, _component_domain_cursor_id)
    cursor <- physical match {
      case Some(record) if record.getString("id").contains(_component_domain_cursor_id.print) =>
        EventCursorRecordV1.decodeC(Record(record.fields.filterNot(_.key == "id")))
      case _ => Consequence.stateConflict("Component domain cursor is missing or has the wrong identity")
    }
  } yield cursor

  /** Type witnesses are schema descriptions only, never inserted sample data.
    * Reuse requires the exact columns/affinities and text primary key; no ALTER.
    */
  private def _validate_event_storage_schema(connection: Connection, collection: CollectionId,
      columns: Vector[(String, Any)]): Consequence[Unit] =
    _table_exists(connection, collection).flatMap {
      case false => Consequence.unit
      case true => for {
        metadata <- Consequence {
          val statement = connection.createStatement()
          try {
            val rows = statement.executeQuery(dialect.tableColumnsSql(_table_name(collection)))
            val values = Vector.newBuilder[(String, String, Int, Int, Option[String])]
            try while (rows.next()) values += ((rows.getString("name"), rows.getString("type"), rows.getInt("pk"),
              rows.getInt("notnull"), Option(rows.getString("dflt_value"))))
            finally rows.close()
            values.result()
          } finally statement.close()
        }
        _ <- {
          def _affinity_(value: String): String = {
            val datatype = value.toUpperCase(java.util.Locale.ROOT)
            if (datatype.contains("INT")) "INTEGER"
            else if (Vector("CHAR", "CLOB", "TEXT").exists(datatype.contains)) "TEXT"
            else "OTHER"
          }
          val expected = Vector(("id", "TEXT", 1)) ++ columns.map { case (name, value) =>
            (name, if (value.isInstanceOf[Long]) "INTEGER" else "TEXT", 0)
          }
          val actual = metadata.map { case (name, datatype, primarykey, _, _) => (name, _affinity_(datatype), primarykey) }
          val nullable = metadata.forall { case (name, _, _, required, defaultvalue) =>
            (name == "id" || required == 0) && defaultvalue.isEmpty
          }
          if (nullable && actual.sortBy(_._1) == expected.sortBy(_._1)) Consequence.unit
          else Consequence.configurationInvalid("EventStore existing infrastructure schema is incompatible")
        }
      } yield ()
    }

  /** First-install policy is separate from schema compatibility: retained rows
    * are expected on reopen, but must never be silently reset on installation.
    */
  private def _require_empty_event_storage(connection: Connection, collection: CollectionId): Consequence[Unit] =
    _table_exists(connection, collection).flatMap {
      case false => Consequence.unit
      case true => for {
        empty <- Consequence {
          val statement = connection.createStatement()
          try {
            val rows = statement.executeQuery(s"SELECT 1 FROM ${dialect.quoteIdentifier(_table_name(collection))} LIMIT 1")
            try !rows.next() finally rows.close()
          } finally statement.close()
        }
        _ <- if (empty) Consequence.unit
          else Consequence.stateConflict("EventStore first installation cannot replace existing cursor or event/index data")
      } yield ()
    }

  /** A non-owning verified view is available only for borrowed managed SQLite.
    * It grants no invocation authority and never changes the ordinary view.
    */
  private[cncf] def managedMultiGuardVerifiedViewC(): Consequence[SqlDataStore] =
    (_managed_borrow_resource, _managed_borrow_admission) match {
      case (Some(resource), Some(admission)) if dialect.name == SqliteDialectDriver.name =>
        admission().map { _ =>
          val view = new SqlDataStore(dialect, resource.datasource, recorder, config)
              with EntityVerifiedMultiGuardDataStore with EntityObservationDataStore with EntityRetainedEventDataStore with EntityTransientEventDataStore {
            override protected def commit_transient_events(inv: DataStoreSpace.TransientEventInvocation)
                (using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] =
              commitTransientEventsManagedC(inv)
            override protected def readback_transient_events(inv: DataStoreSpace.TransientEventInvocation)
                (using ExecutionContext): Consequence[Vector[DataStoreMultiGuardRecord]] =
              readbackTransientEventsManagedC(inv)
            override protected def commit_retained_events(inv: DataStoreSpace.RetainedEventInvocation)
                (using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] =
              commitRetainedEventsManagedC(inv)
            override protected def readback_retained_events(inv: DataStoreSpace.RetainedEventInvocation)
                (using ExecutionContext): Consequence[Vector[DataStoreMultiGuardRecord]] =
              readbackRetainedEventsManagedC(inv)
            override private[datastore] def supportsPreparedEvents: Boolean = true
            override protected def observe_native(invocation: DataStoreSpace.ObservationInvocation)
                (using ExecutionContext): Consequence[Vector[(DataStoreObservationTarget, Option[Record])]] =
              observeDeclaredSnapshotC(invocation)
            override protected def commit_multi_guard_for_readback(plan: DataStoreConditionalMultiGuardPlan)
                (using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] =
              Consequence.configurationInvalid("Managed multi-guard requires a host invocation")
            override protected def commit_multi_guard_admitted(invocation: DataStoreSpace.MultiGuardInvocation)
                (using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] =
              conditionalMultiGuardAcknowledgedManaged(invocation)
            override protected def readback_multi_guard(invocation: DataStoreSpace.MultiGuardInvocation)
                (using ExecutionContext): Consequence[Vector[DataStoreMultiGuardRecord]] =
              readbackMultiGuardSnapshotC(invocation)
          }
          view.useManagedResource(resource, admission)
          view.withComponentEventInfrastructure(_component_event_infrastructure)
          view
        }
      case _ => Consequence.configurationInvalid("Verified multi-guard requires borrowed managed SQLite")
    }

  def isAccept(cid: CollectionId): Boolean = true

  override def entityMutationProviderCapabilities
      : EntityMutationProviderCapabilities =
    EntityMutationProviderCapabilities.guardedBaseline.copy(
      features =
        EntityMutationProviderCapabilities.guardedBaseline.features ++
          Set(
            EntityMutationProviderFeature.DirectAlwaysWrite,
            EntityMutationProviderFeature.OptimisticCompareAndSet,
            EntityMutationProviderFeature.OptimisticCompareAndDelete,
            EntityMutationProviderFeature.AuthoritativeDeleteResult
          ) ++ (if (_entity_create_supported) Set(EntityMutationProviderFeature.AtomicCreate) else Set.empty)
    )

  private def _entity_create_supported: Boolean =
    (dialect eq SqliteDialectDriver) || (dialect eq MySqlDialectDriver) || _postgresql

  private def _postgresql: Boolean = dialect eq PostgreSqlDialectDriver

  override def createEntity(plan: EntityCreatePlan)(using ctx: ExecutionContext): Consequence[EntityCreateResult] =
    for {
      _ <- EntityCreateSupport.validate(plan)
      _ <- EntityCreateSupport.requireCapabilities(entityMutationProviderCapabilities, plan.sideEffects.nonEmpty)
      _ <- if (_entity_create_supported) Consequence.unit else
        EntityNativeMutationSupport.unsupported("entity-create", EntityMutationProviderFeature.AtomicCreate)
      _ <- _guard_exact_owner_write(plan.collection, plan.entryId, plan.record)
      _ <- _guard_exact_owner_effects(plan.sideEffects)
      _ <- _validate_create_columns(plan.record)
      _ <- plan.sideEffects.foldLeft(Consequence.unit) { (result, effect) =>
        result.flatMap(_ => effect match {
          case _: EntityVersionedSideEffect.Create => EntityCreateSupport.unsupportedSideEffect
          case EntityVersionedSideEffect.Save(_, _, record) => _validate_create_columns(record)
          case _: EntityVersionedSideEffect.Delete => Consequence.unit
        })
      }
      result <- _with_managed_datasource { source =>
        // Schema preparation owns no row writes, and precedes MySQL's data transaction.
        if (_postgresql)
          _with_entity_create(source, connection =>
            _prepare_entity_create(connection, plan).flatMap(addresses => _execute_entity_create(connection, plan, addresses)))
        else
          _with_connection(source, connection => _prepare_entity_create(connection, plan)).flatMap { addresses =>
            _with_entity_create(source, connection => _execute_entity_create(connection, plan, addresses))
          }
      }
    } yield result

  protected def create_EntityCheckpoint(plan: EntityCreatePlan, checkpoint: EntityCreateCheckpoint): Consequence[Unit] =
    Consequence.unit

  private def _validate_create_columns(record: Record): Consequence[Unit] = {
    val columns = record.fields.filterNot(_.key == "id").map(field =>
      if (_postgresql) _column_name(field.key) else _create_identifier_key(_column_name(field.key)))
    if (columns.contains("id"))
      Consequence.argumentPolicyViolation("record", "entity-create.sql-identity", "fields excluding physical id aliases", "id column alias")
    else if (columns.distinct.size != columns.size)
      Consequence.argumentInvalid("record", "unique SQL columns", "normalized column aliases")
    else Consequence.unit
  }

  private def _create_identifier_key(name: String): String =
    name.map(character => if (character >= 'A' && character <= 'Z') (character + 32).toChar else character)

  private def _create_query[A](connection: Connection, sql: String, values: Vector[String])(
    read: java.sql.ResultSet => A
  ): Consequence[A] = Consequence {
    val statement = _prepare_statement(connection, sql)
    try {
      values.zipWithIndex.foreach { case (value, index) => statement.setString(index + 1, value) }
      val rows = statement.executeQuery()
      try read(rows) finally rows.close()
    } finally statement.close()
  }

  private def _resolve_create_table(connection: Connection, collection: CollectionId): Consequence[SqlDataStore.EntityCreateAddress] = {
    if (_postgresql) return _pg_address(connection, collection)
    val requested = _table_name(collection)
    val mode = if (dialect eq MySqlDialectDriver)
      _create_query(connection, "SELECT @@lower_case_table_names", Vector.empty)(rows => { rows.next(); rows.getInt(1) })
    else Consequence.success(1)
    mode.flatMap { lowercase =>
      val sql = if (dialect eq SqliteDialectDriver)
        "SELECT name FROM sqlite_master WHERE type='table' AND name = ? COLLATE NOCASE"
      else if (lowercase == 0)
        "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND BINARY TABLE_NAME=BINARY ?"
      else
        "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND BINARY LOWER(TABLE_NAME)=BINARY LOWER(?)"
      _create_query(connection, sql, Vector(requested)) { rows =>
        val names = Vector.newBuilder[String]
        while (rows.next()) names += rows.getString(1)
        names.result()
      }.flatMap {
        case Vector(name) => Consequence.success(SqlDataStore.EntityCreateAddress(name, true))
        case Vector() => Consequence.success(SqlDataStore.EntityCreateAddress(
          if ((dialect eq SqliteDialectDriver) || lowercase == 0) requested else _create_identifier_key(requested), false))
        case _ => _create_schema_failure("Ambiguous native table identity")
      }
    }
  }

  private def _prepare_entity_create(
    connection: Connection,
    plan: EntityCreatePlan
  ): Consequence[Vector[SqlDataStore.EntityCreateAddress]] = {
    if (_postgresql) return _pg_prepare_create(connection, plan)
    val collections = plan.collection +: plan.sideEffects.map(_.collection)
    for {
      _ <- (plan.record +: plan.sideEffects.collect { case save: EntityVersionedSideEffect.Save => save.record })
        .foldLeft(Consequence.unit) { (result, record) => result.flatMap { _ =>
          val names = "id" +: record.fields.filterNot(_.key == "id").map(field => _column_name(field.key))
          _create_column_names_unique(connection, names).flatMap { unique =>
            if (unique) Consequence.unit else Consequence.argumentInvalid("record", "unique native SQL columns", "native column aliases")
          }
        } }
      addresses <- collections.foldLeft(Consequence.success(Vector.empty[SqlDataStore.EntityCreateAddress])) { (result, collection) =>
        result.flatMap(values => _resolve_create_table(connection, collection).map(values :+ _))
      }
      _ <- _prepare_create_record(connection, addresses.head, plan.collection, plan.record)
      _ <- plan.sideEffects.zip(addresses.tail).foldLeft(Consequence.unit) { case (result, (effect, address)) =>
        result.flatMap(_ => effect match {
          case _: EntityVersionedSideEffect.Create => EntityCreateSupport.unsupportedSideEffect
          case EntityVersionedSideEffect.Save(_, _, record) => _prepare_create_record(connection, address, effect.collection, record)
          case _: EntityVersionedSideEffect.Delete => Consequence.unit
        })
      }
      resolved <- collections.foldLeft(Consequence.success(Vector.empty[SqlDataStore.EntityCreateAddress])) { (result, collection) =>
        result.flatMap(values => _resolve_create_table(connection, collection).map(values :+ _))
      }
      _ <- _validate_create_addresses(connection, plan, resolved)
    } yield resolved
  }

  private def _prepare_create_record(connection: Connection, address: SqlDataStore.EntityCreateAddress,
    original: CollectionId, record: Record): Consequence[Unit] =
    _resolve_create_table(connection, CollectionId.Instance(address.table)).flatMap { resolved =>
      _create_record_columns(connection, resolved, record).flatMap(columns =>
        _ensure_table(connection, CollectionId.Instance(resolved.table), columns, exactOwnerCollection(original)))
    }

  private def _create_column_names_unique(connection: Connection, names: Vector[String]): Consequence[Boolean] =
    if (_postgresql)
      names.foldLeft(Consequence.success(Vector.empty[String])) { (result, name) =>
        result.flatMap(values => _pg_name(connection, name).map(values :+ _))
      }.map(values => values.distinct.size == values.size)
    else if (dialect eq SqliteDialectDriver) Consequence.success(names.map(_create_identifier_key).distinct.size == names.size)
    else {
      // A derived table applies MySQL's own identifier equality without DDL or row effects.
      val projections = names.map(name => s"NULL AS ${dialect.quoteIdentifier(name)}").mkString(", ")
      _create_query(connection, s"SELECT * FROM (SELECT $projections) AS cncf_entity_create_columns WHERE 1=0", Vector.empty)(_ => true)
        .recoverWith { conclusion =>
          if (conclusion.getException.exists {
            case error: SQLException => error.getErrorCode == 1060
            case _ => false
          }) Consequence.success(false)
          else Consequence.Failure(conclusion)
        }
    }

  private def _create_record_columns(
    connection: Connection,
    address: SqlDataStore.EntityCreateAddress,
    record: Record
  ): Consequence[Vector[(String, Any)]] = {
    if (_postgresql) return _pg_record_columns(connection, CollectionId.Instance(address.table), record)
    val columns = _record_columns(record)
    val collection = CollectionId.Instance(address.table)
    _table_exists(connection, collection).flatMap { exists =>
      if (!exists) Consequence.success(columns)
      else _existing_columns(connection, collection).flatMap { existing =>
        if (existing.groupBy(_create_identifier_key).exists(_._2.size != 1)) _create_schema_failure("Ambiguous native column identity")
        else columns.foldLeft(Consequence.success(Vector.empty[(String, Any)])) { case (result, (name, value)) =>
          result.flatMap { values =>
            existing.toVector.foldLeft(Consequence.success(Option.empty[String])) { (matched, candidate) =>
              matched.flatMap {
                case selected @ Some(_) => Consequence.success(selected)
                case None =>
                  if (candidate == name) Consequence.success(Some(candidate))
                  else _create_column_names_unique(connection, Vector(candidate, name)).map(unique => if (unique) None else Some(candidate))
              }
            }.map(selected => values :+ (selected.getOrElse(name) -> value))
          }
        }
      }
    }
  }

  private def _validate_create_addresses(
    connection: Connection,
    plan: EntityCreatePlan,
    addresses: Vector[SqlDataStore.EntityCreateAddress]
  ): Consequence[Unit] = {
    val entries = plan.entryId +: plan.sideEffects.map(_.entryId)
    val pairs = for { left <- addresses.indices.toVector; right <- (left + 1 until addresses.size).toVector
      if addresses(left)._same_relation(addresses(right)) } yield (left, right)
    pairs.foldLeft(Consequence.unit) { case (result, (left, right)) =>
      result.flatMap { _ =>
        _create_id_collation(connection, addresses(left)).flatMap { collation =>
          _create_ids_equal(connection, entries(left).print, entries(right).print, collation).flatMap { equal =>
            if (!equal) Consequence.unit
            else if (left == 0) EntityCreateSupport.aliasedTarget else EntityCreateSupport.repeatedTarget
          }
        }
      }
    }
  }

  private def _create_id_collation(
    connection: Connection,
    address: SqlDataStore.EntityCreateAddress
  ): Consequence[SqlDataStore.EntityCreateCollation] = {
    if (_postgresql) _pg_id_collation(connection, address)
    else if (dialect eq SqliteDialectDriver) {
      if (!address.exists) Consequence.success(SqlDataStore.EntityCreateCollation(None, "BINARY"))
      else _create_query(connection, s"PRAGMA table_info(${dialect.quoteIdentifier(address.table)})", Vector.empty) { rows =>
        val columns = Vector.newBuilder[(String, String, Int)]
        while (rows.next()) columns += ((rows.getString("name"), rows.getString("type"), rows.getInt("pk")))
        columns.result()
      }.flatMap { columns =>
        val primary = columns.filter(_._3 > 0)
        if (primary.size != 1 || _create_identifier_key(primary.head._1) != "id" || !primary.head._2.equalsIgnoreCase("TEXT"))
          _create_schema_failure("Entity create requires the native text id primary key")
        else _create_query(connection, s"PRAGMA index_list(${dialect.quoteIdentifier(address.table)})", Vector.empty) { rows =>
          val indexes = Vector.newBuilder[String]
          while (rows.next()) if (rows.getString("origin") == "pk") indexes += rows.getString("name")
          indexes.result()
        }.flatMap {
          case Vector(index) => _create_query(connection, s"PRAGMA index_xinfo(${dialect.quoteIdentifier(index)})", Vector.empty) { rows =>
            val collations = Vector.newBuilder[String]
            while (rows.next()) if (rows.getInt("key") == 1 && _create_identifier_key(rows.getString("name")) == "id")
              collations += rows.getString("coll")
            collations.result()
          }.flatMap {
            case Vector(collation) if collation != null => Consequence.success(SqlDataStore.EntityCreateCollation(None, collation))
            case _ => _create_schema_failure("Native id collation is unavailable")
          }
          case _ => _create_schema_failure("Native id primary-key index is unavailable")
        }
      }
    } else {
      val sql = if (address.exists)
        "SELECT CHARACTER_SET_NAME,COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND BINARY TABLE_NAME=BINARY ? AND COLUMN_NAME='id' AND COLUMN_KEY='PRI'"
      else "SELECT DEFAULT_CHARACTER_SET_NAME,DEFAULT_COLLATION_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME=DATABASE()"
      _create_query(connection, sql, if (address.exists) Vector(address.table) else Vector.empty) { rows =>
        val values = Vector.newBuilder[SqlDataStore.EntityCreateCollation]
        while (rows.next()) values += SqlDataStore.EntityCreateCollation(Option(rows.getString(1)), rows.getString(2))
        values.result()
      }.flatMap {
        case Vector(value) if value.charset.exists(_matches_create_catalog_identifier) && _matches_create_catalog_identifier(value.collation) =>
          if (!address.exists) Consequence.success(value)
          else _create_query(connection,
            "SELECT COLUMN_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND BINARY TABLE_NAME=BINARY ? AND INDEX_NAME='PRIMARY' ORDER BY SEQ_IN_INDEX",
            Vector(address.table)) { rows =>
            val keys = Vector.newBuilder[String]
            while (rows.next()) keys += rows.getString(1)
            keys.result()
          }.flatMap {
            case Vector(name) if _create_identifier_key(name) == "id" => Consequence.success(value)
            case _ => _create_schema_failure("Native id primary key is inconsistent")
          }
        case _ => _create_schema_failure("Native id charset/collation is unavailable")
      }
    }
  }

  private def _matches_create_catalog_identifier(value: String): Boolean =
    value != null && value.nonEmpty && value.forall(character => character.isLetterOrDigit && character <= 127 || character == '_')

  private def _create_ids_equal(connection: Connection, left: String, right: String, collation: SqlDataStore.EntityCreateCollation): Consequence[Boolean] = {
    if (_postgresql) {
      val identifier = collation.namespace.map(PostgreSqlDialectDriver.quoteIdentifier).map(_ + ".").getOrElse("") +
        PostgreSqlDialectDriver.quoteIdentifier(collation.collation)
      return _create_query(connection, s"SELECT (CAST(? AS TEXT) COLLATE $identifier) = (CAST(? AS TEXT) COLLATE $identifier)",
        Vector(left, right))(rows => { rows.next(); rows.getBoolean(1) })
    }
    val expression = collation.charset match {
      case Some(charset) => s"CONVERT(? USING ${dialect.quoteIdentifier(charset)}) COLLATE ${dialect.quoteIdentifier(collation.collation)}"
      case None => s"? COLLATE ${dialect.quoteIdentifier(collation.collation)}"
    }
    _create_query(connection, s"SELECT $expression = $expression", Vector(left, right))(rows => { rows.next(); rows.getBoolean(1) })
  }

  private def _create_schema_failure[A](message: String): Consequence[A] =
    Consequence.configurationInvalid(message)

  private def _pg_name(connection: Connection, name: String): Consequence[String] =
    _create_query(connection, "SELECT CAST(? AS pg_catalog.name)::text", Vector(name))(rows => { rows.next(); rows.getString(1) })

  private def _pg_address(connection: Connection, collection: CollectionId): Consequence[SqlDataStore.EntityCreateAddress] =
    _create_query(connection,
      "SELECT n.nspname,c.relname,c.oid::bigint,c.relkind::text FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE c.oid=pg_catalog.to_regclass(?)",
      Vector(PostgreSqlDialectDriver.quoteIdentifier(_table_name(collection)))) { rows =>
      val addresses = Vector.newBuilder[(String, String, Long, String)]
      while (rows.next()) addresses += ((rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4)))
      addresses.result()
    }.flatMap {
      case Vector((schema, table, oid, "r")) =>
        Consequence.success(SqlDataStore.EntityCreateAddress(table, true, Some(schema), Some(oid)))
      case Vector() => for {
        schema <- _create_query(connection, "SELECT pg_catalog.current_schema()", Vector.empty)(rows => { rows.next(); Option(rows.getString(1)) })
        admitted <- schema.map(Consequence.success).getOrElse(_create_schema_failure[String]("PostgreSQL current schema is unavailable"))
        name <- _pg_name(connection, _table_name(collection))
      } yield SqlDataStore.EntityCreateAddress(name, false, Some(admitted))
      case _ => _create_schema_failure("Unsupported or ambiguous PostgreSQL relation")
    }

  private def _pg_table_sql(connection: Connection, collection: CollectionId): String =
    _pg_address(connection, collection).take._qualified_sql

  private def _pg_lock_address(connection: Connection, collection: CollectionId,
    address: SqlDataStore.EntityCreateAddress): Consequence[SqlDataStore.EntityCreateAddress] =
    if (!address.exists) Consequence.success(address)
    else Consequence {
      val statement = connection.createStatement()
      try statement.execute(s"LOCK TABLE ${address._qualified_sql} IN ROW EXCLUSIVE MODE")
      finally statement.close()
    }.flatMap(_ => _pg_address(connection, collection)).flatMap { resolved =>
      if (resolved.oid == address.oid && resolved.schema == address.schema && resolved.table == address.table)
        Consequence.success(resolved)
      else _create_schema_failure("PostgreSQL relation changed during address admission")
    }

  private def _pg_columns(connection: Connection, collection: CollectionId): Consequence[Vector[String]] =
    _pg_address(connection, collection).flatMap { address =>
      if (!address.exists) Consequence.success(Vector.empty)
      else _create_query(connection,
        "SELECT attname FROM pg_catalog.pg_attribute WHERE attrelid=CAST(? AS oid) AND attnum>0 AND NOT attisdropped ORDER BY attnum",
        Vector(address.oid.get.toString)) { rows =>
        val names = Vector.newBuilder[String]
        while (rows.next()) names += rows.getString(1)
        names.result()
      }.flatMap { names =>
        if (names.map(_pg_read_key).distinct.size == names.size) Consequence.success(names)
        else _create_schema_failure("PostgreSQL columns have ambiguous decoded Record keys")
      }
    }

  override def recordKey(storageName: String): String =
    if (_postgresql)
      _with_connection(connection => _pg_name(connection, _column_name(storageName))).map(_pg_read_key).take
    else _pg_read_key(_column_name(storageName))

  private def _pg_read_key(name: String): String =
    if (SimpleEntityStorageShapePolicy.isConcurrencyRevisionStorageField(name)) name
    else if (config.normalizeColumnNames) org.goldenport.record.RecordKeyNaming.toCanonicalCamelName(name)
    else name

  private def _pg_field(connection: Connection, collection: CollectionId, name: String): Consequence[String] =
    for {
      native <- _pg_name(connection, _column_name(name))
      existing <- _pg_columns(connection, collection)
      selected <- {
        if (existing.contains(native)) Consequence.success(native)
        else existing.filter(column => _pg_read_key(column) == name) match {
          case Vector(column) => Consequence.success(column)
          case Vector() => Consequence.success(native)
          case _ => _create_schema_failure[String]("Ambiguous PostgreSQL field correspondence")
        }
      }
    } yield selected

  private def _pg_read_field(connection: Connection, collection: CollectionId, name: String): Consequence[String] =
    _pg_field(connection, collection, name).map(_pg_read_key)

  private def _pg_guard_parameter(connection: Connection, collection: CollectionId,
    name: String): Consequence[String] =
    for {
      column <- _pg_field(connection, collection, name)
      address <- _pg_address(connection, collection)
      types <- _create_query(connection,
        "SELECT n.nspname,t.typname,t.typtype::text FROM pg_catalog.pg_attribute a " +
          "JOIN pg_catalog.pg_type t ON t.oid=a.atttypid " +
          "JOIN pg_catalog.pg_namespace n ON n.oid=t.typnamespace " +
          "WHERE a.attrelid=CAST(? AS oid) AND a.attname=? AND a.attnum>0 AND NOT a.attisdropped",
        Vector(address.oid.map(_.toString).orNull, column)) { rows =>
        val values = Vector.newBuilder[(String, String, String)]
        while (rows.next()) values += ((rows.getString(1), rows.getString(2), rows.getString(3)))
        values.result()
      }
      parameter <- types match {
        case Vector(("pg_catalog", typename, "b"))
            if Set("text", "varchar", "bpchar", "int2", "int4", "int8", "float4", "float8", "numeric", "bool").contains(typename) =>
          Consequence.success(s"CAST(? AS ${dialect.quoteIdentifier("pg_catalog")}.${dialect.quoteIdentifier(typename)})")
        case _ => _create_schema_failure[String]("PostgreSQL exclusion guard requires an unambiguous native scalar column")
      }
    } yield parameter

  private def _pg_record_columns(connection: Connection, collection: CollectionId,
    record: Record): Consequence[Vector[(String, Any)]] =
    _pg_resolve_columns(connection, collection, record.fields.filterNot(_.key == "id").map(field => field.key -> _column_value(field.value.single)))

  private def _pg_resolve_columns(connection: Connection, collection: CollectionId,
    columns: Vector[(String, Any)]): Consequence[Vector[(String, Any)]] =
    columns.foldLeft(Consequence.success(Vector.empty[(String, Any)])) { case (result, (name, value)) =>
      result.flatMap(values => _pg_field(connection, collection, name).map(column => values :+ (column -> value)))
    }.flatMap { resolved =>
      val names = resolved.map(_._1)
      if (names.contains("id")) Consequence.argumentPolicyViolation("record", "entity-create.sql-identity", "fields excluding physical id aliases", "id column alias")
      else if (names.distinct.size != names.size || names.map(_pg_read_key).distinct.size != names.size)
        Consequence.argumentInvalid("record", "unique native SQL and decoded Record fields", "native column aliases")
      else _pg_columns(connection, collection).flatMap { existing =>
        val allnames = (existing ++ names).distinct
        if (allnames.map(_pg_read_key).distinct.size == allnames.size) Consequence.success(resolved)
        else _create_schema_failure("PostgreSQL columns have ambiguous decoded Record keys")
      }
    }

  private def _pg_map_record(connection: Connection, collection: CollectionId, record: Record): Consequence[Record] =
    _pg_record_columns(connection, collection, record).flatMap { _ =>
      record.fields.foldLeft(Consequence.success(Vector.empty[Field])) { (result, field) =>
        result.flatMap(fields => _pg_read_field(connection, collection, field.key).map(key => fields :+ field.copy(key = key)))
      }.map(Record.apply)
    }

  private def _pg_id_collation(connection: Connection,
    address: SqlDataStore.EntityCreateAddress): Consequence[SqlDataStore.EntityCreateCollation] =
    if (!address.exists) Consequence.success(SqlDataStore.EntityCreateCollation(None, "default", Some("pg_catalog")))
    else _create_query(connection,
      "SELECT p.conname,a.attname,t.typname,tn.nspname,t.typtype::text,p.condeferrable,p.condeferred,p.convalidated," +
        "cardinality(p.conkey),i.indnkeyatts,i.indnatts,i.indisvalid,i.indisready,i.indimmediate," +
        "a.attcollation::bigint,i.indcollation[0]::bigint,cn.nspname,co.collname " +
        "FROM pg_catalog.pg_constraint p JOIN pg_catalog.pg_index i ON i.indexrelid=p.conindid " +
        "JOIN pg_catalog.pg_attribute a ON a.attrelid=p.conrelid AND a.attnum=p.conkey[1] " +
        "JOIN pg_catalog.pg_type t ON t.oid=a.atttypid JOIN pg_catalog.pg_namespace tn ON tn.oid=t.typnamespace " +
        "JOIN pg_catalog.pg_collation co ON co.oid=a.attcollation JOIN pg_catalog.pg_namespace cn ON cn.oid=co.collnamespace " +
        "WHERE p.conrelid=CAST(? AS oid) AND p.contype='p'", Vector(address.oid.get.toString)) { rows =>
      val values = Vector.newBuilder[(Boolean, SqlDataStore.EntityCreateCollation)]
      while (rows.next()) {
        val admissible = rows.getString(2) == "id" && Set("text", "varchar").contains(rows.getString(3)) &&
          rows.getString(4) == "pg_catalog" && rows.getString(5) == "b" && !rows.getBoolean(6) && !rows.getBoolean(7) &&
          rows.getBoolean(8) && rows.getInt(9) == 1 && rows.getInt(10) == 1 && rows.getInt(11) == 1 &&
          rows.getBoolean(12) && rows.getBoolean(13) && rows.getBoolean(14) && rows.getLong(15) == rows.getLong(16)
        values += admissible -> SqlDataStore.EntityCreateCollation(None, rows.getString(18), Some(rows.getString(17)), Some(rows.getString(1)))
      }
      values.result()
    }.flatMap {
      case Vector((true, collation)) => Consequence.success(collation)
      case _ => _create_schema_failure("PostgreSQL Entity mutation requires an immediate text id primary key with matching native collation")
    }

  private def _pg_admit_targets(connection: Connection,
    targets: Vector[(CollectionId, EntryId)]): Consequence[Vector[SqlDataStore.EntityCreateAddress]] =
    targets.foldLeft(Consequence.success(Vector.empty[SqlDataStore.EntityCreateAddress])) { case (result, (collection, _)) =>
      for {
        addresses <- result
        address <- _pg_address(connection, collection)
        locked <- _pg_lock_address(connection, collection, address)
        _ <- _pg_columns(connection, collection)
        _ <- _pg_id_collation(connection, locked)
      } yield addresses :+ locked
    }.flatMap { addresses =>
      val pairs = for { left <- addresses.indices.toVector; right <- (left + 1 until addresses.size).toVector
        if addresses(left)._same_relation(addresses(right)) } yield left -> right
      pairs.foldLeft(Consequence.unit) { case (result, (left, right)) =>
        for {
          _ <- result
          collation <- _pg_id_collation(connection, addresses(left))
          equal <- _create_ids_equal(connection, targets(left)._2.print, targets(right)._2.print, collation)
          _ <- if (!equal) Consequence.unit else if (left == 0) EntityCreateSupport.aliasedTarget else EntityCreateSupport.repeatedTarget
        } yield ()
      }.map(_ => addresses)
    }

  private def _pg_prepare_records(connection: Connection,
    records: Vector[(CollectionId, Record)]): Consequence[Unit] =
    records.foldLeft(Consequence.unit) { case (result, (collection, record)) =>
      for {
        _ <- result
        columns <- _pg_record_columns(connection, collection, record)
        _ <- _ensure_table(connection, collection, columns)
      } yield ()
    }

  private def _pg_prepare_create(connection: Connection,
    plan: EntityCreatePlan): Consequence[Vector[SqlDataStore.EntityCreateAddress]] = {
    val targets = (plan.collection -> plan.entryId) +: plan.sideEffects.map(effect => effect.collection -> effect.entryId)
    val records = (plan.collection -> plan.record) +: plan.sideEffects.collect {
      case save: EntityVersionedSideEffect.Save => save.collection -> save.record
    }
    for {
      _ <- _pg_admit_targets(connection, targets)
      _ <- _pg_prepare_records(connection, records)
      addresses <- _pg_admit_targets(connection, targets)
    } yield addresses
  }

  private def _pg_strict_insert(connection: Connection, collection: CollectionId,
    entryid: EntryId, columns: Vector[(String, Any)]): Consequence[Int] =
    for {
      address <- _pg_address(connection, collection)
      collation <- _pg_id_collation(connection, address)
      resolved <- _pg_resolve_columns(connection, collection, columns)
      count <- Consequence {
        val sql = PostgreSqlDialectDriver._strict_insert_at_sql(address._qualified_sql, resolved.map(_._1), collation.primarykey.get)
        val statement = _prepare_statement(connection, sql)
        try {
          statement.setString(1, entryid.print)
          resolved.zipWithIndex.foreach { case ((_, value), index) => statement.setObject(index + 2, value) }
          statement.executeUpdate()
        } finally statement.close()
      }
    } yield count

  private def _pg_map_guards(connection: Connection, collection: CollectionId,
    guards: Vector[EntityMutationExclusionGuard]): Consequence[Vector[EntityMutationExclusionGuard]] =
    guards.foldLeft(Consequence.success(Vector.empty[EntityMutationExclusionGuard])) { (result, guard) =>
      result.flatMap { values => guard match {
        case EntityMutationExclusionGuard.EqualTo(name, value) =>
          _pg_read_field(connection, collection, name).map(key => values :+ EntityMutationExclusionGuard.EqualTo(key, value))
        case EntityMutationExclusionGuard.Present(name) =>
          _pg_read_field(connection, collection, name).map(key => values :+ EntityMutationExclusionGuard.Present(key))
      } }
    }

  private def _pg_native_fields(connection: Connection, collection: CollectionId, entryid: EntryId,
    revisionfield: String, changes: Record, guards: Vector[EntityMutationExclusionGuard]
  ): Consequence[(String, Record, Vector[EntityMutationExclusionGuard])] =
    for {
      _ <- _pg_admit_targets(connection, Vector(collection -> entryid))
      revisioncolumn <- _pg_field(connection, collection, revisionfield)
      columns <- _pg_columns(connection, collection)
      _ <- if (columns.contains(revisioncolumn)) Consequence.unit
        else Consequence.operationInvalid("entity-native-mutation-schema", Vector(
          Descriptor.Facet.Reason("missing-managed-revision-column"), Descriptor.Facet.FieldPath(revisionfield),
          Descriptor.Facet.Policy(EntityVersionedMutationFailure.POLICY)))
      mapped <- _pg_map_record(connection, collection, changes)
      mappedguards <- _pg_map_guards(connection, collection, guards)
      revision = _pg_read_key(revisioncolumn)
      _ <- if (mapped.fields.exists(_.key == revision))
        Consequence.argumentPolicyViolation("changes", "framework-managed-revision", "record without native revision aliases", revision)
        else Consequence.unit
    } yield (revision, mapped, mappedguards)

  private def _pg_effective_versioned(connection: Connection,
    plan: EntityVersionedMutationPlan): Consequence[EntityVersionedMutationPlan] =
    if (!_postgresql) Consequence.success(plan) else for {
      _ <- _pg_admit_targets(connection, (plan.collection -> plan.entryId) +:
        plan.sideEffects.map(effect => effect.collection -> effect.entryId))
      revision <- _pg_read_field(connection, plan.collection, plan.revisionField)
      mutation <- plan.rootMutation match {
        case EntityVersionedRootMutation.Replace(record) => _pg_map_record(connection, plan.collection, record).map(EntityVersionedRootMutation.Replace.apply)
        case EntityVersionedRootMutation.Patch(changes) => _pg_map_record(connection, plan.collection, changes).map(EntityVersionedRootMutation.Patch.apply)
      }
      exclusions <- plan.comparisonExcludedFields.toVector.foldLeft(Consequence.success(Set.empty[String])) { (result, name) =>
        result.flatMap(values => _pg_read_field(connection, plan.collection, name).map(values + _))
      }
      effective = plan.copy(revisionField = revision, rootMutation = mutation, comparisonExcludedFields = exclusions)
      _ <- EntityVersionedMutationSupport.validate(effective)
    } yield effective

  private def _pg_effective_conditional(connection: Connection,
    plan: DataStoreConditionalTransitionPlan): Consequence[DataStoreConditionalTransitionPlan] =
    if (!_postgresql) Consequence.success(plan) else for {
      _ <- _pg_admit_targets(connection, Vector(plan.root.collection -> plan.root.entryId,
        plan.successor.collection -> plan.successor.entryId) ++ plan.sideEffects.map(effect => effect.collection -> effect.entryId))
      mappedroot <- _pg_map_conditional_root(connection, plan.root)
      successor <- plan.successor match {
        case create: DataStoreConditionalSuccessor.Create =>
          for {
            name <- _pg_read_field(connection, create.collection, create.revisionField)
            record <- _pg_map_record(connection, create.collection, create.record)
          } yield create.copy(revisionField = name, record = record)
        case bind: DataStoreConditionalSuccessor.Bind =>
          _pg_read_field(connection, bind.collection, bind.revisionField).map(name => bind.copy(revisionField = name))
        case update: DataStoreConditionalSuccessor.Update =>
          _pg_map_conditional_root(connection, update.root).map(DataStoreConditionalSuccessor.Update.apply)
      }
      effective <- DataStoreConditionalTransitionPlan.create(mappedroot, successor, plan.sideEffects, plan.correlation)
    } yield effective

  private def _pg_map_conditional_root(connection: Connection,
    root: DataStoreConditionalRoot): Consequence[DataStoreConditionalRoot] =
    for {
      revision <- _pg_read_field(connection, root.collection, root.revisionField)
      changes <- _pg_map_record(connection, root.collection, root.changes)
      expected <- root.expectedFields.foldLeft(Consequence.success(Vector.empty[org.goldenport.cncf.datastore.DataStoreConditionalExpectedField])) { (result, field) =>
        result.flatMap(values => _pg_read_field(connection, root.collection, field.storageField).map(name => values :+ field.copy(storageField = name)))
      }
      mapped <- DataStoreConditionalRoot.create(root.componentOwner, root.collection, root.entryId,
        revision, Some(root.expectedRevision), expected, changes, root.nextRevision)
    } yield mapped

  private def _pg_prepare_mutation(connection: Connection,
    rootcollection: CollectionId, rootentry: EntryId, rootrecord: Record,
    effects: Vector[EntityVersionedSideEffect], successor: Option[DataStoreConditionalSuccessor] = None): Consequence[Unit] =
    if (!_postgresql) Consequence.unit else {
      val successorrecords = successor.toVector.flatMap {
        case create: DataStoreConditionalSuccessor.Create => Vector(create.collection -> create.record)
        case update: DataStoreConditionalSuccessor.Update => Vector(update.collection ->
          (update.root.changes ++ Record.dataAuto(update.revisionField -> update.root.nextRevision.value)))
        case _: DataStoreConditionalSuccessor.Bind => Vector.empty
      }
      val records = Vector(rootcollection -> rootrecord) ++ successorrecords ++ effects.collect {
        case create: EntityVersionedSideEffect.Create => create.collection -> create.record
        case save: EntityVersionedSideEffect.Save => save.collection -> save.record
      }
      val targets = Vector(rootcollection -> rootentry) ++ successor.toVector.map(value => value.collection -> value.entryId) ++
        effects.map(effect => effect.collection -> effect.entryId)
      for {
        _ <- _pg_admit_targets(connection, targets)
        _ <- _pg_prepare_records(connection, records)
        _ <- _pg_admit_targets(connection, targets)
      } yield ()
    }

  private def _execute_entity_create(connection: Connection, plan: EntityCreatePlan, addresses: Vector[SqlDataStore.EntityCreateAddress]): Consequence[EntityCreateResult] = {
    val root = if (_postgresql) plan.collection else CollectionId.Instance(addresses.head.table)
    def _guard_(): Consequence[Unit] = _exists(connection, root, plan.entryId).flatMap { exists =>
      if (exists) Consequence.DataStoreDuplicate(plan.entryId.print) else Consequence.unit
    }
    for {
      _ <- _guard_()
      _ <- plan.sideEffects.zip(addresses.tail).foldLeft(Consequence.unit) { case (result, (effect, address)) =>
        result.flatMap { _ => for {
          _ <- _guard_()
          _ <- create_EntityCheckpoint(plan, EntityCreateCheckpoint.BeforeSideWrite(effect))
          _ <- effect match {
            case _: EntityVersionedSideEffect.Create => EntityCreateSupport.unsupportedSideEffect
            case EntityVersionedSideEffect.Save(_, entry, record) =>
              if (_postgresql) _pg_record_columns(connection, effect.collection, record).flatMap(columns => _upsert(connection, effect.collection, entry, columns))
              else _create_record_columns(connection, address, record).flatMap(columns => _upsert(connection, CollectionId.Instance(address.table), entry, columns))
            case EntityVersionedSideEffect.Delete(_, entry) =>
              if (address.exists) _delete(connection, if (_postgresql) effect.collection else CollectionId.Instance(address.table), entry) else Consequence.unit
          }
        } yield () }
      }
      _ <- create_EntityCheckpoint(plan, EntityCreateCheckpoint.BeforeRootWrite)
      columns <- if (_postgresql) _pg_record_columns(connection, root, plan.record) else _create_record_columns(connection, addresses.head, plan.record)
      _ <- if (_postgresql) _pg_strict_insert(connection, root, plan.entryId, columns).flatMap { count =>
        if (count == 1) Consequence.unit else if (count == 0) Consequence.DataStoreDuplicate(plan.entryId.print)
        else EntityVersionedMutationFailure.providerFailure("Entity create affected an unexpected row count")
      } else _insert(connection, root, plan.entryId, columns).recoverWith { conclusion =>
        if (_is_create_unique_exception(conclusion))
          _select_conditional_root(connection, root, plan.entryId).flatMap {
            case Some(_) => Consequence.DataStoreDuplicate(plan.entryId.print)
            case None => Consequence.Failure(conclusion)
          }
        else Consequence.Failure(conclusion)
      }
      record <- Consequence {
        if (_postgresql) PostgreSqlDialectDriver._select_by_id_at_sql(_pg_table_sql(connection, root))
        else dialect.selectByIdSql(addresses.head.table)
      }.flatMap(sql => _select_with_sql(connection, plan.collection, plan.entryId, sql)).flatMap {
        case Some(value) => Consequence.success(value)
        case None => Consequence.DataStoreNotFound(plan.entryId.print)
      }
      admitted <- EntityCreateSupport.validateResult(plan, EntityCreateResult(record),
        name => if (exactOwnerCollection(plan.collection) && org.goldenport.cncf.entity.EntityOwnerReference.isField(name))
          org.goldenport.cncf.entity.EntityOwnerReference.field
          else if (_postgresql) _pg_read_field(connection, root, name).take
          else if (config.normalizeColumnNames) org.goldenport.record.RecordKeyNaming.toCanonicalCamelName(_column_name(name)) else name,
        value => EntityCreateSupport.scalar(_column_value(value)))
      _ <- create_EntityCheckpoint(plan, EntityCreateCheckpoint.BeforePublish)
    } yield admitted
  }

  private def _is_create_unique_exception(conclusion: Conclusion): Boolean = conclusion.getException.exists {
    case error: org.sqlite.SQLiteException =>
      (dialect eq SqliteDialectDriver) && Set("SQLITE_CONSTRAINT_PRIMARYKEY", "SQLITE_CONSTRAINT_UNIQUE").contains(error.getResultCode.name())
    case error: SQLException => (dialect eq MySqlDialectDriver) && error.getErrorCode == 1062 && error.getSQLState == "23000"
    case _ => false
  }

  private def _with_entity_create[A](source: DataSource, body: Connection => Consequence[A]): Consequence[A] = {
    var publicationstarted = false
    var transactionstarted = false
    var transactionfinished = false
    try {
      val connection = source.getConnection()
      try {
        val autocommit = connection.getAutoCommit
        try {
          connection.setAutoCommit(false)
          transactionstarted = true
          val outcome = try body(connection) catch {
            case NonFatal(error) => EntityVersionedMutationFailure.providerFailure[A](s"Entity create failed before publication: ${error.getClass.getName}")
          }
          outcome match {
            case success: Consequence.Success[A] =>
              publicationstarted = true
              val acknowledgement = try versioned_mutation_commit(connection) catch {
                case NonFatal(_) => EntityVersionedMutationFailure.transactionIndeterminate[Unit]("Entity create commit acknowledgement escaped")
              }
              acknowledgement match {
                case _: Consequence.Success[?] => transactionfinished = true; success
                case Consequence.Failure(conclusion) => _rollback_versioned_mutation(connection, conclusion, () => transactionfinished = true)
                case null => _rollback_versioned_mutation(connection,
                  EntityVersionedMutationFailure.transactionIndeterminate[A]("Entity create commit acknowledgement is missing").conclusion,
                  () => transactionfinished = true)
              }
            case Consequence.Failure(conclusion) =>
              _rollback_versioned_mutation(connection, EntityVersionedMutationFailure.normalizeProvider[A](conclusion).conclusion,
                () => transactionfinished = true)
            case null => _rollback_versioned_mutation(connection,
              EntityVersionedMutationFailure.providerFailure[A]("Entity create returned no precommit outcome").conclusion,
              () => transactionfinished = true)
          }
        } finally {
          if (transactionstarted && !transactionfinished) _discard_conditional_connection(connection)
          else _restore_conditional_connection(connection, autocommit)
        }
      } finally _close_conditional_connection(connection)
    } catch {
      case NonFatal(error) =>
        if (publicationstarted) EntityVersionedMutationFailure.transactionIndeterminate(s"Entity create publication acknowledgement is unknown: ${error.getClass.getName}")
        else EntityVersionedMutationFailure.providerFailure(s"Entity create transaction could not start: ${error.getClass.getName}")
    }
  }

  def create(
    collection: CollectionId,
    id: EntryId,
    record: Record
  )(using ctx: ExecutionContext): Consequence[Unit] =
    _with_connection { conn =>
      val cols = _record_columns(record)
      for {
        _ <- _guard_exact_owner_write(collection, id, record)
        _ <- _ensure_table(conn, collection, cols)
        exists <- _exists(conn, collection, id)
        _ <- if (exists) Consequence.DataStoreDuplicate(id.print) else _insert(conn, collection, id, cols)
      } yield ()
    }

  def load(
    collection: CollectionId,
    id: EntryId
  )(using ctx: ExecutionContext): Consequence[Option[Record]] =
    _with_connection { conn =>
      _table_exists(conn, collection).flatMap { exists =>
        if (exists)
          _select(conn, collection, id)
        else
          Consequence.success(None)
      }
    }

  def save(
    collection: CollectionId,
    id: EntryId,
    record: Record
  )(using ctx: ExecutionContext): Consequence[Unit] =
    _with_connection { conn =>
      val cols = _record_columns(record)
      for {
        _ <- _guard_exact_owner_write(collection, id, record, ownerMutation = true)
        _ <- _ensure_table(conn, collection, cols)
        _ <- _upsert(conn, collection, id, cols)
      } yield ()
    }

  def update(
    collection: CollectionId,
    id: EntryId,
    changes: Record
  )(using ctx: ExecutionContext): Consequence[Unit] =
    _with_connection { conn =>
      val cols = _record_columns(changes)
      for {
        _ <- _guard_exact_owner_write(collection, id, changes, ownerMutation = true)
        _ <- _ensure_table(conn, collection, cols)
        exists <- _exists(conn, collection, id)
        _ <- if (exists) _update(conn, collection, id, cols) else Consequence.DataStoreNotFound(id.print)
      } yield ()
    }

  def delete(
    collection: CollectionId,
    id: EntryId
  )(using ctx: ExecutionContext): Consequence[Unit] =
    _with_connection { conn =>
      _table_exists(conn, collection).flatMap { exists =>
        if (exists) _delete(conn, collection, id) else Consequence.unit
      }
    }

  def search(
    collection: CollectionId,
    directive: QueryDirective
  ): Consequence[SearchResult] =
    directive.query match {
      case Query.Empty | Query.Expr(_) =>
        _with_connection { conn =>
          _table_exists(conn, collection).flatMap { exists =>
            if (exists)
              _search_empty(conn, collection, directive)
            else
              Consequence.success(SearchResult(Vector.empty, ResultRange.Exact, None))
          }
        }
    }

  /** Existing dispatch-owned SQLite only. Schema inspection is read-only; this
    * path never invokes ordinary search or its schema-creation helpers.
    */
  override private[cncf] def readCommittedEventHistoryC(
    collection: CollectionId,
    query: ManagedEventHistory.Query
  ): Consequence[Vector[Record]] =
    if (!(dialect eq SqliteDialectDriver) || _managed_borrow_resource.isEmpty ||
        _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Event history requires a borrowed managed SQLite resource")
    else if (collection == null || !collection.isInstanceOf[CollectionId.EntityStore])
      Consequence.configurationInvalid("Event history requires its declared entity collection")
    else ManagedEventHistory.directiveC(query).flatMap { directive =>
      _with_connection { connection =>
        SqlDataStore.readSnapshotC(connection) { for {
            _ <- _event_history_schema_c(connection, collection)
            activated <- _select(connection, collection, _legacy_migration_activation_id)
            _ <- if (activated.isEmpty) Consequence.unit
              else Consequence.stateConflict("Legacy event history was migrated; rebaseline against the active owner stream")
            rows <- _read_event_history_c(connection, collection, directive, query.limit + 1)
          } yield rows }
      }
    }

  private def _event_history_schema_c(connection: Connection, collection: CollectionId): Consequence[Unit] =
    _create_query(connection, dialect.tableColumnsSql(_table_name(collection)), Vector.empty) { rows =>
      val columns = Vector.newBuilder[(String, String)]
      while (rows.next()) columns += ((rows.getString("name"), rows.getString("type")))
      columns.result()
    }.flatMap { columns =>
      val schema = columns.toMap
      val numeric = schema.get(_column_name(EventHistoryCorrelation.sequenceField))
        .exists(value => value != null && value.toUpperCase(java.util.Locale.ROOT).contains("INT"))
      if (_event_history_columns.forall(name => schema.contains(_column_name(name))) && numeric)
        Consequence.unit
      else Consequence.dataStoreUnavailable("Event history projection schema is unavailable or nonnumeric")
    }

  private def _read_event_history_c(connection: Connection, collection: CollectionId,
    directive: QueryDirective, maximum: Int): Consequence[Vector[Record]] =
    Consequence {
      val sql = _search_sql(collection, directive)
      val statement = _prepare_statement(connection, sql.sql)
      try {
        _bind(statement, sql.params)
        val rows = statement.executeQuery()
        try {
          val records = Vector.newBuilder[Record]
          var count = 0
          var status: Consequence[Unit] = Consequence.unit
          while (status.isSuccess && rows.next()) {
            if (count >= maximum)
              status = Consequence.stateConflict("Event history provider exceeded its source bound")
            else status = Consequence {
              Record(_event_history_columns.flatMap { name =>
                Option(rows.getObject(_column_name(name))).map(value => Field(name, Field.Value.Single(value)))
              })
            }.map { record =>
              records += record
              count += 1
              ()
            }
          }
          status.map(_ => records.result())
        } finally rows.close()
      } finally statement.close()
    }.flatMap(identity)

  override def count(
    collection: CollectionId,
    directive: QueryDirective
  ): Consequence[Int] =
    directive.query match {
      case Query.Empty | Query.Expr(_) =>
        _with_connection { conn =>
          _table_exists(conn, collection).flatMap { exists =>
            if (exists)
              _count(conn, collection, directive)
            else
              Consequence.success(0)
          }
        }
    }

  override def totalCountCapability(collection: CollectionId): TotalCountCapability =
    TotalCountCapability.Supported

  override def mutateEntityDirect(
    plan: EntityDirectMutationPlan
  )(using
    ctx: ExecutionContext
  ): Consequence[EntityMutationProviderResult] =
    EntityNativeMutationSupport
      .validate(plan)
      .flatMap(_ =>
        _validate_native_mutation_columns(
          plan.revisionField,
          plan.changes
        )
      )
      .flatMap { _ =>
        (for {
          _ <- _guard_exact_owner_write(plan.collection, plan.entryId, plan.changes, ownerMutation = true)
          _ <- _prepare_native_mutation_schema(
            plan.collection,
            plan.entryId,
            plan.revisionField,
            plan.changes,
            plan.exclusionGuards
          )
          result <-
            _with_versioned_mutation { connection =>
              _mutate_entity_direct(connection, plan)
            }
        } yield result).recoverWithReplacingConclusion(
          EntityVersionedMutationFailure.normalizeProvider
        )
      }

  override def compareAndSetEntity(
    plan: EntityCompareAndSetMutationPlan
  )(using
    ctx: ExecutionContext
  ): Consequence[EntityMutationProviderResult] =
    EntityNativeMutationSupport
      .validate(plan)
      .flatMap(_ =>
        _validate_native_mutation_columns(
          plan.revisionField,
          plan.changes
        )
      )
      .flatMap { _ =>
        (for {
          _ <- _guard_exact_owner_write(plan.collection, plan.entryId, plan.changes, ownerMutation = true)
          _ <- _prepare_native_mutation_schema(
            plan.collection,
            plan.entryId,
            plan.revisionField,
            plan.changes,
            plan.exclusionGuards
          )
          result <-
            _with_versioned_mutation { connection =>
              _compare_and_set_entity(connection, plan)
            }
        } yield result).recoverWithReplacingConclusion(
          EntityVersionedMutationFailure.normalizeProvider
        )
      }

  override def compareAndDeleteEntity(
    plan: EntityCompareAndDeletePlan
  )(using ctx: ExecutionContext): Consequence[EntityCompareAndDeleteResult] =
    EntityObservedDeleteSupport.validate(plan).flatMap { _ =>
      val changes = plan.rootMutation match {
        case EntityDeleteRootMutation.Physical => Record.empty
        case EntityDeleteRootMutation.Logical(patch) => patch
      }
      (for {
        _ <- EntityObservedDeleteSupport.requireCapabilities(
          entityMutationProviderCapabilities, plan.sideEffects.nonEmpty
        )
        _ <- _guard_exact_owner_write(plan.collection, plan.entryId, changes, ownerMutation = true)
        _ <- _guard_exact_owner_effects(plan.sideEffects)
        _ <- _validate_native_mutation_columns(plan.revisionField, changes)
        _ <-
          if (_record_columns(changes).exists(_._1 == "id"))
            Consequence.argumentPolicyViolation(
              "rootMutation.changes", "framework-managed-identity",
              "patch without normalized id column", "id"
            )
          else Consequence.unit
        _ <- _prepare_native_mutation_schema(
          plan.collection, plan.entryId, plan.revisionField, changes, plan.exclusionGuards
        )
        result <- _with_versioned_mutation(connection =>
          _compare_and_delete_entity(connection, plan, changes)
        )
      } yield result).recoverWithReplacingConclusion(EntityVersionedMutationFailure.normalizeProvider)
    }

  def mutateVersionedEntity(
    plan: EntityVersionedMutationPlan
  )(using
    ctx: ExecutionContext
  ): Consequence[EntityVersionedMutationResult] =
    EntityVersionedMutationSupport
      .validate(plan)
      .flatMap { _ =>
        val rootRecord = plan.rootMutation match {
          case EntityVersionedRootMutation.Replace(record) => record
          case EntityVersionedRootMutation.Patch(changes) => changes
        }
        (for {
          _ <- _guard_exact_owner_write(plan.collection, plan.entryId, rootRecord, ownerMutation = true)
          _ <- _guard_exact_owner_effects(plan.sideEffects)
          _ <- _prepare_versioned_mutation_schema(plan)
          result <-
            _with_versioned_mutation { connection =>
              _versioned_mutation(connection, plan)
            }
        } yield result).recoverWithReplacingConclusion(
          EntityVersionedMutationFailure.normalizeProvider
        )
      }

  def conditionalTransition(
    plan: DataStoreConditionalTransitionPlan
  )(using
    ctx: ExecutionContext
  ): Consequence[DataStoreConditionalTransitionResult] =
    EntityConditionalTransitionSupport
      .validate(plan)
      .flatMap { admitted =>
        (for {
          _ <- _guard_exact_owner_write(admitted.root.collection, admitted.root.entryId, admitted.root.changes, ownerMutation = true)
          _ <- admitted.successor match {
            case DataStoreConditionalSuccessor.Create(_, collection, id, _, record) => _guard_exact_owner_write(collection, id, record)
            case DataStoreConditionalSuccessor.Update(root) => _guard_exact_owner_write(root.collection, root.entryId, root.changes, ownerMutation = true)
            case _ => Consequence.unit
          }
          _ <- _guard_exact_owner_effects(admitted.sideEffects)
          _ <- _prepare_conditional_transition_schema(admitted)
          result <-
            _with_conditional_transition { conn =>
              _conditional_transition(conn, admitted)
            }
        } yield result).recoverWithReplacingConclusion(
          DataStoreConditionalTransitionFailure.normalizeProvider
        )
      }

  /** Internal SQLite staging candidate; no production host capability opt-in.
    * Cross-owner remains denied until managed authority/atomicity is admitted.
    */
  private[datastore] def conditionalMultiGuardAcknowledgedSameOwner(
    plan: DataStoreConditionalMultiGuardPlan
  )(using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] =
    _conditional_multi_guard_acknowledged(plan, None)

  private[datastore] def conditionalMultiGuardAcknowledgedManaged(
    invocation: DataStoreSpace.MultiGuardInvocation
  )(using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] =
    if (invocation == null || _managed_borrow_resource.isEmpty || _managed_borrow_admission.isEmpty)
      Consequence.configurationInvalid("Managed multi-guard host invocation is required")
    else invocation.validateProviderC(this).flatMap { _ =>
      _conditional_multi_guard_acknowledged(invocation.plan, Some(invocation))
    }

  private def _conditional_multi_guard_authority(
    invocation: Option[DataStoreSpace.MultiGuardInvocation]
  ): Consequence[Unit] = invocation.fold(Consequence.unit)(_.validateProviderC(this))

  private[datastore] def commitTransientEventsManagedC(inv: DataStoreSpace.TransientEventInvocation)
      (using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] = for {
    _ <- inv.validateProviderC(this)
    _ <- if (dialect.name == SqliteDialectDriver.name) Consequence.unit
      else Consequence.operationInvalid("transient-event-native-transaction")
    transition = inv.nativeTransition
    changes = Vector(transition.root.changes) ++ inv.localGuards.map(_.changes) ++
      transition.sideEffects.collect { case c: EntityVersionedSideEffect.Create => c.record } ++ (transition.successor match {
      case update: DataStoreConditionalSuccessor.Update => Vector(update.root.changes)
      case create: DataStoreConditionalSuccessor.Create => Vector(create.record)
      case _ => Vector.empty
    })
    _ <- if (changes.forall(record => !record.fields.exists(_.key == "id"))) Consequence.unit
      else Consequence.configurationInvalid("Transient completion reserves physical id")
    result <- _with_conditional_transition { connection => for {
      _ <- inv.validateProviderC(this)
      existing <- _required_record(connection, transition.root.collection, transition.root.entryId)
      matched <- EntityConditionalTransitionSupport.rootMatches(existing, transition.root)
      result <- if (!matched) Consequence.success(DataStoreMultiGuardAcknowledgement.NotMatched(existing))
        else for {
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.GuardAdmitted)
          _ <- inv.validateProviderC(this)
          _ <- _prepare_conditional_successor(connection, transition.successor)
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.SuccessorPrepared)
          _ <- inv.validateProviderC(this)
          _ <- _update_root_record(connection, transition.root)
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.RootPrepared)
          _ <- inv.validateProviderC(this)
          _ <- _apply_completion_local_guards_c(connection, inv.localGuards)
          _ <- _apply_conditional_side_effects(connection, transition.sideEffects)
          records <- _transient_event_records_c(connection, inv)
          _ <- inv.validateReadbackC(records)
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.BeforePublish)
          _ <- inv.validateProviderC(this)
        } yield DataStoreMultiGuardAcknowledgement.Committed(records)
      _ <- inv.validateProviderC(this)
    } yield result }
  } yield result

  private def _transient_event_records_c(connection: Connection, inv: DataStoreSpace.TransientEventInvocation):
      Consequence[Vector[DataStoreMultiGuardRecord]] =
    inv.targets.foldLeft(Consequence.success(Vector.empty[DataStoreMultiGuardRecord])) { case (acc, (collection, id)) => for {
      rows <- acc
      _ <- inv.validateProviderC(this)
      record <- _multi_guard_logical_record(connection, collection, id)
    } yield rows :+ DataStoreMultiGuardRecord(collection, id, record) }

  private[datastore] def readbackTransientEventsManagedC(inv: DataStoreSpace.TransientEventInvocation)
      (using ExecutionContext): Consequence[Vector[DataStoreMultiGuardRecord]] =
    inv.validateProviderC(this).flatMap { _ => _with_connection { connection =>
      val autoCommit = connection.getAutoCommit
      connection.setAutoCommit(false)
      try _transient_event_records_c(connection, inv)
      finally {
        try connection.rollback()
        finally connection.setAutoCommit(autoCommit)
      }
    }}

  private[datastore] def commitRetainedEventsManagedC(inv: DataStoreSpace.RetainedEventInvocation)
      (using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] = for {
    _ <- inv.validateProviderC(this)
    _ <- if (dialect.name == SqliteDialectDriver.name) Consequence.unit
      else Consequence.operationInvalid("retained-event-native-transaction")
    transition = inv.nativeTransition
    changes = Vector(transition.root.changes) ++ inv.localGuards.map(_.changes) ++
      transition.sideEffects.collect { case c: EntityVersionedSideEffect.Create => c.record } ++ (transition.successor match {
      case update: DataStoreConditionalSuccessor.Update => Vector(update.root.changes)
      case create: DataStoreConditionalSuccessor.Create => Vector(create.record)
      case _ => Vector.empty
    })
    _ <- if (changes.forall(record => !record.fields.exists(_.key == "id"))) Consequence.unit
      else Consequence.configurationInvalid("Retained completion reserves physical id")
    result <- _with_conditional_transition { connection => for {
      _ <- inv.validateProviderC(this)
      _ <- _validate_prepared_observations_c(connection, inv.preparation)
      existing <- _required_record(connection, transition.root.collection, transition.root.entryId)
      matched <- EntityConditionalTransitionSupport.rootMatches(existing, transition.root)
      result <- if (!matched) Consequence.success(DataStoreMultiGuardAcknowledgement.NotMatched(existing))
        else for {
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.GuardAdmitted)
          _ <- inv.validateProviderC(this)
          _ <- _prepare_conditional_successor(connection, transition.successor)
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.SuccessorPrepared)
          _ <- inv.validateProviderC(this)
          _ <- _update_root_record(connection, transition.root)
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.RootPrepared)
          _ <- inv.validateProviderC(this)
          _ <- _apply_completion_local_guards_c(connection, inv.localGuards)
          _ <- _apply_conditional_side_effects(connection, transition.sideEffects)
          records <- _retained_event_records_c(connection, inv)
          _ <- inv.validateReadbackC(records)
          _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.BeforePublish)
          _ <- inv.validateProviderC(this)
        } yield DataStoreMultiGuardAcknowledgement.Committed(records)
      _ <- inv.validateProviderC(this)
    } yield result }
  } yield result

  private def _retained_event_records_c(connection: Connection, inv: DataStoreSpace.RetainedEventInvocation):
      Consequence[Vector[DataStoreMultiGuardRecord]] = inv.targetsC.flatMap { targets =>
    targets.foldLeft(Consequence.success(Vector.empty[DataStoreMultiGuardRecord])) { case (acc, (collection, id)) => for {
      records <- acc
      _ <- inv.validateProviderC(this)
      record <- _multi_guard_logical_record(connection, collection, id)
    } yield records :+ DataStoreMultiGuardRecord(collection, id, record) }
  }

  /** Local intents share the already-open native write connection. No second
    * commit, schema preflight, executable callback or EventStore cursor write.
    */
  private def _apply_completion_local_guards_c(connection: Connection,
      guards: Vector[DataStoreConditionalRoot]): Consequence[Unit] =
    guards.foldLeft(Consequence.unit) { (acc, guard) => acc.flatMap { _ => for {
      current <- _required_record(connection, guard.collection, guard.entryId)
      matched <- EntityConditionalTransitionSupport.rootMatches(current, guard)
      _ <- if (matched) _update_root_record(connection, guard)
        else Consequence.operationConflict("local-completion", Vector(Descriptor.Facet.Reason("local-guard-conflict")))
    } yield () }}

  private[datastore] def readbackRetainedEventsManagedC(inv: DataStoreSpace.RetainedEventInvocation)
      (using ExecutionContext): Consequence[Vector[DataStoreMultiGuardRecord]] =
    inv.validateProviderC(this).flatMap { _ => _with_connection { connection =>
      val autoCommit = connection.getAutoCommit
      connection.setAutoCommit(false)
      try _retained_event_records_c(connection, inv)
      finally {
        try connection.rollback()
        finally connection.setAutoCommit(autoCommit)
      }
    }}

  private def _conditional_multi_guard_acknowledged(
    plan: DataStoreConditionalMultiGuardPlan,
    invocation: Option[DataStoreSpace.MultiGuardInvocation]
  )(using ExecutionContext): Consequence[DataStoreMultiGuardAcknowledgement] =
    for {
      admitted <- DataStoreConditionalMultiGuardPlan.validate(plan)
      _ <- if (dialect.name == SqliteDialectDriver.name &&
        (invocation.isDefined || admitted.additionalGuards.forall(_.componentOwner == admitted.scope.workflowOwner)))
        Consequence.unit
      else Consequence.operationInvalid("entity-conditional-multi-guard")
      _ <- _conditional_multi_guard_authority(invocation)
      _ <- if ((Vector(admitted.transition.root.changes) ++
        admitted.additionalGuards.map(_.changes) ++
        (admitted.transition.successor match {
          case update: DataStoreConditionalSuccessor.Update => Vector(update.root.changes)
          case create: DataStoreConditionalSuccessor.Create => Vector(create.record)
          case _ => Vector.empty
        }) ++ admitted.transition.sideEffects.collect {
          case effect: EntityVersionedSideEffect.Create => effect.record
        }).forall(record => !record.fields.exists(_.key == "id"))) Consequence.unit
      else Consequence.configurationInvalid("SQLite multi-guard reserves the physical id column")
      // SQLite schema expansion belongs to the same write transaction as the
      // guarded records; no preflight DDL may survive a rejected proposal.
      result <- _with_conditional_transition { connection =>
        for {
          _ <- _conditional_multi_guard_authority(invocation)
          _ <- admitted.additionalGuards.map(_.collection).distinct.foldLeft(Consequence.unit) { (result, collection) =>
            result.flatMap(_ => _select(connection, collection, _legacy_migration_fence_id)).flatMap {
              case None => Consequence.unit
              case Some(_) => Consequence.stateConflict("Guarded event stream is fenced for migration")
            }
          }
          _ <- invocation.flatMap(_.preparation) match {
            case None => Consequence.unit
            case Some(prepared) => _validate_prepared_observations_c(connection, prepared)
          }
          existing <- _required_record(connection, admitted.transition.root.collection,
            admitted.transition.root.entryId)
          matches <- EntityConditionalTransitionSupport.rootMatches(existing, admitted.transition.root)
          result <- if (!matches)
            Consequence.success(DataStoreMultiGuardAcknowledgement.NotMatched(existing))
          else for {
            _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.GuardAdmitted)
            _ <- _conditional_multi_guard_authority(invocation)
            _ <- _prepare_conditional_successor(connection, admitted.transition.successor)
            _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.SuccessorPrepared)
            _ <- _update_root_record(connection, admitted.transition.root)
            _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.RootPrepared)
            _ <- admitted.additionalGuards.foldLeft(Consequence.unit) { (result, guard) =>
              result.flatMap { _ => for {
                current <- _required_record(connection, guard.collection, guard.entryId)
                matched <- EntityConditionalTransitionSupport.rootMatches(current, guard)
                _ <- if (matched) _update_root_record(connection, guard)
                  else Consequence.operationConflict("entity-conditional-multi-guard", Vector(
                    Descriptor.Facet.Reason("additional-guard-conflict"),
                    Descriptor.Facet.Policy("entity.conditional-multi-guard")))
              } yield () }
            }
            _ <- _apply_conditional_side_effects(connection, admitted.transition.sideEffects)
            // Capture exact transaction post-images before native commit, never by later loads.
            records <- _multi_guard_records(connection, admitted)
            retained <- invocation.fold(Consequence.success(Vector.empty[DataStoreMultiGuardRecord]))(_.retainedC)
            actualRetained <- retained.foldLeft(Consequence.success(Vector.empty[DataStoreMultiGuardRecord])) {
              case (acc, expected) => for {
                rows <- acc
                actual <- _multi_guard_logical_record(connection, expected.collection, expected.entryId)
              } yield rows :+ DataStoreMultiGuardRecord(expected.collection, expected.entryId, actual)
            }
            _ <- conditional_transition_checkpoint(DataStoreConditionalTransitionCheckpoint.BeforePublish)
            _ <- _conditional_multi_guard_authority(invocation)
          } yield DataStoreMultiGuardAcknowledgement.Committed(records ++ actualRetained)
          _ <- _conditional_multi_guard_authority(invocation)
        } yield result
      }
    } yield result

  /** One connection and native read transaction for all admitted targets.
    * Ending this read-only snapshot does not invoke the write-commit hook.
    */
  private[datastore] def readbackMultiGuardSnapshotC(
    invocation: DataStoreSpace.MultiGuardInvocation
  )(using ExecutionContext): Consequence[Vector[DataStoreMultiGuardRecord]] =
    if (invocation == null) Consequence.configurationInvalid("Multi-guard invocation is missing")
    else invocation.validateProviderC(this).flatMap { _ =>
      _with_connection { connection =>
        val autoCommit = connection.getAutoCommit
        connection.setAutoCommit(false)
        try invocation.readbackTargetsC.flatMap(_.foldLeft(Consequence.success(Vector.empty[DataStoreMultiGuardRecord])) {
            case (result, (collection, entryId)) => for {
              records <- result
              _ <- invocation.validateProviderC(this)
              record <- _multi_guard_logical_record(connection, collection, entryId)
            } yield records :+ DataStoreMultiGuardRecord(collection, entryId, record)
          })
        finally {
          try connection.rollback()
          finally connection.setAutoCommit(autoCommit)
        }
      }
    }

  /** Runs on the SAME write connection, before root/successor staging or DDL.
    * Every explicit absence and retained closure fact is rechecked; no retry.
    */
  private def _validate_prepared_observations_c(connection: Connection,
      prepared: org.goldenport.cncf.datastore.ManagedEventPreparation): Consequence[Unit] = for {
    _ <- prepared.validateProviderC(this)
    expected <- prepared.recordsC
    _ <- expected.headOption match {
      case Some((cursor, _)) => _select(connection, cursor.collection, _legacy_migration_fence_id).flatMap {
        case None => Consequence.unit
        case Some(_) => Consequence.stateConflict("Legacy event stream is fenced for migration")
      }
      case None => Consequence.stateConflict("Prepared event cursor is missing")
    }
    actual <- expected.foldLeft(Consequence.success(Vector.empty[(DataStoreObservationTarget, Option[Record])])) {
      case (acc, (target, _)) => for {
        rows <- acc
        _ <- prepared.validateProviderC(this)
        exists <- _table_exists(connection, target.collection)
        _ <- if (exists) Consequence.unit else Consequence.stateConflict("Prepared observation collection is missing")
        physical <- _select(connection, target.collection, target.entryId)
        logical <- physical match {
          case Some(record) if record.fields.count(_.key == "id") == 1 &&
              record.getString("id").contains(target.entryId.print) && record.fields.map(_.key).distinct.size == record.fields.size =>
            Consequence.success(Some(Record(record.fields.filterNot(_.key == "id").sortBy(_.key))))
          case Some(_) => Consequence.stateConflict("Prepared observation physical identity or fields differ")
          case None => Consequence.success(None)
        }
      } yield rows :+ (target -> logical)
    }
    _ <- prepared.validateObservedC(actual)
    _ <- prepared.validateProviderC(this)
  } yield ()

  /** Fixed targets only. Missing tables are not evidence of row absence. */
  private[datastore] def observeDeclaredSnapshotC(invocation: DataStoreSpace.ObservationInvocation)
      (using ExecutionContext): Consequence[Vector[(DataStoreObservationTarget, Option[Record])]] =
    invocation.validateProviderC(this).flatMap { _ => _with_connection { connection =>
      val autoCommit = connection.getAutoCommit
      connection.setAutoCommit(false)
      def readTargets(targets: Vector[DataStoreObservationTarget],
          previous: Vector[(DataStoreObservationTarget, Option[Record])]):
          Consequence[Vector[(DataStoreObservationTarget, Option[Record])]] =
        invocation.validateTargetsC((previous.map(_._1) ++ targets).distinct).flatMap { _ =>
          targets.filterNot(t => previous.exists(_._1 == t)).foldLeft(
        Consequence.success(previous)) { (acc, target) =>
        for {
          rows <- acc
          _ <- invocation.validateProviderC(this)
          exists <- _table_exists(connection, target.collection)
          _ <- if (exists) Consequence.unit
            else Consequence.configurationInvalid("Observation collection is not provisioned")
          physical <- _select(connection, target.collection, target.entryId)
          logical <- physical match {
            case Some(record) if record.fields.count(_.key == "id") == 1 &&
                record.getString("id").contains(target.entryId.print) &&
                record.fields.map(_.key).distinct.size == record.fields.size =>
              Consequence.success(Some(Record(record.fields.filterNot(_.key == "id").sortBy(_.key))))
            case Some(_) => Consequence.configurationInvalid("Observation physical identity or fields differ")
            case None if target == invocation.targets.head =>
              Consequence.stateConflict("Observation cursor is missing")
            case None => Consequence.success(None)
          }
        } yield rows :+ (target -> logical)
      }}
      try for {
        initial <- readTargets(invocation.targets, Vector.empty)
        complete <- invocation.eventRequest match {
          case None => Consequence.success(initial)
          case Some(request) => for {
            refs <- request.referencedTargetsC(initial)
            referenced <- readTargets(refs, initial)
            intrinsic <- request.intrinsicTargetsC(referenced)
            closed <- readTargets(intrinsic, referenced)
          } yield closed
        }
      } yield complete
      finally {
        try connection.rollback()
        finally connection.setAutoCommit(autoCommit)
      }
    }}

  private def _multi_guard_records(
    connection: Connection,
    plan: DataStoreConditionalMultiGuardPlan
  ): Consequence[Vector[DataStoreMultiGuardRecord]] =
    DataStoreMultiGuardReadback.targets(plan)
      .foldLeft(Consequence.success(Vector.empty[DataStoreMultiGuardRecord])) {
        case (result, (collection, entryId)) => for {
          records <- result
          record <- _multi_guard_logical_record(connection, collection, entryId)
        } yield records :+ DataStoreMultiGuardRecord(collection, entryId, record)
      }

  /** Exact physical identity is checked, then removed from the logical record.
    * This reserved-column adapter does not drop arbitrary fields or values.
    */
  private def _multi_guard_logical_record(
    connection: Connection,
    collection: CollectionId,
    entryId: EntryId
  ): Consequence[Record] =
    _required_record(connection, collection, entryId).flatMap { record =>
      val ids = record.fields.filter(_.key == "id")
      if (ids.size == 1 && record.getString("id").contains(entryId.print))
        Consequence.success(Record(record.fields.filterNot(_.key == "id").sortBy(_.key)))
      else Consequence.configurationInvalid("SQLite multi-guard physical record identity differs")
    }

  def debugSearchSql(
    collection: CollectionId,
    directive: QueryDirective
  ): SqlDataStore.SqlStatement =
    _search_sql(collection, directive)

  def debugCountSql(
    collection: CollectionId,
    directive: QueryDirective
  ): SqlDataStore.SqlStatement =
    _count_sql(collection, directive)

  def prepare(tx: TransactionContext): PrepareResult =
    record_prepare(recorder)

  def commit(tx: TransactionContext): Unit =
    record_commit(recorder)

  def abort(tx: TransactionContext): Unit =
    record_abort(recorder)

  protected def conditional_transition_checkpoint(
    checkpoint: DataStoreConditionalTransitionCheckpoint
  ): Consequence[Unit] =
    Consequence.unit

  protected def versioned_mutation_checkpoint(
    checkpoint: EntityVersionedMutationCheckpoint
  ): Consequence[Unit] =
    Consequence.unit

  protected def sql_statement(
    sql: String
  ): Unit = ()

  protected def versioned_mutation_commit(
    connection: Connection
  ): Consequence[Unit] =
    try {
      connection.commit()
      Consequence.unit
    } catch {
      case e: Throwable =>
        EntityVersionedMutationFailure.transactionIndeterminate(
          s"Versioned mutation commit outcome is indeterminate: ${e.getClass.getName}"
        )
    }

  protected def conditional_transition_commit(
    connection: Connection
  ): Consequence[Unit] =
    try {
      connection.commit()
      Consequence.unit
    } catch {
      case e: Throwable =>
        DataStoreConditionalTransitionFailure.transactionIndeterminate(
          s"Conditional transition commit outcome is indeterminate: ${e.getClass.getName}"
        )
    }

  private def _with_conditional_transition[A](
    body: Connection => Consequence[A]
  ): Consequence[A] =
    _with_managed_datasource(source => _with_conditional_transition(source, body))

  private def _with_conditional_transition[A](
    source: DataSource,
    body: Connection => Consequence[A]
  ): Consequence[A] = {
    var transactionstarted = false
    var publicationstarted = false
    var transactionfinished = false
    try {
      val connection = source.getConnection()
      try {
        val autocommit = connection.getAutoCommit
        try {
          connection.setAutoCommit(false)
          transactionstarted = true
          val result =
            try body(connection)
            catch {
              case e: Throwable =>
                DataStoreConditionalTransitionFailure.providerFailure(
                  s"Conditional transition provider failed: ${e.getClass.getName}"
                )
            }
          result match {
            case success: Consequence.Success[A] =>
              publicationstarted = true
              val acknowledgement = try conditional_transition_commit(connection) catch {
                case error: Throwable => DataStoreConditionalTransitionFailure.transactionIndeterminate[Unit](
                  s"Conditional transition commit acknowledgement escaped: ${error.getClass.getName}")
              }
              acknowledgement match {
                case _: Consequence.Success[?] =>
                  transactionfinished = true
                  success
                case Consequence.Failure(conclusion) =>
                  _rollback_conditional_transition(connection, conclusion, () => transactionfinished = true)
                case null =>
                  _rollback_conditional_transition(connection,
                    DataStoreConditionalTransitionFailure.transactionIndeterminate[A]("Conditional transition commit acknowledgement is missing").conclusion,
                    () => transactionfinished = true)
              }
            case Consequence.Failure(conclusion) =>
              val normalized =
                DataStoreConditionalTransitionFailure
                  .normalizeProvider[A](conclusion)
              _rollback_conditional_transition(
                connection,
                normalized.conclusion,
                () => transactionfinished = true
              )
            case null =>
              _rollback_conditional_transition(connection,
                DataStoreConditionalTransitionFailure.providerFailure[A]("Conditional transition returned no precommit outcome").conclusion,
                () => transactionfinished = true)
          }
        } finally {
          if (transactionstarted && !transactionfinished) _discard_conditional_connection(connection)
          else _restore_conditional_connection(connection, autocommit)
        }
      } finally {
        _close_conditional_connection(connection)
      }
    } catch {
      case e: Throwable =>
        if (publicationstarted) DataStoreConditionalTransitionFailure.transactionIndeterminate(
          s"Conditional transition publication acknowledgement is unknown: ${e.getClass.getName}")
        else DataStoreConditionalTransitionFailure.providerFailure(
          s"Conditional transition transaction could not start: ${e.getClass.getName}")
    }
  }

  private def _with_versioned_mutation[A](
    body: Connection => Consequence[A]
  ): Consequence[A] =
    _with_managed_datasource(source => _with_versioned_mutation(source, body))

  private def _with_versioned_mutation[A](
    source: DataSource,
    body: Connection => Consequence[A]
  ): Consequence[A] = {
    var transactionstarted = false
    var publicationstarted = false
    var transactionfinished = false
    try {
      val connection = source.getConnection()
      try {
        val autocommit = connection.getAutoCommit
        try {
          connection.setAutoCommit(false)
          transactionstarted = true
          val result =
            try body(connection)
            catch {
              case e: Throwable =>
                EntityVersionedMutationFailure.providerFailure(
                  s"Versioned mutation provider failed: ${e.getClass.getName}"
                )
            }
          result match {
            case success: Consequence.Success[A] =>
              publicationstarted = true
              val acknowledgement = try versioned_mutation_commit(connection) catch {
                case error: Throwable => EntityVersionedMutationFailure.transactionIndeterminate[Unit](
                  s"Versioned mutation commit acknowledgement escaped: ${error.getClass.getName}")
              }
              acknowledgement match {
                case _: Consequence.Success[?] =>
                  transactionfinished = true
                  success
                case Consequence.Failure(conclusion) =>
                  _rollback_versioned_mutation(connection, conclusion, () => transactionfinished = true)
                case null =>
                  _rollback_versioned_mutation(connection,
                    EntityVersionedMutationFailure.transactionIndeterminate[A]("Versioned mutation commit acknowledgement is missing").conclusion,
                    () => transactionfinished = true)
              }
            case Consequence.Failure(conclusion) =>
              val normalized =
                EntityVersionedMutationFailure
                  .normalizeProvider[A](conclusion)
              _rollback_versioned_mutation(
                connection,
                normalized.conclusion,
                () => transactionfinished = true
              )
            case null =>
              _rollback_versioned_mutation(connection,
                EntityVersionedMutationFailure.providerFailure[A]("Versioned mutation returned no precommit outcome").conclusion,
                () => transactionfinished = true)
          }
        } finally {
          if (transactionstarted && !transactionfinished) _discard_conditional_connection(connection)
          else _restore_conditional_connection(connection, autocommit)
        }
      } finally {
        _close_conditional_connection(connection)
      }
    } catch {
      case e: Throwable =>
        if (publicationstarted) EntityVersionedMutationFailure.transactionIndeterminate(
          s"Versioned mutation publication acknowledgement is unknown: ${e.getClass.getName}")
        else EntityVersionedMutationFailure.providerFailure(
          s"Versioned mutation transaction could not start: ${e.getClass.getName}")
    }
  }

  private def _rollback_versioned_mutation[A](
    connection: Connection,
    conclusion: Conclusion,
    oncompleted: () => Unit
  ): Consequence[A] =
    try {
      connection.rollback()
      oncompleted()
      Consequence.Failure(conclusion)
    } catch {
      case e: Throwable =>
        EntityVersionedMutationFailure.transactionIndeterminate(
          s"Versioned mutation rollback outcome is indeterminate: ${e.getClass.getName}"
        )
    }

  private def _rollback_conditional_transition[A](
    connection: Connection,
    conclusion: Conclusion,
    oncompleted: () => Unit
  ): Consequence[A] =
    try {
      connection.rollback()
      oncompleted()
      Consequence.Failure(conclusion)
    } catch {
      case e: Throwable =>
        DataStoreConditionalTransitionFailure.transactionIndeterminate(
          s"Conditional transition rollback outcome is indeterminate: ${e.getClass.getName}"
        )
    }

  private def _restore_conditional_connection(
    connection: Connection,
    autocommit: Boolean
  ): Unit =
    try connection.setAutoCommit(autocommit)
    catch {
      case _: Throwable => ()
    }

  private def _discard_conditional_connection(connection: Connection): Unit =
    try connection.abort(new java.util.concurrent.Executor {
      def execute(command: Runnable): Unit = command.run()
    }) catch {
      case _: Throwable => ()
    }

  private def _close_conditional_connection(
    connection: Connection
  ): Unit =
    try connection.close()
    catch {
      case _: Throwable => ()
    }

  private def _prepare_conditional_transition_schema(
    plan: DataStoreConditionalTransitionPlan
  ): Consequence[Unit] =
    if (_requires_conditional_schema_preparation)
      _with_connection { connection =>
        for {
          _ <- _ensure_existing_table_columns(
            connection,
            plan.root.collection,
            _conditional_root_columns(plan.root)
          )
          _ <- plan.successor match {
            case create: DataStoreConditionalSuccessor.Create =>
              _ensure_table(
                connection,
                create.collection,
                _record_columns(create.record)
              )
            case _: DataStoreConditionalSuccessor.Bind =>
              Consequence.unit
            case update: DataStoreConditionalSuccessor.Update =>
              _ensure_existing_table_columns(connection, update.collection,
                _conditional_root_columns(update.root))
          }
          _ <- plan.sideEffects.foldLeft(Consequence.unit) {
            case (result, EntityVersionedSideEffect.Create(collection, _, record)) =>
              result.flatMap(_ =>
                _ensure_table(connection, collection, _record_columns(record))
              )
            case (
                  result,
                  EntityVersionedSideEffect.Save(
                    collection,
                    _,
                    record
                  )
                ) =>
              result.flatMap(_ =>
                _ensure_table(
                  connection,
                  collection,
                  _record_columns(record)
                )
              )
            case (result, _: EntityVersionedSideEffect.Delete) =>
              result
          }
        } yield ()
      }
    else
      Consequence.unit

  private def _prepare_versioned_mutation_schema(
    plan: EntityVersionedMutationPlan
  ): Consequence[Unit] =
    if (_requires_conditional_schema_preparation)
      _with_connection { connection =>
        for {
          existing <-
            _required_record(
              connection,
              plan.collection,
              plan.entryId
            )
          revision <- EntityVersionedMutationSupport
            .revision(existing, plan.revisionField)
          rootrecord =
            EntityVersionedMutationSupport.applyRootMutation(
              existing,
              plan,
              revision
            )
          _ <- _ensure_existing_table_columns(
            connection,
            plan.collection,
            _record_columns(rootrecord)
          )
          _ <- plan.sideEffects.foldLeft(Consequence.unit) {
            case (result, EntityVersionedSideEffect.Create(collection, _, record)) =>
              result.flatMap(_ =>
                _ensure_table(connection, collection, _record_columns(record))
              )
            case (
                  result,
                  EntityVersionedSideEffect.Save(
                    collection,
                    _,
                    record
                  )
                ) =>
              result.flatMap(_ =>
                _ensure_table(
                  connection,
                  collection,
                  _record_columns(record)
                )
              )
            case (result, _: EntityVersionedSideEffect.Delete) =>
              result
          }
        } yield ()
      }
    else
      Consequence.unit

  private def _prepare_native_mutation_schema(
    collection: CollectionId,
    entryid: EntryId,
    revisionfield: String,
    changes: Record,
    exclusionguards: Vector[EntityMutationExclusionGuard]
  ): Consequence[Unit] =
    if (_postgresql) Consequence.unit else _with_connection { connection =>
      _table_exists(connection, collection).flatMap { exists =>
        if (exists)
          _existing_columns(connection, collection).flatMap { columns =>
            val revisioncolumn = _column_name(revisionfield)
            if (columns.contains(revisioncolumn))
              _ensure_columns(
                connection,
                collection,
                _record_columns(changes) ++
                  _native_mutation_guard_columns(exclusionguards)
              )
            else
              Consequence.operationInvalid(
                "entity-native-mutation-schema",
                Vector(
                  Descriptor.Facet.Reason(
                    "missing-managed-revision-column"
                  ),
                  Descriptor.Facet.FieldPath(revisionfield),
                  Descriptor.Facet.Policy(
                    EntityVersionedMutationFailure.POLICY
                  )
                )
              )
          }
        else
          Consequence.DataStoreNotFound(entryid.print)
      }
    }

  private def _validate_native_mutation_columns(
    revisionfield: String,
    changes: Record
  ): Consequence[Unit] = {
    val revisioncolumn = _column_name(revisionfield)
    val collision =
      _record_columns(changes).exists(_._1 == revisioncolumn)
    if (collision)
      Consequence.argumentPolicyViolation(
        "changes",
        "framework-managed-revision",
        s"record without normalized revision column $revisioncolumn",
        revisioncolumn
      )
    else
      Consequence.unit
  }

  private def _native_mutation_guard_columns(
    guards: Vector[EntityMutationExclusionGuard]
  ): Vector[(String, Any)] =
    guards.map {
      case EntityMutationExclusionGuard.EqualTo(fieldname, value) =>
        _column_name(fieldname) -> _column_value(value)
      case EntityMutationExclusionGuard.Present(fieldname) =>
        _column_name(fieldname) -> ""
    }

  private def _requires_conditional_schema_preparation: Boolean =
    dialect.name == MySqlDialectDriver.name

  private def _ensure_existing_table_columns(
    connection: Connection,
    collection: CollectionId,
    columns: Vector[(String, Any)]
  ): Consequence[Unit] =
    _table_exists(connection, collection).flatMap { exists =>
      if (exists)
        _ensure_columns(connection, collection, columns)
      else
        Consequence.unit
    }

  private def _conditional_root_columns(
    root: DataStoreConditionalRoot
  ): Vector[(String, Any)] =
    _record_columns(
      root.changes ++
        Record.dataAuto(root.revisionField -> root.nextRevision.value)
    )

  private def _conditional_transition(
    connection: Connection,
    originalplan: DataStoreConditionalTransitionPlan
  ): Consequence[DataStoreConditionalTransitionResult] =
    for {
      plan <- _pg_effective_conditional(connection, originalplan)
      existingoption <-
        _select_conditional_root(
          connection,
          plan.root.collection,
          plan.root.entryId
        )
      existing <-
        existingoption
          .map(Consequence.success)
          .getOrElse(
            Consequence.DataStoreNotFound(plan.root.entryId.print)
          )
      matches <-
        EntityConditionalTransitionSupport.rootMatches(
          existing,
          plan.root
        )
      result <-
        if (matches)
          _apply_conditional_transition(connection, plan)
        else
          Consequence.success(
            DataStoreConditionalTransitionResult.NotMatched(existing)
          )
    } yield result

  private def _versioned_mutation(
    connection: Connection,
    originalplan: EntityVersionedMutationPlan,
    deferBeforePublish: Boolean = false
  ): Consequence[EntityVersionedMutationResult] =
    for {
      plan <- _pg_effective_versioned(connection, originalplan)
      existingoption <-
        _select_conditional_root(
          connection,
          plan.collection,
          plan.entryId
        )
      existing <-
        existingoption
          .map(Consequence.success)
          .getOrElse(
            Consequence.DataStoreNotFound(plan.entryId.print)
          )
      actual <-
        EntityVersionedMutationSupport.revision(
          existing,
          plan.revisionField
        )
      desired =
        EntityVersionedMutationSupport.desiredRecord(existing, plan)
      result <-
        if (
          plan.preconditionPolicy ==
            RevisionPreconditionPolicy.ObservedRequired &&
          plan.expectedRevision.exists(_ != actual)
        )
          _stale_versioned_mutation(plan.expectedRevision, actual)
        else if (
          plan.writePolicy == EntityWritePolicy.WriteIfChanged &&
          _sql_business_state_equals(
            existing,
            desired,
            plan
          )
        )
          Consequence.success(
            EntityVersionedMutationResult.NoOp(existing)
          )
        else if (
          plan.concurrencyPolicy == EntityConcurrencyPolicy.Optimistic &&
          plan.expectedRevision.exists(_ != actual)
        )
          _stale_versioned_mutation(plan.expectedRevision, actual)
        else
          actual.nextC.flatMap { nextrevision =>
            _apply_versioned_mutation(
              connection,
              plan,
              existing,
              nextrevision,
              deferBeforePublish
            )
          }
    } yield result

  private def _sql_business_state_equals(
    existing: Record,
    desired: Record,
    plan: EntityVersionedMutationPlan
  ): Boolean =
    EntityVersionedMutationSupport.businessStateEquals(
      _sql_comparison_record(existing),
      _sql_comparison_record(desired),
      plan
    )

  private def _sql_comparison_record(record: Record): Record =
    Record(record.fields.flatMap { field =>
      field.value match {
        case Field.Value.Single(Update.SetNull) => None
        case Field.Value.Single(value: String) =>
          Some(field.copy(value = Field.Value.Single(_decode_column_value(value))))
        case _ => Some(field)
      }
    })

  private def _compare_and_delete_entity(
    connection: Connection,
    originalplan: EntityCompareAndDeletePlan,
    originalchanges: Record
  ): Consequence[EntityCompareAndDeleteResult] =
    for {
      fields <- if (_postgresql) _pg_native_fields(connection, originalplan.collection, originalplan.entryId,
        originalplan.revisionField, originalchanges, originalplan.exclusionGuards)
        else Consequence.success((originalplan.revisionField, originalchanges, originalplan.exclusionGuards))
      (revisionfield, changes, guards) = fields
      plan = originalplan.copy(revisionField = revisionfield, exclusionGuards = guards)
      _ <- if (_postgresql) _pg_admit_targets(connection, (plan.collection -> plan.entryId) +:
        plan.sideEffects.map(effect => effect.collection -> effect.entryId)).map(_ => ()) else Consequence.unit
      existingoption <- _select_conditional_root(connection, plan.collection, plan.entryId)
      existing <- existingoption.map(Consequence.success)
        .getOrElse(Consequence.DataStoreNotFound(plan.entryId.print))
      _ <- _admit_observed_delete_existing(plan, existing)
      actual <- EntityVersionedMutationSupport.revision(existing, plan.revisionField)
      result <-
        if (actual != plan.expectedRevision)
          Consequence.success(EntityCompareAndDeleteResult.Stale(plan.expectedRevision, actual))
        else
          actual.nextC.flatMap { _ =>
            for {
              _ <- _pg_prepare_mutation(connection, plan.collection, plan.entryId, changes, plan.sideEffects)
              _ <- if (_postgresql) _ensure_columns(connection, plan.collection,
                _native_mutation_guard_columns(plan.exclusionGuards).distinct) else Consequence.unit
              count <- plan.rootMutation match {
                case EntityDeleteRootMutation.Physical =>
                  _native_delete_count(connection, plan)
                case _: EntityDeleteRootMutation.Logical =>
                  _native_mutation_update_count(
                    connection, plan.collection, plan.entryId, plan.revisionField,
                    changes, Some(plan.expectedRevision), plan.exclusionGuards
                  )
              }
              outcome <-
                if (count == 1)
                  for {
                    _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.RootPrepared)
                    _ <- _apply_conditional_side_effects(connection, plan.sideEffects)
                    _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.SideEffectsPrepared)
                    _ <- versioned_mutation_checkpoint(EntityVersionedMutationCheckpoint.BeforePublish)
                  } yield EntityCompareAndDeleteResult.Deleted(actual)
                else if (count == 0)
                  _diagnose_observed_delete_failure(connection, plan)
                else
                  EntityVersionedMutationFailure.providerFailure(
                    "Observed Entity deletion affected an unexpected row count"
                  )
            } yield outcome
          }
    } yield result

  private def _diagnose_observed_delete_failure(
    connection: Connection,
    plan: EntityCompareAndDeletePlan
  ): Consequence[EntityCompareAndDeleteResult] =
    for {
      record <- _required_record(connection, plan.collection, plan.entryId)
      _ <- _admit_observed_delete_existing(plan, record)
      actual <- EntityVersionedMutationSupport.revision(record, plan.revisionField)
      result <-
        if (actual != plan.expectedRevision)
          Consequence.success(EntityCompareAndDeleteResult.Stale(plan.expectedRevision, actual))
        else
          actual.nextC.flatMap(_ =>
            EntityVersionedMutationFailure.providerFailure(
              "Observed Entity deletion affected no row with an unchanged revision"
            )
          )
    } yield result

  private def _admit_observed_delete_existing(
    plan: EntityCompareAndDeletePlan,
    record: Record
  ): Consequence[Unit] = {
    def _read_field_(name: String): String =
      if (config.normalizeColumnNames &&
          !SimpleEntityStorageShapePolicy.isConcurrencyRevisionStorageField(name))
        org.goldenport.record.RecordKeyNaming.toCanonicalCamelName(_column_name(name))
      else name
    val guards = plan.exclusionGuards.map {
      case EntityMutationExclusionGuard.EqualTo(fieldname, value) =>
        EntityMutationExclusionGuard.EqualTo(_read_field_(fieldname), value)
      case EntityMutationExclusionGuard.Present(fieldname) =>
        EntityMutationExclusionGuard.Present(_read_field_(fieldname))
    }
    EntityNativeMutationSupport.admitExisting(plan.entryId, record, guards)
  }

  private def _mutate_entity_direct(
    connection: Connection,
    originalplan: EntityDirectMutationPlan
  ): Consequence[EntityMutationProviderResult] =
    for {
      fields <- if (_postgresql) _pg_native_fields(connection, originalplan.collection, originalplan.entryId,
        originalplan.revisionField, originalplan.changes, originalplan.exclusionGuards)
        else Consequence.success((originalplan.revisionField, originalplan.changes, originalplan.exclusionGuards))
      (revisionfield, changes, guards) = fields
      plan = originalplan.copy(revisionField = revisionfield, changes = changes, exclusionGuards = guards)
      _ <- if (_postgresql) _pg_prepare_records(connection, Vector(plan.collection -> plan.changes)).flatMap(_ =>
        _ensure_columns(connection, plan.collection, _native_mutation_guard_columns(plan.exclusionGuards).distinct)) else Consequence.unit
      updated <-
        _native_mutation_update_count(
          connection,
          plan.collection,
          plan.entryId,
          plan.revisionField,
          plan.changes,
          None,
          plan.exclusionGuards
        )
      result <-
        if (updated == 1)
          _native_mutation_applied(
            connection,
            plan.collection,
            plan.entryId,
            plan.readbackRequirement
          )
        else
          _diagnose_direct_mutation_failure(connection, plan)
    } yield result

  private def _compare_and_set_entity(
    connection: Connection,
    originalplan: EntityCompareAndSetMutationPlan
  ): Consequence[EntityMutationProviderResult] =
    for {
      fields <- if (_postgresql) _pg_native_fields(connection, originalplan.collection, originalplan.entryId,
        originalplan.revisionField, originalplan.changes, originalplan.exclusionGuards)
        else Consequence.success((originalplan.revisionField, originalplan.changes, originalplan.exclusionGuards))
      (revisionfield, changes, guards) = fields
      plan = originalplan.copy(revisionField = revisionfield, changes = changes, exclusionGuards = guards)
      _ <- if (_postgresql) _pg_prepare_records(connection, Vector(plan.collection -> plan.changes)).flatMap(_ =>
        _ensure_columns(connection, plan.collection, _native_mutation_guard_columns(plan.exclusionGuards).distinct)) else Consequence.unit
      updated <-
        _native_mutation_update_count(
          connection,
          plan.collection,
          plan.entryId,
          plan.revisionField,
          plan.changes,
          Some(plan.expectedRevision),
          plan.exclusionGuards
        )
      result <-
        if (updated == 1)
          _native_mutation_applied(
            connection,
            plan.collection,
            plan.entryId,
            plan.readbackRequirement
          )
        else
          _diagnose_compare_and_set_failure(connection, plan)
    } yield result

  private def _native_mutation_applied(
    connection: Connection,
    collection: CollectionId,
    entryid: EntryId,
    requirement: EntityMutationReadbackRequirement
  ): Consequence[EntityMutationProviderResult] =
    requirement match {
      case EntityMutationReadbackRequirement.None =>
        Consequence.success(
          EntityMutationProviderResult.Applied(
            EntityMutationProviderReadback.Omitted
          )
        )
      case EntityMutationReadbackRequirement.AuthoritativeRecord =>
        _required_record(connection, collection, entryid).map(record =>
          EntityMutationProviderResult.Applied(
            EntityMutationProviderReadback.Authoritative(record)
          )
        )
    }

  private def _diagnose_direct_mutation_failure(
    connection: Connection,
    plan: EntityDirectMutationPlan
  ): Consequence[EntityMutationProviderResult] =
    _required_record(connection, plan.collection, plan.entryId).flatMap {
      record =>
        EntityNativeMutationSupport
          .admitExisting(plan.entryId, record, plan.exclusionGuards)
          .flatMap(_ =>
            EntityVersionedMutationSupport
              .revision(record, plan.revisionField)
              .flatMap { revision =>
                revision.nextC.flatMap(_ =>
                  EntityVersionedMutationFailure.providerFailure(
                    "Direct Entity mutation affected no row"
                  )
                )
              }
          )
    }

  private def _diagnose_compare_and_set_failure(
    connection: Connection,
    plan: EntityCompareAndSetMutationPlan
  ): Consequence[EntityMutationProviderResult] =
    _required_record(connection, plan.collection, plan.entryId).flatMap {
      record =>
        EntityNativeMutationSupport
          .admitExisting(plan.entryId, record, plan.exclusionGuards)
          .flatMap(_ =>
            EntityVersionedMutationSupport
              .revision(record, plan.revisionField)
              .flatMap { actual =>
                if (actual != plan.expectedRevision)
                  Consequence.success(
                    EntityMutationProviderResult.Stale(
                      plan.expectedRevision,
                      actual
                    )
                  )
                else
                  actual.nextC.flatMap(_ =>
                    EntityVersionedMutationFailure.providerFailure(
                      "Compare-and-set Entity mutation affected no row"
                    )
                  )
              }
          )
    }

  private def _apply_versioned_mutation(
    connection: Connection,
    plan: EntityVersionedMutationPlan,
    existing: Record,
    nextrevision: EntityRevision,
    deferBeforePublish: Boolean
  ): Consequence[EntityVersionedMutationResult] = {
    val rootrecord =
      EntityVersionedMutationSupport.applyRootMutation(
        existing,
        plan,
        nextrevision
      )
    val command = plan.rootMutation match {
      case EntityVersionedRootMutation.Patch(changes) => changes
      case EntityVersionedRootMutation.Replace(record) => record
    }
    val markers = command.fields.filter(_.value == Field.Value.Single(Update.SetNull))
    val markerkeys = markers.map(_.key).toSet
    val writerecord = Record(rootrecord.fields.filterNot(field => markerkeys.contains(field.key)) ++ markers)
    for {
      _ <- _pg_prepare_mutation(connection, plan.collection, plan.entryId, writerecord, plan.sideEffects)
      _ <- versioned_mutation_checkpoint(
        EntityVersionedMutationCheckpoint.RootPrepared
      )
      _ <- _update_versioned_root_record(
        connection,
        plan.collection,
        plan.entryId,
        writerecord
      )
      _ <- _apply_conditional_side_effects(connection, plan.sideEffects)
      _ <- versioned_mutation_checkpoint(
        EntityVersionedMutationCheckpoint.SideEffectsPrepared
      )
      _ <- if (deferBeforePublish) Consequence.unit else versioned_mutation_checkpoint(
        EntityVersionedMutationCheckpoint.BeforePublish
      )
      authoritative <-
        _required_record(
          connection,
          plan.collection,
          plan.entryId
        )
    } yield EntityVersionedMutationResult.Applied(authoritative)
  }

  private def _stale_versioned_mutation(
    expectedrevision: Option[EntityRevision],
    actualrevision: EntityRevision
  ): Consequence[EntityVersionedMutationResult] =
    expectedrevision
      .map(expected =>
        Consequence.success(
          EntityVersionedMutationResult.Stale(
            expected,
            actualrevision
          )
        )
      )
      .getOrElse(
        Consequence.configurationInvalid(
          "stale Entity mutation requires an expected revision"
        )
      )

  private def _update_versioned_root_record(
    connection: Connection,
    collection: CollectionId,
    entryid: EntryId,
    record: Record
  ): Consequence[Unit] = {
    val columns = _record_columns(record)
    for {
      _ <- _ensure_table(connection, collection, columns)
      updated <-
        _update_count(
          connection,
          collection,
          entryid,
          columns
        )
      _ <-
        if (updated == 1)
          Consequence.unit
        else
          Consequence.DataStoreNotFound(entryid.print)
    } yield ()
  }

  private def _apply_conditional_transition(
    connection: Connection,
    plan: DataStoreConditionalTransitionPlan
  ): Consequence[DataStoreConditionalTransitionResult] =
    for {
      _ <- _pg_prepare_mutation(connection, plan.root.collection, plan.root.entryId,
        plan.root.changes ++ Record.dataAuto(plan.root.revisionField -> plan.root.nextRevision.value),
        plan.sideEffects, Some(plan.successor))
      _ <- conditional_transition_checkpoint(
        DataStoreConditionalTransitionCheckpoint.GuardAdmitted
      )
      _ <- _prepare_conditional_successor(connection, plan.successor)
      _ <- conditional_transition_checkpoint(
        DataStoreConditionalTransitionCheckpoint.SuccessorPrepared
      )
      _ <- _update_root_record(
        connection,
        plan.root
      )
      _ <- conditional_transition_checkpoint(
        DataStoreConditionalTransitionCheckpoint.RootPrepared
      )
      _ <- _apply_conditional_side_effects(connection, plan.sideEffects)
      _ <- conditional_transition_checkpoint(
        DataStoreConditionalTransitionCheckpoint.BeforePublish
      )
      authoritativeroot <-
        _required_record(
          connection,
          plan.root.collection,
          plan.root.entryId
        )
      authoritativesuccessor <-
        _required_record(
          connection,
          plan.successor.collection,
          plan.successor.entryId
        )
    } yield DataStoreConditionalTransitionResult.Transitioned(
      authoritativeroot,
      authoritativesuccessor
    )

  private def _prepare_conditional_successor(
    connection: Connection,
    successor: DataStoreConditionalSuccessor
  ): Consequence[Unit] =
    successor match {
      case create: DataStoreConditionalSuccessor.Create =>
        val columns = _record_columns(create.record)
        for {
          _ <- _ensure_table(connection, create.collection, columns)
          exists <- _exists(connection, create.collection, create.entryId)
          _ <-
            if (exists)
              Consequence.operationConflict(
                "entity-conditional-transition",
                Vector(
                  Descriptor.Facet.Reason("successor-collision"),
                  Descriptor.Facet.Policy(
                    "entity.conditional-transition.successor-create"
                  )
                )
              )
            else if (_postgresql)
              _pg_strict_insert(connection, create.collection, create.entryId, columns).flatMap { count =>
                if (count == 1) Consequence.unit else if (count == 0)
                  Consequence.operationConflict("entity-conditional-transition", Vector(
                    Descriptor.Facet.Reason("successor-collision"), Descriptor.Facet.Policy("entity.conditional-transition.successor-create")))
                else DataStoreConditionalTransitionFailure.providerFailure("Conditional successor create affected an unexpected row count")
              }
            else _insert(
                connection,
                create.collection,
                create.entryId,
                columns
              )
        } yield ()
      case update: DataStoreConditionalSuccessor.Update =>
        _select_conditional_root(connection, update.collection, update.entryId).flatMap {
          case None => Consequence.DataStoreNotFound(update.entryId.print)
          case Some(record) =>
            EntityConditionalTransitionSupport.rootMatches(record, update.root).flatMap { matches =>
              if (matches) _update_root_record(connection, update.root)
              else Consequence.operationConflict("entity-conditional-transition", Vector(
                Descriptor.Facet.Reason("updated-successor-state-conflict"),
                Descriptor.Facet.Policy("entity.conditional-transition.successor-update")))
            }
        }
      case bind: DataStoreConditionalSuccessor.Bind =>
        _select_if_table_exists(
          connection,
          bind.collection,
          bind.entryId
        ).flatMap {
          case None =>
            Consequence.DataStoreNotFound(bind.entryId.print)
          case Some(record) =>
            EntityVersionedMutationSupport
              .revision(record, bind.revisionField)
              .flatMap { actual =>
                if (actual == bind.expectedRevision)
                  Consequence.unit
                else
                  Consequence.operationConflict(
                    "entity-conditional-transition",
                    Vector(
                      Descriptor.Facet.Reason(
                        "bound-successor-revision-conflict"
                      ),
                      Descriptor.Facet.Policy(
                        "entity.conditional-transition.successor-bind"
                      )
                    )
                  )
              }
        }
    }

  private def _update_root_record(
    connection: Connection,
    root: DataStoreConditionalRoot
  ): Consequence[Unit] = {
    val columns = _conditional_root_columns(root)
    for {
      _ <- _ensure_table(connection, root.collection, columns)
      updated <-
        _update_count(
          connection,
          root.collection,
          root.entryId,
          columns
        )
      _ <-
        if (updated == 1)
          Consequence.unit
        else
          Consequence.DataStoreNotFound(root.entryId.print)
    } yield ()
  }

  private def _apply_conditional_side_effects(
    connection: Connection,
    effects: Vector[EntityVersionedSideEffect]
  ): Consequence[Unit] =
    effects.foldLeft(Consequence.unit) {
      case (result, EntityVersionedSideEffect.Create(collection, entryid, record)) =>
        result.flatMap { _ =>
          val columns = _record_columns(record)
          for {
            _ <- _ensure_table(connection, collection, columns)
            exists <- _exists(connection, collection, entryid)
            _ <- if (exists) Consequence.DataStoreDuplicate(entryid.print)
              else if (_postgresql) _pg_strict_insert(connection, collection, entryid, columns).flatMap { count =>
                if (count == 1) Consequence.unit
                else if (count == 0) Consequence.DataStoreDuplicate(entryid.print)
                else EntityVersionedMutationFailure.providerFailure("Side Create affected an unexpected row count")
              }
              else _insert(connection, collection, entryid, columns)
          } yield ()
        }
      case (result, EntityVersionedSideEffect.Save(collection, entryid, record)) =>
        result.flatMap { _ =>
          val columns = _record_columns(record)
          for {
            _ <- _ensure_table(connection, collection, columns)
            _ <- _upsert(connection, collection, entryid, columns)
          } yield ()
        }
      case (result, EntityVersionedSideEffect.Delete(collection, entryid)) =>
        result.flatMap(_ =>
          _table_exists(connection, collection).flatMap { exists =>
            if (exists)
              _delete(connection, collection, entryid)
            else
              Consequence.unit
          }
        )
    }

  private def _required_record(
    connection: Connection,
    collection: CollectionId,
    entryid: EntryId
  ): Consequence[Record] =
    _select_if_table_exists(connection, collection, entryid).flatMap {
      case Some(record) => Consequence.success(record)
      case None => Consequence.DataStoreNotFound(entryid.print)
    }

  private def _select_if_table_exists(
    connection: Connection,
    collection: CollectionId,
    entryid: EntryId
  ): Consequence[Option[Record]] =
    _table_exists(connection, collection).flatMap { exists =>
      if (exists)
        _select(connection, collection, entryid)
      else
        Consequence.success(None)
    }

  private def _select_conditional_root(
    connection: Connection,
    collection: CollectionId,
    entryid: EntryId
  ): Consequence[Option[Record]] =
    _table_exists(connection, collection).flatMap { exists =>
      if (exists) {
        val basesql = if (_postgresql) PostgreSqlDialectDriver._select_by_id_at_sql(_pg_table_sql(connection, collection))
          else dialect.selectByIdSql(_table_name(collection))
        val sql =
          if (dialect.name == MySqlDialectDriver.name || _postgresql)
            s"$basesql FOR UPDATE"
          else
            basesql
        _select_with_sql(connection, collection, entryid, sql)
      } else {
        Consequence.success(None)
      }
    }

  private def _with_connection[A](
    f: Connection => Consequence[A]
  ): Consequence[A] =
    _with_managed_datasource(source => _with_connection(source, f))

  private def _with_managed_datasource[A](
    f: DataSource => Consequence[A]
  ): Consequence[A] =
    ComponentMutationArguments.verifyOutsideResolutionC.flatMap { _ =>
      _managed_borrow_resource.orElse(_managed_resource) match {
        case Some(resource) =>
          _managed_borrow_admission.map(_()).getOrElse(Consequence.unit).flatMap(_ => resource.borrowC(f))
        case None => f(datasource)
      }
    }

  private def _with_connection[A](
    source: DataSource,
    f: Connection => Consequence[A]
  ): Consequence[A] =
    Consequence {
      val conn = source.getConnection()
      try {
        f(conn)
      } finally {
        conn.close()
      }
    }.flatMap(identity)

  private def _prepare_statement(
    connection: Connection,
    sql: String
  ): PreparedStatement = {
    sql_statement(sql)
    connection.prepareStatement(sql)
  }

  private def _table_name(collection: CollectionId): String =
    collection.collectionName

  private def _record_columns(record: Record): Vector[(String, Any)] =
    _record_codec.recordColumns(record)

  private def _column_value(value: Any): Any =
    _record_codec.columnValue(value)

  private def _decode_column_value(value: Any): Any =
    _record_codec.decodeColumnValue(value)

  private def _table_exists(
    conn: Connection,
    collection: CollectionId
  ): Consequence[Boolean] =
    Consequence {
      val sql = dialect.tableExistsSql(_table_name(collection))
      val stmt = conn.createStatement()
      try {
        val rs = stmt.executeQuery(sql)
        try rs.next()
        finally rs.close()
      } finally {
        stmt.close()
      }
    }

  private def _existing_columns(
    conn: Connection,
    collection: CollectionId
  ): Consequence[Set[String]] =
    Consequence {
      val sql = dialect.tableColumnsSql(_table_name(collection))
      val stmt = conn.createStatement()
      try {
        val rs = stmt.executeQuery(sql)
        val buf = scala.collection.mutable.Set.empty[String]
        try {
          while (rs.next()) {
            buf += rs.getString(dialect.tableColumnsNameColumn)
          }
        } finally {
          rs.close()
        }
        buf.toSet
      } finally {
        stmt.close()
      }
    }

  private def _guard_exact_owner_write(collection: CollectionId, id: EntryId, record: Record,
    ownerMutation: Boolean = false): Consequence[Unit] = _ordinary_component_table_c(collection).flatMap { _ =>
    import org.goldenport.cncf.entity.EntityOwnerReference
    val fields = record.fields.filter(f => EntityOwnerReference.isField(f.key))
    val physicalAlias = collection match {
      case CollectionId.Instance(name) => dialect.name == SqliteDialectDriver.name &&
        EntityOwnerReference.selectedPhysicalTable(name, config.exactOwnerCollections)
      case _ => false
    }
    val ownerField = record.fields.exists(f =>
      org.goldenport.cncf.entity.SimpleEntityStorageShapePolicy.targetName(f.key) == "owner_id" ||
        Set("securityattributes", "security_attributes").contains(f.key.toLowerCase(java.util.Locale.ROOT)))
    if (!exactOwnerCollection(collection) && !physicalAlias) Consequence.unit
    else if (ownerMutation && ownerField && fields.isEmpty)
      Consequence.argumentInvalid("record", "atomic owner reference update", "owner without owner-reference disposition")
    else if (fields.isEmpty) Consequence.unit
    else if (!physicalAlias && fields.size == 1 && fields.head.key == EntityOwnerReference.field && (fields.head.value.single match {
      case ref: EntityOwnerReference.V1 => ref.entityId == id.print
      case org.simplemodeling.model.directive.Update.SetNull => true
      case null => true
      case _ => false
    })) Consequence.unit
    else Consequence.argumentInvalid("record", "server-admitted owner reference", "untrusted owner reference")
  }

  private def _guard_exact_owner_effects(effects: Vector[EntityVersionedSideEffect]): Consequence[Unit] =
    effects.foldLeft(Consequence.unit) { (result, effect) => result.flatMap { _ => effect match {
      case EntityVersionedSideEffect.Create(collection, id, record) => _guard_exact_owner_write(collection, id, record)
      case EntityVersionedSideEffect.Save(collection, id, record) => _guard_exact_owner_write(collection, id, record, ownerMutation = true)
      case _ => Consequence.unit
    }}}

  private[cncf] def exactOwnerCollection(collection: CollectionId): Boolean =
    dialect.name == SqliteDialectDriver.name && org.goldenport.cncf.entity.EntityOwnerReference.selected(collection, config.exactOwnerCollections)

  private def _ensure_table(
    conn: Connection,
    collection: CollectionId,
    columns: Vector[(String, Any)],
    forceExactOwner: Boolean = false
  ): Consequence[Unit] =
    _ordinary_component_table_c(collection).flatMap(_ => _table_exists(conn, collection)).flatMap { exists =>
      val physicalAlias = collection match {
        case CollectionId.Instance(name) => dialect.name == SqliteDialectDriver.name &&
          org.goldenport.cncf.entity.EntityOwnerReference.selectedPhysicalTable(name, config.exactOwnerCollections)
        case _ => false
      }
      val selected = forceExactOwner || exactOwnerCollection(collection) || physicalAlias
      val ddlColumns = if (selected) columns.map {
        case (name, value) if name == org.goldenport.cncf.entity.EntityOwnerReference.field =>
          name -> org.goldenport.cncf.entity.EntityOwnerReference.DdlType
        case other => other
      } else columns
      if (exists)
        _check_exact_owner_column(conn, collection, selected)
          .flatMap(_ => _ensure_columns(conn, collection, ddlColumns))
          .flatMap(_ => _check_exact_owner_column(conn, collection, selected))
      else
        _create_table(conn, collection, ddlColumns)
    }

  private def _check_exact_owner_column(conn: Connection, collection: CollectionId, selected: Boolean): Consequence[Unit] =
    if (!selected) Consequence.unit
    else Consequence {
      val statement = conn.createStatement()
      try {
        val rs = statement.executeQuery(dialect.tableColumnsSql(_table_name(collection)))
        try {
          while (rs.next()) {
            if (rs.getString("name").equalsIgnoreCase(org.goldenport.cncf.entity.EntityOwnerReference.field) &&
                rs.getString("type") != org.goldenport.cncf.entity.EntityOwnerReference.declaredType)
              throw new IllegalStateException("Conflicting exact owner reference column declaration")
          }
        } finally rs.close()
      } finally statement.close()
    }

  private def _create_table(
    conn: Connection,
    collection: CollectionId,
    columns: Vector[(String, Any)]
  ): Consequence[Unit] =
    Consequence {
      val sql = if (_postgresql) PostgreSqlDialectDriver._create_table_at_sql(_pg_table_sql(conn, collection), _pg_resolve_columns(conn, collection, columns).take)
        else dialect.createTableSql(_table_name(collection), columns)
      val stmt = conn.createStatement()
      try {
        stmt.execute(sql)
      } finally {
        stmt.close()
      }
    }

  private def _ensure_columns(
    conn: Connection,
    collection: CollectionId,
    columns: Vector[(String, Any)]
  ): Consequence[Unit] =
    (if (_postgresql) _pg_resolve_columns(conn, collection, columns) else Consequence.success(columns)).flatMap { resolved =>
    _existing_columns(conn, collection).flatMap { existing =>
      val missing = resolved.map(_._1).filterNot(existing.contains)
      missing.foldLeft(Consequence.unit) { (z, col) =>
        z.flatMap(_ => _add_column(conn, collection, resolved.find(_._1 == col).get))
      }
    }
    }

  private def _add_column(
    conn: Connection,
    collection: CollectionId,
    column: (String, Any)
  ): Consequence[Unit] =
    Consequence {
      val sql = if (_postgresql) PostgreSqlDialectDriver._add_column_at_sql(_pg_table_sql(conn, collection), column)
        else dialect.addColumnSql(_table_name(collection), column)
      val stmt = conn.createStatement()
      try {
        stmt.execute(sql)
        ()
      } finally {
        stmt.close()
      }
    }.recoverWith { conclusion =>
      val installed = !_postgresql &&
        _existing_columns(conn, collection).toOption.exists(
          _.contains(column._1)
        )
      if (installed)
        Consequence.unit
      else
        Consequence.Failure(conclusion)
    }

  private def _exists(
    conn: Connection,
    collection: CollectionId,
    id: EntryId
  ): Consequence[Boolean] =
    Consequence {
      val sql = if (_postgresql) PostgreSqlDialectDriver._select_by_id_at_sql(_pg_table_sql(conn, collection))
        else dialect.selectByIdSql(_table_name(collection))
      val stmt = _prepare_statement(conn, sql)
      try {
        stmt.setString(1, id.print)
        val rs = stmt.executeQuery()
        try rs.next()
        finally rs.close()
      } finally {
        stmt.close()
      }
    }

  private def _insert(
    conn: Connection,
    collection: CollectionId,
    id: EntryId,
    columns: Vector[(String, Any)]
  ): Consequence[Unit] =
    Consequence {
      val resolved = if (_postgresql) _pg_resolve_columns(conn, collection, columns).take else columns
      val sql = if (_postgresql) PostgreSqlDialectDriver._insert_at_sql(_pg_table_sql(conn, collection), resolved.map(_._1))
        else dialect.insertSql(_table_name(collection), resolved.map(_._1))
      val stmt = _prepare_statement(conn, sql)
      try {
        stmt.setString(1, id.print)
        resolved.zipWithIndex.foreach { case ((_, v), i) =>
          stmt.setObject(i + 2, v)
        }
        stmt.executeUpdate()
      } finally {
        stmt.close()
      }
    }

  private def _upsert(
    conn: Connection,
    collection: CollectionId,
    id: EntryId,
    columns: Vector[(String, Any)]
  ): Consequence[Unit] =
    Consequence {
      val resolved = if (_postgresql) _pg_resolve_columns(conn, collection, columns).take else columns
      val sql = if (_postgresql) {
        val address = _pg_address(conn, collection).take
        val collation = _pg_id_collation(conn, address).take
        PostgreSqlDialectDriver._upsert_at_sql(address._qualified_sql, resolved.map(_._1), collation.primarykey)
      }
        else dialect.upsertSql(_table_name(collection), resolved.map(_._1))
      val stmt = _prepare_statement(conn, sql)
      try {
        stmt.setString(1, id.print)
        resolved.zipWithIndex.foreach { case ((_, value), index) =>
          stmt.setObject(index + 2, value)
        }
        stmt.executeUpdate()
        ()
      } finally {
        stmt.close()
      }
    }

  private def _update(
    conn: Connection,
    collection: CollectionId,
    id: EntryId,
    columns: Vector[(String, Any)]
  ): Consequence[Unit] =
    if (columns.isEmpty)
      Consequence.unit
    else
      Consequence {
        val resolved = if (_postgresql) _pg_resolve_columns(conn, collection, columns).take else columns
        val sql = if (_postgresql) PostgreSqlDialectDriver._update_at_sql(_pg_table_sql(conn, collection), resolved.map(_._1))
          else dialect.updateSql(_table_name(collection), resolved.map(_._1))
        val stmt = _prepare_statement(conn, sql)
        try {
          resolved.zipWithIndex.foreach { case ((_, v), i) =>
            stmt.setObject(i + 1, v)
          }
          stmt.setString(columns.length + 1, id.print)
          stmt.executeUpdate()
        } finally {
          stmt.close()
        }
      }

  private def _update_count(
    conn: Connection,
    collection: CollectionId,
    id: EntryId,
    columns: Vector[(String, Any)]
  ): Consequence[Int] =
    if (columns.isEmpty)
      Consequence.success(0)
    else
      Consequence {
        val resolved = if (_postgresql) _pg_resolve_columns(conn, collection, columns).take else columns
        val sql = if (_postgresql) PostgreSqlDialectDriver._update_at_sql(_pg_table_sql(conn, collection), resolved.map(_._1)) else
          dialect.updateSql(
            _table_name(collection),
            columns.map(_._1)
          )
        val stmt = _prepare_statement(conn, sql)
        try {
          resolved.zipWithIndex.foreach { case ((_, value), index) =>
            stmt.setObject(index + 1, value)
          }
          stmt.setString(columns.length + 1, id.print)
          stmt.executeUpdate()
        } finally {
          stmt.close()
        }
      }

  private def _native_mutation_update_count(
    connection: Connection,
    collection: CollectionId,
    entryid: EntryId,
    revisionfield: String,
    changes: Record,
    expectedrevision: Option[EntityRevision],
    exclusionguards: Vector[EntityMutationExclusionGuard]
  ): Consequence[Int] =
    Consequence {
      val columns = if (_postgresql) _pg_record_columns(connection, collection, changes).take else _record_columns(changes)
      val revisioncolumn = if (_postgresql) _pg_field(connection, collection, revisionfield).take else _column_name(revisionfield)
      val revisionvalue = if (_postgresql) s"(${PostgreSqlDialectDriver._revision_value_sql(revisioncolumn)})" else dialect.quoteIdentifier(revisioncolumn)
      val assignments =
        columns
          .map { case (name, _) =>
            s"${dialect.quoteIdentifier(name)} = ?"
          }
          .appended(
            s"${dialect.quoteIdentifier(revisioncolumn)} = $revisionvalue + 1"
          )
          .mkString(", ")
      val expectedclause =
        expectedrevision
          .map(_ =>
            s" AND $revisionvalue = ?"
          )
          .getOrElse("")
      val exclusionclause =
        exclusionguards
          .map { guard =>
            guard match {
              case EntityMutationExclusionGuard.EqualTo(fieldname, _) =>
                val column =
                  dialect.quoteIdentifier(if (_postgresql) _pg_field(connection, collection, fieldname).take else _column_name(fieldname))
                val parameter = if (_postgresql) _pg_guard_parameter(connection, collection, fieldname).take else "?"
                s" AND ($column IS NULL OR $column <> $parameter)"
              case EntityMutationExclusionGuard.Present(fieldname) =>
                s" AND ${dialect.absentValueSql(if (_postgresql) _pg_field(connection, collection, fieldname).take else _column_name(fieldname))}"
            }
          }
          .mkString
      val equalityguards =
        exclusionguards.collect {
          case guard: EntityMutationExclusionGuard.EqualTo => guard
        }
      val tablesql = if (_postgresql) _pg_table_sql(connection, collection) else dialect.quoteIdentifier(_table_name(collection))
      val sql = s"UPDATE $tablesql SET $assignments WHERE ${dialect.quoteIdentifier("id")} = ?$expectedclause$exclusionclause AND ${dialect.entityRevisionGuardSql(revisioncolumn)}"
      val statement = _prepare_statement(connection, sql)
      try {
        columns.zipWithIndex.foreach { case ((_, value), index) =>
          statement.setObject(index + 1, value)
        }
        val idindex = columns.length + 1
        statement.setString(idindex, entryid.print)
        expectedrevision match {
          case Some(expected) =>
            statement.setLong(idindex + 1, expected.value)
            equalityguards.zipWithIndex.foreach { case (guard, index) =>
              statement.setObject(
                idindex + 2 + index,
                _column_value(guard.value)
              )
            }
            val guardoffset = idindex + 2 + equalityguards.size
            statement.setLong(guardoffset, EntityRevision.INITIAL.value)
            statement.setLong(guardoffset + 1, Long.MaxValue)
          case None =>
            equalityguards.zipWithIndex.foreach { case (guard, index) =>
              statement.setObject(
                idindex + 1 + index,
                _column_value(guard.value)
              )
            }
            val guardoffset = idindex + 1 + equalityguards.size
            statement.setLong(guardoffset, EntityRevision.INITIAL.value)
            statement.setLong(guardoffset + 1, Long.MaxValue)
        }
        statement.executeUpdate()
      } finally {
        statement.close()
      }
    }

  private def _native_delete_count(
    connection: Connection,
    plan: EntityCompareAndDeletePlan
  ): Consequence[Int] =
    Consequence {
      val revisioncolumn = if (_postgresql) _pg_field(connection, plan.collection, plan.revisionField).take else _column_name(plan.revisionField)
      val revisionvalue = if (_postgresql) s"(${PostgreSqlDialectDriver._revision_value_sql(revisioncolumn)})" else dialect.quoteIdentifier(revisioncolumn)
      val exclusions = plan.exclusionGuards.map {
        case EntityMutationExclusionGuard.EqualTo(fieldname, _) =>
          val column = dialect.quoteIdentifier(if (_postgresql) _pg_field(connection, plan.collection, fieldname).take else _column_name(fieldname))
          val parameter = if (_postgresql) _pg_guard_parameter(connection, plan.collection, fieldname).take else "?"
          s" AND ($column IS NULL OR $column <> $parameter)"
        case EntityMutationExclusionGuard.Present(fieldname) =>
          s" AND ${dialect.absentValueSql(if (_postgresql) _pg_field(connection, plan.collection, fieldname).take else _column_name(fieldname))}"
      }.mkString
      val equalities = plan.exclusionGuards.collect {
        case guard: EntityMutationExclusionGuard.EqualTo => guard
      }
      val tablesql = if (_postgresql) _pg_table_sql(connection, plan.collection) else dialect.quoteIdentifier(_table_name(plan.collection))
      val sql = s"DELETE FROM $tablesql WHERE ${dialect.quoteIdentifier("id")} = ? AND $revisionvalue = ?$exclusions AND ${dialect.entityRevisionGuardSql(revisioncolumn)}"
      val statement = _prepare_statement(connection, sql)
      try {
        statement.setString(1, plan.entryId.print)
        statement.setLong(2, plan.expectedRevision.value)
        equalities.zipWithIndex.foreach { case (guard, index) =>
          statement.setObject(3 + index, _column_value(guard.value))
        }
        statement.setLong(3 + equalities.size, EntityRevision.INITIAL.value)
        statement.setLong(4 + equalities.size, Long.MaxValue)
        statement.executeUpdate()
      } finally {
        statement.close()
      }
    }

  private def _delete(
    conn: Connection,
    collection: CollectionId,
    id: EntryId
  ): Consequence[Unit] =
    _ordinary_component_table_c(collection).flatMap { _ =>
      Consequence {
        val sql = if (_postgresql) PostgreSqlDialectDriver._delete_at_sql(_pg_table_sql(conn, collection))
          else dialect.deleteSql(_table_name(collection))
        val stmt = _prepare_statement(conn, sql)
        try {
          stmt.setString(1, id.print)
          stmt.executeUpdate()
        } finally {
          stmt.close()
        }
      }
    }

  private def _select(
    conn: Connection,
    collection: CollectionId,
    id: EntryId
  ): Consequence[Option[Record]] = {
    Consequence {
      if (_postgresql) PostgreSqlDialectDriver._select_by_id_at_sql(_pg_table_sql(conn, collection))
      else dialect.selectByIdSql(_table_name(collection))
    }.flatMap(sql => _select_with_sql(conn, collection, id, sql))
  }

  private def _select_with_sql(
    conn: Connection,
    collection: CollectionId,
    id: EntryId,
    sql: String
  ): Consequence[Option[Record]] =
    Consequence.run {
      val stmt = _prepare_statement(conn, sql)
      try {
        stmt.setString(1, id.print)
        val rs = stmt.executeQuery()
        try {
          if (rs.next())
            _record_from_result_set(collection, rs).map(record => Some(record))
          else
            Consequence.success(None)
        } finally {
          rs.close()
        }
      } finally {
        stmt.close()
      }
    }

  private def _search_empty(
    conn: Connection,
    collection: CollectionId,
    directive: QueryDirective
  ): Consequence[SearchResult] =
    for {
      _ <- if (_postgresql) _pg_columns(conn, collection).map(_ => ()) else Consequence.unit
      _ <- _ensure_query_columns(conn, collection, directive.query)
      r <- Consequence.run {
      val sql = if (_postgresql) _search_sql(collection, directive,
        Some(_pg_table_sql(conn, collection)), name => _pg_field(conn, collection, name).take)
        else _search_sql(collection, directive)
      val stmt = _prepare_statement(conn, sql.sql)
      try {
        _bind(stmt, sql.params)
        val rs = stmt.executeQuery()
        try {
          val buf = Vector.newBuilder[Record]
          var status: Consequence[Unit] = Consequence.unit
          while (status.isSuccess && rs.next()) {
            status = _record_from_result_set(collection, rs).map { record =>
              buf += record
              ()
            }
          }
          status.map { _ =>
            val records = buf.result()
            val range = directive.limit match {
              case QueryLimit.Unbounded => ResultRange.Exact
              case QueryLimit.Limit(n) => ResultRange.Limited(n)
            }
            SearchResult(records, range, None)
          }
        } finally {
          rs.close()
        }
      } finally {
        stmt.close()
      }
      }
    } yield r

  private def _search_sql(
    collection: CollectionId,
    directive: QueryDirective,
    tablesql: Option[String] = None,
    columnname: String => String = _column_name
  ): SqlDataStore.SqlStatement = {
    val select = directive.projection match {
      case QueryProjection.All =>
        "*"
      case QueryProjection.Fields(names) if names.isEmpty =>
        "*"
      case QueryProjection.Fields(names) =>
        val normalized = names.map(columnname).distinct
        ("id" +: normalized.filterNot(_ == "id")).map(dialect.quoteIdentifier).mkString(", ")
    }
    val order = directive.order match {
      case QueryOrder.None =>
        ""
      case QueryOrder.By(field, OrderDirection.Asc) =>
        s" ORDER BY ${dialect.quoteIdentifier(columnname(field))} ASC"
      case QueryOrder.By(field, OrderDirection.Desc) =>
        s" ORDER BY ${dialect.quoteIdentifier(columnname(field))} DESC"
    }
    val limit = directive.limit match {
      case QueryLimit.Unbounded =>
        ""
      case QueryLimit.Limit(n) =>
        s" LIMIT ${math.max(0, n)}"
    }
    val offset =
      if (directive.offset <= 0)
        ""
      else if (limit.nonEmpty)
        s" OFFSET ${directive.offset}"
      else if (_postgresql)
        s" OFFSET ${directive.offset}"
      else
        s" LIMIT -1 OFFSET ${directive.offset}"
    val where = _where_sql(directive.query, columnname)
    SqlDataStore.SqlStatement(
      s"SELECT $select FROM ${tablesql.getOrElse(dialect.quoteIdentifier(_table_name(collection)))}${where.sql}$order$limit$offset",
      where.params
    )
  }

  private def _count(
    conn: Connection,
    collection: CollectionId,
    directive: QueryDirective
  ): Consequence[Int] =
    for {
      _ <- _ensure_query_columns(conn, collection, directive.query)
      r <- Consequence {
      val sql = if (_postgresql) _count_sql(collection, directive,
        Some(_pg_table_sql(conn, collection)), name => _pg_field(conn, collection, name).take)
        else _count_sql(collection, directive)
      val stmt = _prepare_statement(conn, sql.sql)
      try {
        _bind(stmt, sql.params)
        val rs = stmt.executeQuery()
        try {
          if (rs.next()) rs.getInt(1) else 0
        } finally {
          rs.close()
        }
      } finally {
        stmt.close()
      }
      }
    } yield r

  private def _ensure_query_columns(
    conn: Connection,
    collection: CollectionId,
    query: Query
  ): Consequence[Unit] = {
    val columns = _query_columns(query)
      .map(_column_name)
      .distinct
      .filterNot(_ == "id")
      .map(_ -> "")
    if (columns.isEmpty)
      Consequence.unit
    else
      _ensure_table(conn, collection, columns)
  }

  private def _query_columns(
    query: Query
  ): Vector[String] =
    query match {
      case Query.Empty => Vector.empty
      case Query.Expr(expr) => _expr_columns(expr)
    }

  private def _expr_columns(
    expr: EntityQuery.Expr
  ): Vector[String] =
    expr match {
      case EntityQuery.True | EntityQuery.False => Vector.empty
      case EntityQuery.And(items) => items.flatMap(_expr_columns)
      case EntityQuery.Or(items) => items.flatMap(_expr_columns)
      case EntityQuery.Not(item) => _expr_columns(item)
      case EntityQuery.Eq(path, _) => Vector(path)
      case EntityQuery.Ne(path, _) => Vector(path)
      case EntityQuery.Gt(path, _) => Vector(path)
      case EntityQuery.Gte(path, _) => Vector(path)
      case EntityQuery.Lt(path, _) => Vector(path)
      case EntityQuery.Lte(path, _) => Vector(path)
      case EntityQuery.Contains(path, _, _) => Vector(path)
      case EntityQuery.StartsWith(path, _, _) => Vector(path)
      case EntityQuery.EndsWith(path, _, _) => Vector(path)
      case EntityQuery.Like(path, _, _) => Vector(path)
      case EntityQuery.IsNull(path) => Vector(path)
      case EntityQuery.IsNotNull(path) => Vector(path)
      case _ => Vector.empty
    }

  private def _count_sql(
    collection: CollectionId,
    directive: QueryDirective,
    tablesql: Option[String] = None,
    columnname: String => String = _column_name
  ): SqlDataStore.SqlStatement = {
    val where = _where_sql(directive.query, columnname)
    SqlDataStore.SqlStatement(
      s"SELECT COUNT(*) FROM ${tablesql.getOrElse(dialect.quoteIdentifier(_table_name(collection)))}${where.sql}",
      where.params
    )
  }

  private def _where_sql(query: Query, columnname: String => String = _column_name): SqlDataStore.SqlStatement =
    query match {
      case Query.Empty =>
        SqlDataStore.SqlStatement.empty
      case Query.Expr(expr) =>
        _expr_sql(expr, columnname) match {
          case SqlDataStore.SqlStatement.Empty => SqlDataStore.SqlStatement.empty
          case x => x.copy(sql = s" WHERE ${x.sql}")
        }
    }

  private def _expr_sql(expr: EntityQuery.Expr, columnname: String => String = _column_name): SqlDataStore.SqlStatement =
    expr match {
      case EntityQuery.True =>
        SqlDataStore.SqlStatement.Empty
      case EntityQuery.False =>
        SqlDataStore.SqlStatement("1 = 0")
      case EntityQuery.And(items) =>
        _join_expr(items, "AND", columnname)
      case EntityQuery.Or(items) =>
        _join_expr(items, "OR", columnname)
      case EntityQuery.Not(item) =>
        val x = _expr_sql(item, columnname)
        if (x.isEmpty) SqlDataStore.SqlStatement.Empty else x.copy(sql = s"NOT (${x.sql})")
      case EntityQuery.Eq(path, value) =>
        _binary(path, "=", value, columnname)
      case EntityQuery.Ne(path, value) =>
        _binary(path, "<>", value, columnname)
      case EntityQuery.Gt(path, value) =>
        _binary(path, ">", value, columnname)
      case EntityQuery.Gte(path, value) =>
        _binary(path, ">=", value, columnname)
      case EntityQuery.Lt(path, value) =>
        _binary(path, "<", value, columnname)
      case EntityQuery.Lte(path, value) =>
        _binary(path, "<=", value, columnname)
      case EntityQuery.Contains(path, value, caseinsensitive) =>
        _literal_like(path, value, "%", "%", caseinsensitive, columnname)
      case EntityQuery.StartsWith(path, value, caseinsensitive) =>
        _literal_like(path, value, "", "%", caseinsensitive, columnname)
      case EntityQuery.EndsWith(path, value, caseinsensitive) =>
        _literal_like(path, value, "%", "", caseinsensitive, columnname)
      case EntityQuery.Like(path, pattern, caseinsensitive) =>
        _like(path, pattern, caseinsensitive, columnname)
      case EntityQuery.IsNull(path) =>
        SqlDataStore.SqlStatement(s"${dialect.quoteIdentifier(columnname(path))} IS NULL")
      case EntityQuery.IsNotNull(path) =>
        SqlDataStore.SqlStatement(s"${dialect.quoteIdentifier(columnname(path))} IS NOT NULL")
      case _ =>
        SqlDataStore.SqlStatement.Empty
    }

  private def _join_expr(
    items: Vector[EntityQuery.Expr],
    op: String,
    columnname: String => String = _column_name
  ): SqlDataStore.SqlStatement = {
    val xs = items.map(item => _expr_sql(item, columnname)).filterNot(_.isEmpty)
    if (xs.isEmpty)
      SqlDataStore.SqlStatement.Empty
    else
      SqlDataStore.SqlStatement(
        xs.map(x => s"(${x.sql})").mkString(s" $op "),
        xs.flatMap(_.params)
      )
  }

  private def _binary(path: String, op: String, value: Any, columnname: String => String = _column_name): SqlDataStore.SqlStatement =
    SqlDataStore.SqlStatement(s"${dialect.quoteIdentifier(columnname(path))} $op ?", Vector(_column_value(value)))

  private def _literal_like(
    path: String,
    value: String,
    prefix: String,
    suffix: String,
    caseinsensitive: Boolean,
    columnname: String => String
  ): SqlDataStore.SqlStatement = {
    val escaped = new java.lang.StringBuilder()
    java.lang.String.valueOf(value).foreach {
      case '!' => escaped.append("!!")
      case '%' => escaped.append("!%")
      case '_' => escaped.append("!_")
      case unit => escaped.append(unit)
    }
    val statement = _like(path, prefix + escaped.toString + suffix, caseinsensitive, columnname)
    statement.copy(sql = statement.sql + " ESCAPE '!'")
  }

  private def _like(path: String, pattern: String, caseinsensitive: Boolean, columnname: String => String = _column_name): SqlDataStore.SqlStatement =
    if (caseinsensitive)
      SqlDataStore.SqlStatement(s"LOWER(${dialect.quoteIdentifier(columnname(path))}) LIKE LOWER(?)", Vector(pattern))
    else
      SqlDataStore.SqlStatement(s"${dialect.quoteIdentifier(columnname(path))} LIKE ?", Vector(pattern))

  private def _column_ref(path: String): String =
    dialect.quoteIdentifier(_column_name(path))

  private def _bind(stmt: PreparedStatement, params: Vector[Any]): Unit =
    params.zipWithIndex.foreach { case (value, index) =>
      stmt.setObject(index + 1, value)
    }

  private def _record_from_result_set(
    collection: CollectionId,
    rs: java.sql.ResultSet
  ): Consequence[Record] =
    _record_codec.recordFromResultSetC(collection, rs)

  private def _column_name(name: String): String =
    _record_codec.columnName(name)
}

object SqlDataStore {
  private[cncf] final case class ComponentCollectionCut[A](owner: String, store: String,
    epoch: String, lastSequence: Long, rows: Vector[A])
  /** Collection cuts must not reserve the writer while their read snapshot is open. */
  private[cncf] def readDeferredCollectionSnapshotC[A](connection: Connection)(body: => Consequence[A]): Consequence[A] = {
    val sqlite = connection.unwrap(classOf[org.sqlite.SQLiteConnection])
    val config = sqlite.getConnectionConfig
    val mode = config.getTransactionMode
    if (!connection.getAutoCommit)
      throw new IllegalStateException("Collection snapshot requires an idle connection")
    config.setTransactionMode(org.sqlite.SQLiteConfig.TransactionMode.DEFERRED)
    try readSnapshotC(connection)(body)
    finally config.setTransactionMode(mode)
  }
  /** Keep authority and data reads on the same SQLite snapshot without
    * committing a transaction or leaving connection state changed.
    */
  private[cncf] def readSnapshotC[A](connection: Connection)(body: => Consequence[A]): Consequence[A] = {
    val autoCommit = connection.getAutoCommit
    connection.setAutoCommit(false)
    try body
    finally {
      try connection.rollback()
      finally connection.setAutoCommit(autoCommit)
    }
  }
  private[sql] final case class EntityCreateAddress(table: String, exists: Boolean,
    schema: Option[String] = None, oid: Option[Long] = None) {
    private[sql] def _qualified_sql: String = schema.map(PostgreSqlDialectDriver.quoteIdentifier).map(_ + ".").getOrElse("") + PostgreSqlDialectDriver.quoteIdentifier(table)
    private[sql] def _same_relation(other: EntityCreateAddress): Boolean =
      if (oid.nonEmpty && other.oid.nonEmpty) oid == other.oid else schema == other.schema && table == other.table
  }
  private[sql] final case class EntityCreateCollation(charset: Option[String], collation: String,
    namespace: Option[String] = None, primarykey: Option[String] = None)

  sealed trait DialectSelection {
    def resolve(jdbcUrl: String): SqlDialectDriver
  }
  case object Auto extends DialectSelection {
    def resolve(jdbcUrl: String): SqlDialectDriver =
      dialectFromJdbcUrl(jdbcUrl) match {
        case Auto => throw new IllegalArgumentException(s"Unsupported JDBC dialect: $jdbcUrl")
        case other => other.resolve(jdbcUrl)
      }
  }
  case object Sqlite extends DialectSelection {
    def resolve(jdbcUrl: String): SqlDialectDriver = SqliteDialectDriver
  }
  case object Mysql extends DialectSelection {
    def resolve(jdbcUrl: String): SqlDialectDriver = MySqlDialectDriver
  }
  case object Postgresql extends DialectSelection {
    def resolve(jdbcUrl: String): SqlDialectDriver =
      if (dialectFromJdbcUrl(jdbcUrl) == Postgresql) PostgreSqlDialectDriver
      else throw new IllegalArgumentException("PostgreSQL dialect requires a PostgreSQL JDBC URL")
  }

  final case class SqlStatement(
    sql: String,
    params: Vector[Any] = Vector.empty
  ) {
    def isEmpty: Boolean = sql.isEmpty
  }

  object SqlStatement {
    val Empty: SqlStatement = SqlStatement("")
    val empty: SqlStatement = Empty
  }

  final case class Config(
    normalizeColumnNames: Boolean = false,
    exactOwnerCollections: Set[String] = Set.empty
  )

  def dialectFromJdbcUrl(jdbcUrl: String): DialectSelection = {
    val lower = Option(jdbcUrl).getOrElse("").trim.toLowerCase(java.util.Locale.ROOT)
    if (lower.startsWith("jdbc:mysql:") || lower.startsWith("jdbc:mariadb:"))
      Mysql
    else if (lower.startsWith("jdbc:sqlite:"))
      Sqlite
    else if (lower.startsWith("jdbc:postgresql:"))
      Postgresql
    else
      Auto
  }

  def jdbc(
    jdbcUrl: String,
    dialect: DialectSelection = Auto,
    username: Option[String] = None,
    password: Option[String] = None,
    driverClassName: Option[String] = None,
    recorder: CommitRecorder = CommitRecorder.noop,
    config: Config = Config()
  ): SqlDataStore =
    _or_throw(jdbcC(jdbcUrl, dialect, username, password, driverClassName, recorder, config))

  /** Structured alternative to the legacy throwing JDBC factory. */
  def jdbcC(
    jdbcUrl: String,
    dialect: DialectSelection = Auto,
    username: Option[String] = None,
    password: Option[String] = None,
    driverClassName: Option[String] = None,
    recorder: CommitRecorder = CommitRecorder.noop,
    config: Config = Config()
  ): Consequence[SqlDataStore] =
    Consequence {
    val resolveddialect = dialect.resolve(jdbcUrl)
    val hikariconfig = new HikariConfig()
    hikariconfig.setJdbcUrl(jdbcUrl)
    username.foreach(hikariconfig.setUsername)
    password.foreach(hikariconfig.setPassword)
    driverClassName.orElse(if (resolveddialect eq PostgreSqlDialectDriver) Some("org.postgresql.Driver") else None).foreach(hikariconfig.setDriverClassName)
    _configure_sqlite_transactions(hikariconfig, resolveddialect)
    hikariconfig.setMaximumPoolSize(4)
    val datasource = new HikariDataSource(hikariconfig)
    _owned(resolveddialect, datasource, recorder, config)
  }

  def sqlite(
    path: String,
    recorder: CommitRecorder = CommitRecorder.noop,
    config: Config = Config()
  ): SqlDataStore =
    _or_throw(sqliteC(path, recorder, config))

  /** Structured alternative to the legacy throwing SQLite factory. */
  def sqliteC(
    path: String,
    recorder: CommitRecorder = CommitRecorder.noop,
    config: Config = Config()
  ): Consequence[SqlDataStore] =
    Consequence {
    val hikariconfig = new HikariConfig()
    val jdbcurl =
      if (path == ":memory:")
        "jdbc:sqlite::memory:"
      else
        s"jdbc:sqlite:$path"
    hikariconfig.setJdbcUrl(jdbcurl)
    hikariconfig.setDriverClassName("org.sqlite.JDBC")
    _configure_sqlite_transactions(
      hikariconfig,
      SqliteDialectDriver
    )
    hikariconfig.setMaximumPoolSize(4)
    val datasource = new HikariDataSource(hikariconfig)
    _owned(SqliteDialectDriver, datasource, recorder, config)
  }

  /**
   * Explicit infrastructure ownership transfer for an already-created
   * datasource. The primary constructor intentionally remains non-owning.
   */
  def owning(
    dialect: SqlDialectDriver,
    datasource: DataSource,
    close: () => Unit,
    recorder: CommitRecorder = CommitRecorder.noop,
    config: Config = Config()
  ): SqlDataStore =
    _owned(dialect, datasource, recorder, config, close)

  /**
   * Creates an unpublished resource for SystemNode registration.  The caller
   * transfers it to the registry; a datastore view created from the resource
   * is deliberately non-owning.
   */
  private[cncf] def managedJdbcResourceC(
    jdbcUrl: String,
    dialect: DialectSelection = Auto,
    username: Option[String] = None,
    password: Option[String] = None,
    driverClassName: Option[String] = None
  ): Consequence[ManagedSqlDataStoreResource] =
    Consequence {
      val resolveddialect = dialect.resolve(jdbcUrl)
      val hikariconfig = new HikariConfig()
      hikariconfig.setJdbcUrl(jdbcUrl)
      username.foreach(hikariconfig.setUsername)
      password.foreach(hikariconfig.setPassword)
      driverClassName.orElse(if (resolveddialect eq PostgreSqlDialectDriver) Some("org.postgresql.Driver") else None).foreach(hikariconfig.setDriverClassName)
      _configure_sqlite_transactions(hikariconfig, resolveddialect)
      hikariconfig.setMaximumPoolSize(4)
      val datasource = new HikariDataSource(hikariconfig)
      ManagedSqlDataStoreResource.hikari(datasource, () => datasource.close())
    }

  private[cncf] def managedSqliteResourceC(
    path: String
  ): Consequence[ManagedSqlDataStoreResource] =
    Consequence {
      // File URIs bypass Xerial's create/delete preflight race on first open:
      // https://github.com/xerial/sqlite-jdbc/blob/3.45.2.0/src/main/java/org/sqlite/SQLiteConnection.java#L245-L249
      if (path == ":memory:" || path.startsWith("file:")) s"jdbc:sqlite:$path"
      else s"jdbc:sqlite:${java.nio.file.Path.of(path).toAbsolutePath.normalize.toUri.toASCIIString}"
    }.flatMap { jdbcurl =>
      managedJdbcResourceC(
        jdbcUrl = jdbcurl,
        dialect = Sqlite,
        driverClassName = Some("org.sqlite.JDBC")
      )
    }

  private[cncf] def managedView(
    resource: ManagedSqlDataStoreResource,
    jdbcUrl: String,
    dialect: DialectSelection,
    admission: () => Consequence[Unit],
    recorder: CommitRecorder = CommitRecorder.noop,
    config: Config = Config()
  ): SqlDataStore =
    val store = new SqlDataStore(dialect.resolve(jdbcUrl), resource.datasource, recorder, config)
    store.useManagedResource(resource, admission)
    store

  private def _owned(
    dialect: SqlDialectDriver,
    datasource: DataSource,
    recorder: CommitRecorder,
    config: Config
  ): SqlDataStore =
    _owned(dialect, datasource, recorder, config, () => datasource match {
      case hikari: HikariDataSource => hikari.close()
      case _ => throw new IllegalStateException("owned SQL datasource requires an explicit close action")
    })

  private def _owned(
    dialect: SqlDialectDriver,
    datasource: DataSource,
    recorder: CommitRecorder,
    config: Config,
    close: () => Unit
  ): SqlDataStore = {
    val resource = ManagedSqlDataStoreResource.hikari(datasource, close)
    ManagedSqlDataStoreResource.closeUnpublished(resource) {
      val store = new SqlDataStore(dialect, datasource, recorder, config)
      store.adoptManagedResource(resource)
      store
    }
  }

  private def _or_throw(result: Consequence[SqlDataStore]): SqlDataStore =
    result match {
      case Consequence.Success(store) => store
      case Consequence.Failure(conclusion) =>
        throw conclusion.getException.getOrElse(new IllegalStateException(conclusion.display))
    }

  private def _configure_sqlite_transactions(
    hikariconfig: HikariConfig,
    resolveddialect: SqlDialectDriver
  ): Unit =
    if (resolveddialect.name == SqliteDialectDriver.name) {
      hikariconfig.addDataSourceProperty("busy_timeout", "10000")
      hikariconfig.addDataSourceProperty("transaction_mode", "IMMEDIATE")
    }
}
