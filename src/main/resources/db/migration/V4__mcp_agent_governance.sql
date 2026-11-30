-- 1. Per-Tenant MCP Server & Tool Governance Registry
CREATE TABLE mcp_tool_policies (
                                   policy_id               UUID PRIMARY KEY,
                                   tenant_id               VARCHAR(64) NOT NULL REFERENCES tenants(tenant_id),
                                   mcp_server_name         VARCHAR(128) NOT NULL, -- e.g. 'crm-server', 'finance-mcp'
                                   tool_name               VARCHAR(128) NOT NULL, -- e.g. 'get_customer', 'refund_payment', '*'
                                   risk_tier               VARCHAR(24) NOT NULL DEFAULT 'READ_ONLY', -- READ_ONLY, WRITE_DATA, PRIVILEGED_EXEC
                                   allowed                 BOOLEAN NOT NULL DEFAULT TRUE,
                                   requires_human_approval BOOLEAN NOT NULL DEFAULT FALSE,
                                   min_clearance           VARCHAR(32) NOT NULL DEFAULT 'INTERNAL',
                                   UNIQUE (tenant_id, mcp_server_name, tool_name)
);

-- 2. Human-in-the-Loop (HITL) Pending Agent Action Queue
CREATE TABLE agent_action_approvals (
                                        approval_id             UUID PRIMARY KEY,
                                        tenant_id               VARCHAR(64) NOT NULL,
                                        trace_id                VARCHAR(64) NOT NULL,
                                        requested_by_subject    VARCHAR(255) NOT NULL,
                                        mcp_server_name         VARCHAR(128) NOT NULL,
                                        tool_name               VARCHAR(128) NOT NULL,
                                        arguments_json          TEXT NOT NULL,
                                        status                  VARCHAR(24) NOT NULL DEFAULT 'PENDING', -- PENDING, APPROVED, REJECTED
                                        reviewed_by_subject     VARCHAR(255),
                                        created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                        reviewed_at             TIMESTAMPTZ
);

-- 3. Seed 3 realistic MCP tool policies for 'default-tenant' so you can test immediately!
INSERT INTO mcp_tool_policies (policy_id, tenant_id, mcp_server_name, tool_name, risk_tier, allowed, requires_human_approval, min_clearance)
VALUES
    ('22222222-2222-2222-2222-222222222201', 'default-tenant', 'crm-mcp', 'get_customer_profile', 'READ_ONLY', TRUE, FALSE, 'INTERNAL'),
    ('22222222-2222-2222-2222-222222222202', 'default-tenant', 'finance-mcp', 'issue_customer_refund', 'WRITE_DATA', TRUE, TRUE, 'CONFIDENTIAL'),
    ('22222222-2222-2222-2222-222222222203', 'default-tenant', 'db-mcp', 'execute_raw_sql', 'PRIVILEGED_EXEC', FALSE, TRUE, 'RESTRICTED')
    ON CONFLICT DO NOTHING;