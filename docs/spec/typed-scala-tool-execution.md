# Typed Scala tool execution

Status: implementation candidate for `P34-CNCF-SCALA-TOOL-WORKTREE-APPLY`. Executable
specifications describe the contract; real-tool qualification and normal
acceptance require the owning runtime's retained results.

Typed Scala tools bind the selected project's build model, actual workspace
and source version. The consumer selects an operation and its authorized Scala
paths. CNCF applies that selected operation in the admitted development
worktree and returns the observed filesystem effect. The consumer owns Compile
or TestCompile on those bytes and decides whether to adopt or restore them.

The separately granted preview operations continue to execute in confined
project mirrors. Their grants and packaged compatibility recipes confer no
worktree write authority.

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
