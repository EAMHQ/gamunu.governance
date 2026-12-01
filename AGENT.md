# Engineering notes for gamunu.governance

This file is a short guide for contributors and coding agents working in this
repository. Describe and change the behavior that exists in the source; do not
repeat roadmap or marketing claims as if they were implemented features.

## What this repository contains

gamunu.governance is a Java 21 / Spring Boot 4.2.0 HTTP service. It provides
an OpenAI-compatible chat proxy, an MCP JSON-RPC proxy, and tenant-aware
operations APIs. PostgreSQL stores the control-plane records; Flyway applies
the schema migrations. The Docker image contains the gateway, not PostgreSQL,
an identity provider, an AI provider, or an MCP server.

There is no web console or tenant-provisioning API in this repository.
Tenant-aware code exists, but do not describe it as proven hard isolation
without end-to-end authorization testing.

## Runtime shape

```text
Client / agent
    |
    | HTTP + verified Bearer JWT
    v
Spring MVC gateway
    |-- chat policy, identity checks, selected prompt inspection
    |-- named MCP rules, argument checks, optional human-review record
    |-- inventory, compliance, audit, and operations APIs
    |
    +-- PostgreSQL (Flyway schema and persistent records)
    +-- configured AI provider (chat)
    +-- configured MCP services (optional)
```

The application uses Spring MVC/Servlet, JDK `HttpClient`, Spring Security's
OAuth2 resource-server support, Spring JDBC, Caffeine, and Resilience4j.
Several policy and inventory caches, counters, circuit-breaker state, and
telemetry windows are local to a JVM. They are not a distributed cache or
shared rate limiter.

## Package guide

| Package | Main responsibility |
|---|---|
| `config/` | Typed settings and startup validation. |
| `identity/` | Stateless JWT security, verified caller claims, local-only dev token, tenant/attribute checks. |
| `proxy/` | Chat proxy, request envelope, governance interfaces, and asynchronous audit queue. |
| `resilience/` | Policy caches, chat policy engine, chatbot control, support bundle. |
| `redaction/` | Pattern-based inbound checks and streamed response interception. |
| `mcp/` | JSON-RPC proxy, MCP policy checks, and approval decision API. |
| `inventory/` | Model inventory cache, factsheets, lifecycle checks and API. |
| `audit/` | Hash-linked audit persistence and verification. |
| `compliance/` | Telemetry, alerts, risk register, and posture report. |
| `licensing/` | Offline license-token validation foundation. |

Important runtime entry points include `ChatProxyController`,
`SelfHealingPolicyEngine`, `McpGovernanceController`,
`McpAgentGuardrailService`, `HashChainedAuditSink`, and
`OfflineLicenseManager`.

## Contributor guardrails

1. **Verify behavior in code and tests.** A property, enum, comment, or
   architectural diagram alone does not prove that a capability is wired into
   a request path.
2. **Keep identity from trusted JWT claims.** Do not use a request body to
   select a caller or tenant. Preserve endpoint-specific role and tenant
   checks, and add tests for denied as well as allowed cases when changing
   authorization.
3. **Keep the chat policy hot path cache-based.** Tenant and model policies
   are refreshed from PostgreSQL into Caffeine. Do not add a per-chat
   database lookup without an explicit design change. Audit persistence is
   queued off the chat request path; MCP approval creation currently writes
   to PostgreSQL synchronously.
4. **Use Flyway for schema changes.** Add a new migration; never rewrite a
   migration that may already have run in a deployed database. Consider
   rolling-upgrade compatibility.
5. **Protect secrets and prompt data.** Do not log raw authorization headers,
   tokens, provider keys, or unredacted prompts. Never put secrets in source,
   test fixtures, Docker layers, or documentation.
6. **Keep claims narrow.** DLP and fairness/drift checks are pattern- and
   heuristic-based. Audit verification checks chain sequence and hashes but
   not checkpoint signatures. MCP approval records do not trigger tool
   execution.
7. **Preserve the current runtime model unless intentionally changing it.**
   The service currently uses Spring MVC and Java 21. Check the existing
   dependencies and source imports before adding frameworks or changing JSON
   behavior; this codebase currently mixes Jackson package namespaces.
8. **Update documentation when routes or configuration change.** The
   external API reference, feature guide, configuration guide, and local
   Postman guide serve different audiences; keep their shared facts aligned.

## Verified implementation limits

- `THROTTLED` does not independently lower a request-rate value; the policy's
  configured per-user RPM remains the limit.
- `GAMUNU_UPSTREAM_FALLBACK_URL` is defined but automatic provider fallback is
  not implemented.
- `SIDECAR` is a configuration value, not a separate runtime path.
- Prompt and tool argument inspection uses selected patterns, not a general
  DLP engine or sandbox.
- Standard non-stream chat responses use a different JSON shape from streamed
  delta chunks; verify the exact redaction behavior before changing response
  handling.
- License status can be read and included in support diagnostics, but
  commercial seat and feature entitlements are not enforced. The checked-in
  sample issuer is not a supported customer licensing workflow.
- The support bundle requires authentication but has no dedicated
  support-role authorization check.
- Compliance mappings are operational indicators, not certification or legal
  advice.

## Local checks

Use Java 21 and PostgreSQL. From PowerShell at the repository root:

```powershell
docker compose up -d postgres
.\mvnw.cmd test
```

To run the application for local development:

```powershell
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev
```

The `dev` profile is loopback-only and its token-signing key is process-local.
Do not use it as a shared or production authentication setup. See the
[local source development guide](docs/internal/local-source-development.md),
[API reference](docs/external/api-endpoints-and-flows.md), and
[internal Postman guide](docs/internal/local-development-postman-guide.md).
