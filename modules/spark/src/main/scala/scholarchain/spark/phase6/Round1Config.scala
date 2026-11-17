package scholarchain.spark.phase6

import scholarchain.core.ids.{Normalization, StableIds}
import scholarchain.core.model.{CoauthorEdge, TimeWindow}

/** Command-line configuration of the Round 1 graph build. All locations are URIs, so the job is
  * scheme-agnostic (`file://` locally, `s3a://` on EMR).
  *
  * @param includeProbabilisticMerges
  *   the modes to build: `Seq(false)` is the default (refined clustering, probabilistic accepts
  *   kept as possible-same links); `Seq(true)` uses the full Phase 5 clusters; both may be listed.
  */
final case class Round1Config(
    erRunUri: String,
    hadoopExportUri: String,
    outputUri: String,
    gitCommit: String,
    gitDirty: Boolean,
    windows: Seq[TimeWindow],
    policyVersion: String,
    representativeWorkCap: Int,
    includeProbabilisticMerges: Seq[Boolean],
    master: Option[String],
    shufflePartitions: Int,
    exampleLimit: Int
):
  /** The parameters that change outputs, hashed into the run's config hash. */
  def params: Map[String, String] = Map(
    "phase6.windows" -> windows.map(w => s"${w.startYear}-${w.endYear}").mkString(","),
    "phase6.coauthor.policy-version" -> policyVersion,
    "phase6.coauthor.representative-work-cap" -> representativeWorkCap.toString,
    "phase6.include-probabilistic-merges" -> includeProbabilisticMerges.mkString(","),
    "phase6.merging-paths" -> DecisionRules.MergingPaths.toSeq.map(_.wire).sorted.mkString(","),
    "phase6.coauthor.weight" -> "joint-publication-count",
    "phase6.work.year" -> "earliest-member-year",
    "phase6.undated-works" -> "excluded-from-windows"
  )

  def configHash: String = StableIds.runConfigHash(params)

object Round1Config:
  val Usage: String =
    """Round1GraphBuild --er-run-uri URI --hadoop-export-uri URI --output-uri URI
      |  --git-commit <40 hex> --git-dirty true|false [--window START-END]...
      |  [--policy-version TOKEN] [--representative-work-cap N]
      |  [--include-probabilistic-merges false|true|both] [--master local[N]]
      |  [--shuffle-partitions N] [--example-limit N]""".stripMargin

  private def window(s: String): Either[String, TimeWindow] =
    s.split("-", -1) match
      case Array(a, b) =>
        (a.toIntOption, b.toIntOption) match
          case (Some(x), Some(y)) => TimeWindow.of(x, y).left.map(_.toString)
          case _ => Left(s"bad window '$s'")
      case _ => Left(s"bad window '$s', expected START-END")

  private def modesOf(s: String): Either[String, Seq[Boolean]] = s match
    case "false" => Right(Seq(false))
    case "true" => Right(Seq(true))
    case "both" => Right(Seq(false, true))
    case other => Left(s"bad --include-probabilistic-merges $other")

  def parse(args: Seq[String]): Either[String, Round1Config] =
    def go(
        rest: List[String],
        acc: Map[String, List[String]]
    ): Either[String, Map[String, List[String]]] =
      rest match
        case Nil => Right(acc)
        case k :: v :: tail if k.startsWith("--") =>
          go(tail, acc.updated(k, acc.getOrElse(k, Nil) :+ v))
        case other => Left(s"unexpected arguments: ${other.mkString(" ")}\n$Usage")
    for
      m <- go(args.toList, Map.empty)
      known = Set(
        "--er-run-uri",
        "--hadoop-export-uri",
        "--output-uri",
        "--git-commit",
        "--git-dirty",
        "--window",
        "--policy-version",
        "--representative-work-cap",
        "--include-probabilistic-merges",
        "--master",
        "--shuffle-partitions",
        "--example-limit"
      )
      _ <- (m.keySet -- known).headOption.map(k => s"unknown option $k\n$Usage").toLeft(())
      single = (k: String) => m.get(k).map(_.last)
      need = (k: String) => single(k).toRight(s"missing $k\n$Usage")
      er <- need("--er-run-uri")
      hd <- need("--hadoop-export-uri")
      out <- need("--output-uri")
      commit <- need("--git-commit")
      _ <- Either.cond(StableIds.isGitCommit(commit), (), "--git-commit must be 40 lowercase hex")
      dirty <- ConfigArgs.gitDirty(single("--git-dirty"))
      windows <- m
        .getOrElse("--window", List("1000-2027"))
        .foldLeft[Either[String, List[TimeWindow]]](Right(Nil)) { (acc, s) =>
          acc.flatMap(ws => window(s).map(ws :+ _))
        }
      _ <- Either.cond(windows.distinct.size == windows.size, (), "duplicate --window")
      pv = single("--policy-version").getOrElse("phase6-coauthor-v1")
      _ <- Normalization.token("policyVersion", pv).left.map(_.toString)
      cap <- single("--representative-work-cap")
        .getOrElse(CoauthorEdge.DefaultRepresentativeWorkCap.toString)
        .toIntOption
        .toRight("bad cap")
      _ <- Either.cond(
        cap >= 1 && cap <= CoauthorEdge.MaxRepresentativeWorkCap,
        (),
        "cap out of range"
      )
      modes <- modesOf(single("--include-probabilistic-merges").getOrElse("false"))
      parts <- single("--shuffle-partitions")
        .getOrElse("64")
        .toIntOption
        .filter(_ > 0)
        .toRight("bad --shuffle-partitions")
      examples <- single("--example-limit")
        .getOrElse("10")
        .toIntOption
        .filter(_ > 0)
        .toRight("bad --example-limit")
    yield Round1Config(
      er.stripSuffix("/"),
      hd.stripSuffix("/"),
      out.stripSuffix("/"),
      commit,
      dirty,
      windows,
      pv,
      cap,
      modes,
      single("--master"),
      parts,
      examples
    )
