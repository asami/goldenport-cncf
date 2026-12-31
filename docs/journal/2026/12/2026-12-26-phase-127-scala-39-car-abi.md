# Scala 3.9 migration and the CAR compatibility baseline

Date: 2026-12-26

Decision for [Phase 127](../../../phase/phase-127.md) ·
[Acceptance checklist](../../../phase/phase-127-checklist.md)

## Release boundary

Use the recorded NICT R5 publication and the exact CARs and runtime
retrieved from its final release manifest as the historical control. The local tag
`nict-pre-reorg-cncf-0.5.6` identifies earlier source checkpoints. Keep it
for historical comparison. Record fixture data and execution output outside Git.

Scala 3.3 consumers cannot compile against newly published Scala 3.9
libraries. Keep the old dependency set available for unfinished projects.
Test the opposite direction with a 3.9 compiler and old binaries. Separate
that compilation test from running existing CARs on a newer runtime.
See [Scala 3.9 LTS](https://www.scala-lang.org/news/3.9/) and the
[Scala JDK compatibility table](https://docs.scala-lang.org/overviews/jdk-compatibility/overview.html).

## Coordinated release decision, 2027-01-01

[Coordinated release](https://github.com/asami/development-workstation/blob/main/docs/workflow/2027/01/scala-3.9-release-1.0.0.md) · [14-project checklist](https://github.com/asami/development-workstation/blob/main/docs/workflow/2027/01/scala-3.9-release-1.0.0-checklist.md)

Use 1.0.0 for every registered producer with the exact release commit subject
`1.0.0 (20270101)`. This supersedes the separate minor-version proposals.
Preserve earlier evidence under its original coordinates. The R5 fixtures
measure backward compatibility. CNCF 0.5.12 supplies the migration source.
The installed sm-workflow 0.1.2 and AiRuntime 0.2.4 remain available to
operate the migration while candidates run from a separate distribution.

| Producer | Transition | Qualification |
| --- | --- | --- |
| goldenport-core | 0.4.3 → 1.0.0 | Compare public types and run compiled callers |
| simplemodeling-model | 0.2.3 → 1.0.0 | Include 0.2.3 changes, resolve Core and regenerate with the final plugin |
| cncf-collaborator-api | 0.2.0 → 1.0.0 | Keep Java 17 signatures and unsuffixed coordinate |
| goldenport-cncf | 0.5.12 → 1.0.0 | Resolve all three libraries and replay the original fixtures |
| Cozy | 0.3.11 → 1.0.0 | Latest stable 2.12 host patch, 3.9 output and reinspection API |
| sbt-cozy | 0.1.20 → 1.0.0 | Check plugin host, generation, packaging and ABI extraction |

Verify generator dependencies before freezing. SimpleModeler already has
a 1.1.29 baseline. If changes are required, resolve scope and version order
explicitly before adding another producer. Preserve existing coordinates.

Pin the Scala 3.9.x LTS baseline and a JDK 25 build environment with a
compatible sbt and plugins. Set Scala `-release:17` and Java `--release 17`
for runtime modules and generated projects. Check runtime dependencies
including bundled libraries for Java 17 compatibility. Run the packaged
application on a real Java 17 VM. Keep build-tool requirements separate.

Java 17 is the minimum runtime. Production may use any supported newer
Java release, including the latest stable release. If the deployment JDK
is outside the matrix below, add it to the run. Use identical JARs and CARs
throughout. On Java 17 verify startup, service calls, failure handling and
restart with the actual Scala 3.9 LTS libraries. Record their loaded versions
and origins to catch an accidental runtime upgrade. Any optimization using
newer Java APIs must retain a working Java 17 path.

Record the producer compiler separately from the ABI baseline. Newer stable
Scala compilers and language features are eligible when the delivered
artifacts pass both consumer and runtime checks. For each public Scala API,
compile a clean 3.9 LTS consumer against the actual release candidate,
including uses of inline methods and givens where exposed. Compile generated
sources with 3.9 as well. Exercise the new features on the baseline runtime.
If 3.9 cannot read the TASTy or link the code, rebuild the affected API with
3.9 or isolate the newer implementation and repeat both checks.
See [Scala binary compatibility](https://docs.scala-lang.org/overviews/core/binary-compatibility-of-scala-releases.html).

### Refresh libraries with each Scala 3.9 migration

At activation, compare the declared versions in build.sbt, project.yaml,
plugin settings and generator templates with the resolved compile, runtime
and test graphs. Include plugins, generators and transitive libraries.
At version freeze, consult each producer's release history and published
coordinates. Record the date, source, current and latest stable versions,
including newer major lines. Exclude snapshots, previews, milestones and
release candidates. Pin exact versions for reproducible builds. Keep the
Scala 3.9 LTS test baseline and Scala 2.12 host on their latest stable patches.
Check published metadata again when a
CAR reaches its next change. Keep Scala 2 host dependencies separate from
Scala 3 output. Preserve historical binaries and old-line publication inputs.

Use [Cats Effect 3.7.1](https://central.sonatype.com/artifact/org.typelevel/cats-effect_3/3.7.1)
as the planning baseline and select the latest stable release at freeze.
At planning time goldenport-core declares 3.3.0 and simplemodeling-model
and goldenport-cncf declare 3.5.4. Align the direct dependencies and verify
that cats-effect, cats-effect-kernel and cats-effect-std resolve to that
release where used. Select the latest stable Cats Core and Free separately.
Keep this selection in the published dependency metadata and generated
builds. A local override can mask a stale consumer declaration.

Then update related families together, including http4s and FS2, Circe,
Pekko, JDBC drivers and HikariCP, Flexmark, logging and ScalaTest. Include
other libraries discovered in the inventory. When a major update changes
an API, migrate callers and templates together. If a dependency loses
Java 17 support or breaks the required ABI, record the failing case and
keep the affected migration open until resolved. Inspect sbt dependencyTree and
evicted output alongside the POM and packaged classpaths. Resolve conflicts
at the declaring module and repeat affected checks.

On the mixed runtime, record the actual class origins for IO, kernel and std
and check for unintended duplicate copies across class loaders. Run a
successful operation, a failing operation and a cancelled operation through
both CAR generations. Verify finalizers release acquired resources once and
that shutdown and restart complete. Keep provider-specific failures distinct
from linkage errors. Reuse this procedure when an existing CAR migrates.

### Break the CNCF and Cozy build dependency

1. Stage Core → Model and the independent Java API. Record the bootstrap
   plugin for Model as well as the released generator used for CNCF.
2. If generation blocks compilation, isolate the smallest failing CML
   case and bring forward the required generator change. Build that host
   against its supported released dependencies. Keep generated files derived
   from their source templates.
3. Point a clean generated consumer at the staged runtime. Update project
   defaults, Scala-version-specific output paths, source generators, tests
   and packaging metadata. Verify the resolved Scala libraries and plugin
   classpaths. Reject a stray local snapshot or old compiler on the 3.9 path.
4. Regenerate Model and CNCF with the final Cozy and sbt-cozy pair.
   Rebuild affected dependents and qualify those final bytes. Run P127-05
   with representative staged CARs. After review, publish rows 01–06 in
   resolved order and verify normal public catalog selection and loading.

## CAR adoption

The coordinated release migrates all eight registered CARs now. Resolve
AiRuntime from the actual sm-workflow assembly and build even when its ABI
list is empty. Freeze Scraper → SIE → BoK and Lake → Workbench independently.
Join both at Fact Lens and test the six-CAR assembly. Compare CML-derived
ABI with the last public contract before integration and again inside the CAR.
Verify installed sm-workflow and Fact Lens separately after publication.

Record owner, version, Scala line, runtime range, source status and next
action for the broader register. Apply the following schedule to components
outside the 14, including UserAccount, NICT Hub and the three PoCs.

* Published and unchanged — use the original CAR. At its next modification
  regenerate and build for 3.9, update its actual runtime requirement and
  release the migrated component as 1.0.0.
* In progress on the old line — finish the current work, freeze the source
  revision, publish the CAR with the existing toolchain and verify retrieval.
  Its next modification triggers migration and the 1.0.0 release. Retain the
  original build inputs until that first publication succeeds.
* New component — start on the qualified platform, with its own initial version.

When a changed component imports a provider API, check the consumer's
declared ABI range and resolve the intended provider in a clean assembly.
Keep old consumers on compatible published APIs. Do not widen ranges solely
to make the resolver accept a candidate.

## Repeatable compatibility tests

Build once. Run each candidate assembly on JDK 17, 21 and 25 using the
same artifacts, a fresh test store or an isolated copy of prior state,
and the ordinary installed launcher. Record actual provider identity,
version, class origin and data revision alongside the outcome.

| Runtime | Caller → provider | Expected observation |
| --- | --- | --- |
| NICT R5 runtime | Original → original | Capture working operations and stored data before the upgrade on its supported JDK |
| CNCF 1.0.0 | Original → original | Load the unchanged release set, authenticate and repeat all three PoC smoke journeys |
| CNCF 1.0.0 | Scala 3.3 → 3.9 | Exercise an existing consumer against a compatible replacement service in the same Subsystem |
| CNCF 1.0.0 | Scala 3.9 → 3.3 | A new caller reads an unchanged provider through its declared contract |
| CNCF 1.0.0 | Scala 3.9 → 3.9 | Freshly generated caller and provider complete a write and readback |
| Unsupported runtime or ABI | Incompatible fixture | Reject the incompatible binding before dispatch and report the mismatched requirement |

Where production contracts lack a call direction, retain a small Scala 3.3
fixture built on the old toolchain and a matching 3.9 fixture. Keep the
original PoC runs as independent acceptance cases.

1. **JVM linkage.** Compare public classes, interfaces, constructors and
   method descriptors against the released JARs with a binary compatibility
   checker such as MiMa. Investigate removed members and changed descriptors.
   Run the previously compiled caller without recompiling or repackaging it.
   Exercise discovery, initialization and actual calls to expose late linkage errors.
2. **Scala and TASTy.** Compile a fresh 3.9 consumer against the old public
   types and again against their replacements. Include generated value types,
   inline methods and givens where exposed. Verify the selected compiler,
   dependency graph and generated code. Keep old 3.3 builds pinned separately.
3. **CAR contract.** Compare component, service and operation IDs, input
   and output shapes, optional fields, error handling, grants and lifecycle.
   Exercise both mixed directions with success and denial. Observe the
   selected provider and exclude accidental fallback to an old installation.
4. **Persistent state.** Open an R5 store copy. Read Information with and
   without research, compare IDs, revisions, links and access boundaries,
   then update through the new runtime and verify readback after restart.
   Rehearse rollback using the original runtime, CARs and matching backup.

For later 1.0.x releases, compare against both 1.0.0 and the previous
published patch. Keep the original 3.3 fixtures in the regression suite.
An incompatible change requires a compatibility fix or a separately planned
minor transition. A version increment alone cannot establish interoperability.
