# ScholarChain architecture

Owner: documentation-engineer. Describes the repository at commit `1782097130f48f2e62c8cb276963dd446c3c1564`.

Every statement cites a path in the repository. A fact the repository does not hold is marked "not recorded". A fact that only the live stack could confirm is marked "not replayed: needs the live stack". The cloud stack was torn down after the Phase 15 window ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Overview"), so nothing here was checked against AWS.

Diagrams are Mermaid source, not rendered.

Related documents: [README.md](../README.md), [docs/deliverables.md](deliverables.md), [docs/data-lineage.md](data-lineage.md), [docs/api.md](api.md), [docs/service-limits.md](service-limits.md), [docs/threat-model.md](threat-model.md), [docs/runbook.md](runbook.md), [docs/evaluation.md](evaluation.md), [docs/version-record.md](version-record.md), [docs/demo-script.md](demo-script.md), [docs/release-manifest.md](release-manifest.md), and [reports/final-report.md](../reports/final-report.md).

## 1. Modules and compile-time edges

The allowed edges are listed in [CLAUDE.md](../CLAUDE.md) ("Module dependency boundaries"). They are copied here. The build ([build.sbt](../build.sbt), owned by build-engineer) is meant to make any other edge fail.

| Module | May depend on | Why (CLAUDE.md) |
| --- | --- | --- |
| `modules/core` | nothing (Scala stdlib and approved serialization/config libraries only) | Shared domain records, stable identifiers, serialization and configuration contracts. It must stay a leaf so every module can use it. |
| `modules/hadoop` | core | MapReduce parsing emits core records. |
| `modules/entity-resolution` | core | Scoring features and match decisions work on core records and `MatchCandidate` artifacts. |
| `modules/spark` | core, entity-resolution | Graph construction applies match decisions. `MatchDecision`, `MatchOutcome`, the decision ID, and the codec are a shared contract in core. |
| `modules/storage` | core | Loaders and adapters persist core records and graph outputs. |
| `modules/rag` | core, storage | Retrieval fusion reads Neptune, S3 Vectors, DynamoDB, and OpenSearch only through storage's adapter interfaces. rag never builds its own AWS clients. |
| `modules/services` | core, storage, rag | Runtime composition: REST routes, health checks, and wiring of the runtime modules. |

The rules that follow from the table (CLAUDE.md):

- Nothing depends on `modules/services`.
- Nothing depends on `modules/hadoop` or `modules/spark`. They are batch leaves. They exchange data with later stages only through versioned artifacts typed by core contracts.
- `services` does not depend on hadoop, spark, or entity-resolution.
- The cross-module test project under `tests/` may depend on any module, in Test scope only.

```mermaid
flowchart LR
  core[modules/core]
  hadoop[modules/hadoop] --> core
  er[modules/entity-resolution] --> core
  spark[modules/spark] --> core
  spark --> er
  storage[modules/storage] --> core
  rag[modules/rag] --> core
  rag --> storage
  services[modules/services] --> core
  services --> storage
  services --> rag
```

## 2. Build-time (batch) view

The batch stages exchange files, not compile-time calls. Each stage writes a core `Provenance` sidecar ([modules/core/src/main/scala/scholarchain/core/model/Provenance.scala:67](../modules/core/src/main/scala/scholarchain/core/model/Provenance.scala)). [docs/data-lineage.md](data-lineage.md) follows one record through every hop.

```mermaid
flowchart TB
  subgraph DS[datasets/]
    M[dataset-manifest.yaml<br/>checksums, snapshot labels]
    RAW[raw downloads and committed samples<br/>dblp, openalex, crossref, opencitations, ror]
  end

  subgraph H[modules/hadoop: MapReduce, PipelineDriver]
    IV[InputVerification<br/>sha256 against the manifest]
    J01[J01 DblpExtract / J02 SourceNormalize]
    J03[J03, J04a, J04b<br/>exact identifiers]
    J05[J05a, J05b, J05c<br/>bounded blocking keys, oversize blocks]
    J06[J06a, J06b<br/>MatchCandidate artifacts]
    J07[J07, J08<br/>teams, coauthor pairs]
    J09[J09 GraphCandidateExport]
  end

  subgraph ER[modules/entity-resolution: DecisionPipeline]
    POL[er-policy-v2: exact ids, rules,<br/>score, bounded LLM band]
    DEC[MatchDecision JSON Lines<br/>accepted, rejected, unresolved, conflict]
  end

  subgraph SP[modules/spark: Phase 6 rounds]
    R1[Round1GraphBuild]
    R2[Round2GraphAnalytics<br/>breadth, components, coreness]
    R3[Round3GraphAnalytics<br/>communities, bridges, paths]
    R4[Round4Exports<br/>windows, summaries, export]
  end

  subgraph ST[modules/storage loaders and rag ingest]
    NP[NeptunePrepMain / NeptuneBulkPrep<br/>openCypher CSV]
    P6[Phase6Loads]
    CS[CollaborationSnapshotMain]
    VI[ProfileSourceMain, SemanticIngestMain<br/>VectorIngestionDriver]
  end

  S3[(S3 artifact bucket)]
  NEP[(Amazon Neptune)]
  DDB[(DynamoDB tables)]
  S3V[(S3 Vectors indexes)]
  OS[(OpenSearch: optional, not deployed)]

  M --> IV
  RAW --> IV --> J01 --> J03
  J01 --> J05 --> J06
  J01 --> J07 --> J09
  J03 --> J09
  J06 -->|match-candidates| POL
  J03 -->|J04b exact groups| POL
  POL --> DEC
  J09 --> R1
  DEC -->|accepted decisions| R1
  R1 --> R2 --> R3 --> R4
  R4 -->|Round 4 export| NP
  R4 --> P6
  R4 --> CS
  CS --> VI
  NP -->|bulk load submitted by a human| NEP
  P6 --> DDB
  P6 --> S3
  CS --> S3
  VI -->|Voyage embeddings| S3V
  OS -.-> ST

  HUMAN{{Human only: EMR submit,<br/>Step Functions start, terraform apply,<br/>Neptune bulk-load submit}}
  HUMAN -.-> SP
  HUMAN -.-> NEP
```

Sources for the diagram:

| Element | Source |
| --- | --- |
| Hadoop job graph J01 to J09 | [modules/hadoop/README.md](../modules/hadoop/README.md), "Job graph" |
| Input verification against the manifest | [modules/hadoop/README.md](../modules/hadoop/README.md), "Input verification"; [InputVerification.scala:41](../modules/hadoop/src/main/scala/scholarchain/hadoop/pipeline/InputVerification.scala) |
| Blocking and `MatchCandidate` production | [BlockingTasks.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/BlockingTasks.scala), [CandidateFeatures.scala](../modules/hadoop/src/main/scala/scholarchain/hadoop/blocking/CandidateFeatures.scala); contract in [MatchCandidate.scala:69](../modules/core/src/main/scala/scholarchain/core/model/MatchCandidate.scala) |
| Decision stage and its outputs | [DecisionPipeline.scala:75-90](../modules/entity-resolution/src/main/scala/scholarchain/er/pipeline/DecisionPipeline.scala); record in [MatchDecision.scala:29](../modules/core/src/main/scala/scholarchain/core/model/MatchDecision.scala) |
| Spark rounds | [Round1GraphBuild.scala](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round1GraphBuild.scala), [Round2GraphAnalytics.scala:20](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round2GraphAnalytics.scala), [Round3GraphAnalytics.scala:19](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round3GraphAnalytics.scala), [Round4Exports.scala:19](../modules/spark/src/main/scala/scholarchain/spark/phase6/Round4Exports.scala) |
| Loaders | [NeptunePrepMain.scala:13](../modules/storage/src/main/scala/scholarchain/storage/loader/NeptunePrepMain.scala), [NeptuneLoader.scala:21](../modules/storage/src/main/scala/scholarchain/storage/neptune/NeptuneLoader.scala) (the bulk-load request is built in code and submitted by a human), [Phase6Loads.scala:142](../modules/storage/src/main/scala/scholarchain/storage/loader/Phase6Loads.scala), [CollaborationSnapshotMain.scala:17](../modules/storage/src/main/scala/scholarchain/storage/loader/CollaborationSnapshotMain.scala), [SemanticIngestMain.scala:20](../modules/rag/src/main/scala/scholarchain/rag/ingest/SemanticIngestMain.scala), [VectorIngestionDriver.scala](../modules/storage/src/main/scala/scholarchain/storage/ingest/VectorIngestionDriver.scala) |
| OpenSearch optional and not deployed | `storage.opensearch.enabled = false` in [reference.conf:82](../modules/core/src/main/resources/reference.conf); "OpenSearch is optional and was not deployed" ([docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), section 2, group 3) |
| EMR submission is human-only | [docs/agents.md](agents.md), section 4, "EMR submission" |

Where each stage actually ran, as recorded:

| Stage | Where it ran | Evidence |
| --- | --- | --- |
| Hadoop J01 to J09 | Locally only (LocalJobRunner). "Hadoop MapReduce ran only locally." | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Human decisions"; run `h-hadoop-local-export/20261125T140351Z-e8e736` ([raw](../experiments/results/raw/h-hadoop-local-export/20261125T140351Z-e8e736/), [derived](../experiments/results/derived/h-hadoop-local-export/20261125T140351Z-e8e736/tables.md)) |
| Hadoop on EMR | Not run. The README states that `s3://` inputs are refused until a mapping rule exists. | [modules/hadoop/README.md](../modules/hadoop/README.md), "Running" and "Open before EMR runs" |
| Entity resolution | Phase 5 decision run. Its metrics were recomputed offline in Phase 16 group 1. Real LLM adjudication was not run. | [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), section 3.1; Phase 15 gate open item 5 |
| Spark rounds | EMR (`emr-spark-8.1.0`), experiment A version 2, all five rounds `COMPLETE` | [derived tables for run 20261125T225339Z-d2d87a-rr1](../experiments/results/derived/a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1/tables.md) |
| Neptune, DynamoDB, S3 Vectors loads | Earlier phases, run by a human. The run evidence is outside the sources used for this document, except the vector-ingestion evidence that the Phase 15 gate cites (`docs/agent-runs/phase-08/vector-ingestion-evidence.md`, not read here). | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), "Evidence locations" |

## 3. Runtime view

The runtime is one JVM process: `modules/services` composes `rag` and `storage` ([ServicesRuntime.scala](../modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala)). The Terraform runtime stack runs it as one ECS Fargate service behind an API Gateway HTTP API ([infra/terraform/runtime/ecs.tf:1-15](../infra/terraform/runtime/ecs.tf), [infra/terraform/runtime/ingress.tf:1-17](../infra/terraform/runtime/ingress.tf)).

```mermaid
flowchart LR
  C[Client] -->|HTTPS, X-API-Key| GW[API Gateway HTTP API<br/>stage throttles]
  GW -->|VPC link, Cloud Map| SVC

  subgraph SVC[ECS Fargate task: modules/services]
    R[Router<br/>IDs, auth, body bound, errors]
    Q[QueryService<br/>idempotency, breaker, bounded jobs]
    G[GraphService<br/>fixed query catalogue]
    EV[EvidenceService / ExplainService<br/>in-memory index and jobs]
    subgraph RAG[modules/rag CollaborationWorkflow]
      P[plan: QueryPlannerAgent + PlanParser allowlist]
      RS[resolve: ResearcherResolver]
      RT[retrieve: metrics, paths, communities,<br/>ranking, semantic context]
      B[bundle: EvidenceBundleView]
      SY[synthesize: AnswerSynthesisAgent]
      V[verify: TypedClaimVerifier]
      CO[compose: ClaimTemplates]
      AU[audit: create-once QueryAudit write]
    end
  end

  R --> Q --> P --> RS --> RT --> B --> SY --> V --> CO --> AU
  R --> G
  R --> EV

  subgraph PORTS[modules/storage ports]
    GR[GraphReader]
    KV[DynamoDB stores]
    VS[VectorStore]
    OBJ[ObjectStore]
    SEC[SecretSource]
  end

  RT --> GR & KV & VS & OBJ
  RS --> GR & KV
  G --> GR
  AU --> KV

  GR --> NEP[(Neptune, read-only)]
  KV --> DDB[(DynamoDB)]
  VS --> S3V[(S3 Vectors)]
  OBJ --> S3[(S3: collaboration snapshot,<br/>semantic text)]
  SEC --> SM[(Secrets Manager)]

  P -->|LlmClient| LLM[[Anthropic Messages API]]
  SY -->|LlmClient| LLM
  RT -->|Embedder| EMB[[Voyage embeddings API]]
```

Sources for the diagram:

| Element | Source |
| --- | --- |
| Routes and request pipeline | [ServicesApp.scala:267-281](../modules/services/src/main/scala/scholarchain/services/api/ServicesApp.scala), [Router.scala:41-60](../modules/services/src/main/scala/scholarchain/services/http/Router.scala); details in [docs/api.md](api.md) |
| Workflow stages in order | `timed("plan")` to `timed("verify")` at [Workflow.scala:515-645](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala); the audit write at [Workflow.scala:420](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala); class comment at [Workflow.scala:312-317](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) ("plan, resolve, retrieve ..., build the bundle, synthesise, verify, compose, audit") |
| Stores reached only through storage ports | [Workflow.scala:315-316](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) ("No AWS client is built here"); [Ports.scala:54](../modules/rag/src/main/scala/scholarchain/rag/workflow/Ports.scala) (`WorkflowStores`) |
| Which port is backed by which store | [ServicesRuntime.scala:268-330](../modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala): graph reader (Neptune), metric cache and entity-link cache (DynamoDB), vector store (S3 Vectors), object store (S3), and the collaboration snapshot, which backs the directory, community and ranking ports |
| Neptune read-only for runtime | `storage.neptune.read-only = true` ([reference.conf:50](../modules/core/src/main/resources/reference.conf)); IAM header of [infra/terraform/runtime/iam.tf:1-21](../infra/terraform/runtime/iam.tf) |
| LLM call | [AnthropicMessagesClient.scala:288](../modules/rag/src/main/scala/scholarchain/rag/llm/AnthropicMessagesClient.scala), wired at [ServicesRuntime.scala](../modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala) line 305; the planner and synthesis agents call it through `LlmClient` ([Llm.scala:100](../modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala)) |
| Embedding call | [VoyageClient.scala](../modules/rag/src/main/scala/scholarchain/rag/embedding/VoyageClient.scala), model `voyage-4-lite` by default ([reference.conf:138](../modules/core/src/main/resources/reference.conf)) |
| Answer text comes from templates, not the model | [Workflow.scala:64-70](../modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala) ("no model-written text is part of the response") |
| One task, in-memory state | [infra/terraform/runtime/ecs.tf:1-15](../infra/terraform/runtime/ecs.tf) |
| API Gateway, VPC link, Cloud Map | [infra/terraform/runtime/ingress.tf:1-17](../infra/terraform/runtime/ingress.tf) |

The generation model ID is configured at deploy time (`rag.generation-model-id`, placeholder `CHANGE_ME` in [reference.conf:133](../modules/core/src/main/resources/reference.conf); Terraform variable `generation_model_id`, default empty, in [infra/terraform/runtime/variables.tf](../infra/terraform/runtime/variables.tf)). The recorded value is `claude-sonnet-5-5`: in the Phase 14 paid smoke ([docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 13) and in the Phase 15 D1 runs (the `modelId` field in both D1 raw `results.jsonl` files under [experiments/results/raw/d1-query-load-1task-dev/](../experiments/results/raw/d1-query-load-1task-dev/)). For the other Phase 15 runs (E and the live demo) it is not recorded. See [docs/release-manifest.md](release-manifest.md) section 7.

## 4. Infrastructure stacks

All AWS infrastructure is Terraform under `infra/terraform/` (CLAUDE.md, "Infrastructure and cloud"). A human runs every `plan` and `apply` ([docs/agents.md](agents.md), sections 4 and 5).

| Stack | Purpose (from the file headers read) | Files |
| --- | --- | --- |
| `infra/terraform/storage` | S3 artifact bucket, DynamoDB tables, S3 Vectors bucket and indexes, KMS, IAM roles, a monthly budget | [s3.tf](../infra/terraform/storage/s3.tf), [dynamodb.tf](../infra/terraform/storage/dynamodb.tf), [s3vectors.tf](../infra/terraform/storage/s3vectors.tf), [iam.tf](../infra/terraform/storage/iam.tf), [budgets.tf](../infra/terraform/storage/budgets.tf) |
| `infra/terraform/runtime` | Network, ECS service, API Gateway ingress, runtime Neptune (gated), EMR (gated), Step Functions pipeline (gated), monitoring, IAM | [ecs.tf](../infra/terraform/runtime/ecs.tf), [ingress.tf](../infra/terraform/runtime/ingress.tf), [neptune.tf](../infra/terraform/runtime/neptune.tf), [emr.tf](../infra/terraform/runtime/emr.tf), [pipeline.tf](../infra/terraform/runtime/pipeline.tf), [iam.tf](../infra/terraform/runtime/iam.tf), [README.md](../infra/terraform/runtime/README.md) |
| `infra/terraform/neptune-burst` | A separate Neptune cluster with a bastion | [neptune.tf](../infra/terraform/neptune-burst/neptune.tf), [bastion.tf](../infra/terraform/neptune-burst/bastion.tf) |

Container image: [packaging/services/Dockerfile](../packaging/services/Dockerfile). Operational scripts: [infra/scripts/](../infra/scripts/) and [scripts/](../scripts/). Limits and Region: [docs/service-limits.md](service-limits.md).

## 5. Agent and orchestration model

The project is built by Claude Code agents under a written constitution, [docs/agents.md](agents.md) (owner factory-engineer). This section summarises it and does not replace it.

- **One router.** The main Claude Code session is the orchestrator. It reads [docs/agents.md](agents.md), picks the owning agent, and invokes it. Subagents do not invoke one another ([docs/agents.md](agents.md), section 1).
- **One owner per path.** The ownership table ([docs/agents.md](agents.md), section 2) gives every path at most one writing agent. The machine-readable form is `.claude/hooks/agent-policy.json`.
- **Humans hold the dangerous steps.** Only the human stages, commits, and pushes. `terraform plan` and `apply`, EMR submission, Step Functions starts, and deployments to `course` are human-only ([docs/agents.md](agents.md), sections 1, 4, and 5).
- **Enforcement.** Hooks under `.claude/hooks/`: `agent-fence.sh` (write territories and Bash allowlists), `dangerous-command-guard.sh` (destructive and secret-reading commands), `secret-guard.sh` (file-tool secret reads), `validate-agents.sh`, `scala-format.sh`, and `test-stop.sh` ([docs/agents.md](agents.md), section 6). The constitution states that the fence "is a guardrail against mistakes, not a security boundary" (same section).
- **Report contract.** Every agent report starts with the block in [docs/agents.md](agents.md), section 8.

```mermaid
flowchart TB
  HUMAN[Human: ratifies, commits, runs plan/apply/EMR submit] --> ORCH[Orchestrator: main session<br/>routes only, writes nothing]
  ORCH --> A1[factory-engineer]
  ORCH --> A2[build, domain, dataset, hadoop,<br/>entity-resolution, spark, storage,<br/>rag, service engineers]
  ORCH --> A3[test-engineer, code-reviewer]
  ORCH --> A4[infra, deploy, experiment,<br/>documentation, incident, dependency]
  A1 & A2 & A3 & A4 -->|report, section 8 block| ORCH
  HOOKS[[.claude/hooks: fence, guard, secret guard]] -.->|every tool call| A1 & A2 & A3 & A4
```
