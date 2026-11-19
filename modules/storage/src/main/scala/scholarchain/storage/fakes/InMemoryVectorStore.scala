package scholarchain.storage.fakes

import scholarchain.core.ids.VectorKey
import scholarchain.storage.StorageError
import scholarchain.storage.ports.*
import scholarchain.storage.retry.TransientStoreFailure
import scholarchain.storage.vectors.{
  MetadataFilters,
  S3VectorStore,
  S3VectorsRules,
  VectorLimits,
  VectorMetadataCodec
}
import software.amazon.awssdk.services.s3vectors.model.{
  ValidationException,
  ValidationExceptionField
}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** In-memory [[VectorStore]] with the S3 Vectors batch limits, filter semantics, and cosine
  * distance. `throttleNextPuts` makes the next N `put` calls throw a transient failure, to exercise
  * the shared retry policy. Indexes must be declared with [[declare]] (Terraform's role).
  *
  * `get` answers only keys that exist: a requested key with no vector is left out of the result,
  * never returned with empty or default metadata. The GetVectors reference
  * (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_GetVectors.html) does not
  * say how the service answers such a key; the only other shape its response model allows is a
  * bare key with no metadata. The adapter drops such a key-only entry and treats the key as absent
  * (new), exactly like an omitted key, never as stored or malformed metadata (see the
  * `VectorStore.get` contract and STORAGE-DESIGN.md section 6). `StoredVector.metadata` is a `Left`
  * only when metadata is present but malformed. `S3VectorsWireSuite` runs the writer through the
  * real SDK under both shapes.
  *
  * `rejectKeys` reproduces a request-level `ValidationException`: one listed key refuses the whole
  * request, as PutVectors does, so the writer has to bisect.
  *
  * `put` applies the documented and confirmed record rules of [[S3VectorsRules]] to the metadata
  * document it would store (the codec's output) and the vector data: an empty array in metadata
  * (exactly the service's message, `Invalid record for key <k>: Empty arrays are not allowed in
  * metadata`, fieldList path `vectors[<i>].metadata`), more than 50 keys, filterable metadata over
  * 2 KB (by the over-estimating compact-JSON count, so the fake is at least as strict as the
  * service), total metadata over the index mode's limit, NaN or infinite data, a zero vector on a
  * cosine index, and a key outside 1 to 1,024 characters. Any violation refuses the whole request
  * with a non-retryable `ServiceFailure` formatted by [[S3VectorStore.validationMessage]], as the
  * adapter reports the service's `ValidationException`. Only the empty-array message is the
  * service's wording; the others are this fake's. Undocumented shapes (null, nested objects,
  * empty strings) are not refused here; the writer avoids them.
  */
final class InMemoryVectorStore extends VectorStore:
  private val indexes = mutable.Map
    .empty[String, (IndexDescription, mutable.TreeMap[String, (Array[Float], ujson.Obj)])]
  var throttleNextPuts: Int = 0
  var putCalls: Int = 0

  /** Fault injection: a put containing any of these keys is refused as a whole with a
    * non-retryable validation error (as S3 Vectors refuses a request with one bad vector).
    */
  var rejectKeys: Set[String] = Set.empty

  /** Fault injection: every put from this call number (1-based) on throws a transient failure. */
  var failPutsFrom: Int = Int.MaxValue

  /** Fault injection: every put is refused with this error (for example access denied). */
  var failAllPutsWith: Option[StorageError] = None

  /** Declares an index as Terraform would create it. Refuses a configuration CreateIndex refuses
    * (more than 10 non-filterable keys, or a key name outside 1 to 63 characters).
    */
  def declare(d: IndexDescription): Unit = synchronized {
    val bad = S3VectorsRules.indexViolations(d.nonFilterableKeys)
    require(bad.isEmpty, s"index ${d.name}: ${bad.mkString("; ")}")
    indexes.getOrElseUpdate(d.name, (d, mutable.TreeMap.empty))
  }

  private def index(name: String) =
    indexes.get(name).toRight(StorageError.NotFound("s3vectors", s"index $name"))

  def put(name: String, vectors: Seq[VectorRecord]): Either[StorageError, Unit] = synchronized {
    putCalls += 1
    if throttleNextPuts > 0 then
      throttleNextPuts -= 1
      throw TransientStoreFailure("simulated TooManyRequestsException")
    if putCalls >= failPutsFrom then
      throw TransientStoreFailure("simulated TooManyRequestsException")
    if failAllPutsWith.isDefined then Left(failAllPutsWith.get)
    else if vectors.exists(v => rejectKeys(v.key.value)) then
      Left(
        StorageError
          .ServiceFailure("s3vectors:PutVectors", "ValidationException: simulated invalid vector")
      )
    else if vectors.size > VectorLimits.MaxPutBatch then
      Left(StorageError.Unsupported("over 500 vectors"))
    else
      index(name).flatMap { (d, data) =>
        vectors.find(_.data.length != d.dimension) match
          case Some(v) =>
            Left(
              StorageError.InvalidRecord(
                "vector",
                List(s"${v.key.value}: dimension ${v.data.length}")
              )
            )
          case None =>
            val docs = vectors.map(v => VectorMetadataCodec.encode(v.metadata))
            val violations = vectors.zip(docs).zipWithIndex.flatMap { case ((v, md), i) =>
              S3VectorsRules.vectorViolations(
                i,
                v.key.value,
                v.data,
                Some(md),
                d.distanceMetric,
                d.nonFilterableKeys,
                d.indexMode
              )
            }
            if violations.nonEmpty then
              Left(
                StorageError.ServiceFailure(
                  "s3vectors:PutVectors",
                  InMemoryVectorStore.validationFailure(violations)
                )
              )
            else
              vectors.zip(docs).foreach((v, md) => data.update(v.key.value, (v.data.clone(), md)))
              Right(())
      }
  }

  /** Writes raw metadata under a key, bypassing the codec (to test malformed stored metadata). */
  def putRaw(name: String, key: String, data: Array[Float], metadata: ujson.Obj): Unit =
    synchronized {
      indexes(name)._2.update(key, (data, metadata))
    }

  def get(name: String, keys: Seq[VectorKey]): Either[StorageError, Seq[StoredVector]] =
    synchronized {
      index(name).map { (_, data) =>
        keys.flatMap(k =>
          data.get(k.value).map((_, md) => StoredVector(k.value, VectorMetadataCodec.decode(md)))
        )
      }
    }

  def query(
      name: String,
      vector: Array[Float],
      topK: Int,
      filter: Option[MetadataFilter]
  ): Either[StorageError, Seq[VectorHit]] =
    synchronized {
      for
        _ <- filter.map(MetadataFilters.validate).getOrElse(Right(()))
        idx <- index(name)
      yield
        val (_, data) = idx
        data.toSeq
          .filter((_, v) => filter.forall(MetadataFilters.matches(_, v._2)))
          .map((k, v) => (k, InMemoryVectorStore.cosineDistance(vector, v._1), v._2))
          .sortBy((k, d, _) => (d, k))
          .take(topK)
          .map((k, d, md) => VectorHit(k, Some(d), VectorMetadataCodec.decode(md)))
    }

  def describe(name: String): Either[StorageError, Option[IndexDescription]] = synchronized {
    Right(indexes.get(name).map(_._1))
  }

  def count(name: String): Int = synchronized(indexes.get(name).map(_._2.size).getOrElse(0))

object InMemoryVectorStore:

  /** The text the adapter would carry for a service `ValidationException` with these fields: the
    * first violation's message as the exception message, every violation in the `fieldList`.
    */
  def validationFailure(violations: Seq[S3VectorsRules.Violation]): String =
    val e = ValidationException
      .builder()
      .message(violations.head.message)
      .fieldList(
        violations
          .map(v => ValidationExceptionField.builder().path(v.path).message(v.message).build())
          .asJava
      )
      .build()
    S3VectorStore.validationMessage(e)

  def cosineDistance(a: Array[Float], b: Array[Float]): Double =
    var dot = 0.0; var na = 0.0; var nb = 0.0
    var i = 0
    while i < math.min(a.length, b.length) do
      dot += a(i) * b(i); na += a(i) * a(i); nb += b(i) * b(i); i += 1
    if na == 0.0 || nb == 0.0 then 1.0 else 1.0 - dot / math.sqrt(na * nb)
