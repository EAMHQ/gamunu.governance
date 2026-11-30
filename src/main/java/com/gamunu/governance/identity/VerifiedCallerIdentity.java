package com.gamunu.governance.identity;

import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class VerifiedCallerIdentity {

    public enum ClientSurface { BROWSER, DESKTOP, MOBILE, AGENT_MCP, UNKNOWN }

    public record CallerClaims(
            String subject,
            String email,
            String tenantId,
            String idpTenantGuid,
            String department,
            ClearanceLevel clearance,
            ClientSurface surface,
            String mspOrgId
    ) {}

    /**
     * Extracts cryptographically verified OIDC/JWT claims from Spring Security's ThreadLocal context
     * in microseconds—zero network or DB calls.
     */
    public Optional<CallerClaims> currentCaller(String fallbackTenantHeader, String surfaceHeader) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            return Optional.empty();
        }

        String subject = jwt.getSubject() != null ? jwt.getSubject() : "unknown-sub";
        String email = firstNonBlank(jwt.getClaimAsString("email"), jwt.getClaimAsString("preferred_username"), "");
        String tenantId = firstNonBlank(jwt.getClaimAsString("gamunu_tenant"), fallbackTenantHeader, "default-tenant");
        String idpTid = firstNonBlank(jwt.getClaimAsString("tid"), "");
        String department = firstNonBlank(jwt.getClaimAsString("department"), "GENERAL").toUpperCase();
        String mspOrgId = jwt.getClaimAsString("msp_org_id");

        ClearanceLevel clearance = parseClearance(jwt.getClaimAsString("clearance"));
        ClientSurface surface = parseSurface(firstNonBlank(jwt.getClaimAsString("client_surface"), surfaceHeader));

        return Optional.of(new CallerClaims(
                subject, email.toLowerCase(), tenantId, idpTid, department, clearance, surface, mspOrgId
        ));
    }

    private ClearanceLevel parseClearance(String raw) {
        if (raw == null || raw.isBlank()) return ClearanceLevel.INTERNAL;
        try {
            return ClearanceLevel.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return ClearanceLevel.INTERNAL;
        }
    }

    private ClientSurface parseSurface(String raw) {
        if (raw == null || raw.isBlank()) return ClientSurface.UNKNOWN;
        try {
            return ClientSurface.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return ClientSurface.UNKNOWN;
        }
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}