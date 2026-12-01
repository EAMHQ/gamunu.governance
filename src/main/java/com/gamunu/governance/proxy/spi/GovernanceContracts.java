// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy.spi;

import java.util.List;
import java.util.Map;
import java.util.UUID;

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

    public record GovernanceEvent(
            String eventId,
            GovernanceContext context,
            int status,
            long latencyMs,
            String outcome
    ) {
        public GovernanceEvent(GovernanceContext context, int status, long latencyMs, String outcome) {
            this(UUID.randomUUID().toString(), context, status, latencyMs, outcome);
        }
    }

    public sealed interface PolicyDecision permits PolicyDecision.Allow, PolicyDecision.Deny{
        record Allow(String appliedPolicyVersion, boolean reductStream) implements PolicyDecision{}
        record Deny(int httpStatus,String errorCode, String userSafeMessage) implements PolicyDecision{}
    }

    public interface PolicyEvaluator{
        PolicyDecision evaluatePreFlight(GovernanceContext context, Map<String, Object> requestPayload);

        default boolean tryAcquireUpstreamPermission() {
            return true;
        }

        default void recordUpstreamResult(boolean successful, long durationNanos) {}

        default void releaseUpstreamPermission() {}
    }

    public interface StreamChunkInterceptor{
        String onChunk(GovernanceContext context, String rawChunk);

        default String onStandardResponse(GovernanceContext context, String responseBody) {
            return responseBody;
        }

        default String onComplete(GovernanceContext context){
            return "";
        }

        default void onAbort(GovernanceContext context) {}
    }
    public interface GovernanceEventSink{
        void recordCompletion(GovernanceContext context,int upstreamStatus,long latencyMs,String outcome);

        default void recordCompletions(List<GovernanceEvent> events) {
            events.forEach(event -> recordCompletion(
                    event.context(), event.status(), event.latencyMs(), event.outcome()));
        }
    }
}
