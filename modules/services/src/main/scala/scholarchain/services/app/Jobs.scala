package scholarchain.services.app

import scholarchain.rag.workflow.{AbstentionReason, WorkflowRequest, WorkflowResponse}
import scholarchain.services.api.{ApiError, ErrorCode}

import java.time.Instant
import java.util.concurrent.{CompletableFuture, TimeUnit, TimeoutException}

/** Port: runs one Graph-RAG query. Production: [[WorkflowQueryRunner]] over rag's
  * `CollaborationWorkflow`; tests pass fakes.
  */
trait QueryRunner:
  def run(request: WorkflowRequest): WorkflowResponse

  /** The longest question the workflow accepts (its token budget's `maxQuestionChars`). */
  def maxQuestionChars: Int

/** States of a query job. Terminal: succeeded, failed, timed-out. */
enum JobState(val wire: String, val terminal: Boolean):
  case Queued extends JobState("QUEUED", false)
  case Running extends JobState("RUNNING", false)
  case Succeeded extends JobState("SUCCEEDED", true)
  case Failed extends JobState("FAILED", true)
  case TimedOut extends JobState("TIMED_OUT", true)

/** The result of a finished job. A failure may still carry the workflow response (for the explain
  * route: audit fields only), never shown as an answer.
  */
enum JobOutcome:
  case Succeeded(response: WorkflowResponse)
  case Failed(error: ApiError, response: Option[WorkflowResponse])

/** How a workflow response maps onto the API, and whether it counts against the query breaker.
  *
  * The workflow always returns a response. ANSWERED and every content abstention (identity,
  * evidence, verification, plan, budget) are answers: 200, breaker success. The infrastructure
  * abstentions are errors with their own code, and all but `REQUEST_ID_REUSED` count as
  * downstream failures:
  *   - `REQUEST_ID_REUSED` -> 409 `REQUEST_ID_REUSED` (the audit already holds this query ID);
  *   - `AUDIT_UNAVAILABLE` -> 503 `AUDIT_UNAVAILABLE` (no answer is served without its audit);
  *   - `STORE_FAILURE` -> 502 `DOWNSTREAM_FAILURE` (a store or the model credential failed);
  *   - `DEADLINE_EXCEEDED` -> 504 `WORKFLOW_DEADLINE_EXCEEDED`.
  */
object Outcomes:
  def classify(r: WorkflowResponse): (JobOutcome, Boolean) =
    def failed(code: ErrorCode, message: String, downstream: Boolean) =
      val reason = r.abstention.fold("")(_.reason.wire)
      val details = ujson.Obj(
        "queryId" -> r.requestId,
        "abstentionReason" -> reason,
        "auditWritten" -> r.auditWritten
      )
      (JobOutcome.Failed(ApiError(code, message, details), Some(r)), downstream)
    r.abstention.map(_.reason) match
      case Some(AbstentionReason.RequestIdReused) =>
        failed(
          ErrorCode.RequestIdReused,
          "the query ID was already audited for a different request; send the request again " +
            "(a new query ID is generated)",
          downstream = false
        )
      case Some(AbstentionReason.AuditUnavailable) =>
        failed(
          ErrorCode.AuditUnavailable,
          "the answer could not be recorded for audit, so no answer is served",
          downstream = true
        )
      case Some(AbstentionReason.StoreFailure) =>
        failed(
          ErrorCode.DownstreamFailure,
          "a store or model dependency failed while answering",
          downstream = true
        )
      case Some(AbstentionReason.DeadlineExceeded) =>
        failed(
          ErrorCode.WorkflowDeadlineExceeded,
          "the workflow reached its deadline before an answer could be verified",
          downstream = true
        )
      case _ => (JobOutcome.Succeeded(r), false)

/** One query job. State changes are serialised; the first terminal transition wins, so a late
  * workflow result after a timeout is discarded.
  */
final class Job(
    val jobId: String,
    val queryId: String,
    val question: String,
    val includeDatasetExcerpts: Boolean,
    val createdAt: Instant,
    val createdMonotonic: Long
):
  private var st: JobState = JobState.Queued
  private var started: Option[Instant] = None
  private var finished: Option[Instant] = None
  private var finishedMono: Option[Long] = None
  private var out: Option[JobOutcome] = None
  private val done = CompletableFuture[JobOutcome]()

  def state: JobState = synchronized(st)
  def startedAt: Option[Instant] = synchronized(started)
  def finishedAt: Option[Instant] = synchronized(finished)
  def finishedMonotonic: Option[Long] = synchronized(finishedMono)
  def outcome: Option[JobOutcome] = synchronized(out)

  /** The current stage: `queued`, `workflow` (running) or `completed`. */
  def stage: String = state match
    case JobState.Queued => "queued"
    case JobState.Running => "workflow"
    case _ => "completed"

  /** The thread running the workflow, while it runs (only for the timeout interrupt). */
  private var worker: Option[Thread] = None

  /** The circuit-breaker admission of this job (review m-5: only this job resolves it). */
  @volatile private[app] var permit: Option[BreakerPermit] = None

  /** The timeout watchdog, cancelled when the job finishes (review m-3). */
  @volatile private[app] var timer: Option[java.util.concurrent.ScheduledFuture[?]] = None

  /** The queued task, removed from the executor's queue on a queued timeout (review m-4). */
  @volatile private[app] var task: Option[Runnable] = None

  /** Queued to running on `thread`; `false` when the job is already terminal (timed out). */
  private[app] def start(at: Instant, thread: Thread): Boolean = synchronized {
    if st == JobState.Queued && !claimed then
      st = JobState.Running
      started = Some(at)
      worker = Some(thread)
      true
    else false
  }

  /** The workflow call returned or threw. After this no interrupt is sent to the thread, which
    * then clears any interrupt already delivered (both under this job's lock), so a late timeout
    * can never interrupt the next job on the same thread.
    */
  private[app] def detach(): Unit = synchronized { worker = None }

  private[app] def interruptWorker(): Unit = synchronized { worker.foreach(_.interrupt()) }

  /** Set by the first terminal transition, before its outcome is visible. */
  private var claimed = false

  /** Phase one of the terminal transition (review MAJOR-2): the first caller wins and gets the
    * previous state; every later caller (for example a workflow result after the timeout won)
    * gets `None` and must do nothing. The job stays QUEUED or RUNNING to readers until
    * [[publish]], so the winner can first index everything a client may read after the job turns
    * terminal (the evidence of a succeeded job).
    */
  private[app] def claim(): Option[JobState] = synchronized {
    if claimed || st.terminal then None
    else
      claimed = true
      Some(st)
  }

  /** Phase two: the terminal state and outcome become visible. Only after [[claim]] won. */
  private[app] def publish(s: JobState, o: JobOutcome, at: Instant, mono: Long): Unit =
    synchronized {
      require(claimed && !st.terminal, "publish needs a won claim")
      st = s
      out = Some(o)
      finished = Some(at)
      finishedMono = Some(mono)
    }

  /** [[claim]] then [[publish]] at once (nothing to index in between). */
  private[app] def finish(s: JobState, o: JobOutcome, at: Instant, mono: Long): Option[JobState] =
    val previous = claim()
    previous.foreach(_ => publish(s, o, at, mono))
    previous

  private[app] def signal(): Unit = outcome.foreach(done.complete)

  /** Waits up to `millis` for the outcome. */
  def await(millis: Long): Option[JobOutcome] =
    if millis <= 0 then outcome
    else
      try Some(done.get(millis, TimeUnit.MILLISECONDS))
      catch
        case _: TimeoutException => None
        case _: InterruptedException =>
          Thread.currentThread().interrupt()
          None
