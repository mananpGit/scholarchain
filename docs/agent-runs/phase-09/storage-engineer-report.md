STATUS: COMPLETE (offline, LOCAL/FIXTURE)
  OWNER: storage-engineer
  WORK ORDER: Phase 9 storage. All in modules/storage/** only, with no Terraform and no live AWS.
    - Collaboration ports, each with an interface, an in-memory fake and a DynamoDB adapter:
      - ResearcherDirectory
      - CommunityReader
      - MetricRanking
      - QueryAuditStore
    - A Secrets Manager SecretSource.
    - Explicit client timeouts (F4).
    - Secret-safe errors (F6).
    - Config-driven request-path builders for every store the workflow touches (R2).
    - An analysis of whether existing stores can serve the two proposed tables. The result was an S3 collaboration snapshot instead of new tables.
  FILES CREATED:
    - modules/storage/src/main/scala/scholarchain/storage/ports/collab/CollaborationPorts.scala
    - modules/storage/src/main/scala/scholarchain/storage/ports/SecretSource.scala
    - modules/storage/src/main/scala/scholarchain/storage/dynamodb/CollaborationStores.scala
    - modules/storage/src/main/scala/scholarchain/storage/fakes/InMemoryCollaboration.scala
    - modules/storage/src/main/scala/scholarchain/storage/secretsmanager/SecretsManagerSecretSource.scala
    - modules/storage/src/main/scala/scholarchain/storage/runtime/CollaborationStoragePorts.scala
    - modules/storage/src/main/scala/scholarchain/storage/runtime/RequestPathReads.scala
    - modules/storage/src/main/scala/scholarchain/storage/snapshot/CollaborationSnapshot.scala
    - modules/storage/src/main/scala/scholarchain/storage/snapshot/SnapshotCollaboration.scala
    - modules/storage/src/main/scala/scholarchain/storage/loader/CollaborationSnapshotExtract.scala
    - modules/storage/src/main/scala/scholarchain/storage/loader/CollaborationSnapshotMain.scala
    - modules/storage/src/test/resources/fixtures/phase6/rows/community.jsonl
    - modules/storage/src/test/resources/fixtures/phase6/rows/cross_community_edge.jsonl
    - modules/storage/src/test/scala/scholarchain/storage/aws/ClientTimeoutsSuite.scala
    - modules/storage/src/test/scala/scholarchain/storage/collab/CollaborationAdapterSuite.scala
    - modules/storage/src/test/scala/scholarchain/storage/collab/CollaborationContract.scala
    - modules/storage/src/test/scala/scholarchain/storage/collab/SecretSourceContract.scala
    - modules/storage/src/test/scala/scholarchain/storage/loader/CollaborationSnapshotExtractSuite.scala
    - modules/storage/src/test/scala/scholarchain/storage/runtime/RequestPathReadsSuite.scala
    - modules/storage/src/test/scala/scholarchain/storage/snapshot/SnapshotCollaborationSuite.scala
    - modules/storage/src/test/scala/scholarchain/storage/testkit/HangingDynamoDb.scala
    - modules/storage/src/test/scala/scholarchain/storage/testkit/RequestPathFixtures.scala
    - modules/storage/src/test/scala/scholarchain/storage/testkit/StubDynamoDb.scala
  FILES MODIFIED:
    - modules/storage/STORAGE-DESIGN.md (sections 17, 17.1, 17.2, 17.3)
    - modules/storage/src/main/scala/scholarchain/storage/aws/AwsClients.scala
    - modules/storage/src/main/scala/scholarchain/storage/dynamodb/TableSchemas.scala
    - modules/storage/src/main/scala/scholarchain/storage/neptune/NeptuneGraphReader.scala
    - modules/storage/src/main/scala/scholarchain/storage/retry/RetryPolicy.scala
    - modules/storage/src/main/scala/scholarchain/storage/s3/S3ObjectStore.scala
    - modules/storage/src/main/scala/scholarchain/storage/vectors/S3VectorStore.scala
    - modules/storage/src/test/resources/fixtures/phase6/export-manifest.json (adds the `community` and `cross_community_edge` table entries; existing entries unchanged)
    - modules/storage/src/test/scala/scholarchain/storage/retry/RetryPolicySuite.scala (tests added, none removed)
  COMMANDS RUN:
    - sbt storage/compile, storage/test, storage/testOnly, storage/scalafmtAll and sbt check.
    - Intermediate failures, both fixed:
      - scalafmt;
      - DirectoryEntry and CommunityRecord in `storage.ports` shadowed rag test types, so they moved to `storage.ports.collab`.
  TEST RESULTS (LOCAL/FIXTURE): storage 367 passed, 0 failed (Phase 8: 229). This total is INFERRED by elimination from the final orchestrator-run `sbt -batch check` (exit 0); see agent-report.md.
  VALIDATION RESULTS (LOCAL/FIXTURE):
    - checkModuleBoundaries and checkRuntimeIsolation passed. rag and services reference no `scholarchain.storage.loader` code and build no AWS client.
    - One contract suite runs against each of:
      - the fake;
      - the adapter over InMemoryKvTable;
      - the adapter over DynamoKvTable with a stub SDK client;
      - the snapshot.
  ASSUMPTIONS:
    - The snapshot slice is the Neptune subset (the `:ID` column of NeptunePrepMain's `nodes/researcher.csv`).
    - Community IDs are window-local labels.
  RISKS: see final-report.md, "Known failure modes" (snapshot freshness, per-call bounds, the empty live metric cache).
  MANUAL ACTION REQUIRED (AWS window, human):
    - Add the eight `--include` lines (`community` and `cross_community_edge` for the windows 1000-2027, 2011-2015, 2016-2020 and 2021-2025) to the section 12 sync, and run the sync.
    - Run `CollaborationSnapshotMain` with `--dry-run false`. It is a dry run by default.
  BLOCKED-ON OWNER:
    - domain-engineer: a manifest config key.
    - infra-engineer:
      - IAM read on the snapshot prefix;
      - the QueryAudit table (Phase 12);
      - Secrets Manager read for the LLM key.
  BLOCKED-ON EVIDENCE: a live smoke of the modified adapters and the snapshot load (AWS window).
  NEXT GATE: Phase 10 wiring by service-engineer.

  --- Ports and adapters (STORAGE-DESIGN.md section 17) ---
  | Port | Adapter | Store | Read |
  |---|---|---|---|
  | ResearcherDirectory | snapshot (chosen); KvResearcherDirectory (alternative) | S3 snapshot; proposed ResearcherDirectory table | name or surname match, limit at most 50, researcher ID order |
  | CommunityReader | snapshot; KvCommunityReader | S3 snapshot; proposed CollaborationAggregates table | one community in one window |
  | MetricRanking | snapshot; KvMetricRanking | S3 snapshot; proposed table plus ResearcherMetricCache | allowlisted field (`Fields`), limit at most 50 |
  | QueryAuditStore | KvQueryAuditStore | QueryAudit table (spec only; Terraform in Phase 12) | create-once PutItem |
  | SecretSource | SecretsManagerSecretSource | Secrets Manager GetSecretValue | one call, no cache |

  --- Table analysis (human message 3) ---
  ResearcherDirectory, existing stores:
    - DynamoDB holds no researcher names and has no name index.
    - The S3 profile source lacks anchorSource, anchorKey, mentionCount and workCount.
    - Neptune holds displayName only for the subset, cannot apply core's name normalisation, and is destroyed.
    - The Phase 6 export has every field, but it is Parquet, and the runtime cannot read Parquet (DuckDB is loader-only).
    - Verdict: no existing store serves it.
  CollaborationAggregates, existing stores:
    - DynamoDB has no index by metric value.
    - The S3 profile source lacks community neighbours and the full ResearcherMetricItem.
    - Neptune lacks per-window communities and is destroyed.
    - The export's `community` and `cross_community_edge` tables are not loaded anywhere.
    - Verdict: no existing store serves it.
  Choice: one S3 snapshot, read once at startup, instead of two tables.
    - Snapshot live steps: a local sync of two more export tables, and one human run of the extractor.
    - Table live steps: Terraform, IAM, a human apply, and two loaders.
  Snapshot contents:
    - `directory-entry`: one per subset researcher (expected 1,417).
    - `community`: one per (communityId, window) that a subset researcher belongs to, with neighbours capped at the top 100.
    - `researcher-metric`: built with the same builder as the ResearcherMetricCache load.
  Loader source: existing Round 4 export artifacts only. No Spark reruns.
  Load bounds: at most 64 parts, 16 MiB per part, 64 MiB in total and 250,000 records. Every part is checked by SHA-256 and byte size, and any failure refuses the whole snapshot.
  The record counts above are expected values; they will be confirmed by the live run's manifest.

  --- Request-path bound (R2; STORAGE-DESIGN.md section 17.1) ---
  - `scholarchain.storage.request-path` defaults:
    - connect 3 s
    - socket 10 s
    - attempt 10 s
    - call 10 s
    - max-attempts 2
    - total budget 15 s
  - Builders: `CollaborationStoragePorts.fromParts`, `RequestPathReads` (vectorStore, graphReader, metricCache, entityLinks, objects) and `SecretsManagerSecretSource.runtime`.
  - With the defaults, a hung first attempt takes 10 s and no second attempt starts. Worst case per SDK call: 15 s.
  - The batch, loader and ingest clients keep their own timeouts (connect 5 s, socket 30 s, attempt 30 s, call 60 s) and `RetryPolicy.Default`.
