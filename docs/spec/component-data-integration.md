# Component data integration contract

Status: normative target for Phase 126, not a claim of current implementation. Rationale, ownership, migration and the SO-001 Display mapping are in [the design](../design/component-data-integration.md). The fixture identifiers below are planned cases, not executed results. Components without exchange declarations retain existing behavior; declared guarantees are rejected when unavailable.

## Common admission and access

The standard View, Display, Document and Data Product paths MUST run from
the generated CAR under ordinary CNCF bootstrap on a capable, authorized
host. Required operation bindings are generated or framework-owned. No
manual Component handler registration, application-supplied freeze, render
or project callback, or separate code-level changes opt-in is required.
Explicit extensions remain optional for standard behavior. Reject an
unresolved declaration without exposing a partial or less restricted route.

A declaration MUST identify provider, projection, kind, exchange schema version, source schema and provenance, ordered fields, types, cardinality, key and grain, sensitivity, time/history, access, limits and retention, and bind each operation to an implementation. One typed schema and Record mapping is used by projections and transport adapters; ambiguous, unresolved or lossy mappings MUST fail. Money uses decimal and currency, Quantity decimal and unit, date differs from instant, and code and reference preserve their systems/types. Protected fields MUST be excluded from payload, metadata and diagnostics when not authorized.

CAR admission rejects malformed or duplicate identities, missing bindings, unsupported storage guarantees and incompatible unchanged versions. Optional additive changes require compatibility tests; removal, incompatible type, key, grain or semantics requires a new major. Meaning beyond structural checking requires review. Assembly resolves declared required provider/projection/major deterministically and rejects missing, ambiguous or incompatible bindings; optional absence is explicit. Authorized `meta.*` discovery exposes only permitted contracts and Context Map edges. Resolution is not authorization.

Every operation, retry and continuation requires service grant and operation, projection, field and row authorization, bound to provider, subject and tenant. Provider row and elapsed-work budgets apply. Denial, revoked rights or changed scope returns no protected data. Version mismatch, unsupported guarantee, malformed request and missing binding are explicit failures; no downgrade or silent fallback is permitted.

## Display v2 CAR boundary

The retained Display v2 contract specifies an opt-in component descriptor extension `displayV2Abi: "2"`. A CAR's `component/main.jar` declares one no-argument implementation of `org.goldenport.cncf.display.DisplayV2Provider` in `META-INF/services/org.goldenport.cncf.display.DisplayV2Provider`. Discovery is scoped to the component owner and its main JAR. The producer returns bindings through `bindings(component)`, each pairing two declared Exchange output query identities, their selected fields and typed decoders with a list and a detail projection. The declarations and cursor/source types are in [DisplayV2Provider](../../src/main/scala/org/goldenport/cncf/display/DisplayV2Provider.scala). The cursor must honor interruption and the supplied monotonic deadline; resource limits and authorization apply to every invocation.

The intended normal routes are `display-v2.query(resourceType, screenId)` and `display-v2.read(resourceType, screenId, resourceId)`. Only authorized, field-restricted rows reach typed projection. Results identify `cncf.display-model.v2`, numeric version 2 and list/detail type; a resource carries its canonical Entity ID and revision string. Existing v1 routes continue independently. The local packaged fixture in [PackagedDisplayV2Spec](../../src/test/scala/org/goldenport/cncf/component/PackagedDisplayV2Spec.scala) describes bootstrap and request inputs; successful compilation, admission, runtime results and downstream producer compatibility remain subject to candidate-bound verification. The producer example and wire details are in [the SalesOrder handoff](sales-order-projection-handoff.md).

A producer can bind its registered same-component Query actions with `DisplayV2Provider.queryBinding`. Query execution inherits the admitted caller and uses normal operation authorization. Each projected entity ID and revision must match the selected Exchange row. The [producer registration and snapshot contract](sales-order-projection-handoff.md#registered-entity-queries) defines the request properties, result shapes and admission behavior.

## Data Product Snapshot scope

An omitted or blank CML scope and explicit `aggregate` MUST resolve identically.
Use one boundary for all selected roots and their recursive composition.
Reference IDs do not imply access to another Aggregate. Explicit inclusion
requires an authorized, resolved reference path. Explicit `entity`, `component`
and `datastore` scopes require a known target. Reject any scope that cannot
be pinned at one cut. Never fall back to a narrower scope or read live
references. Bind continuations and Changes to the same resolved scope.
Output grain and ProjectionPolicy do not redefine Snapshot membership.

## Requests and results

* `query(projection, subject)` returns the authorized current committed View, its source identity and revision, or explicit pending/unavailable. Uncommitted state is never represented as committed. `display` returns admitted fields and presentation metadata only; action invocation is separately authorized.
* `document.preview(kind, subject)` returns unissued typed data and explicitly identifies unavailable references; it performs no write and is not an issued input. `issue(kind, subject, observedRevision, requestId)` checks authorization, required references and the root revision in the committing transaction. It atomically stores immutable data and issuance evidence, returning document ID, issue version, schema version, source revision, issuer, time and reference observation metadata. Missing references, stale revision or failed atomic commit produce no issue. External observations are individually recorded, not a global simultaneous snapshot.
* An authorized identical scoped requestId and equivalent input returns the same stored issue, including timestamp. Conflicting reuse fails. An uncertain outcome is resolved through committed readback before a new issue. `read(documentId)` reauthorizes and returns stored content, even after source changes. `reissue(documentId, reason, observedRevision, requestId)` creates a new identity and version with predecessor and reason, guarding concurrent lineage changes; reprint reads the original. Retention and holds apply; absent policy retains.
* `snapshot(product, version, fields?, filter?, asOf?, pageSize, pageToken?)` returns ordered records, schema version, fixed boundary B, continuation and completion. Phase 126 qualifies generic DataStore copy-on-write for membership, values and B. The owning writer serializes capture with managed writes, preserving the first pre-image or absence marker per covered key and active cut; rollback includes capture. Ordered enumeration must reconcile live and history keys at that cut. Independently support overlapping cuts or refuse them before admission, fence expired and restarted handles, and reclaim temporary history separately from durable positions. Resolve the cut before filtering and projection. Stream bounded pages without retaining the entire result. Publish the baseline only after successful completion and the final count. Abort invalidates partial results. Both completion and abort close temporary capture. Changes uses independent durable evidence after B. Historical `asOf` requires versioned history and matching replay boundary; otherwise reject. Expired snapshot requires a new snapshot.
* `changes(product, version, fields?, filter?, cursor, limit)` is the proposed Incremental Snapshot pull. The initial cursor represents a completed checkpoint A. Open a fresh cut B, select distinct affected Aggregate roots from committed Entity events in (A, B] and project at B. Return bounded pages of complete root replacements or key-only withdrawals, with stable root keys, interval identity, continuation and completion. Stage split groups until complete. An empty page is not completion. Advance to B only on successful completion, even for zero changes. Emit a withdrawal only when prior visibility within the authorized scope is established; otherwise require resynchronization. Include both owners on a move and deduplicate with bounded temporary storage. Later writes are excluded from B.

A separately versioned event-time feed, if offered, retains its own ordered event-time facts and cursor semantics. Incremental Snapshot replacements do not reinterpret its cursor or reconstruct intermediate values.

Bind opaque tokens to provider, stream generation, product, schema, resolved scope, policy, fields, normalized filter, tenant, subject, authorization and interval. Reauthorize every page. Reject altered or mismatched tokens without data. A retention gap or unverifiable prior visibility requires `resync-required` and a fresh authorized baseline. Persist eligible Entity mutations, events and positions atomically. Consumers apply at-least-once delivery idempotently and publish replacements and checkpoint together. An incompatible change from per-event delivery requires a distinct contract version and a fresh baseline. Never reinterpret an older cursor.

## Document capture on state entry

State attributes and external DOCUMENT definitions may coexist. The producer
resolves shorthand and defaults, merges identical settings per entity,
machine, state and Document kind, and rejects conflicts with both source
locations before generation. Each distinct kind yields a separate binding.
CAR admission rejects duplicate normalized identities. The runtime issues
once per binding and entry occurrence, atomically across all matched kinds.

An automatic capture requires an explicit CML binding admitted from the generated CAR. Deriving a default schema alone never triggers issuance. Resolve the owning entity, machine, target state, Document kind and declared policy (Document Default when omitted). Reject unresolved bindings and unsupported atomicity before execution.

For each actual entry into a bound state, record the projected post-transition facts and reference observations. Persist the Document ID, kind, issue version, source identity and resulting revision, machine, entered state, transition and occurrence identity, effective policy, schema version, time and actor. The source mutation, required Documents and issuance evidence commit or roll back together. A denied or failed required capture prevents the transition from committing. Preview, rejected transitions and updates without entry create no automatic issue.

An authorized retry of the same occurrence and binding resolves to the original issue. A later entry has its own occurrence and Document ID even for the same state. Re-entry follows the state machine decision. Preserve previous issues. Authorized history lookup by source and kind lists retained issues in issuance order. Read by Document ID returns the frozen content under current authorization. This provides recorded milestones only.

Reprint in this contract means retrieval of the original structured input. The rendering component owns XML/PDF generation and artifact storage outside Phase 126.

## Worked sequence

For tenant T, SO-001 at R1 has keys (SO-001,1) and (SO-001,2), values 2 × ¥1,200 and 1 × ¥500, total ¥2,900. Issue D1/version 1 at R1. A Full Snapshot at A contains both rows. One authorized command with R1 changes line 1 to 3 and commits R2 at P1 after A. Current queries return ¥4,100. D1 remains ¥2,900. Reissue D2/version 2 at R2 links D1 and contains ¥4,100. A fresh cut B includes P1; Incremental Snapshot from A through the managed position associated with B replaces both lines with subtotals ¥3,600 and ¥500. Reapplying the batch leaves ¥4,100. Removing line 2 at P2 yields a one-line replacement in the next interval. Removing the whole order yields a scoped withdrawal. Source revisions, issue identities and versions, Component release, schema version, stream generation, positions and snapshot cuts are distinct; a cut is not itself a position.

## Planned fixture and backend trace

All cases below require executable fixtures in `src/test/scala/org/goldenport/cncf/dataintegration` and `src/test/resources/component-data-integration`; names identify planned cases rather than existing files. Compile and test-admission are planned checks, not runtime proof by themselves. P126-03-store must select and prove a persistent transactional backend with managed UnitOfWork and EventStore; no backend is asserted qualified here.

| Fixture | Positive and negative observations | Owning Step |
|---|---|---|
| generated-model | Ordinary Cozy-generated CAR, declared typed bindings, equivalent defaults, no application setup and no fixed line count. | P126-01-model |
| schema-roundtrip | Typed amounts, units, dates, instants, code, reference and ordered children round-trip; reject lossy mappings, conflicting overrides and exclusions. | P126-02-schema |
| access-limits | Allowed fields/rows and budget edges; deny ungranted derivation, cross-principal and modified/revoked tokens. | P126-02-access |
| sales-order-display | Current versus uncommitted reads, allowed versus excluded fields, two stable keys, localized group and direct action; reject stale/missing/denied/0/100/overflow, preserve v1. | P126-02 |
| atomic-stream-migration | Concurrent writers, failure at each write, rollback, duplicate and uncertain readback, restart, domain ownership and legacy migration/rollback; reject unsupported atomicity. Persistent backend required. | P126-03-store |
| issuance | Preview has no write; D1 remains ¥2,900, D2 ¥4,100. Identical retry returns D1; conflicting key, denied access, stale revision, missing reference and failed commit fail; retention and holds. | P126-03 |
| datastore-cow | First images, absence markers, merged key enumeration, concurrent writes, rollback, fencing and cleanup on a persistent backend. | P126-04-cow |
| snapshot-cut | Aggregate scope at a single cut across concurrent writes, empty set, bounded streaming and completion. Reject changed scope and unsupported asOf. | P126-04-snapshot |
| incremental-snapshot | Compare applied (A, B] with Full at B after repeated updates, concurrent later writes, child removal, filter entry/exit, empty pages, retries and restart. Test scoped withdrawals, retention gaps and incompatible tokens. | P126-04 |
| car-compatibility | Legacy CAR unaffected, optional addition accepted; missing metadata/binding, duplicates, removal, type and grain changes rejected; semantic review and major retirement. | P126-05-car |
| assembly-discovery | Required/optional resolution, ambiguity and denied discovery; revoked invocation and caps after assembly. | P126-05 |
| integrated-handoff | Same-SAR public operations connect issuance, snapshot, command, independent Views, reprint/reissue and recovery; exercise denial, failed commit and retention loss. Record inputs and outcomes for Phase 119 and textus-olap. | P126-06 |

Cozy and SimpleModeling must supply versioned semantic metadata and generated v2 producer evidence; CNCF's synthetic fixture cannot prove that producer or a renderer. External storage, multi-Subsystem transport, reporting and analytics are downstream. Missing upstream metadata, atomic writes, stable snapshot or bounded replay blocks the affected guarantee rather than reducing it silently.


## Qualification and evidence

The above is the normative target. The retained Display v2 source and packaged fixture describe a provider boundary; neither this document nor a compile/admission result proves the generated CAR, persistence, or revised snapshot guarantees. P126-01-model must record reproducible CML, generator, CAR and runtime inputs; exercise ordinary CAR loading and authorized Summary/Detail reads with row-matched revisions; and report missing Cozy declarations separately from CNCF runtime failures. Its second model renames fields and has three children. Do not count synthetic CNCF observations as generated producer or same-SAR evidence.

Persistent-backend qualification must demonstrate atomic rollback and restart for Entity state, required structured records, events, managed positions and receipts. Full qualification must measure bounded memory and history under concurrent writes and cleanup. Incremental qualification must compare applied replacement groups to Full at the same cut, including repeated changes, moves, deletion, filter exit, restart, retention gaps and access revocation. Consumer publication of a split group and its checkpoint is atomic and protected against stale overwrite. Unsupported atomicity, unresolved reference inclusion or an untracked external dependency fails closed.
