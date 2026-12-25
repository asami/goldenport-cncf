# Standard Rule Model Provisional Specification

Status: provisional, no implementation\
Date: 2026-12-25\
Plan: [Phase 114](../phase/phase-114.md) Stage 2. P114-04 turns this note into a specification.

Each section marks its content as **Decided** (by the owner), **Proposed** or
**Open**. Proposed and open content is not a contract. The
[planning journal](../journal/2026/12/2026-12-24-rule-and-inference-plan.md) keeps
the questions with their alternatives, and the
[design history](../journal/2026/12/2026-12-25-rule-and-fact-design-history.md)
tells how the decisions were reached. The
[Idea and Fact architecture](idea-and-fact-space-architecture.md) covers where
Facts come from.

## Scope

This note covers how CNCF represents, loads and evaluates rules. Cozy owns the
CML grammar, expression checking and Scala generation. The CML shown here is
provisional. Authorization stays outside the Rule Engine, and Production rules
are not included.

## Principles

**Decided**

- The standard rule model is the CML description of rules as objects. The
  Component manages it.
- Rules are not in operation yet. Do not consider compatibility, and keep the
  structure simple.
- Settle the specification before implementation starts.

## Structure

**Decided:** a Rule is a Function and Metadata. A decision table is a form of the
Function body, not a kind of rule. Only the body can be replaced from outside.

**Proposed:** the type names, and evaluating this model directly.

```text
RuleSet             identifier, version, Rules
└ Rule              identifier
   ├ RuleFunction   parameters (Fact), value type, body
   │                body = expression | table | external implementation
   └ RuleMetadata   kind, target, applicability condition, validity period,
                    explanation, grounds, message

RuleEngine.evaluate(RuleSet, Facts) -> one RuleResult for each Rule
RuleResult
├ value               what the Function returned
└ RuleResultMetadata  status, reason, references to the Facts used,
                      definitions and versions used
```

What changes the computed result belongs to the Function. What only changes how
the result is used belongs to the Metadata. One Function can serve a Constraint in
one rule and a Guideline in another.

The accepted Metadata also contains a rule priority. Removing it is proposed: it
only orders processing, and has no effect on the result once all violations are
collected and a derivation cannot overwrite. **The owner has not confirmed this.**

RuleProgram, RuleDefinition, RuleFamily, RuleExplanation, the result types for each
kind, Agenda, the Subsystem RuleSet descriptor and the separate InferenceEngine SPI are
removed in this proposal. The planning
journal gives the reason for each.

## Kinds and results

**Decided:** the kinds are Constraint, Guideline, Calculation and Derivation. A
Guideline only warns.

**Proposed:** the result types and handling.

| Kind | Function result | Handling |
| --- | --- | --- |
| Constraint | Boolean, exactly one | False is a violation. All violations are collected, then processing stops |
| Guideline | Boolean, exactly one | False is a warning. Processing continues |
| Calculation | Any type | Returned as a value. No Fact is added |
| Derivation | Any type, at most one | The Metadata names the target and attribute, and the value becomes that Fact. No value derives nothing |

A report-only Constraint is removed in this proposal, which also needs the
owner's confirmation. A mismatch between kind and result type is an error during
generation, or when an external body is loaded.

## Unknown

**Decided:** a missing attribute, or one whose sources conflict, makes the result
unknown. Unknown is kept apart from not matched.

**Decided for tables:** when a row has a condition on an unknown column, the result
is unknown and no other row is selected. A row can state that it accepts unknown.

**Proposed:** the applicability condition decides whether the Function is called.

| Applicability condition | Function | Result |
| --- | --- | --- |
| True | Called | The Function result |
| False | Not called | Not matched |
| Unknown | Not called | Unknown |

- A conjunction is false as soon as one part is false, even if another is unknown.
- The validity period is compared with a reference date given as a condition, not
  with the current time.
- On unknown, a Constraint also stops processing, with a reason separate from a
  violation. A Guideline reports it and continues. A Calculation or Derivation
  produces neither a value nor a Fact.

## Value and result metadata

**Decided**

- A Constraint or Guideline that is false gives its reason. The Functions of the other
  kinds give a reason too.
- The value of a Function and its metadata are kept apart.

**Proposed:** a Function declares and returns the type of its value only. The reason and
the rest of the metadata belong to the evaluation result. `RuleMetadata` is part of a
rule definition. `RuleResultMetadata` is made by each evaluation, and is a different type.

| RuleResultMetadata | Content |
| --- | --- |
| Status | Evaluated, not matched or unknown |
| Reason code | What decided the result: the position of the condition, the selected row, or a code of the external implementation |
| Reason description | A short text for developers and audit, without Fact values |
| Facts used | Identifier, version and attribute of each Fact, without its value |
| Definitions used | Rule identifier and RuleSet version. For the Function, its implementation, source, version and language, with the digest of an external definition |

| Body or status | Where the reason comes from |
| --- | --- |
| Expression | The conditions that decided the result. A condition that was not evaluated is not included |
| Table | The selected row and the columns compared, or the fact that no row matched |
| External implementation | The implementation gives it separately from the value |
| Not matched | The applicability condition that was false |
| Unknown | The missing or conflicting attributes |

- Generated Scala and the runtime evaluator give the same reason as well as the same
  value.
- An expression that calls another Function uses only its value. Reasons are not nested.
- A failure is a Consequence, not a result with a reason.
- The text for users is the message in RuleMetadata.
- The grounds of a derived Fact come from RuleResultMetadata. No second provenance
  structure is kept.

Today RuleExplanation lists every Fact identifier in the expression with a fixed summary,
so it does not tell which condition was false. The same explanation is also held twice, in
the overall list and in the result for each kind. One result for each Rule replaces both.

**Open, with a proposal**

| Question | Proposal | Alternative |
| --- | --- | --- |
| Where unknown and not matched are held | In the status, with no value. The value keeps its declared type, and a Derivation without a value stays distinct from unknown. Creating a result checks that only an evaluated result has a value | As cases of the value. They are harder to overlook, but evaluation concerns enter the value type |
| How an external implementation gives its reason | A `reason` operation beside `apply`. It takes the same arguments and the value. Without it, the implementation name is the only reason | A recorder passed as an argument. The work is done once, but the Function is no longer free of side effects |

A separate `reason` repeats part of the decision, and an implementation can give a reason
that disagrees with its value. Tests check this. Generated Scala has both operations, made
from the same expression.

### Disclosure of a reason

**Proposed:** a copied value could reach a user without permission, or stay in a log. The
result metadata therefore holds references only, in line with the present RuleProjection, which
does not expose Fact values. The engine does not check permission.

- The caller looks up a value in the immutable Facts that it passed to the engine.
- A user sees only the message by default. A message embeds no Fact value.
- The code, Facts and description are shown, with values, only to someone who can read
  every Fact used. Otherwise the details are withheld without revealing that a hidden
  premise exists.
- Traces and logs keep the Rule identifier and the status only.
- A value can be looked up later only while the referenced version is kept. An Operation
  that must keep the values for audit stores them in a protected record.

## Facts

**Decided:** a Fact is the basic unit of meaning that the Rule Engine handles. It is
an abstraction with two forms.

| Form | Content |
| --- | --- |
| Object (primary) | One object is one Fact as it is |
| Triple | term/predicate/term, for content from RDF |

A Fact is either data or derived. A conclusion of generative AI is not a Fact; it is
unconfirmed AI explicit knowledge.

**Proposed**

- No name-and-value form remains. A condition such as a base year is an attribute of
  a condition Value Object.
- An object enters as an immutable copy with its identifier and version, taken
  before evaluation. `EntityRecordSnapshot` is a possible base. The caller also
  supplies the related objects; the engine reads no database.
- Premises bind variables. The same variable means the same term, and a term and an
  object are joined by identifier.
- An association with several values needs an explicit quantifier.
- A derived result is a triple by default, or an object when the rule declares a
  Value Object. The source object is never changed.
- Class and grounds are held for each attribute, because one object can mix data and
  derived values.
- A typed literal counts as a term.

## Writing rules in CML

**Decided:** a Function body can be written as an expression in CML, and should be
projectable to Scala.

**Proposed:** separate FUNCTION and RULE sections. A RULE refers to a Function by
name. A body used by one rule can be written inside that RULE and cannot be
referenced from others. Giving both or neither is an error.

```text
# FUNCTION

## publishedAfterSource

- OUTPUT :: boolean
- EXPRESSION :: book.publicationYear >= source.publicationYear

### PARAMETER

| name   | type | multiplicity |
|--------+------+--------------|
| book   | Book | 1            |
| source | Book | 1            |

# RULE

## PublishedAfterSource

- KIND :: constraint
- PREMISE :: book : Book
- PREMISE :: source : Book
- PREMISE :: (book, basedOn, source)
- WHEN :: book.status = "published"
- VALID_FROM :: 2027-01-01
- MESSAGE :: The publication year is earlier than that of the source book.
- FUNCTION :: publishedAfterSource(book, source)
```

## Functions

**Decided**

- The expression language is selectable.
- A Function follows the Strategy pattern. Ideally, loading an external definition
  adds an implementation.

**Proposed**

- CCL is the default language and FEEL the first alternative. CCL is a
  [design note](ccl-constraint-execution-model.md) without an implementation, and
  CNCF does not redefine its syntax or types.
- A Function has no side effects and no access to the execution context. The current
  time and database values are passed as arguments.
- Rounding happens only in `round` and `divide`, which state scale and mode. `and`
  and `or` evaluate from the left and stop when the result is known. The present
  evaluator always evaluates both sides.
- A failure is a Consequence, separate from false and from a missing value.
- A CCL expression in CML runs as generated Scala. An external expression arrives at
  runtime, so CNCF evaluates its checked tree. Both use one checked expression, one
  set of numeric and date operations, and one shared set of test cases.

## Tables

**Decided:** default rows can be placed in CML, and rows can come from a
configuration file or a database.

**Proposed**

- The Function declares its columns, their types and the matching. The declaration
  also binds external rows.
- An external table replaces all rows.
- `*` accepts any value. An empty input cell is an error.
- Rows that overlap without a deciding row priority or specificity are an error when
  loading. Today the row identifier decides.
- `COMPLETE :: true` declares that every input matches a row.

## External definitions

**Decided:** functions and tables can be replaced from outside. For a table, a
configured definition that does not work is an error and the default is not used;
removing the setting restores the default.

**Proposed**

- Functions follow the same rule as tables.
- One setting selects the source for each Function, under
  `textus.rule.function.<name>`, with `source` as `file`, `db` or `bundled`.
- An external definition is loaded into the standard rule model form, checked, and
  then replaces the body. Loading and switching happen once, after every check
  passes. A failed load changes nothing.
- It can hold a CCL or FEEL expression, table rows, or the name of a Scala
  implementation already deployed. It cannot hold Scala or JavaScript code.
- A wrong setting is reported at startup. After a later failure, the definitions
  already loaded stay in use and the failure is reported. The CML default never
  replaces them.
- Loading is a CNCF function outside the engine. A change of the active definition
  raises an Event.

| Definition | Authority | Version | Approval |
| --- | --- | --- | --- |
| Rules and default bodies | CML of the Component | Component version | Component review and release |
| File | The file | Version in the file, with a digest | Change control of the file |
| Database | The database | Stored version, with a digest | An Operation of CNCF; only approved versions are loaded |

## Open

- An expression that uses an optional attribute without checking that it exists. CCL asks
  the author to state how absence is read, while the decision for rules is unknown. As a
  proposal, CCL stays as it is and rule evaluation, outside the expression, returns
  unknown. The alternative is an error when the expression is checked.
- Syntax for rules across objects and triples.
- Aggregation over several values.
- Conversion of a CML RULE into this model, and the Cozy Phase for it.
- How the checked CCL expression library is shared by Cozy (Scala 2.12) and CNCF
  (Scala 3).
