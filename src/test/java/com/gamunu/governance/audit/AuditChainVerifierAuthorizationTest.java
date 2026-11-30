package com.gamunu.governance.audit;

import com.gamunu.governance.identity.VerifiedCallerIdentity;
import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AuditChainVerifierAuthorizationTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final VerifiedCallerIdentity callerIdentity = mock(VerifiedCallerIdentity.class);
    private final AuditChainVerifier verifier = new AuditChainVerifier(jdbcTemplate, callerIdentity);

    @Test
    void deniesNonReviewerBeforeQueryingAuditRows() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(false);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> verifier.verifyTenantChain("tenant-a"));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void preventsReviewerFromQueryingAnotherTenant() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> verifier.verifyTenantChain("tenant-b"));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void reviewerCanVerifyOwnTenant() {
        when(callerIdentity.currentCaller("BROWSER")).thenReturn(Optional.of(caller("tenant-a")));
        when(callerIdentity.hasGovernanceReviewAuthority()).thenReturn(true);

        AuditChainVerifier.VerificationReport report = verifier.verifyTenantChain("tenant-a");

        assertEquals("tenant-a", report.tenantId());
        assertEquals(0, report.recordsVerified());
        verify(jdbcTemplate).queryForList(anyString(), eq("tenant-a"));
    }

    private CallerClaims caller(String tenantId) {
        return new CallerClaims(
                "subject-a", "user@example.com", tenantId, "idp-a", "ENGINEERING",
                ClearanceLevel.CONFIDENTIAL, ClientSurface.BROWSER, null);
    }
}
