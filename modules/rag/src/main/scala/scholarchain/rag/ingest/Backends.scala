package scholarchain.rag.ingest

import scholarchain.rag.chunk.ChunkingPolicy
import scholarchain.core.config.{
  ChunkingConfig,
  ConfigKeys,
  ConfigLoader,
  EmbeddingConfig,
  S3Config,
  S3VectorsConfig
}
import com.typesafe.config.{Config, ConfigFactory}
import scholarchain.core.model.VectorDocumentType
import scholarchain.storage.StorageError
import scholarchain.storage.aws.CredentialModules
import scholarchain.storage.dynamodb.Stores
import scholarchain.storage.fakes.{InMemoryKvTable, InMemoryObjectStore, InMemoryVectorStore}
import scholarchain.storage.ports.{IndexDescription, ObjectStore, TableSpec, VectorStore}
import scholarchain.storage.provenance.LoadRecorder
import scholarchain.storage.runtime.StoragePorts
import scholarchain.storage.s3.S3Layout
import scholarchain.storage.vectors.{VectorCount, VectorMetadataCodec}

import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** The ports an ingestion or smoke run works through. rag never builds an AWS client: live
  * backends come from storage's runtime factory (`StoragePorts`, see [[LiveBackends]]).
  *
  *   - `countVectors`: a read-only, bounded count of one configured index (for smoke reports).
  *   - `close`: releases whatever the backends own (the factory's SDK clients); idempotent.
  */
final case class Backends(
    objects: ObjectStore,
    vectors: VectorStore,
    recorder: LoadRecorder,
    layout: S3Layout,
    vectorsConfig: S3VectorsConfig,
    countVectors: String => Either[StorageError, VectorCount] = Backends.noCount,
    release: () => Unit = () => ()
) extends AutoCloseable:
  def close(): Unit = release()

object Backends:
  val noCount: String => Either[StorageError, VectorCount] =
    _ => Left(StorageError.Unsupported("these backends cannot count vectors"))

/** The configuration sections the rag entry points read, through core's typed contract only.
  * `chunking` is built from core's `rag.chunking` section (`ChunkingConfig`, the same value as
  * `RagConfig.chunking`; read on its own so the unrelated `rag.generation-model-id` placeholder
  * does not block ingestion). `raw` is the merged configuration that storage's runtime factory
  * reads (`StoragePorts.fromConfig`).
  */
final case class RagRunConfig(
    s3: S3Config,
    vectors: S3VectorsConfig,
    embedding: EmbeddingConfig,
    chunking: ChunkingPolicy = ChunkingPolicy.Default,
    raw: Config = ConfigFactory.empty()
)

object RagRunConfig:
  /** A Secrets Manager secret ID that is syntactically valid and never read. The rag entry points
    * take the Voyage key only from `VOYAGE_API_KEY` (orchestrator decision 4), so core's
    * `rag.embedding.api-key-secret-id` is not used; it is filled with this marker when unset so
    * the typed contract still validates the provider, model and dimension.
    */
  val UnusedSecretId: String = "scholarchain-voyage-key-not-read-by-rag-mains"

  /** Loads core configuration with `defaults` added to the environment layer for variables the
    * real environment does not set (a value the human sets always wins).
    */
  def load(env: Map[String, String], defaults: Map[String, String]): Either[String, RagRunConfig] =
    val merged = defaults.filter((k, _) => env.get(k).forall(_.isBlank)) ++
      env.filter((_, v) => !v.isBlank)
    def section[A](r: Either[List[scholarchain.core.config.ConfigError], A]) =
      r.left.map(es => es.map(_.toString).mkString("; "))
    for
      config <- section(
        ConfigLoader.load(
          merged,
          p => Try(Files.readString(Paths.get(p))).toEither.left.map(_.getClass.getSimpleName)
        )
      )
      s3 <- section(S3Config.from(config))
      vectors <- section(S3VectorsConfig.from(config))
      embedding <- section(EmbeddingConfig.from(config))
      chunkingConfig <- section(ChunkingConfig.from(config))
      chunking <- ChunkingPolicy.fromConfig(chunkingConfig)
    yield RagRunConfig(s3, vectors, embedding, chunking, config)

  def secretDefault: Map[String, String] =
    Map(ConfigKeys.EmbeddingApiKeySecretId.envVar -> UnusedSecretId)

/** Why live backends could not be opened. Messages name no credential value. */
enum LiveOpenError(val message: String):
  /** The environment asks for a role-assuming credential source rag cannot use. */
  case Credentials(text: String) extends LiveOpenError(text)

  /** Incomplete storage configuration (`StoragePorts` lists every bad key). */
  case Configuration(text: String) extends LiveOpenError(text)

  /** Any other failure building the ports. */
  case Storage(text: String) extends LiveOpenError(text)

/** Live backends from storage's runtime factory (`scholarchain.storage.runtime.StoragePorts`).
  * rag builds no AWS client: the factory owns the clients and closes them with the bundle, which
  * [[Backends.close]] releases.
  *
  * Credentials: rag's runtime class path has no AWS SDK STS module (by build design), so a
  * credential source that may assume a role (`AWS_PROFILE`, or web identity through
  * `AWS_WEB_IDENTITY_TOKEN_FILE` / `AWS_ROLE_ARN`) cannot work. That is refused up front, before
  * the factory is called, with [[CredentialsMessage]]; the factory refuses the same case itself
  * (`StorageError.Unsupported`), which is mapped to the same message.
  */
object LiveBackends:
  type Factory = (Config, Map[String, String]) => Either[StorageError, StoragePorts]

  val defaultFactory: Factory = (c, env) => StoragePorts.fromConfig(c, env)

  val CredentialsMessage: String =
    "rag's live run cannot use AWS_PROFILE or web-identity credentials: the AWS SDK STS module " +
      "is deliberately not on rag's runtime class path, so a role cannot be assumed. Provide " +
      "credentials as environment variables instead, for example\n" +
      "  eval \"$(aws configure export-credentials --profile <profile> --format env)\"\n" +
      "  unset AWS_PROFILE\n" +
      "or run where an attached role supplies them (instance or task role). Then re-run."

  /** Whether `env` selects a role-assuming source while STS is missing (same rule as storage). */
  def credentialsRefused(env: Map[String, String], stsPresent: String => Boolean): Boolean =
    CredentialModules.stsNeededBecause(env).isDefined &&
      !Seq(CredentialModules.StsProfileFactory, CredentialModules.StsWebIdentityFactory)
        .forall(stsPresent)

  def open(
      config: RagRunConfig,
      env: Map[String, String],
      stsPresent: String => Boolean = CredentialModules.classPresent,
      factory: Factory = defaultFactory
  ): Either[LiveOpenError, Backends] =
    if credentialsRefused(env, stsPresent) then Left(LiveOpenError.Credentials(CredentialsMessage))
    else
      factory(config.raw, env) match
        case Right(ports) => Right(fromPorts(ports))
        case Left(StorageError.Unsupported(r)) if r.contains(CredentialModules.StsArtifact) =>
          Left(LiveOpenError.Credentials(CredentialsMessage))
        case Left(e: StorageError.InvalidRecord) =>
          Left(LiveOpenError.Configuration(s"storage configuration: ${e.describe}"))
        case Left(e) => Left(LiveOpenError.Storage(s"storage ports: ${e.describe}"))

  /** Exit code of an entry point that could not open live backends. */
  def exitCode(e: LiveOpenError): Int = e match
    case LiveOpenError.Credentials(_) => 6
    case LiveOpenError.Configuration(_) => 2
    case LiveOpenError.Storage(_) => 1

  /** Runs `body` with the opened backends and closes them afterwards, whether `body` returns or
    * throws. A failure to open is reported through `err` and mapped by [[exitCode]]; a failure to
    * close is reported and, if the body succeeded, turns the exit code into 1.
    */
  def withBackends(opened: Either[LiveOpenError, Backends], err: String => Unit)(
      body: Backends => Int
  ): Int =
    opened match
      case Left(e) =>
        err(e.message)
        exitCode(e)
      case Right(b) =>
        var code = 1
        try code = body(b)
        finally
          try b.close()
          catch
            case scala.util.control.NonFatal(e) =>
              err(s"closing storage ports failed: ${e.getClass.getSimpleName}")
              if code == 0 then code = 1
        code

  /** The rag view of storage's port bundle; closing it closes the bundle. */
  def fromPorts(p: StoragePorts): Backends =
    Backends(
      p.objects,
      p.vectors,
      p.recorder,
      p.layout,
      p.vectorsConfig,
      index => p.countVectors(index),
      () => p.close()
    )

/** In-memory backends for dry runs and tests: no AWS call, no network.
  *
  * The object store holds a local mirror of the runtime bucket (`aws s3 sync` of the
  * profile-source run prefix, run by the human): each file under `root` becomes the object whose
  * key is its path relative to `root`. The vector store declares the five indexes as Terraform
  * creates them. The ledger and artifact registry are in-memory tables.
  */
object DryRunBackends:
  def declareIndexes(store: InMemoryVectorStore, cfg: S3VectorsConfig): Unit =
    VectorDocumentType.values.foreach(t =>
      store.declare(
        IndexDescription(
          cfg.indexFor(t),
          cfg.dimension,
          cfg.distanceMetric.wire,
          VectorMetadataCodec.NonFilterableKeys.toSet,
          Some("float32"),
          Some("ENHANCED")
        )
      )
    )

  def recorder(objects: ObjectStore, layout: S3Layout): LoadRecorder =
    val tables = scala.collection.mutable.Map.empty[String, InMemoryKvTable]
    def tableFor(spec: TableSpec) = tables.getOrElseUpdate(spec.logicalName, InMemoryKvTable(spec))
    val stores = Stores.from(tableFor)
    LoadRecorder(objects, layout, stores.runLedger, stores.artifacts, () => Instant.now())

  def inMemory(objects: InMemoryObjectStore, config: RagRunConfig): Backends =
    val layout = S3Layout(config.s3.prefixes)
    val vectors = InMemoryVectorStore()
    declareIndexes(vectors, config.vectors)
    Backends(
      objects,
      vectors,
      recorder(objects, layout),
      layout,
      config.vectors,
      index => Right(VectorCount(index, vectors.count(index).toLong, 1, complete = true))
    )

  /** Loads every regular file under `root` into an in-memory store for `bucket`. */
  def mirror(root: Path, bucket: String): Either[String, InMemoryObjectStore] =
    Try {
      val store = InMemoryObjectStore(bucket)
      val files = Files.walk(root)
      try
        files.iterator().asScala.filter(Files.isRegularFile(_)).toSeq.sorted.foreach { f =>
          val key = root.relativize(f).iterator().asScala.map(_.toString).mkString("/")
          val bytes = Files.readAllBytes(f)
          val tpe =
            if key.endsWith(".json") then "application/json" else "application/x-ndjson"
          store
            .putImmutable(key, bytes, tpe)
            .left
            .foreach(e => throw IllegalStateException(e.describe))
        }
      finally files.close()
      store
    }.toEither.left.map(e => s"cannot mirror $root: ${e.getClass.getSimpleName}: ${e.getMessage}")
