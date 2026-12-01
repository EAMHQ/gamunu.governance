// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.redaction;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlidingWindowStreamRedactorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SlidingWindowStreamRedactor redactor =
            new SlidingWindowStreamRedactor(new PiiRedactionEngine(), objectMapper);

    @Test
    void redactsStandardJsonMessageContent() throws Exception {
        String response = """
                {"choices":[{"message":{"role":"assistant","content":"Contact alice@example.com; SSN 123-45-6789"}}]}
                """;

        String redacted = redactor.onStandardResponse(context("standard"), response);

        assertFalse(redacted.contains("alice@example.com"));
        assertFalse(redacted.contains("123-45-6789"));
        assertTrue(redacted.contains("[REDACTED:EMAIL]"));
        assertTrue(redacted.contains("[REDACTED:SSN]"));
    }

    @Test
    void redactsTextPartsInMultimodalStandardResponses() throws Exception {
        String response = """
                {"choices":[{"message":{"content":[{"type":"text","text":"Email alice@example.com"},{"type":"image_url","image_url":{"url":"data:image/png;base64,abc"}}]}}]}
                """;

        String redacted = redactor.onStandardResponse(context("multimodal"), response);
        var parsed = objectMapper.readTree(redacted);

        assertTrue(parsed.path("choices").get(0).path("message").path("content")
                .get(0).path("text").asString().contains("[REDACTED:EMAIL]"));
        assertEquals("data:image/png;base64,abc", parsed.path("choices").get(0)
                .path("message").path("content").get(1).path("image_url").path("url").asString());
    }

    @Test
    void redactsStandardToolArgumentsAndRefusalText() throws Exception {
        String response = """
                {"choices":[{"message":{
                  "refusal":"I cannot share SSN 123-45-6789",
                  "tool_calls":[{"function":{"arguments":"{\\"email\\":\\"alice@example.com\\"}"}}]
                }}]}
                """;

        String redacted = redactor.onStandardResponse(context("standard-tools"), response);

        assertFalse(redacted.contains("123-45-6789"));
        assertFalse(redacted.contains("alice@example.com"));
        assertTrue(redacted.contains("[REDACTED:SSN]"));
        assertTrue(redacted.contains("[REDACTED:EMAIL]"));
    }

    @Test
    void redactsSensitiveTextSplitAcrossStreamChunks() throws Exception {
        String first = """
                {"choices":[{"delta":{"content":"SSN: "}}]}
                """;
        String second = """
                {"choices":[{"delta":{"content":"123-45-6789"}}]}
                """;

        var firstChunk = objectMapper.readTree(redactor.onChunk(context("stream"), first));
        var secondChunk = objectMapper.readTree(redactor.onChunk(context("stream"), second));
        assertEquals("", firstChunk.path("choices").get(0).path("delta").path("content").asString());
        assertEquals("", secondChunk.path("choices").get(0).path("delta").path("content").asString());

        String tail = redactor.onComplete(context("stream"));
        assertFalse(tail.contains("123-45-6789"));
        assertTrue(tail.contains("[REDACTED:SSN]"));
    }

    @Test
    void preservesUnsupportedProviderResponseShape() {
        String response = "{\"output\":\"provider-specific\"}";

        assertEquals(response, redactor.onStandardResponse(context("unsupported"), response));
    }

    @Test
    void redactsToolArgumentsSplitAcrossStreamingChunks() throws Exception {
        String first = """
                {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\\"email\\":\\"alice@"}}]}}]}
                """;
        String second = """
                {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"example.com\\"}"}}]}}]}
                """;

        redactor.onChunk(context("tool-stream"), first);
        redactor.onChunk(context("tool-stream"), second);
        String tail = redactor.onComplete(context("tool-stream"));

        assertFalse(tail.contains("alice@example.com"));
        assertTrue(tail.contains("[REDACTED:EMAIL]"));
    }

    @Test
    void discardsUnflushedStreamTailWhenAborted() throws Exception {
        GovernanceContext context = context("aborted-stream");
        String chunk = """
                {"choices":[{"delta":{"content":"abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyz"}}]}
                """;

        redactor.onChunk(context, chunk);
        redactor.onAbort(context);

        assertEquals("", redactor.onComplete(context));
    }

    @Test
    void failsClosedWhenAStandardResponseCannotBeInspected() {
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> redactor.onStandardResponse(context("invalid"), "{\"choices\":"));
    }

    private GovernanceContext context(String traceId) {
        return new GovernanceContext(traceId, "tenant-a", "subject-a", "test-model", true,
                new HashMap<>());
    }
}
