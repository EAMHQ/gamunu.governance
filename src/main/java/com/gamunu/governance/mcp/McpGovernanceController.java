package com.gamunu.governance.mcp;

import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.config.GamunuProperties.McpServerConfig;
import com.gamunu.governance.identity.HardTenantAndAbacGuard;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.gamunu.governance.mcp.McpAgentGuardrailService.ToolCallVerdict;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.resilience.TenantPolicyCache;
import com.gamunu.governance.resilience.TenantPolicyCache.TenantProfile;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@RestController
public class McpGovernanceController {

    private static final Logger log = LoggerFactory.getLogger(McpGovernanceController.class);

    private final GamunuProperties props;
    private final VerifiedCallerIdentity callerIdentity;
    private final McpAgentGuardrailService mcpGuard;
    private final GovernanceEventSink auditSink;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final TenantPolicyCache policyCache;
    private final HardTenantAndAbacGuard abacGuard;

    public McpGovernanceController(
            GamunuProperties props,
            VerifiedCallerIdentity callerIdentity,
            McpAgentGuardrailService mcpGuard,
            GovernanceEventSink auditSink,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            TenantPolicyCache policyCache,
            HardTenantAndAbacGuard abacGuard
    ) {
        this.props = props;
        this.callerIdentity = callerIdentity;
        this.mcpGuard = mcpGuard;
        this.auditSink = auditSink;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.policyCache = policyCache;
        this.abacGuard = abacGuard;
        int connectTimeoutMs = props.mcp() != null ? props.mcp().connectTimeoutMs() : 3_000;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
    }

    /**
     * JSON-RPC 2.0 MCP Governance Proxy Endpoint.
     * Intercepts 'tools/list' (capability filtering) and 'tools/call' (allowlist, DLP, loop cap, HITL).
     */
    @PostMapping("/v1/mcp/proxy")
    public ResponseEntity<?> proxyMcpJsonRpc(
            @RequestHeader(value = "X-Gamunu-Mcp-Server", defaultValue = "default-mcp") String mcpServer,
            @RequestHeader(value = "X-Gamunu-Session-Id", required = false) String sessionId,
            @RequestBody String rawJsonRpcBody
    ) throws Exception {
        long start = System.nanoTime();
        String traceId = UUID.randomUUID().toString();

        Optional<CallerClaims> callerOpt =
                callerIdentity.currentCallerOnSurface(VerifiedCallerIdentity.ClientSurface.AGENT_MCP);
        if (callerOpt.isEmpty()) {
            return ResponseEntity.status(401).body(jsonRpcError(null, -32001, "Valid OIDC Bearer token required."));
        }
        CallerClaims caller = callerOpt.get();

        ResponseEntity<?> tenantAccessFailure = validateTenantAccess(caller);
        if (tenantAccessFailure != null) {
            return tenantAccessFailure;
        }

        JsonNode rpc;
        try {
            rpc = objectMapper.readTree(rawJsonRpcBody);
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(jsonRpcError(null, -32700, "Invalid JSON."));
        }
        if (rpc == null || !rpc.isObject() || !rpc.path("method").isString()) {
            return ResponseEntity.badRequest().body(jsonRpcError(null, -32600, "Invalid JSON-RPC request."));
        }
        Object rpcId = rpc.has("id") ? rpc.get("id") : "1";
        String method = rpc.path("method").asString();

        GovernanceContext ctx = new GovernanceContext(
                traceId, caller.tenantId(), caller.subject(), "mcp:" + mcpServer + ":" + method, false,
                Map.of("clientSurface", "AGENT_MCP")
        );

        // Case 1: Dynamic Capability Filtering on tools/list
        if ("tools/list".equals(method)) {
            return proxyToolsList(caller, mcpServer, rawJsonRpcBody, rpcId, ctx, start);
        }

        // Case 2: Governed Tool Execution on tools/call
        if ("tools/call".equals(method)) {
            JsonNode params = rpc.path("params");
            if (!params.isObject() || !params.path("name").isString()
                    || (params.has("arguments") && !params.path("arguments").isObject())) {
                return ResponseEntity.badRequest().body(jsonRpcError(
                        rpcId, -32602, "tools/call requires a tool name and object arguments."));
            }
            String toolName = params.path("name").asString();
            String argsJson = params.has("arguments")
                    ? objectMapper.writeValueAsString(params.get("arguments"))
                    : "{}";

            ToolCallVerdict verdict = mcpGuard.evaluateToolInvocation(
                    caller, sessionId, traceId, mcpServer, toolName, argsJson
            );

            return switch (verdict) {
                case ToolCallVerdict.Permitted ok -> {
                    yield forwardPermittedToolCall(rpc, params, ok, mcpServer, ctx, start, rpcId, toolName);
                }
                case ToolCallVerdict.PendingHumanApproval pending -> {
                    auditSink.recordCompletion(ctx, 202, elapsedMs(start), "MCP_HITL_PENDING:" + toolName);
                    yield ResponseEntity.status(202).body(Map.of(
                            "jsonrpc", "2.0",
                            "id", rpcId,
                            "result", Map.of(
                                    "status", "PENDING_HUMAN_APPROVAL",
                                    "approvalId", pending.approvalId(),
                                    "message", pending.message(),
                                    "gamunuTraceId", traceId
                            )
                    ));
                }
                case ToolCallVerdict.Blocked blocked -> {
                    auditSink.recordCompletion(ctx, blocked.httpStatus(), elapsedMs(start), "MCP_DENIED:" + blocked.errorCode());
                    yield ResponseEntity.status(blocked.httpStatus()).body(
                            jsonRpcError(rpcId, -32003, blocked.errorCode() + ": " + blocked.reason())
                    );
                }
            };
        }

        return ResponseEntity.badRequest().body(jsonRpcError(rpcId, -32601, "Unsupported MCP JSON-RPC method: " + method));
    }

    private ResponseEntity<?> validateTenantAccess(CallerClaims caller) {
        Optional<TenantProfile> tenant = policyCache.resolveTenant(caller.tenantId());
        if (tenant.isEmpty()) {
            return ResponseEntity.status(403).body(jsonRpcError(
                    null, -32003, "Tenant is not active or is unavailable in the governance cache."));
        }

        Optional<PolicyDecision.Deny> denial =
                abacGuard.evaluateTenantIdentityAndDepartment(caller, tenant.get());
        if (denial.isPresent()) {
            PolicyDecision.Deny denied = denial.get();
            return ResponseEntity.status(denied.httpStatus()).body(
                    jsonRpcError(null, -32003, denied.errorCode() + ": " + denied.userSafeMessage()));
        }
        return null;
    }

    /**
     * Human-in-the-Loop (HITL) Supervisor Approval Endpoint
     */
    public record ApprovalDecisionRequest(String decision) {} // "APPROVED" or "REJECTED"

    @PostMapping("/api/v1/mcp/approvals/{approvalId}/decision")
    public ResponseEntity<?> decideAgentAction(
            @PathVariable String approvalId,
            @RequestBody ApprovalDecisionRequest req
    ) {
        Optional<CallerClaims> reviewerOpt = callerIdentity.currentCaller("BROWSER");
        if (reviewerOpt.isEmpty()) {
            return ResponseEntity.status(401).build();
        }
        if (!callerIdentity.hasGovernanceReviewAuthority()) {
            return ResponseEntity.status(403).body(Map.of("error", "Governance reviewer authority is required"));
        }
        CallerClaims reviewer = reviewerOpt.get();

        String normalized = req != null && req.decision() != null
                ? req.decision().trim().toUpperCase(Locale.ROOT)
                : "";
        if (!"APPROVED".equals(normalized) && !"REJECTED".equals(normalized)) {
            return ResponseEntity.badRequest().body(Map.of("error", "Decision must be APPROVED or REJECTED"));
        }
        UUID approvalUuid;
        try {
            approvalUuid = UUID.fromString(approvalId);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid approval ID"));
        }

        int updated = jdbcTemplate.update("""
                UPDATE agent_action_approvals
                SET status = ?, reviewed_by_subject = ?, reviewed_at = NOW()
                WHERE approval_id = ? AND tenant_id = ? AND status = 'PENDING'
                """,
                normalized, reviewer.subject(), approvalUuid, reviewer.tenantId()
        );

        if (updated == 0) {
            return ResponseEntity.notFound().build();
        }

        return ResponseEntity.ok(Map.of(
                "approvalId", approvalId,
                "status", normalized,
                "reviewedBy", reviewer.email()
        ));
    }

    private ResponseEntity<?> proxyToolsList(
            CallerClaims caller,
            String mcpServer,
            String requestBody,
            Object rpcId,
            GovernanceContext context,
            long start
    ) {
        HttpResponse<String> upstream;
        try {
            upstream = sendToMcpServer(mcpServer, requestBody, context.traceId());
        } catch (IOException | InterruptedException | IllegalArgumentException ex) {
            return upstreamFailure(context, start, rpcId, mcpServer, ex);
        }

        if (upstream.statusCode() < 200 || upstream.statusCode() >= 300) {
            auditSink.recordCompletion(context, upstream.statusCode(), elapsedMs(start), "MCP_TOOLS_LIST_UPSTREAM_ERROR");
            return jsonResponse(upstream.statusCode(), upstream.body());
        }

        try {
            JsonNode root = objectMapper.readTree(upstream.body());
            JsonNode result = root.path("result");
            JsonNode tools = result.path("tools");
            if (!root.isObject() || !result.isObject() || !tools.isArray()) {
                throw new IllegalArgumentException("MCP tools/list response is malformed");
            }

            ArrayNode permittedTools = objectMapper.createArrayNode();
            for (JsonNode tool : tools) {
                JsonNode name = tool.get("name");
                if (name != null && name.isString()
                        && mcpGuard.isToolVisibleToCaller(caller, mcpServer, name.asString())) {
                    permittedTools.add(tool.deepCopy());
                }
            }
            ((ObjectNode) result).set("tools", permittedTools);

            auditSink.recordCompletion(context, upstream.statusCode(), elapsedMs(start), "MCP_TOOLS_LIST_FILTERED");
            return jsonResponse(upstream.statusCode(), objectMapper.writeValueAsString(root));
        } catch (Exception ex) {
            return upstreamFailure(context, start, rpcId, mcpServer, ex);
        }
    }

    private ResponseEntity<?> forwardPermittedToolCall(
            JsonNode rpc,
            JsonNode params,
            ToolCallVerdict.Permitted permitted,
            String mcpServer,
            GovernanceContext context,
            long start,
            Object rpcId,
            String toolName
    ) {
        if (!rpc.isObject() || !params.isObject()) {
            return ResponseEntity.badRequest().body(jsonRpcError(
                    rpcId, -32602, "tools/call requires an object params value."));
        }

        try {
            ObjectNode outboundRpc = (ObjectNode) rpc.deepCopy();
            ObjectNode outboundParams = (ObjectNode) outboundRpc.get("params");
            outboundParams.set("arguments", objectMapper.readTree(permitted.sanitizedArgumentsJson()));
            String outboundJson = objectMapper.writeValueAsString(outboundRpc);

            HttpResponse<String> upstream = sendToMcpServer(mcpServer, outboundJson, context.traceId());
            auditSink.recordCompletion(context, upstream.statusCode(), elapsedMs(start),
                    "MCP_ALLOWED_FORWARDED:" + toolName + ":" + permitted.riskTier());
            return jsonResponse(upstream.statusCode(), upstream.body());
        } catch (IOException | InterruptedException | IllegalArgumentException ex) {
            return upstreamFailure(context, start, rpcId, mcpServer, ex);
        }
    }

    private HttpResponse<String> sendToMcpServer(String serverName, String requestBody, String traceId)
            throws IOException, InterruptedException {
        McpServerConfig server = configuredMcpServer(serverName);
        URI endpoint = URI.create(server.url());
        validateMcpEndpoint(endpoint);

        int timeoutMs = props.mcp() != null ? props.mcp().readTimeoutMs() : 30_000;
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(endpoint)
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("Accept", MediaType.APPLICATION_JSON_VALUE)
                .header("X-Gamunu-Trace-Id", traceId)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8));
        if (server.bearerToken() != null && !server.bearerToken().isBlank()) {
            request.header("Authorization", "Bearer " + server.bearerToken());
        }

        return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    static void validateMcpEndpoint(URI endpoint) {
        if (endpoint.getHost() == null) {
            throw new IllegalArgumentException("Configured MCP endpoint must be an absolute HTTPS URL");
        }
        String scheme = endpoint.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            return;
        }
        if ("http".equalsIgnoreCase(scheme) && isLoopbackHost(endpoint.getHost())) {
            return;
        }
        throw new IllegalArgumentException(
                "Configured MCP endpoint must use HTTPS; HTTP is allowed only for loopback development endpoints");
    }

    private static boolean isLoopbackHost(String host) {
        String normalizedHost = host;
        if (normalizedHost.startsWith("[") && normalizedHost.endsWith("]")) {
            normalizedHost = normalizedHost.substring(1, normalizedHost.length() - 1);
        }
        if ("localhost".equalsIgnoreCase(normalizedHost)) {
            return true;
        }
        if (!normalizedHost.matches("[0-9.]+") && !normalizedHost.contains(":")) {
            return false;
        }
        try {
            return InetAddress.getByName(normalizedHost).isLoopbackAddress();
        } catch (IOException ex) {
            return false;
        }
    }

    private McpServerConfig configuredMcpServer(String serverName) {
        if (props.mcp() == null || props.mcp().servers() == null) {
            throw new IllegalArgumentException("No MCP servers are configured");
        }
        McpServerConfig server = props.mcp().servers().get(serverName);
        if (server == null) {
            server = props.mcp().servers().entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(serverName))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
        }
        if (server == null || server.url() == null || server.url().isBlank()) {
            throw new IllegalArgumentException("MCP server is not configured");
        }
        return server;
    }

    private ResponseEntity<?> upstreamFailure(
            GovernanceContext context,
            long start,
            Object rpcId,
            String mcpServer,
            Exception failure
    ) {
        if (failure instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        log.warn("MCP upstream request failed for traceId={} server={}: {}",
                context.traceId(), mcpServer, failure.getClass().getSimpleName());
        auditSink.recordCompletion(context, 502, elapsedMs(start), "MCP_UPSTREAM_FAILURE");
        return ResponseEntity.status(502).contentType(MediaType.APPLICATION_JSON)
                .body(jsonRpcError(rpcId, -32002, "Configured MCP server is unavailable."));
    }

    private ResponseEntity<String> jsonResponse(int status, String body) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private Map<String, Object> jsonRpcError(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("jsonrpc", "2.0");
        err.put("id", id);
        err.put("error", Map.of("code", code, "message", message));
        return err;
    }

    private long elapsedMs(long startNano) {
        return (System.nanoTime() - startNano) / 1_000_000L;
    }
}