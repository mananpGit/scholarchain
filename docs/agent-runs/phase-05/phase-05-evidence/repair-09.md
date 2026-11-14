# Repair 09: intermittent `sbt check` failures outside Phase 5 code (test-only)

## Context
On 2026-11-12 the orchestrator ran `sbt check` twice on the Phase 5 tree, and both runs failed.
Each failure was a different test, and each of those tests passed when run alone.
1. `modules/hadoop` `InputVerificationSuite`, `a real run files outputs under the label, and its
   sidecars list each input and the route`: `TimeoutException` after 30.823 s against munit's
   default 30 s, with other work running at the same time. The hadoop result was 360/361. Run
   alone, the suite passed 24/24 in 10.9 s.
2. `tests/` `ScannerCapAndSurrogateSuite` R21, `an OpenAlex institution with no name is reported,
   and its IDs stay on the mention`: `IllegalStateException` in a full run with no other load. The
   tests/ result was 176/177. Run alone, the suite passed 21/21.

## Diagnosis (no files changed)
- Hadoop (hadoop-engineer). The root cause is the default 30 s `munitTimeout` with no override
  (`InputVerificationSuite.scala:14`; the test is at `:379`). The test runs the whole DBLP chain of
  11 LocalJobRunner jobs. It is also the first test in the forked JVM to start Hadoop, so it pays
  class-loading and JIT warm-up. It measured 5.2 to 5.5 s idle (median 5.43 s) and 6.3 s alongside
  a second `hadoop/test`. It reached or approached 30 s in 0 of 7 runs. The failure therefore
  needed a slowdown of at least 5.6x from outside load. It is not a hang or a logic defect.
  `ChainIntegrationSuite.scala:25-26` already uses 120 s for the same reason.
- tests/ R21 (test-engineer). It reproduced in 0 of 6 full-project reruns (5x `tests/test`, 1x
  `hadoop/test tests/test`; 1,062 tests passed). No shared state was found: per-suite and per-test
  temp directories, no system properties, forked test JVMs running one at a time, and no
  parallel-execution overrides. The likely throw site, which is inferred, is `modules/hadoop`
  `JobRunner.scala:262`. The root cause is UNKNOWN. The failing run left no evidence: the solo
  rerun overwrote its report XML, and the suite's `afterAll` deleted the job's `_failures/` traces.

## Change (test-only; no production code, no Phase 5 file, no build change)
1. `modules/hadoop/src/test/scala/scholarchain/hadoop/pipeline/InputVerificationSuite.scala`
   (hadoop-engineer): `override val munitTimeout = Duration(120, "s")`, with an explanatory comment
   that matches `ChainIntegrationSuite`. Suite result: 24/24.
2. `tests/src/test/scala/scholarchain/tests/hadoop/Harness.scala` (test-engineer):
   `AdversarialSuite` now records test failures through a final munit `TestTransform`. When any test
   fails, `afterAll` keeps the suite's scratch directory and prints `<Suite>: kept scratch <path>`
   to stderr. Otherwise it deletes the directory as before (pure function
   `AdversarialSuite.finishScratch`). New
   `tests/src/test/scala/scholarchain/tests/hadoop/ScratchKeepSuite.scala` adds 4 tests: keep when
   failed, delete when all pass, an expected `.fail` failure counts as a pass, and the pure
   decision. The deliberate failures run only through a hand-driven `Probe`, so the build stays
   green. On every green run it prints one expected stderr line, `Probe: kept scratch …`, and then
   deletes that directory. Results: `ScratchKeepSuite` 4/4, `ScannerCapAndSurrogateSuite` 21/21.

## Test
Neither change has a fail-before/pass-after feature test. The timeout failure depends on load, and
the R21 cause is unknown. Change 2 makes the next occurrence of R21 leave its trace on disk. It
does not cure it.

## Not done, by human decision
- `Tasks.scala:107` (keeping more lines of a task's failure trace in the exception message).
  Declined.
- No audit of other suites' timeouts. **Known exposure:** other suites that run whole job chains
  under munit's default 30 s, for example `modules/hadoop` `RobustnessSuite` and
  `MixedSnapshotLabelsSuite` and the tests/ adversarial suites, may time out the same way under
  machine load. Nobody has audited them.

## Verification
Three `sbt -batch check` runs in a row on the final tree, with nothing else running:

| Run | Exit | Time | core | hadoop | entity-resolution | tests/ |
|---|---|---|---|---|---|---|
| 1 | 0 | 702 s (done 19:06:25) | 543/543 | 361/361 | 134/134 | 181/181 |
| 2 | 0 | 618 s (done 19:17:00) | 543/543 | 361/361 | 134/134 | 181/181 |
| 3 | 0 | 560 s (done 19:26:33) | 543/543 | 361/361 | 134/134 | 181/181 |

tests/ went from 177 to 181 because of the 4 new `ScratchKeepSuite` tests. After run 3,
`tests/target/test-scratch/` was empty, so no suite failed and no scratch was kept beyond the
deleted `Probe`.

## Decisions and queue unchanged
Decisions, the frozen queue, and er-policy-v2 are unchanged; no Phase 5 file was touched.

## Owners
hadoop-engineer (change 1), test-engineer (change 2), entity-resolution-engineer (this note only).
