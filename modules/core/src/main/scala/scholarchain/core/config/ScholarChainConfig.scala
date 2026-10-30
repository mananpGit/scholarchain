package scholarchain.core.config

import com.typesafe.config.{Config, ConfigException, ConfigValueType}
import scholarchain.core.model.{CoauthorEdge, ResearcherMetrics, TimeWindow}

import scala.collection.mutable.ListBuffer
import scala.util.control.NonFatal

/** Reads typed values from a resolved config and accumulates [[ConfigError]]s.
  *
  * The buffer is local to one section read and never escapes; results are immutable.
  */
final class FieldReader private (config: Config):
  private val errors = ListBuffer.empty[ConfigError]

  private def present(path: String): Boolean =
    if config.hasPath(path) then true
    else
      errors += ConfigError.MissingKey(path)
      false

  private def isPlaceholder(path: String): Boolean =
    val v = config.getValue(path)
    v.valueType == ConfigValueType.STRING &&
    v.unwrapped.toString.strip() == ConfigLoader.Placeholder

  private def typed[A](key: ConfigKey, expected: String, default: A)(get: String => A): A =
    if !present(key.path) then default
    else if isPlaceholder(key.path) then
      errors += ConfigError.UnresolvedPlaceholder(key.path)
      default
    else
      try get(key.path)
      catch
        case _: ConfigException =>
          errors += ConfigError.WrongType(key.path, expected)
          default

  def text(key: ConfigKey): String =
    val s = typed(key, "string", "")(config.getString)
    if s.isBlank && config.hasPath(key.path) && !isPlaceholder(key.path) then
      errors += ConfigError.InvalidValue(key.path, "must not be blank")
    s.strip()

  def int(key: ConfigKey): Int = typed(key, "integer", 0)(config.getInt)
  def decimal(key: ConfigKey): Double = typed(key, "number", 0.0)(config.getDouble)
  def flag(key: ConfigKey): Boolean = typed(key, "boolean", false)(config.getBoolean)

  def require(key: ConfigKey, ok: Boolean, reason: => String): Unit =
    if !ok then errors += ConfigError.InvalidValue(key.path, reason)

  private def hasErrorAt(key: ConfigKey): Boolean = errors.exists {
    case ConfigError.MissingKey(p) => p == key.path
    case ConfigError.UnresolvedPlaceholder(p) => p == key.path
    case ConfigError.WrongType(p, _) => p == key.path
    case _ => false
  }

  /** Applies a value rule only if the key itself was read successfully. */
  def check(key: ConfigKey)(ok: Boolean, reason: => String): Unit =
    if !hasErrorAt(key) then require(key, ok, reason)

  def result[A](build: => A): Either[List[ConfigError], A] =
    if errors.isEmpty then Right(build) else Left(errors.toList)

object FieldReader:
  def read[A](config: Config)(
      f: FieldReader => Either[List[ConfigError], A]
  ): Either[List[ConfigError], A] =
    try f(new FieldReader(config))
    catch case NonFatal(e) => Left(List(ConfigError.ParseFailure("read", e.getMessage)))

final case class AwsConfig(accountId: String, region: String)

object AwsConfig:
  private val AccountId = "^[0-9]{12}$".r
  private val Region = "^[a-z]{2}(-[a-z]+)+-[0-9]+$".r

  def from(c: Config): Either[List[ConfigError], AwsConfig] = FieldReader.read(c) { r =>
    val account = r.text(ConfigKeys.AwsAccountId)
    val region = r.text(ConfigKeys.AwsRegion)
    r.check(ConfigKeys.AwsAccountId)(AccountId.matches(account), "expected 12 digits")
    r.check(ConfigKeys.AwsRegion)(Region.matches(region), "expected an AWS region name")
    r.result(AwsConfig(account, region))
  }

final case class OpenSearchConfig(enabled: Boolean, endpoint: Option[String])

final case class StorageConfig(
    rawBucket: String,
    curatedBucket: String,
    neptuneEndpoint: String,
    dynamoDbTable: String,
    vectorBucket: String,
    vectorIndex: String,
    openSearch: OpenSearchConfig
)

object StorageConfig:
  private val Bucket = "^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$".r

  def from(c: Config): Either[List[ConfigError], StorageConfig] = FieldReader.read(c) { r =>
    val raw = r.text(ConfigKeys.RawBucket)
    val curated = r.text(ConfigKeys.CuratedBucket)
    val neptune = r.text(ConfigKeys.NeptuneEndpoint)
    val table = r.text(ConfigKeys.DynamoDbTable)
    val vectors = r.text(ConfigKeys.VectorBucket)
    val index = r.text(ConfigKeys.VectorIndex)
    val osEnabled = r.flag(ConfigKeys.OpenSearchEnabled)
    // The OpenSearch endpoint is required only when OpenSearch is enabled.
    val osEndpoint = if osEnabled then Some(r.text(ConfigKeys.OpenSearchEndpoint)) else None
    Seq(
      ConfigKeys.RawBucket -> raw,
      ConfigKeys.CuratedBucket -> curated,
      ConfigKeys.VectorBucket -> vectors
    )
      .foreach((k, v) => r.check(k)(Bucket.matches(v), "not a valid S3 bucket name"))
    r.result(
      StorageConfig(
        raw,
        curated,
        neptune,
        table,
        vectors,
        index,
        OpenSearchConfig(osEnabled, osEndpoint)
      )
    )
  }

final case class EntityResolutionThresholds(matchThreshold: Double, possibleMatchThreshold: Double)

object EntityResolutionThresholds:
  def from(c: Config): Either[List[ConfigError], EntityResolutionThresholds] =
    FieldReader.read(c) { r =>
      val m = r.decimal(ConfigKeys.MatchThreshold)
      val p = r.decimal(ConfigKeys.PossibleMatchThreshold)
      r.check(ConfigKeys.MatchThreshold)(m >= 0.0 && m <= 1.0, "must be in [0, 1]")
      r.check(ConfigKeys.PossibleMatchThreshold)(p >= 0.0 && p <= m, "must be in [0, match]")
      r.result(EntityResolutionThresholds(m, p))
    }

/** Graph-build parameters.
  *
  *   - `representativeWorkCap` bounds `CoauthorEdge.representativeWorkIds` (default
  *     [[CoauthorEdge.DefaultRepresentativeWorkCap]] in reference.conf, allowed range
  *     `[1, CoauthorEdge.MaxRepresentativeWorkCap]`).
  *   - `maximumTeamWorkCap` bounds `ResearcherMetrics.maximumTeamWorkIds` (default
  *     [[ResearcherMetrics.DefaultMaximumTeamWorkCap]] in reference.conf, allowed range
  *     `[1, ResearcherMetrics.MaxMaximumTeamWorkCap]`).
  */
final case class GraphConfig(
    timeWindow: TimeWindow,
    representativeWorkCap: Int,
    maximumTeamWorkCap: Int
)

object GraphConfig:
  def from(c: Config): Either[List[ConfigError], GraphConfig] = FieldReader.read(c) { r =>
    val start = r.int(ConfigKeys.GraphStartYear)
    val end = r.int(ConfigKeys.GraphEndYear)
    val cap = r.int(ConfigKeys.RepresentativeWorkCap)
    val teamCap = r.int(ConfigKeys.MaximumTeamWorkCap)
    r.check(ConfigKeys.GraphEndYear)(start <= end, s"start-year $start is after end-year $end")
    r.check(ConfigKeys.RepresentativeWorkCap)(
      cap >= 1 && cap <= CoauthorEdge.MaxRepresentativeWorkCap,
      s"must be in [1, ${CoauthorEdge.MaxRepresentativeWorkCap}]"
    )
    r.check(ConfigKeys.MaximumTeamWorkCap)(
      teamCap >= 1 && teamCap <= ResearcherMetrics.MaxMaximumTeamWorkCap,
      s"must be in [1, ${ResearcherMetrics.MaxMaximumTeamWorkCap}]"
    )
    r.result(GraphConfig(TimeWindow(start, end), cap, teamCap))
  }

/** Bridge-detection parameters. The set of valid algorithm names is owned by the graph stage;
  * core only requires a non-placeholder, non-blank name.
  */
final case class BridgeConfig(algorithm: String, sampleSize: Int, minDegree: Int, topK: Int)

object BridgeConfig:
  def from(c: Config): Either[List[ConfigError], BridgeConfig] = FieldReader.read(c) { r =>
    val algorithm = r.text(ConfigKeys.BridgeAlgorithm)
    val sample = r.int(ConfigKeys.BridgeSampleSize)
    val minDegree = r.int(ConfigKeys.BridgeMinDegree)
    val topK = r.int(ConfigKeys.BridgeTopK)
    r.check(ConfigKeys.BridgeSampleSize)(sample > 0, "must be > 0")
    r.check(ConfigKeys.BridgeMinDegree)(minDegree >= 0, "must be >= 0")
    r.check(ConfigKeys.BridgeTopK)(topK > 0, "must be > 0")
    r.result(BridgeConfig(algorithm, sample, minDegree, topK))
  }

final case class RagConfig(generationModelId: String, embeddingModelId: String, retrievalTopK: Int)

object RagConfig:
  def from(c: Config): Either[List[ConfigError], RagConfig] = FieldReader.read(c) { r =>
    val gen = r.text(ConfigKeys.GenerationModelId)
    val emb = r.text(ConfigKeys.EmbeddingModelId)
    val topK = r.int(ConfigKeys.RetrievalTopK)
    r.check(ConfigKeys.RetrievalTopK)(topK > 0, "must be > 0")
    r.result(RagConfig(gen, emb, topK))
  }

/** The full typed configuration contract. Components that need only one section should read
  * that section (for example `StorageConfig.from`), so placeholders in unrelated sections do not
  * block them.
  */
final case class ScholarChainConfig(
    configVersion: Int,
    aws: AwsConfig,
    storage: StorageConfig,
    entityResolution: EntityResolutionThresholds,
    graph: GraphConfig,
    bridge: BridgeConfig,
    rag: RagConfig
)

object ScholarChainConfig:
  def from(c: Config): Either[List[ConfigError], ScholarChainConfig] =
    val aws = AwsConfig.from(c)
    val storage = StorageConfig.from(c)
    val er = EntityResolutionThresholds.from(c)
    val graph = GraphConfig.from(c)
    val bridge = BridgeConfig.from(c)
    val rag = RagConfig.from(c)
    val errors = List(aws, storage, er, graph, bridge, rag).flatMap(_.left.toSeq.flatten)
    if errors.nonEmpty then Left(errors)
    else
      for
        a <- aws
        s <- storage
        e <- er
        g <- graph
        b <- bridge
        r <- rag
      yield ScholarChainConfig(c.getInt(ConfigLoader.VersionPath), a, s, e, g, b, r)
