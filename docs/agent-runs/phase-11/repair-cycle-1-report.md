# Repair cycle 1 report (orchestrator)

Scope: one cycle. Code-reviewer review, then group by owner, route the fixes, rerun the adversarial tests and the full check, then the code-reviewer's re-read. Nothing committed. No AWS, Terraform, Anthropic or Voyage calls by any agent. No sbt clean.

## sbt check (LOCAL/FIXTURE)
- Command: `sbt -Dsbt.server.autostart=false -batch check`, run by test-engineer.
- Result: exit 0, ending "markTestRun: all tests passed". The code-reviewer read the log and confirmed it.
- Log: check-cycle1.log in this scratchpad.

| Module | Passed / Total | Baseline |
|---|---|---|
| core | 640 / 640 | 640 |
| services | 133 / 133 | 118 |
| entity-resolution | 153 / 153 | 153 |
| rag | 447 / 447 | 435 |
| spark | 71 / 71 | 71 |
| storage | 428 / 428 | 422 |
| hadoop | 361 / 361 | 361 |
| tests | 239 / 239 | 234 (12 failing) |
| **Total** | **2,472 / 2,472, 0 failed, 0 ignored** | 2,434, 12 failing |

Targeted adversarial rerun: RagAdversarialSuite 16/16, ServicesAdversarialSuite 24/24, NeptuneTimeoutSuite 3/3, GraphEdgeCasesSuite 6/6, AwsGateSuite 4/4.

## Fixed (verified by the code-reviewer's re-read)

| ID | Severity | Owner | Fix |
|---|---|---|---|
| gap 22 (2 tests) | known | rag-engineer | Thousands-grouped numerals parse as one number |
| gap 23 (4 tests) | known | rag-engineer | PathShape.wellFormed enforced in the verifier and the templates |
| req 11 (1 test) | known | rag-engineer | Stale-model semantic hits excluded with a fixed note |
| gap 24 (2 tests), plus resolver and evidence paths | known | rag-engineer, service-engineer | sourceIdentifier and orcid screened at the source and on display, "withheld" when unsafe |
| Armenian title (1 test) | known | rag-engineer | Armenian look-alikes added to Confusables |
| gap 25 (2 tests), plus SnapshotLoader | known | service-engineer | No-follow open, real-path checks, bounded read |
| CR-01 | high | storage-engineer | Deterministic run-status.json, so a resumed ingest run can reach Succeeded |
| CR-02 | medium | storage-engineer, test-engineer | It suite needs a dedicated index or a live opt-in, verifies its delete; runbook A5 corrected |
| CR-03 | medium | service-engineer | /readyz returns 200 "degraded" on an open breaker, 503 only on a critical failure. Needs human approval. |
| CR-04 | medium | test-engineer | AWS suite no longer passes vacuously; expected model version required; runbook A2 corrected |
| CR-05 | low | service-engineer | Malformed percent-encoding gives 400 INVALID_QUERY or INVALID_CURSOR |
| CR-07 | low | test-engineer | Call-count assertion, redaction checks on causes and stack frames, bounded wait, real-server log test |

## Open

| ID | Severity | Owner | Note |
|---|---|---|---|
| NEW-01 | medium | rag-engineer, service-engineer | Titles using look-alike letters from scripts not in the fold table (for example Coptic U+2C9F) bypass the instruction screen. Fix: apply the non-Latin-letter screen to titles. Remainder of the Armenian/title item. |
| AWS gate, build level | low | build-engineer | The tests/ It config has no build-level filter. The shared guard already prevents any AWS call. |
| NEW-02 | low | service-engineer | LocalObjectStore: an intermediate directory can be swapped between the checks; hard links are not detected. LOCAL only, attacker needs write access. |
| NEW-03 | low | rag-engineer | confirmSubject ignores the model-version check; the entity ID stays grounded by exact hash-verified text. |
| NEW-04 | low | test-engineer | RagAdversarialSuite test 11 now passes without the fix, because the fixture has no stale hit. Inject one, or relabel it a control. |
| NEW-05 | trivial | rag-engineer | Misplaced scaladoc in Typed.scala, so TypedClaimVerifier loses its doc |
| CR-06 | low | human | Runbook in unowned docs/agent-runs/phase-11/; authorship not confirmed |

No test was weakened, deleted or ignored. The code-reviewer judged the AuthAndHealthSuite readiness-test replacement a legitimate CR-03 contract change, not a weakened test.

## Code-reviewer verdict after the re-read
REQUEST_CHANGES (one medium item, NEW-01; everything else resolved or low).

## Human actions
1. Approve or reject the CR-03 readiness change. It is security- and operations-relevant and affects the Phase 12 health-check path.
2. Copy the corrected runbook (aws-integration-runbook.md in this scratchpad) over docs/agent-runs/phase-11/aws-integration-runbook.md, and confirm its authorship (CR-06).
3. Read-only: check that the earlier A5 run's 3 storage-it vector keys are gone from the live ResearcherProfile index (runbook A5). Any deletion is a human action.
4. Future storage It runs need SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX or SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1. Future tests It runs need SCHOLARCHAIN_TESTS_AWS_EXPECTED_MODEL_VERSION.
5. A vector-ingest run already stuck in the CR-01 state needs a new retryGeneration.
6. Review the diff and commit.

## Recommendation for the next cycle
Run one short cycle:
- NEW-01: rag-engineer adds a non-Latin-letter title screen; service-engineer applies it in DisplayPolicy.title and GraphService.
- NEW-04: test-engineer injects a stale hit.
- NEW-05: rag-engineer moves the doc.
- Optionally: NEW-03 (rag) and the build-level It filter (build-engineer).

Then `sbt check` and a final re-read. Accept NEW-02 as a documented LOCAL-only limit, unless you want it closed.
