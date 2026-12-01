// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.proxy.model.ChatCompletionEnvelope;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyEvaluator;
import com.gamunu.governance.proxy.spi.GovernanceContracts.StreamChunkInterceptor;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatProxyControllerIdentityTest {

    private final PolicyEvaluator policyEvaluator = mock(PolicyEvaluator.class);
    private final GovernanceEventSink eventSink = mock(GovernanceEventSink.class);
    private final VerifiedCallerIdentity callerIdentity = mock(VerifiedCallerIdentity.class);
    private final ChatProxyController controller = new ChatProxyController(
            properties(),
            policyEvaluator,
            mock(StreamChunkInterceptor.class),
            eventSink,
            new ObjectMapper(),
            callerIdentity);

    @BeforeEach
    void setUpCaller() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(new CallerClaims(
                "verified-subject",
                "user@example.com",
                "tenant-a",
                "idp-a",
                "ENGINEERING",
                ClearanceLevel.CONFIDENTIAL,
                ClientSurface.BROWSER,
                null
        )));
    }

    @Test
    void rejectsMismatchedTenantHeaderAndAuditsVerifiedTenant() throws Exception {
        MockHttpServletResponse response = invoke("tenant-b");

        assertEquals(403, response.getStatus());
        ArgumentCaptor<GovernanceContext> context = ArgumentCaptor.forClass(GovernanceContext.class);
        verify(eventSink).recordCompletion(context.capture(), eq(403), anyLong(), eq("DENIED:tenant_header_mismatch"));
        assertEquals("tenant-a", context.getValue().tenantId());
        assertEquals("verified-subject", context.getValue().subjectId());
        verifyNoInteractions(policyEvaluator);
    }

    @Test
    void auditContextUsesVerifiedCallerNotRequestUser() throws Exception {
        when(policyEvaluator.evaluatePreFlight(any(), anyMap()))
                .thenReturn(new PolicyDecision.Deny(400, "test-denial", "test"));

        MockHttpServletResponse response = invoke("tenant-a");

        assertEquals(400, response.getStatus());
        ArgumentCaptor<GovernanceContext> context = ArgumentCaptor.forClass(GovernanceContext.class);
        verify(eventSink).recordCompletion(context.capture(), eq(400), anyLong(), eq("DENIED:test-denial"));
        assertEquals("tenant-a", context.getValue().tenantId());
        assertEquals("verified-subject", context.getValue().subjectId());
    }

    private MockHttpServletResponse invoke(String tenantHeader) throws Exception {
        ChatCompletionEnvelope envelope = new ChatCompletionEnvelope();
        envelope.setModel("gpt-4o-mini");
        envelope.setMessages(List.of(Map.of("role", "user", "content", "test")));
        envelope.setUser("client-selected-subject");

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        controller.proxyChatCompletions(envelope, tenantHeader, request, response);
        return response;
    }

    private static GamunuProperties properties() {
        return new GamunuProperties(
                GamunuProperties.DeploymentMode.GATEWAY,
                new GamunuProperties.SetupConfig(false),
                new GamunuProperties.UpstreamConfig(
                        "https://example.com", "", "primary-test-key", 3_000, 1_000),
                new GamunuProperties.McpConfig(Map.of(), 3_000, 30_000));
    }
}
