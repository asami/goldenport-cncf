# Defining rules, functions and tables in CML

Date: 2026-12-24\
Status: Planning record for [Phase 127](../../../phase/phase-127.md). Proposals are not accepted contracts.

## Starting point

The findings below come from reading the CNCF and Cozy sources. No build or
CML example was run for them.

- RuleSets, expressions and decision tables are assembled in Scala code.
  Function calls, division, rounding and dates are outside the current
  expression set.
- CML has no function definition. A Rule section is not converted to a CNCF
  RuleSet.
- CCL, the CML expression language, exists as a design note from 2026-09-28.
  The [runtime note](../../../notes/ccl-constraint-execution-model.md) already
  lists the coexistence of interpreted evaluation and compiled projection as
  an open issue.
- Guideline has neither a specification nor an implementation.

## Decided by the owner

- Settle the specification first, then start implementation.
- A function body can be written as an expression in CML.
- The expression language is selectable. The default is not decided.
- External definitions can override functions.
- An expression written in CML should be projectable to a Scala implementation.
- A function follows the Strategy pattern. Ideally, loading an external
  definition adds an implementation.
- A table can come from an external configuration file or a database. Its
  default can be placed in CML.
- When an external table is configured but does not work, it is an error and
  the default is not used. Removing the setting restores the default.
- A Guideline stands beside Constraint and only warns.

## Open questions

| Question | Proposal | Main alternative |
| --- | --- | --- |
| Default expression language | CCL for rules, functions and guards | FEEL, which has JVM implementations but by default returns null on failure |
| Further languages | FEEL first, others on demand | Decide them all at the start |
| Function side effects | None; the current time is passed as an argument | Allow declared effects |
| Rules for external functions | The same as for tables: error when unusable, default when unset | Separate rules for functions |
| What an external function may contain | An expression, or the name of a Scala implementation already deployed | Compile code when loading |
| Running an external expression | Evaluate the checked expression tree | Generate and compile Scala when loading |
| Replacing a table | Replace all rows | Add or override single rows |
| Overlapping table rows | Error when loading | Priority or first match |
| External formats | YAML and JSON files first, plus one dedicated database form | CSV or arbitrary queries from the start |
| When a wrong setting is reported | At startup | At the first evaluation |
| Database unreachable after startup | Continue with the definitions already loaded and report the failure | Stop evaluation |
| Guideline form | A separate kind with its own warning result | A severity on Constraint |
| Approved versions and change Events | CNCF loads an approved version and emits an Event when the active definition changes | — |
| CML Rule conversion | To be drafted next | — |

Continuing after a later database failure does not contradict the decision
above, provided the loaded external rows stay in use: the CML default never
replaces them. The owner still has to confirm this reading.

## Why a separate Phase

Phase 32 is closed. Phase 114 defines typed evaluation contracts and
Phase 114.2 studies rules governed as Information. Neither owns how a
developer writes a function or table in CML, or how a deployment replaces it.
Adding that to either Phase would change its acceptance criteria. Phase 127
therefore owns this work and decides its relation to both in P127-01.
