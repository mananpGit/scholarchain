package scholarchain.services.runtime

import com.typesafe.config.Config
import scholarchain.core.config.*
import scholarchain.rag.embedding.{
  ApiKey,
  ApiKeyLookup,
  JdkHttpTransport,
  VoyageClient,
  VoyageClientConfig
}
import scholarchain.rag.llm.{
  AnthropicMessagesClient,
  AnthropicSettings,
  JdkLlmTransport,
  LlmKeySource
}
import scholarchain.rag.workflow.{CollaborationWorkflow, WorkflowSettings, WorkflowStores}
import scholarchain.services.api.{ServicesApp, ServicesPorts}
import scholarchain.services.app.*
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{Item, ObjectStore, SecretSource, WriteOutcome}
import scholarchain.storage.ports.collab.QueryAuditStore
import scholarchain.storage.runtime.{RequestPathPort, RequestPathReads}
import scholarchain.storage.secretsmanager.SecretsManagerSecretSource
import scholarchain.storage.snapshot.{SnapshotCollaboration, SnapshotLimits, SnapshotManifest}

import java.nio.file.{Files, Path}

/** Every configuration section the runtime reads, loaded section by section (so unrelated
  * placeholders, for example the batch-only bridge or entity-resolution keys, do not block it).
  */
final case class RuntimeConfig(
    services: ServicesConfig,
    aws: AwsConfig,
    requestPath: RequestPathConfig,
    s3: S3Config,
    neptune: NeptuneConfig,
    tables: DynamoDbTables,
    vectors: S3VectorsConfig,
    embedding: EmbeddingConfig,
    anthropic: AnthropicSettings
)

object RuntimeConfig:
  /** Error texts name keys, never values (core's readers guarantee this). */
  def from(c: Config): Either[List[String], RuntimeConfig] =
    def s[A](e: Either[List[ConfigError], A]) = e.left.map(_.map(_.toString))
    val parts = (
      s(ServicesConfig.from(c)),
      s(AwsConfig.from(c)),
      s(RequestPathConfig.from(c)),
      s(S3Config.from(c)),
      s(NeptuneConfig.from(c)),
      s(DynamoDbTables.from(c)),
      s(S3VectorsConfig.from(c)),
      s(EmbeddingConfig.from(c)),
      AnthropicSettings.fromConfig(c)
    )
    parts match
      case (
            Right(a),
            Right(b),
            Right(cc),
            Right(d),
            Right(e),
            Right(f),
            Right(g),
            Right(h),
            Right(i)
          ) if i.validate.isEmpty =>
        Right(RuntimeConfig(a, b, cc, d, e, f, g, h, i))
      case (a, b, cc, d, e, f, g, h, i) =>
        Left(
          List(a, b, cc, d, e, f, g, h, i).flatMap(_.left.toSeq.flatten) ++
            i.toOption.toList.flatMap(_.validate.map(v => s"rag.generation-model-id / llm: $v"))
        )

/** Startup checks of the timeout contract. */
object TimeoutPolicy:
  /** The REST/job timeout must exceed the workflow worst case of the settings **actually built**
    * (`WorkflowSettings.forRequestPath(rp).worstCaseMillis`), not only core's mirror of the
    * formula (`ServicesConfig.workflowWorstCase`), so a change in rag that the mirror misses still
    * stops startup. Also: the mirror must agree, the sync window must be below the request
    * timeout, and the graph call timeout below it.
    */
  def check(services: ServicesConfig, settings: WorkflowSettings): Either[List[String], Unit] =
    val worst = settings.worstCaseMillis
    val timeout = services.requestTimeout.toMillis
    val problems = List(
      Option.when(timeout <= worst)(
        s"services.query.request-timeout (${timeout} ms) must exceed the workflow worst case " +
          s"(${worst} ms) of the settings built from storage.request-path"
      ),
      Option.when(services.syncWindow.toMillis >= timeout)(
        "services.query.sync-window must be below services.query.request-timeout"
      ),
      Option.when(services.graph.callTimeout.toMillis >= timeout)(
        "services.graph.call-timeout must be below services.query.request-timeout"
      )
    ).flatten
    if problems.isEmpty then Right(()) else Left(problems)

  /** Whether core's mirror of the worst-case formula agrees with rag's (logged when not). */
  def mirrorAgrees(rp: RequestPathConfig, settings: WorkflowSettings): Boolean =
    ServicesConfig.workflowWorstCase(rp).toMillis == settings.worstCaseMillis

/** The audit store used while no QueryAudit store is wired. Every write fails, so the workflow
  * abstains with `AUDIT_UNAVAILABLE` (503): no answer is served without its audit.
  */
object UnconfiguredQueryAudit extends QueryAuditStore:
  def put(item: Item): Either[StorageError, WriteOutcome] =
    Left(StorageError.Unsupported("no QueryAudit store is wired"))

/** Loads the collaboration snapshot named by `services.collaboration-snapshot.manifest-uri`. */
object SnapshotLoader:
  /** From S3, through storage's bounded request-path object store. */
  def fromS3(objects: ObjectStore, key: String): Either[StorageError, SnapshotCollaboration] =
    SnapshotCollaboration.load(objects, key)

  /** The longest common prefix of `keys` that ends with `/`. */
  def commonDirectory(keys: Seq[String]): String =
    if keys.isEmpty then ""
    else
      val common = keys.reduce((a, b) => a.zip(b).takeWhile(_ == _).map(_._1).mkString)
      common.take(common.lastIndexOf('/') + 1)

  /** From a local copy of one snapshot run directory (LOCAL runs). The manifest is the run
    * directory's `snapshot-manifest.json`; each part key is resolved below that directory by its
    * path relative to the parts' common prefix (the S3 run prefix), so the local tree mirrors the
    * S3 layout. The files are served by this module's read-only [[LocalObjectStore]] (review m10:
    * no storage test fake in production) and loaded through storage's validating
    * `SnapshotCollaboration.load` (sizes before download, SHA-256, run prefix, counts).
    *
    * Every file-system failure (missing file, unreadable file, an invalid path, a security
    * refusal) is a typed `InvalidRecord` naming the failure class only, never the path
    * (review m7).
    */
  def fromLocal(
      path: String,
      limits: SnapshotLimits = SnapshotLimits.Default
  ): Either[StorageError, SnapshotCollaboration] =
    def fail(r: String) = Left(StorageError.InvalidRecord("CollaborationSnapshot", List(r)))
    try
      val manifest = Path.of(path)
      val dir = manifest.getParent
      // Gap 25: one bounded, no-follow read of the opened file, instead of a size check followed
      // by an unbounded read of whatever the path names by then.
      val read =
        if dir == null then LocalObjectStore.Read.Absent
        else LocalObjectStore.readBounded(manifest, limits.maxPartBytes)
      read match
        case LocalObjectStore.Read.Absent => fail("the local manifest file does not exist")
        case LocalObjectStore.Read.Over(_) => fail("manifest is too large")
        case LocalObjectStore.Read.Bytes(bytes) =>
          SnapshotManifest.parse(bytes).flatMap { m =>
            val prefix = commonDirectory(m.parts.map(_.key))
            if m.parts.isEmpty || !m.parts
                .forall(p => LocalObjectStore.relativeOk(p.key.drop(prefix.length)))
            then fail("local snapshot part keys must lie below one run directory")
            else
              val key = prefix + SnapshotManifest.FileName
              SnapshotCollaboration.load(
                LocalObjectStore(dir, prefix, key, limits.maxPartBytes),
                key,
                limits
              )
          }
    catch
      case e: (java.io.IOException | java.nio.file.InvalidPathException | SecurityException |
            java.io.UncheckedIOException) =>
        fail(s"the local snapshot could not be read (${e.getClass.getSimpleName})")

/** Everything composition has built that must be closed: ports, clients, servers, executors.
  * Closing is idempotent, in reverse order of building, and never throws (review m-10).
  */
final class Resources:
  private val items = scala.collection.mutable.ArrayBuffer.empty[(String, () => Unit)]
  private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

  /** Registers `a` and returns it. */
  def add[A](name: String, a: A)(close: A => Unit): A = synchronized {
    items += name -> (() => close(a))
    a
  }

  def closeable[A <: AutoCloseable](name: String, a: A): A = add(name, a)(_.close())

  def names: Seq[String] = synchronized(items.map(_._1).toSeq)

  def closeAll(): Unit =
    if closed.compareAndSet(false, true) then
      synchronized(items.reverse.toSeq).foreach((_, c) => scala.util.Try(c()))

object Resources:
  /** Runs `body` with a fresh [[Resources]]; on `Left` or on an exception (for example a
    * `BindException` from the HTTP server) everything built so far is closed and a typed error
    * naming only the exception class is returned.
    */
  def guarded[A](body: Resources => Either[List[String], A]): Either[List[String], A] =
    val res = Resources()
    val out =
      try body(res)
      catch
        case scala.util.control.NonFatal(e) =>
          Left(List(s"the runtime could not be composed (${e.getClass.getSimpleName})"))
    if out.isLeft then res.closeAll()
    out

/** The composed runtime: the application, its HTTP server and everything to close. */
final class ServicesRuntime(
    val app: ServicesApp,
    val server: scholarchain.services.http.JdkHttpServer,
    resources: Resources
):
  def start(): Unit = server.start()

  /** Stops the server, the application and every client and port (idempotent). */
  def stop(): Unit = resources.closeAll()

/** The composition root of the runtime modules (core, storage, rag). Builds every AWS client
  * only through storage's request-path factories, every model client through rag, and the REST
  * application over them. Never touches hadoop, spark, entity-resolution, or storage's batch
  * loader.
  */
object ServicesRuntime:
  private val log = org.slf4j.LoggerFactory.getLogger(classOf[ServicesRuntime])

  /** Rotation interval of the service API key and cache time of the embedding key. */
  val KeyRefreshMillis: Long = 5 * 60 * 1000L

  private def built[A](what: String)(e: Either[StorageError, A]): Either[List[String], A] =
    e.left.map(err => List(s"$what could not be built (${FailureKinds.of(err)})"))

  /** The readiness check of the collaboration snapshot, with its own messages (review m-7). */
  def snapshotCheck(snapshot: Either[StorageError, SnapshotCollaboration]): ReadinessCheck =
    ReadinessCheck.of("collaboration-snapshot")(
      snapshot.fold(
        e => (false, FailureKinds.snapshot(e)),
        s => (s.directoryCount > 0, s"${s.directoryCount} directory entries")
      )
    )

  /** The audit wiring for the configured table, through storage's `RequestPathReads.queryAudit`
    * (building it makes no network call). The port is registered with `res` so it is closed at
    * shutdown and on a failed startup.
    */
  def auditFor(
      table: Option[String],
      res: Resources,
      build: String => Either[StorageError, RequestPathPort[QueryAuditStore]]
  ): (AuditWiring, Option[QueryAuditStore]) =
    AuditWiring.resolve(table, name => build(name).map(p => res.closeable("query-audit", p).port))

  /** [[compose]] under [[Resources.guarded]]: a failed or throwing startup closes every client
    * and port already built (review m-10) and reports a typed error (review m7).
    */
  def build(rc: RuntimeConfig): Either[List[String], ServicesRuntime] =
    Resources.guarded(compose(rc, _))

  private def compose(rc: RuntimeConfig, res: Resources): Either[List[String], ServicesRuntime] =
    val rp = rc.requestPath
    // Always from the loaded request path, never from defaults.
    val settings = WorkflowSettings.forRequestPath(rp)
    if !TimeoutPolicy.mirrorAgrees(rp, settings) then
      log.warn("core's workflow worst-case mirror differs from rag's; the built value is used")
    def port[P](what: String)(e: Either[StorageError, RequestPathPort[P]]) =
      built(what)(e).map(p => res.closeable(what, p))
    for
      _ <- TimeoutPolicy.check(rc.services, settings)
      voyage <- VoyageClientConfig.from(rc.embedding).left.map(e => List(s"embedding: $e"))
      secrets <- built("the Secrets Manager source")(
        SecretsManagerSecretSource.runtime(rc.aws, rp)
      ).map(s => res.closeable("secrets", s))
      graph <- port("the graph reader")(RequestPathReads.graphReader(rc.aws, rc.neptune, rp))
      metrics <- port("the metric cache")(RequestPathReads.metricCache(rc.aws, rc.tables, rp))
      links <- port("the entity-link cache")(RequestPathReads.entityLinks(rc.aws, rc.tables, rp))
      vectors <- port("the vector store")(RequestPathReads.vectorStore(rc.aws, rc.vectors, rp))
      objects <- port("the object store")(RequestPathReads.objects(rc.aws, rc.s3, rp))
    yield
      val apiKeys = SecretApiKeyProvider(secrets, rc.services.apiKeySecretId)
      if !apiKeys.refresh() then log.warn(apiKeys.problem.getOrElse("API key unavailable"))

      val snapshot: Either[StorageError, SnapshotCollaboration] =
        rc.services.snapshotManifest match
          case SnapshotManifestLocation.S3(bucket, key) if bucket == rc.s3.bucket =>
            SnapshotLoader.fromS3(objects.port, key)
          case SnapshotManifestLocation.S3(bucket, key) =>
            RequestPathReads
              .objects(rc.aws, rc.s3.copy(bucket = bucket), rp)
              .map(p => res.closeable("snapshot objects", p))
              .flatMap(p => SnapshotLoader.fromS3(p.port, key))
          case SnapshotManifestLocation.LocalFile(p) => SnapshotLoader.fromLocal(p)
      snapshot.left.foreach(e => log.warn(FailureKinds.snapshot(e)))

      val (auditWiring, auditStore) = auditFor(
        rc.services.queryAuditTable,
        res,
        name => RequestPathReads.queryAudit(rc.aws, name, rp)
      )
      auditWiring match
        case AuditWiring.Wired => ()
        case other => log.warn(s"queries are refused: ${AuditWiring.check(other).check().detail}")

      val llm = AnthropicMessagesClient(
        rc.anthropic,
        LlmKeySource.fromSecretSource(secrets),
        JdkLlmTransport.default()
      )
      val embedder = VoyageClient(
        voyage,
        SecretKeyLookup(secrets, rc.embedding.apiKeySecretId, KeyRefreshMillis),
        JdkHttpTransport.default()
      )
      val runner = snapshot.toOption.map { snap =>
        val stores = WorkflowStores(
          graph.port,
          metrics.port,
          links.port,
          vectors.port,
          objects.port,
          rc.vectors.indexes,
          rc.vectors.distanceMetric,
          snap,
          snap,
          snap,
          None,
          auditStore.getOrElse(UnconfiguredQueryAudit)
        )
        // requestPath = Some(rp): the workflow refuses settings not derived from it.
        WorkflowQueryRunner(
          CollaborationWorkflow(stores, llm, embedder, settings, requestPath = Some(rp)),
          settings
        )
      }
      val checks = Seq(
        snapshotCheck(snapshot),
        ReadinessCheck.of("llm")(
          (
            rc.anthropic.secretIdProblem.isEmpty,
            rc.anthropic.secretIdProblem.fold("configured")(_ =>
              "the LLM key secret ID is not configured"
            )
          )
        )
      )
      val app = res.add(
        "application",
        ServicesApp(
          rc.services,
          ServicesPorts(runner, graph.port, apiKeys, checks, audit = auditWiring)
        )
      )(_.shutdown())
      val refresher = res.add(
        "api-key refresher",
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r =>
          val t = Thread(r, "scholarchain-api-key-refresh")
          t.setDaemon(true)
          t
        )
      )(_.shutdownNow(): Unit)
      refresher.scheduleWithFixedDelay(
        () => { apiKeys.refresh(); () },
        KeyRefreshMillis,
        KeyRefreshMillis,
        java.util.concurrent.TimeUnit.MILLISECONDS
      )
      // Binding happens here; a BindException closes everything built above.
      val server = res.add(
        "http server",
        scholarchain.services.http.JdkHttpServer(
          app.handle,
          app.router.refuse,
          rc.services.host,
          rc.services.port,
          rc.services.maxRequestBodyBytes
        )
      )(_.stop())
      ServicesRuntime(app, server, res)

/** Entry point of the services image (`java -jar app.jar`). Configuration comes only from
  * core's loader: declared environment variables and the optional external HOCON file
  * (`SCHOLARCHAIN_CONFIG_FILE`); secrets only from Secrets Manager. Exit code 2 on a
  * configuration or composition error (keys and failure classes are printed, never values).
  */
object ServicesMain:
  /** Slow-client bounds of the JDK HTTP server, in seconds, unless already set. */
  private def serverLimits(services: ServicesConfig): Unit =
    def set(k: String, v: String) = if System.getProperty(k) == null then System.setProperty(k, v)
    set("sun.net.httpserver.maxReqTime", "30")
    set(
      "sun.net.httpserver.maxRspTime",
      math.max(30L, services.requestTimeout.toSeconds + 15).toString
    )
    set("sun.net.httpserver.idleInterval", "30")

  /** Loads, composes and starts the runtime. Every failure, including an exception while
    * starting (for example a port already in use), is a list of typed lines naming keys or
    * failure classes only (review m7).
    */
  def startup(env: Map[String, String]): Either[List[String], ServicesRuntime] =
    val readFile: String => Either[String, String] = p =>
      try Right(Files.readString(Path.of(p)))
      catch case scala.util.control.NonFatal(e) => Left(e.getClass.getSimpleName)
    try
      for
        c <- ConfigLoader.load(env, readFile).left.map(_.map(_.toString))
        rc <- RuntimeConfig.from(c)
        _ = serverLimits(rc.services)
        rt <- ServicesRuntime.build(rc)
        started <-
          try
            rt.start()
            Right(rt)
          catch
            case scala.util.control.NonFatal(e) =>
              // Review m-10: a failed start closes every client and port already built.
              rt.stop()
              Left(List(s"startup failed (${e.getClass.getSimpleName})"))
      yield started
    catch
      case scala.util.control.NonFatal(e) =>
        Left(List(s"startup failed (${e.getClass.getSimpleName})"))

  def main(args: Array[String]): Unit =
    startup(sys.env) match
      case Left(errors) =>
        System.err.println("scholarchain-services: startup refused:")
        errors.foreach(e => System.err.println(s"  - $e"))
        sys.exit(2)
      case Right(rt) =>
        Runtime.getRuntime.addShutdownHook(Thread(() => rt.stop()))
        System.err.println(s"scholarchain-services: listening on ${rt.server.address}")
