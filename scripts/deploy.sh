#!/usr/bin/env bash
# scripts/deploy.sh -- staged deployment entry point for the runtime stack, delegating to the
# reviewed infra/scripts/deploy/deploy.sh. Owner: infra-engineer. Run by a HUMAN. Non-interactive
# and idempotent per stage. Bash 3.2 compatible.
#
# It NEVER runs terraform apply or destroy. For the apply it verifies the approved plan and PRINTS
# the exact command; the human runs that command outside Claude Code.
#
# Order of a deployment (each line is one invocation; dev or staging only):
#   1. scripts/package.sh                                   build jars and image (optional here)
#   2. scripts/deploy.sh --env E --stage push               image -> ECR (delegated --phase push:
#                                                           provenance labels, architecture, scan)
#   3. scripts/plan.sh --env E                              human runs the plan (image_tag = HEAD)
#   4. scripts/deploy.sh --env E --stage apply-command --plan-file P --approved-plan-sha256 H
#        verifies P against H and its record, prints the apply command
#   5. HUMAN runs the printed apply command outside Claude Code
#   6. scripts/deploy.sh --env E --stage roll --plan-file P --approved-plan-sha256 H
#        re-verifies the plan, then delegated --phase roll (UpdateService to the Terraform-defined
#        revision, wait for a stable service, verify the running digest), and records the
#        deployed image digest and task-definition revision
#   7. scripts/smoke-test.sh --env E
#   --stage verify   read-only delegated --phase verify, recorded the same way.
#
# Plan approval: the plan must have been produced by scripts/plan.sh (it writes
# <plan>.record.json). Refused unless: sha256(plan file) equals --approved-plan-sha256; the record
# names the same sha256, commit = HEAD, stack = runtime, env = --env, and no refused stateful
# change. The approval is the human typing the checksum they reviewed.
#
# Refusals kept from the delegated script and added here: dirty tree (every stage), --env other
# than dev or staging (course is run by a human through infra/scripts/deploy/deploy.sh
# directly), apply never run.
#
# Prerequisites: clean checkout; git, jq, shasum, terraform, aws CLI v2, curl; docker and sbt for
#   --stage push; AWS credentials (AWS_PROFILE) for the deploy role or an administrator.
# Environment variables read: AWS_PROFILE / AWS_REGION (by the aws CLI and terraform only).
# Evidence: <data root>/deploy/<git sha>/<env>/ (delegated evidence directories, wrapper logs,
#   release-<stage>.json with the image digest and task-definition revision).
#
# Usage: scripts/deploy.sh --env dev|staging --stage push|apply-command|roll|verify
#          [--plan-file PATH --approved-plan-sha256 HEX] [--local-image NAME:TAG] [--data-root DIR]
#   --plan-file / --approved-plan-sha256   required for apply-command and roll
#   --local-image                          push only; passed to the delegated script
#   --data-root                            default $HOME/scholarchain-data
#
# Rollback: if roll or the smoke test fails, the ECS circuit breaker rolls back automatically;
#   a planned rollback is infra/scripts/rollback/rollback.sh --env E --previous (deploy-engineer
#   or a human). Terraform state is not rolled back by this script.
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition (dirty tree, plan mismatch, env), 4 deploy
#   failed, 5 verification failed. Delegated codes 3, 4, 5 are passed through. 124 the delegated
#   script hit the wall-clock limit (137 if KILL was needed after the 30 s grace).

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init deploy "${BASH_SOURCE[0]}"

readonly PUSH_TIMEOUT=5400
readonly ROLL_TIMEOUT=1800
readonly VERIFY_TIMEOUT=600

ENV_NAME=""
STAGE=""
PLAN_FILE=""
APPROVED_SHA=""
LOCAL_IMAGE=""
DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --env) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--env needs a value"; ENV_NAME="$2"; shift 2 ;;
    --stage) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--stage needs a value"; STAGE="$2"; shift 2 ;;
    --plan-file) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--plan-file needs a value"; PLAN_FILE="$2"; shift 2 ;;
    --approved-plan-sha256) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--approved-plan-sha256 needs a value"; APPROVED_SHA="$2"; shift 2 ;;
    --local-image) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--local-image needs a value"; LOCAL_IMAGE="$2"; shift 2 ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
sc_require_env_dev_staging "$ENV_NAME"
case "$STAGE" in push|apply-command|roll|verify) ;; *) sc_die "$SC_EXIT_USAGE" "--stage must be push, apply-command, roll or verify" ;; esac
if [ -n "$LOCAL_IMAGE" ] && [ "$STAGE" != "push" ]; then sc_die "$SC_EXIT_USAGE" "--local-image is only for --stage push"; fi

sc_step preflight
sc_need jq shasum terraform aws
sc_require_clean_tree
ROOT="$(sc_data_root "$DATA_ROOT")"
RUN_DIR="$ROOT/deploy/$SC_SHA/$ENV_NAME"
sc_mkdir_private "$RUN_DIR"
LOG="$RUN_DIR/$STAGE-$(sc_stamp).log"
: >"$LOG"
sc_log "env=$ENV_NAME stage=$STAGE commit=$SC_SHA evidence=$RUN_DIR"
sc_ok preflight

verify_plan() {
  sc_step verify-approved-plan
  [ -n "$PLAN_FILE" ] && [ -n "$APPROVED_SHA" ] ||
    sc_die "$SC_EXIT_USAGE" "--stage $STAGE needs --plan-file and --approved-plan-sha256"
  case "$APPROVED_SHA" in
    *[!0-9a-f]*) sc_die "$SC_EXIT_USAGE" "--approved-plan-sha256 must be 64 lowercase hex characters" ;;
  esac
  [ "${#APPROVED_SHA}" -eq 64 ] || sc_die "$SC_EXIT_USAGE" "--approved-plan-sha256 must be 64 lowercase hex characters"
  case "$PLAN_FILE" in /*) ;; *) sc_die "$SC_EXIT_USAGE" "--plan-file must be an absolute path" ;; esac
  [ -f "$PLAN_FILE" ] || sc_die "$SC_EXIT_REFUSED" "plan file not found: $PLAN_FILE"
  local actual record
  actual="$(sc_sha256 "$PLAN_FILE")"
  [ "$actual" = "$APPROVED_SHA" ] ||
    sc_die "$SC_EXIT_REFUSED" "REFUSED: sha256 of $PLAN_FILE is $actual, not the approved $APPROVED_SHA"
  record="$PLAN_FILE.record.json"
  [ -f "$record" ] || sc_die "$SC_EXIT_REFUSED" "REFUSED: no plan record $record; produce the plan with scripts/plan.sh"
  [ "$(jq -r '.plan_sha256' "$record")" = "$APPROVED_SHA" ] || sc_die "$SC_EXIT_REFUSED" "REFUSED: the plan record names another plan checksum"
  [ "$(jq -r '.commit' "$record")" = "$SC_SHA" ] || sc_die "$SC_EXIT_REFUSED" "REFUSED: the plan was made at commit $(jq -r '.commit' "$record"), not HEAD $SC_SHA"
  [ "$(jq -r '.stack' "$record")" = "runtime" ] || sc_die "$SC_EXIT_REFUSED" "REFUSED: the plan is not for the runtime stack"
  [ "$(jq -r '.env' "$record")" = "$ENV_NAME" ] || sc_die "$SC_EXIT_REFUSED" "REFUSED: the plan is for env $(jq -r '.env' "$record"), not $ENV_NAME"
  [ "$(jq -r '.refused' "$record")" = "false" ] || sc_die "$SC_EXIT_REFUSED" "REFUSED: the plan contains a refused stateful destroy or replace"
  jq -r '"approved plan: add=\(.counts.add) change=\(.counts.change) destroy=\(.counts.destroy) replace=\(.counts.replace) account=\(.account) region=\(.region // "unknown")"' "$record" | sed 's/^/[deploy] /'
  printf '%s  %s\n' "$APPROVED_SHA" "$PLAN_FILE" >"$RUN_DIR/approved-plan.sha256"
  sc_ok verify-approved-plan
}

# delegate PHASE TIMEOUT [ARGS...]: run infra/scripts/deploy/deploy.sh with its evidence under
# RUN_DIR (an absolute directory outside the repository, chosen here, not by the caller).
delegate() {
  local phase="$1" secs="$2"
  shift 2
  sc_step "delegate-$phase"
  export SCHOLARCHAIN_EVIDENCE_DIR="$RUN_DIR"
  sc_run_logged "$LOG" "$secs" "$SC_REPO/infra/scripts/deploy/deploy.sh" --env "$ENV_NAME" --phase "$phase" "$@"
  unset SCHOLARCHAIN_EVIDENCE_DIR
  [ "$SC_RC" -eq 0 ] || sc_die "$SC_RC" "infra/scripts/deploy/deploy.sh --phase $phase failed (exit $SC_RC); see $LOG"
  sc_ok "delegate-$phase"
}

# newest delegated evidence directory for a phase
evidence_dir() {
  find "$RUN_DIR" -maxdepth 1 -type d -name "scholarchain-deploy-$ENV_NAME-$1-*" | LC_ALL=C sort | tail -n 1
}

# record STAGE: release-<stage>.json from the delegated VERIFIED line and evidence files.
record() {
  sc_step record
  local line ev revision digest pushed out
  ev="$(evidence_dir "$1")"
  line="$(grep -E '^\[deploy\] VERIFIED ' "$LOG" | tail -n 1 || true)"
  revision="$(printf '%s\n' "$line" | sed -n 's/.* revision=\([^ ]*\).*/\1/p')"
  digest="$(printf '%s\n' "$line" | sed -n 's/.* digest=\([^ ]*\).*/\1/p')"
  pushed=""
  [ -z "$ev" ] || [ ! -f "$ev/pushed-digest.txt" ] || pushed="$(head -n 1 "$ev/pushed-digest.txt")"
  out="$RUN_DIR/release-$1-$(sc_stamp).json"
  jq -n --arg sha "$SC_SHA" --arg env "$ENV_NAME" --arg stage "$1" --arg at "$(sc_utc_now)" \
    --arg rev "$revision" --arg digest "$digest" --arg pushed "$pushed" --arg ev "$ev" \
    --arg plan "$PLAN_FILE" --arg plan_sha "$APPROVED_SHA" --arg log "$LOG" \
    '{schema: "scholarchain-release-record.v1", commit: $sha, image_tag: $sha, env: $env, stage: $stage,
      recorded_at_utc: $at,
      task_definition_revision: (if $rev == "" then null else $rev end),
      running_image_digest: (if $digest == "" then null else $digest end),
      pushed_image_digest: (if $pushed == "" then null else $pushed end),
      plan_file: (if $plan == "" then null else $plan end),
      approved_plan_sha256: (if $plan_sha == "" then null else $plan_sha end),
      delegated_evidence_dir: $ev, log: $log}' >"$out"
  sc_log "release record: $out"
  sc_ok record
}

case "$STAGE" in
  push)
    if [ -n "$LOCAL_IMAGE" ]; then
      delegate push "$PUSH_TIMEOUT" --local-image "$LOCAL_IMAGE"
    else
      delegate push "$PUSH_TIMEOUT"
    fi
    record push
    sc_log "NEXT (human): scripts/plan.sh --env $ENV_NAME with image_tag = $SC_SHA in the tfvars"
    ;;
  apply-command)
    verify_plan
    sc_step print-apply-command
    sc_log "The plan is the approved one. Run this yourself, outside Claude Code (no agent may run it):"
    printf '\n    TF_WORKSPACE=%s terraform -chdir=%s apply %s\n\n' "$ENV_NAME" "$SC_REPO/infra/terraform/runtime" "$PLAN_FILE"
    sc_log "Then: scripts/deploy.sh --env $ENV_NAME --stage roll --plan-file $PLAN_FILE --approved-plan-sha256 $APPROVED_SHA"
    sc_ok print-apply-command
    ;;
  roll)
    verify_plan
    delegate roll "$ROLL_TIMEOUT"
    record roll
    sc_log "NEXT: scripts/smoke-test.sh --env $ENV_NAME"
    ;;
  verify)
    delegate verify "$VERIFY_TIMEOUT"
    record verify
    ;;
esac
sc_log "done stage=$STAGE env=$ENV_NAME"
