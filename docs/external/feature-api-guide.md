# Feature guide: what to call and what it does

This is a simple tour of the main gamunu.governance features. It explains
which API to call and what the result means. It does not replace the
[complete API reference](./api-endpoints-and-flows.md), which has full request
and response details. The examples below focus on the customer-facing gateway
APIs.

## 1. Before calling an API

Your application needs:

1. The gateway base URL, normally your organization's HTTPS address.
2. An access token issued by the configured OIDC identity provider.
3. The correct tenant claims and roles for the feature.
4. `Content-Type: application/json` for JSON request bodies.

Most requests use:

```http
Authorization: Bearer <OIDC-access-token>
Content-Type: application/json
```

In production, get the token from your organization's identity provider.
`POST /api/v1/dev/token` is only for isolated local development.

## 2. Feature map

| Feature | API(s) | Who normally uses it |
|---|---|---|
| Health | `GET /actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` | Operator / monitoring |
| Actuator information and metrics | `GET /actuator/info`, `GET /actuator/prometheus` | Authenticated operator / monitoring |
| Chat proxy | `POST /v1/chat/completions` | Application developer |
| Prompt data checks | Applied by chat proxy; no separate endpoint | Application developer / security |
| AI model inventory | `GET /api/v1/inventory/assets` | Model owner / reviewer |
| Model factsheet | `GET /api/v1/inventory/factsheets/{modelIdentifier}` | Model owner / reviewer |
| Change a model lifecycle | `POST /api/v1/inventory/assets/{modelIdentifier}/lifecycle` | Governance reviewer |
| MCP discovery and tool calls | `POST /v1/mcp/proxy` | AI agent / MCP operator |
| Record an MCP review decision | `POST /api/v1/mcp/approvals/{approvalId}/decision` | Governance reviewer |
| Chatbot state | `POST /api/v1/control/chatbots/state` | Governance reviewer |
| Compliance posture | `GET /api/v1/compliance/posture` | Compliance / governance |
| Risk register | `GET /api/v1/compliance/risk-register` | Risk / model owner |
| Alerts | `GET /api/v1/compliance/alerts` | Operations / governance |
| Acknowledge alert | `POST /api/v1/compliance/alerts/{alertId}/acknowledge` | Governance reviewer |
| Ingest telemetry sample | `POST /api/v1/compliance/telemetry/evaluate` | Trusted telemetry ingestor |
| Verify audit chain | `GET /api/v1/audit/verify/{tenantId}` | Governance reviewer / auditor |
| Download support bundle | `GET /api/v1/ops/support-bundle` | Governance reviewer with the support-bundle license feature |

## 3. Check health

Call:

```http
GET /actuator/health
```

No request body is needed. This route is public in the current security
configuration so a load balancer can check it. A healthy response reports
`"status": "UP"`. If it is down, ask the operator to check the gateway logs,
database health, and configuration.

The container also exposes liveness and readiness checks at
`/actuator/health/liveness` and `/actuator/health/readiness`. The configured
`/actuator/info` and `/actuator/prometheus` endpoints require a Bearer token
in the current security setup. Keep management endpoints behind trusted
network controls.

## 4. Send a chat request

Call `POST /v1/chat/completions` with an OIDC Bearer token:

```json
{
  "model": "gpt-4o-mini",
  "messages": [
    { "role": "user", "content": "Summarize this test note." }
  ],
  "stream": false
}
```

The gateway checks the tenant and policy, applies relevant identity and model
rules, scans supported prompt patterns, and sends an allowed request to its
configured AI provider.

- A successful response is normally the provider's chat-completion JSON.
- A denied request returns an error response with a reason code and trace ID.
- A provider outage or missing provider credential can result in HTTP 502.
- Set `stream` to `true` for server-sent events.

For non-streaming OpenAI-compatible responses, the gateway redacts supported
patterns in message `content`, `text`, `refusal`, and tool-call `arguments`.
Streaming responses redact the corresponding text fields as chunks arrive.
These checks use known patterns, not a complete DLP classifier, and unknown
provider-specific response shapes may pass through unchanged. Validate with
the provider and payload shapes your application uses.

## 5. Look at AI models

### List the tenant's assets

Call:

```http
GET /api/v1/inventory/assets
```

The response is a JSON array. In a fresh local database, it includes the
seeded `gpt-4o-mini` model. An empty array means no assets are registered for
that token's tenant; it is not itself an error.

### Read a factsheet

Call:

```http
GET /api/v1/inventory/factsheets/gpt-4o-mini
```

The response contains provider, owner, purpose, lifecycle, risk,
observed-request metrics, and an audit-readiness indicator. A missing model
returns 404. The indicator is a software-generated summary, not a compliance
certificate.

### Update lifecycle (reviewer only)

Call:

```http
POST /api/v1/inventory/assets/gpt-4o-mini/lifecycle
```

Example body:

```json
{
  "stage": "PRODUCTION",
  "riskTier": "LOW",
  "businessOwnerEmail": "ai-owner@example.com",
  "intendedPurpose": "Approved internal summarization"
}
```

This requires a governance-review role. A normal developer token returns 403.
Use lifecycle values `SHADOW_UNAPPROVED`, `DRAFT`, `STAGING`, `PRODUCTION`, or
`DEPRECATED`. Unknown assets return 404.

## 6. Govern AI agent tools with MCP

Call `POST /v1/mcp/proxy` with a configured server name in
`X-Gamunu-Mcp-Server`. The server URL is set by the operator, not by the API
caller.

For example, to discover the server's tools, send this JSON-RPC body:

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "tools/list",
  "params": {}
}
```

To call a tool:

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

The gateway checks tenant tool policy, caller clearance, an administrator-
approved JSON Schema, and selected argument patterns. It filters tools that
the caller cannot see. A server must be configured and reachable for discovery
and permitted calls to work. Tool policies without an input schema are denied.

### High-risk tool review

Some rules pause a tool call and return HTTP 202 with an `approvalId`. This
means “waiting for a human decision,” not “the tool ran.” A reviewer can send:

```http
POST /api/v1/mcp/approvals/<approvalId>/decision
```

with:

```json
{ "decision": "APPROVED" }
```

When approved, the gateway sends the stored, sanitized tool name and arguments
to the configured MCP server. The upstream response is returned. A timeout or
connection failure can leave the result `EXECUTION_UNKNOWN`; in that case, the
gateway does not retry automatically. Check the MCP server before retrying or
manually repeating the action.

## 7. Control a chatbot policy (reviewer only)

Call:

```http
POST /api/v1/control/chatbots/state
```

Example:

```json
{
  "tenantId": "northstar",
  "policyName": "default-enterprise-guardrail",
  "state": "ACTIVE"
}
```

Use `ACTIVE`, `REROUTE`, or `KILLED`. `REROUTE` also needs a `rerouteModel`.
This API changes database state and requires a reviewer role. Test it only on
a disposable test tenant; a `KILLED` state denies requests governed by that
policy. The legacy `THROTTLED` state does not lower the rate by itself and is
not presented as a separate throttling feature.

## 8. Compliance, risk, and alerts

These are read APIs for authenticated callers:

- `GET /api/v1/compliance/posture` — returns a percentage and evidence for a
  small set of code-defined controls plus an operational-readiness type and
  disclaimer.
- `GET /api/v1/compliance/risk-register` — returns per-model risk and
  contributing factors.
- `GET /api/v1/compliance/alerts` — returns recent alerts for the caller's
  tenant.

The posture percent and risk ratings depend on current database evidence.
They are operational indicators, not legal advice or proof of certification.

### Submit telemetry (trusted ingestor only)

Call:

```http
POST /api/v1/compliance/telemetry/evaluate
```

Example:

```json
{
  "modelIdentifier": "gpt-4o-mini",
  "latencyMs": 900,
  "outcome": "SUCCESS",
  "sampleText": "optional test sample"
}
```

This requires a telemetry-ingestor role. It feeds a simple drift/fairness
monitor. An ordinary local token returns 403, and a single normal sample may
not create an alert.

### Acknowledge an alert (reviewer only)

Call:

```http
POST /api/v1/compliance/alerts/<alertId>/acknowledge
```

No request body is needed. The alert ID must belong to the authenticated
tenant, and the caller needs a reviewer role.

## 9. Verify audit data and download diagnostics

### Verify audit chain (reviewer only)

Call:

```http
GET /api/v1/audit/verify/northstar
```

Replace `northstar` with the exact tenant ID in the token. A reviewer can see
whether the tenant's stored audit sequence and hash links verify. A fresh
tenant with no audit records can correctly return `intact: true` and
`recordsVerified: 0`.

### Download support data

Call:

```http
GET /api/v1/ops/support-bundle
```

The response is a ZIP file with selected diagnostics. In Postman choose
**Send and Download**. The endpoint requires authentication. Inspect the
archive before sharing it with support.

## 10. License: which APIs are feature-gated?

Yes, selected APIs check signed license feature claims: MCP governance,
inventory, compliance, and support-bundle routes. The checks do not cover
every API. Seat count, tenant count, deployment mode, edition, and licensed
RPM limits are not enforced. API authentication, tenant scope, and endpoint
roles remain required independently of the license.

See the separate [license setup guide](./license-setup.md) for the token
fields, configuration names, and current enforcement limits.

