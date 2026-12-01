// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.mcp;

import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.identity.HardTenantAndAbacGuard;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.licensing.OfflineLicenseManager;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import com.gamunu.governance.resilience.TenantPolicyCache;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import com.gamunu.governance.resilience.TenantPolicyCache.TenantProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class McpGovernanceControllerSecurityTest {

    private final VerifiedCallerIdentity callerIdentity = mock(VerifiedCallerIdentity.class);
    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final TenantPolicyCache policyCache = mock(TenantPolicyCache.class);
    private final OfflineLicenseManager licenseManager = mock(OfflineLicenseManager.class);
    private final GovernanceEventSink auditSink = mock(GovernanceEventSink.class);
    private final McpGovernanceController controller = new McpGovernanceController(
            properties(),
            callerIdentity,
            mock(McpAgentGuardrailService.class),
            auditSink,
            jdbcTemplate,
            new ObjectMapper(),
            policyCache,
            new HardTenantAndAbacGuard(),
            licenseManager);

    @BeforeEach
    void setUpCaller() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(licenseManager.isFeatureEnabled("MCP_AGENT_CONTROL")).thenReturn(true);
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
    void reviewerCanRejectOwnPendingAction() {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);
        doReturn(java.util.List.of(new McpGovernanceController.PendingApproval(
                "trace-1", "crm-mcp", "issue_refund", "{}")))
                .when(jdbcTemplate).query(anyString(), any(RowMapper.class), any(Object[].class));
        doReturn(1).when(jdbcTemplate).update(anyString(), any(Object[].class));

        var response = controller.decideAgentAction(
                "00000000-0000-0000-0000-000000000001",
                new McpGovernanceController.ApprovalDecisionRequest("REJECTED"));

        assertEquals(200, response.getStatusCode().value());
        assertEquals("REJECTED", ((java.util.Map<?, ?>) response.getBody()).get("status"));
        verify(jdbcTemplate).update(anyString(), any(Object[].class));
        verify(auditSink).recordCompletion(
                any(), eq(403), eq(0L), eq("MCP_HITL_REJECTED:issue_refund"));
    }

    @Test
    void approvedPendingActionExecutesStoredToolCallOnce() throws Exception {
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> approvalHeader = new AtomicReference<>();
        server.createContext("/rpc", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            approvalHeader.set(exchange.getRequestHeaders().getFirst("X-Gamunu-Approval-Id"));
            byte[] body = "{\"jsonrpc\":\"2.0\",\"id\":\"approved\",\"result\":{}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String serverUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/rpc";
            doReturn(java.util.List.of(new McpGovernanceController.PendingApproval(
                    "trace-1", "crm-mcp", "issue_refund",
                    "{\"customer_id\":\"C-17\",\"amount\":12.5}")))
                    .when(jdbcTemplate).query(anyString(), any(RowMapper.class), any(Object[].class));
            doReturn(1).when(jdbcTemplate).update(anyString(), any(Object[].class));

            var executionController = new McpGovernanceController(
                    properties(Map.of("crm-mcp", new GamunuProperties.McpServerConfig(serverUrl, ""))),
                    callerIdentity,
                    mock(McpAgentGuardrailService.class),
                    auditSink,
                    jdbcTemplate,
                    new ObjectMapper(),
                    policyCache,
                    new HardTenantAndAbacGuard(),
                    licenseManager);
            String approvalId = "00000000-0000-0000-0000-000000000001";

            var response = executionController.decideAgentAction(
                    approvalId, new McpGovernanceController.ApprovalDecisionRequest("APPROVED"));

            assertEquals(200, response.getStatusCode().value());
            assertEquals(approvalId, approvalHeader.get());
            var rpc = new ObjectMapper().readTree(receivedBody.get());
            assertEquals("tools/call", rpc.path("method").asString());
            assertEquals("issue_refund", rpc.path("params").path("name").asString());
            assertEquals(12.5, rpc.path("params").path("arguments").path("amount").asDouble());
            verify(auditSink).recordCompletion(
                    any(), eq(200), eq(0L), eq("MCP_APPROVAL_EXECUTED:issue_refund"));
        } finally {
            server.stop(0);
        }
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

    @Test
    void deniesMcpRequestsWhenLicenseDoesNotIncludeTheEntitlement() throws Exception {
        when(callerIdentity.currentCallerOnSurface(ClientSurface.AGENT_MCP))
                .thenReturn(Optional.of(caller("tenant-a")));
        when(licenseManager.isFeatureEnabled("MCP_AGENT_CONTROL")).thenReturn(false);
        when(licenseManager.isFeatureEnabled("MCP_GOVERNANCE")).thenReturn(false);

        var response = controller.proxyMcpJsonRpc(
                "crm-mcp", null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        assertEquals(403, response.getStatusCode().value());
        verifyNoInteractions(jdbcTemplate);
    }

    private static GamunuProperties properties() {
        return properties(Map.of());
    }

    private static GamunuProperties properties(Map<String, GamunuProperties.McpServerConfig> servers) {
        return new GamunuProperties(
                GamunuProperties.DeploymentMode.GATEWAY,
                new GamunuProperties.SetupConfig(false),
                new GamunuProperties.UpstreamConfig("https://example.com", "", "", 3_000, 60_000),
                new GamunuProperties.McpConfig(servers, 3_000, 30_000));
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
