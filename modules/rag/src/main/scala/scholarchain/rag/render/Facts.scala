package scholarchain.rag.render

import scholarchain.core.ids.*
import scholarchain.core.model.TimeWindow

/** rag-local inputs for the rendering templates. They are deliberately independent of storage's
  * extraction types ([[scholarchain.rag.ingest.ProfileSourceFacts]] adapts storage's
  * profile-source records to these facts), and they carry only facts that come from batch outputs:
  * no text is invented here.
  *
  * Absent values are `None` (or an empty collection) and the templates leave them out of the text
  * entirely: they never print a placeholder such as "unknown", "undated" or "none" for a missing
  * fact.
  *
  * Every collection is re-sorted by the template, so callers may pass them in any order.
  */

/** A topic with the number of works supporting it in the window (0 when unknown). */
final case class TopicRef(id: TopicId, name: String, workCount: Long)

final case class InstitutionRef(id: InstitutionId, name: String)

final case class VenueRef(id: VenueId, name: String)

/** A researcher named in another entity's document, with a count whose meaning the template
  * states (joint works for coauthors, degree for community members, works for topic leaders).
  * `count` is absent when the source lists the person without one; the name is then printed alone.
  */
final case class PersonRef(id: ResearcherId, name: String, count: Option[Long])

/** A work cited as representative or supporting. Without a title the template prints the work ID;
  * without a year it prints no year.
  */
final case class WorkRef(id: WorkId, title: Option[String], year: Option[Int])

/** Researcher profile (`researcher-profile` index). Metrics mirror core `ResearcherMetrics`; each
  * is absent when the batch output has no value for it.
  */
final case class ResearcherProfileFacts(
    researcherId: ResearcherId,
    displayName: Option[String],
    window: TimeWindow,
    sourceDataset: String,
    publicationCount: Option[Long],
    distinctCoauthorCount: Option[Long],
    weightedDegree: Option[Double],
    coreness: Option[Int],
    bridgeScore: Option[Double],
    communityId: Option[String],
    topics: Seq[TopicRef],
    institutions: Seq[InstitutionRef],
    topCoauthors: Seq[PersonRef],
    representativeWorks: Seq[WorkRef]
)

/** Collaboration community profile (`collaboration-community` index). `communityId` is the
  * graph-stage community token. `members` carry their degree inside the window when known.
  */
final case class CommunityFacts(
    communityId: String,
    window: TimeWindow,
    sourceDataset: String,
    algorithm: String,
    memberCount: Long,
    componentId: Option[String],
    internalEdgeCount: Option[Long],
    crossCommunityEdgeCount: Option[Long],
    members: Seq[PersonRef],
    topics: Seq[TopicRef],
    institutions: Seq[InstitutionRef]
)

/** Abstract text from a dataset, with the license it is distributed under. Rendered only when the
  * [[AbstractTextPolicy]] is enabled and lists `licenseId` as cleared.
  */
final case class LicensedAbstract(text: String, licenseId: String)

/** Representative paper (`paper-abstract` index). Authors are listed in `position` order. A work
  * can sit in several venues after entity resolution, so `venues` is a list.
  */
final case class PaperFacts(
    workId: WorkId,
    title: Option[String],
    year: Option[Int],
    window: TimeWindow,
    sourceDataset: String,
    venues: Seq[VenueRef],
    authors: Seq[PaperAuthor],
    topics: Seq[TopicRef],
    citationCount: Option[Long],
    referenceCount: Option[Long],
    abstractText: Option[LicensedAbstract]
)

final case class PaperAuthor(id: ResearcherId, name: String, position: Int)

/** Gate for real abstract text. Disabled by default: the OpenAlex abstracts in this project have
  * no cleared license, so paper documents are generated from metadata only. Enabling it requires
  * both `enabled = true` and the abstract's license ID in `clearedLicenses`.
  */
final case class AbstractTextPolicy(enabled: Boolean, clearedLicenses: Set[String]):
  def permits(a: LicensedAbstract): Boolean = enabled && clearedLicenses.contains(a.licenseId)

object AbstractTextPolicy:
  val Disabled: AbstractTextPolicy =
    AbstractTextPolicy(enabled = false, clearedLicenses = Set.empty)

/** One hop of a collaboration path, in path order. `jointWorkCount` is the number of works that
  * support the edge, when the source states it.
  */
final case class PathHop(
    from: PersonRef,
    to: PersonRef,
    jointWorkCount: Option[Long],
    supportingWorks: Seq[WorkRef]
)

enum PathOutcome:
  case Found

  /** No path; `reason` is a short machine reason such as `different-components`. */
  case NoPath(reason: String)

/** Collaboration path (`collaboration-path` index). `pairId` is the graph-stage pair token. */
final case class PathFacts(
    pairId: String,
    window: TimeWindow,
    sourceDataset: String,
    source: PersonRef,
    target: PersonRef,
    outcome: PathOutcome,
    hops: Seq[PathHop]
)

/** The subject of a topic or institution summary. */
enum SummarySubject:
  case Topic(id: TopicId, name: Option[String], parent: Option[TopicRef])
  case Institution(id: InstitutionId, name: Option[String], country: Option[String])

/** Topic or institution summary (`topic-institution-summary` index).
  *
  *   - `firstYear`/`lastYear`: the earliest and latest publication year of the counted works.
  *   - `countScope`: what the counts are computed over (for example `slice:neptune-subset` when
  *     they cover only an extracted slice, or `full`). Printed whenever present, so a reader never
  *     mistakes a slice count for a dataset-wide count.
  */
final case class TopicInstitutionFacts(
    subject: SummarySubject,
    window: TimeWindow,
    sourceDataset: String,
    workCount: Option[Long],
    researcherCount: Long,
    leadingResearchers: Seq[PersonRef],
    relatedTopics: Seq[TopicRef],
    relatedInstitutions: Seq[InstitutionRef],
    representativeWorks: Seq[WorkRef],
    firstYear: Option[Int] = None,
    lastYear: Option[Int] = None,
    countScope: Option[String] = None
)
