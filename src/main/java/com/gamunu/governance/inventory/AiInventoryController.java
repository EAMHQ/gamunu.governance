// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.inventory;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.licensing.OfflineLicenseManager;
import com.gamunu.governance.inventory.AiInventoryService.LifecycleStage;
import com.gamunu.governance.inventory.AiInventoryService.RegisteredAsset;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/inventory")
public class AiInventoryController {

    private final AiInventoryService inventoryService;
    private final VerifiedCallerIdentity callerIdentity;
    private final JdbcTemplate jdbcTemplate;
    private final OfflineLicenseManager licenseManager;

    public AiInventoryController(
            AiInventoryService inventoryService,
            VerifiedCallerIdentity callerIdentity,
            JdbcTemplate jdbcTemplate,
            OfflineLicenseManager licenseManager
    ) {
        this.inventoryService = inventoryService;
        this.callerIdentity = callerIdentity;
        this.jdbcTemplate = jdbcTemplate;
        this.licenseManager = licenseManager;
    }

    @GetMapping("/assets")
    public ResponseEntity<List<RegisteredAsset>> getTenantInventory() {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        if (!inventoryFeatureEnabled()) return ResponseEntity.status(403).build();
        return ResponseEntity.ok(inventoryService.listTenantAssets(caller.get().tenantId()));
    }

    @GetMapping("/factsheets/{modelIdentifier}")
    public ResponseEntity<?> getModelFactsheet(@PathVariable String modelIdentifier) {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        if (!inventoryFeatureEnabled()) return ResponseEntity.status(403).build();

        return inventoryService.generateAutomatedFactsheet(caller.get().tenantId(), modelIdentifier)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    public record LifecycleUpdateRequest(
            LifecycleStage stage,
            String riskTier,
            String businessOwnerEmail,
            String intendedPurpose
    ) {}

    @PostMapping("/assets/{modelIdentifier}/lifecycle")
    public ResponseEntity<?> promoteOrUpdateAsset(
            @PathVariable String modelIdentifier,
            @RequestBody LifecycleUpdateRequest req
    ) {
        Optional<CallerClaims> caller = callerIdentity.currentCaller("BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        if (!inventoryFeatureEnabled()) return ResponseEntity.status(403).build();
        if (!callerIdentity.hasGovernanceReviewAuthority()) {
            return ResponseEntity.status(403).body(Map.of("error", "Governance reviewer authority is required"));
        }
        if (req == null || req.stage() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "A lifecycle stage is required"));
        }
        if (req.riskTier() != null
                && !Set.of("LOW", "MEDIUM", "HIGH", "UNACCEPTABLE")
                .contains(req.riskTier().trim().toUpperCase(Locale.ROOT))) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid risk tier"));
        }
        String normalizedRiskTier = req.riskTier() == null
                ? null
                : req.riskTier().trim().toUpperCase(Locale.ROOT);

        int updated = jdbcTemplate.update("""
                UPDATE ai_assets
                SET lifecycle_stage = ?,
                    risk_tier = COALESCE(?, risk_tier),
                    business_owner_email = COALESCE(?, business_owner_email),
                    intended_purpose = COALESCE(?, intended_purpose),
                    approved_by_subject = ?,
                    updated_at = NOW()
                WHERE tenant_id = ? AND LOWER(model_identifier) = LOWER(?)
                """,
                req.stage().name(), normalizedRiskTier, req.businessOwnerEmail(),
                req.intendedPurpose(), caller.get().subject(),
                caller.get().tenantId(), modelIdentifier
        );

        if (updated == 0) {
            return ResponseEntity.notFound().build();
        }

        inventoryService.refreshAssetInventory();
        return ResponseEntity.ok(Map.of(
                "status", "LIFECYCLE_UPDATED",
                "modelIdentifier", modelIdentifier,
                "newStage", req.stage(),
                "approvedBy", caller.get().email()
        ));
    }

    private boolean inventoryFeatureEnabled() {
        return licenseManager.isFeatureEnabled("SHADOW_AI_INVENTORY");
    }
}