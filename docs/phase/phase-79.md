# Phase 79 - Idea Primitives Foundation

status=planned
planned_at=2026-09-15
replanned_at=2026-12-27
depends_on=[Phase 61.6](phase-61.6.md)
consumers=textus-knowledge-workbench, SIE, textus-fact-lens
strategy=[CNCF Development Strategy](../strategy/cncf-development-strategy.md)
implementation_note=[CNCF Idea Primitives Provisional Specification](../notes/knowledge-primitives-provisional-specification.md)
decision_journal=[Replan of Phase 79](../journal/2026/12/2026-12-27-idea-primitives-replan.md)

## Purpose

Complete the domain-independent types that CNCF needs to represent an Idea. Most of them exist
already as the Knowledge types. This Phase covers only what is missing.

An Idea is the abstraction over Information, BoK terms and Entities. It was first called
Knowledge, and the names in the source have not changed. This Phase was first planned as
Knowledge Primitives Foundation.

## Place in the architecture

The architecture has three stages: Information, Idea and Fact.

| Process | Owner |
| --- | --- |
| Confirming and approving Information and its meaning, and calling the function that makes the Ideas | `textus-knowledge-workbench` |
| Assembling, storing and versioning the Ideas for Information | CNCF |
| Proposing candidates that match meanings, and joining Ideas | `textus-semantic-integration-engine` (SIE) |
| Making Facts | `textus-fact-lens` |
| Distillation, context shift, structural analogy, abductive projection and exploration of knowledge gaps | Not decided. Outside this Phase |

This Phase supplies types to all of them and does not depend on any of these Components.

## Boundary with Phase 114

Phase 114 Stage 3 covers the function that makes the Ideas for Information, their versions and
withdrawal, the state before and after approval of their meaning, the types that Facts need and
the decision on renaming the Knowledge types. [PR 8](https://github.com/asami/goldenport-cncf/pull/8)
adds that plan. This Phase does not repeat them.

## What exists

Read in the source of 0.5.10. The behavior was not run for this plan.

| Need | Existing type |
| --- | --- |
| Graph of an Idea | `KnowledgeNode`, `KnowledgeRelationship`, `KnowledgeFrame` |
| Evidence and provenance | `KnowledgeEvidence`, `KnowledgeProvenance` |
| Stored result with source, semantic target, context and decision | `KnowledgeMaterialization` and its codec |
| Persistence, and trace by exact source or by node | `KnowledgeMaterializationRepository` |
| Meaning and match with other nodes | `KnowledgeSemanticType`, `KnowledgeNodeCorrespondences` |
| Role of a node | `KnowledgeNodeSemantics.roles`, as plain text |

The [materialization specification](../spec/knowledge-materialization-result.md) is still a
candidate, and its acceptance is not part of this Phase.

## Work Stack

| ID | Stage | Outcome | Status |
|---|---|---|---|
| KP-01 | Confirm the inventory | The table above is confirmed by running the existing specifications, and each gap below is accepted or dropped. | planned |
| KP-02 | Part of a source | A reference can point at a part of Information, such as a field or a passage. `KnowledgeSourceRef` holds only a kind, a value and a URI. | planned |
| KP-03 | Context | It is decided whether the present reference to a context is enough, or whether a generic type for purpose, time, place and conditions is needed. | planned |
| KP-04 | Interpretation and mapping | It is decided whether the existing semantic types and correspondences can hold an approved interpretation or mapping with its context and grounds. A new type is added only if they cannot. | planned |
| KP-05 | Role | The allowed roles are defined, or the plain text is kept with a reason. No role is named Fact, because Fact is a stage of its own. | planned |
| KP-06 | Trace | An Idea is traced to the part of the Information it came from, and back, within the caller's permission. | planned |
| KP-07 | Executable specifications and closure | The added types keep their content through storage and projection, existing stored results stay readable, and no duplicate model remains. | planned |

Each implementation subphase should remain within approximately six hours of focused
implementation where practical.

## Acceptance

- Canonical Phase 61 Information remains the single Information foundation.
- An added type extends the existing types. No second graph and no second store is introduced.
- An Idea can be traced to its source, including the part of the source, using only CNCF types.
- A test caller can represent Information, its approved meaning and the resulting Idea using only
  CNCF contracts.
- CNCF has no dependency on the consumer Components or on domain-specific BoKs.
- Executable specifications cover the round trip and the trace.

## Non-Goals

- The function that makes Ideas, their versions, and the rename of the Knowledge types.
- Facts, the FactSpace and the Rule Engine.
- The IdeaSpace, search and matching of meanings.
- Distillation, context shift, structural analogy, abductive projection and exploration of
  knowledge gaps.
- Prompts or other behavior of generative AI.
- Moving CaptureSession or CaptureItem into CNCF without a separate explicit decision.
- Vocabulary for books, museums or agriculture.

## Planning References

- [CNCF Idea Primitives Provisional Specification](../notes/knowledge-primitives-provisional-specification.md)
- [Replan of Phase 79](../journal/2026/12/2026-12-27-idea-primitives-replan.md)
- [Phase 61 - Information CML Runtime Canonicalization](phase-61.md)
- [Phase 61.6 - Information Canonical Closure](phase-61.6.md)
- [CNCF Development Strategy](../strategy/cncf-development-strategy.md)
