#!/usr/bin/env bash
set -euo pipefail

IMAGE_NAME="${1:-gamunu/governance-gateway}"
IMAGE_TAG="${2:-1.0.0}"
FULL_IMAGE="${IMAGE_NAME}:${IMAGE_TAG}"

echo "==> [1/4] Building hardened rootless Docker image: ${FULL_IMAGE}"
docker build -t "${FULL_IMAGE}" .

echo "==> [2/4] Extracting CycloneDX SBOM from image (/app/sbom/bom.json)"
mkdir -p dist
CONTAINER_ID=$(docker create "${FULL_IMAGE}")
docker cp "${CONTAINER_ID}:/app/sbom/bom.json" dist/gamunu-sbom-${IMAGE_TAG}.json
docker rm "${CONTAINER_ID}" >/dev/null
echo "    Saved SBOM to dist/gamunu-sbom-${IMAGE_TAG}.json"

echo "==> Local image built; local builds are unsigned."
echo "    Signed releases are published by .github/workflows/release-container.yml"
echo "    Push a version tag such as v${IMAGE_TAG} after configuring the"
echo "    DOCKERHUB_USERNAME and DOCKERHUB_TOKEN repository secrets."