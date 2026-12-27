# CNCF Idea Primitives — Provisional Specification

status=provisional
planned_at=2026-09-15
revised_at=2026-12-27
consumers=textus-knowledge-workbench, SIE, textus-fact-lens
phase=[Phase 79 - Idea Primitives Foundation](../phase/phase-79.md)

## Purpose

Define the domain-independent types that represent an Idea in CNCF. An Idea is the abstraction
over Information, BoK terms and Entities. It was first called Knowledge, and the CNCF types
keep that name in the source for now.

> CNCF owns the representation of Ideas, and makes and manages the Ideas for Information.
> Other Components own the decisions about meaning, the joining of Ideas and the making of Facts.

## Boundary

```text
Applications, generative AI
              ^
textus-fact-lens             Fact: FactSpace, FactScene
              ^
SIE                          Idea: candidates for matching, joined IdeaSpace
              ^
CNCF                         Idea: assembles, stores and versions the Ideas for Information
              ^
textus-knowledge-workbench   Information: a person confirms it and its meaning, then calls CNCF
```

The types in this note are used at the Idea stage and carry no behavior of these Components.
The owner of distillation, context shift, structural analogy, abductive projection and
exploration of knowledge gaps is not decided, and they are outside Phase 79.

## Result and process

A durable result is kept apart from the process that creates it. These types hold results: an
Idea, its approved meaning, its grounds and its source. A candidate for a match, a search, a
prompt or a review is a process and is not represented here.

## Types

| Concept | State in CNCF | Direction |
| --- | --- | --- |
| Information | Canonical since Phase 61 | Do not duplicate |
| Idea | `KnowledgeNode`, `KnowledgeRelationship`, `KnowledgeFrame` | Use as they are |
| Stored Idea | `KnowledgeMaterialization` | Use. Versions and the state of approval belong to Phase 114 |
| Evidence, provenance | `KnowledgeEvidence`, `KnowledgeProvenance` | Use as they are |
| Part of a source | Only a kind, a value and a URI | Missing. Add a reference to a field or a passage |
| Context | Only a reference to its owner, identity and revision | Decide whether the reference is enough |
| Interpretation, mapping | No type of their own. Semantic types and correspondences exist | Try the existing types first |
| Role | Plain text on a node | Define the values or keep the text |

Two existing names need care. `KnowledgeFact` is a statement inside the graph and is not a Fact
of the Fact stage. The Component Knowledge types carry documentation and resources of a
Component and are not Ideas.

## Rules

- A role is not named Fact. A hypothesis or prediction of generative AI is not an Idea until a
  person confirms it and it is registered as Information.
- A generic context may hold actor, time, place, purpose, conditions and references. The choice
  of BoK used to interpret Information is not part of it.
- An Idea identifies its origin well enough for a person to review it. The existing journal,
  execution and Entity identity are used, and no second history is created.
- There is no second Information model, graph, store or identity.
- CNCF depends on none of the Workbench, SIE, `textus-fact-lens` or an application BoK.

## Trace

```text
Idea
 -> approved meaning and its grounds
 -> Information, and the part of it
 -> source of the Information
```

The existing repository finds a stored result by an exact source version or by a node. The trace
to a part of a source, and from that part back to the Ideas, is missing.

## Open

- Whether a generic context type is needed.
- Whether an interpretation or a mapping needs a type of its own.
- Which roles are allowed.
- Whether CaptureSession belongs in CNCF or in the Workbench.

## Acceptance direction

Phase 79 is complete when a caller can represent Information, its approved meaning and the
resulting Idea with only CNCF types, and can trace the Idea to the part of the source it came from.
