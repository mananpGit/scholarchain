# ScholarChain deliverable index

This index lists every ScholarChain deliverable and where it is in the repository. Owner: documentation-engineer.

- **Commit described.** `1782097130f48f2e62c8cb276963dd446c3c1564` (`main`).
- **Status values.**
  - **present**: the file exists at the commit described.
  - **Phase 17 (parallel)**: written in Phase 17 by another documentation-engineer run.
  - **pending**: written later in Phase 17.
  - **partial**: present, with the gap stated.
  - **absent**: no such path, with the equivalent named where one exists.
  - **not recorded**: the repository holds no evidence.
- **Read-only inputs.** `docs/agent-runs/**` was read only, never written. `docs/agent-runs/phase-17/` is the human's record, and agents do not write it.
- **Link check.** Manual, no tool: neither lychee nor markdown-link-check is installed. Every relative link below was checked by hand. Phase 17 targets that did not exist when the check ran are marked as such in the status column.

## 1. Phase 17 required documents

Source: the Phase 17 work order, [docs/course/course-spec.md](course/course-spec.md) lines 2153-2179.

| Required document | Path | Status |
| --- | --- | --- |
| README with student name, university email, summary, architecture, prerequisites, build, test, Terraform plan commands, deployment path, bounded data run, query examples, cleanup, known limitations | [README.md](../README.md) | Phase 17 (this batch). The university email is filled in. Test counts: Phase 17 `sbt check` on `1782097`, exit 0, 8 summary lines with 0 failed, 2494 as summed by the orchestrator ([docs/release-manifest.md](release-manifest.md) section 8; [README.md, "Build commands"](../README.md#build-commands)). |
| Architecture, with build-time and runtime diagrams | [docs/architecture.md](architecture.md) | Phase 17 (parallel); present when checked |
| Agent constitution (referenced, not rewritten) | [docs/agents.md](agents.md) | present (owner factory-engineer) |
| Data lineage (source dataset to Hadoop, Spark, stores, evidence, answer) | [docs/data-lineage.md](data-lineage.md) | Phase 17 (parallel); present when checked |
| Threat model | [docs/threat-model.md](threat-model.md) | Phase 17 (parallel); present when checked |
| Service limits and Region availability | [docs/service-limits.md](service-limits.md) | Phase 17 (parallel); present when checked |
| Runbook (deployment, smoke tests, common failures, rollback, incident escalation, cleanup) | [docs/runbook.md](runbook.md) | Phase 17 (parallel); present when checked |
| Evaluation (methods, raw-result pointers, tables, plots, uncertainty, threats to validity) | [docs/evaluation.md](evaluation.md); underlying report [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md) | Phase 17 (parallel), present when checked. The Phase 16 report is present. Its plots are `.png.skipped` placeholders (report line 140). |
| Final report | [reports/final-report.md](../reports/final-report.md) | present. `reports/**` was given to documentation-engineer by amendment am-5 ([docs/agents.md](agents.md) section 2.1, commit `d68c7db`). |
| Demo script | [docs/demo-script.md](demo-script.md) | Phase 17 (parallel); present when checked |
| API specification or route reference | [docs/api.md](api.md); examples in [modules/services/src/test/resources/examples/](../modules/services/src/test/resources/examples/) | Phase 17 (parallel), present when checked. The examples are present. |
| Complete deliverable index | this file | Phase 17 (this batch) |
| Version record (course-spec.md:816) | [docs/version-record.md](version-record.md) | Phase 17 (this batch) |
| Release manifest (commit SHA, image digests, plan checksum, dataset snapshots, run IDs, prompt and model versions, test counts, artifact checksums) | [docs/release-manifest.md](release-manifest.md) | present |

## 2. Submission checklist

This checklist covers [docs/course/course-spec.md](course/course-spec.md) lines 800-816, with the related README and catalog requirements at lines 818-840.

| Checklist item | Where | Status |
| --- | --- | --- |
| Every file under `.claude/agents/` used during the project | [.claude/agents/](../.claude/agents/), listed in section 3 | present, 18 files |
| `CLAUDE.md` and `docs/agents.md` | [CLAUDE.md](../CLAUDE.md), [docs/agents.md](agents.md) | present |
| `.claude/settings.json` and every hook | [.claude/settings.json](../.claude/settings.json), [.claude/hooks/](../.claude/hooks/), listed in section 3 | present |
| Every project command under `.claude/commands/` | [.claude/commands/](../.claude/commands/), listed in section 3 | present, 5 files |
| `.mcp.json`, with no secret values and the environment-variable names kept | [.mcp.json](../.mcp.json) | present. Values come from `${SCHOLARCHAIN_GITHUB_READONLY_PAT}`, `${SCHOLARCHAIN_AWS_READONLY_PROFILE:-scholarchain-readonly}`, and `${AWS_REGION:-us-east-1}`. |
| The exact work order for every phase in `docs/agent-runs/phase-NN/prompt.md` | section 4 | present for phases 00-16 (including 04b and 04c). Phase 17 belongs to the human. |
| The final agent report for every phase | section 4 | partial. Phase 00 and phase 04c have no `agent-report.md` (see section 4), and phase 06 keeps its reports in round folders. The Phase 15 gate records unrecovered subagent reports ([phase-15 human-gate.md](agent-runs/phase-15/human-gate.md) open item 3). |
| Reviewer and test-agent reports when required | section 4 | present where listed in section 4 |
| Human ratification records and repair records | `human-gate.md` per phase; repairs in section 4 | present for phases 00-16 |
| Commit hash accepted at each phase | `commit.txt` per phase (section 4) | present for every phase except 04b and 04c, whose commits are written in `human-gate.md` |
| Version record (Claude Code client, model configuration, JVM, sbt, Scala, Terraform, AWS CLI, other tools) | [docs/version-record.md](version-record.md) | partial. The Claude Code client (2.1.332), `java -version` (17.0.20, Temurin), Terraform binary (v1.16.6), and AWS CLI (2.38.3) versions are recorded, human-run on 2026-11-30. Docker, uv/uvx, jq, python3, and shellcheck are still "not recorded: pending human-run command". The model is not recorded for phases 00-16. |
| README agent catalog, one row per subagent | [README.md, "Agent catalog"](../README.md#agent-catalog) | Phase 17 (this batch), 18 rows |
| README subsection `Reproducing the agentic workflow`, 11 steps, plus a bounded reproduction exercise | [README.md](../README.md#reproducing-the-agentic-workflow) | Phase 17 (this batch). Not replayed. |
| Link to the demonstration video | none | https://youtu.be/QeE0qAaYfmY |
| Link to the deployed application when still available | none | The stack was torn down after Phase 15 ([phase-15 human-gate.md](agent-runs/phase-15/human-gate.md) line 11). |
| Link to the final report | [reports/final-report.md](../reports/final-report.md) | present |
| Link to archived experiment results | [experiments/results/raw/](../experiments/results/raw/), [experiments/results/derived/](../experiments/results/derived/) | present, 14 published runs plus the p16 offline evaluation. B version 2 raw is not published (Phase 15 gate open item 1). |
| Resource inventory and planned cleanup date | not in the repository | not recorded. Teardown after Phase 15 is stated in the Phase 15 gate, line 11. |
| Instructor-approved deviations | Phase 15 gate lines 29 and 35-36 (Experiment C replaced by the Phase 8 evidence); [phase-08 human-gate.md](agent-runs/phase-08/human-gate.md) line 24 (Anthropic API and Voyage approved in place of Bedrock) | present, as recorded by the human |
| Final tag and commit SHA before the deadline | none | not recorded. No tag is named in the repository. |
| Student identity (name, university email) | [README.md](../README.md#student) | complete. Name and university email are in the README. |

## 3. Agentic constitution files (D02)

| Path | Status |
| --- | --- |
| [CLAUDE.md](../CLAUDE.md) | present |
| [docs/agents.md](agents.md) | present |
| [.claude/settings.json](../.claude/settings.json) | present. It registers the hooks: PreToolUse guard, fence, and secret guard; PostToolUse formatter and validator; Stop test hook. |
| [.mcp.json](../.mcp.json) | present (github, aws-api, aws-docs, terraform) |
| [.claude/hooks/agent-fence.sh](../.claude/hooks/agent-fence.sh) | present |
| [.claude/hooks/agent-policy.json](../.claude/hooks/agent-policy.json) | present (policy data, not a hook) |
| [.claude/hooks/dangerous-command-guard.sh](../.claude/hooks/dangerous-command-guard.sh) | present |
| [.claude/hooks/secret-guard.sh](../.claude/hooks/secret-guard.sh) | present |
| [.claude/hooks/scala-format.sh](../.claude/hooks/scala-format.sh) | present |
| [.claude/hooks/test-stop.sh](../.claude/hooks/test-stop.sh) | present |
| [.claude/hooks/validate-agents.sh](../.claude/hooks/validate-agents.sh) | present |
| [.claude/commands/deploy.md](../.claude/commands/deploy.md) | present |
| [.claude/commands/rollback.md](../.claude/commands/rollback.md) | present |
| [.claude/commands/incident.md](../.claude/commands/incident.md) | present |
| [.claude/commands/run-pipeline.md](../.claude/commands/run-pipeline.md) | present |
| [.claude/commands/experiment.md](../.claude/commands/experiment.md) | present |
| [.claude/agents/factory-engineer.md](../.claude/agents/factory-engineer.md) | present |
| [.claude/agents/build-engineer.md](../.claude/agents/build-engineer.md) | present |
| [.claude/agents/domain-engineer.md](../.claude/agents/domain-engineer.md) | present |
| [.claude/agents/dataset-engineer.md](../.claude/agents/dataset-engineer.md) | present |
| [.claude/agents/hadoop-engineer.md](../.claude/agents/hadoop-engineer.md) | present |
| [.claude/agents/entity-resolution-engineer.md](../.claude/agents/entity-resolution-engineer.md) | present |
| [.claude/agents/spark-engineer.md](../.claude/agents/spark-engineer.md) | present |
| [.claude/agents/storage-engineer.md](../.claude/agents/storage-engineer.md) | present |
| [.claude/agents/rag-engineer.md](../.claude/agents/rag-engineer.md) | present |
| [.claude/agents/service-engineer.md](../.claude/agents/service-engineer.md) | present |
| [.claude/agents/test-engineer.md](../.claude/agents/test-engineer.md) | present |
| [.claude/agents/code-reviewer.md](../.claude/agents/code-reviewer.md) | present |
| [.claude/agents/infra-engineer.md](../.claude/agents/infra-engineer.md) | present |
| [.claude/agents/deploy-engineer.md](../.claude/agents/deploy-engineer.md) | present |
| [.claude/agents/experiment-engineer.md](../.claude/agents/experiment-engineer.md) | present |
| [.claude/agents/documentation-engineer.md](../.claude/agents/documentation-engineer.md) | present |
| [.claude/agents/incident-responder.md](../.claude/agents/incident-responder.md) | present |
| [.claude/agents/dependency-updater.md](../.claude/agents/dependency-updater.md) | present |
| Tool-version record | [docs/version-record.md](version-record.md), partial (section 2) |
| Instructions for invoking every agent | [README.md, "Agent catalog"](../README.md#agent-catalog) |

`.claude/settings.local.json` exists in the working tree. It is personal, not committed, and not managed by agents ([docs/agents.md](agents.md) section 2.2). It is not part of the submission.

## 4. Phase record inventory (D03)

The inventory comes from `ls docs/agent-runs/phase-*` and `cat docs/agent-runs/phase-*/commit.txt` at the commit described. "yes" means the file exists, and an empty cell means it does not. The commit hashes are quoted from `commit.txt`, or from `human-gate.md` where noted.

| Phase | prompt.md | Agent report(s) | Reviewer / test reports | human-gate.md | commit.txt (accepted commit) | Repair and other records |
| --- | --- | --- | --- | --- | --- | --- |
| [00](agent-runs/phase-00/) | yes | none | none | yes | yes (`65fe561c`) | none |
| [01](agent-runs/phase-01/) | yes | `agent-report.md` | none | yes | yes (`5ab7a781`) | none |
| [02](agent-runs/phase-02/) | yes | `agent-report.md` | none | yes | yes (`c88691d8`) | none |
| [03](agent-runs/phase-03/) | yes | `agent-report.md` | `review-report.md`, `review-report-0.md`, `review-report-1b.md`, `review-report-2.md` | yes | yes (`0677441c`) | `amendment-am2.md`, `sbt-check-final.txt`, `dataset-tests-final.txt` |
| [04](agent-runs/phase-04/) | yes | `agent-report.md` | `review-report.md`, `test-report.md` | yes | yes (`c90d38ba`) | `repair-01.md`, `amendment-am3.md`, `fence-assessment.md`, raw counter and checksum files |
| [04b](agent-runs/phase-04b/) | yes | `agent-report.md` | none | yes | no `commit.txt`; `human-gate.md` line 2 records `c596451b` (Part 1) | sample, count, and checksum evidence files |
| [04c](agent-runs/phase-04c/) | yes | no `agent-report.md`; `followup.md` and `spec-audit.md` are the read-only analysis reports | none | yes | no `commit.txt`; `human-gate.md` lines 3-4 record `881090bd` (code) and `48c342e6` (evidence) | run B before and after listings, comparison |
| [05](agent-runs/phase-05/) | yes | `agent-report.md` | none as separate files | yes | yes (`02cb0bc7`) | `phase-05-evidence/` with `repair-01.md` to `repair-11.md`, `repair-11-logs/`, evaluation and policy files |
| [06](agent-runs/phase-06/) | yes | `round-1/` to `round-4/agent-report.md`, `round-5/agent-report-5a.md` to `5f.md`, `stage-b/emr-verification-report.md` | the review APPROVE is recorded only in `round-5/agent-report-5f.md` (`human-gate.md` line 41) | yes | yes (`44f076cc`) | none |
| [07](agent-runs/phase-07/) | yes | `agent-report.md`, `final-report.md`, `infra-engineer-report.md`, `storage-engineer-report.md` | `review-and-fixes.md` | yes | yes (A `48c1691d`, B `41bb7eb8`) | `neptune-burst-evidence.md` |
| [08](agent-runs/phase-08/) | yes | `agent-report.md`, `final-report.md`, `rag-engineer-report.md`, `storage-engineer-report.md` | `review-and-fixes.md` | yes | yes (A `e8fdbfbd`, B `1975d79b`) | `vector-ingestion-evidence.md` |
| [09](agent-runs/phase-09/) | yes | `agent-report.md`, `final-report.md`, `build-engineer-report.md`, `domain-engineer-report.md`, `rag-engineer-report.md`, `storage-engineer-report.md` | `review-and-fixes.md` | yes | yes (`b353a8e6`) | none |
| [10](agent-runs/phase-10/) | yes | `agent-report.md`, `final-report.md`, `domain-engineer-report.md`, `service-engineer-report.md`, `storage-engineer-report.md` | `review-and-fixes.md` | yes | yes (`05774218`) | none |
| [11](agent-runs/phase-11/) | yes | `agent-report.md`, `final-report.md`, `build-engineer-report.md`, `rag-engineer-report.md`, `service-engineer-report.md`, `storage-engineer-report.md` | `code-reviewer-report.md`, `test-engineer-report.md` | yes | yes (`b6f35cef`) | `repair-cycle-1-report.md`, `repair-cycle-2-report.md`, `aws-evidence-summary.md`, `aws-integration-runbook.md` |
| [12](agent-runs/phase-12/) | yes | `agent-report.md`, `final-report.md`, `build-engineer-report.md`, `factory-engineer-report.md`, `infra-engineer-report.md` | `code-reviewer-report.md` | yes | yes (`8bf397dc`) | none |
| [13](agent-runs/phase-13/) | yes | `agent-report.md`, `final-report.md`, `infra-engineer-report.md`, `infra-engineer-repair-report.md` | `code-reviewer-report.md`, `code-reviewer-confirmation-report.md` | yes | yes (`d19569f4`) | the repair report is listed with the agent reports |
| [14](agent-runs/phase-14/) | yes | `agent-report.md`; `fix-01-temperature/rag-engineer-report.md`, `rag-engineer-report-repair.md` | `fix-01-temperature/code-reviewer-report-round1.md`, `-round1-addendum.md`, `-final.md` | yes | yes (`77d33763`); fix commit `fe65a3a7` in `fix-01-temperature/commit.txt` | `fix-01-temperature/` |
| [15](agent-runs/phase-15/) | yes | `agent-report.md` | none | yes | yes (`1f5b25cd`) | none |
| [16](agent-runs/phase-16/) | yes | `agent-report.md`, `final-report.md`, `experiment-engineer-report.md`, `experiment-engineer-run-report.md`, `experiment-engineer-repair-report.md`, `experiment-engineer-followup-report.md`, `documentation-engineer-report.md`, `documentation-engineer-correction-1-report.md`, `documentation-engineer-correction-2-report.md` | `code-reviewer-report.md`, `code-reviewer-confirmation-report.md` | yes | yes (`8e038d3c`) | the repair and correction reports are listed with the agent reports |
| 17 | not present at this commit | | | | | `docs/agent-runs/phase-17/` is the human's record. Agents do not write it. |

The layout rules for these folders are in [docs/agent-runs/README.md](agent-runs/README.md).

## 5. Course deliverables D01-D20

Source: [docs/course/course-spec.md](course/course-spec.md) lines 2759-2784.

| ID | Deliverable | Repository location | Status |
| --- | --- | --- | --- |
| D01 | Private Git repository | this repository | partial. Tags and instructor access are not recorded in the repository. |
| D02 | Agentic constitution | section 3 | present; the version record is partial |
| D03 | Agent run evidence | section 4 | partial (gaps listed in section 4) |
| D04 | Deterministic build | [build.sbt](../build.sbt), [project/](../project/), [.scalafmt.conf](../.scalafmt.conf), [project/Versions.scala](../project/Versions.scala), `sbt check` | present. Test counts: Phase 17 `sbt check` on `1782097`, exit 0, 8 summary lines with 0 failed, 2494 as summed by the orchestrator ([docs/release-manifest.md](release-manifest.md) section 8; [README.md, "Build commands"](../README.md#build-commands)). |
| D05 | Dataset package | [datasets/dataset-manifest.yaml](../datasets/dataset-manifest.yaml), [datasets/schemas/](../datasets/schemas/), [datasets/samples/](../datasets/samples/), [datasets/licenses/](../datasets/licenses/), [datasets/scripts/](../datasets/scripts/), [datasets/tests/](../datasets/tests/) | present |
| D06 | Hadoop package | [modules/hadoop/](../modules/hadoop/) (job contracts in [README](../modules/hadoop/README.md)), [infra/scripts/pipeline/emr-hadoop-smoke.sh](../infra/scripts/pipeline/emr-hadoop-smoke.sh) | partial. It runs locally only and `s3://` inputs are refused ([README](../modules/hadoop/README.md) lines 30-33). |
| D07 | Entity-resolution package | [modules/entity-resolution/](../modules/entity-resolution/), [er-policy](../modules/entity-resolution/src/main/resources/er-policy/), gold-set evidence in [phase-05-evidence](agent-runs/phase-05/phase-05-evidence/) | partial. LLM adjudication is the fake client only. |
| D08 | Spark package | [modules/spark/](../modules/spark/), schemas `modules/spark/PHASE6-ROUND*-SCHEMAS.md`, [Phase 6 records](agent-runs/phase-06/) | present |
| D09 | Storage package | [modules/storage/](../modules/storage/), [STORAGE-DESIGN.md](../modules/storage/STORAGE-DESIGN.md) | present. The optional OpenSearch adapter is not implemented (gate only). |
| D10 | Runtime collaboration-analysis package | [modules/rag/](../modules/rag/), prompts in [modules/rag/src/main/resources/prompts/](../modules/rag/src/main/resources/prompts/) | present |
| D11 | Microservices package | [modules/services/](../modules/services/), [docs/api.md](api.md) | present. The runtime stack defines one ECS service ([infra/terraform/runtime/README.md](../infra/terraform/runtime/README.md) line 12). |
| D12 | Terraform package | [infra/terraform/](../infra/terraform/) (runtime, storage, neptune-burst), Checkov section in [infra/terraform/runtime/README.md](../infra/terraform/runtime/README.md) | partial. Plan files and plan records are held outside the repository (human-run, am-4). |
| D13 | Reproducibility automation | [scripts/](../scripts/) (check, package, plan, deploy, smoke-test, run-bounded-pipeline, run-experiment, archive-evidence, cleanup), [infra/scripts/](../infra/scripts/) | present. CI workflow: absent (`.github/workflows/.gitkeep` only). |
| D14 | Deployment package | [records/deployments/](../records/deployments/), [records/releases/](../records/releases/), [docs/release-manifest.md](release-manifest.md) | partial. The recorded release shows "Rollback action: none". |
| D15 | Experiment package | [experiments/manifests/](../experiments/manifests/), [load-tests/](../load-tests/), [experiments/results/raw/](../experiments/results/raw/), [experiments/results/derived/](../experiments/results/derived/) | partial. Plots are placeholders, and B version 2 raw is not published. |
| D16 | Evaluation package | [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md), [docs/evaluation.md](evaluation.md) | present, with the gaps in the [Phase 16 gate](agent-runs/phase-16/human-gate.md) open items |
| D17 | Documentation package | README and section 1 | Phase 17 (in progress) |
| D18 | Final report | [reports/final-report.md](../reports/final-report.md) | present (am-5, [docs/agents.md](agents.md) section 2.1, commit `d68c7db`) |
| D19 | Demonstration video | none | https://youtu.be/QeE0qAaYfmY; script [docs/demo-script.md](demo-script.md) |
| D20 | Cleanup evidence | [scripts/cleanup.sh](../scripts/cleanup.sh), [infra/scripts/cleanup/](../infra/scripts/cleanup/) checklists | partial. No before-and-after inventory file is in the repository. |

## 6. Course-spec layout versus actual paths

Source: the recommended layout in [docs/course/course-spec.md](course/course-spec.md) lines 670-757. The spec allows directory names to change (line 757).

| Spec path | Actual path | Status |
| --- | --- | --- |
| `CLAUDE.md`, `.mcp.json`, `.claude/settings.json` | same | present |
| `.claude/agents/` (18 names) | same 18 names | present |
| `.claude/hooks/guard-dangerous.sh` | `.claude/hooks/dangerous-command-guard.sh` | renamed |
| `.claude/hooks/format-scala.sh` | `.claude/hooks/scala-format.sh` | renamed |
| `.claude/hooks/verify-tests-ran.sh` | `.claude/hooks/test-stop.sh` | renamed |
| `.claude/hooks/validate-agent-files.sh` | `.claude/hooks/validate-agents.sh` | renamed |
| (not in spec) | `.claude/hooks/agent-fence.sh`, `.claude/hooks/secret-guard.sh`, `.claude/hooks/agent-policy.json` | additional |
| `.claude/commands/{deploy,rollback,incident,run-pipeline,experiment}.md` | same | present |
| `build.sbt`, `project/` | same | present |
| `datasets/dataset-manifest.yaml`, `scripts/`, `schemas/`, `samples/` | same, plus `datasets/licenses/`, `datasets/tests/`, `datasets/build-records/` | present |
| `modules/{core,hadoop,entity-resolution,spark,storage,rag,services}/` | same | present |
| `tests/contracts/` | absent. Contract tests live in each module's `src/test` tree, for example `modules/services/src/test/scala/scholarchain/services/ExamplesContractSuite.scala` and `modules/core/src/test/scala/scholarchain/core/SchemaVersionSuite.scala`. | absent |
| `tests/integration/` | absent. Equivalents: [tests/src/it/scala/](../tests/src/it/scala/) (cross-module AWS suite), `modules/storage/src/it/scala` (storage AWS suite), `modules/storage/src/docker-test/scala` (DynamoDB Local). | absent |
| `tests/end-to-end/` | absent. No end-to-end directory exists. The nearest are the cross-module suites in [tests/src/test/scala/scholarchain/tests/](../tests/src/test/scala/scholarchain/tests/), for example `hadoop/PipelineInvariantSuite.scala`. | absent |
| `tests/adversarial/` | absent. The adversarial suites are in [tests/src/test/scala/scholarchain/tests/](../tests/src/test/scala/scholarchain/tests/): `hadoop/AdversarialXmlSuite.scala`, `hadoop/AdversarialUnicodeSuite.scala`, `rag/RagAdversarialSuite.scala`, `services/ServicesAdversarialSuite.scala`. | absent |
| `prompts/runtime/` | absent. Runtime prompts are in [modules/rag/src/main/resources/prompts/](../modules/rag/src/main/resources/prompts/) (`collab-planner.v1.txt`, `collab-synthesis.v1.txt` to `v5.txt`). The ER adjudication prompt is `AdjudicationPrompt` in `modules/entity-resolution/src/main/scala/scholarchain/er/llm/LlmClient.scala`. | absent |
| `prompts/schemas/` | absent. The LLM adjudication schema is [llm-adjudication-v1.schema.json](../modules/entity-resolution/src/main/resources/er-policy/llm-adjudication-v1.schema.json). Wire schema versions are in `modules/core/src/main/scala/scholarchain/core/wire/SchemaVersions.scala`. | absent |
| `infra/terraform/environments/` | absent. Environments are Terraform workspaces of the runtime stack with `infra/terraform/runtime/env/{dev,staging,course}.tfvars.example` templates ([runtime README](../infra/terraform/runtime/README.md) lines 23-32). | absent |
| `infra/terraform/modules/` | absent. There are no reusable Terraform modules. There are three root stacks: `infra/terraform/runtime`, `infra/terraform/storage`, and `infra/terraform/neptune-burst`. | absent |
| `scripts/plan.sh`, `deploy.sh`, `smoke-test.sh`, `run-bounded-pipeline.sh`, `cleanup.sh` | same | present |
| `scripts/rollback.sh` | absent. Equivalent: [infra/scripts/rollback/rollback.sh](../infra/scripts/rollback/rollback.sh). | absent |
| (not in spec) | `scripts/check.sh`, `scripts/package.sh`, `scripts/run-experiment.sh`, `scripts/archive-evidence.sh`, `scripts/lib/common.sh`, `scripts/tests/run-experiment-approval-test.sh` | additional |
| `load-tests/`, `experiments/` | same | present |
| `reports/` | same. It holds [reports/final-report.md](../reports/final-report.md). Ownership was resolved by amendment am-5 ([docs/agents.md](agents.md) section 2.1, commit `d68c7db`). The Phase 16 evaluation report stays at [docs/report/evaluation/phase-16-evaluation.md](report/evaluation/phase-16-evaluation.md). | present |
| `docs/agents.md` | same | present |
| `docs/architecture.md`, `docs/data-lineage.md`, `docs/runbook.md` | same | Phase 17 (parallel); present when checked |
| `docs/threat-model.md`, `docs/service-limits.md` | same | Phase 17 (parallel); present when checked |
| `docs/agent-runs/` | same | present (human-owned) |
| `docs/incidents/` | same | present; only `.gitkeep`, so no incident was recorded |
| `README.md` | same | Phase 17 (this batch) |

## 7. Supporting operations documents

| Path | Content |
| --- | --- |
| [docs/operations/saturday-window-runbook.md](operations/saturday-window-runbook.md) | Phase 15 Saturday live-window runbook |
| [docs/operations/neptune-window-runbook.md](operations/neptune-window-runbook.md) | Neptune live-window runbook |
| [docs/operations/phase-08-vector-ingestion-runbook.md](operations/phase-08-vector-ingestion-runbook.md) | Phase 8 vector ingestion runbook |
| [infra/terraform/runtime/README.md](../infra/terraform/runtime/README.md) | runtime stack contents, decisions, accepted risks, apply rows, known issues |
| [modules/spark/PHASE6-EMR-RUNBOOK.md](../modules/spark/PHASE6-EMR-RUNBOOK.md) | Spark EMR run steps |
