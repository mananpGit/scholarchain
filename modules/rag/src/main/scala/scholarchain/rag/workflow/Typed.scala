package scholarchain.rag.workflow

import scholarchain.core.ids.EvidenceId
import scholarchain.core.model.{AnswerClaim, TimeWindow, VerificationStatus}
import scholarchain.rag.text.{Fmt, Text}

/** One claim of `collab-answer-draft.v3` (Phase 9 fix round 4, option (a)). The model chooses a
  * claim type, the one evidence item the claim rests on, and the one value it read from that item.
  * It writes no text: the sentence shown to the user is generated from the bound evidence by
  * [[ClaimTemplates]], so no model wording can reach a verified claim.
  */
final case class TypedClaim(claimType: ClaimType, handles: Seq[String], values: Seq[ClaimValue])

/** The typed claim vocabulary of `collab-answer-draft.v3` and `collab-verifier.v8`.
  *
  * Each claim type lists the fields it may bind and, per field, the evidence kinds that carry it.
  * A claim binds exactly one value (a semantic description binds none), so each verified claim is
  * one evidence-backed fact. There is no comparison, trend or superlative claim type: the decision
  * of this round ("stricter, not smarter") is not to offer one, so no direction is ever stated,
  * whether computed or taken from the model. Ranking claims restate the rank and tie data of one
  * ranking item; nothing else may state a position.
  */
object TypedClaims:
  import EvidenceKind as K

  /** Claim types the model may return. Identity, bridge and publication (v2) are not offered. */
  val Allowed: Seq[ClaimType] = Seq(
    ClaimType.Metric,
    ClaimType.Temporal,
    ClaimType.TeamSize,
    ClaimType.Coauthorship,
    ClaimType.Path,
    ClaimType.Component,
    ClaimType.Community,
    ClaimType.Ranking,
    ClaimType.SemanticDescription
  )

  private val researcherMetrics: Map[String, Set[EvidenceKind]] = Map(
    "publicationCount" -> Set(K.Metric),
    "distinctCoauthorCount" -> Set(K.Metric),
    "totalCoauthorOccurrences" -> Set(K.Metric),
    "weightedDegree" -> Set(K.Metric),
    "coreness" -> Set(K.Metric)
  )

  /** Claim type -> bindable field -> evidence kinds that carry the field. */
  val Fields: Map[ClaimType, Map[String, Set[EvidenceKind]]] = Map(
    ClaimType.Metric -> (researcherMetrics ++ Map(
      "participationCoefficient" -> Set(K.Bridge),
      "crossCommunityDegree" -> Set(K.Bridge),
      "distinctOtherCommunities" -> Set(K.Bridge)
    )),
    ClaimType.Temporal -> researcherMetrics,
    ClaimType.TeamSize -> Map(
      "maximumTeamSize" -> Set(K.Metric),
      "maximumCoauthorsOnOnePaper" -> Set(K.Metric),
      "averageCoauthorsPerPaper" -> Set(K.Metric),
      "maximumTeamWorkCount" -> Set(K.Metric)
    ),
    ClaimType.Coauthorship -> Map("jointPublicationCount" -> Set(K.Coauthorship)),
    ClaimType.Path -> Map(
      "pathLength" -> Set(K.Path),
      "pathFound" -> Set(K.PathSearch),
      "maxHopsSearched" -> Set(K.PathSearch)
    ),
    ClaimType.Component -> Map(
      "componentId" -> Set(K.Metric),
      "componentSize" -> Set(K.Metric),
      "sameComponent" -> Set(K.Comparison)
    ),
    ClaimType.Community -> Map(
      "communityId" -> Set(K.Metric),
      "communitySize" -> Set(K.Community),
      "sameCommunity" -> Set(K.Comparison)
    ),
    ClaimType.Ranking -> Map("rank" -> Set(K.Ranking)),
    ClaimType.SemanticDescription -> Map.empty
  )

  /** Every field any claim type may bind. */
  val AllFields: Set[String] = Fields.values.flatMap(_.keySet).toSet

/** Parses the synthesis model's JSON against `collab-answer-draft.v3`, strictly, as the planner's
  * output is parsed:
  *
  * {{{
  * {"schemaVersion": "collab-answer-draft.v3",
  *  "claims": [{"type": "metric", "evidence": ["E3"],
  *              "values": [{"subject": "res:...", "field": "publicationCount", "value": 4,
  *                          "window": "2016-2020"}]},
  *             {"type": "semantic-description", "evidence": ["S1"], "values": []}]}
  * }}}
  *
  *   - only these keys, at every level, and all of them: no `text`, `uncertainty`, `narrative`,
  *     `reasoning` or any other slot, so there is no channel for prose;
  *   - `type` is one of [[TypedClaims.Allowed]];
  *   - `evidence` holds exactly one handle: `S<n>` for a semantic description, `E<n>` otherwise;
  *   - `values` holds exactly one value (none for a semantic description) whose `field` is one the
  *     claim type may bind ([[TypedClaims.Fields]]);
  *   - `subject` and string values are identifier tokens (`[A-Za-z0-9:_.-]`, at most 128
  *     characters), so a sentence cannot ride in them; numbers must be finite; `window` is
  *     `YYYY-YYYY`;
  *   - 1 to [[MaxClaims]] claims.
  *
  * Error messages name only field paths and limits, never text the model wrote.
  */
object TypedDraftParser:
  val MaxClaims: Int = 16
  val TopKeys: Set[String] = Set("schemaVersion", "claims")
  val ClaimKeys: Set[String] = Set("type", "evidence", "values")
  val ValueKeys: Set[String] = Set("subject", "field", "value", "window")
  private val Handle = "^([ES])[1-9][0-9]{0,2}$".r
  private val Token = "^[A-Za-z0-9:_.\\-]{1,128}$".r
  private val WindowText = "^([0-9]{4})-([0-9]{4})$".r

  def parse(raw: String): Either[List[String], Seq[TypedClaim]] =
    PlanParser.jsonObject(raw).flatMap(fromJson)

  def fromJson(o: ujson.Obj): Either[List[String], Seq[TypedClaim]] =
    val errors = collection.mutable.ListBuffer.empty[String]
    val unknown = o.value.keySet.toSet -- TopKeys
    if unknown.nonEmpty then errors += s"${unknown.size} key(s) outside the schema"
    if !o.value.get("schemaVersion").contains(ujson.Str(WorkflowVersions.AnswerDraftSchema)) then
      errors += s"schemaVersion must be ${WorkflowVersions.AnswerDraftSchema}"
    val claims = o.value.get("claims") match
      case Some(ujson.Arr(xs)) if xs.isEmpty => errors += "claims must not be empty"; Nil
      case Some(ujson.Arr(xs)) if xs.size > MaxClaims => errors += s"at most $MaxClaims claims"; Nil
      case Some(ujson.Arr(xs)) => xs.toSeq.zipWithIndex.flatMap((c, i) => claim(c, i, errors))
      case _ => errors += "claims must be an array"; Nil
    if errors.nonEmpty then Left(errors.toList.distinct) else Right(claims)

  private def claim(
      v: ujson.Value,
      i: Int,
      errors: collection.mutable.ListBuffer[String]
  ): Option[TypedClaim] =
    v match
      case c: ujson.Obj =>
        val keys = c.value.keySet.toSet
        if (keys -- ClaimKeys).nonEmpty then
          errors += s"claims[$i]: ${(keys -- ClaimKeys).size} key(s) outside the schema (only type, evidence and values; no text)"
        if (ClaimKeys -- keys).nonEmpty then
          errors += s"claims[$i]: type, evidence and values are all required"
        val tpe = c.value.get("type") match
          case Some(ujson.Str(s)) =>
            ClaimType.fromWire(s).filter(TypedClaims.Allowed.contains).orElse {
              errors += s"claims[$i].type is not an allowed claim type"; None
            }
          case _ => errors += s"claims[$i].type must be a string"; None
        val semantic = tpe.contains(ClaimType.SemanticDescription)
        val handles = c.value.get("evidence") match
          case Some(ujson.Arr(hs)) if hs.size == 1 =>
            hs.toSeq.flatMap {
              case ujson.Str(h @ Handle(cls)) =>
                if tpe.isDefined && semantic != (cls == "S") then
                  errors += s"claims[$i].evidence: a semantic description cites one S handle, every other claim one E handle"
                  None
                else Some(h)
              case _ => errors += s"claims[$i].evidence must hold a handle like E1 or S1"; None
            }
          case _ => errors += s"claims[$i].evidence must be an array of exactly one handle"; Nil
        val want = if semantic then 0 else 1
        val values = c.value.get("values") match
          case Some(ujson.Arr(vs)) if vs.size == want =>
            vs.toSeq.flatMap(value(_, i, tpe, errors))
          case Some(ujson.Arr(_)) =>
            errors += (
              if semantic then s"claims[$i].values must be empty for a semantic description"
              else s"claims[$i].values must hold exactly one value (each value is its own claim)"
            )
            Nil
          case _ => errors += s"claims[$i].values must be an array"; Nil
        for t <- tpe if handles.size == 1 && values.size == want
        yield TypedClaim(t, handles, values)
      case _ => errors += s"claims[$i] must be an object"; None

  private def value(
      v: ujson.Value,
      i: Int,
      tpe: Option[ClaimType],
      errors: collection.mutable.ListBuffer[String]
  ): Option[ClaimValue] =
    v match
      case o: ujson.Obj =>
        val keys = o.value.keySet.toSet
        if keys != ValueKeys then
          errors += s"claims[$i].values[0] must have exactly subject, field, value and window"
        val subject = o.value.get("subject").collect { case ujson.Str(s @ Token()) => s }
        val field = o.value.get("field").collect {
          case ujson.Str(s) if TypedClaims.AllFields(s) => s
        }
        val x = o.value.get("value").collect {
          case n @ ujson.Num(d) if !d.isNaN && !d.isInfinite => n
          case b: ujson.Bool => b
          case s @ ujson.Str(Token()) => s
        }
        val window = o.value.get("window").collect {
          case ujson.Str(WindowText(a, b)) if a.toInt <= b.toInt => TimeWindow(a.toInt, b.toInt)
        }
        if subject.isEmpty then
          errors += s"claims[$i].values[0].subject must be an identifier of at most 128 characters"
        if field.isEmpty then errors += s"claims[$i].values[0].field is not an allowed field"
        else if !tpe.forall(t => TypedClaims.Fields(t).contains(field.get)) then
          errors += s"claims[$i].values[0].field is not allowed for this claim type"
        if x.isEmpty then
          errors += s"claims[$i].values[0].value must be a finite number, a boolean or an identifier"
        if window.isEmpty then errors += s"claims[$i].values[0].window is required as YYYY-YYYY"
        for s <- subject; f <- field; xv <- x; w <- window yield ClaimValue(s, f, xv, w)
      case _ => errors += s"claims[$i].values[0] must be an object"; None

/** The secondary screen (`collab-verifier.v8`) on the only dataset text that reaches an answer
  * outside a fixed template slot: semantic excerpts and store names of researchers who were not
  * resolved. The word lists of `collab-verifier.v7` are no longer the primary defence (no model
  * text reaches an answer); here they reject text that would read as a comparison, trend,
  * superlative, rank or verdict, and text that holds a number word.
  *
  * v9 (fix round 5, M1): it also rejects instruction-like text, checked on the normalised text
  * ([[UntrustedText.looksLikeInstruction]]).
  */
object TextScreen:
  /** Verdict words the v7 lists did not hold (fix round 4, M4). */
  val VerdictWords: scala.util.matching.Regex =
    ("\\b(?:only|last|peak\\w*|record\\w*|unmatched|unrivall?ed|unparall?ell?ed|dominan\\w*|" +
      "number[ -]one|champion\\w*|winn\\w*|beat\\w*|ahead|trail\\w*|outperform\\w*|superior|" +
      "inferior|bigger|smaller|larger|shrank|shrink\\w*|surg\\w*|plummet\\w*|spik\\w*|slump\\w*|" +
      "rank|ranks|ranked|ranking|rankings|top|tops|topped|topping|bottom|bottoms|lead\\w*|" +
      "win|wins|won|loses?|lost)\\b").r

  /** The reasons `text` is refused; empty when it passes. Names are not masked: every word counts. */
  def reasons(text: String): Seq[String] =
    val folded = ClaimVerifier.maskNames(text, Nil)
    val prepared = NumberScan.prepare(text).replaceAll("\\bat (most|least)\\b", "at")
    Seq(
      Option.when(ClaimVerifier.ComparisonOrChange.findFirstIn(folded).isDefined)(
        "comparison or change-over-time wording"
      ),
      Option.when(ClaimVerifier.FirstPlaceWording.findFirstIn(prepared).isDefined)(
        "first-place or superlative wording"
      ),
      Option.when(VerdictWords.findFirstIn(folded).isDefined)("rank or verdict wording"),
      Option.when(
        NumberScan.tokens(prepared).nonEmpty || NumberScan.uncheckableCount(prepared) > 0
      )("a number or number word"),
      Option.when(ClaimVerifier.hasForeignLetters(text, Nil))(
        "a non-Latin letter or an invisible format character"
      ),
      // Fix round 5, M1: on the normalised text (NFKC, confusables, format characters, case).
      Option.when(UntrustedText.looksLikeInstruction(text))("instruction-like text")
    ).flatten

  def passes(text: String): Boolean = reasons(text).isEmpty

/** The versioned claim templates (`collab-claim-templates.v1`). Every verified claim's text is
  * produced here from the bound evidence item alone: the value, the window, the rank and tie data
  * are read from the item, never from the model, and every template states exactly one fact.
  *
  *   - Names: a resolved researcher's display name; otherwise a name stored in the bundle for that
  *     ID (coauthor, ranking or path node) that passes [[TextScreen]]; otherwise the ID. Every name
  *     must also look like a name ([[NameShape]]: letters, spaces, `.`, `'`, `-`; 1 to 5 words; at
  *     most 80 characters), so stored text cannot open a new clause.
  *   - Stored identifiers (component and community IDs) are shown only when they are plain
  *     identifier tokens; otherwise the claim is withheld.
  *   - Semantic descriptions quote the cited excerpt as data, labelled descriptive and not
  *     verified, with every stable ID removed and every digit replaced by `#`; an excerpt flagged
  *     as instruction-like, or one that fails [[TextScreen]], is not quoted (the claim is
  *     withheld).
  *   - No template contains comparison, trend or verdict wording. Superlative and position words
  *     occur only in fixed metric names ("maximum team size", "shortest within the searched hops")
  *     and in the ranking template, whose ordinal is the item's `rank` and whose tie text is the
  *     item's `rankShared` and `rankTiedCount`.
  *
  * v2 (fix round 5):
  *   - M1: a quoted excerpt is labelled [[ExcerptLabel]] ("dataset excerpt (unverified)") and is
  *     never a verified claim (see [[TypedClaimVerifier]]); the instruction check runs on the
  *     normalised excerpt and on the quote ([[UntrustedText]]), whatever the item's flag says.
  *   - m3: a pair template (coauthorship, same or different component or community) names the
  *     two researchers in the cited item's own subject order, whichever member the claim binds, so
  *     "Ada and Ben" and "Ben and Ada" are one sentence.
  *   - M2: "same community" and "different communities" are stated only from a comparison item
  *     that carries `sameCommunity`, which the community agent writes only when both community IDs
  *     are stored.
  */
object ClaimTemplates:
  val Version: String = "collab-claim-templates.v2"

  /** The longest quoted excerpt, in code points. */
  val MaxQuoteChars: Int = 300

  /** The label every quoted excerpt starts with (fix round 5, M1). */
  val ExcerptLabel: String = ClaimStatus.DatasetExcerptUnverified.label

  private val IdShape = "^[A-Za-z0-9:_.\\-]{1,64}$".r
  private val StableIdToken =
    "\\b(?:res|work|edge|inst|topic|ven|run|evd|bnd|clm|mnt|chk):[0-9a-f]{32}\\b".r

  private def nameShaped(n: String): Boolean = UntrustedText.personNameShaped(n)

  /** The name shown for a researcher ID (see the object comment). */
  def nameOf(id: String, b: EvidenceBundleView): String =
    val resolved = b.resolved
      .filter(_.researcherId == id)
      .map(r => Text.clean(r.displayName, 100))
      .filter(n => nameShaped(n) && !UntrustedText.looksLikeInstruction(n))
    def stored: Seq[String] = b.all.flatMap { e =>
      val ranking =
        if e.kind == EvidenceKind.Ranking && e.subjects == Seq(id) then
          e.fact("displayName").collect { case FactValue.Txt(s) => s }.toSeq
        else Nil
      val coauthor =
        if e.fact("coauthorId").contains(FactValue.Txt(id)) then
          e.fact("coauthorName").collect { case FactValue.Txt(s) => s }.toSeq
        else Nil
      val node = (e.fact("nodeIds"), e.fact("nodeNames")) match
        case (Some(FactValue.Ids(ids)), Some(FactValue.Txt(ns))) =>
          val parts = ns.split(" -> ", -1).toSeq
          if parts.size == ids.size then ids.zip(parts).collect { case (`id`, n) => n } else Nil
        case _ => Nil
      ranking ++ coauthor ++ node
    }
    resolved.headOption
      .orElse(
        stored.map(Text.clean(_, 100)).find(n => nameShaped(n) && TextScreen.passes(n))
      )
      .getOrElse(id)

  /** `in 2016-2020`, or `in the baseline window 1000-2027`. */
  def windowPhrase(w: TimeWindow): String =
    val text = Fmt.window(w.startYear, w.endYear)
    if w == PlanParser.BaselineWindow then s"in the baseline window $text" else s"in $text"

  def ordinal(n: Long): String =
    val suffix =
      if (n % 100) >= 11 && (n % 100) <= 13 then "th"
      else
        n % 10 match
          case 1 => "st"
          case 2 => "nd"
          case 3 => "rd"
          case _ => "th"
    s"$n$suffix"

  private def count(f: FactValue): Option[Long] = f match
    case FactValue.Whole(v) => Some(v)
    case FactValue.Num(v) if v.isWhole && math.abs(v) < 1e15 => Some(v.toLong)
    case _ => None

  private def number(f: FactValue): Option[String] = f match
    case FactValue.Whole(v) => Some(v.toString)
    case FactValue.Num(v) if v.isNaN || v.isInfinite => None
    case FactValue.Num(v) if v.isWhole && math.abs(v) < 1e15 => Some(v.toLong.toString)
    case FactValue.Num(v) => Some(Fmt.decimal(v, 4))
    case _ => None

  private def flag(e: Evidence, f: String): Option[Boolean] =
    e.fact(f).collect { case FactValue.Flag(x) => x }

  private def txt(e: Evidence, f: String): Option[String] =
    e.fact(f).collect { case FactValue.Txt(x) => x }

  private val NotRenderable = "the stored value cannot be stated by the template"
  val CommunityUnknown: String =
    "community data is missing for a member of the pair, so no community comparison is stated"
  private val IdNotShown =
    "the stored identifier is not a plain identifier token, so it is not shown"

  private def storedId(e: Evidence, f: String): Either[String, String] =
    txt(e, f)
      .toRight(NotRenderable)
      .flatMap(s => if IdShape.matches(s) then Right(s) else Left(IdNotShown))

  /** The two members of a pair item in the item's own order, when `subject` is one of them (m3:
    * the sentence does not depend on which member the claim binds).
    */
  private def pair(e: Evidence, subject: String): Option[(String, String)] =
    e.subjects match
      case Seq(a, b) if a == subject || b == subject => Some(a -> b)
      case _ => None

  private def researcherBody(field: String, name: String, f: FactValue): Either[String, String] =
    def n = count(f).toRight(NotRenderable)
    def x = number(f).toRight(NotRenderable)
    field match
      case "publicationCount" =>
        n.map(v => s"$name has ${Fmt.plural(v, "publication", "publications")}")
      case "distinctCoauthorCount" =>
        n.map(v => s"$name has ${Fmt.plural(v, "distinct coauthor", "distinct coauthors")}")
      case "totalCoauthorOccurrences" =>
        n.map(v => s"$name has ${Fmt.plural(v, "coauthor occurrence", "coauthor occurrences")}")
      case "weightedDegree" => x.map(v => s"$name has a weighted degree of $v")
      case "coreness" => x.map(v => s"$name has a coreness of $v")
      case "participationCoefficient" =>
        x.map(v => s"$name has a participation coefficient (bridge measure) of $v")
      case "crossCommunityDegree" => x.map(v => s"$name has a cross-community degree of $v")
      case "distinctOtherCommunities" =>
        n.map(v =>
          s"$name has coauthors in ${Fmt.plural(v, "other community", "other communities")}"
        )
      case _ => Left(NotRenderable)

  /** The text of one deterministic claim: claim type `t`, `field` bound on item `e` for
    * `subject`. Left gives the reason the claim cannot be stated.
    */
  def render(
      t: ClaimType,
      e: Evidence,
      field: String,
      subject: String,
      b: EvidenceBundleView
  ): Either[String, String] =
    for
      win <- e.window.toRight(NotRenderable)
      f <- e.fact(field).toRight(NotRenderable)
      text <- body(t, e, field, subject, b, win, f)
    yield text

  private def body(
      t: ClaimType,
      e: Evidence,
      field: String,
      subject: String,
      b: EvidenceBundleView,
      win: TimeWindow,
      f: FactValue
  ): Either[String, String] =
    def name(id: String) = nameOf(id, b)
    t match
      case ClaimType.Metric =>
        researcherBody(field, name(subject), f).map(body => s"$body ${windowPhrase(win)}.")
      case ClaimType.Temporal =>
        researcherBody(field, name(subject), f).map(body =>
          s"${windowPhrase(win).capitalize}, $body."
        )
      case ClaimType.TeamSize =>
        val nm = name(subject)
        val wp = windowPhrase(win)
        field match
          case "maximumTeamSize" =>
            count(f)
              .toRight(NotRenderable)
              .map(v =>
                s"$nm has a maximum team size of ${Fmt.plural(v, "author", "authors")} on one paper $wp."
              )
          case "maximumCoauthorsOnOnePaper" =>
            count(f)
              .toRight(NotRenderable)
              .map(v =>
                s"$nm has a maximum of ${Fmt.plural(v, "coauthor", "coauthors")} on one paper $wp."
              )
          case "averageCoauthorsPerPaper" =>
            number(f)
              .toRight(NotRenderable)
              .map(v => s"$nm has an average of $v coauthors per paper $wp.")
          case "maximumTeamWorkCount" =>
            count(f)
              .toRight(NotRenderable)
              .map(v =>
                s"$nm has ${Fmt.plural(v, "paper", "papers")} with the maximum team size $wp."
              )
          case _ => Left(NotRenderable)
      case ClaimType.Coauthorship =>
        for
          ao <- pair(e, subject).toRight(NotRenderable)
          v <- count(f).toRight(NotRenderable)
        yield s"${name(ao._1)} and ${name(ao._2)} have ${Fmt
            .plural(v, "joint publication", "joint publications")} ${windowPhrase(win)}."
      case ClaimType.Path if e.kind == EvidenceKind.Path =>
        for
          v <- count(f).toRight(NotRenderable)
          from <- txt(e, "fromId").toRight(NotRenderable)
          to <- txt(e, "toId").toRight(NotRenderable)
          nodes <- e
            .fact("nodeIds")
            .collect { case FactValue.Ids(ids) => ids }
            .toRight(NotRenderable)
          _ <- if PathShape.wellFormed(e) then Right(()) else Left(NotRenderable)
        yield
          val notes = Seq(
            Option.when(flag(e, "shortestWithinSearch").contains(true))(
              "shortest within the searched hops"
            ),
            Option.when(flag(e, "exhaustive").contains(false))("the search was not exhaustive")
          ).flatten
          s"A coauthorship path of ${Fmt.plural(v, "hop", "hops")} links ${name(from)} to ${name(to)} ${windowPhrase(win)}: " +
            nodes.map(name).mkString(" -> ") +
            (if notes.isEmpty then "" else notes.mkString(" (", "; ", ")")) + "."
      case ClaimType.Path =>
        for
          hops <- e.fact("maxHopsSearched").flatMap(count).toRight(NotRenderable)
          found <- flag(e, "pathFound").toRight(NotRenderable)
          from <- txt(e, "fromId").toRight(NotRenderable)
          to <- txt(e, "toId").toRight(NotRenderable)
          _ <- if found then Left(NotRenderable) else Right(())
        yield
          val how =
            if flag(e, "exhaustive").contains(true) then
              "the search was exhaustive within that bound"
            else "the search stopped before it was exhaustive"
          s"No coauthorship path of at most ${Fmt.plural(hops, "hop", "hops")} between ${name(from)} and ${name(to)} was found ${windowPhrase(win)} ($how)."
      case ClaimType.Component | ClaimType.Community =>
        val component = t == ClaimType.Component
        val group = if component then "connected component" else "community"
        field match
          case "componentId" | "communityId" =>
            storedId(e, field).map(id => s"${name(subject)} is in $group $id ${windowPhrase(win)}.")
          case "componentSize" =>
            count(f)
              .toRight(NotRenderable)
              .map(v =>
                s"${name(subject)}'s connected component has ${Fmt.plural(v, "member", "members")} ${windowPhrase(win)}."
              )
          case "communitySize" =>
            for
              id <- storedId(e, "communityId")
              v <- count(f).toRight(NotRenderable)
            yield s"Community $id has ${Fmt.plural(v, "member", "members")} ${windowPhrase(win)}."
          case "sameComponent" | "sameCommunity" =>
            for
              ao <- pair(e, subject).toRight(NotRenderable)
              same <- f match
                case FactValue.Flag(x) => Right(x)
                case _ => Left(NotRenderable)
              // M2: a community comparison is stated only when both community IDs were stored
              // (the agent writes the flag only then and marks it with `bothCommunitiesKnown`).
              _ <-
                if component || flag(e, "bothCommunitiesKnown").contains(true) then Right(())
                else Left(CommunityUnknown)
            yield
              val where =
                if same then s"the same $group"
                else if component then "different connected components"
                else "different communities"
              s"${name(ao._1)} and ${name(ao._2)} are in $where ${windowPhrase(win)}."
          case _ => Left(NotRenderable)
      case ClaimType.Ranking =>
        for
          rank <- count(f).filter(_ >= 1).toRight(NotRenderable)
          metric <- txt(e, "metric").flatMap(RankingMetric.fromWire).toRight(NotRenderable)
          shared <- flag(e, "rankShared").toRight(NotRenderable)
          tied <- e.fact("rankTiedCount").flatMap(count).toRight(NotRenderable)
          value <- e.fact("value").flatMap(number).toRight(NotRenderable)
        yield
          val tie =
            if !shared then "unique"
            else if tied > 1 then
              s"tied with at least ${Fmt.plural(tied - 1, "other returned researcher", "other returned researchers")}"
            else "possibly tied with researchers beyond the returned list"
          s"${name(subject)} ranks ${ordinal(rank)} by ${metric.wire.replace('-', ' ')} among the returned researchers ${windowPhrase(win)} ($tie; value $value)."
      case _ => Left(NotRenderable)

  /** The quoted form of an excerpt: stable IDs removed, digits replaced by `#`, neutralised and
    * cut to [[MaxQuoteChars]].
    */
  def quote(excerpt: String): String =
    val noIds = StableIdToken.replaceAllIn(NumberScan.foldDigits(excerpt), "[id]")
    val noDigits = noIds.replaceAll("[0-9]+", "#").replace('"', '\'')
    Text.truncateCodePoints(EvidenceRenderer.neutral(noDigits, 4000), MaxQuoteChars)

  val InstructionLike: String = "the excerpt holds instruction-like text, so it is not quoted"

  /** The text of a quoted dataset excerpt on item `e`, or why it cannot be quoted. The text is
    * shown only as a [[ClaimStatus.DatasetExcerptUnverified]] claim, never as a verified one.
    * v2: the instruction check runs on the normalised excerpt and on the quote, not only through
    * the item's `instructionLikeText` flag.
    */
  def semantic(e: Evidence): Either[String, String] =
    if e.cls != EvidenceClass.Semantic then Left("a semantic description cites a semantic item")
    else if flag(e, "excerptOverCap").contains(true) then Left(SemanticContextAgent.ExcerptTooLarge)
    else if flag(e, "instructionLikeText").contains(true) then Left(InstructionLike)
    else
      e.excerpt.filterNot(Text.isBlank).toRight("the semantic item has no excerpt").flatMap { x =>
        val q = quote(x)
        if UntrustedText.looksLikeInstruction(x) || UntrustedText.looksLikeInstruction(q) then
          Left(InstructionLike)
        else
          TextScreen.reasons(q) match
            case Seq() =>
              val docType = txt(e, "documentType").filter(IdShape.matches).getOrElse("semantic")
              Right(
                s"$ExcerptLabel, quoted as data and not as a fact (numbers and IDs removed), from a $docType document: \"$q\""
              )
            case rs => Left(s"the excerpt is not quoted: it holds ${rs.mkString(", ")}")
      }

/** Gap 23: the shape check on a [[EvidenceKind.Path]] item. A path is well formed only when its
  * `nodeIds` list
  *   - starts at `fromId` and ends at `toId` (so it runs from fromId to toId, in that order, and
  *     the endpoints are the first and last nodes, never in the middle);
  *   - has exactly `pathLength + 1` nodes;
  *   - visits no node twice;
  *   - has distinct endpoints and `pathLength >= 1`.
  * A missing or mistyped `fromId`, `toId`, `pathLength` or `nodeIds` is not well formed.
  */
object PathShape:
  def wellFormed(e: Evidence): Boolean =
    val parts =
      for
        from <- e.fact("fromId").collect { case FactValue.Txt(x) => x }
        to <- e.fact("toId").collect { case FactValue.Txt(x) => x }
        length <- e.fact("pathLength").collect { case FactValue.Whole(x) => x }
        nodes <- e.fact("nodeIds").collect { case FactValue.Ids(ids) => ids }
      yield (from, to, length, nodes)
    parts.exists { (from, to, length, nodes) =>
      length >= 1 && from != to && nodes.size.toLong == length + 1 &&
      nodes.headOption.contains(from) && nodes.lastOption.contains(to) &&
      nodes.distinct.size == nodes.size
    }

/** ClaimVerificationAgent, `collab-verifier.v8` (Phase 9 fix round 4, option (a)). Deterministic;
  * no model is consulted, and no model text is read: the model's output is typed
  * ([[TypedDraftParser]]) and the claim's text is generated from the bound evidence
  * ([[ClaimTemplates]]).
  *
  * Rules, for every typed claim:
  *   1. Shape: an allowed claim type, exactly one cited handle, exactly one value (none for a
  *      semantic description). The parser enforces the same; the verifier checks again.
  *   2. Citation: the handle exists in the bundle; a semantic description cites a semantic item,
  *      every other type a deterministic item.
  *   3. Field: the value's field is one the claim type may bind, on an evidence kind that carries
  *      it ([[TypedClaims.Fields]]).
  *   4. Subject: the value's subject is the item's subject (metric, bridge, ranking, community
  *      items), a member of the item's pair (coauthorship, comparison items) or an endpoint of the
  *      path (path and path-search items).
  *   5. Window: the value's window equals the item's window.
  *   6. Value: the value equals the item's stored value (numbers exactly or at two decimals); a
  *      different value is CONFLICTING.
  *   7. Template: the claim's text is the template's rendering of the item; a claim the template
  *      cannot state (an unshown stored identifier, a flagged or screened excerpt) is UNSUPPORTED.
  *   8. Path shape (gap 23): a claim citing a path item needs a well-formed path
  *      ([[PathShape.wellFormed]]); otherwise it is UNSUPPORTED.
  *
  * Status: a conflict gives CONFLICTING, any other failed rule UNSUPPORTED, all rules passing
  * VERIFIED. A withheld claim's text is a fixed sentence naming its type, never a rendering.
  * Ranking claims come only from one ranking item each, so two rankings can only ever give two
  * separate claims (minor 1).
  *
  * `collab-verifier.v9` (fix round 5):
  *   - M1: a semantic-description claim is never VERIFIED. Dataset excerpts are untrusted data;
  *     a quotable excerpt becomes a [[ClaimStatus.DatasetExcerptUnverified]] claim (core status
  *     UNSUPPORTED, confidence 0, `datasetExcerpt = true`) that the answer shows only inside the
  *     untrusted data fence; an excerpt that cannot be quoted is withheld (UNSUPPORTED).
  *   - M1: the instruction check runs on the normalised excerpt ([[UntrustedText]]).
  *   - M2: a "same community" or "different communities" claim needs a comparison item on which
  *     both community IDs were stored.
  *   - m3: a fact stated twice is shown once. Two shown claims state the same fact when they have
  *     the same type, field, window and stored value and the same subjects, in any order for a
  *     pair or path (so "Ada and Ben" and "Ben and Ada" are one fact); the later one is merged
  *     into the first, which then cites the evidence of both.
  */
object TypedClaimVerifier:
  /** The fixed reason on every shown dataset excerpt. */
  val ExcerptReason: String =
    "dataset excerpts are untrusted data and are never verified facts; quoted as data only"
  val ShapeReason: String =
    "a claim cites exactly one evidence item and binds exactly one value (a semantic description binds none)"
  val TypeReason: String = "the claim type is not offered by collab-answer-draft.v3"
  val CitationReason: String = "the cited handle is not in the bundle"
  val ClassReason: String =
    "a semantic description cites a semantic item, every other claim a deterministic item"
  val FieldReason: String = "the field cannot be bound by this claim type"
  val KindReason: String = "the cited evidence kind does not carry this field for this claim type"
  val SubjectReason: String = "the value's subject is not the subject of the cited item"
  val WindowReason: String = "the value's window is not the window of the cited item"
  val MissingFactReason: String = "the cited item does not state this field"
  val ConflictReason: String = "the claimed value differs from the stored value"
  val PathShapeReason: String =
    "the cited path is malformed: its nodes must run from fromId to toId, without repeats, " +
      "with pathLength + 1 nodes"

  def withheldText(t: ClaimType): String =
    s"Withheld ${t.wire} claim: it did not pass verification."

  def verify(claims: Seq[TypedClaim], b: EvidenceBundleView): Seq[VerifiedClaim] =
    dedupe(claims.map(c => c -> one(c, b)), b)

  /** The key of the fact a shown claim states (m3), or `None` for a withheld claim. */
  private def factKey(c: TypedClaim, v: VerifiedClaim, b: EvidenceBundleView): Option[Any] =
    if v.withheld then None
    else if v.datasetExcerpt then Some(("excerpt", v.claim.text))
    else
      for
        e <- c.handles.headOption.flatMap(b.handles.get)
        x <- c.values.headOption
        stored <- e.fact(x.field)
      yield e.kind match
        case EvidenceKind.Coauthorship | EvidenceKind.Comparison =>
          (c.claimType, x.field, e.subjects.toSet, e.window, stored)
        case EvidenceKind.Path | EvidenceKind.PathSearch =>
          (
            c.claimType,
            x.field,
            Seq("fromId", "toId").flatMap(f => e.fact(f).toSeq).toSet,
            e.window,
            stored
          )
        // Every other template states one subject's fact; equal texts are the same fact.
        case _ => (c.claimType, v.claim.text)

  private def dedupe(
      verified: Seq[(TypedClaim, VerifiedClaim)],
      b: EvidenceBundleView
  ): Seq[VerifiedClaim] =
    val out = collection.mutable.ArrayBuffer.empty[VerifiedClaim]
    val firstOf = collection.mutable.Map.empty[Any, Int]
    verified.foreach { (c, v) =>
      factKey(c, v, b) match
        case Some(k) if firstOf.contains(k) =>
          val i = firstOf(k)
          val first = out(i)
          val ids = (first.claim.evidenceIds ++ v.claim.evidenceIds).distinct
          if ids != first.claim.evidenceIds then
            AnswerClaim
              .create(first.claim.text, ids, first.status, first.claim.confidence, None)
              .foreach(merged => out(i) = first.copy(claim = merged))
        case Some(k) =>
          firstOf(k) = out.size
          out += v
        case None => out += v
    }
    out.toSeq

  private def sameNumber(a: Double, b: Double): Boolean =
    a == b || math.abs(a - b) < 1e-9 || Fmt.decimal(a, 2) == Fmt.decimal(b, 2)

  /** Whether a stored fact equals a claimed value (rule 6). */
  def matches(f: FactValue, v: ujson.Value): Boolean = (f, v) match
    case (FactValue.Whole(x), ujson.Num(y)) => y.isWhole && x.toDouble == y
    case (FactValue.Num(x), ujson.Num(y)) => !x.isNaN && sameNumber(x, y)
    case (FactValue.Txt(x), ujson.Str(y)) => x == y
    case (FactValue.Flag(x), ujson.Bool(y)) => x == y
    case _ => false

  private def subjectOk(e: Evidence, subject: String): Boolean =
    e.kind match
      case EvidenceKind.Coauthorship | EvidenceKind.Comparison =>
        e.subjects.size == 2 && e.subjects.contains(subject)
      case EvidenceKind.Path | EvidenceKind.PathSearch =>
        Seq("fromId", "toId").exists(f => e.fact(f).contains(FactValue.Txt(subject)))
      case _ => e.subjects == Seq(subject)

  private def one(c: TypedClaim, b: EvidenceBundleView): VerifiedClaim =
    val reasons = collection.mutable.ListBuffer.empty[String]
    var conflict = false
    val semantic = c.claimType == ClaimType.SemanticDescription
    val item = c.handles.headOption.flatMap(b.handles.get)
    if !TypedClaims.Allowed.contains(c.claimType) then reasons += TypeReason
    if c.handles.size != 1 || c.values.size != (if semantic then 0 else 1) then
      reasons += ShapeReason
    if c.handles.nonEmpty && item.isEmpty then reasons += CitationReason
    item.foreach { e =>
      if semantic != (e.cls == EvidenceClass.Semantic) then reasons += ClassReason
    }
    val rendered: Option[String] =
      if reasons.nonEmpty then None
      else if semantic then
        ClaimTemplates.semantic(item.get) match
          case Right(t) => Some(t)
          case Left(r) => reasons += r; None
      else
        val e = item.get
        val v = c.values.head
        TypedClaims.Fields(c.claimType).get(v.field) match
          case None => reasons += FieldReason
          case Some(kinds) if !kinds(e.kind) => reasons += KindReason
          case Some(_) =>
            // Gap 23: a path item is used only when its node list is a well-formed path.
            if e.kind == EvidenceKind.Path && !PathShape.wellFormed(e) then
              reasons += PathShapeReason
            if !subjectOk(e, v.subject) then reasons += SubjectReason
            if !e.window.contains(v.window) then reasons += WindowReason
            e.fact(v.field) match
              case None => reasons += MissingFactReason
              case Some(f) if !matches(f, v.value) => conflict = true
              case Some(_) => ()
        if reasons.nonEmpty || conflict then None
        else
          ClaimTemplates.render(c.claimType, e, v.field, v.subject, b) match
            case Right(t) => Some(t)
            case Left(r) => reasons += r; None
    // M1 (v9): a quotable excerpt is shown as a dataset excerpt, never as a verified claim.
    val excerpt = semantic && reasons.isEmpty && rendered.isDefined
    val status =
      if conflict && reasons.isEmpty then VerificationStatus.Conflicting
      else if excerpt then VerificationStatus.Unsupported
      else if reasons.nonEmpty || rendered.isEmpty then VerificationStatus.Unsupported
      else VerificationStatus.Verified
    val all =
      if excerpt then Seq(ExcerptReason)
      else (if conflict then Seq(ConflictReason) else Nil) ++ reasons.toSeq.distinct
    val evidenceIds: Seq[EvidenceId] = item.map(_.evidenceId).toSeq
    val minIdentity = b.resolved
      .filter(r => item.exists(_.subjects.contains(r.researcherId)))
      .map(_.confidence)
      .minOption
      .getOrElse(1.0)
    val confidence =
      if status != VerificationStatus.Verified then 0.0
      else minIdentity
    val text =
      rendered
        .filter(_ => status == VerificationStatus.Verified || excerpt)
        .getOrElse(withheldText(c.claimType))
    val draft = DraftClaim(c.claimType, text, c.handles, c.values, None)
    AnswerClaim.create(text, evidenceIds, status, confidence, None) match
      case Right(claim) => VerifiedClaim(draft, claim, all, datasetExcerpt = excerpt)
      case Left(errs) =>
        val fallback = AnswerClaim
          .create(withheldText(c.claimType), Nil, VerificationStatus.Unsupported, 0.0, None)
          .fold(e => throw IllegalStateException(e.toString), identity)
        VerifiedClaim(
          draft.copy(text = withheldText(c.claimType)),
          fallback,
          all :+ s"claim contract: ${errs.size} error(s)"
        )
