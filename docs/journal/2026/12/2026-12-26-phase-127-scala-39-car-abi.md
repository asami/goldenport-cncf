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

## P127-01 baseline evidence, 2026-12-26

The issued Step is bound to CNCF commit
`63a67e4f176ed97bb7857a1b26b243f109398a52`, tree
`62649e5093e298cde15363b7ad4ee4cefaae908f`. This is the planning
checkout, not a replacement for the released runtime. The evidence collected
so far is indexed under the CNCF task directory
`target/sm-workflow/tasks/phase-127-r5-baseline.tSEWqpd1/`. It is working
evidence, not a durable archive: retain the minimum decision evidence and
private replay material outside Git before removing that directory.

The retrieved catalog (`public-catalog.json`, SHA-256
`9e7174fdbb89bfa123cba013f0f6558899abe8a5720eb4d7045c6a08110567dd`)
identifies the four NICT components. `verified-artifacts.tsv` records URLs
and hashes for those CARs, Workbench 0.1.1 and CNCF 0.5.9 JAR/POM;
`published-hub-chain/lake-verification.tsv` records Lake 0.1.1. The CNCF
JAR SHA-256 is `6006e8e66c260c632ee9b299e5100a66379402eeada428eef03414ebd0d1fbad`.
The coordinator completion record is native message
`msg_0b8748bffea23079016b2f0b079ef887d0984d61d859ca8678` in
SimpleModeling development thread `01a0f928-bec2-7703-8782-43e85f553dd7`
(2026-12-26), as supplied by the Phase owner. It records official publication
and independent retrieval of all five CARs. The final five-CAR URL/hash list is
`~/backup/work.d/2026/12/26/nict-knowledgehub/car-release-011/public-car-sha256.tsv`
(SHA-256 `0e7e083c1e9c439702da3b911cfae378f6d2a03738a5391321f8e05e00252bd4`);
its five hashes agree with `verified-artifacts.tsv`. The coordinator validation
manifest is `validation.tsv`, SHA-256
`136de18e2eeaccc0b26055efabfd4c710495e0745ce06910f1b3a3465c79e1a4`.
The five-CAR publication gate has evidence; complete runtime/provider
crosswalk and durable retention of replay inputs still require verification.
Do not treat the earlier tag or local build as the release.

`published-hub-chain/java-21-test.log` records one successful released Hub,
Workbench and Lake chain case on Java 21 with the retrieved CNCF runtime.
This is one control case, not a complete authenticated three-PoC replay.
Earlier Java 17 and 25 runs and the subsequent isolated-JVM-home runs on
17, 21 and 25 reached a `datastore.duplicate` failure in that case; retain
those logs as failed isolation observations, not runtime compatibility findings.
A subsequent fixture used a nested project configuration, an explicit separate
SQLite database and JVM home for each JDK. The identical published CNCF 0.5.9,
verified CARs and existing precompiled test bytes then passed the same Hub
chain case on Java 17.0.21.1, 21.0.13.1 and 25.0.5.1 (one of one per run,
exit 0). See `published-hub-chain/isolated-project-jdk-{17,21,25}/` for
`test.log`, `exit-code.txt` and `classload.log`, and the shared
`classpath.json` and `lake-verification.tsv` for the selected inputs.
`hub-baseline-results.json` records each actual class origin, exit status and
fixture database check: SQLite integrity was `ok` and each isolated store had
one Information row. The precompiled fixture SHA-256 was
`06160b2c5cd0ba995f1923e237228564f05dae2c7702cb3ae8f3dcdfe38272b7`.
This synthetic authorization and record/revision readback is one baseline
case; the subsequent representative PoC and cross-JVM replay is recorded
below. Retain the fixture and backup outside Git for repeatable comparison.
The broader mixed-runtime compatibility and rollback matrix remains open.
`retained-replay-references.json` indexes prior test reports; those are
historical references, not new replay results. The synthetic private fixture
and matching backup need durable retention.

A later synthetic release probe is recorded in
`published-r5-restart-probe/verified-results.json`. Ten JVM invocations
confirmed the loaded CNCF 0.5.9 and six published CAR main JAR identities.
A Java 21 seed created scalar and research Information records; copies of
its SQLite backup reopened in separate Java 17, 21 and 25 JVMs with matching
payloads and revisions. Representative native cases covered Studio member
material inspection and outsider denial, Curator published research read and
outsider/unselected-ID denials, and Commons member bootstrap and outsider
denial (`referenceEdition=not-published`).

Six further passes used Scala 3.9.0 standard libraries on the three JDKs with
both Scala 3.3.8-compiled and Scala 3.9.0-compiled Java-17-target harnesses.
The latter is a recompiled consumer of the released Core, Model, CNCF and Hub
APIs using the legacy runtime and CARs. These synthetic service and cross-JVM
persistence checks, with the SQLite backup and six exact published CARs, form the verified representative P127-01
baseline. The runs covered the released runtime and synthetic fixtures.
The Phase 127 runtime build, mixed-generation CARs and full
editorial/reference journeys with real browser accounts remain separate.
Preserve the failed fixture attempts above independently. Fresh test stores or
isolated prior-state copies are valid fixtures; production data and full editorial
workflows are not prerequisites for this Step. The broader compatibility and
rollback matrix remains open.

The released CNCF 0.5.9 POM in `baseline.json` declares Scala 3.3.8,
Core 0.4.3, Model 0.2.2, Cats Core and Free 2.10.0 and Cats Effect 3.5.4.
These are historical declarations, not the frozen migration selection.
`observed-dependencies.tsv` and the adjacent sbt project and meta-build
update reports contain configuration-specific observed CNCF and plugin graph
data; consult the full caller graph for origins and evictions. The Scala 2
meta-build evidence must not be conflated with Scala 3 runtime or generated
output. `published-classfile-baseline.json` inventories classfile majors in
the retrieved CNCF and CAR main JARs; it is not a complete packaged runtime
classpath analysis.

`dependency-observations/release-baseline-inventory/index.json` indexes 37
SBT reports across 18 producers, with observed source and report provenance,
including Lake and Workbench's Project2026 release repositories. Most reports
are cached observations, not the original release invocations. The inventory
has 704 observed coordinates. Collaborator API's independent registered
baseline at release `73fd48c` ran Runtime and Test dependency trees and 27/27
Java tests successfully, with terminated exit 0; see
`collaborator-build-qualified/sbt-summary.json` and `sbt.log`. Its nine added
coordinates have observations in
`dependency-observations/release-baseline-inventory/additional-version-metadata.json`.
These observations are not approved version selections or evidence that cached
reports came from the historical release commands.

`dependency-observations/published-version-shortlist.json` records a dated
metadata query of 39 coordinates, with 38 observed. The official Collaborator
API metadata endpoint returned HTTP 403; this does not establish whether the
artifact is available. `dependency-observations/toolchain-maven-metadata/observations.json`
records candidate versions Scala 3.9.0, Scala 2.12.21, Cats Effect, kernel and
std 3.7.1, and sbt 2.1.4. These are observations, not qualified selections;
the version freeze remains open.

`dependency-observations/all-observed-maven-metadata/report.json` records
recognized numeric stable candidates for 676 of the 695 cached coordinates;
12 initial lookups were unavailable and seven had no recognized numeric
release. `dependency-observations/maven-metadata-supplement/report.json`
adds cross-published plugin metadata and vendor release observations; the
supplement also retains the separately retrieved public Collaborator API 0.2.0
POM. These observations do not resolve every publication, compatibility or
release-attribution question and do not close the freeze.

`dependency-observations/published-runtime-graphs/` retains seven Coursier
POM trees and exit-0 results for published CNCF 0.5.9, Core 0.4.3, Model
0.2.2, Collaborator API 0.2.0, Cozy 0.3.6, SimpleModeler 1.1.29 and
sbt-cozy 0.1.19 using the public SimpleModeling repository and Maven Central. The versioned Collaborator API POM resolved
despite its artifact-level metadata endpoint failing. These published graphs
do not establish per-checkout build, test or packaging attribution.

`dependency-observations/latest-direct-java17/result.json` records that all 20
inspected direct external runtime candidates have Java 17 active classfile
entries at major 61 or below, including Pekko 2.1.0 and HikariCP 7.1.0. This
is a bytecode-level observation only; it does not establish Java API usage or
transitive compatibility and does not freeze any version.

`component-adoption/register.json` records the 12 required components, public
CAR identities and digests, compiler evidence from embedded TASTy, CNCF ranges,
producer repositories, observed source state and next action. All 12 observed
published CARs identify Scala 3.3.8. Lake, Scraper and sm-workflow have commits
after their version commits, while KnowledgeHub has four dirty status rows;
their owners must classify old-line work before the next release or migration.
A located version commit is not, by itself, proof of published binary origin.

This is the known baseline inventory with dated candidate metadata and explicit
exceptions, not a universal compatibility assertion. The initial metadata
queries had 12 unavailable results and seven without a recognized numeric
stable label. The supplement resolves some cross-published plugin and vendor
coordinates; the declaring producer must resolve remaining repository access,
non-numeric vendor labels and prerelease-only observations during its
P127-02/03/04 selection. In particular, a metadata 403 does not prove an
artifact unavailable and the versioned Collaborator API POM resolves. Reconcile
actual class origins, evictions, packaged bytes and fresh resolved graphs at
each producer's freeze. No version is frozen here. P127-01 remains open for
the registered Compile check and independent review, and its retained evidence
must be preserved outside the task directory before cleanup.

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
