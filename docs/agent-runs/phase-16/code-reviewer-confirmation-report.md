STATUS: COMPLETE
  OWNER: code-reviewer
  WORK ORDER: Final-round, read-only re-review of the repaired Phase 16 suite (experiments/evaluation/p16/** and experiments/manifests/p16-offline-eval.json). Mark each of F1-F22 FIXED, CUT or NOT FIXED from the
  code, list any new defects, and answer the author's four points.
  FILES CREATED: none
  FILES MODIFIED: none
  COMMANDS RUN: none (no shell). Read and Grep only.
  TEST RESULTS: tests not verified by reviewer. No selftest.py output was supplied.
  VALIDATION RESULTS: Every status below comes from reading the repaired code, the fixtures and the policy and hook files. Nothing was executed.
  ASSUMPTIONS: The working tree is the repaired state. Hook behaviour comes from reading the scripts, not from probes.
  RISKS: The JUnit XML element names have not been checked against a real report from this build. The final run step reads key material, so a human has to run it (N3).
  MANUAL ACTION REQUIRED: A human runs run_steps[5] (`SCHOLARCHAIN_REDACTION_KEY_FILE=... python3 -I .../run.py all ...`). Agents cannot run it (see N3), and CLAUDE.md forbids agents to read key material. Run
  selftest.py first and keep its output.
  BLOCKED-ON OWNER: N/A
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: The human runs selftest.py and the run steps, then reviews the frozen run.

  1. Scope reviewed
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/: run.py, g2_graph.py, g3_retrieval.py, g4_answers.py, g5_performance.py, g6_factory.py, g7_repro.py, scan_outputs.py, selftest.py (the
  assertions), human-rating-sheet.csv, human-rating-rubric.md, fixtures/ (file list, sbt-check-real-excerpt.txt).
  - /Users/mananpatel/CS441/scholarchain/experiments/manifests/p16-offline-eval.json
  - For the fence question: .claude/hooks/agent-policy.json, agent-fence.sh:390-417, dangerous-command-guard.sh:449-463, and redact.py key_path_for, load_key and hmac_file.

  2. Verdict: APPROVE. Every finding is FIXED or CUT; only minor follow-ups remain.

  3. Finding status
  - F1 FIXED. g7_repro.py:59-60 and :97-137 parse the "Test run <suite> started" and "Test run <suite> finished: f failed, i ignored, t total" lines after stripping colour codes. Per-test names come from
  parse_junit (:75-94), and run_steps[3] passes --junit-root. fixtures/sbt-check-real-excerpt.txt matches the real phase-03 log format.
    - UNVERIFIED: the JUnit fixture was built by hand. The element names it uses (testcase, classname, failure, error, skipped) are the standard sbt ones, but no real report from this build was seen.
  - F2, F3, F4 CUT. g6_factory.py:8-11 and :33-37 drop them and record the reasons in "cut". Output is labelled "approximate" (:109). Only BLOCKED-ON lines, MANUAL ACTION REQUIRED lines and repair-file counts
  remain, and the repair regex at :31 now excludes the phase-05 .txt files.
  - F5 FIXED. g5_performance.py:107-147 gives nearest-rank p50 and p95 per run per level, uses the run-to-run spread as the uncertainty, and has no bootstrap. It states that resampling by question is impossible,
  using the question_index count, and labels the population (answered requests only) and the pooled figure.
  - F6 FIXED. g4_answers.py:132 and :206-215 treat the answer as the unit, drop the per-claim Wilson interval, and report distinct_claim_ids. The pooled rate is labelled "pooled".
  - F7 FIXED. g2_graph.py:48-58 collects bucket hosts in memory. run.py:341-344 refuses to freeze when there are none. scan.json (run.py:377-378) stores counts only, and _print_scan prints rule names and counts
  only.
  - F8 FIXED. run.py:369-390 builds raw and derived outputs under scratch/freeze, scans them there, and only then creates the final folders (:391-395).
  - F9 FIXED in effect. Each stage runs in its own interpreter (run.py:349-356). See N2 on the hash seed.
  - F10 FIXED. g7_repro.py:311-312 compares the regenerated summaries r1 and r2.
  - F11 FIXED. g2_graph.py:213-269 samples researcher nodes and coauthor edges separately, keeps format-only checks for other rows separate, and adds the "not a trace back to source records" wording. The tables
  wording is at run.py:245.
  - F12 FIXED. g2_graph.py:230-236 and :247-252 require the output URI; a match on the input URI only counts as a failure.
  - F13 FIXED. g2_graph.py:61-71 pins prep files with HMAC through redact.hmac_file, and no plain sha256 is written. The key comes from redact.load_key via key_path_for (run.py:73-76), which reads only the file
  named by the variable; no key-backup file is opened. run.py:335-339 refuses to freeze without the key.
  - F14 FIXED. check_inputs is at run.py:58-70 and is called in both stage and cmd_all.
  - F15 FIXED: seed offsets, g3 runs and g5 sets now come from the manifest. One residual (N5).
  - F16 FIXED. A scratch directory inside the repo is refused (run.py:318-320 and :110-111). The run exits 1 when a group failed (:399-401), and both stages' scans are printed.
  - F17 FIXED. Archive link and special-file checks are at g7_repro.py:176-183. A timeout writes an exit file (:190-199). The offline limitation is stated (:187-188).
  - F18 FIXED. Both g6 (:57-68) and g7 (:220-224 and :266) read git ls-files.
  - F19 FIXED. Missing inputs now raise in g4_answers.py:96-97 and :106-107 and in g5_performance.py:72-73 and :100-104.
  - F20 FIXED. The sheet has a cited_entity_ids column (g4_answers.py:268-270, sheet header line 1), and rubric lines 25-26 add the notes. All 20 rows end in ",,,", so the ratings are blank.
  - F21 FIXED. The fixtures now live under fixtures/repo/rawruns/ and fixtures/repo/derived/, so no fixture path contains experiments/results/raw.
  - F22 FIXED. Rows are counted with the csv module (g2_graph.py:91), and the rejected files are read with `with` (:274-277).

  4. New defects from the repair (all minor)
  - N1. run.py:362. A stage process that crashes before writing index.json (for example on an unreadable --sbt-summary file) leaves stage directories a and b in the same partial state. They compare BYTE-IDENTICAL,
  so the partial output is copied into the create-only raw folder and the run exits 1. Fix: refuse the freeze when ra/index.json is missing.
  - N2. run.py:350 and :355, and the selftest label at selftest.py:436. The script sets PYTHONHASHSEED=1 and 2 for the two stages, but `-I` implies `-E`, which ignores every PYTHON* variable. Each child still gets
  its own random hash seed, so the two stages remain independent. The "different PYTHONHASHSEED" wording is not what happens: reword it, or launch the children without `-E`.
  - N3. Answer to the fence question about step 5 (run_steps[5]).
    - The fence does not refuse the variable. SCHOLARCHAIN_REDACTION_KEY_FILE is not in the denied-variable list (agent-fence.sh:403), and script_env_deny only covers SCHOLARCHAIN_EVIDENCE_DIR, SCHOLARCHAIN_*_DIR
  and the temp-dir names (agent-policy.json:17). A *_FILE name does not match any of these.
    - The floor guard refuses the command for every caller. dangerous-command-guard.sh:457 blocks any command text containing `<name>.key` followed by a space or the end of the line, and the default key name
  `.scholarchain-redaction.key` matches.
    - Either way, CLAUDE.md forbids agents to read key material, so this step is human-run. The manifest should say so explicitly.
  - N4. g2_graph.py:51 and :58. The bucket regex skips s3vectors:// hosts, and hosts shorter than 6 characters are dropped silently. Low risk for the Neptune prep files.
  - N5. g7_repro.py:307-308 still hard-code the two E run IDs.

  5. The author's points
  - Distinct answer texts: the author is right, there are 5. Counted from the sheet: the ranking answer with Camps first (R01), the same answer with Kerr first (R03 and most others), the abstention "invalid model
  response" (R02), the abstention "model transport failure" (R06), and the hidden-excerpt answer (R07, R12, R13, R17). My earlier "3" counted answer forms, not exact texts.
  - E per-question identity is reported, not hidden: g3_retrieval.py:141-142 emits the boolean per_question_csv_byte_identical_across_runs with a note, and manifest :52 states it too. tables.md does not show the
  boolean; it is only in g3-retrieval.json. Optional: add it to the table.
  - JUnit fixture: agreed that it is UNVERIFIED. The structure is the standard sbt JUnit XML, but confirm it against the first real scratch build.
  - SCHOLARCHAIN_REDACTION_KEY_FILE as a command prefix: see N3.

  6. Ownership and boundary audit: PASS. All changes are under experiments/** (experiment-engineer). There are no docs/agent-runs, module or constitutional edits. selftest.py creates its key in a temp directory
  (selftest.py:321-322) and does not touch the real key.

  7. Escalations for a human
  - The final run step reads the data-root redaction key, so a human runs it (N3).
  - Confirm the JUnit element names on the first real build.
