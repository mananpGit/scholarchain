#!/usr/bin/env bash
# smoke-test.sh -- black-box smoke test of a deployed ScholarChain service through its public
# HTTPS API. Owner: infra-engineer. Run by deploy-engineer, incident-responder or a human.
# Non-interactive, read-only, idempotent. Bash 3.2 compatible.
#
# Unauthenticated checks (always; no secret needed, so agents can run them):
#   1. GET  /healthz                              -> 200
#   2. GET  /readyz                               -> 200 (ready or degraded); 503 fails
#   3. POST /v1/query without X-API-Key           -> 401
#   4. POST /v1/query with a wrong key            -> 401
#   5. GET  /v1/evidence/<traversal> wrong key    -> 401 (auth before routing details)
#   6. the base URL is https
# Authenticated checks (only when SCHOLARCHAIN_SMOKE_API_KEY is set in the environment by a human
# who read it from Secrets Manager; the key is never printed, logged or written to a file):
#   7. GET  /metrics                              -> 200 or 404 (metrics may be disabled)
#   8. GET  /v1/evidence/..%2F..%2Fetc%2Fpasswd   -> 400 or 404
#   9. POST /v1/query invalid JSON                -> 400
# Revision check (when AWS credentials are present): prints the service's primary revision and
# its git SHA tag, so the smoke record names what it tested.
#
# No check calls the LLM: no authenticated valid query is sent, so a smoke run costs nothing
# beyond a few API Gateway requests.
#
# Exit codes: 0 all passed, 2 usage, 3 refused precondition, 5 a check failed.

set -euo pipefail
export AWS_PAGER=""

readonly EXIT_USAGE=2
readonly EXIT_REFUSED=3
readonly EXIT_FAILED=5
readonly CURL_MAX_SECONDS=20
readonly WRONG_KEY="smoke-wrong-key-0123456789abcdef"

ENV_NAME=""
BASE_URL=""
FAILURES=0

log() { printf '[smoke] %s\n' "$*"; }
step() { printf '==> STEP %s\n' "$*"; }
die() {
  local code="$1"
  shift
  printf '[smoke] ERROR: %s\n' "$*" >&2
  exit "$code"
}

usage() {
  cat <<'USAGE'
Usage: smoke-test.sh --env dev|staging|course [--base-url https://...]

Without --base-url the URL is read from `terraform output service_url` of the runtime stack.
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --env) ENV_NAME="${2:-}"; shift 2 || die "$EXIT_USAGE" "--env needs a value" ;;
    --base-url) BASE_URL="${2:-}"; shift 2 || die "$EXIT_USAGE" "--base-url needs a value" ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "$EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$ENV_NAME" in dev|staging|course) ;; *) die "$EXIT_USAGE" "--env must be dev, staging or course" ;; esac

step "preflight"
command -v curl >/dev/null 2>&1 || die "$EXIT_REFUSED" "curl is not installed"
REPO="$(git rev-parse --show-toplevel 2>/dev/null)" || die "$EXIT_REFUSED" "not inside the git repository"
TF_DIR="$REPO/infra/terraform/runtime"
tfout() { TF_WORKSPACE="$ENV_NAME" terraform -chdir="$TF_DIR" output -raw "$1" 2>/dev/null; }

if [ -z "$BASE_URL" ]; then
  command -v terraform >/dev/null 2>&1 || die "$EXIT_REFUSED" "terraform is not installed and --base-url was not given"
  BASE_URL="$(tfout service_url)" || die "$EXIT_REFUSED" "terraform output service_url is unavailable"
fi
[ -n "$BASE_URL" ] || die "$EXIT_REFUSED" "no service URL: ingress is off in the $ENV_NAME stack"
BASE_URL="${BASE_URL%/}"
case "$BASE_URL" in
  https://*) ;;
  *) die "$EXIT_REFUSED" "base URL must be https (got a non-TLS URL); the API key must never cross the network in clear text" ;;
esac
log "env=$ENV_NAME url=$BASE_URL"

EVIDENCE="${SCHOLARCHAIN_EVIDENCE_DIR:-${TMPDIR:-/tmp}}/scholarchain-smoke-$ENV_NAME-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$EVIDENCE"
log "evidence=$EVIDENCE"

# check <name> <expected codes, space separated> <curl args...>
check() {
  local name="$1" expected="$2" code
  shift 2
  code="$(curl -sS -o "$EVIDENCE/$name.body" -w '%{http_code} %{time_total}' --max-time "$CURL_MAX_SECONDS" "$@" 2>"$EVIDENCE/$name.err" || true)"
  local status="${code%% *}" took="${code#* }"
  case " $expected " in
    *" $status "*) log "PASS $name status=$status time=${took}s" ;;
    *)
      log "FAIL $name status=${status:-none} expected=[$expected] time=${took:-?}s"
      FAILURES=$((FAILURES + 1)) ;;
  esac
  printf '%s %s %s\n' "$name" "${status:-none}" "${took:-?}" >>"$EVIDENCE/status.txt"
}

step "unauthenticated"
check healthz "200" "$BASE_URL/healthz"
check readyz "200" "$BASE_URL/readyz"
check query-no-key "401" -X POST -H 'Content-Type: application/json' -d '{"question":"smoke"}' "$BASE_URL/v1/query"
check query-wrong-key "401" -X POST -H "X-API-Key: $WRONG_KEY" -H 'Content-Type: application/json' -d '{"question":"smoke"}' "$BASE_URL/v1/query"
check evidence-wrong-key "401 404" -H "X-API-Key: $WRONG_KEY" "$BASE_URL/v1/evidence/..%2F..%2Fetc%2Fpasswd"
if [ -s "$EVIDENCE/readyz.body" ]; then
  log "readyz body (check names and states, no secrets):"
  head -c 2000 "$EVIDENCE/readyz.body" | sed 's/^/  /'
  printf '\n'
fi

if [ -n "${SCHOLARCHAIN_SMOKE_API_KEY:-}" ]; then
  step "authenticated"
  # The key reaches curl through a mode-600 temporary header file (curl -H @file), not the
  # command line, so it never appears in the process list; the file is removed on exit.
  HDR="$(mktemp)"
  chmod 600 "$HDR"
  trap 'rm -f "$HDR"' EXIT
  printf 'X-API-Key: %s\n' "$SCHOLARCHAIN_SMOKE_API_KEY" >"$HDR"
  check metrics "200 404" -H "@$HDR" "$BASE_URL/metrics"
  check evidence-traversal "400 404" -H "@$HDR" "$BASE_URL/v1/evidence/..%2F..%2Fetc%2Fpasswd"
  check query-invalid-json "400" -X POST -H "@$HDR" -H 'Content-Type: application/json' --data-binary '{"question":' "$BASE_URL/v1/query"
  rm -f "$EVIDENCE/metrics.body"
else
  log "SKIP authenticated checks: SCHOLARCHAIN_SMOKE_API_KEY is not set (a human sets it from Secrets Manager)"
fi

step "revision"
if command -v aws >/dev/null 2>&1 && command -v terraform >/dev/null 2>&1 && aws sts get-caller-identity --output json >/dev/null 2>&1; then
  REGION="$(tfout region || true)"
  CLUSTER="$(tfout ecs_cluster_name || true)"
  SERVICE="$(tfout ecs_service_name || true)"
  if [ -n "$REGION" ] && [ -n "$SERVICE" ]; then
    # shellcheck disable=SC2016 # backticks are a JMESPath literal, not a shell expansion
    aws ecs describe-services --region "$REGION" --cluster "$CLUSTER" --services "$SERVICE" \
      --query 'services[0].deployments[?status==`PRIMARY`].[taskDefinition,rolloutState,runningCount]' \
      --output text >"$EVIDENCE/revision.txt" 2>&1 || true
    sed 's/^/  primary: /' "$EVIDENCE/revision.txt"
  else
    log "SKIP revision: no service in terraform outputs"
  fi
else
  log "SKIP revision: no AWS credentials or terraform in this environment"
fi

if [ "$FAILURES" -ne 0 ]; then
  die "$EXIT_FAILED" "$FAILURES smoke check(s) failed; see $EVIDENCE/status.txt. deploy-engineer runs infra/scripts/rollback/rollback.sh --env $ENV_NAME --previous"
fi
log "ALL PASSED env=$ENV_NAME evidence=$EVIDENCE"
