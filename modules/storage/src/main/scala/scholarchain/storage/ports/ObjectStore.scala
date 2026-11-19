package scholarchain.storage.ports

import scholarchain.storage.StorageError

/** Metadata of one stored object. `sha256` is the content hash recorded at write time
  * (`sha256:<64 hex>`), absent for objects not written through this port.
  */
final case class ObjectInfo(key: String, size: Long, sha256: Option[String])

/** Result of an immutable put. */
enum PutOutcome:
  /** The key did not exist and the object was written. */
  case Created

  /** The key already held exactly these bytes (same SHA-256); nothing was written. */
  case Unchanged

/** Port: the ordinary S3 bucket for runtime artifacts (`storage.s3.bucket`).
  *
  * Writes are immutable and idempotent by content hash: a key is written once. Writing the same
  * bytes again is [[PutOutcome.Unchanged]]; writing different bytes under an existing key is
  * refused with [[StorageError.Conflict]]. Every versioned key carries its run ID, so a new run
  * never needs to overwrite. There is no delete operation on this port.
  */
trait ObjectStore:
  def bucket: String
  def head(key: String): Either[StorageError, Option[ObjectInfo]]
  def get(key: String): Either[StorageError, Option[Array[Byte]]]
  def putImmutable(
      key: String,
      bytes: Array[Byte],
      contentType: String
  ): Either[StorageError, PutOutcome]
  def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]]

  /** `s3://<bucket>/<key>`. */
  final def uriOf(key: String): String = s"s3://$bucket/$key"

  /** The key of an `s3://<this bucket>/...` URI, if it names this bucket. */
  final def keyOf(uri: String): Option[String] =
    val prefix = s"s3://$bucket/"
    Option.when(uri != null && uri.startsWith(prefix) && uri.length > prefix.length)(
      uri.substring(prefix.length)
    )
