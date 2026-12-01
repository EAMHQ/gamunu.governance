// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.licensing;

import tools.jackson.databind.ObjectMapper;
import com.gamunu.governance.audit.CryptoUtils;

import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class LicenseGeneratorCli {

    public static void main(String[] args) throws Exception {
        String vendorPrivateKeyB64 = requiredEnvironmentVariable(
                "GAMUNU_LICENSE_SIGNING_PRIVATE_KEY_B64");
        String vendorPublicKeyB64 = requiredEnvironmentVariable(
                "GAMUNU_LICENSE_SIGNING_PUBLIC_KEY_B64");
        String keyId = System.getenv().getOrDefault("GAMUNU_LICENSE_SIGNING_KEY_ID", "v1");
        // =====================================================================
        // CUSTOMIZE CUSTOMER LICENSE ENTITLEMENTS HERE
        // =====================================================================
        String customerName = args.length > 0 ? args[0] : "Example Company";
        String editionTier = "ENTERPRISE";          // STARTER | ENTERPRISE | MSP_PARTNER
        int validityMonths = 12;                    // License duration in months (e.g., 1, 6, 12, 24)
        int maxSeats = 500;                         // Maximum active employee seats
        int maxTenants = 25;                        // Maximum isolated business tenants
        int maxRequestsPerMinute = 10_000;          // Data Plane throughput entitlement
        List<String> allowedDeploymentModes = List.of("GATEWAY");
        List<String> enabledFeatures = List.of(
                "OIDC_ABAC_GUARD",
                "STREAMING_PII_REDACTION",
                "MCP_AGENT_CONTROL",
                "SHADOW_AI_INVENTORY",
                "DRIFT_AND_BIAS_MONITOR",
                "REGULATORY_COMPLIANCE_MAPPER",
                "AIRGAPPED_SUPPORT_BUNDLE"
        );
        // =====================================================================

        Instant issuedAt = Instant.now();
        Instant expiresAt = OffsetDateTime.now(ZoneOffset.UTC)
                .plusMonths(validityMonths)
                .toInstant();

        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("licenseId", "LIC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
        claims.put("keyId", keyId);
        claims.put("customerName", customerName);
        claims.put("editionTier", editionTier);
        claims.put("validityMonths", validityMonths);
        claims.put("maxSeats", maxSeats);
        claims.put("maxTenants", maxTenants);
        claims.put("maxRequestsPerMinute", maxRequestsPerMinute);
        claims.put("allowedDeploymentModes", allowedDeploymentModes);
        claims.put("features", enabledFeatures);
        claims.put("issuedAt", issuedAt.toString());
        claims.put("expiresAt", expiresAt.toString());

        ObjectMapper mapper = new ObjectMapper();
        String jsonPayload = mapper.writeValueAsString(claims);
        String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(jsonPayload.getBytes(StandardCharsets.UTF_8));

        PrivateKey privateKey = CryptoUtils.decodeEd25519PrivateKey(vendorPrivateKeyB64);
        PublicKey publicKey = CryptoUtils.decodeEd25519PublicKey(vendorPublicKeyB64);
        String signatureB64 = CryptoUtils.signEd25519(encodedPayload, privateKey);
        if (!CryptoUtils.verifyEd25519(encodedPayload, signatureB64, publicKey)) {
            throw new IllegalArgumentException("The configured license signing keys do not match");
        }

        String signedLicenseToken = encodedPayload + "." + signatureB64;

        System.out.println("=== LICENSE SUMMARY ===");
        System.out.println("Customer : " + customerName + " (" + editionTier + ")");
        System.out.println("Duration : " + validityMonths + " months (Expires: " + expiresAt + ")");
        System.out.println("Limits   : " + maxSeats + " seats | " + maxTenants + " tenants | " + maxRequestsPerMinute + " RPM");
        System.out.println("\n=== CUSTOMER ENV VAR 1: GAMUNU_LICENSE_PUBLIC_KEY_V1_B64 ===");
        System.out.println(vendorPublicKeyB64);
        System.out.println("\n=== CUSTOMER ENV VAR 2: GAMUNU_LICENSE_TOKEN ===");
        System.out.println(signedLicenseToken);
    }

    private static String requiredEnvironmentVariable(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Set " + name + " through a secure environment before generating licenses");
        }
        return value.trim();
    }
}