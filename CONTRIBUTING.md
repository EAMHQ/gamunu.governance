# Contributing

Thank you for helping improve gamunu.governance. By contributing, you agree
that your contribution is distributed under the project's Apache-2.0 license
and that you can legally submit it.

## Before you start

- Search existing issues and pull requests before opening a new one.
- For a large change, open an issue first so the maintainers can discuss scope.
- Report security vulnerabilities using the private process in
  [SECURITY.md](SECURITY.md), not a public issue.
- Do not include credentials, customer data, private logs, or generated
  secrets in code, tests, issues, or pull requests.

## Build and test

You need a Java 21 JDK and Docker Compose. From the repository root:

```powershell
docker compose up -d postgres
.\mvnw.cmd clean verify
py -3 scripts/check_spdx_headers.py
docker compose down
```

The test suite uses PostgreSQL. Do not edit an already-applied Flyway migration;
add a new, incremented migration instead. The license inventory is generated
from Maven dependency metadata during the package build. Review changes to
`THIRD_PARTY_LICENSES.md` and the CycloneDX SBOM when dependencies change.

For local application setup and API examples, see the developer guides linked
from the [README](README.md).

## Pull requests

- Keep changes focused and explain the user-visible reason for them.
- Add or update tests for behavior changes.
- Update directly affected documentation.
- Run `clean verify` and the SPDX header check; report any unavailable
  validation in the pull request.
- Include a
  [Developer Certificate of Origin sign-off](docs/legal/dco.md) on every
  commit, for example `git commit -s -m "Describe the change"`.
- Do not merge your own change or enable automatic merging.

The project does not currently promise a review or release timeline.
