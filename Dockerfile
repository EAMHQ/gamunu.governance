# SPDX-License-Identifier: Apache-2.0
# ==============================================================================
# Stage 1: Build JAR & CycloneDX SBOM
# ==============================================================================
FROM eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS builder
WORKDIR /workspace

# Install Maven for deterministic container builds
RUN apk add --no-cache maven

# Cache dependencies first for fast incremental builds
COPY pom.xml .
COPY LICENSE NOTICE ./
RUN mvn dependency:go-offline -B

# Copy source & Flyway migrations, then build executable JAR + target/bom.json
COPY src ./src
RUN mvn clean package -DskipTests -B

# ==============================================================================
# Stage 2: Hardened Rootless Production Runtime (JRE 21 Only)
# ==============================================================================
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS runtime

# Apply Alpine security updates, then install curl solely for healthchecks.
RUN apk upgrade --no-cache && apk add --no-cache curl

# Create dedicated non-root system user & group (UID 10001)
RUN addgroup -g 10001 -S gamunu && \
    adduser -u 10001 -S gamunu -G gamunu

RUN mkdir -p /var/lib/gamunu/audit-checkpoints && \
    chown -R 10001:10001 /var/lib/gamunu

WORKDIR /app

# Copy compiled artifact and CycloneDX SBOM from builder stage
COPY --from=builder --chown=10001:10001 /workspace/target/*.jar /app/gamunu-governance.jar
COPY --from=builder --chown=10001:10001 /workspace/target/bom.json /app/sbom/bom.json
COPY --from=builder --chown=10001:10001 /workspace/LICENSE /workspace/NOTICE /app/licenses/
COPY --from=builder --chown=10001:10001 /workspace/THIRD_PARTY_LICENSES.md /app/licenses/

# Drop all root privileges permanently
USER 10001:10001

EXPOSE 8080

# Production JVM flags: Generational ZGC + container-aware heap sizing + writable /tmp
ENV JAVA_TOOL_OPTIONS="-XX:+UseZGC -XX:+ZGenerational -XX:MaxRAMPercentage=75.0 -Djava.io.tmpdir=/tmp"

HEALTHCHECK --interval=15s --timeout=3s --start-period=20s --retries=3 \
  CMD curl -fsS http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/gamunu-governance.jar"]