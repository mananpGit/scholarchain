# ScholarChain runtime stack (`infra/terraform/runtime`)

Owner: infra-engineer. Every apply is run by a human outside Claude Code, against a saved plan
the human reviewed. No agent applies, destroys, imports or edits state.

## What it contains

| Always created (about USD 0/hour) | Gated, default `false` (costs money while on) |
| --- | --- |
| VPC in 2 AZs: public, private-app and private-data subnets, route tables, IGW | `enable_nat`: NAT gateway and Elastic IP |
| S3 and DynamoDB gateway endpoints (free) | `enable_interface_endpoints`: Secrets Manager, ECR api/dkr, Logs endpoints |
| Security groups chained VPC link -> service -> Neptune | `enable_service`: the single ECS Fargate service (desired_count 1) |
| ECR repository (immutable tags, scan on push, KMS) | `enable_ingress`: API Gateway HTTP API, VPC link, Cloud Map |
| ECS cluster, task definition (only when `image_tag` is set) | `enable_neptune`: runtime Neptune cluster and bulk-load role |
| QueryAudit table (on-demand), three empty secrets | `enable_emr`: EMR cluster, security configuration, Spot task fleet, managed scaling |
| `create_emr_bucket` (default false): EMR work bucket, storage only, kept when EMR is off | |
| IAM roles: execution, task, deploy, live-test read-only | `enable_pipeline_orchestration`: Step Functions, SQS + DLQ |
| A5 test vector index (empty), service log group, alarm SNS topic | `create_dashboard`: CloudWatch dashboard |

It references the storage stack by name and ARN only (variables). It never reads that stack's
state and has no `moved`, `import` or `removed` blocks.

## State

Local state, one per environment, through workspaces. A precondition refuses a plan whose
workspace differs from `environment`.

```
terraform -chdir=infra/terraform/runtime init
terraform -chdir=infra/terraform/runtime workspace new dev      # once per environment
TF_WORKSPACE=dev terraform -chdir=infra/terraform/runtime plan -var-file=env/dev.tfvars -out=dev.tfplan
```

The remote-state design (S3 backend with native locking) is documented in `versions.tf` and is
not enabled.

## Secrets

Terraform creates only the secret containers (`<project>/<env>/llm-api-key`,
`service-api-key`, `embedding-api-key`). It never creates a secret version. The human sets each
value outside Terraform and outside Claude Code, for example in the console, so no value reaches
shell history, plans, or state.

## Human decisions (Phase 12)

1. **Edge authentication: ACCEPTED RISK.** The course deployment authenticates only with the
   service's shared `X-API-Key` (checked by the service on every `/v1` route and `/metrics`),
   with API Gateway in front for TLS and throttling. API Gateway itself does not authenticate.
   - Alternatives considered and not taken:
     - a Lambda REQUEST authorizer checking `X-API-Key` against Secrets Manager (a Lambda,
       a secret read per uncached call, more to deploy);
     - a Cognito JWT authorizer (a user pool and a different client contract);
     - IAM SigV4 authorization (every client needs AWS credentials).
     - A REST API with usage plans and API keys would need an NLB behind its VPC link (hourly
       cost).
   - Mitigations:
     - route throttling: `$default` carries `POST /v1/query` (the only handler that spends model
       budget) and every route-key variant of it at the query limits, and only the read-only GET
       routes are explicit, at the higher general limits (Phase 13 fix for review 2 F5; design
       note in `ingress.tf`). Each throttle is one token bucket shared by all clients of that
       route, not a per-client limit. This caps model spend but not query availability (see
       the residual risk under "Accepted risks");
     - the `api-request-spike` (Count) and `api-4xx-spike` alarms, plus the 5xx and latency
       alarms;
     - spend caps on the LLM and embedding provider accounts, set by the human at the providers;
     - the key lives only in Secrets Manager, rotates by replacing the secret value, and the
       service refreshes it every 5 minutes.
2. **Neptune: APPROVED for the live window** (`enable_neptune = true` only during it).
   **EMR: DEFERRED.** `enable_emr` and `create_emr_bucket` stay `false`; the EMR definitions
   remain reviewed but unapplied. No gate is on by default.

## Accepted risks

- **Single-task invariant (human decision).** The service runs exactly one task and never two
  at once: `desired_count = 1`, `deployment_maximum_percent = 100`,
  `deployment_minimum_healthy_percent = 0` (`ecs.tf`, `aws_ecs_service.services`), with no
  autoscaling. It holds its job registry, idempotency store, evidence index, circuit breakers and
  snapshot in memory, so a second task would answer from different state. The cost is a short
  outage on each deploy and rollback, which is accepted.
- **UpdateService residual (review F4).** The deploy role can call `ecs:UpdateService` only to a
  revision of this service's own family, and never with ECS Exec. But no IAM condition key
  covers `desiredCount`, `deploymentConfiguration` (`maximumPercent`) or
  `networkConfiguration`, so a holder of the deploy role could scale past 1, allow two tasks at
  once, or change subnets and security groups. Neither `deploy.sh` nor `rollback.sh` sends those
  fields. Both refuse to report success unless desiredCount = 1, runningCount = 1 and
  maximumPercent = 100. The next Terraform plan shows any network drift.
- EMR in-transit encryption is off (`EnableInTransitEncryption = false` in the security
  configuration). It needs a TLS certificate bundle in S3 and a certificate provider, which the
  course scope does not have. Traffic between nodes stays inside the private app subnets, at
  rest data is encrypted (S3 with the storage CMK through S3, local disks and EBS with the
  dedicated EMR CMK). Revisit before any non-course data runs on EMR.
- API Gateway to the task is plain HTTP inside the private app subnets (VPC link ENIs to the
  task); the public side is HTTPS only.
- `/healthz` and `/readyz` stay public and unauthenticated at the edge (Phase 10 decision);
  `infra/scripts/smoke/smoke-test.sh` checks both through the API. They are explicit routes at
  the general limits; `POST /v1/query` and anything else that falls to `$default` gets the
  lower query limits.
- **Query availability under a flood: RESIDUAL RISK, pending human acceptance (Phase 13).**
  API Gateway stage and route throttles are shared buckets per route across all clients, not
  per client, key or IP. Every request that matches no explicit route spends the same
  `$default` allowance as `POST /v1/query`: 404 scans, `HEAD`, `OPTIONS`, GET path variants
  (case, trailing slash) and unauthenticated requests, which API Gateway counts before the
  service checks `X-API-Key`. Anyone can therefore keep `$default` at 429 and keep legitimate
  queries throttled. The design bounds model spend, not availability. Per-client limits would
  need one of the authorizer or usage-plan alternatives listed under edge authentication.

## Check on the first EMR run (unverified without AWS)

EMR is deferred. Before it is first enabled, and on that first run, check these:

- **AWS-owned buckets.** Bootstrap needs every AWS-owned bucket it reads (`emr_aws_owned_bucket_objects` in
  `network.tf`: EMR repository, regional elasticmapreduce, appinfo, aws157 logs, AL2023
  repository). A 403 from S3 during bootstrap means one is missing from the endpoint policy and
  the node role. The AL2023 bucket name comes from AL2023 documentation, not EMR's.
- **Spot EBS key access.** Which service-linked role creates the encrypted EBS volumes of Spot task nodes is not
  confirmed (`kms.tf` lists `AWSServiceRoleForEC2Spot` and `AWSServiceRoleForEC2Fleet`). A
  Spot fleet that never provisions, with a KMS error, points here.
- **Duplicate 8443/9443 rules.** The EMR docs say EMR adds the 8443 ingress rules to custom managed groups. This
  stack also defines the 8443 egress and the 9443 rules, which EMR does not add for custom
  groups. If EMR also tries to add an identical rule, the duplicate is refused on EMR's side. The
  cluster depends on our rules so they exist first. Check that the cluster starts and that no
  `InvalidPermission.Duplicate` appears in its events.
- **F2: OPEN ITEM for Phase 15 (first live EMR run).** Does committing output under
  `pipeline/<env>/*` need `s3:DeleteObject` (FileOutputCommitter `_temporary/` cleanup)? The AWS
  docs consulted (EMR Release Guide, "Use the EMRFS S3-optimized committer") do not state the
  committer's IAM needs, so no grant was added. Today the node role has PutObject and
  DeleteObject on `smoke/<env>/hadoop/*`, and PutObject only on `pipeline/<env>/*`.
  - If the first run fails with `AccessDenied` on a delete under `pipeline/<env>/`, that is
    the evidence for a reviewed, prefix-scoped grant.
  - An `AccessDenied` on any other prefix is a finding, not a reason to widen the grant.

## Expected plan counts (derived from source, not from a real plan)

| Transition | Add | Change | Destroy |
| --- | --- | --- | --- |
| A. empty state -> all defaults (no principals) | 48 | 0 | 0 |
| B. empty state -> `dev.tfvars.example` (deploy and live-test principals) | 52 | 0 | 0 |
| C. empty state -> every gate on* | 147 | 0 | 0 |
| D. B -> every gate on* | 95 | 2 | 0 |
| E. D -> gates off, but `image_tag` and `create_emr_bucket = true` kept | 0 | 2 | 86 |
| F. D -> literally back to `dev.tfvars.example` | 0 | 2 | 95 |
| G. B -> approved live window (NAT, service, ingress, Neptune, `image_tag`) | 40 | 1 | 0 |
| H. G -> back off, `image_tag` kept | 0 | 1 | 39 |
| I. G -> back off, `image_tag` removed | 0 | 1 | 40 |

Phase 13 changed every row that turns ingress on or off by 6: the throttle fix (review 2 F5)
removed the explicit `POST /v1/query` route and added 7 read-only GET routes, so the ingress
gate now manages 10 routes instead of 4 (`aws_apigatewayv2_route.default` plus 9
`aws_apigatewayv2_route.throttled`). A and B are unchanged. Against a state that already holds
B, the Phase 13 source adds one in-place change, `aws_iam_role_policy.deploy` (it gains the
read-only `ecr:GetDownloadUrlForLayer`, review 4 N4).

\* "Every gate on" means all `enable_*` (including `enable_flow_logs`, which adds 4 resources,
and `enable_container_insights`, which only changes a cluster setting and so counts as an in-place
change when toggled on its own) and `create_dashboard` true, `create_emr_bucket` true,
`image_tag`, `generation_model_id` and `snapshot_manifest_key` set, principals as in
`dev.tfvars.example`, and no alarm e-mail subscriptions.

- D, E and F each have two in-place changes: `aws_iam_role_policy.ecs_task`, which gains and
  loses the Neptune read statements, and `aws_ecs_cluster.this`, whose `containerInsights`
  setting turns on with `enable_container_insights` and off again.
- G, H and I leave Container Insights off, so their one change is
  `aws_iam_role_policy.ecs_task`.
- E keeps 9 addresses: the task definition, plus the EMR bucket's 8 addresses (bucket,
  ownership controls, public access block, versioning, SSE configuration, lifecycle, bucket
  policy, bootstrap object).
- F and I remove the task definition from state only. `skip_destroy` leaves the revision
  registered in ECS.
- In F, the bucket removal fails if the bucket is not empty, because `force_destroy` is true
  only in `cleanup_mode`.
- plan.sh needs `--accept-destroy` for:
  - `aws_neptune_cluster.this[0]` and `aws_neptune_cluster_instance.primary[0]` (E, F, H, I);
  - `aws_kms_key.emr[0]` (E, F);
  - `aws_s3_bucket.emr[0]` (F).
- In dev and staging, `neptune_deletion_protection = false` must be applied first.
- Stateful replacements in every transition: 0. The only replacement is the task definition
  when `image_tag` changes.

## Security scan (Checkov)

| | |
| --- | --- |
| Scanner | Checkov, from the human's virtualenv `~/.venvs/checkov`. Version: not recorded |
| Command | `~/.venvs/checkov/bin/checkov -d infra/terraform/runtime --quiet --compact` |
| Who ran it | The human, outside Claude Code. `checkov` is not on the agent's PATH, so no agent run exists |
| Before (before the second review cycle) | 325 passed, 15 failed, 0 skipped |
| After the 18 skips below (measured by the human) | 339 passed, 1 failed (CKV_AWS_394), 18 skipped. Every skip matched a failing resource |
| After the CKV_AWS_394 skip | 339 passed, 0 failed, 19 skipped (expected; follows from the measured run above plus one skip on the one failing resource) |
| After the CKV_AWS_26 skip (alarm topic made unencrypted, review F2) | 338 passed, 0 failed, 20 skipped, total 358 (MEASURED, run by the human). CKV_AWS_26 moved from passed to skipped, so the passed count fell by one |

Changes made for the scan, instead of skips:
- **QueryAudit PITR** (CKV_AWS_28) is on in every environment (`data_stores.tf`, `point_in_time_recovery { enabled = true }`).
- **`data.aws_availability_zones.available`** already had `state = "available"` and the `opt-in-status = opt-in-not-required` filter (`providers.tf:14-21`). AZ IDs are pinned only through `availability_zone_ids`, which the VPC link V2 needs in us-east-1. Unchanged.
- **VPC flow logs** (CKV2_AWS_11): `aws_flow_log.vpc` to a bounded-retention log group, with a least-privilege delivery role. Gated by `enable_flow_logs`, default false (`flow_logs.tf`).
- **Container Insights** (CKV_AWS_65): `enable_container_insights`, default false (`ecs.tf`). It is still reported as skipped, because the default is off.

Inline skips (`#checkov:skip=<ID>:<reason>` on the resource):

| Check | Resource | Reason |
| --- | --- | --- |
| CKV_AWS_309 | `aws_apigatewayv2_route.default` | Accepted human decision on edge auth: the service enforces `X-API-Key`; API Gateway provides TLS and throttling |
| CKV_AWS_309 | `aws_apigatewayv2_route.throttled` | Same decision; these read-only GET routes exist for per-route throttling |
| CKV_AWS_283 | `data.aws_iam_policy_document.s3_endpoint` | Gateway endpoint policy. Any-principal statements are restricted by `aws:PrincipalAccount` and `aws:ResourceAccount`, or limited to read-only GetObject on named AWS-owned buckets |
| CKV_AWS_283 | `data.aws_iam_policy_document.dynamodb_endpoint` | Gateway endpoint policy, restricted by `aws:PrincipalAccount` and to this account's tables |
| CKV_AWS_283 | `data.aws_iam_policy_document.emr_key` | Any-principal statements are restricted by `aws:PrincipalArn` (two AWS service-linked roles) and `kms:CallerAccount`. Gated with EMR, which is deferred. This reason is infra-engineer's, not one of the human's listed reasons, so it needs review |
| CKV_AWS_338 | `aws_cloudwatch_log_group.service`, `.api_access`, `.pipeline`, `.flow_logs` | Short retention (`log_retention_days`, at most 30) for cost |
| CKV_AWS_158 | `aws_cloudwatch_log_group.service`, `.api_access`, `.pipeline`, `.flow_logs` | CloudWatch Logs default encryption at rest. The storage CMK's policy has no logs service statement, and changing it would be a storage-stack KMS change |
| CKV2_AWS_57 | `aws_secretsmanager_secret.this` | External API keys and the service key are set and rotated by hand |
| CKV_AWS_144 | `aws_s3_bucket.emr` | Gated (`create_emr_bucket = false`) and deferred; contents are rebuildable |
| CKV_AWS_18 | `aws_s3_bucket.emr` | Gated and deferred; access logging would need another bucket |
| CKV2_AWS_62 | `aws_s3_bucket.emr` | Gated and deferred; nothing consumes object events |
| CKV_AWS_65 | `aws_ecs_cluster.this` | Container Insights is opt-in (`enable_container_insights`, default false) for cost; alarms use the free AWS/ECS metrics |
| CKV_AWS_26 | `aws_sns_topic.alarms` | CloudWatch alarms cannot publish to the AWS-managed aws/sns key, and alarm payloads carry no secrets. The topic is unencrypted on purpose (SNS Developer Guide, "Enable compatibility between event sources from AWS services and encrypted topics"). Check ID confirmed by the human's measured run |
| CKV_AWS_394 | `data.aws_availability_zones.available` | Already filtered to available zones that need no opt-in (`state = "available"`, `opt-in-status = opt-in-not-required`). The stack takes the first two, or the pinned `availability_zone_ids`. Zone names are not hard-coded |

Each skip is on the exact resource that failed in the human's run. A new failure gets its own
exact skip or fix in a reviewed change, never a widened one.

## Open items (UNVERIFIED)

None of these was checked against AWS in this cycle (no AWS calls, no plan).

- **Neptune bulk-load trust policy** (`iam.tf`, trust for `rds.amazonaws.com`). It has no
  `aws:SourceAccount` or `aws:SourceArn` condition. Whether Neptune bulk load supports those
  conditions is unconfirmed, so none was added.
- **Flow-logs delivery role** (`flow_logs.tf`). Unverified on two points: whether its trust
  conditions (`aws:SourceAccount`, and `aws:SourceArn` on `vpc-flow-log/*`) are sufficient,
  and whether its policy also needs `logs:DescribeLogGroups` for delivery to work.
- **Earlier reviewer nits not fixed in this cycle.** U5, and the subnet and security-group
  condition keys for `ecs:UpdateService` on the deploy role (see the UpdateService residual
  under Accepted risks).

## Order

1. Storage stack change (loader `s3vectors:ListVectors`), reviewed and applied by the human.
2. Runtime stack with every gate off.
3. Secret values set by the human; image pushed by `infra/scripts/deploy/deploy.sh --phase push`.
4. Live window: `image_tag`, `generation_model_id`, `snapshot_manifest_key`, and
   `enable_nat`, `enable_service`, `enable_ingress`; plan, review, apply; then
   `deploy.sh --phase roll` and `infra/scripts/smoke/smoke-test.sh`.
5. Gates back off after the window. In course, turning Neptune off is a planned removal of
   `aws_neptune_cluster.this[0]` and `aws_neptune_cluster_instance.primary[0]`; run
   `infra/scripts/deploy/plan.sh --env course --accept-destroy 'aws_neptune_cluster.this[0]'
   --accept-destroy 'aws_neptune_cluster_instance.primary[0]'`. In dev and staging set
   `neptune_deletion_protection = false` in a reviewed change first. After EMR auto-terminates,
   set `enable_emr = false`, or the next plan creates a new cluster. Turning EMR off schedules
   the dedicated EMR disk key for deletion (7-day window; it protects only the cluster's own
   disks), so plan.sh needs `--accept-destroy 'aws_kms_key.emr[0]'`.
6. Course teardown: `cleanup_mode = true` (course only), apply, then
   `infra/scripts/cleanup/cleanup.sh --env course --mode plan-destroy` and a human-run apply of
   that saved plan.
