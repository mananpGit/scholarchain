package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.storage.StorageError

import java.util.concurrent.CountDownLatch
import scala.concurrent.duration.DurationInt

/** `POST /v1/query`, jobs and their typed errors (LOCAL/FIXTURE: real rag workflow over storage
  * fakes and a scripted model).
  */
class QueryApiSuite extends FunSuite:
  private val adaQ = "How many publications does Ada Graphwell have?"

  test("a synchronous query returns 200 with the verified answer and rag's bundle references") {
    val w = world()
    val runner = TestRunner(workflow(w))
    val a = app(Some(runner))
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 200, r.obj.toString)
    val body = r.obj
    assertEquals(body("schemaVersion").str, "scholarchain-query-response.v1")
    assert(body("queryId").str.startsWith("qry_"))
    assert(body("jobId").str.startsWith("job_"))
    val result = body("result").obj
    assertEquals(result("schemaVersion").str, WorkflowSchema)
    assertEquals(result("status").str, "ANSWERED")
    assertEquals(result("requestId").str, body("queryId").str, "the query ID is the audit key")
    assert(
      result("answer").str.startsWith("Ada Graphwell has 4 publications"),
      result("answer").str
    )
    // Evidence-bundle references are rag's, unchanged.
    val bundle = result("evidenceBundle").obj
    assertEquals(body("evidenceBundleId").str, bundle("bundleId").str)
    val ids = bundle("deterministicEvidence").arr.map(_("evidenceId").str).toSeq
    assertEquals(body("evidenceIds").arr.map(_.str).toSeq, ids)
    assert(r.header("X-Request-Id").exists(_.startsWith("req_")))
    assertEquals(w.audit.items.size, 1, "the workflow wrote its audit")
    assertEquals(runner.calls.get, 1)
    a.shutdown()
  }

  test("the server generates request and query IDs; a client-supplied ID is ignored") {
    val a = app(Some(TestRunner(workflow(world()))))
    val r = a.handle(
      post(
        query(adaQ),
        Auth ++ Seq("Content-Type" -> "application/json", "X-Request-Id" -> "client-chosen-id")
      )
    )
    assertEquals(r.status, 200)
    assert(r.header("X-Request-Id").exists(_.startsWith("req_")))
    assertNotEquals(r.header("X-Request-Id"), Some("client-chosen-id"))
    // A requestId or queryId in the body is an unknown field, not an override.
    val bad = a.handle(post(query(adaQ, "requestId" -> ujson.Str("mine-12345678"))))
    assertEquals(bad.status, 400)
    assertEquals(code(bad), "INVALID_REQUEST")
    assertEquals(
      bad.obj("error")("details")("unknownFields").arr.map(_.str).toSeq,
      Seq("requestId")
    )
    a.shutdown()
  }

  test("asynchronous path: mode=async returns 202 with a job reference, then the result") {
    val gate = CountDownLatch(1)
    val runner = TestRunner(workflow(world()), Some(gate))
    val a = app(Some(runner))
    val r = a.handle(post(query(adaQ, "mode" -> ujson.Str("async"))))
    assertEquals(r.status, 202)
    val job = r.obj
    val jobId = job("jobId").str
    assertEquals(r.header("Location"), Some(s"/v1/jobs/$jobId"))
    assert(Set("QUEUED", "RUNNING")(job("state").str))
    assertEquals(job("links")("result").str, s"/v1/jobs/$jobId/result")
    // While running, the result route answers 202 with the job.
    val pending = a.handle(get(s"/v1/jobs/$jobId/result"))
    assertEquals(pending.status, 202)
    gate.countDown()
    val done = awaitJob(a, jobId)
    assertEquals(done("state").str, "SUCCEEDED")
    assert(done("startedAt").strOpt.isDefined && done("finishedAt").strOpt.isDefined)
    assertEquals(done("stage").str, "completed")
    assert(done("stagesExecuted").arr.map(_.str).contains("plan"))
    val result = a.handle(get(s"/v1/jobs/$jobId/result"))
    assertEquals(result.status, 200)
    assertEquals(result.obj("result")("status").str, "ANSWERED")
    a.shutdown()
  }

  test("a query that outlasts the sync window returns 202; a short sync window is honoured") {
    val gate = CountDownLatch(1)
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_QUERY_SYNC_WINDOW" -> "100ms"))
    val a = app(Some(TestRunner(workflow(world()), Some(gate))), cfg)
    val t0 = System.nanoTime()
    val r = a.handle(post(query(adaQ)))
    val waited = (System.nanoTime() - t0) / 1000000
    assertEquals(r.status, 202)
    assert(waited >= 90 && waited < 3000, s"waited $waited ms")
    gate.countDown()
    assertEquals(awaitJob(a, r.obj("jobId").str)("state").str, "SUCCEEDED")
    a.shutdown()
  }

  test("invalid JSON, a non-object body, deep nesting and a wrong content type are refused") {
    val a = app(Some(TestRunner(workflow(world()))))
    val cases = Seq(
      "{not json" -> "INVALID_JSON",
      "" -> "INVALID_JSON",
      "[1,2]" -> "INVALID_REQUEST",
      ("[" * 40) + ("]" * 40) -> "INVALID_JSON",
      """{"question": 7}""" -> "INVALID_REQUEST",
      """{"question": "   "}""" -> "INVALID_REQUEST",
      """{"question": "ok?", "mode": "later"}""" -> "INVALID_REQUEST",
      """{"question": "ok?", "includeDatasetExcerpts": "yes"}""" -> "INVALID_REQUEST",
      s"""{"question": "${"x" * 1001}"}""" -> "INVALID_REQUEST"
    )
    cases.foreach { (body, expected) =>
      val r = a.handle(post(body))
      assertEquals(r.status, 400, body.take(40))
      assertEquals(code(r), expected, body.take(40))
      assertEquals(r.obj("error")("schemaVersion").str, "scholarchain-error.v2")
    }
    val invalidUtf8 = scholarchain.services.http.ApiRequest.of(
      "POST",
      "/v1/query",
      None,
      Auth :+ ("Content-Type" -> "application/json"),
      Array(0x7b.toByte, 0xff.toByte, 0x7d.toByte)
    )
    assertEquals(code(a.handle(invalidUtf8)), "INVALID_JSON")
    val noType = a.handle(post(query(adaQ), Auth))
    assertEquals(noType.status, 415)
    assertEquals(code(noType), "UNSUPPORTED_MEDIA_TYPE")
    a.shutdown()
  }

  test("an unsupported query constraint is 422 UNSUPPORTED_CONSTRAINT naming the key") {
    val runner = TestRunner(workflow(world()))
    val a = app(Some(runner))
    val r = a.handle(post(query(adaQ, "constraints" -> ujson.Obj("venue" -> "VLDB"))))
    assertEquals(r.status, 422)
    assertEquals(code(r), "UNSUPPORTED_CONSTRAINT")
    assertEquals(r.obj("error")("details")("unsupported").arr.map(_.str).toSeq, Seq("venue"))
    assertEquals(r.obj("error")("details")("supported").arr.size, 0)
    assertEquals(runner.calls.get, 0, "no workflow run for a refused request")
    // An empty constraints object is accepted.
    assertEquals(a.handle(post(query(adaQ, "constraints" -> ujson.Obj()))).status, 200)
    a.shutdown()
  }

  test("body size limit from config: an oversized body is 413 PAYLOAD_TOO_LARGE") {
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_HTTP_MAX_REQUEST_BODY_BYTES" -> "64"))
    val a = app(Some(TestRunner(workflow(world()))), cfg)
    val r = a.handle(post(query("x" * 200)))
    assertEquals(r.status, 413)
    assertEquals(code(r), "PAYLOAD_TOO_LARGE")
    assertEquals(r.obj("error")("details")("maxRequestBodyBytes").num.toInt, 64)
    a.shutdown()
  }

  test("Idempotency-Key: same key and body replays the stored result; a different body is 409") {
    val runner = TestRunner(workflow(world()))
    val a = app(Some(runner))
    val h =
      Auth ++ Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "client-key-0001")
    val first = a.handle(post(query(adaQ), h))
    assertEquals(first.status, 200)
    // Same body with other whitespace and key order: the canonical body is the same.
    val again = a.handle(post(s"""{ "mode":"auto",  "question" : "$adaQ" }""", h))
    assertEquals(again.status, 200)
    assertEquals(again.header("Idempotent-Replayed"), Some("true"))
    assertEquals(again.obj("queryId").str, first.obj("queryId").str)
    assertEquals(again.obj("jobId").str, first.obj("jobId").str)
    assertEquals(runner.calls.get, 1, "the workflow ran once")
    val conflict = a.handle(post(query("How many publications does Ben Spectral have?"), h))
    assertEquals(conflict.status, 409)
    assertEquals(code(conflict), "IDEMPOTENCY_KEY_CONFLICT")
    assertEquals(runner.calls.get, 1)
    // Without a key, every POST is a new query with a new query ID.
    val other = a.handle(post(query(adaQ)))
    assertNotEquals(other.obj("queryId").str, first.obj("queryId").str)
    val badKey = a.handle(
      post(
        query(adaQ),
        Auth ++ Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "a b")
      )
    )
    assertEquals(code(badKey), "INVALID_IDEMPOTENCY_KEY")
    a.shutdown()
  }

  test("REQUEST_ID_REUSED from the audit maps to 409 REQUEST_ID_REUSED with no answer") {
    val audit = FailingAudit(StorageError.Conflict("dynamodb", "requestId", "exists"))
    val a = app(Some(TestRunner(workflow(world(audit = Some(audit))))))
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 409)
    assertEquals(code(r), "REQUEST_ID_REUSED")
    val err = r.obj("error")
    assertEquals(err("details")("abstentionReason").str, "REQUEST_ID_REUSED")
    assertEquals(err("details")("auditWritten").bool, false)
    assert(err("retryable").bool)
    assert(!ujson.write(r.obj).contains("Ada Graphwell has"), "no answer text is served")
    a.shutdown()
  }

  test("an unavailable audit is 503 AUDIT_UNAVAILABLE (no answer without its audit)") {
    val audit = FailingAudit(StorageError.ServiceFailure("dynamodb", "SdkClientException"))
    val a = app(Some(TestRunner(workflow(world(audit = Some(audit))))))
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 503)
    assertEquals(code(r), "AUDIT_UNAVAILABLE")
    assert(!ujson.write(r.obj).contains("4 publications"))
    a.shutdown()
  }

  test("a content abstention is an answer: 200 with status ABSTAINED") {
    val a = app(Some(TestRunner(workflow(world()))))
    val r = a.handle(post(query("How many publications does Wei Zhang have?")))
    assertEquals(r.status, 200)
    assertEquals(r.obj("result")("status").str, "ABSTAINED")
    assertEquals(r.obj("result")("abstention")("reason").str, "RESEARCHER_AMBIGUOUS")
    a.shutdown()
  }

  test("without a workflow the query route is 503 NOT_READY") {
    val a = app(None)
    val r = a.handle(post(query(adaQ)))
    assertEquals(r.status, 503)
    assertEquals(code(r), "NOT_READY")
    assertEquals(r.header("Retry-After"), Some("30"))
    a.shutdown()
  }

  test("job routes: malformed and unknown job IDs, unknown query parameters") {
    val a = app(Some(TestRunner(workflow(world()))))
    assertEquals(code(a.handle(get("/v1/jobs/nope"))), "INVALID_ID")
    val unknown = "job_" + "0" * 32
    assertEquals(a.handle(get(s"/v1/jobs/$unknown")).status, 404)
    assertEquals(code(a.handle(get(s"/v1/jobs/$unknown"))), "JOB_NOT_FOUND")
    assertEquals(code(a.handle(get(s"/v1/jobs/$unknown", "debug=1"))), "INVALID_PARAMETER")
    assertEquals(
      code(a.handle(get(s"/v1/jobs/$unknown/result", "includeDatasetExcerpts=maybe"))),
      "INVALID_PARAMETER"
    )
    a.shutdown()
  }

  test("unknown routes are 404 NOT_FOUND and a wrong method is 405 with Allow") {
    val a = app(Some(TestRunner(workflow(world()))))
    val nf = a.handle(get("/v2/query"))
    assertEquals(nf.status, 404)
    assertEquals(code(nf), "NOT_FOUND")
    val m = a.handle(get("/v1/query"))
    assertEquals(m.status, 405)
    assertEquals(code(m), "METHOD_NOT_ALLOWED")
    assertEquals(m.header("Allow"), Some("POST"))
    a.shutdown()
  }

  test("trace IDs: a valid X-Trace-Id or traceparent is propagated; X-Request-Id always set") {
    val a = app(None)
    val t = a.handle(get("/healthz", headers = Seq("X-Trace-Id" -> "client-trace-0001")))
    assertEquals(t.header("X-Trace-Id"), Some("client-trace-0001"))
    val tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    val w3c = a.handle(get("/healthz", headers = Seq("traceparent" -> tp)))
    assertEquals(w3c.header("traceparent"), Some(tp))
    assertEquals(w3c.header("X-Trace-Id"), Some("4bf92f3577b34da6a3ce929d0e0e4736"))
    val bad = a.handle(get("/healthz", headers = Seq("X-Trace-Id" -> "bad trace\nid")))
    assert(bad.header("X-Trace-Id").exists(_.startsWith("trc_")))
    assert(bad.header("X-Request-Id").exists(_.startsWith("req_")))
    assertEquals(bad.header("Cache-Control"), Some("no-store"))
    assertEquals(bad.header("X-Content-Type-Options"), Some("nosniff"))
    a.shutdown()
  }

  private val WorkflowSchema = "collab-workflow-response.v2"
