# 2026-12-27 Incremental Snapshot and the OLAP boundary

The earlier Phase 126 proposal required reconstruction of each event-time
projection. For periodic synchronization, the consumer needs the same final
rows as a Full Snapshot. Requiring intermediate values led to retaining extra
business payloads in the write path.

We chose to persist the existing Entity mutation events in the owning
EventStore and use their positions to select Aggregate roots. A fresh
Copy-on-Write cut supplies values. A consumer such as textus-olap can replace
whole root groups and commit its own checkpoint without access to provider
storage. This also removes obsolete child rows. A safe withdrawal still
requires prior visibility evidence or a new baseline.

The scope stops at periodic current-state synchronization. Full event history
and other extensions await demonstrated demand. The [design](../../../design/data-product-incremental-snapshot.md)
supersedes the earlier per-event reconstruction requirement for P126-04.
See the [notes](../../../notes/component-data-integration-foundation-proposal.md),
[plan](../../../phase/phase-126.md) and [document lifecycle](../../../rules/document-lifecycle.md).
This decision neither qualifies a backend nor changes the paused Session.

## Follow-up — Standard behavior from CML

The existing fixture supplies projection functions and opts into changes
through Component code. That test cannot prove that model declarations
alone produce the expected behavior. We chose automatic binding at ordinary
CAR load and added a CML-only regeneration check to P126-06. The design
keeps optional extensions and application business logic separate from the
standard path. No runtime wiring was changed in this documentation update.
