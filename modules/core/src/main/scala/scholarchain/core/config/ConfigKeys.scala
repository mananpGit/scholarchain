package scholarchain.core.config

/** Value type of a configuration key. */
enum ConfigKeyType:
  case Text, Integer, Decimal, Flag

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

  val RawBucket: ConfigKey = k("storage.raw-bucket", Text, "SCHOLARCHAIN_RAW_BUCKET")
  val CuratedBucket: ConfigKey = k("storage.curated-bucket", Text, "SCHOLARCHAIN_CURATED_BUCKET")
  val NeptuneEndpoint: ConfigKey =
    k("storage.neptune-endpoint", Text, "SCHOLARCHAIN_NEPTUNE_ENDPOINT")
  val DynamoDbTable: ConfigKey = k("storage.dynamodb-table", Text, "SCHOLARCHAIN_DYNAMODB_TABLE")
  val VectorBucket: ConfigKey = k("storage.vector-bucket", Text, "SCHOLARCHAIN_VECTOR_BUCKET")
  val VectorIndex: ConfigKey = k("storage.vector-index", Text, "SCHOLARCHAIN_VECTOR_INDEX")
  val OpenSearchEnabled: ConfigKey =
    k("storage.opensearch.enabled", Flag, "SCHOLARCHAIN_OPENSEARCH_ENABLED")
  val OpenSearchEndpoint: ConfigKey =
    k("storage.opensearch.endpoint", Text, "SCHOLARCHAIN_OPENSEARCH_ENDPOINT")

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
  val EmbeddingModelId: ConfigKey =
    k("rag.embedding-model-id", Text, "SCHOLARCHAIN_EMBEDDING_MODEL_ID")
  val RetrievalTopK: ConfigKey = k("rag.retrieval-top-k", Integer, "SCHOLARCHAIN_RETRIEVAL_TOP_K")

  val all: Seq[ConfigKey] = Seq(
    AwsAccountId,
    AwsRegion,
    RawBucket,
    CuratedBucket,
    NeptuneEndpoint,
    DynamoDbTable,
    VectorBucket,
    VectorIndex,
    OpenSearchEnabled,
    OpenSearchEndpoint,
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
    EmbeddingModelId,
    RetrievalTopK
  )
