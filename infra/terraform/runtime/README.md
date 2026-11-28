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
| QueryAudit table (on-demand), three empty secrets | `enable_emr`: EMR cluster, security configuration; On-Demand task fleet and managed scaling only when `emr_max_task_units > 0` |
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
2. **Neptune: APPROVED for the live window** (`enable_neptune = true` only during it). Phase 15
   (human decision): Neptune and the loader host go on in their own apply after experiments A, B
   and H, immediately before the Neptune window, and are torn down the same day; never overnight
   and never during the EMR runs.
   **EMR (Phase 15): approved per run.** `create_emr_bucket` is set to true from sequence step 1
   of "EMR run sequence" and stays true; `enable_emr = true` only during a run (sequence steps 4
   to 8). No gate is on by default.

## Accepted risks

- **Single-task invariant (human decision).** The service runs one task, and never two at once.
  The stack does define CPU target-tracking autoscaling (`ecs.tf`:
  `aws_appautoscaling_target.services` and `aws_appautoscaling_policy.services_cpu`, created
  only with the service). Its minimum is 1, its maximum is `ecs_service_max_capacity` (1..4) and
  its CPU target is `ecs_cpu_target_percent` (default 60, 10..80). Scale-out cooldown is 60 s and
  scale-in cooldown is 300 s. The invariant holds because `ecs_service_max_capacity` is 1: that
  is the variable default, and `env/dev.tfvars` sets it explicitly. `desired_count = 1` on
  `aws_ecs_service.services` is only the value at creation. `deployment_maximum_percent = 100`
  and `deployment_minimum_healthy_percent = 0` keep a deployment from running two tasks at once.
  The cost is a short outage on each deploy and rollback, which is accepted.
  The process holds its job registry, idempotency store, evidence index, circuit breakers and
  collaboration snapshot in memory. So with more than one task, requests reach different state:
  job and evidence lookups return wrong 404s, and Idempotency-Key replays run workflows twice.
  Moving that state out of the process is an open item for service-engineer.
  - **Only exception: the recorded D2 scaling-observation experiment.** For that run only, the
    human raises `ecs_service_max_capacity` to 2, then lowers it back to 1 afterwards, and waits
    until the service reports running = 1 before any deploy, rollback or verify.
- **UpdateService residual (review F4).** The deploy role can call `ecs:UpdateService` only to a
  revision of this service's own family, and never with ECS Exec. But no IAM condition key
  covers `desiredCount`, `deploymentConfiguration` (`maximumPercent`) or
  `networkConfiguration`, so a holder of the deploy role could scale past 1, allow two tasks at
  once, or change subnets and security groups. Neither `deploy.sh` nor `rollback.sh` sends those
  fields. Both refuse to report success unless desiredCount = 1, runningCount = 1 and
  maximumPercent = 100. The next Terraform plan shows drift in the network fields only (see the
  next item for `desiredCount`).
- **desired_count drift is not visible (accepted residual).** `desired_count` is in the
  service's `ignore_changes`, so that Terraform and Application Auto Scaling do not overwrite
  each other. As a result, a manual `aws ecs update-service --desired-count N` no longer shows
  as drift in a plan. The only remaining checks are the desiredCount = 1 and runningCount = 1
  verify steps in `deploy.sh` and `rollback.sh`.
- EMR in-transit encryption is off (`EnableInTransitEncryption = false` in the security
  configuration; Phase 12 review nit N7; trivy AWS-0138, see "Security scan"). It covers
  node-to-node traffic only (shuffle, RPC, HDFS), and it needs a TLS certificate bundle in S3 and
  a certificate provider, which the course scope does not have; turning it on would also change
  the Phase 6 recipe that experiments A and B reproduce. The data is public bibliographic data
  (DBLP, OpenAlex, OpenCitations and ROR under CC0, Crossref metadata facts;
  `datasets/dataset-manifest.yaml`). Nodes run in the private app subnets with no inbound path,
  and a cluster lives about 2 hours under the hard lifetime (`emr_max_lifetime_minutes`, 150 for
  A and B). S3 traffic is TLS regardless: the EMR bucket policy (`emr.tf`) and the artifact bucket
  policy (`../storage/s3.tf`) deny requests with `aws:SecureTransport = false`
  (`DenyInsecureTransport`). At rest, data is encrypted (S3 with the storage CMK, local disks and
  EBS with the dedicated EMR CMK). Revisit before any non-public data runs on EMR.
- Neptune audit logging is off (no `enable_cloudwatch_logs_exports = ["audit"]` on
  `aws_neptune_cluster.this`; trivy AWS-0075, see "Security scan"; accepted, human decision Phase 15).
  Reasons: CloudWatch Logs ingestion and storage cost; a short-lived cluster (one same-day window,
  torn down with no final snapshot); public data only (CC0 and Crossref metadata facts,
  `datasets/dataset-manifest.yaml`). IAM database authentication is on (`neptune.tf`), so every
  data-plane caller must be an authenticated IAM principal; without the audit export those calls
  are not recorded (whether CloudTrail records `neptune-db` data-plane calls is UNVERIFIED).
  Session Manager session logging is not configured either (human decision, review finding 3), so
  nothing records what is done on the loader host: loader start, cancel and query actions are
  visible only as `StartSession` events in CloudTrail; whether loader data-plane calls are logged
  elsewhere is UNVERIFIED. No `WriteDataViaQuery` or `DeleteDataViaQuery` in this stack;
  bulk-load jobs (`StartLoaderJob`) are the only write path granted here. The service task role
  holds read actions only (openCypher `ReadDataViaQuery`, `GetQueryStatus`; `iam.tf`);
  loader-job actions are granted to the loader host role (`neptune_loader_host.tf`) and, only
  where `neptune_loader_grant` is true (the default), to the storage-loader role (`iam.tf`). In
  dev `neptune_loader_grant = false` (human decision, Phase 15), so there the loader host role is
  the only loader-job holder; any environment that keeps the default still grants it to the
  storage-loader role. The host role's `CancelLoaderJob` can also cancel a load another principal
  started (an availability and integrity effect). Account administrators with `neptune-db:*` sit
  outside this stack. 8182 is reachable only from the service and loader-host security groups.
  Revisit before any non-public data or a long-lived cluster.
- The runtime Neptune security group's description ("Runtime Neptune: 8182 only from the service
  SG", `security_groups.tf`) is stale: the loader host also reaches 8182 while it is enabled. It
  is deliberately left unchanged, because changing a security group's description replaces the
  group and every rule that references it (review finding 5).
- EMR disk key (accepted residual, human decision Phase 15, option A): the EMR node role could write an S3 object under `aws_kms_key.emr` if a step named that key explicitly (kms.tf:48-58; no key pinning in the EMR bucket policy), and such an object becomes unreadable after the key's 7-day pending deletion (kms.tf:140); mitigation is the rule never to set an explicit KMS key on a write to the EMR bucket ("EMR run sequence", EMR-off step).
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

A cluster from this stack first reached WAITING in Phase 15 (A attempt 2); no run has completed
on it yet (`create_emr_bucket` stays true from sequence step 1, `enable_emr = true` only during a
run). Until the first completed run, check these:

- **AWS-owned buckets.** EMR needs the AWS-owned buckets listed in `network.tf` locals, split by
  access: read (EMR repository, regional elasticmapreduce, AL2023 repository, and the EMR
  instance-data buckets that EMR 8.x and emr-spark-8.x require), put (aws157 system logs), and
  get/put/multipart (appinfo). A 403 from S3 during bootstrap means one is missing from the
  endpoint policy and the node role.
- **emr-spark-8.1.0 (default release).** First run checks:
  - EMR creates its service VPC endpoint (`emr-service-cell01`) in this VPC. This needs the
    VPC tag `for-use-with-amazon-emr-managed-policies` and the service-access group's 443
    ingress from the VPC CIDR. That endpoint is not in Terraform state. Remove it by the runbook
    step "After an emr-spark-8.x run" below.
  - **Where the EMR managed-policy tag is (review M2).** `for-use-with-amazon-emr-managed-policies
    = "true"` is on exactly: the VPC (`network.tf`, only while EMR is on with an emr-spark-8.x
    release), the two private app subnets (`network.tf`, ALWAYS, because EMR launches nodes
    there), the three EMR security groups (`security_groups.tf`), and the EMR cluster itself
    (`emr.tf`, `aws_emr_cluster.this`). The cluster tag is required by AmazonEMRServicePolicy_v2
    (EMR Management Guide, `emr-iam-role.html`): EMR propagates it to the launch templates,
    instances, EBS volumes and ENIs it creates, and without it `ec2:CreateLaunchTemplate` is
    denied (Phase 15, A's first EMR-on). It is not on the S3 gateway
    endpoint, not in `default_tags`, and `extra_tags` refuses it (`variables.tf`). Note: the ECS
    task and the API Gateway VPC link ENIs also run in those app subnets; the tag lets the EMR
    service role launch EMR-tagged instances and ENIs there, not act on the ECS resources, which
    carry no such tag. AmazonEMRServicePolicy_v2 ties ModifyVpcEndpoint to endpoints carrying the
    tag, so the untagged S3 gateway endpoint is out of its reach (human-checked, review M2; no
    explicit Deny was added, by human decision).
  - **S3 gateway endpoint drift (review M2).** After the cluster ends, the human runs a Terraform
    plan (`infra/scripts/deploy/plan.sh --env <env>`) and confirms that
    `aws_vpc_endpoint.s3` (its policy and its route tables) shows no change. A change there
    means something outside Terraform modified the endpoint; stop and investigate.
  - **443 source (review m1).** The service-access ingress is sourced from the VPC CIDR, as the
    EMR docs show. Try a rule sourced from the EMR primary and core security groups instead; if
    the cluster starts and reaches the service with it, replace the CIDR rule in a reviewed
    change. Otherwise the CIDR stays as an accepted residual (any host in the VPC can reach the
    EMR service endpoint on 443).
  - **Endpoint write statements (review m2).** `EmrSystemLogsWrite` and `EmrPersistentAppUi` in
    the S3 gateway endpoint policy have no account condition. Once the first run shows cluster
    logs under the log URI and a working persistent application UI, add an
    `aws:PrincipalAccount` condition (this account) to both in a reviewed change, and confirm
    logs still arrive on the next run.
  - Instance fleets and managed scaling on the emr-spark-8 release train are not named in the
    EMR docs, which list emr-5/6/7 numbering. A `ValidationException` at create points here.
  - S3 writes request SSE-KMS through `core-site` S3A properties. Check an output object's
    encryption header.
  - `hdfs`/`yarn` work. MapReduce (`hadoop jar`) is not verified on this release; the Hadoop
    smoke path uses emr-7.x.
- **Hard lifetime.** The bootstrap action schedules a power-off of every node
  `emr_max_lifetime_minutes` after bootstrap. Check `systemctl list-timers` shows
  `scholarchain-max-lifetime.timer`, and that the cluster terminates when the primary powers off
  (expected, not confirmed by an AWS document).
- **EBS key access (instance fleets).** Every fleet is On-Demand. The EMR disk key (`kms.tf`)
  grants the EC2 Fleet service-linked role only; the Spot service-linked role grant was removed
  (review, Phase 15). A fleet that never provisions, with a KMS error, points here.
- **Duplicate 8443/9443 rules.** The EMR docs say EMR adds the 8443 ingress rules to custom managed groups. This
  stack also defines the 8443 egress and the 9443 rules, which EMR does not add for custom
  groups. If EMR also tries to add an identical rule, the duplicate is refused on EMR's side. The
  cluster depends on our rules so they exist first. Check that the cluster starts and that no
  `InvalidPermission.Duplicate` appears in its events.
- **F2: CLOSED in Phase 15 (human decision).** The Spark rounds write under `pipeline/<env>/`
  with the S3A magic committer, dynamic partition overwrite and checkpoint directories, so the
  node role now has DeleteObject, AbortMultipartUpload and ListMultipartUploadParts on
  `pipeline/<env>/*` and ListBucketMultipartUploads on the bucket (`iam.tf`). An `AccessDenied` on
  any other prefix is a finding, not a reason to widen the grant.

## EMR bucket layout (Phase 15, review M3)

Experiment manifests and the human's `aws emr add-steps` commands follow this layout in the EMR
work bucket. SECURITY-RELEVANT: the bucket policy `DenyNodeWritesToExecutables` (`emr.tf`) denies
the EMR node role PutObject, DeleteObject, DeleteObjectVersion and AbortMultipartUpload on every
prefix marked read-only below, whatever its IAM policy says.

| Prefix | Written by | Nodes |
| --- | --- | --- |
| `bootstrap/` | Terraform | read only |
| `jars/<git-sha>/<jar>` | human upload | read only |
| `inputs/<input-id>/...` (uploaded Phase 5 ER output, Hadoop J09 export) | human upload | read only |
| `smoke/<env>/{artifacts,manifests,inputs}/`, `smoke/allowlisted-inputs/` | `emr-hadoop-smoke.sh` | read only |
| `smoke/<env>/hadoop/` | Hadoop smoke steps | read, write, delete |
| `pipeline/<env>/<experiment-id>/<run-id>/` | Spark steps | read, write, delete, multipart abort |
| `logs/` | EMR log pusher | put only |

- Every run gets its own output prefix `pipeline/<env>/<experiment-id>/<run-id>/` (for example
  the five rounds of one attempt under `.../round-1/`, `.../round-2/`, `.../round-2-flagged/`,
  `.../round-3/` and `.../round-4/`, with event logs under
  `.../eventlogs/`). Experiments A and B never share a `<run-id>` prefix, and a retry uses a new
  `<run-id>` (the Phase 6 fresh-prefix rule, `modules/spark/PHASE6-EMR-RUNBOOK.md` section 1).
- Delete is granted on `pipeline/<env>/*` as a whole (IAM cannot follow a per-run naming rule), so
  keeping runs apart rests on the manifests and the human. Nothing outside `pipeline/<env>/` and
  `smoke/<env>/hadoop/` is deletable by nodes.
- Jars and inputs never go under `pipeline/`. As defence in depth, `pipeline/*/jars/*` and
  `pipeline/*/inputs/*` are node-read-only too. The S3 wildcard spans `/`, so no output table,
  partition or directory under `pipeline/` may be named `jars` or `inputs` (the Phase 6 outputs
  have none).

## EMR run sequence (human only, Phase 15)

Every step below is run by a human. Agents run none of them. Neptune and the loader host stay off
during the EMR runs (human decision, Phase 15); they go on only after A, B attempt 1 and H, in
their own apply and are off again for B version 2 (see "Neptune loader host" and the runbook,
[`docs/operations/neptune-window-runbook.md`](../../../docs/operations/neptune-window-runbook.md)).

1. **EMR work bucket while EMR is off.** Set `create_emr_bucket = true` (with `enable_emr = false`)
   in an apply you already run while EMR is off, for example the live-window apply. Every bucket
   resource is gated on `create_emr_bucket` alone (`emr.tf`), and the cluster only on `enable_emr`,
   so this creates the bucket, its policy, encryption, lifecycle and bootstrap object, with no
   hourly charge (S3 storage and requests are billed as usual). Only if no such apply comes
   first, run one bucket-only apply with that change. Keep it true afterwards. (The cluster's
   own preconditions also require `create_emr_bucket = true` and `enable_nat = true` when
   `enable_emr = true`.)
2. Upload jars and inputs ("EMR bucket layout") while EMR is still off, so no cluster idles
   during the upload.
3. **Raise the project spend limit to 1000 USD** (see "Project spend limit" below), and confirm
   the new value is in effect, before the `enable_emr = true` apply.
4. Plan (`infra/scripts/deploy/plan.sh --env <env>`), review, and apply with `enable_nat` and
   `enable_emr` set to true (`create_emr_bucket` stays true). If the dev service is running,
   `enable_nat` is already true.
5. Run the steps (`aws emr add-steps`).
6. The cluster ends: auto-termination, the hard lifetime (`emr_max_lifetime_minutes`), or a
   human terminates it.
7. Delete the EMR-created service VPC endpoint ("After an emr-spark-8.x run", below).
8. Turn EMR off, and only EMR (human decision, Phase 15): set `enable_emr = false`. In dev,
   `enable_nat`, `enable_service` (the dev API) and `create_emr_bucket` stay true, so NAT and the
   service keep running and uploads and run outputs remain for the next run. Plan with
   `infra/scripts/deploy/plan.sh --env dev --accept-destroy 'aws_kms_key.emr[0]'`, review, apply.
   - Expected removals: the terminated EMR cluster, its task fleet and managed-scaling policy (both
     only when `emr_max_task_units > 0`; refresh may drop any of the three, P3, P5 notes), the
     security configuration, the EMR service and node roles and instance profile, the three EMR
     security groups and their rules, the EMR disk key and its alias. Expected in-place changes:
     the VPC loses its EMR tag, the S3 gateway endpoint policy its two EMR system-bucket writes.
   - The EMR disk key (`aws_kms_key.emr`, `kms.tf`): plan.sh refuses a key destroy unless it is
     named with `--accept-destroy` (`aws_kms_key` is a stateful type, `plan.sh`). Destroying it
     schedules the key for deletion with a 7-day waiting period (`deletion_window_in_days = 7`,
     `kms.tf`); it is not deleted at once. The key encrypts only the cluster's own local disks
     and EBS volumes (`kms.tf` header), which are gone with the terminated cluster; S3 data
     (inputs, outputs, logs) is encrypted with the storage key and is not affected. It does not
     block re-enabling EMR: the next `enable_emr = true` apply creates a new key and a new alias
     with the same alias name (the alias is removed with this apply). UNKNOWN: whether a key
     pending deletion is billed during the waiting period (check the KMS pricing page).
   - All configured and documented writes to the EMR bucket use the storage key (emr.tf:96, :235,
     :345-346); `aws_kms_key.emr` encrypts only cluster disks (emr.tf:239). A step that explicitly
     names another KMS key could still write under it, so never set an explicit KMS key on a write
     to the EMR bucket (human decision Phase 15). EMR-off puts the EMR key into a 7-day pending
     deletion (kms.tf:140); CancelKeyDeletion within that window recovers it.
   - Do this only after step 6: a key scheduled for deletion cannot be used, so a still-running
     cluster would lose access to its disks.
   - Later, when everything is switched off after the Neptune window: NAT can go off only
     together with the service (`ecs.tf` precondition: `enable_service` needs `enable_nat`).
9. Run the S3 gateway endpoint drift check ("Check on the first EMR run", review M2): a new plan
   shows no change to `aws_vpc_endpoint.s3`.
10. **Restore the project spend limit to 25 USD** (see "Project spend limit" below), only after
    steps 6 to 8 are done: the cluster has terminated, the EMR-created service VPC endpoint is
    deleted, and the `enable_emr = false` apply is done.

### Project spend limit (human only)

What Phase 6 records (`docs/agent-runs/phase-06/human-gate.md`, lines 16 and 30-31):
- A project spend-limit control acts on FORECAST spend against a 25 USD monthly limit.
- It terminated the core nodes of the first Phase 6 cluster while actual spend was under 1 USD.
- The human then raised the limit to 1000 USD to finish the run.
- The limit is back at 25 USD now (human-stated in Phase 15; not recorded in the cited file).

Not in this repository. Terraform defines only an e-mail budget with no actions
(`infra/terraform/storage/budgets.tf`). The spend-limit control's configuration is outside this
repository:
- where it is configured: UNKNOWN;
- which mechanism it uses (for example a budget action, a policy, or an external control): UNKNOWN;
- what it targets beyond EC2 instances, and whether it needs approval before acting: UNKNOWN.

Agents must not read, change, or work around the spend-limit control. Only the human changes it.

**Pre-run (sequence step 3).** Before any EMR cluster starts, that is before the
`enable_emr = true` apply:
1. Raise the limit to 1000 USD, as in Phase 6.
2. Confirm the change took effect, by reading the limit back where it is set.

Why: an EMR run burns about 1.3 to 1.8 USD per hour (estimate). The control acted on forecast
spend while actual spend was under 1 USD, so at 25 USD it would very likely terminate nodes
mid-run again, losing the run and its driver logs as in Phase 6.

**Post-teardown (sequence step 10).** Restore the limit to 25 USD, and confirm it, only after all
three of these are done:
- the cluster has terminated (sequence step 6);
- the EMR-created service VPC endpoint is deleted (sequence step 7, M1 section below);
- the `enable_emr = false` apply is done (sequence step 8; NAT and the dev service stay on).

Restoring the limit earlier could let the control act on a resource that is still running or
still being removed, and leave a partial teardown.

## After an emr-spark-8.x run: remove the EMR service VPC endpoint (human only, review M1)

On emr-spark-8.x, EMR creates an interface VPC endpoint for its service
(`aws.api.<region>.emr-service-cell01`) in this VPC. Terraform does not manage it. After the
cluster has terminated, and BEFORE the apply that sets `enable_emr = false`:

1. List the VPC endpoints in the runtime VPC (console, VPC > Endpoints, filtered on the runtime
   VPC; or `aws ec2 describe-vpc-endpoints` filtered on its VPC ID).
2. Identify EMR's endpoint by its service name containing `emr-service-cell` and its EMR tags
   (`for-use-with-amazon-emr-managed-policies = true`, `Name = emr-service-vpce`). Never guess an
   endpoint ID, and never touch the S3 or DynamoDB gateway endpoints or the interface endpoints
   this stack defines.
3. Confirm no EMR cluster in the VPC is still running, then delete that one endpoint. Deletion is
   human-only; no agent runs it.
4. Wait until the endpoint shows deleted, then run the plan and apply that turns EMR off.

Why:
- It bills per hour (per AZ) for as long as it exists.
- Its network interfaces hold the `emr_service_access` security group. While they exist, the
  `enable_emr = false` apply cannot delete that group: it fails with `DependencyViolation`, and
  can leave the stack partly destroyed (some EMR resources gone, others still in state).
- It blocks deletion of the app subnets and the VPC at course cleanup.

## Neptune loader host (human only, Phase 15, decision B1 (a))

The runtime Neptune cluster admits 8182 only from inside the VPC and requires IAM database
authentication, so bulk-load jobs are started from a temporary host in the VPC
(`neptune_loader_host.tf`). SECURITY-RELEVANT. Agents run none of these steps.

- **Shape.** One arm64 instance (`neptune_loader_host_instance_type`, default `t4g.nano`, AL2023
  default AMI) in a private app subnet: no public IP, no key pair, no inbound rule, IMDSv2 only
  (hop limit 1), encrypted root volume, standard CPU credits. Egress 443 to the internet (Session
  Manager's ssm and ssmmessages endpoints through the NAT) and 8182 to the Neptune security group
  only; the Neptune group gets a matching ingress rule from the host group. No interface endpoints.
- **Permissions (inline only; no AWS managed policy; review finding 1).** Its own role holds:
  - the Session Manager agent minimum, the documented minimal Session Manager policy without KMS
    session encryption (Systems Manager User Guide,
    https://docs.aws.amazon.com/systems-manager/latest/userguide/getting-started-create-iam-instance-profile.html),
    split by resource type (Service Authorization Reference,
    https://docs.aws.amazon.com/service-authorization/latest/reference/list_ssmmessages.html and
    https://docs.aws.amazon.com/service-authorization/latest/reference/list_ssm.html):
    - only `ssmmessages:CreateControlChannel`, `CreateDataChannel` and `OpenControlChannel`
      remain on `*`: they define no resource type;
    - `ssm:UpdateInstanceInformation` (Write; resource types `instance` and `managed-instance`,
      neither required; list_ssm.html, "Actions defined by AWS Systems Manager") is scoped to this
      account's EC2 instances in this region, `arn:<partition>:ec2:<region>:<account>:instance/*`
      (ARN format from list_ssm.html, "Resource types defined by AWS Systems Manager", row
      `instance`: `arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}`, condition
      keys `aws:ResourceTag/${TagKey}` and `ssm:resourceTag/${TagKey}`; second source: EC2 User
      Guide, https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/iam-policies-for-amazon-ec2.html). It is
      not pinned to the host's instance ID, which would create a dependency cycle;
    - `ssmmessages:OpenDataChannel` is scoped to this account's Session Manager sessions in this
      region, `arn:<partition>:ssm:<region>:<account>:session/*` (its documented resource type).

    Both scoped statements are not yet exercised. STOP rule: if the instance does not reach
    `PingStatus` `Online` in `aws ssm describe-instance-information`, or `aws ssm start-session`
    cannot open a data channel, STOP and report. The fix is a reviewed revert of the scoped
    resource(s) to `*`; never widen silently.
    `kms:Decrypt` is needed only with KMS session encryption and S3 or CloudWatch Logs
    permissions only with session logging; neither is configured. No `ec2messages:*` (removable:
    agent 3.3.40.0 and later uses ssmmessages;
    https://docs.aws.amazon.com/systems-manager/latest/userguide/systems-manager-setting-up-messageAPIs.html),
    no `ssm:GetParameter*`, no State Manager (`ssm:ListInstanceAssociations`).
  - on this cluster only: `neptune-db:StartLoaderJob`, `GetLoaderJobStatus`, `ListLoaderJobs` and
    `CancelLoaderJob`, and `neptune-db:ReadDataViaQuery` with `neptune-db:QueryLanguage =
    OpenCypher` for the post-load counts (human decision, Phase 15; all gated only by
    `enable_neptune_loader_host`).

  No `WriteDataViaQuery` or `DeleteDataViaQuery` in this stack; bulk-load jobs (`StartLoaderJob`)
  are the only write path granted here. `CancelLoaderJob` can also cancel a load that another
  principal started (an availability and integrity effect). Outside dev the storage-loader role
  also starts loads; account administrators with `neptune-db:*` sit outside this stack. No S3,
  KMS, DynamoDB or `iam:PassRole`: Neptune reads the load files through
  `aws_iam_role.neptune_load`. The host never assumes the storage-loader role.
- **Who can act as the host role (review finding 2).** Anyone allowed `ssm:StartSession` on the
  instance; anyone allowed `ssm:SendCommand` (Run Command) or an Automation that runs commands on
  it, because the Systems Manager docs list Run Command among the operations the agent receives
  over ssmmessages, so removing ec2messages does **not** disable it; and anyone holding
  `iam:PassRole` on this role together with `ec2:RunInstances` or
  `ec2:AssociateIamInstanceProfile`. No role in this stack grants any of these. The human's
  account check (Phase 15): AdministratorAccess is held by the human's CLI user and by an
  organisation-provided role named AccountFullAccessRole; no group holds it, and PowerUserAccess
  has no holders. **ACCEPTED RISK:** AccountFullAccessRole is provided by the organisation, is not
  controlled by the human, and can act as the host role through `StartSession`, `SendCommand` or
  `PassRole`. The human will detach the CLI user's AdministratorAccess at the end of the project.
  Session Manager session logging is not configured (human decision, review finding 3), so nothing
  records what is done in a session (see the AWS-0075 bullet under "Accepted risks").
- **Only loader-job holder in dev.** `neptune_loader_grant = false` in dev (human decision,
  Phase 15), so the storage-loader role gets no loader-job grant there and the host role is the
  only one that can start, poll, list or cancel load jobs. The grant gates
  `data.aws_iam_role.storage_loader`, `data.aws_iam_policy_document.neptune_load_operator` and
  `aws_iam_role_policy.loader_neptune_load`, all counted on `enable_neptune && neptune_loader_grant`
  (`iam.tf`). Any environment that keeps the default `true` still grants the storage-loader role
  `StartLoaderJob`, `GetLoaderJobStatus` and `ListLoaderJobs`.
- **Gate.** `enable_neptune_loader_host` (default false) needs `enable_neptune` and `enable_nat`
  (variable validation and an instance precondition). When off, nothing is created and the AMI
  parameter is not read.

Steps:
1. In the Neptune-on apply, which comes after experiments A, B attempt 1 and H (B version 2 runs
   on Friday, after Thursday's teardown, P10T rows) and immediately before the
   Neptune window (human decision, Phase 15; never overnight, never during the EMR runs; start it
   only if the rest of the Neptune window fits in the same day), set
   `enable_neptune_loader_host = true` together with `enable_neptune = true` (`enable_nat` is
   already true), and set `image_tag` to the then-current HEAD after pushing the image at it
   (`deploy.sh --phase push`; the roll requires `image_tag` equal to HEAD, `deploy.sh:315`); plan
   with `infra/scripts/deploy/plan.sh --env dev`; review; apply. Then roll the service to the new
   task-definition revision that carries the Neptune endpoint and the image at HEAD
   (`infra/scripts/deploy/deploy.sh --env dev --phase roll`, then `--phase verify`). The plan adds the instance,
   its role, its one inline policy (Session Manager minimum plus the neptune-db grant) and
   instance profile, its security group and two egress rules, and the ingress rule on the Neptune
   security group: 8 resources, all new, no in-place change to existing rules, and no
   managed-policy attachment. With `neptune_loader_grant = false` (dev), the plan does NOT show
   `aws_iam_role_policy.loader_neptune_load[0]`, neither as a create nor as a destroy: the human
   states that dev Neptune has not been on in the runtime stack, to their knowledge, so the policy
   was never created there. If the plan shows it in either form, stop and check the tfvars and the
   state history before applying.
2. Read the instance ID and the bulk-load role ARN from Terraform outputs
   `neptune_loader_host_instance_id` and `neptune_bulk_load_role_arn`, and the cluster endpoint
   from `neptune_endpoint`. The two loader outputs are null while the host (or Neptune) is off;
   read them only while it is on. No script in this repository reads them.
3. Check registration first: `aws ssm describe-instance-information` must list the instance ID
   with `PingStatus` `Online` before any load. If it is not listed, or not Online after a few
   minutes, STOP and report the role as possibly too narrow (the `instance/*` scoping of
   `ssm:UpdateInstanceInformation` is the first suspect); the fix is a reviewed revert of that
   resource to `*`, never a silent widening.
4. Start a session with `aws ssm start-session --target <instance id>` only. Never use
   `aws ssm send-command`. The session-manager-plugin must be installed on the human's machine
   (Systems Manager User Guide, session-manager-working-with-sessions-start.html).
5. In the session, run storage-engineer's `aws neptunedata start-loader-job` and
   `get-loader-job-status` commands exactly as written in the Neptune window runbook, section
   "Loading the graph into Neptune"
   ([`docs/operations/neptune-window-runbook.md`](../../../docs/operations/neptune-window-runbook.md));
   do not reconstruct them from memory.
6. Post-load counts (read only, signed with the host role), in the same session:
   `aws neptunedata execute-open-cypher-query --endpoint-url https://<neptune_endpoint>:8182 --open-cypher-query "MATCH (n) RETURN count(n)"`
   and
   `aws neptunedata execute-open-cypher-query --endpoint-url https://<neptune_endpoint>:8182 --open-cypher-query "MATCH ()-[r]->() RETURN count(r)"`
   (command form from the Neptune User Guide, neptune-public-endpoints.html, "AWS CLI"). Expected
   14,464 nodes and 53,976 relationships (the prepared files; Phase 7 evidence
   `docs/agent-runs/phase-07/neptune-burst-evidence.md`, and storage-engineer's Phase 15 check).
7. Turn the host off (`enable_neptune_loader_host = false`) in the D2 scaling apply (the apply that
   sets `ecs_service_max_capacity = 2` and `ecs_cpu_target_percent = 20`), after D1 has confirmed
   the graph through its preflight. Runbook:
   [`docs/operations/neptune-window-runbook.md`](../../../docs/operations/neptune-window-runbook.md).

First-run checks:
- `aws --version` on the host shows AWS CLI v2 at 2.13 or later (neptunedata support). The
  version shipped on the current AL2023 AMI is UNKNOWN here.
- `aws neptunedata start-loader-job help` prints the command's help.
- Registration with the scoped minimal policy: `aws ssm describe-instance-information` lists the
  instance with `PingStatus` `Online` (step 3). If not, STOP and report the role as possibly too
  narrow. Check the NAT path and the agent version, and suspect the `instance/*` scoping of
  `ssm:UpdateInstanceInformation`. The fix is a reviewed revert of that resource to `*`; do not
  widen it silently.
- The session opens with `aws ssm start-session` (session-manager-plugin installed locally) and
  reaches a shell. If it cannot open a data channel, STOP and report: suspect the `session/*`
  scoping of `ssmmessages:OpenDataChannel`; the fix is a reviewed revert of that resource to `*`.
- An `AccessDeniedException` right after the apply may be IAM propagation: the IAM change can take
  up to 10 minutes to reach Neptune. Wait and retry before changing anything.

Scanner findings on the host (expected only when the gate is on):
- Checkov CKV_AWS_126 (detailed monitoring) on `aws_instance.neptune_loader_host`: skipped
  inline; detailed monitoring costs extra and a one-load host needs none. Confirmed skipped in the
  human's Phase 15 Checkov run (EMR, Neptune and loader host on).
- trivy AWS-0104 (egress to 0.0.0.0/0) on `aws_vpc_security_group_egress_rule.loader_host_https`:
  accepted; see the row in the trivy table under "Security scan".
- trivy AWS-0075 (Neptune audit logging) appears with Neptune on; see "Accepted risks" and the
  trivy table.
- The human's host-on trivy scan (Phase 15): exit 0, 10 findings. The human's Phase 15 Checkov run
  (EMR, Neptune and loader host on) confirmed CKV_AWS_126 as skipped and reported CKV_AWS_111,
  CKV_AWS_356, CKV_AWS_109 (EMR key policy), CKV_AWS_351 (EMR in-transit) and CKV_AWS_101
  (Neptune logging), now skipped inline with reasons (Checkov table); the human reruns Checkov.

Cost (estimate, us-east-2): `t4g.nano` about 0.004 USD per hour plus an 8 GiB gp3 root volume
about 0.001 USD per hour; Session Manager has no charge; NAT is already on for the window.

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
  when `image_tag` changes (and, today, on every plan: "Known issue: perpetual task-definition
  replacement" below).

### Phase 15 run-window applies, dev (derived from the code, not from a plan)

One row per apply of the Phase 15 window, plus the drift-check plan (P11); every row is derived
from the code, not from a plan. Row numbers name applies; they are not the order. P10 is the
pattern when nothing runs after the window. This week (human schedule decision) the order is
instead: A (P2, P3) and B attempt 1 (P4, P5) done; Thursday P6, P7, P8, P9, then **P10T** (P10
with NAT and the dev service kept on overnight; variant (i) or (ii) by the human's ingress
decision); Friday morning B version 2 (P4, the run, P5, P11), then **P15** (service, ingress if
still on, and NAT off; the variant matching Thursday's). P10 itself is not applied this week.
P12-P14 (Hadoop smoke) are not scheduled this week. Counts are add / change / destroy as plan.sh
summarises them; a replacement counts as 1 add + 1 destroy (also with `skip_destroy`). Where a
count depends on what earlier applies already did, or on how the AWS provider refreshes a
resource changed outside Terraform, it is given as a range and marked UNKNOWN; the human's plan
decides. Every plan is `infra/scripts/deploy/plan.sh --env dev`, plus the `--accept-destroy`
arguments listed.

| # | Apply | tfvars keys changed | Add / change / destroy | `--accept-destroy` |
| --- | --- | --- | --- | --- |
| P1 | Turn-on at Z (EMR off, Neptune off) | `image_tag = Z`; `create_emr_bucket = true` if not yet applied | 1-11 / 0-2 / 1 (UNKNOWN which earlier changes are still pending; the task-definition replacement is already counted) | none |
| P2 | A: EMR on (A version 2: no managed-scaling policy at `emr_max_task_units = 0`) | `enable_emr = true`, `emr_max_task_units = 0`, `emr_max_lifetime_minutes = 150` (A manifest `parameters.tfvars`) | 27 / 2-3 / 0 † | none |
| P2r | OBSOLETE: superseded by A version 2 (it planned the retry after A attempt 1's service-role failure) | — | — | — |
| P3 | A: EMR off | `enable_emr = false` | 0 / 2-3 / 27 or 26 † (27 if the terminated cluster stays in state, 26 if refresh drops it; both measured, see the P3, P5 notes) | `aws_kms_key.emr[0]` |
| P4 | B: EMR on | `enable_emr = true`, `emr_max_task_units = 1`, `emr_max_lifetime_minutes = 150` (B manifest `parameters.tfvars`); B version 2 also `emr_idle_timeout_seconds = 1800` (human decision, B history) | 29 / 2-3 / 0 † (unchanged by the idle timeout: the cluster is created fresh, and 1800 is its create-time `auto_termination_policy.idle_timeout`) | none |
| P5 | B: EMR off | `enable_emr = false` | 0 / 2-3 / 26-29 † (29 minus however many of the cluster, the scaling policy and the task fleet refresh dropped from state; see the P3, P5 notes) | `aws_kms_key.emr[0]` |
| P6 | Neptune on (Thursday; after A, B attempt 1 and H; B version 2 follows on Friday, after P10T) | `enable_neptune = true`, `enable_neptune_loader_host = true`, `image_tag = <HEAD>` (the image pushed at the then-current HEAD that morning) | 16 / 1-2 / 1 (the task-definition replacement is already counted; it carries both the Neptune endpoint and the image at HEAD) | none |
| P7 | D2 scaling | `ecs_service_max_capacity = 2`, `ecs_cpu_target_percent = 20`, `enable_neptune_loader_host = false` | 0 / 2 / 8 † | none |
| P8 | D2 restore | `ecs_service_max_capacity = 1`, `ecs_cpu_target_percent = 60` | 0 / 2 / 0 † | none |
| P9 | Teardown 1 | `neptune_deletion_protection = false` | 0 / 1 / 0 † | none |
| P10 | Teardown 2, PATTERN when nothing runs after the window (not applied this week; see P10T and P15) | `enable_neptune = false`, `enable_service = false`, `enable_ingress = false`, `enable_nat = false` (and `enable_neptune_loader_host = false` if still on) | about 1 / 1 / about 41 (derived: Neptune 7 + service 9 + ingress 21 + NAT 3 = 40, plus the task-definition replacement, already counted; earlier text said about 42, which the code does not support; approximate, see the P10T, P15 notes) | `aws_neptune_cluster.this[0]`, `aws_neptune_cluster_instance.primary[0]` |
| P10T-i | Thursday teardown 2 this week, ingress KEPT overnight: Neptune off; NAT, service and ingress stay on for B version 2 | `enable_neptune = false` (and `enable_neptune_loader_host = false` if still on); `enable_service`, `enable_ingress`, `enable_nat` stay `true` | 1 / 1 / 8 (Neptune 7 + the task-definition replacement, already counted; +8 destroys if the loader host is still on) | `aws_neptune_cluster.this[0]`, `aws_neptune_cluster_instance.primary[0]` |
| P10T-ii | Thursday teardown 2 this week, ingress OFF overnight: Neptune and ingress off; NAT and service stay on | `enable_neptune = false`, `enable_ingress = false` (and `enable_neptune_loader_host = false` if still on); `enable_service`, `enable_nat` stay `true` | 1 / 2 / 29 (Neptune 7 + ingress 21 + the task-definition replacement, already counted; +8 if the loader host is still on). UNKNOWN: if the provider replaces `aws_ecs_service.services[0]` instead of updating it, 2 / 1 / 30: stop (P10T notes) | `aws_neptune_cluster.this[0]`, `aws_neptune_cluster_instance.primary[0]` |
| P15-i | Friday, after B version 2's P5 and its drift check, following P10T-i: service, ingress and NAT off | `enable_service = false`, `enable_ingress = false`, `enable_nat = false` (`image_tag`, `create_emr_bucket` kept) | 0 / 0 / 33 † (service 9 + ingress 21 + NAT 3) | none |
| P15-ii | Friday, after B version 2's P5 and its drift check, following P10T-ii: service and NAT off | `enable_service = false`, `enable_nat = false` (`enable_ingress` already `false`; `image_tag`, `create_emr_bucket` kept) | 0 / 0 / 12 † (service 9 + NAT 3) | none |
| P11 | Drift check (a plan only, never applied): after each EMR-off (P3, P5; README "EMR run sequence" step 9) and after P10, P10T and P15 | none | 0 / 0 / 0 † expected; in any case no change to `aws_vpc_endpoint.s3` | none |
| P12 | Hadoop smoke on emr-7.x (planned, after the driver's s3:// input mapping lands): NAT on, alone, after P10 | `enable_nat = true` | 3 / 0 / 0 † | none |
| P13 | Hadoop smoke: EMR on, emr-7.x, no task units | `enable_emr = true`, `emr_release_label = "emr-7.13.0"`, `emr_core_instance_count = 1`, `emr_primary_instance_type` and `emr_core_instance_type = "m5.xlarge"`, `emr_max_task_units = 0`, `emr_worker_ebs_size_gb = 64`, `emr_max_lifetime_minutes = 90` | 26 / 1-2 / 0 † | none |
| P14 | Hadoop smoke: EMR off and NAT off | `enable_emr = false`, `enable_nat = false` | 0 / 1-2 / 29 † (26 EMR + 3 NAT; 26 is derived by analogy with the 27 measured at P3 on emr-spark-8.x, one fewer because 7.x has no https rule; not measured) | `aws_kms_key.emr[0]` |

† The plan may also show a replacement of `aws_ecs_task_definition.services[0]` (+1 add / +1 destroy,
plan.sh `replace=1`) that is not in the count: a known perpetual diff (see "Known issue: perpetual
task-definition replacement" below). The rows marked "already counted" contain an intended
replacement, which absorbs it.

Addresses and what must NOT appear:
- **P1.** Replace `aws_ecs_task_definition.services[0]` (image Z). If `create_emr_bucket` was not
  applied before: add `aws_s3_bucket.emr[0]`, `aws_s3_bucket_ownership_controls.emr[0]`,
  `aws_s3_bucket_public_access_block.emr[0]`, `aws_s3_bucket_versioning.emr[0]`,
  `aws_s3_bucket_server_side_encryption_configuration.emr[0]`,
  `aws_s3_bucket_lifecycle_configuration.emr[0]`, `aws_s3_bucket_policy.emr[0]`,
  `aws_s3_object.emr_bootstrap[0]` (8); if it was, `aws_s3_object.emr_bootstrap[0]` changes in
  place (`source_hash`). Committed but not yet applied, UNKNOWN which: add
  `aws_appautoscaling_target.services[0]` and `aws_appautoscaling_policy.services_cpu[0]`; change
  `aws_vpc_endpoint.s3` (policy). Must NOT appear: any `aws_neptune_*`, loader-host or
  `aws_emr_*` resource, `aws_kms_key.emr`, `loader_neptune_load[0]`, any stateful destroy.
- **P2, P4** (with `enable_interface_endpoints` off, as in dev; with it on,
  `aws_vpc_security_group_ingress_rule.endpoints_from_emr` in `security_groups.tf` adds 2 more,
  and every EMR-on and EMR-off count rises by 2). Add `aws_emr_security_configuration.this[0]`, `aws_emr_cluster.this[0]`,
  `aws_kms_key.emr[0]`, `aws_kms_alias.emr[0]`,
  `aws_iam_role.emr_service[0]`, `aws_iam_role_policy_attachment.emr_service[0]`,
  `aws_iam_role_policy.emr_service_pass[0]`, `aws_iam_role_policy.emr_service_ec2_read[0]`,
  `aws_iam_role.emr_instance[0]`,
  `aws_iam_role_policy.emr_instance[0]`, `aws_iam_instance_profile.emr_instance[0]`, the three
  EMR security groups, `aws_vpc_security_group_egress_rule.emr_intra_cluster` (4), `.emr_https`
  (2), `.emr_service_access` (2), `.emr_primary_to_service_access[0]`,
  `aws_vpc_security_group_ingress_rule.emr_service_access_from_primary[0]`,
  `.emr_service_access_https_from_vpc[0]`, `aws_cloudwatch_metric_alarm.emr_apps_failed[0]` and
  `.emr_idle[0]` (27, P2), plus `aws_emr_managed_scaling_policy.this[0]` and
  `aws_emr_instance_fleet.task[0]` only in P4 (29): both exist only when `emr_max_task_units > 0`
  (`emr.tf`; EMR refuses a scaling policy whose maximum equals its minimum, A attempt 2). Change
  in place: `aws_vpc.this` (EMR tag), `aws_vpc_endpoint.s3` (EMR system-bucket write
  statements), the dashboard if `create_dashboard` is on. Must NOT appear: Neptune or
  loader-host resources, a task-definition change other than the known perpetual replacement
  (†), any destroy other than that replacement's.
- **P3, P5.** Destroy the P2 or P4 addresses. Change in place: the same two or three as P2. Must
  NOT appear: the EMR bucket set (`create_emr_bucket` stays true), the service, NAT, Neptune, a
  task-definition change other than the known perpetual replacement (†). Under the decided
  pattern (below) the cluster has normally ended by itself (idle timeout, step completion or the
  hard lifetime) before EMR-off is applied. Measured teardowns (Phase 15):
  - A attempt 2: the terminated cluster stayed in state and the plan destroyed it; 27 destroyed
    (that attempt's state held 27 addresses, because its scaling-policy create had failed).
  - A version 2 (P3): measured 1 / 2 / 27. A v2 has 27 EMR-on addresses (no fleet, no policy).
    The 1 add and 1 of the 27 destroys are the task-definition replacement (†), so 26 EMR
    addresses were destroyed: refresh dropped the terminated cluster from state.
  - B attempt 1 (P5): the task fleet and the scaling policy were never created, so 27 addresses
    were in state. Measured: plan add=0 change=2 destroy=26 replace=1; apply 1 added, 2 changed,
    27 destroyed (the replacement is counted in the 27, so 26 EMR addresses were destroyed:
    refresh again dropped the terminated cluster).

  Both cluster cases occur, so either is expected from now on. In P5 the provider's read of
  `aws_emr_managed_scaling_policy.this[0]`, and possibly of `aws_emr_instance_fleet.task[0]`,
  may also drop them from state once the cluster is terminated (not measured, but allowed; the
  B attempt 1 teardown could not show it, because neither was ever created):

  | Apply | Nothing dropped | Allowed to be dropped by refresh | Destroys |
  | --- | --- | --- | --- |
  | P3 (A off, 27 EMR-on addresses) | 27 destroys | the cluster | 27 or 26 |
  | P5 (B off, 29 EMR-on addresses) | 29 destroys | any of the cluster, the scaling policy, the task fleet | 26-29 (29 minus the number dropped) |

  Add the known task-definition replacement (†, +1 add / +1 destroy) to every case. Each count
  also comes with the 2 or 3 in-place changes above. The only destroys that may be missing are
  `aws_emr_cluster.this[0]` (P3, P5), `aws_emr_managed_scaling_policy.this[0]` and
  `aws_emr_instance_fleet.task[0]` (P5 only); any other set of destroys (anything else missing,
  or anything outside the P2 or P4 address list) is a stop. No case needs anything beyond
  `--accept-destroy 'aws_kms_key.emr[0]'`. A plan that fails
  while refreshing the EMR resources is a stop: report it, do not edit state. All configured and
  documented writes to the EMR bucket use the storage key (emr.tf:96, :235, :345-346);
  `aws_kms_key.emr` encrypts only cluster disks (emr.tf:239). A step that explicitly names another
  KMS key could still write under it, so never set an explicit KMS key on a write to the EMR bucket
  (human decision Phase 15). EMR-off puts the EMR key into a 7-day pending deletion (kms.tf:140);
  CancelKeyDeletion within that window recovers it.
- **P11.** A plan with no tfvars change. Expected: no changes. Any change to
  `aws_vpc_endpoint.s3` means something outside Terraform modified it (stop and investigate). Any
  other change is a finding to report before the next apply.
- **P6.** Add the Neptune 7 (`aws_neptune_subnet_group.this[0]`, `aws_neptune_cluster.this[0]`,
  `aws_neptune_cluster_instance.primary[0]`, `aws_iam_role.neptune_load[0]`,
  `aws_iam_role_policy.neptune_load[0]`, `aws_cloudwatch_metric_alarm.neptune_cpu[0]`,
  `.neptune_memory[0]`) and the loader host 8 (`aws_iam_role.neptune_loader_host[0]`,
  `aws_iam_role_policy.neptune_loader_host[0]`, `aws_iam_instance_profile.neptune_loader_host[0]`,
  `aws_security_group.neptune_loader_host[0]`,
  `aws_vpc_security_group_egress_rule.loader_host_https[0]`, `.loader_host_to_neptune[0]`,
  `aws_vpc_security_group_ingress_rule.neptune_from_loader_host[0]`,
  `aws_instance.neptune_loader_host[0]`); replace `aws_ecs_task_definition.services[0]` (Neptune
  endpoint in the environment, and the image at HEAD: HEAD has moved past Z, so on the
  Neptune-window morning the human pushes the image at the then-current HEAD
  (`deploy.sh --phase push`) and sets `image_tag = HEAD` in the P6 tfvars edit, because the roll
  after P6 requires `image_tag` equal to HEAD, `deploy.sh:315`; still one replacement, so the
  count is unchanged). Change in place: `aws_iam_role_policy.ecs_task`,
  the dashboard if on. Must NOT appear: `aws_iam_role_policy.loader_neptune_load[0]` in any form
  (`neptune_loader_grant = false` in dev), any EMR resource, any stateful destroy.
- **P7.** Change in place `aws_appautoscaling_target.services[0]` (max capacity) and
  `aws_appautoscaling_policy.services_cpu[0]` (target); destroy the loader host 8. Must NOT
  appear: any Neptune destroy, a task-definition change other than the known perpetual
  replacement (†).
- **P8.** The same two in-place changes. Nothing else.
- **P9.** Change in place `aws_neptune_cluster.this[0]` (`deletion_protection`,
  `skip_final_snapshot`, `backup_retention_period`). Must NOT appear: any destroy.
- **P10.** Destroy the Neptune 7, `aws_ecs_service.services[0]`, the autoscaling target and
  policy, the ingress-gated resources (API Gateway, VPC link, routes, Cloud Map, access log group)
  and the NAT gateway, EIP and route; transition H above (39 destroys) predates the Phase 15
  autoscaling resources. Also expected but not in transition H: a task-definition replacement
  (1 add, 1 destroy), because the Neptune endpoint in the container environment reverts to the
  placeholder (`ecs.tf`). Change in place: `aws_iam_role_policy.ecs_task`. Must NOT appear:
  storage-stack resources, ECR, secrets, QueryAudit, the EMR bucket set, `loader_neptune_load[0]`.
- **Groups used by P10, P10T and P15** (counted from the `.tf` files; gates in `providers.tf`:
  `ingress_on = enable_service && enable_ingress`):
  - Neptune 7: as in P6 (`neptune_loader_grant = false` in dev, so no `loader_neptune_load[0]`).
  - Service 9 (`local.service_on`): `aws_ecs_service.services[0]`,
    `aws_appautoscaling_target.services[0]`, `aws_appautoscaling_policy.services_cpu[0]`,
    `aws_cloudwatch_metric_alarm.ecs_cpu[0]`, `.ecs_memory[0]`, `.ddb_read_throttle` (3 keys:
    `researcher-metric-cache`, `entity-link-cache`, `query-audit`) and `.ddb_write_throttle[0]`
    (`monitoring.tf`).
  - Ingress 21 (`local.ingress_on`): `aws_service_discovery_private_dns_namespace.this[0]`,
    `aws_service_discovery_service.services[0]`, `aws_apigatewayv2_vpc_link.this[0]`,
    `aws_apigatewayv2_api.this[0]`, `aws_apigatewayv2_integration.services[0]`,
    `aws_apigatewayv2_route.default[0]`, 9 `aws_apigatewayv2_route.throttled`,
    `aws_cloudwatch_log_group.api_access[0]`, `aws_apigatewayv2_stage.default[0]`, and
    `aws_cloudwatch_metric_alarm.api_5xx[0]`, `.api_count[0]`, `.api_4xx[0]`, `.api_latency[0]`.
  - NAT 3: `aws_eip.nat[0]`, `aws_nat_gateway.this[0]`, `aws_route.app_nat[0]` (as P12).
  - Consistency: P10T-i + P15-i and P10T-ii + P15-ii each destroy the same 41 as P10.
  - Why approximate: the real `dev.tfvars` is not read. The counts assume
    `create_query_audit_table = true` (the default; `false` makes the service group 7) and
    `create_dashboard = false` (as `dev.tfvars.example`; `true` adds 1 in-place change to every
    row here). Not measured.
- **P10T-i (Thursday, ingress kept).** Destroy the Neptune 7; replace
  `aws_ecs_task_definition.services[0]` (the Neptune endpoint reverts to the placeholder). Change
  in place: `aws_iam_role_policy.ecs_task` (loses the Neptune read statements). Must NOT appear:
  any service, ingress or NAT resource (no `aws_ecs_service`, `aws_appautoscaling_*`,
  `aws_apigatewayv2_*`, `aws_service_discovery_*`, `aws_eip`, `aws_nat_gateway`,
  `aws_route.app_nat`), any EMR resource or `aws_kms_key`, the EMR bucket set, storage-stack
  resources, ECR, secrets, QueryAudit, `loader_neptune_load[0]`, a change to
  `aws_vpc_endpoint.s3`.
- **P10T-ii (Thursday, ingress off).** As P10T-i, plus destroy the ingress 21. Change in place
  also `aws_ecs_service.services[0]`: its `service_registries` block is removed (the dynamic block
  in `ecs.tf` follows `local.ingress_on`). UNKNOWN whether AWS provider 6.73.0 updates that
  block in place or replaces the service: the registry page for `aws_ecs_service` does not say.
  If the plan shows `aws_ecs_service.services[0]` replaced (2 / 1 / 30), STOP and report before
  applying: the effect on the autoscaling target is not derived here. Variant (i) avoids the
  question, because the service is then removed only in P15. Must NOT appear: the same list as
  P10T-i, except the ingress 21 (expected here); no NAT resource, and no
  `aws_appautoscaling_*` destroy.
- **P15-i (Friday, after P10T-i).** Destroy the service 9, the ingress 21 and the NAT 3. No
  in-place change. Only after B version 2's P5 and drift check: with `enable_emr = true` the
  cluster precondition requires NAT (`emr.tf`), and NAT can go off only with the service (`ecs.tf`
  precondition). Must NOT appear: any EMR resource or `aws_kms_key`, the EMR bucket set, any
  Neptune or loader-host resource, `aws_ecs_task_definition` other than the known perpetual
  replacement (†), `aws_iam_role_policy.ecs_task`, storage-stack resources, ECR, secrets,
  QueryAudit, a change to `aws_vpc_endpoint.s3`, any stateful destroy.
- **P15-ii (Friday, after P10T-ii).** Destroy the service 9 and the NAT 3. No in-place change.
  Must NOT appear: the P15-i list, and any ingress resource (already gone on Thursday).
- **Cost of the overnight keep (estimate, us-east-2, rates from the Neptune window runbook,
  section 8):** NAT and its public IPv4 about 0.05 USD per hour and one Fargate task about 0.05
  USD per hour, so about 0.10 USD per hour from P10T to P15; ingress bills per request.

**A and B: one EMR-on and EMR-off pair each (human decision Phase 15).** A and B never share a
cluster. After every run, in this order: the human deletes the EMR-created service VPC endpoint by
hand ("After an emr-spark-8.x run"), then applies EMR-off (P3 after A, P5 after B), and then, for
B only, a fresh EMR-on (P4, after A's EMR-off is complete). The A and B manifests follow this (A
operator steps 5b-7 and 18-19; B steps 3b-5 and 11-12), with A at `emr_max_task_units = 0` and B
at 1. Counts for exactly this pattern:
- P2 (A on, A version 2): 27 adds, 2 or 3 in-place changes (`aws_vpc.this`,
  `aws_vpc_endpoint.s3`, the dashboard if on), 0 destroys; no scaling policy and no task fleet.
- P3 (A off): 0 adds, the same 2 or 3 in-place changes, 27 destroys, or 26 if refresh drops the
  terminated cluster (both measured, P3, P5 notes); `--accept-destroy 'aws_kms_key.emr[0]'`.
- P4 (B on, after a completed P3): a clean 29 adds, 2 or 3 in-place changes, 0 destroys. No EMR
  resource is left in state, so nothing else appears. It creates a new `aws_kms_key.emr[0]` and a
  new alias with the same name; A's key stays pending deletion (`kms.tf`, 7-day window). For B
  version 2 the plan's `aws_emr_cluster.this[0]` create shows `auto_termination_policy` with
  `idle_timeout = 1800` (B history); the counts do not change.
- B EMR run (after P4): `aws emr list-instance-fleets` shows the TASK fleet (`task-on-demand`)
  with target On-Demand capacity 1, because the fleet starts at 1 unit (`emr.tf`,
  `aws_emr_instance_fleet.task`). Managed scaling is expected to bring it to 0 before round 1;
  that check is B version 2's gate and is owned by the B manifest, not by this README.
- P5 (B off): 0 adds, the same 2 or 3 in-place changes, 26-29 destroys: 29 minus however many of
  the terminated cluster, the scaling policy and the task fleet refresh dropped from state (P3, P5
  notes; any other missing destroy is a stop); `--accept-destroy 'aws_kms_key.emr[0]'`.
  This week, after B version 2's P5 and its drift check (P11), apply P15 (i or ii, matching
  Thursday's P10T) to turn the service, ingress if still on, and NAT off.
- Every row above may also show the known perpetual task-definition replacement (†).

**A history (Phase 15).** Attempt 1 failed at the cluster (the EMR service role lacked EC2
permissions; fixed in commit 67ae57a by the cluster tag and `aws_iam_role_policy.emr_service_ec2_read`);
attempt 2 failed at `aws_emr_managed_scaling_policy.this[0]` (EMR refuses a maximum equal to the
minimum at `emr_max_task_units = 0`); A version 2 has no scaling policy at 0 task units. The
former P2r retry row is obsolete.

**B history (Phase 15).** Attempt 1 (run ID 20261125T221413Z-8fc3d7) failed at
`aws_emr_instance_fleet.task[0]`: AddInstanceFleet returned InvalidRequestException "The instance
fleet (task-on-demand) should have a value of one or greater for either targetOnDemandCapacity or
targetSpotCapacity". The fleet was declared with both targets 0, which the EMR API refuses
(API Reference, InstanceFleetConfig: "At least one of TargetSpotCapacity and
TargetOnDemandCapacity should be greater than 0"; RunJobFlow uses the same structure, so a
zero-target task fleet is impossible at cluster creation too). Fix (human decision, option (a)):
the task fleet starts at 1 On-Demand unit (`target_on_demand_capacity = 1`), Spot target 0, the
same count gate and `ignore_changes`. The scaling policy is unchanged (minimum = core units,
maximum = core + task units, maximum core = core units), so managed scaling is expected to release
the idle unit down to the minimum (EMR Management Guide, `managed-scaling-allocation-strategy.html`,
"Scenario 2: Scale task nodes only"). Until it does, the unit bills by the hour. P4 stays at 29
addresses; P5 destroys 26-29 of them (cluster, scaling policy and task fleet may each have been
dropped by refresh; P3, P5 notes). The A path (`emr_max_task_units = 0`) is unchanged: no fleet, no policy.
B version 2 sets `emr_idle_timeout_seconds = 1800` in tfvars (human decision; the human edits the
tfvars), a deviation from A's 900 s (the default). Reason, an A version 2 measurement (its
`cloudwatch-emr.json`): the cluster was Ready at 17:00:13 and `IsIdle` was 1 continuously from
17:01 to 17:10; the command-runner prepare steps (17:04:31-17:04:46) did not register as
activity; `IsIdle` went to 0 at 17:11, after round 1 (a Spark step) started at 17:10:36. So the
idle clock effectively starts at the cluster's ReadyDateTime, and 900 s would leave B's round-1
gate (waiting for the starting task unit to scale in, no step running) about 15 minutes from
Ready. 1800 is inside the variable's validation range (60-7200, `variables.tf`) and the EMR API
range (`AutoTerminationPolicy.IdleTimeout`, 60-604800 s). The 150-minute hard lifetime is
unchanged. Side effect: the `emr_idle` alarm (`monitoring.tf`, 6 x 300 s of `IsIdle`, 30 min) may
now fire at about the time of the idle termination; at 900 s the cluster ended first.

**Hadoop smoke on emr-7.x (P12-P14, planned).** Derived from the code: on emr-7.x there is no
`emr_service_access_https_from_vpc` rule and no VPC tag (both emr-spark-8.x only), and at
`emr_max_task_units = 0` no scaling policy and no task fleet, so EMR-on adds 26 (P2's 27 minus
the https rule) and changes only `aws_vpc_endpoint.s3` and the dashboard if on. EMR 7.x creates
no EMR service VPC endpoint (that is EMR 8.0.0 and later, EMR Management Guide,
`emr-man-sec-groups.html`). Apply NAT on (P12) before EMR on: the cluster has no dependency on
the NAT route. NAT alone is allowed: the `ecs.tf` precondition only requires NAT for the
service, not the reverse.

**Known issue: perpetual task-definition replacement (Phase 15, not fixed in the window).**
- Every plan shows `aws_ecs_task_definition.services[0]` replaced (+1 add, +1 destroy). ECS
  returns container-definition defaults that `ecs.tf` does not set: `linuxParameters.capabilities.add
  = []`, `portMappings[].hostPort`, `systemControls = []` and `volumesFrom = []`. Image and
  environment never appear in the diff.
- Every apply therefore registers a new revision (5, 6, 7 so far). `skip_destroy` keeps the old
  ones ACTIVE.
- The running service is not affected: it ignores `task_definition` (`ecs.tf`,
  `ignore_changes = [task_definition, desired_count]`) and keeps the revision it was rolled to.
- `infra/scripts/deploy/deploy.sh --phase verify` fails after any such apply.
  - It compares the service's PRIMARY deployment and the running task with
    `terraform output task_definition_arn` (`deploy.sh` `load_service` and `do_verify`), which is
    the newest revision.
  - So it refuses with "primary deployment runs <old>, expected the Terraform-defined <new>",
    although the content is the same.
  - A roll (`--phase roll`, which needs `image_tag` equal to HEAD) moves the service to the newest
    revision, and its verify then passes, until the next apply.
- Until the fix (a follow-up change after the window), treat a revision-only verify failure after
  an apply as this issue. The smoke test is the check of the running service.

**Known issue, later item: run-bounded-pipeline.sh needs a scaling policy (latent, not fixed).**
`infra/scripts/pipeline/run-bounded-pipeline.sh` (lines 136-140) refuses a cluster without a
managed-scaling maximum, so its plan mode would fail on a cluster with `emr_max_task_units = 0`,
which now has no scaling policy. A and B do not use that script, and it is fence-gated; adapt
it before it is used on a task-0 cluster.

### Saturday window applies, dev (derived from the code, not from a plan)

**Every count in this block comes from the `.tf` source, not from a real plan. No agent has run
a plan for it. The human's plan is the authority: where it differs from a row here, the plan is
right, and the human stops and reports the difference before applying.**

One row per step of the Saturday window (experiment E, `experiments/manifests/e-retrieval-modes-dev.json`,
and the rough demo). D2b is not part of this window. Counts are add / change / destroy as plan.sh
summarises them; a replacement counts as 1 add + 1 destroy. Every plan is
`infra/scripts/deploy/plan.sh --env dev`, plus the `--accept-destroy` arguments listed. Neptune
never runs overnight, so S1 to S7 happen on the same day (runbook section 4.1 GO/NO-GO).

Start state assumed (Friday's P15-i or P15-ii applied, then P11): NAT, service, ingress, Neptune
and the loader host off; EMR off; `image_tag` and `create_emr_bucket = true` kept;
`ecs_service_max_capacity = 1` and `ecs_cpu_target_percent = 60` (P8); `neptune_loader_grant =
false`; `create_query_audit_table = true` (the default). `create_dashboard` is UNKNOWN (the real
`dev.tfvars` is not read; `dev.tfvars.example` has `false`), so S1 gives both cases.
`neptune_deletion_protection = false` in tfvars, set by Thursday's P9 and not changed since
(ASSUMED: the tfvars are not read here; the S1 plan shows it, see S1). The groups (Neptune 7, loader host 8, service 9, ingress 21, NAT 3) are the ones listed
under "Groups used by P10, P10T and P15" and in P6.

| # | Step | tfvars changes (human edits) | Add / change / destroy | Destroys expected; stop if |
| --- | --- | --- | --- | --- |
| S1 | Turn-on apply (human), after `deploy.sh --env dev --phase push` at the then-current HEAD (runbook 4.1a); then `deploy.sh --env dev --phase roll` and `--phase verify` | `enable_nat`, `enable_service`, `enable_ingress`, `enable_neptune`, `enable_neptune_loader_host` all `true`; `create_dashboard = true`; `image_tag = <HEAD>`; `neptune_deletion_protection = false` kept (from P9; not changed); `ecs_service_max_capacity = 1`, `ecs_cpu_target_percent = 60`, `enable_emr = false`, `create_emr_bucket = true` kept | 50 / 1 / 1 if `create_dashboard` was `false` (NAT 3 + service 9 + ingress 21 + Neptune 7 + loader host 8 + dashboard 1 + the task-definition replacement, already counted); 49 / 2 / 1 if it was already `true` (the dashboard body then changes in place) | Expected destroy: only the replaced `aws_ecs_task_definition.services[0]`. Check in the plan: `aws_neptune_cluster.this[0]` is created with `deletion_protection = false` (and so `skip_final_snapshot = true`, `backup_retention_period = 1`; `neptune.tf`). If it shows `deletion_protection = true`, do not apply (S7 would then fail): set `neptune_deletion_protection = false` in dev.tfvars (human edit) and plan again; drop the window only if the new plan still shows `true`. Nothing is on yet, so no teardown is needed. Also stop if the plan shows `aws_iam_role_policy.loader_neptune_load[0]` in any form, any EMR resource or `aws_kms_key.emr`, a change to `aws_vpc_endpoint.s3`, or any stateful destroy. `--accept-destroy`: none |
| S2 | Load the graph from the loader host (runbook section 5, steps 5.1-5.6, commands exactly as written there; README "Neptune loader host" steps 2-6), then the counts (14,464 nodes, 53,976 relationships) and smoke (`scripts/smoke-test.sh --env dev`, runbook 5.7). No apply: the loader host stays on until S7 | none | 0 / 0 / 0 (no plan) | n/a. Stop if the host is not `Online`, the load fails, or the counts differ |
| S3 | Live probe for E (no apply): `experiments/retrieval-modes/run.py --manifest experiments/manifests/e-retrieval-modes-dev.json --probe-only`: S3 Vectors permissions, citable IDs, the live neighbors route, vector-hit IDs that map to graph nodes | none | 0 / 0 / 0 (no plan) | n/a. See "S3 exit codes" directly under the table |
| S4 | E runs (no apply): run 1, derive, run 2, derive, reproduction compare (manifest `operator_commands`) | none (E requires max capacity 1 and one task: no scaling apply before or during E) | 0 / 0 / 0 (no plan) | n/a |
| S5 | Rough demo (no apply): the CloudWatch dashboard, plus a live `POST /v1/query` (a paid LLM call, run by the human; served by the default route, `ingress.tf`) | none | 0 / 0 / 0 (no plan) | n/a |
| S6 | S6: dropped (human decision, round 3) | — | — | — |
| S7 | Full teardown (human), then a P11 drift check | `enable_neptune = false`, `enable_neptune_loader_host = false`, `enable_service = false`, `enable_ingress = false`, `enable_nat = false`, `create_dashboard = false`; `image_tag` and `create_emr_bucket = true` kept | 1 / 1 / 50 (Neptune 7 + loader host 8 + service 9 + ingress 21 + NAT 3 + dashboard 1 = 49, plus the task-definition replacement, already counted: the Neptune endpoint reverts to the placeholder). Change in place: `aws_iam_role_policy.ecs_task` (loses the Neptune read statements). Approximate as for P10 | Expected destroys: the Neptune 7, the loader host 8, the service 9, the ingress 21, the NAT 3, `aws_cloudwatch_dashboard.runtime[0]`, and the replaced task definition. `--accept-destroy 'aws_neptune_cluster.this[0]' --accept-destroy 'aws_neptune_cluster_instance.primary[0]'`. Check in the plan: the destroy of `aws_neptune_cluster.this[0]` shows `deletion_protection = false`. If it shows `true`, do not apply: the cluster delete would fail against deletion protection. Stop and decide outside the window (Neptune keeps billing until then); no agent acts on it, no state is edited, and no ad-hoc CLI change is made. Also stop if the plan shows any EMR resource, any `aws_kms_key`, the EMR bucket set, `aws_s3vectors_*`, `aws_dynamodb_table.*`, `aws_secretsmanager_secret.*`, ECR, `loader_neptune_load[0]`, or a change to `aws_vpc_endpoint.s3` |

**S3 exit codes.** Exit codes (identical in the runbook S3.2/S3.3): 0 = completed or probe_only_ok: go on. 2 = usage error: nothing ran; fix the command and rerun; no teardown. 3 = refused or precondition_failed (including the neighbors precheck). 4 = stopped_probe_no_citable_id, stopped_probe_failed, or interrupted. 5 = stopped_permission_denied (a 403 from S3 Vectors anywhere; no IAM change in the window). 6 = stopped_probe_unmapped_ids. 7 = failed_exception. Every non-zero exit except 2 stops the window: go to S7 (teardown).

† The known perpetual task-definition replacement may appear in addition (see the Phase 15
block); rows marked "already counted" absorb it.

Notes:
- **S1 and S7, deletion protection (human decision, round 3: no S6).** The cluster is new in S1
  (no final snapshot was taken on Thursday; the graph is reloaded in S2) and is created with
  whatever `neptune_deletion_protection` the tfvars hold. This block ASSUMES `false`, left by
  Thursday's P9; it cannot see the tfvars. With `false` the cluster is unprotected for the whole
  window, with no final snapshot on removal, so S7 removes it in one plan. That replaces the
  two-step removal in the `neptune.tf` header for this window. The S1 plan is the check: if it
  shows `deletion_protection = true`, do not apply; the human sets
  `neptune_deletion_protection = false` in dev.tfvars and plans again, and drops the window only
  if the new plan still shows `true`. Nothing is on yet at that point, so no teardown is needed.
  If protection is somehow `true` at S7, the S7 apply would fail
  at the cluster delete, possibly after other resources were already destroyed. So the S7 plan
  is the second check: stop, do not apply, and decide outside the window (no agent action, no
  state edit, no ad-hoc CLI change). If an apply has already failed this way, stop as well:
  record the error, do not re-run the apply, and decide outside the window. Neptune keeps
  billing until it is removed.
- **S1, roll.** The new `aws_ecs_service.services[0]` starts on the newest revision; the roll and
  verify are run as in runbook 4.5. After any later apply, use smoke, not verify (known issue,
  perpetual task-definition replacement).
- **S2, loader host.** It stays on until S7 (about 0.005 USD per hour, "Neptune loader host",
  Cost), because turning it off alone is one more apply between the load and E: it registers a
  new task-definition revision (†), so `deploy.sh --phase verify` fails until a roll, and it
  leaves no host for a reload if S3 or S4 shows a load problem. Optional alternative, if the
  human prefers it off before E: an S2-off apply with `enable_neptune_loader_host = false` only,
  0 / 0 / 8 † (the loader host 8; stop on any Neptune destroy); S7 is then 1 / 1 / 42.
- **S3 to S5, S3 Vectors permissions.** The human's operator profile (the `AWS_PROFILE` used for
  run.py) needs `s3vectors:GetIndex`, `s3vectors:QueryVectors` and `s3vectors:GetVectors` on the
  dev vector bucket and the three indexes E uses (researcher-profile-v1, paper-abstract-v1,
  collaboration-community-v1). `GetVectors` is required because run.py sends QueryVectors with
  `returnMetadata`. On a 403 (run.py exit 5, `stopped_permission_denied`) the human STOPS: no IAM
  change is made live during the window; the fix is a reviewed change after it. That profile is
  not defined in this stack. For reference, the stack's own roles already hold all three on the
  five runtime indexes: the task role, `iam.tf:119-123` (statement `S3VectorsQueryRuntimeIndexes`,
  actions at `iam.tf:121`), and the live-test role, `iam.tf:336-340` (statement
  `S3VectorsReadOnly`, actions at `iam.tf:338`, plus `ListVectors`). Both roles also hold
  `kms:Decrypt` on the storage key via S3 Vectors (`iam.tf:142-151`, `iam.tf:342-351`); whether the
  operator profile needs the same for QueryVectors is UNVERIFIED.
- **S7 consistency.** P10 (41 destroys including the replacement) + the loader host 8 + the
  dashboard 1 = 50. With `create_query_audit_table = false` the service group is 7 and S7 is
  1 / 1 / 48. Run P11 after S7: expected 0 / 0 / 0 †.

## Security scan (Checkov)

| | |
| --- | --- |
| Scanner | Checkov, from the human's virtualenv `~/.venvs/checkov`. Version: not recorded |
| Command | `~/.venvs/checkov/bin/checkov -d infra/terraform/runtime --quiet --compact` |
| Command, Phase 15 (all five switches on) | `~/.venvs/checkov/bin/checkov -d infra/terraform/runtime --framework terraform --compact --var-file infra/terraform/runtime/env/dev.tfvars --var-file <scan-on.tfvars> --skip-path '\.terraform' --skip-path 'terraform\.tfstate\.d' --skip-path '(^\|/)env/'`, run from the repository root by the human; `<scan-on.tfvars>` is a file kept outside the repository (for example in the data root) holding only `enable_emr`, `create_emr_bucket`, `enable_nat`, `enable_neptune` and `enable_neptune_loader_host`, each `= true`. Record checkov's own exit code (do not pipe). |
| Who ran it | The human, outside Claude Code. `checkov` is not on the agent's PATH, so no agent run exists |
| Before (before the second review cycle) | 325 passed, 15 failed, 0 skipped |
| After the 18 skips below (measured by the human) | 339 passed, 1 failed (CKV_AWS_394), 18 skipped. Every skip matched a failing resource |
| After the CKV_AWS_394 skip | 339 passed, 0 failed, 19 skipped (expected; follows from the measured run above plus one skip on the one failing resource) |
| After the CKV_AWS_26 skip (alarm topic made unencrypted, review F2) | 338 passed, 0 failed, 20 skipped, total 358 (MEASURED, run by the human). CKV_AWS_26 moved from passed to skipped, so the passed count fell by one |
| Phase 15 rerun with EMR, Neptune and the loader host all on (after the Phase 15 inline skips) | 504 passed, 0 failed, 26 skipped, checkov exit 0 (MEASURED, run by the human). CKV_AWS_361 was not evaluated: it crashes inside Checkov (TypeError, string vs int, on `aws_neptune_cluster.this[0]` `backup_retention_period`); see its row in the table below |
| Phase 15 rerun after the Session Manager minimum replaced AmazonSSMManagedInstanceCore (all five switches on) | 501 passed, 2 failed, 26 skipped (MEASURED, run by the human): CKV_AWS_111 and CKV_AWS_356 on `data.aws_iam_policy_document.neptune_loader_host`. trivy with the same switches: the same ten findings, nothing new |
| Phase 15 pre-commit tree, all five switches on, after the two reviewed skips on the loader-host policy (MEASURED by the human, before the final comment-only edits) | Checkov: 501 passed, 0 failed, 28 skipped, exit 0; CKV_AWS_356 on `data.aws_iam_policy_document.neptune_loader_host` shows as skipped, consistent with the count. trivy: exit 0, only the five documented findings (AWS-0017, AWS-0034, AWS-0095, AWS-0178, AWS-0104) |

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
| CKV_AWS_283 | `data.aws_iam_policy_document.s3_endpoint` | Gateway endpoint policy. Any-principal statements are restricted by `aws:PrincipalAccount` and `aws:ResourceAccount`, or limited to named AWS-owned buckets: read-only GetObject, plus (only while EMR is on) the EMR system-log and app-UI buckets as in the EMR private-subnet sample policy (Phase 15) |
| CKV_AWS_283 | `data.aws_iam_policy_document.dynamodb_endpoint` | Gateway endpoint policy, restricted by `aws:PrincipalAccount` and to this account's tables |
| CKV_AWS_283 | `data.aws_iam_policy_document.emr_key` | Any-principal statements are restricted by `aws:PrincipalArn` (one AWS service-linked role, EC2 Fleet; the Spot role grant was removed in Phase 15) and `kms:CallerAccount`. Gated with EMR. This reason is infra-engineer's, not one of the human's listed reasons, so it needs review |
| CKV_AWS_338 | `aws_cloudwatch_log_group.service`, `.api_access`, `.pipeline`, `.flow_logs` | Short retention (`log_retention_days`, at most 30) for cost |
| CKV_AWS_158 | `aws_cloudwatch_log_group.service`, `.api_access`, `.pipeline`, `.flow_logs` | CloudWatch Logs default encryption at rest. The storage CMK's policy has no logs service statement, and changing it would be a storage-stack KMS change |
| CKV2_AWS_57 | `aws_secretsmanager_secret.this` | External API keys and the service key are set and rotated by hand |
| CKV_AWS_144 | `aws_s3_bucket.emr` | Re-justified in Phase 15 (the bucket stays on from EMR run sequence step 1). Holds: every object class is rebuildable (jars from git, inputs are uploaded copies kept elsewhere, outputs re-run from inputs and jar, logs are diagnostic) and versioning is on. A replica needs a second-region bucket, KMS key and replication role and doubles storage |
| CKV_AWS_18 | `aws_s3_bucket.emr` | Accepted, human decision Phase 15 (review finding 7). Public, rebuildable data; versioning on with 7-day recovery of noncurrent versions (lifecycle `noncurrent_days = 7`, `emr.tf`), and the node role has `DeleteObject` but not `DeleteObjectVersion`, so the 7-day recovery covers the node role; in this stack the only `s3:DeleteObject` grants are the EMR node role's (under `pipeline/<env>/` and `smoke/<env>/hadoop/`, `iam.tf`); administrator identities outside the stack (the organisation-provided full-access role and the human's CLI admin user, see "Who can act as the host role"; the CLI admin is detached at project end) also hold `DeleteObjectVersion` and sit outside that recovery (accepted risk); EMR step logs and run manifests record what each run wrote. Revisit before non-public data or a longer-lived bucket. Access logging (below) is a follow-up, separately reviewed change (not Phase 15) |
| CKV2_AWS_62 | `aws_s3_bucket.emr` | Re-justified in Phase 15. Holds: nothing consumes object events (runs are tracked by EMR step status and run manifests; uploads are made by the human), so a notification would add a target to secure and no information |
| CKV_AWS_111, CKV_AWS_356, CKV_AWS_109 | `data.aws_iam_policy_document.emr_key` | Key policy: `Resource "*"` means this key only. `kms:*` is held only by the account root (`EnableIamPoliciesInThisAccount`, prevents lockout). Every other statement is limited by its principal (`EmrNodesLocalDiskEncryption`: EMR node role; `EmrServiceEbsEncryption`: EMR service role) or by conditions (`EmrServiceEbsGrantsForAwsResourcesOnly`: EMR service role plus `kms:GrantIsForAWSResource`; `Ec2FleetSlrEncryptedEbs`: `aws:PrincipalArn` EC2 Fleet SLR plus `kms:CallerAccount`; `Ec2FleetSlrGrantsForAwsResourcesOnly`: those two plus `kms:GrantIsForAWSResource`). No `kms:PutKeyPolicy` and no unconditioned `CreateGrant` outside the root. Reported by the human's Phase 15 Checkov run (EMR, Neptune and loader host on). The storage stack's key policy (`../storage/kms.tf`) has the same root statement and no such skip; this repository had no earlier skip of this family to copy |
| CKV_AWS_351 | `aws_emr_security_configuration.this` | Accepted risk, Phase 12 review nit N7 (bullet under "Accepted risks"; counterpart of trivy AWS-0138). Same justification as the comment above `EnableInTransitEncryption` in `emr.tf` |
| CKV_AWS_101 | `aws_neptune_cluster.this` | Accepted risk (Phase 15; bullet under "Accepted risks"; counterpart of trivy AWS-0075). Same justification as the comment above the resource in `neptune.tf`, including `neptune_loader_grant = false` in dev and the absence of Session Manager session logging |
| CKV_AWS_111 | `data.aws_iam_policy_document.neptune_loader_host` | Only statement `SessionManagerAgentMinimum` uses `*`, and only for the three ssmmessages actions that define no resource type (`CreateControlChannel`, `CreateDataChannel`, `OpenControlChannel`; `list_ssmmessages.html`). `ssm:UpdateInstanceInformation` is scoped to `instance/*` (`list_ssm.html`) and `OpenDataChannel` to `session/*`. The role has no S3, KMS, ec2messages, `ssm:GetParameter*` or State Manager permissions. Run Command still reaches the agent over ssmmessages for `ssm:SendCommand` holders (accepted risk, "Who can act as the host role"). Reported by the human's Phase 15 Checkov run with all five switches on |
| CKV_AWS_356 | `data.aws_iam_policy_document.neptune_loader_host` | `*` is used only in `SessionManagerAgentMinimum`, for the three ssmmessages actions with no documented resource type. `UpdateInstanceInformation` is scoped to this account's EC2 instances, `OpenDataChannel` to this account's session resources, and the neptune-db actions to this cluster. Run Command still reaches the agent for `ssm:SendCommand` holders (accepted risk). Reported by the same run |
| CKV_AWS_126 | `aws_instance.neptune_loader_host` | Detailed monitoring costs extra per metric; a temporary host for one bulk load needs none. Confirmed skipped in the human's Phase 15 Checkov run (EMR, Neptune and loader host on) |
| CKV_AWS_361 (Neptune backup retention, 7-day minimum) | `aws_neptune_cluster.this` | **Not evaluated: Checkov tooling limitation (TypeError, string vs int)** in the human's Phase 15 rerun. **No inline skip** (a skip is not added for a check that did not run and that cannot be shown to fail). The expression is `backup_retention_period = local.neptune_protect ? 7 : 1` (`neptune.tf:62`), with `neptune_protect = var.environment != "course" && var.neptune_deletion_protection` (`neptune.tf:18`). Values: dev and staging with `neptune_deletion_protection = true` (the default): **7 days, meets the minimum**. Dev or staging teardown step 1 (`neptune_deletion_protection = false`): **1 day, below the minimum**, intentional (human decision F1 (c): the cluster is removed in the next apply with no final snapshot, and the graph is rebuilt from the load files). course (any value of `neptune_deletion_protection`): **1 day, below the minimum**, by design (no protection in the short-lived course environment; the graph is rebuildable, `neptune.tf` header). With the variable defaults (`environment = "dev"`, `neptune_deletion_protection = true`, `variables.tf`) the expression evaluates to 7, so a failure cannot be shown; how Checkov would resolve it is unknown, since it crashed |
| CKV_AWS_65 | `aws_ecs_cluster.this` | Container Insights is opt-in (`enable_container_insights`, default false) for cost; alarms use the free AWS/ECS metrics |
| CKV_AWS_26 | `aws_sns_topic.alarms` | CloudWatch alarms cannot publish to the AWS-managed aws/sns key, and alarm payloads carry no secrets. The topic is unencrypted on purpose (SNS Developer Guide, "Enable compatibility between event sources from AWS services and encrypted topics"). Check ID confirmed by the human's measured run |
| CKV_AWS_394 | `data.aws_availability_zones.available` | Already filtered to available zones that need no opt-in (`state = "available"`, `opt-in-status = opt-in-not-required`). The stack takes the first two, or the pinned `availability_zone_ids`. Zone names are not hard-coded |

Each skip is on the exact resource that failed in the human's run. A new failure gets its own
exact skip or fix in a reviewed change, never a widened one.

**Proposed access logging for the EMR bucket (CKV_AWS_18 / AWS-0089): follow-up, separately
reviewed change (not Phase 15); not implemented.** Server access logging records every request to the EMR bucket, including the
node role's deletes and multipart aborts under `pipeline/<env>/`, which is the audit trail the
permanent bucket now lacks. Sketch, all gated on `create_emr_bucket`:
- a new log bucket `aws_s3_bucket.emr_access_logs` (same region and account, as S3 requires),
  with ownership `BucketOwnerEnforced`, a full public access block, versioning, and default
  encryption **SSE-S3 (AES256)**: S3 requires SSE-S3 on the destination; SSE-KMS is not supported
  for log delivery (S3 User Guide, enable-server-access-logging.html, "Permissions for log
  delivery");
- a bucket policy on it that allows only `s3:PutObject` by the service principal
  `logging.s3.amazonaws.com`, conditioned on `aws:SourceAccount` (this account) and
  `aws:SourceArn` (the EMR bucket), plus the usual deny of insecure transport;
- a lifecycle rule expiring log objects after `log_retention_days`;
- `aws_s3_bucket_logging` on `aws_s3_bucket.emr` with `target_bucket` the new bucket and a
  `target_prefix` such as `emr-bucket/`;
- the log bucket itself must not log (S3 recommends against it), so it needs its own reviewed
  skips for CKV_AWS_18, CKV_AWS_144, CKV2_AWS_62 and the KMS-encryption check, with the SSE-S3
  requirement as the reason.

Cost (estimate): enabling logging is free; log objects bill as ordinary S3 storage. One EMR run
makes in the order of tens of thousands of requests, a few tens of MB of logs, well under
0.01 USD per month at standard S3 prices, expired by the lifecycle rule. SECURITY-RELEVANT (a new
bucket and bucket policy).

**trivy findings that appear only when EMR, Neptune or the loader host is on** (the human's
Phase 15 scans: EMR on, trivy exit 0, 9 findings; Neptune and loader host on, trivy exit 0,
10 findings; the rows below are absent with the default variables). trivy has no inline ignores
in this stack; each is recorded here instead. The Checkov counterparts below are confirmed by the
human's Phase 15 Checkov run (EMR, Neptune and loader host on), and carry inline skips.

| trivy ID | Checkov counterpart | Resource | Status and reason |
| --- | --- | --- | --- |
| AWS-0138 (HIGH): EMR in-transit encryption disabled | CKV_AWS_351, confirmed by the human's Phase 15 Checkov run (EMR, Neptune and loader host on); inline skip with the same reason. (The earlier Phase 12 record, `docs/agent-runs/phase-12/human-gate.md:30`, predates this configuration) | `aws_emr_security_configuration.this` (`EnableInTransitEncryption = false`) | ACCEPTED RISK, deliberate (Phase 12 review nit N7: `docs/agent-runs/phase-12/code-reviewer-report.md:54`, `final-report.md:60` and `:223`, `infra-engineer-report.md:150`; bullet under "Accepted risks"). Node-to-node traffic only; public CC0 and Crossref-facts data; private subnets with no inbound path; about 2-hour clusters under the hard lifetime (150 minutes for A and B); S3 traffic is TLS by the `DenyInsecureTransport` bucket-policy statements (`emr.tf`, `../storage/s3.tf`); enabling it needs a certificate bundle and provider and would change the Phase 6 recipe. Revisit before any non-public data runs on EMR |
| AWS-0089 (LOW): EMR bucket access logging disabled | CKV_AWS_18 | `aws_s3_bucket.emr` | Accepted, human decision Phase 15; the same item and justification as the CKV_AWS_18 row in the Checkov table. Access logging stays a follow-up, separately reviewed change (not Phase 15) |
| AWS-0075 (MEDIUM): Neptune audit logging disabled | CKV_AWS_101, confirmed by the human's Phase 15 Checkov run (EMR, Neptune and loader host on); inline skip with the same reason | `aws_neptune_cluster.this` (no `enable_cloudwatch_logs_exports = ["audit"]`) | ACCEPTED RISK, human decision Phase 15 (bullet under "Accepted risks"; comment in `neptune.tf`). Log cost; one same-day window with no final snapshot; public data only; IAM database auth on (callers authenticated, but not recorded without the export); service role read-only; writes only through bulk-load jobs, whose actions only the loader host role holds in dev (`neptune_loader_grant = false`, human decision Phase 15; the storage-loader role also holds them where the default true is kept); no `WriteDataViaQuery` or `DeleteDataViaQuery` in this stack, so bulk-load jobs are the only write path granted here; no Session Manager session logging, so host actions show only as `StartSession` events in CloudTrail; 8182 only from the service and loader-host groups. Revisit before any non-public data or a long-lived cluster |
| AWS-0104 (CRITICAL): egress to 0.0.0.0/0 | None: the human's Phase 15 Checkov run (EMR, Neptune and loader host on) reported five failures, none on this rule | `aws_vpc_security_group_egress_rule.loader_host_https` | ACCEPTED, same pattern as `service_https` (comment in `neptune_loader_host.tf`). Port 443 only; Session Manager (ssm, ssmmessages) is reached through the NAT because this stack has no SSM interface endpoints; the neptunedata calls go to the cluster on 8182 (`loader_host_to_neptune`), not through this rule; no inbound rule; exists only while `enable_neptune_loader_host` is true (turned off in the D2 scaling apply). Endpoint-only alternative (estimate): two interface endpoints (ssm, ssmmessages; no ec2messages) in the two app subnets, about 4 x 0.01 = 0.04 USD per hour plus about 0.01 USD per GB, about 8 times the host's own 0.005 USD per hour, plus an ingress rule on the endpoint security group and changes to the `enable_interface_endpoints` gate |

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
   disks), so plan.sh needs `--accept-destroy 'aws_kms_key.emr[0]'`. In dev this week (Phase 15)
   the gates go off in two applies, P10T on Thursday and P15 after B version 2 (run-window table).
6. Course teardown: `cleanup_mode = true` (course only), apply, then
   `infra/scripts/cleanup/cleanup.sh --env course --mode plan-destroy` and a human-run apply of
   that saved plan.
