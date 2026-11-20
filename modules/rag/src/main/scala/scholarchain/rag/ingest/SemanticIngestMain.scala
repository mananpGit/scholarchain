package scholarchain.rag.ingest

import scholarchain.core.config.ConfigKeys
import scholarchain.rag.embedding.{
  ApiKeyLookup,
  EmbeddingModelVersion,
  JdkHttpTransport,
  VoyageClient,
  VoyageClientConfig
}
import scholarchain.storage.fakes.DeterministicTextEmbedder
import scholarchain.storage.ingest.{EnqueueRequest, IngestOptions, ProfileSourceType}
import scholarchain.storage.ports.TextEmbedder
import scholarchain.storage.retry.{JitterSource, Sleeper}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import scala.util.Try

/** Entry point of the Phase 8 semantic ingestion (run by a human, never by sbt check).
  *
  * {{{
  * sbt "rag/runMain scholarchain.rag.ingest.SemanticIngestMain \
  *   --profile-source-manifest s3://<runtime-bucket>/semantic-context/profile-source/run-<hex>/source-manifest.json \
  *   --git-commit <40 hex> \
  *   [--types all | researcher-facts,community-facts,work-facts,collaboration-path-facts,topic-institution-facts] \
  *   [--shard-size 200] [--max-shards-per-invocation <n>] [--retry-generation 0] \
  *   [--dry-run true --local-root <local mirror of the runtime bucket> [--dry-run-embed true]] \
  *   [--allow-below-minimum-units false] [--report-out <new local file>]"
  * }}}
  *
  * `--dry-run` defaults to `true`. A dry run reads the profile-source run from a local mirror,
  * renders, enqueues into an in-memory store and (unless `--dry-run-embed false`) runs storage's
  * ingestion driver with a deterministic offline embedder into an in-memory vector store: no
  * Voyage and no AWS call. A live run (`--dry-run false`) needs `VOYAGE_API_KEY` in the shell
  * and AWS credentials as environment variables or an attached role (not `AWS_PROFILE`, see
  * [[LiveBackends.CredentialsMessage]]); its ports come from storage's runtime factory and are
  * closed when the run ends, on every path.
  *
  * `--report-out` must name a new file in an existing directory; this is checked before any work
  * (exit 2), and a failed final write exits 1 ([[ReportOut]]).
  *
  * Exit codes: 0 done; 1 runtime failure or report not written; 2 bad arguments or
  * configuration, or an existing `--report-out` file; 3 shortfall below
  * the minimum unit count; 5 the ingest ran but did not complete (dead-lettered or pending
  * shards, or a fatal embedding error); 6 credentials refused (a role-assuming source such as
  * `AWS_PROFILE`). Code 4 is no longer used.
  */
object SemanticIngestMain:
  val ExitOk = 0
  val ExitFailure = 1
  val ExitUsage = 2
  val ExitShortfall = 3
  val ExitIncomplete = 5
  val ExitCredentials = 6

  val DryRunVectorBucket: String = "scholarchain-dry-run-vectors"

  final case class Args(
      manifestUri: String,
      types: Seq[ProfileSourceType],
      shardSize: Int,
      maxShardsPerInvocation: Int,
      retryGeneration: Int,
      gitCommit: String,
      dryRun: Boolean,
      dryRunEmbed: Boolean,
      localRoot: Option[Path],
      allowBelowMinimum: Boolean,
      reportOut: Option[Path]
  )

  private val CommitRule = "^[0-9a-f]{40}$".r
  private val Known = Set(
    "profile-source-manifest",
    "types",
    "shard-size",
    "max-shards-per-invocation",
    "retry-generation",
    "git-commit",
    "dry-run",
    "dry-run-embed",
    "local-root",
    "allow-below-minimum-units",
    "report-out"
  )

  def parseTypes(s: String): Either[String, Seq[ProfileSourceType]] =
    if s == "all" then Right(ProfileSourceType.values.toSeq)
    else
      val parts = s.split(',').toSeq.map(_.strip).filter(_.nonEmpty)
      val parsed = parts.map(p => ProfileSourceType.fromWire(p).toRight(p))
      val bad = parsed.collect { case Left(p) => p }
      if parts.isEmpty then Left("--types is empty")
      else if bad.nonEmpty then
        Left(
          s"--types: unknown ${bad.mkString(", ")}; use all or " +
            ProfileSourceType.values.map(_.wire).mkString(",")
        )
      else Right(parsed.collect { case Right(t) => t }.distinct)

  def parseArgs(args: Seq[String]): Either[String, Args] =
    if args.size % 2 != 0 then Left("arguments come in --key value pairs")
    else
      val pairs = args.grouped(2).toSeq.map(p => p.head -> p(1))
      val bad = pairs.map(_._1).filterNot(k => k.startsWith("--") && Known(k.drop(2)))
      val map = pairs.map((k, v) => k.drop(2) -> v).toMap
      def need(k: String) = map.get(k).toRight(s"missing --$k")
      def int(k: String, d: Int, min: Int) = map.get(k) match
        case None => Right(d)
        case Some(v) => v.toIntOption.filter(_ >= min).toRight(s"--$k must be an integer >= $min")
      def bool(k: String, d: Boolean) = map.get(k) match
        case None => Right(d)
        case Some("true") => Right(true)
        case Some("false") => Right(false)
        case Some(_) => Left(s"--$k must be true or false")
      for
        _ <- Either.cond(bad.isEmpty, (), s"unknown argument(s): ${bad.mkString(", ")}")
        uri <- need("profile-source-manifest").filterOrElse(
          u => u.startsWith("s3://") && u.endsWith("/source-manifest.json"),
          "--profile-source-manifest must be an s3:// URI ending in /source-manifest.json"
        )
        git <- need("git-commit").filterOrElse(CommitRule.matches, "--git-commit must be 40 hex")
        types <- parseTypes(map.getOrElse("types", "all"))
        shard <- int("shard-size", EnqueueRequest.DefaultMaxDocumentsPerShard, 1).filterOrElse(
          _ <= EnqueueRequest.MaxDocumentsPerShardCap,
          s"--shard-size must be at most ${EnqueueRequest.MaxDocumentsPerShardCap}"
        )
        maxShards <- int("max-shards-per-invocation", Int.MaxValue, 1)
        gen <- int("retry-generation", 0, 0)
        dry <- bool("dry-run", true)
        dryEmbed <- bool("dry-run-embed", true)
        allow <- bool("allow-below-minimum-units", false)
        root = map.get("local-root").map(Paths.get(_))
        _ <- Either.cond(!dry || root.isDefined, (), "--dry-run true needs --local-root")
        _ <- Either.cond(dry || root.isEmpty, (), "--local-root is only for --dry-run true")
      yield Args(
        uri,
        types,
        shard,
        maxShards,
        gen,
        git,
        dry,
        dryEmbed,
        root,
        allow,
        map.get("report-out").map(Paths.get(_))
      )

  def bucketOf(uri: String): String = uri.stripPrefix("s3://").takeWhile(_ != '/')

  /** The embedder a dry run uses: deterministic and offline, with the live model version and the
    * live batch limits, so counts and run IDs match what a live run would see.
    */
  def dryRunEmbedder(config: RagRunConfig): Either[String, TextEmbedder] =
    for
      version <- EmbeddingModelVersion.forConfig(config.embedding)
      voyage <- VoyageClientConfig.from(config.embedding)
    yield DeterministicTextEmbedder(
      modelVersion = version.value,
      dimension = config.embedding.dimension,
      maxBatchSize = voyage.maxBatchSize,
      maxBatchCharacters = VoyageTextEmbedder.characterLimit(voyage),
      provider = "dry-run-deterministic"
    )

  /** Runs the entry point and returns its exit code. `out` gets the JSON report, `err` messages. */
  def execute(
      a: Args,
      env: Map[String, String],
      out: String => Unit,
      err: String => Unit,
      openLive: (RagRunConfig, Map[String, String]) => Either[LiveOpenError, Backends] = (c, e) =>
        LiveBackends.open(c, e)
  ): Int = ReportOut.precheck(a.reportOut) match
    case Left(e) =>
      err(e)
      ExitUsage
    case Right(_) => run(a, env, out, err, openLive)

  private def run(
      a: Args,
      env: Map[String, String],
      out: String => Unit,
      err: String => Unit,
      openLive: (RagRunConfig, Map[String, String]) => Either[LiveOpenError, Backends]
  ): Int =
    val bucket = bucketOf(a.manifestUri)
    val defaults =
      if a.dryRun then
        RagRunConfig.secretDefault ++ Map(
          ConfigKeys.S3Bucket.envVar -> bucket,
          ConfigKeys.S3VectorsBucket.envVar -> DryRunVectorBucket
        )
      else RagRunConfig.secretDefault
    RagRunConfig.load(env, defaults) match
      case Left(e) =>
        err(s"configuration: $e")
        ExitUsage
      case Right(config) if config.s3.bucket != bucket =>
        err(s"the manifest is not in the configured runtime bucket ${config.s3.bucket}")
        ExitUsage
      case Right(config) =>
        val options = IngestOptions(
          maxShardsPerInvocation = a.maxShardsPerInvocation,
          retryGeneration = a.retryGeneration,
          writeRatePerSecond = if a.dryRun then 1.0e6 else IngestOptions().writeRatePerSecond
        )
        val req = SemanticIngestRequest(
          a.manifestUri,
          a.types,
          a.shardSize,
          a.gitCommit,
          options,
          allowBelowMinimum = a.allowBelowMinimum,
          embed = !a.dryRun || a.dryRunEmbed,
          chunking = config.chunking
        )
        if a.dryRun then
          given Sleeper = _ => ()
          given JitterSource = JitterSource.fixed(0.0)
          val prepared = for
            embedder <- dryRunEmbedder(config)
            objects <- DryRunBackends.mirror(a.localRoot.get, bucket)
          yield (embedder, DryRunBackends.inMemory(objects, config))
          prepared match
            case Left(e) =>
              err(e)
              ExitUsage
            case Right((embedder, backends)) =>
              finish(
                a,
                req,
                SemanticIngest.run(req, backends, embedder),
                embedder,
                "dry-run",
                out,
                err
              )
        else
          VoyageClientConfig.from(config.embedding) match
            case Left(e) =>
              err(s"embedding configuration: $e")
              ExitUsage
            case Right(voyage) =>
              val keys = ApiKeyLookup.fromEnvironment(env.get)
              if keys.lookup().isEmpty then
                err(s"${ApiKeyLookup.EnvironmentVariable} is not set in this shell")
                ExitUsage
              else
                LiveBackends.withBackends(openLive(config, env), err) { backends =>
                  given Sleeper = Sleeper.real
                  given JitterSource = JitterSource.random()
                  val embedder = VoyageTextEmbedder.forConfig(
                    VoyageClient(voyage, keys, JdkHttpTransport.default()),
                    voyage
                  )
                  finish(
                    a,
                    req,
                    SemanticIngest.run(req, backends, embedder),
                    embedder,
                    "live",
                    out,
                    err
                  )
                }

  private def finish(
      a: Args,
      req: SemanticIngestRequest,
      result: Either[SemanticIngestFailure, SemanticIngestResult],
      embedder: TextEmbedder,
      mode: String,
      out: String => Unit,
      err: String => Unit
  ): Int =
    result match
      case Left(f @ SemanticIngestFailure.Shortfall(render, min)) =>
        val json = ujson.write(
          ujson.Obj(
            "kind" -> "scholarchain-semantic-ingest-report",
            "mode" -> mode,
            "embeddingModelVersion" -> embedder.modelVersion,
            "units" -> SemanticIngestJson.counts(render, min, a.allowBelowMinimum),
            "failure" -> f.message
          ),
          indent = 2
        )
        out(json)
        err(f.message)
        ReportOut.write(a.reportOut, json).left.foreach(err)
        ExitShortfall
      case Left(f) =>
        err(f.message)
        ExitFailure
      case Right(res) =>
        val json = ujson.write(SemanticIngestJson.result(res, req, embedder, mode), indent = 2)
        out(json)
        val written = ReportOut.write(a.reportOut, json)
        written.left.foreach(err)
        if written.isLeft then ExitFailure
        else if res.ingest.exists(!_.complete) then
          err(s"ingest incomplete: ${res.ingest.flatMap(_.failure).getOrElse("pending shards")}")
          ExitIncomplete
        else ExitOk

  def main(args: Array[String]): Unit =
    val code = parseArgs(args.toSeq) match
      case Left(e) =>
        System.err.println(s"SemanticIngestMain: $e")
        ExitUsage
      case Right(a) =>
        execute(a, sys.env, println(_), m => System.err.println(s"SemanticIngestMain: $m"))
    sys.exit(code)
