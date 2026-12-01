# Audit integrity and verification

The gateway writes tenant-scoped governance metadata to PostgreSQL and chains
audit rows with SHA-256 hashes. Periodic chain checkpoints are signed with an
Ed25519 key and written to a separate filesystem anchor. These controls
provide tamper evidence; they do not prevent a sufficiently privileged
operator from changing both the database and its external anchor.

## What an audit row contains

Rows include the tenant, sequence number, timestamp, trace ID, subject ID,
requested model, event type, upstream status, latency, outcome, risk tags,
privacy mode, digest, previous hash, entry hash, hash version, and optional
checkpoint signature/key ID. The digest is calculated from the trace ID,
requested model, and outcome. Prompts and provider responses are not stored in
the audit row.

The database prevents ordinary `UPDATE`, `DELETE`, and `TRUNCATE` operations
on the audit table. This is not a protection against database administrators
who can change schema, disable triggers, or replace backups.

## Checkpoints and keys

The first record and every hundredth sequence are signed, and a batch may also
produce a signed checkpoint at its end. Checkpoint files are stored under
`GAMUNU_AUDIT_CHECKPOINT_DIRECTORY`, which must be on persistent storage
independent of PostgreSQL. Each file contains a signed checkpoint and is
created without replacing an existing file.

Outside the development profile, startup requires a stable Ed25519 signing
key, a matching trusted public verification key, and a configured checkpoint
directory. Keep the private key in a secrets manager or hardware-backed key
store where supported. Preserve the active key ID and all historical public
verification keys needed to validate earlier checkpoints.

The filesystem anchor is not a distributed checkpoint service. For multiple
replicas, choose and test storage that provides the required shared,
durable, and consistent access. Multi-replica failure behavior has not been
independently certified.

## Verify a tenant chain

An authenticated governance reviewer can call:

```http
GET /api/v1/audit/verify/{tenantId}
Authorization: Bearer <reviewer-access-token>
```

The token's tenant must match `{tenantId}`. A successful response includes
`intact: true` and the number of records verified. A failed result identifies
the first sequence that could not be verified and provides a reason, such as
a sequence gap, hash mismatch, invalid signature, or missing external
checkpoint. HTTP 401 means the caller is unauthenticated; HTTP 403 means the
caller lacks reviewer authority or requests another tenant.

Verification needs PostgreSQL, the corresponding checkpoint files, and
trusted public keys. Do not use the report as proof that records were never
altered if the database, checkpoint storage, and signing keys shared the same
administrative trust boundary.

## Backup and recovery

Stop or quiesce gateway writes before taking a coordinated recovery point.
Back up:

1. PostgreSQL data, including audit rows and chain heads.
2. The complete `GAMUNU_AUDIT_CHECKPOINT_DIRECTORY`.
3. The active signing private key, its key ID, and trusted public
   verification keys, through the organization's protected key-management
   process.

Restore the matching database and checkpoint directory together, restore
trusted keys, start the gateway, and verify affected tenant chains before
returning traffic. Never edit audit rows or checkpoint files to make
verification pass. Detailed recovery and incident handling are in the
[operations runbook](../operations/operations-runbook.md).
