# Phase 128 checklist — Fact Model and Inference Architecture

status=planned

This lists the acceptance criteria for [Phase 128](phase-128.md). No item has
started. P128-01 is accepted before work on P128-02 begins.

## P128-01 — Specification

- [ ] P128-01: Record the review result of the inference architecture guide and publish the CNCF design and specification with reasons, ownership and failure behavior.
- [ ] P128-01.b: Resolve each open decision in the plan, or defer it with an owner and the evidence still needed. Record which Phase 114.1 and 114.2 findings are used.
- [ ] P128-01.c: Agree with Phase 127 on loading an approved rule version and on the definition-switch Event. Agree with the knowledge side on the snapshot contents.

## P128-02 — Fact representation

- [ ] P128-02: Represent class, typed value, role, position, premises and definition versions for attributes, relationships and node types. Keep confirmation status separate from class.
- [ ] P128-02.b: Read existing Knowledge materializations unchanged and reject a lossy or unknown version. Round-trip an ordered chapter and co-author order.

## P128-03 — Generation

- [ ] P128-03: Generate a fact model from a fixed snapshot. Reproduce the same facts from the same input and definition versions.
- [ ] P128-03.b: After a source, type or rule change, rebuild the affected unit and switch only a complete version. On failure keep the previous version marked as awaiting regeneration.
- [ ] P128-03.c: Verify that no conclusion supports itself after a rebuild and that conflicting premises are passed as unknown.

## P128-04 — Retrieval and authorization

- [ ] P128-04: Return value, class, grounds, definition versions, model version and state from every retrieval Operation through ordinary Operation dispatch and MCP.
- [ ] P128-04.b: Apply the user's current permission on each call, including after a permission change. Never answer under the permission used for generation.
- [ ] P128-04.c: Withhold a derived fact when any premise is unreadable. Verify that the response matches an absent fact and exposes no existence, count or identifier. Test explicitly permitted disclosure of a conclusion.
- [ ] P128-04.d: Enforce count, depth and call limits, and report truncation.

## P128-05 — Dynamic inference

- [ ] P128-05: Evaluate an admitted RuleSet with declared conditions. Refuse rule text, an unadmitted RuleSet, an undeclared condition and a condition that asserts a fact about the target.
- [ ] P128-05.b: Return the same items as retrieval, plus the conditions and the model version used as the premise. Verify that the generated fact model is unchanged and that another user's question cannot see the result.
- [ ] P128-05.c: Return a reason without a conclusion when a time or size limit is exceeded.

## P128-06 — Integrated acceptance

- [ ] P128-06: Run every row of the acceptance scenario, with two users holding different permissions.
- [ ] P128-06.b: Run Phase 32 regressions and the full test gate. Record unavailable integrations separately from verified results.
- [ ] P128-06.c: Hand the Operation contracts and results to Textus AI, textus-bok and SIE. Record the outcome of the Textus AI Phase 7 policy review.
