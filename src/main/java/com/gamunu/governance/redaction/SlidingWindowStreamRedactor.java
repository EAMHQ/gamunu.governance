package com.gamunu.governance.redaction;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.StreamChunkInterceptor;
import com.gamunu.governance.redaction.PiiRedactionEngine.InspectionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Replaces DefaultGovernanceHooks.defaultStreamInterceptor automatically via @ConditionalOnMissingBean.
 * Uses a 48-character sliding lookahead buffer per traceId so PII split across SSE chunks cannot slip past.
 */
@Component
public class SlidingWindowStreamRedactor implements StreamChunkInterceptor {

    private static final Logger log = LoggerFactory.getLogger(SlidingWindowStreamRedactor.class);
    private static final int LOOKAHEAD_WINDOW = 48;

    private final PiiRedactionEngine redactionEngine;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, StringBuilder> traceBuffers = new ConcurrentHashMap<>();

    public SlidingWindowStreamRedactor(PiiRedactionEngine redactionEngine, ObjectMapper objectMapper) {
        this.redactionEngine = redactionEngine;
        this.objectMapper = objectMapper;
    }

    @Override
    public String onChunk(GovernanceContext ctx, String rawChunk) {
        if ("[DONE]".equals(rawChunk)) {
            return rawChunk;
        }

        try {
            JsonNode root = objectMapper.readTree(rawChunk);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return rawChunk;
            }

            JsonNode delta = choices.get(0).path("delta");
            if (!delta.isObject() || !delta.has("content") || delta.get("content").isNull()) {
                return rawChunk;
            }

            String incomingToken = delta.get("content").asString();
            StringBuilder buffer = traceBuffers.computeIfAbsent(ctx.traceId(), k -> new StringBuilder());
            buffer.append(incomingToken);

            // Redact across the combined buffered text so cross-chunk tokens are caught
            InspectionResult result = redactionEngine.inspectAndRedact(buffer.toString());
            buffer.setLength(0);
            buffer.append(result.sanitizedText());

            // Emit everything except the trailing 48 chars (held back in case a pattern is still forming)
            if (buffer.length() <= LOOKAHEAD_WINDOW) {
                return ""; // Hold until more tokens arrive or stream completes
            }

            int flushLength = buffer.length() - LOOKAHEAD_WINDOW;
            String safeToEmit = buffer.substring(0, flushLength);
            buffer.delete(0, flushLength);

            ((ObjectNode) delta).put("content", safeToEmit);
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("Could not inspect streamed response chunk for traceId={}: {}",
                    ctx.traceId(), e.getMessage());
            return rawChunk;
        }
    }

    @Override
    public String onStandardResponse(GovernanceContext ctx, String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode choices = root.path("choices");
            if (!root.isObject() || !choices.isArray()) {
                return responseBody;
            }

            for (JsonNode choice : choices) {
                JsonNode message = choice.path("message");
                if (!message.isObject()) {
                    continue;
                }

                JsonNode content = message.get("content");
                if (content != null && content.isString()) {
                    InspectionResult result = redactionEngine.inspectAndRedact(content.asString());
                    ((ObjectNode) message).put("content", result.sanitizedText());
                } else if (content != null && content.isArray()) {
                    for (JsonNode part : content) {
                        if (part.isObject()
                                && "text".equals(part.path("type").asString())
                                && part.path("text").isString()) {
                            InspectionResult result = redactionEngine.inspectAndRedact(
                                    part.path("text").asString());
                            ((ObjectNode) part).put("text", result.sanitizedText());
                        }
                    }
                }
            }
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("Could not inspect standard response for traceId={}: {}",
                    ctx.traceId(), e.getMessage());
            return responseBody;
        }
    }

    @Override
    public String onComplete(GovernanceContext ctx) {
        StringBuilder remaining = traceBuffers.remove(ctx.traceId());
        if (remaining == null || remaining.isEmpty()) {
            return "";
        }

        InspectionResult finalCheck = redactionEngine.inspectAndRedact(remaining.toString());
        if (finalCheck.sanitizedText().isEmpty()) {
            return "";
        }

        try {
            // Emit final flushed tail as an OpenAI-compatible delta chunk before [DONE]
            ObjectNode wrapper = objectMapper.createObjectNode();
            wrapper.put("object", "chat.completion.chunk");
            ObjectNode choice = wrapper.putArray("choices").addObject();
            choice.put("index", 0);
            choice.putObject("delta").put("content", finalCheck.sanitizedText());
            return objectMapper.writeValueAsString(wrapper);
        } catch (Exception e) {
            log.error("Could not serialize final streamed response tail for traceId={}: {}",
                    ctx.traceId(), e.getMessage());
            return "";
        }
    }
}