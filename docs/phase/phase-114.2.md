# Phase 114.2 — Idea-based FactScene and Rule Engine Demonstrator

Status: PLANNED\
Planned: 2026-12-23\
Replanned: 2026-12-24\
Owner: CNCF Rule / Information integration\
Execution started: no\
Checklist: [Phase 114.2 acceptance](phase-114.2-checklist.md)\
Rationale: [Information and rule evidence](../journal/2026/12/2026-12-23-information-rule-evidence.md) and [rule and inference plan](../journal/2026/12/2026-12-24-rule-and-inference-plan.md)

## Outcome

Demonstrate how a versioned Idea snapshot supplies admissible Facts to the
existing rule runtime. Idea is the abstraction over
terms, Entities and Information, represented with the CNCF Knowledge model; the
example centers on an Information record. Compare direct and RDF-mediated inputs, evaluate a rule
within its authorized context, and return a traceable candidate for review.
The result should establish which mappings can be shared and which require
domain-specific interpretation.

This phase remains a demonstrator on synthetic data. It generates a fixture
FactSpace from one snapshot and a FactScene from it, and tries the disclosure decision and conditional evaluation.
The example obtains the snapshot through the [Phase 114](phase-114.md) Stage 3 SPI and
its test implementation, and makes the Facts itself. In the product, the planned `textus-fact-lens` builds and holds the FactSpace, and owns
MCP access and enforcement of permissions.

## Place in the Fact, Idea and Information architecture

This phase tries, on one example, the path through three stages: confirmed Information, the
Ideas made from it, and the Facts that reach a FactScene. `textus-knowledge-workbench` stands
at the Information end and `textus-fact-lens` at the Fact end. The phase tests the CNCF
contracts on the path. It stands in for the Workbench, SIE and `textus-fact-lens` with
fixtures and implements none of them. The proposed Information change that the example
returns is what a person would confirm in the Workbench. The
[standard rule model](../notes/standard-rule-model-provisional-specification.md#place-in-the-fact-idea-and-information-architecture)
shows where the Rule Engine stands.

## Sequence and boundaries

Use the [standard rule model](../notes/standard-rule-model-provisional-specification.md)
and the [Fact, Idea and Information architecture](../notes/idea-and-fact-space-architecture.md) as the
design input. Record the revisions used and the decisions needed for the example. Other
questions can remain OPEN.

The owner accepts the specification needed for the example in P114.2-01 before
implementation starts. Schedule implementation after [Phase 114.1](phase-114.1.md). Reuse its HDR-01
through HDR-04 evidence and projection findings, Phase 114
Stage 1 typed evaluation and Stage 3 SPI, and [Phase 32](phase-32.md) immutable WorkingMemory. This
follow-up adds no closure condition to any of those phases. It does not start
a second engine, mandate RDF storage, publish a generic ABI or authorize
execution of user-authored code.

## Snapshot, fact classes and routes

Both routes start from the same Idea snapshot, normalized once. "Direct"
means that a route does not pass through RDF. In the product, the owner of
each source makes its Ideas, and SIE joins them and manages versions and snapshots;
here the snapshot is a fixed synthetic input. The Textus knowledge architecture
defines the rules; this phase translates the snapshot for the
rule runtime and for RDF. Each Fact keeps its class (data or derived),
premises and definition versions. An RDF conclusion reaches a rule only as an
explicitly supplied Fact with a fixed version.

The RDF inference in P114.2-03 demonstrates work that SIE performs in the
product, and making Facts in P114.2-02 work on the FactSpace. They are not a CNCF product implementation.

## Provider roles and common Rule Model study

[Engine selection rationale](../journal/2026/12/2026-12-23-inference-provider-selection.md)

P114.2-03 evaluates Apache Jena behind SIE for RDF entailment. Use a scoped
Book subclass of Publication example to distinguish asserted type from inferred
type. Inspect the source graph, inference configuration and derivation support.
Distinguish a configured reasoner from a plain Fuseki query. Assess JVM and
deployment compatibility without requiring an embedded Jena dependency.

P114.2-04 compares a provider-neutral SimpleModeling Rule Model with the
standard rule model of Phase 114 Stage 2. Sketch how Cozy could translate a typed
condition and conclusion into the built-in form, Drools DRL and Jena rules.
Use one common example and one unsupported construct. Document differences
in missing-value semantics, retraction and explanations. Reject unsupported
mappings explicitly. Include a rule that calls a declared function and one that
uses a decision table, following the Phase 114 Stage 2 specification as far as
it has been accepted. In the product, the Component manages the standard rule
model written in CML; the rule records tried here do not replace it. Conversion for the built-in engine belongs to Stage 2;
this study covers the other targets. The study requires neither a production generator nor
changes to the SimpleModeling, Cozy or SIE repositories.

P114.2-05 keeps Drools symbolic conclusions and SIE graph entailments
attributable to their respective sources. Repeated representations of one
claim must not count as independent support. The application owns proposal
invalidation across runs. Automatic cross-engine chaining is out of scope.

## Work items

- [ ] P114.2-01 — Pin the design inputs, synthetic book fixture and expected evidence.
- [ ] P114.2-02 — Project typed Idea values and links directly to Facts and generate a fixture FactSpace and one FactScene.
- [ ] P114.2-03 — Compare the RDF route, Jena inference via SIE and shared Statement options.
- [ ] P114.2-04 — Prototype scoped rule records, resolve an approved RuleSet and assess a common Rule Model.
- [ ] P114.2-05 — Evaluate evidence, try a declared condition and disclosure, and return a proposed Information change with its explanation.
- [ ] P114.2-06 — Verify the complete scenario and record remaining design choices.

## Acceptance scenario

A bibliographic record documents a 1920 publication and an ordered chapter.
A versioned rule derives PublishedBefore1945 for that edition. The same
edition referenced from a sales context receives no bibliographic approval.
Changing the year to 1945 removes the basis for the earlier candidate.
An absent year remains unknown. The fixture must also show why the book's
author cannot automatically be asserted as the chapter's author.

The same record exercises three further cases. Evaluation with a declared base
year of 1925 returns its own result and leaves the generated Facts unchanged.
An AI reading of 1950 is kept as unconfirmed AI explicit knowledge and does not change the
conclusion. A user who cannot read a premise receives the same answer as when
the fact does not exist.

Completion requires reproducible positive and negative results, Phase 32
regression evidence, and a documented decision on each prototype boundary.
Record a recommendation on Jena placement, provider coverage and the
SimpleModeling/Cozy mapping, including unresolved issues. A decision to defer
requires reasons and the evidence still needed.
Any deferred product work must have a destination. SIE receives work on the IdeaSpace and inference, the planned `textus-fact-lens` receives work on the FactSpace and disclosure, and Phase 114 Stage 3 receives SPI findings. No production rollout is
implied by a successful demonstration.
