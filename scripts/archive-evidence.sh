#!/usr/bin/env bash
# scripts/archive-evidence.sh -- gather the evidence for one commit into a single redacted
# directory outside the repository. Owner: infra-engineer. Run by a HUMAN. Non-interactive and
# idempotent (a rerun rebuilds the same archive directory from the same sources).
# Bash 3.2 compatible.
#
# Gathers, for commit C (default HEAD), from the evidence root written by the other scripts:
#   check/C/**            gate logs and summary.json (scripts/check.sh)
#   modules/*/target/test-reports/*.xml, tests/target/test-reports/*.xml   sbt JUnit reports
#   package/C/**          package.json, SHA256SUMS, build logs (jars themselves are NOT copied)
#   plan/C/**             plan records, *.sha256, plan logs (the binary .tfplan is NOT copied)
#   deploy/C/**           release records (image digests, task-definition revisions), logs,
#                         delegated deploy evidence
#   smoke/C/**            smoke records and status
#   pipeline/C/**         pipeline run manifests, execution inputs
#   experiments/*/*/      runs whose run.json names commit C
#   cleanup/C/**          cleanup inventories
# plus, only with --with-cloudwatch --env E: a CloudWatch metric export (API Gateway Count, 4xx,
# 5xx, Latency for the stack's HTTP API; ECS CPU and memory for the service) over --hours.
#
# Redaction: every copied text file passes through the sed program in redact() below; binary
# files are skipped and listed in SKIPPED.txt. Replaced, in this order:
#   ARNs                       arn:<partition>:...   -> arn:REDACTED
#   AWS access key IDs         AKIA/ASIA + 16        -> <AWS_KEY_ID>
#   IAM unique IDs             AROA/AIDA/AGPA/ANPA/AIPA + 16..17 -> <AWS_UNIQUE_ID>
#   caller UserId session      <AWS_UNIQUE_ID>:<session name> -> <AWS_UNIQUE_ID>:<SESSION>
#   pre-signed URL secrets     X-Amz-Signature= / X-Amz-Credential= / X-Amz-Security-Token=
#                                                    -> X-Amz-...=REDACTED
#   EC2 private DNS names      ip-a-b-c-d            -> ip-<IPV4>
#   12-digit account IDs       not adjacent to a digit or hex letter -> <ACCOUNT_ID>
#   IPv4 addresses             a.b.c.d, also before a sentence-final "." -> <IPV4>
#   IPv6 addresses             3+ colons, or :: with a hex group -> <IPV6>
# sed runs under LC_ALL=C, so the character ranges are byte ranges in every locale.
# It errs toward over-redaction (a four-part version number such as 1.2.3.4 becomes <IPV4>; a
# word pair like dead::beef becomes <IPV6>). A 12-digit run inside a hex digest is kept, so
# sha256 digests survive. Redaction is pattern-based: review the archive before sharing it.
#
# Output: <data root>/evidence/C/ with the copies, MANIFEST.json (every file and its sha256 after
# redaction) and SHA256SUMS. Nothing is uploaded unless --upload-s3 s3://bucket/prefix is given;
# then `aws s3 cp --recursive` copies the redacted directory (no delete, no sync).
#
# Prerequisites: git, jq, shasum, sed, grep; for --with-cloudwatch: terraform and aws CLI with
#   read credentials (AWS_PROFILE); for --upload-s3: aws CLI with PutObject on that prefix.
# Environment variables read: AWS_PROFILE / AWS_REGION (by aws and terraform only).
#
# Usage: scripts/archive-evidence.sh [--commit SHA] [--data-root DIR] [--out DIR]
#          [--with-cloudwatch --env dev|staging [--hours N]] [--upload-s3 s3://bucket/prefix]
#   --hours   CloudWatch window in hours, 1..336 (default 24)
#
# Exit codes: 0 ok, 2 usage, 3 refused precondition, 4 a CloudWatch export or upload failed
#   (including a timeout: the timed call ends with 124, or 137 if KILL was needed, and the script
#   reports 4).

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init archive "${BASH_SOURCE[0]}"

readonly AWS_TIMEOUT=90
readonly UPLOAD_TIMEOUT=1800

COMMIT=""
DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"
OUT=""
WITH_CW=0
ENV_NAME=""
HOURS=24
S3_URI=""

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --commit) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--commit needs a value"; COMMIT="$2"; shift 2 ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    --out) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--out needs a value"; OUT="$2"; shift 2 ;;
    --with-cloudwatch) WITH_CW=1; shift ;;
    --env) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--env needs a value"; ENV_NAME="$2"; shift 2 ;;
    --hours) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--hours needs a value"; HOURS="$2"; shift 2 ;;
    --upload-s3) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--upload-s3 needs a value"; S3_URI="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
if [ "$WITH_CW" -eq 1 ]; then sc_require_env_dev_staging "$ENV_NAME"; elif [ -n "$ENV_NAME" ]; then sc_die "$SC_EXIT_USAGE" "--env is only used with --with-cloudwatch"; fi
case "$HOURS" in *[!0-9]*|'') sc_die "$SC_EXIT_USAGE" "--hours must be an integer" ;; esac
[ "$HOURS" -ge 1 ] && [ "$HOURS" -le 336 ] || sc_die "$SC_EXIT_USAGE" "--hours must be 1..336"
if [ -n "$S3_URI" ]; then
  printf '%s' "$S3_URI" | grep -Eq '^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._/-]*)?$' ||
    sc_die "$SC_EXIT_USAGE" "--upload-s3 must look like s3://bucket/prefix"
fi

sc_step preflight
sc_need jq shasum sed grep
[ -n "$COMMIT" ] || COMMIT="$SC_SHA"
printf '%s' "$COMMIT" | grep -Eq '^[0-9a-f]{40}$' || sc_die "$SC_EXIT_USAGE" "--commit must be a full 40-hex SHA"
ROOT="$(sc_data_root "$DATA_ROOT")"
if [ -n "$OUT" ]; then OUT="$(sc_data_root "$OUT")"; else OUT="$ROOT/evidence/$COMMIT"; sc_mkdir_private "$OUT"; fi
sc_log "commit=$COMMIT root=$ROOT out=$OUT"
: >"$OUT/SKIPPED.txt"
sc_ok preflight

# redact: stdin -> stdout. Patterns are POSIX ERE (sed -E) under LC_ALL=C, applied in order;
# the account and IPv4 rules run twice so adjacent matches sharing one separator are both
# replaced. The IPv4 suffix accepts a non-digit non-dot, end of line, or one "." followed by a
# non-digit or end of line (a sentence-final period), but not ".5" (a fifth number).
redact() {
  LC_ALL=C sed -E \
    -e 's#arn:aws[a-zA-Z-]*:[a-zA-Z0-9-]*:[a-zA-Z0-9-]*:[0-9]{0,12}:[^[:space:]"'"'"',;)>}]*#arn:REDACTED#g' \
    -e 's#(AKIA|ASIA)[A-Z0-9]{16}#<AWS_KEY_ID>#g' \
    -e 's#(AROA|AIDA|AGPA|ANPA|AIPA)[A-Z0-9]{16,17}#<AWS_UNIQUE_ID>#g' \
    -e 's#<AWS_UNIQUE_ID>:[^"[:space:],;]+#<AWS_UNIQUE_ID>:<SESSION>#g' \
    -e 's#(X-Amz-(Signature|Credential|Security-Token))=[^&"[:space:]]*#\1=REDACTED#g' \
    -e 's#ip-[0-9]{1,3}-[0-9]{1,3}-[0-9]{1,3}-[0-9]{1,3}#ip-<IPV4>#g' \
    -e 's#(^|[^0-9A-Fa-f])[0-9]{12}([^0-9A-Fa-f]|$)#\1<ACCOUNT_ID>\2#g' \
    -e 's#(^|[^0-9A-Fa-f])[0-9]{12}([^0-9A-Fa-f]|$)#\1<ACCOUNT_ID>\2#g' \
    -e 's#(^|[^0-9.])([0-9]{1,3}\.){3}[0-9]{1,3}([^0-9.]|\.([^0-9]|$)|$)#\1<IPV4>\3#g' \
    -e 's#(^|[^0-9.])([0-9]{1,3}\.){3}[0-9]{1,3}([^0-9.]|\.([^0-9]|$)|$)#\1<IPV4>\3#g' \
    -e 's#([0-9A-Fa-f]{1,4}:){3,7}[0-9A-Fa-f]{1,4}#<IPV6>#g' \
    -e 's#[0-9A-Fa-f]{1,4}(:[0-9A-Fa-f]{1,4}){0,6}::([0-9A-Fa-f]{1,4}(:[0-9A-Fa-f]{1,4}){0,6})?#<IPV6>#g' \
    -e 's#::[0-9A-Fa-f]{1,4}(:[0-9A-Fa-f]{1,4}){0,6}#<IPV6>#g'
}

# copy_redacted SRC DEST_REL: text -> redacted copy; binary -> skipped.
copy_redacted() {
  local src="$1" dest="$OUT/$2"
  if [ ! -s "$src" ] || grep -Iq . "$src"; then
    sc_mkdir_private "$(dirname -- "$dest")"
    redact <"$src" >"$dest"
  else
    printf 'binary, not copied: %s\n' "$2" >>"$OUT/SKIPPED.txt"
  fi
}

# copy_tree SRC_DIR DEST_PREFIX [find name exclusions...]
copy_tree() {
  local src="$1" prefix="$2" f rel
  [ -d "$src" ] || { sc_skip "$prefix" "(no $src)"; return 0; }
  while IFS= read -r -d '' f; do
    rel="${f#"$src"/}"
    case "$rel" in
      *.tfplan|*.jar|*.tar|*.tar.gz|*.zip) printf 'excluded by type: %s/%s\n' "$prefix" "$rel" >>"$OUT/SKIPPED.txt"; continue ;;
    esac
    copy_redacted "$f" "$prefix/$rel"
  done < <(find "$src" -type f -print0)
}

sc_step gather
for kind in check package plan deploy smoke pipeline cleanup; do
  copy_tree "$ROOT/$kind/$COMMIT" "$kind"
done
if [ -d "$ROOT/experiments" ]; then
  while IFS= read -r -d '' run; do
    d="$(dirname -- "$run")"
    if [ "$(jq -r '.commit // empty' "$run" 2>/dev/null)" = "$COMMIT" ]; then
      copy_tree "$d" "experiments/${d#"$ROOT/experiments/"}"
    fi
  done < <(find "$ROOT/experiments" -mindepth 3 -maxdepth 3 -type f -name run.json -print0)
fi
if [ "$COMMIT" = "$SC_SHA" ]; then
  while IFS= read -r -d '' f; do
    copy_redacted "$f" "test-reports/${f#"$SC_REPO"/}"
  done < <(find "$SC_REPO/modules" "$SC_REPO/tests" -path '*/target/test-reports/*.xml' -type f -print0 2>/dev/null)
else
  sc_skip test-reports "(sbt test reports in target/ describe the working tree, not $COMMIT)"
fi
sc_ok gather

CW_FAILED=0
if [ "$WITH_CW" -eq 1 ]; then
  sc_step cloudwatch-export
  sc_need terraform aws
  tfout() { TF_WORKSPACE="$ENV_NAME" sc_timeout 120 terraform -chdir="$SC_REPO/infra/terraform/runtime" output -raw "$1" 2>/dev/null; }
  REGION="$(tfout region || true)"
  CLUSTER="$(tfout ecs_cluster_name || true)"
  SERVICE="$(tfout ecs_service_name || true)"
  URL="$(tfout service_url || true)"
  API_ID=""
  case "$URL" in https://*.execute-api.*) API_ID="${URL#https://}"; API_ID="${API_ID%%.*}" ;; esac
  if [ -z "$REGION" ]; then
    sc_fail cloudwatch-export "$SC_EXIT_FAILED"
    sc_log "terraform output region is unavailable for $ENV_NAME"
    CW_FAILED=1
  else
    NOW="$(date -u +%s)"
    START=$((NOW - HOURS * 3600))
    QUERIES="$(jq -n --arg api "$API_ID" --arg cluster "$CLUSTER" --arg service "$SERVICE" '
      def q(id; ns; name; dims; stat): {Id: id, MetricStat: {Metric: {Namespace: ns, MetricName: name,
        Dimensions: dims}, Period: 300, Stat: stat}, ReturnData: true};
      ( if $api != "" then
          [q("apicount"; "AWS/ApiGateway"; "Count"; [{Name: "ApiId", Value: $api}, {Name: "Stage", Value: "$default"}]; "Sum"),
           q("api4xx"; "AWS/ApiGateway"; "4xx"; [{Name: "ApiId", Value: $api}, {Name: "Stage", Value: "$default"}]; "Sum"),
           q("api5xx"; "AWS/ApiGateway"; "5xx"; [{Name: "ApiId", Value: $api}, {Name: "Stage", Value: "$default"}]; "Sum"),
           q("apilatency"; "AWS/ApiGateway"; "Latency"; [{Name: "ApiId", Value: $api}, {Name: "Stage", Value: "$default"}]; "p90")]
        else [] end )
      + ( if $service != "" then
          [q("ecscpu"; "AWS/ECS"; "CPUUtilization"; [{Name: "ClusterName", Value: $cluster}, {Name: "ServiceName", Value: $service}]; "Average"),
           q("ecsmem"; "AWS/ECS"; "MemoryUtilization"; [{Name: "ClusterName", Value: $cluster}, {Name: "ServiceName", Value: $service}]; "Average")]
        else [] end )')"
    if [ "$(jq 'length' <<<"$QUERIES")" -eq 0 ]; then
      sc_skip cloudwatch-export "(no API or service in the $ENV_NAME outputs)"
    else
      # Each attempt writes a fresh file; only a complete, successful attempt is copied.
      TMP_DIR="$(umask 077 && mktemp -d)"
      if sc_retry_to "$TMP_DIR/metrics.json" 3 5 sc_timeout "$AWS_TIMEOUT" aws cloudwatch get-metric-data --region "$REGION" \
        --start-time "$START" --end-time "$NOW" --metric-data-queries "$QUERIES" --output json; then
        copy_redacted "$TMP_DIR/metrics.json" "cloudwatch/$ENV_NAME-metrics.json"
        sc_ok cloudwatch-export
      else
        sc_fail cloudwatch-export "$SC_EXIT_FAILED"
        CW_FAILED=1
      fi
      rm -f -- "$TMP_DIR/metrics.json"
      rmdir -- "$TMP_DIR" 2>/dev/null || true
    fi
  fi
fi

sc_step manifest
(CDPATH='' cd -P -- "$OUT" && find . -type f ! -name SHA256SUMS ! -name MANIFEST.json -print0 | LC_ALL=C sort -z | xargs -0 shasum -a 256) >"$OUT/SHA256SUMS.tmp" || true
mv -f "$OUT/SHA256SUMS.tmp" "$OUT/SHA256SUMS"
jq -R -s --arg c "$COMMIT" --arg at "$(sc_utc_now)" --arg s3 "$S3_URI" '
  {schema: "scholarchain-evidence-archive.v1", commit: $c, built_at_utc: $at, redacted: true,
   redaction: ["arn", "aws-access-key-id", "presigned-url-secrets", "account-id-12-digit", "ipv4", "ipv6"],
   upload: (if $s3 == "" then null else $s3 end),
   files: [split("\n")[] | select(length > 0) | capture("^(?<sha256>[0-9a-f]{64})  (?<path>.*)$")]}' \
  "$OUT/SHA256SUMS" >"$OUT/MANIFEST.json"
sc_log "files=$(jq '.files | length' "$OUT/MANIFEST.json") manifest=$OUT/MANIFEST.json"
sc_ok manifest

if [ -n "$S3_URI" ]; then
  sc_step upload-s3
  sc_need aws
  if sc_timeout "$UPLOAD_TIMEOUT" aws s3 cp --recursive --only-show-errors "$OUT" "${S3_URI%/}/$COMMIT/"; then
    sc_ok upload-s3
    sc_log "uploaded to ${S3_URI%/}/$COMMIT/"
  else
    sc_die "$SC_EXIT_FAILED" "upload to $S3_URI failed; the local archive is complete at $OUT"
  fi
else
  sc_skip upload-s3 "(no --upload-s3; local only)"
fi

[ "$CW_FAILED" -eq 0 ] || sc_die "$SC_EXIT_FAILED" "the CloudWatch export failed; the rest of the archive is at $OUT"
sc_log "ARCHIVED commit=$COMMIT at $OUT (review before sharing: redaction is pattern-based)"
