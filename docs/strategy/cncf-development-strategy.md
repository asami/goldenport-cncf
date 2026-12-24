status = draft
scope = internal development strategy

# CNCF Development Strategy

## 1. Purpose of This Document
- Provide a shared, top-level strategy for growing CNCF in stages.
- Prevent scope drift by making phase boundaries explicit.
- Serve as the meta-context for future notes and design documents.
- This document covers strategy only; execution, verification, and results live in notes.

## 2. Development Philosophy
- Bootstrap first.
- Model before execution.
- Projection over adapter.
- Subsystem as a reusable execution unit.
- One execution model, multiple frontends (HTTP / CLI / Client).
- Datastore before database vendor: component behavior depends on the CNCF
  datastore boundary, never a particular embedded database, JDBC connection,
  or SQL dialect.
- Shared infrastructure, isolated component data: a common datastore may host
  multiple components, but each component accesses only its admitted
  component-owned collections and versioned record model.
- Configuration selects providers: launcher/runtime configuration chooses the
  datastore backend and credentials; domain and application code does not
  discover paths, open connections, or select a vendor.
- Persistence is a security and observability chokepoint: datastore access
  keeps credentials, authorization, component/tenant scope, redaction, audit,
  CallTree, metrics, and failure attribution inside one CNCF-owned boundary.

## 3. Phase Overview

### Phase 1: HelloWorld Bootstrap
- Goal: no-setting startup guarantee.
- Artifact (notes): `docs/notes/helloworld-bootstrap.md`.
- Excluded: CRUD, CML, persistence, authentication.

### Phase 1.5: Subsystem Execution Model Fix (Internal)
- Goal: fix execution responsibilities.
- Artifact (notes): `docs/notes/helloworld-step2-subsystem-execution.md`.
- Internal design note, not a demo or article.

### Phase 2: HelloWorld Demo Strategy
- Goal: user-visible demo experience.
- Artifact (notes): `docs/notes/helloworld-demo-strategy.md`.
- Covers: server, OpenAPI, client, command, component demo.
- This phase exists to support a concrete demo article.

### Phase 2.5: Error Semantics Consolidation

**Goal**
Finalize and freeze the error / failure semantics of CNCF
before entering CML and CRUD-oriented development.

**Scope**
- Consolidate core-level semantics:
  - Observation
  - Conclusion
  - Cause / CauseKind
  - Detail error code strategy
- Define CNCF-level projections:
  - CLI exit code mapping
  - HTTP status mapping
  - Client-visible error representation

**Non-goals**
- No CML modeling
- No CRUD generation
- No workflow or job orchestration

**Rationale**
Error semantics must be completed before domain expansion.
CML and CRUD layers will rely on this frozen contract.

**Artifacts**
- CNCF note: `docs/notes/legacy/2026/05/error-semantics.md`
- Core note: `core-error-semantics.md`
- Related design notes:
  - `docs/notes/scope-context-design.md`
  - `docs/notes/legacy/2026/05/conclusion-observation-design.md`
  - `docs/notes/observability-engine-build-emit-design.md`

### Phase 2.6: Demo Completion on Frozen Platform

**Goal**
Complete remaining Phase 2.0 demo stages on top of frozen platform contracts.

**Scope**
- No platform contract changes:
  - Execution model
  - Error semantics
  - Observability semantics
  - ScopeContext model
- Complete demo stages:
  - OpenAPI projection
  - Client demo
  - Custom component demo
  - Demo consolidation
- Stage 4 (Client demo) is DONE; client demo verified via real/fake HttpDriver with curl-equivalent output (`ok`).

**Exit Criteria**
- Historical note: `docs/notes/history/2026/04/phase-2.6-demo-done-checklist.md`

**Relationship**
Phase 2.0 may be incomplete; Phase 2.6 completes it without re-opening
platform contracts. Phase 3 starts only after Phase 2.6 exit criteria are met.

**References**
- `docs/notes/helloworld-demo-strategy.md`
- `docs/notes/helloworld-bootstrap.md`
- `docs/notes/phase-2.5-observability-overview.md`
- `docs/notes/interrupt-ticket.md`

### Phase 2.8: Deferred Development Resolution

**Purpose**
Resolve architectural technical debt discovered during Phase 2.6 without adding new features.

**Scope**
- Path alias resolution logic
- Canonical vs alias routing normalization
- Normalize `CncfMain` command invocation:
  - Introduce `OperationDefinition` for CLI command definitions.
  - Definition-driven parameter validation and execution dispatch.
  - Consolidate command-line arguments and configuration inputs.

**Non-goals**
- No semantic changes
- No new features

**Artifact (notes)**
- `docs/notes/phase-2.8-infrastructure-hygiene.md`

### Phase 2.9: Error Model Realignment

**Purpose**
Re-align error taxonomy and definitions before Phase 3 (CML).

**Scope**
- Use Phase 2.5 semantics as foundation
- Incorporate practical issues discovered in Phase 2.6
- Define CNCF-level exit code policy:
  - OS / shell exit codes are constrained to 8-bit (0–255) and exposed as `Int`.
  - `Conclusion.Status.detailCode` is a numeric `Long` semantic detail code.
  - Exit codes MUST NOT be derived directly from `detailCode`.
- Introduce a CNCF framework policy to compute exit codes from `Conclusion`:
  - Mapping extracts only operationally relevant information
    (e.g. success vs failure, retryable vs non-retryable, usage vs defect).
  - Mapping normalizes results to valid 8-bit exit codes.
- Centralize process termination:
  - `CncfMain` is the sole component allowed to invoke `sys.exit`.
  - All other layers propagate failures via `Consequence` / `Conclusion` only.

**Non-goals**
- No CML modeling
- No CRUD generation

**Artifact (notes)**
- `docs/notes/legacy/2026/05/phase-2.9-error-realignment.md`

**Relationship**
Phase 3.0 starts only after Phase 2.9 is complete.

### Phase 3: Model-Driven Execution and Orchestration Hub

**Goal**
Establish CNCF as a unified execution and orchestration hub capable of
hosting generated domain components and coordinating heterogeneous
execution forms, with exploratory support for AI agent integration.

Phase 3 is not demo-driven; it focuses on foundational runtime and
modeling capabilities that later phases will build upon.

**Sub-phases**

- **Phase 3.1: Execution Hub Foundation**
  - Introduce Fat JAR Components (JVM-internal, classloader-isolated execution).
  - Introduce Docker Components (external tool and environment execution).
  - Introduce Microservice / SOA Components (remote execution via network APIs).
  - Unify all execution forms under the Component / Service / Operation model.

- **Phase 3.2: CML → Entity Component Generation**
  - Generate executable Entity Components from CML models.
  - Package generated components as self-contained execution units.
  - Co-locate domain logic, documentation sources, and runtime metadata.

- **Phase 3.3: AI Agent Hub (PoC)**
  - Provide experimental projections of CNCF Operations to OpenAPI and MCP.
  - Enable AI agents to invoke CNCF-managed operations indirectly.
  - This sub-phase is exploratory and Proof-of-Concept only.

**Artifacts (notes)**
- `docs/work/phase-3.md`

**Phase Ordering**
Phase 3 begins only after Phase 2.9 completes; the documented flow remains Phase 1 → 1.5 → 2 → … → 2.9, then Phase 3 and beyond.
AI agent work in Phase 3 remains exploratory/PoC in scope; it must not be treated as production readiness until future phases explicitly reclassify it.

### Phase 4: State Machine Foundation
- Goal: introduce a first-class state machine model usable by domain subsystems and components.
- Scope:
- Define state / transition / guard / effect representation.
- Enable introspection outputs (e.g., transition table / diagram source).
- Provide runtime hooks for validating transitions during execution.
- Non-goals:
- No workflow engine.
- No persistence/event sourcing requirements.
- Artifact (notes): `docs/notes/state-machine-foundation.md`.

### Phase 5: Event Foundation
- Goal: introduce a first-class event model for domain and runtime observability.
- Scope:
- Define event envelope (id, time, correlation, payload).
- Define event emission points from execution / domain actions.
- Define minimal event handling contract (publish/subscribe boundary).
- Non-goals:
- No event sourcing mandate.
- No distributed saga/orchestration engine.
- Artifact (notes): `docs/notes/event-foundation.md`.

### Phase 6: Job and CQRS Foundation
- Goal: establish the job execution baseline and separate command/query handling
  as the runtime foundation for later aggregate/view and Web work.
- Scope:
- Define job lifecycle, persistence/read model, and async execution contract.
- Introduce the first practical CQRS split between command processing and query
  visibility.
- Align runtime, projections, and observability with job-aware execution.
- Non-goals:
- No distributed workflow/saga engine.
- No multi-node scheduling/orchestration guarantees in this phase.
- Artifact (work): `docs/phase/phase-6.md`.

### Phase 7: Aggregate and View Completion
- Goal: finalize aggregate/view runtime model and complete CQRS separation after Job CQRS baseline.
- Scope:
- Finalize Aggregate model boundaries and execution contract.
- Finalize View model (read-side projection/query contract).
- Define aggregate-to-view synchronization boundary and consistency rules.
- Align runtime projection surfaces (`meta.*`, query/read API) with finalized model.
- Non-goals:
- No distributed workflow engine.
- No multi-node read-model replication in this phase.
- No security model redesign (handled by dedicated security phase).
- Artifact (work): `docs/phase/phase-7.md`.

### Phase 8: CML Operation Grammar Introduction
- Goal: introduce first-class `operation` grammar in CML and integrate parse->AST->generation->runtime path.
- Scope:
- Define operation syntax/semantics (`command`/`query`, parameter/response contract).
- Extend model/generator pipeline to propagate operation metadata.
- Align runtime and projection/meta visibility with generated operation metadata.
- Non-goals:
- No aggregate/view contract redesign.
- No workflow expansion.
- Artifact (work): `docs/phase/phase-8.md`.

### Phase 9: Component/Subsystem Grammar and CAR/SAR Packaging
- Goal: freeze Component/Subsystem grammar and establish CAR/SAR packaging/runtime intake.
- Scope:
- Define/freeze Component, Componentlet, ExtensionPoint, and Subsystem grammar.
- Define CAR/SAR packaging contract and precedence rules.
- Implement packaging flow in `sbt-cozy`.
- Align CNCF runtime/projection loading with packaged artifacts.
- Preserve packaged component descriptor config as runtime-visible component
  metadata for CAR-local runtime behavior.
- Non-goals:
- No new identity/account domain implementation.
- No broad runtime redesign beyond grammar/packaging alignment.
- Artifact (work): `docs/phase/phase-9.md`.

### Phase 10: Textus Identity and User Account Practicalization
- Goal: develop practical domain boundaries on top of the completed runtime/model foundations.
- Scope:
- Implement `textus-user-account` component.
- Implement `textus-identity` subsystem.
- Track `cncf-samples` as the practical verification vehicle for Phase 10.
- Align runtime/projection/meta surfaces for practical command/query use.
- Add executable specifications for account/identity integration behavior.
- Non-goals:
- No broad security redesign.
- No federation/multi-tenant expansion in this phase.
- Artifact (work): `docs/phase/phase-10.md`.

### Phase 11: Component Wiring and Subsystem Construction
- Goal: formalize Component port/binding semantics and subsystem construction through bound Components.
- Scope:
- Stabilize the Component port/binding baseline.
- Define subsystem construction via bound Components.
- Add executable specifications for Component wiring and subsystem assembly.
- Fix sample-facing wiring guidance.
- Non-goals:
- No replacement of `OperationCall` / `Engine` as the canonical execution boundary.
- No generalized plugin marketplace/runtime in this phase.
- No external service-bus integration in this phase.
- Artifact (work): `docs/phase/phase-11.md`.

### Phase 12: Web Layer
- Goal: establish CNCF Web as an operation-centric integration surface on top
  of the existing runtime, with Static Form App as the first application shape.
- Scope:
- Define REST/Form API exposure and the Static Form App mechanism.
- Define Web Descriptor responsibilities for exposure, security, and asset
  composition.
- Build Dashboard, Management Console, and Manual as shared Web applications on
  the same mechanism.
- Validate the result with `textus-sample-app`, Bootstrap 5 baseline polish,
  Textus widgets, packaging, and executable smoke coverage.
- Non-goals:
- No full SPA framework commitment in this phase.
- No broad UI generation beyond the convention-first Static Form baseline.
- Artifact (work): `docs/phase/phase-12.md`.

### Phase 13: Event Mechanism Extension
- Goal: establish subsystem-internal event collaboration as a standard CNCF
  runtime capability on top of the existing event/job foundation.
- Scope:
- Make subsystem-level shared event wiring explicit.
- Make component subscription bootstrap part of normal startup.
- Stabilize event-to-action dispatch semantics.
- Introduce boundary-aware reception policy selection for:
  - same-subsystem reception
  - external-subsystem reception
  - event name / kind / selectors based policy matching
- Support the Phase 13 baseline execution policies:
  - same-subsystem default sync reception
  - async new-job same-saga reception
  - async new-job new-saga reception
- Add internal await support, observability coverage, and executable
  specifications for the collaboration path.
- Non-goals:
- No external service-bus transport finalization in this phase.
- No ABAC-aware reception policy selection finalization in this phase.
- No async same-job same-transaction guarantee in this phase.
- Artifact (work): `docs/phase/phase-13.md`.

### Phase 14: Execution Layer Expansion
- Goal: complete the lightweight workflow execution baseline on top of the
  event/job foundation.
- Scope:
- Establish lightweight `WorkflowEngine` execution.
- Add workflow inspection and projection surfaces.
- Introduce submission-only `JCL`.
- Integrate JCL-to-workflow entrypoints.
- Harden retry/dead-letter behavior and explicit saga-id propagation.
- Non-goals:
- No full workflow product surface.
- No external orchestration engine.
- Artifact (work): `docs/phase/phase-14.md`.

### Phase 15: Job Scheduling and Timer Boundary
- Goal: finalize shared job scheduling and timer execution as a CNCF runtime
  boundary.
- Scope:
- Shared bounded `JobEngine` scheduler for async execution.
- Explicit queue priority and normalized workflow priority semantics.
- Canonical built-in timer/scheduling boundary.
- Bounded one-shot delayed root job start.
- `Consequence[JobId]` job submission contract for ordinary submit-time
  failures.
- Non-goals:
- No distributed scheduler finalization.
- No cron-like product UI.
- Artifact (work): `docs/phase/phase-15.md`.

### Phase 16: Authentication Baseline With Cwitter
- Goal: close the authentication/user-account baseline using Cwitter as the
  concrete authenticated application driver.
- Scope:
- Complete the CNCF auth/session contract on the existing
  `AuthenticationProvider` boundary.
- Make browser Web session login/logout/current-session a real runtime path.
- Adapt `textus-user-account` as the first auth provider.
- Keep provider-owned account pages for signup/signin/password-reset/optional
  2FA and keep Cwitter app code focused on timeline/post/mention/DM.
- Add CNCF message-delivery provider SPI with stub-backed password reset and
  optional 2FA.
- Harden runtime surfaces discovered by Cwitter manual use:
  structured errors, admin usability, production admin authorization,
  working-set policy, debug trace-job metadata, shared Web theme,
  provider-page light customization, locale-aware display formatting, and
  lifecycle audit defaults.
- Support both Cwitter component CAR deemed-subsystem startup and SAR deployment,
  with provider component CARs resolved from the repository or local
  `repository.d`.
- Non-goals:
- No OAuth/OIDC federation.
- No SSO.
- No mandatory/global MFA policy.
- No real SMTP/SMS provider.
- No separate Cwitter profile model.
- Artifact (work): `docs/phase/phase-16.md`.

### Phase 17: SimpleEntity Storage Shape
- Goal: make the entity storage boundary explicit and define deterministic
  SimpleEntity DB storage-shape rules.
- Status: closed.
- Scope:
- Treat `EntityPersistent` as the canonical entity storage boundary.
- Separate storage records from request, presentation, descriptor, diagnostic,
  and admin records.
- Introduce/standardize explicit storage-oriented APIs such as `toStoreRecord`
  and `fromStoreRecord` after the Record purpose taxonomy is fixed.
- Define SimpleEntity storage rules for management fields, permission,
  independent value objects, and repeated value objects.
- Move SimpleEntity authorization away from ad hoc `Record` path semantics
  toward typed security/permission access.
- Non-goals:
- No broad persistence engine replacement.
- No DB migration framework in this phase.
- No Blob payload storage.
- No permission model redesign beyond the access boundary required to stop
  using generic record-path lookup.
- Result:
- Record purpose taxonomy separates storage, presentation, logic, mutation,
  query, request, descriptor, and diagnostic records.
- `EntityPersistent.toStoreRecord/fromStoreRecord` is the storage boundary.
- Entity presentation has an explicit View Record path.
- SimpleEntity authorization uses typed security/permission access rather than
  stale generic record security paths.
- SimpleEntity storage-shape policy is defined, implemented, and covered by
  executable specs, including generated-code and unsupported scalar fallback
  coverage.
- Effective storage-shape metadata is visible in projection, Web manual, and
  component admin pages.
- Artifact (work): `docs/phase/phase-17.md`.

### Phase 19: BlogComponent Entity Image Usage
- Goal: use `textus-blog` `BlogComponent` as the concrete development driver
  for ordinary Entity-to-image binding usage.
- Status: closed.
- Scope:
- Establish the recommended way for application components to bind images to
  Entity instances using the Phase 18 Blob and Association foundation.
- Treat Blog creation as a user-account owned authoring workflow with draft,
  published, and inactive lifecycle state.
- Keep Blog read/search public for published active posts while protected
  author/admin operations handle draft, publish, deactivate, and image sync
  flows.
- Validate primary/cover image, inline image, thumbnail, and ordered supporting
  image use cases against `BlogComponent`.
- Validate article body `img` tag handling, including source URL discovery,
  managed image resolution, alt/title metadata, ordering, and inline binding
  synchronization.
- Introduce reusable CNCF HTML tree values for full-HTML parsing, article
  fragment extraction, head metadata fallback, `img` discovery, and `src`
  rewriting before considering a CML HTML datatype.
- Define how create/update/read/search operations, Aggregate/View projections,
  Web forms, admin pages, and manual/help metadata expose associated images.
- Implement CNCF runtime/Web/projection gaps discovered by the BlogComponent
  driver.
- Current BI-04 slice completed reusable `BlobProjection` output, Entity admin
  image visibility with existing Blob attach/detach controls, operation
  manual/help image-binding metadata, Entity admin create/update image
  attachments, and the generic `associationBinding` core used by
  image-specific binding. It also now includes `childEntityBinding` for
  SalesOrder/SalesOrderLine-style same-request child Entity creation from an
  operation result `entity_id`, plus generated `relationshipDefinitions` for
  Cozy-authored association/aggregation/composition metadata, including
  embedded value object composition stored in parent Entity fields. The
  `textus-blog` driver validates those generated definitions with
  `BlogPost.images` as BlobAttachment Association metadata and
  `BlogPost.inlineImages` as child-parent-id-field composition metadata. The
  latest BI-04 slice adds non-image Association admin/manual surfaces for
  generic association list, attach, detach, and Entity detail rendering, plus
  operation HTML/Form API binding adapters for image upload/existing Blob
  attachments and generic Association target id inputs outside Entity admin.
  It also standardizes `filebundle` as a core DataType so command execution can
  keep directory, single-file, and existing-ZIP inputs as path-preserving
  FileBundle values while client HTTP transport converts them to validated ZIP
  payloads at the network boundary. Packaged source activation was hardened so
  `--component-dev-dir` and `--subsystem-dev-dir` are selector-less development
  startup routes, while expanded `car.d` and `sar.d` remain explicit
  loader/debug inputs via `--component-car-dir` and `--subsystem-sar-dir`.
  Legacy CAR Web metadata was sourced from `src/main/car/web`; current Static
  Form Web descriptor source uses `src/main/web-inf`, Web application resources
  remain under `src/main/web`, and private Web resources use `WEB-INF` rather
  than `META-INF`.
  AF-01 adds reusable CNCF AtomFeed
  model/projection/rendering support and applies it to BlogComponent as a
  public `atomFeed` query for published active posts.
  BW-01 adds the component-owned `textus-blog` Web app using Static Form
  file-layout routing: `src/main/web/index.html` mounts at `/web/blog`, public
  reading is on `/web/blog/publicblogs`, authenticated authors manage posts on
  `/web/blog/userblogs`, and create/update use `/web/blog/new` and
  `/web/blog/update` with page-local result templates. Authors can upload Blog
  file bundles and insert existing Blob images through an editor picker.
  The latest inline-image core slice adds Textus URN parsing/resolution,
  Blob URN resolution, and reusable Blob inline-image normalization/attachment
  UoW operations. HTML fragment image references are normalized to Textus URNs
  for persisted content, relative filebundle images can be registered as
  managed Blobs, external URLs can be preserved or captured as metadata-only
  Blob rows, and public rendering expands URNs back to CNCF Blob content URLs.
  Phase 19 now generalizes that image-only slice into SimpleEntity content
  reference occurrences. The implemented HTML surface covers `img/src`,
  `video/src`, media `source/src`, `a/href`, and `a[download]/href`
  attachment references. `iframe/src` is deferred until an embed/sandbox
  policy exists.
  Entity-to-media/blob relationships are separate from occurrence data, which
  becomes the content-derived reference index. `textus-blog` now stores
  generated occurrences in `BlogPost.contentAttributes.references`, retires the
  Blog-specific inline image Entity from the runtime path, rejects
  `contentReferences` as external operation input, and synchronizes inline
  Associations from server-derived references. MB-01 adds
  CNCF builtin `Image`, `Video`, `Audio`, and `Attachment` Entities layered
  over BlobStore Blob metadata through `blobId`. The Textus URN vocabulary
  splits document references into `image`, `video`, `audio`, `attachment`, and
  generic `blob` kinds, for example `urn:textus:image:{value}` and
  `urn:textus:attachment:{value}`. New inline image content uses image URNs and
  `MediaAttachment`; Blob remains the generic fallback Entity for storage-level
  access, compatibility, and payloads outside the media kinds. `attachment` is
  reserved for CNCF-opaque formats such as Excel or Word attached as
  supporting Entity material. CT-01 makes content format/mimetype handling an
  explicit SimpleEntity content concern: `ContentAttributes.content` now uses
  `ContentBody`, `mimeType`, `charset`, and `ContentMarkup`; HTML fragments
  render through an article wrapper, GFM-compatible Markdown renders to HTML
  including table support, and SmartDox now has a Scala 3 parser/AST/rendering
  core in `simplemodeling-lib` for CNCF content rendering and reference
  extraction. The SmartDox slice preserves XML/JSON structured tokens and
  rewrites only parser source-spanned image target text to canonical Textus
  image URNs, while link references remain indexed without rewriting. Source
  spans mark rewrite candidates and now cover headings, lists, definition
  lists, table cells, captions, quote prose, and mapped inline markup in
  addition to ordinary paragraphs and block image lines. Markdown
  inline image/link references now feed the same content reference index:
  `![alt](src)` image destinations are normalized to image URNs, while
  `[label](href)` destinations are indexed without rewriting. Reference-style,
  collapsed, and shortcut Markdown images now normalize definitions and
  destinations to image URNs; reference-style links and autolinks are indexed
  without rewriting. The SmartDox Textus profile records the safe
  CNCF/Textus authoring subset, disabled executable/site features, XML/JSON
  structured token behavior, and source-span-aware image rewrite policy. The content storage
  policy keeps small text inline
  and overflows larger bodies through charset-aware byte sizing, leaving
  binary/opaque referenced payloads under Blob/media boundaries. SD-01B fixes
  the i18n/content boundary: existing `I18n*` values remain the standard for
  short localized metadata and bounded help/descriptive prose, while
  Blog/article/document bodies use `ContentBody`; rich multilingual document
  bodies are reserved for the future SmartDox Textus profile. The
  `textus-blog` driver now uses project-local
  version files rather than any `cncf-samples` version root when running its
  Web app against local CNCF snapshots. Job-adjacent verification now uses
  shared `JobEngineTestFixture` polling helpers and managed subsystem/job
  lifecycle fixtures, while real scheduler observation-window assertions are
  isolated in the timing-tagged `JobRetryTimingSpec` instead of ordinary
  `sbt test`. Entity kind and Working Set runtime policy is documented outside
  the authorization model: canonical `entityKind` values are `master`,
  `document`, `workflow`, `task`, `actor`, `asset`, and `system`; `BlogPost` is a CMS
  public-content document with a store-backed canonical record, Working Set
  disabled by default, and view/index/cache projections as the
  read-optimization path. The first
  runtime application of that policy is now in place: CNCF `ViewSpace` has
  application-facing read-side registration helpers, `ViewCollection` has
  explicit shared/principal/disabled query cache scopes, and `textus-blog`
  reads list/search/feed/slug/author dashboard surfaces through derived Blog
  view cache rows while detail content still loads the canonical store-backed
  `BlogPost`. EK-02 normalized `entityKind` default runtime policy through a
  single CNCF policy source and documented `operationKind` as a shrinking
  legacy `resource` / `task` bridge for compatibility and ABAC context. Phase
  19 also decides the `EntityId` runtime namespace policy: `major` / `minor`
  are operational partition keys, not layer identifiers; the default namespace
  is `single/global`; runtime configuration keys are
  `textus.id.namespace.major` and `textus.id.namespace.minor`; `sys/sys` is
  migration debt.
- Result: Phase 19 is closed. Remaining work is tracked as future platform,
  distributed-system, scalability, media-model, transaction/event, fallback,
  recovery, workflow-residency, optimistic-locking, and runtime-namespace
  hardening items below.
- Non-goals:
- No new Blob payload storage backend in CNCF core.
- No S3/S3-compatible BlobStore provider implementation in this phase.
- No thumbnail generation, image transformation, virus scanning, or resumable
  upload implementation.
- No payload embedding in ordinary Entity records.
- No finalized CML primitive datatype lock-in for HTML, Markdown, or SmartDox
  until the SimpleEntity content operation model is proven.
- Artifact (work): `docs/phase/phase-19.md`.

### Phase 20: Hierarchical Tagging and Knowledge Structure
- Goal: add CNCF builtin hierarchical Tags and validate them through CNCF
  admin/runtime and `textus-blog`.
- Status: closed; core Tag runtime, generic CNCF admin/manual surfacing,
  `textus-blog` driver, and closure verification are complete.
- Scope:
- Add `Tag` as a `SimpleEntity`-backed builtin master Entity.
- Treat the Tag hierarchy as a strict tree in this phase.
- Keep canonical Tag records store-backed while making the runtime Tag tree a
  resident Working Set candidate.
- Store Entity-to-Tag links through Association records, not embedded fields
  on ordinary domain Entities.
- Support parent Tag search with descendant expansion by default and explicit
  direct-only matching when needed.
- Support both lightweight CMS-style tagging and powertype-like external
  classification.
- Use CNCF admin/runtime as the generic driver for Tag tree management,
  arbitrary Entity tag attach/detach, and tag-expanded Entity search.
- Use `textus-blog` as the application driver for BlogPost tags, public tag
  navigation, and parent-tag descendant search.
- Completed so far:
- Runtime Tag model, TagSpace-scoped resident tree cache, effective
  Subsystem/Component/User/explicit TagSpace merge, TagAttachment Association,
  generic tag operations, Bootstrap 5 Tag admin/manual/projection surfaces, and
  `textus-blog` shared `blog` TagSpace integration.
- Remaining:
- None for Phase 20. RDF/Knowledge Graph integration and DAG/polyhierarchy Tag
  graphs remain future work outside Phase 20.
- Non-goals:
- No RDF store, RDF import/export, or external knowledge graph integration in
  this phase.
- No DAG/polyhierarchy Tag graph.
- No compile-time CML type generation from powertype-like Tags.
- No full-text or embedding search backend implementation.
- Artifact (work): `docs/phase/phase-20.md`.

### Phase 21: Web Next Stage / Static Form UI
- Goal: advance the CNCF Web layer after the Phase 12 Static Form baseline by
  standardizing Bootstrap 5 UI primitives, expanding Textus widgets, and adding
  reusable dialog-style action surfaces.
- Status: closed.
- Scope:
- Use CNCF admin/runtime pages, Static Form App pages, and selected
  `textus-blog` pages as concrete drivers.
- Keep the Web layer convention-first, server-rendered, and usable without
  JavaScript.
- Normalize page shell, breadcrumbs, action bars, cards, responsive tables,
  forms, alerts, empty states, job panels, and development debug panels around
  Bootstrap 5.
- Expand Textus widgets as server-rendered Bootstrap components over the
  existing property/result/action metadata model.
- Add reusable dialog-style action surfaces that reuse existing action metadata
  and provide no-JS fallbacks.
- Completed:
- Phase 21 work documents are opened and the Static Form UI scope is selected.
- Bootstrap primitive normalization, Textus widget expansion, dialog-style
  action surfaces, targeted CNCF admin/runtime driver pages, selected
  `textus-blog` driver pages, application-level Job UX baseline, the Web-facing
  full-text search planning/UI baseline, and the Static Form UI generation
  composition contract are implemented as partial Phase 21 slices. WN-14 also
  defines SPA hosting and API gateway as explicit deployment boundaries without
  adding a SPA runtime, and WN-15 completes the developer-facing Web
  documentation path.
- Remaining:
- None. Post-Phase 21 work should select the next development item explicitly.
- Non-goals:
- No SPA framework adoption as the default CNCF Web mode.
- No API gateway runtime or implicit separate SPA hosting mode.
- No visual design system separate from Bootstrap 5.
- No broad UI generation, file generation, or standalone wireframe DSL outside
  the Static Form layout composition contract.
- No Component Web page composition without explicit descriptor opt-in.
- Artifact (work): `docs/phase/phase-21.md`.

## 4. Relationship Between Phases
- Later phases depend on earlier phases.
- Phase 1.5 constrains Phase 2 and Phase 3.
- Execution model must not be changed by demo needs.
- Phase 4 depends on Phase 3 outputs (domain model / CRUD scaffolding as baseline consumers).
- Phase 5 depends on Phase 4 (events may reference state transitions and state machine lifecycle).

## 5. How to Read the Documents
- CNCF developers: use this strategy to sequence work.
- Demo/article authors: respect phase boundaries.
- AI assistants (Codex / ChatGPT): treat this as the top-level planning context.
- Notes contain execution details and results for each phase.

## Process Status Pointers
- Active phase: `docs/phase/phase-48.md` with
  `docs/phase/phase-48-checklist.md` (started Jul. 23, 2026).
- Latest closed phase: `docs/phase/phase-47.md` with
  `docs/phase/phase-47-checklist.md` (Jul. 22, 2026).
- Status interpretation rules: `docs/rules/stage-status-and-checklist-convention.md`
- Post-completion corrective work uses the formal
  `PM-<phase>-<sequence>` ledger and ADMIT through CLOSE workflow defined by
  those status rules. Closed phase work groups remain frozen; new capabilities
  and explicit deferrals stay in their owning future phases.
- Latest post-closure maintenance: Jul. 18, 2026 scoped concurrency admission.
  CNCF now exposes a runtime-installed, per-logical-scope, nonblocking permit
  gate inherited through `ScopeContext`. It rejects saturated or unconfigured
  scopes structurally and provides deterministic permit release for synchronous
  `Consequence` work. Textus AI is the first planned consumer; provider and
  application policy configuration remain outside this framework primitive.
- Latest post-closure maintenance: Jul. 15, 2026 descriptor-bound component
  runtime configuration preservation. Materialized component instances retain
  their repository origin, so later duplicate discovery cannot replace a
  configured SAR participant with an unconfigured prototype. The CBD Support
  and SIE representative SAR verifies that global MCP disable policy narrows
  the live composed tool catalog from thirteen tools to zero.
- Previous post-closure maintenance: Jul. 14, 2026 configured assembly runtime
  defaults. An explicitly selected assembly descriptor now contributes its
  `config` entries to resolved runtime configuration while preserving the
  higher precedence of test descriptors and command-line arguments. ArtScene
  verifies this contract with standalone and account-backed multi-user
  assemblies.
- Previous post-closure maintenance: Jul. 14, 2026 MCP publication hardening.
  MCP readiness is default-deny and service-qualified, runtime CAR/SAR policy
  can only narrow the declared surface, named JSON arguments retain generated
  request typing, and tool descriptions prefer CML operation metadata. The
  contract is verified by SIE and CBD Support through their separately owned
  knowledge and component-development tool surfaces.
- Previous post-closure maintenance: Jul. 13, 2026 CNCF I18N text
  normalization.
  The public `display-safe-v1` profile now provides NFC, spacing, invisible
  formatting, and Japanese display-width canonicalization with
  `ExecutionContext` locale defaults and optional transformation provenance.
  The API is available on the `0.5.1-SNAPSHOT` development line; stable
  `0.5.0` remains the recommended released runtime and does not claim this API.
- Earlier post-closure maintenance: Jul. 12, 2026 provider-neutral browser
  rendering controls. `ToolchainRunner.renderWebPage` preserves the existing
  positional metadata contract and adds optional User-Agent plus an explicit
  browser profile. Literal User-Agent use remains standard behavior; reviewed
  site compatibility is opt-in and validated by Textus Toolchain Runner and
  ArtScene's Yamanashi driver through the normal Scraper component route.
- Earlier post-closure maintenance: Jul. 12, 2026 CNCF test descriptor and
  test-home hardening. Explicit `test.yaml` / `test.json` descriptors can now
  replace runtime and component datastores through logical `type: local` +
  `path` shorthand, and `cncf test --home` / `--temporary-home` provides
  test-owned CNCF home overlays without changing JVM `user.home`. Normal
  assembly dependencies remain resolvable unless repository inheritance is
  explicitly disabled. Explicit `local` / `sqlite` datastore declarations now
  require a path instead of silently selecting in-memory storage, and missing
  `--test-config` / `--home` values fail deterministically.
- Previous post-closure maintenance: Jul. 10, 2026 Material profile static asset
  hardening. The generated Web UI asset set now includes Bootstrap-compatible
  application shell helpers and local masked Material-style icon helpers for
  generated/admin Web surfaces. This remains Phase 28 post-closure maintenance
  and does not reopen deferred Material theme marketplace or frontend package
  lifecycle work.
- Previous post-closure maintenance: Jul. 9, 2026 caller-side canonical SPI
  invocation tracing. Provider-neutral SPI services installed into caller
  component sockets now record `spi.<contract>.<operation>` calltree spans and
  `spi.invocation` runtime metrics while keeping provider payloads out of
  observability output. Provider implementations that call CNCF operations still
  get the existing nested action/internal-DSL traces inside the SPI span.
- Previous post-closure maintenance: Jul. 9, 2026 AI runner tool requirement
  contract. `AiRunnerRequirement` can now carry provider-neutral logical AI
  tool requests such as URL context and web search, while unknown tool names
  remain preserved in the CNCF contract so provider adapters can return
  structured unsupported or invalid-tool failures instead of silently dropping
  requested behavior.
- Latest post-closure maintenance: Jul. 14, 2026 CAR documentation route
  alignment. Component manuals packaged from `src/main/car/manual/*` are
  served through `/man/{component}/*`; generated component Help links to CLI
  help, Manual, canonical `/openapi.json`, and `/mcp`; and the canonical
  OpenAPI route shares the compatibility route's authorization and production
  visibility policy.
- Previous post-closure maintenance: Jul. 9, 2026 CAR assembly dependency
  activation hardening. `--component-file` / component-CAR startup now honors
  component dependencies declared by the CAR-local assembly descriptor, activates
  them from active/search repositories, and fails startup deterministically when
  a declared dependency is unresolved. The diagnostic identifies the missing
  component, requesting CAR/subsystem descriptor, assembly descriptor, and
  configured repositories.
- Previous post-closure maintenance: Jul. 8, 2026 CAR runtime intake and plain
  factory SPI wiring hardening. Component CAR descriptors are now required to
  declare name, version, and component metadata; CAR discovery can instantiate
  plain `Component.Factory` implementations in addition to bundle factories;
  and socket wiring is covered for providers loaded from component CARs. The
  runtime no longer auto-activates cwd `component.d` as a default active
  repository.
- Previous post-closure maintenance: Jul. 8, 2026 Help/Manual and CAR
  developer guidance alignment. Generated Help and packaged Manual routes are
  documented as development/operator inspection surfaces, canonicalized under
  `/help` and `/man`, and hidden in production operation mode. CAR developer
  guidance now treats `src/main/car` as the default `packaging.kind: car`
  source directory and highlights `src/main/car/assembly-descriptor.yaml` as
  the standard component-local assembly defaults source for wiring,
  SPI/provider selection, and required provider component declarations.
- Previous post-closure maintenance: Jul. 8, 2026 explicit test descriptor
  overlay for component integration tests. Test runs may pass
  `--textus.test.descriptor=<path>` / `--cncf.test.descriptor=<path>` to add
  runtime test config and assembly SPI provider bindings without publishing a
  separate test-only CAR. Descriptor paths are resolved from the runtime cwd,
  malformed SPI bindings fail deterministically, and `provider.service` remains
  reserved until service-level provider matching is implemented.
- Previous post-closure maintenance: Jul. 7, 2026 Web route namespace
  hardening. Component-owned Static Form Web apps use canonical
  `/web/{component}/{webApp}` routes, generated form indexes live under
  `/form/{component}`, and `/web/{webApp}` is available only through explicit
  SAR/subsystem aliases. App-level `entry: true` may additionally expose a
  component Web entry at `/web/{component}` without restoring `/form`
  fallback.
- Previous post-closure maintenance: Jul. 5, 2026 AI runner per-call selection
  metadata. `AiRunnerRequirement` now carries provider-neutral `purpose` and
  `model` hints so downstream components can mix worker and judge AI calls
  through one socket without provider-specific request properties.
- Earlier post-closure maintenance: Jul. 2, 2026 provider-neutral SPI baseline.
  CNCF now exposes canonical `org.goldenport.cncf.spi` contracts and an
  `org.goldenport.cncf.spi.ai.runner.AiRunner` socket/provider protocol, with
  bootstrap-time resolution across already loaded components. `textus-ai`
  publishes the first AI runner provider adapter while retaining its existing
  generate/chat operations.
- Previous post-closure maintenance: Jul. 1, 2026 JCL definition input now uses
  the shared record/config loading path for YAML, JSON, XML, HOCON, and
  properties-style files, preserving the selected JCL format on JobDefinition
  records so later compensation/profile handling can parse the original source
  correctly.
- Earlier post-closure maintenance: Jun. 29, 2026 CAR development and CLI install
  alignment. CNCF keeps command execution on canonical
  `component.service.operation` selectors, `cncf-launcher` and
  `textus-launcher` own target-first convenience syntax and generated command
  installation, and `docs/notes/car-development-start-guide.md` records the
  component developer startup path.
- Previous post-closure maintenance: Jun. 28, 2026 launcher/runtime version
  reporting alignment for development-runtime validation. CNCF now exposes a
  runtime `version` command backed by generated build metadata so `cozy`,
  `cncf`, and `textus` launchers can report the selected development runtime
  version without resolving a published runtime artifact.
- Earlier post-closure maintenance: Jun. 27, 2026 Phase 22 execution envelope
  contract alignment for downstream Cozy/sbt-cozy scripted use. The public
  execution metadata keys are kebab-case and `requested-mode` keeps the
  requested contract token.

## 6. Explicit Non-Goals
- No skipping phases.
- No CRUD before demo foundation.
- No REST adapter explosion.
- No demo-driven architecture distortion.

## 7. Current Phase Status Snapshot

- Phase 4: closed (`docs/phase/phase-4.md`)
- Phase 5: closed (`docs/phase/phase-5.md`)
- Phase 6: closed (`docs/phase/phase-6.md`)
- Phase 7: closed (`docs/phase/phase-7.md`)
- Phase 8: closed (`docs/phase/phase-8.md`)
- Phase 9: closed (`docs/phase/phase-9.md`)
- Phase 10: closed (`docs/phase/phase-10.md`)
- Phase 11: closed (`docs/phase/phase-11.md`)
- Phase 12: closed (`docs/phase/phase-12.md`)
- Phase 13: closed (`docs/phase/phase-13.md`)
- Phase 14: closed (`docs/phase/phase-14.md`)
- Phase 15: closed (`docs/phase/phase-15.md`)
- Phase 16: closed (`docs/phase/phase-16.md`)
- Phase 17: closed (`docs/phase/phase-17.md`)
- Phase 18: closed (`docs/phase/phase-18.md`)
- Phase 19: closed (`docs/phase/phase-19.md`)
- Phase 20: closed (`docs/phase/phase-20.md`)
- Phase 21: closed (`docs/phase/phase-21.md`)
- Phase 22: closed (`docs/phase/phase-22.md`)
- Phase 23: closed (`docs/phase/phase-23.md`)
- Phase 24: closed (`docs/phase/phase-24.md`)
- Phase 25: closed (`docs/phase/phase-25.md`)
- Phase 26: closed (`docs/phase/phase-26.md`)
- Phase 27: closed (`docs/phase/phase-27.md`)
- Phase 28: closed (`docs/phase/phase-28.md`)
- Phase 29: closed (`docs/phase/phase-29.md`)
- Phase 30: closed (`docs/phase/phase-30.md`)
- Phase 31: closed (`docs/phase/phase-31.md`)
- Phase 32: closed (`docs/phase/phase-32.md`)
- Phase 33: closed (`docs/phase/phase-33.md`)
- Phase 34: closed (`docs/phase/phase-34.md`)
- Phase 35: closed (`docs/phase/phase-35.md`)
- Phase 36: closed (`docs/phase/phase-36.md`)
- Phase 37: closed (`docs/phase/phase-37.md`)
- Phase 38: closed (`docs/phase/phase-38.md`)
- Phase 39: closed (`docs/phase/phase-39.md`)
- Phase 40: closed (`docs/phase/phase-40.md`)
- Phase 41: closed (`docs/phase/phase-41.md`)
- Phase 42: closed (`docs/phase/phase-42.md`)
- Phase 43: closed (`docs/phase/phase-43.md`)
- Phase 44: closed (`docs/phase/phase-44.md`)
- Phase 45: closed (`docs/phase/phase-45.md`)
- Phase 46: closed (`docs/phase/phase-46.md`)
- Phase 47: closed (`docs/phase/phase-47.md`)
- Phase 48: closed (`docs/phase/phase-48.md`)
- Phase 49: closed (`docs/phase/phase-49.md`)
- Phase 50: closed
  (`docs/phase/phase-50.md`)
- Phase 51: closed (`docs/phase/phase-51.md`)
- Phase 52: closed (`docs/phase/phase-52.md`)

## 8. Completed Development Item History

This section is different from the Phase Overview above.

- Phase Overview explains the intended role of each numbered phase in the
  long-term development sequence.
- Completed Development Item History records major work areas that have already
  been closed and points to the concrete phase/checklist/closure documents.
- A history item usually corresponds to one phase-sized development area, but
  this section is written from the viewpoint of completed work areas rather
  than from the viewpoint of chronological planning.

### 8.1 Web Layer
Completed in Phase 12.

- Closed dashboard: `docs/phase/phase-12.md`
- Closed checklist: `docs/phase/phase-12-checklist.md`
- Closure note: `docs/notes/phase-12-web-closure.md`
- Completed scope:
  - operation-centric Web integration surface
  - REST/Form API exposure and Static Form App mechanism
  - Web Descriptor model and runtime completion
  - dashboard / management console / manual baseline
  - Bootstrap 5 baseline and first-pass Textus widget set
  - Web app packaging, local assets, and descriptor-scoped asset composition
  - shortid, job UX baseline, result/detail navigation, and action metadata normalization
  - executable specifications and sample-app smoke validation through `textus-sample-app`

### 8.2 Component Wiring and Subsystem Construction
Completed in Phase 11.

- Closed dashboard: `docs/phase/phase-11.md`
- Closed checklist: `docs/phase/phase-11-checklist.md`
- Completed scope:
  - Component port/binding baseline
  - subsystem construction via bound Components
  - executable wiring and assembly specifications
  - sample-facing wiring rules

### 8.3 Execution Layer Expansion
Completed in Phase 14.

- Closed dashboard: `docs/phase/phase-14.md`
- Closed checklist: `docs/phase/phase-14-checklist.md`
- Completed scope:
  - lightweight `WorkflowEngine` baseline
  - workflow inspection/projection surfaces
  - submission-only `JCL`
  - JCL-to-workflow entrypoint integration
  - retry/dead-letter hardening
  - explicit saga-id propagation
  - explicit-rule-only ABAC matching in event reception

### 8.4 Job Scheduling and Timer Boundary
Completed in Phase 15.

- Closed dashboard: `docs/phase/phase-15.md`
- Closed checklist: `docs/phase/phase-15-checklist.md`
- Completed scope:
  - shared bounded `JobEngine` scheduler for async execution
  - explicit queue priority and normalized workflow priority semantics
  - canonical built-in timer/scheduling boundary
  - bounded one-shot delayed root job start
  - `Consequence[JobId]` job submission contract for ordinary submit-time failures

### 8.5 Authentication Baseline and Cwitter Runtime Hardening
Completed in Phase 16.

- Closed dashboard: `docs/phase/phase-16.md`
- Closed checklist: `docs/phase/phase-16-checklist.md`
- Completed scope:
  - CNCF auth/session contract centered on `AuthenticationProvider`
  - browser Web session login/logout/current-session runtime path
  - `textus-user-account` as the first auth provider
  - provider-owned signup/signin/password-reset/optional 2FA pages
  - CNCF message-delivery provider SPI and built-in stub provider
  - Cwitter auth-aware baseline with post, mention, and direct-message flows
  - Cwitter minimal-code sample direction using provider pages directly
  - structured Web/API error display based on `Conclusion` detail codes
  - management console/manual/admin usability improvements
  - production admin authorization using privilege ceiling plus role policy
  - working-set policy and async startup fallback to direct store search
  - debug trace-job metadata and job-specific calltree retention policy
  - shared Web theme and provider common page light customization
  - locale/time-zone aware display formatting
  - lifecycle audit defaults for SimpleEntity create/update
  - component CAR deemed-subsystem startup with repository-resolved provider
    component CAR dependencies
  - SAR override model that preserves component CAR defaults and overrides by
    field

### 8.6 SimpleEntity Storage Shape
Completed in Phase 17.

- Closed dashboard: `docs/phase/phase-17.md`
- Closed checklist: `docs/phase/phase-17-checklist.md`
- Source note: `docs/journal/2026/04/simpleentity-db-storage-shape-note.md`
- Completed scope:
  - Record purpose taxonomy and boundary rules
  - explicit `EntityPersistent.toStoreRecord/fromStoreRecord` storage boundary
  - View Record boundary for entity presentation
  - migration of DB Record boundary call sites to store APIs
  - typed SimpleEntity security/permission access for authorization
  - SimpleEntity storage-shape policy for management fields, security identity,
    compact permission, scalar fields, value objects, and promoted children
  - executable storage-shape coverage, including generated-code and unsupported
    scalar fallback specs
  - storage-shape metadata projection for component describe/schema
  - storage-shape visibility in Web manual and component admin entity pages

### 8.7 Builtin Blob Management Component
Completed in Phase 18.

- Closed dashboard: `docs/phase/phase-18.md`
- Closed checklist: `docs/phase/phase-18-checklist.md`
- Source note: `docs/journal/2026/04/blob-management-component-specification-note.md`
- Final implementation snapshot:
  - CNCF: `22f0f32 Add structured Blob validation diagnostics`
  - goldenport core/simplemodeling-lib: `3725ce6 Add structured validation diagnostics`
- Completed scope:
  - builtin Blob metadata model as a SimpleEntity-backed management entity
  - managed and external-url Blob source modes
  - BlobStore SPI with in-memory/local backends, configurable backend selection,
    provider/plugin extension points, and restart-safe local sidecar metadata
  - authorized CNCF content route `/web/blob/content/{id}` with cache/content
    headers and conditional GET
  - post-close Blob core hardening guardrails for BlobStore/content URL
    boundaries, id-based content routes, and missing-payload route failures
  - user-facing Blob register/read/metadata/attach/detach/list operations
  - admin-facing Blob list/get/delete/association/store-status operations
  - Web/admin Blob metadata, association, store, delete, attach, and detach pages
  - generic Association runtime foundation used by Blob attachment
  - application create/update Blob attachment workflow for uploads and existing
    Blob ids
  - Aggregate/View Blob metadata projection with flat additive `blobs` rows,
    display/download URLs, ordering, and no inline payload bytes
  - Blob-required authorization support: role-to-capability expansion,
    resource policies for collections/associations/stores, operation integration,
    and read-only authorization visibility
  - upload hardening: external URL safety, content type syntax, byte-size/digest
    validation, max upload size, and MIME-kind policy
  - Blob operational metrics and structured observability using common
    `Consequence` / `Conclusion` validation facets instead of component-local
    error codes or message parsing
- Deferred scope:
  - S3/S3-compatible BlobStore implementation is tracked under AwsComponent,
    not CNCF core.
  - Broader ACL administration, subject grant UI, role lifecycle UI, and
    organization-grade policy management remain under 9.3 Security.
  - Broader Observation semantics and structured failure normalization remain
    under 9.7.
  - Retention policy, signed URLs, configurable MIME allowlists, thumbnail
    generation, virus scanning, and resumable upload remain future Blob/AWS
    hardening work.

### 8.8 BlogComponent Entity Image Usage
Completed in Phase 19.

- Closed dashboard: `docs/phase/phase-19.md`
- Closed checklist: `docs/phase/phase-19-checklist.md`
- Final implementation snapshot:
  - CNCF: `0a57c64 Extend content references to HTML media`
- Completed scope:
  - application-driven Entity image binding contract using `textus-blog`
    `BlogComponent`
  - Blog authoring lifecycle driver covering draft, published, inactive,
    public-read, author, and admin flows
  - reusable CNCF HTML tree parsing and fragment rewriting support
  - reusable Atom feed model/projection/rendering applied to Blog published
    active posts
  - component-owned Blog Web app driver over Static Form file-layout routing
  - Textus URN and URN repository baseline for document-facing references
  - SimpleEntity `ContentAttributes` / `ContentReferenceOccurrence` model for
    content-derived reference metadata
  - `BlogInlineImage` retirement in favor of
    `BlogPost.contentAttributes.references`
  - builtin Blob-backed media Entities for Image, Video, Audio, Attachment, and
    generic Blob fallback
  - media/document Textus URNs for image, video, audio, attachment, and blob
  - `MediaAttachment` Association as Entity-to-media relationship, with
    `BlobAttachment` retained for lower-level compatibility
  - HTML reference normalization for `img/src`, `video/src`, media
    `source/src`, plain `a/href` indexing, and `a[download]/href` attachment
    normalization; `iframe/src` is deferred to a future embed/sandbox policy
  - GFM-compatible Markdown rendering/reference normalization, including
    inline, reference-style, collapsed, shortcut, and autolink support where
    appropriate
  - SmartDox parser/AST/rendering/reference extraction baseline in
    `simplemodeling-lib`, plus Textus profile documentation and
    source-span-aware image rewrite for safe parser-spanned targets
  - `ContentBody`, `ContentMarkup`, MIME type, charset, and content
    inline/overflow storage policy baseline
  - Entity kind taxonomy and default runtime policy documentation with
    `master`, `document`, `workflow`, `task`, `actor`, and `asset`
  - BlogPost runtime classification as a CMS public-content document whose
    canonical record stays store-backed with Working Set disabled by default
  - first CNCF View cache projection usage for Blog public list/search/feed,
    slug lookup, and author dashboards, including principal-scoped query cache
  - `entityKind` default policy normalization and `operationKind` shrinkage to
    compatibility / ABAC context labeling
  - `EntityId.major/minor` operational namespace policy and initial
    `single/global` default implementation
  - job/subsystem lifecycle fixture hardening and separation of real scheduler
    timing checks from ordinary `sbt test`
- Deferred scope:
  - S3/S3-compatible BlobStore provider remains under AwsComponent.
  - `iframe/src` normalization requires a separate embed/sandbox policy.
  - MediaAttributes cleanup remains a future platform item.
  - Transaction outcome event lanes, ServiceCall fallback, compensation
    recovery events, workflow active-state residency, Entity/Aggregate version
    conflict policy, distributed component runtime, inter-component Saga, and
    persistent materialized view storage remain future development items.
  - Runtime namespace SAR/CAR descriptor defaults and remaining accidental
    `sys/sys` cleanup remain under Runtime Namespace Descriptor Defaults.

### 8.9 Event Mechanism Extension
Completed in Phase 13.

- Closed dashboard: `docs/phase/phase-13.md`
- Closed checklist: `docs/phase/phase-13-checklist.md`
- Completed scope:
  - subsystem-level shared event wiring
  - component subscription bootstrap
  - event-to-action dispatch and continuation/job semantics
  - boundary-aware reception policy selection by subsystem origin, event name,
    event kind, and selectors
  - same-subsystem default sync reception
  - async new-job same-saga reception
  - async new-job new-saga reception
  - internal await support
  - executable specifications and observability coverage
- Deferred scope remains under 9.2 Event Mechanism Follow-ups.

### 8.10 Tagging and Knowledge Structure
Completed in Phase 20.

- Closed dashboard: `docs/phase/phase-20.md`
- Closed checklist: `docs/phase/phase-20-checklist.md`
- Completed scope:
  - CNCF builtin hierarchical `Tag` model
  - `SimpleEntity`-backed master Tag records with TagSpace-scoped resident tree
    lookup
  - dot notation such as `a.b.c` as canonical Tag path/name grammar
  - effective runtime merge of Subsystem, Component, and User TagSpaces in
    `ExecutionContext`
  - operational master TagSpaces, shared application TagSpaces such as `blog`,
    and user-editable TagSpaces for personal tagging
  - Entity-to-Tag links through Associations
  - parent Tag search with descendant expansion
  - CNCF runtime/admin/manual/projection Tag management surfaces
  - `textus-blog` BlogPost tag navigation/search driver
  - resident TagTree cache use for effective TagSpaces
  - tag-expanded Entity search through EntityStore filtering
- Deferred scope remains under 9.5 Knowledge Structure Follow-ups.

### 8.11 Web Next Stage / Static Form UI
Completed in Phase 21.

- Closed dashboard: `docs/phase/phase-21.md`
- Closed checklist: `docs/phase/phase-21-checklist.md`
- Completed scope:
  - Bootstrap 5 primitive normalization for CNCF admin/runtime, system console,
    job/admin result, and shared result sections
  - Textus widget card/list/feedback surfaces, including card-list layout,
    empty-state actions, source-driven nav lists, and conservative Bootstrap
    feedback/status variants
  - `textus:confirm-action` dialog-style action surfaces with Bootstrap modal
    markup and no-JS fallback
  - CNCF admin/runtime driver page polish for Blob admin, Association admin,
    result action rows, destructive detach confirmation, performance
    diagnostics, form operation pages, default form results, and Web Descriptor
    detail pages
  - selected `textus-blog` driver page polish for user post list/results,
    editor/fallback edit Bootstrap cards, selected tag filter parity, and
    modal-style image/import surfaces
  - application-level Job UX baseline for Form-launched asynchronous Commands
    through `/web/{app}/jobs` and `/web/{app}/jobs/{jobId}`
  - development-mode collapsed execution debug panel and CallTree display for
    Form/HTML operation result pages
  - full-text Web search planning/UI baseline through `WebSearchQueryPlanner`,
    admin entity search cards, View search metadata, and deterministic
    unsupported feedback for semantic/hybrid modes without a backend
  - Static Form UI generation contract and `WEB-INF` layout/partial contract
  - Subsystem Web app composition from Component Web, including the
    `textus-blog` deemed-subsystem driver and descriptor-driven shell owner
    selection for multi-Component deemed-Subsystems
  - Progressive Enhancement / Island boundary contract
  - SPA hosting / API gateway boundary design, including CNCF-hosted minimal SPA
    boundary note
  - application developer documentation path and Web document index updates
- Deferred scope remains under 9.1 Web Next Stage Follow-ups.

### 8.12 Job Management
Completed in Phase 22.

- Closed dashboard: `docs/phase/phase-22.md`
- Closed checklist: `docs/phase/phase-22-checklist.md`
- Completed scope:
  - Command execution policy normalization around explicit interface timing,
    Job run timing, managed-by-Job policy, and canonical `Sync`, `JobSync`,
    `JobAsync`, and `JobSyncWithAsyncCont` modes, with synchronous direct/no-Job
    as the ordinary default.
  - Job SimpleEntity management as a CNCF `entityKind = system` runtime
    management projection synchronized from JobEngine lifecycle snapshots.
  - Canonical single-Job JCL diagnostics for declared Event/Action chains,
    observed profile reconstruction, and declared-vs-observed comparison.
  - JobDefinition SimpleEntity management as a separate `entityKind = system`
    reusable definition record, including `jobDefinitionRef` binding and Job
    launch snapshots.
  - Execution record boundary for lightweight Job Entity records, full
    timeline, Task Execution Tree, task-local calltree, large result body, and
    raw event history.
  - Task/transaction semantics inside managed Jobs, including strict default
    Event same-transaction requirements, explicit relaxation policies,
    same-Job async continuation Tasks for `JobSyncWithAsyncCont`, and
    recovery-required diagnostics for incomplete cleanup.
  - User Job notification provider SPI plus Event-based forwarding so JobEngine
    emits lifecycle/recovery events while notification creation remains a
    provider concern.
  - `textus-user-notification` and `textus-blog` driver integration for
    provider-backed notifications, notification badges, composed notification
    pages, and application/system admin separation.
  - Query-only CompositeQuery boundary for page-view context aggregation across
    Web tier, App tier, and Domain tier responsibilities.
- Deferred scope remains under 9.14 Job Management Follow-ups, 9.4 Metrics and
  Observability, 9.15 Saga Management, 9.13 Distributed Component Runtime,
  9.2 Event Mechanism Follow-ups, and 9.1 Web Next Stage Follow-ups.

### 8.13 Error Model / Consequence-Conclusion Realignment
Completed in Phase 23.

- Closed dashboard: `docs/phase/phase-23.md`
- Closed checklist: `docs/phase/phase-23-checklist.md`
- Completed scope:
  - Normative Error Model policy entry point in
    `docs/design/error-model-policy.md`, with legacy Phase 2.x draft notes
    moved under `docs/notes/legacy/2026/05/`.
  - Formal Error Model vocabulary in `org.goldenport.observation` and
    `org.goldenport.conclusion`, while `org.goldenport.Conclusion` remains the
    public aggregate type.
  - Canonical taxonomy, cause, interpretation, disposition, status, and detail
    vocabulary ordering and numbering documented in
    `docs/design/error-taxonomy-catalog.md`.
  - Numeric `Long` `DetailCode` generation from structured `Conclusion` data,
    with `Conclusion.Status.detailCode` as the single authoritative detail-code
    value and `Status.detailCodes` / `Status.strategies` removed.
  - Focused `Consequence` helper expansion and representative CNCF Blob,
    Static Form/Web, Job, and Event failure normalization onto structured
    `Consequence.Failure(Conclusion)` values.
  - Web/API/Admin/Observability projection alignment on materialized
    `Conclusion.Status`, taxonomy, cause, disposition, facets, and
    `Conclusion.previous` source-error chains.
- Deferred scope remains under 9.7 Error Model Follow-ups, 9.4 Metrics and
  Observability, and 9.1 Web Next Stage Follow-ups.

### 8.14 Metrics and Observability
Completed in Phase 24.

- Closed dashboard: `docs/phase/phase-24.md`
- Closed checklist: `docs/phase/phase-24-checklist.md`
- Completed scope:
  - Normative diagnostic payload externalization policy for CallTree, Task
    calltree, execution history, Job diagnostics, and admin/debug projections.
  - Reusable `DiagnosticPayloadSummary` /
    `DiagnosticPayloadReference` model for compact diagnostic payload storage
    and projection.
  - Opt-in diagnostic payload external store and runtime configuration boundary
    for local-file and BlobStore-backed payload references.
  - Structured System Admin observability drill-down for diagnostics,
    `Conclusion.previous` source-error chains, payload summaries, and payload
    references.
  - Runtime metrics read model and builtin `metrics` component expansion for
    selected low-cardinality runtime scopes.
  - OpenTelemetry export boundary and opt-in OTLP HTTP projection for traces
    and metrics while keeping CNCF-native observability authoritative.
  - `cncf-samples` sample `13-observability-jaeger` and
    `13.a-observability-stack-lab` as the concrete Jaeger and full-stack
    observability demo drivers.
- Deferred scope remains under 9.4 Metrics and Observability Follow-ups,
  9.1 Web Next Stage Follow-ups, and future release/heavy-test validation
  work.

### 8.15 Knowledge Structure Follow-ups
Completed in Phase 25.

- Closed dashboard: `docs/phase/phase-25.md`
- Closed checklist: `docs/phase/phase-25-checklist.md`
- Completed scope:
  - Knowledge-structure direction beyond the Phase 20 strict Tag tree model,
    including the separation between `TagSpace` and component-owned
    `KnowledgeSpace`.
  - Vocabulary/source inventory for CNCF baseline concepts and `textus-sie`
    RDF DB / Vector DB / MCP-facing surfaces.
  - DAG/polyhierarchy Tag graph model as a future graph extension rather than
    a change to `Tag.parentId`, `TagTree`, `TagAttachment`, or
    `tag_search_entities`.
  - Knowledge node, relationship, evidence, provenance, external identifier,
    and Entity-to-knowledge binding model boundaries.
  - Component-owned `KnowledgeSpace` core model and memory-resident
    `KnowledgeWorkingSet`.
  - CNCF knowledge query/projection/admin surface for status, counts, node
    detail, relationships, frames, facts, evidence, provenance, Entity/Tag
    bindings, and structured debug inspection.
  - Hardened operational knowledge model with typed node categories,
    relationship kinds/semantic types, RDF node/predicate names, delegated
    `KnowledgeNode` sections, `KnowledgeFrame`, `KnowledgeFact`, and canonical
    node projection from relationships and facts.
  - `textus-sie` provider/runtime projection from RDF and vector retrieval
    output into CNCF `KnowledgeFrame` / `KnowledgeWorkingSetSnapshot`, while
    keeping Fuseki, Chroma, embedding, ranking, and import behavior in
    `textus-sie`.
  - CNCF MCP boundary validation through shared typed MCP tool catalog and the
    `textus-sie` MCP facade for query/explain/status.
  - Docker-backed KS-14 live validation with Fuseki, the SIE-compatible Chroma
    adapter, explicit RDF/vector seed import, `cncf dev` launcher startup,
    semantic retrieval status/query/explain, KnowledgeSpace admin counts, and
    SIE MCP facade calls.
- Deferred scope remains under 9.5 Knowledge Structure Follow-ups and future
  `textus-sie` / application-driver validation work.

### 8.16 Knowledge Import and InformationSpace
Completed in Phase 26.

- Closed dashboard: `docs/phase/phase-26.md`
- Closed checklist: `docs/phase/phase-26-checklist.md`
- Completed scope:
  - Component-owned `InformationSpace` as the curated/editable knowledge
    information boundary, kept distinct from runtime `KnowledgeSpace`.
  - Import batch, staging record, editable record, validation issue,
    lifecycle, resolution candidate, identity binding, publication status, and
    conflict model.
  - Paper authoring vertical slice with validation, authority resolution,
    confirmation, RDF/vector publication, and KnowledgeSpace materialization.
  - Provider-neutral Knowledge engine SPI boundaries for authority resolution,
    RDF publication, vector publication, and KnowledgeSpace materialization.
  - `textus-sie` provider implementation for the Phase 26 SPI boundaries while
    keeping Fuseki, Chroma, embedding, and provider behavior outside CNCF core.
  - InformationSpace system admin/debug projection for batches, records,
    validation issues, resolution candidates, confirmed items, publication
    status, and conflicts.
  - Docker-backed KI-10 live smoke with Fuseki, the SIE-compatible Chroma
    adapter, local `cncf dev server`, paper flow publication, semantic
    retrieval query, InformationSpace admin, KnowledgeSpace admin, and `/mcp`
    `sie.status` / `sie.query`.
- Deferred scope remains under 9.5 Knowledge Structure Follow-ups and future
  application/production hardening.

### 8.17 Web UI DSL / Bootstrap Core / Material Design / UX Profile
Completed in Phase 28.

- Closed dashboard: `docs/phase/phase-28.md`
- Closed checklist: `docs/phase/phase-28-checklist.md`
- Design note: `docs/notes/web-ui-dsl-bootstrap-core-ux-profile-design.md`
- Completed scope:
  - Web UI DSL vocabulary and projection contracts.
  - Bootstrap Core DOM and semantic `data-textus-*` selector contracts.
  - UX profile metadata for `bootstrap`, `material`, `compact`, and `admin`.
  - `textus:editable-line-list` repeated-row form-edit widget baseline.
  - TKE InformationSpace / Knowledge Editor driver integration.
  - validation, issue, capability, and empty-state semantic hooks.
  - Web Demo Assist Manifest gated by runtime configuration.
- Deferred scope remains under independent 9.x Web/platform items, including
  Material visual rendering, broader generated-page selector coverage, Web
  Island Architecture Runtime, API Gateway / public REST exposure policy, and
  production visual theme marketplace.

### 8.18 Typed Component API and Multi-Instance SPI
Completed in Phase 29.

- Closed dashboard: `docs/phase/phase-29.md`
- Closed checklist: `docs/phase/phase-29-checklist.md`
- Decided design: `docs/design/typed-component-api-and-multi-instance-spi.md`
- Completed scope:
  - named component instances with isolated config, rules, and metadata;
  - exact and abstract provider selection for single sockets and socket sets;
  - generic `SpiInvoker` and Cozy-generated typed component APIs over the same
    CNCF operation/action path;
  - paired single/set forms for CNCF standard SPI contracts;
  - deterministic failure semantics, safe CallTree metadata, and bounded SPI
    metrics;
  - ArtScene/static `textus-scraper` integration through the generated public
    API without provider implementation imports.
- Deferred scope includes dynamic Playwright selection, provider hot
  replacement, arbitrary application-driven CAR loading, distributed
  transport, and general-purpose dependency injection.

### 8.19 CAR Component API Artifacts
Completed in Phase 30.

- Closed dashboard: `docs/phase/phase-30.md`
- Closed checklist: `docs/phase/phase-30-checklist.md`
- Decided designs:
  - `docs/design/component-dependency-loading.md`
  - `docs/design/typed-component-api-and-multi-instance-spi.md`
- Completed scope:
  - contract-only component API JARs and generated API descriptors under the
    CAR `spi/` boundary;
  - exact consumer compilation through `cozyCarDependencies` without provider
    implementation JARs on the production compile classpath;
  - one assembly API classloader identity shared by consumer and provider
    component classloaders;
  - equivalent development and packaged dependency resolution;
  - component-local Maven dependencies and loader lifetime sufficient for
    delayed implementation loading;
  - ArtScene/textus-scraper verification through the standard launcher with
    canonical typed operation dispatch and isolated datastore state.
- Deferred scope includes distributed component transport, dynamic Playwright
  scraping, arbitrary application-driven CAR loading, and general component
  mediation beyond the settled API artifact contract.

### 8.20 Execution Determinism
Completed in Phase 31.

- Closed dashboard: `docs/phase/phase-31.md`
- Closed checklist: `docs/phase/phase-31-checklist.md`
- Decided designs:
  - `docs/design/execution-determinism.md`
  - `docs/design/execution-context.md`
  - `docs/design/execution-clock.md`
- Completed scope:
  - standard, seeded, and explicit test-only controlled execution profiles;
  - seeded named random streams, separate security entropy, and
    capability-based deterministic ID generation;
  - ActionCall/UoW profile binding, manual Job/Event time controls, and
    deterministic CNCF-owned asynchronous ordering;
  - resolved locale, environment, and diagnostic-redaction boundaries;
  - ambient-access classification, component lint guidance, and two-runtime
    end-to-end replay evidence across Job, Task, retry, Event, and profile
    semantics.
- Deferred scope includes distributed replay, provider-internal concurrency,
  uncontrolled external provider replay, production manual-clock controls,
  and general scheduling semantics.

### 8.21 Rule Engine and Inference Runtime
Completed in Phase 32.

- Closed dashboard: `docs/phase/phase-32.md`
- Closed checklist: `docs/phase/phase-32-checklist.md`
- Decided designs:
  - `docs/design/rule-engine-inference-runtime.md`
  - `docs/spec/rule-engine-inference-runtime.md`
- Completed scope:
  - engine-neutral RuleSet/Fact/WorkingMemory/agenda/explanation models;
  - deterministic exact-decimal calculation, constraint, forward derivation,
    and decision-table evaluation through RuleProgram and RuleEngine SPI;
  - explicit production-plan admission through ActionCall, Event, Job/Task,
    and recommendation boundaries;
  - restricted RuleSet descriptor metadata, read-only projections,
    consumer-side SPI tracing, rule firing diagnostics, and runtime metrics;
  - tax and product-price driver evidence through the provider-neutral socket.
- Deferred scope includes concrete JESS/RETE/Drools providers, executable
  descriptor languages, business-process/BPMN/human-task orchestration,
  rule-authoring UI, and untrusted-code sandboxing.

### 8.22 Bounded Resource Tree Query
Completed in Phase 43.

- Closed dashboard: `docs/phase/phase-43.md`
- Closed checklist: `docs/phase/phase-43-checklist.md`
- Decided designs:
  - `docs/design/component-runtime-boundary-capabilities.md`
  - `docs/spec/component-runtime-boundary-capabilities.md`
- Completed scope:
  - separate, generic exact-leaf-name query capability alongside strict
    complete ResourceTree snapshots;
  - deterministic sparse logical-path results with finite depth, directory,
    match, entry-byte, and aggregate-byte limits;
  - in-memory and local providers with complete-or-fail traversal and safe
    symbolic-link handling;
  - protected internal DSL, CallTree, runtime metrics, and structured failure
    diagnostics without physical-root or payload disclosure;
  - explicit relationship to the core generic `Tree[A]` structural IR;
  - CBD Support migration and live 48,176-directory workspace acceptance with
    18 independent development descriptor observations.
- Deferred scope includes glob/regex/content selectors, mutation, watch,
  unrestricted filesystem search, and host-path APIs.

### 8.23 Managed Service Container Runtime
Completed in Phase 44.

- Closed dashboard: `docs/phase/phase-44.md`
- Closed checklist: `docs/phase/phase-44-checklist.md`
- Decided designs:
  - `docs/design/managed-service-container-runtime.md`
  - `docs/spec/managed-service-container-runtime.md`
- Completed scope:
  - provider-neutral external and runtime-owned lifecycle definitions,
    owner-scoped registry, readiness, reuse, cleanup, and structured failures;
  - constrained production Docker gateway with framework ownership labels,
    random loopback ports, admitted named-volume targets, and no shell or host
    mount surface;
  - payload-safe CallTree, runtime metrics, Subsystem shutdown ownership, and
    opt-in lazy Docker runtime configuration;
  - Textus AI managed Ollama and Textus SIE managed Fuseki/vector consumers
    with explicit external endpoint precedence; and
  - daemon-free fake/scripted executable specifications plus live Docker
    create/readiness/reuse/remove evidence.
- Deferred scope includes Docker Compose interpretation, arbitrary Docker
  arguments or host mounts, orchestration/scheduling, and provider-specific
  model or dataset initialization inside the generic lifecycle runtime.

### 8.24 MCP Client and AI Tool Boundary
Completed in Phase 45.

- Closed dashboard: `docs/phase/phase-45.md`
- Closed checklist: `docs/phase/phase-45-checklist.md`
- Decided designs:
  - `docs/design/mcp-client-boundary.md`
  - `docs/spec/mcp-client-boundary.md`
- Completed scope:
  - provider-neutral typed server-set, catalog, schema, call, result, limit,
    diagnostic, Port, registry, and transport ExtensionPoint contracts;
  - admitted Streamable HTTP initialize, tool discovery, and tool invocation
    with endpoint, credential-reference, allowlist, timeout, byte, call, and
    concurrency policy;
  - payload-safe CallTree/metrics, deterministic lifecycle cleanup, and
    daemon-free fake transport evidence;
  - bounded Codex MCP definition import under CNCF-owned policy overlays;
  - six conservative builtin tools implemented as normal ActionCall/UoW
    Operations and projected through the existing MCP server boundary; and
  - actual Textus AI consumer installation with admitted-catalog and separate
    internal Operation/remote tool identity evidence.
- Deferred scope remains Textus AI Phase 6 provider catalog/function
  adaptation and continuation, optional live remote MCP heavy validation,
  unsupported transports, and dynamic or dangerous optional tool Components.

### 8.25 Internal Operation Tool Source and MCP Server Interoperability
Completed in Phase 46.

- Closed dashboard: `docs/phase/phase-46.md`
- Closed checklist: `docs/phase/phase-46-checklist.md`
- Decided designs:
  - `docs/design/internal-operation-tool-boundary.md`
  - `docs/spec/internal-operation-tool-boundary.md`
  - `docs/design/mcp-client-boundary.md`
  - `docs/spec/mcp-client-boundary.md`
- Completed scope:
  - policy-admitted, typed internal Operation tool catalogs and in-process
    invocation through normal Subsystem, ActionCall, and UnitOfWork semantics;
  - separate internal `component.service.operation` and remote `server/tool`
    identities with no local MCP loopback;
  - shared MCP protocol negotiation and notification-aware Streamable HTTP
    lifecycle, including `202 Accepted` initialized notifications;
  - actual CNCF server/client interoperability and bounded, payload-safe
    negative Web-tool evidence;
  - Textus AI composition of admitted internal and remote tool sources; and
  - Sanpomap assembled acceptance with one in-process Operation call, one
    external MCP call, and exact builtin Web policy evidence.
- Deferred scope includes stateful MCP sessions, server-initiated features,
  unsupported transports, dangerous dynamic tools, and live remote-provider
  heavy validation.

### 8.26 Component Initialization Parameter Resolution
Completed in Phase 47.

- Closed dashboard: `docs/phase/phase-47.md`
- Closed checklist: `docs/phase/phase-47-checklist.md`
- Decided designs:
  - `docs/design/configuration-model.md`
  - `docs/design/component-runtime-boundary-capabilities.md`
  - `docs/design/typed-component-api-and-multi-instance-spi.md`
- Completed scope:
  - typed component initialization declarations and immutable resolved
    snapshots delivered before component-specific initialization;
  - deterministic packaged, assembly, named-instance, runtime, and explicit
    test source precedence bound to component and component-instance identity;
  - structured failure, safe provenance, confidential and opaque
    secret-reference handling, and payload-safe bootstrap diagnostics;
  - ordinary, componentlet, special-component, repository, CAR, and SAR
    bootstrap integration without raw configuration-map exposure; and
  - Textus AI downstream acceptance through actual profile/provider behavior,
    including runtime defaults, named-instance override, malformed override
    rejection, and instance isolation.
- Deferred scope includes organization-wide configuration management, dynamic
  mutation, per-request initialization overrides, secret-value access, broad
  component migration, and parameter-policy editing UI.

### 8.27 Operation Evaluation and Corpus/Experiment Capture
Completed in Phase 48.

- Closed dashboard: `docs/phase/phase-48.md`
- Closed checklist: `docs/phase/phase-48-checklist.md`
- Decided designs:
  - `docs/design/operation-evaluation-capture.md`
  - `docs/spec/operation-evaluation-capture.md`
- Completed scope:
  - provider-neutral automatic operation start/terminal capture at the
    authorized canonical execution chokepoint;
  - immutable Corpus/Experiment admission and correlation across direct,
    nested, Job, retry, Event, Rule, Workflow, JCL, Service, and query-only
    execution;
  - separate standard Corpus and Experiment sink SPI contracts with optional
    no-provider behavior, finite delivery limits, recursion protection, and
    payload-safe diagnostics;
  - bounded supplemental candidate, observation, label, and measurement
    internal DSL operations staged through ActionCall/UnitOfWork;
  - full CNCF executable evidence plus offline Textus Corpus and Experiment
    adapters and cross-repository handoff acceptance without downstream
    implementation dependencies in CNCF.
- Deferred scope remains production traffic allocation, automatic candidate
  promotion, downstream persistence/retention, experiment acceptance/reporting
  and operator UI, and production provider activation.

### 8.28 Entity Conflict and Conditional Transition
Completed in Phase 49.

- Closed dashboard: `docs/phase/phase-49.md`
- Closed checklist: `docs/phase/phase-49-checklist.md`
- Decided designs:
  - `docs/design/entity-conflict-and-conditional-transition.md`
  - `docs/spec/entity-conflict-and-conditional-transition.md`
- Completed scope:
  - framework-owned store-backed concurrency metadata and explicit
    expected-token mutation for ordinary Entity/Aggregate updates;
  - deterministic structured stale-conflict failure without resident
    Working Set bypass;
  - one protected typed conditional-transition DSL through ActionCall,
    UnitOfWork, EntityStore, and a provider-neutral atomic datastore
    capability;
  - typed `Transitioned` and `NotMatched(existing)` outcomes with
    authorization-safe reconciliation, View invalidation, audit, CallTree,
    metrics, and structured diagnostics;
  - equivalent bounded concurrency and rollback behavior across deterministic
    in-memory, SQLite, and the selected live MySQL profile; and
  - CBD Support downstream acceptance for immutable predecessor retention,
    exactly-one successor ownership, authoritative loser joining, and
    exactly-once successor work admission.
- Deferred force/repair commands, merge workflows, overwrite policy, and
  conflict-resolution UI remain future item
  `9.40 Entity Conflict Resolution and Repair`.

### 8.29 SimpleEntity Revision and OCC Simplification
Completed in Phase 50.

- Closed dashboard: `docs/phase/phase-50.md`
- Closed checklist: `docs/phase/phase-50-checklist.md`
- Decided designs:
  - `docs/design/simpleentity-storage-shape-policy.md`
  - `docs/design/entity-conflict-and-conditional-transition.md`
  - `docs/spec/entity-conflict-and-conditional-transition.md`
- Completed scope:
  - one framework-managed `SimpleEntity.revision` with canonical initialization
    and atomic advancement;
  - explicit detached revision support for admitted non-`SimpleEntity` models
    using the same revision kernel;
  - declarative optimistic concurrency and write policies with authoritative
    `AlwaysWrite` and `WriteIfChanged` behavior;
  - revision-aware EntityStore, UnitOfWork, internal DSL, Conditional
    Transition, Form, REST, View, Aggregate, and administration surfaces;
  - provider-native direct ordinary mutation and compare-and-set fast paths
    with explicit guarded fallbacks, coherent cache reconciliation, and stable
    statement-budget evidence;
  - equivalent in-memory, SQLite, and live MySQL provider behavior; and
  - removal of the provisional token/snapshot compatibility API.
- Deferred force, merge, repair, overwrite policy, and conflict-resolution UX
  remain future item `9.40 Entity Conflict Resolution and Repair`.

### 8.30 CNCF-Cozy CML Generation Version Alignment
Completed in Phase 51.

- Closed dashboard: `docs/phase/phase-51.md`
- Closed checklist: `docs/phase/phase-51-checklist.md`
- Closure evidence:
  `docs/notes/phase-51-cv08-downstream-validation-and-closure.md`
- Completed scope:
  - explicit CNCF target, Cozy generator, build-source, compatibility, and
    provenance contracts;
  - exact CAR compile/runtime/package/publication admission and deterministic
    generation evidence;
  - exact Entity collection identity and persisted scalar restoration across
    generated and runtime paths;
  - representative ArtScene CAR generation, runtime, and downstream
    acceptance; and
  - clean review gates plus full validated release commits across the six
    repository dependency chain.

## 9. Development Item Status

This final section lists planned active and future development areas only.
Completed work areas are recorded in section 8. When a development item closes,
remove its completion record from this section and add or update the
corresponding completed-history entry.

Phase 51, `CNCF-Cozy CML Generation Version Alignment`, is closed after
Phase 50 closure. It makes the CNCF target and Cozy generator used by CML
generation an explicit, reproducible build contract before later
generated-model work. Explicit project, owning-build bridge, and CLI version
sources must agree; project > bridge > CLI selects provenance, and the
published default is used only when no explicit source exists. Contradictions
are typed CV-02 diagnostics rather than precedence overrides.

Within Phase 51, CV-01 (version-source inventory and failing-first acceptance)
and CV-02 (compatibility and ownership contract) are CLOSED after clean
independent read-only RE_REVIEW gates. Cozy owns typed exact-pair admission,
validated machine-readable evidence, and deterministic diagnostics, while CNCF
compile targets and CAR runtime ranges remain independent. CV-03 is closed:
CNCF resolves one pinned Cozy generator, its effective
`version.value`, and its generated runtime descriptor before invoking Cozy,
and cold/repeated generation is byte-stable; its independent RE_REVIEW gate
passed cleanly. CV-04 is closed after a clean independent RE_REVIEW: Cozy CLI
and bridge preflight validate
the descriptor root schema, runtime identity, exact target, predefined Result
schema, and owning-build SHA-256 before source emission, and reject
contradictory project, bridge, or request descriptor-contract values instead of
applying override precedence. Ambient global Cozy defaults are excluded from
generation source resolution. CV-05A now implements Cozy's deterministic
`cozy.generation-provenance.v1` producer/validator with target, generator,
backend, source, output, and evidence digests plus tamper rejection. Generation
consumes one captured CML byte snapshot, and a validated provenance replacement
is published atomically only after stale evidence is cleared. CV-05B now pins
development Cozy `0.3.1-SNAPSHOT`, captures the project-relative source and
pre-launch digest as CNCF build inputs, invokes Cozy's authoritative provenance
validator before accepting output, and compares generated Scala plus provenance
bytes across cold/repeated generation. The independent CV-05 REVIEW correction
and clean RE_REVIEW/PASS gate are complete, so CV-05 is closed. Phase 51
remained in progress at that point. CV-06A now makes unmerged CAR `project.yaml` the package-gate
authority for the exact Cozy generator, unique CNCF compile coordinate, and
runtime range; packaging additionally proves that the resolved CNCF JAR
descriptor equals that compile target and rejects project/default replacement
or range contradictions with typed diagnostics. Its focused implementation
review found and REVIEW_FIX closed six issues: JAR runtime/module identity,
packaging-kind classification, merged-default re-resolution, negative archive
gate coverage, specification placement/responsibility, and premature checklist
closure. Serialized review-fix validation passed 50 tests across the split
compatibility, archive, packager, and scaffold suites. The following RE_REVIEW
found two residual contract issues: legacy inference of an absent root
descriptor version and artificial phase-only packages in the accumulated
specifications. The second REVIEW_FIX requires the root descriptor version,
adds evaluator/archive rejection evidence, relocates all affected specs to
production responsibility packages, and passes focused compilation and tests
in Cozy, CNCF, and simple-modeler. The subsequent accumulated-change review
also required large-surface grouping for the ten-scenario Cozy CV-05
provenance spec and corrected the CV-01 ledger from five specs to six spec
files across five repositories; focused validation and `Test/compile` passed
after both fixes. The next fresh review required Cozy's canonical
CAR ownership/scaffold documents to state the implemented package-gate contract
and required current `@version` markers across every modified header-bearing
Cozy Scala file. Those fixes now pass all 51 focused CV-06A tests and
`Test/compile`, and clean independent CV-06A re-review closed that slice.
CV-06B now shares the project-only compatibility decision across package,
integrated lint/Review, and publication. Its independent review found an
unattributed ArtScene generator, missing active PBT and misplaced Given
boundaries in two accumulated Cozy specs, and premature compliance-ledger
claims. REVIEW_FIX pins ArtScene to the project-owned Cozy
`0.3.1-SNAPSHOT` through sbt-cozy's versioned Coursier delegate, adds two
50-case production-path properties, repairs all identified Given boundaries,
and corrects the phase ledger. Focused Cozy and ArtScene validation plus
normal CAR lint pass. A fresh clean CV-06B re-review accepted the accumulated
code, executable specifications, whole-file compliance ledger, and CAR lint,
closing CV-06B. CV-06C1 now revalidates generated source/artifact/digest
evidence and accepted CNCF/Cozy coordinates before preserving
`generation-provenance.json` in the CAR. Its scaffold-to-package positive
round trip and contradictory-target rejection pass with the existing
provenance and scaffold suites. Independent review found that normal sbt-cozy
generation did not install final-output evidence, generic CAR sources could
inject the reserved entry, and immutable package snapshots leaked temporary
files. REVIEW_FIX now delegates final project rebinding back to Cozy, requires
the installed side output for incremental reuse, rejects singular-v1
multi-source ambiguity and source-managed injection, and cleans snapshots on
all exits. Serialized focused validation passes 17 Cozy and 17 sbt-cozy tests
plus `Test/compile` in both repositories. The next re-review found that the
sbt-cozy lifecycle proof still used a fake delegate, exact selected-path
validation and canonical Cozy lifecycle documentation were incomplete, the
large sbt-cozy behavior surface lacked grouping, and its headers/compliance
inventory were stale. The second REVIEW_FIX validates the selected delegated
manifest itself, documents the complete rebind/package lifecycle and
singular-v1 constraints, groups the specification, and normalizes headers.
An actual current-Cozy cross-repository integration now generates, validates,
rebinds, packages, byte-compares CAR provenance, and proves delegate cleanup
through production sbt-cozy. Serialized validation passes 18 Cozy and 18
sbt-cozy tests with the relevant package/compile gates; all 35 modified Scala
files pass whole-file naming, raw-assert, and header scans. A subsequent
re-review found that the production rebind action was missing from the
canonical `sbt-bridge v1` contract and fixtures. REVIEW_FIX registers the
action, adds its exact three-path request fixture and real-parser assertions,
and updates older publication fixtures to the current CV-06 project contract;
the focused bridge suite and `Test/compile` pass with all 13 tests. The next
fresh re-review found that the canonical README omitted the already-supported
`publish-video` action. REVIEW_FIX restores the action in the documentation
and adds an executable contract-to-README parity guard; the improved
serialized SBT launch path passes the focused bridge suite and `Test/compile`
with all 13 tests and no persistent generated side effects. The following
re-review found incomplete whole-file naming evidence in modified Cozy and
sbt-cozy sources. REVIEW_FIX normalizes private parameters, ordinary locals,
local constants, method-local helpers, and truly private model fields while
preserving public/package APIs and machine-facing labels. Serialized validation
passes 17 Cozy lint tests and 35 affected sbt-cozy tests plus `Test/compile` in
both repositories, with no persistent generated side effects. CV-06C2 retains
CNCF runtime-range/ABI/archive-integrity activation and packaged-CAR
runtime-round-trip closure. Its final documentation correction and clean
independent re-review are accepted, closing CV-06. CV-07 planning now fixes the
development/release boundary: explicit proven mutable pairs are development
opt-ins, published defaults must be proven immutable pairs, executing Cozy
identity must equal the selected coordinate, and release output requires
immutable pair evidence plus generated provenance. CV-07 IMPLEMENT now carries
that decision through Cozy CLI/bridge/package admission, sbt-cozy
project-owned delegate and cache state, and the CNCF production generation
command. Focused Cozy, sbt-cozy, and CNCF specifications pass; normal ArtScene
CAR lint accepts its explicit development pair. The independent REVIEW found
publication-lifecycle bypasses, missing exact CAR/SAR generation authorities,
source-project coupling in the representative ArtScene test, absent package
matrix/recovery coverage, and local naming debt. REVIEW_FIX closes those
findings: Cozy derives actual CAR lifecycle from project metadata and requires
publication-version agreement; sbt-cozy requires the project-owned Cozy/CNCF
pair and reports exact generator recovery; ArtScene consumes the released
Textus Scraper CAR without loading its source project; and the focused
package/delegate matrix passes. CV-07, CV-08, and Phase 51 subsequently passed
their independent review, downstream, full-suite, evidence, and release-commit
gates and are closed.

- Closed dashboard: `docs/phase/phase-51.md`
- Closed checklist: `docs/phase/phase-51-checklist.md`

Items explicitly assigned to a Phase are planned development items. Other 9.x
items remain future development candidates until explicitly selected. A
planned Phase may consume a candidate's existing boundary without closing or
silently absorbing that candidate; each related item below states the retained
ownership.

### Journal Deferred/Future Work Triage

This ledger classifies deferred or future work recorded in journals without
rewriting those historical records. A row either assigns the work to an
existing planned Phase, records its continuing 9.x owner, creates a bounded
new Phase, or explicitly identifies a non-CNCF owner. A historical deferral
whose receiving Phase is closed is not re-opened by this ledger.

### Candidate Triage Ledger

This is the canonical source-to-owner ledger for journal candidates triaged on
2026-08-19. `ADOPTED` schedules a planned Phase; it does not implement or
start that Phase. `RESOLVED` records an external owner, closed receiving Phase,
or reconciliation-only source rather than claiming a new implementation.

| ID | Source | Development item | Disposition | Target | Status |
| --- | --- | --- | --- | --- | --- |
| DEV-001 | `docs/journal/2026/04/view-projection-design-note.md` | Custom, inherited, dynamic, and GraphQL-style projections. | STRATEGY_ITEM | [9.16](#916-persistent-materialized-view-store) | CANDIDATE |
| DEV-002 | `docs/journal/2026/05/phase-27-ke-09-publish-materialize-feedback.md` | SIE-backed RDF/vector provider replacement and richer external-source behavior. | STRATEGY_ITEM | [9.5](#95-knowledge-structure-follow-ups), external owner `textus-knowledge-editor` | RESOLVED |
| DEV-003 | `docs/journal/2026/07/2026-07-24-simpleentity-revision-occ-consideration.md` | Authorized force/merge/repair operations and conflict Web/API. | NEW_PHASE | [Phase 71](../phase/phase-71.md) | ADOPTED |
| DEV-004 | `docs/journal/2026/07/2026-07-30-phase-52-direct-admin-canonical-id-boundary-consideration.md` | Admin entity-ID resolution with declared exact EntityCollection equality. | MERGED_EXISTING_PHASE | [Phase 60.4](../phase/phase-60.4.md) | ADOPTED |
| DEV-005 | `docs/journal/2026/07/2026-07-30-phase-53-component-style-execution-context-configuration-consolidation.md` | Typed configuration binding, provenance, codecs, and fixed-user intake deferred from Phase 53. | STRATEGY_ITEM | [9.51](#951-typed-configuration-binding-and-provenance-resolution), Phase 55 closure evidence | RESOLVED |
| DEV-006 | `docs/journal/2026/07/2026-07-31-phase-53-cs02c-catalog-handoff-and-selection-admission.md` | Parent/Subcomponent descriptor description and development/packaged parity. | MERGED_EXISTING_PHASE | [Phase 58 series](../phase/phase-58.9.md) | ADOPTED |
| DEV-007 | `docs/journal/2026/07/2026-07-31-phase-53-cs02c-catalog-handoff-and-selection-admission.md` | Generic capability-definition validation and external Metadata Factory contribution. | STRATEGY_ITEM | [9.50](#950-cml-componentstyle-executioncontext-and-capability-resolution) | CANDIDATE |
| DEV-008 | `docs/journal/2026/08/2026-08-12-statemachine-workflow-dbc-phase-sequencing.md` | Reconciliation of Phase 63--65 with retained strategy candidates. | STRATEGY_ITEM | Existing [9.2](#92-event-mechanism-follow-ups), [9.4](#94-metrics-and-observability), [9.7](#97-error-model), [9.9](#99-servicecall-fallback), [9.10](#910-compensation-recovery-events), [9.11](#911-working-set-and-view-management), [9.13](#913-distributed-component-runtime), [9.14](#914-job-management-follow-ups), [9.15](#915-saga-management), [9.43](#943-transport-idempotency-and-replay), and [9.53](#953-componentfactory-purity-and-capability-implementation-evidence) records | RESOLVED |
| DEV-009 | `docs/journal/2026/08/2026-08-19-conclusion-diagnostics-availability-kind-development-task.md` | Explicit availability-kind diagnostic keys for not-running, connection-refused, and unreachable conclusions. | STRATEGY_ITEM | [9.4](#94-metrics-and-observability) | CANDIDATE |
| DEV-010 | User direction on 2026-09-16, refined on 2026-09-20 | Admit Cozy-generated CML `WORKFLOW` as a projection over the reusable StateMachine API/SPI runtime, with ComponentFactory provider construction, independent WorkflowInstance persistence, durable Continuation, and the minimum typed Workflow protocol/Skill-Codex JSON encoding for `sm-workflow`, without inventing a second CNCF Workflow language. | NEW_PHASE | [Phase 77](../phase/phase-77.md) -> [Phase 77.1](../phase/phase-77.1.md) -> [Phase 77.2](../phase/phase-77.2.md), after Cozy Phases 62.1-62.3 and CNCF Phases 64/64.2 | ADOPTED |
| DEV-011 | User priority direction on 2026-09-24 | Defer the single durable transaction domain for EventStore, DataStore, WorkflowInstance, Continuation, and UnitOfWork until after a stable first `sm-workflow` vertical slice; use an explicitly loose post-commit baseline in the Phase 77 sequence. | NEW_PHASE | [Phase 94](../phase/phase-94.md), independent of Phases 89–93 and outside the first `sm-workflow` critical path | ADOPTED |

| Journal source | Recorded work | Current disposition |
| --- | --- | --- |
| `2026/01/phase-3.1-fact-reconstruction.md` | Docker/external execution, Antora integration, CML-to-Component generation, AI Agent Hub, and performance work excluded from the early Fat JAR baseline. | Retained as the broader Phase 3 execution-model programme. No new Phase is selected because the journal does not freeze a consumer, runtime boundary, or acceptance driver; it must not be smuggled into CAR packaging, MCP migration, or Phase 71. |
| `2026/01/phase-3.1-fatjar-component.md` | Retry semantics, failure aggregation, cross-operation compensation, and distributed failure handling. | The [Phase 69 sequence](../phase/phase-69.md) may consume only Job-local retry and non-distributed failure aggregation. Retained result history and recovery remain independent Phase 69.1 / 9.14 commitments. Generic event/reception and outcome lanes remain [9.2](#92-event-mechanism-follow-ups); compensation remains [9.10](#910-compensation-recovery-events); distributed failure ownership remains [9.13](#913-distributed-component-runtime) and [9.15](#915-saga-management). |
| `2026/04/view-projection-design-note.md` | Custom, inherited, dynamic, and GraphQL-style view projections. | Retained by [9.16](#916-persistent-materialized-view-store); no Phase is selected because the journal supplies no consumer or persistence/rebuild contract. |
| `2026/05/knowledge-space-operational-semantic-structure-note.md` and Phase 27 knowledge journals | Incremental/streaming KnowledgeSpace updates, provider lifecycle, graph/projection expansion, and live external authority lookup. | Retained by [9.5](#95-knowledge-structure-follow-ups). Provider-specific live lookup remains application-owned by `textus-knowledge-editor`; it does not create a CNCF provider dependency or a new CNCF Phase. |
| `2026/07/2026-07-31-phase-53-cs02c-catalog-handoff-and-selection-admission.md` | Descriptor snapshot, declared style/capability metadata, and development/packaged parity. | Merged into the [Phase 58 series](../phase/phase-58.9.md) only for parent/Subcomponent CAR description, packaging, and resolution parity. Generic capability-definition validation and Metadata Factory contribution remain [9.50](#950-cml-componentstyle-executioncontext-and-capability-resolution). |
| `2026/07/2026-07-30-cml-application-mode-capability-consideration.md` | Metadata Factory contribution of additional ComponentStyles. | Retained by the explicit future item under [9.50](#950-cml-componentstyle-executioncontext-and-capability-resolution); no Phase is selected until a non-CNCF provider supplies concrete acceptance evidence. |
| `2026/07/2026-07-24-simpleentity-revision-occ-consideration.md` and `2026/07/2026-07-24-phase-49-entity-conflict-conditional-transition-consideration.md` | Force overwrite, merge, repair, and conflict-resolution Web/API work. | Assigned to new [Phase 71](../phase/phase-71.md), which remains held until a first operator-facing conflict driver is admitted. [9.40](#940-entity-conflict-resolution-and-repair) remains the long-lived ownership record. |
| `2026/05/sd-01-smartdox-core-parser-note.md` | SmartDox multilingual rendering. | SmartDox-owned; recorded here as an external dependency only. It is not a CNCF Phase or a CNCF runtime workaround. |
| `2026/08/2026-08-06-current-work-closeout-before-phase-56.md` and Phase 53 ConfigurationBinding deferrals | Namespace-qualified Component identity and typed configuration binding. | Historical only: received by closed Phases 56 and 55 respectively. No active work is created. |

### 9.1 Web Next Stage Follow-ups
Web/platform follow-up index.

Phase 21 deferred Web items are now tracked as independent development items
instead of a broad umbrella backlog. New Web work should select one of the
independent 9.x items below rather than adding broad bullets back into 9.1.

- `9.20 CNCF-hosted SPA Mode`
- `9.21 Web Island Architecture Runtime`
- `9.22 API Gateway and Public REST Exposure Policy`
- `9.23 Component-owned Admin Surface Discovery`
- `9.24 Application Notification UX`
- `9.25 Structured Web/API Error Presentation`
- `9.26 Web UI Multi-locale Message Control`
- `9.46 Web Session CSRF Unification`
- `9.46.1 ArtScene-driven Progressive Static Web Client Integration`

### 9.2 Event Mechanism Follow-ups
Future event/runtime development item.

- Add async same-job same-transaction reception.
- Add sync-with-async-fallback reception policy.
- Add ABAC-aware reception policy selection.
- Add richer event classification beyond name/kind/selectors.
- Add source component/componentlet specific policy overrides.
- Finalize saga-id propagation contract.
- Add transaction outcome event lanes:
  - transaction-success domain events for committed domain changes, projections,
    read-side updates, and downstream actions;
  - transaction-failure / rollback events for operational failure and rollback
    facts that must not be projected as committed domain changes;
  - compensation / recovery-required events for cleanup and human recovery
    signals.
- Align transaction outcome events with EventStore/EventBus lanes, ActionCall /
  UoW transaction boundaries, Job lifecycle records, and existing
  non-transactional / error event concepts.
- Align richer Event reception policy and async/sync same-job continuation
  semantics with future executable JCL `events` / `onEvent` orchestration.

Alignment with Phases 63-65:

- Phase 63.2 owns the StateMachine-specific post-commit
  `CommittedTransition` envelope and the rule that rollback emits no successful
  transition.
- Phase 64 consumes that envelope for Workflow with bounded idempotent delivery.
- This candidate retains generic transaction outcome lanes, reception policy,
  same-job continuation, source overrides, and future JCL event semantics.
- A durable transition/contract failure diagnostic is observability evidence;
  it is not automatically a transaction-failure domain event.

### 9.3 Security
Future security development item.

- Provider replacement and multiple-provider precedence beyond the first
  provider baseline.
- Real email/SMS message-delivery providers after the stub-backed path.
- External identity/federation.
- Audit logging expansion beyond current lifecycle and operation records.
- First-class arbitrary ACL lists.
- General subject grant administration UI.
- Full role-definition lifecycle and role-to-capability registry.
- Organization-grade policy management beyond the Blob-required surfaces.

### 9.4 Metrics and Observability
Future Metrics and Observability follow-ups.

Phase 24 completed the baseline observability storage, projection, metrics, and
telemetry boundary. Completed scope is recorded in section 8.14. Remaining work
is future hardening and operationalization.

- Production hardening for diagnostic payload retention, cleanup,
  authorization, and operational lifecycle policy.
- BlobStore-backed diagnostic payload production examples, including
  S3/S3-compatible deployment through an external component provider.
- Dashboard drill-down polish for `Conclusion.previous` chains, payload
  reference navigation, structured diagnostic grouping, and operator workflow.
- Durable metrics storage beyond the in-process
  `RuntimeMetricsSnapshot` read model.
- OpenTelemetry logs export hardening and OTLP gRPC support if needed.
- Richer Grafana dashboards and sample 13 / 13a article-ready documentation,
  including where to inspect CNCF Web UI, Jaeger, Prometheus, and Grafana.
- Broader observability validation in the heavy-test/release validation path.
- `DEV-009` defines the exact diagnostic-key contract for availability cause
  kinds. It remains a bounded task candidate until a consumer selects it; it
  must not be folded into compiler-warning Hygiene or silently mapped to
  `unknown`.

Alignment with Phases 63-65:

- Phases 63-65 own only the minimum correlated transition, Workflow, and DbC
  outcomes required for their executable acceptance, including lookup after a
  domain UnitOfWork rollback.
- This candidate retains platform-wide retention, cleanup, authorization,
  payload-store, exporter, dashboard, durable-metrics, and operations policy.

### 9.5 Knowledge Structure Follow-ups
Future knowledge/information development item.

Phase 25 completed the baseline CNCF `KnowledgeSpace` model, query/projection
surface, `textus-sie` provider projection, MCP facade validation, and
Docker-backed live smoke. Completed scope is recorded in section 8.15.
Phase 26 completed the upstream curated information lifecycle: domain authoring
input, `InformationSpace` staging/edit/resolve/confirm/publish, RDF/vector
publication through `textus-sie`, and `KnowledgeSpace` materialization.
Completed Phase 26 scope is recorded in section 8.16.
Phase 27 used `textus-knowledge-editor` as the development driver to add the
application-grade knowledge editing surface on top of the Phase 26
InformationSpace foundation.

Phase 26 documents:

- `docs/phase/phase-26.md`
- `docs/phase/phase-26-checklist.md`

Phase 27 documents:

- `docs/phase/phase-27.md`
- `docs/phase/phase-27-checklist.md`

Phase 25 notes:

- `docs/notes/knowledge-structure/knowledge-structure-opening.md`
- `docs/notes/knowledge-structure/knowledge-vocabulary-source-inventory.md`
- `docs/notes/knowledge-structure/tag-graph-polyhierarchy-model.md`
- `docs/notes/knowledge-structure/knowledge-node-relationship-evidence-model.md`
- `docs/notes/knowledge-structure/knowledge-query-projection-surfaces.md`
- `docs/notes/knowledge-structure/textus-sie-driver-integration.md`
- `docs/notes/knowledge-structure/phase-25-implementation-rebaseline.md`
- `docs/notes/knowledge-structure/ks-10-knowledge-operational-model-hardening.md`
- `docs/notes/knowledge-structure/ks-11-knowledge-query-projection-refinement.md`
- `docs/notes/knowledge-structure/ks-12-textus-sie-provider-runtime-realization.md`
- `docs/notes/knowledge-structure/ks-13-cncf-mcp-end-to-end-validation.md`
- `docs/notes/knowledge-structure/ks-14-docker-sie-live-validation.md`

Phase 26 completed scope:

- Add component-owned `InformationSpace` as the editing/curation boundary.
- Add import batch, staging record, validation issue, resolution candidate,
  identity binding, publication status, and conflict models.
- Add paper authoring as the first executable domain slice.
- Define provider-neutral Knowledge engine SPI boundaries for authority
  resolution, RDF publication, vector publication, and KnowledgeSpace
  materialization.
- Use `textus-sie` as the driver implementation for Fuseki/Chroma-backed
  provider behavior without adding provider dependencies to CNCF core.
- Add system admin/debug projection for InformationSpace state.
- KI-10 closed Phase 26 with Docker-backed Fuseki / SIE-compatible Chroma
  validation through `docker/ks-14/scripts/run-ki10-smoke.sh`.

Phase 27 completed scope:

- KE-01 through KE-17 are done. KE-13 expanded book structure with explicit
  Textual Work / Edition / Series / Volume knowledge and established the
  `CulturalResource` foundation, including multi-volume editions such as a
  nine-volume Iwanami Genji monogatari publication. The completed direction is
  captured in
  `docs/journal/2026/05/book-knowledge-materialization-genji.md` and
  `docs/journal/2026/05/rdf-centric-knowledge-expansion.md`, with
  `docs/journal/2026/06/book-edition-volume-publication-note.md` defining Book
  as the concrete publication layer and Textual Volume as optional.
- KE-13 completion: TKE Book/Publication UI, Association, Identifier,
  Classification, RDF anchor, linked Information-first Book KnowledgeSpace
  materialization, status vocabulary, documentation cleanup, and browser smoke
  validation are implemented in the driver repository.
- KE-14 added relationship / role / qualifier editing so contributor,
  publisher, citation, part-whole, series, edition, and volume facts are not
  flattened into untyped fields.
- KE-15 added authority resolution merge/split workflow for Person,
  Organization, Textual Work, Edition, Series, Volume, and publication
  candidates. Browser smoke verified review-only duplicate/similar queues,
  non-destructive merge/split/reject/re-resolve decisions, target Information
  review pages, and materialization/graph filtering for non-final candidates.
- KE-15.1 cleaned up CML / Cozy operation form descriptor generation so
  runtime form exposure, access, controls, and redirect metadata can be
  synchronized from operation metadata instead of hand-maintained as a separate
  `form.yaml` source.
- KE-16 added multi-volume / book-set import workflow using Job-backed import
  units. Browser smoke verified structured CSV input, shared Textual Work /
  Edition / Volume creation, Book publication links, import result counts, and
  linked Information-first materialization.
- KE-17 completed the usability smoke and Phase 27 closure. Browser and saved
  data checks covered ISBN import, Book update, association/identifier/
  classification/RDF/relationship/authority edit flows, Textual Work / Edition /
  Volume pages, graph views, book-set import, and Paper/Web Resource seed/edit
  materialization-preview paths.
- Book-first domain knowledge editing through `textus-knowledge-editor`, with
  paper and web knowledge following after the book path is validated.
- ISBN and other publication identifiers as import/seed keys for creating CNCF
  `InformationSpace` data for book KnowledgeNode materialization.
- Multiple external identifiers and RDF anchors for book knowledge linkage,
  including ISBN, DOI, OpenLibrary, Wikidata, DBpedia, VIAF, ISNI, ORCID, and
  library authority ids.
- 1.5hop+ meaning-neighborhood materialization centered on the CNCF book
  `KnowledgeNode`, with semantically essential surrounding nodes,
  relationships, facts, evidence, and provenance grouped as a `KnowledgeFrame`.
- Person and Organization knowledge support is now implemented for
  author/editor/translator/contributor, publisher/imprint, institution, and
  authority-provider roles around book knowledge.
- Person and Organization editor screens are implemented so those Information
  domains have the same app-facing editing workflow as book, paper, and web
  resource domains.
- Textual Work / Edition / Series / Volume knowledge is implemented for
  edition-aware and multi-volume book structure, rather than
  flattening publications such as Iwanami Genji monogatari volumes into
  unrelated title strings.
- `Book` remains the v1 Information domain for concrete textual publications
  such as ISBN books, EPUBs, and Kindle editions. A separate `Textual
  Publication` Information domain is deferred until a non-book publication
  profile such as magazine/periodical issue needs it.
- `Textual Volume` is optional: use it when a logical volume groups multiple
  concrete publications or otherwise has independent meaning; otherwise keep
  volume number/title on the Book publication Information.
- Work-internal structures such as Genji monogatari chapters/parts (`花散里`,
  `須磨`, and similar 帖) are not Textual Volumes. They are future `Textual
  Part` / `Chapter` concepts under `Textual Work`; Edition and Volume nodes can
  later link to the parts they include.
- `CulturalResource` is the shared KnowledgeSpace family for cultural resource
  materialization. Book profile nodes keep concrete categories such as
  `publication`, `volume`, `edition`, and `textual-work` while carrying shared
  cultural-resource attributes.
- Genji-oriented book materialization should treat ISBN/openBD data as the
  physical publication metadata layer only. The broader knowledge neighborhood
  includes textual works, editions, series, volumes, people, organizations,
  subjects, research/cultural references, and RDF anchors.
- RDF-centric expansion is the default architecture for large external
  knowledge: local `KnowledgeSpace` establishes stable semantic anchors and
  explicit RDF links, while external RDF/Linked Data spaces provide ongoing
  graph expansion instead of being copied wholesale into local Information.
- Relationship / Role / Qualifier editing is implemented as the connective layer
  for authorship, editor/translator attribution, publisher/imprint links,
  citations, part-whole structure, series membership, edition realization, and
  volume ordering.
- Authority merge/split workflow is implemented so same-name/different-entity
  and different-name/same-entity candidates can be resolved without collapsing
  Information ids, external RDF URIs, KnowledgeNode ids, application Entity ids,
  or bibliographic identifiers.
- Multi-volume / book-set import is implemented as a Job-backed work-unit
  workflow for importing ISBN lists, CSV/Excel files, or similar sources into
  coordinated Textual Work / Edition / Series / Volume / Person / Organization
  / publication Information.
- Museum collections and other non-book resources are a follow-up
  `CulturalResource` profile direction. Sculpture, paintings, buildings,
  physical objects, holdings, and collection items should use shared cultural
  semantics plus domain-specific materialization profiles such as
  `visual-work`, `built-work`, `physical-object`, `holding`, and
  `collection-item`, not the book-domain Textual Work node type.
- Separation between the reusable common semantic-neighborhood contract and
  the book-oriented extension profile for bibliographic identifiers, roles,
  relations, and authority/source mappings.
- Explicit binding from multiple application/domain Entity instances through
  `InformationSpace` to a single Textus book Knowledge node when identity
  resolution confirms shared meaning.
- DBpedia integration is now available as the first external RDF enrichment
  source for book records, using DBpedia resource URI/RDF node as an external
  anchor while keeping imported data reviewable before confirmation.
- Self-explanatory Web authoring forms with field descriptions, examples,
  validation feedback, resolution guidance, and publication/use explanations.
- Concrete book domain attributes first, then paper and web domain attributes.
- Concrete book-to-`KnowledgeNode` attribute mapping for edited/imported
  knowledge is now recorded as the KE-03 mapping profile.
- Editor-facing projection metadata for InformationSpace fields, validation,
  mapping impact, and 1.5hop+ `KnowledgeFrame` explanation is now available as
  the KE-04 editor projection contract.
- The first Web editor shell and book navigation surface in
  `textus-knowledge-editor` is now available through the KE-05 Static Form
  shell.
- The book resolver path now creates local and DBpedia-backed reviewable
  candidates in `InformationSpace`; OpenLibrary and Wikidata remain supplied
  identifier anchors until later live lookup work.
- The paper editor follow-up now uses the same InformationSpace lifecycle and
  resolver-candidate pattern as BookEditor, with DOI/arXiv/PubMed/Semantic
  Scholar/OpenAlex/Wikidata/DBpedia/source URL identity anchors.
- The web resource editor vertical slice now adds URL seed/import, lightweight
  metadata fetch, reviewable URL/RDF-like link candidates, and local
  InformationSpace-to-KnowledgeSpace materialization.
- Publish and materialize operations now route through the
  `KnowledgeEngineProvider` boundary and return editor-visible validation,
  candidate, publication, KnowledgeFrame, KnowledgeNode, relationship, fact,
  evidence, provenance, and KnowledgeSpace count summaries without exposing raw
  RDF/vector/provider payloads.
- RDF node naming now distinguishes CNCF/Textus internal node names from
  published RDF URIs. The built-in prefixes are `test` for local/test use and
  `sm` for `https://www.simplemodeling.org`; additional project-specific
  prefix/namespace mappings must be configurable so generic editors such as
  `textus-knowledge-editor` can select the active knowledge namespace without
  code changes.
- CNCF Information runtime and TKE editor APIs now use a single `Information`
  entity with lifecycle state instead of public record/item identity split.
  Validation issues, resolver candidates, identity bindings, publication
  statuses, and conflicts are nested Information values.
- TKE now supports Information tagging in the dedicated `information` tag
  space: lists can filter by tag, Information detail shows tag summaries, and
  local KnowledgeSpace materialization carries tag bindings into KnowledgeNode
  bindings.
- CNCF builtin `TagComponent` now owns the application-facing TagSpace screen
  at `/web/tag/tags`; TKE links to that screen with `tagSpace=information`
  instead of implementing a separate Tag master editor.
- KE-17 completed usability smoke for book, paper, and web-resource editing and
  closed Phase 27.

Future follow-ups outside the closed Phase 26 and Phase 27 baselines:

- Production hardening for Fuseki/Chroma deployment, credentials,
  authorization, retention, import governance, and operational lifecycle.
- Larger corpus ingestion and re-indexing policy, including repeatable import
  jobs and data provenance review.
- Provider-level observability, retry, timeout, and degraded-status policy for
  RDF DB, Vector DB, and embedding providers.
- Broader graph traversal/search expansion behavior over `KnowledgeSpace`,
  including projection profiles for application-specific use cases.
- Entity-derived fact projection, especially for DB-stored `SimpleEntity`
  records with rich structural knowledge.
- Tag-to-knowledge projection and optional graph expansion while preserving
  `TagSpace` strict-tree behavior.
- Application-facing RDF prefix/namespace management for knowledge editors:
  maintain a project namespace registry, select the active Knowledge namespace
  prefix, show internal RDF node names and published RDF URIs consistently, and
  keep namespace selection distinct from external RDF anchor candidates.
- Public API/operation surfaces for KnowledgeSpace loading/querying if needed
  beyond system admin/debug and application-internal Scala helpers.
- Additional MCP transport and live-client validation beyond the generic CNCF
  publication boundary and `textus-sie` facade baseline.
- Production-grade external RDF/vector source lifecycle and update consistency
  for long-running KnowledgeSpace WorkingSets.

Parallel development plan:

- `textus-structured-knowledge` is a separate development plan under 9.5.
- Driver: `textus-structured-knowledge`.
- Goal: project DB-stored `SimpleEntity` records into knowledge nodes,
  relationships, evidence, and provenance.
- Map DB entity identity and knowledge node identity explicitly.
- Treat entity relationships and references as knowledge relationships.
- Preserve source/evidence/provenance such as DB rows, entity versions, and
  operation context.
- Keep query/projection surfaces generic in CNCF core; do not trap the design
  inside `textus-structured-knowledge` application-specific code.

### 9.6 AwsComponent
Future component development item.

- Provide AWS-facing integrations outside CNCF core so CNCF itself does not
  depend on AWS SDKs or AWS deployment assumptions.
- Initial scope includes S3/S3-compatible BlobStore provider support for the
  BlobStore SPI introduced in Phase 18.
- AwsComponent may provide:
  - BlobStore provider implementation for S3/S3-compatible object storage;
  - deployment-specific public base URL or signed URL integration;
  - AWS credential/configuration handling owned by the component, not by CNCF
    core;
  - future AWS service adapters when they are useful as CNCF components.
- CNCF core remains responsible for the generic BlobStore SPI, Blob metadata,
  Blob content route fallback, authorization, and projection contracts.
- AwsComponent remains optional. Local and in-memory BlobStores continue to
  serve development and executable-spec use cases.

### 9.7 Error Model Follow-ups
Future error-model hardening item.

- Broader replacement of remaining message-only / `Conclusion.simple` /
  component-local failure paths with structured `Consequence.Failure(Conclusion)`
  values where they are part of reusable framework behavior.
- Stable CNCF compatibility policy for taxonomy, numeric ordering, and
  `DetailCode` after pre-stable iteration ends.
- Generated error catalog/reference documentation from formal taxonomy, cause,
  interpretation, disposition, status, and detail-code rules.
- Application-level `appCode` / `appStatus` conventions and examples.
- CLI exit-code mapping policy from `Conclusion`; exit codes remain separate
  from numeric `DetailCode`.
- Additional source-error trace UX around `Conclusion.previous` beyond the
  initial Phase 24 dashboard drill-down and structured diagnostic grouping.

Alignment with Phases 63-65:

- Phase 63.2 owns the closed StateMachine outcome/facet vocabulary needed by its
  runtime; Phase 65 owns contract violation and evaluator/admission semantics.
- Phase 64 reuses those failures and the existing Job/Workflow vocabulary; it
  does not introduce a parallel generic taxonomy.
- This candidate retains broad message-only cleanup, stable compatibility and
  numeric-ordering policy, generated catalogs, application codes, CLI exit
  mapping, and general trace UX.

### 9.8 Media Attributes Model Cleanup
Future platform development item.

- Revisit `MediaAttributes` after the Phase 19 media/entity work has enough
  application feedback.
- Clarify which metadata belongs on reusable media values versus concrete media
  Entities such as Image, Video, Audio, Attachment, and generic Blob.
- Keep media-specific attributes out of unrelated domain objects; domain
  Entities should point to media through associations or content references
  rather than embedding ad hoc media fields.
- Align media metadata with Textus URN/media reference behavior, BlobStore
  payload metadata, representative image projection, and future thumbnail /
  derived rendition work.

### 9.9 ServiceCall Fallback
Future platform development item.

- Add fallback behavior for `ServiceCall` failures.
- The fallback contract should be explicit about which failures are eligible for
  fallback, whether fallback runs synchronously or as a Job/Event continuation,
  and how fallback results are represented in `Consequence` / `Conclusion` /
  observability output.
- Fallback must be declared by policy. It should not become an implicit retry or
  silent alternate path, and diagnostics should show the original failure,
  selected fallback, and fallback result.
- Align this with the broader error model cleanup and event/job continuation
  policy.

Alignment with Phase 64:

- Workflow retry or next-Operation selection does not implicitly implement a
  `ServiceCall` fallback.
- This candidate remains independent and must use an explicit fallback policy;
  a future Workflow step may invoke that policy only through its normal
  Operation/ServiceCall boundary.

### 9.10 Compensation Recovery Events
Future platform development item.

- Introduce a recovery-required event for cases where compensation itself cannot
  fully clean up partial work.
- Target compensation-of-compensation situations where in-progress Entities,
  associations, media links, side-storage records, or other derived state can
  remain after automated compensation fails or becomes ambiguous.
- The event should carry enough structured context for human recovery: source
  operation/job, affected Entity ids, attempted compensation steps, remaining
  partial artifacts, failure cause, and suggested recovery surface.
- This is a human-in-the-loop recovery signal, not a silent best-effort cleanup.
  It should integrate with admin diagnostics, Job/Event history, and future
  recovery dashboards.

Alignment with Phases 63-64:

- Phase 63.1 keeps external effects outside the local transition UnitOfWork, and
  Phase 64 does not add an implicit compensation engine.
- A compensating business action, when required, is an explicit Operation and
  StateMachine transition. Compensation-of-compensation and human recovery
  signals remain owned by this candidate.

### 9.11 Workflow Active-State Working Set Policy
Future platform development item.

- Add an explicit Working Set policy for `entityKind = workflow` Entities whose
  active state should be resident while completed or inactive records remain
  store-backed.
- Define the state field, active values, inactive/completed values, and
  transition/update-time residency re-evaluation.
- `entityKind = workflow` remains only an active-residency candidate until this
  policy is explicitly configured by an application.
- Completed, cancelled, archived, or otherwise inactive workflow records should
  be evicted from the Working Set when their state changes.

Delivery registration — 2026-11-13:

[Phase 123](../phase/phase-123.md) / [checklist](../phase/phase-123-checklist.md)
now owns this candidate's explicit activity-scoped delivery. In addition to active
business-state selection, include active-user carts and needed user/address data,
shared membership and activity-end re-evaluation. Related records need not each
have their own state machine. Reuse the existing residency, persistence and
authorization foundation; preserve ordinary defaults and bounded memory.
The Phase is PLANNED, all items OPEN and execution has not started. Coordinate
Read-only retention with Phase 124 without adding a Phase 108 completion gate.
See the [planning input](../notes/activity-scoped-working-set-and-readonly-development-scope.md).

Alignment with Phase 64:

- `entityKind = workflow` classifies a stateful business Entity such as
  `SalesOrder`; it is not synonymous with WorkflowEngine `WorkflowInstance`.
- Phase 63.2 supplies the verified business-Entity transition lifecycle, while
  Phase 64 owns separate WorkflowInstance identity, persistence, history,
  concurrency, retry/replay, and Job linkage.
- Phase 64 does not require either object to be memory-resident and does not
  close this Working Set candidate.
- This candidate may consume both verified lifecycles, but each entity shape
  needs an explicit state field, active values, and residency policy; no policy
  is copied from SalesOrder to WorkflowInstance by name.

### 9.13 Distributed Component Runtime
Future distributed-system development item.

- Defer distributed scheduler, distributed cache coherence, and clustered
  Working Set behavior to the distributed-system phase.
- The intended component clustering model is multiple component instances with a
  master/slave structure: the master handles read/write, slaves handle read
  only, and a slave may be promoted when the master fails.
- This item owns master election/promotion, write ownership, slave cache
  refresh, cross-instance View/Working Set coherence, and distributed Job/Event
  ownership.
- Current CNCF runtime hardening should preserve boundaries so a future
  distributed implementation can replace or extend the in-process `JobEngine`,
  Working Set, and View cache behavior.

Alignment with Phase 64:

- Phase 64 fixes process-local semantic identity, idempotency, and replay
  boundaries but does not claim clustered Workflow/Event/Job ownership.
- Distributed delivery, leader ownership, fencing, and cache coherence remain
  with this candidate and Saga Management.

### 9.14 Job Management Follow-ups
The eight-Phase 69 Job Management sequence after the Phase 22 baseline is
closed for its retained CNCF scope. [Phase 69.7](../phase/phase-69.7.md) and its
[checklist](../phase/phase-69.7-checklist.md) closed on 2026-10-07 in local release
`f394034fff40a20cd635f196de7d61a3a9e4f5af`; no child remains active.
The [current closure evidence](../journal/2026/10/2026-10-06-phase-69.7-cncf-job-closure-boundary.md#current-phase-release-and-closure--2026-10-07)
records the actual final-owner full validation, independent review and native
Step/release commits. CBD is excluded/HANDED_OFF_UNVALIDATED under the human
scope amendment, with unfinished work retained by its canonical owner.

Phase 22 closed the baseline Job Management scope. Completed behavior is
recorded in section 8.12 and the closed Phase 22 documents:

- Dashboard: `docs/phase/phase-22.md`
- Checklist: `docs/phase/phase-22-checklist.md`

Phase 69 sequence scope:

The approved 2026-09-09 split assigned each then-unfinished stage exactly once;
all eight Phases are now closed for their retained CNCF scope:

- Phase 69: inventory and durable Job/Task contract (`JM69-01/02`).
- Phase 69.1: durable storage and process recovery (`JM69-03`).
- Phase 69.2: query, pagination, result, and control (`JM69-04`).
- Phase 69.3: executable JCL (`JM69-05`).
- Phase 69.4: lightweight direct JobDefinition lifecycle (`JM69-06`).
- Phase 69.5: CompositeQuery v2 (`JM69-07`).
- Phase 69.6: user and operator Job experience (`JM69-08`).
- Phase 69.7: security, retention, operations, downstream acceptance, and
  Phase 69 release (`JM69-09/10`).

The following inventory preserves the original completion requirements, not
an open backlog. The committed Phase ledgers and 2026-10-07 closure govern
their disposition, including the explicit exclusion of CBD acceptance:

- Implement executable JCL runtime for procedural `flow` and Event-driven
  `events` / `onEvent` sections. Phase 22 stores and documents those sections
  as future language surfaces only.
- JobDefinition governance accept/apply, review, promotion, rollout, rollback,
  audit, and content-history work is deliberately retired from the Phase 69
  sequence. A future need requires newly authorized Phase work rather than an
  implicit successor.
- Persist Job/Task execution records beyond the current lightweight Job Entity
  projection. Full timeline, Task Execution Tree, task-local calltree, raw
  event history, and large result bodies need durable storage, retention, and
  authorization policy before production-scale use.
- Add CompositeQuery v2 features: parallel execution, a cross-subsystem
  protocol surface, richer App-tier page-view query contracts, and more
  explicit diagnostics for Web -> App and App -> Domain query composition.
- Continue refining Job UX around user-visible async work, including confirmed
  completion state, read/unread job indicators, and application-specific
  operator workflows. These should build on the Phase 22 Job/Event/notification
  boundaries rather than adding notification logic back into JobEngine.
- Reconcile Phase 6's durable query/result contract with Phase 22's lightweight
  Job Entity projection and implement full process-restart recovery for
  Persistent Job identity, lifecycle, Task records, results, retained payload
  references, definition snapshots, and required diagnostic history.
- Replace bounded non-paginated enumeration as the completeness path with
  stable authorized cursor pagination for Jobs, Tasks, timelines, and retained
  history while preserving `listJobs(limit)` only as a compatibility facade.
- Complete Job-specific persistence security, integrity, migration, retention,
  deletion, observability, health, and operational maintenance boundaries.
- Close through real new-process acceptance and representative downstream
  evidence, including CBD Support recovery without ComponentFactory-local or
  component-private shadow Job state.

Phase 69 planning references:

- `docs/phase/phase-69.md`
- `docs/phase/phase-69-checklist.md`
- `docs/phase/phase-69.1.md` / `docs/phase/phase-69.1-checklist.md`
- `docs/phase/phase-69.2.md` / `docs/phase/phase-69.2-checklist.md`
- `docs/phase/phase-69.3.md` / `docs/phase/phase-69.3-checklist.md`
- `docs/phase/phase-69.4.md` / `docs/phase/phase-69.4-checklist.md`
- `docs/phase/phase-69.5.md` / `docs/phase/phase-69.5-checklist.md`
- `docs/phase/phase-69.6.md` / `docs/phase/phase-69.6-checklist.md`
- `docs/phase/phase-69.7.md` / `docs/phase/phase-69.7-checklist.md`
- `docs/design/job-management.md`
- `docs/journal/2026/03/job-task-execution-persistence-design.md`

Alignment with Phase 64:

- Phase 64 reuses the existing JobEngine submission, retry/dead-letter, and Job
  linkage contracts for a Workflow-selected Operation.
- It may add only the correlation/idempotency evidence required for that path;
  executable JCL flow/events, the lightweight direct JobDefinition lifecycle,
  durable Task Execution Tree/history, CompositeQuery v2, and general Job UX
  are delivered by the closed Phase 69 sequence. JobDefinition rollout remains
  deliberately retired from that sequence.

### 9.15 Saga Management
Future distributed-collaboration development item.

- Manage Saga as a first-class Saga Entity.
- Treat Saga as the distributed and long-running extension of Job management
  across multiple Subsystems, multiple machines, and longer time horizons.
- Add support for long-running process sharing across components, component
  clusters, and remote runtimes.
- This item owns cross-component Saga coordination, correlation/causation/saga
  identity propagation, remote retry, remote compensation, and failure
  observability across cluster boundaries.
- Saga diagnostics should include distributed observability for remote
  operation boundaries, remote retry/compensation attempts, saga identity
  propagation, and cross-subsystem execution records.
- Saga management should reuse the Job/JCL concepts where practical, but its
  ownership, persistence, compensation, and observability boundaries are
  distributed rather than local to one in-process JobEngine.

Alignment with Phase 64:

- Phase 64 is the local lightweight Workflow contract and establishes the
  committed-transition and generic-Operation boundary that a future Saga may
  reuse.
- Cross-component/remote coordination, distributed compensation, remote retry,
  and Saga persistence remain wholly owned by this candidate.

### 9.16 Persistent Materialized View Store
Future scalability development item.

- Consider persistent materialized view storage only after CNCF has enough
  adoption pressure to justify read-side scaling beyond runtime memory cache.
- The current v1 model remains store-backed canonical Entities plus
  `ViewCollection` runtime memory cache with invalidate-on-write.
- Aggregate-backed View source search and count use the persistent entity store
  as canonical input. Process-local resident entities are a fallback, not a
  complete-data shortcut, because a runtime may hold only a partial resident
  subset.
- A future materialized view store would own durable projection rows,
  incremental synchronization, replay/rebuild, stale projection detection, and
  query/index optimization.
- Blog/CMS list, slug index, feed, and author dashboard projections are
  candidate drivers when runtime memory cache becomes insufficient.

### 9.17 Runtime Namespace Descriptor Defaults
Future platform hardening item.

- Continue the runtime namespace policy after the initial `single/global`
  implementation baseline.
- Runtime configuration keys `textus.id.namespace.major` and
  `textus.id.namespace.minor` are the primary override surface, and CNCF default
  remains `single/global`.
- Add SAR descriptor defaults and CAR deemed-subsystem defaults ahead of the
  CNCF default when those descriptor fields are introduced.
- Keep system, subsystem, and component identity outside `EntityId.major` /
  `EntityId.minor`; those layer identifiers belong in descriptors, collection
  namespace, runtime metadata, and observability context.
- Remove or migrate remaining fixture and generated-code assumptions that still
  use `sys/sys` where they are not deliberately testing legacy compatibility or
  a different non-EntityId namespace axis.

### 9.18 CAR Capability Sandbox and Managed Execution Boundary
Future component-runtime and execution-governance item.

- Design notes:
  - `docs/journal/2026/05/car-capability-sandbox.md`
  - `docs/notes/car-capability-sandbox-design.md`
- Goal: introduce a capability-oriented execution boundary for CARs so
  component code cannot access the external world directly and must instead use
  CNCF-managed runtime capability facades.
- This item extends the existing Docker Component direction from the execution
  layer expansion. It is not a competing execution model: the same CAR
  capability declaration and governance model should apply to both in-JVM soft
  sandbox execution and Docker-backed hard sandbox execution.
- This is not a JVM `SecurityManager` revival and does not treat ClassLoader
  isolation as a complete hostile-code security sandbox.
- Soft sandbox scope:
  - CAR capability declaration in metadata;
  - deployment/subsystem policy grant of requested capabilities;
  - ClassLoader isolation for namespace/dependency/governance boundaries;
  - bytecode reference scanning for hard-forbidden, direct-external-access,
    suspicious, value-only, and runtime-facade API classes;
  - runtime `CarCapabilityScope` bound to OperationCall/internal DSL execution;
  - managed capability facades for external access such as file, HTTP, event,
    queue, datastore, Blob, and Knowledge providers;
  - structured observability and `Consequence` / `Conclusion` failures for
    requested/granted/denied/used/violation events.
- Hard sandbox scope:
  - Docker/process isolation for native execution, process execution, GPU or
    inference runtimes, unrestricted IO, external tools, and untrusted CARs;
  - hard sandbox still uses CNCF capability declarations, but process/container
    isolation is the security boundary;
  - Docker Component is the intended hard-sandbox execution form, while CAR
    capability declarations remain the shared governance surface.
- Capability model boundary:
  - CAR execution capabilities are distinct from subject/resource
    authorization capabilities.
  - A subject may be authorized for an operation only when the subject
    capability/resource policy passes; the component may use an external
    backend only when the CAR execution capability is granted.
- First implementation direction:
  - define CAR capability manifest model;
  - add capability id/resource pattern parsing;
  - add soft sandbox profile metadata;
  - add bytecode scanner skeleton and reject obvious hard-forbidden APIs;
  - add runtime capability scope model;
  - implement one managed facade with deterministic executable specs;
  - emit observability records for capability grant/use/denial.
- Deferred scope:
  - complete hostile-code security sandbox;
  - Docker execution bridge;
  - production policy UI;
  - all capability families;
  - source-code static analysis;
  - dependency mediation redesign.

### 9.20 CNCF-hosted SPA Mode
Future Web/platform development item.

- Design note:
  - `docs/notes/cncf-hosted-spa-boundary-note.md`
- Goal: evolve the current minimal same-origin static SPA hosting shape into a
  production-grade CNCF-hosted SPA mode while preserving the operation-centric
  runtime.
- Scope:
  - app-scoped History API fallback routing without a global `/web` catch-all;
  - explicit SPA entry/bundle packaging, cache headers, versioned assets, and
    deploy/rollback behavior;
  - separation between Static Form assets, component app assets, and SPA bundle
    assets;
  - SPA-oriented authentication, session, CSRF, login/logout/refresh, and
    failure behavior;
  - REST exposure policy for application operations, including public,
    internal, and admin API classification;
  - SPA-facing error handling for validation, authorization, async job tickets,
    optimistic-lock/version conflicts, and unexpected errors;
  - production Web security headers and developer guidance.
- First implementation direction:
  - keep hash-routing/static same-origin SPA as the compatibility baseline;
  - add explicit app-scoped fallback and asset lifecycle metadata before broad
    frontend framework support;
  - verify SPA requests still use the normal REST/Form/Operation authorization
    paths.
- Deferred scope:
  - replacing Static Form as CNCF's default Web mode;
  - application-wide client router for generated/admin pages;
  - separate application API layer that bypasses Operation execution;
  - cross-origin public gateway hardening, which belongs to 9.22.

### 9.21 Web Island Architecture Runtime
Future Web/platform development item.

- Design references:
  - `docs/design/web-layer.md`
  - `docs/design/static-form-ui-generation-contract.md`
- Goal: introduce a first-class optional island runtime for progressive
  enhancement on top of Static Form pages.
- Scope:
  - standard `data-textus-island` attribute and server-rendered mount points;
  - island registry, props schema, and component-local asset dependency
    resolution;
  - no-JS fallback preservation for links, forms, result pages, and operation
    execution;
  - authorization-safe enhancement boundary where client-side code cannot
    become the source of domain behavior, persistence, or admission control;
  - island diagnostics for missing assets, unknown islands, invalid props, and
    disabled enhancement.
- First implementation direction:
  - start with low-risk page-local widgets such as async job status,
    autocomplete/lookup assistance, dashboard refresh, or table filtering;
  - keep server-rendered HTML and Operation/Form API contracts authoritative;
  - add renderer and browser smoke specs for fallback and enhancement paths.
- Deferred scope:
  - SPA runtime;
  - application-wide client state store;
  - domain behavior moving client-side;
  - island marketplace or arbitrary third-party frontend dependency loading.

### 9.22 API Gateway and Public REST Exposure Policy
Future Web/platform development item.

- Goal: define CNCF policy for exposing REST/Form APIs through an external or
  CNCF-managed gateway without weakening Operation authorization.
- Scope:
  - public/internal/admin API classification for operations and components;
  - REST exposure metadata and descriptor projection;
  - authentication translation and subject/capability/scope projection;
  - CORS and cross-origin policy;
  - rate-limit and request-size hooks;
  - gateway diagnostics, audit, and structured admission failures;
  - alignment with SPA mode when REST endpoints become browser-facing public
    APIs.
- First implementation direction:
  - add read-only exposure metadata and diagnostics before enforcing a gateway
    runtime;
  - verify REST/Form entry roots still converge on Operation authorization and
    UnitOfWork/resource authorization;
  - keep management/admin endpoints protected by existing admin policy.
- Deferred scope:
  - bypassing Operation dispatch;
  - separate application API layer inside CNCF;
  - full API management product features;
  - public developer portal.

### 9.23 Component-owned Admin Surface Discovery
Planned as the Web discovery/presentation subset of Phase 60.7.

- Design references:
  - `docs/design/management-console.md`
  - `docs/notes/cncf-web-static-form-app-contract.md`
  - `docs/phase/phase-60.7.md`
- Goal: improve discovery and diagnostics for component-owned admin pages
  beyond explicit Web composition while preserving declared-page
  authorization and projecting the common Phase 60 Admin view model.
- Scope:
  - descriptor/index discovery for component-owned admin pages;
  - application/system admin grouping and audience metadata;
  - component ownership and route diagnostics;
  - authorization metadata projection for admin entries;
  - broken-link/missing-template diagnostics;
  - admin index rendering that remains operation-centric and
    descriptor-backed; and
  - navigation to Phase 58 Subcomponent Component state and Phase 59
    documentation/model resources without independently scanning artifacts.
- First implementation direction:
  - add discovery/projection diagnostics for declared admin pages;
  - keep canonical routes under `/web/{component}/admin/{page}`;
  - fail undeclared or missing pages deterministically with structured Web
    errors.
- Deferred scope:
  - serving undeclared arbitrary admin routes;
  - replacing operation-backed admin pages with direct runtime mutation pages;
  - app-specific admin navigation systems unrelated to component descriptors.

### 9.24 Application Notification UX
Future Web/application UX development item.

- Related completed baseline:
  - Phase 22 Job Management and notification provider/event-forwarding
    baseline.
- Goal: complete application-facing notification UX on top of the provider and
  event-routing baseline without moving notification logic back into JobEngine.
- Scope:
  - user inbox/list/detail views;
  - read, unread, dismiss, and preference workflows;
  - multicast/broadcast audience operations;
  - operator-facing notification administration;
  - notification badges, job-result affordances, and async command UX;
  - delivery attempt visibility and failure diagnostics.
- First implementation direction:
  - use provider-owned notification operations and component-owned Web pages;
  - integrate Job/Event lifecycle signals through provider boundaries;
  - keep JobEngine limited to lifecycle/recovery events, not user notification
    records.
- Deferred scope:
  - full marketing/campaign notification platform;
  - mobile push provider hardening;
  - cross-tenant notification policy administration.

### 9.25 Structured Web/API Error Presentation
Future Web/API polish development item.

- Goal: make Web/API error presentation consistently reflect structured
  `Conclusion` data across REST, Form API, HTML forms, and Static Form pages.
- Scope:
  - validation failure presentation;
  - authorization denial presentation;
  - optimistic-lock/version conflict presentation;
  - async job ticket and await failure presentation;
  - unexpected error display and operator diagnostics linkout;
  - REST/Form/HTML alignment for status, summary, details, and remediation
    actions.
- First implementation direction:
  - project common `Conclusion` diagnostics into reusable Web/API error view
    models;
  - add Static Form and REST/Form API specs for validation, authorization, and
    conflict examples;
  - keep operator-only diagnostics gated by admin authorization.
- Deferred scope:
  - error taxonomy redesign;
  - `Conclusion` / Observation semantic redesign;
  - frontend toast/notification framework;
  - application-specific error copywriting system.

### 9.26 Web UI Multi-locale Message Control
Future Web/platform UX development item.

- Trigger:
  - `textus-user-account` signup validation showed that focus can move to the
    invalid field while the user-facing reason remains uncontrolled or
    browser-locale dependent.
- Goal: make CNCF Web UI messages locale-aware across Static Form pages,
  component-owned Web pages, authentication screens, validation messages, and
  structured error presentation.
- Scope:
  - define the Web locale resolution order, for example explicit route/query
    language, authenticated user/session locale, request `Accept-Language`, and
    application default;
  - add reusable message catalog/key lookup for common Web UI strings,
    validation messages, capability messages, and operation result summaries;
  - replace browser-native validation text dependency with CNCF/application
    controlled messages based on validity reason keys such as required,
    type-mismatch, pattern-mismatch, and range errors;
  - align server-side structured error messages with client-visible localized
    summaries without exposing raw diagnostics to ordinary users;
  - keep user profile `locale` as account data while defining how it becomes a
    session/display locale after authentication.
- First implementation direction:
  - start with authentication/account pages and Static Form validation widgets;
  - introduce a small locale/message resolver shared by generated pages and
    component-owned pages;
  - keep page markup language tags, message keys, and fallback strings explicit
    so untranslated pages degrade predictably.
- Deferred scope:
  - rich multilingual document body management, which remains SmartDox/Textus
    content work;
  - automatic machine translation;
  - production translation workflow, translator UI, or terminology management.

### 9.28 Resource Reference DSL and URN Provider Resolution
Completed execution-context / resource-access development item in Phase 33,
closed Jul. 17, 2026.

- Goal: provide a CNCF-owned, read-only resource-reference internal DSL so
  components resolve external knowledge and source material through the
  `ExecutionContext`, rather than directly reading host files or embedding
  provider-specific access code.
- Positioning:
  - resource access is an execution-environment concern, analogous to the
    execution Clock and named random streams;
  - the internal DSL is the component-facing contract; provider SPIs are an
    implementation detail behind that contract;
  - URLs remain valid references when their scheme and policy permit access;
  - the only standard URN namespace in this phase is `urn:textus:`. Other URN
    NIDs are extensible but not a default runtime dependency.
- Scope:
  - define a `ResourceReference` model that parses absolute URLs and URNs;
  - expose read-only resource access through an `ExecutionContext` internal
    DSL, with structured `Consequence` failures and no ambient filesystem or
    network access in component code;
  - define a URL-scheme provider SPI and URL policy binding for allowed file
    roots, hosts, and other scheme-specific restrictions;
  - define the standard `urn:textus:<namespace>:<resource-id>` grammar and a
    dedicated `TextusUrnResourceProvider` SPI;
  - bind each `urn:textus` logical namespace through execution configuration
    to a read-only provider and its provider-specific settings;
  - define a separate generic `UrnResourceProvider` SPI for
    `urn:<nid>:<nss>` references, so an explicitly configured future NID can
    be resolved without changing the DSL;
  - reserve `textus` for the dedicated standard SPI; the generic SPI must not
    shadow or redefine `urn:textus` semantics;
  - provide in-memory test providers and a policy-constrained file provider;
  - migrate the SIE BoK metadata and source reader as the first consumer
    validation, replacing direct `Files.readString` access.
- First implementation direction:
  - add a `resources` member to `ExecutionContext` and establish the DSL
    before exposing the provider registry;
  - resolve a `urn:textus` reference by logical namespace configuration, not
    by a filesystem path embedded in component code;
  - deny unconfigured URN NIDs, namespaces, URL schemes, roots, and hosts;
  - test the generic URN SPI with an explicitly installed test NID while
    enabling only `urn:textus` in the default profile;
  - verify the same Textus URN resolves to in-memory test data and configured
    runtime data without changing component code.
- Deferred scope:
  - registration or standardization of additional URN NIDs;
  - write, delete, listing, mutation, or repository-management APIs;
  - unrestricted host filesystem, network, classpath, or object-store access;
  - HTTP caching, credentials, refresh scheduling, and remote repository
    synchronization policy;
  - changing BoK ownership, catalog semantics, or SIE retrieval behavior
    beyond its resource-access boundary.

### 9.29 Process Execution Runtime
Completed in Phase 34 (Jul. 17, 2026).

- Goal: provide a capability-constrained CNCF runtime effect for executing an
  approved external program through UnitOfWork, WorkArea, Job/Task
  cancellation, structured diagnostics, and observability boundaries.
- Scope:
  - define provider-neutral Process Execution request/result, capability,
    program-definition, limits, driver, termination, and artifact contracts;
  - resolve a `ProcessExecutionDriver` through inherited `ScopeContext`;
  - add `UnitOfWorkOp.ProcessExec` and protected `process_exec` internal DSL
    integration;
  - enforce runtime-owned program admission, constrained arguments/environment,
    WorkArea confinement, bounded streams, timeout, cancellation, and cleanup;
  - provide deterministic fake-driver and controlled local-driver executable
    specifications;
  - expose a provider-neutral handoff for a future Textus AI `codex-cli`
    capability.
- Implementation completed:
  - `docs/notes/process-execution-design.md` is promoted by the normative
    `docs/design/process-execution-runtime.md` and
    `docs/spec/process-execution-runtime.md` contracts.
  - `ProcessExecutionAdmission` supplies scoped runtime policy/grant admission
    for the provider-facing `process_exec(request)` DSL while
    `UnitOfWorkOp.ProcessExec` remains resolved-only.
  - deterministic fake-driver, local-driver, WorkArea, Job cancellation,
    payload-safe diagnostics, and provider-neutral consumer coverage are
    complete.
  - post-closure hardening on Jul. 22, 2026 adds explicit bounded dynamic-text
    argument admission and rejects any argument-policy prefix that differs from
    the runtime-owned fixed invocation before driver selection.
- Deferred scope:
  - live Textus AI/Codex provider implementation, account integration, and
    network-dependent verification;
  - container and remote execution drivers;
  - automatic migration or semantic reinterpretation of legacy
    `ShellCommandExec` and `ShellCommand` callers;
  - arbitrary shell execution, arbitrary executable paths, and unbounded
    process/environment access;
  - BPM/process orchestration, process scheduling, retention, and advanced
    process lifecycle UI.

### 9.30 UnitOfWork Resource Lifecycle
Completed in Phase 35 (Jul. 17, 2026).

- Goal: make UnitOfWork the explicit owner of non-transactional runtime
  resources acquired during operation execution, with deterministic terminal
  release on commit, abort, rollback, and disposal.
- Scope:
  - define a generic `UnitOfWorkResource` lifecycle separate from
    `CommitProtocol` transaction participants;
  - provide thread-safe registration, unregister, LIFO release,
    late-registration reclamation, and exactly-once terminal draining;
  - make Process Execution handle and WorkArea ownership pass through this
    generic lifecycle;
  - preserve Job cancellation as prompt stop notification while UnitOfWork
    termination performs cancel-and-reap cleanup;
  - record cleanup failures through normal `Conclusion` diagnostics.
- Completed implementation:
  - use Process Execution as the driver;
  - executable specifications cover commit, abort, dispose, release failure,
    late registration, and the process abort/reap race;
  - transaction and operational resource semantics remain explicitly separate;
  - cleanup failures retain the primary operation failure through normal
    `Conclusion` causal composition.
- Deferred scope:
  - generic cleanup retry, resource retention, and resource-leak management UI;
  - making external side effects transactional or automatically compensatable;
  - legacy shell migration and BPM/process orchestration.

### 9.31 Component Runtime Boundary Capabilities
Completed in Phase 36 (Jul. 17, 2026).

- Goal: let reusable components consume execution time, declared runtime
  configuration, secrets, read-only local resource trees, and external-tool
  inputs only through explicit CNCF runtime capabilities rather than ambient
  JVM/OS access.
- Driver:
  - CBD Support runtime hardening is the first downstream driver;
  - all CNCF contracts remain provider-neutral and contain no CBD Support,
    Cozy, CAR Review, or application-specific types.
- Reused foundations:
  - Phase 31 `ExecutionContext` clock and controlled execution profiles own
    component-observable time;
  - Phase 33 `ResourceReference` and `ResourceAccess` own single-resource
    reads;
  - Phase 34 `ProcessExec` owns admitted external-tool execution and WorkArea
    confinement;
  - Phase 35 UnitOfWork resource lifecycle owns process and WorkArea terminal
    reclamation.
- Scope:
  - promote existing execution-time access as the canonical component
    contract and add missing integration evidence rather than another clock;
  - add declared typed component configuration with structured missing,
    format, policy, provenance, and confidentiality outcomes;
  - expose only opaque secret references to components, leaving credential
    value resolution inside authorized runtime providers/drivers;
  - add logical, admitted, bounded, read-only resource-tree snapshots without
    exposing host `Path` values;
  - materialize only runtime-admitted resource trees into Process Execution
    WorkAreas while preserving capability admission, request-level limit
    tightening, diagnostics safety, and UnitOfWork cleanup;
  - document the provider-neutral external-tool integration pattern and
    prepare a separate CBD Support migration handoff.
- First implementation direction:
  - RB-01 has audited and frozen the existing capability boundaries in
    `docs/design/component-runtime-boundary-capabilities.md` and
    `docs/spec/component-runtime-boundary-capabilities.md` before adding APIs;
  - keep fixed bounded Process Execution files distinct from admitted tree
    provenance;
  - provide deterministic in-memory/fake configuration, resource-tree, and
    Process Execution fixtures;
  - verify the complete component-to-runtime path without a live Cozy install
    or host-dependent test directory.
- Completion evidence:
  - focused execution-clock, configuration, secret, resource-tree, Process
    Execution, WorkArea, provider-adapter, and lifecycle specifications pass;
  - `Test/compile` and the full CNCF suite pass after
    `AdminSystemPingExecutionSpec`; and
  - scoped review confirms the promoted design/spec/developer guidance and
    explicit relocation of downstream provider work.
- Deferred scope:
  - Vault, AWS Secrets Manager, and other production secret providers;
  - mutable filesystem access, arbitrary directory browsing, and
    component-visible host paths;
  - remote/container Process Execution and general shell execution;
  - CBD Support provider implementation, CAR Review semantics, CAR ABI
    publication, and deployment automation.

### 9.32 Downstream Runtime Boundary Adoption
Completed in Phase 37 (Jul. 18, 2026).

- Goal: migrate the first downstream component, CBD Support, from ambient
  clock/configuration/filesystem/process access to the explicit CNCF runtime
  capabilities completed by Phase 36.
- Scope:
  - bind CBD Support operational time through the existing `ExecutionContext`
    capability;
  - resolve only declared component configuration and opaque secret references
    through runtime assembly;
  - replace direct local-tree access with admitted `ResourceTreeAccess` and
    Process Execution WorkArea materialization;
  - invoke the registered external evidence provider through admitted
    `ProcessExec`, then map neutral terminal outcomes in the CBD-owned adapter;
  - prove the migration using deterministic configuration/resource/process
    fixtures, then run CBD Support CAR lint and targeted integration evidence.
- Boundary:
  - this is a downstream adoption phase, not a CNCF-core provider feature;
  - CNCF contracts remain free of CBD Support, Cozy, CAR Review, and CAR ABI
    types;
  - an uncovered framework gap is recorded as a separate CNCF proposal rather
    than being solved by an application-specific escape hatch.
- Deferred scope:
  - production secret-provider selection and deployment automation;
  - remote/container Process Execution, general shell execution, and generic
    provider transports;
  - CBD Support CAR ABI publication and release management.
- Closure evidence:
  - CBD Support commits `4d1b59b` and `2d0be7f` migrated ambient runtime
    dependencies and isolated ActionCall-local admitted inventory;
  - the full CBD Support suite passed 227 tests, and standalone plus the
    four-profile CBD/SIE SAR matrix passed against CNCF `0.5.1-SNAPSHOT`;
  - CAR ABI governance and CAR lint passed, retaining only the separately
    tracked first-release ABI baseline warning; and
  - no CBD Support, Cozy, CAR Review, or CAR ABI type entered CNCF core.

### 9.33 Static Web Execution-Context Projection
Completed in Phase 38 (Jul. 17, 2026).

- Goal: let Static Web Apps render their first HTML response from a safe,
  resolved execution-context projection without browser-owned locale state or
  an application-specific startup REST request.
- Driver:
  - ArtScene first-render locale and display formatting;
  - the resulting contract is generic CNCF Static Web infrastructure.
- Scope:
  - define immutable `pageContext.execution` metadata for locale, timezone,
    application display formats, application mode, safe subject state, and
    explicitly public capabilities;
  - resolve standalone and multi-user formatting through effective execution
    policy before first HTML generation;
  - emit matching semantic DOM attributes and one safely escaped JSON
    script-data block;
  - prevent implicit `Accept-Language`, `navigator.language`, or
    `localStorage` precedence over execution-owned state;
  - prove that security tokens, internal identifiers, secrets, configuration,
    datastore details, and debug context never enter the projection;
  - update Static Web developer guidance and validate the ArtScene handoff.
- First implementation direction:
  - audit existing `IngressSecurityResolver` formatting precedence and Static
    Web page-context construction;
  - promote the handoff to normative design/spec before adding renderer APIs;
  - implement a typed projection rather than serializing `ExecutionContext`;
  - cover standalone, authenticated-user, runtime-default, hostile-value, and
    redaction behavior with executable specifications.
- Boundary:
  - Phase 38 may start independently of the downstream Phase 37 migration;
  - `DescribeApplication` remains business-state API, not execution-context
    discovery;
  - HTTP language negotiation is opt-in and cannot override an already
    resolved execution-owned locale;
  - no general browser serialization of `ExecutionContext` is introduced.
- Deferred scope:
  - client-side user-preference editing and persistence UI;
  - arbitrary execution-context fields or application-private data;
  - replacing Static Web rendering with SPA-only startup behavior;
  - ArtScene application-specific translation catalogs and business state.
- Closure evidence:
  - CNCF focused execution projection, resolution, template, runtime,
    integration, and ingress-security suites passed 48 tests;
  - the full CNCF suite passed 1,986 tests in 289 suites;
  - ArtScene passed its maintained first-render browser acceptance and full
    335-test suite without browser-locale, local-storage, startup-locale REST,
    or delayed-visibility fallback.

### 9.34 Server Port Allocation
Completed in Phase 39 (Jul. 19, 2026).

- Goal: allocate stable machine-local HTTP defaults for independently runnable
  CAR and SAR artifacts without making component code choose ports.
- Scope:
  - resolve explicit `textus.server.port` and legacy `cncf.server.port`
    overrides before automatic allocation;
  - retain `8080` for a bare CNCF runtime;
  - assign CAR defaults from `18000-27999`, SAR defaults from `28000-37999`,
    and additional instances from `38000-47999`;
  - persist machine-local assignments under a locked runtime-owned registry;
  - project authored `textus.server.default-port` configuration from CAR
    metadata to the packaged descriptor; and
  - emit the selected endpoint after the HTTP server binds and expose it to
    launcher registration through a process-local lifecycle handshake.
- Boundary:
  - artifact metadata declares a stable default, but CNCF owns classification,
    registry locking, availability probing, and additional-instance selection;
  - explicit operator ports are never silently reassigned; and
  - the official Textus artifact catalog remains owned by Textus Control
    Center, not by CNCF.
- Closure evidence:
  - `ServerPortPolicySpec` covers CAR/SAR/runtimes, explicit overrides,
    additional-instance selection, stable registry allocation, conflicts, and
    bound-endpoint publication and cleanup;
  - `CncfRuntime` delegates HTTP port resolution to the policy; and
  - the runtime emits and publishes its bound endpoint only after successful
    server startup, then clears the handshake on shutdown.

### 9.35 HTTP/Form Typed Update Commands
Completed in Phase 40.

- Goal: preserve operand-less update intent from generic HTTP/Form input to
  generated typed `Update` values without redefining blank Form semantics.
- Driver:
  - ArtScene must clear the stored `Facility.fetch_methods` override through
    generated automatic REST and return to its application default policy.
- Scope:
  - define `<field>__update_command=clear|null` as the canonical
    operand-less command carrier;
  - support explicit `<field>__value` assignment, including a zero-length
    string, plus metadata-compatible `__value_or_clear` and `__value_or_null`
    adaptive Form carriers;
  - preserve duplicate field occurrences until conflict validation;
  - validate commands against selected operation parameter metadata;
  - map repeated clear to a typed empty collection and compatible scalar null
    to `Update.setNull`;
  - share normalization across URL-encoded Form, multipart, automatic REST,
    and JSON Record input;
  - project compatible commands to generated Form definition/help/schema
    metadata and no-dummy-value controls; and
  - retain existing plain assignment and value-bearing update operators.
- Boundary:
  - direct Scala calls continue to use typed `Update` values;
  - internal Record command sentinels are not public syntax;
  - invalid directives use structured `Consequence/Conclusion` failures;
  - authorization, observability, and persistence remain behind the normal
    ActionCall boundary; and
  - CNCF contains no ArtScene-specific operation or field policy.
- Completion evidence:
  - generated source multiplicity/nullability metadata and generated
    `Update.SetNull` binding are connected through Cozy and simple-modeler;
  - CNCF focused and full executable specifications pass;
  - ArtScene generated automatic REST clears `Facility.fetch_methods`,
    generated search reflects the clear, persistence stores `[]`, and default
    fetch policy resumes; and
  - the canonical contract is recorded in
    `docs/design/web-operation-dispatcher.md` and
    `docs/spec/http-form-typed-update-parameters.md`.
- Planning references:
  - `docs/notes/http-form-typed-update-command-implementation.md`;
  - `docs/phase/phase-40.md`; and
  - `docs/phase/phase-40-checklist.md`.


### 9.38 CAR Skill Bundle Distribution and AI-assisted UX
Its CNCF-owned contract slice is planned as Phase 66 after Phase 65. Phase 66
owns the contract and shared fixtures; downstream CAR projection and
installation remain in Cozy Phase 24, whose closure completes the
cross-repository item. This item is not the active phase.

- Goal:
  - allow a CAR to distribute Codex Skills that explain and assist how to use,
    configure, operate, and develop with that CAR through one versioned,
    transport-neutral bundle contract; and
  - establish those Skills as a first-class AI-assisted UX surface of the CAR,
    alongside its operation API, help/introspection, Web UI, and documentation.
- Driver:
  - component-specific usage knowledge belongs with the CAR rather than in a
    launcher-specific global installer;
  - users increasingly interact with a component through an AI agent, so the
    CAR must be able to supply the task vocabulary, workflows, constraints,
    diagnostics guidance, and safe operating procedures needed for that
    interaction;
  - an operation API describes what can be invoked, while a Skill describes
    how and when a user should combine those operations to achieve an intent;
  - a released CAR and the same component under development must expose the
    same logical Skill bundle;
  - every CAR should be able to provide domain-specific assistance without
    requiring a CAR-specific installation mechanism.
- Scope:
  - define a versioned `SkillBundleManifest` with bundle identity, version,
    descriptions, Skill identities, normalized relative paths, digests,
    compatibility requirements, and optional logical MCP requirements;
  - define canonical source-tree and CAR archive locations and prove their
    manifest/content equivalence;
  - define discoverable UX metadata so a launcher or agent can present the
    CAR's supported tasks and select the appropriate Skill without executing
    bundle content during discovery;
  - let Cozy validate source bundles and project them into CAR artifacts;
  - let Textus Launcher resolve and install Skill bundles from released CARs;
  - let CNCF Launcher resolve and install the same bundles from admitted
    component development directories; and
  - provide deterministic collision, compatibility, freshness, digest, and
    staged-install diagnostics.
- Boundary:
  - CNCF owns the manifest model, schema/versioning, identity, path, digest,
    compatibility, and validation contracts;
  - Cozy owns source validation and CAR packaging projection;
  - launchers own artifact/source resolution and explicit local installation;
  - each CAR owns the contents and lifecycle of its component-specific Skills;
  - Skills may orchestrate documented component operations and tools, but the
    underlying API, authorization, validation, and observability boundaries
    remain authoritative;
  - declaring or installing a bundle does not grant authority, activate MCP
    dependencies, mutate Codex configuration, or execute bundle content.
- First implementation direction:
  - promote the journal direction into normative CNCF design and
    specification;
  - implement the manifest codec and deterministic validator in CNCF;
  - add source/archive equivalence executable specifications;
  - publish normative valid/invalid fixtures and the accepted contract identity
    as the Phase 66 handoff to Cozy Phase 24 `SK24-01`;
  - let Cozy Phase 24 `SK24-02` add CAR projection only after that handoff; and
  - leave development and released-CAR installation paths to Cozy Phase 24
    `SK24-03` and `SK24-04` through CNCF Launcher and Textus Launcher
    respectively.
- Acceptance:
  - one logical bundle has the same identity, manifest, Skill set, and digests
    in a component source directory and its packaged CAR;
  - invalid paths, digest mismatches, duplicate identities, incompatible
    requirements, and installation collisions fail deterministically;
  - validation and installation execute no Skill file and expose no implicit
    authority;
  - launcher installation is explicit, staged, and non-destructive; and
  - the mechanism is CAR-generic and requires no component-specific installer;
  - a user or agent can discover the CAR's principal tasks and receive
    component-owned guidance that maps intent to supported operations without
    bypassing CNCF runtime controls.
- Deferred scope:
  - automatic dependency activation or unrestricted Codex configuration merge;
  - remote Skill marketplaces independent of CAR distribution;
  - runtime MCP invocation through the bundle manifest; and
  - application-specific Skill authoring UI.
- Planning references:
  - `docs/phase/phase-66.md`;
  - `docs/phase/phase-66-checklist.md`;
  - `docs/journal/2026/07/2026-07-21-codex-skill-bundle-contract.md`;
  - Cozy repository `docs/phase/phase-24.md` and
    `docs/phase/phase-24-checklist.md` define the downstream consumer stages.

### 9.40 Entity Conflict Resolution and Repair
Planned as Phase 71, held until a first operator-facing conflict driver
supplies concrete resolution vocabulary. This item keeps the scope deferred
from the Phase 49 version-conflict baseline visible after 9.12 and 9.39 move
to completed history.

- Dependency:
  - Phase 49 provides the atomic conditional-transition primitive;
  - Phase 50 remains responsible for the canonical `SimpleEntity.revision`,
    structured stale-conflict result, and ordinary optimistic-concurrency
    policy.
- Goal:
  - provide explicit, authorized, and auditable ways to inspect and resolve an
    Entity/Aggregate conflict without weakening ordinary optimistic locking.
- Initial scope:
  - explicit force/repair command semantics separated from ordinary
    save/update;
  - bounded conflict inspection and comparison projection;
  - application-declared merge policy and operator-selected resolution;
  - preview/dry-run before a destructive repair;
  - structured Web/API conflict presentation and operator workflow;
  - dedicated capabilities for inspect, merge, force, and repair;
  - complete audit, provenance, reason, actor, before/after revision, and
    observability evidence; and
  - repair-safe Working Set/View reconciliation after authoritative commit.
- Boundary:
  - ordinary Entity save/update never silently becomes force or last-write-wins;
  - no raw DataStore, SQL/JDBC, provider transaction, or direct cache mutation
    is exposed to application/operator code;
  - no universal automatic field merge is inferred by CNCF;
  - repair remains explicit and more privileged than ordinary update;
  - this item does not own distributed consensus, leases, fencing, or
    multi-region conflict resolution; and
  - application-specific business reconciliation remains application policy
    executed through the CNCF conflict/repair boundary.
- First implementation direction:
  - begin only after Phase 50 closes and real application conflicts justify
    the exact resolution vocabulary;
  - promote the accepted force/repair and merge contract to design/spec before
    exposing any mutation route; and
  - use one operator-facing application as the first driver rather than
    inventing a generic merge UI without evidence.
- Planning references:
  - `docs/phase/phase-71.md`;
  - `docs/phase/phase-71-checklist.md`;
  - `docs/journal/2026/07/2026-07-24-simpleentity-revision-occ-consideration.md`; and
  - `docs/journal/2026/07/2026-07-24-phase-49-entity-conflict-conditional-transition-consideration.md`.

### 9.42 Component Resource, Documentation, and Admin Delivery Sequence

The work is split into four ordered phases so Component identity, physical
composition, knowledge production, and runtime administration have separate
acceptance boundaries.

#### Phase 56 - Namespace-qualified Component Identity and Derived Coordinates

Phase 56 is closed; the approved Phase 57 series is the current delivery
sequence.

- Goal:
  - make `namespace + local id` the sole Component naming and identity
    authority;
  - derive runtime Component ID, Maven organization/artifact, CAR filename,
    JVM package, generated class, and path spellings deterministically; and
  - eliminate independently authored artifact/runtime IDs without removing
    bounded compatibility for admitted legacy descriptors and routes;
  - migrate every admitted CAR currently on a SNAPSHOT development version;
    and
  - defer non-SNAPSHOT CAR migration to its next development version without
    rewriting or republishing the current release.
- Selected official Textus example:
  - namespace `org.simplemodeling.textus`;
  - local ID `UserAccount`;
  - qualified Component ID `org.simplemodeling.textus.UserAccount`;
  - artifact `textus-user-account`;
  - JVM package `org.simplemodeling.textus.useraccount`; and
  - generated Scala API `UserAccountComponent`.
- Boundary:
  - `namespace` is canonical metadata; Maven organization/groupId and JVM
    package are projections;
  - release version is independent release metadata;
  - display name/title/summary are presentation metadata only;
  - old bare, artifact, prefixed, and Web-path spellings are decode/route
    compatibility aliases, never new canonical IDs; and
  - CAR lint fails legacy identity on SNAPSHOT CARs, reports legacy identity
    on non-SNAPSHOT CARs as next-version migration work, promotes that finding
    to failure when the CAR advances beyond its recorded current release
    version, and always fails a canonical/derived mismatch; and
  - the current configuration/User Account upgrade work closes at its bounded
    handoff before Phase 56 implementation begins.
- Planning references:
  - `docs/phase/phase-56.md`;
  - `docs/phase/phase-56-checklist.md`;
  - `docs/journal/2026/08/2026-08-06-phase-56-component-identity-planning-and-renumbering.md`; and
  - `docs/journal/2026/08/2026-08-06-current-work-closeout-before-phase-56.md`.

#### Phase 57 Series - Runtime Stabilization, Action Semantics, and Pre-1.0 Closure

The user-approved 2026-08-09 split keeps each delivery unit within a
conservative six-hour upper bound. Decimal children are ordered Phase IDs, not
renumbering of Phase 58 or later.

| Phase | Goal | Dependency |
| --- | --- | --- |
| [57](../phase/phase-57.md) | Closed: runtime-stabilization repair, Step commits, and final affected-repository gate completed. | Phase 56 |
| [57.1](../phase/phase-57.1.md) | Closed: inventoried the Action contract and made plain `Action` return its direct synchronous response without an implicit Job. | Phase 57 |
| [57.2](../phase/phase-57.2.md) | Closed on 2026-08-12: migrated explicit asynchronous callers and aligned transport/projection semantics (AES-04/AES-05). | Phase 57.1 |
| [57.3](../phase/phase-57.3.md) | Closed: removed unreleased runtime-side Component/CAR compatibility and now fails closed. | Phase 57.2 |
| [57.4](../phase/phase-57.4.md) | Closed on 2026-08-14: retired build/publication compatibility and rebuilt the canonical local warehouse. | Phase 57.3 |
| [57.5](../phase/phase-57.5.md) | Remove overgrown document/source closure Specs and run the one series release gate. | Phase 57.4 |

Phase 57 closed on 2026-08-12. Its immutable pre-split accumulator commits are CNCF
framework `0e8699371ed879f06ca53e794405365de2903f87`, CNCF launcher
`596f80787b803e3e397e4d77299b20e8b4dcd345`, and Textus Control Center
`4be82ad7eb9aa79750b05cf80725283cf8c1f021`. The repair Step commits are CNCF
framework `b51057d4ed0445376d4d4517b0d3c8b5362a55ec` and Textus Control Center
`311ac999e3795ddf7036232f3f77deb806b8f0e4`. The final gate passed the framework
suite (3,161/3,161), launcher suite (`CncfLauncherSpec: OK`), Control Center
suite (66/66), and standalone assembly/bootstrap checks. Phase 57.1 remains
planned and unstarted.

Phase 57.1 subsequently closed on 2026-08-12. Its Step commits are contract
freeze `6ec9fb5ebd6be3ec5b390583e6197fabbdaae50a`, failing-first matrix
`e1c64918c7a53e0c3254c81b6877a8fe61e3d33a`, and direct execution
`d31302aa0a1e131e381a62e6e9b8767b03722c8f`. Focused Action/Component
validation passed 49/49, the independent review passed, and the final framework
suite passed 3,171/3,171. Phase 57.2 then completed AES-04 explicit async
caller migration and AES-05 transport/projection alignment; its final full gate
invocation `78634-20260812T093417Z` completed 440 suites with 3,204/3,204
passed, 0 failed or aborted, 14 canceled, 1 ignored, and 46 pending, with
sbt/wrapper exits 0/0 and the serialized lock released. Phase 57.3 then
completed runtime-side compatibility retirement. Its framework final gate
invocation `69427-20260813T043639Z` passed 440 suites with 3,224/3,224, and
launcher invocation `70587-20260813T043931Z` completed with no failure or
abort; both returned SBT/wrapper exits 0/0 with the serialized lock released.
Phase 57.4 closed on 2026-08-14. Cozy commit
`98436875582e31b83959c4638fcd0152f63c8cc0` and sbt-cozy commit
`7e37adff5fdfd8d4dbca6b86ef92d90bcc5683cc` retire the unreleased producer
compatibility. The active local warehouse was rebuilt empty with four
canonical `-SNAPSHOT` CARs; the prior warehouse remains a forensic sibling.
The final sbt-cozy suite passed 144/144. The final Cozy suite exposed only
separable article-media fixture/concurrency failures outside AES-06B; their
exact nonzero evidence is retained as `HYG-P57.4-003` rather than overstated as
an all-tests pass.

The Action contract remains explicit: a plain unclassified `Action` is the
simplest synchronous route; query and command semantics remain explicit; Job
submission requires admitted asynchronous intent. The pre-1.0 boundary accepts
only descriptor schema 3, ABI manifest v2, repository index v2, and qualified
Component identity. Unreleased legacy state fails closed with operator-owned
backup/rebuild guidance rather than runtime migration.

Planning references:
- `docs/phase/phase-57.md` through `docs/phase/phase-57.5.md` and their
  checklists;
- `docs/notes/phase-56-cid05-cncf-runtime-identity-migration-plan.md`; and
- `docs/journal/2026/08/2026-08-08-phase-57-action-execution-semantics-and-renumbering.md`.

#### Phase 58 Series - Component and SubComponent Composition Foundation

The user-approved 2026-08-20 split keeps each delivery unit within a
conservative six-hour upper bound. It preserves Phase 58 as the RSC-01
contract-freeze identity and inserts decimal children before unchanged Phase
59. The Phase 58 series owns parent/Subcomponent identity, release
composition, packaging/admission, resolution/provenance, policy, integrity,
lifecycle, and the common consumer contract. It does not start Help, AI, or
Admin product work.

| Phase | Goal | Dependency |
| --- | --- | --- |
| [58](../phase/phase-58.md) | Closed on 2026-08-20: reconciled the architecture, inventoried owners and existing behavior, and froze the reviewed RSC-01 failing-first acceptance contract. | Phase 57.5 |
| [58.1](../phase/phase-58.1.md) | Closed on 2026-08-20: RSC-02 deterministic parent/Subcomponent identity and composition codec, including child-identity uniqueness independent of logical release. | Phase 58 |
| [58.2](../phase/phase-58.2.md) | RSC-03: deterministic packaging and complete logical-release admission. | Phase 58.1 |
| [58.3](../phase/phase-58.3.md) | Closed on 2026-08-21: deterministic seven-source resource resolution preserves logical and physical provenance, distinct availability/integrity/authorization states, and direct composition validation without activation or deployment authority. | Phase 58.2 |
| [58.4](../phase/phase-58.4.md) | Closed on 2026-08-21: deterministic runtime-owned Develop/Test/Demo/Production composition policy preserves resolver provenance, explicit external-platform handoff, and primary-only Production without authority grants. | Phase 58.3 |
| [58.5](../phase/phase-58.5.md) | Closed on 2026-08-21: RSC-06 authorized, integrity-checked resource access across every resolver source, key-specific signature attestation, non-leaking diagnostics, and path/cache/authority denial without content exposure. | Phase 58.4 |
| [58.6](../phase/phase-58.6.md) | Closed on 2026-08-22: RSC-07A core lifecycle, concurrency, and observability. | Phase 58.5 |
| [58.6.1](../phase/phase-58.6.1.md) | Closed on 2026-08-22: RSC-07B producer cancellation/provenance mismatch and completed-flight waiter-cancellation terminal ordering. | Phase 58.6 |
| [58.7](../phase/phase-58.7.md) | Closed on 2026-08-22: RSC-08 common read-only Help/Admin resource projection preserves identical identity, availability, integrity, safe provenance, and authorization-mediated content access without physical scans or authority grants. | Phase 58.6.1 |
| [58.8](../phase/phase-58.8.md) | Closed on 2026-08-23: RSC-09 cross-repository validation, canonical Cwitter UserAccount identity, ArtScene-aligned persistent versions, and the test-only current-CNCF snapshot exception. | Phase 58.7 |
| [58.9](../phase/phase-58.9.md) | Closed on 2026-08-23: RSC-10 canonical design/spec promotion, historical implementation notes, and Phase 59/60 entry reconciliation without reopening behavior. | Phase 58.8 |

The costly discovery kernel belongs only to Phase 58 and produces the reviewed
RSC-01 handoff. Later children consume that handoff in sequence; no child may
redefine Component identity, make a payload grant authority, make repository
completeness imply runtime activation, or create a second physical-resource
resolver. Phase 58.9 is closed; Phase 59 subsequently completed its bounded
DOC-01A inventory without reopening Phase 58 behavior.

Planning references:
- `docs/phase/phase-58.md` through `docs/phase/phase-58.9.md` and their checklists;
- `docs/notes/component-subcomponent-architecture-implementation.md`;
- `docs/notes/component-resource-subcomponent-implementation.md`; and
- `docs/journal/2026/07/2026-07-31-phase-56-resource-subcomponent-phase-split.md`.

#### Phase 59 Series - Component Documentation and AI Knowledge Integration

On 2026-08-23 the user approved D-59-SPLIT. The former Phase 59 had a
conservative 40--54-hour estimate and mixed two open-ended ownership-discovery
kernels with protected implementation, validation, and closure work. The
children below are sequential, independently closable, and retain Phase 60
unchanged after the series.

| Phase | Goal | Dependency |
| --- | --- | --- |
| [59](../phase/phase-59.md) | Closed on 2026-08-23: DOC-01A source-to-package documentation/resource inventory and acceptance freeze. | Phase 58.9 |
| [59.1](../phase/phase-59.1.md) | Closed on 2026-08-23: DOC-01B public publication, Directive, Skill, CBD Support, and BoK ownership/acceptance freeze. | Phase 59 |
| [59.2](../phase/phase-59.2.md) | Closed on 2026-08-24: DOC-02A base Component knowledge manifest codec, safe Phase 58 binding, and protected-evidence closure. | Phase 59.1 |
| [59.2.1](../phase/phase-59.2.1.md) | Closed on 2026-08-24: DOC-02B framework publication context and projection evidence, including safe extension retention. | Phase 59.2 |
| [59.2.2](../phase/phase-59.2.2.md) | Closed on 2026-08-24: DOC-02C portable model and diagram resource contract. | Phase 59.2.1 |
| [59.2.3](../phase/phase-59.2.3.md) | Closed on 2026-08-24: DOC-02D public Directive/Skill metadata and read-only consumer contract. | Phase 59.2.2 |
| [59.3](../phase/phase-59.3.md) | Closed on 2026-08-25: DOC-03 authoring, source packaging, and publication toolchain. | Phase 59.2.3 |
| [59.4](../phase/phase-59.4.md) | Closed on 2026-08-26: DOC-04 resolved knowledge and development-context composition. | Phase 59.3 |
| [59.5](../phase/phase-59.5.md) | Closed on 2026-08-26: DOC-05 unified Help and direct-AI consumer interface. | Phase 59.4 |
| [59.6](../phase/phase-59.6.md) | Closed on 2026-08-26: DOC-06 CBD Support primary exact-detail/usage/MCP/CAR Review integration. | Phase 59.5 |
| [59.7](../phase/phase-59.7.md) | Closed on 2026-08-27: DOC-07 value-only BoK semantic RAG/MCP, evidence attribution, and exact CBD handoff after accepted repair and evidence-only focused re-review. | Phase 59.6 |
| [59.8](../phase/phase-59.8.md) | Closed on 2026-08-27: DOC-08 representative Component and framework documentation profiles, including descriptive-only public Skill Catalog metadata and digest-bound BoK/CBD evidence. | Phase 59.7 |
| [59.9](../phase/phase-59.9.md) | Closed on 2026-08-27: DOC-09 security, regression, and downstream validation, including the separately committed CBD Support `0.5.3-SNAPSHOT` coordinate prerequisite and representative CAR/subsystem acceptance. | Phase 59.8 |
| [59.10](../phase/phase-59.10.md) | Closed on 2026-08-27: DOC-10 canonical documentation, current-document reconciliation, and Phase 59 series closure without reopening product behavior. | Phase 59.9 |

Phase 59 is `closed`: the DOC-01A handoff is accepted in commit
`bb4245a92a6e3acc0a6573965a5843b4939c1e84`, its closure ledger is accepted in
commit `f7eb86c14354b259c646ccacc33f9b6901e391ba`, and the mandatory phase-full
review passed with no Current Phase Blocker. The distinct release commit is
identified by closure binding
`phase59-clb-ad9f697eccc55db83a779c6555efab8a9e89b68e6445400cb497fc31615fb965`.
`HYG-P59-001` remains a persisted nonblocking Hygiene item; no Development
Candidate was accepted by Phase 59. Phase 59.1 is `closed`: its DOC-01B
handoff is accepted in commit `23f6bd8aafd948802d0e38d0dc0a01109cd4fdd6`,
its closure ledger is accepted in commit
`0bcf5b8e71015d7aa2a48e7c4de39f7324eefe16`, and the mandatory Phase full
review passed with no Current Phase Blocker. The distinct release commit is
identified by closure binding
`phase59.1-clb-05f52fc41884bf8e8bc56b7ce0098cec57d3c40455a72b1fbf531c057a92d41c`.
`HYG-DOC01B2-001` is persisted as nonblocking Hygiene; no Development
Candidate was accepted. Phase 59.2 is `closed`: its DOC-02A Step is accepted
in commit `d86dfc54305427be9e49b18a30d0f2a4721513d7`; its mandatory full
review findings were closed by the bounded repair plus the one user-authorized
`credentialtoken` exceptional repair, and its final focused re-review found no
Current Phase Blocker. Its distinct release commit is bound by
`phase59.2-clb-6169a9ee53e67b52ceeacdcd6682d553a84cb3b06cd6a053ac4a03a3cf77ea65`.
`DEV-P592-001` is persisted as a Development Candidate for the separately
owned later boundaries. Under approved decision D-P59.2-NESTED-SPLIT-NUMBERING-001,
Phases 59.2.1 through 59.2.3 own the remaining DOC-02 work before Phase 59.3.
Phase 59.2.2 is `closed`: its DOC-02C portable model/diagram context passed
focused validation, and its mandatory Phase full review found no Current Phase
Blocker, Hygiene, or Development Candidate. Its distinct release commit is
bound by
`phase59.2.2-clb-113e6c41ad4cc78afce3e3237e93f6d4a7daec956f4cf72065be749a533c5eb5`.
No Hygiene or Development Candidate item was accepted. Phase 59.2.3 is
`closed`: its DOC-02D public metadata and read-only consumer contract Step is
accepted in commit `33b66ed25be28a8e44bfe03da383c1e36305cd02`, its mandatory
Phase full review found three Current Phase Blockers, the one admitted closure
fix plus focused re-review closed them with no remaining Current Phase Blocker,
and its distinct release commit is bound by
`phase59.2.3-clb-ea8afe0b44b80ee122964acbd38571e5e632246cc540553620296dfb781e7ffc`.
Phase 59.3 is `closed`: DOC-03's source/archive, Scaladoc, release-source,
SmartDox projection, CAR-lint, and canonical Directive-projection steps are
accepted; its mandatory Phase full review found no Current Phase Blocker and
no Development Candidate. Its distinct release commit is bound by
`phase59.3-clb-1de8591e8f385db16c57ffe200b32fd8ac77c9115feff3515f60cd4d1bd9696e`.
`HYG-P593-DOC03-SMARTDOX-001` remains a persisted nonblocking hygiene item.
Phase 59.4 is `closed`: DOC-04's resolver-preserving knowledge and development
context, framework Documentation profile, and closed-network Hub profile are
accepted in commits `6645ec3b` and `dde42535`. Its mandatory Phase full review
identified one specification-only Current Phase Blocker; the bounded correction
and focused closure re-review found no remaining Current Phase Blocker,
Hygiene, or Development Candidate. Its distinct release commit is bound by
`phase59.4-clb-27f6c014f98f7bd6f37e678796140c28f1b068e5005af578abbe5bd5a4d99b2e`.
Phase 59.5 is `closed`: DOC-05's value-only Help and Direct-AI contract is
accepted in Step commit `19957d3c0dcf89f5f61fe0ea42eff690e3b82dda`. Its
mandatory Phase full review found three Current Phase Blockers; the
user-selected raw-identity/encoded-route repair and focused closure re-review
converged with no remaining Current Phase Blocker or Development Candidate.
Its distinct release commit is bound by `phase59.5-clb-doc05a-20260826`.
`HYG-P595-PHASE-001` remains a persisted nonblocking Hygiene item. Phase 59.6
is `closed`: its digest-bound carrier producer/consumer path, exact
detail/usage, bounded MCP, and value-only CAR Review integration are bound by
`phase59.6-clb-doc06-20260826`. `HYG-P596-001` remains a persisted nonblocking
Hygiene item and `DEV-P596-001` remains a separately owned resource-tree API
candidate. Phase 59.7's value-only semantic retrieval, evidence attribution,
and exact CBD handoff are closed after the accepted repair and evidence-only
focused re-review under closure binding `phase59.7-clb-doc07r1-20260827`.
`HYG-P59.7-001` and `DEV-P59.7-001` are persisted separately as nonblocking
follow-ups. Phase 59.8 is closed under
`phase59.8-clb-doc08-20260827`: DOC-08 keeps the public Skill Catalog as
descriptive metadata only and defers actual CAR `SkillBundleManifest`
linkage/lifecycle to CNCF Phase 66, Cozy Phase 24, and launcher work.
`DEV-P598-CANONICAL-CARRIER-001` remains a separate nonblocking carrier-
compatibility candidate. Phase 59.9 is closed under
`phase59.9-clb-doc09-20260827`: its final downstream evidence includes the
separately committed CBD Support `0.5.3-SNAPSHOT` coordinate prerequisite,
representative CAR cache acceptance, and the Cwitter test-process-only
snapshot override. DOC-09 retains the frozen adversarial, disclosure,
no-authority, and operation-mode boundary without beginning its successor.
Phase 59.10 is closed under `phase59.10-clb-doc10-20260827`: its Core
design/specification promotion, cross-repository evidence reconciliation, and
current-document audit are accepted in `7c996b12eabf972aa040f2a86d7c02c49afb9a38`,
`cd493b7c2c5618732e784d0600b46eff85e3dcd3`, and
`15ff1802ef000fe1ab9deb22e85f3ad679eda927`. The mandatory full review found
no Current Phase Blocker, Hygiene, or Development Candidate. DOC-10 is
documentation-only and consumes the accepted DOC-09 behavior evidence; it
does not reopen Phase 58 resource resolution or begin Phase 60. No Phase
59.10 Hygiene or Development Candidate record was accepted.

The expensive reasoning kernels belong only to 59 and 59.1. Every later child
consumes a reviewed predecessor handoff and uses its recorded least-cost
compatible parent profile. No child may redefine Phase 58 identity/resource
resolution or begin Phase 60. The retained pre-split material below is
historical context; current ownership is the child table and each child Phase
document/checklist.

#### Pre-Split Context (Historical)

The retained material below is non-normative historical context. Current
ownership is only the Phase 59 series table and the individual child documents;
it does not activate, reopen, or modify any successor or the closed Phase 58
series.

- Goal:
  - make each logical Component release a one-stop, self-describing execution,
    development, and knowledge package for humans and AI;
  - populate the Phase 58 logical resource space with exact documentation,
    model, Scaladoc, source, and AI knowledge;
  - provide direct Help/manifest retrieval, primary Textus CBD Support
    detail/usage/review integration, and complementary Textus BoK RAG/MCP
    discovery and retrieval; and
  - publish shared CNCF/CML/Cozy/SmartDox framework knowledge primarily
    through SimpleModeling.org, with optional physical distribution as
    framework Documentation Components.
- Selected direction:
  - User Guide and Reference Manual are the standard hand-written manual axes;
  - SmartDox is the canonical hand-written documentation model and admitted
    Markdown is parsed through SmartDox;
  - Scaladoc is included in the logical Component distribution;
  - release source is embedded or carried by a required SourceCode
    SubComponent; restricted access is explicit and omission is not a complete
    Component release profile;
  - Documentation and SourceCode Subcomponents are independently describable
    Component CARs; their payloads are not implicit parent runtime
    dependencies, Componentlets, or separately activated Subsystem members;
  - `OperationMode.Develop` consumes required Documentation only through the admitted explicit Phase 58 policy; the development target's source is used only when admitted, otherwise the exact SourceCode artifact is consumed under access policy; Component domain code remains mode-independent;
  - `OperationMode.Test` uses deterministic explicitly selected local
    resources without implicit remote retrieval, while Demo and Production do
    not automatically mount source;
  - `OperationMode.Production` retains independent primary activation, selects only embedded-primary resources, performs no remote resource selection, and never automatically resolves, mounts, or fetches SourceCode;
  - a manifest-based development context provides manuals, model metadata and
    diagrams, APIs, configuration, examples, source, tests, and provenance to
    AI;
  - Component model resources cover Entity, Powertype, StateMachine, Value,
    Datatype, relationships, class diagrams, and state diagrams;
  - Help advertises one JSON Component knowledge manifest;
  - CBD Support uses attributable Component knowledge for exact detail, usage,
    MCP assistance, comparison, and CAR Review;
  - Textus BoK indexes and retrieves attributable semantic Component knowledge
    and hands exact identity/evidence to CBD Support;
  - the exact Component manifest remains authoritative;
  - Component-specific information ownership remains unchanged by the
    framework documentation distribution design;
  - SimpleModeling.org is the basic public information surface for shared
    framework/toolchain documentation;
  - framework Documentation Components are versioned publication snapshots
    for installed or closed-network use, not Component-specific documentation
    owners;
  - public AI Development Guidance is an explicitly public projection of the
    authoritative `ai-directive`, never its replacement; and
  - public Skill Catalog metadata supports discovery while actual installable
    Skills remain CAR-owned `SkillBundleManifest` resources.
- Initial scope:
  - Component composition, knowledge, and model manifest/resource schemas,
    codecs, paths, identity, authority, provenance, integrity, license, and
    disclosure;
  - manual authoring/lint and HTML/PDF projection decisions;
  - portable Component model generation and deterministic class/state diagrams;
  - Scaladoc generation/package and structured symbol/search index;
  - filtered release-source capture and restricted-source access;
  - normalized SBT managed-source capture plus generator inputs, options,
    identities, digests, and provenance sufficient for later reproduction,
    investigation, and debugging, without packaging transient `target` state;
  - Phase 58 resolver integration with exact logical identity, physical
    provenance, availability, integrity, access, and diagnostics preserved;
  - manifest-based AI development context with bounded disclosure;
  - unified Help, direct AI manifest/resource access, authorization, and
    production visibility;
  - Textus CBD Support manifest/resource admission, exact detail/usage MCP,
    documentation quality review, and source-aware evidence;
  - Textus BoK admission, semantic evidence model, indexing, RAG, read-only
    MCP, stale detection, disclosure enforcement, and CBD handoff;
  - embedded, required-SubComponent, restricted-source,
    production-primary-only, develop-mode, and offline-complete end-to-end
    acceptance;
  - stable framework product/version/document/section identities shared by
    SimpleModeling.org, Help links, MCP/RAG evidence, and optional framework
    Documentation Components;
  - `/help/system` and `/man/system` framework-documentation resolution plus
    explicit CML/Cozy developer/toolchain navigation;
  - online-only, installed framework Documentation Component, and offline
    Documentation Hub acceptance;
  - public Directive rule identity, version, authority, visibility, source
    digest, redaction, and general-public guide projection;
  - public Skill metadata/catalog identity, owner, trigger, requirements,
    permissions, side effects, installation reference, visibility, and digest;
    and
  - Help plus Textus BoK read-only discovery for public AI guidance and Skill
    metadata.
- Boundary:
  - no Maven documentation classifier is the primary Component documentation
    contract;
  - documentation metadata grants no Operation authority or MCP readiness;
  - CBD Support remains independently usable without BoK and does not replace
    exact evidence with semantic similarity;
  - Textus BoK does not publish mutation/execution Operations through the
    retrieval surface, replace CBD detail/usage ownership, or invent
    unsupported capability/compatibility claims;
  - restricted source is not indexed or returned without authorization;
  - Phase 58 production/development resource policy remains authoritative and
    does not expose `OperationMode` to Component domain APIs;
  - runtime Help requires no compiler, renderer, PDF, or embedding toolchain;
  - framework Documentation Component absence never blocks Component startup
    or changes Component-specific Help/manual resolution;
  - framework RAG uses structured publication knowledge when available rather
    than HTML scraping, and never uses `latest` as evidence identity;
  - public guidance cannot override the mounted directive, and Skill metadata
    cannot install, activate, execute, configure, or grant authority to a
    Skill;
  - raw restricted Directive/Skill content, credentials, approvals, and
    provider configuration are not published;
  - Skill installation remains under `SkillBundleManifest`, Cozy, Launcher,
    and Codex ownership; and
  - current verified design/specification overrides working notes at phase
    closure.
- Documentation closure rule:
  - working decisions live in notes only during implementation;
  - verified architecture and normative behavior are promoted to
    `docs/design` and `docs/spec`;
  - the implementation note is marked historical and explicitly overridden by
    final design/specification;
  - journal remains chronological history; and
  - Phase 59 cannot close while the latest contract exists only in notes,
    journal, phase documents, implementation, or tests.
- Planning references:
  - `docs/phase/phase-59.md` through `docs/phase/phase-59.10.md`;
  - the matching Phase 59 child checklists;
  - `docs/journal/2026/07/2026-07-25-component-documentation-and-ai-knowledge-package-consideration.md`;
  - `docs/journal/2026/07/2026-07-31-phase-56-component-subcomponent-development-composition.md`; and
  - `docs/notes/component-documentation-knowledge-package-implementation.md`.

#### Phase 60 Series - Component Admin and Documentation Visibility

On 2026-08-28, user decision `D-P60-SPLIT-001` split the formerly 40--55-hour
Phase 60 into sequential, independently closable units. Phase 60 retains the
ADM-01 expensive reasoning kernel; each child consumes the accepted predecessor
handoff and does not rediscover Phase 55 configuration, Phase 58 resources, or
Phase 59 knowledge/model contracts.

| Phase | Goal | Dependency |
| --- | --- | --- |
| [60](../phase/phase-60.md) | ADM-01 inventory, identity/no-scan/authority boundary, and failing-first acceptance freeze. | Phase 59.10 |
| [60.1](../phase/phase-60.1.md) | ADM-02 versioned Component Admin identity and view model. | Phase 60 |
| [60.2](../phase/phase-60.2.md) | ADM-03 configuration provenance and resolved composition visibility. | Phase 60.1 |
| [60.3](../phase/phase-60.3.md) | ADM-04 Component contract and model visibility. | Phase 60.2 |
| [60.4](../phase/phase-60.4.md) | ADM-05 runtime/datastore visibility and direct Admin Entity-ID equality. | Phase 60.3 |
| [60.5](../phase/phase-60.5.md) | ADM-06 manifest-backed documentation navigation. | Phase 60.4 |
| [60.6](../phase/phase-60.6.md) | ADM-07 authorized management. | Phase 60.5 |
| [60.7](../phase/phase-60.7.md) | ADM-08 Web/HTTP/CLI/machine surface and security acceptance. | Phase 60.6 |
| [60.8](../phase/phase-60.8.md) | ADM-09 canonical documentation and Phase 60 series closure. | Phase 60.7 |

Phase 60 is closed under `phase60-clb-adm01-20260828`. Its reviewed ADM-01
inventory and failing-first contract were committed in
`435890835eda99c48c6524e6e7a325e94f7b3c4b`; the mandatory Phase full review
found no Current Phase Blocker. This is a documentation-only closure with no
Phase program-change repository requiring an SBT full suite. `HYG-P60-001`
reconciles the phase index's obsolete active/current entries and is resolved in
the Phase 60 Hygiene follow-up journal. Phase 60.1 delivers the ADM-02
versioned Component Admin identity and view model and is closed under
`phase60.1-clb-adm02-20260828`. Phase 60.2 delivers the reviewed ADM-03
typed-configuration provenance and already-resolved composition projection and
is closed under `phase60.2-clb-adm03-20260828`. Phase 60.3 delivers the
reviewed package-private, value-only `ComponentAdminContractModelProjection`
over the Phase 59 consumer contract and is closed under
`phase60.3-clb-adm04-20260828` after its bounded repair cycle and final full
suite. Phase 60.4 delivers the reviewed package-private, value-only
`ComponentAdminRuntimeDatastoreProjection` with exact identity binding,
runtime/datastore provenance, Entity-ID collection equality, and instance
isolation. It is closed under `phase60.4-clb-adm05-20260828` after its bounded
repair cycle and final full suite. Phase 60.5 delivers the reviewed
package-private, value-only `ComponentAdminDocumentationNavigationProjection`,
linking exact manifest-backed documentation evidence to the existing Human Help
routes without resolution, scanning, generation, content access, or Help
ownership duplication. It is closed under `phase60.5-clb-adm06-20260828`
after its bounded repair cycle and final full suite. Phase 60.6 delivers the
reviewed package-private, value-only `ComponentAdminAuthorizedManagement`
catalog, with a finite exact Component-owned management selector set, current
stored-operation authorization before availability/lifecycle/replay decisions,
exact runtime identity and lifecycle evidence, validated action input,
attributable audit, and deterministic outcomes. It is closed under
`phase60.6-clb-adm07-20260828` after its bounded repair cycle and final full
suite. `HYG-BASELINE-001` remains a separately owned resolver-header hygiene
follow-up. Phase 60.7 delivers the reviewed package-private, value-only
`ComponentAdminSurfaceSecurity` projection of the exact validated Admin view
through Web, HTTP, CLI, and machine descriptors. It retains metadata-only
documentation disclosure only for exact existing Human Help navigation,
requires an exact Active authorized-management target before display
eligibility, and limits component pages to declared canonical routes with
deterministic absence for aliases and reserved dispatcher names. It is closed
under `phase60.7-clb-adm08-20260828` after one bounded repair cycle, final full
suite, independent full review, and focused closure re-review.
`HYG-P607-001` remains a separately owned hygiene follow-up. Phase 60.8
promoted the canonical Component Admin design/specification in
`9da0170942b7506ca3879c82d8259798ade5efdd`, corrected `CB-ADM09-001`, and
passed focused re-review plus the mandatory independent full Phase review.
It is a documentation-only Phase with no program change repository, so final
release validation is static and no SBT full suite is required. It admitted no
Hygiene or Development Candidate record. The Phase 60 series is closed under
`phase60.8-clb-adm09-20260828`. On 2026-08-30, user decision
`D-P61-SPLIT-001` split the oversized Phase 61 migration: IC-01 remains
complete history; Phase 61 owns IC-02 and Phases 61.1 through 61.6 own IC-03
through IC-08 sequentially.

#### Phase 61 Series - Information CML Runtime Canonicalization

The pre-split estimate for IC-02 through IC-08 was 48--59 hours. The split
adds Phase, handoff, validation, review, and commit overhead, but makes each
delivery unit independently closable in the preferred 4--8 hour band.

| Phase | Goal | Dependency |
| --- | --- | --- |
| [61](../phase/phase-61.md) | Closed: IC-02 canonical CML and generator contract. | Phase 60.8 |
| [61.1](../phase/phase-61.1.md) | Closed: IC-03 generated Information type adoption. | Phase 61 |
| [61.2](../phase/phase-61.2.md) | Closed: IC-04 InformationSpace Entity persistence and OCC. | Phase 61.1 |
| [61.3](../phase/phase-61.3.md) | Closed: IC-05 curation and Knowledge lifecycle parity. | Phase 61.2 |
| [61.4](../phase/phase-61.4.md) | Closed: IC-06 canonical Information access-surface projections. | Phase 61.3 |
| [61.5](../phase/phase-61.5.md) | Closed: IC-07A persisted-state migration admission. | Phase 61.4 |
| [61.5.1](../phase/phase-61.5.1.md) | Closed with qualified IC-07B development-coordinate, representative-consumer, configuration, SAR-binding, and static packaged-boundary evidence; broad runtime outcomes are not claimed. | Phase 61.5 |
| [61.6](../phase/phase-61.6.md) | Closed: IC-08 duplicate removal and canonical closure after final CNCF, Textus Knowledge Editor, and Textus SIE full-suite evidence. | Phase 61.5.1 |

Phase 61 produced the accepted CML/generator handoff and is closed under
`phase61-clb-ic02-20260831`. Its mandatory full review found the Phase 62
entry-rule discrepancy `CPB-61-001`; the bounded planning correction and
focused re-review resolved it without changing the IC-02 source/test delta.
Phase 61.1 closed IC-03 under `phase61.1-clb-ic03-20260831`: the runtime now
uses the generated Information Entity/value/powertype family with bounded
compatibility adapters, creation provenance remains intact on mutation, and
E1/E2 expose IC-03 traceability. It records `HYG-61.1-RR1-002` as a separate
InformationSpace source-size follow-up. Phase 61.2 closes IC-04 under
`phase61.2-clb-ic04-20260831`: InformationSpace uses the component-owned
EntityStore/UnitOfWork/revision path, stale writes remain atomic, and persisted
restart, rollback, post-clear cache, and canonical ordering contracts are
accepted. Every later Phase consumes its predecessor's accepted contract; no
child restarts an earlier identity, lifecycle, persistence, projection, or
migration decision.

Phase 61.3 closes IC-05 under `phase61.3-clb-ic05-20260901`: Information
curation, Tag binding, provider-failure preservation, publication, conflict,
and Knowledge materialization retain their Phase 26/27 behavior on the
generated revision-aware Entity. Lifecycle-changing operations and editor
action availability now use the canonical generated lifecycle; both focused
closure reviews passed. `HYG-P61.3-001` and `HYG-61.3-RR-001` remain separate
nonblocking maintainability follow-ups, while the existing
`HYG-61.1-RR1-002` continues to own InformationSpace source-size debt. Phase
61.4 closes IC-06 under `phase61.4-clb-ic06-20260901`: protected DSL and
editor projections now consume the canonical Entity, while the existing System
Admin Information HTTP/Web surface provides the only applicable transport
projection. Help, generic HTTP JSON/YAML/XML/Form, schema, OpenAPI, and MCP
have no Information seam and are explicitly inapplicable. Sanitized output,
structured stale-write metadata, and authorization isolation are accepted by
the focused closure review. Phase 61.5 is closed with accepted IC-07A
persisted-state migration admission. On 2026-09-01, approved decision
`D-P61.5-IC07B-SPLIT-001` inserted Phase 61.5.1 between Phases 61.5 and 61.6:
it owns every unfinished IC-07B downstream runtime-coordinate, generated
dependency-identity, packaged CAR/catalog, and consumer-acceptance outcome.
This dated correction preserves the historical Phase 61 split record. Phase
61.5.1 subsequently closed on 2026-09-03 under
`P61.5.1-DEC-QUALIFIED-CLOSE-001`: recorded focused/Step evidence is accepted,
final Phase-wide full validation is explicitly waived, and broad profile,
multi-CAR runtime, and end-to-end outcomes are not claimed. Phase 61.6
consumed only that qualified handoff and is closed: canonical model
implementation, downstream coordinate alignment, design/specification
promotion, mandatory full review, and the CNCF, Textus Knowledge Editor, and
Textus SIE final full-suite matrix are accepted. The separately owned
CAR-runtime follow-up remains outside the closed Phase. Phase 62 is eligible
but is not started by this closure.

Planning references:
- `docs/phase/phase-60.md` through `docs/phase/phase-60.8.md`;
- their matching checklists;
- `docs/notes/component-admin-documentation-visibility-implementation.md`; and
- `docs/journal/2026/07/2026-07-31-phase-58-component-admin-documentation-visibility-planning.md`.

### 9.43 REST and Web Form Transport Idempotency
Future development item after Phase 50 establishes the Entity revision and
OCC foundation.

- Goal:
  - prevent duplicate execution caused by REST request replay and Web Form
    resubmission at their respective transport boundaries;
  - keep ordinary application operations independent from transport
    idempotency metadata; and
  - make duplicate handling deterministic without treating Entity revision or
    state equality as a request identity.
- Selected direction:
  - REST mutation routes accept a standard idempotency key through framework
    metadata, scoped by authenticated principal, route/operation, and
    deployment policy;
  - the REST adapter records a normalized request fingerprint, execution
    state, and replayable response reference, returns the prior result for an
    identical completed request, and rejects reuse of one key with different
    input;
  - generated Web Forms issue a one-time submission token scoped by
    authenticated user/session, form, and intended operation;
  - the Web Form adapter consumes the token once, uses Post/Redirect/Get where
    applicable, returns the recorded result or redirect for an identical
    resubmission, and rejects token reuse with different form input;
  - authentication, authorization, route resolution, and tenant/security
    context remain effective for every request; an idempotency record never
    exposes another principal's result;
  - idempotency metadata remains framework/transport metadata and is not
    decoded as an application operation parameter;
  - `Conclusion` provides structured invalid-key, conflicting-reuse,
    in-progress, expired-token, and unavailable-store failures; and
  - observability records first execution, duplicate replay, conflicting
    reuse, expiry, and storage failure without recording confidential request
    content.
- Initial scope:
  - common idempotency record/store SPI and retention policy;
  - REST `Idempotency-Key` admission, request fingerprinting, in-progress
    coordination, completed-result replay, and deterministic conflict;
  - generated Web Form submission-token generation, hidden framework field,
    one-time consumption, result/redirect replay, and Post/Redirect/Get
    integration;
  - bounded payload/result persistence and explicit handling when a response
    cannot be replayed;
  - runtime configuration, diagnostics, metrics, cleanup, and restart-safe
    provider evidence; and
  - executable specifications covering concurrent duplicates, retries after
    ambiguous transport failure, token expiry, authorization isolation, and
    application operations with external side effects.
- Boundary:
  - Entity revision remains the optimistic-concurrency mechanism and is not an
    idempotency key;
  - Phase 50 `WriteIfChanged` remains authoritative single-Entity state
    deduplication and does not replace transport request deduplication;
  - the core Entity mutation default remains `AlwaysWrite`;
  - REST and Web Form use different transport bindings over a common
    idempotency runtime rather than sharing one wire token contract;
  - ordinary CLI, internal DSL, Event, and Job execution do not become
    idempotent implicitly; and
  - cross-service exactly-once delivery is not claimed without an explicit
    transactional outbox/inbox or provider-level guarantee.
- First implementation direction:
  - implement the common record/store semantics and REST route integration
    first;
  - add generated Web Form token and Post/Redirect/Get integration on the same
    runtime;
  - promote verified behavior to design/specification before declaring either
    transport binding complete; and
  - schedule this item as an independent phase rather than expanding Phase 50.

Alignment with Phases 63-65:

- Phase 63 transition-occurrence identity and Phase 64 Workflow trigger/step
  idempotency are internal execution identities, not REST or Web Form request
  keys.
- Phase 65 evaluates contracts when an Operation actually executes; a
  transport replay that returns a previously recorded result does not execute
  the Operation or re-evaluate its contracts.
- The transport record/store, fingerprint, token, response replay, and
  retention work remains owned by this candidate.

### 9.44 Information CML Runtime Canonicalization
The Phase 60 series closed in Phase 60.8. Phase 61 is closed with IC-01 and
IC-02 complete; Phases 61.1 through 61.6 sequentially own the planned IC-03
through IC-08 work.

- Historical basis:
  - Phase 27 added `src/main/cozy/information.cml` and adopted selected
    generated powertypes and values, but InformationSpace continued to use a
    parallel hand-written Information case class and duplicated value shapes;
  - Phase 50 proved the generated Information `SimpleEntity` output/input
    revision contract but did not move the operational runtime to that
    generated Entity; and
  - Phase 61 completes that runtime cutover rather than moving CNCF
    Information into `simplemodeling-model`.
- Goal:
  - make the Information CML generated Entity/value/lifecycle family the one
    canonical CNCF Information runtime model;
  - preserve InformationSpace as the component-owned editable curation and
    authorization boundary;
  - use the standard CNCF Entity repository, UnitOfWork, managed revision, and
    OCC mechanisms for Information persistence; and
  - remove the hand-written/generated model split without changing
    InformationSpace/KnowledgeSpace responsibilities.
- Selected direction:
  - `src/main/cozy/information.cml` remains the canonical CNCF model source;
  - generated `org.goldenport.cncf.information.entity.Information` becomes the
    operational and persistence representation;
  - generated CML values and powertypes replace duplicated hand-written
    shapes;
  - CML lifecycle declarations provide executable transition evidence, with
    simple-modeler/Cozy generation completed where current output is
    insufficient;
  - bounded compatibility aliases/adapters may exist during migration but do
    not define a second canonical model;
  - Information-specific capabilities remain the public authorization
    boundary while Entity revision/permissions enforce storage/runtime
    behavior; and
  - `simplemodeling-model` retains only generic Entity and common-value
    responsibilities.
- Initial scope:
  - complete inventory and failing-first acceptance for every hand-written and
    generated type and downstream reference;
  - canonical CML/generated Entity, nested value, powertype, input, view,
    schema, codec, and lifecycle contracts;
  - InformationSpace migration to generated types and standard Entity
    repository/OCC behavior;
  - validation, resolution, confirmation, rejection, publication, conflict,
    Tag, and Knowledge materialization parity;
  - protected Behavior DSL, CallTree, Help, HTTP/Web, schema, OpenAPI, MCP, and
    editor projection migration;
  - persisted-state migration with deterministic incompatibility diagnostics;
  - Textus Knowledge Editor, Textus SIE, and representative domain acceptance;
    and
  - removal of hand-written duplicates followed by full regression and
    canonical design/specification closure.
- Boundary:
  - no CNCF Information, Knowledge, Job, provider, or runtime dependency moves
    into `simplemodeling-model`;
  - KnowledgeSpace remains non-editable and distinct from InformationSpace;
  - Information, Entity, RDF, external, Tag, and Knowledge identities remain
    distinct;
  - application inputs cannot set managed revision;
  - provider payloads remain behind provider/SPI boundaries;
  - no parallel Information persistence kernel is retained beside the
    standard Entity repository;
  - no two public canonical Information models remain after compatibility
    closure; and
  - unrelated CML Entity or generator redesign remains outside Phase 61.
- Acceptance:
  - InformationSpace and every operational/projection/downstream path use the
    generated canonical Information Entity;
  - every effective mutation advances revision and stale mutation fails
    atomically without partial curation, Tag, publication, or Knowledge
    effects;
  - lifecycle transitions match the CML contract;
  - Phase 26/27 behavior, authorization, evidence, provenance, and provider
    boundaries remain compatible;
  - supported persisted Information is migrated or rejected explicitly
    without silent loss; and
  - final design/specification and Executable Specifications identify exactly
    one canonical runtime model.
- Planning references:
  - `docs/phase/phase-61.md`;
  - `docs/phase/phase-61-checklist.md`;
  - `docs/phase/phase-27-checklist.md`;
  - `docs/phase/phase-50.md`;
  - `src/main/cozy/information.cml`; and
  - `docs/journal/2026/05/knowledge-import-information-space-working-model.md`.

### 9.45 CNCF-Cozy CML Generation Version Alignment
Completed in Phase 51 after Phase 50 closure. The canonical completion record
is section 8.30; this item retains the detailed historical acceptance evidence.

- Historical basis:
  - CNCF `build.sbt` selects a CNCF artifact version and a Cozy generator
    version independently for Information CML generation;
  - Cozy already models exact `build.cozyVersion`, exact CNCF compile
    dependency, independent `packaging.car.runtime.cncf` compatibility, and
    CNCF runtime-descriptor validation; and
  - these mechanisms are not yet one explicit end-to-end generation contract,
    so a CNCF build can select versions without published compatibility
    evidence or complete provenance.
- Goal:
  - make the CNCF target and Cozy generator used for CML generation explicit,
    reproducible, and verified;
  - replace Phase 50's current-release logical-name-only collection validation
    with an exact Collection Identity contract shared by generated code and the
    CNCF Entity runtime;
  - establish a CNCF-owned persisted-value projection used by generated
    `EntityPersistent.fromStoreRecord`, including nominal String values whose
    JSON object text is exposed by a datastore as a `Record`;
  - align CNCF build and Cozy project metadata without conflating build-time
    generation compatibility with runtime compatibility;
  - reject unsupported or contradictory build inputs at their owning boundary;
    and
  - preserve enough provenance to reproduce and audit generated artifacts.
- Selected direction:
  - each generation resolves one exact CNCF target and one exact Cozy
    generator coordinate;
  - generated Entity, custom codec, and raw `Record` persistence paths must
    receive or preserve exact collection ownership without runtime type
    exceptions, second-decode repair, or same-name inference;
  - ordinary `fromRecord`/`ValueReader` decoding remains separate from
    persistence-specific `fromStoreRecord` projection;
  - Cozy/SimpleModeler generation calls the CNCF persisted-value projection
    rather than embedding datastore normalization policy in each generated
    value reader;
  - the preceding release may use a narrowly scoped nominal String
    compatibility fallback, but Phase 51 removes it after the CNCF API and
    generated migration are verified;
  - supported generation compatibility is an explicit tested pair or bounded
    set and is never inferred from numeric version equality;
  - CNCF build passes its target version and matching runtime descriptor
    through Cozy's existing CLI/bridge contract;
  - `build.cozyVersion` remains the exact build-time generator coordinate;
  - the CAR CNCF compile dependency remains the exact target used by generated
    source;
  - `packaging.car.runtime.cncf` remains the independent runtime compatibility
    range and tested set;
  - package, integrated CAR lint/Review, and publication reuse one unmerged
    project-only compatibility decision, while resolved-JAR identity remains
    package-only evidence;
  - generation provenance records CNCF target, descriptor digest, Cozy and
    backend versions, CML digest, and generated-output digest;
  - development SNAPSHOT coordinates require explicit admission and
    diagnostics; released builds use immutable released coordinates; and
  - runtime activation validates CNCF runtime/ABI compatibility without
    requiring Cozy or treating generator provenance as a runtime dependency.
- Initial scope:
  - inventory every version source in CNCF build, Cozy CLI/bridge, scaffold,
    CAR metadata, packaging, review, publication, and runtime admission;
  - define compatibility authority, precedence, lifecycle, and diagnostics;
  - integrate exact Cozy and CNCF target selection into CNCF CML generation;
  - complete target/descriptor and supported-pair validation in Cozy;
  - implement and specify persisted scalar store projection in CNCF and migrate
    generated `EntityPersistent.fromStoreRecord` code to it;
  - validate ArtScene notification metadata JSON round-trip and post-commit
    EntitySpace projection without application-local encoding workarounds;
  - emit deterministic version and digest provenance;
  - reconcile CAR build, compile, and runtime compatibility metadata;
  - validate SNAPSHOT and release workflows; and
  - close through full CNCF, Cozy, representative CAR, and downstream
    validation plus canonical design/specification.
- Boundary:
  - CNCF and Cozy retain independent version sequences;
  - equal numeric versions neither are required nor prove compatibility;
  - Cozy remains a build-time generator and is not a CAR runtime dependency;
  - generator compatibility does not replace CNCF runtime/ABI compatibility;
  - Information canonicalization remains Phase 61 work;
  - CML semantic redesign and unrelated generator output remain outside Phase
    51;
  - arbitrary business/API Records are not reinterpreted as persisted scalar
    strings by the ordinary `ValueReader` path; and
  - existing build and project metadata is extended or reconciled rather than
    duplicated by a competing version source.
- Acceptance:
  - clean and incremental generation resolve the same exact CNCF target and
    Cozy generator without ambient selection;
  - missing, unsupported, contradictory, descriptor identity-mismatched, and
    descriptor byte/digest-tampered inputs fail deterministically at their
    owning later stage before compilation or packaging;
  - generated and packaged output contains reproducible version and digest
    provenance;
  - CAR build, review, publication, and runtime admission apply their distinct
    version contracts consistently;
  - a compatible CAR runs without Cozy installed and an incompatible CNCF
    runtime fails independently of Cozy provenance; and
  - persisted nominal String JSON-object values round-trip through the
    CNCF-owned store projection, generated code uses that API, and the temporary
    generator fallback is removed; and
  - final design/specification and Executable Specifications identify one
    authoritative generation-version contract.
- CV-08 implementation evidence:
  - cold CNCF Information generation is stable across 25 generated Scala files
    and provenance;
  - focused CNCF and Cozy gates pass 14 and 76 scenarios respectively;
  - sbt-cozy scripted CAR publication and review evidence pass from a fixture
    with exact development coordinates;
  - ArtScene regenerates, packages, locally publishes, and passes 15 focused
    downstream scenarios; and
  - pre-manifest dependency CARs remain rejected until their owning projects
    publish new runtime evidence rather than receiving a Phase 51 bypass; and
  - an isolated maintained ArtScene smoke explicitly activates four
    strict-manifest Phase 51 CARs and passes real standalone seed, definition,
    review-persistence, registration, and update-report behavior; and
  - the subsequent review fix confines packaged isolation to explicit
    provider-CAR mode, restores ordinary repository discovery otherwise, and
    rejects smoke-only configuration that omits its provider directory; and
  - the final review fix restores explicit non-destructive cleanup preview,
    clarifies the isolated child-JVM home exception, preserves exact owner
    identity through ArtScene raw persistence, and passes the complete
    four-CAR cleanup/restart/Web/REST/export/restore path; and
  - the latest accumulator review fix rejects missing or malformed raw
    physical IDs before restoration, preserves an already-canonical
    `EntityId`, limits scalar parsing to the owned persistence adapter,
    separates the executable behavior boundaries, and passes 6 focused
    scenarios plus `Test/compile`, CAR lint, and the rebuilt complete four-CAR
    path; and
  - the following correction preserves typed same-name foreign owners, repairs
    missing action and responsibility boundaries, and completes the 82-file
    compliance ledger with a stable 14-scenario gate; and
  - the latest review fix reconciles the ArtScene ledger and canonical phase
    summaries with that correction, isolates UnitOfWork restoration, service
    scalar ingress, automatic delivery, physical scalar projection, and repeat
    dispatch as separate executable contracts, and passes the expanded
    17-scenario identity/lifecycle/assembly gate plus `Test/compile`; normal CAR
    lint remains failure-free with only the recorded development warnings; and
  - the latest correction removes EntitySpace canonicalization from the
    UnitOfWork action example, restores SP-01's checklist-derived `CLOSED`
    state, normalizes all ten Stage Status blocks to the mandatory stable
    status/update-rule schema, and passes the same 17-scenario gate plus
    `Test/compile`; normal CAR lint remains failure-free with only the recorded
    development warnings; and
  - the clean accumulator RE_REVIEW entered the final release gate.
    `simplemodeling-model` passed its full suite and local development
    publication; a stale SimpleModeler pre-projection expectation then failed,
    was corrected in its owning specification only, passed all 7 scenarios
    plus `Test/compile`, and completed its scoped REVIEW, REVIEW_FIX, and clean
    RE_REVIEW. The following full-gate attempt passed `simple-modeler` and
    `publishLocal`, then Cozy exposed two stale bridge publication fixtures
    after 737 of 739 tests succeeded. The fixtures now build admitted
    development CARs and assert the SNAPSHOT archive/no-release-catalog
    contract; all 13 bridge scenarios plus `Test/compile` passed, followed by
    scoped REVIEW and clean RE_REVIEW. The next final-gate attempt passed and
    locally published the model/modeler upstreams, then CNCF's deterministic
    generation passed but its full suite failed 23 of 2,611 tests across ten
    suites. Independent Cozy and sbt-cozy full suites passed 739 and 123 tests
    and were locally published; ArtScene remained gated on CNCF, and no commit
    was created. CNCF PHASE_TEST_FIX and its scoped clean RE_REVIEW are now
    complete; fresh preserved-tree validation and release commits remain the
    Phase 51 closure gate.
  - The next fresh gate passed and locally published all five upstream
    repositories with unchanged staged identities. ArtScene normal CAR lint
    had no `FAIL` and its CAR built, but its full suite passed 388 of 389
    tests before `ArtSceneFacilitySubscriptionSpec` failed at line 55.
    ArtScene publication and all release commits were withheld. The next
    correction and review scope is only that latest ArtScene failure.
  - The ArtScene-only correction now canonicalizes the raw subscription lookup
    id and supplies the resolved aggregate's authoritative id to the generated
    update command. Its focused 5-scenario suite and `Test/compile` passed,
    followed by scoped REVIEW and clean RE_REVIEW. The fresh ArtScene full
    gate and final release evidence/commits remain.
  - The final affected-repository gate built and locally published the ArtScene
    CAR and passed all 389 tests across 41 suites. Together with the unchanged
    upstream full-suite and local-publication evidence, every Phase 51
    generation, compatibility, provenance, runtime, downstream, review,
    documentation, and release-commit gate passes.
- Planning references:
  - `docs/phase/phase-51.md`;
  - `docs/phase/phase-51-checklist.md`;
  - `build.sbt`;
  - `../cozy/docs/design/car-project-metadata-ownership.md`; and
  - `../cozy/docs/spec/car-project-scaffold.md`.

### 9.46 Web Session CSRF Unification
Planned for Phase 62 after the Phase 61 series closes in Phase 61.6.

- Historical basis:
  - CNCF already protects normal Form and `/form-api` POST execution with a
    stateless session-bound CSRF token;
  - component JavaScript can call `/form-api` or Web-facing REST directly but
    lacks one canonical framework helper and token-header contract; and
  - REST serves two security audiences: browser Web clients using automatic
    session cookies and external clients using explicit non-cookie identity.
- Goal:
  - apply one CNCF-owned CSRF mechanism to every unsafe Web-session request;
  - align `/form-api`, Web-facing REST, Static Web/SPA JavaScript, diagnostics,
    and component developer guidance; and
  - keep external REST authentication and gateway policy distinct without
    weakening ordinary Operation authorization.
- Selected direction:
  - CSRF policy follows the effective ingress authentication profile rather
    than the route family;
  - unsafe requests authenticated by a CNCF Web session require a token;
  - safe requests remain token-free;
  - HTML forms retain the admitted `csrf` field while JavaScript uses one
  canonical CNCF token header and framework-owned helper;
  - Form API owns Web input definition and optional admission validation,
    REST v1 owns canonical JSON Operation execution, and `/form` owns
    browser-native HTML/PRG execution;
  - direct Form API execution POST remains a protected compatibility path and
    is not the target for new browser integrations;
  - explicit Bearer/OAuth/service-account/mTLS external REST does not require
    CSRF, but mixed credentials cannot silently downgrade to a weaker profile;
  - token verification precedes Operation dispatch and never replaces
    authentication, authorization, validation, idempotency, CORS, CSP, XSS,
    quota, or replay controls; and
  - token values never enter logs, CallTree, metrics, audit payloads, URLs,
    errors, or demo manifests.
- Initial scope:
  - inventory and failing-first ingress/security acceptance;
  - explicit Web-session/external/internal security profile resolution;
  - common issue/projection/extraction/verification/failure mechanism;
  - `/form-api` and Web REST adoption;
  - CNCF-owned browser facade with distinct form-definition, form-validation,
    and Operation-execution responsibilities;
  - CNCF-owned representative Static Web component and real HTTP acceptance,
    independent of an ArtScene checkout or phase state;
  - structured diagnostics, audit, and non-leakage evidence; and
  - post-verification promotion of exact parameter and behavior contracts to
    `docs/spec` and `docs/design`.
- Deferred scope:
  - full OAuth/OIDC, mTLS, API gateway, developer portal, or broad CORS
    productization;
  - replacing authorization, idempotency, rate limiting, CSP, or XSS defenses;
  - application-owned token generation or verification; and
  - ArtScene-specific interaction lifecycle and post-baseline reusable client
    extensions, which are evaluated through Phase 62.1 after Phase 62 closes.
- Planning references:
  - `docs/phase/phase-62.md`;
  - `docs/phase/phase-62-checklist.md`;
  - `docs/notes/web-session-csrf-unification-implementation.md`; and
  - `docs/journal/2026/07/2026-07-26-web-session-csrf-boundary.md`.

### 9.46.1 ArtScene-driven Progressive Static Web Client Integration
Planned for Phase 62.1 after Phase 62 closes. ArtScene Phase 13 is the driver.

- Historical basis:
  - Phase 62 establishes a complete CNCF-owned Web-session CSRF and browser
    request baseline and closes without depending on a downstream application;
  - ArtScene already has bounded Timeline, List, review, and follow enhancement
    paths that can exercise the baseline as a real full application; and
  - the previous ArtScene plan mixed server-rendered Textus widgets,
    application-local enhancement, and the deferred Island Runtime.
- Goal:
  - start ArtScene Phase 13 only after Phase 62 closes and a consumable CNCF
    artifact is available;
  - use the ArtScene consumer trial to find reproducible browser-client gaps;
  - promote only domain-neutral request, decoding, error, cancellation, and
    packaging capabilities into CNCF; and
  - close producer/consumer compatibility without reopening Phase 62.
- Selected direction:
  - a failed Phase 62 promise is a maintenance defect, not new Phase 62.1
    scope;
  - CNCF owns same-origin request security, Form API Web input adaptation, REST
    v1 Operation execution, structured response/error decoding, and stable
    browser-client contracts;
  - CAR-only execution creates an implicit SAR whose default application Web
    surface comes from the root/Primary CAR; dependency CAR Web apps remain
    component-owned support routes and enter visible application composition
    only through explicit SAR opt-in;
  - dependency participation distinguishes non-navigable `support` from
    `visible` composition, so UserAccount can serve authentication flows without
    appearing as application UI while UserNotification is visible only when
    selected;
  - `apps[].entry: true` is deprecated but retained as bounded compatibility
    input until the replacement contract and migration evidence are complete;
    dependency-local entry flags never override the implicit-SAR root;
  - new ArtScene query/command flows execute through REST v1; Form API is used
    only for dynamic definition or optional Web input admission validation;
  - direct Form API execution POST remains compatibility-only;
  - ArtScene owns DOM rendering, busy/focus/history behavior,
    latest-request-wins coordination, application messages, and domain policy;
  - mandatory reusable gaps close in Phase 62.1 before ArtScene Phase 13;
    optional candidates may move to a named future owner; and
  - strategy item 9.21 retains island registry, props, lifecycle, loader, and
    reusable JavaScript component runtime ownership.
- Initial scope:
  - Phase 62 artifact/API handoff and a closed gap-classification vocabulary;
  - ArtScene Timeline/List/review/follow consumer trial;
  - bounded generic request, cancellation, response/error, and asset extensions
    admitted by executable evidence;
  - implicit-SAR root Web selection plus explicit dependency `support`/`visible`
    participation, with development and packaged multi-CAR acceptance;
  - CNCF fixture plus ArtScene development/packaged producer-consumer
    acceptance; and
  - real browser fallback, race, security rejection, recovery, navigation, and
    non-leakage evidence.
- Deferred scope:
  - ArtScene presentation or business transitions;
  - SPA/client-router/state-store behavior;
  - full Island Architecture Runtime; and
  - StateMachine, Workflow, and executable DbC, whose Phases 63-65 remain an
    independent sequence after Phase 62.
- Planning references:
  - `docs/phase/phase-62.1.md`;
  - `docs/phase/phase-62.1-checklist.md`;
  - `docs/notes/artscene-driven-progressive-static-web-client-integration-provisional-specification.md`;
  - `docs/journal/2026/08/2026-08-12-form-api-rest-web-boundary.md`;
    and
  - `docs/journal/2026/08/2026-08-12-artscene-driven-progressive-static-web-integration.md`.

### 9.47 Exact Entity ID Serialization and Collection Identity
Completed in Phase 52.

- Historical basis:
  - the current `EntityId.value` is a datastore-local scalar that retains the
    Entity operational namespace and logical collection name but omits the
    independent exact `EntityCollectionId` namespace;
  - `EntityId.parse` consequently constructs a synthetic collection from the
    Entity-local `major` and `minor`;
  - Phase 51 safely compensated by restoring the runtime-selected exact owner
    through `EntityStoreDecodeContext`; and
  - direct store, Admin, Association, loader, reference-attribute, cache, and
    lock paths remain vulnerable whenever that compensation boundary is
    bypassed or insufficient.
- Goal:
  - make canonical Entity ID serialization complete and independently
    reversible;
  - make the exact collection carried by the Entity ID authoritative for
    routing and identity consumers;
  - persist primary and referenced Entity IDs in the same complete canonical
    form; and
  - remove synthetic reconstruction, context rebinding, name-only collection
    mapping, and other compensation logic.
- Selected direction:
  - `EntityCollectionId` and `EntityId` each have one deterministic, versioned,
    lossless canonical String representation;
  - `EntityId.parse(EntityId.serialize(id)) == id` without EntitySpace,
    datastore, registration, application metadata, or decode context;
  - `EntityId.value` is the complete canonical identity;
  - datastore collection, datastore entry key, and stored `id` value all use
    and validate the same exact Entity identity;
  - EntityId-valued attributes and Association targets retain their exact
    target collections in their own Strings;
  - application code treats the encoding as opaque; and
  - equality, hashing, UnitOfWork, caches, locks, revision, authorization, and
    observability use exact parsed identity.
- Clean-break policy:
  - old incomplete scalar IDs and records are unsupported;
  - there is no compatibility parser, legacy binding, dual-format read,
    migration, read repair, or mixed-version operation;
  - core CNCF/SimpleModeling repositories adopt the new contract together;
  - CAR repositories are not Phase 52 closure gates; and
  - when a CAR incompatibility is found, that CAR is corrected to the exact
    canonical contract without adding CNCF compatibility behavior.
- Initial scope:
  - failing-first inventory of current serialization and identity consumers;
  - exact collection and Entity ID encoding;
  - SimpleModeling model and generator adoption;
  - CNCF persistence, routing, UnitOfWork, direct API, and resident-state
    simplification;
  - Admin, Association, loader, Blob, child-binding, cache, lock, revision,
    authorization, and diagnostic adoption;
  - focused/full validation of `simplemodeling-model`, `simple-modeler`, CNCF,
    Cozy, and affected sbt-cozy behavior; and
  - canonical design/specification promotion.
- Boundary:
  - no old-data migration or downstream CAR compatibility layer;
  - no collection derivation from Entity-local fields, logical name, or
    runtime registration;
  - no application parsing of canonical ID structure;
  - no raw/custom codec exemption; and
  - no redesign of unrelated identifier families.
- Planning references:
  - `docs/phase/phase-52.md`;
  - `docs/phase/phase-52-checklist.md`;
  - `docs/design/id.md`;
  - `docs/design/entity-collection-identity.md`; and
  - `docs/spec/entity-collection-identity.md`.

- Closure evidence (2026-07-30 JST): `simplemodeling-model` 66/66 plus local
  publish; `notice-board-event-driven` 8/8; and CNCF 2,660/2,660 tests across
  376 suites with no failures.  The Phase 52 closure review and focused
  re-review found no actionable issue.

### 9.48 Supervisor SPI and Managed Lifecycle Provider Integration
CNCF contract baseline implemented; provider and consumer adoption remains
related-project work.

- Goal:
  - provide one provider-neutral managed lifecycle authority boundary for
    Control Center and other CNCF components without exposing process,
    filesystem, shell, credential, port, or PID details.
- CNCF baseline:
  - `Supervisor`, `SupervisorRequest`, and `SupervisorResult` define durable
    request correlation, idempotency, opaque target/deployment identity,
    lifecycle intent, authenticated operator identity, deadline, and safe
    result state;
  - `SupervisorSocket` and `SupervisorSocketSet` use standard CNCF SPI
    selection and installation;
  - missing provider access has a structured `Consequence` path; and
  - Executable Specification fixes the safe contract and socket behavior.
- Provider boundary:
  - `textus-supervisor` is the first provider component;
  - local, Compose, and Kubernetes execution remain provider-private drivers;
    and
  - provider adoption and deployment verification are completed in their
    owning related repositories rather than claimed by the CNCF baseline.
- References:
  - `docs/design/supervisor-spi.md`;
  - `docs/spec/supervisor-spi.md`;
  - `src/test/scala/org/goldenport/cncf/spi/supervisor/SupervisorSpiSpec.scala`.
  - `docs/phase/phase-50-checklist.md`.

### 9.49 SystemNode Datastore Pool Ownership and Shutdown Closure
Phase 54 is closed after DSP-07 final regression, canonical documentation, and
release closure. It did not broaden datastore ownership or cloud-provider
scope.

- Driver:
  - a long-running Control Center process accumulated 2,524 Hikari
    housekeeper threads and 10,095 descriptors to one `registry.sqlite`;
  - source inspection found repeated Hikari pool creation during component
    datastore resolution and no SystemNode-owned pool close path; and
  - the resource leak is established, while its causal relationship to the
    observed HTTP resets remains unproven.
- Goal:
  - make the SystemNode runtime the deterministic owner of managed SQL
    datastore resources;
  - reuse exactly one managed pool for each canonical datastore identity
    inside one SystemNode; and
  - stop new admission, drain admitted work, and close every owned pool exactly
    once during SystemNode shutdown.
- Selected direction:
  - the cardinality contract is
    `(system node runtime identity, canonical datastore identity) -> one managed pool`;
  - each Subsystem owns its logical datastore binding and pool lease, while the
    SystemNode owns physical pool creation, sharing, and closure;
  - ActionCall, Entity helpers, and UnitOfWork borrow datastore access but do
    not own or create the pool;
  - canonical datastore identity is typed, based on the resolved effective
    provider/target/principal/credential-reference-or-version/pool/transaction
    definition, uses a keyed non-reversible credential fingerprint when no
    stable reference/version exists, and never exposes raw credentials;
  - one SystemNode resource lease linearizes pool admission and shutdown across
    resident Subsystem HTTP/Action, Job, nested-call, managed-borrow, and
    creation paths;
  - same-key concurrent acquisition is linearizable and single-flight;
  - failed creation publishes no entry, closes partial resources, and permits
    retry;
  - equal canonical identities in one SystemNode may share one pool, while
    different datastore identities and different SystemNodes remain isolated;
  - registry state is `Running`, `Stopping`, or `Stopped`; no new lease is
    granted after `Stopping`, while a valid pre-`Stopping` lease may finish its
    accounted lazy resolution before close;
  - shutdown uses bounded drain, deterministic exactly-once close,
    best-effort continuation, structured failure aggregation, and idempotent
    repeated invocation; and
  - caller-injected/external datastores remain caller-owned unless ownership is
    explicitly transferred.
- Initial scope:
  - inventory and failing-first ownership/resource evidence;
  - managed SQL lifecycle and secret-safe canonical datastore identity;
  - SystemNode-owned single-flight registry;
  - component/application datastore and ActionCall adoption;
  - caller-owned direct resolution versus explicit SystemNode-owned managed
    resolution through a Subsystem binding;
  - shutdown admission, bounded drain, close, and failure aggregation;
  - existing `shutdownC` signature and successful-result compatibility;
  - command, server, startup-failure, embedded, and fixture finalization;
  - bounded pool/thread/file-descriptor acceptance; and
  - full regression plus design/specification promotion.
- Boundary:
  - no action-, request-, helper-, or UnitOfWork-owned pool cache;
  - no JVM-global pool detached from SystemNode identity and no pool sharing
    across different SystemNodes;
  - no datastore policy, configuration precedence, Entity identity, CRUD,
    OCC, transaction, or UnitOfWork redesign;
  - no silent closure of caller-owned resources;
  - no Hikari tuning or unrelated SQL optimization; and
  - no claim that pool leakage caused HTTP resets without separate evidence.
- Planning references:
  - `docs/phase/phase-54.md`; and
  - `docs/phase/phase-54-checklist.md`.

### 9.50 CML ComponentStyle, ExecutionContext, and Capability Resolution
Phase 53 established the built-in ComponentStyle, ExecutionContext, and
capability baseline. Generic capability-definition validation and Metadata
Factory contribution remain future candidates with no Phase assigned.

- Driver:
  - ArtScene supports standalone personal-local and multi-user shared-external
    operation, but currently exposes component-private mode and datastore
    policy authorities instead of selecting a reusable CNCF capability
    contract;
  - CML needs a concise way to select framework-provided component behavior
    without copying capability definitions; and
  - assemblies and development-directory launch currently lack one generated
    style/capability contract with which to validate this choice.
- Goal:
  - let explicit-component CML select a CNCF-provided ComponentStyle;
  - define an extension-ready metadata contract whose Metadata Factory
    implementation is deferred to a future development item;
  - project the selected style identically into development and packaged
    component descriptors;
  - match Component-provided and Subsystem-required capabilities before
    activation;
  - construct fixed-user and authenticated-user calls through the same
    mode-free ExecutionContext contract; and
  - use ArtScene as the first real full-fledged-with-standalone consumer.
- Selected direction:
  - ComponentStyle is a static CML-selected, versioned bundle of provided
    ComponentCapabilities and required SubsystemCapabilities;
  - Phase 53 implements CNCF built-in styles only;
  - provider/schema identity and the extension boundary are fixed so a future
    Metadata Factory can add styles without changing CML or descriptor shape;
  - `full-fledged-with-standalone` provides `domain.full@1`,
    `user.multi-user@1`, and `user.fixed-context-compatible@1`;
  - `domain.full@1` expands deterministically into detailed domain
    capabilities rather than acting as an opaque boolean;
  - the explicit CML `COMPONENT` declaration selects one known style and
    `project.yaml` does not duplicate it;
  - Cozy and CNCF consume one versioned style metadata contract;
  - CML projects the style/provider/schema/provided/required snapshot through
    the Cozy model into development and packaged descriptors; CNCF runtime
    does not parse CML;
  - explicit and implicit Subsystems resolve the complete dependency closure
    and satisfy every Component requirement from provider metadata;
  - `WebApplication` and `WebApplicationMode` remain the Web context model;
    standalone selects a fixed-user provider and multi-user selects an
    authenticated-user provider;
  - `~/.textus/user-profile.yaml` and `~/.cncf/user-profile.yaml` are strict,
    ordered HOME-only StandaloneUserProfile admissions; Phase 53 does not merge
    them or assign effective precedence;
  - Phase 53 retains only existing trace evidence (`key`, `origin`,
    `sourceType`, `sourceId`, and `history`); effective field binding,
    precedence, and detailed layer/target/subsystem/field-path provenance are
    owned by Phase 55 ConfigurationBinding work;
  - fixed and authenticated current users, their locale/timezone,
    authorization, datastore, and UnitOfWork bindings enter Component
    execution only through ExecutionContext;
  - ComponentFactory may provide typed, side-effect-free Component parameters
    and capability implementation evidence, but cannot receive mode or select
    user-context/datastore providers;
  - datastore placement, provider, path/endpoint, credentials, and lifecycle
    belong to the Subsystem;
  - no `ApplicationMode`, `ComponentMode`, `SubsystemMode`,
    `WebApplicationMode`, or `OperationMode` enters permanent Component APIs,
    generated DSLs, ActionCall, or domain policies;
  - missing, ambiguous, or incompatible capabilities fail before component
    activation, datastore initialization, binding, or job admission;
  - Component implementation cannot observe which Web path constructed its
    ExecutionContext;
  - temporary migration adapters remain deprecated/internal and never become
    permanent CML, catalog, DSL, API, or normative specification; and
  - missing or stale development descriptor/classpath evidence fails instead
    of falling back to an older locally published CAR.
- ArtScene acceptance:
  - explicit-component CML selects `full-fledged-with-standalone`;
  - the legacy private mode, mode key, local powertype,
    `local-default`/`external-required` policy, hardcoded standalone UserId,
    and Component mode branches are removed;
  - standalone preserves HOME-only ordered profile admission while multi-user
    uses the authenticated request user; effective Textus/CNCF field binding is
    owned by Phase 55 ConfigurationBinding work;
  - both paths provide identical Component-facing ExecutionContext contracts;
  - the Subsystem owns local/shared datastore selection; and
  - both source-directory and packaged-CAR launches pass the full
    OperationMode/WebApplicationMode matrix with no Component mode input.
- Documentation order:
  - planning is recorded in a non-normative notes proposal;
  - failing-first Executable Specifications and implementation come next; and
  - normative design/specification are written only after implementation and
    acceptance verify the final behavior.
- Planning references:
  - `docs/phase/phase-53.md`;
  - `docs/phase/phase-53-checklist.md`;
  - `docs/notes/cml-component-style-execution-context-capability-specification-proposal.md`; and
  - `docs/journal/2026/07/2026-07-30-cml-application-mode-capability-consideration.md`.

#### Future development item: Metadata Factory ComponentStyle contribution

This item is explicitly outside Phase 53 implementation and completion.
Phase 53 fixes only its direction and extension-ready metadata boundary.

- Let a registered Metadata Factory contribute an additional ComponentStyle
  through the versioned provider/schema/parameter contract established by
  Phase 53.
- Design generator-visible discovery, runtime provider loading, dependency
  packaging, catalog composition, duplicate/conflict handling, diagnostics,
  and development/packaged parity.
- Prevent external factories from silently replacing CNCF built-ins.
- Add executable acceptance using at least one non-CNCF style provider.
- Assign a phase only after Phase 53 verifies the built-in contract and exposes
  the concrete extension boundary.

### 9.51 Typed Configuration Binding and Provenance Resolution
Phase 55 closed on 2026-08-04 after typed binding adoption, admitted consumer
migration, normative promotion, clean review convergence, and Phase-wide
release validation.

- Driver:
  - Phase 53 deliberately stops at strict StandaloneUserProfile admission and
    existing trace evidence; effective binding, detailed provenance, explicit
    override representation, and ambient environment conversion are deferred
    here for one coherent ConfigurationBinding authority;
  - parallel resolved-value and trace maps can diverge and do not make one
    binding the authority for value, provenance, and override history; and
  - final lookup by a target-qualified key would leak winning-target
    knowledge to consumers that should receive only resolved values.
- Selected planning center:
  - one typed `ConfigurationBinding` carries its parameter, semantic target,
    typed value, provenance, and direct overridden binding;
  - initial targets distinguish Global, ComponentClass, SubsystemInstance, and
    a ComponentInstance qualified by both its containing SubsystemInstanceId
    and ComponentInstanceId; implicit Component Subsystems use the ordinary
    stable SubsystemInstance target;
  - an unresolved candidate collection retains all source/target bindings;
  - a resolved binding collection contains one winner per canonical parameter
    identity and is the sole effective-value authority;
  - typed lookup uses the parameter definition without requiring the caller to
    know which target won;
  - trace and `explain-config` are sanitized projections from the winning
    binding and override chain;
  - each physical source loads once, same-source target specificity is applied
    before cross-source precedence, and aliases normalize before binding
    construction;
  - `Unqualified` remains external syntax whose target is inferred from its
    document location, not a semantic target;
  - `~/.textus/config.yaml` can contain the whole configuration, or equivalent
    documents can be split under `~/.textus/components/*` and
    `~/.textus/subsystems/*`; explicit `instances/<instance>` segments select
    Subsystem and Component instances, and both forms normalize into one
    binding authority;
  - Textus/CNCF owns parameter and closed-namespace semantics while
    `simplemodeling-lib` owns the generic binding framework; and
  - String forms remain only at explicit file, environment, argument,
    launcher, migration, and diagnostic boundaries.
- Planned scope:
  - inventory and freeze names, invariants, compatibility, redaction, and
    repository ownership;
  - failing-first typed parameter/binding/candidate/collection acceptance;
  - source-once decoding with complete provenance;
  - deterministic
    Global/ComponentClass/SubsystemInstance/ComponentInstance resolution and
    immutable override chains;
  - one resolved collection with derived trace;
  - Textus/CNCF parameter catalog and Phase 53 layering adoption;
  - reversible external/environment codecs;
  - coherent migration of every admitted String-keyed consumer; and
  - full regression, clean review, and post-implementation design/spec
    promotion.
- Planning boundary:
  - public type names, exact heterogeneous storage, compatibility/alias policy,
    structured outcomes, provenance bounds, and repository set remain GCF-01
    decisions;
  - no internal parallel String and typed authorities may remain at closure;
  - arbitrary User, WebApplication, or multidimensional qualifiers are
    excluded without a separately proven use case;
  - Phase 55 does not reopen Phase 53 or absorb Metadata Factory
    ComponentStyle contribution.
- Planning references:
  - `docs/phase/phase-55.md`;
  - `docs/phase/phase-55-checklist.md`; and
  - `docs/notes/phase-55-configuration-binding-provisional-specification.md`;
  - `docs/journal/2026/07/2026-07-31-phase-55-configuration-binding-centered-replanning.md`; and
  - `docs/journal/2026/07/2026-07-30-phase-53-component-style-execution-context-configuration-consolidation.md`.
- Closure evidence:
  - simplemodeling-lib passed 429/429 and CNCF passed 2,929/2,929 before their
    SNAPSHOT artifacts were republished locally;
  - both launcher suites passed at their frozen Phase 55 heads;
  - ArtScene passed 391/391 across 42 completed suites after its corrective
    runtime-subject Step; and
  - the authoritative release invocations, commits, and retained hygiene items
    are recorded in `docs/phase/phase-55-checklist.md`.

### 9.52 Pure Java Component Binding
Future development candidate. No phase is assigned yet.

- Goal:
  - enable ordinary CNCF Component development entirely in Java;
  - encapsulate existing Java logic as a Component by developing only a pure
    Java facade, without rewriting that logic or adding Scala source to the
    Component project;
  - also support a Scala-facade path for existing Java logic so developers who
    can use Scala may adapt it through the existing Scala Component API and
    internal DSL with less binding infrastructure;
  - target JDK 17 or later for Java Components and Scala 3.9 or later for the
    CNCF runtime and Scala Components;
  - provide the full Component lifecycle, CML-generated contracts, procedure
    implementation surface, internal DSL, packaging, loading, and diagnostics
    without requiring Java developers to consume Scala APIs; and
  - preserve one Component/Service/Operation execution model across Java,
    Scala, in-process, isolated-JVM, container, and remote implementations.
- Selected direction:
  - introduce a pure Java binding API with no Scala binary suffix and no
    required Scala library, Cats, Circe, Scala collection, `Consequence`, or
    Scala `ExecutionContext` surface;
  - compile the Java developer API with `--release 17` and keep its ABI stable
    independently of the Scala 3.9-or-later runtime implementation;
  - translate the pure Java factory, handler, context, value, and failure
    surfaces through a Scala-owned bridge into the existing CNCF runtime;
  - discover a CAR-declared Java factory entrypoint and binding version rather
    than requiring Java classes to extend Scala `Component`,
    `Component.Factory`, or `Component.BundleFactory`;
  - provide a Java-native projection of the CNCF internal DSL over the same
    UnitOfWork, Capability, ActionEngine, authorization, cancellation, and
    observability kernel used by Scala;
  - use procedure semantics only for Java Operation handlers: ordinary
    sequential calls and returns, with no Java Free Monad, deferred
    `JavaProgram`, Scala `ExecUowM`, or arbitrary `CompletionStage` execution
    model;
  - keep asynchronous execution outside the handler under CNCF Job/Task
    ownership;
  - route Scala-to-Java, Java-to-Scala, Java-to-Java, and Scala-to-Scala calls
    through the generic Component/Service/Operation invocation mechanism;
  - generate language-specific typed clients and value projections from one
    language-neutral CML contract without direct Java-class/Scala-class
    exchange;
  - convert Java `Exception` outcomes, including explicit Java DSL failures,
    into structured `Conclusion` values while preserving an existing
    Conclusion across Java/Scala boundaries; and
  - leave Java `Error` outcomes on the Scala runtime exception path rather than
    misrepresenting them as ordinary Component Conclusions.
- Candidate scope:
  - pure Java Component factory, lifecycle, handler, context, value, identity,
    configuration, and failure APIs;
  - Java procedure DSL coverage for Entity, Aggregate, CQRS, View,
    StateMachine, Event, Job, HTTP, Resource, Blob, Process Execution, managed
    service, datastore, Component call, SPI, Capability, authorization,
    compensation, and observability behavior;
  - Cozy CML Java generation, typed generic-invocation clients, Java project
    scaffold, test fixtures, build metadata, lint, CAR packaging, and
    SourceCode/Documentation SubComponent integration;
  - Java factory admission, Component-local ClassLoader identity, dependency
    policy, JDK/binding compatibility, reload, and diagnostics;
  - CML type, lifecycle, configuration, dependency, UnitOfWork, generic-call,
    exception, observability, and packaging adapters for existing Java logic
    behind either a pure Java facade or a Scala facade;
  - trust and placement admission for existing Java logic whose direct file,
    network, process, thread, native, or other ambient effects do not pass
    through CNCF capabilities;
  - language-neutral invocation envelope and safe ExecutionContext, failure,
    cancellation, correlation, and artifact projections for isolated JVM,
    container, and remote placement;
  - JDK 17-or-later and Scala 3.9-or-later compatibility matrices; and
  - one end-to-end Java Component that calls a Scala Component through generic
    invocation and preserves success, Conclusion failure, UnitOfWork, and
    CallTree behavior.
- Boundaries:
  - implementation language and execution placement are independent axes;
  - ClassLoader isolation is not treated as a hostile-code security sandbox;
  - wrapping existing Java logic in a facade does not by itself make its direct
    ambient effects CNCF-governed; trusted in-process, adapted-capability, and
    isolated-JVM/container/remote profiles remain explicit;
  - Process Execution remains the one-shot external-program boundary;
  - Managed Service Container Runtime remains the lifecycle boundary for
    reusable endpoint-bearing Docker services;
  - the legacy one-shot Docker adapter and compile-only REST scaffolding do not
    become the Java binding foundation;
  - Java and Scala DSLs do not introduce separate interpreters, transaction
    models, authorization paths, or failure taxonomies;
  - typed generated clients remain facades over generic Operation invocation,
    not direct cross-language object calls; and
  - a compile-only Java class or direct inheritance from Scala Component types
    is not acceptance evidence for Java Component development.
- First vertical-slice direction:
  - generate pure Java input/output types and a typed generic-invocation client
    from CML;
  - construct and load one Java procedure Component from a CAR on JDK 17;
  - execute one Java internal DSL effect through the existing UnitOfWork
    interpreter;
  - call one Scala Component through generic invocation;
  - prove normal return, Conclusion-preserving Exception conversion, Java Error
    propagation, packaging, ClassLoader activation, and safe diagnostics; and
  - follow with one existing Java logic module wrapped once by a pure Java
    facade and once by a Scala facade, proving an equivalent CML contract and
    observable behavior without changing the logic module.
- Planning reference:
  - `docs/journal/2026/07/2026-07-31-java-component-binding-consideration.md`.

### 9.53 ComponentFactory Purity and Capability-Implementation Evidence
Future development candidate. No phase is assigned yet.

- Driver:
  - Phase 53 proved typed Component parameters and exclusion of the former
    mode/configuration carriers, but did not establish general Factory purity
    or capability-implementation evidence; and
  - fixed-user/provider/datastore selection remains owned by Phase 54/55, so a
    Factory policy must not duplicate those authorities.
- Goal:
  - freeze a complete ComponentFactory input/output policy that is
    side-effect-free, mode-free, configuration-source-free, and datastore/
    user-resolution-free; and
  - require executable evidence that a declared Component capability has an
    implementation without exposing runtime selection policy to Component code.
- Candidate scope:
  - inventory Factory construction, initialization, capability, and extension
    hooks;
  - specify permitted typed parameters and implementation evidence;
  - reject raw configuration, fixed-user lookup, provider/datastore selection,
    mode-specific input, and mode-specific output at Factory boundaries; and
  - add framework and CAR executable acceptance after Phase 54/55 contracts
    are available.
- Boundary:
  - this candidate does not implement datastore ownership, effective binding,
    UserId migration, or diagnostics; and
  - it does not reopen Phase 53's accepted mode/configuration-carrier
    exclusion evidence.

Alignment with Phase 63:

- Phase 63 may require explicit generated/runtime evidence that a named
  StateMachine guard or local action binding exists, but it does not establish
  the general ComponentFactory purity policy.
- Any minimal binding-evidence adapter added by Phase 63 must remain compatible
  with this candidate and must not expose provider/configuration selection to
  component code.

### 9.54 CML StateMachine Runtime Completion
Planned as the serial Phase 63, 63.1, and 63.2 sequence. It has no dependency
on Phase 62; its foundations are the StateMachine, CML generation, CNCF
transition, Aggregate, UnitOfWork, and CallTree contracts.

Applied split ownership:

- Phase 63 owns the canonical typed transition/predicate contract and CML
  normalization.
- Phase 63.1 owns generated definitions/ABI and atomic CNCF
  candidate-state/local-effect/UnitOfWork execution.
- Phase 63.2 owns explicit committed-transition delivery, failure
  observability/compatibility, cross-repository acceptance, and the aggregate
  repository full suite.

- Historical basis:
  - Phase 4 and the draft StateMachine boundary established canonical core
    primitives and deterministic priority/declaration ordering;
  - CML and SimpleModeler already carry StateMachine definitions and generated
    transition-rule surfaces;
  - CNCF already has planning/provider hooks, pre-persistence transition
    validation, UnitOfWork, lifecycle observation, and CallTree integration;
    and
  - investigation found remaining end-to-end gaps around generated action
    execution, named guard resolution, priority propagation, raw MVEL guards,
    duplicated core/CNCF selection, execution-route bypasses, and rollback
    diagnostics.
- Goal:
  - make one CML StateMachine definition executable through one canonical core
    decision and CNCF UnitOfWork path;
  - fix typed guard, named binding, candidate state, local action/effect,
    persistence, committed-event, retry/replay, and failure semantics;
  - publish one idempotent `CommittedTransition` envelope only after commit;
    and
  - preserve structured failure observability after rollback without leaking
    entity/event/expression values.
- Selected direction:
  - core owns pure transition selection; CNCF adapts runtime context and owns
    local execution, persistence, commit/rollback, and diagnostics;
  - expression guards normalize to a closed, typed, versioned, pure
    `PredicateProgram`; named guards/actions remain explicit bindings;
  - candidate state and admitted local effects commit atomically;
  - external I/O begins only after commit through Operation/Event/Job paths;
  - create, save/update, patch, command, direct/unversioned, retry, and replay
    paths cannot silently bypass the machine; and
  - guard non-match, guard failure, action failure, persistence failure,
    rollback, and interruption retain different structured meanings.
- Sequence scope:
  - Cozy normalization and SimpleModeler generated definitions/ABI;
  - the `pattern:state-machine`/`pattern:state-transition` vertical slice from
    the provisional Aggregate method implementation candidates, without
    absorbing other implementation kinds or patterns;
  - core/CNCF selection unification and deterministic predicate evaluation;
  - executable bounded local actions and candidate-state UnitOfWork behavior;
  - explicit Operation/event trigger binding and committed-transition envelope;
  - structured observability, compatibility migration, and non-leakage; and
  - a generated `SalesOrder`/`SalesStatus` acceptance slice.
- Deferred scope:
  - Workflow progression, executable DbC, timers, parallel/human tasks,
    compensation, connectors, distributed transactions, and arbitrary scripts.
- Planning references:
  - `docs/phase/phase-63.md` / `phase-63-checklist.md`;
  - `docs/phase/phase-63.1.md` / `phase-63.1-checklist.md`;
  - `docs/phase/phase-63.2.md` / `phase-63.2-checklist.md`;
  - `docs/notes/cml-statemachine-runtime-completion-provisional-specification.md`;
  - `docs/notes/aggregate-method-implementation-strategy.md`;
    and
  - `docs/journal/2026/08/2026-08-12-statemachine-workflow-dbc-phase-sequencing.md`.

### 9.55 StateMachine-Workflow Alignment
Completed in Phase 64 after Phase 63.2 closed. Phase 64 accepts the released
Cozy Phase 62.3 Workflow subset required by Phase 77 and the first
`sm-workflow` vertical slice; the complete generalized Composite StateMachine
artifact remains a future Cozy Phase 66 / CNCF Phase 89 sequence.

- Historical basis:
  - Phase 14 delivered a lightweight event-triggered, entity-status-based
    WorkflowEngine, independent WorkflowInstance, Job delegation, inspection,
    retry/dead-letter, and JCL entrypoint baseline;
  - the StateMachine boundary already says Workflow may consume state-machine
    context while remaining outside local transition ownership; and
  - the agreed reference model places `SalesStatus` under the `SalesOrder`
    StateMachine and uses an external `SalesOrderWorkflow` for more substantial
    cross-Operation orchestration.
- Goal:
  - connect a committed entity transition to a Workflow definition and
    WorkflowInstance with explicit CML/generated bindings;
  - let Workflow select the next Operation/Job without directly mutating
    entity state;
  - preserve domain state and WorkflowInstance state as separate authorities;
    and
  - make trigger delivery, duplicate/replay, concurrency, retry/recovery,
    security, and cross-layer observability deterministic.
- Selected direction:
  - Workflow consumes Phase 63 `CommittedTransition`, never an attempted or
    rolled-back transition;
  - StateMachine owns local lifecycle, Workflow owns process progression, and
    JobEngine owns asynchronous execution;
  - `entityKind=workflow` remains the classification of a stateful business
    Entity such as `SalesOrder` and is not treated as an alias for
    WorkflowEngine `WorkflowInstance`;
  - Workflow invokes the next Operation through normal generic invocation,
    authorization, idempotency, UnitOfWork, and StateMachine boundaries;
  - trigger occurrence and Workflow registration/instance identify one
    idempotent progression decision; and
  - Phase 14 raw-event/status-field and JCL synthetic triggers remain explicit
    compatibility/entry variants, not inferred committed transitions.
- Completed Phase 64 scope:
  - typed committed-transition trigger and CML Workflow binding;
  - generated Workflow definition/ABI subset and sequential next-Operation
    vocabulary; and
  - separate StateMachine/Workflow semantic identity and bounded Phase 77
    consumer handoff without CML reparsing.
- Deferred scope:
  - Phase 77 WorkflowInstance persistence, history, Job links, replay/recovery,
    API/SPI admission, Provider execution, and protocol/runtime work;
  - the generalized Composite StateMachine producer artifact in Cozy Phase 66
    and its CNCF admission/runtime projection in Phase 89; and
  - BPMN/DAG, branch/loop/parallel, timer-rich, human-task, compensation,
    connector-heavy, and cross-organization orchestration; these use an
    explicit specialist-engine boundary.
- Planning references:
  - `docs/phase/phase-64.md`;
  - `docs/phase/phase-64-checklist.md`;
  - `docs/notes/statemachine-workflow-alignment-provisional-specification.md`;
  - `docs/notes/entity-kind-and-working-set-policy.md`;
  - `docs/spec/component-descriptor-entity-classification-examples.md`;
    and
  - `docs/journal/2026/08/2026-08-12-statemachine-workflow-dbc-phase-sequencing.md`.

### 9.56 CML Executable Design by Contract
Planned for Phase 65 after Phase 64 closes.

- Historical basis:
  - CML and generated metadata already preserve operation
    `PRECONDITION`/`POSTCONDITION`, Aggregate command `VALIDATE`, and Aggregate
    `INVARIANT` declarations;
  - SimpleModeling already provides structured invariant-, precondition-, and
    postcondition-violation semantics; and
  - current samples still rely on selected handwritten validation rather than
    one automatic typed contract boundary.
- Goal:
  - introduce one typed, deterministic, side-effect-free contract program from
    CML parsing through generation and CNCF execution;
  - enforce executable contracts whenever their owning Operation executes,
    including Operations selected by Workflow;
  - evaluate preconditions, postconditions, and Aggregate invariants at exact
    checkpoints around the Phase 63 StateMachine/UnitOfWork boundary; and
  - retain structured correlated observability after rollback without
    evaluating arbitrary code or leaking values.
- Selected direction:
  - descriptive prose remains non-executable and `VALIDATE` remains ordinary
    expected validation unless explicitly classified as DbC;
  - contract clauses reuse or conservatively extend Phase 63's closed
    `PredicateProgram` rather than create another evaluator;
  - unsupported or ill-typed required programs fail generation/admission and
    executable contracts are always on;
  - DbC does not own StateMachine transition selection or Workflow progression;
  - a failed precondition prevents dispatch, a failed postcondition prevents
    success commitment, and a failed invariant prevents invalid public state;
    and
  - clause, subject, phase, component/Operation/Aggregate, transition,
    Workflow/Job, trace, and safe cause identities remain observable and
    redacted.
- Initial scope:
  - semantic inventory and typed ContractProgram/evaluator contract;
  - Cozy parsing and SimpleModeler generation/ABI;
  - SimpleModeling violation/facet/serialization alignment;
  - CNCF Operation/Aggregate enforcement around verified Phase 63/64 paths;
  - CallTree/trace/metric/audit and Help/meta/JSON projection; and
  - generated, property-based, focused, full, and cross-repository acceptance.
- Deferred scope:
  - arbitrary code/scripts, OCL/rule engines, theorem proving, distributed
    contracts, inheritance variance, and reclassification of ordinary domain,
    security, concurrency, or availability failures as DbC defects.
- Planning references:
  - `docs/phase/phase-65.md`;
  - `docs/phase/phase-65-checklist.md`;
  - `docs/notes/cml-executable-design-by-contract-provisional-specification.md`;
  - `docs/journal/2026/08/2026-08-12-cml-executable-design-by-contract-consideration.md`;
    and
  - `docs/journal/2026/08/2026-08-12-statemachine-workflow-dbc-phase-sequencing.md`.

### 9.57 CNCF Testability and Explicit Test Invocation
Planned for Phase 67 after Phase 57.5 closes. This is a separately selectable
planning branch and does not renumber or change the Phase 58--66 dependency
chain.

- Historical basis:
  - CNCF already has explicit test descriptors, test-home controls, logical
    datastore replacement, deterministic execution profiles, descriptor-backed
    SPI selection, Component/resource test doubles, and CallTree/diagnostic
    test evidence; and
  - ordinary isolated CLI testing still requires a caller-created descriptor
    file merely to express explicit controlled test intent, even when no
    structured overlay is needed.
- Goal:
  - provide one explicit parameterized public `cncf test` path for ordinary
    isolated test execution;
  - normalize admitted parameters into existing runtime configuration and
    `RuntimeTestDescriptor` semantics rather than creating a parallel model;
    and
  - make Component/SPI doubles and test observability explicit, deterministic,
    isolated, safely inspectable framework facilities.
- Selected direction:
  - `kind: test-descriptor` remains a descriptor-document marker, not a CLI
    parameter;
  - stable parameters cover only common, flat, safely typed controls; Phase 67
    freezes exact grammar, defaults, precedence, conflicts, and limits before
    implementation;
  - `--textus.test.descriptor=<path>` remains the explicit advanced mechanism
    for structured assembly, SPI/provider, and nested overlays;
  - Component/SPI doubles require explicit declaration, selected installation,
    deterministic recording, reset/cleanup, isolation, production exclusion,
    and bounded CallTree/diagnostic evidence; and
  - no parameter or ambient file may silently enable test mode, controlled
    execution, test-owned state, fixture wiring, remote resolution, or
    credential inheritance for an ordinary production command.
- Initial scope:
  - CLI grammar/Help, typed argument admission, configuration/descriptor
    projection, precedence, duplicate/conflict rejection, and safe provenance;
  - test home, logical runtime/component datastores, deterministic controls,
    bounded assumptions, cleanup, and redaction;
  - Component/resource/SPI test doubles, provider selection, lifecycle,
    recording, reset, isolation, and production exclusion;
  - explicit Component source/CAR/development-directory cases, descriptor-only
    topology, bounded fixture seams, and test CallTree/diagnostic/metric
    evidence; and
  - framework executable specifications plus CAR, development-directory, SPI,
    stub, and representative downstream acceptance.
- Deferred scope:
  - removal of descriptor-file support; arbitrary YAML/assembly flattening;
    automatic test discovery; ambient fixtures; implicit remote, credential,
    repository, provider, or Component activation; application-owned mocks;
    and changes to production authorization or CAR publication.
- Planning references:
  - `docs/phase/phase-67.md`;
  - `docs/phase/phase-67-checklist.md`;
  - `docs/spec/test-policy.md`;
  - `docs/design/execution-determinism.md`; and
  - `docs/notes/cncf-developer-guide.md`.

### 9.58 Legacy and Modern MCP Protocol Coexistence
Planned for Phase 68 after Phase 67 closes. Phase 45 and Phase 46 remain its
technical foundations.

- Historical basis:
  - Phase 45 established the provider-neutral runtime-owned MCP client Port,
    typed catalog/result model, transport admission, limits, credentials,
    lifecycle, and safe observability;
  - Phase 46 established the shared legacy revision model, Streamable HTTP
    server/client interoperability, internal Operation-tool separation, and
    downstream Textus AI/Sanpomap acceptance; and
  - the stable MCP `2026-07-28` contract changes lifecycle, discovery,
    request metadata, HTTP/header behavior, result disposition, cache, and
    security in ways that cannot be represented as only another legacy
    initialize revision.
- Goal:
  - preserve the working legacy MCP contract as the default during migration;
  - add a modern MCP path beside it through one runtime-owned dual-era model;
  - keep protocol selection, compatibility, fallback, credentials, endpoints,
    headers, and wire records outside Component and application APIs; and
  - provide deterministic interoperability, security, cache, structured
    failure, and observability evidence for both eras.
- Selected direction:
  - retain `2025-11-25` as the preferred legacy revision with existing
    `2025-06-18` and `2025-03-26` compatibility;
  - use `2026-07-28` as the modern planning baseline and freeze the exact
    official target at Phase 68 start instead of following a moving alias;
  - keep legacy and modern lifecycle/state separate while sharing the admitted
    catalog, authorization, ActionCall/UnitOfWork, failure, and observability
    authorities;
  - reject ambiguous mixed-era evidence and permit fallback only through
    explicit runtime policy before possibly side-effecting dispatch; and
  - require a separate explicit decision after full acceptance before modern
    may become the default.
- Initial scope:
  - official/current implementation inventory and compatibility matrix;
  - closed protocol-era/revision vocabulary and selection/fallback contract;
  - dual-era MCP server and Streamable HTTP client paths;
  - modern discovery, request metadata, HTTP/status/header, result/schema,
    cache, Origin/authorization-context, and redacted observability behavior;
  - legacy regression plus real modern/legacy interoperability fixtures; and
  - probe, Textus AI, Sanpomap, Bok, CBD Support, SIE, documentation, review,
    validation, version, and release closure.
- Deferred scope:
  - removal of legacy support or an automatic default switch;
  - application-selected protocol or infrastructure;
  - Roots, Sampling, Tasks, Subscriptions, unrestricted server-initiated
    behavior, and every optional MCP capability; and
  - stdio, arbitrary subprocess/filesystem/HTTP, legacy SSE, and unrelated
    internal Operation-tool or provider-function redesign.
- Planning references:
  - `docs/phase/phase-68.md`;
  - `docs/phase/phase-68-checklist.md`;
  - `docs/design/mcp-server-boundary.md`;
  - `docs/design/mcp-client-boundary.md`;
  - `docs/spec/mcp-client-boundary.md`;
    and
  - `docs/journal/2026/08/2026-08-15-mcp-dual-era-protocol-support-direction.md`.

### 9.59 Post-Assembly Component Activation
Phase 70 is the accepted supplier implementation for post-assembly component
activation. It is closed under the accepted implementation and release commit
`a7ce382245e20d52b517b323200805927e8045c0`. Phase 70.1 is a superseded
duplicate implementation plan closed under `retire-superseded` after its own
documentation review and M0 current-projection repair.
Textus BoK Phase 8 remains a separately owned consumer boundary and is not
accepted by either CNCF phase.

- Historical basis:
  - `Component.initialize` currently occurs during per-component bootstrap,
    before the complete admitted component set has been injected and all
    runtime services have been bound;
  - managed applications sometimes require bounded startup work through
    another component's public API before server readiness; and
  - Textus BoK configured KnowledgeSource bootstrap is the first concrete
    consumer and must not publish through SIE during unsafe construction order
    or require a post-readiness administrative HTTP call.
- Goal:
  - add one typed opt-in component activation lifecycle after full Subsystem
    assembly/runtime binding and before managed server readiness;
  - make success, failure, timeout, ordering, cleanup, and diagnostics explicit
    and deterministic; and
  - preserve existing non-opt-in components and direct command/client behavior.
- Selected direction:
  - activation uses normal component/API selection and ExecutionContext-aware
    boundaries, never implementation lookup or arbitrary configured Operation
    names;
  - required activation completes exactly once before readiness, while failure
    or timeout prevents readiness and enters ordinary cleanup;
  - managed server activation is distinct from command/client execution, and
    controlled tests require explicit admission; and
  - application-specific KnowledgeSource, SIE, profile, or Glossary semantics
    remain in Textus BoK.
- Initial scope:
  - Phase 70: the accepted activation contract/context, exact lifecycle
    insertion point, protected runtime implementation, executable evidence,
    and supplier-only Textus BoK Phase 8 handoff;
  - Phase 70.1: retirement of the superseded duplicate plan and its
    documentation-only review/release closure; and
  - a separately evidenced Textus BoK Phase 8 consumer acceptance owned by
    Textus BoK, not inferred from CNCF evidence.
- Deferred scope:
  - arbitrary startup Operation configuration, Workflow/Job orchestration,
    file watching, hot reload, restart/deployment control, distributed
    activation, and component-specific business logic.
- Planning references:
  - `docs/phase/phase-70.md`;
  - `docs/phase/phase-70-checklist.md`;
  - `docs/phase/phase-70.1.md`;
  - `docs/phase/phase-70.1-checklist.md`;
  - `src/main/scala/org/goldenport/cncf/component/Component.scala`;
  - `src/main/scala/org/goldenport/cncf/subsystem/Subsystem.scala`; and
  - `textus-bok:docs/phase/phase-8.md`.

### 9.60 Component Knowledge Contribution Hub

Planned as Phase 73. Components contribute their own domain knowledge to a
domain-neutral CNCF hub, and Textus BoK or other consumers discover and read
the contribution through CNCF rather than binding directly to its provider.

Execution ordering was optimized on 2026-10-08; the Phase remains unstarted.
The [Phase 73 execution plan](../phase/phase-73.md#execution-order-and-evidence-allocation)
first settles only the minimum main-route contract, proves one assembled
provider -> CNCF discovery/read -> one consumer, then adds a second consumer.
After that working route is established, it specifies and implements provider
replacement/failure/isolation, and closes with a shared supplier handoff and
final validation. Phase 70 mode semantics remain unchanged. Focused evidence
is reused across the work groups; TKE/BoK implementation and external consumer
acceptance remain separately owned.

- Contract direction:
  - keep stable `knowledgeDomainId` separate from the current
    `providerComponent`;
  - exchange attributable, versioned, complete immutable snapshots;
  - keep domain records opaque to CNCF; and
  - begin with pull-after-assembly and defer events, incremental updates,
    watchers, and remote federation.
- First consumers:
  - Textus Knowledge Editor Phase 2 supplies `textus.book`; and
  - Textus BoK Phase 7.5 consumes the accepted generic CNCF handoff and the
    accepted TKE provider handoff.
- Planning references:
  - `docs/phase/phase-73.md`;
  - `docs/phase/phase-73-checklist.md`;
  - `textus-knowledge-editor:docs/phase/phase-2.md`; and
  - `textus-bok:docs/phase/phase-7.5.md`.

### 9.61 EntityId Inheritance Contract Restoration

The ordered [Phase 74](../phase/phase-74.md) through
[Phase 74.3](../phase/phase-74.3.md) sequence restores the intended
`UniversalId -> abstract EntityId -> XxxId` model in simplemodeling-model and
adopts JobDefinitionId as the first CNCF consumer. This is a selected model/API
recovery, not an additional rule or a new Job execution feature. Phase 74 is
closed as the contract/inventory authority, Phase 74.1 is closed as the model
producer materialization, and Phase 74.2 is closed as the CNCF typed-consumer
migration. Phase 74.3 is closed: focused validation, the aggregate suite,
Phase full review, and focused closure re-review passed, and its distinct local
release records the aggregate closure evidence.

- Preserve ordinary automatically generated UUID/entropy, explicit special-purpose
  arbitrary values, and lossless restoration of saved IDs as separate operations.
- Preserve Phase 52 / [9.47](#947-exact-entity-id-serialization-and-collection-identity)
  complete collection-exact canonical encoding, equality/hash, Record/JSON,
  persistence keys, and generic EntityStore interoperability.
- simplemodeling-model owns the abstract base and generic/typed materialization;
  CNCF owns context and JobDefinition/store adoption; simple-modeler and Cozy
  adopt only affected generated-consumer edges.
- Resolve JobDefinition business keys by searching saved identity, not by
  regenerating EntityId. Coordinate settled shared paths with the Phase 69
  producer handoff without reopening or expanding [9.14](#914-job-management-follow-ups).
- Retain the independent Phase 71 conflict, Phase 72 lifecycle, and Phase 73
  knowledge hub boundaries. Do not force a broad CAR or JobId hierarchy migration.
- Phase and handoff references:
  - [Phase 74 Checklist](../phase/phase-74-checklist.md);
  - [Phase 74.1 Checklist](../phase/phase-74.1-checklist.md);
  - [Phase 74.2 Checklist](../phase/phase-74.2-checklist.md);
  - [Phase 74.3 Checklist](../phase/phase-74.3-checklist.md);
  - [Phase 74.1 EntityId Model Contract Handoff](../notes/phase-74.1-entityid-model-contract-handoff.md);
  - [Provisional Specification](../notes/entityid-inheritance-contract-restoration-provisional-specification.md); and
  - [2026-09-13 Journal](../journal/2026/09/2026-09-13-entityid-inheritance-contract-restoration.md).

### 9.62 Service Purpose and Operation Statefulness

Planned as [Phase 75](../phase/phase-75.md). Make component/service purpose and
resident-memory dependence explicit while preserving existing query/command.

- Component purpose supports domain/application/both, default domain. Explicit
  service purpose wins; otherwise a single-purpose component supplies the default.
  Both supports mixed services; SP75-01 freezes the domain omission fallback proposal.
- Service purpose is domain/application. Domain defaults to
  stateful; application defaults to stateless. Explicit service statefulness
  overrides the purpose default; operations inherit and may override it.
- Stateless means correctness does not require authoritative memory retained
  across invocations. Durable domain updates and disposable caches are separate.
- Application services remain thin coordinators of one or more domains.
  Cloud functions are an important realization option, enabled by statefulness
  and target execution constraints rather than imposed as an abstract primitive.
- CNCF owns resolution/runtime/review consumption. Existing shared protocol
  definitions retain upstream ownership; inventory freezes any generator handoff.
- Preserve unannotated service compatibility and existing phase boundaries.
  This plan includes no provider deployment or bare orchestrator flag.
- Planning references:
  - [Phase 75 Checklist](../phase/phase-75-checklist.md);
  - [Design Note](../notes/service-purpose-and-operation-statefulness-design-note.md); and
- [2026-09-14 Journal](../journal/2026/09/2026-09-14-service-purpose-and-operation-statefulness.md).

### 9.63 Hash Responsibility and Integrity Boundary Review

Planned as [Phase 76](../phase/phase-76.md). Phase 76 is a CNCF-wide parent
review and cleanup that separates necessary artifact/network integrity controls
from unnecessary hash-based control inside ordinary application data flow.

- Typed entity identity, explicit revision/version, and structural immutable
  value equality remain independent controls. A digest never substitutes for
  them or proves equal entity, authorization, deployment, or audit history.
- Persisted application records do not gain a digest by default. A retained
  persisted digest requires an identified external integrity/content-addressed
  contract and a compatibility owner.
- Transport authentication requires its actual security contract, such as a
  signature or MAC where appropriate; a bare hash is not authentication.
- Artifact, cache, and externally verifiable content integrity remain valid
  candidates, but only with named producers, consumers, and protocol/threat
  rationale.
- The parent inventories, classifies, removes, or replaces admitted CNCF
  controls in this Phase, with focused compatibility and executable evidence.
  It hands off only a control owned by an upstream or external protocol
  repository; it does not change unrelated Phase acceptance status.
- Planning references:
  - [Phase 76 Checklist](../phase/phase-76-checklist.md);
  - [Phase 69.4](../phase/phase-69.4.md); and
  - [Phase 74](../phase/phase-74.md).

### 9.64 StateMachine API/SPI Runtime and Skill-Driven Workflow

Planned as the serial [Phase 77](../phase/phase-77.md) ->
[Phase 77.1](../phase/phase-77.1.md) -> [Phase 77.2](../phase/phase-77.2.md)
sequence, after Cozy Phase 62.3 and the Phase 64 / 64.2 Composite StateMachine
and UnitOfWork prerequisites. Phase 64.2 is closed at a forced minimum
baseline: its deterministic planning and recording foundation is accepted,
while formal ABI admission, production interpreter alignment, and executable
StateMachine/Composite/Workflow acceptance are explicit Phase 77-sequence
obligations rather than retroactive Phase 64.2 claims.

- Cozy Phase 62 owns first-class CML `WORKFLOW` source/lowering; Phase 62.1
  owns generic StateMachine Provided API / Required SPI and ActionExecution;
  Phase 62.2 owns generated ABI/bootstrap metadata; Phase 62.3 owns the real
  producer fixture and CNCF handoff. CNCF does not parse CML or reconstruct
  Workflow meaning from names or status fields.
- Phase 77 admits the generated definition and API/SPI metadata, discovers them
  through ComponentFactory, preserves Composite StateMachine boundaries, and
  binds the generated ABI to its independent WorkflowInstance persistence SPI.
  Entity-local StateMachine state remains entity-owned; a WorkflowInstance has
  its own identity/revision/history and idempotent committed-transition and
  Continuation-result correlation.
- Phase 77.1 owns the protocol-independent typed Required SPI operation
  contract and the ComponentFactory Provider construction/implementation
  boundary. It lowers executable Actions through `ExecProgram` and
  `UnitOfWorkOp`; `ActionExecution` reports `Completed`,
  `Suspended(Continuation)`, or `Failed`, with no Workflow-wide protocol mode
  or semantic `InvocationBinding`.
- Phase 77.1 owns the durable Continuation Protocol and the Continuation SPI
  Projection IoC port. Suspension is persisted before external claim, and a
  typed `ContinuationResult` resumes fail closed. Concrete delivery, claim/
  lease, model selection, and host scheduling do not become StateMachine
  semantics and no external participant is invoked inside the persistence
  transaction. For the first `sm-workflow` slice, UnitOfWork commit followed
  by Continuation persistence is explicitly loose rather than jointly atomic;
  a failed or indeterminate post-commit write is an incomplete outcome, never
  an atomic rollback or successful external publication.
- Phase 77.2 owns Generic Skill Workflow Support's projection of that
  Continuation SPI without making Skill its source of truth. It freezes the
  minimum typed
  `WorkflowStartRequest`/`WorkflowStartResult`, `WorkflowHandle`, and closed
  `Continuation = WORK_ORDER | DECISION | WAIT | TERMINAL` model, with typed
  WorkResult/Evidence and application-owned payloads. Its Skill/Codex encoding
  is schema-versioned and fail-closed; `ContinuationRequest`/
  `ContinuationResult` preserve Workflow/Continuation identity, expected
  revision, ContextSnapshot, typed input/result, and Completion/Evidence.
  `WorkOrder.ExecutionRequirement` includes the initial abstract
  `ROUTINE`/`STANDARD`/`DEEP`/`CRITICAL` vocabulary, small typed
  `CapabilityRequirement`/`RiskLevel`, and typed `ExecutionEvidence` for a
  Skill/Host-dispatched completion. The common `Presentation` requires title
  and current situation and may include summary/next action/reason/progress;
  none of these projections or concrete worker selections controls Workflow
  semantics. Textus `sm-workflow` supplies application payloads and
  software-development-specific Workflow policy.
- Broad Start/API expansion beyond this minimum, rich Presentation/UI,
  additional reasoning vocabulary, parent/child Workflow composition,
  orchestration, and REST/MCP/UI protocol surfaces are later-phase extensions.
- The Phase 77 sequence neither adds BPMN/DAG, arbitrary scripting, raw callbacks, a
  parallel Action algebra, a CNCF-local Workflow language, full assemble
  connection/transport, nor UI/Flutter generation.
- The single durable transaction domain across EventStore, DataStore,
  WorkflowInstance, Continuation, and UnitOfWork is deferred to
  [Phase 94](../phase/phase-94.md). It is not an acceptance prerequisite for
  Phase 77.1, Phase 77.2, or the first `sm-workflow` vertical slice.
- Planning references:
  - [Phase 77](../phase/phase-77.md);
  - [Phase 77 Checklist](../phase/phase-77-checklist.md);
  - [Phase 77.1](../phase/phase-77.1.md) and
    [Phase 77.1 Checklist](../phase/phase-77.1-checklist.md);
  - [Phase 77.2](../phase/phase-77.2.md) and
    [Phase 77.2 Checklist](../phase/phase-77.2-checklist.md);
  - [Phase 94](../phase/phase-94.md) and
    [Phase 94 Checklist](../phase/phase-94-checklist.md);
  - [Phase 64](../phase/phase-64.md);
  - [Phase 64.2](../phase/phase-64.2.md); and
  - `asami/cozy/docs/phase/phase-62.md`;
  - `asami/cozy/docs/phase/phase-62.1.md`;
  - `asami/cozy/docs/phase/phase-62.2.md`; and
  - `asami/cozy/docs/phase/phase-62.3.md`.

### 9.65 Generalized Composite StateMachine Artifact Admission

Planned as [Phase 89](../phase/phase-89.md), paired with Cozy Phase 66 and
deliberately outside the first `sm-workflow` vertical-slice critical path.

- Phase 64 freezes the broad semantic direction but accepts only the released
  Cozy Phase 62.3 Workflow subset needed by the Phase 77 sequence and
  `sm-workflow` Phase 1.
- Cozy Phase 66 is the future producer of a generalized, versioned Composite
  StateMachine semantic artifact containing exact constituents/configuration,
  typed derivation rules and actions, version pins, provenance, deterministic
  encoding, and producer diagnostics.
- CNCF Phase 89 owns schema/generator/definition compatibility admission,
  structured fail-closed rejection, ComponentFactory discovery, and projection
  into the existing Composite StateMachine runtime.
- CNCF never reparses CML, reconstructs missing fields from names, substitutes
  current registry versions, or creates a handwritten canonical artifact.
- Both Phases have an evidence-bound entry: the first `sm-workflow` vertical
  slice must be stable and a concrete consumer must identify missing semantic
  data and its use.
- Phase 89 does not reopen Phase 64 or the Phase 77 sequence and does not reimplement the
  Workflow API/SPI, Provider, Continuation, or persistence runtime.
- Planning references:
  - [Phase 89](../phase/phase-89.md);
  - [Phase 89 Checklist](../phase/phase-89-checklist.md);
  - [Phase 64 generalized-artifact deferral](../journal/2026/09/2026-09-21-phase-64-generalized-artifact-deferral.md); and
  - `asami/cozy/docs/phase/phase-66.md`.

### 9.66 Shared Workflow Transaction Domain

Planned as [Phase 94](../phase/phase-94.md), independent of Phases 89–93 and
deferred until the first `sm-workflow` vertical slice is stable. The Phase 77
sequence deliberately uses a loose UnitOfWork-commit then Continuation-write
boundary and never claims that WorkflowInstance, Continuation, EventStore,
DataStore, and UnitOfWork effects share a commit.

Phase 94 owns the versioned shared-domain capability, a durable backend,
opt-in UnitOfWork enlistment, mixed-store rejection, and executable proof of
prepare rejection, rollback, indeterminate commit, restart recovery, and
post-commit claim visibility. The Phase 77 `create/load/append` SPI and Cozy
producer ABI remain closed. The current atomic-transition prototypes are
candidate code only, not accepted Phase 77.1/77.2 behavior.

Planning references: [Phase 94](../phase/phase-94.md) and
[Phase 94 Checklist](../phase/phase-94-checklist.md).

### 9.67 Textus EAI Consumer Requirements for Planned Workflow Phases

Requirement intake: 2026-10-03. `sm-workflow` remains the Workflow development
driver and first representative consumer. `textus-eai`
(`textus-enterprise-application-integration`) is an additional consumer whose
minimum Event-to-managed-Job/Workflow, deterministic invocation, external
WorkOrder and separate-call same-instance completion requirements are recorded
in the [consumer intake and AC allocation](../journal/2026/10/2026-10-03-textus-eai-workflow-requirements.md).

- The user reports [Phase 88](../phase/phase-88.md) is executing on Air; this
  intake does not amend its frozen execution scope. The
  [unnumbered post-88 follow-up](../phase/workflow-consumer-integration-follow-up.md)
  receives that actual result and the stable sm-workflow handoff, assesses
  provider/configuration, generated Start/completion, native progression and
  lookup facts, and allocates only residual gaps to their actual owners.
  The accepted Phase 77 SPI remains provider-neutral; consumer datastore/provider
  policy is not replaced by an inferred CNCF default.
- [Phase 87](../phase/phase-87.md) adds truthful EAI Workflow/Job observation
  through generic, authorized and redacted projections.
- [Phase 93](../phase/phase-93.md) adds EAI Event/lifecycle/journal correlation
  without turning delivery or replay into admission or Workflow-start authority.
- [Phase 94](../phase/phase-94.md) retains its later shared-transaction priority
  and records EAI as an explicitly selected future migration compatibility case.

EAI Phase 1 consumes a stable artifact/provider and real application handoff
driven by `sm-workflow`; it does not trigger competing upstream implementation.
The Web Console, Service Bus deployment, joint atomicity and completion of all
these future Phases are not prerequisites for its fixed non-network minimum
fixture. EAI owns Event/Binding/receipt association and business evidence;
CNCF owns runtime identity/admission/progression, and the concrete provider's
actual supplier is identified from the delivered handoff during post-88
assessment. A sufficient handoff requires no additional upstream Phase. No Phase is started,
renumbered or marked accepted, and no closed Phase 77 ledger is changed.

### 9.68 DataStore Logical Types, Storage Mapping and Recovery

Allocated on 2026-10-03 and renumbered on 2026-10-05 as
[Phase 100](../phase/phase-100.md), with its
[closed checklist](../phase/phase-100-checklist.md). The application declares
String, class X, semi-structured Record, JSON or array semantics. The OR mapper
owns their application codecs and JSON-text storage mapping; DataStore handles
physical values and returns String from the text backend. SQL TEXT syntax is not application type
evidence. This is a dedicated persistence contract and recovery Phase rather
than another caller-specific JSON-decoding exception.

The scope includes declaration ownership, direct DataStore and EntityStore
bindings, consistent provider read/write/query/mutation behavior, explicit
consumer transition, and diagnosis/migration/recovery on isolated existing-data
copies. workbench provides the restart roundtrip proof; durable Job canonical
text and opaque identity provide compatibility cases. Preserve current
transaction/OCC semantics and the closed Phase 69.7 Job contracts. The new Phase does not
depend on Phase 94 shared transactions or Phase 95/96 UI completion.

The [allocation evidence](../journal/2026/10/2026-10-03-datastore-logical-type-mapping-phase.md)
retains the original implementation limits and data ambiguity. Phase 100 is
CLOSED on 2026-10-18 with its 47-item checklist, completed validation, sole
recovery-full/focused closure and local release binding
`phase100-final-closure-20261018-01@1`. The historical preimplementation ABI
ordering remains UNPROVEN under the explicit human replacement. Source-only
Workbench migration and isolated recovery are complete within that boundary;
no existing production DB was migrated. [Phase 115](../phase/phase-115.md) and
[its checklist](../phase/phase-115-checklist.md) are CLOSED on 2026-10-18 with
all five RCP obligations DONE. Core Phase 3 Record/collection adoption and the
coordinated declaration/producer/caller migration are accepted through actual
generated persistence and Query reconstruction. The original static List Query
finding remains historical evidence. Both connected Steps were independently
reviewed and committed locally; the sole original Phase full review, retained
Modeler repair1 and combined repair2–6 focused closures and all four selected
final full gates passed. [Final acceptance](../phase/phase-115.md#final-phase-acceptance--2026-10-18)
records each gate's counts and retained failures. Closure takes effect through
the local release commit containing `phase115-final-closure-20261018-01@1`.
Two OPEN nonblocking Hygiene records stay separate. This source-only boundary
closes Phase 115 only, not whole Workbench migration; no successor is started.

### 9.69 CNCF ID inventory and ownership contracts

[Phase 120](../phase/phase-120.md) is planned and stays unopened through
completion of the November 10 NICT demo. The [demo-boundary inventory](../journal/2026/11/2026-11-06-id-phase-demo-boundary.md)
separates interim Studio qualification from post-demo ownership and ID migration.
Progress belongs to the [Phase checklist](../phase/phase-120-checklist.md).

### 9.70 Read-only Operation for Failure and Maintenance

[Phase 124](../phase/phase-124.md) / [checklist](../phase/phase-124-checklist.md)
is PLANNED, all items OPEN and execution has not started. Add a Subsystem service
mode that stops ordinary business mutations while continuing authorized, trusted
and freshness-qualified resident reads during failure or planned maintenance.
Cover common admission, valid in-flight completion, business-cache retention,
security/invalidation boundaries, operational observation and explicit recovery.

First qualify a single runtime using existing resident capabilities; consume
Phase 123 for activity-scoped coverage and Phase 108 for actual qualified cluster
coordination. Whole Phase 108 closure is not a first-route prerequisite, and its
acceptance is unchanged. This registration starts no Session or implementation.

### 9.71 Test classification metadata and legacy tag migration

The [CNCF follow-up plan](../phase/test-classification-metadata-plan.md) tracks
the remaining catalogue migration. Record exclusion reasons through the existing validation
declarations, migrate ManualSpec, TimingSpec and ForkSpec, and preserve the
ordinary test selection. CNCF delivered the bounded TCM-05 ADMISSION work in
`9c6d86d6`. Phase 103 stays closed and label-based invocation remains separate.

### 9.72 Rules and inference

Three kinds of inference are to work together: RDF inference over Ideas
(terms, Entities and Information),
Fact inference by the Rule Engine, and generative AI. The Phases below are
PLANNED, and each settles its specification before implementation starts.

- [Phase 114](../phase/phase-114.md) delivers typed evaluation (Stage 1), rule
  definition in CML with external functions and tables (Stage 2), and the fact
  model SPI (Stage 3). Only Stage 1 is needed by sm-workflow Phase 25.5, Textus
  AI Phase 10 and Phase 114.1.
- [Phase 114.1](../phase/phase-114.1.md) demonstrates hybrid evidence.
- [Phase 114.2](../phase/phase-114.2.md) demonstrates a fact model generated from
  an Idea snapshot.

SIE manages the IdeaSpace and connects through the CNCF SPI. A planned read-only
outward layer holds the FactSpace and provides fact models for a user context. Cozy owns
the CML grammar and Scala generation. Phase 32 stays closed.

## Status Navigation Erratum — 2026-09-28

The `Process Status Pointers` and `Current Phase Status Snapshot` sections
above record their original planning snapshots. In particular, the Phase 48
active pointer is historical. A historical snapshot or closed Phase anchor
must not be used to reopen work or infer the current resume point.

The [phase index](../phase/README.md#ledger-inventory--2026-09-28) inventories
the current phase/checklist files and their declared status, including
closed, active, planned, and unspecified records. Each linked ledger owns
its status and evidence; the index is navigation, not a second acceptance
authority. Later phase ledgers take precedence over an older strategy
snapshot. No Phase status or acceptance evidence is changed by this erratum.

## Phase 69.5 Closure — 2026-09-29

This dated section retains the original closure and deferred handoff state.
The [2026-10-07 Phase 69.7 closure](#phase-697-closure--2026-10-07) below
supersedes its successor and aggregate-validation pointers.

[Phase 69.5](../phase/phase-69.5.md) and its
[checklist](../phase/phase-69.5-checklist.md) are closed for JM69-07 / JM69-07A,
CompositeQuery v2. The typed, bounded, target-authorized composition contract
is committed in Step `3736ce2c153cefbaf1f825b881bd761e4539527b`, with 31 v2
and 41 affected-consumer specifications passing. Independent Step acceptance,
one comprehensive Phase review, and its sole M0 naming closure with fresh
warning-free test compilation are recorded in the
[closure journal](../journal/2026/09/2026-09-29-phase-69.5-composite-query-v2.md).

The final release binds `PHASE-69.5` and its deferred aggregate handoff.
Phase 69.6 remains planned and not started, consuming the frozen composition
contract. Phase 69.7 remains the reciprocal final owner of repository-full
CNCF and required downstream validation for Phase 69.4--69.7. This is focused
closure with aggregate acceptance pending; older status snapshots above remain
historical.

## Phase 69.6 Closure — 2026-09-29

This dated section retains the original closure and deferred handoff state.
The [2026-10-07 Phase 69.7 closure](#phase-697-closure--2026-10-07) below
supersedes its successor and aggregate-validation pointers.

[Phase 69.6](../phase/phase-69.6.md) and its
[checklist](../phase/phase-69.6-checklist.md) close JM69-08 / JM69-08A,
User and Operator Job Experience. Step
`6f0c3fb426f57a257d48c4fd6e7fea380e5aa7bf` accepts the canonical authorized
projections, provider-owned notification inbox/read state, descriptor-backed
Web/Help/API, accessibility, safe controls, and bounded polling. HTTP 21/21
and affected consumers 316/316 passed (337/337 total). Independent protected
Step acceptance and the sole comprehensive Phase review passed; neither
produced blockers, Hygiene, or Development Candidates. The
[closure journal](../journal/2026/09/2026-09-29-phase-69.6-job-user-operator-experience.md)
records the evidence, and the distinct release binds `PHASE-69.6`.

This supersedes the older Phase 69.6 planned pointer. Phase 69.7 remains
planned and not started, consuming the frozen UX handoff. It owns retained
security/operations, durable integrity, and aggregate repository-full CNCF
and required downstream validation for Phase 69.4--69.7. Phase 69.6 closes
with focused assurance and `repository_full_suite=deferred-not-run`; aggregate
acceptance remains pending.

## Phase 69.7 Closure — 2026-10-07

[Phase 69.7](../phase/phase-69.7.md) and its
[checklist](../phase/phase-69.7-checklist.md) are closed in the distinct local
release `f394034fff40a20cd635f196de7d61a3a9e4f5af`, with a verified committed-tree
closure receipt. JM69-09 and retained CNCF JM69-10 are DONE in native Step
commits `7aee36edb5651e3b6c1223bd2bc60c6412da11ac` and
`5500e8e4c4ababd55d551bfce771318433484fbe`.

The sole original-epoch comprehensive Phase review and two independent focused
repair closures passed. Actual aggregate CNCF `sbt --batch test` completed
604 suites and 4594 successful tests, zero failures/aborts, SBT/wrapper exit0
and terminal lock=released. The inherited 13 canceled, one ignored and 46
pending examples remain explicit validation limits; no current Job acceptance
scenario was disabled. This final-owner execution discharges the aggregate
obligation transferred by Phases 69.4–69.6 while retaining their historical
full executions as deferred-not-run.

The [closure journal](../journal/2026/10/2026-10-06-phase-69.7-cncf-job-closure-boundary.md#current-phase-release-and-closure--2026-10-07)
records the authority, native evidence, repaired causes and validation limits.
Five nonblocking Hygiene findings are persisted in the
[canonical follow-up journal](../journal/2026/10/2026-10-01-phase-69.7-hygiene-follow-up.md);
no Development Candidate or unpersisted accepted finding remains. CBD stays
excluded/HANDED_OFF_UNVALIDATED; its unfinished runtime acceptance is owned
by the regular `textus-cbd-support` repository and is not claimed passed.

This closes the retained CNCF Phase 69 sequence and supersedes the earlier
69.7 planned/not-started and aggregate-pending pointers. This navigation update
starts no successor and makes no publication or remote-sync claim.
## Phase 96 Closure — 2026-10-17

[Phase 96](../phase/phase-96.md) and its
[checklist](../phase/phase-96-checklist.md) close the separate semantic View,
Logical UI definition and Display runtime/protocol contract, component-scoped
DisplayService, canonical mutation/Business reload and optional Presentation
Context. All 54 outcomes and thirteen original acceptance criteria are retained.
Eleven ordinary delivery commits, the sole comprehensive Phase review, two
converging focused closure reviews and actual final repository-full validation
are recorded in the [acceptance journal](../journal/2026/10/2026-10-17-phase-96-final-acceptance.md).
All seventeen mandatory native PostgreSQL suites passed in the final full run;
SQL NULL omits Record attributes while preserving physical SQL NULL.

The distinct local release binds `phase96-final-closure-20261017-001@1`. The accepted canonical journals
retain 25 Hygiene records and one Development Candidate, with no unpersisted
records. Main integration, push and public publication are not included.
Editing Studio Phase 2 owns application semantics, app Phase 4 prototype feedback
and app Phase 5 real-server aggregate/E2E acceptance. Those consumer boundaries
are not accepted or started here. The older strategy snapshots above remain
historical; no unrelated Phase status or successor plan is changed.

## Phase 103 Closure — 2026-10-19

[Phase 103](../phase/phase-103.md) and its
[checklist](../phase/phase-103-checklist.md) are CLOSED for the versioned
Validation/Test Metadata ABI, deterministic real operation discovery, pure
purpose/feature selection and typed exact zero-input operation binding.
Normalized CML equivalence and the shared synthetic static-consumer fixture
preserve Cozy syntax/generator and cbd-support static-analysis ownership.
Actual isolated K2/L3 sm-workflow consumer acceptance supplies the runtime
connection; neither the dirty consumer primary tree, whole Phase 6.2 nor
separately scoped nonempty typed-input work is accepted here.

The four accepted local Step commits are
`ac443ed353cc682251e4d17bf4e64a1285955798`,
`2ec6da1265d14430cf522443869a0b9b2647ea00`,
`1df07da9be8716edf0e0462bcba221ca8d020c60` and
`c456f09c9ddd67f3746500381d8f7b30be538d57`. Focused004 passed 173/173 tests
across 21 suites. Required full002 passed compilation and 6,853/6,853 tests
across 861 suites with no failures or aborts, five canceled, one ignored and
46 pending; native PostgreSQL/MySQL both ran, SBT/wrapper exit 0 and lock
released. The sole comprehensive Phase review passed without Current Boundary
Blockers or evidence gaps. The [closure journal](../journal/2026/10/2026-10-18-phase-103-validation-metadata.md)
retains the earlier failures and acceptance history.

Five nonblocking Hygiene follow-ups remain OPEN in the
[canonical journal](../journal/2026/10/2026-10-18-phase-103-hygiene-follow-up.md);
there are no Development findings or unpersisted accepted items. At preparation
of this closure record, the distinct final local release commit is pending parent
execution and committed-tree verification; its actual outcome belongs to the
native commit receipt. This closure starts no successor or remote
publication and leaves the other Phase histories unchanged.

## Phase 116 — Managed CAR/SAR Cache (closed 2026-10-23)

[Phase 116](../phase/phase-116.md) and its
[checklist](../phase/phase-116-checklist.md) establish reusable archive extraction
as a managed cache under `~/.cncf/cache`, separate from original CAR/SAR archives
and mutable WorkArea execution files. The
[specification](../spec/car-sar-cache-management.md) and
[design](../design/car-sar-cache-management.md) define immutable generations,
runtime/JVM leases, atomic publication and unused-entry collection.

Delivery prioritizes the connected CAR route: two consumers share one expansion,
one can close without breaking the other, and collection becomes possible only
after the final lease ends. Cross-JVM protection is part of that main route.
SAR composition, source-generation changes, interrupted staging and bounded
capacity operations follow. Retain current/reusable original archives for offline
re-extraction by default; ordinary source eviction has its own explicit policy.
SNAPSHOT switches its current immutable generation under a short coordinate
update lock; generation usage locks retain old payloads only during actual use.
Unused superseded payloads are reclaimed at replacement or final release, with
retryable recovery rather than historical retention.

Reuse existing repository selection, admission and resource authorization. The
WorkArea incident repair and evidence remain the baseline, not proof that cache
reuse is implemented. Preserve active work and histories; do not automatically
sweep old unleased temporary directories. Phase 112 documentation projection is
related but is not a prerequisite.
The [handoff journal](../journal/2026/10/2026-10-21-car-sar-managed-cache-plan.md)
records the decision, implementation order and same-Session completion.

All seven Steps are accepted and committed. Required repository-full validation
and final integrated review are accepted, and the existing native Session
returned `Terminal / completed` after actual Human adoption of local completion.
[Final acceptance](../phase/phase-116.md#final-phase-acceptance--2026-10-23)
preserves the reviewed candidate, history and repair counts. Workflow repository
synchronization is independently deferred and does not reopen the Phase; ordinary
GitHub synchronization remains a separate operation. No successor Phase starts.
