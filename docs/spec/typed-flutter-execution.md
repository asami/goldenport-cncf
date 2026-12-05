# Typed Flutter execution — Phase 117 contract

Status: C3 implementation; real SDK qualification remains C4. CNCF reports
execution facts; sm-workflow owns validation acceptance.

## Component intent

The component-facing DSL is:

```scala
flutter_analyze(target: FlutterAnalyzeTarget): ExecUowM[FlutterExecutionResult]
flutter_test(target: FlutterTestTarget): ExecUowM[FlutterExecutionResult]
flutter_build(target: FlutterBuildTarget): ExecUowM[FlutterExecutionResult]
flutter_analyze_attempt(target: FlutterAnalyzeTarget): ExecUowM[FlutterExecutionAttempt]
flutter_test_attempt(target: FlutterTestTarget): ExecUowM[FlutterExecutionAttempt]
flutter_build_attempt(target: FlutterBuildTarget): ExecUowM[FlutterExecutionAttempt]
```

Each target contains a `WorkspaceId` and a logical, host-admitted profile ID.
Analyze also selects a typed diagnostic policy. Test selects `All` or a nonempty,
bounded list of distinct normalized workspace-relative test file paths. Build
selects a typed `FlutterBuildTargetKind.Web` and `FlutterBuildMode.Release`.
Other targets and modes must be explicitly admitted and qualified before use.
No target supplies an executable, cwd, environment, arbitrary flags or shell
command. Invalid, escaping, duplicate or unauthorized selections are rejected
before dispatch. A selected test file is not a claim that any case ran.

These methods construct immutable Flutter-specific UoW intent. Construction
performs no external effect. Interpretation resolves the existing actual
component identity, workspace `Manage` permission and an independent process
capability for the operation. A trusted host profile binds the SDK executable,
environment, workspace and finite limits. Explicit host selection is
authoritative; no silent fallback, caller grant or SBT routing is permitted.
Resolve and validate the SDK and target before launch. A missing SDK or platform
is a prerequisite failure, not a failed Flutter test.

## Results and evidence

`FlutterExecutionAttempt` has `Observed(result)`, `AdmissionRejected(target,
operation, conclusion)` and `Uncertain(target, operation, conclusion)` cases,
matching the existing SBT attempt distinction. A rejected attempt has no process
receipt; uncertainty must not trigger blind replay. `FlutterExecutionResult`
retains the exact target, operation and `ProcessExecutionResult`, with optional
operation-specific observations. Preserve termination, complete bounded stdout
and stderr capture, artifacts, elapsed time and safe program identity. Nonzero
exit, not-started, timeout, cancellation, output/artifact limits and
unconfirmed termination remain distinguishable. An observation cannot turn an
incomplete process or truncated output into success.

The interpreter derives observation paths from the admitted workspace binding;
callers do not supply a decoding root. `Unverified` retains the original raw
result and output when collection, attribution, or stream correlation fails.

`FlutterAnalysisObservation` records diagnostics with severity, message,
workspace-relative location and available line, column, length and diagnostic
code, together with the selected diagnostic policy and parse completeness.
For the selected Flutter 3.47.5 SDK, ordinary `flutter analyze` uses an
invocation-specific `--write` legacy diagnostics report; the managed driver
selects its bounded, fresh report location, not the caller. Strictly decode the
report using the selected SDK's format and retain unavailable fields as absent.
Preserve complete raw process output and report bytes independently of decoded
observations. A missing, stale, malformed or incompletely collected report is
unverified, including when the process exits zero: report-write errors need not
cause a failing exit. A single complete SDK summary in captured output must
agree with the number of decoded report entries; report-write errors and
conflicting or missing summaries remain unverified. An empty report establishes no diagnostics only when its
fresh attribution and complete collection are verified. Do not substitute
suggestions-mode output for ordinary source diagnostics. Diagnostic policy is
not the Workflow acceptance decision.

`FlutterTestObservation` records requested selection, observed file/case
identities, passed/failed/skipped counts, failures and selection coverage, plus
whether the event stream is complete. Use the machine-readable test event
stream and correlate identifiers and terminal events; retain errors and late
events. Missing, duplicate, inconsistent, malformed or truncated evidence is
unverified. Preserve zero and all-skipped runs. Selection is verified only when
each explicitly requested file is attributable to observed execution; an `All`
request does not invent an undisclosed test inventory. Exit zero alone does not
establish selection, count or success. `successful` reports the runner's
consistent terminal result; it is independent of `selectionCovered`. Explicit
selection coverage requires exactly the requested set of observed case files,
and a foreign suite makes the stream unverified.

`FlutterBuildObservation` identifies the selected target and mode, and only
artifacts attributable to this invocation under the admitted workspace/output
boundary. Record their normalized relative names, size and content digest.
Pre-existing output, exit zero alone or an unchanged stale file cannot prove
creation. If fresh attribution or complete collection cannot be established,
report it unverified; a nonzero build retains raw capture without a complete
build observation. Never erase user output merely to manufacture evidence.
The C2/C3 implementation must provide and test an attributable collection
mechanism before reporting build evidence.

Every operation retains raw process evidence separately from interpreted facts.
No observation changes existing SBT operation, result, selection or lifecycle
semantics. A consumer can map these facts into a common validation result, but
cannot infer test cases or artifacts from the process exit code.

## Qualification selection

Select the installed `/opt/homebrew/bin/flutter`, resolving to
`/opt/homebrew/Caskroom/flutter/3.47.5/flutter/bin/flutter`; its cached version
metadata reports Flutter 3.47.5, Dart 3.13.4 and framework revision
`6a19cca56475dbfba1478ee68d7bd0c2ef891da1`. Select a small standalone real
Flutter application in the Phase 117 task's private `target` area, with a real
test and web application, and `web`/`release` as the first build target/mode.
The qualification owner must create and bind that workspace, retain its source
and dependencies, and run all three operations through the typed route. SDK
metadata and the cached web SDK are observations, not execution results.
Offline dependency availability, the actual project, runtime admission and all
three executions remain unverified. If any is unavailable, record the exact
missing prerequisite; do not use an existing customer project or infer success.

The real SDK qualification requires the runtime-owned typed `TestOnly` check
to select `org.goldenport.cncf.action.FlutterExecutionLiveSpec` explicitly.
The suite is excluded from ordinary discovery, so a normal FULL run does not
certify it. Bind `CNCF_PHASE117_FLUTTER_SDK` to the absolute Flutter SDK
executable and `CNCF_PHASE117_FLUTTER_FIXTURE` to the absolute path of the
prepared offline fixture in the check's environment. The fixture must have the
`pubspec.yaml`, cached package configuration, dependencies and web target
available before the check runs.

Retain the managed analyze, test and web release build receipts for that bound
workspace, including complete diagnostic evidence, observed test file and case
identities and counts, and the newly attributable build artifact paths and
digests. Record missing prerequisites or incomplete observations as such. A
direct SDK format preflight is not typed execution and does not certify this
qualification; execution and acceptance remain pending until the owning
runtime records and assesses the actual results.

## Required executable coverage

C2/C3 cover immutable intent and admission boundaries, each process termination,
valid, empty, missing, stale, malformed and incompletely collected analysis
reports, test successes/failures/skips, zero and
all-skipped runs, explicit selection mismatch, missing or late terminal events,
and build output freshness. C4 runs analyze, test and web release build on the
selected real SDK/project and records operation-specific evidence, then checks
existing SBT behavior and obtains independent review. Fixture evidence is not
real SDK qualification. No platform outside the recorded target is claimed.
