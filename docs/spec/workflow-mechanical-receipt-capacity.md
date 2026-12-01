# Workflow mechanical receipt capacity

## R1 — Finite immutable policy

`WorkflowMechanicalReceiptLimits` selects the maximum size of one complete
mechanical receipt as an integer number of UTF-8 bytes. Its public `createC`
factory accepts the inclusive range **1–67,108,864 bytes (64 MiB)**. CNCF's
`default` is **1,048,576 bytes (1 MiB)**. The ceiling is a finite retention policy; it does
not promise retention of arbitrary histories.

`WorkflowInstancePersistence.Configuration` carries standard derivable data:
`mechanicalReceiptMaxBytes: Option[Int] = None` alongside its existing five
policies. Existing five-argument constructor and companion `apply` calls retain
`None`, which `mechanicalReceiptLimitsC` resolves to the 1 MiB CNCF default.
`Some(bytes)` resolves through the validated limits factory. Configuration
validation rejects a null Option container and explicit integers outside the
same inclusive range with the existing missing-persistence-policy diagnostic.
Resolution returns typed failures rather than throwing or coercing values.

Ordinary aggregate codec derivation remains sufficient; no dedicated downstream
Configuration encoder or decoder is required. Historical JSON containing only
the original five required fields decodes the missing optional field as `None`;
ordinary optional JSON null also denotes `None`. Passive integer decoding is
data transport, while current operational configuration validation owns range
admission. These passive Option semantics do not change the strict normal
Component property decoder below. Current SNAPSHOT consumers must be rebuilt;
this addition does not promise full binary compatibility for case-class
extractors or `copy`, or upgrading old binaries without rebuilding.

## R2 — Normal optional Component parameter

The public optional Component declaration is exactly
`workflow.mechanical-receipt.max-bytes`. It accepts an integer
`ConfigurationValue.NumberValue` or an exact ASCII decimal string. Fractions,
overflow, zero, negative or above-ceiling values, whitespace, signs, exponent
strings, Boolean, null and structured values fail as typed configuration
errors. `WorkflowMechanicalReceiptParameters.resolveC` returns `Option[Limits]`;
the consumer chooses its absence default. An undeclared snapshot is an error.

Declare `WorkflowMechanicalReceiptParameters.maxBytes` in the Component's
normal initialization declarations. For example, add this property to the
host's normally loaded JSON configuration alongside its existing settings:

```json
{
  "workflow.mechanical-receipt.max-bytes": 16777216
}
```

The existing Component parameter resolver chooses, from highest to lowest:
test overlay, runtime configuration, subsystem instance, assembly default,
packaged default. Host home/project configuration sources have already been
resolved upstream into runtime configuration. Receipt policy adds no home or
project search, system-property/environment reread, override registry or new
project customization mechanism. The property is configuration, not a Workflow
Operation argument. Independent Component snapshots retain their own values.

## R3 — Bound the actual complete envelope

The writer counts the actual compact JSON's UTF-8 bytes after encoding, and the
reader counts the supplied JSON's UTF-8 bytes before parsing. The exact limit
is inclusive. Public default encode/decode overloads retain 1 MiB; explicit
overloads and the internal unchecked writer use the supplied limits.

The count includes every field of the actual schema, the typed payload, JSON
syntax and escaping. V1 receipts include both full instance histories. V2
receipts use an instance identity and two adjacent instance revisions, so the
length of the instance history no longer affects the receipt capacity. Quotes,
backslashes and multibyte text still affect the actual size, and several large
captures can still exceed the selected limit.

Process output capture behavior and its own bounds remain unchanged. Physical
storage text prefixes and database framing are outside the JSON byte count.
This policy is not a heap quota and does not bound aggregate storage or parsing
allocations.

## R4 — Preserve schema and fail without data loss

Existing `cncf.workflow-mechanical-transition.v1` rows remain readable with
the same owner, type and instance/history checks. The native writer stores new
receipts as `cncf.workflow-mechanical-transition.v2` with the same reference,
owner, operation and payload and the fields `instance`, `previousRevision`,
and `nextRevision`. Existing V1-only runtimes cannot read new V2 rows.
Exceeding the selected capacity is a typed failure. Reopen must select a
policy large enough for the actual retained rows. The writer leaves V1 rows
in their original format.

## R5 — Use one policy for preparation and retained readback

The borrowed DataStore adapter validates Configuration through the existing
instance binding and resolves `configuration.mechanicalReceiptLimitsC` before
construction. It captures that validated limits value once and uses it for
encoding before conditional-root preparation, postcommit decoding and `loadRetainedC`.
Managed/ComponentStorage wiring supplies that same Configuration. Existing
atomic root/checkpoint guards and ownership remain unchanged. Capacity refusal
before preparation changes neither the native root nor its checkpoint.

V2 resolves the exact revisions from the authoritative instance's append-only
history. It takes the history prefix through each requested revision and uses
that revision's final entry for lifecycle, progression, correlation, causation,
derived occurrence, predecessor and suspension. The adapter still returns the
latest instance separately for callers that need it. Missing or discontinuous
history fails readback. The instance row and the checkpoint are advanced in
the same conditional datastore transition under the existing expected revision
and unique checkpoint guards. No separate history row is written or committed.

The retained instance history must remain available while V2 checkpoints refer
to it. The existing instance writer stores one full authoritative history vector
and writes its append through the same native compare-and-set. This revision bounds
the checkpoint size, while the instance row itself still grows with history.
Any future compaction or retention migration must preserve exact referenced
revisions and their history prefixes before it can retire that history.

## Executable specifications

- `WorkflowMechanicalReceiptParametersSpec`, E1: optional absence, independent
  canonical Component resolution, generated integer settings, inclusive policy
  endpoints and malformed settings.
- `WorkflowMechanicalTransitionSpec`, E2: retained 1 MiB default refusal,
  explicit 16 MiB roundtrip, generated escaped/multibyte full-envelope exact
  boundaries, lower-reader refusal, five-argument construction, optional default
  and endpoint resolution, and null/out-of-range refusal before adapter effects.
- `WorkflowMechanicalTransitionSpec`, E3: actual SQLite refusal without root or
  checkpoint mutation, larger-policy commit and physical reopen, and lower
  reader refusal after reopen.
