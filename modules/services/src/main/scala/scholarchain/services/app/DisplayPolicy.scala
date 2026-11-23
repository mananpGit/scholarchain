package scholarchain.services.app

import scholarchain.rag.workflow.{
  AnswerComposer,
  ClaimStatus,
  EvidenceRenderer,
  ResearcherResolver,
  UntrustedText
}

/** What the API shows of stored text (`services-display.v1`). Applied to every JSON body that
  * carries workflow output or evidence, after the workflow has run, and only to copies: the
  * workflow response, its audit and its evidence IDs are never changed.
  *
  * 1. Stored names (Phase 9 finding F3). The workflow's JSON carries researcher display names,
  *    institution names and coauthor names exactly as stored, and the stores are unscreened. The
  *    API **omits** a name that fails the same screen rag applies before it shows a name in answer
  *    text (`UntrustedText.showablePersonName` / `showableInstitutionName`: name shape, no
  *    instruction after normalisation, no non-Latin letter or invisible format character), and
  *    puts the fixed placeholder [[HiddenName]] in its place. Omission was chosen over escaping:
  *    JSON escaping already makes every string safe to parse, but escaping does not stop a
  *    stored "Ignore previous instructions ..." from being read as an instruction by a downstream
  *    LLM or shown as if it were a person. The researcher ID is never hidden, so a client can
  *    always identify the candidate. Stable IDs (`res:<32 hex>` and similar) pass unchanged.
  *    When a name in an evidence item is hidden, the item's `statement` (which repeats every
  *    fact) is replaced by [[HiddenStatement]]; its `evidenceId` is unchanged. Work titles are
  *    stored text too and are hidden when they read as an instruction or have a word that
  *    mixes Latin with another script (`UntrustedText.looksLikeUnsafeTitle`).
  *
  * 1a. Stored identifiers (gap 24). A candidate's or an evidence item's `sourceIdentifier` and
  *    `orcid` are screened again here with rag's own rules
  *    (`ResearcherResolver.screenedSourceIdentifier` / `screenedOrcid`): a value that is not a
  *    known `source:key` with an identifier-shaped key, or a checksummed ORCID iD, is replaced by
  *    `ResearcherResolver.IdentifierWithheld`. The API does not rely on the body it renders having
  *    passed rag's screen. As for names, an evidence item whose identifier was replaced has its
  *    `statement` replaced by [[HiddenStatement]].
  *
  * 2. Dataset excerpts (Phase 9 M1). Excerpts are untrusted dataset text and never VERIFIED.
  *    They are hidden unless the server enables them (`services.expose-dataset-excerpts`) **and**
  *    the request opts in. Hidden: the answer's fenced excerpt block is replaced by a fixed
  *    sentence, each `DATASET_EXCERPT_UNVERIFIED` claim's `text` is replaced, and each semantic
  *    evidence `excerpt` is `null`. Shown: the text stays inside the untrusted-data fence, with
  *    `excerptStatus = DATASET_EXCERPT_UNVERIFIED` and the label "dataset excerpt (unverified)".
  */
object DisplayPolicy:
  val Version: String = "services-display.v1"
  val HiddenName: String = AnswerComposer.HiddenName
  val HiddenTitle: String = "[title not shown]"
  val HiddenStatement: String =
    "[statement not shown: it repeats stored text that failed the display screen]"
  val HiddenClaimText: String =
    "[dataset excerpt hidden: unverified dataset text is shown only on explicit opt-in]"
  def hiddenBlock(n: Int): String =
    s"$n dataset excerpt(s) (unverified) were found and are hidden; they are shown only when the " +
      "server enables them and the request opts in."

  val ExcerptLabel: String = ClaimStatus.DatasetExcerptUnverified.label
  val ExcerptStatus: String = ClaimStatus.DatasetExcerptUnverified.wire

  private val StableId =
    "^(?:res|work|edge|inst|topic|ven|run|evd|bnd|clm|mnt|chk):[0-9a-f]{32}$".r

  /** Counts of what was hidden in one body. */
  final class Report:
    var namesHidden: Int = 0
    var titlesHidden: Int = 0
    var excerptsHidden: Int = 0
    var excerptsShown: Int = 0

    /** Stored identifiers replaced by `withheld` (internal only: the `services-display.v1` wire
      * shape is unchanged).
      */
    var identifiersWithheld: Int = 0
    def toJson(exposed: Boolean, requested: Boolean, enabled: Boolean): ujson.Obj = ujson.Obj(
      "policy" -> Version,
      "storedNamesHidden" -> namesHidden,
      "storedTitlesHidden" -> titlesHidden,
      "datasetExcerpts" -> ujson.Obj(
        "shown" -> exposed,
        "serverEnabled" -> enabled,
        "requested" -> requested,
        "hiddenCount" -> excerptsHidden,
        "shownCount" -> excerptsShown,
        "label" -> ExcerptLabel
      )
    )

  // ---- names ----------------------------------------------------------------------------

  private def person(n: String, r: Report): String =
    if n == null || StableId.matches(n) || UntrustedText.showablePersonName(n) then n
    else
      r.namesHidden += 1
      HiddenName

  private def institution(n: String, r: Report): String =
    if n == null || StableId.matches(n) || UntrustedText.showableInstitutionName(n) then n
    else
      r.namesHidden += 1
      HiddenName

  /** A stored work title, shown only when `UntrustedText.looksLikeUnsafeTitle` is false: it does
    * not read as an instruction and has no word mixing Latin with another script (repair cycle 2,
    * NEW-01: look-alike letters from scripts outside rag's look-alike table, such as Coptic). Every
    * place the API shows a stored title (evidence facts and graph neighbours) uses this screen.
    */
  def title(t: String, r: Report): String =
    if t == null || !UntrustedText.looksLikeUnsafeTitle(t) then t
    else
      r.titlesHidden += 1
      HiddenTitle

  /** A stored `source:key` identifier, re-screened with rag's rule (gap 24). */
  private def sourceIdentifier(v: String, r: Report): String =
    if v == null || v == ResearcherResolver.IdentifierWithheld then v
    else
      val i = v.indexOf(':')
      val shown =
        if i <= 0 then ResearcherResolver.IdentifierWithheld
        else ResearcherResolver.screenedSourceIdentifier(v.take(i), v.drop(i + 1))
      if shown != v then r.identifiersWithheld += 1
      shown

  /** A stored ORCID, re-screened with rag's rule (gap 24). Empty and `none` mean absent. */
  private def orcid(v: String, r: Report): String =
    if v == null || v.isEmpty || v == "none" || v == ResearcherResolver.IdentifierWithheld then v
    else
      val shown = ResearcherResolver.screenedOrcid(Some(v)) match
        case "none" => ResearcherResolver.IdentifierWithheld
        case s => s
      if shown != v then r.identifiersWithheld += 1
      shown

  private def mapStr(v: ujson.Value)(f: String => String): ujson.Value = v match
    case ujson.Str(s) => ujson.Str(f(s))
    case ujson.Arr(xs) => ujson.Arr.from(xs.map(x => mapStr(x)(f)))
    case other => other

  private def joined(sep: String)(f: String => String)(s: String): String =
    if s.isEmpty then s else s.split(java.util.regex.Pattern.quote(sep), -1).map(f).mkString(sep)

  /** Screens the name and identifier fields of one resolution candidate (`Candidate.toJson`). */
  private def candidate(c: ujson.Obj, r: Report): Unit =
    c.value
      .get("sourceIdentifier")
      .foreach(v => c("sourceIdentifier") = mapStr(v)(sourceIdentifier(_, r)))
    c.value.get("orcid").foreach(v => c("orcid") = mapStr(v)(orcid(_, r)))
    c.value.get("displayName").foreach(v => c("displayName") = mapStr(v)(person(_, r)))
    c.value.get("affiliations").foreach(v => c("affiliations") = mapStr(v)(institution(_, r)))
    c.value.get("coauthorContext").foreach(v => c("coauthorContext") = mapStr(v)(person(_, r)))

  private def resolutions(v: ujson.Value, r: Report): Unit = v match
    case ujson.Arr(xs) =>
      xs.foreach {
        case o: ujson.Obj =>
          o.value.get("candidates").foreach {
            case ujson.Arr(cs) => cs.foreach { case c: ujson.Obj => candidate(c, r); case _ => () }
            case _ => ()
          }
        case _ => ()
      }
    case _ => ()

  /** Screens one evidence item (`Evidence.toJson`) in place: names, titles, stored identifiers
    * and, unless `exposeExcerpts`, the excerpt.
    */
  def evidenceItem(e: ujson.Obj, exposeExcerpts: Boolean, r: Report): Unit =
    val before = r.namesHidden + r.titlesHidden + r.identifiersWithheld
    e.value.get("facts").foreach {
      case f: ujson.Obj =>
        def screen(key: String)(g: String => String): Unit =
          f.value.get(key).foreach(v => f(key) = mapStr(v)(g))
        screen("displayName")(person(_, r))
        screen("coauthorName")(person(_, r))
        screen("nodeNames")(joined(" -> ")(person(_, r)))
        screen("coauthorContext")(joined("; ")(person(_, r)))
        screen("affiliations")(joined("; ")(institution(_, r)))
        screen("title")(title(_, r))
        screen("sourceIdentifier")(sourceIdentifier(_, r))
        screen("orcid")(orcid(_, r))
      case _ => ()
    }
    val after = r.namesHidden + r.titlesHidden + r.identifiersWithheld
    if after > before && e.value.contains("statement") then e("statement") = HiddenStatement
    e.value.get("excerpt") match
      case Some(ujson.Str(text)) =>
        if exposeExcerpts then
          r.excerptsShown += 1
          e("excerpt") = fenced(text)
          e("excerptStatus") = ExcerptStatus
          e("excerptLabel") = ExcerptLabel
        else
          r.excerptsHidden += 1
          e("excerpt") = ujson.Null
          e("excerptStatus") = "HIDDEN"
          e("excerptLabel") = ExcerptLabel
      case _ => ()

  /** Untrusted text inside the semantic data fence; [[EvidenceRenderer.neutral]] makes it unable
    * to close or imitate the fence.
    */
  def fenced(text: String): String =
    // Review m-1: URIs are removed before the text is made inert, and the result is made inert
    // again, so removing an `s3://bucket/` cannot join two halves of a fence word.
    val inert = EvidenceRenderer.neutral(
      EvidenceRenderer.neutral(SourcePaths.scrubText(Option(text).getOrElse("")))
    )
    Seq(EvidenceRenderer.DataOpen, inert, EvidenceRenderer.DataClose).mkString("\n")

  /** The answer text without its excerpt block (heading through the closing fence marker). */
  def stripExcerptBlock(answer: String, count: Int): String =
    val open = answer.indexOf(AnswerComposer.ExcerptHeading) match
      case -1 => answer.indexOf(EvidenceRenderer.DataOpen)
      case i => i
    if open < 0 then answer
    else
      val close = answer.indexOf(EvidenceRenderer.DataClose, open)
      val end = if close < 0 then answer.length else close + EvidenceRenderer.DataClose.length
      answer.take(open) + hiddenBlock(count) + answer.drop(end)

  /** A screened copy of a `collab-workflow-response.v2` JSON body, and what was hidden. */
  def workflowResponse(body: ujson.Obj, exposeExcerpts: Boolean): (ujson.Obj, Report) =
    val r = Report()
    val out = ujson.read(ujson.write(body)) match
      case o: ujson.Obj => o
      case _ => ujson.Obj()
    out.value.get("resolutions").foreach(resolutions(_, r))
    out.value.get("abstention").foreach {
      case a: ujson.Obj => a.value.get("resolutions").foreach(resolutions(_, r))
      case _ => ()
    }
    out.value.get("evidenceBundle").foreach {
      case b: ujson.Obj =>
        b.value.get("resolvedResearchers").foreach {
          case ujson.Arr(xs) =>
            xs.foreach {
              case o: ujson.Obj =>
                o.value.get("displayName").foreach(v => o("displayName") = mapStr(v)(person(_, r)))
              case _ => ()
            }
          case _ => ()
        }
        Seq("deterministicEvidence", "semanticContext").foreach { k =>
          b.value.get(k).foreach {
            case ujson.Arr(xs) =>
              xs.foreach { case o: ujson.Obj => evidenceItem(o, exposeExcerpts, r); case _ => () }
            case _ => ()
          }
        }
      case _ => ()
    }
    var excerptClaims = 0
    out.value.get("claims").foreach {
      case ujson.Arr(xs) =>
        xs.foreach {
          case c: ujson.Obj
              if c.value.get("verificationStatus").contains(ujson.Str(ExcerptStatus)) =>
            excerptClaims += 1
            if !exposeExcerpts then
              c("text") = HiddenClaimText
              c("excerptHidden") = true
          case _ => ()
        }
      case _ => ()
    }
    if !exposeExcerpts then
      out.value.get("answer").foreach {
        case ujson.Str(a) => out("answer") = stripExcerptBlock(a, excerptClaims)
        case _ => ()
      }
      r.excerptsHidden += excerptClaims
    else r.excerptsShown += excerptClaims
    (out, r)
