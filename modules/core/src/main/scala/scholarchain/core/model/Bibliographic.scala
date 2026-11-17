package scholarchain.core.model

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.{RecordContract, SchemaVersions}
import upickle.default.ReadWriter

/** Shared rule fragments for records. */
private[model] object Rules:
  /** Validates a nested provenance. JSON `null` decodes to a null reference, which is reported
    * as missing provenance of the owning record (the envelope check covers only the top level).
    */
  def provenance(p: Provenance, owner: Product): List[CoreError] =
    if p == null then List(CoreError.MissingProvenance(owner.productPrefix))
    else Provenance.contract.validate(p)

  /** The per-record provenance rule: an embedded provenance describes that one record's own
    * transformation, and run totals live in the run-level provenance sidecar, because a running task
    * cannot know them. So `inputRecordCount` is the source records consumed for this record (at
    * least 1), `outputRecordCount` is 1, `rejectedRecordCount` is 0, and `rejectedRecordUris` and
    * `counters` are empty.
    *
    * Validation enforces this on the records Hadoop writes today (listed on [[Provenance]]). Spark
    * and entity-resolution outputs accept any valid provenance for now, so a reader must not treat
    * their counts as checked.
    */
  def embeddedProvenance(p: Provenance, owner: Product): List[CoreError] =
    if p == null then provenance(p, owner)
    else
      provenance(p, owner) ++
        Checks.atLeast("provenance.inputRecordCount", p.inputRecordCount, 1L) ++
        (if p.outputRecordCount != 1L then
           List(
             CoreError.InvalidField(
               "provenance.outputRecordCount",
               s"an embedded provenance describes one record, was ${p.outputRecordCount}"
             )
           )
         else Nil) ++
        (if p.rejectedRecordCount != 0L || p.rejectedRecordUris.nonEmpty then
           List(
             CoreError.InvalidField(
               "provenance.rejectedRecordCount",
               "rejections are run totals and belong in the run-level sidecar"
             )
           )
         else Nil) ++
        (if p.counters.nonEmpty then
           List(
             CoreError.InvalidField(
               "provenance.counters",
               "counters are run totals and belong in the run-level sidecar"
             )
           )
         else Nil)

  /** The stored key must already be in normalised form for its source. */
  def normalisedKey(field: String, source: SourceType, key: String): List[CoreError] =
    Normalization.keyFor(source, key) match
      case Left(e) => List(e)
      case Right(k) if k != key =>
        List(CoreError.InvalidField(field, s"not normalised; expected '$k'"))
      case Right(_) => Nil

  def normalisedOptional(
      field: String,
      value: Option[String],
      normalise: String => Either[CoreError, String]
  ): List[CoreError] =
    value.toList.flatMap { v =>
      normalise(v) match
        case Left(e) => List(e)
        case Right(n) if n != v =>
          List(CoreError.InvalidField(field, s"not normalised; expected '$n'"))
        case Right(_) => Nil
    }

  def year(field: String, y: Option[Int]): List[CoreError] =
    y.toList.flatMap(v => Checks.atLeast(field, v, 0))

  /** The shared capped selection: order by year ascending, then by work ID ascending
    * (`String.compareTo` on `work:<hex>`), keep the first `cap`, returned in that order. Exact
    * duplicates are collapsed; a work with two different years and a cap outside `[1, maxCap]`
    * are rejected (reported under `worksField` and `capField`).
    */
  def earliestWorks(
      works: Seq[SupportingWork],
      cap: Int,
      maxCap: Int,
      capField: String,
      worksField: String
  ): Either[CoreError, Seq[WorkId]] =
    if cap < 1 || cap > maxCap then
      Left(CoreError.InvalidField(capField, s"must be in [1, $maxCap], was $cap"))
    else
      val unique = works.distinct
      val conflicting =
        unique.groupBy(_.workId.value).collect { case (id, ws) if ws.size > 1 => id }
      if conflicting.nonEmpty then
        Left(
          CoreError.InvalidField(
            worksField,
            s"work listed with more than one year: ${conflicting.toList.sorted.mkString(", ")}"
          )
        )
      else Right(unique.sortBy(w => (w.year, w.workId.value)).take(cap).map(_.workId))

  /** Collaboration-year rules shared by [[CoauthorEdge]] and `COAUTHORED_WITH` [[GraphEdge]]s:
    * first <= last; both inside the window (checked only when the window itself is valid); and
    * one joint publication has a single year.
    */
  def collaborationYears(
      window: TimeWindow,
      windowValid: Boolean,
      first: Int,
      last: Int,
      jointPublicationCount: Long
  ): List[CoreError] =
    val order =
      if first > last then
        List(
          CoreError.InvalidField(
            "firstCollaborationYear",
            s"$first is after lastCollaborationYear $last"
          )
        )
      else Nil
    val inside =
      if !windowValid then Nil
      else
        List("firstCollaborationYear" -> first, "lastCollaborationYear" -> last).collect {
          case (field, y) if !window.contains(y) =>
            CoreError.InvalidField(
              field,
              s"$y is outside the window ${window.startYear}-${window.endYear}"
            )
        }
    val single =
      if jointPublicationCount == 1 && first != last then
        List(
          CoreError.InvalidField(
            "lastCollaborationYear",
            "one joint publication has one year, so first and last must be equal"
          )
        )
      else Nil
    order ++ inside ++ single

/** One work (paper) as parsed from one source.
  *
  * `workId` = [[StableIds.workId]] of the DOI when `doi` is present, else of
  * `(source, sourceWorkKey)`. `doi`, `arxivId`, and `sourceWorkKey` are stored normalised.
  * `normalizedTitle` must equal [[Normalization.title]] of `title` (for a v3 record, the v3 rule
  * without markup removal). `abstractTextRef` is the
  * absolute URI of the abstract text (the text itself is not embedded). Authors are separate
  * [[AuthorMention]] records keyed by `workId`.
  */
final case class WorkRecord(
    schemaVersion: Int,
    workId: WorkId,
    source: SourceType,
    sourceWorkKey: String,
    doi: Option[String],
    arxivId: Option[String],
    title: String,
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[VenueId],
    abstractTextRef: Option[String],
    topicIds: Seq[TopicId],
    citedWorkIds: Seq[WorkId],
    provenance: Provenance
) derives ReadWriter

object WorkRecord:
  private def rules(r: WorkRecord): List[CoreError] =
    val idCheck = SourceKey.of(r.source, r.sourceWorkKey).flatMap(StableIds.workIdFor(_, r.doi))
    val titleCheck =
      if r.title == null || r.title.isBlank then Checks.nonBlank("title", r.title)
      else
        // v3 records were written before title markup removal (see SchemaVersions).
        val rule: String => Either[CoreError, String] =
          if r.schemaVersion == 3 then Normalization.titleV3 else Normalization.title
        rule(r.title) match
          case Left(e) => List(e)
          case Right(n) if n != r.normalizedTitle =>
            List(CoreError.InvalidField("normalizedTitle", s"must be '$n'"))
          case Right(_) => Nil
    Rules.normalisedKey("sourceWorkKey", r.source, r.sourceWorkKey) ++
      Rules.normalisedOptional("doi", r.doi, Normalization.doi) ++
      Rules.normalisedOptional("arxivId", r.arxivId, Normalization.arxiv) ++
      idCheck.fold(_ => Nil, id => Checks.sameId("workId", id.value, r.workId.value)) ++
      titleCheck ++ Rules.year("year", r.year) ++
      r.abstractTextRef.toList.flatMap(Checks.uri("abstractTextRef", _)) ++
      Checks.distinct("topicIds", r.topicIds.map(_.value)) ++
      Checks.distinct("citedWorkIds", r.citedWorkIds.map(_.value)) ++
      (if r.citedWorkIds.contains(r.workId) then
         List(CoreError.InvalidField("citedWorkIds", "a work cannot cite itself"))
       else Nil) ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[WorkRecord] =
    RecordContract.of[WorkRecord]("WorkRecord", SchemaVersions.WorkRecord, provenance = true)(
      _.schemaVersion
    )(rules)

/** One author slot on one source work, before entity resolution.
  *
  * `mentionId` = [[StableIds.mentionId]] of `((source, sourceWorkKey), position)`. `position` is
  * 0-based. `orcid` and `sourceAuthorKey` are stored normalised.
  */
final case class AuthorMention(
    schemaVersion: Int,
    mentionId: MentionId,
    workId: WorkId,
    source: SourceType,
    sourceWorkKey: String,
    position: Int,
    rawName: String,
    orcid: Option[String],
    sourceAuthorKey: Option[String],
    rawAffiliations: Seq[String],
    provenance: Provenance
) derives ReadWriter

object AuthorMention:
  private def rules(r: AuthorMention): List[CoreError] =
    val idCheck =
      SourceKey.of(r.source, r.sourceWorkKey).flatMap(StableIds.mentionId(_, r.position))
    Rules.normalisedKey("sourceWorkKey", r.source, r.sourceWorkKey) ++
      Checks.nonNegative("position", r.position) ++
      idCheck.fold(_ => Nil, id => Checks.sameId("mentionId", id.value, r.mentionId.value)) ++
      Checks.nonBlank("rawName", r.rawName) ++
      Rules.normalisedOptional("orcid", r.orcid, Normalization.orcid) ++
      Rules.normalisedOptional("sourceAuthorKey", r.sourceAuthorKey, Normalization.sourceKey) ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[AuthorMention] =
    RecordContract.of[AuthorMention](
      "AuthorMention",
      SchemaVersions.AuthorMention,
      provenance = true
    )(_.schemaVersion)(rules)

/** A resolved researcher (one cluster of author mentions).
  *
  * `researcherId` = [[StableIds.researcherId]] of `(anchorSource, anchorKey)`. When `orcid` is
  * known the anchor must be that ORCID iD (see [[StableIds.selectResearcherAnchor]]).
  */
final case class CanonicalResearcher(
    schemaVersion: Int,
    researcherId: ResearcherId,
    displayName: String,
    anchorSource: SourceType,
    anchorKey: String,
    orcid: Option[String],
    mentionIds: Seq[MentionId],
    institutionIds: Seq[InstitutionId],
    provenance: Provenance
) derives ReadWriter

object CanonicalResearcher:
  private def rules(r: CanonicalResearcher): List[CoreError] =
    val anchorRules = SourceKey.of(r.anchorSource, r.anchorKey) match
      case Left(e) => List(e)
      case Right(k) =>
        (if k.key != r.anchorKey then
           List(CoreError.InvalidField("anchorKey", s"not normalised; expected '${k.key}'"))
         else Nil) ++
          Checks.sameId("researcherId", StableIds.researcherId(k).value, r.researcherId.value)
    val orcidAnchor = r.orcid match
      case Some(o) if r.anchorSource != SourceType.Orcid || r.anchorKey != o =>
        List(CoreError.InvalidField("anchorSource", "the ORCID iD must be the anchor when known"))
      case _ => Nil
    Checks.nonBlank("displayName", r.displayName) ++ anchorRules ++
      Rules.normalisedOptional("orcid", r.orcid, Normalization.orcid) ++ orcidAnchor ++
      Checks.nonEmpty("mentionIds", r.mentionIds) ++
      Checks.distinct("mentionIds", r.mentionIds.map(_.value)) ++
      Checks.distinct("institutionIds", r.institutionIds.map(_.value)) ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[CanonicalResearcher] =
    RecordContract.of[CanonicalResearcher](
      "CanonicalResearcher",
      SchemaVersions.CanonicalResearcher,
      provenance = true
    )(_.schemaVersion)(rules)

/** Assignment of a mention on a work to a canonical researcher, with the match outcome and
  * confidence in [0, 1] that produced it.
  */
final case class AuthorshipRecord(
    schemaVersion: Int,
    researcherId: ResearcherId,
    workId: WorkId,
    mentionId: MentionId,
    position: Int,
    outcome: MatchOutcome,
    confidence: Double,
    provenance: Provenance
) derives ReadWriter

object AuthorshipRecord:
  private def rules(r: AuthorshipRecord): List[CoreError] =
    Checks.nonNegative("position", r.position) ++ Checks.confidence("confidence", r.confidence) ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[AuthorshipRecord] =
    RecordContract.of[AuthorshipRecord](
      "AuthorshipRecord",
      SchemaVersions.AuthorshipRecord,
      provenance = true
    )(_.schemaVersion)(rules)

/** The resolved researchers of one work, in author order, without duplicates. */
final case class PublicationTeam(
    schemaVersion: Int,
    workId: WorkId,
    year: Option[Int],
    researcherIds: Seq[ResearcherId],
    provenance: Provenance
) derives ReadWriter

object PublicationTeam:
  private def rules(r: PublicationTeam): List[CoreError] =
    Rules.year("year", r.year) ++ Checks.nonEmpty("researcherIds", r.researcherIds) ++
      Checks.distinct("researcherIds", r.researcherIds.map(_.value)) ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[PublicationTeam] =
    RecordContract.of[PublicationTeam](
      "PublicationTeam",
      SchemaVersions.PublicationTeam,
      provenance = true
    )(_.schemaVersion)(rules)

/** One coauthor pair generated from one publication team. `pair` is canonical. */
final case class CoauthorPairCandidate(
    schemaVersion: Int,
    pair: ResearcherPair,
    workId: WorkId,
    year: Option[Int],
    teamSize: Int,
    provenance: Provenance
) derives ReadWriter

object CoauthorPairCandidate:
  private def rules(r: CoauthorPairCandidate): List[CoreError] =
    Rules.year("year", r.year) ++ Checks.atLeast("teamSize", r.teamSize, 2) ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[CoauthorPairCandidate] =
    RecordContract.of[CoauthorPairCandidate](
      "CoauthorPairCandidate",
      SchemaVersions.CoauthorPairCandidate,
      provenance = true
    )(_.schemaVersion)(rules)

/** One work with its publication year. Input of [[CoauthorEdge.create]],
  * [[CoauthorEdge.selectRepresentativeWorks]], and [[ResearcherMetrics.selectMaximumTeamWorks]];
  * also the proposed element of the full lists stored outside the records (a coauthor edge's
  * supporting works, a researcher's maximum-team works).
  *
  * Known limitation: `year` is required, but an enrichment work can have `year = None`, so a work
  * with no year cannot become a `SupportingWork`. The human deferred this; it must be settled before
  * Spark or RAG uses this type.
  */
final case class SupportingWork(workId: WorkId, year: Int) derives ReadWriter

/** Aggregated undirected collaboration between two researchers over a graph time window.
  *
  *   - `edgeId` = [[StableIds.coauthorEdgeId]] of `(pair, window, policyVersion)`.
  *   - `policyVersion` names the edge-construction policy (a [[Normalization.token]]).
  *   - `jointPublicationCount` is the number of distinct works the pair share in the window;
  *     `firstCollaborationYear` and `lastCollaborationYear` are the earliest and latest of their
  *     years, both inside `window`.
  *   - `representativeWorkIds` is a capped, deterministic sample of the shared works (see
  *     [[selectRepresentativeWorks]]). The full list is stored separately, one list per
  *     `edgeId` (so per pair, window, and policy version); the `COAUTHORED_WITH` projection
  *     points to it with the `supportingWorksUri` property (see `CoauthorEdge.toGraphEdge`).
  *   - `weight` is a finite non-negative collaboration weight whose formula is owned by the
  *     graph stage.
  */
final case class CoauthorEdge(
    schemaVersion: Int,
    edgeId: EdgeId,
    pair: ResearcherPair,
    window: TimeWindow,
    policyVersion: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    weight: Double,
    representativeWorkIds: Seq[WorkId],
    provenance: Provenance
) derives ReadWriter

object CoauthorEdge:
  /** Upper bound for the configurable representative-work cap (and for the stored list). */
  val MaxRepresentativeWorkCap: Int = 100

  /** Default cap, mirrored in `reference.conf` (`graph.coauthor-edge.representative-work-cap`). */
  val DefaultRepresentativeWorkCap: Int = 5

  /** Deterministic, capped choice of representative works: order by publication year ascending,
    * then by work ID ascending (`String.compareTo` on `work:<hex>`), and keep the first `cap`.
    *
    * Exact duplicates are collapsed. The same work with two different years is rejected, as is
    * a cap outside `[1, MaxRepresentativeWorkCap]`. The result does not depend on input order.
    */
  def selectRepresentativeWorks(
      works: Seq[SupportingWork],
      cap: Int
  ): Either[CoreError, Seq[WorkId]] =
    Rules.earliestWorks(
      works,
      cap,
      MaxRepresentativeWorkCap,
      "representativeWorkCap",
      "supportingWorks"
    )

  /** Smart constructor from the full supporting-work list: canonicalises the pair, computes the
    * edge ID, the counts and year range, and the representative works under `representativeWorkCap`.
    * Every supporting work must fall inside `window`.
    */
  def create(
      a: ResearcherId,
      b: ResearcherId,
      window: TimeWindow,
      policyVersion: String,
      weight: Double,
      supportingWorks: Seq[SupportingWork],
      representativeWorkCap: Int,
      provenance: Provenance
  ): Either[List[CoreError], CoauthorEdge] =
    for
      pair <- ResearcherPair.of(a, b).left.map(List(_))
      edgeId <- StableIds.coauthorEdgeId(pair, window, policyVersion).left.map(List(_))
      _ <- Either.cond(
        supportingWorks.nonEmpty,
        (),
        List(CoreError.InvalidField("supportingWorks", "must not be empty"))
      )
      outside = supportingWorks.filterNot(w => window.contains(w.year))
      _ <- Either.cond(
        outside.isEmpty,
        (),
        List(
          CoreError.InvalidField(
            "supportingWorks",
            s"years outside window ${window.startYear}-${window.endYear}: " +
              outside.map(_.year).distinct.sorted.mkString(", ")
          )
        )
      )
      reps <- selectRepresentativeWorks(supportingWorks, representativeWorkCap).left.map(List(_))
      years = supportingWorks.map(_.year)
      edge = CoauthorEdge(
        SchemaVersions.CoauthorEdge.current,
        edgeId,
        pair,
        window,
        policyVersion,
        supportingWorks.map(_.workId).distinct.size.toLong,
        years.min,
        years.max,
        weight,
        reps,
        provenance
      )
      valid <- validateWithCap(edge, representativeWorkCap)
    yield valid

  /** Contract validation plus the configured-cap rule: the edge must hold exactly
    * `min(cap, jointPublicationCount)` representative works.
    */
  def validateWithCap(edge: CoauthorEdge, cap: Int): Either[List[CoreError], CoauthorEdge] =
    val expected = math.min(cap.toLong, edge.jointPublicationCount)
    val capRule =
      if cap < 1 || cap > MaxRepresentativeWorkCap then
        List(
          CoreError.InvalidField(
            "representativeWorkCap",
            s"must be in [1, $MaxRepresentativeWorkCap], was $cap"
          )
        )
      else if edge.representativeWorkIds.size.toLong != expected then
        List(
          CoreError.InvalidField(
            "representativeWorkIds",
            s"must hold min(cap $cap, jointPublicationCount) = $expected works, " +
              s"held ${edge.representativeWorkIds.size}"
          )
        )
      else Nil
    contract.validate(edge) ++ capRule match
      case Nil => Right(edge)
      case errors => Left(errors)

  /** Projects the edge onto the generic graph-edge contract. The projection has the same edge ID
    * (both use [[StableIds.graphEdgeId]]) and carries the required `COAUTHORED_WITH` properties,
    * including `supportingWorksUri`: the absolute URI of the full supporting-work list of this
    * one edge in its one window (for example
    * `.../window=2018-2020/edge-<edge ID hex>.jsonl`), never a window-wide prefix shared by
    * several edges. The URI is not hashed into any ID.
    */
  def toGraphEdge(
      edge: CoauthorEdge,
      supportingWorksUri: String
  ): Either[List[CoreError], GraphEdge] =
    val g = GraphEdge(
      SchemaVersions.GraphEdge.current,
      edge.edgeId,
      edge.pair.low.asRef,
      EdgeType.CoauthoredWith,
      edge.pair.high.asRef,
      Some(edge.weight),
      Some(edge.window),
      Some(edge.policyVersion),
      Map(
        GraphEdge.CoauthorKeys.JointPublicationCount -> edge.jointPublicationCount.toString,
        GraphEdge.CoauthorKeys.FirstCollaborationYear -> edge.firstCollaborationYear.toString,
        GraphEdge.CoauthorKeys.LastCollaborationYear -> edge.lastCollaborationYear.toString,
        GraphEdge.CoauthorKeys.SupportingWorksUri -> supportingWorksUri
      ),
      edge.provenance
    )
    GraphEdge.contract.validate(g) match
      case Nil => Right(g)
      case errors => Left(errors)

  private def rules(r: CoauthorEdge): List[CoreError] =
    val windowErrors = TimeWindow.check(r.window)
    val policyErrors = Checks.token("policyVersion", r.policyVersion)
    // Dependent rules run only when their inputs are valid, so one fault gives one error.
    val idErrors =
      if windowErrors.nonEmpty || policyErrors.nonEmpty then Nil
      else
        StableIds
          .coauthorEdgeId(r.pair, r.window, r.policyVersion)
          .fold(List(_), id => Checks.sameId("edgeId", id.value, r.edgeId.value))
    val yearErrors =
      Rules.collaborationYears(
        r.window,
        windowErrors.isEmpty,
        r.firstCollaborationYear,
        r.lastCollaborationYear,
        r.jointPublicationCount
      )
    val reps = r.representativeWorkIds
    windowErrors ++ policyErrors ++ idErrors ++
      Checks.atLeast("jointPublicationCount", r.jointPublicationCount, 1) ++ yearErrors ++
      Checks.finiteNonNegative("weight", r.weight) ++
      Checks.nonEmpty("representativeWorkIds", reps) ++
      Checks.distinct("representativeWorkIds", reps.map(_.value)) ++
      (if reps.size.toLong > r.jointPublicationCount then
         List(
           CoreError.InvalidField("representativeWorkIds", "more works than jointPublicationCount")
         )
       else Nil) ++
      (if reps.size > MaxRepresentativeWorkCap then
         List(
           CoreError.InvalidField(
             "representativeWorkIds",
             s"more than $MaxRepresentativeWorkCap works"
           )
         )
       else Nil) ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[CoauthorEdge] =
    RecordContract.of[CoauthorEdge]("CoauthorEdge", SchemaVersions.CoauthorEdge, provenance = true)(
      _.schemaVersion
    )(rules)

/** Collaboration and graph metrics of one researcher over the inclusive graph window
  * `[windowStartYear, windowEndYear]`.
  *
  *   - `publicationCount`: distinct works of the researcher in the window.
  *   - `distinctCoauthorCount`: distinct coauthors in the window (the graph degree).
  *   - `totalCoauthorOccurrences`: sum over the works of the number of coauthors on each.
  *   - `averageCoauthorsPerPaper` = `totalCoauthorOccurrences / publicationCount` (0 when there
  *     are no works).
  *   - `maximumCoauthorsOnOnePaper`: the largest number of coauthors on one work.
  *   - `maximumTeamWorkCount`: how many works reach that maximum (the size of the full list).
  *     It is 0 when `maximumCoauthorsOnOnePaper` is 0: solo works do not form a "maximum team",
  *     so a researcher with only solo works has no maximum-team list.
  *   - `maximumTeamWorkIds`: a capped, deterministic sample of those works, chosen by
  *     [[ResearcherMetrics.selectMaximumTeamWorks]] (earliest year, then lowest work ID, first
  *     `cap`) and stored sorted ascending by work ID. It is empty exactly when
  *     `maximumTeamWorkCount` is 0, and holds `min(cap, maximumTeamWorkCount)` IDs (checked by
  *     [[ResearcherMetrics.validateWithCap]]; the contract alone bounds it by
  *     [[ResearcherMetrics.MaxMaximumTeamWorkCap]]).
  *   - `maximumTeamWorksUri`: locates the full, uncapped list of works that reach the maximum
  *     for this researcher in this window only. The list elements are [[SupportingWork]] values,
  *     which themselves carry no researcher ID. Each row of the exported dataset holds one
  *     element plus a `researcherId` column (and the window and mode partition columns). Its
  *     value is a dataset partition URI plus a `#researcherId=<id>` fragment; the partition is
  *     per window, and the fragment selects rows on the `researcherId` column. The rows of that
  *     partition matching the fragment are the list, and their count equals
  *     `maximumTeamWorkCount`. A reader that ignores the fragment would read every list in the
  *     window; the count rule is the guard. The path layout belongs to the graph stage;
  *     validation (`Checks.uri`) checks only that it is an absolute URI. Present exactly when
  *     `maximumTeamWorkCount > 0`.
  *   - `weightedDegree`: sum of incident `COAUTHORED_WITH` edge weights.
  *   - `componentId`: connected-component label; `communityId`, `bridgeScore`, `coreness`:
  *     optional analytics (community label, finite non-negative bridge score, k-core number).
  *
  * Label and score formulas are owned by the graph stage; core checks shape and consistency.
  */
final case class ResearcherMetrics(
    schemaVersion: Int,
    researcherId: ResearcherId,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Int,
    maximumTeamWorkCount: Long,
    maximumTeamWorkIds: Seq[WorkId],
    maximumTeamWorksUri: Option[String],
    weightedDegree: Double,
    componentId: String,
    communityId: Option[String],
    bridgeScore: Option[Double],
    coreness: Option[Int],
    windowStartYear: Int,
    windowEndYear: Int,
    provenance: Provenance
) derives ReadWriter

object ResearcherMetrics:
  private val AverageTolerance = 1e-9

  /** Upper bound for the configurable maximum-team cap (and for the stored list). */
  val MaxMaximumTeamWorkCap: Int = 100

  /** Default cap, mirrored in `reference.conf` (`graph.researcher-metrics.maximum-team-work-cap`). */
  val DefaultMaximumTeamWorkCap: Int = 100

  /** Deterministic, capped choice of maximum-team works: order by publication year ascending,
    * then by work ID ascending, keep the first `cap`, and return them sorted ascending by work ID
    * (the stored order). `works` are the works that reach the maximum; pass `Nil` when
    * `maximumCoauthorsOnOnePaper` is 0.
    *
    * Exact duplicates are collapsed. The same work with two different years is rejected, as is a
    * cap outside `[1, MaxMaximumTeamWorkCap]`. The result does not depend on input order.
    */
  def selectMaximumTeamWorks(works: Seq[SupportingWork], cap: Int): Either[CoreError, Seq[WorkId]] =
    Rules
      .earliestWorks(works, cap, MaxMaximumTeamWorkCap, "maximumTeamWorkCap", "maximumTeamWorks")
      .map(_.sortBy(_.value))

  /** Contract validation plus the configured-cap rule: the record must hold exactly
    * `min(cap, maximumTeamWorkCount)` maximum-team work IDs.
    */
  def validateWithCap(m: ResearcherMetrics, cap: Int): Either[List[CoreError], ResearcherMetrics] =
    val capRule =
      if cap < 1 || cap > MaxMaximumTeamWorkCap then
        List(
          CoreError.InvalidField(
            "maximumTeamWorkCap",
            s"must be in [1, $MaxMaximumTeamWorkCap], was $cap"
          )
        )
      else
        val expected = math.min(cap.toLong, math.max(m.maximumTeamWorkCount, 0L))
        if m.maximumTeamWorkIds.size.toLong != expected then
          List(
            CoreError.InvalidField(
              "maximumTeamWorkIds",
              s"must hold min(cap $cap, maximumTeamWorkCount) = $expected works, " +
                s"held ${m.maximumTeamWorkIds.size}"
            )
          )
        else Nil
    contract.validate(m) ++ capRule match
      case Nil => Right(m)
      case errors => Left(errors)

  private def maximumTeam(r: ResearcherMetrics, countsOk: Boolean): List[CoreError] =
    val ids = r.maximumTeamWorkIds.map(_.value)
    val count = r.maximumTeamWorkCount
    val shape =
      Checks.nonNegative("maximumTeamWorkCount", count) ++
        Checks.distinct("maximumTeamWorkIds", ids) ++
        (if ids != ids.sorted then
           List(CoreError.InvalidField("maximumTeamWorkIds", "must be sorted ascending"))
         else Nil) ++
        (if ids.size > MaxMaximumTeamWorkCap then
           List(
             CoreError.InvalidField("maximumTeamWorkIds", s"more than $MaxMaximumTeamWorkCap works")
           )
         else Nil) ++
        (if ids.size.toLong > math.max(count, 0L) then
           List(
             CoreError.InvalidField("maximumTeamWorkIds", "more works than maximumTeamWorkCount")
           )
         else Nil) ++
        r.maximumTeamWorksUri.toList.flatMap(Checks.uri("maximumTeamWorksUri", _))
    val presence =
      if count > 0 then
        Checks.nonEmpty("maximumTeamWorkIds", ids) ++
          (if r.maximumTeamWorksUri.isEmpty then
             List(
               CoreError.InvalidField(
                 "maximumTeamWorksUri",
                 "required when maximumTeamWorkCount > 0"
               )
             )
           else Nil)
      else if count == 0 then
        (if ids.nonEmpty then
           List(
             CoreError
               .InvalidField("maximumTeamWorkIds", "must be empty when maximumTeamWorkCount is 0")
           )
         else Nil) ++
          (if r.maximumTeamWorksUri.nonEmpty then
             List(
               CoreError.InvalidField(
                 "maximumTeamWorksUri",
                 "must be absent when maximumTeamWorkCount is 0"
               )
             )
           else Nil)
      else Nil
    // Consistency with the other counts, only when those are themselves valid.
    val consistency =
      if !countsOk || count < 0 then Nil
      else if r.maximumCoauthorsOnOnePaper == 0 && count != 0 then
        List(
          CoreError.InvalidField(
            "maximumTeamWorkCount",
            "must be 0 when maximumCoauthorsOnOnePaper is 0"
          )
        )
      else if r.maximumCoauthorsOnOnePaper > 0 && count == 0 then
        List(
          CoreError.InvalidField(
            "maximumTeamWorkCount",
            "must be >= 1 when maximumCoauthorsOnOnePaper > 0"
          )
        )
      else if count > r.publicationCount then
        List(CoreError.InvalidField("maximumTeamWorkCount", "must be <= publicationCount"))
      else Nil
    shape ++ presence ++ consistency

  private def rules(r: ResearcherMetrics): List[CoreError] =
    val window = TimeWindow.check(TimeWindow(r.windowStartYear, r.windowEndYear))
    val counts =
      Checks.nonNegative("publicationCount", r.publicationCount) ++
        Checks.nonNegative("distinctCoauthorCount", r.distinctCoauthorCount) ++
        Checks.nonNegative("totalCoauthorOccurrences", r.totalCoauthorOccurrences) ++
        Checks.nonNegative("maximumCoauthorsOnOnePaper", r.maximumCoauthorsOnOnePaper.toLong)
    val countsOk = counts.isEmpty
    val consistency =
      if !countsOk then Nil
      else
        (if r.distinctCoauthorCount > r.totalCoauthorOccurrences then
           List(
             CoreError.InvalidField(
               "distinctCoauthorCount",
               "must be <= totalCoauthorOccurrences"
             )
           )
         else Nil) ++
          (if r.maximumCoauthorsOnOnePaper.toLong > r.distinctCoauthorCount then
             List(
               CoreError.InvalidField(
                 "maximumCoauthorsOnOnePaper",
                 "must be <= distinctCoauthorCount"
               )
             )
           else Nil) ++
          (if BigInt(r.totalCoauthorOccurrences) >
               BigInt(r.publicationCount) * BigInt(r.maximumCoauthorsOnOnePaper)
           then
             List(
               CoreError.InvalidField(
                 "totalCoauthorOccurrences",
                 "must be <= publicationCount * maximumCoauthorsOnOnePaper"
               )
             )
           else Nil)
    val average =
      Checks.finiteNonNegative("averageCoauthorsPerPaper", r.averageCoauthorsPerPaper) match
        case Nil if countsOk =>
          val expected =
            if r.publicationCount == 0 then 0.0
            else r.totalCoauthorOccurrences.toDouble / r.publicationCount.toDouble
          if math.abs(r.averageCoauthorsPerPaper - expected) >
              AverageTolerance * math.max(1.0, expected)
          then
            List(
              CoreError.InvalidField(
                "averageCoauthorsPerPaper",
                s"must equal totalCoauthorOccurrences / publicationCount = $expected"
              )
            )
          else Nil
        case other => other
    window ++ counts ++ consistency ++ average ++ maximumTeam(r, countsOk) ++
      Checks.finiteNonNegative("weightedDegree", r.weightedDegree) ++
      Checks.token("componentId", r.componentId) ++
      r.communityId.toList.flatMap(Checks.token("communityId", _)) ++
      r.bridgeScore.toList.flatMap(Checks.finiteNonNegative("bridgeScore", _)) ++
      r.coreness.toList.flatMap { k =>
        Checks.nonNegative("coreness", k.toLong) ++
          (if countsOk && k.toLong > r.distinctCoauthorCount then
             List(CoreError.InvalidField("coreness", "must be <= distinctCoauthorCount"))
           else Nil)
      } ++
      Rules.provenance(r.provenance, r)

  given contract: RecordContract[ResearcherMetrics] =
    RecordContract.of[ResearcherMetrics](
      "ResearcherMetrics",
      SchemaVersions.ResearcherMetrics,
      provenance = true
    )(_.schemaVersion)(rules)

/** A publication venue. `venueId` = [[StableIds.venueId]] of `(source, sourceVenueKey)`. */
final case class Venue(
    schemaVersion: Int,
    venueId: VenueId,
    source: SourceType,
    sourceVenueKey: String,
    name: String,
    acronym: Option[String],
    provenance: Provenance
) derives ReadWriter

object Venue:
  private def rules(r: Venue): List[CoreError] =
    Rules.normalisedKey("sourceVenueKey", r.source, r.sourceVenueKey) ++
      SourceKey
        .of(r.source, r.sourceVenueKey)
        .fold(
          _ => Nil,
          k => Checks.sameId("venueId", StableIds.venueId(k).value, r.venueId.value)
        ) ++
      Checks.nonBlank("name", r.name) ++ r.acronym.toList.flatMap(Checks.nonBlank("acronym", _)) ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[Venue] =
    RecordContract.of[Venue]("Venue", SchemaVersions.Venue, provenance = true)(_.schemaVersion)(
      rules
    )

/** An institution. `institutionId` = [[StableIds.institutionId]] of
  * `(source, sourceInstitutionKey)`; use source `ror` when a ROR ID is the key. `countryCode` is
  * ISO 3166-1 alpha-2 (uppercase).
  */
final case class Institution(
    schemaVersion: Int,
    institutionId: InstitutionId,
    source: SourceType,
    sourceInstitutionKey: String,
    name: String,
    rorId: Option[String],
    countryCode: Option[String],
    provenance: Provenance
) derives ReadWriter

object Institution:
  private val Country = "^[A-Z]{2}$".r

  private def rules(r: Institution): List[CoreError] =
    Rules.normalisedKey("sourceInstitutionKey", r.source, r.sourceInstitutionKey) ++
      SourceKey
        .of(r.source, r.sourceInstitutionKey)
        .fold(
          _ => Nil,
          k =>
            Checks.sameId("institutionId", StableIds.institutionId(k).value, r.institutionId.value)
        ) ++
      Checks.nonBlank("name", r.name) ++
      Rules.normalisedOptional("rorId", r.rorId, Normalization.ror) ++
      r.countryCode.toList.flatMap { c =>
        if Country.matches(c) then Nil
        else List(CoreError.InvalidField("countryCode", "expected ISO 3166-1 alpha-2"))
      } ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[Institution] =
    RecordContract.of[Institution]("Institution", SchemaVersions.Institution, provenance = true)(
      _.schemaVersion
    )(rules)

/** A research topic. `topicId` = [[StableIds.topicId]] of `(source, sourceTopicKey)`. */
final case class Topic(
    schemaVersion: Int,
    topicId: TopicId,
    source: SourceType,
    sourceTopicKey: String,
    name: String,
    parentTopicId: Option[TopicId],
    provenance: Provenance
) derives ReadWriter

object Topic:
  private def rules(r: Topic): List[CoreError] =
    Rules.normalisedKey("sourceTopicKey", r.source, r.sourceTopicKey) ++
      SourceKey
        .of(r.source, r.sourceTopicKey)
        .fold(
          _ => Nil,
          k => Checks.sameId("topicId", StableIds.topicId(k).value, r.topicId.value)
        ) ++
      Checks.nonBlank("name", r.name) ++
      (if r.parentTopicId.contains(r.topicId) then
         List(CoreError.InvalidField("parentTopicId", "a topic cannot be its own parent"))
       else Nil) ++
      Rules.embeddedProvenance(r.provenance, r)

  given contract: RecordContract[Topic] =
    RecordContract.of[Topic]("Topic", SchemaVersions.Topic, provenance = true)(_.schemaVersion)(
      rules
    )
