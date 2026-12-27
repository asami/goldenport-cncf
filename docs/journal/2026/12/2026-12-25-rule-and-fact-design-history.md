# Design history of rules, Facts and Ideas

Date: 2026-12-25\
Status: History of the discussion on 2026-12-24 and 2026-12-25

This entry records why the design changed. The current content is in the
[standard rule model](../../../notes/standard-rule-model-provisional-specification.md)
and the [Fact, Idea and Information architecture](../../../notes/idea-and-fact-space-architecture.md).
Decisions, open questions and their alternatives are in the
[planning journal](2026-12-24-rule-and-inference-plan.md). Nothing was implemented or
run; findings about the present code come from reading it.

## Rules

1. **Expressions, tables and replacement.** The owner asked for expressions in CML,
   tables from files or databases with defaults in CML, selectable expression
   languages, and replacement of functions from outside. A configured table that does
   not work must be an error instead of falling back to the default. The owner chose
   the Strategy pattern for functions, so that a rule depends on the declaration only.
2. **Where rules are managed.** Approval in the Workbench was proposed and withdrawn,
   because the owner sees the Workbench as handling Information. The owner then placed
   the model in the Component. It was first called an abstract rule model, read as the
   typed part without expressions and tables. The owner corrected this: it is the
   standard rule model, the CML description as objects, including both.
3. **Rule = Function + Metadata.** The kinds had included DecisionTable beside
   Constraint and Calculation, which mixed how a result is computed with how it is
   used. The owner proposed Function and Metadata. A table became one form of the
   Function body, and replacing only the body followed from the same split.
4. **No compatibility.** A second set of types was first proposed, with RuleSet and
   RuleProgram kept for execution, and then a rework that kept only RuleProgram. The
   owner said that rules are not in operation and asked for a simple structure. The
   Function already holds its checked body, so RuleProgram had no role left. Reading
   the source also showed that the built-in evaluator never fills Agenda and that
   RuleEngine evaluation already includes derivation.
5. **Reasons.** The owner asked for the reason when a Constraint or Guideline is false,
   and for the other kinds as well. The present explanation lists every Fact in the
   expression but not the condition that decided the result, and is held twice. One
   reason for each result was proposed instead. Copying Fact values into it was
   considered; references were proposed, because a value could reach a user without
   permission. A Function was first to return a value and a reason together. The owner
   asked to keep the value and the metadata apart, and the reason
   moved to the metadata of the evaluation result.
6. **A goldenport type.** The owner then asked to standardize a function with metadata in
   goldenport, and gave `Consequence[Result[T]]` as the shape. Metadata as a second type
   argument was dropped. The success side of Consequence had no place for an explanation,
   while Conclusion belongs to a failure. Because the common metadata has no rule terms,
   unknown and not matched moved from a status in the metadata to the value of the rule
   result. A separate `reason` operation was dropped, because one Result can carry both.
7. **Conclusion.** A new metadata type was proposed first, because the documents describe
   Conclusion as an explanation of a failure. The owner pointed out that Conclusion already
   defines much of this. The source has a Success interpretation with web code 200, so the
   new type was dropped and a few values and facets were proposed instead. The owner named
   the pair Determination, which avoids the forbidden example names in the Consequence
   rules, and decided to extend Conclusion where information is missing. The function type became a
   type declaration, so the identifier and version moved to the side that registers it. The
   owner accepted the three extensions of Conclusion.
8. **Confidential values.** Asked about references only, the owner said that this is the
   handling of confidential data, and that logs already use a data type that gives masked
   information. The proposal changed to holding the values and masking them. A trial
   showed that the value facets print a masked type raw, and that the disclosure policy
   does not know the attributes of a Fact. The note lists the changes this needs. The
   owner then decided to introduce a data type for confidential values in structured errors
   and to close the gaps, as work apart from the rule implementation. A Fact
   that is not confidential but that a user may not read is kept as a separate question.
9. **Rule identification.** The owner asked that a rule error identify its rule by number,
   and that ranges and deviations be structured instead of string messages. A number
   unique in the Component was proposed. The owner chose UniversalId instead, and asked
   for a location (path name) as a separate way to find the rule. The two have different
   uses: the identifier survives a rename or move, and the path is readable. The owner
   then defined the path as a logical name in the component space. On 2026-12-27 the
   owner accepted the path form, the row name and generation by a Cozy tool, and then the
   RULESET section in CML with the version of the Component.
10. **Remaining main points.** On the same day the owner accepted five points together: a
    Constraint stops on unknown, FUNCTION is outside the RULESET, the result types, the
    handling of Facts, and the removal of the rule priority, the report-only Constraint,
    RuleProgram and InferenceEngine. The planning journal lists them. The owner then
    accepted the last main proposals: the default language, external definitions, their
    approval, and who sees a reason.

## Facts

1. **The present Fact has no subject.** It is a name and a value. Adding a subject was
   proposed, so that one rule could refer to several targets.
2. **Object or triple.** The owner noted that CNCF is based on objects and preferred
   the Drools style, with Fact as an abstraction. A triple is written
   term/predicate/term. The subject proposal and the name-and-value form were dropped.
3. **Unknown.** Reading the source showed three behaviors for a missing value: a
   derivation does not match, other expressions fail, and a table can select a row that
   accepts any value. The owner accepted one result, unknown, kept apart from not
   matched.
4. **AI conclusions.** They were first a class of Fact, then provisionally called
   opinions. The owner accepted unconfirmed AI explicit knowledge, following the
   published definitions of AI explicit and tacit knowledge.

## Ideas, spaces and Components

1. **Idea.** The abstraction over Information, terms and Entities was first named
   Knowledge. The owner renamed it Idea.
2. **Who makes Ideas.** An intermediate idea was that SIE reads terms from textus-bok.
   The owner accepted that each owner of a source makes its part: textus-bok for terms,
   CNCF for Information and, decided later, for Entities. On 2026-12-27 the owner made the
   part for Information more precise: CNCF has the function and manages the result, and
   `textus-knowledge-workbench` drives it. Until then the Workbench assembled the graph and
   CNCF stored it.
3. **Who holds Facts.** SIE was first to operate both the Rule Engine and the RDF graph
   engine and to provide the fact model. The owner then separated a layer that makes a
   fact model from the application context, and the IdeaSpace from the FactSpace. The
   Rule Engine handles Facts, a stage above the IdeaSpace, so SIE does not use it. SIE
   keeps the function that connects RDF information to derive new Facts.
4. **Names.** The layer is `textus-fact-lens`. The fact model for a context is
   FactScene.

## Planning

Drafts of separate Phases for rule definition and for inference were withdrawn at the
owner's request, and the Phase 114 series took their content. Phases 115 to 126 were
checked on 2026-12-25: none plans rule evaluation, the IdeaSpace or the FactSpace, and
no new Phase number is used.
