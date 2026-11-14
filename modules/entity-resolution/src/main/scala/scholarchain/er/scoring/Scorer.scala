package scholarchain.er.scoring

import scholarchain.core.model.MatchEntityKind
import scholarchain.er.policy.{PolicyConfig, WeightSet}

/** Band of a score under the policy thresholds. */
enum ScoreBand:
  case Accept, Reject, Unresolved

/** The probabilistic score of er-policy-v1:
  *
  * {{{
  * score = logistic( bias + sum over weighted features f present in the vector of w_f * (x_f - p_f) )
  * }}}
  *
  * The weights and pivots are fixed in the policy resource, set before any label exists. An absent
  * feature contributes nothing, so missing evidence moves the score neither way.
  */
final class Scorer(policy: PolicyConfig):
  private def weights(kind: MatchEntityKind): WeightSet = kind match
    case MatchEntityKind.Work => policy.workWeights
    case _ => policy.researcherWeights

  def logit(kind: MatchEntityKind, features: Map[String, Double]): Double =
    val w = weights(kind)
    w.bias + w.terms.iterator.map { t =>
      features.get(t.feature).fold(0.0)(x => t.weight * (x - t.pivot))
    }.sum

  def score(kind: MatchEntityKind, features: Map[String, Double]): Double =
    Scorer.logistic(logit(kind, features))

  def band(score: Double): ScoreBand =
    val t = policy.thresholds
    if score >= t.accept then ScoreBand.Accept
    else if score < t.reject then ScoreBand.Reject
    else ScoreBand.Unresolved

object Scorer:
  def logistic(x: Double): Double = 1.0 / (1.0 + math.exp(-x))
