# Phase 4 test report

  Type: test and run evidence. Compiled by the orchestrator from the outputs listed below. Determinism here means two local runs on one machine.

  ## sbt check
  - Result: exit 0, 0 failures, 0 errors.
  - Totals: core 512, hadoop 348, tests 177.
  - Closing line: `[success] Total time: 594 s (0:09:54.0), completed Nov 2, 2026, 10:41:47 PM`
  - Log: `/private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/00e82522-c049-411b-8b2e-91b78385737f/tasks/bfbm4stmh.output`
  - Limits: ran on the uncommitted tree, before the last `validate-agents.sh` edits and the `test-stop.sh` install. Not rerun on c90d38b. The code-reviewer found no path from the validator into `sbt check`.

  ## Samples gate
  - Run 1 vs run 2: 377 files each, all identical; `cmp` exit 0 on checksums and on counters.
  - Checksums digest: `73bfb819e610852908efc72d0588a061cfce73e5ca82657de386c7483a7548ce`
  - Counters digest: `1fd4e5005a8723357444c7a345e08cda70fef465d11b4ba93bf0844438e1193e`
  - Path: `modules/hadoop/target/bounded-run/samples`
  - Provenance: `inputs-verified` 1 on 23 of 23 jobs; manifest `2026-11-02.1`.
  - Limits: recorded commit 0677441 with dirty=true, so the run does not name the code that ran. J05c did not run on samples. Samples are small and do not predict raw behaviour.

  ## validate-agents.sh --all
  - Result: exit 0, `RESULT: PASS (34 warnings)`.
  - Warnings: 31 KNOWN OPEN (23 + 2 K1a + 6 G2 guard-alone) and 3 ownership.
  - Probes evaluated: fence 349, guard 117.
  - Log: `/private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/00e82522-c049-411b-8b2e-91b78385737f/scratchpad/validate-r12.txt`
  - Limits: probes show hook verdicts on the listed cases, not shell behaviour. KNOWN OPEN items are unresolved gaps.

  ## Raw runs on commit c90d38ba582bdbe0edf08fb825f54cb291d39b28
  - Tree: `git status --short` 0 lines before and after; runner recorded dirty=false.
  - Run 1 vs run 2: 655 files each, `cmp` exit 0 on checksums and on counters.
  - Checksums digest: `99e338a3f099d4340ffab59601b8adc02c413d3dc9683366e51c95404d67e602`
  - Counters digest: `78a28f70eecb960c21a3484745eeb9c2aafda579ac0a204952a2d346ee8359e0`
  - Provenance: `git-dirty` 0 and `inputs-verified` 1 on all 24 jobs.
  - Command: `sbt -batch "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix"`, exit 0, 4325 s.
  - Settings: `--max-block-size 50`, `--reducers 8`, `--allow-truncated-gzip`.
  - Path: `modules/hadoop/target/bounded-run/raw-dblp-prefix`
  - Log: `/private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/00e82522-c049-411b-8b2e-91b78385737f/scratchpad/raw-final-round.log`
  - Limits: dblp input is a 32 MiB prefix, about 3% of the compressed snapshot. Other inputs are small samples and synthetic files. Nothing ran on EMR, and these figures do not predict full-dump behaviour.

  ## Not checked
  - Whether output is semantically correct against the source.
  - `sbt check` on c90d38b itself.
  - The installed stop hook on a real stop under Claude Code.
