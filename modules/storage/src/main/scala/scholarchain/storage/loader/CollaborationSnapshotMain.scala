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

/** Entry point of the collaboration snapshot extraction (run by a human; it writes only new,
  * immutable objects to the runtime bucket and RunLedger/ArtifactRegistry items, through the
  * loader's credentials; it never deletes).
  *
  * {{{
  * SCHOLARCHAIN_CONFIG_FILE=<config> AWS_PROFILE=<loader profile> \
  * sbt "storage/runMain scholarchain.storage.loader.CollaborationSnapshotMain \
  *   --export-root <local dir synced from the Round 4 export prefix> \
  *   --export-manifest <export-manifest.json> \
  *   --actual-export-uri s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export \
  *   --dataset-id <dataset ids joined with +> --git-commit <40 hex> \
  *   --subset-dir <NeptunePrepMain --out dir> [--subset-label neptune-subset] \
  *   [--data-version 1] [--max-records-per-part 5000] \
  *   [--windows 1000-2027,2011-2015,2016-2020,2021-2025] --dry-run false"
  * }}}
  *
  * The default is a dry run (`--dry-run` absent or `true`): it parses the arguments, reads the
  * slice and the manifest, and stops before building any AWS client. Unknown or repeated flags
  * and any other `--dry-run` value exit with code 2.
  */
object CollaborationSnapshotMain:
  final case class Args(
      exportRoot: String,
      exportManifest: Path,
      actualExportUri: String,
      datasetId: String,
      gitCommit: String,
      subsetDir: Path,
      subsetLabel: String,
      dataVersion: Long,
      maxRecordsPerPart: Int,
      windows: Seq[TimeWindow],
      dryRun: Boolean
  )

  val KnownFlags: Set[String] = Set(
    "export-root",
    "export-manifest",
    "actual-export-uri",
    "dataset-id",
    "git-commit",
    "subset-dir",
    "subset-label",
    "data-version",
    "max-records-per-part",
    "windows",
    "dry-run"
  )

  /** Pure, strict argument parser (same rules as `ProfileSourceMain.parseArgs`). */
  def parseArgs(args: Seq[String]): Either[String, Args] =
    if args.size % 2 != 0 then Left("arguments come in --key value pairs")
    else
      val raw = args.grouped(2).map(p => (p(0), p(1))).toSeq
      val badToken = raw.collectFirst { case (k, _) if !k.startsWith("--") => k }
      val keys = raw.map(_._1.drop(2))
      val unknown = keys.filterNot(KnownFlags).distinct
      val repeated = keys.diff(keys.distinct).distinct
      val pairs = raw.map((k, v) => k.drop(2) -> v).toMap
      if badToken.isDefined then Left(s"expected a --flag, got '${badToken.get}'")
      else if unknown.nonEmpty then
        Left(s"unknown flag(s): ${unknown.map("--" + _).mkString(", ")}")
      else if repeated.nonEmpty then
        Left(s"repeated flag(s): ${repeated.map("--" + _).mkString(", ")}")
      else
        def need(k: String) = pairs.get(k).toRight(s"missing --$k")
        val dryRun: Either[String, Boolean] = pairs.get("dry-run") match
          case None | Some("true") => Right(true)
          case Some("false") => Right(false)
          case Some(other) => Left(s"--dry-run must be true or false, not '$other'")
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
          subset <- need("subset-dir")
          dv <- pairs
            .get("data-version")
            .fold[Either[String, Long]](Right(1L))(v =>
              v.toLongOption.toRight("--data-version must be an integer")
            )
          mx <- pairs
            .get("max-records-per-part")
            .fold[Either[String, Int]](Right(5000))(v =>
              v.toIntOption.toRight("--max-records-per-part must be an integer")
            )
          ws <- windows
          dry <- dryRun
        yield Args(
          root,
          Paths.get(man),
          actual,
          ds,
          git,
          Paths.get(subset),
          pairs.getOrElse("subset-label", "neptune-subset"),
          dv,
          mx,
          ws,
          dry
        )

  def request(a: Args): Either[StorageError, CollaborationSnapshotRequest] =
    ProfileSlice.fromNeptunePrep(a.subsetDir, a.subsetLabel).flatMap { s =>
      try
        Right(
          CollaborationSnapshotRequest(
            s,
            a.datasetId,
            a.gitCommit,
            a.actualExportUri,
            a.windows,
            a.dataVersion,
            a.maxRecordsPerPart
          )
        )
      catch case e: IllegalArgumentException => Left(StorageError.Unsupported(e.getMessage))
    }

  def main(args: Array[String]): Unit =
    def die(code: Int, msg: String): Nothing =
      System.err.println(s"CollaborationSnapshotMain: $msg")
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
          CollaborationSnapshotExtract(r, manifest, objects, layout, recorder).run(req)
        )
      yield report
    }
    result.toEither.left
      .map(e => s"${e.getClass.getSimpleName}: ${e.getMessage}")
      .flatMap(_.left.map(_.describe)) match
      case Left(msg) => die(1, msg)
      case Right(r) =>
        println(s"manifest key: ${r.manifestKey}")
        println(
          s"records: ${r.manifest.counts.toSeq.sorted.map((k, v) => s"$k=$v").mkString(", ")}"
        )
        println(s"rejected: ${r.rejected.size}; already extracted: ${r.alreadyExtracted}")
        println(s"ledger: ${r.ledger.status.wire} ${r.ledger.runId.value}")
