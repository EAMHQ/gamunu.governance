// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.resilience;

import com.gamunu.governance.inventory.AiInventoryService;
import com.gamunu.governance.identity.HardTenantAndAbacGuard;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.proxy.spi.GovernanceContracts.*;
import com.gamunu.governance.redaction.InboundPromptSanitizer;
import com.gamunu.governance.resilience.TenantPolicyCache.*;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Primary
@Component
public class SelfHealingPolicyEngine implements PolicyEvaluator {

    private static final Logger log = LoggerFactory.getLogger(SelfHealingPolicyEngine.class);

    private final TenantPolicyCache policyCache;
    private final VerifiedCallerIdentity callerIdentity;
    private final HardTenantAndAbacGuard abacGuard;
    private final InboundPromptSanitizer promptSanitizer;
    private final AiInventoryService inventoryService;
    private final CircuitBreaker upstreamBreaker;
    private final Bulkhead concurrencyBulkhead;
    private final Cache<String, RequestWindow> requestWindows = Caffeine.newBuilder()
            .maximumSize(100_000)
            .expireAfterAccess(Duration.ofMinutes(2))
            .build();

    private static final class RequestWindow {
        private long minute = -1;
        private int requestCount;

        synchronized boolean tryAcquire(long currentMinute, int limit) {
            if (minute != currentMinute) {
                minute = currentMinute;
                requestCount = 0;
            }
            if (requestCount >= limit) {
                return false;
            }
            requestCount++;
            return true;
        }
    }

    public SelfHealingPolicyEngine(
            TenantPolicyCache policyCache,
            VerifiedCallerIdentity callerIdentity,
            HardTenantAndAbacGuard abacGuard,
            InboundPromptSanitizer promptSanitizer,
            AiInventoryService inventoryService
    ) {
        this.policyCache = policyCache;
        this.callerIdentity = callerIdentity;
        this.abacGuard = abacGuard;
        this.promptSanitizer = promptSanitizer;
        this.inventoryService = inventoryService;

        this.upstreamBreaker = CircuitBreaker.of("llm-upstream", CircuitBreakerConfig.custom()
                .failureRateThreshold(50.0f)
                .slidingWindowSize(20)
                .minimumNumberOfCalls(5)
                .waitDurationInOpenState(Duration.ofSeconds(15))
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());

        this.concurrencyBulkhead = Bulkhead.of("gateway-bulkhead", BulkheadConfig.custom()
                .maxConcurrentCalls(2_000)
                .maxWaitDuration(Duration.ofMillis(25))
                .build());
    }

    @Override
    public PolicyDecision evaluatePreFlight(GovernanceContext ctx, Map<String, Object> payload) {
        if (ctx.requestedModel() == null || ctx.requestedModel().isBlank()) {
            return new PolicyDecision.Deny(400, "missing_model", "Request must specify a valid 'model' field.");
        }

        // 1. Resolve cryptographically verified JWT claims
        Optional<CallerClaims> callerOpt = callerIdentity.currentCaller(
                ctx.attributes().getOrDefault("clientSurface", "UNKNOWN")
        );
        if (callerOpt.isEmpty()) {
            return new PolicyDecision.Deny(401, "unauthenticated_caller",
                    "Valid corporate OIDC Bearer token is required.");
        }

        CallerClaims caller = callerOpt.get();
        Optional<TenantProfile> tenantOpt = policyCache.resolveTenant(caller.tenantId());
        Optional<CompiledPolicy> policyOpt = policyCache.resolvePolicy(caller.tenantId(), ctx.requestedModel());
        FailureMode effectiveFailureMode = policyOpt.map(CompiledPolicy::failureMode)
                .orElse(FailureMode.FAIL_CLOSED);

        try {
            if (tenantOpt.isEmpty() || policyOpt.isEmpty()) {
                return new PolicyDecision.Deny(403, "unregistered_tenant",
                        "Tenant '" + caller.tenantId() + "' is not active or has no bound governance policy.");
            }

            TenantProfile tenant = tenantOpt.get();
            CompiledPolicy policy = policyOpt.get();

            // 2. Hard Tenant Boundary (Blocks Personal Accounts) + In-Memory Claims ABAC
            Optional<PolicyDecision.Deny> identityViolation =
                    abacGuard.evaluateIdentityAndAbac(caller, tenant, policy);
            if (identityViolation.isPresent()) {
                return identityViolation.get();
            }

            // 3. Remote Chatbot Control (Kill-Switch & Live Rerouting)
            if (policy.chatbotState() == ChatbotState.KILLED) {
                return new PolicyDecision.Deny(423, "chatbot_suspended_by_admin",
                        "This AI assistant has been temporarily paused by your Governance Administrator.");
            }

            String rateLimitKey = caller.tenantId() + ":" + caller.subject();
            long currentMinute = System.currentTimeMillis() / 60_000;
            boolean withinRateLimit = requestWindows.get(rateLimitKey, ignored -> new RequestWindow())
                    .tryAcquire(currentMinute, policy.maxRpmPerUser());
            if (!withinRateLimit) {
                return new PolicyDecision.Deny(429, "user_rate_limit_exceeded",
                        policy.chatbotState() == ChatbotState.THROTTLED
                                ? "This AI assistant is throttled. Retry after the current rate-limit window."
                                : "The per-user request limit has been reached. Retry after the current rate-limit window.");
            }

            if (policy.chatbotState() == ChatbotState.REROUTE && policy.rerouteModel() != null) {
                payload.put("model", policy.rerouteModel());
            }

            Object effectiveModelValue = payload.get("model");
            String effectiveModel = effectiveModelValue instanceof String value
                    ? value
                    : ctx.requestedModel();
            Optional<PolicyDecision.Deny> lifecycleViolation = inventoryService.checkLifecycleGate(
                    caller.tenantId(), effectiveModel, tenant.enforceApprovedModels());
            if (lifecycleViolation.isPresent()) {
                return lifecycleViolation.get();
            }

            // 4. Inbound DLP & PII Scrubbing before external LLM egress
            Optional<PolicyDecision.Deny> dlpViolation =
                    promptSanitizer.sanitizeInboundMessages(ctx, payload, policy.redactPii());
            if (dlpViolation.isPresent()) {
                return dlpViolation.get();
            }

            return new PolicyDecision.Allow(
                    policy.policyName() + ":v" + policy.version(),
                    policy.redactPii()
            );
        } catch (Exception unexpected) {
            log.error("Policy evaluation exception for traceId={}: {}", ctx.traceId(), unexpected.getMessage());
            return applyFailureMode(effectiveFailureMode, ctx, "policy_engine_error",
                    "Governance policy engine encountered an internal fault.");
        }
    }

    private PolicyDecision applyFailureMode(FailureMode mode, GovernanceContext ctx, String code, String reason) {
        if (mode == FailureMode.FAIL_OPEN) {
            log.warn("[FAIL-OPEN] Allowing traceId={} despite {} ({})", ctx.traceId(), code, reason);
            return new PolicyDecision.Allow("fail-open-degraded", true);
        }
        return new PolicyDecision.Deny(503, code, reason + " (Policy enforced FAIL_CLOSED).");
    }

    @Override
    public boolean tryAcquireUpstreamPermission() {
        if (!concurrencyBulkhead.tryAcquirePermission()) {
            return false;
        }
        if (!upstreamBreaker.tryAcquirePermission()) {
            concurrencyBulkhead.releasePermission();
            return false;
        }
        return true;
    }

    @Override
    public void recordUpstreamResult(boolean successful, long durationNanos) {
        if (successful) {
            upstreamBreaker.onSuccess(durationNanos, TimeUnit.NANOSECONDS);
        } else {
            upstreamBreaker.onError(durationNanos, TimeUnit.NANOSECONDS,
                    new IllegalStateException("Upstream AI request failed"));
        }
    }

    @Override
    public void releaseUpstreamPermission() {
        concurrencyBulkhead.releasePermission();
    }

    public CircuitBreaker getUpstreamBreaker() {
        return upstreamBreaker;
    }
}