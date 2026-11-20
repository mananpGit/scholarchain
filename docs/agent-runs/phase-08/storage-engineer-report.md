STATUS: BLOCKED-ON
  OWNER: storage-engineer
  WORK ORDER: Phase 8 storage. The work comes in four parts:
    - Ingestion path: profile-source extraction from the Phase 6 Round 4 export (subset and full modes), a bounded S3 manifest embedding queue (no SQS), a content-addressed text store, the TextEmbedder port, the
  ingestion driver with skip-unchanged before embed, RunLedger failures and retries, a metadata coverage check, and a query-latency sampler.
    - Follow-up: the StoragePorts runtime factory, bounded countVectors, and the renderer version in the _config.json sidecar.
    - Review fixes: MAJOR-1 contract, MINOR-1, MINOR-2.
    - Optional replace test (human-requested).
    modules/storage/** only. Nothing ran live.
  FILES CREATED:
    modules/storage/src/main/scala/scholarchain/storage/
      ports/TextEmbedder.scala
      fakes/DeterministicTextEmbedder.scala
      ingest/{JsonFields,ProfileSources,ProfileSourceStore,EmbeddingQueue,VectorIngestionDriver}.scala
      loader/{ProfileSourceExtract,ProfileSourceMain}.scala
      runtime/StoragePorts.scala
      vectors/QueryLatencySampler.scala
    modules/storage/src/test/scala/scholarchain/storage/
      testkit/IngestFixtures.scala
      ingest/{EmbeddingQueueSuite,VectorIngestionDriverSuite,ProfileSourceCodecSuite}.scala
      loader/{ProfileSourceExtractSuite,ProfileSourceMainSuite}.scala
      runtime/StoragePortsSuite.scala
      vectors/QueryLatencySamplerSuite.scala
  FILES MODIFIED:
    modules/storage/STORAGE-DESIGN.md (section 16, including 16.3 runtime factory, 16.4 review fixes and 16.5 bounded profile)
    modules/storage/src/main/scala/scholarchain/storage/
      s3/S3Layout.scala (documentTextKey, profileSourceKey, embeddingQueueKey)
      vectors/S3VectorStore.scala (countVectors, VectorCount)
      provenance/LoadRecorder.scala (the _config.json sidecar)
      provenance/RejectedRecords.scala (Rejection.stage, optional)
    modules/storage/src/test/scala/scholarchain/storage/testkit/CannedS3VectorsHttp.scala (a ListVectors stub)
  COMMANDS RUN:
    - sbt storage/compile, storage/scalafmtAll, storage/Test/scalafmtAll, and storage/testOnly over the ingest, loader, vectors and runtime suites. The final runs passed; intermediate failures were fixed:
  formatting, a test compile error, and the _config.json key refused by S3Layout.
    - sbt fmt check: exit 0 after each work order.
    - Revert proof 1: pre-embed skip disabled → 4 of 16 driver tests failed; restored.
    - Revert proof 2: all four review fixes reverted together → exactly 4 tests failed (upstream accounting, attempt 100, aborted bound, dry-run default); restored.
    - Read-only grep, sed and git status, plus an aws-docs read of the ListVectors reference.
  TEST RESULTS (offline-verified):
    - storage 229 tests passed, 0 failed, in the final orchestrator-run sbt check (exit 0).
    - The count went 176 (Phase 7) → 213 → 220 → 228 → 229.
    - Attribution: 229 is by elimination from the log, not a full per-suite sum (the summary was cut off).
    - Covered:
      - skip-unchanged with zero embed calls;
      - re-embed on a model-version change;
      - resume after a partial failure;
      - retry exhaustion going to dead-letter, and a new retryGeneration;
      - an interrupted claim counting as failed;
      - duplicates collapsed, and conflicting copies rejected one per copy;
      - shard bounds and maxShardsPerInvocation;
      - ledger started, failed and succeeded;
      - InvalidInput dead letters;
      - the real S3VectorStore over canned HTTP;
      - StoragePorts construction and close with no network, and refusal of an incomplete config;
      - countVectors complete and lower-bound;
      - upstream accounting identity, and refusal of unreconciled requests;
      - attempt numbers of 100 and above;
      - the aborted-attempt bound;
      - strict ProfileSourceMain argument parsing with dry run as the default;
      - same key with different text under the default Replace: re-embedded, replaced = 1, recorded in the snapshot and provenance.
    - The existing BoundedLoadSuite passed inside sbt check (2,000 vectors, offline fakes).
  VALIDATION RESULTS (offline-verified):
    - checkRuntimeIsolation and checkServicesRuntimeClasspath pass, so everything rag calls lives outside storage.loader.
    - VectorMetadata already carries every required field: key, researcherId/communityId, window, topicIds/institutionIds, documentType, sourceDataset, embeddingModelVersion, textSha256, runId, textUri. No core
  change was needed.
  ASSUMPTIONS:
    - Extraction reads the human's local export sync (DuckDB, loader only).
    - WorkFacts.citationCount is always null (the export has no citation table).
    - Shard status is held in immutable per-attempt markers plus a snapshot per invocation.
    - The renderer version is recorded in a _config.json sidecar, because core Provenance has no string config field.
  RISKS:
    - Full-mode extraction has not been run and needs several GB of heap. Use subset mode.
    - A crashed invocation leaves a started ledger entry. A re-run within the 6-hour lease is refused, not delayed.
    - StoragePorts refuses AWS_PROFILE or web identity, because rag and services have no STS. The rag live steps therefore need exported environment credentials.
    - Replaced keys are recorded as counts only. The human decided this.
    - countVectors is O(n/1000) calls, capped at 100 pages by default.
  MANUAL ACTION REQUIRED: the human reviews and commits, then runs ProfileSourceMain (subset, dry run, then --dry-run false) per the runbook.
  BLOCKED-ON OWNER: human (live run)
  BLOCKED-ON EVIDENCE (needs the live AWS run):
    - real extraction counts and rejected rows (E2a);
    - queue and ingest provenance on S3 (E2b, E10);
    - live throughput (E1);
    - live write, skip and replace counts (E3);
    - countVectors against real indexes (E5);
    - S3 object counts (E14);
    - IAM sufficiency for writes to the semantic-context prefixes. If it is insufficient, that is infra-engineer's to fix.
  NEXT GATE: human commit and live runbook steps 1 and 4 to 7.

  --- Role-specific ---
  Adapter contract additions (all additive, defaults backward compatible):
    - TextEmbedder and EmbeddingError (Transient, InvalidInput(indices), Fatal).
    - EnqueueRequest gains sourceRecordCount, upstreamRejections (UpstreamRejection) and notMeaningful.
    - IngestOptions gains maxAbortedAttemptsPerShard (default 10).
    - StoragePorts.fromConfig / fromScholarChain / fromParts.
    - VectorCount.
    - QueryLatencySampler.sample → LatencySummary (p50, p95, max).
  Load test: no new load test; the existing bounded profile passed. Driver throughput figures in tests come from a stepped clock and are not service latency.

