# Product limitations and operating boundaries

This page describes what the current gamunu.governance release does not
guarantee. Read it before using the gateway to protect production data or
making security, availability, or compliance claims.

## Availability and recovery

- **A database outage can stop chat traffic.** Each governed request waits for
  durable audit confirmation. If the gateway cannot persist the audit event,
  it may return HTTP 503. The policy cache does not provide a 24-hour
  database-outage serving guarantee.
- **Local caches and counters are per JVM.** Rate counters, several governance
  caches, and monitoring windows are not shared across replicas. Do not treat
  these as globally coordinated quotas or baselines.
- **Fallback is limited.** A configured alternate provider is tried after a
  primary network failure, HTTP 429, or HTTP 5xx. It needs a distinct
  credential. The gateway does not translate provider-specific response
  formats.
- **Audit markers need review.** If an accepted request has no recorded
  completion, the gateway may later append an `AUDIT_GAP` event. This marker
  means the final outcome was not recorded; it does not prove whether the
  upstream operation completed.

## Data inspection and redaction

- Redaction uses finite patterns; it is not a general-purpose DLP classifier
  and cannot detect every secret, personal identifier, or sensitive fact.
- Standard non-streaming OpenAI-compatible responses inspect supported text
  fields including message `content`, `text`, `refusal`, and tool-call
  `arguments`. Unknown provider response formats and unrecognized patterns
  may pass through.
- Streaming redaction uses a bounded sliding window to handle patterns split
  between chunks. Test the exact upstream format and the customer’s policy
  before relying on output redaction.
- Audit records are metadata and digests, not a complete record of prompts or
  provider responses. They cannot be used to reconstruct an AI conversation.

## Governance, licensing, and compliance

- There is no self-service tenant provisioning API. A deployment operator
  must create and configure tenant, policy, and approved model records using
  the documented installation procedure.
- `THROTTLED` is a legacy chatbot state and does not lower the configured RPM
  limit. Rate counters are local to each JVM.
- The `SIDECAR` setting does not enable a separate sidecar runtime.
- The offline license gates selected feature APIs only. Seat, tenant-count,
  deployment-mode, and licensed RPM claims are not enforced limits.
- Inventory factsheets and compliance posture/risk reports are indicators
  only. They are not a certification, legal opinion, or proof of conformance
  with EU AI Act, ISO/IEC 42001, NIST AI RMF, SOC 2, HIPAA, GDPR, or other
  requirements.
- A human-approved MCP action is submitted once, but the remote server may
  have performed it even if the gateway cannot confirm the response. Such a
  result can be `EXECUTION_UNKNOWN`; do not retry until the remote system has
  been checked.

## Deployment and verification

- The gateway does not replace an OIDC provider, TLS ingress, secrets manager,
  database backup, upstream provider controls, or MCP server authorization.
- Audit verification requires the matching trusted public verification keys
  and the external checkpoint directory. Back up these independently of the
  PostgreSQL data and test restoration.
- Cosign verification applies to releases published and signed by the
  Enterprise Agent Management release workflow. Obtain the expected image
  digest and signing identity from the release owner; do not infer them.
- Do not assume multi-replica failure behavior, performance overhead, or
  recovery time from local tests. Measure these in a representative
  environment before making a service-level commitment.

For installation and configuration, see the
[Docker Hub installation guide](./docker-hub-installation.md), the
[configuration guide](./configuration-guide.md), and the
[feature-to-API guide](./feature-api-guide.md).
