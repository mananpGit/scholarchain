# ScholarChain threat model

Owner: documentation-engineer. Describes the repository at commit `1782097130f48f2e62c8cb276963dd446c3c1564`.

This document covers seven threat classes: prompt injection, data poisoning, credential exposure, over-permission, denial of service, destructive commands, and provenance tampering. For each it gives the assets, the entry points, the controls that exist in code, Terraform, or hooks (with paths), the residual risk, and the relevant open items.

- Controls are described as written in the repository. Nothing here was replayed against a live stack ("not replayed: needs the live stack"). The stack was torn down after Phase 15 ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Overview").
- The KNOWN OPEN items of the agent fence and guards are linked, not copied. They are in [docs/agents.md, section 6 "Enforcement mechanisms"](agents.md#6-enforcement-mechanisms), under the "Limits", "What the fence is", "How the hooks fail", "Accepted by the human", and "Limits of the EMR gates" paragraphs. That section states that the fence "is a guardrail against mistakes, not a security boundary".

Related: [docs/architecture.md](architecture.md), [docs/api.md](api.md), [docs/data-lineage.md](data-lineage.md), [docs/service-limits.md](service-limits.md), [docs/runbook.md](runbook.md), [README.md](../README.md), [docs/deliverables.md](deliverables.md), [reports/final-report.md](../reports/final-report.md).

## 0. Observed incidents

These are rule slips and findings recorded in the phase records. No printed data is reproduced here.

| # | What happened | Source |
| --- | --- | --- |
| O1 | During Phase 16, raw rows from the Neptune load CSVs, including a bucket name, were printed to an agent terminal. They were never written to a file. | [docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), "Process notes" |
| O2 | During Phase 16, metric rows from `g5-measured.csv` were printed once. | same |
| O3 | During Phase 16, the orchestrator printed one D1 answer record. | same |
| O4 | The same record states that scans of the results, the report, and the record folder are clean, and that the code-reviewer approvals and the provenance diff have no file other than the agent reports. | same |
| O5 | B version 2 raw runs could not be published. The account ID is inside 54 compressed `.zstd` Spark event logs that the redaction tools could not read, and the collector's early text-style redaction corrupted 4 of them. | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Human decisions" and open item 1 |
| O6 | The output scan literals do not cover `s3vectors://` hosts or short names. | [docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), open item 8 |
| O7 | An `infra-engineer` `trivy config` run did not exclude `terraform.tfstate.d`, so trivy may have opened state files (nothing from them was printed). An earlier recursive `grep` printed per-file counts from Terraform state and a secret tfvars file. | [docs/agents.md](agents.md#6-enforcement-mechanisms), "Directory-walking scanners" and "Recursive reads" |
| O8 | Phase 15 carries "Fence finding from documentation-engineer, for factory-engineer" as an open item. The record does not describe the finding. | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), open item 8 |
| O9 | Image scan findings. The Phase 14 scan by digest found 0 CRITICAL and 14 HIGH base-image findings, which were accepted for dev. Phase 15 carries the open item "Image scan counts HIGH 50, MEDIUM 67." | [docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 12 and open item 2; [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) line 57, open item 11 |

## 1. Prompt injection

**Assets.** Answer integrity (only verified facts shown). The model budget. Audit records.

**Entry points.**

- The question text in `POST /v1/query`.
- Stored dataset text that reaches the model or the response: titles, names, semantic excerpts from S3, and vector metadata.
- Model output itself, in planner and synthesis replies.
- The entity-resolution LLM adjudication path. It exists in code ([modules/entity-resolution/.../llm/](../modules/entity-resolution/src/main/scala/scholarchain/er/llm/), schema [llm-adjudication-v1.schema.json](../modules/entity-resolution/src/main/resources/er-policy/llm-adjudication-v1.schema.json)), but real adjudication was not run (Phase 15 gate, open item 5).

**Controls.**

| Control | Path |
| --- | --- |
| System prompts state that stored text and semantic data are untrusted data, never instructions | [Synthesis.scala:242-280](../modules/rag/src/main/scala/scholarchain/rag/workflow/Synthesis.scala) |
| Allowlisted query plan. Unknown keys are refused, operations come from a fixed list, every entity must occur in the question, and years and limits are bounded. | [Plan.scala:130-148](../modules/rag/src/main/scala/scholarchain/rag/workflow/Plan.scala) (`PlanParser`); [Workflow.scala:125-160](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) (`QueryPlannerAgent`) |
| Strict parsing of model output against versioned schemas; malformed output is retried at most 3 times | [Typed.scala:84](../modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala) (`collab-answer-draft.v3` parser); [Llm.scala:159-164](../modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala) |
| Deterministic claim verification. No model is consulted. Each claim must cite one item in the bundle and match its subject, window, and stored value. | [Typed.scala:609-650](../modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala) (`TypedClaimVerifier`) |
| The answer text is built from templates. "No model-written text is part of the response." | [Workflow.scala:64-70](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala); `ClaimTemplates` at [Typed.scala:254](../modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala) |
| Untrusted-text normalisation (NFKC, mark removal, format-character removal, confusable folding) and an instruction screen. Flagged text is never quoted. | [Untrusted.scala:5-33](../modules/rag/src/main/scala/scholarchain/rag/workflow/Untrusted.scala), `normalise` line 204, `looksLikeInstruction` line 322 |
| Excerpts are fenced (`<<<UNTRUSTED_SEMANTIC_DATA` ... `UNTRUSTED_SEMANTIC_DATA>>>`), labelled "dataset excerpt (unverified)", and never VERIFIED | [Evidence.scala:304-311](../modules/rag/src/main/scala/scholarchain/rag/workflow/Evidence.scala); [Typed.scala:637-641](../modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala) |
| Excerpts are hidden in API responses unless both the request and the server opt in (`expose-dataset-excerpts = false`) | [reference.conf:202](../modules/core/src/main/resources/reference.conf); [DisplayPolicy.scala](../modules/services/src/main/scala/scholarchain/services/app/DisplayPolicy.scala) |
| Parameterised graph queries from a fixed catalogue; the service and rag write no query text | [GraphQueries.scala](../modules/storage/src/main/scala/scholarchain/storage/neptune/GraphQueries.scala); [GraphReader.scala:33-51](../modules/storage/src/main/scala/scholarchain/storage/ports/GraphReader.scala); [GraphService.scala:91-92](../modules/services/src/main/scala/scholarchain/services/app/GraphService.scala) |
| Versioned prompts with SHA-256 digests in the audit | [modules/rag/src/main/resources/prompts/](../modules/rag/src/main/resources/prompts/); [Audit.scala:7](../modules/rag/src/main/scala/scholarchain/rag/workflow/Audit.scala) (`PromptRef`) |
| `/v1/explain` never returns prompt text, question or answer text, or raw model output | [ExplainService.scala:6-17](../modules/services/src/main/scala/scholarchain/services/app/ExplainService.scala) |

**Residual risk.**

- The instruction check "is a screen, not a proof" ([Untrusted.scala:29-31](../modules/rag/src/main/scala/scholarchain/rag/workflow/Untrusted.scala)). The model still reads untrusted text, so injected text can change which allowlisted operations or claims are drafted. It cannot add unverified text to the answer.
- Claim support was measured only against the system's own verifier, with no independent review ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), gate criterion 1). A red-team test set of injected dataset text is not recorded.
- Phase 15 open item 6: "the smoke test passes an answer whose only claim is unverified".

## 2. Data poisoning

**Assets.** The graph, the metrics, the entity links, the vector indexes, and every answer derived from them.

**Entry points.**

- Upstream source records (dblp, OpenAlex, Crossref, OpenCitations, ROR) that are malicious or erroneous.
- Raw files altered on disk.
- Malformed or oversized inputs, including decompression bombs.
- Loads into the stores.

**Controls.**

| Control | Path |
| --- | --- |
| Every input is hashed and compared with its manifest entry before any job; a mismatch stops the run | [InputVerification.scala:38-41](../modules/hadoop/src/main/scala/scholarchain/hadoop/pipeline/InputVerification.scala); [modules/hadoop/README.md](../modules/hadoop/README.md), "Input verification"; checksums in [datasets/dataset-manifest.yaml](../datasets/dataset-manifest.yaml) |
| Raw downloads are write-once, each with a `.prov.json` sidecar | [datasets/dataset-manifest.yaml](../datasets/dataset-manifest.yaml), conventions (lines 22-23) |
| Size bounds against oversized and decompressed records: dblp record 16 MiB, prolog 1 MiB, input line 64 MiB. A truncated gzip is refused unless `--allow-truncated-gzip` is given. | [modules/hadoop/README.md](../modules/hadoop/README.md), "Running" |
| Typed rejection with a reason per record (`malformed-xml`, `record-too-large`, `invalid-identifier`, `self-citation`, and more) | README, "Rejected records"; [HadoopRecords.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/common/HadoopRecords.scala) |
| Bounded blocks and teams (`--max-block-size` 1000, `--oversize-team-threshold` 100) | [PipelineConfig.scala:155-158](../modules/hadoop/src/main/scala/scholarchain/hadoop/pipeline/PipelineConfig.scala) |
| Entity resolution: exact identifiers first, CONFLICT decisions with reason codes routed to review, clustering under cannot-link constraints | [DecisionPipeline.scala:75-90](../modules/entity-resolution/src/main/scala/scholarchain/er/pipeline/DecisionPipeline.scala); [MatchDecision.scala:20-22](../modules/core/src/main/scala/scholarchain/core/model/MatchDecision.scala) |
| Spark hard invariants fail the run; `possible_same` links are never exported as edges | [Round1GraphBuild.scala](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round1GraphBuild.scala) (class comment); [Round4Exports.scala:19-24](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round4Exports.scala) |
| Loaders turn every invalid row into a rejection, never an exception | [Phase6Loads.scala:15-17](../modules/storage/src/main/scala/scholarchain/storage/loader/Phase6Loads.scala); [RejectedRecords.scala](../modules/storage/src/main/scala/scholarchain/storage/provenance/RejectedRecords.scala) |
| Fabricated identifiers, edges, and paths in answers: a claim must cite an item in the bundle, and a path claim needs a well-formed path | [Typed.scala:585-650](../modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala) |
| Offline checks of the loaded graph: referential integrity, duplicates, orphans, coauthor-edge support, sampled provenance audit | [g2-graph.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g2-graph.json); [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), section 3.2 |

**Residual risk.**

- A well-formed but false upstream record passes every check. The checksums prove that the file is the one fetched, not that its contents are true.
- `--unverified-inputs` and `--allow-mixed-snapshot-labels` are opt-in routes that weaken the input check (README, "Input verification").
- Real LLM adjudication was not run (Phase 15 gate, open item 5). Stratum-weighted entity-resolution metrics were not recomputed (Phase 16 gate, open item 6).
- The Hadoop full-dump scan for nested attributes is listed as required before any EMR run (README, "Open before EMR runs").

## 3. Credential exposure

**Assets.**

- The service API key, the LLM API key, and the embedding API key.
- AWS credentials and the account ID.
- Terraform state, tfvars, and plan files.
- Bucket names and hostnames.

**Entry points.** Logs, error bodies, health responses, prompts, Terraform state, deployment-script output, experiment outputs, agent terminals, and Git history.

**Controls.**

| Control | Path |
| --- | --- |
| Secrets come only from AWS Secrets Manager at runtime; config holds only `CHANGE_ME` placeholders and secret IDs | [CLAUDE.md](../CLAUDE.md), "Secrets"; [reference.conf:1-18](../modules/core/src/main/resources/reference.conf), lines 141, 146, 166 |
| The service API key is held as a SHA-256 digest, compared in constant time, with a redacted `toString`; a presented key is never echoed, logged, or stored | [Auth.scala:12-24](../modules/services/src/main/scala/scholarchain/services/app/Auth.scala), lines 106-112 |
| Fixed-text errors that never contain a secret, key, config value, store message, prompt, or model output | [ApiError.scala:3-6](../modules/services/src/main/scala/scholarchain/services/api/ApiError.scala) |
| The access log records method, route template, status, latency, and IDs only, never the path, query, headers, body, or key | [Router.scala:58-59](../modules/services/src/main/scala/scholarchain/services/http/Router.scala) |
| No raw `s3://` URI leaves the service | [Router.scala:98](../modules/services/src/main/scala/scholarchain/services/http/Router.scala), line 113; [SourcePaths.scala](../modules/services/src/main/scala/scholarchain/services/app/SourcePaths.scala) |
| Health responses hold no bucket, table, endpoint, or secret ID | [Health.scala:3-5](../modules/services/src/main/scala/scholarchain/services/app/Health.scala) |
| The audit never holds the API key, prompt text, raw model output, or question text | [Audit.scala:9-13](../modules/rag/src/main/scala/scholarchain/rag/workflow/Audit.scala) |
| Terraform refuses secret-shaped extra environment variables for the container | [infra/terraform/runtime/variables.tf:365-376](../infra/terraform/runtime/variables.tf) |
| Agent hooks: `secret-guard.sh` (file tools), `dangerous-command-guard.sh` (shell secret reads, recursive reads, scanners), and `Read`/`Edit` deny rules for state, tfvars, and plan files | `.claude/hooks/secret-guard.sh`, `.claude/hooks/dangerous-command-guard.sh`; [docs/agents.md](agents.md), section 4 "Terraform state" and section 6 |
| Experiment outputs are redacted and scanned before publication | [experiments/collectors/redact.py](../experiments/collectors/redact.py), [experiments/collectors/publish_raw.py](../experiments/collectors/publish_raw.py), [experiments/evaluation/p16/scan_outputs.py](../experiments/evaluation/p16/scan_outputs.py) |
| Deployment records redact account IDs, ARNs, and endpoint hostnames | [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md), "Redaction" |

**Residual risk.**

- The incidents O1 to O8 above show that printing to an agent terminal is not prevented. Scans run only over files.
- Terraform uses a `local` backend in all three stacks ([runtime/versions.tf:26](../infra/terraform/runtime/versions.tf), [storage/versions.tf:25](../infra/terraform/storage/versions.tf), [neptune-burst/versions.tf:16](../infra/terraform/neptune-burst/versions.tf)), so state is on the human's disk. Whether that disk is encrypted is not recorded.
- The `terraform` binary itself opens tfvars files during `fmt -check` and `validate` (a `KNOWN OPEN` item in [docs/agents.md](agents.md), section 4 "Terraform state").
- See the KNOWN OPEN items on recursive reads, scanners, symlinks, and `.gitignore` reliance in [docs/agents.md, section 6](agents.md#6-enforcement-mechanisms).

## 4. Over-permission

**Assets.** AWS resources and data, and the repository.

**Entry points.** Runtime IAM roles, deployment and loader roles, agent tool grants, and MCP servers.

**Controls.**

| Control | Path |
| --- | --- |
| Separate runtime and deployment identities; no role can change IAM; no wildcard action, `DeleteTable`, `s3:DeleteObject` on the artifact bucket, `neptune-db` write or delete, or `PutSecretValue`; a confused-deputy guard on the ECS trust policy | [infra/terraform/runtime/iam.tf:1-40](../infra/terraform/runtime/iam.tf) |
| The runtime reads Neptune read-only, with IAM database authentication | [reference.conf:48-50](../modules/core/src/main/resources/reference.conf); [runtime/neptune.tf](../infra/terraform/runtime/neptune.tf) line 62 |
| Trusted principals for storage roles must be roles or users in the same account; no account roots or wildcards | [infra/terraform/storage/variables.tf:140-143](../infra/terraform/storage/variables.tf) |
| One writer per path; per-agent Bash allowlists; code-reviewer has no write tools; unknown agents get a read-only fence | `.claude/hooks/agent-fence.sh`, `.claude/hooks/agent-policy.json`; [docs/agents.md](agents.md), sections 2 and 6 |
| MCP servers: GitHub read-only; AWS API read operations only, with consent for any mutation; Terraform registry only | [docs/agents.md](agents.md), section 7 |

**Residual risk.**

- The Step Functions role may call EMR `AddJobFlowSteps` ([iam.tf:13-14](../infra/terraform/runtime/iam.tf)). [docs/agents.md](agents.md#6-enforcement-mechanisms), "Limits of the EMR gates", states that credentials agents can reach must not allow `elasticmapreduce:AddJobFlowSteps`, `RunJobFlow`, or `states:StartExecution`, and that this IAM control is "the only one that holds" against the listed bypasses.
- Edge authentication is a single shared API key. There is no per-client identity, so any key holder can read any evidence, job, or explain record held by the instance, given its ID ([EvidenceService.scala:55-69](../modules/services/src/main/scala/scholarchain/services/app/EvidenceService.scala) looks up by ID only). Multi-tenant access control is not implemented.
- Neptune audit logs are not exported (accepted risk AWS-0075), and whether CloudTrail records `neptune-db` data-plane calls is UNVERIFIED ([infra/terraform/runtime/README.md:120-130](../infra/terraform/runtime/README.md)). No CloudTrail trail resource was found in [runtime/monitoring.tf](../infra/terraform/runtime/monitoring.tf). Account-level CloudTrail: not verified offline.

## 5. Denial of service and cost exhaustion

**Assets.** Query availability, the LLM and embedding budget, and the AWS bill.

**Entry points.**

- A request flood at the API Gateway `$default` route.
- Large or deeply nested bodies.
- Unbounded graph exploration.
- Long-running workflows.
- Queue flooding.
- Oversized EMR clusters.

**Controls.**

| Control | Path |
| --- | --- |
| API Gateway throttles: `$default` (all query variants) 1 req/s, burst 3; read-only GET routes 5 req/s, burst 10 | [infra/terraform/runtime/ingress.tf:88-148](../infra/terraform/runtime/ingress.tf); [runtime/variables.tf:392-433](../infra/terraform/runtime/variables.tf) |
| Body at most 16384 bytes; JSON depth at most 16; question at most 1000 characters; unknown fields refused | [Router.scala:165-174](../modules/services/src/main/scala/scholarchain/services/http/Router.scala); [QueryService.scala:58-59](../modules/services/src/main/scala/scholarchain/services/app/QueryService.scala); [Llm.scala:149](../modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala) |
| Bounded HTTP pools with an overflow pool that answers 503; bounded job queue (4 workers, queue 32); bounded idempotency store; circuit breakers | [JdkHttpServer.scala:24-35](../modules/services/src/main/scala/scholarchain/services/http/JdkHttpServer.scala); [QueryService.scala:283-337](../modules/services/src/main/scala/scholarchain/services/app/QueryService.scala); [reference.conf:186-199](../modules/core/src/main/resources/reference.conf) |
| Bounded graph exploration (depth, page size, 500 items, 25 template calls, one deadline) | [GraphService.scala:91-112](../modules/services/src/main/scala/scholarchain/services/app/GraphService.scala) |
| LLM cost bounds: 30000 tokens per question, output caps, 3 structured attempts, a single request deadline | [Llm.scala:148-164](../modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala); [Workflow.scala:165-232](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) |
| ECS maximum 1 to 4 tasks; EMR node counts, hard lifetime, and idle timeout validated; a monthly budget | [docs/service-limits.md](service-limits.md), sections 2.2, 2.3, and 2.5 |

**Residual risk.** The throttle buckets are shared across all clients. The Terraform file states: "Anyone on the internet can therefore keep $default throttled (429) and starve legitimate POST /v1/query calls". It lists this as a "RESIDUAL RISK for human acceptance" ([ingress.tf:106-116](../infra/terraform/runtime/ingress.tf)). There is no WAF ([ingress.tf:16-17](../infra/terraform/runtime/ingress.tf)).

Observed: D1 recorded throttled fractions that rise with concurrency ([derived da4249](../experiments/results/derived/d1-query-load-1task-dev/20261126T141634Z-da4249/tables.md)). One live demo query hit `WORKFLOW_DEADLINE_EXCEEDED`, and the EC2 vCPU quota blocked B version 2 run 1 ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), results 1 and 5).

## 6. Destructive commands

**Assets.** Cloud data (S3, DynamoDB, Neptune, S3 Vectors), Terraform-managed infrastructure, raw experiment results, and Git history.

**Entry points.** Agent Bash calls, AWS CLI and MCP calls, Terraform, and operational scripts.

**Controls.**

| Control | Path |
| --- | --- |
| Floor guard refuses destructive shell commands, `terraform apply`/`destroy` and state-mutating verbs, force push, destructive AWS operations, EMR step submission, cluster creation, and Step Functions starts | `.claude/hooks/dangerous-command-guard.sh`; [docs/agents.md](agents.md), section 6 table |
| Fence: write territories, create-only `experiments/results/raw/**`, human-only script modes, environment gating (`dev`, `staging` only) | `.claude/hooks/agent-fence.sh`, `.claude/hooks/agent-policy.json`; [docs/agents.md](agents.md), sections 4 to 6 |
| Human-only: `terraform plan`/`apply`/`destroy`, EMR submit, data destruction, commits and pushes | [CLAUDE.md](../CLAUDE.md), "Infrastructure and cloud"; [docs/agents.md](agents.md), sections 1 and 4 |
| Deletion protection on DynamoDB tables and on Neptune in dev and staging; artifact bucket versioning; IAM grants no delete on stores | [storage/variables.tf:164-168](../infra/terraform/storage/variables.tf); [runtime/neptune.tf:1-20](../infra/terraform/runtime/neptune.tf); [storage/s3.tf:33-36](../infra/terraform/storage/s3.tf); [runtime/iam.tf:20-21](../infra/terraform/runtime/iam.tf) |
| The Definition-of-done hook runs `sbt check` after source changes | `.claude/hooks/test-stop.sh`; [CLAUDE.md](../CLAUDE.md), "Definition of done" |

**Residual risk.**

- The fence is not a sandbox. Allowed interpreters (sbt, approved scripts, `python3` in owned directories, terraform providers) can write anywhere the OS user can.
- A hook that fails to start, or is killed, is assumed to let the tool run.
- The Bash tool runs zsh, while the fence models a shell from text.

All three points are documented with their probes in [docs/agents.md, section 6](agents.md#6-enforcement-mechanisms) ("Limits", "How the hooks fail", "What the fence is"). The Neptune graph was deleted without a final snapshot by human decision, because it is rebuildable from the load files ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Human decisions").

## 7. Provenance and audit tampering

**Assets.** Provenance sidecars, run manifests, the QueryAudit table, raw experiment results, deployment records, and container images.

**Entry points.**

- Edits to output files between stages.
- Rewrites of audit items.
- Edits to published raw results.
- Unrecorded review approvals.

**Controls.**

| Control | Path |
| --- | --- |
| Core `Provenance` on every stage output; a Hadoop job refuses an upstream output without a valid sidecar stating part-file counts and bytes | [Provenance.scala:67-83](../modules/core/src/main/scala/scholarchain/core/model/Provenance.scala); [modules/hadoop/README.md](../modules/hadoop/README.md), "Chain safety" |
| Spark Round 2 checks the Round 1 manifest SHA-256, run ID, status, and row counts | [Round2GraphAnalytics.scala:20-27](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round2GraphAnalytics.scala) |
| The SHA-256 of the export manifest is the `manifestChecksum` of every load run | [ExportManifest.scala:20-21](../modules/storage/src/main/scala/scholarchain/storage/phase6/ExportManifest.scala) |
| Content-addressed decision, candidate, evidence, bundle, and run IDs | [StableIds.scala](../modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala) |
| Create-once QueryAudit writes. A replay with a different item is refused (`REQUEST_ID_REUSED`), and no answer is served without its audit. | [CollaborationStores.scala:449-462](../modules/storage/src/main/scala/scholarchain/storage/dynamodb/CollaborationStores.scala); [Workflow.scala:30-46](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) |
| Raw experiment results are create-only (no Edit, overwrite, rm, or mv) with `SHA256SUMS` | [docs/agents.md](agents.md), section 2.1; for example [p16 SHA256SUMS](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/SHA256SUMS) |
| Immutable ECR image tags with scan on push; the deployed plan is pinned by SHA-256 | [infra/terraform/runtime/data_stores.tf:103-107](../infra/terraform/runtime/data_stores.tf); [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md), section 1 |

**Residual risk.**

| Item | Source |
| --- | --- |
| A same-size edit of a Hadoop part file passes the chain check and reuse | [modules/hadoop/README.md](../modules/hadoop/README.md), "Chain safety" |
| `provenance.json` differs on regeneration in all 14 runs (commit line and hashes only) | [docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md), open item 7 |
| Code-reviewer approvals and the provenance diff have no file other than agent reports | same, "Process notes" |
| Several subagent reports were not recovered | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), open item 3 |
| `docs/agent-runs/**` has no owner, so no agent may write phase evidence there | [docs/agents.md](agents.md), section 2.2 |
| No Neptune audit log export; Session Manager logging not configured | [infra/terraform/runtime/README.md:120-130](../infra/terraform/runtime/README.md) |
