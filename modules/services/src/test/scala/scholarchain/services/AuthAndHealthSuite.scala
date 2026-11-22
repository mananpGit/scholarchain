package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.app.*
import scholarchain.storage.StorageError
import scholarchain.storage.fakes.InMemorySecretSource

/** API-key authentication, liveness versus readiness, and metrics (LOCAL/FIXTURE). */
class AuthAndHealthSuite extends FunSuite:
  private val adaQ = "How many publications does Ada Graphwell have?"
  private val wrongKey = "wrong-key-SHOULD-NEVER-BE-ECHOED-42"

  private def leaks(r: scholarchain.services.http.ApiResponse, secret: String): Boolean =
    ujson.write(r.json.getOrElse(ujson.Null)).contains(secret) ||
      r.text.exists(_.contains(secret)) || r.headers.exists(_._2.contains(secret))

  test("missing and wrong API keys get the same 401, and the key is never echoed") {
    val a = app(Some(TestRunner(workflow(world()))))
    val json = "Content-Type" -> "application/json"
    val missing = a.handle(post(query(adaQ), Seq(json)))
    val wrong = a.handle(post(query(adaQ), Seq("X-API-Key" -> wrongKey, json)))
    val bearer = a.handle(post(query(adaQ), Seq("Authorization" -> s"Bearer $wrongKey", json)))
    Seq(missing, wrong, bearer).foreach { r =>
      assertEquals(r.status, 401)
      assertEquals(code(r), "UNAUTHORIZED")
      assertEquals(r.obj("error")("message").str, ApiKeyAuth.UnauthorizedMessage)
      assert(r.header("WWW-Authenticate").isDefined)
      assert(!leaks(r, wrongKey), "the presented key is not echoed")
      assert(!leaks(r, TestApiKey), "the expected key is not echoed")
    }
    def stripId(r: scholarchain.services.http.ApiResponse) =
      ujson.write(r.obj("error").obj.view.filterKeys(k => k != "requestId" && k != "traceId").toMap)
    assertEquals(stripId(missing), stripId(wrong), "missing and wrong are indistinguishable")
    a.shutdown()
  }

  test("the right key passes as X-API-Key or Bearer; two keys at once are refused") {
    val a = app(Some(TestRunner(workflow(world()))))
    val json = "Content-Type" -> "application/json"
    assertEquals(a.handle(post(query(adaQ), Seq("X-API-Key" -> TestApiKey, json))).status, 200)
    val b = a.handle(post(query(adaQ), Seq("Authorization" -> s"Bearer $TestApiKey", json)))
    assertEquals(b.status, 200)
    val both = a.handle(
      post(
        query(adaQ),
        Seq("X-API-Key" -> TestApiKey, "Authorization" -> s"Bearer $wrongKey", json)
      )
    )
    assertEquals(both.status, 401)
    a.shutdown()
  }

  test("every /v1 route and /metrics require the key; /healthz and /readyz do not") {
    val a = app(Some(TestRunner(workflow(world()))))
    val job = "job_" + "0" * 32
    val qry = "qry_" + "0" * 32
    val ev = "evd:" + "0" * 32
    val node = res("ada").value
    Seq(
      s"/v1/jobs/$job",
      s"/v1/jobs/$job/result",
      s"/v1/evidence/$ev",
      s"/v1/graph/nodes/$node",
      s"/v1/graph/nodes/$node/neighbors",
      s"/v1/explain/$qry",
      "/metrics"
    ).foreach(p => assertEquals(a.handle(get(p, headers = Nil)).status, 401, p))
    assertEquals(a.handle(get("/healthz", headers = Nil)).status, 200)
    assert(Set(200, 503)(a.handle(get("/readyz", headers = Nil)).status))
    a.shutdown()
  }

  test("with no resolved key every authenticated route fails closed with 503 AUTH_UNAVAILABLE") {
    val a = app(Some(TestRunner(workflow(world()))), apiKeys = ApiKeyProvider.unavailable)
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 503)
    assertEquals(code(r), "AUTH_UNAVAILABLE")
    assertEquals(a.handle(get("/healthz", headers = Nil)).status, 200)
    a.shutdown()
  }

  test("the expected key comes from the SecretSource; refresh failures keep no value text") {
    val secretId = "scholarchain/test-placeholder-api-key"
    val ok = SecretApiKeyProvider(InMemorySecretSource(Map(secretId -> TestApiKey)), secretId)
    assert(ok.refresh())
    assert(ok.current.exists(_.matches(TestApiKey)))
    assert(!ok.current.exists(_.matches(wrongKey)))
    assert(!ok.toString.contains(TestApiKey) && !ok.current.get.toString.contains(TestApiKey))
    val missing = SecretApiKeyProvider(InMemorySecretSource(Map.empty), secretId)
    assert(!missing.refresh())
    assert(missing.current.isEmpty)
    assert(!missing.problem.get.contains(secretId), "the secret ID is not in the problem text")
    val short = SecretApiKeyProvider(InMemorySecretSource(Map(secretId -> "short")), secretId)
    assert(!short.refresh(), "a key shorter than 16 characters is refused (fail closed)")
    assert(!short.problem.get.contains("short"))
  }

  test("liveness never reads dependencies; readiness reports checks and refuses when one fails") {
    val failing = ReadinessCheck.of("collaboration-snapshot")((false, "not loaded (not found)"))
    val a = app(None, apiKeys = ApiKeyProvider.unavailable, checks = Seq(failing))
    val live = a.handle(get("/healthz", headers = Nil))
    assertEquals(live.status, 200)
    assertEquals(live.obj("status").str, "ok")
    val ready = a.handle(get("/readyz", headers = Nil))
    assertEquals(ready.status, 503)
    assertEquals(ready.obj("status").str, "not-ready")
    val checks = ready.obj("checks").arr.map(c => c("name").str -> c("ok").bool).toMap
    assertEquals(checks("api-key"), false)
    assertEquals(checks("workflow"), false)
    assertEquals(checks("collaboration-snapshot"), false)
    assertEquals(checks("circuit-breaker:query"), true)
    val text = ujson.write(ready.obj)
    assert(!text.contains("scholarchain/test-placeholder-api-key"), "no secret ID in readiness")
    assert(!text.contains("/fixture/snapshot"), "no configuration value in readiness")
    val good = app(Some(TestRunner(workflow(world()))))
    assertEquals(good.handle(get("/readyz", headers = Nil)).status, 200)
    assertEquals(good.handle(get("/readyz", headers = Nil)).obj("status").str, "ready")
    a.shutdown()
    good.shutdown()
  }

  test("readiness reports an open breaker as not ready") {
    val clock = ManualClock()
    val g = FixtureGraph()
    g.failWith = Some(StorageError.ServiceFailure("neptune", "SdkClientException"))
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_FAILURE_THRESHOLD" -> "1"))
    val a = app(Some(TestRunner(workflow(world()))), cfg, graph = g, clock = clock)
    a.handle(get(s"/v1/graph/nodes/${res("ada").value}"))
    val ready = a.handle(get("/readyz", headers = Nil))
    assertEquals(ready.status, 503)
    val checks = ready.obj("checks").arr.map(c => c("name").str -> c("ok").bool).toMap
    assertEquals(checks("circuit-breaker:graph"), false)
    a.shutdown()
  }

  test("metrics: Prometheus text with route templates only; 404 when metrics are disabled") {
    val a = app(Some(TestRunner(workflow(world()))))
    a.handle(post(query(adaQ)))
    a.handle(get(s"/v1/jobs/job_${"0" * 32}"))
    val m = a.handle(get("/metrics"))
    assertEquals(m.status, 200)
    val text = m.text.get
    assert(text.contains("# TYPE scholarchain_http_requests_total counter"), text)
    assert(text.contains("""route="POST /v1/query""""), text)
    assert(text.contains("""route="GET /v1/jobs/:jobId""""), text)
    assert(!text.contains("job_0000"), "no IDs in labels")
    assert(text.contains("scholarchain_circuit_breaker_open"))
    assert(m.contentType.startsWith("text/plain"))
    val off = app(None, config(Map("SCHOLARCHAIN_SERVICES_METRICS_ENABLED" -> "false")))
    assertEquals(off.handle(get("/metrics")).status, 404)
    a.shutdown()
    off.shutdown()
  }
