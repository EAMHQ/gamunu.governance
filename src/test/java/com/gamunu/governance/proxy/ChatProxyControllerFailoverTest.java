// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy;

import com.gamunu.governance.config.GamunuProperties;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyEvaluator;
import com.gamunu.governance.proxy.spi.GovernanceContracts.StreamChunkInterceptor;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatProxyControllerFailoverTest {

    @Test
    void retriesStandardRequestAtConfiguredFallbackAfterPrimaryServerError() throws Exception {
        AtomicInteger primaryRequests = new AtomicInteger();
        AtomicInteger fallbackRequests = new AtomicInteger();
        AtomicInteger primaryAuthorization = new AtomicInteger();
        AtomicInteger fallbackAuthorization = new AtomicInteger();
        HttpServer primary = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer fallback = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        primary.createContext("/v1/chat/completions", exchange -> {
            primaryRequests.incrementAndGet();
            if ("Bearer primary-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                primaryAuthorization.incrementAndGet();
            }
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        fallback.createContext("/v1/chat/completions", exchange -> {
            fallbackRequests.incrementAndGet();
            if ("Bearer fallback-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                fallbackAuthorization.incrementAndGet();
            }
            byte[] body = """
                    {"choices":[{"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        primary.start();
        fallback.start();

        try {
            String primaryUrl = "http://127.0.0.1:" + primary.getAddress().getPort();
            String fallbackUrl = "http://127.0.0.1:" + fallback.getAddress().getPort();
            PolicyEvaluator evaluator = mock(PolicyEvaluator.class);
            when(evaluator.evaluatePreFlight(any(), any()))
                    .thenReturn(new PolicyDecision.Allow("test-policy", false));
            when(evaluator.tryAcquireUpstreamPermission()).thenReturn(true);
            StreamChunkInterceptor interceptor = mock(StreamChunkInterceptor.class);
            when(interceptor.onStandardResponse(any(), any())).thenAnswer(invocation -> invocation.getArgument(1));
            VerifiedCallerIdentity identity = mock(VerifiedCallerIdentity.class);
            when(identity.currentCaller("BROWSER")).thenReturn(Optional.of(new CallerClaims(
                    "subject", "user@example.com", "tenant-a", "idp", "ENGINEERING",
                    ClearanceLevel.INTERNAL, ClientSurface.BROWSER, null)));

            ChatProxyController controller = new ChatProxyController(
                    new GamunuProperties(
                            GamunuProperties.DeploymentMode.GATEWAY,
                            new GamunuProperties.SetupConfig(false),
                            new GamunuProperties.UpstreamConfig(
                                    primaryUrl, fallbackUrl, "primary-key", 1_000, 3_000, "fallback-key"),
                            new GamunuProperties.McpConfig(Map.of(), 1_000, 3_000)),
                    evaluator,
                    interceptor,
                    mock(GovernanceEventSink.class),
                    new com.fasterxml.jackson.databind.ObjectMapper(),
                    identity);
            var envelope = new com.gamunu.governance.proxy.model.ChatCompletionEnvelope();
            envelope.setModel("test-model");
            envelope.setMessages(List.of(Map.of("role", "user", "content", "hello")));
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setRemoteAddr("127.0.0.1");
            request.addHeader("Authorization", "Bearer incoming-oidc-token");
            MockHttpServletResponse response = new MockHttpServletResponse();

            controller.proxyChatCompletions(envelope, null, request, response);

            assertEquals(1, primaryRequests.get());
            assertEquals(1, fallbackRequests.get());
            assertEquals(1, primaryAuthorization.get());
            assertEquals(1, fallbackAuthorization.get());
            assertEquals(200, response.getStatus());
            assertEquals("hello", new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(response.getContentAsString()).path("choices").get(0)
                    .path("message").path("content").asText());
        } finally {
            primary.stop(0);
            fallback.stop(0);
        }
    }

    @Test
    void refusesToStartWhenPrimaryProviderKeyIsMissing() {
        assertThrows(IllegalStateException.class, () -> controllerProperties(
                "https://primary.example.com", "", "", ""));
    }

    @Test
    void refusesToStartWhenFallbackProviderHasNoDedicatedKey() {
        assertThrows(IllegalStateException.class, () -> controllerProperties(
                "https://primary.example.com", "https://fallback.example.com",
                "primary-key", ""));
    }

    @Test
    void refusesToStartWhenProvidersReuseTheSameKey() {
        assertThrows(IllegalStateException.class, () -> controllerProperties(
                "https://primary.example.com", "https://fallback.example.com",
                "shared-key", "shared-key"));
    }

    private static ChatProxyController controllerProperties(
            String primaryUrl, String fallbackUrl, String primaryKey, String fallbackKey
    ) {
        return new ChatProxyController(
                new GamunuProperties(
                        GamunuProperties.DeploymentMode.GATEWAY,
                        new GamunuProperties.SetupConfig(false),
                        new GamunuProperties.UpstreamConfig(
                                primaryUrl, fallbackUrl, primaryKey, 1_000, 3_000, fallbackKey),
                        new GamunuProperties.McpConfig(Map.of(), 1_000, 3_000)),
                mock(PolicyEvaluator.class),
                mock(StreamChunkInterceptor.class),
                mock(GovernanceEventSink.class),
                new com.fasterxml.jackson.databind.ObjectMapper(),
                mock(VerifiedCallerIdentity.class));
    }
}
