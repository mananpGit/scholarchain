package scholarchain.rag.smoke

import scholarchain.rag.embedding.{
  ApiKeyLookup,
  EmbeddingModelVersion,
  JdkHttpTransport,
  VoyageClient,
  VoyageClientConfig
}
import scholarchain.rag.embedding.Embedder
import scholarchain.rag.ingest.{Backends, LiveBackends, LiveOpenError, RagRunConfig, ReportOut}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import scala.util.Try

/** Entry point of the live retrieval smoke and latency check (run by a human after ingestion).
  *
  * {{{
  * sbt "rag/runMain scholarchain.rag.smoke.SemanticSmokeMain \
  *   [--resolve res:bd69d46a=<full id>,res:f9e5fa3f=<full id>,...] \
  *   [--latency-samples 20] [--report-out <new local file>]"
  * }}}
  *
  * Loads `live-smoke-queries.conf`, embeds each anchor's stored text with `input_type = query`
  * (Voyage, key from `VOYAGE_API_KEY` only), queries each index, checks the expected neighbours,
  * and samples p50/p95/max query latency per index with storage's `QueryLatencySampler` (at most
  * 200 queries per index). It also counts the vectors of all five indexes through storage's
  * bounded, read-only `countVectors`, reporting `complete = false` counts as lower bounds.
  * Ports come from storage's runtime factory and are closed on every path. Credentials must come
  * from environment variables or an attached role, not `AWS_PROFILE`
  * ([[scholarchain.rag.ingest.LiveBackends.CredentialsMessage]]).
  *
  * Exit codes: 0 every query passed or was skipped; 1 at least one query failed, a storage
  * failure, or the `--report-out` file could not be written; 2 bad arguments, configuration or
  * spec, or a `--report-out` file that already exists (checked before any work, see
  * [[scholarchain.rag.ingest.ReportOut]]); 6 credentials refused.
  */
object SemanticSmokeMain:
  final case class Args(
      resolutions: Map[String, String],
      latencySamples: Int,
      reportOut: Option[Path]
  )

  private val Known = Set("resolve", "latency-samples", "report-out")

  def parseArgs(args: Seq[String]): Either[String, Args] =
    if args.size % 2 != 0 then Left("arguments come in --key value pairs")
    else
      val pairs = args.grouped(2).toSeq.map(p => p.head -> p(1))
      val bad = pairs.map(_._1).filterNot(k => k.startsWith("--") && Known(k.drop(2)))
      val map = pairs.map((k, v) => k.drop(2) -> v).toMap
      val resolutions = map
        .get("resolve")
        .toSeq
        .flatMap(_.split(',').toSeq)
        .map(_.strip)
        .filter(_.nonEmpty)
        .map(_.split("=", 2).toSeq)
      for
        _ <- Either.cond(bad.isEmpty, (), s"unknown argument(s): ${bad.mkString(", ")}")
        rs <- Either.cond(
          resolutions.forall(r => r.size == 2 && r(1).startsWith(r.head)),
          resolutions.map(r => r.head -> r(1)).toMap,
          "--resolve takes prefix=fullId pairs, each full ID starting with its prefix"
        )
        n <- map.get("latency-samples") match
          case None => Right(20)
          case Some(v) =>
            v.toIntOption
              .filter(x => x >= 1 && x <= SemanticSmoke.MaxLatencySamples)
              .toRight(s"--latency-samples must be 1 to ${SemanticSmoke.MaxLatencySamples}")
      yield Args(rs, n, map.get("report-out").map(Paths.get(_)))

  /** Runs the entry point and returns its exit code. `openLive` and `queryEmbedder` are seams for
    * offline tests; production uses storage's runtime factory and the Voyage client.
    */
  def execute(
      a: Args,
      env: Map[String, String],
      out: String => Unit,
      err: String => Unit,
      openLive: (RagRunConfig, Map[String, String]) => Either[LiveOpenError, Backends] = (c, e) =>
        LiveBackends.open(c, e),
      queryEmbedder: (VoyageClientConfig, ApiKeyLookup) => Embedder = (v, k) =>
        VoyageClient(v, k, JdkHttpTransport.default())
  ): Int =
    ReportOut.precheck(a.reportOut) match
      case Left(e) =>
        err(e)
        2
      case Right(_) => run(a, env, out, err, openLive, queryEmbedder)

  private def run(
      a: Args,
      env: Map[String, String],
      out: String => Unit,
      err: String => Unit,
      openLive: (RagRunConfig, Map[String, String]) => Either[LiveOpenError, Backends],
      queryEmbedder: (VoyageClientConfig, ApiKeyLookup) => Embedder
  ): Int =
    val prepared = for
      spec <- LiveSmokeSpec.load().left.map(es => s"smoke spec: ${es.mkString("; ")}")
      config <- RagRunConfig
        .load(env, RagRunConfig.secretDefault)
        .left
        .map(e => s"configuration: $e")
      voyage <- VoyageClientConfig.from(config.embedding)
      version <- EmbeddingModelVersion.forConfig(config.embedding)
      keys = ApiKeyLookup.fromEnvironment(env.get)
      _ <- Either.cond(
        keys.lookup().isDefined,
        (),
        s"${ApiKeyLookup.EnvironmentVariable} is not set in this shell"
      )
    yield (spec, config, voyage, version, keys)
    prepared match
      case Left(e) =>
        err(e)
        2
      case Right((spec, config, voyage, version, keys)) =>
        LiveBackends.withBackends(openLive(config, env), err) { b =>
          val report =
            SemanticSmoke.run(
              spec,
              a.resolutions,
              b.objects,
              b.vectors,
              b.vectorsConfig,
              queryEmbedder(voyage, keys),
              a.latencySamples,
              b.countVectors
            )
          val json = ujson.write(report.toJson(version.value), indent = 2)
          out(json)
          val written = ReportOut.write(a.reportOut, json)
          written.left.foreach(err)
          if written.isLeft || report.failed > 0 then 1 else 0
        }

  def main(args: Array[String]): Unit =
    val code = parseArgs(args.toSeq) match
      case Left(e) =>
        System.err.println(s"SemanticSmokeMain: $e")
        2
      case Right(a) =>
        execute(a, sys.env, println(_), m => System.err.println(s"SemanticSmokeMain: $m"))
    sys.exit(code)
