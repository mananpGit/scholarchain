package scholarchain.er.features

import scholarchain.core.ids.Normalization
import scholarchain.core.model.{MatchCandidate, MatchEntityKind, RecordRef, SourceType}

/** The pair being scored: two record references plus the hadoop candidate features, when the pair
  * came from a `MatchCandidate`. Pairs produced by exact-identifier groups have no candidate
  * features, and every feature that needs one is then absent.
  */
final case class PairInputs(
    entityKind: MatchEntityKind,
    left: RecordRef,
    right: RecordRef,
    candidateId: Option[String],
    numeric: Map[String, Double],
    categorical: Map[String, String]
):
  def sourcePair: (SourceType, SourceType) = (left.source, right.source)
  def sameSource: Boolean = left.source == right.source

  /** `Some(true)` for agree, `Some(false)` for disagree, `None` for missing or absent. */
  def agreement(name: String): Option[Boolean] = categorical.get(name) match
    case Some(CandidateFields.Agree) => Some(true)
    case Some(CandidateFields.Disagree) => Some(false)
    case _ => None

  /** Like [[agreement]], but a source-scoped field ([[CandidateFields.SourceScoped]]) of a pair of
    * two different sources is not comparable and reads as missing when `crossSourceNotComparable`.
    */
  def comparableAgreement(name: String, crossSourceNotComparable: Boolean): Option[Boolean] =
    if crossSourceNotComparable && !sameSource && CandidateFields.SourceScoped(name) then None
    else agreement(name)

  /** Two author mentions taken from one source work record (same source and source work key). */
  def sameSourceRecord: Boolean =
    entityKind == MatchEntityKind.Researcher && left.source == right.source &&
      left.sourceKey == right.sourceKey

object PairInputs:
  def of(c: MatchCandidate): PairInputs =
    PairInputs(
      c.entityKind,
      c.left,
      c.right,
      Some(c.candidateId.value),
      c.numericFeatures,
      c.categoricalFeatures
    )

  /** A pair with no candidate features (for example an exact-identifier group pair). Canonical
    * order by record ID.
    */
  def bare(kind: MatchEntityKind, a: RecordRef, b: RecordRef): PairInputs =
    val (l, r) = if a.recordId.value <= b.recordId.value then (a, b) else (b, a)
    PairInputs(kind, l, r, None, Map.empty, Map.empty)

/** The `MatchCandidate` feature names of `hadoop-candidate-features-v1` that scoring reads. These
  * names are part of the core wire contract (computed by hadoop); entity resolution only reads them.
  */
object CandidateFields:
  val Agree = "agree"
  val Disagree = "disagree"
  val Missing = "missing"

  val NameTokenJaccard = "name_token_jaccard"
  val PeerSurnameJaccard = "peer_surname_jaccard"
  val AffiliationTokenJaccard = "affiliation_token_jaccard"
  val YearGap = "year_gap"
  val TitleTokenJaccard = "title_token_jaccard"
  val AuthorSurnameJaccard = "author_surname_jaccard"

  val Orcid = "orcid"
  val SourceAuthorKey = "source_author_key"
  val HomonymSuffix = "homonym_suffix"
  val Initials = "initials"
  val Surname = "surname"
  val Doi = "doi"
  val Arxiv = "arxiv"
  val Venue = "venue"
  val SourcePair = "source_pair"
  val SameSourceKey = "same_source_key"

  /** Categorical fields that compare keys meaningful only inside one source (a DBLP person name
    * against an OpenAlex author ID is not a comparison). Hadoop writes `disagree` for them on
    * cross-source pairs; er-policy-v2 reads that as not comparable.
    */
  val SourceScoped: Set[String] = Set(SourceAuthorKey, HomonymSuffix, SameSourceKey)

/** What entity resolution knows about one author mention from the parsed source records.
  *
  * `dblpPersonKeysForName` is the number of distinct DBLP person keys (curated author names, with
  * or without homonym suffix) whose name tokens equal this mention's, in the loaded corpus.
  *
  * `nameTokens` are the tokens of core `Normalization.personName(rawName)` with digit-only tokens
  * (the DBLP homonym suffix) left out for comparison; empty when the name has no letters.
  * `homonymSuffix` is a four-digit last token of the normalised name (`wei wang 0001`). Build with
  * [[MentionSide.of]].
  */
final case class MentionSide(
    mentionId: String,
    source: SourceType,
    sourceWorkKey: String,
    position: Int,
    teamSize: Option[Int],
    rawName: String,
    nameTokens: IndexedSeq[String],
    homonymSuffix: Option[String],
    orcid: Option[String],
    sourceAuthorKey: Option[String],
    hasAffiliations: Boolean,
    year: Option[Int],
    venueId: Option[String],
    workTitle: Option[String],
    dblpPersonKeysForName: Option[Int] = None,
    peerSurnames: Option[Int] = None
)

object MentionSide:
  /** Name tokens and homonym suffix of a raw name, from core's person-name normalisation. */
  def nameParts(rawName: String): (IndexedSeq[String], Option[String]) =
    Normalization.personName(rawName) match
      case Left(_) => (IndexedSeq.empty, None)
      case Right(n) =>
        val tokens = n.split(' ').toIndexedSeq
        val suffix = tokens.lastOption.filter(t => t.length == 4 && t.forall(_.isDigit))
        (tokens.filterNot(_.forall(_.isDigit)), suffix)

  def of(
      mentionId: String,
      source: SourceType,
      sourceWorkKey: String,
      position: Int,
      teamSize: Option[Int],
      rawName: String,
      orcid: Option[String],
      sourceAuthorKey: Option[String],
      hasAffiliations: Boolean,
      year: Option[Int],
      venueId: Option[String],
      workTitle: Option[String]
  ): MentionSide =
    val (tokens, suffix) = nameParts(rawName)
    MentionSide(
      mentionId,
      source,
      sourceWorkKey,
      position,
      teamSize,
      rawName,
      tokens,
      suffix,
      orcid,
      sourceAuthorKey,
      hasAffiliations,
      year,
      venueId,
      workTitle
    )

/** What entity resolution knows about one source work record. */
final case class WorkSide(
    recordId: String,
    source: SourceType,
    sourceWorkKey: String,
    title: String,
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    authorSurnames: IndexedSeq[String],
    citationNeighbours: Set[String],
    repositoryUrls: Set[String] = Set.empty
)

/** A venue's name, normalised with core `Normalization.title`, and acronym. */
final case class VenueSide(venueId: String, normalizedName: Option[String], acronym: Option[String])

/** Side information lookup used by the feature extractor. Implementations must be read-only. */
trait SideLookup:
  def mention(ref: RecordRef): Option[MentionSide]
  def work(ref: RecordRef): Option[WorkSide]
  def venue(venueId: String): Option[VenueSide]

object SideLookup:
  val empty: SideLookup = new SideLookup:
    def mention(ref: RecordRef): Option[MentionSide] = None
    def work(ref: RecordRef): Option[WorkSide] = None
    def venue(venueId: String): Option[VenueSide] = None
