# Dependency license overrides

The Maven license plugin reports every license listed in a dependency POM as a
separate license, even when the dependency offers a choice between licenses.
The overrides select the EPL-2.0 option declared by these two dependency
versions:

- `jakarta.annotation:jakarta.annotation-api:3.0.0` declares EPL-2.0 or
  GPL-2.0 with the Classpath Exception.
- `ch.qos.logback:logback-classic:1.6.6` and `logback-core:1.6.6` declare
  EPL-2.0 or LGPL-2.1-only.

The project does not select the GPL or LGPL terms for these artifacts. Keep
these version-specific overrides narrow. Recheck the upstream license
declarations whenever either version changes, and have the release owner
confirm the selected alternatives before distribution.

The Maven allowlist intentionally excludes GPL, LGPL, SSPL, BUSL, and unknown
licenses. Dependencies without license metadata fail the build.
