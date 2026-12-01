# Customer delivery guide: Docker image and license

This guide is for the product owner preparing a release for one customer. It
covers image creation, signing, customer delivery, license issuance, and the
handover checklist. Commands are written for PowerShell on Windows unless
otherwise noted.

Read this before using the repository's current licensing code:

> **Do not issue a commercial license from the current checked-in generator.**
> The generator contains vendor private-key material in source code, and its
> license payload uses a `features` field while the runtime reads
> `enabledFeatures`. The runtime also does not enforce the advertised seat,
> tenant, request-rate, deployment-mode, or edition limits. Treat the embedded
> private key as compromised. Rotate it and repair/test the issuance workflow
> before using any commercial license.

For general product readiness, tenant limitations, deployment, and acceptance
gates, see [the product owner handover runbook](./product-owner-handover.md).

## 1. What the customer receives

Prepare a release package containing the following items:

1. **The application image** in the customer's approved private registry, or a
   verified image archive for an approved offline transfer.
2. **The immutable image reference:** registry name plus version and preferably
   its `sha256` digest.
3. **The SBOM** for that exact image and its checksum.
4. **Image signature/attestation** and customer instructions for verifying it.
5. **Customer deployment configuration instructions**, with placeholders only;
   never include live secrets in the document.
6. **A license token and public verification key**, only after the license
   issuance blockers in section 5 have been resolved. Transfer the token
   separately through an approved encrypted channel.
7. Release notes, required migrations, test evidence, support contact, upgrade
   instructions, and known limitations.

The customer supplies or controls their runtime, PostgreSQL database, OIDC
identity provider, provider credentials, ingress/TLS, backups, and monitoring.
The Docker image contains the Java service, not those services or credentials.

## 2. Create a versioned Docker image

### Step 1: Confirm the release source

1. Use a reviewed release branch and record the exact Git commit.
2. Check that the release tree contains no credentials, local configuration,
   or unrelated edits.
3. Pick a unique immutable version such as `1.2.0`. Do not use `latest` for a
   customer release.
4. Confirm the customer has approved the expected Java/runtime and deployment
   requirements.

Keep the release commit and version together in your release record. Never
include customer-specific secrets in source, build arguments, Docker layers, or
the image.

### Step 2: Run the tests and create the build outputs

Open PowerShell in the repository root:

```powershell
java -version
docker compose up -d postgres
.\mvnw.cmd clean verify
```

The application-context test connects to PostgreSQL, so start the local
database first (or configure an equivalent test database). Confirm the command
succeeds. This project targets Java 21. The checked-in
GitHub workflow currently selects JDK 25; reconcile that CI/runtime difference
before accepting CI as the release gate.

The Maven package phase generates the executable JAR and CycloneDX SBOM under
`target\`. The Dockerfile runs Maven with tests skipped, so do not treat a
successful Docker build as a substitute for the test command above.

### Step 3: Build and inspect the image

Replace the example version with the approved release version:

```powershell
$Version = "1.2.0"
$Image = "gamunu/governance-gateway:$Version"
docker build --pull -t $Image .
docker image inspect $Image
```

The Dockerfile creates a Java 21 runtime image, copies the application and
SBOM, runs the process as UID/GID `10001`, and exposes port `8080`. PostgreSQL
is external to the image.

Confirm the expected SBOM exists:

```powershell
Test-Path .\target\bom.json
Get-FileHash .\target\bom.json -Algorithm SHA256
```

Retain the SBOM and its checksum alongside the release record. If the file
isn't present, stop and investigate the build rather than shipping an image
without its expected bill of materials.

### Step 4: Scan, sign, and publish

1. Scan the image and SBOM with the organization's approved vulnerability and
   policy tools.
2. Push only to an approved private registry. Authenticate using the registry's
   approved mechanism; do not put registry passwords in scripts or tickets.
3. Sign the image and attest the SBOM with an organization-approved signing
   service or protected key.
4. Verify the signature and attestation before release.
5. Record the registry digest and pass that digest to the customer for
   deployment. A version tag alone is mutable.

Example push after the organization has configured registry authentication:

```powershell
docker push $Image
```

Then obtain and record the registry digest using your registry's approved
inspection tool. Do not assume a local image ID is the same thing as the
registry digest.

`scripts/build-and-sign.sh` builds an unsigned local image and extracts its
SBOM; it does not publish or sign. For a signed Docker Hub release, push a
version tag such as `v1.2.0`. The
`.github/workflows/release-container.yml` workflow runs `mvnw clean verify`
with PostgreSQL, builds and pushes the image, keylessly signs it with Cosign,
and attests the CycloneDX SBOM. Configure the repository secrets
`DOCKERHUB_USERNAME` and `DOCKERHUB_TOKEN` before creating a release tag.

The workflow uses GitHub's OIDC identity and Sigstore transparency log; do not
create or store a Cosign private key. Give the customer the exact image digest,
tag, SBOM-attestation verification command, and signing workflow identity.

### Optional: offline image delivery

Use this only when the customer approves offline transfer. Export the exact
image already scanned and signed:

```powershell
docker save -o .\gamunu-governance-gateway-1.2.0.tar $Image
Get-FileHash .\gamunu-governance-gateway-1.2.0.tar -Algorithm SHA256
```

Transfer the archive, checksum, SBOM, signature/attestation, and verification
instructions via the customer's secure transfer process. The customer should
verify the checksum and signature before loading the archive. Do not email
unsigned archives or rely on a filename as proof of authenticity.

## 3. Prepare deployment information for the customer

Give the customer a configuration template with placeholders, not actual
credentials. At minimum, document:

- The immutable image digest and expected container port `8080`.
- Production OIDC issuer URL and required token claims.
- PostgreSQL JDBC URL and secret names.
- AI provider base URL and the secret name for its API key.
- Any explicitly approved MCP server names and secret names.
- Guided mode disabled (`GAMUNU_SETUP_GUIDED_MODE=false`).
- Network ingress/egress requirements and TLS termination.
- Database backup/restore and migration responsibilities.
- Health check path (`/actuator/health`) and operational endpoint restrictions.
- Upgrade, rollback, and support procedures.

The checked-in Kubernetes YAML is a reference example, not ready-to-apply
customer configuration. In particular, correct its upstream API key environment
variable to the application's `GAMUNU_UPSTREAM_API_KEY` binding and replace
placeholder secrets using the customer's secret manager. Pin the deployment to
the verified image digest.

Do not represent tenant IDs as a complete customer-isolation feature. There is
no supported tenant provisioning workflow in this repository. For a customer
requiring a company boundary today, use a dedicated deployment and database
after a security review. This does not create technical seat enforcement.

## 4. License lifecycle: what happens in the current code

The code has a standalone `LicenseGeneratorCli` example and a Spring
`OfflineLicenseManager`. The manager reads:

- `GAMUNU_LICENSE_TOKEN`
- `GAMUNU_LICENSE_PUBLIC_KEY_V1_B64`

It verifies an Ed25519-signed payload at application startup, checks a local
database revocation table, and records an in-memory license state. This is not
a complete product-owner licensing service: there is no supported license
portal or secure issuance command, and the application doesn't enforce seat
limits or all fields emitted by the example generator.

Do not use `LicenseGeneratorCli` to create a customer token today:

1. Its source contains the vendor private key. Treat the key as exposed and
   unusable for trustworthy future licenses.
2. The generator emits a JSON property named `features`, while the runtime
   payload record expects `enabledFeatures`. These must be made consistent and
   covered by an issue-then-verify test before issuance.
3. `maxSeats` is stored in license state, but no runtime path counts seats or
   blocks users when the limit is reached.
4. `maxTenants`, `maxRequestsPerMinute`, `allowedDeploymentModes`, and
   `editionTier` are not enforced by the runtime license manager.
5. License expiry/grace behavior is not equivalent to shutting off or
   enforcing commercial feature limits; the core proxy is intended to remain
   fail-open.

**Therefore there is no safe, supported license-generation command to give an
operator for the current source tree.** Do not edit the checked-in CLI's
customer values and run it. Do not copy its current public key into a customer
deployment and assume the result is secure.

## 5. License issuance procedure after engineering fixes

Complete and test all of the following before issuing a real customer license.
These are release requirements, not steps that can be completed by editing
customer details in the existing CLI.

### Step 1: Repair key custody

1. Remove the exposed private-key material from the source and build history
   according to the organization's incident/key-rotation process. Removing a
   string in a later commit does not make the old key secret again.
2. Generate a new Ed25519 vendor keypair in an approved offline, HSM, or KMS
   workflow. The private key must never be embedded in the application, source
   repository, container, or customer package.
3. Add only the matching public verification key to the customer runtime through
   a versioned and reviewed key-rotation mechanism.
4. Define key IDs and a rotation overlap process so that already issued,
   unexpired licenses can be verified safely during a planned rotation.
5. Test that the private key is unavailable to the customer and ordinary
   application runtime.

### Step 2: Agree on enforceable entitlements

Before creating a token, decide what a seat means (for example, unique active
human identities within a defined period), what counts as a tenant, how
overages behave, and what happens on expiry/revocation. Have product, legal,
security, and engineering agree on those definitions.

The runtime must enforce the agreed seat, tenant, feature, and any throughput
limits. Add tests proving both an allowed request and rejection at each limit.
Do not label a field an entitlement or quote it as a technical cap until the
application enforces it.

### Step 3: Use a fixed, tested license payload

The issuance utility and application must use the same versioned schema. At
minimum, agree on:

- Stable license ID and key ID.
- Customer legal name or customer identifier.
- Issued-at and expiration timestamps.
- The explicitly supported entitlement fields.
- A documented schema version and signature algorithm.

Make the generator reject missing, invalid, or inconsistent values. Add an
automated test that creates a sample signed token with a test key and verifies
it through the same parser used by the application. Test altered payloads,
unknown keys, expiry, grace behavior, and revocation as well.

### Step 4: Create, review, and record the customer's license

Once an approved secure issuance tool exists:

1. Confirm the customer identifier, product tier, start/end dates, and agreed
   enforced limits against the signed order/contract.
2. Generate a token using the protected vendor signing workflow; never paste
   the private key into source, a shell command, or a developer workstation
   without approval.
3. Verify the token using the customer runtime's public key and validation
   implementation before release.
4. Have a second authorized person review the customer identity, dates, and
   entitlements.
5. Record license ID, customer, issue/expiry dates, key ID, and delivery status
   in the protected license register. Do not record the private key.
6. Store the token as a protected secret. Treat it as sensitive even though it
   is signed; it is a bearer entitlement.

No commands are provided here for invoking a future generator because the
current repository does not have a safe, supported invocation or key custody
contract. Document the exact command and review process only after that tool is
implemented and tested.

## 6. Deliver the license to the customer

After section 5 is complete:

1. Provide the license token through the agreed encrypted secret-transfer
   channel, separately from general documentation and preferably directly into
   the customer's secret manager.
2. Provide the matching **public** verification key and key ID through a
   separately authenticated release/configuration channel.
3. Tell the customer which secret names to configure:
   `GAMUNU_LICENSE_TOKEN` and `GAMUNU_LICENSE_PUBLIC_KEY_V1_B64`.
4. Never send or disclose the vendor private key. Never commit the token, even
   if it contains no customer password.
5. Ask the customer to confirm the token was installed without sending the
   token value back to you.
6. Verify license state through an approved operational check. The current
   code has no dedicated license-status endpoint; do not ask customers to
   expose the support bundle publicly as a substitute. Add a properly
   authorized status/diagnostic flow before making license operations
   self-service.

If the customer is air-gapped, deliver the token and public verification key
inside the customer's approved encrypted/offline process, with a recorded
checksum and receipt. Confirm how renewals and revocations will reach the
environment before contract signature.

## 7. Final handover checklist

### Image and release

- [ ] Release tag and source commit recorded.
- [ ] `.\mvnw.cmd clean verify` passed.
- [ ] Image built, scanned, and pinned to immutable digest.
- [ ] SBOM retained and matches the release image.
- [ ] Image signature/attestation verified by the release owner.
- [ ] Customer received image access or approved offline archive, digest,
  checksum, SBOM, signature, and verification instructions.
- [ ] Migration, upgrade, and rollback instructions supplied.

### License, only after blockers are fixed

- [ ] Vendor signing key rotated and held only in approved custody.
- [ ] Token schema matches the runtime and issue/verify tests pass.
- [ ] Every quoted entitlement is actually enforced and tested.
- [ ] Customer identity, dates, and entitlements received second-person review.
- [ ] Customer received the token through a secure channel and only the public
  verification key.
- [ ] Renewal, expiration, offline revocation, and support processes explained.
- [ ] No vendor private key or customer token was committed or added to the
  image.

### Deployment and customer acceptance

- [ ] Customer configured production OIDC and guided mode is disabled.
- [ ] Secrets are in the customer's protected secret manager.
- [ ] TLS, ingress, egress, database access, backups, and restore are verified.
- [ ] Customer tested health, allowed traffic, and expected denials.
- [ ] Company isolation and seats are described only to the level implemented.
- [ ] Support contact, incident channel, maintenance process, and known gaps
  handed over.
- [ ] Customer acceptance and delivery receipt recorded without secrets.

If any required security or licensing control is missing, record it as a
release blocker and do not claim the product provides that control.
