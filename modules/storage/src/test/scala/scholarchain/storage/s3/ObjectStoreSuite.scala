package scholarchain.storage.s3

import scholarchain.core.config.S3Prefixes
import scholarchain.storage.fakes.InMemoryObjectStore
import scholarchain.storage.ports.PutOutcome
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.Records
import scholarchain.storage.{Sha256, StorageError, orThrow}
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.*

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** S3 key layout, run manifests, and immutable, hash-idempotent writes (fake and SDK adapter). */
class ObjectStoreSuite extends munit.FunSuite:
  private val layout = S3Layout(
    S3Prefixes("raw", "curated", "graph", "semantic-context", "reports", "logs")
  )

  test("versioned key layout: <prefix>/<dataset-or-stage>/run-<hex>/<relative>") {
    val k = layout.key(S3Area.Graph, "neptune-bulk", Records.runId, "nodes/researcher.csv").orThrow
    assertEquals(
      k,
      s"graph/neptune-bulk/run-${Records.runId.value.stripPrefix("run:")}/nodes/researcher.csv"
    )
    assert(
      layout.manifestKey(S3Area.Reports, "s", Records.runId).orThrow.endsWith("/_manifest.json")
    )
    assert(
      layout.provenanceKey(S3Area.Reports, "s", Records.runId).orThrow.endsWith("/_provenance.json")
    )
    assert(
      layout
        .key(S3Area.SemanticContext, "researcher-profile-v1", Records.runId, "x.txt")
        .orThrow
        .startsWith("semantic-context/")
    )
    assert(layout.key(S3Area.Graph, "Upper", Records.runId, "a").isLeft)
    assert(layout.key(S3Area.Graph, "ok", Records.runId, "../escape").isLeft)
    assert(layout.key(S3Area.Graph, "ok", Records.runId, "/abs").isLeft)
  }

  test("run manifest round trip with content hashes and source references") {
    val m = RunManifest(
      1,
      Records.runId.value,
      "stage",
      Records.Commit,
      Seq(
        RunManifestEntry("graph/x", Sha256.ofText("x"), Some(1), Some(1), Seq("s3://in/a")),
        RunManifestEntry("dynamodb://T", Sha256.ofText("digest"), None, Some(3), Seq("s3://in/a"))
      )
    )
    assertEquals(RunManifest.parse(m.toJson), Right(m))
    assert(RunManifest.parse(m.copy(manifestVersion = 9).toJson).isLeft)
    assert(RunManifest.parse("{}").isLeft)
  }

  test("fake: write once, identical rewrite unchanged, different content refused") {
    val s = InMemoryObjectStore("bucket")
    val k = "graph/a"
    assertEquals(s.putImmutable(k, "a".getBytes(UTF_8), "text/plain"), Right(PutOutcome.Created))
    assertEquals(s.putImmutable(k, "a".getBytes(UTF_8), "text/plain"), Right(PutOutcome.Unchanged))
    assert(
      s.putImmutable(k, "b".getBytes(UTF_8), "text/plain")
        .left
        .exists(_.isInstanceOf[StorageError.Conflict])
    )
    assertEquals(s.head(k).orThrow.flatMap(_.sha256), Some(Sha256.ofText("a")))
    assertEquals(s.keyOf("s3://bucket/graph/a"), Some("graph/a"))
    assertEquals(s.keyOf("s3://other/graph/a"), None)
  }

  /** A stub S3 client: conditional puts answer 412 when the key exists; it stores the request's
    * SHA-256 checksum as S3 does; it pages listings at 1,000 keys. No network.
    */
  private final class StubS3 extends S3Client:
    val objects = mutable.TreeMap.empty[String, (Array[Byte], Map[String, String], Option[String])]
    var puts = 0
    var conflictsLeft = 0
    var listCalls = 0
    def serviceName(): String = "s3"
    def close(): Unit = ()
    override def putObject(r: PutObjectRequest, body: RequestBody): PutObjectResponse =
      puts += 1
      assertEquals(r.ifNoneMatch(), "*")
      if conflictsLeft > 0 then
        conflictsLeft -= 1
        throw AwsServiceException
          .builder()
          .statusCode(409)
          .awsErrorDetails(
            software.amazon.awssdk.awscore.exception.AwsErrorDetails
              .builder()
              .errorCode("ConditionalRequestConflict")
              .build()
          )
          .message("ConditionalRequestConflict")
          .build()
      if objects.contains(r.key()) then
        throw AwsServiceException.builder().statusCode(412).message("PreconditionFailed").build()
      val bytes = body.contentStreamProvider().newStream().readAllBytes()
      val expected = S3ObjectStore.base64Of(Sha256.ofBytes(bytes))
      assertEquals(
        r.checksumSHA256(),
        expected,
        "the adapter sends the SHA-256 checksum S3 verifies"
      )
      objects.update(r.key(), (bytes, r.metadata().asScala.toMap, Option(r.checksumSHA256())))
      PutObjectResponse.builder().build()
    var forbiddenPrefix: Option[String] = None
    var headCalls = 0
    override def headObject(r: HeadObjectRequest): HeadObjectResponse =
      headCalls += 1
      if forbiddenPrefix.exists(r.key().startsWith) then
        // What S3 answers for a missing key when ListBucket does not cover the key's prefix.
        throw S3Exception.builder().statusCode(403).message("Forbidden").build()
      objects.get(r.key()) match
        case None => throw NoSuchKeyException.builder().statusCode(404).message("nope").build()
        case Some((b, m, c)) =>
          val resp = HeadObjectResponse.builder().contentLength(b.length.toLong).metadata(m.asJava)
          if r.checksumModeAsString() == "ENABLED" then c.foreach(resp.checksumSHA256)
          resp.build()
    override def listObjectsV2(r: ListObjectsV2Request): ListObjectsV2Response =
      listCalls += 1
      val keys = objects.keysIterator.filter(_.startsWith(r.prefix())).toVector
      val start = Option(r.continuationToken()).map(_.toInt).getOrElse(0)
      val page = keys.slice(start, start + math.min(1000, r.maxKeys().intValue))
      val more = start + page.size < keys.size
      val b = ListObjectsV2Response
        .builder()
        .contents(page.map(k => S3Object.builder().key(k).build()).asJava)
        .isTruncated(more)
      if more then b.nextContinuationToken((start + page.size).toString)
      b.build()

  test("S3 adapter: conditional create, 412 resolved by the stored hash") {
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val stub = StubS3()
    val s = S3ObjectStore(stub, "bucket", RetryPolicy.Default)
    assertEquals(s.putImmutable("k", "a".getBytes(UTF_8), "text/plain"), Right(PutOutcome.Created))
    assertEquals(
      s.putImmutable("k", "a".getBytes(UTF_8), "text/plain"),
      Right(PutOutcome.Unchanged)
    )
    assert(
      s.putImmutable("k", "b".getBytes(UTF_8), "text/plain")
        .left
        .exists(_.isInstanceOf[StorageError.Conflict])
    )
    assertEquals(stub.objects("k")._1.toSeq, "a".getBytes(UTF_8).toSeq, "never overwritten")
    assertEquals(s.head("missing"), Right(None))
  }

  test(
    "S3 adapter: on 412 the S3-stored SHA-256 checksum decides, even without the user metadata"
  ) {
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val stub = StubS3()
    val s = S3ObjectStore(stub, "bucket", RetryPolicy.Default)
    s.putImmutable("k", "a".getBytes(UTF_8), "text/plain").orThrow
    val (b, _, c) = stub.objects("k")
    stub.objects.update("k", (b, Map.empty, c)) // metadata stripped, checksum kept
    assertEquals(
      s.putImmutable("k", "a".getBytes(UTF_8), "text/plain"),
      Right(PutOutcome.Unchanged)
    )
    assertEquals(s.head("k").orThrow.flatMap(_.sha256), Some(Sha256.ofText("a")))
    stub.objects.update("k", (b, Map.empty, None)) // written by another tool: nothing to compare
    s.putImmutable("k", "a".getBytes(UTF_8), "text/plain") match
      case Left(StorageError.Conflict(_, _, reason)) =>
        assert(reason.contains("no hash to compare"), reason)
      case other => fail(s"expected a conflict, got $other")
    assertEquals(
      S3ObjectStore.shaRefFromChecksum("abc-3"),
      None,
      "composite multipart checksums are not object hashes"
    )
  }

  test("S3 adapter: 403 on HeadObject is 'missing or forbidden', not absent, and not retried") {
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val stub = StubS3()
    stub.forbiddenPrefix = Some("other/")
    val s = S3ObjectStore(stub, "bucket", RetryPolicy.Default)
    assertEquals(
      s.head("other/text.txt"),
      Left(StorageError.MissingOrForbidden("s3", "other/text.txt"))
    )
    assertEquals(stub.headCalls, 1, "a 403 is answered once, without retries")
    assertEquals(s.head("mine/missing.txt"), Right(None), "404 stays a plain absence")
  }

  test("S3 adapter: 409 ConditionalRequestConflict is retried") {
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val stub = StubS3()
    stub.conflictsLeft = 2
    assertEquals(
      S3ObjectStore(stub, "bucket", RetryPolicy.Default)
        .putImmutable("k", "a".getBytes(UTF_8), "t"),
      Right(PutOutcome.Created)
    )
    assertEquals(stub.puts, 3)
  }

  test("S3 adapter: list follows continuation tokens past 1,000 keys and honours maxKeys") {
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val stub = StubS3()
    (0 until 2500).foreach(i =>
      stub.objects.update(f"p/$i%05d", (Array.emptyByteArray, Map.empty, None))
    )
    val s = S3ObjectStore(stub, "bucket", RetryPolicy.NoRetry)
    assertEquals(s.list("p/", 5000).orThrow.size, 2500)
    assertEquals(stub.listCalls, 3)
    assertEquals(s.list("p/", 1200).orThrow.size, 1200)
  }
