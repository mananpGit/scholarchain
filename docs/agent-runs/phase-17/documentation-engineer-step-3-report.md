STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Phase 17 step 3. (1) Replace every PENDING-STEP-2 in README.md, and the 0b2ad67 sbt check result in docs/demo-script.md, with the Phase 17 final run (FACT A). Keep 0b2ad67 only as history. (2) Fill
  the human-run versions (FACT B) into docs/version-record.md. (3) Write docs/release-manifest.md (items 1-10). Offline, sbt not run.
  FILES CREATED: /Users/mananpatel/CS441/scholarchain/docs/release-manifest.md
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/README.md, /Users/mananpatel/CS441/scholarchain/docs/demo-script.md, /Users/mananpatel/CS441/scholarchain/docs/version-record.md
  COMMANDS RUN: read-only grep, sed, jq, ls, and cat over repository files and the check.log scratch file (all exit 0 except the expected ones listed below); one ls -d link-existence check (exit 0). Four commands
  were refused by the hooks: one cd, one $(...), one xargs, and two grep calls (one for a *.json glob, one recursive search over a missing path). Each was re-run in an allowed form.
  TEST RESULTS: N/A (no tests run by me; sbt not run per the work order). Test counts are transcribed from FACT A.
  VALIDATION RESULTS: Manual link check, no tool: every relative link target in release-manifest.md, plus the new links in README.md, demo-script.md, and version-record.md, exists (ls -d over 40 paths, exit 0).
  The README anchor #build-commands exists. FACT A summary lines were confirmed against check.log: lines 2461-2468 hold the eight Passed lines, line 2470 holds "Total time: 741 s (0:12:21.0)", and the log has 158
  "0 failed, 0 ignored" lines. No PENDING-STEP-2 remains (grep exit 1).
  ASSUMPTIONS: Model and prompt values taken from D1 raw results.jsonl are field values only (modelId, embeddingModelVersion, prompt version labels), not data rows. The image repository path
  "scholarchain/dev/services:<sha>" and the task family "scholarchain-dev-services:3" are copied from the committed release record and contain no account ID or host.
  RISKS: docs/architecture.md line 212 says the Phase 14/15 generation model is "not recorded", which contradicts README, version-record, and release-manifest (claude-sonnet-5-5, sourced). The release manifest
  reconciles this, but architecture.md was not edited (out of the allowed file list for this step).
  MANUAL ACTION REQUIRED: Human commits the Phase 17 docs; that commit SHA is "not recorded" in the manifest. Human may run the remaining version commands (docker, uv, uvx, jq, python3, shellcheck --version).
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: Orchestrator/human review of the four files; optional follow-up documentation-engineer run to fix docs/architecture.md line 212.
  **1. Task and scope.** All three tasks are done. Out of scope and not done: editing docs/architecture.md (not in this step's file list), and anything under docs/agent-runs or the constitutional files.

  **2. Changes**
  - README.md
    - Line 5 intro now points to the Phase 17 run.
    - The "Build commands" section has a new test-count block: the command, exit 0, time, the eight unattributed lines in a table, 2494 labelled as the orchestrator's sum, the 158 suites with the grep tally
  labelled as such, the not-run suites, the open item 5 note, and 0b2ad67 as history.
    - The `sbt check` comment line and the replay-record bullet are updated.
    - The Claude Code client row and the install step now say 2.1.332 (human-run, 2026-11-30).
    - The release-manifest link text and the link-check note are updated.
  - docs/demo-script.md
    - A3 now gives the Phase 17 run as the recorded result. The 0b2ad67 run (including its git diff check) is moved to a "History" bullet. Its per-module attribution was dropped, so the unlabelled lines are not
  attributed.
    - The caveat cites gate line 37 as stated.
    - "(later)" is removed from the release-manifest link.
  - docs/version-record.md
    - New "human-run, 2026-11-30" label.
    - Values filled in for claude, java, terraform, and aws.
    - The generation-model row also cites the D1 `modelId`.
    - "Commands for the human" now lists only the remaining six tools.
  - docs/release-manifest.md (new): sections 1-10 plus link check.

  **3. Evidence map (main quantitative claims)**

  | Claim | Source |
  | --- | --- |
  | Commit 1782097… | work order and git snapshot |
  | Image commit 77d3376…, tag digest (VERIFIED), arm64 digest ("from evidence, unverified by agent"), scan counts 0/14/18/10/1, task revision 3 | records/releases/phase14-dev-77d3376.md lines 9-17 |
  | Pinned image digests | project/Versions.scala lines 19-24 |
  | `checkImagePins` step | build.sbt line 542 |
  | Plan sha256 314cb8f8… | release record line 12; deployment record line 16; phase-14 gate line 23 |
  | No later plan checksum | grep of records/ and the phase-15/16 gates |
  | Dataset manifest_version 2026-11-06.2 and 22 sha256/inventory values | datasets/dataset-manifest.yaml lines 49-1178 |
  | 15 run IDs, recorded manifest sha256, commit 77d3376 for 14 runs | each run's run-meta.json |
  | p16 git_head 0b2ad67 and its manifest sha | p16 index.json |
  | Prompt versions | rag workflow/Versions.scala lines 18, 37, 65 and others; Typed.scala line 285; SemanticRender.scala line 26; D1 results.jsonl version fields |
  | Generation model claude-sonnet-5-5 | phase-14 gate line 13; D1 results.jsonl `modelId` |
  | Embedding model voyage-4-lite / 1024 | reference.conf lines 136-139; D1 `embeddingModelVersion`; benchmark-v1.json line 55 |
  | fake-deterministic-llm-v1 | LlmClient.scala line 90 |
  | p16 paid_model_queries 0 | p16 manifest line 116 |
  | Test counts | FACT A (confirmed against check.log) |
  | Checksums in section 9 | FACT C (computed by the orchestrator, labelled so) |
  | Toolchain | FACT B; project/build.properties; Versions.scala lines 7-8 |
  | Teardown | phase-15 gate line 11 |
  | Open item 5 | phase-16 gate line 37 |

  **4. Command replay:** none of the README commands were replayed in this step. The sbt result is test-engineer's run.

  **5. Link check:** manual, no tool. `ls -d` over every target, exit 0.

  **6. Gate result:** PASS (link check and evidence review). Command replay was NOT RUN for sbt, by instruction.

  **7. Items marked "not recorded", and claims I could not source**
  - The Phase 17 docs commit SHA.
  - Any plan checksum after Phase 14 (Phase 15 windows and teardown).
  - B version 2 run IDs and checksums: not published, held in the runner data root.
  - Prompt versions for the Phase 16 evaluation (no model queries were made) and for the Phase 14 paid smoke.
  - The generation model for the other Phase 15 runs (E and the live demo): the gate names none.
  - Today's checksums for the five experiment manifests other than e and p16. Only the run-time values are recorded.
  - Docker, uv, uvx, jq, python3, and shellcheck versions.
  - Discrepancy with the work order: docs/service-limits.md does not say the generation model is "not recorded". It names only the embedding model. The "not recorded" statement is in docs/architecture.md line 212.
  The manifest reconciles it: the value is recorded via the phase-14 gate line 13 and the D1 raw `modelId`, so architecture.md is stale on this point.
  - The A manifest's recorded sha256 changed between run 2 (76334d79…) and run 3 (c691415b…). The manifest states this fact and gives no cause, because none is recorded.

  **Routing suggestion:** a documentation-engineer follow-up to correct docs/architecture.md line 212