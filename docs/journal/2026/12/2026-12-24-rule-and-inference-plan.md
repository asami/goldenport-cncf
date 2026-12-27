# Rules, functions, tables and Facts in the Phase 114 series

Date: 2026-12-24\
Status: Planning record for [Phase 114](../../../phase/phase-114.md), [114.1](../../../phase/phase-114.1.md) and [114.2](../../../phase/phase-114.2.md). Proposals are not accepted contracts.

## Starting point

These findings come from reading the CNCF and Cozy sources. No build or CML
example was run for them.

- RuleSets, expressions and decision tables are assembled in Scala code.
  Function calls, division, rounding and dates are outside the current
  expression set.
- CML has no function definition, and a Rule section is not converted to a
  CNCF RuleSet.
- CCL, the CML expression language, is a design note from 2026-09-28. The
  [runtime note](../../../notes/ccl-constraint-execution-model.md) already lists
  the coexistence of interpreted evaluation and compiled projection as open.
- Guideline has neither a specification nor an implementation.
- No model holds a CML rule as an object. Cozy metadata refers to rules from
  Workflows and Activities but holds no rule definition, and keeps expressions as text.
  In CNCF, RuleSet keeps conditions and outputs as untyped Records that
  evaluation ignores, while RuleProgram holds the executable expressions and
  tables and can only be built in Scala. A RuleSet descriptor belongs to the
  Subsystem root, not to a Component.

## Decided by the owner

Planning
- Settle the specification first, then start implementation.
- Rework Phases 114, 114.1 and 114.2 to include the specifications under
  discussion, and add a new Phase only if one is still needed.

Rule definition
- A function body can be written as an expression in CML, and should be
  projectable to a Scala implementation.
- The expression language is selectable. The default is not decided.
- External definitions can override functions. A function follows the Strategy
  pattern; ideally, loading an external definition adds an implementation.
- A table can come from an external configuration file or a database. Its
  default can be placed in CML.
- When an external table is configured but does not work, it is an error and
  the default is not used. Removing the setting restores the default.
- A Guideline stands beside Constraint and only warns.
- A Fact is the basic unit of meaning that the Rule Engine handles. Fact is an
  abstraction with two forms, an object and a triple. An object is a Fact as it
  is, and this is the primary form. A triple is term/predicate/term. The owner
  decided this on 2026-12-25.
- When an attribute that a rule needs is missing or conflicting, the result is
  unknown, kept apart from not matched (2026-12-25). A table result becomes
  unknown when a row has a condition on the unknown column; a row can state
  that it accepts unknown. This changes the present behavior, in which a
  derivation does not match, other expressions fail, and a table can select a
  row that accepts any value.
- A Rule is a Function and Metadata (2026-12-25). The Function takes Facts and
  returns a result without side effects. Its body is an expression, a table or
  an external implementation, and only the body can be replaced from outside.
  The Metadata holds the kind (Constraint, Guideline, Calculation or
  Derivation), target, applicability condition, validity period, priority,
  explanation, grounds and message. DecisionTable is no longer a rule kind.
- A false Constraint or Guideline gives its reason, and the Functions of the other
  kinds give a reason too (2026-12-25). The value of a Function and its metadata
  are kept apart. A function that carries metadata is standardized in goldenport,
  and the result is `Consequence[Determination[T]]`, with a value and a Conclusion.
  Information that Conclusion lacks is added to Conclusion. `DeterminationFunction`
  is a type declaration. The extensions are a phenomenon and a symptom for a normal
  evaluation, two facets for evidence and definitions, and a factory for a successful
  Conclusion.
- A UniversalId identifies the rule that causes an error, and a location (path name)
  identifies it separately. The path is a logical name in the component
  space, written like an Operation path. A table row is pointed to by its name. A Cozy tool
  generates the UniversalId once and writes it into the CML (2026-12-27). The range of a value and the
  kind of deviation are structure, and string-only messages are deprecated (2026-12-25).
- The standard rule model is the CML description of rules as objects. The
  Component manages it.
- Rules are not in operation yet, so incompatible changes are acceptable. Do not
  consider compatibility, and keep the structure simple (2026-12-25).

Inference and Facts
- Connect RDF inference, Fact inference by rules and generative AI. Process
  recorded Facts, inferred Facts and AI results separately.
- A conclusion of generative AI is not a Fact. It is called unconfirmed AI
  explicit knowledge.
- Facts inferred by RDF and rules are input to generative AI.
- Idea is the abstraction over Information, BoK terms and Entities. It was first
  named Knowledge and renamed on the same day. The CNCF Knowledge types keep
  their name and represent Ideas.
- Generate the fact model in advance, retrieve it through MCP, and also infer
  dynamically. Integrate it with the security model.
- SIE (`textus-semantic-integration-engine`) is intended to operate and provide
  the fact model. CNCF connects to it through an SPI.
- SIE is the Component that operates the Rule Engine and the RDF graph engine to
  perform semantic integration.
- The architecture centered on Ideas is accepted (2026-12-25). The owner of each
  source makes its part of the Ideas and passes it to SIE: textus-bok for terms
  and CNCF for Information. SIE manages the joined Ideas. This replaces the
  earlier idea that SIE reads terms from textus-bok.
- CNCF stores Information physically. Lake manages Material and the Workbench
  manages Candidates.
- A separate layer makes a fact model from the application context, including
  security, authentication and authorization, and provides it for processing. It
  has no update operations. Its name is `textus-fact-lens` (decided 2026-12-25).
- CNCF makes the Ideas for Entities, only for the Entities and attributes that a
  Component declares (2026-12-25).
- SIE has the function that connects RDF information to derive new Facts when a
  fact model is made (2026-12-25).
- The fact model made for a context is named FactScene (2026-12-25). Earlier
  entries in this list use the name fact model.
- IdeaSpace is the whole of the joined terms, Entities and Information.
  FactSpace is the whole of the Facts made from it under criteria common to
  every user (2026-12-25).
- SIE specializes in building and searching the IdeaSpace and does not use the
  Rule Engine (2026-12-25). This replaces the statement above that SIE operates
  the Rule Engine. The Rule Engine serves business decisions in CNCF Operations
  and the derivation of Facts in `textus-fact-lens`.
- `textus-fact-lens` builds the FactSpace internally. It makes a FactScene from
  the user context and parameters such as interests, and the FactScene is
  retrieved through MCP. This narrows the earlier statement that SIE operates
  and provides the fact model.
- Cooperation with the Textus Workbench and the layers above it is likely needed.
  The owner sees the Workbench as handling Information, so approving rule
  versions there is not proposed.
- KnowledgeHub is a framework separate from Textus and cannot be used as a basic
  Textus function. The authoritative rule versions and Information that Textus
  needs therefore require an owner within Textus.

## Open questions — rule definition

P114-04 answers these.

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
| Form of external expressions and tables | Load them into the same standard rule model form, check them, then replace the default | A separate form for external definitions |
| Types in CNCF | Rework Rule and RuleSet into the standard rule model, add RuleFunction and RuleMetadata, and evaluate that model directly | Add a second set of types |
| Writing a Rule in CML | FUNCTION and RULE sections, with a RULE referring to a Function by name. A body used by one rule can be written inside the RULE | Separate sections only |
| Result type for each kind | Boolean for Constraint and Guideline, any type for Calculation and Derivation. A Derivation Function returns a value, and the Metadata declares the target and attribute of the Fact | A Derivation Function returns Facts |
| Applicability condition is unknown | Do not call the Function; the result is unknown. A Constraint also stops processing, with a separate reason | Treat it as not matched |
| Optional attribute used without an existence check | CCL is unchanged. Rule evaluation, outside the expression, returns unknown when the attribute is missing | An error when the expression is checked |
| Labels of the rule identifier | Kind `rule` with the fixed labels `cncf` and `rule` | The Component name in the labels |
| RuleSet in CML | A RULESET section that holds RULE sections, with the version of the Component | An attribute on a top-level RULE, or a VERSION in each RULESET |
| Lookup of a rule path | Complete match among the loaded rules | Extend CanonicalPath, which is fixed to component, service and operation |
| Rule identification in an error | Definition kind, identifier, path and version in `Facet.Definitions` | `appCode`, a number for the application |
| Definitions in the Conclusion | The engine records every Function that the rule depends on, known when the RuleSet is loaded | Only the Functions that were called |
| Combination of results | Only `map` on Determination | `zip` and `flatMap` that join the Conclusions |
| Conclusion of a rule result | A Conclusion with a Success interpretation. A false rule is a Deviation, and severity follows the rule kind. The engine makes the reason for expressions and tables | DomainFailure for a false rule |
| Where unknown and not matched are held | As cases of the rule result value, `Determination[RuleOutcome[T]]` | As a status in the metadata, with no value |
| How an external implementation gives its reason | It returns `Determination[T]`, value and metadata from one computation | A separate `reason` operation |
| Fact values in the Conclusion | Held with the references. A confidential value is in the masked type that goldenport-core is to introduce (decided), and the existing disclosure policy applies. Facts that a user may not read are a separate question | References only, withdrawn after the owner pointed to the existing rule for confidential data |
| Library that holds the model | CNCF; Cozy generates Scala that builds it | A library shared by Cozy and CNCF |
| Authority for external expressions and tables | The configured file or database. CNCF records the version and digest it uses and holds no authoritative copy | — |
| Approval of external definitions in a database | The database is authoritative, a CNCF Operation approves a version, and only approved versions are loaded | Treat the database content as approved and only record it |
| Content held as name-and-value Facts | A value of a target is an attribute of its object. A condition such as a base year is an attribute of a condition Value Object | — |
| How an object enters evaluation | An immutable copy with its identifier and version, taken before evaluation. The engine reads no database | Pass the live object |
| Rules across objects and triples | Premises bind variables; a term and an object are joined by identifier. Syntax not decided | Object navigation only |
| Form of a derived result | A triple by default, or an object when the rule declares a Value Object as its result type. The source object is never changed. A Value Object enters the FactSpace whole, as the value of one attribute of the target that the rule declares | Always one form |
| Associations with several values | The expression states the quantifier; comparing one directly with a single value is a check error | Implicit matching |
| Class and grounds of an object | Held per attribute, because one object can mix data and derived values. The version is the Entity revision, or the FactSpace version for an object assembled from the FactSpace | Held per object |
| Literal values in a triple | A typed value counts as a term | Terms are identifiers only |
| CML Rule conversion | To be drafted | — |

Continuing after a later database failure does not contradict the owner's
decision, provided the loaded external rows stay in use: the CML default never
replaces them. The owner still has to confirm this reading.

### Simplification without compatibility

The owner decided to keep the structure simple without considering
compatibility. These are the proposed consequences. Removing the priority and
the report-only Constraint needs the owner's confirmation, because the priority
is in the accepted Metadata and the other changes how a violation is handled.

| Removed | Reason |
| --- | --- |
| RuleProgram | The Function holds its checked body, so the engine evaluates the standard rule model as it is. Creating a RuleSet runs the checks |
| RuleDefinition | Its untyped conditions and outputs are not evaluated |
| RuleFamily | RuleKind replaces it, and DecisionTable is no longer a kind |
| RuleSet descriptor of the Subsystem | The Component manages the model |
| RuleExplanation and the result types for each kind | One result for each Rule, with the reason in its metadata. A violation is a Constraint result that is false |
| Agenda and RuleActivation | The built-in evaluator never fills them |
| InferenceEngine SPI | RuleEngine evaluation already includes derivation |
| Report-only mode of Constraint | The kind decides: a Constraint stops and a Guideline warns. All violations are collected before stopping |
| Rule priority | It only orders processing today. It has no effect on the result once all violations are collected and a derivation cannot overwrite. The priority of table rows is separate and stays |
| Uses declared by a RuleSet | The caller selects a RuleSet by identifier |
| Digest of the CML defaults | The Component version identifies them |

These stay: RuleSet, as the unit of evaluation and version; the split between
RuleFunction and RuleMetadata, so that only the body is replaced and one Function
serves several kinds; both generated Scala and the runtime evaluator, because an
external expression arrives at runtime; and the digest and approval of external
definitions, because they change without a Component release.

## Open questions — inference and Facts

| Question | Proposal or current state | Answered by |
| --- | --- | --- |
| AI results as rule premises | Not for a DerivedFact. A Domain Decision may use them as declared Evidence, and is not returned as derived. Phase 114.1 HDR-07 already passes an AIJudgment to a rule | Owner, before HDR-07 |
| Fact class of Measure and Estimate | None; they are never converted into Facts | Phase 114.1 |
| Where user permission is applied | In `textus-fact-lens`; SIE receives only readable premises and does not handle permissions | P114-11 |
| Disclosure of a derived Fact | Only when the user can read its subject and every premise. Disclosing a conclusion alone needs explicit permission; who grants it is not decided | Owner, tried in Phase 114.2 |
| SPI operations and their names | Update and status of the IdeaSpace, snapshot and search; names are provisional. Finding Facts, network, grounds and dynamic inference are Operations of `textus-fact-lens` | P114-11 |
| Who decides whether a user may read a source | The Component that owns the source, asked through a CNCF contract | P114-11 |
| Form of the SIE operation that derives Facts from RDF | A search that follows the meaning of types and relations, or a separate operation; not decided | P114-11 |
| Relation of the IdeaSpace to the existing CNCF KnowledgeSpace | Not decided | P114-11 |
| Relation of the IdeaSpace SPI to the existing `KnowledgeEngineProvider` SPI | Not decided. A provider receives Information through `publishInformation` and converts it itself. That overlaps the decision that CNCF makes the Ideas, so replacing it is a candidate | P114-11 |
| Relation of the handover to the Phase 73 Component Knowledge contribution | Not decided | P114-11 |
| How a source change reaches the FactSpace | The source raises an Event. The owner passes the changed Ideas with their versions to SIE. For Information, a CNCF Job does this | P114-11 |
| How textus-bok passes Ideas to SIE | Not decided | SIE and textus-bok |
| How `textus-fact-lens` uses CNCF rule evaluation | Through the RuleEngine SPI, with approved RuleSets by identifier and version, and declared conditions | P114-11 |
| Multivalued associations as rule input | See the rule-definition table | P114-04, tried in Phase 114.2 |
| Sharing the FactSpace between runtimes, its storage and its rebuild unit | Not decided | `textus-fact-lens` |
| Which queries check source versions before answering | Not decided | `textus-fact-lens` |
| Generative AI calling MCP during an application flow | Conflicts with the Textus AI Phase 7 policy, under which CNCF gathers evidence before the call | Textus AI |

## Allocation

Phase 114 receives rule definition because functions, tables and Guideline are
implementations and uses of its Value, Selection and Predicate contracts. They
form a second Stage so that sm-workflow Phase 25.5 does not wait for them.
Conversion of CML Rules for the built-in engine needs neither Drools nor Jena,
so it belongs there too. The SPI is a third Stage: it concerns externally
supplied Facts and can be accepted without the rule definition work.

Source reading for SIE 0.2.0 found RDF and vector stores, and three read-only
operations published through MCP. It found no inference, fact classes, retained
earlier versions or per-user filtering. SIE and
`textus-fact-lens` therefore each need a plan. Two
contracts stay in CNCF beside the SPI: the source-read decision, because the
owner of each source must answer it, and the Knowledge representation,
because CNCF owns those types.

Phases 114.1 and 114.2 stay demonstrators. Turning either into a product Phase
would replace its acceptance criteria. Drafts of separate Phases 127 and 128
were withdrawn on the same day: with the production FactSpace outside CNCF, nothing
remains in CNCF that the Phase 114 series cannot hold.
