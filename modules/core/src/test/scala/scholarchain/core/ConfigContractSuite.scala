package scholarchain.core

import com.typesafe.config.{Config, ConfigValueType}
import scholarchain.core.config.*
import scholarchain.core.model.{TimeWindow, VectorDocumentType}

import scala.jdk.CollectionConverters.*

class ConfigContractSuite extends munit.FunSuite:
  import Fixtures.orFail

  private val ExternalPath = "/etc/scholarchain/dev.conf"

  /** A complete external file with example (non-real) values. */
  private val completeExternal: String =
    """scholarchain {
      |  config-version = 1
      |  aws { account-id = "111122223333", region = "us-east-1" }
      |  storage {
      |    s3.bucket = "file-runtime-bucket"
      |    neptune.endpoint = "neptune.example.internal"
      |    dynamodb.tables {
      |      run-ledger = "file-run-ledger"
      |      entity-link-cache = "file-entity-link-cache"
      |      query-session = "file-query-session"
      |      evidence-bundle = "file-evidence-bundle"
      |      artifact-registry = "file-artifact-registry"
      |      researcher-metric-cache = "file-researcher-metric-cache"
      |    }
      |    s3-vectors.bucket = "file-vector-bucket"
      |  }
      |  entity-resolution.thresholds { match = 0.9, possible-match = 0.6 }
      |  graph.time-window { start-year = 2000, end-year = 2024 }
      |  bridge { algorithm = "betweenness", sample-size = 500, min-degree = 2, top-k = 25 }
      |  rag {
      |    generation-model-id = "gen-model"
      |    retrieval-top-k = 8
      |    embedding.api-key-secret-id = "scholarchain/dev/embedding-api-key"
      |  }
      |}""".stripMargin

  /** Non-secret defaults in reference.conf, by key. Every other leaf is a placeholder. */
  private val defaults: Map[ConfigKey, Any] = Map(
    ConfigKeys.OpenSearchEnabled -> false,
    ConfigKeys.RepresentativeWorkCap -> 5,
    ConfigKeys.MaximumTeamWorkCap -> 100,
    ConfigKeys.S3PrefixRaw -> "raw",
    ConfigKeys.S3PrefixCurated -> "curated",
    ConfigKeys.S3PrefixGraph -> "graph",
    ConfigKeys.S3PrefixSemanticContext -> "semantic-context",
    ConfigKeys.S3PrefixReports -> "reports",
    ConfigKeys.S3PrefixLogs -> "logs",
    ConfigKeys.NeptunePort -> 8182,
    ConfigKeys.NeptuneIamAuth -> true,
    ConfigKeys.NeptuneReadOnly -> true,
    ConfigKeys.s3VectorsIndex(VectorDocumentType.ResearcherProfile) -> "researcher-profile-v1",
    ConfigKeys.s3VectorsIndex(VectorDocumentType.CollaborationCommunity) ->
      "collaboration-community-v1",
    ConfigKeys.s3VectorsIndex(VectorDocumentType.PaperAbstract) -> "paper-abstract-v1",
    ConfigKeys.s3VectorsIndex(VectorDocumentType.CollaborationPath) -> "collaboration-path-v1",
    ConfigKeys.s3VectorsIndex(VectorDocumentType.TopicInstitutionSummary) ->
      "topic-institution-summary-v1",
    ConfigKeys.S3VectorsDimension -> 1024,
    ConfigKeys.S3VectorsDistanceMetric -> "cosine",
    ConfigKeys.EmbeddingProvider -> "voyage",
    ConfigKeys.EmbeddingModelId -> "voyage-4-lite",
    ConfigKeys.EmbeddingDimension -> 1024,
    ConfigKeys.ChunkingMaxTokens -> 512,
    ConfigKeys.ChunkingOverlapTokens -> 64,
    ConfigKeys.RequestPathConnectTimeout -> "3s",
    ConfigKeys.RequestPathSocketTimeout -> "10s",
    ConfigKeys.RequestPathAttemptTimeout -> "10s",
    ConfigKeys.RequestPathCallTimeout -> "10s",
    ConfigKeys.RequestPathMaxAttempts -> 2,
    ConfigKeys.RequestPathTotalBudget -> "15s",
    ConfigKeys.ServicesHttpHost -> "127.0.0.1",
    ConfigKeys.ServicesHttpPort -> 8080,
    ConfigKeys.ServicesHttpMaxRequestBodyBytes -> 16384,
    ConfigKeys.ServicesQuerySyncWindow -> "5s",
    ConfigKeys.ServicesQueryRequestTimeout -> "75s",
    ConfigKeys.ServicesGraphMaxDepth -> 2,
    ConfigKeys.ServicesGraphDefaultPageSize -> 25,
    ConfigKeys.ServicesGraphMaxPageSize -> 100,
    ConfigKeys.ServicesGraphEdgeTypes ->
      List("COAUTHORED_WITH", "AUTHORED", "AFFILIATED_WITH").asJava,
    ConfigKeys.ServicesGraphCallTimeout -> "10s",
    ConfigKeys.ServicesCircuitBreakerFailureThreshold -> 5,
    ConfigKeys.ServicesCircuitBreakerOpenDuration -> "30s",
    ConfigKeys.ServicesRetryMaxAttempts -> 2,
    ConfigKeys.ServicesIdempotencyRecordTtl -> "24h",
    ConfigKeys.ServicesJobsMaxConcurrent -> 4,
    ConfigKeys.ServicesJobsQueueCapacity -> 32,
    ConfigKeys.ServicesExposeDatasetExcerpts -> false,
    ConfigKeys.ServicesMetricsEnabled -> true
  )

  /** Keys read only by `ServicesConfig.from`, not by the full `ScholarChainConfig` load. */
  private val servicesOnly: Set[ConfigKey] = ConfigKeys.ServicesKeys.toSet

  /** Placeholders that are required only when a flag enables them. */
  private val conditionallyRequired: Set[ConfigKey] = Set(
    ConfigKeys.OpenSearchEndpoint,
    ConfigKeys.NeptuneBulkLoadRoleArn,
    ConfigKeys.NeptuneLoadSourceUri
  )

  /** Optional placeholders: `CHANGE_ME` means unset and is never an error. */
  private val optionalKeys: Set[ConfigKey] =
    Set(ConfigKeys.LlmApiKeySecretId, ConfigKeys.DynamoDbQueryAudit)

  private def files(entries: (String, String)*): String => Either[String, String] =
    val m = entries.toMap
    p => m.get(p).toRight(s"no such file: $p")

  private val noFiles: String => Either[String, String] = files()

  private def load(env: Map[String, String], read: String => Either[String, String]) =
    ConfigLoader.load(env, read)

  // ---- reference.conf contract ---------------------------------------------------------

  test("reference.conf declares config-version 1 and an empty config-file") {
    val ref = ConfigLoader.referenceConfig()
    assertEquals(ref.getInt(ConfigLoader.VersionPath), 1)
    assertEquals(ref.getString(ConfigLoader.ConfigFilePath), "")
  }

  test("reference.conf contains only placeholders and the listed non-secret defaults") {
    val ref = ConfigLoader.referenceConfig().resolve()
    val allowedNonPlaceholders = Map[String, Any](
      ConfigLoader.VersionPath -> 1,
      ConfigLoader.ConfigFilePath -> ""
    ) ++ defaults.map((k, v) => k.path -> v)
    ref.entrySet().asScala.filter(_.getKey.startsWith("scholarchain.")).foreach { e =>
      val path = e.getKey
      val value = e.getValue.unwrapped
      allowedNonPlaceholders.get(path) match
        case Some(expected) => assertEquals(value, expected, path)
        case None =>
          assertEquals(e.getValue.valueType, ConfigValueType.STRING, path)
          assertEquals(value, ConfigLoader.Placeholder, path)
    }
  }

  test("every declared key is in reference.conf and every reference leaf is declared") {
    val ref = ConfigLoader.referenceConfig()
    val leaves = ref.entrySet().asScala.map(_.getKey).filter(_.startsWith("scholarchain.")).toSet
    val declared = ConfigKeys.all.map(_.path).toSet
    assertEquals(leaves -- Set(ConfigLoader.VersionPath, ConfigLoader.ConfigFilePath), declared)
  }

  test("environment variable names are unique and prefixed") {
    val names = ConfigKeys.all.map(_.envVar)
    assertEquals(names.distinct.size, names.size)
    names.foreach(n => assert(n.startsWith("SCHOLARCHAIN_"), n))
    assert(!names.contains(ConfigLoader.ConfigFileEnvVar))
  }

  // ---- placeholders --------------------------------------------------------------------

  test("reference.conf alone loads but every required value is an unresolved placeholder") {
    val merged = load(Map.empty, noFiles).getOrElse(fail("reference.conf should load"))
    ScholarChainConfig.from(merged) match
      case Right(c) => fail(s"placeholders must not resolve: $c")
      case Left(errors) =>
        val unresolved = errors.collect { case ConfigError.UnresolvedPlaceholder(p) => p }.toSet
        val required = ConfigKeys.all.map(_.path).toSet --
          (defaults.keySet ++ conditionallyRequired ++ optionalKeys ++ servicesOnly).map(_.path)
        assertEquals(unresolved, required)
        assertEquals(
          errors.filterNot(_.isInstanceOf[ConfigError.UnresolvedPlaceholder]),
          Nil,
          "the defaults themselves are valid"
        )
  }

  // ---- researcher-metrics maximum-team cap ---------------------------------------------

  test("the maximum-team cap defaults to 100 and matches ResearcherMetrics' default") {
    val c = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal)).orFail
    assertEquals(c.graph.maximumTeamWorkCap, 100)
    assertEquals(
      c.graph.maximumTeamWorkCap,
      scholarchain.core.model.ResearcherMetrics.DefaultMaximumTeamWorkCap
    )
    assertEquals(ConfigKeys.MaximumTeamWorkCap.envVar, "SCHOLARCHAIN_GRAPH_MAXIMUM_TEAM_WORK_CAP")
  }

  test("the maximum-team cap can be overridden by the external file and the environment") {
    val fromFile = completeExternal.replace(
      "graph.time-window { start-year = 2000, end-year = 2024 }",
      "graph.time-window { start-year = 2000, end-year = 2024 }\n" +
        "  graph.researcher-metrics.maximum-team-work-cap = 20"
    )
    val c = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> fromFile)).orFail
    assertEquals(c.graph.maximumTeamWorkCap, 20)
    assertEquals(c.graph.representativeWorkCap, 5, "the other cap is independent")
    val env = externalEnv + (ConfigKeys.MaximumTeamWorkCap.envVar -> "7")
    val e = ConfigLoader.loadAll(env, files(ExternalPath -> fromFile)).orFail
    assertEquals(e.graph.maximumTeamWorkCap, 7)
  }

  test("a maximum-team cap outside [1, 100] or of the wrong type is rejected") {
    Seq("0", "-1", "101").foreach { v =>
      val env = externalEnv + (ConfigKeys.MaximumTeamWorkCap.envVar -> v)
      val merged = load(env, files(ExternalPath -> completeExternal)).orFail
      GraphConfig.from(merged) match
        case Left(List(ConfigError.InvalidValue(p, _))) =>
          assertEquals(p, ConfigKeys.MaximumTeamWorkCap.path, v)
        case other => fail(s"expected InvalidValue for cap $v, got $other")
    }
    val env = externalEnv + (ConfigKeys.MaximumTeamWorkCap.envVar -> "all")
    val merged = load(env, files(ExternalPath -> completeExternal)).orFail
    assertEquals(
      GraphConfig.from(merged),
      Left(List(ConfigError.WrongType(ConfigKeys.MaximumTeamWorkCap.path, "integer")))
    )
  }

  // ---- coauthor-edge representative-work cap -------------------------------------------

  private val externalEnv = Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath)

  test("the representative-work cap defaults to 5 and matches CoauthorEdge's default") {
    val c = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal)).orFail
    assertEquals(c.graph.representativeWorkCap, 5)
    assertEquals(
      c.graph.representativeWorkCap,
      scholarchain.core.model.CoauthorEdge.DefaultRepresentativeWorkCap
    )
  }

  test("the representative-work cap can be overridden by the external file and the environment") {
    val fromFile = completeExternal.replace(
      "graph.time-window { start-year = 2000, end-year = 2024 }",
      "graph.time-window { start-year = 2000, end-year = 2024 }\n" +
        "  graph.coauthor-edge.representative-work-cap = 8"
    )
    val c = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> fromFile)).orFail
    assertEquals(c.graph.representativeWorkCap, 8)
    val env = externalEnv + (ConfigKeys.RepresentativeWorkCap.envVar -> "3")
    val e = ConfigLoader.loadAll(env, files(ExternalPath -> fromFile)).orFail
    assertEquals(e.graph.representativeWorkCap, 3)
  }

  test("a representative-work cap outside [1, 100] or of the wrong type is rejected") {
    Seq("0", "-1", "101").foreach { v =>
      val env = externalEnv + (ConfigKeys.RepresentativeWorkCap.envVar -> v)
      val merged = load(env, files(ExternalPath -> completeExternal)).orFail
      GraphConfig.from(merged) match
        case Left(List(ConfigError.InvalidValue(p, _))) =>
          assertEquals(p, ConfigKeys.RepresentativeWorkCap.path, v)
        case other => fail(s"expected InvalidValue for cap $v, got $other")
    }
    val env = externalEnv + (ConfigKeys.RepresentativeWorkCap.envVar -> "five")
    val merged = load(env, files(ExternalPath -> completeExternal)).orFail
    assertEquals(
      GraphConfig.from(merged),
      Left(List(ConfigError.WrongType(ConfigKeys.RepresentativeWorkCap.path, "integer")))
    )
  }

  test("a section with any remaining placeholder fails, other sections still load") {
    val partial = completeExternal.replace("\"file-vector-bucket\"", "\"CHANGE_ME\"")
    val merged =
      load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), files(ExternalPath -> partial))
        .getOrElse(fail("should load"))
    assertEquals(
      StorageConfig.from(merged),
      Left(List(ConfigError.UnresolvedPlaceholder(ConfigKeys.S3VectorsBucket.path)))
    )
    assert(AwsConfig.from(merged).isRight)
    assert(DynamoDbTables.from(merged).isRight, "one store's section loads without the others")
    assert(S3Config.from(merged).isRight)
  }

  test("the OpenSearch endpoint placeholder is an error only when OpenSearch is enabled") {
    val env = Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath)
    val disabled = load(env, files(ExternalPath -> completeExternal)).flatMap(StorageConfig.from)
    assertEquals(disabled.map(_.openSearch), Right(OpenSearchConfig(enabled = false, None)))
    val enabled = load(
      env + (ConfigKeys.OpenSearchEnabled.envVar -> "true"),
      files(ExternalPath -> completeExternal)
    ).flatMap(StorageConfig.from)
    assertEquals(
      enabled,
      Left(List(ConfigError.UnresolvedPlaceholder(ConfigKeys.OpenSearchEndpoint.path)))
    )
  }

  // ---- precedence ----------------------------------------------------------------------

  test("external file overrides reference.conf") {
    val c = ConfigLoader
      .loadAll(
        Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath),
        files(ExternalPath -> completeExternal)
      )
      .getOrElse(fail("should load"))
    assertEquals(c.storage.s3.bucket, "file-runtime-bucket")
    assertEquals(c.graph.timeWindow, TimeWindow(2000, 2024))
    assertEquals(c.configVersion, 1)
  }

  test("environment variables override the external file and reference.conf") {
    val env = Map(
      ConfigLoader.ConfigFileEnvVar -> ExternalPath,
      ConfigKeys.S3Bucket.envVar -> "env-runtime-bucket",
      ConfigKeys.MatchThreshold.envVar -> "0.95",
      ConfigKeys.GraphEndYear.envVar -> "2025"
    )
    val c =
      ConfigLoader.loadAll(env, files(ExternalPath -> completeExternal)).getOrElse(fail("load"))
    assertEquals(c.storage.s3.bucket, "env-runtime-bucket")
    assertEquals(c.entityResolution.matchThreshold, 0.95)
    assertEquals(c.graph.timeWindow, TimeWindow(2000, 2025))
    assertEquals(c.storage.dynamoDb.runLedger, "file-run-ledger")
  }

  test("environment variables alone can satisfy every required key (no external file)") {
    val values = Map(
      ConfigKeys.AwsAccountId -> "111122223333",
      ConfigKeys.AwsRegion -> "eu-west-1",
      ConfigKeys.S3Bucket -> "env-runtime",
      ConfigKeys.NeptuneEndpoint -> "neptune.env.internal",
      ConfigKeys.S3VectorsBucket -> "env-vectors",
      ConfigKeys.EmbeddingApiKeySecretId -> "env/embedding-key",
      ConfigKeys.MatchThreshold -> "0.8",
      ConfigKeys.PossibleMatchThreshold -> "0.5",
      ConfigKeys.GraphStartYear -> "1990",
      ConfigKeys.GraphEndYear -> "2020",
      ConfigKeys.BridgeAlgorithm -> "betweenness",
      ConfigKeys.BridgeSampleSize -> "100",
      ConfigKeys.BridgeMinDegree -> "1",
      ConfigKeys.BridgeTopK -> "10",
      ConfigKeys.GenerationModelId -> "gen",
      ConfigKeys.RetrievalTopK -> "5"
    ) ++ ConfigKeys.DynamoDbTables.map(k => k -> ("env-" + k.path.split('.').last))
    val env = values.map((k, v) => k.envVar -> v)
    val c = ConfigLoader.loadAll(env, noFiles).getOrElse(fail("should load"))
    assertEquals(c.aws.region, "eu-west-1")
    assertEquals(c.graph.timeWindow, TimeWindow(1990, 2020))
  }

  test("blank environment variables are treated as unset") {
    val env = Map(
      ConfigLoader.ConfigFileEnvVar -> ExternalPath,
      ConfigKeys.S3Bucket.envVar -> "   "
    )
    val c =
      ConfigLoader.loadAll(env, files(ExternalPath -> completeExternal)).getOrElse(fail("load"))
    assertEquals(c.storage.s3.bucket, "file-runtime-bucket")
  }

  test("the external file path comes from the environment before reference.conf") {
    val refWithPath = com.typesafe.config.ConfigFactory
      .parseString(s"""scholarchain.config-file = "/from/reference.conf"""")
      .withFallback(ConfigLoader.referenceConfig())
    val read = files(ExternalPath -> completeExternal)
    // reference.conf path alone: file not found
    assertEquals(
      ConfigLoader.load(Map.empty, read, refWithPath),
      Left(
        List(
          ConfigError.ExternalFileUnreadable(
            "/from/reference.conf",
            "no such file: /from/reference.conf"
          )
        )
      )
    )
    // environment path wins
    assert(
      ConfigLoader
        .load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), read, refWithPath)
        .isRight
    )
  }

  // ---- versions and failures -----------------------------------------------------------

  test("an external file with an unsupported config-version is rejected") {
    val v2 = completeExternal.replace("config-version = 1", "config-version = 2")
    assertEquals(
      load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), files(ExternalPath -> v2)),
      Left(List(ConfigError.UnsupportedConfigVersion(ExternalPath, Some(2), List(1))))
    )
  }

  test("an external file without config-version is rejected") {
    val unversioned = completeExternal.replace("config-version = 1", "")
    assertEquals(
      load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), files(ExternalPath -> unversioned)),
      Left(List(ConfigError.UnsupportedConfigVersion(ExternalPath, None, List(1))))
    )
  }

  test("an unreadable or unparsable external file is a typed error") {
    assertEquals(
      load(Map(ConfigLoader.ConfigFileEnvVar -> "/missing.conf"), noFiles),
      Left(List(ConfigError.ExternalFileUnreadable("/missing.conf", "no such file: /missing.conf")))
    )
    load(
      Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath),
      files(ExternalPath -> "scholarchain {")
    ) match
      case Left(List(ConfigError.ParseFailure(ExternalPath, _))) => ()
      case other => fail(s"expected ParseFailure, got $other")
  }

  test("value rules: account ID, threshold order, time window, positive counts") {
    val bad = completeExternal
      .replace("\"111122223333\"", "\"1234\"")
      .replace("possible-match = 0.6", "possible-match = 0.95")
      .replace("start-year = 2000", "start-year = 2030")
      .replace("top-k = 25", "top-k = 0")
    ConfigLoader.loadAll(
      Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath),
      files(ExternalPath -> bad)
    ) match
      case Right(c) => fail(s"expected errors, got $c")
      case Left(errors) =>
        val paths = errors.collect { case ConfigError.InvalidValue(p, _) => p }.toSet
        assertEquals(
          paths,
          Set(
            ConfigKeys.AwsAccountId.path,
            ConfigKeys.PossibleMatchThreshold.path,
            ConfigKeys.GraphEndYear.path,
            ConfigKeys.BridgeTopK.path
          )
        )
  }

  test("a value of the wrong type is a typed error") {
    val bad = completeExternal.replace("sample-size = 500", "sample-size = \"many\"")
    val merged =
      load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), files(ExternalPath -> bad))
        .getOrElse(fail("should load"))
    assertEquals(
      BridgeConfig.from(merged),
      Left(List(ConfigError.WrongType(ConfigKeys.BridgeSampleSize.path, "integer")))
    )
  }

  test("file substitutions are not resolved from the real process environment") {
    val withSubst = completeExternal.replace("\"file-run-ledger\"", "${?HOME}")
    val merged =
      load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), files(ExternalPath -> withSubst))
        .getOrElse(fail("should load"))
    // ${?HOME} is undefined without system resolution, so the reference placeholder remains.
    assertEquals(
      StorageConfig.from(merged),
      Left(List(ConfigError.UnresolvedPlaceholder(ConfigKeys.DynamoDbRunLedger.path)))
    )
  }

  // ---- Phase 7 storage and embedding contract ------------------------------------------

  private def merged(env: Map[String, String] = Map.empty, file: String = completeExternal) =
    load(externalEnv ++ env, files(ExternalPath -> file)).orFail

  private def invalidAt(errors: List[ConfigError]): Set[String] =
    errors.collect { case ConfigError.InvalidValue(p, _) => p }.toSet

  test("defaults load: prefixes, Neptune, S3 Vectors indexes, dimension, metric, Voyage") {
    val c = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal)).orFail
    assertEquals(
      c.storage.s3.prefixes,
      S3Prefixes("raw", "curated", "graph", "semantic-context", "reports", "logs")
    )
    assertEquals(
      c.storage.neptune,
      NeptuneConfig("neptune.example.internal", 8182, iamAuth = true, readOnly = true, None)
    )
    assertEquals(
      c.storage.s3Vectors.indexes,
      VectorDocumentType.all.map(t => t -> t.defaultIndexName).toMap
    )
    assertEquals(
      c.storage.s3Vectors.indexFor(VectorDocumentType.PaperAbstract),
      "paper-abstract-v1"
    )
    assertEquals(c.storage.s3Vectors.dimension, 1024)
    assertEquals(c.storage.s3Vectors.distanceMetric, DistanceMetric.Cosine)
    assertEquals(
      c.rag.embedding,
      EmbeddingConfig(
        EmbeddingProvider.Voyage,
        "voyage-4-lite",
        1024,
        "scholarchain/dev/embedding-api-key"
      )
    )
    assertEquals(c.storage.openSearch, OpenSearchConfig(enabled = false, None))
    assertEquals(c.storage.dynamoDb.researcherMetricCache, "file-researcher-metric-cache")
  }

  test("the old single-value keys are gone and the embedding model has one source") {
    val ref = ConfigLoader.referenceConfig()
    Seq(
      "scholarchain.storage.raw-bucket",
      "scholarchain.storage.curated-bucket",
      "scholarchain.storage.neptune-endpoint",
      "scholarchain.storage.dynamodb-table",
      "scholarchain.storage.vector-bucket",
      "scholarchain.storage.vector-index",
      "scholarchain.rag.embedding-model-id"
    ).foreach(p => assert(!ref.hasPath(p), p))
    assertEquals(ConfigKeys.all.count(_.path.contains("model-id")), 2) // generation + embedding
    assertEquals(ConfigKeys.EmbeddingModelId.envVar, "SCHOLARCHAIN_EMBEDDING_MODEL_ID")
  }

  test("an embedding dimension that differs from the S3 Vectors dimension is rejected") {
    val m = merged(Map(ConfigKeys.EmbeddingDimension.envVar -> "512"))
    assertEquals(
      invalidAt(RagConfig.from(m).left.getOrElse(Nil)),
      Set(ConfigKeys.EmbeddingDimension.path)
    )
    assertEquals(
      invalidAt(S3VectorsConfig.from(m).left.getOrElse(Nil)),
      Set(ConfigKeys.S3VectorsDimension.path)
    )
    // Changing both together is accepted.
    val both = merged(
      Map(
        ConfigKeys.EmbeddingDimension.envVar -> "512",
        ConfigKeys.S3VectorsDimension.envVar -> "512"
      )
    )
    assertEquals(RagConfig.from(both).map(_.embedding.dimension), Right(512))
    assertEquals(S3VectorsConfig.from(both).map(_.dimension), Right(512))
  }

  test("a wrong-typed dimension is reported once, by its own section") {
    val m = merged(Map(ConfigKeys.S3VectorsDimension.envVar -> "large"))
    assertEquals(
      S3VectorsConfig.from(m),
      Left(List(ConfigError.WrongType(ConfigKeys.S3VectorsDimension.path, "integer")))
    )
    assert(EmbeddingConfig.from(m).isRight)
  }

  test("S3 Vectors index names that break the naming rule are rejected") {
    val key = ConfigKeys.s3VectorsIndex(VectorDocumentType.CollaborationPath)
    Seq("ab", "Collab-Path", "collab_path", "-path", "path-", "a" * 64).foreach { bad =>
      assertEquals(
        invalidAt(S3VectorsConfig.from(merged(Map(key.envVar -> bad))).left.getOrElse(Nil)),
        Set(key.path),
        bad
      )
    }
    assert(S3VectorsConfig.from(merged(Map(key.envVar -> "collab.path-v2"))).isRight)
  }

  test("two document types may not share an index") {
    val a = ConfigKeys.s3VectorsIndex(VectorDocumentType.ResearcherProfile)
    val b = ConfigKeys.s3VectorsIndex(VectorDocumentType.PaperAbstract)
    val m = merged(Map(b.envVar -> "researcher-profile-v1"))
    assertEquals(invalidAt(S3VectorsConfig.from(m).left.getOrElse(Nil)), Set(a.path, b.path))
  }

  test("S3 Vectors bucket, dimension range, and distance metric rules") {
    val m = merged(
      Map(
        ConfigKeys.S3VectorsBucket.envVar -> "vectors.with.dots",
        ConfigKeys.S3VectorsDistanceMetric.envVar -> "dot",
        ConfigKeys.S3VectorsDimension.envVar -> "5000",
        ConfigKeys.EmbeddingDimension.envVar -> "5000"
      )
    )
    assertEquals(
      invalidAt(S3VectorsConfig.from(m).left.getOrElse(Nil)),
      Set(
        ConfigKeys.S3VectorsBucket.path,
        ConfigKeys.S3VectorsDistanceMetric.path,
        ConfigKeys.S3VectorsDimension.path
      )
    )
    val euclid = merged(Map(ConfigKeys.S3VectorsDistanceMetric.envVar -> "euclidean"))
    assertEquals(
      S3VectorsConfig.from(euclid).map(_.distanceMetric),
      Right(DistanceMetric.Euclidean)
    )
  }

  test("embedding provider and secret ID rules; the secret is an ID, never a key") {
    val m = merged(
      Map(
        ConfigKeys.EmbeddingProvider.envVar -> "bedrock",
        ConfigKeys.EmbeddingApiKeySecretId.envVar -> "pa-not a secret id"
      )
    )
    assertEquals(
      invalidAt(EmbeddingConfig.from(m).left.getOrElse(Nil)),
      Set(ConfigKeys.EmbeddingProvider.path, ConfigKeys.EmbeddingApiKeySecretId.path)
    )
    val arn = merged(
      Map(
        ConfigKeys.EmbeddingApiKeySecretId.envVar ->
          "arn:aws:secretsmanager:us-east-2:111122223333:secret:scholarchain/voyage-AbCdEf"
      )
    )
    assert(EmbeddingConfig.from(arn).isRight)
    val ref = ConfigLoader.referenceConfig()
    assertEquals(ref.getString(ConfigKeys.EmbeddingApiKeySecretId.path), ConfigLoader.Placeholder)
    assert(!ConfigKeys.all.exists(k => k.path.endsWith("api-key")), "no key-valued config entry")
  }

  test("LLM API key secret ID: declared, optional placeholder, validated like the embedding one") {
    // Declared key, env var, and placeholder default.
    assertEquals(ConfigKeys.LlmApiKeySecretId.path, "scholarchain.rag.llm.api-key-secret-id")
    assertEquals(ConfigKeys.LlmApiKeySecretId.envVar, "SCHOLARCHAIN_LLM_API_KEY_SECRET_ID")
    assertEquals(ConfigKeys.LlmApiKeySecretId.valueType, ConfigKeyType.Text)
    assert(ConfigKeys.all.contains(ConfigKeys.LlmApiKeySecretId))
    val ref = ConfigLoader.referenceConfig()
    assertEquals(ref.getString(ConfigKeys.LlmApiKeySecretId.path), ConfigLoader.Placeholder)

    // The placeholder is unset, not an error: alone, and in a full v1 load that never names it.
    assertEquals(LlmConfig.from(ref.resolve()), Right(LlmConfig(None)))
    val full = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal)).orFail
    assertEquals(full.rag.llm, LlmConfig(None))
    assertEquals(
      LlmConfig.from(merged(Map(ConfigKeys.LlmApiKeySecretId.envVar -> "CHANGE_ME"))),
      Right(LlmConfig(None))
    )

    // A set value is a secret name or ARN, from the environment or the file.
    val name = merged(Map(ConfigKeys.LlmApiKeySecretId.envVar -> "scholarchain/dev/llm-api-key"))
    assertEquals(LlmConfig.from(name), Right(LlmConfig(Some("scholarchain/dev/llm-api-key"))))
    assertEquals(
      RagConfig.from(name).map(_.llm.apiKeySecretId),
      Right(Some("scholarchain/dev/llm-api-key"))
    )
    val arnValue =
      "arn:aws:secretsmanager:us-east-1:111122223333:secret:scholarchain/anthropic-AbCdEf"
    val arn = merged(Map(ConfigKeys.LlmApiKeySecretId.envVar -> arnValue))
    assertEquals(LlmConfig.from(arn), Right(LlmConfig(Some(arnValue))))
    val inFile = merged(
      file = completeExternal.replace(
        "retrieval-top-k = 8",
        "retrieval-top-k = 8\n    llm.api-key-secret-id = \"scholarchain/dev/llm-from-file\""
      )
    )
    assertEquals(
      LlmConfig.from(inFile).map(_.apiKeySecretId),
      Right(Some("scholarchain/dev/llm-from-file"))
    )

    // Anything that is not a secret ID (for example a pasted key) is rejected, in the section
    // and in the whole rag contract.
    val bad = merged(Map(ConfigKeys.LlmApiKeySecretId.envVar -> "sk-ant-not a secret id"))
    assertEquals(
      invalidAt(LlmConfig.from(bad).left.getOrElse(Nil)),
      Set(ConfigKeys.LlmApiKeySecretId.path)
    )
    assertEquals(
      invalidAt(RagConfig.from(bad).left.getOrElse(Nil)),
      Set(ConfigKeys.LlmApiKeySecretId.path)
    )
    // A blank value in a file is invalid, not unset.
    val blank = merged(
      file = completeExternal.replace(
        "retrieval-top-k = 8",
        "retrieval-top-k = 8\n    llm.api-key-secret-id = \"  \""
      )
    )
    assertEquals(
      invalidAt(LlmConfig.from(blank).left.getOrElse(Nil)),
      Set(ConfigKeys.LlmApiKeySecretId.path)
    )
  }

  // ---- Phase 9: key-shaped secret IDs are refused, without echoing the value ------------

  /** Clearly fake values shaped like provider API keys. None is a real key. */
  private object FakeKeys:
    val AnthropicShaped: String =
      "sk-ant-api03-" + ("FAKE0fake1FAKE2fake3-NotARealKey4_" * 3) + "AA"
    val AnthropicUpperCase: String = "SK-ANT-API03-FAKE-NOT-A-REAL-KEY"
    val VoyageShaped: String = "pa-FAKEvoyage0Key1NotReal2Placeholder3Xy"

    /** No known prefix and no 32-character run: caught by the long-opaque-token rule alone. */
    val OpaqueToken: String = "FakeOpaque0Token1-NotReal2Key3Xyz_Placeholder4Value5"
    val HexToken: String = "0123456789abcdef" * 4
    val all: Seq[String] =
      Seq(AnthropicShaped, AnthropicUpperCase, VoyageShaped, OpaqueToken, HexToken)

  private val acceptedSecretIds: Seq[String] = Seq(
    "scholarchain/llm/anthropic",
    "scholarchain-voyage-key",
    "scholarchain-voyage-key-AbCdEf",
    "scholarchain/llm-AbCdEf",
    "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/llm-AbCdEf",
    "arn:aws:secretsmanager:us-east-2:111122223333:secret:scholarchain-voyage-key-AbCdEf",
    "scholarchain-voyage-key-not-read-by-rag-mains",
    "scholarchain/dev/embedding-api-key",
    "paper-index/llm-key",
    "skills-service/anthropic"
  )

  private def assertRefusedWithoutEcho(
      key: ConfigKey,
      value: String,
      section: Config => Either[List[ConfigError], ?]
  ): Unit =
    val c = merged(Map(key.envVar -> value))
    for (name, result) <- Seq("section" -> section(c), "rag" -> RagConfig.from(c)) do
      val errors = result.left.getOrElse(fail(s"$name: key-shaped value accepted for ${key.path}"))
      assertEquals(invalidAt(errors), Set(key.path), s"$name: ${key.path}")
      val text = errors.mkString("\n")
      assert(!text.contains(value), s"$name: error echoes the refused value for ${key.path}")
      // No distinctive fragment of the value either (the first 12 characters after any prefix).
      val fragment = value.drop(value.length / 2).take(12)
      assert(!text.contains(fragment), s"$name: error echoes part of the value for ${key.path}")
      assert(text.contains("value not shown"), text)

  test("LLM secret ID: pasted Anthropic, Voyage, and opaque keys are refused, never echoed") {
    FakeKeys.all.foreach(v =>
      assertRefusedWithoutEcho(ConfigKeys.LlmApiKeySecretId, v, c => LlmConfig.from(c))
    )
  }

  test("embedding secret ID: pasted Anthropic, Voyage, and opaque keys are refused, never echoed") {
    FakeKeys.all.foreach(v =>
      assertRefusedWithoutEcho(ConfigKeys.EmbeddingApiKeySecretId, v, c => EmbeddingConfig.from(c))
    )
  }

  test("a pasted key in the full load is refused with a message that does not contain it") {
    val env = externalEnv + (ConfigKeys.LlmApiKeySecretId.envVar -> FakeKeys.AnthropicShaped) +
      (ConfigKeys.EmbeddingApiKeySecretId.envVar -> FakeKeys.VoyageShaped)
    val errors = ConfigLoader
      .loadAll(env, files(ExternalPath -> completeExternal))
      .left
      .getOrElse(fail("pasted keys accepted"))
    assertEquals(
      invalidAt(errors),
      Set(ConfigKeys.LlmApiKeySecretId.path, ConfigKeys.EmbeddingApiKeySecretId.path)
    )
    val text = errors.mkString("\n")
    assert(!text.contains(FakeKeys.AnthropicShaped) && !text.contains(FakeKeys.VoyageShaped))
    assert(!text.contains("FAKE0fake1") && !text.contains("FAKEvoyage"), text)
  }

  test("secret names, suffixed names, ARNs, and the rag unused marker are still accepted") {
    acceptedSecretIds.foreach { id =>
      assertEquals(
        LlmConfig.from(merged(Map(ConfigKeys.LlmApiKeySecretId.envVar -> id))),
        Right(LlmConfig(Some(id))),
        id
      )
      assertEquals(
        EmbeddingConfig
          .from(merged(Map(ConfigKeys.EmbeddingApiKeySecretId.envVar -> id)))
          .map(_.apiKeySecretId),
        Right(id),
        id
      )
    }
  }

  test("AwsNames.secretIdProblem: rules, ARN name part, and a reason without the value") {
    import scholarchain.core.validation.AwsNames
    acceptedSecretIds.foreach(id => assertEquals(AwsNames.secretIdProblem(id), None, id))
    acceptedSecretIds.foreach(id => assert(AwsNames.isSecretId(id), id))
    FakeKeys.all.foreach { v =>
      assert(!AwsNames.isSecretId(v), v.take(6))
      assertEquals(AwsNames.secretIdProblem(v), Some(AwsNames.SecretIdKeyShapedRule))
    }
    // A key placed in the name part of an ARN is refused too.
    val arnWithKey = "arn:aws:secretsmanager:us-east-1:123456789012:secret:" + FakeKeys.VoyageShaped
    assertEquals(AwsNames.secretIdProblem(arnWithKey), Some(AwsNames.SecretIdKeyShapedRule))
    // Shape failures keep their own reason; neither reason echoes anything.
    assertEquals(
      AwsNames.secretIdProblem("sk-ant-not a secret id"),
      Some(AwsNames.SecretIdShapeRule)
    )
    assertEquals(AwsNames.secretIdProblem(null), Some(AwsNames.SecretIdShapeRule))
    // Boundaries of the documented rules: 31 vs 32 run; 39 vs 40 opaque token.
    assert(AwsNames.isSecretId("scholarchain/" + "a" * 31))
    assert(!AwsNames.isSecretId("scholarchain/" + "a" * 32))
    val token39 = "Abcdefgh1234567890-" + "x" * 20
    assertEquals(token39.length, 39)
    assert(AwsNames.isSecretId(token39))
    assert(!AwsNames.isSecretId(token39 + "x"))
    // The same long name with a `/` is a path-style name and accepted.
    assert(AwsNames.isSecretId("scholarchain/" + token39 + "x"))
  }

  test("S3 prefixes: shape, distinct, and not nested") {
    val bad = merged(
      Map(
        ConfigKeys.S3PrefixRaw.envVar -> "/raw",
        ConfigKeys.S3PrefixReports.envVar -> "graph/reports",
        ConfigKeys.S3PrefixLogs.envVar -> "curated"
      )
    )
    assertEquals(
      invalidAt(S3Config.from(bad).left.getOrElse(Nil)),
      Set(
        ConfigKeys.S3PrefixRaw.path,
        ConfigKeys.S3PrefixReports.path,
        ConfigKeys.S3PrefixLogs.path,
        ConfigKeys.S3PrefixCurated.path
      )
    )
    Seq("raw/", "a//b", "raw/../x", "Raw", "raw data").foreach { p =>
      assertEquals(
        invalidAt(
          S3Config.from(merged(Map(ConfigKeys.S3PrefixRaw.envVar -> p))).left.getOrElse(Nil)
        ),
        Set(ConfigKeys.S3PrefixRaw.path),
        p
      )
    }
    assert(S3Config.from(merged(Map(ConfigKeys.S3PrefixRaw.envVar -> "data/raw-v2"))).isRight)
  }

  test("DynamoDB table names: shape and distinct") {
    val m = merged(
      Map(
        ConfigKeys.DynamoDbQuerySession.envVar -> "file-run-ledger",
        ConfigKeys.DynamoDbEvidenceBundle.envVar -> "has space"
      )
    )
    assertEquals(
      invalidAt(DynamoDbTables.from(m).left.getOrElse(Nil)),
      Set(
        ConfigKeys.DynamoDbQuerySession.path,
        ConfigKeys.DynamoDbRunLedger.path,
        ConfigKeys.DynamoDbEvidenceBundle.path
      )
    )
  }

  test("Neptune: read-only by default; the loader mode requires role ARN and load source") {
    val ro = NeptuneConfig.from(merged()).orFail
    assert(ro.readOnly)
    assertEquals(ro.bulkLoad, None)
    val writer = merged(Map(ConfigKeys.NeptuneReadOnly.envVar -> "false"))
    assertEquals(
      NeptuneConfig.from(writer).left.map(_.toSet),
      Left(
        Set(
          ConfigError.UnresolvedPlaceholder(ConfigKeys.NeptuneBulkLoadRoleArn.path),
          ConfigError.UnresolvedPlaceholder(ConfigKeys.NeptuneLoadSourceUri.path)
        )
      )
    )
    val loader = merged(
      Map(
        ConfigKeys.NeptuneReadOnly.envVar -> "false",
        ConfigKeys.NeptuneBulkLoadRoleArn.envVar ->
          "arn:aws:iam::111122223333:role/scholarchain-neptune-load",
        ConfigKeys.NeptuneLoadSourceUri.envVar -> "s3://example-bucket/graph/neptune/"
      )
    )
    assertEquals(
      NeptuneConfig.from(loader).map(_.bulkLoad),
      Right(
        Some(
          NeptuneBulkLoadConfig(
            "arn:aws:iam::111122223333:role/scholarchain-neptune-load",
            "s3://example-bucket/graph/neptune/"
          )
        )
      )
    )
    val badLoader = merged(
      Map(
        ConfigKeys.NeptuneReadOnly.envVar -> "false",
        ConfigKeys.NeptuneBulkLoadRoleArn.envVar -> "scholarchain-neptune-load",
        ConfigKeys.NeptuneLoadSourceUri.envVar -> "https://example.com/x"
      )
    )
    assertEquals(
      invalidAt(NeptuneConfig.from(badLoader).left.getOrElse(Nil)),
      Set(ConfigKeys.NeptuneBulkLoadRoleArn.path, ConfigKeys.NeptuneLoadSourceUri.path)
    )
  }

  test("Neptune endpoint and port rules") {
    val m = merged(
      Map(
        ConfigKeys.NeptuneEndpoint.envVar -> "https://neptune.example.internal",
        ConfigKeys.NeptunePort.envVar -> "70000"
      )
    )
    assertEquals(
      invalidAt(NeptuneConfig.from(m).left.getOrElse(Nil)),
      Set(ConfigKeys.NeptuneEndpoint.path, ConfigKeys.NeptunePort.path)
    )
  }

  test("every new key has a SCHOLARCHAIN_ environment variable that overrides it") {
    val c = ConfigLoader
      .loadAll(
        externalEnv ++ Map(
          ConfigKeys.EmbeddingModelId.envVar -> "voyage-4",
          ConfigKeys.NeptuneIamAuth.envVar -> "false",
          ConfigKeys.S3PrefixSemanticContext.envVar -> "semantic"
        ),
        files(ExternalPath -> completeExternal)
      )
      .orFail
    assertEquals(c.rag.embedding.modelId, "voyage-4")
    assertEquals(c.storage.neptune.iamAuth, false)
    assertEquals(c.storage.s3.prefixes.semanticContext, "semantic")
  }

  // ---- removed keys (review finding m12) -----------------------------------------------

  private val removedKeyExamples: Map[String, String] = Map(
    "scholarchain.storage.raw-bucket" -> "\"old-raw\"",
    "scholarchain.storage.curated-bucket" -> "\"old-curated\"",
    "scholarchain.storage.neptune-endpoint" -> "\"neptune.example.internal\"",
    "scholarchain.storage.dynamodb-table" -> "\"old-table\"",
    "scholarchain.storage.vector-bucket" -> "\"old-vectors\"",
    "scholarchain.storage.vector-index" -> "\"old-index\"",
    "scholarchain.rag.embedding-model-id" -> "\"emb-model\""
  )

  test("every removed key is listed with a replacement that is a declared key") {
    assertEquals(ConfigLoader.RemovedKeys.keySet, removedKeyExamples.keySet)
    val declared = ConfigKeys.all.map(_.path).toSet
    ConfigLoader.RemovedKeys.foreach { (old, replacement) =>
      assert(!declared.contains(old), s"$old is removed but still declared")
      assert(!ConfigLoader.referenceConfig().hasPath(old), old)
      val named = "scholarchain\\.[a-z0-9.-]+".r.findAllIn(replacement).toSeq
      assert(named.nonEmpty, replacement)
      named.foreach { p =>
        assert(
          declared.exists(d => d == p || d.startsWith(p.stripSuffix(".") + ".")),
          s"$old -> $p"
        )
      }
    }
  }

  test("a v1 file that still sets a removed key is rejected, naming the replacement") {
    removedKeyExamples.foreach { (old, value) =>
      val file = completeExternal + s"\n$old = $value\n"
      assertEquals(
        load(externalEnv, files(ExternalPath -> file)),
        Left(List(ConfigError.RemovedKey(ExternalPath, old, ConfigLoader.RemovedKeys(old)))),
        old
      )
    }
    assertEquals(
      ConfigLoader.RemovedKeys("scholarchain.rag.embedding-model-id"),
      "scholarchain.rag.embedding.model-id"
    )
  }

  test("every removed key in one file is reported, in a stable order; null counts as set") {
    val file = completeExternal +
      "\nscholarchain.storage.vector-index = null\nscholarchain.storage.raw-bucket = \"x\"\n"
    assertEquals(
      load(externalEnv, files(ExternalPath -> file)),
      Left(
        List(
          ConfigError.RemovedKey(
            ExternalPath,
            "scholarchain.storage.raw-bucket",
            ConfigLoader.RemovedKeys("scholarchain.storage.raw-bucket")
          ),
          ConfigError.RemovedKey(
            ExternalPath,
            "scholarchain.storage.vector-index",
            ConfigLoader.RemovedKeys("scholarchain.storage.vector-index")
          )
        )
      )
    )
  }

  test("a v1 file without removed keys still loads (config-version is not bumped)") {
    assertEquals(ConfigLoader.SupportedConfigVersions, Set(1))
    assert(load(externalEnv, files(ExternalPath -> completeExternal)).isRight)
  }

  test("a set environment variable of a removed key is rejected; a blank one is ignored") {
    ConfigLoader.RemovedEnvVars.foreach { (name, replacement) =>
      assertEquals(
        load(externalEnv + (name -> "value"), files(ExternalPath -> completeExternal)),
        Left(List(ConfigError.RemovedKey("environment variables", name, replacement))),
        name
      )
      assert(load(externalEnv + (name -> "  "), files(ExternalPath -> completeExternal)).isRight)
    }
    val declaredEnv = ConfigKeys.all.map(_.envVar).toSet
    assertEquals(ConfigLoader.RemovedEnvVars.keySet.intersect(declaredEnv), Set.empty[String])
    // The two old variables that replacement keys reuse are still honoured.
    assert(declaredEnv.contains("SCHOLARCHAIN_NEPTUNE_ENDPOINT"))
    assert(declaredEnv.contains("SCHOLARCHAIN_EMBEDDING_MODEL_ID"))
  }

  // ---- rag.chunking (Phase 8) -----------------------------------------------------------

  private def chunking(env: Map[String, String] = Map.empty, file: String = completeExternal) =
    ChunkingConfig.from(merged(env, file))

  private def chunkEnv(max: String, overlap: String): Map[String, String] = Map(
    ConfigKeys.ChunkingMaxTokens.envVar -> max,
    ConfigKeys.ChunkingOverlapTokens.envVar -> overlap
  )

  test("rag.chunking keys, types, and environment variables are declared") {
    assertEquals(
      ConfigKeys.ChunkingMaxTokens,
      ConfigKey(
        "scholarchain.rag.chunking.max-tokens",
        ConfigKeyType.Integer,
        "SCHOLARCHAIN_RAG_CHUNKING_MAX_TOKENS"
      )
    )
    assertEquals(
      ConfigKeys.ChunkingOverlapTokens,
      ConfigKey(
        "scholarchain.rag.chunking.overlap-tokens",
        ConfigKeyType.Integer,
        "SCHOLARCHAIN_RAG_CHUNKING_OVERLAP_TOKENS"
      )
    )
    assert(ConfigKeys.all.contains(ConfigKeys.ChunkingMaxTokens))
    assert(ConfigKeys.all.contains(ConfigKeys.ChunkingOverlapTokens))
  }

  test("rag.chunking defaults to 512 / 64 and loads from reference.conf alone") {
    assertEquals(ChunkingConfig.DefaultMaxTokens, 512)
    assertEquals(ChunkingConfig.DefaultOverlapTokens, 64)
    assertEquals(ChunkingConfig.MaxMaxTokens, 8000)
    val ref = load(Map.empty, noFiles).orFail
    assertEquals(ChunkingConfig.from(ref), Right(ChunkingConfig(512, 64)))
    val c = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal)).orFail
    assertEquals(c.rag.chunking, ChunkingConfig(512, 64))
  }

  test("rag.chunking can be overridden by the external file and the environment") {
    val fromFile = completeExternal.replace(
      "retrieval-top-k = 8",
      "retrieval-top-k = 8\n    chunking { max-tokens = 1024, overlap-tokens = 128 }"
    )
    assertEquals(chunking(file = fromFile), Right(ChunkingConfig(1024, 128)))
    val c = ConfigLoader
      .loadAll(externalEnv ++ chunkEnv("256", "0"), files(ExternalPath -> fromFile))
      .orFail
    assertEquals(c.rag.chunking, ChunkingConfig(256, 0))
    // Boundaries are accepted.
    assertEquals(chunking(chunkEnv("8000", "7999")), Right(ChunkingConfig(8000, 7999)))
    assertEquals(chunking(chunkEnv("1", "0")), Right(ChunkingConfig(1, 0)))
  }

  test("rag.chunking max-tokens must be in [1, 8000]") {
    Seq("0", "-1", "8001").foreach { bad =>
      assertEquals(
        chunking(chunkEnv(bad, "0")).left.map(invalidAt),
        Left(Set(ConfigKeys.ChunkingMaxTokens.path)),
        bad
      )
    }
  }

  test("rag.chunking overlap-tokens must be >= 0") {
    assertEquals(
      chunking(chunkEnv("512", "-1")),
      Left(List(ConfigError.InvalidValue(ConfigKeys.ChunkingOverlapTokens.path, "must be >= 0")))
    )
  }

  test("rag.chunking overlap-tokens must be less than max-tokens") {
    Seq(("512", "512"), ("512", "600"), ("1", "1")).foreach { (max, overlap) =>
      assertEquals(
        chunking(chunkEnv(max, overlap)).left.map(invalidAt),
        Left(Set(ConfigKeys.ChunkingOverlapTokens.path)),
        s"$max/$overlap"
      )
    }
    // Lowering only max-tokens below the default overlap is rejected too.
    assertEquals(
      chunking(Map(ConfigKeys.ChunkingMaxTokens.envVar -> "64")).left.map(invalidAt),
      Left(Set(ConfigKeys.ChunkingOverlapTokens.path))
    )
  }

  test("rag.chunking wrong types are typed errors and fail the rag section") {
    assertEquals(
      chunking(chunkEnv("big", "64")),
      Left(List(ConfigError.WrongType(ConfigKeys.ChunkingMaxTokens.path, "integer")))
    )
    assertEquals(
      chunking(chunkEnv("512", "some")),
      Left(List(ConfigError.WrongType(ConfigKeys.ChunkingOverlapTokens.path, "integer")))
    )
    assertEquals(
      RagConfig.from(merged(chunkEnv("512", "512"))).left.map(invalidAt),
      Left(Set(ConfigKeys.ChunkingOverlapTokens.path))
    )
  }

  // ---- OpenSearch endpoint shape (review finding m12) ------------------------------------

  test("an enabled OpenSearch endpoint must be a host name") {
    val on = Map(ConfigKeys.OpenSearchEnabled.envVar -> "true")
    Seq("https://search.example.internal", "search.example.internal:443", "Search.Example", "a b")
      .foreach { bad =>
        assertEquals(
          OpenSearchConfig
            .from(merged(on + (ConfigKeys.OpenSearchEndpoint.envVar -> bad)))
            .left
            .map(invalidAt),
          Left(Set(ConfigKeys.OpenSearchEndpoint.path)),
          bad
        )
      }
    assertEquals(
      OpenSearchConfig.from(
        merged(on + (ConfigKeys.OpenSearchEndpoint.envVar -> "search-dev.example.internal"))
      ),
      Right(OpenSearchConfig(enabled = true, Some("search-dev.example.internal")))
    )
    // Disabled: the endpoint is neither read nor checked, so a malformed value is harmless.
    assertEquals(
      OpenSearchConfig.from(merged(Map(ConfigKeys.OpenSearchEndpoint.envVar -> "https://x"))),
      Right(OpenSearchConfig(enabled = false, None))
    )
  }

  // ---- storage.request-path (Phase 9) ---------------------------------------------------

  private def requestPath(env: Map[String, String] = Map.empty, file: String = completeExternal) =
    RequestPathConfig.from(merged(env, file))

  private def rpEnv(pairs: (ConfigKey, String)*): Map[String, String] =
    pairs.map((k, v) => k.envVar -> v).toMap

  test("storage.request-path keys, types, and environment variables are declared") {
    import ConfigKeys.*
    val expected = Seq(
      RequestPathConnectTimeout -> ("connect-timeout", ConfigKeyType.Duration, "CONNECT_TIMEOUT"),
      RequestPathSocketTimeout -> ("socket-timeout", ConfigKeyType.Duration, "SOCKET_TIMEOUT"),
      RequestPathAttemptTimeout -> ("attempt-timeout", ConfigKeyType.Duration, "ATTEMPT_TIMEOUT"),
      RequestPathCallTimeout -> ("call-timeout", ConfigKeyType.Duration, "CALL_TIMEOUT"),
      RequestPathMaxAttempts -> ("max-attempts", ConfigKeyType.Integer, "MAX_ATTEMPTS"),
      RequestPathTotalBudget -> ("total-budget", ConfigKeyType.Duration, "TOTAL_BUDGET")
    )
    expected.foreach { case (key, (leaf, t, env)) =>
      assertEquals(
        key,
        ConfigKey(
          s"scholarchain.storage.request-path.$leaf",
          t,
          s"SCHOLARCHAIN_STORAGE_REQUEST_PATH_$env"
        )
      )
      assert(ConfigKeys.all.contains(key), key.path)
    }
    assertEquals(RequestPathKeys, expected.map(_._1))
  }

  test("storage.request-path defaults load from reference.conf alone and in the full load") {
    import scala.concurrent.duration.DurationInt
    val expected = RequestPathConfig(3.seconds, 10.seconds, 10.seconds, 10.seconds, 2, 15.seconds)
    assertEquals(RequestPathConfig.Default, expected)
    assertEquals(RequestPathConfig.from(load(Map.empty, noFiles).orFail), Right(expected))
    val c = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal)).orFail
    assertEquals(c.storage.requestPath, expected)
    assertEquals(RequestPathConfig.MaxMaxAttempts, 5)
  }

  test("storage.request-path overrides load from the environment and the external file") {
    import scala.concurrent.duration.DurationInt
    import ConfigKeys.*
    val env = rpEnv(
      RequestPathConnectTimeout -> "500ms",
      RequestPathSocketTimeout -> "2s",
      RequestPathAttemptTimeout -> "4s",
      RequestPathCallTimeout -> "8s",
      RequestPathMaxAttempts -> "5",
      RequestPathTotalBudget -> "18s"
    )
    assertEquals(
      requestPath(env),
      Right(RequestPathConfig(500.millis, 2.seconds, 4.seconds, 8.seconds, 5, 18.seconds))
    )
    val fromFile = completeExternal.replace(
      "s3-vectors.bucket = \"file-vector-bucket\"",
      "s3-vectors.bucket = \"file-vector-bucket\"\n    request-path { call-timeout = 12s, " +
        "max-attempts = 1, total-budget = \"1 minute\" }"
    )
    assertNotEquals(fromFile, completeExternal)
    assertEquals(
      requestPath(file = fromFile),
      Right(RequestPathConfig(3.seconds, 10.seconds, 10.seconds, 12.seconds, 1, 1.minute))
    )
    // The environment wins over the file.
    assertEquals(
      requestPath(rpEnv(RequestPathMaxAttempts -> "3"), fromFile).map(_.maxAttempts),
      Right(3)
    )
  }

  test("storage.request-path: non-positive durations and max-attempts outside [1, 5] are refused") {
    import ConfigKeys.*
    Seq(
      RequestPathConnectTimeout,
      RequestPathSocketTimeout,
      RequestPathAttemptTimeout,
      RequestPathCallTimeout,
      RequestPathTotalBudget
    ).foreach { key =>
      for bad <- Seq("0s", "-1s", "0") do
        assertEquals(
          requestPath(rpEnv(key -> bad)).left.map(invalidAt),
          Left(Set(key.path)),
          s"${key.path} = $bad"
        )
    }
    for bad <- Seq("0", "6", "-1") do
      assertEquals(
        requestPath(rpEnv(RequestPathMaxAttempts -> bad)).left.map(invalidAt),
        Left(Set(RequestPathMaxAttempts.path)),
        bad
      )
    for ok <- Seq("1", "5") do assert(requestPath(rpEnv(RequestPathMaxAttempts -> ok)).isRight)
  }

  test("storage.request-path: connect <= attempt <= call <= total-budget, reported on the larger") {
    import ConfigKeys.*
    val cases = Seq(
      rpEnv(RequestPathConnectTimeout -> "11s") -> RequestPathAttemptTimeout,
      rpEnv(RequestPathAttemptTimeout -> "11s") -> RequestPathCallTimeout,
      rpEnv(RequestPathCallTimeout -> "16s") -> RequestPathTotalBudget,
      rpEnv(RequestPathTotalBudget -> "9s") -> RequestPathTotalBudget
    )
    cases.foreach { (env, key) =>
      val errors = requestPath(env).left.getOrElse(fail(s"accepted: $env"))
      assertEquals(invalidAt(errors), Set(key.path), env.toString)
    }
    // Equal bounds are allowed.
    assert(
      requestPath(
        rpEnv(
          RequestPathConnectTimeout -> "5s",
          RequestPathAttemptTimeout -> "5s",
          RequestPathCallTimeout -> "5s",
          RequestPathTotalBudget -> "5s"
        )
      ).isRight
    )
    // A bad value is reported once, at its own key, not again as an ordering error.
    assertEquals(
      requestPath(rpEnv(RequestPathAttemptTimeout -> "0s")).left.map(invalidAt),
      Left(Set(RequestPathAttemptTimeout.path))
    )
    // The whole storage contract carries the error.
    assertEquals(
      StorageConfig.from(merged(rpEnv(RequestPathCallTimeout -> "16s"))).left.map(invalidAt),
      Left(Set(RequestPathTotalBudget.path))
    )
  }

  test("storage.request-path: wrong types are typed errors, and no error text contains a value") {
    import ConfigKeys.*
    assertEquals(
      requestPath(rpEnv(RequestPathConnectTimeout -> "soon-ish-42")),
      Left(List(ConfigError.WrongType(RequestPathConnectTimeout.path, "duration")))
    )
    assertEquals(
      requestPath(rpEnv(RequestPathMaxAttempts -> "twice")),
      Left(List(ConfigError.WrongType(RequestPathMaxAttempts.path, "integer")))
    )
    // The config library saturates this instead of failing; the upper bound refuses it.
    assertEquals(
      requestPath(rpEnv(RequestPathTotalBudget -> "999999999999 days")).left.map(invalidAt),
      Left(Set(RequestPathTotalBudget.path))
    )
    assertEquals(
      requestPath(rpEnv(RequestPathTotalBudget -> "11 minutes")).left.map(invalidAt),
      Left(Set(RequestPathTotalBudget.path))
    )
    assert(requestPath(rpEnv(RequestPathTotalBudget -> "10 minutes")).isRight)
    // An out-of-range value is reported once, at its own key, not again as an ordering error.
    assertEquals(
      requestPath(rpEnv(RequestPathAttemptTimeout -> "11 minutes")).left.map(invalidAt),
      Left(Set(RequestPathAttemptTimeout.path))
    )
    assertEquals(
      RequestPathConfig.MaxDuration,
      scala.concurrent.duration.FiniteDuration(10, "minutes")
    )
    val env = rpEnv(
      RequestPathConnectTimeout -> "7331ms",
      RequestPathAttemptTimeout -> "4242s",
      RequestPathSocketTimeout -> "soon-ish-42",
      RequestPathMaxAttempts -> "97"
    )
    val text = requestPath(env).left.getOrElse(fail("accepted")).mkString("\n")
    Seq("7331", "4242", "soon-ish-42", "97").foreach(v =>
      assert(!text.contains(v), s"error echoes $v: $text")
    )
  }

  // ---- services (Phase 10) --------------------------------------------------------------

  private val svcRequired: Map[String, String] = Map(
    ConfigKeys.ServicesApiKeySecretId.envVar -> "scholarchain/dev/service-api-key",
    ConfigKeys.ServicesSnapshotManifestUri.envVar ->
      "s3://file-runtime-bucket/graph/run-1/snapshot-manifest.json"
  )

  private def services(env: Map[String, String] = Map.empty, file: String = completeExternal) =
    ServicesConfig.from(merged(svcRequired ++ env, file))

  private def svcEnv(pairs: (ConfigKey, String)*): Map[String, String] =
    pairs.map((k, v) => k.envVar -> v).toMap

  private def svcInvalid(pairs: (ConfigKey, String)*): Set[String] =
    services(svcEnv(pairs*)).left.map(invalidAt).left.getOrElse(fail(s"accepted: $pairs"))

  test("services keys, types, and environment variables are declared") {
    import ConfigKeys.*
    import ConfigKeyType.*
    val expected = Seq(
      ServicesHttpHost -> ("http.host", Text, "HTTP_HOST"),
      ServicesHttpPort -> ("http.port", Integer, "HTTP_PORT"),
      ServicesHttpMaxRequestBodyBytes ->
        ("http.max-request-body-bytes", Integer, "HTTP_MAX_REQUEST_BODY_BYTES"),
      ServicesApiKeySecretId -> ("api-key-secret-id", Text, "API_KEY_SECRET_ID"),
      ServicesSnapshotManifestUri ->
        ("collaboration-snapshot.manifest-uri", Text, "SNAPSHOT_MANIFEST_URI"),
      ServicesQuerySyncWindow -> ("query.sync-window", Duration, "QUERY_SYNC_WINDOW"),
      ServicesQueryRequestTimeout -> ("query.request-timeout", Duration, "QUERY_REQUEST_TIMEOUT"),
      ServicesGraphMaxDepth -> ("graph.max-depth", Integer, "GRAPH_MAX_DEPTH"),
      ServicesGraphDefaultPageSize ->
        ("graph.default-page-size", Integer, "GRAPH_DEFAULT_PAGE_SIZE"),
      ServicesGraphMaxPageSize -> ("graph.max-page-size", Integer, "GRAPH_MAX_PAGE_SIZE"),
      ServicesGraphEdgeTypes -> ("graph.edge-types", TextList, "GRAPH_EDGE_TYPES"),
      ServicesGraphCallTimeout -> ("graph.call-timeout", Duration, "GRAPH_CALL_TIMEOUT"),
      ServicesCircuitBreakerFailureThreshold ->
        ("circuit-breaker.failure-threshold", Integer, "CIRCUIT_BREAKER_FAILURE_THRESHOLD"),
      ServicesCircuitBreakerOpenDuration ->
        ("circuit-breaker.open-duration", Duration, "CIRCUIT_BREAKER_OPEN_DURATION"),
      ServicesRetryMaxAttempts -> ("retry.max-attempts", Integer, "RETRY_MAX_ATTEMPTS"),
      ServicesIdempotencyRecordTtl ->
        ("idempotency.record-ttl", Duration, "IDEMPOTENCY_RECORD_TTL"),
      ServicesJobsMaxConcurrent -> ("jobs.max-concurrent", Integer, "JOBS_MAX_CONCURRENT"),
      ServicesJobsQueueCapacity -> ("jobs.queue-capacity", Integer, "JOBS_QUEUE_CAPACITY"),
      ServicesExposeDatasetExcerpts ->
        ("expose-dataset-excerpts", Flag, "EXPOSE_DATASET_EXCERPTS"),
      ServicesMetricsEnabled -> ("metrics-enabled", Flag, "METRICS_ENABLED")
    )
    expected.foreach { case (key, (leaf, t, env)) =>
      assertEquals(
        key,
        ConfigKey(s"scholarchain.services.$leaf", t, s"SCHOLARCHAIN_SERVICES_$env")
      )
      assert(ConfigKeys.all.contains(key), key.path)
    }
    assertEquals(ServicesKeys, expected.map(_._1))
  }

  test("services: reference.conf alone leaves exactly the secret ID and manifest unresolved") {
    assertEquals(
      ServicesConfig.from(load(Map.empty, noFiles).orFail),
      Left(
        List(
          ConfigError.UnresolvedPlaceholder(ConfigKeys.ServicesApiKeySecretId.path),
          ConfigError.UnresolvedPlaceholder(ConfigKeys.ServicesSnapshotManifestUri.path)
        )
      )
    )
    // The services placeholders do not block the full contract.
    assert(ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal)).isRight)
  }

  test("services defaults load once the two required values are set") {
    import scala.concurrent.duration.DurationInt
    val c = services().orFail
    assertEquals(c.host, "127.0.0.1")
    assertEquals(c.port, 8080)
    assertEquals(c.maxRequestBodyBytes, 16384)
    assertEquals(c.apiKeySecretId, "scholarchain/dev/service-api-key")
    assertEquals(
      c.snapshotManifest,
      SnapshotManifestLocation.S3("file-runtime-bucket", "graph/run-1/snapshot-manifest.json")
    )
    assertEquals(c.syncWindow, 5.seconds)
    assertEquals(c.requestTimeout, 75.seconds)
    assertEquals(
      c.graph,
      GraphExplorationConfig(
        2,
        25,
        100,
        List(
          scholarchain.core.model.EdgeType.CoauthoredWith,
          scholarchain.core.model.EdgeType.Authored,
          scholarchain.core.model.EdgeType.AffiliatedWith
        ),
        10.seconds
      )
    )
    assertEquals(c.circuitBreaker, CircuitBreakerConfig(5, 30.seconds))
    assertEquals(c.retryMaxAttempts, 2)
    assertEquals(c.idempotencyRecordTtl, 24.hours)
    assertEquals(c.jobs, JobExecutorConfig(4, 32))
    assertEquals(c.exposeDatasetExcerpts, false)
    assertEquals(c.metricsEnabled, true)
  }

  test("services overrides load from the external file and the environment, env winning") {
    import scala.concurrent.duration.DurationInt
    val fromFile = completeExternal.stripSuffix("}") +
      """  services {
        |    http { host = "0.0.0.0", port = 9090 }
        |    query.request-timeout = 90s
        |    graph.edge-types = ["CITES", "AUTHORED"]
        |    expose-dataset-excerpts = true
        |  }
        |}""".stripMargin
    val c = services(file = fromFile).orFail
    assertEquals((c.host, c.port, c.requestTimeout), ("0.0.0.0", 9090, 90.seconds))
    assertEquals(
      c.graph.edgeTypes,
      List(scholarchain.core.model.EdgeType.Cites, scholarchain.core.model.EdgeType.Authored)
    )
    assertEquals(c.exposeDatasetExcerpts, true)
    val e = services(
      svcEnv(
        ConfigKeys.ServicesHttpPort -> "8443",
        ConfigKeys.ServicesGraphEdgeTypes -> " HAS_TOPIC , PUBLISHED_IN,",
        ConfigKeys.ServicesExposeDatasetExcerpts -> "false",
        ConfigKeys.ServicesMetricsEnabled -> "false"
      ),
      fromFile
    ).orFail
    assertEquals(e.port, 8443)
    assertEquals(
      e.graph.edgeTypes,
      List(scholarchain.core.model.EdgeType.HasTopic, scholarchain.core.model.EdgeType.PublishedIn)
    )
    assertEquals((e.exposeDatasetExcerpts, e.metricsEnabled), (false, false))
  }

  test("services: the workflow worst case is 65 s for the default request path") {
    import scala.concurrent.duration.DurationInt
    assertEquals(ServicesConfig.workflowWorstCase(RequestPathConfig.Default), 65.seconds)
    assertEquals(ServicesConfig.WorkflowStageBudget, 20.seconds)
    assertEquals(ServicesConfig.WorkflowPostDeadlineAllowance, 1.second)
    // B = 30 s: requested (20 + 30 + 30 + 30) dominates.
    val rp30 = RequestPathConfig.Default.copy(totalBudget = 30.seconds)
    assertEquals(ServicesConfig.workflowWorstCase(rp30), 110.seconds)
    // B = 500 ms < C: derived (20 + 1 + 1 + 0.5) dominates.
    val rpSmall = RequestPathConfig(
      100.millis,
      500.millis,
      500.millis,
      500.millis,
      1,
      500.millis
    )
    assertEquals(ServicesConfig.workflowWorstCase(rpSmall), 22500.millis)
  }

  test("services: request-timeout must exceed the workflow worst case of the loaded request path") {
    import ConfigKeys.*
    assertEquals(
      svcInvalid(ServicesQueryRequestTimeout -> "65s"),
      Set(ServicesQueryRequestTimeout.path)
    )
    assertEquals(
      svcInvalid(ServicesQueryRequestTimeout -> "60s"),
      Set(ServicesQueryRequestTimeout.path)
    )
    assert(services(svcEnv(ServicesQueryRequestTimeout -> "65001ms")).isRight)
    // A larger loaded total-budget raises the worst case to 110 s, so the 75 s default fails.
    assertEquals(
      svcInvalid(RequestPathTotalBudget -> "30s"),
      Set(ServicesQueryRequestTimeout.path)
    )
    assert(
      services(
        svcEnv(RequestPathTotalBudget -> "30s", ServicesQueryRequestTimeout -> "111s")
      ).isRight
    )
    // An invalid request path is reported by its own section, not again here.
    assert(services(svcEnv(RequestPathTotalBudget -> "0s")).isRight)
    // Upper bound and positivity.
    assertEquals(
      svcInvalid(ServicesQueryRequestTimeout -> "11 minutes"),
      Set(ServicesQueryRequestTimeout.path)
    )
    assertEquals(
      svcInvalid(ServicesQueryRequestTimeout -> "0s"),
      Set(ServicesQueryRequestTimeout.path)
    )
  }

  test("services: 0 < sync-window < request-timeout, reported on sync-window") {
    import ConfigKeys.*
    Seq("75s", "80s", "0s", "-1s").foreach { v =>
      assertEquals(svcInvalid(ServicesQuerySyncWindow -> v), Set(ServicesQuerySyncWindow.path), v)
    }
    assert(services(svcEnv(ServicesQuerySyncWindow -> "74999ms")).isRight)
    assert(services(svcEnv(ServicesQuerySyncWindow -> "1ms")).isRight)
  }

  test("services: port in [1, 65535], body bytes in [1, 1 MiB], typed errors") {
    import ConfigKeys.*
    Seq("0", "-1", "65536").foreach(v =>
      assertEquals(svcInvalid(ServicesHttpPort -> v), Set(ServicesHttpPort.path), v)
    )
    Seq("1", "65535").foreach(v => assert(services(svcEnv(ServicesHttpPort -> v)).isRight, v))
    assertEquals(
      services(svcEnv(ServicesHttpPort -> "http")),
      Left(List(ConfigError.WrongType(ServicesHttpPort.path, "integer")))
    )
    Seq("0", "1048577").foreach(v =>
      assertEquals(
        svcInvalid(ServicesHttpMaxRequestBodyBytes -> v),
        Set(ServicesHttpMaxRequestBodyBytes.path),
        v
      )
    )
    assert(services(svcEnv(ServicesHttpMaxRequestBodyBytes -> "1048576")).isRight)
  }

  test("services: bind host is a host name, IPv4, or IPv6 literal") {
    import ConfigKeys.*
    Seq("0.0.0.0", "127.0.0.1", "localhost", "api.example.internal", "::", "::1").foreach(v =>
      assert(services(svcEnv(ServicesHttpHost -> v)).isRight, v)
    )
    Seq("256.0.0.1", "1.2.3", "http://x", "Host", "a b", "x:8080", "[::1]").foreach(v =>
      assertEquals(svcInvalid(ServicesHttpHost -> v), Set(ServicesHttpHost.path), v)
    )
  }

  test("services: api-key-secret-id is a Secrets Manager ID, never a pasted key, never echoed") {
    import ConfigKeys.*
    acceptedSecretIds.foreach(id =>
      assertEquals(services(svcEnv(ServicesApiKeySecretId -> id)).map(_.apiKeySecretId), Right(id))
    )
    FakeKeys.all.foreach { v =>
      val errors = services(svcEnv(ServicesApiKeySecretId -> v)).left.getOrElse(fail("accepted"))
      assertEquals(invalidAt(errors), Set(ServicesApiKeySecretId.path))
      val text = errors.mkString("\n")
      assert(!text.contains(v) && !text.contains(v.drop(v.length / 2).take(12)), text)
    }
  }

  test("services: snapshot manifest location is s3://bucket/key or an absolute path") {
    import ConfigKeys.*
    import SnapshotManifestLocation.*
    def loc(v: String) = services(svcEnv(ServicesSnapshotManifestUri -> v)).map(_.snapshotManifest)
    assertEquals(
      loc("s3://my-bucket/graph/snapshot-manifest.json"),
      Right(S3("my-bucket", "graph/snapshot-manifest.json"))
    )
    assertEquals(
      loc("/var/scholarchain/run-1/snapshot-manifest.json"),
      Right(LocalFile("/var/scholarchain/run-1/snapshot-manifest.json"))
    )
    assertEquals(S3("b-1", "k/m.json").uri, "s3://b-1/k/m.json")
    Seq(
      "s3://my-bucket",
      "s3://my-bucket/",
      "s3://my-bucket/a//b.json",
      "s3://my-bucket/a/../b.json",
      "s3://my-bucket/dir/",
      "s3://My_Bucket/a.json",
      "s3a://my-bucket/a.json",
      "https://example.com/a.json",
      "relative/snapshot-manifest.json",
      "./snapshot-manifest.json",
      "/var/../etc/passwd",
      "/var/dir/",
      "/var/a b.json"
    ).foreach { v =>
      val errors =
        services(svcEnv(ServicesSnapshotManifestUri -> v)).left.getOrElse(fail(s"accepted $v"))
      assertEquals(invalidAt(errors), Set(ServicesSnapshotManifestUri.path), v)
      assert(!errors.mkString("\n").contains(v), s"error echoes $v")
    }
  }

  test("services: graph depth, page sizes, and call timeout bounds") {
    import ConfigKeys.*
    Seq("0", "4").foreach(v =>
      assertEquals(svcInvalid(ServicesGraphMaxDepth -> v), Set(ServicesGraphMaxDepth.path), v)
    )
    Seq("1", "3").foreach(v => assert(services(svcEnv(ServicesGraphMaxDepth -> v)).isRight, v))
    Seq("0", "501").foreach(v =>
      assertEquals(svcInvalid(ServicesGraphMaxPageSize -> v), Set(ServicesGraphMaxPageSize.path), v)
    )
    assert(services(svcEnv(ServicesGraphMaxPageSize -> "500")).isRight)
    // A default above the max is reported on the default only.
    assertEquals(
      svcInvalid(ServicesGraphDefaultPageSize -> "101"),
      Set(ServicesGraphDefaultPageSize.path)
    )
    assertEquals(
      svcInvalid(ServicesGraphDefaultPageSize -> "0"),
      Set(ServicesGraphDefaultPageSize.path)
    )
    assert(services(svcEnv(ServicesGraphDefaultPageSize -> "100")).isRight)
    // An invalid max is reported once, at its own key.
    assertEquals(
      svcInvalid(ServicesGraphMaxPageSize -> "0", ServicesGraphDefaultPageSize -> "25"),
      Set(ServicesGraphMaxPageSize.path)
    )
    Seq("75s", "80s", "0s").foreach(v =>
      assertEquals(svcInvalid(ServicesGraphCallTimeout -> v), Set(ServicesGraphCallTimeout.path), v)
    )
  }

  test("services: graph edge types are known, distinct, and non-empty") {
    import ConfigKeys.*
    Seq(",", "AUTHORED,NOT_AN_EDGE", "AUTHORED,AUTHORED", "authored").foreach(v =>
      assertEquals(svcInvalid(ServicesGraphEdgeTypes -> v), Set(ServicesGraphEdgeTypes.path), v)
    )
    val all = scholarchain.core.model.EdgeType.wireNames.mkString(",")
    assertEquals(
      services(svcEnv(ServicesGraphEdgeTypes -> all)).map(_.graph.edgeTypes),
      Right(scholarchain.core.model.EdgeType.all.toList)
    )
    // A scalar in a file is a wrong type, not a one-item list.
    val scalar = completeExternal.stripSuffix("}") + "  services.graph.edge-types = \"CITES\"\n}"
    assertEquals(
      services(file = scalar),
      Left(List(ConfigError.WrongType(ServicesGraphEdgeTypes.path, "list of strings")))
    )
    val empty = completeExternal.stripSuffix("}") + "  services.graph.edge-types = []\n}"
    assertEquals(
      services(file = empty).left.map(invalidAt),
      Left(Set(ServicesGraphEdgeTypes.path))
    )
  }

  test("services: circuit breaker, retry, idempotency TTL, and job executor bounds") {
    import ConfigKeys.*
    val cases = Seq(
      ServicesCircuitBreakerFailureThreshold -> Seq("0", "101"),
      ServicesCircuitBreakerOpenDuration -> Seq("0s", "11 minutes"),
      ServicesRetryMaxAttempts -> Seq("0", "4"),
      ServicesIdempotencyRecordTtl -> Seq("0s", "75s", "60s", "8d"),
      ServicesJobsMaxConcurrent -> Seq("0", "65"),
      ServicesJobsQueueCapacity -> Seq("0", "10001")
    )
    cases.foreach { (key, bads) =>
      bads.foreach(v => assertEquals(svcInvalid(key -> v), Set(key.path), s"${key.path} = $v"))
    }
    val oks = Seq(
      ServicesCircuitBreakerFailureThreshold -> "100",
      ServicesCircuitBreakerOpenDuration -> "10 minutes",
      ServicesRetryMaxAttempts -> "1",
      ServicesRetryMaxAttempts -> "3",
      ServicesIdempotencyRecordTtl -> "76s",
      ServicesIdempotencyRecordTtl -> "7d",
      ServicesJobsMaxConcurrent -> "64",
      ServicesJobsQueueCapacity -> "10000"
    )
    oks.foreach((k, v) => assert(services(svcEnv(k -> v)).isRight, s"${k.path} = $v"))
  }

  test("services: flags are typed, and expose-dataset-excerpts is off unless opted in") {
    import ConfigKeys.*
    assertEquals(services().map(_.exposeDatasetExcerpts), Right(false))
    assertEquals(
      services(svcEnv(ServicesExposeDatasetExcerpts -> "true")).map(_.exposeDatasetExcerpts),
      Right(true)
    )
    assertEquals(
      services(svcEnv(ServicesMetricsEnabled -> "maybe")),
      Left(List(ConfigError.WrongType(ServicesMetricsEnabled.path, "boolean")))
    )
  }

  test("services: no error text contains a refused value") {
    import ConfigKeys.*
    val env = svcEnv(
      ServicesHttpPort -> "77777",
      ServicesQuerySyncWindow -> "4242s",
      ServicesJobsQueueCapacity -> "98765",
      ServicesHttpHost -> "Bad_Host_Zz",
      ServicesGraphEdgeTypes -> "QQ_EDGE_ZZ"
    )
    val text = services(env).left.getOrElse(fail("accepted")).mkString("\n")
    Seq("77777", "4242", "98765", "Bad_Host_Zz", "QQ_EDGE_ZZ").foreach(v =>
      assert(!text.contains(v), s"error echoes $v: $text")
    )
  }

  // ---- QueryAudit table name (Phase 10 fix round, 2026-11-22) ---------------------------

  test("a wrong-typed text value is one WrongType error, not also a blank-value error") {
    val wrong = completeExternal.replace("\"file-run-ledger\"", "[1, 2]")
    assertEquals(
      DynamoDbTables.from(merged(file = wrong)),
      Left(List(ConfigError.WrongType(ConfigKeys.DynamoDbRunLedger.path, "string")))
    )
  }

  test("query-audit table key: declared beside the DynamoDB tables, Text, env, placeholder") {
    val key = ConfigKeys.DynamoDbQueryAudit
    assertEquals(
      key,
      ConfigKey(
        "scholarchain.storage.dynamodb.tables.query-audit",
        ConfigKeyType.Text,
        "SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT"
      )
    )
    assert(ConfigKeys.all.contains(key))
    // Same naming pattern as every sibling table key.
    ConfigKeys.DynamoDbTables.foreach { k =>
      assert(k.path.startsWith("scholarchain.storage.dynamodb.tables."), k.path)
      assert(k.envVar.startsWith("SCHOLARCHAIN_DYNAMODB_TABLE_"), k.envVar)
    }
    // Not one of the six required tables: DynamoDbTables and the full load never read it.
    assert(!ConfigKeys.DynamoDbTables.contains(key))
    assert(!ConfigKeys.ServicesKeys.contains(key))
    // Placeholder default, in the same style as the sibling table names.
    val ref = ConfigLoader.referenceConfig()
    assertEquals(ref.getString(key.path), ConfigLoader.Placeholder)
    ConfigKeys.DynamoDbTables.foreach(k =>
      assertEquals(ref.getString(k.path), ConfigLoader.Placeholder, k.path)
    )
  }

  test("query-audit table: unset by default, so neither ServicesConfig nor v1 files are blocked") {
    assertEquals(services().map(_.queryAuditTable), Right(None))
    assertEquals(
      services(Map(ConfigKeys.DynamoDbQueryAudit.envVar -> "CHANGE_ME")).map(_.queryAuditTable),
      Right(None)
    )
    // A blank environment variable is unset, like every other key.
    assertEquals(
      services(Map(ConfigKeys.DynamoDbQueryAudit.envVar -> "  ")).map(_.queryAuditTable),
      Right(None)
    )
    // The full v1 contract and DynamoDbTables load unchanged without it.
    val full = ConfigLoader.loadAll(externalEnv, files(ExternalPath -> completeExternal))
    assert(full.isRight)
    assert(DynamoDbTables.from(merged()).isRight)
  }

  test("query-audit table: set from the environment or the file, env winning (feature)") {
    val env = services(Map(ConfigKeys.DynamoDbQueryAudit.envVar -> "scholarchain-dev-query-audit"))
    assertEquals(env.map(_.queryAuditTable), Right(Some("scholarchain-dev-query-audit")))
    val withFile = completeExternal.replace(
      "researcher-metric-cache = \"file-researcher-metric-cache\"",
      "researcher-metric-cache = \"file-researcher-metric-cache\"\n" +
        "      query-audit = \"file-query-audit\""
    )
    assertEquals(
      services(file = withFile).map(_.queryAuditTable),
      Right(Some("file-query-audit"))
    )
    assertEquals(
      services(
        Map(ConfigKeys.DynamoDbQueryAudit.envVar -> "env-query-audit"),
        file = withFile
      ).map(_.queryAuditTable),
      Right(Some("env-query-audit"))
    )
    // A set QueryAudit name does not change what DynamoDbTables reads.
    assertEquals(DynamoDbTables.from(merged(file = withFile)), DynamoDbTables.from(merged()))
  }

  test("query-audit table: bad names and sibling collisions are refused on its key, unechoed") {
    val key = ConfigKeys.DynamoDbQueryAudit
    // Values chosen so none occurs by chance in an error text (for example "ab" is in "table").
    Seq("Qz", "has space", "bad/name", "x" * 256, "QQ:audit:ZZ").foreach { v =>
      val errors = services(Map(key.envVar -> v)).left.getOrElse(fail(s"accepted: $v"))
      assertEquals(invalidAt(errors), Set(key.path), v)
      assert(!errors.mkString("\n").contains(v), s"error echoes $v")
    }
    // Must differ from every sibling table name that is set.
    ConfigKeys.DynamoDbTables.foreach { sibling =>
      val name = "file-" + sibling.path.split('.').last
      assertEquals(
        services(Map(key.envVar -> name)),
        Left(List(ConfigError.InvalidValue(key.path, s"must differ from ${sibling.path}"))),
        sibling.path
      )
    }
    // An unset sibling is not compared (DynamoDbTables reports it).
    val noLedger = completeExternal.replace("\"file-run-ledger\"", "\"CHANGE_ME\"")
    assertEquals(
      services(Map(key.envVar -> "CHANGE_ME_NOT"), file = noLedger).map(_.queryAuditTable),
      Right(Some("CHANGE_ME_NOT"))
    )
    // A blank value in a file is invalid, not unset, and reported once.
    val blank = completeExternal.replace(
      "researcher-metric-cache = \"file-researcher-metric-cache\"",
      "researcher-metric-cache = \"file-researcher-metric-cache\"\n      query-audit = \"  \""
    )
    assertEquals(
      services(file = blank).left.map(_.map(_.getClass.getSimpleName)),
      Left(List("InvalidValue"))
    )
    // Wrong type is a typed error.
    val wrongType = completeExternal.replace(
      "researcher-metric-cache = \"file-researcher-metric-cache\"",
      "researcher-metric-cache = \"file-researcher-metric-cache\"\n      query-audit = [1, 2]"
    )
    assertEquals(
      services(file = wrongType),
      Left(List(ConfigError.WrongType(key.path, "string")))
    )
  }
