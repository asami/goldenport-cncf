# Why Information needs a rule projection

Date: 2026-12-23\
Status: Planning decision. The proposed semantics remain under discussion.

## Starting point

The KnowledgeHub drafts describe editable, context-specific Information using
UML structure and RDF vocabulary. The first four topics cover structure,
vocabulary, mapping and Embedding. Asking whether that same Information could
feed a rule exposed two separate questions. Can a record supply evidence, and
can a community describe and govern its rules as records?

The [October evidence discussion](../10/2026-10-17-domain-rule-evidence-hybrid-inference.md)
already separates Facts, Measures, Estimates and Judgments. The
[existing runtime contract](../../../spec/rule-engine-inference-runtime.md)
supports scalar and Record-shaped Facts, immutable WorkingMemory and explanations.
[Phase 114.1](../../../phase/phase-114.1.md) exercises operational StateFacts,
SIE inference and similarity alongside other evidence. It does not establish
how an edited Information revision and its RDF projection express the same claim.

## Alternatives and decision

An RDF triple such as book–author–person maps naturally to a binary predicate.
Using triples as the sole runtime input would obscure the edition, the link's
own attributes and which source supported the assertion. A mandatory RDF
round trip would also impose a store dependency on local evaluation. Conversely,
independent mappings can disagree about type, identity or evidence status.

Plan [Phase 114.2](../../../phase/phase-114.2.md) after the existing demonstrator.
Compare both routes on the same synthetic records. Treat Statement as a
hypothesis to test against Record-shaped Facts. A stored statement that a
source asserts a year and a rule-derived conclusion about that year have
different provenance. Absence of a statement alone cannot establish falsity.

A second boundary concerns authority. A commons may describe its rule as
Information, but only an admitted rule version may run. A bibliographic
approval cannot cross into a sales context through a shared catalog IRI.
A DerivedFact may support further inference within a run. Returning it to
the editorial workflow creates a proposal with traceable inputs. It does
not turn it into a fresh independent observation.

## Questions to carry forward

Start with KnowledgeHub drafts 05 and 06. Keep the common Statement type,
the scope of negative reasoning, OWL interaction, rule authoring format,
and invalidation of dependent conclusions OPEN. Use the book example to
test these choices before recommending public contracts. No implementation
or change to prior phase acceptance was made by this decision.
