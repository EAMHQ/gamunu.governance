package com.gamunu.governance.resilience;

import com.gamunu.governance.resilience.TenantPolicyCache.ChatbotState;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/control/chatbots")
public class ChatbotControlController {

    private final JdbcTemplate jdbcTemplate;
    private final TenantPolicyCache policyCache;

    public ChatbotControlController(JdbcTemplate jdbcTemplate, TenantPolicyCache policyCache) {
        this.jdbcTemplate = jdbcTemplate;
        this.policyCache = policyCache;
    }

    public record ChatbotControlRequest(
            String tenantId,
            String policyName,
            ChatbotState state,
            String rerouteModel
    ) {}

    @PostMapping("/state")
    public ResponseEntity<?> updateChatbotState(@RequestBody ChatbotControlRequest req) {
        int updated = jdbcTemplate.update("""
                UPDATE governance_policies
                SET chatbot_state = ?, reroute_model = ?, policy_version = policy_version + 1, updated_at = NOW()
                WHERE tenant_id = ? AND policy_name = ?
                """,
                req.state().name(), req.rerouteModel(), req.tenantId(), req.policyName()
        );

        if (updated == 0) {
            return ResponseEntity.notFound().build();
        }

        // Immediately sync updated policy into Data-Plane RAM across this node
        policyCache.refreshAllPolicies();

        return ResponseEntity.ok(Map.of(
                "status", "UPDATED",
                "tenantId", req.tenantId(),
                "policyName", req.policyName(),
                "chatbotState", req.state(),
                "rerouteModel", req.rerouteModel() != null ? req.rerouteModel() : ""
        ));
    }
}