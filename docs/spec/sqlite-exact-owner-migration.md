# Offline SQLite exact-owner binding

Correlation `notification-061-persistence-metadata-artscene-013`.

`org.goldenport.cncf.datastore.sql.SqliteExactOwnerMigration.bindVerifiedOwnersC`
accepts the following inputs:

```scala
def bindVerifiedOwnersC(
  connection: java.sql.Connection,
  exactOwnerCollections: Set[EntityCollectionId],
  provider: AuthenticationProviderIdentity,
  bindings: Vector[VerifiedOwnerBinding]
): Consequence[Result]

final case class VerifiedOwnerBinding(
  collection: EntityCollectionId,
  entityId: String,
  expectedLegacyOwner: String,
  principalId: String
)

final case class Result(written: Int, alreadyBound: Int)
```

Use this API from the offline migration owner on its exclusively owned SQLite
destination copy, in the caller's open transaction with auto-commit disabled.
The caller resolves and checks each canonical account and provider principal
against trusted account evidence before calling. In particular, matching an
`id_…` string to a principal by itself does not supply such evidence.
`expectedLegacyOwner` is the exact scalar observed in the destination row.
The provider identifies the trusted deployment binding selected for this batch.

The batch accepts unique, exact opted-in collection identities and exact
canonical Entity IDs belonging to those collections. SQLite tables must be
ordinary tables in the main database, have a single `id` primary key, and
expose the existing `owner_id` column. The API checks the legacy scalar by
exact text equality, creates the nullable managed V1 column when absent, and
requires the canonical SQLite declared type when it already exists. A valid
matching V1 reference is idempotent. Missing rows, wrong or changed owners,
invalid or conflicting references, triggers, and hidden or generated columns
reject the batch. The write sets only the managed reference, using the existing
V1 encoder. It does not change `owner_id`, permission, revision or lifecycle
columns. The update uses SQLite's ABORT conflict policy so a schema's default
REPLACE or ROLLBACK policy cannot delete another row or abort the outer transaction.

A savepoint makes this batch independent of the caller's surrounding work.
Batch failure rolls back its column creation and bindings. The caller still
owns the outer transaction, commit or rollback, database copy and migration
evidence. This JDBC API is not exposed through runtime operations or REST.
