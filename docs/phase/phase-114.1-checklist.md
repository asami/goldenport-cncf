# Phase 114.1 - Hybrid Domain Rule and Evidence Demonstrator Checklist

Status: PLANNED

[Plan](phase-114.1.md) · [Engine selection rationale](../journal/2026/12/2026-12-23-inference-provider-selection.md)

## HDR-01 Evidence prototype

- [ ] Define phase-local Evidence = Fact | Measure | Estimate | Judgment.
- [ ] Preserve Defined/State/Observed/Declared/Derived Fact distinctions needed by the fixture.
- [ ] Preserve EmbeddingSimilarity as Measure, not Estimate.
- [ ] Define minimal provenance, validity/version, producer, and input-Evidence links.
- [ ] Map existing Phase 32 Fact/WorkingMemory to the prototype.
- [ ] Reconcile naming/semantics with Candidate-Admission Evidence; do not create two generic Evidence authorities.
- [ ] Record the correspondence to the data and derived fact classes, and the treatment of AIJudgment, Measure and Estimate.

## HDR-02 Entity Space StateFact path

- [ ] Define the Rule-facing Fact projection boundary.
- [ ] Read fixture Entity/Aggregate state through Entity Space/EntityRealm.
- [ ] Exercise existing DataStore/PostgreSQL path or a faithful deterministic fixture.
- [ ] Produce at least two StateFacts.
- [ ] Verify Rule-facing code contains no SQL/table/row dependency.

## HDR-03 Symbolic inference

- [ ] Produce at least one DerivedFact using Phase 32 deterministic inference.
- [ ] Run the same fixture through a real Drools adapter behind the current rule evaluation SPI. Record JVM and engine versions. Verify built-in operation without Drools dependencies.
- [ ] Compare normalized conclusions and supporting Fact IDs across providers. Preserve rule ID/version and provider provenance without requiring identical trace order.
- [ ] Logically insert one conclusion from two independent supports. Withdraw one and verify retention. Correct the last and verify retraction in the same session.
- [ ] Compare each state with fresh built-in evaluation. Confirm no session leakage, persistent retraction, action firing or constraint evaluation through infer.
- [ ] Verify symbolic provider cannot mutate Entity/DataStore state directly.

## HDR-04 SIE semantic evidence

- [ ] Locate and reuse SIE RDF DB / Vector DB and SemanticRetrieval boundaries.
- [ ] Map one RDF/Knowledge inference result to DerivedFact.
- [ ] Map one vector similarity result to EmbeddingSimilarity Measure.
- [ ] Preserve provider/model/index/source provenance needed by explanation.
- [ ] Keep Fuseki/Chroma/SPARQL/vector payloads outside Domain Rule types.
- [ ] Provide deterministic SIE test doubles/recorded responses for the core suite.

## HDR-05 Analytics evidence

- [ ] Define one set-oriented PostgreSQL analytical query/projection.
- [ ] Produce one Measure or Estimate.
- [ ] Record query/model/version/time provenance appropriate to its semantics.
- [ ] Verify analytics does not masquerade as Entity StateFact.

## HDR-06 Generative judgment

- [ ] Define one semantic judgment required by the scenario.
- [ ] Reuse JudgmentAction/Continuation boundary where practical.
- [ ] Invoke Codex only behind a provider-neutral adapter.
- [ ] Normalize result to AIJudgment with rationale and evidence references.
- [ ] Do not map LLM self-confidence to calibrated Estimate.
- [ ] Supply deterministic test provider/recorded result.
- [ ] Give the judgment data and DerivedFacts from RDF inference and rules as input, with their classes and sources.

## HDR-07 Domain Rule and decision

- [ ] Define one Domain Rule consuming multiple Evidence kinds.
- [ ] Return a typed Domain Decision.
- [ ] Produce explanation/provenance showing contributing Evidence.
- [ ] Show at least one DerivedFact chain.
- [ ] Show the EmbeddingSimilarity Measure in the explanation.
- [ ] Show the AIJudgment as Judgment and unconfirmed AI explicit knowledge, not Fact.
- [ ] Keep evaluation pure with respect to persistent Domain state.
- [ ] Record the owner's decision on using AIJudgment as rule input. Under the current proposal, verify that no DerivedFact has an AIJudgment premise and that a decision using one is not returned as derived.

## HDR-08 End-to-end demonstrator

- [ ] Deterministic vertical-slice executable specification passes.
- [ ] Live PostgreSQL integration demonstrated.
- [ ] Live SIE RDF integration demonstrated.
- [ ] Live SIE vector/similarity integration demonstrated.
- [ ] Live Codex judgment integration demonstrated.
- [ ] Demonstrate Drools in the hybrid scenario and retain real run evidence separately from deterministic doubles. Report unavailability as unverified.
- [ ] Hand off the HDR-03 fixture, explanations, TMS results and provider limits to Phase 114.2.
- [ ] The focused rule evaluation regression passes.
- [ ] Architecture review confirms no provider-specific leakage.
- [ ] Record ABI/productization recommendation for a successor phase.

## Closure Gate

- [ ] All required HDR work packages are complete or explicitly relocated.
- [ ] Required deterministic acceptance scenario is green.
- [ ] Live integrations required above have evidence, with environmental failures distinguished from semantic failures.
- [ ] Notes and journal reflect implementation findings rather than only the original proposal.
- [ ] Phase review completed.
- [ ] Phase 114.1 marked CLOSED only after the above gates are satisfied.

- [ ] Reuse Phase 114 typed SPI and Textus AI Phase 10 adapter (named Phase 9 before 2026-12-24); qualify hybrid evidence composition separately.
