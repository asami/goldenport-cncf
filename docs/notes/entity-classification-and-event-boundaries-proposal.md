# Entity Classification and Persistent Domain Event Boundaries

Date: 2026-12-07 (JST)
Status: specification proposal; no parser, generator, or runtime change

## Entity classification

The public model declares exactly one Entity kind on the Entity definition,
not on each Entity Object. Use the following six values on new public model
and descriptor surfaces. Choose by the primary responsibility of the Entity.

| Kind | Primary responsibility | Example |
| --- | --- | --- |
| `master` | Maintain authoritative reference data used across business activities. | Product catalog entry |
| `workflow` | Maintain a business object's current state and its allowed transitions. | Purchase or approval case |
| `document` | Manage authored or edited content as the primary subject. | Article or notice |
| `asset` | Manage metadata for a separately stored media or Blob payload. | Image or attachment |
| `actor` | Represent an externally owned Entity within the application. | External account proxy |
| `system` | Manage CNCF's own operational state. | Job or JobDefinition |

An article can have a publication status and remain a `document`. Model an
independently managed publication approval case as `workflow`. A CNCF Job
remains `system` even when it is resident while active. These examples
distinguish kind from state, storage and Working Set policy. Keep `usageKind`,
`applicationDomain`, authorization and explicit runtime policies separate.

Retain the old Entity kind `task` only in internal compatibility paths for
existing definitions. Do not expose it in the public CML specification,
examples, supported-value lists, generated public declarations or emitted
public kind metadata. Do not silently reinterpret it as `workflow`; a legacy
execution unit may have no business state machine. The handling of old
descriptors at public projection, the compatibility reader, and verification
of old artifacts must be specified before changing the implementation. This
does not remove Job/Task concepts or the legacy internal `operationKind`
bridge.

The proposed CML source of truth is a single Entity-level Powertype value,
carried as type metadata on the generated Scala companion and runtime
descriptor. Do not store it redundantly on each instance. A `workflow`
references the Entity's own transition definition; a StateMachine on a
business Entity is not a CNCF WorkflowEngine execution instance. The six-kind
proposal does not require hierarchical Powertype generation. If another
model needs hierarchy later, qualify that Cozy/CML extension separately.

For a `workflow`, an active object can be in Working Set and the same object
can later be read from the persisted record in its passive period. Identity
does not change when it leaves memory. Use explicit active-state conditions;
the kind alone does not activate residency. Keep master residency and any
other class's working set subject to the selected policy and provider.

## Entity state, persistent Domain Events, and Observability

- Entity answers what the current committed business state is. An admitted
  operation validates the transition and updates the modeled attributes.
- Persistent Domain Event answers what happened in the business. Prefer the
  event for history and downstream processing rather than a duplicate Entity
  created solely as a log. A separate Entity is justified by independent
  identity, reference, constraints, or business operations. `record` remains
  a candidate, not a seventh public kind.
- Observability answers how execution behaved. Logs, traces, metrics and
  operational audit do not replace Entity state or required business events.

Standard reads use persisted Entity state without replay. Applications may
implement Event Sourcing over CNCF, owning event authority, reconstruction,
evolution and migration. Event persistence does not imply atomicity or
delivery across stores; use the guarantees of the selected paths.

## Acceptance before implementation adoption

1. Qualify each of the six values in CML, generated Scala metadata, runtime
   descriptor and applicable public output.
2. Verify old `task` input remains readable by the compatibility path with its
   prior behavior. Verify it is not advertised or emitted as a public kind,
   and that it is neither silently remapped nor made resident by migration.
3. Verify a workflow's active-to-passive transition retains its Entity ID
   and stored state, and that a normally persisted Domain Event can be read
   separately from Observability. Preserve existing mutation, Event and
   delivery guarantees.

See the [current kind and Working Set note](entity-kind-and-working-set-policy.md),
the [Entity mutation design](../design/entity-conflict-and-conditional-transition.md),
the [Entity mutation spec](../spec/entity-conflict-and-conditional-transition.md),
and [managed event history](../spec/managed-event-history.md).
