#!/usr/bin/env bash
# scripts/cleanup.sh -- course cleanup entry point, delegating to the reviewed
# infra/scripts/cleanup/cleanup.sh. Owner: infra-engineer. HUMAN-ONLY (no agent's fence allows
# the cleanup scripts). Non-interactive. Bash 3.2 compatible.
#
# It NEVER destroys anything. Modes (the delegated script's semantics, unchanged):
#   list          (default) read-only inventory: what the env's runtime stack manages, what is
#                 tagged for the env, cost gates still on, untracked leftovers.
#   plan-destroy  course only, with --confirm-course-cleanup, and cleanup_mode = true already in
#                 effect: inventory, then a SAVED destroy plan of the runtime stack, printed in
#                 full with its sha256. The human reviewing that plan and running the printed
#                 destroy-plan apply command outside Claude Code is the confirmation.
#
# Scope guard added here: the storage stack, S3 data and vector indexes are out of scope.
#   - Refused arguments: --stack (any value; only the runtime stack is ever planned), and any
#     argument naming storage, neptune-burst, s3:// or vector.
#   - After plan-destroy the saved plan is read (terraform show -json, human-run) and REFUSED
#     (exit 3, "DO NOT APPLY") if it deletes any aws_s3_bucket*, aws_s3_object, aws_s3vectors_*,
#     aws_dynamodb_table, aws_neptune_* resource or any address or name containing "storage".
#     In the runtime stack these are its own data resources: the QueryAudit table
#     (aws_dynamodb_table.query_audit), the EMR bucket and its bootstrap object
#     (aws_s3_bucket.emr, aws_s3_object.emr_bootstrap and the bucket's settings), the A5 test
#     vector index (aws_s3vectors_index.it_test) and the runtime Neptune cluster and instance.
#     Deleting them is a human decision; no checklist in infra/scripts/cleanup/ covers them. A
#     human who decides to delete them runs infra/scripts/cleanup/cleanup.sh directly, reviews
#     its saved plan, and runs it outside Claude Code.
#   - plan-destroy refuses a dirty tree: the delegated script names the plan after HEAD, so the
#     plan must describe committed code.
#
# Prerequisites: git, jq, terraform, aws CLI v2, credentials (AWS_PROFILE) able to read the
#   runtime state and list tagged resources; for plan-destroy the git-ignored
#   infra/terraform/runtime/env/course.tfvars.
# Environment variables read: AWS_PROFILE / AWS_REGION (by aws and terraform only).
# Evidence: <data root>/cleanup/<git sha>/<env>/<mode>-<UTC stamp>/ (log, cleanup-record.json).
#   The saved plan stays where the delegated script writes it (git-ignored, in the stack dir).
#
# Usage: scripts/cleanup.sh --env dev|staging|course [--mode list|plan-destroy]
#          [--confirm-course-cleanup] [--var-file PATH] [--data-root DIR]
#
# Rollback: nothing is changed by this script, so there is nothing to roll back.
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition or refused plan (data resources), 5 terraform
#   or AWS listing failed (delegated codes passed through), 124 the delegated script hit the
#   wall-clock limit (137 if KILL was needed after the 30 s grace).

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init cleanup "${BASH_SOURCE[0]}"

readonly DELEGATE_TIMEOUT=3600

ENV_NAME=""
MODE="list"
PASS=()
DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

for a in "$@"; do
  case "$a" in
    --stack|--stack=*) sc_die "$SC_EXIT_REFUSED" "REFUSED: --stack is not accepted; cleanup covers the runtime stack only" ;;
    *storage*|*neptune-burst*|*s3://*|*vector*|*Vector*)
      sc_die "$SC_EXIT_REFUSED" "REFUSED: '$a' names the storage stack, S3 data or vectors. This entry point never touches them. The storage stack teardown follows infra/scripts/cleanup/storage-teardown-checklist.md; deleting runtime-owned data is a human decision taken outside this script" ;;
  esac
done

while [ $# -gt 0 ]; do
  case "$1" in
    --env) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--env needs a value"; ENV_NAME="$2"; PASS+=(--env "$2"); shift 2 ;;
    --mode) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--mode needs a value"; MODE="$2"; PASS+=(--mode "$2"); shift 2 ;;
    --confirm-course-cleanup) PASS+=(--confirm-course-cleanup); shift ;;
    --var-file) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--var-file needs a value"; PASS+=(--var-file "$2"); shift 2 ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$ENV_NAME" in dev|staging|course) ;; *) sc_die "$SC_EXIT_USAGE" "--env must be dev, staging or course" ;; esac
case "$MODE" in list|plan-destroy) ;; *) sc_die "$SC_EXIT_USAGE" "--mode must be list or plan-destroy" ;; esac

sc_step preflight
sc_need jq terraform aws shasum
[ "$MODE" != "plan-destroy" ] || sc_require_clean_tree
ROOT="$(sc_data_root "$DATA_ROOT")"
RUN_DIR="$ROOT/cleanup/$SC_SHA/$ENV_NAME/$MODE-$(sc_stamp)"
sc_mkdir_private "$RUN_DIR"
LOG="$RUN_DIR/cleanup.log"
: >"$LOG"
sc_log "env=$ENV_NAME mode=$MODE commit=$SC_SHA evidence=$RUN_DIR"
sc_ok preflight

sc_step "delegate-$MODE"
sc_run_logged "$LOG" "$DELEGATE_TIMEOUT" "$SC_REPO/infra/scripts/cleanup/cleanup.sh" "${PASS[@]}"
[ "$SC_RC" -eq 0 ] || sc_die "$SC_RC" "infra/scripts/cleanup/cleanup.sh failed (exit $SC_RC); see $LOG"
sc_ok "delegate-$MODE"

if [ "$MODE" = "list" ]; then
  jq -n --arg sha "$SC_SHA" --arg env "$ENV_NAME" --arg at "$(sc_utc_now)" --arg log "$LOG" \
    '{schema: "scholarchain-cleanup-record.v1", commit: $sha, env: $env, mode: "list", recorded_at_utc: $at, log: $log, destroyed: []}' \
    >"$RUN_DIR/cleanup-record.json"
  sc_log "LIST ONLY: nothing was changed. record=$RUN_DIR/cleanup-record.json"
  exit 0
fi

sc_step scope-check
PLAN="$(sed -n 's/^\[cleanup\] sha256 [0-9a-f]\{64\}  *\(.*\.tfplan\)$/\1/p' "$LOG" | tail -n 1)"
PLAN_SHA="$(sed -n 's/^\[cleanup\] sha256 \([0-9a-f]\{64\}\) .*/\1/p' "$LOG" | tail -n 1)"
[ -n "$PLAN" ] && [ -f "$PLAN" ] || sc_die "$SC_EXIT_VERIFY" "cannot find the saved destroy plan in the delegated output"
[ "$(sc_sha256 "$PLAN")" = "$PLAN_SHA" ] || sc_die "$SC_EXIT_VERIFY" "the saved plan's sha256 differs from the one printed"
JSON="$(umask 077 && mktemp)"
trap 'rm -f "$JSON"' EXIT
TF_WORKSPACE="$ENV_NAME" terraform -chdir="$SC_REPO/infra/terraform/runtime" show -json "$PLAN" >"$JSON" ||
  sc_die "$SC_EXIT_VERIFY" "terraform show -json of the destroy plan failed"
DATA_HITS="$(jq -r '.resource_changes[]? | select(.change.actions | index("delete"))
  | select((.type | test("^aws_(s3_bucket|s3_object|s3vectors_|dynamodb_table|neptune_)"))
           or (.address | test("storage"))
           or (((.change.before.name // .change.before.bucket // .change.before.index_name // "") | tostring) | test("storage")))
  | "\(.address) \(.type)"' "$JSON")"
DELETES="$(jq '[.resource_changes[]? | select(.change.actions | index("delete"))] | length' "$JSON")"
rm -f "$JSON"
REFUSED=false
if [ -n "$DATA_HITS" ]; then
  REFUSED=true
  printf '%s\n' "$DATA_HITS" | sed 's/^/  DATA-DESTROY /'
fi
jq -n --arg sha "$SC_SHA" --arg env "$ENV_NAME" --arg at "$(sc_utc_now)" --arg plan "$PLAN" --arg psha "$PLAN_SHA" \
  --argjson deletes "$DELETES" --arg hits "$DATA_HITS" --argjson refused "$REFUSED" --arg log "$LOG" '
  {schema: "scholarchain-cleanup-record.v1", commit: $sha, env: $env, mode: "plan-destroy", recorded_at_utc: $at,
   destroy_plan: $plan, destroy_plan_sha256: $psha, planned_deletes: $deletes,
   data_resources_in_plan: [$hits | split("\n")[] | select(length > 0)], refused: $refused,
   destroyed: [], log: $log}' >"$RUN_DIR/cleanup-record.json"
sc_log "record=$RUN_DIR/cleanup-record.json"
if [ "$REFUSED" = true ]; then
  sc_die "$SC_EXIT_REFUSED" "DO NOT APPLY $PLAN: it deletes data resources (DATA-DESTROY lines above). In the runtime stack these are the QueryAudit table (aws_dynamodb_table.query_audit), the EMR bucket and its bootstrap object (aws_s3_bucket.emr*, aws_s3_object.emr_bootstrap), the A5 test vector index (aws_s3vectors_index.it_test) and the runtime Neptune cluster and instance. This entry point never hands such a plan on. Deleting them is a human decision, not covered by any checklist in infra/scripts/cleanup/; a human who decides it runs infra/scripts/cleanup/cleanup.sh directly and reviews that plan."
fi
sc_ok scope-check
sc_log "Saved destroy plan $PLAN sha256=$PLAN_SHA ($DELETES deletes, no data resources). Nothing was destroyed."
sc_log "The human who reviewed the full plan above confirms by running, outside Claude Code:"
printf '\n    TF_WORKSPACE=%s terraform -chdir=%s apply %s\n\n' "$ENV_NAME" "$SC_REPO/infra/terraform/runtime" "$PLAN"
sc_log "Then: scripts/cleanup.sh --env $ENV_NAME --mode list   (confirm nothing is left)"
