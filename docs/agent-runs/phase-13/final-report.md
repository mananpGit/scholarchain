STATUS: COMPLETE
OWNER: orchestrator (consolidating infra-engineer and code-reviewer reports)
WORK ORDER: Phase 13: source-controlled automation under scripts/ as thin entry points over the reviewed Phase 12 infra scripts, plus Phase 12 gate open items 1 (query-throttle route-variant bypass), 2 (deploy.sh provenance skip for existing ECR tags), and nits (rollback.sh jq message, redundant image_tag precondition). GitHub Actions skipped. No credentials; validation by bash -n, shellcheck, terraform fmt/validate and security scan only; the human runs every script.
FILES CREATED: scripts/lib/common.sh, scripts/check.sh, scripts/package.sh, scripts/plan.sh, scripts/deploy.sh, scripts/smoke-test.sh, scripts/run-bounded-pipeline.sh, scripts/run-experiment.sh, scripts/archive-evidence.sh, scripts/cleanup.sh (all by infra-engineer, untracked)
FILES MODIFIED: infra/terraform/runtime/ingress.tf, infra/terraform/runtime/variables.tf, infra/terraform/runtime/ecs.tf, infra/terraform/runtime/iam.tf, infra/terraform/runtime/README.md, infra/scripts/deploy/deploy.sh, infra/scripts/rollback/rollback.sh (by infra-engineer; git diff --stat: 7 files, 220 insertions, 40 deletions)
COMMANDS RUN: infra-engineer final cycle: `terraform fmt -check -recursive infra/terraform` 0; `terraform -chdir=infra/terraform/runtime init -backend=false -input=false -no-color` 0; `terraform -chdir=infra/terraform/runtime validate -no-color` 0; `trivy config --quiet --skip-files '**/*.tfplan' --format json ... infra/terraform/runtime` 0; `bash -n` 0 on 9 files; `shellcheck -x` / `shellcheck` 0 on the same 9 files. Orchestrator: git status / diff (read-only). See agent-report.md and the agent reports for full lists.
TEST RESULTS: None run. No sbt, no script execution, no AWS, Docker or LLM call by any agent.
VALIDATION RESULTS: Terraform fmt/init/validate PASS. trivy: pre-existing findings only (ecs.tf AWS-0017/0034 LOW, monitoring.tf AWS-0095 HIGH approved Phase 12, network.tf AWS-0178 MEDIUM, security_groups.tf AWS-0104 CRITICAL Phase 12 design); none in ingress.tf or iam.tf. checkov not installed. bash -n + shellcheck PASS on 7 of 10 scripts/ files and both infra scripts; scripts/deploy.sh, scripts/cleanup.sh, scripts/run-bounded-pipeline.sh NOT CHECKED by any tool (guard refusal). Code review: REQUEST_CHANGES (F1 to F9), one repair cycle, confirmation APPROVE (F2 to F9 fixed).
ASSUMPTIONS: Nothing has been applied. dev.tfvars has ingress off (transition B). ECR index media-type behaviour, GNU timeout process-group behaviour, and BSD sed regex behaviour are UNVERIFIED by execution.
RISKS:
- R1: three wrappers unlinted by any tool.
- R2 (F6, security/availability): $default now carries POST /v1/query and all unmatched traffic at the query limits; throttles are shared buckets, so junk traffic can starve legitimate queries. Caps spend, not availability. Needs human acceptance (README.md "Accepted risks").
- R3 (security-relevant IAM): deploy role gains read-only ecr:GetDownloadUrlForLayer on its single ECR repository.
- R4: infra-engineer's first trivy run parsed the git-ignored plan file infra/terraform/runtime/dev-8bf397dcc494.tfplan once.
- R5 (O1): timeout process group may stall sbt on SIGTTIN/SIGTTOU on macOS; fails closed after the timeout.
- R6 (O2): image-index scan and verify digest behaviour UNVERIFIED.
- R7: redaction is pattern-based; over-redacts four-part version numbers and `::` text.
MANUAL ACTION REQUIRED: see "Human actions" below.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: Human runs scripts/check.sh, reviews the diff, decides R2 and R3, commits, runs `scripts/plan.sh --env dev`, runs the scripts, and reports results. Gate result: READY FOR HUMAN PLAN.

## Phase 12 open items
| Item | Resolution |
| --- | --- |
| 1. Query throttle bypass via route-name variants | Fixed in ingress.tf: no explicit POST /v1/query route; $default carries the query limits, so every variant shares one bucket; nine read-only GET routes at the general limits. Reviewer verified against Router.scala, Http.scala, JdkHttpServer.scala, ServicesApp.scala. Residual risk R2. Human re-plans. |
| 2. deploy.sh provenance skip for existing SHA tag | Fixed: check_remote_provenance runs for existing and freshly pushed tags (single manifest or one non-attestation linux/<arch> index entry), checks config-blob sha256, revision = HEAD, dirty = false, architecture; exit 3 otherwise. Pre-signed URL never on argv or printed. |
| 3. Nit: rollback.sh jq message | Fixed: `.deployments[]?` with a clear "no PRIMARY deployment" message (also in deploy.sh); FAILED branch `.events[0:10][]? || true`. |
| 3. Nit: redundant image_tag precondition | Removed from ecs.tf; variables.tf validation covers it. |

## Expected plan (derived, not measured)
`scripts/plan.sh --env dev` (or `infra/scripts/deploy/plan.sh --env dev`): 52 add / 0 change / 0 destroy with current dev.tfvars; 92/0/0 with the live window from empty; 0/1/0 (aws_iam_role_policy.deploy) against an applied B state. Storage stack unchanged. README count table: C 147, D 95, E 86, F 95, G 40, H 39, I 40.

## Script run book
Evidence root `$HOME/scholarchain-data` (`--data-root DIR`; refused if relative or inside the repo). Markers `==> [STEP] x`, `==> [OK] x`, `==> [FAIL] x exit=N`, `==> [SKIP] x`. Exit codes: 0 ok, 2 usage, 3 refused, 4 failed, 5 verification failed, 6 gates failed (check.sh), 124 timeout (137 if KILL needed). Timeouts: GNU timeout/gtimeout or a perl process-group fallback; refused if neither.

| Script | Command line | Env vars (names) | Human approval points | Evidence | Rollback behaviour | Who ran it |
| --- | --- | --- | --- | --- | --- | --- |
| check.sh | `scripts/check.sh [--data-root DIR]` | none | none | check/<sha>/<stamp>/<gate>.log, summary.json | N/A | infra-engineer: bash -n + shellcheck. Execution: human, pending |
| package.sh | `scripts/package.sh [--out DIR] [--platform linux/arm64\|linux/amd64] [--skip-image]` | none | none (refuses dirty tree) | package/<sha>/{jars/, SHA256SUMS, package.json, logs/}; image tag = full SHA | N/A | infra-engineer: bash -n + shellcheck. Execution: human, pending |
| plan.sh | `scripts/plan.sh --env dev\|staging\|course [--stack runtime\|storage] [--var-file P] [--accept-destroy ADDR]... [--out ABS]` | AWS_PROFILE, AWS_REGION | Human reviews plan output and record | plan/<sha>/<stack>-<env>.tfplan, .sha256, .record.json (account, Region, counts, IAM and stateful actions) | Never applies | infra-engineer: bash -n + shellcheck. Execution: human, pending |
| deploy.sh | `scripts/deploy.sh --env dev\|staging --stage push\|apply-command\|roll\|verify [--plan-file ABS --approved-plan-sha256 HEX] [--local-image N:T]` | AWS_PROFILE, AWS_REGION | Approved plan sha256 typed by the human; human runs the printed `TF_WORKSPACE=<env> terraform -chdir=<repo>/infra/terraform/runtime apply <plan>` outside Claude Code | deploy/<sha>/<env>/release-<stage>-<stamp>.json (task-def revision, image digests, plan sha256), provenance-check-ecr.json | ECS circuit breaker; `infra/scripts/rollback/rollback.sh --env E --previous` | Nobody (guard refused lint). Execution: human, pending |
| smoke-test.sh | `scripts/smoke-test.sh --env dev\|staging [--with-llm-query] [--question T] [--max-wait 10..600]` | SCHOLARCHAIN_SMOKE_API_KEY (optional; mode-600 header file, never printed), AWS_PROFILE | Human opts into `--with-llm-query` (one LLM workflow; estimate a few US cents, budget at most USD 0.10, not measured) | smoke/<sha>/<env>/<stamp>/ (status.tsv, smoke.json, bodies, headers, usage tokens) | rollback.sh --previous | infra-engineer: bash -n + shellcheck. Execution: human, pending |
| run-bounded-pipeline.sh | `scripts/run-bounded-pipeline.sh --env dev\|staging [--mode plan\|verify\|submit] [--confirm-human-submit]` | AWS_PROFILE | Submit human-only with cost approval; default plan; delegated script also refuses submit in code | pipeline/<sha>/<env>/<mode>-<stamp>/pipeline-run.json (dataset snapshot, run IDs, input, output root) | Human stops the execution; outputs never deleted | Nobody (guard refused lint). Execution: human, pending |
| run-experiment.sh | `scripts/run-experiment.sh --manifest experiments/manifests/<id>.json [--mode check\|run]` | sets SCHOLARCHAIN_EXPERIMENT_ID, _SEED, _OUTPUT for the command | Committed `approval` block (approved true, approved_by, approved_commit; cost_approved + region for cloud) | ~/scholarchain-data/experiments/<id>/<stamp>/ (run.json: commit, limits, start/end, Region, metric locations) | N/A | infra-engineer: bash -n + shellcheck. Execution: human, pending |
| archive-evidence.sh | `scripts/archive-evidence.sh [--commit SHA] [--out DIR] [--with-cloudwatch --env dev\|staging [--hours 1..336]] [--upload-s3 s3://bucket/prefix]` | AWS_PROFILE (only with cloud flags) | Explicit `--upload-s3` flag | ~/scholarchain-data/evidence/<sha>/ with MANIFEST.json, SHA256SUMS; ARNs, account IDs, IAM unique IDs, IPv4/IPv6, ip-N-N-N-N, access keys, pre-signed secrets redacted | N/A | infra-engineer: bash -n + shellcheck. Execution: human, pending |
| cleanup.sh | `scripts/cleanup.sh --env dev\|staging\|course [--mode list\|plan-destroy] [--confirm-course-cleanup] [--var-file P]` | AWS_PROFILE | The human running the printed destroy-plan apply command is the confirmation; refused outright if the plan deletes any data resource | cleanup/<sha>/<env>/<mode>-<stamp>/{cleanup.log, cleanup-record.json} | Never destroys; storage stack, S3 data and vectors refused | Nobody (guard refused lint). Execution: human, pending |

## Open items
1. F1: no mode_gated_scripts fence entry for scripts/run-bounded-pipeline.sh, and docs/agents.md section 2 has no scripts/** row although agent-policy.json grants it. scripts/run-bounded-pipeline.sh and scripts/run-experiment.sh are human-run and in no agent's bash_allow (per the human's order, not BLOCKED-ON). If scripts/ ever enters an agent bash_allow, `--data-root` must be refused or script_env_deny extended. Owner: factory-engineer, human ratification.
2. Guard refuses even `bash -n`/`shellcheck` on scripts that only print an apply/destroy command or name a gated script. Owner: factory-engineer.
3. F7 decision: how runtime-owned data resources (query_audit table, EMR bucket and bootstrap object, it_test vector index, runtime Neptune) are torn down; the wrapper refuses and a human runs infra/scripts/cleanup/cleanup.sh directly.
4. O1: stdin from /dev/null in sc_run_logged or ignore TTIN/TTOU, after a real macOS sbt run. Owner: infra-engineer.
5. O2: ECR scan and ECS verify digest for image indexes; or build with `--provenance=false --sbom=false` (build-engineer, project/Packaging.scala).
6. O3: MANIFEST.json redaction list omits new classes. O4: run-experiment treats an outside SIGKILL (137) as timeout. Owner: infra-engineer.
7. checkov not installed; human may run it on infra/terraform/runtime.
8. Experiment manifest format is defined in the run-experiment.sh header; experiments/manifests/ is empty (experiment-engineer owns manifests).

## Human actions
1. `chmod 755 scripts/deploy.sh scripts/cleanup.sh scripts/run-bounded-pipeline.sh`, then `scripts/check.sh` (lints every script; also runs sbt check and validate-agents.sh --all). Paste the output.
2. Review `git diff` and the untracked scripts/; decide R2 (shared throttle) and R3 (IAM read-only action).
3. Commit (only the human commits).
4. `scripts/plan.sh --env dev`; compare to 52/0/0.
5. Run the remaining scripts as wanted (package, smoke without and then optionally with `--with-llm-query` after a live window, archive-evidence, cleanup --mode list) and report results.
