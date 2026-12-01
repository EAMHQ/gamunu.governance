# Internal local development and Postman API test guide

This guide describes how to run the repository's Spring Boot service locally
and exercise every HTTP API currently implemented in the source. It records
the behavior of this codebase, including cases where a successful end-to-end
response requires an external provider, an MCP server, or privileged identity
claims.

## 1. Prerequisites

- Windows PowerShell (commands below use the repository's `mvnw.cmd` wrapper).
- Java 21 JDK.
- Docker Desktop / Docker Compose for PostgreSQL.
- Postman.
- An AI provider API key for successful chat-completion calls. The service can
  start without one, but the default upstream provider will not accept live
  requests without credentials.
- An MCP server only if testing successful MCP forwarding or `tools/list`.

The Compose file starts PostgreSQL only. The gateway runs in the local JVM.

## 2. Start the service

Open PowerShell in the repository root.

```powershell
docker compose up -d postgres
docker compose ps
```

Start the gateway in guided development mode:

```powershell
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev
```

The `dev` profile binds the HTTP listener to `127.0.0.1`; do not change this
to `0.0.0.0` while guided mode is enabled. Flyway applies the SQL migrations
on first startup. The database is persistent in the `gamunu_pgdata` Docker
volume, so records created in earlier runs may remain.

In another PowerShell window, check health:

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
```

Expected: HTTP 200 and a JSON health document with `"status": "UP"` when the
application and database are healthy. If startup fails, check the gateway
console for database connectivity, migration, or port-conflict errors before
testing endpoints.

To run tests while PostgreSQL is available:

```powershell
.\mvnw.cmd test
```

Stop the database after stopping the gateway:

```powershell
docker compose down
```

`docker compose down` preserves the database volume.

### Required upstream key configuration

The app requires a non-empty provider key at startup. Set credentials in the
same PowerShell window used to start Maven; do not commit them or paste them
into this document:

```powershell
$env:GAMUNU_UPSTREAM_BASE_URL = "https://api.openai.com"
$env:GAMUNU_UPSTREAM_API_KEY = "<your-development-provider-key>"
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev
```

The gateway sends chat requests to
`<GAMUNU_UPSTREAM_BASE_URL>/v1/chat/completions` using the configured provider
key. It never forwards the caller's Authorization header. The example
placeholder satisfies only the non-empty startup check; replace it with a
valid provider key before live chat testing. A valid local token alone does
not make live chat succeed.

## 3. Postman setup and authentication

Create a Postman environment with these variables:

| Variable | Initial value |
|---|---|
| `baseUrl` | `http://localhost:8080` |
| `tenantId` | `default-tenant` |
| `model` | `gpt-4o-mini` |
| `token` | *(empty until minted below)* |

For authenticated requests, set:

```text
Authorization: Bearer {{token}}
Content-Type: application/json
```

### Mint the local development token

Create a request named `Mint dev token`:

- Method: `POST`
- URL: `{{baseUrl}}/api/v1/dev/token`
- No Authorization header is needed.
- Body → raw → JSON:

```json
{
  "email": "developer@gamunu.io",
  "tenantId": "default-tenant",
  "department": "ENGINEERING",
  "clearance": "CONFIDENTIAL",
  "clientSurface": "BROWSER"
}
```

Expected HTTP 200:

```json
{
  "access_token": "<signed-JWT>",
  "token_type": "Bearer",
  "note": "Local development JWT. Available only with the dev profile and guided mode enabled."
}
```

Copy `access_token` into the Postman `token` environment variable. The token
expires after one hour. Its signing key is generated in memory at application
startup, so mint a new token after every gateway restart. The endpoint requires
a nonblank email; omitted tenant, department, clearance, and surface use
`default-tenant`, `ENGINEERING`, `CONFIDENTIAL`, and `BROWSER`.

To save the token automatically, add this script to the request's **Scripts →
Post-response** tab:

```javascript
pm.test("Dev token minted", function () {
  pm.response.to.have.status(200);
});
pm.environment.set("token", pm.response.json().access_token);
```

This token endpoint is available only when all of the following hold: the
`dev` profile is active, guided mode is enabled, and the server is bound to
loopback. Never enable guided mode on a shared or publicly reachable host.

### Important role limitation

The local token endpoint does **not** add governance-review or telemetry-ingest
roles. Therefore these endpoints correctly return HTTP 403 with only the
local token:

- `POST /api/v1/inventory/assets/{modelIdentifier}/lifecycle`
- `POST /api/v1/compliance/alerts/{alertId}/acknowledge`
- `POST /api/v1/compliance/telemetry/evaluate`
- `POST /api/v1/control/chatbots/state`
- `GET /api/v1/audit/verify/{tenantId}`
- `POST /api/v1/mcp/approvals/{approvalId}/decision`

To test their successful paths, use an authorized test OIDC issuer and a
properly issued token. Reviewer roles recognized by the application include
`GOVERNANCE_ADMIN`, `GOVERNANCE_REVIEWER`, `ROLE_GOVERNANCE_ADMIN`,
`ROLE_GOVERNANCE_REVIEWER`, `GOVERNANCE:ADMIN`, and `GOVERNANCE:REVIEW`.
Telemetry ingestion requires `GOVERNANCE_TELEMETRY_INGESTOR`,
`ROLE_GOVERNANCE_TELEMETRY_INGESTOR`, or `GOVERNANCE:TELEMETRY_INGEST`.
The code recognizes these values in JWT `roles` arrays, a `role` claim, or
Spring Security authorities. Do not edit or forge JWT claims manually.

## 4. Local seed data and expected baseline

The migrations seed these records for `default-tenant`:

- Active tenant with allowed email domain `gamunu.io`.
- Policy `default-enterprise-guardrail`, route `*`, state `ACTIVE`, PII
  redaction enabled, failure mode `FAIL_OPEN`.
- Production AI asset `gpt-4o-mini`, provider `OpenAI`, risk tier `LOW`.
- MCP rules for `crm-mcp/get_customer_profile` (allowed),
  `finance-mcp/issue_customer_refund` (allowed, human approval required), and
  `db-mcp/execute_raw_sql` (denied).
- Telemetry baseline for `gpt-4o-mini`.

Initial list endpoints may return empty arrays for alerts, audit records, or
other records that have not yet been created. Some in-memory caches refresh
every five seconds; if a just-written record is not immediately visible, wait
briefly and retry the GET request.

The database has no API for creating tenants or arbitrary policies. Use the
seeded tenant and policy for these local examples.

## 5. API reference and Postman requests

All paths below are relative to `{{baseUrl}}`. Apart from the dev-token route
and health routes, requests require a valid Bearer JWT. Application-generated
JSON examples show the normal response shape; timestamps, IDs, latency,
provider content, list contents, and compliance values are data-dependent.

### Health and operations

#### `GET /actuator/health`

- Auth: not required.
- Body: none.
- Expected: HTTP 200 with health status JSON; database health appears as a
  component when available.
- Also exposed: `GET /actuator/health/liveness` and
  `GET /actuator/health/readiness`, for process and readiness probes.
- `GET /actuator/info` and `GET /actuator/prometheus` are exposed by Actuator
  configuration but, unlike health, are not public in the current security
  configuration; send a valid Bearer token. Prometheus returns text metrics.

#### `GET /api/v1/ops/support-bundle`

- Auth: Bearer token.
- Body: none.
- Expected: HTTP 200, downloadable ZIP named `gamunu-support-bundle.zip`.
  Select **Send and Download** in Postman. The archive contains
  `diagnostics-sanitized.json` and `README-CUSTOMER-REVIEW.txt`.
- The JSON includes runtime/configuration diagnostics such as database
  health, circuit-breaker state, Java version, and whether an upstream key is
  configured. It does not include the key itself or user prompts.

### Development identity

#### `POST /api/v1/dev/token`

See [Mint the local development token](#mint-the-local-development-token).
Invalid or blank email returns HTTP 400, for example:

```json
{ "error": "A non-blank email is required." }
```

### Chat proxy

#### `POST /v1/chat/completions`

- Auth: Bearer token containing a verified `gamunu_tenant` claim.
- Optional header: `X-Gamunu-Tenant`; if supplied it must exactly match the
  token tenant.
- Body: OpenAI-compatible JSON. `model` and `messages` are the important
  fields; `stream` defaults to non-streaming. Additional request fields are
  passed through to the upstream provider.

Example:

```json
{
  "model": "gpt-4o-mini",
  "messages": [
    { "role": "user", "content": "Summarize the local API test procedure." }
  ],
  "stream": false,
  "temperature": 0.2
}
```

- Expected successful response: provider's chat-completion JSON, with
  HTTP status from the provider, plus response header `X-Gamunu-Trace-Id`.
  Response content is not fixed; it is generated by the configured provider.
- For `"stream": true`, the successful response is `text/event-stream`
  containing `data: <JSON chunk>` frames terminated by `data: [DONE]`.
- A missing model returns 400 with `error.code: "missing_model"`. A missing
  or invalid token returns 401. A mismatched `X-Gamunu-Tenant` returns 403
  with `error.code: "tenant_header_mismatch"`.
- With the seeded tenant, use a `@gamunu.io` email and an allowed department
  such as `ENGINEERING`. Unknown models may be registered as
  `SHADOW_UNAPPROVED`; the seeded `gpt-4o-mini` is production-approved.
- If the provider is unreachable, rejects credentials, or returns an error,
  the gateway returns an `upstream_provider_issue` JSON error (typically
  HTTP 502) with a `gamunu_trace_id`. When a stream has already started, the
  interruption is reported as an SSE notice instead.
- Prompt scanning redacts supported email, SSN, and payment-card patterns
  when policy redaction is enabled. Detected AWS/API credentials are blocked
  with HTTP 422 rather than sent upstream. These are pattern-based controls,
  not comprehensive DLP.

### MCP governance

#### `POST /v1/mcp/proxy`

- Auth: Bearer token containing a verified tenant claim. Local dev tokens can
  make MCP calls, but tool visibility and authorization still use tenant
  rules and clearance.
- Optional headers:
  - `X-Gamunu-Mcp-Server`: configured MCP server name; defaults to
    `default-mcp`.
  - `X-Gamunu-Session-Id`: session key used for the ten-calls-per-15-minute
    loop limit. Omit it to count against the caller's subject.
- Body: JSON-RPC 2.0 request. Supported methods are `tools/list` and
  `tools/call`.

`tools/call` example for a seeded high-risk action:

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/call",
  "params": {
    "name": "issue_customer_refund",
    "arguments": {
      "customerId": "test-customer",
      "amount": 5
    }
  }
}
```

Send with `X-Gamunu-Mcp-Server: finance-mcp`. Expected HTTP 202 and a response
similar to:

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "status": "PENDING_HUMAN_APPROVAL",
    "approvalId": "<uuid>",
    "message": "High-risk tool 'issue_customer_refund' requires supervisor approval before execution. Approval ID: <uuid>",
    "gamunuTraceId": "<uuid>"
  }
}
```

The approval is persisted; the tool has not run yet. A reviewer can approve or
reject it through the decision endpoint below. An approval sends the stored,
sanitized arguments to the configured MCP server once. If the result is
`EXECUTION_UNKNOWN`, verify the server state before any manual retry.

Other MCP behavior:

- `tools/list` forwards to the configured MCP server and removes tools not
  allowed for the current tenant/clearance. It cannot succeed without a
  configured server that returns a valid JSON-RPC `result.tools` array.
- `crm-mcp/get_customer_profile` is allowlisted but is forwarded, so it
  returns HTTP 502 until `crm-mcp` is configured and reachable.
- `db-mcp/execute_raw_sql` is denied with HTTP 403
  (`mcp_tool_not_allowlisted`).
- Unknown methods return HTTP 400 with JSON-RPC error code `-32601`.
  Malformed JSON returns 400 / `-32700`; invalid request shape returns 400 /
  `-32600`; invalid tool parameters return 400 / `-32602`.
- Unregistered/disallowed tool names return 403; dangerous arguments or
  detected critical secrets return 422. Exceeding the session call limit
  returns 429. An unavailable or unconfigured MCP server returns 502 /
  `-32002`.
- Remote MCP URLs must use HTTPS. HTTP is accepted only for loopback
  development endpoints.

To test forwarding or `tools/list`, configure an MCP server in local Spring
configuration under `gamunu.mcp.servers.<name>.url` (and optionally
`bearer-token`) and start a compatible local test server. One way to provide
local-only configuration from PowerShell is:

```powershell
$env:SPRING_APPLICATION_JSON = '{"gamunu":{"mcp":{"servers":{"crm-mcp":{"url":"http://127.0.0.1:8081/mcp"}}}}}'
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev
```

Replace the URL with the endpoint implemented by your test MCP server. The
environment setting applies to that PowerShell process and its child process;
clear it with `Remove-Item Env:SPRING_APPLICATION_JSON` when finished. Do not
point development tests at production MCP tools.

#### `POST /api/v1/mcp/approvals/{approvalId}/decision`

- Auth: Bearer token with a governance-review role.
- Body:

```json
{ "decision": "APPROVED" }
```

`decision` must be `APPROVED` or `REJECTED` (case-insensitive). With the
ordinary local dev token expect HTTP 403 and:

```json
{ "error": "Governance reviewer authority is required" }
```

With an authorized reviewer and a pending approval belonging to the caller's
tenant, expected HTTP 200:

```json
{
  "approvalId": "<same-uuid>",
  "status": "APPROVED",
  "reviewedBy": "<reviewer-email>"
}
```

Invalid UUID or decision returns 400. A missing, already-decided, or
other-tenant approval returns 404. Recording the decision does not invoke the
MCP server.

### AI inventory

#### `GET /api/v1/inventory/assets`

- Auth: Bearer token.
- Body: none.
- Expected: JSON array of assets belonging to the token tenant. Seeded local
  data includes `gpt-4o-mini`, with fields including `assetId`, `tenantId`,
  `modelIdentifier`, `providerName`, `businessOwnerEmail`, `lifecycleStage`,
  `riskTier`, `intendedPurpose`, `totalRequests`, `piiIncidents`, and
  `avgLatencyMs`.
- Empty inventory is a valid `[]` response for an unseeded tenant.

#### `GET /api/v1/inventory/factsheets/{modelIdentifier}`

- Auth: Bearer token.
- Example URL: `{{baseUrl}}/api/v1/inventory/factsheets/{{model}}`
- Expected: HTTP 200 JSON for a model in the caller's tenant; HTTP 404 if the
  asset is absent.
- Response includes the factsheet standard, ownership, lifecycle and risk
  fields, live telemetry, `assessmentType`, a disclaimer, and
  `auditReadinessStatus` (`INDICATORS_MET_NOT_CERTIFICATION` or
  `ACTION_REQUIRED`). This status is a simple code-derived indicator, not a
  regulatory certification.

#### `POST /api/v1/inventory/assets/{modelIdentifier}/lifecycle`

- Auth: governance-review role.
- Body:

```json
{
  "stage": "PRODUCTION",
  "riskTier": "LOW",
  "businessOwnerEmail": "ai-platform@gamunu.io",
  "intendedPurpose": "Approved local test model"
}
```

- `stage`: `SHADOW_UNAPPROVED`, `DRAFT`, `STAGING`, `PRODUCTION`, or
  `DEPRECATED`.
- Optional `riskTier`: `LOW`, `MEDIUM`, `HIGH`, or `UNACCEPTABLE`.
- Ordinary local token: expected 403 (`Governance reviewer authority is
  required`).
- Successful update: HTTP 200 with `status: "LIFECYCLE_UPDATED"`,
  `modelIdentifier`, `newStage`, and `approvedBy`. An unknown model returns
  404; missing stage or invalid risk tier returns 400.

### Compliance, telemetry, and alerts

#### `GET /api/v1/compliance/posture`

- Auth: Bearer token.
- Body: none.
- Expected: HTTP 200 with `generatedAt`, `tenantId`,
  `assessmentType`, `disclaimer`, `overallReadinessScorePercent`,
  `controlsPassed`, and `frameworkMappings`.
- The score is the count of five code-defined checks marked `PASS`, divided
  by five. Audit-chain integrity, MCP human-approval rules, open alerts,
  production-approved inventory, tenant identity settings, and PII policies
  affect the result. It is not a certification or legal determination.

#### `GET /api/v1/compliance/risk-register`

- Auth: Bearer token.
- Body: none.
- Expected: HTTP 200 JSON array with per-model provider, lifecycle,
  declared/dynamic risk, unacknowledged alert count, and risk factors. Returns
  `[]` if the tenant has no registered inventory.

#### `GET /api/v1/compliance/alerts`

- Auth: Bearer token.
- Body: none.
- Expected: HTTP 200 JSON array, newest first, at most 50 records. Each record
  contains `alert_id`, `model_identifier`, `alert_type`, `severity`,
  `observed_value`, `baseline_value`, `details`, `acknowledged`, and
  `created_at`. No alerts yet is a valid `[]`.

#### `POST /api/v1/compliance/alerts/{alertId}/acknowledge`

- Auth: governance-review role.
- Body: none.
- Expected success: HTTP 200, `{"alertId":"<uuid>","acknowledged":true}`.
- Ordinary local token: expected 403. A valid UUID not found in the caller's
  tenant returns 404.

#### `POST /api/v1/compliance/telemetry/evaluate`

- Auth: telemetry-ingestor role.
- Body:

```json
{
  "modelIdentifier": "gpt-4o-mini",
  "latencyMs": 900,
  "outcome": "SUCCESS",
  "sampleText": "optional test sample"
}
```

- `latencyMs` must be non-negative. `modelIdentifier` is optional and defaults
  to `gpt-4o-mini`; `outcome` defaults to `SUCCESS`; `sampleText` is optional.
- Ordinary local token: expected HTTP 403 with
  `{"error":"Trusted telemetry-ingestor authority is required"}`.
- Successful ingest: HTTP 200 with
  `{"status":"EVALUATED","tenantId":"default-tenant"}`.
- Evaluation compares accumulated samples with the stored baseline. Latency
  alerts are generated above twice the baseline; refusal-rate alerts require
  at least three samples, a rate above 25%, and over twice the baseline.
  Configured lexical fairness markers can create critical alerts. A first
  sample may only initialize a baseline; therefore an alert is not guaranteed
  from a single ordinary sample.

### Chatbot control

#### `POST /api/v1/control/chatbots/state`

- Auth: governance-review role.
- Body:

```json
{
  "tenantId": "default-tenant",
  "policyName": "default-enterprise-guardrail",
  "state": "ACTIVE"
}
```

- `state`: `ACTIVE`, `THROTTLED`, `REROUTE`, or `KILLED`. `THROTTLED` does
  not lower the configured RPM limit.
- For `REROUTE`, also provide `"rerouteModel": "gpt-4o-mini"`.
- Ordinary local token: expected 403.
- Success: HTTP 200 with `status: "UPDATED"`, tenant/policy names,
  `chatbotState`, and `rerouteModel` (empty string if omitted).
- Missing required fields or missing reroute model returns 400. Another
  tenant returns 403. Unknown policy returns 404.

This changes live database state and is refreshed into the local policy cache.
Use a disposable local database for tests; if changing state, restore
`ACTIVE` after the test. Do not test `KILLED` or `REROUTE` on shared data.

### Audit verification

#### `GET /api/v1/audit/verify/{tenantId}`

- Auth: governance-review role; requested tenant must match the token tenant.
- Example: `{{baseUrl}}/api/v1/audit/verify/{{tenantId}}`
- Expected HTTP 200 response:

```json
{
  "tenantId": "default-tenant",
  "intact": true,
  "recordsVerified": 0,
  "brokenAtSeqNum": null,
  "failureReason": "All records cryptographically verified."
}
```

The example is the empty-chain case. After events have been persisted,
`recordsVerified` reflects the tenant's row count. A sequence gap, broken
previous-hash link, or changed record returns `intact: false`, the first
broken sequence number, and a failure reason. Ordinary local token returns
403; cross-tenant access is also forbidden.

## 6. Suggested Postman run order

1. `GET /actuator/health` — confirm the server and database are up.
2. `POST /api/v1/dev/token` — mint token and store `access_token` in
   `{{token}}`.
3. `GET /api/v1/inventory/assets` — confirm `gpt-4o-mini` seed data.
4. `GET /api/v1/inventory/factsheets/{{model}}`.
5. `GET /api/v1/compliance/posture`.
6. `GET /api/v1/compliance/risk-register`.
7. `GET /api/v1/compliance/alerts`.
8. `GET /api/v1/ops/support-bundle` — use Send and Download.
9. `POST /v1/chat/completions` — with a valid provider key; without one,
   expect an upstream error, not a successful completion.
10. `POST /v1/mcp/proxy` using the `finance-mcp` refund example — expect 202
    pending approval. Record the returned approval ID.
11. Call role-protected endpoints with the local token to verify their
    expected 403 responses. For 200-path testing of these endpoints, configure
    an authorized test OIDC issuer and role-bearing tokens.
12. If an MCP test server and config are available, test `tools/list` and
    `crm-mcp/get_customer_profile`; otherwise 502 for missing MCP config is
    expected, not evidence that the route is absent.

For Postman tests, assert the status appropriate to the scenario, rather than
hard-coding dynamic IDs or provider-generated text. For example:

```javascript
pm.test("Request returned expected status", function () {
  pm.response.to.have.status(200);
});
```

For denied-role scenarios, change the assertion to 403. For successful chat
and MCP forwarding, verify the upstream response only after configuring the
corresponding external service.

## 7. Interpreting outputs and common failures

| Result | Meaning / next check |
|---|---|
| 401 | Missing/expired/invalid Bearer token, or no verified tenant claim. Mint a new local token and set `Authorization` correctly. |
| 403 on a role-protected API | Expected for a basic local token; a reviewer or telemetry-ingestor role is required. |
| 403 `tenant_header_mismatch` | `X-Gamunu-Tenant` differs from the signed token tenant; remove it or correct it. |
| 403 on chat for model | Tenant policy, department/clearance, model lifecycle, or autonomous-agent rule denied the request. Read the JSON `error.code` and message. |
| 404 on a factsheet/update | The asset or policy does not exist in this token's tenant; use seeded tenant/model/policy. |
| 422 on chat/MCP | A configured secret/destructive-argument guard blocked the input. This is a deliberate denial, not an upstream response. |
| 429 | User RPM or MCP session tool-call limit was exceeded; wait for its window to reset. |
| 502 on chat | Provider key/URL, network, provider status, or response problem. Inspect the returned trace ID and gateway logs. |
| 502 on MCP | MCP server is unconfigured, unavailable, or returned malformed data. Configure a safe loopback test MCP server. |
| Empty `[]` | Valid result when there are no matching tenant records; not an API error. |
| Posture score changes | It is computed from current database evidence; seed data and prior test actions affect the result. |

The response is “correct” when it matches the endpoint's authorization,
validation, persistence, and upstream conditions described above. There is no
single fixed response for provider-generated chat, persisted lists, dynamic
IDs/timestamps, or the evidence-based compliance score.

## 8. Endpoint inventory

This is the complete controller/API inventory in the current source:

| Method | Path | Purpose |
|---|---|---|
| GET | `/actuator/health` | Health |
| GET | `/actuator/health/liveness` | Liveness probe |
| GET | `/actuator/health/readiness` | Readiness probe |
| GET | `/actuator/info` | Actuator info |
| GET | `/actuator/prometheus` | Prometheus metrics |
| POST | `/api/v1/dev/token` | Development-only JWT mint |
| POST | `/v1/chat/completions` | Governed chat proxy |
| POST | `/v1/mcp/proxy` | MCP JSON-RPC proxy |
| POST | `/api/v1/mcp/approvals/{approvalId}/decision` | Record human review decision |
| GET | `/api/v1/inventory/assets` | Tenant AI inventory |
| GET | `/api/v1/inventory/factsheets/{modelIdentifier}` | Model factsheet |
| POST | `/api/v1/inventory/assets/{modelIdentifier}/lifecycle` | Reviewer lifecycle update |
| GET | `/api/v1/compliance/posture` | Compliance evidence summary |
| GET | `/api/v1/compliance/risk-register` | Dynamic asset risk list |
| GET | `/api/v1/compliance/alerts` | Tenant alert list |
| POST | `/api/v1/compliance/alerts/{alertId}/acknowledge` | Reviewer alert acknowledgement |
| POST | `/api/v1/compliance/telemetry/evaluate` | Trusted telemetry ingestion |
| POST | `/api/v1/control/chatbots/state` | Reviewer chatbot control |
| GET | `/api/v1/ops/support-bundle` | Sanitized diagnostics ZIP |
| GET | `/api/v1/audit/verify/{tenantId}` | Reviewer hash-chain verification |

