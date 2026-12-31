# Typed SBT Execution

## SBT executable location

The required `sbtExecutable` is either the reserved literal `sbt` or an explicit
absolute executable path. CNCF resolves `sbt` using the declaration environment
`PATH` when present, including an empty PATH, or the ordinary host PATH when absent.
It selects the first available regular executable in PATH order and binds its
canonical absolute path. An unavailable default is a configuration failure
indicating the environment lacks sbt. An explicit absolute path is authoritative
and must be an available executable; it never falls back to PATH. Other relative
paths and shell command strings are rejected. Resolution does not launch a process.


## SBT-JVM-01 — Runtime-owned maximum heap

Every typed Compile, Test, TestOnly and FixCheck admission resolves
`cncf.sbt.jvm.maximum-heap-mib` from the current UoW's ordinary configuration.
The absent default is 4096 MiB. An explicit value is an integral numeric MiB
count of at least 4096, representable as bytes in a Long. For example:

```json
{ "cncf.sbt.jvm.maximum-heap-mib": 8192 }
```

This is a maximum-heap baseline, not initial allocation, a memory reservation,
an execution grant or a promise that OOM cannot occur. Effective Xmx is the
largest of that baseline and explicit heap requirements from the admitted
workspace's `.jvmopts`, `.sbtopts`, selected shared sbtopts and the program's
explicit JAVA_OPTS/SBT_OPTS/JAVA_TOOL_OPTIONS/JDK_JAVA_OPTIONS. Xms requirements
are also considered so the selected maximum cannot be below an explicit initial
heap. Shared sbtopts follows SBT_ETC_FILE, XDG_CONFIG_HOME/HOME and /etc selection.
No ambient caller environment is imported. Plain numeric Xmx/Xms with optional
K/M/G units and sbtopts `--mem`/`-mem` MiB values are recognized; no shell code or
variable expansion is evaluated. Other JVM options remain the launcher's concern.

The runtime prefixes one `-J-Xmx<bytes>` argument and normalizes existing Xmx
tokens in the explicitly bound JVM option variables, because some SBT launchers
append those after command-line arguments. It retains every other option and
does not write config files, add per-check JAVA_OPTS, change the SBT executable,
or install a wrapper. Missing optional files mean no setting; actual read or
numeric resolution failures are configuration failures before dispatch.

The admitted command/selection, capability, workspace, effective limits and
empty request remain unchanged. Only runtime-derived JVM arguments/environment
are adjusted. Reading current config on each new admission allows a later
ordinary invocation to adopt a project change without replacing Session,
history, counters or prior results. Configuration change does not itself retry
an execution or turn prior failure into success. Generic ProcessExec and Git
do not consume this property. `SbtJvmParametersSpec` and the existing SBT DSL
specifications reserve these semantics.

## SBT test output policy

### TEST-OUTPUT-01 — Defaults and ordinary properties

Typed `Test` and `TestOnly` (including exact scenarios) use these independent
ordinary CNCF resolved properties, expressed in bytes:

| Property | Default |
| --- | ---: |
| `cncf.sbt.test.stdout.maximum-bytes` | 67108864 (64 MiB) |
| `cncf.sbt.test.stderr.maximum-bytes` | 8388608 (8 MiB) |

For example, a selected project host configuration may contain:

```json
{
  "cncf.sbt.test.stdout.maximum-bytes": 67108864,
  "cncf.sbt.test.stderr.maximum-bytes": 8388608
}
```

Only an absent property selects its default. Present values must be numeric,
positive, integral byte counts within the signed Long range. Text, null,
Booleans, fractional, zero, negative and overflowing values are structured
configuration errors before driver invocation, without reflecting supplied
values in diagnostics. Resolution uses the current UnitOfWork's ordinary
`ResolvedParameters`, including its existing inheritance/provenance rules;
there is no direct JVM-system-property or ambient-environment fallback.

### TEST-OUTPUT-02 — Explicit host ceilings and operation isolation

For each stream, the effective limit is the minimum of its selected property
(or default) and the already admitted host program's explicit stream ceiling.
A property cannot enlarge runtime grants or host authority. To permit the
defaults, a host's Test/TestOnly `sbtPrograms[].limits` must declare
`stdoutBytes >= 67108864` and `stderrBytes >= 8388608`; an intentionally smaller
explicit host ceiling remains authoritative. The strict host wire contract and
finite required process-limit fields do not change.

Only the two effective capture ceilings are narrowed. Test selection, arguments,
workspace, capabilities, environment, deadlines, other limits and fixed empty
request stay intact. Compile, FixCheck, Git and generic Process execution do not consume
these test properties, including malformed test-only properties. No automatic
retry or execution follows configuration changes.

### TEST-OUTPUT-03 — Complete bounded evidence

Given/When/Then and ordinary test output remain visible. Each stream remains
finite; its existing output-limit termination, truncation and captured-prefix
facts are retained when exceeded. A truncated/incomplete result never becomes
test success. Original failed or unknown Workflow attempts remain unchanged;
their existing public continuation and independent Human rules still apply.

Executable evidence: `SbtTestOutputParametersSpec` E1–E4 and
`SbtExecutionDslSpec` E-OUTPUT1–E-OUTPUT3 exercise defaults, independent inherited
properties, invalid numeric boundaries, host tightening, actual current-context
admission, pre-driver failure and Compile/FixCheck isolation. Existing local-driver output
limit and SBT outcome specifications retain the termination/capture contract.

Status: normative normal-command producer, host and typed consumer connection contract

## Component intent

Behavior exposes protected `sbt_compile(target)`, `sbt_test(target)`,
`sbt_test_only(target)` and `sbt_fix_check(target)`, each
returning `ExecUowM[SbtExecutionResult]`. `SbtTarget(workspaceId, scenario = None)`
contains a `WorkspaceId` and an optional public
`SbtScenarioSelection(suiteClassName, testName)`; `SbtOperation` contains only
`Compile`, `Test`, `TestOnly` and `FixCheck`. The corresponding protected
`sbt_compile_attempt(target)`, `sbt_test_attempt(target)`,
`sbt_test_only_attempt(target)` and `sbt_fix_check_attempt(target)` return
`ExecUowM[SbtExecutionAttempt]`. There is no
task expression, extra argv, main, executable, host cwd,
launcher, environment or capability selector in this component API.

The trailing default preserves ordinary `SbtTarget(workspaceId)` source calls.
Its historical case-class extractor arity changed from one to two, so extractor
consumers had to update. The narrow legacy JVM entry-point guarantee below does
not cover every precompiled SNAPSHOT product or extractor shape.
Scenario `validateC` reuses the host class grammar below and requires
an exact nonempty already-trimmed control-free test name of at most 512
characters. Double quote, backslash and semicolon are explicitly unsupported
literal rendering. There is no trimming, escaping or fuzzy fallback. Null
options, selections or fields fail structurally; Compile/Test/FixCheck reject every
scenario. TestOnly with `None` preserves existing class-only behavior.

These methods only construct immutable `UnitOfWorkOp.SbtExec(target, operation)`
intent. Attempt methods construct the corresponding immutable
`UnitOfWorkOp.SbtExecAttempt(target, operation)` through the existing attempt
wrapper. Construction performs no context lookup, service or permission check,
workspace resolution, request creation or launch. It can be recorded without
runtime services using typed stub outcomes. Each SbtExec is one External UoW
occurrence describing Build; it is not lowered into a second ProcessExec
occurrence or classified as local work.

`WorkspaceId.parseC` accepts lowercase logical IDs beginning with a letter,
followed by letters, digits or hyphens, up to 64 characters.
`WorkspaceRelativePath.parseC` accepts normalized nonempty relative paths;
absolute/drive paths, backslashes, empty/dot/dot-dot segments, NUL and control
characters are rejected. The relative resolution seam adds no File content
read/write, find or streaming operation.

## Shared workspace and independent grants

Internal `WorkspaceExecutionAdmission.createC(roots, grants)` constructs one
immutable logical-ID-to-`WorkspaceBinding` map and grants by actual
`ComponentId`. Duplicate IDs or component/workspace grants, unknown grant
targets and unavailable/non-directory roots are rejected. Raw `Path` values
remain runtime-internal and are omitted from diagnostics and CAR arguments.
`ScopeContext` inherits the optional service; `ExecutionContext` obtains that
same service through `cncfCore.scope`. New defaulted wiring is appended and
preserves earlier argument positions. There is no component grant installer
or separate SBT root registry. Later File/Git tools must share these bindings.

Actual `Component.Context` ancestry supplies identity. A generic Component
scope kind or owner display label cannot impersonate it. Compile/Test/TestOnly/FixCheck require
workspace `Manage` because builds may write to the checkout; `ReadOnly`
cannot authorize a build. A matching, independently installed actual component
process capability grant is also required. Workspace permission grants no
process, remote or HTTP authority.

Configured root symlinks are canonicalized at admission. Before use, the
configured path must still identify the same admitted canonical directory and
recorded directory identity where the filesystem supplies one. Relative
resolution rejects symbolic-link segments and traversal. This bounded
preflight does not claim race-proof filesystem containment.

## Runtime definition and admission

Internal `SbtProgramDefinition.createC` receives the admitted binding,
operation, capability, safe identity, normal `sbtExecutable`, finite
`ProcessExecutionLimits`, fixed environment and a final defaulted
`testClasses: Vector[String] = Vector.empty`. Compile, Test and FixCheck reject nonempty
classes. TestOnly requires 1..16 distinct exact fully qualified ASCII names,
each 1..256 characters, matching
`[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)+`. Distinct packages cannot
select the same simple class name. Whitespace, Unicode, controls, wildcards,
dollar, dash, semicolon, slash, empty and duplicate elements are rejected;
there is no trim, normalization or caller fallback. The total class surface
is bounded by 16*256 ASCII characters. The executable must resolve
from the reserved `sbt` literal or an absolute path to a real available executable
regular file. Other relative, missing, directory and non-executable locations fail
without reflecting host paths.
The runtime renders this fixed vector with one literal final command:

```text
<trusted normal sbt executable> --batch -Dsbt.server.autostart=false
     -Dsbt.supershell=false -Dsbt.color=false compile|test|fixCheck
```

The finite task and wire mapping is:

| Operation | Wire token | Final task argument |
| --- | --- | --- |
| Compile | `compile` | `compile` |
| Test | `test` | `test` |
| TestOnly | `test-only` | `testOnly <host-admitted classes>` |
| FixCheck | `fix-check` | `fixCheck` |

FixCheck selects exactly one fixed, runtime-owned `fixCheck` task argument with
the same four flags and admission rules. It accepts no class, scenario or
request override. The project's `fixCheck` task is responsible for invoking
Scalafix in check-only mode. CNCF executes this selected task; it cannot audit
arbitrary build-task internals or guarantee that arbitrary project code is
read-only. The consumer owns lint implementation, a nonempty syntactic rule
profile and separate durable check-result storage. No test-suite or test-count
evidence is synthesized from a check result.

### Optional resolved lint input

**LINT-INPUT-01.** An already admitted fixed FixCheck accepts either omitted
`SbtTarget.lintInput` or `Some(SbtLintInput(identity, revision, configJson))`.
Both forms work when the host declaration omits `"lintInput"` or retains the
compatible `"lintInput": true` field. Explicit `false`, other values and use of
the host field on another operation remain invalid. Omission runs the ordinary
fixed task. Malformed input or an explicit payload on another operation fails
admission before execution.

Identity and revision are 1–128 ASCII letters, digits, `_`, `.` or `-`.
`configJson` is an already resolved JSON object, at most 65,536 UTF-8 bytes,
with no duplicate keys. CNCF validates and transports that object. The
consumer resolves profiles and policy, including any `project.yaml` settings
that decide whether to supply input, and integrates the resolved input with
its build task. Workspace and component capability grants apply to both
forms. The complete rendered argument vector for explicit input must fit the
admitted argument count and byte limits.

For explicit input the process receives one additional argument
`-Dcncf.sbt.lint.input=<value>` immediately before `fixCheck`. The value is
unpadded URL-safe Base64 of a UTF-8 JSON object with `identity`, `revision`
and `config` fields, where `config` is the supplied JSON object. The
host-selected build must decode the property and use `config` for its check
when the property is present. An observed `SbtExecutionResult.lintInput`
records the input admitted for that attempt, or `None` for omission. It
provides transport evidence. The build owns evidence of rule execution and
the runtime retains its existing semantics for rejected and uncertain attempts.

To run against a Session candidate, the host configures the existing
`sessionCandidateWorkspaces` policy for the component, parent and alias. The
component needs Manage grants on the source, parent and alias, plus the
capability grant for a fixed FixCheck declared on that alias. The owning
runtime prepares the selection with `UnitOfWorkOp.SessionCandidatePrepare`
and retains its reference and effect state. After materialization, it uses
that retained selection and materialized Git evidence with
`SessionCandidateWorkspace.reacquireC`. In the returned scoped context,
`SbtTarget(alias)` and `SbtTarget(alias, lintInput = Some(input))` select the
same fixed FixCheck and candidate directory. The observation-only context
admits the host-granted Git Root and Head operations used to verify
materialization. [Session candidate workspace](session-candidate-workspace.md)

Executable examples E-LINT1 and E-LINT2 in `SbtExecutionDslSpec` cover both
declaration forms, prelaunch rejection, and the effective candidate directory
and arguments observed by a fixture executable.

TestOnly retains those same four flags and uses one final argv item containing
literal `testOnly ` followed by the trusted names joined with one space.
Class-only intent supplies no classes, tasks, options or additional arguments.
An exact typed scenario may select only one class already admitted by the
current host TestOnly allowlist. After binding/definition and actual component
grant resolution, the runtime derives an immutable narrowed tagged definition
with one final argv item:

```text
testOnly <host-admitted class> -- -t "<literal accepted exact name>"
```

The derived definition retains the identical binding, capability, safe identity,
executable, fixed environment, limits and all allowed projections. Only its
fixed arguments/argument policy and private class/scenario selection metadata
narrow. No request override, new request construction site or host-codec field
is added. The existing policy resolves the same empty request and checks actual
grant and finite limits. Generic tagged execution remains forbidden.

No Java-launcher compatibility route, shell or component main is used. The existing local launcher clears ambient
environment before installing validated fixed bindings. No per-task cache,
repository or permission-symlink workaround is added.

## Strict host V2/V3 and bootstrap

The selected Subsystem host file uses `cncf.runtime-process-execution.v2` with
exact root fields `schema`, `programs`, `grants`, `workspaces`, `workspaceGrants`
and `sbtPrograms`. Generic `programs` and `grants` retain their V1 wire shapes.
Workspace declarations contain exactly `identity` and `root`; workspace grants
contain `componentId`, `workspaceId` and `access` (`read-only` or `manage`).
Each Compile/Test/FixCheck SBT declaration contains exactly `target`, `operation`
(`compile`, `test` or `fix-check`),
`capability`, `identity`, `sbtExecutable`, `limits` and `environment`.
`javaExecutable` and `launcher` are unknown fields, never aliases.
V2 and V3 add the closed operation token `test-only`, which requires exactly
the same seven fields plus a `testClasses` string array. Missing, null, empty
or invalid TestOnly classes fail; Compile/Test/FixCheck reject `testClasses` even when
empty. Encoding writes that field only for TestOnly. V3 retains its existing
`gitPrograms` root field and all existing Git restrictions. Validated vectors
pass unchanged through declarations, factory and private metadata.

`fix-check` is an explicit new member of the closed operation set in the same
V2/V3 schemas; no schema version changes or old-token reinterpretation apply.
FixCheck rejects `scenario`, extra argv and all other unknown host fields
under the existing exact seven-field shape. Encoding emits neither selectors
nor extra task fields for it.

All eleven existing process limit fields are required finite positive integers;
the fixed environment retains the existing strict validation. Duplicate JSON
keys, workspace/capability identities, owner declarations, grants and
target-operation registrations, malformed IDs, unknown references and unknown
fields fail preflight. Each granted SBT capability needs Manage for the same
ComponentId and target. ReadOnly-only declarations may exist without Build
authority; workspace access alone never creates a process grant.

`RuntimeProcessExecutionPlan.createV2C` builds one WorkspaceExecutionAdmission,
then uses its exact binding objects for tagged SBT definitions in the existing
process policy. Generic template restrictions apply only to generic programs.
V2 roundtrip stores generic programs and typed declarations separately, never
reencodes tags as generic programs, and preserves configured root aliases and
host executable paths. Strict V1 decoding/encoding for generic declarations
continues unchanged; typed SBT has no V1 fallback.

The existing selected-file Home/Project/Cwd provenance gate remains authoritative.
CLI arguments and Component configuration cannot install this authority. Runtime
initialization forwards the plan's shared workspace admission beside the existing
process admission and driver into GlobalRuntimeContext/ScopeContext before
Component assembly. Bootstrap checks syntactic ComponentIds; only actual
Component.Context ancestry at execution supplies the eventual owner.

The existing process policy owns the immutable private SBT tag containing the
same binding object and operation. It rejects duplicate workspace/operation
definitions even with different capability IDs. Typed admission requires one
unambiguous definition for the identical selected shared binding, the actual
component capability grant, and existing limit/program validation. Unknown
target/operation, wrong owner, absent services/grants, ReadOnly access and
binding mismatch fail before the driver.

Host assembly validates configuration and definitions. Operation-time admission
occurs only when `UnitOfWorkInterpreter` interprets SbtExec, under its current
UnitOfWork `ExecutionContext`. That context supplies actual Component identity,
Manage permission, independent process capability, the identical shared binding
and finite policy limits. A Behavior construction context grants no retained
authority: a denied current context fails before the driver, and an allowed
current context selects its own definitions and binding even if construction
had no services or used a different root for the same logical workspace ID.

Generic `ProcessExecutionAdmission.admitC`, scoped generic admission and
`ProcessExecutionPolicy.resolveC` reject tagged SBT definitions. The interpreter
also rejects a directly supplied tagged `UnitOfWorkOp.ProcessExec` with a
structured policy failure before process calltree or driver allocation. The
same-package admission helper reads the existing private metadata without
widening its visibility.

Inside `uow:sbt:execute`, semantic admission uses the existing internal empty
`ProcessExecutionRequest` construction site, then the interpreter executes the
admitted definition once through the shared process calltree and managed
process lifecycle and converts the actual result to `SbtExecutionResult`.
There is no outward ProcessExec intent, nested UoW run or nested commit.
Public Process request/resolved/result constructor and extractor shapes, and
ordinary generic capability behavior, remain unchanged.

The owning human expressly approved this CNCF internal Compile/Test request
lowering and its selected regression specs, and subsequently approved the exact
same existing empty-arguments `ProcessExecutionPolicy.resolveSbtC` request site
for TestOnly and its corresponding specs. The accepted
`P65-Q3-typed-sbt-fix-check@1` scope adds FixCheck through that same existing
empty request site. No new request site is introduced.
This chat approval is separate
from runtime grants and platform execution permission. It does not approve
sm-workflow direct Request/ProcessExec use, the six legacy sites, arbitrary
argv/shell, Process-based File/find substitution or future-purpose expansion.

## Cwd, lifecycle and result

Both local-driver `startC` variants use the binding's actual canonical checkout
cwd and recheck the binding before launch. Tagged SBT denies request argv,
cwd, stdin, input files, resource trees, outputs and request limit overrides.
No WorkArea projection is placed under the checkout. Generic executions keep
their existing WorkArea-relative cwd. The UnitOfWork still owns its allocated
WorkArea and handle; bounded concurrent captures, finite launch/execution/
termination limits, Job cancellation, descendant cleanup and closure apply.

`SbtExecutionResult` retains `target`, `operation` and the actual bounded
`processResult`, plus a fourth defaulted
`testSelection: Option[SbtTestSelectionResult] = None` and fifth defaulted
`testObservation: Option[SbtTestObservation] = None`; existing three-argument
source calls remain valid. The observation is immutable reporter data, with
literal suite names and their confirmation, optional counts, failure details
and capture completeness. Fixed and exact-case TestOnly retain the existing
report interpretation. Compile/Test/FixCheck `outcome` is `Succeeded` for `Exited(0)`,
`Failed(exitCode)` for nonzero exit, and `Incomplete(termination)` for launch
failure, timeout, cancellation, output limit or artifact limit. Captures,
truncation, byte/artifact counts, elapsed duration and safe identity are
preserved. Typed result conversion occurs within interpretation. Admission
failures remain structured `Consequence` failures.

For FixCheck, `Succeeded` means the selected build check actually exited zero;
nonzero is `Failed(exitCode)`, `NotStarted` is `NotExecuted`, and every other
termination remains `Incomplete(termination)`. Its `testSelection` stays absent
even when stdout resembles a test report. No test success is inferred.
The attempt API retains `Observed` for an actual result,
`AdmissionRejected(target, operation, conclusion)` for pre-execution admission
failure, and `Uncertain(target, operation, conclusion)` for transport or driver
uncertainty. It adds no replay, retry or fallback.

For TestOnly `Exited(0)`, success requires a completed, internally consistent,
positive report with the exact selected suite count. `Verified` retains the
original selection for compatibility; it is not an observation of suite names.
`TestValidationFailed(reason)` distinguishes observed failed, canceled or aborted
tests, zero tests, contradictory suite selection, scenario or inventory counts.
Malformed or incomplete evidence remains `UnverifiedTests(reason)`. Nonzero exit,
not-started and incomplete termination retain their existing outcome meanings;
exit zero alone cannot establish test success.

The producer exposes `testObservation`: literal observed suite names, name
confirmation (`Complete`, `Partial`, `Unknown`, or `Contradictory`), all parsed
summary counts, failure marker details, and whether both captures are complete and strictly decoded. Incomplete captures retain safely decoded, newline-terminated observations preceding malformed bytes; an unterminated tail is not an observation. Missing headers are unknown, not
requested names. In the fixed legacy path, partial matching headers do not
prevent success when the exact suite count and positive passing counts are established. Contrary or duplicate
names and mismatched suite counts fail. Both captures must be complete and strict
UTF-8 for verification. Reporter info lines contain one ordered ScalaTest summary
and pass marker; unrelated warning and unprefixed log lines are ignored. Malformed,
duplicate, contradictory or overflowed summaries cannot verify. The interpretation
is evidence from build output, not an authenticity certificate.

`SbtTestReassessment.reassess(target, originalExactClasses, processResult)` is a
pure public API for an existing `ProcessExecutionResult`. It applies the same
scenario and optional inventory checks and preserves the supplied capture and
termination without executing or inventing a process. The caller is responsible
for providing the original exact admitted selection. `assess` exposes the same
report interpretation and supplementary observation independently; process outcome
is determined by `reassess` and the retained termination.

### Retained FULL ScalaTest report assessment

`SbtTestReassessment.assessFull(processResult)` evaluates retained process
evidence from an admitted FULL run. It returns either an
`SbtTestSelectionFailure` or an `SbtFullTestReport(completedSuites, testsRun,
reportCount)` with the sum of observed completed suites and executed tests
across the passing report blocks.

Verification requires a zero exit and complete, byte-accurate, strictly
decoded UTF-8 captures on both streams. ScalaTest failure markers on either
stream refuse verification. Each recognized stdout report must contain an
ordered total, suite counts, test counts and the exact `All tests passed.`
line. Literal suite headers and the ordinary run-completed timing line can
precede the summary. Each block needs positive suite and test counts, zero
aborted suites and zero failed or canceled tests, and a succeeded count equal
to the test total. Unrelated logs are ignored. Malformed or unfinished
reports, zero-test reports, and overflow in numeric fields or totals fail.

Identical numeric summaries require disjoint complete literal suite headers
to count as distinct blocks. A complete set has one unique header per
completed suite. Repeating the same complete suite set is ambiguous even
when counts differ. Distinct numeric summaries can verify with missing
headers. The result describes evidence in the captured reporter output. A
caller requiring proof of which projects or suites ran needs separate
inventory and provenance evidence. TestOnly continues to use the exact
selection API and its single-summary rules.

### Legacy JVM entry points — CNCF-OLD-SBT-ABI-01

The old compiled operational CAR413 caller failed with
`NoSuchMethodError` for `SbtTarget$.apply(String, Option, Option)` after B2
expanded the case-class fields. Constant-pool evidence from that untouched CAR
also identifies the five-argument result apply and
`SbtExecutionOutcome.TestValidationFailed`. The compatibility boundary restores
the following exact constructor, companion `apply` and instance `copy` arities:

- `SbtTarget`: the first three fields `workspaceId`, `scenario`,
  `validationEstimate`, with workspace identity erased to JVM `String`.
- `SbtExecutionResult`: four fields `target`, `operation`, `processResult`,
  `testSelection`, and five fields adding `testObservation`.

Legacy constructors and applies leave additional fields at their ordinary absent
defaults. Legacy target copy preserves mode, provider, discovery and batch
selection. Legacy result copy preserves appended metadata; four-argument copy
also preserves an existing observation, while five-argument copy uses its
supplied observation. Generated full-arity construction, copy and default getters
remain available. In particular result constructor-default getter five and
`copy$default$5` mean observation, never validation mode. B2 `validationMode`,
`discovery` and `batch` follow this five-field prefix. Internal admission uses
named arguments for that appended metadata and creates no synthetic observation.

`TestValidationFailed(reason: SbtTestSelectionFailure)` retains its operational
JVM type identity for old callers. Its availability preserves the current failed-test interpretation and execution/recovery policy. All workspace, capability, operation, fixed-program and empty-request
admission rules remain in force.

`SbtExecutionBinaryCompatibilitySpec` reserves these erased signatures, actual
reflective invocation, defaults, nonempty observation/feature-metadata separation
and unchanged outcome/admission decisions using synthetic data only. These are
preliminary regression guards. They do not qualify the actual untouched old CAR
through typed SBT/UoW, establish publication, or promise compatibility for every
unpublished intermediate product shape or precompiled SNAPSHOT version. Actual
old-CAR qualification requires separately retained termination and typed receipts.


With a scenario, its class must agree with the single exact selected class and
the conservative successful summary must have `testsRun == 1`. Class-selection
or parsed test-count disagreement produces `ScenarioMismatch`; malformed,
truncated, failed or wrong-suite reports retain their existing conservative
rejection. `Verified(testClasses, completedSuites, testsRun)` keeps its existing
shape. `SbtExecutionResult.target` retains the exact scenario. A suite-only
receipt does not independently name an operation: the typed producer intent
requests the exact name, and parsing cannot authenticate forged build logs.

The adapter starts the normal tool directly once through the existing managed
lifecycle. SBT may start its legitimate JVM/tool children. Its own native locks
own SBT cache/build coordination: no external global serialization, scripted
owner prerequisite or extra JVM wrapper is installed. Independent distinct
projects may run concurrently; this connection slice does not prove runtime
parallelism.

`ExternalEffectKind` provides ResourceRead, FileRead, FileWrite, GitRead,
GitWrite, Build, Process and Http vocabulary. Typed SBT describes Build on the
selected workspace; a description grants no authority. Build writes are not
database-rollbackable and arbitrary build code gains no new hard OS sandbox.

## Qualification

`WorkspaceExecutionSpec`, `SbtExecutionDslSpec` and
`LocalProcessExecutionDriverSpec` author these behaviors. Typed unit scenarios
use deterministic profiles or controlled launchers and never launch SBT;
existing controlled local-probe coverage remains applicable.
FixCheck coverage in `SbtExecutionDslSpec`, `RuntimeProcessExecutionPlanCodecSpec`,
`LocalProcessExecutionDriverSpec`, `SbtTestSelectionSpec`,
`UnitOfWorkProgramPlanningSpec` and `ExternalEffectUsageSpec` specifies inert
normal/attempt recording, current independent authority, ordinary project resolution,
fixed argv and closed wire shapes, selector/override denial, Build effects and
actual controlled zero/nonzero results with absent test selection. Lifecycle
events spell this operation `fix-check`; existing termination and capture facts
remain authoritative. These specifications do not establish consumer delivery
or mutate an existing consumer Session, history, repair count or validation result.
`UnitOfWorkProgramPlanningSpec` and `UnitOfWorkProgramRecordingSpec` specify
single typed External occurrences, order, repeated intents, typed outcomes,
selected branches and failure propagation without real admission or execution.

`RuntimeProcessExecutionPlanCodecSpec` and
`CncfRuntimeProcessExecutionInitializationSpec` specify strict V1/V2, shared
bootstrap, provenance, independent grants and lifecycle. The primary
`ThreeWorkflowSbtOperationSpec` explicitly selected through `runtimeTestOnly`
authors actual normal-tool success/failure, saved intent/result and fresh-runtime
readback without replay. Ordinary testOnly does not prepare runtime artifacts.
Controlled producer vectors use `/usr/bin/true` as an executable placeholder and
never start SBT; they are distinct from actual connection evidence.

The primary consumes `SbtExecutionResult.processResult` in its existing durable
receipt converters. Full same-workflow continuation, all nine original product
main methods and launch routes, and actual-used typed Git/File migration remain
open obligations. This contract claims no SBX01 completion, Phase acceptance,
publication, rollback or hard isolation.

TestOnly producer specifications do not qualify an installed normal-tool
TestOnly connection or primary consumer. Before enabling TestOnly, the primary
must explicitly consume `outcome`, including `UnverifiedTests`, in its durable
receipt and progression logic. Existing primary Test behavior and all historical
delivery status and counts remain unchanged. `SbtTestSelectionSpec` authors the
strict selection/report profile; DSL, codec and recording specs author the
corresponding current-context, conditional wire and External-boundary behavior.

`SbtScenarioExecutionDslSpec` authors the narrower scenario/current-context
path with `ProcessExecutionTestProfile`, without launching SBT. The public
`ValidationOperationBindingV1.bindC` connects actual discovery references to
that same typed `SbtExec`; see the [metadata contract](validation-test-metadata.md).
The parent-selected real top-level parameter-fixture test is separate literal
ScalaTest selection evidence. The actual sm-workflow adapter/fixture remains
separately admitted S4 work; authored producer specifications do not establish
consumer or Phase acceptance.

## Confirmed pre-submission result

`ProcessExecutionTermination.NotStarted` is a terminal producer fact that the
local execution owner confirmed before submitting a launcher task for an admitted
tagged SBT execution. `SbtExecutionResult.outcome` maps only this terminal to
`SbtExecutionOutcome.NotExecuted`. The actual `processResult`, target and operation
remain intact. Exited/TestOnly qualification and all other incomplete outcomes
retain their existing meanings; CNCF performs no automatic retry.

Both local-driver `startC` variants validate the tagged request before reporting
this fact. They may return an already-completed handle when the driver is already
closed before submission, or when direct `Files.isRegularFile` / `Files.isExecutable`
inspection finds that the previously resolved absolute executable is no longer a
regular executable file. Host definition validation and independent grants remain
required. Malformed requests still fail structurally, even when the executable is
unavailable or the driver is closed. A nonfatal filesystem inspection failure is
an ordinary structured failure and cannot establish `NotStarted`.

This path submits no Callable, invokes no launcher and allocates no active process
or active handle. It uses the existing completed-handle result with empty captures,
zero byte counts, no truncation or artifacts, actual finite elapsed time and the
same safe program identity. The handle stays completed after executable restoration;
only a separate fresh start can dispatch. Generic and Git closed-driver behavior
is unchanged.

An IOException from any launcher, ExecutionException, launch timeout, interruption,
closure after submission, cancellation, ambiguous failure or absent receipt does
not establish this fact. Such paths retain `LaunchFailed`, `Incomplete` or their
existing structured failure. The pre-submission observation does not claim
race-proof filesystem containment and creates no alternate command or authority
path, global serialization, wrapper or main.

`LocalProcessExecutionDriverSpec` authors both start variants, executable removal
and permission loss after admission, fresh dispatch after restoration, malformed
request rejection and the launch/closure ambiguity boundary. `SbtExecutionDslSpec`
authors `NotStarted` to `NotExecuted` while retaining one External `SbtExec` and the
actual receipt in the owning UnitOfWork. This producer fact alone does not implement
workflow continuation, consume Human authority, qualify actual installed SBT or
establish Phase acceptance.

## Test compilation and estimated test execution

`sbt_test_compile` and `sbt_test_compile_attempt` are thin typed UoW intents.
An independently declared `test-compile` host program runs normal SBT
`Test / compile`, without executing test bodies or accepting caller argv.
Current workspace/process grants and lifecycle policy are evaluated in the UoW.

`SbtTarget.validationEstimate` optionally carries the selected TestOnly leaf
inventory, source revision, reason, resolved per-leaf estimates/default markers,
once-only preparation costs and multiplier. The executing UoW recomputes
`ceil((multiplier * (sum(leaves) + preparation) - completedPreparation) / 1ms)` and applies that deadline
to the existing driver. It does not install individual leaf timers. Already
completed TestCompile preparation is included once in the aggregate and its
observed consumed duration is subtracted before starting TestOnly. The retained
typed estimate includes that duration; waiting between operations is not process
execution time. A nonpositive remainder refuses without restarting preparation.
Empty, duplicated, nonpositive, overflowing or crossed selections refuse before
process execution. The admitted fixed suite set must match the estimate; an exact
scenario must match its sole leaf. The explicit host execution ceiling remains
authoritative: an estimate above it refuses, rather than silently increasing it.
A complete successful report with a different executed leaf count fails validation
(`InventoryMismatch`), while its actual process exit remains retained.
Cancellation, termination grace, capture limits and uncertain effects retain
their existing meanings. No generic ProcessExecutionRequest route is granted.

## Planned per-test operation-mode binding — 2026-11-02

The [mode declaration contract](test-execution-mode-declarations.md) extends
metadata binding to exact test/parameter/mode variants. Shared SBT integration,
wired by build.sbt, passes the admitted mode to the actual selected test and
forked target process; sm-workflow owns selection, invocation and result collection.
Preserve typed execution, final selection before setup, effect authority,
process limits and SBT locking. No arbitrary argv/environment input or duplicate
per-test table. The current implementation is not claimed to support this
extension; [TM-01..04](../phase/test-execution-mode-plan.md) owns delivery.

## Managed exact mode variants — 2026-11-06

The existing TestOnly declaration optionally adds `validationMode` with exact
fields `modes` (sorted canonical OperationMode names), `provider` (`fixture` or
`live`) and `livePrerequisites` (distinct admitted environment names). Absence
preserves the existing canonical host encoding. Other operations refuse this
extension. A live binding requires nonempty declared prerequisites; missing
values refuse preparation before dispatch, without fixture fallback.

`SbtTarget.validationMode` and optional `validationProvider` select an exact
variant only with an existing exact scenario. Admission preserves the current
workspace, owner, grants, fixed executable and finite limits. ConfigMap transport
and `ValidationExecutionModeV1` child consumption retain requested versus actual
mode/provider separately. A positive TestOnly report without the one matching
child observation yields `ModeObservationMismatch`. The observation decoder
requires complete byte-accurate UTF-8 captures and one exact child line; it does
not authenticate hostile build output. Failure, incomplete capture and missing
qualification remain distinct from success, without replay.

## Ordinary build discovery and bounded exact batches — 2026-11-06

An ordinary TestCompile declaration may opt into `validationDiscovery` with its
existing `componentIdentity`, `artifactIdentity`, `artifactRevision` and
`packagePrefix`. Its single admitted invocation executes the fixed ordered SBT
1.x tasks `Test / compile`, `export Test / fullClasspath`, and
`export Test / exportedProducts`. The supported decoder requires exactly two nonempty,
unprefixed, absolute path-list export records in that order. Known SBT log
prefixes are separate diagnostics. Products must occur within fullClasspath;
extra, missing, ambiguous, invalid UTF-8, incomplete or failed output cannot
supply a successful artifact view. No convenient last-line inference is used.
Absent declarations preserve the original command and host encoding.

An ordinary typed TestOnly request can select complete suites via
`SbtTarget.suiteClasses`. A fixed TestOnly definition allows a subset of its
fixed classes. To select from a package, the host declares a TestOnly
`suitePackage` with empty `testClasses`. Existing workspace, component and
operation grants apply. This package grants the normal Test configuration for
the selected suites. The exact names are input to the invocation, bounded to
16 unique full class names within the declared scope. This form cannot be
combined with scenarios or managed mode, batch or discovery selectors.
One SBT process runs one TestOnly command per class. Each class must be observed
in its own ordered ScalaTest report with at least one passing test. The durable
result retains the requested list for attribution.

The returned typed build view is observation data. It grants no TestOnly or
live/provider permission. Dynamic exact selection requires a separately declared
TestOnly program with its own capability, Manage authority, `discoveredTests:
true`, empty legacy `testClasses`, and explicit mode/provider policy. The host
binds its package/artifact scope from the same-workspace opted-in TestCompile
owner; it does not inherit that owner's process grant. Missing independent
TestOnly authority refuses before launch. Static TestOnly class declarations
retain their existing behavior and bounds.

For discovered batches, the producer accepts validated exact case/parameter/mode
selectors and constructs its closed semicolon-separated ScalaTest task sequence. Up to 64
variants share one ordinary SBT invocation, with grouping further constrained by
the actual host's finite argument budget. Every task has its own ConfigMap and
framework lifecycle; fork configuration remains the project's ordinary Test
configuration. Each selected case requires one matching child mode/provider
observation and one verified single-test report. Passed prefixes, actual failed
variants, unverified observations and not-executed tails stay distinct. The
actual process capture, termination and elapsed time remain attached to each
batch; individual test durations are not inferred from batch elapsed time.

The repository consumer retains one logical check for the complete group,
including the native build occurrence, actual product/classpath discovery,
all selected required variants and every batch occurrence. The legacy bound of
16 logical checks does not truncate normal FULL membership. Native candidate
observations bracket build/test effects; source revision comes from the actual
pending candidate, not a caller-supplied current-tree metadata envelope. No new
GoalPhase Session, test registry, shell fallback, launcher or freshness
certificate is introduced. Source-authored specifications include a fetched
program merge, more than sixteen operations, ordinary/forked child execution,
Slow/DoNotDiscover exclusions and failure without push. They are not execution
or installed-qualification evidence until the owning runtime runs them.

## Failed compiler configuration evidence

A failed `Compile`, `TestCompile`, `Test` or `TestOnly` can contain a compiler
failure in an upstream configuration. Callers that need to compare the original
failure with live BSP can explicitly request same-invocation evidence:

```scala
val target = SbtTarget(workspaceId, compilerEvidenceRequested = true)
val attempt = sbt_test_compile_attempt(target) // or sbt_compile_attempt(target)
// On SbtExecutionAttempt.Observed(result):
val evidence = result.compilerEvidence
val retainedSidecar = result.compilerEvidenceJson
```

The option also applies to the ADMISSION scope of `Test`. The ordinary Test,
testAdmission, TestOnly suite or case selection is retained intact. Failed test
assertions and failures before the observed compiler do not supply compiler
evidence. Existing component
capability grants, exact operation selection, workspace Manage admission, process
environment and finite limits still apply. No new host key, caller program,
plugin registration, generic process capability or permission is required.
Absent/false preserves the existing fixed invocation and leaves
`compilerEvidence` absent. Historical results without the projection are missing
evidence and cannot establish compiler agreement.

### Capture boundary and attribution

For an opted-in SBT 1.x invocation, CNCF registers and executes one fixed session
command. It enumerates the loaded project references and appends both transforms
of each project's `Compile / compile / compileInputs` and
`Test / compile / compileInputs` in one settings application. The final compiler
task follows without another settings reapplication, which would discard the
transient observation hooks. Each transform receives the original Inputs at
that exact task scope and captures the same project's base directory. This
avoids `set every`, which relocates the right-hand side to Global and cannot
retain a per-project original task value. The wrapper observes the actual Zinc
`Inputs.options`, then returns the
same inputs with a reporter that delegates every method to the original
reporter. Each scope snapshots its inputs before compilation and installs the
delegating reporter even if that snapshot is unavailable. On its first error,
the reporter emits the saved inputs once, followed by that scope's error events.
A scope without errors emits no records. An actual error whose inputs or source
cannot be captured emits unavailable evidence and prevents authoritative
attribution for the invocation. The observer emits events before delegating `log`; it preserves
the original diagnostics and does not replace the native exit, stderr or
termination. It does not write a source/build/plugin file or run a subsequent
configuration query. Tool output, timeouts, cancellation and process cleanup
remain under the existing Process Execution/UoW owner. Ordinary operations
without the option never install these settings. A build/version that cannot
install or execute the observation hook has no authoritative evidence; its
actual process result remains visible, including a failure before compilation.

Each versioned `CNCF-COMPILER-V1` stdout record carries an invocation nonce and a
binding to the admitted workspace ID, canonical physical root, observed candidate
input digest and requested operation. An input record captures the actual build
URI, project ID, module root, `main`/`test` source set, actual Scala instance
version, ordered scalac options, ordered compiler dependency classpath, source
content identities and classes directory. Classpath entries and sources include
canonical paths and SHA-256 content identities. Directory identities hash sorted
relative regular-file names, a NUL separator, and each file's bytes; empty
existing directories have the empty SHA-256 digest. An absent classpath entry
retains its ordered position and the SHA-256 of the UTF-8 domain string
`cncf.sbt-compiler-classpath-absent.v1` followed by NUL. This absence identity is
distinct from an empty directory's content identity. The runtime resolves the
absent suffix through an existing physical parent without creating it. Missing
source files remain unavailable. Reads reject symlinks
and changing regular files, with a 512 MiB per-entry content bound and a 100,000
entry directory bound. They never create or refresh a classpath entry.

Reporter errors name the exact input-record identity and observed source hash,
line when available and original message. A requested `TestCompile` that fails
in an upstream main compiler therefore retains `operation=TestCompile` and
`sourceSet=main`. Aggregate names and source directory names are not target
proof. More than one failing compiler configuration is retained as ambiguous,
including a shared source diagnosed by two independently executing targets.
Independently repeated errors remain separate events.

The candidate digest is a read-only snapshot of observed source/build inputs,
not a claimed Git commit or a replacement materialization receipt. Capture uses
the existing bounded Scala workspace inventory (16,384 files and 64 MiB total),
with the same generated/cache exclusions. Root directory identity and the
snapshot are checked after termination. Error sources and classpath contents are
also rechecked. A classpath entry observed absent may become an empty directory
only when its exact canonical path is that same configuration's
`classesDirectory`; this accounts for Zinc creating a cold output. A different
absent entry becoming empty, any nonempty output, a path substitution or a
symlink still prevents authoritative attribution. The retained entry keeps its
original absence identity. The runtime does not manufacture a Git success or
modify a candidate to obtain evidence. An unavailable observer retains only a
finite capture stage (`scala-version`, `sources`, `classpath`, `configuration`
or `diagnostic-source`) and the reason `capture-unavailable`, without arbitrary
exception text. Older unavailable records with a null payload remain readable.

### Evidence dispositions and retention

`SbtCompilerEvidence.disposition` separates these outcomes:

| Disposition | Meaning |
| --- | --- |
| `Authoritative` | One exact failing compiler configuration, complete same-invocation input/reporter records and unchanged observed workspace/source/classpath identities |
| `Missing` | No usable input/error records, an unavailable hook/input, or unavailable bounded candidate inventory |
| `Ambiguous` | More than one actual failing compiler configuration; caller must retain the alternatives |
| `Stale` | Observed candidate/build/source/classpath identities changed before decoding |
| `Invalid` | Malformed, duplicated, crossed, inconsistent or incomplete/truncated observations, or error events without a failed native exit |

These dispositions do not turn an exited compiler failure into success and do
not authorize replay. Original `processResult` and `SbtExecutionOutcome` keep
their meaning. Only authoritative matching evidence can support a comparison;
missing or ambiguous observations are not agreement.

Retain `compilerEvidenceJson` beside the original full native process result.
`SbtCompilerEvidence.decodeRetainedC(json, originalProcess)` reads the explicit
`cncf.sbt-compiler-evidence.v1` encoding, checks its native capture/termination
identity and, for authoritative evidence, compares every configuration,
diagnostic and binding against the original versioned stdout records. A
sidecar with changed options, target, source, operation or workspace cannot
become authoritative merely by keeping the process digest. Readback represents
the original observation and does not query a newer sbt process or workspace.
Existing result fields and legacy JVM constructor/apply/copy signatures remain
available; copies retain the appended evidence.

Before using an observation on a current candidate, callers can use
`SbtCompilerEvidence.verifyWorkspaceC(context, workspaceId, evidence)` for a fresh
read-only comparison under the current component's existing Manage admission.
It rejects a different logical/physical checkout, changed candidate inputs or
changed source/classpath identities. Historical readback remains available after
that fresh comparison fails. The sm-workflow consumer owns comparison to its
live BSP target, routing, bounded edit selection, recompilation and adoption or
restoration. For an evidenced target, CNCF verifies BSP's canonical
`classDirectory` against Zinc's `classesDirectory`. Use
`SbtCompilerEvidence.matchesBspClasspathC(configuration, bspClasspath)` to
compare dependency order. The comparison removes at most one occurrence of
that exact physical output from each list. It keeps every other entry in
order, including the main classes directory when comparing a Test target.
Retain both original lists and use the original Zinc order for compiler work.

Scoped compiler evidence treats a module's resolved, workspace-contained
`target` directory as generated output. It continues to compare tracked
paths, source and build inputs, and declared input directories under that
root. An sbt project can protect an exceptional resource directory through
`Compile / unmanagedResourceDirectories` or
`Test / unmanagedResourceDirectories` in its owning project. Candidate
capture and the binding audit read those settings. A custom generator
declaration does not change the classification. Files returned only by a
generator task have no separate input declaration. The binding audit reads
loaded settings, and BSP discovery checks the physical output and sources
without requesting the BSP resources task.

The original sbt invocation can materialize new untracked files inside its
resolved managed source and resource directories in the observed module
output scope. The failing compiler's native event attests to the added files.
The comparison still covers all earlier entries and preserves tracked files,
unmanaged inputs and overlapping explicit directories. A v11 scoped receipt
adds only the bounded newly materialized entries to the original preparation
observation. Failed compilation sources and classpath identities still come
from Zinc. Subsequent discovery and application use the resulting candidate
baseline, so a later removal or mutation of a guarded input invalidates it.

`SbtCompilerEvidenceSpec`, `SbtExecutionBinaryCompatibilitySpec` and
`SbtExecutionDslSpec` specify the bounded contracts. The explicit-only
`SbtCompilerEvidenceLiveSpec` accepts
`CNCF_SBT_COMPILER_EVIDENCE_FIXTURE` naming a manifest with a V10 `plan`, two
`workspaceIds`, `component`, BSP `profile` and selected failure `cases`.
Test-source `TestCompile` cases explicitly name `coldClassesDirectory` under
the disposable fixture's `target`; the spec parks any prior generated output,
records its absence before the invocation and restores it in `finally`.
It retains native compile and separate real BSP receipts under
`target/sbt-compiler-evidence-live-spec/run-*/evidence.json`, including evidence
readback and changed-source/build/cross-checkout controls. It restores fixture
inputs after every case and never runs in normal suite discovery.

The live qualification retains both complete classpaths, BSP's raw URI list,
the compiler's physical output identity and the output positions. A reordered
or omitted self-output is recorded separately from exact ordered equality.
The existing physical input comparison still distinguishes a cold absent
directory from a populated output and rejects a change to the compiler's
observed classpath bytes.
