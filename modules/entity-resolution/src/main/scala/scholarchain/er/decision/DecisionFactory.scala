package scholarchain.er.decision

import scholarchain.core.CoreError
import scholarchain.core.ids.StableRef
import scholarchain.core.model.{MatchDecision, Provenance}

/** Writes a [[Verdict]] as core's `MatchDecision` (the only decision record; this module never
  * defines another). Every decision carries its feature values, the policy version, the fired
  * rules (the first is `path:<match path>`), and, for LLM-adjudicated decisions, the model version.
  */
object DecisionFactory:
  def build(
      v: Verdict,
      sourceId: StableRef,
      targetId: StableRef,
      policyVersion: String,
      decidedAt: String,
      provenance: Provenance
  ): Either[List[CoreError], MatchDecision] =
    MatchDecision.create(
      sourceId = sourceId,
      targetId = targetId,
      features = v.features.filter((_, x) => !x.isNaN && !x.isInfinite),
      decision = v.outcome,
      confidence = math.max(0.0, math.min(1.0, v.confidence)),
      reasonCodes = v.reasonCodes,
      rulesFired = v.rulesFired,
      policyVersion = policyVersion,
      modelVersion = v.modelVersion,
      decidedAt = decidedAt,
      provenance = provenance
    )
