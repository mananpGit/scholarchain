# ScholarChain release manifest

Owner: documentation-engineer. Written in Phase 17 step 3, 2026-11-30.

This manifest lists what identifies the ScholarChain submission: the source commit, images, plan checksum, dataset checksums, experiment runs, prompt and model versions, test counts, artifact checksums, and toolchain. Every value has a source path, or says "not recorded". No account IDs, bucket names, host names, account-bearing ARNs, key material, or raw data rows appear here.

Related: [README.md](../README.md), [docs/version-record.md](version-record.md), [docs/evaluation.md](evaluation.md), [docs/demo-script.md](demo-script.md), [docs/deliverables.md](deliverables.md).

## 1. Commit

| Item | Value | Source |
| --- | --- | --- |
| Source commit described by the docs | `1782097130f48f2e62c8cb276963dd446c3c1564` (`main`, "phase 16 record") | `git` HEAD at Phase 17 step 3 (orchestrator work order; matches the git status snapshot) |
| am-5 constitutional commit (repository HEAD when the final report was written) | `d68c7db` ("am-5 reports folder for documentation-engineer"). It touches only `.claude/agents/documentation-engineer.md`, `.claude/hooks/agent-policy.json`, `.claude/hooks/validate-agents.sh`, and `docs/agents.md`, and changes no code, tests, or build. The code and evidence state these docs describe is therefore unchanged from `1782097`. The `sbt check` run in section 8 was on `1782097`, not on `d68c7db`. | `git show --stat d68c7db` (run by documentation-engineer, exit 0) |
| Phase 17 docs commit | not recorded. The human commits the Phase 17 docs after this step, so its SHA is not known here. | none |
| Commit of the deployed image (Phase 14 dev release) | `77d33763eb9982d3ad972d59fb4a02738989756b` | [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md) line 10 |
| Commit under test in the 14 live and local experiment runs | `77d33763eb9982d3ad972d59fb4a02738989756b` | `git_commit_under_test` in each run's `run-meta.json` (section 5) |
| Commit of the Phase 16 offline evaluation run | `0b2ad67397ff7515e8656a7c5e8cc96ea8663541` (`git_head`) | [experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/index.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/index.json) |

## 2. Image digests

**Status: the stack is torn down.** "The cloud stack was torn down after the Saturday window (S7, clean drift check)" ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) line 11). The digests below record what was deployed in Phase 14. Nothing is running now.

### 2.1 Services image, Phase 14 dev release

Source for every row: [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md).

| Item | Value | Label in the source |
| --- | --- | --- |
| Version | 0.1.0 (image label `org.opencontainers.image.version`) | line 9 |
| Image | `scholarchain/dev/services:77d33763eb9982d3ad972d59fb4a02738989756b` | line 14 |
| Image tag digest | `sha256:509fbf5cbbe51921ea4629e2c542944424109b52a31587427732e37ce641e97d` | VERIFIED: running = ECR (line 15) |
| arm64 manifest digest | `sha256:6ec105c1e145fcb00d2e9293916eea3fcab274cd784fc0e90712625104d28fe4` | from evidence, unverified by agent (line 16). The Phase 14 human gate quotes the same value ([docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 12). |
| Image scan | CRITICAL 0, HIGH 14, MEDIUM 18, LOW 10, UNDEFINED 1 | COMPLETE, MANUAL scan-by-digest, HUMAN-RUN (line 17) |
| Task-definition revision | `scholarchain-dev-services:3` | VERIFIED by agent (line 13) |
| Environment and region | dev, us-east-2 | line 11 |

### 2.2 Pinned build and test images

`checkImagePins` (a step of `sbt check`, [build.sbt](../build.sbt) line 542) checks these pins. Source: [project/Versions.scala](../project/Versions.scala) lines 19-24.

| Ledger key | Image and digest |
| --- | --- |
| `javaRuntimeImage` | `eclipse-temurin:17.0.20.1_1-jre-noble@sha256:4cce82053312c6ae24fd3068fbebf78c8c8ef898a8d64bc9c11fc4456a1b8e82` |
| `dynamodbLocalImage` | `amazon/dynamodb-local:3.3.2@sha256:6ada631ec7aa5fc83446855eb17233e3dad184fec47477e8140c6c569cfe0c86` |
| `ryukImage` | `testcontainers/ryuk:0.14.0@sha256:7c1a8a9a47c780ed0f983770a662f80deb115d95cce3e2daa3d12115b8cd28f0` |

## 3. Terraform plan checksum

| Item | Value | Source |
| --- | --- | --- |
| Applied plan, Phase 14 dev runtime stack | sha256 `314cb8f8937ff256bca542a3d023a7245f7f2ff2ff9735ba3b1b7f89a6b063ef` (`runtime-dev-stage4.tfplan`, replace=1: 1 to add, 0 to change, 1 to destroy, the task definition only) | [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md) line 12; [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) line 16 (deploy-engineer recomputed it and it matched the human's value); [docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 23 |
| Any later plan (Phase 15 windows, teardown) | not recorded | No plan checksum appears in `records/`, [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md), or [docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md) (searched for `tfplan`, `plan sha256`, `plan checksum`). |

Plans are not byte-reproducible: two plans on commit `dfd229f` with identical resource contents had different sha256 values ([docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 18). The checksum identifies a plan file, not its content.

## 4. Dataset snapshots

Source for every row: [datasets/dataset-manifest.yaml](../datasets/dataset-manifest.yaml).

- `manifest_version`: `"2026-11-06.2"` (line 50), `schema_version: 2` (line 49).
- Committed sample checksum list: `datasets/samples/SHA256SUMS` (`samples_checksum_file`, line 106).
- Every run in section 5 records `dataset_manifest_version` `2026-11-06.2` in its `run-meta.json`. The Phase 16 manifest records the same value ([experiments/manifests/p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json), `dataset_manifest_version`).

Only checksum values are listed below. "sha256" is the sha256 of one file. "inventory" is `inventory_sha256`, the sha256 of the sorted per-file listing of a raw directory (manifest lines 15-16). Raw files are not all committed. The manifest says which are.

| Dataset (snapshot id) | Path | Kind | Value |
| --- | --- | --- | --- |
| dblp (`dblp-2026-10-03`) | `datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.bytes-0-33554431` | sha256 | `sha256:7aa37c1d2c0c3c677cedd57a50df60eae6dfe10eecf71cd35200bfb643b97966` |
| dblp | `datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz.md5` | sha256 | `sha256:734efca78cc97b974c8414ce7a0f4d93209d16c20e006504b053c8b413334254` |
| dblp | `datasets/raw/dblp/dblp-2026-10-03/dblp-2026-10-03.xml.gz` | sha256 | `sha256:20e45961bec5610dc07b8e932ccd27a2387534cfa12c92a24289fe873aebe969` |
| dblp | `datasets/raw/dblp/dtd/dblp-2023-06-28.dtd` | sha256 | `sha256:03ec35cb34a4227572a0e89da407b06b6e44a6cc23e19cabc3b49b702a5f897d` |
| dblp | `datasets/samples/dblp/dblp-sample.xml` | sha256 | `sha256:0e8e3a1301c34282df0299b862ea6ca8853d991e784f7c6b63032eab71f5f31b` |
| dblp | `datasets/samples/dblp/dblp-2026-10-03-spread-441.xml` | sha256 | `sha256:1b469517548a58be55f7459e3af8a3107bc67ff6a74da6d7027f22b15a5a1f33` |
| dblp | `datasets/samples/synthetic/dblp-edge-cases.xml` | sha256 | `sha256:164a552f1f78439cbe0059a5ae7ad2bf7a249b9cab26efa9bbb44f951f0cfc0d` |
| openalex (`openalex-api-2026-10-27`) | `datasets/raw/openalex/api-2026-10-27/works-doi-29ab6711059b.json` | sha256 | `sha256:192ae4adf9a02318a4db8f60409d22d909e71d4b7c4e2f662704d6fdc54c3a9d` |
| openalex | `datasets/raw/openalex/snapshot-2026-10-14/manifests/` | inventory | `sha256:4758c9fe519fabad39906d464343adc0218a114f9d50436f9ba86cfb185feaa7` |
| openalex | `datasets/raw/openalex/api-2026-11-05/` | inventory | `sha256:6c441368814739374411e43d628ef46f899e84d8bcd60667f631c6239093faad` |
| openalex | `datasets/raw/openalex/api-2026-11-05b/` | inventory | `sha256:6e45455c618462c0b95eb7ea9b9c2d6ff9153ed7985141cd2b38eb8e3d718b36` |
| openalex | `datasets/samples/openalex/openalex-works-sample.jsonl` | sha256 | `sha256:315d7886025cf107386ef4dbcf2c1d9804b53058b123ea5800c62d85598baeef` |
| openalex | `datasets/samples/openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl` | sha256 | `sha256:5dec5a30cfd881f0a8b50c8d7253611f01f7b36c19bd9a5257de145695bf8c32` |
| openalex | `datasets/samples/synthetic/openalex-edge-cases.jsonl` | sha256 | `sha256:2ca09a1c133497ad815e042c76272ad79165f4a16b809908d29bd37c20d9b080` |
| crossref (`crossref-api-2026-10-27`) | `datasets/raw/crossref/api-2026-10-27/works/` | inventory | `sha256:a5c839b4b9ef64c91d21b1673047b96c491f1d6a48da890351d8726f6174b998` |
| crossref | `datasets/raw/crossref/api-2026-11-05/works/` | inventory | `sha256:ccb9917b10f018d812512d9faf66aa229f1ca7479918930ca482997aac22b377` |
| crossref | `datasets/raw/crossref/api-2026-11-05b/works/` | inventory | `sha256:dc116e0555588da0dfe57a65a19775094965d6705340c330f0f2c6cddf5cb070` |
| crossref | `datasets/samples/crossref/crossref-works-sample.jsonl` | sha256 | `sha256:089909954d1073bc43367def90cf0e8d6a3b44a5d333697d95a2bae6624362d9` |
| opencitations (`opencitations-api-2026-10-28`) | `datasets/raw/opencitations/api-2026-10-28/references/` | inventory | `sha256:b43fd26a9bd012767b7d6e68ffff47257de1023e4eb626d420a69d8bf6424857` |
| opencitations | `datasets/samples/opencitations/opencitations-references-sample.jsonl` | sha256 | `sha256:b612abbf20343c1fbe17d1def69332d14a56f4bd4af645514766b1ff842ec1c4` |
| ror (`ror-api-2026-10-27`) | `datasets/raw/ror/api-2026-10-27/` | inventory | `sha256:de219d39ef311e40137a6200d7b9a6e64c6279064ab53223f79631ce0615c17b` |
| ror | `datasets/samples/ror/ror-organizations-sample.jsonl` | sha256 | `sha256:a423c9769ea32cafbdd3c868090fc9bad467d9ae101a017b7bc93703e28fd2af` |

Upstream checksums published by the sources (for example dblp's MD5 and the ROR bulk-release MD5) are in each dataset's `checksums.upstream` block and are not repeated here.

## 5. Experiment runs

Fifteen run directories exist under [experiments/results/raw/](../experiments/results/raw/), each with a derived twin under [experiments/results/derived/](../experiments/results/derived/). The run ID is the directory name. "Manifest sha256 as recorded" is the value the run wrote at run time (`manifest_sha256` in `run-meta.json`, or in `index.json` for p16). It is not a recomputation of today's file, except where section 9.1 gives one.

| # | Experiment | Run ID | Manifest | Manifest sha256 as recorded |
| --- | --- | --- | --- | --- |
| 1 | A, Spark on EMR at minimum capacity | `20261125T133705Z-9a3987` | [a-emr-spark-min-capacity-dev.json](../experiments/manifests/a-emr-spark-min-capacity-dev.json) | `76334d79b2cda62c202022c805e500b1aa5d397c4ee009e2399639edd42d4e44` |
| 2 | A | `20261125T154432Z-5ba77d` | same | `76334d79b2cda62c202022c805e500b1aa5d397c4ee009e2399639edd42d4e44` |
| 3 | A | `20261125T225339Z-d2d87a-rr1` | same | `c691415be4fe3c612f1c4f620bb9edb0dd74cc0cbbb06dbfa88bc80feb54b5bc` |
| 4 | B, EMR scale-out (version 1) | `20261125T221413Z-8fc3d7` | [b-emr-spark-scaleout-dev.json](../experiments/manifests/b-emr-spark-scaleout-dev.json) | `9b83711c31529ef0983085b1cc0a4e478c95d35f1effc070221613289e06d3d0` |
| 5 | D1, query load, one task | `20261126T135950Z-749c1c` | [d1-query-load-1task-dev.json](../experiments/manifests/d1-query-load-1task-dev.json) | `e901bebedaa4140daa757bfef8680d8e0e16ea3691bf2b0438042247aba219f4` |
| 6 | D1 | `20261126T141634Z-da4249` | same | `e901bebedaa4140daa757bfef8680d8e0e16ea3691bf2b0438042247aba219f4` |
| 7 | D2, scaling observation | `20261126T152945Z-43d081` | [d2-scaling-observation-dev.json](../experiments/manifests/d2-scaling-observation-dev.json) | `44d3cc16a8d7a655986d43978e04d13085d22f0f23f219c29228d6168b3e2d7e` |
| 8 | D2 | `20261126T164855Z-0c9747` | same | `44d3cc16a8d7a655986d43978e04d13085d22f0f23f219c29228d6168b3e2d7e` |
| 9 | E, retrieval modes (mode `probe_only`) | `20261128T210849Z-cbd74e` | [e-retrieval-modes-dev.json](../experiments/manifests/e-retrieval-modes-dev.json) | `b4cd2b6f25380e1f8f50823e335fee9d82f872ff295b9179f5475e67140b08ea` |
| 10 | E (mode `full`) | `20261128T211227Z-abd8b1` | same | `b4cd2b6f25380e1f8f50823e335fee9d82f872ff295b9179f5475e67140b08ea` |
| 11 | E (mode `full`) | `20261128T212103Z-0f868b` | same | `b4cd2b6f25380e1f8f50823e335fee9d82f872ff295b9179f5475e67140b08ea` |
| 12 | F, task stop and recovery | `20261126T143417Z-5e4f7b` | [f-task-recovery-dev.json](../experiments/manifests/f-task-recovery-dev.json) | `73f91b343f9e04c0c74ca4455e1c5f810ec569774a3f45be94702af4ce668e8b` |
| 13 | F | `20261126T150123Z-04700a` | same | `73f91b343f9e04c0c74ca4455e1c5f810ec569774a3f45be94702af4ce668e8b` |
| 14 | H, Hadoop local export | `20261125T140351Z-e8e736` | [h-hadoop-local-export.json](../experiments/manifests/h-hadoop-local-export.json) | `d279fd707eafceffddb5a361e82230d95520759e4492c9d9708e8443c58e065f` |
| 15 | P16, offline evaluation | `20261130T015925Z-cee40b` | [p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json) | `1e3ac35048a91912b447f54fe74415e441ed3d48bed0dba9ff9baf9aa10a3059` (from `index.json`; p16's `run-meta.json` has no manifest field) |

Notes:

- Run 3 recorded a different manifest sha256 from runs 1 and 2, so the A manifest changed between those runs. Which file content each run used is identified only by these recorded values.
- For E and p16, the recorded value equals the orchestrator's 2026-11-30 checksum of today's file (section 9.1).
- B version 2 (two runs) is not in this list. Its raw output "is preserved unmodified in the runner data root with SHA256SUMS and its originals; it is not published" ([docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) line 23). Its run IDs and checksums: not recorded in the repository.
- Experiment C was replaced by Phase 8 batch-ingestion evidence (Phase 15 gate, line 11). It has no run directory.

## 6. Prompt versions

| Item | Value | Source |
| --- | --- | --- |
| Planner prompt | `collab-planner.v1` | `WorkflowVersions.PlannerPrompt`, [modules/rag/src/main/scala/scholarchain/rag/workflow/Versions.scala](../modules/rag/src/main/scala/scholarchain/rag/workflow/Versions.scala) line 18; template text in `modules/rag/src/main/resources/prompts/collab-planner.v1.txt` |
| Synthesis prompt | `collab-synthesis.v5` | same file, line 37; `collab-synthesis.v1` to `v4` stay in `modules/rag/src/main/resources/prompts/` as history |
| Claim templates | `collab-claim-templates.v2` | `ClaimTemplates.Version`, [modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala](../modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala) line 285 |
| Evidence rendering | `collab-evidence-render.v3` | Versions.scala line 65 |
| Verifier rules | `collab-verifier.v9` | `WorkflowVersions.VerifierRules` in Versions.scala |
| Query-plan, answer-draft, evidence-bundle, audit, response schemas | `collab-query-plan.v1`, `collab-answer-draft.v3`, `collab-evidence-bundle.v3`, `collab-audit.v3`, `collab-workflow-response.v2` | Versions.scala |
| Semantic document rendering (embedding input, not a prompt) | `rag-render.v2` | [modules/rag/src/main/scala/scholarchain/rag/ingest/SemanticRender.scala](../modules/rag/src/main/scala/scholarchain/rag/ingest/SemanticRender.scala) line 26 |
| Prompt versions seen at run time, Phase 15 D1 | `plannerPrompt` `collab-planner.v1`, `synthesisPrompt` `collab-synthesis.v5`, `claimTemplates` `collab-claim-templates.v2`, `evidenceRendering` `collab-evidence-render.v3`, `verifierRules` `collab-verifier.v9`. They match the code values above. | version fields of the service responses in both D1 raw `results.jsonl` files (runs 5 and 6). Only the field values were extracted. |
| Phase 16 offline evaluation | not recorded. The run made no model queries (`paid_model_queries: 0`). | [experiments/manifests/p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json) line 116 |
| Phase 14 paid smoke | not recorded in the release or deployment record | [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) |

## 7. Model versions

| Item | Value | Source |
| --- | --- | --- |
| Generation model, configured default | none. `rag.generation-model-id = "CHANGE_ME"` (placeholder) | [modules/core/src/main/resources/reference.conf](../modules/core/src/main/resources/reference.conf) line 133. The deployed value is the Terraform variable `generation_model_id` ([infra/terraform/runtime/variables.tf](../infra/terraform/runtime/variables.tf) line 342), set in the git-ignored tfvars, which no agent reads. |
| Generation model, Phase 14 paid smoke | `claude-sonnet-5-5` | [docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 13: "(4744 input and 1256 output tokens, claude-sonnet-5-5)" |
| Generation model, Phase 15 D1 runs | `claude-sonnet-5-5` | the `modelId` field in both D1 raw `results.jsonl` files (runs 5 and 6). Only the field value was extracted. |
| Generation model, other Phase 15 runs (E and the live demo) | not recorded. The Phase 15 gate names no model ID. | [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) |
| Generation model, Phase 16 | none used (offline, `paid_model_queries: 0`) | [experiments/manifests/p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json) line 116 |
| Embedding model, configured | provider `voyage`, model `voyage-4-lite`, dimension 1024 | [modules/core/src/main/resources/reference.conf](../modules/core/src/main/resources/reference.conf) lines 136-139 |
| Embedding model, Phase 15 D1 runs | `voyage:voyage-4-lite:1024` (`embeddingModelVersion`) | both D1 raw `results.jsonl` files (field value only) |
| Embedding model, Phase 15 E benchmark | `voyage-4-lite` query embedding | [experiments/retrieval-modes/benchmark-v1.json](../experiments/retrieval-modes/benchmark-v1.json) line 55 |
| Entity-resolution adjudicator | `fake-deterministic-llm-v1` (no real LLM; real LLM adjudication was not run, Phase 15 gate open item 5) | [modules/entity-resolution/src/main/scala/scholarchain/er/llm/LlmClient.scala](../modules/entity-resolution/src/main/scala/scholarchain/er/llm/LlmClient.scala) line 90; [docs/agent-runs/phase-15/human-gate.md](agent-runs/phase-15/human-gate.md) line 51 |
| Agent models | see [docs/version-record.md](version-record.md), "Claude Code and models" | |

**Reconciliation across the Phase 17 docs.** [docs/architecture.md](architecture.md) line 212, [README.md](../README.md), and [docs/version-record.md](version-record.md) all give the generation model as `claude-sonnet-5-5`. architecture.md and version-record.md cite two sources: the Phase 14 paid smoke ([docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 13) and the `modelId` field in the Phase 15 D1 raw results. README cites the Phase 14 gate line only. architecture.md and this manifest say the value is not recorded for the other Phase 15 runs (E and the live demo). [docs/service-limits.md](service-limits.md) names only the embedding model and makes no statement about the generation model. architecture.md line 212 was corrected in the Phase 17 step 3 follow-up. Before that, it said the value "is not recorded in the sources used here".

## 8. Test counts

Phase 17 final run, by test-engineer, 2026-11-30.

- **Command.** `sbt -Dsbt.color=false -Dsbt.supershell=false check`, from the repository root. Exit 0.
- **Tree.** HEAD `1782097` plus untracked Markdown docs only.
- **Steps.** `checkModuleBoundaries`, `checkVersionLedgerSelfTest`, `checkVersionLedger`, `checkItGateSelfTest`, `checkImagePins`, `checkDockerPlanSelfTest`, `checkRuntimeIsolationSelfTest`, `checkRuntimeIsolation`, `checkServicesRuntimeClasspath`, `scalafmtSbtCheck`, `scalafmtCheckAll`, `It/scalafmtCheck`, `storage/DockerTest/scalafmtCheck`, `Test/compile`, `It/compile`, `storage/DockerTest/compile`, `markTestRun` ([build.sbt](../build.sbt) lines 537-561). Every step printed `[success]`.
- **Time.** The final step printed `Total time: 741 s (0:12:21.0), completed Nov 30, 2026, 7:53:33 AM`. The whole run took about 12.5 minutes.
- **Per-project summary lines,** verbatim and in printed order. sbt does not label which project each belongs to, so they are not attributed:
  1. `Passed: Total 428, Failed 0, Errors 0, Passed 428`
  2. `Passed: Total 153, Failed 0, Errors 0, Passed 153`
  3. `Passed: Total 361, Failed 0, Errors 0, Passed 361`
  4. `Passed: Total 640, Failed 0, Errors 0, Passed 640`
  5. `Passed: Total 465, Failed 0, Errors 0, Passed 465`
  6. `Passed: Total 239, Failed 0, Errors 0, Passed 239`
  7. `Passed: Total 137, Failed 0, Errors 0, Passed 137`
  8. `Passed: Total 71, Failed 0, Errors 0, Passed 71`
- **Total.** 2494, computed by the orchestrator as the sum of the eight lines. sbt printed no grand total.
- **Suites.** 158 munit suite lines, all `0 failed, 0 ignored`. test-engineer's grep tally by package (a grep count, not an sbt number): core 22, er 11, hadoop 11, rag 31, services 15, spark 12, storage 39, tests 17.
- **Not run, by design.** `storage/It/test` (`SCHOLARCHAIN_STORAGE_IT=1`), `tests/It/test` (`SCHOLARCHAIN_TESTS_AWS_IT=1`), `storage/DockerTest/test` (Docker). They are compiled and format-checked only.
- **Evidence.** The sbt log is session scratch for that run and is not archived in the repository. The documentation-engineer confirmed the summary lines above against it.
- **Open item.** Phase 16 gate open item 5, "Hadoop per-module summary 361/0 versus sbt totals 360 passed, 1 skipped" ([docs/agent-runs/phase-16/human-gate.md](agent-runs/phase-16/human-gate.md) line 37), stands as stated. The unlabelled lines above cannot settle it. Observed facts: in Phase 16 one sbt totals line read passed 360, skipped 1, total 361 (`sbt_totals_lines` in [g7-reproducibility.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json)). In Phase 17 no printed summary line shows a skip, and the third line reads `Passed 361`. The cause of the difference is not determined.
- **History.** Phase 16 ran `sbt check` on a clean checkout of `0b2ad67`: exit 0, 2494 tests, 0 failed ([experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json), `clean_checkout_build`).

## 9. Artifact checksums

The orchestrator computed every value in this section read-only on 2026-11-30, from the repository root. The documentation-engineer did not recompute them. The one exception is the `reports/final-report.md` row in 9.1, which the human computed with shasum -a 256 after the final report was complete.

### 9.1 Files

Command: `shasum -a 256 <file>`.

| File | sha256 |
| --- | --- |
| [experiments/manifests/p16-offline-eval.json](../experiments/manifests/p16-offline-eval.json) | `1e3ac35048a91912b447f54fe74415e441ed3d48bed0dba9ff9baf9aa10a3059` |
| [experiments/manifests/e-retrieval-modes-dev.json](../experiments/manifests/e-retrieval-modes-dev.json) | `b4cd2b6f25380e1f8f50823e335fee9d82f872ff295b9179f5475e67140b08ea` |
| [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md) | `700b9a53bfbd163e9aa859680afe273e7ef1dfa859014a885d75a5287c87c694` |
| [records/deployments/phase14-dev-77d3376.md](../records/deployments/phase14-dev-77d3376.md) | `0f00167c371de650b47c6bae456103e286699ccb7dc6e10128d4a48a50c43e78` |
| [records/dependency-updates/2026-10-26-ledger-bootstrap.md](../records/dependency-updates/2026-10-26-ledger-bootstrap.md) | `a536fd04709427e6d643698adc99b2ff6d3c5e8e7cefac62f492051c567577be` |
| [records/dependency-updates/2026-11-17-phase07-storage-libs.md](../records/dependency-updates/2026-11-17-phase07-storage-libs.md) | `f34563638784e0c68ed9e76d775025abb3361615ba577d0276354e539c75d3e6` |
| [reports/final-report.md](../reports/final-report.md) | `e03a186706a91bacd8d6313b344695a7395ccf9dc97605f8696bcca5cf31128a` |

The other five experiment manifests: not recorded (today's checksum was not computed; the run-time values are in section 5).

### 9.2 Run directories

Command (zsh, from the repository root): `shasum -a 256 <run-dir>/**/* 2>/dev/null | shasum -a 256`.

The value is the sha256 of the per-file `shasum -a 256` listing in glob order, with repository-relative paths. The orchestrator ran it in zsh with default options. Without `GLOB_DOTS`, the glob skips dotfiles; `find experiments/results/raw experiments/results/derived -mindepth 2 -name '.*'` (documentation-engineer, exit 0, no output) shows that no run directory contains one. Every path is ASCII (the same `find` piped to `LC_ALL=C grep -c '[^ -~]'` counted 0). The shell locale, which sets the glob sort order, was **not recorded**. A re-run under a different locale may sort the listing differently and give a different aggregate value. `2>/dev/null` drops shasum's "Is a directory" messages for subdirectories. The 30 run directories hold 526 files in total; the orchestrator checked that the glob count equals the `find` count. The only other files under `experiments/results/` and `records/` are the 4 records in 9.1 and 3 empty `.gitkeep` files. A per-file listing was not written, because the orchestrator has no write territory. To check a value, re-run the command on the same directory.

All paths are under `experiments/results/raw/` or `experiments/results/derived/`.

| Experiment / run ID | raw | derived |
| --- | --- | --- |
| `a-emr-spark-min-capacity-dev/20261125T133705Z-9a3987` | `9eaed7d0a52834a310057a0fc4c67938c451e8dfb57337be3223dc1404b0aec2` | `d1d5c9ca635e4c83ffa80e84a99fc1980b8f13b9ef2d357f94341ae250c58644` |
| `a-emr-spark-min-capacity-dev/20261125T154432Z-5ba77d` | `e268dbd3edaf5da598c4969be6c47a0275a4ece563300519a06af083360244bc` | `892e14990697357c8be713143dab66dd042a4636623299b0c4a0a45a62dade9e` |
| `a-emr-spark-min-capacity-dev/20261125T225339Z-d2d87a-rr1` | `235562b8aea9bc40ceb08adc143e31f4afdc255c3e558ac7bcefbdf59f102c9c` | `0a346f5bd7788c0ff0ae6ce151fa4ef7975405923079809ee30af7e42dd273c3` |
| `b-emr-spark-scaleout-dev/20261125T221413Z-8fc3d7` | `8d90aa8eefcfcb04992559965217d89479a77589452a969237b45827012c1e60` | `b1f97e49836d52f9fbf159d1b587cd4f2eda694421aece9754d51ce85bb42ee6` |
| `d1-query-load-1task-dev/20261126T135950Z-749c1c` | `3f1bdf8efb18e613b79d09c07d6865c69fd58e212fc2978d68ad688dae4037ed` | `d356edc12dbea544716063742afe5ba15343b382513ace7a9dbbaa4cbebeffc4` |
| `d1-query-load-1task-dev/20261126T141634Z-da4249` | `f8ab1e516bbd3b5eafc57bbc91f02d67053c7d7df481868fc220e0a35f2db51b` | `07beb12c2c078c139e1b1ab5157ef8e651ba12a299803fb40574bedcbb7c9f5d` |
| `d2-scaling-observation-dev/20261126T152945Z-43d081` | `4fae1e6308b7b22f4e4c590b281688fb8d4c416b8723b7e59efa8b48550b91e4` | `90383b4449f5230200aa00c1b2b591c2ae4c2dcbc3fb9aa744f43a40f356a730` |
| `d2-scaling-observation-dev/20261126T164855Z-0c9747` | `cc4d9ad7c94550732a25f37269c57cc90895b00ff0354616a5aa3b308133214a` | `4c470b691a100c000ed435b25257e9e36e41d68dadd52809be1d06c480424a13` |
| `e-retrieval-modes-dev/20261128T210849Z-cbd74e` | `a2c18429e199c833b00e3a408e66f3bb04f5c963df57b8865e6e5bd0fedbff61` | `6a817c4e1dcd984072409e9a1b5dccf2450a42b54b4b34ccb45212ede8b2dce8` |
| `e-retrieval-modes-dev/20261128T211227Z-abd8b1` | `b776208deb3b8b921cfc8f773f2cf2325c9a988f606f087ba8f0203f3770dc3d` | `a10455091c60c52ffc6bec32021a89171a6ef7db8381d0471a9082b16e293340` |
| `e-retrieval-modes-dev/20261128T212103Z-0f868b` | `19ab300be733b1e5fb963e5bcc7c5f6b136f2dd5da3d0f18ec400b470a3fb315` | `81f633af791dbecf34cd126abe094a1f7bb5998a8ef9bd329d0d59164b79d007` |
| `f-task-recovery-dev/20261126T143417Z-5e4f7b` | `764ec4861d1a45374bba33ffffcf2a5e607f78da156a42f20e8faca110846f5a` | `6d6f17b87bbe9df7c1bd289cafbbe5cf8bb72971e213e02e8269812439df1af5` |
| `f-task-recovery-dev/20261126T150123Z-04700a` | `47bf0a242f5011ae11b62b96ceb5d6056a1a062c876fa577e7b5f1d66efc8360` | `0920a13e63bb487fbe17490aafa6429f0b65a7745c83f798bfd64e430e6cfe35` |
| `h-hadoop-local-export/20261125T140351Z-e8e736` | `5afd18da9ca07a9a19ce916cf8b1b4666515a192edfb695bdd462bdc9e7a7b47` | `c9f811159a19d2ac8e98738929ed6b35030b78059dcf0b2cbcadc699bc5c1214` |
| `p16-offline-eval/20261130T015925Z-cee40b` | `187d42b5d4ec3f1d74722ba96ab14cf95a5eca3163eb5d3755b7dd793b9d971f` | `dc8a846d67087500ad95cb1c5bca4202c6bc4640bd9ea54c1af4be4c64e963ef` |

The p16 raw run also carries its own per-file `SHA256SUMS` ([experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/SHA256SUMS](../experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/SHA256SUMS)).

## 10. Toolchain

| Tool | Version | Source |
| --- | --- | --- |
| Claude Code client | 2.1.332 (Claude Code) | human-run, 2026-11-30 (`claude --version`) |
| Java | `openjdk version "17.0.20" 2026-07-21`; `OpenJDK Runtime Environment Temurin-17.0.20+8 (build 17.0.20+8)` | human-run, 2026-11-30 (`java -version`) |
| Terraform | v1.16.6 on darwin_arm64; satisfies `required_version >= 1.9.0` in the three stacks' `versions.tf` | human-run, 2026-11-30 (`terraform version`) |
| AWS CLI | aws-cli/2.38.3 Python/3.14.6 Darwin/27.2.0 script-exe/arm64 | human-run, 2026-11-30 (`aws --version`) |
| sbt | 1.12.15 | [project/build.properties](../project/build.properties); also observed with `sbt --version` ([docs/version-record.md](version-record.md)) |
| Scala | 3.3.9 | `Versions.scala3`, [project/Versions.scala](../project/Versions.scala) line 7 |
| Java release target | 17 | `Versions.javaRelease`, [project/Versions.scala](../project/Versions.scala) line 8 |

Other tool versions (Docker, uv, jq, python3, shellcheck): not recorded; see [docs/version-record.md](version-record.md), "Commands for the human".

## Link check

Manual link check, no tool. Neither lychee nor markdown-link-check is installed. Every relative link in this file was checked by hand against the working tree on 2026-11-30.
