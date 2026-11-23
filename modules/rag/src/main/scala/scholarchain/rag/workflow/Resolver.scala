package scholarchain.rag.workflow

import scholarchain.core.ids.{Normalization, ResearcherId, RunId}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.GraphQueries
import scholarchain.storage.ports.GraphReader
import scholarchain.storage.dynamodb.EntityLinkCacheStore
import scholarchain.storage.ports.collab.{DirectoryEntry, ResearcherDirectory}

/** How a name was resolved. */
enum ResolutionStatus(val wire: String):
  /** One candidate, in the graph subset, with confidence at or above the threshold. */
  case Resolved extends ResolutionStatus("RESOLVED")

  /** Several candidates remain, or the only candidate is a weak (initial or variant) match. */
  case Ambiguous extends ResolutionStatus("AMBIGUOUS")

  /** No candidate in the entity-resolution output. */
  case NotFound extends ResolutionStatus("NOT_FOUND")

  /** The researcher exists in the entity-resolution output but not in the loaded graph subset. */
  case OutsideSubset extends ResolutionStatus("OUTSIDE_SUBSET")

/** One candidate with the context used to disambiguate it. */
final case class Candidate(
    entry: DirectoryEntry,
    matchKind: String,
    confidence: Double,
    inGraph: Boolean,
    graphRunId: Option[String],
    mentionResolutions: Map[String, Int],
    coauthorContext: Seq[String],
    reasons: Seq[String]
):
  def toJson: ujson.Obj = ujson.Obj(
    "researcherId" -> entry.researcherId.value,
    "displayName" -> entry.displayName,
    "matchKind" -> matchKind,
    "confidence" -> confidence,
    "inGraphSubset" -> inGraph,
    // Gap 24: stored identifiers are screened here too (ResearcherResolver.screened*).
    "orcid" -> entry.orcid.fold[ujson.Value](ujson.Null)(o =>
      if o == null || o.isBlank then ujson.Str("")
      else ujson.Str(ResearcherResolver.screenedOrcid(Some(o)))
    ),
    "sourceIdentifier" -> ResearcherResolver.screenedSourceIdentifier(
      entry.anchorSource,
      entry.anchorKey
    ),
    "affiliations" -> ujson.Arr.from(entry.institutionNames.map(ujson.Str(_))),
    "coauthorContext" -> ujson.Arr.from(coauthorContext.map(ujson.Str(_))),
    "mentionResolutions" -> ujson.Obj.from(
      mentionResolutions.toSeq.sorted.map((k, v) => k -> ujson.Num(v.toDouble))
    ),
    "reasons" -> ujson.Arr.from(reasons.map(ujson.Str(_)))
  )

/** The resolution of one user-supplied name. */
final case class Resolution(
    query: String,
    status: ResolutionStatus,
    chosen: Option[Candidate],
    candidates: Seq[Candidate]
):
  def toJson: ujson.Obj = ujson.Obj(
    "query" -> query,
    "status" -> status.wire,
    "researcherId" -> chosen.fold[ujson.Value](ujson.Null)(c =>
      ujson.Str(c.entry.researcherId.value)
    ),
    "candidates" -> ujson.Arr.from(candidates.map(_.toJson))
  )

/** Resolver settings. `threshold`: minimum confidence of an accepted resolution. */
final case class ResolverSettings(
    threshold: Double = 0.75,
    maxCandidates: Int = 10,
    coauthorContext: Int = 5,
    mentionSample: Int = 25
)

/** ResearcherResolverAgent: user-supplied names to canonical researcher IDs, from the
  * entity-resolution outputs only (directory, RESOLVES_TO links, graph vertices). No model is
  * consulted and no vector similarity is used for identity.
  *
  * Rules:
  *   1. A `res:` ID in the question is looked up directly (confidence 1.0 when the graph has it).
  *   2. Otherwise the name is normalised with core `Normalization.personName` and matched exactly
  *      against display names (base confidence 0.9). Without an exact match, entries with the same
  *      surname whose other tokens are compatible (an initial matches a token that starts with it)
  *      are variant candidates (base confidence 0.6).
  *   3. Disambiguation hints, each +0.1 and recorded as a reason: an ORCID in the question equal to
  *      the candidate's (sets confidence to 1.0); one of the candidate's affiliation names in the
  *      question; another researcher named in the question who is a direct coauthor of the
  *      candidate in the baseline window.
  *   4. With several candidates, one is chosen only if its hint count is strictly highest; its
  *      confidence is then `min(0.95, 0.7 + 0.1 * hints)`. Otherwise the status is AMBIGUOUS and
  *      every candidate is returned.
  *   5. A chosen candidate below `threshold` is AMBIGUOUS (the caller asks rather than guesses).
  *      A chosen candidate missing from the graph subset is OUTSIDE_SUBSET.
  */
final class ResearcherResolver(
    directory: ResearcherDirectory,
    graph: GraphReader,
    links: EntityLinkCacheStore,
    settings: ResolverSettings = ResolverSettings(),
    gate: StoreGate = StoreGate.Open
):
  private val Baseline = PlanParser.BaselineWindow
  private val OrcidPattern = "\\b([0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X])\\b".r

  private def graphVertex(id: ResearcherId): Either[StorageError, Option[ujson.Obj]] =
    GraphQueries.researcher(id).flatMap(graph.read).map(_.headOption)

  private def props(row: ujson.Obj): Map[String, ujson.Value] =
    row.value.get("properties") match
      case Some(o: ujson.Obj) => o.value.toMap
      case _ => Map.empty

  private def str(m: Map[String, ujson.Value], k: String): Option[String] =
    m.get(k).collect { case ujson.Str(s) if s.nonEmpty => s }

  private def coauthorIds(id: ResearcherId, n: Int): Either[StorageError, Seq[String]] =
    GraphQueries
      .coauthors(id, Baseline, n)
      .flatMap(graph.read)
      .map(_.flatMap(_.value.get("coauthorId").collect { case ujson.Str(s) => s }))

  /** The display name stored on a graph vertex, if any. */
  def displayNameOf(id: String): Either[StorageError, Option[String]] =
    ResearcherId.parse(id) match
      case Left(_) => Right(None)
      case Right(r) => graphVertex(r).map(_.flatMap(row => str(props(row), "displayName")))

  def resolve(
      query: String,
      question: String,
      otherNames: Seq[String],
      institutionHint: Option[String]
  ): Either[StorageError, Resolution] =
    ResearcherId.parse(query) match
      case Right(id) => byId(query, id)
      case Left(_) => byName(query, question, otherNames, institutionHint)

  private def byId(query: String, id: ResearcherId): Either[StorageError, Resolution] =
    graphVertex(id).map {
      case None => Resolution(query, ResolutionStatus.NotFound, None, Nil)
      case Some(row) =>
        val p = props(row)
        val entry = DirectoryEntry(
          id,
          str(p, "displayName").getOrElse(id.value),
          str(p, "orcid"),
          str(p, "anchorSource").getOrElse("graph"),
          id.value,
          Nil,
          Nil,
          0,
          0,
          str(p, "sourceRunId").flatMap(RunId.parse(_).toOption).getOrElse(placeholderRun)
        )
        val c = Candidate(
          entry,
          "researcher-id",
          1.0,
          inGraph = true,
          str(p, "sourceRunId"),
          Map.empty,
          Nil,
          Seq("researcher ID given in the question")
        )
        Resolution(query, ResolutionStatus.Resolved, Some(c), Seq(c))
    }

  /** Used only when a vertex carries no run ID; never cited as a run (see `graphRunId`). */
  private lazy val placeholderRun: RunId =
    RunId.parse("run:" + "0" * 32).fold(e => throw IllegalStateException(e.toString), identity)

  private def compatible(queryTokens: Seq[String], nameTokens: Seq[String]): Boolean =
    queryTokens.size <= nameTokens.size && queryTokens.lastOption == nameTokens.lastOption && {
      val qInit = queryTokens.dropRight(1)
      val nInit = nameTokens.dropRight(1)
      qInit.zip(nInit).forall((q, n) => q == n || (q.length == 1 && n.startsWith(q)))
    }

  private def byName(
      query: String,
      question: String,
      otherNames: Seq[String],
      institutionHint: Option[String]
  ): Either[StorageError, Resolution] =
    Normalization.personName(query) match
      case Left(_) => Right(Resolution(query, ResolutionStatus.NotFound, None, Nil))
      case Right(n) =>
        val tokens = n.split(' ').toSeq
        for
          exact <- directory.exact(n, settings.maxCandidates)
          variants <-
            if exact.nonEmpty then Right(Nil)
            else
              directory
                .bySurname(tokens.last, 50)
                .map(_.filter(e => compatible(tokens, e.normalizedName.split(' ').toSeq)))
          base = exact.map(_ -> "exact-name") ++
            variants.take(settings.maxCandidates).map(_ -> "name-variant")
          enriched <- traverse(base)((e, kind) =>
            enrich(e, kind, question, otherNames, institutionHint)
          )
        yield decide(query, enriched)

  private def enrich(
      e: DirectoryEntry,
      kind: String,
      question: String,
      otherNames: Seq[String],
      institutionHint: Option[String]
  ): Either[StorageError, (Candidate, Int)] =
    for
      vertex <- graphVertex(e.researcherId)
      coIds <- if vertex.isDefined then coauthorIds(e.researcherId, 200) else Right(Nil)
      names <- traverse(coIds.take(settings.coauthorContext))(displayNameOf)
      links <- gate(links.byResearcher(e.researcherId, settings.mentionSample))
      // A named coauthor counts only if the directory resolves another name in the question
      // exactly to one of this candidate's direct coauthors.
      otherIds <- traverse(otherNames.flatMap(Normalization.personName(_).toOption))(n =>
        directory.exact(n, settings.maxCandidates).map(_.map(_.researcherId.value))
      )
      namedCoauthor = otherIds.flatten.exists(coIds.toSet)
    yield
      val orcids = OrcidPattern.findAllMatchIn(question).map(_.group(1)).toSet
      val orcidHit = e.orcid.exists(o => orcids.contains(o.stripPrefix("https://orcid.org/")))
      val instHit = e.institutionNames.exists(i =>
        PlanParser.occursIn(question, i) || institutionHint.exists(h =>
          PlanParser.folded(h) == PlanParser.folded(i)
        )
      )
      val reasons = Seq(
        Option.when(kind == "exact-name")("normalised name equals the stored display name"),
        Option.when(kind == "name-variant")(
          "surname matches and the other name parts are compatible"
        ),
        Option.when(orcidHit)("ORCID in the question matches"),
        Option.when(instHit)("an affiliation of this researcher is named in the question"),
        Option.when(namedCoauthor)("another researcher named in the question is a direct coauthor"),
        Option.when(vertex.isEmpty)("not in the loaded graph subset")
      ).flatten
      val hints = Seq(orcidHit, instHit, namedCoauthor).count(identity)
      val base = if kind == "exact-name" then 0.9 else 0.6
      val conf = if orcidHit then 1.0 else math.min(0.95, base + 0.1 * hints)
      val p = vertex.map(props).getOrElse(Map.empty)
      (
        Candidate(
          e,
          kind,
          conf,
          vertex.isDefined,
          str(p, "sourceRunId"),
          links.groupBy(_.resolution).view.mapValues(_.size).toMap,
          names.flatten,
          reasons
        ),
        hints + (if orcidHit then 10 else 0)
      )

  private def decide(query: String, cs: Seq[(Candidate, Int)]): Resolution =
    val all = cs.map(_._1)
    cs match
      case Seq() => Resolution(query, ResolutionStatus.NotFound, None, Nil)
      case Seq((c, _)) => finish(query, c, all)
      case many =>
        val best = many.map(_._2).max
        val top = many.filter(_._2 == best)
        if best > 0 && top.size == 1 then
          val (c, hints) = top.head
          val conf = if c.confidence >= 1.0 then 1.0 else math.min(0.95, 0.7 + 0.1 * hints)
          finish(query, c.copy(confidence = conf), all)
        else Resolution(query, ResolutionStatus.Ambiguous, None, all)

  private def finish(query: String, c: Candidate, all: Seq[Candidate]): Resolution =
    if c.confidence < settings.threshold then
      Resolution(query, ResolutionStatus.Ambiguous, None, all)
    else if !c.inGraph then Resolution(query, ResolutionStatus.OutsideSubset, None, all)
    else Resolution(query, ResolutionStatus.Resolved, Some(c), all)

  private def traverse[A, B](
      xs: Seq[A]
  )(f: A => Either[StorageError, B]): Either[StorageError, Seq[B]] =
    xs.foldLeft[Either[StorageError, Vector[B]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => f(x).map(v :+ _))
    )

object ResearcherResolver:
  /** The identity evidence of a resolved researcher: display name, source identifier, ORCID,
    * affiliations, mention resolutions, coauthor context, and confidence.
    */
  /** The fixed value shown instead of a stored identifier that fails screening (gap 24). */
  val IdentifierWithheld: String = "withheld"

  /** A source key shown in evidence: identifier characters only, no whitespace or markup. */
  private val SourceKeyShape = "^[A-Za-z0-9._:/~+\\-]{1,256}$".r

  /** The stored `(anchorSource, anchorKey)` as `source:key`, shown only when the source is a known
    * [[scholarchain.core.model.SourceType]], the key normalises under core's rule for that source,
    * the key is identifier-shaped ([[SourceKeyShape]]) and the instruction screen
    * ([[UntrustedText.looksLikeInstruction]]) passes. Otherwise the fixed [[IdentifierWithheld]].
    */
  def screenedSourceIdentifier(anchorSource: String, anchorKey: String): String =
    val shown =
      for
        src <- scholarchain.core.model.SourceType.values.find(_.wire == anchorSource)
        key <- Normalization.keyFor(src, anchorKey).toOption
        if SourceKeyShape.matches(key) && !UntrustedText.looksLikeInstruction(key)
      yield s"${src.wire}:$key"
    shown.getOrElse(IdentifierWithheld)

  /** A stored ORCID shown in evidence: the normalised iD when it has the ORCID iD format and
    * checksum (core [[Normalization.orcid]]), `none` when absent, else [[IdentifierWithheld]].
    */
  def screenedOrcid(orcid: Option[String]): String =
    orcid match
      case None => "none"
      case Some(o) if o == null || o.isBlank => "none"
      case Some(o) => Normalization.orcid(o).toOption.getOrElse(IdentifierWithheld)

  def identityEvidence(r: Resolution): Option[Evidence] =
    r.chosen.map { c =>
      val e = c.entry
      Evidence.of(
        EvidenceKind.Identity,
        Seq(e.researcherId.value),
        Seq(
          "displayName" -> FactValue.Txt(e.displayName),
          "query" -> FactValue.Txt(r.query),
          "matchKind" -> FactValue.Txt(c.matchKind),
          // Gap 24: stored identifiers are screened before they enter the evidence.
          "sourceIdentifier" -> FactValue.Txt(
            screenedSourceIdentifier(e.anchorSource, e.anchorKey)
          ),
          "orcid" -> FactValue.Txt(screenedOrcid(e.orcid)),
          "affiliations" -> FactValue.Txt(e.institutionNames.mkString("; ")),
          "coauthorContext" -> FactValue.Txt(c.coauthorContext.mkString("; ")),
          "candidateCount" -> FactValue.Whole(r.candidates.size.toLong),
          "confidence" -> FactValue.Num(c.confidence)
        ),
        Seq(e.researcherId.asRef),
        None,
        c.graphRunId.flatMap(RunId.parse(_).toOption),
        score = Some(c.confidence)
      )
    }
