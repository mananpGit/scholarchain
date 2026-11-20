package scholarchain.rag.embedding

import munit.FunSuite
import scholarchain.rag.RagFixtures

import java.net.URI
import java.time.Duration
import scala.collection.mutable

/** Canned HTTP stub: records every request and answers from `respond`. No network. */
final class CannedTransport(respond: (Int, ujson.Obj) => Either[TransportFailure, HttpReply])
    extends HttpTransport:
  val requests: mutable.ArrayBuffer[(URI, String, ujson.Obj)] = mutable.ArrayBuffer.empty
  def postJson(
      uri: URI,
      apiKey: ApiKey,
      jsonBody: String,
      timeout: Duration
  ): Either[TransportFailure, HttpReply] =
    val body = ujson.read(jsonBody).obj
    requests += ((uri, apiKey.reveal, ujson.Obj.from(body)))
    respond(requests.size, ujson.Obj.from(body))

object CannedTransport:
  /** A deterministic vector per input text: value j = ((hash(text) + j) mod 97 + 1) / 100. */
  def vectorFor(text: String, dim: Int): Seq[Double] =
    val h = math.abs(text.hashCode % 1000)
    (0 until dim).map(j => ((h + j) % 97 + 1) / 100.0)

  def ok(
      body: ujson.Obj,
      dim: Int,
      reverse: Boolean = false,
      model: String = "voyage-4-lite"
  ): HttpReply =
    val inputs = body("input").arr.map(_.str).toSeq
    val data = inputs.zipWithIndex.map { (t, i) =>
      ujson.Obj(
        "object" -> "embedding",
        "embedding" -> ujson.Arr.from(vectorFor(t, dim)),
        "index" -> i
      )
    }
    val json = ujson.Obj(
      "object" -> "list",
      "data" -> ujson.Arr.from(if reverse then data.reverse else data),
      "model" -> model,
      "usage" -> ujson.Obj("total_tokens" -> inputs.map(_.length).sum)
    )
    HttpReply(200, Map("content-type" -> Seq("application/json")), ujson.write(json))

  def status(
      code: Int,
      body: String = "{\"detail\":\"error\"}",
      headers: Map[String, Seq[String]] = Map.empty
  ) =
    HttpReply(code, headers, body)

class VoyageClientSuite extends FunSuite:
  // A fake key used only by this suite. It is not a credential.
  private val FakeKey = "test-only-fake-key-0001"
  private val env: Map[String, String] = Map(ApiKeyLookup.EnvironmentVariable -> FakeKey)
  private val Dim = 8

  private final class RecordingSleeper extends Sleeper:
    val sleeps: mutable.ArrayBuffer[Long] = mutable.ArrayBuffer.empty
    def sleep(millis: Long): Unit = sleeps += millis

  private def client(
      transport: HttpTransport,
      sleeper: Sleeper = RecordingSleeper(),
      maxBatchSize: Int = 128,
      maxBatchApproxTokens: Int = 100000,
      retry: RetrySettings =
        RetrySettings(maxAttempts = 4, baseDelayMillis = 500, maxDelayMillis = 4000),
      lookup: ApiKeyLookup = ApiKeyLookup.fromEnvironment(env.get)
  ): VoyageClient =
    VoyageClient(
      VoyageClientConfig(
        "voyage-4-lite",
        Dim,
        maxBatchSize = maxBatchSize,
        maxBatchApproxTokens = maxBatchApproxTokens,
        retry = retry
      ),
      lookup,
      transport,
      sleeper,
      jitter = identity
    )

  private def errorText(e: EmbeddingError): String = s"${e.message} ${e.toString}"

  test(
    "request body has the Voyage fields: input, model, input_type, output_dimension, truncation"
  ) {
    val t = CannedTransport((_, b) => Right(CannedTransport.ok(b, Dim)))
    val r = client(t).embedDocuments(Seq("alpha", "beta"))
    assert(r.isRight, r)
    val (uri, key, body) = t.requests.head
    assertEquals(uri, VoyageClientConfig.DefaultEndpoint)
    assertEquals(key, FakeKey)
    assertEquals(body("input").arr.map(_.str).toSeq, Seq("alpha", "beta"))
    assertEquals(body("model").str, "voyage-4-lite")
    assertEquals(body("input_type").str, "document")
    assertEquals(body("output_dimension").num.toInt, Dim)
    assertEquals(body("output_dtype").str, "float")
    assertEquals(body("truncation").bool, false)
    assertEquals(
      body.value.keys.toSeq,
      Seq("input", "model", "input_type", "output_dimension", "output_dtype", "truncation")
    )
  }

  test("queries are sent with input_type query") {
    val t = CannedTransport((_, b) => Right(CannedTransport.ok(b, Dim)))
    val v = client(t).embedQuery("who works on graphs")
    assertEquals(v.map(_.length), Right(Dim))
    assertEquals(t.requests.head._3("input_type").str, "query")
  }

  test("vectors come back in input order even when the response is reordered") {
    val t = CannedTransport((_, b) => Right(CannedTransport.ok(b, Dim, reverse = true)))
    val texts = Seq("one", "two", "three")
    val r = RagFixtures.ok(client(t).embedDocuments(texts))
    texts.zip(r.vectors).foreach { (text, v) =>
      assertEquals(v.toSeq, CannedTransport.vectorFor(text, Dim).map(_.toFloat))
    }
    assertEquals(r.totalTokens, Some(texts.map(_.length).sum.toLong))
  }

  test("batches by count, keeping order across batches") {
    val t = CannedTransport((_, b) => Right(CannedTransport.ok(b, Dim)))
    val texts = (1 to 5).map(i => s"text $i")
    val r = RagFixtures.ok(client(t, maxBatchSize = 2).embedDocuments(texts))
    assertEquals(t.requests.map(_._3("input").arr.size).toSeq, Seq(2, 2, 1))
    assertEquals(r.httpCalls, 3)
    assertEquals(r.retries, 0)
    texts
      .zip(r.vectors)
      .foreach((text, v) =>
        assertEquals(v.toSeq, CannedTransport.vectorFor(text, Dim).map(_.toFloat))
      )
  }

  test("batches by approximate tokens") {
    val t = CannedTransport((_, b) => Right(CannedTransport.ok(b, Dim)))
    val texts = Seq("a" * 30, "b" * 30, "c" * 30) // 10 approximate tokens each
    RagFixtures.ok(client(t, maxBatchApproxTokens = 20).embedDocuments(texts))
    assertEquals(t.requests.map(_._3("input").arr.size).toSeq, Seq(2, 1))
  }

  test("429 is retried with exponential backoff, then succeeds") {
    val sleeper = RecordingSleeper()
    val t = CannedTransport((n, b) =>
      if n <= 2 then Right(CannedTransport.status(429)) else Right(CannedTransport.ok(b, Dim))
    )
    val r = RagFixtures.ok(client(t, sleeper).embedDocuments(Seq("x")))
    assertEquals(sleeper.sleeps.toSeq, Seq(500L, 1000L))
    assertEquals(r.httpCalls, 3)
    assertEquals(r.retries, 2)
  }

  test("Retry-After raises the delay, capped by the maximum") {
    val sleeper = RecordingSleeper()
    val t = CannedTransport((n, b) =>
      n match
        case 1 => Right(CannedTransport.status(429, headers = Map("retry-after" -> Seq("3"))))
        case 2 => Right(CannedTransport.status(503, headers = Map("retry-after" -> Seq("60"))))
        case _ => Right(CannedTransport.ok(b, Dim))
    )
    RagFixtures.ok(client(t, sleeper).embedDocuments(Seq("x")))
    assertEquals(sleeper.sleeps.toSeq, Seq(3000L, 4000L))
  }

  test("5xx on every attempt exhausts retries with the attempt count") {
    val sleeper = RecordingSleeper()
    val t = CannedTransport((_, _) => Right(CannedTransport.status(503)))
    val r = client(t, sleeper).embedDocuments(Seq("x"))
    assertEquals(r, Left(EmbeddingError.RetriesExhausted(4, "HTTP 503")))
    assertEquals(t.requests.size, 4)
    assertEquals(sleeper.sleeps.toSeq, Seq(500L, 1000L, 2000L))
  }

  test("retryable transport failures are retried; non-retryable ones are not") {
    val t1 = CannedTransport((n, b) =>
      if n == 1 then Left(TransportFailure("HttpTimeoutException", retryable = true))
      else Right(CannedTransport.ok(b, Dim))
    )
    assertEquals(RagFixtures.ok(client(t1).embedDocuments(Seq("x"))).retries, 1)
    val t2 =
      CannedTransport((_, _) => Left(TransportFailure("InterruptedException", retryable = false)))
    assertEquals(
      client(t2).embedDocuments(Seq("x")),
      Left(EmbeddingError.Transport("InterruptedException"))
    )
    assertEquals(t2.requests.size, 1)
  }

  test("4xx is not retried and its detail is scrubbed of the key") {
    val echo = s"""{"detail":"Provided API key $FakeKey is invalid.\\nSee docs."}"""
    val t = CannedTransport((_, _) => Right(CannedTransport.status(401, echo)))
    val r = client(t).embedDocuments(Seq("x"))
    assertEquals(t.requests.size, 1)
    r match
      case Left(e @ EmbeddingError.Rejected(401, detail)) =>
        assert(!errorText(e).contains(FakeKey), errorText(e))
        assert(detail.contains("<redacted>"), detail)
        assert(!detail.contains("\n"))
      case other => fail(s"expected Rejected(401), got $other")
  }

  test("a non-JSON error body is not echoed") {
    val t =
      CannedTransport((_, _) => Right(CannedTransport.status(400, "<html>secret-ish page</html>")))
    assertEquals(
      client(t).embedDocuments(Seq("x")),
      Left(EmbeddingError.Rejected(400, "no error detail"))
    )
  }

  test("a missing or blank key fails before any request") {
    val t = CannedTransport((_, b) => Right(CannedTransport.ok(b, Dim)))
    val none = client(t, lookup = ApiKeyLookup.fromEnvironment(Map.empty[String, String].get))
    assertEquals(none.embedDocuments(Seq("x")), Left(EmbeddingError.MissingApiKey))
    val blank = client(
      t,
      lookup = ApiKeyLookup.fromEnvironment(Map(ApiKeyLookup.EnvironmentVariable -> " ").get)
    )
    assertEquals(blank.embedDocuments(Seq("x")), Left(EmbeddingError.MissingApiKey))
    val otherName =
      client(t, lookup = ApiKeyLookup.fromEnvironment(Map("VOYAGE_KEY" -> FakeKey).get))
    assertEquals(otherName.embedDocuments(Seq("x")), Left(EmbeddingError.MissingApiKey))
    assertEquals(t.requests.size, 0)
  }

  test("blank or empty input is refused before any request") {
    val t = CannedTransport((_, b) => Right(CannedTransport.ok(b, Dim)))
    assert(client(t).embedDocuments(Nil).isLeft)
    assertEquals(
      client(t).embedDocuments(Seq("ok", " ")),
      Left(EmbeddingError.InvalidInput("text 1 is blank"))
    )
    assertEquals(t.requests.size, 0)
  }

  private def invalid(body: String): EmbeddingError =
    val t = CannedTransport((_, _) => Right(HttpReply(200, Map.empty, body)))
    client(t).embedDocuments(Seq("a", "b")).left.toOption.get

  private def resp(data: Seq[ujson.Value], model: String = "voyage-4-lite"): String =
    ujson.write(ujson.Obj("data" -> ujson.Arr.from(data), "model" -> model))

  private def entry(i: Int, values: Seq[Double]): ujson.Obj =
    ujson.Obj("embedding" -> ujson.Arr.from(values), "index" -> i)

  private val good = Seq.fill(Dim)(0.5)

  test("response validation: count, dimension, finite, non-zero, index, model, JSON") {
    def reasons(e: EmbeddingError) = e match
      case EmbeddingError.InvalidResponse(rs) => rs.mkString(" | ")
      case other => fail(s"expected InvalidResponse, got $other")
    assert(reasons(invalid(resp(Seq(entry(0, good))))).contains("expected 2 embeddings, got 1"))
    assert(
      reasons(invalid(resp(Seq(entry(0, good), entry(1, good.take(3)))))).contains("dimension 3")
    )
    // 1e39 overflows float32 to Infinity.
    assert(
      reasons(invalid(resp(Seq(entry(0, good), entry(1, good.updated(2, 1e39))))))
        .contains("non-finite")
    )
    assert(
      reasons(invalid(resp(Seq(entry(0, good), entry(1, Seq.fill(Dim)(0.0))))))
        .contains("all zeros")
    )
    assert(reasons(invalid(resp(Seq(entry(0, good), entry(0, good))))).contains("duplicate index"))
    assert(reasons(invalid(resp(Seq(entry(0, good), entry(5, good))))).contains("out of range"))
    assert(
      reasons(invalid(resp(Seq(entry(0, good), entry(1, good)), model = "voyage-3")))
        .contains("model is voyage-3")
    )
    assert(reasons(invalid("not json")).contains("not a JSON object"))
    assert(reasons(invalid("{}")).contains("data is missing"))
  }

  test("the key never appears in toString, messages, or errors") {
    val key = ApiKey.of(FakeKey).get
    assertEquals(key.toString, "ApiKey(<redacted>)")
    assert(!s"$key".contains(FakeKey))
    val t = CannedTransport((_, _) => Right(CannedTransport.status(503)))
    val c = client(t)
    assert(!c.toString.contains(FakeKey))
    val errors = Seq(
      c.embedDocuments(Seq("x")).left.toOption.get,
      EmbeddingError.MissingApiKey,
      invalid("{}")
    )
    errors.foreach(e => assert(!errorText(e).contains(FakeKey), errorText(e)))
    assert(ApiKey.of("has space").isEmpty)
    assert(ApiKey.of("line\nbreak").isEmpty)
  }

  test("config from core rag.embedding keeps model and dimension") {
    val c = RagFixtures.ok(VoyageClientConfig.from(RagFixtures.embedding))
    assertEquals(c.modelId, "voyage-4-lite")
    assertEquals(c.dimension, 1024)
    assertEquals(c.endpoint.toString, "https://api.voyageai.com/v1/embeddings")
  }

  test("backoff doubles up to the cap") {
    val r = RetrySettings(10, 500, 4000)
    assertEquals((1 to 6).map(r.backoffMillis), Seq(500L, 1000L, 2000L, 4000L, 4000L, 4000L))
    (1 to 100).foreach { _ =>
      val j = VoyageClient.equalJitter(1000)
      assert(j >= 500 && j <= 1000, j)
    }
  }

  test("no ApiKeyLookup factory reads the process environment by itself (MINOR-R2)") {
    // Every public factory returning an ApiKeyLookup must take the lookup as a parameter, so a
    // deployed service cannot pick up a process-environment key read from rag's API.
    val factories = ApiKeyLookup.getClass.getMethods.toSeq
      .filter(m => classOf[ApiKeyLookup].isAssignableFrom(m.getReturnType))
    assertEquals(factories.map(_.getName).sorted, Seq("fromEnvironment"))
    assert(factories.forall(_.getParameterCount == 1), factories)
    assert(!ApiKeyLookup.getClass.getMethods.exists(_.getName == "environment"))
  }
