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
  TableSchemas
}
import scholarchain.storage.neptune.NeptuneGraphReader
import scholarchain.storage.ports.{GraphReader, ObjectStore, VectorStore}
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
  *   - [[objects]]: the runtime-artifact bucket (excerpts, the collaboration snapshot).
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

  // ---- from a client (tests pass a stub); the returned port owns the client ---------------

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
