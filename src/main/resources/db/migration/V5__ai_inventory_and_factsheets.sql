-- 1. Central AI Asset & Model Inventory per Tenant
CREATE TABLE ai_assets (
                           asset_id                UUID PRIMARY KEY,
                           tenant_id               VARCHAR(64) NOT NULL REFERENCES tenants(tenant_id),
                           model_identifier        VARCHAR(128) NOT NULL, -- e.g. 'gpt-4o-mini', 'claude-sonnet-4'
                           provider_name           VARCHAR(64) NOT NULL DEFAULT 'UNKNOWN',
                           business_owner_email    VARCHAR(255) NOT NULL DEFAULT 'unassigned@enterprise.local',
                           lifecycle_stage         VARCHAR(24) NOT NULL DEFAULT 'SHADOW_UNAPPROVED',
    -- Allowed stages: 'SHADOW_UNAPPROVED', 'DRAFT', 'STAGING', 'PRODUCTION', 'DEPRECATED'
                           risk_tier               VARCHAR(24) NOT NULL DEFAULT 'HIGH',
    -- Allowed tiers: 'LOW', 'MEDIUM', 'HIGH', 'UNACCEPTABLE'
                           intended_purpose        TEXT NOT NULL DEFAULT 'Auto-discovered from gateway traffic; pending owner review.',
                           total_requests          BIGINT NOT NULL DEFAULT 0,
                           pii_incidents           BIGINT NOT NULL DEFAULT 0,
                           avg_latency_ms          DOUBLE PRECISION NOT NULL DEFAULT 0.0,
                           approved_by_subject     VARCHAR(255),
                           discovered_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                           updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                           UNIQUE (tenant_id, model_identifier)
);

-- 2. Tenant-level toggle: enforce that only PRODUCTION-approved models can run
ALTER TABLE tenants
    ADD COLUMN enforce_approved_models BOOLEAN NOT NULL DEFAULT TRUE;

-- 3. Seed 'gpt-4o-mini' as an approved PRODUCTION asset for 'default-tenant'
INSERT INTO ai_assets (
    asset_id, tenant_id, model_identifier, provider_name, business_owner_email,
    lifecycle_stage, risk_tier, intended_purpose, approved_by_subject
) VALUES (
             '33333333-3333-3333-3333-333333333301',
             'default-tenant',
             'gpt-4o-mini',
             'OpenAI',
             'ai-platform@gamunu.io',
             'PRODUCTION',
             'LOW',
             'General enterprise productivity and summarization assistant.',
             'system-seed'
         ) ON CONFLICT DO NOTHING;