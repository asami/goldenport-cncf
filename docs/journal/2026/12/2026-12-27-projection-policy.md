# 2026-12-27 Projection policy selection and Phase 126

Reviewing the Document and Data Product examples exposed a gap between testing a custom projection and demonstrating ordinary model-driven output. The same order can require different external and internal outputs. A selectable policy provides that variation while the provider retains authorization and consistency checks.

The [runtime design](../../../design/projection-policy.md) describes generated CAR qualification and separates control values from output columns. Existing fixture results remain useful for individual invariants. They do not prove this path. Phase 126 remains paused and this entry changes no execution state.

## Follow-up — Transactional recording on entry

The previous issuance example did not show how an application could record a business milestone without a custom persistence call. We chose to consume a CML binding on actual state entry and persist projected facts with the transition. History covers recorded entries only. An authorized renderer owns XML/PDF generation and file retention outside Phase 126.

The [Phase 126 checklist](../../../phase/phase-126-checklist.md) now distinguishes replay, re-entry and rollback. This is a proposed acceptance change for the paused phase. No Session was advanced or revised and no new test result is claimed.

## Follow-up — Normalized Document bindings

We kept CML syntax resolution in Cozy and added mixed declaration cases to P126-03. Equivalent State attributes and external declarations should lead to a single issue per occurrence. Distinct kinds share one transaction. The [checklist](../../../phase/phase-126-checklist.md) records target evidence under the [document lifecycle](../../../rules/document-lifecycle.md). Session adoption and implementation remain pending.
