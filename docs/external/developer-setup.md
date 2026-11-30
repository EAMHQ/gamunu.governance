# Developer and Server Setup Guide

This guide covers building, configuring, and running the Gamunu Governance gateway locally or on a server. It describes the repository as it exists today; it does not change application behavior.

## 1. What the service does

Gamunu Governance is a Java/Spring Boot HTTP gateway. Client applications send OpenAI-compatible chat-completion requests to it; the gateway applies governance checks and forwards approved requests to a configured upstream provider. It also exposes governance APIs for MCP tool calls, chatbot controls, audit verification, inventory, and compliance.

The application depends on PostgreSQL for its control-plane data. Flyway applies the SQL migrations from `src/main/resources/db/migration` at startup. The chat proxy also uses in-memory policy and resilience components. The Docker image contains the application only; the database is a separate service.

## 2. Repository map

| Path | Purpose |
| --- | --- |
| `pom.xml` | Maven project definition, Java 21 target, dependencies, executable JAR and CycloneDX SBOM build. |
| `mvnw` / `mvnw.cmd`, `.mvn/` | Maven Wrapper for Linux/macOS and Windows. |
| `src/main/java/com/gamunu/governance/` | Spring Boot application and API implementation. |
| `src/main/resources/application.yml` | Default port, database, upstream, security, and management configuration. Environment variables can override configuration. |
| `src/main/resources/db/migration/` | Versioned Flyway schema and seed-data migrations. |
| `src/test/java/` | Application context, identity, and resilience tests. |
| `Dockerfile` | Two-stage Java 21 build and non-root runtime image; includes the SBOM. |
| `docker-compose.yml` | Local PostgreSQL service only; it does not start the gateway. |
| `deploy/kubernetes/gamunu-gateway.yaml` | Kubernetes Deployment, Service, and illustrative Secret resource. Review and adapt it before use. |
| `scripts/build-and-sign.sh` | Optional Docker image/SBOM/signing helper. Review key custody requirements before using it. |
| `AGENT.md` | Architecture and engineering overview. |
| `HELP.md` | Brief local authentication and reference notes. |
| `.github/workflows/ci-cd.yml` | GitHub Actions validation workflow. It runs `mvn clean verify`; its current runner config selects JDK 25 even though the Maven project targets Java 21. |

### Main application areas

- `proxy/`: OpenAI-compatible chat request handling, streaming, and governance event contracts.
- `identity/`: JWT authentication, verified identity claims, tenant checks, and the local guided-mode token endpoint.
- `resilience/`: policy cache, upstream resilience, chatbot control, and support bundle APIs.
- `audit/`: durable audit events and hash-chain verification.
- `mcp/`: MCP JSON-RPC proxy, tool guardrails, and human approval decisions.
- `inventory/`: AI asset registry and factsheet endpoints.
- `compliance/`: telemetry, drift/bias alerts, risk register, and compliance posture.
- `redaction/`: prompt and response content processing.
- `licensing/`: offline license validation and license-generation CLI.

## 3. Prerequisites

For local development:

- Git.
- Java 21 JDK.
- Docker Engine/Desktop with the Docker Compose plugin, for the local PostgreSQL container.
- Network access to download Maven dependencies on the first build.

For a server deployment:

- A supported Docker runtime and a host able to reach the configured PostgreSQL database and upstream provider.
- A production OIDC issuer and a way to inject runtime credentials securely.
- A TLS-terminating reverse proxy or ingress in front of the gateway. Do not expose the container's HTTP port directly to untrusted networks.

The image is built from `eclipse-temurin:21-jdk-alpine` and runs on `eclipse-temurin:21-jre-alpine`. The runtime process uses UID/GID `10001`, exposes port `8080`, and has a Docker health check against `/actuator/health`.

## 4. Run locally on Windows

Run the following commands in PowerShell from the repository root.

1. Check that the selected JDK is Java 21:

   ```powershell
   java -version
   ```

2. Start the development database:

   ```powershell
   docker compose up -d postgres
   docker compose ps
   ```

   Compose maps PostgreSQL to host port `5432` and persists its data in the `gamunu_pgdata` volume. The credentials configured in the Compose file are for local development only; do not reuse them on a server.

3. Start the gateway in isolated guided development mode:

   ```powershell
   .\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev
   ```

   The `dev` profile binds the application to `127.0.0.1` and enables local guided authentication so a developer can try the API without first configuring an OIDC issuer. The current `application.yml` property default is guided mode on, but startup permits guided mode only with the loopback-bound `dev` profile. Set `GAMUNU_SETUP_GUIDED_MODE=false` explicitly in shared/server/production deployments. Treat this profile as local-only.

4. Check application health:

   ```powershell
   Invoke-RestMethod http://localhost:8080/actuator/health
   ```

5. When finished, stop the database service:

   ```powershell
   docker compose down
   ```

   This preserves the named database volume. To remove local database data, deliberately remove the `gamunu_pgdata` volume using Docker's volume commands after confirming that the data is disposable.

### Run the tests and build locally

```powershell
.\mvnw.cmd clean verify
```

The package phase produces an executable JAR and CycloneDX SBOM under `target/`. To run the packaged application:

```powershell
java -jar target/gamunu-gateway-0.0.1-SNAPSHOT.jar
```

The JAR still requires a reachable database and the same runtime configuration as any other application launch.

## 5. Configuration reference

Configuration is defined in `src/main/resources/application.yml`, with typed `gamunu.*` properties in `GamunuProperties`. Spring environment-variable overrides use standard relaxed binding. Use a platform secret manager or protected runtime environment to supply credentials; do not put credential values in this document, source control, image layers, shell history, or tickets.

### Common non-secret settings

| Setting | Environment variable | Purpose |
| --- | --- | --- |
| HTTP port | `SERVER_PORT` | Listening port; default is `8080`. Keep the container port and service/ingress target port consistent if changed. |
| Deployment mode | `GAMUNU_DEPLOYMENT_MODE` | `GATEWAY` or `SIDECAR`; default is `GATEWAY`. |
| Guided setup | `GAMUNU_SETUP_GUIDED_MODE` | Local guided authentication switch. The current application property default is enabled, but code restricts it to the loopback-bound `dev` profile. Explicitly set it to `false` for shared/server/production deployments. |
| Upstream base URL | `GAMUNU_UPSTREAM_BASE_URL` | HTTP(S) base URL for the LLM provider. The proxy appends `/v1/chat/completions`. |
| Upstream fallback URL | `GAMUNU_UPSTREAM_FALLBACK_URL` | A property is declared, but the current routing implementation does not reference it. Do not rely on automatic fallback routing. |
| Database URL | `GAMUNU_DB_URL` or `SPRING_DATASOURCE_URL` | JDBC URL for PostgreSQL. Default development configuration points to a local database. |
| Database user | `GAMUNU_DB_USER` or `SPRING_DATASOURCE_USERNAME` | Database login name. |
| OIDC issuer | `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` | Required in normal/server mode. Must identify the production OIDC issuer used for JWT validation. |
| Graceful shutdown timeout | `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE` | Shutdown wait period; the application default is 30 seconds. |

The database password and any provider/API credentials, MCP bearer tokens, license material, and audit signing keys are credentials. Supply them only through your deployment platform's protected secret-injection mechanism. The application configuration currently supports the database password through `GAMUNU_DB_PASSWORD` or `SPRING_DATASOURCE_PASSWORD`, and the default upstream key through `GAMUNU_UPSTREAM_API_KEY`.

When a default upstream key is configured, the chat proxy uses it for upstream authorization. If no default key is configured, the current proxy implementation may use the incoming `Authorization` header. Decide which behavior is appropriate for your identity and provider design, and test it before production rollout.

### MCP server configuration

MCP server destinations are configured under `gamunu.mcp.servers.<name>.url`; an optional bearer token can be injected for a configured server. The request's `X-Gamunu-Mcp-Server` header selects a configured server name, not an arbitrary URL. Configure only trusted server endpoints and keep any server credential outside source control. The `mcp` connection/read timeout properties are configured in `application.yml`.

## 6. Build a Docker image

From the repository root:

```powershell
docker build -t gamunu/governance-gateway:1.0.0 .
```

The multi-stage Dockerfile downloads Maven inside the builder stage, packages the application, and creates the runtime image without a JDK or Maven. It also copies the generated SBOM to `/app/sbom/bom.json`. The runtime is non-root and has a container health check.

Check that the image was built:

```powershell
docker image inspect gamunu/governance-gateway:1.0.0
```

Tag and push the image to your approved container registry using your organization's registry authentication and release process. Pin the deployed image to an immutable version or digest rather than relying on a mutable tag.

The optional `scripts/build-and-sign.sh` builds an image, extracts its SBOM, and prints Cosign signing/attestation commands. It can create a signing keypair in the working directory. Use it only with an approved key-management process; do not commit generated signing keys or expose them in build logs.

## 7. Run the image on a server

### 7.1 Prepare dependencies and network

1. Provision PostgreSQL and create an application database/user with only the permissions the service requires. Configure backups, monitoring, and network access before starting the gateway.
2. Ensure the container can resolve and reach the database and configured upstream provider. A database URL using `localhost` from inside the container points to the container itself, not the server host or a separate database container.
3. Decide the production OIDC issuer and upstream base URL.
4. Use the platform secret manager to provide the database and provider credentials at runtime. Keep those values out of the image, repository, and deployment command history.
5. Ensure inbound traffic reaches the gateway only through a trusted TLS proxy or ingress. The application uses forwarded headers, so configure the proxy to overwrite untrusted `X-Forwarded-*` values.

### 7.2 Start the container

Create a protected environment file on the server outside the repository and image build context, readable only by the service operator. Populate it using your secret manager. It should include the non-secret production settings below and any required credentials through the protected mechanism:

```text
GAMUNU_SETUP_GUIDED_MODE=false
GAMUNU_DEPLOYMENT_MODE=GATEWAY
GAMUNU_UPSTREAM_BASE_URL=<provider-base-url>
SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI=<oidc-issuer-uri>
SPRING_DATASOURCE_URL=<postgres-jdbc-url>
SPRING_DATASOURCE_USERNAME=<application-database-user>
```

Do not put real credential values in this guide or check this environment file into source control. Start the image with a loopback-only host binding when a local reverse proxy is on the same host:

```sh
docker run -d \
  --name gamunu-gateway \
  --restart unless-stopped \
  -p 127.0.0.1:8080:8080 \
  --env-file /etc/gamunu/gateway.env \
  gamunu/governance-gateway:1.0.0
```

If the reverse proxy is on a different host, bind only to a private interface and restrict access with firewall/security-group rules. Do not publish port `8080` publicly.

### 7.3 Verify operation

```sh
docker ps
docker logs --tail 100 gamunu-gateway
curl --fail http://127.0.0.1:8080/actuator/health
```

The health endpoint should report a healthy application and database. Confirm the container health status with `docker ps`, test authentication using your OIDC-issued access token, and make a controlled request through the upstream provider before directing production traffic.

The management configuration exposes health, info, and Prometheus endpoint names. Confirm which endpoints are available in the built runtime before adding them to monitoring, and restrict operational endpoints at the network layer. Do not make application management endpoints public.

### 7.4 Updates and rollback

1. Build, scan, and publish a new immutable image version.
2. Back up the database before release and review the Flyway migration scripts included in the release.
3. Deploy the new image using the same protected runtime configuration.
4. Wait for health checks and perform a representative authenticated request.
5. If rollback is needed, redeploy the prior image only after confirming its compatibility with any database migrations already applied. Flyway migrations are applied automatically at application startup; do not manually delete migration history or edit an applied migration.

## 8. Kubernetes reference deployment

`deploy/kubernetes/gamunu-gateway.yaml` is a reference example, not a production-ready manifest. It contains an illustrative Kubernetes `Secret` resource with placeholder entries; do not apply it unchanged. Replace that approach with your cluster's approved secret manager/secret synchronization process and use a registry image you control.

Before deploying the manifest, verify:

- Guided mode is explicitly `false` and the OIDC issuer is configured.
- The database is external or separately deployed, backed up, and reachable from the pod.
- The service account, namespace, network policies, ingress/TLS, resource requests/limits, and secret access match your cluster standards.
- The container can write to `/tmp` while the root filesystem remains read-only. The sample mounts an `emptyDir` there and runs as UID/GID `10001`.
- Liveness/readiness probes match the health endpoints and your startup expectations.
- The image is pinned to the intended immutable release.

**Configuration mismatch to correct before relying on the sample:** the manifest currently sets `GAMUNU_UPSTREAM_DEFAULT_API_KEY`, but the application property `gamunu.upstream.default-api-key` binds from `GAMUNU_UPSTREAM_API_KEY`. Update the deployment's environment-variable name or provide the value using the actual application binding through your secret manager. The database variables in the sample use standard Spring datasource environment names and bind to the configured datasource.

After review, apply the adjusted manifest with your normal Kubernetes deployment process, then inspect rollout and pod health:

```sh
kubectl apply -f deploy/kubernetes/gamunu-gateway.yaml
kubectl rollout status deployment/gamunu-governance-gateway
kubectl get pods,services
```

The sample Service is cluster-internal; configure an approved ingress or gateway for external access rather than exposing the pod directly.

## 9. HTTP endpoints

Most application endpoints require a valid authenticated JWT unless otherwise noted below. The developer token endpoint is available only in the isolated `dev` profile with guided mode and loopback binding. Health and API documentation routes are public if present in the deployed application. Set `GAMUNU_SETUP_GUIDED_MODE=false` for shared or production deployments.

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/v1/chat/completions` | OpenAI-compatible chat completion proxy; supports standard and streaming responses. Requires a JWT `gamunu_tenant` claim; optional `X-Gamunu-Tenant` must match it. Responses include `X-Gamunu-Trace-Id`. |
| `POST` | `/v1/mcp/proxy` | Governed MCP JSON-RPC proxy. Selects a configured server with `X-Gamunu-Mcp-Server`; optional `X-Gamunu-Session-Id` groups session activity. |
| `POST` | `/api/v1/mcp/approvals/{approvalId}/decision` | Approve or reject a pending MCP action, subject to caller identity and tenant checks. |
| `POST` | `/api/v1/control/chatbots/state` | Change a tenant policy's chatbot state or reroute model. |
| `GET` | `/api/v1/audit/verify/{tenantId}` | Verify a tenant's persisted audit hash chain. |
| `GET` | `/api/v1/ops/support-bundle` | Download a sanitized diagnostics ZIP. Review the bundle before sharing. |
| `GET` | `/api/v1/inventory/assets` | List the authenticated tenant's registered AI assets. |
| `GET` | `/api/v1/inventory/factsheets/{modelIdentifier}` | Retrieve a generated model factsheet. |
| `POST` | `/api/v1/inventory/assets/{modelIdentifier}/lifecycle` | Update model lifecycle metadata; requires governance reviewer authority. |
| `GET` | `/api/v1/compliance/posture` | Retrieve the tenant's compliance posture. |
| `GET` | `/api/v1/compliance/risk-register` | Retrieve the tenant's dynamic risk register. |
| `GET` | `/api/v1/compliance/alerts` | List recent tenant drift/bias alerts. |
| `POST` | `/api/v1/compliance/alerts/{alertId}/acknowledge` | Acknowledge a tenant alert. |
| `POST` | `/api/v1/compliance/telemetry/evaluate` | Submit a telemetry sample for evaluation. |
| `GET` | `/actuator/health` | Application health; permitted without authentication. Liveness/readiness probe support is enabled in configuration. |
| `POST` | `/api/v1/dev/token` | Local evaluation token endpoint; only registered in the `dev` profile with guided mode enabled. Never expose it in a shared or production deployment. |

## 10. Database migrations

Flyway is enabled at startup and uses `classpath:db/migration`. The current migrations cover:

1. Initial tenants and governance policies, including initial seed records.
2. Identity, tenant hierarchy, and policy additions.
3. Audit-chain storage and license revocation data.
4. MCP tool policies and human-approval records.
5. AI asset inventory and factsheets.
6. Compliance telemetry baselines and drift/bias alerts.

The database is persistent state. Back it up and test restore procedures independently of the gateway image. Do not use container replacement as a database backup strategy.

## 11. Troubleshooting

| Symptom | Checks |
| --- | --- |
| Application cannot connect to PostgreSQL | Verify the database is healthy, its host/port are reachable from the gateway's network namespace, and the JDBC URL/user settings are injected correctly. Avoid `localhost` for a separate database container. |
| Startup reports missing OIDC issuer | Set `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` for server mode. Do not enable guided mode as a production workaround. |
| Startup reports invalid upstream URL | Set `GAMUNU_UPSTREAM_BASE_URL` to an absolute HTTP(S) provider base URL. |
| Provider returns unauthorized | Confirm the provider auth mode and protected credential injection. If no configured default key is present, the proxy may use the caller's `Authorization` header. |
| Chat request gets an authorization error | Check JWT issuer, token validity, tenant claims, and authorization headers. Do not paste access tokens into logs, tickets, or diagnostic requests. |
| MCP request cannot reach the server | Confirm the `X-Gamunu-Mcp-Server` name matches an entry in `gamunu.mcp.servers`, and that the configured URL is reachable from the container. |
| Image fails its health check | Inspect `docker logs`, database connectivity, startup configuration, and `GET /actuator/health`. Allow for the Docker health-check start period during initial startup. |
| Streaming response appears buffered | Check the TLS proxy/ingress streaming configuration. The gateway emits SSE and sets `X-Accel-Buffering: no`; intermediaries must not buffer that response. |
| Pod cannot start with read-only root filesystem | Ensure the pod has a writable `/tmp` mount and retains the configured non-root UID/GID. |

## 12. Operational and security checklist

- Disable guided mode and configure a production OIDC issuer before any shared/server deployment.
- Use TLS for client-to-gateway traffic and secure transport to the database/provider where available.
- Inject credentials from an approved secret manager; do not bake credentials into Docker build arguments or image layers.
- Keep PostgreSQL private, backed up, monitored, and accessible only to required workloads.
- Restrict management and operational endpoints, especially support bundle and metrics access.
- Use a trusted reverse proxy; because forwarded-header processing is enabled, prevent clients from supplying trusted proxy headers directly.
- Review support bundles before sharing and avoid logging credentials or raw prompts.
- Pin and scan images, retain the SBOM with release artifacts, and use an approved signing-key custody process.
- Monitor health, database availability, upstream failures, resource consumption, and migration status.
