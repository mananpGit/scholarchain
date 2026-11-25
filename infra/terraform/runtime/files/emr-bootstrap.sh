#!/usr/bin/env bash
# EMR bootstrap action for the ScholarChain bounded pipeline cluster. Owner: infra-engineer.
# Runs once on every node before the applications start. Non-interactive and idempotent. It
# installs nothing from the internet. It does two things:
#   1. records node provenance, so pipeline provenance (CLAUDE.md, "Provenance") can name the
#      node image and release a step ran on;
#   2. schedules a HARD power-off of this node <max-lifetime-minutes> after bootstrap, as a
#      systemd timer. EMR idle auto-termination does not fire while a step hangs; this timer
#      does, without any AWS API call or credential. The primary bootstraps first, so its
#      timer fires first, and the cluster loses its only primary. Core and task nodes power
#      themselves off too, so compute stops even if EMR kept the cluster record. FAIL-CLOSED: if
#      the timer cannot be scheduled or confirmed, the script exits non-zero, and EMR fails the
#      cluster at bootstrap instead of running it without a lifetime bound.
#
# Arguments (from the bootstrap action in emr.tf): <environment> <git-sha-or-unset> <max-lifetime-minutes>
# EMR invokes this with positional arguments, so it takes no --env flag; it never calls AWS.
set -euo pipefail

# No defaults: emr.tf always passes all three (var.environment, "unset" or the image SHA, and the
# lifetime), so a missing or empty argument means a broken bootstrap action and is refused below.
ENV_NAME="${1:-}"
GIT_SHA="${2:-}"
MAX_LIFETIME_MINUTES="${3:-}"
OUT_DIR="/var/lib/scholarchain"
OUT_FILE="${OUT_DIR}/node-provenance.env"
TIMER_UNIT="scholarchain-max-lifetime"
MIN_LIFETIME=30
MAX_LIFETIME=360

# ---- argument hygiene (fail-closed) ----
# The values are written into a KEY=value env file below. Terraform already restricts them
# (environment: dev|staging|course; image_tag: "" or a 40-character lowercase SHA, mapped to
# "unset"); this check keeps a newline or shell metacharacter out of the file even if those
# validations change.
case "${ENV_NAME}" in
  dev | staging | course) ;;
  *)
    echo "ERROR: environment argument is missing or not dev, staging or course" >&2
    exit 1
    ;;
esac
case "${GIT_SHA}" in
  unset) ;;
  *[!0-9a-f]*)
    echo "ERROR: git-sha argument must be 'unset' or lowercase hex" >&2
    exit 1
    ;;
  *)
    # Also refuses a missing or empty argument (length 0).
    if [ "${#GIT_SHA}" -ne 40 ]; then
      echo "ERROR: git-sha argument must be 'unset' or 40 lowercase hex characters" >&2
      exit 1
    fi
    ;;
esac

echo "==> STEP emr-bootstrap env=${ENV_NAME}"

# ---- hard lifetime (fail-closed) ----
case "${MAX_LIFETIME_MINUTES}" in
  '' | *[!0-9]*)
    echo "ERROR: max-lifetime-minutes must be a whole number, got '${MAX_LIFETIME_MINUTES}'" >&2
    exit 1
    ;;
esac
if [ "${MAX_LIFETIME_MINUTES}" -lt "${MIN_LIFETIME}" ] || [ "${MAX_LIFETIME_MINUTES}" -gt "${MAX_LIFETIME}" ]; then
  echo "ERROR: max-lifetime-minutes ${MAX_LIFETIME_MINUTES} is outside [${MIN_LIFETIME}, ${MAX_LIFETIME}]" >&2
  exit 1
fi

SYSTEMCTL="$(command -v systemctl || true)"
SYSTEMD_RUN="$(command -v systemd-run || true)"
if [ -z "${SYSTEMCTL}" ] || [ -z "${SYSTEMD_RUN}" ]; then
  echo "ERROR: systemctl or systemd-run not found; cannot bound the cluster lifetime" >&2
  exit 1
fi

if sudo "${SYSTEMCTL}" is-active --quiet "${TIMER_UNIT}.timer"; then
  echo "==> hard lifetime timer already scheduled (${TIMER_UNIT}.timer)"
else
  sudo "${SYSTEMD_RUN}" \
    --unit="${TIMER_UNIT}" \
    --description="ScholarChain EMR hard lifetime: power off ${MAX_LIFETIME_MINUTES} min after bootstrap" \
    --on-active="${MAX_LIFETIME_MINUTES}m" \
    --timer-property=AccuracySec=30s \
    "${SYSTEMCTL}" poweroff
fi

if ! sudo "${SYSTEMCTL}" is-active --quiet "${TIMER_UNIT}.timer"; then
  echo "ERROR: ${TIMER_UNIT}.timer is not active; refusing to start a node without a lifetime bound" >&2
  exit 1
fi
HARD_STOP_UTC="$(date -u -d "+${MAX_LIFETIME_MINUTES} minutes" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || echo unknown)"
echo "==> hard lifetime scheduled: power-off at about ${HARD_STOP_UTC} (${MAX_LIFETIME_MINUTES} min)"

# ---- node provenance ----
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
  printf 'MAX_LIFETIME_MINUTES=%s\n' "${MAX_LIFETIME_MINUTES}"
  printf 'HARD_STOP_UTC=%s\n' "${HARD_STOP_UTC}"
} >"${tmp}"
sudo install -m 0644 "${tmp}" "${OUT_FILE}"
rm -f "${tmp}"

echo "==> STEP emr-bootstrap done file=${OUT_FILE}"
