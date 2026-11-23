# Phase 11 final report

**Result:** Phase 11 is complete on the local tree.
- `sbt check` passes with exit 0 and 2,487 of 2,487 tests.
- The code-reviewer's final verdict is APPROVE.
- The human has approved, accepted or resolved every remaining item, except NEW-06 and NEW-07. Those two stay open as follow-ups.
- Nothing is committed yet.

Evidence labels used in this report:
- LOCAL/FIXTURE: run locally against fixtures.
- REAL-AWS: run against live AWS by the human. Agents made no AWS calls.

## Agent reports in this set

These are in the scratchpad, in the Common report contract format:
1. agent-report.md (orchestrator)
2. test-engineer-report.md
3. code-reviewer-report.md
4. rag-engineer-report.md
5. service-engineer-report.md
6. storage-engineer-report.md
7. build-engineer-report.md

## 1. What was built

- **Adversarial and cross-module tests (tests/).** They cover 21 adversarial categories and 4 known gaps (22 to 25) across rag, services, storage and spark. There is also a shared AWS test guard and a gate suite. The tests/ project grew from 186 tests to 239.
- **A read-only REAL-AWS suite.** `ReadOnlyAwsSuite` (A0 to A4) runs in the It config, behind the gate.
- **Production fixes in rag, services and storage** for the defects the tests and the review exposed (section 3).
- **A build-level It gate.** tests/It and storage/It run only when their variable is exactly "1". A gate self-test runs inside `sbt check`.
- **An AWS integration runbook,** produced by test-engineer and run by the human.
- **New module tests from the owners:**
  - rag: 23 (`AdversarialRepairSuite` 12, `RepairCycle2Suite` 11).
  - services: 19 (`AdversarialRepairSuite`, the readiness-contract tests in `AuthAndHealthSuite`, and `TitleScriptScreenSuite` 4).
  - storage: 6 (`VectorIngestionResumeSuite`).

## 2. sbt check (LOCAL/FIXTURE)

- **Command:** `sbt -Dsbt.server.autostart=false -batch check`, run by test-engineer from the repository root.
- **Final run:** exit 0, 2,487 passed, 0 failed, 0 ignored. The log ends "markTestRun: all tests passed".
- **Log:** check-cycle2.log in the scratchpad. The code-reviewer read it and confirmed the totals.

| Module | Final run | Phase 11 initial run | Before Phase 11 |
|---|---|---|---|
| core | 640 / 640 | 640 / 640 | 640 |
| services | 137 / 137 | 118 / 118 | 118 |
| entity-resolution | 153 / 153 | 153 / 153 | 153 |
| rag | 458 / 458 | 435 / 435 | 435 |
| spark | 71 / 71 | 71 / 71 | 71 |
| storage | 428 / 428 | 422 / 422 | 422 |
| hadoop | 361 / 361 | 361 / 361 | 361 |
| tests | 239 / 239 | 222 / 234 (12 intentional failures) | 186 |
| **Total** | **2,487 / 2,487, exit 0** | 2,422 / 2,434, exit 1 | 2,386 |

There was also an intermediate run after repair cycle 1: exit 0, 2,472 of 2,472.

Every other step in the final check passed:
- scalafmt
- compilation of Test and It
- checkModuleBoundaries
- checkVersionLedger
- checkImagePins
- checkRuntimeIsolation
- checkServicesRuntimeClasspath
- checkItGateSelfTest

## 3. What was fixed

| ID | Severity | Owner | Fix |
|---|---|---|---|
| Gap 22 (2 tests) | known defect | rag-engineer | Thousands-grouped numerals are read as one number |
| Gap 23 (4 tests) | known defect | rag-engineer | Path shape is enforced: endpoints, node count, no repeats |
| Req 11 (1 test) | known defect | rag-engineer | Semantic hits embedded with another model version are excluded, with a fixed note |
| Gap 24 (2 tests), plus the evidence path (K-24b) | known defect | rag-engineer, service-engineer | sourceIdentifier and orcid are screened at the source and on display, and shown as "withheld" when unsafe |
| Armenian title (1 test) | known defect | rag-engineer, service-engineer | Armenian look-alikes were added to the fold table. NEW-01 then closed the general class. |
| Gap 25 (2 tests) | known defect | service-engineer | Files are opened without following links, real paths are checked, and reads are bounded |
| CR-01 | high | storage-engineer | A deterministic run-status.json, so a resumed ingest run can reach Succeeded |
| CR-02 | medium | storage-engineer, test-engineer | The storage It suite needs a dedicated index or an explicit live opt-in, and verifies its delete. Runbook A5 was corrected. |
| CR-03 | medium | service-engineer | **Approved by the human.** An open circuit breaker makes /readyz return 200 degraded. It returns 503 only when a critical check fails. |
| CR-04 | medium | test-engineer | The AWS suite can no longer pass vacuously, and the expected model version is now required. Runbook A2 was corrected. |
| CR-05 | low | service-engineer | Malformed percent-encoding returns 400 INVALID_QUERY or INVALID_CURSOR |
| CR-06 | low (ownership) | human | **Resolved.** The runbook was produced by test-engineer and run by the human. |
| CR-07 | low | test-engineer | Call-count assertion; log-redaction checks now cover nested causes and stack frames; bounded waits; a real-server transport-log test |
| K-GATE | low | test-engineer, build-engineer | A shared in-suite AWS guard (cycle 1) and a build-level It filter with a self-test (cycle 2) |
| NEW-01 | medium | rag-engineer, service-engineer | Titles are screened for words that mix Latin with any other script. Tested with Coptic U+2C9F, Cherokee and Komi. Single-script non-Latin titles still show. |
| NEW-03 | low | rag-engineer | The model-version check now also applies to topic and institution confirmation |
| NEW-04 | low | test-engineer | Test 11 plants a stale-version hit and fails without the fix |
| NEW-05 | trivial | rag-engineer | Doc comment order in Typed.scala |

No test was weakened, deleted or ignored.

## 4. Open or accepted

| ID | Severity | Owner | Status |
|---|---|---|---|
| NEW-02 | low | service-engineer | **Accepted** as a documented local-only limit (modules/services/README.md, "Known limitations"). It covers an intermediate-directory swap, hard links and a FIFO. |
| NEW-06 | low | rag-engineer | **Open**, a follow-up not fixed in Phase 11. Mixed-script screening over-refuses legitimate notation such as "NF-κB", "Aβ42" and "GPU加速", and labels it instruction-like. It fails safe. |
| NEW-07 | low | build-engineer, test-engineer | **Open**, a follow-up not fixed in Phase 11. A gated It run can pass with 0 suites in two cases: from a long-lived sbt shell started without the variable, or with the variable set to something other than "1". Mitigation: check the suite count in the JUnit XML. |

## 5. REAL-AWS evidence

All REAL-AWS results below come from the human, and are recorded as given. No agent ran any AWS call.

**Verified by REAL-AWS:**
- **Read-only suite, rerun on the final code.** `ReadOnlyAwsSuite` A0 to A4: 5 of 5 passed, 0 failed, 0 skipped. The human checked the JUnit XML. The run used the Phase 8 loader role.
- **Read-only suite under the bounded-write integration role.** A3 and A4 fail with AccessDenied, which is expected for that role. A1 to A4 therefore need a read profile, not the A5 profile. A proper read-only role is a Phase 12 item.
- **The first A1 to A4 run** passed 4 of 4, but it did not record which profile it used.
- **Storage suite (A5).** 3 passed, 1 skipped.
- **The earlier A5 run's 3 test vectors.** A key-level check is not possible from the saved log, because that log predates key logging. The live ResearcherProfile index count is 3,982, which equals the Phase 8 count.

**Not verified by REAL-AWS:**
- Runbook section B, which needs Phase 12 resources:
  - B1: Neptune burst and timeout.
  - B2: QueryAudit create-once and idempotency.
  - B3: API auth and malformed input.
  - B4: CloudWatch log redaction.
  - B5: readiness and config omission.
  - B6: vector-store failure.
- Neptune: covered locally only, by NeptuneTimeoutSuite and the storage timeout suites.
- Live LLM calls: no Anthropic or Voyage call was made in Phase 11. The LLM path is tested only with fixtures and stubs.

## 6. Runbook copies

The repo copy, `docs/agent-runs/phase-11/aws-integration-runbook.md`, has a corrected line 3 (status). The scratchpad copy does not, so the repo copy is the current one.

## Finding evidence index

The test and suite names below come from the repair-cycle reports and the agents' reports. Where no specific test is named, the table says so.

Rerun evidence, by short name:
- **check-1:** the full `sbt check` after cycle 1. Exit 0, 2,472 tests (check-cycle1.log).
- **check-2:** the final full `sbt check` after cycle 2. Exit 0, 2,487 tests (check-cycle2.log).
- **targeted-1:** test-engineer's targeted rerun in cycle 1. Exit 0. RagAdversarialSuite 16/16, ServicesAdversarialSuite 24/24, NeptuneTimeoutSuite 3/3, GraphEdgeCasesSuite 6/6, plus AwsGateSuite 4/4.
- **reread-1 and reread-2:** the code-reviewer's rereads after each cycle.

### Review findings

| ID | Severity | Owner | Status | Tests or suites that cover it | Rerun evidence |
|---|---|---|---|---|---|
| CR-01 | high | storage-engineer | fixed | storage VectorIngestionResumeSuite (6 tests: ledger, manifest-put and registry failures, then resume; identical run-status bytes; a differing record is still a Conflict) | storage gate in cycle 1, exit 0, storage 428. A negative check with the old driver: 4 of 6 failed with a `_provenance.json` Conflict. check-1, check-2, reread-1. |
| CR-02 | medium | storage-engineer, test-engineer (runbook) | fixed | storage BoundedAwsIntegrationSuite (It): the target-index gate and the GetVectors check after DeleteVectors. No local Test-scope test named. | It compiled only, locally. Human-run A5: 3 passed, 1 skipped, as given. The reports do not say whether that run used the fixed suite. Otherwise only check-1, check-2 and reread-1. |
| CR-03 | medium | service-engineer | fixed; approved by the human | services AuthAndHealthSuite test "CR-03: readiness reports an open breaker as degraded with 200, not as not ready"; services AdversarialRepairSuite (CR-03 cases); the readyz.json example | services gate in cycle 1, exit 0, services 133. check-1, check-2, reread-1. Human decision: approved. |
| CR-04 | medium | test-engineer | fixed | tests ReadOnlyAwsSuite (It) A0 to A4 | Human REAL-AWS rerun on the final code: A0 to A4 passed 5/5, 0 failed, 0 skipped (JUnit checked), under the Phase 8 loader role. Locally it is compiled only (check-1, check-2). reread-1. |
| CR-05 | low | service-engineer | fixed | services AdversarialRepairSuite (CR-05 cases) | services gate in cycle 1, exit 0. check-1, check-2, reread-1. |
| CR-06 | low (ownership) | human | resolved | none (no code change) | Human decision: the runbook was produced by test-engineer and run by the human. |
| CR-07 | low | test-engineer | fixed | tests NeptuneTimeoutSuite (call-count assertion); tests ServicesAdversarialSuite (redaction across causes and stack frames, bounded wait, and test "20: through the real JdkHttpServer on localhost, ...") | targeted-1, check-1, check-2, reread-1 |
| K-24b (refinement of gap 24) | known item | service-engineer, rag-engineer | fixed | services AdversarialRepairSuite "gap 24 evidence: ..." (3 tests); rag AdversarialRepairSuite gap 24 tests (3) | services and rag gates in cycle 1, exit 0. check-1, check-2, reread-1. |
| K-GATE (refinement) | low | test-engineer, build-engineer | fixed | tests AwsGateSuite (4); the build step checkItGateSelfTest | AwsGateSuite run in cycle 1 (exit 0). build-engineer's `tests/It/testOnly *` with the gate closed ran 0 suites and printed the skip line. check-2 (checkItGateSelfTest passed). reread-2. |
| NEW-01 | medium | rag-engineer, service-engineer | fixed | rag RepairCycle2Suite: Coptic U+2C9F, Cherokee, Komi Cyrillic, zero-width and mathematical forms are flagged; single-script Greek, Han, Cyrillic and accented Latin pass. services TitleScriptScreenSuite (4 tests: /v1/query, /v1/evidence, graph neighbours). | rag gate exit 0 (rag 458) and services gate exit 0 (services 137) in cycle 2. Fail-without-fix probes: rag 7 of 11 failed; services 4 of 4 failed. check-2, reread-2. |
| NEW-02 | low | service-engineer | accepted | none. Documented in modules/services/README.md, "Known limitations". | Human decision: accepted as a local-only limit. reread-2 confirmed the README text. |
| NEW-03 | low | rag-engineer | fixed | rag RepairCycle2Suite (the NEW-03 stale-confirmation tests; reread-2 cites lines 110-138) | rag gate in cycle 2, exit 0. Fail-without-fix probe: the 3 NEW-03 tests failed. check-2, reread-2. |
| NEW-04 | low | test-engineer | fixed | tests RagAdversarialSuite test "11: a hit embedded by another model version is not used as semantic evidence", with a precondition assertion | Targeted `tests/testOnly ...RagAdversarialSuite` in cycle 2: exit 0, 16/16. check-2, reread-2. That it fails without the fix is shown by reasoning only. |
| NEW-05 | trivial | rag-engineer | fixed | none (doc comment only) | Only check-2 plus reread-2 |
| NEW-06 | low | rag-engineer | open | none. The reviewer notes no test pins this behaviour. | None (not fixed) |
| NEW-07 | low | build-engineer, test-engineer | open | none. checkItGateSelfTest covers the gate predicate, not the 0-suite pass. | None (not fixed). Mitigation: check the suite count in the JUnit XML. |

### The 12 intentionally failing tests, grouped by owner

All 12 failed in the initial `sbt check` (exit 1, 2,422 of 2,434 passed) and passed in check-1 and check-2.

**rag-engineer (7 tests)**

| Tests | Severity | Status | Covering tests | Rerun evidence |
|---|---|---|---|---|
| gap 22 (2): tests RagAdversarialSuite "gap 22: '1,234' is read as the one number 1234…" and "'12,345,678' is read as one number" | known defect | fixed | the same 2 tests, plus the gap-22 control; rag AdversarialRepairSuite gap 22 tests | rag gate in cycle 1, exit 0 (rag 447, RagAdversarialSuite 16/16). targeted-1, check-1, check-2, reread-1. |
| gap 23 (4): tests RagAdversarialSuite gap 23 (reversed nodes; endpoints in the middle; node count not pathLength + 1; a node visited twice) | known defect | fixed | the same 4 tests, plus the gap-23 control; rag AdversarialRepairSuite gap 23 tests | same as gap 22 |
| req 11 (1): tests RagAdversarialSuite "11: a hit embedded by another model version is not used" | known defect | fixed | the same test, hardened in cycle 2 (NEW-04); rag AdversarialRepairSuite req 11 tests (3) | same as gap 22, plus the cycle-2 targeted rerun (16/16) and check-2 |

**service-engineer (5 tests; rag-engineer shared gap 24 and the Armenian fold)**

| Tests | Severity | Status | Covering tests | Rerun evidence |
|---|---|---|---|---|
| gap 24 (2): tests ServicesAdversarialSuite "gap 24: stored text in sourceIdentifier and orcid is not shown verbatim" and "gap 24: end to end, a hostile anchor key and ORCID never reach a response body" | known defect | fixed | the same 2 tests; services AdversarialRepairSuite gap 24 cases; rag AdversarialRepairSuite gap 24 tests | services gate in cycle 1, exit 0 (services 133, ServicesAdversarialSuite 23/23). targeted-1, check-1, check-2, reread-1. |
| 2/12 (1): tests ServicesAdversarialSuite "2/12: a title spelling an instruction with Armenian look-alike letters is hidden" | known defect | fixed | the same test; rag AdversarialRepairSuite Armenian tests (2). The general class is closed by NEW-01 (RepairCycle2Suite, TitleScriptScreenSuite). | It passed in service-engineer's cycle-1 baseline run, after rag's Confusables change. targeted-1, check-1, check-2, reread-1 (partial), reread-2 (resolved). |
| gap 25 (2): tests ServicesAdversarialSuite "gap 25: a part swapped for a symlink to outside the run directory is never read" and "gap 25: a part that grows past maxBytes between size check and read is refused" | known defect | fixed; the remaining risk is NEW-02 (accepted) | the same 2 tests (stress tests, bounded at 6 s), plus the gap-25 control; services AdversarialRepairSuite (manifest symlink case) | services gate in cycle 1, exit 0. targeted-1, check-1, check-2, reread-1. |

## 7. Freeze check

This check was read-only:
- I ran `git status --porcelain --untracked-files=all` and `git diff --stat` from the repository root.
- I compared file modification times against the final sbt check log (`check-cycle2.log`) using `find -newer`, over:
  - every changed or untracked path;
  - all source trees of core, hadoop, spark and entity-resolution;
  - `project/` build files and `.scalafmt.conf`.

The code-reviewer's final APPROVE was given after it read that log.

`git diff --stat`: 24 tracked files changed, 915 insertions and 147 deletions. There are 19 untracked files, so 43 changed or untracked files in total.

**Production code (17, all modified):**
- `modules/rag/src/main/scala/scholarchain/rag/workflow/Resolver.scala`
- `modules/rag/src/main/scala/scholarchain/rag/workflow/SemanticAgent.scala`
- `modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala`
- `modules/rag/src/main/scala/scholarchain/rag/workflow/Untrusted.scala`
- `modules/rag/src/main/scala/scholarchain/rag/workflow/Verification.scala`
- `modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala`
- `modules/services/src/main/scala/scholarchain/services/api/ApiError.scala`
- `modules/services/src/main/scala/scholarchain/services/app/DisplayPolicy.scala`
- `modules/services/src/main/scala/scholarchain/services/app/GraphService.scala`
- `modules/services/src/main/scala/scholarchain/services/app/Health.scala`
- `modules/services/src/main/scala/scholarchain/services/http/Http.scala`
- `modules/services/src/main/scala/scholarchain/services/http/JdkHttpServer.scala`
- `modules/services/src/main/scala/scholarchain/services/http/Router.scala`
- `modules/services/src/main/scala/scholarchain/services/runtime/LocalObjectStore.scala`
- `modules/services/src/main/scala/scholarchain/services/runtime/ServicesRuntime.scala`
- `modules/storage/src/main/scala/scholarchain/storage/ingest/VectorIngestionDriver.scala`
- `modules/storage/src/main/scala/scholarchain/storage/provenance/LoadRecorder.scala`

**Tests (16):**

Modified:
- `modules/rag/src/test/scala/scholarchain/rag/workflow/CollabWorld.scala`
- `modules/services/src/test/resources/examples/readyz.json`
- `modules/services/src/test/scala/scholarchain/services/AuthAndHealthSuite.scala`
- `modules/storage/src/it/scala/scholarchain/storage/it/BoundedAwsIntegrationSuite.scala`

Untracked:
- `modules/rag/src/test/scala/scholarchain/rag/workflow/AdversarialRepairSuite.scala`
- `modules/rag/src/test/scala/scholarchain/rag/workflow/RepairCycle2Suite.scala`
- `modules/services/src/test/scala/scholarchain/services/app/AdversarialRepairSuite.scala`
- `modules/services/src/test/scala/scholarchain/services/app/TitleScriptScreenSuite.scala`
- `modules/storage/src/test/scala/scholarchain/storage/ingest/VectorIngestionResumeSuite.scala`
- `tests/src/it/scala/scholarchain/tests/aws/ReadOnlyAwsSuite.scala`
- `tests/src/test/scala/scholarchain/tests/aws/AwsGateSuite.scala`
- `tests/src/test/scala/scholarchain/tests/aws/AwsGuardedSuite.scala`
- `tests/src/test/scala/scholarchain/tests/rag/RagAdversarialSuite.scala`
- `tests/src/test/scala/scholarchain/tests/services/ServicesAdversarialSuite.scala`
- `tests/src/test/scala/scholarchain/tests/spark/GraphEdgeCasesSuite.scala`
- `tests/src/test/scala/scholarchain/tests/storage/NeptuneTimeoutSuite.scala`

**Build files (2):**
- `build.sbt` (modified)
- `project/ItGate.scala` (untracked)

**Docs (8):**

Modified:
- `modules/services/README.md`
- `modules/storage/STORAGE-DESIGN.md`

Untracked, placed by the human:
- `docs/agent-runs/phase-11/aws-evidence-summary.md`
- `docs/agent-runs/phase-11/aws-integration-runbook.md`
- `docs/agent-runs/phase-11/code-reviewer-report.md`
- `docs/agent-runs/phase-11/repair-cycle-1-report.md`
- `docs/agent-runs/phase-11/repair-cycle-2-report.md`
- `docs/agent-runs/phase-11/test-engineer-report.md`

**Newer than the final sbt check log:** only the 6 files under `docs/agent-runs/phase-11/`.

**Not newer than the log:**
- every production, test and build file listed above;
- the two module docs (`modules/services/README.md`, `modules/storage/STORAGE-DESIGN.md`);
- every file in the core, hadoop, spark and entity-resolution source trees;
- `project/` build files and `.scalafmt.conf`.

**Result: frozen.**
- Nothing outside `docs/` is newer than the final sbt check log.
- The set of changed code, test and build files is the same set the code-reviewer reread for its APPROVE.
- So no source, build or test file changed after the final APPROVE.

This conclusion rests on modification times and the git file list. File contents were not re-hashed against the reviewed versions.
