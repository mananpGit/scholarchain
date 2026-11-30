# ScholarChain version record

This record lists the tool versions needed to replay the ScholarChain agentic workflow and build (course-spec.md:816). Owner: documentation-engineer.

- **Commit described.** `1782097130f48f2e62c8cb276963dd446c3c1564` (`main`).
- **Observed values.** A value marked **observed** comes from a command the documentation-engineer ran in Phase 17. Its exit code is in [Commands run](#commands-run).
- **Pinned values.** A value marked **pinned** comes from a committed file.
- **Human-run values.** A value marked **human-run, 2026-11-30** comes from a command the human ran in the Phase 17 session on 2026-11-30 and reported to the orchestrator. The agent did not run it.
- **Missing values.** A value only a human-run command can show, and which the human has not yet reported, is written as "not recorded: pending human-run command", and the command is listed in [Commands for the human](#commands-for-the-human).

## Claude Code and models

| Item | Value | Source |
| --- | --- | --- |
| Claude Code client version | 2.1.332 (Claude Code) (human-run, 2026-11-30) | `claude --version`, run by the human. This is the Phase 17 client. No phase record states the client version used in Phases 00-16: a search of `docs/agent-runs/` for client-version strings found none. |
| Model, Phase 17 orchestrator session | Opus 5.5 (`claude-opus-5-5`) | Phase 17 work order (orchestrator statement). The documentation-engineer subagent that wrote this file also ran as `claude-opus-5-5`. |
| Model, Phases 00-16 | not recorded | No phase record under `docs/agent-runs/` states the orchestrator or subagent model. A search for model names found only the runtime generation model below. |
| Project-level model pin | none | `.claude/settings.json` has no `model` key (observed, `jq` over the file). No `.claude/agents/*.md` frontmatter has a `model:` line (observed, `head` of every agent file). |
| Runtime generation model (the service, not the agents) | `claude-sonnet-5-5` in the Phase 14 paid smoke and in the Phase 15 D1 runs | [docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 13; the `modelId` field in both D1 raw `results.jsonl` files (see [docs/release-manifest.md](release-manifest.md) section 7). It is set through the Terraform variable `generation_model_id` ([infra/terraform/runtime/variables.tf](../infra/terraform/runtime/variables.tf) line 342), whose value lives in the git-ignored tfvars. |
| Runtime embedding model | `voyage-4-lite` | [experiments/retrieval-modes/benchmark-v1.json](../experiments/retrieval-modes/benchmark-v1.json) line 55 |
| Fake ER adjudicator | `fake-deterministic-llm-v1` (no real LLM) | [modules/entity-resolution/src/main/scala/scholarchain/er/llm/LlmClient.scala](../modules/entity-resolution/src/main/scala/scholarchain/er/llm/LlmClient.scala) line 90 |

## JVM, build, and Scala

| Item | Value | Source |
| --- | --- | --- |
| JVM running sbt | Eclipse Adoptium Java 17.0.20 (observed) | `sbt projects` output line `welcome to sbt 1.12.15 (Eclipse Adoptium Java 17.0.20)`. `java` on PATH resolves to an SDKMAN `17.0.20-tem` install (observed, `which java`). |
| `java -version` | `openjdk version "17.0.20" 2026-07-21`; `OpenJDK Runtime Environment Temurin-17.0.20+8 (build 17.0.20+8)` (human-run, 2026-11-30) | `java -version`, run by the human (it is not in the documentation-engineer allowlist). Consistent with the JVM sbt reports above. |
| Java release target | 17 (pinned) | `Versions.javaRelease` in [project/Versions.scala](../project/Versions.scala). sbt refuses to load on an older JDK ([build.sbt](../build.sbt) lines 520-533). |
| Container Java runtime | `eclipse-temurin:17.0.20.1_1-jre-noble`, digest-pinned (pinned) | `Versions.javaRuntimeImage` in [project/Versions.scala](../project/Versions.scala) |
| sbt | 1.12.15 (pinned, and observed) | [project/build.properties](../project/build.properties); `sbt --version`: `sbt version in this project: 1.12.15` |
| sbt runner script | 2.0.11 (observed) | `sbt --version`: `sbt runner version: 2.0.11` |
| Scala | 3.3.9 (pinned) | `Versions.scala3` in [project/Versions.scala](../project/Versions.scala) |
| scalafmt | 3.11.5 (pinned) | `Versions.scalafmt` and the `version` line of [.scalafmt.conf](../.scalafmt.conf). `checkVersionLedger` fails if they drift. A standalone `scalafmt` binary is not on PATH (observed). |
| sbt-scalafmt plugin | 2.6.2 (pinned) | [project/plugins.sbt](../project/plugins.sbt), `Versions.sbtScalafmt` |
| sbt-assembly plugin | 2.5.0 (pinned) | [project/plugins.sbt](../project/plugins.sbt), `Versions.sbtAssembly` |

Library versions, all pinned in [project/Versions.scala](../project/Versions.scala):

| Library | Version |
| --- | --- |
| upickle | 4.4.3 |
| typesafe config | 1.4.9 |
| slf4j | 2.0.20 |
| logback | 1.5.38 |
| munit | 1.3.6 |
| Hadoop | 3.4.2 (Provided) |
| Spark | 4.1.1 (Provided) |
| AWS SDK v2 | 2.57.8 |
| DuckDB JDBC | 2.0.0.1 |
| Testcontainers | 2.0.5 |

The test images `amazon/dynamodb-local:3.3.2` and `testcontainers/ryuk:0.14.0` are digest-pinned in the same file.

## Terraform and AWS

| Item | Value | Source |
| --- | --- | --- |
| Terraform `required_version` | `>= 1.9.0` in all three stacks (pinned) | [infra/terraform/runtime/versions.tf](../infra/terraform/runtime/versions.tf) line 14; [infra/terraform/storage/versions.tf](../infra/terraform/storage/versions.tf) line 15; [infra/terraform/neptune-burst/versions.tf](../infra/terraform/neptune-burst/versions.tf) line 6 |
| AWS provider | `hashicorp/aws = 6.73.0` in all three stacks (pinned) | the same three files |
| Terraform binary version | Terraform v1.16.6 on darwin_arm64 (human-run, 2026-11-30) | `terraform version`, run by the human. It satisfies `required_version >= 1.9.0` in the three stacks' `versions.tf` (row above). |
| AWS CLI | aws-cli/2.38.3 Python/3.14.6 Darwin/27.2.0 script-exe/arm64 (human-run, 2026-11-30) | `aws --version`, run by the human. Scripts require AWS CLI v2 (for example [scripts/plan.sh](../scripts/plan.sh) line 21). |
| Region of the recorded deployment | us-east-2 | [records/releases/phase14-dev-77d3376.md](../records/releases/phase14-dev-77d3376.md) |

## Other tools

| Item | Value | Source |
| --- | --- | --- |
| Docker | not recorded: pending human-run command (`docker --version`) | A `docker` executable is on PATH (observed). |
| uv / uvx | not recorded: pending human-run command (`uv --version`, `uvx --version`) | Both are on PATH (observed, `/opt/homebrew/bin`). [docs/agents.md](agents.md) section 7 says "not currently installed", which was written when that section was drafted. |
| jq | not recorded: pending human-run command (`jq --version`) | On PATH (observed). `scripts/run-experiment.sh` "was written against jq 1.7.1" ([scripts/run-experiment.sh](../scripts/run-experiment.sh) line 45). |
| python3 | not recorded: pending human-run command (`python3 --version`) | On PATH (observed) |
| shellcheck | not recorded: pending human-run command (`shellcheck --version`) | On PATH (observed) |
| k6 | not installed (observed, `which k6`) | used by `load-tests/` |
| lychee, markdown-link-check | not installed (observed) | Phase 17 link checks are manual |

## MCP servers (pinned in .mcp.json)

| Server | Package or image | Source |
| --- | --- | --- |
| github | `ghcr.io/github/github-mcp-server:v2.0.3@sha256:250bc6ce…1132` (Docker) | [.mcp.json](../.mcp.json), [docs/agents.md](agents.md) section 7 |
| aws-api | `awslabs.aws-api-mcp-server@1.5.6` (uvx) | same |
| aws-docs | `awslabs.aws-documentation-mcp-server@1.2.3` (uvx) | same |
| terraform | `hashicorp/terraform-mcp-server:1.4.1@sha256:11dd418b…9d80` (Docker) | same |

The environment-variable names these servers use are in [docs/agents.md](agents.md) section 7. No value is recorded here.

## Commands run

These were run by the documentation-engineer in Phase 17, from the repository root.

| Command | Exit code |
| --- | --- |
| `sbt --version` | 0 |
| `sbt projects` | 0 |
| `which terraform aws docker uv uvx claude java jq python3 shellcheck lychee markdown-link-check scalafmt k6` | 1 (some tools not found, as listed above) |
| `jq '{model, keys: keys, hooks: ...}' .claude/settings.json` | 0 |

## Commands for the human

The human ran `claude --version`, `java -version`, `terraform version`, and `aws --version` on 2026-11-30; their output is in the tables above. These remain. Run them from the repository root and paste the output into this record:

```sh
docker --version
uv --version
uvx --version
jq --version
python3 --version
shellcheck --version
```

## Link check

Manual link check, no tool. Every relative link in this file was checked by hand against the working tree.
