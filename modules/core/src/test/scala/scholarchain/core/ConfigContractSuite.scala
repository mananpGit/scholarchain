package scholarchain.core

import com.typesafe.config.{Config, ConfigValueType}
import scholarchain.core.config.*
import scholarchain.core.model.TimeWindow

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
      |    raw-bucket = "file-raw-bucket"
      |    curated-bucket = "file-curated-bucket"
      |    neptune-endpoint = "neptune.example.internal"
      |    dynamodb-table = "file-table"
      |    vector-bucket = "file-vector-bucket"
      |    vector-index = "file-index"
      |  }
      |  entity-resolution.thresholds { match = 0.9, possible-match = 0.6 }
      |  graph.time-window { start-year = 2000, end-year = 2024 }
      |  bridge { algorithm = "betweenness", sample-size = 500, min-degree = 2, top-k = 25 }
      |  rag { generation-model-id = "gen-model", embedding-model-id = "emb-model", retrieval-top-k = 8 }
      |}""".stripMargin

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
      ConfigLoader.ConfigFilePath -> "",
      ConfigKeys.OpenSearchEnabled.path -> false,
      ConfigKeys.RepresentativeWorkCap.path -> 5,
      ConfigKeys.MaximumTeamWorkCap.path -> 100
    )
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
          Set(
            ConfigKeys.OpenSearchEnabled.path,
            ConfigKeys.OpenSearchEndpoint.path,
            ConfigKeys.RepresentativeWorkCap.path,
            ConfigKeys.MaximumTeamWorkCap.path
          )
        assertEquals(unresolved, required)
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
    val partial = completeExternal.replace("\"file-index\"", "\"CHANGE_ME\"")
    val merged =
      load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), files(ExternalPath -> partial))
        .getOrElse(fail("should load"))
    assertEquals(
      StorageConfig.from(merged),
      Left(List(ConfigError.UnresolvedPlaceholder(ConfigKeys.VectorIndex.path)))
    )
    assert(AwsConfig.from(merged).isRight)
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
    assertEquals(c.storage.rawBucket, "file-raw-bucket")
    assertEquals(c.graph.timeWindow, TimeWindow(2000, 2024))
    assertEquals(c.configVersion, 1)
  }

  test("environment variables override the external file and reference.conf") {
    val env = Map(
      ConfigLoader.ConfigFileEnvVar -> ExternalPath,
      ConfigKeys.RawBucket.envVar -> "env-raw-bucket",
      ConfigKeys.MatchThreshold.envVar -> "0.95",
      ConfigKeys.GraphEndYear.envVar -> "2025"
    )
    val c =
      ConfigLoader.loadAll(env, files(ExternalPath -> completeExternal)).getOrElse(fail("load"))
    assertEquals(c.storage.rawBucket, "env-raw-bucket")
    assertEquals(c.entityResolution.matchThreshold, 0.95)
    assertEquals(c.graph.timeWindow, TimeWindow(2000, 2025))
    assertEquals(c.storage.curatedBucket, "file-curated-bucket")
  }

  test("environment variables alone can satisfy every required key (no external file)") {
    val values = Map(
      ConfigKeys.AwsAccountId -> "111122223333",
      ConfigKeys.AwsRegion -> "eu-west-1",
      ConfigKeys.RawBucket -> "env-raw",
      ConfigKeys.CuratedBucket -> "env-curated",
      ConfigKeys.NeptuneEndpoint -> "neptune.env.internal",
      ConfigKeys.DynamoDbTable -> "env-table",
      ConfigKeys.VectorBucket -> "env-vectors",
      ConfigKeys.VectorIndex -> "env-index",
      ConfigKeys.MatchThreshold -> "0.8",
      ConfigKeys.PossibleMatchThreshold -> "0.5",
      ConfigKeys.GraphStartYear -> "1990",
      ConfigKeys.GraphEndYear -> "2020",
      ConfigKeys.BridgeAlgorithm -> "betweenness",
      ConfigKeys.BridgeSampleSize -> "100",
      ConfigKeys.BridgeMinDegree -> "1",
      ConfigKeys.BridgeTopK -> "10",
      ConfigKeys.GenerationModelId -> "gen",
      ConfigKeys.EmbeddingModelId -> "emb",
      ConfigKeys.RetrievalTopK -> "5"
    )
    val env = values.map((k, v) => k.envVar -> v)
    val c = ConfigLoader.loadAll(env, noFiles).getOrElse(fail("should load"))
    assertEquals(c.aws.region, "eu-west-1")
    assertEquals(c.graph.timeWindow, TimeWindow(1990, 2020))
  }

  test("blank environment variables are treated as unset") {
    val env = Map(
      ConfigLoader.ConfigFileEnvVar -> ExternalPath,
      ConfigKeys.RawBucket.envVar -> "   "
    )
    val c =
      ConfigLoader.loadAll(env, files(ExternalPath -> completeExternal)).getOrElse(fail("load"))
    assertEquals(c.storage.rawBucket, "file-raw-bucket")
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
    val withSubst = completeExternal.replace("\"file-table\"", "${?HOME}")
    val merged =
      load(Map(ConfigLoader.ConfigFileEnvVar -> ExternalPath), files(ExternalPath -> withSubst))
        .getOrElse(fail("should load"))
    // ${?HOME} is undefined without system resolution, so the reference placeholder remains.
    assertEquals(
      StorageConfig.from(merged),
      Left(List(ConfigError.UnresolvedPlaceholder(ConfigKeys.DynamoDbTable.path)))
    )
  }
