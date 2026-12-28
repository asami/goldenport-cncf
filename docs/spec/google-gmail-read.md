# Google Gmail read

This contract defines the closed public Gmail reads used by EAI. The native
runtime and private configuration are specified in
[OAuth connection native](oauth-connection-native.md) and
[OAuth connection configuration](oauth-connection-configuration.md).
The executable counterpart is
[GoogleGmailReadSpec](../../src/test/scala/org/goldenport/cncf/oauth/GoogleGmailReadSpec.scala).

## Public programs

`org.goldenport.cncf.oauth.GoogleGmailRead` exposes:

```scala
listMessages(connectionId: String, afterEpochSecond: Long,
  beforeEpochSecond: Long, pageSize: Int, pageToken: Option[String],
  maxResponseBytes: Long): ExecUowM[GoogleGmailRead.Response]
threadMetadata(connectionId: String, threadId: String,
  maxResponseBytes: Long): ExecUowM[GoogleGmailRead.Response]
messageOriginal(connectionId: String, messageId: String,
  maxResponseBytes: Long): ExecUowM[GoogleGmailRead.Response]
```

Construction and planning perform no host, provider, credential, entropy or
clock effects. A valid program carries one closed native OAuth request,
classified External by existing planning. Invalid input carries an inert
structured argument failure. No standalone UnitOfWork or commit is introduced.

`Response` is a final non-Product wrapper. Its sole public data field is
`json: String`; its display is always `GoogleGmailRead.Response(<redacted>)`.
JSON is intentionally available to the private operator's EAI program for
eligibility and Material production. It must not become a log or public asset.
There are no response-header, bearer, mailbox or provider-response accessors.

## Closed resources and limits

All reads fix `https://gmail.googleapis.com/gmail/v1/users/me` internally.
Callers cannot supply a URI, user, format, fields, header or operation name.
Query keys and values use UTF8 form encoding.

| Program | Fixed resource and query |
| --- | --- |
| List | `messages`; `q=after:<after> before:<before>`, `maxResults=<pageSize>`, `includeSpamTrash=true`, `fields=messages(id,threadId),nextPageToken`, optional `pageToken` |
| Thread metadata | `threads/<threadId>`; `format=metadata`, repeated `metadataHeaders=From`, `To`, `Cc`, `fields=id,messages(id,threadId,internalDate,payload(headers))` |
| Selected original | `messages/<messageId>`; `format=full`, `fields=id,threadId,internalDate,payload` |

Connection IDs match `[A-Za-z0-9][A-Za-z0-9._-]{0,127}`. Message and thread IDs
match `[A-Za-z0-9_-]{1,256}` and cannot encode paths. Epoch seconds satisfy
`0 <= after < before <= Instant.MAX.getEpochSecond`. Page size is 1 through
500. An optional page token is nonempty, at most 2048 UTF16 code units and has
no controls or surrogate code units. It is encoded as data. The response-byte
ceiling is 1 through `Int.MaxValue - 1`, inclusive. All these checks precede HTTP.

The framework admits fixed GETs through the caller's host HTTP authority.
Requests prohibit redirects and have a 10000 ms total timeout, reduced by
host connect/read limits. The effective byte ceiling is the minimum of host
and caller limits; the private profile ceiling is 16384 bytes, also reduced by
the host. The driver receives binary response mode so strict UTF8 decoding
preserves malformed-byte detection. Private execution bounds its own response
read, rejects malformed UTF8, duplicate JSON keys, nonobject JSON and non-JSON
MIME types, and returns only parsed JSON content. Redirect responses are
failures, with no second destination request.

## Account, scope and lifecycle

The native connection requires exact component, instance, connection and
provider-authenticated owner authority, the `google-gmail` preset, a private
`gmailMailbox`, and exactly configured and granted Gmail readonly scope.
Initial Gmail token exchange requires explicit returned scope. Refresh may
omit scope only to retain the previously proven scope; explicit returned scope
cannot broaden it. Refresh and saved grant rotation complete before any data
GET. Failure or uncertainty never permits cached content consumption.

Every read first requests the fixed private profile
`https://gmail.googleapis.com/gmail/v1/users/me/profile?fields=emailAddress`.
Its `emailAddress` must exactly match the entire private `gmailMailbox`,
case-insensitively. No alias expansion occurs. Profile and content use the same
credential while one connection reservation prevents intervening rotation or
forget. Wrong or missing identity stops before content. Profile data is never
returned as the read result.

Provider 401/403 returns a fixed security denial; 429 and 5xx return fixed
service unavailability. Other status, MIME and malformed content failures are
fixed resource errors. Direct driver exceptions use fixed service errors with
no attached provider exception. Requests, responses and connection displays
are redacted. The existing native trace label has no raw query or payload.

EAI owns sender/recipient and period eligibility, cutoff, aggregate bytes,
message and batch budgets, retry deadlines, continuation, selected originals,
partial-thread correspondence and durable TKL delivery. Metadata discovery
does not authorize a mixed-thread full-body fetch. The API offers no send,
modify, delete, labels, mark-read, arbitrary query, arbitrary endpoint or
attachment expansion. Synthetic specifications cannot establish live Gmail
access or connected Commons phase acceptance.
