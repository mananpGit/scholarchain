#!/usr/bin/env bash
# test-stop.sh -- Stop hook (main session / orchestrator)
#
# FLOOR INVARIANT (test-stop hook). The orchestrator may not finish a turn while
# source changes are unverified by a passing test suite.
#
# Decision table (evaluated in order):
#   1. No source changes relative to HEAD (tracked or untracked) under modules/,
#      tests/, project/, build.sbt, .scalafmt.conf, or any *.scala/*.sbt/*.java file
#      => allow (exit 0). This covers agent-system-only and documentation-only work.
#   2. The exact current source state already passed (fingerprint cache under
#      .git/claude-hooks/) => allow.
#   3. build.sbt absent, or sbt not on PATH => there is no test suite to run.
#      First stop attempt: BLOCK once (exit 2) with an explanation so the agent
#      reports the change as UNVERIFIED and routes build setup to build-engineer.
#      Repeat attempt in the same stop cycle (stop_hook_active=true): allow, with an
#      "UNVERIFIED" system message. This is the bootstrap path; it cannot loop forever.
#   4. Otherwise run `sbt -batch check` if a `check` command alias is defined in the
#      build, else `sbt -batch test`. Pass => cache fingerprint, allow.
#      Fail => BLOCK (exit 2) with the tail of the output, every time, regardless of
#      stop_hook_active. Test failures are never waived by this hook; the agent must
#      route the fix to the owning agent or the human must interrupt.
#      Exception to running sbt, never to blocking: if every non-ignored file, HEAD, and the
#      listed Java and sbt settings match the last completed failed run, less than 24 hours
#      old, BLOCK with that run's summary instead of rerunning. Ignored files and other machine
#      state are not compared. Only a failure is reused. Anything uncertain runs the full check.
# The Stop hook timeout in .claude/settings.json bounds a single sbt run.

set -u
INPUT="$(cat)"
PROJ="${CLAUDE_PROJECT_DIR:-$(pwd)}"; PROJ="${PROJ%/}"
cd "$PROJ" 2>/dev/null || exit 0

ACTIVE="false"
if command -v jq >/dev/null 2>&1; then
  ACTIVE="$(printf '%s' "$INPUT" | jq -r '.stop_hook_active // false' 2>/dev/null || echo false)"
fi

git rev-parse --is-inside-work-tree >/dev/null 2>&1 || exit 0

SRC_PATHSPEC="modules tests project build.sbt .scalafmt.conf *.scala *.sbt *.java"
# shellcheck disable=SC2086
CHANGED="$( { git diff --name-only HEAD -- $SRC_PATHSPEC 2>/dev/null; git ls-files --others --exclude-standard -- $SRC_PATHSPEC 2>/dev/null; } | sort -u)"
[ -z "$CHANGED" ] && exit 0

GITDIR="$(git rev-parse --git-dir)"
CACHE_DIR="$GITDIR/claude-hooks"
# shellcheck disable=SC2086
FP="$( { git diff HEAD -- $SRC_PATHSPEC 2>/dev/null; printf '%s\n' "$CHANGED" | while IFS= read -r f; do [ -f "$f" ] && git hash-object -- "$f"; done; } | shasum -a 256 | cut -d' ' -f1)"
if [ -f "$CACHE_DIR/last-pass" ] && [ "$(cat "$CACHE_DIR/last-pass")" = "$FP" ]; then
  exit 0
fi

NCHANGED="$(printf '%s\n' "$CHANGED" | wc -l | tr -d ' ')"

if [ ! -f build.sbt ] || ! command -v sbt >/dev/null 2>&1; then
  if [ ! -f build.sbt ]; then WHY="build.sbt does not exist yet (build-engineer owns it)"; else WHY="sbt is not on PATH"; fi
  if [ "$ACTIVE" = "true" ]; then
    command -v jq >/dev/null 2>&1 && jq -cn --arg m "test-stop: UNVERIFIED. $NCHANGED source file(s) changed but tests could not run: $WHY. Completion allowed only because no test suite exists; the change must be reported as UNVERIFIED." '{systemMessage:$m}'
    exit 0
  fi
  printf 'test-stop: %s source file(s) changed but `sbt check` cannot run: %s.\nDo not claim the work is done. Report it as UNVERIFIED and route build setup to build-engineer through the orchestrator. You may stop after stating this; the hook will allow the next stop attempt with an UNVERIFIED notice.\nChanged:\n%s\n' "$NCHANGED" "$WHY" "$(printf '%s\n' "$CHANGED" | head -20)" >&2
  exit 2
fi

if grep -Eqs 'addCommandAlias\([[:space:]]*"check"' build.sbt project/*.sbt project/*.scala 2>/dev/null; then
  TARGET="check"
else
  TARGET="test"
fi

# Prints a hash of everything non-ignored in the tree: HEAD, the tools and options sbt would
# use, and each path with its type, executable bit, and content. Prints nothing and returns
# non-zero if any of it cannot be read, so the caller runs the full check.
tree_fingerprint() {
  (
    set -o pipefail
    nl='
'
    head_sha="$(git rev-parse HEAD)" || exit 1
    printf 'head %s\n' "$head_sha"
    printf 'env %s|%s|%s|%s|%s|%s\n' "${JAVA_HOME:-}" "${SBT_OPTS:-}" "${JAVA_OPTS:-}" "${JAVA_TOOL_OPTIONS:-}" "$(command -v sbt)" "$(command -v java)"
    regular=""; meta=""; count=0
    while IFS= read -r -d '' p; do
      count=$((count+1))
      case "$p" in *"$nl"*) exit 1 ;; esac
      if [ -L "$p" ]; then
        printf 'link %s %s\n' "$p" "$(readlink "$p")"
      elif [ -f "$p" ]; then
        regular="$regular$p$nl"
        if [ -x "$p" ]; then meta="${meta}x$nl"; else meta="${meta}-$nl"; fi
      elif [ ! -e "$p" ]; then
        printf 'gone %s\n' "$p"
      else
        exit 1
      fi
    done < <(git ls-files -co --exclude-standard -z)
    # Every path git lists must have been read, or this hash would not cover the whole tree.
    listed="$(git ls-files -co --exclude-standard -z | tr -dc '\000' | wc -c | tr -d ' ')" || exit 1
    [ "$count" -gt 0 ] && [ "$count" -eq "$listed" ] || exit 1
    if [ -n "$regular" ]; then
      hashes="$(printf '%s' "$regular" | git hash-object --no-filters --stdin-paths)" || exit 1
      [ "$(printf '%s\n' "$hashes" | wc -l)" -eq "$(printf '%s' "$regular" | wc -l)" ] || exit 1
      printf '%s' "$regular" | paste - /dev/fd/3 /dev/fd/4 3<<EOF3 4<<EOF4
$meta
EOF3
$hashes
EOF4
    fi
  ) | shasum -a 256 | cut -d' ' -f1
  [ "${PIPESTATUS[0]}" -eq 0 ]
}

FAIL_STATE="$CACHE_DIR/last-failure"
TREE_FP="$(tree_fingerprint)" || TREE_FP=""
case "$TREE_FP" in *[!0-9a-f]*) TREE_FP="" ;; esac
[ "${#TREE_FP}" -eq 64 ] || TREE_FP=""

# State file: "v1 <tree fingerprint> <target> <epoch> <sha256 of the rest>", then when it ran,
# then the summary. Any mismatch or damage means the file is ignored. A result is reused for at
# most 24 hours, so a flake does not outlive its day.
if [ -n "$TREE_FP" ] && [ -f "$FAIL_STATE" ]; then
  STATE_HEAD="$(head -1 "$FAIL_STATE" 2>/dev/null)"
  STATE_BODY="$(tail -n +2 "$FAIL_STATE" 2>/dev/null)"
  STATE_EPOCH="$(printf '%s' "$STATE_HEAD" | cut -d' ' -f4)"
  case "$STATE_EPOCH" in ""|*[!0-9]*) STATE_AGE=-1 ;; *) STATE_AGE=$(( $(date +%s) - STATE_EPOCH )) ;; esac
  if [ "$STATE_AGE" -ge 0 ] && [ "$STATE_AGE" -lt 86400 ] && [ "$STATE_HEAD" = "v1 $TREE_FP $TARGET $STATE_EPOCH $(printf '%s' "$STATE_BODY" | shasum -a 256 | cut -d' ' -f1)" ] && [ -n "$STATE_BODY" ]; then
    printf 'test-stop: `sbt %s` was NOT rerun. This is a PREVIOUS RESULT from a run at %s. No non-ignored file, HEAD, or listed Java or sbt setting has changed since that run. Ignored files, other machine state, and flaky or transient causes are not compared, so this result may no longer hold.\nCompletion is blocked until the suite passes. Route the fix to the agent that owns the failing module (docs/agents.md); do not weaken or delete tests. Any change to a non-ignored file runs the full check again, and so does a result older than 24 hours. A human can force a rerun by deleting %s.\nOutput of that run:\n%s\n' "$TARGET" "$(printf '%s\n' "$STATE_BODY" | head -1)" "$FAIL_STATE" "$(printf '%s\n' "$STATE_BODY" | tail -n +2)" >&2
    exit 2
  fi
fi

LOG="$CACHE_DIR/last-run.log"
mkdir -p "$CACHE_DIR"
SBT_RC=0
sbt -batch -no-colors "$TARGET" >"$LOG" 2>&1 || SBT_RC=$?
if [ "$SBT_RC" -eq 0 ]; then
  printf '%s' "$FP" >"$CACHE_DIR/last-pass"
  rm -f "$FAIL_STATE"
  exit 0
fi

# Record for reuse only a run that finished and reported failing, on a tree that did not change
# while it ran. A signal gives another exit code, and a crash or a lost sbt server lock never
# prints sbt's closing line. If the hook itself is killed, none of this runs.
if [ "$SBT_RC" -eq 1 ] && [ -n "$TREE_FP" ] && grep -Eq '^\[error\] Total time:' "$LOG" && [ "$(tree_fingerprint)" = "$TREE_FP" ]; then
  STATE_BODY="$(date '+%Y-%m-%d %H:%M:%S %Z')
$(tail -40 "$LOG")"
  printf 'v1 %s %s %s %s\n%s\n' "$TREE_FP" "$TARGET" "$(date +%s)" "$(printf '%s' "$STATE_BODY" | shasum -a 256 | cut -d' ' -f1)" "$STATE_BODY" >"$FAIL_STATE.tmp" && mv "$FAIL_STATE.tmp" "$FAIL_STATE"
fi

NOTE=""
[ "$TARGET" = "test" ] && NOTE=" (no 'check' alias found in the build; ran 'sbt test'. build-engineer must define 'sbt check' as the definition of done.)"
printf 'test-stop: `sbt %s` FAILED after source changes%s.\nCompletion is blocked until the suite passes. Route the fix to the agent that owns the failing module (docs/agents.md); do not weaken or delete tests.\nLast output:\n%s\n' "$TARGET" "$NOTE" "$(tail -40 "$LOG")" >&2
exit 2
