# SalesOrder projection handoff

This contract supplies the CNCF portion of the SO-001 demonstration for Cozy P98-03 and Toolchain Runner P2-00. The Scala producer is a hand-written local fixture with a managed Entity root, explicit Exchange declarations, and typed Display bindings. Its source is [SalesOrderExchangeSpec](../../src/test/scala/org/goldenport/cncf/dataintegration/SalesOrderExchangeSpec.scala) and [SalesOrderDisplayFixture](../../src/test/scala/org/goldenport/cncf/display/SalesOrderDisplayFixture.scala). It uses no generated application or renderer.

## Producer contract

The provider owns `sales.changeLineQuantity(orderId, lineNo, quantity, observedRevision)`. Resolve the business number `SO-001` to the persisted root ID. Check the current command authorization, line membership, quantity 1–99 and observed Entity revision. Perform checked whole-yen arithmetic on the server. Issue the root update once. Pre-effect rejection leaves the prior state, revision and event observation intact. Once the writer is invoked, a failure or a missing event receipt is uncertain: an independent read can observe the root state but cannot establish event completion. The fixture does not automatically retry. It never calls the command as part of refresh.

List and detail run independent, bounded provider reads under current Exchange authorization. The list presents the admitted order ID, business number, line count, total and source revision. Detail adds the ordered line number, SKU, unit price, quantity and subtotal. The business number is presentation data and the managed Entity ID identifies the resource. Display receives immutable views after Exchange field and row checks. The list and detail share the same identity and amount when read at the same revision. Preserve the declared line order and use `(entityId, lineNumber)` as the repeated row key even if display order changes.

Exact fixture acceptance amounts are ¥2,900 at the original revision and ¥4,100 after changing line 1 from 2 to 3. Line 1 keeps its SKU and ¥1,200 unit price and line 2 stays at 1 × ¥500. Repeated reads and projections leave the root and event observations unchanged.

## Display binding

| Feature | Local support |
| --- | --- |
| Version | Exchange descriptor version 2 and explicit `cncf.logical-ui-generated.v2` admission for the bounded Scala projection. The typed instance has identity `cncf.display-model.v2`. |
| Scalars | Exact decimal plus currency or unit. Amounts remain numeric, in JPY for the fixture. Quantity uses `EA`. |
| Locales | The binding resolves the label from `PresentationContext` using an exact language tag, then the base language, then the default label. A renderer owns number formatting. |
| Detail lines | Ordered repeating group with a stable parent-scoped key. |
| Action | Each line carries a typed quantity input and the inert target `sales.changeLineQuantity`. The selected row key and observed resource revision belong to the command input. Current command authorization still applies. |
| Refresh | An independently observed revision older than the committed receipt keeps the UI pending. A reread for the same resource at that revision or later can finish refresh. The caller bounds the reread attempts and retains the last observed values while pending. |
| v1 | The existing v1 admission, five value kinds and projection continue through the v1 entry points. |

[DisplayProjectionV2](../../src/main/scala/org/goldenport/cncf/display/DisplayProjectionV2.scala) supplies the typed Scala projection. The CAR registration and wire contract under development is described below; its packaged fixture and candidate checks must be executed before claiming runtime qualification. Cozy generation, browser consumption, and a released producer/consumer pair require their own qualification. The local event receipt demonstrates the command path and event count; a failed append after the root write is reported as uncertain even if the event engine reports success. Atomic persistent Entity and EventStore commit and restart belong to P126-03-store.

## CAR registration and requests

A producer opts in with `"extensions":{"displayV2Abi":"2"}` in its component descriptor. Its main JAR supplies `META-INF/services/org.goldenport.cncf.display.DisplayV2Provider`, containing one public no-argument implementation class. The declaration and implementation must originate in the loaded component's own main JAR; a parent classpath or dependency JAR cannot fill a missing declaration. The provider's `bindings(component)` returns component-owned `DisplayV2Provider.binding` values. Each binding pairs distinct Summary and Detail Exchange output operation identities and selected fields with `DisplayProjectionV2.ListDefinition` and `DetailDefinition`; the definitions use `cncf.logical-ui-generated.v2` and ABI version 2. See [DisplayV2Provider](../../src/main/scala/org/goldenport/cncf/display/DisplayV2Provider.scala) for the constructor types and bounded cursor contract. The source supplies the grant source, tenant, policy revision, current-subject checks, executor, cursor and limits. Decoders receive rows only after Exchange authorization and filtering.

For example, the fixture's service file contains `fixture.displayv2.FixtureProvider`. Its [provider source](../../src/test/scala/org/goldenport/cncf/component/PackagedDisplayV2Fixture.scala) constructs a `Source`, a `Query` for each operation and paired projection definitions, then returns `DisplayV2Provider.binding(...)` from `bindings`. A production provider substitutes its own component identity, policy, protected reader and model-specific decoders; no manual runtime registration is required.

The normal component service is `display-v2`. A list request selects operation `query` with `resourceType` and `screenId`; a detail request selects `read` with those properties and canonical `resourceId`. For example, the local packaged fixture uses `resourceType=Order`, `screenId=order-list` for query and `screenId=order-detail` for read. The result is JSON with `schema: "cncf.display-model.v2"`, numeric `version: 2`, and `type: "list"` or `"detail"`. Lists contain `items`; details contain `resource`, `fields`, and `group`. Resource revisions are canonical strings. Typed field values retain their `text`, `number`, `money`, or `quantity` kind; money carries amount and currency, and quantity carries amount and unit. Actions are inert descriptors and still require separate command authorization.

Bootstrap validates the complete binding set before publishing the v2 service. Missing, incompatible or ambiguous providers fail admission. Each request applies the bound operation's current subsystem authorization and the Exchange grant, CML rule, projection, field and row checks before returning a model. Existing v1 `display` routes remain separate. [PackagedDisplayV2Spec](../../src/test/scala/org/goldenport/cncf/component/PackagedDisplayV2Spec.scala) supplies a synthetic CAR and normal subsystem requests. Cozy's generated producer requires its own acceptance.

## Registered Entity Queries

Keep the same CAR declaration and service file for operation-backed providers. The provider's `bindings(component)` returns the binding built from its Exchange declaration, its two Query definitions, and the existing typed projections.

```scala
val source = DisplayV2Provider.QuerySource(
  declaration, grantSource, tenantFor, policyRevision, permitProjection,
  permitField, permitTenantRow, permitRow, executor,
  maxRows = 64, maxNanos = readBudgetNanos,
  detailIdProperty = "orderId", entityIdField = "orderId"
)
val binding = DisplayV2Provider.queryBinding(
  "order", "Order", DisplayProjectionV2.definitionIdentity, DisplayProjectionV2.version,
  source, summaryQuery, detailQuery, listView, detailView
)
```

The Summary Query receives the server's integer `limit` and returns an Exchange row array in `OperationResponse.Json`. The Detail Query receives the canonical Entity ID in the named property and returns one Exchange row in `OperationResponse.Json` or `OperationResponse.RecordResponse`. Both names default to `id`. Each selected row includes the canonical ID and a positive integral `revision`. The projected resource must match both. The existing Display response represents the revision as a string.

For a model with embedded revisions, enumerate through protected `entity_search` with `EntitySearchScope.Store` and the supplied limit. Use `EntityQuerySnapshots.embeddedC(result)` to pair every authorized row with the revision on that same decoded Entity. For detail, use protected `entity_load_snapshot` or the detached carrier from `entity_load_detached`. Detached enumeration requires a source that captures each Entity and its revision in a single observation.

CNCF admits the Exchange grant and the registered operation and dispatches the same component's Query under the current caller. Tenant, row and field policies apply before typed projection. Missing authority, unknown detail IDs, invalid payloads and exhausted scan budgets return the closed Display read failure. An authorized list can be empty. Cancellation at the time limit is cooperative for the Query and its datastore.

## Reproducing the local evidence

Use the ordinary Phase 126 `compile` and `test-admission` checks in the owning sm-workflow Session. Inspect the selected testcase identities for `SalesOrderExchangeSpec` and `DisplayProjectionV2Spec`. The executable specs record individual rejection cases, the committed before/after readback, field denial, stable typed amounts and keys, and pending then ready observations. Native check results identify the actual tested candidate. This handoff describes the local fixture and excludes any claim of downstream acceptance.
