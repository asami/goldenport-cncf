# DataStore Copy-on-Write Snapshot

Design adopted 2026-12-27. Implementation and backend qualification are pending.
The [persistence model](datastore-and-aggregate-persistence-model.md) supplies the
transaction boundary. [Data Product](component-data-integration.md) is the first
consumer of this generic DataStore capability.

## Contract and scope

A Snapshot exposes the committed membership and values of a declared collection
scope at one boundary B. The owning CNCF writer serializes declaration, mutations
and closure for that database. All mutation paths, including batch writes,
deletes and cascades, must participate. Reject unsupported scopes or backends
before opening a Snapshot. A single writer alone does not make two separate
reader queries consistent.

The Snapshot number S identifies temporary history. B identifies the committed
cut. When a change stream is supported, capture its managed position at that
same cut. Never substitute a timestamp, S, or a sequence sampled after scanning.
The generic API does not require a Data Product, Document or change feed.

## Lifecycle

1. **begin(scope)** registers S and its boundary under the writer's serialization
   point. All earlier commits are included and every later covered mutation sees S.
   Pin ownership generation and collection identity. If concurrent snapshots are
   supported, maintain history independently for each active S. Otherwise reject
   overlap explicitly.
2. **capture on write** inserts the first pre-change value into temporary
   Snapshot History under (S, collection, stable key), including tenant scope.
   A unique key prevents replacement. History and the live mutation participate
   in one transaction. Rollback leaves neither effect. On capture failure,
   roll back the write or atomically invalidate the affected Snapshot before
   allowing an untracked write. Never certify a partial result.
3. **read / scan** reconstructs the cut using short, consistent reads. No database
   transaction or full result buffer spans the export. See the algorithm below.
4. **complete** follows successful end of scan and output finalization. Close
   capture in writer order, invalidate further reads and reclaim history for S
   after in-flight readers finish. Keep the published change position independent
   of this cleanup.
5. **abort** on cancellation, timeout, failure or lost ownership. Reject stale
   handles, discard provisional output and reclaim history idempotently. On
   restart, fence old handles and clean orphaned histories before reuse. Never
   resume a cut with an unobserved write gap. Begin again with a new S.

| First mutation after begin | Entry for S | Subsequent mutations of this key |
|---|---|---|
| Insert | Explicit absent marker | Keep absent even after update or delete |
| Update | Complete prior value and revision | Keep the first value |
| Delete | Complete prior value and revision | Keep it even after reinsertion |

An absent marker differs from no history entry. Treat a key change as deletion
of the old key and insertion of the new one. History is private to DataStore,
subject to source-data protections and separate from business retention.

## Bounded scan

Within each short consistent read, merge the ordered live keys and history keys
for S strictly after the last examined key. Deduplicate equal keys and resolve
their values in that same read. A recorded value wins, an absent marker skips
the key, and only missing history permits a live value. This includes deleted
keys and prevents a writer from changing a row between history lookup and live
read. Use indexed key ranges and bounded batches, without a global in-memory
sort, offset pagination or a full set of seen keys. Advance even across empty
filtered batches. Preserve child ordering and a continuation within a root if
one root spans output pages.

Reconstruct all participating source values at B before applying predicates,
joins and projection. Reject unpinned dependencies that cannot honor B. Apply
current authorization on every request and stop on a changed grant or scope.
The caller's current access always bounds disclosure of earlier values.

## Full Snapshot export

The Data Product provider binds the declared schema, grain, filter, tenant,
caller and ProjectionPolicy to S. It streams authorized Entity/Aggregate facts
in stable order through bounded pages with backpressure. Document issuance
and retained Document records are independent. A consumer stages records until
it observes successful completion with the same B and final count, including
zero. An interrupted transfer cannot replace the last good baseline. Output
files, long-term storage and analytics belong to the consumer.

Qualify Full Snapshot independently before [Incremental Snapshot](data-product-incremental-snapshot.md).
Use B only after a complete baseline. Persist relevant Entity events in the
EventStore to select changed roots. Read their values from a new cut.
A retention gap requires resynchronization. No arbitrary historical asOf
lookup follows from this design.

Memory is bounded by batch and record limits. Temporary storage grows with
the distinct keys changed while S is active and may approach the whole source
under heavy churn. Bound active duration and storage, propagate cancellation,
and report exhaustion explicitly. See the [qualification cases](../notes/datastore-copy-on-write-snapshot.md).

## Resolving an Aggregate scope

The default Data Product scope covers all selected Aggregate roots of the source type and their recursively owned state at one B. CNCF resolves the Cozy-generated logical scope against the admitted persistence mappings before begin. Pass DataStore a fixed set of collection identities and ownership constraints. DataStore knows neither CML nor business types. Register the entire set atomically under one S. Never open separate snapshots sequentially for each root or collection.

Under the [default persistence model](datastore-and-aggregate-persistence-model.md), SalesOrder and its ordered lines occupy one physical record. One first-write image protects both. An admitted mapping spanning collections must preserve the same cut for membership, relationships and values. Cover child insertions, removals and moves using the old and new ownership when deciding which writes intersect the scope. Rebuild membership at B before projecting. Record only covered writes for S. A shared collection may require an ownership discriminator.

Independent references contribute IDs only. Follow an explicitly declared path only when its authorized target can join the same cut. Entity, Component and DataStore overrides resolve to their declared storage scopes. Reject missing mappings, unauthorized expansion and unsupported multi-store consistency before capture. A broader consistency scope never expands field access. Bind the resolved scope and mapping generation to continuations and any subsequent change cursor. Invalidate on mismatch.
