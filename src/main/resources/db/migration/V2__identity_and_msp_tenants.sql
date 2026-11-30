-- Upgrade tenants table for Hard Business Tenant Enforcement & MSP multi-tenancy
ALTER TABLE tenants
    ADD COLUMN msp_parent_id            VARCHAR(64),
    ADD COLUMN block_consumer_accounts  BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN allowed_departments      TEXT NOT NULL DEFAULT 'ENGINEERING,FINANCE,LEGAL,OPERATIONS,HR',
    ADD COLUMN psa_webhook_url          VARCHAR(512);

-- Upgrade policies with ABAC clearance & agent-surface controls
ALTER TABLE governance_policies
    ADD COLUMN required_clearance       VARCHAR(32) NOT NULL DEFAULT 'INTERNAL', -- PUBLIC, INTERNAL, CONFIDENTIAL, RESTRICTED
    ADD COLUMN allow_autonomous_agents  BOOLEAN NOT NULL DEFAULT TRUE;

-- Update default evaluation tenant so local tests work immediately
UPDATE tenants
SET allowed_email_domain = 'gamunu.io',
    block_consumer_accounts = TRUE
WHERE tenant_id = 'default-tenant';