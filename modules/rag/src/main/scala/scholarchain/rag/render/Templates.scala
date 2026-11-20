package scholarchain.rag.render

import scholarchain.core.CoreError
import scholarchain.core.ids.*
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.rag.text.{Fmt, Text}

/** A rendering template: its version token and the vector document type it fills.
  *
  * The token names the exact text layout. Any change to a template's output (wording, field order,
  * caps, number format, how a blank or missing value is shown) must bump its token (`.t2` ->
  * `.t3`). A layout change changes the text and so its `textSha256`, which already forces a
  * re-embed; the token is recorded as the renderer version of the embedding queue and in
  * provenance ([[scholarchain.rag.ingest.RendererVersion]]), not in the embedding model version.
  *
  * History:
  *   - `.t2` (Phase 8 Part B): an absent value or an empty list leaves its line out instead of
  *     printing `none`, `unknown` or `undated`; counts, titles and names may be absent.
  *   - `.t3` (Phase 8 review, MINOR-4): a name or title that is blank after [[Text.clean]] (for
  *     example only U+00A0) is absent: an optional field leaves its line out and a referenced
  *     entity is shown by its stable ID. `.t2` printed `(unnamed)` or `(untitled)`. Every
  *     template shows names or titles, so every token moved to `.t3`.
  *
  * `generated` templates produce short, bounded documents from batch facts and are never split
  * (one chunk, ordinal 0). Only the licensed-abstract variant carries long source text and is
  * chunked by [[scholarchain.rag.chunk.Chunker]].
  */
enum Template(val token: String, val documentType: VectorDocumentType, val generated: Boolean):
  case ResearcherProfile
      extends Template("researcher-profile.t3", VectorDocumentType.ResearcherProfile, true)
  case CollaborationCommunity
      extends Template(
        "collaboration-community.t3",
        VectorDocumentType.CollaborationCommunity,
        true
      )

  /** Representative-paper summary generated from metadata only (the default). */
  case PaperSummary extends Template("paper-summary.t3", VectorDocumentType.PaperAbstract, true)

  /** Representative paper with licensed abstract text; reachable only through
    * [[AbstractTextPolicy]].
    */
  case PaperAbstract extends Template("paper-abstract.t3", VectorDocumentType.PaperAbstract, false)
  case CollaborationPath
      extends Template("collaboration-path.t3", VectorDocumentType.CollaborationPath, true)
  case TopicInstitutionSummary
      extends Template(
        "topic-institution-summary.t3",
        VectorDocumentType.TopicInstitutionSummary,
        true
      )

/** Why a document could not be rendered. Never contains document text. */
final case class RenderError(template: Template, entityId: String, reasons: List[String]):
  def message: String =
    s"${template.token} $entityId: ${reasons.mkString("; ")}"

/** The exact text to store in S3 and embed, plus everything needed to build its
  * [[scholarchain.core.model.VectorMetadata]].
  *
  *   - `text` is the full document; `textSha256` is core [[StableHash.textSha256]] of its UTF-8
  *     bytes.
  *   - `sourceRecordIds` are the stable IDs of every record the rendered text mentions, sorted
  *     and distinct: the citation set for anything a reader takes from this document.
  *   - `topicIds` and `institutionIds` are the filterable facets, sorted and distinct.
  */
final case class RenderedDocument(
    template: Template,
    entityId: String,
    window: TimeWindow,
    sourceDataset: String,
    researcherId: Option[ResearcherId],
    communityId: Option[String],
    topicIds: Seq[TopicId],
    institutionIds: Seq[InstitutionId],
    sourceRecordIds: Seq[StableRef],
    text: String,
    textSha256: String
):
  def templateVersion: String = template.token
  def documentType: VectorDocumentType = template.documentType

/** The five deterministic rendering templates. Each is a pure function of its facts: collections
  * are de-duplicated by ID and sorted by a total order, lists are capped with an explicit
  * `and N more`, numbers use [[Fmt]], untrusted strings pass through [[Text.clean]], and no clock
  * or random source is read.
  */
object Templates:
  // ---- caps (part of the layout: changing one requires a token bump) ----
  val MaxNameCodePoints = 160
  val MaxTitleCodePoints = 300
  val MaxAbstractCodePoints = 20000
  val MaxTopics = 10
  val MaxInstitutions = 5
  val MaxPeople = 10
  val MaxMembers = 15
  val MaxWorks = 5
  val MaxHops = 25
  val MaxSupportingWorksPerHop = 3

  // ---- total orders ----
  private val topicOrder: Ordering[TopicRef] =
    Ordering.by((t: TopicRef) => (-t.workCount, t.name, t.id.value))
  private val institutionOrder: Ordering[InstitutionRef] =
    Ordering.by((i: InstitutionRef) => (i.name, i.id.value))

  /** Counted people first (largest count first), then uncounted ones; ties by name, then ID. */
  private val personOrder: Ordering[PersonRef] =
    Ordering.by((p: PersonRef) =>
      (if p.count.isDefined then 0 else 1, -p.count.getOrElse(0L), p.name, p.id.value)
    )
  private val workOrder: Ordering[WorkRef] =
    Ordering.by((w: WorkRef) => (w.year.getOrElse(Int.MaxValue), w.title.getOrElse(""), w.id.value))

  /** A cleaned optional value, absent when it is blank after [[Text.clean]] (for example only
    * spaces or U+00A0). Absent values leave their line out; no placeholder is printed.
    */
  private def present(s: Option[String], max: Int): Option[String] =
    s.map(Text.clean(_, max)).filter(_.nonEmpty)

  /** The display text of a referenced entity: its cleaned name, else its stable ID. */
  private def name(s: String, id: String): String =
    present(Some(s), MaxNameCodePoints).getOrElse(id)

  /** Cleans names first, then de-duplicates by ID (first in order wins) and sorts. */
  private def topicsOf(ts: Seq[TopicRef]): Seq[TopicRef] =
    distinctBy(ts.map(t => t.copy(name = name(t.name, t.id.value))).sorted(topicOrder))(
      _.id.value
    )
  private def institutionsOf(is: Seq[InstitutionRef]): Seq[InstitutionRef] =
    distinctBy(is.map(i => i.copy(name = name(i.name, i.id.value))).sorted(institutionOrder))(
      _.id.value
    )
  private def peopleOf(ps: Seq[PersonRef]): Seq[PersonRef] =
    distinctBy(ps.map(p => p.copy(name = name(p.name, p.id.value))).sorted(personOrder))(
      _.id.value
    )
  private def worksOf(ws: Seq[WorkRef]): Seq[WorkRef] =
    distinctBy(
      ws.map(w => w.copy(title = present(w.title, MaxTitleCodePoints))).sorted(workOrder)
    )(_.id.value)

  private def distinctBy[A](xs: Seq[A])(key: A => String): Seq[A] =
    val seen = scala.collection.mutable.HashSet.empty[String]
    xs.filter(x => seen.add(key(x)))

  /** `a; b; c; and 2 more`, or `None` for an empty list (the line is then left out). */
  private def capped[A](xs: Seq[A], cap: Int)(show: A => String): (Option[String], Seq[A]) =
    val shown = xs.take(cap)
    val rest = xs.size - shown.size
    val body = shown.map(show).mkString("; ")
    (Option.when(shown.nonEmpty)(if rest > 0 then s"$body; and $rest more" else body), shown)

  private def topicText(t: TopicRef): String =
    if t.workCount > 0 then s"${t.name} (${Fmt.plural(t.workCount, "work", "works")})" else t.name
  private def workText(w: WorkRef): String =
    w.title.fold(w.id.value)(t => s"\"$t\"") + w.year.fold("")(y => s" ($y)")
  private def personText(p: PersonRef, one: String, many: String): String =
    p.count.fold(p.name)(n => s"${p.name} (${Fmt.plural(n, one, many)})")

  private final class Lines:
    private val sb = new StringBuilder
    def add(label: String, value: String): Unit =
      sb.append(label).append(": ").append(value).append('\n')
    def opt(label: String, value: Option[String]): Unit = value.foreach(add(label, _))
    def head(text: String): Unit = sb.append(text).append('\n')
    def para(text: String): Unit = sb.append(text).append('\n')
    def result: String = sb.result().stripSuffix("\n")

  private def refs(xs: Seq[StableRef]): Seq[StableRef] =
    xs.map(_.value).distinct.sorted.map(v => StableRef.parse(v).toOption.get)

  private def commonChecks(
      window: TimeWindow,
      sourceDataset: String,
      tokens: Seq[(String, String)]
  ): List[String] =
    val windowErr = TimeWindow.check(window).map(describe)
    val ds = Normalization.token("sourceDataset", sourceDataset).left.toSeq.map(describe)
    val tok = tokens.flatMap((f, v) => Normalization.token(f, v).left.toSeq.map(describe))
    windowErr ++ ds ++ tok

  private def describe(e: CoreError): String = e.toString

  private def build(
      template: Template,
      entityId: String,
      window: TimeWindow,
      sourceDataset: String,
      researcherId: Option[ResearcherId],
      communityId: Option[String],
      topics: Seq[TopicRef],
      institutions: Seq[InstitutionRef],
      sources: Seq[StableRef],
      errors: List[String],
      text: => String
  ): Either[RenderError, RenderedDocument] =
    if errors.nonEmpty then Left(RenderError(template, entityId, errors))
    else
      val t = text
      Right(
        RenderedDocument(
          template,
          entityId,
          window,
          sourceDataset,
          researcherId,
          communityId,
          topics.map(_.id).distinct.sortBy(_.value),
          institutions.map(_.id).distinct.sortBy(_.value),
          refs(sources),
          t,
          StableHash.textSha256(t)
        )
      )

  // ---- 1. researcher profile ----------------------------------------------------------

  def researcherProfile(f: ResearcherProfileFacts): Either[RenderError, RenderedDocument] =
    val topics = topicsOf(f.topics)
    val insts = institutionsOf(f.institutions)
    val coauthors = peopleOf(f.topCoauthors.filterNot(_.id == f.researcherId))
    val works = worksOf(f.representativeWorks)
    val (topicLine, shownTopics) = capped(topics, MaxTopics)(topicText)
    val (instLine, shownInsts) = capped(insts, MaxInstitutions)(_.name)
    val (coLine, shownCo) =
      capped(coauthors, MaxPeople)(personText(_, "joint work", "joint works"))
    val (workLine, shownWorks) = capped(works, MaxWorks)(workText)
    val errors =
      commonChecks(f.window, f.sourceDataset, f.communityId.toSeq.map("communityId" -> _)) ++
        f.publicationCount.toList.flatMap(nonNegative("publicationCount", _)) ++
        f.distinctCoauthorCount.toList.flatMap(nonNegative("distinctCoauthorCount", _))
    build(
      Template.ResearcherProfile,
      f.researcherId.value,
      f.window,
      f.sourceDataset,
      Some(f.researcherId),
      f.communityId,
      shownTopics,
      shownInsts,
      Seq(f.researcherId.asRef) ++ shownTopics.map(_.id.asRef) ++ shownInsts.map(_.id.asRef) ++
        shownCo.map(_.id.asRef) ++ shownWorks.map(_.id.asRef),
      errors, {
        val l = Lines()
        l.head("Researcher profile")
        l.opt("Name", present(f.displayName, MaxNameCodePoints))
        l.add("Researcher ID", f.researcherId.value)
        l.add("Window", Fmt.window(f.window.startYear, f.window.endYear))
        l.opt("Publications", f.publicationCount.map(Fmt.int))
        l.opt("Distinct coauthors", f.distinctCoauthorCount.map(Fmt.int))
        l.opt("Weighted degree", f.weightedDegree.map(Fmt.decimal(_, 2)))
        f.coreness.foreach(c => l.add("Coreness", Fmt.int(c.toLong)))
        f.bridgeScore.foreach(b => l.add("Bridge score", Fmt.decimal(b, 4)))
        f.communityId.foreach(c => l.add("Community", c))
        l.opt("Topics", topicLine)
        l.opt("Institutions", instLine)
        l.opt("Frequent coauthors", coLine)
        l.opt("Representative works", workLine)
        l.add("Source dataset", f.sourceDataset)
        l.result
      }
    )

  // ---- 2. collaboration community -----------------------------------------------------

  def communityProfile(f: CommunityFacts): Either[RenderError, RenderedDocument] =
    val members = peopleOf(f.members)
    val topics = topicsOf(f.topics)
    val insts = institutionsOf(f.institutions)
    val (memberLine, shownMembers) =
      capped(members, MaxMembers)(p =>
        p.count.fold(p.name)(n => s"${p.name} (degree ${Fmt.int(n)})")
      )
    val (topicLine, shownTopics) = capped(topics, MaxTopics)(topicText)
    val (instLine, shownInsts) = capped(insts, MaxInstitutions)(_.name)
    val errors =
      commonChecks(
        f.window,
        f.sourceDataset,
        Seq("communityId" -> f.communityId, "algorithm" -> f.algorithm) ++
          f.componentId.toSeq.map("componentId" -> _)
      ) ++ nonNegative("memberCount", f.memberCount)
    build(
      Template.CollaborationCommunity,
      f.communityId,
      f.window,
      f.sourceDataset,
      None,
      Some(f.communityId),
      shownTopics,
      shownInsts,
      shownMembers.map(_.id.asRef) ++ shownTopics.map(_.id.asRef) ++ shownInsts.map(_.id.asRef),
      errors, {
        val l = Lines()
        l.head("Collaboration community")
        l.add("Community ID", f.communityId)
        l.add("Window", Fmt.window(f.window.startYear, f.window.endYear))
        l.add(
          "Algorithm",
          s"${Text.clean(f.algorithm, MaxNameCodePoints)} (approximate; membership depends on the algorithm)"
        )
        l.add("Members", Fmt.int(f.memberCount))
        f.componentId.foreach(c => l.add("Connected component", c))
        f.internalEdgeCount.foreach(n => l.add("Internal coauthor edges", Fmt.int(n)))
        f.crossCommunityEdgeCount.foreach(n => l.add("Cross-community edges", Fmt.int(n)))
        l.opt("Most connected members", memberLine)
        l.opt("Topics", topicLine)
        l.opt("Institutions", instLine)
        l.add("Source dataset", f.sourceDataset)
        l.result
      }
    )

  // ---- 3. representative paper ----------------------------------------------------------

  /** Metadata-only summary unless `policy` permits the attached abstract. With the default
    * [[AbstractTextPolicy.Disabled]], `abstractText` is ignored entirely and the template is
    * [[Template.PaperSummary]].
    */
  def paperSummary(
      f: PaperFacts,
      policy: AbstractTextPolicy = AbstractTextPolicy.Disabled
  ): Either[RenderError, RenderedDocument] =
    val permitted = f.abstractText.filter(policy.permits)
    val template = if permitted.isDefined then Template.PaperAbstract else Template.PaperSummary
    val authors = distinctBy(
      f.authors
        .map(a => a.copy(name = name(a.name, a.id.value)))
        .sortBy(a => (a.position, a.id.value))
    )(_.id.value)
    val topics = topicsOf(f.topics)
    val venues = distinctBy(
      f.venues.map(v => v.copy(name = name(v.name, v.id.value))).sortBy(v => (v.name, v.id.value))
    )(_.id.value)
    val (authorLine, shownAuthors) = capped(authors, MaxPeople)(_.name)
    val (topicLine, shownTopics) = capped(topics, MaxTopics)(topicText)
    val (venueLine, shownVenues) = capped(venues, MaxInstitutions)(_.name)
    val errors =
      commonChecks(f.window, f.sourceDataset, Nil) ++
        f.citationCount.toList.flatMap(nonNegative("citationCount", _)) ++
        f.referenceCount.toList.flatMap(nonNegative("referenceCount", _)) ++
        f.year.filterNot(f.window.contains).map(y => s"year $y is outside the window").toList
    build(
      template,
      f.workId.value,
      f.window,
      f.sourceDataset,
      None,
      None,
      shownTopics,
      Nil,
      Seq(f.workId.asRef) ++ shownVenues.map(_.id.asRef) ++ shownAuthors.map(_.id.asRef) ++
        shownTopics.map(_.id.asRef),
      errors, {
        val l = Lines()
        l.head("Representative paper")
        l.opt("Title", present(f.title, MaxTitleCodePoints))
        l.add("Work ID", f.workId.value)
        l.opt("Year", f.year.map(_.toString))
        l.opt(if shownVenues.size > 1 then "Venues" else "Venue", venueLine)
        l.opt("Authors", authorLine)
        l.opt("Topics", topicLine)
        f.citationCount.foreach(n => l.add("Citations", Fmt.int(n)))
        f.referenceCount.foreach(n => l.add("References", Fmt.int(n)))
        l.add("Source dataset", f.sourceDataset)
        permitted match
          case Some(a) =>
            l.add("Abstract license", Text.clean(a.licenseId, MaxNameCodePoints))
            l.para("Abstract: " + Text.clean(a.text, MaxAbstractCodePoints))
          case None =>
            l.add("Summary basis", "bibliographic metadata only; no abstract text")
        l.result
      }
    )

  // ---- 4. collaboration path ----------------------------------------------------------

  def collaborationPath(f: PathFacts): Either[RenderError, RenderedDocument] =
    val shape: List[String] = f.outcome match
      case PathOutcome.Found =>
        if f.hops.isEmpty then List("a found path needs at least one hop")
        else
          val first =
            Option.when(f.hops.head.from.id != f.source.id)("first hop must start at source")
          val last = Option.when(f.hops.last.to.id != f.target.id)("last hop must end at target")
          val links = f.hops
            .sliding(2)
            .collect { case Seq(a, b) if a.to.id != b.from.id => "hops are not contiguous" }
            .take(1)
          (first ++ last ++ links).toList
      case PathOutcome.NoPath(reason) =>
        (if f.hops.nonEmpty then List("a no-path outcome has no hops") else Nil) ++
          Normalization.token("reason", reason).left.toSeq.map(describe)
    val errors =
      commonChecks(f.window, f.sourceDataset, Seq("pairId" -> f.pairId)) ++ shape ++
        f.hops.flatMap(h => h.jointWorkCount.toList.flatMap(nonNegative("jointWorkCount", _)))
    val shownHops = f.hops.take(MaxHops)
    val hopWorks = shownHops.map(h => worksOf(h.supportingWorks).take(MaxSupportingWorksPerHop))
    val people = Seq(f.source, f.target) ++ shownHops.flatMap(h => Seq(h.from, h.to))
    build(
      Template.CollaborationPath,
      f.pairId,
      f.window,
      f.sourceDataset,
      None,
      None,
      Nil,
      Nil,
      people.map(_.id.asRef) ++ hopWorks.flatten.map(_.id.asRef),
      errors, {
        val l = Lines()
        l.head("Collaboration path")
        l.add("Pair ID", f.pairId)
        l.add("Window", Fmt.window(f.window.startYear, f.window.endYear))
        l.add("From", name(f.source.name, f.source.id.value))
        l.add("To", name(f.target.name, f.target.id.value))
        f.outcome match
          case PathOutcome.Found =>
            l.add("Outcome", "path found")
            l.add("Length", Fmt.plural(f.hops.size.toLong, "hop", "hops"))
            shownHops.zip(hopWorks).zipWithIndex.foreach { case ((h, ws), i) =>
              val details =
                h.jointWorkCount.map(Fmt.plural(_, "joint work", "joint works")).toSeq ++
                  ws.map(workText)
              val suffix = if details.isEmpty then "" else details.mkString(" (", "; ", ")")
              l.add(
                s"Hop ${i + 1}",
                s"${name(h.from.name, h.from.id.value)} -> ${name(h.to.name, h.to.id.value)}$suffix"
              )
            }
            if f.hops.size > shownHops.size then
              l.add("Further hops", Fmt.int((f.hops.size - shownHops.size).toLong))
          case PathOutcome.NoPath(reason) =>
            l.add("Outcome", s"no path ($reason)")
        l.add("Source dataset", f.sourceDataset)
        l.result
      }
    )

  // ---- 5. topic or institution summary ------------------------------------------------

  def topicInstitutionSummary(f: TopicInstitutionFacts): Either[RenderError, RenderedDocument] =
    val leaders = peopleOf(f.leadingResearchers)
    val relTopics = topicsOf(f.relatedTopics)
    val relInsts = institutionsOf(f.relatedInstitutions)
    val works = worksOf(f.representativeWorks)
    val (leaderLine, shownLeaders) = capped(leaders, MaxPeople)(personText(_, "work", "works"))
    val (topicLine, shownTopics) = capped(relTopics, MaxTopics)(topicText)
    val (instLine, shownInsts) = capped(relInsts, MaxInstitutions)(_.name)
    val (workLine, shownWorks) = capped(works, MaxWorks)(workText)
    val (entityId, subjectRef, facetTopics, facetInsts) = f.subject match
      case SummarySubject.Topic(id, _, parent) =>
        val selfRef = TopicRef(id, "", 0)
        (id.value, id.asRef, (selfRef +: parent.toSeq) ++ shownTopics, shownInsts)
      case SummarySubject.Institution(id, _, _) =>
        (id.value, id.asRef, shownTopics, InstitutionRef(id, "") +: shownInsts)
    val parentRef = f.subject match
      case SummarySubject.Topic(_, _, Some(p)) => Seq(p.id.asRef)
      case _ => Nil
    val years = (f.firstYear, f.lastYear) match
      case (Some(a), Some(b)) if a > b => List(s"firstYear $a is after lastYear $b")
      case _ => Nil
    val errors =
      commonChecks(f.window, f.sourceDataset, f.countScope.toSeq.map("countScope" -> _)) ++
        f.workCount.toList.flatMap(nonNegative("workCount", _)) ++
        nonNegative("researcherCount", f.researcherCount) ++ years
    build(
      Template.TopicInstitutionSummary,
      entityId,
      f.window,
      f.sourceDataset,
      None,
      None,
      facetTopics,
      facetInsts,
      Seq(subjectRef) ++ parentRef ++ shownLeaders.map(_.id.asRef) ++
        shownTopics.map(_.id.asRef) ++ shownInsts.map(_.id.asRef) ++ shownWorks.map(_.id.asRef),
      errors, {
        val l = Lines()
        f.subject match
          case SummarySubject.Topic(id, n, parent) =>
            l.head("Topic summary")
            l.opt("Topic", present(n, MaxNameCodePoints))
            l.add("Topic ID", id.value)
            parent.foreach(p => l.add("Parent topic", name(p.name, p.id.value)))
          case SummarySubject.Institution(id, n, country) =>
            l.head("Institution summary")
            l.opt("Institution", present(n, MaxNameCodePoints))
            l.add("Institution ID", id.value)
            l.opt("Country", present(country, MaxNameCodePoints))
        l.add("Window", Fmt.window(f.window.startYear, f.window.endYear))
        l.opt("Works", f.workCount.map(Fmt.int))
        l.add("Researchers", Fmt.int(f.researcherCount))
        l.opt("Count scope", present(f.countScope, MaxNameCodePoints))
        f.firstYear.foreach(y => l.add("First work year", y.toString))
        f.lastYear.foreach(y => l.add("Last work year", y.toString))
        l.opt("Leading researchers", leaderLine)
        l.opt("Related topics", topicLine)
        l.opt("Related institutions", instLine)
        l.opt("Representative works", workLine)
        l.add("Source dataset", f.sourceDataset)
        l.result
      }
    )

  private def nonNegative(field: String, n: Long): List[String] =
    if n < 0 then List(s"$field must be >= 0, was $n") else Nil
