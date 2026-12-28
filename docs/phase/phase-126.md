# Phase 126 — Model-driven Component data integration

status=paused
planned_at=2026-12-19
replanned_at=2026-12-27
execution_started=true
owner=CNCF

Execution is paused. [Acceptance checklist](phase-126-checklist.md) · [Design](../design/component-data-integration.md) · [Contract](../spec/component-data-integration.md) · [Implementation inventory](../journal/2026/12/2026-12-27-phase-126-replan.md)

## Resume on Scala 3.9

Resume the remaining work on the Scala 3.9.x baseline established by [Phase 127](phase-127.md). Phase 126 does not block the Scala 3.3.8 release or the migration. Preserve shipped behavior and keep unfinished features out of the 3.3.8 release scope.

At restart, reconcile the saved Session and the revised checklist with the existing contract and SalesOrder work (`f73a61c7`, `af95c83d`). Verify the generated SalesOrder CAR on Scala 3.9 before accepting runtime behavior. Continue from the first unmet criterion.

## Goal

A developer defines a model in CML, builds it with Cozy and loads the generated CAR through ordinary CNCF startup. An authorized caller can query and display current data, retrieve immutable records of business milestones and export consistent analytical data. Changing the model and rebuilding changes the behavior without editing Component registration code.

| Output | Source and time | Required result |
|---|---|---|
| View | Committed Entity state | Independent Summary and Detail queries with identity and revision |
| Display | Authorized View | Typed, localized presentation and a separately authorized business action |
| Document | Entry into a declared state | Immutable structured record committed with the transition |
| Data Product | Aggregate at a common cut | Bounded Full Snapshot followed by Incremental Snapshot pulls |

SimpleModeling defines the semantics and standard attribute policies. Cozy resolves declarations, defaults and typed bindings. CNCF admits the generated metadata, enforces authorization and supplies runtime behavior. A handwritten business command is allowed. Standard behavior requires no application handler registration, provider construction, renderer, projection callback or change hook. Optional extensions obey the same constraints.

## Delivery sequence

Work through the following subphases in order. Each Step maps to its matching [checklist section](phase-126-checklist.md). Reuse verified outcomes where the contract still matches. For changed behavior, record the new observation before accepting the Step.

### A. Prove the model and the generated path

| Step | Outcome |
|---|---|
| P126-01 | Reconcile the earlier decisions with the current contracts and inventory the code worth retaining. |
| P126-01-model | Freeze the SalesOrder CML example and expected outputs with Cozy. Load the existing generated read path first. Identify missing producer and runtime bindings for later Steps. |
| P126-02-schema | Derive ordered, typed exchange schemas and selectable [projection policies](../design/projection-policy.md) for all four outputs. |
| P126-02-access | Enforce caller, tenant, service, operation, projection, row and field restrictions independently of policy selection. |
| P126-02 | Verify the existing Aggregate command, committed event and independent read models against the example below. |
| P126-02-display | Retain normal Display v2 discovery, typed rendering metadata and v1 compatibility. |
| P126-02-query | Resolve generated Summary and Detail bindings through authorized Entity queries and prove the persisted round trip. |

The SalesOrder read path is the shared handoff to Cozy Phase 98 and Toolchain Runner Phase 2. Keep [the handoff](../spec/sales-order-projection-handoff.md) current. Flutter owns rendering and input. Toolchain Runner owns browser verification. The later storage and export work does not gate that demonstration.

Start with the supported read model. Add each new declaration to the generated fixture as its producer and runtime become available. An unsupported declaration must fail explicitly. Independent DataStore work can proceed against isolated tests while a producer change is pending. Require the generated path before accepting the corresponding integration.

### B. Record business milestones

| Step | Outcome |
|---|---|
| P126-03-store | Qualify one persistent backend for atomic Entity updates, durable Entity events and managed positions. Preserve Component domain ownership, rollback and restart guarantees. |
| P126-03 | Apply [state-entry Document bindings](../spec/component-data-integration.md#document-capture-on-state-entry) from State attributes, external definitions or both. Store selected post-transition facts and evidence atomically. Support preview, authorized history, original retrieval and explicit reissue. |

Document and Data Product are independent. [Phase 119](phase-119.md) and downstream renderers may read issued data by Document ID. XML and PDF generation, printing and artifact storage are outside Phase 126.

### C. Export a complete baseline, then refresh it

| Step | Outcome |
|---|---|
| P126-04-cow | Prove generic [DataStore Copy-on-Write](../design/datastore-copy-on-write-snapshot.md) under the owning writer. Keep the first pre-image or absence marker per covered key and Snapshot. |
| P126-04-snapshot | Export a Full Snapshot through bounded, ordered pages. Default to Aggregate scope. Pin all selected roots and owned state at one cut. Qualify this path independently before incremental work. |
| P126-04 | Use [managed EventStore positions](../spec/event-cursor-and-delivery-index.md) to select affected roots and a fresh cut to produce [Incremental Snapshot](../design/data-product-incremental-snapshot.md) replacements and removals. |

For a completed baseline A and a new cut B, the decisive test is **applying the interval (A, B] to A produces the same authorized rows as Full at B**. A consumer such as textus-olap stages, applies and checkpoints the results. Analytical storage, file formats and aggregation stay with consumers. Defer push delivery, per-event history reconstruction and arbitrary historical reads. No dedicated permanent change index or copy of every projected fact is required.

### D. Verify compatibility and delivery

| Step | Outcome |
|---|---|
| P126-05-car | Check [Phase 125](phase-125.md) language-independent metadata, schema evolution and legacy CAR compatibility. |
| P126-05 | Resolve required and optional dependencies in a SAR and verify authorized discovery. |
| P126-06 | Exercise all four outputs through the generated CAR, change only CML, regenerate and repeat. Deliver reproducible producer and consumer evidence. |

## SalesOrder reference sequence

Use [SO-001](../notes/display-model-v2-abstract-ui.md#salesorder). Keep the business number distinct from the persisted ID and key each ordered line by root ID and line number.

1. Enter Confirmed and record OrderConfirmation D1. Obtain a Full Snapshot at A. Both read models agree on two lines and ¥2,900.
2. Authorize `changeLineQuantity(orderId, lineNo, quantity, observedRevision)` once. Validate membership, revision and quantity 1–99. Use checked whole-yen arithmetic on the server.
3. Refetch Summary and Detail independently. Require the new revision before success. Bound pending refresh and resolve an uncertain outcome by readback without replaying the command.
4. Retrieve D1 unchanged. Explicit reissue at the new revision creates D2 with a predecessor and reason. An ordinary quantity edit alone triggers no new state-entry issue.
5. Pull through B. Replace the entire order group and compare with Full at B. Repeat after a child removal and after a consumer interruption.

| Observation | At A | At B |
|---|---|---|
| Line 1 | 2 × ¥1,200 = ¥2,400 | 3 × ¥1,200 = ¥3,600 |
| Line 2 | 1 × ¥500 = ¥500 | 1 × ¥500 = ¥500 |
| Current total | ¥2,900 | ¥4,100 |
| D1 | ¥2,900 | ¥2,900 |

## Completion and release

Record the candidate, CML and generated CAR versions, storage backend, observed results and limitations for each applicable check. Hand-built fixtures can isolate failures. Only ordinary generated-CAR execution qualifies the standard path. Close after the full test suite passes and independent review clears blocking findings.
