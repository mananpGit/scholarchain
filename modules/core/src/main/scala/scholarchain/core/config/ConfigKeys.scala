package scholarchain.core.config

/** Value type of a configuration key. */
enum ConfigKeyType:
  case Text, Integer, Decimal, Flag

  /** A HOCON duration such as `"3s"` or `"500ms"` (a bare number is milliseconds). Added in
    * Phase 9 (2026-11-21) for `storage.request-path`.
    */
  case Duration

  /** A list of strings. In a HOCON file it is a list (`["A", "B"]`); in its environment variable
    * it is a comma-separated string (`A,B`), split by [[ConfigLoader.environmentLayer]] with each
    * item stripped and empty items dropped. Added in Phase 10 (2026-11-22) for
    * `services.graph.edge-types`.
    */
  case TextList

/** One declared configuration key: HOCON path, type, and the environment variable that
  * overrides it.
  */
final case class ConfigKey(path: String, valueType: ConfigKeyType, envVar: String)

/** The declared configuration keys. This list, `reference.conf`, and the typed readers in
  * [[ScholarChainConfig]] must agree; `ConfigContractSuite` checks that they do.
  */
object ConfigKeys:
  import ConfigKeyType.*

  private def k(path: String, t: ConfigKeyType, env: String) =
    ConfigKey(s"scholarchain.$path", t, env)

  val AwsAccountId: ConfigKey = k("aws.account-id", Text, "SCHOLARCHAIN_AWS_ACCOUNT_ID")
  val AwsRegion: ConfigKey = k("aws.region", Text, "SCHOLARCHAIN_AWS_REGION")

  // ---- storage.s3 ---------------------------------------------------------------------
  val S3Bucket: ConfigKey = k("storage.s3.bucket", Text, "SCHOLARCHAIN_S3_BUCKET")
  val S3PrefixRaw: ConfigKey = k("storage.s3.prefixes.raw", Text, "SCHOLARCHAIN_S3_PREFIX_RAW")
  val S3PrefixCurated: ConfigKey =
    k("storage.s3.prefixes.curated", Text, "SCHOLARCHAIN_S3_PREFIX_CURATED")
  val S3PrefixGraph: ConfigKey =
    k("storage.s3.prefixes.graph", Text, "SCHOLARCHAIN_S3_PREFIX_GRAPH")
  val S3PrefixSemanticContext: ConfigKey = k(
    "storage.s3.prefixes.semantic-context",
    Text,
    "SCHOLARCHAIN_S3_PREFIX_SEMANTIC_CONTEXT"
  )
  val S3PrefixReports: ConfigKey =
    k("storage.s3.prefixes.reports", Text, "SCHOLARCHAIN_S3_PREFIX_REPORTS")
  val S3PrefixLogs: ConfigKey = k("storage.s3.prefixes.logs", Text, "SCHOLARCHAIN_S3_PREFIX_LOGS")

  val S3Prefixes: Seq[ConfigKey] = Seq(
    S3PrefixRaw,
    S3PrefixCurated,
    S3PrefixGraph,
    S3PrefixSemanticContext,
    S3PrefixReports,
    S3PrefixLogs
  )

  // ---- storage.neptune ----------------------------------------------------------------
  val NeptuneEndpoint: ConfigKey =
    k("storage.neptune.endpoint", Text, "SCHOLARCHAIN_NEPTUNE_ENDPOINT")
  val NeptunePort: ConfigKey = k("storage.neptune.port", Integer, "SCHOLARCHAIN_NEPTUNE_PORT")
  val NeptuneIamAuth: ConfigKey =
    k("storage.neptune.iam-auth", Flag, "SCHOLARCHAIN_NEPTUNE_IAM_AUTH")
  val NeptuneReadOnly: ConfigKey =
    k("storage.neptune.read-only", Flag, "SCHOLARCHAIN_NEPTUNE_READ_ONLY")
  val NeptuneBulkLoadRoleArn: ConfigKey = k(
    "storage.neptune.bulk-load-role-arn",
    Text,
    "SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN"
  )
  val NeptuneLoadSourceUri: ConfigKey = k(
    "storage.neptune.load-source-uri",
    Text,
    "SCHOLARCHAIN_NEPTUNE_LOAD_SOURCE_URI"
  )

  // ---- storage.dynamodb ---------------------------------------------------------------
  private def table(name: String, env: String) =
    k(s"storage.dynamodb.tables.$name", Text, s"SCHOLARCHAIN_DYNAMODB_TABLE_$env")
  val DynamoDbRunLedger: ConfigKey = table("run-ledger", "RUN_LEDGER")
  val DynamoDbEntityLinkCache: ConfigKey = table("entity-link-cache", "ENTITY_LINK_CACHE")
  val DynamoDbQuerySession: ConfigKey = table("query-session", "QUERY_SESSION")
  val DynamoDbEvidenceBundle: ConfigKey = table("evidence-bundle", "EVIDENCE_BUNDLE")
  val DynamoDbArtifactRegistry: ConfigKey = table("artifact-registry", "ARTIFACT_REGISTRY")
  val DynamoDbResearcherMetricCache: ConfigKey =
    table("researcher-metric-cache", "RESEARCHER_METRIC_CACHE")

  val DynamoDbTables: Seq[ConfigKey] = Seq(
    DynamoDbRunLedger,
    DynamoDbEntityLinkCache,
    DynamoDbQuerySession,
    DynamoDbEvidenceBundle,
    DynamoDbArtifactRegistry,
    DynamoDbResearcherMetricCache
  )

  /** The QueryAudit table (Phase 9 audit v3, create-once writes). Added in the Phase 10 fix round
    * (2026-11-22). Same path, environment-variable, placeholder, and name rules as the tables
    * above, but optional (`CHANGE_ME` means unset) and read only by [[ServicesConfig.from]]
    * (accessor `ServicesConfig.queryAuditTable`). It is not in [[DynamoDbTables]], so the full
    * [[ScholarChainConfig]] load and existing v1 files are unaffected.
    */
  val DynamoDbQueryAudit: ConfigKey = table("query-audit", "QUERY_AUDIT")

  // ---- storage.s3-vectors -------------------------------------------------------------
  val S3VectorsBucket: ConfigKey =
    k("storage.s3-vectors.bucket", Text, "SCHOLARCHAIN_S3_VECTORS_BUCKET")

  /** One index-name key per [[VectorDocumentType]], in declaration order:
    * `storage.s3-vectors.indexes.<wire>`, env `SCHOLARCHAIN_S3_VECTORS_INDEX_<WIRE>`.
    */
  val S3VectorsIndexes: Seq[(scholarchain.core.model.VectorDocumentType, ConfigKey)] =
    scholarchain.core.model.VectorDocumentType.all.map { t =>
      t -> k(
        s"storage.s3-vectors.indexes.${t.wire}",
        Text,
        "SCHOLARCHAIN_S3_VECTORS_INDEX_" + t.wire.toUpperCase.replace('-', '_')
      )
    }

  def s3VectorsIndex(t: scholarchain.core.model.VectorDocumentType): ConfigKey =
    S3VectorsIndexes.collectFirst { case (`t`, key) => key }.get

  val S3VectorsDimension: ConfigKey =
    k("storage.s3-vectors.dimension", Integer, "SCHOLARCHAIN_S3_VECTORS_DIMENSION")
  val S3VectorsDistanceMetric: ConfigKey =
    k("storage.s3-vectors.distance-metric", Text, "SCHOLARCHAIN_S3_VECTORS_DISTANCE_METRIC")

  // ---- storage.opensearch -------------------------------------------------------------
  val OpenSearchEnabled: ConfigKey =
    k("storage.opensearch.enabled", Flag, "SCHOLARCHAIN_OPENSEARCH_ENABLED")
  val OpenSearchEndpoint: ConfigKey =
    k("storage.opensearch.endpoint", Text, "SCHOLARCHAIN_OPENSEARCH_ENDPOINT")

  // ---- storage.request-path (bounds on runtime request-path reads; non-secret defaults) ---
  // Added in Phase 9 (2026-11-21). Durations use the HOCON duration format, for example "3s".
  val RequestPathConnectTimeout: ConfigKey = k(
    "storage.request-path.connect-timeout",
    Duration,
    "SCHOLARCHAIN_STORAGE_REQUEST_PATH_CONNECT_TIMEOUT"
  )
  val RequestPathSocketTimeout: ConfigKey = k(
    "storage.request-path.socket-timeout",
    Duration,
    "SCHOLARCHAIN_STORAGE_REQUEST_PATH_SOCKET_TIMEOUT"
  )
  val RequestPathAttemptTimeout: ConfigKey = k(
    "storage.request-path.attempt-timeout",
    Duration,
    "SCHOLARCHAIN_STORAGE_REQUEST_PATH_ATTEMPT_TIMEOUT"
  )
  val RequestPathCallTimeout: ConfigKey = k(
    "storage.request-path.call-timeout",
    Duration,
    "SCHOLARCHAIN_STORAGE_REQUEST_PATH_CALL_TIMEOUT"
  )
  val RequestPathMaxAttempts: ConfigKey = k(
    "storage.request-path.max-attempts",
    Integer,
    "SCHOLARCHAIN_STORAGE_REQUEST_PATH_MAX_ATTEMPTS"
  )
  val RequestPathTotalBudget: ConfigKey = k(
    "storage.request-path.total-budget",
    Duration,
    "SCHOLARCHAIN_STORAGE_REQUEST_PATH_TOTAL_BUDGET"
  )

  val RequestPathKeys: Seq[ConfigKey] = Seq(
    RequestPathConnectTimeout,
    RequestPathSocketTimeout,
    RequestPathAttemptTimeout,
    RequestPathCallTimeout,
    RequestPathMaxAttempts,
    RequestPathTotalBudget
  )

  val MatchThreshold: ConfigKey =
    k("entity-resolution.thresholds.match", Decimal, "SCHOLARCHAIN_ER_MATCH_THRESHOLD")
  val PossibleMatchThreshold: ConfigKey = k(
    "entity-resolution.thresholds.possible-match",
    Decimal,
    "SCHOLARCHAIN_ER_POSSIBLE_MATCH_THRESHOLD"
  )

  val GraphStartYear: ConfigKey =
    k("graph.time-window.start-year", Integer, "SCHOLARCHAIN_GRAPH_START_YEAR")
  val GraphEndYear: ConfigKey =
    k("graph.time-window.end-year", Integer, "SCHOLARCHAIN_GRAPH_END_YEAR")
  val RepresentativeWorkCap: ConfigKey = k(
    "graph.coauthor-edge.representative-work-cap",
    Integer,
    "SCHOLARCHAIN_GRAPH_REPRESENTATIVE_WORK_CAP"
  )
  val MaximumTeamWorkCap: ConfigKey = k(
    "graph.researcher-metrics.maximum-team-work-cap",
    Integer,
    "SCHOLARCHAIN_GRAPH_MAXIMUM_TEAM_WORK_CAP"
  )

  val BridgeAlgorithm: ConfigKey = k("bridge.algorithm", Text, "SCHOLARCHAIN_BRIDGE_ALGORITHM")
  val BridgeSampleSize: ConfigKey =
    k("bridge.sample-size", Integer, "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE")
  val BridgeMinDegree: ConfigKey = k("bridge.min-degree", Integer, "SCHOLARCHAIN_BRIDGE_MIN_DEGREE")
  val BridgeTopK: ConfigKey = k("bridge.top-k", Integer, "SCHOLARCHAIN_BRIDGE_TOP_K")

  val GenerationModelId: ConfigKey =
    k("rag.generation-model-id", Text, "SCHOLARCHAIN_GENERATION_MODEL_ID")
  val RetrievalTopK: ConfigKey = k("rag.retrieval-top-k", Integer, "SCHOLARCHAIN_RETRIEVAL_TOP_K")

  // ---- rag.embedding (the single source of the embedding model; replaces
  // rag.embedding-model-id, whose environment variable it keeps) ---------------------------
  val EmbeddingProvider: ConfigKey =
    k("rag.embedding.provider", Text, "SCHOLARCHAIN_EMBEDDING_PROVIDER")
  val EmbeddingModelId: ConfigKey =
    k("rag.embedding.model-id", Text, "SCHOLARCHAIN_EMBEDDING_MODEL_ID")
  val EmbeddingDimension: ConfigKey =
    k("rag.embedding.dimension", Integer, "SCHOLARCHAIN_EMBEDDING_DIMENSION")
  val EmbeddingApiKeySecretId: ConfigKey = k(
    "rag.embedding.api-key-secret-id",
    Text,
    "SCHOLARCHAIN_EMBEDDING_API_KEY_SECRET_ID"
  )

  // ---- rag.llm (the runtime LLM adapter; optional, the placeholder means unset) -----------
  val LlmApiKeySecretId: ConfigKey = k(
    "rag.llm.api-key-secret-id",
    Text,
    "SCHOLARCHAIN_LLM_API_KEY_SECRET_ID"
  )

  // ---- rag.chunking (token budget of semantic-document chunks; non-secret defaults) -------
  val ChunkingMaxTokens: ConfigKey =
    k("rag.chunking.max-tokens", Integer, "SCHOLARCHAIN_RAG_CHUNKING_MAX_TOKENS")
  val ChunkingOverlapTokens: ConfigKey =
    k("rag.chunking.overlap-tokens", Integer, "SCHOLARCHAIN_RAG_CHUNKING_OVERLAP_TOKENS")

  // ---- services (the REST runtime; added in Phase 10, 2026-11-22) -------------------------
  // Read only by ServicesConfig.from, not by the full ScholarChainConfig load, so batch and
  // loader components that never run the REST service are not blocked by its placeholders.
  private def svc(path: String, t: ConfigKeyType, env: String) =
    k(s"services.$path", t, s"SCHOLARCHAIN_SERVICES_$env")

  val ServicesHttpHost: ConfigKey = svc("http.host", Text, "HTTP_HOST")
  val ServicesHttpPort: ConfigKey = svc("http.port", Integer, "HTTP_PORT")
  val ServicesHttpMaxRequestBodyBytes: ConfigKey =
    svc("http.max-request-body-bytes", Integer, "HTTP_MAX_REQUEST_BODY_BYTES")
  val ServicesApiKeySecretId: ConfigKey = svc("api-key-secret-id", Text, "API_KEY_SECRET_ID")
  val ServicesSnapshotManifestUri: ConfigKey =
    svc("collaboration-snapshot.manifest-uri", Text, "SNAPSHOT_MANIFEST_URI")
  val ServicesQuerySyncWindow: ConfigKey = svc("query.sync-window", Duration, "QUERY_SYNC_WINDOW")
  val ServicesQueryRequestTimeout: ConfigKey =
    svc("query.request-timeout", Duration, "QUERY_REQUEST_TIMEOUT")
  val ServicesGraphMaxDepth: ConfigKey = svc("graph.max-depth", Integer, "GRAPH_MAX_DEPTH")
  val ServicesGraphDefaultPageSize: ConfigKey =
    svc("graph.default-page-size", Integer, "GRAPH_DEFAULT_PAGE_SIZE")
  val ServicesGraphMaxPageSize: ConfigKey =
    svc("graph.max-page-size", Integer, "GRAPH_MAX_PAGE_SIZE")
  val ServicesGraphEdgeTypes: ConfigKey = svc("graph.edge-types", TextList, "GRAPH_EDGE_TYPES")
  val ServicesGraphCallTimeout: ConfigKey =
    svc("graph.call-timeout", Duration, "GRAPH_CALL_TIMEOUT")
  val ServicesCircuitBreakerFailureThreshold: ConfigKey =
    svc("circuit-breaker.failure-threshold", Integer, "CIRCUIT_BREAKER_FAILURE_THRESHOLD")
  val ServicesCircuitBreakerOpenDuration: ConfigKey =
    svc("circuit-breaker.open-duration", Duration, "CIRCUIT_BREAKER_OPEN_DURATION")
  val ServicesRetryMaxAttempts: ConfigKey =
    svc("retry.max-attempts", Integer, "RETRY_MAX_ATTEMPTS")
  val ServicesIdempotencyRecordTtl: ConfigKey =
    svc("idempotency.record-ttl", Duration, "IDEMPOTENCY_RECORD_TTL")
  val ServicesJobsMaxConcurrent: ConfigKey =
    svc("jobs.max-concurrent", Integer, "JOBS_MAX_CONCURRENT")
  val ServicesJobsQueueCapacity: ConfigKey =
    svc("jobs.queue-capacity", Integer, "JOBS_QUEUE_CAPACITY")
  val ServicesExposeDatasetExcerpts: ConfigKey =
    svc("expose-dataset-excerpts", Flag, "EXPOSE_DATASET_EXCERPTS")
  val ServicesMetricsEnabled: ConfigKey = svc("metrics-enabled", Flag, "METRICS_ENABLED")

  val ServicesKeys: Seq[ConfigKey] = Seq(
    ServicesHttpHost,
    ServicesHttpPort,
    ServicesHttpMaxRequestBodyBytes,
    ServicesApiKeySecretId,
    ServicesSnapshotManifestUri,
    ServicesQuerySyncWindow,
    ServicesQueryRequestTimeout,
    ServicesGraphMaxDepth,
    ServicesGraphDefaultPageSize,
    ServicesGraphMaxPageSize,
    ServicesGraphEdgeTypes,
    ServicesGraphCallTimeout,
    ServicesCircuitBreakerFailureThreshold,
    ServicesCircuitBreakerOpenDuration,
    ServicesRetryMaxAttempts,
    ServicesIdempotencyRecordTtl,
    ServicesJobsMaxConcurrent,
    ServicesJobsQueueCapacity,
    ServicesExposeDatasetExcerpts,
    ServicesMetricsEnabled
  )

  val all: Seq[ConfigKey] = Seq(
    AwsAccountId,
    AwsRegion,
    S3Bucket
  ) ++ S3Prefixes ++ Seq(
    NeptuneEndpoint,
    NeptunePort,
    NeptuneIamAuth,
    NeptuneReadOnly,
    NeptuneBulkLoadRoleArn,
    NeptuneLoadSourceUri
  ) ++ DynamoDbTables ++ Seq(DynamoDbQueryAudit, S3VectorsBucket) ++ S3VectorsIndexes.map(
    _._2
  ) ++ Seq(
    S3VectorsDimension,
    S3VectorsDistanceMetric,
    OpenSearchEnabled,
    OpenSearchEndpoint
  ) ++ RequestPathKeys ++ Seq(
    MatchThreshold,
    PossibleMatchThreshold,
    GraphStartYear,
    GraphEndYear,
    RepresentativeWorkCap,
    MaximumTeamWorkCap,
    BridgeAlgorithm,
    BridgeSampleSize,
    BridgeMinDegree,
    BridgeTopK,
    GenerationModelId,
    RetrievalTopK,
    EmbeddingProvider,
    EmbeddingModelId,
    EmbeddingDimension,
    EmbeddingApiKeySecretId,
    LlmApiKeySecretId,
    ChunkingMaxTokens,
    ChunkingOverlapTokens
  ) ++ ServicesKeys
