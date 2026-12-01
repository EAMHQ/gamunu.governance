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
    void redactsSensitiveTextSplitAcrossStreamChunks() throws Exception {
        String first = """
                {"choices":[{"delta":{"content":"SSN: "}}]}
                """;
        String second = """
                {"choices":[{"delta":{"content":"123-45-6789"}}]}
                """;

        assertEquals("", redactor.onChunk(context("stream"), first));
        assertEquals("", redactor.onChunk(context("stream"), second));

        String tail = redactor.onComplete(context("stream"));
        assertFalse(tail.contains("123-45-6789"));
        assertTrue(tail.contains("[REDACTED:SSN]"));
    }

    @Test
    void preservesUnsupportedProviderResponseShape() {
        String response = "{\"output\":\"provider-specific\"}";

        assertEquals(response, redactor.onStandardResponse(context("unsupported"), response));
    }

    private GovernanceContext context(String traceId) {
        return new GovernanceContext(traceId, "tenant-a", "subject-a", "test-model", true,
                new HashMap<>());
    }
}
