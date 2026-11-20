package scholarchain.rag.ingest

import munit.FunSuite
import scholarchain.rag.embedding.{
  ApiKeyLookup,
  CannedTransport,
  HttpReply,
  RetrySettings,
  Sleeper as RagSleeper,
  TransportFailure,
  VoyageClient,
  VoyageClientConfig
}
import scholarchain.rag.ingest.ProfileSourceFixtures.*
import scholarchain.storage.ingest.{IngestOptions, ProfileSourceType}
import scholarchain.storage.ports.{EmbeddingError, TextEmbedder}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}

import java.nio.charset.StandardCharsets.UTF_8

/** storage's TextEmbedder port on rag's Voyage client, over canned HTTP (no network). */
class VoyageTextEmbedderSuite extends FunSuite:
  // A fake key used only by this suite. It is not a credential.
  private val FakeKey = "test-only-fake-key-0003"
  private val Dim = 8

  private def adapter(
      respond: (Int, ujson.Obj) => Either[TransportFailure, HttpReply],
      key: Option[String] = Some(FakeKey),
      maxBisectCalls: Int = VoyageTextEmbedder.DefaultMaxBisectCalls
  ): (VoyageTextEmbedder, CannedTransport) =
    val t = CannedTransport(respond)
    val cfg = VoyageClientConfig(
      "voyage-4-lite",
      Dim,
      retry = RetrySettings(maxAttempts = 3, baseDelayMillis = 1, maxDelayMillis = 2)
    )
    val env = key.map(ApiKeyLookup.EnvironmentVariable -> _).toMap
    val noSleep: RagSleeper = _ => ()
    val client = VoyageClient(cfg, ApiKeyLookup.fromEnvironment(env.get), t, noSleep, identity)
    val a = new VoyageTextEmbedder(
      client,
      cfg.maxBatchSize,
      VoyageTextEmbedder.characterLimit(cfg),
      maxBisectCalls
    )
    (a, t)

  private def ok(body: ujson.Obj) = Right(CannedTransport.ok(body, Dim))
  private def status(code: Int, body: String = "{\"detail\":\"error\"}") =
    Right(CannedTransport.status(code, body))
  private def inputs(body: ujson.Obj) = body("input").arr.map(_.str).toSeq
  private val texts = (0 until 8).map(i => s"document number $i")

  test("embeds documents with input_type=document and reports provider:model:dimension") {
    val (a, t) = adapter((_, b) => ok(b))
    val vs = a.embed(texts).toOption.get
    assertEquals(vs.size, 8)
    assert(vs.forall(_.length == Dim))
    assertEquals(t.requests.size, 1)
    assertEquals(t.requests.head._3("input_type").str, "document")
    assertEquals(a.modelVersion, scholarchain.rag.RagFixtures.modelVersion(8))
    assertEquals(a.provider, "voyage")
    assert(TextEmbedder.check(a, Dim).isRight)
  }

  test("batch limits come from the Voyage client limits") {
    val cfg = VoyageClientConfig("voyage-4-lite", Dim)
    val (a, _) = adapter((_, b) => ok(b))
    assertEquals(a.maxBatchSize, cfg.maxBatchSize)
    assertEquals(a.maxBatchCharacters, (cfg.maxBatchApproxTokens - cfg.maxBatchSize) * 3)
    // A batch at the character limit fits in one client request.
    val (b, t) = adapter((_, body) => ok(body))
    val each = a.maxBatchCharacters / a.maxBatchSize
    assert(b.embed(Seq.fill(a.maxBatchSize)("x" * each)).isRight)
    assertEquals(t.requests.size, 1)
  }

  test("429 and 5xx are retried by the client, then Transient") {
    val (a, t) = adapter((_, _) => status(429))
    assert(a.embed(texts).left.toOption.get.isInstanceOf[EmbeddingError.Transient])
    assertEquals(t.requests.size, 3)
    val (b, _) = adapter((_, _) => status(503))
    assert(b.embed(texts).left.toOption.get.isInstanceOf[EmbeddingError.Transient])
  }

  test("a timeout (retryable transport failure) on every attempt is Transient") {
    val (a, t) = adapter((_, _) => Left(TransportFailure("HttpTimeoutException", retryable = true)))
    val e = a.embed(texts).left.toOption.get
    assert(e.isInstanceOf[EmbeddingError.Transient], e)
    assertEquals(t.requests.size, 3)
  }

  test("401, 403 and a missing key are Fatal; a missing key sends nothing") {
    Seq(401, 403).foreach { c =>
      val (a, t) = adapter((_, _) => status(c))
      assert(a.embed(texts).left.toOption.get.isInstanceOf[EmbeddingError.Fatal], c)
      assertEquals(t.requests.size, 1)
    }
    val (none, t) = adapter((_, b) => ok(b), key = None)
    val e = none.embed(texts).left.toOption.get
    assert(e.isInstanceOf[EmbeddingError.Fatal], e)
    assert(e.describe.contains("VOYAGE_API_KEY"))
    assertEquals(t.requests.size, 0)
  }

  test("400 is bisected to the offending input with a bounded number of extra calls") {
    val (a, t) = adapter((_, b) => if inputs(b).exists(_.contains("5")) then status(400) else ok(b))
    a.embed(texts) match
      case Left(EmbeddingError.InvalidInput(ix, msg)) =>
        assertEquals(ix, Seq(5))
        assert(msg.contains("HTTP 400"), msg)
      case other => fail(s"expected InvalidInput, got $other")
    // canary ok, then [0-3] ok, [4-7] 400, [4,5] 400, [6,7] ok, [4] ok, [5] 400.
    assertEquals(a.bisectCalls, 7)
    assertEquals(t.requests.size, 8)
    assertEquals(inputs(t.requests(1)._3), Seq(VoyageTextEmbedder.Canary))
  }

  test("two bad inputs are both isolated") {
    val (a, _) = adapter((_, b) =>
      if inputs(b).exists(s => s.endsWith(" 1") || s.endsWith(" 6")) then status(400) else ok(b)
    )
    a.embed(texts) match
      case Left(EmbeddingError.InvalidInput(ix, _)) => assertEquals(ix, Seq(1, 6))
      case other => fail(s"expected InvalidInput, got $other")
  }

  test("a request-level 400 (canary refused too) is Fatal after one extra call, for any size") {
    (1 to 8).foreach { n =>
      val (a, t) = adapter((_, _) => status(400, "{\"detail\":\"unknown model\"}"))
      val e = a.embed(texts.take(n)).left.toOption.get
      assert(e.isInstanceOf[EmbeddingError.Fatal], s"batch of $n: $e")
      assert(e.describe.contains("unknown model"), e.describe)
      assert(e.describe.contains("canary"), e.describe)
      assertEquals(a.bisectCalls, 1)
      assertEquals(t.requests.size, 2)
    }
  }

  test("extra calls per refused batch never exceed 1 + maxBisectCalls") {
    // Every input bad, canary fine: the worst case for the probe budget.
    val (a, t) =
      adapter((_, b) => if inputs(b) == Seq(VoyageTextEmbedder.Canary) then ok(b) else status(400))
    val big = (0 until 128).map(i => s"document number $i")
    assert(a.embed(big).left.toOption.get.isInstanceOf[EmbeddingError.InvalidInput])
    assertEquals(a.bisectCalls, 1 + VoyageTextEmbedder.DefaultMaxBisectCalls)
    assertEquals(t.requests.size, 2 + VoyageTextEmbedder.DefaultMaxBisectCalls)
  }

  test("when the budget runs out, unresolved inputs are listed with the confirmed ones") {
    val (a, _) = adapter(
      (_, b) => if inputs(b).exists(_.endsWith(" 5")) then status(400) else ok(b),
      maxBisectCalls = 2
    )
    a.embed(texts) match
      case Left(EmbeddingError.InvalidInput(ix, msg)) =>
        // [0-3] ok, [4-7] 400 -> [4,5] and [6,7] are left unresolved.
        assertEquals(ix, Seq(4, 5, 6, 7))
        assert(msg.contains("not isolated"), msg)
      case other => fail(s"expected InvalidInput, got $other")
    assertEquals(a.bisectCalls, 3) // canary + 2 probes
  }

  test("a single text refused with 400 is InvalidInput only when the canary is accepted") {
    // Input-level: the canary passes, the text alone is refused -> rejected, no probe needed.
    val (a, t) =
      adapter((_, b) => if inputs(b) == Seq(VoyageTextEmbedder.Canary) then ok(b) else status(400))
    assertEquals(a.embed(Seq("only one")).left.toOption.get.getClass.getSimpleName, "InvalidInput")
    assertEquals(t.requests.size, 2)
    // Request-level: everything is refused -> Fatal, so the run stops instead of being
    // ledgered succeeded with the text dead-lettered (MINOR-3).
    val (b, _) = adapter((_, _) => status(400))
    assert(b.embed(Seq("only one")).left.toOption.get.isInstanceOf[EmbeddingError.Fatal])
  }

  test("a 429 during bisection stops it as Transient") {
    val (a, _) = adapter((n, b) => if n == 1 then status(400) else status(429))
    assert(a.embed(texts).left.toOption.get.isInstanceOf[EmbeddingError.Transient])
  }

  test("a blank text is refused before any request") {
    val (a, t) = adapter((_, b) => ok(b))
    assertEquals(
      a.embed(Seq("a", " ", "b")).left.toOption.get,
      EmbeddingError.InvalidInput(Seq(1), "blank text")
    )
    assertEquals(t.requests.size, 0)
  }

  test("other refusals and malformed responses are Fatal") {
    val (a, _) = adapter((_, _) => status(404))
    assert(a.embed(texts).left.toOption.get.isInstanceOf[EmbeddingError.Fatal])
    val (b, _) = adapter((_, body) => Right(CannedTransport.ok(body, Dim + 1)))
    assert(b.embed(texts).left.toOption.get.isInstanceOf[EmbeddingError.Fatal])
  }

  test("the API key appears in no error, report, stored object or string form") {
    val echo = s"{\"detail\":\"bad request for key $FakeKey\"}"
    val responses: Seq[(Int, ujson.Obj) => Either[TransportFailure, HttpReply]] = Seq(
      (_, _) => status(401, echo),
      (_, _) => status(403, echo),
      (_, _) => status(400, echo),
      (_, _) => status(429, echo),
      (_, _) => status(500, echo),
      (_, _) => Left(TransportFailure("HttpTimeoutException", retryable = true))
    )
    responses.foreach { r =>
      val (a, t) = adapter(r)
      val e = a.embed(texts).left.toOption.get
      assert(!e.describe.contains(FakeKey), e.describe)
      assert(!e.toString.contains(FakeKey), e.toString)
      assert(!a.toString.contains(FakeKey))
      // The key does reach the transport (it is the bearer credential), and only there.
      assert(t.requests.forall(_._2 == FakeKey))
      assert(t.requests.forall(req => !ujson.write(req._3).contains(FakeKey)))
    }

    // A full ingest through the adapter: one document is refused with a 400 that echoes the key.
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val (a, _) = adapter((_, b) =>
      if inputs(b).exists(_.contains("Scalable subgraph")) then status(400, echo) else ok(b)
    )
    val objects = ProfileSourceFixtures.store()
    val backends = DryRunBackends.inMemory(objects, ProfileSourceFixtures.config(Dim))
    val req = SemanticIngestRequest(
      ManifestUri,
      ProfileSourceType.values.toSeq,
      shardSize = 20,
      gitCommit = Commit,
      options = IngestOptions(attemptBackoff = RetryPolicy.NoRetry),
      minimumUnits = ExpectedUnits
    )
    val res = SemanticIngest.run(req, backends, a).fold(f => fail(f.message), identity)
    val ingest = res.ingest.get
    assertEquals(ingest.rejected, 1)
    assertEquals(ingest.written, ExpectedUnits - 1)
    val report = ujson.write(SemanticIngestJson.result(res, req, a, "test"))
    assert(!report.contains(FakeKey))
    assert(ingest.deadLetters.forall(d => !d.reasons.mkString.contains(FakeKey)))
    val everyObject = objects.list("", 10000).toOption.get
    assert(everyObject.nonEmpty)
    everyObject.foreach { k =>
      val text = new String(objects.get(k).toOption.flatten.get, UTF_8)
      assert(!text.contains(FakeKey), k)
    }
  }
