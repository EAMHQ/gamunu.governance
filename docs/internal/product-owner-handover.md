# Product owner runbook: customer request to handover

This is a beginner's operational guide for the owner of Gamunu Governance. It is
based on the code currently in this repository. It explains how to prepare a
customer release, build and deliver the container image, configure a deployment,
and verify a handover. It also calls out product features that are **not yet
implemented**, especially commercial seat enforcement and safe self-service
tenant provisioning.

> **Important release decision:** The current repository is a working product
> prototype, not yet a complete commercial provisioning and licensing system.
> Do not promise enforced seat limits, tenant-count limits, automated customer
> onboarding, or production-ready shared-company isolation based only on the
> current code. Complete the release blockers in section 3 before making those
> guarantees.

Related guides: [local source development](./local-source-development.md),
[customer image and license delivery](./customer-image-and-license-delivery.md),
[Docker Hub installation](../external/docker-hub-installation.md),
[configuration](../external/configuration-guide.md),
[license limitations](../external/license-setup.md), and
[product architecture](./architecture.md).

## 1. Understand what you are handing over

Gamunu Governance is a Java 21 Spring Boot service that sits between a
customer's applications and an AI provider. The customer runs the gateway
container and provides PostgreSQL, identity-provider configuration, provider
credentials, and network access. The container image is **not** a complete
customer environment: it does not include PostgreSQL, customer credentials,
OIDC accounts, or customer data.

The repository currently provides:

- A Maven build and tests, an executable JAR, and a CycloneDX SBOM.
- A Docker image that runs the service as a non-root user.
- A PostgreSQL schema applied by Flyway when the application starts.
- JWT/OIDC authentication and policy checks that can use a tenant claim.
- Chat and MCP proxy endpoints, audit, inventory, and compliance endpoints.
- A reference Kubernetes manifest that must be reviewed and corrected before
  use.

The customer should normally own and operate their runtime, database,
identity-provider application, provider credentials, backups, and monitoring.
You supply a versioned image, its integrity/supply-chain evidence, configuration
instructions, and support/upgrade contacts.

## 2. First response when a customer requests the product

Do not build an image or send a token immediately. Open a customer release
record and confirm these items with the customer:

1. **Customer identity:** Legal company name, technical contact, security
   contact, and support contact.
2. **Deployment model:** Customer-managed Kubernetes, customer-managed Docker,
   or an isolated deployment managed by you. The `SIDECAR` setting exists, but
   the code does not currently implement a separate sidecar runtime mode.
3. **Isolation expectation:** Dedicated runtime/database or shared deployment.
   Tenant-aware request checks exist, but there is no tenant provisioning API
   or self-service organization setup. Do not sell a shared installation as a
   proven hard-isolation boundary without end-to-end testing of every route and
   background job.
4. **Identity provider:** OIDC issuer URL, expected JWT claims, user email
   domain, and who will configure groups/roles. Never ask the customer to send
   you bearer tokens or passwords.
5. **AI provider and MCP requirements:** Provider base URL, credential owner,
   allowed network destinations, and any trusted MCP server names/endpoints.
6. **Capacity and service expectations:** Expected traffic, availability,
   retention, recovery time, support hours, and data residency. Do not treat
   license `maxSeats`, `maxTenants`, or request-rate fields as enforced limits.
7. **Security approvals:** Required image registry, vulnerability scanning,
   signing/verification process, ingress/TLS, secret manager, and customer
   acceptance requirements.

Write down agreed values and decisions in your approved customer-management
system. Do not place secrets, private signing keys, customer JWTs, or provider
API keys in the release record.

## 3. Release blockers to resolve before commercial promises

| Requirement | What the repository currently does | Owner action before promising it |
| --- | --- | --- |
| Separate companies | Database tables and request paths are tenant-aware; verified JWT `gamunu_tenant` claims scope policy checks and tenant APIs. Sensitive control, approval, audit, and lifecycle operations have reviewer/tenant checks. There is no tenant provisioning/admin API or self-service setup. | Implement tenant creation and test isolation across every route/background job. Prefer a separate customer deployment/database until shared-tenant boundaries are proven. |
| Seats / users | The license generator has a `maxSeats` value and the license manager can expose it. The application does not count or reject users when a seat limit is exceeded. | Implement a defined seat-counting rule, enforcement at the right boundary, license status handling, and tests. Until then, seat counts are contractual/manual only, not a technical lock. |
| Tenant limit | The sample generator includes `maxTenants`, but the runtime license payload/state does not enforce it. There is no tenant provisioning flow. | Implement tenant entitlement checks and auditable provisioning before quoting an enforced limit. |
| Commercial license issuance | The CLI requires signing keys from environment variables and supports the runtime's `features`/`enabledFeatures` claims, but its customer values are hardcoded examples and it prints the token to stdout. This is not a license portal or an approved end-to-end issuance and delivery process. Any private key previously committed remains compromised. | Rotate/revoke any historically exposed key, use approved protected key custody, review customer claims before signing, and deliver outputs through a protected workflow. Test issue/verify/revoke/renew end to end. |
| Commercial entitlement enforcement | Runtime signature, revocation, expiry/grace, and selected feature API checks exist for MCP, inventory, compliance, and support bundles. Seat, tenant-count, deployment-mode, edition, and licensed RPM claims are not enforced; feature gates do not cover every API. | Define and implement any contracted limits, document exactly which routes are gated, and test enforcement and post-expiry behavior before making broader entitlement promises. |
| Admin security | The global security chain requires authentication, while sensitive actions apply endpoint-specific reviewer/admin roles and tenant checks. Some operational endpoints, such as the support bundle, do not have a dedicated support-role check. | Map reviewer and telemetry-ingestor roles from trusted IdP claims; verify authorization for each endpoint and add a support-role boundary if customer requirements demand it. |
| Production readiness | The Kubernetes YAML is illustrative and has configuration that needs correction; the container build skips tests. Some architecture claims are aspirational rather than implemented. | Treat security review, corrected deployment configuration, passing tests/scans, backups/restore, and a customer-like acceptance test as release gates. |

These are not configuration steps that an operator can fix just by setting an
environment variable. If a customer requires any of these as a hard guarantee,
pause the handover and complete the engineering work first.

## 4. Prepare a release

### 4.1 Choose a release identity

Use an immutable release tag, for example `1.2.0`, and record the source
revision (Git commit SHA). Do not use `latest` as the customer deployment
version. Keep a release checklist with:

- Release version and source commit.
- Test, dependency, and image-scan results.
- Image registry path and digest (`sha256:...`).
- SBOM file and its checksum.
- Signature and verification instructions, if using your approved signer.
- Database migration review and rollback/restore plan.
- Customer-specific configuration checklist (without secret values).

### 4.2 Build and test on Windows

From PowerShell at the repository root, with Java 21 and Docker installed:

```powershell
java -version
docker compose up -d postgres
.\mvnw.cmd clean verify
```

The application-context test connects to PostgreSQL, so start the local
database first (or configure an equivalent test database). The build should
complete successfully before building the image. Maven creates
the application JAR and CycloneDX SBOM under `target\`. The current GitHub
workflow selects JDK 25 while the project targets Java 21; reconcile and verify
the CI runtime before treating CI as the release authority.

Build the image using the same immutable version:

```powershell
docker build -t gamunu/governance-gateway:1.2.0 .
docker image inspect gamunu/governance-gateway:1.2.0
```

The Dockerfile builds with `-DskipTests`, so the prior `mvnw clean verify` is
important. Extract the SBOM from the Maven output, normally
`target\bom.json`, and store it with the release artifacts. Confirm the file is
from this exact source build.

### 4.3 Sign and publish safely

1. Scan the image and SBOM with your organization's approved tools.
2. Push the versioned image to the approved private registry.
3. Record the registry digest after push; a tag can be moved, a digest cannot.
4. Sign and attest the image using the organization's approved key custody
   workflow, preferably a managed signing key. Give the customer the public
   verification material and verification command.
5. Verify the signature and digest independently before release.

The `scripts/build-and-sign.sh` helper creates only an unsigned local image.
For a signed Docker Hub release, push a version tag such as `v1.2.0`. The
`.github/workflows/release-container.yml` workflow runs tests, publishes the
image, signs it keylessly with GitHub OIDC/Cosign, and attests the SBOM.
Configure `DOCKERHUB_USERNAME` and `DOCKERHUB_TOKEN` as repository secrets
before tagging. Give the customer the immutable image digest and the
workflow identity needed to verify the signature and attestation.

For an approved offline transfer, export only the already verified image:

```powershell
docker save -o gamunu-governance-gateway-1.2.0.tar gamunu/governance-gateway:1.2.0
Get-FileHash .\gamunu-governance-gateway-1.2.0.tar -Algorithm SHA256
```

Transfer the archive, checksum, SBOM, signature/attestation, and verification
instructions over the customer's approved secure channel. The customer must
verify the checksum/signature before loading or deploying it. Never put
customer credentials in the image or archive.

## 5. Prepare one customer's deployment

### 5.1 Decide deployment and isolation

For a customer who needs a company boundary today, use a dedicated runtime and
dedicated database for that customer. Keep the customer's database and
application network private. This reduces accidental cross-customer exposure,
but does **not** repair missing admin authorization or implement seats. Have
security review the whole deployment before representing it as production-safe.

Do not create a shared database tenant by manually inserting rows and call it a
complete onboarding process. The schema contains tenant/policy tables, but the
repository has no supported tenant-creation API or repeatable tenant
provisioning command.

### 5.2 Customer prerequisites

Ask the customer to provision:

- PostgreSQL with backups, monitoring, restore testing, and restricted network
  access.
- An OIDC issuer that the gateway can reach, and an application/resource-server
  configuration that issues the needed verified claims.
- A TLS ingress or reverse proxy. The service itself listens on HTTP port 8080;
  do not expose that port directly to an untrusted network.
- A private registry pull mechanism or an approved offline image transfer.
- A secret manager for database, AI-provider, and MCP credentials.
- Egress rules for the gateway to reach PostgreSQL, the configured AI provider,
  and only the explicitly configured MCP endpoints.

Never use the local Compose credentials (`gamunu_dev`) in a customer
environment. Never use guided authentication mode in a shared or production
environment.

### 5.3 Configure secrets and runtime settings

Set these values through the customer's secret manager or protected deployment
configuration; do not commit real values in Git or include them in this guide:

| Setting | Purpose |
| --- | --- |
| `GAMUNU_SETUP_GUIDED_MODE=false` | Disables local developer-token authentication. Set explicitly even if the current config default is false. |
| `GAMUNU_DEPLOYMENT_MODE=GATEWAY` | Current supported runtime path. `SIDECAR` is not a distinct implementation today. |
| `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` | Customer's production OIDC issuer. Required when guided mode is disabled. |
| `SPRING_DATASOURCE_URL` | PostgreSQL JDBC URL reachable from the gateway. |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | Least-privilege application DB credentials. |
| `GAMUNU_UPSTREAM_BASE_URL` | Provider base URL; the application appends `/v1/chat/completions`. |
| `GAMUNU_UPSTREAM_API_KEY` | Optional configured default provider credential. Keep it secret. |
| `GAMUNU_MCP_SERVERS_<NAME>_URL` and optional bearer token | Only for a trusted MCP server that this deployment needs. Verify Spring relaxed property binding against the actual deployment configuration. |

If configuring a commercial license, review the signing-key and entitlement
blockers in section 3 first. The runtime reads `GAMUNU_LICENSE_TOKEN` and
`GAMUNU_LICENSE_PUBLIC_KEY_V1_B64`. Selected APIs check feature claims, but
setting these variables does not enforce seat, tenant-count, deployment-mode,
edition, or throughput limits.

### 5.4 Deploy and verify

Adapt [the Kubernetes reference manifest](../../deploy/kubernetes/gamunu-gateway.yaml)
to the customer's environment; do not apply it unchanged. It contains
illustrative secret placeholders, including an upstream variable name that
doesn't match the application's `GAMUNU_UPSTREAM_API_KEY` binding. Inject
secrets using the cluster's approved secret manager, set guided mode off, use
the signed image digest, retain non-root/read-only-root protections, and mount
writable `/tmp`.

After deployment, the customer/operator should:

1. Confirm the pod/container is using the expected image digest.
2. Confirm `/actuator/health` is healthy from an authorized internal network.
3. Confirm Flyway has completed and the database is reachable.
4. Obtain a test JWT from the customer's own OIDC identity provider. Never use
   `/api/v1/dev/token` for a customer test.
5. Make a controlled test request to `/v1/chat/completions` with an approved
   test model and verify the provider response and `X-Gamunu-Trace-Id`.
6. Test expected denials: invalid/expired JWT, unknown tenant, disallowed
   corporate email domain, and applicable model policy.
7. If using MCP, confirm the configured server name, `tools/list` filtering,
   allowed and denied tools, the approved input schema, and approval behavior.
   A reviewer approval submits the saved action once; check the MCP server if
   the gateway reports `EXECUTION_UNKNOWN`.
8. Restrict management, support-bundle, and metrics endpoints to authorized
   operators and private networks. The support-bundle endpoint requires a
   governance reviewer and the matching license feature; it remains a
   deployment-wide diagnostic export.

## 6. Company isolation and seats: what to tell the customer

### Company/tenant separation

The intended policy identity comes from a verified JWT `gamunu_tenant` claim
(or, in some contexts, a fallback header/default). Tenant records also contain
an allowed email domain and optional MSP parent. Policy checks can block
consumer email domains, check department/clearance, and apply per-tenant
policies.

However:

- Only a default tenant and sample policy are seeded automatically.
- There is no supported customer tenant provisioning flow.
- A tenant ID is not a user account, subscription, database, or license.
- Some control-plane routes do not independently enforce that the authenticated
  caller is an authorized administrator of the tenant they name.
- Do not infer strong isolation from a tenant ID field alone.

Until these gaps are closed and tested, give each customer a separate
deployment/database and do not claim the shared deployment enforces hard
company isolation.

### Seats/users

The identity provider is the source of customer user identities. The gateway
reads the authenticated token's subject, email, department, clearance, and
tenant claims. This is not the same as seat management.

There is currently no user/seat registry, active-seat count, seat assignment
workflow, or request rejection when a license seat maximum is exceeded.
Configure who can get an identity-provider account using the customer's own
identity-provider controls, and describe this as customer-managed access
administration—not as a gateway-enforced product seat cap. Do not issue
customer-facing claims that the configured license `maxSeats` is technically
locked.

## 7. Customer acceptance and handover

Schedule a handover with the customer's technical and security contacts. Use
this checklist and record pass/fail plus evidence without recording secrets:

- [ ] Customer verified the image signature/digest and received the SBOM.
- [ ] Deployment uses the agreed immutable release and has a rollback plan.
- [ ] Guided mode is off; customer OIDC authentication is confirmed.
- [ ] The customer owns and protects database/provider/MCP credentials.
- [ ] TLS, ingress restrictions, network egress, and management endpoint access
  have been reviewed.
- [ ] Database backup and restore responsibilities are assigned and tested.
- [ ] A representative allowed chat request and expected denied requests passed.
- [ ] Tenant/company isolation and seat-limit behavior are described accurately;
  unsupported guarantees are not included in acceptance claims.
- [ ] Customer operators know where to find traces, health status, audit
  verification, inventory, and compliance endpoints.
- [ ] Customer has support contacts, escalation process, maintenance window,
  release notes, and security-reporting path.
- [ ] The customer accepted the documented operational responsibilities.

Deliver the version, digest, SBOM, signature/verification instructions,
configuration guide, migration notes, tested deployment steps, support
contacts, and known limitations. Keep a record of what was transferred and who
accepted it.

## 8. Ongoing operations, updates, and offboarding

### Updates

1. Build each release from a reviewed source commit and run `mvnw clean verify`.
2. Scan/sign the image and publish it under a new immutable version.
3. Review included Flyway migrations and coordinate a database backup.
4. Deploy to staging first; verify health, authentication, representative
   traffic, and tenant policy behavior.
5. Roll out to production in the customer's maintenance window and verify
   health and customer acceptance checks.
6. Roll back to the prior image only after checking compatibility with any
   migrations already applied. Do not edit applied migrations or delete
   Flyway history as a rollback technique.

### Support and incidents

Ask the customer to provide the release version, timestamp, trace ID, sanitized
error, and relevant health status. Do not ask them to send access tokens,
provider credentials, or raw prompts. The support-bundle route produces a ZIP
of selected diagnostics; have the customer inspect it and approve it before
sharing. Follow the customer's incident and privacy process.

### Offboarding

Agree on a date and customer data-retention requirements. Revoke registry and
support access, rotate credentials that were shared with the deployment, and
have the customer export or delete data according to contract and policy.
Preserve audit/evidence only where contract and law require it. The current
repository does not provide an automated tenant deletion or license revocation
distribution workflow; do not promise one without implementing it.

## 9. Product-owner release gate

Before calling the product generally available, verify in a production-like
environment that:

1. Each administrative endpoint has explicit role authorization and derives
   tenant scope from verified identity.
2. Cross-company access attempts fail in automated tests for every data and
   control path.
3. Seat counting and tenant/feature limits are implemented, documented, and
   tested at their defined boundary.
4. License keys are generated and protected outside source control; rotation,
   expiration, renewal, and revocation are tested.
5. The Kubernetes deployment uses the correct secret bindings, production
   database, secure ingress, and private operational endpoints.
6. Backups restore successfully and a release rollback has been rehearsed.
7. CI runs the supported Java version and all tests; container/dependency scans
   and image signature verification pass.
8. Customer-facing documentation distinguishes implemented behavior from
   roadmap or aspirational capability.

If any required control is unverified, record the gap and do not describe it as
a guarantee to the customer.
