// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import com.gamunu.governance.compliance.FairnessAndDriftMonitorService;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = "gamunu.upstream.default-api-key=test-provider-key")
@ActiveProfiles("dev")
class AuditChainConcurrencyIntegrationTest {

    private static final int WRITER_COUNT = 4;
    private static final int EVENTS_PER_WRITER = 2_500;
    private static final int BATCH_SIZE = 100;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private FairnessAndDriftMonitorService driftMonitor;

    @Autowired
    private AuditCheckpointAnchor checkpointAnchor;

    @Autowired
    private VerifiedCallerIdentity callerIdentity;

    @Test
    void independentWritersAppendContiguousVerifiableChain() throws Exception {
        String tenantId = "audit-test-" + UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO tenants (tenant_id, display_name, allowed_email_domain)
                VALUES (?, 'Audit Concurrency Test', 'audit-test.example')
                """, tenantId);

        var signingKeys = CryptoUtils.generateEd25519KeyPair();
        String privateKey = java.util.Base64.getEncoder().encodeToString(signingKeys.getPrivate().getEncoded());
        String publicKey = java.util.Base64.getEncoder().encodeToString(signingKeys.getPublic().getEncoded());
        List<HashChainedAuditSink> writers = new ArrayList<>();
        for (int i = 0; i < WRITER_COUNT; i++) {
            writers.add(new HashChainedAuditSink(
                    jdbcTemplate, transactionManager, driftMonitor, checkpointAnchor,
                    privateKey, publicKey, "test-key", "", true));
        }

        var executor = Executors.newFixedThreadPool(WRITER_COUNT);
        try {
            List<Future<?>> writes = new ArrayList<>();
            for (int writer = 0; writer < WRITER_COUNT; writer++) {
                int writerId = writer;
                HashChainedAuditSink sink = writers.get(writer);
                writes.add(executor.submit(() -> appendWriterEvents(sink, tenantId, writerId)));
            }
            for (Future<?> write : writes) {
                write.get();
            }
        } finally {
            executor.shutdownNow();
        }

        long expectedCount = (long) WRITER_COUNT * EVENTS_PER_WRITER;
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE tenant_id = ?", Long.class, tenantId);
        Long minSeq = jdbcTemplate.queryForObject(
                "SELECT MIN(seq_num) FROM audit_events WHERE tenant_id = ?", Long.class, tenantId);
        Long maxSeq = jdbcTemplate.queryForObject(
                "SELECT MAX(seq_num) FROM audit_events WHERE tenant_id = ?", Long.class, tenantId);
        Long headSeq = jdbcTemplate.queryForObject(
                "SELECT last_seq FROM audit_chain_heads WHERE tenant_id = ?", Long.class, tenantId);

        assertEquals(expectedCount, count);
        assertEquals(1L, minSeq);
        assertEquals(expectedCount, maxSeq);
        assertEquals(expectedCount, headSeq);

        String incompleteTraceId = "interrupted-" + UUID.randomUUID();
        GovernanceContext incompleteContext = new GovernanceContext(
                incompleteTraceId, tenantId, "interrupted-writer", "audit-test-model", false,
                new HashMap<>());
        HashChainedAuditSink recoverySink = writers.getFirst();
        recoverySink.recordCompletion(incompleteContext, 200, 1, "REQUEST_AUTHORIZED");
        jdbcTemplate.update("""
                UPDATE audit_inflight_requests
                SET owner_id = 'previous-process', lease_expires_at = NOW() - INTERVAL '1 second'
                WHERE tenant_id = ? AND trace_id = ?
                """, tenantId, incompleteTraceId);
        recoverySink.markIncompleteRequestsAsAuditGaps();
        Integer gapCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM audit_events
                WHERE tenant_id = ? AND trace_id = ? AND outcome = 'AUDIT_GAP:completion_not_recorded'
                """, Integer.class, tenantId, incompleteTraceId);
        assertEquals(1, gapCount);

        AuditChainVerifier verifier = new AuditChainVerifier(
                jdbcTemplate, callerIdentity, writers.getFirst(), checkpointAnchor);
        AuditChainVerifier.VerificationReport report = verifier.verifyTenantChainForReport(tenantId);
        assertTrue(report.intact(), report.failureReason());
        assertEquals(expectedCount + 2, report.recordsVerified());

        InMemoryCheckpointAnchor recoveredAnchors = new InMemoryCheckpointAnchor();
        HashChainedAuditSink repairSink = new HashChainedAuditSink(
                jdbcTemplate, transactionManager, driftMonitor, recoveredAnchors,
                privateKey, publicKey, "test-key", "", true);
        Integer checkpointCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM audit_events
                WHERE tenant_id = ? AND hash_version = 2 AND checkpoint_sig IS NOT NULL
                """, Integer.class, tenantId);
        repairSink.repairTenantExternalCheckpoints(tenantId);
        assertEquals(checkpointCount, recoveredAnchors.readForTenant(tenantId).size());
        repairSink.repairTenantExternalCheckpoints(tenantId);
        assertEquals(checkpointCount, recoveredAnchors.readForTenant(tenantId).size());

        var untrustedKeys = CryptoUtils.generateEd25519KeyPair();
        String untrustedPrivateKey = java.util.Base64.getEncoder()
                .encodeToString(untrustedKeys.getPrivate().getEncoded());
        String untrustedPublicKey = java.util.Base64.getEncoder()
                .encodeToString(untrustedKeys.getPublic().getEncoded());
        InMemoryCheckpointAnchor rejectedAnchors = new InMemoryCheckpointAnchor();
        HashChainedAuditSink untrustedRepairSink = new HashChainedAuditSink(
                jdbcTemplate, transactionManager, driftMonitor, rejectedAnchors,
                untrustedPrivateKey, untrustedPublicKey, "test-key", "", true);
        assertThrows(IllegalStateException.class,
                () -> untrustedRepairSink.repairTenantExternalCheckpoints(tenantId));
        assertTrue(rejectedAnchors.readForTenant(tenantId).isEmpty());
    }

    private void appendWriterEvents(HashChainedAuditSink sink, String tenantId, int writerId) {
        for (int offset = 0; offset < EVENTS_PER_WRITER; offset += BATCH_SIZE) {
            List<GovernanceEvent> batch = new ArrayList<>(BATCH_SIZE);
            for (int i = offset; i < offset + BATCH_SIZE; i++) {
                String traceId = writerId + "-" + i + "-" + UUID.randomUUID();
                GovernanceContext context = new GovernanceContext(
                        traceId, tenantId, "writer-" + writerId, "audit-test-model", false,
                        new HashMap<>());
                batch.add(new GovernanceEvent(context, 200, i, "TEST_EVENT"));
            }
            sink.recordCompletions(batch);
        }
    }

    private static final class InMemoryCheckpointAnchor implements AuditCheckpointAnchor {

        private final Map<String, Map<Long, SignedCheckpoint>> checkpoints = new HashMap<>();

        @Override
        public void store(SignedCheckpoint checkpoint) {
            SignedCheckpoint existing = checkpoints
                    .computeIfAbsent(checkpoint.tenantId(), ignored -> new LinkedHashMap<>())
                    .putIfAbsent(checkpoint.sequence(), checkpoint);
            if (existing != null && !existing.equals(checkpoint)) {
                throw new IllegalStateException("Conflicting checkpoint in test anchor");
            }
        }

        @Override
        public Map<Long, SignedCheckpoint> readForTenant(String tenantId) {
            return Map.copyOf(checkpoints.getOrDefault(tenantId, Map.of()));
        }

        @Override
        public boolean isConfigured() {
            return true;
        }
    }
}
