package scholarchain.er.policy

import scholarchain.core.ids.{StableHash, StableIds}
import upickle.default.ReadWriter

import java.nio.charset.StandardCharsets.UTF_8

/** Accept, reject, and LLM-band thresholds of a policy version.
  *
  *   - score >= `accept`: ACCEPTED (probabilistic path).
  *   - score < `reject`: REJECTED.
  *   - otherwise UNRESOLVED. Within the unresolved band, `[llmBandLow, llmBandHigh)` is the bounded
  *     sub-band that may be sent to LLM adjudication.
  */
final case class Thresholds(accept: Double, reject: Double, llmBandLow: Double, llmBandHigh: Double)
    derives ReadWriter:
  def problems: List[String] =
    List(
      Option.when(!(reject >= 0.0 && reject < accept && accept <= 1.0))(
        s"need 0 <= reject < accept <= 1, got reject=$reject accept=$accept"
      ),
      Option.when(!(llmBandLow >= reject && llmBandLow < llmBandHigh && llmBandHigh <= accept))(
        s"need reject <= llmBandLow < llmBandHigh <= accept, got [$llmBandLow, $llmBandHigh)"
      )
    ).flatten

  def inLlmBand(score: Double): Boolean = score >= llmBandLow && score < llmBandHigh

/** LLM adjudication settings. `applyOutcomesFromUntrustedClients` must stay false while the only
  * client is the deterministic fake: its proposals are recorded but never change an outcome.
  */
final case class LlmSettings(
    promptVersion: String,
    schemaVersion: Int,
    budgetPerRun: Int,
    applyOutcomesFromUntrustedClients: Boolean
) derives ReadWriter

/** One linear term of the score: `weight * (value - pivot)`, added only when the feature is present.
  */
final case class WeightTerm(feature: String, weight: Double, pivot: Double) derives ReadWriter

final case class WeightSet(bias: Double, terms: Seq[WeightTerm]) derives ReadWriter

final case class YearProximityScale(researcher: Double, work: Double) derives ReadWriter

/** Fixed rules. Fields added after er-policy-v1 have defaults that switch the rule off, so the
  * archived v1 resource still parses with its v1 meaning.
  *
  *   - `sameRecordCoauthorsReject` (v2): two author mentions on one source work record are two
  *     different people; the pair is REJECTED before scoring.
  *   - `preprintVersionAccept` (v2): an arXiv DOI (`arxivDoiPrefix`) against a publisher DOI, with
  *     title similarity at least `preprintTitleSimilarityMin` and author overlap at least
  *     `preprintAuthorOverlapMin`, is ACCEPTED as one work with the `preprint-version` flag instead
  *     of a CONFLICT. Cross-source pairs only (the pairs that were CONFLICT under v1).
  */
final case class DeterministicRules(
    workTitleSimilarityMin: Double,
    workYearGapMax: Int,
    workAuthorOverlapMin: Double,
    identifierConflictTitleSimilarityMin: Double,
    identifierConflictYearGapMax: Int,
    sameRecordCoauthorsReject: Boolean = false,
    preprintVersionAccept: Boolean = false,
    preprintTitleSimilarityMin: Double = 1.0,
    preprintAuthorOverlapMin: Double = 1.0,
    arxivDoiPrefix: String = "10.48550/arxiv."
) derives ReadWriter

/** Rules that change which records may appear in features at all (v2). Defaults keep v1 meaning.
  *
  *   - `crossSourceKeysNotComparable`: candidate categorical values that compare source-scoped keys
  *     (`source_author_key`, `homonym_suffix`, `same_source_key`) are read as missing for a pair of
  *     two different sources, because a DBLP name and an OpenAlex author ID cannot be compared.
  *   - `emptySetsAreMissing`: a candidate set-similarity value (coauthor surnames, affiliations,
  *     name tokens) is used only when entity resolution can confirm both underlying sets are
  *     non-empty; otherwise the feature is absent, never 0.
  *   - `repositoryUrlSupporting`: repository / landing-page URLs (core `repository-url`) are
  *     compared; agreement is supporting evidence only and disagreement is never a conflict.
  */
final case class EvidenceRules(
    crossSourceKeysNotComparable: Boolean = false,
    emptySetsAreMissing: Boolean = false,
    repositoryUrlSupporting: Boolean = false
) derives ReadWriter

/** Cluster formation from accepted pairs (v2). Defaults keep v1 meaning (no clustering rules).
  *
  *   - `decisionCannotLink`: a REJECTED or CONFLICT decision between two records forbids any
  *     union that would put them in one cluster.
  *   - `orcidCannotLink`: two clusters that each carry an ORCID, and not the same one, are never
  *     merged (ORCID is authoritative).
  *   - `dblpSuffixCannotLink`: two clusters holding DBLP person keys with the same base name and
  *     different homonym suffixes are never merged (DBLP curated them as different people).
  *   - `publisherDoiCannotLink`: two work clusters with different non-arXiv DOIs, or different arXiv
  *     DOIs, are never merged.
  *   - `giantClusterMentions`: a researcher cluster above this size is flagged for review.
  */
final case class ClusterRules(
    decisionCannotLink: Boolean = false,
    orcidCannotLink: Boolean = false,
    dblpSuffixCannotLink: Boolean = false,
    publisherDoiCannotLink: Boolean = false,
    giantClusterMentions: Int = Int.MaxValue
) derives ReadWriter

/** A versioned scoring policy, loaded from `er-policy/<version>.json` on the classpath.
  *
  * The JSON resource is the versioned threshold config. `PolicyConfigSuite` pins its SHA-256, so
  * changing a threshold or weight without bumping `policyVersion` (and attaching a calibration
  * report) fails the build.
  */
final case class PolicyConfig(
    policyVersion: String,
    scoringFeatureSetVersion: String,
    acceptedCandidateFeatureSetVersions: Seq[String],
    thresholds: Thresholds,
    llm: LlmSettings,
    researcherWeights: WeightSet,
    workWeights: WeightSet,
    featureCaps: Map[String, Double],
    yearProximityScale: YearProximityScale,
    sourceReliability: Map[String, Double],
    deterministic: DeterministicRules,
    evidence: EvidenceRules = EvidenceRules(),
    clustering: ClusterRules = ClusterRules()
) derives ReadWriter

/** A policy together with the exact bytes it was loaded from. */
final case class LoadedPolicy(config: PolicyConfig, resource: String, sha256: String):
  /** Run configuration entries hashed into the run ID ([[StableIds.runConfigHash]]). */
  def runConfig(extra: Map[String, String]): Map[String, String] =
    Map(
      "scholarchain.entity-resolution.policy-version" -> config.policyVersion,
      "scholarchain.entity-resolution.policy-resource" -> resource,
      "scholarchain.entity-resolution.policy-sha256" -> sha256
    ) ++ extra

  def configHash(extra: Map[String, String]): String = StableIds.runConfigHash(runConfig(extra))

object PolicyConfig:
  val CurrentVersion: String = "er-policy-v2"

  /** Every policy version kept on the classpath, oldest first. Earlier versions are archived for
    * the changelog and are not run.
    */
  val Versions: Seq[String] = Seq("er-policy-v1", "er-policy-v2")

  def resourceFor(version: String): String = s"er-policy/$version.json"

  def load(version: String = CurrentVersion): Either[String, LoadedPolicy] =
    val resource = resourceFor(version)
    Option(getClass.getClassLoader.getResourceAsStream(resource)) match
      case None => Left(s"policy resource not found: $resource")
      case Some(in) =>
        val bytes =
          try in.readAllBytes()
          finally in.close()
        val text = new String(bytes, UTF_8)
        parse(text).flatMap { c =>
          if c.policyVersion != version then
            Left(s"$resource declares policyVersion ${c.policyVersion}, expected $version")
          else Right(LoadedPolicy(c, resource, StableHash.textSha256(text)))
        }

  def parse(json: String): Either[String, PolicyConfig] =
    try
      val c = upickle.default.read[PolicyConfig](json)
      validate(c) match
        case Nil => Right(c)
        case errors => Left(errors.mkString("; "))
    catch case scala.util.control.NonFatal(e) => Left(s"policy JSON invalid: ${e.getMessage}")

  def validate(c: PolicyConfig): List[String] =
    val known = scholarchain.er.features.FeatureCatalog.names
    val unknown =
      (c.researcherWeights.terms ++ c.workWeights.terms).map(_.feature).filterNot(known).distinct
    c.thresholds.problems ++
      Option.when(c.llm.budgetPerRun < 0)("llm.budgetPerRun must be >= 0").toList ++
      Option.when(unknown.nonEmpty)(s"weights name unknown features: ${unknown.mkString(", ")}") ++
      c.sourceReliability.collect {
        case (k, v) if v < 0.0 || v > 1.0 => s"sourceReliability.$k must be in [0, 1]"
      } ++
      Option
        .when(c.yearProximityScale.researcher <= 0 || c.yearProximityScale.work <= 0)(
          "yearProximityScale values must be > 0"
        )
        .toList ++
      Option
        .when(
          c.deterministic.preprintTitleSimilarityMin < 0 || c.deterministic.preprintTitleSimilarityMin > 1 ||
            c.deterministic.preprintAuthorOverlapMin < 0 || c.deterministic.preprintAuthorOverlapMin > 1
        )("preprint thresholds must be in [0, 1]")
        .toList ++
      Option.when(c.clustering.giantClusterMentions < 2)("giantClusterMentions must be >= 2").toList
