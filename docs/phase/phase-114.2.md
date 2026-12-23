# Phase 114.2 — Information Model and Knowledge-based Rule Engine

Status: PLANNED\
Planned: 2026-12-23\
Owner: CNCF Rule / Information integration\
Execution started: no\
Checklist: [Phase 114.2 acceptance](phase-114.2-checklist.md)\
Rationale: [Information and rule evidence](../journal/2026/12/2026-12-23-information-rule-evidence.md)

## Outcome

Demonstrate how a versioned Information record supplies admissible Facts to the
existing rule runtime. Compare direct and RDF-mediated inputs, evaluate a rule
within its authorized context, and return a traceable candidate for review.
The result should establish which mappings can be shared and which require
domain-specific interpretation.

## Sequence and boundaries

First, develop the rule and evidence drafts in bok-knowledgehub under
`docs/phase/information-rule-evidence-plan.md`. That design work may proceed
before CNCF implementation. Record the draft revisions and the decisions needed
for the example at handoff. Other questions can remain OPEN.

Schedule implementation after [Phase 114.1](phase-114.1.md). Reuse its HDR-01
through HDR-04 evidence and projection findings, [Phase 114](phase-114.md)
typed evaluation and [Phase 32](phase-32.md) immutable WorkingMemory. This
follow-up adds no closure condition to any of those phases. It does not start
a second engine, mandate RDF storage, publish a generic ABI or authorize
execution of user-authored code.

## Provider roles and common Rule Model study

[Engine selection rationale](../journal/2026/12/2026-12-23-inference-provider-selection.md)

P114.2-03 evaluates Apache Jena behind SIE for RDF entailment. Use a scoped
Book subclass of Publication example to distinguish asserted type from inferred
type. Inspect the source graph, inference configuration and derivation support.
Distinguish a configured reasoner from a plain Fuseki query. Assess JVM and
deployment compatibility without requiring an embedded Jena dependency.

P114.2-04 compares a provider-neutral SimpleModeling Rule Model with the
existing RuleSet and RuleProgram. Sketch how Cozy could translate a typed
condition and conclusion into a built-in program, Drools DRL and Jena rules.
Use one common example and one unsupported construct. Document differences
in missing-value semantics, retraction and explanations. Reject unsupported
mappings explicitly. The study requires neither a production generator nor
changes to the SimpleModeling, Cozy or SIE repositories.

P114.2-05 keeps Drools symbolic conclusions and SIE graph entailments
attributable to their respective sources. Repeated representations of one
claim must not count as independent support. The application owns proposal
invalidation across runs. Automatic cross-engine chaining is out of scope.

## Work items

- [ ] P114.2-01 — Pin the draft inputs, synthetic book fixture and expected evidence.
- [ ] P114.2-02 — Project typed Information values and links directly to Facts.
- [ ] P114.2-03 — Compare the RDF route, Jena inference via SIE and shared Statement options.
- [ ] P114.2-04 — Prototype scoped rule records, resolve an approved RuleSet and assess a common Rule Model.
- [ ] P114.2-05 — Evaluate evidence and return a proposed Information change with its explanation.
- [ ] P114.2-06 — Verify the complete scenario and record remaining design choices.

## Acceptance scenario

A bibliographic record documents a 1920 publication and an ordered chapter.
A versioned rule derives PublishedBefore1945 for that edition. The same
edition referenced from a sales context receives no bibliographic approval.
Changing the year to 1945 removes the basis for the earlier candidate.
An absent year remains unknown. The fixture must also show why the book's
author cannot automatically be asserted as the chapter's author.

Completion requires reproducible positive and negative results, Phase 32
regression evidence, and a documented decision on each prototype boundary.
Record a recommendation on Jena placement, provider coverage and the
SimpleModeling/Cozy mapping, including unresolved issues. A decision to defer
requires reasons and the evidence still needed.
Any deferred product work must have a destination. No production rollout is
implied by a successful demonstration.
