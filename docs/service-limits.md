# ScholarChain service limits and Region choices

Owner: documentation-engineer. Describes the repository at commit `1782097130f48f2e62c8cb276963dd446c3c1564`.

**Scope.** This file lists only limits and Region choices that appear in Terraform files, configuration (`reference.conf`), code constants, or the Phase 15 and Phase 16 records. Each row cites its source. Nothing was checked against AWS or the web while writing it. The work order is offline, and the cloud stack was torn down after Phase 15 ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Overview").

- **"not verified offline"** means the statement is about current AWS quotas or Region availability and no recorded file verifies it.
- **"value in code"** means the number is what the code enforces. It is not a claim about what AWS allows.

Related: [docs/architecture.md](architecture.md), [docs/api.md](api.md), [docs/threat-model.md](threat-model.md), [docs/runbook.md](runbook.md), [docs/evaluation.md](evaluation.md), [README.md](../README.md), [docs/deliverables.md](deliverables.md).

## 1. Region

| Item | Value | Source |
| --- | --- | --- |
| Region of the storage stack | `us-east-2` ("human decision: us-east-2") | [infra/terraform/storage/variables.tf:1-4](../infra/terraform/storage/variables.tf) |
| Region of the runtime stack | `us-east-2` | [infra/terraform/runtime/variables.tf:3-6](../infra/terraform/runtime/variables.tf) |
| Region of the neptune-burst stack | `us-east-2` ("human decision: us-east-2") | [infra/terraform/neptune-burst/variables.tf:1-4](../infra/terraform/neptune-burst/variables.tf) |
| Region of the cloud experiments | `us-east-2` for A, B, D1, D2, E, and F; empty for the local runs H and P16 | `region` field of each file in [experiments/manifests/](../experiments/manifests/) |
| Region of the Phase 14 dev deployment | `us-east-2` | [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md), section 1 |
| Region in application config | `CHANGE_ME` placeholder, supplied at deploy time | [modules/core/src/main/resources/reference.conf:29](../modules/core/src/main/resources/reference.conf) |

**Region availability** of each service used is **not verified offline**. The services are S3, S3 Vectors, DynamoDB, Neptune, EMR (`emr-spark-8.1.0`), ECS Fargate on ARM64, API Gateway HTTP APIs with VPC links, Cloud Map, Secrets Manager, KMS, Step Functions, and AWS Budgets. The stacks were applied in `us-east-2` during earlier phases (for example the Phase 14 deployment record above), so at that time those resources existed there. No file in the sources records a current availability check.

## 2. AWS-side limits that the implementation sets or relies on

### 2.1 Ingress (API Gateway HTTP API)

| Limit | Value | Source |
| --- | --- | --- |
| Integration timeout | 30000 ms; the file states "HTTP API integration timeout is at most 30 s" | [infra/terraform/runtime/ingress.tf:16](../infra/terraform/runtime/ingress.tf), line 86 |
| Read-only GET routes, steady rate | default 5 req/s, allowed range (0, 50] | [runtime/variables.tf:392-400](../infra/terraform/runtime/variables.tf) |
| Read-only GET routes, burst | default 10, allowed range [1, 100] | [runtime/variables.tf:403-411](../infra/terraform/runtime/variables.tf) |
| `$default` route (all `POST /v1/query` variants), steady rate | default 1 req/s, must not exceed the GET rate | [runtime/variables.tf:414-422](../infra/terraform/runtime/variables.tf) |
| `$default` route, burst | default 3, must not exceed the GET burst | [runtime/variables.tf:425-433](../infra/terraform/runtime/variables.tf) |
| Throttle scope | Shared token buckets per route across all clients; not per client, key, or IP | [ingress.tf:106-116](../infra/terraform/runtime/ingress.tf) |
| Request-count alarm | more than 1000 requests in 5 minutes | [runtime/variables.tf:436-444](../infra/terraform/runtime/variables.tf) |
| 4xx alarm | more than 100 4xx in 5 minutes | [runtime/variables.tf:447-455](../infra/terraform/runtime/variables.tf) |
| WAF | none ("no WAF on HTTP APIs" is listed as an accepted limit) | [ingress.tf:16-17](../infra/terraform/runtime/ingress.tf) |

Observed under load: D1 run `20261126T141634Z-da4249` recorded a `throttled_fraction` of 0.0625 at concurrency 16 and 0.375 at concurrency 64 ([derived tables](../experiments/results/derived/d1-query-load-1task-dev/20261126T141634Z-da4249/tables.md)).

### 2.2 Compute (ECS Fargate)

| Limit | Value | Source |
| --- | --- | --- |
| Service tasks | min 1. Max `ecs_service_max_capacity`, default 1, allowed 1 to 4 ("so Fargate cost is capped at 4 tasks") | [runtime/variables.tf:291-300](../infra/terraform/runtime/variables.tf); [ecs.tf:254-255](../infra/terraform/runtime/ecs.tf) |
| Why one task | Job registry, idempotency store, evidence index, breakers, and snapshot live in process memory | [ecs.tf:1-15](../infra/terraform/runtime/ecs.tf) |
| CPU target tracking | default 60 percent, allowed 10 to 80; scale-out cooldown 60 s, scale-in cooldown 300 s | [runtime/variables.tf:302-311](../infra/terraform/runtime/variables.tf); [ecs.tf:268-270](../infra/terraform/runtime/ecs.tf) |
| Task size | 1024 CPU units, 2048 MiB; the JVM heap is 75 percent of memory | [runtime/variables.tf:313-323](../infra/terraform/runtime/variables.tf) |
| CPU architecture | `ARM64` default (`X86_64` allowed) | [runtime/variables.tf:325-334](../infra/terraform/runtime/variables.tf) |
| Log retention | 14 days, one of 1, 3, 5, 7, 14, 30 | [runtime/variables.tf:379-387](../infra/terraform/runtime/variables.tf) |

### 2.3 Batch (EMR, Step Functions) and EC2 quota

| Limit | Value | Source |
| --- | --- | --- |
| EMR release | `emr-spark-8.1.0` (Spark 4.1.1); `emr-7.x.y` accepted for the Hadoop smoke path | [runtime/variables.tf:508-517](../infra/terraform/runtime/variables.tf) |
| Primary node | 1 x `m5.xlarge` | [runtime/variables.tf:525-529](../infra/terraform/runtime/variables.tf) |
| Core nodes | `m5.2xlarge`, default 2, allowed 1 to 3 | [runtime/variables.tf:531-546](../infra/terraform/runtime/variables.tf) |
| Task units (On-Demand) | `m5.2xlarge`, default max 1, allowed 0 to 2 | [runtime/variables.tf:559-574](../infra/terraform/runtime/variables.tf) |
| Worker EBS | 128 GiB gp3, allowed 64 to 512 | [runtime/variables.tf:548-557](../infra/terraform/runtime/variables.tf) |
| Idle auto-termination | 900 s default, allowed 60 to 7200 (API range stated as 60 to 604800). Phase 15 measured that short command-runner steps do not reset the idle clock. | [runtime/variables.tf:576-585](../infra/terraform/runtime/variables.tf) |
| Hard cluster lifetime | 130 min default, allowed 30 to 360; experiments A and B set 150 | [runtime/variables.tf:587-596](../infra/terraform/runtime/variables.tf) |
| Pipeline state machine timeout | 10800 s | [runtime/variables.tf:600-604](../infra/terraform/runtime/variables.tf) |
| EC2 vCPU quota (account) | 24. It blocked B version 2 run 1 (59 RunInstances refusals, `Client.VcpuLimitExceeded`). An increase to 40 was requested and was not approved as of the Phase 15 record. Its later state was not checked. | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), results 1 and 4, open item 14 |
| Current EC2 and EMR quotas | not verified offline | none |

### 2.4 Data stores

| Store | Limit or setting | Source |
| --- | --- | --- |
| DynamoDB | `PAY_PER_REQUEST` (on-demand); deletion protection on by default; point-in-time recovery block present | [infra/terraform/storage/dynamodb.tf:71-74](../infra/terraform/storage/dynamodb.tf), line 107; [storage/variables.tf](../infra/terraform/storage/variables.tf) `dynamodb_deletion_protection` |
| DynamoDB batch reads and writes | Retries are bounded in code ([BatchRetry.scala](../modules/storage/src/main/scala/scholarchain/storage/dynamodb/BatchRetry.scala)). The current AWS batch-size quotas are not verified offline. | code |
| Neptune instance class | `db.t4g.medium` (runtime and neptune-burst stacks) | [runtime/variables.tf:460-464](../infra/terraform/runtime/variables.tf); [neptune-burst/variables.tf:71-74](../infra/terraform/neptune-burst/variables.tf) |
| Neptune access | IAM database authentication on; port 8182 from the service and loader-host security groups only; backup retention 7 days when protected, else 1 | [infra/terraform/runtime/neptune.tf:1-20](../infra/terraform/runtime/neptune.tf), lines 62-70 |
| Neptune port in config | 8182 | [reference.conf:47](../modules/core/src/main/resources/reference.conf) |
| Graph query result cap | `ReadQuery.MaxLimit` = 500 rows per template call | [GraphReader.scala:51](../modules/storage/src/main/scala/scholarchain/storage/ports/GraphReader.scala) |
| S3 Vectors index | `float32`, dimension 1024, `cosine` | [infra/terraform/storage/s3vectors.tf:52-54](../infra/terraform/storage/s3vectors.tf); [reference.conf:78-79](../modules/core/src/main/resources/reference.conf) |
| S3 Vectors record rules | key at most 1024 characters; at most 50 metadata keys; filterable metadata at most 2 KB; total metadata at most 40 KB (CLASSIC) or 100 KB (ENHANCED); at most 10 non-filterable keys of 1 to 63 characters; empty metadata arrays refused (confirmed by the service in Phase 7). The file states these were taken from AWS documentation, checked 2026-11-18. They are not re-verified here: not verified offline. | [S3VectorsRules.scala:4-46](../modules/storage/src/main/scala/scholarchain/storage/vectors/S3VectorsRules.scala) |
| S3 Vectors skip-check batch | `lookupBatchSize` at most 500 keys per GetVectors | [VectorIngestionDriver.scala:35](../modules/storage/src/main/scala/scholarchain/storage/ingest/VectorIngestionDriver.scala) |
| S3 artifact bucket | noncurrent versions expire after 30 days; `logs/` objects after 90 days; public access blocked; SSE-KMS | [storage/variables.tf:152-162](../infra/terraform/storage/variables.tf); [storage/s3.tf:27-47](../infra/terraform/storage/s3.tf) |
| IAM role sessions | 3600 s maximum for the storage-stack roles | [storage/variables.tf:146-150](../infra/terraform/storage/variables.tf) |
| OpenSearch | Optional and not deployed (`storage.opensearch.enabled = false`) | [reference.conf:82](../modules/core/src/main/resources/reference.conf); [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), section 2 |

### 2.5 Cost limits

| Limit | Value | Source |
| --- | --- | --- |
| AWS Budgets monthly budget | default `"10"` USD with e-mail alerts | [infra/terraform/storage/variables.tf:176-180](../infra/terraform/storage/variables.tf); [storage/budgets.tf](../infra/terraform/storage/budgets.tf) |
| Monthly spend limit (as recorded) | "Monthly spend limit set to 27 USD, down from 1000." The record does not name the service the limit is set on. | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), result 4 and "Human decisions" |
| Experiment cost ceilings | A 4.0 USD, B version 2 6.0 USD | [runtime/variables.tf:587-590](../infra/terraform/runtime/variables.tf) (description); Phase 15 gate result 4 |
| Billing totals | Quoted in the Phase 15 gate result 4 ("console values lag"); not re-checked | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) |

## 3. Application limits (configuration contract and code constants)

### 3.1 REST service (`services.*`, [reference.conf:158-204](../modules/core/src/main/resources/reference.conf))

| Key | Default | Allowed | Line |
| --- | --- | --- | --- |
| `services.http.host` / `port` | `127.0.0.1` / 8080 | port 1 to 65535 | 161-162 |
| `services.http.max-request-body-bytes` | 16384 | 1 to 1048576 | 163 |
| `services.query.sync-window` | 5s | below `request-timeout` | 175 |
| `services.query.request-timeout` | 75s | above the workflow worst case (65 s with defaults), at most 10 min | 172-176 |
| `services.graph.max-depth` | 2 | 1 to 3 | 179 |
| `services.graph.default-page-size` / `max-page-size` | 25 / 100 | max 1 to 500 | 180-181 |
| `services.graph.call-timeout` | 10s | below `request-timeout` | 184 |
| `services.circuit-breaker.failure-threshold` / `open-duration` | 5 / 30s | 1 to 100 / up to 10m | 187-188 |
| `services.retry.max-attempts` | 2 | 1 to 3 (idempotent reads only) | 192 |
| `services.idempotency.record-ttl` | 24h | above `request-timeout`, at most 7d | 195 |
| `services.jobs.max-concurrent` / `queue-capacity` | 4 / 32 | 1 to 64 / 1 to 10000 | 198-199 |

Code constants in `modules/services`:

| Constant | Value | Source |
| --- | --- | --- |
| Jobs retained, idempotency records, evidence items | 10000, 10000, 50000 | [ServicesApp.scala:29-35](../modules/services/src/main/scala/scholarchain/services/api/ServicesApp.scala) |
| Graph call pool | 8 threads, queue 32 | same, lines 33-34 |
| HTTP pools | API 32 threads (queue 64), front 4 (queue 1024), overflow 2 (queue 256), backlog 128 | [JdkHttpServer.scala:41-52](../modules/services/src/main/scala/scholarchain/services/http/JdkHttpServer.scala), line 107 |
| Path length | 2048 characters | [Router.scala:72](../modules/services/src/main/scala/scholarchain/services/http/Router.scala) |
| JSON nesting depth of the query body | 16 | [QueryService.scala:58-59](../modules/services/src/main/scala/scholarchain/services/app/QueryService.scala) |
| Minimum API key length | 16 | [Auth.scala:27-28](../modules/services/src/main/scala/scholarchain/services/app/Auth.scala) |
| API key refresh | every 5 minutes | [ServicesRuntime.scala:230](../modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala) |
| Graph exploration | at most 500 items and 25 template calls; cursor at most 512 characters | [GraphService.scala:455-458](../modules/services/src/main/scala/scholarchain/services/app/GraphService.scala), line 84 |
| Facts per evidence response | 40 | [EvidenceService.scala:52-53](../modules/services/src/main/scala/scholarchain/services/app/EvidenceService.scala) |

### 3.2 Request path and workflow (`modules/rag`, `storage.request-path`)

| Limit | Value | Source |
| --- | --- | --- |
| Store call bounds | connect 3s, socket 10s, attempt 10s, call 10s, max attempts 2, total budget 15s | [reference.conf:92-99](../modules/core/src/main/resources/reference.conf) |
| Workflow deadline | stage budget 20 s plus total budget: `timeoutMillis` 35 s, audit reserve 15 s; worst case 65 s | [Workflow.scala:165-232](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) (comment), lines 271-290 |
| Token budget | question 1000 chars, prompt 24000 chars, planner output 600 tokens, synthesis output 1500 tokens, total 30000 tokens per question | [Llm.scala:148-154](../modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala) |
| Structured-output retries | 3 attempts per stage, allowed 1 to 5 | [Llm.scala:163-164](../modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala) |
| Evidence bundle | 80 deterministic and 12 semantic items | [Evidence.scala:202](../modules/rag/src/main/scala/scholarchain/rag/workflow/Evidence.scala) |
| LLM adapter | request timeout 60 s, 3 attempts (allowed 1 to 6), backoff 1 s to 20 s, response at most 256 KiB, `https` only | [AnthropicMessagesClient.scala:71-107](../modules/rag/src/main/scala/scholarchain/rag/llm/AnthropicMessagesClient.scala) |
| Audit TTL | 90 days | [Workflow.scala:241](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) |
| Embedding | provider `voyage`, model `voyage-4-lite`, dimension 1024 | [reference.conf:136-139](../modules/core/src/main/resources/reference.conf) |
| Chunking | 512 max tokens, 64 overlap | [reference.conf:149-152](../modules/core/src/main/resources/reference.conf) |
| Provider-side rate limits and quotas (Anthropic, Voyage) | not verified offline | none |

Recorded behaviour against these limits: one live demo query returned `WORKFLOW_DEADLINE_EXCEEDED` (HTTP 504). It is recorded in a file held outside the repository ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), result 5).

### 3.3 Batch stages

| Limit | Value | Source |
| --- | --- | --- |
| Hadoop reducers | 4 | [PipelineConfig.scala:154](../modules/hadoop/src/main/scala/scholarchain/hadoop/pipeline/PipelineConfig.scala) |
| Max block size, exact group size | 1000, 5000 | same, lines 155-156 |
| Oversize team threshold, team expansion limit | 100, 5000 | same, lines 157-158 |
| Year range | 1000 to 2027 | same, lines 159-160 |
| dblp record, prolog, and input line size | 16 MiB, 1 MiB, 64 MiB | [modules/hadoop/README.md](../modules/hadoop/README.md), "Running" table |
| Rejected-record raw text kept | first 16,384 characters | README, "Rejected records" |
| Graph representative-work cap, maximum-team cap | 5 and 100 | [reference.conf:116](../modules/core/src/main/resources/reference.conf), line 121 |

## 4. Decided limitations

| Limitation | Source |
| --- | --- |
| One ECS task (in-memory state). A replacement task loses jobs and idempotency records (tested by F). | [ecs.tf:1-15](../infra/terraform/runtime/ecs.tf); [f-task-recovery-dev manifest](../experiments/manifests/f-task-recovery-dev.json) |
| Throttles are shared, so a cheap flood can starve queries ("RESIDUAL RISK for human acceptance") | [ingress.tf:106-116](../infra/terraform/runtime/ingress.tf) |
| Hadoop has not run on EMR; `s3://` inputs are refused | [modules/hadoop/README.md](../modules/hadoop/README.md), "Running"; Phase 15 gate, "Human decisions" |
| OpenSearch not deployed | Phase 16 report, section 2 |
| No Neptune audit log export (accepted risk) | [infra/terraform/runtime/README.md](../infra/terraform/runtime/README.md), AWS-0075 row |
