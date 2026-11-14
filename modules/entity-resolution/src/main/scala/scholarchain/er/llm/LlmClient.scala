package scholarchain.er.llm

import scholarchain.er.features.FeatureCatalog as F

/** An LLM adjudication backend. Implementations return raw text, which is never trusted: the
  * adjudicator validates it against [[AdjudicationSchema]] before use.
  *
  * No implementation in this module performs network calls. A real client would be added behind
  * this interface, with its own model version, and `trusted = true` only after human approval.
  */
trait LlmClient:
  /** A token naming the model (and its configuration), part of the cache key. */
  def modelVersion: String

  /** Whether valid proposals from this client may change an outcome. */
  def trusted: Boolean

  /** Raw completion for `prompt`. `request` is the structured form of the same input. */
  def complete(prompt: String, request: AdjudicationRequest): Either[String, String]

/** Behaviours of the fake client. `Rules` is the default; the others exist to test validation. */
enum FakeMode:
  case Rules, MalformedJson, ExtraProperty, ForeignIdentifier, AlteredRecord, BadOutcome

/** A deterministic, offline stand-in for an LLM. Its answer is a fixed function of the request's
  * features, so its proposals are reproducible and carry no information beyond the score inputs.
  * It is untrusted: its proposals are recorded but never change an outcome under er-policy-v1.
  */
final class FakeLlmClient(mode: FakeMode = FakeMode.Rules) extends LlmClient:
  val modelVersion: String = FakeLlmClient.ModelVersion
  val trusted: Boolean = false

  @volatile private var count = 0L
  def calls: Long = count

  private def proposal(req: AdjudicationRequest): (String, Double, String) =
    val f = req.features
    def at(k: String) = f.get(k)
    if req.resolutionKind == "work" then
      val title = at(F.TitleSimilarity).getOrElse(0.0)
      val gap = at(F.YearGap)
      if title >= 0.98 && gap.exists(_ <= 1.0) then
        ("accept", 0.7, "Titles are near identical and the years are within one year.")
      else if title < 0.9 then ("reject", 0.7, "Titles differ substantially.")
      else ("abstain", 0.5, "Title evidence is ambiguous.")
    else
      val givenSim = at(F.GivenNameSimilarity).orElse(at(F.NameSimilarity)).getOrElse(0.0)
      val coauthors = at(F.CoauthorOverlap).getOrElse(0.0)
      if givenSim >= 0.95 && coauthors >= 0.1 then
        ("accept", 0.7, "Names agree and the mentions share coauthors.")
      else if givenSim < 0.8 then ("reject", 0.7, "Given names differ.")
      else ("abstain", 0.5, "Name evidence alone cannot separate homonyms.")

  def complete(prompt: String, req: AdjudicationRequest): Either[String, String] =
    synchronized { count += 1 }
    val (outcome, confidence, rationale) = proposal(req)
    def obj(extra: (String, ujson.Value)*) =
      ujson.Obj(
        "schemaVersion" -> 1,
        "candidateId" -> req.candidateId,
        "leftRecordId" -> req.left.recordId,
        "rightRecordId" -> req.right.recordId,
        "outcome" -> outcome,
        "confidence" -> confidence,
        "rationale" -> rationale,
        "citedIdentifiers" -> ujson.Arr(req.left.recordId, req.right.recordId)
      )
    val out = mode match
      case FakeMode.Rules => ujson.write(obj())
      case FakeMode.MalformedJson => "{\"outcome\": \"accept\""
      case FakeMode.ExtraProperty =>
        val o = obj()
        o("mergedRecord") = ujson.Obj("title" -> "rewritten title")
        ujson.write(o)
      case FakeMode.ForeignIdentifier =>
        val o = obj()
        o("rationale") = "Same as DOI 10.9999/invented.1234 and ORCID 0000-0002-1825-0097."
        ujson.write(o)
      case FakeMode.AlteredRecord =>
        val o = obj()
        o("leftRecordId") = "mnt:" + "0" * 32
        ujson.write(o)
      case FakeMode.BadOutcome =>
        val o = obj()
        o("outcome") = "merge"
        ujson.write(o)
    Right(out)

object FakeLlmClient:
  val ModelVersion: String = "fake-deterministic-llm-v1"

/** The adjudication prompt of `er-adjudication-prompt-v1`. */
object AdjudicationPrompt:
  val Version: String = "er-adjudication-prompt-v1"

  def render(req: AdjudicationRequest): String =
    s"""You are adjudicating whether two scholarly records denote the same ${req.resolutionKind}.
       |Use only the evidence below. Do not change, correct, or merge any record. Do not mention any
       |identifier that is not listed under allowedIdentifiers.
       |Answer with one JSON object that follows schema ${AdjudicationSchema.SchemaId} exactly:
       |{"schemaVersion":1,"candidateId":...,"leftRecordId":...,"rightRecordId":...,
       | "outcome":"accept"|"reject"|"abstain","confidence":0..1,"rationale":"...",
       | "citedIdentifiers":[...]}
       |Abstain when the evidence is insufficient.
       |Evidence (policy ${req.policyVersion}):
       |${req.canonicalJson}
       |""".stripMargin
