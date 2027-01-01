# Phase 114 - Typed Domain Rule Evaluation and Rule Definition

Status: PLANNED
Created: 2026-10-17
Replanned: 2026-11-26, 2026-12-24
Checklist: [Phase 114 acceptance](phase-114-checklist.md)

## Goal

Deliver a reusable typed Domain Rule evaluation mechanism, then let rules, functions and tables be defined in CML, with functions and tables replaceable from outside. Define the IdeaSpace SPI through which CNCF connects to the [semantic integration engine (SIE)](https://github.com/asami/textus-semantic-integration-engine). The three parts are separate Stages with separate acceptance.

| Stage | Result | Who waits for it |
| --- | --- | --- |
| 1. Typed evaluation | Predicate, Selection and Value contracts and the evaluation SPI | sm-workflow Phase 25.5, Textus AI Phase 10, Phase 114.1 |
| 2. Rule definition | Functions, decision tables, external definitions, Guideline and CML Rule conversion | No other Phase |
| 3. IdeaSpace SPI | The SPI, FactSpace rebuild request, source-read decision, Knowledge representation, Information and Entity handover, contract tests and a test implementation | [Phase 114.2](phase-114.2.md), SIE |

Stage 1 is released on its own. Stages 2 and 3 are not conditions for sm-workflow Phase 25.5, Textus AI Phase 10 or Phase 114.1 to start or close, and Stages 2 and 3 are accepted separately. The Stage 3 contract refers to a RuleSet only by identifier and version; Stage 2 implements loading it. Phase 114 itself closes after all three Stages.

The full hybrid evidence demonstrator remains in [Phase 114.1](phase-114.1.md), which is not a Phase 25.5 closure dependency.

## Specification before implementation

Each Stage starts implementation only after the owner accepts its specification. The [planning journal](../journal/2026/12/2026-12-24-rule-and-inference-plan.md) separates the owner's decisions from proposals. Its open questions stay open until recorded as decided. This plan changes no code or specification. Two provisional notes hold the design: the [standard rule model](../notes/standard-rule-model-provisional-specification.md) for Stage 2 and the [Idea and Fact architecture](../notes/idea-and-fact-space-architecture.md) for Stage 3. The [design history](../journal/2026/12/2026-12-25-rule-and-fact-design-history.md) records how they were reached.

## Stage 1 — Typed evaluation

- Reuse Phase 32 RuleEngine/InferenceEngine and JudgmentAction/Continuation boundaries where semantically appropriate. Define Predicate (Boolean), Selection (admitted candidate ID), and Value (domain-typed value) contracts independently of deterministic or AI implementation.
- Define a provider-neutral evaluation SPI with explicit decline, failure, invalid output and evidence/provenance; distinguish these from false. Preserve evaluation/action separation and prohibit direct persistent mutation.
- Textus AI implements the AI adapter outside CNCF core; OpenAI Structured Outputs is a provider implementation detail. Keep AI judgments distinct from facts and estimates. Validate domain types, candidate membership and constraints deterministically.
- External execution uses admitted CNCF capability/UoW and Safety Sandbox boundaries. Preserve deterministic bootstrap routing, authorization and audit; avoid recursive AI routing.
- Coordinate sm-workflow requirements, CNCF release, Textus AI integration and sm-workflow consumption within Phase 25.5. No temporary duplicate rule engine. Value is supported by CNCF; initial sm-workflow use prioritizes Predicate and Selection.
- Review the contracts once against Stages 2 and 3, so that functions, tables, warnings, externally supplied Facts and the two Fact forms can be added without breaking them. This review adds no later function to Stage 1.

### Acceptance

Deterministic fixtures for all three result types, invalid output, decline, authorization, provenance and provider substitution; Phase 32 regressions; reviewed SPI and integration contract. Coordinate live structured-output qualification in Textus AI and end-to-end sm-workflow qualification without requiring live AI for deterministic tests. No measured savings claimed before experiment.

Textus AI [Phase 10](https://github.com/asami/textus-ai-core/blob/main/docs/phase/phase-10.md) consumes the released SPI. Earlier versions of this plan named Phase 9, which closed on 2026-10-11 with a different scope.

## Stage 2 — Rule definition

The proposed mapping to the Stage 1 contracts is below. P114-04 confirms or changes it.

| Rule element | Contract |
| --- | --- |
| Constraint | Predicate; false is a violation |
| Guideline | Predicate; false is a warning |
| Calculation and Derivation | Value; a Selection when the result is one of admitted candidates |

A decision table is not a rule kind. It is one form of a Function body, and the kind of the rule decides the contract.

- **Standard rule model.** The CML description of rules as objects, managed by the Component. A Rule is a Function and Metadata. The Function takes Facts and returns a result without side effects; it declares its arguments and result type, and its body is an expression, a table or an external implementation. The Metadata says how the result is used: the kind (Constraint, Guideline, Calculation or Derivation), target, applicability condition, validity period, explanation, grounds and message. Several rules can use one Function. CNCF evaluates the model as it is and records the versions used; it holds no authoritative rule. Its version is the Component version. As a proposal, an external expression or table is loaded into the same model form before it replaces the default.
- **One simple structure.** Rules are not in operation yet, so compatibility is not kept: there is no adapter, no migration period and no second set of types. RuleProgram, the rule priority and the report-only Constraint are removed, and one RuleEngine SPI replaces the pair of RuleEngine and InferenceEngine, because evaluation already includes derivation (decided 2026-12-27). As proposals, the present Rule and RuleSet become the standard rule model, RuleFamily becomes RuleKind, and RuleDefinition, Agenda and the Subsystem RuleSet descriptor are removed. Each rule has one result: a value, not matched, or unknown. The [planning journal](../journal/2026/12/2026-12-24-rule-and-inference-plan.md) lists each removal with its reason.
- **Facts.** Fact is an abstraction with two forms: an object, which is the primary form, and a term/predicate/term triple. The current Fact is a concrete name-and-value type whose Record content expressions and tables cannot read, so this adds attribute access, variables and matching to the engine. The name-and-value form is removed.
- **Functions.** A function declares its name, argument types and result type. A rule depends on the declaration only, and an external definition replaces only the body. Scala generated from a CML expression, handwritten Scala and an external expression are interchangeable implementations.
- **Tables.** A table is a Function body. It declares its columns and types. CML can supply its default rows, and a configured file or database can supply them instead.
- **External definitions.** Loading takes place outside the engine and adds a checked implementation. Evaluation receives resolved definitions and reads no file, database or configuration. A configured external table that does not work is an error; removing the setting restores the default. Functions follow the same rule. A wrong setting is an error at startup, and loaded definitions stay in use after a later failure.
- **Evaluation by identifier.** A component such as `textus-fact-lens` requests evaluation of an approved RuleSet by identifier and version, with declared conditions kept apart from data Facts. The built-in engine is available at runtime without test wiring.
- **Versions.** Loading selects an approved definition version, and a change of the active definition raises an Event. The result evidence names the implementation or table source and its version.
- **Value and result metadata.** Every evaluation gives a reason, including for a Constraint or Guideline that is false. The value and the metadata of a result are kept apart, as `Consequence[Determination[T]]`, and a function with metadata is standardized in goldenport. A Determination holds a value and a Conclusion, and information that Conclusion lacks is added to Conclusion. goldenport-core also gains the type declaration `DeterminationFunction`. The Rule Engine records the Functions and versions that a rule depends on, because a function value does not hold them. As a proposal, CNCF adds only the rule-specific outcome. The Conclusion replaces RuleExplanation. It holds the values used in the decision, with confidential values masked, and refers to the Facts used. Stage 2 implementation then depends on a goldenport-core release with these types. That change is proposed as Phase 5 of goldenport-core in [its PR 1](https://github.com/asami/goldenport-core/pull/1), open on 2026-12-25, and Stage 1 does not wait for it.
- **Guideline.** A Guideline reports a warning and never a violation.
- **CML Rules.** A Rule written in CML becomes a RuleSet for the built-in engine. Mappings to Drools and Jena are studied in Phase 114.2 and are not produced here.

Cozy owns the CML grammar, expression checking and Scala generation. CNCF owns the runtime contracts, loading, evaluation and evidence. P114-04 produces the handoff; Cozy registers its own Phase. [CCL](../notes/ccl-constraint-execution-model.md) is a design note with no implementation, and CNCF does not redefine its syntax or types.

Production rules are not added. Their removal is a separate change, [PR 6](https://github.com/asami/goldenport-cncf/pull/6), open on 2026-12-24. [Phase 32](phase-32.md) stays closed.

## Stage 3 — IdeaSpace SPI

The architecture follows three stages: Information, Idea and Fact. `textus-knowledge-workbench` is the entrance, where people confirm and register Information, and `textus-fact-lens` is the exit, where applications and generative AI receive Facts. Between them, two spaces are kept apart. The IdeaSpace joins terms, Entities and Information, and SIE specializes in building and searching it, without the Rule Engine. The FactSpace holds the Facts made from the IdeaSpace under criteria common to every user, such as the versions, validity period, confirmation and rules applied. The planned read-only Component `textus-fact-lens` builds and holds the FactSpace internally. From it the Component makes a FactScene for a user context, including authentication and authorization, and for parameters such as interests, and provides it through MCP. It also derives the Facts with the Rule Engine. The Rule Engine itself stays in CNCF. CNCF connects to SIE through an SPI that CNCF defines. This Stage delivers the SPI definition, the two CNCF contracts it needs, the handover of Information and Entities as Ideas, the rebuild request, contract tests and a deterministic test implementation, and no production IdeaSpace or FactSpace.

- The proposed SPI covers three groups of operations: update the IdeaSpace and report its status, obtain a snapshot, and search it, including connecting RDF information to derive new Facts. SIE has this function, and `textus-fact-lens` uses it when it builds the FactSpace. P114-11 specifies its form as an operation. Finding Facts, their network and grounds, and dynamic inference are Operations of `textus-fact-lens` and are not in this SPI. P114-11 decides the exact operations and names.
- **Rebuild request.** When the version of the IdeaSpace or of a rule changes, a CNCF Job asks `textus-fact-lens` to rebuild the FactSpace.
- **Shared Rule Engine.** The one engine has two uses: business decisions in CNCF Operations, and deriving Facts in `textus-fact-lens`. SIE does not use it, because the engine handles Facts, which are a stage above the IdeaSpace. Each use has its own RuleSets, which the caller selects by identifier.
- **Ideas from their owners.** The owner of each source makes its part of the Ideas and passes it to SIE, which joins the parts. textus-bok makes the Ideas for terms, and CNCF makes them for Information, which it stores physically, and for Entities. For Information, CNCF has the function that makes, stores and manages the Ideas, and `textus-knowledge-workbench` drives it by calling the function after a person's decision. It builds on the existing conversion to the Knowledge model and the existing stored result, `KnowledgeMaterialization`. P114-11 decides its input, when an Idea is made, and revision and withdrawal. Ideas are needed both before and after approval of their meaning. Before approval, an Idea holds only the content of the registered Information, without candidates for its meaning. As a proposal, an Idea carries its approval state, and callers use approved Ideas only unless they choose otherwise. For Entities, no such conversion was found in the CNCF source, so it is new work, shared by every Component. A Component declares which Entities and attributes become Ideas, and nothing else is passed. P114-11 decides the form of the handover, including how a change Event starts it.
- Each Fact carries its class (data or derived), grounds, definition versions and FactSpace version. A conclusion of generative AI is unconfirmed AI explicit knowledge, not a Fact. Provider types do not appear in the SPI.
- As a proposal, SIE does not handle user permissions: `textus-fact-lens` narrows the Facts and passes on only the premises the user may read, with their content. P114-11 confirms this. The SPI and `textus-fact-lens` distinguish an unknown result, a refusal and a failure, without revealing that a hidden premise exists.
- **Source-read decision.** `textus-fact-lens` has to know whether a user may read a source object, and the Component that owns the source decides. CNCF defines a contract that answers this for the current user. No answer means that the Fact is withheld.
- **Knowledge representation.** The Knowledge types belong to CNCF. They gain fact class, typed value, role, position, premises and definition versions, while existing materializations stay readable. No second graph or Information model is added.
- `textus-fact-lens` calls CNCF rule evaluation through the RuleEngine SPI of Stage 2. A RuleEngine implementation does not call back into the IdeaSpace SPI.

SIE plans and owns joining the Ideas it receives, versions and snapshots of the IdeaSpace, matching across sources, translation of Ideas into RDF, RDF inference and search. `textus-fact-lens` owns the common criteria, building, storing and rebuilding the FactSpace, retrieval, grounds and dynamic inference, public Operations, MCP access and narrowing by user. `textus-fact-lens` also decides the order of the engines and integrates their conclusions. Each needs a plan of its own outside CNCF. Calling MCP from generative AI also depends on a review of the Textus AI Phase 7 policy and does not hold this Stage.

## Boundaries

Full SIE/RDF/embedding/analytics and Entity Space evidence integration belongs to Phase 114.1. A rule-authoring UI and running arbitrary code from a file or database are out of scope.
