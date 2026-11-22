package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.api.{ApiError, ErrorCode}
import scholarchain.services.app.*

/** The typed error model and the idempotency store (LOCAL/FIXTURE). */
class ErrorModelSuite extends FunSuite:
  test("error codes are stable, unique, and each has one HTTP status") {
    val wires = ErrorCode.values.map(_.wire).toSeq
    assertEquals(wires.distinct.size, wires.size)
    assert(wires.forall(_.matches("^[A-Z][A-Z_]+$")))
    ErrorCode.values.foreach(c => assertEquals(ErrorCode.fromWire(c.wire), Some(c)))
    assert(
      ErrorCode.values.forall(c =>
        Set(400, 401, 404, 405, 409, 410, 413, 415, 422, 500, 502, 503, 504)(c.status)
      )
    )
    val json =
      ApiError(ErrorCode.CircuitOpen, "m", retryAfterSeconds = Some(3)).toJson("req_1", "trc_1")
    assertEquals(json("error")("code").str, "CIRCUIT_OPEN")
    assertEquals(json("error")("status").num.toInt, 503)
    assertEquals(json("error")("retryable").bool, true)
    assertEquals(ApiError.safeName("venue"), "venue")
    assertEquals(ApiError.safeName("<script>"), "(not shown)")
  }

  test("an idempotency record lives until its TTL; then the key is free again") {
    val clock = ManualClock()
    val store = IdempotencyStore(1000, 10, clock)
    assert(store.put("key-0000001", IdempotencyRecord("fp1", "job_a")))
    assert(!store.put("key-0000001", IdempotencyRecord("fp1", "job_b")), "never overwritten")
    assertEquals(store.lookup("key-0000001"), Some(IdempotencyRecord("fp1", "job_a")))
    clock.advance(1001)
    assertEquals(store.lookup("key-0000001"), None)
    assert(store.put("key-0000001", IdempotencyRecord("fp2", "job_d")))
  }

  test("review m1: a full idempotency store refuses new keys and never drops a live record") {
    val store = IdempotencyStore(60000, 2, ManualClock())
    assert(store.put("key-0000001", IdempotencyRecord("f", "job_1")))
    assert(store.put("key-0000002", IdempotencyRecord("f", "job_2")))
    assert(!store.hasRoom)
    assert(!store.put("key-0000003", IdempotencyRecord("f", "job_3")))
    assertEquals(store.lookup("key-0000001"), Some(IdempotencyRecord("f", "job_1")))
    assertEquals(store.size, 2)
  }

  private def classify(r: scholarchain.rag.workflow.WorkflowResponse) =
    val (o, downstream) = Outcomes.classify(r)
    val code = o match
      case JobOutcome.Failed(e, _) => e.code.wire
      case JobOutcome.Succeeded(_) => "SUCCEEDED"
    (code, downstream)

  private def run(w: World, model: scholarchain.rag.workflow.LlmClient = llm()) =
    workflow(w, model).run(
      scholarchain.rag.workflow.WorkflowRequest("qry_test-0001", adaQ)
    )

  private val adaQ = "How many publications does Ada Graphwell have?"

  test("review m5: every infrastructure abstention maps to its code and breaker signal") {
    import scholarchain.storage.StorageError
    val failingGraph = FixtureGraph()
    failingGraph.failWith = Some(StorageError.ServiceFailure("neptune", "SdkClientException"))
    val storeFailure = run(world(graph = failingGraph))
    assertEquals(storeFailure.abstention.map(_.reason.wire), Some("STORE_FAILURE"))
    assertEquals(classify(storeFailure), ("DOWNSTREAM_FAILURE", true))

    val auditDown = run(
      world(audit =
        Some(FailingAudit(StorageError.ServiceFailure("dynamodb", "SdkClientException")))
      )
    )
    assertEquals(auditDown.abstention.map(_.reason.wire), Some("AUDIT_UNAVAILABLE"))
    assertEquals(classify(auditDown), ("AUDIT_UNAVAILABLE", true))

    val deadline = run(world(), llm(timeout = true))
    assertEquals(deadline.abstention.map(_.reason.wire), Some("DEADLINE_EXCEEDED"))
    assertEquals(classify(deadline), ("WORKFLOW_DEADLINE_EXCEEDED", true))

    val reused = run(
      world(audit = Some(FailingAudit(StorageError.Conflict("dynamodb", "requestId", "exists"))))
    )
    assertEquals(reused.abstention.map(_.reason.wire), Some("REQUEST_ID_REUSED"))
    assertEquals(classify(reused), ("REQUEST_ID_REUSED", false))

    val answered = run(world())
    assertEquals(answered.status, "ANSWERED")
    assertEquals(classify(answered), ("SUCCEEDED", false))
    val abstained = workflow(world()).run(
      scholarchain.rag.workflow.WorkflowRequest(
        "qry_test-0002",
        "How many publications does Wei Zhang have?"
      )
    )
    assertEquals(abstained.abstention.map(_.reason.wire), Some("RESEARCHER_AMBIGUOUS"))
    assertEquals(classify(abstained), ("SUCCEEDED", false), "a content abstention is an answer")
  }

  test("review m6: explain's auditAvailable reflects whether the audit write succeeded") {
    import scholarchain.storage.StorageError
    val down = app(
      Some(
        TestRunner(
          workflow(
            world(audit =
              Some(FailingAudit(StorageError.ServiceFailure("dynamodb", "SdkClientException")))
            )
          )
        )
      )
    )
    val failed = down.handle(post(query(adaQ)))
    assertEquals(code(failed), "AUDIT_UNAVAILABLE")
    val qid = failed.obj("error")("details")("queryId").str
    val x = down.handle(get(s"/v1/explain/$qid")).obj
    assertEquals(x("auditAvailable").bool, false)
    assertEquals(x("workflowResponseAvailable").bool, true)
    val up = app(Some(TestRunner(workflow(world()))))
    val ok = up.handle(post(query(adaQ)))
    assertEquals(
      up.handle(get(s"/v1/explain/${ok.obj("queryId").str}")).obj("auditAvailable").bool,
      true
    )
    down.shutdown()
    up.shutdown()
  }
