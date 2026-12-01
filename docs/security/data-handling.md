# Data handling and privacy boundaries

This page describes the data the gateway inspects, forwards, and records. It
is a technical overview, not a privacy certification or a substitute for an
organization's data-protection review.

## Chat request and response data

- A chat request that passes governance checks is sent to the configured AI
  provider. That provider's own processing, logging, and retention terms
  apply.
- The gateway authenticates the caller separately from the provider. It sends
  the configured `GAMUNU_UPSTREAM_API_KEY` to the primary provider and does
  not forward the caller's OIDC `Authorization` token. A fallback provider
  uses its own configured key.
- Inbound inspection covers supported message content, tool-call, and
  function-call values. It blocks selected credential patterns and can
  redact selected SSNs, email addresses, and payment-card candidates when the
  tenant policy enables redaction.
- Successful OpenAI-compatible responses inspect supported text fields in
  `choices[].message` and streaming `choices[].delta`. Unknown response
  formats, unsupported fields, and patterns outside the finite detector set
  are not guaranteed to be inspected.

See [PII and secret detector coverage](pii-coverage.md) for the patterns,
behavior, and known gaps. Do not treat this feature as complete DLP.

## Audit and support data

The audit database records governance metadata, including tenant ID,
subject ID, trace ID, requested model, decision outcome, upstream status,
latency, risk tags, privacy mode, a SHA-256 digest, and chain/checkpoint
fields. The digest is derived from trace ID, model, and outcome; it is not a
prompt or response digest. Audit events do not store the chat prompt or
provider response.

Signed checkpoint files contain the tenant ID, sequence, timestamp, entry
hash, key ID, and signature. Treat the checkpoint directory as sensitive
operational data even though it does not contain prompts or the signing
private key.

The support bundle is a diagnostic archive, not a full data export. Review
its contents before sharing it. Application, database, identity-provider,
and AI-provider logs are controlled separately and may contain information
not present in the audit table or support bundle.

## Storage, retention, and operator responsibilities

- PostgreSQL stores tenant, policy, inventory, approval, compliance, and audit
  records. Protect it with access controls, encryption at rest where
  available, and organization-approved backup procedures.
- The gateway has no configurable audit-retention or automatic purge job.
  Audit rows are append-only and deletion breaks chain verification. Define
  retention and legal-hold requirements before deployment.
- The checkpoint directory, PostgreSQL database, and signing/verification
  keys are separate recovery dependencies. Back them up and restore them as a
  coordinated set. See the [audit guide](../audit/audit-integrity.md) and
  [operations runbook](../operations/operations-runbook.md).
- Configure application and provider log retention independently. Restrict
  support-bundle, log, database, and key access to authorized operators.
- Test redaction with representative non-production data and the exact
  provider response format before relying on it.
