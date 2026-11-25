package com.gamunu.governance.proxy.spi;

import java.util.Map;
import java.util.Objects;

public final class GovernanceContracts {
    private GovernanceContracts(){}

    public record GovernanceContext(
            String traceId,
            String tenantId,
            String subjectId,
            String requestedModel,
            boolean streaming,
            Map<String,String> attributes
    ){}

    public sealed interface PolicyDecision permits PolicyDecision.Allow, PolicyDecision.Deny{
        record Allow(String appliedPolicyVersion, boolean reductStream) implements PolicyDecision{}
        record Deny(int httpStatus,String errorCode, String userSafeMassage) implements PolicyDecision{}
    }

    public interface PolicyEvaluator{
        PolicyDecision evaluatePreFlight(GovernanceContext context, Map<String, Object> requestPayload);
    }
}
