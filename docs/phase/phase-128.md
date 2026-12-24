# Phase 128 — Fact Model and Inference Architecture

status=planned
planned_at=2026-12-24
execution_started=false
owner=CNCF
checklist=[Phase 128 checklist](phase-128-checklist.md)

This registration starts no implementation or Session. The specification is
settled and accepted before any implementation Step begins.

## Outcome

CNCF generates a versioned fact model from Knowledge in advance. A generative
AI, or any other authorized client, retrieves facts from it through MCP and
requests additional inference with admitted rules. Every fact keeps its class,
grounds, definition versions and the permissions of its source objects.

The design input is the draft
[inference architecture guide](https://github.com/asami/textus-technical-documentation/pull/1).
It awaits review and is not a normative contract. The
[planning rationale](../journal/2026/12/2026-12-24-fact-model-inference-plan.md)
records the direction already given and the points still open.

## Relationship to other Phases

- [Phase 114.1](phase-114.1.md) and [Phase 114.2](phase-114.2.md) are
  demonstrators. Phase 128 reuses their findings on evidence, projection,
  Drools and Jena, and adds no closure condition to them. Their results are an
  input to P128-01; an unfinished comparison is recorded as an open decision.
- [Phase 114](phase-114.md) owns typed evaluation. [Phase 32](phase-32.md) owns
  RuleSet, Fact and immutable WorkingMemory. The evaluator contract is reused.
- Rule functions, tables, CML RULE conversion and Guideline belong to the
  separately planned Phase 127. Phase 128 consumes two of its contracts: loading
  an approved rule version, and the Event raised when a definition is switched.
- The state machine alone decides transitions. Inference returns conclusions and
  starts no Operation, Event or Job by itself.

## Fact classes

| Class | Contents | Use as a rule premise |
| --- | --- | --- |
| Data | Content recorded in terms, Entities and Information | Yes |
| Derived | Conclusions of RDF-based inference and the rule engine | Yes |
| AI | Opinions and readings by generative AI | No |

The fact model holds data and derived facts. AI output is stored separately. A
person's confirmation returns it as data through knowledge-side registration.

## Delivery boundaries

- **P128-01 Specification.** Settle the fact classes, identity, versioning,
  disclosure and Operation contracts. Resolve or explicitly defer every open
  decision below. Implementation starts after acceptance.
- **P128-02 Fact representation.** Extend KnowledgeNode, KnowledgeRelationship
  and KnowledgeFact with class, typed value, role, position, premises and
  definition versions. Keep the existing materialization format readable. Do not
  add a second graph or Information model.
- **P128-03 Generation.** Translate a Knowledge snapshot into typed Facts and
  RDF input, evaluate, and hold an immutable version in KnowledgeWorkingSet form.
  The result is a rebuildable derivative and is not stored as an approved
  [Knowledge materialization](../spec/knowledge-materialization-result.md).
  Rebuild affected units after a source, type or rule change.
- **P128-04 Retrieval and authorization.** Provide Operations for facts, their
  network and their grounds, published through the existing
  [MCP boundary](../spec/mcp-server-boundary.md). Decide readability with the
  requesting user's current permission at the Operation entry and UnitOfWork.
- **P128-05 Dynamic inference.** Evaluate admitted RuleSets for one question with
  declared, typed conditions and only the premises that user can read. Bound
  calls, targets and time. Never write conclusions back to the fact model.
- **P128-06 Integrated acceptance.** Prove the book scenario below and record the
  handoff to Textus AI and SIE.

SIE owns RDF export and entailment. textus-bok owns term definitions. Textus AI
owns the AI runner. The knowledge-side architecture owns the Knowledge graph and
snapshot rules. Changes in those repositories need plans of their own.

## Disclosure rule

A derived fact is returned only when the user can read its subject and all of
its premises. Disclosure of a conclusion without its premises requires explicit
permission on the RuleSet conclusion. A hidden premise and an absent premise give
the same response, without existence, count or identifier. A missing premise is
unknown and is never evaluated as a negative fact.

## Acceptance scenario

This synthetic example uses Book B and a survey rule for publications before 1945.

| Step | Expected result |
| --- | --- |
| Catalog records 1920; generate | Book B is a Publication and a survey target, both derived with grounds |
| Dynamic inference with base year 1925 | Survey target, with 1925 shown as a condition; the fact model is unchanged |
| AI reads 1950 from the colophon | The opinion is stored as AI with a conflict; the conclusion is unchanged |
| A person registers 1950 | The Event triggers a new version in which Book B is not a survey target |
| A user who cannot read a premise asks | The derived fact is withheld and the response matches an absent fact |
| The year is missing | The result is unknown |

## Open decisions

1. Generative AI calling MCP during a new application flow conflicts with the
   Textus AI Phase 7 policy, under which CNCF gathers evidence before the call.
   Until Textus AI revises it, CNCF can call the same Operations first and pass
   their results as ordinary input. P128-01 to P128-05 do not depend on the revision.
2. Where a fact model is shared between several runtimes, and when a DataStore
   for derivatives becomes necessary.
3. The rebuild unit, and which questions must check source versions first.
4. Which conclusions may be disclosed without their premises, and who grants it.
5. How multivalued associations enter rules, given the current evaluator.
6. The Operation names. `getFact`, `getFactNetwork`, `explainFact` and
   `inferFacts` are provisional.

## Out of scope

Automatic chaining between inference engines, AI-authored rule execution, use of
AI opinions as premises, a rule-engine session or persistence layer, and writing
conclusions directly to Entities, terms or Information.
