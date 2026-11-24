STATUS: COMPLETE (offline; no agent made an AWS call or ran a terraform plan). Final code review: APPROVE. The constitutional diff is PENDING HUMAN RATIFICATION. All live evidence is BLOCKED-ON human-run plans and applies.
  OWNER: orchestrator (main session)
  WORK ORDER: Phase 12, the ScholarChain AWS infrastructure under infra/terraform and the operational scripts plan.sh, deploy.sh, smoke-test.sh, rollback.sh, run-bounded-pipeline.sh and cleanup.sh.
    - Requirements from the work order: bash strict mode, no prompts, refuse a dirty tree, tag images by Git SHA, greppable step markers, verify the revision, fail loudly, never hide plan output, and a human-only cleanup that lists resources before it deletes anything.
    - Human overrides:
      - no `terraform plan` and no AWS call by agents; agents run only init -backend=false, fmt -check, validate, bash -n and shellcheck, and present an EXPECTED plan summary;
      - existing Phase 7/8 resources are referenced and never replaced, destroyed, renamed or state-touched, with zero stateful replacements;
      - a $25 budget, about $3 already spent; every costly resource gated behind a variable that defaults to off, with $/hr and $/day; no OpenSearch; EMR defined but off;
      - one Fargate service with desired count 1;
      - Terraform creates empty secrets only, and the human sets the values;
      - environment files committed as *.tfvars.example, and .gitignore not edited;
      - the Phases 9 to 11 additions: a QueryAudit table with PutItem and GetItem only, a snapshot-prefix read, the LLM-key and API-key secrets, s3vectors:ListVectors for the loader, a read-only live-suite role, and an empty A5 test index;
      - ingress through API Gateway HTTP API and a VPC link; egress through NAT;
      - a code-reviewer IAM and exposure review before the report.
    - The orchestrator routed the work to the owning agents in this order:
      1. infra-engineer: the runtime stack, the storage ListVectors change, and the six scripts. It reported BLOCKED-ON factory-engineer for the pipeline-script fence entry.
      2. factory-engineer, round 0: the fence entry for run-bounded-pipeline.sh. build-engineer: Git-SHA image tags and OCI labels in `sbt dockerLocal`. Both were pre-approved by the human as local-only changes.
      3. code-reviewer, review 1: REQUEST CHANGES, with no blockers.
      4. infra-engineer, repair cycle 1.
      5. code-reviewer, review 2: REQUEST_CHANGES, with no blockers.
      6. factory-engineer, round 1: the human's fence decisions.
      7. infra-engineer: repair cycle 2, the Checkov follow-up, and the CKV_AWS_394 skip with the human's measured Checkov result.
      8. code-reviewer, review 3, the final confirmation review: REQUEST_CHANGES, with no blockers.
      9. infra-engineer, final repair cycle, and factory-engineer, round 2: both final-cycle fix sets. Then infra-engineer recorded the measured 338 / 0 / 20 result.
      10. code-reviewer, review 4, a reread of the final cycle: APPROVE. The main infrastructure review closed here.
      11. The factory-engineer fence rounds, each followed by a code-reviewer reread:
         - round 3 (TF_* variables, the terraform screen, the wording on when changes take effect, terraform version), then review 5: REQUEST_CHANGES;
         - round 4 (`..` refused, TERRAFORM_CONFIG, plugin-dir documentation, am-4 recorded), then review 6: APPROVE;
         - round 5 (cd argument rules), then review 7: REQUEST_CHANGES;
         - round 6 (no cd at all), then review 8: APPROVE.
    - The orchestrator authored no repository artifact. These reports were drafted in the session scratchpad at the human's request. They were written from the agents' reports and are not verbatim copies of them.
  FILES CREATED: none in the repository; the orchestrator has no write territory. Scratchpad only: the phase reports in phase12-reports/. The files each agent created are listed below and in final-report.md.
    - infra-engineer:
      - under infra/terraform/runtime/: versions.tf, providers.tf, variables.tf, network.tf, security_groups.tf, data_stores.tf, iam.tf, kms.tf, ecs.tf, ingress.tf, neptune.tf, emr.tf, pipeline.tf, monitoring.tf, flow_logs.tf, outputs.tf, README.md, .terraform.lock.hcl, env/dev.tfvars.example, env/staging.tfvars.example, env/course.tfvars.example, files/emr-bootstrap.sh;
      - infra/scripts/deploy/plan.sh, infra/scripts/deploy/deploy.sh, infra/scripts/smoke/smoke-test.sh, infra/scripts/rollback/rollback.sh, infra/scripts/cleanup/cleanup.sh, infra/scripts/pipeline/run-bounded-pipeline.sh.
    - build-engineer: none.
    - factory-engineer: none in the repository.
    - code-reviewer: none.
  FILES MODIFIED: none by the orchestrator. Files modified by each agent:
    - infra-engineer: infra/terraform/storage/iam.tf, infra/scripts/pipeline/emr-hadoop-smoke.sh, infra/scripts/cleanup/storage-teardown-checklist.md.
    - build-engineer: build.sbt, project/Packaging.scala, packaging/services/Dockerfile (comment only).
    - factory-engineer:
      - .claude/hooks/agent-fence.sh, .claude/hooks/dangerous-command-guard.sh, .claude/hooks/agent-policy.json, .claude/hooks/validate-agents.sh;
      - .claude/settings.json and docs/agents.md;
      - .claude/agents/factory-engineer.md, infra-engineer.md, deploy-engineer.md, incident-responder.md, hadoop-engineer.md;
      - .claude/commands/deploy.md, rollback.md, incident.md, run-pipeline.md.
    - code-reviewer: none.
    - Unchanged: .gitignore, CLAUDE.md, .mcp.json, all module source.
  COMMANDS RUN:
    - Checks run by agents:
      - infra-engineer: `terraform init -backend=false`, `terraform fmt -check -recursive infra/terraform`, and runtime and storage `terraform validate`, all exit 0 on the final tree. `bash -n` and `shellcheck -x` exit 0 on all 8 shell scripts. Checkov exit 127, because it is not on the agent's PATH.
      - build-engineer: `sbt check` exit 0 in 801 s. `sbt dockerLocal` exit 1, because Docker was not running.
      - factory-engineer: `bash -n` on the hooks, `python3 -I -m json.tool` on the JSON files, and `.claude/hooks/validate-agents.sh --all` in every round. The final round gave rc 0, PASS with 31 warnings, 1056 fence probes and 152 guard probes.
      - code-reviewer: no commands. It has no shell, and read the files and the validator output only.
    - Checks run by the human, outside Claude Code:
      - Checkov three times: 325 / 15 / 0, then 339 / 1 / 18, then 338 passed / 0 failed / 20 skipped, total 358.
      - The commit 8bf397d.
      - Dev plans for both stacks after the commit. Only the plan files' existence is known; their contents were not read.
    - Run by the orchestrator, read-only:
      - jq over the session transcript, to extract the agents' reports for these files;
      - git status --porcelain --untracked-files=all, git log, git show --stat HEAD, and git diff b6f35ce 8bf397d piped to grep, for blob hashes;
      - grep over the r7 cumulative diff;
      - find -newer against va-r7.txt, constitutional-cumulative-r4.diff and check2.log, for the freeze check.
    - Refused by the agent fence and not retried in that form:
      - python3 -c, earlier in the session;
      - output redirection into the scratchpad;
      - awk;
      - git ls-tree;
      - a $(...) substitution;
      - rm of an empty .probe file in phase12-reports/, which the human should delete.
    - One broad find ran past the 120 s timeout and moved to the background. A narrower, pruned find completed with the same result.
  TEST RESULTS: `sbt check`, run by build-engineer, exit 0 in 801 s. Per-project totals were 640, 153, 428, 71, 458, 239, 137 and 361 passed, with 0 failed and 0 errors. No Scala, build or test file changed after that run, as the freeze check shows. It ran on the pre-commit dirty tree, and no final-tree run is recorded. The infrastructure and constitutional changes have no application tests; the hooks are tested by the validator probes.
  VALIDATION RESULTS:
    - Terraform fmt -check and validate pass, and so do bash -n and shellcheck on every script. All are agent-run.
    - Checkov measured 338 / 0 / 20, run by the human.
    - validate-agents.sh --all reported PASS with 31 warnings: 28 KNOWN OPEN probes plus 3 for the docs/agent-runs ownership gap. This was agent-run.
    - Final code review: APPROVE (review 4 for the infrastructure, review 8 for the last fence round).
    - Freeze check: the tree is clean at 8bf397d. All 15 committed constitutional files match the r7 diff the final reviewer read, by blob hash. No infra, build or source file is newer than the last review or check that covered it. Details are at the end of this report.
  ASSUMPTIONS:
    - The agents' reports are taken as their own statements. The orchestrator did not re-run their checks.
    - Human decisions and confirmations are recorded as the human gave them in the session prompts. Agents received them only as the orchestrator relayed them.
  RISKS:
    - No agent ran a terraform plan. Every plan count is expected, derived from source.
    - Hook and policy edits were live before ratification. This session ran with 30 s hook timeouts against 60 s on-disk deadlines, which leaves a fail-open window until a restart.
    - These changes are security-relevant and await human approval:
      - every IAM role and policy;
      - the EMR KMS key policy;
      - the EMR bucket policy and the S3 endpoint policy;
      - the security groups;
      - the public API Gateway ingress;
      - the flow-log role;
      - the unencrypted alarm SNS topic.
    - Edge auth is an API key plus throttling, which the human accepted as a risk.
    - Costs are recalled list prices and are UNVERIFIED.
  MANUAL ACTION REQUIRED:
    - Ratify or reject the constitutional diff, including am-4, then restart the session.
    - Run and capture `validate-agents.sh --all`, `sbt check` and `terraform validate` on the final tree.
    - Approve the security-relevant changes.
    - Compare the human-run plans with the expected counts, and apply only reviewed saved plans.
    - Set the three secrets, the provider spend caps and the cost-allocation tags.
    - Run `sbt dockerLocal` with Docker running.
    - Delete the empty .probe file in phase12-reports/.
  BLOCKED-ON OWNER: none. The open findings below belong to factory-engineer (fence) and infra-engineer (Terraform and scripts). None is a blocker, and they are recorded as documented limits under the human's last-round ruling.
  BLOCKED-ON EVIDENCE: a human-run plan per stack compared with the expected counts (storage 0 / 1 / 0, dev runtime 52 / 0 / 0, live window +34 / 1 / 0, zero stateful replacements), a human apply, and live smoke-test results.
  NEXT GATE: human ratification of the constitutional diff and a session restart. After that, the human-run checks, the human security approval, then the human plan review and apply.

Reports in this set (scratchpad, phase12-reports/):
1. agent-report.md (this file, orchestrator)
2. infra-engineer-report.md
3. code-reviewer-report.md
4. factory-engineer-report.md
5. build-engineer-report.md
Plus final-report.md, the phase result and the finding evidence index.

Routing log:
1. infra-engineer, pass 1.
   - Wrote the runtime stack, the storage ListVectors change, the six scripts, the README and the env examples.
   - fmt and validate passed, and bash -n and shellcheck exit 0.
   - It reported BLOCKED-ON factory-engineer for the run-bounded-pipeline.sh fence entry. It routed the EMR Spark entry point to spark-engineer and LLM and S3 Vectors metrics to service-engineer and rag-engineer, and flagged that dockerLocal builds only for the host architecture.
2. The human pre-approved two local-only follow-ups, which ran after pass 1:
   - factory-engineer, round 0: a mode_gated_scripts entry (plan and verify for agents, submit human-only) and a bash_allow line for hadoop-engineer only. It raised questions Q1 to Q7.
   - build-engineer: SHA tag only on a clean tree, OCI revision, version and dirty labels, a platform property, and a self-test wired into check. `sbt check` exit 0. dockerLocal could not run without Docker.
3. code-reviewer, review 1: REQUEST CHANGES, with no blockers. Should-fix S1 to S4, nits N1 to N9, and unverified risks (a) to (e).
4. infra-engineer, repair cycle 1.
   - Fixed: route throttling and alarms (the Terraform parts of S1), S2 deploy-role conditions, S3 bucket Deny, S4 dedicated EMR CMK, most nits, and (a), (b) and (e).
   - N1 and N9 were skipped, with reasons.
5. code-reviewer, review 2: REQUEST_CHANGES, with no blockers.
   - Should-fix: F1 (the smoke jar could be overwritten) and F3a (cluster ordering).
   - Should-fix if confirmed: F2 (committer deletes).
   - Nits and risks: F3b, F4 to F9.
6. The human decided:
   - edge auth stays the API key plus throttling, as an accepted risk;
   - Neptune is approved for the live window, and EMR is deferred;
   - ECS uses maximum 100 and minimum healthy 0;
   - F2 is an open item for Phase 15;
   - the fence answers.
7. factory-engineer, round 1: the human's fence decisions (see below). Validator PASS with 528 fence probes.
8. infra-engineer:
   - Repair cycle 2: F1 checksum and Deny, F3a, F3b 9443 rules, F4 residual, F6, F8, part of F9, and the decisions recorded in the README.
   - Checkov follow-up: PITR, opt-in Container Insights and flow logs, 18 inline skips, and a README Security scan section.
   - The CKV_AWS_394 skip, with the human's 339 / 1 / 18 recorded.
9. code-reviewer, review 3 (final confirmation): REQUEST_CHANGES, with no blockers.
   - Should-fix: F1 to F5 and U1.
   - Nits: F6 to F10 and U2 to U5.
10. The final repair cycle, pre-approved by the human:
    - infra-engineer: F2 (unencrypted alarm topic and CKV_AWS_26 skip), F4 (provenance check), the README counts, stale comments, the empty-PRIMARY rollback, the image_tag message, and README open items.
    - factory-engineer, round 2: F1 wording, the F3 backslash-newline refusal, the F5 --base-url refusal, the U1 terraform screen, the Step Functions deny rules, Q5 env gate, and the diagnose/ env gate.
    - Then infra-engineer recorded the human's measured 338 / 0 / 20.
11. code-reviewer, review 4: APPROVE. S1 to S3 and N1 to N6 became open items.
12. Fence rounds:
    - factory-engineer round 3: TF_* screen, terraform screen narrowed, effect wording, terraform version restored. Review 5: REQUEST_CHANGES (F1: `cd` with `..`).
    - Round 4: `..` refused, TERRAFORM_CONFIG, plugin-dir and other KNOWN OPEN entries, line 31, am-4 recorded. Review 6: APPROVE (S1: `cd` option words).
    - Round 5: cd argument rules. Review 7: REQUEST_CHANGES (brace, backslash, pipeline, background and failed cd).
    - Round 6: no cd at all. Validator PASS with 1056 fence probes. Review 8: APPROVE, with F1 to F7 recorded as documented limits.
    - The human ruled each of these the last round, and the orchestrator stopped and reported after each verdict.

Agents used:
- infra-engineer: 7 reports (passes 1 to 7).
- factory-engineer: 7 rounds (0 to 6).
- code-reviewer: 8 reviews.
- build-engineer: 1 run.

No agent wrote outside its territory. No agent made an AWS call, ran terraform plan, apply or destroy, read Terraform state, or committed.

Human approvals and decisions (recorded as given):
- Pre-approved: the factory-engineer fence entry for the pipeline script and the build-engineer Dockerfile and packaging work, as local file changes only. The final repair cycle and each later fence round were pre-approved, with no live calls.
- hadoop-engineer widening: run-bounded-pipeline.sh in plan and verify modes only. Submit stays human-only, and hadoop-engineer is the only listed agent (spark-engineer is not listed, per the human's answer to Q1). This was approved for drafting. Like the rest of the constitutional diff, it takes effect as policy on write and is pending ratification.
- Fence decisions:
  - block evidence-directory overrides;
  - block stepfunctions start-execution, start-sync-execution and redrive-execution;
  - guard and fence deadline 60 s;
  - no agent deploys to, rolls back or smoke-tests course;
  - plan.sh denied to deploy-engineer;
  - Q5: no pipeline-script runs against course;
  - env-gate diagnose/;
  - agents may not pass --base-url;
  - U1: agents read no Terraform state and run only terraform fmt, validate and init -backend=false (plus terraform version);
  - TF_* and TERRAFORM_CONFIG refused.
- A human runs every terraform plan. This is recorded as am-4: infra-engineer's gate is format, validate, script syntax checks and security scan. The human's words: "I confirm the factory-engineer.md edit, and I accept that a human now runs every terraform plan, recorded as the am-4 change to infra-engineer's gate."
- The no-cd rule: agents, __default__ and the orchestrator do not change directory. The human's words for the wording edits: "I confirm those agent-file and command wording edits, limited to removing cd instructions."
- infra-engineer.md edit: "I confirm the infra-engineer.md edit."
- Infrastructure decisions:
  - edge auth is the API key plus throttling, an accepted risk;
  - Neptune is approved for the live window;
  - EMR is deferred;
  - ECS deployment_maximum_percent = 100 and deployment_minimum_healthy_percent = 0;
  - F2 (EMR DeleteObject) is an open item for Phase 15.
- Checkov: the fixes and resource-scoped inline skips with the given reasons, and the measured counts recorded in the README.
- Any finding remaining after the final round is recorded as a documented limit, not another round.

Unverified:
- Every plan count. They are expected, and no agent ran a plan. The human's dev plan files exist but were not read.
- Costs, which are recalled list prices.
- ECS UpdateService condition-key evaluation, the Spot and Fleet service-linked roles, the AL2023 bucket name, the duplicate 8443 rule race, EMR committer deletes (F2, Phase 15), aws:ResourceTag on AddJobFlowSteps, and neptune-db:QueryLanguage casing.
- Neptune bulk-load and flow-logs trust conditions, and the ECS subnet and SG condition keys.
- Whether `aws stepfunctions test-state` can reach EMR addStep.
- Whether AUTO_CD fires under `zsh -c`.
- `sbt dockerLocal` end to end.
- That the validator probes pass. Only factory-engineer ran them; the code-reviewer read va-r7.txt but did not run it.
- That any check passes on the final committed tree when run by the human.

Open items (full list in final-report.md, section 2):
- Review 8:
  - F1: infra-engineer.md:20, "or run from inside infra/terraform/";
  - F2: probes 713, 715 and 849 no longer reach the git and command-word rules;
  - F3: the AUTO_CD same-command mkdir;
  - F4: stale cd comments;
  - F5: the docs:147 overclaim;
  - F6: no wrapper probes;
  - F7: the ban covers the orchestrator.
- Review 4 N3 to N6, review 6 N1, N2 and N4 to N6, and review 2 F5.
- KNOWN OPEN:
  - symlinks;
  - init -plugin-dir and planted providers;
  - $[TF_X=1] and T\F_X=;
  - stepfunctions test-state;
  - terraform output inside approved scripts;
  - the guard alone missing backslash-newline;
  - no smoke-test.sh env check;
  - plain curl for deploy-engineer and incident-responder;
  - human runbooks that still contain cd.
- README:
  - accepted risks;
  - first-EMR-run checks (Phase 15);
  - UNVERIFIED open items.

Freeze check (read-only):
- git status --porcelain --untracked-files=all is empty, so the tree is clean at HEAD 8bf397d. That commit changed 51 files (6523 insertions, 128 deletions) against b6f35ce.
- The 15 committed constitutional files have the same blob hashes as the post-image of constitutional-cumulative-r7.diff, which review 8 read.
- Newer than va-r7.txt: only .claude/.last-test-run, docs/agent-runs/phase-11/commit.txt and human-gate.md (in the commit, and not changed by any Phase 12 agent), and ignored dev plan, plan log and dev.tfvars files under infra/terraform.
- Newer than constitutional-cumulative-r4.diff, over infra, build.sbt, project and packaging: only those ignored plan and tfvars files.
- Newer than check2.log, over build.sbt, project, packaging, modules and tests: none.
- Result: frozen. Nothing reviewed changed after the review that covered it. This rests on blob hashes for the constitution, and on modification times and the git file list for everything else.
