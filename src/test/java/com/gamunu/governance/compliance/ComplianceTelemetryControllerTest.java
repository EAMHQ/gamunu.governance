// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.compliance;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.licensing.OfflineLicenseManager;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class ComplianceTelemetryControllerTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final VerifiedCallerIdentity callerIdentity = mock(VerifiedCallerIdentity.class);
    private final FairnessAndDriftMonitorService monitorService = mock(FairnessAndDriftMonitorService.class);
    private final OfflineLicenseManager licenseManager = mock(OfflineLicenseManager.class);
    private final ComplianceTelemetryController controller =
            new ComplianceTelemetryController(jdbcTemplate, callerIdentity, monitorService, licenseManager);

    @BeforeEach
    void setUpCaller() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(licenseManager.isFeatureEnabled("DRIFT_AND_BIAS_MONITOR")).thenReturn(true);
    }

    @Test
    void onlyReviewersCanAcknowledgeAlerts() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(false);

        var response = controller.acknowledgeAlert("alert-id");

        assertEquals(403, response.getStatusCode().value());
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void telemetryRequiresTrustedIngestorRole() {
        when(callerIdentity.hasTelemetryIngestAuthority()).thenReturn(false);

        var response = controller.submitAndEvaluateSample(
                new ComplianceTelemetryController.TelemetrySampleRequest("model-a", 100, "SUCCESS", null));

        assertEquals(403, response.getStatusCode().value());
        verifyNoInteractions(monitorService);
    }

    @Test
    void telemetryRejectsNegativeLatency() {
        when(callerIdentity.hasTelemetryIngestAuthority()).thenReturn(true);

        var response = controller.submitAndEvaluateSample(
                new ComplianceTelemetryController.TelemetrySampleRequest("model-a", -1, "SUCCESS", null));

        assertEquals(400, response.getStatusCode().value());
        verifyNoInteractions(monitorService);
    }

    @Test
    void trustedIngestorCanSubmitValidTelemetry() {
        when(callerIdentity.hasTelemetryIngestAuthority()).thenReturn(true);

        var response = controller.submitAndEvaluateSample(
                new ComplianceTelemetryController.TelemetrySampleRequest("model-a", 100, "SUCCESS", null));

        assertEquals(200, response.getStatusCode().value());
        verify(monitorService).recordObservation("tenant-a", "model-a", 100, "SUCCESS", null);
        verify(monitorService).evaluateDriftAndFairnessWindows();
    }

    private CallerClaims caller(String tenantId) {
        return new CallerClaims(
                "subject-a", "user@example.com", tenantId, "idp-a", "ENGINEERING",
                ClearanceLevel.CONFIDENTIAL, ClientSurface.BROWSER, null);
    }
}
