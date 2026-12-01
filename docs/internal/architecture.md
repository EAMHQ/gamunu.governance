# gamunu.governance: product architecture

This document describes the implementation currently present in this repository. It is an architecture and file guide, not a claim that every capability described in planning material is fully wired into every runtime path.

## 1. Product at a glance

Gamunu Governance is a Java HTTP service that sits between client applications and AI providers. Its main request path accepts OpenAI-compatible chat-completion requests, authenticates the caller, applies tenant policy and data controls, sends approved requests to a configured upstream, and records completion metadata. Separate APIs govern MCP tool calls, AI asset lifecycle, audit verification, operational controls, and compliance telemetry.

The service is a single Spring Boot application with a PostgreSQL-backed control plane and JVM-local caches. It uses blocking Servlet/MVC APIs and Java `HttpClient`; the application configuration enables Java 21 virtual threads. PostgreSQL is a separate dependency, not embedded in the application container.

## 2. System context and component graph

```mermaid
flowchart LR
    Client[Chat clients / internal apps]
    Admin[Governance reviewers / operators]
    IdP[OIDC identity provider]
    Gateway[Gamunu Governance<br/>Spring Boot HTTP service]
    LLM[Configured LLM upstream]
    MCP[MCP servers<br/>configured by name]
    DB[(PostgreSQL)]
    Monitor[Prometheus / health probes]

    Client -->|Bearer JWT + /v1/chat/completions| Gateway
    Admin -->|Bearer JWT + governance APIs| Gateway
    IdP -. issuer/JWKS validation .-> Gateway
    Gateway -->|approved chat request| LLM
    Gateway -->|governed JSON-RPC| MCP
    Gateway <-->|policies, tenant data, audit, inventory,<br/>approvals, alerts, baselines| DB
    Monitor -->|/actuator/health and exposed management endpoints| Gateway
```

In the diagram, the identity provider validates tokens through Spring Security's resource-server JWT support. The gateway then reads verified claims from the security context. It does not forward the caller's JWT to configured MCP servers; that integration can use a server-specific bearer token.

## 3. Runtime technology

| Area | Technology in this repository |
| --- | --- |
| Language/runtime | Java 21; Eclipse Temurin 21 in the Docker build and runtime stages. |
| Web application | Spring Boot 4.2.0, Spring MVC/Servlet controllers, embedded Tomcat. |
| Authentication | Spring Security stateless OAuth2 Resource Server and JWT decoder; guided mode uses local HMAC JWT validation. |
| HTTP clients | JDK `java.net.http.HttpClient` for chat and MCP upstream calls. |
| JSON | Jackson is used, but source imports both `com.fasterxml.jackson.databind` and `tools.jackson.databind` namespaces in different components. |
| Persistence | PostgreSQL, Spring JDBC `JdbcTemplate`, and Flyway SQL migrations. The current domain services use direct JDBC rather than JPA repositories. |
| Hot caches | Caffeine for tenant policies, model inventory, MCP tool rules, and request/session counters. |
| Resilience | Resilience4j circuit breaker and bulkhead in the chat policy engine. |
| Cryptography | JDK SHA-256, HMAC-SHA256, and Ed25519 APIs. |
| Build and supply chain | Maven Wrapper, Spring Boot Maven plugin, CycloneDX Maven plugin for JSON/XML SBOM output. |
| Packaging/deployment | Multi-stage Docker image, PostgreSQL Docker Compose service for local use, and a Kubernetes reference manifest. |

`gamunu.deployment-mode` accepts `GATEWAY` or `SIDECAR`, but `SIDECAR` does
not select a distinct runtime. The chat proxy uses `fallback-base-url` after a
primary network failure, HTTP 429, or HTTP 5xx response. A configured fallback
must have its own non-empty API key, different from the primary provider key.
Caller OIDC tokens are not forwarded to either provider.

## 4. Main data flows

### 4.1 Chat completion: request to provider and response

```mermaid
sequenceDiagram
    autonumber
    participant C as Chat client
    participant S as Spring Security
    participant P as ChatProxyController
    participant E as SelfHealingPolicyEngine
    participant Cache as TenantPolicyCache / AiInventoryService
    participant DLP as InboundPromptSanitizer
    participant U as LLM upstream
    participant R as SlidingWindowStreamRedactor
    participant Q as AsyncGovernanceEventSink
    participant A as HashChainedAuditSink
    participant DB as PostgreSQL

    C->>S: POST /v1/chat/completions + Bearer JWT
    S->>S: Validate JWT and populate security context
    S->>P: Bind ChatCompletionEnvelope
    P->>P: Create trace ID and GovernanceContext
    P->>E: evaluatePreFlight(context, mutable payload)
    E->>S: Extract verified caller claims
    E->>Cache: Resolve tenant + model policy from RAM
    E->>E: Enforce tenant/ABAC, kill switch, per-user RPM
    E->>Cache: Check effective model lifecycle
    E->>DLP: Inspect inbound message text
    DLP-->>E: Deny secret or return sanitized payload
    E-->>P: Allow or Deny
    alt Denied
        P-->>C: JSON error + trace ID
        P->>Q: Queue completion event
    else Allowed
        P->>E: Acquire bulkhead and circuit-breaker permission
        P->>U: POST /v1/chat/completions
        alt Streaming response
            U-->>P: SSE data frames
            P->>R: Inspect each frame / hold tail
            R-->>P: Redacted frame(s) and completion tail
            P-->>C: Flush SSE frames
        else Standard response
            U-->>P: JSON response body
            P->>R: Intercept response body
            R-->>P: Processed response
            P-->>C: JSON response
        end
        P->>Q: Queue outcome and wait for durable acknowledgement
        P->>E: Record breaker result and release bulkhead
    end
    Q->>A: Persist batch on audit worker
    A->>DB: Append hash-linked audit row
    A->>DB: Update matching AI asset telemetry
    A->>Cache: Record drift/fairness observation in memory
```

Key details:

1. `SecurityConfig` authenticates requests before application controllers (except explicitly permitted paths). `ChatProxyController` parses the request into `ChatCompletionEnvelope`, keeps unknown top-level JSON fields, builds a trace ID, and creates a governance context.
2. The injected `PolicyEvaluator` is the primary `SelfHealingPolicyEngine`, rather than the baseline fallback lambda in `DefaultGovernanceHooks`. It reads authenticated JWT claims, resolves tenant and model policy from `TenantPolicyCache`, checks caller and model controls, and mutates the payload when a policy reroutes a model.
3. `InboundPromptSanitizer` examines string and structured text values in chat messages, multimodal text parts, and function/tool arguments. Critical cloud/API credentials cause a denial; other detected PII is replaced when the resolved policy enables redaction.
4. Upstream calls use `HttpClient`. A configured default upstream key takes precedence; otherwise, the proxy may use the incoming authorization header. A configured fallback is tried after primary network errors, HTTP 429, or HTTP 5xx responses. The configured upstream URL is `base-url` plus `/v1/chat/completions`.
5. For streamed responses, `SlidingWindowStreamRedactor` inspects content, text, refusal, and tool-argument fields and holds a 48-character tail per field across chunks before emitting. For standard JSON responses, it inspects message content and text parts. An uninspectable response raises an error rather than returning raw content.
6. `AsyncGovernanceEventSink` queues events to a bounded in-memory queue and delegates to `HashChainedAuditSink` on a virtual-thread worker. The request thread waits for durable acknowledgement; queue saturation, persistence failure, or timeout raises an audit error instead of returning success.

The context passed by `ChatProxyController` uses the verified JWT tenant and subject. An optional `X-Gamunu-Tenant` header must match the verified tenant or the request is rejected; the request body's `user` is provider payload data, not caller identity.

### 4.2 Policy, identity, and control-plane refresh

```mermaid
flowchart LR
    SQL[(PostgreSQL tenants + governance_policies)]
    TPC[TenantPolicyCache<br/>@PostConstruct + every 5 s]
    Caffeine[(Caffeine tenant and policy maps)]
    Engine[SelfHealingPolicyEngine]
    JWT[VerifiedCallerIdentity]
    Guard[HardTenantAndAbacGuard]
    Control[ChatbotControlController]

    SQL --> TPC --> Caffeine
    Engine --> Caffeine
    Engine --> JWT
    Engine --> Guard
    Control -->|UPDATE policy state/version| SQL
    Control -->|refreshAllPolicies now| TPC
```

The policy cache refreshes active tenants and policies from PostgreSQL every five seconds and keeps the last successfully cached values when a refresh fails. Requests resolve policy in RAM. Matching supports exact model identifiers, a trailing `*` prefix pattern, and a catch-all `*`. Chatbot control updates PostgreSQL and triggers a refresh on the current application node; cross-node propagation otherwise depends on scheduled refreshes.

`SelfHealingPolicyEngine` additionally maintains a Caffeine-backed per-user minute window, a Resilience4j circuit breaker, and a Resilience4j bulkhead. Its fail-open/fail-closed setting is used for exceptions within policy evaluation after a policy's failure mode has been resolved.

### 4.3 MCP: capability filtering, tool calls, and approval

```mermaid
flowchart TD
    Agent[Agent / MCP client]
    MC[McpGovernanceController]
    JWT[VerifiedCallerIdentity]
    Guard[McpAgentGuardrailService]
    Rules[(Caffeine MCP tool rules)]
    Config[gamunu.mcp.servers config]
    Server[Selected MCP server]
    Approval[(PostgreSQL agent_action_approvals)]
    Audit[GovernanceEventSink]
    Review[Reviewer decision endpoint]

    Agent -->|/v1/mcp/proxy JSON-RPC| MC
    MC --> JWT
    MC -->|tools/list| Server
    Server -->|tool list| MC
    MC --> Guard
    Guard --> Rules
    MC -->|filter visible tools| Agent
    MC -->|tools/call| Guard
    Guard -->|deny or sanitized permitted arguments| MC
    Guard -->|HITL requested| Approval
    MC -->|202 pending + approvalId| Agent
    Review -->|approve/reject for same tenant| Approval
    MC -->|permitted call| Config
    Config --> Server
    MC --> Audit
```

The request header `X-Gamunu-Mcp-Server` selects a configured server name, not a client-provided URL. For `tools/list`, the controller fetches the configured server's list and filters it using tenant rules and caller clearance. For `tools/call`, the guardrail service applies a per-session call cap, default-deny allowlisting, clearance checks, the tool's administrator-approved JSON Schema, simple destructive-command pattern detection, and credential scanning. A rule requiring human approval stores a pending approval row and returns HTTP 202 without forwarding the tool call. A reviewer approval atomically claims the pending row, records authorization, and sends the stored sanitized arguments to the configured server once. A network or audit ambiguity is marked `EXECUTION_UNKNOWN`; it is not retried automatically.

### 4.4 Audit, telemetry, inventory, and compliance

```mermaid
flowchart LR
    Request[Chat and MCP completion events]
    Queue[AsyncGovernanceEventSink]
    Audit[HashChainedAuditSink]
    AuditDB[(audit_events<br/>append-only trigger)]
    Assets[(ai_assets)]
    Drift[FairnessAndDriftMonitorService<br/>in-memory windows]
    Baseline[(telemetry_baselines)]
    Alerts[(drift_and_bias_alerts)]
    Inventory[AiInventoryService]
    Reports[Compliance controllers + mapper]
    Verify[AuditChainVerifier]

    Request --> Queue --> Audit
    Audit -->|canonical fields + SHA-256 chain| AuditDB
    Audit -->|counts, PII incidents, average latency| Assets
    Audit --> Drift
    Drift -->|scheduled comparison| Baseline
    Drift -->|bias / latency / refusal alerts| Alerts
    Inventory --> Assets
    Reports --> Inventory
    Reports --> Alerts
    Reports --> AuditDB
    Verify --> AuditDB
    Reports --> Verify
```

Audit appends use a per-tenant `audit_chain_heads` row locked with `SELECT ... FOR UPDATE`, with the audit rows and updated head committed in one transaction. This serializes writers across JVMs; groups of events for a tenant share one transaction. New records use deterministic, length-prefixed UTF-8 fields (`hash_version=2`) including the stored timestamp and privacy mode. Pre-V8 records retain the legacy verifier path. New batch tails are Ed25519-signed with a key ID and written create-only to the configured external checkpoint directory before the app acknowledges persistence. The verifier compares database records with those external anchors and detects missing or mismatched anchors. The directory must be persistent and independently administered; a local container filesystem does not protect against an administrator who can alter both stores. V8 blocks `TRUNCATE`; V9 tracks in-flight chat/MCP actions with renewable leases and records `AUDIT_GAP` after an owner disappears without a terminal record; V10 adds MCP argument schemas. Earlier migrations block audit row updates/deletes. The external anchor is not a WORM guarantee, and V8 does not retroactively anchor legacy rows.

The audit sink updates matching AI asset aggregate telemetry and records a live observation for the drift monitor. The monitor batches in-memory counters and runs every ten seconds to compare latency/refusal observations with stored baselines and create alerts. The compliance mapper combines tenant configuration, policy/tool counts, audit-chain verification, inventory lifecycle, and unacknowledged alerts into a summary and risk register.

## 5. HTTP surfaces

| Route | Implementation | Purpose |
| --- | --- | --- |
| `POST /v1/chat/completions` | `ChatProxyController` | Governed OpenAI-compatible proxy, standard JSON or SSE. |
| `POST /v1/mcp/proxy` | `McpGovernanceController` | MCP JSON-RPC tools/list and tools/call gateway. |
| `POST /api/v1/mcp/approvals/{approvalId}/decision` | `McpGovernanceController` | Record a tenant-scoped reviewer decision and execute an approved MCP action. |
| `POST /api/v1/control/chatbots/state` | `ChatbotControlController` | Persist chatbot state / reroute model and refresh policy cache. |
| `GET /api/v1/audit/verify/{tenantId}` | `AuditChainVerifier` | Verify sequence and hash-chain integrity. |
| `GET /api/v1/ops/support-bundle` | `SupportBundleController` | Download a reviewer-authorized, feature-gated ZIP of selected runtime diagnostics. |
| `/api/v1/inventory/**` | `AiInventoryController` | List assets, factsheets, and update lifecycle metadata. |
| `/api/v1/compliance/**` | Compliance controllers | Posture, risk register, alerts, acknowledgement, and sample evaluation. |
| `/api/v1/dev/token` | `DevTokenController` | Local guided-mode token minting; controller is conditional on guided mode. |
| `/actuator/**` | Spring Boot Actuator | Health and management endpoints as configured in `application.yml`. |

`SecurityConfig` permits `/swagger-ui/**`, `/v3/api-docs/**`, and `/actuator/health/**` without authentication, and requires authentication for other requests. The current Maven dependencies do not include an OpenAPI/Swagger implementation, so the permitted documentation paths do not by themselves mean API documentation is served there. `/api/v1/dev/**` is permitted only when guided mode is enabled with the `dev` profile and the server binds to loopback. The current `application.yml` property default is guided mode on, so production deployments must explicitly set it to `false` and configure OIDC. `application-dev.yml` is for loopback-only local development. Approval decisions, chatbot controls, asset lifecycle changes, and alert acknowledgement require reviewer/admin authority; telemetry ingestion requires a trusted telemetry-ingestor authority.

## 6. Database map and migration order

Flyway applies `src/main/resources/db/migration` on startup. PostgreSQL is the source of durable control-plane state; most request-time decisions are served from JVM caches.

| Migration | Objects introduced or changed | Runtime consumers |
| --- | --- | --- |
| `V1__init_control_plane.sql` | `tenants`, `governance_policies`, initial local tenant and policy. | `TenantPolicyCache`, policy engine, control API. |
| `V2__identity_and_msp_tenants.sql` | Tenant MSP/domain/department fields; policy clearance and autonomous-agent fields. | `TenantPolicyCache`, `HardTenantAndAbacGuard`. |
| `V3__audit_chain_and_licensing.sql` | Tenant audit mode; `audit_events`, append-only trigger, indexes; `license_revocations`. | `HashChainedAuditSink`, `AuditChainVerifier`, `OfflineLicenseManager`. |
| `V4__mcp_agent_governance.sql` | `mcp_tool_policies`, `agent_action_approvals`, initial tool rules. | `McpAgentGuardrailService`, `McpGovernanceController`. |
| `V7__mcp_autonomous_agent_control.sql` | Per-tool `allow_autonomous_agents` setting; defaults to `TRUE` to preserve existing behavior. | `McpAgentGuardrailService`. |
| `V8__transactional_audit_chain_heads.sql` | Transactional per-tenant chain heads, hash version/key metadata, and `TRUNCATE` guard. | `HashChainedAuditSink`, `AuditChainVerifier`. |
| `V9__audit_inflight_request_leases.sql` | In-flight chat/MCP action lease table for recovery gap markers. | `HashChainedAuditSink`. |
| `V10__mcp_tool_input_schemas.sql` | Per-tool JSON Schema column and schemas for the initial example tools. | `McpAgentGuardrailService`, `McpToolSchemaValidator`. |
| `V5__ai_inventory_and_factsheets.sql` | `ai_assets`, tenant model-enforcement flag, initial production asset. | `AiInventoryService`, lifecycle gate, audit telemetry, inventory APIs. |
| `V6__compliance_and_drift_metrics.sql` | `telemetry_baselines`, `drift_and_bias_alerts`, initial baseline. | `FairnessAndDriftMonitorService`, compliance APIs. |

The data-access code uses parameterized SQL with `JdbcTemplate`; there are no entity/repository files in the current Java source. `application.yml` sets Hibernate schema handling to `validate`, but schema evolution is assigned to Flyway.

## 7. Source-file catalog

### Application entry and configuration

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/GamunuGovernanceApplication.java` | Spring Boot entry point; scans typed configuration and exposes an `ObjectMapper` bean. |
| `src/main/java/com/gamunu/governance/config/GamunuProperties.java` | Typed `gamunu.*` settings for deployment, setup, upstream, and MCP server configuration. Used by startup validation, security, chat/MCP proxies, and support diagnostics. |
| `src/main/java/com/gamunu/governance/config/GuidedSetupValidator.java` | Validates guided mode's dev-profile and loopback-bind restrictions and checks the configured upstream URL. |

### Proxy contracts and request handling

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/proxy/ChatProxyController.java` | Main chat endpoint, context/trace creation, policy call, upstream HTTP/SSE transfer, response intercepting, and completion event submission. |
| `src/main/java/com/gamunu/governance/proxy/DefaultGovernanceHooks.java` | Conditional fallback beans for policy, stream interception, and logging sink. The concrete policy engine, stream redactor, and durable audit path are injected when present. |
| `src/main/java/com/gamunu/governance/proxy/AsyncGovernanceEventSink.java` | Primary bounded queue/decorator around durable audit persistence; worker writes are outside request threads. |
| `src/main/java/com/gamunu/governance/proxy/spi/GovernanceContracts.java` | Shared context, allow/deny result, policy evaluator, chunk interceptor, and event sink interfaces. |
| `src/main/java/com/gamunu/governance/proxy/model/ChatCompletionEnvelope.java` | Chat DTO with known model/messages/stream/user properties and preservation of additional JSON fields. |

### Identity and tenant enforcement

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/identity/SecurityConfig.java` | Stateless JWT security filter chain and guided-mode HMAC vs production issuer-based JWT decoder. |
| `src/main/java/com/gamunu/governance/identity/VerifiedCallerIdentity.java` | Extracts tenant, subject, email, department, clearance, client surface, and MSP claims from the authenticated JWT; also checks reviewer roles. |
| `src/main/java/com/gamunu/governance/identity/HardTenantAndAbacGuard.java` | Applies MSP parent, consumer identity/domain, and department restrictions to chat and MCP callers; chat policy evaluation also applies clearance and agent-surface restrictions. MCP tool rules separately control agent-surface permission and required clearance. |
| `src/main/java/com/gamunu/governance/identity/DevTokenController.java` | Guided-mode-only local developer JWT endpoint. |
| `src/main/java/com/gamunu/governance/identity/GuidedSetupSigningKey.java` | Creates the process-local random HMAC key shared by the dev-token issuer and guided-mode JWT decoder; it is not a production signing key. |

### Policy and resilience

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/resilience/TenantPolicyCache.java` | Scheduled PostgreSQL-to-Caffeine refresh and tenant/model policy lookups. |
| `src/main/java/com/gamunu/governance/resilience/SelfHealingPolicyEngine.java` | Primary policy implementation; orchestrates JWT identity, policy cache, ABAC, rate limiting, chatbot state, inventory, inbound DLP, breaker, and bulkhead. |
| `src/main/java/com/gamunu/governance/resilience/ChatbotControlController.java` | Updates policy state in PostgreSQL and refreshes the local policy cache. |
| `src/main/java/com/gamunu/governance/resilience/SupportBundleController.java` | Builds a ZIP of selected sanitized configuration, license, cache, breaker, audit-queue, and JVM diagnostics. |

### Redaction and auditing

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/redaction/PiiRedactionEngine.java` | Detects configured credential/PII patterns and returns a sanitized string plus category tags. Shared by prompt, stream, and MCP checks. |
| `src/main/java/com/gamunu/governance/redaction/InboundPromptSanitizer.java` | Scans chat message content before provider egress; blocks critical secrets and applies configured PII replacements. |
| `src/main/java/com/gamunu/governance/redaction/SlidingWindowStreamRedactor.java` | Implements the stream interceptor; parses response chunks, buffers a 48-character tail per trace, and flushes a final sanitized chunk. |
| `src/main/java/com/gamunu/governance/audit/HashChainedAuditSink.java` | Writes per-tenant sequence/hash-linked audit rows, periodic signed checkpoints, asset telemetry, and drift observations. |
| `src/main/java/com/gamunu/governance/audit/CryptoUtils.java` | SHA-256 and Ed25519 key/sign/verify utilities shared by audit and licensing code. |
| `src/main/java/com/gamunu/governance/audit/AuditChainVerifier.java` | Read-only verification API that checks sequence, previous-hash links, and recomputed entry hashes. |

### MCP agent governance

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/mcp/McpGovernanceController.java` | Authenticated JSON-RPC proxy; filters tools/list, submits tools/call for checks, forwards approved calls, records outcomes, and exposes the reviewer decision route. |
| `src/main/java/com/gamunu/governance/mcp/McpAgentGuardrailService.java` | Scheduled MCP rule cache, allowlist/clearance and argument checks, session call cap, and persistence of HITL approval requests. |

### AI inventory and compliance

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/inventory/AiInventoryService.java` | Scheduled asset cache, lifecycle gate, asynchronous discovery of unknown models, tenant asset listings, and operational-readiness factsheet generation with an explicit non-certification disclaimer. |
| `src/main/java/com/gamunu/governance/inventory/AiInventoryController.java` | Tenant-scoped inventory/factsheet endpoints and reviewer-authorized lifecycle updates. |
| `src/main/java/com/gamunu/governance/compliance/FairnessAndDriftMonitorService.java` | In-memory observations, scheduled baseline comparisons, and persisted drift/fairness alerts. |
| `src/main/java/com/gamunu/governance/compliance/ComplianceTelemetryController.java` | Tenant alert listing/acknowledgement and telemetry sample submission. |
| `src/main/java/com/gamunu/governance/compliance/RegulatoryComplianceMapperService.java` | Aggregates tenant state, audit verification, inventory, MCP policies, and alerts into operational-readiness indicators and a model risk register; it does not determine legal compliance. |
| `src/main/java/com/gamunu/governance/compliance/RegulatoryReportController.java` | Tenant-scoped posture and risk-register routes. |

### Licensing and tests

| File | Responsibility and connections |
| --- | --- |
| `src/main/java/com/gamunu/governance/licensing/OfflineLicenseManager.java` | Loads and validates an offline Ed25519 license, checks the local revocation table, and exposes license state/features. |
| `src/main/java/com/gamunu/governance/licensing/LicenseGeneratorCli.java` | Standalone license-token generator example; treat any signing-key material in this utility as sensitive and review key custody before use. |
| `src/test/java/com/gamunu/governance/GamunuGovernanceApplicationTests.java` | Spring context and chat-envelope round-trip/unknown-field tests. |
| `src/test/java/com/gamunu/governance/identity/VerifiedCallerIdentityTest.java` | Reviewer-role claim recognition and negative-case tests. |
| `src/test/java/com/gamunu/governance/resilience/SelfHealingPolicyEngineTest.java` | Per-user rate limit and rerouted-model inventory enforcement tests. |

## 8. Repository-level files

| File | Purpose |
| --- | --- |
| `pom.xml` | Java 21 Maven project, dependency declarations, Spring Boot executable packaging, and CycloneDX SBOM generation. |
| `mvnw`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties` | Cross-platform Maven Wrapper scripts and Maven distribution selection. |
| `src/main/resources/application.yml` | Default server, datasource, Flyway, Actuator, virtual-thread, upstream, and MCP settings. |
| `docker-compose.yml` | Starts a local PostgreSQL 16 container with a persistent named volume; it does not start the gateway. |
| `Dockerfile` | Builds the app and SBOM in a Java 21 builder stage, then copies them into a non-root Java 21 runtime image. |
| `deploy/kubernetes/gamunu-gateway.yaml` | Reference Kubernetes Secret, Deployment, and Service; requires production review and secret/config corrections before use. |
| `scripts/build-and-sign.sh` | Builds an unsigned local image and extracts its SBOM; the version-tag release workflow publishes and signs releases. |
| `docs/internal/local-source-development.md` | EAM contributor source development, testing, and troubleshooting instructions. |
| `AGENT.md` | Contributor engineering notes and verified implementation limits. |
| `.github/workflows/ci-cd.yml` | GitHub Actions validation and pull-request auto-merge workflow. |
| `.github/workflows/release-container.yml` | Runs full verification with PostgreSQL, publishes version-tagged Docker Hub images, signs with GitHub OIDC/Cosign, and attests the CycloneDX SBOM. |
| `.gitignore`, `.dockerignore`, `.gitattributes` | Git/build exclusions, Docker build-context exclusions, and text line-ending rules. |

Generated `target/` classes, JARs, reports, and SBOM files are build outputs and are not source-of-truth implementation files.

## 9. Important implementation boundaries

- **Per-node state:** Caffeine caches, request counters, circuit-breaker state, and live telemetry buckets are local to a JVM. Database refreshes keep nodes updated, but this is not a shared distributed cache.
- **Database availability:** Policy, MCP-rule, and inventory refreshers retain cached data on refresh errors. The MCP and inventory refreshers log failures; policy cache also exposes a database-reachability flag used in diagnostics.
- **Auditing:** The queue is bounded; saturation and persistence failures are surfaced to waiting callers, not reported as success. Audit records contain metadata and digests, not stored prompt bodies. The sink writes metadata fields and does not implement full-content/encrypted-content audit modes. In-flight leases recover missing terminal records after process failure, but a response stream may already have emitted bytes before its completion record is attempted.
- **Policy extensions:** `DefaultGovernanceHooks` provides fallback implementations, while Spring's primary/concrete beans provide the runtime policy, redaction, and durable audit implementations.
- **Configuration vs behavior:** Chat retries a configured fallback for primary network failures, HTTP 429, and HTTP 5xx; it does not translate provider-specific formats. The configured deployment mode is consumed in diagnostics/startup logging, but the code does not select separate gateway/sidecar execution strategies.
- **Security/deployment review:** The Kubernetes manifest is illustrative. Guided mode is enabled by the checked-in application default, so server deployments must set it deliberately to `false` and supply an issuer. Verify environment-variable names against Spring binding and review operational endpoints and secret injection before deployment.
- **Data boundaries:** Chat and MCP proxy requests apply tenant identity/domain and department checks; MCP calls additionally apply per-tool clearance. MCP approval, control-plane, audit verification, lifecycle, alert, and support-bundle APIs use authenticated caller context and endpoint-specific reviewer checks; telemetry ingestion uses a dedicated authority.
- **Serialization boundary:** The repository currently mixes Jackson package namespaces. The app entry point and chat DTO use `com.fasterxml.jackson`, while MCP, licensing, support-bundle, and stream-redaction code import `tools.jackson`. Treat this as a deliberate compatibility area to check when changing dependencies or serialization behavior.
- **Response redaction limits:** Standard JSON response redaction supports `choices[].message.content` strings and text parts; streaming redaction supports selected `delta` text fields including content and tool arguments. Unsupported response shapes are passed through unchanged; parsing failures are blocked. These controls are pattern-based, not comprehensive DLP.
- **Approval lifecycle:** An approved MCP action is sent once with an approval ID header. A timeout can leave the result unknown; the gateway does not automatically retry because an external side effect may already have happened.
- **Licensing:** Feature claims gate MCP, inventory, compliance, and support-bundle APIs. Seat, tenant-count, deployment-mode, and licensed RPM limits are not enforced.

## 10. Build and runtime lifecycle

1. Maven compiles the Java 21 source and packages the Spring Boot application; the package phase generates CycloneDX BOM files under `target/`.
2. Flyway applies pending SQL migrations during application startup.
3. Spring creates the MVC controllers, security chain, service beans, and the scheduled cache/telemetry refresh jobs.
4. The service listens on port `8080` by default. Local Compose provides only PostgreSQL; run the application separately with the Maven Wrapper or packaged JAR.
5. The Docker build repeats the Maven package step, copies the executable JAR and BOM to a smaller Java runtime image, runs as UID/GID `10001`, and probes `/actuator/health`.
6. Kubernetes runs multiple gateway replicas behind a Service. Each replica has its own in-memory caches and background workers and connects to the configured PostgreSQL database and provider endpoints.
