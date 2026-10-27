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

LOG="$CACHE_DIR/last-run.log"
mkdir -p "$CACHE_DIR"
if sbt -batch -no-colors "$TARGET" >"$LOG" 2>&1; then
  printf '%s' "$FP" >"$CACHE_DIR/last-pass"
  exit 0
fi

NOTE=""
[ "$TARGET" = "test" ] && NOTE=" (no 'check' alias found in the build; ran 'sbt test'. build-engineer must define 'sbt check' as the definition of done.)"
printf 'test-stop: `sbt %s` FAILED after source changes%s.\nCompletion is blocked until the suite passes. Route the fix to the agent that owns the failing module (docs/agents.md); do not weaken or delete tests.\nLast output:\n%s\n' "$TARGET" "$NOTE" "$(tail -40 "$LOG")" >&2
exit 2
