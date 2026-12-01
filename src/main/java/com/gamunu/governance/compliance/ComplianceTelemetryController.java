// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.compliance;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.licensing.OfflineLicenseManager;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/compliance")
public class ComplianceTelemetryController {

    private final JdbcTemplate jdbcTemplate;
    private final VerifiedCallerIdentity callerIdentity;
    private final FairnessAndDriftMonitorService monitorService;
    private final OfflineLicenseManager licenseManager;

    public ComplianceTelemetryController(
            JdbcTemplate jdbcTemplate,
            VerifiedCallerIdentity callerIdentity,
            FairnessAndDriftMonitorService monitorService,
            OfflineLicenseManager licenseManager
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.callerIdentity = callerIdentity;
        this.monitorService = monitorService;
        this.licenseManager = licenseManager;
    }

    @GetMapping("/alerts")
    public ResponseEntity<List<Map<String, Object>>> listTenantAlerts() {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        if (!driftFeatureEnabled()) return ResponseEntity.status(403).build();

        List<Map<String, Object>> alerts = jdbcTemplate.queryForList("""
                SELECT alert_id::text, model_identifier, alert_type, severity,
                       observed_value, baseline_value, details, acknowledged, created_at
                FROM drift_and_bias_alerts
                WHERE tenant_id = ?
                ORDER BY created_at DESC
                LIMIT 50
                """, caller.get().tenantId());

        return ResponseEntity.ok(alerts);
    }

    @PostMapping("/alerts/{alertId}/acknowledge")
    public ResponseEntity<?> acknowledgeAlert(@PathVariable String alertId) {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        if (!driftFeatureEnabled()) return ResponseEntity.status(403).build();
        if (!callerIdentity.hasGovernanceReviewAuthority()) {
            return ResponseEntity.status(403).body(Map.of("error", "Governance reviewer authority is required"));
        }

        int updated = jdbcTemplate.update("""
                UPDATE drift_and_bias_alerts
                SET acknowledged = TRUE
                WHERE alert_id = ?::uuid AND tenant_id = ?
                """, alertId, caller.get().tenantId());

        if (updated == 0) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of("alertId", alertId, "acknowledged", true));
    }

    public record TelemetrySampleRequest(
            String modelIdentifier,
            long latencyMs,
            String outcome,
            String sampleText
    ) {}

    @PostMapping("/telemetry/evaluate")
    public ResponseEntity<?> submitAndEvaluateSample(@RequestBody TelemetrySampleRequest req) {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        if (!driftFeatureEnabled()) return ResponseEntity.status(403).build();
        if (!callerIdentity.hasTelemetryIngestAuthority()) {
            return ResponseEntity.status(403).body(Map.of("error", "Trusted telemetry-ingestor authority is required"));
        }
        if (req == null || req.latencyMs() < 0
                || (req.modelIdentifier() != null && req.modelIdentifier().isBlank())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "A valid model identifier and non-negative latency are required"));
        }

        monitorService.recordObservation(
                caller.get().tenantId(),
                req.modelIdentifier() != null ? req.modelIdentifier() : "gpt-4o-mini",
                req.latencyMs(),
                req.outcome() != null ? req.outcome() : "SUCCESS",
                req.sampleText()
        );
        monitorService.evaluateDriftAndFairnessWindows();

        return ResponseEntity.ok(Map.of(
                "status", "EVALUATED",
                "tenantId", caller.get().tenantId()
        ));
    }

    private boolean driftFeatureEnabled() {
        return licenseManager.isFeatureEnabled("DRIFT_AND_BIAS_MONITOR");
    }
}