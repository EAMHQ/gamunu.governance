ALTER TABLE audit_events
    ADD COLUMN event_type VARCHAR(64) NOT NULL DEFAULT 'GOVERNANCE_DECISION',
    ADD COLUMN hash_version SMALLINT NOT NULL DEFAULT 1,
    ADD COLUMN checkpoint_key_id VARCHAR(64) NOT NULL DEFAULT 'legacy-v1';

CREATE TABLE audit_chain_heads (
    tenant_id VARCHAR(64) PRIMARY KEY REFERENCES tenants(tenant_id),
    last_seq BIGINT NOT NULL,
    last_hash VARCHAR(64) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO audit_chain_heads (tenant_id, last_seq, last_hash)
SELECT DISTINCT ON (tenant_id) tenant_id, seq_num, entry_hash
FROM audit_events
ORDER BY tenant_id, seq_num DESC
ON CONFLICT (tenant_id) DO NOTHING;

INSERT INTO audit_chain_heads (tenant_id, last_seq, last_hash)
SELECT tenant_id, 0, '0000000000000000000000000000000000000000000000000000000000000000'
FROM tenants
ON CONFLICT (tenant_id) DO NOTHING;

CREATE OR REPLACE FUNCTION prevent_audit_truncate()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Gamunu Audit Violation: audit_events TRUNCATE is forbidden';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_audit_no_truncate
    BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION prevent_audit_truncate();
