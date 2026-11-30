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

echo "==> [3/4] Generating Cosign signing keypair (if not already present)"
if [ ! -f cosign.key ]; then
  COSIGN_PASSWORD="" cosign generate-key-pair
fi

echo "==> [4/4] Signing container image & attesting SBOM (when pushed to registry)"
echo "    Push command   : docker push ${FULL_IMAGE}"
echo "    Sign command   : cosign sign --key cosign.key ${FULL_IMAGE}"
echo "    Attest SBOM    : cosign attest --key cosign.key --predicate dist/gamunu-sbom-${IMAGE_TAG}.json --type cyclonedx ${FULL_IMAGE}"
echo "    Verify command : cosign verify --key cosign.pub ${FULL_IMAGE}"