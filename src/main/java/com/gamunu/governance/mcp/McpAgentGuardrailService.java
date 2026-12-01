// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.mcp;

import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.redaction.PiiRedactionEngine;
import com.gamunu.governance.redaction.PiiRedactionEngine.InspectionResult;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.databind.ObjectMapper;

@Service
public class McpAgentGuardrailService {

    private static final Logger log = LoggerFactory.getLogger(McpAgentGuardrailService.class);
    private static final int MAX_TOOL_CALLS_PER_SESSION = 10;

    // Blocks destructive SQL or shell injection inside agent tool arguments
    private static final Pattern DANGEROUS_ARGUMENT_PATTERN = Pattern.compile(
            "(?i)\\b(DROP\\s+TABLE|TRUNCATE\\s+TABLE|DELETE\\s+FROM\\s+\\w+\\s*;|rm\\s+-rf|curl\\s+http|wget\\s+http)\\b"
    );

    public record McpToolRule(
            String tenantId,
            String mcpServerName,
            String toolName,
            String riskTier,
            boolean allowed,
            boolean requiresHumanApproval,
            ClearanceLevel minClearance,
            boolean allowAutonomousAgents,
            String inputSchema
    ) {
        public McpToolRule(
                String tenantId,
                String mcpServerName,
                String toolName,
                String riskTier,
                boolean allowed,
                boolean requiresHumanApproval,
                ClearanceLevel minClearance,
                boolean allowAutonomousAgents
        ) {
            this(tenantId, mcpServerName, toolName, riskTier, allowed, requiresHumanApproval,
                    minClearance, allowAutonomousAgents, "{\"type\":\"object\"}");
        }
    }

    public sealed interface ToolCallVerdict permits
            ToolCallVerdict.Permitted,
            ToolCallVerdict.PendingHumanApproval,
            ToolCallVerdict.Blocked {
        record Permitted(String riskTier, String sanitizedArgumentsJson) implements ToolCallVerdict {}
        record PendingHumanApproval(String approvalId, String message) implements ToolCallVerdict {}
        record Blocked(int httpStatus, String errorCode, String reason) implements ToolCallVerdict {}
    }

    private final JdbcTemplate jdbcTemplate;
    private final PiiRedactionEngine redactionEngine;
    private final McpToolSchemaValidator schemaValidator;

    // Hot RAM cache of tenant MCP rules (survives DB outages)
    private final Cache<String, List<McpToolRule>> toolRuleCache = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofHours(24))
            .build();

    // Short-lived session counter to stop infinite runaway agent loops
    private final Cache<String, AtomicInteger> sessionCallCounters = Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterWrite(Duration.ofMinutes(15))
            .build();

    @Autowired
    public McpAgentGuardrailService(
            JdbcTemplate jdbcTemplate,
            PiiRedactionEngine redactionEngine,
            McpToolSchemaValidator schemaValidator
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.redactionEngine = redactionEngine;
        this.schemaValidator = schemaValidator;
    }

    public McpAgentGuardrailService(JdbcTemplate jdbcTemplate, PiiRedactionEngine redactionEngine) {
        this(jdbcTemplate, redactionEngine, new McpToolSchemaValidator(new ObjectMapper()));
    }

    @PostConstruct
    @Scheduled(fixedDelay = 5_000)
    public void refreshMcpPolicies() {
        try {
            List<McpToolRule> rules = jdbcTemplate.query("""
                    SELECT tenant_id, mcp_server_name, tool_name, risk_tier,
                           allowed, requires_human_approval, min_clearance,
                           allow_autonomous_agents, input_schema::text AS input_schema
                    FROM mcp_tool_policies
                    """,
                    (rs, rowNum) -> new McpToolRule(
                            rs.getString("tenant_id"),
                            rs.getString("mcp_server_name"),
                            rs.getString("tool_name"),
                            rs.getString("risk_tier"),
                            rs.getBoolean("allowed"),
                            rs.getBoolean("requires_human_approval"),
                            ClearanceLevel.valueOf(rs.getString("min_clearance")),
                            rs.getBoolean("allow_autonomous_agents"),
                            rs.getString("input_schema")
                    )
            );
            Map<String, List<McpToolRule>> rulesByTenant =
                    rules.stream().collect(Collectors.groupingBy(McpToolRule::tenantId));
            toolRuleCache.invalidateAll();
            rulesByTenant.forEach(toolRuleCache::put);
        } catch (Exception ex) {
            log.warn("MCP policy sync skipped (DB unreachable): {}", ex.getMessage());
        }
    }

    public ToolCallVerdict evaluateToolInvocation(
            CallerClaims caller,
            String sessionId,
            String traceId,
            String mcpServer,
            String toolName,
            String rawArgumentsJson
    ) {
        // 1. Runaway Agent Loop Circuit Breaker
        String loopKey = caller.tenantId() + ":" + (sessionId != null ? sessionId : caller.subject());
        int callsInWindow = sessionCallCounters.get(loopKey, k -> new AtomicInteger(0)).incrementAndGet();
        if (callsInWindow > MAX_TOOL_CALLS_PER_SESSION) {
            log.warn("[MCP-LOOP-BLOCK] Halted runaway agent loop for key={} (calls={})", loopKey, callsInWindow);
            return new ToolCallVerdict.Blocked(429, "agent_loop_circuit_open",
                    "Autonomous agent exceeded maximum " + MAX_TOOL_CALLS_PER_SESSION + " tool calls per 15-minute window.");
        }

        // 2. Default-Deny Tool Allowlist Check
        Optional<McpToolRule> ruleOpt = findRule(caller.tenantId(), mcpServer, toolName);
        if (ruleOpt.isEmpty() || !ruleOpt.get().allowed()) {
            return new ToolCallVerdict.Blocked(403, "mcp_tool_not_allowlisted",
                    "MCP tool '" + mcpServer + "/" + toolName + "' is blocked or unregistered for tenant '" + caller.tenantId() + "'.");
        }

        McpToolRule rule = ruleOpt.get();

        // 3. Clearance Check for Privileged Tools
        if (caller.clearance().ordinal() < rule.minClearance().ordinal()) {
            return new ToolCallVerdict.Blocked(403, "mcp_insufficient_clearance",
                    "Tool '" + toolName + "' requires '" + rule.minClearance() + "' clearance.");
        }

        if (caller.surface() == ClientSurface.AGENT_MCP && !rule.allowAutonomousAgents()) {
            return new ToolCallVerdict.Blocked(403, "mcp_agent_surface_blocked",
                    "Autonomous MCP agents are disabled for this tool.");
        }

        // 4. Argument Injection & DLP Inspection
        String args = rawArgumentsJson != null ? rawArgumentsJson : "{}";
        String schemaError = schemaValidator.validate(rule.inputSchema(), args);
        if (schemaError != null) {
            return new ToolCallVerdict.Blocked(
                    422, "mcp_tool_schema_invalid", "Tool arguments do not match the approved input schema: " + schemaError);
        }
        if (DANGEROUS_ARGUMENT_PATTERN.matcher(args).find()) {
            log.warn("[MCP-INJECTION-BLOCK] Blocked destructive tool arguments in traceId={} tool={}", traceId, toolName);
            return new ToolCallVerdict.Blocked(422, "mcp_malicious_tool_arguments",
                    "Tool invocation blocked: arguments contain prohibited destructive SQL or shell commands.");
        }

        InspectionResult dlpCheck = redactionEngine.inspectAndRedact(args);
        if (dlpCheck.containsCriticalSecret()) {
            return new ToolCallVerdict.Blocked(422, "mcp_secret_in_arguments",
                    "Tool invocation blocked: raw cloud credentials detected in tool arguments.");
        }

        // 5. Human-in-the-Loop (HITL) Approval Gate for High-Risk Mutations
        if (rule.requiresHumanApproval()) {
            UUID approvalId = UUID.randomUUID();
            jdbcTemplate.update("""
                    INSERT INTO agent_action_approvals (
                        approval_id, tenant_id, trace_id, requested_by_subject,
                        mcp_server_name, tool_name, arguments_json, status
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING')
                    """,
                    approvalId, caller.tenantId(), traceId, caller.subject(),
                    mcpServer, toolName, dlpCheck.sanitizedText()
            );
            log.info("[MCP-HITL-PAUSED] Created approvalId={} for tool={}/{} traceId={}",
                    approvalId, mcpServer, toolName, traceId);

            return new ToolCallVerdict.PendingHumanApproval(
                    approvalId.toString(),
                    "High-risk tool '" + toolName + "' requires supervisor approval before execution. Approval ID: " + approvalId
            );
        }

        return new ToolCallVerdict.Permitted(rule.riskTier(), dlpCheck.sanitizedText());
    }

    public boolean isToolVisibleToCaller(CallerClaims caller, String mcpServer, String toolName) {
        return findRule(caller.tenantId(), mcpServer, toolName)
                .map(r -> r.allowed()
                        && caller.clearance().ordinal() >= r.minClearance().ordinal()
                        && (caller.surface() != ClientSurface.AGENT_MCP
                        || r.allowAutonomousAgents()))
                .orElse(false);
    }

    private Optional<McpToolRule> findRule(String tenantId, String mcpServer, String toolName) {
        List<McpToolRule> rules = toolRuleCache.getIfPresent(tenantId);
        if (rules == null) return Optional.empty();
        return rules.stream()
                .filter(r -> r.mcpServerName().equalsIgnoreCase(mcpServer))
                .filter(r -> r.toolName().equalsIgnoreCase(toolName) || "*".equals(r.toolName()))
                .min((a, b) -> "*".equals(a.toolName()) ? 1 : -1);
    }
}