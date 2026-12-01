// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.mcp;

import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.mcp.McpAgentGuardrailService.McpToolRule;
import com.gamunu.governance.mcp.McpAgentGuardrailService.ToolCallVerdict;
import com.gamunu.governance.redaction.PiiRedactionEngine;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class McpAgentGuardrailServiceTest {

    @Test
    void deniesAndHidesToolsWhenAutonomousAgentsAreDisabled() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        McpAgentGuardrailService service =
                new McpAgentGuardrailService(jdbcTemplate, new PiiRedactionEngine());
        McpToolRule rule = new McpToolRule(
                "tenant-a", "crm-mcp", "read_customer", "READ_ONLY",
                true, false, ClearanceLevel.PUBLIC, false);
        doReturn(List.of(rule))
                .when(jdbcTemplate)
                .query(anyString(),
                        org.mockito.ArgumentMatchers.<RowMapper<McpToolRule>>any());
        service.refreshMcpPolicies();

        CallerClaims agent = new CallerClaims(
                "agent-a", "agent@example.com", "tenant-a", "idp-a", "ENGINEERING",
                ClearanceLevel.INTERNAL, ClientSurface.AGENT_MCP, null);

        ToolCallVerdict verdict = service.evaluateToolInvocation(
                agent, "session-a", "trace-a", "crm-mcp", "read_customer", "{}");

        assertEquals("mcp_agent_surface_blocked",
                ((ToolCallVerdict.Blocked) verdict).errorCode());
        assertFalse(service.isToolVisibleToCaller(agent, "crm-mcp", "read_customer"));
    }
}
