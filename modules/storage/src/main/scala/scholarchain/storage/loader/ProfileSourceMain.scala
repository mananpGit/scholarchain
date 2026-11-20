package scholarchain.storage.loader

import scholarchain.core.config.{AwsConfig, ConfigLoader, DynamoDbTables, S3Config}
import scholarchain.core.model.TimeWindow
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{AwsClients, CredentialModules}
import scholarchain.storage.dynamodb.{DynamoKvTable, Stores, TableSchemas}
import scholarchain.storage.phase6.ExportManifest
import scholarchain.storage.ports.NeptuneSubsetPolicy
import scholarchain.storage.provenance.LoadRecorder
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.s3.{S3Layout, S3ObjectStore}

import java.nio.file.{Files, Path, Paths}
import scala.util.{Try, Using}

/** Entry point of the profile-source extraction (run by a human; it writes to the runtime bucket
  * and the RunLedger/ArtifactRegistry tables through the runtime role's credentials).
  *
  * {{{
  * SCHOLARCHAIN_CONFIG_FILE=<config> AWS_PROFILE=<loader profile> \
  * sbt "storage/runMain scholarchain.storage.loader.ProfileSourceMain \
  *   --export-root <local dir synced from the Round 4 export prefix> \
  *   --export-manifest <export-manifest.json> \
  *   --actual-export-uri s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export \
  *   --dataset-id <dataset ids joined with +> --git-commit <40 hex> \
  *   --mode subset --subset-dir <NeptunePrepMain --out dir> [--subset-label neptune-subset] \
  *   [--max-records-per-shard 5000] [--top-k 10] [--max-authors 25] \
  *   [--windows 1000-2027,2011-2015,2016-2020,2021-2025] --dry-run false"
  * }}}
  *
  * `--mode full` extracts the whole primary role instead (no `--subset-dir`); see
  * STORAGE-DESIGN.md section 16 for its memory needs. The default is a dry run (`--dry-run`
  * absent or `true`): it parses the arguments, reads the slice and the manifest, and stops before
  * building any AWS client. Only `--dry-run false` writes. Unknown or repeated flags and any other
  * `--dry-run` value exit with code 2.
  */
object ProfileSourceMain:
  final case class Args(
      exportRoot: String,
      exportManifest: Path,
      actualExportUri: String,
      datasetId: String,
      gitCommit: String,
      mode: String,
      subsetDir: Option[Path],
      subsetLabel: String,
      maxRecordsPerShard: Int,
      topK: Int,
      maxAuthors: Int,
      windows: Seq[TimeWindow],
      dryRun: Boolean
  )

  /** Every flag `parseArgs` accepts (without the leading `--`). */
  val KnownFlags: Set[String] = Set(
    "export-root",
    "export-manifest",
    "actual-export-uri",
    "dataset-id",
    "git-commit",
    "mode",
    "subset-dir",
    "subset-label",
    "max-records-per-shard",
    "top-k",
    "max-authors",
    "windows",
    "dry-run"
  )

  /** Pure argument parser (no file, no AWS). Strict:
    *   - arguments come in `--flag value` pairs; a token that is not `--<known flag>` in a flag
    *     position, an unknown flag, or a repeated flag is refused;
    *   - `--dry-run` accepts exactly `true` or `false`; **absent means `true`**, so a live run
    *     needs an explicit `--dry-run false`.
    * `main` exits with code 2 on any refusal.
    */
  def parseArgs(args: Seq[String]): Either[String, Args] =
    if args.size % 2 != 0 then Left("arguments come in --key value pairs")
    else
      val raw = args.grouped(2).map(p => (p(0), p(1))).toSeq
      val badToken = raw.collectFirst { case (k, _) if !k.startsWith("--") => k }
      val keys = raw.map(_._1.drop(2))
      val unknown = keys.filterNot(KnownFlags).distinct
      val repeated = keys.diff(keys.distinct).distinct
      val pairs = raw.map((k, v) => k.drop(2) -> v).toMap
      val dryRun: Either[String, Boolean] = pairs.get("dry-run") match
        case None | Some("true") => Right(true)
        case Some("false") => Right(false)
        case Some(other) => Left(s"--dry-run must be true or false, not '$other'")
      if badToken.isDefined then Left(s"expected a --flag, got '${badToken.get}'")
      else if unknown.nonEmpty then
        Left(s"unknown flag(s): ${unknown.map("--" + _).mkString(", ")}")
      else if repeated.nonEmpty then
        Left(s"repeated flag(s): ${repeated.map("--" + _).mkString(", ")}")
      else parseKnown(pairs, dryRun)

  private def parseKnown(
      pairs: Map[String, String],
      dryRun: Either[String, Boolean]
  ): Either[String, Args] =
    def need(k: String) = pairs.get(k).toRight(s"missing --$k")
    def int(k: String, d: Int) = pairs
      .get(k)
      .fold[Either[String, Int]](Right(d))(v => v.toIntOption.toRight(s"--$k must be an integer"))
    val windows: Either[String, Seq[TimeWindow]] = pairs.get("windows") match
      case None => Right(NeptuneSubsetPolicy.Default.windows)
      case Some(w) =>
        w.split(',').toSeq.foldLeft[Either[String, Vector[TimeWindow]]](Right(Vector.empty)) {
          (acc, s) =>
            acc.flatMap(v =>
              scholarchain.storage.ingest.ProfileSourceManifest.windowOf(s).map(v :+ _)
            )
        }
    for
      root <- need("export-root")
      man <- need("export-manifest")
      actual <- need("actual-export-uri")
      ds <- need("dataset-id")
      git <- need("git-commit")
      mode <- need("mode").filterOrElse(
        m => m == "full" || m == "subset",
        "--mode must be full or subset"
      )
      subset = pairs.get("subset-dir").map(Paths.get(_))
      _ <- Either.cond(
        mode == "full" || subset.isDefined,
        (),
        "--mode subset needs --subset-dir"
      )
      mx <- int("max-records-per-shard", 5000)
      k <- int("top-k", 10)
      ma <- int("max-authors", 25)
      ws <- windows
      dry <- dryRun
    yield Args(
      root,
      Paths.get(man),
      actual,
      ds,
      git,
      mode,
      subset,
      pairs.getOrElse("subset-label", "neptune-subset"),
      mx,
      k,
      ma,
      ws,
      dry
    )

  def request(a: Args): Either[StorageError, ProfileSourceRequest] =
    val slice = a.subsetDir match
      case Some(d) if a.mode == "subset" => ProfileSlice.fromNeptunePrep(d, a.subsetLabel)
      case _ => Right(ProfileSlice.Full)
    slice.flatMap { s =>
      try
        Right(
          ProfileSourceRequest(
            s,
            a.datasetId,
            a.gitCommit,
            a.actualExportUri,
            a.windows,
            a.maxRecordsPerShard,
            a.topK,
            a.maxAuthors
          )
        )
      catch case e: IllegalArgumentException => Left(StorageError.Unsupported(e.getMessage))
    }

  def main(args: Array[String]): Unit =
    def die(code: Int, msg: String): Nothing =
      System.err.println(s"ProfileSourceMain: $msg")
      sys.exit(code)
    val a = parseArgs(args.toSeq).fold(die(2, _), identity)
    val req = request(a).fold(e => die(2, e.describe), identity)
    val manifest = ExportManifest.read(a.exportManifest).fold(e => die(1, e.describe), identity)
    println(s"slice ${req.slice.describe}; export run ${manifest.runId}")
    if a.dryRun then
      println("dry run: no AWS client built")
      sys.exit(0)
    CredentialModules
      .checkSts(sys.env, CredentialModules.classPresent)
      .fold(m => die(1, m), identity)
    val config = ConfigLoader
      .load(sys.env, p => Try(Files.readString(Paths.get(p))).toEither.left.map(_.getMessage))
      .fold(e => die(1, s"configuration: $e"), identity)
    def cfg[A](r: Either[List[scholarchain.core.config.ConfigError], A]): A =
      r.fold(e => die(1, s"configuration: ${e.mkString("; ")}"), identity)
    val aws = cfg(AwsConfig.from(config))
    val s3Cfg = cfg(S3Config.from(config))
    val tables = cfg(DynamoDbTables.from(config))
    given Sleeper = Sleeper.real
    given JitterSource = JitterSource.random()
    val settings = AwsClients.Settings.runtime(aws.region)
    val result = Using.Manager { use =>
      val s3 = use(AwsClients.s3(settings))
      val ddb = use(AwsClients.dynamoDb(settings))
      val objects = S3ObjectStore(s3, s3Cfg.bucket, RetryPolicy.Default)
      val stores = Stores.from(spec =>
        DynamoKvTable(ddb, TableSchemas.tableName(tables, spec), spec, RetryPolicy.Default)
      )
      val layout = S3Layout(s3Cfg.prefixes)
      val recorder = LoadRecorder(
        objects,
        layout,
        stores.runLedger,
        stores.artifacts,
        () => java.time.Instant.now()
      )
      for
        root <- ExportRoot.parse(a.exportRoot)
        reader <- ParquetExportReader.open(root, manifest)
        report <- Using.resource(reader)(r =>
          ProfileSourceExtract(r, manifest, objects, layout, recorder).run(req)
        )
      yield report
    }
    result.toEither.left
      .map(e => s"${e.getClass.getSimpleName}: ${e.getMessage}")
      .flatMap(
        _.left.map(_.describe)
      ) match
      case Left(msg) => die(1, msg)
      case Right(r) =>
        println(s"manifest: ${r.manifestUri}")
        println(
          s"records: ${r.manifest.counts.toSeq.sorted.map((k, v) => s"$k=$v").mkString(", ")}"
        )
        println(s"rejected: ${r.rejected.size}; already extracted: ${r.alreadyExtracted}")
        println(s"ledger: ${r.ledger.status.wire} ${r.ledger.runId.value}")
