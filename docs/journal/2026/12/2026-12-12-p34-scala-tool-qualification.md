# P34 Scala tool qualification after local publication

The preview design for `P34-CNCF-SCALA-TOOL-DSL` exposed two design
questions: where the workflow applies a repair, and which parts of the
language-tool protocol belong in the common process driver.

## Decision for the next P34 candidate — apply fixes in the development worktree

When the compile-error repair workflow reports success, the corrected source
must already be on disk in the admitted development worktree, and the relevant
Compile or TestCompile must have passed on that source. A preview file or a
proposed diff does not fulfill this condition. The workflow applies selected
repairs within the authorized paths and retains the resulting diff as evidence.
If compiler errors remain, the workflow reports them as unresolved.

Run the normal Phase 34 repair in the admitted development worktree, using
the workspace binding already used for typed SBT. Remove the inspection
copy and Darwin `sandbox-exec` from this route and its launch prerequisites.
The mirror-based launcher constrained sbt's internal Unix socket, and a
socket exception would still leave the tool operating on a copy. Binding
the real worktree addresses both the tool's build context and the
workflow's need for applied repairs.

### Responsibility and tool result

CNCF applies each selected tool operation to the admitted development
worktree and records the observed effect. Its result binds the operation to
the worktree and input candidate and retains the changed paths, exact original
contents, applied diff, and post-application hash of each changed file.
Distinguish changes from a successful no-op. For a failed or interrupted tool,
retain any observable partial changes and identify effects that remain uncertain.

sm-workflow owns Compile or TestCompile on the resulting source and decides
whether to adopt the edit or request restoration. If it requests restoration,
the file operation checks the recorded post-application hash against current
contents before restoring the saved contents. A mismatch is a conflict and
preserves later edits. sm-workflow retains the compilation and restoration
results in the workflow history.

1. **Select and bind the operation.** sm-workflow supplies the current
   candidate, diagnostic, authorized paths and selected action or rule.
   CNCF resolves the actual worktree and invokes the configured tool there,
   with normal project build output, indexes and caches. Keep tool grants,
   limits, process termination and receipts. Check the source identity before
   writing so concurrent edits or an old diagnostic cannot redirect a fix.
2. **Apply a selected fix directly.** For Metals, obtain actions from the
   actual BSP target and source URI. Apply the selected Quick Fix to the
   matching document versions and in-scope paths. For Scalafix, execute the
   selected rule in write mode with the project's dialect and current
   SemanticDB when required. The operation selected by sm-workflow authorizes
   the edit within that scope. Retain the resulting diff as evidence.
3. **Send unresolved diagnostics to AI repair.** When no Quick Fix matches,
   or several plausible actions remain, leave that diagnostic unresolved.
   Return its location, message, candidate identity and available actions
   (including an empty list) to sm-workflow. Include relevant BSP or
   Scalafix observations so the AI repair can use the same context.
4. **Format and verify the resulting source.** After a tool or AI repair,
   sm-workflow selects the affected Scala files. CNCF runs Scalafmt in write
   mode with the project's effective configuration and exclusions and records
   its observed changes. sm-workflow runs the relevant typed SBT check on
   those bytes and carries remaining diagnostics into the next repair with the
   new candidate identity.

Qualify this sequence against the updated request and DSL contract. Start with
an actual Compile or TestCompile failure. Exercise a selected Metals fix, an
ambiguous action set handed to AI, and a selected Scalafix rule. At successful
workflow completion, read the corrected files from the actual worktree and
verify the formatting and the compiler result for those same bytes. Check that
a second checkout of the same project is untouched. Exercise recovery from a
rejected tool edit and verify that a concurrent change is preserved.
Bind qualification to the source candidate and its published artifact so
preview observations cannot be carried forward as evidence for direct
application.

### Bidirectional standard I/O through the process execution DSL

The common local driver already launches the declared executable through
Java ProcessBuilder. An embedded Python bridge would keep a separate
runtime prerequisite for Metals, Scalafix and Scalafmt even after the
mirror and sandbox were removed. The existing packaged recipes retain
their own prerequisites.

Use the existing CNCF process execution DSL and its JVM driver for P34.
The one-shot contract writes and closes stdin, then exposes await and
cancel. Extend the common process DSL so any admitted process
operation can exchange bytes with the same live child during its lifetime.
Keep the API independent of tool identity, workspace type and wire protocol.
Support successive writes and flushes to stdin and reads from stdout;
drain stderr separately for diagnostics. Each consumer owns framing and
interpretation. Metals is the first consumer and handles LSP/BSP messages,
including asynchronous notifications. The process driver owns launch, output limits,
timeouts, cancellation and termination. Launch the configured Scalafix and
Scalafmt CLIs directly for their ordinary command invocations. These paths
use no Python bridge and require no `pythonExecutable` setting.

sbt owns the creation, location and cleanup of Unix sockets used for its
internal IPC. The P34 DSL needs only the tool's public process interface.
Qualify Metals with multiple request/reply exchanges on one live process
in the admitted worktree, with sbt choosing its own socket location. Run
the normal repair, format and recompile sequence with Python absent from
the host configuration and PATH.

Also exercise the public duplex DSL with a small non-Scala-tool child using
a different protocol. Verify two successive exchanges on the same child
and normal termination, while retaining the existing one-shot tests. This
checks reuse independently of the three real-tool acceptance cases.

## Qualification tradeoffs

Exercise a minimal real operation for each tool on the candidate as soon as
its typed entry point works. Separate results keep a Metals startup failure
from hiding Scalafix and Scalafmt behavior. Preserve the first protocol
failure separately from a shutdown error so the diagnosis points to the
right boundary. Run broader regression and independent review after the
real operations, then verify the loaded artifact after publication.

[Typed Scala tool execution](../../../spec/typed-scala-tool-execution.md) ·
[Document lifecycle](../../../rules/document-lifecycle.md)
