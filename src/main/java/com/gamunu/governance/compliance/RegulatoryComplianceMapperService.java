// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.compliance;

import com.gamunu.governance.audit.AuditChainVerifier;
import com.gamunu.governance.audit.AuditChainVerifier.VerificationReport;
import com.gamunu.governance.inventory.AiInventoryService;
import com.gamunu.governance.inventory.AiInventoryService.LifecycleStage;
import com.gamunu.governance.inventory.AiInventoryService.RegisteredAsset;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

@Service
public class RegulatoryComplianceMapperService {

    public record ControlEvidence(
            String framework,
            String controlId,
            String controlTitle,
            String status, // PASS, ATTENTION_REQUIRED
            String liveEvidenceSummary
    ) {}

    public record AssetRiskAssessment(
            String modelIdentifier,
            String provider,
            String lifecycleStage,
            String declaredRiskTier,
            String dynamicOperationalRisk,
            long unacknowledgedAlerts,
            List<String> riskFactors
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final AuditChainVerifier auditVerifier;
    private final AiInventoryService inventoryService;

    public RegulatoryComplianceMapperService(
            JdbcTemplate jdbcTemplate,
            AuditChainVerifier auditVerifier,
            AiInventoryService inventoryService
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.auditVerifier = auditVerifier;
        this.inventoryService = inventoryService;
    }

    public Map<String, Object> generateCompliancePosture(String tenantId) {
        Map<String, Object> tenantRow = jdbcTemplate.queryForMap("""
                SELECT block_consumer_accounts, enforce_approved_models, audit_logging_mode
                FROM tenants
                WHERE tenant_id = ?
                """, tenantId);

        boolean consumerBlocked = Boolean.TRUE.equals(tenantRow.get("block_consumer_accounts"));
        boolean modelsEnforced = Boolean.TRUE.equals(tenantRow.get("enforce_approved_models"));
        String loggingMode = String.valueOf(tenantRow.get("audit_logging_mode"));

        Integer piiPolicies = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM governance_policies WHERE tenant_id = ? AND redact_pii = TRUE",
                Integer.class, tenantId);
        Integer hitlTools = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM mcp_tool_policies WHERE tenant_id = ? AND requires_human_approval = TRUE",
                Integer.class, tenantId);
        Integer openAlerts = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM drift_and_bias_alerts WHERE tenant_id = ? AND acknowledged = FALSE",
                Integer.class, tenantId);

        VerificationReport chainReport = auditVerifier.verifyTenantChainForReport(tenantId);
        List<RegisteredAsset> assets = inventoryService.listTenantAssets(tenantId);
        long shadowModels = assets.stream()
                .filter(a -> a.lifecycleStage() == LifecycleStage.SHADOW_UNAPPROVED)
                .count();

        List<ControlEvidence> controls = List.of(
                new ControlEvidence(
                        "EU AI Act", "Art. 12 & Art. 19", "Automatic Tamper-Evident Record-Keeping",
                        chainReport.intact() ? "PASS" : "ATTENTION_REQUIRED",
                        "SHA-256 hash chain intact=" + chainReport.intact() + " (" + chainReport.recordsVerified() + " verified records, mode=" + loggingMode + ")"
                ),
                new ControlEvidence(
                        "EU AI Act", "Art. 14", "Human Oversight for Autonomous Agents",
                        (hitlTools != null && hitlTools > 0) ? "PASS" : "ATTENTION_REQUIRED",
                        (hitlTools != null ? hitlTools : 0) + " high-risk MCP agent tools gated behind Human-in-the-Loop approval"
                ),
                new ControlEvidence(
                        "EU AI Act / NIST AI RMF", "Art. 72 / MEASURE 2.6", "Post-Market Drift & Fairness Monitoring",
                        (openAlerts == null || openAlerts == 0) ? "PASS" : "ATTENTION_REQUIRED",
                        (openAlerts != null ? openAlerts : 0) + " unacknowledged drift/fairness alerts active"
                ),
                new ControlEvidence(
                        "ISO/IEC 42001", "Clause 6.1 & 8.2", "AI Asset Inventory & Lifecycle Gate",
                        (modelsEnforced && shadowModels == 0) ? "PASS" : "ATTENTION_REQUIRED",
                        "enforce_approved_models=" + modelsEnforced + ", registered_assets=" + assets.size() + ", shadow_unapproved=" + shadowModels
                ),
                new ControlEvidence(
                        "SOC 2 Type II / HIPAA", "CC6.1 & Privacy", "Enterprise SSO Boundary & Streaming PII Redaction",
                        (consumerBlocked && piiPolicies != null && piiPolicies > 0) ? "PASS" : "ATTENTION_REQUIRED",
                        "block_consumer_accounts=" + consumerBlocked + ", active_dlp_policies=" + (piiPolicies != null ? piiPolicies : 0)
                )
        );

        long passed = controls.stream().filter(c -> "PASS".equals(c.status())).count();
        int readinessPercent = (int) Math.round((passed * 100.0) / controls.size());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("generatedAt", Instant.now().toString());
        report.put("tenantId", tenantId);
        report.put("assessmentType", "OPERATIONAL_READINESS_INDICATOR");
        report.put("disclaimer",
                "Heuristic implementation and configuration checks only; not an audit, legal opinion, or certification.");
        report.put("overallReadinessScorePercent", readinessPercent);
        report.put("controlsPassed", passed + " / " + controls.size());
        report.put("frameworkMappings", controls);
        return report;
    }

    public List<AssetRiskAssessment> evaluateDynamicRiskRegister(String tenantId) {
        List<RegisteredAsset> assets = inventoryService.listTenantAssets(tenantId);
        List<AssetRiskAssessment> register = new ArrayList<>();

        for (RegisteredAsset asset : assets) {
            Integer openAlerts = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM drift_and_bias_alerts
                    WHERE tenant_id = ? AND LOWER(model_identifier) = LOWER(?) AND acknowledged = FALSE
                    """, Integer.class, tenantId, asset.modelIdentifier());
            long alertCount = openAlerts != null ? openAlerts : 0L;

            List<String> factors = new ArrayList<>();
            if (asset.lifecycleStage() == LifecycleStage.SHADOW_UNAPPROVED) {
                factors.add("Unapproved shadow AI model pending owner review");
            }
            if (asset.businessOwnerEmail().endsWith(".local")) {
                factors.add("No verified corporate business owner assigned");
            }
            if (alertCount > 0) {
                factors.add(alertCount + " unacknowledged drift/fairness alert(s)");
            }
            if (asset.piiIncidents() > 0) {
                factors.add(asset.piiIncidents() + " PII redaction trigger(s) observed");
            }

            String dynamicRisk = "LOW";
            if (asset.lifecycleStage() == LifecycleStage.SHADOW_UNAPPROVED || alertCount >= 2) {
                dynamicRisk = "CRITICAL";
            } else if (alertCount == 1 || "HIGH".equalsIgnoreCase(asset.riskTier()) || !factors.isEmpty()) {
                dynamicRisk = "HIGH";
            } else if ("MEDIUM".equalsIgnoreCase(asset.riskTier())) {
                dynamicRisk = "MEDIUM";
            }

            register.add(new AssetRiskAssessment(
                    asset.modelIdentifier(),
                    asset.providerName(),
                    asset.lifecycleStage().name(),
                    asset.riskTier(),
                    dynamicRisk,
                    alertCount,
                    factors.isEmpty() ? List.of("All governance & telemetry checks nominal") : factors
            ));
        }

        return register;
    }
}