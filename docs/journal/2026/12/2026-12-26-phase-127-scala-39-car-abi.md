# Scala 3.9 migration and the CAR compatibility baseline

Date: 2026-12-26

Decision for [Phase 127](../../../phase/phase-127.md) ·
[Acceptance checklist](../../../phase/phase-127-checklist.md)

## Release boundary

Wait for official NICT R5 publication. The reorganization currently targets
CNCF 0.5.9. Use the runtime and exact CARs retrieved from the final release
manifest as the historical control. The local tag
`nict-pre-reorg-cncf-0.5.6` identifies earlier source checkpoints. Keep it
for historical comparison. Record fixture data and execution output outside Git.

Scala 3.3 consumers cannot compile against newly published Scala 3.9
libraries. Keep the old dependency set available for unfinished projects.
Test the opposite direction with a 3.9 compiler and old binaries. Separate
that compilation test from running existing CARs on a newer runtime.
See [Scala 3.9 LTS](https://www.scala-lang.org/news/3.9/) and the
[Scala JDK compatibility table](https://docs.scala-lang.org/overviews/jdk-compatibility/overview.html).

## Producer order and version decisions

Use the following working versions when preparing the release. Confirm the
actual published versions at activation. Apply x.y.z → x.(y+1).0 once per
affected artifact, including 0.x releases. Keep existing coordinates immutable.

| Producer | Proposed transition | Decision |
| --- | --- | --- |
| goldenport-core | 0.4.3 → 0.5.0 | First Scala 3.9 library. Check public types and existing compiled callers. |
| simplemodeling-model | 0.2.2 → 0.3.0 | Build with the selected Core. Verify generated model consumers. |
| cncf-collaborator-api | 0.2.0 → 0.3.0 if affected | Inspect Java-facing signatures and generated use. Reuse 0.2.0 if unaffected. |
| goldenport-cncf | 0.5.9 → 0.6.0 | Resolve the new foundation and qualify the original release fixtures. |
| SimpleModeler and other Cozy dependencies | Next minor for each affected producer | Work upstream first where 3.9 output changes templates, types, metadata or APIs. |
| Cozy | 0.3.6 → 0.4.0 | Keep the compiler host on Scala 2.12. Update to its latest stable patch on the next edit. The 3.9 output change triggers the minor bump. |
| sbt-cozy | 0.1.19 → 0.2.0 if affected | Check plugin Scala compatibility, project defaults, generated sources, CAR packaging and ABI extraction. |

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

1. Stage Core and Model in dependency order. Resolve the CNCF candidate
   with the existing generator first. Record which generator actually ran.
2. If generation blocks compilation, isolate the smallest failing CML
   case and bring forward the required generator change. Build that host
   against its supported released dependencies. Keep generated files derived
   from their source templates.
3. Point a clean generated consumer at the staged runtime. Update project
   defaults, Scala-version-specific output paths, source generators, tests
   and packaging metadata. Verify the resolved Scala libraries and plugin
   classpaths. Reject a stray local snapshot or old compiler on the 3.9 path.
4. Rebuild CNCF with the selected generator. Qualify those final bytes.
   Promote producers in resolved dependency order and repeat clean consumer
   generation and loading from the release repository.

## CAR adoption

Record the component owner, last published version, Scala line, CNCF range,
current source status and next release action. Include Textus AI, sm-workflow,
Lake, Workbench, UserAccount, Scraper, SIE, Bok, NICT Hub and the three PoCs.

* Published and unchanged — use the original CAR. At its next modification
  regenerate and build for 3.9, update its actual runtime requirement and
  advance its minor. UserAccount 0.6.2 would become 0.7.0 if still current.
* In progress on the old line — finish the current work, freeze the source
  revision, publish the CAR with the existing toolchain and verify retrieval.
  Its next modification triggers migration and the minor bump. Retain the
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
| CNCF 0.6.x | Original → original | Load the unchanged release set, authenticate and repeat all three PoC smoke journeys |
| CNCF 0.6.x | Scala 3.3 → 3.9 | Exercise an existing consumer against a compatible replacement service in the same Subsystem |
| CNCF 0.6.x | Scala 3.9 → 3.3 | A new caller reads an unchanged provider through its declared contract |
| CNCF 0.6.x | Scala 3.9 → 3.9 | Freshly generated caller and provider complete a write and readback |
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

For later 0.6.x releases, compare against both 0.6.0 and the previous
published patch. Keep the original 3.3 fixtures in the regression suite.
An incompatible change requires a compatibility fix or a separately planned
minor transition. A version increment alone cannot establish interoperability.
