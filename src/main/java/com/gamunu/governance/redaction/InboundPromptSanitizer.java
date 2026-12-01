// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.redaction;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.gamunu.governance.redaction.PiiRedactionEngine.InspectionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class InboundPromptSanitizer {

    private static final Logger log = LoggerFactory.getLogger(InboundPromptSanitizer.class);
    private final PiiRedactionEngine engine;
    private record SanitizedValue(Object value, boolean containsCriticalSecret) {}

    public InboundPromptSanitizer(PiiRedactionEngine engine) {
        this.engine = engine;
    }

    /**
     * Mutates the outbound payload's message contents in-place with redacted strings
     * when policy.redactPii() is enabled, and records detected risk tags for the audit log.
     */
    public Optional<PolicyDecision.Deny> sanitizeInboundMessages(
            GovernanceContext ctx,
            Map<String, Object> payload,
            boolean redactEnabled
    ) {
        Object messagesObj = payload.get("messages");
        if (!(messagesObj instanceof List<?> rawMessages)) {
            return Optional.empty();
        }

        Set<String> allDetectedTags = new LinkedHashSet<>();
        List<Object> sanitizedMessages = new ArrayList<>(rawMessages.size());

        for (Object item : rawMessages) {
            if (item instanceof Map<?, ?> msgMapRaw) {
                Map<String, Object> msgMap = new LinkedHashMap<>();
                msgMapRaw.forEach((key, value) -> {
                    if (key instanceof String stringKey) {
                        msgMap.put(stringKey, value);
                    }
                });
                for (String field : List.of("content", "tool_calls", "function_call")) {
                    if (msgMap.containsKey(field)) {
                        SanitizedValue sanitized = inspectValue(
                                msgMap.get(field), redactEnabled, allDetectedTags);
                        msgMap.put(field, sanitized.value());
                        if (!sanitized.containsCriticalSecret()) {
                            continue;
                        }
                        recordDetectedTags(ctx, allDetectedTags);
                        log.warn("[DLP-BLOCK] Blocked outbound cloud/API secret in traceId={} tags={}",
                                ctx.traceId(), allDetectedTags);
                        sanitizedMessages.add(msgMap);
                        payload.put("messages", sanitizedMessages);
                        return Optional.of(new PolicyDecision.Deny(422, "critical_secret_detected",
                                "Request blocked: raw API keys or cloud credentials cannot be sent to external AI models."));
                    }
                }
                sanitizedMessages.add(msgMap);
            } else {
                sanitizedMessages.add(item);
            }
        }
        payload.put("messages", sanitizedMessages);

        if (!allDetectedTags.isEmpty()) {
            recordDetectedTags(ctx, allDetectedTags);
            log.info("[DLP-REDACTED] traceId={} scrubbed entities={}", ctx.traceId(), allDetectedTags);
        }

        return Optional.empty();
    }

    private SanitizedValue inspectValue(
            Object value,
            boolean redactEnabled,
            Set<String> detectedTags
    ) {
        if (value instanceof String text) {
            InspectionResult result = engine.inspectAndRedact(text);
            detectedTags.addAll(result.detectedCategories());
            Object sanitized = redactEnabled && !result.detectedCategories().isEmpty()
                    ? result.sanitizedText()
                    : text;
            return new SanitizedValue(sanitized, result.containsCriticalSecret());
        }
        if (value instanceof Map<?, ?> rawMap) {
            Map<String, Object> map = new LinkedHashMap<>();
            boolean criticalSecret = false;
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                if (!(entry.getKey() instanceof String nestedKey)) {
                    continue;
                }
                SanitizedValue sanitized = inspectValue(entry.getValue(), redactEnabled, detectedTags);
                map.put(nestedKey, sanitized.value());
                criticalSecret |= sanitized.containsCriticalSecret();
            }
            return new SanitizedValue(map, criticalSecret);
        }
        if (value instanceof List<?> rawList) {
            List<Object> list = new ArrayList<>(rawList.size());
            boolean criticalSecret = false;
            for (Object item : rawList) {
                SanitizedValue sanitized = inspectValue(item, redactEnabled, detectedTags);
                list.add(sanitized.value());
                criticalSecret |= sanitized.containsCriticalSecret();
            }
            return new SanitizedValue(list, criticalSecret);
        }
        return new SanitizedValue(value, false);
    }

    private void recordDetectedTags(GovernanceContext ctx, Set<String> detectedTags) {
        ctx.attributes().put("riskTags", String.join(",", detectedTags));
    }
}