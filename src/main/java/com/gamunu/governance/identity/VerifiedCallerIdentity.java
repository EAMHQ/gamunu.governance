// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Component
public class VerifiedCallerIdentity {

    public enum ClientSurface { BROWSER, DESKTOP, MOBILE, AGENT_MCP, UNKNOWN }

    private static final Set<String> GOVERNANCE_REVIEW_ROLES = Set.of(
            "GOVERNANCE_ADMIN",
            "GOVERNANCE_REVIEWER",
            "ROLE_GOVERNANCE_ADMIN",
            "ROLE_GOVERNANCE_REVIEWER",
            "GOVERNANCE:ADMIN",
            "GOVERNANCE:REVIEW"
    );
    private static final Set<String> TELEMETRY_INGEST_ROLES = Set.of(
            "GOVERNANCE_TELEMETRY_INGESTOR",
            "ROLE_GOVERNANCE_TELEMETRY_INGESTOR",
            "GOVERNANCE:TELEMETRY_INGEST"
    );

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
     * Extracts cryptographically verified OIDC/JWT claims from Spring Security's
     * context without network or database calls.
     */
    public Optional<CallerClaims> currentCaller(String surfaceHeader) {
        return currentCaller(surfaceHeader, false);
    }

    public Optional<CallerClaims> currentCallerOnSurface(ClientSurface surface) {
        return currentCaller(surface.name(), true);
    }

    private Optional<CallerClaims> currentCaller(String surfaceHeader, boolean enforceSurface) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            return Optional.empty();
        }

        String subject = jwt.getSubject() != null ? jwt.getSubject() : "unknown-sub";
        String email = firstNonBlank(jwt.getClaimAsString("email"), jwt.getClaimAsString("preferred_username"), "");
        String tenantId = firstNonBlank(jwt.getClaimAsString("gamunu_tenant"));
        if (tenantId.isBlank()) {
            return Optional.empty();
        }
        String idpTid = firstNonBlank(jwt.getClaimAsString("tid"), "");
        String department = firstNonBlank(jwt.getClaimAsString("department"), "GENERAL").toUpperCase();
        String mspOrgId = jwt.getClaimAsString("msp_org_id");

        ClearanceLevel clearance = parseClearance(jwt.getClaimAsString("clearance"));
        ClientSurface callerSurface = enforceSurface
                ? parseSurface(surfaceHeader)
                : parseSurface(firstNonBlank(jwt.getClaimAsString("client_surface"), surfaceHeader));

        return Optional.of(new CallerClaims(
                subject, email.toLowerCase(), tenantId, idpTid, department, clearance, callerSurface, mspOrgId
        ));
    }

    public boolean hasGovernanceReviewAuthority() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            return false;
        }

        if (auth.getAuthorities().stream()
                .map(authority -> authority.getAuthority().toUpperCase(Locale.ROOT))
                .anyMatch(this::isGovernanceReviewRole)) {
            return true;
        }

        Object rolesClaim = jwt.getClaims().get("roles");
        if (rolesClaim instanceof Collection<?> roles) {
            return roles.stream().anyMatch(this::isGovernanceReviewRole);
        }

        return isGovernanceReviewRole(jwt.getClaims().get("role"));
    }

    public boolean hasTelemetryIngestAuthority() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            return false;
        }

        if (auth.getAuthorities().stream()
                .map(authority -> authority.getAuthority().toUpperCase(Locale.ROOT))
                .anyMatch(this::isTelemetryIngestRole)) {
            return true;
        }

        Object rolesClaim = jwt.getClaims().get("roles");
        if (rolesClaim instanceof Collection<?> roles) {
            return roles.stream().anyMatch(this::isTelemetryIngestRole);
        }

        return isTelemetryIngestRole(jwt.getClaims().get("role"));
    }

    private boolean isGovernanceReviewRole(Object role) {
        if (!(role instanceof String value)) {
            return false;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        return GOVERNANCE_REVIEW_ROLES.contains(normalized)
                || normalized.equals("SCOPE_GOVERNANCE:ADMIN")
                || normalized.equals("SCOPE_GOVERNANCE:REVIEW");
    }

    private boolean isTelemetryIngestRole(Object role) {
        if (!(role instanceof String value)) {
            return false;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        return TELEMETRY_INGEST_ROLES.contains(normalized)
                || normalized.equals("SCOPE_GOVERNANCE:TELEMETRY_INGEST");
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