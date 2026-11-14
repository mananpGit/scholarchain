package scholarchain.er.review

import scholarchain.core.ids.StableHash
import scholarchain.core.model.{MatchOutcome, RecordRef}
import scholarchain.er.io.Tsv
import scholarchain.er.policy.{MatchPath, ResolutionKind}

import scala.collection.mutable

/** One decision offered to the review queue: everything the decisions file records about it. The
  * labeling template never shows any of these outcome fields.
  */
final case class ReviewRow(
    decisionId: String,
    candidateId: Option[String],
    kind: ResolutionKind,
    path: MatchPath,
    outcome: MatchOutcome,
    score: Double,
    confidence: Double,
    policyVersion: String,
    modelVersion: Option[String],
    llmProposal: Option[String],
    llmBand: Boolean,
    left: RecordRef,
    right: RecordRef,
    reasonCodes: Seq[String],
    rulesFired: Seq[String],
    features: Map[String, Double]
)

/** One sampling stratum of `review-queue-v1`: a fixed predicate over a decision, a written
  * definition, and a row quota. The strata partition every decision of a run, so each has a
  * population and the harness can weight rows by population / rows sampled.
  */
final case class StratumDef(id: String, kind: ResolutionKind, quota: Int, definition: String)

/** What the stratum predicate reads. `commonSurname` is a label-free corpus statistic (the
  * surname's mention count in the loaded corpus is at least [[ReviewQueue.CommonSurnameMin]]).
  */
final case class StratumInput(
    kind: ResolutionKind,
    path: MatchPath,
    outcome: MatchOutcome,
    reasonCodes: Seq[String],
    score: Double,
    llmBand: Boolean,
    commonSurname: Boolean
)

object Strata:
  import ResolutionKind.{ResearcherIdentity as R, Work as W}

  val all: Seq[StratumDef] = Seq(
    StratumDef(
      "r-exact-accepted",
      R,
      10,
      "researcher, exact-id path, ACCEPTED (easy: shared ORCID or OpenAlex author ID)"
    ),
    StratumDef("r-exact-conflict", R, 14, "researcher, exact-id path, CONFLICT"),
    StratumDef("r-exact-rejected", R, 10, "researcher, exact-id path, REJECTED (ORCIDs differ)"),
    StratumDef(
      "r-same-record-rejected",
      R,
      8,
      "researcher, REJECTED by the same-record rule (two mentions on one work record)"
    ),
    StratumDef(
      "r-dblp-key-accepted-common-name",
      R,
      22,
      "researcher, ACCEPTED by the DBLP person-key rule, surname common in the corpus"
    ),
    StratumDef(
      "r-dblp-key-accepted-other",
      R,
      18,
      "researcher, ACCEPTED by the DBLP person-key rule, other surnames"
    ),
    StratumDef(
      "r-det-rejected-homonym-suffix",
      R,
      8,
      "researcher, deterministic-bibliographic, REJECTED (DBLP homonym suffixes differ)"
    ),
    StratumDef(
      "r-det-other",
      R,
      5,
      "researcher, deterministic-bibliographic, any other outcome or rule"
    ),
    StratumDef("r-prob-accepted", R, 18, "researcher, probabilistic, ACCEPTED (score >= accept)"),
    StratumDef(
      "r-prob-rejected-near-threshold",
      R,
      15,
      "researcher, probabilistic, REJECTED with score in [0.3, reject)"
    ),
    StratumDef("r-prob-rejected-low", R, 8, "researcher, probabilistic, REJECTED with score < 0.3"),
    StratumDef(
      "r-unresolved-below-band",
      R,
      15,
      "researcher, UNRESOLVED with score below the LLM band [reject, 0.6)"
    ),
    StratumDef(
      "r-band-llm-adjudicated",
      R,
      14,
      "researcher, LLM band [0.6, 0.9), sent to the (untrusted, fake) adjudicator; undecided"
    ),
    StratumDef(
      "r-band-budget-exhausted",
      R,
      14,
      "researcher, LLM band [0.6, 0.9), not sent because the run's call budget was spent; undecided"
    ),
    StratumDef("r-other", R, 4, "researcher, any decision not covered above"),
    StratumDef("w-exact-accepted", W, 6, "work, exact-id path, ACCEPTED (easy: shared identifier)"),
    StratumDef("w-exact-conflict", W, 14, "work, exact-id path, CONFLICT"),
    StratumDef(
      "w-exact-rejected",
      W,
      8,
      "work, exact-id path, REJECTED (authoritative identifiers differ)"
    ),
    StratumDef(
      "w-preprint-version-accepted",
      W,
      12,
      "work, ACCEPTED by the preprint-version rule (arXiv DOI against publisher DOI)"
    ),
    StratumDef(
      "w-det-accepted",
      W,
      8,
      "work, deterministic-bibliographic, ACCEPTED (title, year, and authors match)"
    ),
    StratumDef(
      "w-det-rejected-dblp-distinct",
      W,
      10,
      "work, deterministic-bibliographic, REJECTED (two DBLP records are distinct works)"
    ),
    StratumDef("w-probabilistic", W, 10, "work, probabilistic, any outcome"),
    StratumDef("w-llm", W, 5, "work, llm-adjudicated or LLM band"),
    StratumDef("w-other", W, 3, "work, any decision not covered above")
  )

  val byId: Map[String, StratumDef] = all.map(s => s.id -> s).toMap

  /** The stratum of one decision. Total: every decision gets exactly one stratum. */
  def classify(i: StratumInput): String =
    import MatchOutcome.*
    import MatchPath.*
    def has(c: String) = i.reasonCodes.contains(c)
    i.kind match
      case R =>
        if has("same-record-coauthors") then "r-same-record-rejected"
        else if i.llmBand && i.outcome == Unresolved then
          if i.path == LlmAdjudicated then "r-band-llm-adjudicated"
          else if has("llm-budget-exhausted") then "r-band-budget-exhausted"
          else "r-other"
        else
          (i.path, i.outcome) match
            case (ExactId, Accepted) => "r-exact-accepted"
            case (ExactId, Conflict) => "r-exact-conflict"
            case (ExactId, Rejected) => "r-exact-rejected"
            case (DeterministicBibliographic, Accepted) if has("dblp-person-key-agree") =>
              if i.commonSurname then "r-dblp-key-accepted-common-name"
              else "r-dblp-key-accepted-other"
            case (DeterministicBibliographic, Rejected) if has("dblp-homonym-suffix-differs") =>
              "r-det-rejected-homonym-suffix"
            case (DeterministicBibliographic, _) => "r-det-other"
            case (Probabilistic, Accepted) => "r-prob-accepted"
            case (Probabilistic, Rejected) =>
              if i.score >= 0.3 then "r-prob-rejected-near-threshold" else "r-prob-rejected-low"
            case (Probabilistic, Unresolved) => "r-unresolved-below-band"
            case _ => "r-other"
      case W =>
        if has("preprint-version") && i.outcome == Accepted then "w-preprint-version-accepted"
        else
          (i.path, i.outcome) match
            case (ExactId, Accepted) => "w-exact-accepted"
            case (ExactId, Conflict) => "w-exact-conflict"
            case (ExactId, Rejected) => "w-exact-rejected"
            case (DeterministicBibliographic, Accepted) => "w-det-accepted"
            case (DeterministicBibliographic, Rejected) if has("dblp-distinct-records") =>
              "w-det-rejected-dblp-distinct"
            case (Probabilistic, _) if !i.llmBand => "w-probabilistic"
            case (LlmAdjudicated, _) | (Probabilistic, _) => "w-llm"
            case _ => "w-other"

object ReviewQueue:
  val Version: String = "review-queue-v1"

  /** Seed of the calibration / held-out assignment and of the row order, fixed before labeling. */
  val SplitSeed: Long = 20261106L

  /** Share of each stratum's rows assigned to calibration (the rest is held out). */
  val CalibrationShare: Double = 0.3

  /** A surname is common when at least this many loaded mentions carry it. */
  val CommonSurnameMin: Int = 500

  val Labels: Seq[String] = Seq("same", "different", "unsure")

  /** The labeling template: evidence only. No outcome, score, path, rule, or proposal. */
  val LabelingColumns: Seq[String] = Seq(
    "row_id",
    "split",
    "resolution_kind",
    "left_record_id",
    "left_source",
    "left_source_key",
    "right_record_id",
    "right_source",
    "right_source_key",
    "left_name",
    "right_name",
    "left_title",
    "right_title",
    "left_venue",
    "right_venue",
    "left_year",
    "right_year",
    "left_coauthors",
    "right_coauthors",
    "left_affiliations",
    "right_affiliations",
    "left_identifiers",
    "right_identifiers",
    "label",
    "label_notes"
  )

  /** The decisions file, keyed by `row_id`, kept apart so the labeler is not anchored. */
  val DecisionColumns: Seq[String] = Seq(
    "row_id",
    "stratum",
    "stratum_population",
    "stratum_sample_size",
    "resolution_kind",
    "match_path",
    "outcome",
    "score",
    "confidence",
    "llm_band",
    "llm_proposed_outcome",
    "policy_version",
    "model_version",
    "decision_id",
    "candidate_id",
    "left_record_id",
    "right_record_id",
    "reason_codes",
    "rules_fired",
    "features_json"
  )

  val StrataColumns: Seq[String] = Seq(
    "stratum",
    "resolution_kind",
    "definition",
    "population",
    "quota",
    "sampled",
    "calibration_rows",
    "held_out_rows"
  )

  /** Deterministic sampling priority of a decision (smaller is sampled first). */
  def priority(seed: String, decisionKey: String): Long =
    java.lang.Long.parseUnsignedLong(
      StableHash.textSha256(s"$seed|$decisionKey").stripPrefix("sha256:").take(15),
      16
    )

  def format(d: Double): String =
    if d == math.rint(d) && math.abs(d) < 1e15 then d.toLong.toString
    else java.math.BigDecimal(d).round(java.math.MathContext(6)).stripTrailingZeros.toPlainString

  def featuresJson(f: Map[String, Double]): String =
    "{" + f.toSeq.sortBy(_._1).map((k, v) => s"\"$k\":${format(v)}").mkString(",") + "}"

  private def shuffle[A](xs: IndexedSeq[A], rnd: java.util.Random): IndexedSeq[A] =
    val a = xs.toArray[Any]
    var i = a.length - 1
    while i > 0 do
      val j = rnd.nextInt(i + 1)
      val t = a(i)
      a(i) = a(j)
      a(j) = t
      i -= 1
    a.toIndexedSeq.asInstanceOf[IndexedSeq[A]]

  /** A frozen row: the sampled decision, its stratum, row ID, and split. */
  final case class QueueRow(rowId: String, split: String, stratum: String, row: ReviewRow)

  /** Assigns splits and row IDs with [[SplitSeed]]: within each stratum the rows (sorted by
    * decision ID) are shuffled and the first round(share * n) become calibration; then all rows are
    * shuffled together and numbered, so the row order reveals no stratum or outcome.
    */
  def assign(selected: Map[String, Seq[ReviewRow]], seed: Long = SplitSeed): Seq[QueueRow] =
    val withSplit = selected.toSeq.sortBy(_._1).flatMap { (stratum, rows) =>
      val rnd = java.util.Random(seed ^ stratum.hashCode.toLong)
      val shuffled = shuffle(rows.sortBy(_.decisionId).toIndexedSeq, rnd)
      val nCal = math.round(CalibrationShare * shuffled.size).toInt
      shuffled.zipWithIndex
        .map((r, i) => (stratum, if i < nCal then "calibration" else "held-out", r))
    }
    val order = shuffle(withSplit.sortBy(_._3.decisionId).toIndexedSeq, java.util.Random(seed))
    order.zipWithIndex.map { case ((stratum, split, r), i) =>
      QueueRow(f"rq-${i + 1}%04d", split, stratum, r)
    }

  def renderDecisions(
      rows: Seq[QueueRow],
      population: Map[String, Long],
      sampled: Map[String, Int]
  ): String =
    val body = rows.sortBy(_.rowId).map { q =>
      val r = q.row
      Tsv.row(
        Seq(
          q.rowId,
          q.stratum,
          population.getOrElse(q.stratum, 0L).toString,
          sampled.getOrElse(q.stratum, 0).toString,
          r.kind.wire,
          r.path.wire,
          r.outcome.wire,
          format(r.score),
          format(r.confidence),
          r.llmBand.toString,
          r.llmProposal.getOrElse(""),
          r.policyVersion,
          r.modelVersion.getOrElse(""),
          r.decisionId,
          r.candidateId.getOrElse(""),
          r.left.recordId.value,
          r.right.recordId.value,
          r.reasonCodes.mkString(";"),
          r.rulesFired.mkString(";"),
          featuresJson(r.features)
        )
      )
    }
    (Tsv.row(DecisionColumns) +: body).mkString("", "\n", "\n")

  def renderStrata(rows: Seq[QueueRow], population: Map[String, Long]): String =
    val body = Strata.all.map { s =>
      val mine = rows.filter(_.stratum == s.id)
      Tsv.row(
        Seq(
          s.id,
          s.kind.wire,
          s.definition,
          population.getOrElse(s.id, 0L).toString,
          s.quota.toString,
          mine.size.toString,
          mine.count(_.split == "calibration").toString,
          mine.count(_.split == "held-out").toString
        )
      )
    }
    (Tsv.row(StrataColumns) +: body).mkString("", "\n", "\n")

/** The side-by-side evidence of one record, as plain text cells. */
final case class Evidence(
    name: String,
    title: String,
    venue: String,
    year: String,
    coauthors: String,
    affiliations: String,
    identifiers: String
)

object Evidence:
  val missing: Evidence = Evidence("", "(no source record)", "", "", "", "", "")

object LabelingTemplate:
  def render(rows: Seq[ReviewQueue.QueueRow], evidence: RecordRef => Evidence): String =
    val body = rows.sortBy(_.rowId).map { q =>
      val l = evidence(q.row.left)
      val r = evidence(q.row.right)
      Tsv.row(
        Seq(
          q.rowId,
          q.split,
          q.row.kind.wire,
          q.row.left.recordId.value,
          q.row.left.source.wire,
          q.row.left.sourceKey,
          q.row.right.recordId.value,
          q.row.right.source.wire,
          q.row.right.sourceKey,
          l.name,
          r.name,
          l.title,
          r.title,
          l.venue,
          r.venue,
          l.year,
          r.year,
          l.coauthors,
          r.coauthors,
          l.affiliations,
          r.affiliations,
          l.identifiers,
          r.identifiers,
          "",
          ""
        )
      )
    }
    (Tsv.row(ReviewQueue.LabelingColumns) +: body).mkString("", "\n", "\n")

/** Bottom-k sampler per stratum, with population counts. Not thread-safe: one per worker, then
  * [[merge]]. `quota` gives each stratum's k.
  */
final class StratifiedSampler(val seed: String, quota: String => Int):
  private val kept = mutable.HashMap.empty[String, mutable.TreeMap[Long, ReviewRow]]
  private val counts = mutable.HashMap.empty[String, Long]

  /** Offers one decision. `row` is built only if the decision would be kept. */
  def offer(stratum: String, decisionKey: String, row: => ReviewRow): Unit =
    counts(stratum) = counts.getOrElse(stratum, 0L) + 1L
    val k = quota(stratum)
    if k > 0 then
      val p = ReviewQueue.priority(seed, decisionKey)
      val tree = kept.getOrElseUpdate(stratum, mutable.TreeMap.empty[Long, ReviewRow])
      if tree.size < k then tree(p) = row
      else if p < tree.lastKey then
        tree(p) = row
        tree.remove(tree.lastKey)

  def merge(other: StratifiedSampler): Unit =
    other.counts.foreach((s, n) => counts(s) = counts.getOrElse(s, 0L) + n)
    other.kept.foreach { (s, t) =>
      val tree = kept.getOrElseUpdate(s, mutable.TreeMap.empty[Long, ReviewRow])
      t.foreach((p, r) => tree(p) = r)
      while tree.size > quota(s) do tree.remove(tree.lastKey)
    }

  def population: Map[String, Long] = counts.toMap
  def retained: Map[String, Seq[ReviewRow]] = kept.view.mapValues(_.values.toSeq).toMap
