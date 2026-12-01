# External API endpoints, payloads, and request flows

This guide describes the HTTP API implemented in the current repository. It is
for application developers, operators, and governance reviewers who need to
know what to call, what data to send, what to expect back, and when an endpoint
is useful.

The examples use placeholder values. Never paste real access tokens, provider
keys, or personal/sensitive prompts into documentation, support tickets, or
public logs.

## 1. Base URL and authentication

The service listens on port `8080` by default. In a real deployment, call it
through the customer's TLS-protected ingress, for example:

```text
https://governance.example.com
```

Most routes require a valid Bearer token (OIDC in normal/server mode):

```http
Authorization: Bearer <OIDC_ACCESS_TOKEN>
Content-Type: application/json
```

The current `application.yml` property default is guided authentication on,
but the application only permits it in the loopback-bound `dev` profile.
Without that profile, leaving guided mode on causes startup to fail closed.
For isolated local development, activate the `dev` profile; there
`POST /api/v1/dev/token` mints an evaluation token without authentication.
Its process-local random signing key means tokens stop working after restart.
Set `GAMUNU_SETUP_GUIDED_MODE=false` explicitly in shared or production
deployments and configure the production OIDC issuer.

The verified JWT may provide these claims used by the application:

| Claim | Use |
| --- | --- |
| `sub` | Authenticated subject identity. |
| `email` or `preferred_username` | Corporate email/domain checks and owner identity. |
| `gamunu_tenant` | Trusted JWT claim for tenant context. Its value must match the database `tenants.tenant_id`; `tenant_id` is not the JWT claim name. |
| `department` | Department access check. |
| `clearance` | `PUBLIC`, `INTERNAL`, `CONFIDENTIAL`, or `RESTRICTED` authorization comparisons. |
| `client_surface` | One of `BROWSER`, `DESKTOP`, `MOBILE`, `AGENT_MCP`, or `UNKNOWN`; the MCP proxy sets its route surface to `AGENT_MCP`, so a token claim cannot mislabel an MCP call. |
| `msp_org_id` | Optional MSP parent check. |
| `roles` / `role` | Governance reviewer/admin permissions and trusted telemetry-ingestor permission. |

Reviewer-only operations require one of `GOVERNANCE_ADMIN`,
`GOVERNANCE_REVIEWER`, `GOVERNANCE:ADMIN`, or `GOVERNANCE:REVIEW` (including
the supported `ROLE_` and `SCOPE_` forms). Telemetry submission requires
`GOVERNANCE_TELEMETRY_INGESTOR` (including supported `ROLE_` and `SCOPE_`
forms). Map these authorities only from trusted identity-provider claims.

The token's issuer must match `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI`.
The token should be created by the customer's identity provider; do not make
your own production tokens.

## 2. Quick endpoint index

| Method and path | Request body | Typical use |
| --- | --- | --- |
| `POST /v1/chat/completions` | OpenAI-compatible chat JSON | Governed chat completion and streaming proxy. |
| `POST /v1/mcp/proxy` | MCP JSON-RPC 2.0 JSON | Filter tool discovery and govern tool calls. |
| `POST /api/v1/mcp/approvals/{approvalId}/decision` | `{"decision":"APPROVED"}` or `{"decision":"REJECTED"}` | Record a decision on a pending MCP approval. |
| `POST /api/v1/control/chatbots/state` | Tenant, policy, state, optional reroute model | Change a policy's runtime chatbot state. |
| `GET /api/v1/audit/verify/{tenantId}` | None | Verify a tenant's persisted audit hash chain. |
| `GET /api/v1/ops/support-bundle` | None | Download a ZIP of selected runtime diagnostics. |
| `GET /api/v1/inventory/assets` | None | List the authenticated tenant's model assets. |
| `GET /api/v1/inventory/factsheets/{modelIdentifier}` | None | Get a generated factsheet for an inventory model. |
| `POST /api/v1/inventory/assets/{modelIdentifier}/lifecycle` | Stage and optional metadata | Governance reviewer updates an asset's lifecycle. |
| `GET /api/v1/compliance/posture` | None | Get a summary of mapped governance evidence. |
| `GET /api/v1/compliance/risk-register` | None | Get per-asset dynamic risk assessments. |
| `GET /api/v1/compliance/alerts` | None | List recent tenant alerts. |
| `POST /api/v1/compliance/alerts/{alertId}/acknowledge` | None | Acknowledge one alert. |
| `POST /api/v1/compliance/telemetry/evaluate` | Model, latency, outcome, optional sample | Submit a sample to the in-memory drift/fairness monitor. |
| `POST /api/v1/dev/token` | Evaluation identity fields | Mint a local-only token when guided mode is on. |
| `GET /actuator/health` | None | Health check; permitted without authentication. |
| `GET /actuator/health/liveness` | None | Liveness probe; permitted without authentication. |
| `GET /actuator/health/readiness` | None | Readiness probe; permitted without authentication. |
| `GET /actuator/info` | None | Actuator information; requires authentication in the current security configuration. |
| `GET /actuator/prometheus` | None | Prometheus metrics; requires authentication in the current security configuration. |

Unless noted otherwise, application APIs require an authenticated JWT. The
global security configuration does not make every authenticated caller an
administrator; endpoint-specific authorization varies and is called out below.

## 3. Chat completion proxy

### `POST /v1/chat/completions`

**Useful when:** An application already sends OpenAI-compatible chat requests
and should route through Gamunu's policy checks, model lifecycle gate, prompt
inspection, resilience controls, response processing, and audit event path.

**Headers**

- `Authorization: Bearer <OIDC_ACCESS_TOKEN>` is required by the security
  filter, except for requests authenticated with a local dev token in isolated
  guided mode.
- `Content-Type: application/json`.
- The JWT must contain the verified `gamunu_tenant` claim. `X-Gamunu-Tenant`
  is optional, but if supplied it must exactly match that claim; it cannot
  select another tenant.
- The response includes `X-Gamunu-Trace-Id` for support correlation.

**Request body**

```json
{
  "model": "gpt-4o-mini",
  "messages": [
    {"role": "user", "content": "Summarize this approved test text."}
  ],
  "stream": false,
  "user": "example-user"
}
```

`model`, `messages`, `stream`, and `user` are recognized fields. Unknown
top-level fields (for example `temperature`, `max_tokens`, or provider-specific
fields) are retained and forwarded. The full message schema is passed to the
upstream; this guide's message is only an example.

For server-sent event streaming, set `"stream": true`. The response content type
is `text/event-stream`; clients must consume `data:` events until `[DONE]`.

**Flow**

1. Spring Security validates the JWT.
2. The gateway creates a trace ID and builds a governance context.
3. The policy engine resolves the authenticated caller's tenant and model
   policy, applies relevant identity/ABAC, chatbot-state, rate, model lifecycle,
   and inbound data checks.
4. If allowed, the gateway sends the request to the configured upstream base
   URL plus `/v1/chat/completions`.
5. It streams or returns the provider response and queues a completion event
   for audit/telemetry.

The gateway requires `GAMUNU_UPSTREAM_API_KEY` and uses it for the primary
provider. It never forwards the caller's OIDC access token. A configured
fallback requires a distinct `GAMUNU_UPSTREAM_FALLBACK_API_KEY`.

**Responses and errors**

- Successful non-streaming response: provider JSON response and provider
  status.
- Successful streaming response: `text/event-stream`.
- Policy denial: JSON shaped like
  `{"error":{"code":"...","message":"...","gamunu_trace_id":"..."}}`, with the
  policy's HTTP status (for example 403 or 422).
- Capacity/circuit-breaker denial: HTTP 503 with
  `upstream_capacity_or_circuit_open`.
- Upstream/preparation failures may be returned as HTTP 502. Some streaming
  errors are represented as an SSE notice after an HTTP 200 has begun.

The governance and audit context uses the verified JWT tenant and subject. The
request body's `user` is forwarded as provider payload data, not caller
identity. A mismatched `X-Gamunu-Tenant` returns 403. Standard non-stream
responses redact supported patterns in message `content`, `text`, `refusal`,
and tool-call `arguments`; unknown response shapes and unrecognized sensitive
patterns may pass through.

## 4. MCP proxy and approval flow

### `POST /v1/mcp/proxy`

**Useful when:** An agent client needs a controlled route to configured MCP
servers. The gateway filters `tools/list` and governs `tools/call`.

**Headers**

- `Authorization: Bearer <OIDC_ACCESS_TOKEN>`.
- `Content-Type: application/json`.
- `X-Gamunu-Mcp-Server: <configured-server-name>` selects a server name, not
  an arbitrary URL. If omitted, the default name is `default-mcp`.
- Optional `X-Gamunu-Session-Id` tracks the per-session tool-call loop limit.

**Discover allowed tools**

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/list",
  "params": {}
}
```

The gateway calls the selected configured MCP server and returns its response
with disallowed tools removed. A missing/unconfigured server or malformed
upstream response fails rather than selecting a client-provided destination.

**Call a tool**

```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "tools/call",
  "params": {
    "name": "get_customer_profile",
    "arguments": {
      "customer_id": "example-123"
    }
  }
}
```

The arguments must be a JSON object if supplied. The gateway checks the
caller's tenant identity and department, a cached tenant/server/tool rule,
per-tool caller clearance and autonomous-agent permission, the tool's
administrator-approved JSON Schema, a small set of destructive SQL/shell
patterns, and critical-secret patterns. It applies a
maximum of 10 tool calls per session/subject in a 15-minute window. Allowed
calls are sent to the configured server; incoming user JWTs are not forwarded,
though a configured per-server bearer credential can be used.

Possible outcomes:

- Allowed: the upstream MCP JSON-RPC response/status is returned.
- Blocked: an HTTP error and JSON-RPC error object, commonly 403, 422, or 429.
- Human approval required: HTTP 202 and a response similar to:

  ```json
  {
    "jsonrpc": "2.0",
    "id": 2,
    "result": {
      "status": "PENDING_HUMAN_APPROVAL",
      "approvalId": "00000000-0000-0000-0000-000000000000",
      "message": "Approval is required.",
      "gamunuTraceId": "trace-id"
    }
  }
  ```

The approval ID and message are generated values; the sample UUID is illustrative.

### `POST /api/v1/mcp/approvals/{approvalId}/decision`

**Useful when:** A reviewer records an approve/reject decision for a pending
approval created by a tool call.

**Request**

```json
{"decision":"APPROVED"}
```

Allowed values are `APPROVED` and `REJECTED` (case-insensitive). The caller must
be authenticated and hold governance reviewer/admin authority; the update is
restricted to the caller's tenant and a row still in `PENDING`. The MCP
governance license feature must also be enabled.

For `REJECTED`, the gateway records the rejection and returns:

```json
{
  "approvalId": "00000000-0000-0000-0000-000000000000",
  "status": "REJECTED",
  "reviewedBy": "reviewer@example.com"
}
```

For `APPROVED`, the gateway durably records the authorization, moves the
approval to `EXECUTING`, and submits the stored tool name and sanitized
arguments to the configured MCP server. On a successful MCP HTTP response, the
upstream JSON-RPC response is returned and the stored status becomes
`EXECUTED`; a non-2xx upstream response is returned and the status becomes
`EXECUTION_FAILED`.

If the gateway cannot determine whether the MCP server performed an action,
the response has HTTP 502 and status `EXECUTION_UNKNOWN`. The gateway does not
retry that action. Check the MCP server before taking any further action. If
the action may have run but audit confirmation failed, the endpoint returns
HTTP 503 and marks the result unknown when possible.

Invalid UUID/decision returns 400, a missing/other-tenant/non-pending approval
returns 404, a race to claim an approval returns 409, a missing caller returns
401, and a caller without reviewer authority or the required license feature
returns 403.

## 5. Chatbot control

### `POST /api/v1/control/chatbots/state`

**Useful when:** An operator needs to set a policy to `ACTIVE`, `REROUTE`, or
`KILLED`. `THROTTLED` is a legacy state and does not apply a lower RPM limit.

**Request**

```json
{
  "tenantId": "customer-a",
  "policyName": "default-enterprise-guardrail",
  "state": "KILLED",
  "rerouteModel": null
}
```

Fields:

- `tenantId`: tenant whose policy row is updated.
- `policyName`: exact existing policy name.
- `state`: `ACTIVE`, `THROTTLED`, `REROUTE`, or `KILLED`. `THROTTLED` uses the
  same configured per-user RPM limit; it does not lower that limit.
- `rerouteModel`: optional target model, meaningful for `REROUTE`.

On success the route returns `status: UPDATED`, the supplied tenant/policy,
state, and a `rerouteModel` string (empty when omitted). It increments the
policy version, writes the row to PostgreSQL, and refreshes the policy cache on
the current node. Other nodes refresh on their scheduled interval.

This route requires governance reviewer/admin authority. The request's
`tenantId` must match the verified caller tenant; a mismatch returns 403.
Missing required fields or a missing `rerouteModel` for `REROUTE` returns 400.

## 6. Audit verification and support diagnostics

### `GET /api/v1/audit/verify/{tenantId}`

**Useful when:** An authorized operator or auditor needs to check whether the
persisted audit sequence and SHA-256 hash links are intact.

Example:

```http
GET /api/v1/audit/verify/customer-a
Authorization: Bearer <OIDC_ACCESS_TOKEN>
```

Response shape:

```json
{
  "tenantId": "customer-a",
  "intact": true,
  "recordsVerified": 120,
  "brokenAtSeqNum": null,
  "failureReason": "All records cryptographically verified."
}
```

The caller must hold governance reviewer/admin authority and the path tenant
must match the caller's verified tenant; missing identity returns 401 and an
unauthorized role or tenant returns 403. An altered row, broken link, sequence
gap, or missing/invalid Ed25519 checkpoint signature returns `intact: false`,
the verified count, the sequence where verification stopped, and a reason.
Checkpoint verification requires the matching public key to be configured.

### `GET /api/v1/ops/support-bundle`

**Useful when:** Support needs selected runtime health diagnostics, especially
in a restricted or air-gapped environment.

No request body. Returns a ZIP attachment named
`gamunu-support-bundle.zip`, containing:

- `diagnostics-sanitized.json`: runtime mode, upstream base URL, whether an API
  key is configured (not its value), database reachability, circuit-breaker
  state, dropped audit count, audit checkpoint public key, license state, Java
  version, CPU count, and free memory at generation time.
- `README-CUSTOMER-REVIEW.txt`: reminder to inspect the bundle before sharing.

The endpoint requires authentication but does not apply tenant-specific or
support-role authorization. Keep it private and review the archive before
sharing it outside the customer environment.

## 7. AI asset inventory

### `GET /api/v1/inventory/assets`

**Useful when:** A governance user wants the model inventory for the tenant in
their verified identity.

Returns an array of asset records. Fields include `assetId`, `tenantId`,
`modelIdentifier`, `providerName`, `businessOwnerEmail`, `lifecycleStage`,
`riskTier`, `intendedPurpose`, `totalRequests`, `piiIncidents`, and
`avgLatencyMs`. An unknown model encountered by the gateway can be recorded
as `SHADOW_UNAPPROVED` asynchronously; it may not appear in the first
immediate read.

### `GET /api/v1/inventory/factsheets/{modelIdentifier}`

**Useful when:** A governance reviewer needs the generated summary for an
already registered tenant model.

Returns a factsheet with `factsheetStandard`, `assessmentType`,
`assessmentDisclaimer`, asset and model identifiers, provider, accountable
owner, lifecycle, risk classification, intended purpose, live request/PII/
latency telemetry, and `auditReadinessStatus`. The readiness status is
`INDICATORS_MET_NOT_CERTIFICATION` or `ACTION_REQUIRED`. Returns 404 when the
model isn't in the in-memory inventory cache.

The readiness string is a computed application summary, not an external
certification or guarantee of regulatory compliance.

### `POST /api/v1/inventory/assets/{modelIdentifier}/lifecycle`

**Useful when:** A governance reviewer updates the lifecycle or business
metadata for an existing model.

Request example:

```json
{
  "stage": "PRODUCTION",
  "riskTier": "MEDIUM",
  "businessOwnerEmail": "ai-owner@example.com",
  "intendedPurpose": "Approved internal document summarization"
}
```

`stage` is required and must be `SHADOW_UNAPPROVED`, `DRAFT`, `STAGING`,
`PRODUCTION`, or `DEPRECATED`. `riskTier` is optional and may be `LOW`,
`MEDIUM`, `HIGH`, or `UNACCEPTABLE`. Owner and purpose are optional.

Success response includes `status: LIFECYCLE_UPDATED`, model, new stage, and
approver email. It returns 401 without a caller, 403 without a recognized
governance-reviewer/admin role, 400 for missing/invalid values, and 404 when
the asset doesn't exist. Updates are scoped to the caller's tenant.

## 8. Compliance telemetry and reports

### `GET /api/v1/compliance/posture`

**Useful when:** An operator wants a high-level view of code-generated control
evidence for the caller's tenant.

Returns `generatedAt`, `tenantId`, `assessmentType`, `disclaimer`,
`overallReadinessScorePercent`, `controlsPassed`, and `frameworkMappings`.
Each mapping includes a framework, control ID/title, `PASS` or
`ATTENTION_REQUIRED`, and a summary of the evidence. The result is a heuristic
aggregation of current database/cache values. It is not a certification, audit
opinion, or proof of compliance with a framework.

If a request cannot confirm its required durable audit append, the gateway
returns `503` with error code `audit_unavailable` and `Retry-After: 1` before
the operation proceeds where possible.

### `GET /api/v1/compliance/risk-register`

**Useful when:** A governance user wants per-model risk indicators for their
tenant.

Returns an array of records with `modelIdentifier`, `provider`,
`lifecycleStage`, `declaredRiskTier`, `dynamicOperationalRisk`,
`unacknowledgedAlerts`, and `riskFactors`. Risk labels are computed from
lifecycle, alerts, owner metadata, and PII telemetry; review the factors rather
than treating a label as a full risk assessment.

### `GET /api/v1/compliance/alerts`

**Useful when:** Operators need to review recent drift/fairness alerts. Returns
up to 50 records for the caller's tenant, newest first. The database fields are
returned in snake case: `alert_id`, `model_identifier`, `alert_type`,
`severity`, `observed_value`, `baseline_value`, `details`, `acknowledged`, and
`created_at`.

Alert types include `LATENCY_DRIFT`, `REFUSAL_SPIKE`, and
`FAIRNESS_BIAS_MARKER`. The implemented fairness check is a small lexical
marker check, not a comprehensive bias/fairness evaluation.

### `POST /api/v1/compliance/alerts/{alertId}/acknowledge`

**Useful when:** An operator marks a known alert as reviewed.

No request body. On success:

```json
{
  "alertId": "00000000-0000-0000-0000-000000000000",
  "acknowledged": true
}
```

The update is tenant-scoped from the caller's verified identity. Returns 404
if the UUID does not identify an alert for that tenant. A governance
reviewer/admin role is required; other authenticated callers receive 403.

### `POST /api/v1/compliance/telemetry/evaluate`

**Useful when:** A trusted integration submits a sample observation to the
tenant's short-window drift/fairness monitor.

Request example:

```json
{
  "modelIdentifier": "gpt-4o-mini",
  "latencyMs": 850,
  "outcome": "SUCCESS",
  "sampleText": "Approved synthetic sample text"
}
```

`modelIdentifier` defaults to `gpt-4o-mini`; `outcome` defaults to `SUCCESS`;
`latencyMs` is a `long`; `sampleText` is optional. On success the response is
`{"status":"EVALUATED","tenantId":"..."}`.

The route requires a trusted telemetry-ingestor authority; ordinary authenticated
users receive 403. It records an in-memory observation and triggers evaluation. Background
evaluation also runs on a schedule. The current evaluator compares latency and
refusal rates with stored baselines and checks for a small set of literal bias
markers. Use synthetic/non-sensitive text; this is not a general-purpose text
classification or compliance test endpoint.

## 9. Local guided token endpoint

### `POST /api/v1/dev/token`

This endpoint exists only when the `dev` profile and
`GAMUNU_SETUP_GUIDED_MODE=true` are both active. The dev profile binds the
server to loopback, and the security configuration permits this route only in
that isolated setup. It must not be exposed to customers or public networks.

`email` is required; the other request fields are optional:

```json
{
  "email": "developer@gamunu.io",
  "tenantId": "default-tenant",
  "department": "ENGINEERING",
  "clearance": "CONFIDENTIAL",
  "clientSurface": "BROWSER"
}
```

Defaults are `default-tenant`, `ENGINEERING`, `CONFIDENTIAL`, and `BROWSER`.
The response contains `access_token`, `token_type: Bearer`, and a local-only
note. The token lifetime is one hour. The random HMAC key is process-local and
changes on restart, so tokens are for local testing only, not production
authentication.

## 10. Health endpoint

### `GET /actuator/health`

**Useful when:** A container orchestrator, load balancer, or operator checks
whether the application is healthy. This route is permitted without
authentication. It returns Spring Boot Actuator health JSON; exact component
details depend on runtime configuration.

Liveness/readiness probe support is enabled in the application configuration.
Do not expose management endpoints broadly. The configured web exposure list
includes `health`, `info`, and `prometheus`; only health paths are explicitly
permitted without authentication.

The other exposed Actuator routes are:

- `GET /actuator/health/liveness`
- `GET /actuator/health/readiness`
- `GET /actuator/info`
- `GET /actuator/prometheus`

The liveness and readiness health paths are public like `/actuator/health`.
The info and Prometheus paths require a valid Bearer token under the current
security configuration. Restrict all management routes at the network layer
as well.

## 11. Common call patterns

In PowerShell, store a short-lived access token in the current session instead
of writing it into a script:

```powershell
$BaseUrl = "https://governance.example.com"
$Headers = @{
  Authorization = "Bearer $env:GAMUNU_ACCESS_TOKEN"
}
Invoke-RestMethod -Method Get -Uri "$BaseUrl/api/v1/inventory/assets" -Headers $Headers
```

For JSON requests:

```powershell
$Headers["Content-Type"] = "application/json"
$Body = @{
  model = "gpt-4o-mini"
  messages = @(@{ role = "user"; content = "Use approved non-sensitive test text." })
  stream = $false
} | ConvertTo-Json -Depth 10
Invoke-RestMethod -Method Post -Uri "$BaseUrl/v1/chat/completions" -Headers $Headers -Body $Body
```

Do not use production tokens in shared PowerShell transcripts or shell history.
Use non-sensitive test prompts and customer-approved test models.

## 12. API behavior and security limitations

- Most APIs require an authenticated JWT, but authentication is not the same as
  authorization. Apply network controls and fix endpoint-specific role/tenant
  checks before exposing administration APIs.
- The chatbot control, audit verification, support-bundle, and MCP approval
  decision routes need stronger administrative authorization before being
  exposed broadly.
- There is no tenant-provisioning API, user-management API, or seat-enforcement
  API in the current implementation.
- Cache-backed tenant, policy, inventory, and MCP data can take up to about
  five seconds to refresh on a node after a database change. Some local state
  (such as counters and telemetry windows) is per application instance.
- Compliance posture and factsheet outputs are application-generated evidence
  summaries, not legal or regulatory certification.
- Error response shapes vary by controller and by whether the failure occurs
  before or after a stream starts. Use HTTP status, trace IDs, and route-specific
  response handling rather than assuming one global error schema.
