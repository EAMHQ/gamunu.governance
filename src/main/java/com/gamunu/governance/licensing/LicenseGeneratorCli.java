package com.gamunu.governance.licensing;

import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class LicenseGeneratorCli {

    // Your permanent Vendor Master Private Key (keep secret!)
    private static final String VENDOR_PRIVATE_KEY_B64 =
            "MC4CAQAwBQYDK2VwBCIEIKad2ODOsxPPaJsccaWE+nR5tXW6JTUx2RMcCfUe9Os7";

    // Matching Public Key shipped inside customer containers
    private static final String CUSTOMER_PUBLIC_KEY_B64 =
            "MCowBQYDK2VwAyEAI2QvvRjA720IBiQ9hkacFeMA/TS4q7JeWhc1O3YsEog=";

    public static void main(String[] args) throws Exception {
        // =====================================================================
        // CUSTOMIZE CUSTOMER LICENSE ENTITLEMENTS HERE
        // =====================================================================
        String customerName = "Acme Global Bank";
        String editionTier = "ENTERPRISE";          // STARTER | ENTERPRISE | MSP_PARTNER
        int validityMonths = 12;                    // License duration in months (e.g., 1, 6, 12, 24)
        int maxSeats = 500;                         // Maximum active employee seats
        int maxTenants = 25;                        // Maximum isolated business tenants
        int maxRequestsPerMinute = 10_000;          // Data Plane throughput entitlement
        List<String> allowedDeploymentModes = List.of("GATEWAY", "SIDECAR");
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
        claims.put("keyId", "v1");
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

        // Load your permanent Ed25519 Private Key and sign the payload
        byte[] privateKeyBytes = Base64.getDecoder().decode(VENDOR_PRIVATE_KEY_B64);
        PrivateKey privateKey = KeyFactory.getInstance("Ed25519")
                .generatePrivate(new PKCS8EncodedKeySpec(privateKeyBytes));

        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(encodedPayload.getBytes(StandardCharsets.UTF_8));
        String signatureB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(signer.sign());

        String signedLicenseToken = encodedPayload + "." + signatureB64;

        System.out.println("=== LICENSE SUMMARY ===");
        System.out.println("Customer : " + customerName + " (" + editionTier + ")");
        System.out.println("Duration : " + validityMonths + " months (Expires: " + expiresAt + ")");
        System.out.println("Limits   : " + maxSeats + " seats | " + maxTenants + " tenants | " + maxRequestsPerMinute + " RPM");
        System.out.println("\n=== CUSTOMER ENV VAR 1: GAMUNU_LICENSE_PUBLIC_KEY_V1_B64 ===");
        System.out.println(CUSTOMER_PUBLIC_KEY_B64);
        System.out.println("\n=== CUSTOMER ENV VAR 2: GAMUNU_LICENSE_TOKEN ===");
        System.out.println(signedLicenseToken);
    }
}