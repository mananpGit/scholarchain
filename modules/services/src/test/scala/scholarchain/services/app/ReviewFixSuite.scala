package scholarchain.services.app

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.api.StateLimits
import scholarchain.services.runtime.{LocalObjectStore, SecretKeyLookup, SnapshotLoader}
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{Secret, SecretSource}

import java.nio.file.Files
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

/** Phase 10 review round 1 fixes (M1, m1, m2, m4, m7, m9, m10, audit wiring). LOCAL/FIXTURE. */
class ReviewFixSuite extends FunSuite:
  private val adaQ = "How many publications does Ada Graphwell have?"
  private def keyed(k: String, extra: (String, ujson.Value)*) =
    post(
      query(adaQ, extra*),
      Auth ++ Seq("Content-Type" -> "application/json", "Idempotency-Key" -> k)
    )

  test("M1: concurrent first requests with one Idempotency-Key run the workflow exactly once") {
    val gate = CountDownLatch(1)
    val runner = TestRunner(workflow(world()), Some(gate))
    val a = app(Some(runner))
    val n = 24
    val pool = Executors.newFixedThreadPool(n)
    val start = CountDownLatch(1)
    try
      val futures = (1 to n).map(_ =>
        pool.submit(() => {
          start.await()
          a.handle(keyed("same-key-0001", "mode" -> ujson.Str("async")))
        })
      )
      start.countDown()
      val responses = futures.map(_.get(10, TimeUnit.SECONDS))
      assert(responses.forall(_.status == 202), responses.map(_.status).toString)
      assertEquals(responses.map(_.obj("jobId").str).distinct.size, 1, "one job for every caller")
      assertEquals(responses.map(_.obj("queryId").str).distinct.size, 1, "one query ID")
      assertEquals(responses.count(_.header("Idempotent-Replayed").contains("true")), n - 1)
      gate.countDown()
      awaitJob(a, responses.head.obj("jobId").str)
      assertEquals(runner.calls.get, 1, "the workflow ran once")
    finally
      gate.countDown()
      pool.shutdownNow()
      a.shutdown()
  }

  test("m1: a retry whose job was evicted gets 410 and never re-runs the workflow") {
    val runner = TestRunner(workflow(world()))
    val a = app(Some(runner), limits = StateLimits(maxJobsRetained = 1))
    assertEquals(a.handle(keyed("evicted-key-01")).status, 200)
    assertEquals(a.handle(post(query(adaQ))).status, 200) // pushes the first job out
    assertEquals(runner.calls.get, 2)
    val retry = a.handle(keyed("evicted-key-01"))
    assertEquals(retry.status, 410)
    assertEquals(code(retry), "IDEMPOTENCY_RESULT_EXPIRED")
    assertEquals(runner.calls.get, 2, "no second run for the same key")
    a.shutdown()
  }

  test("m1: a full idempotency store refuses new keys instead of dropping a running job's record") {
    val gate = CountDownLatch(1)
    val runner = TestRunner(workflow(world()), Some(gate))
    val a = app(Some(runner), limits = StateLimits(maxIdempotencyRecords = 1))
    val async = "mode" -> ujson.Str("async")
    val first = a.handle(keyed("running-key-01", async))
    assertEquals(first.status, 202)
    val other = a.handle(keyed("other-key-0001", async))
    assertEquals(other.status, 503)
    assertEquals(code(other), "CAPACITY_EXHAUSTED")
    val retry = a.handle(keyed("running-key-01", async))
    assertEquals(retry.obj("jobId").str, first.obj("jobId").str, "the live record survived")
    gate.countDown()
    awaitJob(a, first.obj("jobId").str)
    assertEquals(runner.calls.get, 1)
    a.shutdown()
  }

  test("m2: a refused submission leaves no record and no job; the retry runs a new job") {
    val gate = CountDownLatch(1)
    val runner = TestRunner(workflow(world()), Some(gate))
    val cfg = config(
      Map(
        "SCHOLARCHAIN_SERVICES_JOBS_MAX_CONCURRENT" -> "1",
        "SCHOLARCHAIN_SERVICES_JOBS_QUEUE_CAPACITY" -> "1"
      )
    )
    val a = app(Some(runner), cfg)
    val async = "mode" -> ujson.Str("async")
    val j1 = a.handle(post(query(adaQ, async))).obj("jobId").str
    val end = System.currentTimeMillis() + 5000
    while runner.calls.get == 0 && System.currentTimeMillis() < end do Thread.sleep(5)
    val j2 = a.handle(post(query(adaQ, async))).obj("jobId").str
    val refused = a.handle(keyed("refused-key-01", async))
    assertEquals(code(refused), "JOB_QUEUE_FULL")
    assertEquals(a.registry.size, 2, "the refused job was never registered")
    gate.countDown()
    awaitJob(a, j1)
    awaitJob(a, j2)
    val retry = a.handle(keyed("refused-key-01"))
    assertEquals(retry.status, 200, retry.obj.toString)
    assertEquals(retry.header("Idempotent-Replayed"), None, "a new job, not the refused one")
    a.shutdown()
  }

  private def job(id: String, clock: ServiceClock) =
    Job(s"job_$id", s"qry_$id", "q", false, clock.now(), clock.monotonicMillis())

  private def done(j: Job, clock: ServiceClock): Unit =
    j.finish(
      JobState.Failed,
      JobOutcome.Failed(
        scholarchain.services.api.ApiError(scholarchain.services.api.ErrorCode.InternalError, "x"),
        None
      ),
      clock.now(),
      clock.monotonicMillis()
    ): Unit

  test("m4: eviction is not stalled by a running job at the head of the registry") {
    val clock = ManualClock()
    val reg = JobRegistry(maxRetained = 100, retentionMillis = 1000, clock)
    val running = job("a", clock)
    reg.add(running)
    val finished = Seq("b", "c", "d").map(job(_, clock))
    finished.foreach { j => reg.add(j); done(j, clock) }
    clock.advance(1001)
    reg.evictNow()
    assertEquals(reg.size, 1, "every expired finished job is dropped behind the running head")
    assertEquals(reg.get("job_a"), Some(running))
    assertEquals(reg.byQueryId("qry_b"), None)
  }

  test("m4: over capacity, the oldest finished jobs go first and running jobs stay") {
    val clock = ManualClock()
    val reg = JobRegistry(maxRetained = 2, retentionMillis = 60000, clock)
    val running = job("a", clock)
    reg.add(running)
    val b = job("b", clock)
    reg.add(b)
    done(b, clock)
    val c = job("c", clock)
    reg.add(c)
    done(c, clock)
    reg.add(job("d", clock)) // three of four over a cap of two: b (oldest finished) goes
    assertEquals(reg.get("job_b"), None)
    assert(reg.get("job_a").isDefined && reg.get("job_d").isDefined)
  }

  test("m4: concurrent adds and lookups keep the registry consistent") {
    val clock = ManualClock()
    val reg = JobRegistry(maxRetained = 50, retentionMillis = 0, clock)
    val pool = Executors.newFixedThreadPool(8)
    val fs = (1 to 400).map(i =>
      pool.submit(() => {
        val j = job(f"$i%032x", clock)
        reg.add(j)
        done(j, clock)
        reg.get(j.jobId)
        reg.byQueryId(j.queryId)
      })
    )
    fs.foreach(_.get(10, TimeUnit.SECONDS))
    pool.shutdown()
    clock.advance(1)
    reg.evictNow()
    assert(reg.size <= 50, reg.size.toString)
  }

  test("m9: the embedding key lookup is single-flight and caches failures briefly") {
    val calls = AtomicInteger(0)
    val present = new SecretSource:
      def secretString(id: String): Either[StorageError, Secret] =
        calls.incrementAndGet()
        Thread.sleep(100)
        Right(Secret.of("voyage-test-placeholder-key").get)
    val lookup = SecretKeyLookup(present, "scholarchain/test-placeholder", 60000)
    val pool = Executors.newFixedThreadPool(16)
    val start = CountDownLatch(1)
    val fs = (1 to 16).map(_ => pool.submit(() => { start.await(); lookup.lookup() }))
    start.countDown()
    assert(fs.forall(_.get(10, TimeUnit.SECONDS).isDefined))
    assertEquals(calls.get, 1, "one Secrets Manager call for 16 concurrent callers")
    pool.shutdown()

    var now = 0L
    val failing = AtomicInteger(0)
    val missing = new SecretSource:
      def secretString(id: String): Either[StorageError, Secret] =
        failing.incrementAndGet()
        Left(StorageError.NotFound("secretsmanager", SecretSource.Redacted))
    val negative =
      SecretKeyLookup(missing, "scholarchain/test-placeholder", 60000, 30000, () => now)
    assertEquals(negative.lookup(), None)
    assertEquals(negative.lookup(), None)
    assertEquals(failing.get, 1, "a failure is cached")
    now += 30001
    assertEquals(negative.lookup(), None)
    assertEquals(failing.get, 2, "and retried after the negative TTL")
    assert(!lookup.toString.contains("voyage-test"))
  }

  test("m10: the local object store is read-only and cannot reach outside its run directory") {
    val dir = Files.createTempDirectory("local-store")
    val run = Files.createDirectories(dir.resolve("run"))
    Files.writeString(run.resolve("a.jsonl"), "x\n")
    Files.writeString(dir.resolve("secret.txt"), "outside")
    val s = LocalObjectStore(run, "p/run/", "p/run/snapshot-manifest.json", 10)
    assertEquals(s.head("p/run/a.jsonl").map(_.map(_.size)), Right(Some(2L)))
    assertEquals(s.get("p/run/a.jsonl").map(_.map(String(_))), Right(Some("x\n")))
    assertEquals(s.get("p/run/../secret.txt"), Right(None))
    assertEquals(s.get("p/run/x/../../secret.txt"), Right(None))
    assertEquals(s.get("other/secret.txt"), Right(None))
    assert(s.putImmutable("p/run/b", Array[Byte](1), "x").isLeft)
    assert(s.list("p/", 10).isLeft)
    Files.writeString(run.resolve("big.jsonl"), "0123456789ABC")
    assert(s.get("p/run/big.jsonl").isLeft, "a file over the cap is refused before reading")
  }

  test("m7: local snapshot IO and invalid-path errors are typed and do not leak the path") {
    val dir = Files.createTempDirectory("snap-dir")
    def text(e: Either[StorageError, ?]) = e.left.toOption.get.toString
    val notFile = SnapshotLoader.fromLocal(dir.toString)
    assert(notFile.isLeft)
    assert(!text(notFile).contains(dir.toString))
    val invalid = SnapshotLoader.fromLocal("/tmp/bad\u0000path/snapshot-manifest.json")
    assert(invalid.isLeft)
    assert(text(invalid).contains("InvalidPathException"), text(invalid))
    assert(!text(invalid).contains("bad"))
    val unreadable = dir.resolve("snapshot-manifest.json")
    Files.writeString(unreadable, "{not a manifest")
    val bad = SnapshotLoader.fromLocal(unreadable.toString)
    assert(bad.isLeft)
    assert(!text(bad).contains(dir.toString))
  }

  test("m7: ServicesMain startup errors are typed lines naming keys, never values") {
    val pasted = "sk-test-PASTEDKEYVALUE-0123456789abcdefABCDEF"
    val r = scholarchain.services.runtime.ServicesMain.startup(
      Map("SCHOLARCHAIN_SERVICES_API_KEY_SECRET_ID" -> pasted)
    )
    assert(r.isLeft)
    val text = r.left.toOption.get.mkString("\n")
    assert(text.contains("services.api-key-secret-id"), text)
    assert(!text.contains(pasted))
    assert(!text.contains("at scholarchain"), "no stack trace")
  }

  test("audit wiring: unset and unbuildable tables are not ready; a built store is Wired") {
    val (none, noStore) = AuditWiring.resolve(None, _ => sys.error("never built"))
    assertEquals(none, AuditWiring.NotConfigured)
    assertEquals(noStore, None)
    assertEquals(AuditWiring.check(none).check().ok, false)
    val (bad, _) = AuditWiring.resolve(
      Some("QueryAuditTest"),
      _ => Left(StorageError.InvalidRecord("QueryAudit", List("bad table")))
    )
    assert(bad.isInstanceOf[AuditWiring.ConfiguredNotWired])
    val badCheck = AuditWiring.check(bad).check()
    assertEquals(badCheck.ok, false)
    assert(!badCheck.detail.contains("QueryAuditTest"), "the table name is not shown")
    val store = scholarchain.storage.fakes.InMemoryQueryAuditStore()
    val (wired, built) = AuditWiring.resolve(Some("QueryAuditTest"), _ => Right(store))
    assertEquals(wired, AuditWiring.Wired)
    assertEquals(AuditWiring.check(wired).check().ok, true)
    // Some(table) -> Wired, and queries run against that store.
    val w = world(audit = built)
    val a = app(Some(TestRunner(workflow(w))), audit = wired)
    assertEquals(a.handle(get("/readyz", headers = Nil)).status, 200)
    assertEquals(a.handle(post(query(adaQ))).status, 200)
    assertEquals(store.items.size, 1, "the audit was written to the wired store")
    a.shutdown()
  }

  test("audit wiring: the runtime builds the store through storage's queryAudit factory") {
    val res = scholarchain.services.runtime.Resources()
    val (w, store) = scholarchain.services.runtime.ServicesRuntime.auditFor(
      Some("QueryAuditTest"),
      res,
      name =>
        scholarchain.storage.runtime.RequestPathReads.queryAudit(
          scholarchain.core.config.AwsConfig("123456789012", "us-east-1"),
          name,
          scholarchain.core.config.RequestPathConfig.Default,
          Map.empty
        )
    )
    assertEquals(w, AuditWiring.Wired, "building the port makes no network call")
    assert(store.isDefined)
    assertEquals(res.names, Seq("query-audit"), "the port is registered for closing")
    res.closeAll()
  }

  test("MJ-1: with no wired audit store, queries are refused before any workflow work") {
    for wiring <- Seq(AuditWiring.NotConfigured, AuditWiring.ConfiguredNotWired("service failure"))
    do
      val runner = TestRunner(workflow(world()))
      val a = app(Some(runner), audit = wiring)
      val r = a.handle(post(query(adaQ)))
      assertEquals(r.status, 503)
      assertEquals(code(r), "AUDIT_UNAVAILABLE")
      val keyed = a.handle(
        post(
          query(adaQ),
          Auth ++ Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "audit-key-001")
        )
      )
      assertEquals(code(keyed), "AUDIT_UNAVAILABLE")
      assertEquals(runner.calls.get, 0, "the workflow runner is never called")
      assertEquals(a.queryBreaker.state, BreakerState.Closed)
      assertEquals(a.queryBreaker.timesOpened, 0L)
      assertEquals(a.queries.executor.pendingTimers, 0, "no job was created")
      assertEquals(a.registry.size, 0)
      assertEquals(
        a.metrics.counter("scholarchain_jobs_submitted_total"),
        0L,
        "no job was submitted"
      )
      val ready = a.handle(get("/readyz", headers = Nil))
      assertEquals(ready.status, 503)
      val checks = ready.obj("checks").arr.map(c => c("name").str -> c("ok").bool).toMap
      assertEquals(checks("query-audit"), false)
      a.shutdown()
  }

  test("MJ-1: a wired store that fails at write time is still the workflow's 503, counted") {
    val failing = FailingAudit(StorageError.ServiceFailure("dynamodb", "SdkClientException"))
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_FAILURE_THRESHOLD" -> "1"))
    val runner = TestRunner(workflow(world(audit = Some(failing))))
    val a = app(Some(runner), cfg, audit = AuditWiring.Wired)
    val r = a.handle(post(query(adaQ)))
    assertEquals(code(r), "AUDIT_UNAVAILABLE")
    assertEquals(r.obj("error")("details")("abstentionReason").str, "AUDIT_UNAVAILABLE")
    assertEquals(runner.calls.get, 1)
    assertEquals(
      a.queryBreaker.state,
      BreakerState.Open,
      "a write-time failure is a downstream failure"
    )
    a.shutdown()
  }

  test("the QueryAudit table key reaches ServicesConfig") {
    assertEquals(config().queryAuditTable, None)
    assertEquals(
      config(Map("SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT" -> "QueryAuditTest")).queryAuditTable,
      Some("QueryAuditTest")
    )
  }
