#!/usr/bin/env bash
# validate-agents.sh -- agent-system validator.
#   As a PostToolUse hook (matcher: Write|Edit|MultiEdit): runs only when the edited
#   file is constitutional (.claude/**, CLAUDE.md, docs/agents.md, .mcp.json); on any
#   ERROR it exits 2 so the editing agent sees the defects. Non-blocking for the edit
#   itself (PostToolUse runs after the write).
#   Manually: .claude/hooks/validate-agents.sh --all   (exit 1 on any ERROR)
#
# Checks: agent frontmatter (name, description, explicit tools, YAML validity when
# ruby is available), no Agent/Task tool, reviewer/auditor/verifier write fences,
# unique agent names, policy<->agent coverage and tool consistency, docs roster
# coverage (agents and commands, both directions), CLAUDE.md import, hook
# registration and executable bits (both directions), duplicate hook handlers,
# MCP servers used by some agent, command frontmatter, and the one-writer audit
# over concrete probe paths. Bash 3.2 compatible.

set -u
PROJ="${CLAUDE_PROJECT_DIR:-$(cd "$(dirname "$0")/../.." && pwd)}"; PROJ="${PROJ%/}"
MODE="manual"
if [ "${1:-}" != "--all" ] && [ ! -t 0 ]; then
  MODE="hook"
  INPUT="$(cat)"
  FILE="$(printf '%s' "$INPUT" | jq -r '.tool_input.file_path // ""' 2>/dev/null)"
  REL="${FILE#"$PROJ"/}"
  case "$REL" in
    .claude/*|CLAUDE.md|docs/agents.md|.mcp.json) ;;
    *) exit 0 ;;
  esac
fi

command -v jq >/dev/null 2>&1 || { echo "validate-agents: jq not found" >&2; exit 2; }
cd "$PROJ" || exit 2

ERRS=""; WARNS=""; OKS=""
NL='
'
err()  { ERRS="$ERRS  ERROR: $*$NL"; }
warn() { WARNS="$WARNS  WARN:  $*$NL"; }
ok()   { OKS="$OKS  ok:    $*$NL"; }

POLICY=.claude/hooks/agent-policy.json
SETTINGS=.claude/settings.json
MCP=.mcp.json
for j in "$POLICY" "$SETTINGS" "$MCP"; do
  if [ -f "$j" ]; then jq empty "$j" 2>/dev/null && ok "JSON parses: $j" || err "invalid JSON: $j"; else err "missing: $j"; fi
done

fm_field() { # $1 file, $2 key -> value of first "key:" line inside frontmatter
  awk -v k="$2" 'NR==1 && $0!="---" {exit} NR>1 && $0=="---" {exit} NR>1 { if (index($0, k":")==1) { sub("^" k ":[ ]*", ""); print; exit } }' "$1"
}

HAVE_RUBY=0; command -v ruby >/dev/null 2>&1 && ruby -ryaml -e '1' 2>/dev/null && HAVE_RUBY=1

NAMES=""
for f in .claude/agents/*.md; do
  [ -f "$f" ] || continue
  base="$(basename "$f" .md)"
  first="$(head -1 "$f")"
  closes="$(awk 'NR>1 && $0=="---" {print NR; exit}' "$f")"
  if [ "$first" != "---" ] || [ -z "$closes" ]; then err "$f: missing or unterminated YAML frontmatter"; continue; fi
  name="$(fm_field "$f" name)"; desc="$(fm_field "$f" description)"; tools="$(fm_field "$f" tools)"
  [ -n "$name" ] || err "$f: frontmatter has no name"
  [ "$name" = "$base" ] || err "$f: name '$name' does not match filename '$base'"
  case "$name" in *[!a-z0-9-]*|"") err "$f: name '$name' is not kebab-case" ;; esac
  [ "${#desc}" -ge 40 ] || err "$f: description missing or too short for routing"
  case "$desc" in *": "*) err "$f: description contains ': ' which breaks a YAML plain scalar" ;; esac
  [ -n "$tools" ] || err "$f: no explicit tools field (agent would inherit all tools)"
  if [ "$HAVE_RUBY" -eq 1 ]; then
    y="$(sed -n "2,$((closes-1))p" "$f" | ruby -ryaml -e 'h=YAML.safe_load(STDIN.read); abort("not a mapping") unless h.is_a?(Hash); %w[name description tools].each{|k| abort("missing #{k}") if h[k].to_s.strip.empty?}; puts "ok"' 2>&1)"
    [ "$y" = "ok" ] || err "$f: YAML frontmatter invalid ($y)"
  fi
  tlist=" $(printf '%s' "$tools" | tr ',' ' ' | tr -s ' ') "
  case "$tlist" in *" Agent "*|*" Task "*) err "$f: grants Agent/Task; subagents may not invoke one another" ;; esac
  case "$name" in
    *reviewer*|*auditor*|*verifier*)
      for t in Write Edit MultiEdit NotebookEdit Bash; do
        case "$tlist" in *" $t "*) err "$f: reviewer/auditor/verifier holds write-capable tool $t" ;; esac
      done ;;
  esac
  # policy consistency
  if jq -e --arg a "$name" '.agents | has($a)' "$POLICY" >/dev/null 2>&1; then
    wa="$(jq -r --arg a "$name" '.agents[$a].write_allow | length' "$POLICY")"
    ba="$(jq -r --arg a "$name" '.agents[$a].bash_allow | length' "$POLICY")"
    case "$tlist" in *" Write "*|*" Edit "*) [ "$wa" -gt 0 ] || err "$name: has Write/Edit but no write territory in policy" ;; *) [ "$wa" -eq 0 ] || err "$name: policy grants a write territory but agent has no Write/Edit" ;; esac
    case "$tlist" in *" Bash "*) ;; *) [ "$ba" -eq 0 ] || warn "$name: policy lists Bash prefixes but agent has no Bash tool" ;; esac
  else
    err "$name: no entry in $POLICY (agent-fence would apply __default__)"
  fi
  case "$NL$NAMES" in *"$NL$name$NL"*) err "duplicate agent name: $name" ;; esac
  NAMES="$NAMES$name$NL"
done
NAGENTS="$(printf '%s' "$NAMES" | grep -c . || true)"
ok "agent files checked: $NAGENTS"

# policy entries without agent files
for a in $(jq -r '.agents | keys[]' "$POLICY"); do
  case "$a" in __*) continue ;; esac
  case "$NL$NAMES" in *"$NL$a$NL"*) ;; *) err "policy entry '$a' has no agent file" ;; esac
done

# docs roster coverage
if [ -f docs/agents.md ]; then
  for a in $NAMES; do grep -q "\`$a\`" docs/agents.md || err "agent '$a' is not documented in docs/agents.md"; done
  for a in $(grep -oE '`[a-z]+(-[a-z]+)*-(engineer|reviewer|responder|updater)`' docs/agents.md CLAUDE.md 2>/dev/null | cut -d: -f2 | tr -d '`' | sort -u); do
    [ -f ".claude/agents/$a.md" ] || err "docs reference agent '$a' but .claude/agents/$a.md does not exist"
  done
  for c in .claude/commands/*.md; do
    [ -f "$c" ] || continue
    cn="$(basename "$c" .md)"
    grep -q "/$cn" docs/agents.md || err "command '/$cn' is not documented in docs/agents.md"
    [ -n "$(fm_field "$c" description)" ] || err "$c: command has no description"
    grep -qi 'responsible agent' "$c" || err "$c: command does not name its responsible agent"
    grep -qi 'gate' "$c" || err "$c: command does not state its gates"
  done
  for c in $(grep -oE '`/[a-z-]+`' docs/agents.md CLAUDE.md 2>/dev/null | cut -d: -f2 | tr -d '`/' | sort -u); do
    [ -f ".claude/commands/$c.md" ] || err "docs reference command '/$c' but .claude/commands/$c.md does not exist"
  done
else
  err "docs/agents.md missing"
fi
grep -q '^@docs/agents.md' CLAUDE.md 2>/dev/null && ok "CLAUDE.md imports @docs/agents.md" || err "CLAUDE.md does not import @docs/agents.md"

# hooks: registered <-> existing, executable, no duplicate handler
REG="$(jq -r '.hooks // {} | to_entries[] | .key as $e | .value[] | (.matcher // "*") as $m | .hooks[] | "\($e)\t\($m)\t\(.command)"' "$SETTINGS" 2>/dev/null)"
dups="$(printf '%s\n' "$REG" | sort | uniq -d)"
[ -z "$dups" ] && ok "no duplicate hook handlers" || err "duplicate hook handlers: $dups"
HOOKPROBS="$(printf '%s\n' "$REG" | while IFS="$(printf '\t')" read -r ev m cmd; do
  [ -z "$cmd" ] && continue
  p="$(printf '%s' "$cmd" | sed -e 's/"\$CLAUDE_PROJECT_DIR"\///' -e 's/\$CLAUDE_PROJECT_DIR\///' -e 's/ .*//')"
  [ -f "$p" ] || echo "MISSING $ev $m $p"
  [ -x "$p" ] || echo "NOTEXEC $ev $m $p"
done)"
while IFS= read -r l; do [ -n "$l" ] && err "registered hook problem: $l"; done <<EOF
$HOOKPROBS
EOF
for h in .claude/hooks/*.sh; do
  [ -f "$h" ] || continue
  printf '%s' "$REG" | grep -q "$h" || err "hook script $h is not registered in $SETTINGS"
  [ -x "$h" ] || err "hook script $h is not executable"
done

# MCP servers used by some agent
for s in $(jq -r '.mcpServers // {} | keys[]' "$MCP" 2>/dev/null); do
  if grep -l "^tools:.*mcp__${s}__" .claude/agents/*.md >/dev/null 2>&1; then
    ok "MCP server '$s' used by: $(grep -l "^tools:.*mcp__${s}__" .claude/agents/*.md | xargs -n1 basename | sed 's/\.md$//' | tr '\n' ' ')"
  else
    err "MCP server '$s' is not used by any agent"
  fi
done
for t in $(grep -ho 'mcp__[a-z0-9-]*__' .claude/agents/*.md | sort -u); do
  s="${t#mcp__}"; s="${s%__}"
  jq -e --arg s "$s" '.mcpServers | has($s)' "$MCP" >/dev/null 2>&1 || err "agents reference MCP server '$s' that is not in $MCP"
done

# one-writer audit over concrete probe paths
owners_of() {
  local rel="$1" a pat hit out=""
  for a in $(jq -r '.agents | keys[]' "$POLICY"); do
    case "$a" in __*) continue ;; esac
    hit=0
    while IFS= read -r pat; do [ -z "$pat" ] && continue; case "$rel" in $pat) hit=1 ;; esac; done <<EOF
$(jq -r --arg a "$a" '.agents[$a].write_allow[]' "$POLICY")
EOF
    if [ "$hit" -eq 1 ]; then
      while IFS= read -r pat; do [ -z "$pat" ] && continue; case "$rel" in $pat) hit=0 ;; esac; done <<EOF
$(jq -r --arg a "$a" '.agents[$a].write_deny[]' "$POLICY")
EOF
    fi
    [ "$hit" -eq 1 ] && out="$out $a"
  done
  printf '%s' "${out# }"
}
PROBES="CLAUDE.md=factory-engineer
docs/agents.md=factory-engineer
.claude/agents/example.md=factory-engineer
.claude/hooks/example.sh=factory-engineer
.claude/commands/deploy.md=factory-engineer
.claude/settings.json=factory-engineer
.mcp.json=factory-engineer
build.sbt=build-engineer
project/plugins.sbt=build-engineer
project/build.properties=build-engineer
project/Dependencies.scala=build-engineer
project/Versions.scala=dependency-updater
.scalafmt.conf=build-engineer
compose.yaml=build-engineer
packaging/docker/services.Dockerfile=build-engineer
.gitignore=build-engineer
modules/core/src/main/scala/scholarchain/core/Paper.scala=domain-engineer
modules/core/src/main/resources/reference.conf=domain-engineer
modules/core/src/test/scala/scholarchain/core/PaperCodecSpec.scala=domain-engineer
datasets/dataset-manifest.yaml=dataset-engineer
datasets/scripts/download.sh=dataset-engineer
datasets/schemas/README.md=dataset-engineer
datasets/licenses/LICENSES.md=dataset-engineer
modules/hadoop/src/main/scala/scholarchain/hadoop/ParseJob.scala=hadoop-engineer
modules/hadoop/src/it/scala/scholarchain/hadoop/ParseJobIT.scala=hadoop-engineer
modules/entity-resolution/src/main/resources/thresholds.conf=entity-resolution-engineer
modules/spark/src/main/scala/scholarchain/spark/GraphBuild.scala=spark-engineer
modules/storage/src/main/scala/scholarchain/storage/NeptuneLoader.scala=storage-engineer
modules/rag/src/main/resources/prompts/answer.md=rag-engineer
modules/services/src/main/scala/scholarchain/services/Routes.scala=service-engineer
tests/src/test/scala/scholarchain/tests/CrossModuleSpec.scala=test-engineer
infra/terraform/main.tf=infra-engineer
infra/scripts/deploy/deploy.sh=infra-engineer
infra/scripts/smoke/smoke.sh=infra-engineer
infra/scripts/rollback/rollback.sh=infra-engineer
infra/scripts/pipeline/run-stage.sh=infra-engineer
infra/scripts/cleanup/cleanup.sh=infra-engineer
.github/workflows/ci.yml=infra-engineer
records/deployments/example.md=deploy-engineer
records/releases/example.md=deploy-engineer
experiments/manifests/example.yaml=experiment-engineer
experiments/results/raw/example.json=experiment-engineer
load-tests/k6/example.js=experiment-engineer
README.md=documentation-engineer
docs/architecture.md=documentation-engineer
docs/report/final-report.md=documentation-engineer
docs/diagrams/pipeline.mmd=documentation-engineer
docs/demo/demo-script.md=documentation-engineer
docs/incidents/example.md=incident-responder
records/dependency-updates/example.md=dependency-updater
docs/agent-runs/README.md=UNOWNED
docs/agent-runs/phase-01.md=UNOWNED"
NPROBE=0
while IFS= read -r line; do
  [ -z "$line" ] && continue
  rel="${line%%=*}"; want="${line#*=}"
  got="$(owners_of "$rel")"
  NPROBE=$((NPROBE+1))
  case "$got" in *" "*) err "one-writer violation: $rel owned by [$got]"; continue ;; esac
  if [ "$want" = "UNOWNED" ]; then
    [ -z "$got" ] && warn "ownership gap (pending ratification): $rel has no owner" || err "$rel expected UNOWNED but owned by $got"
  elif [ "$got" != "$want" ]; then
    err "ownership mismatch: $rel expected $want, policy gives '${got:-nobody}'"
  fi
done <<EOF
$PROBES
EOF
ok "one-writer probes evaluated: $NPROBE"
# every agent with a territory has at least one probe
for a in $NAMES; do
  wa="$(jq -r --arg a "$a" '.agents[$a].write_allow | length' "$POLICY" 2>/dev/null)"
  [ "${wa:-0}" -gt 0 ] || continue
  printf '%s' "$PROBES" | grep -q "=$a\$" || err "agent $a owns paths but has no one-writer probe"
done

printf 'validate-agents (%s mode)\n%s%s%s' "$MODE" "$OKS" "$WARNS" "$ERRS"
if [ -n "$ERRS" ]; then
  if [ "$MODE" = "hook" ]; then
    printf 'validate-agents: constitutional files have defects (above). Fix them before reporting.\n' >&2
    printf '%s' "$ERRS" >&2
    exit 2
  fi
  exit 1
fi
printf 'RESULT: PASS (%s warnings)\n' "$(printf '%s' "$WARNS" | grep -c . || true)"
exit 0
