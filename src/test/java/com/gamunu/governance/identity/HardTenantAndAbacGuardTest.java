// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.resilience.TenantPolicyCache.TenantProfile;
import com.gamunu.governance.resilience.TenantPolicyCache.ClearanceLevel;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HardTenantAndAbacGuardTest {

    private final HardTenantAndAbacGuard guard = new HardTenantAndAbacGuard();

    @Test
    void rejectsConsumerEmailForTenantWhenConsumerAccountsAreBlocked() {
        var denial = guard.evaluateTenantIdentityAndDepartment(
                caller("employee@gmail.com", "ENGINEERING"),
                tenant(true, Set.of("ENGINEERING")));

        assertEquals("personal_account_blocked", denial.orElseThrow().errorCode());
    }

    @Test
    void rejectsCallerOutsideAllowedDepartment() {
        var denial = guard.evaluateTenantIdentityAndDepartment(
                caller("employee@example.com", "SALES"),
                tenant(false, Set.of("ENGINEERING")));

        assertEquals("abac_department_denied", denial.orElseThrow().errorCode());
    }

    @Test
    void acceptsCorporateCallerInAllowedDepartment() {
        var result = guard.evaluateTenantIdentityAndDepartment(
                caller("employee@example.com", "ENGINEERING"),
                tenant(true, Set.of("ENGINEERING")));

        assertTrue(result.isEmpty());
    }

    private CallerClaims caller(String email, String department) {
        return new CallerClaims("subject-a", email, "tenant-a", "idp-a",
                department, ClearanceLevel.CONFIDENTIAL, ClientSurface.AGENT_MCP, null);
    }

    private TenantProfile tenant(boolean blockConsumerAccounts, Set<String> departments) {
        return new TenantProfile("tenant-a", "Tenant A", "example.com", null,
                blockConsumerAccounts, true, departments, null);
    }
}
