# SPDX-License-Identifier: Apache-2.0
# ==============================================================================
# Stage 1: Build JAR & CycloneDX SBOM
# ==============================================================================
FROM eclipse-temurin:21-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS builder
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
FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS runtime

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