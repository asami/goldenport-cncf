# Phase 114 - Typed Domain Rule Evaluation and Rule Definition Checklist

Status: PLANNED

[Plan](phase-114.md) · [Planning journal](../journal/2026/12/2026-12-24-rule-and-inference-plan.md)

## Stage 1 — Typed evaluation

Stage Status:
- Current status: OPEN
- Owner: CNCF
- Update rule: Stage 1 is DONE when every item in this section is checked. Stages 2 and 3 do not affect it.

- [ ] Reuse Phase 32 contracts; define typed Predicate, Selection and Value.
- [ ] Define provider-neutral SPI, decline/failure/invalid output and provenance.
- [ ] Verify deterministic evaluation, candidate membership and domain constraints.
- [ ] Preserve evaluation/action separation, authorization, UoW/Safety Sandbox and audit.
- [ ] Verify provider substitution and deterministic bootstrap routing.
- [ ] Phase 32 regression and independent review pass; release compatible SPI for Textus AI Phase 10 (named Phase 9 before 2026-12-24).
- [ ] Coordinate downstream integration evidence with sm-workflow 25.5 without circular closure dependencies.
- [ ] Full hybrid evidence acceptance is relocated to [Phase 114.1](phase-114.1-checklist.md).
- [ ] The owner accepts the Stage 1 specification before implementation, after one review confirms that functions, tables, warnings, externally supplied Facts and the two Fact forms can replace the Phase 32 rule types without changing the Predicate, Selection and Value contracts.

## Stage 2 — Rule definition

Stage Status:
- Current status: OPEN
- Owner: CNCF
- Update rule: P114-05 to P114-10 stay unstarted until P114-04 is accepted, which confirms or rewrites them. Mark an item DONE only with linked evidence.

### P114-04 — Settle the specification

- [ ] P114-04: The owner accepts an answer to every open rule-definition question in the planning journal, with its reason.
- [ ] P114-04.a: The [standard rule model note](../notes/standard-rule-model-provisional-specification.md) is the draft that P114-04 completes and promotes to `docs/spec`.
- [ ] P114-04.b: Function declaration, types, expression languages, side effects, implementation selection and failures specified.
- [ ] P114-04.c: Table columns, matching, default rows, external sources, replacement and checks specified.
- [ ] P114-04.d: Guideline result specified, separate from a constraint violation.
- [ ] P114-04.e: The standard rule model, its version, its declaration by the Component and its relation to the Cozy model specified, with the authority and approval of external expressions and tables. Loading of an approved definition version and the Event on a change of the active definition specified. A RuleSet can later accept declarations for evaluation timing, accepted conditions and conclusion-only disclosure.
- [ ] P114-04.f: Differences between the current specification and implementation resolved or assigned: GUARD expressions, the evaluation-order record, and descriptor conditions and outputs that are read but not evaluated.
- [ ] P114-04.g: Conversion from a CML Rule to a RuleSet specified for each rule kind, for a referenced Function and for a body written inside the Rule.
- [ ] P114-04.h: Outcome of PR 6 rechecked, Cozy handoff agreed and implementation explicitly authorized by the owner.
- [ ] P114-04.i: Fact specified as an abstraction over objects and term/predicate/term triples, with immutable object input, rules across both forms, the form and identifier of derived results, associations with several values, missing and conflicting attributes, class and grounds per attribute and literal terms. No name-and-value form remains.
- [ ] P114-04.j: The removals listed in the planning journal accepted or rejected one by one. No adapter, migration period or second set of types remains.
- [ ] P114-04.k: Rule specified as Function and Metadata, including the result type allowed for each kind, and the result when the applicability condition is false or unknown.
- [ ] P114-04.l: Reading of a missing optional attribute agreed between CCL and rule evaluation: a check error or an unknown result.
- [ ] P114-04.m: `Determination` and the function type specified in goldenport-core, with the Conclusion of each outcome, the extensions of Phenomenon, Taxonomy and Descriptor, the conversion to a failure, the recording of the Functions a rule depends on, and the changed statements for Conclusion and Observation. The Conclusion specified apart from the value, including where unknown and not matched are held and how an external implementation gives its reason. Reason specified for every rule kind and body, for not matched and for unknown, with the rule for disclosing it and its Fact values.
- [ ] P114-04.n: Rule identification specified: generation and checks of the UniversalId, form and lookup of the path, naming of a RuleSet in CML and the place of both in an error, with the range and kind of deviation in the structure of goldenport-core.

### P114-05 — Functions

- [ ] P114-05: A rule expression calls a function through its declared name and types only.
- [ ] P114-05.b: Generated Scala and the runtime evaluator return the same value or failure for one shared set of cases, including decimal rounding, absent values, and short-circuit `and` / `or`.
- [ ] P114-05.c: One Function serves a Constraint in one rule and a Guideline in another. A result type that the kind does not allow is an error.
- [ ] P114-05.d: When the applicability condition is false the Function is not called and the result is not matched. When it is unknown the result is unknown.
- [ ] P114-05.e: The goldenport-core release that holds the accepted result types is used, and no second set is defined in CNCF. The value and the Conclusion of a Determination stay apart, and every Conclusion carries a reason that names what decided it and the Facts used. Generated Scala and the runtime evaluator give the same reason.
- [ ] P114-05.f: No confidential Fact value appears in the response, trace, log or text form of a rule result, for an Object and a triple, and for an attribute that is not a parameter or response field of the Operation. The masked value type of goldenport-core is used.
- [ ] P114-05.g: A user who cannot read every Fact used gets only the message and the identification of the rule, with no sign of a hidden premise. A result that becomes a failure holds no evidence or Fact value.
- [ ] P114-05.h: Every error that a rule causes identifies it by UniversalId, path and version, including each rule when several Constraints are violated. A missing, malformed or duplicate identifier is an error at generation and at loading. The identifier stays the same after a rename or move.

### P114-06 — Tables as Function bodies

- [ ] P114-06: A table with default rows from CML evaluates without external configuration.
- [ ] P114-06.b: Rows from a file and from a database evaluate under the same declared columns and types.

### P114-07 — External definitions

- [ ] P114-07: An unreachable, malformed or wrongly typed configured table is an error. The CML default is never used in its place.
- [ ] P114-07.b: Removing the setting restores the CML default.
- [ ] P114-07.c: External function definitions follow the rules accepted in P114-04 and cannot run arbitrary code.
- [ ] P114-07.d: A failed load leaves the registered implementations and the current selection unchanged.
- [ ] P114-07.e: Only an approved version is loaded, and changing the active definition raises the specified Event.
- [ ] P114-07.f: An approved RuleSet is evaluated by identifier and version with declared conditions kept apart from data Facts. An unapproved RuleSet or undeclared condition is refused.
- [ ] P114-07.g: The built-in rule engine is available at runtime without test wiring.

### P114-08 — Guideline

- [ ] P114-08: A Guideline that is false produces a warning with its reason, and the result carries no violation because of it.

### P114-09 — CML Rule conversion

- [ ] P114-09: A Rule generated from CML and the equivalent RuleSet built in Scala give the same result.
- [ ] P114-09.b: An unsupported construct is reported during generation with its CML source position.

### P114-10 — Stage acceptance

- [ ] P114-10: One example runs from CML through a function, a table and a Guideline with default, file and database definitions, and its evidence names each implementation, source and version.
- [ ] P114-10.b: Negative cases, the Stage 1 regression, the full test gate and independent review pass. Phase 32 tests are rewritten for the new types, and each changed result is listed.

## Stage 3 — IdeaSpace SPI

Stage Status:
- Current status: OPEN
- Owner: CNCF
- Update rule: P114-12 to P114-14 stay unstarted until P114-11 is accepted, which confirms or rewrites them.

### P114-11 — Settle the SPI

- [ ] P114-11: The owner accepts the SPI operations, inputs, results and failures, reviewed with the SIE owner. Every open question on inference and Facts in the planning journal is answered or assigned to SIE or `textus-fact-lens`.
- [ ] P114-11.a: The [Fact, Idea and Information architecture note](../notes/idea-and-fact-space-architecture.md) agrees with the accepted answers, and its CNCF contracts are promoted to `docs/spec`.
- [ ] P114-11.b: Fact class, grounds, versions, where user permission is applied, and unknown, refused and failed results specified.
- [ ] P114-11.c: Derivation of Facts by `textus-fact-lens` through CNCF rule evaluation specified, and the form of the SIE operation that derives Facts from RDF specified, with call cycles between the two SPIs excluded.
- [ ] P114-11.d: Source-read decision and the extended Knowledge representation specified, including which Component asks, which answers for each source and what happens without an answer.
- [ ] P114-11.e: Handover of Ideas from their owners to SIE specified, including the Event and Job that start it, versions, deletion and permission. The conversion of Entities specified, including how a Component declares the Entities and attributes that become Ideas.
- [ ] P114-11.f: The request to rebuild the FactSpace specified, including the Event and Job that start it and the behavior while the IdeaSpace and FactSpace versions differ.
- [ ] P114-11.g: Relation to the existing paths decided: the `KnowledgeEngineProvider` SPI, whose `publishInformation` already passes Information to a provider, and the [Phase 73](phase-73.md) Component Knowledge contribution. One path carries each kind of Idea, and a path that is replaced is named.
- [ ] P114-11.h: The function that makes Ideas for Information specified. CNCF assembles, stores and versions them, and `textus-knowledge-workbench` calls the function after a person's decision. The specification covers its input for Workbench Information without a second Information model, the reference to the decision, when an Idea is made, the state before and after approval of its meaning and how a caller chooses, revision and withdrawal, where the Ideas are stored and what happens to stored data, an identity reserved by the caller, and a repeated or uncertain call that is checked by reading only. It says how `InformationToKnowledgeProjection`, `KnowledgeMaterialization` and its repository are used.
- [ ] P114-11.i: The scope and time of renaming the Knowledge types to Idea decided, including the stored form. `KnowledgeFact` and the Component Knowledge types are treated separately.

### P114-12 — SPI and test implementation

- [ ] P114-12: The SPI and a deterministic test implementation pass one set of contract tests that a provider can also run.
- [ ] P114-12.b: Unavailable provider, refusal, unknown result, exceeded limit and an incompatible version are covered. A hidden premise and an absent premise give the same answer.
- [ ] P114-12.c: No SIE, RDF store or vector store type appears in the SPI, and CNCF runs without SIE.

### P114-13 — Source-read decision and Knowledge representation

- [ ] P114-13: The decision follows the current user's permission on every call, including after a change. Without an answer the Fact is withheld.
- [ ] P114-13.b: Class, typed value, role, position, premises and definition versions round-trip. Existing Knowledge materializations are read unchanged, and an unknown version is rejected.
- [ ] P114-13.c: A test caller in the place of the Workbench drives the function of P114-11.h. CNCF makes the Ideas from approved Information, stores them and passes them through the SPI to the test implementation. A revision and a withdrawal are passed with their versions, Candidate, Material and an unapproved candidate for a meaning are never included, and a repeated handover changes nothing.
- [ ] P114-13.d: A change of the IdeaSpace or rule version raises one rebuild request to a test receiver. A repeated Event raises no second rebuild, and a failed request is reported and can be retried.
- [ ] P114-13.e: CNCF converts declared Entities into Ideas through one conversion shared by Components and passes them with their revisions. An update and a deletion are passed, an undeclared Entity or attribute is never included, and a repeated handover changes nothing.

### P114-14 — Handoff

- [ ] P114-14: Released SPI and contract tests handed to SIE, and the source-read contract to `textus-fact-lens`. Acceptance of each implementation stays with its owner.
