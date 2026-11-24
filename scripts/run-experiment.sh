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
#     "git_commit_under_test": "<40 hex>",       ancestor of HEAD; modules/, project/ and
#                                                build.sbt unchanged between it and HEAD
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
#                                                manifest byte-for-byte as it is at HEAD
#       "cost_approved": true                    required when environment = cloud
#     }
#   }
# "Approved" means all of: approval.approved is true, approved_by is set, approved_commit is an
# ancestor of HEAD in which the manifest is identical to HEAD's, the tree is clean, and (cloud)
# cost_approved is true. Agents never commit, so a committed approval is a human's act.
#
# Modes: --mode check (default) validates and prints what would run; --mode run runs it.
# The command runs from the repository root under a wall-clock limit (resource_limits.
# max_wall_seconds) with these environment variables: SCHOLARCHAIN_EXPERIMENT_ID,
# SCHOLARCHAIN_EXPERIMENT_SEED, SCHOLARCHAIN_EXPERIMENT_OUTPUT (the run directory's output/).
# Other limits in resource_limits are recorded; enforcing them is the command's job.
#
# Recorded in <data root>/experiments/<id>/<UTC stamp>/ (never in the repository): run.json
#   (commit, manifest sha256, approval, dataset manifest version, environment, Region, resource
#   limits, start and end UTC times, exit code, metric locations, new files under
#   experiments/results/raw/ with sha256), stdout.log, a copy of the manifest.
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
REL="$MANIFEST_ARG"
M="$SC_REPO/$REL"
[ -f "$M" ] || refuse "manifest $REL not found"
git -C "$SC_REPO" ls-files --error-unmatch -- "$REL" >/dev/null 2>&1 || refuse "manifest $REL is not committed"
jq -e 'type == "object"' "$M" >/dev/null 2>&1 || refuse "manifest $REL is not a JSON object"
sc_ok preflight

field() { jq -r "$1 // empty" "$M"; }

sc_step validate-manifest
[ "$(field .schema)" = "scholarchain-experiment-manifest.v1" ] || refuse "schema must be scholarchain-experiment-manifest.v1"
ID="$(field .id)"
printf '%s' "$ID" | grep -Eq '^[a-z0-9][a-z0-9-]{2,63}$' || refuse "id must match [a-z0-9][a-z0-9-]{2,63}"
[ -n "$(field .hypothesis)" ] || refuse "hypothesis is required"
[ -n "$(field .stopping_rule)" ] || refuse "stopping_rule is required"
jq -e '.seed | type == "number"' "$M" >/dev/null || refuse "seed must be a number"
jq -e '.metrics | type == "array" and length > 0' "$M" >/dev/null || refuse "metrics must be a non-empty array"
jq -e '.metric_locations | type == "array" and length > 0' "$M" >/dev/null || refuse "metric_locations must be a non-empty array"
ENVIRONMENT="$(field .environment)"
case "$ENVIRONMENT" in local|cloud) ;; *) refuse "environment must be local or cloud" ;; esac
REGION="$(field .region)"
MAX_WALL="$(jq -r '.resource_limits.max_wall_seconds // empty' "$M")"
case "$MAX_WALL" in *[!0-9]*|'') refuse "resource_limits.max_wall_seconds must be an integer" ;; esac
[ "$MAX_WALL" -ge 1 ] && [ "$MAX_WALL" -le 86400 ] || refuse "resource_limits.max_wall_seconds must be 1..86400"

UNDER_TEST="$(field .git_commit_under_test)"
printf '%s' "$UNDER_TEST" | grep -Eq '^[0-9a-f]{40}$' || refuse "git_commit_under_test must be a full 40-hex SHA"
git -C "$SC_REPO" merge-base --is-ancestor "$UNDER_TEST" HEAD 2>/dev/null || refuse "git_commit_under_test $UNDER_TEST is not an ancestor of HEAD"
git -C "$SC_REPO" diff --quiet "$UNDER_TEST" HEAD -- modules project build.sbt ||
  refuse "production code (modules/, project/, build.sbt) changed between $UNDER_TEST and HEAD; record the new commit in a re-approved manifest"

DS_WANT="$(field .dataset_manifest_version)"
DS_HAVE="$(sed -n 's/^manifest_version: *"\{0,1\}\([^"]*\)"\{0,1\} *$/\1/p' "$SC_REPO/datasets/dataset-manifest.yaml" | head -n 1)"
[ -n "$DS_WANT" ] && [ "$DS_WANT" = "$DS_HAVE" ] || refuse "dataset_manifest_version '$DS_WANT' does not equal datasets/dataset-manifest.yaml manifest_version '$DS_HAVE'"

jq -e '.command | type == "array" and length > 0 and all(.[]; type == "string")' "$M" >/dev/null || refuse "command must be a non-empty array of strings"
CMD0="$(jq -r '.command[0]' "$M")"
case "$CMD0" in
  *..*) refuse "command[0] must not contain '..'" ;;
  experiments/*|load-tests/*) ;;
  *) refuse "command[0] must be a file under experiments/ or load-tests/" ;;
esac
printf '%s' "$CMD0" | grep -Eq '^[A-Za-z0-9._/-]+$' || refuse "command[0] has characters outside [A-Za-z0-9._/-]"
git -C "$SC_REPO" ls-files --error-unmatch -- "$CMD0" >/dev/null 2>&1 || refuse "command[0] $CMD0 is not committed"
[ -x "$SC_REPO/$CMD0" ] || refuse "command[0] $CMD0 is not executable"
sc_ok validate-manifest

sc_step check-approval
[ "$(jq -r '.approval.approved' "$M")" = "true" ] || refuse "approval.approved is not true"
APPROVED_BY="$(field .approval.approved_by)"
[ -n "$APPROVED_BY" ] || refuse "approval.approved_by is empty"
APPROVED_COMMIT="$(field .approval.approved_commit)"
printf '%s' "$APPROVED_COMMIT" | grep -Eq '^[0-9a-f]{40}$' || refuse "approval.approved_commit must be a full 40-hex SHA"
git -C "$SC_REPO" merge-base --is-ancestor "$APPROVED_COMMIT" HEAD 2>/dev/null || refuse "approval.approved_commit is not an ancestor of HEAD"
git -C "$SC_REPO" cat-file -e "$APPROVED_COMMIT:$REL" 2>/dev/null || refuse "the manifest does not exist in approval.approved_commit"
git -C "$SC_REPO" diff --quiet "$APPROVED_COMMIT" HEAD -- "$REL" || refuse "the manifest changed after approval.approved_commit; re-approve it"
if [ "$ENVIRONMENT" = "cloud" ]; then
  [ -n "$REGION" ] || refuse "region is required for a cloud experiment"
  [ "$(jq -r '.approval.cost_approved' "$M")" = "true" ] || refuse "approval.cost_approved must be true for a cloud experiment"
fi
MANIFEST_SHA="$(sc_sha256 "$M")"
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
RUN_DIR="$ROOT/experiments/$ID/$(sc_stamp)"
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
jq -n --slurpfile m "$M" --arg sha "$SC_SHA" --arg msha "$MANIFEST_SHA" --arg rel "$REL" \
  --arg start "$START" --arg end "$END" --argjson rc "$RC" --arg region "${REGION:-}" \
  --arg aws_region "${AWS_REGION:-}" --argjson raw "$NEW_RAW" --arg out "$RUN_DIR" '
  $m[0] as $man |
  {schema: "scholarchain-experiment-run.v1", id: $man.id, commit: $sha,
   git_commit_under_test: $man.git_commit_under_test, manifest: $rel, manifest_sha256: $msha,
   approval: $man.approval, dataset_manifest_version: $man.dataset_manifest_version,
   environment: $man.environment,
   region: (if $region != "" then $region elif $aws_region != "" then $aws_region else null end),
   resource_limits: $man.resource_limits, seed: $man.seed,
   started_at_utc: $start, ended_at_utc: $end, exit_code: $rc,
   timed_out: ($rc == 124 or $rc == 137),
   metric_locations: $man.metric_locations, new_raw_results: $raw,
   output_dir: ($out + "/output"), stdout_log: ($out + "/stdout.log")}' >"$RUN_DIR/run.json"
sc_log "record=$RUN_DIR/run.json"
sc_ok record

[ "$RC" -eq 0 ] || sc_die "$SC_EXIT_FAILED" "the experiment command exited $RC (124 or 137 = wall-clock limit); the run is recorded as failed and must be reported"
sc_log "done id=$ID"
