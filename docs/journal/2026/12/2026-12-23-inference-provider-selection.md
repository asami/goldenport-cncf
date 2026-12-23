# Inference provider selection and the common Rule Model question

Date: 2026-12-23
Status: Planning decision. Engine adoption and model design remain open.

## Why the plan changed

The [Information discussion](2026-12-23-information-rule-evidence.md) raised
a practical question. If an external engine derives a conclusion from a book
record, what happens when an editor corrects its publication year? The old
HDR-03 allowed the external adapter to be omitted. That would leave the
lifetime of a derived conclusion and its supporting evidence untested.

The [Phase 32 contract](../../../spec/rule-engine-inference-runtime.md)
already separates evaluation from derivation. Retain its built-in provider as
the deterministic reference. Keep provider sessions and executable artifacts
behind the existing InferenceEngine boundary.

## Decision for Phase 114.1

Make Drools the first external symbolic engine to demonstrate in
[HDR-03 and HDR-08](../../../phase/phase-114.1.md). Its
[logical insertion and truth maintenance](https://kie.apache.org/docs/10.1.x/drools/drools/rule-engine/index.html)
give us a concrete way to test changes in support. Two independent premises
should support the same conclusion. Removing the first must leave the
conclusion in working memory. Removing the last must retract it. Compare
each state with a fresh evaluation of the equivalent built-in inputs.

Capture stable input and rule references at the adapter boundary. A firing
log alone does not establish which inputs still justify a conclusion.
Record the actual engine and JVM versions used. Passing a deterministic
double does not prove the external adapter works. This requirement is local
to the demonstrator and leaves CNCF core usable without Drools.

Session-local retraction cannot update a persisted Information proposal
after the session ends. The application must reconcile proposals against
current source revisions while retaining the historical explanation.

## Decision for Phase 114.2

[Phase 114.2](../../../phase/phase-114.2.md) will assess Apache Jena through
SIE. The [Jena inference API](https://jena.apache.org/documentation/inference/)
supports graph reasoning and derivation inspection. The study must determine
which evidence the deployed service can actually expose. For example, remove
the Book subclass premise and check whether an inferred Publication type
still has another source. A stored triple and an inferred triple can look
identical to a query client. They need different provenance.

The CNCF build targets Java 17. [Jena 6 requires Java 21](https://jena.apache.org/download/).
Compare the actual SIE runtime with an isolated service option before choosing
a deployment. No engine version or runtime migration is selected here.

A second question is whether a SimpleModeling rule can describe the shared
semantics once. Compare a typed rule with potential Cozy outputs for the
built-in program, Drools DRL and Jena rules. A statement about data and a
rule that derives new data have distinct responsibilities. Document which
conditions, conclusions and explanations survive each translation. Keep
engine-specific features explicit and report unsupported mappings.

## OPEN

- Which subset is useful across all three targets, especially for absent
  values, multiple supports and corrections?
- Can SIE supply sufficient graph provenance for the selected rules at
  acceptable cost? Which deployment and reasoning profile would it require?
- Should translation reside in Cozy or runtime adapters? Which artifacts
  require separate review before binding to an approved rule version?
- Does any selected use case need OWL entailment within a bounded context?

The present change schedules work. It provides no live integration results
and does not change the draft status of the KnowledgeHub vocabulary.
