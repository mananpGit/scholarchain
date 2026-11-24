#!/usr/bin/env bash
# scripts/run-bounded-pipeline.sh -- entry point for the bounded Hadoop-then-Spark pipeline,
# delegating to the reviewed infra/scripts/pipeline/run-bounded-pipeline.sh with the same --mode
# semantics, and recording what ran. Owner: infra-engineer. Run by a HUMAN (it is in no agent's
# Bash allowlist). Non-interactive. Bash 3.2 compatible.
#
# Modes (--mode, default plan; the delegated script's semantics, unchanged):
#   plan    read-only preflight and the exact execution input that would be submitted
#   verify  read-only status of the latest executions and the notification queues
#   submit  HUMAN-ONLY. Starts one Step Functions execution, which SUBMITS EMR STEPS. The
#           delegated script refuses it in code today (SUBMIT_ENABLED=false: no s3:// input
#           mapping for the Hadoop driver, no EMR Spark entry point). This wrapper additionally
#           requires --confirm-human-submit, so submit never happens by default or by accident.
#
# Added here (recording only; nothing else is changed or started):
#   - dataset snapshot: manifest_version, schema_version, sha256 and git blob ID of
#     datasets/dataset-manifest.yaml at HEAD;
#   - run IDs: the execution name / run label from the execution input, the started execution
#     ARN (submit), the newest executions and their status (verify);
#   - configuration: the execution input JSON (cluster, jar, bounded Hadoop parameters);
#   - output locations: the --output-root of the Hadoop step and the S3 prefix of the run;
#   - into <data root>/pipeline/<git sha>/<env>/<mode>-<UTC stamp>/pipeline-run.json, together
#     with the delegated evidence directory. Never into the repository.
#
# Refusals kept: dirty tree, --env dev or staging only (course is a human decision and runs
# through the infra script directly), bounded parameters fixed in the delegated script (no
# argument is passed through except --env and --mode).
#
# Prerequisites: clean checkout, git, jq, shasum, terraform, aws CLI v2, AWS credentials
#   (AWS_PROFILE) able to read the runtime stack's outputs and describe EMR, Step Functions, SQS.
# Environment variables read: AWS_PROFILE / AWS_REGION (by aws and terraform only).
#
# Usage: scripts/run-bounded-pipeline.sh --env dev|staging [--mode plan|verify|submit]
#          [--confirm-human-submit] [--data-root DIR]
#
# Cost: plan and verify are read-only API calls. submit runs EMR steps on the stack's existing
#   cluster (bounded by MAX_CLUSTER_UNITS in the delegated script); a human approves the cost.
# Rollback: nothing to roll back for plan or verify. A submitted execution is stopped by a human
#   (Step Functions console or StopExecution); outputs are under a per-commit prefix and are
#   never deleted by any script.
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition, 5 verification failed (delegated codes
#   passed through), 124 the delegated script hit the wall-clock limit (137 if KILL was needed
#   after the 30 s grace).

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init pipeline "${BASH_SOURCE[0]}"

readonly DELEGATE_TIMEOUT=900
readonly DELEGATED="infra/scripts/pipeline/run-bounded-pipeline.sh"

ENV_NAME=""
MODE="plan"
CONFIRM_SUBMIT=0
DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --env) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--env needs a value"; ENV_NAME="$2"; shift 2 ;;
    --mode) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--mode needs a value"; MODE="$2"; shift 2 ;;
    --confirm-human-submit) CONFIRM_SUBMIT=1; shift ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
sc_require_env_dev_staging "$ENV_NAME"
case "$MODE" in
  plan|verify) ;;
  submit) [ "$CONFIRM_SUBMIT" -eq 1 ] || sc_die "$SC_EXIT_REFUSED" "--mode submit is human-only and needs --confirm-human-submit" ;;
  *) sc_die "$SC_EXIT_USAGE" "--mode must be plan or verify, or submit (human-only, requires --confirm-human-submit)" ;;
esac
if [ "$CONFIRM_SUBMIT" -eq 1 ] && [ "$MODE" != "submit" ]; then sc_die "$SC_EXIT_USAGE" "--confirm-human-submit is only for --mode submit"; fi

sc_step preflight
sc_need jq shasum terraform aws
sc_require_clean_tree
ROOT="$(sc_data_root "$DATA_ROOT")"
RUN_DIR="$ROOT/pipeline/$SC_SHA/$ENV_NAME/$MODE-$(sc_stamp)"
sc_mkdir_private "$RUN_DIR"
LOG="$RUN_DIR/pipeline-wrapper.log"
: >"$LOG"
sc_log "env=$ENV_NAME mode=$MODE commit=$SC_SHA evidence=$RUN_DIR"
sc_ok preflight

sc_step dataset-snapshot
MANIFEST="$SC_REPO/datasets/dataset-manifest.yaml"
[ -f "$MANIFEST" ] || sc_die "$SC_EXIT_REFUSED" "datasets/dataset-manifest.yaml is missing"
MANIFEST_VERSION="$(sed -n 's/^manifest_version: *"\{0,1\}\([^"]*\)"\{0,1\} *$/\1/p' "$MANIFEST" | head -n 1)"
MANIFEST_SCHEMA="$(sed -n 's/^schema_version: *\([0-9][0-9]*\) *$/\1/p' "$MANIFEST" | head -n 1)"
MANIFEST_SHA="$(sc_sha256 "$MANIFEST")"
MANIFEST_BLOB="$(git -C "$SC_REPO" rev-parse "HEAD:datasets/dataset-manifest.yaml")"
[ -n "$MANIFEST_VERSION" ] || sc_die "$SC_EXIT_REFUSED" "no manifest_version in datasets/dataset-manifest.yaml"
sc_log "dataset manifest_version=$MANIFEST_VERSION sha256=$MANIFEST_SHA"
sc_ok dataset-snapshot

sc_step "delegate-$MODE"
export SCHOLARCHAIN_EVIDENCE_DIR="$RUN_DIR"
sc_run_logged "$LOG" "$DELEGATE_TIMEOUT" "$SC_REPO/$DELEGATED" --env "$ENV_NAME" --mode "$MODE"
unset SCHOLARCHAIN_EVIDENCE_DIR
DELEGATED_RC="$SC_RC"
EV="$(find "$RUN_DIR" -maxdepth 1 -type d -name "scholarchain-pipeline-$ENV_NAME-$MODE-*" | LC_ALL=C sort | tail -n 1)"
if [ "$DELEGATED_RC" -eq 0 ]; then sc_ok "delegate-$MODE"; else sc_fail "delegate-$MODE" "$DELEGATED_RC"; fi

sc_step record
input_json="null"
[ -z "$EV" ] || [ ! -f "$EV/execution-input.json" ] || input_json="$(jq -c . "$EV/execution-input.json")"
executions_json="null"
[ -z "$EV" ] || [ ! -f "$EV/executions.json" ] || executions_json="$(jq -c '[.executions[]? | {name, status, executionArn, startDate, stopDate}]' "$EV/executions.json")"
started_arn=""
[ -z "$EV" ] || [ ! -f "$EV/start.json" ] || started_arn="$(jq -r '.executionArn // empty' "$EV/start.json")"
jq -n --arg sha "$SC_SHA" --arg env "$ENV_NAME" --arg mode "$MODE" --arg at "$(sc_utc_now)" \
  --argjson rc "$DELEGATED_RC" --arg mv "$MANIFEST_VERSION" --arg ms "$MANIFEST_SCHEMA" \
  --arg msha "$MANIFEST_SHA" --arg mblob "$MANIFEST_BLOB" --argjson input "$input_json" \
  --argjson executions "$executions_json" --arg started "$started_arn" --arg ev "${EV:-}" --arg log "$LOG" '
  {schema: "scholarchain-pipeline-run.v1", commit: $sha, env: $env, mode: $mode, recorded_at_utc: $at,
   delegated_exit: $rc,
   dataset_snapshot: {manifest_path: "datasets/dataset-manifest.yaml", manifest_version: $mv,
     schema_version: $ms, sha256: $msha, git_blob: $mblob},
   run_ids: {run_label: ($input.runLabel // null), hadoop_step: ($input.hadoop.name // null),
     spark_step: ($input.spark.name // null),
     started_execution_arn: (if $started == "" then null else $started end),
     recent_executions: $executions},
   configuration: $input,
   output_locations: {
     hadoop_output_root: (($input.hadoop.args // []) as $a | ($a | index("--output-root")) as $i
       | if $i == null then null else $a[$i + 1] end)},
   delegated_evidence_dir: (if $ev == "" then null else $ev end), log: $log}' >"$RUN_DIR/pipeline-run.json"
sc_log "record=$RUN_DIR/pipeline-run.json"
sc_ok record

[ "$DELEGATED_RC" -eq 0 ] || sc_die "$DELEGATED_RC" "$DELEGATED --mode $MODE failed (exit $DELEGATED_RC); see $LOG"
sc_log "done mode=$MODE env=$ENV_NAME"
