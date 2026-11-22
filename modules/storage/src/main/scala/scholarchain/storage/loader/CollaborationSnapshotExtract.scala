package scholarchain.storage.loader

import scholarchain.core.ids.*
import scholarchain.core.model.{RunLedgerEntry, TimeWindow}
import scholarchain.storage.dynamodb.ResearcherMetricItem
import scholarchain.storage.phase6.{ExportManifest, PointerMapping}
import scholarchain.storage.ports.collab.{
  CommunityReader,
  CommunityRecord,
  DirectoryEntry,
  NeighbourCommunity
}
import scholarchain.storage.ports.{KeyValueTable, NeptuneSubsetPolicy, ObjectStore}
import scholarchain.storage.provenance.*
import scholarchain.storage.s3.{S3Area, S3Layout}
import scholarchain.storage.snapshot.*
import scholarchain.storage.{Sha256, StorageError}

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable

/** Pure builders of snapshot records from Phase 6 export rows. Every invalid row becomes a
  * [[Rejection]] with its reason, never an exception and never a silent drop.
  */
object CollaborationSnapshotBuilders:
  private def id[A](
      p: String => Either[scholarchain.core.CoreError, A],
      v: Option[String],
      field: String
  ): Either[String, A] =
    v.toRight(s"missing-$field").flatMap(s => p(s).left.map(e => s"malformed-$field: $e"))

  /** One `researcher` row (baseline) with its institutions' names, in `institutionIds` order. */
  def directory(
      o: ujson.Obj,
      institutionNames: Map[String, String],
      sourceRunId: RunId
  ): Either[Rejection, DirectoryEntry] =
    val key = o.getStr("researcherId").getOrElse("?")
    val r = for
      rid <- id(ResearcherId.parse, o.getStr("researcherId"), "researcherId")
      name <- o.getStr("displayName").toRight("missing-displayName")
      as <- o.getStr("anchorSource").filter(_.nonEmpty).toRight("missing-anchorSource")
      ak <- o.getStr("anchorKey").filter(_.nonEmpty).toRight("missing-anchorKey")
      ids = o.getStrs("institutionIds")
      insts <- ids.foldLeft[Either[String, Vector[InstitutionId]]](Right(Vector.empty))((acc, s) =>
        acc.flatMap(v =>
          InstitutionId.parse(s).map(v :+ _).left.map(e => s"malformed-institutionIds: $e")
        )
      )
      names <- ids.foldLeft[Either[String, Vector[String]]](Right(Vector.empty))((acc, i) =>
        acc.flatMap(v =>
          institutionNames.get(i).toRight(s"missing-institution-name: $i").map(v :+ _)
        )
      )
      mentions <- o.getLong("mentionCount").toRight("missing-mentionCount")
      works <- o.getLong("workCount").toRight("missing-workCount")
      e = DirectoryEntry(
        rid,
        name,
        o.getStr("orcid"),
        as,
        ak,
        insts,
        names,
        mentions,
        works,
        sourceRunId
      )
      _ <- e.validate match
        case Nil => Right(())
        case es => Left(s"invalid-directory-entry: ${es.mkString("; ")}")
    yield e
    r.left.map(reason => Rejection("researcher", key, Seq(reason)))

  /** Cross edges per (community, window): total count and count per neighbouring community. Each
    * `cross_community_edge` row counts once for each of its two communities.
    */
  def crossEdges(
      rows: Seq[ujson.Obj]
  ): Map[(String, TimeWindow), (Long, Map[String, Long])] =
    val acc = mutable.HashMap.empty[(String, TimeWindow), mutable.HashMap[String, Long]]
    for
      o <- rows
      lo <- o.getStr("lowCommunityId")
      hi <- o.getStr("highCommunityId")
      if lo != hi
      s <- o.getInt("windowStart")
      e <- o.getInt("windowEnd")
    do
      val w = TimeWindow(s, e)
      for (a, b) <- Seq(lo -> hi, hi -> lo) do
        val m = acc.getOrElseUpdate((a, w), mutable.HashMap.empty)
        m(b) = m.getOrElse(b, 0L) + 1L
    acc.map((k, m) => k -> (m.values.sum, m.toMap)).toMap

  /** One `community` row with its cross-edge aggregates. Neighbours: at most
    * [[CommunityReader.MaxNeighbours]], by cross edge count descending then community ID.
    */
  def community(
      o: ujson.Obj,
      cross: Map[(String, TimeWindow), (Long, Map[String, Long])],
      sourceRunId: RunId
  ): Either[Rejection, CommunityRecord] =
    val key =
      s"${o.getStr("communityId").getOrElse("?")}@${o.getInt("windowStart").getOrElse("?")}-${o.getInt("windowEnd").getOrElse("?")}"
    val r = for
      cid <- o.getStr("communityId").toRight("missing-communityId")
      s <- o.getInt("windowStart").toRight("missing-windowStart")
      e <- o.getInt("windowEnd").toRight("missing-windowEnd")
      w = TimeWindow(s, e)
      alg <- o.getStr("algorithm").toRight("missing-algorithm")
      size <- o.getLong("communitySize").toRight("missing-communitySize")
      (total, byNeighbour) = cross.getOrElse((cid, w), (0L, Map.empty[String, Long]))
      neighbours = byNeighbour.toSeq
        .map((n, c) => NeighbourCommunity(n, c))
        .sortBy(n => (-n.crossEdgeCount, n.communityId))(using
          Ordering.Tuple2(Ordering.Long, KeyValueTable.Utf8Order)
        )
        .take(CommunityReader.MaxNeighbours)
      c = CommunityRecord(
        cid,
        w,
        alg,
        size,
        o.getStr("componentId"),
        o.getLong("internalEdgeCount"),
        Some(total),
        neighbours,
        sourceRunId
      )
      _ <- c.validate match
        case Nil => Right(())
        case es => Left(s"invalid-community: ${es.mkString("; ")}")
    yield c
    r.left.map(reason => Rejection("community", key, Seq(reason)))

/** One snapshot request. Only a bounded subset is supported (the snapshot is held in memory by
  * the runtime).
  */
final case class CollaborationSnapshotRequest(
    slice: ProfileSlice.Subset,
    datasetId: String,
    gitCommit: String,
    actualExportUri: String,
    windows: Seq[TimeWindow] = NeptuneSubsetPolicy.Default.windows,
    dataVersion: Long = 1L,
    maxRecordsPerPart: Int = 5000
):
  require(dataVersion >= 0, "dataVersion must be >= 0")
  require(maxRecordsPerPart >= 1 && maxRecordsPerPart <= 100000, "maxRecordsPerPart: 1 to 100000")

final case class CollaborationSnapshotReport(
    manifest: SnapshotManifest,
    manifestUri: String,
    manifestKey: String,
    rejected: Seq[Rejection],
    alreadyExtracted: Boolean,
    ledger: RunLedgerEntry
)

/** Builds the collaboration snapshot (directory entries, communities with neighbours, researcher
  * metrics) for a bounded slice from the Phase 6 Round 4 export (a local sync read by
  * [[ParquetExportReader]], primary role only), and writes it as JSON Lines parts plus
  * `snapshot-manifest.json` under `semantic-context/collaboration-snapshot/run-<hex>/`. Invalid
  * rows are [[Rejection]]s, written under `reports/<stage>/run-<hex>/`; provenance and the run
  * ledger go through [[LoadRecorder]]. Idempotent: the run ID is a function of the inputs and the
  * request, every object is immutable, and a succeeded run is not repeated. Never deletes.
  */
final class CollaborationSnapshotExtract(
    reader: ParquetExportReader,
    manifest: ExportManifest,
    objects: ObjectStore,
    layout: S3Layout,
    recorder: LoadRecorder
):
  import CollaborationSnapshotExtract.*

  def facts(req: CollaborationSnapshotRequest): LoadFacts =
    val exportUri =
      "s3://" + req.actualExportUri.stripPrefix("s3a://").stripPrefix("s3://").stripSuffix("/")
    val slice = req.slice.describe
    LoadFacts(
      Stage,
      req.datasetId,
      manifest.sha256,
      req.gitCommit,
      Map(
        "collaboration-snapshot.slice.label" -> slice.label,
        "collaboration-snapshot.slice.ids-sha256" -> slice.idsSha256.getOrElse("none"),
        "collaboration-snapshot.windows" -> req.windows
          .map(w => s"${w.startYear}-${w.endYear}")
          .mkString(","),
        "collaboration-snapshot.data-version" -> req.dataVersion.toString,
        "collaboration-snapshot.max-records-per-part" -> req.maxRecordsPerPart.toString,
        "collaboration-snapshot.export-run-id" -> manifest.runId,
        "collaboration-snapshot.schema-version" -> CollaborationSnapshot.SchemaVersion.toString
      ),
      Tables.map(t => s"$exportUri/${manifest.primaryRole}/$t"),
      Nil,
      0,
      0,
      0,
      Nil,
      Map.empty
    )

  def run(req: CollaborationSnapshotRequest): Either[StorageError, CollaborationSnapshotReport] =
    val base = facts(req)
    for
      mapping <- PointerMapping.of(manifest.targetUri, req.actualExportUri)
      sourceRun <- RunId
        .parse(manifest.runId)
        .left
        .map(e => StorageError.InvalidRecord("export-manifest.json", List(s"runId: $e")))
      runId <- base.runId
      mKey <- layout.key(S3Area.SemanticContext, SnapshotStage, runId, SnapshotManifest.FileName)
      done <- recorder.succeeded(base)
      report <- done match
        case Some(entry) =>
          for
            bytes <- objects.get(mKey).flatMap(_.toRight(StorageError.NotFound("s3", mKey)))
            m <- SnapshotManifest.parse(bytes)
          yield CollaborationSnapshotReport(m, objects.uriOf(mKey), mKey, Nil, true, entry)
        case None =>
          recorder.begin(base).flatMap { started =>
            Extraction(req, base, started, mapping, sourceRun, mKey)
              .execute()
              .left
              .map(e => recorder.failWith(started, e))
          }
    yield report

  private final class Extraction(
      req: CollaborationSnapshotRequest,
      base: LoadFacts,
      started: RunLedgerEntry,
      mapping: PointerMapping,
      sourceRun: RunId,
      mKey: String
  ):
    private val runId = started.runId
    private val rejected = mutable.ArrayBuffer.empty[Rejection]
    private val counters = mutable.TreeMap.empty[String, Long]
    private val baseline = Seq(ParquetExportReader.FilingWindow)

    private def read(table: String, windows: Seq[TimeWindow], filter: RowFilter) =
      reader.rows(table, windows, Some(filter)).map { rs =>
        counters(s"read.$table") = counters.getOrElse(s"read.$table", 0L) + rs.size
        rs
      }

    private def keep[A](r: Either[Rejection, A]): Option[A] =
      r.fold(x => { rejected += x; None }, Some(_))

    private def win(o: ujson.Obj): Option[TimeWindow] =
      for s <- o.getInt("windowStart"); e <- o.getInt("windowEnd") yield TimeWindow(s, e)

    def execute(): Either[StorageError, CollaborationSnapshotReport] =
      val ids = req.slice.researcherIds
      for
        researcherRows <- read("researcher", baseline, RowFilter.AnyIn(Seq("researcherId"), ids))
        instIds = researcherRows.flatMap(_.getStrs("institutionIds")).toSet
        instRows <- read("institution", baseline, RowFilter.AnyIn(Seq("institutionId"), instIds))
        metricRows <- read(
          "researcher_metrics",
          req.windows,
          RowFilter.AnyIn(Seq("researcherId"), ids)
        )
        memberRows <- read(
          "researcher_community",
          req.windows,
          RowFilter.AnyIn(Seq("researcherId"), ids)
        )
        // Community IDs are window-local labels: keep only the (ID, window) pairs of the slice.
        sliceCommunities = memberRows.flatMap(o => o.getStr("communityId").zip(win(o))).toSet
        communityIds = sliceCommunities.map(_._1)
        communityRows <- read(
          "community",
          req.windows,
          RowFilter.AnyIn(Seq("communityId"), communityIds)
        )
        crossRows <- read(
          "cross_community_edge",
          req.windows,
          RowFilter.AnyIn(Seq("lowCommunityId", "highCommunityId"), communityIds)
        )
        result <- build(
          researcherRows,
          instRows,
          metricRows,
          memberRows,
          communityRows,
          crossRows,
          sliceCommunities
        )
      yield result

    private def build(
        researcherRows: Seq[ujson.Obj],
        instRows: Seq[ujson.Obj],
        metricRows: Seq[ujson.Obj],
        memberRows: Seq[ujson.Obj],
        communityRows: Seq[ujson.Obj],
        crossRows: Seq[ujson.Obj],
        sliceCommunities: Set[(String, TimeWindow)]
    ): Either[StorageError, CollaborationSnapshotReport] =
      val names = instRows.flatMap(o => o.getStr("institutionId").zip(o.getStr("name"))).toMap
      val entries = researcherRows
        .flatMap(o => keep(CollaborationSnapshotBuilders.directory(o, names, sourceRun)))
        .distinctBy(_.researcherId)
        .sortBy(_.researcherId.value)(using KeyValueTable.Utf8Order)
      val label = memberRows
        .flatMap(o =>
          for r <- o.getStr("researcherId"); w <- win(o); c <- o.getStr("communityId")
          yield (r, w) -> c
        )
        .toMap
      val metrics: Seq[ResearcherMetricItem] = metricRows
        .flatMap { o =>
          val k = o.getStr("researcherId").zip(win(o))
          keep(
            Phase6Builders.metric(
              o,
              k.flatMap(label.get),
              sourceRun,
              req.dataVersion,
              mapping,
              manifest.primaryIncludesProbabilisticMerges
            )
          )
        }
        .distinctBy(m => (m.researcherId, m.window))
        .sortBy(m => (m.researcherId.value, m.window.startYear, m.window.endYear))
      val cross = CollaborationSnapshotBuilders.crossEdges(crossRows)
      val communities = communityRows
        .filter(o => o.getStr("communityId").zip(win(o)).exists(sliceCommunities))
        .flatMap(o => keep(CollaborationSnapshotBuilders.community(o, cross, sourceRun)))
        .distinctBy(c => (c.communityId, c.window))
        .sortBy(c => (c.communityId, c.window.startYear, c.window.endYear))
      val found = communities.map(c => (c.communityId, c.window)).toSet
      (sliceCommunities -- found).toSeq.sortBy(p => (p._1, p._2.startYear)).foreach { (c, w) =>
        rejected += Rejection(
          "community",
          s"$c@${w.startYear}-${w.endYear}",
          Seq("missing-community-row")
        )
      }
      write(
        Seq(
          SnapshotKind.Directory -> entries.map(CollaborationSnapshot.directoryJson),
          SnapshotKind.Community -> communities.map(CollaborationSnapshot.communityJson),
          SnapshotKind.Metric -> metrics.map(CollaborationSnapshot.metricJson)
        )
      )

    private def write(
        byKind: Seq[(SnapshotKind, Seq[ujson.Obj])]
    ): Either[StorageError, CollaborationSnapshotReport] =
      val rejections = rejected.toSeq
      for
        parts <- byKind.foldLeft[Either[StorageError, Vector[SnapshotPart]]](Right(Vector.empty)) {
          case (acc, (kind, lines)) =>
            lines.grouped(req.maxRecordsPerPart).toVector.zipWithIndex.foldLeft(acc) {
              case (acc2, (group, i)) =>
                acc2.flatMap { v =>
                  val bytes = CollaborationSnapshot.renderPart(group)
                  for
                    key <- layout.key(
                      S3Area.SemanticContext,
                      SnapshotStage,
                      runId,
                      f"${kind.wire}/part-$i%05d.jsonl"
                    )
                    _ <- objects.putImmutable(key, bytes, "application/x-ndjson")
                  yield v :+ SnapshotPart(
                    kind,
                    key,
                    group.size,
                    bytes.length.toLong,
                    Sha256.ofBytes(bytes)
                  )
                }
            }
        }
        rejectedKey <- layout.key(S3Area.Reports, Stage, runId, "rejected-records.jsonl")
        _ <-
          if rejections.isEmpty then Right(())
          else
            objects
              .putImmutable(
                rejectedKey,
                RejectedRecords.render(rejections).getBytes(UTF_8),
                "application/x-ndjson"
              )
              .map(_ => ())
        counts = byKind.map((k, ls) => k.wire -> ls.size).toMap
        total = counts.values.sum
        slice = req.slice.describe
        m = SnapshotManifest(
          CollaborationSnapshot.SchemaVersion,
          runId.value,
          Stage,
          req.gitCommit,
          req.datasetId,
          manifest.runId,
          manifest.sha256,
          base.inputUris,
          SnapshotSlice(slice.label, req.slice.researcherIds.size, slice.idsSha256.getOrElse("")),
          req.windows,
          parts,
          counts,
          rejections.size,
          Option.when(rejections.nonEmpty)(objects.uriOf(rejectedKey))
        )
        mBytes = m.render
        _ <- objects.putImmutable(mKey, mBytes, "application/json")
        input = counters.collect { case (k, v) if k.startsWith("read.") => v }.sum
        finalFacts = base.copy(
          outputUris = objects.uriOf(mKey) +: parts.map(p => objects.uriOf(p.key)),
          inputRecordCount = input,
          outputRecordCount = total.toLong,
          rejectedRecordCount = rejections.size.toLong,
          rejectedRecordUris = m.rejectedUri.toSeq,
          counters = counters.toMap ++
            RejectedRecords.summary(rejections).map((k, v) => s"rejected.$k" -> v) ++
            counts.map((k, n) => s"records.$k" -> n.toLong)
        )
        ledger <- recorder.succeed(
          started,
          finalFacts,
          Seq(
            ArtifactOutput.objectOutput(
              "collaboration-snapshot/manifest",
              objects.uriOf(mKey),
              "json",
              total.toLong,
              mBytes
            )
          )
        )
      yield CollaborationSnapshotReport(m, objects.uriOf(mKey), mKey, rejections, false, ledger)

object CollaborationSnapshotExtract:
  val Stage: String = "storage-collaboration-snapshot"

  /** Segment under `semantic-context/` of the snapshot parts and manifest. */
  val SnapshotStage: String = "collaboration-snapshot"

  /** The primary-role tables read. `community` and `cross_community_edge` are not in the Phase 7
    * sync list: add their four window partitions to the sync before running (STORAGE-DESIGN.md
    * section 17.3).
    */
  val Tables: Seq[String] = Seq(
    "researcher",
    "institution",
    "researcher_metrics",
    "researcher_community",
    "community",
    "cross_community_edge"
  )
