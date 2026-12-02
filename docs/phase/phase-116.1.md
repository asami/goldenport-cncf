# Phase 116.1 — Bounded automatic retirement of local CAR expansions

status=closed
planned_at=2026-11-24
execution_started=true
closed_at=2026-12-02
owner=CNCF

Depends on [closed Phase 116](phase-116.md). Progress: [Phase 116.1 checklist](phase-116.1-checklist.md).

## Goal

After a new local CAR expansion is successfully published, automatically reclaim eligible previous **expanded copies** within bounded work. Reuse Phase 116 generation identities, atomic publication, references and cross-JVM leases. Preserve source CARs, active readers and previous usable state on publication failure. Phase 116 stays closed.

## Motivation

Mac mini inspection on 2026-11-24 found 29 different digests for SmWorkflow 0.1.1-SNAPSHOT, accounting for about 98 GB of expanded cache payload. Two sampled historical validation builds were superseded under a shared coordinate but still selected by separate archive-path keys. Age, a matching release label or a pending-retirement flag alone cannot establish that a generation is safe to retire. The measured size is not a reclaim guarantee. ScalaDoc packaging separation is independently owned by Cozy Phase 86 and CNCF Phase 112; this lifecycle fix must work on existing CARs too.

## Delivery groups

| Step | Work | Observable outcome |
| --- | --- | --- |
| P116.1-01 | Eligibility and alias lifecycle | Define how obsolete, explicitly owned validation aliases become eligible without merging path identities or dropping a legitimate current reference. Unclassified aliases remain protected. |
| P116.1-02 | Bounded automatic reclamation | After successful publication of a new local expansion, run bounded extraction-only retirement through the existing cache owner. Retry blocked work after release or on a later eligible publication; cheap hits do not run cache-wide scans. |
| P116.1-03 | Qualification and handoff | Reproduce same-coordinate replacement and the separate-validation-path accumulation, verify live-reader and failure cases, then qualify the installed route on isolated fixtures and report measured reclamation and retained reasons. |

## Boundaries

- Remove only managed expanded CAR payloads. Do not remove source archives, caller-owned files, validation records, source trees or installations. Do not invoke unfiltered collection as an extraction-only operation.
- Before deletion, hold existing exclusive protection and recheck current references and leases across JVMs. A failed new publication must not retire the usable previous generation. Failed or contended reclamation must be observable and retryable without invalidating a successfully published result.
- No cache-wide scan on normal hits, no hard quota or reservation layer, no change to SAR semantics, and no blanket sweep of legacy aliases. Existing live cache maintenance is an independently authorized operation.

## Shared-generation acceptance boundary

Qualification also covers a SAR parent and an independent ordinary local CAR
alias selecting the same digest: supersede the parent, then switch the alias
while a child lease remains live. Observe the cache-owned embedded source, the
leased extraction and the caller archive separately. C2.1 source reconciliation
and C2.2 extraction-only retirement retain their distinct authority and protected
rechecks; neither a shared digest nor an automatic marker alone permits deletion.
The exact expected transitions and retry conditions are in
[C2.1.1](../spec/car-sar-cache-management.md#c211-shared-embedded-and-local-car-generation).

## Completion

Close only on the checklist evidence. Plan registration does not start a Session, publish a runtime, or authorize deleting any cache on the Mac mini.

## P116.1-03 isolated launcher observation

The retained `launcher-qualification.json` (SHA-256 `785e759b43af55d3ce029975b298d070d6b0ac56c1b815bfd329ef6d7c6726a8`) records a disposable local fixture exercised through the installed `cncf` launcher (SHA-256 `4c7e14542c97f5a2a2436bcf59c4c1c262169cd6261628cbb82cc6855e957ec3`). Its selected runtime used CNCF `0.5.6-SNAPSHOT` SHA-256 `997826f6a1f4f398b189e238c83e4a2fac12b48934e0da8719c3e50c37045d1f`, Core `0.4.3-SNAPSHOT` SHA-256 `d8e34d7bad3dace544d6d8629efec8f8ca2844589711cf6a1709253a531aadb6`, and Model `0.2.2-SNAPSHOT` SHA-256 `2799899f9617db723a0947d28818ef9394376ff102224bc42dbdda7702be0014`. The CNCF producer revision was `bdbe50350d742d9eec61a88c2b5c3233dc39cd0c`; the subsequent change to `49df9b28` changed only the directive gitlink.

Initial selection, independent alternate, replacement and reconstruction from the retained source each exited 0. A corrupt replacement exited 1, and the sum of the old extraction directory's file sizes remained 21,123 bytes. That observation did not verify its contents, selection pointer or reuse immediately after the failure. After successful replacement the automatic retirement report records 20,944 payload bytes `Reclaimed`, reason `superseded or explicitly relinquished local CAR expansion`; the removed extraction directory measured 21,123 bytes including cache metadata. The immutable source archive remained at 21,440 bytes, and reconstruction from it produced a 21,123-byte extraction directory. The independent alternate directory, 45,705 bytes including metadata, remained present. After reconstruction the old generation's separate automatic report records 20,944 payload bytes `Retained`, reason `independently current selection`; that report is not the measurement of the independent alternate. The local fixture path did not use a network resolver. Native execution and termination are retained in `launcher-native-evidence.json` (SHA-256 `b19eb7144a732dfeeb64fbad7c93a1456ca7681eb04020a972ee41e8d25ecb94`), alongside run logs and the retirement reports.

The existing `ManagedCarCacheSpec` specifies same-path replacement, offline reconstruction, independent and unknown aliases, cross-JVM readers and publication/deletion failures; `ManagedCacheRecoverySpec` specifies bounded continuation across multiple owned validation paths. These specifications and the launcher observation do not themselves establish the Step's pending native checks, independent review or Phase closure.

### Qualification of the reviewed Step 2 runtime

A later isolated launcher qualification used the installed launcher (SHA-256 `4c7e14542c97f5a2a2436bcf59c4c1c262169cd6261628cbb82cc6855e957ec3`) with a task-local runtime bundle containing the CNCF JAR built from commit `b23b1c6f9bfc0b5d8be82c31ae43ab006b108e38`, tree `44cfafdcc7ee95510449d4e48c5e4d4bf400d7b1`, SHA-256 `6d29a673fde35bd2618f9d69d937aa394b69a01c5b1f21f191bf75fdee2acdb6`. The selected Core and Model JARs had SHA-256 `d8e34d7bad3dace544d6d8629efec8f8ca2844589711cf6a1709253a531aadb6` and `2799899f9617db723a0947d28818ef9394376ff102224bc42dbdda7702be0014`, respectively.

The initial, alternate, replacement and retained-source rebuild runs exited 0. Corrupt publication exited 1. This fixture recorded both the old bytes and selection unchanged after failure. Its report recorded 20,944 payload bytes reclaimed, with 21,123 bytes including metadata removed; the independently selected alternate retained 45,705 bytes. The retained source was 21,440 bytes and the local reconstruction was 21,123 bytes. The reconstructed file digests matched. After reconstruction the original payload was reported retained as an independently current selection. The fixture and its full observations are retained in `61-step3-launcher/launcher-qualification.json` (SHA-256 `ccf0ad3d0a8b05c571e650b6f299404b6971a6ac23bd6bfdce2f5500e8a3d684`). Native execution evidence is `61-step3-launcher/launcher-native-evidence.json` (SHA-256 `069a57105754d585b175d1d8e7e0967c2823647afcef3cbb74f198b047ac4d2c`). These paths are relative to the retained `phase-116.1-new-20261202-01a2355c` task directory.

Step 2's retained re-review work records the 172-test, four-suite validation and the E10 shared-generation qualification, including the independently reviewed repair for uncertain provenance and deletion retry.

## Final acceptance on 2026-12-02

The public sm-workflow Session `phase-116.1-new-20261202-01a2355c` completed after independent integrated review. The local release commit is `73478dfa09c0cf0c3ed1f9842b66723de08b4b78`, with reviewed tree `2474b48bf96daa53464201e8eeb95afd024c36fe`. The [checklist](phase-116.1-checklist.md) records the accepted steps, validation, and the host's FixCheck deferral. Repository synchronization was deferred.
