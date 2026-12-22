# Phase 126 checklist — Component Data Integration Foundation

status=in-progress

This lists the acceptance criteria for [Phase 126](phase-126.md). Use the
[design journal](../journal/2026/12/2026-12-22-phase-126-component-data-integration-design.md)
and the Phase oracle for expected behavior. The sm-workflow Session is the
source for accepted results and the resume point. It has accepted the Steps
through P126-02-query and issued the P126-03-store design. The checklist items
below retain the criteria bound to each Step.

## P126-01 — Qualify the contracts

- [ ] P126-01: Resolve all 15 proposal questions in docs/design/component-data-integration.md with reasons, ownership and migration constraints. Define observable requests, results and failures in docs/spec/component-data-integration.md.
- [ ] P126-01.b: Map SO-001 Money, Quantity, groups, row identity, labels, input, actions and derivation to existing ABI, selected extension or deferred work. Name versions, producer, consumer and fallback for each. Preserve Phase 96.
- [ ] P126-01.c: Trace every mandatory behavior to a fixture and a supported backend or a planned implementation Step. Identify upstream gaps and reject silent downgrades.

## P126-02-schema — Derive typed exchange descriptors

- [ ] P126-02-schema: Derive Document and Data Product descriptors and Import/Export, OpenAPI and MCP mappings from one SimpleObject schema and Record fixture without per-projection declarations.
- [ ] P126-02-schema.b: Round-trip decimal amounts, currency, units, dates, instants, codes, typed references and ordered children where supported. Reject lossy or ambiguous mappings and test overrides, exclusions and presentation time zones.

## P126-02-access — Enforce provider access before exposure

- [ ] P126-02-access: Require service-grant and operation, projection, field and row authorization. Prove allowed reads and denied access across principals, including ungranted derived projections.
- [ ] P126-02-access.b: Enforce provider row and elapsed-time budgets with deterministic boundary tests. Recheck current scope on continuation and reject modified or cross-scope tokens without exposing data.

## P126-02 — Qualify the SalesOrder CQRS and Display slice

- [ ] P126-02: Execute the authorized command once through the root. Trace the committed event to both independent Queries and match all SO-001 identities, line order, amounts and revisions in the Phase oracle.
- [ ] P126-02.b: Reject stale revision, missing line, denied actor, quantity 0 or 100 and arithmetic overflow. Assert no committed change or event and no automatic command replay.
- [ ] P126-02.c: Check typed list and detail Display, stable row keys, localized labels and direct business action against the selected ABI. Exercise pending then refresh and verify unchanged v1 behavior.
- [ ] P126-02.d: Publish a local fixture, descriptor version, support matrix, limitations and reproducible results in docs/spec/sales-order-projection-handoff.md for Cozy P98-03 and Toolchain Runner P2-00. Separate simulated input from generated evidence.

## P126-02-display — Discover and authorize Display v2 providers

- [ ] P126-02-display: Specify the generic v2 provider interface, metadata and ABI versions. Load a packaged CNCF fixture through ordinary CAR bootstrap and verify provider registration without direct injection or SalesOrder-specific runtime branches.
- [ ] P126-02-display.b: Resolve both Summary and Detail through authorized typed Queries. Verify SO-001 identity, totals, ordered detail keys and revision against P126-02. Verify neither read mutates state or dispatches the quantity command.
- [ ] P126-02-display.c: Deny missing grants, unauthorized operations, projections, fields and rows without exposing protected data. Recheck authorization after a principal change.
- [ ] P126-02-display.d: Reject missing, duplicate, incompatible or wrongly typed v2 bindings with diagnostics. Verify no v1 downgrade and run the unchanged v1 fixture. Record focused tests, compile, test-admission and independent review.
- [ ] P126-02-display.e: Update the SalesOrder handoff, publish CNCF 0.5.8-SNAPSHOT locally and verify the installed JAR discovers the provider. Give Cozy P98-03 the source commit, coordinates, path, binding example and test evidence. Keep generated-CAR acceptance with Cozy.

## P126-02-query — Connect Display v2 to authorized Entity Queries

- [ ] P126-02-query: Evaluate the existing Query, Entity search and Entity snapshot boundaries. Specify caller context, authorization, authorized enumeration and single-ID retrieval, same-snapshot revision, types, failure behavior and CAR registration. Share the contract and example with Cozy before implementation completes.
- [ ] P126-02-query.b: Load a CNCF-owned CAR normally and read persisted SO-001 as Summary and Detail. Verify two ordered lines and ¥2,900 with the same resource identity and revision.
- [ ] P126-02-query.c: Change line 1 quantity from 2 to 3 exactly once. Independently refetch the two read models. Verify ¥4,100, the same new revision and two ordered lines. Exercise the actual persistent Entity path.
- [ ] P126-02-query.d: Refuse unauthorized list and detail reads without protected data. Preserve v1 and existing v2 cursor-provider behavior. Retain focused, compile, test-admission and independent review evidence.
- [ ] P126-02-query.e: Update the handoff and locally commit and publish CNCF 0.5.8-SNAPSHOT. Exercise the packaged fixture with the installed JAR and notify Cozy with source commit, coordinates, JAR path and verification evidence.

## P126-03-store — Prove atomic persistence and stream ownership

- [ ] P126-03-store: Provision an explicit per-Component EventStore domain and derive persistence rules for eligible Entity changes without manual declarations. Prove unrelated events retain existing policy.
- [ ] P126-03-store.b: Inject a failure at each write boundary on a supported persistent backend. Verify rollback of domain state, durable facts and cursor together, then restart and verify exactly one successful commit.
- [ ] P126-03-store.c: Rehearse migration and rollback on a legacy fixture. Reject missing bootstrap, mixed owners and unsupported atomicity. Preserve the previous domain on failure and invalidate old continuations on cutover.

## P126-03 — Implement immutable Document issuance

- [ ] P126-03: Derive the default Document for an eligible root. Preview without writes. Reject mismatched version, concurrent revision change, missing reference or denied issue/read/reissue.
- [ ] P126-03.b: Capture reference values and observation metadata. Prove issued data and its event commit or roll back together. Verify retry behavior, retention and holds.
- [ ] P126-03.c: Read and reprint the original SO-001 at ¥2,900 after the edit. Reissue under a new identity with lineage, reason and ¥4,100 without mutating the original.

## P126-04-snapshot — Establish a consistent Data Product snapshot

- [ ] P126-04-snapshot: Derive line facts with keys, grain, measures and exclusions from an undeclared eligible model. Keep protected attributes and repeated header totals out of the default output.
- [ ] P126-04-snapshot.b: Page across concurrent insert, update and delete on a persistent backend. Compare the complete result with the fixed cut and retain its change boundary. Reject unsupported asOf and mismatched page scope.

## P126-04 — Resume a bounded pull feed

- [ ] P126-04: Connect the snapshot to changes without omission. Exercise several facts per event, filtering, entry, exit, empty pages and bounded progress. Reconstruct event-time values without reading later state.
- [ ] P126-04.b: Apply the SO-001 delta twice and recover from a consumer interruption. Verify two stable line keys, quantity 3, subtotal ¥3,600 and total ¥4,100.
- [ ] P126-04.c: Use separate data to prove tombstone handling, expired history, resync-required and fresh baseline recovery. Reject changed provider, generation, projection, version, field set, filter or authorization scope.

## P126-05-car — Validate producer contracts and compatibility

- [ ] P126-05-car: Run CAR lint fixtures for compatible optional additions and incompatible removal, type, grain or major changes. Record semantic review criteria and a supported major retirement case.
- [ ] P126-05-car.b: Prove descriptor validation works without a Scala-specific consumer and rejects unresolved required metadata.

## P126-05 — Resolve consumer dependencies and authorized discovery

- [ ] P126-05: Verify SAR assembly accepts compatible required projections and rejects missing providers or incompatible versions. Show the consumer-to-provider edge in the Context Map.
- [ ] P126-05.b: Check authorized meta.* discovery of projection names and versions. Exercise runtime denials and row/time caps on concrete operations even after successful assembly.

## P126-06 — Verify integrated delivery and record handoffs

- [ ] P126-06: Run the integrated same-SAR fixture from issuance and snapshot through one command, fresh Queries, reprint, reissue and pull recovery. Distinguish order ID, revision, issue version and cursor and demonstrate projection-specific denials.
- [ ] P126-06.b: Provide reproducible inputs, supported versions, expected outputs, failure examples and evidence for Phase 119 and textus-olap in docs/spec/component-data-integration-acceptance.md. Identify downstream work still unverified.
- [ ] P126-06.c: Reconcile the Step evidence and record the independent review of the integrated fixture. Resolve blocking findings before submitting to the Phase gate.

## Phase closure

After the last Step, record the full `test` result and independent review against the accepted revision. Keep the Phase open on failure even if every Step is checked.
