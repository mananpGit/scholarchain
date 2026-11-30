# ScholarChain operations runbook

Owner: documentation-engineer. This runbook covers deployment, smoke tests, common failures, rollback, incident escalation, and cleanup. It describes the repository at commit `1782097`.

**Replay status.** No command on this page was replayed when it was written. The cloud stack is torn down: the Phase 15 human gate records "The cloud stack was torn down after the Saturday window (S7, clean drift check)" ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Overview"), and the Phase 16 human gate records "no new live window (stack torn down; cost cap)" ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), "Scope"). Every command is marked either **not replayed: needs the live stack** or **human-run, not replayed**.

**Sources.** The procedures come from the script headers under [infra/scripts/](../infra/scripts/) and [scripts/](../scripts/), the cleanup checklists, the runbooks under [docs/operations/](operations/), the Phase 14 records [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) and [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md), and [docs/agents.md](agents.md) sections 4 and 5. The scripts are owned by infra-engineer. If a script header and this page disagree, the script header wins.

**Placeholders.** `<env>` is `dev` or `staging` unless a row says otherwise. `<api-host>` is the deployed API host, which the scripts read from `terraform output service_url`. `<data root>` is the evidence root outside the repository (default `$HOME/scholarchain-data` in the wrappers). `<plan>` is a saved plan path, `<sha256>` is its checksum, and `<N>` is a task-definition revision number. No real value belongs in this file.

Related documents: [README.md](../README.md), [docs/deliverables.md](deliverables.md), [docs/version-record.md](version-record.md), [docs/architecture.md](architecture.md), [docs/data-lineage.md](data-lineage.md), [docs/api.md](api.md), [docs/service-limits.md](service-limits.md), [docs/threat-model.md](threat-model.md), [docs/evaluation.md](evaluation.md), [docs/demo-script.md](demo-script.md), [docs/release-manifest.md](release-manifest.md), and [reports/final-report.md](../reports/final-report.md).

## 0. Who runs what

From [docs/agents.md](agents.md) sections 4 and 5, and the per-agent script allowlists in `.claude/hooks/agent-policy.json`:

| Action | Who |
| --- | --- |
| `terraform plan` (through `scripts/plan.sh` or `infra/scripts/deploy/plan.sh`) | human only (am-4). deploy-engineer is denied `infra/scripts/deploy/plan.sh`. |
| `terraform apply` and `terraform destroy` | human only, outside Claude Code, against a plan the human produced and reviewed |
| Any `scripts/*.sh` wrapper | human. No agent has a Bash allow entry for `scripts/`. |
| `infra/scripts/deploy/deploy.sh` (push, roll, verify), `infra/scripts/smoke/*`, `infra/scripts/rollback/*` in `dev` or `staging` | deploy-engineer, or a human |
| Rollback, smoke and diagnose scripts during a declared incident, in `dev` or `staging` | incident-responder, or a human |
| Anything in the `course` environment (deploy, rollback, smoke, pipeline) | human only |
| EMR submission, Step Functions `start-execution`, every `--mode submit` | human only, outside Claude Code |
| `infra/scripts/pipeline/*` in `plan` or `verify` mode, `--env dev` or `--env staging` | hadoop-engineer, or a human |
| Cleanup scripts and teardown checklists | human only |
| Data deletion, schema change, IAM or security change | human, after the owner proposes it |

The deployment flow, as the script headers describe it (diagrams are Mermaid source, not rendered):

```mermaid
flowchart TD
  P["scripts/package.sh (human)"] --> PU["deploy push (human, or deploy-engineer via infra/scripts/deploy/deploy.sh)"]
  PU --> PL["scripts/plan.sh (human only)"]
  PL --> AC["scripts/deploy.sh --stage apply-command (human)"]
  AC --> AP["terraform apply of the saved plan (human only, outside Claude Code)"]
  AP --> RO["roll (human, or deploy-engineer)"]
  RO --> VE["verify (deploy-engineer or human)"]
  VE --> SM["smoke test (deploy-engineer free mode; human paid mode)"]
  SM -->|fails| RB["rollback --to-revision N (deploy-engineer or human)"]
```

## 1. Deployment

Order from the header of [scripts/deploy.sh](../scripts/deploy.sh). Prerequisites from the same header: a clean checkout; git, jq, shasum, terraform, aws CLI v2 and curl, plus docker and sbt for the push; and AWS credentials (`AWS_PROFILE`) for the deploy role or an administrator. Secret values are set in AWS Secrets Manager by a human, and the git-ignored `infra/terraform/runtime/env/<env>.tfvars` is edited by a human ([records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) section 11, steps 2 and 4). No agent reads or edits tfvars files.

| Step | Command | Who | Replay |
| --- | --- | --- | --- |
| 1 | `scripts/package.sh` (builds the job jars and the services image for HEAD; no cloud call) | human | human-run, not replayed |
| 2 | `scripts/deploy.sh --env <env> --stage push` (delegates `infra/scripts/deploy/deploy.sh --env <env> --phase push`) | human. deploy-engineer may run the delegated `--phase push` in dev or staging. | human-run, not replayed; needs the live stack |
| 3 | `scripts/plan.sh --env <env>` | human only | human-run, not replayed |
| 4 | `scripts/deploy.sh --env <env> --stage apply-command --plan-file <plan> --approved-plan-sha256 <sha256>` (verifies the plan and its record, then prints the apply command) | human | human-run, not replayed |
| 5 | Run the printed apply command | human only, outside Claude Code | human-run, not replayed |
| 6 | `scripts/deploy.sh --env <env> --stage roll --plan-file <plan> --approved-plan-sha256 <sha256>` (delegates `--phase roll`) | human. deploy-engineer may run the delegated `infra/scripts/deploy/deploy.sh --env <env> --phase roll`. | not replayed: needs the live stack |
| 7 | `infra/scripts/deploy/deploy.sh --env <env> --phase verify` (read-only) | deploy-engineer or human | not replayed: needs the live stack |
| 8 | Smoke tests, section 2 | see section 2 | not replayed: needs the live stack |

- **The approval.** The human types the sha256 of the plan they reviewed. `scripts/deploy.sh` refuses unless the plan file's sha256 equals `--approved-plan-sha256` and the plan record names the same sha256, commit = HEAD, stack `runtime`, the same env, and no refused stateful change (script header).
- **Refusals.** A dirty tree in every stage, and any `--env` other than `dev` or `staging`. `course` is run by a human through `infra/scripts/deploy/deploy.sh` directly (script header).
- **Exit codes** (`scripts/deploy.sh`): 0 ok, 2 usage, 3 refused precondition, 4 deploy failed, 5 verification failed, 124 wall-clock limit.
- **Evidence** goes to `<data root>/deploy/<git sha>/<env>/`, outside the repository.
- **Last recorded deployment.** Phase 14, env dev, commit `77d3376`, task-definition revision 3, outcome DEPLOYED ([records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md); [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md)). In that deployment the human ran push, plan, apply, roll and the paid smoke runs, and deploy-engineer ran only verify and two free smoke runs (deployment record, section 2). No later deployment record exists under `records/deployments/`.
- **Phase 15 windows.** The Phase 15 experiment windows used their own human-run procedures: [docs/operations/neptune-window-runbook.md](operations/neptune-window-runbook.md) and [docs/operations/saturday-window-runbook.md](operations/saturday-window-runbook.md). Both state that a human performs every step and agents perform none.

### 1.1 Bounded pipeline (EMR)

| Command | Who | Replay |
| --- | --- | --- |
| `infra/scripts/pipeline/run-bounded-pipeline.sh --env <env> --mode plan` or `--mode verify` | hadoop-engineer (dev or staging), or a human | not replayed: needs the live stack |
| `infra/scripts/pipeline/emr-hadoop-smoke.sh --env <env> --mode plan` or `--mode verify` | hadoop-engineer (dev or staging), or a human | not replayed: needs the live stack |
| `scripts/run-bounded-pipeline.sh --env <env> --mode plan` or `--mode verify` | human (no agent may run the wrapper in any mode) | human-run, not replayed |
| any `--mode submit` | human only, outside Claude Code | human-run, not replayed |

- The `scripts/run-bounded-pipeline.sh` header states that the delegated script refuses `submit` in code today (`SUBMIT_ENABLED=false`), and that the wrapper also requires `--confirm-human-submit`.
- The `emr-hadoop-smoke.sh` header states that `submit` is "REFUSED FOR NOW", and lists four conditions that must hold before any EMR run.
- Hadoop MapReduce ran only locally (Phase 15 human gate, "Human decisions": "Hadoop MapReduce ran only locally").

## 2. Smoke tests

| Mode | Command | Who | What it checks (from the script headers) | Replay |
| --- | --- | --- | --- | --- |
| Free | `infra/scripts/smoke/smoke-test.sh --env <env>` | deploy-engineer, incident-responder, or a human | `GET /healthz` 200, `GET /readyz` 200, `POST /v1/query` without a key and with a wrong key 401, an evidence path with a wrong key 401, base URL is https. With `SCHOLARCHAIN_SMOKE_API_KEY` set by a human: `/metrics`, an evidence path-traversal 400 or 404, invalid JSON 400. No LLM call. | not replayed: needs the live stack |
| Free, wrapper | `scripts/smoke-test.sh --env <env>` | human | the delegated checks, plus `GET /v1/jobs/job_<32 zeros>` 404 `JOB_NOT_FOUND` (needs the key) | human-run, not replayed |
| Paid | `scripts/smoke-test.sh --env <env> --with-llm-query` | human (the key is read from Secrets Manager into `SCHOLARCHAIN_SMOKE_API_KEY`) | one async query, an idempotent replay, the result poll, and the first cited evidence ID fetched. The header estimates the cost at no more than USD 0.10 per run (an estimate, not measured). | human-run, not replayed |

- `--base-url` is refused for every agent. The URL is the one Terraform resolves for `--env`, that is `https://<api-host>`. A human smoke-tests any other URL ([docs/agents.md](agents.md) section 4, "Deployment").
- `course` is refused by both smoke scripts for agents. A human runs smoke tests against `course`.
- Exit codes: 0 all passed, 2 usage, 3 refused precondition, 5 a check failed.
- **Known limit of the paid smoke.** It passes an answer with no VERIFIED claim when an unverified claim cites a resolvable evidence ID ([records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) open item 14; Phase 15 human gate open item 6).
- Recorded results: Phase 14 agent free smoke, exit 0 twice, 5/5 PASS each; human paid smoke run 1 script ALL PASSED with 0 VERIFIED claims, run 2 FAILED with 502 `STORE_FAILURE` while the Neptune cost gate was off (deployment record section 5).

## 3. Common failures

Only failures recorded in the repository are listed. `docs/incidents/` holds no incident report at commit `1782097`, so every row comes from a phase record. A failure that is not in a record is "not recorded".

| Symptom | Recorded cause | Recorded action or status | Source |
| --- | --- | --- | --- |
| The push stage exits 4 at the image-scan wait (`ScanNotFoundException`) | The scan waiter by tag fails on an image index (BuildKit attestation) | The human checks scan results by the arm64 manifest digest by hand. Owner of the fix: infra-engineer. | [deployment record](../records/deployments/phase14-dev-77d3376.md) open item 3 |
| Result poll returns 502 `DOWNSTREAM_FAILURE` with `abstentionReason=STORE_FAILURE` at the resolve stage; the graph read endpoint returns 502 "the graph store failed" | The Neptune cost gate is off | Human ruling: expected behaviour, not an incident. A rollback would not change a Terraform cost gate. | deployment record section 5, open item 2 |
| `/readyz` reports `ready` while graph questions fail | readyz has no graph-store check | Informational. Any change is a human decision. | deployment record section 4, open item 2 |
| Roll refused with exit 3: the Terraform-defined revision runs an older SHA than HEAD | `image_tag` was not HEAD in the applied plan | Set `image_tag` to HEAD in a reviewed plan first | deployment record section 8, step 13 |
| Free smoke failed because `evidence-wrong-key` returned 404 where 401 was expected | The encoded traversal path matches no route | Fixed in `b57d634` (the script accepts 401 or 404) | deployment record section 8, step 6 |
| Paid smoke: Anthropic API HTTP 400, "`temperature` is deprecated for this model", 0/0 tokens | The client sent `temperature` | Fixed in `fe65a3a` | deployment record section 8, step 8 |
| An LLM 400 returns 200 `PLAN_INVALID`, and the breaker does not trip | Carried from the fix-01 code review | Routed to service-engineer | deployment record open item 12 |
| Plan wants to replace the service-discovery service | `health_check_custom_config {}` drift | Fixed in `77d3376` (`ignore_changes`) | deployment record section 8, step 10 |
| First runtime apply failed with `MalformedPolicyDocument: Invalid principal in policy` | not recorded (the cause and the fixing change are not in evidence) | Owner: infra-engineer to document | deployment record section 8, step 1, open item 8 |
| Every plan shows a task-definition replacement | Perpetual task-definition replacement (runtime README "Known issue") | Open | [Phase 15 human gate](agent-runs/phase-15/human-gate.md) open item 7 |
| ECS task `healthStatus` is UNKNOWN | No container health check is reported to ECS | Informational | deployment record open item 10 |
| Every `scripts/` wrapper prints a perl warning, "Statement unlikely to be reached" | Cosmetic, in `scripts/lib` | Owner: infra-engineer | deployment record open item 11 |
| B version 1 failed: "AddInstanceFleet target must exceed 0" | Recorded as the failure reason | Reported and kept | Phase 15 human gate, "Results" item 5 |
| EMR scale-out never fulfilled: `Client.VcpuLimitExceeded` | EC2 vCPU quota of 24. An increase to 40 was requested and was not approved as of the gate. | Reported and kept. Whether the increase was granted was not checked (Phase 15 open item 14). | Phase 15 human gate, "Results" items 4 and 5 |
| B version 2 run 2 round r2f failed after 410 s with 26 task failures | not recorded ("cause not investigated", derived reason "Unknown Error") | Open | Phase 15 human gate, "Results" item 5, open item 9 |
| A live demo query returned `WORKFLOW_DEADLINE_EXCEEDED` (HTTP 504, abstention `DEADLINE_EXCEEDED`, retryable) | Service workflow deadline | Recorded outside the repository | Phase 15 human gate, "Results" item 5 |
| `scripts/run-experiment.sh --mode check` refuses older manifests (A, H, D1, D2, F) at HEAD | Later collector changes | Reproduce from the approval commits | Phase 15 human gate open item 4 |
| Agent terminal found working AWS credentials that were not read-only | not recorded beyond the observation | Human action: switch the session to a read-only role or remove the credentials. Security-relevant. | deployment record open item 1 |

The window runbooks also list stop rules and exit codes for planned windows: [docs/operations/saturday-window-runbook.md](operations/saturday-window-runbook.md), "Abort and rollback" and "Known issues (open)", and [docs/operations/neptune-window-runbook.md](operations/neptune-window-runbook.md), section 9. Their rule for any doubt: "teardown first, investigate after".

## 4. Rollback

Policy from the header of [infra/scripts/rollback/rollback.sh](../infra/scripts/rollback/rollback.sh): it rolls the single ECS service back to an earlier, still ACTIVE task-definition revision of the same family, then verifies it. It changes nothing but the service's task definition, and never touches data, images, or Terraform state. Revisions survive because the task definition uses `skip_destroy`.

| Step | Command | Who | Replay |
| --- | --- | --- | --- |
| 1 | `infra/scripts/rollback/rollback.sh --env <env> --to-revision <N>` | planned: deploy-engineer (`/rollback`) or a human. During a declared incident: incident-responder. In `course`: a human only. | not replayed: needs the live stack |
| 2 | `infra/scripts/smoke/smoke-test.sh --env <env>` | the same agent, or a human | not replayed: needs the live stack |
| 3 | Set `image_tag` in `infra/terraform/runtime/env/<env>.tfvars` to the rolled-back SHA, in a reviewed change | human only (agents never edit tfvars) | human-run, not replayed |
| 4 | Record the rollback: planned, a release-record entry under `records/releases/` (deploy-engineer); during an incident, an incident report under `docs/incidents/` (incident-responder), then a release-record entry by deploy-engineer | the named agent | not recorded (no rollback has been performed) |

- **Use `--to-revision <N>`, not `--previous`, for the Phase 14 release.** `--previous` would select revision 2, which never served traffic and was never smoke-tested. Revision 1 has the `temperature` defect. A human chooses the target ([records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md), "Rollback pointer"; deployment record open item 5). The script headers, the smoke failure message, and the window runbooks still suggest `--previous`. Do not follow that for this release.
- The ECS deployment circuit breaker (rollback = true) rolls back a failed deployment automatically (deployment record section 4).
- Rollback actions performed so far: none (release record, "Rollback action"). No rollback rehearsal is recorded.
- Exit codes: 0 ok, 2 usage, 3 refused precondition, 4 rollback failed, 5 verification failed.

## 5. Incident escalation

From [docs/agents.md](agents.md) sections 3.1, 4 and 5:

1. A human starts `/incident`. The orchestrator routes it to incident-responder.
2. incident-responder may run only `infra/scripts/rollback/*`, `infra/scripts/smoke/*` (without `--base-url`), and `infra/scripts/diagnose/*`, each with `--env dev` or `--env staging`, never `course`. Bounded recovery means re-running an approved rollback or smoke script. No diagnose script exists yet: `infra/scripts/diagnose/` holds only `.gitkeep` at commit `1782097`.
3. Data repair, schema changes, resource deletion, Terraform edits, and IAM or security changes are never done by an agent. They are routed to their owners or escalated to the human through the orchestrator.
4. The incident report goes under `docs/incidents/` (incident-responder). The orchestrator then asks deploy-engineer for the release-record entry.

Incidents recorded so far: none. `docs/incidents/` is empty at commit `1782097`. The Phase 14 graph failure was ruled "expected behaviour, not an incident" by the human (deployment record, open item 2).

## 6. Cleanup and teardown

All cleanup is human-only. No agent's fence allows `infra/scripts/cleanup/` or `scripts/` ([infra/scripts/cleanup/cleanup.sh](../infra/scripts/cleanup/cleanup.sh) header; [scripts/cleanup.sh](../scripts/cleanup.sh) header). Neither script destroys anything itself.

| Step | Command or document | Who | Replay |
| --- | --- | --- | --- |
| Inventory | `scripts/cleanup.sh --env <env> --mode list` (read-only; `<env>` may be `dev`, `staging` or `course`) | human | human-run, not replayed |
| Saved destroy plan of the runtime stack | `scripts/cleanup.sh --env course --mode plan-destroy --confirm-course-cleanup` (course only, with `cleanup_mode = true` already applied) | human | human-run, not replayed |
| Apply that destroy plan | the printed command, after review | human only, outside Claude Code | human-run, not replayed |
| Neptune burst stack | [infra/scripts/cleanup/neptune-burst-destroy-checklist.md](../infra/scripts/cleanup/neptune-burst-destroy-checklist.md) | human only | human-run, not replayed |
| Persistent storage stack (deletes data; burst first, storage last) | [infra/scripts/cleanup/storage-teardown-checklist.md](../infra/scripts/cleanup/storage-teardown-checklist.md) | human only | human-run, not replayed |
| Archive the evidence for a commit | `scripts/archive-evidence.sh` (redacted copy under `<data root>/evidence/<commit>/`) | human | human-run, not replayed |

- `scripts/cleanup.sh` refuses `--stack` and any argument naming `storage`, `neptune-burst`, `s3://` or vectors. After `plan-destroy` it refuses (exit 3, "DO NOT APPLY") a plan that deletes an S3 bucket or object, an S3 Vectors resource, a DynamoDB table, a Neptune resource, or anything named `storage` (script header).
- `infra/scripts/cleanup/cleanup.sh` refuses `plan-destroy` for `dev` and `staging`, which are persistent (script header).
- **What was actually done.** The Phase 15 teardown used the Saturday window runbook's step S7 (a human-run plan with `--accept-destroy` for the Neptune cluster and instance, a human apply, then a drift-check plan), not `scripts/cleanup.sh` ([docs/operations/saturday-window-runbook.md](operations/saturday-window-runbook.md), "S7. FULL teardown"). The Phase 15 gate records the result: "The cloud stack was torn down after the Saturday window (S7, clean drift check)", the Neptune graph was deleted without a final snapshot, and the API Gateway access log group was destroyed at teardown (open item 12). Before-and-after cleanup inventories: not recorded in the repository.
- Whether the persistent storage stack and the Neptune burst stack were torn down: not recorded in the repository.

Links on this page were checked by hand (manual link check, no tool).
