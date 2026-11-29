package com.gamunu.governance.proxy.spi;

import java.util.Map;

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
        record Deny(int httpStatus,String errorCode, String userSafeMessage) implements PolicyDecision{}
    }

    public interface PolicyEvaluator{
        PolicyDecision evaluatePreFlight(GovernanceContext context, Map<String, Object> requestPayload);
    }

    public interface StreamChunkInterceptor{
        String onChunk(GovernanceContext context, String rawChunk);

        default String onComplete(GovernanceContext context){
            return "";
        }
    }
    public interface GovernanceEventSink{
        void recordCompletion(GovernanceContext context,int upstreamStatus,long latencyMs,String outcome);
    }
}
