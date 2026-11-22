package scholarchain.storage.runtime

import com.typesafe.config.{Config, ConfigFactory}
import scholarchain.core.config.*
import scholarchain.core.model.TimeWindow
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.neptune.{GraphQueries, NeptuneGraphReader}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.s3.S3ObjectStore
import scholarchain.storage.testkit.RequestPathFixtures.*
import scholarchain.storage.testkit.{FixtureIds, HangingDynamoDb, VirtualTimeouts}
import scholarchain.storage.vectors.S3VectorStore
import scholarchain.storage.{StorageError, orThrow}
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.core.{ResponseBytes, SdkClient}
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  ExecuteOpenCypherQueryResponse
}
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  GetObjectResponse,
  HeadObjectRequest,
  HeadObjectResponse
}
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{QueryVectorsRequest, QueryVectorsResponse}

import java.time.{Duration, Instant}
import java.util.Optional

final class HangingS3Vectors(t: VirtualTimeouts) extends S3VectorsClient:
  var closed = 0
  def serviceName(): String = "s3vectors"
  def close(): Unit = closed += 1
  override def queryVectors(r: QueryVectorsRequest): QueryVectorsResponse = t.timeOut()

final class HangingNeptune(t: VirtualTimeouts) extends NeptunedataClient:
  var closed = 0
  def serviceName(): String = "neptune-db"
  def close(): Unit = closed += 1
  override def executeOpenCypherQuery(
      r: ExecuteOpenCypherQueryRequest
  ): ExecuteOpenCypherQueryResponse = t.timeOut()

final class HangingS3(t: VirtualTimeouts) extends S3Client:
  var closed = 0
  def serviceName(): String = "s3"
  def close(): Unit = closed += 1
  override def getObjectAsBytes(r: GetObjectRequest): ResponseBytes[GetObjectResponse] =
    t.timeOut()
  override def headObject(r: HeadObjectRequest): HeadObjectResponse = t.timeOut()

/** R2 and F4: every request-path build is bounded by `scholarchain.storage.request-path`, and
  * the batch builds are unchanged. No request leaves the process.
  */
class RequestPathReadsSuite extends munit.FunSuite:
  private val settings = AwsClients.Settings(
    "us-east-2",
    StaticCredentialsProvider.create(
      AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
    )
  )
  private val neptune =
    NeptuneConfig("db.cluster.example.us-east-2.neptune.amazonaws.com", 8182, true, true, None)

  private val complete: Config = ConfigFactory
    .parseString(
      """scholarchain {
        |  aws { account-id = "123456789012", region = "us-east-2" }
        |  storage {
        |    s3.bucket = "example-runtime-bucket"
        |    dynamodb.tables {
        |      run-ledger = "example-run-ledger"
        |      entity-link-cache = "example-entity-link-cache"
        |      query-session = "example-query-session"
        |      evidence-bundle = "example-evidence-bundle"
        |      artifact-registry = "example-artifact-registry"
        |      researcher-metric-cache = "example-researcher-metric-cache"
        |    }
        |    s3-vectors.bucket = "example-vectors"
        |    request-path {
        |      connect-timeout = "1s"
        |      socket-timeout = "2s"
        |      attempt-timeout = "3s"
        |      call-timeout = "4s"
        |      max-attempts = 3
        |      total-budget = "11s"
        |    }
        |  }
        |}""".stripMargin
    )
    .withFallback(ConfigLoader.referenceConfig())
    .resolve()

  private def ok[A](e: Either[List[ConfigError], A]): A =
    e.fold(errs => fail(errs.mkString("; ")), identity)

  private val aws = ok(AwsConfig.from(complete))
  private val s3 = ok(S3Config.from(complete))
  private val tables = ok(DynamoDbTables.from(complete))
  private val vectorsConfig = ok(S3VectorsConfig.from(complete))

  private def timeouts(c: SdkClient): (Optional[Duration], Optional[Duration]) =
    val o = c.serviceClientConfiguration().overrideConfiguration()
    (o.apiCallAttemptTimeout(), o.apiCallTimeout())

  private def assertBounded(
      name: String,
      r: Either[StorageError, Any],
      calls: Int,
      elapsed: scala.concurrent.duration.FiniteDuration,
      rp: RequestPathConfig
  )(using munit.Location): Unit =
    assert(r.left.exists(_.isInstanceOf[StorageError.RetriesExhausted]), s"$name -> $r")
    assert(calls >= 1 && calls <= rp.maxAttempts, s"$name: $calls calls")
    assert(elapsed <= rp.totalBudget, s"$name: $elapsed")

  test("the test configuration is read from scholarchain.storage.request-path") {
    assertEquals(ok(RequestPathConfig.from(complete)), Custom)
  }

  // ---- hanging clients: each store fails within the configured budget -----------------------

  for rp <- Seq(Default, Custom) do
    val label = if rp == Default then "default" else "custom"

    test(s"[$label] vector query that hangs on every call fails within the budget") {
      val t = VirtualTimeouts(rp.callTimeout)
      given Sleeper = t.sleeper
      given JitterSource = JitterSource.fixed(0.999)
      val stub = HangingS3Vectors(t)
      val p = RequestPathReads.vectorStoreFromClient(
        stub,
        "example-vectors",
        RetryPolicy.requestPath(rp).withClock(t.clock)
      )
      val r = p.port.query("paper-abstract-v1", Array.fill(4)(0.1f), 10, None)
      assertBounded("vectors", r, t.calls, t.elapsed, rp)
      p.close()
      p.close()
      assertEquals(stub.closed, 1)
    }

    test(s"[$label] graph read that hangs on every call fails within the budget") {
      val t = VirtualTimeouts(rp.callTimeout)
      given Sleeper = t.sleeper
      given JitterSource = JitterSource.fixed(0.999)
      val p = RequestPathReads
        .graphReaderFromClient(
          HangingNeptune(t),
          neptune,
          RetryPolicy.requestPath(rp).withClock(t.clock)
        )
        .orThrow
      val q = GraphQueries.coauthors(FixtureIds.res("alice"), TimeWindow(2016, 2020), 10).orThrow
      assertBounded("graph", p.port.read(q), t.calls, t.elapsed, rp)
      p.close()
    }

    test(s"[$label] metric cache GetItem that hangs on every call fails within the budget") {
      val h = HangingDynamoDb(rp.callTimeout)
      given Sleeper = d => h.advance(d)
      given JitterSource = JitterSource.fixed(0.999)
      val p = RequestPathReads.metricCacheFromClient(
        h,
        tables,
        RetryPolicy.requestPath(rp).withClock(h.clock)
      )
      val r = p.port.get(FixtureIds.res("alice"), TimeWindow(2016, 2020))
      assertBounded("metrics", r, h.calls, h.elapsed, rp)
      p.close()
      assertEquals(h.closed, 1)
    }

    test(s"[$label] entity link GetItem that hangs on every call fails within the budget") {
      val h = HangingDynamoDb(rp.callTimeout)
      given Sleeper = d => h.advance(d)
      given JitterSource = JitterSource.fixed(0.999)
      val p = RequestPathReads.entityLinksFromClient(
        h,
        tables,
        RetryPolicy.requestPath(rp).withClock(h.clock)
      )
      assertBounded("entityLinks", p.port.get(FixtureIds.mnt("m1")), h.calls, h.elapsed, rp)
      p.close()
    }

    test(s"[$label] object get and head that hang on every call fail within the budget") {
      for op <- Seq("get", "head") do
        val t = VirtualTimeouts(rp.callTimeout)
        given Sleeper = t.sleeper
        given JitterSource = JitterSource.fixed(0.999)
        val p = RequestPathReads.objectsFromClient(
          HangingS3(t),
          "example-runtime-bucket",
          RetryPolicy.requestPath(rp).withClock(t.clock)
        )
        val key = "semantic-context/vector-text/paper-abstract/ab/x.txt"
        val r = if op == "get" then p.port.get(key) else p.port.head(key)
        assertBounded(s"objects.$op", r, t.calls, t.elapsed, rp)
        p.close()
    }

  // ---- runtime builds carry the configured values --------------------------------------------

  private def assertConfigured(p: RequestPathPort[?], rp: RequestPathConfig)(using
      munit.Location
  ): Unit =
    assertEquals(p.retry, RetryPolicy.requestPath(rp))
    assertEquals(timeouts(p.client), sdkTimeouts(rp))

  test("runtime builds (with settings) carry the configured policy and timeouts") {
    val v = RequestPathReads.vectorStoreWithSettings(settings, vectorsConfig, Custom).orThrow
    assertConfigured(v, Custom)
    assertEquals(v.port.asInstanceOf[S3VectorStore].retry, RetryPolicy.requestPath(Custom))
    val g = RequestPathReads.graphReaderWithSettings(settings, neptune, Custom).orThrow
    assertConfigured(g, Custom)
    assertEquals(g.port.asInstanceOf[NeptuneGraphReader].retry, RetryPolicy.requestPath(Custom))
    val m = RequestPathReads.metricCacheWithSettings(settings, tables, Custom).orThrow
    assertConfigured(m, Custom)
    val e = RequestPathReads.entityLinksWithSettings(settings, tables, Custom).orThrow
    assertConfigured(e, Custom)
    val o = RequestPathReads.objectsWithSettings(settings, s3, Custom).orThrow
    assertConfigured(o, Custom)
    assertEquals(o.port.asInstanceOf[S3ObjectStore].retry, RetryPolicy.requestPath(Custom))
    assertEquals(o.port.bucket, "example-runtime-bucket")
    Seq(v, g, m, e, o).foreach(_.close())
    assert(Seq(v, g, m, e, o).forall(_.isClosed))
  }

  test("public factories read every value from configuration, without a network call") {
    val rp = ok(RequestPathConfig.from(complete))
    val ports: Seq[RequestPathPort[?]] = Seq(
      RequestPathReads.vectorStore(aws, vectorsConfig, rp, Map.empty).orThrow,
      RequestPathReads.graphReader(aws, neptune, rp, Map.empty).orThrow,
      RequestPathReads.metricCache(aws, tables, rp, Map.empty).orThrow,
      RequestPathReads.entityLinks(aws, tables, rp, Map.empty).orThrow,
      RequestPathReads.objects(aws, s3, rp, Map.empty).orThrow
    )
    ports.foreach(assertConfigured(_, Custom))
    ports.foreach(_.close())
  }

  test("the runtime graph reader refuses a non-read-only configuration") {
    val r =
      RequestPathReads.graphReaderWithSettings(settings, neptune.copy(readOnly = false), Custom)
    assert(r.left.exists(_.isInstanceOf[StorageError.Unsupported]), r.toString)
  }

  // ---- batch builds are unchanged ------------------------------------------------------------

  test("batch builds are unchanged: StoragePorts keeps Default and the batch timeouts") {
    val p = StoragePorts
      .fromConfig(complete, env = Map.empty, now = () => Instant.parse("2026-11-19T10:00:00Z"))
      .orThrow
    try
      assertEquals(p.vectors.asInstanceOf[S3VectorStore].retry, RetryPolicy.Default)
      assertEquals(p.objects.asInstanceOf[S3ObjectStore].retry, RetryPolicy.Default)
    finally p.close()
    val batch = Seq[SdkClient](
      AwsClients.s3(settings),
      AwsClients.dynamoDb(settings),
      AwsClients.s3Vectors(settings),
      AwsClients.neptuneData(settings, neptune)
    )
    batch.foreach { c =>
      assertEquals(
        timeouts(c),
        (Optional.of(AwsClients.Timeouts.ApiCallAttempt), Optional.of(AwsClients.Timeouts.ApiCall))
      )
      c.close()
    }
  }
