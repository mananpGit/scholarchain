package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.CanonicalMaps.given
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** One entity-resolution decision about an ordered `(sourceId, targetId)` pair.
  *
  * Lives in core by human directive. Entity-resolution produces it, spark and storage read it,
  * and nobody redefines it.
  *
  *   - `decisionId` = [[StableIds.decisionId]] of `(sourceId, targetId, policyVersion, runId)`.
  *   - `sourceId` and `targetId` are different and come from the same entity family: author
  *     mentions and researchers (in any combination), or two works, two venues, or two
  *     institutions.
  *   - `features` maps feature names to finite values; JSON keys are written in ascending order.
  *   - `confidence` is in [0, 1].
  *   - `reasonCodes` and `rulesFired` are distinct tokens. A `CONFLICT` decision must carry at
  *     least one reason code, so it can be routed to review with its cause. Every decision must
  *     have at least one feature or one fired rule.
  *   - `policyVersion` and the optional `modelVersion` (model or prompt version) are tokens.
  *   - `runId` must equal `provenance.runId`.
  *   - `decidedAt` is a canonical ISO-8601 UTC instant (`Instant.toString`). It is audit
  *     metadata only and feeds no ID or hash.
  */
final case class MatchDecision(
    schemaVersion: Int,
    decisionId: DecisionId,
    sourceId: StableRef,
    targetId: StableRef,
    features: Map[String, Double],
    decision: MatchOutcome,
    confidence: Double,
    reasonCodes: Seq[String],
    rulesFired: Seq[String],
    policyVersion: String,
    modelVersion: Option[String],
    runId: RunId,
    decidedAt: String,
    provenance: Provenance
) derives ReadWriter

object MatchDecision:
  /** Entity families a decision may link. Mentions resolve to researchers, so they share one. */
  private val Families: Seq[Set[IdKind]] = Seq(
    Set(IdKind.Mention, IdKind.Researcher),
    Set(IdKind.Work),
    Set(IdKind.Venue),
    Set(IdKind.Institution)
  )

  private def family(k: IdKind): Option[Set[IdKind]] = Families.find(_.contains(k))

  /** Builds a current-version decision with its ID computed; `runId` is taken from
    * `provenance`.
    */
  def create(
      sourceId: StableRef,
      targetId: StableRef,
      features: Map[String, Double],
      decision: MatchOutcome,
      confidence: Double,
      reasonCodes: Seq[String],
      rulesFired: Seq[String],
      policyVersion: String,
      modelVersion: Option[String],
      decidedAt: String,
      provenance: Provenance
  ): Either[List[CoreError], MatchDecision] =
    StableIds
      .decisionId(sourceId, targetId, policyVersion, provenance.runId)
      .left
      .map(List(_))
      .flatMap { id =>
        val d = MatchDecision(
          SchemaVersions.MatchDecision.current,
          id,
          sourceId,
          targetId,
          features,
          decision,
          confidence,
          reasonCodes,
          rulesFired,
          policyVersion,
          modelVersion,
          provenance.runId,
          decidedAt,
          provenance
        )
        contract.validate(d) match
          case Nil => Right(d)
          case errors => Left(errors)
      }

  private def rules(r: MatchDecision): List[CoreError] =
    val endpoints =
      (family(r.sourceId.kind), family(r.targetId.kind)) match
        case (None, _) =>
          List(CoreError.InvalidField("sourceId", s"not a resolvable entity: ${r.sourceId.value}"))
        case (_, None) =>
          List(CoreError.InvalidField("targetId", s"not a resolvable entity: ${r.targetId.value}"))
        case (Some(a), Some(b)) if a != b =>
          List(
            CoreError.InvalidField(
              "targetId",
              s"${r.targetId.kind.prefix}: cannot be matched with ${r.sourceId.kind.prefix}:"
            )
          )
        case _ =>
          if r.sourceId.value == r.targetId.value then List(CoreError.SelfPair(r.sourceId.value))
          else Nil
    val featureRules = r.features.toList.sortBy(_._1).flatMap { (k, v) =>
      Checks.token("features.key", k) ++ Checks.finite(s"features.$k", v)
    }
    val grounded =
      if r.features.isEmpty && r.rulesFired.isEmpty then
        List(CoreError.InvalidField("features", "a decision needs a feature or a fired rule"))
      else Nil
    val conflict =
      if r.decision == MatchOutcome.Conflict && r.reasonCodes.isEmpty then
        List(CoreError.InvalidField("reasonCodes", "a CONFLICT decision must carry reason codes"))
      else Nil
    val policyErrors = Checks.token("policyVersion", r.policyVersion)
    val idErrors =
      if policyErrors.nonEmpty then Nil
      else
        StableIds
          .decisionId(r.sourceId, r.targetId, r.policyVersion, r.runId)
          .fold(List(_), id => Checks.sameId("decisionId", id.value, r.decisionId.value))
    val runMatches =
      if r.provenance != null && r.provenance.runId != r.runId then
        List(CoreError.IdMismatch("runId", r.provenance.runId.value, r.runId.value))
      else Nil
    endpoints ++ featureRules ++ grounded ++ Checks.confidence("confidence", r.confidence) ++
      r.reasonCodes.toList.flatMap(Checks.token("reasonCodes", _)) ++
      Checks.distinct("reasonCodes", r.reasonCodes) ++ conflict ++
      r.rulesFired.toList.flatMap(Checks.token("rulesFired", _)) ++
      Checks.distinct("rulesFired", r.rulesFired) ++ policyErrors ++
      r.modelVersion.toList.flatMap(Checks.token("modelVersion", _)) ++ idErrors ++ runMatches ++
      Checks.instantUtc("decidedAt", r.decidedAt) ++ Rules.provenance(r.provenance, r)

  given contract: RecordContract[MatchDecision] =
    RecordContract.of[MatchDecision](
      "MatchDecision",
      SchemaVersions.MatchDecision,
      provenance = true
    )(_.schemaVersion)(rules)
