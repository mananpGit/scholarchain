package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.rag.embedding.{HttpReply, TransportFailure}
import scholarchain.rag.llm.{AnthropicMessagesClient, AnthropicSettings, LlmKeySource, LlmTransport}
import scholarchain.rag.RagFixtures.res
import scholarchain.rag.workflow.Scripted.*
import scholarchain.storage.StorageError
import scholarchain.storage.fakes.InMemorySecretSource
import scholarchain.storage.ports.{GraphReader, ReadQuery}
import scholarchain.storage.ports.collab.QueryAuditStore

import java.net.URI
import java.time.Duration

/** Workflow-level tests for code-review round 1: the request deadline (F4), audit-or-abstain
  * (F5), and no model-authored text in retry feedback or abstention details. Offline; the only
  * waiting is short real sleeps in fakes.
  */
class ReviewRound1Suite extends FunSuite:
  private val ada = res("ada").value
  private val Question = "How many publications does Ada Graphwell have?"
  private val adaPlan = plan(Seq("metric-lookup"), Seq("Ada Graphwell"))

  private def adaMetric(v: PromptView) =
    val l = v.find("metric", Some(ada), Some("1000-2027")).get
    draft(
      fact("metric", l.handle, value(ada, "publicationCount", num(l.facts("publicationCount"))))
    )

  private def workflow(
      ports: WorkflowStores,
      client: LlmClient,
      settings: WorkflowSettings = WorkflowSettings(),
      clock: Clock = CollabWorld.tickingClock()
  ) =
    CollaborationWorkflow(
      ports,
      client,
      CollabWorld.embedder,
      settings,
      clock,
      () => CollabWorld.Now
    )

  // ---- F5: audit or abstain ---------------------------------------------------------------

  test(
    "F5: when the audit write fails the workflow abstains with AUDIT_UNAVAILABLE and shows no answer"
  ) {
    val s = CollabWorld.stores()
    val failing: QueryAuditStore =
      _ => Left(StorageError.ServiceFailure("dynamodb:PutItem", "throttled"))
    val r = workflow(s.ports.copy(audit = failing), Scripted.client(Seq(adaPlan), Seq(adaMetric)))
      .run(WorkflowRequest("audit-fail-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.AuditUnavailable))
    assertEquals(r.status, "ABSTAINED")
    assert(!r.answer.contains("publications."), r.answer)
    assertEquals((r.claims, r.bundle, r.plan), (Nil, None, None))
    assert(!r.auditWritten)
  }

  test("F5: a reused requestId with a different request abstains with REQUEST_ID_REUSED") {
    val s = CollabWorld.stores()
    val first = workflow(s.ports, Scripted.client(Seq(adaPlan), Seq(adaMetric)))
      .run(WorkflowRequest("reused-id-1", Question))
    assertEquals(first.status, "ANSWERED")
    // An identical replay is idempotent (create-once accepts identical content).
    val replay = workflow(s.ports, Scripted.client(Seq(adaPlan), Seq(adaMetric)))
      .run(WorkflowRequest("reused-id-1", Question))
    assertEquals(replay.status, "ANSWERED")
    val other = "How many publications does Ada Graphwell have in total?"
    val second = workflow(s.ports, Scripted.client(Seq(adaPlan), Seq(adaMetric)))
      .run(WorkflowRequest("reused-id-1", other))
    assertEquals(second.abstention.map(_.reason), Some(AbstentionReason.RequestIdReused))
    assert(!second.answer.contains("publications."), second.answer)
    assert(second.claims.isEmpty && second.bundle.isEmpty)
    assertEquals(s.audit.items.size, 1)
  }

  // ---- F4: one request deadline -------------------------------------------------------------

  // Fix round 2, item 6: the audit reserve must cover one store call's bound, so short test
  // settings name a matching (short) bound.
  private val short =
    WorkflowSettings(
      timeoutMillis = 1500,
      auditReserveMillis = 200,
      minLlmCallMillis = 500,
      storeCallBoundMillis = 200
    )

  test("F4: a slow model stops retrying when the deadline cannot cover another call") {
    val slow = ScriptedLlmClient(
      "slow",
      _ =>
        Thread.sleep(450)
        Right("not json")
    )
    val t0 = System.nanoTime()
    val r = workflow(CollabWorld.stores().ports, slow, short, Clock.system)
      .run(WorkflowRequest("deadline-llm-1", Question))
    val elapsed = (System.nanoTime() - t0) / 1000000
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.DeadlineExceeded))
    // 450 ms per call against a 1,300 ms stage budget and a 500 ms minimum per call: after two
    // attempts only about 400 ms remain, so the planner's third attempt is never started.
    assertEquals(slow.calls, 2)
    assert(elapsed < 1500, elapsed)
  }

  test(
    "F4: each Anthropic call gets min(its timeout, the remaining budget) and no unaffordable retry"
  ) {
    val timeouts = collection.mutable.ArrayBuffer.empty[Long]
    val transport: LlmTransport = (_: URI, _: Seq[(String, String)], _: String, t: Duration) =>
      timeouts += t.toMillis
      Thread.sleep(100)
      Right[TransportFailure, HttpReply](HttpReply(503, Map.empty, ""))
    val client = AnthropicMessagesClient(
      AnthropicSettings(
        "claude-test-model",
        Some("scholarchain/test/llm-api-key"),
        baseDelayMillis = 2000
      ),
      LlmKeySource.fromSecretSource(
        InMemorySecretSource(Map("scholarchain/test/llm-api-key" -> "test-placeholder-llm-key"))
      ),
      transport,
      _ => fail("no backoff sleep may start when the budget cannot cover the retry")
    )
    val t0 = System.nanoTime()
    val r = workflow(CollabWorld.stores().ports, client, short, Clock.system)
      .run(WorkflowRequest("deadline-http-1", Question))
    val elapsed = (System.nanoTime() - t0) / 1000000
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.DeadlineExceeded))
    assertEquals(timeouts.size, 1)
    assert(timeouts.head <= short.stageBudgetMillis, timeouts)
    assert(elapsed < 1500, elapsed)
  }

  test("F4: an Anthropic call with a small budget never uses the 60 s default timeout") {
    val seen = collection.mutable.ArrayBuffer.empty[Long]
    val transport: LlmTransport = (_: URI, _: Seq[(String, String)], _: String, t: Duration) =>
      seen += t.toMillis
      Left[TransportFailure, HttpReply](TransportFailure("HttpTimeoutException", retryable = true))
    val client = AnthropicMessagesClient(
      AnthropicSettings("claude-test-model", Some("scholarchain/test/llm-api-key")),
      LlmKeySource.fromSecretSource(
        InMemorySecretSource(Map("scholarchain/test/llm-api-key" -> "test-placeholder-llm-key"))
      ),
      transport,
      _ => ()
    )
    val out = client.complete(LlmRequest("collab-planner.v2", "s", "u", 10, Some(1500)))
    assert(out.left.exists(_.isInstanceOf[LlmError.Timeout]), out)
    assert(seen.nonEmpty && seen.forall(_ <= 1500), seen)
  }

  test("F4: a slow store exhausts the deadline and the workflow abstains before synthesis") {
    val s = CollabWorld.stores()
    val slowGraph = new GraphReader:
      def read(q: ReadQuery) =
        Thread.sleep(150)
        s.graph.read(q)
    val client = Scripted.client(Seq(adaPlan), Seq(adaMetric))
    val settings =
      WorkflowSettings(
        timeoutMillis = 600,
        auditReserveMillis = 100,
        minLlmCallMillis = 100,
        storeCallBoundMillis = 100
      )
    val r = workflow(s.ports.copy(graph = slowGraph), client, settings, Clock.system)
      .run(WorkflowRequest("deadline-store-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.DeadlineExceeded))
    assertEquals(client.calls, 1, "the synthesis call is never made")
    assert(r.auditWritten)
  }

  // ---- No model-authored text in feedback or abstention details ----------------------------

  private val Marker = "ZQX_MODEL_MARKER_7731"

  test("planner output text never reaches the retry prompt or the abstention") {
    val prompts = collection.mutable.ArrayBuffer.empty[String]
    val evil = ujson.write(
      ujson.Obj(
        "schemaVersion" -> WorkflowVersions.QueryPlanSchema,
        "operations" -> ujson.Arr(s"op-$Marker"),
        "researcherNames" -> ujson.Arr(s"$Marker Person"),
        "windows" -> ujson.Arr(ujson.Obj("startYear" -> 1990, "endYear" -> 1999)),
        "topic" -> s"topic $Marker",
        "rankingMetric" -> s"metric-$Marker",
        s"key_$Marker" -> 1
      )
    )
    val client = ScriptedLlmClient("m", r => { prompts += r.user; Right(evil) })
    val r =
      workflow(CollabWorld.stores().ports, client).run(WorkflowRequest("marker-plan-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.PlanInvalid))
    assertEquals(prompts.size, 3)
    assert(prompts.forall(!_.contains(Marker)), "no retry prompt carries the model's text")
    assert(!r.answer.contains(Marker), r.answer)
    assert(!ujson.write(r.toJson).contains(Marker))
  }

  test("synthesis output text never reaches the retry prompt or the abstention") {
    val prompts = collection.mutable.ArrayBuffer.empty[String]
    val evil = ujson.write(
      ujson.Obj(
        "schemaVersion" -> WorkflowVersions.AnswerDraftSchema,
        "claims" -> ujson.Arr(
          ujson.Obj(
            "type" -> s"type-$Marker",
            "text" -> "x",
            s"extra_$Marker" -> true,
            "values" -> ujson.Arr(ujson.Obj("field" -> Marker, "value" -> Marker))
          )
        ),
        s"top_$Marker" -> 1
      )
    )
    val client = ScriptedLlmClient(
      "m",
      r =>
        if r.promptLabel == WorkflowVersions.PlannerPrompt then Right(adaPlan)
        else
          prompts += r.user
          Right(evil)
    )
    val r =
      workflow(CollabWorld.stores().ports, client).run(WorkflowRequest("marker-syn-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.SynthesisInvalid))
    assertEquals(prompts.size, 3)
    assert(prompts.forall(!_.contains(Marker)))
    assert(!r.answer.contains(Marker), r.answer)
    assert(!r.abstention.get.detail.contains(Marker))
  }

  test("an unresolvable name in the plan is not repeated in the abstention text") {
    val q = "How many publications does Zed Nobody have?"
    val r = workflow(
      CollabWorld.stores().ports,
      Scripted.client(Seq(plan(Seq("metric-lookup"), Seq("Zed Nobody"))), Nil)
    ).run(WorkflowRequest("marker-name-1", q))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.ResearcherNotFound))
    assert(!r.abstention.get.detail.contains("Zed Nobody"), r.abstention.get.detail)
  }
