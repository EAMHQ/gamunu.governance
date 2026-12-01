package com.gamunu.governance.audit;

import com.gamunu.governance.compliance.FairnessAndDriftMonitorService;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component("durableAuditSink")
public class HashChainedAuditSink implements GovernanceEventSink {

    private static final Logger log = LoggerFactory.getLogger(HashChainedAuditSink.class);
    public static final String GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000";
    private static final long CHECKPOINT_INTERVAL = 100L;

    private record ChainTip(long seqNum, String lastHash) {}

    private final JdbcTemplate jdbcTemplate;
    private final FairnessAndDriftMonitorService driftMonitor;
    private final PrivateKey checkpointSigningKey;
    private final PublicKey checkpointVerifyKey;
    private final ConcurrentHashMap<String, ChainTip> tenantChainTips = new ConcurrentHashMap<>();

    public HashChainedAuditSink(
            JdbcTemplate jdbcTemplate,
            FairnessAndDriftMonitorService driftMonitor,
            @Value("${gamunu.audit.signing-private-key-b64:}") String configuredPrivKeyB64,
            @Value("${gamunu.audit.signing-public-key-b64:}") String configuredPubKeyB64
    ) throws Exception {
        this.jdbcTemplate = jdbcTemplate;
        this.driftMonitor = driftMonitor;
        if (configuredPrivKeyB64 != null && !configuredPrivKeyB64.isBlank()) {
            this.checkpointSigningKey = CryptoUtils.decodeEd25519PrivateKey(configuredPrivKeyB64);
            this.checkpointVerifyKey = configuredPubKeyB64 != null && !configuredPubKeyB64.isBlank()
                    ? CryptoUtils.decodeEd25519PublicKey(configuredPubKeyB64)
                    : null;
        } else {
            // Auto-generates an ephemeral Ed25519 checkpoint key in local dev mode
            KeyPair kp = CryptoUtils.generateEd25519KeyPair();
            this.checkpointSigningKey = kp.getPrivate();
            this.checkpointVerifyKey = kp.getPublic();
            log.info("[AUDIT-SIGNING] Generated node Ed25519 checkpoint public key (Base64): {}",
                    Base64.getEncoder().encodeToString(checkpointVerifyKey.getEncoded()));
        }
    }

    @Override
    public void recordCompletion(GovernanceContext ctx, int upstreamStatus, long latencyMs, String outcome) {
        String tenantId = ctx.tenantId();
        // Synchronize per-tenant so sequence numbers and prev_hash links are strictly monotonic
        synchronized (tenantId.intern()) {
            ChainTip tip = tenantChainTips.computeIfAbsent(tenantId, this::loadLatestTipFromDb);
            long nextSeq = tip.seqNum() + 1;
            Instant now = Instant.now();
            String auditId = UUID.randomUUID().toString();
            String riskTags = ctx.attributes().getOrDefault("riskTags", outcome.startsWith("DENIED") ? "POLICY_VIOLATION" : "LOW_RISK");
            String privacyMode = ctx.attributes().getOrDefault("privacyMode", "METADATA_ONLY");
            String payloadDigest = CryptoUtils.sha256Hex(ctx.traceId() + ":" + ctx.requestedModel() + ":" + outcome);

            String canonicalRecord = canonicalString(
                    tenantId, nextSeq, auditId, ctx.traceId(), ctx.subjectId(),
                    ctx.requestedModel(), upstreamStatus, latencyMs, outcome, riskTags, payloadDigest, tip.lastHash()
            );
            String entryHash = CryptoUtils.sha256Hex(canonicalRecord);

            // Sign every 100th record (or every 1st record) as an Ed25519 cryptographic checkpoint
            String checkpointSig = (nextSeq == 1 || nextSeq % CHECKPOINT_INTERVAL == 0)
                    ? CryptoUtils.signEd25519(tenantId + ":" + nextSeq + ":" + entryHash, checkpointSigningKey)
                    : null;

            jdbcTemplate.update("""
                    INSERT INTO audit_events (
                        audit_id, tenant_id, seq_num, occurred_at, trace_id, subject_id,
                        model, upstream_status, latency_ms, outcome, risk_tags,
                        privacy_mode, payload_digest, prev_hash, entry_hash, checkpoint_sig
                    ) VALUES (?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    auditId, tenantId, nextSeq, Timestamp.from(now), ctx.traceId(), ctx.subjectId(),
                    ctx.requestedModel(), upstreamStatus, latencyMs, outcome, riskTags,
                    privacyMode, payloadDigest, tip.lastHash(), entryHash, checkpointSig
            );

            try {
                String detectedRiskTags = ctx.attributes().getOrDefault("riskTags", "");
                jdbcTemplate.update("""
                        UPDATE ai_assets
                        SET total_requests = total_requests + 1,
                            pii_incidents = pii_incidents
                                + CASE WHEN ? <> '' THEN 1 ELSE 0 END,
                            avg_latency_ms = ((avg_latency_ms * total_requests) + ?)
                                / (total_requests + 1),
                            updated_at = NOW()
                        WHERE tenant_id = ? AND LOWER(model_identifier) = LOWER(?)
                        """,
                        detectedRiskTags, latencyMs, tenantId,
                        ctx.attributes().getOrDefault("effectiveModel", ctx.requestedModel())
                );
            } catch (DataAccessException ex) {
                log.error("Failed to update AI inventory telemetry for tenant={} model={}: {}",
                        tenantId, ctx.requestedModel(), ex.getMessage());
            }

            tenantChainTips.put(tenantId, new ChainTip(nextSeq, entryHash));
        }
        driftMonitor.recordObservation(
                tenantId,
                ctx.requestedModel(),
                latencyMs,
                outcome,
                ctx.attributes().get("telemetrySample")
        );
    }

    public static String canonicalString(
            String tenantId, long seqNum, String auditId, String traceId, String subjectId,
            String model, int status, long latencyMs, String outcome, String riskTags,
            String payloadDigest, String prevHash
    ) {
        return String.join("|",
                tenantId, String.valueOf(seqNum), auditId, traceId, subjectId,
                model, String.valueOf(status), String.valueOf(latencyMs), outcome,
                riskTags, payloadDigest, prevHash
        );
    }

    private ChainTip loadLatestTipFromDb(String tenantId) {
        return jdbcTemplate.query("""
                SELECT seq_num, entry_hash
                FROM audit_events
                WHERE tenant_id = ?
                ORDER BY seq_num DESC
                LIMIT 1
                """,
                rs -> rs.next()
                        ? new ChainTip(rs.getLong("seq_num"), rs.getString("entry_hash"))
                        : new ChainTip(0L, GENESIS_HASH),
                tenantId
        );
    }

    public String getActivePublicKeyBase64() {
        return checkpointVerifyKey != null
                ? Base64.getEncoder().encodeToString(checkpointVerifyKey.getEncoded())
                : "UNAVAILABLE_CONFIGURE_GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64";
    }

    public boolean verifyCheckpoint(String data, String signature) {
        return checkpointVerifyKey != null
                && signature != null
                && CryptoUtils.verifyEd25519(data, signature, checkpointVerifyKey);
    }
}