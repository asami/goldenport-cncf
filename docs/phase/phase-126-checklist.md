# Phase 126 acceptance checklist — Model-driven Component data integration

[Plan and SalesOrder example](phase-126.md) · [Evidence and reuse](../journal/2026/12/2026-12-27-phase-126-replan.md)

Execution is paused until the [Phase 127](phase-127.md) Scala 3.9 baseline is available. Boxes track acceptance against the revised criteria. Prior commits and test results remain available. Credit matching evidence without repeating unchanged work. Record the evidence for each completed item.

## Restart on Scala 3.9

- [ ] Record the Scala 3.9.x CNCF and generator versions and reconcile the saved Session with the revised plan and existing evidence.
- [ ] Build and load the generated SalesOrder CAR on that baseline. Identify the first unmet acceptance criterion. Phase 126 completion is outside the Scala 3.3.8 release criteria.

## A. Model and generated path

### P126-01 — Reconcile the contracts

- [ ] P126-01: The 15 design decisions have owners, constraints and an observable contract. The current CML, Document and Snapshot decisions supersede conflicting earlier examples.
- [ ] P126-01.b: Map Money, Quantity, ordered groups, keys, labels, input, actions and derivation to supported Display versions. Preserve Phase 96.
- [ ] P126-01.c: Map existing results, missing producer capabilities and replacement tests to each delivery step. Identify the backend and fixture for each required guarantee.

### P126-01-model — Establish the generated input

- [ ] P126-01-model: Record reproducible CML, generator, CAR and runtime inputs. Verify the generated SalesOrder read bindings on ordinary load without application wiring. Distinguish missing Cozy support from a runtime failure.
- [ ] P126-01-model.b: Define target inputs and expected outputs for Summary, Detail, Display, a state-entry Document and a line-grain Data Product, including exclusions and negative cases. Include a second model with renamed fields and three children to expose hard-coded assumptions.

### P126-02-schema — Resolve the projection contract

- [ ] P126-02-schema: Eligible models derive default Document and Product descriptors without custom mappings. Import/Export, OpenAPI and MCP use the same ordered schema.
- [ ] P126-02-schema.b: Round-trip money, quantity, units, dates, instants, codes, typed references and ordered children. Reject lossy conversion, ambiguous overrides and incompatible types. Check locale and time zone.
- [ ] P126-02-schema.c: Verify SimpleObject and SimpleEntity defaults, domain attribute characteristics and overrides. Omission equals Default. Reject unknown, conflicting and wrong-kind policies.

### P126-02-access — Enforce access

- [ ] P126-02-access: Verify service, operation, projection, row and attribute authorization. Test protected fields through aliases, nested references, metadata and diagnostics. Derivation and policy selection grant no access.
- [ ] P126-02-access.b: Recheck caller, tenant, grants and scope on continuation. Reject tampering and revocation. Exercise row and elapsed-work limits.

### P126-02 — Check the Aggregate command

- [ ] P126-02: One authorized root command commits once. Trace the event to two independently refreshed Views and the expected amounts and revision.
- [ ] P126-02.b: Stale revision, missing line, denial, 0, 100 and overflow leave no change or event. An uncertain result causes readback without automatic command replay.
- [ ] P126-02.c: Preserve localized labels, stable line keys, typed amounts, pending refresh and v1 behavior. Expose no line CRUD or client recalculation.
- [ ] P126-02.d: The SalesOrder handoff identifies the fixture, versions, support matrix, limitations and reproducible observations.

### P126-02-display — Discover Display v2

- [ ] P126-02-display: Ordinary CAR bootstrap discovers the typed versioned provider without direct injection or a SalesOrder runtime branch.
- [ ] P126-02-display.b: Summary and Detail read SO-001 without writes or command dispatch.
- [ ] P126-02-display.c: Missing grants and principal changes cannot expose protected fields or rows.
- [ ] P126-02-display.d: Reject missing, duplicate, incompatible or wrongly typed bindings without downgrade. Retain v1 regression, focused checks, compilation, admission and review evidence.
- [ ] P126-02-display.e: Verify discovery against the installed candidate JAR and record the source commit, coordinates, path and evidence for Cozy. Reuse matching prior local publication results.

### P126-02-query — Verify persisted reads

- [ ] P126-02-query: Share the typed list and single-ID query contract, original caller context, identity, revision and failure cases with Cozy.
- [ ] P126-02-query.b: A persisted order yields matching Summary and Detail with two ordered lines, ¥2,900 and the same revision.
- [ ] P126-02-query.c: After one quantity change, both queries return ¥4,100 at the new revision with stable IDs, SKUs and prices.
- [ ] P126-02-query.d: Deny unauthorized reads and preserve existing v1 and v2 cursor behavior. Retain focused checks, compilation, admission and review evidence.
- [ ] P126-02-query.e: Record committed and locally installed candidate evidence for the query handoff. Distinguish CNCF fixture results from Cozy-generated CAR results.

## B. Persistent state and Documents

### P126-03-store — Prove atomic writes

- [ ] P126-03-store: Bootstrap an owned EventStore domain. Persist covered Entity creates, updates, deletes and transitions, including child and batch writes. Capture both owners on moves. Preserve unrelated policies.
- [ ] P126-03-store.b: Inject failures at each write. Verify state, Entity events and managed position commit or roll back together. Test concurrent writers, retries, uncertain readback and restart.
- [ ] P126-03-store.c: Rehearse legacy migration and rollback in isolation. Reject missing bootstrap, mixed owners and unsupported atomicity. Invalidate obsolete continuations.

### P126-03 — Record Documents on state entry

- [ ] P126-03: State-only and external declarations generate equivalent bindings. Test document = true, explicit names, default and named policies. Combined identical definitions issue once. Conflicting CML reports both locations. Reject duplicate CAR identities.
- [ ] P126-03.b: Confirmed stores OrderConfirmation and an additional ConfirmationAudit atomically with the transition and evidence. Fail the second write and verify rollback. Retry the same occurrence after restart without duplication. Re-entry creates distinct records.
- [ ] P126-03.c: Verify authorized history, reference observations, retention and holds. D1 remains ¥2,900. Reissue D2 at ¥4,100 with lineage. Reprint retrieves stored structured facts without a renderer.
- [ ] P126-03.d: Preview, rejected transitions and edits without entry create no automatic issue. Reject stale or conflicting requests, missing required references and denied issue, read or reissue. An identical retry returns the stored result.

## C. Full and Incremental Snapshot

### P126-04-cow — Qualify DataStore independently

- [ ] P126-04-cow: Serialize begin with managed writes. Roll back first images with failed mutations. Cover insert, repeated update, deletion, reinsertion, key changes and capture failure.
- [ ] P126-04-cow.b: Race the ordered union of live and history keys against a writer. Compare with the starting cut for missing, duplicated or mixed values. Prove independent overlapping snapshots or explicit refusal.
- [ ] P126-04-cow.c: Complete, cancel, expire and restart. Fence stale handles and reclaim temporary history without losing durable event positions.

### P126-04-snapshot — Export Full Snapshot

- [ ] P126-04-snapshot: Omitted scope equals aggregate. Pin all roots and owned lines at one boundary. Test independent ID references, explicit inclusion, supported entity/component/datastore scopes and rejection of unsupported cuts. Unrelated writes create no history for this snapshot.
- [ ] P126-04-snapshot.b: Stream more than the working memory budget to a slow consumer. Record peak memory and history size. Verify concurrent writes, ordered child pagination, filters, empty results, terminal count and cancellation without partial publication.
- [ ] P126-04-snapshot.c: Verify keys, line grain, units, measures and exclusions. Exclude repeated totals and protected values. Reject unsupported asOf, changed scope and revoked access. Keep the baseline boundary after cleanup.

### P126-04 — Export Incremental Snapshot

- [ ] P126-04: Deduplicate affected roots in (A, B]. Quantity 2 → 3 → 5 yields 5. Writes after B wait. Bound scanning and temporary storage. Check empty pages, zero changes, child updates and moves against Full at B.
- [ ] P126-04.b: A consumer fixture using public operations replaces all SO-001 lines and verifies ¥3,600 and ¥4,100. Remove a child, interrupt a split group and retry twice. Publish data and checkpoint atomically without stale overwrite.
- [ ] P126-04.c: Test filter entry and exit, deletion, recreation and never-visible keys. Require safe scoped removal or resync. Exercise retention gaps, revoked access, incompatible tokens and fresh baseline recovery. Reject untracked external dependencies.

## D. Compatibility and integration

### P126-05-car — Check producer compatibility

- [ ] P126-05-car: Lint legacy and changed CARs. Check optional additions, incompatible removals, types, keys, grain, semantic review and major-version retirement.
- [ ] P126-05-car.b: Validate descriptors independently of Scala and reject unresolved required metadata.

### P126-05 — Assemble consumers

- [ ] P126-05: Verify required, optional, missing, ambiguous and incompatible dependencies and the Context Map edge.
- [ ] P126-05.b: Verify authorized discovery, runtime denial and limits after assembly.

### P126-06 — Verify integrated delivery

- [ ] P126-06: Run the SalesOrder sequence through one generated CAR in a SAR. Confirm all four outputs without handler registration, manual provider setup, freeze/render/project callbacks or a changes hook.
- [ ] P126-06.b: Record reproducible inputs, versions, outputs, denial cases and remaining gaps for Phase 119 and textus-olap in docs/spec/component-data-integration-acceptance.md.
- [ ] P126-06.c: Change the target state and a Product field in CML alone. Rebuild and reload. Verify capture moves and both exports follow the new selection using a fresh baseline. Invalid declarations fail explicitly.
- [ ] P126-06.d: Reconcile evidence for each Step. Record the full test result and independent review for the final candidate. Resolve blocking findings before closure.
