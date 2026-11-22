package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.http.JdkHttpServer

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

/** The real JDK HTTP transport on an in-process loopback server (127.0.0.1, ephemeral port). No
  * other network is used. LOCAL/FIXTURE.
  */
class JdkHttpServerSuite extends FunSuite:
  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  private def withServer(maxBody: Int = 16384)(f: String => Unit): Unit =
    // The runtime passes the same services.http.max-request-body-bytes to both layers.
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_HTTP_MAX_REQUEST_BODY_BYTES" -> maxBody.toString))
    val a = app(Some(TestRunner(workflow(world()))), cfg)
    val server =
      JdkHttpServer(
        a.handle,
        a.router.refuse,
        "127.0.0.1",
        0,
        maxBody,
        apiThreads = 4,
        apiQueue = 16
      )
    server.start()
    try f(s"http://127.0.0.1:${server.address.getPort}")
    finally
      server.stop(0)
      a.shutdown()

  private def send(r: HttpRequest): HttpResponse[String] =
    client.send(r, HttpResponse.BodyHandlers.ofString())

  test("liveness over HTTP carries X-Request-Id and JSON") {
    withServer() { base =>
      val r = send(HttpRequest.newBuilder(URI.create(s"$base/healthz")).GET().build())
      assertEquals(r.statusCode, 200)
      assert(r.headers.firstValue("X-Request-Id").orElse("").startsWith("req_"))
      assert(r.headers.firstValue("Content-Type").orElse("").startsWith("application/json"))
      assertEquals(ujson.read(r.body)("status").str, "ok")
    }
  }

  test("an authenticated synchronous query over HTTP answers 200") {
    withServer() { base =>
      val body = query("How many publications does Ada Graphwell have?")
      val r = send(
        HttpRequest
          .newBuilder(URI.create(s"$base/v1/query"))
          .header("X-API-Key", TestApiKey)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body))
          .build()
      )
      assertEquals(r.statusCode, 200, r.body)
      assertEquals(ujson.read(r.body)("result")("status").str, "ANSWERED")
      val unauth = send(
        HttpRequest
          .newBuilder(URI.create(s"$base/v1/query"))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body))
          .build()
      )
      assertEquals(unauth.statusCode, 401)
    }
  }

  test("the transport bounds the body: an oversized request is 413 and is not read") {
    withServer(maxBody = 128) { base =>
      val r = send(
        HttpRequest
          .newBuilder(URI.create(s"$base/v1/query"))
          .header("X-API-Key", TestApiKey)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(query("x" * 5000)))
          .build()
      )
      assertEquals(r.statusCode, 413)
      assertEquals(ujson.read(r.body)("error")("code").str, "PAYLOAD_TOO_LARGE")
    }
  }

  test("query strings and path parameters reach the router decoded") {
    withServer() { base =>
      val r = send(
        HttpRequest
          .newBuilder(URI.create(s"$base/v1/graph/nodes/${res("ada").value}/neighbors?limit=1"))
          .header("X-API-Key", TestApiKey)
          .GET()
          .build()
      )
      assertEquals(r.statusCode, 200, r.body)
      assertEquals(ujson.read(r.body)("items").arr.size, 1)
      assert(ujson.read(r.body)("nextCursor").strOpt.isDefined)
    }
  }

  test("review M2: held sync queries saturate the API pool; /healthz stays prompt, extra is 503") {
    val gate = java.util.concurrent.CountDownLatch(1)
    val runner = TestRunner(workflow(world()), Some(gate), gateMillis = 20000)
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_QUERY_SYNC_WINDOW" -> "4s"))
    val a = app(Some(runner), cfg)
    // Two API threads and a queue of one: two held queries plus one queued fill it.
    val server = JdkHttpServer(
      a.handle,
      a.router.refuse,
      "127.0.0.1",
      0,
      16384,
      apiThreads = 2,
      apiQueue = 1,
      frontThreads = 2
    )
    server.start()
    val base = s"http://127.0.0.1:${server.address.getPort}"
    def postQ() =
      client.sendAsync(
        HttpRequest
          .newBuilder(URI.create(s"$base/v1/query"))
          .header("X-API-Key", TestApiKey)
          .header("Content-Type", "application/json")
          .POST(
            HttpRequest.BodyPublishers
              .ofString(query("How many publications does Ada Graphwell have?"))
          )
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
    try
      val held = Seq(postQ(), postQ())
      val end = System.currentTimeMillis() + 5000
      while runner.calls.get < 2 && System.currentTimeMillis() < end do Thread.sleep(5)
      assertEquals(runner.calls.get, 2, "both API threads hold a sync query")
      val queued = postQ()
      Thread.sleep(200)
      val t0 = System.nanoTime()
      val health = send(HttpRequest.newBuilder(URI.create(s"$base/healthz")).GET().build())
      val ms = (System.nanoTime() - t0) / 1000000
      assertEquals(health.statusCode, 200)
      assert(ms < 1000, s"/healthz took $ms ms while queries were held")
      val ready = send(HttpRequest.newBuilder(URI.create(s"$base/readyz")).GET().build())
      assertEquals(ready.statusCode, 200)
      val extra = postQ().get(5, java.util.concurrent.TimeUnit.SECONDS)
      assertEquals(extra.statusCode, 503, extra.body)
      assertEquals(ujson.read(extra.body)("error")("code").str, "CAPACITY_EXHAUSTED")
      assert(extra.headers.firstValue("X-Request-Id").isPresent)
      assert(!held.exists(_.isDone), "the held queries are still waiting")
      gate.countDown()
      (held :+ queued).foreach(f =>
        assert(Set(200, 202)(f.get(10, java.util.concurrent.TimeUnit.SECONDS).statusCode))
      )
    finally
      gate.countDown()
      server.stop(0)
      a.shutdown()
  }
