# Rule Mechanism Overview

`overview.svg` is the primary at-a-glance view of the CNCF Rule Engine and its
Component Framework integration.

Theme-specific detail:

- `rule-engine.svg`: pure Rule Engine inputs, families, evaluation, and result.
- `component-rule-integration.svg`: activation, binding, and outcome handling.
  Its ActionPlan admission row shows the withdrawn Phase 32 behavior; production
  Rules now return recommendations only.

Authoritative evidence:

- `docs/design/rule-engine-inference-runtime.md`
- `docs/spec/rule-engine-inference-runtime.md`
- `docs/phase/phase-32.md`
