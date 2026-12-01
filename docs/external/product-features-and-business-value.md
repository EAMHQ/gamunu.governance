# gamunu.governance: product features and business value

gamunu.governance is a product from **Enterprise Agent Management**. For a
plain-language introduction, see the [product overview](./product-overview.md).

This guide explains what Gamunu Governance currently does, how its main
business logic works, who benefits from it, and which capabilities should not
yet be sold as guaranteed product entitlements. It is based on the Java source,
database migrations, runtime configuration, and deployment files in this
repository.

> **Scope note:** This is an implementation overview, not a compliance
> certification, security guarantee, or product roadmap. Features described
> below are limited to the behavior implemented in the current code.

## 1. What the product is

Gamunu Governance is a Java/Spring Boot gateway that sits between an
organization's applications or AI agents and configured AI providers or MCP
servers. Instead of letting every application connect directly to those
services, the organization can route traffic through one place that applies
identity, tenant, policy, data-handling, and audit controls.

The product has two connected roles:

- **Data path:** receives AI chat and MCP requests, checks them, and forwards
  permitted requests to configured upstream services.
- **Governance/control path:** stores tenant policies, model inventory, tool
  rules, approval decisions, audit records, monitoring baselines, and alerts in
  PostgreSQL, then exposes APIs to operate and inspect that information.

In business terms, it is intended to help a company answer: **Who is using AI,
which AI and tools may they use, what controls apply, what activity happened,
and what evidence can we review afterward?**

## 2. Main capabilities

| Capability | What the current implementation does | Business value and boundary |
|---|---|---|
| Governed chat gateway | Accepts OpenAI-compatible `POST /v1/chat/completions` requests, evaluates policy, forwards allowed requests to a primary provider, supports standard and SSE responses, and can retry a configured fallback on network errors, HTTP 429, and HTTP 5xx. | Gives teams one control point instead of implementing governance separately in each application. Providers must accept the same request format; failover can result in duplicate billing if the primary completed work but its response was lost. |
| Enterprise identity and tenant checks | Uses Spring Security JWT authentication. Chat policy checks can enforce company email domain, consumer-account blocking, department, clearance, MSP organization relationship, and agent-surface rules. MCP proxy requests also apply tenant identity/domain and department checks, plus per-tool clearance. | Helps apply organization-specific access decisions. Consumer-domain blocking uses a finite list and tenant configuration; it is not a universal account classifier. The product does not include a complete tenant onboarding or identity-administration portal. |
| Policy decisions and operator controls | Applies per-tenant, per-model policies for failure mode, maximum requests per user, PII handling, required clearance, autonomous-agent access, and chatbot state. Reviewer-authorized controls can activate, reroute, or stop a chatbot policy. | Lets governance teams change AI access behavior without changing each client application. Request counters and caches are local to each application process, not a shared distributed quota service. |
| Prompt data-loss checks | Scans text content, multimodal text parts, and structured tool arguments for supported patterns such as selected API/cloud credentials, US SSNs, payment-card numbers, and email addresses. Critical credential patterns are blocked; other detected values can be redacted when the tenant policy enables it. Output redaction covers standard responses and streamed content/tool-argument fields. | Can reduce accidental transmission of some sensitive input to an AI provider. This is pattern-based detection, not a complete DLP product or guarantee that all sensitive data is found. |
| AI model inventory and lifecycle | Maintains tenant-scoped model assets, owners, purpose, risk tier, lifecycle stage, request counts, PII-trigger counts, and average latency. Unknown models can be recorded asynchronously as `SHADOW_UNAPPROVED`. A tenant policy can restrict traffic to `PRODUCTION` assets; deprecated assets are denied. | Gives governance owners visibility into models actually requested through the gateway and a review path before production use. It inventories traffic seen by this gateway, not every AI system in the company. |
| MCP tool governance | Routes to named, configured MCP servers; applies tenant identity/domain and department checks; filters `tools/list`; checks tool allow rules, per-tool clearance, autonomous-agent permission, an administrator-approved JSON Schema, and selected argument patterns. Configured remote endpoints must use HTTPS; HTTP is allowed only for loopback. | Helps organizations put policy checks around AI-agent tool access instead of treating every tool call as trusted. The validator supports a bounded JSON Schema subset; argument checks are not a general-purpose sandbox or proof that a tool is safe. |
| Human approval and execution | For tools configured to require approval, creates a tenant-scoped `PENDING` record and returns HTTP 202. A reviewer can approve or reject it. Approval submits the stored sanitized action once to the configured MCP server. | Supports a human review checkpoint before a high-risk action. Network or audit failures can leave the result `EXECUTION_UNKNOWN`; the gateway does not retry unknown actions. Check the MCP server before manual recovery. |
| Resilience controls | Uses an in-memory per-user request window, a concurrency bulkhead, and a circuit breaker around chat upstream calls. Policies can fail open or fail closed when policy evaluation encounters an internal error. | Helps limit load and contain upstream failures. These controls are process-local; they do not coordinate quotas or circuit state across replicas. |
| Audit records | Waits for durable acknowledgements for authorization and completion records, stores tenant-scoped audit rows in PostgreSQL, serializes sequence updates across gateway instances, computes SHA-256 hash links, and signs batch checkpoints with Ed25519 and external anchors. In-flight action leases allow a surviving node to write `AUDIT_GAP` markers after a process disappears. | Provides tamper-evident operational evidence and trace correlation. Requests are rejected when audit persistence cannot be confirmed before action; a streaming response can be interrupted if completion persistence later fails. Verification requires configured signing keys and separately administered durable anchor storage. |
| Compliance posture and risk views | Produces a tenant-scoped operational-readiness summary with a small set of mapped control indicators, a per-asset risk register, alert listing/acknowledgement, and telemetry evaluation against stored baselines. | Gives teams a starting point for operational review and evidence collection. The mappings and lexical/metric checks are limited heuristics; the output explicitly disclaims legal advice or proof of compliance with a framework. |
| Operational diagnostics | Exposes health and Prometheus endpoints and a reviewer-authorized, feature-gated support-bundle download containing selected runtime diagnostics without provider URLs or API-key values. | Helps operators troubleshoot health and deployment state. The support bundle is deployment-wide, not a tenant-specific evidence export; review it before sharing. |
| Offline license status | Verifies an Ed25519-signed token, checks a local revocation table, and gates selected MCP, inventory, compliance, and support-bundle APIs by feature claim. After the grace period, core chat/audit remain available while add-on features are reduced. | Provides offline feature licensing. Seat, tenant-count, deployment-mode, and licensed RPM limits are not enforced. |

## 3. How a governed chat request works

The main business logic runs in this order:

1. **Authenticate:** Spring Security validates the Bearer token. The gateway
   obtains the caller's subject and tenant from verified claims; the request
   body and tenant header are not allowed to choose another tenant.
2. **Resolve organization policy:** the service looks up the active tenant and
   a model-matching policy from its in-memory cache, which is refreshed from
   PostgreSQL.
3. **Check access:** the policy engine checks business identity and configured
   attributes such as allowed email domain, department, clearance, MSP
   relationship, and whether an agent surface is allowed.
4. **Apply operational control:** it checks the chatbot state and the
   per-user request limit. A killed policy is denied; a reroute policy can
   replace the requested model with its configured target.
5. **Check model lifecycle:** the effective model is checked against the
   tenant's inventory policy. Unknown models may be recorded as shadow assets;
   policies can block unapproved or deprecated models.
6. **Inspect input:** message text is scanned. Critical credential patterns
   are denied; other supported sensitive patterns can be redacted before
   forwarding if the policy enables redaction.
7. **Call the provider:** permitted requests are sent to the configured
   upstream. Bulkhead and circuit-breaker controls protect this path.
8. **Process the response and record metadata:** streaming chunks pass through
   the stream interceptor; request outcome, status, duration, and risk tags are
   queued for audit and telemetry processing.

This flow is useful when a company wants centrally managed controls for
multiple clients, but it does not replace the identity provider, AI provider,
customer network controls, or operational monitoring.

## 4. How MCP governance works

1. A client submits JSON-RPC to `/v1/mcp/proxy` and chooses a configured MCP
   server by name; it cannot provide an arbitrary destination URL.
2. For `tools/list`, the gateway returns only tools allowed for the caller's
   tenant and clearance.
3. For `tools/call`, the gateway checks the tenant's tool rule, minimum
   clearance, selected argument patterns, and critical-credential patterns.
4. A permitted tool call is forwarded to the configured server. If the rule
   requires human approval, the gateway creates a pending approval instead of
   forwarding that call.
5. A reviewer can approve or reject the pending action. Approval atomically
   claims the request and submits its stored sanitized arguments to the
   configured MCP server once. Rejection does not execute it. If the gateway
   cannot determine whether the server completed an approved action, the
   result is `EXECUTION_UNKNOWN`; an operator must check the MCP server before
   deciding what to do next.

This is most useful for agent deployments where tool access needs to be
allowlisted, reviewed, and traceable. It is not a replacement for least-
privilege credentials, server-side authorization, or sandboxing at the MCP
server.

## 5. Who uses it

- **AI/platform engineering:** integrate applications with one governed chat
  endpoint and manage provider connectivity.
- **Security and identity teams:** map trusted OIDC claims to tenant and
  reviewer/ingestor roles, configure network and secrets, and review access
  controls.
- **AI governance/model owners:** inspect the model inventory, set lifecycle
  stages, assign owners, and review shadow models and risk factors.
- **MCP/agent operators:** configure trusted servers and tool policies, then
  review high-risk approval records.
- **Compliance and audit teams:** review audit-chain status, posture
  indicators, operational risk, telemetry alerts, and trace IDs.
- **Operations/support:** monitor health, resource state, upstream resilience,
  database connectivity, and sanitized support diagnostics.

The current code is a service and API, not a complete end-user product
experience: the repository does not include a governance web console,
self-service tenant setup, customer identity provisioning, billing, or a
centralized multi-replica administration plane.

## 6. Why this can be useful to a business

When deployed and configured appropriately, the product can help a business:

- **Reduce duplicated control work:** apply shared checks at the gateway
  rather than building every check into every client.
- **Reduce selected data-egress risks:** block or redact known sensitive
  patterns before prompts reach an external provider.
- **Improve change control:** pause, throttle, or reroute a model policy
  without requiring every consuming application to release a code change.
- **Improve AI asset visibility:** discover models used through the gateway,
  record owners and intended purposes, and track lifecycle status.
- **Govern agent capabilities:** restrict configured MCP tools and introduce
  reviewer decisions for selected high-risk actions.
- **Support investigations:** correlate requests with trace IDs and review
  append-only, hash-linked audit metadata.
- **Make operational issues visible:** surface latency/refusal changes and
  selected fairness-marker alerts for human investigation.
- **Create a common integration boundary:** allow application teams to use a
  compatible chat API while operations teams retain control of the upstream
  connection.

These are potential operational benefits, not guaranteed reductions in
incidents, audit costs, or legal exposure. Results depend on correct identity
claims, tenant/policy configuration, upstream and network security, customer
testing, and operational response.

## 7. Limitations to understand before deployment

Consider these limitations when evaluating and configuring your deployment:

### Tenant setup and isolation

- The schema and request paths are tenant-aware, and several administrative
  actions now require verified tenant scope and reviewer authority.
- There is no tenant provisioning API or self-service organization setup.
- Do not rely on shared-company isolation without end-to-end testing of every
  route and background job. Use a separate deployment and database where hard
  isolation is required.

### Guided development authentication

- `application.yml` currently sets `GAMUNU_SETUP_GUIDED_MODE` to `true` when
  the environment variable is absent. Guided authentication is restricted by
  code to the `dev` profile and loopback binding, and the dev signing key is
  random and process-local.
- A non-dev deployment with guided mode still true fails closed during
  startup; it does not provide production OIDC authentication. Set
  `GAMUNU_SETUP_GUIDED_MODE=false` explicitly in every shared or production
  deployment and configure the OIDC issuer.
- Guided mode is for isolated local development, not customer deployments.
  See the [configuration guide](./configuration-guide.md) for production
  authentication settings.

### Licensing and commercial limits

- The runtime verifies signed license tokens and gates selected MCP,
  inventory, compliance, and support-bundle APIs by feature claims.
- Seat count, tenant count, deployment mode, edition, and licensed RPM limits
  are not enforced. Feature gates do not cover every API or entitlement.
- Ask Enterprise Agent Management to confirm the supported licensing process
  and enforced limits for the exact release supplied to you. See the
  [customer license guide](./license-setup.md).

### Scope of governance and monitoring

- PII handling is based on a finite set of regular-expression patterns, not a
  general-purpose classifier. Validate both standard and streaming response
  redaction with the actual provider payload formats before relying on output
  sanitization.
- Drift/fairness monitoring uses in-memory windows, simple baseline
  comparisons, and a small set of literal bias markers. Treat alerts as
  investigation signals, not definitive findings.
- Approval submits the stored MCP action once, but the gateway cannot guarantee
  exactly-once effects at the remote server. Ambiguous outcomes require manual
  reconciliation and are not retried automatically.
- Audit-event persistence uses a bounded asynchronous queue, but requests wait
  for durable confirmation. Database or audit persistence failures can reject
  requests with HTTP 503; there is no 24-hour database-outage serving
  guarantee. Configure production signing keys with durable custody.
- Request/session counters and several caches are JVM-local. They are not
  coordinated quotas across replicas.
- `SIDECAR` is a configuration value, not a separate implemented runtime
  architecture. A configured upstream fallback is used after a primary
  network failure, HTTP 429, or HTTP 5xx response; it needs a separate key.
- The compliance posture is a limited mapping report; it does not certify
  compliance with EU AI Act, ISO 42001, NIST AI RMF, SOC 2, HIPAA, or other
  requirements.

## 8. Questions for your deployment team

Before installing, your team should decide:

1. Which applications and AI agents will send traffic through the gateway?
2. Which identity provider issues their tokens, and which trusted claims and
   roles will it provide?
3. Whether this installation needs a dedicated runtime and database.
4. Which AI providers and MCP servers are approved, and who owns their
   credentials.
5. Which departments, clearance levels, model lifecycle rules, and MCP tools
   your policies should allow.
6. What retention, availability, disaster-recovery, data-residency, and
   monitoring requirements apply.
7. Whether your contract requires seat, tenant, feature, or throughput limits;
   confirm with Enterprise Agent Management whether each is technically
   enforced in the release you receive.

## 9. Related documentation

- [Product overview](./product-overview.md)
- [Feature-to-API guide](./feature-api-guide.md)
- [API endpoints and request flows](./api-endpoints-and-flows.md)
- [Docker Hub installation](./docker-hub-installation.md)
- [Configuration guide](./configuration-guide.md)
- [License setup and limitations](./license-setup.md)
