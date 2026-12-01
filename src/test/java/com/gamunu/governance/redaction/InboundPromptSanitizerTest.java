// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.redaction;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InboundPromptSanitizerTest {

    private final InboundPromptSanitizer sanitizer = new InboundPromptSanitizer(new PiiRedactionEngine());

    @Test
    void redactsTextPartsAndBlocksSecretsInsideToolArguments() {
        Map<String, Object> textPart = new HashMap<>(Map.of("type", "text", "text", "Email alice@example.com"));
        Map<String, Object> toolFunction = new HashMap<>(Map.of(
                "name", "lookup",
                "arguments", "{\"credential\":\"AKIA1234567890ABCDEF\"}"
        ));
        Map<String, Object> toolCall = new HashMap<>(Map.of("function", toolFunction));
        Map<String, Object> message = new HashMap<>(Map.of(
                "content", new ArrayList<>(List.of(textPart)),
                "tool_calls", new ArrayList<>(List.of(toolCall))
        ));
        Map<String, Object> payload = new HashMap<>(Map.of("messages", new ArrayList<>(List.of(message))));
        GovernanceContext context = new GovernanceContext(
                "trace", "tenant", "subject", "model", false, new HashMap<>());

        var decision = sanitizer.sanitizeInboundMessages(context, payload, true);

        assertInstanceOf(PolicyDecision.Deny.class, decision.orElseThrow());
        Map<?, ?> sanitizedMessage = (Map<?, ?>) ((List<?>) payload.get("messages")).get(0);
        assertTrue(((Map<?, ?>) ((List<?>) sanitizedMessage.get("content")).get(0))
                .get("text").toString().contains("[REDACTED:EMAIL]"));
    }

    @Test
    void scansToolArgumentsInTheirStructuredForm() {
        Map<String, Object> args = new HashMap<>(Map.of("email", "alice@example.com"));
        Map<String, Object> function = new HashMap<>(Map.of("arguments", args));
        Map<String, Object> toolCall = new HashMap<>(Map.of("function", function));
        Map<String, Object> message = new HashMap<>(Map.of("tool_calls", List.of(toolCall)));
        Map<String, Object> payload = new HashMap<>(Map.of("messages", List.of(message)));
        GovernanceContext context = new GovernanceContext(
                "trace", "tenant", "subject", "model", false, new HashMap<>());

        assertTrue(sanitizer.sanitizeInboundMessages(context, payload, true).isEmpty());
        Map<?, ?> sanitizedMessage = (Map<?, ?>) ((List<?>) payload.get("messages")).get(0);
        Map<?, ?> sanitizedToolCall = (Map<?, ?>) ((List<?>) sanitizedMessage.get("tool_calls")).get(0);
        Map<?, ?> sanitizedFunction = (Map<?, ?>) sanitizedToolCall.get("function");
        Map<?, ?> sanitizedArgs = (Map<?, ?>) sanitizedFunction.get("arguments");
        assertTrue(sanitizedArgs.get("email").toString().contains("[REDACTED:EMAIL]"));
    }
}
