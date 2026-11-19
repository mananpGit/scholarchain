package scholarchain.storage.vectors

import scholarchain.core.ids.StableHash
import scholarchain.storage.ports.{MetadataFilter, VectorRecord}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.FixtureIds
import scholarchain.storage.testkit.Records.*
import scholarchain.storage.{StorageError, orThrow}
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.*

import scala.jdk.CollectionConverters.*

/** The SDK adapter's request mapping, chunking, and retry, against a stub client (no network). */
class S3VectorStoreSuite extends munit.FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  private final class Stub extends S3VectorsClient:
    var throttle = 0
    var notFound = false
    var putAttempts = 0
    var puts = Vector.empty[PutVectorsRequest]
    var gets = Vector.empty[GetVectorsRequest]
    var queries = Vector.empty[QueryVectorsRequest]
    def serviceName(): String = "s3vectors"
    def close(): Unit = ()
    override def putVectors(r: PutVectorsRequest): PutVectorsResponse =
      putAttempts += 1
      if notFound then
        throw AwsServiceException
          .builder()
          .statusCode(404)
          .message("NotFoundException: no such index")
          .build()
      if throttle > 0 then
        throttle -= 1
        throw AwsServiceException
          .builder()
          .statusCode(429)
          .message("TooManyRequestsException")
          .build()
      puts :+= r
      PutVectorsResponse.builder().build()
    override def getVectors(r: GetVectorsRequest): GetVectorsResponse =
      gets :+= r
      GetVectorsResponse.builder().vectors(java.util.List.of[GetOutputVector]()).build()
    var pages = 0
    override def queryVectors(r: QueryVectorsRequest): QueryVectorsResponse =
      queries :+= r
      if pages == 0 then
        QueryVectorsResponse.builder().vectors(java.util.List.of[QueryOutputVector]()).build()
      else
        val page = queries.size
        val n = if page < pages then 100 else 50
        val vs =
          (0 until n).map(i => QueryOutputVector.builder().key(s"k$page-$i").distance(0.1f).build())
        val b = QueryVectorsResponse.builder().vectors(vs.asJava)
        if page < pages then b.nextToken(s"t$page")
        b.build()
    override def getIndex(r: GetIndexRequest): GetIndexResponse =
      GetIndexResponse
        .builder()
        .index(
          Index
            .builder()
            .indexName(r.indexName())
            .dimension(1024)
            .distanceMetric("cosine")
            .dataType("float32")
            .indexMode("ENHANCED")
            .metadataConfiguration(
              MetadataConfiguration
                .builder()
                .nonFilterableMetadataKeys(VectorMetadataCodec.NonFilterableKeys.asJava)
                .build()
            )
            .build()
        )
        .build()

  private val text = "Alice profile"
  private val md = vectorMetadata(
    textSha = StableHash.textSha256(text),
    textUri = s"s3://$TextBucket/semantic-context/x.txt"
  )
  private val rec = VectorRecord(
    md.vectorKey("researcher-profile-v1").fold(e => throw AssertionError(e), identity),
    fakeVector(1),
    md
  )

  test("put maps key, float32 data and metadata; throttling is retried") {
    val stub = Stub()
    stub.throttle = 2
    val s = S3VectorStore(stub, "example-vectors", RetryPolicy.Default)
    s.put("researcher-profile-v1", Seq(rec)).orThrow
    val r = stub.puts.head
    assertEquals(r.vectorBucketName(), "example-vectors")
    val v = r.vectors().get(0)
    assertEquals(v.key(), rec.key.value)
    assertEquals(v.data().float32().size, 1024)
    assertEquals(v.metadata().asMap().get("textSha256").asString(), md.textSha256)
    assertEquals(v.metadata().asMap().get("windowStart").asNumber().intValue(), 2016)
  }

  test(
    "a 404 from S3 Vectors is NotFound (not a vector error), so writers stop instead of bisecting"
  ) {
    val stub = Stub()
    stub.notFound = true
    val s = S3VectorStore(stub, "example-vectors", RetryPolicy.Default)
    assert(s.put("missing-index", Seq(rec)).left.exists(_.isInstanceOf[StorageError.NotFound]))
    assertEquals(stub.putAttempts, 1, "404 is not retried")
    assert(!VectorBatchWriter.isVectorSpecific(StorageError.NotFound("s3vectors", "x")))
    assert(
      !VectorBatchWriter.isVectorSpecific(
        StorageError.ServiceFailure("p", "AccessDeniedException: 403")
      )
    )
    assert(
      VectorBatchWriter.isVectorSpecific(
        StorageError.ServiceFailure("p", "ValidationException: bad")
      )
    )
  }

  test("over 500 vectors in one call is refused; gets are chunked by 100") {
    val stub = Stub()
    val s = S3VectorStore(stub, "example-vectors", RetryPolicy.NoRetry)
    assert(s.put("i", Seq.fill(501)(rec)).left.exists(_.isInstanceOf[StorageError.Unsupported]))
    s.get("researcher-profile-v1", Seq.fill(250)(rec.key)).orThrow
    assertEquals(stub.gets.map(_.keys().size), Vector(100, 100, 50))
    assert(stub.gets.forall(_.returnMetadata()))
  }

  test("query renders the filter document and validates topK") {
    val stub = Stub()
    val s = S3VectorStore(stub, "example-vectors", RetryPolicy.NoRetry)
    s.query(
      "i",
      fakeVector(1),
      5,
      Some(
        MetadataFilter.And(
          Seq(
            MetadataFilter.Eq("researcherId", FixtureIds.res("alice").value),
            MetadataFilter.Gte("windowStart", 2016)
          )
        )
      )
    ).orThrow
    val f = stub.queries.head.filter().asMap()
    assertEquals(f.get("$and").asList().size, 2)
    assert(s.query("i", fakeVector(1), 0, None).isLeft)
    assert(s.query("i", fakeVector(1), 10001, None).isLeft)
  }

  test("query follows nextToken pages up to topK, and reports undecodable metadata per hit") {
    val stub = Stub()
    stub.pages = 3
    val hits = S3VectorStore(stub, "example-vectors", RetryPolicy.NoRetry)
      .query("i", fakeVector(1), 250, None)
      .orThrow
    assertEquals(hits.size, 250)
    assertEquals(stub.queries.map(r => Option(r.nextToken())), Vector(None, Some("t1"), Some("t2")))
    assert(hits.forall(_.metadata.isLeft), "hits without metadata are reported, not defaulted")
  }

  test("describe reads dimension, metric and non-filterable keys") {
    val d = S3VectorStore(Stub(), "example-vectors", RetryPolicy.NoRetry)
      .describe("researcher-profile-v1")
      .orThrow
      .get
    assertEquals((d.dimension, d.distanceMetric), (1024, "cosine"))
    assertEquals((d.dataType, d.indexMode), (Some("float32"), Some("ENHANCED")))
    assertEquals(d.nonFilterableKeys, VectorMetadataCodec.NonFilterableKeys.toSet)
  }
