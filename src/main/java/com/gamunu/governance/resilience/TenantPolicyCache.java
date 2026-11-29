package com.gamunu.governance.resilience;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@EnableScheduling
public class TenantPolicyCache {

    private static final Logger log = LoggerFactory.getLogger(TenantPolicyCache.class);

    public enum FailureMode { FAIL_OPEN, FAIL_CLOSED }
    public enum ChatbotState { ACTIVE, THROTTLED, REROUTE, KILLED }

    public record CompiledPolicy(
            String policyId,
            String tenantId,
            String policyName,
            String routePattern,
            FailureMode failureMode,
            ChatbotState chatbotState,
            String rerouteModel,
            int maxRpmPerUser,
            boolean redactPii,
            int version
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final AtomicBoolean dbReachable = new AtomicBoolean(true);
    private volatile Instant lastSuccessfulSync = Instant.EPOCH;

    // Hot Data-Plane cache: zero DB round-trips during user requests
    private final Cache<String, List<CompiledPolicy>> policyCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofHours(24)) // Long TTL so outages never wipe RAM!
            .build();

    public TenantPolicyCache(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    @Scheduled(fixedDelay = 5_000) // Refreshes every 5 seconds in background
    public void refreshAllPolicies() {
        try {
            List<CompiledPolicy> all = jdbcTemplate.query("""
                    SELECT p.policy_id, p.tenant_id, p.policy_name, p.route_pattern,
                           p.failure_mode, p.chatbot_state, p.reroute_model,
                           p.max_rpm_per_user, p.redact_pii, p.policy_version
                    FROM governance_policies p
                    JOIN tenants t ON p.tenant_id = t.tenant_id
                    WHERE t.active = TRUE
                    """,
                    (rs, rowNum) -> new CompiledPolicy(
                            rs.getString("policy_id"),
                            rs.getString("tenant_id"),
                            rs.getString("policy_name"),
                            rs.getString("route_pattern"),
                            FailureMode.valueOf(rs.getString("failure_mode")),
                            ChatbotState.valueOf(rs.getString("chatbot_state")),
                            rs.getString("reroute_model"),
                            rs.getInt("max_rpm_per_user"),
                            rs.getBoolean("redact_pii"),
                            rs.getInt("policy_version")
                    )
            );

            all.stream()
                    .collect(java.util.stream.Collectors.groupingBy(CompiledPolicy::tenantId))
                    .forEach(policyCache::put);

            dbReachable.set(true);
            lastSuccessfulSync = Instant.now();
        } catch (Exception ex) {
            // Self-healing: keep serving last-known-good policies from RAM!
            dbReachable.set(false);
            log.warn("Control-plane PostgreSQL unreachable ({}). Serving cached policies from RAM (lastSync={}).",
                    ex.getMessage(), lastSuccessfulSync);
        }
    }

    public Optional<CompiledPolicy> resolvePolicy(String tenantId, String model) {
        List<CompiledPolicy> policies = policyCache.getIfPresent(tenantId);
        if (policies == null || policies.isEmpty()) {
            return Optional.empty();
        }
        // Prefer specific model route pattern over wildcard '*'
        return policies.stream()
                .filter(p -> matchesPattern(p.routePattern(), model))
                .min((a, b) -> a.routePattern().equals("*") ? 1 : -1);
    }

    public boolean isControlPlaneHealthy() {
        return dbReachable.get();
    }

    private boolean matchesPattern(String pattern, String model) {
        if ("*".equals(pattern)) return true;
        if (model == null) return false;
        if (pattern.endsWith("*")) {
            return model.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return pattern.equalsIgnoreCase(model);
    }
}