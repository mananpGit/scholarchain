package scholarchain.storage.s3

import scholarchain.storage.ports.{ObjectInfo, ObjectStore, PutOutcome}
import scholarchain.storage.retry.{CallBound, CallDeadline, JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.{Sha256, StorageError}
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.sync.{RequestBody, ResponseTransformer}
import software.amazon.awssdk.http.Abortable
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  ChecksumMode,
  GetObjectRequest,
  GetObjectResponse,
  HeadObjectRequest,
  ListObjectsV2Request,
  NoSuchKeyException,
  PutObjectRequest
}

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

/** [[ObjectStore]] on Amazon S3.
  *
  * `putImmutable` uses an S3 conditional write (`If-None-Match: *`), so creation is atomic. It
  * sends the object's SHA-256 as `x-amz-checksum-sha256`, which S3 verifies on upload and stores.
  * If the key already exists S3 answers 412; the adapter then reads the stored checksum with
  * `HeadObject` (`ChecksumMode=ENABLED`) and compares it with the new content: equal is
  * [[PutOutcome.Unchanged]], different is a conflict. An object written without a full-object
  * SHA-256 checksum (by another tool, or a multipart upload's composite checksum `...-N`) falls back
  * to the `sha256` user metadata; with neither, the 412 is a conflict ("no hash to compare"). It
  * never overwrites.
  *
  * With a `bound` (the request-path build `RequestPathReads.objects` passes
  * `CallBound.of(RetryPolicy.requestPath(rp))`, so `B = total-budget`), every call finishes or
  * fails within `B` from its start (STORAGE-DESIGN.md section 17.1): `putImmutable` runs its
  * PutObject and the HeadObject after a 412 under one deadline; `list` pages under one deadline
  * with at most [[S3ObjectStore.RequestPathMaxListPages]] pages, and refuses a call that would
  * need more with `CallDeadline.capExceeded`; `getAtMost` is one ranged request whose body read
  * is inside that request, under the deadline; `get` and `head` are one request each. Each request
  * of a shared deadline is given at most the time left as its `apiCallTimeout`. Without a bound
  * (batch, loader) nothing changes.
  */
final class S3ObjectStore(
    client: S3Client,
    val bucket: String,
    private[storage] val retry: RetryPolicy,
    private[storage] val bound: Option[CallBound] = None
)(using
    Sleeper,
    JitterSource
) extends ObjectStore:
  private val ShaMeta = "sha256"

  /** One retried request; with a deadline, through [[CallDeadline.runSdk]]. */
  private def run[A](operation: String, fixedOp: String, deadline: Option[CallDeadline])(
      op: Option[AwsRequestOverrideConfiguration] => A
  ): Either[StorageError, A] =
    deadline.fold(retry.run(operation)(op(None)))(d =>
      CallDeadline.runSdk(retry, d, operation, fixedOp)(o => op(Some(o)))
    )

  /** `Right(None)` for 404; `Left(MissingOrForbidden)` for 403, which is what S3 returns for a
    * missing key when the caller's `s3:ListBucket` does not cover the key's prefix.
    */
  def head(key: String): Either[StorageError, Option[ObjectInfo]] = headWith(key, None)

  private def headWith(
      key: String,
      deadline: Option[CallDeadline]
  ): Either[StorageError, Option[ObjectInfo]] =
    val request = HeadObjectRequest
      .builder()
      .bucket(bucket)
      .key(key)
      .checksumMode(ChecksumMode.ENABLED)
      .build()
    run(s"s3:HeadObject $key", "s3:HeadObject", deadline) { o =>
      try
        val r =
          client.headObject(o.fold(request)(request.toBuilder.overrideConfiguration(_).build()))
        val fromChecksum = S3ObjectStore.shaRefFromChecksum(r.checksumSHA256())
        Right(
          Some(
            ObjectInfo(
              key,
              r.contentLength(),
              fromChecksum.orElse(Option(r.metadata().get(ShaMeta)))
            )
          )
        )
      catch
        case _: NoSuchKeyException => Right(None)
        case e: AwsServiceException if e.statusCode == 404 => Right(None)
        case e: AwsServiceException if e.statusCode == 403 =>
          Left(StorageError.MissingOrForbidden("s3", key))
    }.flatten

  def get(key: String): Either[StorageError, Option[Array[Byte]]] =
    retry.run(s"s3:GetObject $key") {
      try
        Some(
          client
            .getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
            .asByteArray()
        )
      catch
        case _: NoSuchKeyException => None
        case e: AwsServiceException if e.statusCode == 404 => None
    }

  /** Size-capped read: one ranged GetObject (`Range: bytes=0-<maxBytes>`), whose body is read
    * through a response transformer that stops after `maxBytes + 1` bytes, so at most
    * `maxBytes + 1` bytes are held even if a server ignores the range. More than `maxBytes` is the
    * fixed [[ObjectStore.tooLarge]]; a 404 is `Right(None)`; a 416 (S3's answer to a range on an
    * empty object) is the empty object. Reading the body happens inside the SDK call, so with a
    * bound the whole read is one request under the port call's deadline and its
    * `apiCallTimeout` (STORAGE-DESIGN.md section 17.1).
    */
  override def getAtMost(key: String, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
    ObjectStore.checkCap(maxBytes).flatMap { _ =>
      val request = GetObjectRequest
        .builder()
        .bucket(bucket)
        .key(key)
        .range(s"bytes=0-$maxBytes")
        .build()
      val read: ResponseTransformer[GetObjectResponse, Either[StorageError, Option[Array[Byte]]]] =
        (_, in) => S3ObjectStore.readAtMost(in, maxBytes)
      run(s"s3:GetObject $key", ObjectStore.GetAtMostOp, bound.map(_.start())) { o =>
        try
          client.getObject(
            o.fold(request)(request.toBuilder.overrideConfiguration(_).build()),
            read
          )
        catch
          case _: NoSuchKeyException => Right(None)
          case e: AwsServiceException if e.statusCode == 404 => Right(None)
          case e: AwsServiceException if e.statusCode == 416 => Right(Some(Array.emptyByteArray))
      }.flatten
    }

  def putImmutable(
      key: String,
      bytes: Array[Byte],
      contentType: String
  ): Either[StorageError, PutOutcome] =
    val sha = Sha256.ofBytes(bytes)
    val request = PutObjectRequest
      .builder()
      .bucket(bucket)
      .key(key)
      .contentType(contentType)
      .ifNoneMatch("*")
      .checksumSHA256(S3ObjectStore.base64Of(sha))
      .metadata(Map(ShaMeta -> sha).asJava)
      .build()
    // With a bound, the PutObject and the HeadObject that explains a 412 share one deadline.
    val deadline = bound.map(_.start())
    val attempt = run(s"s3:PutObject $key", "s3:PutObject", deadline) { o =>
      try
        client.putObject(
          o.fold(request)(request.toBuilder.overrideConfiguration(_).build()),
          RequestBody.fromBytes(bytes)
        )
        true
      catch case e: AwsServiceException if e.statusCode == 412 => false
    }
    attempt.flatMap {
      case true => Right(PutOutcome.Created)
      case false =>
        headWith(key, deadline).flatMap {
          case Some(info) if info.sha256.contains(sha) => Right(PutOutcome.Unchanged)
          case Some(info) =>
            Left(
              StorageError.Conflict(
                "s3",
                key,
                s"key exists with different content (stored ${info.sha256.getOrElse("no hash to compare")}, new $sha)"
              )
            )
          case None => Left(StorageError.ServiceFailure("s3:PutObject", s"412 but $key is absent"))
        }
    }

  /** Up to `maxKeys` keys under the prefix, following continuation tokens past 1,000 keys. With a
    * bound, every page shares one deadline and a call that would need more than
    * [[S3ObjectStore.RequestPathMaxListPages]] pages is refused, never truncated.
    */
  def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] =
    val deadline = bound.map(_.start())
    val cap = S3ObjectStore.RequestPathMaxListPages
    @tailrec
    def loop(
        token: Option[String],
        acc: Vector[String],
        pages: Int
    ): Either[StorageError, Seq[String]] =
      val b = ListObjectsV2Request
        .builder()
        .bucket(bucket)
        .prefix(prefix)
        .maxKeys(math.max(1, math.min(maxKeys - acc.size, 1000)))
      token.foreach(b.continuationToken)
      val refused =
        if deadline.isDefined && pages >= cap then
          Some(CallDeadline.capExceeded(S3ObjectStore.ListOp, cap))
        else None
      refused
        .toLeft(())
        .flatMap(_ =>
          run(s"s3:ListObjectsV2 $prefix", S3ObjectStore.ListOp, deadline)(o =>
            client.listObjectsV2(o.fold(b.build())(b.overrideConfiguration(_).build()))
          )
        ) match
        case Left(e) => Left(e)
        case Right(r) =>
          val got = acc ++ r.contents().asScala.map(_.key())
          val next = Option(r.nextContinuationToken()).filter(_ => r.isTruncated)
          if got.size >= maxKeys || next.isEmpty then Right(got.take(maxKeys))
          else loop(next, got, pages + 1)
    if maxKeys <= 0 then Right(Nil) else loop(None, Vector.empty, 0)

object S3ObjectStore:
  /** Fixed operation text of bounded (request-path) list errors: no prefix or SDK message. */
  val ListOp: String = "s3:ListObjectsV2"

  /** Page cap of one bounded (request-path) `list`: 10 ListObjectsV2 pages of up to 1,000 keys,
    * so up to 10,000 keys. Unbounded (batch, loader) listings have no cap, as before.
    */
  val RequestPathMaxListPages: Int = 10

  /** Reads at most `maxBytes + 1` bytes of `in`: the bytes if there are at most `maxBytes`, else
    * the fixed [[ObjectStore.tooLarge]] (and the stream is aborted, so the rest is not drained).
    */
  private[storage] def readAtMost(
      in: java.io.InputStream,
      maxBytes: Long
  ): Either[StorageError, Option[Array[Byte]]] =
    val limit = maxBytes + 1
    val out = java.io.ByteArrayOutputStream(math.min(limit, 8192L).toInt)
    val chunk = new Array[Byte](8192)
    var total = 0L
    var eof = false
    while !eof && total < limit do
      val n = in.read(chunk, 0, math.min(chunk.length.toLong, limit - total).toInt)
      if n < 0 then eof = true
      else
        out.write(chunk, 0, n)
        total += n
    if total > maxBytes then
      in match
        case a: Abortable => a.abort()
        case _ => ()
      Left(ObjectStore.tooLarge(maxBytes))
    else Right(Some(out.toByteArray))

  /** `sha256:<hex>` to the base64 form S3 uses for `x-amz-checksum-sha256`. */
  def base64Of(shaRef: String): String =
    val hex = shaRef.stripPrefix("sha256:")
    java.util.Base64.getEncoder
      .encodeToString(hex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray)

  /** A full-object base64 SHA-256 checksum to `sha256:<hex>`; `None` for absent or composite. */
  def shaRefFromChecksum(b64: String): Option[String] =
    Option(b64).filter(s => s.nonEmpty && !s.contains("-")).flatMap { s =>
      scala.util
        .Try(java.util.Base64.getDecoder.decode(s))
        .toOption
        .filter(_.length == 32)
        .map(bytes => "sha256:" + bytes.map(b => f"${b & 0xff}%02x").mkString)
    }
