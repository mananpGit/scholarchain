package scholarchain.storage.dynamodb

import scholarchain.core.ids.*
import scholarchain.core.model.TimeWindow
import scholarchain.core.validation.Checks

/** Storage-level records of the three tables that have no core record. They are storage's own
  * item shapes, not new domain contracts: the domain records they summarise (mentions, researcher
  * metrics, answers) stay in core.
  */

/** One turn of a query session. `sessionId` is 8 to 128 characters of `[A-Za-z0-9_-]`; `turn >= 0`;
  * `createdAt` is a canonical UTC instant; `question` is non-blank and at most 4,096 characters.
  * `answerText` is optional and bounded by the item size guard.
  */
final case class QuerySessionTurn(
    sessionId: String,
    turn: Int,
    createdAt: String,
    question: String,
    bundleId: Option[BundleId],
    answerText: Option[String]
):
  def validate: List[String] =
    val session =
      if sessionId != null && QuerySessionTurn.SessionId.matches(sessionId) then Nil
      else List("sessionId must be 8-128 characters of [A-Za-z0-9_-]")
    val turnRule = if turn < 0 || turn > 999999 then List("turn must be in [0, 999999]") else Nil
    val q =
      if question == null || question.isBlank then List("question must not be blank")
      else if question.length > 4096 then List("question must be at most 4096 characters")
      else Nil
    session ++ turnRule ++ q ++ Checks.instantUtc("createdAt", createdAt).map(_.toString)

object QuerySessionTurn:
  private val SessionId = "^[A-Za-z0-9_-]{8,128}$".r

/** One RESOLVES_TO link (mention to canonical researcher), cached for runtime lookup. A pure
  * function of one `resolves_to` export row and the data version.
  */
final case class EntityLink(
    mentionId: MentionId,
    researcherId: ResearcherId,
    workId: WorkId,
    edgeId: EdgeId,
    resolution: String,
    sourceRunId: RunId,
    dataVersion: Long
)

/** Windowed collaboration metrics of one researcher, cached for bounded runtime lookup. Built from
  * one `researcher_metrics` row (primary role) plus the researcher's community label in the same
  * window.
  */
final case class ResearcherMetricItem(
    researcherId: ResearcherId,
    window: TimeWindow,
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
    componentSize: Long,
    coreness: Option[Int],
    communityId: Option[String],
    coreContractViolation: Boolean,
    flaggedResearcherCount: Long,
    sourceRunId: RunId,
    dataVersion: Long
):
  def validate: List[String] =
    val counts = List(
      "publicationCount" -> publicationCount,
      "distinctCoauthorCount" -> distinctCoauthorCount,
      "totalCoauthorOccurrences" -> totalCoauthorOccurrences,
      "maximumTeamWorkCount" -> maximumTeamWorkCount,
      "componentSize" -> componentSize
    ).collect { case (n, v) if v < 0 => s"$n must be >= 0" }
    val windowErrors = TimeWindow.check(window).map(_.toString)
    val doubles = Checks.finiteNonNegative("averageCoauthorsPerPaper", averageCoauthorsPerPaper) ++
      Checks.finiteNonNegative("weightedDegree", weightedDegree)
    val uri = maximumTeamWorksUri.toList.flatMap(Checks.uri("maximumTeamWorksUri", _))
    val team =
      if maximumTeamWorkCount > 0 && maximumTeamWorksUri.isEmpty then
        List("maximumTeamWorksUri required when maximumTeamWorkCount > 0")
      else Nil
    counts ++ windowErrors ++ (doubles ++ uri).map(_.toString) ++ team ++
      Checks.token("componentId", componentId).map(_.toString)
