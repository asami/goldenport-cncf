# Entity Kind and Event Responsibility Discussion

Date: 2026-12-07 (JST)

The discussion began with the existing seven Entity kinds and the distinction
between master data and transaction data. A product is repeated reference data.
A purchase has an active period, then remains as a passive record under the
same identity. Memory residency and data lifetime are different decisions.

The first alternative put `workflow` below `task` and considered generating
inheritance for a CML Powertype. It captured the conceptual relationship,
but raised the question of whether public models need a separately selectable
`task`. The term also overlaps with an execution unit. A scoped inspection of
tracked CNCF, Cozy, sm-workflow and selected Textus/NICT application sources
found no explicit application declaration of `entityKind = task`. That is
not an inventory of installed descriptors. CNCF's legacy operation-kind
conversion and distinct Task runtime policy still exist.

The direction selected for the proposal is one public axis with `master`,
`workflow`, `document`, `asset`, `actor` and `system`. Keep `task`
only for existing internal compatibility and leave it out of the public
specification. Do not implicitly convert it to `workflow`. Document and
asset distinguish authored content from separately stored payloads. Actor
represents an externally owned entity; system serves CNCF operations.
Consequently this proposal does not depend on Powertype inheritance support.

The event-driven architecture led to separating current Entity state,
persistent business events, and execution Observability. Prefer persistent
Domain Events for business history rather than introducing a general-purpose
record Entity. Consider a separate Entity only where an independent domain
record contract is needed. Event Sourcing was not selected as the standard:
the cost of maintaining reconstruction and event evolution is not justified
for most applications. An application may implement it on CNCF if its domain
needs it. The related design and specification record the standard boundary;
they do not introduce a new storage or delivery guarantee.

[Specification proposal](../../../notes/entity-classification-and-event-boundaries-proposal.md).
No implementation, tests, migrations or publication were part of this work.
