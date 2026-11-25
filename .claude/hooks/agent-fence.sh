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
# at this deadline, well before the 90-second hook timeout in .claude/settings.json.
trap 'rc=$?; [ "$rc" -eq 0 ] || [ "$rc" -eq 2 ] || { echo "agent-fence: internal error $rc; failing closed." >&2; exit 2; }' EXIT
HOOK_DEADLINE=60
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
SCRIPT_ENV_DENY="$(glist script_env_deny)"
DENY_SCRIPTS="$(plist bash_deny_scripts)"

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
# The shell deletes a backslash-newline before it reads words, so ${TMP\<newline>DIR::=x} or
# TMP\<newline>DIR=x is one word to the shell, while the scan, the segment split, and the line-based
# checks below would read two. Refused outright, for every caller, rather than modelled.
case "$CMD" in *"\\$NL"*) deny "a backslash-newline (line continuation) is not permitted in fenced Bash; write the command on one line" ;; esac
# A redirect target stays inside its segment, marked, and is checked with that segment, from the
# directory the call starts in (cd is refused, so no segment runs anywhere else).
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
# ${X=v}, ${X:=v} and zsh's ${X::=v} assign while expanding, so they would set a variable (PATH,
# TMPDIR, ...) that the assignment screen below never sees as an assignment word.
printf '%s' "$CMD" | grep -Eq '\$\{[=^~#+]*[A-Za-z_][A-Za-z0-9_]*(\[[^]]*\])?:{0,2}=' &&
  deny "a parameter expansion that assigns (\${X=v}, \${X:=v}, \${X::=v}) is not permitted in fenced Bash"

prefix_ok() { # $1 normalised line
  local line="$1" p
  while IFS= read -r p; do
    [ -z "$p" ] && continue
    [ "$line" = "$p" ] && return 0
    case "$line" in "$p "*) return 0 ;; esac
    # Prefixes ending in "/" (script directories) or "=" match raw.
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
# The directory every relative path in the command is read from. cd is refused, so it never changes
# within a command. It is the payload's cwd, the directory the call really starts in: the repository
# root for subagents, and wherever the main session's carried-over cwd is for the orchestrator.
SEG_CWD="$(abs_path "$CWD" "$PROJ")"
EVD_SET=""; RUN_SCRIPT=""

# bash_deny_scripts: exact scripts an agent may not run even where a raw prefix in its bash_allow
# (infra/scripts/deploy/, ...) would match. Compared without case, because macOS ignores it.
deny_scripts() { # $1 command word
  local w="$1" s
  [ -n "$DENY_SCRIPTS" ] || return 0
  case "$w" in "$PROJ"/*) w="${w#"$PROJ"/}" ;; esac
  w="$(abs_path "$w" "")"; w="$(lc "${w#/}")"
  while IFS= read -r s; do
    [ -z "$s" ] && continue
    [ "$w" = "$(lc "$s")" ] && deny "$s is denied to this agent by bash_deny_scripts, whatever its bash_allow prefixes say. A human runs it outside Claude Code"
  done <<EOF
$DENY_SCRIPTS
EOF
  return 0
}

# Smoke scripts, for every agent: the endpoint is the one Terraform resolves for the approved
# --env. --base-url (in any spelling) would point the checks at any host, including the course
# environment, under a dev or staging label. Arguments built by expansion or escapes are refused
# too, because they could spell it.
# Terraform may act only inside infra/terraform/ (the -chdir directory, the working directory,
# and every fmt path argument).
tf_under() { # $1 absolute path, $2 what it is
  # abs_path does not resolve '..', and cd accepts it, so infra/terraform/../../.. would pass the
  # prefix test below while naming a directory above the repository.
  case "$1" in *..*) deny "terraform: $2 contains '..', so it may resolve outside infra/terraform/: $1" ;; esac
  case "$1" in "$PROJ/infra/terraform"|"$PROJ/infra/terraform/"*) return 0 ;; esac
  deny "terraform: $2 must be inside infra/terraform/, not $1"
}

smoke_check() { # $1 command word, then its arguments
  local w="$1" a
  shift
  case "$w" in "$PROJ"/*) w="${w#"$PROJ"/}" ;; esac
  w="$(abs_path "$w" "")"; w="$(lc "${w#/}")"
  case "$w" in infra/scripts/smoke/*) ;; *) return 0 ;; esac
  for a in "$@"; do
    has_shell_meta "$a" && deny "smoke scripts: agents may not build arguments from shell expansion or escapes: $a"
    case "$(lc "$a")" in
      *base*|*url*|--b*|-b*) deny "smoke scripts: --base-url is not permitted for agents; the endpoint is read from Terraform for the approved --env. A human smoke-tests any other URL" ;;
    esac
  done
  return 0
}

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
              BASH_ENV|ENV|ZDOTDIR|SHELLOPTS|BASHOPTS|BASH_FUNC_*|PROMPT_COMMAND|PS4|SHELL|HOME|XDG_*|PATH|path|CDPATH|cdpath|FPATH|fpath|MANPATH|manpath|MODULE_PATH|module_path|MAILPATH|mailpath|IFS|NULLCMD|READNULLCMD|LD_*|DYLD_*|GIT_*|PAGER|MANPAGER|LESSOPEN|LESSCLOSE|EDITOR|VISUAL|PYTHON*|PERL*|RUBY*|NODE_*|RIPGREP_CONFIG_PATH|CURL_HOME|WGETRC|TAR_OPTIONS|GREP_OPTIONS|AWS_CONFIG_FILE|AWS_SHARED_CREDENTIALS_FILE|TF_*|TERRAFORM_CONFIG)
                # TF_* (TF_CLI_ARGS*, TF_DATA_DIR, TF_CLI_CONFIG_FILE, TF_WORKSPACE, TF_VAR_*, ...) and the
                # legacy CLI-config variable TERRAFORM_CONFIG would be inherited by every terraform call
                # inside an approved script.
                deny "setting $vname is not permitted in fenced Bash, because it changes what runs or which config is read" ;;
            esac ;;
        esac
        # Evidence-directory overrides (script_env_deny) are refused below if the command runs a
        # script. Checked over the whole command: TMPDIR is already exported, so even a separate
        # "TMPDIR=x;" segment changes what a later script in the same command inherits.
        in_list "$vname" "$SCRIPT_ENV_DENY" && EVD_SET="$vname"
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
  # A path as the command word, or an interpreter given a file, runs a script.
  case "$first" in */*|python|python3|python3.*) RUN_SCRIPT="$first" ;; esac

  case "$first" in
    # No fenced caller changes directory (human decision): every path is read from the directory the
    # call starts in, which the fence takes from the payload. Modelling cd failed on braces, escapes,
    # options, pipes, background jobs, and cd that fails, so it is refused outright. Quoted forms
    # arrive here with the quotes stripped; escaped or brace-built command words are refused as
    # command words in gate_modes, and ( ) groups as substitutions.
    cd|pushd|popd|chdir|builtin)
      deny "$first is not permitted: agents do not change directory. Run from the repository root, use paths relative to it, and use terraform -chdir=<dir>" ;;
    command)
      # Only the lookup forms. command cd, command -p cd, and the like would run cd.
      case "${1:-}" in -v|-V) ;; *) deny "command ${1:-} is not permitted in fenced Bash; only command -v and -V are" ;; esac ;;
    terraform)
      # No agent reads Terraform state or writes outside infra/terraform/. Available forms:
      # fmt -check, validate, and init -backend=false (each optionally after one -chdir=<dir>, and
      # acting only inside infra/terraform/), and terraform version [-json]. Everything else (plan,
      # show, output, graph, state, refresh, console, providers, workspace, a bare init, a write-mode
      # fmt, init -from-module, ...) is refused here, whatever the allowlist says. The allowlist is
      # then asked about the canonical form only.
      tf_sub=""; tf_nb=0; tf_chdir=""; tf_nchdir=0; tf_check=0; tf_paths=""; tf_nver=0
      for a in "$@"; do
        has_shell_meta "$a" && deny "terraform: agents may not build arguments from shell expansion or escapes: $a"
        if [ -z "$tf_sub" ]; then
          case "$a" in
            -chdir=*|--chdir=*)
              tf_nchdir=$((tf_nchdir+1))
              [ "$tf_nchdir" -eq 1 ] || deny "terraform: -chdir may be given only once"
              tf_chdir="${a#*=}"
              case "$tf_chdir" in ""|*..*) deny "terraform $a: -chdir needs a plain directory without '..'" ;; esac
              unsafe_word "$tf_chdir" && deny "terraform $a: -chdir may contain only letters, digits, and _ . / + , @ : = -"
              continue ;;
            fmt|validate|init|version) tf_sub="$a"; continue ;;
            *) deny "terraform $a is not permitted: agents run only terraform fmt -check, terraform validate, terraform init -backend=false (optionally after -chdir=<dir> inside infra/terraform/), and terraform version, and never read state. A human runs plans and reads outputs and state" ;;
          esac
        fi
        case "$tf_sub" in
          version)
            if [ "$a" = "-json" ] && [ "$tf_nver" -eq 0 ]; then tf_nver=1; continue; fi
            deny "terraform version takes no argument other than one -json: $a" ;;
          init)
            case "$(lc "$a")" in
              -backend=false|--backend=false) tf_nb=$((tf_nb+1)) ;;
              -backend*|--backend*) deny "terraform init $a is not permitted: agents run init with -backend=false only" ;;
              *from-module*) deny "terraform init $a is not permitted: -from-module copies a module into the directory" ;;
              -*) ;;
              *) deny "terraform init takes no path argument; use -chdir=<dir> inside infra/terraform/: $a" ;;
            esac ;;
          validate)
            case "$a" in -*) ;; *) deny "terraform validate takes no path argument; use -chdir=<dir> inside infra/terraform/: $a" ;; esac ;;
          fmt)
            case "$(lc "$a")" in
              -check|--check) tf_check=1 ;;
              -check=*|--check=*|-write*|--write*) deny "terraform fmt $a is not permitted: agents run terraform fmt -check, which never writes" ;;
              # -diff prints file contents, including any tfvars file in the directory (human decision).
              -diff*|--diff*) deny "terraform fmt $a is not permitted: -diff prints file contents, including tfvars files. Run terraform fmt -check without -diff" ;;
              -*) ;;
              *)
                case "$a" in *..*) deny "terraform fmt: '..' is not permitted in a path: $a" ;; esac
                unsafe_word "$a" && deny "terraform fmt: a path may contain only letters, digits, and _ . / + , @ : = -: $a"
                tf_paths="$tf_paths$a$NL" ;;
            esac ;;
        esac
      done
      [ -n "$tf_sub" ] || deny "terraform needs one of: fmt -check, validate, init -backend=false, version"
      if [ "$tf_sub" = "version" ]; then
        [ "$tf_nchdir" -eq 0 ] || deny "terraform version takes no -chdir"
        line="terraform version"
      else
        tf_base="$SEG_CWD"
        if [ -n "$tf_chdir" ]; then
          tf_base="$(abs_path "$tf_chdir" "$SEG_CWD")"
          tf_under "$tf_base" "the -chdir directory"
        elif [ "$tf_sub" != "fmt" ] || [ -z "$tf_paths" ]; then
          # Without -chdir, terraform acts on the current directory, except fmt given paths.
          tf_under "$tf_base" "the directory terraform runs in"
        fi
        while IFS= read -r tf_p; do
          [ -n "$tf_p" ] && tf_under "$(abs_path "$tf_p" "$tf_base")" "the fmt path $tf_p"
        done <<TFEOF
$tf_paths
TFEOF
        case "$tf_sub" in
          init)
            [ "$tf_nb" -eq 1 ] || deny "terraform init must be given -backend=false exactly once, so that no backend or state is read"
            line="terraform init -backend=false" ;;
          fmt)
            [ "$tf_check" -eq 1 ] || deny "terraform fmt without -check rewrites files; agents run terraform fmt -check"
            line="terraform fmt" ;;
          validate) line="terraform validate" ;;
        esac
      fi ;;
    export|env|declare|typeset|readonly|local|integer|float)
      # These set variables without an assignment word. A TF_* variable would be inherited by every
      # terraform call inside an approved script. (These commands are not in any allowlist today.)
      for a in "$@"; do case "$a" in TF_*|TERRAFORM_CONFIG|TERRAFORM_CONFIG=*) deny "setting $a is not permitted: TF_* and TERRAFORM_CONFIG change what terraform reads, including inside approved scripts" ;; esac; done ;;
    spark-submit) for a in "$@"; do case "$a" in *yarn*|*spark://*|*k8s://*|*mesos://*|--deploy-mode*) deny "spark-submit $a reaches a cluster, and submitting to a cluster is human-only" ;; esac; done ;;
    rg) for a in "$@"; do case "$a" in --pre|--pre=*|--hostname-bin|--hostname-bin=*) deny "rg $a runs a program and is not permitted" ;; esac; done ;;
    # printf -v NAME assigns a variable (PATH, TMPDIR, ...) without an assignment word.
    printf) case "${1:-}" in -v*) deny "printf -v assigns a variable and is not permitted in fenced Bash" ;; esac ;;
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
  # With zsh's AUTO_CD option, a directory as the command word is a cd. A raw prefix such as
  # infra/scripts/smoke/ would otherwise match one.
  case "$first" in
    */) deny "a directory as the command word changes directory under zsh AUTO_CD, and agents do not change directory: $first" ;;
    */*) [ -d "$(abs_path "$first" "$SEG_CWD")" ] && deny "a directory as the command word changes directory under zsh AUTO_CD, and agents do not change directory: $first" ;;
  esac

  gate_modes "$first" "$@"
  deny_scripts "$first"
  smoke_check "$first" "$@"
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

  # Environment-gated scripts (env_gated_prefixes: deploy, rollback, smoke, diagnose, pipeline):
  # --env is required, and every --env value must be an approved environment. Each occurrence is
  # checked, so --env course --env dev is refused too.
  if [ -n "$GATED" ] && in_list "$line" "$(printf '%s\n' "$GATED" | sed 's/$/*/')"; then
    nenv=0; prev=""
    for a in "$@"; do
      envv=""; isenv=0
      case "$prev" in --env) envv="$a"; isenv=1 ;; esac
      case "$a" in --env=*) envv="${a#--env=}"; isenv=1 ;; esac
      if [ "$isenv" -eq 1 ]; then
        nenv=$((nenv+1))
        in_list "$envv" "$ENVS" || deny "environment '$envv' is not approved for this agent (approved: $(printf '%s' "$ENVS" | tr '\n' ' ')). Production, course, and other environments are executed by a human."
      fi
      prev="$a"
    done
    [ "$prev" = "--env" ] && deny "gated script: --env needs a value: $line"
    [ "$nenv" -gt 0 ] || deny "gated script requires --env <environment>: $line"
  fi
done <<EOF
$SEGS
EOF

# An evidence-directory override in a command that runs a script would move the script's output
# outside the agent's territory (the scripts write to $SCHOLARCHAIN_EVIDENCE_DIR or $TMPDIR).
[ -n "$EVD_SET" ] && [ -n "$RUN_SCRIPT" ] &&
  deny "setting $EVD_SET is not permitted in a command that runs a script ($RUN_SCRIPT): it redirects where the script writes. Scripts use their default evidence directory"

exit 0
