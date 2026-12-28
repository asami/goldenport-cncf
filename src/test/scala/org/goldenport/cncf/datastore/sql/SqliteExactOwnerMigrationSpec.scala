package org.goldenport.cncf.datastore.sql

import java.nio.file.Files
import java.sql.{Connection, DriverManager}
import scala.util.Using
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.DataStore
import org.goldenport.cncf.entity.EntityOwnerReference
import org.goldenport.cncf.security.AuthenticationProviderIdentity
import org.simplemodeling.model.datatype.EntityCollectionId
import org.scalatest.GivenWhenThen
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

final class SqliteExactOwnerMigrationSpec extends AnyWordSpec with Matchers with GivenWhenThen {
  import SqliteExactOwnerMigration.*

  private val _collection = EntityCollectionId("major", "minor", "notification")
  private val _id = org.goldenport.cncf.EntityIdFixtureBridge.fromParts(
    "fixture", "offline", _collection, entropy = "one")
  private val _provider = AuthenticationProviderIdentity("user-account", "standard", "accounts")
  private val _binding = VerifiedOwnerBinding(_collection, _id.print, "id_123", "123")

  "Offline exact owner binding" should {
    "persist the existing V1 representation and leave the owner, ACL and revision intact" in {
      Given("an exclusively owned old destination copy with no managed reference column")
      val path = Files.createTempFile("cncf-owner-migration", ".db")
      try {
        Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$path")) { connection =>
          _setup(connection)
          connection.setAutoCommit(false)
          When("the migration writes and replays the same verified binding")
          bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding)).TAKE shouldBe Result(1, 0)
          bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding)).TAKE shouldBe Result(0, 1)
          connection.commit()
        }
        Then("normal SQLite readback admits the V1 marker and preserves row metadata")
        given ExecutionContext = ExecutionContext.test()
        val store = SqlDataStore.sqlite(path.toString, config =
          SqlDataStore.Config(exactOwnerCollections = Set(_collection.print)))
        try {
          val row = store.load(DataStore.CollectionId.EntityStore(_collection), DataStore.EntryId(_id)).TAKE.get
          row.getAny(EntityOwnerReference.field) shouldBe Some(EntityOwnerReference.V1(_id.print, _provider, "123"))
          row.getString("owner_id") shouldBe Some("id_123")
          row.getString("permission") shouldBe Some("existing-acl")
          row.getLong("revision") shouldBe Some(7L)
        } finally store.closeC()
      } finally Files.deleteIfExists(path)
    }

    "roll back only the batch when a later row no longer matches the verified owner" in {
      Given("a transaction with unrelated work and two rows, one with a changed owner")
      _with_database { connection =>
        val second = org.goldenport.cncf.EntityIdFixtureBridge.fromParts(
          "fixture", "offline", _collection, entropy = "two")
        _insert(connection, second.print, "other")
        connection.setAutoCommit(false)
        _execute(connection, "UPDATE notification SET revision = 8")
        When("a batch first binds the matching row and then encounters the stale evidence")
        val result = bindVerifiedOwnersC(connection, Set(_collection), _provider,
          Vector(_binding, _binding.copy(entityId = second.print)))
        Then("the managed column and both mutations roll back, but the caller's prior work remains")
        result.isSuccess shouldBe false
        _read(connection, "SELECT count(*) FROM pragma_table_info('notification') WHERE name='cncf_owner_reference_v1'") shouldBe "0"
        _read(connection, "SELECT min(revision) FROM notification") shouldBe "8"
        connection.rollback()
        _read(connection, "SELECT min(revision) FROM notification") shouldBe "7"
      }
    }

    "reject wrong namespace, duplicates, autocommit and a changed provider reference" in {
      Given("a copied table and an exact opt-in scope")
      _with_database { connection =>
        When("invalid requests and a conflicting provider are passed to the same offline entry point")
        bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding)).isSuccess shouldBe false
        connection.setAutoCommit(false)
        val foreign = _collection.copy(minor = "other")
        val rejected = Vector(
          bindVerifiedOwnersC(connection, Set(foreign), _provider, Vector(_binding.copy(collection = foreign))),
          bindVerifiedOwnersC(connection, Set(_collection, foreign), _provider, Vector(_binding)),
          bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding, _binding)),
          bindVerifiedOwnersC(connection, Set(_collection), _provider.copy(bindingName = ""), Vector(_binding)),
          bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding.copy(expectedLegacyOwner = "ID_123")))
        )
        Then("none of the invalid requests binds the row or changes the schema")
        rejected.foreach(_.isSuccess shouldBe false)
        _read(connection, "SELECT count(*) FROM pragma_table_info('notification') WHERE name='cncf_owner_reference_v1'") shouldBe "0"
        bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding)).TAKE shouldBe Result(1, 0)
        bindVerifiedOwnersC(connection, Set(_collection), _provider.copy(bindingName = "different"),
          Vector(_binding)).isSuccess shouldBe false
        _read(connection, "SELECT cncf_owner_reference_v1 FROM notification") shouldBe
          EntityOwnerReference.V1(_id.print, _provider, "123").encode
      }
    }

    "preserve corrupt or wrong-typed managed state and reject trigger-backed writes" in {
      Given("old schemas with a wrong declared type, invalid stored claim, a trigger, or a generated column")
      val ddl = Vector(
        "ALTER TABLE notification ADD COLUMN cncf_owner_reference_v1 TEXT",
        s"ALTER TABLE notification ADD COLUMN cncf_owner_reference_v1 ${EntityOwnerReference.declaredType}",
        "CREATE TEMP TRIGGER migration_side_effect AFTER UPDATE ON main.notification BEGIN UPDATE notification SET permission='changed'; END",
        "ALTER TABLE notification ADD COLUMN derived_acl TEXT GENERATED ALWAYS AS (permission || ':derived') VIRTUAL"
      )
      ddl.zipWithIndex.foreach { case (sql, index) =>
        _with_database { connection =>
          _execute(connection, sql)
          if (index < 2)
            _execute(connection, "UPDATE notification SET cncf_owner_reference_v1 = 'invalid'")
          connection.setAutoCommit(false)
          When("migration encounters an incompatible destination")
          val result = bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding))
          Then("the unsafe write is rejected and existing row content is preserved")
          result.isSuccess shouldBe false
          _read(connection, "SELECT permission FROM notification") shouldBe "existing-acl"
          if (index < 2)
            _read(connection, "SELECT cncf_owner_reference_v1 FROM notification") shouldBe "invalid"
        }
      }
    }

    "override table conflict policies that could delete a row or roll back unrelated work" in {
      Vector("REPLACE", "ROLLBACK").foreach { conflict =>
        Given(s"a managed column with UNIQUE ON CONFLICT $conflict, and a copied invalid reference on another row")
        Using.resource(DriverManager.getConnection("jdbc:sqlite::memory:")) { connection =>
          _execute(connection, "CREATE TABLE notification (id TEXT PRIMARY KEY, owner_id TEXT, permission TEXT," +
            s" revision INTEGER, cncf_owner_reference_v1 ${EntityOwnerReference.declaredType} UNIQUE ON CONFLICT $conflict)")
          val reference = EntityOwnerReference.V1(_id.print, _provider, "123").encode
          Using.resource(connection.prepareStatement(
            "INSERT INTO notification VALUES (?, 'id_123', 'existing-acl', 7, ?)"
          )) { statement =>
            statement.setString(1, _id.print)
            statement.setString(2, null)
            statement.executeUpdate()
            statement.setString(1, "foreign-row")
            statement.setString(2, reference)
            statement.executeUpdate()
          }
          connection.setAutoCommit(false)
          _execute(connection, "UPDATE notification SET revision = 8")
          When("the verified binding collides with the invalid marker on the other row")
          bindVerifiedOwnersC(connection, Set(_collection), _provider, Vector(_binding)).isSuccess shouldBe false
          Then("both rows and the caller's earlier work are still present")
          _read(connection, "SELECT count(*) FROM notification") shouldBe "2"
          _read(connection, "SELECT min(revision) FROM notification") shouldBe "8"
          _read(connection, "SELECT count(*) FROM notification WHERE cncf_owner_reference_v1 IS NULL") shouldBe "1"
          connection.rollback()
          _read(connection, "SELECT min(revision) FROM notification") shouldBe "7"
        }
      }
    }
  }

  private def _with_database(body: Connection => Unit): Unit =
    Using.resource(DriverManager.getConnection("jdbc:sqlite::memory:")) { connection =>
      _setup(connection)
      body(connection)
    }

  private def _setup(connection: Connection): Unit = {
    _execute(connection, "CREATE TABLE notification (id TEXT PRIMARY KEY, owner_id TEXT COLLATE NOCASE, permission TEXT, revision INTEGER)")
    _insert(connection, _id.print, "id_123")
  }

  private def _insert(connection: Connection, id: String, owner: String): Unit =
    Using.resource(connection.prepareStatement("INSERT INTO notification VALUES (?, ?, 'existing-acl', 7)")) { statement =>
      statement.setString(1, id)
      statement.setString(2, owner)
      statement.executeUpdate()
      ()
    }

  private def _execute(connection: Connection, sql: String): Unit =
    Using.resource(connection.createStatement()) { statement =>
      statement.execute(sql)
      ()
    }

  private def _read(connection: Connection, sql: String): String =
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery(sql)) { rows =>
        rows.next() shouldBe true
        rows.getString(1)
      }
    }
}
