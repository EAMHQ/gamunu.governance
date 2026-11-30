# AGENT.md — Gamunu Governance Engineering & Shipping Blueprint

## 1. Project Overview & Mission

**Gamunu Governance** is a Fortune 500-grade, API-first **Trusted AI Governance & Agent Control Plane** built on **Java 21** and **Spring Boot 4.2.0**. It acts as an inline, ultra-low-latency reverse proxy and policy enforcement gateway between enterprise applications (chatbots, IDEs, internal tools, and autonomous MCP agents) and upstream LLM/tool providers (OpenAI, Anthropic, Azure OpenAI, Bedrock, Ollama, and MCP servers).

### Core Product Capabilities (15 Enterprise Pillars)
1. **Drop-In OpenAI-Compatible Proxy (`/v1/chat/completions`)**: Zero-code-change integration for JSON and Server-Sent Events (SSE) streaming workloads.
2. **Split Control Plane & Hot Data Plane**: PostgreSQL persistence paired with a microsecond Caffeine in-memory cache that survives database outages.
3. **24/7 Self-Healing Resilience**: Resilience4j circuit breakers, concurrency bulkheads, and per-policy `FAIL_OPEN` vs. `FAIL_CLOSED` routing.
4. **Remote Chatbot Control**: Live kill-switch (`KILLED`), traffic throttling (`THROTTLED`), and instant model failover (`REROUTE`).
5. **Multi-Tenancy & MSP Hierarchy**: Strict tenant isolation with Managed Service Provider (`msp_parent_id`) delegation and PSA webhook alerts.
6. **Federated OIDC/JWT Identity**: Zero local password storage; validates corporate Okta, Microsoft Entra ID, or Keycloak tokens via cached JWKS.
7. **Hard Business-Tenant Enforcement**: Blocks personal/consumer accounts (`gmail.com`, `outlook.com`, Microsoft consumer tenant GUID) across Browser, Desktop, Mobile, and Agent surfaces.
8. **In-Memory Claims-Based ABAC**: Evaluates department, security clearance (`PUBLIC` to `RESTRICTED`), and client surface in RAM in under 0.3 ms.
9. **Tamper-Evident Hash-Chained Audit Log**: Append-only SHA-256 hash chain with periodic Ed25519 checkpoints, PostgreSQL mutation triggers, and an Auditor Verifier API/CLI.
10. **Privacy-Safe Configurable Logging**: Per-tenant `METADATA_ONLY`, `REDACTED_CONTENT`, or `ENCRYPTED_FULL` audit modes.
11. **Offline Cryptographic Licensing**: Ed25519 signed offline license validation with key rotation, local revocation list, and a 14-day Fail-Open grace period.
12. **Air-Gapped Sanitized Support Bundle**: One-click `.zip` diagnostic export with all secrets and prompts stripped for customer inspection.
13. **Two-Tier Sensitive Data Discovery & Streaming PII Redaction**: Inbound secret blocking (`422`), Luhn-verified PCI/SSN scrubbing, and a 48-character sliding-window SSE stream buffer.
14. **MCP & Autonomous Agent Control Plane (`/v1/mcp/proxy`)**: JSON-RPC 2.0 capability filtering (`tools/list`), default-deny tool allowlists, SQL/shell injection blocking, runaway loop breakers, and Human-in-the-Loop (HITL) approval workflows.
15. **AI Asset Inventory, Automated Factsheets, Bias/Drift Telemetry & Regulatory Compliance Mapping**: Continuous risk scoring and automated evidence mapping to EU AI Act, NIST AI RMF, ISO/IEC 42001, HIPAA, and SOC 2.

---

## 2. Technology Stack & Runtime Baseline

| Layer | Technology / Version | Engineering Rationale |
| :--- | :--- | :--- |
| **Language & JVM** | Java 21 (Amazon Corretto / Eclipse Temurin) | Project Loom Virtual Threads (`spring.threads.virtual.enabled=true`) deliver massive concurrency with readable, synchronous Java code. |
| **Framework** | Spring Boot `4.2.0` (Tomcat 11, Spring Security OAuth2 Resource Server) | Enterprise-standard dependency injection, health probes, OpenAPI 3.1 docs, and native JWT/JWKS validation. |
| **Serialization** | Jackson 3 (`tools.jackson.databind.*`) | Spring Boot 4 standard JSON engine; `@JsonAnySetter` ensures forward compatibility with evolving LLM schemas. |
| **Primary Database** | PostgreSQL `16+` with Flyway (`spring-boot-starter-flyway`) | ACID-compliant Control Plane, append-only partitioned audit storage, and zero-downtime schema migrations. |
| **Hot Data-Plane Cache** | Caffeine Cache (JVM Heap) | Sub-50-microsecond policy and tenant lookups with W-TinyLFU eviction and 24-hour outage survival TTL. |
| **Fault Tolerance** | Resilience4j `2.4.0` (`circuitbreaker`, `bulkhead`) | Pure Java, virtual-thread-safe circuit breaking and concurrency shedding without AOP proxy overhead. |
| **Cryptography** | JDK 21 Native `SHA-256`, `HmacSHA256`, `Ed25519` | Zero external native C-library dependencies for audit hash chaining, checkpoint signing, and offline license verification. |
| **Packaging & Runtime** | Docker (Multi-stage Rootless) & Kubernetes / Sidecar | Single binary artifact supporting both Centralized Gateway mode and Per-App Sidecar mode. |

---

## 3. Non-Negotiable Architectural Invariants

Every developer and AI coding agent modifying this repository **MUST** obey these seven rules:

1. **Never Query PostgreSQL on the Hot Proxy Path**: Controllers (`ChatProxyController`, `McpGovernanceController`) and interceptors (`SelfHealingPolicyEngine`, `SlidingWindowStreamRedactor`) must NEVER inject `JdbcTemplate` or repositories for per-request policy reads. Load state asynchronously via `@Scheduled` background refreshers into `Caffeine` caches.
2. **Keep Code Synchronous & Virtual-Thread Friendly**: Do NOT introduce WebFlux, `Mono`, `Flux`, or reactive Netty dependencies. Use standard blocking I/O (`RestClient`, `InputStream`, `OutputStream`) running on Java 21 Virtual Threads. Avoid `synchronized` blocks around network I/O; use `ReentrantLock` or short in-memory critical sections.
3. **Use Jackson 3 Package Namespaces Only**: Always import `tools.jackson.databind.ObjectMapper`, `tools.jackson.databind.JsonNode`, and `tools.jackson.databind.node.ObjectNode`. Never import legacy `com.fasterxml.jackson.*` packages.
4. **Preserve SOLID SPI Extension Points**: Core proxy controllers depend strictly on interfaces inside `com.gamunu.governance.proxy.spi.GovernanceContracts` (`PolicyEvaluator`, `StreamChunkInterceptor`, `GovernanceEventSink`). Add new governance capabilities by implementing or composing these contracts rather than bloating controller methods.
5. **Enforce Expand-and-Contract Flyway Migrations**: Never rename or drop an existing database column in a single migration (`V1__...`, `V2__...`). Add new nullable/defaulted columns first so rolling Kubernetes upgrades never break active pods.
6. **Never Block Production Traffic on Licensing or Telemetry Faults**: Offline license expiration must enter the 14-day `GRACE_PERIOD` (fail-open), and audit queue saturation must drop excess telemetry events rather than stalling user chat responses.
7. **Zero Secrets in Logs, Errors, or Support Bundles**: Never log raw `Authorization` headers, API keys, JWT tokens, or unredacted user prompts. Always attach `X-Gamunu-Trace-Id` for correlation.

---

## 4. Repository & Package Structure

```text
gamunu-governance/
├── pom.xml                                      # Maven build (Spring Boot 4.2.0, Java 21, Flyway, Resilience4j)
├── docker-compose.yml                           # Local PostgreSQL 16 development stack
├── AGENT.md                                     # This architecture & shipping blueprint
└── src/
    ├── main/
    │   ├── java/com/gamunu/governance/
    │   │   ├── GamunuGovernanceApplication.java # Spring Boot entry point
    │   │   ├── config/
    │   │   │   ├── GamunuProperties.java        # Typed configuration properties (@ConfigurationProperties)
    │   │   │   └── GuidedSetupValidator.java    # Startup validator with plain-English fix hints
    │   │   ├── proxy/
    │   │   │   ├── spi/GovernanceContracts.java # Core SPIs: PolicyEvaluator, StreamChunkInterceptor, GovernanceEventSink
    │   │   │   ├── ChatCompletionEnvelope.java  # Forward-compatible OpenAI request model (@JsonAnySetter)
    │   │   │   ├── ChatProxyController.java     # /v1/chat/completions HTTP & SSE streaming proxy
    │   │   │   └── AsyncGovernanceEventSink.java# Non-blocking Virtual Thread audit queue worker
    │   │   ├── resilience/
    │   │   │   ├── TenantPolicyCache.java       # Caffeine RAM cache for tenants & policies (survives DB outage)
    │   │   │   ├── SelfHealingPolicyEngine.java # Circuit breaker, bulkhead, Fail-Open/Closed & DLP orchestration
    │   │   │   ├── ChatbotControlController.java# /api/v1/control/chatbots/state (KILLED, REROUTE, THROTTLED)
    │   │   │   └── SupportBundleController.java # /api/v1/ops/support-bundle sanitized ZIP exporter
    │   │   ├── identity/
    │   │   │   ├── SecurityConfig.java          # Stateless OAuth2 Resource Server JWT + Guided Mode HMAC decoder
    │   │   │   ├── VerifiedCallerIdentity.java  # Normalized OIDC claims extractor across Browser/Desktop/Mobile/Agent
    │   │   │   ├── HardTenantAndAbacGuard.java  # Personal-account domain blocker + RAM clearance/department ABAC
    │   │   │   └── DevTokenController.java      # /api/v1/dev/token local JWT minter (active only in guided-mode)
    │   │   ├── audit/
    │   │   │   ├── CryptoUtils.java             # SHA-256 & Ed25519 signature primitives
    │   │   │   ├── HashChainedAuditSink.java    # Append-only SHA-256 hash chain + Ed25519 checkpoints
    │   │   │   └── AuditChainVerifier.java      # /api/v1/audit/verify/{tenantId} cryptographic chain verifier
    │   │   ├── licensing/
    │   │   │   └── OfflineLicenseManager.java   # Air-gapped Ed25519 license verifier + 14-day Fail-Open grace period
    │   │   ├── redaction/
    │   │   │   ├── PiiRedactionEngine.java      # DFA regex + ISO/IEC 7812 Luhn checksum scrubber
    │   │   │   ├── SlidingWindowStreamRedactor.java # 48-char sliding lookahead buffer for split SSE tokens
    │   │   │   └── InboundPromptSanitizer.java  # Pre-egress secret blocker (422) & PII masker
    │   │   ├── mcp/
    │   │   │   ├── McpAgentGuardrailService.java# Tool allowlists, loop breaker, SQL/shell injection guard, HITL gate
    │   │   │   └── McpGovernanceController.java # /v1/mcp/proxy JSON-RPC 2.0 proxy + supervisor approval API
    │   │   ├── inventory/                       # [STEP 7] AI Asset Registry, Automated Factsheets & Lifecycle Gates
    │   │   └── compliance/                      # [STEPS 8-9] Bias/Drift Telemetry & EU AI Act / NIST / SOC2 Mapper
    │   └── resources/
    │       ├── application.yml                  # Default Guided Setup configuration (ports 8080 / 5432)
    │       └── db/migration/
    │           ├── V1__init_control_plane.sql   # tenants, governance_policies, seed default-tenant
    │           ├── V2__identity_and_msp_tenants.sql # MSP parent hierarchy, domain allowlists, ABAC clearance
    │           ├── V3__audit_chain_and_licensing.sql # audit_events, immutability trigger, license_revocations
    │           ├── V4__mcp_agent_governance.sql # mcp_tool_policies, agent_action_approvals (HITL)
    │           ├── V5__ai_inventory_and_factsheets.sql # [STEP 7] Registered models, owners, risk tiers, lifecycle state
    │           └── V6__compliance_and_drift_metrics.sql# [STEPS 8-9] Drift baselines, bias alerts, control mappings
    └── test/                                    # Unit, integration (Testcontainers), and security regression tests