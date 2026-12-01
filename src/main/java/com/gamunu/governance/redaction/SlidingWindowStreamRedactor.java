// SPDX-License-Identifier: Apache-2.0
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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Replaces DefaultGovernanceHooks.defaultStreamInterceptor automatically via @ConditionalOnMissingBean.
 * Uses a 48-character sliding lookahead buffer per traceId so PII split across SSE chunks cannot slip past.
 */
@Component
public class SlidingWindowStreamRedactor implements StreamChunkInterceptor {

    private static final Logger log = LoggerFactory.getLogger(SlidingWindowStreamRedactor.class);
    private static final int LOOKAHEAD_WINDOW = 48;
    private static final Set<String> SENSITIVE_TEXT_FIELDS =
            Set.of("content", "arguments", "text", "refusal");

    private record StreamField(int choiceIndex, List<String> path) {}

    private final PiiRedactionEngine redactionEngine;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, ConcurrentHashMap<StreamField, StringBuilder>> traceBuffers =
            new ConcurrentHashMap<>();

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

            for (int choiceIndex = 0; choiceIndex < choices.size(); choiceIndex++) {
                JsonNode delta = choices.get(choiceIndex).path("delta");
                if (delta.isObject()) {
                    redactDeltaNode(ctx, choiceIndex, delta, new ArrayList<>(), null,
                            safeText -> {});
                }
            }
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            log.error("Could not inspect streamed response chunk for traceId={}", ctx.traceId(), e);
            throw new IllegalStateException("Could not safely inspect streamed response", e);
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
                if (message.isObject()) {
                    redactResponseNode(ctx, message, null, safeText -> {});
                }
            }
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            log.error("Could not inspect standard response for traceId={}", ctx.traceId(), e);
            throw new IllegalStateException("Could not safely inspect standard response", e);
        }
    }

    @Override
    public String onComplete(GovernanceContext ctx) {
        Map<StreamField, StringBuilder> remaining = traceBuffers.remove(ctx.traceId());
        if (remaining == null || remaining.isEmpty()) {
            return "";
        }

        try {
            ObjectNode wrapper = objectMapper.createObjectNode();
            wrapper.put("object", "chat.completion.chunk");
            Map<Integer, ObjectNode> deltas = new LinkedHashMap<>();
            for (Map.Entry<StreamField, StringBuilder> entry : remaining.entrySet()) {
                InspectionResult finalCheck = redactionEngine.inspectAndRedact(entry.getValue().toString());
                recordDetectedTags(ctx, finalCheck.detectedCategories());
                if (!finalCheck.sanitizedText().isEmpty()) {
                    ObjectNode delta = deltas.computeIfAbsent(
                            entry.getKey().choiceIndex(), ignored -> objectMapper.createObjectNode());
                    setTextAtPath(delta, entry.getKey().path(), 0, finalCheck.sanitizedText());
                }
            }

            if (deltas.isEmpty()) {
                return "";
            }
            var choices = wrapper.putArray("choices");
            deltas.forEach((index, delta) -> {
                ObjectNode choice = choices.addObject();
                choice.put("index", index);
                choice.set("delta", delta);
            });
            return objectMapper.writeValueAsString(wrapper);
        } catch (Exception e) {
            log.error("Could not serialize final streamed response tail for traceId={}", ctx.traceId(), e);
            throw new IllegalStateException("Could not serialize final streamed response tail", e);
        }
    }

    @Override
    public void onAbort(GovernanceContext ctx) {
        traceBuffers.remove(ctx.traceId());
    }

    private void redactResponseNode(
            GovernanceContext ctx,
            JsonNode node,
            String fieldName,
            java.util.function.Consumer<JsonNode> replace
    ) {
        if (node.isTextual() && fieldName != null
                && SENSITIVE_TEXT_FIELDS.contains(fieldName.toLowerCase(java.util.Locale.ROOT))) {
            InspectionResult result = redactionEngine.inspectAndRedact(node.asString());
            recordDetectedTags(ctx, result.detectedCategories());
            replace.accept(objectMapper.createObjectNode().put("value", result.sanitizedText()).get("value"));
            return;
        }

        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> fieldNames = new ArrayList<>();
            object.properties().forEach(property -> fieldNames.add(property.getKey()));
            for (String childName : fieldNames) {
                redactResponseNode(ctx, object.get(childName), childName,
                        value -> object.set(childName, value));
            }
        } else if (node.isArray()) {
            var array = (tools.jackson.databind.node.ArrayNode) node;
            for (int index = 0; index < array.size(); index++) {
                int childIndex = index;
                redactResponseNode(ctx, array.get(index), fieldName,
                        value -> array.set(childIndex, value));
            }
        }
    }

    private void recordDetectedTags(GovernanceContext ctx, Set<String> detectedTags) {
        if (detectedTags.isEmpty()) {
            return;
        }
        Set<String> combined = new LinkedHashSet<>();
        String current = ctx.attributes().get("riskTags");
        if (current != null && !current.isBlank()) {
            combined.addAll(Set.of(current.split(",")));
        }
        combined.addAll(detectedTags);
        ctx.attributes().put("riskTags", String.join(",", combined));
    }

    private void redactDeltaNode(
            GovernanceContext ctx,
            int choiceIndex,
            JsonNode node,
            List<String> path,
            String fieldName,
            java.util.function.Consumer<JsonNode> replace
    ) {
        if (node.isTextual() && fieldName != null
                && SENSITIVE_TEXT_FIELDS.contains(fieldName.toLowerCase(java.util.Locale.ROOT))) {
            StreamField field = new StreamField(choiceIndex, List.copyOf(path));
            StringBuilder buffer = traceBuffers
                    .computeIfAbsent(ctx.traceId(), ignored -> new ConcurrentHashMap<>())
                    .computeIfAbsent(field, ignored -> new StringBuilder());
            buffer.append(node.asString());
            InspectionResult result = redactionEngine.inspectAndRedact(buffer.toString());
            recordDetectedTags(ctx, result.detectedCategories());
            buffer.setLength(0);
            buffer.append(result.sanitizedText());
            int flushLength = Math.max(0, buffer.length() - LOOKAHEAD_WINDOW);
            String safeText = buffer.substring(0, flushLength);
            buffer.delete(0, flushLength);
            replace.accept(objectMapper.createObjectNode().put("value", safeText).get("value"));
            return;
        }

        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> fieldNames = new ArrayList<>();
            object.properties().forEach(property -> fieldNames.add(property.getKey()));
            for (String childName : fieldNames) {
                List<String> childPath = new ArrayList<>(path);
                childPath.add(childName);
                redactDeltaNode(ctx, choiceIndex, object.get(childName), childPath, childName,
                        value -> object.set(childName, value));
            }
        } else if (node.isArray()) {
            var array = (tools.jackson.databind.node.ArrayNode) node;
            for (int index = 0; index < array.size(); index++) {
                List<String> childPath = new ArrayList<>(path);
                childPath.add(Integer.toString(index));
                int childIndex = index;
                redactDeltaNode(ctx, choiceIndex, array.get(index), childPath, fieldName,
                        value -> array.set(childIndex, value));
            }
        }
    }

    private void setTextAtPath(JsonNode root, List<String> path, int position, String value) {
        if (position >= path.size()) {
            return;
        }
        String part = path.get(position);
        boolean last = position == path.size() - 1;
        if (root instanceof ObjectNode object) {
            if (last) {
                object.put(part, value);
                return;
            }
            JsonNode child = object.get(part);
            if (child == null || child.isNull()) {
                child = isArrayIndex(path.get(position + 1))
                        ? objectMapper.createArrayNode()
                        : objectMapper.createObjectNode();
                object.set(part, child);
            }
            setTextAtPath(child, path, position + 1, value);
            return;
        }
        if (root instanceof tools.jackson.databind.node.ArrayNode array && isArrayIndex(part)) {
            int index = Integer.parseInt(part);
            while (array.size() <= index) {
                array.addNull();
            }
            if (last) {
                array.set(index, objectMapper.createObjectNode().put("value", value).get("value"));
                return;
            }
            JsonNode child = array.get(index);
            if (child == null || child.isNull()) {
                child = isArrayIndex(path.get(position + 1))
                        ? objectMapper.createArrayNode()
                        : objectMapper.createObjectNode();
                array.set(index, child);
            }
            setTextAtPath(child, path, position + 1, value);
        }
    }

    private boolean isArrayIndex(String value) {
        return value.chars().allMatch(Character::isDigit);
    }
}