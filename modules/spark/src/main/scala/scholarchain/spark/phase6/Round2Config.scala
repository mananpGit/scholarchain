package scholarchain.spark.phase6

import scholarchain.core.ids.StableIds
import scholarchain.core.model.ResearcherMetrics

/** Command-line configuration of the Round 2 analytics (jobs 3, 4, 8). Inputs are only the Round 1
  * outputs, identified by run ID and manifest SHA-256. `previousRound2` (URI, run ID, manifest
  * SHA-256) names an earlier Round 2 run that this run must reproduce apart from added columns.
  */
final case class Round2Config(
    round1Uri: String,
    round1RunId: String,
    round1ManifestSha256: String,
    outputUri: String,
    gitCommit: String,
    gitDirty: Boolean,
    maximumTeamWorkCap: Int,
    checkpointEvery: Int,
    maxIterations: Int,
    includeProbabilisticMerges: Seq[Boolean],
    master: Option[String],
    shufflePartitions: Int,
    exampleLimit: Int,
    previousRound2: Option[(String, String, String)] = None
):
  def params: Map[String, String] = Map(
    "phase6.round1.run-id" -> round1RunId,
    "phase6.round1.manifest-sha256" -> round1ManifestSha256,
    "phase6.metrics.team-size" -> "work.maxSourceTeamSize",
    "phase6.metrics.maximum-team-work-cap" -> maximumTeamWorkCap.toString,
    "phase6.metrics.core-contract" -> "flag-and-keep",
    "phase6.components.algorithm" -> "min-label-propagation",
    "phase6.components.id" -> "smallest-researcher-id",
    "phase6.coreness.algorithm" -> "h-index-iteration",
    "phase6.iteration.max" -> maxIterations.toString,
    "phase6.iteration.checkpoint-every" -> checkpointEvery.toString,
    "phase6.include-probabilistic-merges" -> includeProbabilisticMerges.mkString(",")
  )

  def configHash: String = StableIds.runConfigHash(params)

object Round2Config:
  val Usage: String =
    """Round2GraphAnalytics --round1-uri URI --round1-run-id run:<hex> --round1-manifest-sha256 <64 hex>
      |  --output-uri URI --git-commit <40 hex> --git-dirty true|false
      |  [--maximum-team-work-cap N] [--checkpoint-every N] [--max-iterations N]
      |  [--include-probabilistic-merges false|true|both] [--master local[N]]
      |  [--shuffle-partitions N] [--example-limit N]
      |  [--previous-round2-uri URI --previous-round2-run-id run:<hex> --previous-round2-manifest-sha256 <64 hex>]""".stripMargin

  private val Known = Set(
    "--round1-uri",
    "--round1-run-id",
    "--round1-manifest-sha256",
    "--output-uri",
    "--git-commit",
    "--git-dirty",
    "--maximum-team-work-cap",
    "--checkpoint-every",
    "--max-iterations",
    "--include-probabilistic-merges",
    "--master",
    "--shuffle-partitions",
    "--example-limit",
    "--previous-round2-uri",
    "--previous-round2-run-id",
    "--previous-round2-manifest-sha256"
  )

  private def modesOf(s: String): Either[String, Seq[Boolean]] = s match
    case "false" => Right(Seq(false))
    case "true" => Right(Seq(true))
    case "both" => Right(Seq(false, true))
    case other => Left(s"bad --include-probabilistic-merges $other")

  private def positive(
      m: Map[String, String],
      k: String,
      default: Int,
      min: Int
  ): Either[String, Int] =
    m.getOrElse(k, default.toString).toIntOption.filter(_ >= min).toRight(s"bad $k")

  private val Sha = "^[0-9a-f]{64}$"

  private def previousOf(m: Map[String, String]): Either[String, Option[(String, String, String)]] =
    (
      m.get("--previous-round2-uri"),
      m.get("--previous-round2-run-id"),
      m.get("--previous-round2-manifest-sha256")
    ) match
      case (None, None, None) => Right(None)
      case (Some(u), Some(r), Some(s)) if s.matches(Sha) => Right(Some((u.stripSuffix("/"), r, s)))
      case _ =>
        Left("the three --previous-round2-* options go together; the SHA-256 is 64 lowercase hex")

  def parse(args: Seq[String]): Either[String, Round2Config] =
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
      sha <- need("--round1-manifest-sha256")
      _ <- Either.cond(sha.matches(Sha), (), "--round1-manifest-sha256 must be 64 lowercase hex")
      out <- need("--output-uri")
      commit <- need("--git-commit")
      _ <- Either.cond(StableIds.isGitCommit(commit), (), "--git-commit must be 40 lowercase hex")
      dirty <- ConfigArgs.gitDirty(m.get("--git-dirty"))
      cap <- positive(m, "--maximum-team-work-cap", ResearcherMetrics.DefaultMaximumTeamWorkCap, 1)
      _ <- Either.cond(
        cap <= ResearcherMetrics.MaxMaximumTeamWorkCap,
        (),
        "cap above core's maximum"
      )
      ckpt <- positive(m, "--checkpoint-every", 5, 1)
      maxIt <- positive(m, "--max-iterations", 200, 1)
      modes <- modesOf(m.getOrElse("--include-probabilistic-merges", "both"))
      parts <- positive(m, "--shuffle-partitions", 64, 1)
      ex <- positive(m, "--example-limit", 10, 1)
      prev <- previousOf(m)
    yield Round2Config(
      r1.stripSuffix("/"),
      r1id,
      sha,
      out.stripSuffix("/"),
      commit,
      dirty,
      cap,
      ckpt,
      maxIt,
      modes,
      m.get("--master"),
      parts,
      ex,
      prev
    )
