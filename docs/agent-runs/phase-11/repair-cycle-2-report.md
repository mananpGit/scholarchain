# Repair cycle 2 report (orchestrator)

Scope:
- NEW-01: screen titles for mixed-script words.
- NEW-03: model-version check on topic and institution confirmation.
- NEW-04: test 11 plants a stale-version hit.
- NEW-05: doc-comment order in Typed.scala.
- The build-level filter for the tests/ It suites.
- NEW-02: accepted as a documented LOCAL-only limit.

Nothing committed. No AWS, Terraform, Anthropic or Voyage calls. No sbt clean. No test weakened, deleted or ignored.

## sbt check (LOCAL/FIXTURE)
- Command: `sbt -Dsbt.server.autostart=false -batch check`, run by test-engineer.
- Result: exit 0, ending "markTestRun: all tests passed". The code-reviewer read the log and confirmed it.
- Log: check-cycle2.log in this scratchpad.

| Module | Passed / Total | Cycle-1 baseline | Delta |
|---|---|---|---|
| core | 640 / 640 | 640 | 0 |
| services | 137 / 137 | 133 | +4 (TitleScriptScreenSuite) |
| entity-resolution | 153 / 153 | 153 | 0 |
| rag | 458 / 458 | 447 | +11 (RepairCycle2Suite) |
| spark | 71 / 71 | 71 | 0 |
| storage | 428 / 428 | 428 | 0 |
| hadoop | 361 / 361 | 361 | 0 |
| tests | 239 / 239 | 239 | 0 (test 11 changed in place) |
| **Total** | **2,487 / 2,487, 0 failed, 0 ignored** | 2,472 | +15 |

The new step checkItGateSelfTest passes. The tests/It and storage/It gates both log that they skip.

## Fixed this cycle (verified by the code-reviewer's re-read)

| ID | Severity | Owner | Fix |
|---|---|---|---|
| NEW-01 | medium | rag-engineer, service-engineer | Flags a word mixing Latin with any other script. No per-script list. Used by looksLikeUnsafeTitle, looksLikeInstruction, DisplayPolicy.title and graph-neighbour titles. Tested with Coptic U+2C9F, Cherokee and Komi Cyrillic. Greek, Han, Cyrillic and accented-Latin titles still pass. |
| NEW-03 | low | rag-engineer | Topic and institution confirmation drops stale-model hits before reading text, with the fixed note |
| NEW-04 | low | test-engineer | Test 11 plants a stale-version hit at distance 0 and asserts the raw store returns it first, so the test fails without the fix |
| NEW-05 | trivial | rag-engineer | Doc comments reordered in Typed.scala |
| Build-level It gate | low | build-engineer | Tests.Filter on SCHOLARCHAIN_TESTS_AWS_IT (exactly "1") for tests/It, shared with storage. checkItGateSelfTest added to check. scholarchain.it.* properties forwarded to the storage It JVM when set. |
| NEW-02 | low (accepted) | service-engineer | Documented in modules/services/README.md "Known limitations": intermediate-directory swap, hard links, FIFO. LOCAL only. |

Fail-without-fix evidence:
- rag: with the fixes disabled, 7 of the 11 RepairCycle2Suite tests failed.
- services: with the screen disabled, 4 of the 4 TitleScriptScreenSuite tests failed.
- tests: test 11 by reasoning, plus a precondition assertion that the raw store returns the stale hit first.

Cycle-1 resolutions still hold, per the code-reviewer.

## Open findings (all low, new from the re-read)

| ID | Severity | Owner | Note |
|---|---|---|---|
| NEW-06 | low | rag-engineer | Mixed-script screening hides legitimate notation such as "NF-κB", "Aβ42" and "GPU加速", and labels the semantic item "instructionLikeText". Fails safe, but the label is misleading and no test pins the behaviour. Suggest a separate mixedScriptText flag and a test that documents the over-refusal. |
| NEW-07 | low | build-engineer, test-engineer | A gated It run from a long-lived sbt shell, or with the variable set to "true", passes with 0 suites. Suggest failing when an It test task is requested with the gate closed, and having the runbook require checking the suite count in the JUnit XML. |
| CR-06 | low | human | Runbook in unowned docs/agent-runs/phase-11/; authorship not confirmed |

## Code-reviewer verdict
APPROVE. All cycle-1 and cycle-2 items are resolved. What remains is low severity or a human action.

## Human actions
1. CR-03 readiness change (from cycle 1): approve before merge.
2. Copy the corrected runbook (aws-integration-runbook.md in this scratchpad) over docs/agent-runs/phase-11/aws-integration-runbook.md, and confirm its authorship (CR-06).
3. Read-only: confirm the earlier A5 run's 3 storage-it vector keys are gone from the live ResearcherProfile index.
4. When recording REAL-AWS It results, check the suite count in the JUnit XML (NEW-07).
5. Review the diff and commit. The new untracked files include:
   - project/ItGate.scala
   - the rag RepairCycle2Suite and AdversarialRepairSuite
   - the services TitleScriptScreenSuite and AdversarialRepairSuite
   - the storage VectorIngestionResumeSuite
   - the tests/ aws, rag, services, spark and storage suites
   - tests/src/it

## Recommendation
Stop here and commit. NEW-06 and NEW-07 are low and can be follow-ups. If you do want one more cycle:
- NEW-06: rag-engineer splits the mixed-script reason from the instruction flag and adds a test that documents the over-refusal.
- NEW-07: build-engineer makes an explicitly requested It test task fail loudly when the gate is closed; test-engineer adds the JUnit-XML suite-count check to the runbook.
