package com.gamunu.governance.audit;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/audit")
public class AuditChainVerifier {

    private final JdbcTemplate jdbcTemplate;
    private final VerifiedCallerIdentity callerIdentity;
    private final HashChainedAuditSink auditSink;

    @Autowired
    public AuditChainVerifier(
            JdbcTemplate jdbcTemplate,
            VerifiedCallerIdentity callerIdentity,
            HashChainedAuditSink auditSink
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.callerIdentity = callerIdentity;
        this.auditSink = auditSink;
    }

    public AuditChainVerifier(JdbcTemplate jdbcTemplate, VerifiedCallerIdentity callerIdentity) {
        this(jdbcTemplate, callerIdentity, null);
    }

    public record VerificationReport(
            String tenantId,
            boolean intact,
            long recordsVerified,
            Long brokenAtSeqNum,
            String failureReason
    ) {}

    @GetMapping("/verify/{tenantId}")
    public VerificationReport verifyTenantChain(@PathVariable String tenantId) {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (!callerIdentity.hasGovernanceReviewAuthority()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Governance reviewer authority is required");
        }
        if (!caller.get().tenantId().equals(tenantId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Caller is not authorized for the requested tenant");
        }

        return verifyChain(tenantId);
    }

    public VerificationReport verifyTenantChainForReport(String tenantId) {
        return verifyChain(tenantId);
    }

    private VerificationReport verifyChain(String tenantId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT audit_id::text, tenant_id, seq_num, trace_id, subject_id, model,
                       upstream_status, latency_ms, outcome, risk_tags, payload_digest,
                       prev_hash, entry_hash, checkpoint_sig
                FROM audit_events
                WHERE tenant_id = ?
                ORDER BY seq_num ASC
                """, tenantId);

        String expectedPrevHash = HashChainedAuditSink.GENESIS_HASH;
        long expectedSeq = 1L;

        for (Map<String, Object> row : rows) {
            long seq = ((Number) row.get("seq_num")).longValue();
            if (seq != expectedSeq) {
                return new VerificationReport(tenantId, false, expectedSeq - 1, seq,
                        "Sequence gap detected (possible row deletion). Expected seq=" + expectedSeq + ", got=" + seq);
            }

            String actualPrevHash = (String) row.get("prev_hash");
            if (!expectedPrevHash.equals(actualPrevHash)) {
                return new VerificationReport(tenantId, false, seq - 1, seq,
                        "Broken prev_hash link at seq=" + seq);
            }

            String recomputed = CryptoUtils.sha256Hex(HashChainedAuditSink.canonicalString(
                    tenantId,
                    seq,
                    (String) row.get("audit_id"),
                    (String) row.get("trace_id"),
                    (String) row.get("subject_id"),
                    (String) row.get("model"),
                    ((Number) row.get("upstream_status")).intValue(),
                    ((Number) row.get("latency_ms")).longValue(),
                    (String) row.get("outcome"),
                    (String) row.get("risk_tags"),
                    (String) row.get("payload_digest"),
                    actualPrevHash
            ));

            String storedHash = (String) row.get("entry_hash");
            if (!recomputed.equals(storedHash)) {
                return new VerificationReport(tenantId, false, seq - 1, seq,
                        "Tampered payload detected at seq=" + seq + ": stored hash does not match recomputed SHA-256.");
            }

            String checkpointSignature = (String) row.get("checkpoint_sig");
            boolean checkpointRequired = seq == 1L || seq % 100L == 0L;
            if (checkpointRequired || checkpointSignature != null) {
                String checkpointData = tenantId + ":" + seq + ":" + storedHash;
                if (auditSink == null || !auditSink.verifyCheckpoint(checkpointData, checkpointSignature)) {
                    return new VerificationReport(tenantId, false, seq - 1, seq,
                            "Missing or invalid Ed25519 checkpoint signature at seq=" + seq
                                    + "; configure a trusted public verification key.");
                }
            }

            expectedPrevHash = storedHash;
            expectedSeq++;
        }

        return new VerificationReport(tenantId, true, rows.size(), null, "All records cryptographically verified.");
    }
}