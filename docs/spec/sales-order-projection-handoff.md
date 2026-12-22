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

[DisplayProjectionV2](../../src/main/scala/org/goldenport/cncf/display/DisplayProjectionV2.scala) supplies an explicit typed Scala boundary. Cozy generation, Component service discovery for v2, wire transport, browser consumption, and a released producer/consumer pair require their own qualification. The local event receipt demonstrates the command path and event count; a failed append after the root write is reported as uncertain even if the event engine reports success. Atomic persistent Entity and EventStore commit and restart belong to P126-03-store.

## Reproducing the local evidence

Use the ordinary Phase 126 `compile` and `test-admission` checks in the owning sm-workflow Session. Inspect the selected testcase identities for `SalesOrderExchangeSpec` and `DisplayProjectionV2Spec`. The executable specs record individual rejection cases, the committed before/after readback, field denial, stable typed amounts and keys, and pending then ready observations. Native check results identify the actual tested candidate. This handoff describes the local fixture and excludes any claim of downstream acceptance.
