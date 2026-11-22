package scholarchain.storage.fakes

import scholarchain.storage.ports.{ObjectInfo, ObjectStore, PutOutcome}
import scholarchain.storage.{Sha256, StorageError}

import scala.collection.mutable

/** In-memory [[ObjectStore]] with the same immutability semantics as the S3 adapter. For tests in
  * storage, rag, and services. Not thread-safe beyond `synchronized` on each call.
  */
final class InMemoryObjectStore(val bucket: String) extends ObjectStore:
  private val objects = mutable.TreeMap.empty[String, (Array[Byte], String)]

  private val forbidden = mutable.Set.empty[String]

  /** Simulates prefix-scoped `s3:ListBucket`: `head` on these keys answers like S3's 403, that is
    * `Left(MissingOrForbidden)`, whether or not the object exists.
    */
  def forbidHead(keys: String*): Unit = synchronized { forbidden ++= keys }

  def head(key: String): Either[StorageError, Option[ObjectInfo]] = synchronized {
    if forbidden(key) then Left(StorageError.MissingOrForbidden(bucket, key))
    else Right(objects.get(key).map((b, sha) => ObjectInfo(key, b.length.toLong, Some(sha))))
  }

  def get(key: String): Either[StorageError, Option[Array[Byte]]] = synchronized {
    Right(objects.get(key).map(_._1.clone()))
  }

  /** Copies at most `maxBytes` bytes; an over-cap object is refused without copying. */
  override def getAtMost(key: String, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
    ObjectStore
      .checkCap(maxBytes)
      .flatMap(_ =>
        synchronized {
          objects.get(key) match
            case None => Right(None)
            case Some((b, _)) if b.length.toLong > maxBytes => Left(ObjectStore.tooLarge(maxBytes))
            case Some((b, _)) => Right(Some(b.clone()))
        }
      )

  def putImmutable(
      key: String,
      bytes: Array[Byte],
      contentType: String
  ): Either[StorageError, PutOutcome] = synchronized {
    val sha = Sha256.ofBytes(bytes)
    objects.get(key) match
      case None =>
        objects.update(key, (bytes.clone(), sha))
        Right(PutOutcome.Created)
      case Some((_, existing)) if existing == sha => Right(PutOutcome.Unchanged)
      case Some((_, existing)) =>
        Left(
          StorageError.Conflict(
            "s3",
            key,
            s"key exists with different content (stored $existing, new $sha)"
          )
        )
  }

  def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] = synchronized {
    Right(objects.keysIterator.filter(_.startsWith(prefix)).take(maxKeys).toSeq)
  }

  def size: Int = synchronized(objects.size)
