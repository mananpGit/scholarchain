STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Phase 17 batch C of 3: write docs/evaluation.md, docs/runbook.md, docs/demo-script.md (offline only, from listed sources)
  FILES CREATED: /Users/mananpatel/CS441/scholarchain/docs/evaluation.md, /Users/mananpatel/CS441/scholarchain/docs/runbook.md, /Users/mananpatel/CS441/scholarchain/docs/demo-script.md
  FILES MODIFIED: none
  COMMANDS RUN: ls/find/git ls-files over docs, infra/scripts, scripts, records, experiments (exit 0); grep for headings, routes and policy allowlists (exit 0); git diff --stat 0b2ad67 1782097 (exit 0); git diff
  --name-only 0b2ad67 1782097 -- modules tests build.sbt project .scalafmt.conf (exit 0, 0 files); ls -d on link targets (exit 0); grep identifier scan of the new files (exit 0); git status --porcelain (exit 0).
  Refused by hooks: a cd (fence), a header-printing awk over scripts/*.sh (guard: script content contains an apply string), grep with an unquoted *.json glob (guard), python3 -c and shell for/xargs loops (fence).
  All were replaced by Read or by plain commands.
  TEST RESULTS: N/A (no sbt, as the work order requires)
  VALIDATION RESULTS: manual link check, no tool: every relative link in the three files resolves, except the sibling docs still being written in parallel (listed below). Identifier scan: no account IDs, ARNs,
  hostnames or bucket names. The two grep hits are the `s3://` scheme literal from the cleanup.sh header and decimal throughput figures.
  ASSUMPTIONS: The sibling docs (README.md, docs/deliverables.md, docs/version-record.md, docs/data-lineage.md, docs/api.md, docs/service-limits.md, docs/threat-model.md) will exist at their exact paths.
  docs/architecture.md appeared as untracked during the run.
  RISKS: Links to sibling docs are broken until the parallel runs land. docs/release-manifest.md is linked as "(later)" and reports/final-report.md as "(pending)".
  MANUAL ACTION REQUIRED: The human reviews and commits the three files. The recording video link is not recorded, and a human decides whether to reopen a live window.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: link re-check after batches A and B land; human review

  1. **Task and scope.** I wrote the three files. I did not write the sibling docs or anything under docs/agent-runs, and I made no edits to constitutional files. No AWS, network, experiments or sbt.

  2. **Changes.** These are the three files listed above.
     - **docs/evaluation.md** summarises docs/report/evaluation/phase-16-evaluation.md (REPORT):
       - methods, an evidence-location table, the per-group result tables, plots, uncertainty, the 17 negative results and the threats to validity;
       - all 10 GATE16 open items, quoted verbatim, with item 9 mapped to Phase 15 open items 1, 2, 5, 9 and 3;
       - every GATE16 human decision, quoted;
       - the GATE16 process notes.
       - Every table has an evidence line with links to the P16 raw and derived run folders, the relevant experiment raw and derived runs, and the manifests.
       - B version 2 is cited only as GATE15 quotes it.
     - **docs/runbook.md** covers:
       - a who-runs-what table and a Mermaid deployment flow (diagrams are Mermaid source, not rendered);
       - deployment, the bounded pipeline, smoke tests, common failures, rollback, incident escalation and cleanup.
       - Every command is marked "not replayed: needs the live stack" or "human-run, not replayed".
     - **docs/demo-script.md** has two parts:
       - offline segments A1-A5: repository tour, agent system, the recorded `sbt check` result, the evaluation walk-through, and recorded live evidence shown offline;
       - live segments B1-B10, each marked "needs the live stack; the stack is torn down as of Phase 16 (cost cap)", citing the GATE16 Scope line and the GATE15 teardown line.

  3. **Evidence map.** Every number is copied from REPORT, which gives the source file and key. The tables cite P16 RAW `g1`–`g7` JSON, P16 DER `tables.md`, and the experiment folders under
  experiments/results/{raw,derived}.
     - Runbook facts come from the script headers (scripts/deploy.sh, plan.sh, smoke-test.sh, cleanup.sh, run-bounded-pipeline.sh, package.sh, archive-evidence.sh, and
  infra/scripts/{deploy,smoke,rollback,cleanup,pipeline}).
     - Other runbook sources: records/deployments and records/releases phase14-dev-77d3376.md, docs/operations/{saturday,neptune}-window-runbook.md, the cleanup checklists, docs/agents.md sections 3.1, 4 and 5,
  and agent-policy.json lines 66, 113–115 and 131–132.
     - Each common failure links to a deployment-record open item or step, or to a GATE15 results item or open item. docs/incidents/ is empty.
     - The demo's sbt result comes from g7-reproducibility.json `clean_checkout_build` via REPORT section 3.7, at commit 0b2ad67. My `git diff --name-only` shows no module, test or build file changed between
  0b2ad67 and 1782097. `sbt check` was not run at 1782097.

  4. **Command replay.** I replayed no README or setup commands, because this work order is offline. The only commands I ran are the inspection commands above.

  5. **Link check.** Manual link check, no tool. I listed the unique link targets with grep and sed, then confirmed them with `ls -d`, the earlier `ls`, and `git ls-files` (exit 0). Missing at check time:
     - README.md, docs/deliverables.md, docs/version-record.md, docs/data-lineage.md, docs/api.md, docs/service-limits.md, docs/threat-model.md (parallel batches);
     - docs/release-manifest.md (later);
     - reports/final-report.md (pending).
     - docs/architecture.md appeared during the run.

  6. **Gate result.** PASS for evidence review. Link check: PASS for in-repo evidence targets, and pending for the sibling docs. Command replay: NOT RUN, because everything needs the live stack or is human-run.

  7. **Claims I could not source, and every "not recorded".**
     - Not recorded: the exit code of `run.py all` (REPORT records exit 0 only as the orchestrator's statement); the demo video link; B1–B10 response bodies, timings and evidence counts; and plots (only
  `*.png.skipped` placeholders exist, so evaluation.md says "no plot recorded").
     - Not recorded: the cause of the first apply's "Invalid principal" failure, the r2f failure cause, and the cause behind the agent-terminal credentials observation.
     - Not recorded: rollback actions and rollback rehearsals (none performed), and incidents (docs/incidents/ is empty).
     - Not recorded: cleanup before-and-after inventories; whether the storage and neptune-burst stacks were torn down; whether the vCPU quota increase was granted; and any diagnose script (infra/scripts/diagnose/
  has only .gitkeep).
     - Unsourced claims I left out: anything from the scholarchain-16-17 boilerplate that I could not verify in the listed sources. That includes its replay dates and the Phase 14 gate rows, which are outside the
  listed sources, so I used the Phase 14 deployment and release records instead.

  **Routing suggestions.**
  - The script headers, the smoke failure message and the window runbooks still suggest `rollback.sh --previous`, which the Phase 14 release record forbids for that release. This goes to infra-engineer through the
  orchestrator.
  - REPORT section 1 still says docs/agent-runs/phase-16/ does not exist (GATE16 open item 10). Any correction to the accepted report needs a human decision.