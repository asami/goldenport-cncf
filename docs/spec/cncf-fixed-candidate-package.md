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

## CNCF release qualification with Cozy

The CNCF library's own release qualification can select an unpublished Cozy
generator, an unpublished CNCF target, or both. It uses the CNCF version in
the build definition and generates the runtime descriptor from that build.
An explicitly selected Cozy runtime supplies the generator's actual version.
The planned Cozy release version is a separate input. For an unpublished
Cozy generator the build must select its local runtime directory. An already
released generator may be selected by its fixed coordinate if it supports
the qualification operation.

Use these SBT properties with fixed CNCF and planned Cozy release versions
declared in `build.sbt`:

```text
-Dcncf.releaseQualification.cozyExecutionVersion=<executing Cozy version>
-Dcncf.releaseQualification.cozyReleaseVersion=<planned Cozy release>
-Dcncf.releaseQualification.cozyDirectory=<absolute Cozy runtime checkout>
```

Omit `cozyDirectory` only when selecting a fixed Cozy version by coordinate.
The build can run `test`, `Compile / packageBin`, `Compile / packageSrc` and
`makePom` in this mode. The SBT publication tasks are disabled in this mode.

The build invokes Cozy's candidate generation and candidate provenance
validation for Information CML and the normal CML test fixtures. Outputs are
retained in individual directories under `target/cncf-release-qualification`.
The ordinary generation and CAR compatibility decisions remain in effect for
callers that do not select this qualification.

The retained qualification identifies the CNCF and Cozy source revisions,
the generator used, the exact dependencies, the generated outputs, the
candidate JAR and POM, and the test results. Validate the generated Scala
against the actual JAR before accepting the pair. If the preceding Cozy
release is still used, separately compile and run a fixture produced by that
actual release against the candidate CNCF JAR. Selecting the new target from
the preceding generator requires separate evidence. At runtime the CNCF
runtime range and CAR ABI govern component admission. Components retain
their generator information as build provenance.

Qualification packages files for review and subsequent authorized release
distribution. The release procedure requires the qualified tracked build
inputs and generated release catalog to be committed, the selected staged
artifacts to be verified, and their public readback after distribution.
