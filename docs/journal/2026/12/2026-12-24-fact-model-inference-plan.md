# Fact Model and Inference Plan

Date: 2026-12-24
Status: planning record; no implementation started

The project owner asked for the rule and inference work to be reflected in the
CNCF development plan, and wants specifications worked through before
implementation starts.

## Direction given by the project owner

- Connect RDF-based knowledge inference, fact-based inference by the rule engine
  and inference by generative AI. Keep recorded, derived and AI facts separate.
- Treat Knowledge as the abstraction over Information, BoK terms and Entities.
- Generate the fact model in advance, retrieve it through MCP, and infer
  dynamically as well.
- Integrate the fact model with the security model.
- Keep the rule engine out of areas owned by CNCF middleware and the state machine.

## Why a separate Phase

Phase 114.1 and 114.2 are demonstrators whose stated result is evidence and a
recommendation, without a production rollout. Extending 114.2 would change its
closure conditions. Phase 127 covers how rules are written and loaded. Phase 128
therefore plans the product capability and consumes the results of all three.

## Proposed, not yet confirmed

The disclosure rule, keeping AI opinions out of premises, holding the model as a
rebuildable derivative, and the Step order are proposals from the draft guide.
The open decisions in the [plan](../../../phase/phase-128.md) also await review.
