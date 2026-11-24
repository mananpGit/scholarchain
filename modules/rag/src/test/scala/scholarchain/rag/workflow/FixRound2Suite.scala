package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.core.config.RequestPathConfig
import scholarchain.core.model.VectorDocumentType
import scholarchain.rag.RagFixtures.res
import scholarchain.rag.embedding.{Embedder, EmbeddingError, Embeddings, HttpReply, InputType}
import scholarchain.rag.llm.{AnthropicMessagesClient, AnthropicSettings, LlmKeySource, LlmTransport}
import scholarchain.rag.workflow.Scripted.*
import scholarchain.storage.StorageError
import scholarchain.storage.fakes.InMemorySecretSource
import scholarchain.storage.neptune.GraphQueries
import scholarchain.storage.ports.{GraphReader, MetadataFilter, ReadQuery, VectorStore}

import java.net.URI
import java.time.Duration
import scala.concurrent.duration.DurationInt

/** Workflow-level tests of Phase 9 fix round 2: fixed error text (item 4), the deadline and the
  * audit reserve (item 6), the replay behaviour (item 8), the institution note (item 9) and the
  * refusing renderer (item 10). Offline: in-memory stores, scripted or canned models.
  */
class FixRound2Suite extends FunSuite:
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
      embedder: Embedder = CollabWorld.embedder,
      settings: WorkflowSettings = WorkflowSettings(),
      clock: Clock = CollabWorld.tickingClock(),
      now: () => java.time.Instant = () => CollabWorld.Now
  ) = CollaborationWorkflow(ports, client, embedder, settings, clock, now)

  // ---- Item 4: no storage, embedder or provider text in answers or abstentions --------------

  private val Sentinel = "SENTINEL_7f3a_table/secret-key-path"

  private def assertNoSentinel(r: WorkflowResponse): Unit =
    assert(!r.answer.contains(Sentinel), r.answer)
    r.abstention.foreach(a => assert(!a.detail.contains(Sentinel), a.detail))
    assert(!ujson.write(r.toJson).contains(Sentinel), "the response JSON holds the sentinel")
    assert(!ujson.write(r.audit.toJson).contains(Sentinel), "the audit holds the sentinel")

  test("item 4: a store error's text never reaches the abstention (resolution failure)") {
    val s = CollabWorld.stores()
    s.graph.failWith = Some(StorageError.ServiceFailure("neptune:Query", Sentinel))
    val r = workflow(s.ports, Scripted.client(Seq(adaPlan), Seq(adaMetric)))
      .run(WorkflowRequest("sentinel-resolve-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.StoreFailure))
    assert(r.abstention.get.detail.contains("service failure"), r.abstention.get.detail)
    assertNoSentinel(r)
  }

  test("item 4: a store error in retrieval leaves a fixed note in the answer") {
    val s = CollabWorld.stores()
    val failingWorks: GraphReader = (q: ReadQuery) =>
      if q.text == GraphQueries.WorksText then
        Left(StorageError.RetriesExhausted("neptune:Query", 3, Sentinel))
      else s.graph.read(q)
    val r = workflow(
      s.ports.copy(graph = failingWorks),
      Scripted.client(Seq(plan(Seq("maximum-team-size"), Seq("Ada Graphwell"))), Seq(adaMetric))
    ).run(WorkflowRequest("sentinel-retrieve-1", Question))
    assertEquals(r.status, "ANSWERED", r.answer)
    assert(r.bundle.get.missing.exists(_.code == MissingCodes.StoreFailure))
    assert(
      r.answer.contains(s"Not available: ${MissingCodes.message(MissingCodes.StoreFailure)}"),
      r.answer
    )
    assertNoSentinel(r)
  }

  private final class FailingEmbedder extends Embedder:
    def provider = "test"
    def modelId = "failing"
    def dimension = 1024
    def embed(texts: Seq[String], t: InputType): Either[EmbeddingError, Embeddings] =
      Left(EmbeddingError.Rejected(400, Sentinel))

  test("item 4: an embedder error's text never reaches the answer") {
    val s = CollabWorld.stores()
    val r = workflow(
      s.ports,
      Scripted.client(
        Seq(plan(Seq("metric-lookup", "semantic-explanation"), Seq("Ada Graphwell"))),
        Seq(adaMetric)
      ),
      embedder = FailingEmbedder()
    ).run(WorkflowRequest("sentinel-embed-1", Question))
    assertEquals(r.status, "ANSWERED", r.answer)
    assert(r.bundle.get.missing.exists(_.code == MissingCodes.SemanticUnavailable))
    assert(r.answer.contains(MissingCodes.message(MissingCodes.SemanticUnavailable)), r.answer)
    assertNoSentinel(r)
  }

  test("item 4: a vector store error's text never reaches the answer") {
    val s = CollabWorld.stores()
    val base = s.ports.vectors
    val failing: VectorStore = new VectorStore:
      def put(i: String, v: Seq[scholarchain.storage.ports.VectorRecord]) = base.put(i, v)
      def get(i: String, k: Seq[scholarchain.core.ids.VectorKey]) = base.get(i, k)
      def query(i: String, v: Array[Float], k: Int, f: Option[MetadataFilter]) =
        Left(StorageError.ServiceFailure("s3vectors:QueryVectors", s"index $i $Sentinel"))
      def describe(i: String) = base.describe(i)
    val r = workflow(
      s.ports.copy(vectors = failing),
      Scripted.client(
        Seq(plan(Seq("metric-lookup", "semantic-explanation"), Seq("Ada Graphwell"))),
        Seq(adaMetric)
      )
    ).run(WorkflowRequest("sentinel-vector-1", Question))
    assertEquals(r.status, "ANSWERED", r.answer)
    assertNoSentinel(r)
  }

  test("item 4: provider error text never reaches the abstention or the LLM error") {
    val body = ujson.write(
      ujson.Obj("error" -> ujson.Obj("type" -> "invalid_request_error", "message" -> Sentinel))
    )
    val transport: LlmTransport = (_: URI, _: Seq[(String, String)], _: String, _: Duration) =>
      Right(HttpReply(400, Map.empty, body))
    val client = AnthropicMessagesClient(
      AnthropicSettings("claude-test-model", Some("scholarchain/test/llm-api-key")),
      LlmKeySource.fromSecretSource(
        InMemorySecretSource(Map("scholarchain/test/llm-api-key" -> "test-placeholder-llm-key"))
      ),
      transport,
      _ => ()
    )
    val direct = client.complete(LlmRequest("collab-planner.v1", "s", "u", 10))
    assertEquals(direct, Left(LlmError.Rejected(400, "invalid_request_error")))
    val r = workflow(CollabWorld.stores().ports, client)
      .run(WorkflowRequest("sentinel-llm-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.PlanInvalid))
    assertEquals(
      r.abstention.get.detail,
      "no valid plan after 1 attempt(s): model request rejected with HTTP 400"
    )
    assertNoSentinel(r)
  }

  test("HTTP 400: the provider message reaches the WARN log only, never the public response") {
    val providerMsg = s"`temperature` is deprecated for this model. $Sentinel"
    val body = ujson.write(
      ujson.Obj("error" -> ujson.Obj("type" -> "invalid_request_error", "message" -> providerMsg))
    )
    val sent = collection.mutable.ArrayBuffer.empty[String]
    val log = collection.mutable.ArrayBuffer.empty[String]
    val transport: LlmTransport = (_: URI, _: Seq[(String, String)], b: String, _: Duration) =>
      sent += b
      Right(HttpReply(400, Map.empty, body))
    val client = AnthropicMessagesClient(
      AnthropicSettings("claude-test-model", Some("scholarchain/test/llm-api-key")),
      LlmKeySource.fromSecretSource(
        InMemorySecretSource(Map("scholarchain/test/llm-api-key" -> "test-placeholder-llm-key"))
      ),
      transport,
      _ => (),
      warn = m => log += m
    )
    // The error value: summary and describe (describe feeds StructuredFailure.reasons).
    val e = client.complete(LlmRequest("collab-planner.v1", "s", "u", 10)).left.toOption.get
    assertEquals(e, LlmError.Rejected(400, "invalid_request_error"))
    Seq(e.summary, e.describe).foreach { s =>
      assert(!s.contains(Sentinel) && !s.contains("deprecated for this model"), s)
    }
    sent.clear()
    log.clear()
    val r = workflow(CollabWorld.stores().ports, client)
      .run(WorkflowRequest("llm-400-log-only-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.PlanInvalid))
    assertEquals(
      r.abstention.get.detail,
      "no valid plan after 1 attempt(s): model request rejected with HTTP 400"
    )
    // Public surfaces: abstention detail, answer, response JSON and audit (assertNoSentinel).
    assertNoSentinel(r)
    Seq(r.abstention.get.detail, r.answer, ujson.write(r.toJson), ujson.write(r.audit.toJson))
      .foreach(s => assert(!s.contains("deprecated for this model"), s))
    // The log holds the provider's type and message. The adapter adds no key and no request
    // text of its own (this provider message quotes none; a quoting provider message would be
    // logged as is, see AnthropicMessagesClientSuite).
    assertEquals(sent.size, 1)
    assertEquals(log.size, 1)
    assert(log.head.contains(s"invalid_request_error: $providerMsg"), log.head)
    assert(!log.head.contains("test-placeholder-llm-key"), log.head)
    assert(!log.head.contains(sent.head) && !log.head.contains("\"messages\""), log.head)
    assert(!log.head.contains(Question), log.head)
  }

  test("item 4: an insufficient-evidence abstention lists codes, never details") {
    val r = workflow(
      CollabWorld.stores().ports,
      Scripted.client(Seq(plan(Seq("bridge-ranking"))), Nil)
    ).run(WorkflowRequest("codes-only-1", "Who are the top bridge researchers?"))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.InsufficientEvidence))
    assertEquals(
      r.abstention.get.detail,
      s"missing evidence: ${MissingCodes.BridgeNotAvailable}"
    )
  }

  // ---- Item 9: the institution "Not available" note ------------------------------------------

  test("item 9: an unconfirmed institution is described generically, never by the copied text") {
    val institution = "Quantum Basket Institute"
    val q = s"How many publications does Ada Graphwell at $institution have?"
    val r = workflow(
      CollabWorld.stores().ports,
      Scripted.client(
        Seq(
          plan(
            Seq("metric-lookup", "institution-filter"),
            Seq("Ada Graphwell"),
            institution = Some(institution)
          )
        ),
        Seq(adaMetric)
      )
    ).run(WorkflowRequest("institution-generic-1", q))
    assertEquals(r.status, "ANSWERED", r.answer)
    val note = r.bundle.get.missing.find(_.code == MissingCodes.InstitutionNotConfirmed).get
    assertEquals(
      note.detail,
      "the institution named in the question does not match a stored institution summary exactly"
    )
    assert(
      r.answer.contains(
        "Not available: the institution named in the question does not match a stored institution summary exactly"
      ),
      r.answer
    )
    assert(!r.answer.contains(institution), r.answer)
  }

  // ---- Item 10: the renderer refuses instead of cutting --------------------------------------

  private lazy val smallBundle: EvidenceBundleView =
    val s = CollabWorld.stores()
    val out = scholarchain.rag.RagFixtures.ok(
      CollaborationMetricsAgent(s.ports.metrics).fetch(res("ada"), CollabWorld.Baseline)
    )
    EvidenceBuilder.build(
      "q",
      Seq(ResolvedResearcher("Ada Graphwell", ada, "Ada Graphwell", 0.9, "evd:x")),
      out.evidence,
      Seq(MissingEvidence(MissingCodes.TopicNotConfirmed, "detail")),
      BundleBudget()
    )

  test("item 10: a rendering that cannot fit is refused, never cut through a fence marker") {
    val full = EvidenceRenderer.render(smallBundle, 1000000).get
    // The smallest budget that still renders, found by search; one below it renders nothing.
    val min = (1 to full.length).find(n => EvidenceRenderer.render(smallBundle, n).isDefined).get
    assertEquals(EvidenceRenderer.render(smallBundle, min - 1), None)
    val r = EvidenceRenderer.render(smallBundle, min).get
    assert(r.length <= min)
    import EvidenceRenderer.*
    Seq(TextOpen, TextClose, DataOpen, DataClose).foreach(m =>
      assertEquals(r.split(java.util.regex.Pattern.quote(m), -1).length - 1, 1, m)
    )
    assert(r.endsWith(DataClose), r)
    assert(r.startsWith(WorkflowVersions.EvidenceRendering))
  }

  test("item 10: synthesis abstains before any model call when the bundle cannot be rendered") {
    val client = Scripted.client(Seq(adaPlan), Seq(adaMetric))
    val budget = TokenBudget(maxPromptChars = 4100)
    val agent = AnswerSynthesisAgent(
      client,
      Prompts.synthesis.toOption.get,
      StructuredRetryPolicy(),
      budget
    )
    val out = agent.draft(
      smallBundle,
      PlanParser.parse(Question, adaPlan).toOption.get,
      TokenMeter(budget)
    )
    assertEquals(out.left.map(_.summary), Left(StructuredFailure.EvidenceTooLarge))
    assertEquals(client.calls, 0)
    // In the workflow: the planner runs, synthesis is refused, the answer abstains.
    val wfClient = Scripted.client(Seq(adaPlan), Seq(adaMetric))
    val r = workflow(
      CollabWorld.stores().ports,
      wfClient,
      settings = WorkflowSettings(budget = budget)
    ).run(WorkflowRequest("render-refused-1", Question))
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.BudgetExhausted))
    assertEquals(wfClient.calls, 1, "only the planner was called")
  }

  // ---- Item 6: the deadline and the audit reserve -------------------------------------------

  test("item 6: the audit reserve must cover one store call's bound") {
    intercept[IllegalArgumentException](WorkflowSettings(auditReserveMillis = 2000))
    val d = WorkflowSettings()
    assert(d.auditReserveMillis >= d.storeCallBoundMillis)
    assertEquals(d.stageBudgetMillis, 20000L)
    // Fix round 3 (was 50000): the bound now counts the in-flight operation, the 1 s
    // post-deadline allowance and the audit: S + max(B, C) + C + B = 20 + 15 + 1 + 15 s.
    assertEquals(d.derivedWorstCaseMillis, 51000L)
    // Fix round 4 (was 51000): the documented worst case is the larger of that and the human's
    // form timeout + reserve + B = 35 + 15 + 15 s.
    assertEquals(d.worstCaseMillis, 65000L)
    // Derived from core's request-path config (the reference.conf defaults).
    val rp = RequestPathConfig(3.seconds, 10.seconds, 10.seconds, 10.seconds, 2, 15.seconds)
    val s = WorkflowSettings.forRequestPath(rp)
    assertEquals(
      (s.storeCallBoundMillis, s.auditReserveMillis, s.stageBudgetMillis, s.timeoutMillis),
      (15000L, 15000L, 20000L, 35000L)
    )
  }

  test("item 6: the store gate refuses a call after the deadline without starting it") {
    var t = 0L
    val clock: Clock = () => t
    val d = Deadline(clock, 100)
    val gate = StoreGate.of(d)
    var started = 0
    assertEquals(gate { started += 1; Right(1) }, Right(1))
    t = 101
    assertEquals(gate { started += 1; Right(2) }, Left(StoreGate.Refused))
    assertEquals(started, 1)
    assertEquals(CollaborationWorkflow.errorKind(StoreGate.Refused), "request deadline reached")
  }

  test("item 6: no store read starts after the stage deadline (slow graph, long path search)") {
    val s = CollabWorld.stores()
    val starts = collection.mutable.ArrayBuffer.empty[Long]
    val slow: GraphReader = (q: ReadQuery) =>
      starts += System.nanoTime()
      Thread.sleep(60)
      s.graph.read(q)
    // About ten graph reads resolve the two names (about 600 ms), so the 700 ms stage deadline
    // falls inside the path search, a step of several sequential reads.
    val settings = WorkflowSettings(
      timeoutMillis = 800,
      auditReserveMillis = 100,
      minLlmCallMillis = 50,
      storeCallBoundMillis = 100
    )
    val t0 = System.nanoTime()
    // Ada to Wei Zhang (wz1) is four hops: the bounded search expands many neighbour lists.
    val r = workflow(
      s.ports.copy(graph = slow),
      Scripted.client(
        Seq(
          plan(
            Seq("shortest-path"),
            Seq("Ada Graphwell", "Wei Zhang"),
            institution = Some("Database Systems Laboratory")
          )
        ),
        Seq(adaMetric)
      ),
      settings = settings,
      clock = Clock.system
    ).run(
      WorkflowRequest(
        "gate-graph-1",
        "Find the shortest path from Ada Graphwell to Wei Zhang of Database Systems Laboratory."
      )
    )
    val stage = settings.stageBudgetMillis
    // 30 ms of slack for the clock readings around each check.
    val late = starts.map(x => (x - t0) / 1000000).filter(_ > stage + 30)
    assertEquals(late.toSeq, Nil, s"reads started after the $stage ms stage deadline")
    // The deadline was really reached (so the check above is not vacuous).
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.DeadlineExceeded))
    assert(r.auditWritten)
  }

  test("item 6: semantic retrieval does not wait for an embedder past the deadline") {
    val s = CollabWorld.stores()
    val slow = new Embedder:
      def provider = "test"
      def modelId = "slow"
      def dimension = 1024
      def embed(texts: Seq[String], t: InputType): Either[EmbeddingError, Embeddings] =
        Thread.sleep(3000)
        CollabWorld.embedder.embed(texts, t)
    val agent = SemanticContextAgent(
      s.ports.vectors,
      s.ports.objects,
      slow,
      CollabWorld.indexes,
      s.ports.distanceMetric,
      SemanticLimits(),
      Some(Deadline(Clock.system, 200))
    )
    val t0 = System.nanoTime()
    val out = agent.retrieve(
      Seq(
        SemanticRequest(
          VectorDocumentType.ResearcherProfile,
          "Ada Graphwell",
          Some(MetadataFilter.Eq("researcherId", ada)),
          Some(ada)
        )
      )
    )
    val elapsed = (System.nanoTime() - t0) / 1000000
    assert(elapsed < 1500, s"waited $elapsed ms")
    assertEquals(out.evidence, Nil)
    assertEquals(out.missing.map(_.code), Seq(MissingCodes.SemanticUnavailable))
  }

  // ---- Item 8: replay behaviour (documented, unchanged) --------------------------------------

  test("item 8: a replay with a different wall-clock instant is REQUEST_ID_REUSED") {
    val s = CollabWorld.stores()
    val first = workflow(s.ports, Scripted.client(Seq(adaPlan), Seq(adaMetric)))
      .run(WorkflowRequest("replay-id-1", Question))
    assertEquals(first.status, "ANSWERED")
    // Same request, same outcome, one second later: createdAt differs, so the audit item differs.
    val replay = workflow(
      s.ports,
      Scripted.client(Seq(adaPlan), Seq(adaMetric)),
      now = () => CollabWorld.Now.plusSeconds(1)
    ).run(WorkflowRequest("replay-id-1", Question))
    assertEquals(replay.abstention.map(_.reason), Some(AbstentionReason.RequestIdReused))
    assertEquals(s.audit.items.size, 1)
  }
