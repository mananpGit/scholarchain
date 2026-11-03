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
# Claude Code treats any exit other than 2 as non-blocking, and lets the tool run after a hook
# times out (both observed). So a crash must become a block, and the checks stop themselves
# before the 30-second hook timeout.
trap 'rc=$?; [ "$rc" -eq 0 ] || [ "$rc" -eq 2 ] || { echo "agent-fence: internal error $rc; failing closed." >&2; exit 2; }' EXIT
HOOK_DEADLINE=25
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

lc() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }

# True for a word the shell might change: braces, tilde forms, globs, =cmd, variables, escapes.
# An allowlist, so forms not thought of here are refused too.
unsafe_word() {
  case "$1" in =*) return 0 ;; esac
  LC_ALL=C
  case "$1" in *[!A-Za-z0-9_./+,@:=-]*) return 0 ;; esac
  return 1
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
  [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || deny "the command could not be checked before the hook deadline; split it"
  # In a shell word, these can resolve outside the territory after this check has read the text.
  if [ "${2:-}" = "bash" ]; then
    case "$1" in *..*) deny "'..' is not permitted in a write path: $1" ;; esac
    unsafe_word "$1" && deny "a write path may contain only letters, digits, and _ . / + , @ : = - because the shell may expand anything else after this check has read the text: $1"
  fi
  abs="$(abs_path "$1" "${3:-$CWD}")"
  case "$abs" in */../*|*/..) deny "path contains '..' and is ambiguous: $1" ;; esac
  # The filesystem may ignore case (macOS does), so exclusions compare without case:
  # docs/AGENTS.md must not get past a rule protecting docs/agents.md.
  while IFS= read -r pre; do
    [ -z "$pre" ] && continue
    case "$abs" in "$pre"*) return 0 ;; esac
  done <<EOF
$TMPS
EOF
  case "$abs" in "$PROJ"/*) ;; *) deny "write outside the repository: $abs" ;; esac
  rel="${abs#"$PROJ"/}"
  rel_lc="$(lc "$rel")"
  in_list "$rel_lc" "$(lc "$NEVER")" && deny "git internals are never written by agents: $rel"
  if in_list "$rel_lc" "$(lc "$CREATE_ONLY")"; then
    case "$2" in
      tool-write) [ -e "$abs" ] && deny "immutable raw result already exists and may not be overwritten: $rel" ;;
      *) deny "immutable raw-result path; only new files may be created with the Write tool: $rel" ;;
    esac
  fi
  in_list "$rel_lc" "$(lc "$WRITE_DENY")" && deny "$rel is explicitly excluded from this agent's territory"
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
# The scan below is slow on long input, and a hook that times out lets the command run.
[ "${#CMD}" -le 16384 ] || deny "a command over 16384 characters cannot be checked within the hook timeout; split it"

# ---------- quote-aware scan: segments, output-redirection targets, substitutions ----------
NL='
'
# A redirect target stays inside its segment, marked, so it is checked from the directory that
# segment runs in rather than the directory the command started in.
RM="$(printf '\2')"
SEGS=""; SUBST=0; HEREDOC=0; ANSIQ=0
s="$CMD"; n=${#s}; i=0; q=""; seg=""
while [ "$i" -lt "$n" ]; do
  [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || deny "the command could not be checked before the hook deadline; split it"
  c="${s:$i:1}"; nx="${s:$((i+1)):1}"
  if [ "$q" = "'" ]; then seg="$seg$c"; [ "$c" = "'" ] && q=""; i=$((i+1)); continue; fi
  if [ "$c" = "\\" ]; then seg="$seg$c$nx"; i=$((i+2)); continue; fi
  if [ "$q" = '"' ]; then
    case "$c" in
      '"') q="" ;;
      '`') SUBST=1 ;;
      '$')
        # The Bash tool runs zsh here: ${(e)X} and ${~X} evaluate code held in a variable.
        nx2="${s:$((i+2)):1}"
        case "$nx" in "("|"~") SUBST=1 ;; "{") case "$nx2" in "("|"~") SUBST=1 ;; esac ;; esac ;;
    esac
    seg="$seg$c"; i=$((i+1)); continue
  fi
  case "$c" in
    "'"|'"') q="$c"; seg="$seg$c" ;;
    '`') SUBST=1; seg="$seg$c" ;;
    '$')
      nx2="${s:$((i+2)):1}"
      case "$nx" in "("|"~") SUBST=1 ;; "'") ANSIQ=1 ;; "{") case "$nx2" in "("|"~") SUBST=1 ;; esac ;; esac
      seg="$seg$c" ;;
    # zsh runs =(...) and glob qualifiers as code; a bare parenthesis has no use in an allowed command.
    '('|')') SUBST=1; seg="$seg$c" ;;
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
        # >&2 and >&- duplicate a descriptor. >&file writes to file, so it is a target like any other.
        j=$((j+1)); k=$j; w=""
        while [ "${s:$k:1}" = " " ]; do k=$((k+1)); done
        while [ "$k" -lt "$n" ]; do
          ch="${s:$k:1}"
          case "$ch" in " "|";"|"&"|"|"|"$NL"|"<"|">"|"("|")") break ;; *) w="$w$ch" ;; esac
          k=$((k+1))
        done
        case "$w" in ""|*[!0-9-]*) ;; *) i=$k; continue ;; esac
      fi
      while [ "${s:$j:1}" = " " ]; do j=$((j+1)); done
      t=""
      while [ "$j" -lt "$n" ]; do
        ch="${s:$j:1}"
        case "$ch" in " "|";"|"&"|"|"|"$NL"|"<"|">"|"("|")") break ;; '"'|"'") ;; *) t="$t$ch" ;; esac
        j=$((j+1))
      done
      seg="$seg $RM$t "; i=$j; continue ;;
    *) seg="$seg$c" ;;
  esac
  i=$((i+1))
done
SEGS="$SEGS$seg"

[ "$SUBST" -eq 1 ] && deny "command or process substitution (\$(...), backticks, <(...)) is not permitted in fenced Bash; run the commands separately"
[ "$HEREDOC" -eq 1 ] && deny "heredocs are not permitted in fenced Bash; use the Write tool inside your territory"
# Both make this scan and the real shell disagree about where a quoted string ends, which would
# hide a following command from every check below.
[ "$ANSIQ" -eq 1 ] && deny "\$'...' quoting is not permitted in fenced Bash"
[ -n "$q" ] && deny "unterminated quote: the command cannot be read reliably"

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

# ---------- mode-gated scripts: some modes of a script are human-only ----------
# mode_gated_scripts in the policy names each script, the modes agents may use, and the
# human-only ones. A script with no submit mode has both lists empty: agents allowed by
# bash_allow may run it, and any --mode is refused. Applies to every agent. The check allows
# only what it can read: an expansion, an escape, a path it cannot resolve, or an unknown
# spelling of --mode is refused. gated_script_dirs makes an entry mandatory for a directory.
# This reads the command text. It cannot see a mode set inside another program or script.
MODE_GATED="$(jq -r '.mode_gated_scripts // {} | keys[]' "$POLICY" 2>/dev/null)" || fail_closed "mode_gated_scripts in the policy is unreadable"
GATED_DIRS="$(jq -r '.gated_script_dirs // [] | .[]' "$POLICY" 2>/dev/null)" || fail_closed "gated_script_dirs in the policy is unreadable"

has_shell_meta() { # $1 word with quotes already stripped
  case "$1" in *'$'*|*'*'*|*'?'*|*'['*|*'{'*|*'~'*|*'\'*) return 0 ;; esac
  return 1
}

gate_modes() { # $1 script as written, then the script's arguments
  local written="$1" d norm g a w low val allowed human prev=""
  shift
  # Any raw-prefix allowance (datasets/, infra/scripts/smoke/, ...) could otherwise walk into a
  # gated directory through '..' or a variable, so neither is accepted in a command word.
  # The same goes for escapes and globs: datasets/\.\./ and datasets/.?/ both reach the parent.
  case "$written" in *..*) deny "'..' is not permitted in the command word, because the path could resolve anywhere: $written" ;; esac
  if [ "$written" != "[" ] && has_shell_meta "$written"; then
    deny "variables, escapes, and globs are not permitted in the command word, because the path could resolve anywhere: $written"
  fi
  # Default-deny: every script under gated_script_dirs needs a mode_gated_scripts entry.
  while IFS= read -r d; do
    [ -z "$d" ] && continue
    case "$written" in "$d"/*) ;; *) continue ;; esac
    has_shell_meta "$written" && deny "cannot tell which script this names: $written"
    norm="$(abs_path "$written" "")"; norm="${norm#/}"
    jq -e --arg g "$norm" '.mode_gated_scripts // {} | has($g)' "$POLICY" >/dev/null 2>&1 ||
      deny "$norm has no mode_gated_scripts entry, so agents may not run it. infra-engineer reports it as BLOCKED-ON factory-engineer"
  done <<EOF
$GATED_DIRS
EOF
  while IFS= read -r g; do
    [ -z "$g" ] && continue
    case "$written" in "${g%/*}"/*) ;; *) continue ;; esac
    has_shell_meta "$written" && deny "cannot tell which script this names, so it may be human-only $g: $written"
    [ "${written##*/}" = "${g##*/}" ] || continue
    allowed="$(jq -r --arg g "$g" '.mode_gated_scripts[$g].agent_modes[]' "$POLICY")"
    human="$(jq -r --arg g "$g" '.mode_gated_scripts[$g].human_only_modes[]' "$POLICY")"
    for a in "$@"; do
      [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || deny "the command could not be checked before the hook deadline; split it"
      has_shell_meta "$a" && deny "$g: agents may not build arguments from shell expansion or escapes, because the mode could be human-only: $a"
      low="$(printf '%s' "$a" | tr '[:upper:]' '[:lower:]')"
      while IFS= read -r w; do
        [ -z "$w" ] && continue
        case "$low" in *"$w"*) deny "$g --mode $w is human-only: a human runs it outside Claude Code. Agents may use: $(printf '%s' "$allowed" | tr '\n' ' ')" ;; esac
      done <<EOF
$human
EOF
      if [ "$prev" = "--mode" ]; then
        in_list "$a" "$allowed" || deny "$g: mode '$a' is not available to agents. Agents may use: $(printf '%s' "$allowed" | tr '\n' ' ')"
      fi
      case "$low" in
        --mode=*)
          val="${a#*=}"
          in_list "$val" "$allowed" || deny "$g: mode '$val' is not available to agents. Agents may use: $(printf '%s' "$allowed" | tr '\n' ' ')" ;;
        --mode) [ "$a" = "--mode" ] || deny "$g: unrecognised spelling of --mode: $a" ;;
        --m*|-m*) deny "$g: unrecognised spelling of --mode: $a" ;;
      esac
      prev="$a"
    done
    [ "$prev" = "--mode" ] && deny "$g: --mode needs a value"
  done <<EOF
$MODE_GATED
EOF
  return 0
}

HAS_TERRITORY=0; [ -n "$WRITE_ALLOW" ] && HAS_TERRITORY=1
# Path-checked write commands are available only to agents that own a territory;
# their path arguments are then checked individually below.
TERRITORY_CMDS=""; [ "$HAS_TERRITORY" -eq 1 ] && TERRITORY_CMDS="$PATHCMDS"
SEG_CWD="$(abs_path "$CWD" "$PROJ")"

while IFS= read -r seg; do
  [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || deny "the command could not be checked before the hook deadline; split it"
  while :; do
    case "$seg" in *"$RM"*) ;; *) break ;; esac
    rest="${seg#*"$RM"}"; t="${rest%% *}"
    seg="${seg%%"$RM"*}${rest#"$t"}"
    [ -z "$t" ] && continue
    case "$t" in /dev/null|/dev/stdout|/dev/stderr|/dev/tty) continue ;; esac
    [ "$HAS_TERRITORY" -eq 1 ] || deny "output redirection to '$t' requires a write territory"
    check_write "$t" bash "$SEG_CWD"
  done
  seg="$(printf '%s' "$seg" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
  [ -z "$seg" ] && continue
  set -f
  # shellcheck disable=SC2086
  set -- $(printf '%s' "$seg" | tr -d "\"'")
  set +f
  while [ $# -gt 0 ]; do
    case "$1" in
      [A-Za-z_]*=*)
        # These change which program runs, what it loads, or which config file it reads, so they
        # would escape the allowlist. The lowercase forms are zsh arrays tied to the uppercase ones.
        vname="${1%%=*}"; vname="${vname%+}"; vname="${vname%%\[*}"
        case "$1" in
          GIT_PAGER=cat|PAGER=cat) ;;
          *)
            case "$vname" in
              BASH_ENV|ENV|ZDOTDIR|SHELLOPTS|BASHOPTS|BASH_FUNC_*|PROMPT_COMMAND|PS4|SHELL|HOME|XDG_*|PATH|path|CDPATH|cdpath|FPATH|fpath|MANPATH|manpath|MODULE_PATH|module_path|MAILPATH|mailpath|IFS|NULLCMD|READNULLCMD|LD_*|DYLD_*|GIT_*|PAGER|MANPAGER|LESSOPEN|LESSCLOSE|EDITOR|VISUAL|PYTHON*|PERL*|RUBY*|NODE_*|RIPGREP_CONFIG_PATH|CURL_HOME|WGETRC|TAR_OPTIONS|GREP_OPTIONS|AWS_CONFIG_FILE|AWS_SHARED_CREDENTIALS_FILE)
                deny "setting $vname is not permitted in fenced Bash, because it changes what runs or which config is read" ;;
            esac ;;
        esac
        shift ;;
      *) break ;;
    esac
  done
  [ $# -eq 0 ] && continue
  case "$1" in
    bash|sh|zsh)
      if [ $# -ge 2 ]; then
        case "$2" in
          -n)
            # bash -n +n runs the script, so -n must stand alone.
            na=0
            for a in "$@"; do
              na=$((na+1))
              [ "$na" -le 2 ] && continue
              case "$a" in -*|+*) deny "$1 -n takes only script paths: $a" ;; esac
            done ;;
          -*|+*) deny "inline shell ($1 $2) is not permitted in fenced Bash" ;;
          *) shift ;;
        esac
      fi ;;
  esac
  first="${1#./}"; shift
  line="$first${*:+ $*}"

  case "$first" in
    cd)
      # The fence tracks the directory from this text, so it must be able to read where cd goes.
      for a in "$@"; do case "$a" in -|*'$'*) deny "cd $a is not permitted, because the fence cannot tell which directory it reaches" ;; esac; done
      # A bare cd goes home; what a relative command word then names is decided below.
      if [ $# -ge 1 ]; then SEG_CWD="$(abs_path "$1" "$SEG_CWD")"; else SEG_CWD="${HOME:-/}"; fi
      continue ;;
    spark-submit) for a in "$@"; do case "$a" in *yarn*|*spark://*|*k8s://*|*mesos://*|--deploy-mode*) deny "spark-submit $a reaches a cluster, and submitting to a cluster is human-only" ;; esac; done ;;
    rg) for a in "$@"; do case "$a" in --pre|--pre=*|--hostname-bin|--hostname-bin=*) deny "rg $a runs a program and is not permitted" ;; esac; done ;;
    uniq)
      # -f, -s, and -w take a number, which is not a file.
      na=0; prev=""
      for a in "$@"; do
        case "$prev" in -f|-s|-w|--skip-fields|--skip-chars|--check-chars) prev=""; continue ;; esac
        case "$a" in -*) ;; *) na=$((na+1)) ;; esac
        prev="$a"
      done
      [ "$na" -le 1 ] || deny "uniq with an output file is not permitted; use redirection inside your territory" ;;
    sed)
      # In a cluster, an i or I before e or f is in-place editing: -Ei.bak edits, -e's/x/i' does not.
      for a in "$@"; do
        case "$a" in
          --i*) deny "sed in-place editing is not permitted; use the Edit tool" ;;
          --*) ;;
          -*)
            k=1
            while [ "$k" -lt "${#a}" ]; do
              case "${a:$k:1}" in
                i|I) deny "sed in-place editing is not permitted; use the Edit tool" ;;
                e|f) break ;;
              esac
              k=$((k+1))
            done ;;
        esac
      done ;;
    find) for a in "$@"; do case "$a" in -delete|-exec|-execdir|-ok|-okdir|-fprint|-fprint0|-fprintf|-fls) deny "find $a is not permitted in fenced Bash" ;; esac; done ;;
    sort|tree) for a in "$@"; do case "$a" in -o|--output|--output=*|-o*|--out*|--comp*) deny "$first $a writes a file or runs a program and is not permitted; use redirection inside your territory" ;; esac; done ;;
    # git and sort accept abbreviated long options.
    git)
      # A .git/config found from another directory can name programs git then runs.
      case "$SEG_CWD/" in "$PROJ"/*) ;; *) deny "git must be run inside the repository, not $SEG_CWD" ;; esac
      for a in "$@"; do
        case "$a" in
          --out*|--op*|--upl*|-O*) deny "git $a writes a file or runs a program and is not permitted" ;;
          --ext*) [ "${1:-}" = "grep" ] || deny "git $a runs a program and is not permitted" ;;
        esac
      done
      # These prefixes in the allowlist must not reach a subcommand that writes.
      case "${1:-}" in
        remote)
          case "${2:-}" in
            get-url) ;;
            -v) [ $# -eq 2 ] || deny "git remote -v takes no further arguments; it can otherwise rewrite .git/config" ;;
            *) deny "only git remote -v and git remote get-url are permitted" ;;
          esac ;;
        branch)
          shift_seen=0
          for a in "$@"; do
            [ "$shift_seen" -eq 0 ] && { shift_seen=1; continue; }
            case "$a" in
              -a|--all|-r|--remotes|--list|-l|-v|-vv|--verbose|--show-current|--no-color) ;;
              *) deny "git branch $a is not permitted; branches are managed by the human" ;;
            esac
          done ;;
        switch)
          for a in "$@"; do
            case "$a" in -f*|--fo*|--di*|-C*) deny "git switch $a discards work or overwrites a branch and is not permitted" ;; esac
          done ;;
      esac ;;
  esac

  # A relative command word only means what the allowlist thinks from the repository root:
  # cd /tmp/e; infra/scripts/pipeline/emr-hadoop-smoke.sh would run a planted copy.
  case "$first" in */*) [ "$SEG_CWD" = "$PROJ" ] || deny "a path as the command word must be run from the repository root, not $SEG_CWD: $first" ;; esac

  gate_modes "$first" "$@"
  prefix_ok "$line" || deny "command not in this agent's Bash allowlist: $line"

  # Path-checked write commands.
  if in_list "$first" "$PATHCMDS"; then
    [ "$HAS_TERRITORY" -eq 1 ] || deny "$first requires a write territory and this agent has none"
    args=""; prev=""
    for a in "$@"; do
      # mkdir -m takes a mode, which is not a path.
      if [ "$first" = "mkdir" ]; then case "$prev" in -m|--mode) unsafe_word "$a" && deny "mkdir mode $a could expand into a path"; prev=""; continue ;; esac; fi
      case "$a" in -*) ;; *) args="$args$a$NL" ;; esac
      prev="$a"
    done
    case "$first" in
      chmod) args="$(printf '%s' "$args" | sed '1d')" ;;
      cp) args="$(printf '%s' "$args" | grep -v '^$' | tail -1)" ;;
    esac
    while IFS= read -r a; do [ -n "$a" ] && check_write "$a" bash "$SEG_CWD"; done <<EOF
$args
EOF
  fi

  # Download tools: destination must be inside the territory. An attached or abbreviated
  # destination is refused, because the checks below read only the exact spellings.
  case "$first" in
    cp) for a in "$@"; do case "$a" in -t*|--t*) deny "cp $a is not permitted; name the destination last" ;; esac; done ;;
    curl)
      for a in "$@"; do
        case "$a" in
          --output|--output=*) ;;
          -o?*|--ou*) deny "curl $a: write the destination as -o <path> or --output=<path>" ;;
          # Other ways to write a file or read options from one, including %output{} in -w.
          -K*|--conf*|-D*|--dump*|-c*|--cookie-j*|--tr*|--lib*|--std*|-w*|--wr*|--etag-s*|--hsts*|--alt-svc*|--proxy-header*) deny "curl $a writes a file or reads options from one and is not permitted" ;;
          # A destination hidden in a short-option cluster, such as -No file. A letter that takes
          # a value ends the cluster, so -XPOST and -HAccept are fine.
          --*|-?) ;;
          -*)
            k=1
            while [ "$k" -lt "${#a}" ]; do
              case "${a:$k:1}" in
                H|X|d|A|e|F|u|b|m|x|y|z|Y|E|C|r|t|U|P|Q) break ;;
                o|O|D|c|K|w|T|J) deny "curl $a: write -o on its own" ;;
              esac
              k=$((k+1))
            done ;;
        esac
      done ;;
    wget)
      for a in "$@"; do
        case "$a" in
          --output-document=*|--directory-prefix=*) ;;
          -o*|-O?*|-P?*|--output-f*|--directory-p*) deny "wget $a: write the destination as -O <path>, -P <path>, --output-document=<path>, or --directory-prefix=<path>" ;;
          -a*|--app*|-e*|--exec*|--conf*|--use-askpass*|--hsts-f*|--save-cookies*|--warc*|--rejected-log*) deny "wget $a writes a file or runs commands and is not permitted" ;;
          # A destination hidden in a short-option cluster, such as -qO file.
          --*) ;;
          -[!-]*[oOPae]*) deny "wget $a: write -O or -P on its own" ;;
        esac
      done ;;
    tar) for a in "$@"; do case "$a" in --dir*|-C?*|--to-command*|--use-compress-program*|-I*|--rsh-command*|--rmt-command*|--checkpoint-action*|--info-script*|--new-volume-script*) deny "tar $a is not permitted; extract with -C <path>" ;; esac; done ;;
  esac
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

exit 0
