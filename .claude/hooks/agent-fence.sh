#!/usr/bin/env bash
# agent-fence.sh -- PreToolUse hook (matcher: Bash|Write|Edit|MultiEdit|NotebookEdit)
#
# Enforces the one-writer-per-artifact rule and per-agent command fences that the
# `tools:` frontmatter field cannot express (tools: cannot restrict paths or
# arguments). Policy data lives in .claude/hooks/agent-policy.json.
#
# Identity: the hook payload's `agent_type` field (present when a subagent or an
# --agent session is running). No agent_type => the orchestrator (main session).
# An agent_type without a policy entry (e.g. built-in Explore/Plan/general-purpose)
# gets the `__default__` policy: read-only Bash, no writes. Fails closed when jq or
# the policy file is missing or invalid.
#
# This is a fence, not a sandbox: an allowed interpreter (sbt, python3 under an
# owned directory, an approved script) can still write anywhere the OS permits.
# Code review, `git status`, and the one-writer audit are the backstop.
# Bash 3.2 compatible.

set -u
INPUT="$(cat)"
fail_closed() { printf 'agent-fence: %s; failing closed.\n' "$1" >&2; exit 2; }
command -v jq >/dev/null 2>&1 || fail_closed "jq not found"

PROJ="${CLAUDE_PROJECT_DIR:-$(pwd)}"; PROJ="${PROJ%/}"
POLICY="$PROJ/.claude/hooks/agent-policy.json"
[ -f "$POLICY" ] || fail_closed "policy file $POLICY missing"
jq empty "$POLICY" >/dev/null 2>&1 || fail_closed "policy file is not valid JSON"

TOOL="$(printf '%s' "$INPUT" | jq -r '.tool_name // ""' 2>/dev/null)" || fail_closed "unparseable payload"
AGENT="$(printf '%s' "$INPUT" | jq -r '.agent_type // ""')"
CWD="$(printf '%s' "$INPUT" | jq -r '.cwd // ""')"
[ -z "$CWD" ] && CWD="$PROJ"
[ -z "$AGENT" ] && AGENT="__orchestrator__"
if jq -e --arg a "$AGENT" '.agents | has($a)' "$POLICY" >/dev/null 2>&1; then KEY="$AGENT"; else KEY="__default__"; fi

plist() { jq -r --arg a "$KEY" --arg k "$1" '.agents[$a][$k] // [] | .[]' "$POLICY"; }
glist() { jq -r --arg k "$1" '.[$k] // [] | .[]' "$POLICY"; }
WRITE_ALLOW="$(plist write_allow)"
WRITE_DENY="$(plist write_deny)"
BASH_ALLOW="$(plist bash_allow)"
GATED="$(plist env_gated_prefixes)"
ENVS="$(plist approved_envs)"
COMMON="$(glist common_bash)"
PATHCMDS="$(glist path_checked_bash)"
TMPS="$(glist tmp_write_prefixes)"
NEVER="$(glist never_write)"
CREATE_ONLY="$(glist create_only)"

deny() {
  printf 'agent-fence: BLOCKED for agent "%s" (policy %s): %s\nDecline out-of-territory work and route it through the orchestrator to the owning agent (ownership table: docs/agents.md).\n' "$AGENT" "$KEY" "$1" >&2
  exit 2
}

in_list() { # $1 value, $2 newline-separated case patterns
  local v="$1" pat
  while IFS= read -r pat; do
    [ -z "$pat" ] && continue
    # shellcheck disable=SC2254
    case "$v" in $pat) return 0 ;; esac
  done <<EOF
$2
EOF
  return 1
}

abs_path() { # $1 path, $2 base dir
  local p="$1"
  case "$p" in
    /*) ;;
    "~") p="$HOME" ;;
    "~/"*) p="$HOME/${p#"~/"}" ;;
    *) p="$2/$p" ;;
  esac
  while :; do case "$p" in *//*) p="${p%%//*}/${p#*//}" ;; *) break ;; esac; done
  while :; do case "$p" in */./*) p="${p%%/./*}/${p#*/./}" ;; *) break ;; esac; done
  case "$p" in */.) p="${p%/.}" ;; esac
  printf '%s' "${p%/}"
}

check_write() { # $1 path, $2 mode (tool-write|tool-edit|bash), $3 base dir
  local abs rel pre
  abs="$(abs_path "$1" "${3:-$CWD}")"
  case "$abs" in */../*|*/..) deny "path contains '..' and is ambiguous: $1" ;; esac
  while IFS= read -r pre; do
    [ -z "$pre" ] && continue
    case "$abs" in "$pre"*) return 0 ;; esac
  done <<EOF
$TMPS
EOF
  case "$abs" in "$PROJ"/*) ;; *) deny "write outside the repository: $abs" ;; esac
  rel="${abs#"$PROJ"/}"
  in_list "$rel" "$NEVER" && deny "git internals are never written by agents: $rel"
  if in_list "$rel" "$CREATE_ONLY"; then
    case "$2" in
      tool-write) [ -e "$abs" ] && deny "immutable raw result already exists and may not be overwritten: $rel" ;;
      *) deny "immutable raw-result path; only new files may be created with the Write tool: $rel" ;;
    esac
  fi
  in_list "$rel" "$WRITE_DENY" && deny "$rel is explicitly excluded from this agent's territory"
  in_list "$rel" "$WRITE_ALLOW" && return 0
  deny "$rel is outside this agent's write territory"
}

case "$TOOL" in
  Write)
    check_write "$(printf '%s' "$INPUT" | jq -r '.tool_input.file_path // ""')" tool-write; exit 0 ;;
  Edit|MultiEdit)
    check_write "$(printf '%s' "$INPUT" | jq -r '.tool_input.file_path // ""')" tool-edit; exit 0 ;;
  NotebookEdit)
    check_write "$(printf '%s' "$INPUT" | jq -r '.tool_input.notebook_path // ""')" tool-edit; exit 0 ;;
  Bash) ;;
  *) exit 0 ;;
esac

CMD="$(printf '%s' "$INPUT" | jq -r '.tool_input.command // ""')"
[ -z "$CMD" ] && exit 0

# ---------- quote-aware scan: segments, output-redirection targets, substitutions ----------
NL='
'
SEGS=""; REDIRS=""; SUBST=0; HEREDOC=0
s="$CMD"; n=${#s}; i=0; q=""; seg=""
while [ "$i" -lt "$n" ]; do
  c="${s:$i:1}"; nx="${s:$((i+1)):1}"
  if [ "$q" = "'" ]; then seg="$seg$c"; [ "$c" = "'" ] && q=""; i=$((i+1)); continue; fi
  if [ "$c" = "\\" ]; then seg="$seg$c$nx"; i=$((i+2)); continue; fi
  if [ "$q" = '"' ]; then
    case "$c" in '"') q="" ;; '`') SUBST=1 ;; '$') [ "$nx" = "(" ] && SUBST=1 ;; esac
    seg="$seg$c"; i=$((i+1)); continue
  fi
  case "$c" in
    "'"|'"') q="$c"; seg="$seg$c" ;;
    '`') SUBST=1; seg="$seg$c" ;;
    '$') [ "$nx" = "(" ] && SUBST=1; seg="$seg$c" ;;
    ';'|'|'|"$NL") SEGS="$SEGS$seg$NL"; seg="" ;;
    '&')
      if [ "$nx" = ">" ]; then i=$((i+1)); continue; fi
      SEGS="$SEGS$seg$NL"; seg="" ;;
    '<')
      [ "$nx" = "(" ] && SUBST=1
      [ "$nx" = "<" ] && HEREDOC=1
      seg="$seg$c" ;;
    '>')
      [ "$nx" = "(" ] && SUBST=1
      case "$seg" in *" "[0-9]|[0-9]) seg="${seg%?}" ;; esac
      j=$((i+1)); c2="${s:$j:1}"
      if [ "$c2" = ">" ] || [ "$c2" = "|" ]; then j=$((j+1)); fi
      if [ "${s:$j:1}" = "&" ]; then
        j=$((j+1))
        while [ "$j" -lt "$n" ]; do case "${s:$j:1}" in [0-9-]) j=$((j+1)) ;; *) break ;; esac; done
        i=$j; continue
      fi
      while [ "${s:$j:1}" = " " ]; do j=$((j+1)); done
      t=""
      while [ "$j" -lt "$n" ]; do
        ch="${s:$j:1}"
        case "$ch" in " "|";"|"&"|"|"|"$NL"|"<"|">"|"("|")") break ;; '"'|"'") ;; *) t="$t$ch" ;; esac
        j=$((j+1))
      done
      REDIRS="$REDIRS$t$NL"; seg="$seg "; i=$j; continue ;;
    *) seg="$seg$c" ;;
  esac
  i=$((i+1))
done
SEGS="$SEGS$seg"

[ "$SUBST" -eq 1 ] && deny "command or process substitution (\$(...), backticks, <(...)) is not permitted in fenced Bash; run the commands separately"
[ "$HEREDOC" -eq 1 ] && deny "heredocs are not permitted in fenced Bash; use the Write tool inside your territory"

prefix_ok() { # $1 normalised line
  local line="$1" p
  while IFS= read -r p; do
    [ -z "$p" ] && continue
    [ "$line" = "$p" ] && return 0
    case "$line" in "$p "*) return 0 ;; esac
    # Prefixes ending in "/" (script directories) or "=" (e.g. terraform -chdir=) match raw.
    case "$p" in */|*=) case "$line" in "$p"*) return 0 ;; esac ;; esac
  done <<EOF
$COMMON
$BASH_ALLOW
$TERRITORY_CMDS
EOF
  return 1
}

HAS_TERRITORY=0; [ -n "$WRITE_ALLOW" ] && HAS_TERRITORY=1
# Path-checked write commands are available only to agents that own a territory;
# their path arguments are then checked individually below.
TERRITORY_CMDS=""; [ "$HAS_TERRITORY" -eq 1 ] && TERRITORY_CMDS="$PATHCMDS"
SEG_CWD="$CWD"

while IFS= read -r seg; do
  seg="$(printf '%s' "$seg" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
  [ -z "$seg" ] && continue
  set -f
  # shellcheck disable=SC2086
  set -- $(printf '%s' "$seg" | tr -d "\"'")
  set +f
  while [ $# -gt 0 ]; do case "$1" in [A-Za-z_]*=*) shift ;; *) break ;; esac; done
  [ $# -eq 0 ] && continue
  case "$1" in
    bash|sh|zsh)
      if [ $# -ge 2 ]; then
        case "$2" in -n) ;; -*) deny "inline shell ($1 $2) is not permitted in fenced Bash" ;; *) shift ;; esac
      fi ;;
  esac
  first="${1#./}"; shift
  line="$first${*:+ $*}"

  case "$first" in
    cd) [ $# -ge 1 ] && SEG_CWD="$(abs_path "$1" "$SEG_CWD")"; continue ;;
    sed) for a in "$@"; do case "$a" in -i|-i*|--in-place|--in-place=*|-*i) deny "sed in-place editing is not permitted; use the Edit tool" ;; esac; done ;;
    find) for a in "$@"; do case "$a" in -delete|-exec|-execdir|-ok|-okdir|-fprint|-fprint0|-fprintf|-fls) deny "find $a is not permitted in fenced Bash" ;; esac; done ;;
    sort|tree) for a in "$@"; do case "$a" in -o|--output|--output=*|-o*) deny "$first output files are not permitted; use redirection inside your territory" ;; esac; done ;;
    git) for a in "$@"; do case "$a" in --output|--output=*) deny "git --output is not permitted" ;; esac; done ;;
  esac

  prefix_ok "$line" || deny "command not in this agent's Bash allowlist: $line"

  # Path-checked write commands.
  if in_list "$first" "$PATHCMDS"; then
    [ "$HAS_TERRITORY" -eq 1 ] || deny "$first requires a write territory and this agent has none"
    args=""; for a in "$@"; do case "$a" in -*) ;; *) args="$args$a$NL" ;; esac; done
    case "$first" in
      chmod) args="$(printf '%s' "$args" | sed '1d')" ;;
      cp) args="$(printf '%s' "$args" | grep -v '^$' | tail -1)" ;;
    esac
    while IFS= read -r a; do [ -n "$a" ] && check_write "$a" bash "$SEG_CWD"; done <<EOF
$args
EOF
  fi

  # Download tools: destination must be inside the territory.
  case "$first" in
    curl)
      prev=""
      for a in "$@"; do
        case "$prev" in -o|--output) check_write "$a" bash "$SEG_CWD" ;; esac
        case "$a" in
          --output=*) check_write "${a#--output=}" bash "$SEG_CWD" ;;
          -O|--remote-name|--remote-name-all|-J|-OJ|-JO) check_write "$SEG_CWD/.curl-remote-name" bash ;;
          -T|--upload-file|--upload-file=*) deny "curl uploads are not permitted" ;;
        esac
        prev="$a"
      done ;;
    wget)
      prev=""; dest=""
      for a in "$@"; do
        case "$prev" in -O|-P) dest="$a" ;; esac
        case "$a" in --output-document=*|--directory-prefix=*) dest="${a#*=}" ;; esac
        prev="$a"
      done
      if [ -n "$dest" ]; then check_write "$dest" bash "$SEG_CWD"; else check_write "$SEG_CWD/.wget-output" bash; fi ;;
    tar|unzip|gzip|gunzip)
      check_write "$SEG_CWD/.extract-target" bash
      prev=""
      for a in "$@"; do case "$prev" in -C|-d) check_write "$a" bash "$SEG_CWD" ;; esac; prev="$a"; done ;;
    aws)
      if [ "${1:-}" = "s3" ] && [ "${2:-}" = "cp" ]; then
        last=""; for a in "$@"; do case "$a" in -*) ;; *) last="$a" ;; esac; done
        case "$last" in s3://*) deny "uploads to S3 are not in this agent's fence" ;; *) check_write "$last" bash "$SEG_CWD" ;; esac
      fi ;;
  esac

  # Environment-gated scripts (deploy / rollback): --env must be an approved environment.
  if [ -n "$GATED" ] && in_list "$line" "$(printf '%s\n' "$GATED" | sed 's/$/*/')"; then
    envv=""; prev=""
    for a in "$@"; do
      case "$prev" in --env) envv="$a" ;; esac
      case "$a" in --env=*) envv="${a#--env=}" ;; esac
      prev="$a"
    done
    [ -n "$envv" ] || deny "gated script requires --env <environment>: $line"
    in_list "$envv" "$ENVS" || deny "environment '$envv' is not approved for this agent (approved: $(printf '%s' "$ENVS" | tr '\n' ' ')). Production and other environments are executed by a human."
  fi
done <<EOF
$SEGS
EOF

while IFS= read -r t; do
  [ -z "$t" ] && continue
  case "$t" in /dev/null|/dev/stdout|/dev/stderr|/dev/tty) continue ;; esac
  [ "$HAS_TERRITORY" -eq 1 ] || deny "output redirection to '$t' requires a write territory"
  check_write "$t" bash "$CWD"
done <<EOF
$REDIRS
EOF

exit 0
