#!/usr/bin/env bash
# dangerous-command-guard.sh -- PreToolUse hook (matcher: Bash|mcp__aws-api__call_aws)
#
# FLOOR INVARIANT. Applies to every agent and to the orchestrator.
# Blocks (exit 2, reason on stderr):
#   - recursive deletes / permission wipes of the repo, home, or system roots
#   - git reset --hard, git clean -fd/-fx, history rewrites, discard-all checkouts
#   - disk wipes (mkfs, dd of=/dev/*, diskutil erase*, wipefs, shred), sudo/doas
#   - terraform/tofu/terragrunt apply and destroy in every form and via wrappers
#     (bash -c, docker images, make/just/task targets, scripts it can read),
#     plus state-mutating terraform verbs (state rm/mv/push, import, taint,
#     refresh, ...) and -auto-approve
#   - git push --force / -f / --force-with-lease / --force-if-includes / --mirror /
#     --delete / +refspec / :refspec
#   - destructive or access-opening AWS CLI operations (S3, DynamoDB, Neptune,
#     neptunedata, S3 Vectors, ECR, KMS, EMR, IAM, EC2 ...)
#   - direct EMR step submission and cluster creation (add-steps, run-job-flow,
#     create-cluster; human-only), and starting a Step Functions execution
#     (start-execution, start-sync-execution, redrive-execution), because the
#     pipeline state machine adds EMR steps
#   - secret reads through the shell (.env*, credentials, keys, tfstate, tfvars and
#     tfvars.json (not tfvars.example), tfplan and tfplan.log,
#     Secrets Manager / SSM / KMS decrypt, credential helpers), including a recursive
#     search (grep -r, diff -r, rg --no-ignore, git grep --no-index, ...) over the
#     repository root or above, infra, or the infra/terraform tree, and a glob into the
#     terraform tree that could match a state, plan, or tfvars name, and a directory-walking
#     scanner (trivy, checkov, tfsec, tflint, ...) over those directories without the
#     terraform.tfstate.d, .terraform, and env exclusions for every stack it reaches
#   - direct AWS infrastructure mutation outside Terraform (policy rule; scripts
#     authored by infra-engineer are exempt from this rule only)
# Fails closed when jq is unavailable or the payload cannot be parsed.
# Bash 3.2 compatible (macOS default).

set -u
# Claude Code treats any exit other than 2 as non-blocking, and lets the tool run after a hook
# times out (both observed). So a crash must become a block, and the checks stop themselves
# at this deadline, well before the 90-second hook timeout in .claude/settings.json.
trap 'rc=$?; [ "$rc" -eq 0 ] || [ "$rc" -eq 2 ] || { echo "dangerous-command-guard: internal error $rc; failing closed." >&2; exit 2; }' EXIT
HOOK_DEADLINE=60

INPUT="$(cat)"
if ! command -v jq >/dev/null 2>&1; then
  echo "dangerous-command-guard: jq not found; failing closed." >&2
  exit 2
fi

TOOL="$(printf '%s' "$INPUT" | jq -r '.tool_name // ""' 2>/dev/null)" || { echo "dangerous-command-guard: unparseable hook payload; failing closed." >&2; exit 2; }
CWD="$(printf '%s' "$INPUT" | jq -r '.cwd // ""' 2>/dev/null)"
PROJ="${CLAUDE_PROJECT_DIR:-${CWD:-$(pwd)}}"
[ -z "$CWD" ] && CWD="$PROJ"

if [ "$TOOL" = "mcp__aws-api__call_aws" ]; then
  CMD="$(printf '%s' "$INPUT" | jq -r '.tool_input.cli_command | if type=="array" then join("\n") else (. // "") end' 2>/dev/null)"
  # If this field is ever renamed the guard must not pass everything through.
  [ -n "$CMD" ] || { echo "dangerous-command-guard: no cli_command in the call_aws payload; failing closed." >&2; exit 2; }
else
  CMD="$(printf '%s' "$INPUT" | jq -r '.tool_input.command // ""' 2>/dev/null)"
fi
[ -z "$CMD" ] && exit 0

block() {
  printf 'dangerous-command-guard: BLOCKED by floor invariant [%s].\n%s\nThis is not overridable by any agent. Route the need to the orchestrator; destructive, apply, and force operations are performed only by a human outside Claude Code.\n' "$1" "$2" >&2
  exit 2
}

[ "${#CMD}" -le 65536 ] || block "too-long-to-check" "A command over 65536 characters cannot be checked within the hook timeout."

# Normalise: strip quotes and backslashes (defeats t"erraform" and 'apply'),
# fold newlines and tabs into spaces, squeeze spaces, lowercase.
norm() {
  printf '%s' "$1" | tr -d "\"'\\\\" | tr '\n\t' '  ' | tr -s ' ' | tr '[:upper:]' '[:lower:]'
}

# Split a normalised string into simple segments on ; & | ( ) and backticks.
segments() {
  printf '%s' "$1" | tr ';&|()`' '\n\n\n\n\n\n' | sed 's/^ *//; s/ *$//' | grep -v '^$' || true
}

# Like norm, but a newline stays a command separator: a line ending in an odd number of
# backslashes (a continuation) is joined to the next, while \\ at the end of a line is a literal
# backslash and keeps the newline. Then quotes and backslashes are stripped, tabs folded, spaces
# squeezed, case lowered. awk ends its output with the sentinel __norm_nl_end__; the caller
# refuses the command when the sentinel is missing (awk failed or stopped early).
norm_nl() {
  printf '%s\n' "$1" | LC_ALL=C awk '
    { n = 0; if (match($0, /\\+$/)) n = RLENGTH
      if (n % 2 == 1) printf "%s", substr($0, 1, length($0) - 1); else print }
    END { print "__norm_nl_end__" }' | LC_ALL=C tr -d "\"'\\\\" | LC_ALL=C tr '\t' ' ' | LC_ALL=C tr -s ' ' | LC_ALL=C tr '[:upper:]' '[:lower:]'
}

home_lc="$(printf '%s' "${HOME:-/nonexistent}" | tr '[:upper:]' '[:lower:]')"
proj_lc="$(printf '%s' "$PROJ" | tr '[:upper:]' '[:lower:]')"

is_danger_target() {
  # $1 = lowercased path token (quotes already stripped; no expansion performed)
  local t="$1" rest
  [ "$t" != "/" ] && t="${t%/}"
  case "$t" in
    /|/\*|\~|\~/\*|\*|.|./\*|..|../\*|\$home|\$home/\*|\${home}|\${home}/\*|.git|./.git) return 0 ;;
    /users|/home|/etc|/usr|/bin|/sbin|/var|/system|/library|/applications|/opt|/private|/private/var|/private/etc|/volumes) return 0 ;;
  esac
  [ "$t" = "$home_lc" ] || [ "$t" = "$home_lc/*" ] && return 0
  [ "$t" = "$proj_lc" ] || [ "$t" = "$proj_lc/*" ] || [ "$t" = "$proj_lc/.git" ] && return 0
  case "$t" in
    /users/*|/home/*|/volumes/*)
      rest="${t#/*/}"
      case "$rest" in */*) return 1 ;; *) return 0 ;; esac ;;
  esac
  return 1
}

check_rm_find_chmod() {
  # $1 = one normalised segment
  local seg="$1" w first recursive=0 tok
  set -f
  # shellcheck disable=SC2086
  set -- $seg
  set +f
  # skip leading env assignments and common wrappers
  while [ $# -gt 0 ]; do
    case "$1" in
      *=*) shift ;;
      sudo|doas) block "privilege-escalation" "Command: $seg" ;;
      nohup|nice|time|command|builtin|exec|xargs|env|eval) shift ;;
      bash|sh|zsh|dash|ksh) if [ "${2:-}" = "-c" ]; then shift 2; else break; fi ;;
      *) break ;;
    esac
  done
  [ $# -eq 0 ] && return 0
  first="$1"; shift
  first="${first##*/}"
  case "$first" in
    rm|srm|unlink)
      for tok in "$@"; do
        case "$tok" in --recursive|-*[rR]*) case "$tok" in --*) [ "$tok" = "--recursive" ] && recursive=1 ;; *) recursive=1 ;; esac ;; esac
        [ "$tok" = "--no-preserve-root" ] && block "recursive-delete" "rm with --no-preserve-root: $seg"
      done
      if [ "$recursive" -eq 1 ]; then
        for tok in "$@"; do
          case "$tok" in -*) continue ;; esac
          is_danger_target "$tok" && block "recursive-delete" "Recursive delete of a protected path ($tok): $seg"
        done
      fi ;;
    find)
      case " $seg " in *" -delete "*|*" -exec rm"*|*" -execdir rm"*|*" -exec shred"*)
        for tok in "$@"; do
          case "$tok" in -*) break ;; esac
          is_danger_target "$tok" && block "recursive-delete" "find-delete over a protected path ($tok): $seg"
        done ;;
      esac ;;
    chmod|chown|chgrp)
      for tok in "$@"; do case "$tok" in -*[rR]*|--recursive) recursive=1 ;; esac; done
      if [ "$recursive" -eq 1 ]; then
        for tok in "$@"; do
          case "$tok" in -*) continue ;; esac
          is_danger_target "$tok" && block "permission-wipe" "Recursive $first on a protected path ($tok): $seg"
        done
        case " $seg " in *" 777 "*|*" 000 "*|*" a+rwx "*|*" a-rwx "*) block "permission-wipe" "Recursive world-writable or zeroed permissions: $seg" ;; esac
      fi ;;
    mkfs|mkfs.*|wipefs|shred|fdisk|sfdisk|parted|newfs_*) block "disk-wipe" "Disk formatting or wiping tool: $seg" ;;
    diskutil)
      case " $seg " in *" erase"*|*" zerodisk"*|*" randomdisk"*|*" secureerase"*|*" reformat"*|*" partitiondisk"*|*" apfs deletecontainer"*|*" apfs deletevolume"*) block "disk-wipe" "diskutil destructive verb: $seg" ;; esac ;;
    dd)
      case " $seg " in *" of=/dev/"*) block "disk-wipe" "dd writing to a device: $seg" ;; esac ;;
  esac
  return 0
}

check_git() {
  local seg="$1"
  case " $seg " in
    *" git "*|"git "*) ;;
    *) return 0 ;;
  esac
  # isolate the part from the git verb onwards
  local s2=" $seg"
  local g="${s2#* git }"
  # drop git global options like -c x=y, -C dir
  while :; do
    case "$g" in
      "-c "*) g="${g#-c }"; g="${g#* }" ;;
      "-C "*) g="${g#-C }"; g="${g#* }" ;;
      "--no-pager "*|"--git-dir="*|"--work-tree="*) g="${g#* }" ;;
      *) break ;;
    esac
  done
  case "$g" in
    "push"|"push "*)
      local tok
      set -f
      # shellcheck disable=SC2086
      set -- $g
      set +f
      shift
      for tok in "$@"; do
        case "$tok" in
          --force|--force=*|--force-with-lease|--force-with-lease=*|--force-if-includes|--mirror|--delete|--prune) block "force-push" "Forced, mirroring, or deleting push: git $g" ;;
          --*) ;;
          -*f*|-*d*) block "force-push" "Short force/delete flag ($tok): git $g" ;;
          +*) block "force-push" "+refspec push ($tok): git $g" ;;
          :*) block "force-push" "Remote-branch deletion refspec ($tok): git $g" ;;
        esac
      done ;;
    "reset "*--hard*|"reset --hard"*) block "git-reset-hard" "git reset --hard discards work: git $g" ;;
    "clean"|"clean "*)
      case " $g " in *" -n "*|*" --dry-run "*|*" -"[a-z]*n*" "*) ;; *) block "git-clean" "git clean without --dry-run deletes untracked work: git $g" ;; esac ;;
    "checkout -- ."*|"checkout ."|"checkout . "*|"restore ."|"restore . "*|"restore --staged --worktree ."*) block "git-discard-all" "Discards all uncommitted changes: git $g" ;;
    "filter-branch"*|"filter-repo"*|"update-ref -d"*|"reflog expire"*|"gc --prune=now"*) block "git-history-rewrite" "History rewrite or ref destruction: git $g" ;;
    "branch -D "*|"branch --delete --force "*) case " $g " in *" main"*|*" master"*|*" release"*) block "git-shared-branch-delete" "Force-deleting a shared branch: git $g" ;; esac ;;
  esac
  return 0
}

check_terraform() {
  local s="$1"
  # direct, -chdir, docker-image, and wrapper forms of apply/destroy
  if printf '%s' "$s" | grep -Eq '(^|[^a-z0-9_-])(terraform|tofu|terragrunt|tf|tfwrapper)[^ ]*( [^ ]+)* (apply|destroy)( |$)'; then
    block "terraform-apply-destroy" "terraform apply/destroy is denied in every form. A human runs approved applies outside Claude Code. Command: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^|[^a-z0-9_-])(terraform|tofu|terragrunt)[^ ]*( [^ ]+)* (run-all|run --all|run) (apply|destroy)'; then
    block "terraform-apply-destroy" "terragrunt run-all apply/destroy: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^| )-auto-approve( |=|$)'; then
    block "terraform-apply-destroy" "-auto-approve is never permitted: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^|[^a-z0-9_-])(terraform|tofu|terragrunt)[^ ]*( [^ ]+)* (state (rm|mv|push|replace-provider)|force-unlock|import|taint|untaint|workspace delete|refresh)( |$)'; then
    block "terraform-apply-destroy" "State-mutating terraform verb (deployment-equivalent): $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^|[^a-z0-9_-])(cdktf (deploy|destroy)|pulumi (up|destroy|update))( |$)'; then
    block "terraform-apply-destroy" "IaC apply/destroy through another wrapper: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^|[^a-z0-9_-])(make|gmake|just|task|npm run|yarn|pnpm run|pnpm|mise run)( [^ ]+)* [a-z0-9_:./-]*(apply|destroy)[a-z0-9_:./-]*( |$)'; then
    block "terraform-apply-destroy" "Build-tool target named apply/destroy is treated as a terraform wrapper: $s"
  fi
  return 0
}

INFRA_SERVICES=" ec2 iam kms emr emr-serverless emr-containers neptune neptune-graph dynamodb ecr ecr-public s3api s3control s3vectors cloudformation ecs eks lambda rds opensearch opensearchserverless es elbv2 elb apigateway apigatewayv2 route53 secretsmanager ssm logs cloudwatch events scheduler sns sqs acm wafv2 cloudfront autoscaling application-autoscaling organizations sso-admin bedrock bedrock-agent glue athena stepfunctions "

# $1 = normalised text, $2 = "direct" or "script"
check_aws() {
  local text="$1" mode="$2" line svc op rest tok
  # each aws invocation, up to the next ; & | ( ) or backtick
  printf '%s' "$text" | tr ';&|()`' '\n\n\n\n\n\n' | grep -Eo '(^|[^a-z0-9_-])aws( [^ ]+)+' | sed 's/^[^a]*aws/aws/' | while IFS= read -r line; do
    set -f
    # shellcheck disable=SC2086
    set -- $line
    set +f
    shift # aws
    svc=""; op=""
    while [ $# -gt 0 ]; do
      case "$1" in
        --profile|--region|--output|--endpoint-url|--query|--color|--cli-read-timeout|--cli-connect-timeout|--ca-bundle|--cli-binary-format) shift; [ $# -gt 0 ] && shift ;;
        -*) shift ;;
        *) if [ -z "$svc" ]; then svc="$1"; elif [ -z "$op" ]; then op="$1"; shift; break; fi; shift ;;
      esac
    done
    rest=" $* "
    [ -z "$svc" ] && continue
    reason=""
    # ---- floor: destructive and access-opening operations ----
    case "$op" in
      delete*|terminate*|remove*|deregister*|batch-delete*|purge*|disable*|detach*|reset*|stop*|reboot*|failover*|schedule-key-deletion|retire-grant|revoke*|abort*)
        reason="destructive AWS operation '$svc $op'" ;;
    esac
    case "$svc:$op" in
      s3:rm|s3:rb|s3:mv) reason="destructive S3 operation 's3 $op'" ;;
      s3:sync) case "$rest" in *" --delete "*) reason="'s3 sync --delete' deletes objects" ;; esac ;;
      s3api:put-bucket-policy|s3api:put-bucket-acl|s3api:put-object-acl|s3api:put-public-access-block|s3api:put-bucket-lifecycle-configuration|s3api:put-bucket-lifecycle|s3api:put-bucket-versioning|s3api:put-bucket-ownership-controls|s3api:put-bucket-website|s3control:put-public-access-block|s3control:put-access-point-policy)
        reason="S3 access or retention change '$svc $op'" ;;
      s3vectors:put-vector-bucket-policy) reason="S3 Vectors access change" ;;
      dynamodb:batch-write-item|dynamodb:transact-write-items|dynamodb:update-table|dynamodb:update-time-to-live) reason="DynamoDB bulk mutation/table change '$op'" ;;
      neptune:modify-db-cluster|neptune:modify-db-instance|neptune:modify-db-cluster-parameter-group|neptune:promote-read-replica-db-cluster) reason="Neptune cluster mutation '$op'" ;;
      neptunedata:execute-gremlin-query|neptunedata:execute-open-cypher-query|neptunedata:execute-gremlin-profile-query|neptunedata:execute-open-cypher-explain-query)
        case "$rest" in *drop*|*delete*|*detach*|*remove*) reason="Neptune data deletion query" ;; esac ;;
      ecr:set-repository-policy|ecr:put-lifecycle-policy|ecr:put-registry-policy|ecr:put-image-tag-mutability) reason="ECR policy/retention change '$op'" ;;
      kms:put-key-policy|kms:create-grant|kms:update-alias|kms:update-primary-region) reason="KMS key access change '$op'" ;;
      emr:set-termination-protection|emr:modify-instance-groups|emr:modify-instance-fleet|emr:put-auto-scaling-policy|emr:put-managed-scaling-policy|emr:put-block-public-access-configuration|emr:modify-cluster|emr:set-keep-job-flow-alive-when-no-steps)
        reason="EMR protection/scale change '$op' (expensive scale changes escalate to a human)" ;;
      ec2:modify-snapshot-attribute|ec2:modify-image-attribute|ec2:authorize-security-group-ingress) reason="EC2 access-opening operation '$op'" ;;
      *:add-permission) reason="resource-policy grant '$svc $op'" ;;
    esac
    case "$svc" in
      iam|organizations|sso-admin|identitystore)
        case "$op" in get-*|list-*|simulate-*|generate-*|describe-*|"") ;; *) reason="IAM/identity mutation '$svc $op' (privilege grants are denied)" ;; esac ;;
    esac
    if [ -n "$reason" ]; then
      printf 'FLOOR|destructive-aws|%s|aws %s %s\n' "$reason" "$svc" "$op"
      continue
    fi
    [ "$mode" = "script" ] && continue
    # ---- floor: secret reads ----
    case "$svc:$op" in
      secretsmanager:get-secret-value|secretsmanager:batch-get-secret-value|ssm:get-parameter|ssm:get-parameters|ssm:get-parameters-by-path|ssm:get-parameter-history|kms:decrypt|sts:get-session-token|ecr:get-login-password|ecr:get-authorization-token|configure:get|configure:export-credentials|codeartifact:get-authorization-token)
        printf 'FLOOR|secret-read|secret material retrieval|aws %s %s\n' "$svc" "$op"; continue ;;
    esac
    # ---- policy: AWS infrastructure only through Terraform ----
    case "$INFRA_SERVICES" in *" $svc "*)
      case "$svc:$op" in
        dynamodb:put-item|dynamodb:update-item|s3vectors:put-vectors|s3api:put-object|s3api:create-multipart-upload|s3api:upload-part|s3api:complete-multipart-upload|logs:start-query|athena:start-query-execution|glue:start-job-run) ;;
        *) case "$op" in create-*|modify-*|update-*|put-*|attach-*|associate-*|authorize-*|enable-*|run-*|start-*|import-*|register-*|restore-*|copy-*|replace-*|set-*|deploy|package|tag-*|untag-*|tag-resource|untag-resource)
             printf 'POLICY|terraform-only|direct AWS infrastructure mutation must go through Terraform (infra-engineer authors, human applies)|aws %s %s\n' "$svc" "$op" ;;
           esac ;;
      esac ;;
    esac
  done
}

# EMR step submission and cluster creation are human-only. Checked on the whole command text
# rather than through check_aws, so any global flags and a second command folded onto one line
# (multi-command call_aws) are still seen. Direct commands only: approved scripts contain these
# verbs for the human to run, and the agent fence gates their modes.
check_emr_human_only() {
  local s="$1" end='( |$|[;&|)>])'
  if printf '%s' "$s" | grep -Eq "(^|[^a-z0-9_-])aws( [^ ]+)* (add-steps|run-job-flow)$end" ||
     printf '%s' "$s" | grep -Eq "(^|[^a-z0-9_-])aws( [^ ]+)* emr( [^ ]+)* create-cluster$end"; then
    block "emr-human-only" "EMR step submission and cluster creation are run by a human outside Claude Code. Command: $s"
  fi
  # The pipeline state machine adds EMR steps, so starting or redriving an execution is a submit.
  if printf '%s' "$s" | grep -Eq "(^|[^a-z0-9_-])aws( [^ ]+)* stepfunctions( [^ ]+)* (start-execution|start-sync-execution|redrive-execution)$end"; then
    block "emr-human-only" "Starting a Step Functions execution submits the pipeline's EMR steps and is run by a human outside Claude Code. Command: $s"
  fi
}

# A glob that would pick up a secret file by name, such as cat .en? or curl -d @.e*. A pattern
# that matches everything (*, *.*) is not refused, because ordinary commands use those.
check_secret_globs() {
  local s="$1" tok base sample words bv v
  # Only a glob character the shell would see counts. Read the raw command so that a quoted or
  # escaped character becomes \002, which matches no file name, while the word stays joined:
  # '.en'* reads as .en*. A substitution or a nested shell re-reads quoted text as code, and a
  # comment, newline, or heredoc can make this reading disagree with the shell about where a
  # quote ends. All of those keep the plain reading, where every glob character counts.
  local nl='
'
  words="$s"
  case "$CMD" in
    *'$('*|*'`'*|*"$nl"*|*'#'*|*'<<'*) ;;
    *)
      if ! printf '%s' "$CMD" | tr '[:upper:]' '[:lower:]' | grep -Eq '(^|[^a-z0-9_.-])((bash|sh|zsh|dash|ksh)( [^ ]+)* -[a-z]*c( |$)|(bash|sh|zsh|dash|ksh) *($|[;&|<])|(eval|source|xargs|ssh)( |$))'; then
        words="$(printf '%s\n' "$CMD" | LC_ALL=C awk '
          function lit(c) { if (c ~ /[][*?{} \t;&|()<>`]/) printf "\002"; else printf "%s", c }
          {
            n = length($0)
            for (i = 1; i <= n; i++) {
              c = substr($0, i, 1)
              if (q == "s") { if (c == "\047") q = ""; else lit(c); continue }
              if (q == "a") { if (c == "\\") { i++; lit(substr($0, i, 1)) } else if (c == "\047") q = ""; else lit(c); continue }
              if (q == "d") { if (c == "\"") q = ""; else if (c == "\\") { i++; lit(substr($0, i, 1)) } else lit(c); continue }
              if (c == "\\") { i++; lit(substr($0, i, 1)); continue }
              if (c == "\047") { q = "s"; continue }
              if (c == "\"") { q = "d"; continue }
              if (c == "$" && substr($0, i + 1, 1) == "\047") { q = "a"; i++; continue }
              printf "%s", c
            }
            if (q == "") printf " "; else printf "\002"
          }' | tr '[:upper:]' '[:lower:]')"
      fi ;;
  esac
  # This pipeline's status is tr's, so a failed awk shows only as no output.
  [ -n "$words" ] || words="$s"
  set -f
  # shellcheck disable=SC2086
  set -- $(printf '%s' "$words" | tr ';&|()`<>' '        ')
  set +f
  BRACE_EXP=""
  for tok in "$@"; do
    [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The secret-name checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
    case "$tok" in *'*'*|*'?'*|*'['*|*'{'*) ;; *) continue ;; esac
    tok="${tok##*=}"; tok="${tok#@}"
    # Simple comma alternatives are expanded and each one is checked: {.env,x} and {.en,}v name
    # .env. The literal results are also read by the name checks in check_secrets_shell.
    case "$tok" in *'{'*','*'}'*)
      bv="$(brace_variants "$tok")" || block "secret-read" "The brace group in $tok is too complex to check (nested, or over 64 results). Write the names out. Command: $s"
      BRACE_EXP="$BRACE_EXP $(printf '%s' "$bv" | tr '\n' ' ')"
      set -f
      for v in $bv; do sg_token "$v" "$s"; done
      set +f ;;
    esac
    sg_token "$tok" "$s"
  done
}

# Prints each expansion of the simple comma brace groups in $1, one per line. A group without a
# comma (a literal or a {a..z} range) is left as written. Fails if a group is nested or there
# would be more than 64 results.
brace_variants() {
  local todo="$1" out="" v pre rest grp post n=0 nl='
'
  todo="$todo$nl"
  while [ -n "$todo" ]; do
    v="${todo%%"$nl"*}"; todo="${todo#*"$nl"}"
    case "$v" in *'{'*'}'*) ;; *) out="$out$v$nl"; continue ;; esac
    pre="${v%%\{*}"; rest="${v#*\{}"; grp="${rest%%\}*}"; post="${rest#*\}}"
    case "$grp" in *'{'*) return 1 ;; esac
    case "$grp" in *,*) ;; *) out="$out$v$nl"; continue ;; esac
    while :; do
      n=$((n+1)); [ "$n" -le 64 ] || return 1
      todo="$todo$pre${grp%%,*}$post$nl"
      case "$grp" in *,*) grp="${grp#*,}" ;; *) break ;; esac
    done
  done
  printf '%s' "$out"
}

# One word with glob characters (from check_secret_globs). Refuses a pattern that would match a
# secret directory or file name.
sg_token() {
  local tok="$1" s="$2" rest comp base sample
  case "$tok" in *'*'*|*'?'*|*'['*|*'{'*) ;; *) return 0 ;; esac
    # A brace group left over could produce anything, so it counts as a glob: .en{u..w} reads as .en*.
    case "$tok" in *'{'*) tok="$(printf '%s' "$tok" | sed 's/{[^}]*}/*/g')" ;; esac
    # A dot-directory named by a pattern, such as ~/.s?h/*.
    rest="$tok"
    while :; do
      case "$rest" in */*) ;; *) break ;; esac
      comp="${rest%%/*}"; rest="${rest#*/}"
      case "$comp" in
        .*'*'*|.*'?'*|.*'['*)
          for sample in .ssh .aws .gnupg .kube .docker .secrets; do
            # shellcheck disable=SC2254
            case "$sample" in $comp) block "secret-read" "The pattern $tok would match a secret directory. Command: $s" ;; esac
          done ;;
      esac
    done
    base="${tok##*/}"
    case "$base" in
      '*'|'*.*'|'?*'|'**') return 0 ;;
      .*) set -- .env .envrc .env.local .env.production .netrc .pgpass .git-credentials .ssh .aws .gnupg .kube .docker .secrets ;;
      *) set -- credentials credentials.json id_rsa id_dsa id_ecdsa id_ed25519 server.pem server.key server.p12 server.pfx server.jks server.keystore terraform.tfstate terraform.tfstate.backup terraform.tfvars dev.tfvars.json dev.tfplan dev.tfplan.log ;;
    esac
    for sample in "$@"; do
      # shellcheck disable=SC2254
      case "$sample" in $base) block "secret-read" "The pattern $tok would match a secret file name. Command: $s" ;; esac
    done
  return 0
}

check_hadoop_destructive() {
  local s="$1"
  if printf '%s' "$s" | grep -Eq '(^|[^a-z0-9_-])(hadoop|hdfs)( [^ ]+)* (fs|dfs|org\.apache\.hadoop\.fs\.fsshell)( [^ ]+)* -(rm|rmr|rmdir|expunge|truncate|mv|put|copyfromlocal|movefromlocal|movetolocal|appendtofile|setrep|chmod|chown|chgrp|setfacl|setfattr|deletesnapshot|renamesnapshot|createsnapshot|touch|touchz|mkdir|cp)( |$)'; then
    block "destructive-hadoop" "Hadoop filesystem mutation. It reaches S3 through s3a:// and is performed only by a human. Command: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^|[^a-z0-9_-])(hadoop|hdfs)( [^ ]+)* (distcp|dfsadmin|s3guard|namenode)( |$)'; then
    block "destructive-hadoop" "Hadoop bulk or admin tool, performed only by a human. Command: $s"
  fi
}

check_secrets_shell() {
  local s="$1"
  check_secret_globs "$s"
  # The names a brace group expands to are checked like the rest of the command.
  s="$s$BRACE_EXP"
  if printf '%s' "$s" | grep -Eq '(^|[ /=:<@])\.env(rc)?([.][a-z0-9_.-]*)?( |$|[;&|)>])'; then
    block "secret-read" ".env* files are never read or written by agents. Use AWS Secrets Manager at runtime or approved placeholders. Command: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(\.aws/(credentials|config|sso/cache|cli/cache)|\.ssh/|(^|[ /=:<@])id_(rsa|dsa|ecdsa|ed25519)|[a-z0-9_-]\.(pem|p12|pfx|jks|keystore|key|tfstate|tfstate\.backup|tfvars|tfvars\.json|tfplan|tfplan\.log)( |$|[;&|)>,])|\*\.(tfstate|tfstate\.backup|tfvars|tfvars\.json|tfplan|tfplan\.log)( |$|[;&|)>,])|\.netrc|\.pgpass|\.git-credentials|\.docker/config\.json|\.gnupg/|\.kube/config|(^|[ =:<])(\./)?\.?secrets/)'; then
    block "secret-read" "Credential, key, state, or secret-store path referenced. Command: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^|[;&| ])(printenv|export -p|declare -x)( |$)|(^|[;&|] ?)env( *$| *[;&|])|security (find|dump)-(generic|internet)-password|security dump-keychain|gh auth token|git credential (fill|get)|(^|[;&| ])op (read|item get)|(^|[;&| ])vault (read|kv get)'; then
    block "secret-read" "Environment dump or credential-helper read. Command: $s"
  fi
}

run_checks() {
  # $1 = normalised text, $2 = direct|script, $3 = the same text with newlines kept (norm_nl).
  # The per-segment checks run on both readings: the folded one (as before, so a command built
  # across lines through a variable is still seen) and the per-line one (so a second line is not
  # merged into the first command).
  local text="$1" mode="$2" nltext="${3:-}" seg out kind
  while IFS= read -r seg; do
    [ -z "$seg" ] && continue
    [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
    check_rm_find_chmod "$seg"
    check_git "$seg"
    check_terraform "$seg"
    check_hadoop_destructive "$seg"
  done <<EOF
$(segments "$text")
$(segments "$nltext")
EOF
  if [ "$mode" = "direct" ]; then
    check_secrets_shell "$text"
    check_emr_human_only "$text"
    if printf '%s' "$text" | grep -Eq '(curl|wget)[^;&]*\| *(sudo )?(ba|z|da)?sh( |$)'; then
      block "remote-script-exec" "Piping a download into a shell is denied: $text"
    fi
  fi
  out="$(check_aws "$text" "$mode" | head -1)"
  if [ -n "$out" ]; then
    kind="${out%%|*}"
    rest="${out#*|}"; inv="${rest%%|*}"; rest="${rest#*|}"; why="${rest%%|*}"; what="${rest#*|}"
    if [ "$kind" = "FLOOR" ]; then
      block "$inv" "$why: $what"
    else
      printf 'dangerous-command-guard: BLOCKED by policy [%s]: %s (%s).\nRoute to infra-engineer for Terraform authoring; a human applies.\n' "$inv" "$why" "$what" >&2
      exit 2
    fi
  fi
}

# ---- Recursive and glob reads that can reach Terraform state or secret files ----
# A recursive search opens every file under its directory, including ignored ones, so a name
# check on the command text cannot see what it reads: grep -rn x infra/terraform printed
# per-file counts from terraform.tfstate and local.secret.tfvars. Refused here: a recursive
# content search or copy (grep -r family, diff -r, ag, ack, ugrep, rg with ignore rules turned
# off, git grep --no-index or --no-exclude-standard, cp -r/-a sources) over the repository root
# or above, infra, the infra/terraform tree, any directory named terraform, .terraform,
# terraform.tfstate.d, or a secret store, or a directory outside the repository other than the
# temp directories.
# Also refused: a glob into the terraform tree (or reaching it from the root or infra) that
# could match a state, plan, or tfvars name, and rg with a positive -g/--glob/--iglob over those
# directories. Long options are matched by prefix (--rec, --deref, --dir=rec, --no-inde), and a
# newline separates commands. Not refused: rg without -u, --no-ignore, or a positive glob, which
# relies on .gitignore, and git grep without --no-index or --no-exclude-standard, which reads
# tracked files. Neither is a guarantee (KNOWN OPEN in docs/agents.md).
TF_SECRET_SAMPLES="terraform.tfstate terraform.tfstate.backup local.secret.tfvars secrets.auto.tfvars dev.tfvars dev.auto.tfvars.json dev.tfplan dev.tfplan.log"
PROJ_P="$(cd "$PROJ" 2>/dev/null && pwd -P)" || PROJ_P="$PROJ"
PROJ_PL="$(printf '%s' "$PROJ_P" | tr '[:upper:]' '[:lower:]')"

# Prints the command with every quoted or escaped special character replaced by \002, case
# kept, so an unquoted glob or $ is one the shell would expand. Prints nothing when the
# plain reading must be used (same conditions as check_secret_globs).
qa_words() {
  local nl='
'
  case "$CMD" in *'$('*|*'`'*|*"$nl"*|*'#'*|*'<<'*) return 0 ;; esac
  printf '%s' "$CMD" | tr '[:upper:]' '[:lower:]' | grep -Eq '(^|[^a-z0-9_.-])((bash|sh|zsh|dash|ksh)( [^ ]+)* -[a-z]*c( |$)|(bash|sh|zsh|dash|ksh) *($|[;&|<])|(eval|source|xargs|ssh)( |$))' && return 0
  printf '%s\n' "$CMD" | LC_ALL=C awk '
    function lit(c) { if (c ~ /[][*?{} \t;&|()<>`$~]/) printf "\002"; else printf "%s", c }
    {
      n = length($0)
      for (i = 1; i <= n; i++) {
        c = substr($0, i, 1)
        if (q == "s") { if (c == "\047") q = ""; else lit(c); continue }
        if (q == "a") { if (c == "\\") { i++; lit(substr($0, i, 1)) } else if (c == "\047") q = ""; else lit(c); continue }
        if (q == "d") { if (c == "\"") q = ""; else if (c == "\\") { i++; lit(substr($0, i, 1)) } else if (c == "$") printf "$"; else lit(c); continue }
        if (c == "\\") { i++; lit(substr($0, i, 1)); continue }
        if (c == "\047") { q = "s"; continue }
        if (c == "\"") { q = "d"; continue }
        if (c == "$" && substr($0, i + 1, 1) == "\047") { q = "a"; i++; continue }
        printf "%s", c
      }
      if (q == "") printf " "; else printf "\002"
    }'
}

# $1 absolute directory. Prints why it is dangerous to traverse, or SAFE. Callers run it in a
# command substitution, so they treat anything other than SAFE, including no output, as dangerous.
dir_danger() {
  local p pl rel comp
  p="$(cd "$1" 2>/dev/null && pwd -P)" || p="$1"
  pl="$(printf '%s' "$p" | tr '[:upper:]' '[:lower:]')"
  pl="${pl%/}"; [ -z "$pl" ] && pl="/"
  if [ "$pl" = "/" ] || [ "$pl" = "$PROJ_PL" ]; then printf 'the repository root or above'; return 0; fi
  case "$PROJ_PL/" in "$pl"/*) printf 'the repository root or above'; return 0 ;; esac
  case "$pl" in
    "$PROJ_PL"/*) rel="${pl#"$PROJ_PL"/}" ;;
    /tmp|/tmp/*|/private/tmp|/private/tmp/*|/var/folders/*|/private/var/folders/*) printf 'SAFE'; return 0 ;;
    *) printf 'a directory outside the repository'; return 0 ;;
  esac
  case "$rel" in infra) printf 'the infra directory, above the terraform tree'; return 0 ;; esac
  case "$rel" in infra/terraform|infra/terraform/*) printf 'the infra/terraform tree, which holds Terraform state and tfvars'; return 0 ;; esac
  while :; do
    comp="${rel%%/*}"
    case "$comp" in terraform|.terraform|terraform.tfstate.d|secrets|.secrets|.aws|.ssh|.gnupg|.kube|.docker)
      printf 'a directory named %s' "$comp"; return 0 ;; esac
    case "$rel" in */*) rel="${rel#*/}" ;; *) break ;; esac
  done
  printf 'SAFE'
  return 0
}

# $1 a word with an unquoted glob, $2 base directory. Refuses a glob that could match a
# Terraform state, plan, or tfvars name inside the terraform tree, or reach one from above.
check_tf_glob() {
  local w="$1" base="$2" lit d rest last why sample
  lit="${w%%[*?[{]*}"
  case "$lit" in */*) d="${lit%/*}"; rest="${w#"$d"/}" ;; *) d=""; rest="$w" ;; esac
  case "$d" in "") d="$base" ;; /*) ;; *) d="$base/$d" ;; esac
  why="$(dir_danger "$d")"
  case "$why" in
    "the infra/terraform tree"*|"a directory named"*) ;;
    "the repository root or above"|"the infra directory"*) case "$rest" in */*) ;; *) return 0 ;; esac ;;
    SAFE|"a directory outside the repository") return 0 ;;
    *) block "secret-read" "The directory of the pattern $w could not be checked, so the command is refused. Command: $CMD" ;;
  esac
  last="${rest##*/}"
  case "$last" in *'{'*) last="$(printf '%s' "$last" | sed 's/{[^}]*}/*/g')" ;; esac
  for sample in $TF_SECRET_SAMPLES; do
    # shellcheck disable=SC2254
    case "$sample" in $last) block "secret-read" "The pattern $w could match Terraform state, a plan, or a tfvars file ($sample) under $why. Name the files you need explicitly. Command: $CMD" ;; esac
  done
  return 0
}

# ---- Directory-walking scanners over the terraform tree ----
# trivy, checkov, and tfsec walk the directory they scan and may open Terraform state. On the
# repository root, infra, or a directory in the infra/terraform tree they are refused unless the
# command excludes, for every stack it reaches, terraform.tfstate.d, .terraform, and env, and also
# every state or tfvars file found in the scanned tree outside those directories (a stack root
# can hold terraform.tfstate or local.secret.tfvars). Credited exclusions are literal paths from
# the repository root (no globs): trivy --skip-dirs and --skip-files, checkov --skip-path (a path,
# or a bare name, which checkov matches anywhere), tfsec --exclude-path. tflint, terrascan, kics,
# semgrep, gitleaks, trufflehog, snyk, grype, syft, and osv-scanner have no exclusion this guard
# credits and are refused on those directories outright. A tfvars file passed to any of them
# (--tf-vars, --var-file, --tfvars-file) is refused, since agents do not read tfvars.
NL='
'
sc_norm() { # $1 an exclusion value -> lowercase repository-relative path, or nothing
  local v
  v="$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')"
  case "$v" in ""|*"$(printf '\002')"*|*[*?[{$~\`]*) return 0 ;; esac
  case "/$v/" in */../*) return 0 ;; esac
  case "$v" in "$PROJ_PL"/*) v="${v#"$PROJ_PL"/}" ;; esac
  case "$v" in "$(printf '%s' "$PROJ" | tr '[:upper:]' '[:lower:]')"/*) v="${v#"$(printf '%s' "$PROJ" | tr '[:upper:]' '[:lower:]')"/}" ;; esac
  while :; do case "$v" in ./*) v="${v#./}" ;; *) break ;; esac; done
  while :; do case "$v" in *//*) v="${v%%//*}/${v#*//}" ;; *) break ;; esac; done
  while :; do case "$v" in */./*) v="${v%%/./*}/${v#*/./}" ;; *) break ;; esac; done
  v="${v%/}"
  case "$v" in /*) return 0 ;; esac
  printf '%s' "$v"
}
sc_excluded() { # $1 lowercase repository-relative path, $2 d|f
  local p="$1" line k v
  while IFS= read -r line; do
    [ -z "$line" ] && continue
    k="${line%%:*}"; v="${line#*:}"
    case "$k" in
      d) [ "$p" = "$v" ] && return 0; case "$p" in "$v"/*) return 0 ;; esac ;;
      f) [ "$2" = f ] && [ "$p" = "$v" ] && return 0 ;;
      n) case "/$p/" in */"$v"/*) return 0 ;; esac ;;
    esac
  done <<EOF
$SC_EXCL
EOF
  return 1
}
check_scanner() { # $1 tool (lowercase), $2 base directory, $3 1 if the directory is unknown, then the words
  local tool="$1" base="$2" unk="$3" w prev="" opt val sub="" tgts="" found=0 d why p pl rel rest first stacks root s x item k v items
  shift 3
  SC_EXCL=""
  # Help and version only as the first word. -v means version only for trivy, tflint, and checkov;
  # for gitleaks, grype, syft, kics, semgrep, and terrascan it means verbose.
  case "${1:-}" in --help|-h|--version|version|help) return 0 ;; esac
  case "$tool:${1:-}" in trivy:-v|tflint:-v|checkov:-v) return 0 ;; esac
  if [ "$tool" = trivy ]; then
    # A flag value can sit where the subcommand would be (trivy --cache-dir image config ...), so any
    # word naming a directory-reading subcommand makes this a directory scan.
    for w in "$@"; do
      case "$(printf '%s' "$w" | tr '[:upper:]' '[:lower:]')" in config|conf|fs|filesystem|rootfs|repo|repository|vm) sub=dir; break ;; esac
    done
    if [ "$sub" != dir ]; then
      for w in "$@"; do case "$w" in -*) ;; *) sub="$(printf '%s' "$w" | tr '[:upper:]' '[:lower:]')"; break ;; esac; done
      case "$sub" in ""|image|i|kubernetes|k8s|sbom|server|plugin|module|clean|convert|registry|aws|vex) return 0 ;; esac
    fi
  fi
  for w in "$@"; do
    [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The scanner checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
    opt=""; val=""
    if [ -n "$prev" ]; then
      opt="$prev"; val="$w"; prev=""
    else
      case "$w" in
        --skip-dirs|--skip-files|--skip-path|--exclude-path|--tf-vars|--var-file|--tfvars-file|--tfvars) prev="$w"; continue ;;
        --*=*) opt="${w%%=*}"; val="${w#*=}" ;;
        -*) continue ;;
        *) val="$w" ;;
      esac
    fi
    case "$opt" in
      --tf-vars|--var-file|--tfvars-file|--tfvars)
        case "$val" in *"$(printf '\002')"*|*[*?[{$~\`]*)
          block "secret-read" "$tool $opt $val cannot be checked, because the shell expands it, and agents do not read tfvars files. Command: $CMD" ;; esac
        # Scanners take a comma-separated list here, so each item is checked.
        set -f
        for v in $(printf '%s' "$val" | tr ',' ' '); do
          case "$(printf '%s' "$v" | tr '[:upper:]' '[:lower:]')" in *.tfvars|*.tfvars.json)
            set +f
            block "secret-read" "$tool $opt $val: agents do not read tfvars files, so a scanner may not be given one. Command: $CMD" ;; esac
        done
        set +f
        continue ;;
      --skip-dirs|--skip-files|--skip-path|--exclude-path)
        set -f
        for v in $(printf '%s' "$val" | tr ',' ' '); do
          v="$(sc_norm "$v")"; [ -n "$v" ] || continue
          case "$tool:$opt" in
            trivy:--skip-dirs) SC_EXCL="${SC_EXCL}d:$v$NL" ;;
            trivy:--skip-files) SC_EXCL="${SC_EXCL}f:$v$NL" ;;
            tfsec:--exclude-path) SC_EXCL="${SC_EXCL}d:$v${NL}f:$v$NL" ;;
            checkov:--skip-path) case "$v" in */*) SC_EXCL="${SC_EXCL}d:$v${NL}f:$v$NL" ;; *) SC_EXCL="${SC_EXCL}n:$v$NL" ;; esac ;;
          esac
        done
        set +f
        continue ;;
    esac
    case "$val" in ""|*"$(printf '\002')"*) continue ;; esac
    case "$val" in *'$'*|'~'*|*'`'*|*[*?[{]*) block "secret-read" "$tool: the argument $val cannot be checked, because the shell expands it, so it could name the terraform tree. Command: $CMD" ;; esac
    case "/$val/" in */../*) block "secret-read" "$tool: '..' in $val could reach the terraform tree. Name the directory from the repository root. Command: $CMD" ;; esac
    case "$val" in /*) d="$val" ;; *)
      [ -e "$base/$val" ] && [ "$unk" -eq 1 ] && block "secret-read" "$tool after a change of directory cannot be checked. Run from the repository root. Command: $CMD"
      d="$base/$val" ;;
    esac
    if [ -d "$d" ]; then tgts="$tgts$d$NL"; elif [ -e "$d" ]; then found=1; fi
  done
  if [ -z "$tgts" ] && [ "$found" -eq 0 ]; then
    [ "$unk" -eq 0 ] || block "secret-read" "$tool after a change of directory cannot be checked. Run from the repository root. Command: $CMD"
    tgts="$base$NL"
  fi
  while IFS= read -r d; do
    [ -z "$d" ] && continue
    why="$(dir_danger "$d")"
    [ "$why" = SAFE ] && continue
    why="${why:-a directory that could not be checked}"
    case "$tool" in trivy|checkov|tfsec) ;; *)
      block "secret-read" "$tool walks $d ($why) and has no exclusion this guard credits, so it is refused there. Scan a directory outside infra/terraform, or ask the human to run it. Command: $CMD" ;;
    esac
    p="$(cd "$d" 2>/dev/null && pwd -P)" || p="$d"
    pl="$(printf '%s' "$p" | tr '[:upper:]' '[:lower:]')"; pl="${pl%/}"
    if [ "$pl" = "$PROJ_PL" ]; then rel=""; else
      case "$pl" in "$PROJ_PL"/*) rel="${pl#"$PROJ_PL"/}" ;; *)
        block "secret-read" "$tool walks $d ($why), outside the repository. Command: $CMD" ;; esac
    fi
    stacks=""; root=""
    case "$rel" in
      ""|infra|infra/terraform) root="infra/terraform" ;;
      infra/terraform/*)
        rest="${rel#infra/terraform/}"; first="${rest%%/*}"; root="$rel"
        [ "$rest" = "$first" ] && stacks="$rel" ;;
      *)
        case "$why" in "a directory named terraform") stacks="$rel"; root="$rel" ;; *)
          block "secret-read" "$tool walks $d ($why), which is refused outright. Command: $CMD" ;; esac ;;
    esac
    if [ "$root" = "infra/terraform" ]; then
      set +f
      for s in "$PROJ"/infra/terraform/*/; do
        [ -d "$s" ] || continue
        s="${s%/}"; s="${s#"$PROJ"/}"
        stacks="$stacks$(printf '%s' "$s" | tr '[:upper:]' '[:lower:]')$NL"
      done
    fi
    while IFS= read -r s; do
      [ -z "$s" ] && continue
      for x in terraform.tfstate.d .terraform env; do
        sc_excluded "$s/$x" d || block "secret-read" "$tool over $d does not exclude $s/$x. Add --skip-dirs $s/$x for trivy, --skip-path $s/$x for checkov, or --exclude-path $s/$x for tfsec (terraform.tfstate.d, .terraform, and env for every stack it reaches). Command: $CMD"
      done
    done <<EOF
$stacks
EOF
    # The listing ends with find's exit status, so a failed or partial listing is a refusal.
    items="$(find "$PROJ/$root" \( -type d \( -iname .terraform -o -iname terraform.tfstate.d -o -iname env \) -prune -exec printf 'd:%s\n' {} \; \) -o \( -type f \( -iname '*.tfstate' -o -iname '*.tfstate.*' -o -iname '*.tfvars' -o -iname '*.tfvars.json' \) -exec printf 'f:%s\n' {} \; \) 2>/dev/null; printf 'rc:%s' "$?")"
    case "$items" in *rc:0) items="${items%rc:0}" ;; *)
      block "secret-read" "$tool over $d: the tree could not be listed completely, so it cannot be checked. Command: $CMD" ;; esac
    while IFS= read -r item; do
      [ -z "$item" ] && continue
      [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The scanner checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
      k="${item%%:*}"; v="${item#*:}"; v="${v#"$PROJ"/}"
      v="$(printf '%s' "$v" | tr '[:upper:]' '[:lower:]')"
      sc_excluded "$v" "$k" || block "secret-read" "$tool over $d would reach $v, which holds or may hold Terraform state or tfvars, and the command does not exclude it. Command: $CMD"
    done <<EOF
$items
EOF
  done <<EOF
$tgts
EOF
  return 0
}

check_recursive_reads() {
  local words seg w cmd0 cmdw base unknown=0 kind recursive explicit npos t tgts d why prev gv
  words="$(qa_words)"
  # The plain reading keeps a newline as a command separator (norm_nl), so a second line is not
  # merged into the first command.
  [ -n "$words" ] || words="$NCMD_NL"
  [ -n "$words" ] || block "unreadable" "The command could not be read, so it is refused rather than passed unchecked."
  while IFS= read -r seg; do
    [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The recursive-read checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
    set -f
    # shellcheck disable=SC2086
    set -- $seg
    set +f
    [ $# -eq 0 ] && continue
    base="$CWD"
    # Globs into the terraform tree, whatever the command.
    for w in "$@"; do
      [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The glob checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
      case "$w" in *[*?[{]*) check_tf_glob "$w" "$base" ;; esac
    done
    # Skip assignments and wrappers to reach the command word, including the arguments some
    # wrappers take (nice -n N, env -u NAME, timeout [options] DURATION, stdbuf -o MODE).
    while [ $# -gt 0 ]; do
      case "$1" in
        *=*) shift ;;
        '{'|'!'|nohup|time|command|builtin|exec|sudo|doas) shift ;;
        nice)
          shift
          case "${1:-}" in -n|--adjustment) if [ $# -ge 2 ]; then shift 2; else shift $#; fi ;; esac ;;
        env)
          shift
          while [ $# -gt 0 ]; do
            case "$1" in
              -C|--chdir) unknown=1; if [ $# -ge 2 ]; then shift 2; else shift $#; fi ;;
              -C*|--chdir=*) unknown=1; shift ;;
              # -u NAME, and BSD -P ALTPATH (the search path for the command), take a value.
              -u|--unset|-P) if [ $# -ge 2 ]; then shift 2; else shift $#; fi ;;
              -S*|--split-string*) block "secret-read" "env -S builds a command this check cannot read. Command: $CMD" ;;
              -*|*=*) shift ;;
              *) break ;;
            esac
          done ;;
        timeout|gtimeout)
          shift
          while [ $# -gt 0 ]; do
            case "$1" in
              -s|-k|--signal|--kill-after) if [ $# -ge 2 ]; then shift 2; else shift $#; fi ;;
              -*) shift ;;
              *) shift; break ;;
            esac
          done ;;
        stdbuf|gstdbuf)
          shift
          while [ $# -gt 0 ]; do
            case "$1" in
              -i|-o|-e) if [ $# -ge 2 ]; then shift 2; else shift $#; fi ;;
              -*) shift ;;
              *) break ;;
            esac
          done ;;
        xargs) break ;;
        bash|sh|zsh|dash|ksh) if [ "${2:-}" = "-c" ]; then shift 2; else break; fi ;;
        -*) shift ;;
        *) break ;;
      esac
    done
    [ $# -eq 0 ] && continue
    cmd0="$1"; cmdw="${1##*/}"; shift
    kind=""; recursive=0; explicit=0
    case "$(printf '%s' "$cmdw" | tr '[:upper:]' '[:lower:]')" in
      cd|pushd|popd|chdir) unknown=1; continue ;;
      xargs)
        # The paths come from standard input, so they cannot be read here.
        for w in "$@"; do
          case "$(printf '%s' "$w" | tr '[:upper:]' '[:lower:]')" in grep|egrep|fgrep|ggrep|rg|ag|ack|ugrep|ug|diff|*/grep|*/rg)
            block "secret-read" "xargs feeding a search tool reads files this check cannot see, which may include Terraform state or secret files. Command: $CMD" ;; esac
        done
        continue ;;
      trivy|checkov|tfsec|tflint|terrascan|kics|semgrep|gitleaks|trufflehog|snyk|grype|syft|osv-scanner)
        check_scanner "$(printf '%s' "$cmdw" | tr '[:upper:]' '[:lower:]')" "$base" "$unknown" "$@"
        continue ;;
      grep|egrep|fgrep|ggrep|zgrep) kind=grep ;;
      ugrep|ug|ack|ag) kind=grep; recursive=1 ;;
      rg) kind=rg; recursive=0 ;;
      diff|colordiff) kind=diff ;;
      cp|gcp) kind=copy ;;
      git)
        while [ $# -gt 0 ]; do
          case "$1" in
            -C) [ $# -ge 2 ] || break; case "$2" in /*) base="$2" ;; *) base="$base/$2" ;; esac; shift 2 ;;
            -c) shift; [ $# -gt 0 ] && shift ;;
            -*) shift ;;
            *) break ;;
          esac
        done
        [ "${1:-}" = "grep" ] || continue
        shift; kind=grep
        # git accepts unambiguous prefixes: --no-inde, --no-exclude.
        for w in "$@"; do case "$w" in --no-in*|--no-ex*) recursive=1 ;; esac; done ;;
      *) case "$cmd0" in /*) [ -d "$cmd0" ] && unknown=1 ;; *) [ -d "$base/$cmd0" ] && unknown=1 ;; esac; continue ;;
    esac
    # Recursion flags and explicit-pattern flags. getopt_long accepts any unambiguous prefix of a
    # long option (--rec, --deref, --dir=rec), and GNU grep accepts a prefix of a --directories
    # value, so prefixes are matched; a value other than read or skip counts as recurse.
    prev=""
    for w in "$@"; do
      case "$kind" in
        grep)
          # The separate value of -d (alone or ending a short cluster) or --directories (any prefix).
          case "$prev" in
            *=*) ;;
            --di|--dir*|-d|-[!-]*d) case "$w" in read|skip) ;; *) recursive=1 ;; esac ;;
          esac
          case "$w" in
            --rec*|--der*) recursive=1 ;;
            --di*=*) case "${w#*=}" in read|skip) ;; *) recursive=1 ;; esac ;;
            --reg*|--fi*) explicit=1 ;;
            --*) ;;
            -d?*) case "${w#-d}" in read|skip) ;; *) recursive=1 ;; esac ;;
            -*[rR]*) recursive=1 ;;
          esac
          case "$w" in --*) ;; -*[ef]*) explicit=1 ;; esac ;;
        rg)
          # A positive -g/--glob/--iglob overrides .gitignore, so it is read like --no-ignore.
          gv=""
          case "$prev" in -g|--glob|--iglob) gv="$w" ;; --*) ;; -*g) gv="$w" ;; esac
          case "$w" in
            --glob=*|--iglob=*) gv="${w#*=}" ;;
            --*) ;;
            -*g?*) gv="${w#*g}" ;;
          esac
          [ -n "$gv" ] && case "$gv" in '!'*) ;; *) recursive=1 ;; esac
          case "$w" in
            --no-ig*|--unr*|-u*) recursive=1 ;;
            --reg*|--fi*) explicit=1 ;;
            --*) ;;
            -*[ef]*) explicit=1 ;;
          esac
          case "$w" in --*) ;; -*u*) recursive=1 ;; esac ;;
        diff)
          # -N/--new-file/--unidirectional-new-file prints whole files that exist in only one
          # directory, even without -r, so it counts as a recursive read here.
          case "$w" in --rec*|--new-f*|--unid*) recursive=1 ;; --*) ;; -*[rN]*) recursive=1 ;; esac
          explicit=1 ;;
        copy)
          # A recursive copy puts state or secret files where the name checks no longer see them.
          case "$w" in --rec*|--ar*) recursive=1 ;; --*) ;; -*[rRa]*) recursive=1 ;; esac
          explicit=1 ;;
      esac
      prev="$w"
    done
    [ "$recursive" -eq 1 ] || continue
    # Targets: every positional word, less the pattern when it is the first positional. For diff,
    # a --from-file=DIR or --to-file=DIR value (any --x=v) is an operand too.
    npos=0; tgts=""; t=0
    for w in "$@"; do
      if [ "$t" -eq 0 ]; then
        case "$kind:$w" in diff:--*=*) tgts="$tgts${w#*=}
" ;; esac
        case "$w" in --) t=1; continue ;; -*) continue ;; esac
      fi
      npos=$((npos+1))
      [ "$explicit" -eq 0 ] && [ "$npos" -eq 1 ] && continue
      tgts="$tgts$w
"
    done
    if [ "$kind" != "copy" ]; then
      # An option value can be taken for the pattern (rg --iglob '*' x), leaving the pattern as the
      # only "target". If no target exists, the search runs in the working directory, so check it.
      gv=0
      while IFS= read -r w; do
        [ -z "$w" ] && continue
        case "$w" in *[*?[{\$~\`]*) gv=1 ;; /*) [ -e "$w" ] && gv=1 ;; *) [ -e "$base/$w" ] && gv=1 ;; esac
      done <<EOF
$tgts
EOF
      [ "$gv" -eq 1 ] || tgts="$tgts.
"
    fi
    if [ "$kind" = "copy" ]; then
      # The last positional is the destination, which the fence checks as a write.
      tgts="$(printf '%s' "$tgts" | sed '$d')"
      [ -n "$tgts" ] || continue
    fi
    [ -n "$tgts" ] || tgts="."
    while IFS= read -r w; do
      [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The recursive-read checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
      [ -z "$w" ] && continue
      case "$w" in *"$(printf '\002')"*) continue ;; esac
      case "$w" in
        *'$'*|'~'*|*'`'*) block "secret-read" "A recursive search over $w cannot be checked, because the shell expands it. It could reach Terraform state or secret files. Command: $CMD" ;;
      esac
      case "/$w/" in */../*) block "secret-read" "A recursive search through '..' ($w) could reach Terraform state or secret files. Name the directory from the repository root. Command: $CMD" ;; esac
      case "$w" in
        *[*?[{]*)
          d="${w%%[*?[{]*}"; case "$d" in */*) d="${d%/*}" ;; *) d="" ;; esac
          case "${w#"$d"}" in */.[*?[]*|.[*?[]*) block "secret-read" "A recursive search over $w could expand to '..'. Command: $CMD" ;; esac ;;
        *) d="$w" ;;
      esac
      case "$d" in /*) ;; *)
        [ "$unknown" -eq 0 ] || block "secret-read" "A recursive search after a change of directory cannot be checked. Run from the repository root. Command: $CMD"
        if [ -z "$d" ]; then d="$base"; else d="$base/$d"; fi ;;
      esac
      [ -d "$d" ] || continue
      why="$(dir_danger "$d")"
      [ "$why" = SAFE ] || block "secret-read" "A recursive search or copy over $w opens every file in ${why:-a directory that could not be checked}, including ignored Terraform state and secret files. Search a narrower directory or name the files. Command: $CMD"
    done <<EOF
$tgts
EOF
  done <<EOF
$(printf '%s' "$words" | tr ';&|()`<>' '\n\n\n\n\n\n\n\n')
EOF
  return 0
}

NCMD="$(norm "$CMD")"
if [ "$TOOL" = "mcp__aws-api__call_aws" ]; then
  # MCP calls are always AWS CLI strings; prefix so the parser sees them.
  case "$NCMD" in aws*) ;; *) NCMD="aws $NCMD" ;; esac
fi
NCMD_NL="$(norm_nl "$CMD")"
case "$NCMD_NL" in
  *__norm_nl_end__) NCMD_NL="${NCMD_NL%__norm_nl_end__}" ;;
  *) block "unreadable" "The command could not be read line by line (the reading stopped early), so it is refused rather than passed unchecked." ;;
esac
[ -n "$NCMD_NL" ] || block "unreadable" "The command could not be read line by line, so it is refused rather than passed unchecked."
run_checks "$NCMD" direct "$NCMD_NL"

[ "$TOOL" = "Bash" ] && check_recursive_reads

# Wrapper coverage: scan scripts that the command executes (one level deep).
if [ "$TOOL" = "Bash" ]; then
  # Names of the human-only-mode scripts, from the mode_gated_scripts keys, plus the two known
  # today in case the policy cannot be read. A wrapper that names one is refused below.
  GATED_NAMES="$( { jq -r '.mode_gated_scripts // {} | keys[] | split("/") | last | sub("\\.(sh|bash|zsh)$"; "") | ascii_downcase' "$PROJ/.claude/hooks/agent-policy.json" 2>/dev/null; printf 'emr-hadoop-smoke\nrun-bounded-pipeline\n'; } | grep -E '^[a-z0-9_.+-]+$' | sed 's/[.+]/\\&/g' | sort -u | tr '\n' '|')"
  GATED_NAMES="${GATED_NAMES%|}"
  set -f
  # shellcheck disable=SC2086
  set -- $(printf '%s' "$CMD" | tr -d "\"'" | tr ';&|()`<>' '        ')
  set +f
  for tok in "$@"; do
    case "$tok" in -*|*=*) continue ;; esac
    f="$tok"
    case "$f" in /*) ;; ~/*) f="$HOME/${f#~/}" ;; *) f="$CWD/$f" ;; esac
    [ -f "$f" ] || continue
    # Constitutional hook scripts (single writer: factory-engineer, human-ratified)
    # contain the guard's own patterns as text; they are not scanned.
    case "$f" in "$PROJ"/.claude/hooks/*) continue ;; esac
    case "$f" in *.sh|*.bash|*.zsh|*/Makefile|*/makefile|*.mk|*.just|*/justfile|*/Justfile) ;; *)
      head -c 64 "$f" 2>/dev/null | head -1 | grep -Eq '^#!.*(ba|z|da|k)?sh' || continue ;;
    esac
    size="$(wc -c <"$f" 2>/dev/null | tr -d ' ')"
    [ "${size:-0}" -gt 524288 ] && continue
    # Comment lines are stripped so documentation inside scripts does not trip the guard.
    content="$(grep -v '^[[:space:]]*#' "$f" 2>/dev/null)"
    [ -z "$content" ] && continue
    [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The script scans did not finish before the hook deadline, so the command is refused rather than passed unchecked."
    # A copy or wrapper of a human-only EMR path, one level deep. Listed scripts and the
    # fence-gated directory are exempt: the fence decides those, and infra-engineer must still
    # be able to syntax-check a new script there.
    rel="${f#"$PROJ"/}"
    case "$rel" in infra/scripts/pipeline/*) ;; *)
      if ! jq -e --arg f "$rel" '.mode_gated_scripts // {} | has($f)' "$PROJ/.claude/hooks/agent-policy.json" >/dev/null 2>&1; then
        if printf '%s' "$(norm "$content")" | grep -Eq "(^|[^a-z0-9_-])(add-steps|run-job-flow|start-execution|start-sync-execution|redrive-execution)( |\$)|emr( [^ ]+)* create-cluster( |\$)|($GATED_NAMES)"; then
          block "emr-human-only" "$rel is not a listed script but can submit to EMR or calls one that can."
        fi
      fi ;;
    esac
    # Script content keeps the folded reading only: a per-line pass over a long script outlasts the
    # hook deadline (KNOWN OPEN: a destructive command on its own line of a script is not split out).
    run_checks "$(norm "$content")" script
  done
fi

exit 0
