package scholarchain.storage.vectors

import scholarchain.core.config.DistanceMetric
import scholarchain.core.ids.{ResearcherId, SourceKey, StableIds}
import scholarchain.core.model.{SourceType, VectorDocumentType, VectorMetadata}
import scholarchain.core.wire.SchemaVersions
import scholarchain.storage.fakes.InMemoryObjectStore
import scholarchain.storage.orThrow
import scholarchain.storage.retry.{JitterSource, MonotonicClock, RateLimiter, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.CannedS3VectorsHttp
import scholarchain.storage.testkit.CannedS3VectorsHttp.MissingKeys
import scholarchain.storage.testkit.Records.*
import scholarchain.storage.aws.DocumentJson
import software.amazon.awssdk.services.s3vectors.model.{
  GetVectorsRequest,
  PutInputVector,
  PutVectorsRequest,
  ValidationException,
  VectorData
}

import scala.jdk.CollectionConverters.*

/** The vector writer and adapter on top of the real SDK client (request marshalling, response
  * unmarshalling, and error mapping), with an in-process endpoint ([[CannedS3VectorsHttp]]).
  *
  * The documents are built exactly like the bounded AWS integration suite's S3 Vectors test (empty
  * topic and institution lists, no community, text under a non-`semantic-context` prefix), so this
  * suite reproduces that test without AWS.
  */
class S3VectorsWireSuite extends munit.FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  private val Index = "researcher-profile-v1"
  private val Dim = 1024
  private val Prefix = "logs/storage-it/it-0000abcd"

  private def itDocs(o: InMemoryObjectStore, tag: String = "it-0000abcd"): Seq[VectorDocument] =
    (1 to 3).map { i =>
      val (uri, sha) =
        VectorBatchWriter.storeText(o, s"$Prefix/profile-$i.txt", s"$tag profile $i").orThrow
      val r = StableIds.researcherId(
        SourceKey
          .of(SourceType.Dblp, s"homepages/$tag-$i")
          .fold(e => throw AssertionError(e), identity)
      )
      val md = VectorMetadata(
        SchemaVersions.VectorMetadata.current,
        VectorDocumentType.ResearcherProfile,
        r.value,
        0,
        Some(r),
        2016,
        2020,
        "storage-it",
        Nil,
        Nil,
        None,
        "fake-deterministic",
        sha,
        runId,
        uri
      )
      val rnd = java.util.Random(i.toLong)
      VectorDocument(md, Array.fill(Dim)(rnd.nextFloat() - 0.5f))
    }

  private def writer(
      http: CannedS3VectorsHttp,
      o: InMemoryObjectStore,
      metric: DistanceMetric = DistanceMetric.Cosine
  ) =
    VectorBatchWriter(
      S3VectorStore(http.client(), "example-vectors", RetryPolicy.Default),
      o,
      Prefix,
      indexSpec(Index, Dim, metric),
      RetryPolicy.Default,
      RateLimiter(1e6, MonotonicClock.system, summon[Sleeper])
    )

  test("SDK: GetVectors for keys that do not exist (omitted, or key-only) never yields metadata") {
    val http = CannedS3VectorsHttp()
    val client = http.client()
    def get(keys: String*) = client.getVectors(
      GetVectorsRequest
        .builder()
        .vectorBucketName("example-vectors")
        .indexName(Index)
        .keys(keys*)
        .returnMetadata(true)
        .build()
    )
    assertEquals(get("absent").vectors().size, 0)
    http.missingKeys = MissingKeys.KeyOnly
    val only = get("absent").vectors().get(0)
    assertEquals(only.key(), "absent")
    assertEquals(only.metadata(), null, "an absent JSON member is null in the SDK model")
    assertEquals(only.data(), null)
    val read = S3VectorStore(client, "example-vectors", RetryPolicy.NoRetry)
      .get(
        Index,
        itDocs(InMemoryObjectStore(TextBucket)).map(_.metadata.vectorKey(Index).toOption.get)
      )
      .orThrow
    assert(
      read.forall(_.metadata.isLeft),
      "a key-only answer is never mistaken for stored metadata"
    )
    assert(read.isEmpty, s"a key-only answer is read as an absent key, not a malformed one: $read")
  }

  test(
    "integration-suite documents: first write lands 3, replay skips 3 (real SDK, either answer)"
  ) {
    MissingKeys.values.toSeq
      .foreach { mode =>
        val http = CannedS3VectorsHttp()
        http.missingKeys = mode
        val o = InMemoryObjectStore(TextBucket)
        val docs = itDocs(o)
        val first = writer(http, o).write(docs)
        assertEquals((first.failure, first.written, first.rejected), (None, 3, Nil), s"mode $mode")
        // Fresh keys are new writes: the report never claims they overwrote malformed vectors.
        assertEquals(
          (first.replaced, first.metadataUpdated, first.skippedUnchanged, first.writtenKeys.size),
          (Nil, Nil, 0, 3),
          s"mode $mode"
        )
        assertEquals(http.stored.size, 3)
        // Empty ID lists are omitted, never sent as `[]`: S3 Vectors refused the integration run's
        // request with "Empty arrays are not allowed in metadata" (and so does this endpoint).
        val sent = http.calls.filter(_._1 == "/PutVectors").last._2("vectors").arr.head("metadata")
        assert(!sent.obj.contains("topicIds"), sent.toString)
        assert(!sent.obj.contains("institutionIds"), sent.toString)
        val again = writer(http, o).write(docs)
        assertEquals(
          (again.failure, again.skippedUnchanged, again.written),
          (None, 3, 0),
          s"mode $mode"
        )
      }
  }

  test(
    "a store that refuses every vector of a small write with ValidationException is a failure, not a silent zero"
  ) {
    // Reproduces the integration symptom `(failure=None, written=0)`: 3 vectors, each refused with
    // HTTP 400 ValidationException, are bisected below MinSystemicSplit and used to come back as
    // three rejections with no failure.
    val http = CannedS3VectorsHttp()
    http.refusePutsWith = Some("ValidationException" -> "simulated: invalid metadata")
    val o = InMemoryObjectStore(TextBucket)
    val r = writer(http, o).write(itDocs(o))
    assertEquals(r.written, 0)
    assertEquals(r.rejected.size, 3)
    assert(
      r.rejected.forall(_.reasons.exists(_.contains("ValidationException: simulated"))),
      r.rejected.toString
    )
    assert(r.failure.isDefined, s"every vector refused, none accepted, but failure is None: $r")
    assert(
      r.failure.exists(_.toString.contains("ValidationException: simulated")),
      r.failure.toString
    )
    assert(!r.complete)
    assertEquals(r.notAttempted, Nil, "every vector was attempted")
    assert(http.putCalls <= 5, s"bounded: ${http.putCalls}")
  }

  test("a ValidationException's fieldList (path and message) reaches the writer's failure text") {
    val http = CannedS3VectorsHttp()
    http.refusePutsWith = Some("ValidationException" -> "simulated: invalid request")
    http.refuseFieldList =
      Seq("vectors[0].metadata.topicIds" -> "simulated: list must not be empty")
    val o = InMemoryObjectStore(TextBucket)
    val r = writer(http, o).write(itDocs(o))
    assertEquals(r.written, 0)
    val failure = r.failure.map(_.describe).getOrElse("")
    assert(failure.contains("vectors[0].metadata.topicIds"), failure)
    assert(failure.contains("simulated: list must not be empty"), failure)
    assert(
      r.rejected.forall(_.reasons.exists(_.contains("vectors[0].metadata.topicIds"))),
      r.rejected.toString
    )
    // Still classified as vector-specific (bisected), so the prefix is kept.
    assert(
      r.rejected.forall(_.reasons.exists(_.contains("ServiceFailure(s3vectors:PutVectors"))),
      r.rejected.toString
    )
  }

  private def records(docs: Seq[VectorDocument]) =
    docs.map(d =>
      scholarchain.storage.ports.VectorRecord(
        d.metadata.vectorKey(Index).toOption.get,
        d.embedding,
        d.metadata
      )
    )

  test("SDK: the endpoint refuses an empty metadata array exactly as S3 Vectors did (400)") {
    val http = CannedS3VectorsHttp()
    val o = InMemoryObjectStore(TextBucket)
    val docs = itDocs(o)
    val keys = docs.map(_.metadata.vectorKey(Index).toOption.get.value)
    def input(d: VectorDocument, k: String, md: ujson.Obj) =
      PutInputVector
        .builder()
        .key(k)
        .data(
          VectorData
            .builder()
            .float32(d.embedding.toSeq.map(java.lang.Float.valueOf).asJava)
            .build()
        )
        .metadata(DocumentJson.fromJson(md))
        .build()
    // An endpoint test: the request is built by hand, independent of the codec under test.
    val good = VectorMetadataCodec.omitEmptyLists(VectorMetadataCodec.encode(docs(0).metadata))
    val bad = ujson.copy(good).obj
    bad("topicIds") = ujson.Arr()
    val e = intercept[ValidationException](
      http
        .client()
        .putVectors(
          PutVectorsRequest
            .builder()
            .vectorBucketName("example-vectors")
            .indexName(Index)
            .vectors(input(docs(0), keys(0), good), input(docs(1), keys(1), bad))
            .build()
        )
    )
    assertEquals(e.statusCode, 400)
    assert(
      e.getMessage.startsWith(
        s"Invalid record for key ${keys(1)}: Empty arrays are not allowed in metadata"
      ),
      e.getMessage
    )
    val fields = e.fieldList().asScala.toSeq
    assertEquals(fields.map(_.path()), Seq("vectors[1].metadata"))
    assert(fields.head.message().contains("Empty arrays are not allowed in metadata"))
    assertEquals(http.stored.size, 0, "the whole request is refused")
  }

  test("SDK: the adapter sends no-topic documents without the list keys and reads them back") {
    // Fails without the codec fix: the request then carries `[]` and the endpoint answers 400.
    val http = CannedS3VectorsHttp()
    val o = InMemoryObjectStore(TextBucket)
    val docs = itDocs(o)
    val store = S3VectorStore(http.client(), "example-vectors", RetryPolicy.NoRetry)
    assertEquals(store.put(Index, records(docs)), Right(()))
    http.stored.values.foreach { v =>
      val md = v("metadata").obj
      assert(!md.contains("topicIds") && !md.contains("institutionIds"), md.toString)
      assert(!md.values.exists(_ == ujson.Arr()), md.toString)
    }
    val back = store.get(Index, records(docs).map(_.key)).orThrow
    assertEquals(back.map(_.metadata), docs.map(d => Right(d.metadata)))
  }

  test("SDK: NaN and zero vectors reach the endpoint and are refused with the data path") {
    val http = CannedS3VectorsHttp()
    val o = InMemoryObjectStore(TextBucket)
    val docs = itDocs(o)
    val store = S3VectorStore(http.client(), "example-vectors", RetryPolicy.NoRetry)
    Seq(Array.fill(Dim)(0f), docs.head.embedding.updated(7, Float.NaN)).foreach { data =>
      store.put(Index, records(Seq(docs.head.copy(embedding = data)))) match
        case Left(scholarchain.storage.StorageError.ServiceFailure(_, m)) =>
          assert(m.startsWith("ValidationException: Invalid record for key"), m)
          assert(m.contains("vectors[0].data"), m)
        case other => fail(s"expected a ValidationException, got $other")
    }
    // The writer rejects both before sending.
    val r = writer(http, o).write(
      Seq(
        docs(0).copy(embedding = Array.fill(Dim)(0f)),
        docs(1).copy(embedding = docs(1).embedding.updated(0, Float.NaN))
      )
    )
    assertEquals((r.written, r.rejected.size, r.putCalls), (0, 2, 0))
  }

  test(
    "SDK: the zero-vector rule follows the index spec's metric (euclidean accepts, cosine rejects)"
  ) {
    val o = InMemoryObjectStore(TextBucket)
    val docs = itDocs(o)
    val zero = docs.head.copy(embedding = Array.fill(Dim)(0f))
    // Euclidean index: the endpoint accepts a zero vector, so the writer must send it.
    val euclid = CannedS3VectorsHttp()
    euclid.distanceMetric = DistanceMetric.Euclidean.wire
    val e = writer(euclid, o, DistanceMetric.Euclidean).write(Seq(zero))
    assertEquals(
      (e.failure, e.written, e.rejected.size, e.putCalls),
      (None, 1, 0, 1),
      e.toString
    )
    assertEquals(euclid.stored.size, 1)
    // Cosine index: the writer rejects it before sending.
    val cos = CannedS3VectorsHttp()
    val c = writer(cos, o, DistanceMetric.Cosine).write(Seq(zero))
    assertEquals((c.failure, c.written, c.rejected.size, c.putCalls), (None, 0, 1, 0), c.toString)
    assert(c.rejected.head.reasons.exists(_.contains("zero vector")), c.toString)
    assertEquals(cos.stored.size, 0)
  }

  test("the adapter's ValidationException message keeps its prefix, lists fields, and is bounded") {
    val http = CannedS3VectorsHttp()
    http.refusePutsWith = Some("ValidationException" -> "simulated")
    http.refuseFieldList = (1 to 200).map(i => s"vectors[$i].metadata.${"k" * 500}" -> ("m" * 2000))
    val o = InMemoryObjectStore(TextBucket)
    val docs = itDocs(o)
    val store = S3VectorStore(http.client(), "example-vectors", RetryPolicy.Default)
    val recs = docs.map(d =>
      scholarchain.storage.ports.VectorRecord(
        d.metadata.vectorKey(Index).toOption.get,
        d.embedding,
        d.metadata
      )
    )
    store.put(Index, recs) match
      case Left(e @ scholarchain.storage.StorageError.ServiceFailure(op, m)) =>
        assertEquals(op, s"s3vectors:PutVectors $Index")
        assert(m.startsWith("ValidationException"), m)
        assert(VectorBatchWriter.isVectorSpecific(e))
        assert(m.contains("vectors[1].metadata.k"), m)
        assert(m.contains("fieldList (200, first 10)"), m)
        assert(!m.contains("vectors[11]"), "at most MaxFields entries are listed")
        assert(m.length <= S3VectorStore.MaxErrorChars, m.length.toString)
        assertEquals(http.putCalls, 1, "a 400 is not retried")
      case other => fail(s"expected a ServiceFailure, got $other")
  }
