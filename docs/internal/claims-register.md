# Engineering claims and evidence register

Internal EAM document. Do not include it in customer handover material.

This register separates implementation evidence from product wording. A unit
or integration test verifies only the behavior it exercises; it does not
establish a service-level guarantee or certification. The repository had no
versioned verified-claim markers when this register was prepared.

| Claim area | Automated evidence | Current claim status / boundary |
|---|---|---|
| Chat proxy request compatibility | `ChatCompletionEnvelopeCompatibilityTest.preservesCommonOpenAiCompatibleToolAndMultimodalFields`; `ChatProxyControllerIdentityTest` | Supported JSON request path has focused tests. Do not claim compatibility with every provider or every OpenAI-compatible field. |
| Provider credential isolation and failover | `ChatProxyControllerFailoverTest.retriesStandardRequestAtConfiguredFallbackAfterPrimaryServerError`, `refusesToStartWhenPrimaryProviderKeyIsMissing`, `refusesToStartWhenFallbackProviderHasNoDedicatedKey`, `refusesToStartWhenProvidersReuseTheSameKey` | Separate primary/fallback credentials and fallback retry paths have unit coverage. The provider does not receive the caller's OIDC token in the tested path. No external-provider interoperability claim. |
| Tenant identity and ABAC | `VerifiedCallerIdentityTest`; `HardTenantAndAbacGuardTest` | Claim parsing and guard cases have tests. This is not a proof of every customer IdP mapping or a full tenant-isolation certification. |
| Inbound secret and prompt checks | `InboundPromptSanitizerTest` | Pattern-specific behaviors have tests. The rules are finite and are not comprehensive DLP. |
| Standard and streaming response redaction | `SlidingWindowStreamRedactorTest.redactsStandardJsonMessageContent`, `redactsStandardToolArgumentsAndRefusalText`, `redactsSensitiveTextSplitAcrossStreamChunks`, `preservesUnsupportedProviderResponseShape` | Covered fields and patterns have regression tests. Unknown response formats and unrecognized identifiers may pass through. |
| MCP approvals, schema validation, and endpoint controls | `McpGovernanceControllerSecurityTest.approvedPendingActionExecutesStoredToolCallOnce`, `deniesMcpRequestsWhenLicenseDoesNotIncludeTheEntitlement`; `McpToolSchemaValidatorTest` | Unit/security tests cover selected approval and schema paths. No exactly-once guarantee exists at the remote MCP server; ambiguous results can be `EXECUTION_UNKNOWN`. |
| Inventory and lifecycle | `AiInventoryServiceTest.factsheetLabelsReadinessAsAnIndicatorNotCertification` | Factsheet wording has a test. Comprehensive lifecycle-gate coverage and tenant onboarding are not established by this test. |
| Telemetry and alerting | `ComplianceTelemetryControllerTest` | Authorization and telemetry-input validation are covered. This is not evidence that every bias, fairness, or drift condition is detected correctly. |
| License validation and selected feature gates | `OfflineLicenseManagerTest.acceptsGeneratorFeatureClaimAndUrlSafeSignature`, `continuesToReadLegacyEnabledFeaturesClaim`; `McpGovernanceControllerSecurityTest.deniesMcpRequestsWhenLicenseDoesNotIncludeTheEntitlement` | Signature parsing and selected feature denial are tested. Seat, tenant-count, deployment-mode, and licensed RPM limits are not enforced. |
| Audit hash chain and checkpoints | `AuditChainConcurrencyIntegrationTest.independentWritersAppendContiguousVerifiableChain`; `AuditChainVerifierAuthorizationTest`; `FileAuditCheckpointAnchorTest` | Multi-writer integration, verification, and file-anchor behavior have tests. This is not a two-replica process-kill chaos test or a backup/restore certification. |
| Container signature and SBOM | `.github/workflows/release-container.yml` | Release workflow source includes signing and CycloneDX attestation steps. This is pipeline configuration evidence, not proof for an arbitrary image; verify the exact published digest and identity. |
| Performance and outage guarantees | No benchmark or two-replica kill-under-load result recorded | Do not publish latency-overhead figures or 24-hour database-outage survival as verified. Chat may return 503 when durable audit persistence fails. |

Before adding a verified claim, add a focused automated test (or reproducible
release verification), record its exact test/job name, and ensure the test
measures the stated behavior and boundary. Keep customer wording aligned with
the [limitations page](../external/limitations.md).
