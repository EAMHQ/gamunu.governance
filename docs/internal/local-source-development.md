# Local source development guide

EAM engineering guide for contributors who have cloned the source code and
want to build, test, or run it on a development computer. Customer operators
should use the separate
[Docker Hub installation guide](../external/docker-hub-installation.md).

## 1. What runs locally

The service is a Java 21 / Spring Boot application. It needs PostgreSQL for
its tenant, policy, inventory, audit, and compliance data. The local Compose
file starts PostgreSQL only; Maven starts the gateway.

The gateway requires a primary AI-provider key at startup. A successful live
chat request also needs a reachable provider URL and a valid key. MCP
forwarding needs a separately configured and reachable MCP server.

## 2. Tools to install

- Git, to clone the repository.
- A Java 21 JDK.
- Docker Desktop or Docker Engine with Docker Compose.
- Network access to download Maven dependencies the first time.
- Postman if you want to send requests by using a graphical interface.

Check Java in PowerShell:

```powershell
java -version
```

The output should report Java 21.

## 3. Start PostgreSQL

Open PowerShell in the cloned repository folder:

```powershell
docker compose up -d postgres
docker compose ps
```

The local database listens on host port `5432` and persists data in the
`gamunu_pgdata` Docker volume. The username and password in the Compose file
are development-only; never reuse them on a server.

## 4. Run the gateway

In PowerShell, enter the provider key in the process environment before
starting Maven:

```powershell
$providerKey = Read-Host "Provider API key" -AsSecureString
$env:GAMUNU_UPSTREAM_API_KEY = (New-Object System.Net.NetworkCredential("", $providerKey)).Password
$env:GAMUNU_UPSTREAM_BASE_URL = "https://api.openai.com"
$env:GAMUNU_UPSTREAM_FALLBACK_URL = ""
$env:GAMUNU_UPSTREAM_FALLBACK_API_KEY = ""
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev
```

The first run downloads build dependencies. The `dev` profile binds the
service to `127.0.0.1` and enables local guided authentication. Flyway applies
database migrations when the application starts.

If starting from IntelliJ IDEA instead, open **Run > Edit Configurations**,
select the Spring Boot application, and add
`GAMUNU_UPSTREAM_API_KEY=<your-provider-key>` under **Environment variables**.
Set the active profile to `dev` as well. Keep the run configuration local and
do not commit it. The startup error `Set GAMUNU_UPSTREAM_API_KEY` means the
variable was not passed to the Java process; setting only the `dev` profile
does not provide a provider key.

Open a second PowerShell window and check:

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
```

A healthy service normally returns HTTP 200 and JSON with `"status": "UP"`.
The development token endpoint is `POST /api/v1/dev/token`; the detailed
[Postman guide](./local-development-postman-guide.md) shows how to
mint a token and exercise the APIs.

## 5. Fallback provider settings

The fallback is optional. Configure it before starting Maven or in the
IntelliJ run configuration. If you set a fallback URL, also set a distinct
fallback key:

```powershell
$env:GAMUNU_UPSTREAM_FALLBACK_URL = "https://backup-provider.example.com"
$env:GAMUNU_UPSTREAM_FALLBACK_API_KEY = "<different-fallback-provider-key>"
```

Replace the placeholder with a valid development credential distinct from
the primary key. Do not commit keys, put them in a Docker image, or paste them
into a Postman collection. The gateway never sends the caller's
OIDC/development token to the AI provider.

The gateway appends `/v1/chat/completions` to the configured provider base URL.
When configured, the fallback is tried after a network failure, HTTP 429, or
HTTP 5xx from the primary provider. It must use its own key, different from
the primary key.

## 6. Run tests and create a build

With PostgreSQL running, run:

```powershell
.\mvnw.cmd test
```

For package verification and the CycloneDX SBOM:

```powershell
.\mvnw.cmd clean verify
```

The executable JAR and BOM files are generated under `target\`. The Dockerfile
skips tests during image construction, so run the test command separately.

## 7. Useful code locations

| Location | What to look for |
|---|---|
| `src/main/java/com/gamunu/governance/identity/` | JWT, caller claims, guided local token. |
| `src/main/java/com/gamunu/governance/proxy/` | Chat endpoint, provider forwarding, governance interfaces. |
| `src/main/java/com/gamunu/governance/resilience/` | Policy cache, rate/circuit controls, chatbot state. |
| `src/main/java/com/gamunu/governance/mcp/` | MCP proxy, tool rules, review decisions. |
| `src/main/java/com/gamunu/governance/inventory/` | Model inventory and lifecycle. |
| `src/main/java/com/gamunu/governance/compliance/` | Alerts, telemetry, risk and posture APIs. |
| `src/main/resources/application.yml` | Default server, database, Actuator and provider settings. |
| `src/main/resources/application-dev.yml` | Loopback-only local development settings. |
| `src/main/resources/db/migration/` | Flyway database schema and seed rows. |
| `src/test/java/` | Unit, security, and application-context tests. |

## 8. Common problems

| Problem | Check |
|---|---|
| Gateway cannot connect to PostgreSQL | Start the Compose database and check host port `5432`; read the gateway console. |
| Port `8080` is already in use | Stop the other local service or choose a different `SERVER_PORT`. |
| Startup says guided mode needs the `dev` profile | Start with `-Dspring-boot.run.profiles=dev`; never turn guided mode on for shared deployment. |
| Token returns 401 after restarting | Mint a new local token; the HMAC signing key changes at each gateway startup. |
| Admin API returns 403 | The dev token does not contain reviewer or telemetry-ingestor roles. This is expected. |
| Chat returns 502 | Check provider URL, provider key, network access, and provider logs. |
| MCP returns 502 | A selected MCP server may be missing or unreachable. Configure a safe test server before testing forwarding. |
| A list returns `[]` | This can be correct when the current tenant has no rows. Check token tenant and seeded records. |

## 9. Stop local services

Stop the gateway with `Ctrl+C` in its PowerShell window, then stop PostgreSQL:

```powershell
docker compose down
```

This keeps the persistent database volume. Do not remove the volume unless
you have confirmed its data is disposable.

## 10. Next guides

- [Docker Hub installation](../external/docker-hub-installation.md)
- [Deployment configuration](../external/configuration-guide.md)
- [Features and API calls](../external/feature-api-guide.md)
- [Complete API reference](../external/api-endpoints-and-flows.md)
- [License setup and current limitations](../external/license-setup.md)
