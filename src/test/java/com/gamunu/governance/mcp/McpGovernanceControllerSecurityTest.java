package com.gamunu.governance.mcp;

import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.identity.HardTenantAndAbacGuard;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import com.gamunu.governance.resilience.TenantPolicyCache;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import com.gamunu.governance.resilience.TenantPolicyCache.TenantProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class McpGovernanceControllerSecurityTest {

    private final VerifiedCallerIdentity callerIdentity = mock(VerifiedCallerIdentity.class);
    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final TenantPolicyCache policyCache = mock(TenantPolicyCache.class);
    private final McpGovernanceController controller = new McpGovernanceController(
            properties(),
            callerIdentity,
            mock(McpAgentGuardrailService.class),
            mock(GovernanceEventSink.class),
            jdbcTemplate,
            new ObjectMapper(),
            policyCache,
            new HardTenantAndAbacGuard());

    @BeforeEach
    void setUpCaller() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
    }

    @Test
    void nonReviewerCannotDecidePendingAction() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(false);

        var response = controller.decideAgentAction(
                "00000000-0000-0000-0000-000000000001",
                new McpGovernanceController.ApprovalDecisionRequest("APPROVED"));

        assertEquals(403, response.getStatusCode().value());
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void reviewerCanRecordDecisionForOwnTenant() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);
        doReturn(1).when(jdbcTemplate).update(anyString(), any(Object[].class));

        var response = controller.decideAgentAction(
                "00000000-0000-0000-0000-000000000001",
                new McpGovernanceController.ApprovalDecisionRequest("APPROVED"));

        assertEquals(200, response.getStatusCode().value());
        verify(jdbcTemplate).update(anyString(), any(Object[].class));
    }

    @Test
    void rejectsRemoteHttpMcpEndpoint() {
        assertThrows(IllegalArgumentException.class,
                () -> McpGovernanceController.validateMcpEndpoint(URI.create("http://mcp.example.com/rpc")));
    }

    @Test
    void allowsHttpsAndLoopbackDevelopmentEndpoints() {
        McpGovernanceController.validateMcpEndpoint(URI.create("https://mcp.example.com/rpc"));
        McpGovernanceController.validateMcpEndpoint(URI.create("http://127.0.0.1:8081/rpc"));
        McpGovernanceController.validateMcpEndpoint(URI.create("http://localhost:8081/rpc"));
    }

    @Test
    void blocksConsumerIdentityBeforeMcpForwarding() throws Exception {
        when(callerIdentity.currentCallerOnSurface(ClientSurface.AGENT_MCP))
                .thenReturn(Optional.of(caller("tenant-a", "employee@gmail.com")));
        when(policyCache.resolveTenant("tenant-a")).thenReturn(Optional.of(tenantProfile()));

        var response = controller.proxyMcpJsonRpc(
                "crm-mcp",
                null,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        assertEquals(403, response.getStatusCode().value());
        verifyNoInteractions(jdbcTemplate);
    }

    private static GamunuProperties properties() {
        return new GamunuProperties(
                GamunuProperties.DeploymentMode.GATEWAY,
                new GamunuProperties.SetupConfig(false),
                new GamunuProperties.UpstreamConfig("https://example.com", "", "", 3_000, 60_000),
                new GamunuProperties.McpConfig(Map.of(), 3_000, 30_000));
    }

    private CallerClaims caller(String tenantId) {
        return caller(tenantId, "user@example.com");
    }

    private CallerClaims caller(String tenantId, String email) {
        return new CallerClaims(
                "subject-a", email, tenantId, "idp-a", "ENGINEERING",
                ClearanceLevel.CONFIDENTIAL, ClientSurface.BROWSER, null);
    }

    private TenantProfile tenantProfile() {
        return new TenantProfile("tenant-a", "Tenant A", "example.com", null,
                true, true, Set.of("ENGINEERING"), null);
    }
}
