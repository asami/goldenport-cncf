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
[Fact, Idea and Information architecture](idea-and-fact-space-architecture.md) covers where
Facts come from.

## Scope

This note covers how CNCF represents, loads and evaluates rules. Cozy owns the
CML grammar, expression checking and Scala generation. The CML shown here is
provisional. Authorization stays outside the Rule Engine, and Production rules
are not included.

## Place in the Fact, Idea and Information architecture

The architecture has three stages: Information, Idea and Fact. `textus-knowledge-workbench`
is the entrance, where people confirm Information. `textus-fact-lens` is the exit, where
applications and generative AI receive Facts. The Rule Engine works at the Fact stage.

```text
Information                    Idea               Fact
textus-knowledge-workbench ──> IdeaSpace ───────> FactSpace ──> FactScene ──> applications,
  confirms and registers       (SIE)              (textus-fact-lens)          generative AI
  (stored by CNCF)                                  │ asks for derivation
       ^                                            v
       │                                          Rule Engine (CNCF) <── standard rule model
       │                                            ^                    (managed by the Component)
       │                                            │ asks for a decision, passes its own objects
       │                                          Operation (CNCF)
       └── a conclusion of generative AI, after a person confirms it
```

Terms from textus-bok and the Entities that a Component declares also become Ideas.

| Stage | Main Component | Relation to rules |
| --- | --- | --- |
| Information | `textus-knowledge-workbench`, with storage in CNCF | Rules do not take Information directly from here. The Workbench does not edit or approve rules |
| Idea | SIE. CNCF makes the Ideas for Information, driven by the Workbench | None. SIE builds and searches the IdeaSpace without the Rule Engine |
| Fact | `textus-fact-lens` | The Rule Engine takes Facts and adds the Facts that rules derive. They extend the FactSpace. As a proposal, they do not go back into the IdeaSpace |

- CNCF Operations also use the Rule Engine, for business decisions. They pass their own
  objects as Facts and need neither the IdeaSpace nor the FactSpace.
- Rules are neither Information, Ideas nor Facts. The Component that owns them manages them
  as the standard rule model.
- `textus-fact-lens` applies the user context when it makes a FactScene. The Rule Engine does
  not check permission.

The [Fact, Idea and Information architecture](idea-and-fact-space-architecture.md) describes
the stages and the contracts between them.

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

**Decided** on 2026-12-27: the engine evaluates this model directly, without RuleProgram and
without a separate InferenceEngine. **Proposed:** the type names.

```text
RuleSet             identifier, version, Rules
└ Rule              identifier (UniversalId), path
   ├ RuleFunction   parameters (Fact), value type, body
   │                body = expression | table | external implementation
   └ RuleMetadata   kind, target, applicability condition, validity period,
                    explanation, grounds, message

RuleEngine.evaluate(RuleSet, Facts) -> one RuleResult for each Rule
RuleResult[T] = Determination[RuleOutcome[T]]
├ value           evaluated with the value of the Function, not matched, or unknown
└ Conclusion      reason, Facts used and their values, definitions and versions used
```

What changes the computed result belongs to the Function. What only changes how
the result is used belongs to the Metadata. One Function can serve a Constraint in
one rule and a Guideline in another.

**Decided** on 2026-12-27: the Metadata has no rule priority. This replaces the earlier
accepted Metadata, which had one. It only orders processing, and has no effect on the
result once all violations are collected and a derivation cannot overwrite.

RuleDefinition, RuleFamily, RuleExplanation, the result types for each kind, Agenda and the
Subsystem RuleSet descriptor are also removed, as proposals. The planning
journal gives the reason for each.

## Kinds and results

**Decided:** the kinds are Constraint, Guideline, Calculation and Derivation. A
Guideline only warns.

**Decided** on 2026-12-27: the result types, and no report-only Constraint. A rule that should
only report is a Guideline. **Proposed:** the rest of the handling.

| Kind | Function result | Handling |
| --- | --- | --- |
| Constraint | Boolean, exactly one | False is a violation. All violations are collected, then processing stops |
| Guideline | Boolean, exactly one | False is a warning. Processing continues |
| Calculation | Any type | Returned as a value. No Fact is added |
| Derivation | Any type, at most one | The Metadata names the target and attribute, and the value becomes that Fact. No value derives nothing |

A mismatch between kind and result type is an error during
generation, or when an external body is loaded.

## Unknown

**Decided:** a missing attribute, or one whose sources conflict, makes the result
unknown. Unknown is kept apart from not matched.

**Decided for tables:** when a row has a condition on an unknown column, the result
is unknown and no other row is selected. A row can state that it accepts unknown.

**Decided** on 2026-12-27: when the result is unknown, a Constraint stops processing.

**Proposed:** the applicability condition decides whether the Function is called.

| Applicability condition | Function | Result |
| --- | --- | --- |
| True | Called | The Function result |
| False | Not called | Not matched |
| Unknown | Not called | Unknown |

- A conjunction is false as soon as one part is false, even if another is unknown.
- The validity period is compared with a reference date given as a condition, not
  with the current time.
- When a Constraint stops on unknown, the reason is separate from a violation. A Guideline reports it and continues. A Calculation or Derivation
  produces neither a value nor a Fact.

## Value and result metadata

**Decided**

- A Constraint or Guideline that is false gives its reason. The Functions of the other
  kinds give a reason too.
- The value of a Function and its metadata are kept apart.
- A function that carries metadata is standardized in goldenport, not in the rule types
  of CNCF. The evaluation result is `Consequence[Determination[T]]`, and a
  Determination holds a value and a Conclusion.
- What Conclusion already defines is used for the metadata. Information that it lacks is
  added to Conclusion, not to Determination or to another type.
- The function type `DeterminationFunction` is a type declaration, not an abstract class.
- Conclusion gets the three [extensions](#extensions-of-conclusion) below: values for a
  normal evaluation, facets for evidence and definitions, and a factory for success.

**Proposed:** `RuleOutcome`, and the mapping of each outcome to a Conclusion. How Fact
values are held is under [Confidential values](#confidential-values-in-a-reason). The five fields of Conclusion do not change.

```scala
// goldenport-core, package org.goldenport
final case class Determination[+T](value: T, conclusion: Conclusion) {
  def map[U](f: T => U): Determination[U] = copy(value = f(value))
}

type DeterminationFunction[-A, +T] = A => Consequence[Determination[T]]

// CNCF
enum RuleOutcome[+T] {
  case Evaluated(value: T)
  case NotMatched
  case Unknown
}
type RuleResult[+T] = Determination[RuleOutcome[T]]
```

`RuleMetadata` stays in CNCF as part of a rule definition. A caller that needs only the
value takes it from the Determination, with `f(input).map(_.value)`.

A trial with goldenport-core 0.4.3 and Scala 3.3.8 confirmed that a lambda and a generated
object can both be a DeterminationFunction, and that a function that calls another one can
receive it as an argument.

### Who records the definitions

A function value has no identifier or version. The side that registers or loads the
Function holds them, together with the source and the digest of an external definition.

- When a RuleSet is loaded, each Function that a body calls is resolved to the selected
  implementation and passed in. The body does not look it up during evaluation.
- The Rule Engine therefore knows every Function that a rule depends on, directly or
  through another Function. It writes the Rule, the RuleSet version and these Functions
  with their versions into `Facet.Definitions`.
- The list tells what the rule depends on, not what was called. With `and` and `or` a
  Function in the list may not have been called. The reason shows what decided the result.
- An external implementation can call other code that the engine cannot see. Only the
  implementation and its version are recorded, and its version must change when that code
  changes.
- An Operation that calls a Function without the Rule Engine obtains it from the registry,
  which adds the definitions to the Conclusion in the same way.

### How a Conclusion describes a rule result

`Interpretation.Kind.Success` exists, and a Conclusion with it has web code 200 whatever
its taxonomy is. Every rule result uses it, because the evaluation succeeded even when the
value is false. The value, not the Conclusion, tells whether a rule holds.

| Outcome | Phenomenon | Taxonomy | Severity |
| --- | --- | --- | --- |
| Constraint is false | Deviation | property / invalid | Error |
| Guideline is false | Deviation | property / invalid | Warn |
| Unknown, value missing | Deviation | property / missing | Error for a Constraint, Warn for a Guideline, otherwise none |
| Unknown, values conflict | Deviation | property / conflict | Same as above |
| True, calculated, derived or not matched | **Evaluation** (new) | value / **normal** (new) | None |

| Part of the Conclusion | Content |
| --- | --- |
| Cause kind | Policy for a rule that is false. Other results have none |
| `Facet.Reason` | What decided the result: the position of the condition, the selected row, or a code of the external implementation |
| `Facet.Message` | The message in RuleMetadata, without Fact values |
| `Facet.Evidence` (new) | Identifier, version and attribute of each Fact used |
| `Facet.Actual`, and the range or `Facet.Expected` | The value found and what was required, masked when confidential |
| `Facet.Definitions` (new) | Rule with its identifier, path and version, and Function with its version. The version of an external definition is its digest |
| Disposition | None in a result |

A Function does not know the kind of the rule that uses it. It returns a normal Conclusion
with its reason and evidence. The Rule Engine then sets the phenomenon, taxonomy,
severity, message and rule definition from the outcome and the kind.

**When processing stops:** a successful Conclusion must not go into `Consequence.Failure`
as it is, because the failure would have web code 200. One conversion in CNCF sets the
interpretation to DomainFailure and the disposition to FixInput, and removes the evidence and the values.
Several violations are kept in parallel, each with its own reason.

### Extensions of Conclusion

**Decided** by the owner on 2026-12-25.

| Addition | Why the present definitions are not enough |
| --- | --- |
| `Phenomenon.Evaluation` and `Taxonomy.Symptom.Normal` | Phenomenon has only Failure, Rejection, Incident and Deviation, and every Symptom names a problem |
| `Descriptor.Facet.Evidence` and `Descriptor.Facet.Definitions`, each holding a list of identifier, version and path | `Facet.Reference` takes a UniversalId, which does not cover a triple term or a rule name, and has no version. Separate Id and FieldPath facets lose their pairing |
| A factory for a successful Conclusion | The present factories make failures |

A trial with the released goldenport-core 0.4.3 and Scala 3.3.8 used temporary code
outside the repositories, with existing values in place of the additions:

- A false result had web code 200. After the conversion it had 400 for invalid and
  missing, and 409 for conflict. The detail code followed the interpretation.
- Two results of the same input were not equal with `==` because of the timestamp, but
  `isMatch` was true. Comparison of generated Scala and the evaluator uses `isMatch`.
- Two `Id` facets in one Cause could not be written as JSON. One facet must therefore
  hold the whole list.
- One evaluation with its Conclusion took about 0.4 microseconds on the test machine. The
  Conclusion is therefore always present, not optional.

### Rules in goldenport-core that need a change

| Document | Present statement | Change |
| --- | --- | --- |
| Observation specification | An Observation captures a factual failure record, and Taxonomy tells what is factually wrong | Also covers the fact that an evaluation was made |
| Conclusion reference | A Conclusion describes an error or abnormal state | Also explains a successful result |

Two statements stay as they are. An Observation must not enforce a business rule: here
RuleOutcome decides the handling. Severity is not a core field of Observation: it is set in
the optional Assessment, which may record it.

The [Consequence rules](https://github.com/asami/goldenport-core/blob/main/docs/rules/consequence.md)
forbid a result type parallel to Consequence. Determination and RuleOutcome are values that
do not represent a failure, so they are not parallel to it.

**Decided:** an operation normally returns `Consequence[Determination[T]]`. This is a
recommendation, not a restriction, and a Determination can be used on its own. Rule
evaluation always returns it inside Consequence, because an evaluation can fail.

The [goldenport-core plan](https://github.com/asami/goldenport-core/pull/1) proposes the
generic part as its Phase 5. The mapping for each rule outcome and the conversion to a
failure stay here.

### Where the reason comes from

| Body or outcome | Where the reason comes from |
| --- | --- |
| Expression | The conditions that decided the result. A condition that was not evaluated is not included |
| Table | The selected row and the columns compared, or the fact that no row matched |
| External implementation | The implementation returns it in the Conclusion, beside the value |
| Not matched | The applicability condition that was false |
| Unknown | The missing or conflicting attributes |

- Generated Scala and the runtime evaluator give the same reason as well as the same
  value.
- An expression that calls another Function uses only its value. Reasons are not nested.
- An evaluation that cannot be done is a `Consequence.Failure`, not a result with a reason.
- The text for users is the message in RuleMetadata.
- The grounds of a derived Fact come from the Conclusion. No second provenance
  structure is kept.

Today RuleExplanation lists every Fact identifier in the expression with a fixed summary,
so it does not tell which condition was false. The same explanation is also held twice, in
the overall list and in the result for each kind. One result for each Rule replaces both.

**Open, with a proposal**

| Question | Proposal | Alternative |
| --- | --- | --- |
| Where unknown and not matched are held | As cases of RuleOutcome in the value of a RuleResult. They cannot be overlooked, no value is left empty, and Conclusion stays free of rule terms. A Function still declares and returns only its own value type | From the taxonomy of the Conclusion, with an optional value |
| How an external implementation gives its reason | It returns a `Determination[T]`. The value and the reason come from one computation. An implementation that returns only a value is wrapped, and its definition becomes the reason | A separate `reason` operation, which repeats the decision and can disagree with the value |
| Interpretation of a false rule | Success. The value is false, and only stopping turns it into a failure | DomainFailure, which puts a failed Conclusion with web code 400 inside a successful Consequence |
| Definitions in the Conclusion | Every Function that the rule depends on, known when the RuleSet is loaded | Only the Functions that were called, which each body would have to report |
| Combining results | Only `map`, which changes the value and keeps the Conclusion. No `zip` or `flatMap` on Determination. An expression that calls another Function uses its value only | Join the Conclusions |

### Rule identification and structured errors

**Decided** by the owner on 2026-12-25:

- An error that a rule causes identifies the rule by a UniversalId. Apart from that, a
  location (path name) also identifies it. The path is a logical name in the component space.
- The range of a value and the kind of deviation are described as structure, not in a
  string message. String-only messages are deprecated and kept for compatibility only.

**Decided** by the owner on 2026-12-27:

- The path of a rule is written as the path of an Operation is, for example
  `/event-component/registration/within-capacity`.
- A row of a decision table is pointed to by its name, for example `.../rows/gold`.
- A Cozy tool generates the UniversalId once and writes it into the CML.

The details below that go beyond these points are proposals.

**The identifier**

- `RuleId` extends UniversalId with the kind `rule`. It is generated once and written in the
  CML RULE as `ID`. It stays the same when the rule is renamed, moved or changed.
- A Cozy tool generates it and writes it into the CML. Nobody writes it by hand. A build does
  not generate it silently, because each build would then make a new identifier.
- The major and minor labels are fixed, `cncf` and `rule`, as WorkflowDefinitionId does. A
  Component name is not used: a label allows no hyphen, while Component names are normalized to
  kebab case, and the label would be wrong after a move.
- The stable form of UniversalId is not used. It is made from the labels only, so it would
  have to carry the name of the rule and would change with it.
- A program compares the whole identifier and reads nothing from its parts. This keeps the
  rule in the [identifier specification](https://github.com/asami/goldenport-core/blob/main/docs/spec/canonical-id.md)
  of goldenport-core. What a person wants to read is in the path.
- A missing, malformed or duplicate identifier is an error when Cozy generates code and
  when the RuleSet is loaded. A copied RULE section is the likely cause of a duplicate.
  Two Components with the same identifier are found when both are loaded in one Subsystem.

**The path**

- The path starts at a Component in the ComponentSpace and follows the logical names:
  `/component/rule-set/rule`, for example `/event-component/registration/within-capacity`.
- It is written as the path of an Operation is: the same normalized segments, the same
  comparison of names (NamingConventions), and the same two forms, with slashes as a path and
  with dots as a selector. Rules get no notation of their own.
- The Component is named by its logical name, not by an instance. All instances of a
  Component have the same rules, and the version tells which definition was used.
- It is unique because a RuleSet name is unique in the Component and a rule name is unique
  in the RuleSet, after normalization.
- It changes when the rule is renamed or moved. A path in an error is the path in the
  version that the error names.
- The path in `Facet.Definitions` ends at the rule. `Facet.Reason` uses the same path and goes
  on to the part that decided the result, for example
  `/event-component/discount/member-discount/rows/gold`, with the row identifier and not
  its position. A file and line are not included; SourcePosition can hold them.
- `CanonicalPath` in the [path resolution specification](../spec/path-resolution.md) has
  exactly component, service and operation. Rules use the same way of naming, but resolve
  against the loaded rules, because omission of an operation and output suffixes have no
  meaning for a rule. Extending that specification to rules is left to P114-04.
- A RuleSet and a service of one Component can have the same name. The definition kind is a
  separate field, and lookup is made for one kind, so a rule path is not taken for an Operation.
- The loaded rules can be looked up by identifier and by path. Both give the same Rule.
  A path must match completely; nothing is omitted or guessed. The Rule Engine does not
  need this lookup. It serves people and tools that start from an error.

**Proposed: where they are held.** An entry of `Facet.Definitions` has separate fields for
the definition kind, identifier, path and version. A Function has no UniversalId, and is identified
by its path and version. A rule always has all of them. The type is `Definition` (kind,
optional UniversalId, path, optional version) in
[goldenport-core PR 2](https://github.com/asami/goldenport-core/pull/2), which is not merged yet. The path makes the rule easy to find,
and the identifier tells whether two errors come from the same rule. `Conclusion.Status.appCode`
is a number for the application and is not used.

**Proposed: errors of rule evaluation**

- A Constraint that is false and stops processing becomes the failure that
  `Consequence.ruleViolation` makes: property / invalid with the cause kind Policy.
- An evaluation that fails, such as a failed calculation, also identifies the rule, and so
  does a Constraint that stops because its result is unknown. A failure before a rule is
  known, such as an unreadable RuleSet, does not.
- A Rule in a failure is a rule that caused the failure. The cause kind Policy marks a
  violation.
- When several Constraints are violated, the failure holds one Conclusion for each in
  `Conclusion.parallel` (goldenport-core PR 2). Each keeps its own rule, range and
  deviation. `Conclusion.errors` gives all of them, and the standard response is to list
  them all. The change of the response in CNCF waits for the goldenport-core release.
- A program tells the kind of an error from the taxonomy, the cause kind and the reason
  code, not from the text of a message.
- Logs and responses keep the identifier, path and version even when the details of the reason are withheld.

**Proposed: range and deviation.** The reason uses the structure of goldenport-core (PR 2):
`ValueRange` in `Facet.Range` for the lower and upper bound and whether each is included,
and `DeviationKind` in `Facet.Deviation`. No rule-specific structure is added.

| Rule | Range | Deviation | Actual |
| --- | --- | --- | --- |
| `participants <= event.capacity`, capacity 10 | Upper bound 10, included | `AboveMaximum` | 11 |

- The Rule Engine makes them when the condition that decided the result compares an
  attribute with a bound. For other conditions, the reason has the position of the condition.
- A bound that comes from a confidential Fact is wrapped with `range.map(Confidential(_))`.
- An external implementation gives them in the Conclusion that it returns.
- MESSAGE is text for people. A program does not read it to identify a rule or a cause.

### Confidential values in a reason

**Decided:** a value that goes to a log or similar output uses a data type whose output is
masked when the value is confidential. This is an existing rule of the project. Structured
errors get a data type for confidential values, and the gaps found below are to be closed.
That work covers goldenport-core and ConclusionDisclosure, and is separate from the rule
implementation. The Rule Engine is a user of the type.

**Decided** on 2026-12-27: the Conclusion holds the values that decided the result, and
confidential ones are masked. They are held in `Facet.Actual`
and `Facet.Expected`, beside the references in `Facet.Evidence`. The earlier proposal to
hold references only is withdrawn. Masking is left to the data type and to the existing
disclosure policy.

- `Presentable` in goldenport-core defines `print` as raw, and `display`, `show` and `log`
  as masked.
- `DataConfidentiality` marks Personal, Sensitive and Secret values as redacted by default.
- `ConclusionDisclosure` in CNCF removes confidential values from the Conclusion sent to
  HTTP and logs. See the [disclosure specification](../spec/conclusion-http-disclosure.md).

A trial with the released goldenport-core 0.4.3 and goldenport-cncf 0.5.9 used temporary
code outside the repositories, with the value 250 as the confidential income:

| Case | Result |
| --- | --- |
| Masked type in `Facet.Actual`, then `display`, `show` or `log` of the facet, or `show` or `display` of the Conclusion | **Raw value.** The facet defines only `print`, and the others default to it |
| Masked type in a list or map, `Presentable.display` | **Raw value.** Collections go to `print`. `Presentable.show` of a list masks it |
| Masked type in a Conclusion, `toJsonString` | The value does not appear, but the whole output is an error record |
| Masked type, ConclusionDisclosure for HTTP, log and message | Redacted, also without a parameter name |
| Plain number after `Facet.FieldPath`, attribute marked Personal | **Raw value.** Only `Facet.Parameter` links a name to a value |
| Plain number after `Facet.Parameter`, attribute marked Personal | Redacted |
| Same, but `Facet.Limit` holds the number | **Raw value.** Limit is not among the linked facets |
| Plain number after `Facet.Parameter`, attribute not in the confidentiality map | **Raw value** |

The map given to ConclusionDisclosure comes from the parameters and the response fields of
the Operation (`OperationConfidentiality`). An attribute of a Fact that is in neither is
not covered, for example an attribute of an Entity that the Operation reads internally.

The first three changes belong to that separate work and are in goldenport-core PR 2, not
merged yet. The type is `org.goldenport.datatype.Confidential`. The last two belong to the
Rule Engine and are proposed. The Rule Engine wraps a value with
`Confidential.protect(value, confidentiality)`, which wraps only when the class requires it.
The separate work on structured errors reports that `Facet.Definitions` passes
ConclusionDisclosure unmasked in a test. That CNCF change is not published yet.

| Needed change | Where |
| --- | --- |
| A value type that holds a value with its DataConfidentiality and is masked in every output except `print`. goldenport-core 0.4.3 has no such general type | goldenport-core |
| `display`, `show` and `log` of the facets that hold a value use the same operation of the value. `Presentable.display` does so for the elements of a collection | goldenport-core |
| Conversion of the masked type to a Record or JSON gives the masked form | goldenport-core |
| The Rule Engine puts a Fact value that is redacted by default into the Conclusion in the masked type. ConclusionDisclosure then redacts it without knowing its name | CNCF |
| A Fact gives the DataConfidentiality of each attribute: from the schema for an Object, and from its supplier for a triple | CNCF, and the supplier of the Fact |

The masked type is preferred to a wider confidentiality map. A map is matched by attribute
name, so two Facts with the same attribute name but different classes cannot be told apart.

**Open:**

- The class of a derived or calculated value. The proposal is the highest class among the
  Facts used, unless the rule declares another.
- An expected value from the rule itself, such as a threshold, is not confidential by
  default. With a false result it still shows a bound for the masked value.
- `Facet.Message` holds the MESSAGE of the rule and embeds no Fact value.

### Facts that a user may not read

Masking does not solve this. A value can be Public or Internal and still belong to a Fact
that this user may not read. **Decided** on 2026-12-27: the detailed reason is shown only to
someone who can read every Fact used. Others get the message and the identifier, path and
version of the rule only. The proposal for the details:

- The Rule Engine does not check permission. The Operation, or `textus-fact-lens` for a
  FactScene, decides before it returns a result.
- Someone who gets the short form sees no sign that a hidden premise exists.
- The conversion to a failure removes the evidence, range and values, because a failure goes
  to the response without this decision. An Operation that has confirmed the permission can
  keep them.
- Logs keep values that are not redacted by default. Access to logs is a deployment concern.

## Facts

**Decided:** a Fact is the basic unit of meaning that the Rule Engine handles. It is
an abstraction with two forms.

| Form | Content |
| --- | --- |
| Object (primary) | One object is one Fact as it is |
| Triple | term/predicate/term, for content from RDF |

A Fact is either data or derived. A conclusion of generative AI is not a Fact; it is
unconfirmed AI explicit knowledge.

**Decided** on 2026-12-27

- An object enters as a copy that does not change during evaluation.
- A derived result is a triple by default.
- An association with several values needs an explicit quantifier, all or any.

**Proposed**

- No name-and-value form remains. A condition such as a base year is an attribute of
  a condition Value Object.
- The copy has the identifier and version of the object and is taken before evaluation. `EntityRecordSnapshot` is a possible base. The caller also
  supplies the related objects; the engine reads no database.
- Premises bind variables. The same variable means the same term, and a term and an
  object are joined by identifier.
- A derived result is an object when the rule declares a Value Object. The source object is never changed.
- Class and grounds are held for each attribute, because one object can mix data and
  derived values.
- A typed literal counts as a term.

## Writing rules in CML

**Decided:** a Function body can be written as an expression in CML, and should be
projectable to Scala.

**Decided** on 2026-12-27: FUNCTION is separate from RULE and stays outside the RULESET. A
RULE refers to a Function by name. A body used by one rule can be written inside that RULE and cannot be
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

# RULESET

## publication

### RULE

#### PublishedAfterSource

- ID :: cncf-rule-rule-1798186712345-3kTMd9XzQ1vRb7LwYp2HsA
- KIND :: constraint
- PREMISE :: book : Book
- PREMISE :: source : Book
- PREMISE :: (book, basedOn, source)
- WHEN :: book.status = "published"
- VALID_FROM :: 2027-01-01
- MESSAGE :: The publication year is earlier than that of the source book.
- FUNCTION :: publishedAfterSource(book, source)
```

**RuleSet in CML.** The owner decided the points marked so on 2026-12-27. The others are proposals.

- **Decided:** a RULESET section holds its RULE sections, as a COMPONENT holds SERVICE sections. The
  path follows the nesting: the rule above is `/<component>/publication/published-after-source`.
- **Decided:** every rule is written in a RULESET. A RULE outside a RULESET is an error, so no
  default RuleSet with a hidden name is needed. This replaces the top-level `# RULE` that the CML
  grammar of Cozy names as a target and has not implemented.
- The name of a RULESET is unique in the Component. The same name in two places is an
  error, not a merge.
- **Decided:** a RULESET has no version of its own. Its version is the version of the Component, which
  releases its rules together. The version in an error is therefore the Component
  version. A Function whose body was replaced from outside has its own version or digest.
- A RuleSet has no UniversalId. The caller selects it by its path.
- **Decided:** FUNCTION stays outside the RULESET, because rules in several RuleSets can use one Function.
  Its path is `/<component>/<function>`, and the definition kind tells it from a rule.

| Alternative | Why it was not chosen |
| --- | --- |
| Top-level RULE with an attribute `RULESET :: publication` | The name is repeated in each rule, and a typing error makes a new RuleSet |
| A VERSION in each RULESET | It must be raised by hand, and a forgotten change gives two contents with one version |

The cost of using the Component version is that a RuleSet gets a new version with each
release of the Component, even when its rules did not change.

## Functions

**Decided**

- The expression language is selectable.
- A Function follows the Strategy pattern. Ideally, loading an external definition
  adds an implementation.
- CCL is the default language, and FEEL can be selected (2026-12-27). CCL is a
  [design note](ccl-constraint-execution-model.md) without an implementation, and
  CNCF does not redefine its syntax or types.

**Proposed**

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

**Decided** on 2026-12-27

- Functions follow the same rule as tables.
- A wrong setting is an error at startup. If the database cannot be reached after
  startup, the definitions already loaded stay in use and the failure is reported.
- Only a version that a CNCF Operation approved is loaded from a database. Changing the
  database alone does not change a decision.

**Proposed**

- One setting selects the source for each Function, under
  `textus.rule.function.<name>`, with `source` as `file`, `db` or `bundled`.
- An external definition is loaded into the standard rule model form, checked, and
  then replaces the body. Loading and switching happen once, after every check
  passes. A failed load changes nothing.
- It can hold a CCL or FEEL expression, table rows, or the name of a Scala
  implementation already deployed. It cannot hold Scala or JavaScript code.
- After a later failure, the CML default never replaces the loaded definitions.
- Loading is a CNCF function outside the engine. A change of the active definition
  raises an Event.

| Definition | Authority | Version | Approval |
| --- | --- | --- | --- |
| Rules and default bodies | CML of the Component | Component version | Component review and release |
| File | The file | Version in the file, with a digest | Change control of the file |
| Database | The database | Stored version, with a digest | An Operation of CNCF; only approved versions are loaded |

## Open

- How Cozy (Scala 2.12) generates a UniversalId, which goldenport-core (Scala 3) defines.
- An expression that uses an optional attribute without checking that it exists. CCL asks
  the author to state how absence is read, while the decision for rules is unknown. As a
  proposal, CCL stays as it is and rule evaluation, outside the expression, returns
  unknown. The alternative is an error when the expression is checked.
- Syntax for rules across objects and triples.
- Aggregation over several values.
- Conversion of a CML RULE into this model, and the Cozy Phase for it.
- How the checked CCL expression library is shared by Cozy (Scala 2.12) and CNCF
  (Scala 3).
