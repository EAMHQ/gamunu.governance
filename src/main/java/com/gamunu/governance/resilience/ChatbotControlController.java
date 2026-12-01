// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.resilience;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.resilience.TenantPolicyCache.ChatbotState;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/control/chatbots")
public class ChatbotControlController {

    private final JdbcTemplate jdbcTemplate;
    private final TenantPolicyCache policyCache;
    private final VerifiedCallerIdentity callerIdentity;

    public ChatbotControlController(
            JdbcTemplate jdbcTemplate,
            TenantPolicyCache policyCache,
            VerifiedCallerIdentity callerIdentity
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.policyCache = policyCache;
        this.callerIdentity = callerIdentity;
    }

    public record ChatbotControlRequest(
            String tenantId,
            String policyName,
            ChatbotState state,
            String rerouteModel
    ) {}

    @PostMapping("/state")
    public ResponseEntity<?> updateChatbotState(@RequestBody ChatbotControlRequest req) {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        if (!callerIdentity.hasGovernanceReviewAuthority()) {
            return ResponseEntity.status(403).body(Map.of("error", "Governance reviewer authority is required"));
        }
        if (req == null || req.tenantId() == null || req.tenantId().isBlank()
                || req.policyName() == null || req.policyName().isBlank()
                || req.state() == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "Tenant, policy name, and chatbot state are required"));
        }
        if (!caller.get().tenantId().equals(req.tenantId())) {
            return ResponseEntity.status(403).body(Map.of("error", "Caller is not authorized for the requested tenant"));
        }
        if (req.state() == ChatbotState.REROUTE
                && (req.rerouteModel() == null || req.rerouteModel().isBlank())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "A reroute model is required when state is REROUTE"));
        }

        int updated = jdbcTemplate.update("""
                UPDATE governance_policies
                SET chatbot_state = ?, reroute_model = ?, policy_version = policy_version + 1, updated_at = NOW()
                WHERE tenant_id = ? AND policy_name = ?
                """,
                req.state().name(), req.rerouteModel(), caller.get().tenantId(), req.policyName()
        );

        if (updated == 0) {
            return ResponseEntity.notFound().build();
        }

        // Immediately sync updated policy into Data-Plane RAM across this node
        policyCache.refreshAllPolicies();

        return ResponseEntity.ok(Map.of(
                "status", "UPDATED",
                "tenantId", caller.get().tenantId(),
                "policyName", req.policyName(),
                "chatbotState", req.state(),
                "rerouteModel", req.rerouteModel() != null ? req.rerouteModel() : ""
        ));
    }
}