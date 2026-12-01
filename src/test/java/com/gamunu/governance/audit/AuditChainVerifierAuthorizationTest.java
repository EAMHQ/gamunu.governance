// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class AuditChainVerifierAuthorizationTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final VerifiedCallerIdentity callerIdentity = mock(VerifiedCallerIdentity.class);
    private final HashChainedAuditSink auditSink = mock(HashChainedAuditSink.class);
    private final AuditChainVerifier verifier = new AuditChainVerifier(jdbcTemplate, callerIdentity);

    @Test
    void deniesNonReviewerBeforeQueryingAuditRows() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(false);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> verifier.verifyTenantChain("tenant-a"));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void preventsReviewerFromQueryingAnotherTenant() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> verifier.verifyTenantChain("tenant-b"));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void reviewerCanVerifyOwnTenant() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);

        AuditChainVerifier.VerificationReport report = verifier.verifyTenantChain("tenant-a");

        assertEquals("tenant-a", report.tenantId());
        assertEquals(0, report.recordsVerified());
        verify(jdbcTemplate).queryForList(anyString(), eq("tenant-a"));
    }

    @Test
    void reportsInvalidCheckpointSignatureAsBrokenChain() {
        Map<String, Object> row = firstAuditRow("not-a-valid-signature");
        when(jdbcTemplate.queryForList(anyString(), eq("tenant-a"))).thenReturn(List.of(row));
        when(auditSink.verifyCheckpoint(anyString(), anyString(), anyString())).thenReturn(false);

        AuditChainVerifier signedVerifier = new AuditChainVerifier(jdbcTemplate, callerIdentity, auditSink);
        AuditChainVerifier.VerificationReport report = signedVerifier.verifyTenantChainForReport("tenant-a");

        assertFalse(report.intact());
        assertEquals(1L, report.brokenAtSeqNum());
        verify(auditSink).verifyCheckpoint(
                eq("tenant-a:1:" + row.get("entry_hash")),
                eq("not-a-valid-signature"),
                eq("legacy-v1"));
    }

    @Test
    void acceptsCheckpointWhenSignatureVerifierConfirmsIt() {
        Map<String, Object> row = firstAuditRow("valid-signature");
        when(jdbcTemplate.queryForList(anyString(), eq("tenant-a"))).thenReturn(List.of(row));
        when(auditSink.verifyCheckpoint(anyString(), anyString(), anyString())).thenReturn(true);

        AuditChainVerifier signedVerifier = new AuditChainVerifier(jdbcTemplate, callerIdentity, auditSink);
        AuditChainVerifier.VerificationReport report = signedVerifier.verifyTenantChainForReport("tenant-a");

        assertTrue(report.intact());
        assertEquals(1L, report.recordsVerified());
    }

    @Test
    void verifiesV2CanonicalFieldsIncludingPrivacyMode() {
        Map<String, Object> row = v2AuditRow();
        when(jdbcTemplate.queryForList(anyString(), eq("tenant-a"))).thenReturn(List.of(row));
        when(auditSink.verifyCheckpoint(
                anyString(), anyLong(), anyString(), any(Instant.class), anyString(), anyString()))
                .thenReturn(true);
        AuditCheckpointAnchor anchor = mock(AuditCheckpointAnchor.class);
        when(anchor.isConfigured()).thenReturn(true);
        when(anchor.readForTenant("tenant-a")).thenReturn(Map.of(1L,
                new AuditCheckpointAnchor.SignedCheckpoint(
                        "tenant-a", 1L, Instant.parse("2026-12-01T00:00:00.123456Z"),
                        (String) row.get("entry_hash"), "test-key", "valid-signature")));

        AuditChainVerifier signedVerifier =
                new AuditChainVerifier(jdbcTemplate, callerIdentity, auditSink, anchor);
        assertTrue(signedVerifier.verifyTenantChainForReport("tenant-a").intact());

        row.put("privacy_mode", "ENCRYPTED_FULL");
        assertFalse(signedVerifier.verifyTenantChainForReport("tenant-a").intact());
    }

    private Map<String, Object> v2AuditRow() {
        String auditId = "00000000-0000-0000-0000-000000000002";
        Instant occurredAt = Instant.parse("2026-12-01T00:00:00.123456Z");
        String traceId = "trace-v2";
        String subjectId = "subject-a";
        String model = "test-model";
        String eventType = "GOVERNANCE_DECISION";
        int status = 200;
        long latencyMs = 12L;
        String outcome = "SUCCESS";
        String riskTags = "LOW_RISK";
        String privacyMode = "METADATA_ONLY";
        String payloadDigest = CryptoUtils.sha256Hex(traceId + ":" + model + ":" + outcome);
        String previousHash = HashChainedAuditSink.GENESIS_HASH;
        String entryHash = CryptoUtils.sha256Hex(HashChainedAuditSink.canonicalBytesV2(
                "tenant-a", 1L, occurredAt, auditId, traceId, subjectId, model, eventType,
                status, latencyMs, outcome, riskTags, privacyMode, payloadDigest, previousHash));

        Map<String, Object> row = new HashMap<>();
        row.put("audit_id", auditId);
        row.put("tenant_id", "tenant-a");
        row.put("seq_num", 1L);
        row.put("hash_version", 2);
        row.put("checkpoint_key_id", "test-key");
        row.put("occurred_at", java.sql.Timestamp.from(occurredAt));
        row.put("event_type", eventType);
        row.put("trace_id", traceId);
        row.put("subject_id", subjectId);
        row.put("model", model);
        row.put("upstream_status", status);
        row.put("latency_ms", latencyMs);
        row.put("outcome", outcome);
        row.put("risk_tags", riskTags);
        row.put("privacy_mode", privacyMode);
        row.put("payload_digest", payloadDigest);
        row.put("prev_hash", previousHash);
        row.put("entry_hash", entryHash);
        row.put("checkpoint_sig", "valid-signature");
        return row;
    }

    private Map<String, Object> firstAuditRow(String checkpointSignature) {
        String auditId = "00000000-0000-0000-0000-000000000001";
        String traceId = "trace-1";
        String subjectId = "subject-a";
        String model = "test-model";
        int status = 200;
        long latencyMs = 12L;
        String outcome = "SUCCESS";
        String riskTags = "LOW_RISK";
        String payloadDigest = CryptoUtils.sha256Hex(traceId + ":" + model + ":" + outcome);
        String previousHash = HashChainedAuditSink.GENESIS_HASH;
        String entryHash = CryptoUtils.sha256Hex(HashChainedAuditSink.canonicalString(
                "tenant-a", 1L, auditId, traceId, subjectId, model, status, latencyMs,
                outcome, riskTags, payloadDigest, previousHash));

        Map<String, Object> row = new HashMap<>();
        row.put("audit_id", auditId);
        row.put("tenant_id", "tenant-a");
        row.put("seq_num", 1L);
        row.put("hash_version", 1);
        row.put("checkpoint_key_id", "legacy-v1");
        row.put("trace_id", traceId);
        row.put("subject_id", subjectId);
        row.put("model", model);
        row.put("upstream_status", status);
        row.put("latency_ms", latencyMs);
        row.put("outcome", outcome);
        row.put("risk_tags", riskTags);
        row.put("payload_digest", payloadDigest);
        row.put("prev_hash", previousHash);
        row.put("entry_hash", entryHash);
        row.put("checkpoint_sig", checkpointSignature);
        return row;
    }

    private CallerClaims caller(String tenantId) {
        return new CallerClaims(
                "subject-a", "user@example.com", tenantId, "idp-a", "ENGINEERING",
                ClearanceLevel.CONFIDENTIAL, ClientSurface.BROWSER, null);
    }
}
