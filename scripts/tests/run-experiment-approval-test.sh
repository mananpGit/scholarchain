#!/usr/bin/env bash
# shellcheck disable=SC2329 # the case_* functions are called indirectly by run_case "$fn"
# scripts/tests/run-experiment-approval-test.sh -- self-test of the approval and manifest checks in
# scripts/run-experiment.sh. Owner: infra-engineer. Non-interactive. Bash 3.2 compatible.
#
# Every case builds its own throwaway git repository under one mktemp directory, copies the runner
# and scripts/lib/common.sh into it, adds the files sc_init and the runner need (infra/scripts/,
# datasets/dataset-manifest.yaml, a no-op command experiments/noop.sh), commits fixture manifests
# there as a local test author, and runs the runner with --mode check, so no experiment command
# runs. Nothing is committed in, or written to, the real repository. No network or AWS call.
# The temporary directory is removed on exit.
#
# Each case runs in its own subshell with set -e. A failed assertion or an unexpected error in a
# case's own setup is recorded as "CASE <id> FAIL rc=<n> ..." and the next case still runs. The
# subshell does not inherit the EXIT trap, so only the top-level shell removes the directory.
#
# Cases (expected exit code; 3 = refused):
#   1  pass: body unchanged, only the approval block added in a later commit         0
#   2  a non-approval field changed after approved_commit                             3
#   3  approved_commit is not an ancestor of HEAD                                     3
#   4  the manifest is absent at approved_commit                                      3
#   5a the manifest at HEAD is not an object                                          3
#   5b the manifest at HEAD is empty                                                  3
#   5c the manifest at approved_commit is not an object                               3
#   6  the file holds several JSON values                                             3
#   7a cloud manifest without cost_approved                                           3
#   7b cloud manifest without region                                                  3
#   8  dirty tree                                                                     3
#   N10a key order and whitespace changed, approval added                             0
#   N10b approval absent at approved_commit, first at HEAD with keys reordered        0
#   N10c nested parameters.approval changed after approved_commit                     3
#   N10d top-level cost_approved moved into the approval block                        3
#   N10d2 top-level region added after approved_commit                                3
#   N10e several JSON values at approved_commit only                                  3
#   N1  id with an embedded newline                                                   3
#   N5a approval.approved is the string "true"                                        3
#   N5b approval.approved_by is a number                                              3
#   N3  dirty tree with status.showUntrackedFiles=no                                  3
#   N4  GIT_DIR exported to another throwaway repository (that repository unchanged)  3
#   RX1 a file under experiments/collectors/ changed after approved_commit            3
#   RX1b a helper under experiments/failure-recovery/ changed after approved_commit   3
#   RX2a a command element holds a newline                                            3
#   RX2b a command element holds a NUL                                                3
#   RX3a GIT_CONFIG_COUNT=1 exported                                                  3
#   RX3b GIT_CONFIG_KEY_0 exported                                                    3
#   RX5a --mode run; the fixture writes raw/<id>/<run>/SHA256SUMS: run.json records the
#        output folder relative to the data root and that file's sha256; no absolute path  0
#   RX5b --mode run; experiments/noop.sh writes nothing: sha256sums [] plus a warning      0
#   RX6 a file under packaging/ added after git_commit_under_test                     3
#   PH1 a price placeholder <P_...> nested in a parameters array                     3
#   PH2 a placeholder <MAX_USD> in a resource_limits string                           3
#   PH3 pass: <git-sha>, <X> outside parameters and resource_limits, an upper-case
#       object key, and resolved prices                                               0
# RX5a and RX5b are the only cases that use --mode run. Their commands write only under the
# output folder of a data root inside the work directory.
# Case 5c also requires exactly one "==> [FAIL]" line in the runner output.
#
# Git isolation: GIT_DIR and related variables are unset, system and global config are off
# (GIT_CONFIG_NOSYSTEM, GIT_CONFIG_GLOBAL=/dev/null, HOME and XDG_CONFIG_HOME under the work
# directory), and every git call refuses unless its repository is under the work directory.
#
# Usage: scripts/tests/run-experiment-approval-test.sh
# Exit codes: 0 all cases passed, 1 one or more cases failed, 3 prerequisites missing.

set -Eeuo pipefail

SELF_DIR="$(dirname -- "${BASH_SOURCE[0]}")"
SRC_RUNNER="$SELF_DIR/../run-experiment.sh"
SRC_COMMON="$SELF_DIR/../lib/common.sh"
[ -f "$SRC_RUNNER" ] && [ -f "$SRC_COMMON" ] || { echo "runner or common.sh not found next to $SELF_DIR" >&2; exit 3; }
for t in git jq shasum mktemp; do
  command -v "$t" >/dev/null 2>&1 || { echo "$t is not installed" >&2; exit 3; }
done

# Git isolation: no inherited repository redirection, and no system or user git config (hooks,
# signing, aliases, status settings). GIT_CONFIG_GLOBAL needs git 2.32+; HOME and
# XDG_CONFIG_HOME are also pointed into the work directory below, which covers older git.
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_COMMON_DIR \
  GIT_CONFIG_PARAMETERS GIT_CONFIG_COUNT GIT_NO_REPLACE_OBJECTS GIT_REPLACE_REF_BASE
for v in $(printenv | sed -n 's/^\(GIT_CONFIG_KEY_[0-9][0-9]*\)=.*/\1/p; s/^\(GIT_CONFIG_VALUE_[0-9][0-9]*\)=.*/\1/p'); do
  unset "$v"
done
export GIT_CONFIG_NOSYSTEM=1
export GIT_CONFIG_GLOBAL=/dev/null

WORK="$(mktemp -d)"
trap 'rm -rf -- "$WORK"' EXIT
mkdir -p "$WORK/home/.config"
ORIG_HOME="${HOME:-}"
export HOME="$WORK/home"
export XDG_CONFIG_HOME="$WORK/home/.config"

REL="experiments/manifests/selftest-approval.json"
R=""
BASE=""
PASSED_IDS=""
FAILED_IDS=""

# in_work: refuse any git call whose repository is not a throwaway repository under $WORK.
in_work() {
  case "$R" in
    "$WORK"/?*) return 0 ;;
    *) echo "refusing git outside the work directory (R='$R')" >&2; return 97 ;;
  esac
}
g() { in_work && git -C "$R" -c core.hooksPath=/dev/null -c commit.gpgsign=false "$@"; }
commit() { in_work && g add -A && g commit -q -m "$1" && g rev-parse HEAD; }

# put: write stdin to the manifest path. Recreates the manifests directory first, because git
# removes it when a checkout leaves it empty (case 3), and any later write would then fail.
put() { mkdir -p "$(dirname "$R/$REL")" && cat >"$R/$REL"; }

# new_repo NAME: fresh repository with the runner, its library and the base fixtures; sets R, BASE.
new_repo() {
  R="$WORK/$1"
  in_work
  mkdir -p "$R/scripts/lib" "$R/infra/scripts" "$R/experiments/manifests" "$R/datasets"
  git init -q "$R"
  g symbolic-ref HEAD refs/heads/main
  g config user.name "approval-selftest"
  g config user.email "approval-selftest@example.invalid"
  cp -- "$SRC_RUNNER" "$R/scripts/run-experiment.sh"
  cp -- "$SRC_COMMON" "$R/scripts/lib/common.sh"
  chmod 755 "$R/scripts/run-experiment.sh"
  : >"$R/infra/scripts/.keep"
  printf 'manifest_version: "selftest-v1"\n' >"$R/datasets/dataset-manifest.yaml"
  printf '#!/usr/bin/env bash\nexit 0\n' >"$R/experiments/noop.sh"
  chmod 755 "$R/experiments/noop.sh"
  BASE="$(commit base)"
}

# manifest HYPOTHESIS ENVIRONMENT REGION APPROVAL_JSON -> stdout (one JSON object)
manifest() {
  jq -n --arg h "$1" --arg env "$2" --arg region "$3" --arg ut "$BASE" --argjson ap "$4" '
    {schema: "scholarchain-experiment-manifest.v1", id: "selftest-approval", hypothesis: $h,
     git_commit_under_test: $ut, dataset_manifest_version: "selftest-v1", environment: $env,
     command: ["experiments/noop.sh"], parameters: {}, seed: 1, metrics: ["m"],
     stopping_rule: "once", resource_limits: {max_wall_seconds: 60}, metric_locations: ["stdout"]}
    + (if $region != "" then {region: $region} else {} end)
    + (if $ap == null then {} else {approval: $ap} end)'
}

# approval COMMIT COST_APPROVED(true|false) -> stdout
approval() {
  jq -n --arg c "$1" --argjson cost "$2" \
    '{approved: true, approved_by: "selftest", approved_commit: $c} + (if $cost then {cost_approved: true} else {} end)'
}

# expect CASE WANT_RC WANT_TEXT [WANT_FAIL_LINES]: run the runner in check mode in $R, print the
# result line, and leave a marker so run_case knows the assertion itself reported. With
# WANT_FAIL_LINES, the output must also hold exactly that many "==> [FAIL]" lines. Returns 1 on a
# failed assertion.
expect() {
  local name="$1" want_rc="$2" want_text="$3" want_fails="${4:-}" out rc fails ok=1
  set +e
  out="$("$R/scripts/run-experiment.sh" --manifest "$REL" --mode check 2>&1)"
  rc=$?
  fails="$(printf '%s\n' "$out" | grep -c '^==> \[FAIL\]')"
  set -e
  : >"$WORK/.reported-$name"
  [ "$rc" = "$want_rc" ] || ok=0
  printf '%s' "$out" | grep -F -- "$want_text" >/dev/null || ok=0
  if [ -n "$want_fails" ] && [ "$fails" != "$want_fails" ]; then ok=0; fi
  if [ "$ok" = 1 ]; then
    printf 'CASE %-3s PASS rc=%s\n' "$name" "$rc"
    return 0
  fi
  printf 'CASE %-3s FAIL rc=%s (runner exit; want rc %s and text: %s; FAIL lines %s, want %s)\n' \
    "$name" "$rc" "$want_rc" "$want_text" "$fails" "${want_fails:-any}"
  printf '%s\n' "$out" | sed 's/^/    | /'
  return 1
}

# run_case ID FUNCTION: run one case in a subshell with set -e; record PASS or FAIL and continue.
run_case() {
  local id="$1" fn="$2" rc
  set +e
  (
    set -e
    "$fn"
  )
  rc=$?
  set -e
  if [ "$rc" -eq 0 ]; then
    PASSED_IDS="$PASSED_IDS $id"
    return 0
  fi
  if [ ! -e "$WORK/.reported-$id" ]; then
    printf 'CASE %-3s FAIL rc=%s (setup error before the runner was called; see the output above)\n' "$id" "$rc"
  fi
  FAILED_IDS="$FAILED_IDS $id"
  return 0
}

# Case 1: manifest committed without approval, then only the approval added.
case_1() {
  new_repo c1
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  expect 1 0 "APPROVED id=selftest-approval"
}

# Case 2: a non-approval field (hypothesis) changed together with the approval.
case_2() {
  new_repo c2
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "changed" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  expect 2 3 "changed after approval.approved_commit"
}

# Case 3: approved_commit on a side branch, not an ancestor of HEAD.
case_3() {
  new_repo c3
  g checkout -q -b side
  manifest "h" local "" null | put
  SIDE="$(commit side-manifest)"
  g checkout -q main
  # Leaving side removed the now-empty experiments/manifests/ directory.
  mkdir -p "$(dirname "$R/$REL")"
  manifest "h" local "" "$(approval "$SIDE" false)" | put
  commit approve >/dev/null
  expect 3 3 "approval.approved_commit is not an ancestor of HEAD"
}

# Case 4: approved_commit is the base commit, which has no manifest.
case_4() {
  new_repo c4
  manifest "h" local "" "$(approval "$BASE" false)" | put
  commit approve >/dev/null
  expect 4 3 "the manifest does not exist in approval.approved_commit"
}

# Case 5a: the manifest at HEAD is a JSON array.
case_5a() {
  new_repo c5a
  printf '[1]\n' | put
  commit manifest >/dev/null
  expect 5a 3 "must hold exactly one JSON value"
}

# Case 5b: the manifest at HEAD is empty.
case_5b() {
  new_repo c5b
  put </dev/null
  commit manifest >/dev/null
  expect 5b 3 "must hold exactly one JSON value"
}

# Case 5c: valid at HEAD, but not an object at approved_commit.
case_5c() {
  new_repo c5c
  printf '[1]\n' | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  expect 5c 3 "cannot read the manifest at approval.approved_commit" 1
}

# Case 6: two JSON objects in one file.
case_6() {
  new_repo c6
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  {
    manifest "h" local "" "$(approval "$C1" false)"
    manifest "h" local "" "$(approval "$C1" false)"
  } | put
  commit approve >/dev/null
  expect 6 3 "must hold exactly one JSON value"
}

# Case 7a: cloud manifest with region but without cost_approved.
case_7a() {
  new_repo c7a
  manifest "h" cloud "us-east-2" null | put
  C1="$(commit manifest)"
  manifest "h" cloud "us-east-2" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  expect 7a 3 "approval.cost_approved must be true"
}

# Case 7b: cloud manifest with cost_approved but without region.
case_7b() {
  new_repo c7b
  manifest "h" cloud "" null | put
  C1="$(commit manifest)"
  manifest "h" cloud "" "$(approval "$C1" true)" | put
  commit approve >/dev/null
  expect 7b 3 "region is required for a cloud experiment"
}

# Case 8: a valid approval (as case 1) but an untracked file makes the tree dirty.
case_8() {
  new_repo c8
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  : >"$R/experiments/untracked.txt"
  expect 8 3 "the git tree is dirty"
}

# Case N10a: key order and whitespace changed (compact, keys reversed), plus the approval added.
case_N10a() {
  new_repo n10a
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | jq -c 'to_entries | reverse | from_entries' | put
  commit approve >/dev/null
  expect N10a 0 "APPROVED id=selftest-approval"
}

# Case N10b: no approval at approved_commit; at HEAD the approval comes first, its own keys and
# the body keys in reversed order.
case_N10b() {
  new_repo n10b
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" null |
    jq --argjson ap "$(approval "$C1" false)" '{approval: ($ap | to_entries | reverse | from_entries)} + (to_entries | reverse | from_entries)' |
    put
  commit approve >/dev/null
  expect N10b 0 "APPROVED id=selftest-approval"
}

# Case N10c: a nested key named approval (parameters.approval) changed after approved_commit.
case_N10c() {
  new_repo n10c
  manifest "h" local "" null | jq '.parameters.approval = {level: 1}' | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | jq '.parameters.approval = {level: 2}' | put
  commit approve >/dev/null
  expect N10c 3 "changed after approval.approved_commit"
}

# Case N10d: a top-level cost_approved at approved_commit moved into the approval block at HEAD.
case_N10d() {
  new_repo n10d
  manifest "h" local "" null | jq '.cost_approved = true' | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" true)" | put
  commit approve >/dev/null
  expect N10d 3 "changed after approval.approved_commit"
}

# Case N10d2: a top-level region added at HEAD, after approved_commit.
case_N10d2() {
  new_repo n10d2
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "us-east-2" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  expect N10d2 3 "changed after approval.approved_commit"
}

# Case N10e: two JSON values at approved_commit only; a valid manifest at HEAD.
case_N10e() {
  new_repo n10e
  {
    manifest "h" local "" null
    manifest "h" local "" null
  } | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  expect N10e 3 "cannot read the manifest at approval.approved_commit"
}

# Case N1: an id with an embedded newline (the second line would escape the data root).
case_N1() {
  new_repo n1
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | jq '.id = "abc\n/../../../x"' | put
  commit approve >/dev/null
  expect N1 3 "id must match"
}

# Case N5a: approval.approved is the string "true", not the boolean.
case_N5a() {
  new_repo n5a
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false | jq '.approved = "true"')" | put
  commit approve >/dev/null
  expect N5a 3 "approval.approved must be the boolean true"
}

# Case N5b: approval.approved_by is a number, not a string.
case_N5b() {
  new_repo n5b
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false | jq '.approved_by = 42')" | put
  commit approve >/dev/null
  expect N5b 3 "approval.approved_by must be a non-empty string"
}

# Case N3: as case 8, with status.showUntrackedFiles=no set in the throwaway repository.
case_N3() {
  new_repo n3
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  g config status.showUntrackedFiles no
  : >"$R/experiments/untracked.txt"
  expect N3 3 "the git tree is dirty"
}

# Case N4: GIT_DIR exported to point at another throwaway repository under $WORK. The runner must
# refuse, and the other repository must be unchanged (same HEAD, same commit count, clean).
case_N4() {
  local other other_head other_count rc_e=0
  new_repo n4other
  other="$R"
  other_head="$(g rev-parse HEAD)"
  other_count="$(g rev-list --count HEAD)"
  new_repo n4
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  export GIT_DIR="$other/.git"
  expect N4 3 "GIT_DIR is set" || rc_e=1
  unset GIT_DIR
  R="$other"
  if [ "$(g rev-parse HEAD)" != "$other_head" ] || [ "$(g rev-list --count HEAD)" != "$other_count" ] ||
    [ -n "$(g status --porcelain --untracked-files=normal)" ]; then
    printf 'CASE %-3s FAIL rc=- (the other throwaway repository changed under GIT_DIR)\n' N4
    return 1
  fi
  return "$rc_e"
}

# Case RX1: a file under experiments/collectors/ changed in the approval commit (body unchanged).
case_RX1() {
  new_repo rx1
  mkdir -p "$R/experiments/collectors"
  printf 'v = 1\n' >"$R/experiments/collectors/collect.py"
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  printf 'v = 2\n' >"$R/experiments/collectors/collect.py"
  commit approve >/dev/null
  expect RX1 3 "pinned experiment code"
}

# Case RX1b: a helper file under experiments/failure-recovery/ (not the command file) changed in
# the approval commit (body unchanged).
case_RX1b() {
  new_repo rx1b
  mkdir -p "$R/experiments/failure-recovery"
  printf 'v = 1\n' >"$R/experiments/failure-recovery/helper.py"
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  printf 'v = 2\n' >"$R/experiments/failure-recovery/helper.py"
  commit approve >/dev/null
  expect RX1b 3 "pinned experiment code"
}

# Case RX2a: a command argument holds a newline (present at approved_commit too).
case_RX2a() {
  new_repo rx2a
  manifest "h" local "" null | jq '.command += ["a\nb"]' | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | jq '.command += ["a\nb"]' | put
  commit approve >/dev/null
  expect RX2a 3 "command elements must not contain a NUL or a newline"
}

# Case RX2b: a command argument holds a NUL.
case_RX2b() {
  new_repo rx2b
  manifest "h" local "" null | jq '.command += ["a\u0000b"]' | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | jq '.command += ["a\u0000b"]' | put
  commit approve >/dev/null
  expect RX2b 3 "command elements must not contain a NUL or a newline"
}

# Case RX3a: GIT_CONFIG_COUNT=1 exported for the runner only (set after setup).
case_RX3a() {
  new_repo rx3a
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  export GIT_CONFIG_COUNT=1
  expect RX3a 3 "GIT_CONFIG_COUNT is set"
}

# Case RX3b: a GIT_CONFIG_KEY_0 variable exported for the runner only.
case_RX3b() {
  new_repo rx3b
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  export GIT_CONFIG_KEY_0=core.fsmonitor
  expect RX3b 3 "GIT_CONFIG_KEY_<n> or GIT_CONFIG_VALUE_<n> variable is set"
}

# run_record CASE WANT_SUMS_PATH: run the runner in --mode run (the fixture command only writes
# under the output folder the runner provides) with a data root under $WORK, then check run.json.
# WANT_SUMS_PATH is the expected SHA256SUMS path relative to the output folder, or "" for none.
run_record() {
  local name="$1" want="$2" data="$WORK/data-$1" out rc runjson outdir want_sha why=""
  set +e
  out="$("$R/scripts/run-experiment.sh" --manifest "$REL" --mode run --data-root "$data" 2>&1)"
  rc=$?
  set -e
  : >"$WORK/.reported-$name"
  runjson="$(find "$data/experiments/selftest-approval" -name run.json -type f | head -n 1)"
  [ "$rc" = 0 ] || why="$why runner rc=$rc;"
  if [ -z "$runjson" ]; then
    why="$why no run.json;"
  else
    outdir="$(jq -r '.output_dir' "$runjson")"
    case "$outdir" in
      experiments/selftest-approval/*/output) ;;
      *) why="$why output_dir '$outdir' is not relative to the data root;" ;;
    esac
    jq -e '.paths_relative_to == "data_root" and (.run_dir | startswith("experiments/selftest-approval/"))' "$runjson" >/dev/null ||
      why="$why run_dir or paths_relative_to wrong;"
    if grep -F -- "$WORK" "$runjson" >/dev/null; then why="$why run.json holds the absolute work/home path;"; fi
    if [ -n "$ORIG_HOME" ] && grep -F -- "$ORIG_HOME" "$runjson" >/dev/null; then why="$why run.json holds the user's home path;"; fi
    if [ -n "$want" ]; then
      want_sha="$(shasum -a 256 -- "$data/$outdir/$want" | awk '{print $1}')"
      jq -e --arg p "$want" --arg s "$want_sha" \
        '.sha256sums == [{path: $p, sha256: $s}] and .sha256sums_warning == null' "$runjson" >/dev/null ||
        why="$why sha256sums is not [{path: $want, sha256: $want_sha}] with no warning;"
    else
      jq -e '.sha256sums == [] and (.sha256sums_warning | type == "string" and length > 0)' "$runjson" >/dev/null ||
        why="$why sha256sums is not [] with a warning;"
    fi
  fi
  if [ -z "$why" ]; then
    printf 'CASE %-3s PASS rc=%s\n' "$name" "$rc"
    return 0
  fi
  printf 'CASE %-3s FAIL rc=%s (%s)\n' "$name" "$rc" "$why"
  printf '%s\n' "$out" | sed 's/^/    | /'
  [ -z "$runjson" ] || sed 's/^/    run.json | /' "$runjson"
  return 1
}

# Case RX5a: the fixture command writes raw/<id>/<run>/SHA256SUMS into the runner's output folder.
case_RX5a() {
  new_repo rx5a
  # shellcheck disable=SC2016 # the fixture's own script text; expanded when the fixture runs
  printf '%s\n' '#!/usr/bin/env bash' 'set -eu' \
    'd="$SCHOLARCHAIN_EXPERIMENT_OUTPUT/raw/selftest-approval/run-1"' 'mkdir -p "$d"' \
    'printf "x\n" >"$d/data.txt"' \
    'printf "%s  data.txt\n" 0000000000000000000000000000000000000000000000000000000000000000 >"$d/SHA256SUMS"' \
    >"$R/experiments/write-sums.sh"
  chmod 755 "$R/experiments/write-sums.sh"
  manifest "h" local "" null | jq '.command = ["experiments/write-sums.sh"]' | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | jq '.command = ["experiments/write-sums.sh"]' | put
  commit approve >/dev/null
  run_record RX5a "raw/selftest-approval/run-1/SHA256SUMS"
}

# Case RX5b: the command (experiments/noop.sh) writes nothing: sha256sums [] plus a warning, and
# run.json is still written.
case_RX5b() {
  new_repo rx5b
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  run_record RX5b ""
}

# Case RX6: a file under packaging/ changed after git_commit_under_test (the base commit). The
# manifest body is unchanged, so only the production-code check can refuse.
case_RX6() {
  new_repo rx6
  manifest "h" local "" null | put
  C1="$(commit manifest)"
  mkdir -p "$R/packaging/services"
  printf 'FROM scratch\n' >"$R/packaging/services/Dockerfile"
  manifest "h" local "" "$(approval "$C1" false)" | put
  commit approve >/dev/null
  expect RX6 3 "production code (modules/, project/, build.sbt, packaging/) changed between"
}

# placeholder_case CASE JQ_EDIT WANT_RC WANT_TEXT: as case 1, with JQ_EDIT applied to the manifest
# at both commits, so the body is unchanged and only the placeholder check can decide.
placeholder_case() {
  new_repo "$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')"
  manifest "h" local "" null | jq "$2" | put
  C1="$(commit manifest)"
  manifest "h" local "" "$(approval "$C1" false)" | jq "$2" | put
  commit approve >/dev/null
  expect "$1" "$3" "$4"
}

# Case PH1: an unresolved price placeholder inside a parameters array element.
case_PH1() {
  placeholder_case PH1 '.parameters.prices = [{ec2: "P_ec2 = <P_EC2_M5_2XLARGE_USD_PER_HOUR> USD/h"}]' 3 "unresolved placeholder(s) in parameters or resource_limits: <P_EC2_M5_2XLARGE_USD_PER_HOUR>"
}

# Case PH2: a placeholder in a resource_limits string.
case_PH2() {
  placeholder_case PH2 '.resource_limits.cost_estimate_usd = "ceiling <MAX_USD>"' 3 "unresolved placeholder(s) in parameters or resource_limits: <MAX_USD>"
}

# Case PH3: nothing unresolved in scope: a lower-case layout name, an upper-case object key,
# resolved prices, and <X> in the hypothesis (outside parameters and resource_limits).
case_PH3() {
  placeholder_case PH3 '.hypothesis = "h <X>" | .parameters = {layout: "jars/<git-sha>/<jar>", "<KEY>": 1, price: "0.384 USD/h"} | .resource_limits.cost_estimate_usd = "about 3.44 USD"' 0 "APPROVED id=selftest-approval"
}

run_case 1 case_1
run_case 2 case_2
run_case 3 case_3
run_case 4 case_4
run_case 5a case_5a
run_case 5b case_5b
run_case 5c case_5c
run_case 6 case_6
run_case 7a case_7a
run_case 7b case_7b
run_case 8 case_8
run_case N10a case_N10a
run_case N10b case_N10b
run_case N10c case_N10c
run_case N10d case_N10d
run_case N10d2 case_N10d2
run_case N10e case_N10e
run_case N1 case_N1
run_case N5a case_N5a
run_case N5b case_N5b
run_case N3 case_N3
run_case N4 case_N4
run_case RX1 case_RX1
run_case RX1b case_RX1b
run_case RX2a case_RX2a
run_case RX2b case_RX2b
run_case RX3a case_RX3a
run_case RX3b case_RX3b
run_case RX5a case_RX5a
run_case RX5b case_RX5b
run_case RX6 case_RX6
run_case PH1 case_PH1
run_case PH2 case_PH2
run_case PH3 case_PH3

echo "SUMMARY passed:${PASSED_IDS:- none} failed:${FAILED_IDS:- none}"
if [ -z "$FAILED_IDS" ]; then
  echo "ALL CASES PASSED"
  exit 0
fi
echo "ONE OR MORE CASES FAILED"
exit 1
