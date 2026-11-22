package scholarchain.rag.workflow

import scholarchain.core.ids.{Normalization, ResearcherId}
import scholarchain.core.model.TimeWindow

import java.util.Locale
import scala.util.Try

/** The allowlisted operations a plan may request. Each one maps to a fixed set of bounded reads
  * (see [[CollaborationWorkflow]]); no operation carries query text, and nothing in a plan is ever
  * turned into Cypher or an AWS request.
  */
enum PlanOperation(val wire: String):
  /** Rank researchers by one exact stored metric (`rankingMetric`). */
  case ResearcherRanking extends PlanOperation("researcher-ranking")

  /** Largest team (most coauthors on one paper) of the named researchers. */
  case MaximumTeamSize extends PlanOperation("maximum-team-size")

  /** Exact stored collaboration metrics of the named researchers. */
  case MetricLookup extends PlanOperation("metric-lookup")

  /** Direct coauthors of one named researcher. */
  case DirectCoauthors extends PlanOperation("direct-coauthors")

  /** Shortest coauthorship path between exactly two named researchers. */
  case ShortestPath extends PlanOperation("shortest-path")

  /** Connected component of the named researchers. */
  case ComponentLookup extends PlanOperation("component-lookup")

  /** Community membership and size of the named researchers, and how their communities relate. */
  case CommunityComparison extends PlanOperation("community-comparison")

  /** Bridge measures of the named researchers, or the top bridges when none is named. */
  case BridgeRanking extends PlanOperation("bridge-ranking")

  /** The same metrics in two or more windows. */
  case TemporalComparison extends PlanOperation("temporal-comparison")

  /** Restrict semantic context (and rankings) to a topic. */
  case TopicFilter extends PlanOperation("topic-filter")

  /** Restrict semantic context (and rankings) to an institution. */
  case InstitutionFilter extends PlanOperation("institution-filter")

  /** Descriptive context from the vector indexes. Never a source of numbers or edges. */
  case SemanticExplanation extends PlanOperation("semantic-explanation")

object PlanOperation:
  def fromWire(s: String): Option[PlanOperation] = values.find(_.wire == s)

/** The exact stored metrics a ranking may use. `BridgeParticipation` is the participation
  * coefficient of the Phase 6 `researcher_bridge` table, available only when a bridge reader is
  * wired (see [[BridgeReader]]).
  */
enum RankingMetric(val wire: String):
  case PublicationCount extends RankingMetric("publication-count")
  case DistinctCoauthorCount extends RankingMetric("distinct-coauthor-count")
  case TotalCoauthorOccurrences extends RankingMetric("total-coauthor-occurrences")
  case AverageTeamSize extends RankingMetric("average-team-size")
  case MaximumTeamSize extends RankingMetric("maximum-team-size")
  case WeightedDegree extends RankingMetric("weighted-degree")
  case Coreness extends RankingMetric("coreness")
  case BridgeParticipation extends RankingMetric("bridge-participation")

object RankingMetric:
  def fromWire(s: String): Option[RankingMetric] = values.find(_.wire == s)

/** A typed collaboration query plan (`collab-query-plan.v1`).
  *
  *   - `researcherNames`: names (or `res:` IDs) exactly as they appear in the question.
  *   - `windows`: explicit year windows; empty means the baseline window.
  *   - `topic`, `venue`, `institution`: filter text exactly as it appears in the question.
  */
final case class CollaborationPlan(
    schemaVersion: String,
    question: String,
    operations: Seq[PlanOperation],
    researcherNames: Seq[String],
    windows: Seq[TimeWindow],
    topic: Option[String],
    venue: Option[String],
    institution: Option[String],
    rankingMetric: Option[RankingMetric],
    limit: Int
):
  def has(op: PlanOperation): Boolean = operations.contains(op)

  /** The windows to read: the explicit ones, or the baseline. */
  def effectiveWindows: Seq[TimeWindow] =
    if windows.isEmpty then Seq(PlanParser.BaselineWindow) else windows

  def toJson: ujson.Obj = ujson.Obj(
    "schemaVersion" -> schemaVersion,
    "operations" -> ujson.Arr.from(operations.map(o => ujson.Str(o.wire))),
    "researcherNames" -> ujson.Arr.from(researcherNames.map(ujson.Str(_))),
    "windows" -> ujson.Arr.from(
      windows.map(w => ujson.Obj("startYear" -> w.startYear, "endYear" -> w.endYear))
    ),
    "topic" -> topic.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "venue" -> venue.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "institution" -> institution.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "rankingMetric" -> rankingMetric.fold[ujson.Value](ujson.Null)(m => ujson.Str(m.wire)),
    "limit" -> limit
  )

  /** The plan as the audit stores it (`collab-audit.v2`, fix round 4, minor 2): the same fields,
    * except that every researcher name, the topic, the venue and the institution are replaced by
    * [[AuditRecord.textSha256]] of their normalised text, under `...Sha256` keys. Operations,
    * windows, the ranking metric and the limit are allowlisted values and stay as they are.
    */
  def auditJson: ujson.Obj =
    def hashed(o: Option[String]): ujson.Value =
      o.fold[ujson.Value](ujson.Null)(s => ujson.Str(AuditRecord.textSha256(s)))
    ujson.Obj(
      "schemaVersion" -> schemaVersion,
      "operations" -> ujson.Arr.from(operations.map(o => ujson.Str(o.wire))),
      "researcherNameSha256" -> ujson.Arr.from(
        researcherNames.map(n => ujson.Str(AuditRecord.textSha256(n)))
      ),
      "windows" -> ujson.Arr.from(
        windows.map(w => ujson.Obj("startYear" -> w.startYear, "endYear" -> w.endYear))
      ),
      "topicSha256" -> hashed(topic),
      "venueSha256" -> hashed(venue),
      "institutionSha256" -> hashed(institution),
      "rankingMetric" -> rankingMetric.fold[ujson.Value](ujson.Null)(m => ujson.Str(m.wire)),
      "limit" -> limit
    )

/** Parses and validates the planner model's JSON against `collab-query-plan.v1`.
  *
  * The model output is untrusted. A plan is accepted only if:
  *   - it is exactly one JSON object (a surrounding Markdown code fence is tolerated) with only the
  *     schema's keys: an unknown key (for example `cypher`, `query`, `reasoning`) is refused;
  *   - `schemaVersion` is `collab-query-plan.v1`;
  *   - `operations` holds 1 to [[MaxOperations]] distinct allowlisted operation names;
  *   - every researcher name, topic, venue, and institution occurs in the question (after person or
  *     text normalisation), so a model cannot introduce an entity the user did not ask about, and
  *     text inside the question cannot be turned into an operation;
  *   - every window year occurs in the question as a four-digit year, with `startYear <= endYear`,
  *     inside [[MinYear]] to [[MaxYear]];
  *   - operation arity holds (a shortest path names exactly two researchers, a temporal comparison
  *     has at least two windows, a topic filter has a topic, ...);
  *   - `limit` is in `[1, MaxLimit]` (default [[DefaultLimit]] when null).
  */
object PlanParser:
  val MaxOperations: Int = 4
  val MaxNames: Int = 4
  val MaxWindows: Int = 3
  val MaxLimit: Int = 25
  val DefaultLimit: Int = 10
  val MaxFilterChars: Int = 200
  val MinYear: Int = 1900
  val MaxYear: Int = 2027
  val BaselineWindow: TimeWindow = TimeWindow(1000, 2027)

  val AllowedKeys: Set[String] = Set(
    "schemaVersion",
    "operations",
    "researcherNames",
    "windows",
    "topic",
    "venue",
    "institution",
    "rankingMetric",
    "limit"
  )

  private val Year = "(?<![0-9])([12][0-9]{3})(?![0-9])".r

  /** Strips one surrounding Markdown code fence, if present. */
  def unfence(raw: String): String =
    val t = raw.strip()
    if t.startsWith("```") && t.endsWith("```") && t.length >= 6 then
      val inner = t.substring(3, t.length - 3)
      val body = if inner.startsWith("json") then inner.substring(4) else inner
      body.strip()
    else t

  /** The JSON object of a model reply, or why it is not one. */
  def jsonObject(raw: String): Either[List[String], ujson.Obj] =
    Try(ujson.read(unfence(raw))).toOption match
      case Some(o: ujson.Obj) => Right(o)
      case Some(_) => Left(List("output must be one JSON object"))
      case None => Left(List("output is not valid JSON"))

  /** Normalised text used for "occurs in the question" checks. */
  def folded(s: String): String =
    Normalization.personName(s).getOrElse(s.toLowerCase(Locale.ROOT).strip())

  def occursIn(question: String, fragment: String): Boolean =
    val q = s" ${folded(question)} "
    val f = folded(fragment)
    // `Alice Smith's` folds to `alice smiths` (apostrophes are removed), so a possessive counts.
    f.nonEmpty && (q.contains(s" $f ") || q.contains(s" ${f}s "))

  def parse(question: String, raw: String): Either[List[String], CollaborationPlan] =
    jsonObject(raw).flatMap(o => fromJson(question, o))

  private def strOpt(o: ujson.Obj, key: String, errors: collection.mutable.ListBuffer[String]) =
    o.value.get(key) match
      case None | Some(ujson.Null) => None
      case Some(ujson.Str(s)) if s.isBlank => None
      case Some(ujson.Str(s)) => Some(s.strip())
      case Some(_) =>
        errors += s"$key must be a string or null"
        None

  def fromJson(question: String, o: ujson.Obj): Either[List[String], CollaborationPlan] =
    val errors = collection.mutable.ListBuffer.empty[String]
    val unknown = o.value.keySet.toSet -- AllowedKeys
    if unknown.nonEmpty then errors += s"${unknown.size} key(s) outside the schema"
    o.value.get("schemaVersion") match
      case Some(ujson.Str(WorkflowVersions.QueryPlanSchema)) => ()
      case _ => errors += s"schemaVersion must be ${WorkflowVersions.QueryPlanSchema}"

    val ops: Seq[PlanOperation] = o.value.get("operations") match
      case Some(ujson.Arr(xs)) =>
        val parsed = xs.toSeq.zipWithIndex.map {
          case (ujson.Str(s), i) =>
            PlanOperation.fromWire(s).orElse {
              errors += s"operations[$i] is not allowlisted"; None
            }
          case (_, i) => errors += s"operations[$i] must be a string"; None
        }
        val ok = parsed.flatten
        if ok.isEmpty && errors.isEmpty then errors += "operations must not be empty"
        if ok.size > MaxOperations then errors += s"at most $MaxOperations operations"
        if ok.distinct.size != ok.size then errors += "operations must be distinct"
        ok
      case _ => errors += "operations must be an array"; Nil

    val names: Seq[String] = o.value.get("researcherNames") match
      case Some(ujson.Arr(xs)) =>
        val ns = xs.toSeq.flatMap {
          case ujson.Str(s) if !s.isBlank => Some(s.strip())
          case _ => errors += "researcherNames must be non-blank strings"; None
        }
        if ns.size > MaxNames then errors += s"at most $MaxNames researcher names"
        ns.zipWithIndex.foreach { (n, i) =>
          val isId = ResearcherId.parse(n).isRight
          if n.length > MaxFilterChars then
            errors += s"researcherNames[$i] is longer than $MaxFilterChars characters"
          else if isId && !question.contains(n) then
            errors += s"researcherNames[$i] (an ID) does not occur in the question"
          else if !isId && !occursIn(question, n) then
            errors += s"researcherNames[$i] does not occur in the question"
        }
        if ns.map(folded).distinct.size != ns.size then
          errors += "researcher names must be distinct"
        ns
      case None | Some(ujson.Null) => Nil
      case _ => errors += "researcherNames must be an array"; Nil

    val yearsInQuestion = Year.findAllMatchIn(question).map(_.group(1).toInt).toSet
    val windows: Seq[TimeWindow] = o.value.get("windows") match
      case Some(ujson.Arr(xs)) =>
        val ws = xs.toSeq.zipWithIndex.flatMap {
          case (w: ujson.Obj, i) =>
            val extra = w.value.keySet.toSet -- Set("startYear", "endYear")
            if extra.nonEmpty then errors += s"windows[$i] has key(s) outside the schema"
            (w.value.get("startYear"), w.value.get("endYear")) match
              case (Some(ujson.Num(a)), Some(ujson.Num(b))) if a.isWhole && b.isWhole =>
                val (s, e) = (a.toInt, b.toInt)
                if s > e then errors += s"windows[$i]: startYear after endYear"
                if s < MinYear || e > MaxYear then
                  errors += s"windows[$i] outside $MinYear-$MaxYear"
                if !yearsInQuestion(s) || !yearsInQuestion(e) then
                  errors += s"windows[$i]: years must occur in the question"
                Some(TimeWindow(s, e))
              case _ => errors += s"windows[$i]: years must be integers"; None
          case (_, i) => errors += s"windows[$i] must be an object"; None
        }
        if ws.size > MaxWindows then errors += s"at most $MaxWindows windows"
        if ws.distinct.size != ws.size then errors += "windows must be distinct"
        ws
      case None | Some(ujson.Null) => Nil
      case _ => errors += "windows must be an array"; Nil

    def filter(key: String): Option[String] =
      strOpt(o, key, errors).flatMap { v =>
        if v.length > MaxFilterChars then
          errors += s"$key is longer than $MaxFilterChars characters"; None
        else if !occursIn(question, v) then
          errors += s"$key does not occur in the question"; None
        else Some(v)
      }
    val topic = filter("topic")
    val venue = filter("venue")
    val institution = filter("institution")

    val metric: Option[RankingMetric] = strOpt(o, "rankingMetric", errors).flatMap { m =>
      RankingMetric.fromWire(m).orElse {
        errors += "rankingMetric is not allowlisted"; None
      }
    }

    val limit: Int = o.value.get("limit") match
      case None | Some(ujson.Null) => DefaultLimit
      case Some(ujson.Num(n)) if n.isWhole && n >= 1 && n <= MaxLimit => n.toInt
      case _ => errors += s"limit must be an integer in [1, $MaxLimit]"; DefaultLimit

    // Arity rules.
    def need(op: PlanOperation, ok: Boolean, msg: String): Unit =
      if ops.contains(op) && !ok then errors += s"${op.wire}: $msg"
    need(PlanOperation.ShortestPath, names.size == 2, "needs exactly two researchers")
    need(PlanOperation.DirectCoauthors, names.size == 1, "needs exactly one researcher")
    need(PlanOperation.MaximumTeamSize, names.nonEmpty, "needs at least one researcher")
    need(PlanOperation.MetricLookup, names.nonEmpty, "needs at least one researcher")
    need(PlanOperation.ComponentLookup, names.nonEmpty, "needs at least one researcher")
    need(PlanOperation.CommunityComparison, names.nonEmpty, "needs at least one researcher")
    need(PlanOperation.TemporalComparison, windows.size >= 2, "needs at least two windows")
    need(PlanOperation.TemporalComparison, names.nonEmpty, "needs at least one researcher")
    need(PlanOperation.TopicFilter, topic.isDefined, "needs a topic")
    need(PlanOperation.InstitutionFilter, institution.isDefined, "needs an institution")
    need(PlanOperation.ResearcherRanking, metric.isDefined, "needs a rankingMetric")
    if metric.isDefined && !ops.exists(o =>
        o == PlanOperation.ResearcherRanking || o == PlanOperation.BridgeRanking
      )
    then errors += "rankingMetric is only allowed with researcher-ranking or bridge-ranking"

    if errors.nonEmpty then Left(errors.toList.distinct)
    else
      Right(
        CollaborationPlan(
          WorkflowVersions.QueryPlanSchema,
          question,
          ops,
          names,
          windows,
          topic,
          venue,
          institution,
          if ops.contains(PlanOperation.BridgeRanking) && metric.isEmpty then
            Some(RankingMetric.BridgeParticipation)
          else metric,
          limit
        )
      )
