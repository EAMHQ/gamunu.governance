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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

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
        when(auditSink.verifyCheckpoint(anyString(), anyString())).thenReturn(false);

        AuditChainVerifier signedVerifier = new AuditChainVerifier(jdbcTemplate, callerIdentity, auditSink);
        AuditChainVerifier.VerificationReport report = signedVerifier.verifyTenantChainForReport("tenant-a");

        assertFalse(report.intact());
        assertEquals(1L, report.brokenAtSeqNum());
        verify(auditSink).verifyCheckpoint(
                eq("tenant-a:1:" + row.get("entry_hash")),
                eq("not-a-valid-signature"));
    }

    @Test
    void acceptsCheckpointWhenSignatureVerifierConfirmsIt() {
        Map<String, Object> row = firstAuditRow("valid-signature");
        when(jdbcTemplate.queryForList(anyString(), eq("tenant-a"))).thenReturn(List.of(row));
        when(auditSink.verifyCheckpoint(anyString(), anyString())).thenReturn(true);

        AuditChainVerifier signedVerifier = new AuditChainVerifier(jdbcTemplate, callerIdentity, auditSink);
        AuditChainVerifier.VerificationReport report = signedVerifier.verifyTenantChainForReport("tenant-a");

        assertTrue(report.intact());
        assertEquals(1L, report.recordsVerified());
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
