STATUS: COMPLETE
  OWNER: experiment-engineer
  WORK ORDER: Phase 16 repair round. Fix every code-review finding (F1-F22) under the human's decisions 1-4, within 30 minutes. No results writes, no commit, nothing outside experiments/**.
  FILES CREATED:
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/fixtures/** (regenerated, 43 files; new layout fixtures/repo/derived/ and fixtures/repo/rawruns/; real sbt excerpts; real-format review excerpts;
  constructed JUnit XML)
  - I used temporary helpers (*.tmp splice files and _syntax.py) and deleted all of them.
  FILES MODIFIED (all under /Users/mananpatel/CS441/scholarchain/experiments/):
  - evaluation/p16/g2_graph.py, g3_retrieval.py, g4_answers.py, g5_performance.py, g6_factory.py (rewritten), g7_repro.py, run.py, selftest.py
  - evaluation/p16/human-rating-sheet.csv and human-rating-rubric.md (deleted and regenerated)
  - manifests/p16-offline-eval.json
  COMMANDS RUN: see section 5.
  TEST RESULTS: selftest.py 72/72 PASS, exit 0 (an intermediate run was 70/72; see section 5).
  VALIDATION RESULTS: syntax check of all 13 .py files: exit 0. validate_manifest.py: OK, exit 0. Rating sheet: regenerated and scanned with the prep bucket literal, exit 0. scan_outputs.py on the sheet and
  rubric: 0 findings, exit 0.
  ASSUMPTIONS:
  - The JUnit XML fixture is constructed. The repository has no real sbt JUnit report, so the element names (testcase, failure, skipped) follow the standard format but are UNVERIFIED against this build.
  - A "MANUAL ACTION REQUIRED:" line with an empty value whose text continues on the next lines is counted as none. This is a known undercount, and g6 is labelled approximate.
  RISKS:
  - In step 4, the run refuses to freeze unless SCHOLARCHAIN_REDACTION_KEY_FILE names the data-root key. The human supplies that path. I never opened the key.
  - If the scratch build writes no JUnit reports, g2 reports "no test found" for every small-graph metric. The per-module counts still come from the console log.
  - Offline is enforced only through COURSIER_MODE=offline. This is stated in g7 and in the manifest.
  MANUAL ACTION REQUIRED: Code-reviewer pass on the repaired files, then the human commits experiments/evaluation/p16/** and experiments/manifests/p16-offline-eval.json, then makes the approval commit. Step 4 also
  needs the key-file path set in the environment (see the step-4 commands).
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: code-reviewer verdict on this repair, then human commit and approval, then step 4.

  1. Findings
  - **F1 FIXED.** The parser now reads the forked-test lines: "Test run X started" and "Test run X finished: f failed, i ignored, t total". Suites map to modules by package; `er` maps to entity-resolution. Suites
  that started but never finished are listed. Per-test names come from JUnit XML (`parse-sbt --junit-root`). The old fixture is replaced by real excerpts copied from docs/agent-runs/phase-03/sbt-check-final.txt
  lines 20-35 and phase-05-evidence/repair-11-logs/sbt-check.log lines 98-115, plus one constructed failure line in the same format.
  - **F2, F3, F4 CUT** under the human's g6 rule. First-pass acceptance, reviewer severity counts and refusal counts are removed; g6-factory.json "cut" records why for each. g6 keeps BLOCKED-ON lines, repair-file
  counts and non-none MANUAL ACTION REQUIRED lines, labelled "approximate". The fixtures include real-format excerpts from phases 10-13 to check these counts.
  - **F5 FIXED (decision 1).** The bootstrap is gone. g5 reports nearest-rank p50 and p95 per run per concurrency level, with the run-to-run spread as the uncertainty. It counts requests and question indexes from
  the data and states that all of them asked one question. It says only answered requests are used, labels the all-levels pooled figure as mixing levels, and reports p99 as not measurable.
  - **F6 FIXED (decision 2).** The per-claim Wilson interval is removed. The answer is now the unit: answers with claims, answers with all claims verified, answers with none verified, and mean per-answer support.
  It also reports distinct claim IDs, and keeps the pooled rate for reference only.
  - **F7 FIXED (decision 3).** g2_graph.bucket_literals collects the bucket hosts in memory from load-report.json and provenance/*.jsonl. run.py all and rating-sheet pass them to the scan and refuse if the set is
  empty. scan.json and the console record only how many literals were used, never the values. A self-test case shows a literal closes the `<project>-dev-emr` gap.
  - **F8 FIXED.** All raw and derived outputs are built in SCRATCH/freeze/. The pre-write scan there is the gate. Only then are the create-only folders written, and they are scanned again after the write.
  - **F9 FIXED.** Each determinism stage runs as its own `python3 -I run.py stage` subprocess, with PYTHONHASHSEED 1 for stage a and 2 for stage b.
  - **F10 FIXED.** The E reproduction check calls compare_runs.py on the regenerated r1 and r2 summaries.
  - **F11 FIXED.** The audit is stratified: up to 30 RESEARCHER nodes and 30 COAUTHORED_WITH edges get mapping-backed checks. Every other row gets format-only checks over the full population. A "what_is_checked"
  field says plainly that this is not a trace back to source records. sourceRunId is compared with load-report exportRunId as a boolean only.
  - **F12 FIXED.** The CSV cell must equal the mapping's OUTPUT URI. A match on the input URI alone is flagged and fails; a fixture case covers it.
  - **F13 FIXED (decision 4).** Every prep file is pinned by HMAC-SHA256 through redact.load_key(key_path_for()) and redact.hmac_file. No plain sha256 is written for prep files. The key is never printed or
  written, and no backup file is opened.
  - **F14 FIXED.** stage and all refuse when any manifest input sha256 does not match. The reviewer's observation is correct: both E per-question.csv files have sha256
  6b1fe42700fbd7a83eaefc110d865ac55aac0608bc447548682284e05ae67751. So every per-question run-2 minus run-1 delta is 0 by construction. g3 now reports this as a boolean and the manifest notes it.
  - **F15 FIXED.** Headline and excluded runs, group seed offsets, and the g5 sets and roots are read from the manifest.
  - **F16 FIXED.** A scratch, stage or dest directory inside the repository is refused. The run exits nonzero when any group fails. Scan findings for both stages are printed as counts per rule name only.
  - **F17 FIXED.** sbt-check.exit is written on timeout ("timeout"), and the parser treats that as a failed build. Tar extraction refuses links that point outside the extraction directory and refuses special
  files. The COURSIER_MODE-only limit is stated.
  - **F18 FIXED.** g6 and g7 regen use git ls-files. The repair-file rule is now `^(repair-\d+\.md|review-and-fixes\.md|.*repair-cycle.*\.md)$`, so the phase-05 .txt files no longer count. The review-file rule is
  removed along with the cut metrics.
  - **F19 FIXED.** g4 and g5 now raise on a missing input. stats_common.py is unchanged.
  - **F20 FIXED.** The sheet has a new cited_entity_ids column. The rubric note is computed from the data: the 20 rows hold 5 distinct answer texts, not 3 as the review said. Ratings are blank.
  - **F21 FIXED.** Fixture paths no longer mimic experiments/results/; they use fixtures/repo/derived/ and fixtures/repo/rawruns/.
  - **F22 FIXED.** Row counts use the csv module, and file handles are closed.

  2. Manifest: experiments/manifests/p16-offline-eval.json. The commit under test is unchanged (f3d028a0d98abfaccd709f35f66848407e56ce10). New fields: g5_sets, g5 roots, prep_pinning, scan_literals,
  e_per_question_note. The metrics text and run_steps are updated.

  3. Runs: none. This was a build and repair only; nothing was written under experiments/results/.

  4. Results: none. The self-test covers every fix on synthetic fixtures. The real-data reads in this round were the published D1 raw and the prep dir's load-report.json and provenance/*.jsonl, read in memory for
  the bucket literals while regenerating the rating sheet. I printed no rows; the review-format excerpts are short lines from docs.

  5. Evidence (command, then exit code)
  - `rm -r experiments/evaluation/p16/fixtures`: 0 (run twice, once per regeneration)
  - `python3 -I experiments/evaluation/p16/selftest.py --write-fixtures`: 0 (twice)
  - `python3 -I experiments/evaluation/p16/selftest.py`: 1 (70/72). The two failures were my own fixture slice, which was one line short, and my own expected count, which wrongly counted a duplicate work node
  twice. I fixed both and regenerated the fixtures.
  - `python3 -I experiments/evaluation/p16/selftest.py`: 0 (72/72), then 0 (72/72) again after the final edit.
  - `python3 -I experiments/evaluation/p16/_syntax.py`: 0 (13 files; the helper was deleted afterwards)
  - `python3 -I experiments/collectors/validate_manifest.py experiments/manifests/p16-offline-eval.json`: 0 (OK)
  - `python3 -I experiments/evaluation/p16/run.py rating-sheet --manifest experiments/manifests/p16-offline-eval.json`: 0 (20 rows; scanned with 1 prep literal)
  - `python3 -I experiments/evaluation/p16/scan_outputs.py experiments/evaluation/p16/human-rating-sheet.csv experiments/evaluation/p16/human-rating-rubric.md`: 0 (0 findings)
  - The fence refused two of my commands: `sed -i` (I switched to the Edit tool) and a `$P` variable in a write path (I wrote the path out in full).

  6. Gate result: N/A (no run).

  7. Cost: 0 USD, offline, no escalation.

  Step-4 commands (SCRATCH is a new directory under /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/<session>/scratchpad/; RUN_ID has the form 20261130T100000Z-1a2b3c; KEY is the data-root key file
  path the human supplies)
  1. `python3 -I experiments/evaluation/p16/selftest.py`
  2. `python3 -I experiments/evaluation/p16/g7_repro.py clean-build --scratch SCRATCH/build`
  3. `python3 -I experiments/evaluation/p16/g7_repro.py parse-sbt --log SCRATCH/build/sbt-check.txt --exit-file SCRATCH/build/sbt-check.exit --junit-root SCRATCH/build/src --source "sbt check on git archive HEAD
  (scratch, not committed)" --out SCRATCH/sbt-summary.json`
  4. `python3 -I experiments/evaluation/p16/g7_repro.py regen --scratch SCRATCH/regen --out SCRATCH/regen.json`
  5. `SCHOLARCHAIN_REDACTION_KEY_FILE=KEY python3 -I experiments/evaluation/p16/run.py all --manifest experiments/manifests/p16-offline-eval.json --run-id RUN_ID --scratch SCRATCH/stage --sbt-summary
  SCRATCH/sbt-summary.json --regen SCRATCH/regen.json`

  Step 5 refuses (exit 3) before staging if a manifest input checksum differs, the key is missing, no bucket literal is found, the scratch directory is inside the repository, or the run folders already exist. It
  freezes nothing (exit 1) if the two stages differ or any scan has a finding.

  Open questions for the reviewer
  1. The fence and guard may refuse an assignment-prefixed command such as `SCHOLARCHAIN_REDACTION_KEY_FILE=... python3 ...` for experiment-engineer. If so, the human runs step 5, or the orchestrator says how the
  variable should be supplied.
  2. The rubric reports 5 distinct answer texts where the review said 3. Please confirm the review's count.