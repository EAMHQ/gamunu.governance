# API Security and Correctness Review

**Review date:** 2026-12-01
**Scope:** HTTP controllers, request flows, and their authorization boundaries in
the repository at the time of the initial review. This is a historical review
snapshot; the remediation status below reflects the current working tree.

## Summary

The review found one critical authentication bypass condition, three high
severity authorization/integrity issues, and several medium severity access
control, contract, validation, and transport concerns. The most urgent issue is
the guided-mode development token endpoint: guided mode is enabled by the
checked-in default configuration, and the endpoint can mint tokens without
authentication using a fixed development key.

The findings below are based on source inspection. They are not a live
penetration test, and no exploit payloads were executed.

| # | Severity | File | Lines | Vulnerability | Confidence |
|---|----------|------|-------|---------------|------------|
| 1 | 🔴 CRITICAL | src/main/java/com/gamunu/governance/identity/DevTokenController.java | 13-47 | When guided mode is enabled, an unauthenticated caller can mint tokens with caller-selected tenant and clearance claims using a fixed development signing secret. | 10/10 |
| 2 | 🟠 HIGH | src/main/java/com/gamunu/governance/resilience/ChatbotControlController.java | 29-37 | Any authenticated user can modify a caller-selected tenant's chatbot policy without an administrator role or tenant ownership check. | 10/10 |
| 3 | 🟠 HIGH | src/main/java/com/gamunu/governance/proxy/ChatProxyController.java | 68-80 | Client-controlled `X-Gamunu-Tenant` is used in audit context while policy identity is resolved separately from verified JWT claims, enabling cross-tenant audit/telemetry misattribution. | 10/10 |
| 4 | 🟠 HIGH | src/main/java/com/gamunu/governance/mcp/McpGovernanceController.java | 155-184 | Any authenticated user in a tenant can approve or reject pending MCP actions without reviewer-role validation. | 9/10 |
| 5 | 🟡 MEDIUM | src/main/java/com/gamunu/governance/compliance/ComplianceTelemetryController.java | 48-84 | Any tenant user can acknowledge alerts and submit caller-controlled telemetry that influences compliance/drift evaluation. | 9/10 |
| 6 | 🟡 MEDIUM | src/main/java/com/gamunu/governance/audit/AuditChainVerifier.java | 27-35 | An authenticated caller can query audit-chain integrity for arbitrary tenant IDs; no tenant or audit-role check is applied. | 10/10 |
| 7 | 🟡 MEDIUM | src/main/java/com/gamunu/governance/mcp/McpGovernanceController.java | 155-184 | Approval records a decision but does not execute or replay the pending tool call, so approval does not mean the requested operation completed. | 9/10 |
| 8 | 🟡 MEDIUM | src/main/java/com/gamunu/governance/proxy/ChatProxyController.java | 125-129, 218-223 | Upstream error semantics are inconsistent: streaming failures may become HTTP 200 SSE notices, while upstream HTTP client errors are converted to 502. | 9/10 |
| 9 | 🟡 MEDIUM | src/main/java/com/gamunu/governance/resilience/ChatbotControlController.java | 29-37 | Missing or invalid state values are not validated before use and can produce server errors rather than a client 400 response. | 9/10 |
| 10 | 🟡 MEDIUM | src/main/java/com/gamunu/governance/mcp/McpGovernanceController.java | 228-232 | MCP configuration accepts plain HTTP URLs, which can expose prompts or configured bearer credentials if used outside a trusted local network. | 9/10 |

## Finding details

### 1. Unauthenticated development-token minting — Critical

The development token controller is conditionally registered when
`gamunu.setup.guided-mode=true`. The security configuration permits
`/api/v1/dev/**` without authentication, and the token issuer uses a fixed
development signing key and copies caller-supplied identity attributes into
the token. The checked-in `application.yml` enables guided mode by default.

**Impact:** If deployed with guided mode enabled, an unauthenticated caller can
obtain a token that the gateway accepts and select identity claims such as
tenant and clearance.

**Recommended remediation:** Make guided mode unavailable in production
builds/profiles, fail startup if it is enabled outside an isolated development
profile, remove the public token minting route from production, and use only
customer OIDC tokens in deployed environments. Do not rely on operators
remembering to override an unsafe default.

### 2. Chatbot control lacks tenant and role authorization — High

`POST /api/v1/control/chatbots/state` uses `tenantId` and `policyName` from its
request body to update a policy. It does not derive tenant scope from the
verified JWT and does not check for a governance-admin/reviewer role.

**Impact:** Any authenticated user accepted by the issuer may change another
tenant's chatbot policy, including kill, throttle, or reroute states.

**Recommended remediation:** Derive tenant scope from verified caller claims,
require a dedicated administrative role, validate the requested policy belongs
to that tenant, and test cross-tenant and non-admin denials.

### 3. Chat audit tenant is client-controlled — High

The chat controller constructs `GovernanceContext` using the optional
`X-Gamunu-Tenant` header. The policy engine independently resolves the tenant
from verified caller claims. The audit sink persists the context tenant and
uses it for inventory/telemetry updates.

**Impact:** An authenticated user may attribute audit and telemetry effects to
a tenant different from the one used for policy evaluation, compromising
tenant-level evidence and monitoring.

**Recommended remediation:** Build the context tenant from verified caller
claims. Ignore the header or reject requests when it conflicts with the
verified tenant. Add a regression test that verifies header tampering cannot
change the audit tenant.

### 4. MCP approval has no reviewer-role gate — High

The approval decision route authenticates the caller and scopes the update to
the caller's tenant, but does not check the reviewer's governance role.

**Impact:** A regular tenant user can approve or reject a pending action that
was intended to require supervisor oversight.

**Recommended remediation:** Require a specific reviewer/admin role. Bind the
decision to the pending request's trace, tool, arguments digest, requester,
tenant, and expiry. Use an atomic one-time decision/execution state transition.

### 5. Alert acknowledgement and telemetry are user-controlled — Medium

The compliance controller scopes records to the caller's tenant, but any
authenticated tenant user may acknowledge an alert or submit telemetry values
such as model, latency, outcome, and sample text. The telemetry submission
immediately triggers evaluation.

**Impact:** Users may suppress alerts or introduce misleading measurements and
false positives into compliance/drift reporting.

**Recommended remediation:** Restrict acknowledgement to a compliance reviewer
role. Accept telemetry only from trusted service identities or authenticated
server-side sources, validate values, and avoid using caller-supplied outcomes
as authoritative operational evidence.

### 6. Audit-chain endpoint allows cross-tenant probes — Medium

The audit verification endpoint uses a path-provided tenant ID and does not
compare it with the authenticated caller's tenant or require an audit role.

**Impact:** Authenticated users can query the integrity status and sequence
information of other tenants' audit records.

**Recommended remediation:** Derive the tenant from verified claims and require
an appropriate audit role. If cross-tenant audit is needed for platform
operators, implement an explicit privileged role and record that access.

### 7. MCP approval is not connected to execution — Medium

The decision endpoint updates an approval row's status. The controller does
not resume or replay the original tool call after approval.

**Impact:** Clients may treat an `APPROVED` response as confirmation that the
tool ran, although the operation was only marked approved.

**Recommended remediation:** Either document the endpoint strictly as
decision-recording, or implement an auditable execution/replay workflow bound
to the original request, with idempotency, expiry, and one-time consumption.

### 8. Upstream error response semantics vary — Medium

Streaming provider failures may be encoded as an SSE notice after returning
HTTP 200, while the standard response path maps upstream HTTP errors (including
client errors) to a gateway 502 response.

**Impact:** Clients may misinterpret provider errors, retry incorrectly, or
lose the upstream failure status.

**Recommended remediation:** Define a stable error contract. Preserve or
deliberately map upstream statuses consistently, and document a structured SSE
error event for failures after streaming has started.

### 9. Chatbot control request validation is incomplete — Medium

The control endpoint dereferences `state` and updates rows without validating
required fields or whether a reroute target is valid for `REROUTE`.

**Impact:** Malformed requests may cause server errors or persist incomplete
control state rather than returning a clear client error.

**Recommended remediation:** Add request validation for required fields,
supported state transitions, policy name, tenant, and reroute model. Return
HTTP 400 for invalid input and test each rejected case.

### 10. MCP transport may be cleartext — Medium

Configured MCP destinations are accepted when they use either HTTP or HTTPS.
The controller can attach a configured bearer token to that destination.

**Impact:** If a production destination uses HTTP across an untrusted network,
prompts, tool arguments, responses, and the configured bearer credential may be
observable or modified in transit.

**Recommended remediation:** Require HTTPS for non-loopback production
destinations. Make any HTTP exception explicit, local-only, and disabled by
default.

## Verification performed

- Ran `.\mvnw.cmd test`.
- Result: **6 tests passed, 0 failures, 0 errors, 0 skipped**.
- The Spring application context started against the available local PostgreSQL
  16 database and Flyway reported all six migrations up to date.
- The existing tests cover application context/chat-envelope behavior,
  verified identity, and policy-engine behavior. They do **not** exercise every
  HTTP endpoint or cover the authorization cases listed above.
- No live OIDC provider, AI provider, MCP server, or production-like ingress was
  used. Therefore endpoint behavior is not certified end to end by this review.

## Recommended fix order

1. Disable/remove public guided token minting in production and make unsafe
   guided-mode configuration fail closed.
2. Fix chatbot control authorization and tenant scope.
3. Use JWT-derived tenant identity for chat audit and telemetry context.
4. Require reviewer authorization for MCP approvals and define whether approval
   triggers execution.
5. Add role/tenant controls to audit and compliance endpoints.
6. Normalize API validation, error contracts, and production transport policy.
7. Add endpoint-level tests for authorization, validation, success, and error
   paths before release.

## Remediation status

The following status was checked against the current working tree. The focused
security regression tests pass; the full application-context tests still need
an available PostgreSQL service to run.

| # | Status |
|---|---|
| 1 | **Fixed:** guided mode is disabled by default, available only with the `dev` profile and loopback binding, and uses a random process-local signing key. |
| 2 | **Fixed:** chatbot controls require reviewer/admin authority and the verified tenant; required values and reroute targets are validated. |
| 3 | **Fixed:** chat governance/audit context comes from verified JWT claims; a conflicting tenant header is rejected. |
| 4 | **Fixed:** MCP approval decisions require reviewer/admin authority and remain scoped to the reviewer's tenant. |
| 5 | **Fixed:** alert acknowledgement is reviewer/admin-only; telemetry submission requires a trusted telemetry-ingestor role and validates latency/model input. |
| 6 | **Fixed:** public audit verification requires reviewer/admin authority and the caller's own tenant. Internal compliance posture aggregation uses a separate service path. |
| 7 | **Retained and documented:** approval records a decision only; it does not execute or replay the pending tool call. This is a workflow limitation, not an authorization bypass, and no new replay behavior was added to avoid altering business semantics. |
| 8 | **Partially addressed:** failures before an SSE response starts return structured JSON; failures after it starts emit an SSE notice. Upstream HTTP errors continue to map to gateway errors, so clients should follow the documented gateway contract rather than expect provider status preservation. |
| 9 | **Fixed:** chatbot control requests validate tenant, policy, state, and the required reroute model. |
| 10 | **Fixed:** configured MCP endpoints require HTTPS, except HTTP endpoints on loopback for local development. |

Focused tests added for the authorization, tenant isolation, guided-mode,
request-validation, and MCP-transport controls. A full test run is still
required in an environment where PostgreSQL is available.
