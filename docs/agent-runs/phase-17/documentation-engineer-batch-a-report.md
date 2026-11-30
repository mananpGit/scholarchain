STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Phase 17 batch A of 3. Write README.md, docs/deliverables.md and docs/version-record.md from the repository at HEAD 1782097130f48f2e62c8cb276963dd446c3c1564, offline.
  FILES CREATED: /Users/mananpatel/CS441/scholarchain/README.md, /Users/mananpatel/CS441/scholarchain/docs/deliverables.md, /Users/mananpatel/CS441/scholarchain/docs/version-record.md
  FILES MODIFIED: none (the only edits were to my own new files)
  COMMANDS RUN: sbt --version (exit 0); sbt projects (exit 0); which terraform aws docker uv uvx claude java jq python3 shellcheck lychee markdown-link-check scalafmt k6 (exit 1, some tools absent); jq summary of
  .claude/settings.json (exit 0); git rev-parse HEAD / git status --short / git ls-files (exit 0); ls, cat, head, grep, sed -n, jq reads of manifests, scripts, phase records and course-spec (exit 0); ls -d
  existence checks of every link target (exit 0, or exit 1 where expected targets are missing, listed below). Some commands were refused and not run: the fence refused git -C, awk, python3, a for loop, sed -i and
  $(...); the guard refused head or ls on scripts that contain terraform apply text, and a *.json glob.
  TEST RESULTS: NOT RUN. sbt check is left to test-engineer per the work order. README test counts are the literal PENDING-STEP-2 (4 occurrences).
  VALIDATION RESULTS: Manual link check, no tool (lychee and markdown-link-check are not installed). Every relative link in the three files was checked; all resolve except the expected pending targets
  reports/final-report.md and docs/release-manifest.md.
  ASSUMPTIONS:
  - The Phase 17 orchestrator model (Opus 5.5, claude-opus-5-5) is taken from the work order.
  - The bounded reproduction exercise suggests replaying phase-02 on a branch at the phase-01 commit 5ab7a78 (my choice; not replayed).
  - The `\` line continuations in the README deployment block are there only to make the document readable. The README tells the human to type each command on one line.
  RISKS:
  - No README command was replayed except sbt --version and sbt projects.
  - The parallel docs were checked for existence only, not content.
  - The README states that the runtime stack has one ECS service while course-spec.md:2830 asks for three. That is a factual comparison; no deviation record exists.
  MANUAL ACTION REQUIRED:
  - The human replaces TODO_EMAIL.
  - The human runs the version commands listed in docs/version-record.md ("Commands for the human") and fills in the values.
  - The human names the submitted tag.
  - The human adds the video link.
  - The human records a cleanup inventory if one exists.
  - After test-engineer runs, replace PENDING-STEP-2.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: test-engineer final sbt check (fills PENDING-STEP-2), then a code-reviewer read-only review of the Phase 17 docs.

  1. Task and scope
  - Wrote README.md, docs/deliverables.md and docs/version-record.md.
  - I did not write the other Phase 17 docs, docs/agent-runs/**, docs/agents.md, any constitutional file, or anything in /Users/mananpatel/CS441/scholarchain-16-17/. I used only the headings of the drafts there.
  - Declined: none.

  2. Changes
  - /Users/mananpatel/CS441/scholarchain/README.md, covering:
    - student, summary, Mermaid architecture, prerequisites, environment-variable names;
    - build, test and opt-in commands;
    - Terraform fmt, validate and plan, deployment, bounded run, query examples, experiments, cleanup;
    - optional components not implemented, known limitations;
    - an agent catalog with 18 rows;
    - "Reproducing the agentic workflow" (11 steps plus the bounded exercise);
    - deliverables, command replay, link check.
  - /Users/mananpatel/CS441/scholarchain/docs/deliverables.md, covering:
    - the Phase 17 document index and the submission checklist;
    - the constitution files;
    - a per-phase inventory of phases 00 to 16, plus 17 marked human-owned;
    - a D01 to D20 table;
    - a course-spec layout mapping.
  - /Users/mananpatel/CS441/scholarchain/docs/version-record.md

  3. Evidence map (main quantitative and factual claims)
  - sbt 1.12.15 and runner 2.0.11: sbt --version output; project/build.properties.
  - JVM "Eclipse Adoptium Java 17.0.20": sbt projects output.
  - Scala 3.3.9, scalafmt 3.11.5 and the library versions: project/Versions.scala.
  - Terraform >= 1.9.0 and AWS provider = 6.73.0: infra/terraform/{runtime,storage,neptune-burst}/versions.tf.
  - Five datasets and manifest version 2026-11-06.2: datasets/dataset-manifest.yaml lines 50, 152, 501, 787, 946, 1087.
  - Routes: ServicesApp.scala lines 41-50 and 268-279. Auth headers: Auth.scala line 108.
  - Default smoke question: scripts/smoke-test.sh line 63.
  - OpenSearch not implemented: OpenSearchWiring.scala; phase-16-evaluation.md line 120.
  - Fake LLM adjudicator: LlmClient.scala lines 89-90.
  - 37-question answer mode not run: phase-16-evaluation.md lines 127 and 290.
  - SUBMIT_ENABLED=false: infra/scripts/pipeline/run-bounded-pipeline.sh line 38.
  - s3:// inputs refused: modules/hadoop/README.md lines 30-33.
  - Stack torn down: phase-15 human-gate.md line 11.
  - Anthropic API and Voyage approved: phase-08 human-gate.md line 24.
  - Generation model claude-sonnet-5-5: phase-14 human-gate.md line 13.
  - voyage-4-lite: benchmark-v1.json line 55.
  - /dev/null AWS exports: phase-14 human-gate.md lines 29 and 49.
  - Phase commit hashes: each docs/agent-runs/phase-*/commit.txt, and phase-04b and phase-04c human-gate.md.
  - Single ECS service: infra/terraform/runtime/README.md line 12. Three services required: course-spec.md:2830.

  4. Command replay
  - sbt --version: 0
  - sbt projects: 0
  - which (tool probe): 1
  - Not replayed:
    - sbt check, sbt fmt, packageJobs, dockerLocal, per-project tests, LocalBoundedRun, the ER Evaluation run, and the dataset tests: not in the work order, or left to test-engineer.
    - All scripts/*.sh and infra/scripts/*, validate-agents.sh, terraform and python3: human-run (am-4), outside my allowlist.
    - All curl query examples: need the live stack.

  5. Link check
  - Method: manual, no tool. I extracted the links with grep -o and checked each target with ls -d, Read, or git ls-files.
  - Script targets were confirmed with Read or git ls-files, because the guard refuses ls on scripts that contain apply text.
  - Missing, as expected:
    - reports/final-report.md: marked pending, with the docs/report/final-report.md fallback noted.
    - docs/release-manifest.md: "written later".
  - At the final check these existed: docs/architecture.md, data-lineage.md, api.md, service-limits.md, threat-model.md, evaluation.md, runbook.md, demo-script.md.

  6. Gate result: PARTIAL PASS. The link check and evidence review passed. Command replay is NOT RUN beyond two sbt commands, as the work order requires.

  7. Gaps, unsourced claims and "not recorded" items
  - Written as "not recorded" or pending:
    - Claude Code client version, terraform version, AWS CLI version, docker, uv/uvx, jq, python3 and shellcheck versions, and `java -version`: "not recorded: pending human-run command".
    - Model for phases 00 to 16: not recorded (no phase record states it).
    - Submitted tag name: not recorded.
    - Demonstration video: not recorded.
    - Resource inventory and planned cleanup date: not recorded.
    - Before-and-after cleanup inventory file: not recorded.
    - Instructor deviation for the single runtime service: not recorded.
    - D01 tags and instructor access: not recorded.
  - Claims I could not source independently:
    - The Phase 17 orchestrator model: taken from the work order only.
    - That the documentation-engineer subagent ran as claude-opus-5-5: from my own runtime context, not a repository file.
    - That the remaining phases' agents inherited a model: not claimed. I state only that no model pin exists in settings.json or the agent frontmatter.
  - Gaps found:
    - docs/agents.md section 7 says uv/uvx is "not currently installed", but both are on PATH now. Suggest routing to factory-engineer.
    - infra/scripts/diagnose/ is empty, although incident-responder's allowlist names it. Suggest routing to infra-engineer.
    - Phases 04b and 04c have no commit.txt, and phases 00 and 04c have no agent-report.md. These are the human's record.