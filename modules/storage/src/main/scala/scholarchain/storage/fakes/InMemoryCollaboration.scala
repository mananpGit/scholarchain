package scholarchain.storage.fakes

import scholarchain.core.model.TimeWindow
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{KvQueryAuditStore, ResearcherMetricItem, TableSchemas}
import scholarchain.storage.ports.*
import scholarchain.storage.ports.collab.*

/** In-memory [[ResearcherDirectory]] over a fixed set of entries (tests, offline benchmarks, local
  * runs). The same normalisation, bounds and ordering as the adapter: researcher ID in UTF-8 byte
  * order, at most `limit`.
  */
final class InMemoryResearcherDirectory(entries: Seq[DirectoryEntry]) extends ResearcherDirectory:
  private val sorted =
    entries.distinctBy(_.researcherId).sortBy(_.researcherId.value)(using KeyValueTable.Utf8Order)

  private def lookup(key: Option[String], limit: Int)(f: (DirectoryEntry, String) => Boolean) =
    ResearcherDirectory.checkLimit(limit).map { l =>
      key.fold(Seq.empty[DirectoryEntry])(k => sorted.filter(f(_, k)).take(l))
    }

  def exact(normalizedName: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
    lookup(ResearcherDirectory.exactKey(normalizedName), limit)((e, k) => e.normalizedName == k)

  def bySurname(surname: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
    lookup(ResearcherDirectory.surnameKey(surname), limit)((e, k) =>
      e.normalizedName.nonEmpty && e.surname == k
    )

/** In-memory [[CommunityReader]]; records are returned in canonical neighbour order. */
final class InMemoryCommunityReader(records: Seq[CommunityRecord]) extends CommunityReader:
  def community(id: String, window: TimeWindow): Either[StorageError, Option[CommunityRecord]] =
    CommunityReader.checkQuery(id, window).map {
      case None => None
      case Some(i) => records.find(r => r.communityId == i && r.window == window).map(_.canonical)
    }

/** In-memory [[MetricRanking]] over a fixed set of metric items, ranked on every call. */
final class InMemoryMetricRanking(items: Seq[ResearcherMetricItem]) extends MetricRanking:
  def top(
      field: String,
      window: TimeWindow,
      limit: Int
  ): Either[StorageError, Seq[ResearcherMetricItem]] =
    MetricRanking.check(field, window, limit).map { value =>
      val byId =
        items
          .filter(_.window == window)
          .distinctBy(_.researcherId)
          .map(i => i.researcherId -> i)
          .toMap
      MetricRanking.rank(items, window, value, limit).map((id, _) => byId(id))
    }

/** In-memory [[QueryAuditStore]] with the adapter's checks and create-once semantics (it runs the
  * adapter over an [[InMemoryKvTable]]). `items` exposes what was written.
  */
final class InMemoryQueryAuditStore extends QueryAuditStore:
  private val table = InMemoryKvTable(TableSchemas.QueryAudit)
  private val store = KvQueryAuditStore(table)

  def put(item: Item): Either[StorageError, WriteOutcome] = store.put(item)

  def items: Seq[Item] = table.all

/** In-memory [[SecretSource]] over fixed `secretId -> value` pairs (tests and local runs; values
  * are placeholders, never real secrets). Unknown IDs are `NotFound` without the ID; empty values
  * are refused.
  */
final class InMemorySecretSource(secrets: Map[String, String]) extends SecretSource:
  def secretString(secretId: String): Either[StorageError, Secret] =
    SecretSource.checkSecretId(secretId).flatMap { id =>
      secrets.get(id) match
        case None => Left(StorageError.NotFound("secretsmanager", SecretSource.Redacted))
        case Some(v) =>
          Secret.of(v).toRight(StorageError.InvalidRecord("Secret", List("secret string is empty")))
    }

  override def toString: String = s"InMemorySecretSource(${secrets.size} secrets)"
