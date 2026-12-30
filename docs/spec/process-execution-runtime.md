# Process Execution Runtime

Status: normative static contract

## Scope

This specification fixes the component-visible Process Execution contract. It
defines request admission, runtime-owned program definitions, WorkArea and
artifact rules, terminal outcomes, cancellation, and confidentiality. It does
not define a live provider, a concrete external executable, or a generic shell
API.

## Request Contract

A `ProcessExecutionRequest` contains only logical execution intent:

- a required `ProcessCapabilityId`;
- an argument vector;
- bounded input supplied as no input, immutable bytes, or a WorkArea-relative
  file;
- bounded runtime-materialized input files with logical names and
  WorkArea-relative paths;
- an optional WorkArea-relative working directory;
- declared output artifacts; and
- an optional request-level limit tightening.

A request MUST NOT contain an executable path, shell command text, interpreter
expression, host working-directory root, arbitrary environment inheritance, or
an unconstrained environment map. The runtime rejects a request that cannot be
resolved under its selected capability before it reaches a driver.

Arguments are values in a vector. They are not concatenated into shell text.
The resolved program definition validates fixed prefixes, flags, option values,
path arguments, mutually exclusive options, argument count, and encoded size
as applicable to that capability.

The argument policy fixed prefix MUST be element-for-element identical to the
runtime-owned fixed arguments. Program-definition construction rejects a
mismatch without reflecting either argument vector in diagnostics. The default
argument admission accepts only registered values or vectors. An explicitly
declared bounded-text admission may accept dynamic non-empty text arguments,
but finite argument-count and encoded-size limits remain mandatory and unsafe
control characters are rejected before driver selection.

Trusted runtime definitions may instead explicitly select Template admission
for complete ordered literal/lower-hex argument forms. The additive contract
and paired executable examples are in [Process argument templates](process-argument-templates.md).
Template matching does not replace native workflow authority or capability and
resource-limit admission, and registered values are never its fallback.

## Program Definition And Effective Policy

`ProcessProgramDefinition` is runtime configuration or framework registration,
not CAR request data. It binds a capability to a driver selector, safe program
identity, resolved executable location, fixed arguments, argument validation,
environment policy, WorkArea policy, output policy, maximum limits, and trust
or sandbox profile.

Program-definition construction is runtime-internal. Component and provider
behavior submits a `ProcessExecutionRequest` through protected
`process_exec(request)`. `ProcessExecutionAdmission`, resolved from the active
`ScopeContext`, MUST apply the runtime-installed program policy and grant before
the DSL creates the capability-admitted resolved execution. A missing admission
service MUST fail deterministically. `UnitOfWorkOp.ProcessExec` has that
resolved intent as its sole payload.

Runtime-owned semantic tools may use tagged definitions through their protected
typed DSL. [Typed SBT execution](typed-sbt-execution.md) admits only Compile/Test
on the shared Manage workspace and an independent actual component capability
grant. Generic `admitC` and `resolveC` reject those definitions. Public request,
resolved execution and terminal result shapes remain unchanged.

[Typed Scala tool execution](typed-scala-tool-execution.md) adds opt-in V10
workspace-bound Metals, Scalafix and Scalafmt previews, plus separately declared
`metals-apply`, `scalafix-apply` and `scalafmt-apply` operations. Each application
has its own actual component capability grant and workspace Manage permission;
a preview or packaged compatibility grant supplies no worktree write authority.
Previews use confined WorkArea mirrors. Explicit application uses the actual
admitted worktree, fixed tools and the ordinary finite process lifecycle without
a preview copy or Darwin sandbox prerequisite. Runtime-owned effect receipts
retain original bytes, actual deltas and postimage hashes. The separate typed
restoration operation rechecks that authority and every postimage before
restoring; mismatch preserves concurrent changes. Tagged definitions remain
unavailable through generic Process execution.

The public `process_dialogue(request)(protocol)` DSL uses the same admitted
command and UoW lifecycle for successive standard-input writes/flushes and
standard-output reads. `ProcessExecutionDialogue` exposes bounded bytes only;
the consumer owns framing. A `ProcessExecutionDialogueDriver` opts into this
extension without changing existing drivers. Unsupported drivers refuse before
launch. The local driver keeps stderr separate, retains the ordinary raw
`ProcessExecutionResult`, and enforces cumulative stdin/stdout limits, an
independent deadline, cancellation and owned process-tree termination. EOF is
an empty read; stream failure is not EOF. The callback's failure is retained
separately in `ProcessExecutionDialogueResult.protocolFailure`. The callback
receives no process, host stream or execution handle. Ordinary one-shot input
continues to flush and close stdin.

The effective limit is the strictest compatible value among the runtime maximum,
program-definition maximum, component/provider grant, and request override. A
request may tighten a limit but MUST NOT widen any granted limit. Every
execution has finite limits for launch/total duration, termination interval,
stdin, stdout, stderr, argument count/size, artifact count/size, and total
WorkArea size.

### Host stream defaults and actual resource quantities

R5: CNCF owns `cncf.io.default-maximum-bytes`, a strict positive integral Long
with a built-in value of **1,048,576 bytes (1 MiB)**. Each individual file or
stream setting takes precedence over the common property, which takes precedence
over the built-in value. The common value is a default, not a cap over explicit
settings. Integral configuration numbers and strict digit strings are admitted;
null, booleans, fractions, zero, negative values and overflow MUST be rejected,
even when individual file settings are present. The common property is admitted
for Global and SubsystemInstance targets without aliases.

In the runtime process-plan codec, omitted `stdinBytes`, `stdoutBytes` and
`stderrBytes` initially acquire the shared built-in finite value while retaining
their exact declaration omissions. This applies to generic programs, SBT and
Git programs, and normal V5 Git repository declarations. Unresolved declaration
encoding MUST retain those omissions through typed configuration normalization.
Activation MUST fill only those omitted streams from the resolved common value,
then strictly decode a finite plan with no retained omissions. Explicit finite
positive integer values, including an explicit 1 MiB, MUST remain authoritative
under a different common value. Null, booleans, fractions, zero, negative values
and unknown fields MUST be rejected. The other eight limit fields remain
mandatory finite positive integers. Resolved encoding emits all eleven limits.
This wire omission rule MUST NOT populate optional grant/request fields or change
`ProcessExecutionLimits.empty`; grants and requests retain their existing
tightening semantics.

R6: CNCF owns resource admission for typed Git purpose execution. A subprocess's
actual stdin and actual stdout are separate quantities. The sum of a request's
`expectedWorktree` and proposed `content` MUST NOT be compared against either
stream ceiling or treated as a synthetic WorkArea quantity. Each actual step
MUST retain request-input validation, bounded output capture and complete
termination/capture checks. Truncated output MUST NOT yield a successful
candidate. Existing shape, selected-path scope, uniqueness, UTF-8 and NUL checks,
the finite individual worktree-read guard (`workAreaBytes / 8`) and actual final
WorkArea accounting remain in force. WorkArea aggregate bytes remain a distinct
resource budget.

`GitExecutionSpec` pairs R6 with E1 (775,000-byte ordinary UTF-8 preparation and
installation, preserving HEAD/index before installation despite a combined
1,550,000-byte request), E2 (actual stdin rejection), and E3 (actual `cat-file`
stdout truncation rejection). `RuntimeProcessExecutionPlanCodecSpec` pairs R5
with E4 (all three streams across all declaration kinds, omission-preserving round
trip and activation), E5 (independent
explicit overrides), E6 (strict invalid/missing-other rejection), and E7
(unchanged empty/grant/request tightening).

Environment values are runtime-built. A definition may classify names as fixed,
explicitly inherited, confidential runtime-resolved, caller-overridable with a
validator, or forbidden. A request can set only explicitly overridable names.
Normal diagnostics may record a safe name category but MUST NOT record an
environment value.

The initial runtime implementation supports fixed bindings only. A fixed
binding is validated when the runtime constructs the program definition, held
outside the component request model, and installed only after the local driver
clears ambient process environment state. Explicit inheritance, confidential
resolution, and caller overrides remain deferred until their runtime sources
and redaction rules are separately specified.

## Admission Contract

Before a driver starts, CNCF MUST verify all of the following:

1. the invoking subject is authorized for the operation;
2. the component or provider has an execution grant for the requested named
   capability; and
3. the request conforms to the resolved program definition and effective
   policy.

An unknown capability, missing definition, absent grant, malformed argument,
forbidden environment request, incompatible limit, unavailable executable, or
unsupported driver policy returns a structured `Consequence.Failure` and MUST
NOT invoke the driver.

## Ordinary External Effect Admission

`ExternalEffectKind` and the workspace-bound `ExternalEffect` remain the shared
effect vocabulary. `Persistence` additionally describes recognized database CLI
effects. `ExternalEffectClassification(effectKinds, route)` describes effects
and provenance; classification never installs a permission or establishes a
safety PASS. Its closed routes and structured diagnostic policies are:

| Route | Diagnostic policy | Meaning |
| --- | --- | --- |
| Managed | `external.effect.managed` | CNCF-owned typed adapter provenance |
| Direct | `external.effect.direct` | Recognized shell, interpreter or wrapper |
| CapabilityLaundering | `external.effect.capability-laundering` | Recognized command access to another managed effect |
| Unclassified | `external.effect.unclassified` | Command-name inference provides no effect assurance |

The public pure `ProcessExternalEffectPolicy.classifyCommandName` normalizes
the basename across `/` and backslash separators, folds case with `Locale.ROOT`,
and removes an optional `.exe` suffix. It recognizes only the bounded names
below; it does not inspect or execute files, resolve symlinks, parse command
strings or argv, or infer arbitrary binary or script behavior.

| Names | Effect kinds | Route |
| --- | --- | --- |
| sh, bash, zsh, dash, ksh, csh, tcsh, fish, cmd, powershell, pwsh | Process | Direct |
| java, javaw, python, python2, python3, node, nodejs, ruby, perl, php, env, busybox, xargs, sudo, doas, command, exec | Process | Direct |
| python followed only by numeric dot-separated version components, such as python3.12 | Process | Direct |
| cat, head, tail, find, ls | FileRead | CapabilityLaundering |
| rm, mkdir, rmdir, touch, tee | FileWrite | CapabilityLaundering |
| cp, mv | FileRead, FileWrite | CapabilityLaundering |
| curl, wget | Http | CapabilityLaundering |
| psql, mysql, sqlite3, redis-cli | Persistence | CapabilityLaundering |
| untagged git | GitRead, GitWrite | CapabilityLaundering |
| untagged sbt, sbt.cmd, sbt.bat | Build | CapabilityLaundering |
| Other names | Process | Unclassified |

`classifyDefinition` uses CNCF-owned private SBT/Git tags for Managed Build or
Managed GitRead/GitWrite according to the typed Git operation's ReadOnly/Manage
workspace permission. A safe identity, a caller assertion, or the executable's
name cannot supply that provenance. The protected typed Git/SBT routes retain
their independent actual component, shared workspace, remote and finite-limit
admission. Their normal tool launchers and legitimate child processes are not
generic command opt-ins.

`validateGenericDefinitionC` refuses Managed definitions on the generic route
and refuses Direct and CapabilityLaundering definitions even when the host has
registered that exact program and declared a component capability grant.
`RuntimeProcessExecutionPlan.createC` applies this gate before policy and
admission installation; V2 and V3 reuse it for their generic declarations before
combining separate typed tools. Generic `UnitOfWorkOp.ProcessExec` applies the
same definition gate before driver resolution or WorkArea allocation, after
the existing SBT-then-Git typed-intent checks and their structured failures.
This does not redesign generic intent or re-resolve current component grants.

Unclassified leaves a definition eligible only for existing exact host program
registration and separate actual component capability admission, bounded
arguments, finite limits, environment policy and applicable declared resource
scopes. A request is not a grant. CAR metadata, a provider result, a safe
identity and a command name grant nothing. Unclassified is an explicit inference
limitation, and arbitrary registered programs may have effects beyond this
bounded vocabulary.

The owning UnitOfWork interpreter always refuses ordinary
`UnitOfWorkOp.ShellCommandExec` with policy `external.effect.ordinary-shell`,
including harmless argv and fake executors. Free program construction remains
passive; direct and Free interpretation refuse before obtaining or invoking
`shellCommandExecutor`. There is no ordinary shell opt-in. Refusals remain
inside the existing UoW/calltree failure path. These effect policy failures use
`Consequence.argumentPolicyViolation` with only fixed logical kind/route values;
they never echo executable paths, command text, argv, environment or provider
secrets.

This boundary does not provide hostile-CAR containment. HTTP destination
admission for the normal client DSL, loading/scanner breadth, and the actual
later CBD consumer of the public classifier remain separate unfinished work.
This slice does not complete P6-SBX04 or P6-SBX05 or their overall same-workflow
command and outbound-destination acceptance obligations.

Executable specifications:
[ProcessExternalEffectPolicySpec](../../src/test/scala/org/goldenport/cncf/processexecution/ProcessExternalEffectPolicySpec.scala),
[UnitOfWorkExternalEffectSpec](../../src/test/scala/org/goldenport/cncf/unitofwork/UnitOfWorkExternalEffectSpec.scala),
and [RuntimeProcessExecutionPlanCodecSpec](../../src/test/scala/org/goldenport/cncf/processexecution/RuntimeProcessExecutionPlanCodecSpec.scala).

## Driver Contract

`ProcessExecutionDriver` receives only a resolved and admitted execution. It
launches a program as an argument vector without shell interpolation. It MUST:

- start stdout and stderr draining concurrently;
- bound each captured stream independently;
- support idempotent cancellation;
- cooperate with timeout and execution cancellation;
- terminate the child and descendants according to the effective policy; and
- return only after stream readers and declared artifact collection are stable.

The driver is resolved from `ScopeContext`. A scope can inherit the runtime
driver or explicitly override it. An absent driver is a deterministic service
failure. A component does not obtain a driver, process handle, or host process
API directly.

The driver exposes only a safe logical identity and receives an already
resolved execution. `startC` returns a handle with `awaitC` and idempotent
`cancelC`; normal diagnostics may use the driver identity but MUST NOT infer a
host executable or provider account from it. `ProcessExecutionTestProfile` is
an explicit deterministic test fixture and MUST NOT create a host process.

## WorkArea And Artifact Contract

For ordinary generic executions, input files, working directories, and declared
outputs are confined to the execution WorkArea. Relative paths MUST be non-empty normalized relative paths
without traversal segments. Runtime path validation MUST prevent real-path and
symlink escape before launch or artifact collection.

The runtime-tagged Compile/Test tool uses the actual canonical checkout cwd
from its shared immutable workspace binding. Both local-driver entry points
recheck that binding. It admits no caller argv, cwd, stdin, input files,
resource trees, artifacts or request limit overrides, and projects no WorkArea
files under the checkout. The existing UnitOfWork WorkArea/handle ownership,
bounded captures, cancellation and closure still apply. This is a semantic
cwd exception, not an unrestricted host working-directory request.

A runtime-materialized input file is admitted by logical name, bounded before
write, materialized by CNCF before launch, and removed with the WorkArea. It is
not an unrestricted provider-controlled host file.

An admitted resource tree is represented by
`ProcessExecutionResourceTreeInput`. It is created from an opaque,
runtime-admitted `ResourceTreeSnapshot`, a validated WorkArea-relative target,
and limits no broader than the snapshot limits. Program definition and grant
policy MUST approve the tree identity and may narrow its limits before
materialization. Components MUST NOT substitute a host path, forge a snapshot,
or materialize the tree outside the UnitOfWork-owned WorkArea.

A materialized input path MUST NOT equal the effective WorkArea path of a
declared output. Admission rejects the collision before input materialization,
so caller-supplied bytes cannot be projected as process output without a
program write.

A declared output path is interpreted relative to the selected execution
working directory. When no working directory is declared, it is relative to the
WorkArea root.

Only predeclared outputs are returned. An artifact has a logical identity,
declared kind, and bounded content metadata; it is not an unrestricted host
path. The runtime enforces per-artifact, aggregate byte, and file-count limits.
It performs cleanup after result materialization for success, failure, timeout,
and cancellation.

## Terminal Result Contract

The result reports one terminal lifecycle outcome:

- `Exited(exitCode)`;
- `LaunchFailed`;
- `TimedOut`;
- `Cancelled`;
- `OutputLimitExceeded(stream)`; or
- `ArtifactLimitExceeded`.

It additionally reports bounded stdout/stderr captures, declared artifacts,
byte and artifact counts, elapsed duration, truncation indicators, and safe
program identity. It MUST NOT expose a raw executable path, full environment,
credential, account identity, unrestricted host path, or undeclared file.

`Exited(nonZero)` is a terminal process result rather than an automatic CNCF
failure. A provider adapter or domain operation decides how to interpret it.
Admission and runtime failures remain `Consequence.Failure(Conclusion)` values.
Provider adapters consume the neutral `ProcessExecutionResult` and map its
termination to provider/domain outcomes. CNCF does not supply a Cozy-,
CAR Review-, or application-specific adapter vocabulary.

The CNCF-owned typed SBT adapter retains this actual result and maps build
meaning to Succeeded, Failed(exitCode) or Incomplete(termination), as specified
in [Typed SBT execution](typed-sbt-execution.md). The reusable ExternalEffect
vocabulary describes Build on a logical workspace without granting authority
or implying rollback or hard OS containment.

### Retained Process Completion

The authenticated component instance and principal identify the owner of a
retained execution. Allocate a `ProcessExecutionId` once with
`ProcessExecutionId.generateC(timestamp, idGeneration)` and retain its
canonical `.value` before launch. The identifier has UniversalId kind
`process_execution` and must fit a single lowercase ASCII path component.
The completion store uses
`<completion-root>/<owner-id>/<execution-id>/{stdout,stderr,terminal.json}`.
The single writer closes stdout and stderr before writing the bounded v3
terminal record. It stores the original provenance, termination, output
lengths and completeness, and applicable evidence. Each stream has a
128 MiB ceiling. Integrated SBT also retains its lower admitted limits.

Managed directories and files are created with private modes `0700` and
`0600`. A reader needs owner read and traverse permissions on each managed
directory and owner read permission on each file it consults. Modes `0500`
and `0400` suffice for reads. Writers need traverse permission on existing
managed ancestors, write and traverse permissions on a managed directory
where they create an entry, and owner write permission on existing output
files. Managed entries must have the storage owner's identity and
the expected directory or regular file type. Entries exposed to group or
other users and symbolic links are refused.

For an ADMISSION run with a structured event producer, the runtime collects
the private event file before it seals the terminal record and releases the
work area. The sealed ADMISSION report and outcome carry that verdict. The
retained console output does not reproduce it, so a consumer adopts the
sealed report instead of reassessing the console.

`process_save_completion[C](id, result, context)` retains a supplied
`ProcessExecutionResult` under the authenticated owner. Its provenance marks
it as a supplied result. Integrated SBT uses
`sbt_exec_durable_attempt[C](target, operation, id, candidateIdentity, context)`
with the current admitted driver. `PreLaunchRejected` carries the original
conclusion when admission or preparation refuses the request before driver
invocation. `Observed` carries the sealed process state and typed SBT facts,
including an actual `NotStarted` receipt when the driver returned one.
A failure at or after driver invocation without a returned sealed state is
`Uncertain` and carries the original ID and conclusion. A missing or
unreadable record does not establish that a process never ran.

The caller supplies `Option[C]` and a `ProcessCompletionContextCodec[C]`
with a versioned schema and its encoder and decoder. The authorized lookup
restores the typed value when present. The encoded context is limited to
16 KiB. A different schema or rejected decoding fails explicitly. For
context-free calls, use `None` with `ProcessCompletionContextCodec.empty`.
CNCF stores context without interpreting its fields.

`process_completion[C](id)` checks owner, identifier, generic terminal
consistency and both retained file lengths. `Completed` means a consistent
generic terminal record with complete captures. `sbt_completion[C](id)`
also decodes and checks the typed target and sealed SBT facts for adoption.
It rejects a supplied generic result and contradictory SBT evidence.
For a whole-suite selection, call `sbt_test_only` or its attempt variants
with `SbtTarget(workspaceId, suiteClasses = Some(Vector("example.BuildSpec")))`.
The installed TestOnly operation and the workspace's Manage and component grants
must already permit the operation. A fixed definition permits only a subset of
its registered suites. For caller-selected suites, the host can configure a
TestOnly declaration with `testClasses: []` and `suitePackage: example`. The
package limits whole-suite names to that package and its subpackages. It
grants ordinary whole-suite execution, including the suite's normal setup.
An existing discovery declaration still admits only its exact case batches
unless the host also grants whole-suite execution with `suitePackage`.
The package is configured once. Pass the exact suite names per request.
SBT compiles test sources as part of TestOnly when needed.

Do not mix whole-suite selection with case, mode, batch, or discovery selectors.
Empty, duplicate, wildcard and out-of-scope names are rejected before launch.
CNCF launches one SBT process with one TestOnly command per requested suite.
Each command must produce a matching ScalaTest report with at least one passing
test. A durable receipt includes the requested suite list so adoption can
match the result to the original request.

Retained TestOnly estimate inputs preserve nested values and exact numbers.
`SbtCompletionTargetIdentity.RegisteredInput` uses `NumberValue` for
`BigDecimal` and `DecimalToken` for valid numbers outside that range. The
terminal codec writes either form as a JSON number.
Workflow callers compare the returned typed facts to the original retained
intent and decide whether to adopt or retry.

`process_output_range(id, stream, offset, length)` resolves the owner from
the authenticated UnitOfWork and reads the selected stream using the saved
identifier. The reference overload verifies reference ownership. Each
overload checks the generic terminal record, selected stream length and
range bounds. Calls permit at most 1 MiB and return the available suffix
when the range reaches EOF. The ID overload can return bytes while the
other file is missing, short or unreadable. Range reads do not require
the caller codec, a completion lookup or SBT evidence interpretation.
Incomplete or unconfirmed terminal states remain unavailable for range
reads. Lookups and range reads never start a process.

`StoredProcessExecutionId.parseC(value)` also accepts exact lowercase v2
UUIDs. The v2 reader uses the existing owner directory, original UUID and
unchanged files. A caller that had saved untagged context supplies
`decodeLegacy` to recover that value. Existing absent context remains
absent. Started or uncertain v2 attempts use readback. A pending UUID
intent with independent proof that it has not started can still execute
with its original ID on the retained v2 CNCF and consumer artifact pair.
Deploy the new durable DSL with its matching consumer. The durable method
and receipt descriptors have changed, while ordinary typed SBT retains its
existing entry points.

## Cancellation And Job Contract

The interpreter registers an active process handle with the active execution
cancellation scope immediately after launch and unregisters it on every
terminal path. Job cancellation signals the active handle and must lead to
process-tree termination according to the effective termination policy.

The interpreter MUST also register the handle and its WorkArea with the owning
UnitOfWork resource lifecycle. UnitOfWork commit, abort, rollback, or explicit
dispose before terminal completion MUST cancel, await, and reclaim the process
resource. A completed process MUST unregister before UnitOfWork completion and
MUST NOT be cancelled again.

The executable lifecycle rules are:

- R1: Active Job cancellation signals the registered Process Execution handle.
- R2: A confirmed terminal process completion unregisters before later Job
  cancellation and is not cancelled retroactively.
- R3: UnitOfWork termination cancels, awaits, and reclaims an active process and
  its WorkArea.
- R4: An `awaitC` failure that does not confirm terminal completion MUST retain
  UnitOfWork ownership; later UnitOfWork termination MUST still cancel, await,
  and reclaim the process resource.

The active execution cancellation scope is Job-owned and effect-neutral. A
Process Execution registration contains only a cancellation callback; the Job
runtime MUST NOT depend on a Process Execution driver or handle type. A
registration made after cancellation is accepted MUST be signalled immediately.
Retrying a Job MUST use a new cancellation scope so callbacks admitted by an
older cancelled run cannot affect the retry.

Cancellation is idempotent. If process completion wins the race, its terminal
result remains authoritative and a later cancellation request has no effect.
Process Execution does not add a Command mode, a scheduler, or a transaction
participant. It follows the existing ActionCall and Job/Task execution context.

## Observability Contract

Normal CallTree, metric, and diagnostic projection may expose only safe
structural metadata: capability, safe program identity, driver kind,
termination, exit code, elapsed time, byte counts, artifact counts, and limit
category. The projection MUST NOT include stdin, prompt, stdout, stderr,
sensitive argument values, environment values, credentials, raw host paths,
or artifact content.

The runtime metric scope is `process.execution`. It may use only `outcome`,
capability, safe driver identity, termination, and a `ConclusionDiagnostics`
key as metric labels. It MUST derive failed-operation classification from the
returned `Conclusion`; it MUST NOT parse a failure display message.

## Required Executable Behaviors

The implementation must demonstrate at least the following behaviors with
executable specifications:

1. direct and Free/UnitOfWork paths construct the same `ProcessExec` intent;
2. a scope-inherited driver can be explicitly overridden by a fake driver;
3. denied or unknown capabilities never reach a driver;
4. caller-supplied executable paths and shell text are rejected by the model;
5. argument vectors are passed without shell interpolation;
6. WorkArea traversal and symlink escape are rejected;
7. stdin, stdout, stderr, and artifact limits are independently enforced;
8. local-driver streams drain concurrently and timeout/cancellation terminate
   the process tree without leaks;
9. Job cancellation reaches an active handle and cannot overwrite an earlier
   terminal completion;
10. only declared, confined artifacts are returned and cleanup runs on every
    terminal path;
11. normal diagnostics omit confidential process values; and
12. a provider-style logical request reaches direct and Free DSL execution only
   through a scoped runtime admission service, without a live external CLI.
13. an explicit deterministic fake driver proves fixed runtime environment,
    command-template, bounded-input, and declared-output admission; and
14. provider-local result conversion preserves every Process terminal category
    until the adapter makes an explicit domain decision.

## Non-Goals

This contract does not define container or remote drivers, arbitrary shell
execution, process retention, live Codex integration, migration of legacy
Docker/shell adapters, BPM/process orchestration, or an independent
process scheduler.

## Packaged SmWorkflow Scala tool recipes

A selected SmWorkflow CAR may opt in to fixed Scala tool recipes in its
assembly descriptor. The configuration value is a JSON array written as a
string.

```yaml
config:
  textus.subsystem.process-execution.packaged-scala-tools: '["metals-path-v1","scalafix-preview-path-v1"]'
```

CNCF checks the selected CAR and the canonical SmWorkflow component identity
and release before using its recipe declaration. It checks the opted-in recipes
and reads their resources under the same managed archive read pin.
The only accepted recipes are
listed below. CNCF reads the exact resources from `component/main.jar`.

| Recipe | Logical capability | Fixed bridge contract |
| --- | --- | --- |
| `metals-path-v1` | `sm-workflow-metals` | `META-INF/sm-workflow/sm-workflow-metals-bridge.py` receives `SM_WORKFLOW_METALS_SERVER` with the resolved absolute `metals` executable. |
| `scalafix-preview-path-v1` | `sm-workflow-scalafix-preview` | `META-INF/sm-workflow-runtime/sm-workflow-scala-tool-bridge.py` receives `--tool scalafix --scalafix-executable <absolute path>`. |

Discovery considers absolute directories from launch PATH and resolves the
fixed tool names and `python3` to actual executable files. For tool links the
resolved command must retain its basename. Python links may resolve to a
versioned Python 3 executable. It uses isolated
Python, a fixed program prefix, bounded stdin and the normal Process WorkArea.
The child environment is cleared and supplies only the absolute-directory
PATH and, for Metals, the fixed server location. Callers may submit bounded
stdin at the usual capability entry. They cannot supply arguments, WorkArea
directions or process artifact names for these recipes.

Explicit definitions win even when they have no grants. A file-based process
plan with a nonempty grant for the selected owner may retain its Git and SBT
registrations and receive the missing packaged recipes. A file plan without a
grant for that owner, including an empty grant, retains its denial. An
explicit empty recipe array disables discovery. A nonempty recipe array may
come only from the selected component CAR.

`PackagedScalaToolUnavailable.missingExecutable(conclusion)` recognizes a
configuration failure in `ProcessExecutionAdmission.resolveC` before
submission. The policy is `process.execution.packaged-scala-tool-executable`
and the reason is `not-on-path`. The observation includes the missing fixed
executable name. An existing invalid executable and a selected executable
which later disappears are configuration failures outside that matcher.
An explicit V8 program with an unavailable absolute executable still fails
runtime preflight. The packaged recipes never replace it. Authority refusals, invalid declarations and actual start,
exit and termination outcomes retain their normal contracts. PATH discovery
does not select a substitute process or decide whether the workflow can
continue.

## Home-approved programs from installed CARs

CNCF combines three inputs to admit a packaged process program.

- The selected provider's canonical `component-descriptor.json` declares
  `extensionBindings.processProgramExports`. Each named group contains
  `programsResource` and `executables`. The programs resource is a JSON array
  of process program definitions. Each executable slot names a bounded resource
  from the same pinned CAR's `component/main.jar`.
- The selected consumer's canonical descriptor declares
  `extensionBindings.processProgramImports`. Each import names an exact
  `provider` ComponentId, a `group`, and distinct requested `capabilities`.
  The importing ComponentId is the grant owner. Ambiguous component
  instances and development claims cannot acquire an automatic grant.
- The physical operator Home file under `~/.textus` supplies the structured
  `textus.subsystem.process-execution.packaged-programs` value. It is keyed
  by provider ComponentId and group. Each group has an explicit `enabled`
  boolean and optional `paths` and `environment` maps. Project, test Home
  and other launch-selected sources cannot grant or widen these settings.

In a program definition a whole-value executable reference selects a
provider executable slot. CNCF installs the bytes in an owner-only
temporary directory managed by the runtime SystemNode. Whole-value fixed
argument references select absolute executable paths from the Home
`paths` map. Environment references select the same named entry from
the Home `environment` map. Literal arguments, literals in the process
environment, the argument policy, and limits are set by the provider.
CNCF uses the ordinary program decoder and component-scoped execution
admission. Workspace and file permissions are independently admitted as
usual.

A matching existing host definition retains its grants and limits.
Home enablement can add missing capabilities without overriding existing
definitions. Home disablement removes only the importing component's
matching grants. Other components and workspace grants retain their
current plan. An unavailable optional program leaves unrelated programs
usable and reports its unavailable status at the importing capability.
