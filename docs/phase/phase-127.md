# Phase 127 — Scala 3.9 LTS and CAR ABI compatibility

status=planned
planned_at=2026-12-26
execution_started=false
owner=CNCF

Progress: [Phase 127 checklist](phase-127-checklist.md).
Implementation: [migration journal](../journal/2026/12/2026-12-26-phase-127-scala-39-car-abi.md).

## Goal

Establish Scala 3.9.x LTS and Java 17 as the compatibility baseline for
CNCF 0.6.x. Run released Scala 3.3 CARs unchanged alongside new Scala 3.9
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
producer release cannot satisfy this prerequisite.

## Delivery groups

| Step | Owner and work | Observable outcome |
| --- | --- | --- |
| P127-01 | CNCF and NICT coordinator collect the R5 baseline | Released runtime, unchanged CARs, dependency graph, representative calls and private data fixtures can be replayed |
| P127-02 | Library owners migrate goldenport-core, then simplemodeling-model and affected API dependencies | Resolvable minor releases, Java 17 targets and verified public signatures |
| P127-03 | CNCF owner builds the 0.6.0 candidate | Scala 3.9.x runtime starts with the selected libraries and loads the legacy fixtures |
| P127-04 | Cozy and generator owners qualify 3.9 output | A clean generated project compiles and packages against the candidate and the CNCF build is reproducible |
| P127-05 | CNCF and CAR owners qualify mixed assemblies | Unchanged legacy and newly generated CARs interoperate on Java 17, 21 and 25 |
| P127-06 | CNCF owner reviews the release and hands off gradual adoption | Publish qualified platform and generator versions in dependency order and retain the compatibility suite for subsequent patches |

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

Advance the minor version and reset patch to zero at each migration
boundary, for example 0.7.5 → 0.8.0. Recheck the last published coordinate
before choosing the next available minor. Apply this rule to the Scala 3
libraries and runtime, the first Cozy release targeting 3.9, and each
upstream generator library or plugin changed to enable that output.
Cozy itself stays on Scala 2.12 and takes the latest stable 2.12 patch
when next edited.

Published CARs keep their released binaries until the next source change.
For work already in progress, finish and publish the settled source with
its existing toolchain first. Migrate that CAR and bump its minor on the
following change. Start new components on the qualified baseline. Each
component owner tracks its own release. Phase closure requires representative
mixed operation and a migration record for each component, without waiting
for every future component edit.

## Acceptance

Run the Java 17 baseline and repeat with identical artifacts on Java 21
and 25. Include the selected production JDK if different. Cover JVM linkage,
Scala compilation and TASTy consumption, CAR discovery and calls, and
storage compatibility independently. Require working legacy calls and
restarts for the supported set. Resolve failures before sign-off. Preserve
the released legacy bytes for regression tests and rollback.
