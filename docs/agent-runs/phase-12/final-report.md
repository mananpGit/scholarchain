STATUS: COMPLETE, final code-reviewer verdict APPROVE; constitutional diff PENDING HUMAN RATIFICATION; no live AWS evidence
  OWNER: orchestrator (main session)
  WORK ORDER: Phase 12, the ScholarChain AWS infrastructure under infra/terraform and the operational scripts plan.sh, deploy.sh, smoke-test.sh, rollback.sh, run-bounded-pipeline.sh and cleanup.sh, routed to infra-engineer, with follow-ups routed to factory-engineer and build-engineer and read-only reviews by code-reviewer.
    - Overrides held: no `terraform plan` and no AWS call by any agent; Phase 7/8 resources referenced and never replaced, destroyed, renamed or state-touched; every costly resource gated off by default with $/hr and $/day; no OpenSearch; EMR defined but off; one Fargate service, desired count 1; empty secrets only; `*.tfvars.example` committed and `.gitignore` not edited; Phases 9 to 11 additions included.
    - The orchestrator routed work and authored no artifact. These reports were drafted in the session scratchpad at the human's request.
  FILES CREATED: see section 4, Files changed.
  FILES MODIFIED: see section 4, Files changed.
  COMMANDS RUN:
    - Agents: see the per-agent reports. No agent ran `terraform plan`, apply, destroy, a state read, or any AWS call.
    - Orchestrator, for this report set: read-only `jq` over the session transcript to extract the agent reports; `git status --porcelain --untracked-files=all`, rc 0, empty; `git log --oneline -3`; `git show --stat HEAD`; `git diff b6f35ce 8bf397d -- .claude docs/agents.md | grep` for blob hashes; `grep` over constitutional-cumulative-r7.diff for blob hashes; `find ... -newer` against the final evidence files.
    - Human, outside Claude Code: Checkov, three runs.
  TEST RESULTS:
    - `sbt check`: exit 0 in 801 s, run by build-engineer during its task, log check2.log in the scratchpad. No Scala, build or packaging file changed after it, as reported. No final-tree `sbt check` is recorded in this session.
    - `validate-agents.sh --all`, final run by factory-engineer: rc 0, "RESULT: PASS (31 warnings)", 1056 fence probes, 152 guard probes, 15 write, 13 secret, 0 errors. Output va-r7.txt in the scratchpad.
    - No application tests apply to the infrastructure or constitutional changes.
  VALIDATION RESULTS:
    - Terraform, final as reported by infra-engineer: `terraform fmt -check -recursive infra/terraform` exit 0; runtime and storage validate exit 0.
    - Scripts: `bash -n` exit 0 and `shellcheck -x` exit 0 on all 8 shell scripts.
    - Checkov, measured by the human: 325 passed / 15 failed / 0 skipped before; 339 / 1 / 18 after the Checkov follow-up; final 338 passed / 0 failed / 20 skipped, total 358.
    - Plan counts: expected, derived from source, not measured by any agent. Storage 0 / 1 / 0; dev runtime 52 / 0 / 0; defaults 48 / 0 / 0; every gate on 141; dev to every gate on 89 add / 2 change; live window +34 / 1 / 0; stateful replacements 0.
    - code-reviewer final verdicts: main infrastructure review APPROVE (review 4); last fence round APPROVE (review 8).
  ASSUMPTIONS:
    - The agent reports quoted here are the agents' own statements. The orchestrator did not re-run their commands.
    - Human decisions and confirmations are taken from the human's session prompts.
  RISKS:
    - Hook and policy edits were live before ratification, and this session ran with 30 s hook timeouts against 60 s on-disk deadlines, a fail-open window until a restart.
    - Edge auth is an API key plus throttling, an accepted risk.
    - The alarm SNS topic is unencrypted at rest, pending human security approval.
    - Many AWS behaviours are UNVERIFIED until the first live use; see section 2.
  MANUAL ACTION REQUIRED: see section 5.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: Human ratification and restart, human-run checks, human security approval, human-run plans compared with the expected counts, then human applies.

## Agent reports in this set

- infra-engineer-report.md: seven passes, from the initial build to the final Checkov record.
- code-reviewer-report.md: eight reviews in order.
- factory-engineer-report.md: rounds 0 to 6, with probe counts.
- build-engineer-report.md: Git-SHA image tagging.

## 1. Finding evidence index

Review numbers refer to code-reviewer-report.md. Pass numbers refer to infra-engineer-report.md, and round numbers to factory-engineer-report.md.

### Review 1, Terraform IAM and exposure: REQUEST CHANGES

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| S1 | should-fix | Public API protected only by a shared X-API-Key and stage throttle | Route throttling (query 1 rps, burst 3), bounds, Count and 4xx alarms, sourceIp logging in pass 2. No edge authorizer: human accepted API key plus throttling as a recorded risk. | Pass 2, pass 3; review 2 verified |
| S2 | should-fix | Deploy role UpdateService unconditioned | Fixed in pass 2: family ArnLike and Bool enable-execute-command=false; scripts pass `--disable-execute-command`. Condition-key evaluation UNVERIFIED live. | Review 2 and review 3 verified in source |
| S3 | should-fix | EMR node can overwrite bootstrap script | Fixed in pass 2, extended in pass 3 | Review 2 verified; gap became review 2 F1 |
| S4 | should-fix | EMR node uses storage CMK without ViaService | Fixed in pass 2: dedicated EMR CMK, kms.tf | Review 2 verified |
| N1 | nit | Neptune bulk-load trust lacks conditions | Skipped: AWS docs show none. README open item. | Pass 2, pass 6 |
| N2 | nit | States and EMR trusts lack SourceArn | Fixed | Review 2 verified |
| N3 | nit | S3 endpoint lacks aws:ResourceAccount | Fixed, AWS-owned EMR buckets added read-only | Review 2 verified |
| N4 | nit | Principal regex accepts any account | Fixed | Review 2 verified |
| N5 | nit | DescribeOwnCluster lacks Project tag | Fixed | Pass 2 |
| N6 | nit | Access log lacks sourceIp | Fixed | Review 2 verified |
| N7 | nit | EMR in-transit encryption off | README accepted risk | Pass 2 |
| N8 | nit | Fixed Neptune final snapshot id | Fixed with plantimestamp | Pass 2 |
| N9 | nit | /readyz public | Skipped, Phase 10 decision, README | Pass 2 |
| (a) | unverified | EMR SGs have no egress | Fixed: gated egress rules | Review 2 verified as written |
| (b) | unverified | EBS encryption KMS for EMR service role | Fixed through EMR CMK key policy | Review 2 verified |
| (c) | unverified | aws:ResourceTag on AddJobFlowSteps | Not in the repair scope; remains UNVERIFIED, fails closed | Review 1 |
| (d) | unverified | Casing of neptune-db:QueryLanguage | Not in the repair scope; remains UNVERIFIED | Review 1 |
| (e) | unverified | Endpoints SG blocks EMR | Fixed: gated ingress rules | Review 2 verified |

### Review 2, Terraform second pass: REQUEST_CHANGES

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| F1 | should-fix | Smoke jar and manifest overwritable by nodes; metadata-only check | Fixed in pass 3: bucket Deny, narrowed node writes, S3 SHA-256 checksum | Review 3 verified the checksum logic |
| F2 | should-fix if confirmed | Node role may need DeleteObject on pipeline/ for the committer | Deferred to Phase 15 by human decision; README open item | Pass 3 |
| F3a | should-fix | Cluster does not wait for egress rules | Fixed: depends_on | Pass 3 |
| F3b | unverified | 9443 rule missing; duplicate 8443 race | 9443 rules added; race listed for the first EMR run | Pass 3 |
| F4 | nit | Deploy role residual on desiredCount and networking | README accepted residual; verify and rollback assert desired, maximumPercent, running | Pass 3; review 3 verified |
| F5 | nit | Query-route throttle bypass via route-key variants | Not addressed in any infra-engineer report; open | Review 2 |
| F6 | nit | Dev example leaves create_emr_bucket implicit | Fixed in all three examples | Pass 3 |
| F7 | nit | Neptune trust conditions | Skipped, same as N1 | Pass 3 |
| F8 | nit | Alarm gaps | Fixed | Pass 3 |
| F9 | risk | Spot SLR and AWS-owned bucket reads | Signed reads fixed; Spot and Fleet SLRs listed; first-EMR-run check | Pass 3; review 3 verified key policy, SLR choice UNVERIFIED |
| counts | n/a | +83 vs -74 gap | Explained by create_emr_bucket (8) and image_tag (1) | Review 2, pass 3 |

### Review 3, final confirmation: REQUEST_CHANGES

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| F1 | should-fix | "Previous configuration is in force" is wrong; hooks are live | Docs corrected in round 2; remaining stale lines fixed in round 3 (review 4 S3) | Review 4 verified |
| F2 | should-fix | Alarm topic on aws/sns cannot receive CloudWatch alarms | Fixed in pass 6: topic unencrypted, CKV_AWS_26 skip; human Checkov confirmed the ID | Review 4 verified; awaits security approval |
| F3 | should-fix | Backslash-newline bypass of the evidence-directory rule | Fixed in round 2: refused for every caller | Review 4 verified |
| F4 | should-fix | deploy.sh SHA traceability | Fixed in pass 6: provenance-check, SHA default, retag by image ID | Review 4 verified |
| F5 | should-fix | Agents can smoke `course` via --base-url | Fixed in round 2 in the fence; script-side check not added, open | Review 4 verified |
| F6 | nit | README D/E/F change count | Fixed in pass 6 | Review 4 verified |
| F7 | nit | Stale "pending" fence comments | Fixed in pass 6 | Review 4 verified; comment-only UNVERIFIED |
| F8 | nit | No Step Functions deny rules in settings | Fixed in round 2 | Review 4 verified |
| F9 | nit | rollback.sh opaque jq error | Fixed in pass 6 | Review 4 verified |
| F10 | nit | Precondition message unreachable | Fixed in pass 6 | Review 4 verified; see review 4 N3 |
| U1 | should-fix | Agents could read Terraform state | Fixed in round 2: terraform screen, guard refresh; later narrowed in rounds 3 and 4 | Review 4 verified; bypasses became review 4 S1, S2 |
| U2 | nit | stepfunctions test-state not blocked | Open, documented in docs/agents.md section 6, UNVERIFIED | Rounds 2 to 6 |
| U3 | nit | Neptune bulk-load trust conditions | README open item | Pass 6 |
| U4 | nit | Flow-logs DescribeLogGroups | README open item | Pass 6 |
| U5 | nit | ECS subnet and SG condition keys | README open item | Pass 6 |

### Review 4, final repair cycle: APPROVE

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| S1 | should-fix | No TF_* in the fence denylist | Fixed in round 3 | Review 5 verified, except TERRAFORM_CONFIG and $[ ] |
| S2 | should-fix | Terraform screen allowed absolute -chdir, write-mode fmt, -from-module | Fixed in round 3 | Review 5 verified, except the cd `..` bypass |
| S3 | should-fix | Stale "effective only after ratification" text | Fixed in round 3; human confirmed the factory-engineer.md edit | Review 5 verified |
| N1 | nit | Repeated -chdir accepted | Fixed in round 3 | Review 5 verified |
| N2 | nit | terraform version over-refused | Fixed in round 3, bare or -json only | Review 5 verified |
| N3 | nit | ecs.tf precondition can no longer fail | Open, not addressed | Review 4 |
| N4 | nit | Provenance check skipped when the ECR tag already exists | Open, not addressed | Review 4 |
| N5 | nit | rollback.sh `.deployments[]` without `?` | Open, not addressed; fails closed | Review 4 |
| N6 | nit | Smoke `*base*|*url*` could over-refuse future args | Open, not addressed | Review 4 |

### Review 5, fence round 3: REQUEST_CHANGES

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| F1 | should-fix | `cd infra/terraform/../../..` runs terraform outside | Fixed in round 4: `..` refused in tf_under; superseded by the round 6 cd ban | Review 6 verified |
| F2 | should-fix, UNVERIFIED | TERRAFORM_CONFIG | Fixed in round 4 | Review 6 verified |
| F3 | should-fix or open | init -plugin-dir, planted providers | Documented as KNOWN OPEN; terraform named an allowed interpreter | Review 6 verified |
| F4 | nit | Symlinks | KNOWN OPEN | Round 4 |
| F5 | nit | $[TF_X=1] | KNOWN OPEN with probe | Round 4 |
| F6 | nit | T\F_X= misparse | KNOWN OPEN with probe | Round 4 |
| F7 | nit | Missing probes | Recorded generically only | Round 4 |
| F8 | nit | factory-engineer.md:31 wording | Fixed in round 4 | Review 6 verified |

### Review 6, fence round 4: APPROVE

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| S1 | should-fix | cd option words escape the cwd model and write fence | Fixed in round 5, bypassed again (review 7), closed by the round 6 cd ban | Review 8 verified |
| N1 | nit | TERRAFORM_CONFIG+= missed in export branch | Open, unreachable today | Review 6 |
| N2 | nit | Probes lack local, integer, float | Open | Review 6 |
| N3 | nit | Docs and infra-engineer.md omit TERRAFORM_CONFIG and `..` | Fixed in round 5 | Review 7 verified |
| N4 | nit | -plugin-dir risk understated | Open | Review 6 |
| N5 | nit | smoke_check comment misplaced | Open | Review 6 |
| N6 | nit | Symlink KNOWN OPEN has no open_probe | Open | Review 6 |

### Review 7, fence round 5: REQUEST_CHANGES

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| F1 | blocker by impact | Brace and backslash cd spellings | Closed by the round 6 cd ban; deny probes added | Review 8 verified; va-r7.txt |
| F2 | blocker by impact, pre-existing | Pipeline, background and failed cd | Closed by the round 6 cd ban; deny probes added | Review 8 verified; va-r7.txt |
| F3 | should-fix | Docs overclaim | Docs rewritten in round 6; residual overclaim is review 8 F5 | Review 8 |
| F4 | nit | `cd "-P" modules` probe tests the wrong rule | Superseded by the ban | Review 8 |
| F5 | nit | `cd ../../../../tmp/e` only in the validator | Became an enforced deny in round 6 | Review 8 verified |
| F6 | nit, UNVERIFIED | CDPATH, AUTO_CD, `cd ""` | AUTO_CD rule added in round 6; cd refused outright | Review 8; see review 8 F3 |

### Review 8, fence round 6: APPROVE

| ID | Severity | Finding | Resolution | Evidence |
| --- | --- | --- | --- | --- |
| F1 | should-fix | infra-engineer.md:20 "or run from inside infra/terraform/" | Documented limit; fails closed | Review 8 |
| F2 | should-fix | Probes 713, 715, 849 no longer reach the git and command-word rules | Documented limit | Review 8 |
| F3 | nit | AUTO_CD dodge via a same-command mkdir | Documented limit | Review 8 |
| F4 | nit | Three stale cd comments | Documented limit | Review 8 |
| F5 | nit | docs/agents.md:147 overclaim | Documented limit | Review 8 |
| F6 | nit | No wrapper deny probes | Documented limit | Review 8 |
| F7 | nit | Ban covers the orchestrator | Documented limit; human to confirm intent | Review 8 |

### Raised by engineers

| Source | Item | Resolution |
| --- | --- | --- |
| infra-engineer pass 1 | run-bounded-pipeline.sh has no fence entry | Round 0 entry, hadoop-engineer plan and verify only, pending ratification |
| infra-engineer pass 1 | course env not in approved_envs | Human decision: no agent deploys, rolls back or smoke-tests course (round 1) |
| infra-engineer pass 1 | deploy-engineer can run plan.sh | Human decision: denied (round 1) |
| infra-engineer pass 1 | deploy.sh calls aws ecr and ecs | Flagged for review; no change reported |
| factory-engineer Q1 | List spark-engineer | Human decision: no |
| factory-engineer Q2 | Let infra-engineer run plan mode of its script | No decision recorded in the reports |
| factory-engineer Q3 | Evidence-directory redirect | Human decision: blocked (round 1) |
| factory-engineer Q4 | Guard blind to run-bounded-pipeline and start-execution | Human decision: blocked (round 1) |
| factory-engineer Q5 | hadoop-engineer with --env course | Human decision: no (round 2) |
| factory-engineer Q7 | Guard deadline refusing emr-hadoop-smoke.sh | Deadline raised to 60 s (round 1); the failure did not reproduce in later runs |
| factory-engineer round 2 | Guard alone misses backslash-newline | Open; fence covers it |
| factory-engineer round 2 | U1 removes agent plans | Human recorded it as am-4 |
| build-engineer | dockerLocal never built an image | Open; human to run with Docker |
| Checkov, 15 failures | Before pass 4 | Fixes plus 18 inline skips in pass 4 |
| Checkov CKV_AWS_394 | After pass 4 | Inline skip in pass 5 |
| Checkov CKV_AWS_26 | Added by the SNS fix | Inline skip in pass 6; final measured 338 / 0 / 20 |

## 2. Open items and documented limits, as reported

From review 8, final, recorded as documented limits by the human's last-round ruling:
- F1: infra-engineer.md:20 still says "or run from inside `infra/terraform/`", contradicting "do not change directory". Fails closed.
- F2: probes at validate-agents.sh 713, 715 and 849 no longer exercise the git-inside-repo and command-word-from-root rules.
- F3: the AUTO_CD `-d` test can be dodged by a directory created earlier in the same command; whether AUTO_CD fires under `zsh -c` is UNVERIFIED.
- F4: three stale `cd` comments.
- F5: docs/agents.md:147 should say "in every segment and spelling the fence models".
- F6: no deny probes for wrappers such as `time cd` and `noglob cd`; refused today only because no allowlist includes them.
- F7: the `cd` ban covers the orchestrator; if its cwd is outside the repo, recovery is a restart.

From review 4 and review 6, left open:
- Review 4 N3: the ecs.tf image_tag precondition can no longer fail.
- Review 4 N4: deploy.sh skips the provenance check when the SHA tag already exists in ECR.
- Review 4 N5: rollback.sh wait and verify jq use `.deployments[]` without `?`; fails closed.
- Review 4 N6: the smoke `*base*|*url*` match could over-refuse future arguments.
- Review 6 N1: `TERRAFORM_CONFIG+=x` missed in the export branch; unreachable today.
- Review 6 N2: missing `local`, `integer`, `float` probes.
- Review 6 N4: `-plugin-dir` risk understated in docs.
- Review 6 N5: smoke_check comment misplaced.
- Review 6 N6: symlink KNOWN OPEN has no open_probe.
- Review 2 F5: query-route throttle bypass through route-key variants; not addressed.

KNOWN OPEN, from factory-engineer round 6 and docs/agents.md section 6:
- Symlinks are not resolved.
- `init -plugin-dir` and planted provider binaries.
- `$[TF_X=1]` and the `T\F_X=` misparse.
- `aws stepfunctions test-state`, UNVERIFIED whether it can reach EMR addStep.
- Approved scripts call `terraform output` internally, which the fence cannot see.
- The guard on its own misses backslash-newline.
- smoke-test.sh has no environment check of its own.
- deploy-engineer and incident-responder keep plain `curl`.
- Two human runbooks still contain `cd infra/terraform/...`: storage-teardown-checklist.md and neptune-burst-destroy-checklist.md.

Infrastructure open items, from infra/terraform/runtime/README.md as reported:
- Accepted risks: edge auth is API key plus throttling; EMR has no in-transit encryption; API Gateway reaches the task over plain HTTP inside the private subnets; the deploy role's UpdateService residual (F4) with the single-task invariant.
- Check on the first EMR run, Phase 15: F2 committer deletes on `pipeline/<env>/*`; the Spot and Fleet service-linked roles for EBS encryption; the AL2023 repository bucket name; the duplicate 8443 rule race.
- Open items (UNVERIFIED): Neptune bulk-load trust conditions; flow-logs trust conditions and DescribeLogGroups; ECS UpdateService subnet and SG condition keys.
- Review 1 (c) and (d): aws:ResourceTag on AddJobFlowSteps, and `neptune-db:QueryLanguage` casing.

Other carried items:
- The 30 to 60 s fail-open window in this session until a restart.
- `sbt dockerLocal` never built an image.
- Costs are recalled list prices, UNVERIFIED.

## 3. Freeze check

This check was read-only and was run by the orchestrator while writing these reports.
- `git status --porcelain --untracked-files=all`: empty, rc 0. The tree is clean at HEAD 8bf397d, "phase 12 infrastructure created, awaiting tests & gate items". The human made this commit; no agent commits.
- `git show --stat HEAD`: 51 files changed, 6523 insertions, 128 deletions against b6f35ce.
- Constitution: for all 15 constitutional files, the blob hashes in the commit equal the post-image hashes in constitutional-cumulative-r7.diff, the diff the final reviewer read. For example, agent-fence.sh fdb3039, agent-policy.json 6eeb2d3, validate-agents.sh 1bf3059, docs/agents.md 0027bbe, infra-engineer.md 3060008, guard 6ca4188, settings.json 063cb8d. The committed constitution is the reviewed r7 state.
- The commit also contains docs/agent-runs/phase-11/commit.txt and docs/agent-runs/phase-11/human-gate.md. No Phase 12 agent reported changing them; `docs/agent-runs/**` has no agent owner.
- `find -newer` against va-r7.txt, over .claude, infra, build.sbt, project, packaging, docs/agents.md and docs/agent-runs/phase-11: only .claude/.last-test-run, the two phase-11 files above, and ignored files under infra/terraform: runtime/dev-8bf397dcc494.tfplan and .tfplan.log, storage/dev-8bf397dcc494.tfplan and .tfplan.log, and runtime/env/dev.tfvars.
- `find -newer` against constitutional-cumulative-r4.diff, written after review 4, the last review that covered infra and build files, over infra, build.sbt, project and packaging: only the same ignored plan and tfvars files. No infra or build source changed after the last review that covered it.
- `find -newer` against check2.log, the last `sbt check`, over build.sbt, project, packaging, modules and tests, with target/ and .bsp/ pruned: no file, rc 0. No Scala, build or packaging file changed after the last `sbt check`, so that run still describes the committed sources. It ran on a dirty tree before the commit, and a fresh run on the final tree is still a human action.
- The plan and tfvars files indicate that dev plans for both stacks were produced at commit 8bf397d after the commit. Their contents were not read, because agents do not read plans, state or tfvars. Whether they match the expected counts is UNVERIFIED in this report.

## 4. Files changed

infra-engineer:
- Created under infra/terraform/runtime/: versions.tf, providers.tf, variables.tf, network.tf, security_groups.tf, data_stores.tf, iam.tf, kms.tf, ecs.tf, ingress.tf, neptune.tf, emr.tf, pipeline.tf, monitoring.tf, flow_logs.tf, outputs.tf, README.md, .terraform.lock.hcl, env/dev.tfvars.example, env/staging.tfvars.example, env/course.tfvars.example, files/emr-bootstrap.sh
- Created scripts: infra/scripts/deploy/plan.sh, infra/scripts/deploy/deploy.sh, infra/scripts/smoke/smoke-test.sh, infra/scripts/rollback/rollback.sh, infra/scripts/cleanup/cleanup.sh, infra/scripts/pipeline/run-bounded-pipeline.sh
- Modified: infra/terraform/storage/iam.tf, infra/scripts/pipeline/emr-hadoop-smoke.sh, infra/scripts/cleanup/storage-teardown-checklist.md

build-engineer, modified: build.sbt, project/Packaging.scala, packaging/services/Dockerfile

factory-engineer, modified, pending ratification:
- .claude/hooks/agent-fence.sh, .claude/hooks/dangerous-command-guard.sh, .claude/hooks/agent-policy.json, .claude/hooks/validate-agents.sh
- .claude/settings.json
- docs/agents.md
- .claude/agents/factory-engineer.md, .claude/agents/infra-engineer.md, .claude/agents/deploy-engineer.md, .claude/agents/incident-responder.md, .claude/agents/hadoop-engineer.md
- .claude/commands/deploy.md, .claude/commands/rollback.md, .claude/commands/incident.md, .claude/commands/run-pipeline.md

Also in commit 8bf397d, not changed by a Phase 12 agent: docs/agent-runs/phase-11/commit.txt, docs/agent-runs/phase-11/human-gate.md.

Unchanged: .gitignore, CLAUDE.md, .mcp.json, all module source.

## 5. Human actions still required

1. Ratify or reject the constitutional diff, including am-4, then restart the session. The diff is constitutional-cumulative-r7.diff in the session scratchpad, and its post-image is what commit 8bf397d contains. Until the restart, the 30 to 60 s hook-timeout window stays open.
2. Confirm that the `cd` ban applying to the orchestrator matches the ruling (review 8 F7), and decide whether review 8 F1 and F2 get fixed later.
3. From the repository root, run and capture `.claude/hooks/validate-agents.sh --all`, `sbt check` and `terraform -chdir=infra/terraform/runtime validate`.
4. Approve the security-relevant changes: every IAM role and policy, the EMR KMS key policy, the EMR bucket policy, the S3 endpoint policy, the security groups, the public API Gateway ingress, the flow-log role, and the unencrypted alarm SNS topic.
5. Compare the human-run plans with the expected counts: storage 0 / 1 / 0, dev runtime 52 / 0 / 0, live window +34 / 1 / 0, zero stateful replacements. Apply only reviewed saved plans, outside Claude Code.
6. Before the live window: set the three secret values; set spend caps on the LLM and embedding provider accounts; activate the Project, Environment and CostCenter cost-allocation tags; approve cost before `enable_neptune`, and before `enable_emr` when EMR is no longer deferred.
7. Start Docker and run `sbt dockerLocal` on a clean tree; confirm the `:0.1.0` and `:<sha>` tags and the OCI labels.
8. After the live window, turn the gates back off. At project end, follow the cleanup.sh plan-destroy flow and then storage-teardown-checklist.md.
