# Typed Scala tool execution

Status: implementation candidate for `P34-CNCF-SCALA-TOOL-DSL`. Executable
specifications describe the contract; real-tool qualification and normal
acceptance require the owning runtime's retained results.

Scala tool previews need the selected project's build model and source, while
the consumer retains responsibility for selecting a remedy and applying edits.
The typed operations bind an admitted physical workspace and an immutable
source/configuration snapshot. They execute in a fresh project mirror under
the ordinary Process Execution and UnitOfWork lifecycle.

## Public component operations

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

The consumer owns rule selection, edit admission/application, recompilation,
review and Phase progression. A tool proposal is not validation acceptance.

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
