package scholarchain.er.eval

import scholarchain.core.model.MatchOutcome
import scholarchain.er.policy.{MatchPath, ResolutionKind}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** The gold-set evaluation harness (`er-gold-evaluation-v2`).
  *
  *   - Reads labels only through [[LabelLoader]], from the frozen review-queue files: the labeling
  *     template, the decisions file (joined on `row_id`), and the strata table.
  *   - The `split` column decides use: `calibration` rows feed only the threshold-sensitivity grid
  *     (to choose future thresholds); `held-out` rows feed the reported metrics. Never both.
  *   - Held-out metrics are stratum-weighted (population / labelled rows per stratum) with
  *     stratified-bootstrap 95% intervals, plus unweighted confusions and per-stratum `same` rates
  *     with Wilson intervals. Researcher identity and work are evaluated separately, overall and by
  *     match path.
  *   - With no `same` or `different` label it reports `PENDING HUMAN LABELS` and computes nothing.
  *   - A file set whose names contain `synthetic-not-gold` (or `--synthetic true`) is stamped as a
  *     harness check whose numbers are not results.
  */
object Evaluation:
  val HeldOut = "held-out"
  val Calibration = "calibration"
  val SyntheticMarker = "synthetic-not-gold"
  val Harness = "er-gold-evaluation-v2"

  val AcceptGrid: Seq[Double] = Seq(0.70, 0.75, 0.80, 0.85, 0.90, 0.95, 0.98)
  val RejectGrid: Seq[Double] = Seq(0.20, 0.30, 0.40, 0.50, 0.60)

  private def opt(d: Option[Double]): ujson.Value = d.fold(ujson.Null: ujson.Value)(ujson.Num(_))

  private def est(e: Estimate): ujson.Obj =
    ujson.Obj("value" -> opt(e.value), "ci95Low" -> opt(e.low), "ci95High" -> opt(e.high))

  def confusionJson(c: Confusion): ujson.Obj =
    ujson.Obj(
      "labelled" -> c.labelled,
      "confusion" -> ujson.Obj(
        "same" -> ujson.Obj(
          "ACCEPTED" -> c.sameAccepted,
          "REJECTED" -> c.sameRejected,
          "UNRESOLVED" -> c.sameUnresolved,
          "CONFLICT" -> c.sameConflict
        ),
        "different" -> ujson.Obj(
          "ACCEPTED" -> c.differentAccepted,
          "REJECTED" -> c.differentRejected,
          "UNRESOLVED" -> c.differentUnresolved,
          "CONFLICT" -> c.differentConflict
        )
      ),
      "precision" -> opt(c.precision),
      "recall" -> opt(c.recall),
      "decidedRecall" -> opt(c.decidedRecall),
      "f1" -> opt(c.f1),
      "coverage" -> opt(c.coverage)
    )

  def slice(rows: Seq[LabeledRow], q: LabeledQueue): ujson.Obj =
    val l = rows.filter(_.decided)
    val pop: String => Long = h => q.strata.get(h).fold(0L)(_.population)
    val w = WeightedEstimate.estimate(l, pop)
    val kinds = rows.map(_.kind).distinct
    val strataInScope = q.strata.values.filter(s => kinds.contains(s.kind))
    val covered = l.map(_.stratum).toSet
    val totalPop = strataInScope.map(_.population).sum.toDouble
    val coveredPop = strataInScope.filter(s => covered(s.stratum)).map(_.population).sum.toDouble
    ujson.Obj(
      "labelledRows" -> l.size,
      "unweighted" -> confusionJson(Confusion.of(l.map(r => r -> r.outcome))),
      "stratumWeighted" -> ujson.Obj(
        "precision" -> est(w("precision")),
        "recall" -> est(w("recall")),
        "f1" -> est(w("f1")),
        "populationShareWithLabelledRows" -> opt(Option.when(totalPop > 0)(coveredPop / totalPop)),
        "note" -> "recall is over decided candidate pairs only; pairs never produced by blocking are reported by the blocking-recall metrics"
      )
    )

  def strataRates(rows: Seq[LabeledRow]): ujson.Obj =
    ujson.Obj.from(rows.filter(_.decided).groupBy(_.stratum).toSeq.sortBy(_._1).map { (h, rs) =>
      val k = rs.count(_.label.contains(Label.Same))
      h -> ujson.Obj("labelled" -> rs.size, "sameRate" -> est(WeightedEstimate.wilson(k, rs.size)))
    })

  def errors(rows: Seq[LabeledRow], limit: Int): ujson.Obj =
    def row(r: LabeledRow) = ujson.Obj(
      "rowId" -> r.rowId,
      "stratum" -> r.stratum,
      "resolutionKind" -> r.kind.wire,
      "matchPath" -> r.path.wire,
      "outcome" -> r.outcome.wire,
      "score" -> r.score,
      "decisionId" -> r.decisionId,
      "leftRecordId" -> r.leftRecordId,
      "rightRecordId" -> r.rightRecordId,
      "reasonCodes" -> r.reasonCodes
    )
    val l = rows.filter(_.decided)
    val fp = l.filter(r => r.label.contains(Label.Different) && r.outcome == MatchOutcome.Accepted)
    val fn = l.filter(r => r.label.contains(Label.Same) && r.outcome != MatchOutcome.Accepted)
    ujson.Obj(
      "falsePositivesTotal" -> fp.size,
      "falseNegativesTotal" -> fn.size,
      "falsePositives" -> ujson.Arr.from(fp.sortBy(r => (-r.score, r.rowId)).take(limit).map(row)),
      "falseNegatives" -> ujson.Arr.from(fn.sortBy(r => (r.score, r.rowId)).take(limit).map(row))
    )

  /** Precision, recall, F1, and coverage of score-driven calibration rows under alternative
    * thresholds (unweighted and stratum-weighted).
    */
  def sensitivity(rows: Seq[LabeledRow], q: LabeledQueue): ujson.Arr =
    val pop: String => Long = h => q.strata.get(h).fold(0L)(_.population)
    val scored = rows.filter(r =>
      r.decided && (r.path == MatchPath.Probabilistic || r.path == MatchPath.LlmAdjudicated)
    )
    ujson.Arr.from(for
      acc <- AcceptGrid
      rej <- RejectGrid
      if rej < acc
    yield
      val relabelled = scored.map(r => r.copy(outcome = Rethreshold.outcome(r.score, acc, rej)))
      val c = Confusion.of(relabelled.map(r => r -> r.outcome))
      val t = WeightedEstimate.totals(relabelled, pop)
      ujson.Obj(
        "accept" -> acc,
        "reject" -> rej,
        "rows" -> c.labelled,
        "precision" -> opt(c.precision),
        "recall" -> opt(c.recall),
        "f1" -> opt(c.f1),
        "coverage" -> opt(c.coverage),
        "weightedPrecision" -> opt(WeightedEstimate.precision(t)),
        "weightedRecall" -> opt(WeightedEstimate.recall(t))
      ))

  /** LLM proposals (accept, reject, abstain) against labels, for band rows. */
  def llmProposals(rows: Seq[LabeledRow]): ujson.Obj =
    val l = rows.filter(r => r.decided && r.llmProposal.isDefined)
    val counts =
      l.groupBy(r => (r.label.get.wire, r.llmProposal.get)).view.mapValues(_.size)
    ujson.Obj.from(counts.toSeq.sortBy(_._1).map { case ((lab, prop), n) =>
      s"$lab/$prop" -> ujson.Num(n)
    })

  def byKind(rows: Seq[LabeledRow], q: LabeledQueue, errorLimit: Int): ujson.Obj =
    ujson.Obj.from(ResolutionKind.values.toSeq.map { k =>
      val rk = rows.filter(_.kind == k)
      k.wire -> ujson.Obj(
        "overall" -> slice(rk, q),
        "byMatchPath" -> ujson.Obj.from(
          MatchPath.values.toSeq
            .sortBy(_.order)
            .map(p => p.wire -> slice(rk.filter(_.path == p), q))
        ),
        "sameRateByStratum" -> strataRates(rk),
        "errorAnalysis" -> errors(rk, errorLimit),
        "llmProposalsVsLabels" -> llmProposals(rk)
      )
    })

  def evaluate(
      q: LabeledQueue,
      source: String,
      synthetic: Boolean,
      errorLimit: Int = 10
  ): ujson.Obj =
    val rows = q.rows
    val labelledCount = rows.count(_.decided)
    val status =
      if synthetic then "SYNTHETIC-NOT-GOLD: harness check only; these numbers are not results"
      else if labelledCount == 0 then "PENDING HUMAN LABELS"
      else "HELD-OUT RESULTS"
    val base = ujson.Obj(
      "harness" -> Harness,
      "source" -> source,
      "dataStatus" -> status,
      "rows" -> rows.size,
      "labelledSameOrDifferent" -> labelledCount,
      "unsure" -> rows.count(_.label.contains(Label.Unsure)),
      "unlabelled" -> rows.count(_.label.isEmpty),
      "splits" -> ujson.Obj.from(
        rows.groupBy(_.split).toSeq.sortBy(_._1).map((s, rs) => s -> ujson.Num(rs.size))
      ),
      "strata" -> q.strata.size
    )
    if labelledCount == 0 then
      base("results") = "PENDING HUMAN LABELS: no row has a same or different label yet"
      base
    else
      base("heldOutResults") = byKind(rows.filter(_.split == HeldOut), q, errorLimit)
      base("calibrationOnly") = ujson.Obj(
        "note" -> "calibration split; used to choose future thresholds; not a result",
        "thresholdSensitivity" -> ujson.Obj.from(ResolutionKind.values.toSeq.map { k =>
          k.wire -> sensitivity(rows.filter(r => r.split == Calibration && r.kind == k), q)
        })
      )
      base

  def main(args: Array[String]): Unit =
    val m =
      args.toSeq.grouped(2).collect { case Seq(k, v) if k.startsWith("--") => k.drop(2) -> v }.toMap
    (m.get("labeling"), m.get("decisions"), m.get("strata"), m.get("out")) match
      case (Some(l), Some(d), Some(s), Some(o)) =>
        val files = Seq(l, d, s).map(Paths.get(_).toAbsolutePath.normalize)
        val synthetic = m.get("synthetic").contains("true") ||
          files.forall(_.getFileName.toString.contains(SyntheticMarker))
        LabelLoader.load(files(0), files(1), files(2)) match
          case Left(errs) =>
            System.err.println(s"label files invalid: ${errs.take(20).mkString("; ")}")
            sys.exit(3)
          case Right(q) =>
            val report = evaluate(q, files.mkString(" + "), synthetic)
            val out = Paths.get(o).toAbsolutePath.normalize
            Files.createDirectories(out.getParent)
            Files.write(out, ujson.write(report, indent = 2).getBytes(UTF_8))
            println(s"[eval] ${report("dataStatus").str}: ${q.rows.size} rows -> $out")
      case _ =>
        System.err.println(
          "usage: --labeling <labeling.tsv> --decisions <decisions.tsv> --strata <strata.tsv> --out <report.json> [--synthetic true]"
        )
        sys.exit(2)
