package scholarchain.services.api

/** The stable error codes of the REST API (`scholarchain-error.v2`). Each code has exactly one
  * HTTP status. Clients branch on `code`, never on `message`. Messages are fixed text written in
  * this module: they never contain a secret, an API key, a configuration value, a store message,
  * a prompt, or model output.
  */
enum ErrorCode(val wire: String, val status: Int, val retryable: Boolean):
  // ---- 400: the request is malformed ----
  case InvalidJson extends ErrorCode("INVALID_JSON", 400, false)
  case InvalidRequest extends ErrorCode("INVALID_REQUEST", 400, false)
  case InvalidParameter extends ErrorCode("INVALID_PARAMETER", 400, false)
  case InvalidId extends ErrorCode("INVALID_ID", 400, false)
  case InvalidIdempotencyKey extends ErrorCode("INVALID_IDEMPOTENCY_KEY", 400, false)
  case InvalidCursor extends ErrorCode("INVALID_CURSOR", 400, false)
  case EdgeTypeNotAllowed extends ErrorCode("EDGE_TYPE_NOT_ALLOWED", 400, false)

  /** The query string has malformed percent-encoding (review CR-05). */
  case InvalidQuery extends ErrorCode("INVALID_QUERY", 400, false)

  // ---- 401: authentication ----
  case Unauthorized extends ErrorCode("UNAUTHORIZED", 401, false)

  // ---- 404 / 405: resources and routes ----
  case NotFound extends ErrorCode("NOT_FOUND", 404, false)
  case JobNotFound extends ErrorCode("JOB_NOT_FOUND", 404, false)
  case QueryNotFound extends ErrorCode("QUERY_NOT_FOUND", 404, false)
  case EvidenceNotFound extends ErrorCode("EVIDENCE_NOT_FOUND", 404, false)
  case NodeNotFound extends ErrorCode("NODE_NOT_FOUND", 404, false)
  case MethodNotAllowed extends ErrorCode("METHOD_NOT_ALLOWED", 405, false)

  // ---- 409: state conflicts ----
  case IdempotencyKeyConflict extends ErrorCode("IDEMPOTENCY_KEY_CONFLICT", 409, false)
  case RequestIdReused extends ErrorCode("REQUEST_ID_REUSED", 409, true)
  case QueryNotFinished extends ErrorCode("QUERY_NOT_FINISHED", 409, true)

  // ---- 410: an idempotent result that is no longer held ----
  case IdempotencyResultExpired extends ErrorCode("IDEMPOTENCY_RESULT_EXPIRED", 410, false)

  // ---- 413 / 415 / 422: content ----
  case PayloadTooLarge extends ErrorCode("PAYLOAD_TOO_LARGE", 413, false)
  case UnsupportedMediaType extends ErrorCode("UNSUPPORTED_MEDIA_TYPE", 415, false)
  case UnsupportedConstraint extends ErrorCode("UNSUPPORTED_CONSTRAINT", 422, false)
  case GraphQueryUnsupported extends ErrorCode("GRAPH_QUERY_UNSUPPORTED", 422, false)

  // ---- 5xx: the service or a dependency ----
  case InternalError extends ErrorCode("INTERNAL_ERROR", 500, false)
  case WorkflowFailed extends ErrorCode("WORKFLOW_FAILED", 500, false)
  case DownstreamFailure extends ErrorCode("DOWNSTREAM_FAILURE", 502, true)
  case CircuitOpen extends ErrorCode("CIRCUIT_OPEN", 503, true)
  case JobQueueFull extends ErrorCode("JOB_QUEUE_FULL", 503, true)
  // Too many graph reads, HTTP requests or idempotency records in progress.
  case CapacityExhausted extends ErrorCode("CAPACITY_EXHAUSTED", 503, true)
  case AuditUnavailable extends ErrorCode("AUDIT_UNAVAILABLE", 503, true)
  case AuthUnavailable extends ErrorCode("AUTH_UNAVAILABLE", 503, true)
  case NotReady extends ErrorCode("NOT_READY", 503, true)
  case WorkflowDeadlineExceeded extends ErrorCode("WORKFLOW_DEADLINE_EXCEEDED", 504, true)
  case JobTimeout extends ErrorCode("JOB_TIMEOUT", 504, true)
  case GraphTimeout extends ErrorCode("GRAPH_TIMEOUT", 504, true)

object ErrorCode:
  def fromWire(s: String): Option[ErrorCode] = values.find(_.wire == s)

/** One typed API error. `details` holds only structural values (codes, counts, IDs this service
  * generated, sanitised field names); never request text, store text or secrets.
  */
final case class ApiError(
    code: ErrorCode,
    message: String,
    details: ujson.Obj = ujson.Obj(),
    retryAfterSeconds: Option[Long] = None
):
  def status: Int = code.status

  /** The error body. `traceId` equals the response's `X-Trace-Id`: the router stamps both IDs of
    * the exchange onto every error body it sends, whichever path produced the error.
    */
  def toJson(requestId: String, traceId: String): ujson.Obj =
    ujson.Obj(
      "error" -> ujson.Obj(
        "schemaVersion" -> ApiError.SchemaVersion,
        "code" -> code.wire,
        "status" -> code.status,
        "message" -> message,
        "retryable" -> code.retryable,
        "requestId" -> requestId,
        "traceId" -> traceId,
        "details" -> details
      )
    )

object ApiError:
  /** v2 (Phase 10 gate round): adds the required `traceId` field. v1 had no trace ID,
    * so a v1 reader that rejects unknown fields would refuse v2; hence the major bump.
    */
  val SchemaVersion: String = "scholarchain-error.v2"

  /** A field or key name is echoed only when it is short and plainly an identifier. */
  private val SafeName = "^[A-Za-z][A-Za-z0-9_-]{0,39}$".r

  def safeName(s: String): String = if s != null && SafeName.matches(s) then s else "(not shown)"
