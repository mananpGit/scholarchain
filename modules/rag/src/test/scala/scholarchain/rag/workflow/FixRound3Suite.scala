package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.core.model.VectorDocumentType
import scholarchain.rag.RagFixtures.res
import scholarchain.rag.embedding.{Embedder, EmbeddingError, Embeddings, InputType}
import scholarchain.rag.workflow.Scripted.*

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.jdk.CollectionConverters.*

/** Phase 9 fix round 3: minors 2 (requestId), 3 (institution names in abstentions), 4 (bounded
  * embedder pool) and the worst-case formula of [[WorkflowSettings]]. Minors 5 and 6 are in
  * `scholarchain.rag.llm.FixRound3LlmSuite`.
  */
class FixRound3Suite extends FunSuite:
  private val Question = "How many publications does Ada Graphwell have?"

  private def runWith(requestId: String, question: String = Question) =
    val s = CollabWorld.stores()
    val c = Scripted.client(Seq(plan(Seq("metric-lookup"), Seq("Ada Graphwell"))), Nil)
    val wf = CollaborationWorkflow(
      s.ports,
      c,
      CollabWorld.embedder,
      clock = CollabWorld.tickingClock(),
      now = () => CollabWorld.Now
    )
    (wf.run(WorkflowRequest(requestId, question)), c, s)

  // ---- Minor 2: null, empty or blank requestId ----------------------------------------------

  test("minor 2: a null requestId abstains with QUESTION_INVALID, never throws, writes no audit") {
    val (r, c, s) = runWith(null)
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.QuestionInvalid))
    assertEquals(r.abstention.map(_.detail), Some("requestId is missing or blank"))
    assertEquals(r.status, "ABSTAINED")
    assertEquals(r.requestId, "")
    assertEquals(r.auditWritten, false)
    assertEquals(s.audit.items.size, 0)
    assertEquals(c.calls, 0)
    // The response serialises (no null reaches the JSON writer).
    assert(ujson.write(r.toJson).contains("\"requestId\":\"\""))
  }

  test("minor 2: an empty or blank requestId abstains the same way") {
    Seq("", "   ", "\t\n", " " * 20).foreach { id =>
      val (r, c, s) = runWith(id)
      assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.QuestionInvalid), id)
      assertEquals(r.abstention.map(_.detail), Some("requestId is missing or blank"), id)
      assertEquals(r.requestId, "", id)
      assertEquals(r.auditWritten, false, id)
      assertEquals(s.audit.items.size, 0, id)
      assertEquals(c.calls, 0, id)
    }
    // A malformed (non-blank) ID: same reason, the shape detail, never echoed, no audit.
    val (bad, _, s) = runWith("bad id!")
    assertEquals(
      bad.abstention.map(_.detail),
      Some("requestId must be 8-128 characters of [A-Za-z0-9_-]")
    )
    assertEquals(bad.requestId, "")
    assertEquals(bad.auditWritten, false)
    assertEquals(s.audit.items.size, 0)
  }

  test("minor 2: a null question abstains with QUESTION_INVALID and never throws") {
    val (r, c, s) = runWith("null-question-1", null)
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.QuestionInvalid))
    assertEquals(r.question, "")
    assertEquals(c.calls, 0)
    // A valid requestId: the abstention is audited as usual.
    assertEquals(r.auditWritten, true)
    assertEquals(s.audit.items.size, 1)
  }

  // ---- Minor 3: institution names in ambiguity abstentions ----------------------------------

  test("minor 3: institution names are cleaned, cut per name and limited per candidate") {
    val long = "X" * 500
    val names = Seq("Lab\u0000One\nForged: line\r\u0007", long) ++ (1 to 50).map(i => s"Inst $i")
    val entry = CollabWorld.directoryEntry(CollabWorld.person("ada")).copy(institutionNames = names)
    val cand = Candidate(entry, "exact-name", 0.5, true, None, Map.empty, Nil, Nil)
    val text = AnswerComposer.abstentionText(
      AbstentionReason.ResearcherAmbiguous,
      "researcher name 1 of the plan matches 2 researcher(s)",
      Seq(Resolution("Ada Graphwell", ResolutionStatus.Ambiguous, None, Seq(cand, cand)))
    )
    assert(!text.exists(Character.isISOControl), text)
    // Fix round 5, m2: the cleaned forged name ("Lab One Forged: line") fails the institution
    // name shape, so it is not shown at all, only counted.
    assert(!text.contains("Forged"), text)
    assert(!text.contains("X" * AnswerComposer.MaxInstitutionNameChars), text)
    assert(text.contains("X" * (AnswerComposer.MaxInstitutionNameChars - 3) + "..."), text)
    // Three shown names per candidate, then a count of the rest (51 showable names, 3 shown) and
    // of the names not shown.
    assert(text.contains("Inst 2; and 48 more; 1 not shown"), text)
    assert(!text.contains("Inst 3"), text)
    assertEquals("and 48 more; 1 not shown".r.findAllIn(text).size, 2)
    // The whole text is bounded by the per-name and per-candidate limits.
    assert(text.length < 1200, text.length)
  }

  // ---- Minor 4: the bounded embedder pool ---------------------------------------------------

  /** A call that ignores interrupts until `release` opens, so it outlives its wait. */
  private def hang(release: CountDownLatch, started: AtomicInteger, daemon: AtomicBoolean): Int =
    started.incrementAndGet()
    daemon.set(Thread.currentThread().isDaemon)
    var done = false
    while !done do
      try
        release.await()
        done = true
      catch case _: InterruptedException => ()
    1

  private def liveThreads(name: String): Int =
    Thread.getAllStackTraces.keySet.asScala.count(t => t.getName == name && t.isAlive)

  test("minor 4: hanging calls cannot grow the pool past its bound; later calls fail fast") {
    val name = "fix-round-3-bounded"
    val calls = BoundedCall(2, keepAliveSeconds = 1, threadName = name)
    val release = CountDownLatch(1)
    val started = AtomicInteger(0)
    val daemon = AtomicBoolean(false)
    try
      assertEquals(
        calls.attempt(50)(hang(release, started, daemon)),
        Left(BoundedCall.Failure.TimedOut)
      )
      assertEquals(
        calls.attempt(50)(hang(release, started, daemon)),
        Left(BoundedCall.Failure.TimedOut)
      )
      assertEquals(calls.threadCount, 2)
      assert(daemon.get, "pool threads are daemons")
      (1 to 20).foreach { i =>
        val t0 = System.nanoTime()
        val r = calls.attempt(5000)(hang(release, started, daemon))
        val tookMs = (System.nanoTime() - t0) / 1000000L
        assertEquals(r, Left(BoundedCall.Failure.Busy), s"call $i")
        // Fails fast: nowhere near its 5 s wait.
        assert(tookMs < 1000, s"call $i took $tookMs ms")
        assert(calls.threadCount <= 2, s"call $i: ${calls.threadCount} threads")
      }
      assertEquals(started.get, 2, "a refused call never runs")
      assert(liveThreads(name) <= 2, liveThreads(name))
      assertEquals(
        BoundedCall.Failure.Busy.detail,
        "embedder unavailable: too many calls are already in flight"
      )
    finally release.countDown()
    // Once the hung calls end, their threads serve new calls again.
    val recovered = (1 to 100).iterator
      .map { _ =>
        val r = calls.attempt(2000)(42)
        if r.isLeft then Thread.sleep(20)
        r
      }
      .find(_.isRight)
    assertEquals(recovered, Some(Right(42)))
    assert(calls.threadCount <= 2)
  }

  test("minor 4: a full pool gives the semantic agent a fixed 'embedder unavailable' note") {
    val release = CountDownLatch(1)
    val started = AtomicInteger(0)
    val daemon = AtomicBoolean(false)
    val hanging: Embedder = new Embedder:
      def provider = "test"
      def modelId = "hang"
      def dimension = CollabWorld.embedder.dimension
      def embed(texts: Seq[String], t: InputType): Either[EmbeddingError, Embeddings] =
        hang(release, started, daemon)
        CollabWorld.embedder.embed(texts, t)
    val calls = BoundedCall(1, keepAliveSeconds = 1, threadName = "fix-round-3-semantic")
    val s = CollabWorld.stores()
    val agent = SemanticContextAgent(
      s.ports.vectors,
      s.ports.objects,
      hanging,
      CollabWorld.indexes,
      s.ports.distanceMetric,
      SemanticLimits(),
      Some(Deadline(Clock.system, 60000)),
      calls
    )
    val req = SemanticRequest(VectorDocumentType.ResearcherProfile, "graph mining", None, None)
    try
      // The first request takes the pool's only thread and hangs (its caller waits up to the
      // deadline), so it runs on its own thread; the second request must be refused at once.
      val first = Thread(() => { agent.retrieve(Seq(req)); () })
      first.setDaemon(true)
      first.start()
      while started.get < 1 do Thread.sleep(5)
      val t0 = System.nanoTime()
      val out = agent.retrieve(Seq(req))
      val tookMs = (System.nanoTime() - t0) / 1000000L
      assert(tookMs < 1000, s"took $tookMs ms")
      assertEquals(out.evidence, Nil)
      assertEquals(
        out.missing.map(m => (m.code, m.detail)),
        Seq(
          MissingCodes.SemanticUnavailable ->
            "embedder unavailable: too many calls are already in flight for researcher-profile"
        )
      )
    finally release.countDown()
  }

  // ---- Worst case (rag part of minor 1) -----------------------------------------------------

  // Fix round 4, major 5: renamed (was "worst case: S + max(B, C) + C + B, a true bound over every
  // gated call and the audit"), because this test checks the arithmetic only. The bound is driven
  // through a slow paging port in FixRound4Suite.
  test("worst case arithmetic: max(S + max(B, C) + C + B, timeout + reserve + B)") {
    val d = WorkflowSettings()
    assertEquals(
      (
        d.timeoutMillis,
        d.auditReserveMillis,
        d.storeCallBoundMillis,
        d.postDeadlineAllowanceMillis
      ),
      (35000L, 15000L, 15000L, 1000L)
    )
    assertEquals(d.derivedWorstCaseMillis, 20000L + 15000L + 1000L + 15000L)
    // Fix round 4 (was 20 + 15 + 1 + 15 s): the requested form 35 + 15 + 15 s is larger.
    assertEquals(d.worstCaseMillis, 35000L + 15000L + 15000L)
    assert(d.worstCaseMillis > 50000L, "the default worst case exceeds 50 s")
    // C larger than B: the in-flight term is C.
    val c = WorkflowSettings(
      timeoutMillis = 3000,
      auditReserveMillis = 500,
      storeCallBoundMillis = 500,
      postDeadlineAllowanceMillis = 800
    )
    // C larger than B: the derived bound (4,600 ms) exceeds the requested form (4,000 ms).
    assertEquals(c.worstCaseMillis, 2500L + 800L + 800L + 500L)
    assertEquals(c.timeoutMillis + c.auditReserveMillis + c.storeCallBoundMillis, 4000L)
    intercept[IllegalArgumentException](WorkflowSettings(postDeadlineAllowanceMillis = -1))
  }

  // ---- Minor 7: synthesis prompt v4 and the version labels ----------------------------------

  // Fix round 4: v4 is history now (the current labels are v5 and v8, checked in
  // FixRound4Suite); this test keeps checking the v4 template and system prompt, which stay
  // loadable, instead of asserting that v4 and v7 are current.
  test("minor 7: collab-synthesis.v4 and its system prompt carry the three new instructions") {
    assertEquals(WorkflowVersions.SynthesisPrompt, "collab-synthesis.v5")
    // Fix round 5: the current verifier is v9 (v8 is history).
    assertEquals(WorkflowVersions.VerifierRules, "collab-verifier.v9")
    val t = Prompts.load("collab-synthesis.v4").toOption.get
    assertEquals(t.label, "collab-synthesis.v4")
    Seq(
      "Put each value in its own claim",
      "Never compare two values and never state a trend, in one sentence or in one claim",
      "or any other first-place or superlative word",
      "the rank is not shared"
    ).foreach(s => assert(t.text.contains(s), s))
    val sys = SystemPrompts.synthesisFor("collab-synthesis.v4").get
    assertEquals(sys, SystemPrompts.synthesisV4)
    Seq(
      "Put each value in its own claim.",
      "Never compare two values or state a trend in one sentence or claim.",
      "unless the cited ranking evidence shows a rank that is not shared."
    ).foreach(s => assert(sys.contains(s), s))
    // The history stays loadable and keeps its own system prompt.
    Seq("collab-synthesis.v1", "collab-synthesis.v2", "collab-synthesis.v3").foreach { l =>
      assert(Prompts.load(l).toOption.exists(_.text.startsWith(s"Prompt $l.")), l)
    }
    assertEquals(SystemPrompts.synthesisFor("collab-synthesis.v3"), Some(SystemPrompts.synthesisV3))
    assertNotEquals(SystemPrompts.synthesisV3, SystemPrompts.synthesis)
    assertNotEquals(SystemPrompts.synthesisV4, SystemPrompts.synthesis)
  }

  // Fix round 4: the current prompt is v5 (was: "carries the v4 system prompt").
  test("minor 7: the synthesis model call carries the current (v5) system prompt") {
    val s = CollabWorld.stores()
    val seen = collection.mutable.ArrayBuffer.empty[LlmRequest]
    val inner = Scripted.client(
      Seq(plan(Seq("metric-lookup"), Seq("Ada Graphwell"))),
      Seq(_ => draft())
    )
    val recording: LlmClient = new LlmClient:
      def modelId: String = inner.modelId
      def complete(r: LlmRequest): Either[LlmError, LlmReply] =
        seen += r
        inner.complete(r)
    CollaborationWorkflow(
      s.ports,
      recording,
      CollabWorld.embedder,
      clock = CollabWorld.tickingClock(),
      now = () => CollabWorld.Now
    ).run(WorkflowRequest("prompt-v4-check", Question))
    val synth = seen.filter(_.promptLabel == "collab-synthesis.v5")
    assert(synth.nonEmpty, seen.map(_.promptLabel))
    assert(synth.forall(_.system == SystemPrompts.synthesis))
  }
