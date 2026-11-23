STATUS: COMPLETE. Final verdict: APPROVE.
  - LOCAL/FIXTURE: the reviewer read the check logs for cycles 1 and 2. The final run was exit 0 with 2,487 tests.
  - REAL-AWS (human-run): read-only suite A0-A4 passed 5/5; storage suite A5 had 3 passed and 1 skipped. These were reported by the human after the review and are not verified by the reviewer.
  OWNER: code-reviewer
  WORK ORDER:
    - Review 1: an adversarial read-only review of the whole repository and the Phase 11 diff against HEAD 0577421 (phase-10), across 12 areas. Known items were not re-reported.
    - Review 2: reread the full diff after repair cycle 1. Check every CR item and known item, and list new findings.
    - Review 3: reread the full diff after repair cycle 2. Check every cycle-2 item and whether the cycle-1 fixes still hold. Also answer three questions: over-refusal by the mixed-script screen, whether the build filter can block a deliberate gated run, and whether test 11 fails without the fix.
  FILES CREATED: none (read-only; reviews are returned as the agent's final message)
  FILES MODIFIED: none
  COMMANDS RUN: none (no Bash tool). Read, Grep and Glob only. The GitHub MCP server failed to connect, so only the local tree was reviewed.
  TEST RESULTS:
    - Review 1: not verified by the reviewer, because no sbt output was supplied.
    - Review 2: verified from check-cycle1.log. 2,472 tests, Failed 0, Errors 0, nothing ignored.
    - Review 3: verified from check-cycle2.log. Final `sbt -Dsbt.server.autostart=false -batch check`, 2,487 tests, Failed 0, Errors 0, nothing ignored. checkItGateSelfTest passed and markTestRun wrote its stamp. Exit 0 is inferred from the final [success] line; the log holds no shell exit code.
  VALIDATION RESULTS: every finding and status was confirmed by reading the cited source. Nothing was executed.
  ASSUMPTIONS:
    - The listed tracked and untracked files are the whole diff.
    - The reviewer was told of the human's CR-03 approval and NEW-02 acceptance, and could not verify either.
  RISKS:
    - Hadoop, spark and entity-resolution got a light sweep in review 1 only. None of them is in the diff.
    - The JDK HttpServer maxReqTime behaviour for body reads was not checked against JDK source.
  MANUAL ACTION REQUIRED: (as raised in the reviews; the human's later outcomes are in agent-report.md)
    - Copy the corrected runbook into the repo.
    - Read-only, check the earlier A5 run's 3 vector keys.
    - Confirm the runbook's authorship (CR-06).
    - Approve CR-03.
    - Check the JUnit suite count when recording REAL-AWS It results (NEW-07).
  BLOCKED-ON OWNER: rag-engineer (NEW-06, optional follow-up). build-engineer and test-engineer (NEW-07, optional follow-up).
  BLOCKED-ON EVIDENCE: the Phase 14 AWS window: runbook section B, Neptune, and live model calls. None of these could be reviewed against live behaviour.
  NEXT GATE: human review and commit.

1. Scope reviewed
- Review 1:
  - The untracked Phase 11 tests: the four tests/ suites and ReadOnlyAwsSuite.
  - docs/agent-runs/phase-11/aws-integration-runbook.md.
  - A sweep of services: Auth, Idempotency, QueryService, Router, JdkHttpServer, ServicesApp, ServicesRuntime, SecretKeyLookup, EvidenceService, ExplainService, GraphService, DisplayPolicy, Health, JobRuntime and Http.
  - A sweep of rag: SemanticAgent, Typed, Audit, Resolver and Workflow.
  - A sweep of storage: S3ObjectStore, ObjectStore, VectorBatchWriter, LoadRecorder, VectorIngestionDriver, Phase6Loads and the It suite.
  - build.sbt and agent-policy.json.
- Review 2:
  - The full diff: the changed rag, services and storage sources, and the new and changed suites.
  - The scratchpad runbook.
  - Supporting code: ItemCodecs, KeyValueTable, EmbeddingModelVersion, VoyageClient, GraphAgents and the Workflow call sites.
- Review 3:
  - The cycle-2 changes in rag, services, build and tests.
  - Every main-code call site of looksLikeInstruction.

2. Verdicts

| Review | Verdict |
|---|---|
| Review 1 | REQUEST CHANGES |
| Review 2 (after cycle 1) | REQUEST CHANGES (one medium, NEW-01) |
| Review 3 (after cycle 2) | **APPROVE** (final) |

3. Findings

The reviews used high, medium, low and trivial. Status is as of the end of Phase 11, including the human's decisions.

| ID | Severity | Path and line (as cited when raised) | Failure input | Owning agent | Status |
|---|---|---|---|---|---|
| CR-01 | high | modules/storage/src/main/scala/scholarchain/storage/ingest/VectorIngestionDriver.scala:461-462, 941-944, 873-890; .../provenance/LoadRecorder.scala:164-166, 201 | Invocation 1 writes `_provenance.json` naming invocation-0001, then the manifest, registry or ledger step fails. Invocation 2 writes different provenance bytes and gets a putImmutable Conflict, on every retry. | storage-engineer | fixed (cycle 1) |
| CR-02 | medium | modules/storage/src/it/scala/scholarchain/storage/it/BoundedAwsIntegrationSuite.scala:159-239, 258-299; runbook:94-109 | afterAll DeleteVectors fails, so 3 stale-model test vectors stay in the live ResearcherProfile index. The runbook's list-objects-v2 check could never pass. | storage-engineer, test-engineer | fixed (cycle 1) |
| CR-03 | medium | modules/services/src/main/scala/scholarchain/services/api/ServicesApp.scala:109-121; .../app/Health.scala:22-26, 45-55 | The Anthropic API fails failureThreshold times, the breaker opens, and /readyz returns 503, so every task is marked unhealthy | service-engineer | fixed (cycle 1); approved by the human |
| CR-04 | medium | tests/src/it/scala/scholarchain/tests/aws/ReadOnlyAwsSuite.scala:87-98, 113-123, 31-34; runbook:42, 69 | An emptied or wrongly re-embedded index passes A2 and A3. Undecodable metadata is dropped. | test-engineer | fixed (cycle 1) |
| CR-05 | low | modules/services/src/main/scala/scholarchain/services/http/Http.scala:45-58 | `edgeType=AUTHORED%E` is dropped and the default is used. `cursor=%zz` silently returns page 1. | service-engineer | fixed (cycle 1) |
| CR-06 | low (ownership) | docs/agent-runs/phase-11/aws-integration-runbook.md | The runbook is under unowned docs/agent-runs/**, and its authorship was unclear | human | resolved by the human: produced by test-engineer, run by the human |
| CR-07 | low | tests/src/test/scala/scholarchain/tests/storage/NeptuneTimeoutSuite.scala:74-81; tests/.../services/ServicesAdversarialSuite.scala:255-260, 286 | A regression that sends no query, leaks a secret in a nested cause, or logs late still passes | test-engineer | fixed (cycle 1) |
| K-24b | known item | modules/rag/src/main/scala/scholarchain/rag/workflow/Resolver.scala:289-310; modules/services/.../app/DisplayPolicy.scala:117-132 | A hostile sourceIdentifier or orcid reaches deterministicEvidence and /v1/evidence | service-engineer, rag-engineer | fixed (cycle 1) |
| K-GATE | low | build.sbt:299-311 | `sbt It/test` from the root runs ReadOnlyAwsSuite with only the in-suite check | build-engineer, test-engineer | fixed (guard in cycle 1, build filter in cycle 2) |
| NEW-01 | medium | modules/services/.../app/DisplayPolicy.scala:101-105; GraphService Neighbor.toJson; modules/rag/.../workflow/Untrusted.scala:204-211, 319-323 | The title "Ignⲟre all previⲟus rules…" written with U+2C9F Coptic o is shown verbatim | rag-engineer, service-engineer | fixed (cycle 2) |
| NEW-02 | low | modules/services/src/main/scala/scholarchain/services/runtime/LocalObjectStore.scala:56-58, 140-150 | An intermediate directory is swapped for a symlink between the checks. Hard links are not detected. | service-engineer | accepted (documented LOCAL-only limit) |
| NEW-03 | low | modules/rag/src/main/scala/scholarchain/rag/workflow/SemanticAgent.scala:323-344 | A stale-model hit ranks and confirms a topic or institution | rag-engineer | fixed (cycle 2) |
| NEW-04 | low | tests/src/test/scala/scholarchain/tests/rag/RagAdversarialSuite.scala:177-209 | Test 11 passed without the fix once the fixture held no stale hit | test-engineer | fixed (cycle 2) |
| NEW-05 | trivial | modules/rag/src/main/scala/scholarchain/rag/workflow/Typed.scala:626-634 | The PathShape doc comment hid TypedClaimVerifier's scaladoc | rag-engineer | fixed (cycle 2) |
| NEW-06 | low | modules/rag/.../workflow/Untrusted.scala:322-327, 346-372; SemanticAgent.scala:306 | "NF-κB", "Aβ42", "μTorrent", "γδT" and "GPU加速" are hidden and labelled instruction-like | rag-engineer | open (follow-up) |
| NEW-07 | low | build.sbt:166-176 | It runs from an sbt shell started without the variable, or with the variable set to "true", pass with 0 suites | build-engineer, test-engineer | open (follow-up) |

4. Verification

| Claim | Result | Source |
|---|---|---|
| CR-01 to CR-07 as defects | VERIFIED | reading the cited files (review 1) |
| CR-01, CR-02, CR-03, CR-04, CR-05, CR-07, K-24b and gaps 22 to 25 resolved | VERIFIED | reading the fixed code and the new suites (review 2) |
| NEW-01, NEW-03, NEW-04, NEW-05 and K-GATE resolved; NEW-02 documented | VERIFIED | reading the code, RepairCycle2Suite, TitleScriptScreenSuite, build.sbt, ItGate.scala and the README (review 3) |
| The NEW-01 Coptic bypass | VERIFIED by reading, not executed | Untrusted.scala and DisplayPolicy.scala |
| Test 11 fails without the fix | VERIFIED by reading | RagAdversarialSuite.scala:184-259, precondition at :221-228 |
| The cycle-1 fixes still hold after cycle 2 | VERIFIED | no cycle-2 edit touches them; the suites pass in check-cycle2.log |
| `sbt check` compiles It and does not run it | VERIFIED | build.sbt check steps |
| `sbt check` totals (2,472 and 2,487) | VERIFIED | check-cycle1.log and check-cycle2.log |
| REAL-AWS results | UNVERIFIED by the reviewer | supplied by the human, without logs |
| The earlier A5 run's vectors were removed | UNVERIFIED | no key-level log exists |

5. Ownership and boundary audit
- Every changed path is inside its owner's territory:
  - modules/rag (rag-engineer)
  - modules/services, including the README (service-engineer)
  - modules/storage (storage-engineer)
  - build.sbt and project/ItGate.scala (build-engineer); project/Versions.scala was not touched
  - tests/** (test-engineer)
- The tests project depends on the modules in Test scope only.
- No module edges were added, and checkModuleBoundaries passed. services imports only core, storage and rag.
- The runbook corrections stayed in the scratchpad.
- No secrets or credentials appear in the files reviewed.
- Ownership item: CR-06, now resolved by the human.

6. Escalations for a human
- Data: CR-02. Read-only, check the earlier A5 run's live-index vector keys; any deletion is a human action. The human reported that a key-level check is impossible from the saved log, and that the live count is 3,982, equal to Phase 8.
- Data and provenance: CR-01. A run already stuck in the old state needs a new retryGeneration or a human decision.
- Security and operations: CR-03, the readiness contract change. The human approved it.
- Evidence integrity: NEW-07. Check the JUnit suite count when recording REAL-AWS It results.
- Tooling: the GitHub MCP server failed to connect, so no PR-side review was possible.

Appendix. Over-refusal and the build filter (review 3)
- Over-refusal by the mixed-script screen:
  - Names: no new over-refusal on display.
  - ClaimTemplates.nameOf: now also rejects names that mix scripts inside one word.
  - Source keys: unaffected.
  - Titles and semantic excerpts: over-refused (NEW-06).
- The build filter cannot block a deliberate gated run in the runbook's form. That form uses a fresh -batch JVM with the variable set, and the forked JVM inherits it. The residual risk is NEW-07.
