# Operations runbook

This runbook covers routine checks and the main audit/MCP recovery cases.
Adapt commands and escalation paths to the hosting environment. Do not put
production keys or customer records in tickets or shell history.

## Routine checks

1. Check `/actuator/health` and the health of PostgreSQL and mounted audit
   checkpoint storage.
2. Review gateway logs for audit persistence failures, `AUDIT_GAP`,
   checkpoint errors, and MCP `EXECUTION_UNKNOWN` outcomes.
3. Confirm that checkpoint storage is writable by the non-root gateway user
   and has enough capacity.
4. Periodically call the tenant audit verifier with a reviewer token for that
   tenant and confirm `intact: true`.
5. Test backup restoration in an isolated environment before relying on it.

## Back up and restore

PostgreSQL and the checkpoint directory form a recovery pair. Stop gateway
writes or use a platform-supported coordinated snapshot. Back up the entire
database, the complete `GAMUNU_AUDIT_CHECKPOINT_DIRECTORY`, the active key ID,
and historical public verification keys. Store private signing keys in the
approved secrets manager; do not store them beside ordinary database dumps.

To restore, stop every gateway replica, restore the matching database and
checkpoint directory, then restore the required key configuration. Start one
gateway instance, check health, and call
`GET /api/v1/audit/verify/{tenantId}` for each affected tenant. Require an
intact result before returning traffic. If verification fails, preserve the
state and escalate; do not rewrite or discard audit rows or checkpoint files.

## Rotate Ed25519 audit keys

1. Generate a new Ed25519 key pair using the organization's approved key
   generation process.
2. Store the private key securely and assign a new, unique
   `GAMUNU_AUDIT_SIGNING_KEY_ID`.
3. Set `GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64` and
   `GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64` to the new pair. Keep the old
   public key in `GAMUNU_AUDIT_VERIFICATION_KEYS` as a
   comma-separated `keyId=base64DER` entry.
4. Roll all gateway instances with the same active key and verification-key
   set. Preserve existing checkpoint files.
5. Verify tenant chains containing records from before and after the
   rotation. Keep historical public keys for as long as those records must
   remain verifiable.

Stop the rollout if startup self-checks or audit verification fail. Restore
the previous known-good configuration; never replace existing checkpoint
files.

## `AUDIT_GAP`

`AUDIT_GAP:completion_not_recorded` means an authorized request was recorded,
but a terminal completion was not recorded before its inflight lease expired.
It does not prove whether the upstream provider completed the request.

Capture the tenant, trace ID, timestamps, relevant sanitized logs, and audit
verification report. Check provider and application records for a matching
request, and review database/checkpoint health. Preserve the marker and
evidence; do not edit the chain or infer the provider result from the marker.

## `EXECUTION_UNKNOWN`

`EXECUTION_UNKNOWN` means the gateway could not confirm whether the MCP
server performed an approved action. Record the approval and trace IDs, then
ask the MCP service owner to check the remote execution history. Do not
resubmit or re-approve the action until its actual outcome is known. The
gateway does not automatically retry or reconcile an ambiguous MCP execution.

## Database outage

Governed requests wait for durable audit confirmation. If audit persistence
cannot be confirmed, requests can fail with HTTP 503; policy caches do not
provide a 24-hour database-outage serving guarantee. Restore database
connectivity, inspect audit-worker logs, and verify affected tenant chains
before declaring normal operation.
