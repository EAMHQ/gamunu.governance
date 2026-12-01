// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.proxy.model.ChatCompletionEnvelope;
import com.gamunu.governance.proxy.spi.GovernanceContracts.*;
import com.gamunu.governance.proxy.AsyncGovernanceEventSink.AuditPersistenceException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;

@RestController
@RequestMapping("/v1")
public class ChatProxyController {

    private static final Logger log = LoggerFactory.getLogger(ChatProxyController.class);

    public final GamunuProperties props;
    private final PolicyEvaluator policyEvaluator;
    private final StreamChunkInterceptor streamInterceptor;
    private final GovernanceEventSink eventSink;
    private final ObjectMapper objectMapper;
    private final VerifiedCallerIdentity callerIdentity;
    private final HttpClient httpClient;

    public ChatProxyController(
            GamunuProperties props,
            PolicyEvaluator policyEvaluator,
            StreamChunkInterceptor streamInterceptor,
            GovernanceEventSink eventSink,
            ObjectMapper objectMapper,
            VerifiedCallerIdentity callerIdentity
    ) {
        GamunuProperties.UpstreamConfig upstream = props.upstream();
        if (upstream == null || upstream.defaultApiKey() == null || upstream.defaultApiKey().isBlank()) {
            throw new IllegalStateException(
                    "Set GAMUNU_UPSTREAM_API_KEY; caller identity tokens are never used as provider credentials.");
        }
        if (upstream.fallbackBaseUrl() != null && !upstream.fallbackBaseUrl().isBlank()
                && (upstream.fallbackApiKey() == null || upstream.fallbackApiKey().isBlank())) {
            throw new IllegalStateException(
                    "GAMUNU_UPSTREAM_FALLBACK_API_KEY is required when a fallback provider URL is configured.");
        }
        if (upstream.fallbackBaseUrl() != null && !upstream.fallbackBaseUrl().isBlank()
                && upstream.defaultApiKey().equals(upstream.fallbackApiKey())) {
            throw new IllegalStateException(
                    "Primary and fallback providers must use different API credentials.");
        }
        this.props = props;
        this.policyEvaluator = policyEvaluator;
        this.streamInterceptor = streamInterceptor;
        this.eventSink = eventSink;
        this.objectMapper = objectMapper;
        this.callerIdentity = callerIdentity;
        // Java 21 HttpClient backed by Virtual Threads for high-concurrency SSE streaming
        this.httpClient = HttpClient.newBuilder()
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .connectTimeout(Duration.ofMillis(props.upstream().connectTimeoutMs()))
                .build();
    }

    @PostMapping(value = "/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void proxyChatCompletions(
            @RequestBody ChatCompletionEnvelope envelope,
            @RequestHeader(value = "X-Gamunu-Tenant", required = false) String requestedTenantId,
            HttpServletRequest servletRequest,
            HttpServletResponse servletResponse
    ) throws Exception {
        long startNanos = System.nanoTime();
        String traceId = UUID.randomUUID().toString();
        servletResponse.setHeader("X-Gamunu-Trace-Id", traceId);

        Optional<CallerClaims> callerOpt = callerIdentity.currentCaller("BROWSER");
        if (callerOpt.isEmpty()) {
            writeJsonError(servletResponse, 401, "missing_verified_tenant",
                    "A valid token with a verified tenant claim is required.", traceId);
            return;
        }
        CallerClaims caller = callerOpt.get();

        Map<String, Object> unifiedPayload = envelope.toUnifiedMap();
        GovernanceContext ctx = new GovernanceContext(
                traceId,
                caller.tenantId(),
                caller.subject(),
                envelope.getModel(),
                envelope.isStreaming(),
                new HashMap<>(Map.of("clientIp", servletRequest.getRemoteAddr()))
        );

        if (requestedTenantId != null && !requestedTenantId.isBlank()
                && !caller.tenantId().equals(requestedTenantId)) {
            if (!recordAuditOrRespond(ctx, 403, elapsedMs(startNanos),
                    "DENIED:tenant_header_mismatch", servletResponse, traceId, false)) return;
            writeJsonError(servletResponse, 403, "tenant_header_mismatch",
                    "The requested tenant does not match the authenticated caller.", traceId);
            return;
        }

        // 1. Pre-flight governance check using verified claims and local caches
        PolicyDecision decision = policyEvaluator.evaluatePreFlight(ctx, unifiedPayload);
        if (decision instanceof PolicyDecision.Deny deny) {
            if (!recordAuditOrRespond(ctx, deny.httpStatus(), elapsedMs(startNanos),
                    "DENIED:" + deny.errorCode(), servletResponse, traceId, false)) return;
            writeJsonError(servletResponse, deny.httpStatus(), deny.errorCode(), deny.userSafeMessage(), traceId);
            return;
        }

        Object effectiveModel = unifiedPayload.get("model");
        if (effectiveModel instanceof String model) {
            ctx.attributes().put("effectiveModel", model);
        }

        // 2. Build Upstream LLM Request
        HttpRequest upstreamRequest;
        HttpRequest fallbackRequest;
        try {
            String outboundAuth = resolveUpstreamAuth();
            String serializedBody = objectMapper.writeValueAsString(unifiedPayload);
            upstreamRequest = buildUpstreamRequest(
                    props.upstream().baseUrl(), outboundAuth, serializedBody, traceId);
            String fallbackUrl = props.upstream().fallbackBaseUrl();
            if (fallbackUrl == null || fallbackUrl.isBlank()) {
                fallbackRequest = null;
            } else {
                String fallbackAuth = "Bearer " + props.upstream().fallbackApiKey();
                fallbackRequest = buildUpstreamRequest(fallbackUrl, fallbackAuth, serializedBody, traceId);
            }
        } catch (Exception ex) {
            log.error("Failed to prepare upstream request for traceId={}: {}", traceId, ex.getMessage());
            if (!recordAuditOrRespond(ctx, 502, elapsedMs(startNanos),
                    "UPSTREAM_REQUEST_PREPARATION_FAILED", servletResponse, traceId, false)) return;
            handleChatbotIssueGracefully(envelope.isStreaming(), servletResponse, traceId,
                    "The upstream request could not be prepared. Gamunu Governance isolated the fault (Trace: " + traceId + ").");
            return;
        }

        if (!policyEvaluator.tryAcquireUpstreamPermission()) {
            if (!recordAuditOrRespond(ctx, 503, elapsedMs(startNanos),
                    "UPSTREAM_CAPACITY_OR_CIRCUIT_OPEN", servletResponse, traceId, false)) return;
            writeJsonError(servletResponse, 503, "upstream_capacity_or_circuit_open",
                    "The gateway is at capacity or the upstream provider is temporarily degraded.", traceId);
            return;
        }

        if (!recordAuditOrRespond(ctx, 200, elapsedMs(startNanos),
                "REQUEST_AUTHORIZED", servletResponse, traceId, false)) {
            policyEvaluator.releaseUpstreamPermission();
            return;
        }

        long upstreamStartNanos = System.nanoTime();
        boolean upstreamSuccessful = false;
        try {
            // 3. Execute & Govern Response
            if (envelope.isStreaming()) {
                upstreamSuccessful = handleStreamingProxy(
                        upstreamRequest, fallbackRequest, ctx, servletResponse, startNanos);
            } else {
                upstreamSuccessful = handleStandardProxy(
                        upstreamRequest, fallbackRequest, ctx, servletResponse, startNanos);
            }
        } catch (Exception ex) {
            log.error("Upstream LLM failure for traceId={}: {}", traceId, ex.getMessage());
            if (envelope.isStreaming()) {
                streamInterceptor.onAbort(ctx);
            }
            if (!recordAuditOrRespond(ctx, 502, elapsedMs(startNanos),
                    "UPSTREAM_EXCEPTION", servletResponse, traceId, envelope.isStreaming())) return;
            handleChatbotIssueGracefully(envelope.isStreaming(), servletResponse, traceId,
                    "The AI provider is temporarily unreachable. Gamunu Governance isolated the fault (Trace: " + traceId + ").");
        } finally {
            try {
                policyEvaluator.recordUpstreamResult(upstreamSuccessful, System.nanoTime() - upstreamStartNanos);
            } finally {
                policyEvaluator.releaseUpstreamPermission();
            }
        }
    }

    private boolean handleStreamingProxy(
            HttpRequest upstreamReq,
            HttpRequest fallbackReq,
            GovernanceContext ctx,
            HttpServletResponse servletResponse,
            long startNanos
    ) throws Exception {
        HttpResponse<InputStream> upstreamResp =
                sendStreamingWithFallback(upstreamReq, fallbackReq, ctx);
        int status = upstreamResp.statusCode();

        if (status >= 400) {
            upstreamResp.body().close();
            if (!recordAuditOrRespond(ctx, status, elapsedMs(startNanos),
                    "UPSTREAM_HTTP_" + status, servletResponse, ctx.traceId(), false)) return status < 500;
            handleChatbotIssueGracefully(true, servletResponse, ctx.traceId(),
                    "AI Provider reported an issue (HTTP " + status + "). Please retry shortly.");
            return status < 500;
        }

        servletResponse.setStatus(HttpServletResponse.SC_OK);
        servletResponse.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        servletResponse.setCharacterEncoding(StandardCharsets.UTF_8.name());
        servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
        servletResponse.setHeader("X-Accel-Buffering", "no"); // Prevents Nginx/Ingress from buffering SSE!

        OutputStream out = servletResponse.getOutputStream();

        // ---> HERE IS THE UPGRADED STREAMING & CLIENT-DISCONNECT BLOCK <---
        InputStream upstreamStream = upstreamResp.body();
        boolean completionRecorded = false;
        try (upstreamStream;
             BufferedReader reader = new BufferedReader(new InputStreamReader(upstreamStream, StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data: ")) {
                    String rawData = line.substring(6);

                    if ("[DONE]".equals(rawData.trim())) {
                        if (!recordAuditOrRespond(ctx, status, elapsedMs(startNanos), "STREAM_SUCCESS",
                                servletResponse, ctx.traceId(), true)) {
                            streamInterceptor.onAbort(ctx);
                            return false;
                        }
                        completionRecorded = true;
                        String tail = streamInterceptor.onComplete(ctx);
                        if (tail != null && !tail.isEmpty()) {
                            writeToClientOrAbort(out, tail);
                        }
                        writeToClientOrAbort(out, "[DONE]");
                        break;
                    }

                    String processed = streamInterceptor.onChunk(ctx, rawData);
                    if (processed != null && !processed.isEmpty()) {
                        writeToClientOrAbort(out, processed);
                    }
                }
            }
        } catch (ClientDisconnectedException clientDisconnected) {
            // Browser/chatbot closed connection mid-stream.
            // Try-with-resources closes upstreamStream immediately, stopping LLM token billing!
            log.info("Client disconnected mid-stream; aborted upstream LLM generation for traceId={}", ctx.traceId());
            streamInterceptor.onAbort(ctx);
            recordAuditOrRespond(ctx, status, elapsedMs(startNanos), "CLIENT_DISCONNECTED",
                    servletResponse, ctx.traceId(), true);
            return status < 500;
        } catch (IOException upstreamDropped) {
            // Upstream LLM provider cut the stream unexpectedly mid-response
            log.warn("Upstream stream dropped mid-response for traceId={}: {}", ctx.traceId(), upstreamDropped.getMessage());
            streamInterceptor.onAbort(ctx);
            injectMidStreamAlert(out, ctx.traceId(),
                    "Connection to the AI provider was interrupted mid-response. Please retry.");
            recordAuditOrRespond(ctx, 502, elapsedMs(startNanos), "UPSTREAM_STREAM_DROPPED",
                    servletResponse, ctx.traceId(), true);
            return false;
        }

        if (!completionRecorded) {
            if (!recordAuditOrRespond(ctx, status, elapsedMs(startNanos), "STREAM_SUCCESS",
                    servletResponse, ctx.traceId(), true)) {
                streamInterceptor.onAbort(ctx);
                return false;
            }
            String tail = streamInterceptor.onComplete(ctx);
            if (tail != null && !tail.isEmpty()) {
                try {
                    writeToClientOrAbort(out, tail);
                } catch (ClientDisconnectedException clientDisconnected) {
                    streamInterceptor.onAbort(ctx);
                    recordAuditOrRespond(ctx, status, elapsedMs(startNanos), "CLIENT_DISCONNECTED",
                            servletResponse, ctx.traceId(), true);
                    return status < 500;
                }
            }
        }
        return true;
    }

    private boolean handleStandardProxy(
            HttpRequest upstreamReq,
            HttpRequest fallbackReq,
            GovernanceContext ctx,
            HttpServletResponse servletResponse,
            long startNanos
    ) throws Exception {
        HttpResponse<String> upstreamResp =
                sendStandardWithFallback(upstreamReq, fallbackReq, ctx);
        int status = upstreamResp.statusCode();

        if (status >= 400) {
            if (!recordAuditOrRespond(ctx, status, elapsedMs(startNanos),
                    "UPSTREAM_HTTP_" + status, servletResponse, ctx.traceId(), false)) return status < 500;
            handleChatbotIssueGracefully(false, servletResponse, ctx.traceId(),
                    "AI Provider returned HTTP " + status + ". Logged under Trace ID: " + ctx.traceId());
            return status < 500;
        }

        String governedBody = streamInterceptor.onStandardResponse(ctx, upstreamResp.body());
        if (!recordAuditOrRespond(ctx, status, elapsedMs(startNanos), "SUCCESS",
                servletResponse, ctx.traceId(), false)) return false;
        servletResponse.setStatus(status);
        servletResponse.setContentType(MediaType.APPLICATION_JSON_VALUE);
        servletResponse.getOutputStream().write(governedBody.getBytes(StandardCharsets.UTF_8));
        servletResponse.getOutputStream().flush();
        return true;
    }

    private boolean recordAuditOrRespond(
            GovernanceContext ctx,
            int status,
            long latencyMs,
            String outcome,
            HttpServletResponse response,
            String traceId,
            boolean streaming
    ) throws Exception {
        try {
            String auditOutcome = Boolean.parseBoolean(ctx.attributes().get("providerFailoverUsed"))
                    ? outcome + ":FALLBACK_PROVIDER"
                    : outcome;
            eventSink.recordCompletion(ctx, status, latencyMs, auditOutcome);
            return true;
        } catch (AuditPersistenceException ex) {
            log.error("Audit append unavailable for traceId={}; refusing request completion", traceId, ex);
            if (response.isCommitted()) {
                if (streaming) {
                    injectMidStreamAlert(response.getOutputStream(), traceId,
                            "Governance could not confirm durable audit persistence.");
                }
                return false;
            }
            response.setHeader("Retry-After", "1");
            writeJsonError(response, 503, "audit_unavailable",
                    "The governance audit service is temporarily unavailable. Retry the request.", traceId);
            return false;
        }
    }

    /**
     * Writes an SSE frame to the client; wraps client socket IOExceptions so we know
     * the user disconnected (rather than the upstream LLM failing).
     */
    private void writeToClientOrAbort(OutputStream out, String dataPayload) throws ClientDisconnectedException {
        try {
            writeSseEvent(out, dataPayload);
        } catch (IOException e) {
            throw new ClientDisconnectedException(e);
        }
    }

    /**
     * Injects a visible warning directly into an already-open SSE stream if the LLM drops mid-answer.
     */
    private void injectMidStreamAlert(OutputStream out, String traceId, String notice) {
        try {
            String sseAlert = objectMapper.writeValueAsString(Map.of(
                    "id", "gamunu-alert-" + traceId,
                    "object", "chat.completion.chunk",
                    "choices", List.of(Map.of(
                            "index", 0,
                            "delta", Map.of("content", "\n\n⚠️ **[Gamunu Governance Notice]:** " + notice),
                            "finish_reason", "stop"
                    ))
            ));
            writeSseEvent(out, sseAlert);
            writeSseEvent(out, "[DONE]");
        } catch (IOException ignored) {
            // Client already disconnected as well
        }
    }

    /** Returns a JSON gateway error before a stream starts and an SSE notice after it has started. */
    private void handleChatbotIssueGracefully(boolean streaming, HttpServletResponse resp, String traceId, String notice) throws Exception {
        if (resp.isCommitted()) {
            if (streaming) {
                injectMidStreamAlert(resp.getOutputStream(), traceId, notice);
            }
            return;
        }
        writeJsonError(resp, 502, "upstream_provider_issue", notice, traceId);
    }

    private void writeSseEvent(OutputStream out, String dataPayload) throws IOException {
        String frame = "data: " + dataPayload + "\n\n";
        out.write(frame.getBytes(StandardCharsets.UTF_8));
        out.flush(); // Critical: pushes token immediately to user's browser/chatbot!
    }

    private void writeJsonError(HttpServletResponse resp, int status, String code, String message, String traceId) throws Exception {
        resp.setStatus(status);
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        String json = objectMapper.writeValueAsString(Map.of(
                "error", Map.of(
                        "code", code,
                        "message", message,
                        "gamunu_trace_id", traceId
                )
        ));
        resp.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
        resp.getOutputStream().flush();
    }

    private String resolveUpstreamAuth() {
        return "Bearer " + props.upstream().defaultApiKey();
    }

    private HttpRequest buildUpstreamRequest(
            String baseUrl,
            String authorization,
            String serializedBody,
            String traceId
    ) {
        String upstreamUrl = baseUrl.replaceAll("/+$", "") + "/v1/chat/completions";
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(upstreamUrl))
                .timeout(Duration.ofMillis(props.upstream().readTimeoutMs()))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header("X-Gamunu-Trace-Id", traceId)
                .POST(HttpRequest.BodyPublishers.ofString(serializedBody, StandardCharsets.UTF_8));
        if (authorization != null && !authorization.isBlank()) {
            request.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return request.build();
    }

    private HttpResponse<InputStream> sendStreamingWithFallback(
            HttpRequest primary,
            HttpRequest fallback,
            GovernanceContext context
    ) throws IOException, InterruptedException {
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(primary, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException primaryFailure) {
            if (fallback == null) {
                throw primaryFailure;
            }
            log.warn("Primary AI provider connection failed; trying configured fallback for traceId={}",
                    context.traceId());
            context.attributes().put("providerFailoverUsed", "true");
            return httpClient.send(fallback, HttpResponse.BodyHandlers.ofInputStream());
        }
        if (fallback != null && isRetryableProviderStatus(response.statusCode())) {
            response.body().close();
            log.warn("Primary AI provider returned HTTP {}; trying configured fallback for traceId={}",
                    response.statusCode(), context.traceId());
            context.attributes().put("providerFailoverUsed", "true");
            return httpClient.send(fallback, HttpResponse.BodyHandlers.ofInputStream());
        }
        return response;
    }

    private HttpResponse<String> sendStandardWithFallback(
            HttpRequest primary,
            HttpRequest fallback,
            GovernanceContext context
    ) throws IOException, InterruptedException {
        HttpResponse<String> response;
        try {
            response = httpClient.send(primary, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException primaryFailure) {
            if (fallback == null) {
                throw primaryFailure;
            }
            log.warn("Primary AI provider connection failed; trying configured fallback for traceId={}",
                    context.traceId());
            context.attributes().put("providerFailoverUsed", "true");
            return httpClient.send(fallback, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        if (fallback != null && isRetryableProviderStatus(response.statusCode())) {
            log.warn("Primary AI provider returned HTTP {}; trying configured fallback for traceId={}",
                    response.statusCode(), context.traceId());
            context.attributes().put("providerFailoverUsed", "true");
            return httpClient.send(fallback, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        return response;
    }

    private boolean isRetryableProviderStatus(int status) {
        return status == 429 || status >= 500;
    }

    private long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static final class ClientDisconnectedException extends Exception {
        ClientDisconnectedException(Throwable cause) {
            super(cause);
        }
    }
}