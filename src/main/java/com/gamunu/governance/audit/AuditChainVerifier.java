// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.HashSet;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/audit")
public class AuditChainVerifier {

    private final JdbcTemplate jdbcTemplate;
    private final VerifiedCallerIdentity callerIdentity;
    private final HashChainedAuditSink auditSink;
    private final AuditCheckpointAnchor checkpointAnchor;

    @Autowired
    public AuditChainVerifier(
            JdbcTemplate jdbcTemplate,
            VerifiedCallerIdentity callerIdentity,
            HashChainedAuditSink auditSink,
            AuditCheckpointAnchor checkpointAnchor
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.callerIdentity = callerIdentity;
        this.auditSink = auditSink;
        this.checkpointAnchor = checkpointAnchor;
    }

    public AuditChainVerifier(JdbcTemplate jdbcTemplate, VerifiedCallerIdentity callerIdentity) {
        this(jdbcTemplate, callerIdentity, null, null);
    }

    public AuditChainVerifier(
            JdbcTemplate jdbcTemplate,
            VerifiedCallerIdentity callerIdentity,
            HashChainedAuditSink auditSink
    ) {
        this(jdbcTemplate, callerIdentity, auditSink, null);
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
        Map<Long, AuditCheckpointAnchor.SignedCheckpoint> externalCheckpoints;
        try {
            externalCheckpoints = checkpointAnchor != null && checkpointAnchor.isConfigured()
                    ? checkpointAnchor.readForTenant(tenantId)
                    : Map.of();
        } catch (RuntimeException ex) {
            return new VerificationReport(tenantId, false, 0, null,
                    "Could not read external audit checkpoints: " + ex.getMessage());
        }
        Set<Long> verifiedExternalSequences = new HashSet<>();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT audit_id::text, tenant_id, seq_num, trace_id, subject_id, model,
                       occurred_at, event_type, upstream_status, latency_ms, outcome, risk_tags,
                       privacy_mode, payload_digest, prev_hash, entry_hash, checkpoint_sig,
                       hash_version, checkpoint_key_id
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

            String storedHash = (String) row.get("entry_hash");
            int hashVersion = ((Number) row.get("hash_version")).intValue();
            String recomputed;
            if (hashVersion == 1) {
                recomputed = CryptoUtils.sha256Hex(HashChainedAuditSink.canonicalString(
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
            } else if (hashVersion == 2) {
                recomputed = CryptoUtils.sha256Hex(HashChainedAuditSink.canonicalBytesV2(
                        tenantId,
                        seq,
                        occurredAt(row.get("occurred_at")),
                        (String) row.get("audit_id"),
                        (String) row.get("trace_id"),
                        (String) row.get("subject_id"),
                        (String) row.get("model"),
                        (String) row.get("event_type"),
                        ((Number) row.get("upstream_status")).intValue(),
                        ((Number) row.get("latency_ms")).longValue(),
                        (String) row.get("outcome"),
                        (String) row.get("risk_tags"),
                        (String) row.get("privacy_mode"),
                        (String) row.get("payload_digest"),
                        actualPrevHash
                ));
            } else {
                return new VerificationReport(tenantId, false, seq - 1, seq,
                        "Unsupported audit hash version " + hashVersion + " at seq=" + seq);
            }

            if (!recomputed.equals(storedHash)) {
                return new VerificationReport(tenantId, false, seq - 1, seq,
                        "Tampered payload detected at seq=" + seq + ": stored hash does not match recomputed SHA-256.");
            }

            String checkpointSignature = (String) row.get("checkpoint_sig");
            boolean checkpointRequired = seq == 1L || seq % 100L == 0L;
            if (checkpointRequired || checkpointSignature != null) {
                boolean validSignature;
                Instant rowOccurredAt = hashVersion == 2 ? occurredAt(row.get("occurred_at")) : null;
                if (hashVersion == 1) {
                    String checkpointData = tenantId + ":" + seq + ":" + storedHash;
                    validSignature = auditSink != null
                            && auditSink.verifyCheckpoint(checkpointData, checkpointSignature,
                            (String) row.get("checkpoint_key_id"));
                } else {
                    validSignature = auditSink != null && auditSink.verifyCheckpoint(
                            tenantId, seq, storedHash, rowOccurredAt,
                            (String) row.get("checkpoint_key_id"), checkpointSignature);
                }
                if (!validSignature) {
                    return new VerificationReport(tenantId, false, seq - 1, seq,
                            "Missing or invalid Ed25519 checkpoint signature at seq=" + seq
                                    + "; configure a trusted public verification key.");
                }

                if (hashVersion == 2) {
                    AuditCheckpointAnchor.SignedCheckpoint external = externalCheckpoints.get(seq);
                    if (external == null
                            || !external.entryHash().equals(storedHash)
                            || !external.occurredAt().equals(rowOccurredAt)
                            || !external.keyId().equals(row.get("checkpoint_key_id"))
                            || !external.signature().equals(checkpointSignature)) {
                        return new VerificationReport(tenantId, false, seq - 1, seq,
                                "External checkpoint is missing or does not match the database at seq=" + seq);
                    }
                    verifiedExternalSequences.add(seq);
                }
            }

            expectedPrevHash = storedHash;
            expectedSeq++;
        }

        if (!verifiedExternalSequences.equals(externalCheckpoints.keySet())) {
            long firstUnmatched = externalCheckpoints.keySet().stream()
                    .filter(seq -> !verifiedExternalSequences.contains(seq))
                    .min(Long::compareTo)
                    .orElse(-1L);
            return new VerificationReport(tenantId, false, rows.size(),
                    firstUnmatched >= 0 ? firstUnmatched : null,
                    "External checkpoint has no matching verified database record at seq=" + firstUnmatched);
        }

        return new VerificationReport(tenantId, true, rows.size(), null, "All records cryptographically verified.");
    }

    private Instant occurredAt(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        throw new IllegalStateException("Unsupported occurred_at value from audit database");
    }
}