// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import com.gamunu.governance.compliance.FairnessAndDriftMonitorService;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEvent;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.UUID;

@Component("durableAuditSink")
public class HashChainedAuditSink implements GovernanceEventSink {

    private static final Logger log = LoggerFactory.getLogger(HashChainedAuditSink.class);
    public static final String GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000";
    private static final long CHECKPOINT_INTERVAL = 100L;
    private static final short CURRENT_HASH_VERSION = 2;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final FairnessAndDriftMonitorService driftMonitor;
    private final AuditCheckpointAnchor checkpointAnchor;
    private final PrivateKey checkpointSigningKey;
    private final Map<String, PublicKey> checkpointVerifyKeys;
    private final String checkpointKeyId;
    private final LongAdder auditGapCount = new LongAdder();
    private final String instanceId = UUID.randomUUID().toString();

    @Autowired
    public HashChainedAuditSink(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            FairnessAndDriftMonitorService driftMonitor,
            AuditCheckpointAnchor checkpointAnchor,
            @Value("${gamunu.audit.signing-private-key-b64:}") String configuredPrivKeyB64,
            @Value("${gamunu.audit.signing-public-key-b64:}") String configuredPubKeyB64,
            @Value("${gamunu.audit.signing-key-id:v1}") String configuredKeyId,
            @Value("${gamunu.audit.verification-keys:}") String configuredVerificationKeys,
            @Value("${gamunu.audit.allow-ephemeral-signing:false}") boolean allowEphemeralSigning
    ) throws Exception {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.driftMonitor = driftMonitor;
        this.checkpointAnchor = checkpointAnchor;
        this.checkpointKeyId = configuredKeyId == null || configuredKeyId.isBlank()
                ? "v1"
                : configuredKeyId.trim();
        Map<String, PublicKey> verificationKeys = new HashMap<>();
        if (configuredPrivKeyB64 != null && !configuredPrivKeyB64.isBlank()) {
            this.checkpointSigningKey = CryptoUtils.decodeEd25519PrivateKey(configuredPrivKeyB64);
            if (configuredPubKeyB64 != null && !configuredPubKeyB64.isBlank()) {
                verificationKeys.put(
                        this.checkpointKeyId, CryptoUtils.decodeEd25519PublicKey(configuredPubKeyB64));
            }
        } else {
            // Auto-generates an ephemeral Ed25519 checkpoint key in local dev mode
            KeyPair kp = CryptoUtils.generateEd25519KeyPair();
            this.checkpointSigningKey = kp.getPrivate();
            verificationKeys.put(this.checkpointKeyId, kp.getPublic());
            log.info("[AUDIT-SIGNING] Generated node Ed25519 checkpoint public key (Base64): {}",
                    Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()));
        }
        if (configuredVerificationKeys != null && !configuredVerificationKeys.isBlank()) {
            for (String item : configuredVerificationKeys.split(",")) {
                String[] parts = item.trim().split("=", 2);
                if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
                    throw new IllegalArgumentException(
                            "Audit verification keys must be comma-separated keyId=base64DER entries");
                }
                verificationKeys.put(parts[0].trim(), CryptoUtils.decodeEd25519PublicKey(parts[1].trim()));
            }
        }
        this.checkpointVerifyKeys = Map.copyOf(verificationKeys);
        if (!allowEphemeralSigning) {
            if (!checkpointAnchor.isConfigured()) {
                throw new IllegalStateException(
                        "Configure persistent independent audit checkpoint storage before starting the gateway");
            }
            if (configuredPrivKeyB64 == null || configuredPrivKeyB64.isBlank()) {
                throw new IllegalStateException(
                        "Configure a stable Ed25519 audit signing key outside the development profile");
            }
            PublicKey activeKey = this.checkpointVerifyKeys.get(this.checkpointKeyId);
            if (activeKey == null || !CryptoUtils.verifyEd25519(
                    "audit-signing-key-self-test",
                    CryptoUtils.signEd25519("audit-signing-key-self-test", this.checkpointSigningKey),
                    activeKey)) {
                throw new IllegalStateException(
                        "The active audit signing key ID must have a matching trusted public verification key");
            }
        }
    }

    public HashChainedAuditSink(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            FairnessAndDriftMonitorService driftMonitor,
            String configuredPrivKeyB64,
            String configuredPubKeyB64
    ) throws Exception {
        this(jdbcTemplate, transactionManager, driftMonitor,
                new FileAuditCheckpointAnchor(""), configuredPrivKeyB64, configuredPubKeyB64,
                "v1", "", true);
    }

    @Override
    public void recordCompletion(GovernanceContext ctx, int upstreamStatus, long latencyMs, String outcome) {
        recordCompletions(List.of(new GovernanceEvent(ctx, upstreamStatus, latencyMs, outcome)));
    }

    @Override
    public void recordCompletions(List<GovernanceEvent> events) {
        Map<String, List<GovernanceEvent>> byTenant = new LinkedHashMap<>();
        for (GovernanceEvent event : events) {
            byTenant.computeIfAbsent(event.context().tenantId(), ignored -> new ArrayList<>()).add(event);
        }

        List<GovernanceEvent> appendedEvents = new ArrayList<>();
        byTenant.forEach((tenantId, tenantEvents) ->
                appendedEvents.addAll(appendTenantBatch(tenantId, tenantEvents)));
        events.forEach(this::anchorCheckpointIfPresent);
        appendedEvents.forEach(this::recordTelemetry);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void markIncompleteRequestsAsAuditGaps() {
        List<GovernanceContext> incomplete;
        try {
            jdbcTemplate.update("""
                    UPDATE audit_inflight_requests
                    SET lease_expires_at = NOW() + INTERVAL '5 minutes'
                    WHERE owner_id = ?
                    """, instanceId);
            incomplete = jdbcTemplate.query("""
                    SELECT accepted.tenant_id, accepted.trace_id, accepted.subject_id, accepted.model
                    FROM audit_inflight_requests inflight
                    JOIN audit_events accepted
                      ON accepted.tenant_id = inflight.tenant_id
                     AND accepted.trace_id = inflight.trace_id
                    WHERE inflight.lease_expires_at < NOW()
                      AND (accepted.outcome = 'REQUEST_AUTHORIZED'
                           OR accepted.outcome LIKE 'MCP_TOOL_CALL_AUTHORIZED:%')
                      AND NOT EXISTS (
                          SELECT 1 FROM audit_events terminal
                          WHERE terminal.tenant_id = inflight.tenant_id
                            AND terminal.trace_id = inflight.trace_id
                            AND terminal.outcome NOT LIKE 'REQUEST_AUTHORIZED%'
                            AND terminal.outcome NOT LIKE 'MCP_TOOL_CALL_AUTHORIZED:%'
                      )
                    ORDER BY inflight.lease_expires_at
                    LIMIT 1000
                    """, (rs, rowNum) -> new GovernanceContext(
                    rs.getString("trace_id"),
                    rs.getString("tenant_id"),
                    rs.getString("subject_id"),
                    rs.getString("model"),
                    false,
                    new HashMap<>()));
        } catch (RuntimeException ex) {
            log.error("Could not scan for incomplete audit events", ex);
            return;
        }

        for (GovernanceContext context : incomplete) {
            try {
                recordCompletion(context, 503, 0, "AUDIT_GAP:completion_not_recorded");
                auditGapCount.increment();
                log.error("Recorded AUDIT_GAP marker for traceId={}", context.traceId());
            } catch (RuntimeException ex) {
                log.error("Could not persist AUDIT_GAP marker for traceId={}", context.traceId(), ex);
            }
        }
    }

    public long getAuditGapCount() {
        return auditGapCount.sum();
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void repairMissingExternalCheckpoints() {
        if (!checkpointAnchor.isConfigured()) {
            return;
        }
        try {
            List<String> tenantIds = jdbcTemplate.queryForList("""
                    SELECT DISTINCT tenant_id
                    FROM audit_events
                    WHERE hash_version = 2 AND checkpoint_sig IS NOT NULL
                    """, String.class);
            for (String tenantId : tenantIds) {
                try {
                    repairTenantExternalCheckpoints(tenantId);
                } catch (RuntimeException ex) {
                    log.error("Could not reconcile external audit checkpoints for tenant={}", tenantId, ex);
                }
            }
        } catch (RuntimeException ex) {
            log.error("Could not list tenants with signed audit checkpoints", ex);
        }
    }

    void repairTenantExternalCheckpoints(String tenantId) {
        Map<Long, AuditCheckpointAnchor.SignedCheckpoint> tenantAnchors =
                new HashMap<>(checkpointAnchor.readForTenant(tenantId));
        List<AuditCheckpointAnchor.SignedCheckpoint> checkpoints = jdbcTemplate.query("""
                    SELECT tenant_id, seq_num, occurred_at, entry_hash, checkpoint_key_id, checkpoint_sig
                    FROM audit_events
                    WHERE tenant_id = ? AND hash_version = 2 AND checkpoint_sig IS NOT NULL
                    ORDER BY seq_num
                    """, (rs, rowNum) -> new AuditCheckpointAnchor.SignedCheckpoint(
                    rs.getString("tenant_id"),
                    rs.getLong("seq_num"),
                    rs.getTimestamp("occurred_at").toInstant(),
                    rs.getString("entry_hash"),
                    rs.getString("checkpoint_key_id"),
                    rs.getString("checkpoint_sig")), tenantId);

        for (AuditCheckpointAnchor.SignedCheckpoint checkpoint : checkpoints) {
            AuditCheckpointAnchor.SignedCheckpoint existing =
                    tenantAnchors.get(checkpoint.sequence());
            if (existing != null) {
                if (!existing.equals(checkpoint)) {
                    throw new IllegalStateException(
                            "External checkpoint conflicts with database record for tenant="
                                    + checkpoint.tenantId() + " sequence=" + checkpoint.sequence());
                }
                continue;
            }
            if (!verifyCheckpoint(
                    checkpoint.tenantId(),
                    checkpoint.sequence(),
                    checkpoint.entryHash(),
                    checkpoint.occurredAt(),
                    checkpoint.keyId(),
                    checkpoint.signature())) {
                throw new IllegalStateException(
                        "Refusing to anchor invalid database checkpoint for tenant="
                                + checkpoint.tenantId() + " sequence=" + checkpoint.sequence());
            }
            checkpointAnchor.store(checkpoint);
            tenantAnchors.put(checkpoint.sequence(), checkpoint);
        }
    }

    private List<GovernanceEvent> appendTenantBatch(String tenantId, List<GovernanceEvent> events) {
        List<GovernanceEvent> appended = transactionTemplate.execute(transactionStatus -> {
            List<GovernanceEvent> newEvents = new ArrayList<>();
            jdbcTemplate.execute("SET LOCAL lock_timeout = '2s'");
            jdbcTemplate.update("""
                    INSERT INTO audit_chain_heads (tenant_id, last_seq, last_hash)
                    VALUES (?, 0, ?)
                    ON CONFLICT (tenant_id) DO NOTHING
                    """, tenantId, GENESIS_HASH);

            Map<String, Object> head = jdbcTemplate.queryForMap("""
                    SELECT last_seq, last_hash
                    FROM audit_chain_heads
                    WHERE tenant_id = ?
                    FOR UPDATE
                    """, tenantId);
            long nextSeq = ((Number) head.get("last_seq")).longValue();
            String previousHash = (String) head.get("last_hash");
            List<GovernanceEvent> pendingEvents = new ArrayList<>();
            for (GovernanceEvent event : events) {
                Boolean alreadyAppended = jdbcTemplate.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM audit_events WHERE audit_id = ?::uuid)",
                        Boolean.class, event.eventId());
                if (!Boolean.TRUE.equals(alreadyAppended)) {
                    pendingEvents.add(event);
                }
            }

            for (int eventIndex = 0; eventIndex < pendingEvents.size(); eventIndex++) {
                GovernanceEvent event = pendingEvents.get(eventIndex);
                nextSeq++;
                GovernanceContext ctx = event.context();
                Instant occurredAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
                String auditId = event.eventId();
                String riskTags = ctx.attributes().getOrDefault(
                        "riskTags", event.outcome().startsWith("DENIED") ? "POLICY_VIOLATION" : "LOW_RISK");
                String privacyMode = ctx.attributes().getOrDefault("privacyMode", "METADATA_ONLY");
                String payloadDigest = CryptoUtils.sha256Hex(
                        ctx.traceId() + ":" + ctx.requestedModel() + ":" + event.outcome());
                String eventType = "GOVERNANCE_DECISION";
                boolean checkpoint = eventIndex == events.size() - 1
                        || nextSeq == 1
                        || nextSeq % CHECKPOINT_INTERVAL == 0;

                String entryHash = CryptoUtils.sha256Hex(canonicalBytesV2(
                        tenantId, nextSeq, occurredAt, auditId, ctx.traceId(), ctx.subjectId(),
                        ctx.requestedModel(), eventType, event.status(), event.latencyMs(),
                        event.outcome(), riskTags, privacyMode, payloadDigest, previousHash));
                String checkpointSignature = checkpoint
                        ? CryptoUtils.signEd25519(
                                checkpointSignaturePayload(
                                        tenantId, nextSeq, entryHash, occurredAt, checkpointKeyId),
                                checkpointSigningKey)
                        : null;

                jdbcTemplate.update("""
                        INSERT INTO audit_events (
                            audit_id, tenant_id, seq_num, occurred_at, trace_id, subject_id,
                            model, event_type, upstream_status, latency_ms, outcome, risk_tags,
                            privacy_mode, payload_digest, prev_hash, entry_hash, checkpoint_sig,
                            hash_version, checkpoint_key_id
                        ) VALUES (?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        auditId, tenantId, nextSeq, Timestamp.from(occurredAt), ctx.traceId(), ctx.subjectId(),
                        ctx.requestedModel(), eventType, event.status(), event.latencyMs(), event.outcome(),
                        riskTags, privacyMode, payloadDigest, previousHash, entryHash, checkpointSignature,
                        CURRENT_HASH_VERSION, checkpointKeyId
                );
                if (isAuthorizationEvent(event.outcome())) {
                    jdbcTemplate.update("""
                            INSERT INTO audit_inflight_requests (
                                tenant_id, trace_id, owner_id, lease_expires_at
                            ) VALUES (?, ?, ?, NOW() + INTERVAL '5 minutes')
                            ON CONFLICT (tenant_id, trace_id) DO UPDATE
                            SET owner_id = EXCLUDED.owner_id,
                                lease_expires_at = EXCLUDED.lease_expires_at
                            """, tenantId, ctx.traceId(), instanceId);
                } else {
                    jdbcTemplate.update("""
                            DELETE FROM audit_inflight_requests
                            WHERE tenant_id = ? AND trace_id = ?
                            """, tenantId, ctx.traceId());
                }
                newEvents.add(event);
                previousHash = entryHash;
            }

            jdbcTemplate.update("""
                    UPDATE audit_chain_heads
                    SET last_seq = ?, last_hash = ?, updated_at = NOW()
                    WHERE tenant_id = ?
                    """, nextSeq, previousHash, tenantId);
            return newEvents;
        });
        return appended == null ? List.of() : appended;
    }

    private boolean isAuthorizationEvent(String outcome) {
        return "REQUEST_AUTHORIZED".equals(outcome)
                || outcome.startsWith("MCP_TOOL_CALL_AUTHORIZED:");
    }

    private void anchorCheckpointIfPresent(GovernanceEvent event) {
        List<AuditCheckpointAnchor.SignedCheckpoint> checkpoints = jdbcTemplate.query("""
                SELECT tenant_id, seq_num, occurred_at, entry_hash, checkpoint_key_id, checkpoint_sig
                FROM audit_events
                WHERE audit_id = ?::uuid AND checkpoint_sig IS NOT NULL
                """,
                (rs, rowNum) -> new AuditCheckpointAnchor.SignedCheckpoint(
                        rs.getString("tenant_id"),
                        rs.getLong("seq_num"),
                        rs.getTimestamp("occurred_at").toInstant(),
                        rs.getString("entry_hash"),
                        rs.getString("checkpoint_key_id"),
                        rs.getString("checkpoint_sig")
                ),
                event.eventId());
        checkpoints.forEach(checkpointAnchor::store);
    }

    private void recordTelemetry(GovernanceEvent event) {
        GovernanceContext ctx = event.context();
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
                    detectedRiskTags, event.latencyMs(), ctx.tenantId(),
                    ctx.attributes().getOrDefault("effectiveModel", ctx.requestedModel())
            );
        } catch (RuntimeException ex) {
            log.error("Failed to update AI inventory telemetry for tenant={} model={}: {}",
                    ctx.tenantId(), ctx.requestedModel(), ex.getMessage());
        }
        driftMonitor.recordObservation(
                ctx.tenantId(),
                ctx.requestedModel(),
                event.latencyMs(),
                event.outcome(),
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

    public static byte[] canonicalBytesV2(
            String tenantId, long seqNum, Instant occurredAt, String auditId, String traceId,
            String subjectId, String model, String eventType, int status, long latencyMs,
            String outcome, String riskTags, String privacyMode, String payloadDigest, String prevHash
    ) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                writeField(output, tenantId);
                writeField(output, Long.toString(seqNum));
                writeField(output, occurredAt.truncatedTo(ChronoUnit.MICROS).toString());
                writeField(output, auditId);
                writeField(output, traceId);
                writeField(output, subjectId);
                writeField(output, model);
                writeField(output, eventType);
                writeField(output, Integer.toString(status));
                writeField(output, Long.toString(latencyMs));
                writeField(output, outcome);
                writeField(output, riskTags);
                writeField(output, privacyMode);
                writeField(output, payloadDigest);
                writeField(output, prevHash);
            }
            return bytes.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Could not encode audit record", ex);
        }
    }

    private static void writeField(DataOutputStream output, String field) throws IOException {
        if (field == null) {
            output.writeInt(-1);
            return;
        }
        byte[] encoded = field.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        output.writeInt(encoded.length);
        output.write(encoded);
    }

    public String getActivePublicKeyBase64() {
        PublicKey activeKey = checkpointVerifyKeys.get(checkpointKeyId);
        return activeKey != null
                ? Base64.getEncoder().encodeToString(activeKey.getEncoded())
                : "UNAVAILABLE_CONFIGURE_GAMUNU_AUDIT_SIGNING_PUBLIC_KEY_B64";
    }

    public boolean verifyCheckpoint(String data, String signature) {
        return verifyCheckpoint(data, signature, checkpointKeyId);
    }

    public boolean verifyCheckpoint(
            String tenantId,
            long sequence,
            String entryHash,
            Instant occurredAt,
            String keyId,
            String signature
    ) {
        PublicKey verificationKey = checkpointVerifyKeys.get(keyId);
        return verificationKey != null
                && signature != null
                && CryptoUtils.verifyEd25519(
                        checkpointSignaturePayload(tenantId, sequence, entryHash, occurredAt, keyId),
                        signature, verificationKey);
    }

    public boolean verifyCheckpoint(String data, String signature, String keyId) {
        PublicKey verificationKey = checkpointVerifyKeys.get(keyId);
        if (verificationKey == null && (keyId == null || "legacy-v1".equals(keyId))) {
            verificationKey = checkpointVerifyKeys.get(checkpointKeyId);
        }
        return verificationKey != null && signature != null
                && CryptoUtils.verifyEd25519(data, signature, verificationKey);
    }

    public static String checkpointSignaturePayload(
            String tenantId, long sequence, String entryHash, Instant occurredAt, String keyId
    ) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                writeField(output, tenantId);
                writeField(output, Long.toString(sequence));
                writeField(output, entryHash);
                writeField(output, occurredAt.truncatedTo(ChronoUnit.MICROS).toString());
                writeField(output, keyId);
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray());
        } catch (IOException ex) {
            throw new IllegalStateException("Could not encode audit checkpoint", ex);
        }
    }

    public boolean hasExternalCheckpointAnchor() {
        return checkpointAnchor.isConfigured();
    }
}