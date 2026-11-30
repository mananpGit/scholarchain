STATUS: COMPLETE
  OWNER: documentation-engineer
  WORK ORDER: Make four edits to docs/report/evaluation/phase-16-evaluation.md: (1) caveats on repeated claims, (2) real sources for the three "work order" citations, (3) soften the DOI sentence in section 4, (4)
  retrieval wording in section 4.
  FILES CREATED: none
  FILES MODIFIED: /Users/mananpatel/CS441/scholarchain/docs/report/evaluation/phase-16-evaluation.md (still untracked, not committed)
  COMMANDS RUN: see item 4. I edited no frozen file, wrote nothing under docs/agent-runs/, did not read ~/scholarchain-data/, and printed no raw data rows (only keys, counts and table rows from the derived
  tables.md).
  TEST RESULTS: N/A (documentation only)
  VALIDATION RESULTS: All 8 relative link targets exist (`ls -d`, exit 0). The identifier scan found no matches (exit 1, the expected result). The phrase "work order" no longer appears in the file (count 0).
  ASSUMPTIONS: none beyond the verified ones in item 2.
  RISKS: The run's exit 0 and the cause of the hadoop 361/0 versus 360+1 skipped mismatch are still orchestrator statements. No frozen file records either one, and the report now says so.
  MANUAL ACTION REQUIRED: The human reviews and commits the file.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: none
  NEXT GATE: Human evidence review, then a human commit.

  1. Edits (current line numbers)
  - **Line 17 (section 1, Run).**
    - Old: "which exited 0 (work order)."
    - New: none of index.json, run-meta.json, determinism.json, scan.json or provenance.json records an exit code. Exit 0 is "stated by the orchestrator, as reported by the human, not recorded in the frozen
  outputs".
    - Added as consistent evidence: the manifest stopping rule says "freeze nothing, exit 1" on failure (p16-offline-eval.json:112), and the frozen run records BYTE-IDENTICAL and a clean scan.
  - **Line 385 (section 4, Entity resolution).**
    - Old: "so DOI conflict handling, not scoring, limits work recall."
    - New: "which suggests that conflict handling on exact identifiers, rather than scoring, limits work recall". It adds that the frozen outputs do not record which identifier conflicted, and that the Phase 5
  human gate attributes all 8 to works carrying two DOIs (phase-05/human-gate.md:32).
  - **Line 387 (section 4, Retrieval).** Added two points:
    - Graph-only (n = 16) and fused (n = 23) are scored on different question sets for MRR, nDCG@10 and recall@10 (tables.md lines 34-45), so the comparison is not like-for-like.
    - The group-level intervals are in tables.md lines 32-105: all three modes, the all, collaborator and non_collaborator groups, both runs, with precision@10 n/a for non_collaborator.
  - **Line 388 (section 4, Answers).** Added the repeated-claims caveat:
    - 94 and 89 claims carry only 8 and 4 distinct claim IDs, across 60 answers per run.
    - The identifier and numerical totals are counted over the same repeated answers. g4-answers.json has no distinct count for them, so the number of distinct values behind them is unknown.
  - **Line 398 (section 5, item 2).**
    - Old: "The work order attributes these to DOI conflicts."
    - New: the frozen output records only the CONFLICT outcome. The Phase 5 human gate (not the frozen outputs) is quoted verbatim, citing human-gate.md:32.
  - **Line 418 (section 6, new bullet "Repeated claims").** The pooled claim-support rates 0.776596 and 0.719101 rest on 8 and 4 distinct claim IDs. The ID and number totals are over repeated answers, with no
  distinct count recorded.
  - **Line 447 (section 6, Test totals).**
    - Old: "the sbt totals line and the test reports show 360 passed and 1 skipped. The work order attributes the difference to a limitation of the summary parser."
    - New: the sbt totals line shows 360/1. The parser builds per-module counts from the per-suite "Test run ... finished: f failed, i ignored, t total" lines (g7_repro.py:54-57, :137), so those lines summed to 0
  ignored for hadoop.
    - Also new: why the skipped test is not counted as ignored, and that the JUnit reports show 1 skipped, are "stated by the orchestrator (from experiment-engineer's report), not recorded in the frozen outputs".

  2. Assumptions checked against the files
  - (1) Correct: claims 94/89 and distinct_claim_ids 8/4 (g4-answers.json:131, 137, 195, 201). The file records no distinct count for cited IDs or checked numbers. The only distinct fields are distinct_claim_ids
  and distinct_questions (grep). So the caveat states "unknown" rather than a count, and I computed nothing from raw rows.
  - (2a) Correct: no frozen file records the run's exit code. index.json has only `group_status`, and determinism.json has `verdict` BYTE-IDENTICAL.
  - (2b) Correct: phase-05/human-gate.md:32 says "All 8 missed pairs are exact-ID CONFLICTs on the same work carrying two DOIs ...".
  - (2c) Partly correct. No file records the cause. g7_repro.py:54-57 and :137 do record that the per-module counts come from per-suite "ignored" lines. The claim that "the test reports show 360/1" is not in the
  frozen outputs: g7 holds only the sbt totals line. I removed it from the frozen-fact wording and attributed it to the orchestrator.
  - (4) Correct: tables.md lines 32-105 hold the group-level CIs for both runs, all three groups and all three modes. Graph-only all has n=16 and fused n=23 (tables.md:34, :38; g3-retrieval.json:105, :140).

  3. Link check and identifier scan (rerun): links_exit=0 (8 targets). The scan, `grep` for amazonaws, s3://, arn:, 12-digit numbers, personal name, ~/, /Users, scholarchain-data, .internal and bucket, found
  nothing (exit 1). `git status --short` shows only docs/report/evaluation/ untracked.

  4. Commands and exit codes
  - `grep` for distinct/unique fields in g4 and exit/freeze/status fields in index.json, run-meta.json, determinism.json, scan.json and provenance.json: 0
  - `sed -n 29,40p` on phase-05/human-gate.md plus a scoped `grep -rn` for the parser text: 0
  - `sed -n 50-62,130-140p` on g7_repro.py: 0
  - `grep` for tables.md group-3 rows, g3 n values and report sentences: 0
  - `sed -n` on the report sentences and `grep` for "work order": 0
  - 8 Edit calls: all succeeded
  - `sed -n` to check the tables.md row boundaries and the manifest line 112: 0
  - Final `grep` for edited lines, the "work order" count, link extraction: 0. `ls -d` link check: 0. Identifier scan: 1 (no matches). `git status`: 0

  5. Gate result: PASS (evidence review, link check). Command replay of the manifest steps: NOT RUN, as the work order directs.

  6. Gaps: if the hadoop cause should become a recorded fact rather than an orchestrator statement, experiment-engineer could add the run's exit code and that cause to a future frozen output. The current run's
  frozen files must not be changed.