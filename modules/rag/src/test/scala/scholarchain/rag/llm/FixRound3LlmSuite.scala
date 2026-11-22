package scholarchain.rag.llm

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.FunSuite
import scholarchain.rag.embedding.{HttpReply, Sleeper, TransportFailure}
import scholarchain.rag.workflow.{LlmError, LlmRequest}
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{Secret, SecretSource}

import java.io.IOException
import java.net.{InetAddress, InetSocketAddress, URI}
import java.time.Duration
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{Executors, ThreadFactory}

/** Phase 9 fix round 3, minors 5 and 6.
  *
  * Minor 5 drives [[JdkLlmTransport]] against a local JDK `HttpServer` bound to 127.0.0.1 on an
  * ephemeral port (no new dependency, no external network): a server that sends its headers and
  * then trickles the body, and servers that send more than the 256 KiB cap. Minor 6 checks that
  * the first-call key lookup runs inside the model call's deadline. No key is real.
  */
class FixRound3LlmSuite extends FunSuite:
  private val daemons: ThreadFactory = (r: Runnable) =>
    val t = Thread(r, "fix-round-3-http")
    t.setDaemon(true)
    t

  /** A loopback server with the given handlers; stopped after `body`. */
  private def withServer[A](handlers: (String, HttpExchange => Unit)*)(body: Int => A): A =
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    server.setExecutor(Executors.newCachedThreadPool(daemons))
    handlers.foreach((path, h) => server.createContext(path, ex => h(ex)))
    server.start()
    try body(server.getAddress.getPort)
    finally server.stop(0)

  private def uri(port: Int, path: String) = URI.create(s"http://127.0.0.1:$port$path")
  private val headers = Seq("content-type" -> "application/json")

  // ---- Minor 5: the whole-exchange deadline and the body cap against a real server ----------

  test(
    "minor 5: headers then a trickled body: the whole-exchange deadline fires within its bound"
  ) {
    val headersSent = AtomicBoolean(false)
    val chunks = AtomicInteger(0)
    val trickle: HttpExchange => Unit = ex =>
      ex.getRequestBody.readAllBytes()
      ex.sendResponseHeaders(200, 0) // chunked: headers now, body later
      headersSent.set(true)
      val out = ex.getResponseBody
      try
        (1 to 200).foreach { _ =>
          out.write("{".getBytes)
          out.flush()
          chunks.incrementAndGet()
          Thread.sleep(100)
        }
      catch case _: IOException | _: InterruptedException => ()
      finally ex.close()
    withServer("/slow" -> trickle) { port =>
      val deadlineMs = 1000L
      val t = JdkLlmTransport.default()
      val t0 = System.nanoTime()
      val r = t.post(uri(port, "/slow"), headers, "{}", Duration.ofMillis(deadlineMs))
      val tookMs = (System.nanoTime() - t0) / 1000000L
      assertEquals(r, Left(TransportFailure("ResponseDeadlineExceeded", retryable = true)))
      assert(headersSent.get, "the server sent its headers before the deadline")
      assert(chunks.get >= 2, s"the body was trickling (${chunks.get} chunks)")
      // Not before the deadline, and within the workflow's 1 s post-deadline allowance after it
      // (the body would have taken 20 s).
      assert(tookMs >= deadlineMs - 50, s"returned after $tookMs ms")
      assert(tookMs < deadlineMs + 1000, s"returned after $tookMs ms")
    }
  }

  private val overCap = AnthropicSettings.DefaultMaxResponseBytes + 1024

  test("minor 5: a body over the 256 KiB cap is refused (declared length and chunked stream)") {
    val declared: HttpExchange => Unit = ex =>
      ex.getRequestBody.readAllBytes()
      val bytes = Array.fill[Byte](overCap)('a'.toByte)
      ex.sendResponseHeaders(200, bytes.length.toLong)
      try ex.getResponseBody.write(bytes)
      catch case _: IOException => ()
      finally ex.close()
    val streamed: HttpExchange => Unit = ex =>
      ex.getRequestBody.readAllBytes()
      ex.sendResponseHeaders(200, 0)
      val out = ex.getResponseBody
      val piece = Array.fill[Byte](8192)('b'.toByte)
      try (0 to overCap / piece.length).foreach(_ => out.write(piece))
      catch case _: IOException => ()
      finally ex.close()
    val small: HttpExchange => Unit = ex =>
      ex.getRequestBody.readAllBytes()
      val bytes = "{\"ok\":true}".getBytes
      ex.sendResponseHeaders(200, bytes.length.toLong)
      ex.getResponseBody.write(bytes)
      ex.close()
    withServer("/declared" -> declared, "/streamed" -> streamed, "/small" -> small) { port =>
      val t = JdkLlmTransport.default()
      val tooLarge = Left(TransportFailure("ResponseBodyTooLarge", retryable = false))
      Seq("/declared", "/streamed").foreach { p =>
        assertEquals(t.post(uri(port, p), headers, "{}", Duration.ofSeconds(10)), tooLarge, p)
      }
      // A body under the cap is returned whole.
      t.post(uri(port, "/small"), headers, "{}", Duration.ofSeconds(10)) match
        case Right(HttpReply(200, _, body)) => assertEquals(body, "{\"ok\":true}")
        case other => fail(s"unexpected $other")
    }
  }

  // ---- Minor 6: the key lookup inside the model-call deadline -------------------------------

  private val Placeholder = "test-placeholder-key"
  private val base =
    AnthropicSettings("claude-test-model", Some("scholarchain/test/anthropic-api-key"))
  private val req = LlmRequest("collab-planner.v1", "system text", "user text", 300)
  private val noSleep: Sleeper = _ => ()

  /** A SecretSource that takes `millis` per lookup and counts its calls. */
  final class SlowSecrets(millis: Long) extends SecretSource:
    val calls = AtomicInteger(0)
    def secretString(secretId: String): Either[StorageError, Secret] =
      calls.incrementAndGet()
      try Thread.sleep(millis)
      catch case _: InterruptedException => ()
      Right(Secret.of(Placeholder).get)

  /** A transport that records whether it was called. */
  final class Recording extends LlmTransport:
    val calls = AtomicInteger(0)
    def post(u: URI, h: Seq[(String, String)], b: String, timeout: Duration) =
      calls.incrementAndGet()
      Left(TransportFailure("not used", retryable = false))

  test("minor 6: a key lookup that would start too late is not started") {
    val secrets = SlowSecrets(0)
    val t = Recording()
    val c = AnthropicMessagesClient(
      base,
      LlmKeySource.fromSecretSource(secrets),
      t,
      noSleep
    )
    // 500 ms left, less than minAttemptMillis (1000 ms).
    val r = c.complete(req.copy(timeBudgetMillis = Some(500)))
    assertEquals(r, Left(LlmError.Timeout("the time budget is exhausted before the key lookup")))
    assertEquals(secrets.calls.get, 0)
    assertEquals(c.keyLookups, 0)
    assertEquals(t.calls.get, 0)
  }

  test("minor 6: a slow SecretSource lookup that overruns the deadline fails the call in time") {
    val secrets = SlowSecrets(3000)
    val t = Recording()
    val c = AnthropicMessagesClient(
      base.copy(minAttemptMillis = 50),
      LlmKeySource.fromSecretSource(secrets),
      t,
      noSleep
    )
    val budget = 400L
    val t0 = System.nanoTime()
    val r = c.complete(req.copy(timeBudgetMillis = Some(budget)))
    val tookMs = (System.nanoTime() - t0) / 1000000L
    assertEquals(
      r,
      Left(LlmError.Timeout("the key lookup did not finish within the time budget"))
    )
    // Returned by the deadline plus the 1 s allowance, not after the 3 s lookup.
    assert(tookMs < budget + 1000, s"returned after $tookMs ms")
    assertEquals(secrets.calls.get, 1)
    assertEquals(c.keyLookups, 1)
    assertEquals(t.calls.get, 0, "no HTTP attempt after a failed lookup")
  }

  test("minor 6: the lookup's time counts against the attempt that follows it") {
    val secrets = SlowSecrets(300)
    val t = Recording()
    val c = AnthropicMessagesClient(
      base.copy(minAttemptMillis = 800),
      LlmKeySource.fromSecretSource(secrets),
      t,
      noSleep
    )
    // 1000 ms: enough to start the lookup (>= 800), not enough left for an attempt after it.
    val r = c.complete(req.copy(timeBudgetMillis = Some(1000)))
    assertEquals(r, Left(LlmError.Timeout("the time budget is exhausted before the attempt")))
    assertEquals(t.calls.get, 0)
    // The key was fetched in time and is cached: the next call does not look it up again.
    assertEquals(c.keyLookups, 1)
    c.complete(req.copy(timeBudgetMillis = Some(5000)))
    assertEquals(secrets.calls.get, 1)
    assertEquals(t.calls.get, 1)
  }
