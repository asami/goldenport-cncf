# Replan of Phase 79 as Idea Primitives

status=planning-decision
recorded_at=2026-12-27
phase=[Phase 79 - Idea Primitives Foundation](../../../phase/phase-79.md)
implementation_note=[CNCF Idea Primitives Provisional Specification](../../../notes/knowledge-primitives-provisional-specification.md)

## Why

Phase 79 was planned on 2026-09-15 to add types for knowledge and assigned the processing to a
framework outside Textus. Three things changed.

- The architecture became Information, Idea and Fact. The owner sees Idea as a rename of
  Knowledge in this sense.
- The owner placed the making and management of the Ideas for Information in CNCF, driven by
  `textus-knowledge-workbench`.
- The source already has the graph, evidence, provenance, a stored result and its repository.
  The original stages KP-02, KP-03 and KP-05 would have planned much of them again.

## Decided by the owner

- Phase 79 becomes the plan for the basic types of an Idea and keeps only what is missing.
- The function that makes the Ideas for Information belongs to Phase 114 Stage 3.
- The processes are assigned as in the table of the Phase document. Distillation, context shift,
  analogy, abduction and exploration of knowledge gaps stay undecided and outside the Phase.
- `KnowledgeFact` is left out of a rename to Idea.

## Kept from the decision of 2026-09-15

Representation is separated from processing, `Information` stays the single foundation, and CNCF
does not depend on a consumer. The assignment of processing in that decision is replaced.

## Not decided

The gaps listed in the Phase come from reading the source of 0.5.10. KP-01 confirms them before
any type is added. The scope and time of renaming the Knowledge types are decided in Phase 114.
