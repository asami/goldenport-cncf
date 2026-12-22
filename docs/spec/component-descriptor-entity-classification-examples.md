# Component Descriptor Entity Classification Examples

Date: 2026-04-13

This document records generated-style component descriptor examples for entity
authorization classification.

> **Public vocabulary revision proposal (2026-12-07):** See the
> [Entity classification proposal](../notes/entity-classification-and-event-boundaries-proposal.md).
> The six public values proposed there have no execution-unit kind. Legacy input
> compatibility remains internal. The examples below do not declare support
> for the proposed public-projection changes in the current implementation.

## Master Entity

`Product` is stable master/reference data.

```json
{
  "name": "catalog-component",
  "version": "0.1.0-SNAPSHOT",
  "component": "catalog-component",
  "entities": [
    {
      "entity": "Product",
      "entityKind": "master",
      "usageKind": "business-object",
      "applicationDomain": "business"
    }
  ],
  "extensions": {},
  "config": {}
}
```

## Workflow Entity

`SalesOrder` is a business workflow entity because it carries explicit state
transitions. The default authorization profile is business/private unless an
operation or component factory overrides it.

```json
{
  "name": "sales-component",
  "version": "0.1.0-SNAPSHOT",
  "component": "sales-component",
  "entities": [
    {
      "entity": "SalesOrder",
      "entityKind": "workflow",
      "usageKind": "business-object",
      "applicationDomain": "business"
    }
  ],
  "extensions": {},
  "config": {}
}
```

## Document Entity

`Notice` is a CMS/public-content document entity. `cms` is the application
domain, not the Entity kind. The runtime create-default derivation treats it as
a public-read publication entity.

```json
{
  "name": "notice-board",
  "version": "0.1.0-SNAPSHOT",
  "component": "notice-board",
  "entities": [
    {
      "entity": "Notice",
      "entityKind": "document",
      "usageKind": "public-content",
      "applicationDomain": "cms"
    }
  ],
  "extensions": {},
  "config": {}
}
```

For this classification, runtime create defaults are resolved per entity, not as
a global component-wide public fallback. A `Notice` record is expected to
receive public-read-compatible `securityAttributes`, while unrelated
business/private entities in the same runtime remain private by default unless
they declare their own public-content/public-read classification.

## Projection And Authorization Surface

Entity classification affects the canonical raw record written by the runtime.
That raw record is the authorization source of truth for framework-owned
defaults such as:

- `securityAttributes`;
- `postStatus`;
- `aliveness`.

Projected entity values and working-set resident entities may expose only the
application-facing subset of fields. Therefore runtime search/list visibility
must evaluate the canonical raw record when projected entity data does not carry
the full authorization metadata.

## Packaged And Generated Descriptor Merge

A generated Component class declares its model metadata through
`componentDescriptors`. The CAR descriptor of the same component is merged with
that declaration, field by field, for every Component instance:

- a value selected by the CAR descriptor wins;
- a field that the CAR descriptor leaves open keeps the generated value;
- the collection ID used by the generated codec and the revision model kind
  always come from the generated declaration;
- `extensions` and `config` merge by key, and the CAR value wins;
- the memory, partition, usage and application-domain fields have no presence
  marker, so a CAR value equal to the format default counts as open.

Runtime consumers read `Component.effectiveComponentDescriptors`. The merge does
not relax validation: `optimistic` concurrency still requires a managed revision
representation, and conflicting collection-level declarations remain errors.

Executable specification:
[PackagedEntityMetadataSpec](../../src/test/scala/org/goldenport/cncf/component/PackagedEntityMetadataSpec.scala).
