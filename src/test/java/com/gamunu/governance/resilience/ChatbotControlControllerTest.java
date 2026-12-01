// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.resilience;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.resilience.TenantPolicyCache.ChatbotState;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ChatbotControlControllerTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final TenantPolicyCache policyCache = mock(TenantPolicyCache.class);
    private final VerifiedCallerIdentity callerIdentity = mock(VerifiedCallerIdentity.class);
    private final ChatbotControlController controller =
            new ChatbotControlController(jdbcTemplate, policyCache, callerIdentity);

    @BeforeEach
    void setUpCaller() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
    }

    @Test
    void rejectsCallerWithoutReviewerRole() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(false);

        var response = controller.updateChatbotState(request("tenant-a", ChatbotState.KILLED, null));

        assertEquals(403, response.getStatusCode().value());
        verifyNoInteractions(jdbcTemplate, policyCache);
    }

    @Test
    void rejectsCrossTenantControlUpdate() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);

        var response = controller.updateChatbotState(request("tenant-b", ChatbotState.KILLED, null));

        assertEquals(403, response.getStatusCode().value());
        verifyNoInteractions(jdbcTemplate, policyCache);
    }

    @Test
    void validatesRequiredRerouteModelBeforeUpdating() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);

        var response = controller.updateChatbotState(request("tenant-a", ChatbotState.REROUTE, " "));

        assertEquals(400, response.getStatusCode().value());
        verifyNoInteractions(jdbcTemplate, policyCache);
    }

    @Test
    void reviewerCanUpdateOwnTenantPolicy() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);
        doReturn(1).when(jdbcTemplate).update(anyString(), any(Object[].class));

        var response = controller.updateChatbotState(request("tenant-a", ChatbotState.KILLED, null));

        assertEquals(200, response.getStatusCode().value());
        verify(jdbcTemplate).update(anyString(), any(Object[].class));
        verify(policyCache).refreshAllPolicies();
    }

    private ChatbotControlController.ChatbotControlRequest request(
            String tenantId,
            ChatbotState state,
            String rerouteModel
    ) {
        return new ChatbotControlController.ChatbotControlRequest(
                tenantId, "default-policy", state, rerouteModel);
    }

    private CallerClaims caller(String tenantId) {
        return new CallerClaims(
                "subject-a", "user@example.com", tenantId, "idp-a", "ENGINEERING",
                ClearanceLevel.CONFIDENTIAL, ClientSurface.BROWSER, null);
    }
}
