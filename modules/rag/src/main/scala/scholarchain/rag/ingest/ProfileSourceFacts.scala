package scholarchain.rag.ingest

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.rag.render.{
  AbstractTextPolicy,
  CommunityFacts,
  InstitutionRef,
  PaperAuthor,
  PaperFacts,
  PathFacts,
  PathHop,
  PathOutcome,
  PersonRef,
  RenderedDocument,
  ResearcherProfileFacts,
  SummarySubject,
  Templates,
  TopicInstitutionFacts,
  TopicRef,
  VenueRef,
  WorkRef
}
import scholarchain.storage.ingest.{
  CollaborationPathFacts as SourcePath,
  CommunityFacts as SourceCommunity,
  NamedRef,
  ProfileSource,
  ResearcherFacts as SourceResearcher,
  TopicInstitutionFacts as SourceTopicInstitution,
  WorkFacts as SourceWork
}

import scholarchain.rag.text.Text

import scala.collection.mutable.ListBuffer

/** Maps storage's profile-source records (`scholarchain.storage.ingest.ProfileSource`) onto rag's
  * rendering facts, then renders them. Nothing is invented:
  *
  *   - A value the record does not carry stays absent, and the template leaves its line out. In
  *     particular `WorkFacts.citationCount` is always `null` in the Phase 6 export, so paper
  *     summaries say nothing about citations.
  *   - A referenced entity without a display name is shown by its stable ID (a fact the record
  *     carries), never by a made-up label.
  *   - Counts the record does not carry (the degree of a community member, the work count of a
  *     topic leader) are absent; the template prints the name alone.
  *   - Paper documents use the generated `paper-summary` template with
  *     [[AbstractTextPolicy.Disabled]]: the export has no abstract text, and no abstract license is
  *     cleared, so `paper-abstract-v1` holds generated summaries, not abstracts.
  *   - The community algorithm is `label-propagation`, the algorithm storage's `CommunityFacts`
  *     contract names ("An approximate (label propagation) community") and the only one the
  *     Phase 6 job produces (`scholarchain.spark.phase6.Communities`).
  *
  * A record that cannot be mapped (an ID that is not a stable ID, a path status this mapping does
  * not know, a hop count that disagrees with the stated path length) is refused with reasons; it
  * is never rendered from a guess.
  */
object ProfileSourceFacts:
  /** The community algorithm named by storage's `CommunityFacts` contract. */
  val CommunityAlgorithm: String = "label-propagation"

  /** Paper documents never carry abstract text in this ingestion (orchestrator decision 3). */
  val PaperPolicy: AbstractTextPolicy = AbstractTextPolicy.Disabled

  /** Path statuses written by the Phase 6 benchmark job (`Round3GraphAnalytics`). */
  val PathFound: String = "path-found"
  val NoPathDifferentComponents: String = "no-path: different components"
  val NoPathNotReached: String = "no-path: not reached"

  /** Accumulates ID parse failures so a record is refused with every problem at once. */
  private final class Check:
    val errors: ListBuffer[String] = ListBuffer.empty
    def id[A](field: String, raw: String, parse: String => Either[CoreError, A]): Option[A] =
      parse(raw) match
        case Right(a) => Some(a)
        case Left(e) =>
          errors += s"$field: $e"
          None
    def all[A](field: String, raws: Seq[String], parse: String => Either[CoreError, A]): Seq[A] =
      raws.flatMap(id(field, _, parse))
    def fail(reason: String): Unit = errors += reason
    def result[A](a: => A): Either[List[String], A] =
      if errors.isEmpty then Right(a) else Left(errors.toList)

  /** Present only when not blank by [[Text.clean]]'s rule (so U+00A0 and other space separators
    * count as blank, unlike `String.strip`). The value is passed on unchanged; the template cleans
    * it.
    */
  private def nonBlank(s: Option[String]): Option[String] = s.filterNot(Text.isBlank)

  /** The display text of a referenced entity: its name, else its stable ID. */
  private def display(id: String, name: Option[String]): String = nonBlank(name).getOrElse(id)

  private def topicRefs(c: Check, field: String, refs: Seq[NamedRef]): Seq[TopicRef] =
    refs.flatMap(r => c.id(field, r.id, TopicId.parse).map(TopicRef(_, display(r.id, r.name), 0)))

  private def institutionRefs(c: Check, field: String, refs: Seq[NamedRef]): Seq[InstitutionRef] =
    refs.flatMap(r =>
      c.id(field, r.id, InstitutionId.parse).map(InstitutionRef(_, display(r.id, r.name)))
    )

  private def people(c: Check, field: String, refs: Seq[NamedRef]): Seq[PersonRef] =
    refs.flatMap(r =>
      c.id(field, r.id, ResearcherId.parse).map(PersonRef(_, display(r.id, r.name), None))
    )

  def researcher(r: SourceResearcher): Either[List[String], ResearcherProfileFacts] =
    val c = Check()
    val rid = c.id("researcherId", r.researcherId, ResearcherId.parse)
    val topics = topicRefs(c, "topics", r.topics)
    val insts = institutionRefs(c, "institutions", r.institutions)
    val coauthors = r.topCoauthors.flatMap(a =>
      c.id("topCoauthors", a.researcherId, ResearcherId.parse)
        .map(PersonRef(_, display(a.researcherId, a.displayName), Some(a.jointPublicationCount)))
    )
    c.result(
      ResearcherProfileFacts(
        rid.get,
        nonBlank(r.displayName),
        r.window,
        r.sourceDataset,
        r.publicationCount,
        r.distinctCoauthorCount,
        r.weightedDegree.filter(d => !d.isNaN && !d.isInfinite),
        r.coreness,
        bridgeScore = None,
        communityId = r.communityId,
        topics = topics,
        institutions = insts,
        topCoauthors = coauthors,
        representativeWorks = Nil
      )
    )

  def community(m: SourceCommunity): Either[List[String], CommunityFacts] =
    val c = Check()
    val members = people(c, "topMembers", m.topMembers)
    val topics = topicRefs(c, "topics", m.topics)
    val insts = institutionRefs(c, "institutions", m.institutions)
    c.result(
      CommunityFacts(
        m.communityId,
        m.window,
        m.sourceDataset,
        CommunityAlgorithm,
        m.communitySize,
        m.componentId,
        internalEdgeCount = None,
        crossCommunityEdgeCount = None,
        members = members,
        topics = topics,
        institutions = insts
      )
    )

  def work(w: SourceWork): Either[List[String], PaperFacts] =
    val c = Check()
    val wid = c.id("workId", w.workId, WorkId.parse)
    val venues = w.venues.flatMap(v =>
      c.id("venues", v.id, VenueId.parse).map(VenueRef(_, display(v.id, v.name)))
    )
    val authors = w.authors.flatMap(a =>
      c.id("authors", a.researcherId, ResearcherId.parse)
        .map(
          PaperAuthor(_, display(a.researcherId, a.displayName), a.position.getOrElse(Int.MaxValue))
        )
    )
    val topics = topicRefs(c, "topics", w.topics)
    c.result(
      PaperFacts(
        wid.get,
        nonBlank(w.title),
        w.year,
        w.window,
        w.sourceDataset,
        venues,
        authors,
        topics,
        citationCount = w.citationCount,
        referenceCount = None,
        abstractText = None
      )
    )

  /** The outcome stated by the export's `status`, or the reason it cannot be read. */
  def pathOutcome(status: Option[String]): Either[String, PathOutcome] = status match
    case Some(PathFound) => Right(PathOutcome.Found)
    case Some(s) if s.startsWith(NoPathDifferentComponents) =>
      Right(PathOutcome.NoPath("different-components"))
    case Some(NoPathNotReached) => Right(PathOutcome.NoPath("not-reached"))
    case Some(s) => Left(s"unrecognised path status '${s.take(80)}'")
    case None => Left("path status is missing")

  def path(p: SourcePath): Either[List[String], PathFacts] =
    val c = Check()
    val names: Map[String, Option[String]] =
      Map(p.source.id -> p.source.name, p.target.id -> p.target.name)
    def person(field: String, id: String): Option[PersonRef] =
      c.id(field, id, ResearcherId.parse)
        .map(PersonRef(_, display(id, names.getOrElse(id, None)), None))
    val source = person("source", p.source.id)
    val target = person("target", p.target.id)
    val outcome = pathOutcome(p.status) match
      case Right(o) => Some(o)
      case Left(e) =>
        c.fail(e)
        None
    val hops = p.hops.sortBy(_.hopIndex).flatMap { h =>
      for
        from <- person("hops.fromResearcherId", h.fromResearcherId)
        to <- person("hops.toResearcherId", h.toResearcherId)
      yield PathHop(
        from,
        to,
        h.supportingWorkCount,
        c.all("hops.supportingWorkIds", h.supportingWorkIds, WorkId.parse)
          .map(WorkRef(_, None, None))
      )
    }
    (outcome, p.length) match
      case (Some(PathOutcome.Found), Some(n)) if n != p.hops.size =>
        c.fail(s"path length $n differs from the ${p.hops.size} hops listed")
      case (Some(PathOutcome.Found), _) if p.hops.isEmpty =>
        c.fail("path-found without hops")
      case _ => ()
    c.result(
      PathFacts(p.pairId, p.window, p.sourceDataset, source.get, target.get, outcome.get, hops)
    )

  def topicInstitution(t: SourceTopicInstitution): Either[List[String], TopicInstitutionFacts] =
    val c = Check()
    val subject: Option[SummarySubject] =
      if t.subjectKind == SourceTopicInstitution.Topic then
        val parent = t.parentTopic.flatMap(p =>
          c.id("parentTopic", p.id, TopicId.parse).map(TopicRef(_, display(p.id, p.name), 0))
        )
        c.id("subjectId", t.subjectId, TopicId.parse)
          .map(SummarySubject.Topic(_, nonBlank(t.name), parent))
      else
        c.id("subjectId", t.subjectId, InstitutionId.parse)
          .map(SummarySubject.Institution(_, nonBlank(t.name), nonBlank(t.countryCode)))
    val leaders = people(c, "topResearchers", t.topResearchers)
    val related = topicRefs(c, "relatedTopics", t.relatedTopics)
    c.result(
      TopicInstitutionFacts(
        subject.get,
        t.window,
        t.sourceDataset,
        t.workCount,
        t.researcherCount,
        leaders,
        related,
        relatedInstitutions = Nil,
        representativeWorks = Nil,
        firstYear = t.firstYear,
        lastYear = t.lastYear,
        countScope = nonBlank(Some(t.countScope))
      )
    )

  /** Whether a record carries enough content for a useful document. A record that renders to
    * little more than its own identifiers (a researcher with no name and no metrics, a work
    * without a title, a topic or institution without a name, a community with no member inside
    * the slice) is counted but not embedded: it would only add noise to retrieval.
    */
  def meaningful(p: ProfileSource): Boolean = p match
    case r: SourceResearcher =>
      nonBlank(r.displayName).isDefined || r.publicationCount.isDefined
    case m: SourceCommunity => m.topMembers.nonEmpty
    case w: SourceWork => nonBlank(w.title).isDefined
    case _: SourcePath => true
    case t: SourceTopicInstitution => nonBlank(t.name).isDefined

  /** Maps and renders one record. */
  def render(p: ProfileSource): Either[List[String], RenderedDocument] =
    def rendered[A](
        facts: Either[List[String], A]
    )(f: A => Either[scholarchain.rag.render.RenderError, RenderedDocument]) =
      facts.flatMap(a => f(a).left.map(_.reasons))
    p match
      case r: SourceResearcher => rendered(researcher(r))(Templates.researcherProfile)
      case m: SourceCommunity => rendered(community(m))(Templates.communityProfile)
      case w: SourceWork => rendered(work(w))(Templates.paperSummary(_, PaperPolicy))
      case x: SourcePath => rendered(path(x))(Templates.collaborationPath)
      case t: SourceTopicInstitution =>
        rendered(topicInstitution(t))(Templates.topicInstitutionSummary)
