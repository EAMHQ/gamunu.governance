// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import com.gamunu.governance.identity.VerifiedCallerIdentity.CallerClaims;
import com.gamunu.governance.identity.VerifiedCallerIdentity.ClientSurface;
import com.gamunu.governance.proxy.spi.GovernanceContracts.PolicyDecision;
import com.gamunu.governance.resilience.TenantPolicyCache.CompiledPolicy;
import com.gamunu.governance.resilience.TenantPolicyCache.TenantProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;

@Component
public class HardTenantAndAbacGuard {

    private static final Logger log = LoggerFactory.getLogger(HardTenantAndAbacGuard.class);

    // Known consumer/personal email providers blocked when hard business-tenant enforcement is active
    private static final Set<String> CONSUMER_EMAIL_DOMAINS = Set.of(
            "gmail.com", "googlemail.com", "yahoo.com", "outlook.com",
            "hotmail.com", "live.com", "icloud.com", "me.com", "proton.me", "protonmail.com"
    );

    // Microsoft Entra ID's global consumer tenant GUID (personal MSA accounts)
    private static final String MICROSOFT_CONSUMER_TENANT_GUID = "9188040d-6c67-4c5b-b112-36a304b66dad";

    public Optional<PolicyDecision.Deny> evaluateIdentityAndAbac(
            CallerClaims caller,
            TenantProfile tenant,
            CompiledPolicy policy
    ) {
        Optional<PolicyDecision.Deny> tenantIdentityViolation =
                evaluateTenantIdentityAndDepartment(caller, tenant);
        if (tenantIdentityViolation.isPresent()) {
            return tenantIdentityViolation;
        }

        if (caller.clearance().ordinal() < policy.requiredClearance().ordinal()) {
            return Optional.of(new PolicyDecision.Deny(403, "abac_insufficient_clearance",
                    "Model route requires '" + policy.requiredClearance() + "' clearance; caller holds '" + caller.clearance() + "'."));
        }

        if (caller.surface() == ClientSurface.AGENT_MCP && !policy.allowAutonomousAgents()) {
            return Optional.of(new PolicyDecision.Deny(403, "abac_agent_surface_blocked",
                    "Autonomous MCP agents are disabled on this policy route."));
        }

        return Optional.empty();
    }

    public Optional<PolicyDecision.Deny> evaluateTenantIdentityAndDepartment(
            CallerClaims caller,
            TenantProfile tenant
    ) {
        // 1. MSP Cross-Tenant Isolation Check
        if (tenant.mspParentId() != null && caller.mspOrgId() != null
                && !tenant.mspParentId().equals(caller.mspOrgId())) {
            return Optional.of(new PolicyDecision.Deny(403, "msp_tenant_mismatch",
                    "MSP administrator token is not authorized for client tenant '" + tenant.tenantId() + "'."));
        }

        // 2. Hard Business-Tenant Enforcement (Block Personal / Consumer Accounts)
        if (tenant.blockConsumerAccounts()) {
            if (MICROSOFT_CONSUMER_TENANT_GUID.equalsIgnoreCase(caller.idpTenantGuid())) {
                log.warn("[TENANT-BLOCK] Blocked personal Microsoft consumer tenant for sub={}", caller.subject());
                return Optional.of(new PolicyDecision.Deny(403, "personal_account_blocked",
                        "Personal consumer accounts are blocked by enterprise tenant policy. Sign in with your corporate SSO."));
            }

            int atIdx = caller.email().lastIndexOf('@');
            if (atIdx < 1) {
                return Optional.of(new PolicyDecision.Deny(403, "missing_verified_email",
                        "Corporate SSO token must include a verified business email claim."));
            }

            String emailDomain = caller.email().substring(atIdx + 1);
            if (CONSUMER_EMAIL_DOMAINS.contains(emailDomain) || !emailDomain.equalsIgnoreCase(tenant.allowedEmailDomain())) {
                log.warn("[TENANT-BLOCK] Blocked non-corporate domain '{}' on tenant '{}' (expected '@{}')",
                        emailDomain, tenant.tenantId(), tenant.allowedEmailDomain());
                return Optional.of(new PolicyDecision.Deny(403, "personal_account_blocked",
                        "Access denied for '" + emailDomain + "'. Only '@" + tenant.allowedEmailDomain() + "' corporate identities are permitted."));
            }
        }

        // 3. Claims-Based ABAC: Department check
        if (!tenant.allowedDepartments().contains(caller.department())) {
            return Optional.of(new PolicyDecision.Deny(403, "abac_department_denied",
                    "Department '" + caller.department() + "' is not authorized for AI access under tenant policy."));
        }

        return Optional.empty();
    }
}