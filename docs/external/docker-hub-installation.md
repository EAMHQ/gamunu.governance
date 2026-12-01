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

## 3. Add your private settings

Create `.env` in the deployment folder and fill in real values using your
organization's approved secrets process:

```dotenv
POSTGRES_DB=gamunu
POSTGRES_USER=gamunu_app
POSTGRES_PASSWORD=REPLACE_WITH_A_LONG_RANDOM_DATABASE_PASSWORD

OIDC_ISSUER=https://identity.example.com/your-tenant/v2.0
UPSTREAM_BASE_URL=https://api.openai.com
UPSTREAM_API_KEY=REPLACE_WITH_YOUR_PROVIDER_KEY

GAMUNU_IMAGE=docker.io/gamunu/governance-gateway@sha256:REPLACE_WITH_RELEASE_DIGEST

# Leave empty unless Enterprise Agent Management issued a supported token
# and matching public key for this release.
GAMUNU_LICENSE_TOKEN=
GAMUNU_LICENSE_PUBLIC_KEY_V1_B64=
```

The values above are examples, not real credentials. Replace every
`REPLACE_...` and example URL before starting. The OIDC issuer must match the
issuer that created the access tokens your applications will send.

For private Docker Hub repositories, sign in before pulling:

```powershell
docker login
```

Docker prompts you for registry authentication. Do not put a Docker Hub
password in the command line.

## 4. Add the Compose file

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
      GAMUNU_UPSTREAM_API_KEY: ${UPSTREAM_API_KEY}

      # Optional: configure only with a real token and matching public key.
      GAMUNU_LICENSE_TOKEN: ${GAMUNU_LICENSE_TOKEN:-}
      GAMUNU_LICENSE_PUBLIC_KEY_V1_B64: ${GAMUNU_LICENSE_PUBLIC_KEY_V1_B64:-}

volumes:
  gamunu_data:
```

The image name shown is a pattern. If the published repository has a different
name, change the `image:` line to the exact image reference supplied with the
release.

### Why is the database address `postgres`?

Compose gives each service a private network name. The gateway connects to
the database service named `postgres`, so its database address is
`postgres:5432`. Inside the gateway container, `localhost` would mean the
gateway container itself, not the database.

## 5. Verify the release signature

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

## 6. Download and start the image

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

## 7. Check that it is running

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

## 8. Connect an application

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

The application must use an access token from the configured OIDC issuer. A
production token needs a trusted `gamunu_tenant` claim as well as any
department, clearance, or reviewer/ingestor roles required by the endpoint.
The local development token API is not enabled as a production login method.

For other features and exact API outputs, see the
[feature-to-API guide](./feature-api-guide.md) and
[complete API reference](./api-endpoints-and-flows.md).

## 8. Updates, shutdown, and data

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

