package scholarchain.core.config

import com.typesafe.config.Config
import scholarchain.core.model.EdgeType
import scholarchain.core.validation.AwsNames

import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}

/** Where the runtime loads the collaboration snapshot manifest from
  * (`services.collaboration-snapshot.manifest-uri`).
  *
  *   - `S3(bucket, key)`: from `s3://<bucket>/<key>` (deployed runs). The key is non-empty, has
  *     no empty, `.`, or `..` segment, and does not end with `/`.
  *   - `LocalFile(path)`: from an absolute local path `/...` (LOCAL runs). Same segment rules.
  *     Relative paths are refused, because they depend on the working directory.
  *
  * The file name the storage loader requires (`snapshot-manifest.json` today) is owned by
  * storage (`SnapshotManifest.FileName`) and checked there, not here.
  */
enum SnapshotManifestLocation:
  case S3(bucket: String, key: String)
  case LocalFile(path: String)

  /** The configured form: `s3://bucket/key` or the absolute path. */
  def uri: String = this match
    case S3(b, k) => s"s3://$b/$k"
    case LocalFile(p) => p

object SnapshotManifestLocation:
  private def segmentsOk(rest: String): Boolean =
    rest.nonEmpty && !rest.endsWith("/") &&
      rest.split("/", -1).forall(s => s.nonEmpty && s != "." && s != "..") &&
      !rest.exists(c => Character.isISOControl(c) || Character.isWhitespace(c))

  /** Parses a configured location. The reason never contains the value. */
  def parse(s: String): Either[String, SnapshotManifestLocation] =
    if s.startsWith("s3://") then
      val rest = s.stripPrefix("s3://")
      val slash = rest.indexOf('/')
      if slash < 0 then Left("an S3 manifest location needs a key after the bucket")
      else
        val bucket = rest.take(slash)
        val key = rest.drop(slash + 1)
        if !AwsNames.isS3Uri(s) || !AwsNames.isS3Bucket(bucket) then
          Left("expected s3://<bucket>/<key> with a valid bucket name")
        else if !segmentsOk(key) then
          Left(
            "the S3 key must be non-empty with no empty, '.', or '..' segment and no trailing '/'"
          )
        else Right(S3(bucket, key))
    else if s.startsWith("/") then
      if segmentsOk(s.drop(1)) then Right(LocalFile(s))
      else
        Left(
          "the local path must be absolute with no empty, '.', or '..' segment, no whitespace, " +
            "and no trailing '/'"
        )
    else Left("expected s3://<bucket>/<key> or an absolute local path")

/** Graph exploration bounds of the REST graph routes (`services.graph`).
  *
  *   - `maxDepth`: hops per exploration, in `[1, ServicesConfig.MaxGraphDepth]` (default 2).
  *   - `defaultPageSize` / `maxPageSize`: neighbours per page when the client sends none, and the
  *     largest a client may ask for; `1 <= defaultPageSize <= maxPageSize <=
  *     ServicesConfig.MaxGraphPageSize` (defaults 25 and 100).
  *   - `edgeTypes`: the edge types the routes may traverse; non-empty, distinct, each a known
  *     [[EdgeType]] wire name, kept in configured order.
  *   - `callTimeout`: one graph call, in `(0, request-timeout)` (default 10 s).
  */
final case class GraphExplorationConfig(
    maxDepth: Int,
    defaultPageSize: Int,
    maxPageSize: Int,
    edgeTypes: List[EdgeType],
    callTimeout: FiniteDuration
)

/** The circuit breaker around runtime store and model calls (`services.circuit-breaker`).
  * `failureThreshold` consecutive failures open it for `openDuration`.
  */
final case class CircuitBreakerConfig(failureThreshold: Int, openDuration: FiniteDuration)

/** The asynchronous query-job executor (`services.jobs`). */
final case class JobExecutorConfig(maxConcurrent: Int, queueCapacity: Int)

/** The REST runtime contract (`scholarchain.services`), consumed by `modules/services`.
  *
  * Keys, defaults, and rules (error text names keys, never values):
  *   - `http.host` (default `127.0.0.1`, loopback): a host name, an IPv4 literal, or an IPv6
  *     literal. A container deploy sets `0.0.0.0` through its environment variable.
  *   - `http.port` (default 8080): in `[1, 65535]`.
  *   - `http.max-request-body-bytes` (default 16384): in `[1, MaxRequestBodyBytes]` (1 MiB).
  *   - `api-key-secret-id` (required, `CHANGE_ME`): the AWS Secrets Manager secret ID (name or
  *     ARN) of the service API key, never the key itself (same rule as the other secret IDs).
  *   - `collaboration-snapshot.manifest-uri` (required, `CHANGE_ME`): see
  *     [[SnapshotManifestLocation]].
  *   - `query.sync-window` (default 5 s): how long `POST /v1/query` waits before it returns a
  *     job reference. `0 < sync-window < request-timeout`.
  *   - `query.request-timeout` (default 75 s): the hard REST/job timeout. At most
  *     [[MaxDuration]], and strictly greater than [[workflowWorstCase]] of the loaded
  *     `storage.request-path` (65 s with the defaults).
  *   - `graph.*`: see [[GraphExplorationConfig]].
  *   - `circuit-breaker.failure-threshold` (default 5) in `[1, MaxFailureThreshold]`, and
  *     `circuit-breaker.open-duration` (default 30 s) in `(0, MaxDuration]`.
  *   - `retry.max-attempts` (default 2): attempts for idempotent read calls only, in
  *     `[1, MaxRetryAttempts]`. Non-idempotent calls are never retried; that rule is the
  *     service's. These attempts wrap calls that storage already retries up to
  *     `storage.request-path.max-attempts` times.
  *   - `idempotency.record-ttl` (default 24 h): how long an idempotency record is kept, in
  *     `(request-timeout, MaxIdempotencyTtl]`, so a record outlives the request it protects.
  *   - `jobs.max-concurrent` (default 4) in `[1, MaxConcurrentJobs]`, and `jobs.queue-capacity`
  *     (default 32) in `[1, MaxQueueCapacity]`.
  *   - `expose-dataset-excerpts` (default false): opt in to returning untrusted dataset excerpts.
  *   - `metrics-enabled` (default true).
  *   - `storage.dynamodb.tables.query-audit` (optional, `CHANGE_ME` means unset; env
  *     `SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT`), as `queryAuditTable`: the physical name of the
  *     QueryAudit table the runtime writes one create-once audit per query to. It lives beside
  *     the other DynamoDB table names and follows their name rule (`AwsNames.isDynamoDbTable`),
  *     and must differ from each of them that is set. It is optional, not required like its
  *     siblings, so that an unset value leaves the runtime running and abstaining with
  *     `AUDIT_UNAVAILABLE` rather than failing to start, and so existing v1 files load unchanged.
  *     Added in the Phase 10 fix round (2026-11-22).
  *
  * The section is read only by [[ServicesConfig.from]]; it is not part of
  * [[ScholarChainConfig]], so components that never run the REST service are not blocked by its
  * placeholders. Added in Phase 10 (2026-11-22) as an additive section; `config-version` stays 1
  * and existing v1 files load unchanged.
  */
final case class ServicesConfig(
    host: String,
    port: Int,
    maxRequestBodyBytes: Int,
    apiKeySecretId: String,
    snapshotManifest: SnapshotManifestLocation,
    syncWindow: FiniteDuration,
    requestTimeout: FiniteDuration,
    graph: GraphExplorationConfig,
    circuitBreaker: CircuitBreakerConfig,
    retryMaxAttempts: Int,
    idempotencyRecordTtl: FiniteDuration,
    jobs: JobExecutorConfig,
    exposeDatasetExcerpts: Boolean,
    metricsEnabled: Boolean,
    queryAuditTable: Option[String]
)

object ServicesConfig:
  val MaxRequestBodyBytes: Int = 1024 * 1024
  val MaxGraphDepth: Int = 3

  /** Equal to storage's `GraphReader.MaxLimit` (500) when written; storage enforces its own. */
  val MaxGraphPageSize: Int = 500
  val MaxFailureThreshold: Int = 100
  val MaxRetryAttempts: Int = 3
  val MaxConcurrentJobs: Int = 64
  val MaxQueueCapacity: Int = 10000
  val MaxIdempotencyTtl: FiniteDuration = 7.days

  /** Upper bound on the request timeout, sync window, graph call timeout, and open duration. */
  val MaxDuration: FiniteDuration = 10.minutes

  /** The rag workflow's default stage budget `S` (rag `WorkflowSettings.DefaultStageBudgetMillis`,
    * 20,000 ms when written). Core cannot read rag, so the value is mirrored here.
    */
  val WorkflowStageBudget: FiniteDuration = 20.seconds

  /** The rag workflow's post-deadline allowance `C` (rag
    * `WorkflowSettings.postDeadlineAllowanceMillis` default, 1,000 ms when written).
    */
  val WorkflowPostDeadlineAllowance: FiniteDuration = 1.second

  /** The workflow worst-case response time for a request path, by the Phase 9 formula of rag's
    * `WorkflowSettings.worstCaseMillis` for `WorkflowSettings.forRequestPath(rp)`: with `B =
    * total-budget`, `S` = [[WorkflowStageBudget]], `C` = [[WorkflowPostDeadlineAllowance]],
    * `max(S + max(B, C) + C + B, (S + B) + B + B)`. With the defaults (B = 15 s) it is 65 s.
    *
    * This mirrors rag's formula and constants; it is the load-time check only. The service must
    * also check its `request-timeout` against the `WorkflowSettings.worstCaseMillis` it actually
    * builds, so a change in rag that this mirror misses is still caught at startup.
    */
  def workflowWorstCase(rp: RequestPathConfig): FiniteDuration =
    val b = rp.totalBudget
    val s = WorkflowStageBudget
    val c = WorkflowPostDeadlineAllowance
    val derived = s + (if b > c then b else c) + c + b
    val requested = s + b + b + b
    if derived > requested then derived else requested

  private val Ipv4 = "^([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})$".r
  private val Ipv6 = "^[0-9a-f]{0,4}(:[0-9a-f]{0,4}){2,7}$".r

  /** A bind host: a lowercase host name, an IPv4 literal (each octet <= 255), or an IPv6
    * literal without brackets.
    */
  def isBindHost(s: String): Boolean = s match
    case Ipv4(a, b, c, d) => Seq(a, b, c, d).forall(_.toInt <= 255)
    case _ if s.contains(':') => Ipv6.matches(s)
    case _ => AwsNames.isHostName(s) && !s.split('.').forall(_.forall(_.isDigit))

  def from(c: Config): Either[List[ConfigError], ServicesConfig] = FieldReader.read(c) { r =>
    import ConfigKeys.*
    def inRange(k: ConfigKey, v: Int, lo: Int, hi: Int): Unit =
      r.check(k)(v >= lo && v <= hi, s"must be in [$lo, $hi]")
    def positive(d: FiniteDuration) = d > Duration.Zero && d <= MaxDuration
    def durationRule(k: ConfigKey, d: FiniteDuration, max: FiniteDuration): Unit =
      r.check(k)(d > Duration.Zero, "must be > 0")
      r.check(k)(d <= max, s"must be <= $max")

    val host = r.text(ServicesHttpHost)
    r.check(ServicesHttpHost)(
      isBindHost(host),
      "expected a lowercase host name, an IPv4 literal, or an IPv6 literal"
    )
    val port = r.int(ServicesHttpPort)
    inRange(ServicesHttpPort, port, 1, 65535)
    val body = r.int(ServicesHttpMaxRequestBodyBytes)
    inRange(ServicesHttpMaxRequestBodyBytes, body, 1, MaxRequestBodyBytes)

    val secret = r.text(ServicesApiKeySecretId)
    // The reason never echoes the value: a refused value may be a pasted key.
    val secretProblem = AwsNames.secretIdProblem(secret)
    r.check(ServicesApiKeySecretId)(secretProblem.isEmpty, secretProblem.getOrElse(""))

    val manifestText = r.text(ServicesSnapshotManifestUri)
    val manifest = SnapshotManifestLocation.parse(manifestText)
    r.check(ServicesSnapshotManifestUri)(manifest.isRight, manifest.left.getOrElse(""))

    val sync = r.duration(ServicesQuerySyncWindow)
    val timeout = r.duration(ServicesQueryRequestTimeout)
    durationRule(ServicesQuerySyncWindow, sync, MaxDuration)
    durationRule(ServicesQueryRequestTimeout, timeout, MaxDuration)
    // Cross-field rules are reported on the dependent key, and only when both sides are valid,
    // so each bad value yields one error naming its root cause.
    if positive(sync) && positive(timeout) then
      r.check(ServicesQuerySyncWindow)(
        sync < timeout,
        s"must be < ${ServicesQueryRequestTimeout.path}"
      )
    // The workflow worst case comes from storage.request-path. If that section does not load,
    // its own reader reports it and this rule is skipped.
    if positive(timeout) then
      RequestPathConfig.from(c).toOption.foreach { rp =>
        val worst = workflowWorstCase(rp)
        r.check(ServicesQueryRequestTimeout)(
          timeout > worst,
          s"must be > the workflow worst case for storage.request-path.total-budget " +
            s"(${worst.toMillis} ms)"
        )
      }

    val depth = r.int(ServicesGraphMaxDepth)
    inRange(ServicesGraphMaxDepth, depth, 1, MaxGraphDepth)
    val defaultPage = r.int(ServicesGraphDefaultPageSize)
    val maxPage = r.int(ServicesGraphMaxPageSize)
    inRange(ServicesGraphMaxPageSize, maxPage, 1, MaxGraphPageSize)
    r.check(ServicesGraphDefaultPageSize)(defaultPage >= 1, "must be >= 1")
    if maxPage >= 1 && maxPage <= MaxGraphPageSize then
      r.check(ServicesGraphDefaultPageSize)(
        defaultPage < 1 || defaultPage <= maxPage,
        s"must be <= ${ServicesGraphMaxPageSize.path}"
      )
    val edgeNames = r.textList(ServicesGraphEdgeTypes)
    val edgeTypes = edgeNames.flatMap(n => EdgeType.fromWire(n).toOption)
    r.check(ServicesGraphEdgeTypes)(edgeNames.nonEmpty, "must not be empty")
    r.check(ServicesGraphEdgeTypes)(
      edgeTypes.size == edgeNames.size,
      s"every item must be one of ${EdgeType.wireNames.mkString(", ")}"
    )
    r.check(ServicesGraphEdgeTypes)(edgeNames.distinct.size == edgeNames.size, "items must differ")
    val graphTimeout = r.duration(ServicesGraphCallTimeout)
    durationRule(ServicesGraphCallTimeout, graphTimeout, MaxDuration)
    if positive(graphTimeout) && positive(timeout) then
      r.check(ServicesGraphCallTimeout)(
        graphTimeout < timeout,
        s"must be < ${ServicesQueryRequestTimeout.path}"
      )

    val failures = r.int(ServicesCircuitBreakerFailureThreshold)
    inRange(ServicesCircuitBreakerFailureThreshold, failures, 1, MaxFailureThreshold)
    val open = r.duration(ServicesCircuitBreakerOpenDuration)
    durationRule(ServicesCircuitBreakerOpenDuration, open, MaxDuration)

    val attempts = r.int(ServicesRetryMaxAttempts)
    inRange(ServicesRetryMaxAttempts, attempts, 1, MaxRetryAttempts)

    val ttl = r.duration(ServicesIdempotencyRecordTtl)
    durationRule(ServicesIdempotencyRecordTtl, ttl, MaxIdempotencyTtl)
    if ttl > Duration.Zero && ttl <= MaxIdempotencyTtl && positive(timeout) then
      r.check(ServicesIdempotencyRecordTtl)(
        ttl > timeout,
        s"must be > ${ServicesQueryRequestTimeout.path}"
      )

    val concurrent = r.int(ServicesJobsMaxConcurrent)
    inRange(ServicesJobsMaxConcurrent, concurrent, 1, MaxConcurrentJobs)
    val queue = r.int(ServicesJobsQueueCapacity)
    inRange(ServicesJobsQueueCapacity, queue, 1, MaxQueueCapacity)

    val excerpts = r.flag(ServicesExposeDatasetExcerpts)
    val metrics = r.flag(ServicesMetricsEnabled)

    // Optional: the placeholder means unset. A set value follows the sibling table rules: a
    // valid DynamoDB table name, distinct from every sibling table name that is set (a sibling
    // that is unset or invalid is reported by DynamoDbTables.from, not here).
    val auditTable = r.optionalText(DynamoDbQueryAudit)
    // A blank value is already reported as "must not be blank" by optionalText.
    auditTable.filter(_.nonEmpty).foreach { name =>
      r.check(DynamoDbQueryAudit)(
        AwsNames.isDynamoDbTable(name),
        "not a valid DynamoDB table name"
      )
      ConfigKeys.DynamoDbTables.find(k => r.peekText(k).contains(name)).foreach { other =>
        r.check(DynamoDbQueryAudit)(false, s"must differ from ${other.path}")
      }
    }

    r.result(
      ServicesConfig(
        host = host,
        port = port,
        maxRequestBodyBytes = body,
        apiKeySecretId = secret,
        snapshotManifest = manifest.toOption.get,
        syncWindow = sync,
        requestTimeout = timeout,
        graph = GraphExplorationConfig(depth, defaultPage, maxPage, edgeTypes, graphTimeout),
        circuitBreaker = CircuitBreakerConfig(failures, open),
        retryMaxAttempts = attempts,
        idempotencyRecordTtl = ttl,
        jobs = JobExecutorConfig(concurrent, queue),
        exposeDatasetExcerpts = excerpts,
        metricsEnabled = metrics,
        queryAuditTable = auditTable
      )
    )
  }
