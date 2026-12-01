// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.licensing;

import com.gamunu.governance.audit.CryptoUtils;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class OfflineLicenseManagerTest {

    @Test
    void acceptsGeneratorFeatureClaimAndUrlSafeSignature() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        KeyPair keys = CryptoUtils.generateEd25519KeyPair();
        String publicKey = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        String privateKey = Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded());
        String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                new ObjectMapper().writeValueAsBytes(Map.of(
                        "licenseId", "LIC-TEST",
                        "keyId", "v1",
                        "customerName", "Example Company",
                        "maxSeats", 10,
                        "features", new String[]{"MCP_AGENT_CONTROL"},
                        "expiresAt", Instant.now().plusSeconds(3600).toString()
                )));
        String signature = CryptoUtils.signEd25519(
                encodedPayload, CryptoUtils.decodeEd25519PrivateKey(privateKey));
        String urlSafeSignature = Base64.getUrlEncoder().withoutPadding().encodeToString(
                Base64.getDecoder().decode(signature));
        doReturn(0).when(jdbcTemplate).queryForObject(
                anyString(), eq(Integer.class), eq("LIC-TEST"));

        OfflineLicenseManager manager = new OfflineLicenseManager(
                jdbcTemplate, new ObjectMapper(), encodedPayload + "." + urlSafeSignature, publicKey);
        manager.evaluateLicense();

        assertEquals(OfflineLicenseManager.LicenseStatus.VALID, manager.getState().status());
        assertTrue(manager.isFeatureEnabled("MCP_AGENT_CONTROL"));
    }

    @Test
    void continuesToReadLegacyEnabledFeaturesClaim() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        KeyPair keys = CryptoUtils.generateEd25519KeyPair();
        String publicKey = Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                new ObjectMapper().writeValueAsBytes(Map.of(
                        "licenseId", "LIC-LEGACY",
                        "keyId", "v1",
                        "customerName", "Example Company",
                        "maxSeats", 10,
                        "enabledFeatures", new String[]{"MCP_GOVERNANCE"},
                        "expiresAt", Instant.now().plusSeconds(3600).toString()
                )));
        String signature = CryptoUtils.signEd25519(
                encodedPayload,
                CryptoUtils.decodeEd25519PrivateKey(
                        Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded())));
        doReturn(0).when(jdbcTemplate).queryForObject(
                anyString(), eq(Integer.class), eq("LIC-LEGACY"));

        OfflineLicenseManager manager = new OfflineLicenseManager(
                jdbcTemplate, new ObjectMapper(), encodedPayload + "." + signature, publicKey);
        manager.evaluateLicense();

        assertTrue(manager.isFeatureEnabled("MCP_GOVERNANCE"));
    }
}
