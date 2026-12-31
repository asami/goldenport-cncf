# Phase 127 acceptance checklist

[Plan](phase-127.md) · [Migration and test procedure](../journal/2026/12/2026-12-26-phase-127-scala-39-car-abi.md)
[Coordinated release](https://github.com/asami/development-workstation/blob/main/docs/workflow/2027/01/scala-3.9-release-1.0.0.md) · [14-project checklist](https://github.com/asami/development-workstation/blob/main/docs/workflow/2027/01/scala-3.9-release-1.0.0-checklist.md)

- [ ] Verify all 14 targets are 1.0.0 with release subject `1.0.0 (20270101)`. Separate the R5 control, operational baseline and staged candidates.

- [ ] P127-01 — Confirm NICT R5 publication and retrieve the exact release manifest, runtime and CARs. Record baseline outcomes and component migration states.
  - [ ] Inventory all direct and transitive dependencies across runtime, build, generator, plugin and test configurations. Record the freeze date, release source and exact latest stable version for each, including major upgrades.
  - [ ] Retain the retrieved originals, precompiled callers, matching synthetic backup and old-line inputs outside Git; preserve their release crosswalk and replay evidence.
  - [ ] Carry the verified representative three-PoC cases, synthetic SQLite backup and failed fixture observations forward; complete the broader compatibility and rollback matrix in P127-05.
  - [ ] Review the recorded adoption register and known baseline inventory. Resolve attributed metadata exceptions and re-resolve each producer's graph at its P127-02/03/04 freeze. Run the registered Compile check and independent review before closing this Step.
- [ ] P127-02 — Pin Scala 3.9.x, JDK and sbt. Stage goldenport-core 1.0.0 → simplemodeling-model 1.0.0 including 0.2.3 changes. Stage cncf-collaborator-api 1.0.0 independently. Verify Java 17 linkage, coordinates and binary compatibility.
  - [ ] Record the producer compiler separately. For each published Scala API, compile a clean Scala 3.9 LTS consumer against the shipped binaries, including TASTy, inline methods and givens where applicable.
  - [ ] Update all foundation dependencies to their latest stable releases. Align Cats Effect, kernel and std on the latest stable version at freeze (3.7.1 or newer).
- [ ] P127-03 — Build goldenport-cncf 1.0.0 from 0.5.12 with the three library candidates. Run the unchanged precompiled client and legacy CARs. Verify class loading and negotiated version ranges.
  - [ ] Refresh CNCF runtime and test libraries. Inspect dependency trees, evictions and published metadata for the selected versions.
- [ ] P127-04 — Qualify Cozy 1.0.0 and sbt-cozy 1.0.0 on compatible Scala 2.12 hosts. Record bootstrap inputs, regenerate Model and CNCF with final tooling and verify CML, generated ABI, packaging and loading.
  - [ ] Compile generated sources with Scala 3.9 LTS and verify generated dependency defaults and a clean consumer's resolved versions against the new baseline.
- [ ] P127-05 — Run the journal matrix on Java 17, 21 and 25 with identical artifacts. Verify both directions of old/new calls, negative cases, restart, legacy data and rollback. Resolve all compatibility blockers.
  - [ ] On a real Java 17 VM with Scala 3.9 LTS, verify the loaded library versions, startup, normal and error paths, shutdown and restart of the delivered JARs and CARs. Exercise features built with newer compilers.
  - [ ] Production may use the latest stable Java. If the selected production JDK falls outside the matrix, repeat the checks there with the same binaries.
  - [ ] Verify the shared runtime loads the selected latest stable Cats Effect. Exercise cancellation and resource cleanup through old and new CARs.
- [ ] P127-06 — Complete integrated tests and independent review. Verify public retrieval of rows 01–06, CNCF distribution, compatibility catalog and plugin selector. Hand off the reusable ABI suite to all three CAR chains and track both roots in the coordinated checklist.
  - [ ] Verify the 1.0.0 artifact and descriptor versions for each component migrated from Scala 3.3 to 3.9. Confirm its resolved runtime and provider versions, and retain the earlier CAR and its retrieval evidence.
  - [ ] Before promotion, compare each migrated module's resolved graph and packaged dependencies with the dated stable versions. Resolve every mismatch and confirm Java 17 and ABI checks pass. Repeat at each later CAR migration.

For each result retain the actual coordinates, JDK, selected runtime and
providers, operation, expected and observed outcome, and evidence location.
Record failures and unexecuted cases explicitly.
