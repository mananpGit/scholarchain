package scholarchain.services.app

/** One readiness check. `detail` is fixed text or a count: never a bucket, table, endpoint,
  * secret ID, key, or exception message.
  */
final case class CheckResult(name: String, ok: Boolean, detail: String):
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

  /** A breaker is ready unless it is open (half-open admits a trial, so it counts as ready). */
  def breaker(b: CircuitBreaker): ReadinessCheck =
    of(s"circuit-breaker:${b.name}")(
      (b.state != BreakerState.Open, s"state ${b.state.wire}")
    )

/** Liveness and readiness.
  *
  *   - `GET /healthz` (liveness): the process serves HTTP. It reads no dependency, so a failing
  *     store never restarts a healthy process.
  *   - `GET /readyz` (readiness): every check passes (snapshot loaded, API key resolved, workflow
  *     wired, audit store configured, breakers not open). 200 when ready, 503 otherwise, with the
  *     list of checks. It makes no network call: it reads state the runtime already holds.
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
    val ready = results.forall(_.ok)
    (
      ready,
      ujson.Obj(
        "schemaVersion" -> SchemaVersion,
        "status" -> (if ready then "ready" else "not-ready"),
        "checks" -> ujson.Arr.from(results.map(_.toJson))
      )
    )
