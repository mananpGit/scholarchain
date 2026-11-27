# Neptune window runbook (dev): experiments D1, D2, F

**Every step in this runbook is performed by a human. Agents perform none of these steps**: no
commit, plan, apply, image build or push, roll, upload, load, Session Manager session, experiment
run, task stop, video recording, publish, or teardown.

Scope: the Phase 15 run window against the dev runtime stack. Neptune and the temporary loader
host are on only in the Neptune window (Thursday). The API service, ingress and NAT are on from
the turn-on at Z; this week they stay on overnight after Thursday's P10T-i and go off at Friday's
P15-i, after B version 2 (section 7; README:582-586). Ceiling: 5 USD combined for Neptune, NAT,
the service and the loader host (human-approved; D1, D2 and F manifests, "preconditions"); the
overnight keep: section 8. Model (LLM) cost is budgeted separately in each manifest
(`resource_limits.est_model_cost_cap_usd`).

Plan expectations for every apply in this window are in the runtime README,
[`infra/terraform/runtime/README.md`](../../infra/terraform/runtime/README.md), section "Expected
plan counts", subsection "Phase 15 run-window applies, dev" (rows P1 to P11, including the
this-week teardown rows P10T-i, P10T-ii, P15-i and P15-ii; README:594-614; derived from source,
not from a real plan).

Human decisions applied:

- B1 (a): the graph is loaded from a temporary loader host in the VPC, reached through SSM
  Session Manager only (`infra/terraform/runtime/neptune_loader_host.tf`; README "Neptune loader
  host").
- B2 (b): one content commit X with everything; one approval commit Z approving A, B, H, D1, D2
  and F together (approved_commit = X); the image is built and pushed at Z, image_tag = Z, and the
  service is rolled with `deploy.sh --phase roll` (image_tag == HEAD == Z at turn-on; HEAD has
  since moved, see option (i)).
- Neptune timing (Phase 15): Neptune and the loader host go on in their own apply AFTER A, B and
  H, immediately before the Neptune window, and are torn down the same day. Never overnight and
  never during the EMR runs. They are not part of the turn-on apply at Z.
- F1 (c): no final Neptune snapshot at teardown, intended; the graph is rebuilt from the load files.
- Order: turn-on at Z; A (EMR on, EMR off); B (EMR on, EMR off); H; Neptune-on apply; D1, then D2
  (restore max capacity 1 and CPU target 60, confirm running = 1), then F; demo video; teardown.
  This week (human schedule decision; README:582-586): Thursday P6, D1, D2 (P7, P8), F, video,
  then P9 -> P10T-i (Neptune off; ingress, service and NAT kept overnight) -> roll -> smoke -> P11
  (section 7.2). Friday: P4 -> B version 2 -> P5 -> P11 -> P15-i -> P11 (section 7.3a).
- Option (i): no commit from the image build at Z to the end of the whole run window. Raw and
  redacted results stay in the data root; one publish commit follows the window (section 10;
  this week: see section 10, This week).
  Amended by human decision (Phase 15): the human accepted fix commits during the window
  (67ae57a, the EMR service-role fix, and the A fix), so HEAD is no longer Z (steps 1.2 and 4.1a).
- After each EMR run only enable_emr is turned off. Neptune and the loader host (if still on) go
  off at Thursday's P10T-i (section 7.2); the service, ingress and NAT go off at Friday's P15-i,
  after B version 2's P5 and its drift check (section 7.3a; README:609). create_emr_bucket stays
  true.

Run-window experiments: A (a-emr-spark-min-capacity-dev), B (b-emr-spark-scaleout-dev),
H (h-hadoop-local-export, `experiments/manifests/h-hadoop-local-export.json`, a local run),
D1 (d1-query-load-1task-dev), D2 (d2-scaling-observation-dev), F (f-task-recovery-dev).

## 1. Preconditions

**1.1** Commits (human), in this order (B2 (b)):

- Content commit X: every pending change (`infra/terraform/runtime`, the experiment manifests and
  runners, docs). The tree is clean after it.
- Approval commit Z: approves A, B, H, D1, D2 and F together, each approval block naming X
  (each manifest's operator step "0 approval and image (once, for all six manifests)";
  `scripts/run-experiment.sh:26-43`).
- `modules/`, `project/`, `build.sbt` and `packaging/` are unchanged between each manifest's
  git_commit_under_test and Z: the runners accept a deployed image built at Z only then
  (`experiments/collectors/sc_exp.py`, `same_production_code` and `PRODUCTION_PATHS`, about lines
  417-439, called from `preflight` at about lines 557-559 and 602-606; the runner makes the same
  comparison, `scripts/run-experiment.sh` about lines 186-197, the diff at :188).

**1.2** No-commit rule (option (i)): no commit between the image build at Z and the end of the
whole window, amended by human decision (Phase 15): the human accepted fix commits during the
window (67ae57a, the EMR service-role fix, and the A fix), so HEAD is no longer Z.
`deploy.sh --phase roll` requires image_tag == HEAD (`deploy.sh:315`), so the Neptune window first
pushes an image at the then-current HEAD (step 4.1a). The runner
keeps raw results in the data root (`scripts/run-experiment.sh:68-75`), so the tree stays clean
for every run and every in-window plan (`plan.sh:93-95`).

**1.3** tfvars keys in `infra/terraform/runtime/env/dev.tfvars` (human only; git-ignored, so
editing it does not dirty the tree; `.gitignore:40`):

- Already set for the running dev service: image_tag, generation_model_id,
  snapshot_manifest_key, enable_nat = true, enable_service = true, enable_ingress = true.
  UNKNOWN: current values; the human checks them.
- Window keys: image_tag (Z at step 2.2, then HEAD at step 4.2, step 4.1a), create_emr_bucket (true from step 2.2), enable_emr and
  the A/B EMR keys (A and B only; their manifests' parameters.tfvars), enable_neptune and
  enable_neptune_loader_host (step 4.2), neptune_deletion_protection (true until teardown),
  ecs_service_max_capacity, ecs_cpu_target_percent.
- ecs_service_max_capacity = 1 (default) at all times except the D2 sub-window (step 6.2).
- neptune_loader_grant = false (already set, human decision Phase 15): only the loader host role
  can start, poll, list or cancel load jobs in dev.

**1.4** Cost ceiling: section 8. Project spend limit: README "Project spend limit". UNKNOWN:
whether the forecast-based control would act during the window; the human decides before step 2.

**1.5** Operator environment (human shell only): AWS_PROFILE, AWS_REGION=us-east-2,
SCHOLARCHAIN_EXPERIMENT_API_KEY and SCHOLARCHAIN_SMOKE_API_KEY (from Secrets Manager), the
storage-loader profile for the upload (storage-engineer, Phase 15), and the
session-manager-plugin for `aws ssm start-session`. Tools: python3 (3.9+), aws CLI v2,
terraform, jq, git, shasum, sbt, docker.

**1.6** Who does what: the human does every step. Authors: infra-engineer (Terraform, plan.sh,
deploy/rollback/smoke scripts, run-experiment.sh, loader host), storage-engineer (load files and
loader commands), experiment-engineer (manifests, runners, publish_raw.py).

**1.7** Nobody else uses the dev API during the window.

**1.8** Who can act as the loader host role (README "Neptune loader host", "Who can act as the
host role"): ssm:StartSession holders on the instance; ssm:SendCommand (Run Command) or Automation
holders, because Run Command still reaches the agent over ssmmessages; and holders of
iam:PassRole on the role with ec2:RunInstances or ec2:AssociateIamInstanceProfile. No role in
the stack grants these. Administrator identities outside the stack: the human's CLI user
(AdministratorAccess, detached at project end) and the organisation-provided
AccountFullAccessRole (accepted risk). Session Manager session logging is not configured
(accepted): host actions show only as StartSession events in CloudTrail.

## 2. Turn-on at Z (Neptune OFF)

**2.1** Build and push the image at Z (HEAD == Z, clean tree):
`infra/scripts/deploy/deploy.sh --env dev --phase push` (`deploy.sh:8-13`).

**2.2** dev.tfvars: image_tag = Z and create_emr_bucket = true (README "EMR run sequence", step 1).
enable_neptune and enable_neptune_loader_host stay false.

**2.3** Plan: `infra/scripts/deploy/plan.sh --env dev`. Expected: README "Phase 15 run-window
applies, dev", row P1 (task-definition replacement; the EMR bucket set if not yet applied; any
committed change not yet applied). No Neptune, loader-host or EMR cluster resource; no stateful
destroy.

**2.4** Apply the saved plan (human). UNKNOWN: the exact apply command for a saved plan; the
human's established procedure applies.

**2.5** Roll: `infra/scripts/deploy/deploy.sh --env dev --phase roll`; verify:
`infra/scripts/deploy/deploy.sh --env dev --phase verify` (`deploy.sh:14-19`).

**2.6** Smoke: `scripts/smoke-test.sh --env dev` with SCHOLARCHAIN_SMOKE_API_KEY set (no LLM call).

## 3. EMR runs A and B, then H (Neptune OFF)

**3.1** A, then B. Human decision Phase 15: A and B each get their own EMR-on and EMR-off pair and
never share a cluster. After every run, in this order: the human deletes the EMR-created
service VPC endpoint by hand (README "After an emr-spark-8.x run"), then applies EMR-off, and
then, for B only, a fresh EMR-on. Follow README "EMR run sequence" and each manifest's
operator_commands (A: steps 5b, 7, 18 and 19; B: steps 3b, 5, 11 and 12). Plan expectations:
README "Phase 15 run-window applies, dev", rows P2 and P3 (A), P4 and P5 (B), and P11 (drift
check after each EMR-off). Neptune and the loader host stay off throughout.

All configured and documented writes to the EMR bucket use the storage key (infra/terraform/runtime/emr.tf:96, :235, :345-346); `aws_kms_key.emr` encrypts only cluster disks (emr.tf:239). A step that explicitly names another KMS key could still write under it, so never set an explicit KMS key on a write to the EMR bucket (human decision Phase 15). EMR-off puts the EMR key into a 7-day pending deletion (infra/terraform/runtime/kms.tf:140); CancelKeyDeletion within that window recovers it.

Spend limit (human decision Phase 15): each of A's and B's EMR-on and EMR-off pairs raises the project spend limit and restores it to 25 USD inside the pair (A operator steps 5 and 20b, B operator steps 3 and 13b; README "Project spend limit"), so the limit is 25 USD whenever no cluster is being watched. If raising and restoring turns out slow on the day, one raise covering both runs is allowed only when A and B are done in the same sitting.

**3.2** H: h-hadoop-local-export.json operator_commands (a local run).

## 4. Neptune-on apply

**4.1** GO/NO-GO (decision rule, not a step): start the Neptune-on apply only if the rest of the
Neptune window (load, D1, D2, F, video and teardown; section 8 hours) fits in the same day.
Otherwise do not turn Neptune on that day. Neptune never runs overnight.

**4.1a** Image at the current HEAD (human decision, Phase 15): on the morning of the Neptune
window, push the image at the then-current HEAD:
`infra/scripts/deploy/deploy.sh --env dev --phase push`. The tree must be clean at HEAD for
`--phase push` (`deploy.sh:8-13`). The scan wait may exit 4 (the known issue); then run the
by-digest scan check (form from `records/deployments/phase14-dev-77d3376.md:176`, which also
gives the repository name):

```
aws ecr describe-image-scan-findings --region us-east-2 --repository-name <ECR repository> --image-id imageDigest=<linux/arm64 image manifest digest printed by the push>
```

It must show COMPLETE with 0 CRITICAL (the deploy.sh rule, `infra/scripts/deploy/deploy.sh:296-297`).
Set image_tag = HEAD in the same tfvars edit as enable_neptune and the loader host (step 4.2).

**4.2** dev.tfvars: image_tag = HEAD (step 4.1a), enable_neptune = true and
enable_neptune_loader_host = true, in one edit (enable_nat is already true).

**4.3** Plan: `infra/scripts/deploy/plan.sh --env dev`. Expected: README "Phase 15 run-window
applies, dev", row P6:

- add, Neptune (7): aws_neptune_subnet_group.this[0], aws_neptune_cluster.this[0],
  aws_neptune_cluster_instance.primary[0], aws_iam_role.neptune_load[0],
  aws_iam_role_policy.neptune_load[0], aws_cloudwatch_metric_alarm.neptune_cpu[0],
  aws_cloudwatch_metric_alarm.neptune_memory[0];
- add, loader host (8): aws_iam_role.neptune_loader_host[0],
  aws_iam_role_policy.neptune_loader_host[0] (one inline policy: the Session Manager minimum and
  the neptune-db grant; no managed-policy attachment), aws_iam_instance_profile.neptune_loader_host[0],
  aws_security_group.neptune_loader_host[0], aws_vpc_security_group_egress_rule.loader_host_https[0],
  aws_vpc_security_group_egress_rule.loader_host_to_neptune[0],
  aws_vpc_security_group_ingress_rule.neptune_from_loader_host[0],
  aws_instance.neptune_loader_host[0];
- replace: aws_ecs_task_definition.services[0] (the Neptune endpoint in the environment, and
  the image at HEAD from step 4.1a). Only this replacement shows as a destroy (1 add + 1 destroy, even with
  skip_destroy); nothing else is destroyed;
- so about 16 adds and 1 destroy;
- change in place: aws_iam_role_policy.ecs_task; the CloudWatch dashboard if create_dashboard is on;
- NOT in the plan in any form: aws_iam_role_policy.loader_neptune_load[0] (neptune_loader_grant =
  false in dev.tfvars, human decision Phase 15; the human states that dev Neptune has not been on
  in the runtime stack, to their knowledge), any EMR resource, any stateful destroy.

Any row may also show the known perpetual task-definition replacement (README "Known issue:
perpetual task-definition replacement"). `deploy.sh --phase verify` fails after any apply that is
not followed by a roll, because Terraform's task-definition revision moves ahead of the running
one. So after P7, P8 and P9 use smoke (`scripts/smoke-test.sh --env dev`), not verify.

**4.4** Apply the saved plan (human).

**4.5** Roll to the Neptune revision: `infra/scripts/deploy/deploy.sh --env dev --phase roll`
(image_tag == HEAD), then `--phase verify` (1 desired and 1 running task).

## 5. Loading the graph into Neptune (loader host)

**5.1** Load files (confirmed by storage-engineer, Phase 15): 10 CSVs whose SHA-256 values match
load-report.json, prepared at commit 48c1691d9743cca50606dd6aa1e8a9d19e3dee6f, 14,464 nodes and
53,976 edges (the same as Phase 7, `docs/agent-runs/phase-07/neptune-burst-evidence.md:6-10`).

**5.2** Upload (storage-loader profile): choose a fresh `run-<hex>` and confirm it is absent under
the load-source prefix first; upload nodes/ and edges/ only (never load-report.json or
provenance/); expect 10 objects, 18,272,109 bytes in total.

The storage-loader profile has PutObject under `graph/*` and KMS GenerateDataKey via S3. The bucket defaults to SSE-KMS with the storage key and Bucket Key, so no `--sse` flags are needed, and the default applies. Versioning is on.

`aws s3 cp` has no no-clobber flag, so use a fresh run ID and check that it is absent first:

```
RUN=run-$(openssl rand -hex 8)
aws s3 ls --region us-east-2 "s3://<artifact-bucket>/graph/neptune-load/$RUN/"; echo "exit=$?"
```

Expect no output and exit=1. If anything is listed, generate a new RUN and do not proceed.

```
aws s3 cp --region us-east-2 --recursive --exclude "*" --include "*.csv" <prep-dir>/nodes/ "s3://<artifact-bucket>/graph/neptune-load/$RUN/nodes/"
aws s3 cp --region us-east-2 --recursive --exclude "*" --include "*.csv" <prep-dir>/edges/ "s3://<artifact-bucket>/graph/neptune-load/$RUN/edges/"
aws s3 ls --region us-east-2 --recursive --summarize "s3://<artifact-bucket>/graph/neptune-load/$RUN/"
```

Expect 10 objects, sizes as in the table below, and a total of 18,272,109 bytes. Record `$RUN`.

| File | Bytes | Rows |
| --- | --- | --- |
| nodes/institution.csv | 9,780 | 59 |
| nodes/researcher.csv | 940,836 | 1,417 |
| nodes/topic.csv | 24,453 | 129 |
| nodes/venue.csv | 242,217 | 1,056 |
| nodes/work.csv | 3,096,042 | 11,803 |
| edges/affiliated_with.csv | 14,502 | 104 |
| edges/authored.csv | 3,337,174 | 24,003 |
| edges/coauthored_with.csv | 8,985,106 | 17,763 |
| edges/has_topic.csv | 34,741 | 261 |
| edges/published_in.csv | 1,587,258 | 11,845 |

Node files total 4,313,328 bytes and 14,464 rows. Edge files total 13,958,781 bytes and 53,976 rows. Do not upload load-report.json or provenance/ under the load source, or Neptune will try to load them. Do not set `mode=NEW` or reuse a run prefix.

`<prep-dir>` is the local neptune-prep directory under the human's scholarchain-data directory that holds the prepared files (prep commit 48c1691d9743cca50606dd6aa1e8a9d19e3dee6f). `<artifact-bucket>` is the runtime artifact bucket (Terraform variable artifact_bucket_name); the load-source prefix is graph/neptune-load/ (default of neptune_load_source_prefix).

**5.3** Loader host access (Session Manager only):

- Prerequisite: the session-manager-plugin is installed on the human's machine.
- Read the Terraform outputs neptune_loader_host_instance_id, neptune_bulk_load_role_arn and
  neptune_endpoint. The two loader outputs are null while the loader host (or Neptune) is off;
  read them only after the Neptune-on apply. No script reads them.
- Registration check (before any load): `aws ssm describe-instance-information` lists the
  instance ID with PingStatus Online. If it is not listed, or not Online after a few minutes,
  STOP and report. The host role holds only the documented Session Manager minimum
  (no AmazonSSMManagedInstanceCore, no ec2messages): ssmmessages CreateControlChannel,
  CreateDataChannel and OpenControlChannel on "*", ssm:UpdateInstanceInformation on this
  account's EC2 instances (instance/\*), and ssmmessages:OpenDataChannel on this account's
  sessions (session/\*). After the NAT path and the agent version, the instance/\* scoping is the
  first suspect. The fix is a reviewed revert of that resource to "*"; never widen the role
  silently.
- Open a session with `aws ssm start-session --target <neptune_loader_host_instance_id>` only.
  Never use `aws ssm send-command`. If the session cannot open a data channel, STOP and report:
  the session/\* scoping of ssmmessages:OpenDataChannel is the suspect, and the fix is a reviewed
  revert of that resource to "*".
- In the session, check `aws --version` (2.13 or later) and `aws neptunedata start-loader-job help`.
- Session Manager session logging is not configured: nothing records what is typed on the host.

**5.4** Load nodes first, then edges only after the nodes job reports LOAD_COMPLETED
(iamRoleArn from output neptune_bulk_load_role_arn; endpoint from neptune_endpoint).

Run on the host, one line (nodes job):

```
aws neptunedata start-loader-job --region us-east-2 --endpoint-url https://<neptune_endpoint>:8182 --source s3://<artifact-bucket>/graph/neptune-load/run-<hex>/nodes/ --format opencypher --iam-role-arn <rt-neptune-bulk-load-role-arn> --s3-bucket-region us-east-2 --mode AUTO --parallelism MEDIUM --fail-on-error --update-single-cardinality-properties --queue-request --user-provided-edge-ids
```

The edges job is identical with `.../run-<hex>/edges/`. The response holds `payload.loadId`. Record it. Start the edges job only after the nodes job reports LOAD_COMPLETED with zero errors. To queue it early instead, append `--dependencies <nodesLoadId>` by hand. Do NOT point a job at a prefix that holds load-report.json or provenance/. IAM authentication is on: `aws neptunedata` on the host signs automatically with the instance-role credentials. Use the cluster endpoint host name, not an IP; TLS on 8182 is required.

`run-<hex>` is the `$RUN` recorded at upload. `<rt-neptune-bulk-load-role-arn>` is the Terraform output neptune_bulk_load_role_arn, and `<neptune_endpoint>` is the output neptune_endpoint (step 5.3).

```
aws neptunedata get-loader-job-status --region us-east-2 --endpoint-url https://<neptune_endpoint>:8182 --load-id <loadId> --details --errors --errors-per-page 10
```

Running statuses are LOAD_NOT_STARTED, LOAD_IN_PROGRESS and LOAD_IN_QUEUE. Done with zero errors means all of these hold:

- `overallStatus.status` = `LOAD_COMPLETED`
- `parsingErrors` = 0, `datatypeMismatchErrors` = 0, `insertErrors` = 0
- `totalDuplicates` = 0 on a fresh cluster
- with `--errors`, `errors.errorLogs` is empty

Phase 7 reference, the same counts and commit: nodes totalRecords 146,634 and edges 285,956, all error counts 0. totalRecords counts property values, not rows.

An AccessDeniedException just after the apply may be IAM propagation (up to 10 minutes); wait and
retry.

**5.5** Counts (read only, from the host):

```
aws neptunedata execute-open-cypher-query --endpoint-url https://<neptune_endpoint>:8182 --open-cypher-query "MATCH (n) RETURN count(n)"
```

-> 14,464

```
aws neptunedata execute-open-cypher-query --endpoint-url https://<neptune_endpoint>:8182 --open-cypher-query "MATCH ()-[r]->() RETURN count(r)"
```

-> 53,976

**5.6** Node IDs (confirmed present by storage-engineer, Phase 15): res:fa538e035c343c75ca6998db03dd2589
(the D1/D2 precheck node), res:2df02aa6706df6d6e840fe05dba9e7e3, res:8addd2c06b39d1e6f95769009a6bd33f,
work:e2d49ca4955650e793ca2519ce9a0b49, work:7989dfe7d5fb40acf107bb766c719e4a. The D1 and D2
preflights also read the precheck node: the check "graph read of precheck_node_id is 200
(Neptune reachable and loaded)" requires HTTP 200 (`experiments/collectors/sc_exp.py`,
`preflight`, about lines 681-685), and a failed preflight ends the run with exit 3 before any
paid call (`load-tests/query-load/run.py`, header lines 11-14 and about lines 345-351).

**5.7** Smoke after the load: `scripts/smoke-test.sh --env dev` with SCHOLARCHAIN_SMOKE_API_KEY set
(no LLM call; graph readiness is 5.5 and 5.6).

**5.8** The loader host stays on until the D2 scaling apply (step 6.2), which turns it off in the
same apply (README "Neptune loader host", step 7): its removal touches only its own resources
(instance, role, inline policy, instance profile, security group and its two egress rules) and
its one ingress rule on the Neptune security group. If the D1 preflight shows a load problem,
keep the host for a reload instead.

## 6. Experiments, in order (no commits; results stay in the data root)

**6.1** D1 (max capacity 1): d1-query-load-1task-dev.json operator_commands: check, run 1, derive
run 1, run 2 (reproduction), compare. Max wall 3,600 s per run.

**6.2** D2 (scaling sub-window), after D1:

- dev.tfvars: ecs_service_max_capacity = 2, ecs_cpu_target_percent = 20, and
  enable_neptune_loader_host = false; plan; expected: README "Phase 15 run-window applies, dev",
  row P7; apply. A scale change above 1 task: the human approves its cost.
- d2-scaling-observation-dev.json operator_commands: check, run 1, wait at least 30 minutes at
  1 task, run 2 (reproduction); derive.
- Restore, always: ecs_service_max_capacity = 1 and ecs_cpu_target_percent = 60; plan (row P8);
  apply; confirm desired = running = 1 and scalable target max 1 (the read-only command in the
  D2 manifest "restore_after_run").

**6.3** F last (single task): f-task-recovery-dev.json operator_commands: check, run, the human-only
inject step once per repetition after READY FOR INJECTION, derive, reproduction.

**6.4** Demo video (human only; placement: human decision): after F and before teardown, while
Neptune and the service are still on.

## 7. Teardown (Neptune the same day; this week service, ingress and NAT on Friday)

**7.1** Apply 1: dev.tfvars neptune_deletion_protection = false; plan; expected: README row P9 (one
in-place change of aws_neptune_cluster.this[0]: deletion_protection true -> false,
skip_final_snapshot false -> true, backup_retention_period 7 -> 1); apply. As intended
(F1 (c)), the removal in 7.2 takes no final snapshot; the graph is rebuilt from the load files
if needed (neptune.tf header).

**7.2** Apply 2. Which README row applies depends on what runs after the window (README
"Phase 15 run-window applies, dev", lead-in, README:580-592). Row and line references below are
to `infra/terraform/runtime/README.md`.

This week (human schedule decision): Thursday runs **P10T-i** (README:607, ingress kept). Neptune
goes off the same day; NAT, the dev service and ingress stay on overnight for B version 2 on
Friday.

- dev.tfvars: enable_neptune = false, enable_neptune_loader_host = false (if still on);
  enable_service, enable_ingress and enable_nat stay true; image_tag and create_emr_bucket kept.
- Plan:

  ```
  infra/scripts/deploy/plan.sh --env dev --accept-destroy 'aws_neptune_cluster.this[0]' --accept-destroy 'aws_neptune_cluster_instance.primary[0]'
  ```

- Expected: README row P10T-i, 1 / 1 / 8 (Neptune 7 plus the task-definition replacement, which
  is already counted; 8 more destroys if the loader host is still on). Destroy the Neptune 7,
  replace `aws_ecs_task_definition.services[0]` (the Neptune endpoint reverts to the
  placeholder), change in place `aws_iam_role_policy.ecs_task` (README:741-743).
- Must NOT appear (README:743-748): any service, ingress or NAT resource, any EMR resource or
  `aws_kms_key`, the EMR bucket set, storage-stack resources, ECR, secrets, QueryAudit,
  `loader_neptune_load[0]`, or a change to `aws_vpc_endpoint.s3`. If any of these shows, do not
  apply (section 9).
- Apply (human).
- Roll (human decision): `infra/scripts/deploy/deploy.sh --env dev --phase roll`
  (`infra/scripts/deploy/deploy.sh:14-16`, usage :61). Reason: the running service ignores
  `task_definition` and keeps the revision it was rolled to (README:845-846), which points at the
  Neptune endpoint just destroyed; the roll moves it to the new revision with the placeholder
  endpoint. The roll requires image_tag == HEAD (`deploy.sh:315`): image_tag is the HEAD pushed at
  step 4.1a, so this holds only if nothing was committed since; otherwise it refuses with exit 3
  (`deploy.sh:25`, :315) and nothing is rolled: stop and ask infra-engineer. The roll also needs a
  committed, clean tree (`deploy.sh:96-98`; every phase except verify refuses a dirty tree with
  exit 3); make no edits between the P10T-i apply and the roll. The roll waits for a
  stable service and then runs verify itself (`deploy.sh:330-351`).
- Smoke: `scripts/smoke-test.sh --env dev` with SCHOLARCHAIN_SMOKE_API_KEY set
  (`scripts/smoke-test.sh:41`; no LLM call; never `--base-url`, which the script refuses,
  `scripts/smoke-test.sh:81`). Do not use `deploy.sh --phase verify` as the check after P10T-i:
  after an apply not followed by a roll it fails on the revision alone, and the smoke test is the
  check of the running service (README:847-856).
- Then the P11 drift plan: `infra/scripts/deploy/plan.sh --env dev` (no tfvars change; README:611,
  notes README:688-690).

Not chosen this week: P10T-ii (README:608, ingress off overnight, 1 / 2 / 29, followed by P15-ii
on Friday, README:610).

Pattern for weeks with nothing after the window (not applied this week): **P10** (README:606, notes
and destroy list README:714-720). enable_neptune, enable_service, enable_ingress and enable_nat all
false (and enable_neptune_loader_host = false if still on), with the same plan command as above.
Expected about 1 / 1 / about 41 (derived: Neptune 7 + service 9 + ingress 21 + NAT 3 = 40, plus the
task-definition replacement; earlier text said about 42, which the code does not support;
approximate, README:606). NAT can go off only together with the service (ecs.tf:224-227).

**7.3** After Thursday's P10T-i: no Neptune and no loader host. The ECS service, the API (ingress)
and NAT stay on overnight, at an estimated 0.10 USD per hour from P10T to P15, with ingress billed
per request (README:767-769). The EMR bucket remains. Neptune still never runs overnight.

**7.3a** Friday morning (human schedule decision): P4 (B version 2 EMR on), the B version 2 run, P5
(EMR off), P11 (drift check), then **P15-i** (README:609), then P11 again (README:611). Follow B
operator_commands (`experiments/manifests/b-emr-spark-scaleout-dev.json`) for every step of the
run: it also covers the steps this list omits, the spend-limit raise before P4 (B operator step 3)
and its restore after P5 and the drift check (step 13b), and the hand deletion of the EMR-created
service VPC endpoint before P5 (step 11; section 3.1).

- Run P15-i only after B version 2's P5 and its drift check. With enable_emr = true the cluster
  precondition requires NAT (emr.tf:370-373), and NAT can go off only together with the service
  (ecs.tf:224-227) (README:759-761).
- dev.tfvars: enable_service = false, enable_ingress = false, enable_nat = false; image_tag and
  create_emr_bucket kept.
- Plan: `infra/scripts/deploy/plan.sh --env dev` (no `--accept-destroy`).
- Expected: README row P15-i, 0 / 0 / 33 † (service 9 + ingress 21 + NAT 3). † means the known
  perpetual task-definition replacement may also show and is not in the count (README:616-619).
  Groups: README:721-740. P10T-i plus P15-i destroy the same 41 as P10 (README:736).
- Must NOT appear (README:761-764): any EMR resource or `aws_kms_key`, the EMR bucket set, any
  Neptune or loader-host resource, `aws_ecs_task_definition` other than the † replacement,
  `aws_iam_role_policy.ecs_task`, storage-stack resources, ECR, secrets, QueryAudit, a change to
  `aws_vpc_endpoint.s3`, or any stateful destroy.
- Apply, then the P11 drift check.

Afterwards: no ECS service, no API, no NAT, no Neptune, no loader host; the EMR bucket remains.

**7.4** S3 gateway endpoint drift check: a new plan shows no change to aws_vpc_endpoint.s3 (README
"Check on the first EMR run", review M2).

## 8. Cost

Rates (us-east-2; estimates): Neptune db.t4g.medium about 0.10 USD/h (D1 manifest, assumed);
loader host t4g.nano + 8 GiB gp3 about 0.005 USD/h; NAT + public IPv4 about 0.05 USD/h; one
Fargate task about 0.05 USD/h; a second task in D2 about 0.05 USD/h; API Gateway, DynamoDB,
CloudWatch, Neptune I/O and storage cents.

Neptune and the loader host bill only from the Neptune-on apply (step 4.4) to teardown (7.2).
Hours by step:

| Step | Bound | Hours, expected (estimate) | Hours, worst case |
| --- | --- | --- | --- |
| Neptune creation, roll, upload, load, counts, smoke | UNKNOWN (Phase 7 loader jobs: 26 s and 50 s, measured) | about 0.5 (UNKNOWN) | UNKNOWN; 1.0 assumed |
| D1, 2 runs | max_wall 3,600 s each (D1 manifest) | about 1.0 | 2.0 |
| D2, 2 runs plus at least 30 min at 1 task, scaling and restore applies | max_wall 6,000 s each (D2 manifest); applies UNKNOWN | about 2.5 to 3.0 | 3.33 + 0.5 + applies (UNKNOWN; 0.5 assumed) = 4.33 |
| F, 2 runs | max_wall 7,200 s each (F manifest) | about 2.0 | 4.0 |
| Demo video | UNKNOWN (human decision) | UNKNOWN; 0.5 assumed | UNKNOWN; 1.0 assumed |
| Teardown, two applies | UNKNOWN | about 0.5 (UNKNOWN) | UNKNOWN; 1.0 assumed |
| Neptune window total | | about 7 h | about 13 h |

Neptune and host: expected about 7 h x 0.10 = about 0.7 USD; worst about 13 h x 0.10 = about
1.3 USD (host only until D2, about 0.01 USD more). NAT and the service run from the turn-on at Z to
teardown, including A, B and H (UNKNOWN durations) at about 0.10 USD/h, plus at most about 0.08 USD
for the second D2 task. For a 16 h day, about 1.6 USD; for 20 h, about 2.0 USD. Expected total
about 2.4 to 2.8 USD; worst about 3.4 USD at 20 h; within the 5 USD ceiling. These totals end at
Thursday's P10T-i.

Sum of the expected total, addend by addend: Neptune and host about 0.7 USD (7 h x 0.10, the
first sentence of this paragraph) + NAT and service about 1.6 to 2.0 USD (16 h or 20 h day at
0.10 USD/h, the sentence before the totals) + the second D2 task at most about 0.08 USD (same
paragraph) = 0.7 + 1.6 + 0.08 = 2.38 to 0.7 + 2.0 + 0.08 = 2.78, about 2.4 to 2.8 USD. (Worst,
unchanged: 1.3 + 0.01 + 2.0 + 0.08 = 3.39, about 3.4 USD.)

Note: the "day from Z" framing above is stale for this week's split: A and B attempt 1 ran
before Thursday (`infra/terraform/runtime/README.md:583`), so they are not in Thursday's hours.

Pre-window hours (human decision, with the human's evidence): NAT and the service were on from the
turn-on at Z until Thursday. These hours are outside the window sum above and are not part of the
2.4 to 2.8 USD expected or the 3.39 USD worst totals, nor of the H_keep bound below, which
concerns the window ceiling only. Recorded separately:

| Item | Hours | Cost | Rate | Source |
| --- | --- | --- | --- | --- |
| NAT before Thursday (Nov 24: 18 h; Nov 25: 20+ h) | about 42 h | about 1.9 USD (42 x 0.045 = 1.89) | 0.045 USD/h, recalled (not checked against a price list) | Cost Explorer (human), hours only |

The figure is NAT only. The service's pre-window cost is not stated. The binding limit for these
hours is the monthly budget (see below), not the 5 USD window ceiling.

Overnight keep this week (human schedule decision): from the P10T-i apply on Thursday to the P15-i
apply on Friday, NAT, its public IPv4 and one Fargate task stay on at about 0.10 USD per hour, and
ingress bills per request (README:767-769). The hours are not stated in the README or this
runbook; call them H_keep (P10T-i apply to P15-i apply, including B version 2's P4, run, P5 and
P11). Overnight cost: about 0.10 x H_keep USD. Totals with it: expected about 2.4 to 2.8 + 0.10 x
H_keep USD; worst about 3.4 + 0.10 x H_keep USD. Against the 5 USD ceiling, the worst case stays
within it while 0.10 x H_keep <= 5 - 3.4 = 1.6 USD, that is H_keep <= 16 h. The B manifest puts
the overnight keep outside its own cost model
(`experiments/manifests/b-emr-spark-scaleout-dev.json:333`, spend_limit_note).
Human decision: the 5 USD ceiling covers the overnight keep only if H_keep <= 16 h, and that is
accepted as written; the real H_keep is not yet measured and is recorded after the window from
the human's timestamps. The binding limit is the monthly budget (25 USD monthly limit, same
manifest :333; README "Project spend limit"), not this ceiling.
B version 2's EMR cost is bounded by its own 6.0 USD ceiling (same manifest, :352), not by this
one.

Check afterwards (read-only), in two parts this week.

After Thursday's P10T-i, its roll, smoke and P11 (section 7.2): the service, the API (ingress)
and NAT are still up (README:607, :741-748), so their resources are expected, not leftovers.

- No Neptune cluster or instance; no snapshot expected (F1 (c)); automated backups of the deleted
  cluster (UNKNOWN whether any remain; check).
- No loader host instance; no leftover network interfaces from Neptune or the loader host.
- Expected still present: the NAT gateway and its Elastic IP, the Fargate task's network
  interface, the VPC link and the API; the service at 1 desired and 1 running task on the new
  revision (the roll's verify, `deploy.sh:17-19`, :351), and smoke passing
  (`scripts/smoke-test.sh --env dev`).
- Only the stack's S3 and DynamoDB gateway endpoints, and no EMR-created service endpoint (README
  "After an emr-spark-8.x run").

After Friday's P15-i and its P11 (section 7.3a): the service, ingress and NAT are gone
(README:609, :758-764).

- Everything in the Thursday list above that says "no" still holds.
- No NAT gateway or unattached Elastic IP; no leftover network interfaces from Fargate or the VPC
  link; no API Gateway API or VPC link; no ECS service.
- Only the stack's S3 and DynamoDB gateway endpoints, and no EMR-created service endpoint left
  from B version 2 (README "After an emr-spark-8.x run"). The EMR bucket remains.

UNKNOWN for both parts: exact read-only commands and the billing console path beyond "the Budgets
page".

## 9. Rollback or abort

- Unexpected plan content (against README rows P1 to P11, including P10T and P15), plan.sh exit 4 or 5,
  aws_iam_role_policy.loader_neptune_load[0] in any form, or any Neptune or loader-host resource in
  an apply before step 4: do not apply; discard the saved plan; ask infra-engineer.
- A failed apply: re-run plan.sh and review; never hand-delete resources.
- Roll fails: the deployment circuit breaker rolls back; then
  `infra/scripts/rollback/rollback.sh --env dev --previous` and verify.
- Loader host not Online, or start-session cannot open a data channel: STOP (step 5.3); a reviewed
  revert of the scoped Session Manager resource to "*" is the fix; never widen silently.
- Load fails (not LOAD_COMPLETED, any error count above 0, or errorLogs not empty): do not run D1
  or D2. Cancel a wrong job from the host if needed (CancelLoaderJob is granted). F may still run.
  Retry only after storage-engineer reviews the error; or tear Neptune down (7.1, 7.2).
- D2 interrupted or failed: always restore (6.2) first.
- F: exit 4 on no stop within 900 s or no recovery within 600 s (F manifest stopping_rule); confirm
  desired = running = 1 before continuing.
- The day is running out before teardown: stop starting runs (UNKNOWN: the runners' behaviour on
  interrupt; ask experiment-engineer), restore D2 if active, and tear down: on Thursday, 7.1 and
  then 7.2 (P10T-i) only, never the P10 pattern, which would remove the NAT and service that B
  version 2's P4 needs on Friday; on Friday, 7.3a. Neptune never runs overnight.
- Ceiling approached (above about 4 USD): as above.
- Any doubt: teardown first, investigate after.

## 10. After the whole run window (commit steps)

General pattern: only after the manifests' run_window steps 1-12 (sections 2 to 7 of this runbook plus the EMR runs) are done (A, B, H, the Neptune window with D1, D2 and F, the
teardown and its drift check) does anything get committed, and then in one commit. The per-run
arguments are in each experiment manifest's "post-window publish" step
(`experiments/manifests/<id>.json`, operator_commands); follow that step for every experiment.

This week (human schedule decision), three commits reach main, in this order:

- (a) Thursday's post-window publish commit: steps 1 to 4 below, as the general pattern above
  describes, after Thursday's P10T-i, its roll, smoke and P11 (section 7.2). Nothing
  reaches main before it (`experiments/manifests/b-emr-spark-scaleout-dev.json:399`, and
  run_window, :520).
- (b) The B version 2 bundle is merged into main. Before (c), on main, the human runs
  `python3 -I experiments/collectors/validate_manifest.py experiments/manifests/b-emr-spark-scaleout-dev.json`
  and requires "OK" and exit 0; it requires approval.approved = false, so it runs before (c),
  not after (B operator_commands step 0, same manifest :408-410).
- (c) B version 2's OWN approval commit on main: approval.approved = true, approved_by,
  approved_commit = the main commit that contains the bundle, cost_approved = true (same
  manifest :399 and :410). From (c) to the end of B version 2's run window nothing is committed
  and nothing may dirty the tree or move HEAD (run_window, :520).

B version 2's own results are published later, in its own single commit after its run, P5, P11,
the spend-limit restore and P15 (B operator_commands "post-run publish", same manifest :498-500).
That commit follows the same steps 1 to 4 below with B's arguments and is not part of (a) to (c).

1. Publish the raw runs, once, for every run of every experiment:

   ```
   python3 -I experiments/collectors/publish_raw.py --output <data root>/experiments/<id>/<stamp>/output [--output ...]
   ```

   - For A and B, also pass the round-4 export-bucket literal the collector redacted, with
     `--redact-literal '<the --export-bucket value from modules/spark/PHASE6-EMR-RUNBOOK.md section 4.5>'`
     or the exported SCHOLARCHAIN_REDACT_LITERALS. A run whose redaction records list a literal
     that the supplied literals do not reproduce is refused.
   - The redaction key file must be the one the runs used. It lives in the runner's data root,
     never inside the repository, with mode 600. A missing key, or one with looser permissions,
     refuses with exit 3. There is no recovery if it is lost.
   - publish_raw copies each run to `experiments/results/raw/<id>/<run>/` create-only, through a
     temporary copy that is renamed into place. It verifies every sha256, and it refuses
     (exit 3, nothing copied) on any leak, any ignored destination, or any hex string outside
     `experiments/collectors/hex_allowlist.py`. Refusals never print the value.
   - On a leak, edit nothing: follow the manifest's parameters.reredaction_route.

2. Hex acceptances, only after review. An acceptance covers one value at one place in one run:
   the run, the path in the run, the position, the HMAC of the value, and the count. Copy the
   exact object the refusal printed, either as `--accept-hex '<JSON object>'` or as one object
   per line in a file passed with `--accept-hex-file`; that file must be outside the repository.
   Do not pass `--accept-hex` for any `checksums-run*.txt` or log place without a reviewed
   acceptance entry (run, path, pos, hmac, count). Accepted values are recorded in the published
   run as PUBLISH-HEX-ACCEPTED.txt, without the value.

3. If derived outputs are to be committed: re-run the derivations against the published copies
   (they write under `experiments/results/derived/`), then run

   ```
   python3 -I experiments/collectors/publish_raw.py --check-derived experiments/results/derived --raw-root experiments/results/raw
   ```

   Point `--raw-root` at `experiments/results/raw` (published) or at a data-root `.../output/raw`
   folder. Never point it at an `.../output` folder, which also holds `originals/` (KNOWN OPEN K1,
   `experiments/collectors/KNOWN-OPEN.md`). Commit the derived outputs only if it exits 0.

4. Review `git status`, then commit `experiments/results/raw/` (and `experiments/results/derived/`
   only after step 3 passed) in ONE commit.
