#!/usr/bin/env bash
# EMR bootstrap action for the ScholarChain bounded pipeline cluster. Owner: infra-engineer.
# Runs once on every node before Hadoop and Spark start. Idempotent, non-interactive, and it
# installs nothing from the internet: it only records node provenance so pipeline provenance
# (CLAUDE.md, "Provenance") can name the node image and release a step ran on.
#
# Arguments (from the bootstrap action in emr.tf): <environment> <git-sha-or-unset>
set -euo pipefail

ENV_NAME="${1:-unset}"
GIT_SHA="${2:-unset}"
OUT_DIR="/var/lib/scholarchain"
OUT_FILE="${OUT_DIR}/node-provenance.env"

echo "==> STEP emr-bootstrap env=${ENV_NAME}"

sudo mkdir -p "${OUT_DIR}"

release="unknown"
if [ -r /emr/instance-controller/lib/info/extraInstanceData.json ]; then
  release="$(grep -o '"releaseLabel"[^,}]*' /emr/instance-controller/lib/info/extraInstanceData.json | head -1 | cut -d'"' -f4 || true)"
fi

is_primary="false"
if [ -r /mnt/var/lib/info/instance.json ] && grep -q '"isMaster": *true' /mnt/var/lib/info/instance.json; then
  is_primary="true"
fi

tmp="$(mktemp)"
{
  printf 'SCHOLARCHAIN_ENV=%s\n' "${ENV_NAME}"
  printf 'SCHOLARCHAIN_BOOTSTRAP_GIT_SHA=%s\n' "${GIT_SHA}"
  printf 'EMR_RELEASE=%s\n' "${release:-unknown}"
  printf 'EMR_IS_PRIMARY=%s\n' "${is_primary}"
  printf 'JAVA_VERSION=%s\n' "$(java -version 2>&1 | head -1 | tr -d '"' || echo unknown)"
  printf 'KERNEL=%s\n' "$(uname -r)"
} >"${tmp}"
sudo install -m 0644 "${tmp}" "${OUT_FILE}"
rm -f "${tmp}"

echo "==> STEP emr-bootstrap done file=${OUT_FILE}"
