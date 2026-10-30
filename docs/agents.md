# ScholarChain agent system

Owner: `factory-engineer`. This file is constitutional. Changes are proposed as diffs and take effect only after human ratification and a session restart.

Source of truth: authority matrix **am-1** (course specification, provided by the human as "Human Input - Ratification"), as amended by **am-2** (MatchDecision ownership in core, and the dataset manifest path `datasets/dataset-manifest.yaml`). Where am-1 uses a fuzzy phrase, the concrete path below is a factory-engineer proposal and is marked **[proposed]** until ratified.

## 1. Orchestration model

- The **orchestrator** is the main Claude Code session. It is the only router. It reads this file, picks the owning agent, and invokes it with one-run task details in the prompt.
- **Subagents do not invoke one another.** No agent definition grants the `Agent`/`Task` tool. A subagent that needs work outside its territory stops, declines that part, and names the owning agent in its report. The orchestrator then routes it.
- The orchestrator does not author artifacts. The agent fence gives it no write territory. It may run read-only inspection, `sbt`, and git staging, commit, and push (force push stays denied), and the permission system asks the human each time.
- Built-in agent types without a policy entry (for example Explore, Plan, general-purpose) get the `__default__` fence: read-only Bash and no writes.

## 2. Ownership table

| Agent | Creates and owns (concrete paths) | Must not do | Primary gate | Tools |
| --- | --- | --- | --- | --- |
| `factory-engineer` | `CLAUDE.md`, `docs/agents.md`, `.claude/agents/*`, `.claude/hooks/*`, `.claude/commands/*`, `.claude/settings.json`, `.mcp.json` | Application, data, build, infrastructure, or deployment work | Human constitutional ratification and code review | Read, Grep, Glob, Write, Edit, Bash |
| `build-engineer` | `build.sbt`, `project/**` except `project/Versions.scala`, `.scalafmt.conf`, `compose.yaml`, `compose.yml`, `docker-compose*.y*ml`, `compose/**`, `packaging/**`, `.gitignore` | Application source, version-only maintenance, Terraform, deployment | `sbt check` and code review | Read, Grep, Glob, Write, Edit, Bash |
| `domain-engineer` | `modules/core/**` (shared domain records, stable identifiers, serialization contracts, configuration contracts, the shared `MatchDecision` record, `MatchOutcome` enum, decision ID and codec, and their tests) | Dataset retrieval, distributed jobs, storage adapters, service routes, infrastructure | Contract tests, `sbt check`, code review | Read, Grep, Glob, Write, Edit, Bash |
| `dataset-engineer` | `datasets/**`: `datasets/dataset-manifest.yaml`, `datasets/scripts/**`, `datasets/schemas/**`, `datasets/licenses/**`, `datasets/samples/**`, `datasets/tests/**` | Hadoop analytics, Spark analytics, entity-match policy | Dataset validation tests and manifest review | Read, Grep, Glob, Write, Edit, Bash, WebFetch |
| `hadoop-engineer` | `modules/hadoop/**` (MapReduce jobs, counters, rejected-record formats, unit and integration tests) | Spark jobs, storage clients, service APIs | Local or EMR sample run and deterministic output checks | Read, Grep, Glob, Write, Edit, Bash, aws-docs |
| `entity-resolution-engineer` | `modules/entity-resolution/**` (blocking keys, match features and feature names, thresholds, calibration tools, how decisions are produced, the LLM adjudication JSON schema, gold-set evaluation) | Graph analytics, API synthesis, infrastructure, defining a second match-decision record (the `MatchDecision` record, `MatchOutcome` enum, decision ID, and codec live in `modules/core`) | Gold-set evaluation and match-policy review | Read, Grep, Glob, Write, Edit, Bash |
| `spark-engineer` | `modules/spark/**` (graph construction, graph analytics, evidence-path generation) | Hadoop parser ownership, runtime API, Terraform | Spark tests, sample run, output invariants | Read, Grep, Glob, Write, Edit, Bash, aws-docs |
| `storage-engineer` | `modules/storage/**` (loaders and adapters for S3, Neptune, DynamoDB, S3 Vectors, optional OpenSearch) | Terraform, answer synthesis, runtime HTTP routes | Contract tests and bounded load test | Read, Grep, Glob, Write, Edit, Bash, aws-docs |
| `rag-engineer` | `modules/rag/**` (query plans, retrieval fusion, evidence bundles, prompts, claim verification) | HTTP transport, cloud deployment, dataset acquisition | Retrieval and groundedness evaluation | Read, Grep, Glob, Write, Edit, Bash, aws-docs |
| `service-engineer` | `modules/services/**` (REST models, routes, health checks, runtime composition) | Hadoop and Spark algorithms, Terraform, agent constitution | API tests and `sbt check` | Read, Grep, Glob, Write, Edit, Bash |
| `test-engineer` | `tests/**` (the cross-module and adversarial sbt test project) **[proposed: the "designated test source trees" are exactly `tests/**`]** | Production implementation, including edits to any `modules/*/src/**` | Exact pass and fail report; no production edits | Read, Grep, Glob, Write, Edit, Bash |
| `code-reviewer` | Nothing. Review reports are returned to the orchestrator as the agent's final message, never written to disk. | Any write or edit | Read-only verified verdict | Read, Grep, Glob, github (read-only PR tools) |
| `infra-engineer` | `infra/terraform/**`, `infra/scripts/**` (deploy, smoke, rollback, pipeline, diagnose, reproduction, cleanup scripts), `.github/workflows/**` | `terraform apply`, live deployment, application source | Format, validate, plan, script syntax checks, security scan, human approval | Read, Grep, Glob, Write, Edit, Bash, terraform (registry), aws-api (read-only), aws-docs |
| `deploy-engineer` | `records/deployments/**`, `records/releases/**` **[proposed paths]** | Authoring Terraform or deployment scripts | Approved plan, clean tree, smoke tests, rollback gate | Read, Grep, Glob, Write, Edit, Bash, aws-api (read-only), aws-docs |
| `experiment-engineer` | `experiments/**` (including `experiments/manifests/**` and create-only `experiments/results/raw/**`), `load-tests/**` | Altering production algorithms to improve reported results | Reproducible run and immutable raw results | Read, Grep, Glob, Write, Edit, Bash |
| `documentation-engineer` | `README.md`, `docs/**` except `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**`. Final report `docs/report/**`, diagrams `docs/diagrams/**`, demo script `docs/demo/**` **[proposed paths]** | Inventing results or changing implementation | Link check, command replay, evidence review | Read, Grep, Glob, Write, Edit, Bash |
| `incident-responder` | `docs/incidents/**` (incident timelines and diagnosis reports) | Schema changes, destructive data repair, infrastructure authorship | Human escalation for data, security, or destructive actions | Read, Grep, Glob, Write, Edit, Bash, aws-api (read-only), aws-docs |
| `dependency-updater` | `project/Versions.scala` (the approved dependency ledger), `records/dependency-updates/**` **[proposed paths]** | Build structure, application features, major upgrades without approval | `sbt check`, vulnerability review, code review | Read, Grep, Glob, Write, Edit, Bash, github (read-only release and advisory tools) |

The machine-readable form of this table is `.claude/hooks/agent-policy.json`. `.claude/hooks/validate-agents.sh --all` checks the two against each other and runs the one-writer probes.

### 2.1 Resolutions of fuzzy matrix phrases [proposed]

| am-1 phrase | Concrete path | Rationale |
| --- | --- | --- |
| shared domain records, stable identifiers, serialization and configuration contracts | inside `modules/core/**` | One owner (domain-engineer). Other modules consume them and never redefine them. |
| dataset manifest | `datasets/dataset-manifest.yaml` (the course specification's name, ratified in am-2) | Inside dataset-engineer's `datasets/**`. |
| local compose files | `compose.yaml`, `compose.yml`, `docker-compose*.yml`/`.yaml`, `compose/**` | Root-level build-engineer files. |
| packaging | `packaging/**` (Dockerfiles, assembly configs) | Keeps container files out of module trees. |
| designated test source trees | `tests/**` only | Module unit, contract, and integration tests under `modules/<m>/src/test/**` and `src/it/**` belong to the module owner, because CLAUDE.md requires feature tests with every behaviour change, and the matrix lists "Hadoop integration tests" and "contract tests" under the module owners. test-engineer owns the separate cross-module and adversarial project under `tests/`. No overlap. |
| approved dependency ledger | `project/Versions.scala`: a single Scala object containing only `val <lib> = "<version>"` entries | A separate file instead of a shared-file exception. build-engineer owns `project/Dependencies.scala` (coordinates, structure) and references `Versions.<lib>`. dependency-updater changes version values only. A new library needs build-engineer to add the coordinate and dependency-updater to add the version key, both routed by the orchestrator. |
| dependency update reports | `records/dependency-updates/**` | Kept out of `docs/**` to avoid overlap with documentation-engineer. |
| deployment execution reports and release records | `records/deployments/**`, `records/releases/**` | As above. |
| deployment, smoke-test, reproduction, cleanup scripts | `infra/scripts/{deploy,smoke,rollback,pipeline,diagnose,reproduce,cleanup}/**` | Authored by infra-engineer and executed by others only through the fence's approved-script prefixes. |
| experiment manifests, raw result collectors | `experiments/manifests/**`, `experiments/collectors/**`, raw outputs in `experiments/results/raw/**` (create-only) | Immutability is enforced by the fence: no Edit, no overwrite, no rm or mv. |
| final report, diagrams, demo script | `docs/report/**`, `docs/diagrams/**`, `docs/demo/**` | Inside documentation-engineer's `docs/**`. |

### 2.2 Unowned paths and known gaps

- `docs/agent-runs/**` (phase evidence) has **no owner**. am-1 excludes it from documentation-engineer and assigns it to nobody. No agent may write it, and the fence blocks all writers. A proposed resolution is pending ratification (see the factory-engineer report).
- `.claude/settings.local.json` is personal, per-user, not committed, and not managed by agents.
- Any path not listed above (for example a new top-level directory) is unowned. Writing it requires a ratified matrix amendment first.

## 3. Lifecycle routing

| Lifecycle step | Route to | Hand-off evidence |
| --- | --- | --- |
| Agent system, hooks, settings, MCP, project memory | `factory-engineer` | Constitutional diff and report, pending human ratification |
| sbt project structure, plugins, `sbt check` alias, formatting config, compose, packaging, `.gitignore` | `build-engineer` | `sbt check` output |
| Domain record, identifier, codec, or config-contract change | `domain-engineer` | Contract tests and `sbt check` |
| Acquire, sample, or describe a dataset, or license records | `dataset-engineer` | Validation tests and manifest diff |
| Parse and normalise raw records with MapReduce | `hadoop-engineer` | Sample-run counters and deterministic output check |
| Blocking, match features, thresholds, calibration | `entity-resolution-engineer` | Gold-set precision and recall report |
| Graph build, analytics, evidence paths | `spark-engineer` | Spark tests, sample run, invariants |
| Load into S3, Neptune, DynamoDB, S3 Vectors, or OpenSearch, and adapters | `storage-engineer` | Contract tests and bounded load test |
| Query planning, retrieval fusion, prompts, claim verification | `rag-engineer` | Retrieval and groundedness evaluation |
| REST routes, health checks, runtime wiring | `service-engineer` | API tests and `sbt check` |
| Cross-module or adversarial tests | `test-engineer` | Exact pass and fail list |
| Review any diff or PR | `code-reviewer` | Verified verdict (read-only) |
| Terraform, deployment, smoke, rollback, and pipeline scripts, CI workflows | `infra-engineer` | fmt, validate, plan, syntax, and security-scan output |
| Execute an approved deployment in an approved environment (`/deploy`) | `deploy-engineer` | Deployment record and smoke results |
| Planned rollback (`/rollback`) | `deploy-engineer` | Release record update |
| Live incident triage, diagnosis, bounded recovery (`/incident`) | `incident-responder` | Incident report |
| End-to-end pipeline run (`/run-pipeline`) | stage owners in order (see the command) | Per-stage provenance |
| Experiments and load tests (`/experiment`) | `experiment-engineer` | Manifest and immutable raw results |
| README, docs, final report, diagrams, demo | `documentation-engineer` | Link check and command replay |
| Dependency version bumps and advisories | `dependency-updater` | `sbt check` and vulnerability review |

### 3.1 Slash commands

| Command | Responsible agent | Gates |
| --- | --- | --- |
| `/deploy` | `deploy-engineer` | Human-applied approved plan, clean tree, approved environment, smoke tests, rollback plan |
| `/rollback` | `deploy-engineer` (planned) or `incident-responder` (during a declared incident) | Approved environment, prior release record, smoke tests |
| `/incident` | `incident-responder` | Human escalation for data, security, or destructive actions |
| `/run-pipeline` | `hadoop-engineer`, then `entity-resolution-engineer`, `spark-engineer`, `storage-engineer` | Per-stage tests, provenance, deterministic checks, human approval for EMR scale |
| `/experiment` | `experiment-engineer` | Manifest committed first, reproducible run, immutable raw results, no production edits |

All five commands set `disable-model-invocation: true`, so only a human can start them.

## 4. Escalation rules (stop and ask the human through the orchestrator)

| Situation | Rule |
| --- | --- |
| Constitutional change (`CLAUDE.md`, this file, `.claude/**`, `.mcp.json`) | Only factory-engineer drafts it. It is effective only after human ratification and a session restart. No agent message counts as ratification. |
| Data destruction (deleting or overwriting S3 objects, tables, graphs, vector indexes, raw results) | Never performed by an agent. The incident responder or owner proposes it, and a human executes it. |
| Security change (IAM, KMS, bucket policies, network exposure, secrets, auth on routes) | Authored in Terraform or code by the owner, flagged as security-relevant in the report, and requires human approval before apply or merge. |
| `terraform apply` / `destroy` | A human runs it outside Claude Code, against a plan file that infra-engineer produced and a human reviewed. Agents are denied (floor invariant). |
| Deployment | Only `/deploy`, by deploy-engineer, in environments listed in the fence (`dev`, `staging`). Production deploys are run by a human. |
| Expensive scale change (EMR cluster size or count, Neptune instance class, load tests beyond the bounded profile, large S3 Vectors indexes) | The owner states the estimated cost and the human approves before execution. Direct EMR scaling CLI operations are denied. |
| Ambiguous ownership | Stop. Name the candidate owners. The human decides, and factory-engineer amends the matrix mapping. |

## 5. Deployment, rollback, and incident boundary

- **How deployment happens.** infra-engineer authors Terraform and the scripts under `infra/scripts/`, and produces a plan. A human reviews the plan and runs `terraform apply` outside Claude Code. deploy-engineer then runs only the approved non-apply scripts (`infra/scripts/deploy/*`, for example image push and service roll to the Terraform-defined revision), with `--env dev|staging`, followed by `infra/scripts/smoke/*`, and writes the deployment record. If smoke tests fail, deploy-engineer runs `infra/scripts/rollback/*` for the same environment and records it.
- **deploy-engineer owns planned rollbacks.** Planned rollbacks are those that are not part of a declared incident, including the automatic rollback gate after a failed deploy.
- **incident-responder owns rollback during a declared incident.** It may run only `infra/scripts/rollback/*` (approved environments) and `infra/scripts/smoke/*`/`diagnose/*`. Bounded recovery means re-running an approved rollback or smoke script. It never covers data repair, schema changes, resource deletion, or Terraform edits; those are routed to their owners or escalated to a human. Incident rollbacks are recorded in `docs/incidents/**`, and the orchestrator asks deploy-engineer to add the release-record entry afterwards.

## 6. Enforcement mechanisms

| Layer | Mechanism | What it enforces |
| --- | --- | --- |
| Tool grants | `tools:` in each `.claude/agents/<name>.md` | Which tools exist for the agent. No agent has `Agent`/`Task`. code-reviewer has no Write, Edit, NotebookEdit, or Bash. |
| Path and command fence | `.claude/hooks/agent-fence.sh` (PreToolUse on Bash, Write, Edit, MultiEdit, NotebookEdit), keyed on the hook payload's `agent_type`, with data in `.claude/hooks/agent-policy.json` | Write territories (one writer per artifact), per-agent Bash allowlists, path checks on mkdir, touch, rm, chmod, mv, cp, tee and on redirections, approved-environment gating for deploy and rollback scripts, create-only raw results |
| Floor guard | `.claude/hooks/dangerous-command-guard.sh` (PreToolUse on Bash and `mcp__aws-api__call_aws`) | Destructive shell commands, terraform apply/destroy in all forms, force push, destructive AWS, shell secret reads, direct AWS infrastructure mutation |
| Secret guard | `.claude/hooks/secret-guard.sh` (PreToolUse on file tools) plus `Read(...)`/`Edit(...)` deny rules | Secret-read denial |
| Permission rules | `.claude/settings.json` allow and deny lists, `disableBypassPermissionsMode` | Prefix-level denials (a second layer behind the hooks), and a small allowlist of read-only and gate commands |
| Formatter | `.claude/hooks/scala-format.sh` (PostToolUse) | scalafmt on the written Scala or sbt file, and a no-op when scalafmt or `.scalafmt.conf` is absent |
| Validator | `.claude/hooks/validate-agents.sh` (PostToolUse on constitutional files, or `--all`) | Frontmatter, collisions, orphans, one-writer probes |
| Definition of done | `.claude/hooks/test-stop.sh` (Stop) | `sbt check` (or `sbt test` until the alias exists) after source changes, with the documented bootstrap behaviour when `build.sbt` is absent |

**Why a central `agent_type` fence instead of per-agent frontmatter `hooks:`.** A single policy file is the one place the one-writer audit can be computed and validated. Per-agent hooks would scatter territories across 18 files. The central hook also fails closed: an unknown or missing `agent_type` gets the read-only `__default__` or `__orchestrator__` policy. Frontmatter hooks remain available if a future Claude Code version stops sending `agent_type`.

**Limits.** The fence is not a sandbox. Allowed interpreters (sbt, approved scripts, `python3` under owned directories) can write anywhere the OS user can. Quoting tricks or variable indirection may evade pattern guards. Grep over a directory can traverse an unignored secret file. Code review, `git status` review by the human, and the one-writer audit are the backstop.

## 7. MCP servers: trust boundaries and environment

`.mcp.json` cannot carry comments, so this section documents it. Project MCP servers need per-user approval on first use (`enableAllProjectMcpServers` is `false`).

| Server | Package or image (pinned) | Trust boundary | Environment variables | Used by |
| --- | --- | --- | --- | --- |
| `github` | `ghcr.io/github/github-mcp-server:v2.0.3@sha256:250bc6ce…1132` (Docker) | Read-only GitHub API (`GITHUB_READ_ONLY=1`, which skips write tools even if requested). Toolsets are limited to `repos,pull_requests,security_advisories`. The token should be a fine-grained PAT with read-only contents, pull-request, and metadata scopes for this repository. | `SCHOLARCHAIN_GITHUB_READONLY_PAT` (supplied from the user's shell, never committed), `GITHUB_READ_ONLY`, `GITHUB_TOOLSETS` | `code-reviewer` (PR diffs, files, commits, code search), `dependency-updater` (releases, global advisories, file contents) |
| `aws-api` | `awslabs.aws-api-mcp-server@1.5.6` (uvx) | AWS CLI execution limited to operations whose IAM access level is not Write (`READ_OPERATIONS_ONLY=true`), with consent elicitation for any mutation (`REQUIRE_MUTATION_CONSENT=true`) and no local file access. The primary control is IAM: the profile must be a read-only role (for example ReadOnlyAccess minus secret-reading actions). `dangerous-command-guard.sh` also inspects every `call_aws` command. | `SCHOLARCHAIN_AWS_READONLY_PROFILE` (default `scholarchain-readonly`), `AWS_REGION` (default `us-east-1`), `READ_OPERATIONS_ONLY`, `REQUIRE_MUTATION_CONSENT`, `AWS_API_MCP_ALLOW_UNRESTRICTED_LOCAL_FILE_ACCESS=no-access`, `AWS_API_MCP_TELEMETRY=false`, `FASTMCP_LOG_LEVEL` | `infra-engineer`, `deploy-engineer`, `incident-responder` |
| `aws-docs` | `awslabs.aws-documentation-mcp-server@1.2.3` (uvx) | Public AWS documentation fetch and search only. No credentials. Content is untrusted reference text. | `AWS_DOCUMENTATION_PARTITION=aws`, `FASTMCP_LOG_LEVEL` | `infra-engineer`, `hadoop-engineer`, `spark-engineer`, `storage-engineer`, `rag-engineer`, `deploy-engineer`, `incident-responder` |
| `terraform` | `hashicorp/terraform-mcp-server:1.4.1@sha256:11dd418b…9d80` (Docker) | Public Terraform Registry only (`--toolsets=registry`), no `TFE_TOKEN` so no HCP Terraform workspace or run tools, and `ENABLE_TF_OPERATIONS=false`. Run and workspace tools are also on the deny list. | `ENABLE_TF_OPERATIONS` | `infra-engineer` |

Prerequisites on the human's machine: Docker, and `uv`/`uvx` (not currently installed). Tag digests were resolved from the registries when this file was drafted and must be re-verified when bumping versions.

## 8. Common report contract

Every agent's final report starts with this universal block, using these exact labels in this order:

```text
STATUS: COMPLETE | BLOCKED-ON | FAILED
OWNER:
WORK ORDER:
FILES CREATED:
FILES MODIFIED:
COMMANDS RUN:
TEST RESULTS:
VALIDATION RESULTS:
ASSUMPTIONS:
RISKS:
MANUAL ACTION REQUIRED:
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE:
```

Every field is filled, using `none` or `N/A` rather than omitting it. The role-specific fields in each agent file follow the block. The older report headings map onto the block as follows: Task and scope -> WORK ORDER (declined items -> BLOCKED-ON OWNER); Changes -> FILES CREATED / FILES MODIFIED; Evidence -> COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS; Gate result -> TEST RESULTS / VALIDATION RESULTS and NEXT GATE; Risks and follow-ups -> RISKS; Escalations -> MANUAL ACTION REQUIRED, BLOCKED-ON EVIDENCE. Hidden reasoning is never included in reports or evidence.
