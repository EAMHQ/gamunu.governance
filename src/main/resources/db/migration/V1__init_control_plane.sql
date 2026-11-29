-- 1. Multi-Tenant & MSP Organization Registry
CREATE TABLE tenants (
                         tenant_id           VARCHAR(64) PRIMARY KEY,
                         display_name        VARCHAR(255) NOT NULL,
                         allowed_email_domain VARCHAR(255) NOT NULL, -- Used in Step 3 to hard-block personal accounts
                         tier                VARCHAR(32) NOT NULL DEFAULT 'ENTERPRISE',
                         active              BOOLEAN NOT NULL DEFAULT TRUE,
                         created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 2. Declarative Governance Policies + Remote Chatbot Control
CREATE TABLE governance_policies (
                                     policy_id           UUID PRIMARY KEY,
                                     tenant_id           VARCHAR(64) NOT NULL REFERENCES tenants(tenant_id),
                                     policy_name         VARCHAR(128) NOT NULL,
                                     route_pattern       VARCHAR(128) NOT NULL DEFAULT '*', -- e.g. 'gpt-4*', 'finance-bot', '*'
                                     failure_mode        VARCHAR(16) NOT NULL DEFAULT 'FAIL_CLOSED', -- 'FAIL_OPEN' or 'FAIL_CLOSED'
                                     chatbot_state       VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',      -- 'ACTIVE', 'THROTTLED', 'REROUTE', 'KILLED'
                                     reroute_model       VARCHAR(128),                               -- Target fallback model if state = 'REROUTE'
                                     max_rpm_per_user    INT NOT NULL DEFAULT 60,
                                     redact_pii          BOOLEAN NOT NULL DEFAULT TRUE,
                                     policy_version      INT NOT NULL DEFAULT 1,
                                     updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                     UNIQUE (tenant_id, policy_name)
);

CREATE INDEX idx_policies_tenant ON governance_policies(tenant_id);

-- 3. Seed Default Local Evaluation Tenant & Policy so Guided Setup works out-of-the-box
INSERT INTO tenants (tenant_id, display_name, allowed_email_domain, tier)
VALUES ('default-tenant', 'Gamunu Local Evaluation Org', 'gamunu.io', 'ENTERPRISE')
    ON CONFLICT (tenant_id) DO NOTHING;

INSERT INTO governance_policies (
    policy_id, tenant_id, policy_name, route_pattern, failure_mode, chatbot_state, redact_pii
) VALUES (
             '11111111-1111-1111-1111-111111111111',
             'default-tenant',
             'default-enterprise-guardrail',
             '*',
             'FAIL_OPEN',
             'ACTIVE',
             TRUE
         ) ON CONFLICT DO NOTHING;