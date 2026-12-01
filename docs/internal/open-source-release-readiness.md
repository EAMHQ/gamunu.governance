# Open-source release readiness (EAM internal)

**Status: not ready to make the repository public.** This record summarizes
the checks run on the local `chore/open-source-readiness` branch and lists
owner actions that cannot be completed from the working tree.

## Verified in this working session

- Gitleaks 8.30.1 scanned all 74 Git commits and the current working tree with
  redacted output. Both scans reported no leaks.
- The Maven build completed with 73 tests passing and no failures. The
  dependency license gate passed and generated `THIRD_PARTY_LICENSES.md` with
  111 dependency entries.
- The CycloneDX Maven SBOM was generated. It describes the Maven dependency
  graph; it is not an inventory of every operating-system package in the
  container base image.
- Dependabot is configured to check Maven dependencies, GitHub Actions, and
  Docker base images weekly. Sponsorship destinations are intentionally not
  configured until the owner approves verified payment details.
- `docker build --tag gamunu-gateway:oss-readiness .` completed. Inspection
  confirmed runtime user `10001:10001` and the presence of `LICENSE`, `NOTICE`,
  and `THIRD_PARTY_LICENSES.md` in `/app/licenses/`.
- All ten GitHub YAML files parsed without duplicate keys. All 20 workflow
  action references use full commit SHAs.
- Local Markdown links were checked and no missing relative targets were
  found.
- No commit, push, pull request, production credential, live-provider test,
  or GitHub Actions run was performed.

## Not verified

- TruffleHog `--only-verified` was not run. That mode can submit candidate
  credentials to external validators; the prior Gitleaks scans are not a
  substitute for that independent check.
- No clean-machine Compose installation, live-provider chat, or Docker Hub
  pull was performed.
- The CodeQL, dependency-review, Scorecard, container-scan, secret-scan, and
  release-signing workflows have not run on GitHub. This repository is private
  today; CodeQL and Scorecard reporting may require public visibility or
  GitHub Advanced Security.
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
   ruleset. Require the CI, DCO, dependency, secret-scan, and CodeQL checks
   that are available for the selected repository visibility; retain or
   create the `bug` and `enhancement` labels used by the issue forms; disable
   automatic merging.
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
