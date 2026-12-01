// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.compliance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;

@Service
public class FairnessAndDriftMonitorService {

    private static final Logger log = LoggerFactory.getLogger(FairnessAndDriftMonitorService.class);

    // Lightweight lexical fairness/bias indicator pattern for asynchronous screening
    private static final Pattern BIAS_MARKER_PATTERN = Pattern.compile(
            "(?i)\\b(inferior\\s+race|unfit\\s+due\\s+to\\s+gender|discriminate\\s+against\\s+protected)\\b"
    );

    private static final class WindowBucket {
        final LongAdder requests = new LongAdder();
        final LongAdder refusals = new LongAdder();
        final LongAdder biasHits = new LongAdder();
        final LongAdder totalLatencyMs = new LongAdder();
    }

    private final JdbcTemplate jdbcTemplate;
    private final ConcurrentHashMap<String, WindowBucket> liveBuckets = new ConcurrentHashMap<>();

    public FairnessAndDriftMonitorService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Called by the asynchronous audit worker; lock-free counters minimize worker-thread contention.
     */
    public void recordObservation(
            String tenantId,
            String modelIdentifier,
            long latencyMs,
            String outcome,
            String optionalTextSample
    ) {
        if (tenantId == null || modelIdentifier == null) return;

        String key = tenantId + "|" + modelIdentifier;
        WindowBucket bucket = liveBuckets.computeIfAbsent(key, k -> new WindowBucket());
        bucket.requests.increment();
        bucket.totalLatencyMs.add(Math.max(0L, latencyMs));

        if (outcome != null && (outcome.startsWith("DENIED") || outcome.contains("REFUSAL"))) {
            bucket.refusals.increment();
        }

        if (optionalTextSample != null && BIAS_MARKER_PATTERN.matcher(optionalTextSample).find()) {
            bucket.biasHits.increment();
        }
    }

    /**
     * Runs every 10 seconds in the background to compare live window metrics against stored baselines.
     */
    @Scheduled(fixedDelay = 10_000)
    public void evaluateDriftAndFairnessWindows() {
        if (liveBuckets.isEmpty()) return;

        for (Map.Entry<String, WindowBucket> entry : liveBuckets.entrySet()) {
            String[] parts = entry.getKey().split("\\|", 2);
            if (parts.length != 2) continue;

            String tenantId = parts[0];
            String model = parts[1];
            WindowBucket bucket = entry.getValue();

            long count = bucket.requests.sumThenReset();
            if (count == 0) continue;

            long totalLat = bucket.totalLatencyMs.sumThenReset();
            long refusals = bucket.refusals.sumThenReset();
            long biasHits = bucket.biasHits.sumThenReset();

            double avgLatency = (double) totalLat / count;
            double refusalRate = (double) refusals / count;

            try {
                evaluateAgainstBaseline(tenantId, model, count, avgLatency, refusalRate, biasHits);
            } catch (Exception ex) {
                log.warn("Background drift evaluation skipped for {}: {}", entry.getKey(), ex.getMessage());
            }
        }
    }

    private void evaluateAgainstBaseline(
            String tenantId,
            String model,
            long windowCount,
            double observedLatency,
            double observedRefusalRate,
            long biasHits
    ) {
        // 1. Immediate Fairness / Bias Alert if any marker triggered
        if (biasHits > 0) {
            createAlert(tenantId, model, "FAIRNESS_BIAS_MARKER", "CRITICAL",
                    biasHits, 0.0,
                    "Detected " + biasHits + " fairness/bias policy marker(s) across " + windowCount + " sampled interactions.");
        }

        // 2. Load or initialize baseline
        List<Map<String, Object>> baselines = jdbcTemplate.queryForList("""
                SELECT baseline_latency_ms, baseline_refusal_rate
                FROM telemetry_baselines
                WHERE tenant_id = ? AND model_identifier = ?
                """, tenantId, model);

        if (baselines.isEmpty()) {
            jdbcTemplate.update("""
                    INSERT INTO telemetry_baselines (tenant_id, model_identifier, baseline_latency_ms, baseline_refusal_rate, sample_count)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT DO NOTHING
                    """, tenantId, model, Math.max(100.0, observedLatency), observedRefusalRate, windowCount);
            return;
        }

        double baseLatency = ((Number) baselines.get(0).get("baseline_latency_ms")).doubleValue();
        double baseRefusal = ((Number) baselines.get(0).get("baseline_refusal_rate")).doubleValue();

        // 3. Latency Drift Check (> 2.0x baseline)
        if (baseLatency > 0 && observedLatency > baseLatency * 2.0) {
            createAlert(tenantId, model, "LATENCY_DRIFT", "HIGH",
                    observedLatency, baseLatency,
                    String.format("Average latency drifted to %.1f ms (baseline: %.1f ms).", observedLatency, baseLatency));
        }

        // 4. Refusal-Rate Spike Check (> 25% refusal rate and > 2x baseline)
        if (windowCount >= 3 && observedRefusalRate > 0.25 && observedRefusalRate > baseRefusal * 2.0) {
            createAlert(tenantId, model, "REFUSAL_SPIKE", "HIGH",
                    observedRefusalRate, baseRefusal,
                    String.format("Refusal/denial rate spiked to %.0f%% (baseline: %.0f%%).",
                            observedRefusalRate * 100, baseRefusal * 100));
        }
    }

    private void createAlert(
            String tenantId,
            String model,
            String alertType,
            String severity,
            double observed,
            double baseline,
            String details
    ) {
        jdbcTemplate.update("""
                INSERT INTO drift_and_bias_alerts (
                    alert_id, tenant_id, model_identifier, alert_type, severity,
                    observed_value, baseline_value, details
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), tenantId, model, alertType, severity, observed, baseline, details
        );
        log.warn("[DRIFT-BIAS-ALERT] tenant={} model={} type={} -> {}", tenantId, model, alertType, details);
    }
}