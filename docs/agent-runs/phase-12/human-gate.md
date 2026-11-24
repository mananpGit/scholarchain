# Phase 12

Decision: ACCEPTED

Accepted commit: 8bf397dcc4943656a260c95a2367b7a1388bb3a8

## Overview
Phase 12 created the AWS infrastructure as code (a new runtime Terraform stack, plus the plan, deploy,
smoke, rollback, pipeline and cleanup scripts) and the Docker packaging, so that the deployment phase
can be planned and applied under human review. Nothing was applied now. I reviewed the final constitutional
diff (r7) and ratified it, including am-4 (a human runs every terraform plan), the no-cd rule, and the
hadoop-engineer plan/verify widening on run-bounded-pipeline.sh (submit stays human-only).

## Criteria
1. No unexplained destroy or replacement of stateful resources: PASS. Storage plan 0 / 1 / 0, runtime
   plan 52 / 0 / 0, no destroys or replaces.
2. IAM scoped to actual resources and actions: PASS. Only wildcards are ecr:GetAuthorizationToken and
   read-only ECS lookups, which AWS cannot scope to a resource.
3. Buckets and databases not public: PASS. No public policy in either plan.
4. Default capacity bounded: PASS. All costly resources are off by default. The throttle finding is open
   (item 1).
5. Secrets not in source or plan output: PASS. Secrets are created empty; leak scans clean.
6. Human reviews and signs the plan before any apply: PASS. I ran and reviewed both plans. Nothing was applied.
7. Code reviewer approves the infrastructure diff: PASS. APPROVE on review 4, after three REQUEST_CHANGES
   rounds with no blockers. See code-reviewer-report.md.

## Results
- `sbt -Dsbt.server.autostart=false -batch check`: exit 0, 2,487 tests, 0 failed, 0 errors (LOCAL).
- `terraform fmt -check -recursive` clean; `terraform validate` valid (runtime stack).
- Checkov: 338 passed, 0 failed, 20 skipped (each skip inline with a reason). shellcheck clean on 8 scripts.
- `.claude/hooks/validate-agents.sh --all`: PASS, 31 warnings (all documented limits).
- Storage plan (REAL-AWS, read-only, human-run, not applied): 0 / 1 / 0, sha256
  69f3e8c0e7754bece16c50ea63cf4d2be910765201fc8d7269b0b80073288b48.
- Runtime dev plan (REAL-AWS, read-only, human-run, not applied): 52 / 0 / 0, sha256
  83e2572e519dafa737c0f3d3b06c563244828b74c94c25d454aabe8eecf12d73.
- Docker: `sbt dockerLocal` built the image for linux/arm64; revision label matches the accepted commit and
  the tree was not dirty (not pushed).

## Human decisions
- Approved: the IAM roles and policies, the storage KMS reference, the VPC endpoint policies, security
  groups and ingress design, and the unencrypted alarm topic (CKV_AWS_26 skip).
- am-4: a human runs every terraform plan. infra-engineer does not run plan mode of its own pipeline script.
- Accepted risks: API-key-only edge auth with throttling; two inline policies on storage-owned roles;
  the smoke-test fake key flagged by gitleaks (false positive).

## Open items
1. Query-route throttle can be bypassed through route-name variants. Fix in Phase 13, before the live window.
2. Image provenance check is skipped when the SHA tag already exists in ECR (deploy.sh). Fix in Phase 13.
3. Nits: image_tag precondition redundant; rollback.sh jq message; broad base/url pattern.
4. Fence documented limits: symlinks, -plugin-dir and planted providers, $[TF_X=1], T\F_X= misparse,
   brace and variable option-hiding, guard alone missing backslash-newline, three older probes
   (validate-agents.sh 713, 715, 849), infra-engineer.md:20 still says to run from inside
   infra/terraform/ (refused, so it fails closed).
5. Carried over: Neptune and flow-logs trust conditions, stepfunctions test-state, terraform output inside
   scripts, plain curl for deploy-engineer and incident-responder, Phase 15 EMR first-run checks.
6. Missing LLM-usage and S3 Vectors error metrics; no Spark entry point yet for EMR (Phase 15).
7. Not done: apply, live-window plan, Neptune load, runbook section B (Phase 14).
8. Carry-overs from earlier phases: Phase 9 F1/F4, Phase 11 NEW-06 and NEW-07.
