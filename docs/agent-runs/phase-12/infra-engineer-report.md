STATUS: COMPLETE
  OWNER: infra-engineer
  WORK ORDER: Phase 12, the ScholarChain runtime AWS infrastructure and operational scripts, in seven passes:
    - Pass 1, the initial build: a new root stack `infra/terraform/runtime`, one additive storage-stack change (loader gains `s3vectors:ListVectors`), the env tfvars examples, and six scripts (plan.sh, deploy.sh, smoke-test.sh, rollback.sh, cleanup.sh, run-bounded-pipeline.sh).
    - Pass 2, review repair cycle 1: code-reviewer findings S1 to S4, nits N1 to N9, and unverified risks (a), (b) and (e).
    - Pass 3, review repair cycle 2: code-reviewer findings F1 to F9, plus the human's decisions on edge auth, Neptune approved for the live window, EMR deferred, the single-task ECS invariant, and F2 deferred to Phase 15.
    - Pass 4, Checkov follow-up: QueryAudit PITR, opt-in Container Insights and VPC flow logs, resource-scoped inline skips, and a README "Security scan" section.
    - Pass 5: the CKV_AWS_394 skip and the human's measured 339 / 1 / 18 Checkov result recorded in the README.
    - Pass 6, final repair cycle: SNS alarm-topic delivery (F2), deploy.sh provenance check (F4), README plan counts, stale fence comments, rollback.sh empty PRIMARY, the ecs.tf image_tag message, and README open items.
    - Pass 7: the human's measured 338 / 0 / 20 Checkov result recorded in the README.
    Constraints held in every pass, as reported: no `terraform plan`, no apply, no Terraform state read, no AWS call, no change to any Phase 7/8 storage resource beyond the in-place loader policy update, nothing written under `.claude/`, `.gitignore` not edited.
  FILES CREATED:
    - infra/terraform/runtime/versions.tf, providers.tf, variables.tf, network.tf, security_groups.tf, data_stores.tf, iam.tf, ecs.tf, ingress.tf, neptune.tf, emr.tf, pipeline.tf, monitoring.tf, outputs.tf
    - infra/terraform/runtime/kms.tf, added in pass 2: dedicated EMR disk CMK and alias, gated by `enable_emr`
    - infra/terraform/runtime/flow_logs.tf, added in pass 4: opt-in VPC flow logs, gated by `enable_flow_logs`
    - infra/terraform/runtime/.terraform.lock.hcl, a byte-identical copy of the storage stack's lock, aws provider 6.73.0
    - infra/terraform/runtime/README.md
    - infra/terraform/runtime/env/dev.tfvars.example, staging.tfvars.example, course.tfvars.example
    - infra/terraform/runtime/files/emr-bootstrap.sh
    - infra/scripts/deploy/plan.sh
    - infra/scripts/deploy/deploy.sh
    - infra/scripts/smoke/smoke-test.sh
    - infra/scripts/rollback/rollback.sh
    - infra/scripts/cleanup/cleanup.sh
    - infra/scripts/pipeline/run-bounded-pipeline.sh
  FILES MODIFIED:
    - infra/terraform/storage/iam.tf: adds `s3vectors:ListVectors` to the loader role's existing inline policy, an in-place update with no rename or replacement
    - infra/scripts/cleanup/storage-teardown-checklist.md: precondition to remove the runtime stacks before the storage stack
    - infra/scripts/pipeline/emr-hadoop-smoke.sh, a mode-gated script: S3 SHA-256 checksum integrity in pass 3, and one `# shellcheck disable=SC2129` comment line in pass 4. Modes, the `plan` default and the submit refusal are unchanged, as reported.
  COMMANDS RUN:
    - Pass 1:
      - `terraform -chdir=infra/terraform/runtime init -backend=false -input=false`: exit 0, run twice. The resulting lock differed from storage's by one h1 hash; it was replaced with a copy of storage's lock, `diff -q` exit 0.
      - `terraform -chdir=infra/terraform/runtime providers schema -json`: exit 1, "Backend initialization required". Re-run in a scratch config under the session scratchpad: init 0, schema 0. It confirmed aws_s3vectors_index, aws_apigatewayv2_vpc_link, aws_service_discovery_*, aws_emr_* and aws_sfn_state_machine exist in 6.73.0.
      - `terraform -chdir=infra/terraform/runtime fmt -recursive`: exit 0.
      - `terraform fmt -check -recursive infra/terraform`: exit 0. `terraform -chdir=infra/terraform/runtime validate`: exit 0. Storage fmt-check and validate: exit 0.
      - `bash -n`, one script per call, on the six scripts and emr-bootstrap.sh: exit 0 each.
      - `shellcheck -x`: exit 0 on plan.sh, deploy.sh, rollback.sh, run-bounded-pipeline.sh and emr-bootstrap.sh. smoke-test.sh and cleanup.sh first exited 1 on SC2016, then exit 0 after disable comments with a reason.
      - `chmod 755` on the 7 scripts in split calls: exit 0.
      - Refused by hooks, with no effect: a `for` loop, `python3 -c`, `git check-ignore`, `sed -i`, a combined 6-script `bash -n` and a 7-file `chmod` (guard "too-slow-to-check"; re-run one at a time).
      - aws-docs MCP pages read: http-api-develop-integrations-private.html, apigateway-vpc-links-v2.html, AmazonECS service-discovery.html, emr-master-core-task-nodes.html.
    - Pass 2: runtime `fmt -recursive` exit 0; `fmt -check -recursive infra/terraform` exit 0, twice; runtime validate exit 0, twice; storage validate exit 0; `bash -n` and `shellcheck -x` on deploy.sh and rollback.sh exit 0. One heredoc append was refused by the fence and had no effect. aws-docs pages read: emr-encryption-enable.html, the ECS IAM condition-keys page, the Neptune bulk-load IAM trust page.
    - Pass 3: runtime `fmt -recursive` exit 0, twice; `fmt -check` exit 0; runtime and storage validate exit 0; `bash -n` exit 0 on emr-hadoop-smoke.sh, deploy.sh and rollback.sh; `shellcheck -x` exit 0 on deploy.sh and rollback.sh and exit 1 on emr-hadoop-smoke.sh for SC2129 at line 705, which `git show HEAD:... | shellcheck` showed was already present in the committed file at line 688. aws-docs pages read: emr-man-sec-groups.html, emr-spark-s3-optimized-committer.html.
    - Pass 4: `checkov -d infra/terraform/runtime --quiet --compact` exit 127, "command not found: checkov"; runtime `fmt -recursive` exit 0; `fmt -check` exit 0, twice; runtime and storage validate exit 0; `shellcheck -x` exit 0 on all 8 scripts, including emr-hadoop-smoke.sh after the SC2129 comment; `bash -n` emr-hadoop-smoke.sh exit 0; `find` listed exactly those 8 scripts; `grep -rn "checkov:skip"` listed the inline skips.
    - Pass 5: `terraform fmt -check -recursive infra/terraform` exit 0; runtime and storage `validate -no-color` exit 0; `grep -n "CKV_AWS_394" infra/terraform/runtime/providers.tf` found line 15.
    - Pass 6, all from the repository root: `fmt -check -recursive infra/terraform` exit 3 on the first run, from ecs.tf alignment after a comment, fixed by hand, rerun exit 0; `fmt -check -diff` on ecs.tf exit 3, diagnostic before the fix; runtime and storage validate exit 0; `bash -n` and `shellcheck -x` exit 0 on deploy.sh, rollback.sh and run-bounded-pipeline.sh; jq checks of the new expressions on sample JSON exit 0; aws-docs read of sns-key-management.html.
    - Pass 7: `terraform fmt -check -recursive infra/terraform` exit 0.
  TEST RESULTS: N/A. No sbt source or application code was changed by infra-engineer, and no script was run against AWS or Docker. No `terraform plan` was run by infra-engineer in any pass.
  VALIDATION RESULTS:
    - Final tree, as last reported: `terraform fmt -check -recursive infra/terraform` exit 0; runtime validate exit 0; storage validate exit 0; `bash -n` exit 0 and `shellcheck -x` exit 0 on all 8 shell scripts.
    - Checkov, run by the human outside Claude Code, not by infra-engineer, because Checkov is not on the agent's PATH:
      - before pass 4: 325 passed, 15 failed, 0 skipped;
      - after pass 4: 339 passed, 1 failed (CKV_AWS_394), 18 skipped;
      - final, after the CKV_AWS_394 and CKV_AWS_26 skips: 338 passed, 0 failed, 20 skipped, total 358, recorded in the README as MEASURED.
      - The intermediate "339 / 0 / 19" after pass 5 was expected only and was never measured.
    - tflint, tfsec and trivy: not run, not installed.
    - Expected plan counts are derived from source, not from a real plan. README table, final form:
      | Transition | Add | Change | Destroy |
      | --- | --- | --- | --- |
      | A. empty to all defaults | 48 | 0 | 0 |
      | B. empty to dev.tfvars.example | 52 | 0 | 0 |
      | C. empty to every gate on, including flow logs | 141 | 0 | 0 |
      | D. B to every gate on | 89 | 2 | 0 |
      | E. D to gates off, keeping image_tag and the EMR bucket | 0 | 2 | 80 |
      | F. D to literally back to the dev example | 0 | 2 | 89 |
      | G. B to the approved live window: NAT, service, ingress, Neptune, image_tag | 34 | 1 | 0 |
      | H. G to off, image_tag kept | 0 | 1 | 33 |
      | I. G to off, image_tag removed | 0 | 1 | 34 |
      - The change in G to I is `aws_iam_role_policy.ecs_task`. D to F add `aws_ecs_cluster.this` (containerInsights).
      - Storage stack: 0 add, 1 in-place change (`aws_iam_role_policy.loader`), 0 destroy.
      - Stateful replacements: 0 in every transition. The only replacement is the task definition when `image_tag` changes; `skip_destroy` keeps the old revision ACTIVE.
      - plan.sh needs `--accept-destroy` for the Neptune cluster and instance in E, F, H and I, for `aws_kms_key.emr[0]` in E and F, and for `aws_s3_bucket.emr[0]` in F.
      - On an existing stack, pass 6's SNS change adds 1 in-place change to the next plan.
  ASSUMPTIONS:
    - Region us-east-2, matching the existing stacks. Prices are us-east-1 list prices recalled at authoring time, believed equal in us-east-2: UNVERIFIED.
    - QueryAudit key attributes are strings, as in every storage table.
    - ECR pull and push from a KMS-encrypted repo need no kms permission on the execution or deploy role, because ECR uses grants: not verified live.
    - The runtime image contains no curl or wget, so the task has no container health check.
    - The placeholder Neptune host `neptune-disabled.invalid` passes core's `AwsNames.isHostName`: not run in a test.
    - `ecs:task-definition` and `ecs:enable-execute-command` are condition keys of `ecs:UpdateService` and are present when the CLI passes `--task-definition` and `--disable-execute-command`: UNVERIFIED live.
    - The Spot and Fleet service-linked roles need key access for encrypted Spot EBS; the bucket name `al2023-repos-<region>-de612dc2` is correct for EMR 7 nodes: both UNVERIFIED, listed for the first EMR run.
    - S3 returns a full-object `ChecksumSHA256` for a single-part put uploaded with `--checksum-algorithm SHA256`, and `head-object --checksum-mode ENABLED` returns it. openssl is present on the human's machine, required in submit mode only.
    - The SNS topic encryption Checkov ID is CKV_AWS_26: confirmed by the human's measured run.
    - The cross-variable image_tag validation's error path was not exercised, because that needs a plan.
  RISKS:
    - No real plan was run by any agent. The counts above are expected, not measured.
    - Costs are recalled list prices with no pricing tool available: UNVERIFIED. All defaults cost about $0/hr apart from the three secrets, about $1.20 per month. A live window of NAT, service and ingress is about $0.09/hr, about $2.15/day. Neptune db.t4g.medium adds about $0.08 to $0.10/hr, the least certain number. EMR base is about $0.48/hr, about $11.5/day, and is deferred. The EMR CMK is about $1 per month while EMR is on. Container Insights and flow logs are opt-in, estimated at a few USD per month and about $0.50 per GB ingested.
    - Security-relevant and awaiting human approval: every IAM role and policy, the EMR disk KMS key policy, the EMR bucket policy Deny, the S3 gateway endpoint policy, the security groups including the 9443 EMR rules, the public API Gateway endpoint, the flow-log IAM role, and the alarm SNS topic now unencrypted at rest.
    - Edge auth is the service's shared `X-API-Key` plus API Gateway throttling, recorded in the README as an ACCEPTED RISK by human decision.
    - The deploy role's UpdateService can still change desiredCount, deploymentConfiguration and networkConfiguration; recorded in the README as an accepted residual (F4), with deploy.sh and rollback.sh asserting desired=1, maximumPercent=100 and running=1.
    - EMR auto-termination leaves Terraform state stale; set `enable_emr=false` after a run.
    - First-EMR-run unknowns, listed in the README: the Spot and Fleet service-linked roles, the AL2023 bucket name, a possible duplicate-rule race with EMR's own 8443 rules, and F2 (whether the node role needs `s3:DeleteObject` on `pipeline/<env>/*`), labelled Phase 15.
  MANUAL ACTION REQUIRED:
    - Review every IAM, KMS, bucket-policy, security-group and ingress statement, and AmazonEMRServicePolicy_v2, and approve the unencrypted alarm topic.
    - Run the real plans with plan.sh and compare them with the README table: storage expected 0 / 1 / 0, dev runtime expected 52 / 0 / 0, live window expected +34 / 1 / 0.
    - Set the three secret values (`scholarchain/<env>/llm-api-key`, `service-api-key`, `embedding-api-key`) outside Terraform and Claude Code.
    - Set provider-side spend caps on the LLM and embedding accounts, and activate the Project, Environment and CostCenter cost-allocation tags.
    - Approve cost before setting `enable_neptune` or `enable_emr`.
    - At project end: course `cleanup_mode=true`, then `cleanup.sh --env course --mode plan-destroy --confirm-course-cleanup`, then remove the runtime environments before following storage-teardown-checklist.md.
  BLOCKED-ON OWNER: none. Passes 1 to 5 reported BLOCKED-ON factory-engineer for the `mode_gated_scripts` entry for `infra/scripts/pipeline/run-bounded-pipeline.sh`. factory-engineer drafted it, and pass 6 reported BLOCKED-ON none. The entry is part of the constitutional diff awaiting human ratification.
  BLOCKED-ON EVIDENCE: N/A. Pass 6 confirmed the entry at agent-policy.json lines 23-26 and hadoop-engineer's bash_allow at line 62.
  NEXT GATE: Human review of the Phase 12 diff, then a human-run plan per stack compared with the expected counts, then a human apply of the reviewed plans.

## 1. Scope

Done:
- The runtime root stack. Existing Phase 7/8 resources are referenced by name and ARN through variables, never managed. There is no `terraform_remote_state` and no `moved`, `import` or `removed` block.
- The storage-stack ListVectors change.
- The six operational scripts and the README.
- The env tfvars examples. One local state per environment through workspaces; a precondition on `aws_vpc.this` refuses a plan when the workspace name differs from `environment`.

Declined or routed:
- The fence entry for `run-bounded-pipeline.sh`: factory-engineer.
- The EMR Spark entry point: spark-engineer. `SPARK_MAIN_CLASS` is empty, so submit is refused in code.
- CloudWatch metrics for LLM usage and errors and S3 Vectors client errors: service-engineer and rag-engineer. No metric names were invented.
- Build follow-up: build-engineer. `sbt dockerLocal` built for the host architecture only. This became build-engineer's Phase 12 task.
- `.gitignore`: no change needed. `*.tfvars` is ignored and `!*.tfvars.example` keeps the examples tracked.

## 2. Design as built

- **Cost gates.** Every costly resource is behind a variable that defaults to false: `enable_nat`, `enable_interface_endpoints`, `enable_service`, `enable_ingress`, `enable_neptune`, `enable_emr`, `create_emr_bucket`, `enable_pipeline_orchestration`, `create_dashboard`, `enable_container_insights` and `enable_flow_logs`. There is no OpenSearch resource, and the task sets `SCHOLARCHAIN_OPENSEARCH_ENABLED=false`.
- **Ingress.** API Gateway HTTP API with a VPC link to Cloud Map SRV records, no load balancer. Stage throttling 5 rps, burst 10. `POST /v1/query` at 1 rps, burst 3. `/healthz` and `/readyz` have explicit routes at the stage default. Count, 4xx, 5xx and latency alarms. The access log records `sourceIp`.
- **Egress.** NAT, single AZ, gated. S3 and DynamoDB gateway endpoints always on; interface endpoints gated.
- **One service.** One ECS service, `desired_count = 1`, `deployment_minimum_healthy_percent = 0`, `deployment_maximum_percent = 100` (ecs.tf:173-175), no autoscaling, Exec off. `task_definition = one(aws_ecs_task_definition.services[*].arn)`.
- **Secrets.** Three empty Secrets Manager secrets, with no `aws_secretsmanager_secret_version`. The human sets the values. The task role reads three secrets, not two: the code also reads the Voyage embedding key.
- **Phases 9 to 11 additions.** QueryAudit table with PutItem and GetItem only for the task role and PITR always on; snapshot-prefix read on `semantic-context/*`; LLM-key and API-key secrets; `s3vectors:ListVectors` for the loader; a read-only live-test role; an empty A5 test index granted only to the storage integration-test role through a new, uniquely named inline policy.
- **Encryption.** The storage CMK, by ARN, for QueryAudit, the secrets, ECR, the EMR bucket and Neptune, with kms:ViaService on every grant. A dedicated EMR CMK for local disk and EBS. Log groups use AWS-owned encryption and SQS uses SSE-SQS. The alarm SNS topic is unencrypted, because CloudWatch alarms cannot publish to a topic encrypted with `aws/sns`.
- **EMR bucket integrity.** The node role writes only `logs/*`, `smoke/<env>/hadoop/*` and `pipeline/<env>/*`, and deletes only in `smoke/<env>/hadoop/*`. A bucket-policy Deny on `bootstrap/*`, `jars/*`, `smoke/*/artifacts/*`, `smoke/*/manifests/*`, `smoke/*/inputs/*` and `smoke/allowlisted-inputs/*` covers PutObject, DeleteObject and DeleteObjectVersion for the node role.
- **Scripts.** All use `set -euo pipefail`, take `--env`, print `==> STEP <name>` markers, take no interactive input, and write evidence outside the repo.
  - plan.sh refuses a dirty tree, tees full plan output to the terminal and to `<plan>.tfplan.log`, summarises add, change, destroy and replace counts with SECURITY and STATEFUL-DESTROY lines, and exits 4 on a stateful destroy unless the exact address is named with `--accept-destroy`.
  - deploy.sh, phases push, roll and verify: refuses a dirty tree; tags by the full Git SHA; the default local image is `scholarchain-scholarchain-services:<HEAD SHA>`; a `provenance-check` step requires `org.opencontainers.image.revision` to equal HEAD and `scholarchain.git.dirty` to be `false`, and fails with exit 3 before any tag or push; the retag uses the checked image ID; it checks architecture, scan-on-push and CRITICAL findings; roll refuses unless the Terraform-defined `image_tag` equals HEAD and passes `--disable-execute-command`; verify checks the primary revision, desired=1, running=1, maximumPercent=100 and the running digest.
  - smoke-test.sh: unauthenticated `/healthz` 200, `/readyz` 200, missing or wrong key 401, https only; authenticated checks only when a human sets `SCHOLARCHAIN_SMOKE_API_KEY`, passed through a mode-600 header file and never printed.
  - rollback.sh: `--previous` or `--to-revision N` within ACTIVE revisions of exactly the same family; refuses an empty PRIMARY with up to 10 service events and exit 3; refuses non-numeric revisions; verifies desired=1, maximumPercent=100, running=1 and the digest.
  - cleanup.sh: human-only, since no agent has `cleanup/` in its allowlist. The default `--mode list` is a read-only inventory. `--mode plan-destroy` needs the course env, `--confirm-course-cleanup` and `cleanup_mode=true`, and only saves a destroy plan for human review.
  - run-bounded-pipeline.sh: `--mode` defaults to `plan`; plan and verify are read-only; submit is refused in code (`SUBMIT_ENABLED=false`) and is human-only in the fence.

## 3. Review findings handled

| Finding | Raised by | Outcome reported by infra-engineer |
| --- | --- | --- |
| S1 edge auth and spend | review 1 | Route throttling, validation bounds, Count and 4xx alarms, sourceIp in the access log. No edge authorizer; the human accepted API key plus throttling as a recorded risk. |
| S2 deploy UpdateService scope | review 1 | Fixed: ArnLike task-definition family and Bool enable-execute-command=false conditions; scripts pass `--disable-execute-command`; rollback family check. Live evaluation UNVERIFIED. |
| S3 EMR node writes to bootstrap | review 1 | Fixed: PutObject narrowed and bucket Deny on bootstrap/ and jars/. Extended in pass 3 for F1. |
| S4 storage CMK without ViaService | review 1 | Fixed: dedicated EMR CMK in kms.tf. |
| N1 Neptune bulk-load trust conditions | review 1 | Skipped: AWS docs show no conditions. Re-raised as review 2 F7 and review 3 U3; recorded in README "Open items (UNVERIFIED)". |
| N2 states and EMR trust SourceArn | review 1 | Fixed. |
| N3 S3 endpoint aws:ResourceAccount | review 1 | Fixed, with AWS-owned EMR buckets added read-only. |
| N4 principal-ARN regex | review 1 | Fixed: pinned to `var.aws_account_id`. |
| N5 DescribeOwnCluster Project tag | review 1 | Fixed. |
| N6 sourceIp in access log | review 1 | Fixed. |
| N7 EMR in-transit encryption | review 1 | Fixed as a README accepted risk. |
| N8 fixed final snapshot identifier | review 1 | Fixed: plantimestamp suffix with ignore_changes. |
| N9 public /readyz | review 1 | Skipped: no mock integration on HTTP APIs; a Phase 10 decision; recorded in the README. |
| (a) EMR SG egress | review 1 | Fixed: gated egress rules. |
| (b) EBS encryption KMS for EMR service role | review 1 | Fixed through the EMR CMK key policy, including the Spot service-linked role. |
| (e) endpoints SG from EMR | review 1 | Fixed: gated ingress rules. |
| F1 smoke jar overwritable | review 2 | Fixed, option (b): bucket Deny on smoke artifacts, manifests and inputs; node writes narrowed to `smoke/<env>/hadoop/*`; S3 SHA-256 checksum in emr-hadoop-smoke.sh. |
| F2 Hadoop committer deletes | review 2 | Deferred to Phase 15 by human decision; README open item. |
| F3a cluster ordering | review 2 | Fixed: depends_on for the egress rules and the EMR key. |
| F3b 9443 and duplicate 8443 rules | review 2 | 9443 rules added; duplicate-rule race listed for the first EMR run. |
| F4 deploy role residual | review 2 | Accepted residual in the README; verify asserts maximumPercent=100; rollback asserts desired, maximumPercent and running. |
| F6 dev example EMR bucket gate | review 2 | Fixed: `create_emr_bucket = false` explicit in all three examples. |
| F7 Neptune trust conditions | review 2 | Skipped, same reason as N1. |
| F8 alarm gaps | review 2 | Fixed: ecs_memory ok_actions; threshold validation [1, 100000]. |
| F9 Spot SLR and AWS-owned buckets | review 2 | Signed reads of AWS-owned buckets fixed; Spot and Fleet SLRs both listed; first-EMR-run check. |
| F2 alarm delivery | review 3 | Fixed: topic unencrypted with CKV_AWS_26 skip and a cited comment. |
| F4 deploy SHA traceability | review 3 | Fixed: provenance-check step, default SHA image, retag by image ID. |
| F6 README change counts | review 3 | Fixed: D, E and F show 2 changes. |
| F7 stale fence comments | review 3 | Fixed in pipeline.tf and run-bounded-pipeline.sh, comment only. |
| F9 rollback empty PRIMARY | review 3 | Fixed. |
| F10 precondition message unreachable | review 3 | Fixed: `one()` plus an image_tag validation. |
| U3, U4, U5 | review 3 | Recorded in README "Open items (UNVERIFIED)". |

Findings from review 2 not addressed in infra-engineer's reports: F5, query-route throttle bypass through route-key variants. Findings from review 4 left open by the last-round ruling: N3, N4, N5.

## 4. Checkov inline skips

20 resource-scoped skips, each with a reason in the README:
- CKV_AWS_338 and CKV_AWS_158 on four log groups: service, api_access, pipeline, flow_logs.
- CKV_AWS_309 on route.default and route.throttled.
- CKV_AWS_283 on the s3_endpoint, dynamodb_endpoint and emr_key policy documents. The emr_key reason is infra-engineer's own and was flagged for review.
- CKV2_AWS_57 on the secrets.
- CKV_AWS_144, CKV_AWS_18 and CKV2_AWS_62 on the EMR bucket.
- CKV_AWS_65 on the ECS cluster.
- CKV_AWS_394 on the availability-zone data source.
- CKV_AWS_26 on the alarm SNS topic.

Changes made instead of skips: QueryAudit PITR always on; opt-in Container Insights; opt-in VPC flow logs with a scoped delivery role.

## 5. Evidence paths

- infra/terraform/runtime/README.md: plan-count table A to I, Accepted risks, Security scan, Check on the first EMR run, Open items (UNVERIFIED).
- No plan file was produced by infra-engineer. plan.sh writes saved plans to `infra/terraform/<stack>/<env>-<sha12>.tfplan`.
