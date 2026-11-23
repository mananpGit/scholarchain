package scholarchain.services.http

import scholarchain.services.api.{ApiError, ErrorCode}
import scholarchain.services.app.{
  ApiKeyAuth,
  ApiKeyProvider,
  IdGenerator,
  Metrics,
  ServiceClock,
  SourcePaths
}

import scala.util.control.NonFatal

/** What a handler sees: the request, its path parameters, and the IDs of this exchange. */
final case class RouteContext(
    request: ApiRequest,
    params: Map[String, String],
    requestId: String,
    traceId: String
):
  def param(name: String): String = params(name)

/** One route. `pattern` segments starting with `:` capture a path parameter. */
final case class Route(
    method: String,
    pattern: String,
    authenticated: Boolean,
    handler: RouteContext => ApiResponse
):
  val segments: Vector[String] = pattern.split('/').filter(_.nonEmpty).toVector

  def matchPath(parts: Vector[String]): Option[Map[String, String]] =
    if parts.size != segments.size then None
    else
      val pairs = segments.zip(parts)
      if pairs.forall((s, p) => s.startsWith(":") || s == p) then
        Some(pairs.collect { case (s, p) if s.startsWith(":") => s.drop(1) -> p }.toMap)
      else None

/** Request pipeline shared by every route (thin routes: no application logic here).
  *
  *   1. IDs: a new `X-Request-Id` (server-generated, always returned; a client value is ignored);
  *      the trace ID from a valid `X-Trace-Id`, else from a valid W3C `traceparent`, else new.
  *      A valid `traceparent` is returned unchanged.
  *   2. Routing: unknown path 404 `NOT_FOUND`; known path with another method 405
  *      `METHOD_NOT_ALLOWED` with `Allow`.
  *   3. Authentication (authenticated routes): [[ApiKeyAuth]].
  *   4. Body size: more than `maxBodyBytes` is 413 `PAYLOAD_TOO_LARGE` (the transport also stops
  *      reading at that bound).
  *   4a. Query string (review CR-05): a pair with malformed percent-encoding is 400, never
  *      dropped. `INVALID_CURSOR` when every malformed pair is `cursor`, else `INVALID_QUERY`,
  *      listing the safe names of the malformed parameters (values are never echoed).
  *   5. The handler; an exception becomes 500 `INTERNAL_ERROR` with fixed text.
  *   6. Headers on every response: `X-Request-Id`, `X-Trace-Id`, `Cache-Control: no-store`,
  *      `X-Content-Type-Options: nosniff`. No CORS headers are sent, so browsers refuse
  *      cross-origin calls.
  *   7. Metrics and one access-log line (method, route template, status, latency, IDs; never the
  *      raw path, query string, headers, body, or key).
  */
final class Router(
    routes: Seq[Route],
    auth: ApiKeyProvider,
    ids: IdGenerator,
    clock: ServiceClock,
    metrics: Metrics,
    maxBodyBytes: Int
):
  private val log = org.slf4j.LoggerFactory.getLogger("scholarchain.services.access")
  private val TraceShape = "^[A-Za-z0-9._:-]{8,128}$".r
  private val TraceParent = "^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$".r
  val MaxPathLength: Int = 2048

  /** Answers `req` with `error` without routing it (the transport's overload path), with the same
    * IDs, headers, metrics and access log as a routed response.
    */
  def refuse(req: ApiRequest, error: ApiError): ApiResponse =
    exchange(req)((requestId, traceId) => "refused" -> ApiResponse.error(error, requestId, traceId))

  def handle(req: ApiRequest): ApiResponse =
    exchange(req)((requestId, traceId) => dispatch(req, requestId, traceId))

  private def exchange(req: ApiRequest)(
      produce: (String, String) => (String, ApiResponse)
  ): ApiResponse =
    val started = clock.monotonicMillis()
    val requestId = ids.requestId()
    val traceParent = req.header("traceparent").filter {
      case TraceParent(t, s, _) => t != "0" * 32 && s != "0" * 16
      case _ => false
    }
    val traceId = req
      .header("x-trace-id")
      .filter(TraceShape.matches)
      .orElse(traceParent.map(_.split('-')(1)))
      .getOrElse(ids.traceId())
    val (template, produced) = produce(requestId, traceId)
    // Review m8: no raw s3:// URI leaves the service, whichever field it sits in.
    // Gate criterion 2: every error response carries this exchange's request and trace IDs in its
    // body, equal to the X-Request-Id and X-Trace-Id headers, whichever handler or refusal
    // produced it. Rule (review MAJOR-1): only responses with status >= 400 are stamped, so a
    // 200 body that merely contains an `error` field (the job view of a FAILED or TIMED_OUT
    // job, `scholarchain-job.v1`) is never changed.
    val stamped = produced.json.map {
      case o: ujson.Obj
          if produced.status >= 400 && o.value.get("error").exists(_.isInstanceOf[ujson.Obj]) =>
        val e = o("error").obj
        e("requestId") = requestId
        e("traceId") = traceId
        o
      case other => other
    }
    val response = produced.copy(json = stamped.map(SourcePaths.scrub))
    val withIds = response
      .withHeader("X-Request-Id", requestId)
      .withHeader("X-Trace-Id", traceId)
      .withHeader("Cache-Control", "no-store")
      .withHeader("X-Content-Type-Options", "nosniff")
    val out = traceParent.fold(withIds)(tp => withIds.withHeader("traceparent", tp))
    val ms = clock.monotonicMillis() - started
    metrics.inc(
      "scholarchain_http_requests_total",
      "route" -> template,
      "status" -> out.status.toString
    )
    metrics.add("scholarchain_http_request_millis_total", ms, "route" -> template)
    log.info(
      s"$template ${req.method} ${out.status} ${ms}ms requestId=$requestId traceId=$traceId"
    )
    out

  private def dispatch(
      req: ApiRequest,
      requestId: String,
      traceId: String
  ): (String, ApiResponse) =
    val parts =
      if req.path == null || req.path.length > MaxPathLength then Vector("\u0000")
      else req.path.split('/').filter(_.nonEmpty).toVector
    val candidates = routes.flatMap(r => r.matchPath(parts).map(r -> _))
    candidates.find(_._1.method == req.method) match
      case None if candidates.isEmpty =>
        "unmatched" -> ApiResponse.error(
          ApiError(ErrorCode.NotFound, "no route matches this path"),
          requestId,
          traceId
        )
      case None =>
        "unmatched" -> ApiResponse
          .error(
            ApiError(ErrorCode.MethodNotAllowed, "this method is not allowed on this path"),
            requestId,
            traceId
          )
          .withHeader("Allow", candidates.map(_._1.method).distinct.sorted.mkString(", "))
      case Some((route, params)) =>
        val authorised =
          if route.authenticated then ApiKeyAuth.check(req, auth) else Right(())
        val r = authorised match
          case Left(e) =>
            val resp = ApiResponse.error(e, requestId, traceId)
            if e.code == ErrorCode.Unauthorized then
              resp.withHeader("WWW-Authenticate", ApiKeyAuth.Challenge)
            else resp
          case Right(_) if req.body.length > maxBodyBytes =>
            ApiResponse.error(
              ApiError(
                ErrorCode.PayloadTooLarge,
                s"the request body is larger than $maxBodyBytes bytes",
                ujson.Obj("maxRequestBodyBytes" -> maxBodyBytes)
              ),
              requestId,
              traceId
            )
          case Right(_) if req.malformedQuery.nonEmpty =>
            ApiResponse.error(Router.malformedQuery(req.malformedQuery), requestId, traceId)
          case Right(_) =>
            try route.handler(RouteContext(req, params, requestId, traceId))
            catch
              case NonFatal(e) =>
                log.warn(s"handler error ${e.getClass.getSimpleName} requestId=$requestId")
                ApiResponse.error(
                  ApiError(ErrorCode.InternalError, "an internal error occurred"),
                  requestId,
                  traceId
                )
        s"${route.method} ${route.pattern}" -> r

object Router:
  /** The refusal of a query string with malformed percent-encoding (review CR-05). `names` has
    * one entry per malformed pair: its decoded name, or `None` when the name itself is malformed.
    */
  def malformedQuery(names: Seq[Option[String]]): ApiError =
    val shown = names.map(_.fold("(not shown)")(ApiError.safeName)).distinct.sorted
    val details = ujson.Obj("malformedParameters" -> ujson.Arr.from(shown.map(ujson.Str(_))))
    if names.nonEmpty && names.forall(_.contains("cursor")) then
      ApiError(ErrorCode.InvalidCursor, "the cursor has malformed percent-encoding", details)
    else
      ApiError(
        ErrorCode.InvalidQuery,
        "the query string has malformed percent-encoding",
        details
      )
