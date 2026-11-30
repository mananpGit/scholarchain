STATUS: COMPLETE
  OWNER: experiment-engineer
  WORK ORDER: Phase 16, step 1 only (BUILD). I wrote the offline evaluation scripts for groups 1-7, a driver, a determinism comparator, a redaction and account-ID scan, a self-test with synthetic fixtures, a blank
  human rating sheet with its rubric, and the manifest experiments/manifests/p16-offline-eval.json. I did not run the evaluation, wrote nothing under experiments/results/ and committed nothing.
  FILES CREATED:
  - /Users/mananpatel/CS441/scholarchain/experiments/manifests/p16-offline-eval.json
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/common.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g1_entity_resolution.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g2_graph.py (also holds the spark test-to-metric mapper)
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g3_retrieval.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g4_answers.py (also generates the rating sheet)
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g5_performance.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g6_factory.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g7_repro.py (subcommands clean-build, parse-sbt, regen)
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/run.py (driver: stage, all, rating-sheet)
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/compare_run_dirs.py (determinism comparator)
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/scan_outputs.py (redaction and account-ID scan)
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/selftest.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/human-rating-sheet.csv (20 seeded D1 answers, ratings blank)
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/human-rating-rubric.md
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/fixtures/** (38 synthetic files, made by selftest.py --write-fixtures)
  - Two temporary helpers, _inspect.py (prints keys only, masks values) and _hashes.py, plus a temporary _syntax.py. All three were deleted before hand-off.
  FILES MODIFIED: none
  COMMANDS RUN: see section 5. Read-only schema inspection: the Phase 5 evidence, E/D1/A/D2/F/H derived summaries, D1 raw, and the headers and row counts of the <prep-dir> files (load-report.json and
  provenance/*.jsonl were inspected with string values masked).
  TEST RESULTS: selftest.py: 72/72 PASS, exit 0 (the first run was 71/72; see section 5).
  VALIDATION RESULTS: validate_manifest.py: OK, exit 0. Syntax check of every .py file: OK, exit 0. Rating sheet scan: 2 files, 0 findings, exit 0.
  ASSUMPTIONS:
  - The rating sheet is a step-1 deliverable, so I generated it from the published, already redacted D1 raw in the repository. It is the only real-data output of this step.
  - git_commit_under_test is HEAD when the manifest was written (f3d028a0d98abfaccd709f35f66848407e56ce10). The scripts are not in that commit. The run records the HEAD it actually ran at in index.json.
  - validate_manifest.py does apply to local manifests. It passes without any change to the validator.
  RISKS:
  - D1 asked one question (question_index 0) in every request, so "resampling by question (60 questions x 2 runs)" would have a single cluster. g5 resamples by request slot (req ID such as L4-V1-2), pooling both
  runs in each slot, and says why in the output. The reviewer and human should confirm this unit.
  - The `sbt check` in clean-build runs with COURSIER_MODE=offline. If a dependency is missing from the local cache the build fails, and that failure is recorded as the result.
  - scan_outputs blocks the freeze on any standalone 12-digit number. A legitimate 12-digit count would block it too (false positive). I avoided byte-count fields, but a block remains possible.
  - Fixture folder names reuse real run IDs, and one fixture path contains ".../fixtures/repo/experiments/results/raw/...". This is outside the create-only fence prefix, but a reviewer may want it renamed.
  - I printed prep CSV rows during the schema inspection, so a bucket name appeared in my session output. It was not written to any file.
  MANUAL ACTION REQUIRED: After the code-reviewer pass, the human commits experiments/evaluation/p16/** and experiments/manifests/p16-offline-eval.json, then makes the approval commit (approval.approved = true).
  The step-4 run needs both commits.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: code-reviewer review of experiments/evaluation/p16/** and the manifest, then the human commits, then step 4 (the real run).

  1. Task and scope
  - Built: groups 1, 3, 4 and 5 (protected) in full; group 2 including the spark test mapper; group 6 including the seeded 10-item hand-check sample; group 7 parts (a) clean-checkout build plus sbt parser and (c)
  regeneration check plus publish_raw.py --check-derived; the determinism comparator; the scan; the driver; the self-test; the rating sheet and rubric; the manifest.
  - Cut under the time box: group 7 (b), the H local rerun wrapper. experiments/hadoop-local/run.py is human-run only (data-loss guard), and the published H checksums are keyed HMACs that cannot be compared
  without the data-root key. The output tags it "not measurable now" with that reason.
  - The time box (about 75 min) was used up at about the end of the build.
  - Nothing declined. I did not change production code, modules/**, the validator, or anything outside experiments/.

  2. Manifest
  - Path: experiments/manifests/p16-offline-eval.json.
  - Commit under test: f3d028a0d98abfaccd709f35f66848407e56ce10. Seed 1616, per-group offsets recorded.
  - Mode local, network none. It lists repository inputs with sha256. The <prep-dir> is labelled "input held outside the repo": its CSVs are checked against load-report.json at run time and only booleans are
  emitted.
  - Stopping rule: freeze only when the two stages are byte-identical and the scan is clean; otherwise freeze nothing and exit 1.

  3. Runs: none. This was the build step only; no run ID and no raw results.

  4. Results: none, by design. The self-test checks every group against hand-computed values on synthetic fixtures, for example:
  - G1: precision 2/3, recall 1/2, coverage 5/7; the cross-check finds the planted mismatch.
  - G2: support 2 of 3, 1 dangling edge end, 1 duplicate node ID.
  - G4: claim support 2/3, identifier accuracy 4/5, numbers 3 of 4 checkable.
  - Determinism: two driver stages are BYTE-IDENTICAL, and a one-byte change is detected.
  - Scan: flags an account ID, an s3 URI, an AWS host, an ARN, a bucket-like name and a run-time literal; passes IDs, hex digests and floats; never records a matched value.

  5. Evidence (command, then exit code)
  - python3 -I experiments/evaluation/p16/selftest.py --write-fixtures: 0
  - python3 -I experiments/evaluation/p16/selftest.py: 1. 71/72; my own assertion expected 12 result files where the stage writes 11. I fixed the assertion, not the code.
  - python3 -I experiments/evaluation/p16/selftest.py: 0 (72/72), on the rerun and the final rerun.
  - python3 -I experiments/collectors/validate_manifest.py experiments/manifests/p16-offline-eval.json: 0 (OK).
  - python3 -I experiments/evaluation/p16/_syntax.py (compile() of all 14 .py files, no bytecode written; then deleted): 0.
  - python3 -I experiments/evaluation/p16/run.py rating-sheet --manifest experiments/manifests/p16-offline-eval.json: 0 (20 rows, scan clean).
  - python3 -I experiments/evaluation/p16/scan_outputs.py experiments/evaluation/p16/human-rating-sheet.csv experiments/evaluation/p16/human-rating-rubric.md: 0 (0 findings).
  - Fence and guard refusals during the build (all my own command forms; each was rewritten in an allowed form):
    - fence: cd
    - fence: a for loop
    - fence: python3 -c
    - fence: python3 --version
    - fence: git check-ignore
    - guard: a recursive grep over a variable
    - guard: sed -i with a ".*" pattern

  6. Gate result: N/A (no run). The reproducibility machinery is in place: two stages compared byte-for-byte, with run-meta.json excluded.

  7. Cost and scale: 0 USD. No network, AWS, credentials or LLM calls. No escalation.

  Open questions for the code reviewer
  1. Is the D1 resampling unit (request slot instead of question) acceptable?
  2. g3 counts precision@10 only on rows where labels_complete == "True", so community rows ("loaded subset only ...") are excluded. If derive_retrieval_modes.py uses a different rule, the cross-check will list
  mismatches; they are reported, not reconciled.
  3. The g2 provenance audit accepts a CSV URI equal to either the mapping's output URI or its input URI, and reports which one matched. I could not tell from the masked inspection which field the CSV holds.
  4. The g6 severity and verdict regexes are keyword heuristics. Please check them against the real review file formats, which vary (for example "Verdict: REQUEST CHANGES" and "verdict is REQUEST_CHANGES").
  5. For <prep-dir> inputs, outputs record path and bytes only, not sha256, so that no load-report value is repeated. Is that acceptable for provenance?
  6. The cited_ids column in the rating sheet lists evd: evidence IDs. Should it show res:/work: IDs instead?
  7. g7 regen compares the files byte-for-byte and again after masking the analysis-code HEAD lines and keys. Byte equality is expected to fail on provenance.json and the analysis-code lines because HEAD has moved
  since those files were made.

  Exact commands for step 4 (SCRATCH = /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/<session>/scratchpad/p16; RUN_ID = <UTC stamp>-<6 hex>, for example 20261130T100000Z-1a2b3c; optional: export
  SCHOLARCHAIN_REDACT_LITERALS with the known bucket names, which the human supplies)
  1. python3 -I experiments/evaluation/p16/selftest.py
  2. python3 -I experiments/evaluation/p16/g7_repro.py clean-build --scratch SCRATCH/build
  3. python3 -I experiments/evaluation/p16/g7_repro.py parse-sbt --log SCRATCH/build/sbt-check.txt --exit-file SCRATCH/build/sbt-check.exit --source "sbt check on git archive HEAD (scratch, not committed)" --out
  SCRATCH/sbt-summary.json
  4. python3 -I experiments/evaluation/p16/g7_repro.py regen --scratch SCRATCH/regen --out SCRATCH/regen.json
  5. python3 -I experiments/evaluation/p16/run.py all --manifest experiments/manifests/p16-offline-eval.json --run-id RUN_ID --scratch SCRATCH/stage --sbt-summary SCRATCH/sbt-summary.json --regen
  SCRATCH/regen.json

  Step 5 stages twice (SCRATCH/stage/a and /b), compares them, and scans both. Only if every check passes does it freeze into experiments/results/raw/p16-offline-eval/RUN_ID/ (with determinism.json, scan.json and
  SHA256SUMS) and experiments/results/derived/p16-offline-eval/RUN_ID/ (tables.md, provenance.json), then scan again after the freeze. validate_manifest.py is not rerun in step 4: it requires approval.approved =
  false, so it fails after the approval commit.