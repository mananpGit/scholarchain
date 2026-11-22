package scholarchain.storage.runtime

import scholarchain.core.config.{
  AwsConfig,
  DynamoDbTables,
  NeptuneConfig,
  RequestPathConfig,
  S3Config,
  S3VectorsConfig
}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{AwsClients, CredentialModules}
import scholarchain.storage.dynamodb.{
  DynamoKvTable,
  EntityLinkCacheStore,
  ResearcherMetricCacheStore,
  KvQueryAuditStore,
  TableSchemas
}
import scholarchain.core.validation.AwsNames
import scholarchain.storage.neptune.NeptuneGraphReader
import scholarchain.storage.ports.{GraphReader, ObjectStore, VectorStore}
import scholarchain.storage.ports.collab.QueryAuditStore
import scholarchain.storage.retry.{CallBound, JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.s3.S3ObjectStore
import scholarchain.storage.vectors.S3VectorStore
import software.amazon.awssdk.core.SdkClient
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3vectors.S3VectorsClient

import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal

/** One request-path port and the SDK client behind it. Callers use [[port]] and never see the
  * client; [[close]] closes the client once.
  */
final class RequestPathPort[P] private[storage] (
    val port: P,
    private[storage] val client: SdkClient,
    private[storage] val retry: RetryPolicy
) extends AutoCloseable:
  private val closed = AtomicBoolean(false)
  def isClosed: Boolean = closed.get
  def close(): Unit = if closed.compareAndSet(false, true) then client.close()

/** Request-path builds of the stores the rag workflow reads on every request (`WorkflowStores`):
  *
  *   - [[vectorStore]]: S3 Vectors `query` (semantic context);
  *   - [[graphReader]]: Neptune openCypher catalogue reads;
  *   - [[metricCache]]: `ResearcherMetricCache` GetItem;
  *   - [[entityLinks]]: `EntityLinkCache` GetItem;
  *   - [[objects]]: the runtime-artifact bucket (excerpts, the collaboration snapshot);
  *   - [[queryAudit]]: the create-once `QueryAudit` PutItem (one audit record per request), on
  *     its own DynamoDB client, for a runtime that reads collaboration data from the S3 snapshot
  *     and so needs no other collaboration table.
  *
  * `CollaborationStoragePorts` (directory, communities, ranking, audit over DynamoDB),
  * `collab.SnapshotCollaboration` (directory, communities, ranking over the S3 snapshot) and
  * `SecretsManagerSecretSource.runtime` are the other request-path builders.
  *
  * Every client gets the timeouts of `scholarchain.storage.request-path` (`AwsClients.requestPath`)
  * and every call uses `RetryPolicy.requestPath` (at most `max-attempts` attempts within
  * `total-budget`), so a hung call cannot stall a request for long. See STORAGE-DESIGN.md
  * section 17.1.
  *
  * The batch, loader and ingest builds (`StoragePorts`, the Phase 8 vector ingest, Neptune loading,
  * `Phase6Loads`) are separate and keep `RetryPolicy.Default` and the batch timeouts. Building
  * makes no network call. A build error names the failing class only.
  */
object RequestPathReads:
  /** The S3 Vectors store, in the bucket `storage.s3-vectors.bucket`. */
  def vectorStore(
      aws: AwsConfig,
      vectors: S3VectorsConfig,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, RequestPathPort[VectorStore]] =
    runtime(aws, env)(vectorStoreWithSettings(_, vectors, requestPath))

  /** The Neptune openCypher reader. Refuses a configuration that is not read-only (as
    * [[NeptuneGraphReader.runtime]] does) before building a client.
    */
  def graphReader(
      aws: AwsConfig,
      neptune: NeptuneConfig,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, RequestPathPort[GraphReader]] =
    runtime(aws, env)(graphReaderWithSettings(_, neptune, requestPath))

  /** `ResearcherMetricCache`, table `storage.dynamodb.tables.researcher-metric-cache`. */
  def metricCache(
      aws: AwsConfig,
      tables: DynamoDbTables,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, RequestPathPort[ResearcherMetricCacheStore]] =
    runtime(aws, env)(metricCacheWithSettings(_, tables, requestPath))

  /** `EntityLinkCache`, table `storage.dynamodb.tables.entity-link-cache`. */
  def entityLinks(
      aws: AwsConfig,
      tables: DynamoDbTables,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, RequestPathPort[EntityLinkCacheStore]] =
    runtime(aws, env)(entityLinksWithSettings(_, tables, requestPath))

  /** The runtime-artifact bucket `storage.s3.bucket` (excerpts and other small runtime reads). */
  def objects(
      aws: AwsConfig,
      s3: S3Config,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, RequestPathPort[ObjectStore]] =
    runtime(aws, env)(objectsWithSettings(_, s3, requestPath))

  /** `QueryAudit`, table `storage.dynamodb.tables.query-audit` (optional in core; the caller passes
    * the configured value, for example `ServicesConfig.queryAuditTable`). The port is a
    * [[KvQueryAuditStore]] over `DynamoKvTable(TableSchemas.QueryAudit)` on its own request-path
    * DynamoDB client (`AwsClients.dynamoDbRequestPath`), with [[RetryPolicy.requestPath]] and one
    * [[CallBound]] deadline per `put`, as in `CollaborationStoragePorts`.
    *
    * The store's semantics are unchanged: a `put` is a create-once PutItem
    * (`attribute_not_exists(requestId) OR contentHash = :h`). An identical replay is `Unchanged`;
    * different content under the same `requestId` is `StorageError.Conflict("QueryAudit", ..)`.
    * Retries are the existing request-path policy only: a conditional-check failure is never
    * retried (it is an answer); throttling, 5xx and I/O failures are retried up to `max-attempts`
    * within `total-budget`, and the PutItem and the read that explains a refused condition share
    * one deadline. A retried PutItem whose earlier attempt was in fact stored meets the hash
    * clause and is `Unchanged`, so a retry never writes a second or a different record.
    *
    * Refused before any client is built: a table name that is not a DynamoDB table name
    * (`InvalidRecord`, value not shown), an `aws.region` that is not a region name
    * (`InvalidRecord`), and a credential chain that needs the absent `sts` module
    * (`Unsupported`). A client that fails to build is `ServiceFailure` naming the class only.
    * Building makes no network call. The caller owns the result and closes it with
    * [[RequestPathPort.close]], which closes the client once (a second close does nothing).
    */
  def queryAudit(
      aws: AwsConfig,
      table: String,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, RequestPathPort[QueryAuditStore]] =
    checkRegion(aws)
      .flatMap(_ => checkQueryAuditTable(table))
      .flatMap(_ => runtime(aws, env)(queryAuditWithSettings(_, table, requestPath)))

  /** The rule of `AwsConfig.from` for `scholarchain.aws.region`, applied again because an
    * `AwsConfig` can be built directly.
    */
  private val Region = "^[a-z]{2}(-[a-z]+)+-[0-9]+$".r

  private def checkRegion(aws: AwsConfig): Either[StorageError, Unit] =
    if aws != null && aws.region != null && Region.matches(aws.region) then Right(())
    else Left(StorageError.InvalidRecord("AwsConfig", List("region: expected an AWS region name")))

  private def checkQueryAuditTable(table: String): Either[StorageError, Unit] =
    if AwsNames.isDynamoDbTable(table) then Right(())
    else
      Left(
        StorageError.InvalidRecord(
          "QueryAudit table",
          List("not a valid DynamoDB table name (value not shown)")
        )
      )

  private def runtime[A](aws: AwsConfig, env: Map[String, String])(
      f: AwsClients.Settings => Either[StorageError, A]
  ): Either[StorageError, A] =
    CredentialModules
      .checkSts(env, CredentialModules.classPresent)
      .left
      .map(m => StorageError.Unsupported(m))
      .flatMap(_ => f(AwsClients.Settings.runtime(aws.region)))

  private def built[A](what: String)(a: => A): Either[StorageError, A] =
    try Right(a)
    catch case NonFatal(e) => Left(StorageError.ServiceFailure(what, e.getClass.getSimpleName))

  private def runtimeGivens[A](f: (Sleeper, JitterSource) ?=> A): A =
    given Sleeper = Sleeper.real
    given JitterSource = JitterSource.random()
    f

  // ---- with settings (tests pass fake credentials) ----------------------------------------

  private[storage] def vectorStoreWithSettings(
      settings: AwsClients.Settings,
      vectors: S3VectorsConfig,
      rp: RequestPathConfig
  ): Either[StorageError, RequestPathPort[VectorStore]] =
    built("RequestPathReads.vectorStore")(AwsClients.s3VectorsRequestPath(settings, rp))
      .map(c =>
        runtimeGivens(vectorStoreFromClient(c, vectors.bucket, RetryPolicy.requestPath(rp)))
      )

  private[storage] def graphReaderWithSettings(
      settings: AwsClients.Settings,
      neptune: NeptuneConfig,
      rp: RequestPathConfig
  ): Either[StorageError, RequestPathPort[GraphReader]] =
    if !neptune.readOnly then
      Left(
        StorageError.Unsupported(
          "the runtime graph reader requires storage.neptune.read-only = true"
        )
      )
    else
      built("RequestPathReads.graphReader")(
        AwsClients.neptuneDataRequestPath(settings, rp, neptune)
      ).flatMap { c =>
        val r = runtimeGivens(graphReaderFromClient(c, neptune, RetryPolicy.requestPath(rp)))
        if r.isLeft then c.close()
        r
      }

  private[storage] def metricCacheWithSettings(
      settings: AwsClients.Settings,
      tables: DynamoDbTables,
      rp: RequestPathConfig
  ): Either[StorageError, RequestPathPort[ResearcherMetricCacheStore]] =
    built("RequestPathReads.metricCache")(AwsClients.dynamoDbRequestPath(settings, rp))
      .map(c => runtimeGivens(metricCacheFromClient(c, tables, RetryPolicy.requestPath(rp))))

  private[storage] def entityLinksWithSettings(
      settings: AwsClients.Settings,
      tables: DynamoDbTables,
      rp: RequestPathConfig
  ): Either[StorageError, RequestPathPort[EntityLinkCacheStore]] =
    built("RequestPathReads.entityLinks")(AwsClients.dynamoDbRequestPath(settings, rp))
      .map(c => runtimeGivens(entityLinksFromClient(c, tables, RetryPolicy.requestPath(rp))))

  private[storage] def objectsWithSettings(
      settings: AwsClients.Settings,
      s3: S3Config,
      rp: RequestPathConfig
  ): Either[StorageError, RequestPathPort[ObjectStore]] =
    built("RequestPathReads.objects")(AwsClients.s3RequestPath(settings, rp))
      .map(c => runtimeGivens(objectsFromClient(c, s3.bucket, RetryPolicy.requestPath(rp))))

  private[storage] def queryAuditWithSettings(
      settings: AwsClients.Settings,
      table: String,
      rp: RequestPathConfig
  ): Either[StorageError, RequestPathPort[QueryAuditStore]] =
    checkQueryAuditTable(table).flatMap(_ =>
      built("RequestPathReads.queryAudit")(AwsClients.dynamoDbRequestPath(settings, rp))
        .map(c => runtimeGivens(queryAuditFromClient(c, table, RetryPolicy.requestPath(rp))))
    )

  // ---- from a client (tests pass a stub); the returned port owns the client ---------------

  private[storage] def queryAuditFromClient(
      client: DynamoDbClient,
      table: String,
      retry: RetryPolicy
  )(using Sleeper, JitterSource): RequestPathPort[QueryAuditStore] =
    val kv = DynamoKvTable(client, table, TableSchemas.QueryAudit, retry)
    RequestPathPort(KvQueryAuditStore(kv, CallBound.of(retry)), client, retry)

  private[storage] def vectorStoreFromClient(
      client: S3VectorsClient,
      bucket: String,
      retry: RetryPolicy
  )(using Sleeper, JitterSource): RequestPathPort[VectorStore] =
    RequestPathPort(S3VectorStore(client, bucket, retry, CallBound.of(retry)), client, retry)

  private[storage] def graphReaderFromClient(
      client: NeptunedataClient,
      neptune: NeptuneConfig,
      retry: RetryPolicy
  )(using Sleeper, JitterSource): Either[StorageError, RequestPathPort[GraphReader]] =
    NeptuneGraphReader.runtime(client, neptune, retry).map(RequestPathPort(_, client, retry))

  private[storage] def metricCacheFromClient(
      client: DynamoDbClient,
      tables: DynamoDbTables,
      retry: RetryPolicy
  )(using Sleeper, JitterSource): RequestPathPort[ResearcherMetricCacheStore] =
    val spec = TableSchemas.ResearcherMetricCache
    val table = DynamoKvTable(client, TableSchemas.tableName(tables, spec), spec, retry)
    RequestPathPort(ResearcherMetricCacheStore(table, CallBound.of(retry)), client, retry)

  private[storage] def entityLinksFromClient(
      client: DynamoDbClient,
      tables: DynamoDbTables,
      retry: RetryPolicy
  )(using Sleeper, JitterSource): RequestPathPort[EntityLinkCacheStore] =
    val spec = TableSchemas.EntityLinkCache
    val table = DynamoKvTable(client, TableSchemas.tableName(tables, spec), spec, retry)
    RequestPathPort(EntityLinkCacheStore(table, CallBound.of(retry)), client, retry)

  private[storage] def objectsFromClient(
      client: S3Client,
      bucket: String,
      retry: RetryPolicy
  )(using Sleeper, JitterSource): RequestPathPort[ObjectStore] =
    RequestPathPort(S3ObjectStore(client, bucket, retry, CallBound.of(retry)), client, retry)
