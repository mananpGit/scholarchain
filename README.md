# ScholarChain

ScholarChain is a Scala 3 scholarly-knowledge pipeline and Graph-RAG service on AWS, built for CS441 with a controlled Claude Code agentic workflow.

Commit described: `1782097130f48f2e62c8cb276963dd446c3c1564` (`main`, "phase 16 record"). Every command below is either marked **replayed** with its observed exit code, or marked as not replayed with the reason. Test counts come from the Phase 17 final `sbt check` run by test-engineer on 2026-11-30 (see [Build commands](#build-commands)). Links were checked by hand, without a tool (see [Link check](#link-check)).

## Student

| Name | University email |
| --- | --- |
| Manan Patel | `mpate372@uic.edu` |

## Contents

- [Project summary](#project-summary)
- [Architecture](#architecture)
- [Agentic workflow summary](#agentic-workflow-summary)
- [Prerequisites](#prerequisites)
- [Environment variable names](#environment-variable-names)
- [Build commands](#build-commands)
- [Local test commands](#local-test-commands)
- [Terraform commands](#terraform-commands)
- [Deployment path](#deployment-path)
- [Bounded data-run path](#bounded-data-run-path)
- [Query examples](#query-examples)
- [Experiment reproduction](#experiment-reproduction)
- [Cleanup path](#cleanup-path)
- [Optional components not implemented](#optional-components-not-implemented)
- [Known limitations](#known-limitations)
- [Agent catalog](#agent-catalog)
- [Reproducing the agentic workflow](#reproducing-the-agentic-workflow)
- [Deliverables, report and video](#deliverables-report-and-video)
- [Command replay record](#command-replay-record)
- [Link check](#link-check)

## Project summary

Researchers, reviewers, and program committees need to ask who has collaborated with whom, and through which papers, with an answer they can check. ScholarChain builds a coauthorship and collaboration graph from public bibliographic datasets and answers questions about it with cited, verifiable evidence.

- Hadoop MapReduce parses and normalises the source datasets.
- Entity resolution links authors, papers, venues, and institutions.
- Spark builds the collaboration graph, computes graph analytics, and generates evidence paths.
- Storage adapters load the results into S3, Amazon Neptune, DynamoDB, and S3 Vectors.
- A retrieval-augmented generation layer answers questions, and claim verification labels or rejects unsupported claims.
- A REST service exposes it.

Source: [CLAUDE.md](CLAUDE.md).

The datasets in the bounded pipeline are `dblp`, `openalex`, `crossref`, `opencitations`, and `ror`. These are the `id:` entries with acquisition records in [datasets/dataset-manifest.yaml](datasets/dataset-manifest.yaml) (lines 152, 501, 787, 946, 1087; `manifest_version` "2026-11-06.2", line 50). The manifest also lists sources that were considered and excluded, each with a reason: orcid, arxiv, semanticscholar, s2orc, paperswithcode, microsoft-academic-graph, and google-scholar (lines 1218-1270).

## Architecture

The full build-time and runtime diagrams are in [docs/architecture.md](docs/architecture.md), and the source-to-answer trace is in [docs/data-lineage.md](docs/data-lineage.md). Diagrams are Mermaid source, not rendered.

```mermaid
flowchart LR
  DS[datasets/ manifest and samples] --> H[modules/hadoop<br/>MapReduce J01-J09]
  H -->|MatchCandidate artifacts| ER[modules/entity-resolution<br/>MatchDecision]
  H --> SP[modules/spark<br/>graph, analytics, evidence paths]
  ER --> SP
  SP -->|load files| ST[modules/storage<br/>S3, Neptune, DynamoDB, S3 Vectors]
  ST --> RAG[modules/rag<br/>planning, fusion, synthesis, claim verification]
  RAG --> SV[modules/services<br/>REST API]
  CORE[modules/core<br/>shared contracts] -.-> H & ER & SP & ST & RAG & SV
```

- **Module edges.** These are fixed by the table in [CLAUDE.md](CLAUDE.md), and `checkModuleBoundaries` in `sbt check` enforces them ([build.sbt](build.sbt) lines 68-69, 381-390; [project/ModuleBoundaries.scala](project/ModuleBoundaries.scala)). Batch stages (hadoop, spark) exchange data only through versioned artifacts and never through compile-time edges.
- **Hadoop.** The nine job contracts J01-J09 are documented in [modules/hadoop/README.md](modules/hadoop/README.md) ("Job contracts").
- **Storage.** The design, including the decision not to use OpenSearch, is in [modules/storage/STORAGE-DESIGN.md](modules/storage/STORAGE-DESIGN.md).
- **Runtime.**
  - What the runtime stack contains is in [infra/terraform/runtime/README.md](infra/terraform/runtime/README.md) lines 6-21. It has a single ECS Fargate service behind an API Gateway HTTP API, plus a DynamoDB QueryAudit table and gated Neptune, EMR, and Step Functions resources.
  - The service image is built from [packaging/services/Dockerfile](packaging/services/Dockerfile).
- **Models (runtime).**
  - The generation model is a Terraform variable, `generation_model_id` ([infra/terraform/runtime/variables.tf](infra/terraform/runtime/variables.tf) line 342). The value observed in the Phase 14 paid smoke was `claude-sonnet-5-5` ([docs/agent-runs/phase-14/human-gate.md](docs/agent-runs/phase-14/human-gate.md) line 13).
  - The query embedding is `voyage-4-lite` ([experiments/retrieval-modes/benchmark-v1.json](experiments/retrieval-modes/benchmark-v1.json) line 55).
  - The Anthropic API and Voyage were approved by the instructor in place of Bedrock ([docs/agent-runs/phase-08/human-gate.md](docs/agent-runs/phase-08/human-gate.md) line 24).
- **Region.** us-east-2, for the recorded dev deployment ([records/releases/phase14-dev-77d3376.md](records/releases/phase14-dev-77d3376.md)).
- **Further references.** API routes: [docs/api.md](docs/api.md). Service limits and Region availability: [docs/service-limits.md](docs/service-limits.md). Threat model: [docs/threat-model.md](docs/threat-model.md).

## Agentic workflow summary

The repository was produced phase by phase with Claude Code.

- **Orchestrator.** The main session is the orchestrator. It routes each work order to one owning subagent, and it does not author artifacts.
- **Subagents.** There are 18 of them, in [.claude/agents/](.claude/agents/). Each one writes only inside its own territory. The ownership table is [docs/agents.md](docs/agents.md) section 2, and its machine-readable form is [.claude/hooks/agent-policy.json](.claude/hooks/agent-policy.json).
- **Hooks.** The hooks in [.claude/hooks/](.claude/hooks/) enforce the rules:
  - `agent-fence.sh`: write territories and Bash allowlists.
  - `dangerous-command-guard.sh`: destructive commands, terraform apply and destroy, EMR submission, secret reads.
  - `secret-guard.sh`: secret file reads.
  - `scala-format.sh`: scalafmt after edits.
  - `validate-agents.sh`: constitution audit.
  - `test-stop.sh`: `sbt check` after source changes.

  They are registered in [.claude/settings.json](.claude/settings.json).
- **Humans.** A human runs every Terraform plan, apply, and destroy, every EMR submission, and every commit.
- **Evidence.** Each phase's prompt, agent reports, review and test reports, human gate, and accepted commit are archived under [docs/agent-runs/](docs/agent-runs/). That directory is human-owned and agents never write it ([docs/agent-runs/README.md](docs/agent-runs/README.md)).
- **Report contract.** Every agent's final report starts with the universal block in [docs/agents.md](docs/agents.md) section 8.

## Prerequisites

| Tool | Version source | Needed for |
| --- | --- | --- |
| JDK 17 or newer | `Versions.javaRelease = "17"` in [project/Versions.scala](project/Versions.scala). The build refuses to load on an older JDK ([build.sbt](build.sbt) lines 520-533). | sbt, all tests |
| sbt | 1.12.15 ([project/build.properties](project/build.properties)) | build, tests, packaging |
| Scala | 3.3.9 (`Versions.scala3`), fetched by sbt | compiled by sbt |
| Docker | not pinned | `sbt dockerLocal`, `sbt storage/DockerTest/test`, the github and terraform MCP servers |
| Terraform | `required_version = ">= 1.9.0"`, AWS provider `= 6.73.0` ([infra/terraform/runtime/versions.tf](infra/terraform/runtime/versions.tf), [infra/terraform/storage/versions.tf](infra/terraform/storage/versions.tf), [infra/terraform/neptune-burst/versions.tf](infra/terraform/neptune-burst/versions.tf)) | human-run plans, infra-engineer fmt and validate |
| AWS CLI v2, jq, shasum, git, curl | named in each script's "Prerequisites" header (for example [scripts/plan.sh](scripts/plan.sh) lines 21-23) | scripts under `scripts/` and `infra/scripts/` |
| python3 | not pinned | dataset validation, experiment collectors, evaluation scripts |
| shellcheck | not pinned | `scripts/check.sh` shell-lint gate |
| uv / uvx | not pinned | the `aws-api` and `aws-docs` MCP servers ([.mcp.json](.mcp.json)) |
| Claude Code client | 2.1.332 (human-run `claude --version`, 2026-11-30; see [docs/version-record.md](docs/version-record.md)) | the agentic workflow |

The full version record, including the human-run versions and what still needs a human-run command, is in [docs/version-record.md](docs/version-record.md).

**AWS prerequisites.** These are needed only for human-run live steps.

- An AWS account and a profile for the human (`AWS_PROFILE`).
- A separate read-only profile for the `aws-api` MCP server (`SCHOLARCHAIN_AWS_READONLY_PROFILE`, [docs/agents.md](docs/agents.md) section 7).
- The git-ignored variable files `infra/terraform/runtime/env/<env>.tfvars` (templates are the committed `*.tfvars.example` files) and `infra/terraform/storage/local.secret.tfvars`.
- Secret values set by the human in Secrets Manager, outside Terraform ([infra/terraform/runtime/README.md](infra/terraform/runtime/README.md) lines 37-42).

No live stack exists at this commit. The cloud stack was torn down after the Phase 15 window ([docs/agent-runs/phase-15/human-gate.md](docs/agent-runs/phase-15/human-gate.md) line 11).

## Environment variable names

Names only. No value is committed.

| Name | Read by | Source |
| --- | --- | --- |
| `SCHOLARCHAIN_STORAGE_IT` | opt-in gate for `storage/It/test` (only `1` enables it) | [build.sbt](build.sbt) lines 8-10 |
| `SCHOLARCHAIN_TESTS_AWS_IT` | opt-in gate for `tests/It/test` | [build.sbt](build.sbt) lines 11-13 |
| `AWS_PROFILE`, `AWS_REGION` | aws CLI, terraform, and the AWS SDK default chain | script headers, [build.sbt](build.sbt) lines 35-37 |
| `SCHOLARCHAIN_SMOKE_API_KEY` | smoke tests (the API key is read from the environment and never put on the command line) | [scripts/smoke-test.sh](scripts/smoke-test.sh) lines 26-30 |
| `SCHOLARCHAIN_GITHUB_READONLY_PAT` | `github` MCP server | [.mcp.json](.mcp.json), [docs/agents.md](docs/agents.md) section 7 |
| `SCHOLARCHAIN_AWS_READONLY_PROFILE` | `aws-api` MCP server (default `scholarchain-readonly`) | [.mcp.json](.mcp.json) |
| `SCHOLARCHAIN_CONTACT_EMAIL`, `SCHOLARCHAIN_OPENALEX_API_KEY` | dataset fetch scripts | [datasets/dataset-manifest.yaml](datasets/dataset-manifest.yaml) lines 63-66 |
| `SCHOLARCHAIN_CONFIG_FILE` | services runtime configuration file | [modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala](modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala) line 383 |
| `AWS_SHARED_CREDENTIALS_FILE=/dev/null`, `AWS_CONFIG_FILE=/dev/null` | set when an agent session starts, so agents cannot reach AWS through the default profile | [docs/agent-runs/phase-14/human-gate.md](docs/agent-runs/phase-14/human-gate.md) lines 29 and 49 |

## Build commands

All commands run from the repository root. The aliases are defined in [build.sbt](build.sbt) lines 77-86 and 560-563.

```sh
sbt fmt           # format all Scala and sbt sources (scalafmtSbt, scalafmtAll, It and DockerTest)
sbt check         # definition of done (checkSteps, build.sbt lines 537-558)
sbt packageJobs   # hadoop/assembly and sparkAnalytics/assembly fat jars for EMR
sbt dockerLocal   # services image, local only, never pushed
sbt -Dscholarchain.docker.platform=linux/arm64 dockerLocal   # Fargate ARM64 image from any host
```

Replay status of the block above:

| Command | Replay label |
| --- | --- |
| `sbt fmt` | not replayed in Phase 17 (it rewrites sources; documentation-engineer does not change code) |
| `sbt check` | replayed by test-engineer in Phase 17 on `1782097`: exit 0 (results below) |
| `sbt packageJobs` | not replayed in Phase 17 |
| `sbt dockerLocal` | not replayed in Phase 17 (needs Docker) |
| `sbt -Dscholarchain.docker.platform=linux/arm64 dockerLocal` | not replayed in Phase 17 (needs Docker) |

The scripted equivalents are human-run and were not replayed. Both scripts are outside the documentation-engineer allowlist ([.claude/hooks/agent-policy.json](.claude/hooks/agent-policy.json)).

```sh
scripts/check.sh [--data-root DIR]     # every local gate: JSON config, validate-agents --all, hook syntax,
                                       # sbt check, dataset validation, bash -n, shellcheck, terraform fmt/validate
scripts/package.sh [--out DIR | --data-root DIR] [--platform linux/arm64|linux/amd64] [--skip-image]
```

These come from the usage text in [scripts/check.sh](scripts/check.sh) lines 2-33 and [scripts/package.sh](scripts/package.sh) lines 2-34.

`sbt check` runs these steps:

1. Module boundaries.
2. The version-ledger self-test and check.
3. The It-gate self-test.
4. Image pins.
5. The Docker-plan self-test.
6. The runtime-isolation self-test and check.
7. The services runtime classpath check.
8. scalafmt checks.
9. `Test/compile`, `It/compile`, and `storage/DockerTest/compile`.
10. `markTestRun`, which runs every Test-configuration suite and stamps `.claude/.last-test-run` only if all pass.

**Test counts at the described commit (Phase 17 final run).**

- **Who, when, where.** test-engineer, 2026-11-30, from the repository root, on HEAD `1782097` plus untracked Markdown docs only.
- **Command.** `sbt -Dsbt.color=false -Dsbt.supershell=false check`. Exit code 0. Every gate step printed `[success]`. The final step printed `Total time: 741 s (0:12:21.0)`; the whole run took about 12.5 minutes.
- **Per-project summary lines.** sbt printed eight lines, in this order. sbt does not label which project each line belongs to, so they are not attributed here:

  | # | sbt summary line |
  | --- | --- |
  | 1 | `Passed: Total 428, Failed 0, Errors 0, Passed 428` |
  | 2 | `Passed: Total 153, Failed 0, Errors 0, Passed 153` |
  | 3 | `Passed: Total 361, Failed 0, Errors 0, Passed 361` |
  | 4 | `Passed: Total 640, Failed 0, Errors 0, Passed 640` |
  | 5 | `Passed: Total 465, Failed 0, Errors 0, Passed 465` |
  | 6 | `Passed: Total 239, Failed 0, Errors 0, Passed 239` |
  | 7 | `Passed: Total 137, Failed 0, Errors 0, Passed 137` |
  | 8 | `Passed: Total 71, Failed 0, Errors 0, Passed 71` |

- **Total.** 2494 tests, 0 failed, 0 errors. sbt printed no grand total. The orchestrator computed 2494 as the sum of the eight lines.
- **Suites.** 158 munit suite lines, all `0 failed, 0 ignored`. test-engineer's grep tally of those lines by package (a grep count, not an sbt number): core 22, er 11, hadoop 11, rag 31, services 15, spark 12, storage 39, tests 17.
- **Not run, by design.** `storage/It/test` (needs `SCHOLARCHAIN_STORAGE_IT=1`), `tests/It/test` (needs `SCHOLARCHAIN_TESTS_AWS_IT=1`), and `storage/DockerTest/test` (needs Docker). `check` compiles and format-checks them only.
- **Evidence.** The sbt log is session scratch for that run and is not archived in the repository. The lines above are the summary lines confirmed against that log.
- **Open item.** Phase 16 gate open item 5 (Hadoop 361/0 per-module summary versus sbt totals 360 passed, 1 skipped) stands as the gate states it ([docs/agent-runs/phase-16/human-gate.md](docs/agent-runs/phase-16/human-gate.md) line 37). The unlabelled lines above do not settle it. Observed facts: in Phase 16 one sbt totals line read passed 360, skipped 1, total 361 (`sbt_totals_lines` in [g7-reproducibility.json](experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json)). In Phase 17 no printed summary line shows a skip, and the third line reads `Passed 361`. The cause of the difference is not determined.
- **History.** Phase 16 ran `sbt check` once on a clean checkout of commit `0b2ad67`, also with 2494 tests and 0 failed (`clean_checkout_build` in [g7-reproducibility.json](experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/g7-reproducibility.json); also shown in [docs/demo-script.md](docs/demo-script.md) section A3).

## Local test commands

None of these needs AWS credentials, except the two `It` suites marked opt-in below.

```sh
sbt check                       # full gate (format, compile, all Test suites); Phase 17: exit 0, 2494 passed, 0 failed
sbt core/test                   # per-project Test suites; project IDs from `sbt projects`:
sbt hadoop/test                 #   core, entityResolution, hadoop, rag, services,
sbt entityResolution/test       #   sparkAnalytics, storage, tests (root: scholarchain)
sbt sparkAnalytics/test
sbt storage/test
sbt rag/test
sbt services/test
sbt tests/test                  # cross-module and adversarial suites (test-engineer)
```

Replay status of the block above: `sbt check` was replayed by test-engineer in Phase 17 on `1782097` (exit 0). `sbt core/test`, `sbt hadoop/test`, `sbt entityResolution/test`, `sbt sparkAnalytics/test`, `sbt storage/test`, `sbt rag/test`, `sbt services/test`, and `sbt tests/test` were not replayed one by one in Phase 17. `sbt check` runs every Test suite through `markTestRun` (see above).

**Opt-in suites.** None of these runs in `check`; a human runs them. Source: the comments in [build.sbt](build.sbt) lines 39-56.

```sh
SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=<profile> sbt storage/It/test     # bounded AWS integration suite
SCHOLARCHAIN_TESTS_AWS_IT=1 AWS_PROFILE=<profile> sbt tests/It/test     # cross-module AWS suites
sbt storage/DockerTest/test                                            # DynamoDB Local via Testcontainers; skips without Docker
```

Replay status of the block above: none of the three was replayed in Phase 17. The first two need AWS credentials and the live stack, and the third needs Docker.

The storage `It` suite also accepts `-Dscholarchain.it.vectorIndex=<name>` and `-Dscholarchain.it.allowLiveIndexWrites=true`. A human checks the image digests before relying on DockerTest with `docker buildx imagetools inspect amazon/dynamodb-local:3.3.2` and `docker buildx imagetools inspect testcontainers/ryuk:0.14.0` ([build.sbt](build.sbt) lines 53-55).

**Other local checks.** Each needs the stated prerequisites. None was replayed by the documentation-engineer.

```sh
python3 -I datasets/tests/test_datasets.py      # manifest schema, sample checksums, normalisation (scripts/check.sh line 16)
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun samples"   # Hadoop bounded run, twice, compared
sbt "entityResolution/runMain scholarchain.er.eval.Evaluation --labeling <labeling.tsv> --decisions <decisions.tsv> --strata <strata.tsv> --out <report.json>"
```

The Hadoop run is documented in [modules/hadoop/README.md](modules/hadoop/README.md) lines 58-65. The Evaluation usage text is in [modules/entity-resolution/src/main/scala/scholarchain/er/eval/Evaluation.scala](modules/entity-resolution/src/main/scala/scholarchain/er/eval/Evaluation.scala) line 222.

## Terraform commands

A human runs every `terraform plan` (amendment am-4, [docs/agents.md](docs/agents.md) section 4). Plans are **human-run (am-4), not replayed**.

**Format and validate.** These read no state. A human runs them, or infra-engineer under its fence. They were not replayed here because they are outside the documentation-engineer allowlist.

```sh
terraform fmt -check -recursive infra/terraform
terraform -chdir=infra/terraform/runtime init -backend=false
terraform -chdir=infra/terraform/runtime validate
terraform -chdir=infra/terraform/storage init -backend=false
terraform -chdir=infra/terraform/storage validate
terraform -chdir=infra/terraform/neptune-burst init -backend=false
terraform -chdir=infra/terraform/neptune-burst validate
```

The fmt form is from [scripts/check.sh](scripts/check.sh) line 20, and the `-chdir` forms are from [docs/agents.md](docs/agents.md) section 4.

**Plan.** Human-run (am-4), not replayed. The usage text is quoted from the scripts.

```sh
# Wrapper (adds the plan record <plan>.record.json, <plan>.sha256, and the next command):
scripts/plan.sh --env dev|staging|course [--stack runtime|storage] [--var-file PATH]
                [--accept-destroy ADDRESS]... [--out PLAN_PATH] [--data-root DIR]

# Reviewed script it delegates to (fmt -check, init, validate, plan -out, full output, counts):
infra/scripts/deploy/plan.sh --env dev|staging|course [--stack runtime|storage] [--var-file PATH] [--out PATH]
                             [--accept-destroy ADDRESS]...
```

- **Sources.** [scripts/plan.sh](scripts/plan.sh) lines 26-31 and [infra/scripts/deploy/plan.sh](infra/scripts/deploy/plan.sh) lines 53-63.
- **Environments.** The storage stack accepts only dev or staging.
- **Exit codes.** 0 means the plan was saved, 2 usage, 3 a refused precondition, and 4 that the plan contains a refused stateful destroy or replace (do not apply it), 5 terraform failed.
- **Never applies.** Neither script applies anything.
- **Neptune burst stack.** It has no plan script. It follows [infra/scripts/cleanup/neptune-burst-destroy-checklist.md](infra/scripts/cleanup/neptune-burst-destroy-checklist.md) and the Phase 7 evidence ([docs/agent-runs/phase-07/neptune-burst-evidence.md](docs/agent-runs/phase-07/neptune-burst-evidence.md)).

## Deployment path

Only dev and staging go through the wrappers. Every step is human-run unless it is marked as a deploy-engineer step. Not replayed: needs the live stack. Source: [scripts/deploy.sh](scripts/deploy.sh) lines 9-51.

```sh
scripts/package.sh                                            # 1. jars and image (optional here)
scripts/deploy.sh --env dev --stage push                      # 2. image -> ECR (provenance labels, architecture, scan)
scripts/plan.sh --env dev                                     # 3. human runs the plan (image_tag = HEAD)
scripts/deploy.sh --env dev --stage apply-command \
  --plan-file <plan> --approved-plan-sha256 <sha256>          # 4. verifies the plan, PRINTS the apply command
#                                                               5. HUMAN runs the printed apply outside Claude Code
scripts/deploy.sh --env dev --stage roll \
  --plan-file <plan> --approved-plan-sha256 <sha256>          # 6. roll to the Terraform-defined revision
scripts/smoke-test.sh --env dev                               # 7. smoke test (add --with-llm-query for one paid query)
```

The `\` continuations are for display. Agent shells refuse line continuations, so a human types each command on one line.

**deploy-engineer steps.** Under `/deploy`, deploy-engineer runs only the non-apply scripts: `infra/scripts/deploy/deploy.sh --env dev|staging --phase verify` (and push and roll where approved), then `infra/scripts/smoke/smoke-test.sh --env dev|staging`, then writes `records/deployments/**` and `records/releases/**` ([docs/agents.md](docs/agents.md) section 5; [.claude/commands/deploy.md](.claude/commands/deploy.md)).

**Rollback.** `infra/scripts/rollback/rollback.sh --env <env> --to-revision N`. For the recorded release, `--previous` would pick a revision that never served traffic ([records/releases/phase14-dev-77d3376.md](records/releases/phase14-dev-77d3376.md), "Rollback pointer").

**Manual steps that are not in scripts.** These were listed in [docs/agent-runs/phase-14/human-gate.md](docs/agent-runs/phase-14/human-gate.md) line 50:

- the collaboration snapshot build;
- setting the secret values;
- tfvars edits;
- the image scan by digest.

Phase 14 open item 1 says the push stage stops at the image scan, which a human then does by digest. The step-by-step procedure is in [docs/runbook.md](docs/runbook.md).

**Recorded deployment.** There is one: Phase 14, dev, commit `77d3376`, outcome DEPLOYED ([records/deployments/phase14-dev-77d3376.md](records/deployments/phase14-dev-77d3376.md), [records/releases/phase14-dev-77d3376.md](records/releases/phase14-dev-77d3376.md)). The `course` environment is human-only for deploy, rollback, and smoke ([docs/agents.md](docs/agents.md) section 4).

## Bounded data-run path

**Local (no AWS).** This is the Hadoop primary gate. It runs the job chain twice and compares every file and counter. Output goes to `modules/hadoop/target/bounded-run/<mode>/`. Not replayed in Phase 17. Source: [modules/hadoop/README.md](modules/hadoop/README.md) lines 58-73.

```sh
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun samples"
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix"          # needs the git-ignored raw prefix
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix-spread"
```

**Cloud (EMR, human-only submit).** Not replayed: needs the live stack. Source: [scripts/run-bounded-pipeline.sh](scripts/run-bounded-pipeline.sh) lines 7-44.

```sh
scripts/run-bounded-pipeline.sh --env dev|staging [--mode plan|verify|submit] [--confirm-human-submit] [--data-root DIR]
```

- `plan` and `verify` are read-only.
- `submit` is human-only, and today it is refused in code: `SUBMIT_ENABLED=false` in [infra/scripts/pipeline/run-bounded-pipeline.sh](infra/scripts/pipeline/run-bounded-pipeline.sh) line 38.
- The Hadoop driver refuses `s3://` inputs ([modules/hadoop/README.md](modules/hadoop/README.md) lines 30-33). Hadoop MapReduce ran only locally ([docs/agent-runs/phase-15/human-gate.md](docs/agent-runs/phase-15/human-gate.md) line 32).
- The Spark stages ran on EMR from the steps in [modules/spark/PHASE6-EMR-RUNBOOK.md](modules/spark/PHASE6-EMR-RUNBOOK.md) and the Phase 15 window runbook [docs/operations/saturday-window-runbook.md](docs/operations/saturday-window-runbook.md).

## Query examples

The service routes are listed in [modules/services/src/main/scala/scholarchain/services/api/ServicesApp.scala](modules/services/src/main/scala/scholarchain/services/api/ServicesApp.scala) lines 41-50 and 268-279. Request and response examples are in [modules/services/src/test/resources/examples/](modules/services/src/test/resources/examples/), and they are checked by `ExamplesContractSuite` ([modules/services/README.md](modules/services/README.md)). The full reference is [docs/api.md](docs/api.md).

The commands below are **not replayed: needs the live stack**. Replace these placeholders:

- `<service-url>` with the URL a human reads from `terraform output service_url` for the environment (see [scripts/smoke-test.sh](scripts/smoke-test.sh) lines 31-34);
- `<hdr>` with a mode-600 file containing the line `X-API-Key: <api-key>`.

That file is how the smoke script keeps the key off the command line. The service also accepts `Authorization: Bearer <api-key>` ([Auth.scala](modules/services/src/main/scala/scholarchain/services/app/Auth.scala) line 108).

```sh
curl -sS "<service-url>/healthz"                       # liveness, no key
curl -sS "<service-url>/readyz"                        # readiness, no key
curl -sS -X POST "<service-url>/v1/query" -H @<hdr> -H "Content-Type: application/json" \
  -H "Idempotency-Key: <unique-key>" \
  -d '{"question": "Which two researchers in the loaded snapshot have co-authored a paper together? Name both and the paper, citing the evidence.", "mode": "async"}'
curl -sS "<service-url>/v1/jobs/<jobId>" -H @<hdr>                      # job state
curl -sS "<service-url>/v1/jobs/<jobId>/result" -H @<hdr>               # 200 answer, typed error, or 202 while running
curl -sS "<service-url>/v1/evidence/<evidenceId>" -H @<hdr>             # an evidence ID cited by result.claims[].evidenceIds[]
curl -sS "<service-url>/v1/graph/nodes/<nodeId>" -H @<hdr>
curl -sS "<service-url>/v1/graph/nodes/<nodeId>/neighbors?limit=2" -H @<hdr>
curl -sS "<service-url>/v1/explain/<queryId>" -H @<hdr>
curl -sS "<service-url>/v1/jobs/job_00000000000000000000000000000000" -H @<hdr>   # expected 404 JOB_NOT_FOUND
```

The question is the default bounded question in [scripts/smoke-test.sh](scripts/smoke-test.sh) line 63. The sync request shape (`"mode": "auto"`, `includeDatasetExcerpts`, `constraints`) is in [query-request.json](modules/services/src/test/resources/examples/query-request.json).

## Experiment reproduction

```sh
scripts/run-experiment.sh --manifest experiments/manifests/<id>.json [--mode check|run] [--data-root DIR]
```

Human-run, not replayed. Source: [scripts/run-experiment.sh](scripts/run-experiment.sh) lines 81-82.

- **Prerequisite.** The script runs only a committed manifest with a committed human approval block (lines 26-43).
- **Manifests.** [a-emr-spark-min-capacity-dev](experiments/manifests/a-emr-spark-min-capacity-dev.json), [b-emr-spark-scaleout-dev](experiments/manifests/b-emr-spark-scaleout-dev.json), [d1-query-load-1task-dev](experiments/manifests/d1-query-load-1task-dev.json), [d2-scaling-observation-dev](experiments/manifests/d2-scaling-observation-dev.json), [e-retrieval-modes-dev](experiments/manifests/e-retrieval-modes-dev.json), [f-task-recovery-dev](experiments/manifests/f-task-recovery-dev.json), [h-hadoop-local-export](experiments/manifests/h-hadoop-local-export.json), [p16-offline-eval](experiments/manifests/p16-offline-eval.json).
- **Results.** Raw results: [experiments/results/raw/](experiments/results/raw/) (create-only). Derived: [experiments/results/derived/](experiments/results/derived/).
- **Older manifests.** The A, H, D1, D2, and F manifests refuse `--mode check` at HEAD after later collector changes. Reproduce them from their approval commits ([docs/agent-runs/phase-15/human-gate.md](docs/agent-runs/phase-15/human-gate.md) open item 4).
- **Cloud manifests.** Every manifest except H and P16 has `environment: cloud`, so it needs the live stack.
- **Write-up.** The evaluation is in [docs/evaluation.md](docs/evaluation.md) and [docs/report/evaluation/phase-16-evaluation.md](docs/report/evaluation/phase-16-evaluation.md).

**Evidence archive.** Human-run, not replayed. Source: [scripts/archive-evidence.sh](scripts/archive-evidence.sh) lines 46-48.

```sh
scripts/archive-evidence.sh [--commit SHA] [--data-root DIR] [--out DIR] [--with-cloudwatch --env dev|staging [--hours N]] [--upload-s3 s3://<bucket>/<prefix>]
```

## Cleanup path

Human-only. No agent fence allows the cleanup scripts. Not replayed: needs the live stack. Source: [scripts/cleanup.sh](scripts/cleanup.sh) lines 2-44.

```sh
scripts/cleanup.sh --env dev|staging|course [--mode list|plan-destroy] [--confirm-course-cleanup] [--var-file PATH] [--data-root DIR]
```

- **list** (the default) is a read-only inventory.
- **plan-destroy** is course only. It needs `--confirm-course-cleanup` and `cleanup_mode = true` already applied. It saves a destroy plan of the runtime stack and prints its sha256. A human reviews the plan and runs the printed apply outside Claude Code.
- **Refusals.** The wrapper refuses any argument that names storage, neptune-burst, `s3://`, or vectors. It also refuses a plan that deletes data resources.
- **Storage stack teardown.** This follows [infra/scripts/cleanup/storage-teardown-checklist.md](infra/scripts/cleanup/storage-teardown-checklist.md).
- **Neptune burst stack.** This follows [infra/scripts/cleanup/neptune-burst-destroy-checklist.md](infra/scripts/cleanup/neptune-burst-destroy-checklist.md).
- **Recorded state.** The runtime stack was torn down after the Phase 15 Saturday window, with a clean drift check ([docs/agent-runs/phase-15/human-gate.md](docs/agent-runs/phase-15/human-gate.md) line 11). The Neptune graph was deleted without a final snapshot (line 31). A before-and-after resource inventory file for the final cleanup is not recorded in the repository. The step-by-step procedure is in [docs/runbook.md](docs/runbook.md).

## Optional components not implemented

Each item was checked against the code or the archived evidence at this commit.

| Component | State | Evidence |
| --- | --- | --- |
| OpenSearch keyword or hybrid store | Not implemented. No adapter exists. `storage.opensearch.enabled = true` is refused with `StorageError.Unsupported`. | [modules/storage/src/main/scala/scholarchain/storage/opensearch/OpenSearchWiring.scala](modules/storage/src/main/scala/scholarchain/storage/opensearch/OpenSearchWiring.scala) lines 5-23; [docs/report/evaluation/phase-16-evaluation.md](docs/report/evaluation/phase-16-evaluation.md) line 120 |
| Real LLM adjudication in entity resolution | Not run. Only `FakeLlmClient` (`fake-deterministic-llm-v1`) is implemented. "No implementation in this module performs network calls." | [modules/entity-resolution/src/main/scala/scholarchain/er/llm/LlmClient.scala](modules/entity-resolution/src/main/scala/scholarchain/er/llm/LlmClient.scala) lines 8-11, 29-30, 89-90; [phase-16-evaluation.md](docs/report/evaluation/phase-16-evaluation.md) line 399; [Phase 15 gate](docs/agent-runs/phase-15/human-gate.md) open item 5 |
| Answer mode on the 37 benchmark questions | Not run (cost cap). The cost figure in the report is an estimate. | [phase-16-evaluation.md](docs/report/evaluation/phase-16-evaluation.md) lines 127 and 290; [Phase 16 gate](docs/agent-runs/phase-16/human-gate.md) open item 3 |
| Bedrock as LLM or embedding provider | Deferred. The Anthropic API and Voyage were approved by the instructor, and `bedrock` is rejected as a provider value. | [docs/agent-runs/phase-08/human-gate.md](docs/agent-runs/phase-08/human-gate.md) lines 24-27 |
| Hadoop on EMR with real data | Not implemented. `s3://` inputs are refused, and the bounded pipeline's `submit` is disabled in code. | [modules/hadoop/README.md](modules/hadoop/README.md) lines 30-33; [infra/scripts/pipeline/run-bounded-pipeline.sh](infra/scripts/pipeline/run-bounded-pipeline.sh) line 38 |
| CI workflow | Not implemented. `.github/workflows/` holds only `.gitkeep`. | `git ls-files .github` |
| Plots | Not generated. They are `.png.skipped` placeholders. | [phase-16-evaluation.md](docs/report/evaluation/phase-16-evaluation.md) line 140 |
| Diagnose scripts for incident-responder | None. `infra/scripts/diagnose/` holds only `.gitkeep`. | `git ls-files infra/scripts` |
| Remote Terraform state | Designed, not enabled (local backend) | [infra/terraform/runtime/versions.tf](infra/terraform/runtime/versions.tf) lines 23-47 |
| Experiment D2b | Drafted, not run | [docs/agent-runs/phase-15/human-gate.md](docs/agent-runs/phase-15/human-gate.md) line 32 |

## Known limitations

These carry the Phase 16 gate open items by link. The authoritative lists are:

- [Phase 16 human gate, "Open items" 1-10](docs/agent-runs/phase-16/human-gate.md). This includes:
  - the DRAFT benchmark status;
  - the blank human rating sheet;
  - answer mode not run;
  - pooled claim support resting on few distinct claims;
  - the Hadoop 361/0 versus 360/1 summary mismatch;
  - stratum-weighted ER metrics not recomputed;
  - `provenance.json` differing on regeneration;
  - scan literals not covering `s3vectors://` hosts;
  - the carried Phase 15 items;
  - the record-existence note.
- [Phase 15 human gate, "Open items" 1-15](docs/agent-runs/phase-15/human-gate.md). This includes:
  - B version 2 raw not published;
  - clock skew not measured;
  - unrecovered subagent reports;
  - real LLM adjudication not run;
  - round r2f not investigated.
- [Phase 14 human gate, "Open items" 1-15](docs/agent-runs/phase-14/human-gate.md). This includes:
  - the smoke check passing an answer whose only claim is unverified (item 7);
  - `rollback.sh --previous` picking a revision that never served traffic (item 8);
  - agent sessions able to reach AWS unless started with the `/dev/null` exports (item 12).
- [Phase 16 evaluation, section 5 "Negative results" and section 7 "Missing data"](docs/report/evaluation/phase-16-evaluation.md).

Further limitations stated in the repository:

- **No live stack.** It was torn down after Phase 15, so no query, deployment, or bounded pipeline replay is possible at this commit ([phase-15 gate](docs/agent-runs/phase-15/human-gate.md) line 11; [phase-16-evaluation.md](docs/report/evaluation/phase-16-evaluation.md) lines 141-142).
- **One runtime service.** The runtime stack defines a single ECS Fargate service ([infra/terraform/runtime/README.md](infra/terraform/runtime/README.md) line 12). The course baseline asks for "at least three independently deployable runtime services" ([docs/course/course-spec.md](docs/course/course-spec.md) line 2830). An instructor-approved deviation for this is not recorded.
- **Task-definition replacement.** Every plan replaces the ECS task definition ([infra/terraform/runtime/README.md](infra/terraform/runtime/README.md) lines 838-844).
- **LOCAL snapshot reads.** Filesystem races in LOCAL snapshot reads are an accepted local-only limit ([modules/services/README.md](modules/services/README.md) lines 80-112).
- **The fence is a guardrail.** The agent fence is not a security boundary. Its `KNOWN OPEN` gaps are listed in [docs/agents.md](docs/agents.md) section 6.
- **Experiment C.** It was replaced by the Phase 8 batch-ingestion evidence, an instructor-approved deviation ([phase-15 gate](docs/agent-runs/phase-15/human-gate.md) lines 29, 35-36).

## Agent catalog

There is one row per file in [.claude/agents/](.claude/agents/), 18 in all. The authoritative ownership table and escalation rules are in [docs/agents.md](docs/agents.md) sections 2-4. This catalog does not replace them.

- **Owned paths** come from `write_allow` and `write_deny` in [.claude/hooks/agent-policy.json](.claude/hooks/agent-policy.json).
- **Tools** come from the `tools:` frontmatter of each agent file.
- **Bash** is the agent's `bash_allow` entry. Every agent except code-reviewer also has the shared read-only `common_bash` set (ls, cat, grep, git status, diff, log, show, and others). code-reviewer has no Bash tool.
- **Verification commands** marked "human-run" or "not replayed" were not executed in Phase 17.
- **Expected final-report fields** for every agent start with the universal block in [docs/agents.md](docs/agents.md) section 8 (`STATUS`, `OWNER`, `WORK ORDER`, `FILES CREATED`, `FILES MODIFIED`, `COMMANDS RUN`, `TEST RESULTS`, `VALIDATION RESULTS`, `ASSUMPTIONS`, `RISKS`, `MANUAL ACTION REQUIRED`, `BLOCKED-ON OWNER`, `BLOCKED-ON EVIDENCE`, `NEXT GATE`). The role-specific fields that follow it are listed in the last column, from each agent file's "Report contract" section.

| Agent | Purpose | Owned artifact paths | Tool fence | Prerequisites | Example orchestrator instruction | Deterministic verification command | Role-specific report fields (after the section 8 block) |
| --- | --- | --- | --- | --- | --- | --- | --- |
| [factory-engineer](.claude/agents/factory-engineer.md) | Creates and maintains the agent system from the ratified authority matrix. Never self-ratifies. | `CLAUDE.md`, `docs/agents.md`, `.claude/agents/*`, `.claude/hooks/*`, `.claude/commands/*`, `.claude/settings.json`, `.mcp.json` | Read, Grep, Glob, Write, Edit, Bash. Bash: `python3 -m json.tool`, `bash -n`, `sh -n`, `zsh -n`, `.claude/hooks/` | bash, jq, python3 | `Use the factory-engineer agent to draft a constitutional diff that adds a mode_gated_scripts entry for a new pipeline script, pending human ratification.` | `.claude/hooks/validate-agents.sh --all` (human-run, not replayed) | Matrix basis; Changes; Privilege delta; Floor invariants; Audits; Validation; Full diff; Open questions and blockers; Ratification status |
| [build-engineer](.claude/agents/build-engineer.md) | sbt build structure, module edges, `sbt check` alias, scalafmt config, compose, packaging, `.gitignore` | `build.sbt`, `project/*` except `project/Versions.scala`, `.scalafmt.conf`, `compose.yaml`, `compose.yml`, `docker-compose*.y*ml`, `compose/*`, `packaging/*`, `.gitignore` | Read, Grep, Glob, Write, Edit, Bash. Bash: `sbt`, `scalafmt`, `docker compose` | JDK 17+, sbt, Docker | `Use the build-engineer agent to add a compile step for a new test configuration to the sbt check alias.` | `sbt check` | Task and scope; Changes; Module graph; Evidence; Gate result; Risks, follow-ups, escalations |
| [domain-engineer](.claude/agents/domain-engineer.md) | Shared domain records, identifiers, codecs, config contracts, `MatchCandidate`, `MatchDecision`, shared normalization | `modules/core/*` | Read, Grep, Glob, Write, Edit, Bash. Bash: `sbt`, `scalafmt` | JDK 17+, sbt | `Use the domain-engineer agent to add a schema-versioned field to the MatchDecision codec with a contract test.` | `sbt core/test` then `sbt check` | Task and scope; Changes; Contract impact; Evidence; Gate result; Downstream impact; Risks and escalations |
| [dataset-engineer](.claude/agents/dataset-engineer.md) | Dataset acquisition, manifest, schemas, samples, licenses, validation tests | `datasets/*` | Read, Grep, Glob, Write, Edit, Bash, WebFetch. Bash: `sbt`, `datasets/`, `python3 datasets/`, `python3 -I datasets/`, `curl`, `wget`, `gzip`, `gunzip`, `zcat`, `tar`, `unzip`, `aws s3 ls`, `aws s3 cp s3://` | python3, network for fetch scripts | `Use the dataset-engineer agent to add a checksum-verified sample for an existing dataset to datasets/dataset-manifest.yaml.` | `python3 -I datasets/tests/test_datasets.py` (not replayed) | Task and scope; Changes; Manifest delta; Evidence; Gate result; License concerns and escalations |
| [hadoop-engineer](.claude/agents/hadoop-engineer.md) | MapReduce parsing and normalisation, blocking, candidate features producing `MatchCandidate`, counters, rejects | `modules/hadoop/*` | Read, Grep, Glob, Write, Edit, Bash, aws-docs MCP. Bash: `sbt`, `scalafmt`, `infra/scripts/pipeline/emr-hadoop-smoke.sh` and `infra/scripts/pipeline/run-bounded-pipeline.sh` (modes plan and verify only, `--env dev` or `staging` required) | JDK 17+, sbt; uvx for aws-docs | `Use the hadoop-engineer agent to add a rejected-record reason and counter to J02 with a test, and rerun the local bounded run.` | `sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun samples"` (not replayed) | Task and scope; Changes; Run evidence; Tests; Gate result; Cost and scale notes, risks, escalations |
| [entity-resolution-engineer](.claude/agents/entity-resolution-engineer.md) | Scoring features, thresholds, decision production, LLM adjudication schema, gold-set evaluation, exact-identifier policy | `modules/entity-resolution/*` | Read, Grep, Glob, Write, Edit, Bash. Bash: `sbt`, `scalafmt` | JDK 17+, sbt | `Use the entity-resolution-engineer agent to recompute stratum-weighted precision and recall on review-queue-v1 and report them.` | `sbt entityResolution/test`; `sbt "entityResolution/runMain scholarchain.er.eval.Evaluation --labeling <tsv> --decisions <tsv> --strata <tsv> --out <json>"` (not replayed) | Task and scope; Changes; Policy delta; Evaluation; Gate result; Risks and escalations |
| [spark-engineer](.claude/agents/spark-engineer.md) | Graph construction, graph analytics, evidence-path generation | `modules/spark/*` | Read, Grep, Glob, Write, Edit, Bash, aws-docs MCP. Bash: `sbt`, `scalafmt`, `spark-submit` (no cluster targets) | JDK 17+, sbt; uvx for aws-docs | `Use the spark-engineer agent to add an output invariant test for COAUTHORED_WITH pair consolidation.` | `sbt sparkAnalytics/test` | Task and scope; Changes; Run evidence; Tests; Gate result; Cost and scale notes, risks, escalations |
| [storage-engineer](.claude/agents/storage-engineer.md) | Loaders and adapters for S3, Neptune, DynamoDB, S3 Vectors (OpenSearch gate only) | `modules/storage/*` | Read, Grep, Glob, Write, Edit, Bash, aws-docs MCP. Bash: `sbt`, `scalafmt` | JDK 17+, sbt; Docker for DockerTest | `Use the storage-engineer agent to add a contract test for idempotent DynamoDB upserts of query audit records.` | `sbt storage/test`; opt-in `sbt storage/DockerTest/test` | Task and scope; Changes; Adapter contract delta; Evidence; Gate result; Risks, cost notes, escalations |
| [rag-engineer](.claude/agents/rag-engineer.md) | Query planning, retrieval fusion, evidence bundles, prompts, claim verification | `modules/rag/*` | Read, Grep, Glob, Write, Edit, Bash, aws-docs MCP. Bash: `sbt`, `scalafmt` | JDK 17+, sbt; uvx for aws-docs | `Use the rag-engineer agent to make claim verification reject an answer whose only claim is an unverified dataset excerpt, with a feature test.` | `sbt rag/test` | Task and scope; Changes; Evaluation; Evidence; Gate result; Risks and escalations |
| [service-engineer](.claude/agents/service-engineer.md) | REST models, routes, validation and error mapping, health checks, runtime composition | `modules/services/*` | Read, Grep, Glob, Write, Edit, Bash. Bash: `sbt`, `scalafmt` | JDK 17+, sbt | `Use the service-engineer agent to add a request example and contract case for GET /v1/explain/{queryId} errors.` | `sbt services/test` then `sbt check` | Task and scope; Changes; API delta; Evidence; Gate result; Security flags, risks, escalations |
| [test-engineer](.claude/agents/test-engineer.md) | Cross-module and adversarial test project | `tests/*` | Read, Grep, Glob, Write, Edit, Bash. Bash: `sbt`, `scalafmt` | JDK 17+, sbt | `Use the test-engineer agent to run sbt check on the final tree and report exact passed, failed, and skipped counts.` | `sbt tests/test`; `sbt check` | Task and scope; Changes; Results; Evidence; Gate result (exact counts); Suspected owners |
| [code-reviewer](.claude/agents/code-reviewer.md) | Read-only review of a diff, branch, or PR. Returns the verdict as its final message. | none (writes nothing) | Read, Grep, Glob, read-only github MCP PR tools. No Bash, no Write or Edit. | Docker and `SCHOLARCHAIN_GITHUB_READONLY_PAT` for the github MCP (optional) | `Use the code-reviewer agent to review the diff from 8e038d3 to HEAD for ownership violations, missing provenance, and secret exposure.` | N/A (read-only verdict, no Bash tool) | Scope reviewed; Verdict; Findings; Verification; Ownership and boundary audit; Escalations |
| [infra-engineer](.claude/agents/infra-engineer.md) | Terraform, deploy, smoke, rollback, pipeline, cleanup scripts, `scripts/` wrappers, CI workflows | `infra/terraform/*`, `infra/scripts/*`, `scripts/*`, `.github/workflows/*` | Read, Grep, Glob, Write, Edit, Bash, terraform registry MCP, aws-api MCP (read-only), aws-docs MCP. Bash: `terraform fmt` (`-check` only), `terraform validate`, `terraform init -backend=false`, `terraform version`, `tfsec`, `checkov`, `trivy config`, `shellcheck`, `bash -n`, `sh -n`, `aws sts get-caller-identity` | Terraform >= 1.9.0, shellcheck, a scanner; Docker and uvx for MCP; read-only AWS profile | `Use the infra-engineer agent to fix the perpetual ECS task-definition replacement in infra/terraform/runtime and report the plan command for the human.` | `terraform -chdir=infra/terraform/runtime validate`; `trivy config --quiet --skip-dirs infra/terraform/runtime/.terraform --skip-dirs infra/terraform/runtime/env --skip-dirs infra/terraform/runtime/terraform.tfstate.d infra/terraform/runtime` (form pinned in [docs/agents.md](docs/agents.md) section 6; not replayed) | Task and scope; Changes; Plan request; Evidence; Security and cost flags; Gate result; Escalations |
| [deploy-engineer](.claude/agents/deploy-engineer.md) | Runs approved deploy, smoke, and planned-rollback scripts in dev or staging. Writes deployment and release records. | `records/deployments/*`, `records/releases/*` | Read, Grep, Glob, Write, Edit, Bash, aws-api MCP (read-only), aws-docs MCP. Bash: `infra/scripts/deploy/` (not `plan.sh`), `infra/scripts/smoke/`, `infra/scripts/rollback/`, `curl`; `--env dev` or `staging` only; no `--base-url` | A human-applied approved plan, a clean tree, read-only AWS access | `Use the deploy-engineer agent to run the verify phase and free smoke test for dev at HEAD and write the deployment record.` | `infra/scripts/smoke/smoke-test.sh --env dev` (not replayed: needs the live stack) | Task and scope; Gates; Execution; Smoke results; Rollback; Records written; Outcome and escalations |
| [experiment-engineer](.claude/agents/experiment-engineer.md) | Experiment manifests, harnesses, load tests, collectors, immutable raw results | `experiments/*` (`experiments/results/raw/*` create-only), `load-tests/*` | Read, Grep, Glob, Write, Edit, Bash. Bash: `sbt`, `experiments/`, `load-tests/`, `python3 experiments/`, `python3 load-tests/` (also `-I`), `k6 run`, `k6 inspect` | python3; k6 for load tests; a committed, human-approved manifest | `Use the experiment-engineer agent to draft a manifest for the 37-question answer-mode run with a cost estimate, for human approval.` | `scripts/run-experiment.sh --manifest experiments/manifests/<id>.json --mode check` (human-run, not replayed) | Task and scope; Manifest; Runs; Results; Evidence; Gate result (REPRODUCIBLE or not); Cost and scale notes |
| [documentation-engineer](.claude/agents/documentation-engineer.md) | README, docs, final report, diagrams, demo script, from evidence only | `README.md`, `docs/*` except `docs/agents.md`, `docs/agent-runs/*`, `docs/incidents/*`; `reports/*`, including `reports/final-report.md` (am-5; [.claude/hooks/agent-policy.json](.claude/hooks/agent-policy.json) line 124, [docs/agents.md](docs/agents.md) line 33) | Read, Grep, Glob, Write, Edit, Bash. Bash: `sbt`, `lychee`, `markdown-link-check`, `mmdc` | lychee or markdown-link-check (neither installed at this commit, so links are checked by hand) | `Use the documentation-engineer agent to update docs/runbook.md from infra/scripts usage text and check every link.` | `lychee README.md docs` (tool not installed; manual link check used) | Task and scope; Changes; Evidence map; Command replay; Link check; Gate result; Gaps |
| [incident-responder](.claude/agents/incident-responder.md) | Declared-incident triage, read-only diagnosis, bounded recovery by approved rollback or smoke scripts | `docs/incidents/*` | Read, Grep, Glob, Write, Edit, Bash, aws-api MCP (read-only), aws-docs MCP. Bash: `infra/scripts/rollback/`, `infra/scripts/smoke/`, `infra/scripts/diagnose/`, `curl`; `--env dev` or `staging` only | A declared incident, read-only AWS access | `Use the incident-responder agent to triage the staging 5xx alarm read-only and write the incident timeline.` | `infra/scripts/smoke/smoke-test.sh --env staging` (not replayed: needs the live stack) | Incident ID and severity; Timeline; Diagnosis; Actions taken; Current status; Escalations; Follow-ups and report path |
| [dependency-updater](.claude/agents/dependency-updater.md) | Patch and minor version bumps in the ledger, advisory review | `project/Versions.scala`, `records/dependency-updates/*` | Read, Grep, Glob, Write, Edit, Bash, read-only github MCP release and advisory tools. Bash: `sbt`, `osv-scanner`, `trivy fs` (not at the repository root) | JDK 17+, sbt; osv-scanner or trivy; Docker and the PAT for the github MCP | `Use the dependency-updater agent to bump the AWS SDK patch version in project/Versions.scala and record the advisory review.` | `sbt check` | Task and scope; Version table; Advisories; Evidence; Gate result; Report path and escalations |

The slash commands (`/deploy`, `/rollback`, `/incident`, `/run-pipeline`, `/experiment`) are in [.claude/commands/](.claude/commands/). Only a human can start them (`disable-model-invocation: true`; [docs/agents.md](docs/agents.md) section 3.1).

**How a final report is preserved.** The agent returns its report to the orchestrator. The human copies it verbatim into `docs/agent-runs/phase-NN/` and commits it ([docs/agent-runs/README.md](docs/agent-runs/README.md)).

## Reproducing the agentic workflow

None of these steps was replayed by the documentation-engineer. They describe the procedure, and every command is human-run.

1. **Clone and check out.** Clone the repository and check out the submitted tag, final-submission.
   ```sh
   git clone https://github.com/mananpGit/scholarchain.git scholarchain
   git -C scholarchain checkout final-submission
   ```
2. **Install the tools.** Install the Claude Code client version recorded in [docs/version-record.md](docs/version-record.md). A human ran `claude --version` on 2026-11-30 and saw `2.1.332 (Claude Code)`. Also install the local toolchain in [Prerequisites](#prerequisites): JDK 17+, sbt 1.12.15, Docker, Terraform >= 1.9.0, AWS CLI v2, jq, python3, shellcheck, uv/uvx.
   - Check each one with `java -version`, `sbt --version`, `docker --version`, `terraform version`, `aws --version`, `uvx --version`, and `claude --version`.
3. **Configure environment variables.** Set only the names in [docs/agents.md](docs/agents.md) section 7, and never put a value in the repository:
   - `SCHOLARCHAIN_GITHUB_READONLY_PAT`: a fine-grained read-only PAT, for the `github` MCP server;
   - `SCHOLARCHAIN_AWS_READONLY_PROFILE`: a read-only AWS profile, for `aws-api`;
   - `AWS_REGION`.

   Project MCP servers need per-user approval on first use (`enableAllProjectMcpServers` is `false`). For an offline replay, leave `aws-api` unapproved.
4. **Start Claude Code from the repository root.** Without AWS credentials, so agent sessions cannot reach AWS through the default profile ([docs/agent-runs/phase-14/human-gate.md](docs/agent-runs/phase-14/human-gate.md) lines 29 and 49):
   ```sh
   cd scholarchain
   AWS_SHARED_CREDENTIALS_FILE=/dev/null AWS_CONFIG_FILE=/dev/null claude
   ```
5. **Confirm the constitution is loaded.**
   - [CLAUDE.md](CLAUDE.md) is project memory, and it imports [docs/agents.md](docs/agents.md).
   - [.claude/settings.json](.claude/settings.json) registers the hooks in [.claude/hooks/](.claude/hooks/) (`dangerous-command-guard.sh`, `agent-fence.sh`, `secret-guard.sh`, `scala-format.sh`, `validate-agents.sh`, `test-stop.sh`, plus the policy `agent-policy.json`).
   - [.mcp.json](.mcp.json) defines `github`, `aws-api`, `aws-docs`, and `terraform`.
   - The 18 subagents in [.claude/agents/](.claude/agents/) are discoverable. In Claude Code, use `/agents` to list subagents, `/mcp` to list MCP servers, and `/hooks` to list hooks.
6. **Run the safe agent validation and the dangerous-command probe.**
   ```sh
   .claude/hooks/validate-agents.sh --all
   ```
   This is human-run (or the orchestrator, which has it in its allowlist), and it was not replayed here. It checks:
   - frontmatter, collisions, orphans, and one-writer probes;
   - the tfstate and tfvars deny rules;
   - the fence and guard probes, including human-only EMR submission, environment gates, `--base-url`, Terraform state reads, and recursive reads.

   Unresolved gaps print as `KNOWN OPEN` ([docs/agents.md](docs/agents.md) section 6, "Validator" row).
7. **Replay a phase.** For the phase to be replayed:
   - open a fresh Claude Code session (or `/clear`);
   - copy the exact work order from `docs/agent-runs/phase-NN/prompt.md` (for example [docs/agent-runs/phase-02/prompt.md](docs/agent-runs/phase-02/prompt.md), which begins "Use the build-engineer agent to ...");
   - tell the orchestrator to use the named owning subagent.
8. **Run the review and test gates.** After the owning subagent returns, invoke `test-engineer` or `code-reviewer` exactly when the phase record shows it was required. The record shows this through files such as `test-report.md`, `review-report*.md`, `code-reviewer-report.md`, and `test-engineer-report.md` in that phase folder; the per-phase inventory is in [docs/deliverables.md](docs/deliverables.md).
9. **Route BLOCKED-ON findings.** Send each BLOCKED-ON finding through the orchestrator to the artifact owner in [docs/agents.md](docs/agents.md) section 2. Never edit another owner's files directly; the agent fence refuses it.
10. **Compare with the archive.** Compare the reproduced report, tests, and diff with the archived phase evidence: `agent-report.md` and the other reports, `human-gate.md`, and the accepted commit in `commit.txt` (`git diff <accepted-commit> HEAD`). Wording need not be byte-identical. Required artifacts, contracts, tests, safety gates, and observable results must match.
11. **Start fresh for the next phase.** Use a fresh session before the next phase, so the ratified repository state, not stale conversation context, is its starting point.

**Bounded reproduction exercise.** This needs no cloud environment. It was not replayed.

1. Run step 6 (`validate-agents.sh --all`).
2. Create a branch at the Phase 1 accepted commit. It is recorded in [docs/agent-runs/phase-01/commit.txt](docs/agent-runs/phase-01/commit.txt) as `5ab7a7814c61515265cb0fb4c0bbd2ec231ae44f`.
   ```sh
   git switch -c replay-phase-02 5ab7a7814c61515265cb0fb4c0bbd2ec231ae44f
   ```
3. In a fresh session, paste [docs/agent-runs/phase-02/prompt.md](docs/agent-runs/phase-02/prompt.md), the build-engineer skeleton phase.
4. Run `sbt check`.
5. Compare the result with [docs/agent-runs/phase-02/agent-report.md](docs/agent-runs/phase-02/agent-report.md) and with `git diff c88691d8bfe0bdcfb48c963daa64b77d0f6eb273` (the Phase 2 accepted commit).

The hooks at that commit are the Phase 1 versions, not today's.

## Deliverables, report and video

- **Deliverable index and submission checklist:** [docs/deliverables.md](docs/deliverables.md).
- **Version record:** [docs/version-record.md](docs/version-record.md).
- **Final report:** [reports/final-report.md](reports/final-report.md).
- **Release manifest:** [docs/release-manifest.md](docs/release-manifest.md) (commit, image digests, plan checksum, dataset checksums, run IDs, prompt and model versions, test counts, artifact checksums, toolchain).
- **Demonstration video:** https://youtu.be/QeE0qAaYfmY (unlisted YouTube; the live API part is footage from the 2026-11-28 window). The demo script is [docs/demo-script.md](docs/demo-script.md).
- **Deployed application:** none. The stack was torn down after Phase 15.
- **Archived experiment results:** [experiments/results/raw/](experiments/results/raw/), [experiments/results/derived/](experiments/results/derived/).
- **Phase 17 record:** `docs/agent-runs/phase-17/` is the human's record. Agents do not write it.

## Command replay record

These are the commands the documentation-engineer ran while writing this README (Phase 17, batch A).

| Command | Exit code | Observed output used here |
| --- | --- | --- |
| `sbt --version` | 0 | `sbt version in this project: 1.12.15`, `sbt runner version: 2.0.11` |
| `sbt projects` | 0 | `welcome to sbt 1.12.15 (Eclipse Adoptium Java 17.0.20)`; projects core, entityResolution, hadoop, rag, scholarchain (root), services, sparkAnalytics, storage, tests |
| `which terraform aws docker uv uvx claude java jq python3 shellcheck lychee markdown-link-check scalafmt k6` | 1 | All found except lychee, markdown-link-check, scalafmt (standalone), and k6 |

Every other command in this README is **not replayed**, for one of these reasons:

- it is `sbt check`, which test-engineer ran in Phase 17 step 2 (exit 0; results under [Build commands](#build-commands));
- it is outside the documentation-engineer allowlist (scripts under `scripts/` and `infra/scripts/`, `validate-agents.sh`, terraform, python3);
- it needs the live stack.

## Link check

Manual link check, no tool: neither lychee nor markdown-link-check is installed (`which` above). Every relative link in this file was checked by hand against the working tree at the commit above.

`reports/final-report.md` was written in the final Phase 17 documentation step and existed at the final re-check.

`docs/release-manifest.md` was written in Phase 17 step 3 and existed at the step 3 re-check.

`docs/architecture.md`, `docs/data-lineage.md`, `docs/api.md`, `docs/service-limits.md`, `docs/threat-model.md`, `docs/evaluation.md`, `docs/runbook.md`, and `docs/demo-script.md` are written by parallel Phase 17 documentation-engineer runs. All eight existed at the final check. This file checks only that they exist, not what they contain.
