#!/usr/bin/env bash
# cleanup.sh -- course-environment cleanup. HUMAN-ONLY. Owner: infra-engineer.
# No agent may run it: no agent's fence allows infra/scripts/cleanup/. Non-interactive.
# Bash 3.2 compatible.
#
# It never deletes anything itself. Destruction goes through Terraform, run by a human:
#   --mode list          (default) read-only: list every resource the runtime stack of the env
#                        manages (from state), every AWS resource tagged for the env, the cost
#                        gates still on, and leftovers Terraform does not track.
#   --mode plan-destroy  requires --confirm-course-cleanup and environment course with
#                        cleanup_mode = true already in effect. Lists the resources first, then
#                        writes a saved destroy plan (terraform plan -destroy -out=...) and prints
#                        it in full. A human reviews that plan and runs it outside Claude Code.
# dev and staging are persistent: this script refuses plan-destroy for them, and their
# deletion protection stays on.
#
# The storage stack and the neptune-burst stack are NOT part of this cleanup; they have their own
# human checklists in this directory (storage-teardown-checklist.md,
# neptune-burst-destroy-checklist.md). The A5 test index and the inline policies this stack put
# on the storage roles ARE runtime-stack resources and appear in the plan.
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition, 5 terraform or AWS listing failed.

set -euo pipefail
export AWS_PAGER=""

readonly EXIT_USAGE=2
readonly EXIT_REFUSED=3
readonly EXIT_FAILED=5

ENV_NAME=""
MODE="list"
CONFIRM=0
VAR_FILE=""

log() { printf '[cleanup] %s\n' "$*"; }
step() { printf '==> STEP %s\n' "$*"; }
die() {
  local code="$1"
  shift
  printf '[cleanup] ERROR: %s\n' "$*" >&2
  exit "$code"
}

usage() {
  cat <<'USAGE'
Usage: cleanup.sh --env dev|staging|course [--mode list|plan-destroy] [--confirm-course-cleanup] [--var-file PATH]

  list          (default) read-only inventory of what the env's runtime stack manages and what is tagged for it
  plan-destroy  course only, with --confirm-course-cleanup: inventory, then a saved destroy plan for human review
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --env) ENV_NAME="${2:-}"; shift 2 || die "$EXIT_USAGE" "--env needs a value" ;;
    --mode) MODE="${2:-}"; shift 2 || die "$EXIT_USAGE" "--mode needs a value" ;;
    --confirm-course-cleanup) CONFIRM=1; shift ;;
    --var-file) VAR_FILE="${2:-}"; shift 2 || die "$EXIT_USAGE" "--var-file needs a value" ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "$EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$ENV_NAME" in dev|staging|course) ;; *) die "$EXIT_USAGE" "--env must be dev, staging or course" ;; esac
case "$MODE" in list|plan-destroy) ;; *) die "$EXIT_USAGE" "--mode must be list or plan-destroy" ;; esac
if [ "$MODE" = "plan-destroy" ]; then
  [ "$ENV_NAME" = "course" ] || die "$EXIT_REFUSED" "plan-destroy is for the course env only; dev and staging are persistent"
  [ "$CONFIRM" -eq 1 ] || die "$EXIT_REFUSED" "plan-destroy needs the explicit flag --confirm-course-cleanup"
fi

step "preflight"
for tool in git terraform jq aws; do
  command -v "$tool" >/dev/null 2>&1 || die "$EXIT_REFUSED" "$tool is not installed"
done
REPO="$(git rev-parse --show-toplevel 2>/dev/null)" || die "$EXIT_REFUSED" "not inside the git repository"
SHA="$(git -C "$REPO" rev-parse HEAD)"
TF_DIR="$REPO/infra/terraform/runtime"
export TF_WORKSPACE="$ENV_NAME"
export TF_IN_AUTOMATION=1
tfout() { terraform -chdir="$TF_DIR" output -raw "$1" 2>/dev/null; }

REGION="$(tfout region)" || die "$EXIT_REFUSED" "terraform output region is unavailable for workspace $ENV_NAME"
[ "$(tfout environment)" = "$ENV_NAME" ] || die "$EXIT_REFUSED" "workspace state is not for $ENV_NAME"
log "env=$ENV_NAME mode=$MODE region=$REGION commit=$SHA"

step "inventory-terraform"
# Addresses only (`state list` prints no attribute values).
terraform -chdir="$TF_DIR" state list | sed 's/^/  managed: /' || die "$EXIT_FAILED" "terraform state list failed"
log "managed resources: $(terraform -chdir="$TF_DIR" state list | wc -l | tr -d ' ')"

step "inventory-cost-gates"
terraform -chdir="$TF_DIR" output -json cost_gates | jq -r 'to_entries[] | "  gate \(.key)=\(.value)"'
log "cleanup_mode=$(tfout cleanup_mode)"

step "inventory-tagged"
# Everything tagged Project=scholarchain, Environment=<env>, in this region, from any stack.
# shellcheck disable=SC2016 # backticks are a JMESPath literal, not a shell expansion
aws resourcegroupstaggingapi get-resources --region "$REGION" \
  --tag-filters "Key=Project,Values=scholarchain" "Key=Environment,Values=$ENV_NAME" \
  --query 'ResourceTagMappingList[].[ResourceARN, Tags[?Key==`Stack`].Value | [0]]' --output text |
  sed 's/^/  tagged: /' || die "$EXIT_FAILED" "tag listing failed"

step "inventory-untracked"
# Resources ECS, EMR and API Gateway create on their own, which Terraform state does not list.
aws ec2 describe-network-interfaces --region "$REGION" \
  --filters "Name=vpc-id,Values=$(tfout vpc_id || echo none)" \
  --query 'NetworkInterfaces[].[NetworkInterfaceId, InterfaceType, Description]' --output text 2>/dev/null |
  sed 's/^/  eni: /' || true
aws ec2 describe-addresses --region "$REGION" --query 'Addresses[?AssociationId==null].[AllocationId, PublicIp]' --output text |
  sed 's/^/  unassociated-eip: /' || true
aws emr list-clusters --region "$REGION" --active --query 'Clusters[].[Id, Name, Status.State]' --output text |
  sed 's/^/  active-emr: /' || true

if [ "$MODE" = "list" ]; then
  log "LIST ONLY: nothing was changed. For the course env, set cleanup_mode = true in a reviewed change, then run --mode plan-destroy --confirm-course-cleanup."
  exit 0
fi

step "precondition-cleanup-mode"
[ "$(tfout cleanup_mode)" = "true" ] ||
  die "$EXIT_REFUSED" "cleanup_mode is not in effect in the course state. First a reviewed plan with cleanup_mode = true (in-place: deletion protection off, force-delete on the EMR bucket and ECR repository, secret recovery window 0) is run by a human."

[ -n "$VAR_FILE" ] || VAR_FILE="env/$ENV_NAME.tfvars"
case "$VAR_FILE" in /*) VAR_PATH="$VAR_FILE" ;; *) VAR_PATH="$TF_DIR/$VAR_FILE" ;; esac
[ -f "$VAR_PATH" ] || die "$EXIT_REFUSED" "variables file not found: $VAR_FILE"

OUT="$TF_DIR/course-cleanup-${SHA:0:12}.tfplan"
LOG="$OUT.log" # git-ignored by the *.tfplan.* rule

step "plan-destroy"
set +e
terraform -chdir="$TF_DIR" plan -destroy -input=false -no-color -lock-timeout=60s \
  -var-file="$VAR_PATH" -out="$OUT" 2>&1 | tee "$LOG"
rc=$?
set -e
[ "$rc" -eq 0 ] || die "$EXIT_FAILED" "terraform plan -destroy failed (exit $rc); see $LOG"

step "plan-destroy-summary"
JSON="$(mktemp)"
trap 'rm -f "$JSON"' EXIT
terraform -chdir="$TF_DIR" show -json "$OUT" >"$JSON" || die "$EXIT_FAILED" "terraform show -json failed"
jq -r '.resource_changes[]? | select(.change.actions | index("delete")) | "  will-delete: \(.address)"' "$JSON"
jq -r '"[cleanup] deletes=\([.resource_changes[]? | select(.change.actions | index("delete"))] | length) others=\([.resource_changes[]? | select((.change.actions | index("delete")) | not) | select(.change.actions != ["no-op"])] | length)"' "$JSON"
if jq -e '[.resource_changes[]? | select(.change.actions | index("delete")) | select(.type == "aws_iam_role" and ((.change.before.name // "") | test("-storage-")))] | length > 0' "$JSON" >/dev/null; then
  die "$EXIT_REFUSED" "the plan would delete a storage-stack role; wrong state or directory. Stop."
fi
shasum -a 256 "$OUT" | sed 's/^/[cleanup] sha256 /'
log "Saved course cleanup plan: $OUT (log $LOG). A human reviews it (expect only runtime-stack resources of the course env, nothing from the storage or neptune-burst stacks) and runs it outside Claude Code, then repeats --mode list to confirm nothing is left."
