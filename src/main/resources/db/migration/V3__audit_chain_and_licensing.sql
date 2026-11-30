-- 1. Add privacy-safe logging mode to tenants
ALTER TABLE tenants
    ADD COLUMN audit_logging_mode VARCHAR(24) NOT NULL DEFAULT 'REDACTED_CONTENT';
-- Allowed values: 'METADATA_ONLY', 'REDACTED_CONTENT', 'ENCRYPTED_FULL'

-- 2. Tamper-Evident Hash-Chained Audit Log
CREATE TABLE audit_events (
                              audit_id            UUID PRIMARY KEY,
                              tenant_id           VARCHAR(64) NOT NULL,
                              seq_num             BIGINT NOT NULL,
                              occurred_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                              trace_id            VARCHAR(64) NOT NULL,
                              subject_id          VARCHAR(255) NOT NULL,
                              model               VARCHAR(128) NOT NULL,
                              upstream_status     INT NOT NULL,
                              latency_ms          BIGINT NOT NULL,
                              outcome             VARCHAR(128) NOT NULL,
                              risk_tags           VARCHAR(255) NOT NULL DEFAULT 'NONE',
                              privacy_mode        VARCHAR(24) NOT NULL,
                              payload_digest      VARCHAR(64) NOT NULL,
                              prev_hash           VARCHAR(64) NOT NULL,
                              entry_hash          VARCHAR(64) NOT NULL,
                              checkpoint_sig      TEXT, -- Populated every 100 events with Ed25519 signature
                              UNIQUE (tenant_id, seq_num)
);

CREATE INDEX idx_audit_tenant_seq ON audit_events(tenant_id, seq_num DESC);

-- 3. Database-level immutability guard: forbids UPDATE or DELETE on audit rows
CREATE OR REPLACE FUNCTION prevent_audit_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Gamunu Audit Violation: audit_events is strictly append-only (% blocked)', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_immutable
    BEFORE UPDATE OR DELETE ON audit_events
FOR EACH ROW EXECUTE FUNCTION prevent_audit_mutation();

-- 4. Offline License Revocation List (CRL)
CREATE TABLE license_revocations (
                                     license_id          VARCHAR(64) PRIMARY KEY,
                                     revoked_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                     reason              VARCHAR(255) NOT NULL
);