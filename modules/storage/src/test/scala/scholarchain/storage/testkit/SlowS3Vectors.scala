package scholarchain.storage.testkit

import scholarchain.storage.retry.{MonotonicClock, Sleeper}
import software.amazon.awssdk.awscore.AwsRequest
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.ApiCallTimeoutException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  HeadObjectRequest,
  HeadObjectResponse,
  ListObjectsV2Request,
  ListObjectsV2Response,
  PutObjectRequest,
  PutObjectResponse,
  S3Exception,
  S3Object
}
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{
  GetOutputVector,
  GetVectorsRequest,
  GetVectorsResponse,
  QueryOutputVector,
  QueryVectorsRequest,
  QueryVectorsResponse
}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** A virtual clock shared by the slow stubs, in the style of [[SlowDynamoDb]]: each call advances
  * the clock by `delay`. With `honourOverride`, a call whose request-level `apiCallTimeout` is
  * shorter than `delay` advances the clock by that timeout only and throws
  * `ApiCallTimeoutException`, as the SDK does; without it the override is ignored (the worst case
  * of SDK cancel latency). The start time and override of every call are recorded.
  */
final class SlowCalls(delay: FiniteDuration, honourOverride: Boolean):
  private var now = 0L
  val clock: MonotonicClock = () => now
  val sleeper: Sleeper = d => now += d.toNanos
  def elapsed: FiniteDuration = now.nanos

  /** (operation, start on the virtual clock, request-level apiCallTimeout if any). */
  var started: Vector[(String, FiniteDuration, Option[FiniteDuration])] = Vector.empty
  def calls(op: String): Int = started.count(_._1 == op)

  private def timeoutOf(r: AwsRequest): Option[FiniteDuration] =
    val o = r.overrideConfiguration()
    if o.isPresent && o.get.apiCallTimeout().isPresent then
      Some(o.get.apiCallTimeout().get.toMillis.millis)
    else None

  def slow[A](op: String, r: AwsRequest)(answer: => A): A =
    val t = timeoutOf(r)
    started :+= ((op, elapsed, t))
    t match
      case Some(limit) if honourOverride && limit < delay =>
        now += limit.toNanos
        throw ApiCallTimeoutException.create(limit.toMillis)
      case _ =>
        now += delay.toNanos
        answer

/** An [[S3VectorsClient]] stub (no network) that answers slowly but correctly. `QueryVectors`
  * serves `hits` keys (`k00000`, ...) in pages of at most `pageSize`, with a `nextToken` while
  * more remain; `GetVectors` returns every requested key with (empty) metadata.
  */
final class SlowS3Vectors(
    delay: FiniteDuration,
    hits: Int,
    pageSize: Int,
    honourOverride: Boolean = true
) extends S3VectorsClient:
  val slow: SlowCalls = SlowCalls(delay, honourOverride)
  var closed: Int = 0
  def serviceName(): String = "s3vectors"
  def close(): Unit = closed += 1

  override def queryVectors(r: QueryVectorsRequest): QueryVectorsResponse =
    slow.slow("QueryVectors", r) {
      val from = Option(r.nextToken()).map(_.toInt).getOrElse(0)
      val n = math.max(0, math.min(pageSize, hits - from))
      val vs = (from until from + n).map(i =>
        QueryOutputVector.builder().key(f"k$i%05d").distance(i.toFloat).build()
      )
      val b = QueryVectorsResponse.builder().vectors(vs.asJava)
      if from + n < hits then b.nextToken((from + n).toString)
      b.build()
    }

  override def getVectors(r: GetVectorsRequest): GetVectorsResponse =
    slow.slow("GetVectors", r) {
      val vs = r
        .keys()
        .asScala
        .map(k =>
          GetOutputVector
            .builder()
            .key(k)
            .metadata(Document.fromMap(java.util.Map.of[String, Document]()))
            .build()
        )
      GetVectorsResponse.builder().vectors(vs.asJava).build()
    }

/** An [[S3Client]] stub (no network) that answers slowly. `ListObjectsV2` serves `keys` objects
  * in pages of at most `pageSize`; `PutObject` answers 412 when `exists`, else succeeds;
  * `HeadObject` reports the stored object without a checksum (so a 412 is a conflict).
  */
final class SlowS3(
    delay: FiniteDuration,
    keys: Int,
    pageSize: Int,
    exists: Boolean,
    honourOverride: Boolean = true
) extends S3Client:
  val slow: SlowCalls = SlowCalls(delay, honourOverride)
  def serviceName(): String = "s3"
  def close(): Unit = ()

  override def listObjectsV2(r: ListObjectsV2Request): ListObjectsV2Response =
    slow.slow("ListObjectsV2", r) {
      val from = Option(r.continuationToken()).map(_.toInt).getOrElse(0)
      val n = math.max(0, math.min(math.min(pageSize, r.maxKeys().intValue), keys - from))
      val b = ListObjectsV2Response
        .builder()
        .contents(
          (from until from + n).map(i => S3Object.builder().key(f"p/o$i%05d").build()).asJava
        )
        .isTruncated(from + n < keys)
      if from + n < keys then b.nextContinuationToken((from + n).toString)
      b.build()
    }

  override def putObject(r: PutObjectRequest, body: RequestBody): PutObjectResponse =
    slow.slow("PutObject", r) {
      if exists then throw S3Exception.builder().statusCode(412).message("stub").build()
      else PutObjectResponse.builder().build()
    }

  override def headObject(r: HeadObjectRequest): HeadObjectResponse =
    slow.slow("HeadObject", r)(HeadObjectResponse.builder().contentLength(3L).build())
