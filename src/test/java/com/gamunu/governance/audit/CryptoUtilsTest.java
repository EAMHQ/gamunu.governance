// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import com.gamunu.governance.compliance.FairnessAndDriftMonitorService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class CryptoUtilsTest {

    @Test
    void verifiesEd25519SignatureAndRejectsChangedContent() {
        var keyPair = CryptoUtils.generateEd25519KeyPair();
        String message = "tenant-a:1:entry-hash";
        String signature = CryptoUtils.signEd25519(message, keyPair.getPrivate());

        assertTrue(CryptoUtils.verifyEd25519(message, signature, keyPair.getPublic()));
        assertFalse(CryptoUtils.verifyEd25519(message + "-changed", signature, keyPair.getPublic()));
    }

    @Test
    void auditSinkVerifiesCheckpointsWithConfiguredPublicKey() throws Exception {
        var keyPair = CryptoUtils.generateEd25519KeyPair();
        String privateKey = Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
        String publicKey = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
        HashChainedAuditSink sink = new HashChainedAuditSink(
                mock(JdbcTemplate.class),
                mock(PlatformTransactionManager.class),
                mock(FairnessAndDriftMonitorService.class),
                privateKey,
                publicKey);
        String message = "tenant-a:1:entry-hash";
        String signature = CryptoUtils.signEd25519(message, keyPair.getPrivate());

        assertTrue(sink.verifyCheckpoint(message, signature));
        assertFalse(sink.verifyCheckpoint(message + "-changed", signature));
    }

    @Test
    void configuredPrivateKeyWithoutPublicKeyCannotVerifyCheckpoints() throws Exception {
        var keyPair = CryptoUtils.generateEd25519KeyPair();
        String privateKey = Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
        HashChainedAuditSink sink = new HashChainedAuditSink(
                mock(JdbcTemplate.class),
                mock(PlatformTransactionManager.class),
                mock(FairnessAndDriftMonitorService.class),
                privateKey,
                "");

        assertFalse(sink.verifyCheckpoint("tenant-a:1:entry-hash", "signature"));
        assertTrue(sink.getActivePublicKeyBase64().startsWith("UNAVAILABLE"));
    }

    @Test
    void v2AuditEncodingSeparatesFieldsWithEmbeddedDelimiters() {
        var occurredAt = java.time.Instant.parse("2026-12-01T00:00:00.123456Z");
        byte[] first = HashChainedAuditSink.canonicalBytesV2(
                "tenant|a", 1, occurredAt, "audit", "trace", "subject", "model",
                "GOVERNANCE_DECISION", 200, 1, "ALLOW", "LOW", "METADATA_ONLY", "digest", "prev");
        byte[] second = HashChainedAuditSink.canonicalBytesV2(
                "tenant", 1, occurredAt, "a|udit", "trace", "subject", "model",
                "GOVERNANCE_DECISION", 200, 1, "ALLOW", "LOW", "METADATA_ONLY", "digest", "prev");

        assertFalse(java.util.Arrays.equals(first, second));
    }
}
