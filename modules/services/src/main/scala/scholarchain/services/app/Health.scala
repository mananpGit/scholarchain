package scholarchain.services.app

/** One readiness check. `detail` is fixed text or a count: never a bucket, table, endpoint,
  * secret ID, key, or exception message. `critical` (not on the wire) says whether a failure
  * makes the instance not ready (`true`) or only degraded (`false`, review CR-03).
  */
final case class CheckResult(name: String, ok: Boolean, detail: String, critical: Boolean = true):
  def toJson: ujson.Obj = ujson.Obj("name" -> name, "ok" -> ok, "detail" -> detail)

trait ReadinessCheck:
  def name: String
  def check(): CheckResult

object ReadinessCheck:
  def of(n: String)(f: => (Boolean, String)): ReadinessCheck = new ReadinessCheck:
    def name: String = n
    def check(): CheckResult =
      val (ok, detail) =
        try f
        catch case scala.util.control.NonFatal(e) => (false, "the check failed")
      CheckResult(n, ok, detail)

  /** A check whose failure degrades the instance but does not make it not ready. */
  def advisory(n: String)(f: => (Boolean, String)): ReadinessCheck = new ReadinessCheck:
    private val inner = of(n)(f)
    def name: String = n
    def check(): CheckResult = inner.check().copy(critical = false)

  /** A breaker is ok unless it is open (half-open admits a trial, so it counts as ok). Review
    * CR-03: an open breaker is **advisory**. It reports a downstream outage (the LLM, the graph
    * store) that the routes already answer with a typed 503 `CIRCUIT_OPEN`; it is not a fault of
    * this instance. Making it a readiness failure would let a load balancer drop every route of
    * every instance (graph, evidence, jobs) during one dependency's outage, or let an
    * orchestrator recycle tasks and lose their in-memory idempotency and job state.
    */
  def breaker(b: CircuitBreaker): ReadinessCheck =
    advisory(s"circuit-breaker:${b.name}")(
      (b.state != BreakerState.Open, s"state ${b.state.wire}")
    )

/** Liveness and readiness.
  *
  *   - `GET /healthz` (liveness): the process serves HTTP. It reads no dependency, so a failing
  *     store never restarts a healthy process.
  *   - `GET /readyz` (readiness): every critical check passes (snapshot loaded, API key
  *     resolved, workflow wired, audit store configured). 200 when ready, 503 when a critical
  *     check fails, with the list of checks. Advisory checks (circuit breakers, review CR-03)
  *     never cause a 503: when one fails and every critical check passes, the status is
  *     `degraded` with 200, and `degraded` names the failing advisory checks. It makes no network
  *     call: it reads state the runtime already holds.
  *
  * Both are unauthenticated, so an orchestrator or load balancer can probe them without the API
  * key. They therefore return only fixed text, booleans and counts: no configuration, no
  * secrets, no versions of dependencies, no request data.
  */
final class HealthService(checks: Seq[ReadinessCheck]):
  val SchemaVersion: String = "scholarchain-health.v1"

  def liveness: ujson.Obj = ujson.Obj("schemaVersion" -> SchemaVersion, "status" -> "ok")

  def readiness: (Boolean, ujson.Obj) =
    val results = checks.map(_.check())
    val ready = results.filter(_.critical).forall(_.ok)
    val degraded = results.filter(r => !r.critical && !r.ok).map(_.name)
    val status =
      if !ready then "not-ready" else if degraded.nonEmpty then "degraded" else "ready"
    (
      ready,
      ujson.Obj(
        "schemaVersion" -> SchemaVersion,
        "status" -> status,
        "checks" -> ujson.Arr.from(results.map(_.toJson)),
        "degraded" -> ujson.Arr.from(degraded.map(ujson.Str(_)))
      )
    )
