# Phase 11 human gate

Decision: ACCEPTED

Accepted commit: recorded in the first commit of Phase 12 (full hash, as in earlier phases)

## Overview
Phase 11 is the adversarial testing and review phase. prompt.md holds the work orders given to the session. The
code-reviewer work order is the one from the course README. Reports: docs/agent-runs/phase-11/ (seven agent
reports in the common contract format, final-report.md, two repair-cycle reports, the AWS runbook and
aws-evidence-summary.md).

## Criteria
- No critical or major verified finding remains: PASS
- Every production behavior has a relevant test: PASS (live-only behavior: open items 3 and 4)
- All tests pass under their declared profiles: PASS (A5 rerun: open item 4)
- No reviewer wrote production code: PASS
- Repair records identify owners and rerun evidence: PASS (see the Finding evidence index in final-report.md)

## Fix rounds
- Two repair cycles, both pre-approved by me.
- The code-reviewer's first review and its reread after cycle 1 returned REQUEST_CHANGES. Its reread after
  cycle 2 returned APPROVE.
- The 12 intentionally failing tests were fixed in production code (7 rag-engineer, 5 service-engineer). No test
  was weakened, deleted or ignored. One existing readiness test was replaced to match the approved CR-03
  contract change, and test 11 was strengthened in place.
- Findings: 12 fixed, 1 resolved (CR-06), 1 accepted (NEW-02), 2 open (NEW-06, NEW-07).

## Results
- I ran `sbt -Dsbt.server.autostart=false -batch check`: exit 0, 2,487 tests, 0 failed, 0 errors
  (LOCAL/FIXTURE). Baseline before the phase: 2,434 tests with 12 failing.
- Per module: core 640, services 137, entity-resolution 153, rag 458, spark 71, storage 428, hadoop 361,
  tests 239.
- REAL-AWS, human-run: read-only suite A0-A4 passed 5/5, 0 failed, 0 skipped (JUnit checked), under the Phase 8
  loader role. Storage bounded suite A5: 3 passed, 1 skipped (Neptune, no cluster). See aws-evidence-summary.md.

## Human decisions
- CR-03 approved: an open circuit breaker makes /readyz return 200 degraded; 503 only when a critical check
  fails.
- NEW-02 accepted as a documented local-only limit (services README, Known limitations).

## Open items
1. NEW-06 (low, rag-engineer): the mixed-script title check also hides legitimate notation such as "NF-κB" and
   labels it instruction-like. Fails safe; needs its own flag and a test.
2. NEW-07 (low, build-engineer and test-engineer): an It run from an sbt shell started without the gate variable
   can pass while running 0 suites. Rule until fixed: check the JUnit suite count and skipped="0" before
   recording any REAL-AWS result.
3. Runbook section B and Neptune are not verified (need Phase 12 resources). Planned for the Phase 14 window.
4. A5 was not rerun after the cycle 1 and 2 changes (it now needs a dedicated test index or an explicit opt-in).
   The earlier A5 run's 3 vectors cannot be checked by key from the saved log; the live count equals the
   Phase 8 count.
5. The profile of the first A1-A4 run was not recorded. A read-only role for the live suite is a Phase 12 item.
6. NEW-04 was verified by review, not by a run without the fix.
7. Carry-overs from earlier phases still open:
   - Phase 9 F1: no test covers GatedPorts.objects.getAtMost delegation.
   - Phase 9 F4: stale version labels in comments (Typed.scala, Workflow.scala).
   - Phase 9 N1: the instruction screen is best-effort, paraphrases pass by design (accepted residual).
   - Phase 10: strict clients reject the new traceId field; single instance, no rate limiting, no CORS,
     unauthenticated health endpoints (accepted in Phase 10); Phase 12 needs and live service and model calls
     (Phase 12 and Phase 14).
   Closed in Phase 11: Phase 9 F3 (stored names and identifiers screened) and the Phase 10 symlink race and
   unbounded read (the intermediate-directory swap is NEW-02, accepted). The Phase 10 gate-round fixes were
   covered by review 1 without a finding, but no Phase 11 report names them explicitly.