# Phase 127 — Scala 3.9 LTS and CAR ABI compatibility

status=in-progress
planned_at=2026-12-26
execution_started=true
p127_01_status=baseline_recorded_pending_compile_and_review
owner=CNCF

Progress: [Phase 127 checklist](phase-127-checklist.md).
[Coordinated release](https://github.com/asami/development-workstation/blob/main/docs/workflow/2027/01/scala-3.9-release-1.0.0.md) · [14-project checklist](https://github.com/asami/development-workstation/blob/main/docs/workflow/2027/01/scala-3.9-release-1.0.0-checklist.md)
Implementation: [migration journal](../journal/2026/12/2026-12-26-phase-127-scala-39-car-abi.md).

## Goal

Establish Scala 3.9.x LTS and Java 17 as the compatibility baseline for
goldenport-core, simplemodeling-model and goldenport-cncf 1.0.0.
Run released Scala 3.3 CARs unchanged alongside new Scala 3.9
CARs. Preserve existing service contracts and durable data across the upgrade.

Scala 3.9 LTS is the mandatory consumer and runtime ABI baseline.
Producers may compile with newer stable Scala versions and use newer
language features when the shipped artifacts pass the 3.9 checks.
Compile a clean consumer of each published Scala API with the baseline
compiler and run the delivered binaries with the baseline Scala libraries.
Generated Scala sources must also compile with 3.9. Apply these checks
to new dependencies and later CAR migrations.

Java 17 is the minimum supported runtime. Production may use newer Java
releases, including the latest stable release. The same shipped JARs and
CARs must start, serve requests and restart on Java 17 with Scala 3.9 LTS.

## Schedule

Start only after the NICT release coordinator records R5 official publication
of the reorganized three-PoC set. Record the final manifest and retrieved
artifacts before opening the first Step. Staging, a source tag or a single
producer release cannot satisfy this prerequisite. P127-01 has been issued;
the coordinator publication record and retrieved five-CAR crosswalk are
recorded in the migration journal. The representative replay and known baseline inventory are recorded; the
Step remains open for the registered compile check and independent review.

## Delivery groups

| Step | Owner and work | Observable outcome |
| --- | --- | --- |
| P127-01 | CNCF and NICT coordinator collect the R5 baseline | Released runtime, unchanged CARs, dependency graph, representative calls and private data fixtures can be replayed |
| P127-02 | Library owners stage Core → Model and parallel Collaborator API, all 1.0.0 | Clean Scala and Java consumers resolve the selected candidates |
| P127-03 | CNCF owner builds 1.0.0 from the 0.5.12 release lineage | Runtime loads the selected libraries and legacy fixtures |
| P127-04 | Cozy and sbt-cozy owners qualify both 1.0.0 tools | Final regeneration of Model and CNCF and clean generation for a Scala 3.9 CAR succeed |
| P127-05 | CNCF and CAR owners qualify representative mixed assemblies | Old and new CARs interoperate on Java 17, 21 and 25 |
| P127-06 | CNCF owner reviews and hands off the six platform projects | Verified published artifacts, generator pair, plugin and reusable compatibility results unblock the eight CAR releases |

## Dependency refresh

Inventory every direct and transitive dependency in P127-01. At each
migration's version freeze, select the latest stable release of every
runtime, build, generator, plugin and test dependency, including major
upgrades. Record the date, source and exact version. Exclude previews,
milestones, release candidates and snapshots. Pin the latest stable 3.9.x
patch for baseline tests independently of the producer compiler. Keep
the Cozy host on the latest stable Scala 2.12 patch at its next edit.

Apply this rule to Cats Effect across Core, Model, CNCF, generated projects
and migrating CARs. Version 3.7.1 is the planning baseline. Adopt a newer
stable release if available at freeze. Resolve incompatibilities while
preserving Java 17 and the supported ABI. A dependency below the selected
stable release blocks acceptance of the affected migration. Keep the old
dependency set for the final old-line publication of unfinished CARs.

## Version and adoption policy

The 2027-01-01 coordinated release assigns **1.0.0** and the exact commit
subject `1.0.0 (20270101)` to all 14 registered projects, including the
Java Collaborator API and Scala 2.12 generation tools. Phase 127 owns
platform qualification and handoff for rows 01–06. Use staged representative
CARs for P127-05. The release coordinator tracks the remaining chains
AiRuntime → sm-workflow, Scraper → SIE → BoK and Lake → Workbench, then
Fact Lens across the two knowledge chains. Verify both installed applications
and all 14 releases in the coordinated checklist.

Check each coordinate before promotion. Preserve released artifacts and
use a settled source revision for migration. Complete any included unfinished
old-line work on its original toolchain first. Other existing CARs enter
migration at their next change. Keep the NICT R5 release as a control.

## Acceptance

Run the Java 17 baseline and repeat with identical artifacts on Java 21
and 25. Include the selected production JDK if different. Cover JVM linkage,
Scala compilation and TASTy consumption, CAR discovery and calls, and
storage compatibility independently. Require working legacy calls and
restarts for the supported set. Resolve failures before sign-off. Preserve
the released legacy bytes for regression tests and rollback.
