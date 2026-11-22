package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.api.StateLimits
import scholarchain.services.app.{AuditWiring, ReadinessCheck}
import scholarchain.services.http.{ApiResponse, JdkHttpServer}
import scholarchain.storage.StorageError

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.{CountDownLatch, TimeUnit}

/** Gate criterion 2: every error response carries its trace ID in the body (`error.traceId`) and
  * in `X-Trace-Id`, and the two are equal; a valid client trace ID is propagated into both.
  * LOCAL/FIXTURE.
  */
class TraceIdSuite extends FunSuite:
  private val adaQ = "How many publications does Ada Graphwell have?"
  private val json = "Content-Type" -> "application/json"

  private def assertTraced(r: ApiResponse, status: Int, code: String): String =
    assertEquals(r.status, status, r.obj.toString)
    val err = r.obj("error")
    assertEquals(err("code").str, code)
    assertEquals(err("schemaVersion").str, "scholarchain-error.v2")
    val header = r.header("X-Trace-Id")
    assert(header.exists(_.nonEmpty), "X-Trace-Id is set")
    assertEquals(err("traceId").str, header.get, "body traceId equals X-Trace-Id")
    assertEquals(err("requestId").str, r.header("X-Request-Id").get)
    header.get

  test("401, 400, 404, 405, 413 and 422 carry equal body and header trace IDs") {
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_HTTP_MAX_REQUEST_BODY_BYTES" -> "256"))
    val a = app(Some(TestRunner(workflow(world()))), cfg)
    assertTraced(a.handle(post(query(adaQ), Seq(json))), 401, "UNAUTHORIZED")
    assertTraced(a.handle(post("{nope")), 400, "INVALID_JSON")
    assertTraced(a.handle(get(s"/v1/evidence/evd:${"0" * 32}")), 404, "EVIDENCE_NOT_FOUND")
    assertTraced(a.handle(get("/v1/query")), 405, "METHOD_NOT_ALLOWED")
    assertTraced(a.handle(post(query("x" * 400))), 413, "PAYLOAD_TOO_LARGE")
    assertTraced(
      a.handle(post(query(adaQ, "constraints" -> ujson.Obj("venue" -> "x")))),
      422,
      "UNSUPPORTED_CONSTRAINT"
    )
    a.shutdown()
  }

  test("503 AUDIT_UNAVAILABLE, 503 CIRCUIT_OPEN, 503 CAPACITY_EXHAUSTED and 410 carry trace IDs") {
    val noAudit = app(Some(TestRunner(workflow(world()))), audit = AuditWiring.NotConfigured)
    assertTraced(noAudit.handle(post(query(adaQ))), 503, "AUDIT_UNAVAILABLE")
    noAudit.shutdown()

    val g = FixtureGraph()
    g.failWith = Some(StorageError.ServiceFailure("neptune", "SdkClientException"))
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_FAILURE_THRESHOLD" -> "1"))
    val open = app(None, cfg, graph = g)
    open.handle(get(s"/v1/graph/nodes/${res("ada").value}"))
    assertTraced(open.handle(get(s"/v1/graph/nodes/${res("ada").value}")), 503, "CIRCUIT_OPEN")
    open.shutdown()

    val gate = CountDownLatch(1)
    val full = app(
      Some(TestRunner(workflow(world()), Some(gate))),
      limits = StateLimits(maxIdempotencyRecords = 1)
    )
    def keyed(k: String) =
      post(
        query(adaQ, "mode" -> ujson.Str("async")),
        Auth ++ Seq(json, "Idempotency-Key" -> k)
      )
    assertEquals(full.handle(keyed("first-key-0001")).status, 202)
    assertTraced(full.handle(keyed("second-key-001")), 503, "CAPACITY_EXHAUSTED")
    gate.countDown()
    full.shutdown()

    val evicting =
      app(Some(TestRunner(workflow(world()))), limits = StateLimits(maxJobsRetained = 1))
    val k = post(query(adaQ), Auth ++ Seq(json, "Idempotency-Key" -> "expired-key-01"))
    assertEquals(evicting.handle(k).status, 200)
    assertEquals(evicting.handle(post(query(adaQ))).status, 200)
    assertTraced(evicting.handle(k), 410, "IDEMPOTENCY_RESULT_EXPIRED")
    evicting.shutdown()
  }

  test("a valid client X-Trace-Id, or a W3C traceparent, reaches both header and error body") {
    val a = app(None)
    val viaHeader = a.handle(
      get(s"/v1/evidence/evd:${"0" * 32}", headers = Auth :+ ("X-Trace-Id" -> "client-trace-0042"))
    )
    assertEquals(assertTraced(viaHeader, 404, "EVIDENCE_NOT_FOUND"), "client-trace-0042")
    val tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    val viaW3c = a.handle(get("/v1/query", headers = Seq("traceparent" -> tp)))
    assertEquals(
      assertTraced(viaW3c, 405, "METHOD_NOT_ALLOWED"),
      "4bf92f3577b34da6a3ce929d0e0e4736"
    )
    assertEquals(viaW3c.header("traceparent"), Some(tp))
    a.shutdown()
  }

  test("the real JdkHttpServer's overflow and API-pool 503s carry the client trace ID") {
    val hold = CountDownLatch(1)
    val entered = CountDownLatch(1)
    val blocking =
      ReadinessCheck.of("blocking")({
        entered.countDown()
        hold.await(10, TimeUnit.SECONDS)
        (true, "ok")
      })
    val gate = CountDownLatch(1)
    val runner = TestRunner(workflow(world()), Some(gate), gateMillis = 20000)
    val a = app(
      Some(runner),
      config(Map("SCHOLARCHAIN_SERVICES_QUERY_SYNC_WINDOW" -> "4s")),
      checks = Seq(blocking)
    )
    val server = JdkHttpServer(
      a.handle,
      a.router.refuse,
      "127.0.0.1",
      0,
      16384,
      apiThreads = 1,
      apiQueue = 1,
      frontThreads = 1,
      frontQueue = 1
    )
    server.start()
    // JDK 17's HttpClient has no close(); its own executor is shut down in `finally` instead.
    val clientPool = java.util.concurrent.Executors.newCachedThreadPool()
    val client =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).executor(clientPool).build()
    def waitFor(what: String)(cond: => Boolean): Unit =
      val end = System.currentTimeMillis() + 5000
      while !cond && System.currentTimeMillis() < end do Thread.sleep(2)
      assert(cond, s"timed out waiting for: $what")
    val base = s"http://127.0.0.1:${server.address.getPort}"
    def send(r: HttpRequest.Builder, trace: String) =
      client.sendAsync(r.header("X-Trace-Id", trace).build(), HttpResponse.BodyHandlers.ofString())
    def postQ(trace: String) =
      send(
        HttpRequest
          .newBuilder(URI.create(s"$base/v1/query"))
          .header("X-API-Key", TestApiKey)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(query(adaQ))),
        trace
      )
    def check(r: HttpResponse[String], trace: String): Unit =
      assertEquals(r.statusCode, 503, r.body)
      val err = ujson.read(r.body)("error")
      assertEquals(err("code").str, "CAPACITY_EXHAUSTED")
      assertEquals(r.headers.firstValue("X-Trace-Id").orElse(""), trace)
      assertEquals(err("traceId").str, trace)
    try
      // API pool: one held sync query plus one queued fill it; the next is refused.
      val held = Seq(postQ("held-trace-0001"))
      waitFor("the held query to start")(runner.calls.get >= 1)
      assert(runner.calls.get >= 1, "the held query started and holds the only API thread")
      val queued = postQ("queued-trace-01")
      waitFor("the second query to wait in the API queue")(server.apiQueued == 1)
      check(postQ("api-pool-trace1").get(5, TimeUnit.SECONDS), "api-pool-trace1")
      // Front pool: a held /readyz plus one queued fill it; the next goes to the overflow 503.
      val r1 = send(HttpRequest.newBuilder(URI.create(s"$base/readyz")).GET(), "ready-trace-0001")
      assert(entered.await(5, TimeUnit.SECONDS), "the first /readyz holds the only front thread")
      val r2 = send(HttpRequest.newBuilder(URI.create(s"$base/readyz")).GET(), "ready-trace-0002")
      waitFor("the second /readyz to wait in the front queue")(server.frontQueued == 1)
      check(
        send(HttpRequest.newBuilder(URI.create(s"$base/healthz")).GET(), "overflow-trace1")
          .get(5, TimeUnit.SECONDS),
        "overflow-trace1"
      )
      assert(server.refusedOverflow.get >= 1)
      hold.countDown()
      gate.countDown()
      (held ++ Seq(queued, r1, r2)).foreach(_.get(10, TimeUnit.SECONDS))
    finally
      hold.countDown()
      gate.countDown()
      server.stop(0)
      a.shutdown()
      clientPool.shutdownNow(): Unit
  }

  test("review MAJOR-1: the 200 job view of a FAILED or TIMED_OUT job is never stamped") {
    import scala.concurrent.duration.DurationInt
    val jobKeys = Set(
      "schemaVersion",
      "jobId",
      "queryId",
      "state",
      "stage",
      "stagesExecuted",
      "createdAt",
      "startedAt",
      "finishedAt",
      "error",
      "links"
    )
    val errorKeys = Set("code", "status", "message")
    val failing = FailingAudit(StorageError.ServiceFailure("dynamodb", "SdkClientException"))
    val f = app(Some(TestRunner(workflow(world(audit = Some(failing))))))
    val failedJob = f.handle(post(query(adaQ))).obj("error")("details")("jobId").str
    val failedView = f.handle(get(s"/v1/jobs/$failedJob"))
    assertEquals(failedView.status, 200)
    assertEquals(failedView.obj("state").str, "FAILED")
    assertEquals(failedView.obj.value.keySet.toSet, jobKeys)
    assertEquals(failedView.obj("error").obj.value.keySet.toSet, errorKeys)
    assertEquals(failedView.obj("schemaVersion").str, "scholarchain-job.v1")
    f.shutdown()

    val gate = CountDownLatch(1)
    val cfg = config().copy(requestTimeout = 200.millis, syncWindow = 20.millis)
    val t = app(Some(TestRunner(workflow(world()), Some(gate), gateMillis = 5000)), cfg)
    val timedOut = t.handle(post(query(adaQ))).obj("jobId").str
    assertEquals(awaitJob(t, timedOut)("state").str, "TIMED_OUT")
    val timedView = t.handle(get(s"/v1/jobs/$timedOut"))
    assertEquals(timedView.status, 200)
    assertEquals(timedView.obj.value.keySet.toSet, jobKeys)
    assertEquals(timedView.obj("error").obj.value.keySet.toSet, errorKeys)
    assertEquals(timedView.obj("error")("code").str, "JOB_TIMEOUT")
    gate.countDown()
    t.shutdown()
  }
