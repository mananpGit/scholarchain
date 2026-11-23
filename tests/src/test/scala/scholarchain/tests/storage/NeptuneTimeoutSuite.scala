package scholarchain.tests.storage

import munit.FunSuite
import scholarchain.core.config.{NeptuneConfig, RequestPathConfig}
import scholarchain.core.model.TimeWindow
import scholarchain.services.ServicesFixtures
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.{GraphQueries, NeptuneGraphReader}
import scholarchain.storage.ports.GraphReader
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  ExecuteOpenCypherQueryResponse
}

import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Requirement 15: a Neptune timeout, from storage's real [[NeptuneGraphReader]] up through the
  * services graph routes (LOCAL/FIXTURE). The Neptune client is an in-process stub: every call
  * waits `hangMillis` (standing for the SDK's attempt timeout) and then throws the read timeout
  * the url-connection client raises. No network and no AWS.
  */
class NeptuneTimeoutSuite extends FunSuite:

  /** A Neptune data client that times out on every openCypher call. */
  final class TimingOutNeptune(hangMillis: Long) extends NeptunedataClient:
    val calls: AtomicInteger = AtomicInteger(0)
    val queries: java.util.concurrent.ConcurrentLinkedQueue[String] =
      java.util.concurrent.ConcurrentLinkedQueue[String]()
    def serviceName(): String = "neptune-db"
    def close(): Unit = ()
    override def executeOpenCypherQuery(
        r: ExecuteOpenCypherQueryRequest
    ): ExecuteOpenCypherQueryResponse =
      calls.incrementAndGet()
      queries.add(r.openCypherQuery())
      if hangMillis > 0 then Thread.sleep(hangMillis)
      throw SdkClientException
        .builder()
        .message("Unable to execute HTTP request: Read timed out (neptune-secret-endpoint-7f3a)")
        .cause(SocketTimeoutException("Read timed out"))
        .build()

  private val neptune = NeptuneConfig("localhost", 8182, true, true, None)
  private val rp = RequestPathConfig.Default
  private given Sleeper = Sleeper.real
  private given JitterSource = JitterSource.random()

  private def reader(stub: TimingOutNeptune): GraphReader =
    NeptuneGraphReader
      .runtime(stub, neptune, RetryPolicy.requestPath(rp))
      .fold(e => fail(e.toString), identity)

  private val ada = ServicesFixtures.res("ada")

  test("15: a timing-out Neptune read is a typed failure after maxAttempts, within the budget") {
    val stub = TimingOutNeptune(50)
    val q = GraphQueries.researcher(ada).fold(e => fail(e.toString), identity)
    val started = System.nanoTime()
    val r = reader(stub).read(q)
    val elapsedMs = (System.nanoTime() - started) / 1000000
    assert(r.isLeft, s"expected a failure, got $r")
    assertEquals(stub.calls.get(), rp.maxAttempts, "one call per allowed attempt, no more")
    assert(elapsedMs < rp.totalBudget.toMillis, s"took $elapsedMs ms")
    r.left.foreach {
      case _: StorageError.RetriesExhausted | _: StorageError.ServiceFailure => ()
      case other => fail(s"unexpected error type $other")
    }
  }

  test("15: the read guard still holds while Neptune times out (only catalogue templates sent)") {
    val stub = TimingOutNeptune(0)
    val q = GraphQueries
      .coauthors(ada, TimeWindow(2016, 2020), 25)
      .fold(e => fail(e.toString), identity)
    reader(stub).read(q)
    // CR-07: an empty query log would make the per-query check below vacuous.
    assert(stub.calls.get() > 0, "no openCypher query reached the Neptune client")
    assertEquals(stub.queries.size(), stub.calls.get(), "every call recorded its query text")
    stub.queries.forEach(text => assertEquals(text, GraphQueries.CoauthorsText))
  }

  test("15: through the services graph route, a Neptune timeout is a 5xx with fixed text") {
    import ServicesFixtures.*
    val stub = TimingOutNeptune(20)
    val a = app(None, graph = reader(stub))
    try
      val started = System.nanoTime()
      val node = a.handle(get(s"/v1/graph/nodes/${ada.value}"))
      val neighbours = a.handle(get(s"/v1/graph/nodes/${ada.value}/neighbors"))
      val elapsedMs = (System.nanoTime() - started) / 1000000
      Seq(node, neighbours).foreach { r =>
        assert(Set(502, 503, 504)(r.status), s"status ${r.status}: ${ujson.write(r.obj)}")
        val body = ujson.write(r.obj)
        Seq("Read timed out", "neptune-secret-endpoint", "MATCH", "SdkClientException").foreach(w =>
          assert(!body.contains(w), s"the response leaks '$w': $body")
        )
      }
      // Two service attempts of two storage attempts each, per route, at most.
      assert(stub.calls.get() <= 8, s"${stub.calls.get()} Neptune calls for two requests")
      assert(elapsedMs < 2 * 10000, s"took $elapsedMs ms")
    finally a.shutdown()
  }
