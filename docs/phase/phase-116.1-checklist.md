# Phase 116.1 checklist — Bounded automatic retirement of local CAR expansions

status=closed
execution_started=true
closed_at=2026-12-02

Owner: CNCF. Plan: [Phase 116.1](phase-116.1.md).

## P116.1-01 — Eligibility and alias lifecycle

- [x] Freeze the supported local publication trigger, eligibility rules, alias ownership and expiry/retirement criteria, and bounds/continuation in the owning cache specification.
- [x] Specify the same-digest SAR child and independent local alias overlap, including separate C2.1 embedded-source and C2.2 extraction authority and protected retry.
- [x] An owned, obsolete validation alias may stop protecting a superseded expansion; a deliberately selected alternate or unknown alias remains protected. Neither digest age, release name nor a pending flag alone authorizes retirement.

## P116.1-02 — Bounded automatic reclamation

- [x] A successful new CAR expansion reclaims eligible previous expansions on the ordinary local route without operator intervention, within the declared bounds; repeated publications make progress beyond the first batch. Completed hits perform no unrelated inventory.
- [x] Cross-JVM leases and independently current references protect old readers; recheck under existing exclusion. When protection ends, reclamation can be retried. Preserve the newest and all legitimately current payloads from this retirement path.
- [x] Failed publication preserves the previous usable selection. Cleanup failure or contention is reported and retryable without invalidating a successful publication.
- [x] Assert that source CARs, caller originals, repositories, validation records and installations remain untouched. Do not use general collection with source-deletion eligibility for this extraction-only path.

## P116.1-03 — Qualification and handoff

- [x] Fixture cases cover same-coordinate replacement, multiple historical validation paths plus a legitimate alternate path, protected readers, retry, and publication/deletion failure.
- [x] With a live child lease, supersede the SAR parent then switch the independent alias; verify separately the cache-owned source, leased tree, caller archive and eventual post-release retry, including current-reference and failure cases.
- [x] Qualify the exact installed runtime and local launcher against disposable fixtures; record reclaimed/retained/skipped bytes and reasons, and verify offline re-expansion from a retained source.
- [x] Record affected executable checks, integrated review and repository-required final validation before closure. No production or developer cache sweep is part of acceptance.

## Acceptance evidence

| Step | Commit | Evidence |
| --- | --- | --- |
| P116.1-01 | `008431e0` | The cache specification and design define alias eligibility and separate retirement authority. Compile, ADMISSION, 161 targeted tests, and independent re-review passed. |
| P116.1-02 | `b23b1c6f` | Compile, ADMISSION, 172 targeted tests in four suites, and independent re-review passed. The tests cover bounded continuation, lease protection, publication failure, and shared-generation provenance and retry. |
| P116.1-03 | `c61ae0a8` | Compile, ADMISSION, 172 targeted tests in four suites, and independent review passed. The [isolated launcher qualification](phase-116.1.md#qualification-of-the-reviewed-step-2-runtime) records reclamation and retention. No entry was skipped in the measured automatic retirement report. |

The initial whole-Phase test recorded three fixture failures. Session `phase-116.1-new-20261202-01a2355c` retained that result and admitted only those three test files for repair. The replacement candidate passed Compile, 27 tests in the three changed suites, and FULL with 7,196 successful tests across 810 completed suites and zero failures. The whole-Phase FixCheck was deferred under the host's `sm-workflow.fix-check=false` setting. The integrated review accepted the candidate and the local `Release 116.1` commit `73478dfa09c0cf0c3ed1f9842b66723de08b4b78` closed the Session. No developer cache sweep was performed.
