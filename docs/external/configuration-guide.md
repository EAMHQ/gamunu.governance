# Configure a gamunu.governance deployment

This document explains the settings that connect the gateway to the rest of
your environment. Configuration is supplied when the container starts; do not
put secrets into the image or source code.

## 1. The five connections

| Connection | Why the gateway needs it | Main setting |
|---|---|---|
| PostgreSQL | Saves tenant, policy, inventory, approval, alert, and audit data. | `GAMUNU_DB_URL`, `GAMUNU_DB_USER`, `GAMUNU_DB_PASSWORD` |
| Identity provider | Checks the signature and issuer of caller JWT access tokens. | `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` |
| AI provider | Receives chat requests that pass governance checks. | `GAMUNU_UPSTREAM_BASE_URL`, `GAMUNU_UPSTREAM_API_KEY` |
| MCP servers (optional) | Receives tool discovery and permitted tool calls. | `gamunu.mcp.servers.<name>.*` |
| License validation (optional) | Checks a signed license token and records its status. | `GAMUNU_LICENSE_TOKEN`, `GAMUNU_LICENSE_PUBLIC_KEY_V1_B64` |
| Audit checkpoint signing | Signs and verifies periodic checkpoints in the tenant audit chain. | `GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64`, `GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64` |

The Docker image does not create accounts at these services. The customer
operator provides the URLs, credentials, DNS, firewall access, and identity
configuration.

## 2. Database

The application uses PostgreSQL. Flyway applies versioned schema migrations
automatically at application startup.

For Docker Compose, use the database service name as the host, for example:

```text
jdbc:postgresql://postgres:5432/gamunu
```

`postgres` is the Compose service name. Do not use `localhost` from inside the
gateway container to reach a separate database container.

Settings:

| Setting | Example / meaning |
|---|---|
| `GAMUNU_DB_URL` | `jdbc:postgresql://postgres:5432/gamunu` |
| `GAMUNU_DB_USER` | Database user with the permissions required to run migrations and application queries. |
| `GAMUNU_DB_PASSWORD` | Password supplied by a protected secret manager. |

Spring's `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and
`SPRING_DATASOURCE_PASSWORD` can also be used. Do not use the development
database password from this repository on a customer server.

## 3. Identity provider and caller access

In a shared or production deployment:

1. Set `GAMUNU_SETUP_GUIDED_MODE=false`.
2. Set `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` to the exact
   issuer URL used by your OIDC provider.
3. Configure that provider to issue access tokens with trusted claims needed
   by the application.
4. Test with tokens issued by that provider. Do not make production tokens by
   editing JWT text or using the local development token route.

Claims used by the application include:

| Claim | What it is used for |
|---|---|
| `sub` | Identifies the caller. |
| `gamunu_tenant` | Selects the caller's tenant context. |
| `email` or `preferred_username` | Corporate email-domain and owner checks. |
| `department` | Department access check. |
| `clearance` | One of `PUBLIC`, `INTERNAL`, `CONFIDENTIAL`, `RESTRICTED`. |
| `client_surface` | Caller surface, such as `BROWSER` or `AGENT_MCP`. |
| `msp_org_id` | Optional MSP organization relationship. |
| `roles` or `role` | Reviewer/admin or trusted telemetry-ingestor authorization. |

Governance-review APIs and telemetry-ingestion APIs require the corresponding
trusted role. A valid token is not automatically an administrator token. See
the [API reference](./api-endpoints-and-flows.md) for role names and routes.

### Local development exception

The isolated `dev` profile binds to loopback and can mint a local one-hour
token through `POST /api/v1/dev/token`. It is only for local testing. The
token-signing key changes at each application restart, and the route does not
add reviewer or telemetry-ingestor roles. Do not deploy that profile on a
shared network.

## 4. AI provider

Set:

```text
GAMUNU_UPSTREAM_BASE_URL=https://api.openai.com
GAMUNU_UPSTREAM_API_KEY=<provider-secret>
```

The gateway appends `/v1/chat/completions` to the base URL. For another
provider, confirm that it supports the request/response format expected by
your clients.

The key is a secret. Supply it through Docker secrets, Kubernetes secrets, or
your hosting provider's secret manager. Do not put it in a Dockerfile, image
build argument, Git repository, Postman collection, or public support log.

**Authorization detail:** if `GAMUNU_UPSTREAM_API_KEY` is blank, the current
chat proxy may forward the incoming `Authorization` header to the provider.
Set the provider key and test the behavior intentionally; do not assume the
gateway will convert an OIDC token into an AI-provider credential.

`GAMUNU_UPSTREAM_FALLBACK_URL` is accepted as configuration but automatic
provider fallback is not implemented in the current request path.

## 5. MCP servers (optional)

MCP server names and destinations are configured in the gateway. A caller
selects one of those names using `X-Gamunu-Mcp-Server`; the caller does not
send a destination URL.

Example Spring configuration:

```yaml
gamunu:
  mcp:
    servers:
      crm-mcp:
        url: https://mcp.example.com/rpc
        bearer-token: ${CRM_MCP_BEARER_TOKEN}
```

Keep `CRM_MCP_BEARER_TOKEN` in the deployment's secret manager. Remote MCP
URLs must use HTTPS. HTTP is allowed only for loopback development endpoints.
Configure only trusted MCP servers; the gateway's checks do not replace the
server's own authorization.

Tool access also depends on tenant MCP policy and caller clearance. The seed
rules in a new local database are examples, not a complete customer policy.
There is no customer-facing API in this repository for creating all MCP
policies; coordinate policy provisioning with the operator responsible for
the database and release. The `mcp_tool_policies.allow_autonomous_agents`
setting controls agent-surface access per tool; it defaults to `true` for
compatibility, so set it to `false` where autonomous execution is not allowed.

## 6. Main environment variables

| Variable | Required? | Purpose |
|---|---:|---|
| `SERVER_PORT` | No | HTTP port; default `8080`. |
| `GAMUNU_DEPLOYMENT_MODE` | No | `GATEWAY` by default. `SIDECAR` is not a separate implemented runtime. |
| `GAMUNU_SETUP_GUIDED_MODE` | Yes for shared/prod | Set to `false` outside isolated local development. |
| `GAMUNU_DB_URL` | Yes | PostgreSQL JDBC URL. |
| `GAMUNU_DB_USER` | Yes | Database username. |
| `GAMUNU_DB_PASSWORD` | Yes | Database password. |
| `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` | Yes for shared/prod | OIDC issuer used for JWT validation. |
| `GAMUNU_UPSTREAM_BASE_URL` | Yes for chat | AI provider base URL. |
| `GAMUNU_UPSTREAM_API_KEY` | Usually yes for chat | Provider API credential. |
| `GAMUNU_UPSTREAM_FALLBACK_URL` | No | Declared but not used for automatic fallback. |
| `GAMUNU_LICENSE_TOKEN` | No | Signed license token; current commercial enforcement limitations apply. |
| `GAMUNU_LICENSE_PUBLIC_KEY_V1_B64` | No | Base64 public verification key matching the token's signing key ID. |
| `GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64` | Recommended for production audit checkpoints | Base64 Ed25519 private key used to sign audit checkpoints. Keep it in a secret manager and do not share it. |
| `GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64` | Required to verify signed checkpoints | Base64 DER Ed25519 public key matching the audit signing private key. |

If no audit signing key is supplied, the process generates an ephemeral key
pair. That can verify checkpoints only while that process retains the key; it
is not suitable for durable production verification. If a private key is
configured without its matching public key, checkpoint verification reports
failure until the public key is configured.

## 7. Network and operations

- The gateway listens on port `8080` by default.
- `/actuator/health` is the health check. Restrict other management APIs and
  network access according to your security policy.
- Put a TLS reverse proxy or ingress in front of the gateway for network
  clients. Do not expose plain HTTP directly to the public internet.
- The database should be reachable only from the gateway and approved
  administrative systems.
- Back up PostgreSQL and test restoration.
- Use a private, approved secret manager for database, provider, MCP, and
  license values.

For Docker Hub startup steps, see the
[Docker installation guide](./docker-hub-installation.md). For what each
feature does and which API uses each connection, see the
[feature-to-API guide](./feature-api-guide.md).

