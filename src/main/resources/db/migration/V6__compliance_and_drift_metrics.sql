-- 1. Rolling Behavioral Baselines per Tenant & Model
CREATE TABLE telemetry_baselines (
                                     tenant_id               VARCHAR(64) NOT NULL REFERENCES tenants(tenant_id),
                                     model_identifier        VARCHAR(128) NOT NULL,
                                     baseline_latency_ms     DOUBLE PRECISION NOT NULL DEFAULT 800.0,
                                     baseline_refusal_rate   DOUBLE PRECISION NOT NULL DEFAULT 0.05,
                                     baseline_response_chars DOUBLE PRECISION NOT NULL DEFAULT 450.0,
                                     sample_count            BIGINT NOT NULL DEFAULT 0,
                                     updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                     PRIMARY KEY (tenant_id, model_identifier)
);

-- 2. Triggered Drift & Fairness Alerts Queue
CREATE TABLE drift_and_bias_alerts (
                                       alert_id                UUID PRIMARY KEY,
                                       tenant_id               VARCHAR(64) NOT NULL REFERENCES tenants(tenant_id),
                                       model_identifier        VARCHAR(128) NOT NULL,
                                       alert_type              VARCHAR(32) NOT NULL, -- 'LATENCY_DRIFT', 'REFUSAL_SPIKE', 'FAIRNESS_BIAS_MARKER'
                                       severity                VARCHAR(16) NOT NULL DEFAULT 'HIGH', -- 'MEDIUM', 'HIGH', 'CRITICAL'
                                       observed_value          DOUBLE PRECISION NOT NULL,
                                       baseline_value          DOUBLE PRECISION NOT NULL,
                                       details                 TEXT NOT NULL,
                                       acknowledged            BOOLEAN NOT NULL DEFAULT FALSE,
                                       created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_drift_alerts_tenant ON drift_and_bias_alerts(tenant_id, acknowledged, created_at DESC);

-- 3. Seed an initial baseline for 'gpt-4o-mini' on 'default-tenant'
INSERT INTO telemetry_baselines (
    tenant_id, model_identifier, baseline_latency_ms, baseline_refusal_rate, baseline_response_chars, sample_count
) VALUES (
             'default-tenant', 'gpt-4o-mini', 800.0, 0.05, 450.0, 100
         ) ON CONFLICT DO NOTHING;