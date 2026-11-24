STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: Phase 13. (a) Nine thin entry points under scripts/ that hand off to the reviewed Phase 12 infra scripts. (b) Phase 12 open item 1: query-throttle bypass through route-name variants (review 2 F5). (c) Open item 2: deploy.sh skipped the provenance check when the SHA tag already exists in ECR (review 4 N4). (d) Nits: rollback.sh opaque jq error with no PRIMARY deployment (F9/N5), and the redundant image_tag precondition in ecs.tf (N3/F10). No .github/workflows were created (skipped this phase).
FILES CREATED: scripts/lib/common.sh, scripts/check.sh, scripts/package.sh, scripts/plan.sh, scripts/deploy.sh, scripts/smoke-test.sh, scripts/run-bounded-pipeline.sh, scripts/run-experiment.sh, scripts/archive-evidence.sh, scripts/cleanup.sh
FILES MODIFIED: infra/terraform/runtime/ingress.tf, infra/terraform/runtime/variables.tf (descriptions only), infra/terraform/runtime/ecs.tf, infra/terraform/runtime/iam.tf, infra/terraform/runtime/README.md, infra/scripts/deploy/deploy.sh, infra/scripts/rollback/rollback.sh
COMMANDS RUN: all from the repository root; exit codes below.
- `terraform version` -> 0 (v1.16.6, darwin_arm64)
- `terraform fmt -check -recursive infra/terraform` -> 0
- `terraform -chdir=infra/terraform/runtime init -backend=false -input=false -no-color` -> 0
- `terraform -chdir=infra/terraform/runtime validate -no-color` -> 0 ("Success! The configuration is valid.")
- `checkov ...` -> "command not found". checkov is not installed in this shell.
- `trivy config --quiet --exit-code 1 --severity HIGH,CRITICAL infra/terraform/runtime | tail` -> exit status not captured (piped). This run also parsed the git-ignored plan file infra/terraform/runtime/dev-8bf397dcc494.tfplan (see RISKS).
- `trivy config --quiet --skip-files '**/*.tfplan' --format json --output <scratchpad>/trivy-runtime.json infra/terraform/runtime` -> 0
- `bash -n` -> 0 on each of: scripts/lib/common.sh, scripts/check.sh, scripts/package.sh, scripts/plan.sh, scripts/smoke-test.sh, scripts/run-experiment.sh, scripts/archive-evidence.sh, infra/scripts/deploy/deploy.sh, infra/scripts/rollback/rollback.sh
- `shellcheck -x scripts/lib/common.sh scripts/check.sh scripts/package.sh scripts/plan.sh` -> 0. `shellcheck -x scripts/smoke-test.sh scripts/run-experiment.sh scripts/archive-evidence.sh` -> 0. `shellcheck infra/scripts/deploy/deploy.sh infra/scripts/rollback/rollback.sh` -> 0. Earlier rounds found SC2034, SC1073 and SC2016, which were fixed.
- `chmod 755` on check, package, plan, smoke-test, run-experiment and archive-evidence -> 0
- Refused by dangerous-command-guard (not retried, not worked around):
  - `chmod`, `bash -n` and `shellcheck` on scripts/deploy.sh and scripts/cleanup.sh: [terraform-apply-destroy]. The files contain the printed apply command, and cleanup.sh's text contains "terraform show ... destroy".
  - `chmod` on scripts/run-bounded-pipeline.sh: [emr-human-only].
  - A combined lint command: [too-slow-to-check].
  - A sed test of the redaction regex on sample strings: [secret-read], a digit glob false positive.
  - A python3 heredoc edit: [secret-read].
  - A multi-line sed command: fence refusal of backslash-newline and of `sed -i`. Those edits were then made with the Edit tool.
TEST RESULTS: No sbt run, no script execution, no AWS, Docker or LLM call. `sbt check` was not run (no Scala source was changed). None of the new or changed scripts has been run; the human runs them all.
VALIDATION RESULTS:
- Terraform fmt, init -backend=false and validate on the runtime stack: PASS.
- trivy (plan files excluded) reports failures only in files whose findings predate Phase 13: ecs.tf AWS-0017 LOW, AWS-0034 LOW; monitoring.tf AWS-0095 HIGH (unencrypted SNS topic, human-approved in Phase 12, CKV_AWS_26); network.tf AWS-0178 MEDIUM (flow logs, gated); security_groups.tf AWS-0104 CRITICAL (service HTTPS egress to 0.0.0.0/0, Phase 12 design). None in ingress.tf or iam.tf. A HEAD baseline was not scanned (pre-existence of the ecs.tf findings UNVERIFIED).
- bash -n and shellcheck: PASS on 7 of 10 scripts/ files and on both modified infra scripts. NOT RUN on scripts/deploy.sh, scripts/cleanup.sh and scripts/run-bounded-pipeline.sh (guard refusal).
ASSUMPTIONS:
- The Phase 12 dev plan (52/0/0, README transition B) means env/dev.tfvars currently has ingress off. dev.tfvars and plan files were not read.
- Nothing has been applied.
- The AWS CLI accepts epoch seconds for --start-time and --end-time (UNVERIFIED).
- jq 1.6 or later handles `"\u0000"` with `-j` and `index` on arrays.
- BSD and GNU `sed -E` both accept the redaction ERE.
- Experiment manifests are JSON. experiments/manifests/ is empty, so the format is defined in the run-experiment.sh header; experiment-engineer owns the manifests.
- Deploy, smoke and pipeline wrappers accept only dev and staging; course goes through the infra scripts directly, by a human. plan and cleanup keep the infra scripts' env sets.
RISKS:
1. The first trivy run parsed the git-ignored saved plan infra/terraform/runtime/dev-8bf397dcc494.tfplan. A plan file embeds state-derived values. Output shown was one finding (the security_groups.tf egress rule text). Plan files were excluded in the re-run.
2. Three wrappers have not been syntax-checked or linted by anyone: scripts/deploy.sh, scripts/cleanup.sh, scripts/run-bounded-pipeline.sh.
3. The redaction regex was verified only by reasoning, not by running it.
4. The wrappers export SCHOLARCHAIN_EVIDENCE_DIR internally, set to a fixed path outside the repository, before calling the infra scripts. The fence refuses that variable on agent command lines; here the wrapper chooses it, not the caller.
5. With the cleanup wrapper's data guard, plan-destroy for course is refused whenever the runtime stack's EMR bucket or the A5 test vector index exists. Intended.
6. GNU timeout and the perl alarm signal only the direct child, so a timed-out delegated script's grandchild can outlive it.
MANUAL ACTION REQUIRED: (1) `chmod 755 scripts/deploy.sh scripts/cleanup.sh scripts/run-bounded-pipeline.sh`; `bash -n` and `shellcheck -x scripts/*.sh scripts/lib/*.sh infra/scripts/*/*.sh`. (2) Optionally run checkov on infra/terraform/runtime. (3) Commit, re-plan, review, approve IAM and ingress changes. (4) Run each script per the run book and report results.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: N/A. Fence entries for scripts/run-bounded-pipeline.sh and scripts/run-experiment.sh are intentionally absent (human-run); listed as an open item.
NEXT GATE: code-reviewer review of this diff, then human shell checks, commit, runtime plan, IAM and ingress approval. Gate result: READY FOR HUMAN PLAN.

## Terraform changes
- ingress.tf: the explicit `POST /v1/query` route is removed. `$default` carries the query limits, so the canonical path and every route-key variant share one bucket. Explicit routes at the general limits exist only for nine read-only GET handlers. Routes 4 -> 10 when ingress is on.
- variables.tf: throttle variable descriptions only.
- ecs.tf: removed the never-failing image_tag precondition.
- iam.tf (SECURITY-RELEVANT): deploy role gains read-only `ecr:GetDownloadUrlForLayer` on its single repository, for the N4 check.
- README.md: throttle text and expected-count table (C 147, D 95, E 86, F 95, G 40, H 39, I 40; A and B unchanged).

## Infra script changes
- deploy.sh: `check_remote_provenance` runs for an existing SHA tag and after a fresh push; fails closed (exit 3) unless the manifest is single-platform, the downloaded config blob hashes to its digest, revision = HEAD, dirty = false, architecture matches. Pre-signed URL passed to curl on stdin. PRIMARY jq uses `[]?` with a clear message.
- rollback.sh: `.deployments[]?` and a clear "no PRIMARY deployment" message.

## Plan request (human)
`scripts/plan.sh --env dev` (or `infra/scripts/deploy/plan.sh --env dev`). Expected (derived, not measured): current dev.tfvars 52/0/0; live window from empty 92/0/0; against an applied B 0/1/0; storage unchanged.

## Per-script run book
Evidence root `$HOME/scholarchain-data` (`--data-root DIR`; refused if relative or inside the repo). Markers `==> [STEP]`, `==> [OK]`, `==> [FAIL] x exit=N`, `==> [SKIP]`. Exit codes: 0 ok, 2 usage, 3 refused, 4 failed, 5 verification failed, 6 gates failed (check.sh); timeouts 124/142. Who ran each: infra-engineer ran syntax/lint only (not on the three guard-blocked files); execution by the human pending.
1. `scripts/check.sh [--data-root DIR]` — no env vars, no credentials. Gates: json-config, agent-constitution (validate-agents.sh --all), hook-syntax, sbt-check (scalafmt, Test/compile, tests), dataset-validation (`python3 -I datasets/tests/test_datasets.py`), shell-syntax, shell-lint, terraform fmt/init/validate per stack. Evidence check/<sha>/<stamp>/. Exit 0, 2, 3, 6.
2. `scripts/package.sh [--out DIR] [--platform linux/arm64|linux/amd64] [--skip-image]` — refuses dirty tree; `sbt packageJobs` and `sbt dockerLocal`; label check. Evidence package/<sha>/{jars/, SHA256SUMS, package.json, logs/}. Exit 0, 2, 3, 4, 5.
3. `scripts/plan.sh --env dev|staging|course [--stack runtime|storage] [--var-file P] [--accept-destroy ADDR]... [--out ABS] [--data-root DIR]` — runs infra plan.sh, adds account, Region, sha256, record with counts, IAM and stateful actions. Env AWS_PROFILE, AWS_REGION. Never applies. Exit 0, 2, 3, 4, 5.
4. `scripts/deploy.sh --env dev|staging --stage push|apply-command|roll|verify [--plan-file ABS --approved-plan-sha256 HEX] [--local-image N:T]` — refuses dirty tree; apply-command and roll require the approved checksum and a matching record; apply-command only PRINTS `TF_WORKSPACE=<env> terraform -chdir=<repo>/infra/terraform/runtime apply <plan>`. Records release JSON. Rollback: ECS circuit breaker or `infra/scripts/rollback/rollback.sh --env E --previous`. Not linted.
5. `scripts/smoke-test.sh --env dev|staging [--with-llm-query] [--question T] [--max-wait 10..600]` — infra smoke first; with key: 404 JOB_NOT_FOUND error path; with --with-llm-query (off by default, est. a few cents, budget <= USD 0.10): POST /v1/query async with Idempotency-Key, replay check, poll result, fetch evidence for first claim. Env SCHOLARCHAIN_SMOKE_API_KEY (header file mode 600), AWS_PROFILE. `--base-url` refused.
6. `scripts/run-bounded-pipeline.sh --env dev|staging [--mode plan|verify|submit] [--confirm-human-submit]` — default plan; records dataset snapshot, run IDs, execution input, output root. Submit human-only. Not linted.
7. `scripts/run-experiment.sh --manifest experiments/manifests/<id>.json [--mode check|run]` — approval block (approved, approved_by, approved_commit ancestor with identical manifest, clean tree, code unchanged since git_commit_under_test, dataset version match, committed executable, region + cost_approved for cloud). Records to ~/scholarchain-data/experiments/<id>/<stamp>/.
8. `scripts/archive-evidence.sh [--commit SHA] [--out DIR] [--with-cloudwatch --env dev|staging [--hours 1..336]] [--upload-s3 s3://bucket/prefix]` — redacted copy into evidence/<sha>/ with MANIFEST.json and SHA256SUMS; CloudWatch and S3 only with flags. Redaction of ARNs, access key IDs, pre-signed URL secrets, 12-digit account IDs, IPv4, IPv6 (known over-redaction: four-part version numbers, `std::cout`).
9. `scripts/cleanup.sh --env dev|staging|course [--mode list|plan-destroy] [--confirm-course-cleanup] [--var-file P]` — refuses storage/neptune-burst/s3:///vector arguments; after plan-destroy refuses if the plan deletes any data resource; otherwise prints the destroy-plan apply command for the human. Never destroys. Not linted.
