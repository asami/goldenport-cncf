# Phase 127 acceptance checklist

[Plan](phase-127.md) · [Migration and test procedure](../journal/2026/12/2026-12-26-phase-127-scala-39-car-abi.md)

- [ ] P127-01 — Confirm NICT R5 publication and retrieve the exact release manifest, runtime and CARs. Record baseline outcomes and component migration states.
- [ ] P127-02 — Pin Scala 3.9.x, JDK and sbt versions. Resolve Core → Model, assess Collaborator API separately, verify Java 17 bytecode and API use, and record minor releases and binary comparison findings.
- [ ] P127-03 — Compile and test CNCF 0.6.0 with the selected dependencies. Run the unchanged precompiled client and legacy CARs. Verify class loading and negotiated version ranges.
- [ ] P127-04 — Confirm Cozy's Scala 2.12 patch and 3.9 output. Record each affected generator's minor bump. Generate from CML, compile, package and load a CAR with the released toolchain candidates. Rebuild CNCF with the final generator selection.
- [ ] P127-05 — Run the journal matrix on Java 17, 21 and 25 with identical artifacts. Verify both directions of old/new calls, negative cases, restart, legacy data and rollback. Resolve all compatibility blockers.
- [ ] P127-06 — Complete integrated tests and independent review. Verify published artifacts by clean retrieval. Record the reusable ABI suite, owners and next-change triggers, including old-line publication for unfinished CARs.

For each result retain the actual coordinates, JDK, selected runtime and
providers, operation, expected and observed outcome, and evidence location.
Record failures and unexecuted cases explicitly.
