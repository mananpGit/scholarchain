#!/usr/bin/env bash
# rollback.sh -- roll the single ScholarChain ECS service back to an earlier, still ACTIVE
# task-definition revision of the same family, then verify it. Owner: infra-engineer. Run by
# deploy-engineer (planned) or incident-responder (declared incident) in dev or staging, or by a
# human. Non-interactive and idempotent (rolling to the revision already running only verifies).
# Bash 3.2 compatible.
#
# Revisions survive in ECS because the Terraform task definition uses skip_destroy, and the
# service ignores task_definition drift in Terraform, so this roll does not fight the next plan.
# After a rollback, a human sets image_tag in the env tfvars to the rolled-back SHA in a reviewed
# change, so the Terraform-defined revision and the running one agree again (the script prints
# the SHA to use).
#
# It changes nothing but the service's task definition. It never touches data, images, or
# Terraform state.
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition, 4 rollback failed, 5 verification failed.

set -euo pipefail
export AWS_PAGER=""

readonly EXIT_USAGE=2
readonly EXIT_REFUSED=3
readonly EXIT_FAILED=4
readonly EXIT_VERIFY=5
readonly STABLE_WAIT_SECONDS=900

ENV_NAME=""
TARGET_REVISION=""
PREVIOUS=0

log() { printf '[rollback] %s\n' "$*"; }
step() { printf '==> STEP %s\n' "$*"; }
die() {
  local code="$1"
  shift
  printf '[rollback] ERROR: %s\n' "$*" >&2
  [ -n "${EVIDENCE:-}" ] && printf '[rollback] evidence: %s\n' "$EVIDENCE" >&2
  exit "$code"
}

usage() {
  cat <<'USAGE'
Usage: rollback.sh --env dev|staging|course (--previous | --to-revision N)

  --previous        the newest ACTIVE revision older than the one the service runs now
  --to-revision N   an explicit revision number of the service's task-definition family
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --env) ENV_NAME="${2:-}"; shift 2 || die "$EXIT_USAGE" "--env needs a value" ;;
    --to-revision) TARGET_REVISION="${2:-}"; shift 2 || die "$EXIT_USAGE" "--to-revision needs a value" ;;
    --previous) PREVIOUS=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "$EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$ENV_NAME" in dev|staging|course) ;; *) die "$EXIT_USAGE" "--env must be dev, staging or course" ;; esac
if [ "$PREVIOUS" -eq 1 ] && [ -n "$TARGET_REVISION" ]; then die "$EXIT_USAGE" "give --previous or --to-revision, not both"; fi
if [ "$PREVIOUS" -eq 0 ] && [ -z "$TARGET_REVISION" ]; then die "$EXIT_USAGE" "give --previous or --to-revision N"; fi
if [ -n "$TARGET_REVISION" ]; then
  case "$TARGET_REVISION" in *[!0-9]*|'') die "$EXIT_USAGE" "--to-revision must be a positive integer" ;; esac
fi

step "preflight"
for tool in git terraform jq aws; do
  command -v "$tool" >/dev/null 2>&1 || die "$EXIT_REFUSED" "$tool is not installed"
done
REPO="$(git rev-parse --show-toplevel 2>/dev/null)" || die "$EXIT_REFUSED" "not inside the git repository"
TF_DIR="$REPO/infra/terraform/runtime"
tfout() { TF_WORKSPACE="$ENV_NAME" terraform -chdir="$TF_DIR" output -raw "$1" 2>/dev/null; }

REGION="$(tfout region)" || die "$EXIT_REFUSED" "terraform output region is unavailable"
[ "$(tfout environment)" = "$ENV_NAME" ] || die "$EXIT_REFUSED" "workspace state is not for $ENV_NAME"
CLUSTER="$(tfout ecs_cluster_name)" || die "$EXIT_REFUSED" "terraform output ecs_cluster_name is unavailable"
SERVICE="$(tfout ecs_service_name)" || die "$EXIT_REFUSED" "terraform output ecs_service_name is unavailable"
[ -n "$SERVICE" ] || die "$EXIT_REFUSED" "the service is not enabled in the $ENV_NAME stack"
FAMILY="$(tfout task_definition_family)" || die "$EXIT_REFUSED" "terraform output task_definition_family is unavailable"
REPO_NAME="$(tfout ecr_repository_name)" || die "$EXIT_REFUSED" "terraform output ecr_repository_name is unavailable"

EVIDENCE="${SCHOLARCHAIN_EVIDENCE_DIR:-${TMPDIR:-/tmp}}/scholarchain-rollback-$ENV_NAME-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$EVIDENCE"
log "env=$ENV_NAME cluster=$CLUSTER service=$SERVICE family=$FAMILY evidence=$EVIDENCE"

step "current"
aws ecs describe-services --region "$REGION" --cluster "$CLUSTER" --services "$SERVICE" --output json >"$EVIDENCE/service-before.json" ||
  die "$EXIT_FAILED" "DescribeServices failed"
CURRENT="$(jq -r '[.services[0].deployments[]? | select(.status == "PRIMARY") | .taskDefinition] | first // empty' "$EVIDENCE/service-before.json")"
if [ -z "$CURRENT" ]; then
  jq -r '.services[0].events[0:10][]? | "  event: \(.message)"' "$EVIDENCE/service-before.json" >&2 || true
  die "$EXIT_REFUSED" "service $SERVICE has no PRIMARY deployment (see service-before.json); cannot tell which revision runs now, so no rollback target can be chosen. Escalate to a human"
fi
CURRENT_REV="${CURRENT##*:}"
case "$CURRENT_REV" in
  *[!0-9]*|'') die "$EXIT_REFUSED" "cannot read a revision number from the PRIMARY deployment's task definition '$CURRENT'" ;;
esac
log "current primary revision=$FAMILY:$CURRENT_REV"

step "select-target"
aws ecs list-task-definitions --region "$REGION" --family-prefix "$FAMILY" --status ACTIVE --sort DESC --output json >"$EVIDENCE/revisions.json" ||
  die "$EXIT_FAILED" "ListTaskDefinitions failed"
jq -r '.taskDefinitionArns[] | "  active: \(. | split("/")[1])"' "$EVIDENCE/revisions.json"
if [ "$PREVIOUS" -eq 1 ]; then
  TARGET="$(jq -r --argjson cur "$CURRENT_REV" '[.taskDefinitionArns[] | select((split(":") | last | tonumber) < $cur)] | first // empty' "$EVIDENCE/revisions.json")"
  [ -n "$TARGET" ] || die "$EXIT_REFUSED" "no ACTIVE revision older than $CURRENT_REV"
else
  TARGET="$(jq -r --arg rev "$TARGET_REVISION" '[.taskDefinitionArns[] | select((split(":") | last) == $rev)] | first // empty' "$EVIDENCE/revisions.json")"
  [ -n "$TARGET" ] || die "$EXIT_REFUSED" "revision $TARGET_REVISION is not an ACTIVE revision of $FAMILY"
fi
# --family-prefix also matches longer family names; the deploy role may only roll to this exact
# family (IAM condition ecs:task-definition), so refuse anything else here first.
case "${TARGET##*/}" in
  "$FAMILY":*) ;;
  *) die "$EXIT_REFUSED" "target ${TARGET##*/} is not a revision of family $FAMILY" ;;
esac
log "target=${TARGET##*/}"

aws ecs describe-task-definition --region "$REGION" --task-definition "$TARGET" --output json >"$EVIDENCE/target-taskdef.json" ||
  die "$EXIT_REFUSED" "cannot describe ${TARGET##*/}"
IMAGE="$(jq -r '.taskDefinition.containerDefinitions[0].image' "$EVIDENCE/target-taskdef.json")"
TAG="${IMAGE##*:}"
DIGEST="$(aws ecr describe-images --region "$REGION" --repository-name "$REPO_NAME" --image-ids "imageTag=$TAG" \
  --query 'imageDetails[0].imageDigest' --output text 2>/dev/null || true)"
[ -n "$DIGEST" ] && [ "$DIGEST" != "None" ] || die "$EXIT_REFUSED" "image tag $TAG of ${TARGET##*/} is no longer in ECR (lifecycle keeps the 20 newest)"
log "target image tag (git SHA)=$TAG digest=$DIGEST"

if [ "$TARGET" != "$CURRENT" ]; then
  step "roll"
  aws ecs update-service --region "$REGION" --cluster "$CLUSTER" --service "$SERVICE" \
    --task-definition "$TARGET" --disable-execute-command --output json >"$EVIDENCE/update-service.json" || die "$EXIT_FAILED" "UpdateService failed"
else
  log "service already runs ${TARGET##*/}; verifying only"
fi

step "wait-stable"
waited=0
while :; do
  aws ecs describe-services --region "$REGION" --cluster "$CLUSTER" --services "$SERVICE" --output json >"$EVIDENCE/service-after.json" ||
    die "$EXIT_FAILED" "DescribeServices failed"
  rollout="$(jq -r '[.services[0].deployments[]? | select(.status == "PRIMARY") | .rolloutState] | first // empty' "$EVIDENCE/service-after.json")"
  log "rolloutState=${rollout:-<no PRIMARY deployment>} waited=${waited}s"
  case "$rollout" in
    COMPLETED) break ;;
    '')
      jq -r '.services[0].events[0:10][]? | "  event: \(.message)"' "$EVIDENCE/service-after.json" >&2 || true
      die "$EXIT_FAILED" "service $SERVICE has no PRIMARY deployment after the roll (see service-after.json); escalate to a human" ;;
    FAILED)
      jq -r '.services[0].events[0:10][]? | "  event: \(.message)"' "$EVIDENCE/service-after.json" >&2 || true
      die "$EXIT_FAILED" "rollback deployment FAILED; escalate to a human" ;;
  esac
  [ "$waited" -lt "$STABLE_WAIT_SECONDS" ] || die "$EXIT_FAILED" "service not stable after ${STABLE_WAIT_SECONDS}s"
  sleep 15
  waited=$((waited + 15))
done

step "verify"
PRIMARY="$(jq -r '[.services[0].deployments[]? | select(.status == "PRIMARY") | .taskDefinition] | first // empty' "$EVIDENCE/service-after.json")"
[ -n "$PRIMARY" ] || die "$EXIT_VERIFY" "service $SERVICE has no PRIMARY deployment (see service-after.json)"
RUNNING="$(jq -r '.services[0].runningCount' "$EVIDENCE/service-after.json")"
DESIRED="$(jq -r '.services[0].desiredCount' "$EVIDENCE/service-after.json")"
MAXPCT="$(jq -r '.services[0].deploymentConfiguration.maximumPercent' "$EVIDENCE/service-after.json")"
[ "$PRIMARY" = "$TARGET" ] || die "$EXIT_VERIFY" "primary is ${PRIMARY##*/}, expected ${TARGET##*/}"
# One process with in-memory state (README, accepted residual F4): IAM cannot stop UpdateService
# from changing these, so the scripts check them.
[ "$DESIRED" = "1" ] || die "$EXIT_VERIFY" "desired count is $DESIRED, expected 1"
[ "$MAXPCT" = "100" ] || die "$EXIT_VERIFY" "deployment maximumPercent is $MAXPCT, expected 100 (never two tasks)"
[ "$RUNNING" = "1" ] || die "$EXIT_VERIFY" "running count is $RUNNING, expected 1"
TASKS="$(aws ecs list-tasks --region "$REGION" --cluster "$CLUSTER" --service-name "$SERVICE" --desired-status RUNNING --query 'taskArns' --output text)" ||
  die "$EXIT_VERIFY" "ListTasks failed"
# shellcheck disable=SC2086
aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER" --tasks $TASKS --output json >"$EVIDENCE/tasks.json" ||
  die "$EXIT_VERIFY" "DescribeTasks failed"
RUN_DIGEST="$(jq -r '.tasks[0].containers[0].imageDigest' "$EVIDENCE/tasks.json")"
[ "$RUN_DIGEST" = "$DIGEST" ] || die "$EXIT_VERIFY" "running digest $RUN_DIGEST differs from $DIGEST"

log "ROLLED BACK env=$ENV_NAME from=$FAMILY:$CURRENT_REV to=${TARGET##*/} git_sha=$TAG digest=$DIGEST"
log "NEXT: infra/scripts/smoke/smoke-test.sh --env $ENV_NAME; then a reviewed tfvars change sets image_tag = $TAG"
