package scholarchain.er.decision

import scholarchain.core.model.{MatchEntityKind, MatchOutcome}
import scholarchain.er.features.{FeatureExtractor, PairInputs, SideLookup}
import scholarchain.er.features.FeatureCatalog as F
import scholarchain.er.llm.AdjudicationOutcome
import scholarchain.er.policy.{MatchPath, PolicyConfig}
import scholarchain.er.scoring.{ScoreBand, Scorer}

/** What the exact-identifier stage already knows about two records. Built from J04b
  * `ExactIdentifierMatch` groups before any candidate is scored.
  */
trait ExactView:
  /** The identifier type that put both records in one accepted exact cluster, if any. */
  def sameCluster(a: String, b: String): Option[String]

  /** The exact group whose identifier disagreement separates the two records, if any. */
  def conflictBetween(a: String, b: String): Option[String]

object ExactView:
  val empty: ExactView = new ExactView:
    def sameCluster(a: String, b: String): Option[String] = None
    def conflictBetween(a: String, b: String): Option[String] = None

/** The LLM step applied to a verdict, kept for explanation and the review queue. */
final case class LlmTrace(
    modelVersion: String,
    promptVersion: String,
    proposal: Option[AdjudicationOutcome],
    valid: Boolean,
    errors: Seq[String],
    cacheHit: Boolean,
    applied: Boolean
)

/** A policy verdict for one pair, before it is written as a core `MatchDecision`.
  *
  * `counterfactuals` maps a v2 rule name to the `(path, outcome)` the pair would have had without
  * that rule, when the rule changed it; `notes` are the feature guards that fired. Both feed
  * counters only and are not written into the decision.
  */
final case class Verdict(
    outcome: MatchOutcome,
    path: MatchPath,
    score: Double,
    confidence: Double,
    reasonCodes: Vector[String],
    rulesFired: Vector[String],
    features: Map[String, Double],
    llmEligible: Boolean,
    llm: Option[LlmTrace],
    counterfactuals: Map[String, (MatchPath, MatchOutcome)] = Map.empty,
    notes: List[String] = Nil
):
  def modelVersion: Option[String] = llm.map(_.modelVersion)

object DecisionEngine:
  val SameRecordRule = "same-record-coauthors"
  val RepositoryUrlRule = "repository-url"
  val PreprintVersionRule = "preprint-version"

/** The ordered decision policy of er-policy-v2:
  *
  *   0. same-record rule: two author mentions on one source work record are different people
  *      (REJECTED before scoring);
  *   1. exact identifiers (clusters from the identifier index, then candidate identifiers);
  *   2. deterministic bibliographic rules (including the preprint-version rule);
  *   3. the probabilistic score;
  *   4. outside this class, under a budget, the LLM band.
  *
  * Pure: it reads the pair, side information, exact clusters, and the policy, never labels.
  */
final class DecisionEngine(policy: PolicyConfig, side: SideLookup, exact: ExactView):
  import DecisionEngine.*
  private val extractor = FeatureExtractor(policy, side)
  private val scorer = Scorer(policy)
  private val rules = policy.deterministic

  /** The same-record verdict, replacing `displaced` (the verdict the pair would otherwise get).
    * When the displaced verdict rests on an agreeing authoritative identifier, the anomaly is
    * recorded as a second reason code.
    */
  def sameRecord(displaced: Verdict): Verdict =
    val idAgrees =
      displaced.reasonCodes.exists(c => c == "orcid-agree" || c.startsWith("shared-"))
    displaced.copy(
      outcome = MatchOutcome.Rejected,
      path = MatchPath.DeterministicBibliographic,
      confidence = DeterministicConfidence,
      reasonCodes =
        (SameRecordRule +: Option.when(idAgrees)("identifier-shared-within-record").toVector),
      rulesFired = Vector(
        s"path:${MatchPath.DeterministicBibliographic.wire}",
        s"$SameRecordRule-cannot-match"
      ),
      llmEligible = false,
      llm = None,
      counterfactuals =
        displaced.counterfactuals + (SameRecordRule -> (displaced.path, displaced.outcome))
    )

  /** Whether the same-record rule applies to `p` under this policy. */
  def sameRecordApplies(p: PairInputs): Boolean =
    rules.sameRecordCoauthorsReject && p.sameSourceRecord

  /** Confidence of a fixed rule; an identifier rule is certain by policy. */
  val IdentifierConfidence: Double = 1.0
  val DeterministicConfidence: Double = 0.97

  /** A verdict fixed by an earlier stage (an exact-identifier group), with the pair's features and
    * score computed for explanation only.
    */
  def explain(
      p: PairInputs,
      outcome: MatchOutcome,
      path: MatchPath,
      confidence: Double,
      reasons: Seq[String],
      fired: Seq[String]
  ): Verdict =
    val features = extractor.extract(p)
    val score = scorer.score(p.entityKind, features)
    Verdict(
      outcome,
      path,
      score,
      confidence,
      reasons.toVector.distinct,
      (s"path:${path.wire}" +: fired).toVector.distinct,
      features + (F.Score -> score),
      llmEligible = false,
      llm = None
    )

  def decide(p: PairInputs): Verdict =
    val (features, notes) = extractor.extractNoted(p)
    val v = decideFrom(p, features).copy(notes = notes)
    // Repository-URL impact: the same pair without the supporting feature.
    val withUrl =
      if features.contains(F.RepositoryUrlAgreement) then
        val alt = decideFrom(p, features - F.RepositoryUrlAgreement)
        if (alt.path, alt.outcome) != (v.path, v.outcome) then
          v.copy(counterfactuals =
            v.counterfactuals + (RepositoryUrlRule -> (alt.path, alt.outcome))
          )
        else v
      else v
    if sameRecordApplies(p) then sameRecord(withUrl) else withUrl

  private def decideFrom(p: PairInputs, features: Map[String, Double]): Verdict =
    val score = scorer.score(p.entityKind, features)
    val withScore = features + (F.Score -> score)
    def verdict(
        outcome: MatchOutcome,
        path: MatchPath,
        confidence: Double,
        reasons: Seq[String],
        fired: Seq[String]
    ) =
      Verdict(
        outcome,
        path,
        score,
        confidence,
        reasons.toVector.distinct,
        (s"path:${path.wire}" +: fired).toVector.distinct,
        withScore,
        llmEligible = false,
        llm = None
      )

    val l = p.left.recordId.value
    val r = p.right.recordId.value
    // A blocking exact-group disagreement is checked before the exact cluster: when accepted
    // links from other groups join two held-apart parts (bypass by transitivity), the pair across
    // the parts stays a CONFLICT and is never ACCEPTED through the shared cluster.
    exact.conflictBetween(l, r) match
      case Some(_) =>
        verdict(
          MatchOutcome.Conflict,
          MatchPath.ExactId,
          score,
          Seq("exact-group-identifier-disagreement"),
          Seq("exact-id-conflict-hold-back")
        )
      case None =>
        exact.sameCluster(l, r) match
          case Some(t) =>
            verdict(
              MatchOutcome.Accepted,
              MatchPath.ExactId,
              IdentifierConfidence,
              Seq(s"shared-$t"),
              Seq("exact-id-cluster")
            )
          case None =>
            val byRule = p.entityKind match
              case MatchEntityKind.Work => workRules(p, withScore, score, verdict)
              case _ => researcherRules(p, withScore, score, verdict)
            byRule.getOrElse(probabilistic(withScore, score, verdict))

  private type Mk = (MatchOutcome, MatchPath, Double, Seq[String], Seq[String]) => Verdict

  private def is(f: Map[String, Double], name: String, v: Double): Boolean = f.get(name).contains(v)

  private def researcherRules(
      p: PairInputs,
      f: Map[String, Double],
      score: Double,
      mk: Mk
  ): Option[Verdict] =
    val suffixConflict = is(f, F.HomonymSuffixConflict, 1.0)
    val dblpKeyAgree = is(f, F.DblpPersonKeyAgreement, 1.0)
    if is(f, F.OrcidAgreement, 1.0) then
      if suffixConflict then
        Some(
          mk(
            MatchOutcome.Conflict,
            MatchPath.ExactId,
            score,
            Seq("orcid-agree", "dblp-homonym-suffix-differs"),
            Seq("orcid-agree-contradicted")
          )
        )
      else
        Some(
          mk(
            MatchOutcome.Accepted,
            MatchPath.ExactId,
            IdentifierConfidence,
            Seq("orcid-agree"),
            Seq("orcid-agree")
          )
        )
    else if is(f, F.OrcidAgreement, 0.0) then
      if dblpKeyAgree then
        Some(
          mk(
            MatchOutcome.Conflict,
            MatchPath.ExactId,
            score,
            Seq("orcid-disagree", "dblp-person-key-agree"),
            Seq("orcid-disagree-contradicted")
          )
        )
      else
        Some(
          mk(
            MatchOutcome.Rejected,
            MatchPath.ExactId,
            IdentifierConfidence,
            Seq("orcid-disagree"),
            Seq("orcid-disagree-blocks-merge")
          )
        )
    else if suffixConflict then
      Some(
        mk(
          MatchOutcome.Rejected,
          MatchPath.DeterministicBibliographic,
          DeterministicConfidence,
          Seq("dblp-homonym-suffix-differs"),
          Seq("dblp-homonym-suffix-differs")
        )
      )
    else if dblpKeyAgree && (is(f, F.DblpPersonKeySuffixed, 1.0) || !is(f, F.NameAmbiguity, 1.0))
    then
      // Trusted only for a disambiguated (suffixed) key, or a name with no curated homonyms.
      Some(
        mk(
          MatchOutcome.Accepted,
          MatchPath.DeterministicBibliographic,
          DeterministicConfidence,
          Seq("dblp-person-key-agree"),
          Seq("dblp-person-key-agree")
        )
      )
    else None

  private def strongBibliographic(f: Map[String, Double]): Boolean =
    f.get(F.TitleSimilarity).exists(_ >= rules.identifierConflictTitleSimilarityMin) &&
      f.get(F.YearGap).exists(_ <= rules.identifierConflictYearGapMax)

  /** The preprint-version rule: only the DOI disagrees, one DOI is an arXiv DOI and the other is
    * not, and title and authors match under the policy minima.
    */
  private def preprintVersion(f: Map[String, Double], disagree: Seq[String]): Boolean =
    rules.preprintVersionAccept && disagree == Seq("doi") && is(f, F.PreprintVersion, 1.0) &&
      f.get(F.TitleSimilarity).exists(_ >= rules.preprintTitleSimilarityMin) &&
      f.get(F.AuthorOverlap).exists(_ >= rules.preprintAuthorOverlapMin)

  private def workRules(
      p: PairInputs,
      f: Map[String, Double],
      score: Double,
      mk: Mk
  ): Option[Verdict] =
    val ids = Seq("doi" -> F.DoiAgreement, "arxiv" -> F.ArxivAgreement)
    val agree = ids.collect { case (n, k) if is(f, k, 1.0) => n }
    val disagree = ids.collect { case (n, k) if is(f, k, 0.0) => n }
    if disagree.nonEmpty then
      if agree.nonEmpty then
        Some(
          mk(
            MatchOutcome.Conflict,
            MatchPath.ExactId,
            score,
            agree.map(n => s"$n-agree") ++ disagree.map(n => s"$n-disagree"),
            Seq("authoritative-work-identifiers-disagree")
          )
        )
      // Two records of one source with different DOIs are distinct records (versions) of that
      // source, so only a cross-source pair can be an identifier-versus-bibliography conflict.
      else if strongBibliographic(f) && !p.sameSource then
        val conflict = mk(
          MatchOutcome.Conflict,
          MatchPath.ExactId,
          score,
          disagree.map(n => s"$n-disagree") :+ "bibliographic-match",
          Seq("identifier-disagree-bibliographic-match")
        )
        // v2, human-approved before labels: an arXiv DOI against a publisher DOI with matching
        // title and authors is one work in two versions.
        if preprintVersion(f, disagree) then
          Some(
            mk(
              MatchOutcome.Accepted,
              MatchPath.DeterministicBibliographic,
              DeterministicConfidence,
              Seq("doi-disagree", PreprintVersionRule),
              Seq(s"$PreprintVersionRule-accept")
            ).copy(counterfactuals = Map(PreprintVersionRule -> (conflict.path, conflict.outcome)))
          )
        else Some(conflict)
      else
        Some(
          mk(
            MatchOutcome.Rejected,
            MatchPath.ExactId,
            IdentifierConfidence,
            disagree.map(n => s"$n-disagree"),
            disagree.map(n => s"$n-disagree-blocks-merge")
          )
        )
    else if agree.nonEmpty then
      Some(
        mk(
          MatchOutcome.Accepted,
          MatchPath.ExactId,
          IdentifierConfidence,
          agree.map(n => s"$n-agree"),
          agree.map(n => s"$n-agree")
        )
      )
    else if p.left.source == p.right.source && p.left.source == scholarchain.core.model.SourceType.Dblp
    then
      Some(
        mk(
          MatchOutcome.Rejected,
          MatchPath.DeterministicBibliographic,
          DeterministicConfidence,
          Seq("dblp-distinct-records"),
          Seq("dblp-distinct-records-are-distinct-works")
        )
      )
    else
      val titleOk = f.get(F.TitleSimilarity).exists(_ >= rules.workTitleSimilarityMin)
      val yearOk = f.get(F.YearGap).exists(_ <= rules.workYearGapMax)
      val authorsOk = f.get(F.AuthorOverlap).exists(_ >= rules.workAuthorOverlapMin)
      if titleOk && yearOk && authorsOk && !p.sameSource then
        Some(
          mk(
            MatchOutcome.Accepted,
            MatchPath.DeterministicBibliographic,
            DeterministicConfidence,
            Seq("title-year-authors-match"),
            Seq("title-year-authors-match")
          )
        )
      else None

  private def probabilistic(f: Map[String, Double], score: Double, mk: Mk): Verdict =
    scorer.band(score) match
      case ScoreBand.Accept =>
        mk(
          MatchOutcome.Accepted,
          MatchPath.Probabilistic,
          score,
          Seq("score-at-or-above-accept"),
          Seq("probabilistic-score")
        )
      case ScoreBand.Reject =>
        mk(
          MatchOutcome.Rejected,
          MatchPath.Probabilistic,
          1.0 - score,
          Seq("score-below-reject"),
          Seq("probabilistic-score")
        )
      case ScoreBand.Unresolved =>
        mk(
          MatchOutcome.Unresolved,
          MatchPath.Probabilistic,
          score,
          Seq("score-in-unresolved-band"),
          Seq("probabilistic-score")
        )
          .copy(llmEligible = policy.thresholds.inLlmBand(score))

  /** The verdict after an LLM step. Invalid output falls back to UNRESOLVED. A valid proposal
    * changes the outcome only when the client is trusted or the policy allows untrusted clients.
    */
  def applyLlm(v: Verdict, trace: LlmTrace, clientTrusted: Boolean): Verdict =
    val applies = trace.valid && (clientTrusted || policy.llm.applyOutcomesFromUntrustedClients)
    val base = v.copy(
      path = MatchPath.LlmAdjudicated,
      rulesFired = (s"path:${MatchPath.LlmAdjudicated.wire}" +:
        v.rulesFired.filterNot(_.startsWith("path:")) :+ "llm-adjudication").distinct,
      llm = Some(trace.copy(applied = applies)),
      llmEligible = false
    )
    if !trace.valid then
      base.copy(
        outcome = MatchOutcome.Unresolved,
        reasonCodes = (v.reasonCodes :+ "llm-output-invalid").distinct
      )
    else
      val proposal = trace.proposal.getOrElse(AdjudicationOutcome.Abstain)
      val proposed = s"llm-proposed-${proposal.wire}"
      if !applies then
        base.copy(
          outcome = MatchOutcome.Unresolved,
          reasonCodes = (v.reasonCodes :+ proposed :+ "llm-client-untrusted").distinct
        )
      else
        proposal match
          case AdjudicationOutcome.Accept =>
            base.copy(
              outcome = MatchOutcome.Accepted,
              reasonCodes = (v.reasonCodes :+ proposed).distinct
            )
          case AdjudicationOutcome.Reject =>
            base.copy(
              outcome = MatchOutcome.Rejected,
              reasonCodes = (v.reasonCodes :+ proposed).distinct
            )
          case AdjudicationOutcome.Abstain =>
            base.copy(
              outcome = MatchOutcome.Unresolved,
              reasonCodes = (v.reasonCodes :+ proposed).distinct
            )

  /** The verdict when the LLM band applies but the run's adjudication budget is spent. */
  def budgetExhausted(v: Verdict): Verdict =
    v.copy(llmEligible = false, reasonCodes = (v.reasonCodes :+ "llm-budget-exhausted").distinct)
