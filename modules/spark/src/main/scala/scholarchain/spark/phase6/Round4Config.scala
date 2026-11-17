package scholarchain.spark.phase6

import scholarchain.core.ids.StableIds

/** Command-line configuration of Round 4 (jobs 9, 10, 11). Inputs: the Round 1, flagged Round 2
  * and Round 3 runs, each identified by run ID and manifest SHA-256.
  *
  * `comparableWindows` are the peer periods of job 9; `baselineWindow` contains them and is never
  * compared as a peer (checked by [[Round4Config.parse]] and again at run time).
  */
final case class Round4Config(
    round1Uri: String,
    round1RunId: String,
    round1ManifestSha256: String,
    round2Uri: String,
    round2RunId: String,
    round2ManifestSha256: String,
    round3Uri: String,
    round3RunId: String,
    round3ManifestSha256: String,
    outputUri: String,
    gitCommit: String,
    gitDirty: Boolean,
    comparableWindows: Seq[(Int, Int)],
    baselineWindow: (Int, Int),
    exportBucket: String,
    exportPrefix: String,
    primaryMode: Boolean,
    summaryTopK: Int,
    includeProbabilisticMerges: Seq[Boolean],
    master: Option[String],
    shufflePartitions: Int,
    exampleLimit: Int
):
  /** Target URI of the export after upload (`s3a://<bucket>/<prefix>`). Written into exported rows
    * (`supportingWorksUri`, `maximumTeamWorksUri`); nothing is uploaded by this job.
    */
  def exportTargetUri: String = s"s3a://$exportBucket/${exportPrefix.stripPrefix("/")}"

  def params: Map[String, String] = Map(
    "phase6.round1.run-id" -> round1RunId,
    "phase6.round1.manifest-sha256" -> round1ManifestSha256,
    "phase6.round2.run-id" -> round2RunId,
    "phase6.round2.manifest-sha256" -> round2ManifestSha256,
    "phase6.round3.run-id" -> round3RunId,
    "phase6.round3.manifest-sha256" -> round3ManifestSha256,
    "phase6.windows.comparable" -> comparableWindows.map((a, b) => s"$a-$b").mkString(","),
    "phase6.windows.baseline" -> s"${baselineWindow._1}-${baselineWindow._2}",
    "phase6.export.target" -> exportTargetUri,
    "phase6.export.primary-mode" -> primaryMode.toString,
    "phase6.summaries.top-k" -> summaryTopK.toString,
    "phase6.include-probabilistic-merges" -> includeProbabilisticMerges.mkString(",")
  )

  def configHash: String = StableIds.runConfigHash(params)

object Round4Config:
  val Usage: String =
    """Round4Exports --round1-uri URI --round1-run-id run:<hex> --round1-manifest-sha256 <hex>
      |  --round2-uri URI --round2-run-id run:<hex> --round2-manifest-sha256 <hex>
      |  --round3-uri URI --round3-run-id run:<hex> --round3-manifest-sha256 <hex>
      |  --output-uri URI --git-commit <40 hex> --git-dirty true|false
      |  [--comparable-windows S-E,S-E,...] [--baseline-window S-E]
      |  [--export-bucket NAME (default CHANGE_ME)] [--export-prefix PREFIX]
      |  [--summary-top-k N] [--include-probabilistic-merges false|true|both]
      |  [--master local[N]] [--shuffle-partitions N] [--example-limit N]""".stripMargin

  val DefaultComparable: String = "2011-2015,2016-2020,2021-2025"
  val DefaultBaseline: String = "1000-2027"
  val DefaultExportPrefix: String = "scholarchain/phase-06/export"

  private val Known = Set(
    "--round1-uri",
    "--round1-run-id",
    "--round1-manifest-sha256",
    "--round2-uri",
    "--round2-run-id",
    "--round2-manifest-sha256",
    "--round3-uri",
    "--round3-run-id",
    "--round3-manifest-sha256",
    "--output-uri",
    "--git-commit",
    "--git-dirty",
    "--comparable-windows",
    "--baseline-window",
    "--export-bucket",
    "--export-prefix",
    "--summary-top-k",
    "--include-probabilistic-merges",
    "--master",
    "--shuffle-partitions",
    "--example-limit"
  )
  private val Sha = "^[0-9a-f]{64}$"
  // S3 bucket naming rules (lower case, digits, dots, hyphens; 3 to 63 characters), or the
  // placeholder. The placeholder is the default: no real bucket name is committed.
  private val Bucket = "^(CHANGE_ME|[a-z0-9][a-z0-9.-]{1,61}[a-z0-9])$"

  private def int(m: Map[String, String], k: String, d: Int, min: Int): Either[String, Int] =
    m.getOrElse(k, d.toString).toIntOption.filter(_ >= min).toRight(s"bad $k")

  def windowOf(s: String): Either[String, (Int, Int)] =
    s.split("-", -1).toList match
      case a :: b :: Nil =>
        (for x <- a.toIntOption; y <- b.toIntOption if x <= y yield (x, y)).toRight(
          s"bad window $s"
        )
      case _ => Left(s"bad window $s")

  /** Peer windows must be distinct, pairwise disjoint, inside the baseline, and none may be the
    * baseline itself: the baseline contains them, so comparing it as a peer would count every
    * researcher of the peer twice.
    */
  def validateWindows(
      comparable: Seq[(Int, Int)],
      baseline: (Int, Int)
  ): Either[String, Unit] =
    val sorted = comparable.sortBy(_._1)
    if comparable.size < 2 then Left("at least two comparable windows are needed")
    else if comparable.contains(baseline) then
      Left("the baseline window cannot be a comparable (peer) window")
    else if comparable.exists((a, b) => a < baseline._1 || b > baseline._2) then
      Left("every comparable window must lie inside the baseline window")
    else if sorted.zip(sorted.drop(1)).exists((x, y) => y._1 <= x._2) then
      Left("comparable windows must be disjoint")
    else Right(())

  /** Unordered peer pairs (earlier window first). The baseline never appears. */
  def peerPairs(comparable: Seq[(Int, Int)]): Seq[((Int, Int), (Int, Int))] =
    val s = comparable.sortBy(_._1)
    for
      i <- s.indices
      j <- s.indices if j > i
    yield (s(i), s(j))

  private def modesOf(s: String): Either[String, Seq[Boolean]] = s match
    case "false" => Right(Seq(false))
    case "true" => Right(Seq(true))
    case "both" => Right(Seq(false, true))
    case o => Left(s"bad --include-probabilistic-merges $o")

  private def seq[A](xs: List[Either[String, A]]): Either[String, List[A]] =
    xs.foldRight(Right(Nil): Either[String, List[A]])((x, acc) => for a <- x; t <- acc yield a :: t)

  def parse(args: Seq[String]): Either[String, Round4Config] =
    def pairs(rest: List[String], acc: Map[String, String]): Either[String, Map[String, String]] =
      rest match
        case Nil => Right(acc)
        case k :: v :: tail if Known(k) && !acc.contains(k) => pairs(tail, acc.updated(k, v))
        case other => Left(s"unexpected or repeated arguments: ${other.mkString(" ")}\n$Usage")
    def sha(m: Map[String, String], k: String) =
      m.get(k).toRight(s"missing $k\n$Usage").filterOrElse(_.matches(Sha), s"bad $k")
    for
      m <- pairs(args.toList, Map.empty)
      need = (k: String) => m.get(k).toRight(s"missing $k\n$Usage")
      r1 <- need("--round1-uri")
      r1id <- need("--round1-run-id")
      r1sha <- sha(m, "--round1-manifest-sha256")
      r2 <- need("--round2-uri")
      r2id <- need("--round2-run-id")
      r2sha <- sha(m, "--round2-manifest-sha256")
      r3 <- need("--round3-uri")
      r3id <- need("--round3-run-id")
      r3sha <- sha(m, "--round3-manifest-sha256")
      out <- need("--output-uri")
      commit <- need("--git-commit").filterOrElse(StableIds.isGitCommit, "bad --git-commit")
      dirty <- ConfigArgs.gitDirty(m.get("--git-dirty"))
      comparable <- seq(
        m.getOrElse("--comparable-windows", DefaultComparable).split(",", -1).toList.map(windowOf)
      )
      baseline <- windowOf(m.getOrElse("--baseline-window", DefaultBaseline))
      _ <- validateWindows(comparable, baseline)
      bucket <- Right(m.getOrElse("--export-bucket", "CHANGE_ME"))
        .filterOrElse(_.matches(Bucket), "bad --export-bucket")
      prefix <- Right(m.getOrElse("--export-prefix", DefaultExportPrefix).stripSuffix("/"))
        .filterOrElse(
          p => p.nonEmpty && !p.contains("..") && !p.contains("//") && !p.contains(":"),
          "bad --export-prefix"
        )
      topK <- int(m, "--summary-top-k", 5, 1)
      modes <- modesOf(m.getOrElse("--include-probabilistic-merges", "both"))
      parts <- int(m, "--shuffle-partitions", 64, 1)
      ex <- int(m, "--example-limit", 10, 1)
    yield Round4Config(
      r1.stripSuffix("/"),
      r1id,
      r1sha,
      r2.stripSuffix("/"),
      r2id,
      r2sha,
      r3.stripSuffix("/"),
      r3id,
      r3sha,
      out.stripSuffix("/"),
      commit,
      dirty,
      comparable.sortBy(_._1),
      baseline,
      bucket,
      prefix,
      primaryMode = false,
      topK,
      modes,
      m.get("--master"),
      parts,
      ex
    )
