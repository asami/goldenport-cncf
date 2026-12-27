# Fact, Idea and Information Architecture

Status: design note, no implementation\
Date: 2026-12-25\
Plan: [Phase 114](../phase/phase-114.md) Stage 3

This note records the architecture from the viewpoint of CNCF: what CNCF makes,
what it hands over and which contracts it defines. Decisions by the owner are marked
**Decided**; everything else is a proposal or open. The
[standard rule model](standard-rule-model-provisional-specification.md) covers rules
and the forms of a Fact.

## Three stages: Information, Idea and Fact

**Decided.** `textus-knowledge-workbench` and `textus-fact-lens` stand at the two ends. The
Workbench is where people confirm and register Information. `textus-fact-lens` is where
applications and generative AI receive Facts.

```text
Workbench ─> Information (CNCF) ─┐
             Entities    (CNCF) ─┼─ Ideas ─> IdeaSpace ── common criteria ──> FactSpace ── user context ──> FactScene
             Terms   (textus-bok)┘           (SIE)                      (textus-fact-lens)                      │
                                                                                                               MCP
```

| Name | Meaning |
| --- | --- |
| Information | Knowledge that a person has confirmed and registered through the Workbench. CNCF stores it |
| Idea | The abstraction over Information, BoK terms and Entities |
| IdeaSpace | The whole of the joined Ideas |
| Fact | The basic unit of meaning that the Rule Engine handles |
| FactSpace | The whole of the Facts made from the IdeaSpace under criteria common to every user |
| FactScene | What is made from the FactSpace for a user context and parameters such as interests |

Facts are a stage above Ideas. Rules extend Facts. A group of Facts is the base for
generative AI, whose conclusions are unconfirmed AI explicit knowledge. A conclusion
becomes an Idea only after a person confirms it and it is registered as Information in the
Workbench. This closes the cycle from Fact back to Information.

The existing CNCF Knowledge types keep their names and represent Ideas. The relation
of the IdeaSpace to the existing `KnowledgeSpace` is open.

## Responsibilities

**Decided**

| Component | Responsibility |
| --- | --- |
| CNCF | Stores Information. Makes the Ideas for Information and Entities. Provides the Rule Engine |
| textus-bok | Makes the Ideas for terms |
| `textus-semantic-integration-engine` (SIE) | Builds and searches the IdeaSpace. Connects RDF information to derive new Facts. Does not use the Rule Engine |
| [`textus-fact-lens`](https://github.com/asami/textus-fact-lens) (repository created, no implementation) | Builds the FactSpace internally, makes a FactScene and provides it through MCP. Read-only |
| `textus-knowledge-workbench` | Manages Candidates, and the approval, registration and revision of Information. Does not edit terms, Entities or rules. Candidates are not Ideas |
| Lake | Manages Material, which is not an Idea |

The Rule Engine has two uses: business decisions in CNCF Operations, and deriving
Facts in `textus-fact-lens`. An Operation passes its own objects as Facts and does not
need a FactSpace.

## What CNCF makes

### Ideas for Information

CNCF converts registered Information and passes it to SIE. The base is the existing
`InformationToKnowledgeProjection`, which starts from the CNCF `Information` model.

The Information of `textus-knowledge-workbench` is an Entity that the Workbench defines and
that the CNCF data store persists. This comes from reading its source at `41056be`, without
running it. Two points follow and are open:

- How CNCF recognizes this Entity as Information and converts it into Ideas.
- What raises the change Event. Registered Information cannot be changed there, and no
  Operation for revision or withdrawal was found.

### Ideas for Entities

**Decided:** only the Entities and attributes that a Component declares become Ideas.
This keeps internal business data from being passed on by accident.

No conversion from an Entity was found in the CNCF source, so this is new work, shared
by every Component. The form of the declaration is open.

### Change and rebuild

As a proposal, a change of the source raises an Event, and a CNCF Job passes the
changed Ideas with their versions. When the version of the IdeaSpace or of a rule
changes, a CNCF Job asks `textus-fact-lens` to rebuild the FactSpace. A validity
period can also start or end without any change, which needs a rebuild too.

## Contracts that CNCF defines

**Decided:** CNCF connects to SIE through an SPI.

**Proposed**

- **IdeaSpace SPI:** update the IdeaSpace and report its status, obtain a snapshot, and
  search it. A search that derives Facts from RDF keeps recorded and derived content
  apart and returns the premises. Provider types do not appear in the SPI. Whether
  this derivation is a search or a separate operation is open.
- **Source-read decision:** the Component that owns a source answers whether the
  current user may read an object. No answer means that the Fact is withheld.
- **Knowledge representation:** the types gain fact class, typed value, role, position,
  premises and definition versions. No second graph or Information model is added.
- **Rule evaluation:** `textus-fact-lens` calls the RuleEngine SPI with a RuleSet
  identifier and version and declared conditions. A RuleEngine implementation does not
  call back into the IdeaSpace SPI. The [Conclusion of a rule result](standard-rule-model-provisional-specification.md#value-and-result-metadata)
  holds references to the Facts used, and `textus-fact-lens` decides who may see them.

Unknown, refusal and failure are kept apart, without revealing that a hidden premise
exists.

## Outside CNCF

Plans in the related projects, all before implementation: SIE Phase 8 (IdeaSpace),
textus-bok Phase 11 (Ideas for terms), `textus-fact-lens` Phase 1 and Textus AI Phase 11
(FactScene as input). For the rule model, Cozy Phase 99 covers FUNCTION and RULE in CML.

Storage and rebuild of the FactSpace, the common criteria, narrowing by user, the order
of the engines and MCP Operations belong to `textus-fact-lens`. Joining, matching, RDF
translation and RDF inference belong to SIE.

## Open

- Operations, names and form of the handover in the IdeaSpace SPI.
- How Workbench Information becomes Ideas, and what raises its change Event.
- Whether the IdeaSpace SPI replaces the existing `KnowledgeEngineProvider` SPI, in which
  a provider receives Information and converts it itself, and how it relates to the
  [Phase 73](../phase/phase-73.md) Component Knowledge contribution.
- Who grants permission to disclose a conclusion without its premises.
- Whether an AI judgment can support a final decision as declared Evidence.
- How textus-bok passes its Ideas to SIE.
