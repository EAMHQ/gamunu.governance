package com.gamunu.governance.proxy;
import com.gamunu.governance.proxy.spi.GovernanceContracts.*;
import com.gamunu.governance.proxy.spi.GovernanceContracts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

@Configuration
public class DefaultGovernanceHooks {
    private static final Logger log  = LoggerFactory.getLogger(DefaultGovernanceHooks.class);

    @Bean
    @ConditionalOnMissingBean(GovernanceContracts.PolicyEvaluator.class)
    public GovernanceContracts.PolicyEvaluator defaultPolicyEvaluator(){
        return (GovernanceContracts.GovernanceContext ctx, Map<String,Object> payload) ->{
            if(ctx.requestedModel() == null || ctx.requestedModel().isBlank()){
                return new GovernanceContracts.PolicyDecision.Deny(400,"missing_model","Request must specify a valid 'model' field.");
            }
            return new GovernanceContracts.PolicyDecision.Allow("baseline-v1",true);
        };
    }

    @Bean
    @ConditionalOnMissingBean(StreamChunkInterceptor.class)
    public StreamChunkInterceptor defaultStreamInterceptor() {
        return (GovernanceContext ctx, String rawChunk) -> rawChunk;
    }

    @Bean
    @ConditionalOnMissingBean(GovernanceEventSink.class)
    public GovernanceEventSink defaultEventSink() {
        return (ctx, status, latencyMs, outcome) ->
                log.info("[AUDIT-TRACE] traceId={} tenant={} model={} stream={} status={} latencyMs={} outcome={}",
                        ctx.traceId(), ctx.tenantId(), ctx.requestedModel(), ctx.streaming(), status, latencyMs, outcome);
    }

}
