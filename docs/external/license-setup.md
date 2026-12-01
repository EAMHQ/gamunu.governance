# License setup: current behavior and safe procedure

This guide is intentionally clear about what the current code does and does
not do. It uses **Northstar Analytics Ltd.** as a fictional customer. Northstar
is an example only; it has not received a real license.

## 1. The important answer first

The gateway verifies signed offline license tokens and uses their feature
claims to gate selected API features. The license does not disable core
chat/audit traffic during the 14-day grace period. Seat-count, tenant-count,
deployment-mode, and licensed requests-per-minute limits are not enforced.
Enterprise Agent Management issues customer licenses; customers must not sign
their own.

That means:

- Do not create a customer license with the checked-in sample generator.
- Do not promise that `maxSeats` limits the number of users.
- Do not assume a feature is licensed just because a client can authenticate.
- Do not treat stored seat, tenant, deployment-mode, or RPM claims as
  enforced technical limits.
- Do not put a fake or hand-edited token in a real deployment.

If your commercial agreement includes a license, ask Enterprise Agent
Management for the release-specific token and installation instructions.
Do not create, edit, or sign a token yourself.

## 2. What the code reads

The application reads two optional settings:

| Setting | Contents |
|---|---|
| `GAMUNU_LICENSE_TOKEN` | A signed token in the format `base64url-payload.base64-signature`. |
| `GAMUNU_LICENSE_PUBLIC_KEY_V1_B64` | Base64-encoded public key used to verify a token whose `keyId` is `v1`. |

The decoded payload is expected to contain fields similar to:

```json
{
  "licenseId": "example-id",
  "keyId": "v1",
  "customerName": "Northstar Analytics Ltd.",
  "maxSeats": 25,
  "features": ["CORE_PROXY", "AUDIT_CHAIN", "MCP_AGENT_CONTROL"],
  "expiresAt": "2027-12-31T23:59:59Z"
}
```

The current verifier accepts `features`; it also reads the earlier
`enabledFeatures` field for backwards compatibility. **This is only a readable
example of the expected data shape. It is not a working license.** A real
token requires a valid Ed25519 signature from the
matching vendor private key. The private key must never be given to a customer
or placed in the application image.

## 3. What happens when the container starts

The `OfflineLicenseManager` checks the settings once during application
startup:

1. If there is no token, it reports `EVALUATION_MODE`.
2. If a token is present, it parses the payload and verifies its signature
   with the configured public key.
3. It checks the PostgreSQL `license_revocations` table for that license ID.
4. It reports `VALID`, `GRACE_PERIOD`, `REVOKED`, or `INVALID_SIGNATURE`
   according to the token and checks.
5. License evaluation is recorded in application logs and, when the license
   includes the corresponding feature and the caller is a reviewer, in the
   sanitized support-bundle diagnostics JSON.

The current code has no dedicated license status endpoint. The support bundle
is a ZIP download, not a license management console. Treat it as sensitive
operational information and review it before sharing with Enterprise Agent
Management support.

## 4. Where the license connects to the product

The gateway checks these feature claims before serving the matching APIs:

- `MCP_AGENT_CONTROL` (or legacy `MCP_GOVERNANCE`): MCP proxy and approval API.
- `SHADOW_AI_INVENTORY`: inventory, factsheets, and lifecycle APIs.
- `DRIFT_AND_BIAS_MONITOR`: alert and telemetry APIs.
- `REGULATORY_COMPLIANCE_MAPPER`: compliance posture and risk-register APIs.
- `AIRGAPPED_SUPPORT_BUNDLE`: sanitized support-bundle download.

The local evaluation mode enables these features for development. A
commercial license missing a required feature receives HTTP 403 for the
corresponding API even when the caller has the correct role. Normal identity,
tenant, and reviewer-role checks still apply.

Limits such as `maxSeats` are stored as claims but are not used to count users
or block requests. Do not use the reported limits as technical enforcement.

## 5. Safe configuration after a real license is supported

Only follow this section after Enterprise Agent Management supplies a real
token and matching public key using an approved issuance and delivery process.
Do not substitute the example payload above.

In the customer deployment's protected environment configuration, set:

```dotenv
GAMUNU_LICENSE_TOKEN=<vendor-issued-signed-token>
GAMUNU_LICENSE_PUBLIC_KEY_V1_B64=<matching-vendor-public-key>
```

For Docker Compose, pass these values to the gateway container using its
`environment:` section or the approved secret-injection feature of the
customer's platform. Do not place the vendor private key anywhere in customer
configuration. Do not check the token or key into Git. Restart the application
for it to evaluate startup license state.

Example only, with deliberately non-working placeholders:

```yaml
services:
  gateway:
    environment:
      GAMUNU_LICENSE_TOKEN: ${GAMUNU_LICENSE_TOKEN}
      GAMUNU_LICENSE_PUBLIC_KEY_V1_B64: ${GAMUNU_LICENSE_PUBLIC_KEY_V1_B64}
```

The customer's operator should confirm startup logs and ask their Enterprise
Agent Management support contact for release-specific status-inspection
instructions. Do not share support bundles in public tickets or chats.

## 6. What Northstar should do today

For a real installation today, Northstar Analytics Ltd. should:

1. Install the image using the
   [Docker Hub guide](./docker-hub-installation.md).
2. Configure PostgreSQL, production OIDC, provider credentials, and network
   security as described in the
   [configuration guide](./configuration-guide.md).
3. Leave both license settings unset unless Enterprise Agent Management has
   supplied a verified token and public key through an approved process.
4. Treat the runtime as evaluation mode; its development feature set is
   enabled for testing and is not a commercial license.
5. Confirm commercial entitlements with Enterprise Agent Management before
   making purchasing, support, or compliance decisions based on a license.

## 7. What to confirm with Enterprise Agent Management

Before relying on a license for purchasing or operational decisions, ask
Enterprise Agent Management to confirm in writing:

- Whether the exact release you received has an approved license-issuance
  process.
- Which license status and entitlements that release supports.
- Whether a listed seat, feature, or tenant limit is actually enforced by
  that release.
- How to receive and install a genuine signed token and its matching public
  verification key.
- How renewals, expiration, and revocation are handled for your deployment.

Until those details are confirmed for your release, do not interpret a
reported seat, tenant, or RPM limit as enforced. Selected API feature access
is controlled by both the signed license feature list and the usual
authentication, tenant policies, and endpoint roles.

