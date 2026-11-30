package com.gamunu.governance.redaction;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.gamunu.governance.redaction.PiiRedactionEngine.InspectionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class InboundPromptSanitizer {

    private static final Logger log = LoggerFactory.getLogger(InboundPromptSanitizer.class);
    private final PiiRedactionEngine engine;

    public InboundPromptSanitizer(PiiRedactionEngine engine) {
        this.engine = engine;
    }

    /**
     * Mutates the outbound payload's message contents in-place with redacted strings
     * when policy.redactPii() is enabled, and records detected risk tags for the audit log.
     */
    @SuppressWarnings("unchecked")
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

        for (Object item : rawMessages) {
            if (item instanceof Map<?, ?> msgMapRaw) {
                Map<String, Object> msgMap = (Map<String, Object>) msgMapRaw;
                Object contentObj = msgMap.get("content");
                if (contentObj instanceof String contentStr) {
                    InspectionResult res = engine.inspectAndRedact(contentStr);
                    allDetectedTags.addAll(res.detectedCategories());

                    // Hard-block raw cloud/API credentials from ever leaving the corporate boundary
                    if (res.containsCriticalSecret()) {
                        recordDetectedTags(ctx, allDetectedTags);
                        log.warn("[DLP-BLOCK] Blocked outbound cloud/API secret in traceId={} tags={}",
                                ctx.traceId(), res.detectedCategories());
                        return Optional.of(new PolicyDecision.Deny(422, "critical_secret_detected",
                                "Request blocked: raw API keys or cloud credentials cannot be sent to external AI models."));
                    }

                    if (redactEnabled && !res.detectedCategories().isEmpty()) {
                        msgMap.put("content", res.sanitizedText());
                    }
                }
            }
        }

        if (!allDetectedTags.isEmpty()) {
            recordDetectedTags(ctx, allDetectedTags);
            log.info("[DLP-REDACTED] traceId={} scrubbed entities={}", ctx.traceId(), allDetectedTags);
        }

        return Optional.empty();
    }

    private void recordDetectedTags(GovernanceContext ctx, Set<String> detectedTags) {
        ctx.attributes().put("riskTags", String.join(",", detectedTags));
    }
}