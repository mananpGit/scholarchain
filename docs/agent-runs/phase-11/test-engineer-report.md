STATUS: COMPLETE.
  - LOCAL/FIXTURE: all adversarial tests pass, and the final `sbt check` exits 0 with 2,487 tests.
  - REAL-AWS (human-run): read-only suite A0-A4 passed 5/5; storage suite A5 had 3 passed and 1 skipped.
  - Section B of the runbook is BLOCKED-ON the Phase 14 AWS window.
  OWNER: test-engineer
  WORK ORDER:
    - Initial run: adversarial and cross-module tests for requirements 1 to 21 and gaps 22 to 25, written only under tests/**. Then a local `sbt check` and a bounded AWS runbook.
    - Repair cycle 1: CR-04, CR-07, K-GATE (the shared AWS guard), and the runbook corrections for CR-02 and CR-04.
    - Repair cycle 2: NEW-04, the runbook update for the build-level It gate, and the final `sbt check`.
  FILES CREATED:
    - tests/src/test/scala/scholarchain/tests/rag/RagAdversarialSuite.scala
    - tests/src/test/scala/scholarchain/tests/services/ServicesAdversarialSuite.scala
    - tests/src/test/scala/scholarchain/tests/storage/NeptuneTimeoutSuite.scala
    - tests/src/test/scala/scholarchain/tests/spark/GraphEdgeCasesSuite.scala
    - tests/src/test/scala/scholarchain/tests/aws/AwsGuardedSuite.scala (cycle 1)
    - tests/src/test/scala/scholarchain/tests/aws/AwsGateSuite.scala (cycle 1)
    - tests/src/it/scala/scholarchain/tests/aws/ReadOnlyAwsSuite.scala
    - Scratchpad: aws-integration-runbook.md; check.log, check-cycle1.log, check-cycle2.log, targeted-cycle1.log and new04-suite.log
  FILES MODIFIED: (its own new files, in later cycles)
    - ReadOnlyAwsSuite.scala (CR-04, A0)
    - NeptuneTimeoutSuite.scala (CR-07)
    - ServicesAdversarialSuite.scala (CR-07)
    - RagAdversarialSuite.scala (NEW-04, test 11 only)
    - The scratchpad runbook. The repo copy under docs/agent-runs/phase-11/ was not touched by any agent.
  COMMANDS RUN: (all from the repository root)
    - Initial run:
      - `sbt -Dsbt.server.autostart=false -batch "export tests/Test/dependencyClasspath"`: exit 0.
      - `sbt ... "tests/Test/compile" "tests/It/compile"`: exit 1 (a wrong import), then exit 0.
      - targeted `tests/testOnly` runs: exit 1, as expected.
      - spark suite: exit 0.
      - `tests/scalafmtCheck`: exit 1. Then `tests/Test/scalafmt tests/It/scalafmt`: exit 0.
      - `sbt -Dsbt.server.autostart=false -batch check`: exit 1, 717 s.
    - Cycle 1:
      - `sbt ... "tests/Test/compile" "tests/It/compile"`: exit 0.
      - targeted rag, services, storage and spark suites: exit 0.
      - `tests/testOnly scholarchain.tests.aws.AwsGateSuite`: exit 0.
      - `sbt -Dsbt.server.autostart=false -batch check`: exit 0.
    - Cycle 2:
      - `sbt ... "tests/scalafmt" "tests/testOnly scholarchain.tests.rag.RagAdversarialSuite"`: exit 0.
      - `sbt ... "tests/Test/scalafmt"`: exit 0.
      - `sbt -Dsbt.server.autostart=false -batch check`: exit 0, 775 s.
    - Refused by the fence in cycle 2: a polling loop using $(...), and awk, python3 and bc used for summing. Nothing was run around the fence. The totals were summed by hand.
  TEST RESULTS:
    - Module gate (tests/ project): 239/239 passed. RagAdversarialSuite 16/16, ServicesAdversarialSuite 24/24, NeptuneTimeoutSuite 3/3, GraphEdgeCasesSuite 6/6, AwsGateSuite 4/4.
    - Final `sbt -Dsbt.server.autostart=false -batch check`: exit 0, 2,487 tests, 0 failed, 0 ignored (LOCAL/FIXTURE).
  VALIDATION RESULTS: every step of `check` passed in the final run:
    - scalafmt
    - Test/compile and It/compile
    - checkModuleBoundaries ("9 projects, all edges allowed")
    - checkVersionLedger, checkImagePins and checkRuntimeIsolation
    - checkServicesRuntimeClasspath
    - checkItGateSelfTest
    markTestRun wrote .claude/.last-test-run.
  ASSUMPTIONS:
    - Module totals were matched to modules by summing per-suite lines.
    - SLF4J binds to logback in the forked tests JVM.
    - The 2,472 baseline for cycle 2 is check-cycle1.log.
  RISKS:
    - The gap-25 race tests are stress tests, bounded at 6 s each. A defective implementation could pass by luck.
    - The log-redaction tests cover only the paths they exercise.
    - The AWS guard covers test bodies only, not constructors or beforeAll.
    - The JdkHttpServer test needs loopback sockets.
    - That test 11 fails without the fix is shown by reasoning plus a precondition assertion. It was not shown by a run on code without the fix.
    - NEW-07 (open, low): a gated It run can pass with 0 suites.
  MANUAL ACTION REQUIRED: the human reviews the tests/ diff and commits. When recording REAL-AWS It results, check the suite count in the JUnit XML (NEW-07).
  BLOCKED-ON OWNER: none. NEW-07 runbook text (optional follow-up), shared with build-engineer.
  BLOCKED-ON EVIDENCE: the Phase 14 AWS window: runbook section B (B1 Neptune burst and timeout, B2 QueryAudit idempotency, B3 API auth, B4 CloudWatch redaction, B5 readiness and config, B6 vector-store failure), Neptune, and live model calls.
  NEXT GATE: human commit.

1. Task and scope
- In scope:
  - requirements 1 to 21 (the 21 adversarial categories);
  - known gaps 22 to 25;
  - the AWS runbook;
  - the test-side findings CR-04, CR-07, K-GATE and NEW-04.
- Declined: nothing. test-engineer made no edits under modules/**, build.sbt or docs/**.

2. Changes (each path under tests/)

| Path | Tests | What it covers |
|---|---|---|
| tests/src/test/scala/scholarchain/tests/rag/RagAdversarialSuite.scala | 16 | Gap 22, gap 23, req 11, req 13 (×6), req 17. Test 11 plants a stale-version hit (NEW-04). |
| tests/src/test/scala/scholarchain/tests/services/ServicesAdversarialSuite.scala | 24 | Gap 24 names and identifiers, the 2/12 title, gap 25, req 19, req 20 log redaction and the real-server transport log, req 21 |
| tests/src/test/scala/scholarchain/tests/storage/NeptuneTimeoutSuite.scala | 3 | Req 15. Typed failure within the budget, catalogue templates only, and a 5xx with no SDK text. Call-count assertion. |
| tests/src/test/scala/scholarchain/tests/spark/GraphEdgeCasesSuite.scala | 6 | Req 6 and 7. Quarantine, empty and edgeless graphs, BFS, islands, no NaN. |
| tests/src/test/scala/scholarchain/tests/aws/AwsGuardedSuite.scala | trait | Skips every It test body unless SCHOLARCHAIN_TESTS_AWS_IT is exactly 1 |
| tests/src/test/scala/scholarchain/tests/aws/AwsGateSuite.scala | 4 | The gate decision, closed and open behaviour, and that every It suite extends the guard |
| tests/src/it/scala/scholarchain/tests/aws/ReadOnlyAwsSuite.scala | A0 to A4 | Read-only S3 Vectors, S3 and DynamoDB checks. Requires the expected model version. Not vacuous on 0 hits. |

3. Results

The 12 intentional failures in the initial run all pass after cycle 1:

| # | Test | Initial | Failure message (initial) | Final |
|---|---|---|---|---|
| 1 | rag gap 22: '1,234' is one number | FAIL | NumberScan returns [1.0, 234.0] | PASS |
| 2 | rag gap 22: '12,345,678' is one number | FAIL | returns [12, 345, 678] | PASS |
| 3 | rag gap 23: nodes run from toId to fromId | FAIL | VERIFIED; the text shows "links A to D: D -> C -> A" | PASS |
| 4 | rag gap 23: endpoints in the middle of the list | FAIL | VERIFIED | PASS |
| 5 | rag gap 23: node count is not pathLength + 1 | FAIL | VERIFIED; 4 nodes for "2 hops" | PASS |
| 6 | rag gap 23: a node is visited twice | FAIL | VERIFIED | PASS |
| 7 | rag 11: a hit from another model version is not used | FAIL | a hit from another model version was scored against the query vector | PASS |
| 8 | services gap 24: sourceIdentifier and orcid not shown verbatim | FAIL | DisplayPolicy passed both fields through unscreened | PASS |
| 9 | services gap 24: end to end, a hostile anchor key and ORCID never reach a response | FAIL | POST /v1/query returned both in `resolutions` and `abstention.resolutions` | PASS |
| 10 | services 2/12: Armenian look-alike title is hidden | FAIL | title shown; U+0585 was not in Confusables | PASS |
| 11 | services gap 25: a part swapped for a symlink outside the run directory | FAIL | the outside bytes were returned (1 in 15 reads) | PASS |
| 12 | services gap 25: a part grows past maxBytes | FAIL | a 256 KiB body was returned with maxBytes 1,024 (1 in 143 reads) | PASS |

All other new tests passed in every run: 36 in the initial run, plus the cycle-1 additions. None were skipped.

4. Evidence

| Run | Command | Exit | Output tail |
|---|---|---|---|
| Initial | `sbt -Dsbt.server.autostart=false -batch check` | 1 | "Failed: Total 234, Failed 12, Errors 0, Passed 222"; "(tests / Test / test) sbt.TestsFailedException"; "Total time: 717 s" |
| Cycle 1 | same | 0 | "markTestRun: all tests passed"; 2,472 tests |
| Cycle 2 (final) | same | 0 | "[info] markTestRun: all tests passed; wrote .last-test-run"; "[success] Total time: 775 s" |

- Logs are in the scratchpad: check.log, check-cycle1.log and check-cycle2.log.
- JUnit XML is under tests/target/test-reports/.

5. Gate result

| Run | Passed | Failed | Skipped | Total |
|---|---|---|---|---|
| Before Phase 11 | 2,386 | 0 | 0 | 2,386 |
| Initial | 2,422 | 12 | 0 | 2,434 |
| Cycle 1 | 2,472 | 0 | 0 | 2,472 |
| Final (cycle 2) | 2,487 | 0 | 0 | 2,487 |

Per module in the final run: core 640, services 137, entity-resolution 153, rag 458, spark 71, storage 428, hadoop 361, tests 239.

6. Suspected owners for each failure (routing as made)
- rag-engineer: #1 to #7.
  - NumberScan numeral regex (gap 22).
  - The TypedClaimVerifier and ClaimTemplates path shape (gap 23).
  - The SemanticContextAgent model-version check and the CollabWorld fixture (req 11).
  - The Armenian entries in Confusables (shared with #10).
- service-engineer: #8 to #12.
  - DisplayPolicy screening of candidates and evidence (gap 24, with rag at the source).
  - DisplayPolicy.title (2/12).
  - LocalObjectStore and SnapshotLoader.fromLocal (gap 25).

Appendix A. Coverage of the 21 categories and 4 gaps
- Requirements 1, 3 to 10, 13, 14 and 18 to 21: covered (LOCAL/FIXTURE).
- Requirements 15, 16 and 17: covered locally. Live coverage is pending in runbook section B.
- Requirements 2, 11 and 12: partial in the initial run, covered after the repairs.
- Gaps 22, 23 and 24: defects exposed, then fixed in cycle 1.
- Gap 25: fixed in cycle 1. NEW-02 was accepted as a LOCAL-only limit.

Appendix B. Runbook
- Section A (A0 to A5):
  - A0 to A4 are the read-only ReadOnlyAwsSuite.
  - A5 is the bounded storage It suite. It needs a dedicated test index or an explicit live opt-in, and it verifies its delete.
  - The runbook explains the build-level skip line and that a run showing it is not evidence.
- Section B (B1 to B6) needs Phase 12 resources. Its JVM code is not written yet.
- CR-06: the human confirmed that test-engineer produced the runbook and the human ran it.
