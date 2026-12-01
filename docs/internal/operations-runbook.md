# Operations runbook

Internal EAM operations document. This is not customer handover material.
Adapt each step to the approved database, secrets manager, storage, and
incident-management procedures for the deployment.

## Operating rules

- Keep PostgreSQL, the audit checkpoint directory, signing key material, and
  verification-key history protected and backed up independently.
- Do not promise that cached policy state keeps chat available during a
  PostgreSQL outage. Governed requests wait for durable audit confirmation and
  can fail with HTTP 503.
- Do not delete, edit, or replace audit rows or checkpoint files to make a
  verification succeed.
- Do not retry an MCP action whose outcome is `EXECUTION_UNKNOWN` until the
  remote MCP system has been checked.
- Record the deployment image digest, release signature identity, database
  migration level, active audit key ID, and checkpoint-storage location in
  the protected change record.

## Routine health checks

1. Check `/actuator/health` and the gateway/PostgreSQL container or pod state.
2. Review gateway logs for database connectivity, audit append failures,
   `AUDIT_GAP`, checkpoint read/write, and MCP `EXECUTION_UNKNOWN` errors.
3. Confirm the audit checkpoint storage is mounted, writable by the runtime
   user, and has adequate capacity.
4. Periodically run the tenant audit verifier with an authorized reviewer
   identity. It checks the hash chain, signatures, and external checkpoints.
5. Test backups by restoring to an isolated environment and running audit
   verification before declaring the backup usable.

## PostgreSQL and checkpoint backup

Use the platform's approved backup tooling. A logical PostgreSQL backup can
be made with `pg_dump`; adapt credentials and destination to the organization
secret manager. Run these commands from the deployment folder containing
`compose.yaml`:

```powershell
docker compose exec -T postgres sh -lc 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc -f /tmp/gamunu-db.dump'
docker compose cp postgres:/tmp/gamunu-db.dump .\gamunu-db.dump
docker compose exec -T postgres rm -f /tmp/gamunu-db.dump
```

Protect `gamunu-db.dump` as sensitive data and move it to the approved backup
destination.

Back up the complete directory configured by
`GAMUNU_AUDIT_CHECKPOINT_DIRECTORY` separately. Preserve file contents and
names exactly. Also escrow the active signing private key and every public
verification key needed for historical checkpoints in the approved key
management system; never place private keys beside ordinary application
backups.

For the simplest consistent recovery point, stop gateway writes before
capturing the database and checkpoint directory. If the platform uses
online/continuous backups, validate consistency with an isolated restore and
the audit verifier before relying on them.

## Restore procedure

1. Declare maintenance and stop or isolate all gateway replicas so no new
   audit writes occur.
2. Restore the PostgreSQL backup into the intended database using the
   platform-approved restore process.
3. Restore the checkpoint directory from the matching recovery point. Do not
   merge it with an unrelated deployment's directory.
4. Restore the exact active signing key, key ID, and historical verification
   key configuration. The active public key must match the private key.
5. Start one gateway instance and check its health and logs. A key mismatch or
   missing checkpoint directory should be treated as a failed restore.
6. Run `/api/v1/audit/verify/{tenantId}` for each affected tenant using a
   reviewer token for that same tenant. Require `intact: true` before
   returning the deployment to service.
7. If verification fails, keep traffic stopped, preserve the restored state,
   and escalate as an audit-integrity incident. Do not rewrite the chain or
   silently discard mismatched checkpoints.

## Ed25519 audit-key rotation

Rotation is a coordinated maintenance change. Keep the prior public key
available for historical verification.

1. Generate a new Ed25519 key pair using the approved secure key-generation
   process. Store the private key in the secrets manager and the public key in
   the verification-key record.
2. Assign a new unique `GAMUNU_AUDIT_SIGNING_KEY_ID`; do not reuse an old ID
   for different key material.
3. Update `GAMUNU_AUDIT_SIGNING_PRIVATE_KEY_B64` and
   `GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64` together. Configure
   `GAMUNU_AUDIT_VERIFICATION_KEYS` with the old `keyId=base64DER` entries
   needed for historical records. Separate entries with commas.
4. Roll all gateway instances in a controlled maintenance window so they use
   the same active key and verification-key set. Preserve the checkpoint
   directory; its existing signed files are immutable.
5. Confirm startup succeeds, then run audit verification over records signed
   before and after the rotation. Retain the old public key until retention
   requirements no longer require verifying its checkpoints.

If any verification fails, stop the rollout and restore the prior known-good
configuration; do not delete or regenerate existing checkpoints.

## `AUDIT_GAP` response

`AUDIT_GAP:completion_not_recorded` means the gateway recorded an authorized
request but did not record its terminal completion before the inflight lease
expired. It does not show whether the upstream operation completed.

1. Capture the tenant, trace ID, timestamp, gateway logs, and the complete
   audit verifier report.
2. Check the upstream provider's request logs using the trace/correlation
   metadata available to that provider and correlate with application logs.
3. Check database and checkpoint-storage health for the period. Run audit
   verification for the tenant before further remediation.
4. Preserve evidence and escalate if the chain is not intact. Do not infer a
   successful or failed provider response from the marker alone.
5. Record the resolved provider outcome in the incident record. The marker is
   an immutable audit event; do not edit it.

## `EXECUTION_UNKNOWN` response

An approval decision may return `EXECUTION_UNKNOWN` when a network error,
timeout, or audit persistence failure prevents the gateway from confirming
whether the MCP server performed the saved action.

1. Record the approval ID, tenant, trace ID, tool name, and gateway response.
2. Do not approve or submit the same action again.
3. Check the approval row and gateway logs, then ask the MCP service owner to
   inspect the remote server's execution history using the available request
   identifiers.
4. If the action ran, coordinate any required business compensation with the
   system owner. If it did not run, follow the approved manual recovery
   process; do not assume the gateway has an automatic retry or reconciliation
   endpoint.
5. Preserve the original approval/audit records and document the confirmed
   outcome in the incident record.

## PostgreSQL outage

If PostgreSQL is unavailable, expect governed requests to fail closed when
their audit append cannot be confirmed. Restore database connectivity, check
the gateway and audit worker logs, then run the audit verifier before
resuming normal traffic. There is no verified 24-hour outage-survival
guarantee.
