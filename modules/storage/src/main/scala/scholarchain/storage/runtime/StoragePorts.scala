package scholarchain.storage.runtime

import com.typesafe.config.Config
import scholarchain.core.config.{
  AwsConfig,
  ConfigError,
  DynamoDbTables,
  S3Config,
  S3VectorsConfig,
  ScholarChainConfig
}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{AwsClients, CredentialModules}
import scholarchain.storage.dynamodb.{DynamoKvTable, RunLedgerStore, Stores, TableSchemas}
import scholarchain.storage.ports.{ObjectStore, VectorStore}
import scholarchain.storage.provenance.LoadRecorder
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.s3.{S3Layout, S3ObjectStore}
import scholarchain.storage.vectors.{S3VectorStore, VectorCount}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3vectors.S3VectorsClient

import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal

/** The AWS-backed storage ports for a runtime module (rag, services), built from configuration.
  * Callers receive ports, never SDK clients; the clients stay private to this bundle and are
  * closed by [[close]].
  *
  *   - `objects`: the runtime-artifact bucket (`storage.s3.bucket`).
  *   - `vectors`: the S3 Vectors bucket (`storage.s3-vectors.bucket`); its indexes come from
  *     `vectorsConfig`.
  *   - `stores`: the DynamoDB tables (`storage.dynamodb.tables.*`).
  *   - `recorder`: run ledger, artifact registry and provenance sidecars over the above.
  *   - `layout`: the key layout of `storage.s3.prefixes`.
  *
  * Credentials come from the SDK default chain (runtime role, environment, or profile); no key,
  * profile, region or endpoint is named here beyond configuration (`scholarchain.aws.region`).
  * Building the bundle makes no network call. This package references no loader class and no
  * DuckDB, so it is usable from rag and services (`checkRuntimeIsolation`).
  */
final class StoragePorts private[storage] (
    val objects: ObjectStore,
    val vectors: VectorStore,
    val stores: Stores,
    val recorder: LoadRecorder,
    val layout: S3Layout,
    val vectorsConfig: S3VectorsConfig,
    vectorAdapter: Option[S3VectorStore],
    clients: Seq[AutoCloseable]
) extends AutoCloseable:
  private val closed = AtomicBoolean(false)

  def isClosed: Boolean = closed.get

  /** Read-only, bounded vector count of one configured index by paging `ListVectors` (O(n / 1000)
    * list calls; see [[S3VectorStore.countVectors]]). For smoke reports only.
    */
  def countVectors(
      index: String,
      maxPages: Int = S3VectorStore.DefaultCountPages
  ): Either[StorageError, VectorCount] =
    if closed.get then Left(StorageError.Unsupported("storage ports are closed"))
    else if !vectorsConfig.indexes.values.exists(_ == index) then
      Left(StorageError.Unsupported(s"index $index is not configured"))
    else
      vectorAdapter
        .toRight(StorageError.Unsupported("vector count needs the S3 Vectors adapter"))
        .flatMap(_.countVectors(index, maxPages))

  /** Closes every client once, attempting all of them; a second call does nothing. The first
    * failure, if any, is rethrown after the others were closed.
    */
  def close(): Unit =
    if closed.compareAndSet(false, true) then
      val failures = clients.flatMap { c =>
        try
          c.close()
          None
        catch case NonFatal(e) => Some(e)
      }
      failures.headOption.foreach { first =>
        failures.tail.foreach(first.addSuppressed)
        throw first
      }

object StoragePorts:
  /** Builds the ports from the merged ScholarChain configuration (as loaded by
    * `ConfigLoader.load`). Reads only `scholarchain.aws`, `storage.s3`, `storage.dynamodb` and
    * `storage.s3-vectors`, so an unrelated section (thresholds, bridge) cannot block it. An
    * incomplete section (a `CHANGE_ME` placeholder, a missing or invalid value) is refused with
    * every problem listed, before any client is built.
    */
  def fromConfig(
      config: Config,
      env: Map[String, String] = sys.env,
      now: () => Instant = () => Instant.now()
  ): Either[StorageError, StoragePorts] =
    val aws = AwsConfig.from(config)
    val s3 = S3Config.from(config)
    val tables = DynamoDbTables.from(config)
    val vec = S3VectorsConfig.from(config)
    val errors = List(aws, s3, tables, vec).flatMap(_.left.toSeq.flatten)
    if errors.nonEmpty then Left(configErrors(errors))
    else
      fromParts(aws.toOption.get, s3.toOption.get, tables.toOption.get, vec.toOption.get, env, now)

  /** Builds the ports from an already validated configuration. */
  def fromScholarChain(
      cfg: ScholarChainConfig,
      env: Map[String, String] = sys.env,
      now: () => Instant = () => Instant.now()
  ): Either[StorageError, StoragePorts] =
    fromParts(cfg.aws, cfg.storage.s3, cfg.storage.dynamoDb, cfg.storage.s3Vectors, env, now)

  /** Builds the ports from the four sub-configurations with production client settings. Refuses,
    * before building anything, when the credential chain may assume a role (`AWS_PROFILE` or web
    * identity in `env`) and the SDK `sts` module is not on the class path (rag and services do not
    * ship it; see [[CredentialModules]]).
    */
  def fromParts(
      aws: AwsConfig,
      s3: S3Config,
      tables: DynamoDbTables,
      vectors: S3VectorsConfig,
      env: Map[String, String] = sys.env,
      now: () => Instant = () => Instant.now()
  ): Either[StorageError, StoragePorts] =
    CredentialModules
      .checkSts(env, CredentialModules.classPresent)
      .left
      .map(m => StorageError.Unsupported(m))
      .flatMap(_ => withSettings(AwsClients.Settings.runtime(aws.region), s3, tables, vectors, now))

  /** As [[fromParts]] with explicit client settings (tests pass fake credentials and an endpoint
    * override). Builds clients, so a client that fails to build closes the ones already built.
    */
  private[storage] def withSettings(
      settings: AwsClients.Settings,
      s3: S3Config,
      tables: DynamoDbTables,
      vectors: S3VectorsConfig,
      now: () => Instant
  ): Either[StorageError, StoragePorts] =
    val built = scala.collection.mutable.ArrayBuffer.empty[AutoCloseable]
    try
      val s3c = AwsClients.s3(settings); built += s3c
      val ddb = AwsClients.dynamoDb(settings); built += ddb
      val vec = AwsClients.s3Vectors(settings); built += vec
      Right(fromClients(s3c, ddb, vec, s3, tables, vectors, now))
    catch
      case NonFatal(e) =>
        built.foreach(c => scala.util.Try(c.close()))
        Left(
          StorageError.ServiceFailure(
            "StoragePorts",
            s"${e.getClass.getSimpleName}: ${e.getMessage}"
          )
        )

  /** Wires ports over given clients (tests use the canned S3 Vectors endpoint). The bundle owns
    * and closes the clients.
    */
  private[storage] def fromClients(
      s3Client: S3Client,
      ddbClient: DynamoDbClient,
      vectorsClient: S3VectorsClient,
      s3: S3Config,
      tables: DynamoDbTables,
      vectors: S3VectorsConfig,
      now: () => Instant,
      ledgerLeaseMillis: Long = RunLedgerStore.DefaultLeaseMillis
  ): StoragePorts =
    given Sleeper = Sleeper.real
    given JitterSource = JitterSource.random()
    val objects = S3ObjectStore(s3Client, s3.bucket, RetryPolicy.Default)
    val vectorStore = S3VectorStore(vectorsClient, vectors.bucket, RetryPolicy.Default)
    val stores = Stores.from(
      spec =>
        DynamoKvTable(ddbClient, TableSchemas.tableName(tables, spec), spec, RetryPolicy.Default),
      ledgerLeaseMillis = ledgerLeaseMillis
    )
    val layout = S3Layout(s3.prefixes)
    val recorder = LoadRecorder(objects, layout, stores.runLedger, stores.artifacts, now)
    StoragePorts(
      objects,
      vectorStore,
      stores,
      recorder,
      layout,
      vectors,
      Some(vectorStore),
      Seq(s3Client, ddbClient, vectorsClient)
    )

  private def configErrors(errors: List[ConfigError]): StorageError =
    StorageError.InvalidRecord("StoragePorts configuration", errors.map(_.toString))
