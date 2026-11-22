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

  /** A size-capped `get`: the object's bytes if it holds at most `maxBytes` bytes, `Right(None)`
    * if it is absent, and the fixed [[ObjectStore.tooLarge]]`(maxBytes)` if it is larger. It
    * refuses `maxBytes <= 0` (and above [[ObjectStore.MaxGetAtMostBytes]]) with
    * [[ObjectStore.badCap]] before any call.
    *
    * The S3 adapter and the in-memory fake override this and never hold more than `maxBytes + 1`
    * bytes. This default (for wrappers and test doubles) checks the size with `head` before it
    * calls `get`, and the length again after; it relies on keys being written once through
    * [[putImmutable]]. A wrapper should delegate to its underlying store's `getAtMost` instead.
    */
  def getAtMost(key: String, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
    ObjectStore.checkCap(maxBytes).flatMap { _ =>
      head(key).flatMap {
        case None => Right(None)
        case Some(info) if info.size > maxBytes => Left(ObjectStore.tooLarge(maxBytes))
        case Some(_) =>
          get(key).flatMap {
            case Some(b) if b.length.toLong > maxBytes => Left(ObjectStore.tooLarge(maxBytes))
            case other => Right(other)
          }
      }
    }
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

object ObjectStore:
  /** Fixed operation text of [[ObjectStore.getAtMost]] errors: no key, prefix or SDK message. */
  val GetAtMostOp: String = "s3:GetObject (size-capped)"

  /** Largest cap [[ObjectStore.getAtMost]] accepts (the result is one JVM array). */
  val MaxGetAtMostBytes: Long = Int.MaxValue.toLong - 16

  /** The fixed error of a [[ObjectStore.getAtMost]] whose object holds more than `maxBytes`
    * bytes: `TooLarge("s3", GetAtMostOp, maxBytes + 1, maxBytes)`. It names no key and carries
    * none of the object's bytes; `bytes` is the lower bound `maxBytes + 1`, not the object size.
    */
  def tooLarge(maxBytes: Long): StorageError =
    StorageError.TooLarge("s3", GetAtMostOp, maxBytes + 1, maxBytes)

  /** The fixed error of a [[ObjectStore.getAtMost]] cap outside `1..MaxGetAtMostBytes`. */
  def badCap(maxBytes: Long): StorageError =
    StorageError.Unsupported(
      s"$GetAtMostOp: maxBytes must be in [1, $MaxGetAtMostBytes], got $maxBytes"
    )

  private[storage] def checkCap(maxBytes: Long): Either[StorageError, Unit] =
    if maxBytes <= 0 || maxBytes > MaxGetAtMostBytes then Left(badCap(maxBytes)) else Right(())
