# Component data integration design

Status: Phase 126 contract qualification; proposed runtime behavior, not evidence of implementation. The normative operations, failures and fixture trace are in [the specification](../spec/component-data-integration.md). The [Phase 126 design decisions](../journal/2026/12/2026-12-22-phase-126-component-data-integration-design.md) provide rationale and the [proposal](../notes/component-data-integration-foundation-proposal.md) supplies the numbered questions below.

The provider Component owns its Aggregate, committed state, reads, issuance, publication and storage. Consumers call declared, authorized operations, never provider storage or raw events. The Aggregate is the write boundary; semantic Views are independent reads of committed state. A current query, a presentation model, an immutable issued Document and a Data Product are distinct contracts. A presentation carries no mutation authority; an issued record is evidence, not a second business source of truth. Data Product changes replicate state, not business reaction Integration Events. Same-SAR qualification comes first; cross-Subsystem transport is deferred.

A single typed declaration connects source SimpleObject schema and Record to operation bindings, Document and Product projections, Import/Export, OpenAPI, MCP, CAR admission and consumer resolution. It identifies provider, projection and kind, exchange schema version, source schema and provenance, ordered fields and cardinality, keys and grain, types and units, sensitivity, time/history, access, limits and retention. Component release version, source revision, issuance identity, snapshot boundary and stream position are independent. Compatible optional additions require compatibility checks; removal, incompatible types, grain or meaning changes require a new major. CAR lint checks structure, while semantic changes require human review. Required consumer dependencies bind provider, projection and major; assembly does not grant access.

## Standard execution from CML

CML and its model defaults determine the standard behavior. Cozy resolves
declarations and emits typed bindings and metadata in the CAR. Ordinary CNCF
bootstrap admits them and connects framework services automatically. Component
authors supply no registration calls, handler tables, provider factories or
projection callbacks for the standard path. Generated adapters and internal
provider discovery may implement this contract without user wiring.

| Declaration | Behavior supplied by the framework |
|---|---|
| View and Display | Authorized reads and presentation from the selected fields and query bindings |
| State document attribute or external Document binding | Transactional capture of the selected structured facts on entry, without a renderer |
| Data Product | Resolve Aggregate scope and apply the projection to a Full Snapshot |
| Incremental Snapshot | Derive Entity event persistence and bind the authorized pull operation using the same projection |

The Component remains the ownership and authorization boundary. Keep
application-specific business commands separate. Optional typed extensions
may refine declared behavior under the same authorization and consistency
rules. Missing required capabilities or unresolved declarations produce
diagnostics at generation or admission. Never ask the application to repair
standard behavior with a handler. See the [qualification plan](../phase/phase-126-checklist.md#p126-06--verify-integrated-delivery).

## Decisions and ownership

Each output operation selects a generated projection policy under the caller's existing authority; selecting a policy never grants access.

The following resolves proposal §9. The [specification’s qualification and evidence requirements](../spec/component-data-integration.md#qualification-and-evidence) distinguish the revised contract from verified support. Each decision requires implementation and fixture evidence before it can be claimed as supported.

| # | Decision, reason, owner and constraint |
|---|---|
| 1 | CNCF derives eligible master and protected-field-filtered actor dimensions, workflow facts and selected durable events; system is omitted, document/asset metadata opt-in and payload excluded. No derivation grants access. Fail closed if eligibility or access cannot be established. |
| 2 | CNCF treats Money and Quantity as measure candidates with currency/unit and additivity; plain numbers are attributes. Unit price and repeated header total are not additive line measures. |
| 3 | Provider stores issued data and lineage in its transactional DataStore; configured retention and holds govern disposal, missing policy retains. Blob storage is deferred until atomic publication is proved. |
| 4 | CNCF derives one default kind per eligible root; producer declarations may rename, extend or suppress it. Only admitted fields and references are included. |
| 5 | SimpleModeling owns semantic types and relations; Cozy owns CML interpretation and generation, including P98 producer evidence; CNCF owns admission and runtime. Missing upstream metadata is a blocking handoff, not an inferred field. |
| 6 | CNCF qualifies same-SAR pull with a fixture; textus-olap owns storage choice, export and aggregation. RDB, column store and cross-SAR acceptance are downstream work. |
| 7 | Provider declares a Component EventStore domain and explicit bootstrap. Existing shared domains retain their policy until storage owner verifies migration; no cursor from observed maximum. See migration below. |
| 8 | Consumer declares provider, projection and major. Provider retains an old major while admitted consumers require it; retirement requires migration inventory or explicit end-of-support. Missing or incompatible required bindings fail assembly. |
| 9 | Share semantic types and ordered composition, not layouts or actions. Select explicit Display v2 for the bounded slice, preserving v1 unchanged; missing v2 support blocks the slice. |
| 10 | Preserve decimal plus currency or unit, date versus instant, code system and typed reference. Presentation applies locale and explicit timezone. CNCF and Cozy must reject ambiguous or lossy conversion. |
| 11 | One ordered child schema with parent-scoped key feeds Display group, frozen Document rows and keyed Product facts. Layout stays with presentation consumer. |
| 12 | Preserve v1 admission exactly; select v2 explicitly. Producer derives from declared relationships with typed overrides, never name guessing; ambiguity fails admission. |
| 13 | Commit eligible Entity mutation events and their managed position with source state. Use the retained interval to identify affected roots and a new consistent cut for values. Require a new baseline on retention gaps. |
| 14 | Provider guards root revision at issue and captures each required external observation and its time/revision. No cross-component simultaneous-read guarantee; missing required observation fails issuance. |
| 15 | Provider applies row and elapsed-work limits, reauthorizes every request and advances only through completed work. Scope change invalidates continuation and requires rebuilding. |

## Full Snapshot before Incremental Snapshot

Qualify generic DataStore copy-on-write before Full Snapshot, with Aggregate scope by default. The owning writer serializes capture with managed writes and retains the first pre-image or absence marker per covered key and active cut. Enumeration merges live and history keys consistently; failed writes roll back capture. Overlap must be supported independently or rejected before admission. Expiry, cancellation and restart fence handles and reclaim temporary history without discarding durable event positions.
Resolve CML scope and explicit extensions before capture. A line-grain Product
still reads every selected order and its owned lines at the same B. External
Aggregates contribute IDs unless included explicitly. Apply the selected projection to reconstructed
values and stream bounded pages. Consumer publication waits for completion.
Temporary history ends with the export. Incremental Snapshot uses durable Entity events only to select affected roots between completed positions, including both owners of a move. It projects complete replacements at a fresh cut and delegates atomic replacement and checkpointing to consumers such as textus-olap. A separately versioned event-time feed retains its own semantics; intermediate payload replay is not required for replacements.

## SO-001 and Display boundary

Initially line 1 is 2 × ¥1,200 and line 2 is 1 × ¥500, total ¥2,900. A single authorized root command changes line 1 quantity to 3 with the observed revision; checked arithmetic yields ¥3,600 and ¥500, total ¥4,100. Stale revision, absent line, quantity outside 1–99, denial and overflow commit nothing. There is no automatic command replay or separate line write. Summary and detail Views are read independently; projection delay is reported pending and stale values retain their label.

The following is a planned CNCF consumer/Cozy producer contract, not a claim that v2 is already available. Existing `cncf.logical-ui-generated.v1` version 1 supports flat List/Detail fields and Text, Number, Boolean, Timestamp and Missing; it remains unchanged. Cozy produces definitions, CNCF admits/projects them, and renderer/Toolchain consume them. For every v2 row below the fallback is explicit unsupported/blocked, never flattening or stringifying as success.

| SO-001 element | Mapping and version |
|---|---|
| Money, Quantity | Selected v2 typed decimal with currency/unit; read-only amount, typed quantity input; v1 has no equivalent semantic value. |
| Ordered lines and row identity | Selected v2 repeating group with stable `(orderId,lineNo)` key, independent of display order; v1 flat sections cannot represent it. |
| Labels | v2 localized labels and explicit locale; v1 static labels remain valid for v1 screens. |
| Input and action | v2 quantity bound to direct authorized `changeLineQuantity`; v1 action metadata itself grants no execution. No generic CRUD or implicit inverse setter. |
| Derivation | Cozy derives from explicit schema and relation, CNCF validates v2; ambiguity fails. General layouts, renderer migration and bulk actions are deferred. |

CNCF supplies a synthetic fixture and handoff to Cozy P98-03; Cozy P98-04 supplies generated evidence and Toolchain P2-00 qualifies a released pair. None is implied by this document.

## Migration and recovery

The storage owner inventories owners and retained facts in the legacy shared stream, quiesces writes, verifies backup and partitioning, bootstraps component domains, reconciles ordering and counts, then switches generation. Old continuations are invalidated and consumers rebaseline. On failure the prior domain remains authoritative and restoration is rehearsed in isolation. No automatic production migration is authorized here. Consumer checkpoints advance atomically with applied changes; on uncertainty read committed result before retry. Reporting, printing, SCD2, exports and analytics remain downstream responsibilities.

## Recording a business milestone

A generated CML binding connects a State entry to transactional issuance. The Document preserves selected structured facts at a business milestone. A Data Product snapshot instead provides a consistent baseline for a collection. Phase 126 excludes XML/PDF creation and file storage. A downstream component obtains the original structured record for rendering.


## Evidence and qualification boundaries

The retained typed schema, access and command contracts and the Display v2 CAR boundary are contracts and implementation anchors, not proof that the revised sequence is qualified. The packaged CNCF fixture is synthetic; Cozy-generated CAR observations and Toolchain released-pair observations have separate inputs and must not be substituted for it. P126-01-model must identify the exact CML, generator, CAR and runtime versions, exercise ordinary admission and authorized reads with row-matched revisions, and distinguish absent producer declarations from runtime admission failure. A second model with renamed fields and three children tests generality.

State-entry capture, atomic persistent storage, bounded CoW and Full/Incremental equivalence at a common cut remain downstream qualification requirements. Compile and test-admission alone do not prove them. Existing v1 behavior and explicit v2 admission, same-main-JAR discovery and current caller authorization remain requirements; none may be inferred from assembly or a synthetic fixture.
