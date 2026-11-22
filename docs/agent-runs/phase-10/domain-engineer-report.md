STATUS: COMPLETE (offline, LOCAL/FIXTURE)
  OWNER: domain-engineer
  WORK ORDER: Phase 10 configuration contract in modules/core only, in two runs.
    - Run 1: the `scholarchain.services` block, ServicesConfig, and contract tests.
    - Run 2 (fix round 1): the optional QueryAudit table-name key.
  FILES CREATED: modules/core/src/main/scala/scholarchain/core/config/ServicesConfig.scala
  FILES MODIFIED:
    - modules/core/src/main/resources/reference.conf: the `scholarchain.services` block, and `storage.dynamodb.tables.query-audit`
    - modules/core/src/main/scala/scholarchain/core/config/ConfigKeys.scala:
      - ConfigKeyType.TextList
      - 20 Services* keys and ServicesKeys
      - DynamoDbQueryAudit (in `all`, but not in DynamoDbTables or ServicesKeys)
    - modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala: a TextList environment variable is split on commas
    - modules/core/src/main/scala/scholarchain/core/config/ScholarChainConfig.scala (FieldReader):
      - textList and peekText
      - fix: a wrong-typed text value gives one WrongType error, not also a blank error
    - modules/core/src/test/scala/scholarchain/core/ConfigContractSuite.scala: 62 -> 83 tests
  COMMANDS RUN:
    - Run 1:
      - `sbt -Dsbt.server.autostart=false -batch core/scalafmt core/Test/scalafmt "core/testOnly scholarchain.core.ConfigContractSuite"` exit 0 (78 tests).
      - `sbt -Dsbt.server.autostart=false -batch check` exit 0, 2,257 tests.
    - Run 2:
      - `sbt … core/scalafmt core/Test/scalafmt core/test`: exit 1 twice (its own new tests, then fixed), then exit 0.
      - ConfigContractSuite run with the FieldReader fix reverted: 2 of 83 failed as expected; the fix was restored.
      - `sbt … compile Test/compile services/test`: exit 0.
      - `sbt … storage/test rag/test`: exit 0.
  TEST RESULTS: core 640 passed, 0 failed (ConfigContractSuite 83/83). Final-tree `sbt check`: core 640.
  VALIDATION RESULTS:
    - scalafmt and compile clean.
    - The changed existing test ("reference.conf alone loads but every required value is an unresolved placeholder") leaves the services keys out of the full-load set, because ScholarChainConfig does not read them. A new test asserts that ServicesConfig.from leaves exactly the two services placeholders unresolved.
    - The reviewer judged this not weakened.
  ASSUMPTIONS:
    - The services section is read only by ServicesConfig.from, not by ScholarChainConfig/ConfigLoader.loadAll, so batch components need no service secret ID or manifest.
    - Bind host defaults to 127.0.0.1.
    - Default graph edge types: COAUTHORED_WITH, AUTHORED, AFFILIATED_WITH.
    - The query-audit key is optional (CHANGE_ME = unset), matching its sibling table placeholders. A concrete default could point at the wrong table in a given environment.
  RISKS:
    - Core's copy of the workflow worst-case formula (stage budget 20 s, post-deadline allowance 1 s, B from the loaded request-path) can drift from rag. service-engineer checks the actually built settings again at startup.
    - Service retries multiply with storage retries; service-engineer bounded this.
  MANUAL ACTION REQUIRED: none beyond the human commit.
  BLOCKED-ON OWNER: none.
  BLOCKED-ON EVIDENCE: N/A.
  NEXT GATE: delivered; consumed by service-engineer.

Contract delta:
- Additive; config-version stays 1. No record, identifier or codec change.
- New keys, each prefixed `scholarchain.services.`, with env vars SCHOLARCHAIN_SERVICES_<SUFFIX>:
  | Key | Default | Rule |
  |---|---|---|
  | http.host | 127.0.0.1 | |
  | http.port | 8080 | 1..65535 |
  | http.max-request-body-bytes | 16384 | max 1 MiB |
  | api-key-secret-id | CHANGE_ME (required) | a Secrets Manager name or ARN; a pasted key is refused and never echoed |
  | collaboration-snapshot.manifest-uri | CHANGE_ME (required) | s3://bucket/key or an absolute local path |
  | query.sync-window | 5s | 0 < sync-window < request-timeout |
  | query.request-timeout | 75s | must exceed the workflow worst case of the loaded request path (65 s by default); max 10 min |
  | graph.max-depth | 2 | max 3 |
  | graph.default-page-size | 25 | |
  | graph.max-page-size | 100 | max 500 |
  | graph.edge-types | | non-empty, distinct, known EdgeType names |
  | graph.call-timeout | 10s | |
  | circuit-breaker.failure-threshold | 5 | |
  | circuit-breaker.open-duration | 30s | |
  | retry.max-attempts | 2 | max 3 |
  | idempotency.record-ttl | 24h | must exceed request-timeout; max 7d |
  | jobs.max-concurrent | 4 | |
  | jobs.queue-capacity | 32 | |
  | expose-dataset-excerpts | false | |
  | metrics-enabled | true | |
- `scholarchain.storage.dynamodb.tables.query-audit`:
  - Env SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT.
  - Optional: CHANGE_ME or blank reads as None.
  - Must be a valid DynamoDB name that differs from each set sibling table.
  - Errors name the key, never the value.
- Scala API:
  - `ServicesConfig.from(c): Either[List[ConfigError], ServicesConfig]`
  - `ServicesConfig.workflowWorstCase(rp)`
  - `SnapshotManifestLocation { S3(bucket, key); LocalFile(path) }`
  - `ServicesConfig#queryAuditTable: Option[String]`
