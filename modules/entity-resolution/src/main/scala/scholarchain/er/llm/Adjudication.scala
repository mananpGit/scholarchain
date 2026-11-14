package scholarchain.er.llm

import scholarchain.core.ids.{Normalization, StableHash}
import scholarchain.core.model.IdentifierType

import scala.util.control.NonFatal

/** The three outcomes an adjudicator may return. */
enum AdjudicationOutcome(val wire: String):
  case Accept extends AdjudicationOutcome("accept")
  case Reject extends AdjudicationOutcome("reject")
  case Abstain extends AdjudicationOutcome("abstain")

object AdjudicationOutcome:
  def fromWire(s: String): Option[AdjudicationOutcome] = values.find(_.wire == s)

/** One side of the pair shown to the adjudicator. Read-only display data. */
final case class AdjudicationSide(
    recordId: String,
    source: String,
    sourceKey: String,
    display: String
)

/** Everything the adjudicator sees. It holds no label and no gold data.
  *
  * `allowedIdentifiers` is the closed set of identifiers present in the pair (record IDs, source
  * keys, and any DOI, ORCID, arXiv, or OpenAlex ID on either side). A response that cites or
  * mentions any other identifier is rejected.
  */
final case class AdjudicationRequest(
    candidateId: String,
    resolutionKind: String,
    left: AdjudicationSide,
    right: AdjudicationSide,
    features: Map[String, Double],
    allowedIdentifiers: Set[String],
    policyVersion: String,
    promptVersion: String
):
  /** Canonical JSON (sorted keys and values), the input of [[inputHash]]. */
  def canonicalJson: String =
    def side(s: AdjudicationSide) = ujson.Obj(
      "display" -> s.display,
      "recordId" -> s.recordId,
      "source" -> s.source,
      "sourceKey" -> s.sourceKey
    )
    val obj = ujson.Obj(
      "allowedIdentifiers" -> ujson.Arr.from(allowedIdentifiers.toSeq.sorted.map(ujson.Str(_))),
      "candidateId" -> candidateId,
      "features" -> ujson.Obj.from(features.toSeq.sortBy(_._1).map((k, v) => k -> ujson.Num(v))),
      "left" -> side(left),
      "policyVersion" -> policyVersion,
      "promptVersion" -> promptVersion,
      "resolutionKind" -> resolutionKind,
      "right" -> side(right)
    )
    ujson.write(obj)

  def inputHash: String = StableHash.textSha256(canonicalJson)

/** A response that passed every check. */
final case class AdjudicationResponse(
    candidateId: String,
    leftRecordId: String,
    rightRecordId: String,
    outcome: AdjudicationOutcome,
    confidence: Double,
    rationale: String,
    citedIdentifiers: Seq[String]
)

/** The strict response schema `llm-adjudication-v1` (also published as the JSON Schema resource
  * `er-policy/llm-adjudication-v1.schema.json`):
  *
  * {{{
  * { "schemaVersion": 1, "candidateId": str, "leftRecordId": str, "rightRecordId": str,
  *   "outcome": "accept" | "reject" | "abstain", "confidence": number in [0, 1],
  *   "rationale": str (at most 2000 chars), "citedIdentifiers": [str] }
  * }}}
  *
  * No other property is allowed, so an output cannot carry a modified record, a patch, or a new
  * field. The echoed candidate and record IDs must equal the request (an output cannot re-target
  * or alter a source record). Every cited identifier, and every identifier-shaped token in the
  * rationale, must be in the request's allowed set (no identifier from outside the pair).
  */
object AdjudicationSchema:
  val SchemaVersion: Int = 1
  val SchemaId: String = "llm-adjudication-v1"
  val MaxRationale: Int = 2000
  val RequiredKeys: Set[String] = Set(
    "schemaVersion",
    "candidateId",
    "leftRecordId",
    "rightRecordId",
    "outcome",
    "confidence",
    "rationale",
    "citedIdentifiers"
  )
  val OutcomeValues: Seq[String] = AdjudicationOutcome.values.toSeq.map(_.wire)

  private val StableRefPattern = "\\b(?:mnt|work|res|ven|inst|mcand|mdec):[0-9a-f]{32}\\b".r
  private val DoiPattern = "\\b10\\.[0-9]{4,9}/[^\\s\"',;]+".r
  private val OrcidPattern = "\\b[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9Xx]\\b".r
  private val OpenAlexPattern = "\\b[WAISTCV][0-9]{6,}\\b".r
  private val ArxivPattern = "\\b[0-9]{4}\\.[0-9]{4,5}(?:v[0-9]+)?\\b".r
  private val UrlPattern = "(?i)\\bhttps?://[^\\s\"'<>]+".r
  private val UrlPrefix = "(?i)^https?://.*".r

  /** Identifier-shaped tokens in free text, each normalised with core rules where one exists. Since
    * core added `repository-url`, an http(s) URL is an identifier too, so every URL in the text is a
    * token (classified by core `Normalization.urlIdentifier`: a doi.org link is its DOI, an
    * arxiv.org link its arXiv ID, any other link a repository URL).
    */
  def identifierTokens(text: String): Seq[String] =
    def norm(t: IdentifierType, raw: String): String =
      Normalization.identifier(t, raw).getOrElse(raw)
    val doiTokens = DoiPattern.findAllIn(text).map(_.stripSuffix(".").stripSuffix(")")).toSeq
    StableRefPattern.findAllIn(text).toSeq ++
      doiTokens.map(norm(IdentifierType.Doi, _)) ++
      OrcidPattern.findAllIn(text).toSeq.map(norm(IdentifierType.Orcid, _)) ++
      OpenAlexPattern.findAllIn(text).toSeq.map(norm(IdentifierType.OpenAlex, _)) ++
      ArxivPattern
        .findAllIn(text)
        .toSeq
        .filterNot(t => doiTokens.exists(_.contains(t)))
        .map(norm(IdentifierType.Arxiv, _)) ++
      UrlPattern
        .findAllIn(text)
        .toSeq
        .map(u => canonicalIdentifier(u.stripSuffix(".").stripSuffix(",").stripSuffix(")")))

  /** Normalises an allowed or cited identifier the same way tokens are normalised. The typed rules
    * (DOI, arXiv, ORCID, OpenAlex, Semantic Scholar, ROR) run first and accept their own URL forms
    * (`https://orcid.org/...`); any other http(s) URL goes through core
    * `Normalization.urlIdentifier`, so a doi.org or arxiv.org link is its DOI or arXiv ID and any
    * other link is a normalised repository URL. Anything else stays as written (and so never equals
    * an allowed identifier by accident).
    */
  def canonicalIdentifier(s: String): String =
    IdentifierType.values.iterator
      .filterNot(_ == IdentifierType.RepositoryUrl)
      .map(t => Normalization.identifier(t, s))
      .collectFirst { case Right(v) => v }
      .getOrElse {
        if UrlPrefix.matches(s.strip()) then
          Normalization.urlIdentifier(s).map(_.value).getOrElse(s)
        else s
      }

  /** Validates a raw response against the schema and the request. Left holds every error code. */
  def validate(raw: String, req: AdjudicationRequest): Either[Seq[String], AdjudicationResponse] =
    val parsed =
      try Right(ujson.read(raw))
      catch case NonFatal(_) => Left(Seq("malformed-json"))
    parsed.flatMap {
      case obj: ujson.Obj =>
        val m = obj.value
        val extra = m.keySet.diff(RequiredKeys).toSeq.sorted
        val missing = RequiredKeys.diff(m.keySet).toSeq.sorted
        val errors = Seq.newBuilder[String]
        extra.foreach(k => errors += s"additional-property:$k")
        missing.foreach(k => errors += s"missing-property:$k")
        def str(k: String): Option[String] = m.get(k).collect { case ujson.Str(s) => s }
        m.get("schemaVersion") match
          case Some(ujson.Num(n)) if n == SchemaVersion => ()
          case Some(_) => errors += "schema-version-mismatch"
          case None => ()
        if m.contains("candidateId") && !str("candidateId").contains(req.candidateId) then
          errors += "candidate-id-altered"
        if m.contains("leftRecordId") && !str("leftRecordId").contains(req.left.recordId) then
          errors += "record-identity-altered:left"
        if m.contains("rightRecordId") && !str("rightRecordId").contains(req.right.recordId) then
          errors += "record-identity-altered:right"
        val outcome = str("outcome").flatMap(AdjudicationOutcome.fromWire)
        if m.contains("outcome") && outcome.isEmpty then errors += "outcome-not-in-enum"
        val confidence = m.get("confidence").collect {
          case ujson.Num(n) if !n.isNaN && !n.isInfinite && n >= 0.0 && n <= 1.0 => n
        }
        if m.contains("confidence") && confidence.isEmpty then errors += "confidence-out-of-range"
        val rationale = str("rationale")
        if m.contains("rationale") && rationale.isEmpty then errors += "rationale-not-string"
        rationale.filter(_.length > MaxRationale).foreach(_ => errors += "rationale-too-long")
        val cited = m.get("citedIdentifiers") match
          case Some(ujson.Arr(xs)) =>
            val strings = xs.collect { case ujson.Str(s) => s }.toSeq
            if strings.size != xs.size then errors += "cited-identifiers-not-strings"
            strings
          case Some(_) =>
            errors += "cited-identifiers-not-array"
            Seq.empty
          case None => Seq.empty
        val allowed = req.allowedIdentifiers.map(canonicalIdentifier)
        val foreign =
          (cited.map(canonicalIdentifier) ++ rationale.toSeq.flatMap(identifierTokens))
            .filterNot(allowed)
            .distinct
        if foreign.nonEmpty then errors += "identifier-not-in-pair"
        val all = errors.result().distinct
        if all.nonEmpty then Left(all)
        else
          Right(
            AdjudicationResponse(
              req.candidateId,
              req.left.recordId,
              req.right.recordId,
              outcome.get,
              confidence.get,
              rationale.get,
              cited
            )
          )
      case _ => Left(Seq("not-a-json-object"))
    }
