package scholarchain.rag.workflow

import scholarchain.core.ids.{EvidenceId, Normalization}
import scholarchain.core.model.{AnswerClaim, TimeWindow, VerificationStatus}
import scholarchain.rag.text.{Fmt, Text}

import java.text.Normalizer
import java.util.Locale
import scala.util.matching.Regex

/** The verdict on one drafted claim. `claim` is the core [[AnswerClaim]] (ID, cited evidence IDs,
  * status, confidence); `reasons` explains every failed check. Reasons name only field paths,
  * evidence kinds and bundle-known names, never text the model wrote.
  *
  * Fix round 5, M1 (`collab-workflow-response.v2`): `datasetExcerpt` marks a quoted dataset
  * excerpt. Dataset text is untrusted data, so such a claim is never VERIFIED: its core status is
  * UNSUPPORTED with confidence 0, and the response shows it under its own status
  * [[ClaimStatus.DatasetExcerptUnverified]] (`DATASET_EXCERPT_UNVERIFIED`, label "dataset excerpt
  * (unverified)"), inside the untrusted data fence of the answer. It is not counted as withheld.
  */
final case class VerifiedClaim(
    draft: DraftClaim,
    claim: AnswerClaim,
    reasons: Seq[String],
    datasetExcerpt: Boolean = false
):
  require(
    !datasetExcerpt || claim.verificationStatus != VerificationStatus.Verified,
    "a dataset excerpt is never VERIFIED"
  )

  def status: VerificationStatus = claim.verificationStatus

  /** The status shown in the response (v2). */
  def responseStatus: ClaimStatus =
    if datasetExcerpt then ClaimStatus.DatasetExcerptUnverified else ClaimStatus.of(status)

  /** Not verified and not a shown dataset excerpt: counted as withheld, never shown. */
  def withheld: Boolean = !datasetExcerpt && status != VerificationStatus.Verified

  def toJson: ujson.Obj = ujson.Obj(
    "claimId" -> claim.claimId.value,
    "type" -> draft.claimType.wire,
    "text" -> claim.text,
    "evidenceIds" -> ujson.Arr.from(claim.evidenceIds.map(e => ujson.Str(e.value))),
    "verificationStatus" -> responseStatus.wire,
    "statusLabel" -> responseStatus.label,
    "confidence" -> claim.confidence,
    "uncertainty" -> claim.uncertainty.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "reasons" -> ujson.Arr.from(reasons.map(ujson.Str(_)))
  )

/** The claim statuses of `collab-workflow-response.v2`: the four core verification statuses and
  * the response-only status for quoted dataset excerpts (fix round 5, M1).
  */
enum ClaimStatus(val wire: String, val label: String):
  case Verified extends ClaimStatus("VERIFIED", "verified")
  case PartiallySupported
      extends ClaimStatus("PARTIALLY_SUPPORTED", "withheld (partially supported)")
  case Unsupported extends ClaimStatus("UNSUPPORTED", "withheld (unsupported)")
  case Conflicting extends ClaimStatus("CONFLICTING", "withheld (conflicting)")
  case DatasetExcerptUnverified
      extends ClaimStatus("DATASET_EXCERPT_UNVERIFIED", "dataset excerpt (unverified)")

object ClaimStatus:
  def of(s: VerificationStatus): ClaimStatus = s match
    case VerificationStatus.Verified => Verified
    case VerificationStatus.PartiallySupported => PartiallySupported
    case VerificationStatus.Unsupported => Unsupported
    case VerificationStatus.Conflicting => Conflicting

  /** Claim count per response status, every status present (zero included). */
  def counts(claims: Seq[VerifiedClaim]): Seq[(String, Int)] =
    values.toSeq.map(s => s.wire -> claims.count(_.responseStatus == s))

/** Outcome of one check. */
private enum Check:
  case Ok
  case Missing(reason: String)
  case Conflict(reason: String)

/** The numbers a text states. `cardinals` and `ordinals` are values; `uncheckable` counts number
  * words that name no exact value ("hundreds", "dozens", "thousand").
  */
final case class StatedNumbers(cardinals: Seq[Double], ordinals: Seq[Double], uncheckable: Int):
  def all: Seq[Double] = cardinals ++ ordinals

/** Number extraction for rule 3. Digits of any script (full-width, Arabic-Indic, ...) are folded to
  * ASCII first; IDs are removed. Recognised:
  *   - numerals (`7`, `1.33`, and thousands-grouped `1,234` or `12,345,678` as one number; a
  *     comma followed by a space, as in `1, 234`, separates two numbers);
  *   - ordinal numerals (`1st`, `2nd`, `12th`) and ordinal words (`first` to `twentieth`);
  *   - cardinal words `one` to `twenty`, tens `thirty` to `ninety`, hyphenated compounds
  *     (`twenty-one`), `a single` (1) and `dozen` (12);
  *   - approximate number words that cannot be checked (`hundred(s)`, `thousand(s)`,
  *     `million(s)`, `billion(s)`, `dozens`, `scores`, `hundredth`, `thousandth`).
  */
object NumberScan:
  private val IdToken =
    "\\b(?:res|work|edge|inst|topic|ven|run|evd|bnd|clm|mnt|chk):[0-9a-f]{32}\\b".r
  // Gap 22: a thousands-grouped numeral ("1,234", "12,345,678": one to three digits, then groups
  // of exactly three digits each after a comma with no space) is one number. The grouped form is
  // tried first; "1, 234" (a space after the comma) and "1,2345" (a group not of three digits)
  // are not grouped and stay separate numbers.
  private val Numeral =
    ("(?<![A-Za-z0-9_.:])((?:[0-9]{1,3}(?:,[0-9]{3})+(?![0-9])|[0-9]+)(?:\\.[0-9]+)?)" +
      "(?![A-Za-z0-9_]|\\.[0-9])").r
  private val OrdinalNumeral = "(?<![A-Za-z0-9_.:])([0-9]+)(?:st|nd|rd|th)\\b".r
  private val Word = "[a-z]+(?:-[a-z]+)*".r

  private val Units: Map[String, Int] =
    Seq(
      "one",
      "two",
      "three",
      "four",
      "five",
      "six",
      "seven",
      "eight",
      "nine",
      "ten",
      "eleven",
      "twelve",
      "thirteen",
      "fourteen",
      "fifteen",
      "sixteen",
      "seventeen",
      "eighteen",
      "nineteen",
      "twenty"
    ).zipWithIndex.map((w, i) => w -> (i + 1)).toMap
  private val Tens: Map[String, Int] =
    Seq("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety").zipWithIndex
      .map((w, i) => w -> (i + 2) * 10)
      .toMap
  private val Ordinals: Map[String, Int] =
    Seq(
      "first",
      "second",
      "third",
      "fourth",
      "fifth",
      "sixth",
      "seventh",
      "eighth",
      "ninth",
      "tenth",
      "eleventh",
      "twelfth",
      "thirteenth",
      "fourteenth",
      "fifteenth",
      "sixteenth",
      "seventeenth",
      "eighteenth",
      "nineteenth",
      "twentieth"
    ).zipWithIndex
      .map((w, i) => w -> (i + 1))
      .toMap
  private val Uncheckable: Set[String] = Set(
    "hundred",
    "hundreds",
    "thousand",
    "thousands",
    "million",
    "millions",
    "billion",
    "billions",
    "dozens",
    "scores",
    "hundredth",
    "thousandth"
  )

  /** NFKC, then every decimal digit of any script to its ASCII digit. */
  def foldDigits(s: String): String =
    val n = Normalizer.normalize(s, Normalizer.Form.NFKC)
    n.map(c => if Character.isDigit(c) then ('0' + Character.digit(c, 10)).toChar else c)

  /** The text every position refers to: digits folded, lower-cased, and each ID blanked out with
    * spaces of the same length (so positions are stable and IDs never read as numbers).
    */
  def prepare(text: String): String =
    val lower = foldDigits(Option(text).getOrElse("")).toLowerCase(Locale.ROOT)
    IdToken.replaceAllIn(lower, m => " " * m.matched.length)

  /** Positioned numbers of an already [[prepare]]d text. */
  def tokens(prepared: String): Seq[NumTok] =
    val numerals = Numeral
      .findAllMatchIn(prepared)
      .flatMap(m =>
        m.group(1).replace(",", "").toDoubleOption.map(NumTok(m.start, m.end, _, ordinal = false))
      )
    val ordinalNumerals = OrdinalNumeral
      .findAllMatchIn(prepared)
      .flatMap(m => m.group(1).toDoubleOption.map(NumTok(m.start, m.end, _, ordinal = true)))
    val single = "\\ba single\\b".r
      .findAllMatchIn(prepared)
      .map(m => NumTok(m.start, m.end, 1.0, ordinal = false))
    val words = Word.findAllMatchIn(prepared).flatMap { m =>
      val parts = m.matched.split('-').toSeq
      val cardinal = parts match
        case Seq(a, b) if Tens.contains(a) && Units.get(b).exists(_ < 10) =>
          Seq((Tens(a) + Units(b)).toDouble)
        case ps =>
          ps.flatMap(p =>
            Units.get(p).orElse(Tens.get(p)).orElse(Option.when(p == "dozen")(12)).map(_.toDouble)
          )
      cardinal.map(NumTok(m.start, m.end, _, ordinal = false)) ++
        parts.flatMap(Ordinals.get).map(n => NumTok(m.start, m.end, n.toDouble, ordinal = true))
    }
    (numerals ++ ordinalNumerals ++ single ++ words).toSeq.sortBy(_.start)

  /** Approximate number words in an already [[prepare]]d text. */
  def uncheckableCount(prepared: String): Int =
    Word.findAllIn(prepared).toSeq.flatMap(_.split('-')).count(Uncheckable)

  def scan(text: String): StatedNumbers =
    val p = prepare(text)
    val ts = tokens(p)
    StatedNumbers(
      ts.filterNot(_.ordinal).map(_.value),
      ts.filter(_.ordinal).map(_.value),
      uncheckableCount(p)
    )

/** A number at `[start, end)` of a prepared text. */
final case class NumTok(start: Int, end: Int, value: Double, ordinal: Boolean)

/** A metric phrase at `[start, end)` of a prepared text and the value fields it names. */
final case class PhraseHit(start: Int, end: Int, fields: Set[String])

/** Clause-level binding of numbers to metric words (`collab-verifier.v3`, review round 2, R3).
  *
  * A claim's prepared text is split into sentences, and each sentence into clauses at `;`, `and`,
  * `but`, `while` and `whereas`. In each clause every number is bound to one metric phrase: an
  * ordinal to the nearest position phrase, a cardinal to the nearest phrase after it, else the
  * nearest before it. Phrases are matched longest-first and never overlap, and number words inside
  * a phrase ("coauthors on one paper") are part of the phrase, not numbers.
  */
object ClauseBinding:
  private def r(s: String): Regex = ("\\b(?:" + s + ")\\b").r

  /** Fixed field-to-words table for counts, in priority (longest phrase first) order. */
  val CountPhrases: Seq[(Regex, Set[String])] = Seq(
    r("coauthors? on (?:one|a single) paper") -> Set("maximumCoauthorsOnOnePaper"),
    r("coauthors? per paper|average team size") -> Set("averageCoauthorsPerPaper"),
    r("coauthor occurrences?") -> Set("totalCoauthorOccurrences"),
    r("joint (?:publications?|papers?|works?)") -> Set("jointPublicationCount"),
    r("distinct (?:coauthors?|collaborators?)") -> Set("distinctCoauthorCount"),
    r("participation coefficient") -> Set("participationCoefficient"),
    r("weighted degree") -> Set("weightedDegree"),
    r("coreness") -> Set("coreness"),
    r("members?") -> Set("componentSize", "communitySize"),
    r("hops?") -> Set("pathLength", "maxHopsSearched"),
    r("authors?") -> Set("maximumTeamSize"),
    r("publications?|papers?|works?") -> Set("publicationCount")
  )

  /** Position phrases an ordinal binds to. */
  val PositionPhrases: Seq[(Regex, Set[String])] = Seq(
    r("rank(?:s|ed|ing)?|position|place") -> Set("rank", "bridgeRank"),
    r("hop") -> Set("hopIndex")
  )

  /** Fields that describe a pair (or path) rather than one researcher: every researcher named in
    * the clause must be a subject of the bound item.
    */
  val PairwiseFields: Set[String] =
    Set("jointPublicationCount", "pathLength", "maxHopsSearched", "hopIndex")

  private val SentenceEnd = "(?<=[.!?])\\s+".r
  private val ClauseBreak = ";|\\s+(?:and|but|while|whereas)\\s+".r

  /** `(sentence index, clause)` pairs of a prepared text. */
  def clauses(prepared: String): Seq[(Int, String)] =
    SentenceEnd
      .split(prepared)
      .toSeq
      .zipWithIndex
      .flatMap((s, i) => ClauseBreak.split(s).toSeq.filter(_.trim.nonEmpty).map(i -> _))

  def sentences(prepared: String): Seq[String] = SentenceEnd.split(prepared).toSeq

  /** Non-overlapping phrase hits, the earlier table entries taking precedence. */
  def phrases(clause: String, table: Seq[(Regex, Set[String])]): Seq[PhraseHit] =
    table
      .foldLeft(Vector.empty[PhraseHit]) { case (taken, (re, fields)) =>
        taken ++ re
          .findAllMatchIn(clause)
          .map(m => PhraseHit(m.start, m.end, fields))
          .filterNot(h => taken.exists(t => h.start < t.end && t.start < h.end))
      }
      .sortBy(_.start)

  def mask(clause: String, hits: Seq[PhraseHit]): String =
    val chars = clause.toCharArray
    hits.foreach(h => (h.start until h.end).foreach(i => chars(i) = ' '))
    new String(chars)

  /** The phrase a number binds to (see the object comment). */
  def bindingPhrase(
      t: NumTok,
      counts: Seq[PhraseHit],
      positions: Seq[PhraseHit]
  ): Option[PhraseHit] =
    if t.ordinal then
      positions.minByOption(h => math.min(math.abs(h.start - t.end), math.abs(t.start - h.end)))
    else counts.find(_.start >= t.end).orElse(counts.filter(_.end <= t.start).lastOption)

/** The clauses of rule 10 (`collab-verifier.v6`, fix round 2, item 1), defined mechanically on a
  * [[NumberScan.prepare]]d text:
  *   - a sentence ends at `.`, `!` or `?` followed by whitespace;
  *   - a sentence is split into clauses at every `;` and at every word `and` (with whitespace on
  *     both sides).
  * Nothing else ends a clause: not a comma, not "but", "while", "whereas" or "unlike". These
  * clauses are therefore coarser than rule 3's ([[ClauseBinding]]), so rule 10 is the stricter of
  * the two: "Ada has 4 publications while Ben has 5 publications" is one rule 10 clause.
  *
  * v7 (fix round 3, major 1): rule 10 no longer uses these clauses; it is applied to the whole
  * claim ([[ClaimVerifier.coversSeveralValues]]). The definition is kept, with its test, as the
  * record of v6.
  */
object StructuralClause:
  private val SentenceEnd = "(?<=[.!?])\\s+".r
  private val Break = ";|\\s+and\\s+".r

  def sentences(prepared: String): Seq[String] = SentenceEnd.split(prepared).toSeq

  /** `(sentence index, clause)` pairs. */
  def clauses(prepared: String): Seq[(Int, String)] =
    sentences(prepared).zipWithIndex.flatMap((s, i) =>
      Break.split(s).toSeq.filter(_.trim.nonEmpty).map(i -> _)
    )

  /** Whether one clause states the same field for two subjects, or for one subject in two
    * windows. `bound` are the claim's supported values; `people` the researcher IDs the clause
    * refers to (see the rule 10 text in [[ClaimVerifier]]); `years` the year tokens of the clause.
    *
    * A value is "in" the clause when its field is named by a metric phrase of the clause
    * ([[ClauseBinding.CountPhrases]]) and its subject is one of `people` (a non-researcher subject,
    * such as a community ID, when the clause contains it). When the clause names a value's window
    * (both its start and end year occur in the clause), only values whose window is named count;
    * a clause that names no window counts every window.
    */
  def comparesValues(
      clause: String,
      bound: Seq[ClaimValue],
      people: Set[String],
      years: Set[Int]
  ): Boolean =
    val fields = ClauseBinding.phrases(clause, ClauseBinding.CountPhrases).flatMap(_.fields).toSet
    val in = bound.filter(v =>
      fields(v.field) && (
        if v.subject.startsWith("res:") then people(v.subject)
        else clause.contains(v.subject.toLowerCase(Locale.ROOT))
      )
    )
    val named = in.filter(v => years(v.window.startYear) && years(v.window.endYear))
    val chosen = if named.nonEmpty then named else in
    chosen.groupBy(_.field).values.exists { vs =>
      vs.map(_.subject).distinct.size > 1 ||
      vs.groupBy(_.subject).values.exists(_.map(_.window).distinct.size > 1)
    }

/** ClaimVerificationAgent (`collab-verifier.v7`). Deterministic; no model is consulted.
  *
  * v7 (Phase 9 fix round 3, "stricter, not smarter"):
  *   - Rule 10 is applied to the whole claim, not per clause, and to every claim type: a claim is
  *     UNSUPPORTED when its bound values cover one measured field for two or more subjects, or one
  *     subject and field in two or more windows ([[coversSeveralValues]]). Identifying fields
  *     ([[MultiSubjectFields]]: component and community IDs and flags, rank and hop positions) are
  *     exempt. A verdict in its own clause or sentence ("... and Ada Graphwell is ahead", "an
  *     uptick", "Ben Spectral beats her.") is therefore refused without any word list. Two
  *     different fields for one researcher in one window are not a comparison and still verify.
  *   - Rule 7's superlative category covers every first-place word ([[FirstPlaceWords]]: "first",
  *     "tops", "heads", "greatest", "foremost", "best-connected", "maximum", ...), so each needs
  *     cited ranking evidence and a bound rank; rule 11 uses the same list on a shared rank.
  *   - Rule 9's word list is unchanged (it stays the second layer).
  *
  * The v6 text follows; its per-clause rule 10 is replaced by the v7 rule above.
  *
  * v6 (Phase 9 fix round 2, "stricter, not smarter") adds four rules and narrows the name mask:
  *   - Rule 10 (structural comparison): a metric, temporal or team-size claim is UNSUPPORTED when
  *     one clause ([[StructuralClause]]) states the same metric for two researchers, or for one
  *     researcher in two windows, whatever its wording ("Ada Graphwell leads Ben Spectral in
  *     publications", "her distinct coauthors went from 1 to 2"). A clause refers to the
  *     researchers it names; a clause naming nobody refers to those its sentence names; a sentence
  *     naming nobody (pronouns) refers to every researcher with a bound value. Rule 9's word list
  *     stays as a second layer.
  *   - Rule 11 (shared ranks): when a bound `rank` value's item has `rankShared = true` (tied
  *     values, or a tie that may continue beyond a full list; see [[CompetitionRank]]), the claim
  *     may use no first-place or superlative wording ([[FirstPlaceWording]]) and no ordinal 1.
  *   - Rule 12 (scripts): no non-Latin letter and no invisible format character outside the
  *     cited researchers' names ([[hasForeignLetters]]).
  *   - Rule 9's name mask covers only resolved researchers cited by the claim ([[maskableNames]]),
  *     never store-sourced names.
  *
  * The v5 text follows.
  *
  * v5 (Phase 9 fix round, "stricter, not smarter") adds rule 9 and drops the v4 "bound value on
  * each side" test for comparisons: any claim whose text or uncertainty note uses comparison or
  * change-over-time wording ([[ComparisonOrChange]], matched on the folded text after the
  * bundle-known names are masked, [[maskNames]]) is UNSUPPORTED, whatever its claim type and its
  * values. Pronoun forms ("She has more publications than him") are caught because the check is on
  * wording, not on named people. Values stay verifiable one at a time (rules 2 and 3 unchanged).
  * Rank and ordinal claims are not exempted by any special case: no rank or ordinal word is on the
  * list, and such claims verify only under rules 3 and 7 (cited ranking evidence and a bound rank
  * value equal to the stated position for every named researcher). A rank claim that also uses a
  * listed word ("ranks first, more than anyone else") is withheld. Known false positives: a
  * listed word inside a quoted title or an unmasked name (a first name alone, such as "Rose"), and
  * bounds such as "more than one", are withheld too.
  *
  * v4 (review R4) adds rule 7b: metric, temporal, team-size, ranking, component and community
  * claims need at least one bound value.
  *
  * v3 (review round 2) replaces rules 3 and 7 below with stricter versions:
  *   - Rule 3: numbers are bound per clause ([[ClauseBinding]]). Each number must match a bound
  *     value whose field is the one its metric word names (fixed table) and whose subject is the
  *     researcher named in that clause (a clause with no name takes its sentence's single named
  *     researcher; a community or work ID written in the clause can be the subject). Pair fields
  *     (joint publications, path length, hops) need every named researcher of the clause to be a
  *     subject of the bound item. A number with no metric word, or a per-researcher number in a
  *     clause naming several researchers, makes the claim UNSUPPORTED. Years inside cited windows
  *     are not counts, but a clause's years must lie in its bound value's window.
  *   - Rule 7: superlative/ranking wording needs cited ranking evidence and a bound `rank` value
  *     for every named researcher; component and community wording needs stored IDs (or a cited
  *     comparison) for every named researcher, matching "same" or "different"; path wording needs
  *     path evidence whose endpoints are named researchers; bridge wording needs bridge evidence
  *     for every named researcher (none exists while `BRIDGE_METRIC_NOT_AVAILABLE`); a
  *     semantic-description claim may not use any of this wording.
  * The v2 text of rules 3 and 7 below is kept for the parts v3 did not change.
  *
  * Rules, applied to every drafted claim:
  *   1. Citations: every cited handle must exist in the bundle; a claim must cite at least one item
  *      of a kind that can support its type (for example a bridge claim needs bridge-metric
  *      evidence, a coauthorship claim needs coauthorship or path evidence).
  *   2. Values: every value carries a subject and a window (parser), and must match a fact of a
  *      cited deterministic item whose subjects include that subject and whose window equals that
  *      window (a publication's year must fall inside it). A different stored value is CONFLICTING.
  *      No deterministic fact is UNSUPPORTED, even when a cited semantic excerpt holds the number
  *      (gate criterion 5: numbers come only from the graph and metric stores).
  *   3. Numbers ([[NumberScan]]) in the text and the uncertainty note: each cardinal must be one of
  *      the claim's own supported values, or a year of cited evidence; each ordinal is a rank
  *      position and must equal a supported `rank`, `hopIndex` or `bridgeRank` value; any
  *      approximate number word that cannot be checked makes the claim UNSUPPORTED. A number that
  *      occurs only in semantic context makes it UNSUPPORTED.
  *   4. Bindings: with values, every researcher the text names must be a subject of an item that
  *      supported one of the values, and every year in the text must lie inside a value window;
  *      a mismatch makes the claim UNSUPPORTED. Without values, every named researcher and every
  *      `res:` ID must be a subject of a cited item. A collaboration between two named researchers
  *      needs coauthorship or path evidence.
  *   5. Titles: a quoted title must equal (after core title normalisation) a cited publication.
  *   6. Paths: "no path exists" / "not connected" wording needs stored evidence that the two
  *      researchers are in different connected components; a bounded path search (at most three
  *      hops) supports only "no path within the searched hops".
  *   7. Structural wording (bridge, component, path, team, rank, community, centrality) needs a
  *      cited deterministic item of a matching kind, whatever the claim type; otherwise the claim is
  *      UNSUPPORTED. In particular no bridge-importance claim verifies without bridge-metric
  *      evidence, so none verifies while `BRIDGE_METRIC_NOT_AVAILABLE`.
  *   8. Semantic descriptions: at least half of their content words must occur in the cited text,
  *      otherwise PARTIALLY_SUPPORTED.
  *
  * Status: any conflict gives CONFLICTING; a failed citation precondition or a hard rejection gives
  * UNSUPPORTED; otherwise all checks passing gives VERIFIED; some passing gives
  * PARTIALLY_SUPPORTED; none gives UNSUPPORTED.
  */
object ClaimVerifier:
  private val ResearcherIdToken = "\\bres:[0-9a-f]{32}\\b".r
  private val Quoted = "[\"“”]([^\"“”]{3,300})[\"“”]".r
  private val Year = "(?<![0-9.])([12][0-9]{3})(?![0-9])".r
  private val NoPathWording =
    "(?i)(no (coauthorship |collaboration )?path exists|are not connected|are disconnected|cannot be connected|no connection exists)".r
  private val CollaborationWording =
    "(?i)(co-?author|collaborat|worked (together )?with|published (together )?with|joint (paper|work|publication))".r

  /** Fields whose value is a position, which an ordinal in the text must match. */
  val PositionFields: Set[String] = Set("rank", "hopIndex", "bridgeRank")

  /** First-place and superlative words (v7, fix round 3, major 2), as one regex alternation over
    * the lower-cased, ID-blanked text. A fixed list with its inflections, not a grammar: "first",
    * "1st", "top" and its forms, the "-est" superlatives, "best" and every "best-" compound,
    * "foremost", "lead" and its forms, "head" and its forms, "number one", "no. 1", "most",
    * "maximum" and their opposites. "#1" is matched separately (it has no word boundary).
    */
  val FirstPlaceWords: String =
    "first|1st|top|tops|topped|topping|topmost|highest|greatest|best(?:-[a-z]+)*|foremost|" +
      "leading|lead|leads|leader|leaders|head|heads|headed|heading|number one|no\\.? ?1|" +
      "most|largest|biggest|strongest|maximum|maximal|fewest|lowest|smallest|least|weakest|" +
      "minimum|minimal"

  /** Superlative and structural wording (rule 7). The kinds are used only by the categories
    * without a dedicated binding rule (team, centrality); the others are checked per researcher.
    * v7: the superlative category is [[FirstPlaceWords]] plus the rank words and "#1", so every
    * first-place word needs cited ranking evidence and a bound rank for every named researcher.
    */
  val StructuralWording: Seq[(String, Regex, Set[EvidenceKind])] = Seq(
    (
      "superlative",
      s"(?i)(?:\\b(?:$FirstPlaceWords|rank(?:s|ed|ing)?)\\b|#\\s*1(?![0-9]))".r,
      Set(EvidenceKind.Ranking)
    ),
    (
      "bridge",
      "(?i)\\b(bridg\\w*|broker\\w*|gatekeep\\w*|boundary[- ]spann\\w*|participation coefficient)\\b".r,
      Set(EvidenceKind.Bridge)
    ),
    (
      "component",
      "(?i)\\b(components?|connected|disconnected|reachab\\w*)\\b".r,
      Set(EvidenceKind.Metric, EvidenceKind.Comparison)
    ),
    (
      "path",
      "(?i)\\b(paths?|hops?|degrees? of separation)\\b".r,
      Set(EvidenceKind.Path, EvidenceKind.PathSearch, EvidenceKind.Coauthorship)
    ),
    ("team", "(?i)\\b(teams?)\\b".r, Set(EvidenceKind.Metric, EvidenceKind.Publication)),
    (
      "community",
      "(?i)\\b(communit\\w*|clusters?)\\b".r,
      Set(EvidenceKind.Community, EvidenceKind.Comparison, EvidenceKind.Metric)
    ),
    (
      "centrality",
      "(?i)\\b(central\\w*|coreness|degree)\\b".r,
      Set(EvidenceKind.Metric, EvidenceKind.Bridge)
    )
  )

  /** Negative and positive membership statements ("at most" and "at least" are not superlatives,
    * so they are removed before the superlative pattern is applied; see [[stripBounds]]).
    */
  private val ComponentNeg =
    "\\b(not connected|disconnected|different (connected )?components?|not in the same (connected )?component|cannot be connected)\\b".r
  private val ComponentPos = "\\b(same (connected )?component|are connected|is connected to)\\b".r
  private val CommunityNeg =
    "\\b(different communit(y|ies)|not in the same community)\\b".r
  private val CommunityPos = "\\b(same community)\\b".r

  /** Whether component (or community) wording holds for every named researcher: each must have a
    * stored ID (`idField` on a cited metric item about exactly them) or be covered by a cited
    * comparison item (`flagField`). A "same" statement needs equal IDs (or `flag = true`) for every
    * pair, a "different" statement unequal ones (or `flag = false`); a neutral mention needs the
    * evidence only.
    */
  private def membershipHolds(
      people: Set[String],
      det: Seq[Evidence],
      idField: String,
      flagField: String,
      text: String,
      neg: Regex,
      pos: Regex
  ): Boolean =
    def idOf(p: String): Option[String] =
      det
        .filter(e => e.kind == EvidenceKind.Metric && e.subjects == Seq(p))
        .flatMap(_.fact(idField).collect { case FactValue.Txt(s) => s })
        .distinct match
        case Seq(one) => Some(one)
        case _ => None
    def pair(p: String, q: String): Option[Boolean] =
      (idOf(p), idOf(q)) match
        case (Some(a), Some(c)) => Some(a == c)
        case _ =>
          det
            .find(e =>
              e.kind == EvidenceKind.Comparison && e.subjects.contains(p) && e.subjects.contains(q)
            )
            .flatMap(_.fact(flagField).collect { case FactValue.Flag(f) => f })
    val pairs = people.toSeq.sorted.combinations(2).toSeq
    val isNeg = neg.findFirstIn(text).isDefined
    val isPos = !isNeg && pos.findFirstIn(text).isDefined
    if people.isEmpty then false
    else if isNeg then pairs.nonEmpty && pairs.forall(ps => pair(ps(0), ps(1)).contains(false))
    else if isPos then pairs.nonEmpty && pairs.forall(ps => pair(ps(0), ps(1)).contains(true))
    else
      people.forall(p => idOf(p).isDefined) ||
      (pairs.nonEmpty && pairs.forall(ps => pair(ps(0), ps(1)).isDefined))

  /** Claim types that state stored values, so they verify only with at least one bound value. */
  val ValueRequiredTypes: Set[ClaimType] = Set(
    ClaimType.Metric,
    ClaimType.Temporal,
    ClaimType.TeamSize,
    ClaimType.Ranking,
    ClaimType.Component,
    ClaimType.Community
  )

  /** Comparison and change-over-time wording (rule 9, `collab-verifier.v5`). A fixed word list,
    * matched case-insensitively at word boundaries on the folded text (core person-name folding:
    * lower case, accents removed, every non-alphanumeric run one space), after the bundle-known
    * names of researchers have been masked out ([[maskNames]]). The list holds no rank or ordinal
    * word ("rank", "first", "top", "most", "highest", ...); those are governed by rules 3 and 7.
    * "different" and "same" are not on the list (component and community statements use them);
    * "same number", "same count" and "same amount" are.
    */
  private val NumberWord =
    "one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|" +
      "fifteen|sixteen|seventeen|eighteen|nineteen|twenty"

  /** v6 (fix round 2, item 1) adds "lead", "leads", "leading", "went from" and a numeric "from
    * <number> to <number>" (digits, a folded decimal such as "1 5", or the number words one to
    * twenty). This list is the second layer; rule 10 ([[StructuralComparisonReason]]) is the
    * structural one and does not depend on wording.
    */
  val ComparisonOrChange: Regex =
    ("\\b(?:than|more|fewer|less|greater|higher|lower|versus|vs|twice|thrice|doubl\\w*|" +
      "half|halv\\w*|tripl\\w*|times|(?:[0-9]+|two|three|four|five|six|seven|eight|nine|ten) ?fold|" +
      "as many|as much|as few|exceed\\w*|outnumber\\w*|outrank\\w*|outpac\\w*|surpass\\w*|" +
      "ahead of|behind|above|below|unlike|compar\\w*|relative to|equal\\w*|similar\\w*|identical|" +
      "same (?:number|count|amount)|grew|grow\\w*|rose|ris(?:e|es|en|ing)|fell|fall\\w*|" +
      "climb\\w*|(?:went|gone|go|goes|going) (?:up|down)|increas\\w*|decreas\\w*|declin\\w*|" +
      "drop\\w*|chang\\w*|shift\\w*|trend\\w*|leads?|leading|went from|" +
      "from (?:[0-9]+ ){1,2}to [0-9]+|" +
      s"from (?:$NumberWord) to (?:$NumberWord)|" +
      "between [12][0-9]{3} [12][0-9]{3} and [12][0-9]{3} [12][0-9]{3}|" +
      "from [12][0-9]{3} [12][0-9]{3} to [12][0-9]{3} [12][0-9]{3})\\b").r

  /** The reason rule 9 gives. */
  val ComparisonReason: String =
    "comparison or change-over-time wording is not verified; each value must be stated on its own (researcher, metric, window)"

  /** The reason rule 10 gives (v7, fix round 3, major 1: the whole claim, not one clause). */
  val StructuralComparisonReason: String =
    "the claim states the same metric for two researchers, or for one researcher in two windows; each value must be its own claim"

  /** The reason rule 7 gives for superlative, first-place or ranking wording. */
  val SuperlativeReason: String =
    "superlative or ranking wording needs cited ranking evidence and a bound rank value for every named researcher"

  /** The reason rule 11 gives (v6, fix round 2, item 2). */
  val SharedRankReason: String =
    "the bound rank is shared (tied values, or possibly tied beyond the returned list), so first-place or superlative wording is not verified"

  /** The reason rule 12 gives (v6, fix round 2, item 3). */
  val ScriptReason: String =
    "the text contains a non-Latin letter or an invisible format character outside the names of the cited researchers, so it cannot be checked"

  /** Claim types rule 10 applies to in full (v6: only these; v7 keeps the set for reference).
    * v7 applies rule 10 to every claim type, with the identifying fields of
    * [[MultiSubjectFields]] exempt, so a comparison cannot escape the rule by being typed as a
    * ranking, identity, coauthorship or semantic-description claim.
    */
  val SingleValueTypes: Set[ClaimType] =
    Set(ClaimType.Metric, ClaimType.Temporal, ClaimType.TeamSize)

  /** Fields that identify a membership or a position rather than measure anything, so one claim
    * may bind them for several researchers or windows (v7, rule 10): "same component" needs two
    * component IDs, a ranking line lists several ranks. Every other field is a measured value
    * and may be bound for one (researcher, window) only in a claim.
    */
  val MultiSubjectFields: Set[String] = Set(
    "componentId",
    "communityId",
    "sameComponent",
    "sameCommunity",
    "rank",
    "hopIndex",
    "bridgeRank"
  )

  /** Rule 10 (v7) on the bound values of one claim: whether some measured field is bound for two
    * or more subjects, or for one subject in two or more windows. Wording is not consulted.
    */
  def coversSeveralValues(bound: Seq[ClaimValue]): Boolean =
    val measured = bound.filterNot(v => MultiSubjectFields(v.field))
    measured.groupBy(_.field).values.exists(_.map(_.subject).distinct.size > 1) ||
    measured.groupBy(v => (v.subject, v.field)).values.exists(_.map(_.window).distinct.size > 1)

  /** First-place and superlative wording refused on a shared rank (rule 11): [[FirstPlaceWords]]
    * (v7: the same list as rule 7's superlative category, without the rank words) and "#1"; and
    * any ordinal 1 ("first", "1st"), checked separately with [[NumberScan]].
    */
  val FirstPlaceWording: Regex =
    s"(?:\\b(?:$FirstPlaceWords)\\b|#\\s*1(?![0-9]))".r

  /** The folded text (digits of any script folded to ASCII first) with every occurrence of the
    * given names (folded; a trailing possessive `s` included) replaced by one space, so a name
    * such as "Rose Fell" is not read as trend wording. v6 (fix round 2, item 3): the verifier
    * passes only the names of researchers that are resolved and cited by the claim
    * ([[maskableNames]]), never store-sourced names (coauthor names, path node names, semantic
    * `Name:` lines), so a stored name such as "More Than" cannot erase comparison words.
    */
  def maskNames(text: String, names: Iterable[String]): String =
    names.toSeq
      .filter(_.nonEmpty)
      .sortBy(n => (-n.length, n))
      .foldLeft(s" ${PlanParser.folded(NumberScan.foldDigits(Option(text).getOrElse("")))} ")(
        (acc, n) =>
          acc.replaceAll(
            "(?<![\\p{L}\\p{N}])" + java.util.regex.Pattern.quote(n) + "s?(?![\\p{L}\\p{N}])",
            " "
          )
      )

  /** Display names of the resolved researchers whose IDs are subjects of the cited items. */
  def maskableNames(b: EvidenceBundleView, citedSubjects: Set[String]): Seq[String] =
    b.resolved.filter(r => citedSubjects(r.researcherId)).map(_.displayName).distinct

  /** Rule 12 (v6, fix round 2, item 3), "stricter, not smarter": after the given names are removed
    * (NFKC, case-insensitive), the text may contain no letter outside the Latin script and no
    * invisible format character (Unicode category Cf, such as a zero-width space). This refuses
    * look-alikes such as "mоre" with a Cyrillic "о" without trying to map confusables. Digits of
    * other scripts are not letters and stay allowed (rule 3 folds them).
    */
  def hasForeignLetters(text: String, names: Iterable[String]): Boolean =
    import java.util.regex.Pattern
    val nfkc = (s: String) => Normalizer.normalize(s, Normalizer.Form.NFKC)
    val stripped = names.toSeq
      .map(nfkc)
      .filter(_.nonEmpty)
      .sortBy(-_.length)
      .foldLeft(nfkc(Option(text).getOrElse("")))((acc, n) =>
        Pattern
          .compile(Pattern.quote(n), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
          .matcher(acc)
          .replaceAll(" ")
      )
    stripped.codePoints().anyMatch { cp =>
      Character.getType(cp) == Character.FORMAT ||
      (Character.isLetter(cp) && Character.UnicodeScript.of(cp) != Character.UnicodeScript.LATIN)
    }

  /** Removes "at most" and "at least", which bound a number rather than rank anything. */
  private def stripBounds(text: String): String = text.replaceAll("\\bat (most|least)\\b", "at")

  def verify(drafts: Seq[DraftClaim], bundle: EvidenceBundleView): Seq[VerifiedClaim] =
    val known = knownNames(bundle)
    drafts.map(d => one(d, bundle, known))

  /** Names the bundle associates with a researcher ID (folded), for rule 4. */
  def knownNames(b: EvidenceBundleView): Map[String, Set[String]] =
    val pairs = b.resolved.map(r => PlanParser.folded(r.displayName) -> r.researcherId) ++
      b.all.flatMap { e =>
        Seq(
          for
            n <- e.fact("displayName").collect { case FactValue.Txt(s) => s }
            s <- e.subjects.headOption
          yield PlanParser.folded(n) -> s,
          for
            n <- e.fact("coauthorName").collect { case FactValue.Txt(s) => s }
            s <- e.fact("coauthorId").collect { case FactValue.Txt(s) => s }
          yield PlanParser.folded(n) -> s
        ).flatten
      } ++ b.all.flatMap { e =>
        (e.fact("nodeNames"), e.fact("nodeIds")) match
          case (Some(FactValue.Txt(ns)), Some(FactValue.Ids(ids))) =>
            ns.split(" -> ").toSeq.zip(ids).map((n, i) => PlanParser.folded(n) -> i)
          case _ => Nil
      }
    pairs
      .filter((n, _) => n.split(' ').length >= 2)
      .groupBy(_._1)
      .view
      .mapValues(_.map(_._2).toSet)
      .toMap

  private def yearsOf(e: Evidence): Seq[Double] =
    e.window.toSeq.flatMap(w => Seq(w.startYear.toDouble, w.endYear.toDouble)) ++
      (if e.kind == EvidenceKind.Publication then
         e.fact("year").collect { case FactValue.Whole(y) => y.toDouble }.toSeq
       else Nil) ++
      e.fact("supportingWorkYears")
        .collect { case FactValue.Ids(ys) => ys.flatMap(_.toDoubleOption) }
        .getOrElse(Nil) ++
      Seq("firstCollaborationYear", "lastCollaborationYear").flatMap(f =>
        e.fact(f).collect { case FactValue.Whole(y) => y.toDouble }
      )

  private def sameNumber(a: Double, b: Double): Boolean =
    a == b || math.abs(a - b) < 1e-9 || Fmt.decimal(a, 2) == Fmt.decimal(b, 2)

  private def matches(f: FactValue, v: ujson.Value): Boolean = (f, v) match
    case (FactValue.Whole(x), ujson.Num(y)) => y.isWhole && x.toDouble == y
    case (FactValue.Num(x), ujson.Num(y)) => sameNumber(x, y)
    case (FactValue.Txt(x), ujson.Str(y)) => PlanParser.folded(x) == PlanParser.folded(y) || x == y
    case (FactValue.Flag(x), ujson.Bool(y)) => x == y
    case (FactValue.Ids(xs), ujson.Str(y)) => xs.contains(y)
    case (FactValue.Ids(xs), ujson.Num(y)) => xs.flatMap(_.toDoubleOption).exists(sameNumber(_, y))
    case (FactValue.Whole(x), ujson.Str(y)) => y.toLongOption.contains(x)
    case _ => false

  /** An item's window matches a value window when equal; a publication's single year must lie
    * inside it. Items without a window never match.
    */
  private def windowMatches(e: Evidence, w: TimeWindow): Boolean =
    e.window.exists(ew =>
      if e.kind == EvidenceKind.Publication then w.contains(ew.startYear) else ew == w
    )

  private def numericValue(v: ujson.Value): Option[Double] = v match
    case ujson.Num(n) => Some(n)
    case ujson.Str(s) => s.toDoubleOption
    case _ => None

  private def one(
      d: DraftClaim,
      b: EvidenceBundleView,
      known: Map[String, Set[String]]
  ): VerifiedClaim =
    val cited = d.handles.flatMap(h => b.handles.get(h).map(h -> _))
    val citedItems = cited.map(_._2)
    val det = citedItems.filter(_.cls == EvidenceClass.Deterministic)
    val sem = citedItems.filter(_.cls == EvidenceClass.Semantic)
    val checks = collection.mutable.ArrayBuffer.empty[Check]
    // Set when the claim must be UNSUPPORTED outright (numbers from semantic context only,
    // misbound values, unsupported structural wording, uncheckable number words).
    var hardReject = false
    def reject(reason: String): Unit =
      hardReject = true
      checks += Check.Missing(reason)

    // Rule 1: citations exist and can support the type.
    d.handles.zipWithIndex
      .filterNot((h, _) => b.handles.contains(h))
      .foreach((_, i) => checks += Check.Missing(s"evidence[$i] is not in the bundle"))
    if citedItems.isEmpty then checks += Check.Missing("cites no evidence in the bundle")
    else if !citedItems.exists(e => d.claimType.supportedBy.contains(e.kind)) then
      checks += Check.Missing(
        s"a ${d.claimType.wire} claim needs ${d.claimType.supportedBy.map(_.wire).toList.sorted.mkString(" or ")} evidence"
      )
    else checks += Check.Ok
    // The precondition is the first check only; later checks are material.
    val precondition = checks.toList

    // Rule 2: structured values.
    val supported = collection.mutable.ArrayBuffer.empty[(String, Double)]
    val matchedItems = collection.mutable.ArrayBuffer.empty[Evidence]
    // Every supported value with the item it was bound to (rules 3 and 7).
    val bound = collection.mutable.ArrayBuffer.empty[(ClaimValue, Evidence)]
    val knownFields = det.flatMap(_.facts.map(_._1)).toSet
    d.values.zipWithIndex.foreach { (v, i) =>
      val label = if knownFields(v.field) then s"values[$i] (${v.field})" else s"values[$i]"
      val about = det.filter(e => e.subjects.contains(v.subject) && e.fact(v.field).isDefined)
      val inWindow = about.filter(windowMatches(_, v.window))
      inWindow.find(e => matches(e.fact(v.field).get, v.value)) match
        case Some(e) =>
          checks += Check.Ok
          matchedItems += e
          bound += v -> e
          numericValue(v.value).foreach(n => supported += v.field -> n)
        case None if inWindow.nonEmpty =>
          checks += Check.Conflict(
            s"$label: the claimed value differs from the stored value ${inWindow.map(_.fact(v.field).get.render).distinct.mkString(" / ")}"
          )
        case None if about.nonEmpty =>
          reject(s"$label: the cited evidence for this subject is for a different time window")
        case None =>
          val inExcerpt = numericValue(v.value).exists(n =>
            sem.exists(e => e.excerpt.exists(x => NumberScan.scan(x).all.exists(sameNumber(_, n))))
          )
          if inExcerpt then
            reject(
              s"$label: the value occurs only in semantic context, which is never a source of numbers"
            )
          else
            checks += Check.Missing(
              s"$label: no cited graph or metric evidence about this subject in this window states it"
            )
    }

    // Researchers named in a piece of text, as IDs. A name the bundle knows under several IDs is
    // narrowed to the cited subjects when that leaves any.
    val subjects = citedItems.flatMap(_.subjects).toSet
    def namedIn(text: String): Set[String] =
      val f = s" ${PlanParser.folded(text)} "
      known.toSeq
        .filter((n, _) => f.contains(s" $n ") || f.contains(s" ${n}s "))
        .flatMap((_, ids) =>
          val c = ids.filter(subjects.contains)
          if c.nonEmpty then c else ids
        )
        .toSet

    // Rule 3: every number is bound, clause by clause, to a value whose field matches the metric
    // word it belongs to and whose subject is the researcher (or entity) named in that clause.
    val allowedYears = det.flatMap(yearsOf) ++ sem.flatMap(
      _.window.toSeq.flatMap(w => Seq(w.startYear.toDouble, w.endYear.toDouble))
    )
    def inExcerptOnly(n: Double) =
      b.semantic.exists(e => e.excerpt.exists(x => NumberScan.scan(x).all.exists(sameNumber(_, n))))
    def isAllowedYear(n: Double) =
      n >= 1000 && n <= 2999 && n.isWhole && allowedYears.exists(sameNumber(_, n))
    (Seq(d.text) ++ d.uncertainty.toSeq).foreach { raw =>
      val prepared = NumberScan.prepare(raw)
      if NumberScan.uncheckableCount(prepared) > 0 then
        reject("the text uses an approximate number word that cannot be checked")
      val sentences = ClauseBinding.sentences(prepared)
      ClauseBinding.clauses(prepared).foreach { (si, clause) =>
        val counts = ClauseBinding.phrases(clause, ClauseBinding.CountPhrases)
        val positions = ClauseBinding.phrases(clause, ClauseBinding.PositionPhrases)
        val toks = NumberScan.tokens(ClauseBinding.mask(clause, counts))
        val people = namedIn(clause)
        val entities = bound
          .map(_._1.subject)
          .filterNot(_.startsWith("res:"))
          .toSet
          .filter(s => clause.contains(s.toLowerCase(Locale.ROOT)))
        val effective =
          if people.nonEmpty || entities.nonEmpty then people
          else
            val sp = namedIn(sentences.lift(si).getOrElse(""))
            if sp.size == 1 then sp else Set.empty[String]
        val years = toks.filter(t => !t.ordinal && isAllowedYear(t.value)).map(_.value.toInt)
        toks.filterNot(t => !t.ordinal && isAllowedYear(t.value)).foreach { t =>
          ClauseBinding.bindingPhrase(t, counts, positions) match
            case None =>
              if inExcerptOnly(t.value) && !bound
                  .exists((v, _) => numericValue(v.value).exists(sameNumber(_, t.value)))
              then reject("a number in the text occurs only in semantic context")
              else reject("a number has no metric word in its clause, so it cannot be bound")
            case Some(hit) =>
              val ok = bound.exists { (v, item) =>
                hit.fields.contains(v.field) &&
                numericValue(v.value).exists(sameNumber(_, t.value)) &&
                years.forall(v.window.contains) && {
                  if ClauseBinding.PairwiseFields(v.field) then
                    effective.nonEmpty && effective.forall(item.subjects.contains)
                  else if !v.subject.startsWith("res:") then entities.contains(v.subject)
                  else effective == Set(v.subject)
                }
              }
              if !ok then
                if inExcerptOnly(t.value) && !bound
                    .exists((v, _) => numericValue(v.value).exists(sameNumber(_, t.value)))
                then reject("a number in the text occurs only in semantic context")
                else if effective.size > 1 && !hit.fields.exists(ClauseBinding.PairwiseFields) then
                  reject("a number's clause names more than one researcher, so it cannot be bound")
                else if t.ordinal then
                  reject("a rank or hop position does not match a bound value of that researcher")
                else
                  reject(
                    "a number is not bound to a value of the researcher and metric named in its clause"
                  )
        }
      }
    }

    // Rule 4: bindings and identities.
    val boundSubjects = matchedItems.flatMap(_.subjects).toSet
    val foldedText = s" ${PlanParser.folded(d.text)} "
    val named =
      known.filter((n, _) => foldedText.contains(s" $n ") || foldedText.contains(s" ${n}s "))
    val idsInText = ResearcherIdToken.findAllIn(d.text).toSeq.distinct
    if d.values.nonEmpty then
      named.foreach { (n, ids) =>
        if !ids.exists(boundSubjects.contains) then
          reject(s"names '$n', who is not a subject of any supported value")
      }
      if idsInText.exists(id => !boundSubjects.contains(id)) then
        reject("a researcher ID in the text is not a subject of any supported value")
      val windows = d.values.map(_.window)
      Year.findAllMatchIn(NumberScan.foldDigits(d.text)).map(_.group(1).toInt).foreach { y =>
        if !windows.exists(_.contains(y)) then
          reject("a year in the text lies outside every value window")
      }
    else
      named.foreach { (n, ids) =>
        if !ids.exists(subjects.contains) then
          checks += Check.Missing(s"names '$n' but cites no evidence about that researcher")
      }
      if idsInText.exists(id => !subjects.contains(id)) then
        checks += Check.Missing(
          "a researcher ID in the text is not a subject of the cited evidence"
        )
    // Semantic descriptions only: other claim types already need a supporting kind (rule 1) and,
    // with values, bound subjects; widening this rule refused "no coauthorship path of at most
    // three hops" (path-search evidence) in benchmark case P04.
    if d.claimType == ClaimType.SemanticDescription && named.size >= 2 &&
      CollaborationWording.findFirstIn(d.text).isDefined &&
      !det.exists(e => e.kind == EvidenceKind.Coauthorship || e.kind == EvidenceKind.Path)
    then reject("collaboration between named researchers needs coauthorship or path evidence")

    // Rule 5: quoted titles.
    Quoted.findAllMatchIn(d.text).map(_.group(1)).foreach { t =>
      val want = Normalization.title(t).toOption
      val titles = det
        .flatMap(_.fact("title").collect { case FactValue.Txt(s) => s })
        .flatMap(Normalization.title(_).toOption)
      if want.isEmpty || !titles.contains(want.get) then
        checks += Check.Missing("a quoted title is not a cited publication")
      else checks += Check.Ok
    }

    // Rule 6: path negatives.
    if NoPathWording.findFirstIn(d.text).isDefined then
      val disconnected = det.exists(e =>
        e.kind == EvidenceKind.Comparison && e.fact("sameComponent").contains(FactValue.Flag(false))
      )
      if !disconnected then
        checks += Check.Missing(
          "'no path exists' needs evidence that the researchers are in different components; a bounded path search supports only 'no path within the searched hops'"
        )

    // Rule 7: superlative and structural wording, bound to every named researcher.
    val lowerText = stripBounds(NumberScan.prepare(d.text))
    val people = namedIn(d.text)
    val hits = StructuralWording.filter((_, p, _) => p.findFirstIn(lowerText).isDefined).map(_._1)
    if d.claimType == ClaimType.SemanticDescription && hits.nonEmpty then
      reject("a semantic description may not state structure, rankings or superlatives")
    else
      hits.foreach {
        case "superlative" =>
          val ok = people.nonEmpty && people.forall(p =>
            det.exists(e => e.kind == EvidenceKind.Ranking && e.subjects.contains(p)) &&
              bound.exists((v, e) =>
                v.field == "rank" && v.subject == p && e.kind == EvidenceKind.Ranking
              )
          )
          if !ok then reject(SuperlativeReason)
        case "component" =>
          if !membershipHolds(
              people,
              det,
              "componentId",
              "sameComponent",
              lowerText,
              ComponentNeg,
              ComponentPos
            )
          then
            reject(
              "component wording needs component evidence for every named researcher that matches the statement"
            )
        case "community" =>
          if !membershipHolds(
              people,
              det,
              "communityId",
              "sameCommunity",
              lowerText,
              CommunityNeg,
              CommunityPos
            )
          then
            reject(
              "community wording needs community evidence for every named researcher that matches the statement"
            )
        case "path" =>
          val pathItems = det.filter(e =>
            e.kind == EvidenceKind.Path || e.kind == EvidenceKind.PathSearch ||
              (e.kind == EvidenceKind.Coauthorship && e.fact("hopIndex").isDefined)
          )
          def endpoint(e: Evidence, f: String) = e.fact(f).collect { case FactValue.Txt(s) => s }
          val ok = people.nonEmpty &&
            pathItems.exists(e =>
              endpoint(e, "fromId").exists(people) && endpoint(e, "toId").exists(people)
            ) && people.forall(p => pathItems.exists(_.subjects.contains(p)))
          if !ok then
            reject("path wording needs path evidence whose endpoints are the named researchers")
        case "bridge" =>
          val ok = people.nonEmpty &&
            people.forall(p =>
              det.exists(e => e.kind == EvidenceKind.Bridge && e.subjects.contains(p))
            )
          if !ok then
            reject("bridge wording needs bridge-metric evidence for every named researcher")
        case other =>
          val kinds = StructuralWording.find(_._1 == other).map(_._3).getOrElse(Set.empty)
          if !det.exists(e => kinds.contains(e.kind)) then
            reject(
              s"$other wording needs cited ${kinds.map(_.wire).toList.sorted.mkString(" or ")} evidence"
            )
      }

    // Rule 7b (v4, review R4): value-bearing claim types need a bound value.
    if ValueRequiredTypes(d.claimType) && bound.isEmpty then
      reject(s"a ${d.claimType.wire} claim needs at least one bound value")

    // Rule 9 (v5): no comparison and no change over time, whatever the claim type and whatever
    // values are bound. Direction and magnitude are never checked, so such wording is withheld;
    // the values themselves verify one at a time. Applies to the text and the uncertainty note.
    // v6: only the names of resolved researchers this claim cites are masked.
    val maskable = maskableNames(b, subjects)
    val maskFolded = maskable.map(PlanParser.folded)
    val texts = Seq(d.text) ++ d.uncertainty.toSeq
    if texts.exists(t => ComparisonOrChange.findFirstIn(maskNames(t, maskFolded)).isDefined) then
      reject(ComparisonReason)

    // Rule 10 (v7, fix round 3, major 1): on the WHOLE claim, whatever its type and wording, no
    // measured field may be bound for two subjects, or for one subject in two windows. Each value
    // must be its own claim. (v6 checked one clause at a time, so a verdict in its own clause,
    // "... and Ada Graphwell is ahead", passed.)
    if coversSeveralValues(bound.map(_._1).toSeq) then reject(StructuralComparisonReason)

    // Rule 11 (v6): no first-place or superlative wording on a shared rank.
    val sharedRank = bound.exists((v, e) =>
      v.field == "rank" && e.fact("rankShared").contains(FactValue.Flag(true))
    )
    if sharedRank && texts.exists { t =>
        val p = stripBounds(NumberScan.prepare(t))
        FirstPlaceWording.findFirstIn(p).isDefined ||
        NumberScan.tokens(p).exists(x => x.ordinal && x.value == 1.0)
      }
    then reject(SharedRankReason)

    // Rule 12 (v6): no look-alike letters from other scripts, no invisible format characters.
    if texts.exists(hasForeignLetters(_, maskable)) then reject(ScriptReason)

    // Rule 8: semantic descriptions.
    if d.claimType == ClaimType.SemanticDescription && citedItems.nonEmpty then
      val words = PlanParser.folded(d.text).split(' ').filter(_.length >= 4).toSet
      val source =
        citedItems.flatMap(e => e.excerpt.toSeq :+ e.statement).map(PlanParser.folded).mkString(" ")
      val hit = words.count(w => source.contains(w))
      if words.isEmpty || hit * 2 >= words.size then checks += Check.Ok
      else
        checks += Check.Missing(s"only $hit of ${words.size} content words occur in the cited text")

    val conflicts = checks.collect { case Check.Conflict(r) => r }
    val missing = checks.collect { case Check.Missing(r) => r }
    val preconditionOk = precondition.lastOption.contains(Check.Ok) && citedItems.nonEmpty &&
      d.handles.forall(b.handles.contains)
    val materialOks = checks.drop(precondition.size).count(_ == Check.Ok)
    val status =
      if conflicts.nonEmpty then VerificationStatus.Conflicting
      else if !preconditionOk || hardReject then VerificationStatus.Unsupported
      else if missing.isEmpty then VerificationStatus.Verified
      else if materialOks > 0 then VerificationStatus.PartiallySupported
      else VerificationStatus.Unsupported
    val evidenceIds: Seq[EvidenceId] =
      cited.map(_._2.evidenceId).distinctBy(_.value)
    val minIdentity = b.resolved
      .filter(r => subjects.contains(r.researcherId))
      .map(_.confidence)
      .minOption
      .getOrElse(1.0)
    val confidence = status match
      case VerificationStatus.Verified =>
        if d.claimType == ClaimType.SemanticDescription then 0.6 * minIdentity else minIdentity
      case VerificationStatus.PartiallySupported => 0.5 * minIdentity
      case _ => 0.0
    // Core requires evidence for every status except UNSUPPORTED; a CONFLICTING or partial claim
    // without valid citations is therefore reported as UNSUPPORTED.
    val finalStatus =
      if evidenceIds.isEmpty then VerificationStatus.Unsupported else status
    val text = Text.clean(d.text, DraftParser.MaxTextChars)
    val unc = d.uncertainty.map(Text.clean(_, DraftParser.MaxTextChars)).filter(_.nonEmpty)
    val reasons = (conflicts ++ missing).toSeq.distinct
    AnswerClaim.create(
      text,
      evidenceIds,
      finalStatus,
      if evidenceIds.isEmpty then 0.0 else confidence,
      unc
    ) match
      case Right(claim) => VerifiedClaim(d, claim, reasons)
      case Left(errs) =>
        // The text itself breaks the core claim contract: report it as unsupported, uncited.
        val fallback = AnswerClaim
          .create(
            "claim text rejected by the claim contract",
            Nil,
            VerificationStatus.Unsupported,
            0.0,
            None
          )
          .fold(e => throw IllegalStateException(e.toString), identity)
        VerifiedClaim(d, fallback, reasons :+ s"claim contract: ${errs.size} error(s)")
