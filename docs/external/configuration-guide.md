# Configure a gamunu.governance deployment

This document explains the settings that connect the gateway to the rest of
your environment. Configuration is supplied when the container starts; do not
put secrets into the image or source code.

## 1. External services and local security settings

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
| `gamunu_tenant` | Trusted JWT claim selecting the caller's tenant. Its value must match a row's database `tenant_id`; `tenant_id` is the database column, not the JWT claim name. |
| `email` or `preferred_username` | Corporate email-domain and owner checks. |
| `department` | Department access check. |
| `clearance` | One of `PUBLIC`, `INTERNAL`, `CONFIDENTIAL`, `RESTRICTED`. |
| `client_surface` | Caller surface: `BROWSER`, `DESKTOP`, `MOBILE`, `AGENT_MCP`, or `UNKNOWN`. The MCP proxy sets `AGENT_MCP`; `AGENT` is not the enum value. |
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
GAMUNU_UPSTREAM_API_KEY=<primary-provider-secret>
GAMUNU_UPSTREAM_FALLBACK_URL=https://backup-provider.example.com
GAMUNU_UPSTREAM_FALLBACK_API_KEY=<fallback-provider-secret>
```

The gateway appends `/v1/chat/completions` to each base URL. If a fallback URL
is set, the gateway retries the same request there after a primary-provider
network failure, HTTP 429, or HTTP 5xx response. It does not fail over on other
4xx responses. The configured fallback must support the same request and
response format. The fallback URL requires a non-empty fallback key distinct
from the primary key; startup fails if it is missing or reuses the primary
credential.

The key is a secret. Supply it through Docker secrets, Kubernetes secrets, or
your hosting provider's secret manager. Do not put it in a Dockerfile, image
build argument, Git repository, Postman collection, or public support log.

The gateway requires `GAMUNU_UPSTREAM_API_KEY` at startup. It uses that key
only for the primary provider and never forwards the caller's OIDC access
token to an AI provider. A configured fallback uses only its own
`GAMUNU_UPSTREAM_FALLBACK_API_KEY`.

Failover can cause duplicate provider billing if the primary completed work
but its response was lost. This retry is for chat completions only; MCP tool
calls are never automatically retried.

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
Migration V10 adds an `input_schema` JSONB column. Every allowed tool needs an
approved schema; missing schemas are denied. For example, an administrator can
define a strict customer lookup schema with:

```sql
UPDATE mcp_tool_policies
SET input_schema = '{
  "type": "object",
  "properties": {"customer_id": {"type": "string", "minLength": 1}},
  "required": ["customer_id"],
  "additionalProperties": false
}'::jsonb
WHERE tenant_id = 'customer-a'
  AND mcp_server_name = 'crm-mcp'
  AND tool_name = 'get_customer_profile';
```

The validator supports a bounded JSON Schema subset: types, required
properties, properties, additional-property rules, enums, string patterns and
lengths, numeric bounds, and array/object size bounds. Unsupported schema
keywords are rejected; validate the schema before enabling the tool.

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
| `GAMUNU_UPSTREAM_API_KEY` | Yes | Primary provider API credential; required for gateway startup. |
| `GAMUNU_UPSTREAM_FALLBACK_URL` | No | Alternate chat provider URL used for network errors, HTTP 429, and HTTP 5xx responses. |
| `GAMUNU_UPSTREAM_FALLBACK_API_KEY` | Required when a fallback URL is set | Separate alternate provider credential; must not equal the primary key. |
| `GAMUNU_LICENSE_TOKEN` | No | Signed license token; feature entitlements gate MCP, inventory, compliance, and support-bundle APIs. Seat, tenant, and licensed RPM limits are not enforced. |
| `GAMUNU_LICENSE_PUBLIC_KEY_V1_B64` | No | Base64 public verification key matching the token's signing key ID. |
| `GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64` | Required outside the `dev` profile | Base64 Ed25519 private key used to sign audit checkpoints. Keep it in a secret manager and do not share it. |
| `GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64` | Required unless the active key is supplied in the verification key ring | Base64 DER Ed25519 public key matching the audit signing private key. |
| `GAMUNU_AUDIT_SIGNING_KEY_ID` | No | Identifier recorded on new signed checkpoints; defaults to `v1`. |
| `GAMUNU_AUDIT_VERIFICATION_KEYS` | No | Comma-separated historical verification keys in `keyId=base64DER` format for key rotation. |
| `GAMUNU_AUDIT_CHECKPOINT_DIRECTORY` | Required outside the `dev` profile | Directory on persistent storage managed independently from PostgreSQL; signed checkpoint files are created without overwriting existing ones. This is the supported name; `GAMUNU_AUDIT_ANCHOR_PATH` is not read. |
| `GAMUNU_AUDIT_ENQUEUE_TIMEOUT_MS` | No | Maximum time to wait for queue capacity before rejecting an audit append; default `2000`. |
| `GAMUNU_AUDIT_APPEND_TIMEOUT_MS` | No | Maximum time to wait for the database writer to confirm a durable append; default `10000`. |
| `GAMUNU_AUDIT_SHUTDOWN_TIMEOUT_MS` | No | Maximum time the audit worker drains queued records during shutdown; default `30000`. |

Only the isolated `dev` profile permits an ephemeral signing key and a
temporary checkpoint directory. Outside that profile, startup requires
persistent checkpoint storage and a stable private key plus its matching
trusted public key. Configure key rotation by retaining old public keys in
`GAMUNU_AUDIT_VERIFICATION_KEYS`, for example
`old-key=BASE64_DER,new-key=BASE64_DER`; keep the current signing key ID in
`GAMUNU_AUDIT_SIGNING_KEY_ID`.

The license feature names currently used by those API gates are
`MCP_AGENT_CONTROL` (also accepts legacy `MCP_GOVERNANCE`),
`SHADOW_AI_INVENTORY`, `DRIFT_AND_BIAS_MONITOR`,
`REGULATORY_COMPLIANCE_MAPPER`, and `AIRGAPPED_SUPPORT_BUNDLE`. The local
evaluation mode enables these features for development. Commercial feature
availability follows the signed token and its 14-day grace behavior. Seat,
tenant-count, deployment-mode, and licensed RPM claims are reported or parsed
but are not enforced by runtime limits.

Audit appends now wait for a database commit. If the bounded queue cannot accept
an event, the database append fails after retries, or the append acknowledgement
times out, the request receives `503 Service Unavailable` where the response
has not already started. The chat proxy writes a durable authorization event
before contacting the model provider. A streamed response can already have
started when a later completion record fails; in that case the stream is
interrupted and the gateway emits a governance warning when possible. This
mode intentionally prefers rejecting work over silently losing audit records.
Chat and approved MCP actions write an authorization record before contacting
the upstream service. The gateway tracks in-flight action leases; after a
gateway process disappears, a surviving node records an `AUDIT_GAP` event when
an action has no durable completion record. An `EXECUTION_UNKNOWN` MCP approval
must be checked with the MCP server and must not be automatically retried.
For non-development deployments, the checkpoint directory must be mounted from
a persistent store with access controls independent of the PostgreSQL
administrators. A local container filesystem is not an independent anchor.
The Kubernetes example expects a shared `ReadWriteMany` volume; confirm that
your cluster's storage class provides the required durability and isolation.
Records written before migration V8 remain verifiable against the database
chain, but do not have an external checkpoint anchor. Migration V10 adds
per-tool JSON Schemas; an allowed MCP tool without an approved schema is denied
until its policy row is configured.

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

