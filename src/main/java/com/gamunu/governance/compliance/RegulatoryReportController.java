package com.gamunu.governance.compliance;

import com.gamunu.governance.compliance.RegulatoryComplianceMapperService.AssetRiskAssessment;
import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/compliance")
public class RegulatoryReportController {

    private final RegulatoryComplianceMapperService mapperService;
    private final VerifiedCallerIdentity callerIdentity;

    public RegulatoryReportController(
            RegulatoryComplianceMapperService mapperService,
            VerifiedCallerIdentity callerIdentity
    ) {
        this.mapperService = mapperService;
        this.callerIdentity = callerIdentity;
    }

    @GetMapping("/posture")
    public ResponseEntity<Map<String, Object>> getRegulatoryPosture() {
        Optional<CallerClaims> caller = callerIdentity.currentCaller(null, "BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        return ResponseEntity.ok(mapperService.generateCompliancePosture(caller.get().tenantId()));
    }

    @GetMapping("/risk-register")
    public ResponseEntity<List<AssetRiskAssessment>> getDynamicRiskRegister() {
        Optional<CallerClaims> caller = callerIdentity.currentCaller(null, "BROWSER");
        if (caller.isEmpty()) return ResponseEntity.status(401).build();
        return ResponseEntity.ok(mapperService.evaluateDynamicRiskRegister(caller.get().tenantId()));
    }
}