STATUS: COMPLETE
  OWNER: code-reviewer
  WORK ORDER: Phase 12 read-only reviews, eight in total:
    - Review 1: IAM least privilege and network and data exposure of infra/terraform/runtime/** and infra/terraform/storage/iam.tf.
    - Review 2: second IAM and exposure pass after repair cycle 1.
    - Review 3: final confirmation review over all of Phase 12: Terraform, scripts, the fence and constitution changes, and the build and packaging changes.
    - Review 4: reread of the final repair cycle only, infra-engineer and factory-engineer items, plus the F1 check. This closed the main infrastructure review.
    - Reviews 5 to 8: rereads of each later factory-engineer fence round only.
  FILES CREATED: none
  FILES MODIFIED: none
  COMMANDS RUN: none. code-reviewer has no shell; every review used Read, Grep and Glob only. The github MCP server failed to connect in reviews 1, 2, 3 and 5; the terraform MCP failed in review 3; aws-docs was not in the grant.
  TEST RESULTS: tests not verified by reviewer, in every review. Reviews 7 and 8 read validator output files produced by factory-engineer: va-r6.txt, "RESULT: PASS (32 warnings)", and va-r7.txt, "RESULT: PASS (31 warnings)" with 1056 fence probes, 152 guard probes and no errors. The reviewer did not produce those files.
  VALIDATION RESULTS: Verdicts in order:
    | # | Scope | Verdict |
    | --- | --- | --- |
    | 1 | Terraform IAM and exposure | REQUEST CHANGES, no blockers: S1 to S4 should-fix, N1 to N9, unverified risks (a) to (e) |
    | 2 | Terraform second pass | REQUEST_CHANGES, no blockers: F1 should-fix, F3a should-fix, F2 should-fix if confirmed, nits and risks |
    | 3 | Final confirmation, all of Phase 12 | REQUEST_CHANGES, no blockers: F1 to F4 should-fix, F5 should-fix, F6 to F10 nits, U1 to U5 |
    | 4 | Final repair cycle, infra and fence | APPROVE: S1 to S3 should-fix and N1 to N6 nits as open items. Main infrastructure review closed at APPROVE. |
    | 5 | Fence round: TF_*, terraform screen, effect wording, terraform version | REQUEST_CHANGES: F1, `cd` with `..` runs terraform outside infra/terraform |
    | 6 | Fence round: `..`, TERRAFORM_CONFIG, plugin-dir docs, am-4 | APPROVE: S1, `cd` option words, to be recorded as an open limit |
    | 7 | Fence round: `cd` argument rules | REQUEST_CHANGES: F1 brace and backslash `cd`, F2 pipeline, background and failed `cd` |
    | 8 | Fence round: total `cd` ban | APPROVE: F1, F2 should-fix and F3 to F7 nits, all recorded as documented limits |
  ASSUMPTIONS:
    - The on-disk files were the tree under review. No `git diff` against HEAD could be run, so every "unchanged against HEAD" claim in reviews 1 to 4 is UNVERIFIED.
    - Reviews 5 to 8 isolated each round by comparing blob hashes in the cumulative constitutional diffs r4, r5, r6 and r7 saved in the session scratchpad.
    - The Bash tool runs zsh; shell-behaviour claims come from documented zsh and POSIX behaviour, not from execution.
    - The Checkov counts in the README come from the human's run. The reviewer did not see that run.
    - Human confirmations relayed by the orchestrator are UNVERIFIED by the reviewer, who has no access to that conversation.
  RISKS:
    - Edge auth for a public LLM-spending endpoint is one shared X-API-Key plus throttling, accepted by the human as a recorded risk.
    - The fence is a text scanner, not a sandbox. The no-`cd` ban relies on the scan's segment split and on allowlist refusal for wrappers.
    - Hook and policy edits were live before ratification. A session started with 30 s hook timeouts against the 60 s on-disk deadlines leaves a fail-open window until a restart.
    - Several AWS behaviours remain UNVERIFIED and are carried to the first live use: ECS UpdateService condition keys, the Spot and Fleet service-linked roles for EBS encryption, EMR-managed security-group rules, EMR committer deletes, and `aws stepfunctions test-state`.
  MANUAL ACTION REQUIRED:
    - Human approval before any apply of every IAM, KMS, bucket-policy, security-group, endpoint and ingress statement, and of the unencrypted alarm SNS topic.
    - Human ratification of the constitutional diff, then a session restart.
    - Human runs of `sbt check`, `.claude/hooks/validate-agents.sh --all` and `terraform validate` on the final tree, with output captured.
    - Human confirmation that applying the `cd` ban to the orchestrator matches the ruling (review 8 F7).
  BLOCKED-ON OWNER: N/A
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: Human ratification and restart, then the human-run checks and plans.

## Review 1: Terraform IAM and exposure

Verdict: REQUEST CHANGES. No blockers; every work-order requirement was met in the code as read.

Should-fix:
- S1. ingress.tf and variables.tf: the public API is protected only by the service's X-API-Key with stage-wide throttling. Unauthenticated 401-bound traffic can use up the stage throttle, and a leaked key allows continuous LLM spend bounded only by `jobs.max-concurrent = 4` and 5 rps. Fix: route-level throttling, an edge authorizer, validation bounds, a Count alarm, provider spend caps.
- S2. iam.tf: the deploy role's `ecs:UpdateService` has no condition, so it can roll to any ACTIVE task definition and change desiredCount, networking and Exec. Fix: ArnLike `ecs:task-definition` on the family and Bool `ecs:enable-execute-command = false`. Whether ECS checks PassRole on UpdateService is UNVERIFIED.
- S3. iam.tf: the EMR instance role has PutObject on the whole EMR bucket, including the bootstrap script that runs as root on every later cluster.
- S4. iam.tf: the EMR node role gets GenerateDataKey and Decrypt on the shared storage CMK with no kms:ViaService.

Nits: N1 Neptune bulk-load trust lacks SourceAccount and SourceArn (support UNVERIFIED); N2 states and EMR trusts lack SourceArn; N3 the S3 endpoint own-account statement lacks `aws:ResourceAccount`; N4 the principal-ARN regex accepts any account; N5 DescribeOwnCluster lacks the Project tag; N6 the access log lacks sourceIp; N7 EMR in-transit encryption off, to be recorded; N8 fixed Neptune final snapshot identifier; N9 /readyz is public through `$default`.

Unverified functional risks: (a) EMR SGs have no egress once the provider strips the default; (b) EBS encryption may need KMS on the EMR service role; (c) aws:ResourceTag support on AddJobFlowSteps; (d) the casing of `neptune-db:QueryLanguage`; (e) EMR nodes cannot reach the interface endpoints.

Verified: R1 to R10 of the work order: separate deploy role with no IAM or PassRole; task role scope, with QueryAudit PutItem and GetItem only; loader gains ListVectors; read-only live-test role; empty A5 test index; no secret versions; no 0.0.0.0/0 ingress and chained SGs; cost gates default off and no OpenSearch; storage resources referenced, not managed; encryption, public-access block and protection. Ownership audit: PASS.

## Review 2: Terraform second pass

Verdict: REQUEST_CHANGES. No blockers.

- F1 should-fix: the S3 fix does not cover the smoke step jar. emr-hadoop-smoke.sh uploads the jar and manifest under `smoke/<env>/`, which the node role can write and delete, and the script compared only user metadata. Fix option (b): Deny on smoke artifacts and manifests and an S3 checksum.
- F3a should-fix: `aws_emr_cluster` has no depends_on on its egress rules.
- F4 nit: the deploy role can still set desiredCount, maximumPercent and networkConfiguration; document as an accepted residual or assert in verify.
- F6 nit: the dev example leaves `create_emr_bucket` implicit, which caused the count gap.
- F7 nit: the Neptune bulk-load trust has no confused-deputy conditions.
- F8 nit: ecs_memory has no ok_actions; the API alarm thresholds have no validation.
- F2 UNVERIFIED, should-fix if confirmed: the node role may lack deletes that the Hadoop committer needs on `pipeline/<env>/*`.
- F3b UNVERIFIED: missing 9443 egress from primary to service-access, and possible duplicate 8443 rules.
- F5 UNVERIFIED nit: the query-route throttle may be bypassed by route-key variants that fall to `$default`, which still has the stage limits.
- F9 risk: the Spot service-linked role and signed reads of AWS-owned buckets could not be confirmed.

Verified: the KMS key policy, the EMR bucket Deny for bootstrap/ and jars/, S1, S2 in source, S4, trust policies, principal regexes, the S3 endpoint policy, the inline policies on storage-owned roles, and the storage loader change. The reviewer's own count matched infra-engineer's +83 and explained the -74 versus -83 gap by `create_emr_bucket` (8 addresses) and `image_tag` (1).

## Review 3: final confirmation, all of Phase 12

Verdict: REQUEST_CHANGES. No blockers; four should-fix defects.

- F1 should-fix: factory-engineer's claim "the previous configuration is in force" is wrong. Hook scripts and agent-policy.json act as soon as written; only settings.json and similar need a restart. A session started with shorter hook timeouts can fail open.
- F2 should-fix: monitoring.tf encrypts the alarm topic with `alias/aws/sns`, which CloudWatch alarms cannot publish to, so alarm e-mails would never arrive. Stated from the reviewer's knowledge of the SNS docs, UNVERIFIED in that review.
- F3 should-fix: the evidence-directory rule can be bypassed with a backslash-newline line continuation.
- F4 should-fix: deploy.sh pushes a mutable or arbitrary local image under HEAD's SHA without checking the OCI revision label.
- F5 should-fix: agents can still smoke-test `course` through `--base-url`.
- F6 nit: README change counts for D, E and F should be 2.
- F7 nit: stale "pending, BLOCKED-ON factory-engineer" comments in pipeline.tf and run-bounded-pipeline.sh.
- F8 nit: no settings.json deny rules for `aws stepfunctions start-execution`, `start-sync-execution`, `redrive-execution`.
- F9 nit: rollback.sh gives an opaque jq error when there is no PRIMARY deployment.
- F10 nit: the ecs.tf precondition message is never shown, because the index fails first.
- U1 should-fix: deploy-engineer had `terraform show` and `output`; infra-engineer had a raw `terraform -chdir=` prefix allowing `state pull` and `refresh`; the guard lacked `refresh`.
- U2 nit: `aws stepfunctions test-state` is not blocked.
- U3 nit: Neptune bulk-load trust conditions.
- U4 nit: flow-logs policy may need DescribeLogGroups.
- U5 nit: ECS may now offer subnet and SG condition keys for UpdateService.

Verified: Phase 7/8 resources referenced, not managed; no stateful replacement from source; all cost gates off; no OpenSearch; one task with desired 1, min 0, max 100 and Exec off; no secret versions; placeholder-only examples; no 0.0.0.0/0 ingress; IAM scopes; 19 Checkov skips as then present; recorded human decisions; script requirements (strict mode, no prompts, step markers, full plan output, dirty-tree refusal, no apply, human-only cleanup listing first); the fence decisions; build dockerPlan by reading.

## Review 4: final repair cycle reread

Verdict: APPROVE, with open items. The main infrastructure review closed here.

- S1 should-fix: the fence's assignment-word denylist has no `TF_*`, so an agent can set `TF_CLI_ARGS_output`, `TF_DATA_DIR` or `TF_CLI_CONFIG_FILE` for terraform calls inside approved scripts.
- S2 should-fix: the U1 terraform screen accepts any absolute `-chdir`, does not require `fmt -check`, and accepts `init -from-module`, so terraform can write outside infra-engineer's territory.
- S3 should-fix: docs/agents.md:3 and factory-engineer.md:137 still say every constitutional change takes effect only after ratification and restart.
- N1: a repeated `-chdir` is accepted.
- N2: `terraform version` is over-refused.
- N3: the ecs.tf image_tag precondition can no longer fail, because the variable validation catches the case first.
- N4: deploy.sh skips the provenance check when the SHA tag already exists in ECR.
- N5: rollback.sh wait and verify jq use `.deployments[]` without `?`; fails closed.
- N6: the smoke `*base*|*url*` match would over-refuse future arguments.

Verified: F2 SNS fix; F4 provenance check against Packaging.scala labels; rollback.sh; ecs.tf and variables.tf; stale comments; README rows and the 338 / 0 / 20 MEASURED row; F3 backslash-newline refusal for every caller; F5 `--base-url` refusal; U1 for state reads; settings.json Step Functions deny rules; Q5 env gate; diagnose/ env gate; docs and role text; floor invariants preserved or narrowed; F1 understood and documented.

## Review 5: fence round, TF_*, terraform screen, effect wording, terraform version

Verdict: REQUEST_CHANGES.

- F1 should-fix, the reason for the verdict: `cd infra/terraform/../../..; terraform init -backend=false` passes, because `abs_path` does not collapse `..` and `tf_under` is a text prefix match. Terraform then runs in the repository's parent directory.
- F2 should-fix, UNVERIFIED: the legacy `TERRAFORM_CONFIG` variable may bring back the CLI-config route.
- F3 should-fix or open item: `init -plugin-dir` and planted provider binaries in `terraform.d/plugins` or `.terraform/providers`.
- F4 nit: symlinks are not resolved.
- F5 nit, zsh only: `$[TF_X=1]` arithmetic assignment.
- F6 nit: `T\F_X=1 cmd` is misread as an assignment.
- F7 nit: missing S1 and S2 probes.
- F8 nit: factory-engineer.md:31 "approved, merged, or effective".

Verified: S1 except F2 and F5; S2 except F1, F3 and F4; S3; `terraform version` narrower than HEAD; settings.json `terraform fmt -check` allow rule; floor invariants.

## Review 6: fence round, `..`, TERRAFORM_CONFIG, plugin-dir docs, am-4

Verdict: APPROVE.

- S1 should-fix, to be recorded as an open limit: a `cd` option word (`-P`, `-L`, `--`) is read as the target directory, so `cd infra/terraform; cd -P ../../..; terraform init -backend=false` runs terraform outside the repository, and `cd modules/hadoop; cd -P ../../.claude/hooks; tee agent-fence.sh` writes outside the territory. `cd ~user` and `cd ~+` are also unprobed.
- N1: `TERRAFORM_CONFIG+=x` missed in the export branch; not reachable today.
- N2: TERRAFORM_CONFIG and TF_* probes lack `local`, `integer`, `float`.
- N3: the docs fence row and infra-engineer.md do not mention TERRAFORM_CONFIG or the `..` refusal.
- N4: `-plugin-dir` described as the agent's own write area; it accepts any directory.
- N5: the smoke_check comment sits above tf_under.
- N6: the symlink KNOWN OPEN has no open_probe.

Verified: F1 for the forms it names, apart from S1; F2 for every form TF_* covers; F3 documentation; factory-engineer.md:31; am-4 consistent everywhere checked; KNOWN OPEN entries present; floor invariants unchanged.

## Review 7: fence round, `cd` argument rules

Verdict: REQUEST_CHANGES.

- F1, blocker by impact: brace and backslash spellings turn one accepted word into an option, another path or several arguments, for example `cd {<PROJ>/.claude/hooks,}` or `cd \-`.
- F2, blocker by impact, present before the round: `cd` in a pipeline, in the background, or one that fails leaves the fence modelling the wrong directory.
- F3 should-fix: docs/agents.md:110, 127 and 147 claim these forms are refused.
- F4 nit: `cd "-P" modules` is refused for two arguments, so it does not test quote handling.
- F5 nit: `cd ../../../../tmp/e; git status` KNOWN OPEN appears only in the validator.
- F6 nit, UNVERIFIED: inherited CDPATH, zsh AUTO_CD, `cd ""`.

## Review 8: fence round, total `cd` ban

Verdict: APPROVE. Owner for all findings: factory-engineer.

- F1 should-fix: infra-engineer.md:20 still says "or run from inside `infra/terraform/`", contradicting "Do not change directory". Fails closed.
- F2 should-fix: probes at validate-agents.sh 713, 715 and 849 are now stopped by the `cd` ban before reaching the git-inside-repo and command-word-from-root rules; those rules have no direct probes.
- F3 nit: the AUTO_CD `-d` test can be dodged by a directory created earlier in the same command. Whether AUTO_CD fires under `zsh -c` is UNVERIFIED.
- F4 nit: three stale `cd` comments.
- F5 nit: docs/agents.md:147 should say "in every segment and spelling the fence models".
- F6 nit: no deny probes for wrappers such as `time cd` or `noglob cd`; they are refused today only because no allowlist includes them.
- F7 nit: the ban also covers the orchestrator; if its cwd ends up outside the repo, recovery is a session restart. Confirm this matches the ruling.

Verified: bare, quoted, escaped and brace spellings of `cd`, `pushd`, `popd`, `chdir`, `builtin` and `command` other than `-v`/`-V` are refused; every separator, `( )`, `{ }` and assignment prefixes; SEG_CWD assigned once and never updated; a cwd outside the repo fails closed; no over-refusal of the normal workflows; `"cd"` removed from common_bash; no other agent or command file tells an agent to `cd`; guard, settings, test-stop, formatter and secret-guard unchanged between r6 and r7 by blob hash.

## Ownership and boundary audit

Every review reported PASS: infra/** belongs to infra-engineer; .claude/**, docs/agents.md and CLAUDE.md belong to factory-engineer; build.sbt, project/Packaging.scala and packaging/** belong to build-engineer. No overlap and no module dependency edge touched. No tfstate, secret tfvars or .env file was opened.
