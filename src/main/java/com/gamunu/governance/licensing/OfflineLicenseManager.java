// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.licensing;

import com.gamunu.governance.audit.CryptoUtils;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class OfflineLicenseManager {

    private static final Logger log = LoggerFactory.getLogger(OfflineLicenseManager.class);
    private static final long GRACE_PERIOD_DAYS = 14L;

    public enum LicenseStatus { VALID, GRACE_PERIOD, EVALUATION_MODE, REVOKED, INVALID_SIGNATURE }

    public record LicensePayload(
            String licenseId,
            String keyId,
            String customerName,
            int maxSeats,
            Set<String> features,
            Instant expiresAt
    ) {}

    public record LicenseState(
            LicenseStatus status,
            String customerName,
            int maxSeats,
            Set<String> features,
            String message
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final String rawLicenseToken;
    private final Map<String, PublicKey> trustedVendorKeys = new ConcurrentHashMap<>();
    private volatile LicenseState currentState;

    public OfflineLicenseManager(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            @Value("${gamunu.license.token:}") String rawLicenseToken,
            @Value("${gamunu.license.public-key-v1-b64:}") String pubKeyV1B64
    ) throws Exception {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.rawLicenseToken = rawLicenseToken;

        if (pubKeyV1B64 != null && !pubKeyV1B64.isBlank()) {
            trustedVendorKeys.put("v1", CryptoUtils.decodeEd25519PublicKey(pubKeyV1B64));
        }
    }

    @PostConstruct
    public void evaluateLicense() {
        if (rawLicenseToken == null || rawLicenseToken.isBlank()) {
            currentState = new LicenseState(
                    LicenseStatus.EVALUATION_MODE,
                    "Local Evaluation",
                    25,
                    Set.of(
                            "CORE_PROXY",
                            "AUDIT_CHAIN",
                            "MCP_GOVERNANCE",
                            "MCP_AGENT_CONTROL",
                            "OIDC_ABAC_GUARD",
                            "STREAMING_PII_REDACTION",
                            "SHADOW_AI_INVENTORY",
                            "DRIFT_AND_BIAS_MONITOR",
                            "REGULATORY_COMPLIANCE_MAPPER",
                            "AIRGAPPED_SUPPORT_BUNDLE"
                    ),
                    "Running in Evaluation Mode. Provide GAMUNU_LICENSE_TOKEN for commercial entitlements."
            );
            log.info("[LICENSING] {}", currentState.message());
            return;
        }

        try {
            // Format: <base64UrlPayload>.<base64Signature>
            String[] parts = rawLicenseToken.split("\\.");
            if (parts.length != 2) {
                throw new IllegalArgumentException("Malformed license token structure");
            }

            String jsonPayload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            JsonNode claims = objectMapper.readTree(jsonPayload);
            if (claims == null || !claims.isObject()) {
                throw new IllegalArgumentException("License payload must be a JSON object");
            }
            JsonNode featureClaims = claims.has("features")
                    ? claims.get("features")
                    : claims.get("enabledFeatures");
            if (featureClaims == null || !featureClaims.isArray()) {
                throw new IllegalArgumentException("License payload must contain a features array");
            }
            Set<String> features = new java.util.LinkedHashSet<>();
            for (JsonNode feature : featureClaims) {
                if (!feature.isString() || feature.asString().isBlank()) {
                    throw new IllegalArgumentException("License features must be non-empty strings");
                }
                features.add(feature.asString().trim());
            }
            LicensePayload payload = new LicensePayload(
                    claims.path("licenseId").asString(),
                    claims.path("keyId").asString(),
                    claims.path("customerName").asString(),
                    claims.path("maxSeats").asInt(),
                    Set.copyOf(features),
                    Instant.parse(claims.path("expiresAt").asString())
            );
            if (payload.licenseId().isBlank() || payload.keyId().isBlank()
                    || payload.customerName().isBlank() || payload.maxSeats() <= 0) {
                throw new IllegalArgumentException("License payload is missing required claims");
            }

            PublicKey verifyKey = trustedVendorKeys.get(payload.keyId());
            if (verifyKey == null || !CryptoUtils.verifyEd25519(parts[0], parts[1], verifyKey)) {
                currentState = new LicenseState(LicenseStatus.INVALID_SIGNATURE, "Unknown", 0, Set.of(),
                        "License signature verification failed or keyId rotated out.");
                log.error("[LICENSING-CRITICAL] {}", currentState.message());
                return;
            }

            // Offline Revocation List Check
            Integer revokedCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM license_revocations WHERE license_id = ?",
                    Integer.class, payload.licenseId()
            );
            if (revokedCount != null && revokedCount > 0) {
                currentState = new LicenseState(LicenseStatus.REVOKED, payload.customerName(), 0, Set.of(),
                        "License ID " + payload.licenseId() + " has been revoked.");
                log.error("[LICENSING-CRITICAL] {}", currentState.message());
                return;
            }

            Instant now = Instant.now();
            if (now.isBefore(payload.expiresAt())) {
                currentState = new LicenseState(LicenseStatus.VALID, payload.customerName(),
                        payload.maxSeats(), payload.features(), "Commercial license active.");
                log.info("[LICENSING] Validated enterprise license for '{}' (seats={})",
                        payload.customerName(), payload.maxSeats());
            } else if (now.isBefore(payload.expiresAt().plus(GRACE_PERIOD_DAYS, ChronoUnit.DAYS))) {
                // Fail-Open Grace Period: NEVER take down customer production traffic on expiry!
                currentState = new LicenseState(LicenseStatus.GRACE_PERIOD, payload.customerName(),
                        payload.maxSeats(), payload.features(),
                        "License expired on " + payload.expiresAt() + ". Running in 14-day Fail-Open Grace Period.");
                log.warn("[LICENSING-GRACE] {}", currentState.message());
            } else {
                // Degraded mode: core traffic still flows, advanced commercial add-ons pause
                currentState = new LicenseState(LicenseStatus.GRACE_PERIOD, payload.customerName(),
                        payload.maxSeats(), Set.of("CORE_PROXY", "AUDIT_CHAIN"),
                        "Grace period elapsed. Core proxy remains fail-open; renew license to restore commercial add-ons.");
                log.warn("[LICENSING-DEGRADED] {}", currentState.message());
            }
        } catch (Exception ex) {
            currentState = new LicenseState(LicenseStatus.INVALID_SIGNATURE, "Unknown", 0, Set.of("CORE_PROXY"),
                    "License parse failure (" + ex.getMessage() + "). Core proxy kept fail-open.");
            log.error("[LICENSING-ERROR] {}", currentState.message());
        }
    }

    public boolean isFeatureEnabled(String featureFlag) {
        return currentState != null && currentState.features().contains(featureFlag);
    }

    public LicenseState getState() {
        return currentState;
    }
}