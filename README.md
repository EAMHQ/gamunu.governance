# **[gamunu.governance](https://github.com/EAMHQ/gamunu.governance)**

**A product by Enterprise Agent Management.**

It sits between applications or AI agents and configured AI providers or MCP
servers. It checks identity and policy, applies selected data-handling
controls, forwards permitted requests, and provides APIs for inventory,
operations, and governance review.

The project is an API service and deployment foundation—not a complete
governance web console or self-service SaaS product. It requires PostgreSQL,
an identity provider for shared/production use, and an AI provider for
successful live chat requests.

## What it does

- **Governed AI chat proxy:** accepts OpenAI-compatible chat-completion
  requests, checks policy, and forwards allowed traffic to a configured
  upstream provider. Supports standard JSON and server-sent event (SSE)
  streaming responses.
- **Identity and tenant-aware policy:** authenticates Bearer JWTs and uses
  verified tenant, subject, department, clearance, email, and related claims
  for policy decisions.
- **Policy controls:** applies per-tenant/model policies, request limits,
  failure modes, chatbot state, autonomous-agent access, and model lifecycle
  gates. Reviewer-authorized actions can change chatbot state or reroute a
  model.
- **Prompt data checks:** scans supported message patterns for selected
  credentials and sensitive data; critical credential patterns are blocked,
  and other detected patterns can be redacted when policy enables it.
- **AI inventory:** tracks models seen through the gateway, lifecycle stage,
  owner, intended purpose, risk tier, and selected operational metrics.
- **MCP governance:** filters tool discovery, checks tool rules and caller
  clearance, blocks selected risky arguments, and records human-approval
  requests for configured tools.
- **Audit and compliance views:** stores tenant-scoped, hash-linked audit
  metadata and provides audit verification, inventory, posture, risk-register,
  telemetry, and alert APIs.
- **Operations support:** exposes health/Prometheus endpoints and a sanitized
  support bundle.

The gateway complements—not replaces—your identity provider, AI provider,
network controls, MCP server authorization, monitoring, and human governance
processes.

## How a request is governed

For chat requests, the gateway validates the caller token, resolves the
verified tenant and matching model policy, checks identity and access
attributes, applies chatbot state and request limits, checks the model's
inventory lifecycle, inspects supported prompt patterns, and then forwards
allowed traffic. Outcomes and metadata are queued for audit and telemetry.

For MCP, clients select a configured server by name. The gateway filters
available tools and checks each tool call against tenant policy, clearance,
approved JSON Schema, and argument guardrails. If a tool needs human approval,
the gateway stores the sanitized request and waits. A reviewer approval then
submits that stored action to the configured MCP server; ambiguous outcomes
are marked `EXECUTION_UNKNOWN` and are never retried automatically.

## Requirements

- Java 21 JDK for local builds and runs.
- Docker Engine/Desktop with Docker Compose for the local PostgreSQL service.
- PostgreSQL for runtime state; Flyway applies the repository's migrations.
- A configured AI provider and its credentials for live chat requests.
- A production OIDC issuer and securely injected credentials for deployed use.

## Quick start on Windows

Run these commands from PowerShell at the repository root.

1. Start the local database:

   ```powershell
   docker compose up -d postgres
   ```

2. Start the gateway in isolated local-development mode:

   ```powershell
   $providerKey = Read-Host "Provider API key" -AsSecureString
   $env:GAMUNU_UPSTREAM_API_KEY = (New-Object System.Net.NetworkCredential("", $providerKey)).Password
   .\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev
   ```

   The `dev` profile binds to `127.0.0.1` and enables local guided
   authentication. A non-empty provider key is required at startup; a real
   provider key is needed for a successful live chat request. The key is read
   from the process environment and is not forwarded from the caller's
   Authorization header. Check the service:

   ```powershell
   Invoke-RestMethod http://localhost:8080/actuator/health
   ```

   A local evaluation token can be minted from `POST /api/v1/dev/token`; the
   request requires an email. For live AI calls, configure the provider URL
   and credentials in the process environment. Never put real secrets in
   source control, this README, or image build arguments.

   If launching from IntelliJ IDEA, add `GAMUNU_UPSTREAM_API_KEY` under
   **Run > Edit Configurations > Environment variables** for the application
   run configuration, and select the `dev` profile. The profile alone does
   not set the provider key; keep the run configuration local and do not
   commit it.

3. Run the tests and verification build while PostgreSQL is available:

   ```powershell
   .\mvnw.cmd clean verify
   ```

4. Stop the gateway in its terminal with `Ctrl+C`, then clear the process
   secret and stop the local database:

   ```powershell
   [Environment]::SetEnvironmentVariable("GAMUNU_UPSTREAM_API_KEY", $null, "Process")
   $providerKey.Dispose()
   docker compose down
   ```

The Compose file starts PostgreSQL only. It does not start the gateway.
Development database credentials are for local use only.

## Production configuration

Before deploying:

- Set `GAMUNU_SETUP_GUIDED_MODE=false` explicitly.
- Configure `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` for the
  customer's OIDC provider and map trusted tenant and reviewer claims.
- Configure PostgreSQL through `SPRING_DATASOURCE_URL`,
  `SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD` (or the
  documented `GAMUNU_DB_*` variables).
- Configure `GAMUNU_UPSTREAM_BASE_URL` and securely inject the provider key as
  `GAMUNU_UPSTREAM_API_KEY` (required at startup).
- Configure MCP server names and URLs under `gamunu.mcp.servers`; remote MCP
  endpoints must use HTTPS. HTTP is allowed only for loopback development.
- Place the service behind a trusted TLS ingress/reverse proxy and use a
  secrets manager, least-privilege database credentials, backups, and
  monitoring.

**Guided-mode configuration caveat:** the current `application.yml` property
default is `true`. Code restricts guided authentication to the loopback-bound
`dev` profile and fails closed at startup outside that profile. Production
deployments must still explicitly set the property to `false` and configure
OIDC. Do not expose guided mode to a shared or public network.

The project builds a non-root Java 21 container and generates a CycloneDX SBOM.
Local Docker builds skip tests; the version-tag release workflow runs
`mvnw clean verify` before building and publishing a signed image. The
Kubernetes manifest is a reference template and must be reviewed for the
target environment.

## Important limitations

Do not treat the current repository as proof of the following capabilities:

- **Commercial license limits:** selected feature claims gate MCP, inventory,
  compliance, and support-bundle APIs. Seat, tenant-count, deployment-mode,
  and licensed RPM claims are not enforced. Do not treat those claims as
  runtime limits.
- **Automatic customer or tenant provisioning:** the database supports
  tenant-scoped records, but there is no tenant onboarding API or customer
  administration portal. Test isolation end to end; use dedicated deployments
  where required.
- **Complete DLP or compliance certification:** detection uses finite patterns
  and drift/fairness monitoring uses simple heuristics. Compliance reports are
  indicators, not certification or legal advice.
- **MCP execution certainty:** approvals submit the saved action once, but a
  network failure can leave the result `EXECUTION_UNKNOWN`. Check the MCP
  server before any manual retry.
- **Distributed quotas/resilience state:** several counters and caches are
  local to each JVM instance.
- **Provider fallback and sidecar behavior:** chat can retry a configured
  fallback after a network error, HTTP 429, or HTTP 5xx. It does not translate
  provider-specific formats, and the `SIDECAR` setting still does not select a
  separate runtime.

Review the customer-facing [deployment configuration](docs/external/configuration-guide.md)
and [license limitations](docs/external/license-setup.md) before installation.
The [product limitations page](docs/external/limitations.md) describes known
runtime and security boundaries.

## Project documentation

Browse the [documentation index](docs/README.md) for deployment, configuration,
API, data-handling, audit, and operations guides. For contributors, read
[CONTRIBUTING.md](CONTRIBUTING.md), the [security policy](SECURITY.md), and
[SUPPORT.md](SUPPORT.md).

The project is licensed under [Apache-2.0](LICENSE). The
[NOTICE](NOTICE), [third-party dependency inventory](THIRD_PARTY_LICENSES.md),
and [trademark policy](TRADEMARK.md) are included for repository and image
users.

## Customer handover documentation

Only the following `docs/external/` guides are intended for customer handover.
Do not include EAM engineering, release, or internal testing documents in a
customer handover package.

- [Product overview](docs/external/product-overview.md)
- [Product features and business value](docs/external/product-features-and-business-value.md)
- [Docker Hub installation guide](docs/external/docker-hub-installation.md)
- [Deployment configuration guide](docs/external/configuration-guide.md)
- [Feature-to-API guide](docs/external/feature-api-guide.md)
- [Complete API reference](docs/external/api-endpoints-and-flows.md)
- [Product limitations](docs/external/limitations.md)
- [License setup and limits](docs/external/license-setup.md)

## Sponsoring

There is no approved sponsorship program. See [SPONSORING.md](SPONSORING.md)
for the current status.
