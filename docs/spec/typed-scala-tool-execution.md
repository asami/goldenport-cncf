# Typed Scala tool execution

Status: implementation candidate for `P34-CNCF-SCALA-TOOL-WORKTREE-APPLY`. Executable
specifications describe the contract; real-tool qualification and normal
acceptance require the owning runtime's retained results.

Typed Scala tools bind the selected project's build model, actual workspace
and source version. The consumer selects an operation and its authorized Scala
paths. CNCF applies that selected operation in the admitted development
worktree and returns the observed filesystem effect. The consumer owns Compile
or TestCompile on those bytes and decides whether to adopt or restore them.

The original separately granted preview operations execute in confined project
mirrors. The resolved-configuration Scalafmt preview uses a separately granted
read-only direct operation. Preview grants confer no worktree write authority.

## Read-only BSP source-to-target discovery

`P34-CNCF-BSP-TARGET-DISCOVERY` adds `ScalaToolOperation.BspTargetDiscovery`
(wire name `bsp-target-discovery`). It uses the existing admitted physical
workspace, profile, immutable candidate inventory and managed process dialogue.
It does not require a target display name. Construction is effect-free:

```scala
for {
  workspace <- scala_tool_bind(ScalaToolWorkspaceTarget(workspaceId, candidate))
  result <- scala_bsp_target_discovery_attempt(
    ScalaToolBspDiscoveryTarget(workspace, profile, source))
} yield result
```

The corresponding public UoW is
`UnitOfWorkOp.ScalaToolExecAttempt(target, ScalaToolOperation.BspTargetDiscovery)`.
Discovery requires a direct `ScalaToolBspDiscoveryTarget`; application wrappers
are rejected as `AdmissionRejected` before any process starts.
The non-attempt DSL is `scala_bsp_target_discovery`, returning
`ExecUowM[ScalaToolExecutionResult]`. Existing `ScalaToolExec` and
`ScalaToolExecAttempt` planning retains one external effect per operation;
no new generic command entrance or UoW interpreter is introduced.

An observed result's additive `targetDiscovery` field contains
`ScalaToolBspDiscoveryObservation`. Its target retains the candidate, profile,
physical workspace reference and input inventory digest. Its source carries
the normalized relative path, captured SHA-256 and canonical source URI.
`candidates` contains the authoritative BSP target URI, display name,
BSP `test` tag-derived source set, Scala version, compiler options and
classpath. Without compiler evidence, membership is checked against
`buildTarget/sources` for each live `workspace/buildTargets` identity.
Missing directory declarations supply no positive membership evidence.
With authoritative compiler evidence, the failing compilation's source list
establishes membership. CNCF matches the sbt build URI, project and
configuration from the BSP identifier and verifies the module base, source set,
Scala version, classes directory, compiler options and ordered classpath.
Discovery skips BSP source and resource tasks on that path, since sbt may
evaluate generators to answer them. It compares the original compiler inputs
again after BSP terminates and before applying a selected Metals edit.
Duplicate target identities, crossed source/options replies, malformed local
URIs and missing Scala metadata cannot construct a selected target. The
bounded operation queries at most 512 targets and at most 16,384 source
entries per reply, inside the existing total process I/O and time limits.

`Unique` retains one opaque `ScalaToolBspTargetSelection`. `Absent` and
`Ambiguous` preserve zero or multiple actual matches and have no selection.
`Unavailable`, `Stale`, `Failed`, `TimedOut` and `Unverified` preserve a
failed or incomplete observation without a usable selection. If the fixed
BSP connection is absent before any child starts, the attempt is
`DiscoveryNotStarted(observation, conclusion)`, with no fabricated native
process result. Ordinary workspace or capability rejection remains
`AdmissionRejected`; missing execution evidence remains uncertain.

Every actually observed child result remains in `processReceipts`, including
its termination, bounded stdout/stderr and elapsed time. Protocol failure is
separate from a real successful process exit. Discovery sends only BSP
initialize, build-target/source/output-path/scalac-options reads as applicable
and shutdown/exit. It
never sends compile, workspace edits or a Metals apply request. It uses the
real worktree and no inspection mirror, Python bridge or `sandbox-exec`.
Normal build initialization output remains subject to the existing omitted
generated directories and host-provisioned cache/environment contract; source
and build-input inventories must remain identical when discovery finishes.
A detected mutation yields `Stale` and invalidates the selection.

### Prepare sbt for automatic Metals selection

Metals writes its sbt meta-build files when it connects to the server named
`sbt`, even with an existing BSP descriptor. Use the typed preparation
operation before capturing compiler evidence on a cold worktree.

```scala
for {
  workspace <- scala_tool_bind(ScalaToolWorkspaceTarget(workspaceId, candidate))
  prepared <- metals_prepare(MetalsPreparationTarget(workspace, profile))
} yield prepared
```

Register a separate V10 `scalaToolPrograms` entry with operation
`metals-prepare` for the same tool workspace and profile as `metals-apply`.
Use the same provisioned Java launcher, absolute Metals classpath and
`scala.meta.metals.Main`, the same registered sbt BSP executable and arguments,
and the same environment. Supply a distinct capability and identity, grant
that capability to the actual component and retain its workspace Manage
grant. Preparation uses finite process limits and keeps JVM discovery home
private. The workspace supplies a literal `sbt.version` in
`project/build.properties`.

The installed Metals child sees a minimal sbt project in the managed WorkArea.
CNCF checks the generated `project/metals.sbt` and
`project/project/metals.sbt` and creates only missing fixed files. The result
contains the disposition, paths created with SHA-256, any newly created
directory, and the actual process receipt when a child ran. Use
`requiresFreshCompilerEvidence` to decide whether to bind the resulting
candidate and compile again. A differing existing file is reported before
real-worktree installation or an automatic Metals application. A warm repeat
through the same admitted runtime checks the existing files without launching
another setup child. A restarted runtime may verify the installed tool again
in scratch and still performs zero writes to matching project files.

Direct BSP target discovery is read-only with respect to these build inputs
and does not require a Metals preparation grant. An automatic Metals
application requires the setup files and verifies their content before starting
the worktree Metals child. A cold application reports
`metals-sbt-meta-build-preparation-required`. Invoke the preparation operation
through its separate capability and capture fresh compiler evidence before
selecting a Quick Fix.

A unique selection can be passed to the existing independently granted Metals
application without rebuilding a target name from compiler directory paths:

```scala
val selected: ScalaToolBspTargetSelection = discovery.selection.get
val toolC = selected.metalsTargetC(diagnostic)
// After lifting toolC through the caller's normal Consequence composition:
val application = ScalaToolApplyTarget(tool, Vector(source), actionTitle)
// metals_apply_attempt(application)
```

`metalsTargetC` rechecks the exact source/build inventory. Metals admission
checks the same physical binding and candidate again. Before Metals starts,
the BSP source membership, target URI/display name/source set, Scala version,
options, classpath and canonical source URI are freshly compared to the
runtime-created selection. A changed target, build input, source or crossed
worktree refuses before any edit. A successful discovery does not grant
Metals application or replace the consumer's failed Compile/TestCompile
receipt. The original target constructors and preview result constructor,
extractor and copy shape remain available.

### Input evidence on direct tools

Direct Metals and Scalafix results expose `directInputEvidence` separately
from `effectReceipt`. It retains the pre-edit workspace/candidate label,
canonical physical root, full captured input digest, source path/SHA-256/URI
and the BSP-observed target URI/display name, source set, Scala version,
compiler options and classpath. The original `ScalaToolProjectEvidence` and
four-field `ScalaToolExecutionResult` constructor, extractor and copy shape
remain unchanged. The additive evidence getter is empty for legacy previews
and tools that did not observe a source-to-target association.

For Scalafix, `directInputEvidence.scalafix` is populated after the CLI rule
invocation yields a native result other than `NotStarted` or `LaunchFailed`.
It retains that exact termination, including nonzero, timeout, cancellation
and unconfirmed termination; it does not assert successful termination.
It records the selected rule, effective dialect inputs (`scalaVersion` and
ordered `compilerOptions`, including source-dialect overrides), the classpath
actually passed, and any verified SemanticDB path/digest, target root,
document URI and pre-edit source MD5. Syntactic rules do not claim SemanticDB
or a semantic classpath. Stale or malformed SemanticDB refuses before the
rule process and supplies no successful semantic-input claim. BSP association
alone does not claim that a rule ran or that its changes were accepted.

### Minimum V10 registration

Add a separate entry to the existing `scalaToolPrograms`, plus its own actual
component process grant and that component's existing `Manage` grant for the
workspace. Reuse the provisioned fixed BSP executable/arguments/environment
from the corresponding Metals registration. A Metals grant alone does not
authorize discovery, and discovery never authorizes application. For example,
with the executable paths replaced by the host's real provisioned identities:

```json
{
  "target": "repository",
  "profile": "local",
  "operation": "bsp-target-discovery",
  "capability": "scala-bsp-target-discovery",
  "identity": "repository-bsp-target-discovery",
  "toolExecutable": "/absolute/provisioned/bsp-executable",
  "toolArguments": ["fixed-bsp-argument"],
  "bspExecutable": "/absolute/provisioned/bsp-executable",
  "bspArguments": ["fixed-bsp-argument"],
  "rules": [],
  "writableCaches": [],
  "limits": {
    "launchTimeoutMillis": 10000,
    "executionTimeoutMillis": 180000,
    "terminationGraceMillis": 5000,
    "stdoutBytes": 8388608,
    "stderrBytes": 8388608,
    "stdinBytes": 1048576,
    "argumentCount": 128,
    "argumentBytes": 131072,
    "artifactCount": 16,
    "artifactBytes": 1048576,
    "workAreaBytes": 8388608
  },
  "environment": {"PATH": "/host/provisioned/bin:/usr/bin:/bin"}
}
```

The single regular `.bsp/*.json` connection in that workspace must declare
exactly the same fixed executable and argv and supported Scala/Java languages.
The deprecated `pythonExecutable` and `sandboxExecutable` fields may be omitted
for discovery, as for direct application. Generic Process admission remains
unavailable for these tagged definitions. A missing fixed BSP identity,
unknown process grant, wrong component owner or insufficient workspace grant
is rejected by the normal host admission.

### Executable qualification

`ScalaToolExecutionSpec`, `ScalaToolExecutionDslSpec` and
`RuntimeProcessExecutionPlanCodecSpec` describe source selection, distinct
capabilities, real JVM fixture dialogue, unavailable/absent/ambiguous/stale
outcomes and crossed/malformed evidence. These fixture servers are not real
BSP product qualification.

The explicitly selected `ScalaToolBspDiscoveryLiveSpec` takes an absolute
`CNCF_SCALA_TOOL_BSP_FIXTURE` manifest containing `plan`, `component`,
`workspaceIds` (two distinct worktrees), `profile`, `staleBuildInput` and
`cases`. Each case contains `source`, `disposition` and optionally
`targetCount`; a `Unique` case also contains `displayName`, `sourceSet`
(`Main` or `Test`) and `scalaVersionPrefix`. Supply at least six cases:
Scala 2 main/test, Scala 3 main/test, a source shared by multiple targets and
an unbound Scala source. The normal V10 plan must independently grant
discovery and MetalsApply for both workspaces. Both actual Git worktrees must
be below this checkout's `target/` and contain `.cncf-scala-tool-fixture` with
`CNCF-P34-HARMLESS`. The test retains raw process captures, source/target
metadata and code origin under `target/scala-tool-bsp-live-spec/*/evidence.json`.
It changes only the disposable fixture's declared build input temporarily to
exercise stale selection, restores its exact bytes in `finally`, and verifies
both inventories. It also checks that a target selection crossed between
worktrees cannot start Metals or authorize an edit. The owning runtime must
retain real execution, validation, independent review, commit and artifact
publication evidence before accepting this delivery.

## Incomplete execution and effect evidence

Use the application `_attempt` operations when retaining uncertain effects.
`ScalaToolExecutionAttempt.UncertainEffects` carries the runtime-owned incomplete
`effectReceipt`, the conclusion and only genuinely observed `processReceipts`.
In particular, an invoked first process with no terminal evidence has an empty
process-receipt vector; it is never represented as a synthetic terminal result.
The non-attempt result API remains a failure when no native result is available.

An incomplete inventory still records individually observable modifications and
deletions using the same unified delta and original bytes as complete capture.
`effectReceipt.unobservedFiles` retains known preimages whose current state
could not be read. Such entries do not assert deletion. An incomplete receipt
refuses restoration, preserving the actual source for caller disposition.

Metals deduplicates completely JSON-equal diagnostic entries only inside the
same already selected URI/version publication. Distinct complete diagnostics
remain ambiguous, even if both match the requested subset of fields. This does
not merge publications, relax BSP connection checks or authorize generated
project configuration changes outside the selected source paths.

## Resolved effective Scalafmt configuration

`ScalafmtResolvedConfiguration.createC(workspace, files, utf8Bytes)` accepts the
consumer's final effective configuration. It preserves the exact nonempty
UTF-8 bytes, up to 65,536 bytes, their SHA-256 and the required engine version.
The opaque value is bound to the same in-process physical workspace reference,
retained candidate and ordered selected source hashes. A different checkout,
new candidate reference, changed source inventory or crossed file selection
refuses before a tool can mutate source. It accepts a fully resolved HOCON
object with one pinned engine version; includes and every unresolved
substitution, including optional environment substitutions, are rejected.
The component supplies resolved settings rather than an external configuration
path. The original four-field `ScalafmtPreviewTarget` constructor, extractor,
copy and workspace-file configuration contract remain available.

Construct the effective target from the same bound reference and file vector:

```scala
val files = Vector(source, excludedControl)
val configurationC = ScalafmtResolvedConfiguration.createC(
  reference, files, effectiveConfiguration.getBytes(java.nio.charset.StandardCharsets.UTF_8).toVector)
val targetC = configurationC.map(configuration =>
  ScalafmtEffectivePreviewTarget(reference, profile, files, configuration))
// In a Behavior, after admitting targetC:
scalafmt_preview(target)           // read-only resolved configuration overload
scalafmt_preview_attempt(target)
scalafmt_apply(ScalaToolApplyTarget(target, files))
scalafmt_apply_attempt(ScalaToolApplyTarget(target, files))
```

The new overload selects `ScalaToolOperation.ScalafmtEffectivePreview`, wire
name `scalafmt-effective-preview`. Declare that operation separately in the
ordinary V10 `scalaToolPrograms` array, with the admitted workspace/profile,
fixed official Scalafmt CLI executable and arguments, finite limits and an
exact component capability grant. `Manage` remains required for the same
workspace. Its declaration needs no Python, sandbox or BSP executable.
`scalafmt-apply` is the distinct write operation and requires its own existing
declaration/grant; neither grant substitutes for the other. An application
wrapper is rejected by the read-only operation before the driver starts.
For example, provision the same real CLI used by application as follows:

```json
{
  "target": "candidate",
  "profile": "managed",
  "operation": "scalafmt-effective-preview",
  "capability": "candidate-scalafmt-effective-preview",
  "identity": "candidate-scalafmt-effective-preview",
  "toolExecutable": "/absolute/provisioned/java",
  "toolArguments": ["-cp", "/absolute/provisioned/scalafmt-cli-classpath", "org.scalafmt.cli.Cli"],
  "bspExecutable": null,
  "bspArguments": [],
  "rules": [],
  "writableCaches": [],
  "environment": {},
  "limits": { "launchTimeoutMillis": 5000, "executionTimeoutMillis": 60000,
    "terminationGraceMillis": 2000, "stdinBytes": 1048576, "stdoutBytes": 4194304,
    "stderrBytes": 4194304, "artifactCount": 32, "artifactBytes": 4194304,
    "argumentCount": 128, "argumentBytes": 131072, "workAreaBytes": 8388608 }
}
```

Use the host codec's existing limit field names and component `grants` together
with its workspace declaration. The new operation is read-only CLI execution,
not the legacy Java source-launcher preview recipe; keep legacy declarations
for their existing callers. The CLI version invocation must report the same
engine pinned by the effective bytes before configuration materialization or
formatting begins. A mismatch returns `Unavailable` with the actual version
receipt and configuration digest and does not invoke source formatting.

CNCF materializes the exact effective bytes into a fresh execution-owned
configuration file outside the candidate. It rechecks its digest before each
managed invocation and removes it after confirmed termination. Unconfirmed or
unobserved termination retains that input for the potentially running child;
it never deletes the child's input early. Project configuration bytes are
preserved. Each CLI receives the real absolute source path with the real
worktree as its current directory, so project filters and per-path overrides
observe that project path. Preview uses only `--stdout`; it captures every
selected file before any application write. An excluded file, unchanged file,
parse error and changed proposal have separate file dispositions. A parse
error prevents the write phase for the whole selected vector.

`target.configuration` retains exact effective bytes and preimages;
`observation.engineVersion` and `configurationSha256` retain the engine and
input digest, including attributable failure paths. `processReceipts` retains
the actual version and each format/write invocation with native termination,
captures and elapsed time. Preview has no `effectReceipt`. Application uses
the existing disk-observed receipt, exact original bytes, unified diff and
postimage hash; failures and interruption still preserve partial or incomplete
effects. The consumer captures a fresh workspace and configuration after
adopting edits. Reusing the old source preimages refuses; a fresh second pass
can distinguish unchanged from excluded without applying another change.

`ScalaToolExecutionSpec` specifies bounded parsing, exact-byte retention,
source/candidate binding and legacy target shape. `ScalaToolExecutionDslSpec`
specifies separate direct grants, wrapper rejection before a driver start,
version mismatch, crossed workspaces, actual effect preservation and stale
input refusal. Its explicit real-tool case reads
`target/scala-tool-scalafmt-effective-live/fixture.json` only when that manifest
is provisioned. The manifest names an ordinary plan, component/profile and two
marked disposable physical worktrees under `target`, source controls and
exact effective and mismatching configuration strings. That case requires
actual nonempty preview/application, an excluded control, a six-space path
override, a clean second pass and a real parse failure; absent provisioning
does not register the live case or report a real-tool success. Its retained
evidence keeps the test code origin and independently records the loaded
`ScalafmtResolvedConfiguration` product code source and class-byte SHA-256.
The owning runtime retains actual qualification results independently of this
contract.

## Direct worktree application

The application contract uses explicit `metals-apply`, `scalafix-apply` and
`scalafmt-apply` operations in the existing V10 `scalaToolPrograms` array.
Each requires its own component process capability grant and the same actual
component's `Manage` workspace grant. A preview declaration never matches an
application operation. Tagged definitions remain inaccessible to generic
Process execution. The ordinary host codec performs these checks.

Use `ScalaToolApplyTarget(tool, authorizedPaths, actionTitle)` to wrap the
existing typed tool target. `authorizedPaths` is a nonempty, distinct bounded
vector of captured regular Scala files. Scalafix admits exactly its selected
source; Scalafmt admits exactly its selected files. Metals permits edits only
to these paths. Its optional `actionTitle` selects an exact action title; a
missing title is usable only when there is one applicable action. Ambiguity
returns the diagnostic and available actions without applying any of them.

The public DSL and UoW operations are:

```scala
metals_apply(application)          // ScalaToolOperation.MetalsApply
scalafix_apply(application)        // ScalaToolOperation.ScalafixApply
scalafmt_apply(application)        // ScalaToolOperation.ScalafmtApply
// ExecUowM[ScalaToolExecutionResult], with corresponding _attempt methods
scala_tool_restore(effectReceipt)  // ExecUowM[ScalaToolRestorationResult]
```

All three use `UnitOfWorkOp.ScalaToolExec` / `ScalaToolExecAttempt` with an
explicit application operation. Restoration is the separate
`UnitOfWorkOp.ScalaToolRestore`. Construction performs no effect. For example:

```scala
for {
  reference <- scala_tool_bind(ScalaToolWorkspaceTarget(workspaceId, candidate))
  result <- metals_apply(ScalaToolApplyTarget(
    MetalsCodeActionsTarget(reference, profile,
      ScalaToolProjectSelection(source, targetName, ScalaToolSourceSet.Main), diagnostic),
    Vector(source), actionTitle = Some("Import 'scala.concurrent.Future'")))
} yield result
```

The root and inventory are rechecked at admission and immediately before the
managed process starts. A crossed or reconstructed binding, stale source
snapshot or malformed diagnostic refuses before the write operation launches.
Metals waits for a current matching published diagnostic, verifies its target
and source association, and applies only a single selected text-edit action to
the matching preimages. It never executes an action command. UTF-16 positions,
overlap checks and document version checks remain enforced. Scalafix invokes
the explicitly admitted rule in write mode with the observed compiler binary
version, options and required current SemanticDB. SemanticDB MD5 is field 11
of the real TextDocument schema. Scalafmt obtains the engine result with
project filters and per-path configuration and writes only eligible changes.

Application launches the provisioned tools directly through the existing JVM
Process Execution driver in the admitted worktree. It requires no Python,
source mirror, wrapper launcher or `sandbox-exec`. `pythonExecutable` and
`sandboxExecutable` are optional deprecated application fields; old declarations
remain readable, and these fields never select or inspect an application
executable. Preview declarations retain their existing bridge and confinement.
Tools and BSP retain fixed host-provisioned identities, finite limits and the
host environment. sbt owns its internal socket placement and cleanup. The DSL
does not set IPC directories or JVM temporary-directory options. Normal project
outputs may appear under the existing omitted generated roots; this route does
not provide an OS sandbox around trusted project initialization.

Metals and BSP use the common bounded process dialogue. The generic driver
exchanges bytes with each same live process; the Scala tool consumer owns
LSP/BSP framing, notifications, target/source association and action selection.
A sole regular `.bsp` connection with exactly the admitted BSP argv must be
provisioned before the workspace snapshot is bound. Foreign, linked or
ambiguous connections refuse. The operation never creates a hidden connection
or clears existing metadata. Source association compares canonical local paths,
rejecting malformed, foreign and linked source URIs. A primary protocol refusal
remains distinct from subsequent shutdown failure.

After `build-connect`, an empty valid Metals target list can represent pending
asynchronous readiness. The same child is queried at most 240 times, with
250 ms between empty replies, within its existing process deadline. A malformed
or duplicate list, or a nonempty list missing the selected BSP-verified target,
refuses immediately. Readiness polling neither reconnects nor replaces the
child, and timeout keeps the actual driver termination and cleanup evidence.

Scalafix runs its official CLI with the selected rule and source and the
observed BSP compiler version/options, classpath and current SemanticDB. Its
version invocation and actual rule invocation retain separate process receipts.
Scalafmt uses its official CLI main, explicitly provisioned by the host. A
read-only `--stdout` invocation for each selected file applies the real project
filters and path settings. Exact official exclusion and attributable parse
error output are distinguished from successful formatted bytes. Changed bytes
are then written by one ordinary CLI invocation and compared with those
outputs. Unchanged bytes alone never establish exclusion. Engine attribution
currently requires captured HOCON to pin the verified CLI engine version;
includes, external substitutions and a differing nested/dynamic version refuse
pending additional evidence. Ordinary path-specific formatting settings remain
owned by Scalafmt. A version string from another dynamic engine is not inferred.

Root shared instruction links `AGENT.md`, `AGENTS.md` and `RULE.md` are skipped
only when their link text is the conventional `ai/directive/core/...` target.
Their targets are never followed or supplied as tool source input. Other
source links remain rejected. Existing candidate guards retain their meaning;
an immutable candidate guard that rejects changed source is not relaxed by
this API. The candidate label itself remains consumer-supplied provenance.

`ScalaToolExecutionResult.effectReceipt` retains an opaque runtime-owned
receipt for application operations. Each changed path has exact original
bytes, original SHA-256, a full-file unified diff with a hunk, and its observed
post-application SHA-256. The receipt is collected from disk independently of
the tool's claim and retained even when terminal evidence reports failure,
timeout or interruption. Out-of-scope deltas, incomplete inventory and
unconfirmed termination mark it incomplete. The process receipt preserves the
actual direct process termination, captures and elapsed time.
`processReceipts` retains every BSP, version, read-only selection and write
process separately. `protocolFailure` preserves protocol and cleanup conclusions
without changing a native process result into a synthesized tool receipt.
A tool's proposed output must correspond to the observed postimage before
its successful application observation is admitted. An empty result has no
observed source changes.

Restoration requires the same current physical binding, component `Manage`
grant and original tool's application capability. It prechecks all recorded
postimage hashes before any write. A mismatch returns `Conflict` and preserves
later edits; incomplete evidence returns `Uncertain`. During restoration each
regular file is opened without following a link and its identity and current
hash are checked again before restoring the original bytes. Readback verifies
the restored hash. Partial restoration and uncertainty remain explicit. There
is no automatic rollback. The opaque receipt and workspace reference are
in-process objects; a reconstructed context cannot substitute a newly forged
receipt or acquire write authority from serialized preview evidence.

`ScalaToolApplicationLiveSpec` is an explicitly selected Slow suite using
`CNCF_SCALA_TOOL_APPLY_FIXTURE`. It retains separate Metals, Scalafix and
Scalafmt milestones under `target/scala-tool-apply-live-spec/`, with ordinary
V10 admission, actual captures, original bytes, diffs, hashes and restoration
results. The fixture contains the existing live-preview fields plus
`semanticSource`, semantic diagnostic fields and `semanticDb`; optional
`metalsActionTitle` selects an exact title. Both roots must be marked harmless
Git worktrees beneath `target/`. Authored specifications are not live execution
or acceptance evidence.

## Preview component operations

`Behavior` and `ActionCall` expose these protected DSL methods:

```scala
scala_tool_bind(ScalaToolWorkspaceTarget(workspaceId, candidate))
  // ExecUowM[ScalaToolWorkspaceReference]
metals_code_actions(MetalsCodeActionsTarget(reference, profile, selection, diagnostic))
scalafix_preview(ScalafixPreviewTarget(reference, profile, selection, diagnostic, rule, semanticDb))
scalafmt_preview(ScalafmtPreviewTarget(reference, profile, files, configuration))
  // ExecUowM[ScalaToolExecutionResult]
```

Each execution also has an `_attempt` variant returning
`ScalaToolExecutionAttempt`: `Observed`, `AdmissionRejected`, or `Uncertain`.
The ordinary method returns its actual `Consequence`. Preparation failure and
uncertain execution do not create a successful process receipt or authorize
replay. Construction of any DSL program performs no tool effect.

`ScalaToolProjectSelection` contains a normalized workspace-relative source,
an exact BSP target display name, and `ScalaToolSourceSet.Main` or `Test`.
`ScalaToolDiagnostic` contains the original diagnostic's UTF-16 range, message,
optional code and severity. A compiler diagnostic remains input evidence; it
is never itself a tool failure or proof that an action is available.

```scala
for {
  reference <- scala_tool_bind(ScalaToolWorkspaceTarget(workspace, retainedCandidateIdentity))
  attempt <- metals_code_actions_attempt(MetalsCodeActionsTarget(reference, "local",
    ScalaToolProjectSelection(source, "application", ScalaToolSourceSet.Main), diagnostic))
} yield attempt
```

The reference is opaque, in-process data. It contains the actual admitted
`WorkspaceBinding`, canonical source inventory and content digest. A reference
from another checkout, another reconstructed binding, or an earlier source
snapshot refuses even when its logical workspace ID or source bytes coincide.
After context reconstruction, bind the already-admitted candidate again and
compare the retained digest before using a newly obtained reference.

The `candidate` string is the consumer's retained identity label. This API does
not turn that label into a verified Git commit. Existing candidate-bound
workspace guards are rechecked, including observation-only versus validation
admission. A plain workspace plus a label establishes physical binding and
snapshot content only. A consumer requiring commit-specific proof must supply
its existing authenticated candidate context and retained Git observations;
the API does not synthesize a materialization receipt or Git observation.

## Host admission and confinement

Opt into `cncf.runtime-process-execution.v10`. It retains the complete V9 fields
and adds a required `scalaToolPrograms` array. Older schema encodings and the
existing packaged `sm-workflow-metals` and `sm-workflow-scalafix-preview`
compatibility recipes retain their meanings. Packaged recipes do not acquire
workspace-bound tool authority.

Each `scalaToolPrograms` entry has exactly these fields:

| Field | Meaning |
| --- | --- |
| `target`, `profile`, `operation` | Logical workspace, profile and one of `metals-code-actions`, `scalafix-preview`, `scalafmt-preview` |
| `capability`, `identity` | Independent process capability and safe program identity |
| `pythonExecutable`, `sandboxExecutable` | Provisioned Python 3 and supported confinement executable |
| `toolExecutable`, `toolArguments` | Provisioned tool and complete host-fixed launch prefix |
| `bspExecutable`, `bspArguments` | Provisioned BSP server and complete fixed prefix; nullable executable for formatting |
| `rules` | Array of `{ "identity": "RuleName", "semantic": true/false }`; only an explicit rule may run |
| `writableCaches` | Existing canonical cache directories outside every admitted workspace |
| `limits`, `environment` | Ordinary finite process limits and fixed host environment |

The actual component owner needs an explicit process grant for that operation
and its own `Manage` grant for the same workspace. Root registration or a grant
for SBT, Git, another tool, or another component supplies no tool authority.
Generic `ProcessExec`, `admitC` and `resolveC` cannot invoke tagged Scala tools.
Candidate validation rebinding retains existing tool declarations; read-only
candidate observation does not acquire them.

### Shared host Java

In a `cncf.runtime-process-execution.v11` plan, opt a typed `sbtPrograms`
entry into shared Java with `"useHostJava": true`. Use the exact string
`"host-java"` for each direct-operation JVM `toolExecutable` or `bspExecutable` that
should use the same selection. For direct Metals, set both executable
fields. For a JVM-based read-only BSP discovery declaration, set both fields
to the same selector and use the registered BSP arguments in both entries.
Keep shell launchers and other provisioned executable paths literal.

Set `textus.subsystem.process-execution.java-home` in the selected host's
file configuration to override its effective `JAVA_HOME`. Both name a JDK
home and may name a stable installation symlink. CNCF validates the home
and its executable `bin/java` when admitting the plan. An explicit invalid
property is a configuration error even if `JAVA_HOME` is valid. The opted-in
sbt launcher receives the fixed `-java-home` argument and the resolved
`JAVA_HOME` and `JAVACMD` environment. The opted-in launcher must support this
standard option. Registered JVM tools use the same executable and home with their existing fixed
arguments. A plan with only literal registrations keeps its existing
executables and environment.

The BSP connection descriptor must still use the exact registered argument
vector and languages. For a `"host-java"` BSP declaration, its absolute argv
executable can use the alias from the selected host setting when it resolves
to the same Java executable. If a
routine JDK update leaves a descriptor naming an old installation, regenerate
it using the selected home before retrying discovery or Metals. An executable
from another installation or a different argument vector is rejected before
the Scala tool operates on the workspace.

The first supported platform uses `/usr/bin/sandbox-exec` on Darwin. The fixed
adapter and every child run with network denied and filesystem writes denied
except the fresh WorkArea and explicit cache roots. The admitted original
workspace is explicitly denied writes. Cache aliases overlapping any admitted
workspace refuse. Provision tools, BSP launcher, dependencies, compiler and
engine caches locally before selecting the operation. Missing confinement or
executables fails preparation; there is no weaker fallback. This implementation
does not claim portable confinement on other operating systems.

For Metals, a normal Java provision can use `toolArguments` containing the
fixed classpath and `scala.meta.metals.Main`. The adapter writes one `.bsp`
connection inside the mirror, containing only the provisioned BSP command. It
uses the inspected Metals 1.5.3 `build-connect` and `list-build-targets`
commands; it does not execute a caller command or a build-import prompt.
The selected tool version and BSP behavior still require real qualification.

For Scalafix, provide its ordinary CLI launch prefix. For Scalafmt, provide a
JDK with source-file launching and the engine's full fixed classpath as the
prefix, without a CLI main class. The runtime adds its fixed Java adapter,
which uses `org.scalafmt.interfaces.Scalafmt` and `ScalafmtSession`. Those API
signatures were inspected in the cached 3.8.6 interfaces JAR. The engine
resolves the effective configuration and per-path overrides and reports the
actual parsed engine version. Dynamic engine resolution remains local-only.

## Snapshot and write boundary

Binding captures at most 16,384 regular files and 64 MiB of input. Traversal
prunes `.git`, `target`, `.metals`, `.bloop` and `.scala-build` at any depth.
Other symlinks and nonregular inputs refuse. Reads use bounded channels with
`NOFOLLOW_LINKS`, recheck physical root/file identity and reject observed
changes. The snapshot digest includes every retained path and content digest,
including project definitions, formatter configuration and local includes.
Source is checked before preparation, immediately before launch, and after
completion. It is copied as new files, never hardlinked to the candidate.

The mirror is a build initialization and preview area; tools may write build
products, indexes and temporary files there. Explicit caches may persist
outside it. Mirrors are closed by the UoW after receipt collection. The bridge
owns bounded child process groups for tool/BSP shutdown, while the ordinary
driver owns wrapper timeout, cancellation, capture and terminal observation.
The adapter supplies a WorkArea-local Java temporary directory. It admits no
network bootstrap or external service.

Unsupported project layouts fail closed: source metadata outside the mirror,
source symlinks, unavailable BSP target/source association, and required inputs
omitted by the snapshot contract cannot establish a preview. A repository
depending on sibling source trees or pre-generated Bloop configuration needs a
separately supported snapshot layout. The sandbox prevents absolute-path
writes back to original source even if trusted project initialization attempts
them; merely declining an LSP edit is not the write boundary.

## Operation evidence

`ScalaToolExecutionResult` always keeps the actual `ProcessExecutionResult`:
termination, complete bounded captures, elapsed time and safe program identity.
An operation observation has a separate disposition: `Proposed`, `Empty`,
`Unavailable`, `Ineligible`, `TimedOut`, `Failed` or `Unverified`.
The internal protocol timeout is `TimedOut`; a driver timeout/cancellation or
unconfirmed termination remains visible as its original process termination.
Incomplete, duplicated, malformed or crossed evidence is unverified and never
becomes an empty successful preview.

Metals first queries the provisioned BSP for the exact target, source-set tags,
source membership, Scala version, scalac options and classpath. It then
connects Metals to that mirror's sole provisioned BSP and confirms the selected
target appears in Metals before requesting actions. Results preserve actual
mirror root/target/source URIs and the verified mapping to the original source
URI as separate fields. A mirror URI is never presented as an observed
original-worktree BSP URI. Only bounded text edits to captured Scala files are
returned, with original source digests. Invalid UTF-16 ranges, overlapping or
duplicated edits, resource operations and foreign URIs refuse. Command-only
actions are unavailable; the adapter never executes action commands or applies
workspace edits.

Scalafix receives exactly one host-admitted rule selected for the diagnostic.
It records the actual version, rule and BSP dialect/classpath evidence.
The invocation keeps the BSP compiler binary version in `--scala-version` and
passes every observed compiler option, in order, as a separate
`--scalac-options=<value>`. Source dialect options such as Scala 2's
`-Xsource:3` therefore remain distinct from the compiler binary version.
Semantic rules require an explicitly selected workspace-relative SemanticDB
file and digest. The adapter parses its protobuf document identity and checks
the source text/MD5 against the current captured source; missing, duplicated,
crossed, malformed or stale data cannot yield a proposal. The tool's stdout
preview is returned separately from the unchanged candidate source.

Scalafmt receives only the selected distinct Scala files and a captured
configuration path. The engine's `matchesProjectFilters` distinguishes an
excluded file from an unchanged one; `formatOrError` preserves parse failures.
The reporter retains diagnostics on bounded stderr without throwing before
`formatOrError` can return its per-file error. A session/configuration failure
remains a formatter engine failure with no per-file preview.
Each eligible change returns proposed text and the original digest. Results
retain the exact configuration digest, selected path (for overrides) and actual
parsed engine version. Git-only formatter filtering is ineligible because the
mirror does not claim original Git state. Effective configuration bytes and
their includes remain in the retained source snapshot; the consumer must keep
that input evidence alongside the observation.

For preview operations, the consumer owns rule selection, edit admission and
application. For both routes it owns recompilation, review and Phase
progression. A tool observation is not validation acceptance.

## Executable specifications and live qualification

`ScalaToolExecutionSpec` covers bounded snapshots, root/source drift,
non-following reads and strict result attribution, including property-based
foreign-digest rejection. `ScalaToolExecutionDslSpec` uses harmless real local
fixture processes through the ordinary V10 codec, typed UoW and local driver.
It covers main/test, distinct physical checkouts, OS-denied original writes,
per-tool grants, generic-route rejection, empty/unavailable outcomes and
formatter changed/excluded controls. Fixture processes are not Metals,
Scalafix, Scalafmt or real Git-worktree qualification.

`ScalaToolExecutionLiveSpec` uses ScalaTest `Slow`, which the ordinary FULL
route excludes while the existing named TestOnly route admits it. Select the
suite explicitly with TestOnly and
`CNCF_SCALA_TOOL_LIVE_FIXTURE` naming an absolute JSON file. The file contains
`plan` (absolute V10 JSON plan), `component`, `profile`, two `workspaceIds`,
`mainSource`, `mainTarget`, `testSource`, `testTarget`, `diagnosticLine`,
`diagnosticStart`, `diagnosticEnd`, `diagnosticMessage`, optional
`diagnosticCode`, `scalafixRule`, optional `semanticDb` (`path`, `sha256`),
`formatEligible`, `formatExcluded`, `formatMalformed`, `formatterConfig` and
`invalidFormatterConfig`. The malformed source must be an eligible Scala file;
the invalid configuration must fail session creation independently of source
parsing. The named suite fails with a prerequisite message when the fixture
variable is missing; missing input does not register a zero-test success.
Prepare both harmless projects beneath the producer's `target/`, each marked
by `.cncf-scala-tool-fixture` containing `CNCF-P34-HARMLESS`, with all local
dependencies, provisioned real tools, BSP prerequisites and any current
SemanticDB available. Use suitable diagnostics for real nonempty proposals.
The spec does not mutate host configuration or install tools. It records every
actual receipt, bounded raw captures and origin under
`target/scala-tool-live-spec/run-*/evidence.json`, including failures collected
before an assertion stops qualification.
Qualification includes a real malformed-source parse-error observation and a
separate configuration/engine failure. Retain the actual nonzero executed
test count and the receipts before claiming real-engine qualification.

Neither authored specs nor tool availability is execution evidence. The owner
must retain the actual selected checks, independent review, accepted source
revision and normal consumer artifact selection before reporting delivery.
