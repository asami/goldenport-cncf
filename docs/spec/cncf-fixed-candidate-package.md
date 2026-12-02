# Fixed CNCF candidate package

The candidate package lets a consumer qualify the first fixed CNCF binary for a
new Cozy/CNCF pair. The caller identifies an already generated source inventory
and its generation evidence, a committed CNCF product tree, fixed Core and
Model JARs and POMs, and a task-private output below an explicitly selected
repository's target directory. The result is a local candidate Maven directory
with a JAR, POM, embedded runtime descriptor and build evidence.

The candidate preparation verifies the supplied evidence digests, the exact
Information CML blob, the entire generated Scala inventory, generator lock
(including its ordered classpath), runtime descriptor and fixed library
artifacts. It exports a fresh copy of the committed CNCF build and main sources.
Candidate-specific settings are passed only to SBT running in that copy. The
build checks the copied sources and descriptor and records the actual compiler
dependency classpath, including the exact prepared Core and Model bytes.
Candidate collection verifies the package coordinate, descriptor and POM.

Use the following sequence with the repository's normal SBT execution policy.

1. Run `scripts/cncf-fixed-candidate.py prepare --help` for the input selectors.
   Supply the three independently retained evidence SHA-256 values. The output
   must be the fresh `cncf-fixed-delivery/candidate-<version>` path under the
   supplied task root, with `cncf-fixed-delivery` already present. The task root belongs under the selected owner's `target`.
2. Run `scripts/cncf-fixed-candidate.py verify` immediately before submitting
   the JSON argv from `plan.json` in its recorded build working directory.
   Verification checks the full copied build inventory against Git and the
   selected tool, including the sbt inputs at the root and under `project`.
   The commands compile and package in that private copy and record the
   JAR and POM digests in the same SBT invocation. Keep the terminal receipt.
3. Run `scripts/cncf-fixed-candidate.py collect` with the same owner, task root,
   output and main product commit/tree, and the terminal command receipt.
   Collection writes the CNCF coordinate once. The earlier Core and Model
   inputs are already in the same candidate Maven directory.

Generated Scala must match both the Cozy provenance inventory and the retained
digests. A missing, added or changed input, an incompatible descriptor, an
unexpected resolved dependency, an occupied coordinate or an output path
outside the private task boundary refuses the operation.

The ordinary CNCF build, including normal generation, compile and publication,
continues to use Cozy's compatibility check. The candidate result establishes
source and build provenance. The consumer qualifies the binary and owns any
compatibility evidence and subsequent production acceptance.
