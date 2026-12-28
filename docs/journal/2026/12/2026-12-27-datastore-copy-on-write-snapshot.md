# 2026-12-27 Full Snapshot export and the single CNCF writer

The existing Data Product prototype captures projected facts in memory before
serving pages. Paging alone therefore leaves total data size as a memory limit.
A single read transaction across a slow export would also tie database resources
to consumer speed.

We chose a generic DataStore Snapshot using the owning writer to retain only
the first pre-change image per key and Snapshot number. The insert marker and
the union of history and live keys address two easy omissions in a live scan.
The bounded read must also cover the history lookup and live value together.

Full Snapshot is the first delivery target. Its start boundary connects to
later Changes work. Closing a Snapshot releases temporary history, so this
decision does not supply a durable change log or a Document archive.

See the [design](../../../design/datastore-copy-on-write-snapshot.md),
[trial cases](../../../notes/datastore-copy-on-write-snapshot.md),
[Phase 126](../../../phase/phase-126.md) and
[document lifecycle](../../../rules/document-lifecycle.md).
The paused Session and existing code were left intact. Earlier bounded
materialization results do not qualify this new behavior.

## Follow-up — Scope selection

The existing persistence model treats an order and its owned lines as one consistency unit. We adopted Aggregate as the default Full Snapshot scope and retained explicit CML overrides. CNCF resolves the logical scope once and registers all covered storage under a single boundary. External references stop at IDs unless explicitly included. This keeps unrelated writes outside temporary history and leaves the generic DataStore API independent of the model. The planned qualification now covers scope equivalence and isolation.
