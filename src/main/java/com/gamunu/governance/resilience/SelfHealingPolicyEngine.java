package com.gamunu.governance.resilience;

import com.gamunu.governance.proxy.spi.GovernanceContracts.*;
import com.gamunu.governance.resilience.TenantPolicyCache.*;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

@Primary
@Component
public class SelfHealingPolicyEngine implements PolicyEvaluator {

    private static final Logger log = LoggerFactory.getLogger(SelfHealingPolicyEngine.class);

    private final TenantPolicyCache policyCache;
    private final CircuitBreaker upstreamBreaker;
    private final Bulkhead concurrencyBulkhead;

    public SelfHealingPolicyEngine(TenantPolicyCache policyCache) {
        this.policyCache = policyCache;

        // Trips OPEN if >= 50% of last 20 upstream LLM calls fail; auto-recovers after 15s
        this.upstreamBreaker = CircuitBreaker.of("llm-upstream", CircuitBreakerConfig.custom()
                .failureRateThreshold(50.0f)
                .slidingWindowSize(20)
                .minimumNumberOfCalls(5)
                .waitDurationInOpenState(Duration.ofSeconds(15))
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());

        // Protects JVM heap by capping concurrent heavy requests at 2,000 per pod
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

        Optional<CompiledPolicy> policyOpt = policyCache.resolvePolicy(ctx.tenantId(), ctx.requestedModel());
        FailureMode effectiveFailureMode = policyOpt.map(CompiledPolicy::failureMode)
                .orElse(FailureMode.FAIL_CLOSED); // Unknown tenants default to FAIL_CLOSED

        try {
            if (!concurrencyBulkhead.tryAcquirePermission()) {
                return applyFailureMode(effectiveFailureMode, ctx, "gateway_overloaded",
                        "Gamunu Gateway concurrency limit reached; shedding load safely.");
            }

            try {
                // 1. Unknown or inactive tenant check
                if (policyOpt.isEmpty()) {
                    return new PolicyDecision.Deny(403, "unregistered_tenant",
                            "Tenant '" + ctx.tenantId() + "' is not active or has no bound governance policy.");
                }

                CompiledPolicy policy = policyOpt.get();

                // 2. Remote Chatbot Control (Kill-Switch & Live Rerouting)
                if (policy.chatbotState() == ChatbotState.KILLED) {
                    return new PolicyDecision.Deny(423, "chatbot_suspended_by_admin",
                            "This AI assistant has been temporarily paused by your Governance Administrator.");
                }

                if (policy.chatbotState() == ChatbotState.REROUTE && policy.rerouteModel() != null) {
                    log.info("Remote chatbot control rerouted traceId={} from {} -> {}",
                            ctx.traceId(), ctx.requestedModel(), policy.rerouteModel());
                    payload.put("model", policy.rerouteModel());
                }

                // 3. Check upstream LLM Circuit Breaker state before wasting sockets
                if (!upstreamBreaker.tryAcquirePermission()) {
                    return new PolicyDecision.Deny(503, "upstream_circuit_open",
                            "Upstream AI provider is currently degraded. Gamunu circuit breaker is protecting your app; retry in 15s.");
                }

                return new PolicyDecision.Allow(
                        policy.policyName() + ":v" + policy.version(),
                        policy.redactPii()
                );
            } finally {
                concurrencyBulkhead.releasePermission();
            }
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

    public CircuitBreaker getUpstreamBreaker() {
        return upstreamBreaker;
    }
}