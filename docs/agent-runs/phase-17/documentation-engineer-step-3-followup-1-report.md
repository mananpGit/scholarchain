STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Phase 17 step 3 follow-up. In docs/architecture.md line 212 only, replace "not recorded in the sources used here" with the recorded generation model value. Keep the reference.conf / variables.tf
  configuration sentence and keep "not recorded" for the other Phase 15 runs, matching docs/release-manifest.md. Edit nothing else.
  FILES CREATED: none
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/docs/architecture.md (line 212 only). The earlier step-3 changes to /Users/mananpatel/CS441/scholarchain/README.md,
  /Users/mananpatel/CS441/scholarchain/docs/demo-script.md, /Users/mananpatel/CS441/scholarchain/docs/version-record.md, and the new /Users/mananpatel/CS441/scholarchain/docs/release-manifest.md are as reported
  before and were not touched in this follow-up.
  COMMANDS RUN: `sed -n 212p docs/architecture.md` (exit 0, before); `sed -n 212p docs/architecture.md; ls -d <5 link targets>` (exit 0, after and link check)
  TEST RESULTS: N/A (docs-only edit; sbt not run per the work order)
  VALIDATION RESULTS: Manual link check, no tool. All 5 relative link targets on line 212 exist (ls -d, exit 0): docs/agent-runs/phase-14/human-gate.md, experiments/results/raw/d1-query-load-1task-dev/,
  docs/release-manifest.md, modules/core/src/main/resources/reference.conf, infra/terraform/runtime/variables.tf.
  ASSUMPTIONS: Citing the D1 raw `modelId` field is right because docs/release-manifest.md section 7 cites it. I give the field name and directory, not data rows.
  RISKS: docs/release-manifest.md section 7 ("Reconciliation across the Phase 17 docs") still says architecture.md line 212 calls the value "not recorded" and is out of date on this point. After this edit that
  paragraph is stale. I did not change it, because the instruction was to edit nothing else.
  MANUAL ACTION REQUIRED: Decide whether to authorise a one-paragraph update to the release-manifest section 7 reconciliation note.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: Orchestrator or human review of line 212 and the release-manifest reconciliation paragraph.
  **1. Task and scope.** Only docs/architecture.md line 212 was edited. The configuration sentence is unchanged.

  **2. Changes.** docs/architecture.md, line 212.

  Before:
  > The generation model ID is configured at deploy time (`rag.generation-model-id`, placeholder `CHANGE_ME` in [reference.conf:133](../modules/core/src/main/resources/reference.conf); Terraform variable
  `generation_model_id`, default empty, in [infra/terraform/runtime/variables.tf](../infra/terraform/runtime/variables.tf)). The value used in the Phase 14 and Phase 15 deployments is not recorded in the sources
  used here.

  After:
  > The generation model ID is configured at deploy time (`rag.generation-model-id`, placeholder `CHANGE_ME` in [reference.conf:133](../modules/core/src/main/resources/reference.conf); Terraform variable
  `generation_model_id`, default empty, in [infra/terraform/runtime/variables.tf](../infra/terraform/runtime/variables.tf)). The recorded value is `claude-sonnet-5-5`: in the Phase 14 paid smoke
  ([docs/agent-runs/phase-14/human-gate.md](agent-runs/phase-14/human-gate.md) line 13) and in the Phase 15 D1 runs (the `modelId` field in both D1 raw `results.jsonl` files under
  [experiments/results/raw/d1-query-load-1task-dev/](../experiments/results/raw/d1-query-load-1task-dev/)). For the other Phase 15 runs (E and the live demo) it is not recorded. See
  [docs/release-manifest.md](release-manifest.md) section 7.

  **3. Evidence map**
  - `claude-sonnet-5-5` in the Phase 14 paid smoke: docs/agent-runs/phase-14/human-gate.md line 13.
  - `claude-sonnet-5-5` in the Phase 15 D1 runs: the `modelId` field in experiments/results/raw/d1-query-load-1task-dev/20261126T135950Z-749c1c/results.jsonl and
  experiments/results/raw/d1-query-load-1task-dev/20261126T141634Z-da4249/results.jsonl (I extracted only the field value earlier in this step).
  - Not recorded for the other Phase 15 runs: docs/agent-runs/phase-15/human-gate.md names no model ID.

  **4. Command replay:** none needed for this edit.

  **5. Link check:** manual, no tool. All targets exist (exit 0).

  **6. Gate result:** PASS. sbt replay was NOT RUN, by instruction.

  **7. Gaps and routing:** the release-manifest section 7 reconciliation paragraph is now stale. It is in documentation-engineer territory and needs your authorisation to edit.