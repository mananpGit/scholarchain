STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Phase 17 batch B of 3. Write docs/architecture.md, docs/data-lineage.md, docs/api.md, docs/service-limits.md, docs/threat-model.md for HEAD 1782097130f48f2e62c8cb276963dd446c3c1564. Offline, sources
  limited to the ones the work order lists.
  FILES CREATED: /Users/mananpatel/CS441/scholarchain/docs/architecture.md, /Users/mananpatel/CS441/scholarchain/docs/data-lineage.md, /Users/mananpatel/CS441/scholarchain/docs/api.md,
  /Users/mananpatel/CS441/scholarchain/docs/service-limits.md, /Users/mananpatel/CS441/scholarchain/docs/threat-model.md
  FILES MODIFIED: none
  COMMANDS RUN: Read-only inspection only: ls, grep, sed -n, head, cat -n, wc, find over modules/ (excluding target/), git rev-parse HEAD, git status --short. All exited 0 except: one `ls -d` link check exited 1
  (two expected-missing targets, below); and six commands the hooks refused, none of which ran (a python3 loop over a `*.json` glob, a `for` loop, `awk`, `sed -i`, `git -C`, `xargs`). No AWS, network, sbt, or
  terraform commands were run.
  TEST RESULTS: N/A. Docs only; sbt check is not run per the work order (test-engineer runs it).
  VALIDATION RESULTS: Manual link check, no tool. Every relative link target in the five files was listed and checked on disk with ls. All exist except docs/release-manifest.md (marked "(later)") and
  reports/final-report.md (marked "pending"). A grep of the five files for http(s) hosts, `arn:aws`, 12-digit numbers, `.amazonaws.com`, and `s3://<name>` found no match.
  ASSUMPTIONS: (1) The GitHub-style anchor `agents.md#6-enforcement-mechanisms` resolves to the "## 6. Enforcement mechanisms" heading. (2) `us-east-2` and the EMR or instance type names are not sensitive
  identifiers. (3) The parallel files README.md, docs/deliverables.md, docs/version-record.md, docs/evaluation.md, docs/runbook.md, and docs/demo-script.md now exist (seen untracked); I did not read or edit them.
  RISKS: Many line numbers are cited by hand and will drift with any code change. A few ranges are approximate to within about 2 lines (for example the Round2 SHA-256 check is cited as "about line 201-209").
  MANUAL ACTION REQUIRED: Human review, then commit of the five files.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: Code review of the five docs, and the batch-wide link check once docs/release-manifest.md and reports/final-report.md exist.

  1. Task and scope
  - In scope: the five files above.
  - Not written, per the work order: README.md, docs/deliverables.md, docs/version-record.md, docs/evaluation.md, docs/runbook.md, docs/demo-script.md, docs/release-manifest.md, reports/final-report.md. They are
  linked by exact path.
  - Nothing written under docs/agent-runs. docs/agents.md and constitutional files were not edited.
  - The boilerplate drafts in /Users/mananpatel/CS441/scholarchain-16-17/docs/ were used only for their heading lists.

  2. Changes
  - docs/architecture.md: the module edge table copied from CLAUDE.md, a module graph, a build-time diagram (EMR submit and Neptune bulk-load submit marked human-only), a runtime diagram (client to API Gateway,
  services, rag stages, storage ports, stores, plus the Anthropic LLM and Voyage embedding calls), where each stage actually ran, the Terraform stacks, and the agent and orchestration model linking docs/agents.md.
  - docs/data-lineage.md: the hops manifest, Hadoop (sidecar, counters, rejects), MatchCandidate, MatchDecision, Spark, each store, evidence bundle, cited answer. Each hop gives the code path, the provenance field
  names, and the run IDs that exercised it.
  - docs/api.md: 10 routes with file:line, request rules, error behaviour, all 35 error codes with status and line, query examples with `<api-host>` and `<api-key>`, and the deployed-edge notes.
  - docs/service-limits.md: Region, ingress, ECS, EMR, data store, cost, application, workflow, and batch limits, each with its source.
  - docs/threat-model.md: the seven classes, each with assets, entry points, controls, and residual risk. Observed incidents O1-O8 include the three Phase 16 rule slips, without data. KNOWN OPEN items are linked
  to agents.md section 6.

  3. Evidence map (quantitative claims)
  - Ingress throttles 5/10 and 1/3 req/s, 30 s integration timeout: infra/terraform/runtime/variables.tf:392-433 and ingress.tf:16 and line 86.
  - ECS 1..4 tasks, CPU target 60, cooldowns 60/300 s: variables.tf:291-311 and ecs.tf:254-270.
  - EMR shapes, idle 900 s, lifetime 130 min, pipeline timeout 10800 s: variables.tf:508-604.
  - Region us-east-2: the three variables.tf files, the experiment manifests, and records/deployments/phase14-dev-77d3376.md.
  - vCPU quota 24: docs/agent-runs/phase-15/human-gate.md results 1 and 4.
  - Spend limit 27 USD: same gate, result 4. Budget default 10 USD: storage/variables.tf:176-180.
  - All REST, request-path, and embedding defaults: modules/core/src/main/resources/reference.conf, lines cited per row.
  - Token, retry, bundle, and LLM adapter bounds: rag Llm.scala:148-164, Evidence.scala:202, AnthropicMessagesClient.scala:71-107.
  - Pools and state bounds: ServicesApp.scala:29-35, JdkHttpServer.scala:41-52.
  - S3 Vectors record rules: storage S3VectorsRules.scala:4-46 (the file says these came from AWS documentation checked 2026-11-18; I mark them not re-verified).
  - Hadoop defaults: PipelineConfig.scala:154-160 and modules/hadoop/README.md.
  - D1 throttled_fraction 0.0625 and 0.375: experiments/results/derived/d1-query-load-1task-dev/20261126T141634Z-da4249/tables.md.
  - A rr1 rounds all COMPLETE, and no round rows for A 9a3987, A 5ba77d, and B 8fc3d7: their derived tables.md.
  - H `equal_run1_run2` True: experiments/results/derived/h-hadoop-local-export/20261125T140351Z-e8e736/tables.md.

  4. Command replay
  No README or setup commands were documented as replayed. The curl examples in docs/api.md are labelled "not replayed: needs the live stack". The inspection commands are listed under COMMANDS RUN above.

  5. Link check
  Manual link check, no tool. Targets were extracted with grep and checked with `ls -d`:
  - Found: every repo-relative code, Terraform, experiment, record, and doc path, and the parallel docs.
  - Missing as expected: docs/release-manifest.md (later) and reports/final-report.md (pending).
  - The anchor agents.md#6-enforcement-mechanisms was checked by reading the heading text only.

  6. Gate result
  - Link check: PASS (manual).
  - Command replay: NOT RUN (no runnable commands were documented as replayed).
  - Evidence review: PASS by self-review. A code-reviewer pass is still needed.

  7. Unsourced, "not recorded", and "not verified offline" items
  - Not recorded:
    - the generation model ID used in Phase 14 and 15;
    - Neptune and DynamoDB load run IDs and counts (outside the allowed sources);
    - whether the local Terraform state disk is encrypted;
    - a red-team prompt-injection test set;
    - which service the 27 USD spend limit is set on (the record does not say).
  - Not verified offline:
    - Region availability of every service used;
    - current EC2 and EMR quotas;
    - current DynamoDB batch quotas;
    - Anthropic and Voyage rate limits;
    - the S3 Vectors limits (taken from the code comment);
    - whether account-level CloudTrail is enabled.
  - Not replayed (needs the live stack): all live API behaviour and the curl examples.
  - Cited but not read (outside the allowed sources): docs/agent-runs/phase-08/vector-ingestion-evidence.md and docs/agent-runs/phase-05/.
  - Routing suggestions:
    - experiment-engineer or the human: Neptune and DynamoDB load evidence, if lineage needs run IDs for those hops.
    - infra-engineer: confirm whether any CloudTrail trail exists outside runtime/monitoring.tf.
    - The human: the open-items list in the Phase 15 and 16 gates is cited, not resolved.