package scholarchain.rag.llm

import munit.FunSuite
import scholarchain.rag.embedding.{HttpReply, Sleeper, TransportFailure}
import scholarchain.rag.workflow.{LlmError, LlmRequest}

import java.net.URI
import java.time.Duration

/** Offline tests of the Anthropic adapter against a canned transport. No network call is made and
  * the key is a test placeholder.
  */
class AnthropicMessagesClientSuite extends FunSuite:
  private val Placeholder = "test-placeholder-key"
  private val settings =
    AnthropicSettings("claude-test-model", Some("scholarchain/test/anthropic-api-key"))
  private val keys: LlmKeySource = _ => LlmApiKey.of(Placeholder).toRight("missing")
  private val req = LlmRequest("collab-planner.v1", "system text", "user text", 300)

  final class Canned(replies: Seq[Either[TransportFailure, HttpReply]]) extends LlmTransport:
    val sent = collection.mutable.ArrayBuffer.empty[(Seq[(String, String)], String)]
    def post(uri: URI, headers: Seq[(String, String)], body: String, timeout: Duration) =
      sent += ((headers, body))
      replies(math.min(sent.size - 1, replies.size - 1))

  private val okBody = ujson.write(
    ujson.Obj(
      "model" -> "claude-test-model",
      "content" -> ujson.Arr(
        ujson.Obj("type" -> "thinking", "thinking" -> "HIDDEN"),
        ujson.Obj("type" -> "text", "text" -> "{\"a\":1}")
      ),
      "usage" -> ujson.Obj("input_tokens" -> 12, "output_tokens" -> 5),
      "stop_reason" -> "end_turn"
    )
  )
  private val noSleep: Sleeper = _ => ()

  test("request: version header, key header, temperature 0, no thinking parameter") {
    val t = Canned(Seq(Right(HttpReply(200, Map.empty, okBody))))
    val c = AnthropicMessagesClient(settings, keys, t, noSleep)
    val r = c.complete(req).toOption.get
    val (headers, body) = t.sent.head
    assert(headers.contains("anthropic-version" -> "2023-06-01"))
    assert(headers.contains("x-api-key" -> Placeholder))
    val j = ujson.read(body)
    assertEquals(j("model").str, "claude-test-model")
    assertEquals(j("max_tokens").num, 300.0)
    assertEquals(j("temperature").num, 0.0)
    assert(!j.obj.contains("thinking"))
    assertEquals(j("messages")(0)("content").str, "user text")
    assertEquals(r.text, "{\"a\":1}")
    assert(
      !r.text.contains("HIDDEN"),
      "only text blocks are returned; reasoning blocks are dropped"
    )
    assertEquals(
      (r.inputTokens, r.outputTokens, r.stopReason),
      (Some(12L), Some(5L), Some("end_turn"))
    )
  }

  test("429 and 529 are retried within maxAttempts; then success") {
    val t = Canned(
      Seq(
        Right(HttpReply(429, Map("retry-after" -> Seq("1")), "")),
        Right(HttpReply(529, Map.empty, "")),
        Right(HttpReply(200, Map.empty, okBody))
      )
    )
    val slept = collection.mutable.ArrayBuffer.empty[Long]
    val c = AnthropicMessagesClient(settings, keys, t, ms => slept += ms)
    assert(c.complete(req).isRight)
    assertEquals(t.sent.size, 3)
    assert(slept.head >= 1000)
  }

  test("retries stop at maxAttempts") {
    val t = Canned(Seq(Right(HttpReply(500, Map.empty, ""))))
    val c = AnthropicMessagesClient(settings.copy(maxAttempts = 2), keys, t, noSleep)
    assert(c.complete(req).left.exists(_.isInstanceOf[LlmError.Transport]))
    assertEquals(t.sent.size, 2)
  }

  test("a 4xx is not retried and its detail is scrubbed of the key") {
    val body =
      ujson.write(ujson.Obj("error" -> ujson.Obj("message" -> s"invalid x-api-key $Placeholder")))
    val t = Canned(Seq(Right(HttpReply(401, Map.empty, body))))
    val c = AnthropicMessagesClient(settings, keys, t, noSleep)
    c.complete(req) match
      case Left(LlmError.Rejected(401, d)) => assert(!d.contains(Placeholder), d)
      case other => fail(s"unexpected $other")
    assertEquals(t.sent.size, 1)
  }

  test(
    "settings are checked before any call: placeholder model, bad secret ID, non-https endpoint"
  ) {
    val t = Canned(Seq(Right(HttpReply(200, Map.empty, okBody))))
    assert(
      AnthropicMessagesClient(settings.copy(modelId = "CHANGE_ME"), keys, t, noSleep)
        .complete(req)
        .isLeft
    )
    assert(
      AnthropicMessagesClient(
        settings.copy(apiKeySecretId = Some("not a secret id!")),
        keys,
        t,
        noSleep
      )
        .complete(req)
        .isLeft
    )
    assert(
      AnthropicMessagesClient(
        settings.copy(endpoint = URI.create("http://example.com")),
        keys,
        t,
        noSleep
      ).complete(req).isLeft
    )
    assertEquals(t.sent.size, 0)
  }

  test("the key is redacted in toString and refused with whitespace") {
    assertEquals(LlmApiKey.of(Placeholder).get.toString, "LlmApiKey(<redacted>)")
    assertEquals(LlmApiKey.of("a b"), None)
  }

  // ---- Fix round 2, item 7: body size and whole-exchange time -------------------------------

  test("item 7: a response body over maxResponseBytes is refused before it is parsed") {
    val padded = ujson.write(
      ujson.Obj(
        "model" -> "claude-test-model",
        "content" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> ("x" * 5000))),
        "stop_reason" -> "end_turn"
      )
    )
    val t = Canned(Seq(Right(HttpReply(200, Map.empty, padded))))
    val c = AnthropicMessagesClient(settings.copy(maxResponseBytes = 2048), keys, t, noSleep)
    c.complete(req) match
      case Left(LlmError.InvalidResponse(r)) => assert(r.contains("2048"), r)
      case other => fail(s"unexpected $other")
    assertEquals(t.sent.size, 1, "an oversized body is not retried")
    // Under the cap the same client answers.
    val ok = AnthropicMessagesClient(
      settings.copy(maxResponseBytes = 2048),
      keys,
      Canned(Seq(Right(HttpReply(200, Map.empty, okBody)))),
      noSleep
    )
    assert(ok.complete(req).isRight)
  }

  test("item 7: a reply that arrives after the attempt's deadline is discarded") {
    var now = 0L
    // The transport ignores its timeout: it "takes" 4 s against a 3 s budget, then answers 200.
    final class Slow extends LlmTransport:
      var calls = 0
      def post(uri: URI, headers: Seq[(String, String)], body: String, timeout: Duration) =
        calls += 1
        now += timeout.toMillis + 1000
        Right(HttpReply(200, Map.empty, okBody))
    val t = Slow()
    val c = AnthropicMessagesClient(settings, keys, t, noSleep, () => now)
    val out = c.complete(req.copy(timeBudgetMillis = Some(3000)))
    assert(out.left.exists(_.isInstanceOf[LlmError.Timeout]), out)
    assertEquals(t.calls, 1, "no retry is affordable after the budget is spent")
    // Without a request budget the attempt timeout (requestTimeout) still applies, so every
    // attempt is discarded and the retries end in a failure, never the late 200.
    now = 0L
    val t2 = Slow()
    val c2 = AnthropicMessagesClient(settings.copy(maxAttempts = 2), keys, t2, noSleep, () => now)
    assert(c2.complete(req).isLeft)
    assertEquals(t2.calls, 2)
  }

  test("item 4: only a known provider error type is kept; the message never is") {
    val sentinel = "SENTINEL_provider_text_91c2"
    def rejected(tpe: String) =
      val body = ujson.write(ujson.Obj("error" -> ujson.Obj("type" -> tpe, "message" -> sentinel)))
      AnthropicMessagesClient(
        settings,
        keys,
        Canned(Seq(Right(HttpReply(400, Map.empty, body)))),
        noSleep
      )
        .complete(req)
    assertEquals(
      rejected("invalid_request_error"),
      Left(LlmError.Rejected(400, "invalid_request_error"))
    )
    assertEquals(rejected(s"weird_$sentinel"), Left(LlmError.Rejected(400, "unknown_error")))
    Seq(rejected("invalid_request_error"), rejected(s"weird_$sentinel")).foreach { r =>
      val e = r.left.toOption.get
      assert(!e.describe.contains(sentinel) && !e.summary.contains(sentinel), e)
    }
  }

  test("item 7: the JDK transport's body subscriber refuses more than its cap and cancels") {
    final class Sub extends java.util.concurrent.Flow.Subscription:
      var cancelled = false
      var requested = 0L
      def request(n: Long): Unit = requested += n
      def cancel(): Unit = cancelled = true
    def chunk(n: Int) = java.util.List.of(java.nio.ByteBuffer.wrap(Array.fill[Byte](n)(65)))
    // Over the cap: fails with BodyTooLarge and cancels the stream.
    val big = JdkLlmTransport.LimitedBody(10)
    val s1 = Sub()
    big.onSubscribe(s1)
    big.onNext(chunk(6))
    big.onNext(chunk(6))
    big.onComplete()
    val err = intercept[java.util.concurrent.ExecutionException](
      big.getBody.toCompletableFuture.get()
    )
    assert(err.getCause.isInstanceOf[JdkLlmTransport.BodyTooLarge], err)
    assert(s1.cancelled)
    // Within the cap: the bytes.
    val small = JdkLlmTransport.LimitedBody(10)
    small.onSubscribe(Sub())
    small.onNext(chunk(4))
    small.onComplete()
    assertEquals(small.getBody.toCompletableFuture.get().length, 4)
    // A declared content-length over the cap is refused before any byte is read.
    val info = new java.net.http.HttpResponse.ResponseInfo:
      def statusCode(): Int = 200
      def headers(): java.net.http.HttpHeaders = java.net.http.HttpHeaders.of(
        java.util.Map.of("content-length", java.util.List.of("100")),
        (_, _) => true
      )
      def version(): java.net.http.HttpClient.Version = java.net.http.HttpClient.Version.HTTP_1_1
    val declared = JdkLlmTransport.limitedHandler(10).apply(info)
    val s2 = Sub()
    declared.onSubscribe(s2)
    assert(s2.cancelled && s2.requested == 0L)
    assert(declared.getBody.toCompletableFuture.isCompletedExceptionally)
    // An exchange failure caused by the cap is not retryable; other I/O failures are.
    val wrapped = java.io.IOException("wrapped", JdkLlmTransport.BodyTooLarge(10))
    assertEquals(
      JdkLlmTransport.failureOf(wrapped),
      TransportFailure("ResponseBodyTooLarge", false)
    )
    assertEquals(
      JdkLlmTransport.failureOf(java.io.IOException("x")),
      TransportFailure("IOException", true)
    )
  }

  test("a response without a text block is invalid") {
    val body = ujson.write(
      ujson.Obj("content" -> ujson.Arr(ujson.Obj("type" -> "thinking", "thinking" -> "x")))
    )
    assert(AnthropicMessagesClient.parse(body).isLeft)
  }
