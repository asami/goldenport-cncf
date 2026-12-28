package org.goldenport.cncf.datastore.sql

import java.sql.{Connection, ResultSet}
import java.util.Locale
import scala.util.Using
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.entity.EntityOwnerReference
import org.goldenport.cncf.security.AuthenticationProviderIdentity
import org.simplemodeling.model.datatype.{EntityCollectionId, EntityId}

/** Writes owner bindings already adjudicated by the owner of an offline SQLite
  * copy. The caller owns the connection, surrounding transaction and evidence.
  */
object SqliteExactOwnerMigration {
  final case class VerifiedOwnerBinding(
    collection: EntityCollectionId,
    entityId: String,
    expectedLegacyOwner: String,
    principalId: String
  )

  final case class Result(written: Int, alreadyBound: Int)

  def bindVerifiedOwnersC(
    connection: Connection,
    exactOwnerCollections: Set[EntityCollectionId],
    provider: AuthenticationProviderIdentity,
    bindings: Vector[VerifiedOwnerBinding]
  ): Consequence[Result] = Consequence {
    _require(connection != null && !connection.getAutoCommit &&
      connection.getMetaData.getDatabaseProductName.equalsIgnoreCase("SQLite"),
      "Exact owner migration requires a caller-owned SQLite transaction")
    _validate_scope(exactOwnerCollections, provider, bindings)
    if (bindings.isEmpty) Result(0, 0)
    else {
      val checkpoint = connection.setSavepoint()
      try {
        val result = bindings.groupBy(_.collection).toVector.sortBy(_._1.print)
          .foldLeft(Result(0, 0)) { case (result, (collection, rows)) =>
            val table = "main." + SqliteDialectDriver.quoteIdentifier(collection.name)
            _prepare_table(connection, collection.name, table)
            rows.foldLeft(result) { (current, binding) =>
              if (_bind(connection, table, provider, binding))
                current.copy(written = current.written + 1)
              else current.copy(alreadyBound = current.alreadyBound + 1)
            }
          }
        connection.releaseSavepoint(checkpoint)
        result
      } catch {
        case NonFatal(error) =>
          try {
            connection.rollback(checkpoint)
            connection.releaseSavepoint(checkpoint)
          } catch {
            case NonFatal(cleanup) => error.addSuppressed(cleanup)
          }
          throw error
      }
    }
  }

  private def _validate_scope(
    collections: Set[EntityCollectionId],
    provider: AuthenticationProviderIdentity,
    bindings: Vector[VerifiedOwnerBinding]
  ): Unit = {
    _require(collections != null && collections.forall(collection =>
      collection != null && EntityCollectionId.parse(collection.print).toOption.contains(collection)),
      "Exact owner migration requires canonical collection identities")
    _require(collections.map(_.name.toLowerCase(Locale.ROOT)).size == collections.size,
      "Exact owner migration collection tables must be distinct")
    _require(provider != null && Vector(provider.bindingName, provider.providerName, provider.componentName)
      .forall(_nonblank), "Exact owner migration requires the selected provider identity")
    _require(bindings != null && bindings.forall { binding =>
      binding != null && collections.contains(binding.collection) &&
        _nonblank(binding.expectedLegacyOwner) && _nonblank(binding.principalId) &&
        EntityId.parse(binding.entityId).toOption.exists(id =>
          id.print == binding.entityId && id.collection == binding.collection)
    }, "Exact owner migration requires verified bindings for canonical rows in the selected collections")
    _require(bindings.map(_.entityId).distinct.size == bindings.size,
      "Exact owner migration contains duplicate rows")
  }

  private def _prepare_table(connection: Connection, name: String, table: String): Unit = {
    val quotedname = SqliteDialectDriver.quoteIdentifier(name)
    val ordinary = Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery(s"PRAGMA main.table_list($quotedname)")) { rows =>
        rows.next() && rows.getString("schema") == "main" &&
          rows.getString("name") == name && rows.getString("type") == "table" && !rows.next()
      }
    }
    _require(ordinary, "Exact owner migration requires an ordinary main SQLite table")
    val triggers = _query(connection,
      "SELECT 1 FROM main.sqlite_schema WHERE type = 'trigger' AND tbl_name = ? COLLATE NOCASE " +
        "UNION ALL SELECT 1 FROM temp.sqlite_schema WHERE type = 'trigger' AND tbl_name = ? COLLATE NOCASE",
      name, name)(_.next())
    _require(!triggers, "Exact owner migration does not write tables with triggers")
    val columns = _query(connection,
      """SELECT name, type, pk, hidden, "notnull", dflt_value FROM pragma_table_xinfo(?, 'main')""", name) { rows =>
      val result = Vector.newBuilder[Column]
      while (rows.next())
        result += Column(rows.getString(1), rows.getString(2), rows.getInt(3), rows.getInt(4),
          rows.getInt(5) != 0, Option(rows.getString(6)))
      result.result()
    }
    _require(columns.forall(_.hidden == 0) &&
      columns.filter(_.primary > 0).map(_.name) == Vector("id") &&
      columns.exists(_.name == "owner_id"),
      "Exact owner migration requires ordinary entity columns")
    columns.find(_.name.equalsIgnoreCase(EntityOwnerReference.field)) match {
      case Some(column) =>
        _require(column.name == EntityOwnerReference.field &&
          column.declared == EntityOwnerReference.declaredType &&
          column.hidden == 0 && !column.required && column.default.isEmpty,
          "Exact owner migration found an incompatible managed column")
      case None =>
        Using.resource(connection.createStatement())(_.executeUpdate(
          s"ALTER TABLE $table ADD COLUMN ${EntityOwnerReference.field} ${EntityOwnerReference.declaredType}"))
        ()
    }
  }

  private def _bind(
    connection: Connection,
    table: String,
    provider: AuthenticationProviderIdentity,
    binding: VerifiedOwnerBinding
  ): Boolean = {
    val field = EntityOwnerReference.field
    val reference = EntityOwnerReference.V1(binding.entityId, provider, binding.principalId)
    val previous = _query(connection,
      s"SELECT owner_id, typeof(owner_id), $field, typeof($field) FROM $table WHERE id = ? COLLATE BINARY",
      binding.entityId) { rows =>
      _require(rows.next() && rows.getString(2) == "text" &&
        rows.getString(1) == binding.expectedLegacyOwner,
        "Exact owner migration row or its verified legacy scalar does not match")
      val existing = Option(rows.getString(3))
      _require(existing.isEmpty || rows.getString(4) == "text",
        "Exact owner migration found an invalid existing reference")
      _require(!rows.next(), "Exact owner migration found an ambiguous row")
      existing
    }
    previous match {
      case Some(value) =>
        _require(EntityOwnerReference.decode(value, binding.entityId).contains(reference),
          "Exact owner migration found an invalid or conflicting existing reference")
        false
      case None =>
        val updated = Using.resource(connection.prepareStatement(
          s"UPDATE OR ABORT $table SET $field = ? WHERE id = ? COLLATE BINARY AND owner_id = ? COLLATE BINARY AND $field IS NULL"
        )) { statement =>
          statement.setString(1, reference.encode)
          statement.setString(2, binding.entityId)
          statement.setString(3, binding.expectedLegacyOwner)
          statement.executeUpdate()
        }
        _require(updated == 1, "Exact owner migration did not bind exactly one verified row")
        true
    }
  }

  private def _query[A](connection: Connection, sql: String, args: String*)(read: ResultSet => A): A =
    Using.resource(connection.prepareStatement(sql)) { statement =>
      args.zipWithIndex.foreach { case (value, index) => statement.setString(index + 1, value) }
      Using.resource(statement.executeQuery())(read)
    }

  private def _nonblank(value: String): Boolean =
    value != null && value.nonEmpty && value.trim == value && !value.exists(_.isControl)

  private def _require(condition: Boolean, message: String): Unit =
    if (!condition) Consequence.configurationInvalid[Unit](message).RAISE

  private final case class Column(name: String, declared: String, primary: Int,
    hidden: Int, required: Boolean, default: Option[String])
}
