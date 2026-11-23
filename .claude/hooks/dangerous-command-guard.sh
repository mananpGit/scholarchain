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
#   - secret reads through the shell (.env*, credentials, keys, tfstate,
#     Secrets Manager / SSM / KMS decrypt, credential helpers)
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
  local s="$1" tok base sample words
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
  for tok in "$@"; do
    [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The secret-name checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
    case "$tok" in *'*'*|*'?'*|*'['*|*'{'*) ;; *) continue ;; esac
    tok="${tok##*=}"; tok="${tok#@}"
    # A brace group could produce anything, so it counts as a glob here: .en{v,} reads as .en*.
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
      '*'|'*.*'|'?*'|'**') continue ;;
      .*) set -- .env .envrc .env.local .env.production .netrc .pgpass .git-credentials .ssh .aws .gnupg .kube .docker .secrets ;;
      *) set -- credentials credentials.json id_rsa id_dsa id_ecdsa id_ed25519 server.pem server.key server.p12 server.pfx server.jks server.keystore terraform.tfstate terraform.tfstate.backup ;;
    esac
    for sample in "$@"; do
      # shellcheck disable=SC2254
      case "$sample" in $base) block "secret-read" "The pattern $tok would match a secret file name. Command: $s" ;; esac
    done
  done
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
  if printf '%s' "$s" | grep -Eq '(^|[ /=:<@])\.env(rc)?([.][a-z0-9_.-]*)?( |$|[;&|)>])'; then
    block "secret-read" ".env* files are never read or written by agents. Use AWS Secrets Manager at runtime or approved placeholders. Command: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(\.aws/(credentials|config|sso/cache|cli/cache)|\.ssh/|(^|[ /=:<@])id_(rsa|dsa|ecdsa|ed25519)|[a-z0-9_-]\.(pem|p12|pfx|jks|keystore|key|tfstate|tfstate\.backup)( |$|[;&|)>])|\.netrc|\.pgpass|\.git-credentials|\.docker/config\.json|\.gnupg/|\.kube/config|(^|[ =:<])(\./)?\.?secrets/)'; then
    block "secret-read" "Credential, key, state, or secret-store path referenced. Command: $s"
  fi
  if printf '%s' "$s" | grep -Eq '(^|[;&| ])(printenv|export -p|declare -x)( |$)|(^|[;&|] ?)env( *$| *[;&|])|security (find|dump)-(generic|internet)-password|security dump-keychain|gh auth token|git credential (fill|get)|(^|[;&| ])op (read|item get)|(^|[;&| ])vault (read|kv get)'; then
    block "secret-read" "Environment dump or credential-helper read. Command: $s"
  fi
}

run_checks() {
  # $1 = normalised text, $2 = direct|script
  local text="$1" mode="$2" seg out kind
  while IFS= read -r seg; do
    [ -z "$seg" ] && continue
    [ "$SECONDS" -lt "$HOOK_DEADLINE" ] || block "too-slow-to-check" "The checks did not finish before the hook deadline, so the command is refused rather than passed unchecked."
    check_rm_find_chmod "$seg"
    check_git "$seg"
    check_terraform "$seg"
    check_hadoop_destructive "$seg"
  done <<EOF
$(segments "$text")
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

NCMD="$(norm "$CMD")"
if [ "$TOOL" = "mcp__aws-api__call_aws" ]; then
  # MCP calls are always AWS CLI strings; prefix so the parser sees them.
  case "$NCMD" in aws*) ;; *) NCMD="aws $NCMD" ;; esac
fi
run_checks "$NCMD" direct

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
    run_checks "$(norm "$content")" script
  done
fi

exit 0
