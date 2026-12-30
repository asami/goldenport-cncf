# Finding reinspection design

The bounded source adapter reads one persisted Scala file, parses it with
ScalaMeta and selects an explicit qualified owner and direct named member, or an explicitly
selected case-class constructor parameter. The
only implemented rule checks whether that member is a mutable declaration under
an explicit policy. It deliberately aggregates a single member occurrence and
never derives identity from offsets or diagnostic messages. Unsupported
selections and parse/read failures are separate gaps, and do not supply V1
coverage. A successful read with no finding is not sufficient without matching
revision, policy, origin and change evidence supplied by the host.

This adapter is additive to `FindingDispositionV1`: no interpreter or portable
ABI change. CML ownership, generated symbol attribution, durable declarations,
source revision verification and admission are external responsibilities.
Consequently a synthetic generated Scala file does not qualify Cozy integration;
the actual generated output and producer provenance still need a joint check.
