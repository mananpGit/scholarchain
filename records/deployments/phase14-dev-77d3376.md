# Deployment record: phase 14, env dev, commit 77d3376

Owner: deploy-engineer. Outcome: **DEPLOYED** (human-run), confirmed by an agent-run read-only verify and a free smoke test. No rollback was performed. The LLM path is wired on rev 3, but no paid smoke on rev 3 has yet produced a grounded (VERIFIED) answer. Questions that need graph resolution cannot be answered in dev while the Neptune cost gate is off (expected behaviour, not an incident; human ruling).

**Header note.** The human said the agent terminal has no AWS credentials. So the human ran these steps with the approved scripts, and each one is marked **HUMAN-RUN** wherever it appears: image push, terraform plan, terraform apply, service roll, and the earlier smoke runs. deploy-engineer ran only `infra/scripts/deploy/deploy.sh --env dev --phase verify` and `infra/scripts/smoke/smoke-test.sh --env dev` (free mode, twice). **Discrepancy:** both agent-run scripts did find working AWS credentials in the agent terminal (see Open item 1).

**Amendment note.** This record was amended (records only, no AWS calls, no scripts run) using new HUMAN-RUN evidence: `phase14-smoke3-result.json`, `phase14-smoke4-job.json`, `phase14-smoke4-result.json`, `phase14-graph-neptune-off.json`, plus four human corrections. Where the evidence and a correction disagree, this record says so (sections 5, 7, 8, and Open items 2, 5, 14).

Redaction: dates, timestamps, AWS account IDs, ARNs, and deployed endpoint hostnames/URLs appear as `<redacted>`. Evidence file names that contain a timestamp are written with `<redacted>` in place of the timestamp.

## 1. Identity

| Field | Value |
| --- | --- |
| Commit | `77d33763eb9982d3ad972d59fb4a02738989756b` (HEAD on `main`; tree clean, checked by deploy-engineer) |
| Applied plan | `runtime-dev-stage4.tfplan`, sha256 `314cb8f8937ff256bca542a3d023a7245f7f2ff2ff9735ba3b1b7f89a6b063ef`. deploy-engineer recomputed it and it matches the human's value, the `.sha256` sidecar, the plan record, and `approved-plan.sha256`. |
| Plan record | counts add=0 change=0 destroy=0 replace=1 (`aws_ecs_task_definition.services[0]`, `replace_because_cannot_update`). `refused=false`, `iam=[]`, `stateful=[]`. Terraform 1.16.6. |
| Target account | redacted |
| Region | us-east-2 |
| Environment / workspace | dev / dev |
| Stack | runtime (`infra/terraform/runtime`) |
| ECS cluster / service | `scholarchain-dev-runtime` / `scholarchain-dev-services` |
| Task-definition revision | `scholarchain-dev-services:3` (VERIFIED by agent) |
| Image | `scholarchain/dev/services:77d33763eb9982d3ad972d59fb4a02738989756b` |
| Image tag digest (index) | `sha256:509fbf5cbbe51921ea4629e2c542944424109b52a31587427732e37ce641e97d` (VERIFIED by agent). It is a content hash. The 12-digit run inside it is not an account ID; the human's transcript redactor masked it as `<ACCT>`. |
| linux/arm64 image manifest | `sha256:6ec105c1e145fcb00d2e9293916eea3fcab274cd784fc0e90712625104d28fe4` (from HUMAN-RUN push evidence; not re-verified by agent) |

## 2. Human-run vs agent-run steps

| # | Step | Who | Result |
| --- | --- | --- | --- |
| 1 | Collaboration snapshot build (`CollaborationSnapshotMain`, dry run then live) | HUMAN-RUN, MANUAL | ledger `succeeded`, 1417 directory entries, 0 rejected |
| 2 | Secret values set in Secrets Manager | HUMAN-RUN, MANUAL | not in evidence. readyz reports `api-key resolved` and `llm configured`. |
| 3 | tfvars edits (`infra/terraform/runtime/env/dev.tfvars`, git-ignored) | HUMAN-RUN, MANUAL | contents not in evidence. The outputs show the cost gates and `image_tag` changing between applies. |
| 4 | Package (`scripts/package.sh`) | HUMAN-RUN | PACKAGED commit 77d3376 |
| 5 | Image push (`scripts/deploy.sh --stage push`, which delegates `--phase push`) | HUMAN-RUN | image pushed, provenance OK, arm64. **Script exit 4** at the scan wait (ScanNotFoundException). |
| 6 | Scan-by-digest check | HUMAN-RUN, MANUAL | scan COMPLETE: CRITICAL 0, HIGH 14, MEDIUM 18, LOW 10, UNDEFINED 1 |
| 7 | terraform plan (`scripts/plan.sh`) | HUMAN-RUN | stage4 plan, replace=1 |
| 8 | apply-command verification (`scripts/deploy.sh --stage apply-command`) | HUMAN-RUN | plan approved, apply command printed |
| 9 | terraform apply | HUMAN-RUN, MANUAL (outside Claude Code) | `Apply complete! Resources: 1 added, 0 changed, 1 destroyed.` |
| 10 | Service roll (`scripts/deploy.sh --stage roll`) | HUMAN-RUN | rev 3 COMPLETED after about 180 s, VERIFIED digest |
| 11 | Smoke with LLM query (`scripts/smoke-test.sh --with-llm-query`), run 1 | HUMAN-RUN | script ALL PASSED (tokens in 4744 / out 1256). The model was reached, but the answer had 0 VERIFIED claims (no grounded answer; section 5). |
| 12 | Smoke with LLM query, run 2 | HUMAN-RUN | script FAILED: result-poll 502 `DOWNSTREAM_FAILURE` / `STORE_FAILURE` at the resolve stage, and claim-evidence. Expected while the Neptune cost gate is off (human ruling; not an incident). |
| 13 | Alarm state capture (`phase14-alarms.json`), after both paid smokes | HUMAN-RUN, MANUAL | 10 of 10 OK |
| 14 | Gate checks: `git status --porcelain`, `git rev-parse HEAD`, plan sha256 | agent (deploy-engineer) | clean, HEAD matches, checksum matches |
| 15 | `infra/scripts/deploy/deploy.sh --env dev --phase verify` | agent | exit 0, VERIFIED |
| 16 | `infra/scripts/smoke/smoke-test.sh --env dev` (free), run 1 | agent | exit 0, 5/5 PASS |
| 17 | `infra/scripts/smoke/smoke-test.sh --env dev` (free), run 2 | agent | exit 0, 5/5 PASS |
| 18 | Graph read endpoint capture (`phase14-graph-neptune-off.json`) | HUMAN-RUN, MANUAL | HTTP 502 `DOWNSTREAM_FAILURE`, "the graph store failed" (expected while Neptune is off) |

## 3. Outputs (from the HUMAN-RUN apply of the stage4 plan, as printed in the human's transcript)

- `environment = "dev"`, `region = "us-east-2"`, `cpu_architecture = "ARM64"`
- `cost_gates`: service=true, ingress=true, nat=true. dashboard, emr, interface_endpoints, neptune, and pipeline are false.
- `ecs_cluster_name = "scholarchain-dev-runtime"`, `ecs_service_name = "scholarchain-dev-services"`, `task_definition_family = "scholarchain-dev-services"`
- `image_tag = "77d33763eb9982d3ad972d59fb4a02738989756b"`
- `ecr_repository_name = "scholarchain/dev/services"`, `ecr_repository_url = <redacted>`
- `service_url = <redacted>`, `task_definition_arn = <redacted>`, `deploy_role_arn = <redacted>`, `ecs_task_role_arn = <redacted>`, `live_test_role_arn = <redacted>`, `secret_arns` (embedding-api-key, llm-api-key, service-api-key) = `<redacted>`
- `neptune_endpoint = ""`, `emr_cluster_id = ""`, `pipeline_state_machine_arn = ""`, `pipeline_queue_url = ""`, `emr_bucket_name = ""`
- `query_audit_table_name = "scholarchain-dev-query-audit"`, `service_log_group = "/scholarchain/dev/services"`, `test_vector_index_name = "storage-it-dev-v1"`, `cleanup_mode = false`

## 4. Health status

- Agent verify (`deploy.sh --phase verify`, exit 0): primary deployment `scholarchain-dev-services:3`, rollout COMPLETED, desired 1, running 1, maximumPercent 100. The running task's revision is :3, and the running digest equals the ECR digest of the tag (`sha256:509fbf5c…641e97d`).
- HUMAN-RUN roll evidence (`service.json`): service ACTIVE. Deployment circuit breaker enabled with rollback=true. minimumHealthyPercent 0, maximumPercent 100. failedTasks 0. ECS events: one task stopped, one started, "deployment completed", "reached a steady state". The task's healthStatus is UNKNOWN (no container health check is reported).
- readyz (agent smoke, both runs; also both HUMAN-RUN paid runs): `status=ready`, `degraded=[]`. All checks ok: api-key resolved, workflow wired, query-audit wired, collaboration-snapshot 1417 directory entries, llm configured, circuit-breaker:query closed, circuit-breaker:graph closed. readyz has no graph-store check, so it reports ready while the Neptune cost gate is off (Open item 2).

## 5. Smoke results

Agent-run, free mode (`infra/scripts/smoke/smoke-test.sh --env dev`, no `--base-url`, `SCHOLARCHAIN_SMOKE_API_KEY` not set, so no authenticated checks and no LLM call). The script header states that no check calls the LLM.

| Check | Expected | Agent run 1 | Agent run 2 |
| --- | --- | --- | --- |
| healthz | 200 | PASS 200 | PASS 200 |
| readyz | 200 | PASS 200 | PASS 200 |
| query-no-key | 401 | PASS 401 | PASS 401 |
| query-wrong-key | 401 | PASS 401 | PASS 401 |
| evidence-wrong-key | 401 or 404 | PASS 404 | PASS 404 |
| https base URL | https | PASS (preflight) | PASS (preflight) |
| authenticated checks | n/a | SKIPPED (no key) | SKIPPED (no key) |
| revision | n/a | primary `<redacted>` (rev 3) COMPLETED, 1 running | same |

HUMAN-RUN smoke against revision 3 (paid, `with_llm_query=1`):

| Check | HUMAN-RUN run 1 | HUMAN-RUN run 2 |
| --- | --- | --- |
| delegated (5 unauthenticated + 3 authenticated) | PASS (8/8) | PASS (8/8) |
| error-path-job-not-found | PASS | PASS |
| llm-query-submit | PASS (202) | PASS (202) |
| idempotency-replay | PASS | PASS |
| result-poll | PASS (200) | **FAIL**: HTTP 502, `DOWNSTREAM_FAILURE`, `abstentionReason=STORE_FAILURE`, `retryable=true`, `auditWritten=true`. Expected while Neptune is off. |
| claim-evidence | PASS by the script's rule (the one returned claim cites an evidence ID that resolves). The claim is `DATASET_EXCERPT_UNVERIFIED`, so it is not a grounded claim. | **FAIL** (no result, so no claim cites an evidence ID) |
| model usage | input 4744, output 1256 tokens | null (no generation; the job stopped after `resolve`) |
| answer grounding | **no grounded answer**: `verificationSummary` VERIFIED 0, DATASET_EXCERPT_UNVERIFIED 1, UNSUPPORTED 0, PARTIALLY_SUPPORTED 0, CONFLICTING 0 | n/a |

**Run 1 in detail** (`phase14-smoke3-result.json`, and the run's `result.body` and `smoke.json`). The service returned `status: "ANSWERED"`, `abstention: null`, `usage: {inputTokens: 4744, outputTokens: 1256}`, `resolutions: []`, and the answer text "No verified fact answers this question; only dataset excerpts (unverified) were found." The query plan had `operations: ["semantic-explanation"]` and `researcherNames: []`, so this run did not exercise graph resolution. The question was the script default: "Which two researchers in the loaded snapshot have co-authored a paper together? Name both and the paper, citing the evidence." What this shows: the LLM path is wired and the `temperature` fix works on the live model (a 200 result with non-zero token usage, where the pre-fix run had 0/0 tokens). It also shows that this run produced no grounded answer. **Discrepancy with the human's wording:** the human described run 1 as an abstention. In substance it is one, because the answer text states that no verified fact answers the question. Formally it is not: the service marked it `ANSWERED` with `abstention: null`.

**Run 2 in detail** (`phase14-smoke4-job.json`, `phase14-smoke4-result.json`, and the run's `result.body`). The job reached `state: "FAILED"` with `stagesExecuted: ["plan", "resolve"]` and `error: {code: "DOWNSTREAM_FAILURE", message: "a store or model dependency failed while answering", status: 502}`. The result is `details.abstentionReason: "STORE_FAILURE"` and `auditWritten: true`. The graph read endpoint fails the same way (`phase14-graph-neptune-off.json`): `status: 502`, `code: "DOWNSTREAM_FAILURE"`, `message: "the graph store failed"`, `details.errorKind: "retries exhausted"`, `retryable: true`. The apply outputs show `cost_gates.neptune = false` and `neptune_endpoint = ""`. **Human ruling:** this is expected behaviour while Neptune is off, and not an incident. **What the evidence does not show:** (a) The run-2 question is in no evidence file (not in the transcript, `query-submit.body`, `result.body`, `smoke.json`, or the new JSON files). The human's statement that it was a named-researcher question is therefore unverified. If the script default question was used, it names no researcher. (b) The files show a store failure at the resolve stage and a graph-store failure on the graph endpoint. None of them names Neptune. The link to the Neptune gate rests on the gate value, the evidence file name, and the human's statement. The evidence is consistent with that link but does not prove it.

## 6. Image digests and task revisions

| Revision | Commit / image tag | Tag digest | Status |
| --- | --- | --- | --- |
| `scholarchain-dev-services:3` | 77d3376 | `sha256:509fbf5cbbe51921ea4629e2c542944424109b52a31587427732e37ce641e97d` | **VERIFIED** by agent verify (running = ECR) |
| `scholarchain-dev-services:2` | fe65a3a | `sha256:ea10cc705baa84c0b30dd01d7c99cde03729c050cd1a2910b2fda3cec8d58d28` (HUMAN-RUN push evidence) | UNVERIFIED. It was registered by the stage3b apply. The roll to it was refused, so it never served traffic. Whether it is still ACTIVE: not in evidence. |
| `scholarchain-dev-services:1` | dfd229f | `sha256:8ca8b842be62d48e5b4590a10ff64c020e9359629cb509a06276d5901a730fcb` (HUMAN-RUN roll VERIFIED at the time) | UNVERIFIED now. Whether it is still ACTIVE: not in evidence. |

Note: the local image ID from `scripts/package.sh` (`sha256:331bda04…`, built with `--platform linux/arm64`) differs from the image the push phase built and pushed (`sha256:509fbf5c…`). The push phase rebuilds the image, and the pushed one is what runs.

## 7. Alarms (from `phase14-alarms.json`, HUMAN-RUN capture after both paid smokes)

All 10 alarms were OK: `scholarchain-dev-api-4xx-spike`, `-api-5xx`, `-api-latency-p95`, `-api-request-spike`, `-ddb-entity-link-cache-read-throttle`, `-ddb-query-audit-read-throttle`, `-ddb-query-audit-write-throttle`, `-ddb-researcher-metric-cache-read-throttle`, `-ecs-cpu-high`, `-ecs-memory-high`. The capture came after both HUMAN-RUN paid smokes on rev 3, including the failing run 2. That ordering is the human's statement. The JSON itself has only alarm names and states and no capture time. On disk, `phase14-alarms.json` was last modified after `phase14-smoke4.txt`, which is consistent with the human's statement. Current alarm state was not checked by the agent.

## 8. Problem and fix timeline (in evidence order; no timestamps)

1. **dfd229f, first runtime apply (HUMAN-RUN).** Two 52-resource plans exist (`runtime-dev.tfplan`, `runtime-dev-run2.tfplan`). The apply transcript does not name which one was applied. The apply partly failed with `MalformedPolicyDocument: Invalid principal in policy` on `aws_iam_role.deploy[0]` and `aws_iam_role.live_test[0]`.
2. **dfd229f, fix1 plan (4 to add) and apply (HUMAN-RUN):** `Resources: 4 added` (the deploy and live-test roles and their policies). No commit lies between the two plans, so the fix was not a code change. What changed (probably a variables input) is not in evidence. All cost gates were still false.
3. **dfd229f, image push (HUMAN-RUN):** provenance OK and arm64, but the push script exited 4 at the scan wait (`ScanNotFoundException`, waiter by tag on an image index). A scan-findings file for dfd229f is not in evidence.
4. **dfd229f, stage2 plan (32 to add) and apply (HUMAN-RUN):** `Resources: 32 added`. This enabled service, ingress, NAT, alarms, and task definition rev 1.
5. **dfd229f, roll (HUMAN-RUN):** rev 1 COMPLETED and VERIFIED (digest `8ca8b842…`).
6. **Smoke 1 (HUMAN-RUN, dfd229f script):** FAIL, because `evidence-wrong-key` returned 404 where the script expected 401. **Fix b57d634** made `infra/scripts/smoke/smoke-test.sh` accept `401 404` (the encoded traversal path matches no route).
7. **Smoke 1b (HUMAN-RUN, b57d634, free):** 5/5 PASS.
8. **Smoke 2 (HUMAN-RUN, b57d634, paid):** the delegated checks passed 8/8. claim-evidence FAILED and model usage was 0/0 tokens. Per the rag-engineer report, the Anthropic API returned HTTP 400 `` `temperature` is deprecated for this model ``. **Fix fe65a3a** (rag-engineer, code-reviewer APPROVE) stops sending `temperature` and logs a sanitized 400 detail.
9. **fe65a3a, image push (HUMAN-RUN):** image pushed (`ea10cc70…`), and the script again exited 4 at the scan wait. A scan-by-digest file exists: CRITICAL 0, HIGH 14.
10. **fe65a3a, stage3 plan (HUMAN-RUN):** `2 to add, 2 to change, 2 to destroy`. This included replacing `aws_service_discovery_service.services[0]`, forced by `health_check_custom_config {}` drift. No apply of this plan is in evidence. **Fix 77d3376** added `lifecycle { ignore_changes = [health_check_custom_config] }` in `infra/terraform/runtime/ingress.tf`.
11. **77d3376, package (HUMAN-RUN):** jars and a local image.
12. **77d3376, stage3b plan and apply (HUMAN-RUN):** replace=1 of the task definition (sha256 `b5773694…`). `Resources: 1 added, 1 destroyed`, but `image_tag` was still fe65a3a, which registered rev 2.
13. **77d3376, roll attempt (HUMAN-RUN):** REFUSED with exit 3: "the Terraform-defined revision runs fe65a3a…, but HEAD is 77d3376…; set image_tag to HEAD in a reviewed plan first". No change was made to the service.
14. **77d3376, image push (HUMAN-RUN):** image pushed (`509fbf5c…`), provenance OK. The script again exited 4 at the scan wait. The scan-by-digest check (MANUAL) shows CRITICAL 0, HIGH 14.
15. **77d3376, stage4 plan (HUMAN-RUN):** replace=1 (sha256 `314cb8f8…`). The apply-command verification passed.
16. **Apply of stage4 (HUMAN-RUN):** `Resources: 1 added, 0 changed, 1 destroyed`, `image_tag = 77d3376`, rev 3.
17. **Roll (HUMAN-RUN):** rev 3 IN_PROGRESS, then COMPLETED after about 180 s, VERIFIED digest `509fbf5c…`. A release-roll JSON was written outside the repo.
18. **Paid smoke run 1 (HUMAN-RUN):** the script reported ALL PASSED, with tokens 4744/1256. The model was reached, which confirms the `temperature` fix on the live model. The answer was `ANSWERED` with `abstention: null`, but it had 0 VERIFIED claims and one `DATASET_EXCERPT_UNVERIFIED` claim, and the answer text says no verified fact answers the question. claim-evidence passed only because that unverified claim cites a resolvable evidence ID. No grounded answer was produced.
19. **Paid smoke run 2 (HUMAN-RUN):** the script reported FAILED. The job stopped after the `resolve` stage with 502 `DOWNSTREAM_FAILURE` / `abstentionReason=STORE_FAILURE`, with no generation (usage null). The graph read endpoint returns the same 502 ("the graph store failed"). The human ruled this expected behaviour while the Neptune cost gate is false, and not an incident. Effect: questions that need graph resolution cannot be answered in dev while the Neptune gate is off. No rollback was run. A rollback would not change a Terraform cost gate. The human's description of the question as a named-researcher question is not in evidence (section 5).
20. **HUMAN-RUN, MANUAL:** alarm capture after both paid smokes, 10/10 OK.
21. **Agent:** gates PASS. Verify exit 0. Free smoke exit 0, twice.

## 9. Open items

1. **Agent terminal has working AWS credentials (security).** The human stated otherwise. Both agent-run scripts authenticated. The agent-run caller identity is the same IAM user principal (compared by hash) as the HUMAN-RUN roll, which performed `ecs:UpdateService`. So the agent's credentials are not read-only, while docs/agents.md section 7 assumes a read-only profile. The agent made no mutating call. Human action: confirm which credentials the agent session inherits, and switch it to a read-only role or remove them.
2. **Graph-dependent questions are unavailable in dev while Neptune is off (expected behaviour; not an incident, human ruling; no triage routing).** `cost_gates.neptune = false` and `neptune_endpoint = ""`. A paid query that reaches graph resolution stops at `resolve` with 502 `DOWNSTREAM_FAILURE` / `STORE_FAILURE`, and the graph read endpoint returns 502 "the graph store failed". readyz still reports `ready` with `degraded=[]` and `circuit-breaker:graph` closed. It does not signal that the graph store is gated off. Informational only. Any change to that is a human decision.
3. **The push phase always exits 4 at the scan step.** `aws ecr wait image-scan-complete` by tag fails with `ScanNotFoundException` because the tag is an image index (BuildKit attestation). The human checks scan results by the arm64 manifest digest manually. Owner: infra-engineer (`infra/scripts/deploy/deploy.sh`). As a result, the release-roll JSON has `pushed_image_digest: null`.
4. **Deployed image has 14 HIGH CVEs and 0 CRITICAL** (base-image OS packages: pcre2/libpcre2-8-0, glibc/libc6/libc-bin, apt/libapt-pkg6.0t64, perl). This needs human risk acceptance, and a base-image bump routed to build-engineer (packaging) and dependency-updater.
5. **Rollback must name its target with `--to-revision`; `--previous` is unsafe here.** `infra/scripts/rollback/rollback.sh --env dev --previous` resolves to the newest ACTIVE revision older than 3, which is **rev 2 (fe65a3a)**. Rev 2 never served traffic (its roll was refused) and was never smoke-tested. **Rev 1 (dfd229f)** served traffic but has the Anthropic `temperature` defect, so its LLM path fails. Whether revs 1 and 2 are still ACTIVE is not in evidence. Any rollback of this release must therefore name its target explicitly with `--to-revision N`, chosen by a human. The `scripts/smoke-test.sh` failure message itself suggests `Rollback: infra/scripts/rollback/rollback.sh --env dev --previous` (seen in the run-2 transcript), which would select rev 2. Owner for changing that hint: `scripts/` is not listed in the docs/agents.md ownership table. The candidate owner is infra-engineer, and the human decides.
6. **No prior in-repo release record.** This is the first entry under `records/releases/`. The prior release for rev 1 exists only outside the repo (the dfd229f release-roll JSON).
7. **The stage3 plan's in-place changes** to `aws_apigatewayv2_integration.services[0]` and `aws_ecs_service.services[0]` were not applied. The stage3b and stage4 plans show only the task-definition replacement. Whether those diffs were drift that ignore_changes suppressed is not in evidence. Owner: infra-engineer to confirm.
8. **The cause of the first apply's IAM "Invalid principal" failure and the change that fixed it are not in evidence.** Owner: infra-engineer to document.
9. **minimumHealthyPercent 0 / maximumPercent 100** means every roll stops the old task before starting the new one, so each roll has a short outage. This is by design (single in-memory process). Informational.
10. **The task healthStatus is UNKNOWN**, because no container health check is reported to ECS. Owner: infra-engineer (task definition) if a container health check is wanted.
11. **Cosmetic:** every `scripts/` wrapper delegation prints a perl warning, "Statement unlikely to be reached … exec()" (infra-engineer, `scripts/lib`). Docker warns `InvalidDefaultArgInFrom` for `JAVA_RUNTIME_IMAGE` (build-engineer).
12. **Carried from the fix-01 code review:** an LLM 400 returns 200 PLAN_INVALID and the breaker does not trip (service-engineer). There is a flake in `ServicesAdversarialSuite` test 20 (service-engineer or test-engineer). Provider text in the user-facing 400 abstention detail is security-relevant and was accepted by the human.
13. **The fence does not see the `terraform output` calls** that the approved scripts make internally (known open item in docs/agents.md). Both agent-run scripts read outputs this way.
14. **The paid smoke passes an ungrounded answer.** In `scripts/smoke-test.sh`, claim-evidence takes the first evidence ID cited by any returned claim (`.result.claims[].evidenceIds[]`) and passes if `GET /v1/evidence/{id}` returns 200 with the same ID. It does not check the claim's verification status, `verificationSummary`, or the answer text. Run 1 passed with VERIFIED 0 and its only claim `DATASET_EXCERPT_UNVERIFIED`. **Discrepancy with the proposed wording:** the evidence does not support "the smoke treats an abstention as a pass". When no claim cites an evidence ID, which covers a formal abstention, the script fails claim-evidence with "no returned claim cites an evidence ID (abstention or no claims)". Run 1 was not a formal abstention (`abstention: null`, `status: ANSWERED`). The supported finding is narrower: the smoke treats an answer with no VERIFIED claims as a pass when an unverified claim cites a resolvable evidence ID. Owner: `scripts/` is not in the ownership table. The candidate owner is infra-engineer, and the human decides.

## 10. Rollback policy, readiness, and action

- **Policy** (header of `infra/scripts/rollback/rollback.sh`): it rolls the single ECS service back to an earlier ACTIVE task-definition revision of the same family (`--previous`, or `--to-revision N`), then verifies. It changes only the service's task definition and never touches data, images, or Terraform state. Revisions survive because the task definition uses `skip_destroy` (`skip_destroy: true` is confirmed in the stage4 plan record). The service ignores task-definition drift. After a rollback, a human sets `image_tag` in the env tfvars to the rolled-back SHA in a reviewed change. deploy-engineer runs it for planned rollbacks in dev or staging. The ECS deployment circuit breaker (rollback=true) also rolls back automatically on a failed deployment.
- **Readiness:** the script exists and is approved for `--env dev`, so mechanically it is READY. For this release, a rollback must name its target with `--to-revision N`, never `--previous` (Open item 5):
  - `--previous` resolves to **rev 2 (fe65a3a)**, which never served traffic and was never smoke-tested.
  - **Rev 1 (dfd229f)** served traffic and passed free smoke, but it has the `temperature` defect (its LLM path fails).
  - Whether revs 1 and 2 are still ACTIVE was not checked live (not in evidence).
  - A human chooses the `--to-revision` target. The smoke script's `--previous` hint should not be followed for this release.
- **Rollback action: none.** The agent-run verify and free smoke passed, and the work order forbids rollback. HUMAN-RUN paid smoke run 1 passed the script. Run 2's failure is expected behaviour while the Neptune cost gate is off and is not an incident (human ruling). A task-definition rollback would not change that gate.

## 11. Executed runbook (to reproduce this deployment)

Run every step from the repository root on a clean checkout of `77d33763eb9982d3ad972d59fb4a02738989756b`. Steps marked HUMAN-RUN were run by the human. MANUAL marks a step that no repository script performs. Where the exact command is not in evidence, the step says so.

1. MANUAL, HUMAN-RUN: export AWS credentials for the deploy role or an administrator (`AWS_PROFILE`). The profile name is not in evidence.
2. MANUAL, HUMAN-RUN: set the secret values for `scholarchain/dev/llm-api-key`, `scholarchain/dev/embedding-api-key`, and `scholarchain/dev/service-api-key` in Secrets Manager. The method is not in evidence. Never commit them.
3. MANUAL, HUMAN-RUN: build the collaboration snapshot. Run a dry run first, then a live run. Evidence shows the main class and arguments; the exact sbt invocation is not in evidence:
   `scholarchain.storage.loader.CollaborationSnapshotMain --export-root <data root>/phase6-round4 --export-manifest modules/spark/target/phase-06/stage-b/a01/round-4/export/export-manifest.json --actual-export-uri <redacted> --dataset-id crossref+dblp+openalex+opencitations+ror --git-commit dfd229fb08beb4f41ae235b165897b41a07c2455 --subset-dir <data root>/neptune-prep-<redacted> --subset-label neptune-subset --dry-run true`, then `--dry-run false`. Expected: manifest key `semantic-context/collaboration-snapshot/run-8294232e990a130195f247bf98a58f03/snapshot-manifest.json`, community=1465, directory-entry=1417, researcher-metric=3982, rejected 0.
4. MANUAL, HUMAN-RUN: edit `infra/terraform/runtime/env/dev.tfvars` (git-ignored). Set the cost gates `service`, `ingress`, and `nat` to true and `image_tag = "77d33763eb9982d3ad972d59fb4a02738989756b"`, plus whatever principal and snapshot inputs the stack needs. The `neptune` gate stays false, so graph-dependent questions are unavailable (Open item 2). The exact contents are not in evidence.
5. HUMAN-RUN: `scripts/package.sh` (arguments not in evidence).
6. HUMAN-RUN: `scripts/deploy.sh --env dev --stage push`. This delegates `infra/scripts/deploy/deploy.sh --env dev --phase push`. Expect the image pushed and provenance OK. **The script currently exits 4 at the scan wait** (Open item 3).
7. MANUAL, HUMAN-RUN: run the scan-by-digest check on the linux/arm64 manifest digest that the push printed. The command used is not in evidence; its form is `aws ecr describe-image-scan-findings --region us-east-2 --repository-name scholarchain/dev/services --image-id imageDigest=sha256:6ec105c1e145fcb00d2e9293916eea3fcab274cd784fc0e90712625104d28fe4`. Require status COMPLETE and 0 CRITICAL. Observed: HIGH 14, MEDIUM 18, LOW 10, UNDEFINED 1.
8. HUMAN-RUN: `scripts/plan.sh --env dev --stack runtime --out <data root>/plan/77d33763eb9982d3ad972d59fb4a02738989756b/runtime-dev-stage4.tfplan`. The exact flags are not in evidence; the file name is. Review the full output and `runtime-dev-stage4.tfplan.record.json`. Expect replace=1 (task definition only).
9. HUMAN-RUN: `scripts/deploy.sh --env dev --stage apply-command --plan-file <data root>/plan/77d33763eb9982d3ad972d59fb4a02738989756b/runtime-dev-stage4.tfplan --approved-plan-sha256 314cb8f8937ff256bca542a3d023a7245f7f2ff2ff9735ba3b1b7f89a6b063ef`
10. MANUAL, HUMAN-RUN, outside Claude Code: `TF_WORKSPACE=dev terraform -chdir=infra/terraform/runtime apply <data root>/plan/77d33763eb9982d3ad972d59fb4a02738989756b/runtime-dev-stage4.tfplan`. Expect `1 added, 0 changed, 1 destroyed`.
11. HUMAN-RUN: `scripts/deploy.sh --env dev --stage roll --plan-file <data root>/plan/77d33763eb9982d3ad972d59fb4a02738989756b/runtime-dev-stage4.tfplan --approved-plan-sha256 314cb8f8937ff256bca542a3d023a7245f7f2ff2ff9735ba3b1b7f89a6b063ef`. Expect rev 3 COMPLETED and VERIFIED.
12. Agent-run (deploy-engineer): `infra/scripts/deploy/deploy.sh --env dev --phase verify` (read-only). Expect `VERIFIED env=dev revision=scholarchain-dev-services:3`.
13. Agent-run (deploy-engineer): `infra/scripts/smoke/smoke-test.sh --env dev` (free; no `--base-url`, no key). Expect ALL PASSED.
14. MANUAL, HUMAN-RUN: read the key from Secrets Manager into `SCHOLARCHAIN_SMOKE_API_KEY`, then run `scripts/smoke-test.sh --env dev --with-llm-query`. **This costs money**: one generation call plus embeddings, which the script header estimates at no more than USD 0.10. Run twice in this deployment. Observed: run 1 script PASS but no VERIFIED claim (Open item 14). Run 2 script FAIL with `STORE_FAILURE` at resolve, expected while Neptune is off (Open item 2). Whether run 2 passed `--question` is not in evidence. Do not follow the `--previous` rollback hint the script prints on failure (Open item 5).
15. MANUAL, HUMAN-RUN: capture the CloudWatch alarm states for `scholarchain-dev-*` after the paid smokes. The command is not in evidence; the output is `phase14-alarms.json` (10/10 OK).
16. MANUAL, HUMAN-RUN: capture the graph read endpoint response. The command is not in evidence; the output is `phase14-graph-neptune-off.json` (502 "the graph store failed").

## 12. Evidence paths

Outside the repo, read-only, under `~/scholarchain-data/`:
- `plan/77d33763eb9982d3ad972d59fb4a02738989756b/runtime-dev-stage4.tfplan{,.sha256,.record.json,.log,.wrapper.log}`
- `deploy/77d33763eb9982d3ad972d59fb4a02738989756b/dev/`: `approved-plan.sha256`, `release-roll-<redacted>.json`, `roll-<redacted>.log` (×2), `push-<redacted>.log`, `scan-findings-arm64.json`, `scholarchain-deploy-dev-roll-<redacted>/{service,taskdef,tasks,update-service}.json`
- `smoke/77d33763eb9982d3ad972d59fb4a02738989756b/dev/<redacted>/` (×2: `smoke.json`, `status.tsv`, `result.body`, `query-submit.body`; run 1 also `evidence.body`)
- `phase14-{plan1..7,apply1..5,applycmd2,push,push2,push3,roll,roll2,roll3,smoke1,smoke1b,smoke2,smoke3,smoke4,package2}.txt`, `phase14-alarms.json`, `phase14-fixes/fix-01-temperature/`, `snapshot-live.txt`, `snapshot-dryrun.txt`
- Added in the amendment: `phase14-smoke3-result.json`, `phase14-smoke4-job.json`, `phase14-smoke4-result.json`, `phase14-graph-neptune-off.json`

Agent-run evidence (the scripts' default evidence directory under `$TMPDIR`, outside the repo): `scholarchain-deploy-dev-verify-<redacted>/` and `scholarchain-smoke-dev-<redacted>/` (×2). The results are copied into this record above.
