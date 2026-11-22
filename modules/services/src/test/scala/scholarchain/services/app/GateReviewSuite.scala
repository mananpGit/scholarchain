package scholarchain.services.app

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.DurationInt

/** Gate-round review fix (MAJOR-2): a client that observes SUCCEEDED can read the job's
  * evidence. LOCAL/FIXTURE.
  */
class GateReviewSuite extends FunSuite:
  private val adaQ = "How many publications does Ada Graphwell have?"
  private val async = "mode" -> ujson.Str("async")

  test("MAJOR-2: evidence is indexed before the job is visible as SUCCEEDED") {
    val a = app(Some(TestRunner(workflow(world()))))
    val paused = CountDownLatch(1)
    val release = CountDownLatch(1)
    @volatile var stateInWindow: Option[JobState] = None
    @volatile var indexedInWindow: Option[Boolean] = None
    // Pauses the worker between `report` (evidence indexed) and publishing the terminal state.
    a.queries.executor.beforePublish = (job, outcome) =>
      outcome match
        case JobOutcome.Succeeded(r) =>
          stateInWindow = Some(job.state)
          indexedInWindow = Some(
            r.bundle.toSeq
              .flatMap(_.all)
              .forall(e => a.evidenceIndex.get(e.evidenceId.value).isDefined)
          )
          paused.countDown()
          release.await(5, TimeUnit.SECONDS): Unit
        case _ => ()
    val jobId = a.handle(post(query(adaQ, async))).obj("jobId").str
    assert(paused.await(5, TimeUnit.SECONDS), "the worker reached the window")
    // In the window the evidence is already indexed and readers still see RUNNING. With the old
    // order (publish, then report) a reader would see SUCCEEDED here with nothing indexed, and
    // both assertions below would fail.
    assertEquals(indexedInWindow, Some(true))
    assertEquals(stateInWindow, Some(JobState.Running))
    assertEquals(a.handle(get(s"/v1/jobs/$jobId")).obj("state").str, "RUNNING")
    release.countDown()
    assert(a.registry.get(jobId).get.await(5000).isDefined)
    assertEquals(a.handle(get(s"/v1/jobs/$jobId")).obj("state").str, "SUCCEEDED")
    val ids = a.handle(get(s"/v1/jobs/$jobId/result")).obj("evidenceIds").arr.map(_.str)
    assert(ids.nonEmpty)
    ids.foreach(id => assertEquals(a.handle(get(s"/v1/evidence/$id")).status, 200, id))
    a.shutdown()
  }

  test("MAJOR-2: a poller that sees SUCCEEDED can always fetch the job's evidence") {
    val a = app(Some(TestRunner(workflow(world()))))
    val jobs = (1 to 20).map(_ => a.handle(post(query(adaQ, async))).obj("jobId").str)
    jobs.foreach { jobId =>
      var state = ""
      val end = System.currentTimeMillis() + 10000
      while state != "SUCCEEDED" && System.currentTimeMillis() < end do
        state = a.handle(get(s"/v1/jobs/$jobId")).obj("state").str
        if state == "SUCCEEDED" then
          val ids = a.handle(get(s"/v1/jobs/$jobId/result")).obj("evidenceIds").arr.map(_.str)
          ids.foreach(id => assertEquals(a.handle(get(s"/v1/evidence/$id")).status, 200, id))
      assertEquals(state, "SUCCEEDED")
    }
    a.shutdown()
  }

  test("MAJOR-2: a workflow result that loses to the timeout indexes no evidence") {
    val wf = workflow(world())
    val returned = java.util.concurrent.atomic.AtomicBoolean(false)
    val late = FixedRunner { req =>
      val until = System.currentTimeMillis() + 500
      while System.currentTimeMillis() < until do
        try Thread.sleep(10)
        catch case _: InterruptedException => ()
      val r = wf.run(req)
      returned.set(true)
      r
    }
    val cfg = config().copy(requestTimeout = 150.millis, syncWindow = 20.millis)
    val a = app(Some(late), cfg)
    val jobId = a.handle(post(query(adaQ))).obj("jobId").str
    assert(a.registry.get(jobId).get.await(5000).isDefined)
    assertEquals(a.handle(get(s"/v1/jobs/$jobId")).obj("state").str, "TIMED_OUT")
    val end = System.currentTimeMillis() + 5000
    while !returned.get && System.currentTimeMillis() < end do Thread.sleep(5)
    assert(returned.get, "the late ANSWERED result arrived")
    Thread.sleep(50)
    assertEquals(a.evidenceIndex.size, 0, "the losing result indexed nothing")
    assertEquals(a.handle(get(s"/v1/jobs/$jobId")).obj("state").str, "TIMED_OUT")
    a.shutdown()
  }
