// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.inventory;

import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
public class AiInventoryService {

    private static final Logger log = LoggerFactory.getLogger(AiInventoryService.class);

    public enum LifecycleStage {
        SHADOW_UNAPPROVED, DRAFT, STAGING, PRODUCTION, DEPRECATED
    }

    public record RegisteredAsset(
            String assetId,
            String tenantId,
            String modelIdentifier,
            String providerName,
            String businessOwnerEmail,
            LifecycleStage lifecycleStage,
            String riskTier,
            String intendedPurpose,
            long totalRequests,
            long piiIncidents,
            double avgLatencyMs
    ) {}

    private final JdbcTemplate jdbcTemplate;

    // Hot RAM cache keyed by "tenantId:modelIdentifier"
    private final Cache<String, RegisteredAsset> assetCache = Caffeine.newBuilder()
            .maximumSize(25_000)
            .expireAfterWrite(Duration.ofHours(24))
            .build();

    // Deduplicates async shadow-discovery writes so a burst of 1,000 requests triggers only 1 DB insert
    private final ConcurrentHashMap<String, Boolean> discoveryInFlight = new ConcurrentHashMap<>();

    public AiInventoryService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    @Scheduled(fixedDelay = 5_000)
    public void refreshAssetInventory() {
        try {
            List<RegisteredAsset> assets = jdbcTemplate.query("""
                    SELECT asset_id::text, tenant_id, model_identifier, provider_name,
                           business_owner_email, lifecycle_stage, risk_tier, intended_purpose,
                           total_requests, pii_incidents, avg_latency_ms
                    FROM ai_assets
                    """,
                    (rs, rowNum) -> new RegisteredAsset(
                            rs.getString("asset_id"),
                            rs.getString("tenant_id"),
                            rs.getString("model_identifier"),
                            rs.getString("provider_name"),
                            rs.getString("business_owner_email"),
                            LifecycleStage.valueOf(rs.getString("lifecycle_stage")),
                            rs.getString("risk_tier"),
                            rs.getString("intended_purpose"),
                            rs.getLong("total_requests"),
                            rs.getLong("pii_incidents"),
                            rs.getDouble("avg_latency_ms")
                    )
            );
            assets.forEach(a -> assetCache.put(cacheKey(a.tenantId(), a.modelIdentifier()), a));
            var refreshedKeys = assets.stream()
                    .map(a -> cacheKey(a.tenantId(), a.modelIdentifier()))
                    .collect(Collectors.toSet());
            assetCache.asMap().keySet().removeIf(key -> !refreshedKeys.contains(key));
        } catch (Exception ex) {
            log.warn("AI Inventory cache refresh skipped (DB unreachable): {}", ex.getMessage());
        }
    }

    /**
     * Evaluates model lifecycle status from the local inventory cache.
     * If an unknown model appears, registers it asynchronously as SHADOW_UNAPPROVED.
     */
    public Optional<PolicyDecision.Deny> checkLifecycleGate(
            String tenantId,
            String modelIdentifier,
            boolean enforceApprovedModels
    ) {
        String key = cacheKey(tenantId, modelIdentifier);
        RegisteredAsset asset = assetCache.getIfPresent(key);

        if (asset == null) {
            registerShadowAssetAsync(tenantId, modelIdentifier);
            if (enforceApprovedModels) {
                return Optional.of(new PolicyDecision.Deny(403, "unapproved_shadow_model",
                        "Model '" + modelIdentifier + "' is not registered in the AI Asset Inventory. " +
                                "It has been logged as SHADOW_UNAPPROVED for Governance review."));
            }
            return Optional.empty();
        }

        if (asset.lifecycleStage() == LifecycleStage.DEPRECATED) {
            return Optional.of(new PolicyDecision.Deny(410, "model_deprecated",
                    "Model '" + modelIdentifier + "' has been DEPRECATED by AI Governance. Migrate to an approved PRODUCTION model."));
        }

        if (enforceApprovedModels && asset.lifecycleStage() != LifecycleStage.PRODUCTION) {
            return Optional.of(new PolicyDecision.Deny(403, "model_not_in_production_stage",
                    "Model '" + modelIdentifier + "' is currently in '" + asset.lifecycleStage() +
                            "' stage and cannot serve production traffic."));
        }

        return Optional.empty();
    }

    private void registerShadowAssetAsync(String tenantId, String modelIdentifier) {
        String key = cacheKey(tenantId, modelIdentifier);
        if (discoveryInFlight.putIfAbsent(key, Boolean.TRUE) != null) {
            return; // Already queued
        }

        Thread.startVirtualThread(() -> {
            try {
                String inferredProvider = inferProvider(modelIdentifier);
                jdbcTemplate.update("""
                        INSERT INTO ai_assets (
                            asset_id, tenant_id, model_identifier, provider_name, lifecycle_stage, risk_tier
                        ) VALUES (?, ?, ?, ?, 'SHADOW_UNAPPROVED', 'HIGH')
                        ON CONFLICT (tenant_id, model_identifier) DO NOTHING
                        """,
                        UUID.randomUUID(), tenantId, modelIdentifier, inferredProvider
                );
                log.warn("[SHADOW-AI-DISCOVERED] Registered unapproved model '{}' under tenant '{}'",
                        modelIdentifier, tenantId);
                refreshAssetInventory();
            } catch (Exception ex) {
                log.error("Failed async shadow AI registration for {}: {}", key, ex.getMessage());
            } finally {
                discoveryInFlight.remove(key);
            }
        });
    }

    public List<RegisteredAsset> listTenantAssets(String tenantId) {
        return assetCache.asMap().values().stream()
                .filter(a -> a.tenantId().equals(tenantId))
                .collect(Collectors.toList());
    }

    public Optional<Map<String, Object>> generateAutomatedFactsheet(String tenantId, String modelIdentifier) {
        RegisteredAsset asset = assetCache.getIfPresent(cacheKey(tenantId, modelIdentifier));
        if (asset == null) return Optional.empty();

        boolean complianceReady = asset.lifecycleStage() == LifecycleStage.PRODUCTION
                && !"UNACCEPTABLE".equals(asset.riskTier())
                && !asset.businessOwnerEmail().endsWith(".local");

        return Optional.of(Map.<String, Object>ofEntries(
                Map.entry("assessmentType", "OPERATIONAL_READINESS_INDICATOR"),
                Map.entry("assessmentDisclaimer",
                        "This heuristic inventory summary is not a compliance determination, audit, or certification."),
                Map.entry("factsheetStandard", "Reference mapping only: ISO/IEC 42001 and NIST AI RMF 1.0"),
                Map.entry("assetId", asset.assetId()),
                Map.entry("tenantId", asset.tenantId()),
                Map.entry("modelIdentifier", asset.modelIdentifier()),
                Map.entry("provider", asset.providerName()),
                Map.entry("accountableOwner", asset.businessOwnerEmail()),
                Map.entry("lifecycleStage", asset.lifecycleStage()),
                Map.entry("riskClassification", asset.riskTier()),
                Map.entry("intendedPurpose", asset.intendedPurpose()),
                Map.entry("liveTelemetry", Map.of(
                        "totalObservedRequests", asset.totalRequests(),
                        "piiRedactionTriggers", asset.piiIncidents(),
                        "averageLatencyMs", asset.avgLatencyMs()
                )),
                Map.entry("auditReadinessStatus",
                        complianceReady ? "INDICATORS_MET_NOT_CERTIFICATION" : "ACTION_REQUIRED")
        ));
    }

    private String inferProvider(String model) {
        String lower = model.toLowerCase(Locale.ROOT);
        if (lower.startsWith("gpt-") || lower.startsWith("o1") || lower.startsWith("o3")) return "OpenAI";
        if (lower.startsWith("claude-")) return "Anthropic";
        if (lower.startsWith("gemini-")) return "Google";
        if (lower.startsWith("llama") || lower.startsWith("mistral")) return "Open-Weights / Self-Hosted";
        return "External / Unverified";
    }

    private String cacheKey(String tenantId, String modelIdentifier) {
        return tenantId + ":" + modelIdentifier.toLowerCase(Locale.ROOT);
    }
}