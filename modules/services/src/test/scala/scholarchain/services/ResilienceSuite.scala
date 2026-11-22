package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.app.*
import scholarchain.storage.StorageError

import java.util.concurrent.CountDownLatch
import scala.concurrent.duration.DurationInt

/** Timeouts, downstream failures, the circuit breakers and the bounded job queue
  * (LOCAL/FIXTURE).
  */
class ResilienceSuite extends FunSuite:
  private val adaQ = "How many publications does Ada Graphwell have?"

  test("a downstream store failure is 502 DOWNSTREAM_FAILURE with fixed text") {
    val g = FixtureGraph()
    g.failWith = Some(StorageError.ServiceFailure("neptune", "secret-endpoint.example:8182"))
    val a = app(Some(TestRunner(workflow(world(graph = g)))))
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 502, r.obj.toString)
    assertEquals(code(r), "DOWNSTREAM_FAILURE")
    assertEquals(r.obj("error")("details")("abstentionReason").str, "STORE_FAILURE")
    assert(!ujson.write(r.obj).contains("secret-endpoint"), "no store message reaches the client")
    a.shutdown()
  }

  test("a workflow deadline is 504 WORKFLOW_DEADLINE_EXCEEDED") {
    val a = app(Some(TestRunner(workflow(world(), llm(timeout = true)))))
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 504, r.obj.toString)
    assertEquals(code(r), "WORKFLOW_DEADLINE_EXCEEDED")
    a.shutdown()
  }

  test("an exception in the workflow is 500 WORKFLOW_FAILED without its message") {
    val runner = FixedRunner(_ => throw IllegalStateException("internal detail s3://hidden"))
    val a = app(Some(runner))
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 500)
    assertEquals(code(r), "WORKFLOW_FAILED")
    assert(!ujson.write(r.obj).contains("hidden"))
    a.shutdown()
  }

  test("the query circuit breaker opens after consecutive downstream failures, then recovers") {
    val clock = ManualClock()
    val g = FixtureGraph()
    g.failWith = Some(StorageError.ServiceFailure("neptune", "SdkClientException"))
    val runner = TestRunner(workflow(world(graph = g)))
    val cfg = config(
      Map(
        "SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_FAILURE_THRESHOLD" -> "2",
        "SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_OPEN_DURATION" -> "30s"
      )
    )
    val a = app(Some(runner), cfg, clock = clock)
    assertEquals(a.handle(post(query(adaQ))).status, 502)
    assertEquals(a.handle(post(query(adaQ))).status, 502)
    assertEquals(a.queryBreaker.state, BreakerState.Open)
    val refused = a.handle(post(query(adaQ)))
    assertEquals(refused.status, 503)
    assertEquals(code(refused), "CIRCUIT_OPEN")
    assertEquals(refused.header("Retry-After"), Some("30"))
    assertEquals(runner.calls.get, 2, "an open breaker makes no workflow call")
    // After the open duration one trial passes; the store has recovered, so the breaker closes.
    clock.advance(30000)
    g.failWith = None
    val trial = a.handle(post(query(adaQ)))
    assertEquals(trial.status, 200, trial.obj.toString)
    assertEquals(a.queryBreaker.state, BreakerState.Closed)
    a.shutdown()
  }

  test("a half-open trial that fails opens the breaker again") {
    val clock = ManualClock()
    val b = CircuitBreaker("t", 1, 1000, clock)
    b.tryAcquire().get.failure()
    assertEquals(b.state, BreakerState.Open)
    assert(b.tryAcquire().isEmpty)
    clock.advance(1000)
    assertEquals(b.state, BreakerState.HalfOpen)
    val trial = b.tryAcquire()
    assert(trial.exists(_.trial), "one trial")
    assert(b.tryAcquire().isEmpty, "only one trial at a time")
    trial.get.failure()
    assertEquals(b.state, BreakerState.Open)
    assertEquals(b.timesOpened, 2L)
    clock.advance(1000)
    val t2 = b.tryAcquire().get
    t2.release()
    val t3 = b.tryAcquire()
    assert(t3.isDefined, "a released trial frees the slot")
    t3.get.success()
    assertEquals(b.state, BreakerState.Closed)
  }

  test("review m-5: only the trial's own permit can free or resolve it; two trials never overlap") {
    val clock = ManualClock()
    val b = CircuitBreaker("t", 2, 1000, clock)
    // Admitted while closed (for example a job that is still queued), then the breaker opens.
    val stale = b.tryAcquire().get
    val stale2 = b.tryAcquire().get
    val f1 = b.tryAcquire().get
    val f2 = b.tryAcquire().get
    f1.failure()
    f2.failure()
    assertEquals(b.state, BreakerState.Open)
    clock.advance(1000)
    val trial = b.tryAcquire().get
    assert(trial.trial)
    // The stale admission times out in the queue: its release must not free the trial slot.
    stale.release()
    assert(b.tryAcquire().isEmpty, "a second trial is not admitted while the first runs")
    stale2.success()
    assertEquals(b.state, BreakerState.HalfOpen, "a non-trial success does not close the breaker")
    assert(b.tryAcquire().isEmpty, "and does not free the trial slot")
    trial.success()
    assertEquals(b.state, BreakerState.Closed)
    // A permit reports once: a second report is ignored.
    val p = b.tryAcquire().get
    p.failure()
    p.failure()
    val q = b.tryAcquire().get
    q.success()
    assertEquals(b.state, BreakerState.Closed)
  }

  test("review m-3: a finished job's timeout watchdog is cancelled and not retained") {
    val runner = TestRunner(workflow(world()))
    val a = app(Some(runner))
    (1 to 5).foreach(_ => assertEquals(a.handle(post(query(adaQ))).status, 200))
    assertEquals(a.queries.executor.pendingTimers, 0, "no watchdog survives its job")
    a.shutdown()
  }

  test("review m-4: queued jobs that time out give their queue slot back") {
    val wf = workflow(world())
    val holder = FixedRunner { req =>
      val until = System.currentTimeMillis() + 1500
      while System.currentTimeMillis() < until do
        try Thread.sleep(20)
        catch case _: InterruptedException => ()
      wf.run(req)
    }
    val cfg = config(
      Map(
        "SCHOLARCHAIN_SERVICES_JOBS_MAX_CONCURRENT" -> "1",
        "SCHOLARCHAIN_SERVICES_JOBS_QUEUE_CAPACITY" -> "1",
        "SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_FAILURE_THRESHOLD" -> "5"
      )
    ).copy(requestTimeout = 300.millis)
    val a = app(Some(holder), cfg)
    val async = "mode" -> ujson.Str("async")
    assertEquals(a.handle(post(query(adaQ, async))).status, 202)
    val end = System.currentTimeMillis() + 5000
    while holder.calls.get == 0 && System.currentTimeMillis() < end do Thread.sleep(5)
    val queued = a.handle(post(query(adaQ, async))).obj("jobId").str
    assertEquals(code(a.handle(post(query(adaQ, async)))), "JOB_QUEUE_FULL", "the queue is full")
    assertEquals(awaitJob(a, queued, millis = 3000)("state").str, "TIMED_OUT")
    // The worker is still busy, but the timed-out job's slot is free again.
    assertEquals(a.queries.executor.queued, 0)
    assertEquals(a.handle(post(query(adaQ, async))).status, 202, "a new submission is accepted")
    a.shutdown()
  }

  test("a job that outlives the request timeout is TIMED_OUT and its result is 504 JOB_TIMEOUT") {
    val gate = CountDownLatch(1)
    val runner = TestRunner(workflow(world()), Some(gate), gateMillis = 5000)
    val cfg = config().copy(requestTimeout = 300.millis, syncWindow = 50.millis)
    val a = app(Some(runner), cfg)
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 202)
    val job = awaitJob(a, r.obj("jobId").str)
    assertEquals(job("state").str, "TIMED_OUT")
    assertEquals(job("error")("code").str, "JOB_TIMEOUT")
    val res = a.handle(get(s"/v1/jobs/${r.obj("jobId").str}/result"))
    assertEquals(res.status, 504)
    assertEquals(code(res), "JOB_TIMEOUT")
    gate.countDown()
    a.shutdown()
  }

  test("review m5: a workflow result that arrives after the timeout never replaces TIMED_OUT") {
    // A runner that ignores the timeout's interrupt and returns a real ANSWERED response later.
    val wf = workflow(world())
    val returned = java.util.concurrent.atomic.AtomicBoolean(false)
    val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
    val late = FixedRunner { req =>
      val until = System.currentTimeMillis() + 600
      while System.currentTimeMillis() < until do
        try Thread.sleep(20)
        catch case _: InterruptedException => interrupted.set(true)
      val r = wf.run(req)
      returned.set(true)
      r
    }
    val cfg = config().copy(requestTimeout = 200.millis, syncWindow = 50.millis)
    val a = app(Some(late), cfg)
    val r = a.handle(post(query(adaQ)))
    val jobId = r.obj("jobId").str
    assertEquals(awaitJob(a, jobId)("state").str, "TIMED_OUT")
    val end = System.currentTimeMillis() + 5000
    while !returned.get && System.currentTimeMillis() < end do Thread.sleep(10)
    assert(returned.get, "the runner did return a result after the timeout")
    assert(interrupted.get, "the running workflow was interrupted at the timeout")
    Thread.sleep(50)
    val after = a.handle(get(s"/v1/jobs/$jobId"))
    assertEquals(after.obj("state").str, "TIMED_OUT", "the late ANSWERED result was discarded")
    assertEquals(code(a.handle(get(s"/v1/jobs/$jobId/result"))), "JOB_TIMEOUT")
    a.shutdown()
  }

  test(
    "review m3: a queued job times out from submission, promptly, without charging the breaker"
  ) {
    // The first job holds the only worker for 1.5 s and ignores the timeout's interrupt, so the
    // second job stays queued past its own timeout.
    val wf = workflow(world())
    val runner = FixedRunner { req =>
      val until = System.currentTimeMillis() + 1500
      while System.currentTimeMillis() < until do
        try Thread.sleep(20)
        catch case _: InterruptedException => ()
      wf.run(req)
    }
    val cfg = config(
      Map(
        "SCHOLARCHAIN_SERVICES_JOBS_MAX_CONCURRENT" -> "1",
        "SCHOLARCHAIN_SERVICES_JOBS_QUEUE_CAPACITY" -> "1",
        "SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_FAILURE_THRESHOLD" -> "2"
      )
    ).copy(requestTimeout = 300.millis)
    val a = app(Some(runner), cfg)
    val async = "mode" -> ujson.Str("async")
    val first = a.handle(post(query(adaQ, async))).obj("jobId").str
    val end0 = System.currentTimeMillis() + 5000
    while runner.calls.get == 0 && System.currentTimeMillis() < end0 do Thread.sleep(5)
    val second = a.handle(post(query(adaQ, async))).obj("jobId").str
    val t0 = System.currentTimeMillis()
    val queued = awaitJob(a, second, millis = 3000)
    val waited = System.currentTimeMillis() - t0
    assertEquals(queued("state").str, "TIMED_OUT")
    assertEquals(queued("startedAt"), ujson.Null, "never started")
    assert(waited < 1000, s"reported after $waited ms, while the worker was still busy")
    assertEquals(
      queued("error")("message").str,
      "the job waited in the queue longer than the request timeout"
    )
    assertEquals(awaitJob(a, first)("state").str, "TIMED_OUT")
    // Only the running job's timeout counts: one failure, below the threshold of two.
    assertEquals(a.queryBreaker.state, BreakerState.Closed)
    // After the worker frees up, the timed-out queued job is skipped, not run.
    Thread.sleep(1700)
    assertEquals(runner.calls.get, 1, "the timed-out queued job never ran the workflow")
    assertEquals(a.queryBreaker.state, BreakerState.Closed)
    a.shutdown()
  }

  test("a full job queue is 503 JOB_QUEUE_FULL with Retry-After; nothing is run for it") {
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
    val first = a.handle(post(query(adaQ, async)))
    assertEquals(first.status, 202)
    // Wait until the first job occupies the only worker, so the second one queues.
    val end = System.currentTimeMillis() + 5000
    while runner.calls.get == 0 && System.currentTimeMillis() < end do Thread.sleep(5)
    assertEquals(a.handle(post(query(adaQ, async))).status, 202)
    val full = a.handle(post(query(adaQ, async)))
    assertEquals(full.status, 503)
    assertEquals(code(full), "JOB_QUEUE_FULL")
    assertEquals(full.header("Retry-After"), Some("5"))
    assertEquals(
      a.queryBreaker.state,
      BreakerState.Closed,
      "a full queue is not a dependency failure"
    )
    gate.countDown()
    assertEquals(awaitJob(a, first.obj("jobId").str)("state").str, "SUCCEEDED")
    a.shutdown()
  }

  test(
    "BoundedCalls: a slow call times out, a full pool refuses, an exception keeps its class only"
  ) {
    val calls = BoundedCalls(1, 1, "test-call")
    val gate = CountDownLatch(1)
    assertEquals(calls.call(50)(Thread.sleep(2000)), Left(CallFailure.TimedOut))
    val hold = new Thread(() => { calls.call(5000)(gate.await()); () })
    hold.start()
    Thread.sleep(50)
    val queued = new Thread(() => { calls.call(5000)(gate.await()); () })
    queued.start()
    Thread.sleep(50)
    assertEquals(calls.call(1000)(1), Left(CallFailure.Rejected))
    gate.countDown()
    hold.join()
    queued.join()
    assertEquals(
      calls.call(1000)(throw IllegalStateException("s3://secret")),
      Left(CallFailure.Threw("IllegalStateException"))
    )
    assertEquals(calls.call(1000)(41 + 1), Right(42))
    calls.shutdown()
  }
