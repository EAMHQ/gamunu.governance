// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy;

import com.gamunu.governance.proxy.model.ChatCompletionEnvelope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatCompletionEnvelopeCompatibilityTest {

    @Test
    void preservesCommonOpenAiCompatibleToolAndMultimodalFields() throws Exception {
        String request = """
                {
                  "model": "example-model",
                  "messages": [
                    {"role": "user", "content": [{"type": "text", "text": "Summarize this"}]},
                    {"role": "assistant", "tool_calls": [
                      {"id": "call-1", "type": "function",
                       "function": {"name": "lookup", "arguments": "{\\"id\\":\\"42\\"}"}}
                    ]}
                  ],
                  "tools": [{"type": "function", "function": {"name": "lookup"}}],
                  "tool_choice": "auto",
                  "response_format": {"type": "json_object"},
                  "stream": true
                }
                """;
        ChatCompletionEnvelope envelope =
                new com.fasterxml.jackson.databind.ObjectMapper().readValue(request, ChatCompletionEnvelope.class);

        Map<String, Object> payload = envelope.toUnifiedMap();
        assertEquals("example-model", payload.get("model"));
        assertEquals(true, payload.get("stream"));
        assertEquals("auto", payload.get("tool_choice"));
        assertTrue(payload.get("tools") instanceof List<?>);
        assertTrue(payload.get("response_format") instanceof Map<?, ?>);
        Map<?, ?> assistantMessage = (Map<?, ?>) ((List<?>) payload.get("messages")).get(1);
        assertTrue(assistantMessage.get("tool_calls") instanceof List<?>);
    }
}
