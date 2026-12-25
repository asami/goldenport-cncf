# Phase 114.2 — Idea-based FactScene and rule evidence checklist

Status: PLANNED\
Plan: [Phase 114.2](phase-114.2.md)

## P114.2-01 — Inputs and fixture

- [ ] Record the revisions of KnowledgeHub drafts 01–06 available at the start, distinguish draft choices from adopted runtime contracts, and identify omissions affecting the fixture.
- [ ] Confirm Phase 114.1 results and document which adapters and evidence types are reusable.
- [ ] Freeze a synthetic edition, ordered chapters, source fragments, a shared external reference, two contexts, and distinct rule and Information revisions. Include a co-author link with its own attributes.
- [ ] Fix one Idea snapshot covering a term, an Entity and an Information record, under the Textus knowledge architecture rules, without using KnowledgeHub at runtime. Obtain the owner's acceptance of the specification needed for the example before implementation.

## P114.2-02 — Direct Fact projection

- [ ] Map a direct type, scalar year, association, ordered composition and association-class attributes without requiring an RDF store.
- [ ] Preserve input identity, model version, Information revision, link identity, context, source and evidence kind. Verify stable Fact identity on replay and separation across contexts.
- [ ] Distinguish a supplied assertion from an observation or an inferred conclusion. Reject malformed values with diagnostics. Represent missing and unresolved values without inventing negative Facts.
- [ ] Give each Fact its class, typed value, role, position, premises and definition versions. Round-trip chapter order and co-author order.
- [ ] Obtain the snapshot through the Phase 114 Stage 3 SPI and generate a fixture FactSpace from it, then one FactScene. Verify that the same snapshot and definition versions reproduce the same Facts.

## P114.2-03 — RDF comparison and Jena assessment

- [ ] Review HDR-03 evidence. Compare built-in and Drools symbolic inference with Jena RDF entailment through the SIE boundary.
- [ ] Specify the Book-to-Publication entailment with and without the subclass premise. Identify asserted triples, graph scope, derivation evidence and missing provenance. Distinguish live results from a design example.
- [ ] Record JVM compatibility, SIE deployment options and the consequences of unavailable reasoning or explanations. Do not assume Fuseki enables inference.

- [ ] Compare the two routes for equivalent typed values, roles and evidence on the same revision. Separate asserted triples from SIE inference results.
- [ ] Show that identical direct triples can lose link order, identity and provenance. Recover these from the complete exchange or report incomplete input.
- [ ] Compare a binary Statement with a Record-shaped Fact for multiple roles. Both are forms of the Fact abstraction decided on 2026-12-25; record what each form can and cannot carry. No universal triple conversion is required.
- [ ] Verify that external IRI equality and similarity do not merge records. Document whether any additional semantics would require explicit OWL scope.

## P114.2-04 — Rule descriptions, authorization and common Rule Model

- [ ] Compare the proposed SimpleModeling rule structure with the standard rule model of Phase 114 Stage 2. Include typed inputs, condition, conclusion, identity and version.
- [ ] Sketch Cozy mappings for the same rule to built-in, Drools DRL and Jena rules. Record supported semantics and explicit rejection of unsupported features, including session-local TMS where unavailable.

- [ ] Prototype a rule record with input types, condition, conclusion, context, commons, authority and revision. Bind it to an existing, explicitly selected RuleSet version.
- [ ] Check rule approval separately from source admissibility. Reject a draft, superseded rule, mismatched context or missing authorization before evaluation.
- [ ] Verify that arbitrary text in Information never becomes executable code. Document the boundary between rule authoring and execution.
- [ ] Map one rule with a function call and one with a decision table. Record which targets support them.

## P114.2-05 — Inference and candidate return

- [ ] Present one claim through both symbolic and graph paths. Retain both traces without doubling evidential support or creating a feedback loop.
- [ ] Verify correction across sessions invalidates stale candidates independently of Drools TMS and preserves approval history.

- [ ] Evaluate 1920, 1944, 1945 and missing-year cases. Distinguish negative, unknown and invalid input. Keep EmbeddingSimilarity a Measure and AI output a Judgment.
- [ ] Trace the DerivedFact to rule/version, input Facts, context, Information revisions and supporting fragments without exposing restricted content.
- [ ] Return a review candidate only. Verify no source mutation, approval, publication or action firing. An approved rule does not approve its output.
- [ ] Replay without duplicate candidates or self-supporting derivations. On source correction or withdrawal, stop serving stale proposals as current while retaining their derivation history.
- [ ] Pass conflicting premises as unknown.
- [ ] Evaluate with a declared base year. Verify that the condition is shown in the result and the generated Facts are unchanged.
- [ ] Keep an AI reading that conflicts with the record as an AI opinion. Verify that the derived conclusion is unchanged.
- [ ] Decide disclosure for two synthetic users. Verify that a hidden premise and an absent premise give the same answer. Mark the disclosure rule as a proposal until the owner accepts it.

## P114.2-06 — Demonstration and closure

- [ ] Record the Jena/SIE recommendation and a per-target mapping matrix. Separate observed results, design assumptions and OPEN decisions for SimpleModeling and Cozy.

- [ ] Demonstrate both input routes, isolated contexts and the author counterexample. Verify that a restricted source cannot be recovered through the explanation.
- [ ] Run focused projection/inference tests and rule evaluation regressions. Record reproducible inputs, observed outcomes and any unavailable integrations.
- [ ] Share the prototype findings with the KnowledgeHub draft owners for reference; their review is not a closure condition. Record decisions, OPEN items and follow-up owners in the design journal. Reconcile checklist and plan before closure.
- [ ] Hand the representation, generation, disclosure and conditional-evaluation findings to SIE, the planned `textus-fact-lens` and the Phase 114 Stage 3 SPI.
