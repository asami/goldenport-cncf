# Phase 126 — Component Data Integration Foundation (Document / Data Product)

status=in-progress
planned_at=2026-12-19
execution_started=true
owner=CNCF
checklist=[Phase 126 checklist](phase-126-checklist.md)

## Outcome and decision authority

A Component owns its business state and publishes authorized projections from
one semantic model. Display presents a View, Document freezes issued facts
for operational use, and Data Product supplies analytical rows at a consistent
cut followed by pull changes. A developer should need no projection-specific
code for the eligible defaults. Derivation grants no access.

Read the [proposal, especially section 9](../notes/component-data-integration-foundation-proposal.md),
[original rationale](../journal/2026/12/2026-12-19-component-data-integration-foundation.md)
and [design decisions and protocols](../journal/2026/12/2026-12-22-phase-126-component-data-integration-design.md).
P126-01 qualifies those decisions and publishes the normative design and
specification. Record any departures with evidence. Preserve accepted work when adopting a revised plan.

## CNCF 0.5.10 release scope

CNCF 0.5.10 includes the full Phase 126 scope. Prepare the formal release
after the existing GoalPhase Session accepts the remaining Steps through
P126-06 and closes the Phase with its full test and independent review.
Track Step acceptance through the retained Session and release readiness
through the accepted Phase result.

## SalesOrder acceptance oracle

Use the [shared reference](../notes/display-model-v2-abstract-ui.md#salesorder)
from Cozy Phase 98 and Toolchain Runner Phase 2. Resolve business number
SO-001 to the persisted order ID. Keep the ID, number, ordered line numbers,
SKUs and unit prices stable. Line identity is local to the root.

| Observation | Before | After |
| --- | --- | --- |
| Line 1 | 2 × ¥1,200 = ¥2,400 | 3 × ¥1,200 = ¥3,600 |
| Line 2 | 1 × ¥500 = ¥500 | 1 × ¥500 = ¥500 |
| Summary | 2 lines, ¥2,900 | 2 lines, ¥4,100 |

Authorize `changeLineQuantity(orderId, lineNo, quantity, observedRevision)`.
Validate membership, revision and quantity 1–99. Commit one Aggregate update
to Entity state. Use checked server-side whole-yen arithmetic. Follow the
committed event to independent `SalesOrderSummaryView` (ID, number, line
count, total) and `SalesOrderDetailView` (ID, number, total and ordered
lines with number, SKU, unit price, quantity and subtotal) Queries. Confirm
the new revision before showing success. Refresh a pending View within a
bound. Resolve an uncertain outcome by reading state. Never replay the
Command automatically, expose line CRUD or recalculate totals in the client.

P126-02 qualifies the typed Scala projection. P126-02-display supplies the
Component discovery path for Cozy P98-03. P126-02-query supplies the
authorized Entity Query path and same-snapshot revision contract. Use a CNCF-owned CAR fixture to
avoid a circular dependency on Cozy generation. Cozy and
simplemodeling-lib supply CML generation and typed bindings. Flutter owns
rendering and input. Toolchain Runner P2-00 selects compatible releases and
the demonstration requires real browser re-query. P126-03 through P126-06
remain mandatory for this Phase and do not gate that demonstration.

## Delivery boundaries

- **P126-01 and P126-02.** Reuse [Phase 96](phase-96.md), Cozy Phase 74
  semantics and PresentationContext. Compare [ABI candidates](../notes/display-model-abi-v2-candidates.md).
  Qualify the shared schema and access checks before exposing projections.
- **P126-02-display.** After P126-02 and before P126-03-store, define a
  reusable Display v2 provider contract for normal Component bootstrap.
  Discover and register the provider from CAR metadata, validate the v2 ABI
  and resolve one typed binding per declared Summary and Detail Query.
  Apply current service, operation, projection, field and row authorization
  before exposing data. Discovery grants no access. Keep the v1 route intact.
  Reject unsupported or ambiguous v2 declarations without a silent downgrade.
  Keep SalesOrder business logic in the fixture.
- **P126-02-query.** After P126-02-display and before P126-03-store, connect
  the registered provider to component-owned, read-only Query operations with
  the original caller's runtime context and authorization. Use authorized
  Entity enumeration and single-ID lookup. Keep the identity and revision
  from the same persisted snapshot as each projected row. Share the typed
  interface and registration example with Cozy before implementation completes.
  Prove the persisted SO-001 round trip inside an ordinary CNCF-owned test CAR.
- **P126-03.** Qualify transactional persistence first. Issued facts are
  immutable records of observations. Entity remains authoritative.
  [Phase 119](phase-119.md) owns layout, report generation and printing.
- **P126-04.** Use [managed event cursors](../spec/event-cursor-and-delivery-index.md)
  per Component domain. Require a stable cut and durable changes. Reject
  unsupported providers explicitly. Do not add a CDC or history store.
  Integration Events and Component reception policy remain deferred.
- **P126-05.** Validate language-independent contracts under [Phase 125](phase-125.md)
  at CAR and SAR boundaries. Assembly never grants runtime access.
- **P126-06.** Prove both handoffs with CNCF fixtures. Consumers such as
  `textus-olap` own analytical storage, SCD2, cubes, aggregation and exports.
  Domain specialists define metrics, dashboards and report formats.

## Display v2 handoff to Cozy P98-03

Load a packaged test CAR through the ordinary Component factory. Verify the
persisted SO-001 list and detail, one quantity change and two independent
refetches, including access denial and same-snapshot revisions.
Direct Scala calls or manual provider registration cannot establish discovery.
Update the [handoff](../spec/sales-order-projection-handoff.md) with the
provider interface, registration metadata, supported versions, query bindings,
negative cases and reproducible results. After validation and independent
review, publish the corrected CNCF `0.5.8-SNAPSHOT` locally and verify discovery
using the installed JAR. Send Cozy the coordinates, resolved path, source commit
and evidence. Cozy verifies its own generated CAR in P98-03. This handoff
requires no public release or browser run.

## Execution and evidence

Use the repository identity `goldenport-cncf` and the paired repository paths
`docs/phase/phase-126.md` and `docs/phase/phase-126-checklist.md` as the
Goal Phase document source. Revision 3 is adopted in the existing sm-workflow
Session. The accepted prefix runs through P126-02-query. Resume at
P126-03-store using the Session's retained Step results.

For each Step record the changed paths, fixture and backend, expected and
observed results and evidence location against each bound item. For P126-01
review the decision matrix and contract examples. For implementation Steps
run focused executable examples including refusals. Compile and test admission
alone cannot prove behavior. Keep evidence in the workflow and the named
handoff documents. Run the full test gate and independent review for closure.
Do not claim downstream acceptance from local fixtures. If a required change
falls outside ownership, revise the plan before expanding scope.

## Native execution plan

```sm-workflow-plan
{
  "schemaVersion": "sm-workflow.phase-plan.v1",
  "plan": {
    "identity": "goldenport-cncf-phase-126",
    "revision": "3",
    "phase": "PHASE-126",
    "repository": "goldenport-cncf",
    "steps": [
      {
        "identity": "P126-01",
        "purpose": "Qualify the contracts",
        "ownedPaths": [
          "docs/design/component-data-integration.md",
          "docs/spec/component-data-integration.md"
        ],
        "dependencies": [],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-02-schema",
        "purpose": "Derive typed exchange descriptors",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection",
          "src/main/scala/org/goldenport/cncf/component",
          "src/test/scala/org/goldenport/cncf/component",
          "src/main/scala/org/goldenport/cncf/importer",
          "src/test/scala/org/goldenport/cncf/importer",
          "src/main/scala/org/goldenport/cncf/openapi",
          "src/test/scala/org/goldenport/cncf/openapi",
          "src/main/scala/org/goldenport/cncf/mcp",
          "src/test/scala/org/goldenport/cncf/mcp",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation"
        ],
        "dependencies": [
          "P126-01"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-02-access",
        "purpose": "Enforce provider access before exposure",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/security",
          "src/test/scala/org/goldenport/cncf/security",
          "src/main/scala/org/goldenport/cncf/service",
          "src/test/scala/org/goldenport/cncf/service",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection"
        ],
        "dependencies": [
          "P126-02-schema"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-02",
        "purpose": "Qualify the SalesOrder CQRS and Display slice",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/display",
          "src/test/scala/org/goldenport/cncf/display",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection",
          "src/main/scala/org/goldenport/cncf/component",
          "src/test/scala/org/goldenport/cncf/component",
          "src/main/scala/org/goldenport/cncf/entity",
          "src/test/scala/org/goldenport/cncf/entity",
          "src/main/scala/org/goldenport/cncf/unitofwork",
          "src/test/scala/org/goldenport/cncf/unitofwork",
          "src/main/scala/org/goldenport/cncf/event",
          "src/test/scala/org/goldenport/cncf/event",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation",
          "src/main/scala/org/goldenport/cncf/security",
          "src/test/scala/org/goldenport/cncf/security",
          "docs/spec/sales-order-projection-handoff.md"
        ],
        "dependencies": [
          "P126-02-access"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-02-display",
        "purpose": "Discover and authorize typed Display v2 providers through normal CAR loading",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/display",
          "src/test/scala/org/goldenport/cncf/display",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection",
          "src/main/scala/org/goldenport/cncf/component",
          "src/test/scala/org/goldenport/cncf/component",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation",
          "src/main/scala/org/goldenport/cncf/security",
          "src/test/scala/org/goldenport/cncf/security",
          "docs/spec/sales-order-projection-handoff.md",
          "docs/spec/component-data-integration.md"
        ],
        "dependencies": [
          "P126-02"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-02-query",
        "purpose": "Connect Display v2 to authorized Entity Queries with same-snapshot revisions",
        "ownedPaths": [
          "src/main/scala/org/goldenport/cncf/component",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/display",
          "src/main/scala/org/goldenport/cncf/entity",
          "src/main/scala/org/goldenport/cncf/subsystem",
          "src/test/scala/org/goldenport/cncf/component",
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/scala/org/goldenport/cncf/display",
          "src/test/scala/org/goldenport/cncf/entity",
          "src/test/resources/component-data-integration",
          "docs/spec/component-data-integration.md",
          "docs/spec/sales-order-projection-handoff.md"
        ],
        "dependencies": [
          "P126-02-display"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-03-store",
        "purpose": "Prove atomic persistence and stream ownership",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/datastore",
          "src/test/scala/org/goldenport/cncf/datastore",
          "src/main/scala/org/goldenport/cncf/database",
          "src/test/scala/org/goldenport/cncf/database",
          "src/main/scala/org/goldenport/cncf/unitofwork",
          "src/test/scala/org/goldenport/cncf/unitofwork",
          "src/main/scala/org/goldenport/cncf/entity",
          "src/test/scala/org/goldenport/cncf/entity",
          "src/main/scala/org/goldenport/cncf/event",
          "src/test/scala/org/goldenport/cncf/event",
          "src/main/scala/org/goldenport/cncf/component",
          "src/test/scala/org/goldenport/cncf/component"
        ],
        "dependencies": [
          "P126-02-query"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-03",
        "purpose": "Implement immutable Document issuance",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation",
          "src/main/scala/org/goldenport/cncf/datastore",
          "src/test/scala/org/goldenport/cncf/datastore",
          "src/main/scala/org/goldenport/cncf/event",
          "src/test/scala/org/goldenport/cncf/event",
          "src/main/scala/org/goldenport/cncf/unitofwork",
          "src/test/scala/org/goldenport/cncf/unitofwork",
          "src/main/scala/org/goldenport/cncf/security",
          "src/test/scala/org/goldenport/cncf/security"
        ],
        "dependencies": [
          "P126-03-store"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-04-snapshot",
        "purpose": "Establish a consistent Data Product snapshot",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation",
          "src/main/scala/org/goldenport/cncf/entity",
          "src/test/scala/org/goldenport/cncf/entity",
          "src/main/scala/org/goldenport/cncf/datastore",
          "src/test/scala/org/goldenport/cncf/datastore",
          "src/main/scala/org/goldenport/cncf/event",
          "src/test/scala/org/goldenport/cncf/event",
          "src/main/scala/org/goldenport/cncf/security",
          "src/test/scala/org/goldenport/cncf/security"
        ],
        "dependencies": [
          "P126-03"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-04",
        "purpose": "Resume a bounded pull feed",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation",
          "src/main/scala/org/goldenport/cncf/event",
          "src/test/scala/org/goldenport/cncf/event",
          "src/main/scala/org/goldenport/cncf/datastore",
          "src/test/scala/org/goldenport/cncf/datastore",
          "src/main/scala/org/goldenport/cncf/security",
          "src/test/scala/org/goldenport/cncf/security"
        ],
        "dependencies": [
          "P126-04-snapshot"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-05-car",
        "purpose": "Validate producer contracts and compatibility",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/component",
          "src/test/scala/org/goldenport/cncf/component",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection",
          "src/main/scala/org/goldenport/cncf/cli",
          "src/test/scala/org/goldenport/cncf/cli",
          "src/main/scala/org/goldenport/cncf/assembly",
          "src/test/scala/org/goldenport/cncf/assembly"
        ],
        "dependencies": [
          "P126-04"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-05",
        "purpose": "Resolve consumer dependencies and authorized discovery",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "src/main/scala/org/goldenport/cncf/dataintegration",
          "src/main/scala/org/goldenport/cncf/component",
          "src/test/scala/org/goldenport/cncf/component",
          "src/main/scala/org/goldenport/cncf/assembly",
          "src/test/scala/org/goldenport/cncf/assembly",
          "src/main/scala/org/goldenport/cncf/subsystem",
          "src/test/scala/org/goldenport/cncf/subsystem",
          "src/main/scala/org/goldenport/cncf/service",
          "src/test/scala/org/goldenport/cncf/service",
          "src/main/scala/org/goldenport/cncf/operation",
          "src/test/scala/org/goldenport/cncf/operation",
          "src/main/scala/org/goldenport/cncf/security",
          "src/test/scala/org/goldenport/cncf/security",
          "src/main/scala/org/goldenport/cncf/projection",
          "src/test/scala/org/goldenport/cncf/projection"
        ],
        "dependencies": [
          "P126-05-car"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      },
      {
        "identity": "P126-06",
        "purpose": "Verify integrated delivery and record handoffs",
        "ownedPaths": [
          "src/test/scala/org/goldenport/cncf/dataintegration",
          "src/test/resources/component-data-integration",
          "docs/spec/component-data-integration-acceptance.md"
        ],
        "dependencies": [
          "P126-05"
        ],
        "checks": [
          "compile",
          "test-admission"
        ]
      }
    ],
    "phaseChecks": [
      "test"
    ],
    "repairLimit": 10
  },
  "bindings": [
    {
      "step": "P126-01",
      "items": [
        "P126-01",
        "P126-01.b",
        "P126-01.c"
      ]
    },
    {
      "step": "P126-02-schema",
      "items": [
        "P126-02-schema",
        "P126-02-schema.b"
      ]
    },
    {
      "step": "P126-02-access",
      "items": [
        "P126-02-access",
        "P126-02-access.b"
      ]
    },
    {
      "step": "P126-02",
      "items": [
        "P126-02",
        "P126-02.b",
        "P126-02.c",
        "P126-02.d"
      ]
    },
    {
      "step": "P126-02-display",
      "items": [
        "P126-02-display",
        "P126-02-display.b",
        "P126-02-display.c",
        "P126-02-display.d",
        "P126-02-display.e"
      ]
    },
    {
      "step": "P126-02-query",
      "items": [
        "P126-02-query",
        "P126-02-query.b",
        "P126-02-query.c",
        "P126-02-query.d",
        "P126-02-query.e"
      ]
    },
    {
      "step": "P126-03-store",
      "items": [
        "P126-03-store",
        "P126-03-store.b",
        "P126-03-store.c"
      ]
    },
    {
      "step": "P126-03",
      "items": [
        "P126-03",
        "P126-03.b",
        "P126-03.c"
      ]
    },
    {
      "step": "P126-04-snapshot",
      "items": [
        "P126-04-snapshot",
        "P126-04-snapshot.b"
      ]
    },
    {
      "step": "P126-04",
      "items": [
        "P126-04",
        "P126-04.b",
        "P126-04.c"
      ]
    },
    {
      "step": "P126-05-car",
      "items": [
        "P126-05-car",
        "P126-05-car.b"
      ]
    },
    {
      "step": "P126-05",
      "items": [
        "P126-05",
        "P126-05.b"
      ]
    },
    {
      "step": "P126-06",
      "items": [
        "P126-06",
        "P126-06.b",
        "P126-06.c"
      ]
    }
  ]
}
```
