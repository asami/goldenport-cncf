# CNCF Safety Sandbox and External Container Images

Date: 2026-12-04 (Asia/Tokyo)
Status: Agreed design direction; no product adoption or runtime verification

## Decision

Keep normal operation self-contained in CNCF. For trusted CARs that may
contain defects, CNCF owns loading admission, Operation-scoped capabilities
and managed effects through UnitOfWork or equivalent framework paths. Inputs
remain untrusted even when the CAR is trusted. A dedicated sandbox product is
not a dependency of this baseline. JVM-level Safety Sandbox is not containment
for hostile code.

When CNCF starts an untrusted or otherwise isolation-requiring external tool
from a Docker image, run it behind a hard-isolation boundary separate from
the CNCF process. An image is a distribution format, not proof of isolation.
CNCF decides whether the approved invocation may run; the isolated runtime
enforces the granted execution boundary. Grant only required files and
network destinations. Do not hand the workload ambient host credentials or
the host Docker socket. Any explicitly needed service credential should be
mediated and bound to its approved destination. Keep the same capability
semantics across backends; if the required isolation cannot be provided, do not
run the workload in the JVM or degrade to a weaker execution path.

Distinguish workload trust from image origin. A reviewed, digest-pinned
database or similar infrastructure image can use normal deployment controls
under operator management. Merely being third-party does not require a
dedicated sandbox product, and a pinned digest alone does not establish trust.
This decision does not alter the current Mac mini and Cloudflare deployment.

## Phase 110 follow-up

- P110-06/07: The caller may narrow, not widen, the admitted effect scope.
  Treat approved destinations and credential bindings together; recheck
  redirected requests and withhold credentials from unauthorized origins.
- P110-08/09: Keep CAR admission and the hard-isolation handoff distinct.
  Record the policy, selected runtime profile and image identity where relevant.
- P110-11: Use disposable fixtures and dummy credentials to verify that the
  accepted path works, access to host secrets and unauthorized egress are
  denied, and the temporary workspace is cleaned up. Treat an unsupported
  isolation profile as an unmet gate, not a pass.

Use a restricted Docker profile as the comparison baseline, not as an assumed
security guarantee. Compare OpenSandbox if repeatable provisioning at scale
becomes necessary, and Docker Sandboxes if dedicated local tool isolation and
policy management become valuable. Compare actual enforcement, resource
limits, evidence and lifecycle overhead before making a product choice. No
sandbox backend is selected here.

## References

- [CNCF Safety Sandbox Architecture](../../../design/safety-sandbox-architecture.md)
  and [Phase 110](../../../phase/phase-110.md): existing trust model, loading
  admission, runtime effect scope and hard-isolation handoff.
- [OpenSandbox 1.3.0 release (2026-11-30)](https://github.com/opensandbox-group/OpenSandbox/releases/tag/release-1.3.0):
  reference for managed egress and cross-origin token handling. Its forward
  mode is opt-in and not compatible with every runtime or policy combination.
- [Docker Sandboxes 0.55.0 security update](https://docs.docker.com/security/security-announcements/#docker-sandboxes-0550-security-update-cve-2026-136998):
  reference for binding mediated credentials to their approved destination.
  This notice concerns Docker Sandboxes, not ordinary Docker Engine.
