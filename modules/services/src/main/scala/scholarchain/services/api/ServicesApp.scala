package scholarchain.services.api

import scholarchain.core.config.ServicesConfig
import scholarchain.services.app.*
import scholarchain.services.http.{ApiRequest, ApiResponse, Route, RouteContext, Router}
import scholarchain.storage.ports.GraphReader

/** The ports the REST application needs. Production wiring is in
  * `scholarchain.services.runtime.ServicesRuntime`; tests pass fakes.
  *
  *   - `runner`: the Graph-RAG workflow (`None` when it could not be built; queries get 503);
  *   - `graph`: storage's read-only graph port, for the exploration routes;
  *   - `apiKeys`: the expected API key (Secrets Manager at runtime);
  *   - `checks`: runtime readiness checks (snapshot, audit store, ...), added to the built-in
  *     API-key, workflow and breaker checks.
  */
final case class ServicesPorts(
    runner: Option[QueryRunner],
    graph: GraphReader,
    apiKeys: ApiKeyProvider,
    checks: Seq[ReadinessCheck] = Nil,
    ids: IdGenerator = IdGenerator.secure(),
    clock: ServiceClock = ServiceClock.system,
    cursors: CursorCodec = CursorCodec.random(),
    audit: AuditWiring = AuditWiring.Wired
)

/** Bounds of the in-memory state of one instance. */
final case class StateLimits(
    maxJobsRetained: Int = 10000,
    maxIdempotencyRecords: Int = 10000,
    maxEvidenceItems: Int = 50000,
    graphThreads: Int = 8,
    graphQueue: Int = 32
)

/** The REST application: application services wired to ports, and the thin routes over them.
  *
  * Routes (`/v1` is the path version; every `/v1` route and `/metrics` need the API key):
  * {{{
  *   GET  /healthz                               liveness (no auth)
  *   GET  /readyz                                readiness (no auth)
  *   GET  /metrics                               Prometheus text (auth; only when metrics-enabled)
  *   POST /v1/query                              start a query; 200 answer or 202 job
  *   GET  /v1/jobs/{jobId}                       job state
  *   GET  /v1/jobs/{jobId}/result                200 answer, typed error, or 202 while running
  *   GET  /v1/evidence/{evidenceId}              one evidence item
  *   GET  /v1/graph/nodes/{nodeId}               one researcher node
  *   GET  /v1/graph/nodes/{nodeId}/neighbors     bounded, paginated neighbourhood
  *   GET  /v1/explain/{queryId}                  audit-only explanation
  * }}}
  */
final class ServicesApp(
    val config: ServicesConfig,
    ports: ServicesPorts,
    limits: StateLimits = StateLimits()
):
  val metrics: Metrics = Metrics()
  private val clock = ports.clock
  private val retention = config.idempotencyRecordTtl.toMillis

  val queryBreaker: CircuitBreaker = CircuitBreaker(
    "query",
    config.circuitBreaker.failureThreshold,
    config.circuitBreaker.openDuration.toMillis,
    clock
  )
  val graphBreaker: CircuitBreaker = CircuitBreaker(
    "graph",
    config.circuitBreaker.failureThreshold,
    config.circuitBreaker.openDuration.toMillis,
    clock
  )

  val registry: JobRegistry = JobRegistry(limits.maxJobsRetained, retention, clock)
  val evidenceIndex: EvidenceIndex = EvidenceIndex(limits.maxEvidenceItems, retention, clock)
  private val idempotency =
    IdempotencyStore(retention, limits.maxIdempotencyRecords, clock)

  val queries: QueryService = QueryService(
    ports.runner,
    registry,
    idempotency,
    queryBreaker,
    evidenceIndex,
    ports.ids,
    clock,
    config.syncWindow.toMillis,
    config.requestTimeout.toMillis,
    config.jobs.maxConcurrent,
    config.jobs.queueCapacity,
    metrics,
    ports.audit
  )
  private val graphCalls =
    BoundedCalls(limits.graphThreads, limits.graphQueue, "scholarchain-graph-call")
  val graph: GraphService = GraphService(
    ports.graph,
    config.graph,
    config.retryMaxAttempts,
    graphBreaker,
    graphCalls,
    ports.cursors,
    clock
  )
  private val evidence = EvidenceService(evidenceIndex)
  private val explain = ExplainService(registry)

  val health: HealthService = HealthService(
    Seq(
      ReadinessCheck.of("api-key")(
        (ports.apiKeys.current.isDefined, ports.apiKeys.problem.getOrElse("resolved"))
      ),
      ReadinessCheck.of("workflow")(
        (queries.ready, if queries.ready then "wired" else "not wired")
      )
    ) ++ Seq(AuditWiring.check(ports.audit)) ++ ports.checks ++ Seq(
      ReadinessCheck.breaker(queryBreaker),
      ReadinessCheck.breaker(graphBreaker)
    )
  )

  metrics.gauge("scholarchain_jobs_queued")(queries.executor.queued.toDouble)
  metrics.gauge("scholarchain_jobs_running")(queries.executor.running.toDouble)
  metrics.gauge("scholarchain_jobs_retained")(registry.size.toDouble)
  metrics.gauge("scholarchain_evidence_items")(evidenceIndex.size.toDouble)
  Seq(queryBreaker, graphBreaker).foreach { b =>
    metrics.gauge("scholarchain_circuit_breaker_open", "breaker" -> b.name)(
      if b.state == BreakerState.Open then 1.0 else 0.0
    )
    metrics.gauge("scholarchain_circuit_breaker_opened_total", "breaker" -> b.name)(
      b.timesOpened.toDouble
    )
  }

  // ---- handlers (thin: parse HTTP, call a service, render) ---------------------------------

  private def fail(e: ApiError, c: RouteContext): ApiResponse =
    ApiResponse.error(e, c.requestId, c.traceId)

  private def flag(c: RouteContext, name: String): Either[ApiError, Boolean] =
    c.request.param(name) match
      case None | Some("false") => Right(false)
      case Some("true") => Right(true)
      case Some(_) => Left(ApiError(ErrorCode.InvalidParameter, s"$name must be true or false"))

  private def onlyParams(c: RouteContext, allowed: Set[String]): Either[ApiError, Unit] =
    val unknown = c.request.query.keySet -- allowed
    if unknown.isEmpty then Right(())
    else
      Left(
        ApiError(
          ErrorCode.InvalidParameter,
          "unknown query parameters",
          ujson.Obj(
            "unknownParameters" -> ujson.Arr.from(
              unknown.toSeq.sorted.map(k => ujson.Str(ApiError.safeName(k)))
            )
          )
        )
      )

  private def postQuery(c: RouteContext): ApiResponse =
    val ct = c.request.header("content-type").map(_.toLowerCase(java.util.Locale.ROOT))
    if !ct.exists(t => t == "application/json" || t.startsWith("application/json;")) then
      fail(
        ApiError(ErrorCode.UnsupportedMediaType, "Content-Type must be application/json"),
        c
      )
    else
      val result = for
        _ <- onlyParams(c, Set.empty)
        _ <- Either.cond(
          queries.ready,
          (),
          ApiError(
            ErrorCode.NotReady,
            "the query workflow is not available on this instance",
            retryAfterSeconds = Some(30)
          )
        )
        // Review MJ-1: refused before any workflow work or breaker admission.
        _ <- Either.cond(queries.audit.ready, (), QueryService.auditRefusal(queries.audit))
        req <- QueryRequest.parse(c.request.body, queries.maxQuestionChars)
        sub <- queries.submit(req, c.request.header("idempotency-key"))
      yield (req, sub)
      result match
        case Left(e) => fail(e, c)
        case Right((req, sub)) =>
          val wait = if req.mode == QueryMode.Async then 0L else queries.syncWindowMillis
          sub.job.await(wait) match
            case Some(_) =>
              QueryViews.result(
                sub.job,
                sub.job.includeDatasetExcerpts,
                config.exposeDatasetExcerpts,
                sub.replayed,
                c.requestId,
                c.traceId
              )
            case None => QueryViews.accepted(sub.job, sub.replayed)

  private def jobOf(c: RouteContext): Either[ApiError, Job] =
    val id = c.param("jobId")
    if !IdGenerator.JobIdShape.matches(id) then
      Left(ApiError(ErrorCode.InvalidId, "the job ID must have the shape job_<32 hex>"))
    else
      registry
        .get(id)
        .toRight(
          ApiError(
            ErrorCode.JobNotFound,
            "no job with this ID is held by this service within the retention period"
          )
        )

  private def getJob(c: RouteContext): ApiResponse =
    onlyParams(c, Set.empty).flatMap(_ => jobOf(c)) match
      case Left(e) => fail(e, c)
      case Right(j) => ApiResponse.json(200, QueryViews.job(j))

  private def getResult(c: RouteContext): ApiResponse =
    val r = for
      _ <- onlyParams(c, Set("includeDatasetExcerpts"))
      x <- flag(c, "includeDatasetExcerpts")
      j <- jobOf(c)
    yield (j, x)
    r match
      case Left(e) => fail(e, c)
      case Right((j, x)) =>
        QueryViews.result(
          j,
          x,
          config.exposeDatasetExcerpts,
          replayed = false,
          c.requestId,
          c.traceId
        )

  private def getEvidence(c: RouteContext): ApiResponse =
    val r = for
      _ <- onlyParams(c, Set("includeDatasetExcerpts"))
      x <- flag(c, "includeDatasetExcerpts")
      body <- evidence.lookup(c.param("evidenceId"), x, config.exposeDatasetExcerpts)
    yield body
    r.fold(fail(_, c), ApiResponse.json(200, _))

  private def getNode(c: RouteContext): ApiResponse =
    onlyParams(c, Set.empty)
      .flatMap(_ => graph.node(c.param("nodeId")))
      .fold(fail(_, c), ApiResponse.json(200, _))

  private def getNeighbors(c: RouteContext): ApiResponse =
    graph
      .neighbors(c.param("nodeId"), c.request.query)
      .fold(fail(_, c), ApiResponse.json(200, _))

  private def getExplain(c: RouteContext): ApiResponse =
    onlyParams(c, Set.empty)
      .flatMap(_ => explain.explain(c.param("queryId")))
      .fold(fail(_, c), ApiResponse.json(200, _))

  private def readyz(c: RouteContext): ApiResponse =
    val (ready, body) = health.readiness
    ApiResponse.json(if ready then 200 else 503, body)

  val routes: Seq[Route] = Seq(
    Route("GET", "/healthz", authenticated = false, _ => ApiResponse.json(200, health.liveness)),
    Route("GET", "/readyz", authenticated = false, readyz),
    Route("POST", "/v1/query", authenticated = true, postQuery),
    Route("GET", "/v1/jobs/:jobId", authenticated = true, getJob),
    Route("GET", "/v1/jobs/:jobId/result", authenticated = true, getResult),
    Route("GET", "/v1/evidence/:evidenceId", authenticated = true, getEvidence),
    Route("GET", "/v1/graph/nodes/:nodeId", authenticated = true, getNode),
    Route("GET", "/v1/graph/nodes/:nodeId/neighbors", authenticated = true, getNeighbors),
    Route("GET", "/v1/explain/:queryId", authenticated = true, getExplain)
  ) ++ Option
    .when(config.metricsEnabled)(
      Route("GET", "/metrics", authenticated = true, _ => ApiResponse.text(200, metrics.render))
    )
    .toSeq

  val router: Router =
    Router(routes, ports.apiKeys, ports.ids, clock, metrics, config.maxRequestBodyBytes)

  def handle(request: ApiRequest): ApiResponse = router.handle(request)

  def shutdown(): Unit =
    queries.shutdown()
    graphCalls.shutdown()
