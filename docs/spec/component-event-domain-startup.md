# Component event domains in standard CNCF startup

Standard `cncf server` accepts component event domains from the selected
Subsystem's trusted configuration file. Set `textus.subsystem.storage.plan`
in `.textus/config.json` to a string containing the JSON plan. A plan that
only declares component domains can omit the Workflow EventStore sections.
An existing `cncf.subsystem-storage.v1` plan can add the same
`componentEventDomains` array and retain its existing fields.

The following is the **inner** JSON value for the SalesOrder fixture. Encode
it as a JSON string when placing it in `.textus/config.json`.

```json
{
  "schema": "cncf.subsystem-storage.v1",
  "componentEventDomains": [
    {
      "componentId": "org.example.fixture.SalesOrderCqrs",
      "instance": "default",
      "storeName": "application",
      "epoch": "takumi-salesorder-01",
      "roots": ["major-minor-entity_collection-ec1_5_major_5_minor_11_sales_order-0-stable"],
      "cursorCollection": "test-salesorder-entity_collection-ec1_4_test_10_salesorder_14_sortest_cursor-0-stable",
      "eventCollection": "test-salesorder-entity_collection-ec1_4_test_10_salesorder_14_sortest_events-0-stable",
      "deliveryIndexCollection": "test-salesorder-entity_collection-ec1_4_test_10_salesorder_13_sortest_index-0-stable",
      "receiptCollection": "test-salesorder-entity_collection-ec1_4_test_10_salesorder_16_sortest_receipts-0-stable"
    }
  ]
}
```

Use the exact loaded Component instance and its canonical Entity collection
IDs. Each selected root must use optimistic concurrency with embedded
revisions. The named event store must resolve to the same managed SQLite
resource as that Component's application datastore. Use four distinct private
collections with SQLite-distinct names. The plan rejects ASCII case variants
that alias roots, other domains, or reserved Workflow and record storage.
Infrastructure names are reserved across the subsystem. Startup rejects a
registered Entity with an aliasing name before initializing any domain.
Ordinary startup seeds and datastore writes cannot target those tables.
Startup also refuses a stream selected by a different case spelling in the
existing database. Arguments, environment overrides of the plan and
CAR defaults do not supply domain grants.

After Component assembly, startup prepares each domain before data import and
request dispatch. If none of its four infrastructure tables exist, CNCF
creates them together with the initial cursor and owner/epoch record in one
SQLite transaction. On restart it verifies the existing schemas, cursor,
owner and epoch. An incomplete layout, wrong owner, different epoch or
incompatible provider causes startup to fail. Changing the epoch requires a
separate migration.

The configured domain uses the existing typed Aggregate command contract.
For a generated SalesOrder CAR, send the current observed revision with a
stable request key. A successful quantity change commits the new order and
one corresponding event together. A matching retry reuses the receipt.
The independent display and managed event history readers can compare the
persisted root ID and the resulting revision.

Provision SalesOrder's demo seed on the first start only. Move the seed file
out of the startup import directory before reopening the same SQLite database.
Entity seeds and data seeds that use the exact `entity:major.minor.name`
collection route to the registered root's managed application database, including
when it is separate from the runtime default datastore.
Startup import reapplies any seeds it finds, including fields on existing rows.
Keep the domain plan, the CARs, the epoch and the datastore path for restart.

Executable specifications cover
[host-file admission](../../src/test/scala/org/goldenport/cncf/config/SubsystemStorageConfigurationSpec.scala)
and [packaged CAR startup and restart](../../src/test/scala/org/goldenport/cncf/component/PackagedEntityMetadataSpec.scala).
