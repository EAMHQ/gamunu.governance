// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerifiedCallerIdentityTest {

    private final VerifiedCallerIdentity callerIdentity = new VerifiedCallerIdentity();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void recognizesGovernanceReviewerRoleClaim() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .claim("roles", List.of("GOVERNANCE_REVIEWER"))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        assertTrue(callerIdentity.hasGovernanceReviewAuthority());
    }

    @Test
    void rejectsCallerWithoutGovernanceReviewerRole() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .claim("roles", List.of("EMPLOYEE"))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
                jwt, List.of(new SimpleGrantedAuthority("SCOPE_chat:write"))));

        assertFalse(callerIdentity.hasGovernanceReviewAuthority());
    }

    @Test
    void requiresTenantClaimAndDoesNotUseFallbackHeader() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject("user-1")
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        assertTrue(callerIdentity.currentCaller("BROWSER").isEmpty());
    }

    @Test
    void usesVerifiedTenantClaim() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject("user-1")
                .claim("gamunu_tenant", "tenant-a")
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        assertEquals("tenant-a", callerIdentity.currentCaller("BROWSER").orElseThrow().tenantId());
    }

    @Test
    void enforcesServerSelectedSurfaceForMcpRequests() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject("agent-1")
                .claim("gamunu_tenant", "tenant-a")
                .claim("client_surface", "BROWSER")
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        assertEquals(VerifiedCallerIdentity.ClientSurface.AGENT_MCP,
                callerIdentity.currentCallerOnSurface(VerifiedCallerIdentity.ClientSurface.AGENT_MCP)
                        .orElseThrow().surface());
    }

    @Test
    void recognizesTelemetryIngestorRole() {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .claim("roles", List.of("GOVERNANCE_TELEMETRY_INGESTOR"))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        assertTrue(callerIdentity.hasTelemetryIngestAuthority());
    }
}
