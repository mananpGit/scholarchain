STATUS: COMPLETE
  OWNER: orchestrator (main session; routes work, authors no repository artifacts)
  WORK ORDER: Phase 16. Evaluate data quality, retrieval, answers and the agentic factory (docs/course/course-spec.md:2071-2140):
  - experiment-engineer runs the approved evaluation suite, and documentation-engineer prepares the results after the raw outputs are frozen.
  - Human clarifications applied:
    - Offline only: no AWS, credentials, live runs or new window.
    - B version 2 is cited only as quoted in the Phase 15 human gate, as "evidence held outside the repo".
    - ~/scholarchain-data/neptune-prep-20261119/ is read-only, and nothing else in the data root is read (not the B version 2 folder, any originals/, tfvars, key-backup or demo files).
    - No bucket names, hostnames or account IDs in outputs.
    - Nothing is written under docs/agent-runs, and the worktree phase-15-zstd is not touched.
    - Agents make no commits; the human commits.

  FILES CREATED: none by the orchestrator. Proposed files under docs/agent-runs/phase-16/, which the human saves from chat text: agent-report.md, final-report.md, and the nine subagent report files listed in
  final-report.md "Report files". Created by agents and committed by the human:
  - experiments/evaluation/p16/**: scripts, self-test, fixtures, blank rating sheet and rubric.
  - experiments/manifests/p16-offline-eval.json
  - experiments/results/raw/p16-offline-eval/20261130T015925Z-cee40b/ and experiments/results/derived/p16-offline-eval/20261130T015925Z-cee40b/, made by the human-run step 5.
  - docs/report/evaluation/phase-16-evaluation.md, committed by the human as 8e038d3.

  FILES MODIFIED: none by the orchestrator.

  COMMANDS RUN:
  - Planning survey (all read-only, exit 0 unless noted):
    - ls of docs/agent-runs/, docs/agent-runs/phase-15/, experiments/ and its subfolders, load-tests/ and the derived run folders.
    - cat of phase-15/human-gate.md; sed of phase-15/agent-report.md.
    - grep and sed of docs/course/course-spec.md:2071-2140.
    - cat of the E run-2 derived tables.md; ls of the E, D1, F and H raw folders.
    - head -c 1500 of one D1 results.jsonl, which printed one raw answer record; sed of the D1 run-2 tables.md.
    - jq of the E outcome.json, of the D1 results.jsonl claim statusLabel and abstention fields, and of benchmark-v1.json (question modes and count).
    - find in modules/entity-resolution and modules/spark; sed of phase-05/human-gate.md; ls of the phase-05 evidence and the phase-06 rounds.
    - git ls-files on two phase-05 evidence files; jq keys of evaluation-report.json.
    - ls of the ~/scholarchain-data/ top level, which printed entry names only and opened nothing.
    - ls of neptune-prep-20261119/{edges,nodes,provenance,rejected} and of phase6-round4/; head -1 of edges/authored.csv (header line only).
    - which sbt java jq; sed of .claude/commands/experiment.md.
  - Later checks (read-only, exit 0):
    - git log --oneline -3 and git status --short, several times.
    - cat of scratchpad p16/build/sbt-check.exit; jq of scratchpad p16/sbt-summary.json; ls of scratchpad p16/ and p16/regen/.
    - diff of the committed D1 run 20261126T135950Z-749c1c provenance.json against the regenerated copy; sed of the committed provenance.json lines 18-30.
    - shasum -a 256 of the regenerated summary.json and tables.md.
    - wc, grep and sed on docs/report/evaluation/phase-16-evaluation.md; sed of course-spec.md:2134-2139; sed of benchmark-v1.json lines 1-14.
    - Read of docs/agent-runs/phase-13/agent-report.md, for this format.
  - Refused by agent-fence for the orchestrator, each rerun in an allowed form: a for loop, python3 -c, cd ... &&, and git -C <repo> log.
  - Agent invocations:
    1. experiment-engineer: build, step 1.
    2. code-reviewer: review 1, REQUEST CHANGES.
    3. experiment-engineer: repair of F1-F22.
    4. code-reviewer: re-review, APPROVE.
    5. experiment-engineer: follow-up on N1, N2 and N5.
    6. experiment-engineer: steps 0 and 2-4.
    7. documentation-engineer: the report.
    8. documentation-engineer: correction 1, the gate bullets.
    9. documentation-engineer: correction 2, four edits.
  - Run by the human: step 5 (run.py all with the redaction key), every commit, and every approval.

  TEST RESULTS:
  - Self-test results:
    - Step 1: 72/72, exit 0, after a first run of 71/72 caused by a wrong file-count assertion.
    - Repair round: 72/72, exit 0, after an intermediate 70/72 caused by a fixture slice one line short and a duplicate counted twice.
    - Follow-up and step 0: 73/73, exit 0.
  - Clean-checkout `sbt check` (git archive of 0b2ad67, COURSIER_MODE=offline): exit 0, about 13 min 53 s of wall time, with sbt reporting "Total time: 766 s". It ran 2,494 tests in 158 suites: 0 failed, 1
  skipped, no unfinished suites. The orchestrator confirmed sbt-check.exit = 0 and sbt-summary.json build_passed true, tests_total 2494, tests_failed 0.
  - Per module (from the "Test run ... finished" lines):

  | Module | Tests |
  | --- | --- |
  | core | 640 |
  | entity-resolution | 153 |
  | hadoop | 361, but the sbt totals line shows 360 passed and 1 skipped |
  | rag | 465 |
  | services | 137 |
  | spark | 71 |
  | storage | 428 |
  | tests | 239 |

  VALIDATION RESULTS:
  - validate_manifest.py OK, exit 0, in steps 1, repair and follow-up. It cannot be rerun after the approval commit, because it requires approval.approved = false.
  - Syntax checks: exit 0 every round.
  - Rating sheet scan: 0 findings, exit 0.
  - JUnit: 158 TEST-*.xml reports. Their element names (testsuite, properties/property, testcase, system-out, skipped) match the parser.
  - g2 mapping: tests were found for k-core (6), bridge (2), community (4), path (4), component (3) and degree (3), all passing. The degree hits are only incidental.
  - Regeneration of all 14 published runs: exit 0.
    - Data files are byte-identical.
    - summary.json and tables.md are identical after masking.
    - provenance.json still differs; the orchestrator's diff shows only head_commit and the sha256 of summary.json and tables.md.
  - publish_raw.py --check-derived: exit 0. E reproduction on the regenerated summaries: REPRODUCIBLE.
  - Step 5, reported by the human: run 20261130T015925Z-cee40b, exit 0, frozen, committed as a692f45. The frozen files show determinism BYTE-IDENTICAL (11/11) and scan.json with 12 files per stage and 0 findings.
  - Report checks: SHA256SUMS 14/14 match; 8 relative links resolve; the identifier scan found nothing; "work order" appears 0 times.
  - code-reviewer final verdict: APPROVE (read-only; tests not verified by the reviewer).
  - Phase 16 commits by the human: d16cb84, 0b2ad67 and a692f45 (seen in git log), and 8e038d3 (reported by the human).

  ASSUMPTIONS:
  - Items marked "reported by the human" were not seen as command output by the orchestrator.
  - The subagent report files are relayed from this session's hand-back messages with the harness indentation removed.
  - Only one review round was allowed after the repair (no third round). N1, N2 and N5 were fixed without re-review, by the human's decision.

  RISKS:
  - benchmark-v1.json status still reads "DRAFT - labels pending independent human review", although its review block records one human review on 2026-11-27.
  - Pooled claim support rests on 8 and 4 distinct claim IDs repeated across 60 answers per run.
  - Answer mode on the 37-question benchmark never ran.
  - The code-reviewer verdicts and the orchestrator's provenance diff have no file behind them; the committed report cites them as orchestrator statements.
  - The run's exit code and the hadoop cause are not recorded in the frozen outputs.
  - Rule slips during the phase (see final-report.md "Rule slips"):
    - experiment-engineer printed raw rows from the Neptune load CSVs, including a bucket name, to its session output; nothing was written to a file.
    - documentation-engineer printed metric rows from g5-measured.csv.
    - The orchestrator printed one D1 answer record, and listed the data-root entry names.

  MANUAL ACTION REQUIRED: See final-report.md "Human actions".
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: The human writes human-gate.md and commit.txt.