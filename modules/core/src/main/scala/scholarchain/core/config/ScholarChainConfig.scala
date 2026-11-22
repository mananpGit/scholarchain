package scholarchain.core.config

import com.typesafe.config.{Config, ConfigException, ConfigValueType}
import scholarchain.core.model.{CoauthorEdge, ResearcherMetrics, TimeWindow, VectorDocumentType}
import scholarchain.core.validation.AwsNames

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.{Duration, FiniteDuration, NANOSECONDS}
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
    // A wrong-typed value is already a WrongType error; it is not also reported as blank.
    if s.isBlank && config.hasPath(key.path) && !isPlaceholder(key.path) && !hasErrorAt(key) then
      errors += ConfigError.InvalidValue(key.path, "must not be blank")
    s.strip()

  /** Reads an optional text key: `None` if its value is the placeholder, otherwise read and
    * checked exactly like [[text]]. A missing key is still a [[ConfigError.MissingKey]], because
    * reference.conf declares every key.
    */
  def optionalText(key: ConfigKey): Option[String] =
    if config.hasPath(key.path) && isPlaceholder(key.path) then None
    else Some(text(key))

  def int(key: ConfigKey): Int = typed(key, "integer", 0)(config.getInt)

  /** Reads a list of strings (HOCON list; the environment layer splits its comma-separated
    * variable into one). Each item is stripped. A scalar value is a [[ConfigError.WrongType]].
    * Added in Phase 10 (2026-11-22).
    */
  def textList(key: ConfigKey): List[String] =
    typed(key, "list of strings", List.empty[String]) { p =>
      import scala.jdk.CollectionConverters.*
      config.getStringList(p).asScala.toList.map(_.strip())
    }

  /** Reads a HOCON duration (for example `"3s"`). A malformed value, or one too large for a
    * `FiniteDuration`, is a [[ConfigError.WrongType]]; the value is never echoed.
    */
  def duration(key: ConfigKey): FiniteDuration =
    typed(key, "duration", Duration.Zero) { p =>
      try FiniteDuration(config.getDuration(p).toNanos, NANOSECONDS)
      catch
        case _: ArithmeticException | _: IllegalArgumentException =>
          throw new ConfigException.BadValue(p, "duration out of range")
    }

  /** Reads an integer of another section for a cross-section rule without recording any error:
    * `None` if the key is missing, a placeholder, or of the wrong type (its own section reports
    * that).
    */
  def peekInt(key: ConfigKey): Option[Int] =
    if !config.hasPath(key.path) || isPlaceholder(key.path) then None
    else
      try Some(config.getInt(key.path))
      catch case _: ConfigException => None

  /** Reads a text key of another section for a cross-section rule without recording any error:
    * `None` if the key is missing, a placeholder, blank, or of the wrong type (its own section
    * reports that). The value is stripped. Added in the Phase 10 fix round (2026-11-22).
    */
  def peekText(key: ConfigKey): Option[String] =
    if !config.hasPath(key.path) || isPlaceholder(key.path) then None
    else
      try Some(config.getString(key.path).strip()).filter(_.nonEmpty)
      catch case _: ConfigException => None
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

/** OpenSearch is optional and off by default (`storage.opensearch.enabled = false`). When enabled,
  * `endpoint` is required and must be a host name (the same shape rule as the Neptune endpoint).
  */
final case class OpenSearchConfig(enabled: Boolean, endpoint: Option[String])

object OpenSearchConfig:
  def from(c: Config): Either[List[ConfigError], OpenSearchConfig] = FieldReader.read(c) { r =>
    val osEnabled = r.flag(ConfigKeys.OpenSearchEnabled)
    // The OpenSearch endpoint is required only when OpenSearch is enabled.
    val osEndpoint = if osEnabled then Some(r.text(ConfigKeys.OpenSearchEndpoint)) else None
    osEndpoint.foreach { e =>
      r.check(ConfigKeys.OpenSearchEndpoint)(
        AwsNames.isHostName(e),
        "expected a lowercase host name without scheme, port, or path"
      )
    }
    r.result(OpenSearchConfig(osEnabled, osEndpoint))
  }

/** Relative key prefixes inside the runtime-artifact bucket. Each satisfies
  * [[AwsNames.isKeyPrefix]]; they are distinct and none is nested inside another.
  */
final case class S3Prefixes(
    raw: String,
    curated: String,
    graph: String,
    semanticContext: String,
    reports: String,
    logs: String
)

/** The S3 bucket for runtime artifacts and its prefixes (`storage.s3`). */
final case class S3Config(bucket: String, prefixes: S3Prefixes)

object S3Config:
  def from(c: Config): Either[List[ConfigError], S3Config] = FieldReader.read(c) { r =>
    val bucket = r.text(ConfigKeys.S3Bucket)
    r.check(ConfigKeys.S3Bucket)(AwsNames.isS3Bucket(bucket), "not a valid S3 bucket name")
    val prefixes = ConfigKeys.S3Prefixes.map(k => k -> r.text(k))
    prefixes.foreach { (k, v) =>
      r.check(k)(
        AwsNames.isKeyPrefix(v),
        "not a relative S3 key prefix (lowercase segments of [a-z0-9._-] separated by '/')"
      )
    }
    prefixes.foreach { (k, v) =>
      prefixes.filter(_._1 != k).find((_, w) => v == w || v.startsWith(w + "/")).foreach {
        (other, _) =>
          r.check(k)(false, s"must be distinct from and not nested in ${other.path}")
      }
    }
    val v = prefixes.map(_._2)
    r.result(S3Config(bucket, S3Prefixes(v(0), v(1), v(2), v(3), v(4), v(5))))
  }

/** Neptune bulk-load settings, required only when the runtime is not read-only. */
final case class NeptuneBulkLoadConfig(roleArn: String, loadSourceUri: String)

/** Amazon Neptune (`storage.neptune`). `readOnly` defaults to true: runtime components only read
  * the graph. When it is false (the loader), `bulkLoad` is required and present.
  */
final case class NeptuneConfig(
    endpoint: String,
    port: Int,
    iamAuth: Boolean,
    readOnly: Boolean,
    bulkLoad: Option[NeptuneBulkLoadConfig]
)

object NeptuneConfig:
  val DefaultPort: Int = 8182

  def from(c: Config): Either[List[ConfigError], NeptuneConfig] = FieldReader.read(c) { r =>
    val endpoint = r.text(ConfigKeys.NeptuneEndpoint)
    val port = r.int(ConfigKeys.NeptunePort)
    val iam = r.flag(ConfigKeys.NeptuneIamAuth)
    val readOnly = r.flag(ConfigKeys.NeptuneReadOnly)
    r.check(ConfigKeys.NeptuneEndpoint)(
      AwsNames.isHostName(endpoint),
      "expected a lowercase host name without scheme, port, or path"
    )
    r.check(ConfigKeys.NeptunePort)(port >= 1 && port <= 65535, "must be in [1, 65535]")
    val bulkLoad =
      if readOnly then None
      else
        val role = r.text(ConfigKeys.NeptuneBulkLoadRoleArn)
        val source = r.text(ConfigKeys.NeptuneLoadSourceUri)
        r.check(ConfigKeys.NeptuneBulkLoadRoleArn)(
          AwsNames.isIamRoleArn(role),
          "expected arn:aws:iam::<12 digits>:role/<name>"
        )
        r.check(ConfigKeys.NeptuneLoadSourceUri)(
          AwsNames.isS3Uri(source),
          "expected s3://<bucket>[/<prefix>]"
        )
        Some(NeptuneBulkLoadConfig(role, source))
    r.result(NeptuneConfig(endpoint, port, iam, readOnly, bulkLoad))
  }

/** DynamoDB table names, one per table (`storage.dynamodb.tables`). Distinct. */
final case class DynamoDbTables(
    runLedger: String,
    entityLinkCache: String,
    querySession: String,
    evidenceBundle: String,
    artifactRegistry: String,
    researcherMetricCache: String
)

object DynamoDbTables:
  def from(c: Config): Either[List[ConfigError], DynamoDbTables] = FieldReader.read(c) { r =>
    val names = ConfigKeys.DynamoDbTables.map(k => k -> r.text(k))
    names.foreach((k, v) =>
      r.check(k)(AwsNames.isDynamoDbTable(v), "not a valid DynamoDB table name")
    )
    names.foreach { (k, v) =>
      names.filter(_._1 != k).find(_._2 == v).foreach { (other, _) =>
        r.check(k)(false, s"must differ from ${other.path}")
      }
    }
    val v = names.map(_._2)
    r.result(DynamoDbTables(v(0), v(1), v(2), v(3), v(4), v(5)))
  }

/** Vector distance metrics supported by S3 Vectors. */
enum DistanceMetric(val wire: String):
  case Cosine extends DistanceMetric("cosine")
  case Euclidean extends DistanceMetric("euclidean")

object DistanceMetric:
  def fromWire(s: String): Option[DistanceMetric] = values.find(_.wire == s)

/** Amazon S3 Vectors (`storage.s3-vectors`). One index per [[VectorDocumentType]], all of
  * dimension `dimension`, which must equal `rag.embedding.dimension`.
  */
final case class S3VectorsConfig(
    bucket: String,
    indexes: Map[VectorDocumentType, String],
    dimension: Int,
    distanceMetric: DistanceMetric
):
  def indexFor(t: VectorDocumentType): String = indexes(t)

object S3VectorsConfig:
  val DefaultDimension: Int = 1024

  /** S3 Vectors supports 1 to 4096 dimensions per index. */
  val MaxDimension: Int = 4096

  def from(c: Config): Either[List[ConfigError], S3VectorsConfig] = FieldReader.read(c) { r =>
    val bucket = r.text(ConfigKeys.S3VectorsBucket)
    r.check(ConfigKeys.S3VectorsBucket)(
      AwsNames.isVectorBucket(bucket),
      "not a valid S3 Vectors bucket name (3 to 63 lowercase letters, digits, or hyphens)"
    )
    val indexes = ConfigKeys.S3VectorsIndexes.map((t, k) => (t, k, r.text(k)))
    indexes.foreach { (_, k, v) =>
      r.check(k)(
        AwsNames.isVectorIndex(v),
        s"not an S3 Vectors index name (${AwsNames.VectorIndexRule})"
      )
    }
    indexes.foreach { (_, k, v) =>
      indexes.filter(_._2 != k).find(_._3 == v).foreach { (_, other, _) =>
        r.check(k)(false, s"must differ from ${other.path}")
      }
    }
    val dimension = r.int(ConfigKeys.S3VectorsDimension)
    r.check(ConfigKeys.S3VectorsDimension)(
      dimension >= 1 && dimension <= MaxDimension,
      s"must be in [1, $MaxDimension]"
    )
    r.peekInt(ConfigKeys.EmbeddingDimension).foreach { embedding =>
      r.check(ConfigKeys.S3VectorsDimension)(
        dimension == embedding,
        s"must equal ${ConfigKeys.EmbeddingDimension.path} ($embedding), was $dimension"
      )
    }
    val metricText = r.text(ConfigKeys.S3VectorsDistanceMetric)
    val metric = DistanceMetric.fromWire(metricText)
    r.check(ConfigKeys.S3VectorsDistanceMetric)(
      metric.isDefined,
      s"must be one of ${DistanceMetric.values.map(_.wire).mkString(", ")}"
    )
    r.result(
      S3VectorsConfig(
        bucket,
        indexes.map((t, _, v) => t -> v).toMap,
        dimension,
        metric.getOrElse(DistanceMetric.Cosine)
      )
    )
  }

/** Bounds on runtime request-path reads (`storage.request-path`), used by the storage adapters'
  * clients and retry policy. Non-secret tuning defaults in reference.conf, so the section loads
  * from reference.conf alone.
  *
  *   - `connectTimeout`: TCP connect timeout (default 3 s).
  *   - `socketTimeout`: socket read timeout (default 10 s).
  *   - `attemptTimeout`: one attempt, end to end (default 10 s).
  *   - `callTimeout`: one call across its attempts (default 10 s).
  *   - `maxAttempts`: attempts per call, in `[1, MaxMaxAttempts]` (default 2).
  *   - `totalBudget`: the whole request-path read, including retries and backoff (default 15 s).
  *
  * Rules: every duration is > 0 and at most [[RequestPathConfig.MaxDuration]] (10 minutes), and
  * `connectTimeout <= attemptTimeout <= callTimeout <=
  * totalBudget`. An ordering violation is reported on the larger key of the pair, and only when
  * both sides are themselves valid. Error text names keys only, never values.
  *
  * Added in Phase 9 (2026-11-21) as an additive section; `config-version` stays 1.
  */
final case class RequestPathConfig(
    connectTimeout: FiniteDuration,
    socketTimeout: FiniteDuration,
    attemptTimeout: FiniteDuration,
    callTimeout: FiniteDuration,
    maxAttempts: Int,
    totalBudget: FiniteDuration
)

object RequestPathConfig:
  import scala.concurrent.duration.DurationInt

  val MaxMaxAttempts: Int = 5

  /** Upper bound on every request-path duration. The config library saturates absurd values
    * (for example "999999999999 days") instead of failing, so they are refused here, and sums
    * of attempts and backoff in the storage adapters cannot overflow.
    */
  val MaxDuration: FiniteDuration = 10.minutes

  /** The reference.conf defaults. */
  val Default: RequestPathConfig =
    RequestPathConfig(3.seconds, 10.seconds, 10.seconds, 10.seconds, 2, 15.seconds)

  def from(c: Config): Either[List[ConfigError], RequestPathConfig] = FieldReader.read(c) { r =>
    import ConfigKeys.*
    val connect = r.duration(RequestPathConnectTimeout)
    val socket = r.duration(RequestPathSocketTimeout)
    val attempt = r.duration(RequestPathAttemptTimeout)
    val call = r.duration(RequestPathCallTimeout)
    val attempts = r.int(RequestPathMaxAttempts)
    val budget = r.duration(RequestPathTotalBudget)
    val durations = Seq(
      RequestPathConnectTimeout -> connect,
      RequestPathSocketTimeout -> socket,
      RequestPathAttemptTimeout -> attempt,
      RequestPathCallTimeout -> call,
      RequestPathTotalBudget -> budget
    )
    durations.foreach { (k, d) =>
      r.check(k)(d > Duration.Zero, "must be > 0")
      r.check(k)(d <= MaxDuration, s"must be <= $MaxDuration")
    }
    r.check(RequestPathMaxAttempts)(
      attempts >= 1 && attempts <= MaxMaxAttempts,
      s"must be in [1, $MaxMaxAttempts]"
    )
    // A key that failed to read reads as zero. The ordering is checked only when both sides are
    // in range, so each bad value yields one error naming its root cause.
    def inRange(d: FiniteDuration) = d > Duration.Zero && d <= MaxDuration
    def notAbove(smaller: ConfigKey, s: FiniteDuration, larger: ConfigKey, l: FiniteDuration) =
      if inRange(s) && inRange(l) then r.check(larger)(s <= l, s"must be >= ${smaller.path}")
    notAbove(RequestPathConnectTimeout, connect, RequestPathAttemptTimeout, attempt)
    notAbove(RequestPathAttemptTimeout, attempt, RequestPathCallTimeout, call)
    notAbove(RequestPathCallTimeout, call, RequestPathTotalBudget, budget)
    r.result(RequestPathConfig(connect, socket, attempt, call, attempts, budget))
  }

/** The storage contract. Components that need one store should read only that store's section
  * (for example `DynamoDbTables.from`), so placeholders of other stores do not block them.
  * `requestPath` was added in Phase 9 with a default, so existing constructor calls compile.
  */
final case class StorageConfig(
    s3: S3Config,
    neptune: NeptuneConfig,
    dynamoDb: DynamoDbTables,
    s3Vectors: S3VectorsConfig,
    openSearch: OpenSearchConfig,
    requestPath: RequestPathConfig = RequestPathConfig.Default
)

object StorageConfig:
  def from(c: Config): Either[List[ConfigError], StorageConfig] =
    val s3 = S3Config.from(c)
    val neptune = NeptuneConfig.from(c)
    val dynamo = DynamoDbTables.from(c)
    val vectors = S3VectorsConfig.from(c)
    val os = OpenSearchConfig.from(c)
    val requestPath = RequestPathConfig.from(c)
    val errors =
      List(s3, neptune, dynamo, vectors, os, requestPath).flatMap(_.left.toSeq.flatten)
    if errors.nonEmpty then Left(errors)
    else
      for
        a <- s3
        b <- neptune
        d <- dynamo
        v <- vectors
        o <- os
        p <- requestPath
      yield StorageConfig(a, b, d, v, o, p)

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

/** Embedding providers. Only Voyage AI is supported. */
enum EmbeddingProvider(val wire: String):
  case Voyage extends EmbeddingProvider("voyage")

object EmbeddingProvider:
  def fromWire(s: String): Option[EmbeddingProvider] = values.find(_.wire == s)

/** The embedding model (`rag.embedding`), the single source of the embedding model ID.
  *
  * `apiKeySecretId` is the AWS Secrets Manager secret ID (name or ARN) holding the provider API
  * key. The key itself never appears in configuration; it is fetched at runtime. `dimension` must
  * equal `storage.s3-vectors.dimension`.
  */
final case class EmbeddingConfig(
    provider: EmbeddingProvider,
    modelId: String,
    dimension: Int,
    apiKeySecretId: String
)

object EmbeddingConfig:
  val DefaultModelId: String = "voyage-4-lite"
  val DefaultDimension: Int = 1024

  def from(c: Config): Either[List[ConfigError], EmbeddingConfig] = FieldReader.read(c) { r =>
    val providerText = r.text(ConfigKeys.EmbeddingProvider)
    val provider = EmbeddingProvider.fromWire(providerText)
    r.check(ConfigKeys.EmbeddingProvider)(
      provider.isDefined,
      s"must be one of ${EmbeddingProvider.values.map(_.wire).mkString(", ")}"
    )
    val model = r.text(ConfigKeys.EmbeddingModelId)
    val dimension = r.int(ConfigKeys.EmbeddingDimension)
    r.check(ConfigKeys.EmbeddingDimension)(dimension > 0, "must be > 0")
    r.peekInt(ConfigKeys.S3VectorsDimension).foreach { vectors =>
      r.check(ConfigKeys.EmbeddingDimension)(
        dimension == vectors,
        s"must equal ${ConfigKeys.S3VectorsDimension.path} ($vectors), was $dimension"
      )
    }
    val secret = r.text(ConfigKeys.EmbeddingApiKeySecretId)
    // The reason never echoes the value: a refused value may be a pasted key.
    val secretProblem = AwsNames.secretIdProblem(secret)
    r.check(ConfigKeys.EmbeddingApiKeySecretId)(
      secretProblem.isEmpty,
      secretProblem.getOrElse("")
    )
    r.result(
      EmbeddingConfig(provider.getOrElse(EmbeddingProvider.Voyage), model, dimension, secret)
    )
  }

/** The token budget of semantic-document chunks (`rag.chunking`).
  *
  *   - `maxTokens`: tokens per chunk, in `[1, ChunkingConfig.MaxMaxTokens]` (default
  *     [[ChunkingConfig.DefaultMaxTokens]]).
  *   - `overlapTokens`: tokens shared by consecutive chunks, in `[0, maxTokens)` (default
  *     [[ChunkingConfig.DefaultOverlapTokens]]).
  *
  * How tokens are counted and how text is split are owned by the rag stage; core only declares
  * and validates the budget. The section has no placeholders, so it loads from reference.conf
  * alone.
  */
final case class ChunkingConfig(maxTokens: Int, overlapTokens: Int)

object ChunkingConfig:
  val DefaultMaxTokens: Int = 512
  val DefaultOverlapTokens: Int = 64
  val MaxMaxTokens: Int = 8000

  def from(c: Config): Either[List[ConfigError], ChunkingConfig] = FieldReader.read(c) { r =>
    val max = r.int(ConfigKeys.ChunkingMaxTokens)
    val overlap = r.int(ConfigKeys.ChunkingOverlapTokens)
    r.check(ConfigKeys.ChunkingMaxTokens)(
      max >= 1 && max <= MaxMaxTokens,
      s"must be in [1, $MaxMaxTokens]"
    )
    r.check(ConfigKeys.ChunkingOverlapTokens)(overlap >= 0, "must be >= 0")
    // The cross-field rule is reported on overlap, and only when max-tokens itself is valid, so
    // each bad value yields one error naming its root cause.
    r.peekInt(ConfigKeys.ChunkingMaxTokens).filter(m => m >= 1 && m <= MaxMaxTokens).foreach { m =>
      r.check(ConfigKeys.ChunkingOverlapTokens)(
        overlap < 0 || overlap < m,
        s"must be < ${ConfigKeys.ChunkingMaxTokens.path} ($m), was $overlap"
      )
    }
    r.result(ChunkingConfig(max, overlap))
  }

/** The runtime LLM adapter (`rag.llm`).
  *
  * `apiKeySecretId` is the AWS Secrets Manager secret ID (name or ARN) holding the LLM provider
  * API key; the key itself never appears in configuration and is fetched at runtime. The key is
  * optional: the `CHANGE_ME` placeholder means unset (`None`), so components that never call the
  * LLM load without it. A set value must be a secret name or ARN. Whether an unset ID is an error
  * is decided by the component that needs the LLM. The section reads only its own key, so the
  * other rag placeholders do not block it.
  *
  * Added in Phase 9 (2026-11-21) as an optional key; `config-version` stays 1 and existing v1
  * files load unchanged.
  */
final case class LlmConfig(apiKeySecretId: Option[String])

object LlmConfig:
  def from(c: Config): Either[List[ConfigError], LlmConfig] = FieldReader.read(c) { r =>
    val secret = r.optionalText(ConfigKeys.LlmApiKeySecretId)
    // The reason never echoes the value: a refused value may be a pasted key.
    secret.foreach { s =>
      val problem = AwsNames.secretIdProblem(s)
      r.check(ConfigKeys.LlmApiKeySecretId)(problem.isEmpty, problem.getOrElse(""))
    }
    r.result(LlmConfig(secret))
  }

final case class RagConfig(
    generationModelId: String,
    retrievalTopK: Int,
    embedding: EmbeddingConfig,
    chunking: ChunkingConfig,
    llm: LlmConfig
)

object RagConfig:
  def from(c: Config): Either[List[ConfigError], RagConfig] =
    val base = FieldReader.read(c) { r =>
      val gen = r.text(ConfigKeys.GenerationModelId)
      val topK = r.int(ConfigKeys.RetrievalTopK)
      r.check(ConfigKeys.RetrievalTopK)(topK > 0, "must be > 0")
      r.result((gen, topK))
    }
    val embedding = EmbeddingConfig.from(c)
    val chunking = ChunkingConfig.from(c)
    val llm = LlmConfig.from(c)
    (base, embedding, chunking, llm) match
      case (Right((gen, topK)), Right(e), Right(ch), Right(l)) =>
        Right(RagConfig(gen, topK, e, ch, l))
      case _ => Left(List(base, embedding, chunking, llm).flatMap(_.left.toSeq.flatten))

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
