#!/usr/bin/env bash
# scripts/check.sh -- run every local quality gate of the repository and summarise them.
# Owner: infra-engineer. Run by a human (no agent's fence lists scripts/). Non-interactive,
# idempotent, needs NO cloud credentials and makes no AWS, LLM or Docker call. Bash 3.2.
#
# Gates (all run, even after a failure; the summary lists each one):
#   json-config           jq parses .claude/settings.json, .claude/hooks/agent-policy.json, .mcp.json
#   agent-constitution    .claude/hooks/validate-agents.sh --all
#   hook-syntax           bash -n on every .claude/hooks/*.sh
#   sbt-check             sbt check (build.sbt `checkSteps`): module boundaries, version ledger,
#                         image pins, runtime isolation, scalafmtSbtCheck, scalafmtCheckAll,
#                         It/scalafmtCheck, storage/DockerTest/scalafmtCheck, Test/compile,
#                         It/compile, storage/DockerTest/compile, then every Test suite
#                         (markTestRun runs `test`; unit and contract tests, no AWS). One sbt run
#                         covers scalafmt, Test/compile and test, so they are not repeated.
#   dataset-validation    python3 -I datasets/tests/test_datasets.py (manifest schema, sample
#                         checksums, schema and normalisation checks; no network)
#   shell-syntax          bash -n on scripts/*.sh, scripts/lib/*.sh and infra/scripts/**/*.sh
#   shell-lint            the shellcheck linter (-x) on the same files
#   terraform-fmt         terraform fmt -check -recursive infra/terraform
#   terraform-<stack>     terraform init -backend=false, then validate, for every directory
#                         under infra/terraform/ that holds *.tf files (no state is read)
#
# Prerequisites: git, jq, bash, shellcheck, terraform, sbt (with a JDK), python3. A missing
# tool fails its gate. Terraform init downloads providers (network, no credentials).
#
# Usage: scripts/check.sh [--data-root DIR]
#   --data-root DIR   evidence root outside the repository (default: $HOME/scholarchain-data).
#                     Gate logs go to DIR/check/<git sha>/<UTC stamp>/ with summary.json.
#
# Exit codes: 0 every gate passed, 2 usage, 3 refused precondition, 6 one or more gates failed.
#   A gate that hits its wall-clock limit is recorded with exit 124 (137 if KILL was needed after
#   the 30 s grace) and counts as failed, so the script exits 6.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/lib/common.sh"
sc_init check "${BASH_SOURCE[0]}"

readonly SBT_TIMEOUT=5400
readonly TF_TIMEOUT=900
readonly SHORT_TIMEOUT=600

DATA_ROOT="${HOME:?HOME is not set}/scholarchain-data"

usage() {
  sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --data-root) [ -n "${2:-}" ] || sc_die "$SC_EXIT_USAGE" "--data-root needs a value"; DATA_ROOT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; sc_die "$SC_EXIT_USAGE" "unknown argument: $1" ;;
  esac
done

sc_step preflight
sc_need jq shasum
ROOT="$(sc_data_root "$DATA_ROOT")"
RUN_DIR="$ROOT/check/$SC_SHA/$(sc_stamp)"
sc_mkdir_private "$RUN_DIR"
DIRTY=false
sc_is_dirty && DIRTY=true
sc_log "commit=$SC_SHA dirty=$DIRTY logs=$RUN_DIR"
[ "$DIRTY" = false ] || sc_log "WARNING: the tree is dirty; results describe the working tree, not commit $SC_SHA"
sc_ok preflight

RESULTS="$RUN_DIR/results.tsv"
: >"$RESULTS"
FAILED_GATES=0

# gate NAME TIMEOUT CMD...: runs one gate from the repository root, logs it, records the result.
gate() {
  local name="$1" secs="$2" log
  shift 2
  log="$RUN_DIR/$name.log"
  sc_step "$name"
  if ! command -v "$1" >/dev/null 2>&1 && [ ! -x "$SC_REPO/$1" ]; then
    printf '%s\tFAIL\t127\tmissing tool %s\n' "$name" "$1" >>"$RESULTS"
    sc_fail "$name" 127
    sc_log "$1 is not installed"
    FAILED_GATES=$((FAILED_GATES + 1))
    return 0
  fi
  sc_run_logged "$log" "$secs" "$@" >/dev/null
  if [ "$SC_RC" -eq 0 ]; then
    printf '%s\tPASS\t0\t%s\n' "$name" "$log" >>"$RESULTS"
    sc_ok "$name"
  else
    printf '%s\tFAIL\t%s\t%s\n' "$name" "$SC_RC" "$log" >>"$RESULTS"
    sc_fail "$name" "$SC_RC"
    tail -n 30 "$log" | sed 's/^/    /' >&2
    FAILED_GATES=$((FAILED_GATES + 1))
  fi
}

# ---- constitution and configuration
gate json-config "$SHORT_TIMEOUT" jq -e 'true' .claude/settings.json .claude/hooks/agent-policy.json .mcp.json
gate agent-constitution "$SHORT_TIMEOUT" bash .claude/hooks/validate-agents.sh --all

HOOKS=()
for f in "$SC_REPO"/.claude/hooks/*.sh; do
  [ -f "$f" ] && HOOKS+=("${f#"$SC_REPO"/}")
done
if [ "${#HOOKS[@]}" -gt 0 ]; then
  # shellcheck disable=SC2016 # the inner script expands its own arguments
  gate hook-syntax "$SHORT_TIMEOUT" bash -c 'rc=0; for f in "$@"; do if bash -n "$f"; then echo "ok $f"; else echo "bash -n failed: $f"; rc=1; fi; done; exit $rc' hook-syntax "${HOOKS[@]}"
else
  printf 'hook-syntax\tFAIL\t1\tno hook scripts found\n' >>"$RESULTS"
  sc_fail hook-syntax 1
  FAILED_GATES=$((FAILED_GATES + 1))
fi

# ---- build, formatting, compilation and tests (one sbt run; see header)
gate sbt-check "$SBT_TIMEOUT" sbt -Dsbt.server.autostart=false -batch check

# ---- dataset contract and schema validation
gate dataset-validation "$SHORT_TIMEOUT" python3 -I datasets/tests/test_datasets.py

# ---- shell scripts
SCRIPTS=()
while IFS= read -r f; do
  SCRIPTS+=("$f")
done <<EOF
$(git -C "$SC_REPO" ls-files --cached --others --exclude-standard -- 'scripts/*.sh' 'scripts/lib/*.sh' 'infra/scripts/*.sh' | LC_ALL=C sort -u)
EOF
if [ "${#SCRIPTS[@]}" -gt 0 ] && [ -n "${SCRIPTS[0]}" ]; then
  # shellcheck disable=SC2016 # the inner script expands its own arguments
  gate shell-syntax "$SHORT_TIMEOUT" bash -c 'rc=0; for f in "$@"; do if bash -n "$f"; then echo "ok $f"; else echo "bash -n failed: $f"; rc=1; fi; done; exit $rc' shell-syntax "${SCRIPTS[@]}"
  gate shell-lint "$SHORT_TIMEOUT" shellcheck -x "${SCRIPTS[@]}"
else
  printf 'shell-syntax\tFAIL\t1\tno scripts found\n' >>"$RESULTS"
  FAILED_GATES=$((FAILED_GATES + 1))
fi

# ---- terraform (no state, no plan)
gate terraform-fmt "$TF_TIMEOUT" terraform fmt -check -recursive infra/terraform
for dir in "$SC_REPO"/infra/terraform/*/; do
  dir="${dir%/}"
  stack="${dir##*/}"
  ls "$dir"/*.tf >/dev/null 2>&1 || continue
  gate "terraform-init-$stack" "$TF_TIMEOUT" terraform -chdir="infra/terraform/$stack" init -backend=false -input=false -no-color
  gate "terraform-validate-$stack" "$TF_TIMEOUT" terraform -chdir="infra/terraform/$stack" validate -no-color
done

# ---- summary
sc_step summary
printf '%-34s %-5s %s\n' GATE RESULT EXIT
while IFS="$(printf '\t')" read -r name result rc _; do
  printf '%-34s %-5s %s\n' "$name" "$result" "$rc"
done <"$RESULTS"
jq -R -s --arg sha "$SC_SHA" --arg dirty "$DIRTY" --arg run "$RUN_DIR" '
  {schema: "scholarchain-check-summary.v1", commit: $sha, dirty: ($dirty == "true"), log_dir: $run,
   gates: [split("\n")[] | select(length > 0) | split("\t") | {gate: .[0], result: .[1], exit: (.[2] | tonumber), log: .[3]}]}
' "$RESULTS" >"$RUN_DIR/summary.json"
sc_log "summary: $RUN_DIR/summary.json"

if [ "$FAILED_GATES" -ne 0 ]; then
  sc_die "$SC_EXIT_GATES" "$FAILED_GATES gate(s) failed; see the logs in $RUN_DIR"
fi
sc_ok summary
sc_log "ALL GATES PASSED commit=$SC_SHA"
