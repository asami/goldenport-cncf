# Data Product Incremental Snapshot

Design target for Phase 126, 2026-12-27. The goal is to refresh a consumer's
current data periodically. The acceptance oracle is equality with an authorized
Full Snapshot at the same ending boundary, including removed rows.

## Capture once in the owning Component

Use the existing [managed EventStore domain](../spec/event-cursor-and-delivery-index.md).
For an incremental product, derive persistence rules for every relevant Entity
create, update, delete and state transition, including child-only writes and
batch paths. Leave unrelated event policies intact. Record the stable event
identity, committed position, source type and ID, affected Aggregate root
identity, operation, revision or deletion evidence, time and tenant context.
Remember the old root before deletion and both roots on reassignment.

Commit the source mutation, any active Copy-on-Write pre-image, durable
Entity events and managed position in one UnitOfWork. Fail admission when
coverage or atomicity cannot be guaranteed. No separate permanent Change Index,
full before/after payload or Data Product fact store is required for this use.
Temporary Snapshot History ends with each export. EventStore retention must
cover the advertised refresh window.

## From checkpoint A to cut B

1. Start from a completed Full or Incremental Snapshot checkpoint A. Authorize
   the same product, schema, policy, filter, tenant, caller and resolved scope.
   Open a new [Copy-on-Write Snapshot](datastore-copy-on-write-snapshot.md)
   and capture B from the same committed cut before scanning events.
2. Scan the retained domain in commit order over (A, B]. Collect distinct
   affected root keys with bounded work per page. Use a bounded or spillable
   temporary set for large intervals. Keep the event scan position separate
   from the consumer checkpoint. A gap invalidates the run.
3. Read each affected root at B using the Full Snapshot projection, filter
   and authorization rules. Emit its complete selected row group once, even
   for line-grain products. A later write belongs to the next interval.
   Multiple changes such as 2 → 3 → 5 produce only 5. A delete followed by
   recreation is resolved by the final state at B.
4. Replace the group on inclusion, including first entry into a filter.
   A missing root or filter exit requires a key-only removal for a previously
   visible group. Suppress never-visible keys. Use only trusted membership
   evidence for the prior scope. If safe removal cannot be established,
   require a fresh baseline without disclosing a key. Access revocation stops
   delivery immediately. A full refresh replaces the previous eligible set.
5. Complete only after all groups have been delivered, including an empty
   interval. Close temporary capture on success or abort. A retained handle
   can continue at the same B. Otherwise discard partial output and restart
   from A at a new cut if history still covers it.

Only offer incremental delivery where all changes affecting membership or
values can be mapped to roots. In particular, a referenced Aggregate included
by CML requires complete affected-root resolution. Time-dependent predicates
without events and untracked external changes require Full Snapshot only.
Never silently return an incomplete delta.

## Delegation to textus-olap

CNCF owns the authorized pull contract, boundary, event selection and typed
projection. A consumer such as textus-olap can implement the following
application procedure through public operations alone. CNCF must not require
an OLAP installation or expose raw events, database handles or private IDs.

| Stage | Consumer responsibility |
|---|---|
| Baseline | Stage the complete authorized dataset and publish it with A. |
| Refresh | Pull bounded pages. Stage replacements by stable root key and remove explicitly withdrawn groups. Replace all prior children, including lines missing from the new group. |
| Commit | Publish complete results and B atomically only if the local checkpoint still equals A. A staged generation and atomic pointer switch are sufficient. Ignore already committed retries and reject stale batches. |
| Recovery | Keep A on interruption. On resync-required, replace the baseline from a new authorized Full Snapshot. Invalidate inaccessible data on loss of authorization. |

Physical storage, scheduling, analytical transformations, aggregation and
optional histories of observed snapshots belong to consumers. A history of
every intermediate change, push delivery, arbitrary historical reads and
automatic cross-Aggregate dependency tracking are deferred until justified
by concrete needs. No exact event-time history can be inferred from these cuts.
