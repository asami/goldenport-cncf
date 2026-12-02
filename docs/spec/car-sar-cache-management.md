# CAR/SAR Cache Management

Status: accepted specification; CC-01 through CC-07 accepted and committed; Phase 116 CLOSED on 2026-10-23.

Revision 2026-10-22: capacity reservations are withdrawn. The revised C2/C5
contract was accepted in CC-04 commit `a8676706c1062a5e09da6c87ae4371747cd8bba8`
after native validation and independent review. Final repository-wide validation,
integrated review and native Phase completion are now accepted; see
[Phase 116 acceptance](../phase/phase-116.md#final-phase-acceptance--2026-10-23).
Earlier commits and validation evidence retain their actual scope.

## Scope and authority

CAR/SAR source archives and reusable extracted contents are managed caches.
Ordinary mutable execution files remain WorkArea resources. This specification
defines cache behavior, not a new repository resolver or admission authority.
The existing [Component/Subcomponent contract](component-subcomponent-architecture.md)
continues to own identity, resource authorization, mode policy and resolution.

## C1 Storage and ownership

The default cache root is `~/.cncf/cache`; an explicitly configured repository
cache root must be respected through the existing configuration boundary.
Do not hardcode a user's home directory or a `dev????` checkout path.

```text
~/.cncf/cache/
  car/                    original CAR repository cache (existing layout)
  sar/                    original SAR repository cache (existing layout)
  extracted/car/<key>/     completed immutable CAR expansion
  extracted/sar/<key>/     completed immutable SAR expansion
  staging/YYYY/MM/<id>/    incomplete download or extraction
  locks/                  stable per-entry coordination files
```

Keep existing archive coordinate paths and repository lookup semantics.
Internal generation metadata belongs to the managed cache; consumers receive
resolved resources and must not scan or construct paths under these directories.
Mutable source ingestion must supply a stable byte generation before expansion;
its internal storage mapping is finalized in CC-01 without changing public
repository coordinates. An active generation must never be overwritten in place.

`~/.cncf/local`, caller-supplied archives/directories, Git checkouts, journals
and evidence are not eviction targets. An external archive may be ingested as
a cache-owned generation, but its original file remains caller-owned.
Ordinary WorkArea files stay under `java.io.tmpdir/cncf/YYYY/MM/workarea-<id>/`.
Date folders aid inspection of unfinished work; age alone grants no deletion right.

## C2 Generation identity and publication

An extraction key identifies artifact kind, exact source-byte generation and
extraction format/profile version. Coordinates or filenames alone are insufficient:
two local SNAPSHOT archives at the same coordinate can contain different bytes.
Use a content digest computed during controlled source ingestion, reusing trusted
ingestion metadata for immutable sources. This digest identifies cache content;
it is not a workflow approval hash, an authenticity assertion or a requirement
to rehash every expanded directory on each access.

For a protected, cache-managed immutable generation, reuse its established
identity and completed payload without recopying or rehashing it. External or
changed mutable inputs still pass through controlled ingestion; a pathname or
timestamp alone must not establish content identity. A no-change acquisition
does not rewrite identical reference/retirement records or force them to disk.
Recovery uses actual publication state; do not compute a separate full-content
hash whose only consumer checks that a field exists.

Build in uniquely owned staging on the destination filesystem. Only a complete,
successfully extracted generation may be atomically published as reusable.
Partial/failed output is never a hit. Coordinate replacement and completed-entry
publication must be protected against readers; an unsupported atomic publication
mechanism yields an explicit failure rather than exposing a partial tree.
Concurrent requests for one generation converge on one published result; different
entries remain independent. Existing archive path-safety checks still apply.

### C2.1 SNAPSHOT current-generation switch

A managed SNAPSHOT coordinate selects one current immutable generation. Prepare
the replacement in staging, publish its complete generation, then atomically
switch the current selection; never overwrite an active generation's bytes.
Before the switch, acquisition selects the old generation; after the switch,
new acquisition selects the replacement. Existing leases continue to use their
original generation without a forced reload. Failed preparation/publication leaves
the previous current selection intact. Identical bytes and extraction profile
reuse the same generation rather than creating another history entry.

Superseded SNAPSHOT generations are not retained as version history. Attempt
collection at replacement; keep any backing payload still in use, then attempt
collection after its final lease release. If interrupted or deletion fails,
retain a retryable pending-collection record for the next managed collection.
Do not wait for the ordinary idle-retention period. Source archives and extracted
trees are independently protected and reclaimed when their own use ends. An
object still selected by another coordinate is not obsolete and must survive.
The original-retention default in C5 applies to current/reusable originals, not
to otherwise unused superseded SNAPSHOT originals. Caller-owned originals remain
outside collection under C1.

### C2.1.1 Shared embedded and local CAR generation

A SAR-embedded CAR and an independent ordinary local CAR alias can select the
same source digest and extraction generation. Their references and retirement
provenance remain distinct even though the bytes are shared. When the SAR is
superseded, the still-current local alias protects that generation. When that
alias subsequently switches, reconcile both pending lifecycles: the C2.1 route
may reclaim the cache-owned embedded source copy only after its own complete
reference and source-use checks under the existing protection; the C2.2 route
may reclaim only the extraction after its independent complete reference and
lease checks. An automatic-CAR marker must neither suppress the independently
authorized embedded-source reconciliation nor itself authorize source deletion.
The caller-owned alias archive is never a target. A live child lease protects the
extracted tree until release, including when the cache-owned source is eligible.
A current reference, uncertain provenance, changed pointer, lock contention or
failed check retains the affected object for a later protected retry.

A disposable regression must exercise the actual same-digest overlap in this
order: acquire the SAR child and an independent local alias, supersede the SAR,
then switch the alias while the child lease remains live. Check that the alias
protects the shared generation before its switch; after both references move,
check separately the eligible cache-owned embedded source, the still-leased
extraction, and the intact caller archive. Release the lease and verify eventual
extraction reclamation through the appropriate bounded retry. Include independent
current-reference and contention/failure cases so no pending marker alone grants
deletion. These checks do not authorize a live cache sweep.

### C2.2 Bounded local CAR expansion retirement (Phase 116.1)

This section specifies an extraction-only automatic path, distinct from C2.1's
general source lifecycle and explicit collection. Its trigger is a successful
local CAR acquisition that publishes a complete new extraction and commits the
new current selection. A completed hit, failed preparation, failed publication,
or failed selection switch is not a trigger. The old selection stays usable on
failure. A successful switch remains successful if subsequent reclamation fails.

A path-keyed validation selection is eligible to stop protecting its extraction
only with an explicit, trustworthy owner opt-in. The owner supplies the exact
alias key, expected selected source generation and extraction profile, a stable
owner and validation-run identity, and an expiry boundary chosen for that run.
The cache records that claim atomically with the selection through its managed
owner; a pathname, digest, release label, age, or retirement flag cannot create
the claim. At or after expiry the same owner must explicitly attest that the run
is obsolete and relinquish that exact selection. Expiry alone is not a release.
An absent, malformed, conflicting, or unverifiable claim or attestation protects
the alias. A changed pointer or owner invalidates the attempted relinquishment;
it must be reselected and explicitly authorized again. Reusing an alias for a
new run requires a new claim, and its current selection cannot be retired by an
old attestation. Registration and relinquishment do not remove the caller's
archive, validation records, source tree or installation. Existing unclassified
path keys are never implicitly enrolled; a standard coordinate or deliberately
selected alternate remains a current reference regardless of matching content.

After a successful trigger the cache may consider the replaced extraction and
explicitly relinquished validation aliases associated with that local selection.
Before removing a matching alias pointer it locks and rechecks the exact claim,
attestation, pointer revision and generation. Before removing a tree it obtains
coordinate locks in deterministic order, then nonblocking exclusive generation
protection, and rechecks the complete reference set and pointers. A new reference,
independently current alias, or a live lease in any cooperating JVM prevents
deletion. A retry never treats an old eligibility observation as authority.
No source body, coordinate archive, SAR payload or caller-owned path is a target,
even when general collection would deem it eligible.

Each automatic checkpoint discovers/evaluates at most 32 candidates and applies
the configured collection byte bound, with the existing single-selected-entry
overshoot rule. It does not first enumerate the whole cache. Deferred, contended
and failed candidates retain enough durable, boundedly discoverable state for a
later eligible publication or a release-triggered retry; repeated checkpoints
must advance past earlier batches rather than repeatedly restarting at the same
prefix. A release retry is targeted and occurs after releasing the shared lease.
Report considered, reclaimed, retained/in-use, failed and deferred outcomes,
known bytes and reasons, including truncation and overshoot. Partial deletion is
unpublished before deletion and remains a non-hit pending recovery. A reporting
or cleanup failure must not undo a completed publication or hide the failure;
it leaves observable retryable work. Automatic retirement never delegates to an
unfiltered collection operation that can delete sources.

Executable qualification must exercise distinct prior validation aliases and an
independently current alternate, an unclassified legacy alias, same-coordinate
replacement, cross-JVM lease contention and release, changed claims and pointers,
expiry without relinquishment, bounded continuation beyond one batch, publication
and deletion failures, source preservation and offline re-expansion. Fixtures must
show that a hit and a failed publication do not trigger unrelated discovery.

#### CNCF producer lifecycle boundary

The managed cache's trusted CNCF-internal lifecycle entry points are
`carSelectionKey`, `acquireValidationCarC` and `relinquishValidationCarC`.
`ValidationAliasClaim` fixes the authenticated owner, validation run, associated
local selection key, expiry and expected CAR source generation. Acquisition
returns the leased expansion and a `ValidationAliasSelection` fixing the exact
pointer revision. The cache stores the claim in the same atomic selection
record. Relinquishment compares that token, the current pointer, the supplied
authenticated owner and the current clock before recording the obsolete-run
attestation and removing the pointer. A caller must retain the token for that
run; reconstructing authority from an archive or alias spelling is unsupported.

These entry points are package-restricted to CNCF's trusted calling boundary.
Ordinary `ComponentRepository` discovery registers no validation claim. A
validation consumer still needs an authorized lifecycle integration that supplies
the owner/run/expiry at selection and explicitly relinquishes the exact token
when obsolete. Until that integration exists, its aliases remain independently
current. The producer does not automatically enroll existing validation paths.

`ManagedArchiveCache.lastCarRetirement` exposes that owner's latest automatic
checkpoint or generation-release result. Results distinguish retained current
references, native-lock contention, failed deletion and actual reclamation;
`bytesKnown`, `truncated` and `byteLimitOvershoot` retain their existing meanings.
The cache also records checkpoint results beside the local-selection FIFO and
targeted release results beside generation metadata. A report-write failure is
included in the owner result, while the durable FIFO/pending generation remains
available for retry. Read these reports through the same cache owner; metadata
filenames are internal storage, not a consumer selection or deletion API.
`carRetirementStatusC(selectionKey)` and
`carRetirementStatusC(extractionGeneration)` read the corresponding retained
checkpoint/release outcome after an owner is reopened, without inventory.

## C3 Usage protection

Returning an extracted path requires an acquired typed lease. The lease must
cover lazy class loading and resource access, not merely discovery or startup.
Runtime shutdown closes dependent ClassLoaders/resources before releasing leases.
The last release makes an entry eligible for collection. Current/reusable entries
follow the cache policy; superseded SNAPSHOT entries trigger collection under
C2.1 rather than historical retention. Exceptional startup releases acquired resources.

Protection applies across runtimes in one JVM and across JVM processes on the
same host. Usage holds shared protection; construction/publication and eviction
use entry-scoped exclusive coordination. An in-memory reference count alone is
not sufficient. Acquisition and eviction recheck state while protected: no path
may be exposed in an acquire/delete race. Missing entries are rebuilt under the
same protocol. There is no machine-wide lock or process-scan prerequisite.

Two lock roles are distinct:

| Lock | Scope and duration | Responsibility |
| --- | --- | --- |
| Update lock | One SNAPSHOT coordinate, short critical section | Serialize current-generation switch and selection-to-lease acquisition |
| Usage lock | One immutable source or extraction generation, actual use lifetime | Shared use; exclusive construction/publication or collection protects that payload |

Acquire the coordinate update lock to select the current generation and acquire
its usage protection before releasing the update lock. Never return an unleased
selected path. Download, extraction and long waits occur outside the update lock;
if generation protection cannot be acquired promptly, release and retry selection.
Publication rechecks current state under the update lock so competing refreshes
cannot blindly overwrite a newer selection with stale prepared work.
Collectors coordinate current-reference checks with switches, then obtain
exclusive generation protection nonblockingly and recheck eligibility before
deletion. Maintain coordinate-before-generation ordering; release paths must not
wait for an update lock while holding an exclusive generation lock.

Coordination files live outside evicted payloads and retain stable identities;
ordinary collection must not unlink/recreate an in-use lock file. OS release on
process termination enables later recovery. PID existence, timestamps and stale
owner metadata are not substitutes for acquiring the appropriate lock.
File locks are advisory: protection applies to cooperating CNCF operations and
does not promise to prevent manual `rm -rf`.

## C4 CAR/SAR composition

A source archive is protected while read, fingerprinted or expanded. Its lease
may be released after an independently backed extraction is published. Each live
runtime retains leases for every backing tree it still uses. A CAR used directly
inside an expanded SAR therefore retains that SAR generation. A packed CAR inside
a SAR can acquire its own expansion lease; keep the parent lease during reading.
Do not repeatedly extract the same packed CAR for each consumer. External
development directories remain caller-owned and are never collected as cache.

## C5 Collection and capacity

Provide a CNCF-managed inspection/collection operation with a dry-run projection.
Report source versus extracted bytes, last use, candidate/reclaimed/skipped entries
and failure reasons. Collection uses configured soft byte targets and last-use/idle
policy, preferring unused extracted results before removing reusable originals.
Keep current/reusable originals for offline re-extraction by default; ordinary
source eviction is a separate explicit policy. Superseded SNAPSHOT originals
instead follow C2.1 and are reclaimed after their own use ends. Report retained
source capacity separately rather than claiming
that an extraction budget bounds the entire cache.

Before removing a candidate, acquire exclusive protection without interrupting
holders and recheck eligibility. Skip entries in use; do not terminate users or
force-release leases. Deletion failure remains visible and retryable. Incomplete
staging is reclaimable only after its owner protection is acquired; neither its
date folder nor a missing PID is sufficient. Never sweep an entire month blindly.

Capacity targets guide reclamation; they are not strict shared quotas, disk-space
reservations or write-admission gates. Do not create reservation files, slot
claims, reservation handles, capacity locks or a persistent policy-equality gate.
Normal stream reads/writes and cache hits do not scan reservations, total cache
size or expanded trees. Changing a collection target must not make an existing
cache unusable merely because its old policy differs.

Use ordinary file I/O. Disk-full and other write/publication failures return
structured I/O failures preserving the cause; cleanup failure must not hide the
primary failure. Clean owned incomplete outputs where possible, otherwise retain
recoverable staging. Preserve existing current/active generations and publish
only complete results. Preflight free-space checks are not required and cannot
replace this behavior. No fallback to another unbounded temporary area is added.
Existing authoritative archive-safety checks remain at their established boundary;
do not invent cache-specific per-entry quotas as a replacement reservation system.

Explicit collection and targeted retirement/recovery perform bounded exploration
as well as bounded reclamation. An automatic checkpoint must not enumerate/sort
the entire cache before taking its first N candidates. A cache hit uses only
its target's necessary metadata and protection; it does not trigger global
inventory or recovery. Defer remaining exploration with explicit truncation.
Report scoped/measured totals as such, never as exact whole-cache totals. Prefer
stored completion size for selection; any necessary physical recount belongs to
the selected diagnostic/recovery operation, not every acquisition. No AI polling
or new quota ledger is required to manage collection.

## C6 Existing guarantees and adoption

A cache hit does not grant CAR runtime admission or resource authorization.
Reuse their existing authoritative checks at their established boundaries; do
not add duplicate permission gates, repeated full-content verification or a
parallel resolver. Cache ownership cannot widen a resolved resource's authority.

Old flat temporary extractions are not automatically adopted or deleted: older
runtimes do not participate in cache leases. Their cleanup remains a separate,
explicitly scoped operation preserving active/uncertain work. Existing WorkArea
cleanup and evidence remain valid for their original scope.

The main acceptance is two runtimes sharing one CAR expansion, continued lazy
access after one closes, rejection of collection while the other holds it, and
successful collection after its final release. Exercise the same behavior across
two JVMs, then SAR composition, interrupted staging and injected write failures.
Use local fixtures; Docker and external services are not required.

Design: [cache lifecycle](../design/car-sar-cache-management.md).
Delivery: [Phase 116](../phase/phase-116.md) and its checklist.

## CC-01 contract selection

The design's [concrete runtime integration contract](../design/car-sar-cache-management.md#cc-01-concrete-runtime-integration-contract)
fixes the existing API attachment points, typed source/extraction leases, internal
immutable source mapping, current/reference/retirement publication protocol,
nonblocking lock order, inspection/collection results, capacity keys/defaults
and supported filesystem outcomes. It preserves C1–C6 and the public repository
coordinate layout. The 2026-10-22 revision supersedes its former strict capacity
reservation/peak-space contract. Report retained coordinate bodies and staged
bytes within the diagnostic scope; do not promise a filesystem-wide hard bound.
Default reusable originals remain retained.

This contract was accepted for CC-02 onward through CC-01's ordinary compile,
independent review and Step commit. That acceptance establishes no implemented
shared cache, cross-JVM protection or Phase completion.

## Explicit legacy coordinate retirement (2026-11-07)

CAR repository resolution carries the selected repository identity and
resolved component/release coordinate into managed selection. An explicitly
supplied file retains its normalized URI identity. Existing path-keyed selections
are not automatically merged: their historical origin cannot be inferred safely.
When a flat repository contains multiple CAR files with the same canonical
component and release, discovery rejects the ambiguous coordinate before any
component acquisition or current selection change. Publish one selected archive
for that coordinate, or use an explicit file to select a distinct archive.

On the selected `ManagedArchiveCache` owner, `inspectLegacyCurrentC(path, kind)`
returns the old path-key and current source generation for one known input.
`retireLegacyCurrentC(key, expected, dryRun = true)` checks that exact selection
and attempts the same coordinate and source/extraction exclusion needed for safe
retirement. A false result means a mismatch or contention; retry only after
reinspection. The apply form (`dryRun = false`) records retirement and removes
the matched current pointer, without deleting payloads. Follow with bounded
`collectC` on the same owner; other current references and active leases remain
protected. Unknown paths, lock files and caller originals are never selected by
this operation. This operation does not scan or infer historical aliases.

The standalone launcher form is `cncf --runtime 0.5.6-SNAPSHOT --no-default-components
command cache ...`, with an explicit `--root`. The exact runtime argument prefix
`--no-default-components command cache` reaches the cache owner before application
bootstrap, and the owner validates its complete remaining argument tail. The direct
runtime form `cache ...` also reaches the owner before bootstrap. Other invocations
retain their normal framework option handling and application admission.
At the public `CncfMain.main` entry, a nonzero cache status is reported using
`CliFailed` with the same code. Installed launcher qualification remains pending:
publish the accepted runtime, verify the selected artifact, and exercise inspection
and dry-run before treating the installed command as operational.
`inspect` reports the bounded inspection, and `collect` defaults to dry-run;
`--apply` performs collection. `legacy-inspect --kind car|sar --archive PATH`
reports a known path-key and source generation; `legacy-retire --kind car|sar
--key KEY --generation DIGEST` defaults to dry-run and needs `--apply` to change
the selected pointer. Both forms accept an explicit `--dry-run`; it conflicts
with `--apply`. Refusal returns a failing status and requires reinspection.
Collection `--apply --batches N` (1–128) keeps one owner open and follows its
bounded continuation; a dry-run is one bounded projection and repeating it does
not advance the cursor. Inspect output, failures, in-use entries and truncation
before drawing conclusions. The CLI does not perform a global inventory.
