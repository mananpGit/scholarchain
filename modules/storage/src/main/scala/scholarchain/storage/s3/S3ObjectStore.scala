package scholarchain.storage.s3

import scholarchain.storage.ports.{ObjectInfo, ObjectStore, PutOutcome}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.{Sha256, StorageError}
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.{
  ChecksumMode,
  GetObjectRequest,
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
  */
final class S3ObjectStore(client: S3Client, val bucket: String, retry: RetryPolicy)(using
    Sleeper,
    JitterSource
) extends ObjectStore:
  private val ShaMeta = "sha256"

  /** `Right(None)` for 404; `Left(MissingOrForbidden)` for 403, which is what S3 returns for a
    * missing key when the caller's `s3:ListBucket` does not cover the key's prefix.
    */
  def head(key: String): Either[StorageError, Option[ObjectInfo]] =
    retry
      .run(s"s3:HeadObject $key") {
        try
          val r = client.headObject(
            HeadObjectRequest
              .builder()
              .bucket(bucket)
              .key(key)
              .checksumMode(ChecksumMode.ENABLED)
              .build()
          )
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
      }
      .flatten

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
    val attempt = retry.run(s"s3:PutObject $key") {
      try
        client.putObject(request, RequestBody.fromBytes(bytes))
        true
      catch case e: AwsServiceException if e.statusCode == 412 => false
    }
    attempt.flatMap {
      case true => Right(PutOutcome.Created)
      case false =>
        head(key).flatMap {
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

  /** Up to `maxKeys` keys under the prefix, following continuation tokens past 1,000 keys. */
  def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] =
    @tailrec
    def loop(token: Option[String], acc: Vector[String]): Either[StorageError, Seq[String]] =
      val b = ListObjectsV2Request
        .builder()
        .bucket(bucket)
        .prefix(prefix)
        .maxKeys(math.max(1, math.min(maxKeys - acc.size, 1000)))
      token.foreach(b.continuationToken)
      retry.run(s"s3:ListObjectsV2 $prefix")(client.listObjectsV2(b.build())) match
        case Left(e) => Left(e)
        case Right(r) =>
          val got = acc ++ r.contents().asScala.map(_.key())
          val next = Option(r.nextContinuationToken()).filter(_ => r.isTruncated)
          if got.size >= maxKeys || next.isEmpty then Right(got.take(maxKeys)) else loop(next, got)
    if maxKeys <= 0 then Right(Nil) else loop(None, Vector.empty)

object S3ObjectStore:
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
