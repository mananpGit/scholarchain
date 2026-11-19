STATUS: BLOCKED-ON. modules/storage is complete and approved. The Neptune adapter, loader request and bulk files have been tested only against fixtures and stub clients, and they await the human-run burst.
  OWNER: storage-engineer
  WORK ORDER: Phase 7, modules/storage.
  - Ports and adapters for S3, Neptune, DynamoDB and S3 Vectors, plus OpenSearch wiring (disabled).
  - In-memory fakes.
  - Phase 6 export reader and Neptune bulk preparation.
  - Phase6Loads for DynamoDB and the lineage files.
  - Provenance and rejected-record handling. 
  - Contract tests, a bounded load test, the DynamoDB Local suite, and the gated AWS integration suite.
  - STORAGE-DESIGN.md.
  - Follow-up fixes from reviews and from the human's DockerTest and live AWS runs.
  FILES CREATED:
  - docs: modules/storage/STORAGE-DESIGN.md
  - main (modules/storage/src/main/scala/scholarchain/storage/): Sha256.scala; StorageError.scala; aws/{AwsClients,CredentialModules,DocumentJson}.scala;
  dynamodb/{BatchRetry,ConditionSemantics,DynamoKvTable,ItemCodecs,StoreRecords,Stores,TableSchemas}.scala; fakes/{InMemoryKvTable,InMemoryObjectStore,InMemoryVectorStore}.scala;
  loader/{NeptuneBulkPrep,NeptunePrepMain,ParquetExportReader,Phase6Loads,Rows}.scala; neptune/{GraphQueries,NeptuneGraphReader,NeptuneLoader,OpenCypherCsv}.scala; opensearch/OpenSearchWiring.scala;
  phase6/ExportManifest.scala; ports/{GraphBulkLoadPreparation,GraphReader,KeyValueTable,ObjectStore,VectorStore}.scala; provenance/{LoadRecorder,RejectedRecords}.scala; retry/{RateLimiter,RetryPolicy}.scala;
  s3/{S3Layout,S3ObjectStore}.scala; vectors/{S3VectorStore,S3VectorsRules,VectorBatchWriter,VectorIndexSpec,VectorMetadataCodec}.scala
  - test (modules/storage/src/test/scala/scholarchain/storage/): BoundedLoadSuite.scala; WiringSuite.scala; aws/CredentialModulesSuite.scala;
  dynamodb/{DynamoKvTableSuite,InMemoryKeyValueContractSuite,ItemCodecSuite}.scala; loader/{NeptuneBulkPrepSuite,ParquetExportReaderSuite,Phase6LoadsSuite}.scala; neptune/NeptuneSuite.scala;
  retry/RetryPolicySuite.scala; s3/ObjectStoreSuite.scala; testkit/{CannedS3VectorsHttp,FixtureExport,FixtureIds,KeyValueContract,Records}.scala; vectors/{S3VectorStoreSuite,S3VectorsWireSuite,VectorSuite}.scala
  - test resources: modules/storage/src/test/resources/fixtures/phase6/export-manifest.json; modules/storage/src/test/resources/fixtures/phase6/rows/{affiliated_with,authored,benchmark_pair,coauthor_edge,coauthor_
  supporting_work,has_topic,institution,path_hop,published_in,researcher,researcher_community,researcher_metrics,resolves_to,topic,venue,work,work_member}.jsonl
  - integration: modules/storage/src/it/scala/scholarchain/storage/it/{AwsIntegrationGuard,BoundedAwsIntegrationSuite}.scala
  - docker-test: modules/storage/src/docker-test/scala/scholarchain/storage/dockertest/{DynamoDbLocalContractSuite,DynamoDbLocalGuards}.scala
  FILES MODIFIED: none (all storage files are new in this phase)
  COMMANDS RUN:
  - Agent: 
    - sbt storage/test
    - sbt "storage/testOnly scholarchain.storage.vectors.* scholarchain.storage.aws.*" and other testOnly runs for the reproductions and revert proofs
    - sbt storage/DockerTest/test
    - sbt storage/It/compile, and sbt storage/It/test with the gate off
    - sbt storage/scalafmtAll, storage/Test/scalafmt, storage/It/scalafmt and storage/DockerTest/scalafmt
    - sbt "export storage/Test/fullClasspath"
    - a session-only sbt 'set storage/libraryDependencies ~= (_.filterNot(_.name == "sts"))' for the MINOR-7 revert proof
    - sbt check
    - read-only grep for the secret scan and the SDK jar check
    - aws-docs reads (S3 Vectors PutVectors, PutInputVector, GetVectors, GetOutputVector, ValidationExceptionField, limitations, metadata-filtering, index-mode; DynamoDB number limits; Neptune bulk-load format and
  loader API)
  - Human: sbt storage/DockerTest/test; SCHOLARCHAIN_STORAGE_IT=1 AWS_PROFILE=scholarchain-it SCHOLARCHAIN_CONFIG_FILE=<dev config> sbt storage/It/test
  TEST RESULTS:
  - Agent, final tree: storage/test 176/176; storage/DockerTest/test 22/22; sbt check exit 0.
  - Revert proofs, each new test failing without its fix:
    - vector wholesale refusal: 2 tests
    - MINOR-2/3: 3 tests
    - MINOR-7: 1 test
    - empty-array omission: 11 of 45 vector tests
    - missing-list decode: 7 of 45
    - distance metric from spec: 2 of 41
  - Human:
    - DockerTest 22/22. The first run was 17/19, at KeyValueContract:45 and :72 (number canonicalisation, fixed).
    - AWS integration suite on the final tree, 2026-11-19 10:11 AM: S3, DynamoDB and S3 Vectors passed; Neptune skipped.
  VALIDATION RESULTS:
  - code-reviewer APPROVE after these rounds:
    - first review: REQUEST CHANGES, M1–M7 and m1–m12, all fixed
    - N1–N7, all fixed
    - F1–F4, all fixed
    - DynamoDB number canonicalisation and R1–R5
    - sts guard and S3 Vectors silent zero
    - MINOR-1/2/3/6/7
    - empty-array metadata, confirmed by AWS as "ValidationException: ... Empty arrays are not allowed in metadata (fieldList: vectors[0].metadata)"
    - distance metric from the index spec
  - No test was weakened. One contract test changed by human decision: a missing topicIds or institutionIds now decodes to an empty list. Every other required-key and malformed-value check was kept or made
  stricter.
  - The live S3 Vectors check confirmed: written=3 on the first write, skippedUnchanged=3 on replay, and a query with a sourceDataset filter that returns the written key.
  ASSUMPTIONS:
  - A GetVectors entry with no metadata, after metadata was requested, is treated as an absent key.
  - An explicitly stored [] list is treated as malformed and rewritten once.
  - Undocumented S3 Vectors shapes (null, nested objects, empty string, mixed-type lists) are avoided by the writer. The fakes do not refuse them.
  - Neptune bulk loads are submitted by a human with `aws neptunedata start-loader-job`. No code starts a load.
  RISKS:
  - DuckDB CVE-2026-111497: no fix. Mitigated by the codec allowlist, owner-only private copies, size and SHA-256 re-checks before each scan, local roots only, and no extensions.
  - Reading `$exists: false` as "matches vectors without the key" is unverified.
  - MINOR-4: small batch sizes make bisection expensive.
  - MINOR-5: the guard misses a role_arn in the [default] profile.
  - Fakes and the in-process endpoint share one rule set with the writer, so a wrong documented rule would be wrong in all three. The live suite is the independent check.
  - Neptune adapter, query guard and loader request have not been checked live.
  MANUAL ACTION REQUIRED:
  - Human: run NeptunePrepMain on the synced Round 4 subset and review load-report.json and rejected/rejected-records.jsonl.
  - Human: run the Neptune integration test through the tunnel: SCHOLARCHAIN_STORAGE_IT=1 SCHOLARCHAIN_STORAGE_IT_NEPTUNE=1 AWS_PROFILE=scholarchain-it SCHOLARCHAIN_CONFIG_FILE=<config with storage.neptune.*> sbt
  storage/It/test. Expect 4 passed.
  BLOCKED-ON OWNER: human (Neptune burst); infra-engineer (pipeline script for sync, upload and LoadRecorder publish)
  BLOCKED-ON EVIDENCE: Neptune integration test skipped in the final run. No real NeptunePrepMain output or LOAD_COMPLETED status exists yet.
  NEXT GATE: The Neptune integration test passes live (4 passed, 0 skipped) with a LOAD_COMPLETED load, then a human commit.

