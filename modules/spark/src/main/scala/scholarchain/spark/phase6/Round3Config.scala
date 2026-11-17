package scholarchain.spark.phase6

import scholarchain.core.ids.StableIds

/** Command-line configuration of Round 3 (jobs 6, 7, 5). Inputs: the flagged Round 2 run and the
  * Round 1 run, each identified by run ID and manifest SHA-256.
  */
final case class Round3Config(
    round1Uri: String,
    round1RunId: String,
    round1ManifestSha256: String,
    round2Uri: String,
    round2RunId: String,
    round2ManifestSha256: String,
    outputUri: String,
    gitCommit: String,
    gitDirty: Boolean,
    lpaSelfWeight: Double,
    lpaMaxIterations: Int,
    bfsMaxIterations: Int,
    checkpointEvery: Int,
    bridgeMinDegree: Int,
    bridgeTopK: Int,
    seed: Long,
    sampleSources: Int,
    pathWindow: (Int, Int),
    includeProbabilisticMerges: Seq[Boolean],
    master: Option[String],
    shufflePartitions: Int,
    exampleLimit: Int
):
  def lpaParameters: String =
    s"""{"selfVote":"$lpaSelfWeight x max incident edge weight","edgeWeight":"jointPublicationCount","tieBreak":"smallest-label","update":"synchronous","maxIterations":$lpaMaxIterations}"""
  def bridgeParameters: String =
    s"""{"community":"label-propagation","weighted":false,"minDegree":$bridgeMinDegree,"topK":$bridgeTopK}"""
  def pathParameters: String =
    s"""{"edges":"coauthor_edge","parentTieBreak":"smallest-predecessor-id","seed":$seed,"sampleSources":$sampleSources,"maxIterations":$bfsMaxIterations}"""

  def params: Map[String, String] = Map(
    "phase6.round1.run-id" -> round1RunId,
    "phase6.round1.manifest-sha256" -> round1ManifestSha256,
    "phase6.round2.run-id" -> round2RunId,
    "phase6.round2.manifest-sha256" -> round2ManifestSha256,
    "phase6.communities" -> lpaParameters,
    "phase6.bridges" -> bridgeParameters,
    "phase6.paths" -> pathParameters,
    "phase6.paths.window" -> s"${pathWindow._1}-${pathWindow._2}",
    "phase6.iteration.checkpoint-every" -> checkpointEvery.toString,
    "phase6.include-probabilistic-merges" -> includeProbabilisticMerges.mkString(",")
  )

  def configHash: String = StableIds.runConfigHash(params)

object Round3Config:
  val Usage: String =
    """Round3GraphAnalytics --round1-uri URI --round1-run-id run:<hex> --round1-manifest-sha256 <hex>
      |  --round2-uri URI --round2-run-id run:<hex> --round2-manifest-sha256 <hex>
      |  --output-uri URI --git-commit <40 hex> --git-dirty true|false
      |  [--lpa-self-weight X] [--lpa-max-iterations N] [--bfs-max-iterations N] [--checkpoint-every N]
      |  [--bridge-min-degree N] [--bridge-top-k N] [--seed N] [--sample-sources N]
      |  [--path-window START-END] [--include-probabilistic-merges false|true|both]
      |  [--master local[N]] [--shuffle-partitions N] [--example-limit N]""".stripMargin

  private val Known = Set(
    "--round1-uri",
    "--round1-run-id",
    "--round1-manifest-sha256",
    "--round2-uri",
    "--round2-run-id",
    "--round2-manifest-sha256",
    "--output-uri",
    "--git-commit",
    "--git-dirty",
    "--lpa-self-weight",
    "--lpa-max-iterations",
    "--bfs-max-iterations",
    "--checkpoint-every",
    "--bridge-min-degree",
    "--bridge-top-k",
    "--seed",
    "--sample-sources",
    "--path-window",
    "--include-probabilistic-merges",
    "--master",
    "--shuffle-partitions",
    "--example-limit"
  )
  private val Sha = "^[0-9a-f]{64}$"

  private def int(m: Map[String, String], k: String, d: Int, min: Int): Either[String, Int] =
    m.getOrElse(k, d.toString).toIntOption.filter(_ >= min).toRight(s"bad $k")

  private def windowOf(s: String): Either[String, (Int, Int)] =
    s.split("-", -1).toList match
      case a :: b :: Nil =>
        (for x <- a.toIntOption; y <- b.toIntOption if x <= y
        yield (x, y)).toRight("bad --path-window")
      case _ => Left("bad --path-window")

  private def modesOf(s: String): Either[String, Seq[Boolean]] = s match
    case "false" => Right(Seq(false))
    case "true" => Right(Seq(true))
    case "both" => Right(Seq(false, true))
    case o => Left(s"bad --include-probabilistic-merges $o")

  def parse(args: Seq[String]): Either[String, Round3Config] =
    def pairs(rest: List[String], acc: Map[String, String]): Either[String, Map[String, String]] =
      rest match
        case Nil => Right(acc)
        case k :: v :: tail if Known(k) && !acc.contains(k) => pairs(tail, acc.updated(k, v))
        case other => Left(s"unexpected or repeated arguments: ${other.mkString(" ")}\n$Usage")
    for
      m <- pairs(args.toList, Map.empty)
      need = (k: String) => m.get(k).toRight(s"missing $k\n$Usage")
      r1 <- need("--round1-uri")
      r1id <- need("--round1-run-id")
      r1sha <- need("--round1-manifest-sha256").filterOrElse(
        _.matches(Sha),
        "bad --round1-manifest-sha256"
      )
      r2 <- need("--round2-uri")
      r2id <- need("--round2-run-id")
      r2sha <- need("--round2-manifest-sha256").filterOrElse(
        _.matches(Sha),
        "bad --round2-manifest-sha256"
      )
      out <- need("--output-uri")
      commit <- need("--git-commit").filterOrElse(StableIds.isGitCommit, "bad --git-commit")
      dirty <- ConfigArgs.gitDirty(m.get("--git-dirty"))
      selfW <- m
        .getOrElse("--lpa-self-weight", "1.0")
        .toDoubleOption
        .filter(_ >= 0)
        .toRight("bad --lpa-self-weight")
      lpaMax <- int(m, "--lpa-max-iterations", 50, 1)
      bfsMax <- int(m, "--bfs-max-iterations", 100, 1)
      ckpt <- int(m, "--checkpoint-every", 5, 1)
      minDeg <- int(m, "--bridge-min-degree", 5, 0)
      topK <- int(m, "--bridge-top-k", 20, 1)
      seed <- m.getOrElse("--seed", "20261114").toLongOption.toRight("bad --seed")
      sample <- int(m, "--sample-sources", 10, 1)
      pw <- windowOf(m.getOrElse("--path-window", "1000-2027"))
      modes <- modesOf(m.getOrElse("--include-probabilistic-merges", "both"))
      parts <- int(m, "--shuffle-partitions", 64, 1)
      ex <- int(m, "--example-limit", 10, 1)
    yield Round3Config(
      r1.stripSuffix("/"),
      r1id,
      r1sha,
      r2.stripSuffix("/"),
      r2id,
      r2sha,
      out.stripSuffix("/"),
      commit,
      dirty,
      selfW,
      lpaMax,
      bfsMax,
      ckpt,
      minDeg,
      topK,
      seed,
      sample,
      pw,
      modes,
      m.get("--master"),
      parts,
      ex
    )
