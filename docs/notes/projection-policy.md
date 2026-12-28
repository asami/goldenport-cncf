# Runtime policy questions

See the [selection design](../design/projection-policy.md).

Investigate how to identify equivalent policy revisions across CAR upgrades. Which changes need a fresh snapshot when only presentation labels change? Compare an optional omission with an explicit redaction marker for consumers that need to distinguish unavailable data from absent values. Check that diagnostics do not disclose protected names or values.

## State-entry qualification questions

Exercise failure while writing the second of two records for one entry. Can a restart distinguish the already committed entry from a later return to the same state? Compare the same command retried after a lost response with a separate business command. Check that history listing cannot leak records to a caller whose rights changed. Explore how long occurrence evidence must survive under retention policies.

## Mixed declaration evidence

Compare a generated State-only CAR and a table-only CAR for equivalent bindings. Then combine the two declarations with a second kind. Inject a failure on that second issue and verify that neither issue nor the transition commits. Distinguish producer diagnostics for conflicting CML from admission rejection of duplicate identities in a malformed CAR.
