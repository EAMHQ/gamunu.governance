CREATE TABLE audit_inflight_requests (
    tenant_id VARCHAR(64) NOT NULL REFERENCES tenants(tenant_id),
    trace_id VARCHAR(128) NOT NULL,
    owner_id VARCHAR(36) NOT NULL,
    lease_expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, trace_id)
);

CREATE INDEX idx_audit_inflight_expiration
    ON audit_inflight_requests (lease_expires_at);
