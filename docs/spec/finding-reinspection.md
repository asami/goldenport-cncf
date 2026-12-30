# Bounded Scala finding reinspection

`FindingReinspection` supplies an opt-in source rule independent of CAR lint and
Scalafix. Rule `cncf.scala.mutable-member.v1` reports one occurrence
`mutable-member` at target `scala.member / <qualified-owner>#<member>` when the
selected simple member is a `var` and `prohibitMutable` is true. A `val`, or a
policy that allows a `var`, has no finding. The policy is a trusted explicit
input and must be retained with the inspection. This is not a general check for
mutation, host access or all members of a type.

The adapter reads UTF-8 from the supplied file and parses it with ScalaMeta's
Scala 3 dialect. It supports one unambiguous top-level class, trait or object in
an empty or single simple package and one direct, single, simple named val/var
binding, including declarations. With explicit `CaseClassParameter` mode it also
selects a named primary parameter of a top-level case class, even when its
companion exists; an implicit case-class parameter is immutable unless marked
`var`. The default `Body` mode retains its original selection semantics.
Backticked package segments are normalized to their identifier values. Missing,
overloaded, nested, pattern-bound or
otherwise unsupported selections have no completed coverage. Parse/read errors
are failed gaps. A completed check covers only the exact rule and target, even
when the selected policy allows mutable members. Diagnostic text and file
position are not identity. No findings or coverage are inferred from a filename.

The caller supplies explicit source and inspection revisions and binds them to
actual persisted bytes and effective policy. The adapter does not verify that
binding, calculate revision identities, detect concurrent writes, or verify
trusted policy admission. `Inspection.revision` must identify the complete
source/configuration state used for V1 change evidence. For generated Scala,
`GeneratedOrigin` separately records the canonical CML identity and revision,
the generation revision, and exact generated symbol; it must equal the selected
Scala symbol. These values are caller assertions, not proof of generation. The
producer/host must establish provenance and a mapping from CML identity to the
actual generated file and symbol; no CML identity is guessed or replaced by a
Scala symbol. An absent origin means handwritten input, not proof that the file
was handwritten. Cozy's actual mapping and generation integration remain to be
qualified independently.

Example (paths and revisions must be supplied from actual host evidence):

```scala
import org.goldenport.cncf.finding.FindingReinspection.*
import java.nio.file.Paths
val origin = GeneratedOrigin("cml:orders", "cml-r1", "gen-r1", "example.Orders#count")
val result = inspect(Selection(Paths.get("generated/Orders.scala"), "example.Orders", "count",
  "source-r1", "inspection-r1", prohibitMutable = true, generatedOrigin = Some(origin)))
// result.inspection is suitable for FindingDispositionV1.interpretC only when
// result.gaps is empty and the host has verified revision/origin attribution.
```

The API returns raw findings, completed coverage and explicit unsupported or
failed gaps separately. The existing V1 interpreter provides actionable and
deferred views and requires matching change evidence before a disappeared
finding can be corrected/configured. Supplying a policy that allows mutation is
a real selected configuration, not a finding suppression declaration; it can
qualify Configure only after the host proves the policy change and the new
inspection. This adapter does not read disposition annotations or CML
properties. The host must obtain persisted declarations through the existing
representation/source owner and bind them to the selected target. No automatic
admission or source write is performed.

The retained Cozy `Order.name` example can be inspected with explicit
`CaseClassParameter` mode. The focused test requires the system property
`cncf.reinspection.cozy.order` to name the retained generated file. This
inspection alone does not prove the CML-to-member mapping or source revision.
The separate Cozy disposition projection concerns a different owner and target;
it is not a declaration for `Order.name`. Persisted declaration attribution and
actual generated before/after evidence remain required for qualification.

`readDeclarations` reads the selected handwritten direct body member's persisted
fully qualified `org.goldenport.cncf.finding.annotation.FindingDisposition`
annotations. It accepts literal named V1 fields only and delegates validation to
`FindingDispositionRepresentation.decodeC`; duplicate finding keys, malformed
fields and different targets fail explicitly. It does not interpret abbreviated
annotation names, generated sources, constructor parameters, or CML properties.
The host must bind this separate read to the intended source revision and its
actual authority; an annotation does not itself establish Human admission.

`snapshot` records a source read and completed inspection; `changeEvidence`
requires the same selected member, distinct inspection revisions, an explicit
validated reference, and an actual source-text or selected-policy difference.
A source-text change requires a distinct caller-provided source revision. The
host remains responsible for revision and configuration provenance and for
binding these reads to the authoritative applied change. Each snapshot decodes one source read and inspects that same captured text; it does
not establish an atomic filesystem snapshot or prove revision provenance.
