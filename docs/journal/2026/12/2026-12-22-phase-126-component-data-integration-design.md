# Phase 126 design decisions for component data integration

Date: 2026-12-22
Status: Design baseline for [Phase 126](../../../phase/phase-126.md), pending contract qualification in P126-01.

## Why the same order has three answers

The [original decision](2026-12-19-component-data-integration-foundation.md)
separated current presentation, evidence of issuance and incremental analytics.
A customer who reprints an order needs the amount originally issued. The sales
clerk needs the latest committed amount. An analyst needs a complete, resumable
sequence of changes. One mutable response cannot guarantee all three.

Use one component-owned Entity and one set of semantic field definitions.
The Aggregate enforces write invariants. Committed facts drive the semantic
Views. Each projection chooses its own observation point and access policy.

| Consumer | Unit of identity | Time guarantee | SO-001 after the change |
| --- | --- | --- | --- |
| Display | Order ID and observed root revision | Latest qualified View, or explicit pending state | Two lines, ¥4,100 |
| Document | Immutable document ID and issue version | Facts captured at issuance | Original ¥2,900, reissue ¥4,100 |
| Data Product | Product key and scoped continuation | Snapshot at a fixed boundary plus subsequent committed changes | Two line facts totalling ¥4,100 after catch-up |

The examples below describe required behavior. They record no execution result.

## Existing boundaries and the missing guarantees

- The [Aggregate and View contract](../../../design/aggregate-view-semantic-boundary.md)
  assigns writes to the Aggregate and reads to the View. Reuse the
  [versioned mutation outcome](../../../spec/entity-versioned-mutation-outcome.md)
  and [UnitOfWork capture](../../../spec/unitofwork-versioned-mutation-capture.md)
  to distinguish storage success, projection failure and uncertain acknowledgment.
- The [Display runtime](../../../spec/display-model-runtime.md) separates an
  authorized business operation from Display mutation. The [generated ABI](../../../spec/logical-ui-generated-abi.md)
  supplies flat fields and sections. Repeating typed order lines need an
  explicit, versioned extension. A pair of hand-written widgets cannot qualify it.
- [EventPersistencePolicy](../../../../src/main/scala/org/goldenport/cncf/event/EventPersistencePolicy.scala)
  treats unmatched kinds as transient. The [managed cursor contract](../../../spec/event-cursor-and-delivery-index.md)
  binds one sequence to a physical domain and documents bounded managed
  support. Its existence alone cannot guarantee an atomic ordinary Entity
  write, event append and snapshot cut. Qualify the actual datastore path
  before exposing those capabilities.
- Reuse the existing [persistence model](../../../design/datastore-and-aggregate-persistence-model.md).
  The Entity remains authoritative. The change feed uses durable facts,
  without a second business database, a CDC service or event sourcing.

## Decisions for the fifteen proposal questions

The numbers correspond to [section 9 of the proposal](../../../notes/component-data-integration-foundation-proposal.md).
P126-01 must reconcile these choices with actual producer and runtime support,
record exceptions and publish the accepted contract in design and spec.

| # | Baseline decision and reason |
| --- | --- |
| 1 | Derive eligible descriptors for master dimensions, actor dimensions with protected fields excluded, workflow facts and selected persistent domain events. Omit system records. Document and asset metadata require opt-in. No payloads or automatic access grants. |
| 2 | Treat Money and Quantity as measure candidates. Preserve currency, unit and additivity. Plain numbers default to attributes. Never sum a unit price or duplicate an order total on every line. |
| 3 | Store immutable issued data and lineage in the owning transactional DataStore. A configured retention period and holds govern disposal. Retain while policy is missing. Defer external payload storage until atomic publication is demonstrated. |
| 4 | Derive one default Document kind per eligible root. Explicit declarations may rename, extend or suppress it. Include only admitted fields and references. |
| 5 | SimpleModeling owns semantic types and relationships. Cozy owns CML interpretation, generation and P98-01–04 producer evidence. CNCF consumes the versioned descriptor, validates it and supplies runtime operations. Record missing upstream capabilities against their owner. |
| 6 | Start with an authorized same-SAR pull consumer. Prove the contract with a CNCF fixture and hand it to `textus-olap`. The consumer chooses direct reads, RDB or column storage and owns export and aggregation. |
| 7 | Give each producing Component a declared EventStore domain. New installations receive explicit bootstrap. Legacy domains keep their old policy until a verified migration. Never derive a cursor from a maximum observed sequence. |
| 8 | Require provider, projection and major in the consuming CAR. Preserve the prior major while admitted consumers require it. Retirement needs an inventory showing migration or an explicit end-of-support decision. Reject incompatible SAR assembly. |
| 9 | Share semantic types and ordered structure. P126-01 selects the minimal Display extension below. Preserve exact v1 behavior and isolate unsupported v2 features. |
| 10 | Keep decimal values with ISO currency or unit, dates distinct from instants, code system and value, and typed reference IDs. Apply locale and explicit time zone at presentation. Reject ambiguous conversions. |
| 11 | Represent composition once as an ordered child schema keyed within its parent. Display maps it to a group, Document freezes rows, Data Product emits keyed facts. Layout and actions remain presentation concerns. |
| 12 | Keep v1 definition checks exact. Select a versioned v2 binding explicitly. Generate defaults from declared schema relationships, allow typed overrides and reject ambiguous mappings. No name guessing. |
| 13 | Require atomic durable writes, event-time facts and a stable snapshot cut. Retain enough history for the advertised replay window. Return `resync-required` outside it. |
| 14 | Guard the root revision at issuance, record each external observation separately and commit the issued data with its event. Cross-component reads carry no global simultaneous-read guarantee. |
| 15 | Bound rows and elapsed work on the provider. Continue only from the last completely processed position. Reauthorize each request. On scope change reject the old continuation and rebuild the authorized result. |

## Projection descriptor and SalesOrder handoff

The descriptor carries provider, projection ID, kind, version, source schema
and generation provenance, grain and key, ordered fields, cardinality,
semantic types, sensitivity, time semantics, history, freshness, access,
limits and retention. SimpleObject supplies the schema and `Record` carries
typed values. One mapping serves Document, Data Product, Import/Export,
OpenAPI and MCP. An adapter must report a lossy mapping. A protected field
must stay excluded from payloads, metadata and diagnostics.

Use the [SalesOrder design](../../../notes/display-model-v2-abstract-ui.md#salesorder)
as the bounded candidate for DV2-02, DV2-05, DV2-06, DV2-07 and DV2-08.
Resolve the time-zone policy with DV2-03. Qualify a typed list, a record
with an ordered group, localized labels, read-only money and a quantity
input routed to one business command. Defer general CRUD editing, other
layouts, bulk actions, renderer migration and prototype stores. Record the
actual ABI and supported subset. Missing mandatory group or amount support
blocks that handoff even if a v1 regression passes.

1. Resolve SO-001 to its stored ID. Seed line 1 with 2 × ¥1,200 and line 2
   with 1 × ¥500. The server computes subtotals and total with checked
   whole-yen arithmetic. Reject overflow. Use stable line numbers within the
   order regardless of display order.
2. Authorize `changeLineQuantity(orderId, lineNo, quantity, observedRevision)`.
   Enforce 1–99 and membership. Only line 1 changes to 3. Commit through
   the root once and emit the corresponding change. No line repository,
   independent line write, automatic retry or second DisplayMutation.
3. Read `SalesOrderSummaryView` (ID, number, line count, total) and
   `SalesOrderDetailView` (ID, number, total and lines with number, SKU,
   quantity, unit price and subtotal) independently. Verify count 2,
   subtotals ¥3,600 and ¥500 and total ¥4,100. Preserve the prior ¥2,900
   while labelled stale. A pending projection allows bounded re-query.
   An uncertain commit requires an authoritative read before any decision.
4. Supply the agreed descriptor, synthetic fixture, accepted and refused
   examples, selectors and consumer test results to Cozy P98-03. Cozy returns
   generated producer evidence through P98-04. Toolchain P2-00 selects a
   released pair and tests the Flutter path. CNCF can test its consumer
   contract locally before that producer exists. Keep producer and browser
   acceptance distinct from local fixture success.

## Issuance and recovery

`document.preview(kind, entityId)` may report unavailable references and
never creates an issue. `document.issue(kind, entityId, observedRevision)`
authorizes the source and kind, obtains required references through public
Operations, records observation times and source revisions where available,
then checks the root revision again in the committing transaction. Missing,
denied or stale required observations prevent issuance. Store the exact typed
data, issue identity, source revision, schema version, actor, timestamp and
issuance event atomically. A failure on either write leaves neither visible.

`document.read(documentId)` returns that immutable issue after authorization.
`document.reissue(documentId, reason)` loads the current root and repeats the
guarded issue path with a new ID and next version linked to its predecessor.
Guard the lineage head against simultaneous reissues. Correlate retries using
the existing operation identity and verified result. On uncertain outcome,
resolve the original issue before allowing a new one. Phase 119 records the
ID and version used to generate a report. A reprint reads the old issue.

## Snapshot and change protocol

1. For a derived or explicitly declared product, derive keys from the root ID and composition key.
   Map tenant and organization to scope, owner and associations to references,
   lifecycle to state and deletion, embedded values to typed fields and
   timestamps to recorded, occurrence or validity time as declared. Generate
   persistence rules for eligible creates, updates, deletes and transitions
   and for issuance. Reject unresolved conflicting policy at admission.
2. Commit Entity changes, durable facts and cursor advancement in one supported
   transaction. Capture the before and after data needed for keys, membership
   and changed fields. Current-state reload cannot reconstruct an earlier
   change. Missing coverage disables the affected product. Test rollback and
   crash recovery on the selected real backend.
3. `dataproduct.snapshot(product, version, fields?, filter?, asOf?, pageSize, pageToken?)`
   captures a consistent read and the corresponding committed high-water mark
   B in the same snapshot. Use a bounded immutable page set or a store-backed
   stable snapshot handle. Order by the complete key. Each page returns
   records, schema version, boundary cursor, next token and completion flag.
   Refuse unsupported consistency or historical reads. Allow `asOf` only for
   versioned history with a matching replay boundary. Restart an expired
   snapshot. Publish a staged baseline and its checkpoint only after the last page.
4. `dataproduct.changes(product, version, fields?, filter?, fromCursor, limit)`
   starts strictly after B. Read committed facts in order. A single root event
   may produce several line changes. Use a stable child ordinal in the opaque
   position or deliver the entire event atomically. Include a stable change ID,
   operation, key, recorded time, optional occurrence time and data for upserts.
   A newly visible row enters as an upsert. Deletion or departure emits a
   key-only tombstone only for a previously entitled scope. Unrelated facts
   advance the scanned position. Never skip an undelivered eligible row.
5. Return `nextCursor` and `upToDate` relative to the observed head.
   Consumers pull with at-least-once delivery. Deduplicate by scoped change
   identity and persist the checkpoint with applied changes. Replay after a
   crash must not double-count. A retention gap forces a new authorized
   baseline. Keep the provider sequence private. No synchronous EventBus
   subscriber runs analytics inside the producer transaction.

Bind opaque tokens to provider, stream generation, product, version, selected
fields, normalized filter, observation boundary, caller and authorization
scope. Use trusted server-side state or an existing protected token mechanism.
Require service grant and operation rights, projection and field rights and
row scope before returning data. Reapply limits and current permissions on
every page. Reject altered, crossed or revoked tokens without exposing rows.
After a privilege change invalidate prior scoped material before rebuilding.

## Deployment, compatibility and migration

Use the same contract within and across Subsystems. Qualify same-SAR first.
For a legacy shared stream, inventory owners and retained facts, quiesce
writes, verify a recoverable backup and component partitions, initialize new
domains through the storage owner, reconcile counts and ordering, and switch
generation only after verification. Invalidate old cursors and rebaseline.
On failure keep the prior domain authoritative and rehearse restoration in
isolation. No automatic production migration.

Expose versioned, authorized `meta.*` entries and consumer-to-provider edges
for the Context Map. Gate additive optional changes by compatibility tests.
Removal, incompatible typing, grain or semantic changes require a new major.
CAR lint checks structure and declared metadata. Human review handles meaning
that the schema cannot establish. SAR rejects missing or incompatible required
bindings. A consumer cannot infer access from successful assembly.

Keep Integration Events for business reactions and changes to Component event
reception policy separate. Reporting engines, printer control, SCD2, cubes,
measures, exports and dashboards stay with their respective downstream owners.
