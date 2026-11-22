package scholarchain.rag.workflow

import scholarchain.core.config.DistanceMetric
import scholarchain.core.ids.{ResearcherId, RunId}
import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{EntityLinkCacheStore, ResearcherMetricCacheStore}
import scholarchain.storage.ports.{GraphReader, ObjectStore, VectorStore}
import scholarchain.storage.ports.collab.{
  CommunityReader,
  MetricRanking,
  QueryAuditStore,
  ResearcherDirectory
}

/** One row of the Phase 6 `researcher_bridge` table (baseline window only today). */
final case class BridgeRecord(
    researcherId: ResearcherId,
    window: TimeWindow,
    communityId: String,
    degree: Long,
    crossCommunityDegree: Long,
    distinctOtherCommunities: Long,
    participationCoefficient: Double,
    bridgeRank: Option[Int],
    selected: Boolean,
    algorithm: String,
    sourceRunId: RunId
)

/** Port: bridge measures. The only rag-side store port: storage has no equivalent, because the
  * export's `researcher_bridge` table is not loaded into any runtime store (deferred by the human).
  * The workflow is therefore wired without it (`WorkflowStores.bridges = None`) and reports
  * `BRIDGE_METRIC_NOT_AVAILABLE`. The in-memory double below exists only for tests.
  */
trait BridgeReader:
  def bridge(r: ResearcherId, window: TimeWindow): Either[StorageError, Option[BridgeRecord]]
  def top(window: TimeWindow, limit: Int): Either[StorageError, Seq[BridgeRecord]]

final class InMemoryBridges(records: Seq[BridgeRecord]) extends BridgeReader:
  def bridge(r: ResearcherId, window: TimeWindow): Either[StorageError, Option[BridgeRecord]] =
    Right(records.find(b => b.researcherId == r && b.window == window))
  def top(window: TimeWindow, limit: Int): Either[StorageError, Seq[BridgeRecord]] =
    Right(
      records
        .filter(b => b.window == window && b.selected)
        .sortBy(b => (-b.participationCoefficient, b.researcherId.value))
        .take(limit)
    )

/** Every store the workflow reads or writes, as storage ports. `bridges = None` means no bridge
  * source is wired (the normal state).
  */
final case class WorkflowStores(
    graph: GraphReader,
    metrics: ResearcherMetricCacheStore,
    entityLinks: EntityLinkCacheStore,
    vectors: VectorStore,
    objects: ObjectStore,
    vectorIndexes: Map[VectorDocumentType, String],
    distanceMetric: DistanceMetric,
    directory: ResearcherDirectory,
    communities: CommunityReader,
    ranking: MetricRanking,
    bridges: Option[BridgeReader],
    audit: QueryAuditStore
)

/** The storage [[MetricRanking]] field behind each rag ranking metric. `BridgeParticipation` has
  * none (it is served by a [[BridgeReader]] when one is wired).
  */
object RankingFields:
  def of(metric: RankingMetric): Option[String] = metric match
    case RankingMetric.PublicationCount => Some("publicationCount")
    case RankingMetric.DistinctCoauthorCount => Some("distinctCoauthorCount")
    case RankingMetric.TotalCoauthorOccurrences => Some("totalCoauthorOccurrences")
    case RankingMetric.AverageTeamSize => Some("averageCoauthorsPerPaper")
    case RankingMetric.MaximumTeamSize => Some("maximumCoauthorsOnOnePaper")
    case RankingMetric.WeightedDegree => Some("weightedDegree")
    case RankingMetric.Coreness => Some("coreness")
    case RankingMetric.BridgeParticipation => None

  /** The ranked value of `item` for `metric`, from storage's own field table. */
  def value(
      metric: RankingMetric,
      item: scholarchain.storage.dynamodb.ResearcherMetricItem
  ): Option[Double] =
    of(metric).flatMap(MetricRanking.Fields.get).flatMap(_(item))
