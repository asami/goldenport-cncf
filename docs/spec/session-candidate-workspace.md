# Session candidate workspace

This contract describes the managed candidate workspace and its typed execution binding.

The host must explicitly designate a managed parent workspace and an eligible
candidate alias for the actual component. Both require the component's Manage
grant. The parent is an existing admitted directory; it is not inferred from a
repository path. The alias's existing typed process declarations and grants are
the ceiling on candidate execution. Missing policy or grants is a setup error.

The runtime provisions a deterministic child identified by the actual component,
Session and candidate. Creation is exclusive. An already occupied child is not
adopted by provision. Reacquisition requires the runtime's retained typed
candidate reference and known effect state; an unavailable, foreign, occupied,
or unknown selection fails closed. Neither provision nor reacquisition removes
or resets a directory. The runtime owns the association and effect history.

The result supplies a candidate-scoped execution context and opaque reference.
The returned candidate and observation contexts are self-bound to their native
Action/UnitOfWork interpreter for ordinary `ProcedureActionCall.execute_program`
usage. They use the existing synchronous framework Action binding, retaining
lifecycle facilities and sharing execution metadata with the owning context.
The caller uses the returned context directly and must not construct an
application UnitOfWork or interpreter to make it usable.
That context retains the original source workspace binding and substitutes only
the eligible candidate alias. Its typed process definitions use the same alias
binding while preserving the original capabilities, grants, arguments, limits,
and environment. Materialization selects the candidate alias as destination;
the ordinary typed SBT target selects the same alias in the same scoped context.
Ordinary unscoped calls and existing public target constructors retain their
existing behavior. No raw process command or new execution authority is exposed.

## Runtime sequence

The host configures the V7 `sessionCandidateWorkspaces` entry with `componentId`,
`parent`, and `alias`, alongside existing workspace bindings, Manage grants, and
typed Git and SBT definitions and grants for the relevant aliases. The parent
must be separate from the source. A missing parent, policy, grant, or typed
program remains a concrete host setup requirement; no permission is inferred.

The owning runtime interprets `UnitOfWorkOp.SessionCandidatePrepare(source,
parent, alias, session, candidate)` as an external effect and retains the returned
reference record and effect state in its existing canonical Session/candidate
state. The resulting context is used with the existing typed Git materialization
operation and typed SBT operation targeted to `alias`. The source remains bound
to its original workspace.

After reconstructing a reference with `SessionCandidateWorkspaceReference.fromRecordC`,
the runtime calls `reacquireC(context, reference, expectedRecord, state)` using
the independently retained expected logical selection and known effect state.
For a materialized candidate it first uses `observationContextC(context, reference,
expectedRecord)` for the host-granted typed Git Root and Head observations, and
supplies those results with the retained materialization result. Unknown effect
state, a mismatched selection, an occupied supposedly empty directory, or failed
Git evidence is refused. The record is data, not authentication or proof that an
effect occurred: the trusted owning runtime is responsible for the canonical
association and truthful retained effect history. No directory is removed or reset.

## Recovery from observation

When the original materialization result is unavailable, the owning runtime may
pass its admitted reference and independently retained expected record, commit
and tree to `observeMaterializedC`. It receives a
`SessionCandidateWorkspaceObservation(record, commit, tree)` only if the
checkout matches. This observation describes the checkout at the time of the
read. It does not establish the outcome of the original materialization.

The host explicitly grants `root`, `repository-directories`, and `worktrees`
on the source. On the alias it grants `root`, `repository-directories`, `head`,
`tree`, `candidate-index-links`, `candidate-index-changes`, `candidate-filters`,
and `candidate-status`. `repository-directories` and the four `candidate-*`
operations use individual `gitPrograms` declarations and grants. Their captures
must fit the host's configured limits, including an index entry for each
tracked path. Existing repository-family grants keep their original operations.
An existing source `gitRepositories` family can coexist with separately
declared and granted `repository-directories` and `candidate-index-changes`
on the same logical workspace. The family still supplies only its original
operations, including `root` and `worktrees`.

The read-only observation checks that the candidate is a registered detached
worktree sharing the admitted source's Git common directory. The checkout's
`.git` marker and the individual Git directory's backlink must agree. It checks
HEAD and tree and compares the index to the retained tree with optional locks
and lazy object fetching disabled. It rejects split-index backing files before
reading the index, assume-unchanged and skip-worktree flags, and configured
external clean/process filters. The checkout must have no
tracked, untracked or ignored changes. Gitlink paths must be missing or real,
empty directories, so the status command can avoid entering submodules.
The observation scope has no SBT or mutating Git operations.

`reacquireObservedC` takes the same inputs and runs the observations again.
It returns the candidate alias context with the alias's registered fixed checks,
SBT validation grants and read-only Git capabilities for the selected bindings.
Fixed checks run in the materialized candidate directory under their existing
capabilities, arguments and limits. The observation scope does not admit them.
The validation scope does not admit Git mutation or publication. A saved observation cannot waive a fresh check. The
runtime retains the original materialization outcome and its observed recovery
separately. The legacy receipt-based path continues to require its original
success result.

After a strict observation and a retained validation execution for the same
candidate, the owning workflow may use `reacquireObservedAfterValidationC`.
It supplies the exact SBT output roots for that execution, for example `target`
and `project/target`. Each root is a candidate-relative directory named
`target`. The check admits Git-ignored entries inside those roots. It still
rejects staged and tracked changes, unignored untracked files, and ignored
entries elsewhere. A listed root may not be a symlink or a regular file. The
owning workflow must preserve the association with its retained validation
record. Merely naming a directory does not establish that validation ran.
