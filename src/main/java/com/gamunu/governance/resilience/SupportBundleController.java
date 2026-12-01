// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.resilience;

import com.gamunu.governance.audit.HashChainedAuditSink;
import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.licensing.OfflineLicenseManager;
import com.gamunu.governance.proxy.AsyncGovernanceEventSink;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RestController
@RequestMapping("/api/v1/ops")
public class SupportBundleController {

    private final GamunuProperties props;
    private final TenantPolicyCache policyCache;
    private final SelfHealingPolicyEngine policyEngine;
    private final AsyncGovernanceEventSink asyncAuditSink;
    private final HashChainedAuditSink durableAuditSink;
    private final OfflineLicenseManager licenseManager;
    private final ObjectMapper objectMapper;
    private final VerifiedCallerIdentity callerIdentity;

    public SupportBundleController(
            GamunuProperties props,
            TenantPolicyCache policyCache,
            SelfHealingPolicyEngine policyEngine,
            AsyncGovernanceEventSink asyncAuditSink,
            HashChainedAuditSink durableAuditSink,
            OfflineLicenseManager licenseManager,
            ObjectMapper objectMapper,
            VerifiedCallerIdentity callerIdentity
    ) {
        this.props = props;
        this.policyCache = policyCache;
        this.policyEngine = policyEngine;
        this.asyncAuditSink = asyncAuditSink;
        this.durableAuditSink = durableAuditSink;
        this.licenseManager = licenseManager;
        this.objectMapper = objectMapper;
        this.callerIdentity = callerIdentity;
    }

    @GetMapping(value = "/support-bundle", produces = "application/zip")
    public ResponseEntity<byte[]> generateSanitizedBundle() throws Exception {
        if (callerIdentity.currentCaller("BROWSER").isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        if (!callerIdentity.hasGovernanceReviewAuthority()) {
            return ResponseEntity.status(403).build();
        }
        if (!licenseManager.isFeatureEnabled("AIRGAPPED_SUPPORT_BUNDLE")) {
            return ResponseEntity.status(403).build();
        }
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("generatedAt", Instant.now().toString());
        diagnostics.put("deploymentMode", props.deploymentMode());
        diagnostics.put("guidedMode", props.setup().guidedMode());
        diagnostics.put("upstreamConfigured", props.upstream().baseUrl() != null
                && !props.upstream().baseUrl().isBlank());
        diagnostics.put("upstreamApiKeyConfigured", props.upstream().defaultApiKey() != null && !props.upstream().defaultApiKey().isBlank());
        diagnostics.put("controlPlaneDbHealthy", policyCache.isControlPlaneHealthy());
        diagnostics.put("circuitBreakerState", policyEngine.getUpstreamBreaker().getState().name());
        diagnostics.put("auditDroppedEvents", asyncAuditSink.getDroppedCount());
        diagnostics.put("auditGapMarkersWrittenThisProcess", durableAuditSink.getAuditGapCount());
        diagnostics.put("auditCheckpointPublicKey", durableAuditSink.getActivePublicKeyBase64());
        diagnostics.put("auditCheckpointAnchorConfigured", durableAuditSink.hasExternalCheckpointAnchor());
        diagnostics.put("licenseState", licenseManager.getState());
        diagnostics.put("javaVersion", System.getProperty("java.version"));
        diagnostics.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        diagnostics.put("freeMemoryMb", Runtime.getRuntime().freeMemory() / (1024 * 1024));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("diagnostics-sanitized.json"));
            String prettyJson = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(diagnostics);
            zos.write(prettyJson.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("README-CUSTOMER-REVIEW.txt"));
            zos.write("""
                    Gamunu Governance Air-Gapped Support Bundle
                    All API keys, JWT secrets, and user prompts have been stripped from this archive.
                    You may inspect diagnostics-sanitized.json before sharing with Gamunu Support.
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"gamunu-support-bundle.zip\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(baos.toByteArray());
    }
}