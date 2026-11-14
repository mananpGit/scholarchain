package scholarchain.er.eval

import scholarchain.core.model.MatchOutcome
import scholarchain.er.io.Tsv
import scholarchain.er.policy.{MatchPath, ResolutionKind}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

/** A human label. Blank cells are unlabelled and excluded. */
enum Label(val wire: String):
  case Same extends Label("same")
  case Different extends Label("different")
  case Unsure extends Label("unsure")

object Label:
  def parse(s: String): Either[String, Option[Label]] =
    val t = s.trim.toLowerCase(java.util.Locale.ROOT)
    if t.isEmpty then Right(None)
    else
      values
        .find(_.wire == t)
        .map(Some(_))
        .toRight(s"unknown label '$s' (allowed: same, different, unsure)")

/** One stratum of the queue as read back: population and rows sampled. */
final case class StratumRow(stratum: String, kind: ResolutionKind, population: Long, sampled: Int)

/** One queue row as read back for evaluation: the labeling row joined with its decision row. */
final case class LabeledRow(
    rowId: String,
    split: String,
    stratum: String,
    kind: ResolutionKind,
    path: MatchPath,
    outcome: MatchOutcome,
    score: Double,
    llmBand: Boolean,
    llmProposal: Option[String],
    decisionId: String,
    leftRecordId: String,
    rightRecordId: String,
    reasonCodes: String,
    label: Option[Label]
):
  def decided: Boolean = label.contains(Label.Same) || label.contains(Label.Different)

/** The loaded queue: rows and the stratum table. */
final case class LabeledQueue(rows: Seq[LabeledRow], strata: Map[String, StratumRow])

/** Reads labels from the frozen `review-queue-v1` files: the labeling template (the only file with
  * a `label` column), the decisions file, and the strata table, joined on `row_id`.
  *
  * This is the only reader of labels. It lives in the evaluation package, and
  * `LabelIsolationSuite` checks that no matching, feature, threshold, scoring, prompt, or sampling
  * code refers to it.
  */
object LabelLoader:
  val LabelingRequired: Seq[String] =
    Seq("row_id", "split", "resolution_kind", "left_record_id", "right_record_id", "label")
  val DecisionsRequired: Seq[String] = Seq(
    "row_id",
    "stratum",
    "resolution_kind",
    "match_path",
    "outcome",
    "score",
    "llm_band",
    "llm_proposed_outcome",
    "decision_id",
    "left_record_id",
    "right_record_id",
    "reason_codes"
  )
  val StrataRequired: Seq[String] = Seq("stratum", "resolution_kind", "population", "sampled")
  val Splits: Set[String] = Set("calibration", "held-out")

  private def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)

  def load(labeling: Path, decisions: Path, strata: Path): Either[Seq[String], LabeledQueue] =
    parse(read(labeling), read(decisions), read(strata))

  private def table(name: String, text: String, required: Seq[String]) =
    Tsv.parse(text).left.map(e => Seq(s"$name: $e")).flatMap { (header, rows) =>
      val missing = required.filterNot(header.contains)
      if missing.nonEmpty then Left(Seq(s"$name: missing columns: ${missing.mkString(", ")}"))
      else Right(rows)
    }

  def parse(
      labeling: String,
      decisions: String,
      strata: String
  ): Either[Seq[String], LabeledQueue] =
    for
      lrows <- table("labeling", labeling, LabelingRequired)
      drows <- table("decisions", decisions, DecisionsRequired)
      srows <- table("strata", strata, StrataRequired)
      st <- parseStrata(srows)
      joined <- join(lrows, drows, st)
    yield LabeledQueue(joined, st)

  private def parseStrata(
      rows: Seq[Map[String, String]]
  ): Either[Seq[String], Map[String, StratumRow]] =
    val parsed = rows.zipWithIndex.map { (r, i) =>
      for
        kind <- ResolutionKind
          .fromWire(r("resolution_kind"))
          .toRight(s"strata line ${i + 2}: bad resolution_kind")
        pop <- r("population").trim.toLongOption.toRight(s"strata line ${i + 2}: bad population")
        n <- r("sampled").trim.toIntOption.toRight(s"strata line ${i + 2}: bad sampled")
      yield StratumRow(r("stratum"), kind, pop, n)
    }
    val errors = parsed.collect { case Left(e) => e }
    if errors.nonEmpty then Left(errors)
    else Right(parsed.collect { case Right(s) => s.stratum -> s }.toMap)

  private def join(
      lrows: Seq[Map[String, String]],
      drows: Seq[Map[String, String]],
      strata: Map[String, StratumRow]
  ): Either[Seq[String], Seq[LabeledRow]] =
    val byId = drows.map(d => d("row_id") -> d).toMap
    val dupes = lrows.groupBy(_("row_id")).collect { case (k, v) if v.size > 1 => k }
    val parsed = lrows.zipWithIndex.map { (r, i) =>
      val line = i + 2
      val id = r("row_id")
      for
        _ <- Either.cond(!dupes.toSet(id), (), s"labeling line $line: duplicate row_id $id")
        d <- byId.get(id).toRight(s"labeling line $line: row_id $id has no decision row")
        _ <- Either.cond(Splits(r("split")), (), s"labeling line $line: bad split '${r("split")}'")
        _ <- Either.cond(
          d("left_record_id") == r("left_record_id") && d("right_record_id") == r(
            "right_record_id"
          ),
          (),
          s"labeling line $line: record IDs differ from the decisions file"
        )
        _ <- Either.cond(strata.contains(d("stratum")), (), s"labeling line $line: unknown stratum")
        kind <- ResolutionKind
          .fromWire(d("resolution_kind"))
          .toRight(s"line $line: bad resolution_kind")
        path <- MatchPath.fromWire(d("match_path")).toRight(s"line $line: bad match_path")
        outcome <- MatchOutcome.values
          .find(_.wire == d("outcome"))
          .toRight(s"line $line: bad outcome")
        score <- d("score").trim.toDoubleOption.toRight(s"line $line: bad score")
        label <- Label.parse(r("label")).left.map(e => s"labeling line $line: $e")
      yield LabeledRow(
        id,
        r("split"),
        d("stratum"),
        kind,
        path,
        outcome,
        score,
        d("llm_band") == "true",
        Option(d("llm_proposed_outcome")).filter(_.nonEmpty),
        d("decision_id"),
        d("left_record_id"),
        d("right_record_id"),
        d("reason_codes"),
        label
      )
    }
    val errors = parsed.collect { case Left(e) => e }
    if errors.nonEmpty then Left(errors) else Right(parsed.collect { case Right(x) => x })
