#!/usr/bin/env bash
# run-bounded-pipeline.sh -- the bounded Hadoop-then-Spark pipeline through the runtime stack's
# Step Functions state machine on the stack's tagged EMR cluster. Owner: infra-engineer.
# Non-interactive and idempotent. Bash 3.2 compatible.
#
# Modes (--mode, default plan):
#   plan    Read-only. Checks the clean tree, the Terraform outputs (state machine, EMR cluster,
#           queue), the cluster's state, tags, bounds and managed-scaling limits, prints the cost
#           settings and the exact execution input it would submit. Changes nothing.
#   verify  Read-only. Lists the latest executions of the state machine, the step states of the
#           newest one, and the queue and DLQ depths (attribute counts only; no message is
#           received, so nothing is hidden or consumed).
#   submit  HUMAN-ONLY. Starts one execution, which SUBMITS EMR STEPS. Its mode_gated_scripts
#           entry exists in .claude/hooks/agent-policy.json (submit human-only; hadoop-engineer
#           listed for plan and verify), pending human ratification, and a human runs submit
#           outside Claude Code. It is also REFUSED in code
#           today, before any call, until both blockers below are resolved:
#             1. no s3:// input mapping exists for the Hadoop driver (the reason
#                emr-hadoop-smoke.sh refuses submit; see that script's header);
#             2. no Spark entry point for EMR is named (SPARK_MAIN_CLASS below is empty; spark-
#                engineer owns it).
#           Enabling submit is a reviewed edit of SUBMIT_ENABLED, never a flag.
#
# Bounds: the Hadoop parameters are the same constants as emr-hadoop-smoke.sh; no flag changes
# them and no argument is passed through. The cluster must be tagged Project=scholarchain and
# Environment=<env> (the state machine role can only add steps to such clusters), must have
# auto-termination, and must not exceed MAX_CLUSTER_UNITS.
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition, 5 verification failed.

set -euo pipefail
export AWS_PAGER=""

readonly EXIT_USAGE=2
readonly EXIT_REFUSED=3
readonly EXIT_VERIFY=5

readonly SUBMIT_ENABLED=false

# ---- Bounded parameters (reviewed edits only; same values as emr-hadoop-smoke.sh) ----
readonly HADOOP_JAR_NAME="scholarchain-hadoop-0.1.0.jar"
readonly HADOOP_MAIN_CLASS="scholarchain.hadoop.pipeline.PipelineDriver"
readonly SMOKE_REDUCERS=2
readonly SMOKE_MAX_BLOCK_SIZE=10
readonly SMOKE_MAX_EXACT_GROUP_SIZE=50
readonly SMOKE_OVERSIZE_TEAM_THRESHOLD=20
readonly SMOKE_TEAM_EXPANSION_LIMIT=50
readonly SPARK_MAIN_CLASS=""
readonly MAX_CLUSTER_UNITS=6

ENV_NAME=""
MODE="plan"

log() { printf '[bounded-pipeline] %s\n' "$*"; }
step() { printf '==> STEP %s\n' "$*"; }
die() {
  local code="$1"
  shift
  printf '[bounded-pipeline] ERROR: %s\n' "$*" >&2
  exit "$code"
}

usage() {
  cat <<'USAGE'
Usage: run-bounded-pipeline.sh --env dev|staging|course [--mode plan|verify]

  plan    (default) read-only preflight and the execution input that would be used
  verify  read-only status of the latest executions and the notification queues
A third mode exists for a human only; see the header of this script.
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --env) ENV_NAME="${2:-}"; shift 2 || die "$EXIT_USAGE" "--env needs a value" ;;
    --mode) MODE="${2:-}"; shift 2 || die "$EXIT_USAGE" "--mode needs a value" ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "$EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$ENV_NAME" in dev|staging|course) ;; *) die "$EXIT_USAGE" "--env must be dev, staging or course" ;; esac
case "$MODE" in plan|verify|submit) ;; *) die "$EXIT_USAGE" "--mode must be plan or verify" ;; esac

if [ "$MODE" = "submit" ]; then
  [ "$SUBMIT_ENABLED" = "true" ] ||
    die "$EXIT_REFUSED" "submit is refused in code: no s3:// input mapping for the Hadoop driver and no EMR Spark entry point yet. Nothing was built, uploaded, or started."
  [ -n "$SPARK_MAIN_CLASS" ] || die "$EXIT_REFUSED" "SPARK_MAIN_CLASS is empty"
fi

step "preflight"
for tool in git terraform jq aws; do
  command -v "$tool" >/dev/null 2>&1 || die "$EXIT_REFUSED" "$tool is not installed"
done
REPO="$(git rev-parse --show-toplevel 2>/dev/null)" || die "$EXIT_REFUSED" "not inside the git repository"
SHA="$(git -C "$REPO" rev-parse HEAD)"
if [ -n "$(git -C "$REPO" status --porcelain)" ]; then
  git -C "$REPO" status --short >&2
  die "$EXIT_REFUSED" "the git tree is dirty; run IDs hash the commit, so only committed code may run"
fi
TF_DIR="$REPO/infra/terraform/runtime"
tfout() { TF_WORKSPACE="$ENV_NAME" terraform -chdir="$TF_DIR" output -raw "$1" 2>/dev/null; }

REGION="$(tfout region)" || die "$EXIT_REFUSED" "terraform output region is unavailable"
[ "$(tfout environment)" = "$ENV_NAME" ] || die "$EXIT_REFUSED" "workspace state is not for $ENV_NAME"
STATE_MACHINE="$(tfout pipeline_state_machine_arn || true)"
QUEUE_URL="$(tfout pipeline_queue_url || true)"
CLUSTER_ID="$(tfout emr_cluster_id || true)"
EMR_BUCKET="$(tfout emr_bucket_name || true)"
[ -n "$STATE_MACHINE" ] || die "$EXIT_REFUSED" "enable_pipeline_orchestration is off in the $ENV_NAME stack"
log "env=$ENV_NAME region=$REGION commit=$SHA"
log "state machine=${STATE_MACHINE##*:} cluster=${CLUSTER_ID:-none} bucket=${EMR_BUCKET:-none}"

EVIDENCE="${SCHOLARCHAIN_EVIDENCE_DIR:-${TMPDIR:-/tmp}}/scholarchain-pipeline-$ENV_NAME-$MODE-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$EVIDENCE"
log "evidence=$EVIDENCE"

aws sts get-caller-identity --region "$REGION" --output json >"$EVIDENCE/caller.json" ||
  die "$EXIT_REFUSED" "no usable AWS credentials in this environment"

check_cluster() {
  step "cluster"
  [ -n "$CLUSTER_ID" ] || die "$EXIT_REFUSED" "enable_emr is off in the $ENV_NAME stack; no cluster"
  aws emr describe-cluster --region "$REGION" --cluster-id "$CLUSTER_ID" --output json >"$EVIDENCE/cluster.json" ||
    die "$EXIT_REFUSED" "DescribeCluster failed"
  local state project envtag idle units
  state="$(jq -r '.Cluster.Status.State' "$EVIDENCE/cluster.json")"
  project="$(jq -r '.Cluster.Tags[]? | select(.Key == "Project") | .Value' "$EVIDENCE/cluster.json")"
  envtag="$(jq -r '.Cluster.Tags[]? | select(.Key == "Environment") | .Value' "$EVIDENCE/cluster.json")"
  log "cluster state=$state Project=$project Environment=$envtag"
  case "$state" in WAITING|RUNNING) ;; *) die "$EXIT_REFUSED" "cluster is $state, not WAITING or RUNNING" ;; esac
  [ "$project" = "scholarchain" ] && [ "$envtag" = "$ENV_NAME" ] || die "$EXIT_REFUSED" "cluster tags do not name scholarchain/$ENV_NAME"
  aws emr get-auto-termination-policy --region "$REGION" --cluster-id "$CLUSTER_ID" --output json >"$EVIDENCE/auto-termination.json" ||
    die "$EXIT_REFUSED" "cluster has no auto-termination policy"
  idle="$(jq -r '.AutoTerminationPolicy.IdleTimeout // empty' "$EVIDENCE/auto-termination.json")"
  [ -n "$idle" ] || die "$EXIT_REFUSED" "cluster has no auto-termination idle timeout"
  aws emr get-managed-scaling-policy --region "$REGION" --cluster-id "$CLUSTER_ID" --output json >"$EVIDENCE/scaling.json" ||
    die "$EXIT_REFUSED" "GetManagedScalingPolicy failed"
  units="$(jq -r '.ManagedScalingPolicy.ComputeLimits.MaximumCapacityUnits // empty' "$EVIDENCE/scaling.json")"
  [ -n "$units" ] && [ "$units" -le "$MAX_CLUSTER_UNITS" ] ||
    die "$EXIT_REFUSED" "managed scaling maximum ${units:-unset} exceeds $MAX_CLUSTER_UNITS units (expensive scale change: human decision)"
  log "---- cost-relevant settings ----"
  log "idle timeout=${idle}s max units=$units"
  jq -r '.Cluster.InstanceCollectionType as $t | "  instance collection=\($t)"' "$EVIDENCE/cluster.json"
}

execution_input() {
  local jar="s3://$EMR_BUCKET/jars/$SHA/$HADOOP_JAR_NAME"
  local out="s3://$EMR_BUCKET/pipeline/$ENV_NAME/$SHA"
  jq -n \
    --arg cluster "$CLUSTER_ID" --arg sha "$SHA" --arg label "bounded-$ENV_NAME-${SHA:0:12}" \
    --arg jar "$jar" --arg main "$HADOOP_MAIN_CLASS" --arg out "$out" \
    --arg reducers "$SMOKE_REDUCERS" --arg block "$SMOKE_MAX_BLOCK_SIZE" \
    --arg exact "$SMOKE_MAX_EXACT_GROUP_SIZE" --arg team "$SMOKE_OVERSIZE_TEAM_THRESHOLD" \
    --arg expand "$SMOKE_TEAM_EXPANSION_LIMIT" --arg spark "$SPARK_MAIN_CLASS" \
    '{
      clusterId: $cluster, gitSha: $sha, runLabel: $label,
      hadoop: {name: ("hadoop-" + $label), args: ["hadoop", "jar", $jar, $main,
        "--output-root", ($out + "/hadoop"), "--git-commit", $sha, "--git-dirty", "false",
        "--reducers", $reducers, "--max-block-size", $block, "--max-exact-group-size", $exact,
        "--oversize-team-threshold", $team, "--team-expansion-limit", $expand]},
      spark: {name: ("spark-" + $label), args: ["spark-submit", "--class", $spark, "<spark-jar: not defined yet>"]}
    }'
}

case "$MODE" in
  plan)
    check_cluster
    step "execution-input"
    execution_input | tee "$EVIDENCE/execution-input.json"
    log "Hadoop inputs: not listed. The driver's s3:// input mapping does not exist yet (see emr-hadoop-smoke.sh)."
    [ -n "$SPARK_MAIN_CLASS" ] || log "BLOCKED: no EMR Spark entry point (SPARK_MAIN_CLASS); spark-engineer names it."
    log "PLAN ONLY: nothing was uploaded or started."
    ;;
  verify)
    step "executions"
    aws stepfunctions list-executions --region "$REGION" --state-machine-arn "$STATE_MACHINE" --max-results 5 --output json >"$EVIDENCE/executions.json" ||
      die "$EXIT_VERIFY" "ListExecutions failed"
    jq -r '.executions[] | "  \(.name) \(.status) start=\(.startDate) stop=\(.stopDate // "-")"' "$EVIDENCE/executions.json"
    newest="$(jq -r '.executions[0].executionArn // empty' "$EVIDENCE/executions.json")"
    if [ -n "$newest" ]; then
      aws stepfunctions describe-execution --region "$REGION" --execution-arn "$newest" --output json >"$EVIDENCE/newest.json" ||
        die "$EXIT_VERIFY" "DescribeExecution failed"
      status="$(jq -r '.status' "$EVIDENCE/newest.json")"
      log "newest execution status=$status"
    else
      status="NONE"
      log "no execution found"
    fi
    step "queues"
    aws sqs get-queue-attributes --region "$REGION" --queue-url "$QUEUE_URL" \
      --attribute-names ApproximateNumberOfMessages RedrivePolicy --output json >"$EVIDENCE/queue.json" ||
      die "$EXIT_VERIFY" "GetQueueAttributes failed"
    jq -r '.Attributes | "  queue messages=\(.ApproximateNumberOfMessages)"' "$EVIDENCE/queue.json"
    dlq_arn="$(jq -r '.Attributes.RedrivePolicy | fromjson | .deadLetterTargetArn' "$EVIDENCE/queue.json")"
    dlq_url="$(aws sqs get-queue-url --region "$REGION" --queue-name "${dlq_arn##*:}" --query QueueUrl --output text)"
    dlq="$(aws sqs get-queue-attributes --region "$REGION" --queue-url "$dlq_url" --attribute-names ApproximateNumberOfMessages --query 'Attributes.ApproximateNumberOfMessages' --output text)"
    log "dlq messages=$dlq"
    [ "$dlq" = "0" ] || die "$EXIT_VERIFY" "the pipeline DLQ holds $dlq message(s)"
    case "$status" in
      SUCCEEDED|NONE) log "VERIFY OK status=$status" ;;
      RUNNING) log "VERIFY: execution still RUNNING" ;;
      *) die "$EXIT_VERIFY" "newest execution status is $status" ;;
    esac
    ;;
  submit)
    check_cluster
    step "submit"
    execution_input >"$EVIDENCE/execution-input.json"
    aws stepfunctions start-execution --region "$REGION" --state-machine-arn "$STATE_MACHINE" \
      --name "bounded-$ENV_NAME-${SHA:0:12}" --input "file://$EVIDENCE/execution-input.json" \
      --output json >"$EVIDENCE/start.json" || die "$EXIT_VERIFY" "StartExecution failed (an execution with this name may already exist: idempotent by name)"
    log "started $(jq -r '.executionArn' "$EVIDENCE/start.json"); follow with --mode verify"
    ;;
esac
