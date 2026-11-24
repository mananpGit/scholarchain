#!/usr/bin/env bash
# scripts/smoke-test.sh -- smoke test of a deployed environment: the reviewed
# infra/scripts/smoke/smoke-test.sh first (unchanged), then the checks it does not make.
# Owner: infra-engineer. Run by a HUMAN. Non-interactive. Bash 3.2 compatible.
#
# 1. Delegated (always): infra/scripts/smoke/smoke-test.sh --env E. healthz, readyz, 401 without
#    or with a wrong key, https only, and with SCHOLARCHAIN_SMOKE_API_KEY: metrics, evidence path
#    traversal 400/404, invalid JSON 400, plus the running revision. No LLM call.
# 2. Expected error path (needs the key; no LLM call):
#      GET /v1/jobs/job_<32 zeros>          -> 404, error.code = JOB_NOT_FOUND
# 3. Only with --with-llm-query (needs the key; COSTS MONEY, see below):
#      POST /v1/query {"question": Q, "mode": "async"} with Idempotency-Key K -> 202 (or 200)
#      the same request again (idempotency)  -> same jobId, header Idempotent-Replayed: true
#                                               (a replay never starts a second workflow)
#      GET /v1/jobs/{jobId}/result, polled every 5 s up to --max-wait seconds -> 200
#      the first evidence ID cited by a returned claim (result.claims[].evidenceIds[]):
#      GET /v1/evidence/{evidenceId}          -> 200 with the same evidenceId
#    The token usage the service reports (result.usage) is printed and recorded.
#
# Cost of --with-llm-query (ESTIMATE, not measured): exactly one query workflow, so one
#   generation call plus its embedding calls; the replay and the reads call no model. With a
#   Sonnet-class model at published per-token prices and a prompt of a few thousand tokens this
#   is in the order of a few US cents; budget at most USD 0.10 per run. Check the price of the
#   configured generation_model_id. API Gateway, ECS and DynamoDB costs are negligible.
#
# The API key: only from the environment variable SCHOLARCHAIN_SMOKE_API_KEY (the same mechanism as
#   the delegated script; a human reads it from Secrets Manager into the variable). It reaches
#   curl through a mode-600 temporary header file (curl -H @file), never the command line; it is
#   never printed, logged or written to the evidence; curl runs without -v and response headers
#   are stored, request headers are not.
# --base-url is REFUSED: the URL is always the one Terraform resolves for --env (terraform output
#   service_url), as in the delegated script's agent rules. course is refused (dev or staging).
#
# Prerequisites: git, jq, curl, terraform (reads `terraform output service_url`, human-run), aws
#   CLI and credentials (only for the delegated revision check).
# Environment variables read: SCHOLARCHAIN_SMOKE_API_KEY (optional; required for 2 and 3),
#   AWS_PROFILE / AWS_REGION (by aws and terraform only).
# Evidence: <data root>/smoke/<git sha>/<env>/ (delegated evidence, status.tsv, response bodies
#   of the added checks, smoke.json). Bodies may contain answer text; no key is in them.
#
# Usage: scripts/smoke-test.sh --env dev|staging [--with-llm-query] [--question TEXT]
#          [--max-wait SECONDS] [--data-root DIR]
#   --question   override the bounded default question (at most 300 characters)
#   --max-wait   result polling bound, 10..600 seconds (default 120)
#
# Rollback: a failed smoke test changes nothing; deploy-engineer or a human runs
#   infra/scripts/rollback/rollback.sh --env E --previous.
#
# Exit codes: 0 all passed, 2 usage, 3 refused precondition, 5 a check failed (delegated or
#   added). Delegated codes 2, 3, 5 are passed through. 124 the delegated script hit the
#   wall-clock limit (137 if KILL was needed after the 30 s grace); a terraform output call that
#   times out is reported as 3; each added HTTP check is bounded by curl --max-time.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init smoke "${BASH_SOURCE[0]}"

readonly DELEGATE_TIMEOUT=600
readonly CURL_MAX_SECONDS=35
readonly ZERO_JOB="job_00000000000000000000000000000000"
readonly DEFAULT_QUESTION="Which two researchers in the loaded snapshot have co-authored a paper together? Name both and the paper, citing the evidence."

ENV_NAME=""
WITH_LLM=0
QUESTION="$DEFAULT_QUESTION"
MAX_WAIT=120
DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"
FAILURES=0

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --env) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--env needs a value"; ENV_NAME="$2"; shift 2 ;;
    --with-llm-query) WITH_LLM=1; shift ;;
    --question) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--question needs a value"; QUESTION="$2"; shift 2 ;;
    --max-wait) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--max-wait needs a value"; MAX_WAIT="$2"; shift 2 ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    --base-url|--base-url=*) sc_die "$SC_EXIT_REFUSED" "--base-url is refused: the URL is the one Terraform resolves for --env" ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
sc_require_env_dev_staging "$ENV_NAME"
case "$MAX_WAIT" in *[!0-9]*|'') sc_die "$SC_EXIT_USAGE" "--max-wait must be an integer" ;; esac
[ "$MAX_WAIT" -ge 10 ] && [ "$MAX_WAIT" -le 600 ] || sc_die "$SC_EXIT_USAGE" "--max-wait must be 10..600"
[ "${#QUESTION}" -le 300 ] || sc_die "$SC_EXIT_USAGE" "--question must be at most 300 characters"

sc_step preflight
sc_need jq curl terraform
ROOT="$(sc_data_root "$DATA_ROOT")"
RUN_DIR="$ROOT/smoke/$SC_SHA/$ENV_NAME/$(sc_stamp)"
sc_mkdir_private "$RUN_DIR"
LOG="$RUN_DIR/smoke-wrapper.log"
: >"$LOG"
STATUS="$RUN_DIR/status.tsv"
: >"$STATUS"
if [ "$WITH_LLM" -eq 1 ] && [ -z "${SCHOLARCHAIN_SMOKE_API_KEY:-}" ]; then
  sc_die "$SC_EXIT_REFUSED" "--with-llm-query needs SCHOLARCHAIN_SMOKE_API_KEY in the environment"
fi
sc_log "env=$ENV_NAME commit=$SC_SHA with_llm_query=$WITH_LLM evidence=$RUN_DIR"
sc_ok preflight

sc_step delegate-smoke
export SCHOLARCHAIN_EVIDENCE_DIR="$RUN_DIR"
sc_run_logged "$LOG" "$DELEGATE_TIMEOUT" "$SC_REPO/infra/scripts/smoke/smoke-test.sh" --env "$ENV_NAME"
unset SCHOLARCHAIN_EVIDENCE_DIR
DELEGATED_RC="$SC_RC"
printf 'delegated-smoke\t%s\n' "$DELEGATED_RC" >>"$STATUS"
[ "$DELEGATED_RC" -eq 0 ] || sc_die "$DELEGATED_RC" "infra/scripts/smoke/smoke-test.sh failed (exit $DELEGATED_RC); added checks not run; see $LOG"
sc_ok delegate-smoke

write_record() {
  jq -R -s --arg sha "$SC_SHA" --arg env "$ENV_NAME" --arg at "$(sc_utc_now)" --arg llm "$WITH_LLM" \
    --arg usage "${USAGE_JSON:-null}" --arg job "${JOB_ID:-}" --arg ev "${EVIDENCE_ID:-}" '
    {schema: "scholarchain-smoke-record.v1", commit: $sha, env: $env, recorded_at_utc: $at,
     with_llm_query: ($llm == "1"), job_id: (if $job == "" then null else $job end),
     evidence_id_checked: (if $ev == "" then null else $ev end),
     model_usage: ($usage | fromjson? // null),
     checks: [split("\n")[] | select(length > 0) | split("\t") | {check: .[0], result: .[1]}]}' \
    "$STATUS" >"$RUN_DIR/smoke.json"
}

if [ -z "${SCHOLARCHAIN_SMOKE_API_KEY:-}" ]; then
  sc_skip added-checks "(SCHOLARCHAIN_SMOKE_API_KEY is not set; a human sets it from Secrets Manager)"
  write_record
  sc_log "PASSED (delegated checks only) env=$ENV_NAME record=$RUN_DIR/smoke.json"
  exit 0
fi

BASE_URL="$(TF_WORKSPACE="$ENV_NAME" sc_timeout 120 terraform -chdir="$SC_REPO/infra/terraform/runtime" output -raw service_url 2>/dev/null)" ||
  sc_die "$SC_EXIT_REFUSED" "terraform output service_url is unavailable"
BASE_URL="${BASE_URL%/}"
case "$BASE_URL" in https://*) ;; *) sc_die "$SC_EXIT_REFUSED" "service URL is not https" ;; esac

HDR="$(umask 077 && mktemp)"
trap 'rm -f "$HDR"' EXIT
printf 'X-API-Key: %s\n' "$SCHOLARCHAIN_SMOKE_API_KEY" >"$HDR"

# call NAME METHOD PATH [curl args...]: sets CODE; body in RUN_DIR/NAME.body, response headers in
# RUN_DIR/NAME.headers. The key goes through the header file only.
call() {
  local name="$1" method="$2" path="$3"
  shift 3
  CODE="$(curl -sS -X "$method" -H "@$HDR" -o "$RUN_DIR/$name.body" -D "$RUN_DIR/$name.headers" \
    -w '%{http_code}' --max-time "$CURL_MAX_SECONDS" "$@" "$BASE_URL$path" 2>"$RUN_DIR/$name.err" || true)"
  [ -n "$CODE" ] || CODE="000"
}

pass() { printf '%s\tPASS\n' "$1" >>"$STATUS"; sc_ok "$1"; }
failc() {
  printf '%s\tFAIL\n' "$1" >>"$STATUS"
  sc_fail "$1" "$SC_EXIT_VERIFY"
  sc_log "$2"
  FAILURES=$((FAILURES + 1))
}

sc_step error-path-job-not-found
call error-path GET "/v1/jobs/$ZERO_JOB"
if [ "$CODE" = "404" ] && [ "$(jq -r '.error.code // empty' "$RUN_DIR/error-path.body" 2>/dev/null)" = "JOB_NOT_FOUND" ]; then
  pass error-path-job-not-found
else
  failc error-path-job-not-found "expected 404 JOB_NOT_FOUND, got status $CODE"
fi

JOB_ID=""
EVIDENCE_ID=""
USAGE_JSON="null"
if [ "$WITH_LLM" -eq 1 ]; then
  KEY="smoke-${SC_SHA:0:12}-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
  BODY="$(jq -c -n --arg q "$QUESTION" '{question: $q, mode: "async"}')"

  sc_step llm-query-submit
  sc_log "COST: this starts one query workflow (one generation call plus embeddings)"
  call query-submit POST /v1/query -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" --data-binary "$BODY"
  JOB_ID="$(jq -r '.jobId // empty' "$RUN_DIR/query-submit.body" 2>/dev/null || true)"
  case "$CODE:$JOB_ID" in
    202:job_*|200:job_*) pass llm-query-submit; sc_log "jobId=$JOB_ID status=$CODE" ;;
    *) failc llm-query-submit "expected 202 or 200 with a jobId, got status $CODE" ;;
  esac

  if [ -n "$JOB_ID" ]; then
    sc_step idempotency-replay
    call query-replay POST /v1/query -H 'Content-Type: application/json' -H "Idempotency-Key: $KEY" --data-binary "$BODY"
    replay_job="$(jq -r '.jobId // empty' "$RUN_DIR/query-replay.body" 2>/dev/null || true)"
    if grep -qi '^idempotent-replayed: *true' "$RUN_DIR/query-replay.headers" && [ "$replay_job" = "$JOB_ID" ]; then
      pass idempotency-replay
    else
      failc idempotency-replay "replay did not return the same jobId with Idempotent-Replayed: true (status $CODE)"
    fi

    sc_step result-poll
    waited=0
    while :; do
      call result GET "/v1/jobs/$JOB_ID/result"
      if [ "$CODE" = "202" ] && [ "$waited" -lt "$MAX_WAIT" ]; then
        sleep 5
        waited=$((waited + 5))
      else
        break
      fi
    done
    if [ "$CODE" = "200" ]; then
      pass result-poll
      USAGE_JSON="$(jq -c '.result.usage // null' "$RUN_DIR/result.body" 2>/dev/null || printf 'null')"
      sc_log "model usage reported by the service: $USAGE_JSON"
      EVIDENCE_ID="$(jq -r '[.result.claims[]? | .evidenceIds[]?] | first // empty' "$RUN_DIR/result.body" 2>/dev/null || true)"
    else
      failc result-poll "result status $CODE after ${waited}s (202 = still running at --max-wait; other = typed error in result.body)"
    fi

    sc_step claim-evidence
    if [ -n "$EVIDENCE_ID" ]; then
      enc="$(jq -rn --arg e "$EVIDENCE_ID" '$e | @uri')"
      call evidence GET "/v1/evidence/$enc"
      if [ "$CODE" = "200" ] && [ "$(jq -r '.evidenceId // empty' "$RUN_DIR/evidence.body" 2>/dev/null)" = "$EVIDENCE_ID" ]; then
        pass claim-evidence
      else
        failc claim-evidence "evidence $EVIDENCE_ID returned status $CODE or another evidenceId"
      fi
    else
      failc claim-evidence "no returned claim cites an evidence ID (abstention or no claims); see result.body"
    fi
  fi
else
  sc_skip llm-query "(pass --with-llm-query to run the paid query, idempotency and evidence checks)"
fi

write_record
sc_log "record=$RUN_DIR/smoke.json"
if [ "$FAILURES" -ne 0 ]; then
  sc_die "$SC_EXIT_VERIFY" "$FAILURES added check(s) failed; see $STATUS. Rollback: infra/scripts/rollback/rollback.sh --env $ENV_NAME --previous"
fi
sc_log "ALL PASSED env=$ENV_NAME"
