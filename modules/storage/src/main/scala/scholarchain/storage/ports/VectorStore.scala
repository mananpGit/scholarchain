package scholarchain.storage.ports

import scholarchain.core.ids.VectorKey
import scholarchain.core.model.VectorMetadata
import scholarchain.storage.StorageError

/** One vector to write: its stable key, its float32 embedding, and its compact metadata. */
final case class VectorRecord(key: VectorKey, data: Array[Float], metadata: VectorMetadata)

/** A stored vector as read back. `metadata` is `Left` with the reasons when the stored metadata is
  * missing keys or malformed (the reader never guesses).
  */
final case class StoredVector(key: String, metadata: Either[List[String], VectorMetadata])

/** One query hit: key, distance, and decoded metadata. */
final case class VectorHit(
    key: String,
    distance: Option[Double],
    metadata: Either[List[String], VectorMetadata]
)

/** What an index looks like in the service (read with GetIndex), compared against its spec. */
final case class IndexDescription(
    name: String,
    dimension: Int,
    distanceMetric: String,
    nonFilterableKeys: Set[String],
    dataType: Option[String],
    indexMode: Option[String]
)

/** A metadata filter on filterable keys only. Rendered to the S3 Vectors filter document by the
  * adapter. `In` and `And` count one constraint per value; an ENHANCED index accepts at most 100
  * constraints per query.
  *
  * A list key with no values (`topicIds`, `institutionIds`) is not stored at all (S3 Vectors
  * refuses empty arrays), so `Eq`/`In` on it never match such a vector, and
  * `Exists(key, present = false)` selects exactly the vectors with no values for it. There is no
  * `$ne`/`$nin`: how S3 Vectors evaluates them on a missing key is not documented.
  */
enum MetadataFilter:
  case Eq(key: String, value: String)
  case EqNum(key: String, value: Long)
  case In(key: String, values: Seq[String])
  case Gte(key: String, value: Long)
  case Lte(key: String, value: Long)
  case And(filters: Seq[MetadataFilter])

  /** `$exists`: whether the vector has the key at all (any value). */
  case Exists(key: String, present: Boolean)

  def constraintCount: Int = this match
    case In(_, vs) => vs.size
    case And(fs) => fs.map(_.constraintCount).sum
    case _ => 1

  def keys: Set[String] = this match
    case Eq(k, _) => Set(k)
    case EqNum(k, _) => Set(k)
    case In(k, _) => Set(k)
    case Gte(k, _) => Set(k)
    case Lte(k, _) => Set(k)
    case Exists(k, _) => Set(k)
    case And(fs) => fs.flatMap(_.keys).toSet

/** Port: Amazon S3 Vectors. The bucket and its indexes are created by Terraform; this port only
  * describes, writes, reads, and queries. It has no create or delete operation.
  */
trait VectorStore:
  /** At most 500 vectors per call (the PutVectors limit). Writing an existing key replaces it. */
  def put(index: String, vectors: Seq[VectorRecord]): Either[StorageError, Unit]

  /** Reads the given keys with metadata. The adapter splits into calls of at most 100 keys.
    *
    * Returns only keys that are stored **with** metadata. A key the service leaves out, or answers
    * key-only (no `metadata` although it was requested), is not returned: the two cannot be told
    * apart from "absent", so the caller treats such a key as new. `StoredVector.metadata` is
    * `Left` only when metadata is present but malformed.
    */
  def get(index: String, keys: Seq[VectorKey]): Either[StorageError, Seq[StoredVector]]

  def query(
      index: String,
      vector: Array[Float],
      topK: Int,
      filter: Option[MetadataFilter]
  ): Either[StorageError, Seq[VectorHit]]

  def describe(index: String): Either[StorageError, Option[IndexDescription]]
