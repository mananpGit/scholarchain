package scholarchain.er.eval

import scholarchain.core.model.MatchOutcome

/** Unweighted counts of one evaluation slice. Positive prediction = ACCEPTED. A pair labelled
  * `same` that ends REJECTED, UNRESOLVED, or CONFLICT is a false negative for strict recall.
  */
final case class Confusion(
    sameAccepted: Double,
    sameRejected: Double,
    sameUnresolved: Double,
    sameConflict: Double,
    differentAccepted: Double,
    differentRejected: Double,
    differentUnresolved: Double,
    differentConflict: Double
):
  def tp: Double = sameAccepted
  def fp: Double = differentAccepted
  def fn: Double = sameRejected + sameUnresolved + sameConflict
  def labelled: Double =
    sameAccepted + sameRejected + sameUnresolved + sameConflict + differentAccepted +
      differentRejected + differentUnresolved + differentConflict

  private def ratio(a: Double, b: Double): Option[Double] = if b == 0 then None else Some(a / b)

  def precision: Option[Double] = ratio(tp, tp + fp)

  /** Strict recall: every labelled `same` not ACCEPTED counts as missed. */
  def recall: Option[Double] = ratio(tp, tp + fn)

  /** Recall among `same` pairs that received a definite outcome. */
  def decidedRecall: Option[Double] = ratio(tp, tp + sameRejected)

  def f1: Option[Double] =
    for
      p <- precision
      r <- recall
      if p + r > 0
    yield 2 * p * r / (p + r)

  /** Share of labelled rows with a definite outcome (ACCEPTED or REJECTED). */
  def coverage: Option[Double] =
    ratio(sameAccepted + sameRejected + differentAccepted + differentRejected, labelled)

object Confusion:
  val empty: Confusion = Confusion(0, 0, 0, 0, 0, 0, 0, 0)

  /** Builds a confusion over rows labelled `same` or `different`, each counted with its weight. */
  def of(
      rows: Seq[(LabeledRow, MatchOutcome)],
      weight: LabeledRow => Double = _ => 1.0
  ): Confusion =
    rows.foldLeft(empty) { case (c, (r, predicted)) =>
      val w = weight(r)
      (r.label, predicted) match
        case (Some(Label.Same), MatchOutcome.Accepted) => c.copy(sameAccepted = c.sameAccepted + w)
        case (Some(Label.Same), MatchOutcome.Rejected) => c.copy(sameRejected = c.sameRejected + w)
        case (Some(Label.Same), MatchOutcome.Unresolved) =>
          c.copy(sameUnresolved = c.sameUnresolved + w)
        case (Some(Label.Same), MatchOutcome.Conflict) => c.copy(sameConflict = c.sameConflict + w)
        case (Some(Label.Different), MatchOutcome.Accepted) =>
          c.copy(differentAccepted = c.differentAccepted + w)
        case (Some(Label.Different), MatchOutcome.Rejected) =>
          c.copy(differentRejected = c.differentRejected + w)
        case (Some(Label.Different), MatchOutcome.Unresolved) =>
          c.copy(differentUnresolved = c.differentUnresolved + w)
        case (Some(Label.Different), MatchOutcome.Conflict) =>
          c.copy(differentConflict = c.differentConflict + w)
        case _ => c
    }

/** Outcome a fixed pair of thresholds would give a score-driven row. */
object Rethreshold:
  def outcome(score: Double, accept: Double, reject: Double): MatchOutcome =
    if score >= accept then MatchOutcome.Accepted
    else if score < reject then MatchOutcome.Rejected
    else MatchOutcome.Unresolved

/** A point estimate with a 95% interval (`None` when not estimable). */
final case class Estimate(value: Option[Double], low: Option[Double], high: Option[Double])

/** Stratum-weighted estimates over the population of decisions.
  *
  * Each labelled row stands for `N_h / n_h` decisions of its stratum `h` (`N_h` = stratum
  * population, `n_h` = rows of `h` labelled `same` or `different` in the slice). Totals are
  * Horvitz-Thompson sums; precision and recall are ratio estimators of those totals. Intervals are
  * percentile intervals of a stratified bootstrap (rows resampled with replacement within each
  * stratum, `replicates` times, fixed `seed`). Strata with no labelled row in the slice contribute
  * nothing, and the share of population they hold is reported as unestimated.
  */
object WeightedEstimate:
  final case class Totals(acceptedSame: Double, accepted: Double, same: Double, population: Double)

  def totals(rows: Seq[LabeledRow], population: String => Long): Totals =
    rows.filter(_.decided).groupBy(_.stratum).foldLeft(Totals(0, 0, 0, 0)) { case (t, (h, rs)) =>
      val w = population(h).toDouble / rs.size
      val acc = rs.count(_.outcome == MatchOutcome.Accepted)
      val same = rs.count(_.label.contains(Label.Same))
      val accSame =
        rs.count(r => r.outcome == MatchOutcome.Accepted && r.label.contains(Label.Same))
      Totals(
        t.acceptedSame + w * accSame,
        t.accepted + w * acc,
        t.same + w * same,
        t.population + population(h)
      )
    }

  private def ratio(a: Double, b: Double): Option[Double] = if b <= 0 then None else Some(a / b)

  def precision(t: Totals): Option[Double] = ratio(t.acceptedSame, t.accepted)
  def recall(t: Totals): Option[Double] = ratio(t.acceptedSame, t.same)
  def f1(t: Totals): Option[Double] =
    for
      p <- precision(t)
      r <- recall(t)
      if p + r > 0
    yield 2 * p * r / (p + r)

  private def percentile(xs: Array[Double], q: Double): Option[Double] =
    if xs.isEmpty then None
    else
      val s = xs.sorted
      Some(s(math.min(s.length - 1, math.max(0, math.round(q * (s.length - 1)).toInt))))

  /** Precision, recall, and F1 with stratified-bootstrap intervals. */
  def estimate(
      rows: Seq[LabeledRow],
      population: String => Long,
      replicates: Int = 2000,
      seed: Long = 20261106L
  ): Map[String, Estimate] =
    val decided = rows.filter(_.decided)
    val byStratum =
      decided.groupBy(_.stratum).toSeq.sortBy(_._1).map((h, rs) => h -> rs.toIndexedSeq)
    val point = totals(decided, population)
    val rnd = java.util.Random(seed)
    val ps = Array.newBuilder[Double]
    val rs = Array.newBuilder[Double]
    val fs = Array.newBuilder[Double]
    if byStratum.nonEmpty then
      (0 until replicates).foreach { _ =>
        val sample = byStratum.flatMap { (_, xs) =>
          IndexedSeq.fill(xs.size)(xs(rnd.nextInt(xs.size)))
        }
        val t = totals(sample, population)
        precision(t).foreach(ps += _)
        recall(t).foreach(rs += _)
        f1(t).foreach(fs += _)
      }
    def est(v: Option[Double], xs: Array[Double]) =
      Estimate(v, v.flatMap(_ => percentile(xs, 0.025)), v.flatMap(_ => percentile(xs, 0.975)))
    Map(
      "precision" -> est(precision(point), ps.result()),
      "recall" -> est(recall(point), rs.result()),
      "f1" -> est(f1(point), fs.result())
    )

  /** Wilson 95% interval of a proportion `k / n`. */
  def wilson(k: Int, n: Int): Estimate =
    if n == 0 then Estimate(None, None, None)
    else
      val z = 1.959964
      val p = k.toDouble / n
      val d = 1 + z * z / n
      val c = (p + z * z / (2 * n)) / d
      val h = z * math.sqrt(p * (1 - p) / n + z * z / (4.0 * n * n)) / d
      Estimate(Some(p), Some(math.max(0, c - h)), Some(math.min(1, c + h)))
