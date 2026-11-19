package scholarchain.storage.ports

import scholarchain.core.model.TimeWindow
import scholarchain.storage.StorageError

import java.nio.file.Path

/** The metric that ranks top-metric seeds (baseline window).
  *
  *   - `Degree`: `researcher_metrics.distinctCoauthorCount`, descending.
  *   - `WeightedDegree`: `researcher_metrics.weightedDegree`, descending.
  *   - `Coreness`: `researcher_metrics.coreness`, descending.
  *   - `Bridge`: `researcher_bridge.participationCoefficient`, descending, among rows with
  *     `selected = true` (needs the `researcher_bridge` baseline partition synced).
  * Ties break on researcher ID ascending. The export has no PageRank column.
  */
enum SeedMetric(val wire: String):
  case Degree extends SeedMetric("degree")
  case WeightedDegree extends SeedMetric("weighted-degree")
  case Coreness extends SeedMetric("coreness")
  case Bridge extends SeedMetric("bridge")

object SeedMetric:
  def fromWire(s: String): Option[SeedMetric] = values.find(_.wire == s)

/** Top-K seeds by one metric. `k = 0` disables them. */
final case class TopMetricSeeds(metric: SeedMetric, k: Int):
  require(k >= 0 && k <= 1000, "k must be in [0, 1000]")

/** The bounded Neptune subset (human decisions, Phase 7).
  *
  *   - Seeds, deduplicated, each with its reasons: every researcher named in `benchmark_pair`
  *     (`source`, `target`, `nodes`; reason `benchmark`) and in `path_hop` (`fromResearcherId`,
  *     `toResearcherId`; reason `path`) of the primary role, all export windows; and the top `k`
  *     researchers of the baseline window by `topMetric` (reason `top-metric:<name>`).
  *   - Expansion: `coauthorHops` rounds over baseline-window `COAUTHORED_WITH` edges. In each round
  *     every frontier researcher keeps at most `maxNeighboursPerResearcher` coauthors, ranked by
  *     `jointPublicationCount` descending, then researcher ID ascending (deterministic).
  *   - Hard cap: if the seeds or the subset would exceed `maxResearchers`, preparation fails (an
  *     expensive-scale change is a human decision, never a silent truncation).
  *   - Edges: `COAUTHORED_WITH` edges of the `windows` whose both endpoints are in the subset, and
  *     the `AUTHORED`, `AFFILIATED_WITH`, `PUBLISHED_IN`, `HAS_TOPIC` edges and the Work, Venue,
  *     Topic, and Institution nodes those researchers touch.
  */
final case class NeptuneSubsetPolicy(
    coauthorHops: Int,
    maxNeighboursPerResearcher: Int,
    maxResearchers: Int,
    windows: Seq[TimeWindow],
    topMetric: TopMetricSeeds = NeptuneSubsetPolicy.DefaultTopMetric
):
  require(coauthorHops >= 0 && coauthorHops <= 3, "coauthorHops must be in [0, 3]")
  require(maxNeighboursPerResearcher >= 1, "maxNeighboursPerResearcher must be >= 1")
  require(maxResearchers >= 1, "maxResearchers must be >= 1")
  require(windows.nonEmpty, "at least one window")

object NeptuneSubsetPolicy:
  val BaselineWindow: TimeWindow = TimeWindow(1000, 2027)
  val ComparableWindows: Seq[TimeWindow] =
    Seq(TimeWindow(2011, 2015), TimeWindow(2016, 2020), TimeWindow(2021, 2025))

  /** Default top-metric seeds: the 25 researchers with the most distinct coauthors. */
  val DefaultTopMetric: TopMetricSeeds = TopMetricSeeds(SeedMetric.Degree, 25)

  /** Defaults: top-25 by degree, one hop, 25 coauthors per researcher, at most 5,000 researchers,
    * all four windows.
    */
  val Default: NeptuneSubsetPolicy =
    NeptuneSubsetPolicy(1, 25, 5000, BaselineWindow +: ComparableWindows, DefaultTopMetric)

/** Inputs of one bulk-load preparation.
  *
  *   - `exportRoot`: a local directory synced from the Round 4 export prefix (nothing else is read).
  *   - `actualExportUri`: that Round 4 export prefix on S3
  *     (`s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export`). Evidence pointers
  *     are rewritten from the manifest's `targetUri` to it, and provenance names it as input.
  */
final case class BulkLoadPrepRequest(
    exportRoot: String,
    exportManifest: Path,
    outputDir: Path,
    policy: NeptuneSubsetPolicy,
    datasetId: String,
    gitCommit: String,
    actualExportUri: String
)

/** One generated bulk-load file with its hash and row count. */
final case class GeneratedFile(relativePath: String, sha256: String, rows: Long)

/** The result: files written under `outputDir`, counts, the rejected-records file, and the seeds
  * with their reasons.
  */
final case class BulkLoadPrepResult(
    files: Seq[GeneratedFile],
    inputRecordCount: Long,
    outputRecordCount: Long,
    rejectedRecordCount: Long,
    rejectedRecordsFile: Path,
    reportFile: Path,
    counters: Map[String, Long],
    seeds: Map[String, Seq[String]]
)

/** Port: prepares Neptune openCypher bulk-load files from the Phase 6 export. Implemented in the
  * loader-only package (DuckDB); the runtime never uses it.
  */
trait GraphBulkLoadPreparation:
  def prepare(request: BulkLoadPrepRequest): Either[StorageError, BulkLoadPrepResult]
