package scholarchain.storage.loader

import scholarchain.core.model.TimeWindow
import scholarchain.storage.ports.{
  BulkLoadPrepRequest,
  NeptuneSubsetPolicy,
  SeedMetric,
  TopMetricSeeds
}

import java.nio.file.Paths

/** Local, offline entry point: prepares the Neptune bulk-load files from a local sync of the Phase 6
  * Round 4 export. It makes no AWS call and writes only under `--out`.
  *
  * {{{
  * sbt "storage/runMain scholarchain.storage.loader.NeptunePrepMain \
  *   --export-root <local dir synced from the Round 4 export prefix> \
  *   --actual-export-uri s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export \
  *   --export-manifest <export-manifest.json> --out <output dir> \
  *   --dataset-id <dataset ids joined with +> --git-commit <40 hex> \
  *   [--hops 1] [--max-neighbours 25] [--max-researchers 5000] \
  *   [--seed-metric degree|weighted-degree|coreness|bridge] [--seed-top-k 25] \
  *   [--windows 1000-2027,2011-2015,2016-2020,2021-2025]"
  * }}}
  *
  * `--actual-export-uri` is where the Round 4 files really are; evidence pointers are rewritten to
  * it (the manifest's `targetUri` is not a real location). Uploading the files, starting the load,
  * and recording the run in AWS are human steps (STORAGE-DESIGN.md, "Running a load").
  */
object NeptunePrepMain:
  def parseArgs(args: Seq[String]): Either[String, BulkLoadPrepRequest] =
    val pairs =
      args.grouped(2).collect { case Seq(k, v) if k.startsWith("--") => k.drop(2) -> v }.toMap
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
              s.split('-') match
                case Array(a, b) =>
                  (a.toIntOption, b.toIntOption) match
                    case (Some(x), Some(y)) => TimeWindow.of(x, y).map(v :+ _).left.map(_.toString)
                    case _ => Left(s"bad window $s")
                case _ => Left(s"bad window $s")
            )
        }
    val metric: Either[String, SeedMetric] = pairs.get("seed-metric") match
      case None => Right(NeptuneSubsetPolicy.DefaultTopMetric.metric)
      case Some(m) =>
        SeedMetric
          .fromWire(m)
          .toRight(s"--seed-metric must be one of ${SeedMetric.values.map(_.wire).mkString(", ")}")
    if args.size % 2 != 0 then Left("arguments come in --key value pairs")
    else
      for
        root <- need("export-root")
        actual <- need("actual-export-uri")
        man <- need("export-manifest")
        out <- need("out")
        ds <- need("dataset-id")
        git <- need("git-commit")
        hops <- int("hops", NeptuneSubsetPolicy.Default.coauthorHops)
        nb <- int("max-neighbours", NeptuneSubsetPolicy.Default.maxNeighboursPerResearcher)
        mx <- int("max-researchers", NeptuneSubsetPolicy.Default.maxResearchers)
        k <- int("seed-top-k", NeptuneSubsetPolicy.DefaultTopMetric.k)
        m <- metric
        ws <- windows
        policy <-
          try Right(NeptuneSubsetPolicy(hops, nb, mx, ws, TopMetricSeeds(m, k)))
          catch case e: IllegalArgumentException => Left(e.getMessage)
      yield BulkLoadPrepRequest(root, Paths.get(man), Paths.get(out), policy, ds, git, actual)

  def main(args: Array[String]): Unit =
    parseArgs(args.toSeq) match
      case Left(msg) =>
        System.err.println(s"NeptunePrepMain: $msg")
        sys.exit(2)
      case Right(req) =>
        NeptuneBulkPrep().prepare(req) match
          case Left(e) =>
            System.err.println(s"NeptunePrepMain: ${e.describe}")
            sys.exit(1)
          case Right(r) =>
            println(
              s"wrote ${r.files.size} files, ${r.outputRecordCount} rows, ${r.rejectedRecordCount} rejected, ${r.seeds.size} seeds"
            )
            println(s"report: ${r.reportFile}")
            println(s"rejected records: ${r.rejectedRecordsFile}")
