# Phase 127 — Rule Definition: Functions, Tables and CML Rules

status=planned
planned_at=2026-12-24
execution_started=false
owner=CNCF
checklist=[Phase 127 checklist](phase-127-checklist.md)

## Goal

Let an application developer define a rule in CML, with calculation functions
and decision tables, and run it on the existing CNCF Rule Engine. A deployment
can replace a function body or a table without rebuilding the Component.

Today a RuleSet is assembled in Scala code. CML has no Rule or function
definition that reaches the runtime, a rule expression cannot call a function,
and an external table cannot be loaded.

## Specification gate

The specification is settled before any implementation starts. P127-01 is that
gate: P127-02 through P127-06 stay OPEN and unstarted until the owner accepts
its result. This registration starts no Session and changes no code or
specification.

The [planning journal](../journal/2026/12/2026-12-24-rule-definition-functions-and-tables.md)
separates what the owner has decided from what is only proposed. A proposal
there is not an accepted contract.

## Work

| Step | Work | Observable outcome |
| --- | --- | --- |
| P127-01 | Settle the specification | Every open question in the journal has an accepted answer; the design and spec documents, and the Cozy handoff, are agreed |
| P127-02 | Functions | A rule calls a declared function without knowing which implementation runs; generated Scala, handwritten Scala and an external expression are interchangeable |
| P127-03 | Decision tables | A table declared in CML supplies the default rows; a configured file or database supplies them instead |
| P127-04 | External definitions | A configured definition is checked and added when loaded; an unusable one is an error, and removing the setting restores the default |
| P127-05 | CML rules and Guideline | A Rule written in CML becomes a CNCF RuleSet; a Guideline reports a warning and never a violation |
| P127-06 | Qualification | One example runs from CML to an explained result, with the default and with external definitions, including the failures |

## Boundaries

- **Existing engine.** Extend the [current runtime contract](../spec/rule-engine-inference-runtime.md).
  Do not add a second rule engine. [Phase 32](phase-32.md) stays closed.
- **No lookup during evaluation.** Loading takes place outside the engine.
  Evaluation receives resolved definitions and reads no file, database or
  configuration.
- **Cozy.** Cozy owns the CML grammar, expression checking and Scala
  generation. CNCF owns the runtime contracts, loading, evaluation and
  evidence. P127-01 produces the handoff. A Cozy Phase is registered
  separately in that repository.
- **Expression language.** [CCL](../notes/ccl-constraint-execution-model.md)
  is a design note with no implementation. CNCF must not redefine its syntax
  or types.
- **[Phase 114](phase-114.md).** It owns the typed Predicate, Selection and
  Value contracts and the evaluation SPI. P127-01 decides which of them this
  Phase consumes and the order of the two Phases.
- **[Phase 114.2](phase-114.2.md).** It studies how rules are described and
  governed as Information. This Phase consumes any approved result and does
  not decide it.
- **Inference work.** A separate plan for fact models and inference is
  proposed as Phase 128 in [PR 7](https://github.com/asami/goldenport-cncf/pull/7).
  It relies on two results from here: loading an approved version of a rule
  definition, and an Event when the active definition changes. P127-01
  specifies both and leaves room for later RuleSet declarations that Phase 128
  defines.
- **Production rules.** Their removal is a separate change,
  [PR 6](https://github.com/asami/goldenport-cncf/pull/6), open on 2026-12-24.
  P127-01 rechecks its outcome. No Step here adds a production rule.

## Not in this Phase

- Inference over knowledge graphs, generated fact models, MCP access and
  generative AI. They are planned separately.
- Authorization policy, state transitions and process control.
- A rule-authoring UI, and running arbitrary code from a file or database.

## Schedule

Deferred. The execution order against Phases 114, 114.1 and 114.2 is decided
when P127-01 is accepted. Work already in progress keeps its priority.
