STATUS: COMPLETE.
  - LOCAL/FIXTURE: CR-01 and CR-02 are fixed; the storage gate passes; the final `sbt check` exits 0 with 2,487 tests.
  - REAL-AWS (human-run): read-only suite A0-A4 passed 5/5; storage suite A5 had 3 passed and 1 skipped.
  OWNER: storage-engineer
  WORK ORDER: (cycle 1)
    - CR-01: the provenance of a resumed vector-ingest run is not deterministic, so the run can never reach Succeeded.
    - CR-02: the bounded It suite writes test vectors into the live index and relies only on DeleteVectors to remove them.
    - Limits: changes only in modules/storage; no AWS calls; It compiled but not run.
  FILES CREATED:
    - modules/storage/src/test/scala/scholarchain/storage/ingest/VectorIngestionResumeSuite.scala (6 tests)
  FILES MODIFIED:
    - modules/storage/src/main/scala/scholarchain/storage/ingest/VectorIngestionDriver.scala
    - modules/storage/src/main/scala/scholarchain/storage/provenance/LoadRecorder.scala (doc comment only)
    - modules/storage/src/it/scala/scholarchain/storage/it/BoundedAwsIntegrationSuite.scala
    - modules/storage/STORAGE-DESIGN.md
  COMMANDS RUN:
    1. `sbt -Dsbt.server.autostart=false -batch "storage/scalafmtCheckAll" "storage/test" "storage/It/compile"`: exit 1 (the new suite was unformatted).
    2. `"storage/Test/scalafmtOnly <new suite>"`: success.
    3. The gate: exit 0.
    4. Negative check A (the HEAD LoadRecorder with the fixed driver), `storage/testOnly ...VectorIngestionResumeSuite`: exit 0, 6/6. This showed that a tentative registry change was redundant, so it was reverted.
    5. Negative check B (the HEAD driver), same testOnly: exit 1. 4 of 6 failed with a _provenance.json Conflict. The fixed driver was restored afterwards.
    6. Final gate: exit 0.
  TEST RESULTS:
    - Module gate: storage/test 428/428, Failed 0 (422 + 6). storage/It/compile succeeded.
    - Final `sbt -Dsbt.server.autostart=false -batch check` (run by test-engineer): exit 0, 2,487 tests (LOCAL/FIXTURE).
  VALIDATION RESULTS:
    - scalafmtCheckAll passed.
    - Bounded load tests inside storage/test:
      - vectors: items=2000, calls=20, 1.180 s, 1694 vectors/s, errors=0; replay 0.133 s with 2000 skipped.
      - DynamoDB (in-memory): writes=500, p50 75 µs, p95 182 µs, replay p50 69 µs, errors=0.
    - The It suite was not run by the agent.
  ASSUMPTIONS:
    - The ArtifactRegistry content hash already leaves out runStartedKey (KeyValueTable.scala:159). Negative check A confirmed this.
    - `_config.json` and the ledger finish were already deterministic.
    - Environment variables reach the forked It JVM. `-D` properties needed forwarding by build-engineer, which was done in cycle 2.
  RISKS:
    - A provenance output URI changed. New succeeded runs name run-status.json instead of invocations/invocation-NNNN.json. A run already stuck in the CR-01 state needs a new retryGeneration or a human decision.
    - The S3 Vectors It test is skipped unless a dedicated test index or the live opt-in is set.
  MANUAL ACTION REQUIRED:
    - The S3 Vectors It test needs exactly one of:
      - SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX, a dedicated test index created by Terraform with the ResearcherProfile spec;
      - SCHOLARCHAIN_STORAGE_IT_ALLOW_LIVE_INDEX_WRITES=1.
    - A dedicated test index is an infra-engineer Terraform change, applied by a human.
    - Human review and commit.
  BLOCKED-ON OWNER: none. Done by others: the runbook text (test-engineer) and the `-D` property forwarding (build-engineer, cycle 2). Optional: a dedicated test vector index (infra-engineer).
  BLOCKED-ON EVIDENCE: the Phase 14 AWS window: runbook section B (B1 Neptune burst and timeout, B2 QueryAudit create-once and idempotency, B6 vector-store failure), Neptune, and live model calls. A key-level check of the earlier A5 run's 3 vectors is not possible from its saved log. The human reported a live count of 3,982, equal to Phase 8.
  NEXT GATE: human commit.

1. Task and scope
- In scope: CR-01 (FIXED) and CR-02 (FIXED).
- Declined and routed:
  - forwarding `-D` properties to the It JVM (build-engineer; done in cycle 2);
  - a dedicated test vector index (infra-engineer);
  - the runbook text (test-engineer; done in cycle 1).

2. Changes (each path under modules/storage/)
- **ingest/VectorIngestionDriver.scala:**
  - `succeed` writes a deterministic run-status.json with putImmutable. It is built only from immutable markers: per-shard status, counts and dead-letter URIs. It has no invocation ID, timings or throughput.
  - Provenance outputUris, the run manifest and the registry record cite it, not the per-invocation snapshot.
- **provenance/LoadRecorder.scala:** a corrected doc comment only.
- **it/BoundedAwsIntegrationSuite.scala:**
  - The S3 Vectors test needs a dedicated test index or the live opt-in, and refuses a dedicated name that is a runtime index.
  - It logs the run tag and keys before writing.
  - After DeleteVectors it runs a GetVectors check, and fails listing any leftover keys.
- **STORAGE-DESIGN.md:** documents the above.
- **ingest/VectorIngestionResumeSuite.scala (6 tests):**
  - ledger, manifest-put and registry failures followed by resume;
  - identical run-status bytes whichever invocation completes the run;
  - differing provenance or a differing registry record is still a Conflict.

3. Adapter contract delta
- No adapter interface changed. The ObjectStore, KeyValueTable and VectorStore ports are unchanged.
- The vector-ingest output contract changed: provenance, `_manifest.json` and the `embedding-ingest/status` registry record now name `run-status.json`. This affects readers of those records.
- Runs that already succeeded keep their old, valid records.

4. Evidence
- Contract tests: see COMMANDS RUN. The final gate exited 0.
- Load-test profile and results: see VALIDATION RESULTS (LOCAL/FIXTURE, in-memory).
- REAL-AWS A5 (human-run): 3 passed, 1 skipped.

5. Gate result: PASS.

6. Risks, cost notes and escalations
- Cost: nothing new. The A5 It suite writes 3 vectors and a few small objects per run when the human enables it.
- Data escalation: the earlier A5 run's 3 test vectors. Agents may not delete them, and a key-level check is not possible from the saved log.
- Code-reviewer verdict: CR-01 and CR-02 resolved (review 2). Final APPROVE.
