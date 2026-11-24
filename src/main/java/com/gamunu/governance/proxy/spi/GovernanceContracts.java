package com.gamunu.governance.proxy.spi;

import java.util.Map;

public class GovernanceContracts {
    private GovernanceContracts(){}

    public record GovernanceContext(
            String traceId,
            String tenantId,
            String subjectId,
            String requestedModel,
            boolean streaming,
            Map<String,String> attributes
    ){}

    public interface PolicyEvaluator{}
}
