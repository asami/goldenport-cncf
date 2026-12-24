# Phase 127 checklist — Rule Definition: Functions, Tables and CML Rules

status=planned

Acceptance criteria for [Phase 127](phase-127.md). All items are OPEN. Items
from P127-02 onward are provisional: P127-01 confirms or rewrites them, and
none starts before P127-01 is accepted.

## Stage Status

- Current status: OPEN
- Owner: CNCF
- Update rule: Mark an item DONE only with linked evidence. Record a decision
  in the journal and the specification before marking its P127-01 item.

## P127-01 — Settle the specification

- [ ] P127-01: The owner accepts an answer to every open question in the [planning journal](../journal/2026/12/2026-12-24-rule-definition-functions-and-tables.md), with its reason.
- [ ] P127-01.b: Function specification accepted: declaration, types, expression languages, side effects, implementation selection and failures.
- [ ] P127-01.c: Table specification accepted: columns, matching, default rows, external sources, replacement and checks.
- [ ] P127-01.d: Conversion from a CML Rule to a CNCF RuleSet specified for each rule family.
- [ ] P127-01.e: Guideline result specified, separate from a constraint violation.
- [ ] P127-01.f: Differences between the current specification and implementation resolved or assigned: GUARD expressions, the evaluation-order record, and descriptor conditions and outputs that are read but not evaluated.
- [ ] P127-01.g: Relation to Phases 114 and 114.2 decided and the outcome of PR 6 rechecked.
- [ ] P127-01.h: Loading of an approved definition version and the Event on a change of the active definition specified. RuleSet can later accept declarations for evaluation timing, accepted dynamic conditions and conclusion-only disclosure without breaking existing definitions.
- [ ] P127-01.i: Cozy handoff agreed and implementation explicitly authorized by the owner.

## P127-02 — Functions

- [ ] P127-02: A rule expression calls a function through its declared name and types only.
- [ ] P127-02.b: Generated Scala and the runtime evaluator return the same value or failure for one shared set of cases, including decimal rounding, absent values, and short-circuit `and` / `or`.
- [ ] P127-02.c: The result evidence names the implementation and version used.

## P127-03 — Decision tables

- [ ] P127-03: A table with rows defined in CML evaluates without external configuration.
- [ ] P127-03.b: Rows from a file and from a database evaluate under the same declared columns and types.
- [ ] P127-03.c: The result evidence names the table source and version used.

## P127-04 — External definitions

- [ ] P127-04: An unreachable, malformed or wrongly typed configured table is an error. The CML default is never used in its place.
- [ ] P127-04.b: Removing the setting restores the CML default.
- [ ] P127-04.c: External function definitions follow the rules accepted in P127-01 and cannot run arbitrary code.
- [ ] P127-04.d: A failed load leaves the registered implementations and the current selection unchanged.
- [ ] P127-04.e: Only an approved definition version is loaded, and a change of the active definition emits the Event specified in P127-01.

## P127-05 — CML rules and Guideline

- [ ] P127-05: A Rule generated from CML and the equivalent RuleSet built in Scala give the same result.
- [ ] P127-05.b: An unsupported construct is reported during generation with its CML source position.
- [ ] P127-05.c: A Guideline produces a warning, and the result carries no violation because of it.

## P127-06 — Qualification

- [ ] P127-06: One documented example runs from CML to an explained result with default, file and database definitions.
- [ ] P127-06.b: Negative cases, focused tests, the full test gate and independent review pass.
