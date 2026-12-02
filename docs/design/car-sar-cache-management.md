# CAR/SAR Cache Lifecycle

Status: accepted design; CC-01 through CC-07 accepted and committed; Phase 116 CLOSED on 2026-10-23.

The [specification](../spec/car-sar-cache-management.md) owns observable behavior.
This design separates repository selection, cache storage and runtime lifetime.

The 2026-10-22 simplification revises the remaining CC-04 target. Earlier CC-01
contract acceptance and CC-02/03 results remain recorded, but do not preserve
the withdrawn reservation design as a requirement. The revised CC-04 target has
now passed its native check and independent review and was committed as
`a8676706c1062a5e09da6c87ae4371747cd8bba8`. The later CC-05 through CC-07,
full-repository validation, integrated review and native Phase completion are
accepted; see [Phase 116 acceptance](../phase/phase-116.md#final-phase-acceptance--2026-10-23).

## Ownership and integration

ComponentRepository keeps artifact selection and existing admission boundaries.
A managed archive cache provides a protected immutable source generation and a
managed extraction cache provides a typed lease over its completed tree.
CarExtractor/SarExtractor supply existing extraction/structure validation logic.
They no longer allocate a fresh retained WorkArea for every reusable archive.
WorkArea retains ordinary mutable execution and unrelated temporary-file ownership.

Integrate leases with the existing SystemNode/runtime resource owner. Preserve
the current shutdown ordering: dependent subsystem/ClassLoaders close before
their backing resources. Cache release follows that ordering: ordinary reusable
entries remain cached, while release of a superseded SNAPSHOT schedules a bounded
collection attempt after usage protection is released. No second shutdown
hook or separate runtime owner registry is needed.

The existing ComponentResourceLifecycleStore models resource lifecycle/owners;
it is not a cross-process cache lock. Reuse its semantic boundary where useful,
without presenting an in-memory owner set as persistent filesystem protection.

## Acquire, publish, use, release

1. Resolve the artifact normally and acquire its stable source generation.
2. Derive the extraction key. Acquire shared entry protection and inspect the
   completed publication. On a hit, retain protection and return a lease.
3. On a miss, release shared protection and acquire exclusive build protection;
   recheck because another builder may already have completed the entry.
4. Otherwise extract into owned dated staging and atomically publish the complete
   tree and its generation metadata as one entry. Failed staging is never exposed.
5. Transition to shared usage by releasing exclusive and reacquiring shared
   protection, then recheck existence/generation before exposing the path. A
   collector can win that gap; retry resolution, never return a deleted path.
6. Release the source lease when extraction no longer depends on its backing
   storage. Retain all SAR parent or child leases needed by the returned resources.
7. Runtime close shuts down consumers and releases leases idempotently. The entry
   remains reusable until the collector can obtain exclusive protection.

Lock acquisition order follows source/parent before extracted child. The collector
locks one candidate at a time and never waits for a parent while holding a child.
Avoid lock upgrades and nested waits that deadlock a builder and collector.

## SNAPSHOT replacement and retirement

Represent a SNAPSHOT coordinate's current selection separately from immutable
generation storage. Keep the current pointer and retirement metadata consistent
at the switch boundary; recovery must be able to derive pending retirement from
committed selection state if interrupted. A failed switch preserves the old
selection and leaves only an unselected prepared candidate for normal recovery.

Use a stable coordinate update lock for short selection/switch transactions and
stable generation locks for actual source/tree usage. The acquisition transaction
selects and pins the generation before releasing the update lock. Prepare new
bytes/expansion outside it; recheck the observed selection before switching so a
concurrent refresh cannot commit stale work blindly. On contention, release and
retry; do not hold a coordinate lock while downloading, extracting or waiting for
a generation build. Readers already holding old leases keep using the old tree.

At switch, mark the old selection retired and attempt nonblocking collection.
After each retired payload's last release, attempt collection again. Failed or
interrupted collection remains pending for the next bounded managed operation;
there is no idle grace period or permanent SNAPSHOT history. Retain current
originals for offline reconstruction; obsolete source/tree payloads have separate
use counts and may disappear independently. A generation still current elsewhere
is not eligible. Reference tracking and collection must be synchronized with all
coordinate switches that can select that generation; CC-01 freezes the internal
protocol, including deterministic ordering if multiple coordinate locks are needed.

The collector checks current references under the same coordination, takes
exclusive generation protection nonblockingly and rechecks before deletion.
Never acquire coordinate locks while holding an exclusive generation lock.
The JVM registry applies to both lock roles; lock files are outside deleted
payloads and are retained. Reusing identical content reuses its generation and
does not create an extra retained version or duplicate expansion.

## JVM and filesystem coordination

Use one process-owned lock channel per stable cache entry with a JVM-local
reference count and synchronized acquisition/release. Do not take overlapping
FileLocks for every runtime in the same JVM. Cross-JVM shared usage and exclusive
collection are coordinated through the stable lock file, not through PIDs.
Keep the lock registry outside payload directories; ordinary eviction does not
delete registry files. Empty lock-file reclamation is outside the first delivery.

The initial supported scope is local filesystems with required locking and atomic
publication behavior. Detect unsupported locking behavior and return a clear
unsupported result rather than silently losing protection or holding an exclusive
usage lock that prevents ordinary concurrent runtimes. Network filesystems and
distributed-host cache sharing are outside Phase 116.

This follows Java's [FileLock contract](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileLock.html):
locks are JVM-wide, overlap is restricted, shared support is platform-dependent,
and native locks should be treated as advisory. The channel registry must account
for platform behavior where closing another channel can release process locks.

## Collection and interruption

Last-use/size metadata selects candidates cheaply; exclusive lock acquisition and
state recheck decide whether deletion is safe. Last-use writes may be coalesced;
stale timestamps may affect priority but must not affect usage protection.
After partial deletion, mark/unpublish the entry while exclusive protection is
held so the next reader rebuilds instead of accepting damaged contents. Preserve
retryable failure details. Journal/evidence are not cache metadata or GC targets.

Process death releases native locks. The next managed operation can reclaim
abandoned staging or finish failed collection after acquiring its exclusive
protection. SIGKILL cannot run compensating code; correctness must not depend on
a shutdown hook. Recovery should inspect owned candidate state, not hash every
tree or scan every process on each access.

Original archives and expansions have independent collection targets and leases. Start with
unused expansion reclamation and current/reusable original retention; retire
unused superseded SNAPSHOT originals under C2.1. Report staged bytes within the
inspection scope. Ordinary writes determine disk-full failure; preserve the
original I/O cause and attempt owned staging cleanup without replacing that cause.
No strict quota reservation or free-space precheck is required. Expose scoped
disk usage and skipped-in-use counts through existing diagnostic conventions,
with no new AI approval loop.

## Delivery boundaries

The first connected route includes a CAR hit/miss, two concurrent consumers,
shutdown ordering and actual safe collection. SAR/nested backing lifetime and
policy-driven recovery follow. Internal source-generation storage, typed results,
operation/configuration names and bounded default limits are fixed in CC-01
against existing APIs before code is added; they are not new public coordinate
formats. No automatic migration of old temporary trees is implied.

Phase 112 remains owner of Documentation Subcomponent/ScalaDoc projection.
This cache phase neither requires its completion nor silently excludes ScalaDoc
from an archive. Reuse immutable generations first; optional selective extraction
requires its own declared extraction profile and resource-contract alignment.

## CC-01: concrete runtime integration contract

This section records the integration boundary selected at CC-01 and amended on
2026-10-22 to remove reservation and redundant hot-path work. That contract
acceptance did not establish implemented behavior. CC-02 and CC-03 have since
delivered and accepted the CAR route and SAR/SNAPSHOT generations. Recovery and
capacity retain their separate CC-04 validation and acceptance obligations.

### Existing ownership and authoritative checks

| Existing entry | Managed-cache connection |
| --- | --- |
| `ComponentRepository.StandardRepository.Specification(kind, baseUrl, cacheRoot)` | Its explicitly selected `cacheRoot` remains authoritative for standard repository bodies and their managed cache. |
| `ComponentCreate.configuration` | Resolve policy through the existing `ResolvedConfiguration`; for nonstandard/caller archives use the configured root or existing `defaultStandardRepositoryDir`. |
| `ComponentRepository._discover_component_from_car_c` | Acquire a stable source and completed CAR extraction, then call existing `_discover_component_from_car_common` with the leased `CarExtracted`. |
| `ComponentRepository._discover_component_from_sar_c` and `_discover_component_from_sar_extracted` | Acquire the SAR tree and thread that parent ownership through packed/directory child discovery. |
| `CarExtractor` / `SarExtractor` | Factor their current unzip and structure-resolution code into destination-supplied extraction; preserve ZIP path safety, structure checks and existing `CarRuntimeAdmission` at its established boundary. |
| `SystemNode.ownRuntimeResourceC(AutoCloseable)` | Register successful backing leases with the same runtime that owns the component; release a lease immediately if discovery or registration fails. |
| `Subsystem.shutdownOwned` | Keep the existing `subsystem.shutdownC()` then `systemNode.shutdownC()` ordering; dependent ClassLoaders close before backing leases. |

The real owner lives under `subsystem/SystemNode.scala`, not a new `system/`
package. Its existing registration API is sufficient; no second shutdown hook,
resource-owner registry or resolver is introduced. `workAreaSpaceC` and the
retained WorkArea extractor APIs retain their ordinary temporary-work meaning.

Static descriptor/default lookup and assembly-API JAR discovery are also source
readers. Their managed-body reads must use the same source protection before
source eviction is enabled; a short metadata read does not justify an unleased
managed path. A cache hit continues through the current identity, mode-policy,
canonical archive, resource and assembly admission boundaries. Cache code neither
reimplements those checks nor manufactures authority from a filesystem hit.

### Types and responsibilities to implement

The package is `org.goldenport.cncf.component.cache`. Public means package-facing
runtime API here, not a new externally owned Component or repository resolver.

| Type/API | Contract |
| --- | --- |
| `ArchiveKind` | Closed `Car` / `Sar` kind. |
| `SourceGeneration` | Kind plus SHA-256 of captured source bytes; cache identity only. |
| `ExtractionGeneration` | Source generation plus closed profile `car-v1` / `sar-v1`; changing extraction meaning requires a new profile. |
| `SourceLease` | `AutoCloseable` over one independently immutable, cache-owned source body; contains generation and source path. |
| `ExtractionLease[A]` | `AutoCloseable` over a published typed `CarExtracted` / `SarExtracted`; exposes its path only while held. |
| `ManagedArchiveCache.acquireSourceC` | Capture/resolve protected source bytes through the selected repository context; return `Consequence[SourceLease]`. |
| `ManagedArchiveCache.acquireCarC` / `acquireSarC` | Reuse destination-supplied extractor logic and return the typed extraction lease. |
| `ManagedCachePolicy.fromC` | Parse existing resolved configuration and optional explicit repository root; reject invalid values, not a difference from persisted old capacity settings. |
| `CacheInspection` / `CacheCollectionResult` | Typed scoped original/extraction/staging totals, candidate/reclaimed/in-use/failed entries, truncation and bounded per-entry reasons; no reserved-byte accounting. |
| `CacheFailure` | Existing structured I/O/publication/deletion and supported-filesystem/source/contention failures, preserving original causes and cleanup failures. Remove reservation-only capacity/policy-conflict outcomes; do not invent a parallel failure taxonomy. |

Acquisition and inspection do not return a bare reusable path. Failed acquisition
closes its partial leases in reverse order. Close is idempotent. Ordinary
reusable generations remain after close; retired-generation release attempts
bounded collection only after native shared protection has been released.

### Source placement and publication metadata

Keep existing `car/` and `sar/` coordinate paths and repository lookup. Add:

```text
sources/car/<digest>/archive.car
sources/sar/<digest>/archive.sar
extracted/car/<digest>/car-v1/          complete entry: tree/ and entry.json
extracted/sar/<digest>/sar-v1/          complete entry: tree/ and entry.json
metadata/coordinates/<coordinate-key>/current.json
metadata/generations/<generation-key>/references/<coordinate-key>
metadata/generations/<generation-key>/retirement.json
staging/YYYY/MM/<uuid>/                unpublished payload and staging metadata
locks/coordinates/<coordinate-key>.lock
locks/generations/<generation-key>.lock
locks/staging/<uuid>.lock
```

The digest is a content identifier, never an approval or authenticity token.
Generation keys include kind and, for extraction, profile. A coordinate key is
derived from the existing resolved repository/coordinate identity; an explicitly
supplied external source uses its normalized source URI as its alias identity.
These internal keys do not change CAR/SAR public coordinates.

`entry.json` has schema `cncf.managed-cache-entry.v1`, kind, source digest,
profile, actual byte count and completion/last-use metadata. It and `tree/` are
built in one uniquely owned staging directory, flushed, and atomically moved
as a complete entry. A directory without valid completion metadata is not a hit.
The source generation is independently published before extraction reads it.

`current.json` has schema `cncf.managed-cache-selection.v1`, a unique revision,
source generation and extraction profile. The pointer is authoritative for a
managed coordinate. Existing coordinate archive files remain repository inputs,
not mutable backing files handed to long-lived consumers. Capture them into
independent immutable source files when ingesting changed/unmanaged input. Reuse
an already protected immutable source directly. Account for both a retained
coordinate body and its independent captured copy; never hide duplicate bytes
through a hard link to a caller-writable file. Caller archives are inputs only.

Repository downloads still use the existing fetcher. It writes protected staging
and replaces a coordinate body atomically through the coordinate update protocol;
it does not overwrite a leased generation. Managed source readers participate
in that protocol; external replacement is captured through an open handle and
validated before publication. A detected changing/invalid capture is retried
within the bounded acquisition policy or returns `SourceChanged`; it is never
treated as a trusted prior immutable generation.

### Short transactions and complete reference checks

Maintain one JVM registry per normalized stable lock filename, sharing its open
channel and native lock among local holders. Source/parent acquisition precedes
child acquisition. Never upgrade overlapping native locks. Registry entries with
active locks are not replaced, and ordinary collection never deletes lock files.

Selection performs: coordinate update lock, nonblocking shared generation pin,
then release the coordinate lock before returning the lease. Miss preparation,
hashing, download, extraction and waiting run outside the coordinate lock.
Hold prepared source/tree shared pins across the final switch. Under the update
lock compare the actual pointer revision observed before preparation; a different
revision requires reselection/retry, even if content has changed away and back.
Identical current bytes/profile reuse the current generation without retirement.

Reference registration follows coordinate-before-generation ordering: pin each
prepared generation, atomically publish its coordinate reference, then atomically
replace `current.json`. Keep the old reference as a conservative retirement
candidate until reconciled. A crash before pointer replacement leaves only an
unselected candidate; a crash after replacement leaves enough old/new reference
information to derive pending retirement. Recovery checks the pointer under its
coordinate lock and never interprets a reference file alone as a live selection.

Within the protected target metadata, an already satisfied reference or identical
current selection is a no-op: do not rewrite/force identical JSON, create a new
retirement record for an unchanged acquisition, or hash a payload solely to set
a publication-presence field. Actual publication transitions and necessary repair
of missing target metadata still retain their atomicity and protection.

A collector first reads a candidate's reference set without a generation lock,
then tries its coordinate locks in deterministic key order, followed by exclusive
generation protection. Reread the reference set and pointers under those locks.
If a previously unknown coordinate appears, release all locks and retry within
the bound. A switch cannot add a new reference while the collector holds native
generation exclusion because reference publication requires a shared pin first.
For retirement, delete only if the now-complete protected pointer check finds no
current reference and the payload's own use is zero. Never wait for or acquire a
coordinate lock while holding generation exclusion. Different generations and
unrelated coordinates require no common lock or whole-cache transaction.

Current reusable entries may be evicted by policy only after exclusive
protection and pointer revalidation; retain their source for offline rebuild.
For a retired source/tree, check its own references and usage independently,
without an idle grace period. Mark/unpublish an entry before partial deletion;
failure remains a non-hit pending candidate. A generation still current for
another coordinate survives retirement of the first.

### Collection targets, bounded exploration and ordinary I/O

These keys resolve through `ComponentCreate.configuration`; an explicit
`StandardRepository.cacheRoot` takes precedence for that repository. These are
collection settings, not a shared allocation contract. Do not persist a policy
equality gate. Valid target changes do not require deleting healthy cache data.

| Key | Default |
| --- | --- |
| `cncf.component.cache.root` | Existing `defaultStandardRepositoryDir()` |
| `cncf.component.cache.extracted.max-bytes` | 8 GiB (8,589,934,592 bytes), soft reclamation target |
| `cncf.component.cache.source.max-bytes` | 16 GiB (17,179,869,184 bytes), soft target including managed coordinate bodies; retention/use protection takes precedence |
| `cncf.component.cache.extracted.idle-millis` | 86,400,000 (24 hours) |
| `cncf.component.cache.source.evict-reusable` | `false`; current originals remain available offline |
| `cncf.component.cache.collection.max-entries` | At most 128 candidate discoveries/evaluations per explicit invocation; targeted automatic checkpoint at most 32; no full inventory first |
| `cncf.component.cache.collection.max-bytes` | 268,435,456 (256 MiB) per invocation, unless a single already-selected entry is larger; report the actual overshoot |
| `cncf.component.cache.acquisition.max-attempts` | 64, then structured contention failure; no unbounded spin |
| `cncf.component.cache.acquisition.max-wait-millis` | 120,000 total; bounded per-entry waits happen outside coordinate locks |

Collection targets are positive integral byte counts; idle duration may be zero.
Reject overflow and invalid values. The former staging/entry capacity limits and
reservation quantum are withdrawn from this cache contract; existing authoritative
archive-safety limits remain at their own boundary, without duplication here.
On lock contention, wait on the entry's ordinary local/native coordination
outside the coordinate critical section, then reselect; do not consume retries
in a tight loop. The attempt and elapsed-wait bounds both apply and produce
`ContentionExceeded`, without weakening another holder's lease.

Capture/extraction writes ordinary streams. No reservation slots, manifests,
handles, capacity-only locks, per-chunk filesystem checks or hit-time capacity
adoption are permitted. A write/rename error, including disk full, returns the
original structured failure; attempt cleanup and attach any cleanup failure
without masking it. Retain incomplete owned staging for later protected recovery
when cleanup cannot finish. Never invalidate the previous current generation or
publish partial output. A completed atomic rename is not undone merely because
later bookkeeping/cleanup failed; retain its observed outcome for recovery.

A protected immutable-generation hit uses its proven source identity, completion
metadata and established admission route. Do not recopy/rehash its body, recount
its tree or walk the cache. Mutable external input still needs stable ingestion;
do not replace content identity with a pathname/mtime guess. Compute its digest
while ingesting once and reuse it. Any data-dependent structure resolution remains
at the existing authoritative boundary rather than a second cache validator.

Bound candidate discovery before building a Vector or sorting. Use incremental
iteration/continuation within the collection operation, or directly known retired
targets, not a whole-cache scan followed by `take(N)`. No full inventory is required
by ordinary hits. Defer excess exploration and report truncation; do not introduce
a durable global quota/index protocol to achieve this. Stored completion sizes
support cheap selection. If partial deletion makes a size uncertain, report that
uncertainty or recount the selected target during explicit diagnosis/recovery.
Soft targets do not guarantee free disk space or bound other processes' use.

The logical diagnostic operations are `inspect`, `collect(dryRun = true)` and
`collect(dryRun = false)` on the same cache owner. Projection through existing
CNCF operational/diagnostic conventions belongs to CC-04. Dry-run obtains the
same protection and rechecks but changes no payload or pointer.
Targeted checkpoints run bounded collection for known recovery/retirement;
there is no AI polling task. Stable locks, journal/evidence, caller directories
and old unleased flat temporary trees are always outside collection selection.

### Supported filesystem boundary

The initial target is a same-host local filesystem providing native cross-JVM
shared/exclusive file locks and same-filesystem atomic rename. Verify actual
shared lock grants (`FileLock.isShared`) and atomic publication at use; a provider
that returns an exclusive usage lock or cannot atomically publish returns
`UnsupportedFilesystem`. Do not silently serialize normal holders or copy a
partly visible tree as a fallback. Cross-JVM fixtures qualify the actual local
provider; they do not certify all network/distributed filesystems. Process death
must release native usage protection without a callback. Caller-owned originals,
noncooperating writers/deleters and manual `rm -rf` remain outside advisory-lock
protection. Unsupported or unverified providers receive an explicit diagnostic.

## Operational handoff after CC-04 acceptance

The existing cache owner supplies `inspectC()` and
`collectC(dryRun = true | false)`. The revised `CacheInspection` separates scoped
source, extracted and staged byte observations; bounded entry details report
usage/retention/failure reasons, size uncertainty and truncation explicitly.
When exploration is truncated, totals describe the returned projection, not an
exact whole-cache total. No reservation totals or mandatory global inventory remain.
Per-entry `bytesKnown` distinguishes measured/stored sizes from unavailable sizes
for live staging or incomplete entries; an unknown size is not an assertion of
zero bytes. `CacheInspection.bytesKnown` describes only its returned scope.
`CacheCollectionResult` reports considered, reclaimed, in-use and failed counts,
actual reclaimed bytes and any permitted single-entry byte-limit overshoot.
These APIs do not add a resolver, permission authority or runtime resource owner.

Staging ownership belongs to the actual build/publication lifetime and is separate
from the withdrawn capacity accounting. Recover abandoned output only after
acquiring its ownership protection. Collection keeps stable usage/update/staging
lock files outside selected payloads.
Dry-run evaluates the same eligibility/protection without changing payloads,
current pointers. An operator must still select the intended
root and configuration through the existing cache construction boundary.

For an operation on the already selected cache owner, use `inspectC()` to read
the bounded projection, `collectC(dryRun = true)` to preview eligibility and
`collectC()` to apply collection. Handle each returned `Consequence` and inspect
failed/in-use entries, `bytesKnown`, `visitedPaths` and `truncated` before drawing
capacity conclusions. Reuse and finally close that owner so its retained bounded
inventory cursor is released. Repeated explicitly requested collection can
continue deferred discovery; no background AI polling or shell deletion is needed.
The source/extracted targets and idle duration above guide collection only.
Keep source eviction disabled when offline reconstruction is required. A target
change does not reserve disk space or reject healthy cache reuse.

Native CC-04 receipt `ordered-validation:477` passed all sixteen revised recovery
examples, and affected independent review resolved its remaining issue-13.
The earlier 117-example development result remains supporting scoped evidence.
CC-04 was accepted and committed after a separately authorized public closure
recovery corrected the host's stale physical commit selection; the failed first
attempt remains recorded. Repository-wide validation still has unresolved
failures. Neither this operational handoff nor CC-04 closes the Phase.

Remove unreleased reservation-only APIs/configuration/tests without compatibility
aliases. Preserve historical receipts and reusable failure scenarios. Existing old
reservation files are not grounds to reject a healthy cache, but this revision
does not authorize deleting live old-process records/locks or sweeping the cache.
See the [CC-04 adoption handoff](../journal/2026/10/2026-10-22-phase116-cache-simplification-handoff.md).

## Phase 116.1 local CAR retirement design

The cache owner is the sole writer of an opt-in validation-alias claim and its
relinquishment. The trusted validation owner supplies an explicit run identity,
alias and expiry when selecting the archive, and later supplies an explicit
obsolete-run relinquishment. The owner must be authenticated by the existing
authorized calling boundary; data found in an archive or a caller-writable path
is not authority. Bind both records to the exact owner, run, alias, selection
revision, source generation and CAR extraction profile. Publish selection and
claim so that an interrupted or incomplete registration fails closed: no claim
means the pointer remains protective. Do not migrate or classify old path keys
from their spelling. Standard selections and unclassified paths remain protected.

Under the coordinate lock, compare the complete claim and relinquishment with
the current pointer and expiry before unpublishing that alias. Reusing a key or
switching its selection invalidates earlier evidence. Coordinate-to-generation
locking and complete reference rechecks remain those of Phase 116; an exclusive
extraction lock also excludes leases held by another JVM. Alias relinquishment
does not itself authorize source deletion. A distinct extraction-only selection
and deletion path is required; the existing general `_collect_retired` and
`collectC` paths can also select sources and must not be used unfiltered.

Persist targeted pending retirement and a bounded continuation sufficient to
resume after an owner closes or a process exits. Advance the continuation fairly
past blocked entries while keeping those entries retryable; a stream of blocked
entries must not starve later candidates. Enforce the specification's entry and
byte limits before unbounded materialization. Release-triggered retry is scoped
to the released generation, after the usage pin closes. Preserve separate
publication and reclamation outcomes, including durable failure/deferred reasons,
without reporting a failed cleanup as a failed committed selection. A later
checkpoint revalidates all authority and protection, not a saved eligibility bit.

Fixtures must cover interruption between claim, pointer, retirement and deletion,
as well as concurrent reference creation and cross-JVM lease release. They must
measure actual retained and reclaimed bytes, preserve the original CAR and prove
offline re-expansion. Installed-runtime qualification uses disposable fixtures;
the specification grants no authority to sweep a developer cache. The claim and
relinquishment entry points described here are a required contract, not a claim
that an existing caller already supplies them. If the authorized validation owner
cannot provide trustworthy lifecycle events, those aliases stay protected and
that integration must be reported as a dependency rather than inferred.

### Shared embedded and local CAR retirement provenance

For the same-digest SAR-child/local-alias overlap, retain the embedded-source
retirement provenance separately from the extraction-only automatic-CAR record.
After the parent and then the alias switch, the latter record cannot short-circuit
an independently pending C2.1 source reconciliation. Route that reconciliation
only through its existing source-specific protection and complete reference/use
recheck; do not invoke general source collection as a consequence of the C2.2
automatic checkpoint. Recheck the extraction independently under its native
exclusive generation protection, so a child lease continues to protect it.
Uncertain or conflicting state fails closed and remains retryable. The original
caller archive is never part of either deletion target.

The regression observes all three objects independently across the ordered
parent switch, alias switch and lease release described in C2.1.1, including
current-reference and contention/failure variants. Preserve the existing bounded
checkpoint, continuation and validation-alias claim rules; no cache-wide scan
or live sweep follows from this overlap.

### Targeted automatic retirement storage

Each local selection has a FIFO under `metadata/car-retirements/<selection>/`.
An atomic `state.json` contains monotonic head/tail positions; each directly
addressed node contains one CAR source digest. A checkpoint reads at most
`min(32, collectionMaxEntries)` candidate nodes and stops at the byte bound,
allowing the existing single selected-entry overshoot. It never lists the node
directory or loads a whole backlog. Retained, contended and failed candidates
are appended to the tail before head advancement. One interrupted append is
recoverable at the exact tail address. Missing or invalid state/node data stops
the checkpoint with an observable failure and preserves protected payloads.
Reopening the owner continues from durable positions; a protected prefix cannot
starve candidates further along the queue. The queue lock is per selection;
coordinate/generation protection during deletion remains nonblocking and follows
the existing deterministic order.

Before a local switch removes the old selection's protection, it durably queues
that old CAR expansion. The new extraction must actually have been published by
this acquisition; a completed hit never starts a checkpoint. Validation aliases
enqueue their exact source before relinquishment removes their pointer. Both
transitions leave the old pointer current if their prerequisite writes fail.
The ordinary successful local CAR route then checkpoints only its own FIFO.
The path never invokes the general source/extraction collector.

An extraction-specific generation record also enables a direct retry after that
generation's native shared lease closes. This retry reads no selection queues
and attempts at most one extraction, applying the same complete reference and
exclusive-lock recheck. A current source pointer or independently selected alias
still protects the tree. The automatic record alone does not authorize source
deletion or invoke the automatic source-release collector. An independently
pending C2.1 source reconciliation may proceed under its own source-specific
protection and complete reference/use recheck, even when this record exists;
explicit collection remains an independently selected operation. Invalid
automatic records fail closed. SAR and the existing general lifecycle retain
their own rules.

The validation claim is embedded in the atomic current pointer and binds its
source/profile. A later selection or new run produces a different revision,
invalidating an earlier relinquishment token. Incomplete or malformed claims
remain ordinary protective pointers. The producer boundary is CNCF-internal;
external validation owners require a separately authorized integration and
cannot establish trust by supplying an owner string through archive data.

The executable examples in `ManagedCarCacheSpec` cover ordinary publication,
independent/legacy aliases, claim replay, cross-JVM release and injected failure.
`ManagedCacheRecoverySpec` covers bounded FIFO continuation across reopened
owners, interrupted append, invalid linkage, byte-bound properties and real
multi-alias reclamation. Execution and installed-runtime qualification are
separate acceptance evidence; the source examples alone do not assert success.

## 2026-11-07 logical CAR selection and legacy handoff

A resolved CAR carries its repository identity and resolved component/release
coordinate from the existing resolver into managed selection. Standard remote
repositories use their selected base URL; local repository resolution uses the
selected base directory. Explicit file inputs keep URI identity. This changes no
content generation, lease or admission rules.
Flat repository discovery rejects multiple CAR files for the same canonical
component/release before acquiring components. The resolver does not infer a
newest archive from their names, timestamps or contents. Operators publish one
selected archive per coordinate or choose a distinct archive as an explicit file.

Legacy aliases are not merged by descriptor or filename. The existing owner can
inspect one known old input, compare its key and source generation, and dry-run
or apply explicit retirement under coordinate then nonblocking source/tree
exclusion. Pointer mismatch and active use refuse the operation. Retirement
leaves actual reclamation to bounded collection and its complete reference checks.
It never removes stable lock files or the original caller input.

The standalone launcher invocation `cncf --runtime 0.5.6-SNAPSHOT
--no-default-components command cache ...` requires an explicit root and delegates
to that owner before application bootstrap. Only the exact runtime prefix
`--no-default-components command cache` uses this boundary; its tail is passed
unchanged to the strict operation parser. The direct runtime `cache ...` entry
retains the same boundary, while other invocations retain normal bootstrap and
admission. The existing owner supplies filesystem and cache-lock safety.
The public `CncfMain.main` selects these forms before its own bootstrap and
reports nonzero owner statuses through `CliFailed`, which the launcher observes.
Source implementation alone does not qualify an installed runtime: publication,
artifact selection, inspection and dry-run verification remain pending.
It defaults to dry-run for collection and retirement, requires an expected
key and generation for retirement, and reports refusal through its exit status.
Applied collection can continue at most 128 bounded batches in one owner lifetime;
no implicit scan or automatic legacy alias migration is introduced.
