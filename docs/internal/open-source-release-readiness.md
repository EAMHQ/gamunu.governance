# Open-source release readiness (EAM internal)

**Status: not ready to make the repository public.** This record summarizes
the local checks and the first GitHub Actions push run, and lists remaining
owner actions.

## Verified in this working session

- Gitleaks 8.30.1 scanned all 74 Git commits and the current working tree with
  redacted output. Both scans reported no leaks.
- The Maven build completed with 73 tests passing and no failures. The
  dependency license gate passed and generated `THIRD_PARTY_LICENSES.md` with
  111 dependency entries.
- After the first GitHub Actions run, the Maven wrapper executable bit was
  corrected, embedded Tomcat was upgraded to 11.0.29, and the runtime Alpine
  packages were upgraded during the image build. The local verification run
  passed all 73 tests and regenerated the third-party license inventory.
- Scorecard's private-repository permissions were expanded. Since GitHub
  Advanced Security is not enabled for this private repository, CodeQL is
  configured to retain its SARIF output as a 14-day workflow artifact rather
  than attempt a code-scanning upload.
- The CycloneDX Maven SBOM was generated. It describes the Maven dependency
  graph; it is not an inventory of every operating-system package in the
  container base image.
- Dependabot is configured to check Maven dependencies, GitHub Actions, and
  Docker base images weekly. Sponsorship destinations are intentionally not
  configured until the owner approves verified payment details.
- `docker build --tag gamunu-gateway:oss-readiness .` completed. Inspection
  confirmed runtime user `10001:10001` and the presence of `LICENSE`, `NOTICE`,
  and `THIRD_PARTY_LICENSES.md` in `/app/licenses/`.
- All ten GitHub YAML files parsed without duplicate keys. All 21 workflow
  action references use full commit SHAs.
- Local Markdown links were checked and no missing relative targets were
  found.
- A push triggered GitHub Actions run `46585284196`; its initial failures
  identified the wrapper mode and container vulnerabilities. The Scorecard
  run `46585284186` was denied commit-history access, and CodeQL analysis
  completed but its upload was rejected because Advanced Security is not
  enabled. The first remediation CI run passed the Maven tests and mocked
  provider test but found CVE-2026-133325 in Tomcat 11.0.29. Grype lists
  11.0.30 as fixed, but that stable artifact was not available from Maven
  Central when checked on 2026-12-01; do not claim the container scan is
  clean until a released fixed version is available and verified.
- No production credential, live-provider test, or pull request was used.

## Not verified

- TruffleHog `--only-verified` was not run. That mode can submit candidate
  credentials to external validators; the prior Gitleaks scans are not a
  substitute for that independent check.
- No clean-machine Compose installation, live-provider chat, or Docker Hub
  pull was performed.
- The remediated Scorecard, CodeQL artifact, and container-scan workflows
  have not yet been verified by a subsequent GitHub Actions run. CodeQL
  results are not uploaded to GitHub code scanning while Advanced Security
  is unavailable.
- No two-replica chaos test, audit verification after pod termination, or k6
  p50/p99 benchmark was performed.
- `actionlint` was not run; YAML syntax and duplicate keys were checked with
  PyYAML, but GitHub's complete workflow schema was not executed.
- The built image was inspected but not started as a full PostgreSQL plus
  mock-provider deployment.

## Owner actions before public release

1. Review every file under `docs/internal/`. Some developer guides may be
   sanitized for publication; product-owner, customer-delivery, claims, and
   internal operations material must not be included in a customer handover.
   The repository is private now, but those files and their history become
   visible if it is made public.
2. Replace `TODO(owner)` contact/legal placeholders in `CODE_OF_CONDUCT.md`,
   `SECURITY.md`, `TRADEMARK.md`, and `NOTICE`. Confirm the copyright holder,
   company legal entity, trademark authority, and licensing-model decision.
3. Confirm the repository owner, Docker Hub image namespace, verified release
   identity, and release destinations. Add and test the required Docker Hub
   repository secrets only after those are approved.
4. Enable private vulnerability reporting and configure the `main` branch
   ruleset. Require CI, DCO, dependency, secret-scan, and container-scan
   checks; require CodeQL upload only if GitHub Advanced Security is enabled.
   Retain or create the `bug` and `enhancement` labels used by the issue forms;
   disable automatic merging.
5. Review the selected EPL-2.0 dependency alternatives in
   `src/license/override-THIRD-PARTY.properties` and ratify the open-source
   model and sponsorship status.
6. Follow the Docker Compose guide on a clean machine through health and a
   mocked chat request. Run the two-replica audit/chaos test and measured k6
   benchmarks before making availability or latency claims.
7. Decide whether to run TruffleHog verification after reviewing its external
   validator behavior and data handling. Do not describe the Gitleaks result
   as proof that no secret has ever existed.

Do not publish performance, multi-replica, commercial-license, support-SLA,
or compliance-certification claims until their evidence and owner approval
are recorded.
