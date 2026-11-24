#!/usr/bin/env bash
# scripts/plan.sh -- produce a reviewable Terraform plan through the reviewed
# infra/scripts/deploy/plan.sh, then add the plan record a reviewer and scripts/deploy.sh need.
# Owner: infra-engineer. Run by a HUMAN only (am-4: a human runs every terraform plan; agents
# read no Terraform state). Non-interactive. Bash 3.2 compatible. It NEVER applies anything.
#
# Delegation: everything infra/scripts/deploy/plan.sh does is unchanged and runs first, with the
# same flags and refusals: clean tree, fmt -check, init, validate, plan -out, the FULL plan
# output, counts, destroys and replaces, SECURITY lines, and exit 4 on an unaccepted stateful
# destroy or replace. This wrapper adds only:
#   - the plan file under the evidence root, outside the repository (unless --out is given);
#   - the target AWS account (sts get-caller-identity) and Region (the plan's `region` variable);
#   - a plan record <plan>.record.json: commit, stack, env, workspace, account, Region, plan
#     sha256, add / change / destroy / replace counts, every IAM resource action, every action on
#     a stateful resource type (data or identity: tables, buckets, vector indexes, KMS keys,
#     Neptune, secrets, ECR), and the delegated exit code;
#   - <plan>.sha256 and the exact next command for the human.
# The plan JSON from `terraform show -json` holds attribute values; it is read into a mode-600
# temporary file and deleted on exit. Only the derived summary is kept.
#
# Prerequisites: clean checkout, terraform, jq, aws CLI v2, shasum, AWS credentials for the
#   target account in the environment (AWS_PROFILE), the git-ignored variables file
#   (runtime: infra/terraform/runtime/env/<env>.tfvars; storage: local.secret.tfvars).
# Environment variables read: AWS_PROFILE / AWS_REGION (by the aws CLI and terraform only).
#
# Usage: scripts/plan.sh --env dev|staging|course [--stack runtime|storage] [--var-file PATH]
#                        [--accept-destroy ADDRESS]... [--out PLAN_PATH] [--data-root DIR]
#   --env, --stack, --var-file, --accept-destroy   passed to infra/scripts/deploy/plan.sh as is
#     (its rules apply: storage accepts dev or staging only)
#   --out PLAN_PATH   absolute plan path (default: <data root>/plan/<git sha>/<stack>-<env>.tfplan)
#   --data-root DIR   default $HOME/scholarchain-data
#
# Human approval point: the human reads the full output and the record, and if the plan is
#   acceptable passes its sha256 to scripts/deploy.sh --stage apply-command.
#
# Exit codes: 0 plan saved and recorded, 2 usage, 3 refused precondition, 4 the plan contains a
#   refused change (stateful destroy or replace; DO NOT apply it), 5 terraform or recording
#   failed. (Codes 3 to 5 from the delegated script are passed through.) 124 the delegated plan
#   hit the wall-clock limit (137 if KILL was needed after the 30 s grace); a timed-out sts call
#   is reported as 3.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init plan "${BASH_SOURCE[0]}"

readonly PLAN_TIMEOUT=3600
readonly AWS_TIMEOUT=60
# Same list as infra/scripts/deploy/plan.sh STATEFUL_TYPES (reported here for every action).
readonly STATEFUL_TYPES_JSON='["aws_dynamodb_table","aws_s3_bucket","aws_s3vectors_index","aws_s3vectors_vector_bucket","aws_kms_key","aws_neptune_cluster","aws_neptune_cluster_instance","aws_secretsmanager_secret","aws_ecr_repository"]'

ENV_NAME=""
STACK="runtime"
OUT=""
DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"
PASS=()

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --env) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--env needs a value"; ENV_NAME="$2"; PASS+=(--env "$2"); shift 2 ;;
    --stack) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--stack needs a value"; STACK="$2"; PASS+=(--stack "$2"); shift 2 ;;
    --var-file) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--var-file needs a value"; PASS+=(--var-file "$2"); shift 2 ;;
    --accept-destroy) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--accept-destroy needs an address"; PASS+=(--accept-destroy "$2"); shift 2 ;;
    --out) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--out needs a value"; OUT="$2"; shift 2 ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$STACK" in runtime|storage) ;; *) sc_die "$SC_EXIT_USAGE" "--stack must be runtime or storage" ;; esac
case "$ENV_NAME" in dev|staging|course) ;; *) sc_die "$SC_EXIT_USAGE" "--env must be dev, staging or course" ;; esac

sc_step preflight
sc_need terraform jq aws shasum
sc_require_clean_tree
ROOT="$(sc_data_root "$DATA_ROOT")"
if [ -z "$OUT" ]; then
  RUN_DIR="$ROOT/plan/$SC_SHA"
  sc_mkdir_private "$RUN_DIR"
  OUT="$RUN_DIR/$STACK-$ENV_NAME.tfplan"
else
  case "$OUT" in /*) ;; *) sc_die "$SC_EXIT_USAGE" "--out must be an absolute path" ;; esac
  RUN_DIR="$(sc_data_root "$(dirname -- "$OUT")")"
  OUT="$RUN_DIR/${OUT##*/}"
fi
LOG="$OUT.wrapper.log"
: >"$LOG"
sc_log "stack=$STACK env=$ENV_NAME commit=$SC_SHA plan=$OUT"
sc_ok preflight

sc_step target-account
sc_retry_to "$RUN_DIR/.caller.json" 3 5 sc_timeout "$AWS_TIMEOUT" aws sts get-caller-identity --output json ||
  sc_die "$SC_EXIT_REFUSED" "no usable AWS credentials in this environment"
ACCOUNT="$(jq -r '.Account' "$RUN_DIR/.caller.json")"
rm -f "$RUN_DIR/.caller.json"
sc_log "target account=$ACCOUNT (from sts get-caller-identity)"
sc_ok target-account

sc_step delegate-plan
sc_run_logged "$LOG" "$PLAN_TIMEOUT" "$SC_REPO/infra/scripts/deploy/plan.sh" "${PASS[@]}" --out "$OUT"
DELEGATED_RC="$SC_RC"
case "$DELEGATED_RC" in
  0|4) ;;
  *) sc_die "$DELEGATED_RC" "infra/scripts/deploy/plan.sh failed (exit $DELEGATED_RC); see $LOG" ;;
esac
[ -f "$OUT" ] || sc_die "$SC_EXIT_VERIFY" "no plan file at $OUT"
sc_ok delegate-plan

sc_step plan-record
JSON="$(umask 077 && mktemp)"
trap 'rm -f "$JSON"' EXIT
if [ "$STACK" = "runtime" ]; then
  TF_WORKSPACE="$ENV_NAME" terraform -chdir="$SC_REPO/infra/terraform/$STACK" show -json "$OUT" >"$JSON" ||
    sc_die "$SC_EXIT_VERIFY" "terraform show -json failed"
  WORKSPACE="$ENV_NAME"
else
  terraform -chdir="$SC_REPO/infra/terraform/$STACK" show -json "$OUT" >"$JSON" ||
    sc_die "$SC_EXIT_VERIFY" "terraform show -json failed"
  WORKSPACE="default"
fi
PLAN_SHA="$(sc_sha256 "$OUT")"
printf '%s  %s\n' "$PLAN_SHA" "${OUT##*/}" >"$OUT.sha256"
jq --arg sha "$SC_SHA" --arg stack "$STACK" --arg env "$ENV_NAME" --arg ws "$WORKSPACE" \
  --arg account "$ACCOUNT" --arg plan "$OUT" --arg plan_sha "$PLAN_SHA" --arg at "$(sc_utc_now)" \
  --argjson rc "$DELEGATED_RC" --argjson stateful "$STATEFUL_TYPES_JSON" '
  def acts: .change.actions;
  def real: select(acts != ["no-op"] and acts != ["read"]);
  [.resource_changes[]? | real] as $rc |
  {
    schema: "scholarchain-plan-record.v1",
    commit: $sha, stack: $stack, env: $env, workspace: $ws,
    account: $account, region: (.variables.region.value // null),
    terraform_version: .terraform_version,
    plan_file: $plan, plan_sha256: $plan_sha, recorded_at_utc: $at,
    delegated_exit: $rc, refused: ($rc == 4),
    counts: {
      add: ([$rc[] | select(acts == ["create"])] | length),
      change: ([$rc[] | select(acts == ["update"])] | length),
      destroy: ([$rc[] | select(acts == ["delete"])] | length),
      replace: ([$rc[] | select((acts | index("delete")) and (acts | index("create")))] | length)
    },
    iam: [$rc[] | select(.type | startswith("aws_iam_")) | {address, actions: (acts | join("+"))}],
    stateful: [$rc[] | select(.type as $t | $stateful | index($t)) | {address, type, actions: (acts | join("+"))}]
  }' "$JSON" >"$OUT.record.json" || sc_die "$SC_EXIT_VERIFY" "could not write the plan record"
rm -f "$JSON"
sc_ok plan-record

sc_step summary
jq -r '"commit=\(.commit) stack=\(.stack) env=\(.env) workspace=\(.workspace)",
  "account=\(.account) region=\(.region // "unknown")",
  "add=\(.counts.add) change=\(.counts.change) destroy=\(.counts.destroy) replace=\(.counts.replace)",
  "plan_sha256=\(.plan_sha256)"' "$OUT.record.json" | sed 's/^/[plan] /'
printf '[plan] ---- IAM resource actions (SECURITY: review each) ----\n'
jq -r '.iam[] | "  IAM \(.address) \(.actions)"' "$OUT.record.json"
printf '[plan] ---- stateful resource actions (data or identity) ----\n'
jq -r '.stateful[] | "  STATEFUL \(.address) \(.actions)"' "$OUT.record.json"
sc_log "record=$OUT.record.json checksum=$OUT.sha256 log=$LOG"

if [ "$DELEGATED_RC" -eq 4 ]; then
  sc_die 4 "the plan destroys or replaces a stateful resource (see above). Do not apply it."
fi
sc_ok summary
sc_log "NEXT (human): review the full output above and $OUT.record.json. If approved, and only for --stack runtime:"
sc_log "  scripts/deploy.sh --env $ENV_NAME --stage apply-command --plan-file $OUT --approved-plan-sha256 $PLAN_SHA"
sc_log "This script applied nothing."
