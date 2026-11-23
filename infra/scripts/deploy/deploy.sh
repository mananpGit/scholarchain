#!/usr/bin/env bash
# deploy.sh -- push the ScholarChain services image and roll the single ECS service to the
# Terraform-defined revision. Owner: infra-engineer. Run by deploy-engineer (dev, staging) or a
# human. Non-interactive and idempotent. Bash 3.2 compatible.
#
# It does NOT change infrastructure through Terraform. A human runs the reviewed Terraform plan
# that registers the task-definition revision (image tag = git SHA); this script only:
#   --phase push    build the image with `sbt dockerLocal` from a clean tree at HEAD, refuse it
#                   unless its labels say revision = HEAD SHA and git.dirty = false, tag that
#                   image ID with the full git SHA, push it to the stack's ECR repository (immutable tags; an
#                   existing tag is verified, never overwritten), wait for the scan-on-push result
#                   and refuse CRITICAL findings.
#   --phase roll    check that the Terraform-defined revision (terraform output task_definition_arn)
#                   runs <repo>:<HEAD SHA> and that the image exists, then UpdateService to that
#                   revision, wait for a stable service, and verify.
#   --phase verify  read-only: the service's primary deployment is that revision, rollout
#                   COMPLETED, 1 desired and 1 running task, and the running container's image
#                   digest equals the ECR digest of the SHA tag.
#
# Every step prints a greppable "==> STEP <name>" line. Evidence (JSON from the AWS calls) goes to
# $SCHOLARCHAIN_EVIDENCE_DIR (default: a new directory under $TMPDIR), outside the repository.
# Credentials come from the operator's environment (AWS_PROFILE); none are read or printed here.
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition, 4 deploy failed, 5 verification failed.

set -euo pipefail
export AWS_PAGER=""

readonly EXIT_USAGE=2
readonly EXIT_REFUSED=3
readonly EXIT_FAILED=4
readonly EXIT_VERIFY=5

# Image built by `sbt dockerLocal`. On a clean tree project/Packaging.scala tags it
# <LOCAL_IMAGE_NAME>:<version> and <LOCAL_IMAGE_NAME>:<full git SHA>, with the labels
# org.opencontainers.image.revision=<SHA> and scholarchain.git.dirty=false. The default local
# image is the SHA tag (set after HEAD is read), never the mutable :<version> tag. Whatever image
# is used, --local-image included, must carry both labels for HEAD or the push is refused.
readonly LOCAL_IMAGE_NAME="scholarchain-scholarchain-services"
readonly LABEL_REVISION="org.opencontainers.image.revision"
readonly LABEL_DIRTY="scholarchain.git.dirty"
readonly STABLE_WAIT_SECONDS=900

ENV_NAME=""
PHASE=""
LOCAL_IMAGE=""

log() { printf '[deploy] %s\n' "$*"; }
step() { printf '==> STEP %s\n' "$*"; }
die() {
  local code="$1"
  shift
  printf '[deploy] ERROR: %s\n' "$*" >&2
  [ -n "${EVIDENCE:-}" ] && printf '[deploy] evidence: %s\n' "$EVIDENCE" >&2
  exit "$code"
}

usage() {
  cat <<'USAGE'
Usage: deploy.sh --env dev|staging|course --phase push|roll|verify [--local-image NAME:TAG]

  push    build (sbt dockerLocal), check the image labels name HEAD and a clean tree,
          tag with the git SHA, push to ECR, check the scan
          (--local-image defaults to scholarchain-scholarchain-services:<HEAD SHA>; any
          image given must carry the same labels or the push is refused)
  roll    roll the service to the Terraform-defined revision and verify it
  verify  read-only check of the running revision and image digest
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --env) ENV_NAME="${2:-}"; shift 2 || die "$EXIT_USAGE" "--env needs a value" ;;
    --phase) PHASE="${2:-}"; shift 2 || die "$EXIT_USAGE" "--phase needs a value" ;;
    --local-image) LOCAL_IMAGE="${2:-}"; shift 2 || die "$EXIT_USAGE" "--local-image needs a value" ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "$EXIT_USAGE" "unknown argument: $1" ;;
  esac
done

case "$ENV_NAME" in dev|staging|course) ;; *) die "$EXIT_USAGE" "--env must be dev, staging or course" ;; esac
case "$PHASE" in push|roll|verify) ;; *) die "$EXIT_USAGE" "--phase must be push, roll or verify" ;; esac

# ------------------------------------------------------------------ preflight

step "preflight"
for tool in git terraform jq aws; do
  command -v "$tool" >/dev/null 2>&1 || die "$EXIT_REFUSED" "$tool is not installed"
done
REPO="$(git rev-parse --show-toplevel 2>/dev/null)" || die "$EXIT_REFUSED" "not inside the git repository"
SHA="$(git -C "$REPO" rev-parse HEAD)"
TF_DIR="$REPO/infra/terraform/runtime"
[ -n "$LOCAL_IMAGE" ] || LOCAL_IMAGE="$LOCAL_IMAGE_NAME:$SHA"

if [ "$PHASE" != "verify" ] && [ -n "$(git -C "$REPO" status --porcelain)" ]; then
  git -C "$REPO" status --short >&2
  die "$EXIT_REFUSED" "the git tree is dirty; images are tagged by commit, so only a clean tree may be built or rolled"
fi

EVIDENCE="${SCHOLARCHAIN_EVIDENCE_DIR:-${TMPDIR:-/tmp}}/scholarchain-deploy-$ENV_NAME-$PHASE-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$EVIDENCE"
log "env=$ENV_NAME phase=$PHASE commit=$SHA evidence=$EVIDENCE"

tfout() {
  TF_WORKSPACE="$ENV_NAME" terraform -chdir="$TF_DIR" output -raw "$1" 2>/dev/null
}

REGION="$(tfout region)" || die "$EXIT_REFUSED" "terraform output region is unavailable; has a human run the runtime stack for $ENV_NAME?"
OUT_ENV="$(tfout environment)" || die "$EXIT_REFUSED" "terraform output environment is unavailable"
[ "$OUT_ENV" = "$ENV_NAME" ] || die "$EXIT_REFUSED" "workspace state is for '$OUT_ENV', not '$ENV_NAME'"
REPO_URL="$(tfout ecr_repository_url)" || die "$EXIT_REFUSED" "terraform output ecr_repository_url is unavailable"
REPO_NAME="$(tfout ecr_repository_name)" || die "$EXIT_REFUSED" "terraform output ecr_repository_name is unavailable"
REGISTRY="${REPO_URL%%/*}"
log "region=$REGION repository=$REPO_NAME"

aws sts get-caller-identity --region "$REGION" --output json >"$EVIDENCE/caller.json" ||
  die "$EXIT_REFUSED" "no usable AWS credentials in this environment"

ecr_digest() {
  # $1 = tag; prints the digest or nothing
  aws ecr describe-images --region "$REGION" --repository-name "$REPO_NAME" \
    --image-ids "imageTag=$1" --query 'imageDetails[0].imageDigest' --output text 2>/dev/null || true
}

# ------------------------------------------------------------------ push

do_push() {
  step "build"
  command -v docker >/dev/null 2>&1 || die "$EXIT_REFUSED" "docker is not installed"
  command -v sbt >/dev/null 2>&1 || die "$EXIT_REFUSED" "sbt is not installed"
  local existing arch want
  existing="$(ecr_digest "$SHA")"
  if [ -n "$existing" ] && [ "$existing" != "None" ]; then
    log "tag $SHA already in ECR with digest $existing; immutable tags are never overwritten, skipping build and push"
    printf '%s\n' "$existing" >"$EVIDENCE/pushed-digest.txt"
    check_scan "$SHA"
    return 0
  fi
  (cd "$REPO" && sbt -Dsbt.server.autostart=false -batch dockerLocal) 2>&1 | tee "$EVIDENCE/sbt-dockerLocal.log" ||
    die "$EXIT_FAILED" "sbt dockerLocal failed; see $EVIDENCE/sbt-dockerLocal.log"
  docker image inspect "$LOCAL_IMAGE" >"$EVIDENCE/local-image.json" ||
    die "$EXIT_FAILED" "local image $LOCAL_IMAGE not found after the build (a dirty tree gets no SHA tag)"

  # Never retag an image that cannot prove it was built from HEAD on a clean tree. The check is
  # bound to the image ID read here, and that ID (not the mutable name) is what gets tagged.
  step "provenance-check"
  local image_id label_rev label_dirty
  image_id="$(jq -r '.[0].Id // empty' "$EVIDENCE/local-image.json")"
  label_rev="$(jq -r --arg k "$LABEL_REVISION" '.[0].Config.Labels[$k] // empty' "$EVIDENCE/local-image.json")"
  label_dirty="$(jq -r --arg k "$LABEL_DIRTY" '.[0].Config.Labels[$k] // empty' "$EVIDENCE/local-image.json")"
  jq --arg r "$LABEL_REVISION" --arg d "$LABEL_DIRTY" \
    '{image_id: .[0].Id, repo_tags: .[0].RepoTags, revision: .[0].Config.Labels[$r], dirty: .[0].Config.Labels[$d]}' \
    "$EVIDENCE/local-image.json" >"$EVIDENCE/provenance-check.json" || true
  log "local image=$LOCAL_IMAGE id=${image_id:-none} $LABEL_REVISION=${label_rev:-<missing>} $LABEL_DIRTY=${label_dirty:-<missing>} HEAD=$SHA"
  [ -n "$image_id" ] || die "$EXIT_REFUSED" "REFUSED: cannot read the image ID of $LOCAL_IMAGE; nothing tagged or pushed (see provenance-check.json)"
  [ "$label_rev" = "$SHA" ] ||
    die "$EXIT_REFUSED" "REFUSED: $LOCAL_IMAGE has $LABEL_REVISION='${label_rev:-<missing>}', not HEAD $SHA; it was not built from this commit on a clean tree. Nothing tagged or pushed (see provenance-check.json)"
  [ "$label_dirty" = "false" ] ||
    die "$EXIT_REFUSED" "REFUSED: $LOCAL_IMAGE has $LABEL_DIRTY='${label_dirty:-<missing>}', not 'false'. Nothing tagged or pushed (see provenance-check.json)"
  log "provenance OK: image $image_id was built from $SHA on a clean tree"

  step "architecture-check"
  arch="$(jq -r '.[0].Architecture' "$EVIDENCE/local-image.json")"
  want="$(tfout cpu_architecture || true)"
  log "image architecture=$arch task cpu_architecture=${want:-unknown}"
  case "$arch:$want" in
    amd64:X86_64|arm64:ARM64) ;;
    *) die "$EXIT_REFUSED" "image architecture $arch does not match the task definition's ${want:-unknown}; set cpu_architecture in the tfvars or build on a matching host" ;;
  esac

  step "push"
  docker tag "$image_id" "$REPO_URL:$SHA" || die "$EXIT_FAILED" "docker tag of $image_id failed"
  aws ecr get-login-password --region "$REGION" | docker login --username AWS --password-stdin "$REGISTRY" >/dev/null ||
    die "$EXIT_FAILED" "ECR login failed"
  docker push "$REPO_URL:$SHA" 2>&1 | tee "$EVIDENCE/docker-push.log" || die "$EXIT_FAILED" "docker push failed"
  existing="$(ecr_digest "$SHA")"
  [ -n "$existing" ] && [ "$existing" != "None" ] || die "$EXIT_VERIFY" "pushed tag $SHA not found in ECR"
  printf '%s\n' "$existing" >"$EVIDENCE/pushed-digest.txt"
  log "pushed $REPO_NAME:$SHA digest=$existing"
  check_scan "$SHA"
}

check_scan() {
  step "scan"
  aws ecr wait image-scan-complete --region "$REGION" --repository-name "$REPO_NAME" --image-id "imageTag=$1" ||
    die "$EXIT_FAILED" "scan-on-push did not complete for $1"
  aws ecr describe-image-scan-findings --region "$REGION" --repository-name "$REPO_NAME" \
    --image-id "imageTag=$1" --output json >"$EVIDENCE/scan-findings.json" ||
    die "$EXIT_FAILED" "could not read scan findings"
  jq -r '.imageScanFindings.findingSeverityCounts // {} | to_entries[] | "  \(.key)=\(.value)"' "$EVIDENCE/scan-findings.json"
  local critical
  critical="$(jq -r '.imageScanFindings.findingSeverityCounts.CRITICAL // 0' "$EVIDENCE/scan-findings.json")"
  [ "$critical" -eq 0 ] || die "$EXIT_REFUSED" "image $1 has $critical CRITICAL findings; not deployable (see scan-findings.json)"
}

# ------------------------------------------------------------------ roll and verify

load_service() {
  CLUSTER="$(tfout ecs_cluster_name)" || die "$EXIT_REFUSED" "terraform output ecs_cluster_name is unavailable"
  SERVICE="$(tfout ecs_service_name)" || die "$EXIT_REFUSED" "terraform output ecs_service_name is unavailable"
  [ -n "$SERVICE" ] || die "$EXIT_REFUSED" "the service is not enabled in the $ENV_NAME stack (enable_service = false)"
  TASKDEF="$(tfout task_definition_arn)" || die "$EXIT_REFUSED" "terraform output task_definition_arn is unavailable"
  [ -n "$TASKDEF" ] || die "$EXIT_REFUSED" "no Terraform-defined revision (image_tag is empty)"
  TAG="$(tfout image_tag)" || die "$EXIT_REFUSED" "terraform output image_tag is unavailable"
  log "cluster=$CLUSTER service=$SERVICE revision=${TASKDEF##*/} image_tag=$TAG"
}

do_roll() {
  load_service
  step "revision-check"
  [ "$TAG" = "$SHA" ] || die "$EXIT_REFUSED" "the Terraform-defined revision runs $TAG, but HEAD is $SHA; set image_tag to HEAD in a reviewed plan first"
  aws ecs describe-task-definition --region "$REGION" --task-definition "$TASKDEF" --output json >"$EVIDENCE/taskdef.json" ||
    die "$EXIT_REFUSED" "cannot describe $TASKDEF"
  local image digest
  image="$(jq -r '.taskDefinition.containerDefinitions[0].image' "$EVIDENCE/taskdef.json")"
  [ "$image" = "$REPO_URL:$SHA" ] || die "$EXIT_REFUSED" "revision image is $image, expected $REPO_URL:$SHA"
  digest="$(ecr_digest "$SHA")"
  [ -n "$digest" ] && [ "$digest" != "None" ] || die "$EXIT_REFUSED" "image $SHA is not in ECR; run --phase push first"

  step "roll"
  aws ecs update-service --region "$REGION" --cluster "$CLUSTER" --service "$SERVICE" \
    --task-definition "$TASKDEF" --disable-execute-command --output json >"$EVIDENCE/update-service.json" ||
    die "$EXIT_FAILED" "UpdateService failed"
  log "rolling to ${TASKDEF##*/}; waiting up to ${STABLE_WAIT_SECONDS}s for a stable service"

  step "wait-stable"
  local waited=0
  while :; do
    aws ecs describe-services --region "$REGION" --cluster "$CLUSTER" --services "$SERVICE" --output json >"$EVIDENCE/service.json" ||
      die "$EXIT_FAILED" "DescribeServices failed"
    local rollout
    rollout="$(jq -r '.services[0].deployments[] | select(.status == "PRIMARY") | .rolloutState' "$EVIDENCE/service.json")"
    log "rolloutState=$rollout waited=${waited}s"
    case "$rollout" in
      COMPLETED) break ;;
      FAILED)
        jq -r '.services[0].events[0:10][] | "  event: \(.message)"' "$EVIDENCE/service.json" >&2
        die "$EXIT_FAILED" "deployment FAILED (the circuit breaker rolls back to the previous revision); run smoke and record it" ;;
    esac
    [ "$waited" -lt "$STABLE_WAIT_SECONDS" ] || die "$EXIT_FAILED" "service not stable after ${STABLE_WAIT_SECONDS}s"
    sleep 15
    waited=$((waited + 15))
  done
  do_verify
}

do_verify() {
  [ -n "${SERVICE:-}" ] || load_service
  step "verify"
  aws ecs describe-services --region "$REGION" --cluster "$CLUSTER" --services "$SERVICE" --output json >"$EVIDENCE/service.json" ||
    die "$EXIT_VERIFY" "DescribeServices failed"
  local primary desired running rollout tasks expected_digest running_digest task_def
  primary="$(jq -r '.services[0].deployments[] | select(.status == "PRIMARY") | .taskDefinition' "$EVIDENCE/service.json")"
  rollout="$(jq -r '.services[0].deployments[] | select(.status == "PRIMARY") | .rolloutState' "$EVIDENCE/service.json")"
  desired="$(jq -r '.services[0].desiredCount' "$EVIDENCE/service.json")"
  running="$(jq -r '.services[0].runningCount' "$EVIDENCE/service.json")"
  log "primary=${primary##*/} rollout=$rollout desired=$desired running=$running"
  [ "$primary" = "$TASKDEF" ] || die "$EXIT_VERIFY" "primary deployment runs ${primary##*/}, expected the Terraform-defined ${TASKDEF##*/}"
  [ "$rollout" = "COMPLETED" ] || die "$EXIT_VERIFY" "rollout is $rollout, not COMPLETED"
  [ "$desired" = "1" ] && [ "$running" = "1" ] || die "$EXIT_VERIFY" "expected exactly 1 desired and 1 running task (single in-memory process)"
  # IAM cannot stop UpdateService from changing these (README, accepted residual F4).
  [ "$(jq -r '.services[0].deploymentConfiguration.maximumPercent' "$EVIDENCE/service.json")" = "100" ] ||
    die "$EXIT_VERIFY" "deployment maximumPercent is not 100; two tasks could run at once"

  tasks="$(aws ecs list-tasks --region "$REGION" --cluster "$CLUSTER" --service-name "$SERVICE" --desired-status RUNNING --query 'taskArns' --output text)" ||
    die "$EXIT_VERIFY" "ListTasks failed"
  # shellcheck disable=SC2086
  aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER" --tasks $tasks --output json >"$EVIDENCE/tasks.json" ||
    die "$EXIT_VERIFY" "DescribeTasks failed"
  task_def="$(jq -r '.tasks[0].taskDefinitionArn' "$EVIDENCE/tasks.json")"
  running_digest="$(jq -r '.tasks[0].containers[0].imageDigest' "$EVIDENCE/tasks.json")"
  expected_digest="$(ecr_digest "$TAG")"
  log "task revision=${task_def##*/} running digest=$running_digest ECR digest($TAG)=$expected_digest"
  [ "$task_def" = "$TASKDEF" ] || die "$EXIT_VERIFY" "running task uses ${task_def##*/}"
  [ "$running_digest" = "$expected_digest" ] || die "$EXIT_VERIFY" "running image digest differs from the ECR digest of tag $TAG"
  log "VERIFIED env=$ENV_NAME revision=${TASKDEF##*/} git_sha=$TAG digest=$running_digest"
  log "NEXT: infra/scripts/smoke/smoke-test.sh --env $ENV_NAME"
}

case "$PHASE" in
  push) do_push ;;
  roll) do_roll ;;
  verify) do_verify ;;
esac
log "evidence: $EVIDENCE"
