// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.resilience;

import com.gamunu.governance.identity.HardTenantAndAbacGuard;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.inventory.AiInventoryService;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.gamunu.governance.redaction.InboundPromptSanitizer;
import com.gamunu.governance.resilience.TenantPolicyCache.ChatbotState;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import com.gamunu.governance.resilience.TenantPolicyCache.CompiledPolicy;
import com.gamunu.governance.resilience.TenantPolicyCache.FailureMode;
import com.gamunu.governance.resilience.TenantPolicyCache.TenantProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SelfHealingPolicyEngineTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void enforcesConfiguredPerUserRequestLimit() {
        TenantPolicyCache policyCache = mock(TenantPolicyCache.class);
        AiInventoryService inventoryService = mock(AiInventoryService.class);
        HardTenantAndAbacGuard abacGuard = mock(HardTenantAndAbacGuard.class);
        InboundPromptSanitizer sanitizer = mock(InboundPromptSanitizer.class);
        TenantProfile tenant = tenant(true);
        CompiledPolicy policy = policy(ChatbotState.ACTIVE, null, 1);
        when(policyCache.resolveTenant("tenant-1")).thenReturn(Optional.of(tenant));
        when(policyCache.resolvePolicy("tenant-1", "model-a")).thenReturn(Optional.of(policy));
        when(abacGuard.evaluateIdentityAndAbac(any(), any(), any())).thenReturn(Optional.empty());
        when(inventoryService.checkLifecycleGate("tenant-1", "model-a", true)).thenReturn(Optional.empty());
        when(sanitizer.sanitizeInboundMessages(any(), any(), anyBoolean())).thenReturn(Optional.empty());
        authenticateCaller();

        SelfHealingPolicyEngine engine = new SelfHealingPolicyEngine(
                policyCache, new VerifiedCallerIdentity(), abacGuard, sanitizer, inventoryService);
        GovernanceContext context = context("model-a");

        assertInstanceOf(PolicyDecision.Allow.class, engine.evaluatePreFlight(context, new HashMap<>(Map.of("model", "model-a"))));
        PolicyDecision.Deny denied = assertInstanceOf(PolicyDecision.Deny.class,
                engine.evaluatePreFlight(context, new HashMap<>(Map.of("model", "model-a"))));
        assertEquals(429, denied.httpStatus());
        assertEquals("user_rate_limit_exceeded", denied.errorCode());
    }

    @Test
    void checksReroutedModelUsingTenantInventorySetting() {
        TenantPolicyCache policyCache = mock(TenantPolicyCache.class);
        AiInventoryService inventoryService = mock(AiInventoryService.class);
        HardTenantAndAbacGuard abacGuard = mock(HardTenantAndAbacGuard.class);
        InboundPromptSanitizer sanitizer = mock(InboundPromptSanitizer.class);
        TenantProfile tenant = tenant(false);
        CompiledPolicy policy = policy(ChatbotState.REROUTE, "model-b", 10);
        when(policyCache.resolveTenant("tenant-1")).thenReturn(Optional.of(tenant));
        when(policyCache.resolvePolicy("tenant-1", "model-a")).thenReturn(Optional.of(policy));
        when(abacGuard.evaluateIdentityAndAbac(any(), any(), any())).thenReturn(Optional.empty());
        when(inventoryService.checkLifecycleGate("tenant-1", "model-b", false)).thenReturn(Optional.empty());
        when(sanitizer.sanitizeInboundMessages(any(), any(), anyBoolean())).thenReturn(Optional.empty());
        authenticateCaller();

        SelfHealingPolicyEngine engine = new SelfHealingPolicyEngine(
                policyCache, new VerifiedCallerIdentity(), abacGuard, sanitizer, inventoryService);
        Map<String, Object> payload = new HashMap<>(Map.of("model", "model-a"));

        assertInstanceOf(PolicyDecision.Allow.class, engine.evaluatePreFlight(context("model-a"), payload));
        assertEquals("model-b", payload.get("model"));
        verify(inventoryService).checkLifecycleGate("tenant-1", "model-b", false);
    }

    private TenantProfile tenant(boolean enforceApprovedModels) {
        return new TenantProfile("tenant-1", "Tenant", "example.test", null, false,
                enforceApprovedModels, Set.of("GENERAL"), null);
    }

    private CompiledPolicy policy(ChatbotState state, String rerouteModel, int maxRpm) {
        return new CompiledPolicy("policy-1", "tenant-1", "Test policy", "*", FailureMode.FAIL_CLOSED,
                state, rerouteModel, maxRpm, false, ClearanceLevel.PUBLIC, true, 1);
    }

    private GovernanceContext context(String model) {
        return new GovernanceContext("trace-1", "tenant-1", "caller-1", model, false, Map.of());
    }

    private void authenticateCaller() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject("caller-1")
                .claim("email", "caller@example.test")
                .claim("gamunu_tenant", "tenant-1")
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }
}
