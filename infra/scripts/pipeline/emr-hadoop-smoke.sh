#!/usr/bin/env bash
# emr-hadoop-smoke.sh -- bounded smoke run of the ScholarChain Hadoop pipeline on an existing EMR
# cluster. Owner: infra-engineer. Non-interactive and idempotent. Bash 3.2 compatible (macOS default).
#
# Modes (--mode, default plan):
#   plan    Local checks, read-only AWS preflight (skipped with --offline, samples input only), and a
#           printout of the cost settings and the step. Writes nothing to AWS. Builds nothing.
#   submit  REFUSED FOR NOW, before any build, upload, or step (see "Before any EMR run"). Once enabled:
#           plan, then build the assembly, upload inputs/manifest/jar create-only, add one step to the
#           cluster, wait for it, and verify the artifacts. Always human-only: the agent fence refuses
#           this mode for every agent, and a human runs it outside Claude Code.
#   verify  Read-only check of the artifacts of a run with this commit, these parameters, these inputs.
#           No EMR run can exist yet, so today it can only report that no chain report was found (exit 5).
#
# Before any EMR run, all of these must be true (human decisions; see modules/hadoop/README.md, "Open
# before a full-dump EMR run", and refuse_submit_until_s3_mapping_exists below):
#   1. A rule maps s3:// objects to manifest entries. The driver verifies every input against manifest
#      checksums before any job, and today refuses an s3:// input and an s3:// manifest
#      (InputVerification.scala). This is why submit is refused: the step could not pass that check.
#   2. A full-file scan for nested key and mdate attributes has been done (the P01 and P02 scan).
#   3. The human has decided about downloading the full dump.
#   4. The follow-up Terraform exists and a human has applied it (see "Assumed" below).
# --unverified-inputs is not a way around 1. The human has not accepted an unverified route for EMR, and
# it would file samples under the full snapshot ID. This script never passes it, and no flag can.
# The README's other open item, one mapper for a whole gzip dump, concerns a full-dump run, which this
# script's byte caps and gzip refusal already rule out.
#
# What keeps it bounded, by construction:
#   - The job parameters below are constants. No flag changes them and no argument is passed through
#     to the driver, so --allow-truncated-gzip, --input, and --git-dirty cannot be supplied.
#   - Inputs are the committed samples, or a name in ALLOWLISTED_INPUT_NAMES (a reviewed, committed
#     edit), which resolves to a fixed key prefix. No flag accepts an S3 URI for input. Byte and object
#     caps apply to both, compressed inputs are refused so the byte caps mean what they say, and the
#     driver gets the listed objects rather than a prefix that could grow after the check.
#   - Cluster creation, resize, and termination are not here. The step uses ActionOnFailure=CONTINUE
#     (never a terminating action), a cluster that would auto-terminate is refused, and a cluster over
#     MAX_CLUSTER_INSTANCES is refused. Any scale change is a human escalation (docs/agents.md section 4).
#
# Why these limits (local evidence, modules/hadoop/target/bounded-run/*/counters-run1.tsv):
#   - samples, default parameters: largest blocking group 8, largest team 10, largest exact group 6,
#     856 keyed pairs, 272 match candidates, 526 co-author pairs. The limits below sit just above those
#     values, so the samples should not hit an oversize path.
#   - raw 32 MiB gzip DBLP prefix at block size 50: 11,891,763 keyed pairs and 8,694,638 candidates. So
#     that prefix is not an allowed input: gzip is refused and the byte cap is far below its size.
#   - Blocks are not the only quadratic path. A team of n gives n(n-1)/2 pairs in J08, and the driver's
#     default --team-expansion-limit of 5000 allows 12,497,500 pairs from one team. It is capped here.
#
# Why a dirty tree is refused in every mode: run IDs hash the commit, not the code, so on a dirty tree
# the commit does not name the code that ran. The driver records that and refuses to reuse output, but
# such output is still not valid EMR evidence. This script always passes --git-dirty false and has no
# path that passes true.
#
# Why the output root contains an input fingerprint: one root then holds one chain report, which is what
# verify expects. Separately, the driver hashes each input's checksum into configHash, so a changed file
# gets a new run ID. Samples are uploaded under a content-addressed key, and uploads are create-only
# (If-None-Match: *).
#
# This script never deletes or overwrites S3 objects. A failed step can leave a job directory with no
# _provenance.json, and one whose files disagree with its sidecar. The driver refuses either on any rerun.
# This script reports the first kind and stops. Removing them is a human decision. The driver itself
# removes its own working directories (enrichment-pending, _consolidate) inside an unfinished job, and
# verify treats any left in a finished one as a failure.
#
# Assumed (now defined, gated off, in infra/terraform/runtime: enable_emr, create_emr_bucket): an emr-7.x
# cluster tagged Project=scholarchain, Environment=<env>, ManagedBy=terraform; a bucket tagged Project and
# Environment with default SSE-KMS; an instance profile that can read the bucket, use its key, and write
# and delete only under smoke/<env>/hadoop/ (the output root and the driver's working directories). This
# script's uploads (smoke/<env>/artifacts/, manifests/, inputs/) are read-only for nodes: the node role
# does not grant writes there and the bucket policy denies them, and existing uploads are checked by S3
# SHA-256 checksums, not user metadata (security-relevant: needs human approval). Credentials
# agents can reach must not allow elasticmapreduce:AddJobFlowSteps, elasticmapreduce:RunJobFlow, or S3
# delete. Credentials come from the operator's environment (AWS_PROFILE and so on), never from here.
#
# Exit codes: 0 success, 2 usage, 3 refused precondition, 4 step failed, 5 verification failed,
# 6 timed out waiting (the step keeps running).

set -euo pipefail

export AWS_PAGER=""

readonly EXIT_USAGE=2
readonly EXIT_REFUSED=3
readonly EXIT_STEP_FAILED=4
readonly EXIT_VERIFY_FAILED=5
readonly EXIT_TIMEOUT=6

# ---- Bounded job parameters. Changing any of these is a reviewed edit, not a flag. ----------------
readonly SMOKE_REDUCERS=2
readonly SMOKE_MAX_BLOCK_SIZE=10
readonly SMOKE_MAX_EXACT_GROUP_SIZE=50
readonly SMOKE_OVERSIZE_TEAM_THRESHOLD=20
readonly SMOKE_TEAM_EXPANSION_LIMIT=50

# ---- Input and cluster caps ------------------------------------------------------------------------
readonly MAX_INPUT_BYTES_PER_DATASET=2097152
readonly MAX_INPUT_BYTES_TOTAL=8388608
readonly MAX_INPUT_OBJECTS=20
readonly MAX_CLUSTER_INSTANCES=5
readonly DEFAULT_TIMEOUT_MINUTES=60
readonly MAX_TIMEOUT_MINUTES=180
readonly POLL_SECONDS=30
readonly MAX_POLL_ERRORS=5

# Names allowed for --allowlisted-input, space separated. Each resolves to
# s3://<bucket>/smoke/allowlisted-inputs/<name>/<dataset>/<file>. Empty until one is reviewed.
readonly ALLOWLISTED_INPUT_NAMES=""

readonly DATASETS="dblp openalex crossref opencitations ror"
readonly JAR_NAME="scholarchain-hadoop-0.1.0.jar"
readonly MAIN_CLASS="scholarchain.hadoop.pipeline.PipelineDriver"

# Same dataset-to-file mapping as LocalBoundedRun's samples mode.
readonly SAMPLE_FILES='dblp|dblp/dblp-sample.xml
dblp|synthetic/dblp-edge-cases.xml
openalex|openalex/openalex-works-sample.jsonl
openalex|synthetic/openalex-edge-cases.jsonl
crossref|crossref/crossref-works-sample.jsonl
opencitations|opencitations/opencitations-references-sample.jsonl
ror|ror/ror-organizations-sample.jsonl'

ENV_NAME=""
CLUSTER_ID=""
BUCKET=""
REGION=""
MODE="plan"
OFFLINE=0
ALLOWLISTED_INPUT=""
TIMEOUT_MINUTES="$DEFAULT_TIMEOUT_MINUTES"
WORK=""

log() { printf '[emr-hadoop-smoke] %s\n' "$*"; }

die() {
  local code="$1"
  shift
  printf '[emr-hadoop-smoke] ERROR: %s\n' "$*" >&2
  exit "$code"
}

usage() {
  cat <<'USAGE'
Usage: emr-hadoop-smoke.sh --env dev|staging --bucket <name> --region <region> [options]

Required for --mode plan and --mode submit, unless --offline:
  --cluster-id j-XXXXXXXX     existing cluster; it is never created, resized, or terminated

Options:
  --mode plan|submit|verify   default plan; only submit writes to AWS
                              submit is refused for now: no s3:// input mapping exists yet
  --offline                   plan only, samples only: no AWS calls at all
  --allowlisted-input <name>  use a name in ALLOWLISTED_INPUT_NAMES instead of the committed samples
  --timeout-minutes <n>       how long submit waits for the step (default 60, at most 180)
  -h, --help                  this text

Job parameters are fixed in this script. Production is refused: a human runs production.
USAGE
}

# SUBMIT GATE. To enable submit, delete this function and its one call in main, and nothing else. Delete
# it only when all of these are true:
#   1. The manifest has a rule mapping s3:// objects to its entries, and InputVerification accepts an
#      s3:// manifest and s3:// inputs under that rule, with --unverified-inputs absent.
#   2. The keys this script uploads to (prepare_manifest, prepare_sample_inputs) satisfy that rule, so
#      each sample resolves to its entry and is filed under its -sample-<count> label.
#   3. The full-file scan for nested key and mdate attributes is done, and the human has decided about
#      downloading the full dump.
#   4. The EMR cluster, bucket, and roles exist in Terraform, and a human has applied them.
# Removing it does not make submit available to agents: the agent fence keeps it human-only.
refuse_submit_until_s3_mapping_exists() {
  [ "$MODE" = "submit" ] || return 0
  die "$EXIT_REFUSED" "--mode submit is refused: no s3:// input mapping exists yet. The driver checks every input against the manifest before any job, and no rule maps an s3:// object to a manifest entry, so it would refuse this step. --unverified-inputs is not an accepted route for EMR. Nothing was built, uploaded, or submitted."
}

parse_args() {
  while [ $# -gt 0 ]; do
    case "$1" in
      -h | --help)
        usage
        exit 0
        ;;
      --offline)
        OFFLINE=1
        shift
        ;;
      --env | --cluster-id | --bucket | --region | --mode | --allowlisted-input | --timeout-minutes)
        [ $# -ge 2 ] || die "$EXIT_USAGE" "$1 needs a value"
        case "$1" in
          --env) ENV_NAME="$2" ;;
          --cluster-id) CLUSTER_ID="$2" ;;
          --bucket) BUCKET="$2" ;;
          --region) REGION="$2" ;;
          --mode) MODE="$2" ;;
          --allowlisted-input) ALLOWLISTED_INPUT="$2" ;;
          --timeout-minutes) TIMEOUT_MINUTES="$2" ;;
        esac
        shift 2
        ;;
      *)
        usage >&2
        die "$EXIT_USAGE" "unknown argument '$1' (job parameters and inputs are not configurable)"
        ;;
    esac
  done
}

validate_args() {
  case "$ENV_NAME" in
    dev | staging) ;;
    "") die "$EXIT_USAGE" "--env is required (dev or staging)" ;;
    *) die "$EXIT_USAGE" "--env '$ENV_NAME' refused: only dev and staging are approved; a human runs production" ;;
  esac
  case "$MODE" in
    plan | submit | verify) ;;
    *) die "$EXIT_USAGE" "--mode must be plan, submit, or verify, was '$MODE'" ;;
  esac
  local bucket_re='^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$'
  [[ "$BUCKET" =~ $bucket_re ]] || die "$EXIT_USAGE" "--bucket must be a bucket name, not a URI, was '$BUCKET'"
  local region_re='^[a-z]{2}(-[a-z]+)+-[0-9]+$'
  [[ "$REGION" =~ $region_re ]] || die "$EXIT_USAGE" "--region is required and must look like us-east-1, was '$REGION'"
  local minutes_re='^[1-9][0-9]*$'
  [[ "$TIMEOUT_MINUTES" =~ $minutes_re ]] || die "$EXIT_USAGE" "--timeout-minutes must be a positive integer"
  [ "$TIMEOUT_MINUTES" -le "$MAX_TIMEOUT_MINUTES" ] ||
    die "$EXIT_USAGE" "--timeout-minutes is capped at $MAX_TIMEOUT_MINUTES"
  if [ "$OFFLINE" -eq 1 ]; then
    [ "$MODE" = "plan" ] || die "$EXIT_USAGE" "--offline only applies to --mode plan"
    [ -z "$ALLOWLISTED_INPUT" ] || die "$EXIT_USAGE" "--offline cannot list an allowlisted input"
  fi
  if [ "$MODE" != "verify" ] && [ "$OFFLINE" -eq 0 ]; then
    local cluster_re='^j-[A-Z0-9]{8,20}$'
    [[ "$CLUSTER_ID" =~ $cluster_re ]] || die "$EXIT_USAGE" "--cluster-id must look like j-XXXXXXXX, was '$CLUSTER_ID'"
  fi
  return 0
}

require_tools() {
  local tool
  for tool in git jq awk; do
    command -v "$tool" >/dev/null 2>&1 || die "$EXIT_REFUSED" "required tool not found: $tool"
  done
  if [ "$OFFLINE" -eq 0 ]; then
    command -v aws >/dev/null 2>&1 || die "$EXIT_REFUSED" "required tool not found: the AWS CLI"
  fi
  if [ "$MODE" = "submit" ]; then
    for tool in sbt unzip openssl; do
      command -v "$tool" >/dev/null 2>&1 || die "$EXIT_REFUSED" "required tool not found: $tool"
    done
  fi
  if ! command -v sha256sum >/dev/null 2>&1 && ! command -v shasum >/dev/null 2>&1; then
    die "$EXIT_REFUSED" "required tool not found: sha256sum or shasum"
  fi
}

sha256_stdin() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum | awk '{print $1}'
  else
    shasum -a 256 | awk '{print $1}'
  fi
}

sha256_file() { sha256_stdin <"$1"; }

# Base64 of the raw SHA-256 digest: the form S3 uses for ChecksumSHA256 (x-amz-checksum-sha256).
sha256_b64_file() { openssl dgst -sha256 -binary <"$1" | openssl base64 -A; }

byte_size() { wc -c <"$1" | tr -d ' '; }

# ---- Local preconditions ---------------------------------------------------------------------------

check_clean_tree() {
  local status
  status="$(git -C "$REPO_ROOT" status --porcelain --untracked-files=normal)"
  if [ -n "$status" ]; then
    printf '%s\n' "$status" | head -20 >&2
    die "$EXIT_REFUSED" "the git tree is dirty (first 20 entries above). Commit first: run IDs do not hash code content, so EMR runs need a tree that matches the commit"
  fi
}

resolve_commit() {
  COMMIT="$(git -C "$REPO_ROOT" rev-parse HEAD)"
  local commit_re='^[0-9a-f]{40}$'
  [[ "$COMMIT" =~ $commit_re ]] || die "$EXIT_REFUSED" "HEAD is not a 40-hex commit: '$COMMIT'"
}

prepare_manifest() {
  MANIFEST_FILE="$REPO_ROOT/datasets/dataset-manifest.yaml"
  [ -f "$MANIFEST_FILE" ] || die "$EXIT_REFUSED" "manifest not found: $MANIFEST_FILE"
  MANIFEST_SHA="$(sha256_file "$MANIFEST_FILE")"
  MANIFEST_KEY="smoke/$ENV_NAME/manifests/sha256=$MANIFEST_SHA/dataset-manifest.yaml"
  MANIFEST_URI="s3://$BUCKET/$MANIFEST_KEY"
}

# inputs.tsv: dataset, uri, size in bytes, local path ("-" when the object is already in S3).
prepare_sample_inputs() {
  local samples="$REPO_ROOT/datasets/samples" sums="$REPO_ROOT/datasets/samples/SHA256SUMS"
  local ds rel file sha expected size listing="$WORK/sample-fingerprint.txt"
  [ -f "$sums" ] || die "$EXIT_REFUSED" "missing $sums"
  : >"$listing"
  while IFS='|' read -r ds rel; do
    file="$samples/$rel"
    [ -f "$file" ] || die "$EXIT_REFUSED" "sample not found: $file"
    git -C "$REPO_ROOT" ls-files --error-unmatch -- "datasets/samples/$rel" >/dev/null 2>&1 ||
      die "$EXIT_REFUSED" "sample is not committed: datasets/samples/$rel"
    sha="$(sha256_file "$file")"
    expected="$(awk -v p="$rel" '$2 == p {print $1}' "$sums")"
    [ "$sha" = "$expected" ] || die "$EXIT_REFUSED" "sample checksum differs from SHA256SUMS: $rel"
    printf '%s  %s\n' "$sha" "$rel" >>"$listing"
  done <<<"$SAMPLE_FILES"
  INPUT_FINGERPRINT="$(LC_ALL=C sort "$listing" | sha256_stdin)"
  INPUT_DESCRIPTION="committed samples (datasets/samples)"
  INPUT_KIND="samples"
  : >"$WORK/inputs.tsv"
  while IFS='|' read -r ds rel; do
    file="$samples/$rel"
    size="$(byte_size "$file")"
    printf '%s\ts3://%s/smoke/%s/inputs/samples/sha256=%s/%s\t%s\t%s\n' \
      "$ds" "$BUCKET" "$ENV_NAME" "$INPUT_FINGERPRINT" "$rel" "$size" "$file" >>"$WORK/inputs.tsv"
  done <<<"$SAMPLE_FILES"
}

prepare_allowlisted_inputs() {
  local name="$ALLOWLISTED_INPUT" name_re='^[a-z0-9][a-z0-9-]*$'
  [[ "$name" =~ $name_re ]] || die "$EXIT_REFUSED" "invalid allowlisted input name '$name'"
  case " $ALLOWLISTED_INPUT_NAMES " in
    *" $name "*) ;;
    *) die "$EXIT_REFUSED" "'$name' is not in ALLOWLISTED_INPUT_NAMES (currently: '${ALLOWLISTED_INPUT_NAMES}'). Adding a name is a reviewed edit of this script" ;;
  esac
  local prefix="smoke/allowlisted-inputs/$name/" listing="$WORK/allowlisted-listing.json"
  # --max-items one over the cap: enough to detect an oversized prefix without walking all of it.
  aws s3api list-objects-v2 --region "$REGION" --bucket "$BUCKET" --prefix "$prefix" \
    --max-items "$((MAX_INPUT_OBJECTS + 1))" --output json >"$listing" ||
    die "$EXIT_REFUSED" "could not list s3://$BUCKET/$prefix"
  [ -s "$listing" ] || printf '{}\n' >"$listing"
  local key size etag rest ds file file_re='^[A-Za-z0-9][A-Za-z0-9._-]*$'
  : >"$WORK/inputs.tsv"
  : >"$WORK/allowlisted-fingerprint.txt"
  while IFS=$'\t' read -r key size etag; do
    rest="${key#"$prefix"}"
    ds="${rest%%/*}"
    file="${rest#*/}"
    case " $DATASETS " in
      *" $ds "*) ;;
      *) die "$EXIT_REFUSED" "object outside <dataset>/<file> layout: s3://$BUCKET/$key" ;;
    esac
    [[ "$file" =~ $file_re ]] || die "$EXIT_REFUSED" "refused object name: s3://$BUCKET/$key"
    printf '%s\ts3://%s/%s\t%s\t-\n' "$ds" "$BUCKET" "$key" "$size" >>"$WORK/inputs.tsv"
    printf '%s %s %s\n' "$key" "$size" "$etag" >>"$WORK/allowlisted-fingerprint.txt"
  done < <(jq -r '.Contents[]? | [.Key, (.Size | tostring), .ETag] | @tsv' "$listing")
  INPUT_FINGERPRINT="$(LC_ALL=C sort "$WORK/allowlisted-fingerprint.txt" | sha256_stdin)"
  INPUT_DESCRIPTION="allowlisted prefix s3://$BUCKET/$prefix"
  INPUT_KIND="allowlisted"
}

# The same bounds for both input kinds. Runs on the object list the driver will actually receive.
check_input_bounds() {
  local ds uri
  while IFS=$'\t' read -r ds uri _; do
    case "$ds:$uri" in
      *,* | *" "*) die "$EXIT_REFUSED" "input URI has a comma or space, which the driver cannot parse: $uri" ;;
      dblp:*.xml) ;;
      dblp:*) die "$EXIT_REFUSED" "dblp input must be uncompressed .xml: $uri" ;;
      *:*.jsonl) ;;
      *) die "$EXIT_REFUSED" "$ds input must be uncompressed .jsonl: $uri" ;;
    esac
  done <"$WORK/inputs.tsv"

  for ds in $DATASETS; do
    awk -F'\t' -v d="$ds" 'BEGIN {found = 1} $1 == d {found = 0} END {exit found}' "$WORK/inputs.tsv" ||
      die "$EXIT_REFUSED" "no input for dataset '$ds'; every dataset is required"
  done

  local violation
  violation="$(awk -F'\t' \
    -v max_per="$MAX_INPUT_BYTES_PER_DATASET" -v max_total="$MAX_INPUT_BYTES_TOTAL" -v max_objects="$MAX_INPUT_OBJECTS" '
    { per[$1] += $3; total += $3; n += 1 }
    END {
      if (n > max_objects) printf "%d objects or more, cap %d\n", n, max_objects
      if (total > max_total) printf "%d bytes in total, cap %d\n", total, max_total
      for (d in per) if (per[d] > max_per) printf "%s has %d bytes, cap %d\n", d, per[d], max_per
    }' "$WORK/inputs.tsv")"
  if [ -n "$violation" ]; then
    printf '%s\n' "$violation" >&2
    die "$EXIT_REFUSED" "input exceeds the smoke bounds (above). A larger run is a human escalation with a stated cost"
  fi
  INPUT_BYTES_TOTAL="$(awk -F'\t' '{t += $3} END {printf "%d", t}' "$WORK/inputs.tsv")"
  INPUT_OBJECTS="$(awk 'END {print NR}' "$WORK/inputs.tsv")"
}

derive_run_layout() {
  local key_material
  key_material="reducers=$SMOKE_REDUCERS
max-block-size=$SMOKE_MAX_BLOCK_SIZE
max-exact-group-size=$SMOKE_MAX_EXACT_GROUP_SIZE
oversize-team-threshold=$SMOKE_OVERSIZE_TEAM_THRESHOLD
team-expansion-limit=$SMOKE_TEAM_EXPANSION_LIMIT
manifest=$MANIFEST_SHA
inputs=$INPUT_FINGERPRINT"
  RUN_KEY="$(printf '%s' "$key_material" | sha256_stdin | cut -c1-16)"
  ROOT_KEY="smoke/$ENV_NAME/hadoop/commit=$COMMIT/key=$RUN_KEY"
  OUTPUT_ROOT="s3://$BUCKET/$ROOT_KEY"
  STEP_NAME="scholarchain-hadoop-smoke-$ENV_NAME-${COMMIT:0:12}-$RUN_KEY"

  DRIVER_ARGS=(
    --output-root "$OUTPUT_ROOT"
    --manifest "$MANIFEST_URI"
    --git-commit "$COMMIT"
    --git-dirty false
    --reducers "$SMOKE_REDUCERS"
    --max-block-size "$SMOKE_MAX_BLOCK_SIZE"
    --max-exact-group-size "$SMOKE_MAX_EXACT_GROUP_SIZE"
    --oversize-team-threshold "$SMOKE_OVERSIZE_TEAM_THRESHOLD"
    --team-expansion-limit "$SMOKE_TEAM_EXPANSION_LIMIT"
  )
  local ds uris
  for ds in $DATASETS; do
    uris="$(awk -F'\t' -v d="$ds" '$1 == d {print $2}' "$WORK/inputs.tsv" | paste -sd, -)"
    DRIVER_ARGS+=(--input "$ds=$uris")
  done
  cut -f2 "$WORK/inputs.tsv" | jq -R . | jq -s 'unique' >"$WORK/expected-inputs.json"
}

print_cost_settings() {
  log "---- cost-relevant settings ----"
  log "env:                     $ENV_NAME"
  log "mode:                    $MODE"
  log "cluster:                 ${CLUSTER_ID:-none (not needed for this mode)}"
  log "region:                  $REGION"
  log "input:                   $INPUT_DESCRIPTION"
  log "input size:              $INPUT_BYTES_TOTAL bytes in $INPUT_OBJECTS objects (caps: $MAX_INPUT_BYTES_TOTAL bytes in total, $MAX_INPUT_BYTES_PER_DATASET per dataset, $MAX_INPUT_OBJECTS objects)"
  log "reducers per job:        $SMOKE_REDUCERS"
  log "max block size:          $SMOKE_MAX_BLOCK_SIZE (at most $((SMOKE_MAX_BLOCK_SIZE * (SMOKE_MAX_BLOCK_SIZE - 1) / 2)) pairs per blocking key)"
  log "max exact group size:    $SMOKE_MAX_EXACT_GROUP_SIZE"
  log "oversize team threshold: $SMOKE_OVERSIZE_TEAM_THRESHOLD"
  log "team expansion limit:    $SMOKE_TEAM_EXPANSION_LIMIT (at most $((SMOKE_TEAM_EXPANSION_LIMIT * (SMOKE_TEAM_EXPANSION_LIMIT - 1) / 2)) pairs per team)"
  log "step wait timeout:       $TIMEOUT_MINUTES minutes"
  log "output root:             $OUTPUT_ROOT"
  log "git commit:              $COMMIT (tree clean)"
}

# ---- Read-only AWS preflight -----------------------------------------------------------------------

preflight_identity_and_bucket() {
  # The identity output holds the account ID, so it is discarded rather than printed.
  aws sts get-caller-identity --region "$REGION" --output json >/dev/null ||
    die "$EXIT_REFUSED" "no usable AWS credentials in this environment"

  local tags="$WORK/bucket-tags.json" enc="$WORK/bucket-encryption.json" got
  aws s3api get-bucket-tagging --region "$REGION" --bucket "$BUCKET" --output json >"$tags" ||
    die "$EXIT_REFUSED" "could not read tags of bucket $BUCKET (it needs Project and Environment tags)"
  got="$(jq -r '.TagSet[]? | select(.Key == "Environment") | .Value' "$tags")"
  [ "$got" = "$ENV_NAME" ] || die "$EXIT_REFUSED" "bucket $BUCKET has Environment='$got', expected '$ENV_NAME'"
  got="$(jq -r '.TagSet[]? | select(.Key == "Project") | .Value' "$tags")"
  [ "$got" = "scholarchain" ] || die "$EXIT_REFUSED" "bucket $BUCKET has Project='$got', expected 'scholarchain'"

  aws s3api get-bucket-encryption --region "$REGION" --bucket "$BUCKET" --output json >"$enc" ||
    die "$EXIT_REFUSED" "could not read default encryption of bucket $BUCKET"
  jq -e '[.ServerSideEncryptionConfiguration.Rules[]?.ApplyServerSideEncryptionByDefault.SSEAlgorithm]
         | any(startswith("aws:kms"))' "$enc" >/dev/null ||
    die "$EXIT_REFUSED" "bucket $BUCKET does not default to SSE-KMS; this script sets no encryption of its own"
  log "bucket:                  $BUCKET (tags and SSE-KMS default checked)"
}

preflight_cluster() {
  local info="$WORK/cluster.json" instances="$WORK/instances.json" scaling="$WORK/scaling.json" got key expected
  aws emr describe-cluster --region "$REGION" --cluster-id "$CLUSTER_ID" --output json >"$info" ||
    die "$EXIT_REFUSED" "could not describe cluster $CLUSTER_ID"

  got="$(jq -r '.Cluster.Status.State' "$info")"
  case "$got" in
    WAITING | RUNNING) ;;
    *) die "$EXIT_REFUSED" "cluster $CLUSTER_ID is $got; this script needs WAITING or RUNNING and never starts a cluster" ;;
  esac

  for key in Project Environment ManagedBy; do
    case "$key" in
      Project) expected="scholarchain" ;;
      Environment) expected="$ENV_NAME" ;;
      ManagedBy) expected="terraform" ;;
    esac
    got="$(jq -r --arg k "$key" '.Cluster.Tags[]? | select(.Key == $k) | .Value' "$info")"
    [ "$got" = "$expected" ] || die "$EXIT_REFUSED" "cluster $CLUSTER_ID has tag $key='$got', expected '$expected'"
  done

  [ "$(jq -r '.Cluster.AutoTerminate' "$info")" = "false" ] ||
    die "$EXIT_REFUSED" "cluster $CLUSTER_ID auto-terminates when its steps finish; adding a step could end it. Refused"

  # The build targets Java 17 (Versions.javaRelease), which emr-7.x runs by default.
  got="$(jq -r '.Cluster.ReleaseLabel' "$info")"
  case "$got" in
    emr-7.*) ;;
    *) die "$EXIT_REFUSED" "cluster release is '$got'; the jar targets Java 17 and this script accepts emr-7.x" ;;
  esac

  aws emr list-instances --region "$REGION" --cluster-id "$CLUSTER_ID" --instance-states RUNNING --output json >"$instances" ||
    die "$EXIT_REFUSED" "could not list instances of cluster $CLUSTER_ID"
  local count
  count="$(jq '[.Instances[]?] | length' "$instances")"
  [ "$count" -ge 1 ] || die "$EXIT_REFUSED" "cluster $CLUSTER_ID has no running instances"
  [ "$count" -le "$MAX_CLUSTER_INSTANCES" ] ||
    die "$EXIT_REFUSED" "cluster $CLUSTER_ID runs $count instances, cap $MAX_CLUSTER_INSTANCES. Use a smaller cluster; any scale change is a human escalation"

  aws emr get-managed-scaling-policy --region "$REGION" --cluster-id "$CLUSTER_ID" --output json >"$scaling" ||
    die "$EXIT_REFUSED" "could not read the managed scaling policy of cluster $CLUSTER_ID"
  [ -s "$scaling" ] || printf '{}\n' >"$scaling"
  got="$(jq -r '.ManagedScalingPolicy.ComputeLimits.MaximumCapacityUnits // "none"' "$scaling")"
  if [ "$got" != "none" ] && [ "$got" -gt "$MAX_CLUSTER_INSTANCES" ]; then
    die "$EXIT_REFUSED" "cluster $CLUSTER_ID can scale to $got units, cap $MAX_CLUSTER_INSTANCES. Any scale change is a human escalation"
  fi

  log "cluster state:           $(jq -r '.Cluster.Status.State' "$info")"
  log "release label:           $(jq -r '.Cluster.ReleaseLabel' "$info")"
  log "hadoop on cluster:       $(jq -r '[.Cluster.Applications[]? | select(.Name == "Hadoop") | .Version] | first // "not listed"' "$info") (jar compiled against the version in project/Versions.scala)"
  log "running instances:       $count ($(jq -r '[.Instances[]? | "\(.InstanceType)/\(.Market)"] | group_by(.) | map("\(length) x \(.[0])") | join(", ")' "$instances"))"
  log "managed scaling maximum: $got"
  log "normalized hours so far: $(jq -r '.Cluster.NormalizedInstanceHours' "$info")"
  log "step concurrency:        $(jq -r '.Cluster.StepConcurrencyLevel' "$info")"
  log "cluster log location:    $(jq -r '.Cluster.LogUri // "none: step logs will not reach S3"' "$info")"
}

# ---- Build and create-only upload ------------------------------------------------------------------

build_jar() {
  log "building: sbt hadoop/assembly"
  (cd "$REPO_ROOT" && sbt -batch "hadoop/assembly" </dev/null) || die "$EXIT_REFUSED" "sbt hadoop/assembly failed"

  check_clean_tree
  [ "$(git -C "$REPO_ROOT" rev-parse HEAD)" = "$COMMIT" ] || die "$EXIT_REFUSED" "HEAD moved during the build"

  # The exact name matters: target/ also holds the thin scholarchain-hadoop_3-0.1.0.jar.
  local found="$WORK/jars.txt"
  find "$REPO_ROOT/modules/hadoop/target" -maxdepth 2 -type f -name "$JAR_NAME" >"$found"
  [ "$(awk 'END {print NR}' "$found")" = "1" ] ||
    die "$EXIT_REFUSED" "expected exactly one $JAR_NAME under modules/hadoop/target, found: $(tr '\n' ' ' <"$found")"
  JAR_FILE="$(cat "$found")"

  local entries="$WORK/jar-entries.txt"
  unzip -Z1 "$JAR_FILE" >"$entries" || die "$EXIT_REFUSED" "cannot read $JAR_FILE"
  grep -Fxq 'scholarchain/hadoop/pipeline/PipelineDriver.class' "$entries" ||
    die "$EXIT_REFUSED" "$JAR_NAME does not contain the driver class"
  grep -q '^scholarchain/core/' "$entries" || die "$EXIT_REFUSED" "$JAR_NAME does not contain modules/core: not an assembly"
  grep -q '^ujson/' "$entries" || die "$EXIT_REFUSED" "$JAR_NAME does not contain ujson: not an assembly"
  if grep -q '^org/apache/hadoop/' "$entries"; then
    die "$EXIT_REFUSED" "$JAR_NAME bundles Hadoop classes, which the cluster must provide"
  fi

  # The README says the assembly's manifest names the driver. RunJar treats the first argument as the
  # class only when the manifest names none, so a MainClass here would reach the driver as an unknown
  # argument, and it would exit 2. The built jar decides, rather than that statement.
  local manifest_main
  manifest_main="$(unzip -p "$JAR_FILE" META-INF/MANIFEST.MF | tr -d '\r' | awk -F': ' '$1 == "Main-Class" {print $2}')"
  case "$manifest_main" in
    "") STEP_MAIN_CLASS="$MAIN_CLASS" ;;
    "$MAIN_CLASS") STEP_MAIN_CLASS="" ;;
    *) die "$EXIT_REFUSED" "$JAR_NAME manifest names Main-Class '$manifest_main', expected $MAIN_CLASS" ;;
  esac
  log "jar: $JAR_FILE ($(byte_size "$JAR_FILE") bytes, manifest Main-Class: ${manifest_main:-none})"
}

check_existing_object() {
  # An object at a content-addressed key must already hold those bytes. It is never replaced.
  # The check uses the S3 object checksum, not user metadata: S3 computes and verifies
  # ChecksumSHA256 from the bytes it stored, so a writer cannot keep the checksum while
  # changing the content (user metadata such as x-amz-meta-sha256 can be copied onto any bytes).
  # An object without a full-object SHA-256 checksum is refused, never trusted.
  local key="$1" b64="$2" head="$3" got kind
  got="$(jq -r '.ChecksumSHA256 // "none"' "$head")"
  kind="$(jq -r '.ChecksumType // "FULL_OBJECT"' "$head")"
  [ "$got" = "$b64" ] && [ "$kind" = "FULL_OBJECT" ] ||
    die "$EXIT_REFUSED" "s3://$BUCKET/$key exists with S3 SHA-256 checksum '$got' ($kind), expected '$b64' (FULL_OBJECT). Not overwriting it; a human must inspect it"
  log "exists, checksum verified, not uploading: s3://$BUCKET/$key"
}

put_create_only() {
  local key="$1" file="$2" sha b64 head="$WORK/head.json" err="$WORK/aws.err"
  sha="$(sha256_file "$file")"
  b64="$(sha256_b64_file "$file")"
  if aws s3api head-object --region "$REGION" --bucket "$BUCKET" --key "$key" --checksum-mode ENABLED \
    --output json >"$head" 2>"$err"; then
    check_existing_object "$key" "$b64" "$head"
    return 0
  fi
  grep -Eq '\(404\)|Not Found|NoSuchKey' "$err" ||
    die "$EXIT_REFUSED" "could not check s3://$BUCKET/$key: $(cat "$err")"
  # S3 rejects the upload if the received bytes do not match --checksum-sha256. The sha256 user
  # metadata is kept for humans reading the object; nothing trusts it.
  if aws s3api put-object --region "$REGION" --bucket "$BUCKET" --key "$key" --body "$file" \
    --if-none-match '*' --checksum-algorithm SHA256 --checksum-sha256 "$b64" \
    --metadata "sha256=$sha" --output json >/dev/null 2>"$err"; then
    log "uploaded:                s3://$BUCKET/$key"
    return 0
  fi
  # Lost a race with another writer of the same key: the precondition protected the object.
  if grep -Eq 'PreconditionFailed|\(412\)' "$err"; then
    aws s3api head-object --region "$REGION" --bucket "$BUCKET" --key "$key" --checksum-mode ENABLED \
      --output json >"$head" ||
      die "$EXIT_REFUSED" "could not read s3://$BUCKET/$key after a create-only conflict"
    check_existing_object "$key" "$b64" "$head"
    return 0
  fi
  die "$EXIT_REFUSED" "create-only upload of s3://$BUCKET/$key failed: $(cat "$err")"
}

upload_artifacts() {
  JAR_KEY="smoke/$ENV_NAME/artifacts/commit=$COMMIT/sha256=$(sha256_file "$JAR_FILE")/$JAR_NAME"
  put_create_only "$MANIFEST_KEY" "$MANIFEST_FILE"
  local uri local_path
  while IFS=$'\t' read -r _ uri _ local_path <&3; do
    if [ "$local_path" != "-" ]; then
      put_create_only "${uri#"s3://$BUCKET/"}" "$local_path"
    fi
  done 3<"$WORK/inputs.tsv"
  put_create_only "$JAR_KEY" "$JAR_FILE"
}

# $1 jar URI, $2 main class ("" when the manifest supplies it). CONTINUE is the only failure action.
write_step_json() {
  printf '%s\n' "${DRIVER_ARGS[@]}" >"$WORK/driver-args.txt"
  jq -R -n --arg name "$STEP_NAME" --arg jar "$1" --arg main "$2" '
    [{Type: "CUSTOM_JAR", Name: $name, ActionOnFailure: "CONTINUE", Jar: $jar, Args: [inputs]}
     + (if $main == "" then {} else {MainClass: $main} end)]' "$WORK/driver-args.txt" >"$WORK/step.json"
}

# ---- Step lifecycle --------------------------------------------------------------------------------

# Sets ADOPTED_STEP when a step of this exact run is already active. Refuses other active steps.
check_active_steps() {
  local active="$WORK/active-steps.json" others
  aws emr list-steps --region "$REGION" --cluster-id "$CLUSTER_ID" \
    --step-states PENDING RUNNING CANCEL_PENDING --output json >"$active" ||
    die "$EXIT_REFUSED" "could not list steps of cluster $CLUSTER_ID"
  ADOPTED_STEP="$(jq -r --arg n "$STEP_NAME" '[.Steps[]? | select(.Name == $n) | .Id] | first // ""' "$active")"
  others="$(jq -r --arg n "$STEP_NAME" '[.Steps[]? | select(.Name != $n) | "\(.Id) \(.Name)"] | join("; ")' "$active")"
  [ -z "$others" ] || die "$EXIT_REFUSED" "cluster $CLUSTER_ID is busy with other steps: $others"
}

wait_for_step() {
  local step_id="$1" info="$WORK/step-status.json" state errors=0 deadline
  deadline=$((SECONDS + TIMEOUT_MINUTES * 60))
  while :; do
    if aws emr describe-step --region "$REGION" --cluster-id "$CLUSTER_ID" --step-id "$step_id" --output json >"$info"; then
      errors=0
      state="$(jq -r '.Step.Status.State' "$info")"
      log "step $step_id: $state"
      case "$state" in
        COMPLETED) return 0 ;;
        FAILED | CANCELLED | INTERRUPTED)
          jq -r '.Step.Status.FailureDetails // {} | "reason: \(.Reason // "none")\nmessage: \(.Message // "none")\nlog file: \(.LogFile // "none")"' "$info" >&2
          fetch_root_listing
          report_interrupted_runs >&2 || true
          die "$EXIT_STEP_FAILED" "step $step_id ended $state. Job directories listed above stop any rerun until a human removes them; this script deletes nothing"
          ;;
      esac
    else
      errors=$((errors + 1))
      [ "$errors" -lt "$MAX_POLL_ERRORS" ] ||
        die "$EXIT_TIMEOUT" "$MAX_POLL_ERRORS status checks in a row failed. Step $step_id may still be running"
    fi
    [ "$SECONDS" -lt "$deadline" ] ||
      die "$EXIT_TIMEOUT" "step $step_id still not finished after $TIMEOUT_MINUTES minutes. It keeps running and using the cluster: a human decides whether to cancel it. Later, run --mode verify"
    sleep "$POLL_SECONDS"
  done
}

# ---- Read-only verification ------------------------------------------------------------------------

fetch_root_listing() {
  local listing="$WORK/root-listing.json"
  aws s3api list-objects-v2 --region "$REGION" --bucket "$BUCKET" --prefix "$ROOT_KEY/" --output json >"$listing" ||
    die "$EXIT_VERIFY_FAILED" "could not list $OUTPUT_ROOT/"
  [ -s "$listing" ] || printf '{}\n' >"$listing"
  jq '[.Contents[]?.Key]' "$listing" >"$WORK/keys.json"
}

# Prints each run directory with no job sidecar. Returns 0 if there are none. The job sidecar is written
# last, so its absence means the job did not finish.
report_interrupted_runs() {
  local out
  out="$(jq -r '
    . as $keys
    | [$keys[] | select(test("/run=[^/]+/")) | capture("^(?<d>.*/run=[^/]+)/").d] | unique
    | map(select(. as $d | ($keys | index($d + "/_provenance.json")) == null))
    | .[]' "$WORK/keys.json")"
  if [ -n "$out" ]; then
    printf '%s\n' "$out" | while IFS= read -r dir; do
      printf 'job directory with no _provenance.json (interrupted): s3://%s/%s\n' "$BUCKET" "$dir"
    done
    return 1
  fi
  return 0
}

report_key() {
  jq -r --arg r "$ROOT_KEY/_pipeline-run-" \
    '.[] | select(startswith($r) and endswith(".json") and ((ltrimstr($r) | contains("/")) | not))' "$WORK/keys.json"
}

verify_outputs() {
  local failures="$WORK/verify-failures.txt"
  : >"$failures"
  fetch_root_listing

  # 1. Independent of the chain report: every job and every output directory holds a sidecar. stats/ is
  # exempt: it is the driver's internal per-reducer metrics, which it never gives a sidecar.
  report_interrupted_runs >>"$failures" || true
  # shellcheck disable=SC2129 # style only: separate appends keep each numbered check readable
  jq -r '
    . as $keys
    | [$keys[]
       | select(test("/run=[^/]+/.*part-r-[^/]*$"))
       | sub("/[^/]+$"; "")
       | select((test("/stats$") | not) and (test("/(_temporary|enrichment-pending|_consolidate)(/|$)") | not))]
    | unique
    | map(select(. as $d | ($keys | index($d + "/_provenance.json")) == null))
    | .[] | "output directory with no _provenance.json: \(.)"' "$WORK/keys.json" >>"$failures"
  jq -r '.[] | select(test("/_temporary/")) | "leftover task output: \(.)"' "$WORK/keys.json" >>"$failures"
  # J01's and J02's second phase removes these before the job's sidecar is written. Its delete result is
  # not checked, so a delete that does not take effect can leave them behind a job that looks finished.
  jq -r '.[] | select(test("/run=[^/]+/(enrichment-pending|_consolidate)(/|_\\$folder\\$|$)")) | "leftover working file: \(.)"' \
    "$WORK/keys.json" >>"$failures"

  # 2. The chain report, which exists only if the driver finished every job.
  local report_keys report_count
  report_keys="$(report_key)"
  report_count="$(printf '%s' "$report_keys" | awk 'END {print NR}')"
  if [ "$report_count" != "1" ]; then
    printf 'expected one chain report under %s/, found %s\n' "$OUTPUT_ROOT" "$report_count" >>"$failures"
  else
    local report="$WORK/chain-report.json"
    aws s3api get-object --region "$REGION" --bucket "$BUCKET" --key "$report_keys" "$report" >/dev/null ||
      die "$EXIT_VERIFY_FAILED" "could not read s3://$BUCKET/$report_keys"
    check_chain_report "$report" >>"$failures"
    print_counters "$report"
  fi

  log "objects under output root: $(jq 'length' "$WORK/keys.json")"
  log "_provenance.json found:    $(jq '[.[] | select(endswith("/_provenance.json"))] | length' "$WORK/keys.json")"
  log "_job-parameters.json found: $(jq '[.[] | select(endswith("/_job-parameters.json"))] | length' "$WORK/keys.json")"
  log "rejected/v1 part files:    $(jq '[.[] | select(test("/rejected/v1/part-"))] | length' "$WORK/keys.json")"
  # Not a failure: a task attempt that failed and was retried leaves its cause here in a finished job.
  log "_failures task records:    $(jq '[.[] | select(test("/_failures/"))] | length' "$WORK/keys.json")"

  if [ -s "$failures" ]; then
    sed 's/^/[emr-hadoop-smoke] VERIFY FAILED: /' "$failures" >&2
    die "$EXIT_VERIFY_FAILED" "$(awk 'END {print NR}' "$failures") verification problem(s) under $OUTPUT_ROOT/"
  fi
  log "VERIFY PASSED: $OUTPUT_ROOT/"
  log "chain report: s3://$BUCKET/$report_keys"
}

# Prints one line per problem. J06 is conditional on blocks being produced, so it is not required. J01
# and J02 each report one result although they can run two Hadoop jobs. A job over several datasets is
# filed under their sorted labels joined with +, the driver's rule. Samples must carry a -sample-<count>
# label, so samples filed under a full snapshot ID fail here.
check_chain_report() {
  jq -r \
    --slurpfile keys "$WORK/keys.json" \
    --slurpfile expected "$WORK/expected-inputs.json" \
    --arg commit "$COMMIT" \
    --arg manifest "sha256:$MANIFEST_SHA" \
    --arg prefix "s3://$BUCKET/" \
    --arg input_kind "$INPUT_KIND" \
    --argjson reducers "$SMOKE_REDUCERS" '
    $keys[0] as $k
    | (.inputs | map({key: .datasetId, value: .snapshot}) | from_entries) as $labels
    | def present($x): ($k | index($x)) != null;
      def datasets($stage): [.jobs[] | select(.stage == $stage) | .datasetId] | unique;
      def expected_snapshot($ids): $ids | split("+") | map($labels[.]) | unique | join("+");
      ["J01-DblpExtract", "J02-SourceNormalize", "J03-ExactIdentifierIndex", "J04a-ExactClaimAttach",
       "J04b-ExactIdentifierJoin", "J05a-BlockMembers", "J05b-BlockingKey", "J07-PublicationTeam",
       "J08-CoauthorPairExpansion", "J09-GraphCandidateExport"] as $required
    | (
        (if .schemaVersion == 1 then empty else "chain report: unexpected schemaVersion \(.schemaVersion)" end),
        (if .gitCommit == $commit then empty else "chain report: commit \(.gitCommit), expected \($commit)" end),
        (if .gitDirty == false then empty else "chain report: gitDirty is \(.gitDirty)" end),
        (if .manifestChecksum == $manifest then empty else "chain report: manifest \(.manifestChecksum), expected \($manifest)" end),
        (($required - ([.jobs[].stage] | unique))[] | "chain report: stage did not run: \(.)"),
        (if datasets("J02-SourceNormalize") == ["crossref", "openalex", "opencitations", "ror"] then empty
         else "chain report: J02 ran for \(datasets("J02-SourceNormalize"))" end),
        (if datasets("J03-ExactIdentifierIndex") == ["crossref", "dblp", "openalex", "opencitations", "ror"] then empty
         else "chain report: J03 ran for \(datasets("J03-ExactIdentifierIndex"))" end),
        (if ([.jobs[] | select(.stage | test("^J0[12]-")) | .inputUris[]] | unique) == $expected[0] then empty
         else "chain report: raw inputs differ from the bounded input list" end),
        (if .inputsVerified == true then empty else "chain report: inputsVerified is \(.inputsVerified)" end),
        (if ([.inputs[].files[].uri] | unique) == $expected[0] then empty
         else "chain report: its inputs list differs from the bounded input list" end),
        (.inputs[].files[] | select(.path == null) | "chain report: input with no manifest entry: \(.uri)"),
        (if $input_kind == "samples" then
           (.inputs[] | select(.snapshot | test("-sample-[0-9]+$") | not)
            | "chain report: \(.datasetId) samples filed under \(.snapshot), expected a -sample-<count> label")
         else empty end),
        (.jobs[]
         | . as $job
         | ($job.outputUri | ltrimstr($prefix)) as $dir
         | "\($job.stage) \($job.datasetId)" as $label
         | (
             (if present($dir + "/_provenance.json") then empty else "\($label): missing \($dir)/_provenance.json" end),
             (if present($dir + "/_job-parameters.json") then empty else "\($label): missing \($dir)/_job-parameters.json" end),
             (if $job.reducers == $reducers then empty else "\($label): ran with \($job.reducers) reducers" end),
             (([$job.counters[] | select(.group == "scholarchain.parameters" and .name == "git-dirty") | .value] | first) as $dirty
              | if $dirty == 0 then empty else "\($label): git-dirty counter is \($dirty)" end),
             (([$job.counters[] | select(.group == "scholarchain.parameters" and .name == "inputs-verified") | .value] | first) as $verified
              | if $verified == 1 then empty else "\($label): inputs-verified counter is \($verified)" end),
             (expected_snapshot($job.datasetId) as $snapshot
              | if $job.snapshot == $snapshot then empty else "\($label): filed under \($job.snapshot), expected \($snapshot)" end),
             (if ($dir | contains("/snapshot=\($job.snapshot)/run=")) then empty else "\($label): path \($dir) does not hold its snapshot label" end),
             ($job.partFiles | to_entries[]
              | "\($dir)/\(.key)" as $out
              | .value as $expected_parts
              | ([$k[] | select(startswith($out + "/part-"))] | length) as $parts
              | (
                  (if present($out + "/_provenance.json") then empty else "\($label): missing \($out)/_provenance.json" end),
                  (if $parts == $expected_parts and $parts > 0 then empty
                   else "\($label): \($out) has \($parts) part files, report says \($expected_parts)" end)
                ))
           ))
      )' "$1"
}

print_counters() {
  log "---- inputs (from the chain report, read-only) ----"
  jq -r '
    ["DATASET", "SNAPSHOT", "SYNTHETIC", "BYTES", "PATH"],
    (.inputs[] | . as $d | .files[] | [$d.datasetId, $d.snapshot, .synthetic, .bytes, .path])
    | @tsv' "$1" | column -t -s "$(printf '\t')"
  log "---- counters (from the chain report, read-only) ----"
  jq -r '
    def c($j; $n): ([$j.counters[] | select(.group == "scholarchain" and .name == $n) | .value] | first) // 0;
    ["STAGE", "DATASET", "INPUT", "ACCEPTED", "REJECTED", "REJECTED_FIELD", "DUPLICATE", "CONFLICT",
     "OVERSIZE_BLOCK", "OVERSIZE_AUTHOR_TEAM", "EMITTED_PAIR", "MISSING_KEY", "SCHEMA_FAILURE", "OUTPUT"],
    (.jobs[] | . as $j
     | [$j.stage, $j.datasetId, c($j; "INPUT"), c($j; "ACCEPTED"), c($j; "REJECTED"), c($j; "REJECTED_FIELD"),
        c($j; "DUPLICATE"), c($j; "CONFLICT"), c($j; "OVERSIZE_BLOCK"), c($j; "OVERSIZE_AUTHOR_TEAM"),
        c($j; "EMITTED_PAIR"), c($j; "MISSING_KEY"), c($j; "SCHEMA_FAILURE"), $j.outputRecordCount])
    | @tsv' "$1" | column -t -s "$(printf '\t')"
  log "---- largest values and rejections ----"
  jq -r '
    .jobs[] | . as $j | $j.counters[]
    | select(.group == "scholarchain.max" or (.group == "scholarchain.rejected" and .value > 0))
    | [$j.stage, $j.datasetId, .group, .name, .value] | @tsv' "$1" | column -t -s "$(printf '\t')"
}

# ---- Modes -----------------------------------------------------------------------------------------

run_plan() {
  write_step_json "s3://$BUCKET/smoke/$ENV_NAME/artifacts/commit=$COMMIT/sha256=<computed-after-build>/$JAR_NAME" ""
  log "---- step that submit would add once enabled (jar hash is known after the build; MainClass is added only if the built jar's manifest names no Main-Class) ----"
  jq . "$WORK/step.json"
  log "NOT SUBMITTABLE YET: today's driver would refuse this step's s3:// manifest and inputs, and --mode submit is refused until an s3:// input mapping exists."
  log "plan only: nothing was built, uploaded, or submitted."
}

run_submit() {
  check_active_steps
  if [ -n "$ADOPTED_STEP" ]; then
    log "step $ADOPTED_STEP of this exact run is already active; waiting for it instead of adding another"
    wait_for_step "$ADOPTED_STEP"
    verify_outputs
    return 0
  fi

  fetch_root_listing
  if [ -n "$(report_key)" ]; then
    log "a chain report already exists for this commit, these parameters, and these inputs; not adding a step"
    verify_outputs
    return 0
  fi
  if ! report_interrupted_runs >&2; then
    die "$EXIT_REFUSED" "an earlier run left unfinished job directories (above). The driver would refuse them, so no step was added. A human inspects and removes them; this script deletes nothing"
  fi

  build_jar
  upload_artifacts
  write_step_json "s3://$BUCKET/$JAR_KEY" "$STEP_MAIN_CLASS"

  local result="$WORK/add-steps.json" step_id
  aws emr add-steps --region "$REGION" --cluster-id "$CLUSTER_ID" --steps "file://$WORK/step.json" --output json >"$result" ||
    die "$EXIT_STEP_FAILED" "could not add the step to cluster $CLUSTER_ID"
  step_id="$(jq -r '.StepIds[0]' "$result")"
  log "added step $step_id ($STEP_NAME), ActionOnFailure=CONTINUE"
  wait_for_step "$step_id"
  verify_outputs
}

main() {
  parse_args "$@"
  refuse_submit_until_s3_mapping_exists
  validate_args
  require_tools

  REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
  [ -f "$REPO_ROOT/build.sbt" ] || die "$EXIT_REFUSED" "could not find the repository root from this script's location"

  check_clean_tree
  resolve_commit

  WORK="$(mktemp -d "${TMPDIR:-/tmp}/emr-hadoop-smoke.XXXXXX")"
  trap 'rm -rf "$WORK"' EXIT

  prepare_manifest
  if [ -n "$ALLOWLISTED_INPUT" ]; then
    prepare_allowlisted_inputs
  else
    prepare_sample_inputs
  fi
  check_input_bounds
  derive_run_layout

  print_cost_settings
  if [ "$OFFLINE" -eq 1 ]; then
    log "offline: AWS preflight skipped; cluster and bucket are unchecked"
  else
    preflight_identity_and_bucket
    if [ "$MODE" != "verify" ]; then
      preflight_cluster
    fi
  fi

  case "$MODE" in
    plan) run_plan ;;
    submit) run_submit ;;
    verify) verify_outputs ;;
  esac
  log "done. Nothing was deleted or overwritten, and the cluster was not created, resized, or terminated."
}

main "$@"
