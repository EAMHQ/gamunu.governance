// SPDX-License-Identifier: Apache-2.0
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
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Service
@EnableScheduling
public class TenantPolicyCache {

    private static final Logger log = LoggerFactory.getLogger(TenantPolicyCache.class);

    public enum FailureMode { FAIL_OPEN, FAIL_CLOSED }
    public enum ChatbotState { ACTIVE, THROTTLED, REROUTE, KILLED }
    public enum ClearanceLevel { PUBLIC, INTERNAL, CONFIDENTIAL, RESTRICTED }

    public record TenantProfile(
            String tenantId,
            String displayName,
            String allowedEmailDomain,
            String mspParentId,
            boolean blockConsumerAccounts,
            boolean enforceApprovedModels,
            Set<String> allowedDepartments,
            String psaWebhookUrl
    ) {}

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
            ClearanceLevel requiredClearance,
            boolean allowAutonomousAgents,
            int version
    ) {}

    private final JdbcTemplate jdbcTemplate;
    private final AtomicBoolean dbReachable = new AtomicBoolean(true);
    private volatile Instant lastSuccessfulSync = Instant.EPOCH;

    private final Cache<String, TenantProfile> tenantCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofHours(24))
            .build();

    private final Cache<String, List<CompiledPolicy>> policyCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofHours(24))
            .build();

    public TenantPolicyCache(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    @Scheduled(fixedDelay = 5_000)
    public void refreshAllPolicies() {
        try {
            List<TenantProfile> tenants = jdbcTemplate.query("""
                    SELECT tenant_id, display_name, allowed_email_domain, msp_parent_id,
                           block_consumer_accounts, enforce_approved_models,
                           allowed_departments, psa_webhook_url
                    FROM tenants
                    WHERE active = TRUE
                    """,
                    (rs, rowNum) -> new TenantProfile(
                            rs.getString("tenant_id"),
                            rs.getString("display_name"),
                            rs.getString("allowed_email_domain").toLowerCase(),
                            rs.getString("msp_parent_id"),
                            rs.getBoolean("block_consumer_accounts"),
                            rs.getBoolean("enforce_approved_models"),
                            Arrays.stream(rs.getString("allowed_departments").split(","))
                                    .map(String::trim)
                                    .map(String::toUpperCase)
                                    .collect(Collectors.toSet()),
                            rs.getString("psa_webhook_url")
                    )
            );
            List<CompiledPolicy> all = jdbcTemplate.query("""
                    SELECT p.policy_id, p.tenant_id, p.policy_name, p.route_pattern,
                           p.failure_mode, p.chatbot_state, p.reroute_model,
                           p.max_rpm_per_user, p.redact_pii, p.required_clearance,
                           p.allow_autonomous_agents, p.policy_version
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
                            ClearanceLevel.valueOf(rs.getString("required_clearance")),
                            rs.getBoolean("allow_autonomous_agents"),
                            rs.getInt("policy_version")
                    )
            );

            Set<String> activeTenantIds = tenants.stream()
                    .map(TenantProfile::tenantId)
                    .collect(Collectors.toSet());
            var policiesByTenant = all.stream()
                    .collect(Collectors.groupingBy(CompiledPolicy::tenantId));
            tenants.forEach(t -> tenantCache.put(t.tenantId(), t));
            tenantCache.asMap().keySet().removeIf(tenantId -> !activeTenantIds.contains(tenantId));
            tenants.forEach(tenant -> policyCache.put(
                    tenant.tenantId(), policiesByTenant.getOrDefault(tenant.tenantId(), List.of())));
            policyCache.asMap().keySet().removeIf(tenantId -> !activeTenantIds.contains(tenantId));

            dbReachable.set(true);
            lastSuccessfulSync = Instant.now();
        } catch (Exception ex) {
            dbReachable.set(false);
            log.warn("Control-plane PostgreSQL unreachable ({}). Serving cached tenants/policies from RAM (lastSync={}).",
                    ex.getMessage(), lastSuccessfulSync);
        }
    }

    public Optional<TenantProfile> resolveTenant(String tenantId) {
        return Optional.ofNullable(tenantCache.getIfPresent(tenantId));
    }

    public Optional<CompiledPolicy> resolvePolicy(String tenantId, String model) {
        List<CompiledPolicy> policies = policyCache.getIfPresent(tenantId);
        if (policies == null || policies.isEmpty()) {
            return Optional.empty();
        }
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