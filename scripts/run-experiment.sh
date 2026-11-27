#!/usr/bin/env bash
# scripts/run-experiment.sh -- run one APPROVED, committed experiment manifest and record the run
# outside the repository. Owner: infra-engineer (the runner); experiment-engineer owns the
# manifests and the experiment commands under experiments/ and load-tests/. Run by a HUMAN (it
# is in no agent's Bash allowlist). Non-interactive. Bash 3.2 compatible.
#
# Manifest format (JSON, experiments/manifests/<id>.json; jq reads it, so no YAML parser is
# needed). Required fields:
#   {
#     "schema": "scholarchain-experiment-manifest.v1",
#     "id": "<[a-z0-9][a-z0-9-]{2,63}>",
#     "hypothesis": "<text>",
#     "git_commit_under_test": "<40 hex>",       ancestor of HEAD; modules/, project/,
#                                                build.sbt and packaging/ unchanged between it
#                                                and HEAD
#     "dataset_manifest_version": "<string>",    equals manifest_version in
#                                                datasets/dataset-manifest.yaml at HEAD
#     "environment": "local" | "cloud",
#     "region": "<aws region>",                  required for cloud
#     "command": ["experiments/... or load-tests/...", "arg", ...],
#                                                first element: a committed, executable file under
#                                                experiments/ or load-tests/ (no "..")
#     "parameters": {...}, "seed": <int>, "metrics": [...], "stopping_rule": "<text>",
#     "resource_limits": {"max_wall_seconds": <1..86400>, ...any further bounds, recorded},
#     "metric_locations": ["<path or URI>", ...],
#     "approval": {
#       "approved": true,
#       "approved_by": "<human name>",
#       "approved_commit": "<40 hex>",           a commit, ancestor of HEAD, that contains this
#                                                manifest; apart from the approval block it is
#                                                unchanged between that commit and HEAD
#       "cost_approved": true                    required when environment = cloud
#     }
#   }
# "Approved" means all of: approval.approved is true, approved_by is set, approved_commit is an
# ancestor of HEAD that contains the manifest, the manifest apart from its approval block is
# unchanged since approved_commit (compared as jq -S 'del(.approval)'), the tree is clean,
# parameters and resource_limits hold no unresolved placeholder (see "Placeholders" below), and
# (cloud) cost_approved is true and region is set. So the human first commits the manifest, then
# commits the approval block that names that first commit. Any later change outside the approval
# block needs a new commit and a new approval naming it. Agents never commit, so a committed
# approval is a human's act. The manifest file must hold exactly one JSON value, an object.
# approved and cost_approved must be the JSON boolean true; approved_by a non-empty string.
# Caveat: the comparison is of jq's parsed values, so it depends on the jq version (this was
# written against jq 1.7.1): number formatting (1, 1.0 and 1e0 may compare equal; integers above
# 2^53 may be rounded), nan/NaN handling, and invalid UTF-8 replaced by U+FFFD can make two
# different files compare equal.
# Validated strings are matched whole-string in jq (\A...\z) and may hold no newline.
# The script refuses (exit 3) if GIT_DIR, GIT_WORK_TREE, GIT_INDEX_FILE, GIT_OBJECT_DIRECTORY,
# GIT_ALTERNATE_OBJECT_DIRECTORIES, GIT_COMMON_DIR, GIT_CONFIG_PARAMETERS, GIT_CONFIG_COUNT,
# any GIT_CONFIG_KEY_<n> or GIT_CONFIG_VALUE_<n>, GIT_NO_REPLACE_OBJECTS or GIT_REPLACE_REF_BASE
# is set. The approval also pins experiments/collectors/, experiments/emr-spark/,
# experiments/hadoop-local/, experiments/failure-recovery/, load-tests/ and the command[0] file:
# any change to them after approved_commit refuses (exit 3). experiments/analysis/ is not pinned.
# Command elements may not contain a NUL or a newline.
# Placeholders: any string value anywhere under parameters or resource_limits that contains an
# unresolved placeholder, <[A-Z][A-Z0-9_]*> (the pattern of experiments/collectors/
# validate_manifest.py, for example <P_EC2_M5_2XLARGE_USD_PER_HOUR>), refuses (exit 3) in
# check-approval, so in both --mode check and --mode run. Object keys and text outside those two
# blocks are not checked; lower-case names such as <git-sha> do not match.
#
# Modes: --mode check (default) validates and prints what would run; --mode run runs it.
# The command runs from the repository root under a wall-clock limit (resource_limits.
# max_wall_seconds) with these environment variables: SCHOLARCHAIN_EXPERIMENT_ID,
# SCHOLARCHAIN_EXPERIMENT_SEED, SCHOLARCHAIN_EXPERIMENT_OUTPUT (the run directory's output/).
# Other limits in resource_limits are recorded; enforcing them is the command's job.
#
# Recorded in <data root>/experiments/<id>/<UTC stamp>/ (never in the repository): run.json
#   (schema scholarchain-experiment-run.v2: commit, manifest sha256, approval, dataset manifest
#   version, environment, Region, resource limits, start and end UTC times, exit code, metric
#   locations, new files under experiments/results/raw/ with sha256; run_dir, output_dir and
#   stdout_log RELATIVE to the data root, so no absolute home path is recorded; sha256sums: every
#   file named SHA256SUMS under the output folder, path relative to the output folder, with its
#   sha256, or [] plus sha256sums_warning when there is none), stdout.log, a copy of the manifest.
#   Raw results of a run live in <output>/raw/<id>/<run>/ until publish_raw.py publishes them.
#
# Prerequisites: clean checkout, git, jq, shasum; whatever the command itself needs; AWS
#   credentials (AWS_PROFILE) for cloud experiments.
# Environment variables read: AWS_PROFILE / AWS_REGION (by the command, if it calls AWS).
#
# Usage: scripts/run-experiment.sh --manifest experiments/manifests/<id>.json [--mode check|run]
#          [--data-root DIR]
#
# Rollback: an experiment changes no deployed resource through this script; raw results are
#   immutable and are never deleted by it.
#
# Exit codes: 0 ok (check passed, or the run's command exited 0), 2 usage, 3 refused (not
#   approved, dirty tree, invalid manifest), 4 the experiment command failed or timed out (a
#   timeout ends the command with 124, or 137 if KILL was needed after the 30 s grace; run.json
#   records it as timed_out = true).

set -Eeuo pipefail

# Git isolation: refuse, before any git call (sc_init runs git), when the environment redirects
# git to another repository, work tree, index or object store. Refusing rather than unsetting
# keeps the operator's intent visible: whoever set these meant some other repository, and the
# approval evidence must name this checkout's commits.
# Also refused: config injected through the environment (GIT_CONFIG_PARAMETERS, GIT_CONFIG_COUNT,
# GIT_CONFIG_KEY_<n>, GIT_CONFIG_VALUE_<n>) and replace-object control (GIT_NO_REPLACE_OBJECTS,
# GIT_REPLACE_REF_BASE), which can change which objects git reads for a commit.
for v in GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_COMMON_DIR \
  GIT_CONFIG_PARAMETERS GIT_CONFIG_COUNT GIT_NO_REPLACE_OBJECTS GIT_REPLACE_REF_BASE; do
  if printenv "$v" >/dev/null 2>&1; then
    printf '[experiment] ERROR: NOT APPROVED OR INVALID: %s is set; unset it (git must use this checkout only)\n' "$v" >&2
    exit 3
  fi
done
# A multi-line value of another variable could look like such a line; that only over-refuses.
if printenv | grep -E '^GIT_CONFIG_(KEY|VALUE)_[0-9]+=' >/dev/null 2>&1; then
  printf '[experiment] ERROR: NOT APPROVED OR INVALID: a GIT_CONFIG_KEY_<n> or GIT_CONFIG_VALUE_<n> variable is set; unset it (git must use this checkout only)\n' >&2
  exit 3
fi

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init experiment "${BASH_SOURCE[0]}"

MANIFEST_ARG=""
MODE="check"
DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"

usage() { sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --manifest) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--manifest needs a value"; MANIFEST_ARG="$2"; shift 2 ;;
    --mode) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--mode needs a value"; MODE="$2"; shift 2 ;;
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done
case "$MODE" in check|run) ;; *) sc_die "$SC_EXIT_USAGE" "--mode must be check or run" ;; esac

refuse() { sc_die "$SC_EXIT_REFUSED" "NOT APPROVED OR INVALID: $*"; }

sc_step preflight
sc_need jq shasum
sc_require_clean_tree
case "$MANIFEST_ARG" in
  experiments/manifests/*.json) ;;
  *) sc_die "$SC_EXIT_USAGE" "--manifest must be a repository-relative path experiments/manifests/<id>.json" ;;
esac
case "$MANIFEST_ARG" in *..*) sc_die "$SC_EXIT_USAGE" "--manifest must not contain '..'" ;; esac
REL_RE='^[A-Za-z0-9._/-]+$'
[[ $MANIFEST_ARG =~ $REL_RE ]] || sc_die "$SC_EXIT_USAGE" "--manifest has characters outside [A-Za-z0-9._/-]"
REL="$MANIFEST_ARG"
M="$SC_REPO/$REL"
[ -f "$M" ] || refuse "manifest $REL not found"
git -C "$SC_REPO" --literal-pathspecs ls-files --error-unmatch -- "$REL" >/dev/null 2>&1 || refuse "manifest $REL is not committed"
jq -s -e 'length == 1 and (.[0] | type == "object")' "$M" >/dev/null 2>&1 ||
  refuse "manifest $REL must hold exactly one JSON value, and it must be an object"
sc_ok preflight

field() { jq -r "$1 // empty" "$M"; }
# jcheck FILTER MESSAGE: refuse unless FILTER is true on the manifest. Values are validated on
# the parsed JSON string, whole-string (\A...\z), before they are read into shell variables: a
# per-line grep would accept "abc\n/../x", and $(...) strips trailing newlines.
jcheck() { jq -e "$1" "$M" >/dev/null 2>&1 || refuse "$2"; }
# Strings that are only logged or compared must still hold no newline.
NO_NL='type == "string" and (test("\n") | not)'

sc_step validate-manifest
jcheck '.schema == "scholarchain-experiment-manifest.v1"' "schema must be scholarchain-experiment-manifest.v1"
jcheck '.id | type == "string" and test("\\A[a-z0-9][a-z0-9-]{2,63}\\z")' "id must match [a-z0-9][a-z0-9-]{2,63} (whole string, no newline)"
ID="$(field .id)" || refuse "cannot read id from the manifest"
jcheck '.hypothesis | type == "string" and length > 0' "hypothesis is required"
jcheck '.stopping_rule | type == "string" and length > 0' "stopping_rule is required"
jq -e '.seed | type == "number"' "$M" >/dev/null || refuse "seed must be a number"
jq -e '.metrics | type == "array" and length > 0' "$M" >/dev/null || refuse "metrics must be a non-empty array"
jq -e '.metric_locations | type == "array" and length > 0' "$M" >/dev/null || refuse "metric_locations must be a non-empty array"
jcheck '.environment == "local" or .environment == "cloud"' "environment must be local or cloud"
ENVIRONMENT="$(field .environment)" || refuse "cannot read environment from the manifest"
jcheck "(.region // \"\") | $NO_NL" "region must be a string without a newline"
REGION="$(field .region)" || refuse "cannot read region from the manifest"
jcheck '.resource_limits.max_wall_seconds | type == "number" and . == floor and . >= 1 and . <= 86400' \
  "resource_limits.max_wall_seconds must be an integer 1..86400"
MAX_WALL="$(jq -r '.resource_limits.max_wall_seconds' "$M")" ||
  refuse "cannot read resource_limits.max_wall_seconds from the manifest"
case "$MAX_WALL" in *[!0-9]*|'') refuse "resource_limits.max_wall_seconds must be an integer" ;; esac

jcheck '.git_commit_under_test | type == "string" and test("\\A[0-9a-f]{40}\\z")' "git_commit_under_test must be a full 40-hex SHA"
UNDER_TEST="$(field .git_commit_under_test)" || refuse "cannot read git_commit_under_test from the manifest"
[ "$(git -C "$SC_REPO" rev-parse --verify -q "$UNDER_TEST^{commit}")" = "$UNDER_TEST" ] || refuse "git_commit_under_test $UNDER_TEST is not a commit"
git -C "$SC_REPO" merge-base --is-ancestor "$UNDER_TEST" HEAD 2>/dev/null || refuse "git_commit_under_test $UNDER_TEST is not an ancestor of HEAD"
# Production code identity: the same paths experiment-engineer's collectors compare in their
# preflight. exit 1 = changed; any other non-zero = git failed; both refuse.
if git -C "$SC_REPO" --literal-pathspecs diff --quiet "$UNDER_TEST" HEAD -- modules project build.sbt packaging; then
  PROD_RC=0
else
  PROD_RC=$?
fi
case "$PROD_RC" in
  0) ;;
  1) refuse "production code (modules/, project/, build.sbt, packaging/) changed between $UNDER_TEST and HEAD; record the new commit in a re-approved manifest" ;;
  *) refuse "git diff of the production code (modules/, project/, build.sbt, packaging/) failed (exit $PROD_RC)" ;;
esac

DS_HAVE="$(sed -n 's/^manifest_version: *"\{0,1\}\([^"]*\)"\{0,1\} *$/\1/p' "$SC_REPO/datasets/dataset-manifest.yaml" | head -n 1)" ||
  refuse "cannot read manifest_version from datasets/dataset-manifest.yaml"
jq -e --arg have "$DS_HAVE" '$have != "" and .dataset_manifest_version == $have' "$M" >/dev/null 2>&1 ||
  refuse "dataset_manifest_version does not equal datasets/dataset-manifest.yaml manifest_version '$DS_HAVE'"

jq -e '.command | type == "array" and length > 0 and all(.[]; type == "string")' "$M" >/dev/null || refuse "command must be a non-empty array of strings"
# Code points, not a regex, so NUL is matched the same way by every jq version.
jcheck '.command | all(.[]; explode | any(. == 0 or . == 10) | not)' "command elements must not contain a NUL or a newline"
jcheck '.command[0] | test("\\A(experiments|load-tests)/[A-Za-z0-9._/-]+\\z") and (contains("..") | not)' \
  "command[0] must be a file under experiments/ or load-tests/, only [A-Za-z0-9._/-], no '..' (whole string, no newline)"
CMD0="$(jq -r '.command[0]' "$M")" || refuse "cannot read command[0] from the manifest"
git -C "$SC_REPO" --literal-pathspecs ls-files --error-unmatch -- "$CMD0" >/dev/null 2>&1 || refuse "command[0] $CMD0 is not committed"
[ -x "$SC_REPO/$CMD0" ] || refuse "command[0] $CMD0 is not executable"
sc_ok validate-manifest

sc_step check-approval
jcheck '.approval.approved == true' "approval.approved must be the boolean true"
jcheck ".approval.approved_by | $NO_NL and length > 0" "approval.approved_by must be a non-empty string without a newline"
APPROVED_BY="$(field .approval.approved_by)" || refuse "cannot read approval.approved_by from the manifest"
jcheck '.approval.approved_commit | type == "string" and test("\\A[0-9a-f]{40}\\z")' "approval.approved_commit must be a full 40-hex SHA"
APPROVED_COMMIT="$(field .approval.approved_commit)" || refuse "cannot read approval.approved_commit from the manifest"
[ "$(git -C "$SC_REPO" rev-parse --verify -q "$APPROVED_COMMIT^{commit}")" = "$APPROVED_COMMIT" ] || refuse "approval.approved_commit is not a commit"
git -C "$SC_REPO" merge-base --is-ancestor "$APPROVED_COMMIT" HEAD 2>/dev/null || refuse "approval.approved_commit is not an ancestor of HEAD"
git -C "$SC_REPO" cat-file -e "$APPROVED_COMMIT:$REL" 2>/dev/null || refuse "the manifest does not exist in approval.approved_commit"
# The approval also pins the experiment code: the collectors, the EMR step renderer, the
# hadoop-local and failure-recovery runners (with any helpers in those directories), the load
# tests and the command file itself must be unchanged between approved_commit and HEAD (the
# production-code pin above is against git_commit_under_test). experiments/analysis/ is not
# pinned (post-run derivation; the runner never executes it). experiments/results/ is excluded:
# it is never listed here, and a command under it is refused. --literal-pathspecs turns off
# pathspec magic; git diff --quiet exits 1 for a difference, and any other non-zero (a git
# failure) also refuses.
case "$CMD0" in experiments/results/*) refuse "command[0] must not be under experiments/results/" ;; esac
if git -C "$SC_REPO" --literal-pathspecs diff --quiet "$APPROVED_COMMIT" HEAD -- \
  experiments/collectors experiments/emr-spark experiments/hadoop-local experiments/failure-recovery \
  load-tests "$CMD0"; then
  PIN_RC=0
else
  PIN_RC=$?
fi
case "$PIN_RC" in
  0) ;;
  1) refuse "pinned experiment code (experiments/collectors/, experiments/emr-spark/, experiments/hadoop-local/, experiments/failure-recovery/, load-tests/, $CMD0) changed after approval.approved_commit; re-approve at the new commit" ;;
  *) refuse "git diff of the pinned experiment code failed (exit $PIN_RC)" ;;
esac
# The manifest, apart from its approval block, must be unchanged since approved_commit. A byte
# comparison could never pass: the approval block names approved_commit, so it cannot be inside
# that same commit. Both sides are normalised with jq -S (sorted keys, one canonical layout);
# any git or jq failure, an empty result, a non-object or more than one JSON value refuses (fail
# closed). HEAD's blob is the checked file, because the tree is clean and the manifest is
# committed (preflight).
manifest_body() {
  git -C "$SC_REPO" cat-file blob "$1:$REL" |
    jq -s -S 'if length == 1 and (.[0] | type == "object") then .[0] | del(.approval) else error("manifest must hold exactly one JSON object") end'
}
APPROVED_BODY="$(manifest_body "$APPROVED_COMMIT")" || refuse "cannot read the manifest at approval.approved_commit as a JSON object"
HEAD_BODY="$(manifest_body HEAD)" || refuse "cannot read the manifest at HEAD as a JSON object"
[ -n "$APPROVED_BODY" ] && [ -n "$HEAD_BODY" ] || refuse "the manifest is empty at approval.approved_commit or at HEAD"
[ "$APPROVED_BODY" = "$HEAD_BODY" ] ||
  refuse "the manifest (outside its approval block) changed after approval.approved_commit; commit the change, then re-approve with an approval block that names that commit"
# No unresolved placeholder in parameters or resource_limits (human decision, Phase 15). The
# pattern is experiments/collectors/validate_manifest.py's PLACEHOLDER, <[A-Z][A-Z0-9_]*>, so the
# validator's warning and this refusal agree; it is matched in every string value (object values
# and array elements at any depth, not object keys), as the validator's placeholders() does, but
# over resource_limits too. Lower-case layout names such as <git-sha> do not match. Text outside
# these two blocks (hypothesis, notes, operator commands) is not checked.
PH_EXPR='[(.parameters, .resource_limits) | .. | strings | scan("<[A-Z][A-Z0-9_]*>")] | unique'
PH_LIST="$(jq -r "$PH_EXPR | join(\" \")" "$M")" || refuse "cannot scan parameters and resource_limits for placeholders"
jcheck "$PH_EXPR | length == 0" "unresolved placeholder(s) in parameters or resource_limits: $PH_LIST; resolve them, commit, and re-approve"
if [ "$ENVIRONMENT" = "cloud" ]; then
  [ -n "$REGION" ] || refuse "region is required for a cloud experiment"
  jcheck '.approval.cost_approved == true' "approval.cost_approved must be true (boolean) for a cloud experiment"
fi
MANIFEST_SHA="$(sc_sha256 "$M")" || refuse "cannot hash the manifest"
sc_log "APPROVED id=$ID by=$APPROVED_BY at_commit=$APPROVED_COMMIT manifest_sha256=$MANIFEST_SHA"
sc_ok check-approval

sc_step plan
sc_log "would run (from the repository root, limit ${MAX_WALL}s): $(jq -r '.command | map(@sh) | join(" ")' "$M")"
sc_log "environment=$ENVIRONMENT region=${REGION:-n/a} commit=$SC_SHA under_test=$UNDER_TEST dataset=$DS_HAVE"
sc_ok plan
if [ "$MODE" = "check" ]; then
  sc_log "CHECK ONLY: nothing was run. Use --mode run to run it."
  exit 0
fi

sc_step run
ROOT="$(sc_data_root "$DATA_ROOT")"
# run.json records paths relative to the data root (RUN_REL), so the absolute data root, which
# usually holds the OS user's home path, never lands in the record.
RUN_REL="experiments/$ID/$(sc_stamp)"
RUN_DIR="$ROOT/$RUN_REL"
sc_mkdir_private "$RUN_DIR/output"
cp -p -- "$M" "$RUN_DIR/manifest.json"
RAW_BEFORE="$RUN_DIR/.raw-before"
git -C "$SC_REPO" ls-files --others --exclude-standard -- experiments/results/raw | LC_ALL=C sort >"$RAW_BEFORE"
CMD=()
while IFS= read -r -d '' a; do CMD+=("$a"); done < <(jq -j '.command[] | ., "\u0000"' "$M")
CMD[0]="$SC_REPO/${CMD[0]}"
START="$(sc_utc_now)"
sc_log "start=$START out=$RUN_DIR"
export SCHOLARCHAIN_EXPERIMENT_ID="$ID"
SCHOLARCHAIN_EXPERIMENT_SEED="$(jq -r '.seed' "$M")"
export SCHOLARCHAIN_EXPERIMENT_SEED
export SCHOLARCHAIN_EXPERIMENT_OUTPUT="$RUN_DIR/output"
sc_run_logged "$RUN_DIR/stdout.log" "$MAX_WALL" "${CMD[@]}"
RC="$SC_RC"
END="$(sc_utc_now)"
if [ "$RC" -eq 0 ]; then sc_ok run; else sc_fail run "$RC"; fi

sc_step record
NEW_RAW="[]"
while IFS= read -r f; do
  [ -n "$f" ] || continue
  NEW_RAW="$(jq -c --arg p "$f" --arg s "$(sc_sha256 "$SC_REPO/$f")" '. + [{path: $p, sha256: $s}]' <<<"$NEW_RAW")"
done < <(git -C "$SC_REPO" ls-files --others --exclude-standard -- experiments/results/raw | LC_ALL=C sort | comm -13 "$RAW_BEFORE" -)
rm -f "$RAW_BEFORE"

# sums_json OUTPUT_DIR: a JSON array of {path, sha256}, one per file named SHA256SUMS anywhere
# under OUTPUT_DIR (the collectors write <output>/raw/<id>/<run>/SHA256SUMS when a run ends;
# experiments/collectors/sc_exp.py RawRun.write_sums). path is relative to OUTPUT_DIR. NUL-separated
# find output, so any file name is handled; sorted by path in jq.
sums_json() {
  local out="$1" f rel sha acc="[]"
  while IFS= read -r -d '' f; do
    rel="${f#"$out"/}"
    sha="$(sc_sha256 "$f")" || sha=""
    acc="$(jq -c --arg p "$rel" --arg s "$sha" '. + [{path: $p, sha256: (if $s == "" then null else $s end)}]' <<<"$acc")" || return 1
  done < <(find "$out" -type f -name SHA256SUMS -print0 2>/dev/null)
  jq -c 'sort_by(.path)' <<<"$acc"
}
# Never fails the record: an error or an empty result is recorded as a warning, and run.json is
# always written.
SUMS_WARN=""
SUMS="$(sums_json "$RUN_DIR/output")" || SUMS=""
if ! jq -e 'type == "array"' >/dev/null 2>&1 <<<"$SUMS"; then
  SUMS="[]"
  SUMS_WARN="could not list the SHA256SUMS files under the output folder"
elif [ "$SUMS" = "[]" ]; then
  SUMS_WARN="no SHA256SUMS file found under the output folder"
fi
[ -z "$SUMS_WARN" ] || sc_log "WARNING: $SUMS_WARN"

jq -n --slurpfile m "$M" --arg sha "$SC_SHA" --arg msha "$MANIFEST_SHA" --arg rel "$REL" \
  --arg start "$START" --arg end "$END" --argjson rc "$RC" --arg region "${REGION:-}" \
  --arg aws_region "${AWS_REGION:-}" --argjson raw "$NEW_RAW" --arg out "$RUN_REL" \
  --argjson sums "$SUMS" --arg sums_warn "$SUMS_WARN" '
  $m[0] as $man |
  {schema: "scholarchain-experiment-run.v2", id: $man.id, commit: $sha,
   git_commit_under_test: $man.git_commit_under_test, manifest: $rel, manifest_sha256: $msha,
   approval: $man.approval, dataset_manifest_version: $man.dataset_manifest_version,
   environment: $man.environment,
   region: (if $region != "" then $region elif $aws_region != "" then $aws_region else null end),
   resource_limits: $man.resource_limits, seed: $man.seed,
   started_at_utc: $start, ended_at_utc: $end, exit_code: $rc,
   timed_out: ($rc == 124 or $rc == 137),
   metric_locations: $man.metric_locations, new_raw_results: $raw,
   paths_relative_to: "data_root",
   run_dir: $out, output_dir: ($out + "/output"), stdout_log: ($out + "/stdout.log"),
   sha256sums: $sums,
   sha256sums_warning: (if $sums_warn == "" then null else $sums_warn end)}' >"$RUN_DIR/run.json"
sc_log "record=$RUN_DIR/run.json"
sc_ok record

[ "$RC" -eq 0 ] || sc_die "$SC_EXIT_FAILED" "the experiment command exited $RC (124 or 137 = wall-clock limit); the run is recorded as failed and must be reported"
sc_log "done id=$ID"
