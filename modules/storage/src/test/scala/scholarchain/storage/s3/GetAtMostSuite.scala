package scholarchain.storage.s3

import scholarchain.core.config.RequestPathConfig
import scholarchain.storage.StorageError
import scholarchain.storage.fakes.InMemoryObjectStore
import scholarchain.storage.ports.{ObjectInfo, ObjectStore, PutOutcome}
import scholarchain.storage.retry.{CallDeadline, JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.runtime.RequestPathReads
import scholarchain.storage.testkit.{RequestPathFixtures, SlowCalls}
import software.amazon.awssdk.core.sync.ResponseTransformer
import software.amazon.awssdk.http.AbortableInputStream
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  GetObjectRequest,
  GetObjectResponse,
  NoSuchKeyException,
  S3Exception
}

import java.io.{ByteArrayInputStream, InputStream}
import scala.concurrent.duration.*

/** Phase 9 fix round 5, m1 (storage part): `ObjectStore.getAtMost(key, maxBytes)` returns the
  * object if it holds at most `maxBytes` bytes, `None` if absent, and the fixed
  * `ObjectStore.tooLarge(maxBytes)` if larger, never holding more than `maxBytes + 1` bytes. On the
  * request path it is one ranged GetObject under the per-call bound. No request leaves the process.
  */
class GetAtMostSuite extends munit.FunSuite:
  private given Sleeper = _ => ()
  private given JitterSource = JitterSource.fixed(0.0)

  private val Key = "semantic-context/run-1/private-name.txt"

  /** Bytes the stub has handed to the reader, counted as they are read. */
  final class CountingStream(in: InputStream) extends InputStream:
    var served: Long = 0
    override def read(): Int =
      val b = in.read()
      if b >= 0 then served += 1
      b
    override def read(buf: Array[Byte], off: Int, len: Int): Int =
      val n = in.read(buf, off, len)
      if n > 0 then served += n
      n

  /** A slow S3 stub: `GetObject` honours (or, with `honourRange = false`, ignores) the `Range`
    * header, answers 416 for a range on an empty object as S3 does, and counts the bytes served.
    */
  final class SizedS3(
      objects: Map[String, Array[Byte]],
      delay: FiniteDuration = 10.millis,
      honourRange: Boolean = true,
      honourOverride: Boolean = true,
      failStatus: Option[Int] = None
  ) extends S3Client:
    val slow: SlowCalls = SlowCalls(delay, honourOverride)
    var served: Long = 0
    var ranges: Vector[String] = Vector.empty
    def serviceName(): String = "s3"
    def close(): Unit = ()

    override def getObject[R](
        r: GetObjectRequest,
        t: ResponseTransformer[GetObjectResponse, R]
    ): R =
      slow.slow("GetObject", r) {
        ranges :+= r.range()
        failStatus.foreach(s => throw S3Exception.builder().statusCode(s).message("stub").build())
        val bytes = objects.getOrElse(
          r.key(),
          throw NoSuchKeyException.builder().statusCode(404).message("stub").build()
        )
        val end = Option(r.range()).filter(_ => honourRange).map(_.stripPrefix("bytes=0-").toLong)
        if end.isDefined && bytes.isEmpty then
          throw S3Exception.builder().statusCode(416).message("stub").build()
        val n = end.fold(bytes.length)(e => math.min(bytes.length.toLong, e + 1).toInt)
        val in = CountingStream(ByteArrayInputStream(bytes, 0, n))
        try
          t.transform(
            GetObjectResponse.builder().contentLength(n.toLong).build(),
            AbortableInputStream.create(in)
          )
        finally served += in.served
      }

  private val small = "abcdefghij".getBytes // 10 bytes
  private val big = Array.fill[Byte](1000000)('Z'.toByte)

  private def s3(stub: SizedS3) = S3ObjectStore(stub, "bucket", RetryPolicy.NoRetry)

  test("S3: under the cap and exactly at the cap return the bytes; the read is ranged") {
    val stub = SizedS3(Map("small" -> small))
    assertEquals(s3(stub).getAtMost("small", 100).map(_.map(_.toSeq)), Right(Some(small.toSeq)))
    assertEquals(s3(stub).getAtMost("small", 10).map(_.map(_.toSeq)), Right(Some(small.toSeq)))
    assertEquals(stub.ranges, Vector("bytes=0-100", "bytes=0-10"))
  }

  test("S3: over the cap is the fixed error, and at most maxBytes + 1 bytes are read") {
    for honour <- Seq(true, false) do
      val stub = SizedS3(Map(Key -> big), honourRange = honour)
      val r = s3(stub).getAtMost(Key, 100)
      assertEquals(r, Left(ObjectStore.tooLarge(100)))
      assertEquals(stub.served, 101L, s"honourRange = $honour")
      val text = r.left.toOption.get.describe
      assert(!text.contains(Key) && !text.contains("private-name") && !text.contains("ZZ"), text)
    // One byte over the cap.
    val edge = SizedS3(Map("k" -> small))
    assertEquals(s3(edge).getAtMost("k", 9), Left(ObjectStore.tooLarge(9)))
    assertEquals(edge.served, 10L)
  }

  test("S3: a missing object is None; an empty object is the empty array (S3 answers 416)") {
    val stub = SizedS3(Map("empty" -> Array.emptyByteArray))
    assertEquals(s3(stub).getAtMost("missing", 100), Right(None))
    assertEquals(s3(stub).getAtMost("empty", 100).map(_.map(_.length)), Right(Some(0)))
  }

  test("S3: maxBytes <= 0 (or above the array limit) is refused before any call") {
    val stub = SizedS3(Map("small" -> small))
    for cap <- Seq(0L, -1L, Long.MinValue, ObjectStore.MaxGetAtMostBytes + 1, Long.MaxValue) do
      assertEquals(s3(stub).getAtMost("small", cap), Left(ObjectStore.badCap(cap)))
    assertEquals(stub.slow.calls("GetObject"), 0)
  }

  // ---- request path: the per-call bound ---------------------------------------------------

  private def objectsOver(stub: SizedS3, rp: RequestPathConfig): ObjectStore =
    given Sleeper = stub.slow.sleeper
    given JitterSource = JitterSource.fixed(0.999)
    RequestPathReads
      .objectsFromClient(stub, "bucket", RetryPolicy.requestPath(rp).withClock(stub.slow.clock))
      .port

  test("request path: a hung GetObject is cut by its apiCallTimeout and fails within B") {
    for rp <- Seq(RequestPathFixtures.Default, RequestPathFixtures.Custom) do
      val stub = SizedS3(Map(Key -> small), delay = 10.minutes)
      val r = objectsOver(stub, rp).getAtMost(Key, 100)
      r match
        // The SDK's ApiCallTimeoutException is not retried, so the call ends at `call-timeout`,
        // before B, as a service failure (the same as `get`); past B it would be the fixed
        // `CallDeadline.exceeded(GetAtMostOp, _)`.
        case Left(StorageError.ServiceFailure(_, m)) => assert(m.contains("ApiCallTimeout"), m)
        case Left(StorageError.RetriesExhausted(op, _, CallDeadline.Exceeded)) =>
          assertEquals(op, ObjectStore.GetAtMostOp)
        case other => fail(s"$rp: expected a bounded failure, got $other")
      assertEquals(stub.slow.elapsed, rp.callTimeout.min(rp.totalBudget), rp.toString)
      assert(stub.slow.elapsed <= rp.totalBudget, s"$rp: ${stub.slow.elapsed}")
      val started = stub.slow.started
      assert(started.nonEmpty && started.forall(_._2 < rp.totalBudget), started.toString)
      assert(
        started.forall((_, at, t) =>
          t.exists(x => x <= rp.callTimeout && at + x <= rp.totalBudget)
        ),
        started.toString
      )
  }

  test("request path: a failure that ends past B is the fixed deadline error, with no key") {
    val rp = RequestPathFixtures.Default
    // The stub ignores the request timeout (worst-case SDK cancel latency) and then fails.
    val stub =
      SizedS3(Map(Key -> small), delay = 16.seconds, honourOverride = false, failStatus = Some(500))
    val r = objectsOver(stub, rp).getAtMost(Key, 100)
    assertEquals(r, Left(CallDeadline.exceeded(ObjectStore.GetAtMostOp, 1)))
    assertEquals(stub.slow.calls("GetObject"), 1, "no attempt starts after B")
    assert(!r.left.toOption.get.describe.contains("private-name"))
  }

  test("request path: the normal path, at the cap and over it, is unchanged by the bound") {
    val rp = RequestPathFixtures.Default
    val stub = SizedS3(Map("small" -> small, Key -> big), delay = 9.seconds)
    val o = objectsOver(stub, rp)
    assertEquals(o.getAtMost("small", 10).map(_.map(_.toSeq)), Right(Some(small.toSeq)))
    assertEquals(o.getAtMost(Key, 1024), Left(ObjectStore.tooLarge(1024)))
    assertEquals(stub.served, 10L + 1025L)
    assert(stub.slow.started.forall(_._3.exists(_ <= rp.callTimeout)), stub.slow.started.toString)
  }

  // ---- in-memory fake and the trait default -----------------------------------------------

  private def checkContract(o: ObjectStore)(using munit.Location): Unit =
    o.putImmutable("small", small, "text/plain")
    o.putImmutable(Key, big, "text/plain")
    assertEquals(o.getAtMost("small", 11).map(_.map(_.toSeq)), Right(Some(small.toSeq)))
    assertEquals(o.getAtMost("small", 10).map(_.map(_.toSeq)), Right(Some(small.toSeq)))
    assertEquals(o.getAtMost("small", 9), Left(ObjectStore.tooLarge(9)))
    assertEquals(o.getAtMost(Key, 100), Left(ObjectStore.tooLarge(100)))
    assertEquals(o.getAtMost("missing", 100), Right(None))
    assertEquals(o.getAtMost("small", 0), Left(ObjectStore.badCap(0)))

  test("in-memory fake: the same contract") {
    checkContract(InMemoryObjectStore("bucket"))
  }

  /** A wrapper that implements only the abstract methods, so it uses the trait default. */
  final class Wrapper(u: ObjectStore) extends ObjectStore:
    var gets = 0
    def bucket: String = u.bucket
    def head(key: String): Either[StorageError, Option[ObjectInfo]] = u.head(key)
    def get(key: String): Either[StorageError, Option[Array[Byte]]] =
      gets += 1
      u.get(key)
    def putImmutable(k: String, b: Array[Byte], c: String): Either[StorageError, PutOutcome] =
      u.putImmutable(k, b, c)
    def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] =
      u.list(prefix, maxKeys)

  test("trait default: the same contract, and an over-cap object is never fetched") {
    val w = Wrapper(InMemoryObjectStore("bucket"))
    checkContract(w)
    assertEquals(w.gets, 2, "only the two under-cap reads call get")
  }
