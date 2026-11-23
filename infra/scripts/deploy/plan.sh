#!/usr/bin/env bash
# plan.sh -- produce a reviewable, saved Terraform plan for one ScholarChain stack and environment.
# Owner: infra-engineer. Non-interactive. Bash 3.2 compatible (macOS default).
#
# It runs fmt -check, init, validate and `terraform plan -out=<file>`, prints the FULL plan
# output (never filtered or hidden), then summarises the saved plan with `terraform show -json`:
# counts of add / change / destroy / replace, every destroy and replace by address, and every
# security-relevant change (IAM, KMS, security groups, bucket policies, secrets, network exposure).
#
# It NEVER changes infrastructure. A human reviews the saved plan and runs it outside Claude Code.
# A planned destroy or replace of a stateful resource fails this script (exit 4), except for the
# exact addresses named with --accept-destroy (for example the runtime Neptune cluster when its
# live-window gate is turned off). Each accepted address is printed as ACCEPTED-DESTROY. A full
# course teardown goes through infra/scripts/cleanup/cleanup.sh instead.
#
# Credentials: from the operator's environment (AWS_PROFILE). Never read or printed here.
# Variables: the uncommitted env/<env>.tfvars (runtime) or local.secret.tfvars (storage); this
# script only passes the path to Terraform and never prints the file.
#
# Exit codes: 0 plan saved and clean, 2 usage, 3 refused precondition, 4 plan contains a refused
# change (stateful destroy/replace), 5 terraform failed.

set -euo pipefail

readonly EXIT_USAGE=2
readonly EXIT_REFUSED=3
readonly EXIT_REFUSED_CHANGE=4
readonly EXIT_TF_FAILED=5

# Resource types whose destroy or replace loses data or identity. (EMR clusters and SQS queues are
# not listed: they are compute and notifications, and turning their gates off removes them.)
readonly STATEFUL_TYPES="aws_dynamodb_table aws_s3_bucket aws_s3vectors_index aws_s3vectors_vector_bucket aws_kms_key aws_neptune_cluster aws_neptune_cluster_instance aws_secretsmanager_secret aws_ecr_repository"
# Resource types whose any change is security-relevant (flag for the human).
readonly SECURITY_TYPE_RE='^aws_(iam_|kms_|security_group|vpc_security_group_|default_security_group|s3_bucket_policy|s3_bucket_public_access_block|secretsmanager_|vpc_endpoint|apigatewayv2_|nat_gateway|eip|internet_gateway|route$|emr_security_configuration|s3vectors_vector_bucket_policy)'

ENV_NAME=""
STACK="runtime"
VAR_FILE=""
OUT=""
ACCEPTED=" "

log() { printf '[plan] %s\n' "$*"; }
step() { printf '==> STEP %s\n' "$*"; }
die() {
  local code="$1"
  shift
  printf '[plan] ERROR: %s\n' "$*" >&2
  exit "$code"
}

usage() {
  cat <<'USAGE'
Usage: plan.sh --env dev|staging|course [--stack runtime|storage] [--var-file PATH] [--out PATH]
               [--accept-destroy ADDRESS]...

  --env       environment (runtime: workspace and env/<env>.tfvars; storage: dev or staging)
  --stack     runtime (default) or storage
  --var-file  tfvars path, relative to the stack directory or absolute
              (default: runtime env/<env>.tfvars, storage local.secret.tfvars)
  --out       saved plan path (default: <stack dir>/<env>-<git sha 12>.tfplan, git-ignored)
  --accept-destroy ADDRESS
              exact resource address whose planned removal is expected (repeatable), e.g.
              'aws_neptune_cluster.this[0]'; any other stateful removal still fails
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --env) ENV_NAME="${2:-}"; shift 2 || die "$EXIT_USAGE" "--env needs a value" ;;
    --stack) STACK="${2:-}"; shift 2 || die "$EXIT_USAGE" "--stack needs a value" ;;
    --var-file) VAR_FILE="${2:-}"; shift 2 || die "$EXIT_USAGE" "--var-file needs a value" ;;
    --out) OUT="${2:-}"; shift 2 || die "$EXIT_USAGE" "--out needs a value" ;;
    --accept-destroy)
      [ -n "${2:-}" ] || die "$EXIT_USAGE" "--accept-destroy needs a resource address"
      ACCEPTED="$ACCEPTED$2 "
      shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "$EXIT_USAGE" "unknown argument: $1" ;;
  esac
done

case "$STACK" in
  runtime) case "$ENV_NAME" in dev|staging|course) ;; *) die "$EXIT_USAGE" "--env must be dev, staging or course for the runtime stack" ;; esac ;;
  storage) case "$ENV_NAME" in dev|staging) ;; *) die "$EXIT_USAGE" "--env must be dev or staging for the storage stack" ;; esac ;;
  *) die "$EXIT_USAGE" "--stack must be runtime or storage" ;;
esac

step "preflight"
command -v terraform >/dev/null 2>&1 || die "$EXIT_REFUSED" "terraform is not installed"
command -v jq >/dev/null 2>&1 || die "$EXIT_REFUSED" "jq is not installed"
REPO="$(git rev-parse --show-toplevel 2>/dev/null)" || die "$EXIT_REFUSED" "not inside the git repository"
SHA="$(git -C "$REPO" rev-parse HEAD)"
if [ -n "$(git -C "$REPO" status --porcelain)" ]; then
  git -C "$REPO" status --short >&2
  die "$EXIT_REFUSED" "the git tree is dirty; a plan must describe committed code so the reviewer can see it"
fi
DIR="$REPO/infra/terraform/$STACK"
[ -d "$DIR" ] || die "$EXIT_REFUSED" "stack directory missing: $DIR"

if [ -z "$VAR_FILE" ]; then
  if [ "$STACK" = "runtime" ]; then VAR_FILE="env/$ENV_NAME.tfvars"; else VAR_FILE="local.secret.tfvars"; fi
fi
case "$VAR_FILE" in /*) VAR_PATH="$VAR_FILE" ;; *) VAR_PATH="$DIR/$VAR_FILE" ;; esac
[ -f "$VAR_PATH" ] || die "$EXIT_REFUSED" "variables file not found: $VAR_FILE (copy the .tfvars.example and fill it in; it is git-ignored)"

[ -n "$OUT" ] || OUT="$DIR/$ENV_NAME-${SHA:0:12}.tfplan"
case "$OUT" in /*) ;; *) OUT="$PWD/$OUT" ;; esac
# <plan>.tfplan.log is git-ignored by the *.tfplan.* rule, so a plan run never dirties the tree.
LOG="$OUT.log"

# Runtime: one local state per environment through workspaces (selected by TF_WORKSPACE, so no
# file is changed to select it). Storage: its single default-workspace state.
if [ "$STACK" = "runtime" ]; then
  export TF_WORKSPACE="$ENV_NAME"
else
  unset TF_WORKSPACE || true
fi
export TF_IN_AUTOMATION=1
log "stack=$STACK env=$ENV_NAME commit=$SHA"
log "var-file=$VAR_FILE (contents not printed)"
log "plan file=$OUT"
log "plan log=$LOG"

step "fmt-check"
terraform -chdir="$DIR" fmt -check -recursive || die "$EXIT_TF_FAILED" "terraform fmt -check failed"

step "init"
terraform -chdir="$DIR" init -input=false -no-color || die "$EXIT_TF_FAILED" "terraform init failed"

step "validate"
terraform -chdir="$DIR" validate -no-color || die "$EXIT_TF_FAILED" "terraform validate failed"

step "plan"
# Full output to the terminal and to the log; pipefail keeps terraform's exit code.
set +e
terraform -chdir="$DIR" plan -input=false -no-color -lock-timeout=60s \
  -var-file="$VAR_PATH" -out="$OUT" 2>&1 | tee "$LOG"
rc=$?
set -e
[ "$rc" -eq 0 ] || die "$EXIT_TF_FAILED" "terraform plan failed (exit $rc); see $LOG"

step "summary"
JSON="$(mktemp)"
trap 'rm -f "$JSON"' EXIT
terraform -chdir="$DIR" show -json "$OUT" >"$JSON" || die "$EXIT_TF_FAILED" "terraform show -json failed"

count() { jq -r --arg a "$1" '[.resource_changes[]? | select(.change.actions == [$a])] | length' "$JSON"; }
adds="$(count create)"
changes="$(count update)"
deletes="$(count delete)"
replaces="$(jq -r '[.resource_changes[]? | select((.change.actions | index("delete")) and (.change.actions | index("create")))] | length' "$JSON")"
log "add=$adds change=$changes destroy=$deletes replace=$replaces"

log "---- destroys and replaces (address actions) ----"
jq -r '.resource_changes[]? | select(.change.actions | index("delete")) | "\(.address) \(.change.actions | join("+"))"' "$JSON" | sed 's/^/  /'

log "---- security-relevant changes (flag for the human) ----"
jq -r --arg re "$SECURITY_TYPE_RE" '.resource_changes[]? | select(.change.actions != ["no-op"] and .change.actions != ["read"]) | select(.type | test($re)) | "SECURITY \(.address) \(.change.actions | join("+"))"' "$JSON" | sed 's/^/  /'

refused=0
for t in $STATEFUL_TYPES; do
  hits="$(jq -r --arg t "$t" '.resource_changes[]? | select(.type == $t) | select(.change.actions | index("delete")) | .address' "$JSON")"
  for addr in $hits; do
    case "$ACCEPTED" in
      *" $addr "*) printf '  ACCEPTED-DESTROY %s (named with --accept-destroy)\n' "$addr" ;;
      *) printf '  STATEFUL-DESTROY %s\n' "$addr"; refused=1 ;;
    esac
  done
done

shasum -a 256 "$OUT" | sed 's/^/[plan] sha256 /'
log "commit=$SHA workspace=${TF_WORKSPACE:-default}"

if [ "$refused" -ne 0 ]; then
  die "$EXIT_REFUSED_CHANGE" "the plan destroys or replaces a stateful resource (listed above). Do not run it. Route to infra-engineer; a course teardown goes through infra/scripts/cleanup/cleanup.sh."
fi

log "NEXT: a human reviews $OUT and its log, compares the counts with the expected summary in the infra report, and runs the saved plan outside Claude Code."
