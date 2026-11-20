package scholarchain.storage.vectors

import scholarchain.core.ids.VectorKey
import scholarchain.storage.StorageError
import scholarchain.storage.aws.DocumentJson
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{
  GetIndexRequest,
  GetVectorsRequest,
  ListVectorsRequest,
  PutInputVector,
  PutVectorsRequest,
  QueryVectorsRequest,
  ValidationException,
  VectorData
}

import scala.jdk.CollectionConverters.*

/** The result of a bounded vector count: `complete = false` means the page bound was reached and
  * `counted` is a lower bound.
  */
final case class VectorCount(index: String, counted: Long, pages: Int, complete: Boolean)

/** S3 Vectors request limits from
  * https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-limitations.html (checked
  * 2026-11-17).
  */
object VectorLimits:
  val MaxPutBatch: Int = 500
  val MaxGetBatch: Int = 100
  val MaxTopK: Int = 10000
  val MaxFilterConstraints: Int = 100
  val MaxRequestBytes: Long = 20L * 1024 * 1024

/** Rendering and checks of [[MetadataFilter]]. */
object MetadataFilters:
  def validate(f: MetadataFilter): Either[StorageError, Unit] =
    val unknown = f.keys -- VectorMetadataCodec.FilterableKeys.toSet
    if unknown.nonEmpty then
      Left(StorageError.Unsupported(s"not filterable: ${unknown.toList.sorted.mkString(", ")}"))
    else if f.constraintCount > VectorLimits.MaxFilterConstraints then
      Left(
        StorageError.Unsupported(
          s"${f.constraintCount} filter constraints (limit ${VectorLimits.MaxFilterConstraints})"
        )
      )
    else
      // Empty operands are refused at any depth.
      def empty(g: MetadataFilter): Option[String] = g match
        case MetadataFilter.In(k, vs) if vs.isEmpty => Some(s"$$in on $k needs a value")
        case MetadataFilter.And(fs) if fs.isEmpty => Some("$and needs a filter")
        case MetadataFilter.And(fs) => fs.view.flatMap(empty).headOption
        case _ => None
      empty(f).fold(Right(()))(m => Left(StorageError.Unsupported(m)))

  def toJson(f: MetadataFilter): ujson.Value = f match
    case MetadataFilter.Eq(k, v) => ujson.Obj(k -> ujson.Obj("$eq" -> v))
    case MetadataFilter.EqNum(k, v) => ujson.Obj(k -> ujson.Obj("$eq" -> v.toDouble))
    case MetadataFilter.In(k, vs) =>
      ujson.Obj(k -> ujson.Obj("$in" -> ujson.Arr.from(vs.map(ujson.Str(_)))))
    case MetadataFilter.Gte(k, v) => ujson.Obj(k -> ujson.Obj("$gte" -> v.toDouble))
    case MetadataFilter.Lte(k, v) => ujson.Obj(k -> ujson.Obj("$lte" -> v.toDouble))
    case MetadataFilter.Exists(k, b) => ujson.Obj(k -> ujson.Obj("$exists" -> b))
    case MetadataFilter.And(fs) => ujson.Obj("$and" -> ujson.Arr.from(fs.map(toJson)))

  /** Evaluation used by the in-memory fake (`$eq` on a list matches any element, as in S3 Vectors).
    * A key the vector does not have matches no `$eq`, `$in`, `$gte` or `$lte`; `$exists` tests
    * presence only (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-metadata-filtering.html:
    * "The `$exists` filter matches vectors that have a "genre" metadata key, regardless of the
    * value").
    */
  def matches(f: MetadataFilter, md: ujson.Obj): Boolean =
    def values(k: String): Seq[ujson.Value] = md.value.get(k) match
      case Some(ujson.Arr(xs)) => xs.toSeq
      case Some(v) => Seq(v)
      case None => Nil
    f match
      case MetadataFilter.Eq(k, v) => values(k).contains(ujson.Str(v))
      case MetadataFilter.EqNum(k, v) => values(k).exists(_.numOpt.contains(v.toDouble))
      case MetadataFilter.In(k, vs) => values(k).exists(x => vs.exists(s => x == ujson.Str(s)))
      case MetadataFilter.Gte(k, v) => values(k).exists(_.numOpt.exists(_ >= v.toDouble))
      case MetadataFilter.Lte(k, v) => values(k).exists(_.numOpt.exists(_ <= v.toDouble))
      case MetadataFilter.Exists(k, b) => md.value.contains(k) == b
      case MetadataFilter.And(fs) => fs.forall(matches(_, md))

/** [[VectorStore]] on Amazon S3 Vectors. The vector bucket name comes from configuration. */
final class S3VectorStore(client: S3VectorsClient, vectorBucket: String, retry: RetryPolicy)(using
    Sleeper,
    JitterSource
) extends VectorStore:

  private def data(v: Array[Float]): VectorData =
    VectorData.builder().float32(v.toSeq.map(java.lang.Float.valueOf).asJava).build()

  /** One retried call. HTTP 404 (`NotFoundException`: no such vector bucket or index) becomes
    * [[StorageError.NotFound]], so writers stop at once instead of treating it as a bad vector.
    * 401/403 stay a non-retryable `ServiceFailure` whose message names the exception
    * (`AccessDeniedException`), which writers also treat as systemic.
    *
    * HTTP 400 `ValidationException` becomes a non-retryable `ServiceFailure` whose message starts
    * with `ValidationException` (so `VectorBatchWriter.isVectorSpecific` still bisects it) and
    * also lists the exception's `fieldList` (path and message per failed field), bounded by
    * [[S3VectorStore.validationMessage]]. A 400 is never retried by the shared classifier either,
    * so this changes only the message.
    */
  private def call[A](operation: String, index: String)(f: => A): Either[StorageError, A] =
    retry
      .run(operation) {
        try Right(f)
        catch
          case e: AwsServiceException if e.statusCode == 404 =>
            Left(StorageError.NotFound("s3vectors", s"$vectorBucket/$index"))
          case e: ValidationException =>
            Left(StorageError.ServiceFailure(operation, S3VectorStore.validationMessage(e)))
      }
      .flatten

  /** Counts the vectors of `index` by paging `ListVectors` with keys only (`returnData` and
    * `returnMetadata` false, `maxResults` 1000, the documented maximum; a page may hold fewer when
    * it reaches 1 MB). Read-only, and O(n / 1000) list calls, each retried by the shared policy.
    * Stops after `maxPages` pages and reports `complete = false` rather than reading on: an
    * unbounded scan is not offered.
    * (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_ListVectors.html)
    */
  def countVectors(
      index: String,
      maxPages: Int = S3VectorStore.DefaultCountPages
  ): Either[StorageError, VectorCount] =
    if maxPages < 1 || maxPages > S3VectorStore.MaxCountPages then
      Left(StorageError.Unsupported(s"maxPages must be in [1, ${S3VectorStore.MaxCountPages}]"))
    else
      @scala.annotation.tailrec
      def loop(
          token: Option[String],
          counted: Long,
          pages: Int
      ): Either[StorageError, VectorCount] =
        val b = ListVectorsRequest
          .builder()
          .vectorBucketName(vectorBucket)
          .indexName(index)
          .maxResults(S3VectorStore.ListPageSize)
          .returnData(false)
          .returnMetadata(false)
        token.foreach(t => b.nextToken(t))
        call(s"s3vectors:ListVectors $index", index)(client.listVectors(b.build())) match
          case Left(e) => Left(e)
          case Right(r) =>
            val n = counted + r.vectors().size
            val next = Option(r.nextToken()).filter(_.nonEmpty)
            if next.isEmpty then Right(VectorCount(index, n, pages + 1, complete = true))
            else if pages + 1 >= maxPages then
              Right(VectorCount(index, n, pages + 1, complete = false))
            else loop(next, n, pages + 1)
      loop(None, 0L, 0)

  def put(index: String, vectors: Seq[VectorRecord]): Either[StorageError, Unit] =
    if vectors.isEmpty then Right(())
    else if vectors.size > VectorLimits.MaxPutBatch then
      Left(
        StorageError.Unsupported(
          s"${vectors.size} vectors in one PutVectors call (limit ${VectorLimits.MaxPutBatch})"
        )
      )
    else
      val inputs = vectors.map { r =>
        PutInputVector
          .builder()
          .key(r.key.value)
          .data(data(r.data))
          .metadata(DocumentJson.fromJson(VectorMetadataCodec.encode(r.metadata)))
          .build()
      }
      val request = PutVectorsRequest
        .builder()
        .vectorBucketName(vectorBucket)
        .indexName(index)
        .vectors(inputs.asJava)
        .build()
      call(s"s3vectors:PutVectors $index", index)(client.putVectors(request)).map(_ => ())

  def get(index: String, keys: Seq[VectorKey]): Either[StorageError, Seq[StoredVector]] =
    keys
      .grouped(VectorLimits.MaxGetBatch)
      .foldLeft[Either[StorageError, Vector[StoredVector]]](Right(Vector.empty)) { (acc, chunk) =>
        acc.flatMap { got =>
          val request = GetVectorsRequest
            .builder()
            .vectorBucketName(vectorBucket)
            .indexName(index)
            .keys(chunk.map(_.value).asJava)
            .returnMetadata(true)
            .returnData(false)
            .build()
          // The request asks for metadata, so an entry that comes back without it (key-only)
          // holds no metadata to compare: it is left out, exactly like an omitted key (see the
          // `VectorStore.get` contract).
          call(s"s3vectors:GetVectors $index", index)(client.getVectors(request)).map { r =>
            got ++ r
              .vectors()
              .asScala
              .filter(_.metadata() != null)
              .map(v =>
                StoredVector(v.key(), VectorMetadataCodec.decode(DocumentJson.toJson(v.metadata())))
              )
          }
        }
      }

  def query(
      index: String,
      vector: Array[Float],
      topK: Int,
      filter: Option[MetadataFilter]
  ): Either[StorageError, Seq[VectorHit]] =
    if topK < 1 || topK > VectorLimits.MaxTopK then
      Left(StorageError.Unsupported(s"topK must be in [1, ${VectorLimits.MaxTopK}]"))
    else
      filter.map(MetadataFilters.validate).getOrElse(Right(())).flatMap { _ =>
        val b = QueryVectorsRequest
          .builder()
          .vectorBucketName(vectorBucket)
          .indexName(index)
          .queryVector(data(vector))
          .topK(topK)
          .returnMetadata(true)
          .returnDistance(true)
        filter.foreach(f => b.filter(DocumentJson.fromJson(MetadataFilters.toJson(f))))
        // Results come in pages of at most 100; follow nextToken with the same parameters, at most
        // ceil(topK / 100) + 1 pages.
        val maxPages = topK / 100 + 2
        @scala.annotation.tailrec
        def loop(token: Option[String], acc: Vector[VectorHit], page: Int)
            : Either[StorageError, Seq[VectorHit]] =
          token.foreach(t => b.nextToken(t))
          call(s"s3vectors:QueryVectors $index", index)(client.queryVectors(b.build())) match
            case Left(e) => Left(e)
            case Right(r) =>
              val hits = acc ++ r.vectors().asScala.map { v =>
                VectorHit(
                  v.key(),
                  Option(v.distance()).map(_.doubleValue),
                  VectorMetadataCodec.decode(DocumentJson.toJson(v.metadata()))
                )
              }
              val next = Option(r.nextToken()).filter(_.nonEmpty)
              if next.isEmpty || hits.size >= topK || page >= maxPages then Right(hits.take(topK))
              else loop(next, hits, page + 1)
        loop(None, Vector.empty, 1)
      }

  def describe(index: String): Either[StorageError, Option[IndexDescription]] =
    retry.run(s"s3vectors:GetIndex $index") {
      try
        val i = client
          .getIndex(
            GetIndexRequest.builder().vectorBucketName(vectorBucket).indexName(index).build()
          )
          .index()
        val nonFilterable =
          Option(i.metadataConfiguration())
            .map(_.nonFilterableMetadataKeys().asScala.toSet)
            .getOrElse(Set.empty)
        Some(
          IndexDescription(
            i.indexName(),
            i.dimension().intValue,
            i.distanceMetricAsString(),
            nonFilterable,
            Option(i.dataTypeAsString()),
            Option(i.indexModeAsString())
          )
        )
      catch case e: AwsServiceException if e.statusCode == 404 => None
    }

object S3VectorStore:
  /** Upper bound on the length of an S3 Vectors error message carried in a [[StorageError]]. */
  val MaxErrorChars: Int = 2000

  /** `ListVectors` page size for counting: the documented maximum `maxResults`. */
  val ListPageSize: Int = 1000

  /** Default page bound of [[S3VectorStore.countVectors]]: up to 100,000 vectors at 1,000 per page. */
  val DefaultCountPages: Int = 100

  /** Hard page bound of a count (about 1,000,000 vectors). */
  val MaxCountPages: Int = 1000

  /** At most this many `fieldList` entries are listed; the rest are counted. */
  val MaxFields: Int = 10

  private val MaxPathChars = 200
  private val MaxFieldMessageChars = 300

  private def clip(s: String, n: Int): String =
    val one = Option(s).getOrElse("").replaceAll("\\s+", " ")
    if one.length <= n then one else one.take(n) + "..."

  /** `ValidationException: <message>; fieldList (<n>[, first 10]): <path>: <message> | ...`, at
    * most [[MaxErrorChars]] characters (the count comes first so truncation never hides it). It
    * holds only what the service returned about the request (field paths and reasons), never
    * credentials or request signing data.
    */
  def validationMessage(e: ValidationException): String =
    val base = s"ValidationException: ${clip(e.getMessage, 1000)}"
    val fields = if e.hasFieldList then e.fieldList().asScala.toSeq else Nil
    val listed = fields
      .take(MaxFields)
      .map(f => s"${clip(f.path(), MaxPathChars)}: ${clip(f.message(), MaxFieldMessageChars)}")
    val count =
      if fields.size > MaxFields then s"${fields.size}, first $MaxFields" else s"${fields.size}"
    val full =
      if fields.isEmpty then base
      else s"$base; fieldList ($count): ${listed.mkString(" | ")}"
    if full.length <= MaxErrorChars then full
    else full.take(MaxErrorChars - 3) + "..."
