# DataStore Snapshot qualification notes

Use this example to test the [Copy-on-Write design](../design/datastore-copy-on-write-snapshot.md).
Open S=100 with A=100, B=200, C=300 and D=400. Between batches update A
to 150 then 180, delete B and insert E=500. Reinsert B=900 before its key
is scanned. Expect history A=100, B=200 and E=absent. The ordered output
remains A=100, B=200, C=300, D=400. With a predicate value < 160 only
A=100 qualifies. Run deletion without reinsertion separately to prove that
history-only keys are enumerated.

Questions for backend trials

- Can a barrier force a commit between a naive history miss and live read?
  Compare the bounded consistent read against a reference copy taken at begin.
- How much temporary space and writer latency do hot-key and broad updates
  consume at the same write rate? Measure peak heap, stored pre-images, scan
  throughput and cleanup time with a slow consumer.
- Which limits are appropriate for concurrent snapshots? Compare rejecting
  overlap with keeping separate first images for two staggered declarations.
- Can a crash during cleanup leave old entries visible to a new writer? Test
  fencing and repeated cleanup independently of ordinary cancellation.

## Aggregate coverage probes

Pin two orders and read them on different pages. Between pages change the second order's quantity and total together, remove a line and rename an independent Customer. Expect the original order and lines and no Customer pre-image for this Snapshot. Repeat with an explicitly included customer relationship under the same writer. Verify the earlier customer value. Try an unsupported second store and check that admission leaves no active history. Compare one-record storage with any admitted split mapping, including a child moving between owners.
