# gamunu.governance: product overview

**gamunu.governance** is a product from **Enterprise Agent Management**.
The source repository is
[EAMHQ/gamunu.governance](https://github.com/EAMHQ/gamunu.governance).

This guide explains the product in plain language. It is for developers,
operators, and teams that want to understand what they are installing.

## What is it?

Think of gamunu.governance as a checkpoint between your applications and AI
services. Instead of each application connecting directly to an AI provider,
the application sends its request to gamunu.governance first.

```text
Your app or AI agent
        |
        | HTTPS request + identity token
        v
gamunu.governance
   |       |        |
   |       |        +--> PostgreSQL: policies, inventory, alerts, audit records
   |       +-----------> Approved MCP tool server
   +-------------------> Approved AI provider
```

The gateway can check who is calling, which tenant they belong to, what model
they requested, and whether a policy allows the request. It can then forward
approved requests, record metadata, and provide APIs for operators and
governance reviewers.

## What does the product contain?

- **Gateway application:** a Java 21 / Spring Boot service that listens on
  port `8080`.
- **PostgreSQL database:** stores policy, tenant, model inventory, audit,
  approval, telemetry, and alert data. Flyway applies the database migrations
  when the application starts.
- **AI provider connection:** configured by the operator. Chat requests use
  an OpenAI-compatible API shape and are forwarded to the configured provider.
- **Optional MCP connections:** configured by the operator. Agents select a
  configured MCP server by name; they cannot supply an arbitrary destination
  URL.
- **REST APIs:** used by client applications and authorized operators.

The Docker image contains the gateway application, not PostgreSQL, an AI
provider, an identity provider, or an MCP server. Those are separate services
that the installer connects.

## What can it help a team do?

| Product area | Plain-language explanation | Main API |
|---|---|---|
| Governed AI chat | Check a chat request before forwarding it to an AI provider. | `POST /v1/chat/completions` |
| Identity and tenant checks | Use a trusted identity token to select the caller and tenant. | Authentication applies to protected APIs. |
| Prompt data checks | Detect selected credential and personal-data patterns; block or redact supported patterns. | Applied during chat and MCP processing. |
| AI inventory | See models registered or discovered for a tenant. | `/api/v1/inventory/**` |
| Model factsheets and lifecycle | Inspect model details or, with reviewer permission, change its lifecycle. | `/api/v1/inventory/**` |
| MCP tool governance | Filter tools, validate arguments against approved schemas, and forward permitted calls. | `POST /v1/mcp/proxy` |
| Human approval and execution | Pause configured high-risk MCP actions; a reviewer can approve/reject, and approval submits the saved action to the MCP server. | `/api/v1/mcp/approvals/**` |
| Chatbot controls | With reviewer permission, activate, throttle, reroute, or stop a policy. | `POST /api/v1/control/chatbots/state` |
| Compliance and risk views | Review evidence summaries, model risks, and drift/fairness alerts. | `/api/v1/compliance/**` |
| Audit verification | Check the stored hash links for a tenant's audit records. | `GET /api/v1/audit/verify/{tenantId}` |
| Operations | Check health and download selected sanitized diagnostics. | `/actuator/health`, `/api/v1/ops/support-bundle` |

Use the [feature-to-API guide](./feature-api-guide.md) for a beginner's
walkthrough and the [complete API reference](./api-endpoints-and-flows.md)
for request bodies and response details.

## Example: a company uses the gateway

Imagine **Northstar Analytics Ltd.** wants its internal reporting app to use
an AI provider:

1. Northstar's operator runs the gateway and PostgreSQL in Northstar's
   environment.
2. The operator configures Northstar's identity provider, database, and AI
   provider connection.
3. Northstar's application sends a Bearer token and chat request to the
   gateway.
4. The gateway checks the token and the tenant's available policy.
5. If allowed, the gateway sends the request to the configured AI provider.
6. Northstar's team can use inventory, compliance, and audit APIs to inspect
   the data recorded by the gateway.

This example explains the intended integration. It does not mean every
administrative setup step is automated: this repository does not include a
customer onboarding portal or an API for creating tenants.

## What it does not replace

The product does not replace:

- Your identity provider (OIDC/SSO).
- Your AI provider account, network controls, or provider safety controls.
- Authorization and least-privilege checks inside each MCP server.
- Database backups, TLS ingress, secrets management, monitoring, or incident
  response.
- A legal, security, or compliance review.

## Important current boundaries

Read these before planning a production rollout:

- Compliance posture is an evidence summary, not a certificate or legal
  conclusion.
- Sensitive-data checks use selected patterns; they are not a complete DLP
  system.
- An approved MCP action executes once. If the gateway cannot confirm the
  result, it records `EXECUTION_UNKNOWN` and does not retry automatically.
- Some counters and caches are local to one running gateway process.
- Chat can use a configured fallback provider after a network error, HTTP 429,
  or HTTP 5xx. A separate sidecar runtime is not implemented.
- License features gate selected APIs, but seat, tenant-count, deployment-mode,
  and licensed RPM limits are not enforced. See the [license setup guide](./license-setup.md).

## Where to go next

1. [Install the Docker image](./docker-hub-installation.md).
2. [Configure database, identity, AI provider, and MCP connections](./configuration-guide.md).
3. [Use the features through their APIs](./feature-api-guide.md).
4. [Read the complete API reference](./api-endpoints-and-flows.md).
5. [Understand the current license integration and limitations](./license-setup.md).

