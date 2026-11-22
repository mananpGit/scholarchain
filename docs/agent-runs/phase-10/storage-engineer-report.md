STATUS: COMPLETE (offline, LOCAL/FIXTURE)
  OWNER: storage-engineer
  WORK ORDER: Phase 10 fix round 2.
    - A public audit-only factory in modules/storage that builds the QueryAuditStore (KvQueryAuditStore over DynamoKvTable(TableSchemas.QueryAudit)) on a bounded request-path DynamoDB client, so services never builds an AWS client.
    - Fix the outdated CollaborationTables doc comment.
    - Fake-backed tests.
  FILES CREATED: modules/storage/src/test/scala/scholarchain/storage/runtime/QueryAuditFactorySuite.scala
  FILES MODIFIED:
    - modules/storage/src/main/scala/scholarchain/storage/runtime/RequestPathReads.scala:
      - public queryAudit;
      - private[storage] queryAuditWithSettings and queryAuditFromClient test seams;
      - private checkRegion and checkQueryAuditTable;
      - object doc list.
    - modules/storage/src/main/scala/scholarchain/storage/runtime/CollaborationStoragePorts.scala: doc comment only. queryAudit is now the optional `storage.dynamodb.tables.query-audit`; audit-only runtimes use RequestPathReads.queryAudit.
  COMMANDS RUN:
    - `sbt -Dsbt.server.autostart=false -batch storage/scalafmt storage/Test/scalafmt storage/test rag/Test/compile services/Test/compile`:
      - exit 1 on the first run: a test compile error (`region()` is not on the generic SdkServiceClientConfiguration); the test was fixed;
      - exit 0 on the second run.
  TEST RESULTS:
    - storage/test 422 passed, 0 failed (QueryAuditFactorySuite 6/6).
    - rag and services test compile succeeded.
    - Final-tree `sbt check`: storage 422.
  VALIDATION RESULTS: scalafmt applied. No new dependency and no build change.
  ASSUMPTIONS:
    - An AwsConfig can be built directly, bypassing AwsConfig.from, so the factory re-checks the region with the same pattern as core.
    - The account ID is not checked, because the client does not use it.
  RISKS: the region pattern is a local copy of core's private rule and can drift.
  MANUAL ACTION REQUIRED: none beyond the human commit.
  BLOCKED-ON OWNER: none for storage. (service-engineer wired the factory in the same round.)
  BLOCKED-ON EVIDENCE: N/A (no load path added; the bounded load test does not apply).
  NEXT GATE: delivered; consumed by service-engineer.

Adapter contract delta (additive; no existing signature changed):
- Signature, in package scholarchain.storage.runtime:
  `RequestPathReads.queryAudit(aws: AwsConfig, table: String, requestPath: RequestPathConfig, env: Map[String, String] = sys.env): Either[StorageError, RequestPathPort[QueryAuditStore]]`
- Construction:
  - The port is KvQueryAuditStore(DynamoKvTable(client, table, TableSchemas.QueryAudit, RetryPolicy.requestPath(rp)), CallBound.of(retry)).
  - The client comes from AwsClients.dynamoDbRequestPath(Settings.runtime(region), rp), the same factory, policy and bound used by CollaborationStoragePorts.
  - Building it makes no network call.
- Errors, all checked before any client is built:
  - An invalid table name gives InvalidRecord("QueryAudit table", value not shown).
  - An invalid region or a null AwsConfig gives InvalidRecord("AwsConfig", …).
  - A credential chain that needs the absent STS module gives Unsupported.
  - A client build failure gives ServiceFailure(…, exception class name).
- Semantics (unchanged create-once):
  - A first write returns Created; an identical replay returns Unchanged.
  - Different content under the same requestId returns Conflict.
  - ConditionalCheckFailed is never retried. Throttling, 5xx and I/O errors are retried within max-attempts and total-budget.
  - A retry whose earlier attempt was stored returns Unchanged.
- Close: services keeps the RequestPathPort, passes `.port` to the workflow, and calls close() at shutdown. close() closes the client exactly once.

QueryAuditFactorySuite covers:
- create-once on a stub (one PutItem per put, including the refused one; closing twice closes the client once);
- a hanging client giving RetriesExhausted within max-attempts and total-budget;
- request-path SDK timeouts and policy;
- a public build with an empty env, without a network call;
- six bad table names and five bad regions plus a null config giving typed errors that do not echo the value.
