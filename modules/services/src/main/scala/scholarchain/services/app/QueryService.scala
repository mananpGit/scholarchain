package scholarchain.services.app

import scholarchain.rag.workflow.{
  CollaborationWorkflow,
  WorkflowRequest,
  WorkflowResponse,
  WorkflowSettings
}
import scholarchain.services.api.{ApiError, ErrorCode}
import scholarchain.services.http.ApiResponse

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction}
import java.nio.charset.StandardCharsets.UTF_8

/** The production [[QueryRunner]]: rag's workflow with settings built from the loaded
  * `RequestPathConfig` (`WorkflowSettings.forRequestPath`).
  */
final class WorkflowQueryRunner(workflow: CollaborationWorkflow, settings: WorkflowSettings)
    extends QueryRunner:
  def run(request: WorkflowRequest): WorkflowResponse = workflow.run(request)
  def maxQuestionChars: Int = settings.budget.maxQuestionChars

/** How long `POST /v1/query` waits: `auto` waits up to the sync window, `async` returns a job
  * reference at once.
  */
enum QueryMode(val wire: String):
  case Auto extends QueryMode("auto")
  case Async extends QueryMode("async")

/** A validated `POST /v1/query` body (`scholarchain-query-request.v1`):
  *
  * {{{
  * {"question": "How many publications does Ada Graphwell have?",
  *  "mode": "auto",                    // optional: auto (default) | async
  *  "includeDatasetExcerpts": false,   // optional, default false
  *  "constraints": {}}                 // optional; no constraint is supported in v1
  * }}}
  *
  * The v1 workflow reads every constraint (researchers, windows, topic, institution, ranking)
  * from the question text through its allowlisted planner, so a structured constraint would be
  * silently ignored; any key in `constraints` is refused with 422 `UNSUPPORTED_CONSTRAINT`
  * instead. Unknown top-level fields are refused (400). The body has no request, query or trace
  * ID: those are server-generated.
  */
final case class QueryRequest(
    question: String,
    mode: QueryMode,
    includeDatasetExcerpts: Boolean,
    fingerprint: String
)

object QueryRequest:
  val SchemaVersion: String = "scholarchain-query-request.v1"
  val Fields: Set[String] = Set("question", "mode", "includeDatasetExcerpts", "constraints")
  val SupportedConstraints: Seq[String] = Nil

  /** Deepest JSON nesting accepted; checked before parsing. */
  val MaxDepth: Int = 16

  private def invalid(msg: String, details: ujson.Obj = ujson.Obj()) =
    Left(ApiError(ErrorCode.InvalidRequest, msg, details))

  /** Strict UTF-8 text of the body. */
  def utf8(body: Array[Byte]): Option[String] =
    try
      Some(
        UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(body))
          .toString
      )
    catch case _: CharacterCodingException => None

  /** Nesting depth of `[` and `{` outside strings. */
  def depth(s: String): Int =
    var d = 0
    var max = 0
    var inStr = false
    var esc = false
    var i = 0
    while i < s.length do
      val c = s.charAt(i)
      if inStr then
        if esc then esc = false
        else if c == '\\' then esc = true
        else if c == '"' then inStr = false
      else if c == '"' then inStr = true
      else if c == '[' || c == '{' then
        d += 1
        if d > max then max = d
      else if c == ']' || c == '}' then d -= 1
      i += 1
    max

  /** Parses JSON text into a value; every failure is `INVALID_JSON` with fixed text. */
  def json(body: Array[Byte]): Either[ApiError, ujson.Value] =
    def bad(msg: String) = Left(ApiError(ErrorCode.InvalidJson, msg))
    utf8(body) match
      case None => bad("the body is not valid UTF-8")
      case Some(text) if text.isBlank => bad("the body is empty; a JSON object is required")
      case Some(text) if depth(text) > MaxDepth =>
        bad(s"the JSON nesting is deeper than $MaxDepth levels")
      case Some(text) =>
        try Right(ujson.read(text))
        catch case scala.util.control.NonFatal(_) => bad("the body is not valid JSON")

  def parse(body: Array[Byte], maxQuestionChars: Int): Either[ApiError, QueryRequest] =
    json(body).flatMap {
      case o: ujson.Obj =>
        val unknown = o.value.keys.filterNot(Fields).toSeq.sorted
        if unknown.nonEmpty then
          invalid(
            "the body has unknown fields",
            ujson.Obj(
              "unknownFields" -> ujson.Arr.from(unknown.map(k => ujson.Str(ApiError.safeName(k))))
            )
          )
        else
          val question = o.value.get("question") match
            case Some(ujson.Str(q)) if q.isBlank => invalid("question must not be blank")
            case Some(ujson.Str(q)) if q.length > maxQuestionChars =>
              invalid(
                s"question must be at most $maxQuestionChars characters",
                ujson.Obj("maxQuestionChars" -> maxQuestionChars)
              )
            case Some(ujson.Str(q)) => Right(q)
            case Some(_) => invalid("question must be a string")
            case None => invalid("question is required")
          val mode = o.value.get("mode") match
            case None | Some(ujson.Null) => Right(QueryMode.Auto)
            case Some(ujson.Str(m)) =>
              QueryMode.values
                .find(_.wire == m)
                .toRight(
                  ApiError(ErrorCode.InvalidRequest, "mode must be auto or async")
                )
            case Some(_) => invalid("mode must be a string")
          val excerpts = o.value.get("includeDatasetExcerpts") match
            case None | Some(ujson.Null) => Right(false)
            case Some(ujson.Bool(b)) => Right(b)
            case Some(_) => invalid("includeDatasetExcerpts must be a boolean")
          val constraints: Either[ApiError, Unit] = o.value.get("constraints") match
            case None | Some(ujson.Null) => Right(())
            case Some(c: ujson.Obj) if c.value.isEmpty => Right(())
            case Some(c: ujson.Obj) =>
              Left(
                ApiError(
                  ErrorCode.UnsupportedConstraint,
                  "structured query constraints are not supported in v1; state researchers, " +
                    "time windows, topics and institutions in the question",
                  ujson.Obj(
                    "unsupported" -> ujson.Arr.from(
                      c.value.keys.toSeq.sorted.map(k => ujson.Str(ApiError.safeName(k)))
                    ),
                    "supported" -> ujson.Arr.from(SupportedConstraints.map(ujson.Str(_)))
                  )
                )
              )
            case Some(_) => invalid("constraints must be an object")
          for
            q <- question
            m <- mode
            x <- excerpts
            _ <- constraints
          yield
            // The fingerprint covers the normalised request (defaults filled in), so the same
            // request written with other whitespace, key order or explicit defaults matches.
            val normalised = ujson.Obj(
              "question" -> q,
              "mode" -> m.wire,
              "includeDatasetExcerpts" -> x
            )
            QueryRequest(q, m, x, IdempotencyStore.fingerprint(normalised))
      case _ => invalid("the body must be a JSON object")
    }

/** A job accepted by [[QueryService.submit]]; `replayed` when an `Idempotency-Key` matched. */
final case class Submitted(job: Job, replayed: Boolean)

/** The query application service: validation, idempotency, the query breaker, the bounded job
  * executor, and the evidence index fed by succeeded jobs. Routes only translate HTTP.
  *
  * `runner = None` means the runtime could not build the workflow (for example the snapshot did
  * not load); every query is then refused with 503 `NOT_READY`.
  */
final class QueryService(
    runner: Option[QueryRunner],
    val registry: JobRegistry,
    idempotency: IdempotencyStore,
    val breaker: CircuitBreaker,
    evidence: EvidenceIndex,
    ids: IdGenerator,
    clock: ServiceClock,
    val syncWindowMillis: Long,
    requestTimeoutMillis: Long,
    maxConcurrent: Int,
    queueCapacity: Int,
    metrics: Metrics,
    val audit: AuditWiring = AuditWiring.Wired
):
  private val noRunner: QueryRunner = new QueryRunner:
    def run(request: WorkflowRequest): WorkflowResponse =
      throw IllegalStateException("no workflow")
    def maxQuestionChars: Int = 1

  val executor: JobExecutor = JobExecutor(
    maxConcurrent,
    queueCapacity,
    requestTimeoutMillis,
    runner.getOrElse(noRunner),
    clock,
    (job, state, outcome, signal) =>
      // Runs before `state` is visible (review MAJOR-2): a client that sees SUCCEEDED can read
      // the job's evidence. Only the winning transition reports, so a workflow result that loses
      // to the timeout indexes nothing.
      outcome match
        case JobOutcome.Succeeded(r) => r.bundle.foreach(b => evidence.add(job.queryId, b))
        case _ => ()
      // Only this job's own admission is resolved (review m-5).
      job.permit.foreach(p =>
        signal match
          case BreakerSignal.Failure => p.failure()
          case BreakerSignal.Success => p.success()
          case BreakerSignal.Neutral => p.release()
      )
      metrics.inc("scholarchain_jobs_finished_total", "state" -> state.wire)
  )

  def ready: Boolean = runner.isDefined

  def maxQuestionChars: Int = runner.fold(1)(_.maxQuestionChars)

  def submit(req: QueryRequest, idempotencyKey: Option[String]): Either[ApiError, Submitted] =
    idempotencyKey match
      case Some(k) if !IdempotencyStore.KeyShape.matches(k) =>
        Left(
          ApiError(
            ErrorCode.InvalidIdempotencyKey,
            "Idempotency-Key must be 8 to 128 characters of [A-Za-z0-9_-]"
          )
        )
      case _ if runner.isEmpty =>
        Left(
          ApiError(
            ErrorCode.NotReady,
            "the query workflow is not available on this instance",
            retryAfterSeconds = Some(30)
          )
        )
      case _ if !audit.ready => Left(QueryService.auditRefusal(audit))
      case None => start(req, None)
      case Some(k) =>
        // One lock across lookup, submission and recording (review M1): two concurrent first
        // requests with the same key cannot both miss the record, and a record is written only
        // for a job the executor accepted (m2), so a retry is never handed a refused job.
        submitLock.synchronized {
          idempotency.lookup(k) match
            case Some(rec) if rec.fingerprint != req.fingerprint =>
              Left(
                ApiError(
                  ErrorCode.IdempotencyKeyConflict,
                  "this Idempotency-Key was already used with a different request body"
                )
              )
            case Some(rec) =>
              registry.get(rec.jobId) match
                case Some(job) =>
                  metrics.inc("scholarchain_idempotent_replays_total")
                  Right(Submitted(job, replayed = true))
                case None =>
                  // The record is live but its job was dropped from the bounded registry. The
                  // workflow is never run twice for one key (review m1): the client is told.
                  Left(
                    ApiError(
                      ErrorCode.IdempotencyResultExpired,
                      "the result of this Idempotency-Key is no longer held; send the request " +
                        "with a new key to run it again"
                    )
                  )
            case None if !idempotency.hasRoom =>
              // Live records are never evicted (review m1); a full store refuses new keys.
              Left(
                ApiError(
                  ErrorCode.CapacityExhausted,
                  "too many Idempotency-Key records are held; try again later or without a key",
                  retryAfterSeconds = Some(5)
                )
              )
            case None =>
              start(req, Some(k)).map { s =>
                idempotency.put(k, IdempotencyRecord(req.fingerprint, s.job.jobId)): Unit
                s
              }
        }

  private val submitLock = Object()

  private def start(req: QueryRequest, key: Option[String]): Either[ApiError, Submitted] =
    breaker.tryAcquire() match
      case None =>
        Left(
          ApiError(
            ErrorCode.CircuitOpen,
            "the query dependencies are failing; requests are refused until the circuit closes",
            ujson.Obj("breaker" -> breaker.name),
            Some(breaker.retryAfterSeconds)
          )
        )
      case Some(permit) =>
        val job = Job(
          ids.jobId(),
          ids.queryId(),
          req.question,
          req.includeDatasetExcerpts,
          clock.now(),
          clock.monotonicMillis()
        )
        job.permit = Some(permit)
        if executor.submit(job) then
          // Registered only after the executor accepted it (review m2).
          registry.add(job)
          metrics.inc("scholarchain_jobs_submitted_total")
          Right(Submitted(job, replayed = false))
        else
          permit.release()
          metrics.inc("scholarchain_jobs_rejected_total")
          Left(
            ApiError(
              ErrorCode.JobQueueFull,
              "the query queue is full; try again later",
              ujson.Obj("maxConcurrent" -> maxConcurrent, "queueCapacity" -> queueCapacity),
              Some(5)
            )
          )

  def shutdown(): Unit = executor.shutdown()

object QueryService:
  /** The up-front refusal while no audit store is wired (review MJ-1): no job, no workflow
    * call, no breaker admission.
    */
  def auditRefusal(w: AuditWiring): ApiError =
    ApiError(
      ErrorCode.AuditUnavailable,
      "queries are refused because no audit store is wired; no answer is served without its audit",
      ujson.Obj(
        "auditWiring" -> (w match
          case AuditWiring.NotConfigured => "not-configured"
          case AuditWiring.ConfiguredNotWired(_) => "configured-not-wired"
          case AuditWiring.Wired => "wired")
      ),
      Some(30)
    )

/** JSON views of jobs and query results. */
object QueryViews:
  val ResponseSchema: String = "scholarchain-query-response.v1"
  val JobSchema: String = "scholarchain-job.v1"

  def links(job: Job): ujson.Obj = ujson.Obj(
    "job" -> s"/v1/jobs/${job.jobId}",
    "result" -> s"/v1/jobs/${job.jobId}/result",
    "explain" -> s"/v1/explain/${job.queryId}"
  )

  private def ts(i: Option[java.time.Instant]): ujson.Value =
    i.fold[ujson.Value](ujson.Null)(x => ujson.Str(x.toString))

  def job(job: Job): ujson.Obj =
    val outcome = job.outcome
    val error = outcome match
      case Some(JobOutcome.Failed(e, _)) =>
        ujson.Obj("code" -> e.code.wire, "status" -> e.status, "message" -> e.message)
      case _ => ujson.Null
    val stages = outcome.flatMap {
      case JobOutcome.Succeeded(r) => Some(r)
      case JobOutcome.Failed(_, r) => r
    }
    ujson.Obj(
      "schemaVersion" -> JobSchema,
      "jobId" -> job.jobId,
      "queryId" -> job.queryId,
      "state" -> job.state.wire,
      "stage" -> job.stage,
      "stagesExecuted" -> stages.fold[ujson.Value](ujson.Arr())(r =>
        ujson.Arr.from(r.audit.stageLatencyMillis.map((n, _) => ujson.Str(n)))
      ),
      "createdAt" -> job.createdAt.toString,
      "startedAt" -> ts(job.startedAt),
      "finishedAt" -> ts(job.finishedAt),
      "error" -> error,
      "links" -> links(job)
    )

  def accepted(j: Job, replayed: Boolean): ApiResponse =
    val r = ApiResponse.json(202, job(j)).withHeader("Location", s"/v1/jobs/${j.jobId}")
    if replayed then r.withHeader("Idempotent-Replayed", "true") else r

  /** The response for a job's result: 200 (answer), the job's typed error, or 202 (not done). */
  def result(
      j: Job,
      requestedExcerpts: Boolean,
      excerptsEnabled: Boolean,
      replayed: Boolean,
      requestId: String,
      traceId: String
  ): ApiResponse =
    val r = j.outcome match
      case None => accepted(j, replayed = false)
      case Some(JobOutcome.Failed(e, _)) =>
        ApiResponse.error(
          e.copy(details =
            ujson.Obj.from(
              e.details.value ++ Seq(
                "jobId" -> ujson.Str(j.jobId),
                "queryId" -> ujson.Str(j.queryId)
              )
            )
          ),
          requestId,
          traceId
        )
      case Some(JobOutcome.Succeeded(w)) =>
        val expose = requestedExcerpts && excerptsEnabled
        val (body, report) = DisplayPolicy.workflowResponse(w.toJson, expose)
        ApiResponse.json(
          200,
          ujson.Obj(
            "schemaVersion" -> ResponseSchema,
            "queryId" -> j.queryId,
            "jobId" -> j.jobId,
            "state" -> j.state.wire,
            // rag's evidence-bundle references, unchanged.
            "evidenceBundleId" -> w.bundle.fold[ujson.Value](ujson.Null)(b =>
              ujson.Str(b.bundleId.value)
            ),
            "evidenceIds" -> ujson.Arr.from(
              w.bundle.toSeq.flatMap(_.all.map(e => ujson.Str(e.evidenceId.value)))
            ),
            "result" -> body,
            "display" -> report.toJson(expose, requestedExcerpts, excerptsEnabled),
            "links" -> links(j)
          )
        )
    if replayed then r.withHeader("Idempotent-Replayed", "true") else r
