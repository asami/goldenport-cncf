# Phase 125 — Multi-language CAR Components

status=planned
planned_at=2026-12-14
execution_started=false
owner=CNCF

Progress: [Phase 125 checklist](phase-125-checklist.md).

## Goal

Establish CAR as a language-independent unit of component specification, distribution and assembly. Scala remains the primary implementation and advanced development-harness optimization target. TypeScript is the second strategic application-development target; Python and Java remain extension candidates. Do not require Scala-equivalent semantic repair or inference optimization for other languages.

## Delivery groups

| Step | Work | Observable outcome |
| --- | --- | --- |
| P125-01 | Inventory existing CAR metadata, documentation, distribution and Assembly contracts | Reuse existing formats and identify only necessary extensions; preserve existing Scala CAR compatibility |
| P125-02 | Language-independent component contract | Component/Service/Operation identity, version, dependencies, typed I/O, capabilities, lifecycle and CML/SmartDox documentation use common contracts |
| P125-03 | TypeScript payload and execution profile | Compile TypeScript to JavaScript; evaluate embedded GraalJS/Polyglot and controlled Node.js Docker execution; qualify one route with actual isolation and capability enforcement |
| P125-04 | Distribution and assembly | Package, publish, resolve, verify, load and assemble TypeScript CAR with existing Scala CARs; retain provenance and dependency/version constraints |
| P125-05 | Generation and basic validation | Coordinate Cozy CML generation and Takumi/sm-workflow build, test and contract checks; accept externally generated implementations meeting the same contract |
| P125-06 | Qualification and extension plan | Demonstrate mixed-language operation, failures, authorization, TRACE and lifecycle; document Python/Java extension candidates |

## Architecture and scope

Keep one CNCF runtime and one logical component model. Do not build a separate TypeScript CNCF runtime as a prerequisite. Existing CAR metadata/documentation and distribution are the starting point, not a replacement archive format. Runtime-specific payloads and execution profiles may differ. Exact manifest and ABI changes are P125-01/02 outputs.

Reuse Phase 118 external execution and Phase 110 safety sandbox; Docker is the default for unqualified external code. GraalJS is a candidate, not an approved isolation boundary; embedded execution requires explicit qualification, host access restrictions, resource controls and lifecycle handling. Node-specific libraries may require Docker. Wasm/LLVM and GraalPy are future candidates, not first-route dependencies.

Scala retains Metals/BSP/Scalafix and advanced repair/context/routing optimization. Other languages use existing ecosystem tooling; advanced semantic enrichment, deterministic repair frameworks and inference cost optimization are optional, not acceptance requirements. Basic build/test and contract verification remain mandatory.

## Schedule

Deferred strategic development; no execution or Session starts. Preserve current priorities and demo commitments. Coordinate with Cozy and sm-workflow Phase 36; do not block Phase 36 or existing Scala delivery on this Phase. Exact execution order and downstream generation phases will be decided when activated.
