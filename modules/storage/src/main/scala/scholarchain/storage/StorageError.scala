package scholarchain.storage

import scholarchain.core.CoreError

/** Typed failures of the storage ports. Adapters return these as values; no port method throws
  * for an expected failure (a conditional-check failure, a missing item, an invalid record).
  */
enum StorageError:
  /** A record failed its core contract or a storage-level rule before any write. */
  case InvalidRecord(recordType: String, reasons: List[String])

  /** A conditional write was refused: different content already exists under the same key, or
    * the stored version is newer, or a state transition is not allowed.
    */
  case Conflict(store: String, key: String, reason: String)

  /** An item or object would exceed a service size limit (for example the DynamoDB 400 KB item
    * size or the S3 Vectors 2 KB filterable-metadata budget).
    */
  case TooLarge(store: String, key: String, bytes: Long, limit: Long)

  /** A referenced item, object, index, or resource does not exist. */
  case NotFound(store: String, key: String)

  /** S3 answered 403 to HeadObject. Without `s3:ListBucket` on the key's prefix, S3 returns 403
    * (not 404) for a missing key, so the object is either missing or not permitted; the two cannot
    * be told apart from the response.
    */
  case MissingOrForbidden(store: String, key: String)

  /** A transient failure that was retried until the retry policy gave up. */
  case RetriesExhausted(operation: String, attempts: Int, lastError: String)

  /** A non-retryable service or client failure. */
  case ServiceFailure(operation: String, message: String)

  /** A graph query was refused before it reached the database (not a parameterised read). */
  case QueryRefused(reason: String)

  /** A request is outside the bounds this layer allows (batch size, rate, feature switch). */
  case Unsupported(reason: String)

  /** Reading the Phase 6 export or a local file failed. */
  case InputFailure(location: String, message: String)

  /** A run tried to finish a ledger entry it no longer owns: after its lease expired another run
    * took the entry over. The other run's entry is left as it is.
    */
  case LeaseLost(key: String, reason: String)

  /** A run failed with `original`, and recording that failure in the run ledger also failed. */
  case RecordingFailed(original: StorageError, ledger: StorageError)

object StorageError:
  def fromCore(recordType: String, errors: List[CoreError]): StorageError =
    InvalidRecord(recordType, errors.map(_.toString))

  extension (e: StorageError)
    /** A single-line description, safe for logs and rejected-record files. */
    def describe: String = e.toString.replace('\n', ' ')

/** Thrown only at the edge of a command-line entry point or a test, never across a port. */
final class StorageException(val error: StorageError) extends RuntimeException(error.describe)

extension [A](e: Either[StorageError, A])
  /** Unwraps a port result at an entry point or in a test. Ports never call this. */
  def orThrow: A = e.fold(err => throw StorageException(err), identity)
