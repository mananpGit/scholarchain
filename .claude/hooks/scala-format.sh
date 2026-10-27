#!/usr/bin/env bash
# scala-format.sh -- PostToolUse hook (matcher: Write|Edit|MultiEdit)
#
# FLOOR INVARIANT (formatter behaviour). Scope: exactly the file just written, and
# only when it is *.scala, *.sbt, or *.sc inside the repository.
# Behaviour:
#   - formats that single file in place with the scalafmt CLI using the repository's
#     .scalafmt.conf (owned by build-engineer);
#   - no-ops silently (exit 0) when the file is out of scope, when scalafmt is not on
#     PATH, or when .scalafmt.conf does not exist (the current bootstrap state);
#   - never blocks: a scalafmt failure (usually a syntax error) is surfaced to the
#     agent as additional context, and the hook still exits 0.

set -u
INPUT="$(cat)"
command -v jq >/dev/null 2>&1 || exit 0

FILE="$(printf '%s' "$INPUT" | jq -r '.tool_input.file_path // ""' 2>/dev/null)"
[ -z "$FILE" ] && exit 0
PROJ="${CLAUDE_PROJECT_DIR:-$(pwd)}"; PROJ="${PROJ%/}"

case "$FILE" in
  *.scala|*.sbt|*.sc) ;;
  *) exit 0 ;;
esac
case "$FILE" in "$PROJ"/*) ;; /*) exit 0 ;; *) FILE="$PROJ/$FILE" ;; esac
[ -f "$FILE" ] || exit 0
[ -f "$PROJ/.scalafmt.conf" ] || exit 0
command -v scalafmt >/dev/null 2>&1 || exit 0

if ! OUT="$(scalafmt --non-interactive --quiet --config "$PROJ/.scalafmt.conf" "$FILE" 2>&1)"; then
  MSG="scalafmt could not format ${FILE#"$PROJ"/} (file left as written). Output: $(printf '%s' "$OUT" | tail -15)"
  jq -cn --arg m "$MSG" '{hookSpecificOutput:{hookEventName:"PostToolUse",additionalContext:$m}}'
fi
exit 0
