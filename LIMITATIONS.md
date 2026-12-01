# Limitations

**Beta. Not independently audited. Not a compliance certification.**

gamunu.governance is a self-hosted gateway foundation. It does not replace an
identity provider, provider-side controls, MCP server authorization,
customer-owned monitoring, backups, or incident response.

## Security and data handling

- Prompt inspection uses a finite set of patterns, not a general-purpose DLP
  classifier. The personal-account guard uses configured tenant email-domain
  checks; it is not a complete detector for consumer identities or tenants.
- Non-streaming standard chat responses redact selected patterns in message
  `content`, `text`, `refusal`, and tool-call `arguments`. Streaming responses
  redact selected patterns in supported text fields, including patterns split
  across chunks. Unsupported provider response shapes and sensitive values
  outside the supported detectors may pass through.
- MCP argument checks use configured schemas and selected risky-pattern
  checks. They are not a sandbox and do not prove that a remote MCP server is
  safe.
- Audit checkpoint files are written create-only, but ordinary filesystem
  storage is not WORM storage. Protect and back up the checkpoint directory
  separately from PostgreSQL.
- An MCP result marked `EXECUTION_UNKNOWN` requires manual reconciliation
  with the remote MCP server. Do not retry it automatically.

## Availability and scale

- Governed requests wait for durable audit confirmation. A PostgreSQL or audit
  persistence outage can cause requests to return HTTP 503; there is no
  verified 24-hour database-outage survival guarantee.
- Several policy/inventory caches, rate counters, circuit-breaker state, and
  telemetry windows are per JVM. They are not distributed across replicas.
- `THROTTLED` does not lower the configured RPM. The `SIDECAR` setting does
  not select a separate runtime.
- Provider fallback is limited to network failures, HTTP 429, and HTTP 5xx,
  requires a separate credential, and does not translate provider formats.

## Product and compliance boundaries

- There is no self-service tenant provisioning API. Operators configure
  tenant, policy, and approved model records.
- License feature claims gate selected APIs, but seat, tenant-count,
  deployment-mode, and licensed RPM limits are not enforced. In an
  open-source build, license verification and feature checks are visible
  source code and can be changed by a downstream user.
- Compliance posture, risk-register, inventory factsheets, and alert outputs
  are evidence summaries and operational indicators. They are not legal
  advice, independent assurance, or certification against EU AI Act,
  ISO/IEC 42001, NIST AI RMF, SOC 2, HIPAA, GDPR, or other requirements.
- No published performance, availability, or two-replica chaos result is
  available. Measure these in a representative deployment before making
  service-level claims.

See the detailed customer
[limitations and operating boundaries](docs/external/limitations.md) and
[PII coverage matrix](docs/security/pii-coverage.md).
