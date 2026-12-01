package com.gamunu.governance.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.proxy.model.ChatCompletionEnvelope;
import com.gamunu.governance.proxy.spi.GovernanceContracts.*;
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
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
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
            writeJsonError(servletResponse, 403, "tenant_header_mismatch",
                    "The requested tenant does not match the authenticated caller.", traceId);
            eventSink.recordCompletion(ctx, 403, elapsedMs(startNanos), "DENIED:tenant_header_mismatch");
            return;
        }

        // 1. Pre-flight governance check using verified claims and local caches
        PolicyDecision decision = policyEvaluator.evaluatePreFlight(ctx, unifiedPayload);
        if (decision instanceof PolicyDecision.Deny deny) {
            writeJsonError(servletResponse, deny.httpStatus(), deny.errorCode(), deny.userSafeMessage(), traceId);
            eventSink.recordCompletion(ctx, deny.httpStatus(), elapsedMs(startNanos), "DENIED:" + deny.errorCode());
            return;
        }

        Object effectiveModel = unifiedPayload.get("model");
        if (effectiveModel instanceof String model) {
            ctx.attributes().put("effectiveModel", model);
        }

        // 2. Build Upstream LLM Request
        HttpRequest upstreamRequest;
        try {
            String upstreamUrl = props.upstream().baseUrl().replaceAll("/+$", "") + "/v1/chat/completions";
            String outboundAuth = resolveUpstreamAuth(authHeader);
            String serializedBody = objectMapper.writeValueAsString(unifiedPayload);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(upstreamUrl))
                    .timeout(Duration.ofMillis(props.upstream().readTimeoutMs()))
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .header("X-Gamunu-Trace-Id", traceId)
                    .POST(HttpRequest.BodyPublishers.ofString(serializedBody, StandardCharsets.UTF_8));

            if (outboundAuth != null && !outboundAuth.isBlank()) {
                reqBuilder.header(HttpHeaders.AUTHORIZATION, outboundAuth);
            }
            upstreamRequest = reqBuilder.build();
        } catch (Exception ex) {
            log.error("Failed to prepare upstream request for traceId={}: {}", traceId, ex.getMessage());
            handleChatbotIssueGracefully(envelope.isStreaming(), servletResponse, traceId,
                    "The upstream request could not be prepared. Gamunu Governance isolated the fault (Trace: " + traceId + ").");
            eventSink.recordCompletion(ctx, 502, elapsedMs(startNanos), "UPSTREAM_REQUEST_PREPARATION_FAILED");
            return;
        }

        if (!policyEvaluator.tryAcquireUpstreamPermission()) {
            writeJsonError(servletResponse, 503, "upstream_capacity_or_circuit_open",
                    "The gateway is at capacity or the upstream provider is temporarily degraded.", traceId);
            eventSink.recordCompletion(ctx, 503, elapsedMs(startNanos), "UPSTREAM_CAPACITY_OR_CIRCUIT_OPEN");
            return;
        }

        long upstreamStartNanos = System.nanoTime();
        boolean upstreamSuccessful = false;
        try {
            // 3. Execute & Govern Response
            if (envelope.isStreaming()) {
                upstreamSuccessful = handleStreamingProxy(upstreamRequest, ctx, servletResponse, startNanos);
            } else {
                upstreamSuccessful = handleStandardProxy(upstreamRequest, ctx, servletResponse, startNanos);
            }
        } catch (Exception ex) {
            log.error("Upstream LLM failure for traceId={}: {}", traceId, ex.getMessage());
            handleChatbotIssueGracefully(envelope.isStreaming(), servletResponse, traceId,
                    "The AI provider is temporarily unreachable. Gamunu Governance isolated the fault (Trace: " + traceId + ").");
            eventSink.recordCompletion(ctx, 502, elapsedMs(startNanos), "UPSTREAM_EXCEPTION");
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
            GovernanceContext ctx,
            HttpServletResponse servletResponse,
            long startNanos
    ) throws Exception {
        HttpResponse<InputStream> upstreamResp = httpClient.send(upstreamReq, HttpResponse.BodyHandlers.ofInputStream());
        int status = upstreamResp.statusCode();

        if (status >= 400) {
            upstreamResp.body().close();
            handleChatbotIssueGracefully(true, servletResponse, ctx.traceId(),
                    "AI Provider reported an issue (HTTP " + status + "). Please retry shortly.");
            eventSink.recordCompletion(ctx, status, elapsedMs(startNanos), "UPSTREAM_HTTP_" + status);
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
        try (upstreamStream;
             BufferedReader reader = new BufferedReader(new InputStreamReader(upstreamStream, StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data: ")) {
                    String rawData = line.substring(6);

                    if ("[DONE]".equals(rawData.trim())) {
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
            eventSink.recordCompletion(ctx, status, elapsedMs(startNanos), "CLIENT_DISCONNECTED");
            return status < 500;
        } catch (IOException upstreamDropped) {
            // Upstream LLM provider cut the stream unexpectedly mid-response
            log.warn("Upstream stream dropped mid-response for traceId={}: {}", ctx.traceId(), upstreamDropped.getMessage());
            injectMidStreamAlert(out, ctx.traceId(),
                    "Connection to the AI provider was interrupted mid-response. Please retry.");
            eventSink.recordCompletion(ctx, 502, elapsedMs(startNanos), "UPSTREAM_STREAM_DROPPED");
            return false;
        }

        eventSink.recordCompletion(ctx, status, elapsedMs(startNanos), "STREAM_SUCCESS");
        return true;
    }

    private boolean handleStandardProxy(
            HttpRequest upstreamReq,
            GovernanceContext ctx,
            HttpServletResponse servletResponse,
            long startNanos
    ) throws Exception {
        HttpResponse<String> upstreamResp = httpClient.send(upstreamReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = upstreamResp.statusCode();

        if (status >= 400) {
            handleChatbotIssueGracefully(false, servletResponse, ctx.traceId(),
                    "AI Provider returned HTTP " + status + ". Logged under Trace ID: " + ctx.traceId());
            eventSink.recordCompletion(ctx, status, elapsedMs(startNanos), "UPSTREAM_HTTP_" + status);
            return status < 500;
        }

        String governedBody = streamInterceptor.onStandardResponse(ctx, upstreamResp.body());
        servletResponse.setStatus(status);
        servletResponse.setContentType(MediaType.APPLICATION_JSON_VALUE);
        servletResponse.getOutputStream().write(governedBody.getBytes(StandardCharsets.UTF_8));
        servletResponse.getOutputStream().flush();
        eventSink.recordCompletion(ctx, status, elapsedMs(startNanos), "SUCCESS");
        return true;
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

    private String resolveUpstreamAuth(String incomingAuth) {
        if (props.upstream().defaultApiKey() != null && !props.upstream().defaultApiKey().isBlank()) {
            return "Bearer " + props.upstream().defaultApiKey();
        }
        return incomingAuth;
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