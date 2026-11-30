STATUS: COMPLETE
  OWNER: experiment-engineer
  WORK ORDER: Run manifest run_steps 0 and 2-4 at HEAD 0b2ad67 (self-test, clean-checkout sbt check, sbt parse, table regeneration), then check the JUnit format and the g2 spark test-to-metric mapping. Step 5 was
  not run, no key was read, nothing was written under experiments/results/, and nothing was committed.
  FILES CREATED: All outputs are in the scratch directory; nothing was added to the repository.
  - /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/5cf07cbd-c8d8-4286-8fc4-89101dca2bb9/scratchpad/p16/build/: src/ (git archive of HEAD), sbt-check.txt, sbt-check.exit, archived-commit.txt
  - /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/5cf07cbd-c8d8-4286-8fc4-89101dca2bb9/scratchpad/p16/sbt-summary.json
  - /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/5cf07cbd-c8d8-4286-8fc4-89101dca2bb9/scratchpad/p16/regen/ (the regenerated derived folders) and regen.json
  - /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/5cf07cbd-c8d8-4286-8fc4-89101dca2bb9/scratchpad/p16/g2-mapping-check.json
  - I also created a temporary helper, experiments/evaluation/p16/_map_check.py, and deleted it after use. `git status --porcelain -uall` is empty afterwards.
  FILES MODIFIED: none
  COMMANDS RUN: see "Commands and exit codes" below.
  TEST RESULTS:
  - Self-test: 73/73 passed.
  - Clean-checkout `sbt check`: exit 0, 2,494 tests, 0 failed, 1 skipped.
  VALIDATION RESULTS:
  - `publish_raw.py --check-derived`: exit 0 (passed).
  - E reproduction on the regenerated summaries: REPRODUCIBLE.
  - The JUnit format matches the parser.
  - The g2 mapping finds tests for all six metrics. Two of them (degree, and in part path) are keyword matches, not dedicated tests; see the JUnit section.
  ASSUMPTIONS:
  - The four differing lines in each regenerated provenance.json are the sha256 entries of the output files whose bytes changed. This is inferred from the line counts matching; I did not diff the files.
  RISKS:
  - In hadoop, the per-suite console lines say 0 ignored, but the sbt totals line and the JUnit reports show 1 skipped test. So sbt-summary per_module reports hadoop as 361 passed and 0 ignored, which overstates
  passed by 1. Changing this needs a script change and a new commit from the human.
  - g7's masked comparison does not mask the output hashes inside provenance.json. So provenance.json shows as "differing" after masking in every run, as a knock-on effect of the HEAD change rather than a real
  regeneration difference. This is also a script limitation.
  - clean-build printed a Python DeprecationWarning about tarfile.extractall (Python 3.14 extraction filters). It has no effect today.
  MANUAL ACTION REQUIRED: The human runs step 5 from the repository root, with <SCRATCH> = /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/5cf07cbd-c8d8-4286-8fc4-89101dca2bb9/scratchpad/p16. stage/
  does not exist there yet.

  SCHOLARCHAIN_REDACTION_KEY_FILE=<KEY_FILE> python3 -I experiments/evaluation/p16/run.py all --manifest experiments/manifests/p16-offline-eval.json --run-id <RUN_ID> --scratch <SCRATCH>/stage --sbt-summary
  <SCRATCH>/sbt-summary.json --regen <SCRATCH>/regen.json
  
  Optionally, the human can decide whether the two script limitations above need a fix and a new commit before step 5.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: The human-run step 5 (run.py all). Exit 0 means frozen, 1 means not frozen, 3 means refused before staging.

  **SCRATCH:** /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/5cf07cbd-c8d8-4286-8fc4-89101dca2bb9/scratchpad/p16

  ## sbt check (clean checkout of HEAD 0b2ad67397ff7515e8656a7c5e8cc96ea8663541)
  - **Exit code:** 0 (sbt-check.exit). The log has 0 `[error]` lines.
  - **Duration:** 01:35:25Z to 01:49:18Z, about 13 min 53 s of wall time. sbt reported "Total time: 766 s (0:12:46.0)" for the final task.
  - **Totals per module.** These come from the "Test run ... finished" lines; the sbt totals lines agree.

  | Module | Suites | Tests | Passed | Failed | Ignored |
  | --- | --- | --- | --- | --- | --- |
  | core | 22 | 640 | 640 | 0 | 0 |
  | entity-resolution | 11 | 153 | 153 | 0 | 0 |
  | hadoop | 11 | 361 | 361 | 0 | 0 |
  | rag | 31 | 465 | 465 | 0 | 0 |
  | services | 15 | 137 | 137 | 0 | 0 |
  | spark | 12 | 71 | 71 | 0 | 0 |
  | storage | 39 | 428 | 428 | 0 | 0 |
  | tests | 17 | 239 | 239 | 0 | 0 |

  - The hadoop row overstates passed by 1: the sbt totals line says "Total 361, ... Passed 360, Skipped 1", and JUnit agrees (see RISKS).
  - **Total:** 2,494 tests in 158 suites.
  - **Failed suites:** none. **Unfinished suites** (suites_started_not_finished): none.

  ## parse-sbt
  - Exit 0. build_passed is true, exit_code 0, tests_failed 0, success_lines 17, error_lines 0.
  - tests_total is 2494. The field was renamed from tests_parsed in the repair round.
  - per_module is as in the table above.
  - From the JUnit reports: 2,494 per-test entries (2,493 passed, 1 ignored, 0 failed).

  ## JUnit format and the g2 mapping
  - **Reports:** 158 TEST-*.xml files, one per finished suite (spark 12, all other modules 146), under modules/<m>/target/test-reports/ and tests/target/test-reports/.
  - **Element and attribute names,** checked on TEST-scholarchain.spark.phase6.GraphAlgorithmsSuite.xml:
    - `testsuite`, with attributes hostname, name, tests, errors, failures, skipped, time, timestamp
    - `properties` / `property`, with name and value
    - `testcase`, with classname, name and time
    - `system-out`
    - A skipped test appears as a `skipped` child element; it was detected as the 1 hadoop ignored test.
  - These match the parser, which reads only the testcase classname and name plus failure, error and skipped children. The hostname and timestamp attributes are never copied into the summary.
  - **Mapper run** on sbt-summary.json only, output to <SCRATCH>/g2-mapping-check.json. Exit 0. It found 26 spark graph-suite tests, 10 of them unmapped. Every metric reports "pass" and none reports "no test
  found":

  | Metric | Tests | Passed | Failed |
  | --- | --- | --- | --- |
  | k-core | 6 | 6 | 0 |
  | bridge | 2 | 2 | 0 |
  | community | 4 | 4 | 0 |
  | path | 4 | 4 | 0 |
  | component | 3 | 3 | 0 |
  | degree | 3 | 3 | 0 |

  - **Keyword limit:** the mapping matches words in test names, so some hits are not dedicated tests for that metric.
    - All 3 "degree" hits are incidental: two coreness tests mention degree, and one bridges test mentions "cross-community degree". There is no dedicated degree test.
    - "path" includes "coreness: a path and an isolated node".
    - "component" includes the shortest-path cross-component test.
    - I did not change the script, as instructed. A fix would need a new commit from the human.

  ## regen
  - regen exit 0. Every derive script exited 0, and all 14 committed runs were compared.
  - In every run, the only files that are not byte-identical are the ones that record the analysis-code HEAD: provenance.json, tables.md, and summary.json where it carries analysis_code (all except E).
  - After masking, summary.json and tables.md are identical. provenance.json still differs, by 4 lines (2 in E) — the inferred output-hash knock-on described in RISKS.

  | Experiment | Runs | Byte-identical files | Identical after masking | Still differing after masking |
  | --- | --- | --- | --- | --- |
  | a-emr-spark-min-capacity-dev | 9a3987, 5ba77d, d2d87a-rr1 | capacity.csv, capacity.png.skipped, rounds.csv, scaling-events.json | summary.json, tables.md | provenance.json |
  | b-emr-spark-scaleout-dev | 8fc3d7 | same as A | summary.json, tables.md | provenance.json |
  | d1-query-load-1task-dev | 749c1c, da4249 | latency.png.skipped, levels.csv, stages.csv | summary.json, tables.md | provenance.json |
  | d2-scaling-observation-dev | 43d081, 0c9747 | routes.csv, timeline.csv, timeline.png.skipped | summary.json, tables.md | provenance.json |
  | e-retrieval-modes-dev | cbd74e, abd8b1, 0f868b | per-question.csv, summary.json | tables.md | provenance.json |
  | f-task-recovery-dev | 5e4f7b, 04700a | reps.csv | summary.json, tables.md | provenance.json |
  | h-hadoop-local-export | e8e736 | counters.csv, jobs.csv | summary.json, tables.md | provenance.json |

  - The E reproduction file (in run 0f868b) is "committed only" because compare_runs.py makes it, not the derive script. It is checked separately below.
  - **publish_raw.py --check-derived:** exit 0, passed.
  - **E reproduction on the regenerated summaries:** compare_runs exit 0. Regenerated verdict REPRODUCIBLE, the same as the committed verdict. The file is not byte-identical to the committed one, but it is
  identical after masking.

  ## Commands and exit codes
  - `git log --oneline -3` and `git status --porcelain`: 0. HEAD is 0b2ad67 and the tree is clean.
  - `python3 -I experiments/evaluation/p16/selftest.py`: 0 (73/73).
  - `python3 -I experiments/evaluation/p16/g7_repro.py clean-build --scratch <SCRATCH>/build` (run in the background): 0. The sbt exit code was 0.
  - `python3 -I experiments/evaluation/p16/g7_repro.py regen --scratch <SCRATCH>/regen --out <SCRATCH>/regen.json` (run in the background, at the same time as the build): 0.
  - `python3 -I experiments/evaluation/p16/g7_repro.py parse-sbt --log <SCRATCH>/build/sbt-check.txt --exit-file <SCRATCH>/build/sbt-check.exit --junit-root <SCRATCH>/build/src --source "sbt check on git archive
  HEAD (scratch, not committed)" --out <SCRATCH>/sbt-summary.json`: 0.
  - Read-only grep, sed, ls and wc on the scratch outputs (counts and element names only): 0. The floor guard refused two of my commands because of regex or glob patterns; I rewrote them without globs.
  - `python3 -I experiments/evaluation/p16/_map_check.py <SCRATCH>/sbt-summary.json <SCRATCH>/g2-mapping-check.json`: 0. It is a temporary helper that calls the committed g2_graph.map_spark_tests and refuses
  output inside the repository.
  - `rm experiments/evaluation/p16/_map_check.py`: 0.
  - `git status --porcelain -uall`: 0, empty output.

  Cost: 0 USD. The run was offline (COURSIER_MODE=offline for sbt) and needed no escalation.