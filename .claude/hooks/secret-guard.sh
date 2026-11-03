#!/usr/bin/env bash
# secret-guard.sh -- PreToolUse hook (matcher: Read|Write|Edit|MultiEdit|NotebookEdit|Grep|Glob)
#
# FLOOR INVARIANT (secret-read denial). Applies to every agent and the orchestrator.
# Defence in depth behind the Read(...)/Edit(...) deny rules in .claude/settings.json:
# blocks file-tool access to .env*, credential files, key material, Terraform state,
# and secret stores. Shell access to the same paths is blocked by
# dangerous-command-guard.sh. Fails closed if jq is missing.
# Known limit: a Grep over a whole directory can still traverse an unignored secret
# file; .env* must also be gitignored (build-engineer owns .gitignore).

set -u
# Claude Code treats any exit other than 2 as non-blocking, so a crash must become a block.
trap 'rc=$?; [ "$rc" -eq 0 ] || [ "$rc" -eq 2 ] || { echo "secret-guard: internal error $rc; failing closed." >&2; exit 2; }' EXIT
INPUT="$(cat)"
if ! command -v jq >/dev/null 2>&1; then
  echo "secret-guard: jq not found; failing closed." >&2
  exit 2
fi

TOOL="$(printf '%s' "$INPUT" | jq -r '.tool_name // ""' 2>/dev/null)" || { echo "secret-guard: unparseable payload; failing closed." >&2; exit 2; }

# Collect every path-like argument the tool may use.
PATHS="$(printf '%s' "$INPUT" | jq -r '[.tool_input.file_path, .tool_input.notebook_path, .tool_input.path, .tool_input.glob, (if .tool_name=="Glob" then .tool_input.pattern else empty end)] | map(select(. != null and . != "")) | .[]' 2>/dev/null)"
[ -z "$PATHS" ] && exit 0
PROJ_LC="$(printf '%s' "${CLAUDE_PROJECT_DIR:-$(pwd)}" | tr '[:upper:]' '[:lower:]')"

is_secret() {
  local p base lc
  lc="$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')"
  base="${lc##*/}"
  case "$base" in
    .env|.env.*|.env\*|.envrc|.env\*\*) return 0 ;;
    *.pem|*.p12|*.pfx|*.jks|*.keystore|*.key|*.tfstate|*.tfstate.*|*.tfstate\*) return 0 ;;
    id_rsa*|id_dsa*|id_ecdsa*|id_ed25519*) return 0 ;;
    credentials|credentials.*|.netrc|.pgpass|.git-credentials|*.secret|*.secrets|secrets.auto.tfvars|*.secret.tfvars) return 0 ;;
  esac
  case "/$lc" in
    */.aws/*|*/.ssh/*|*/.gnupg/*|*/.docker/config.json|*/.kube/config|*/.secrets/*|*/.secrets) return 0 ;;
  esac
  # Top-level secret store directory only (a Scala package named "secrets" is code).
  case "$lc" in
    secrets/*|./secrets/*|"$PROJ_LC"/secrets/*) return 0 ;;
  esac
  return 1
}

while IFS= read -r p; do
  [ -z "$p" ] && continue
  if is_secret "$p"; then
    printf 'secret-guard: BLOCKED by floor invariant [secret-read]. %s may not access "%s".\nSecrets reach the application only through AWS Secrets Manager at runtime or approved placeholder files (see CLAUDE.md). Agents never read or write secret material.\n' "$TOOL" "$p" >&2
    exit 2
  fi
done <<EOF
$PATHS
EOF
exit 0
