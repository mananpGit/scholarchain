STATUS: COMPLETE
  OWNER: code-reviewer
  WORK ORDER: Read-only review of the uncommitted Phase 16 offline evaluation suite (experiments/evaluation/p16/** and experiments/manifests/p16-offline-eval.json) against the human-approved plan, including the
  author's open questions.
  FILES CREATED: none
  FILES MODIFIED: none
  COMMANDS RUN: none (no shell). Read, Grep and Glob on the local tree only. The github MCP server failed to connect, so the review covers the local tree only.
  TEST RESULTS: tests not verified by reviewer. No selftest.py, sbt check or run.py output was supplied.
  VALIDATION RESULTS: Every finding below comes from reading the cited source and the real input files. Nothing was executed.
  ASSUMPTIONS: The working tree is the state under review. The sbt console format at HEAD matches the committed Phase 3 and Phase 5 sbt logs. build.sbt:249 still sets `Test / fork := true`, but I did not see
  output from HEAD. I did not read the data root (~/scholarchain-data/...), so I checked g2's assumptions about the prep files against NeptuneBulkPrep.scala and the fixtures, not against the real files.
  RISKS: The redaction scan does not know the real bucket names. Group 2's small-graph test mapping and Group 7's per-module counts would come out empty without any error. Group 6 counts and first-pass acceptance
  are wrong against the real report formats.
  MANUAL ACTION REQUIRED: The human decides whether to supply SCHOLARCHAIN_REDACT_LITERALS (bucket names) for the run, or whether the suite should take the bucket names from load-report.json itself (finding 8).
  The human also confirms the Group 5 and Group 4 interval units (findings 6 and 7) before anything is frozen.
  BLOCKED-ON OWNER: experiment-engineer (all findings)
  BLOCKED-ON EVIDENCE: selftest.py output and a parse-sbt run over a real `sbt check` log from HEAD were not supplied.
  NEXT GATE: experiment-engineer fixes the blocking and major findings and adds selftest cases that use the real formats. Then the human runs selftest.py, and the reviewer re-reviews before any `run.py all`.

  1. Scope reviewed
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/{common,run,compare_run_dirs,scan_outputs,selftest,g1_entity_resolution,g2_graph,g3_retrieval,g4_answers,g5_performance,g6_factory,g7_repro}.py,
  plus human-rating-sheet.csv, human-rating-rubric.md and fixtures/**.
  - /Users/mananpatel/CS441/scholarchain/experiments/manifests/p16-offline-eval.json
  - The real inputs and code I read to check them: Phase 5 labeled and decision TSVs and evaluation-report.json; E per-question.csv; D1 requests.jsonl and results.jsonl; docs/agent-runs phase-08, 10, 11, 12 and 13
  review files and the phase-05 file list; phase-15 human-gate.md; build.sbt; NeptuneBulkPrep.scala; derive_retrieval_modes.py; stats_common.py; redact.py; publish_raw.py.

  2. Verdict: REQUEST CHANGES

  3. Findings (all owned by experiment-engineer)

  BLOCKING
  F1. g7_repro.py:54-56 and the fixture fixtures/sbt-check-sample.txt. parse_sbt expects munit's own lines (`Suite:`, `  + name 0.01s`, `==> X`). This build forks its tests (build.sbt:249 `Test / fork := true`).
  The real logs show only `Test run scholarchain.core.MatchDecisionSuite started`, `...Suite: finished 0.065s` and `Test run ... finished: 0 failed, 0 ignored, 17 total`, with no per-test lines. See
  docs/agent-runs/phase-03/sbt-check-final.txt:20-34 and phase-05-evidence/repair-11-logs/sbt-check.log:100-115. A Grep over docs/agent-runs for `+ name Ns` lines found 0 matches.
  - What goes wrong: on the real log, tests_parsed is 0 and per_module is {}. g2 map_spark_tests then reports "no test found" for degree, component, path, community, bridge and k-core. g7 per-module pass/fail is
  empty. Only the `Passed: Total` lines survive, and they are not tied to a module.
  - Why it was not caught: the selftest passes because its fixture uses a format this build does not print.
  - Fix: parse the `Test run X finished: n failed, m ignored, k total` lines for per-suite counts. If per-test names are needed for the metric mapping, take them from the JUnit XML under target/test-reports in the
  scratch build. Replace the fixture with a real log excerpt.

  MAJOR
  F2. g6_factory.py:39 and :119-124, first-review verdict.
  - docs/agent-runs/phase-11/code-reviewer-report.md:1 reads "Final verdict: APPROVE". The VERDICT regex matches it, so phase 11 counts as first-pass APPROVE. The file's own table (:53) shows Review 1 was REQUEST
  CHANGES.
  - Same error in phase-10/review-and-fixes.md:16 ("Final verdict: APPROVE."), although Round 1 (:30) was REQUEST CHANGES.
  - phase-13/code-reviewer-report.md:16-17 writes "## Verdict" with REQUEST_CHANGES on the next line. The regex needs `verdict:` or `verdict is`, so phase 13 has no verdict and drops out.
  - Result: first-pass acceptance is inflated in two phases and missing in one.

  F3. g6_factory.py:36-37 and :113-118, severity counts.
  - Phase 11 uses high, medium, low and trivial (:59, :63-78). Phases 12 and 13 use lowercase blocker, should-fix and nit (phase-12 :16-23 and :48-54; phase-13 :20-28). The regexes count none of these, so all
  three phases report 0 findings.
  - phase-08 labels such as MAJOR-R1 and MINOR-R1 (:33) do not match the `-\d+` form.
  - phase-10 phrases are summed over every round plus the STATUS summary line (:1, :30, :65, :84, :116), so findings are counted several times.
  - (label, number) pairs are deduplicated per file, so MAJOR-1 in round 1 and MAJOR-1 in the gate round count once.

  F4. g6_factory.py:32-35, refusal counts.
  - "agent-fence: BLOCKED" occurs once in the whole tree (phase-06/round-5/agent-report-5e.md:105). The guard pattern matches once (phase-01/human-gate.md).
  - About 43 prose lines in 25 files describe fence or guard refusals ("refused by the fence", "fence refused", and similar).
  - The totals of 1 and 1 would be published as counts. LIMITS only says refusals in other words are missed. Either widen the patterns and hand-check them, or label these totals "exact-string occurrences, not
  refusals".

  F5. g5_performance.py:112, :123-126 and :135-136, the Group 5 interval unit.
  - The author's claim is TRUE. All 136 request lines (66 and 70) have question_index 0, none is non-zero, and every results.jsonl question text is the same co-authorship question.
  - The chosen unit is not sound. A request slot does not link the two runs. At L64 the VU IDs that got requests differ by run: V22, V45, V40, V52 and V12 appear only in run 2, and V54 in run 1 and V54 in run 2
  have no shared factor. Lower levels are the same.
  - So the "cluster bootstrap" pools one or two unrelated values per slot, which is in effect resampling by answer, the unit the plan excluded. The real dependence (run, time within the run, the concurrency burst)
  is ignored.
  - Recommend: report per-run nearest-rank p50 and p95 and the run-to-run spread as the main uncertainty. Label any interval "request-level, conditional on these two runs". Say plainly that resampling by question
  is not possible because there is one question. Also, only answered requests are used (:109), and the pooled all-levels figure mixes concurrency levels; label both.

  F6. g4_answers.py:196-197. The claim support Wilson interval treats every claim as independent. D1 repeats the same claim IDs across answers: clm:916dc60c..., clm:7bfb8f26... and clm:377db6fe... recur in every
  run and level (human-rating-sheet.csv rows 2-29), so the interval is far too narrow. Use the answer as the unit (cluster), or report the distinct-claim count and leave the interval out.

  F7. scan_outputs.py:43, run.py:263-264, manifest run_steps. The scan knows no real bucket names.
  - SCHOLARCHAIN_REDACT_LITERALS is not set in run_steps, and the freeze goes ahead with extra_literals_supplied = 0.
  - The bucket-like rule needs a run of 3 or more digits and one of a fixed set of suffixes, so a name such as `<project>-dev-emr` passes.
  - No current output copies strings from load-report or provenance, so today's exposure is limited to error text. But the plan says a scan must block such names.
  - Fix: in memory, take the bucket host of every s3:// value in load-report.json (exportRoot, actualExportUri, pointerMapping) and in provenance/*.jsonl, and pass them as literals without writing them anywhere.
  Refuse the freeze when that set is empty.

  F8. run.py:287-297. tables.md and provenance.json are written into the create-only derived/<run-id>/ folder before they are scanned. The scan at :295 runs after the write. A finding leaves files that, under the
  fence, cannot be removed (rm and mv are refused), and the plan requires the scan to block the freeze. Fix: build both texts in memory, or in the scratch directory, and scan them before anything is created under
  experiments/results/.

  F9. run.py:260-262. Both stages run in one Python process, so they share a hash seed and module state (imported group modules are cached). Order or hash-seed nondeterminism that a later rerun would show cannot
  appear in the comparison. I found no unsorted set iteration in the current outputs. Still, as the evidence for "two runs byte-identical", run each stage as its own `python3 -I run.py stage` subprocess; each
  process gets a fresh random hash seed.

  F10. g7_repro.py:242-248. The E reproduction check is guarded on the regenerated r1 and r2 summaries existing, but it calls compare_runs.py on the committed summaries (`e / ... / summary.json`). The
  "regenerated" reproduction file therefore never tests regenerated output. Pass r1 and r2 instead.

  F11. g2_graph.py:180-182, :198-203 and :222-225. Provenance audit strength.
  - The 30 nodes and 30 edges are drawn at random over all labels and types. Only RESEARCHER nodes and COAUTHORED_WITH edges have a mapping check.
  - For every other row, "traced" means: the ID is well formed, the run ID is well formed, and `written.<file>` is a key in counters. That key is per file, so it is always true for any row in a listed file.
  - So "nodes_traced 30/30" overstates the audit. Fix: stratify the sample (for example 30 researcher nodes and 30 coauthor edges, or report mapping-backed and format-only counts separately). Also compare
  sourceRunId with load-report exportRunId (boolean only).

  MINOR
  F12. g2_graph.py:194-195, :199, :215-216 and :221 (open question). Accepting a match on either the output URI or the input URI is wrong. NeptuneBulkPrep.scala:543-549 and :612-619 write the mapped (output) URI
  into the CSV cell. A cell equal to the input URI means the URI was never remapped, which is a defect. Require the output match, and report input-only matches as failures.
  F13. common.py:164-172, g2_graph.py:49 and g4_answers.py:221 (open question). Recording only bytes for prep-dir inputs fits the project's policy (redact.py FORBIDDEN_PLAIN_FIELDS and hash_rules): a plain digest
  of a file that holds bucket values is not published. But load-report.json is then not pinned, so a swapped load-report plus matching CSVs would pass the boolean checks. Recommend a keyed HMAC (redact.hmac_file
  with the existing redaction key) for each prep file, or say this gap is accepted.
  F14. The manifest pins input sha256 values (:50-68), but nothing in the run compares them; the hashes are only recorded. Input drift would not block the freeze. Compare them and fail on a mismatch.
  F15. Hard-coded parameters drift from the manifest: g3_retrieval.py:21-22 (RUNS and PROBE; manifest g3_headline_runs is unused), run.py:49 (SEED_OFFSETS duplicates group_seed_offsets), and
  g5_performance.py:21-28.
  F16. run.py:254-256 does not refuse a scratch directory inside the repository (only one under experiments/results/), unlike g7's _outside_repo. :266-297 returns 0 when groups failed. :269 prints only stage a's
  scan findings.
  F17. g7_repro.py:143-161:
  - No network is enforced only through COURSIER_MODE=offline; the sbt launcher and plugin resolution are not blocked.
  - A subprocess.TimeoutExpired leaves no sbt-check.exit file.
  - extractall checks member names but not link targets.
  F18. g6_factory.py:74 and g7_repro.py:209-211 walk the filesystem (rglob, iterdir), not `git ls-files`. Untracked files are counted, so a rerun on another clone at the same commit can differ.
  - Related: g6 _is_repair (:56-58) counts four phase-05 .txt files as repair files (repair-commands-and-exit-codes.txt, repair-baseline-verify.txt, repair-decision-comparison.txt,
  repair-rerun-vs-baseline-sha256.txt).
  - _is_review (:51-53) counts review-queue-v1-labeling-guide.md and review-queue-v1-checksums.txt as review files.
  F19. stats_common.py:23-24 returns [] for a missing JSONL file. A wrong D1 path in g4 or g5 then gives 0 answers with no error; only input_record's `exists: false` shows it. Fail on a missing input instead.
  F20. Rating sheet (open question), g4_answers.py:254. A rater cannot resolve the cited_ids, which are runtime evd: IDs. Add a column of the res:/work: IDs from each cited evidence item (_ev_ids). Also, the 20
  rows contain only 3 distinct answer texts; say so in the rubric, or stratify the sample by answer form. Ratings are blank: VERIFIED.
  F21. Fixture paths that mimic experiments/results/raw (open question). The fence create_only entry is "experiments/results/raw/*". Whether the fence anchors that pattern at the repository root is UNVERIFIED; if
  so, fixtures are unaffected. Renaming (for example fixtures/repo/raw-d1/) removes any confusion with future `**/results/raw` globs. Low risk.
  F22. g2_graph.py:58 and :236 count rows by line count, which breaks on quoted newlines, and leave file handles open.

  4. Verification
  - Offline only, no network, AWS, credentials or LLM in the code: VERIFIED by reading. The only subprocesses are git, sbt and python. sbt's offline mode is enforced only by an environment variable (F17).
  - Data-root reads limited to the prep dir; no B version 2, originals, tfvars, key-backup or demo files: VERIFIED by reading g2, g4, run.py:_prep and the analysis scripts (Grep for originals, scholarchain-data
  and key in experiments/analysis: none). publish_raw.py refuses paths under originals/ (:371).
  - No strings copied from load-report or provenance: VERIFIED for g2 (booleans and IDs only) and for g5 harvest (strings skipped, :78).
  - Scan runs before the raw freeze: VERIFIED. Scan before the derived write: NOT MET (F8). Bucket detection: weak (F7).
  - Determinism mechanics (sorted JSON keys, seeded RNG, run-meta excluded): VERIFIED. Two-run independence: weak (F9).
  - Create-only raw written after both checks: VERIFIED (run.py:268-286).
  - G1 definitions match evaluation-report.json (researcher overall 40/(40+4), recall 40/46, coverage 77/104): VERIFIED against evaluation-report.json:14-38. Held-out only, Wilson, per path, cross-check: VERIFIED.
  - G3 precision rule equals derive_retrieval_modes.py:116-117 (CSV writes "True", precision blank otherwise): VERIFIED from per-question.csv:1-12. E limits text is verbatim from human-gate.md:56: VERIFIED. The
  manifest lists the same sha256 for both runs' per-question.csv, which would make run deltas 0 by construction: UNVERIFIED (I cannot hash).
  - G4 live window text "not run: cost cap" with the cost labelled an estimate: VERIFIED (g4:49-54, manifest :47).
  - G5 gate quotes occur verbatim: VERIFIED (all 11 in human-gate.md:21-24).
  - D1 asked a single question: VERIFIED (question_index 0 in all 136 request lines, none non-zero; one question text).
  - G6 regexes against the real formats: FAILED (F2, F3, F4, F18).
  - G7 per-module parse against the real sbt format: FAILED (F1). E reproduction regeneration: FAILED (F10). H rerun tagged not measurable now: VERIFIED (run.py:151).
  - Selftest passing: UNVERIFIED (no output supplied).

  5. Ownership and boundary audit
  - Every path under review is in experiments/** (experiment-engineer). The git status snapshot shows only experiments/evaluation/ and experiments/manifests/p16-offline-eval.json as untracked. No docs/agent-runs,
  module or constitutional path is changed.
  - The __pycache__ directories under experiments/evaluation/p16 are covered by .gitignore:69.
  - No module dependency edges are involved. Result: PASS.

  6. Escalations for a human
  - Security and data: F7. Decide how the scan learns the real bucket names before any freeze.
  - Evidence integrity: F2, F3 and F4. Group 6 numbers would be wrong if frozen.
  - Statistical method: F5 and F6. Decide the reporting unit for D1 latency and claim-support intervals.
  - Provenance: F13. Accept bytes-only, or use a keyed HMAC for the prep-dir inputs.
  - Tooling: the github MCP server failed to connect, so no PR-side review was possible.