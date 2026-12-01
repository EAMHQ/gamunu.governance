# Install gamunu.governance from Docker Hub

This beginner-friendly guide shows how an organization's developer can run
the published gamunu.governance container with Docker Compose. It assumes
Enterprise Agent Management has supplied the correct Docker Hub image name
and release version.

> **Before using this guide:** get the exact image digest, version, and
> signature-verification identity from Enterprise Agent Management. Use the
> digest for deployment; do not guess the registry path or rely on `latest`.

## 1. What you need

- Docker Engine or Docker Desktop with the Compose plugin.
- A machine that can reach Docker Hub, PostgreSQL, the configured OIDC
  identity provider, and the configured AI provider.
- A production OIDC issuer and an access token issued by that identity
  provider.
- A PostgreSQL database. The example below creates one beside the gateway.
- An AI provider URL and API key for successful chat requests.
- A TLS reverse proxy/ingress before accepting requests from other machines.

The container includes the Java gateway. It does not include PostgreSQL, an AI
provider, or an identity provider.

## 2. Make a deployment folder

On the server or test machine, create a folder for this installation, for
example:

```text
gamunu-install/
  compose.yaml
  .env
```

Keep `.env` private. It contains passwords and provider credentials. Do not
put it in Git, send it in email, or bake it into a Docker image. In a real
company environment, use the company's secret manager to supply these values.

## 3. Generate an audit signing key

The gateway requires a stable Ed25519 key pair and persistent checkpoint
storage outside the development profile. Install OpenSSL, then run these
commands in the deployment folder. They create DER key files and Base64 files
that match the gateway's expected PKCS#8 private-key and X.509 public-key
formats:

```powershell
openssl genpkey -algorithm ED25519 -out audit-private.pem
openssl pkey -in audit-private.pem -pubout -out audit-public.pem
openssl pkcs8 -topk8 -nocrypt -in audit-private.pem -outform DER -out audit-private.der
openssl pkey -pubin -in audit-public.pem -outform DER -out audit-public.der
openssl base64 -A -in audit-private.der -out audit-private.b64
openssl base64 -A -in audit-public.der -out audit-public.b64
```

Keep `audit-private.pem`, `audit-private.der`, and `audit-private.b64` secret
and backed up under your organization's key-custody process. Do not commit or
send them to Enterprise Agent Management. The public key is not secret, but
protect it against accidental replacement. Set the private/public Base64
values in `.env` without printing the private key in shared logs or tickets.

## 4. Add your private settings

Create `.env` in the deployment folder and fill in real values using your
organization's approved secrets process:

```dotenv
POSTGRES_DB=gamunu
POSTGRES_USER=gamunu_app
POSTGRES_PASSWORD=REPLACE_WITH_A_LONG_RANDOM_DATABASE_PASSWORD

OIDC_ISSUER=https://identity.example.com/your-tenant/v2.0
UPSTREAM_BASE_URL=https://api.openai.com
UPSTREAM_API_KEY=REPLACE_WITH_YOUR_PROVIDER_KEY
UPSTREAM_FALLBACK_URL=
UPSTREAM_FALLBACK_API_KEY=

GAMUNU_IMAGE=docker.io/gamunu/governance-gateway@sha256:REPLACE_WITH_RELEASE_DIGEST

# Audit signing values from the .b64 files generated in section 3.
GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64=REPLACE_WITH_PRIVATE_KEY_BASE64
GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64=REPLACE_WITH_PUBLIC_KEY_BASE64
GAMUNU_AUDIT_SIGNING_KEY_ID=customer-2026-01
GAMUNU_AUDIT_CHECKPOINT_DIRECTORY=/var/lib/gamunu/audit-checkpoints

# Leave empty unless Enterprise Agent Management issued a supported token
# and matching public key for this release.
GAMUNU_LICENSE_TOKEN=
GAMUNU_LICENSE_PUBLIC_KEY_V1_B64=
```

The values above are examples, not real credentials. Replace every
`REPLACE_...` and example URL before starting. `UPSTREAM_API_KEY` is
mandatory. If you set a fallback URL, set a distinct fallback key as well;
startup refuses a missing or reused fallback credential. The OIDC issuer must
match the issuer that created the access tokens your applications will send.

For private Docker Hub repositories, sign in before pulling:

```powershell
docker login
```

Docker prompts you for registry authentication. Do not put a Docker Hub
password in the command line.

## 5. Add the Compose file

Create `compose.yaml`:

```yaml
services:
  postgres:
    image: postgres:16-alpine
    restart: unless-stopped
    environment:
      POSTGRES_DB: ${POSTGRES_DB:?Set POSTGRES_DB in .env}
      POSTGRES_USER: ${POSTGRES_USER:?Set POSTGRES_USER in .env}
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?Set POSTGRES_PASSWORD in .env}
    volumes:
      - gamunu_data:/var/lib/postgresql/data
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U $${POSTGRES_USER} -d $${POSTGRES_DB}"]
      interval: 5s
      timeout: 3s
      retries: 10

  gateway:
    image: ${GAMUNU_IMAGE:?Set GAMUNU_IMAGE in .env}
    restart: unless-stopped
    depends_on:
      postgres:
        condition: service_healthy
    ports:
      # Safe for a same-machine test or a same-machine TLS reverse proxy.
      # Do not publish this port directly to the public internet.
      - "127.0.0.1:8080:8080"
    environment:
      GAMUNU_DEPLOYMENT_MODE: GATEWAY
      GAMUNU_SETUP_GUIDED_MODE: "false"

      GAMUNU_DB_URL: jdbc:postgresql://postgres:5432/${POSTGRES_DB}
      GAMUNU_DB_USER: ${POSTGRES_USER}
      GAMUNU_DB_PASSWORD: ${POSTGRES_PASSWORD}

      SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI: ${OIDC_ISSUER}
      GAMUNU_UPSTREAM_BASE_URL: ${UPSTREAM_BASE_URL}
      GAMUNU_UPSTREAM_API_KEY: ${UPSTREAM_API_KEY:?Set UPSTREAM_API_KEY in .env}
      GAMUNU_UPSTREAM_FALLBACK_URL: ${UPSTREAM_FALLBACK_URL:-}
      GAMUNU_UPSTREAM_FALLBACK_API_KEY: ${UPSTREAM_FALLBACK_API_KEY:-}

      GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64: ${GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64:?Set audit private key in .env}
      GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64: ${GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64:?Set audit public key in .env}
      GAMUNU_AUDIT_SIGNING_KEY_ID: ${GAMUNU_AUDIT_SIGNING_KEY_ID:?Set audit signing key ID in .env}
      GAMUNU_AUDIT_CHECKPOINT_DIRECTORY: ${GAMUNU_AUDIT_CHECKPOINT_DIRECTORY:?Set checkpoint directory in .env}

      # Optional: configure only with a real token and matching public key.
      GAMUNU_LICENSE_TOKEN: ${GAMUNU_LICENSE_TOKEN:-}
      GAMUNU_LICENSE_PUBLIC_KEY_V1_B64: ${GAMUNU_LICENSE_PUBLIC_KEY_V1_B64:-}

    volumes:
      - gamunu_audit_anchors:${GAMUNU_AUDIT_CHECKPOINT_DIRECTORY}

volumes:
  gamunu_data:
  gamunu_audit_anchors:
```

The image name shown is a pattern. If the published repository has a different
name, change the `image:` line to the exact image reference supplied with the
release.

### Why is the database address `postgres`?

Compose gives each service a private network name. The gateway connects to
the database service named `postgres`, so its database address is
`postgres:5432`. Inside the gateway container, `localhost` would mean the
gateway container itself, not the database.

The gateway image prepares the checkpoint directory for its non-root runtime
user. The named volume persists independently of the PostgreSQL data volume.
For production, back it up separately and restrict access to audit operators.

## 6. Verify the release signature

Install the Cosign command-line tool. Enterprise Agent Management should
provide the exact GitHub Actions identity used to sign this release. Set the
same immutable digest used for `GAMUNU_IMAGE`:

```powershell
$Image = "docker.io/gamunu/governance-gateway@sha256:<release-digest>"
$Identity = "https://github.com/<owner>/<repository>/.github/workflows/release-container.yml@refs/tags/v<version>"
$Issuer = "https://token.actions.githubusercontent.com"

cosign verify --certificate-identity $Identity --certificate-oidc-issuer $Issuer $Image
cosign verify-attestation --type cyclonedx --certificate-identity $Identity --certificate-oidc-issuer $Issuer $Image
```

Both commands must succeed before deployment. If the signature, identity,
issuer, digest, or SBOM attestation does not match the release information
from Enterprise Agent Management, stop and contact support.

## 7. Download and start the image

In PowerShell, move into the deployment folder:

```powershell
Set-Location C:\path\to\gamunu-install
docker compose pull
docker compose up -d
docker compose ps
```

`docker compose pull` downloads the release image by digest. `docker compose up -d`
starts PostgreSQL and the gateway in the background. The first gateway start
may take longer because it runs database migrations.

Check the gateway logs:

```powershell
docker compose logs --tail 100 gateway
```

Wait until startup is complete before sending API calls.

## 8. Check that it is running

On the same machine:

```powershell
Invoke-RestMethod http://localhost:8080/actuator/health
```

Expected: an HTTP 200 response with health status `UP`. If it does not work:

1. Check `docker compose ps`.
2. Read `docker compose logs --tail 100 gateway`.
3. Read `docker compose logs --tail 100 postgres`.
4. Confirm the OIDC issuer and required environment variables are set.
5. Confirm the database service became healthy and port `8080` is unused.

## 9. Provision the first tenant and approved model

The database migrations create a local evaluation tenant, but they do not
create a customer tenant or customer model approvals. Before the first chat,
an operator must create an active tenant, a matching policy, and an approved
`PRODUCTION` model asset. The request token's `gamunu_tenant` claim and email
domain must match the rows below. There is no tenant-provisioning API yet.

Open a PostgreSQL prompt:

```powershell
docker compose exec postgres sh -lc 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
```

After replacing the example company name and domain, run:

```sql
INSERT INTO tenants (tenant_id, display_name, allowed_email_domain, tier)
VALUES ('northstar', 'Northstar Analytics', 'northstar.example', 'ENTERPRISE');

INSERT INTO governance_policies (
    policy_id, tenant_id, policy_name, route_pattern, failure_mode,
    chatbot_state, max_rpm_per_user, redact_pii
) VALUES (
    gen_random_uuid(), 'northstar', 'default-policy', '*', 'FAIL_CLOSED',
    'ACTIVE', 60, TRUE
);

INSERT INTO ai_assets (
    asset_id, tenant_id, model_identifier, provider_name, business_owner_email,
    lifecycle_stage, risk_tier, intended_purpose, approved_by_subject
) VALUES (
    gen_random_uuid(), 'northstar', 'gpt-4o-mini', 'OpenAI',
    'ai-owner@northstar.example', 'PRODUCTION', 'LOW',
    'Approved test model; replace with the customer-approved purpose.',
    'customer-governance-reviewer'
);
```

Exit with `\q`. Only insert an asset as `PRODUCTION` after the customer has
approved that model. When the customer has a supported tenant provisioning
workflow, use that instead of manual SQL.

## 10. Connect an application

Your application sends requests to the gateway's HTTPS address, not directly
to the AI provider. A production setup should put a TLS reverse proxy or
ingress in front of the container. Configure the proxy to send traffic to the
gateway on port `8080`, and restrict who can reach it.

An application sends:

```http
POST /v1/chat/completions
Authorization: Bearer <access-token-from-your-OIDC-provider>
Content-Type: application/json
```

Example request body:

```json
{
  "model": "gpt-4o-mini",
  "messages": [
    { "role": "user", "content": "Summarize this approved test text." }
  ],
  "stream": false
}
```

For an authorized request with a healthy provider, expect HTTP 200 and a
standard chat-completion JSON response containing a `choices` array. The
exact generated text and optional usage fields depend on the provider. A
policy denial, identity mismatch, unavailable provider, or audit persistence
failure returns an error instead; check the response's HTTP status and JSON
error body rather than assuming every call succeeds.

The application must use an access token from the configured OIDC issuer. For
the example tenant above, the token must contain `gamunu_tenant: northstar`
and an email ending in `@northstar.example`, along with any department,
clearance, or reviewer/ingestor roles required by the endpoint. The local
development token API is not enabled as a production login method.

For other features and exact API outputs, see the
[feature-to-API guide](./feature-api-guide.md) and
[complete API reference](./api-endpoints-and-flows.md).

## 11. Updates, shutdown, and data

To see logs or service state:

```powershell
docker compose ps
docker compose logs -f gateway
```

To stop containers but keep database data:

```powershell
docker compose down
```

The named volume keeps PostgreSQL data between restarts. Do not remove it
unless the data is disposable and your database owner approved the removal.
Before upgrades, back up PostgreSQL and check release notes for migration and
rollback compatibility. Flyway migrations run automatically at startup.

## Important production warning

The example binds port `8080` only to loopback. Keep that setting when a
reverse proxy runs on the same host. If the proxy is on another machine, bind
only to a private network address and restrict access with firewall rules.
Never expose the container's plain HTTP port directly to the public internet.
Keep guided mode disabled, protect database/provider secrets, configure
backups and monitoring, and review the product limitations before production
use.

