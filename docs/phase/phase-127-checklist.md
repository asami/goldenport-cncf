# Phase 127 acceptance checklist

[Plan](phase-127.md) · [Migration and test procedure](../journal/2026/12/2026-12-26-phase-127-scala-39-car-abi.md)

- [ ] P127-01 — Confirm NICT R5 publication and retrieve the exact release manifest, runtime and CARs. Record baseline outcomes and component migration states.
  - [ ] Inventory all direct and transitive dependencies across runtime, build, generator, plugin and test configurations. Record the freeze date, release source and exact latest stable version for each, including major upgrades.
- [ ] P127-02 — Pin Scala 3.9.x, JDK and sbt versions. Resolve Core → Model, assess Collaborator API separately, verify Java 17 bytecode and API use, and record minor releases and binary comparison findings.
  - [ ] Record the producer compiler separately. For each published Scala API, compile a clean Scala 3.9 LTS consumer against the shipped binaries, including TASTy, inline methods and givens where applicable.
  - [ ] Update all foundation dependencies to their latest stable releases. Align Cats Effect, kernel and std on the latest stable version at freeze (3.7.1 or newer).
- [ ] P127-03 — Compile and test CNCF 0.6.0 with the selected dependencies. Run the unchanged precompiled client and legacy CARs. Verify class loading and negotiated version ranges.
  - [ ] Refresh CNCF runtime and test libraries. Inspect dependency trees, evictions and published metadata for the selected versions.
- [ ] P127-04 — Confirm Cozy's Scala 2.12 patch and 3.9 output. Record each affected generator's minor bump. Generate from CML, compile, package and load a CAR with the released toolchain candidates. Rebuild CNCF with the final generator selection.
  - [ ] Compile generated sources with Scala 3.9 LTS and verify generated dependency defaults and a clean consumer's resolved versions against the new baseline.
- [ ] P127-05 — Run the journal matrix on Java 17, 21 and 25 with identical artifacts. Verify both directions of old/new calls, negative cases, restart, legacy data and rollback. Resolve all compatibility blockers.
  - [ ] On a real Java 17 VM with Scala 3.9 LTS, verify the loaded library versions, startup, normal and error paths, shutdown and restart of the delivered JARs and CARs. Exercise features built with newer compilers.
  - [ ] Production may use the latest stable Java. If the selected production JDK falls outside the matrix, repeat the checks there with the same binaries.
  - [ ] Verify the shared runtime loads the selected latest stable Cats Effect. Exercise cancellation and resource cleanup through old and new CARs.
- [ ] P127-06 — Complete integrated tests and independent review. Verify published artifacts by clean retrieval. Record the reusable ABI suite, owners and next-change triggers, including old-line publication for unfinished CARs.
  - [ ] Before promotion, compare each migrated module's resolved graph and packaged dependencies with the dated stable versions. Resolve every mismatch and confirm Java 17 and ABI checks pass. Repeat at each later CAR migration.

For each result retain the actual coordinates, JDK, selected runtime and
providers, operation, expected and observed outcome, and evidence location.
Record failures and unexecuted cases explicitly.
