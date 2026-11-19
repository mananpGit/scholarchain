package scholarchain.storage.loader

import scholarchain.core.ids.*
import scholarchain.core.model.{EdgeType, NodeType, TimeWindow}
import scholarchain.core.validation.Checks
import scholarchain.storage.neptune.{Cell, Column, CsvFile, CsvType}
import scholarchain.storage.phase6.{
  ExportManifest,
  PartitionPointer,
  PointerMapping,
  TeamWorksPointer
}
import scholarchain.storage.ports.*
import scholarchain.storage.provenance.{RejectedRecords, Rejection}
import scholarchain.storage.{Sha256, StorageError}

import java.nio.file.{Files, Path}
import scala.collection.mutable
import scala.util.Using

/** Prepares the bounded Neptune subset as openCypher bulk-load CSV files from the Phase 6 export
  * (primary role only). See [[NeptuneSubsetPolicy]] for the subset and STORAGE-DESIGN.md for the
  * graph model.
  *
  * Identifiers are the Spark/core IDs, unchanged: node `:ID` is the export's `res:`/`work:`/`ven:`/
  * `topic:`/`inst:` ID and edge `:ID` is the export's `edge:` ID, which this preparation recomputes
  * with `StableIds` and rejects on mismatch. Output is deterministic (sorted rows, no timestamps),
  * so a re-run over the same input writes byte-identical files.
  *
  * Not bulk-loaded (writers exist elsewhere): `RESOLVES_TO` (EntityLinkCache + S3), `DERIVED_FROM`
  * (`work_member` lineage, S3 only), `SUPPORTED_BY` (EvidenceBundle, runtime).
  */
final class NeptuneBulkPrep extends GraphBulkLoadPreparation:

  def prepare(req: BulkLoadPrepRequest): Either[StorageError, BulkLoadPrepResult] =
    for
      manifest <- ExportManifest.read(req.exportManifest)
      mapping <- PointerMapping.of(manifest.targetUri, req.actualExportUri)
      root <- ExportRoot.parse(req.exportRoot)
      reader <- ParquetExportReader.open(root, manifest)
      result <- Using.resource(reader)(r => NeptuneBulkPrep.Run(r, manifest, req, mapping).run())
    yield result

object NeptuneBulkPrep:
  val Baseline: TimeWindow = NeptuneSubsetPolicy.BaselineWindow

  /** Manifest-to-actual pointer provenance (never uploaded to the Neptune load source). */
  val PointerProvenanceFile = "provenance/supporting-works-uri-mapping.jsonl"

  /** Manifest-to-actual maximum-team pointer provenance (never uploaded to the load source). */
  val TeamPointerProvenanceFile = "provenance/maximum-team-works-uri-mapping.jsonl"

  /** Tables and partitions this preparation reads (STORAGE-DESIGN.md, "Sync list"): `true` means
    * every export window, `false` the baseline filing window only.
    */
  val TablesRead: Seq[(String, Boolean)] = Seq(
    "benchmark_pair" -> true,
    "path_hop" -> true,
    "coauthor_edge" -> true,
    "coauthor_supporting_work" -> true,
    "researcher_metrics" -> false,
    "researcher_community" -> false,
    "researcher" -> false,
    "authored" -> false,
    "affiliated_with" -> false,
    "work" -> false,
    "published_in" -> false,
    "has_topic" -> false,
    "venue" -> false,
    "topic" -> false,
    "institution" -> false,
    "researcher_bridge" -> false // only with --seed-metric bridge
  )

  /** Columns each table must have (checked against the manifest before reading rows). */
  val RequiredColumns: Map[String, Seq[String]] = Map(
    "benchmark_pair" -> Seq("pairId", "source", "target", "nodes"),
    "path_hop" -> Seq("pairId", "fromResearcherId", "toResearcherId", "edgeId"),
    "researcher" -> Seq(
      "researcherId",
      "displayName",
      "orcid",
      "workCount",
      "mentionCount",
      "institutionIds"
    ),
    "researcher_metrics" -> Seq(
      "researcherId",
      "publicationCount",
      "distinctCoauthorCount",
      "maximumTeamWorksUri"
    ),
    "researcher_community" -> Seq("researcherId", "communityId"),
    "coauthor_edge" -> Seq(
      "lowResearcherId",
      "highResearcherId",
      "jointPublicationCount",
      "firstCollaborationYear",
      "lastCollaborationYear",
      "policyVersion",
      "edgeId",
      "supportingWorksUri"
    ),
    "coauthor_supporting_work" -> Seq("edgeId", "workId", "year"),
    "authored" -> Seq("researcherId", "workId", "edgeId"),
    "work" -> Seq("workId", "title", "year"),
    "published_in" -> Seq("workId", "venueId", "edgeId"),
    "has_topic" -> Seq("workId", "topicId", "edgeId"),
    "affiliated_with" -> Seq("researcherId", "institutionId", "edgeId"),
    "venue" -> Seq("venueId", "name"),
    "topic" -> Seq("topicId", "name"),
    "institution" -> Seq("institutionId", "name")
  )

  private final case class Edge(
      id: String,
      from: String,
      to: String,
      tpe: EdgeType,
      props: Seq[Cell]
  )

  private[loader] final class Run(
      reader: ParquetExportReader,
      manifest: ExportManifest,
      req: BulkLoadPrepRequest,
      mapping: PointerMapping
  ):
    private val policy = req.policy
    private val rejections = mutable.ArrayBuffer.empty[Rejection]
    private val counters = mutable.TreeMap.empty[String, Long]
    // Distinct input rows, identified by (table, export-relative file, row index in that file): a
    // table read twice (coauthor_edge during expansion and then for loading) counts each row once,
    // and two identical rows in the input still count twice. No row content is kept.
    private val seenRows = mutable.Set.empty[(String, String, Long)]
    private val pointerProvenance = mutable.ArrayBuffer.empty[ujson.Obj]
    private val teamProvenance = mutable.ArrayBuffer.empty[ujson.Obj]
    private def inputRows: Long = seenRows.size.toLong
    private def count(k: String, n: Long = 1): Unit =
      counters.update(k, counters.getOrElse(k, 0L) + n)
    private def reject(source: String, key: String, reasons: String*): Unit =
      rejections += Rejection(source, key, reasons)
      count(s"rejected.$source")

    private def note(table: String, rs: Seq[ujson.Obj]): Seq[ujson.Obj] =
      val fresh = rs.count { r =>
        val file =
          r.getStr("_file").getOrElse(throw IllegalStateException(s"$table row without _file"))
        val row =
          r.getLong("_row").getOrElse(throw IllegalStateException(s"$table row without _row"))
        seenRows.add((table, file, row))
      }
      count(s"read.$table", fresh.toLong)
      rs

    private def read(
        table: String,
        windows: Seq[TimeWindow],
        f: Option[RowFilter]
    ): Either[StorageError, Seq[ujson.Obj]] =
      reader.rows(table, windows, f).map(note(table, _))

    /** A list property as one comma-joined cell, or a rejection if an element holds a comma. */
    private def listCell(
        source: String,
        key: String,
        field: String,
        values: Seq[String]
    ): Either[String, Cell] =
      values.find(_.contains(',')) match
        case Some(v) => Left(s"list-element-contains-comma: $field: $v")
        case None => Right(Cell.list(values))

    private def checkColumns(): Either[StorageError, Unit] =
      val problems = RequiredColumns.toSeq.sortBy(_._1).flatMap { (t, cols) =>
        manifest.tables.get(t) match
          case None => Seq(s"$t: not in manifest")
          case Some(et) =>
            cols.filterNot(c => et.columns.exists(_._1 == c)).map(c => s"$t.$c: not in manifest")
      }
      if problems.isEmpty then Right(())
      else Left(StorageError.InputFailure("export-manifest.json", problems.mkString("; ")))

    private def researcherIds(source: String, key: String, ids: Seq[String]): Seq[String] =
      ids.flatMap { s =>
        ResearcherId.parse(s) match
          case Right(r) => Some(r.value)
          case Left(e) => reject(source, key, s"malformed-researcher-id: $s"); None
      }

    def run(): Either[StorageError, BulkLoadPrepResult] =
      // Seeds come from every export window, whichever windows are loaded.
      val allWindows =
        (Baseline +: (NeptuneSubsetPolicy.ComparableWindows ++ policy.windows)).distinct
      for
        _ <- checkColumns()
        // 1. Seeds.
        pairs <- read("benchmark_pair", allWindows, None)
        hops <- read("path_hop", allWindows, None)
        top <- topMetricSeeds()
        seedReasons = (pairs.flatMap { p =>
          val k = p.getStr("pairId").getOrElse("?")
          researcherIds(
            "benchmark_pair",
            k,
            p.getStr("source").toSeq ++ p.getStr("target").toSeq ++ p.getStrs("nodes")
          ).map(_ -> "benchmark")
        } ++ hops.flatMap { h =>
          val k = s"${h.getStr("pairId").getOrElse("?")}#${h.getInt("hopIndex").getOrElse(-1)}"
          researcherIds(
            "path_hop",
            k,
            h.getStr("fromResearcherId").toSeq ++ h.getStr("toResearcherId").toSeq
          ).map(_ -> "path")
        } ++ top.map(_ -> s"top-metric:${policy.topMetric.metric.wire}"))
          .groupBy(_._1)
          .map((r, rs) => r -> rs.map(_._2).distinct.sorted)
        seeds = seedReasons.keySet
        _ = count("subset.seeds", seeds.size.toLong)
        _ = count("subset.seeds.top-metric", top.size.toLong)
        // 2. Bounded expansion over baseline COAUTHORED_WITH.
        subset <- expand(seeds)
        // 3. Researchers, metrics, community (baseline).
        researchers <- read(
          "researcher",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("researcherId"), subset))
        )
        metrics <- read(
          "researcher_metrics",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("researcherId"), subset))
        )
        communities <- read(
          "researcher_community",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("researcherId"), subset))
        )
        // 4. Edges touching the subset.
        coauthor <- read(
          "coauthor_edge",
          policy.windows,
          Some(RowFilter.AllIn(Seq("lowResearcherId", "highResearcherId"), subset))
        )
        support <- read(
          "coauthor_supporting_work",
          policy.windows,
          Some(RowFilter.AnyIn(Seq("edgeId"), coauthor.flatMap(_.getStr("edgeId")).toSet))
        )
        authored <- read(
          "authored",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("researcherId"), subset))
        )
        affiliated <- read(
          "affiliated_with",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("researcherId"), subset))
        )
        workIds = authored.flatMap(_.getStr("workId")).toSet
        works <- read("work", Seq(Baseline), Some(RowFilter.AnyIn(Seq("workId"), workIds)))
        published <- read(
          "published_in",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("workId"), workIds))
        )
        hasTopic <- read("has_topic", Seq(Baseline), Some(RowFilter.AnyIn(Seq("workId"), workIds)))
        venues <- read(
          "venue",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("venueId"), published.flatMap(_.getStr("venueId")).toSet))
        )
        topics <- read(
          "topic",
          Seq(Baseline),
          Some(RowFilter.AnyIn(Seq("topicId"), hasTopic.flatMap(_.getStr("topicId")).toSet))
        )
        insts <- read(
          "institution",
          Seq(Baseline),
          Some(
            RowFilter.AnyIn(
              Seq("institutionId"),
              affiliated.flatMap(_.getStr("institutionId")).toSet
            )
          )
        )
        result <- write(
          seedReasons,
          researchers,
          metrics,
          communities,
          works,
          venues,
          topics,
          insts,
          coauthor,
          support,
          authored,
          affiliated,
          published,
          hasTopic
        )
      yield result

    /** The top-K researchers of the baseline window by the policy's metric (valid IDs only). */
    private def topMetricSeeds(): Either[StorageError, Seq[String]] =
      val t = policy.topMetric
      val (table, column, flag) = t.metric match
        case SeedMetric.Degree => ("researcher_metrics", "distinctCoauthorCount", None)
        case SeedMetric.WeightedDegree => ("researcher_metrics", "weightedDegree", None)
        case SeedMetric.Coreness => ("researcher_metrics", "coreness", None)
        case SeedMetric.Bridge =>
          ("researcher_bridge", "participationCoefficient", Some("selected"))
      if t.k == 0 then Right(Nil)
      else
        reader
          .topK(table, Baseline, column, "researcherId", t.k, flag)
          .map(note(table, _))
          .map(rows =>
            researcherIds(
              table,
              s"top-metric:${t.metric.wire}",
              rows.flatMap(_.getStr("researcherId"))
            )
          )

    /** Rounds of capped coauthor expansion. Fails if the subset exceeds the hard cap. */
    private def expand(seeds: Set[String]): Either[StorageError, Set[String]] =
      def loop(
          hop: Int,
          subset: Set[String],
          frontier: Set[String]
      ): Either[StorageError, Set[String]] =
        if hop > policy.coauthorHops || frontier.isEmpty then Right(subset)
        else
          read(
            "coauthor_edge",
            Seq(Baseline),
            Some(RowFilter.AnyIn(Seq("lowResearcherId", "highResearcherId"), frontier))
          ).flatMap { rows =>
            val pairs = rows.flatMap { r =>
              for
                lo <- r.getStr("lowResearcherId")
                hi <- r.getStr("highResearcherId")
                j <- r.getLong("jointPublicationCount")
              yield Seq((lo, hi, j), (hi, lo, j))
            }.flatten
            val added = frontier.toSeq.sorted.flatMap { f =>
              pairs
                .collect { case (a, b, j) if a == f && ResearcherId.parse(b).isRight => (b, j) }
                .groupBy(_._1)
                .map((b, js) => (b, js.map(_._2).max))
                .toSeq
                .sortBy((b, j) => (-j, b))
                .take(policy.maxNeighboursPerResearcher)
                .map(_._1)
            }.toSet -- subset
            val next = subset ++ added
            count(s"subset.hop$hop.added", added.size.toLong)
            if next.size > policy.maxResearchers then
              Left(
                StorageError.Unsupported(
                  s"Neptune subset would hold ${next.size} researchers, above maxResearchers ${policy.maxResearchers}; " +
                    "raising it is an expensive scale change that needs human approval"
                )
              )
            else loop(hop + 1, next, added)
          }
      if seeds.size > policy.maxResearchers then
        Left(
          StorageError.Unsupported(
            s"${seeds.size} seed researchers exceed maxResearchers ${policy.maxResearchers}"
          )
        )
      else loop(1, seeds, seeds)

    // ---- node rows ---------------------------------------------------------------------

    private def nodeId(source: String, raw: Option[String], kind: IdKind): Option[String] =
      raw match
        case None => reject(source, "?", "missing-id"); None
        case Some(s) =>
          StableHash.validate(kind, s) match
            case Right(v) => Some(v)
            case Left(e) => reject(source, s, s"malformed-id: $e"); None

    /** Keeps one row per ID; a second, different row for the same ID is rejected. */
    private def unique(source: String, rows: Seq[(String, Seq[Cell])]): Seq[(String, Seq[Cell])] =
      rows.groupBy(_._1).toSeq.sortBy(_._1).flatMap { (id, rs) =>
        val distinct = rs.map(_._2.map(_.render)).distinct
        if distinct.size > 1 then reject(source, id, s"duplicate-id: ${rs.size} different rows")
        if distinct.size > 1 then None else Some(rs.head)
      }

    private def text(o: ujson.Obj, k: String) = Cell.opt(o.getStr(k))
    private def whole(v: Option[Long]) = v.fold(Cell.Empty)(Cell.Whole(_))
    private def real(v: Option[Double]) =
      v.filter(d => !d.isNaN && !d.isInfinite).fold(Cell.Empty)(Cell.Real(_))
    private def flag(v: Option[Boolean]) = v.fold(Cell.Empty)(Cell.Flag(_))
    private val runCell = Cell.Text(manifest.runId)

    // ---- edge validation ---------------------------------------------------------------

    private def genericEdge(
        source: String,
        tpe: EdgeType,
        o: ujson.Obj,
        fromCol: String,
        toCol: String,
        nodes: Set[String],
        props: Seq[Cell]
    ): Option[Edge] =
      val id = o.getStr("edgeId").getOrElse("")
      val errors = mutable.ArrayBuffer.empty[String]
      val parsed = for
        e <- EdgeId.parse(id).left.map(x => s"malformed-edge-id: $x")
        f <- o
          .getStr(fromCol)
          .toRight("missing-endpoint")
          .flatMap(s => StableRef.parse(s).left.map(x => s"malformed-endpoint: $x"))
        t <- o
          .getStr(toCol)
          .toRight("missing-endpoint")
          .flatMap(s => StableRef.parse(s).left.map(x => s"malformed-endpoint: $x"))
        expected <- StableIds.edgeId(tpe, f, t).left.map(x => s"edge-id-invalid: $x")
      yield (e, f, t, expected)
      parsed match
        case Left(err) => errors += err
        case Right((e, f, t, expected)) =>
          if expected.value != e.value then
            errors += s"edge-id-mismatch: expected ${expected.value}"
          if !tpe.allows(f.kind, t.kind) then
            errors += s"endpoint-kinds: ${f.kind.prefix} to ${t.kind.prefix}"
          Seq(f.value, t.value)
            .filterNot(nodes)
            .foreach(x => errors += s"endpoint-not-in-load-set: $x")
      if errors.nonEmpty then
        reject(source, if id.isEmpty then "?" else id, errors.toSeq*); None
      else Some(Edge(id, o.getStr(fromCol).get, o.getStr(toCol).get, tpe, props))

    private def coauthorEdge(
        o: ujson.Obj,
        nodes: Set[String],
        supportCounts: Map[(String, Int, Int), Long]
    ): Option[Edge] =
      val id = o.getStr("edgeId").getOrElse("")
      val errors = mutable.ArrayBuffer.empty[String]
      val ws = o.getInt("windowStart")
      val we = o.getInt("windowEnd")
      val window = for s <- ws; e <- we yield TimeWindow(s, e)
      val lo = o.getStr("lowResearcherId")
      val hi = o.getStr("highResearcherId")
      val pv = o.getStr("policyVersion")
      val jpc = o.getLong("jointPublicationCount")
      val first = o.getInt("firstCollaborationYear")
      val last = o.getInt("lastCollaborationYear")
      // Identity: canonical pair, window, policy version, recomputed edge ID.
      val pair = for
        l <- lo
          .toRight("missing-endpoint")
          .flatMap(s => ResearcherId.parse(s).left.map(e => s"malformed-endpoint: $e"))
        h <- hi
          .toRight("missing-endpoint")
          .flatMap(s => ResearcherId.parse(s).left.map(e => s"malformed-endpoint: $e"))
        p <- ResearcherPair.canonical(l, h).left.map(e => s"non-canonical-pair: $e")
      yield p
      (pair, window, pv) match
        case (Left(e), _, _) => errors += e
        case (_, None, _) => errors += "missing-window"
        case (_, _, None) => errors += "missing-policy-version"
        case (Right(p), Some(w), Some(v)) =>
          StableIds.coauthorEdgeId(p, w, v) match
            case Left(e) => errors += s"edge-id-invalid: $e"
            case Right(expected) if expected.value != id =>
              errors += s"edge-id-mismatch: expected ${expected.value}"
            case Right(_) => ()
          Seq(p.low.value, p.high.value)
            .filterNot(nodes)
            .foreach(x => errors += s"endpoint-not-in-load-set: $x")
      // Counts and years.
      jpc match
        case None => errors += "missing-joint-publication-count"
        case Some(j) if j <= 0 => errors += s"non-positive-joint-publication-count: $j"
        case Some(_) => ()
      (first, last) match
        case (Some(f), Some(l)) =>
          if f > l then errors += s"first-after-last: $f > $l"
          window.foreach { w =>
            Seq(f, l)
              .filterNot(w.contains)
              .distinct
              .foreach(y => errors += s"year-outside-window: $y not in ${w.startYear}-${w.endYear}")
          }
          if jpc.contains(1L) && f != l then
            errors += "single-publication-year-range: first != last"
        case _ => errors += "missing-collaboration-years"
      // Evidence pointer: the accepted partition-URI convention, and the supporting-work count; the
      // stored pointer is the same partition and fragment under the actual export root.
      var mapped: Option[String] = None
      o.getStr("supportingWorksUri") match
        case None => errors += "missing-supporting-works-uri"
        case Some(uri) =>
          mapping.map(uri) match
            case Left(e) => errors += s"supporting-works-uri-unmapped: $e"
            case Right(m) => mapped = Some(m)
          Checks
            .uri("supportingWorksUri", uri)
            .foreach(e => errors += s"malformed-supporting-works-uri: $e")
          PartitionPointer.parse(uri) match
            case Left(e) => errors += s"malformed-supporting-works-uri: $e"
            case Right(ptr) =>
              val expect = Seq(
                Option.when(ptr.role != manifest.primaryRole)(s"role ${ptr.role}"),
                Option.when(ptr.table != "coauthor_supporting_work")(s"table ${ptr.table}"),
                Option.when(
                  ptr.includeProbabilisticMerges != manifest.primaryIncludesProbabilisticMerges
                )("includeProbabilisticMerges"),
                Option.when(!ws.contains(ptr.windowStart) || !we.contains(ptr.windowEnd))(
                  s"window ${ptr.windowStart}-${ptr.windowEnd}"
                ),
                Option.when(ptr.fragmentKey != "edgeId" || ptr.fragmentValue != id)(
                  s"fragment ${ptr.fragmentKey}=${ptr.fragmentValue}"
                )
              ).flatten
              if expect.nonEmpty then
                errors += s"supporting-works-uri-mismatch: ${expect.mkString(", ")}"
              else
                val n = supportCounts.getOrElse((id, ptr.windowStart, ptr.windowEnd), 0L)
                if !jpc.contains(n) then
                  errors += s"supporting-works-count-mismatch: $n rows, jointPublicationCount ${jpc.getOrElse("?")}"
      val reps =
        listCell("coauthor_edge", id, "representativeWorkIds", o.getStrs("representativeWorkIds"))
      reps.left.foreach(errors += _)
      if errors.nonEmpty then
        reject(
          "coauthor_edge",
          if id.isEmpty then "?" else s"$id@${ws.getOrElse("?")}-${we.getOrElse("?")}",
          errors.toSeq*
        );
        None
      else
        pointerProvenance += ujson.Obj(
          "edgeId" -> id,
          "windowStart" -> ws.get,
          "windowEnd" -> we.get,
          "inputSupportingWorksUri" -> o.getStr("supportingWorksUri").get,
          "supportingWorksUri" -> mapped.get
        )
        Some(
          Edge(
            id,
            lo.get,
            hi.get,
            EdgeType.CoauthoredWith,
            Seq(
              whole(jpc),
              whole(first.map(_.toLong)),
              whole(last.map(_.toLong)),
              Cell.Whole(ws.get.toLong),
              Cell.Whole(we.get.toLong),
              Cell.Text(pv.get),
              real(o.getDbl("weight")),
              reps.toOption.get,
              Cell.Text(mapped.get)
            )
          )
        )

    // ---- output ------------------------------------------------------------------------

    private def write(
        seedReasons: Map[String, Seq[String]],
        researchers: Seq[ujson.Obj],
        metrics: Seq[ujson.Obj],
        communities: Seq[ujson.Obj],
        works: Seq[ujson.Obj],
        venues: Seq[ujson.Obj],
        topics: Seq[ujson.Obj],
        insts: Seq[ujson.Obj],
        coauthor: Seq[ujson.Obj],
        support: Seq[ujson.Obj],
        authored: Seq[ujson.Obj],
        affiliated: Seq[ujson.Obj],
        published: Seq[ujson.Obj],
        hasTopic: Seq[ujson.Obj]
    ): Either[StorageError, BulkLoadPrepResult] =
      val metricsBy = metrics.flatMap(m => m.getStr("researcherId").map(_ -> m)).toMap
      val communityBy = communities.flatMap(c => c.getStr("researcherId").map(_ -> c)).toMap
      val researcherRows = unique(
        "researcher",
        researchers.flatMap { r =>
          nodeId("researcher", r.getStr("researcherId"), IdKind.Researcher).flatMap { id =>
            val m = metricsBy.getOrElse(id, ujson.Obj())
            val c = communityBy.getOrElse(id, ujson.Obj())
            if !metricsBy.contains(id) then count("researcher.withoutBaselineMetrics")
            val insts = listCell("researcher", id, "institutionIds", r.getStrs("institutionIds"))
            val teamUri = m.getStr("maximumTeamWorksUri") match
              case None => Right(Cell.Empty)
              case Some(u) =>
                for
                  _ <- TeamWorksPointer.check(
                    u,
                    manifest.primaryRole,
                    manifest.primaryIncludesProbabilisticMerges,
                    m.getInt("windowStart").getOrElse(Int.MinValue),
                    m.getInt("windowEnd").getOrElse(Int.MinValue),
                    id
                  )
                  mapped <- mapping.map(u).left.map(e => s"maximum-team-works-uri-unmapped: $e")
                yield
                  teamProvenance += ujson.Obj(
                    "researcherId" -> id,
                    "windowStart" -> m.getInt("windowStart").get,
                    "windowEnd" -> m.getInt("windowEnd").get,
                    "inputMaximumTeamWorksUri" -> u,
                    "maximumTeamWorksUri" -> mapped
                  )
                  Cell.Text(mapped)
            val errs = Seq(insts, teamUri).collect { case Left(e) => e }
            if errs.nonEmpty then
              reject("researcher", id, errs*); None
            else
              Some(
                id -> Seq(
                  Cell.Text(id),
                  Cell.Text(NodeType.Researcher.wire),
                  text(r, "displayName"),
                  text(r, "orcid"),
                  text(r, "anchorSource"),
                  whole(r.getLong("workCount")),
                  whole(r.getLong("mentionCount")),
                  insts.toOption.get,
                  flag(r.getBool("coreContractViolation")),
                  whole(r.getLong("flaggedResearcherCount")),
                  text(r, "metricsFlagScope"),
                  m.getInt("windowStart").fold(Cell.Empty)(v => Cell.Whole(v.toLong)),
                  m.getInt("windowEnd").fold(Cell.Empty)(v => Cell.Whole(v.toLong)),
                  whole(m.getLong("publicationCount")),
                  whole(m.getLong("distinctCoauthorCount")),
                  whole(m.getLong("totalCoauthorOccurrences")),
                  real(m.getDbl("averageCoauthorsPerPaper")),
                  whole(m.getLong("maximumCoauthorsOnOnePaper")),
                  whole(m.getLong("maximumTeamWorkCount")),
                  teamUri.toOption.get,
                  real(m.getDbl("weightedDegree")),
                  text(m, "componentId"),
                  whole(m.getLong("componentSize")),
                  whole(m.getLong("coreness")),
                  text(c, "communityId"),
                  runCell
                )
              )
          }
        }
      )
      val workRows = unique(
        "work",
        works.flatMap { w =>
          nodeId("work", w.getStr("workId"), IdKind.Work).flatMap { id =>
            val lists =
              Seq("dois", "venueIds", "topicIds").map(f => listCell("work", id, f, w.getStrs(f)))
            val errs = lists.collect { case Left(e) => e }
            if errs.nonEmpty then
              reject("work", id, errs*); None
            else
              val Seq(dois, venueIds, topicIds) = lists.map(_.toOption.get): @unchecked
              Some(
                id -> Seq(
                  Cell.Text(id),
                  Cell.Text(NodeType.Work.wire),
                  text(w, "title"),
                  whole(w.getLong("year")),
                  dois,
                  venueIds,
                  topicIds,
                  whole(w.getLong("sourceRecordCount")),
                  flag(w.getBool("yearConflict")),
                  flag(w.getBool("coreContractViolation")),
                  runCell
                )
              )
          }
        }
      )
      def simpleNodes(
          source: String,
          rows: Seq[ujson.Obj],
          idCol: String,
          kind: IdKind,
          label: NodeType,
          props: Seq[String]
      ) =
        unique(
          source,
          rows.flatMap(o =>
            nodeId(source, o.getStr(idCol), kind).map(id =>
              id -> (Seq(Cell.Text(id), Cell.Text(label.wire)) ++ props.map(text(o, _)) :+ runCell)
            )
          )
        )
      val venueProps = Seq("name", "acronym", "source", "sourceVenueKey")
      val topicProps = Seq("name", "parentTopicId", "source", "sourceTopicKey")
      val instProps = Seq("name", "rorId", "countryCode", "source", "sourceInstitutionKey")
      val venueRows =
        simpleNodes("venue", venues, "venueId", IdKind.Venue, NodeType.Venue, venueProps)
      val topicRows =
        simpleNodes("topic", topics, "topicId", IdKind.Topic, NodeType.Topic, topicProps)
      val instRows = simpleNodes(
        "institution",
        insts,
        "institutionId",
        IdKind.Institution,
        NodeType.Institution,
        instProps
      )

      val nodes: Set[String] =
        (researcherRows ++ workRows ++ venueRows ++ topicRows ++ instRows).map(_._1).toSet

      val supportCounts: Map[(String, Int, Int), Long] =
        support
          .flatMap(s =>
            for e <- s.getStr("edgeId"); a <- s.getInt("windowStart"); b <- s.getInt("windowEnd")
            yield (e, a, b)
          )
          .groupBy(identity)
          .view
          .mapValues(_.size.toLong)
          .toMap

      val coauthorEdges = coauthor.flatMap(coauthorEdge(_, nodes, supportCounts))
      val authoredEdges = authored.flatMap(o =>
        genericEdge(
          "authored",
          EdgeType.Authored,
          o,
          "researcherId",
          "workId",
          nodes,
          Seq(
            whole(o.getLong("year")),
            whole(o.getLong("mentionCount")),
            whole(o.getLong("minPosition"))
          )
        )
      )
      val affiliatedEdges = affiliated.flatMap(o =>
        genericEdge(
          "affiliated_with",
          EdgeType.AffiliatedWith,
          o,
          "researcherId",
          "institutionId",
          nodes,
          Seq(Cell.Whole(o.getStrs("mentionIds").size.toLong))
        )
      )
      val publishedEdges = published.flatMap(o =>
        genericEdge("published_in", EdgeType.PublishedIn, o, "workId", "venueId", nodes, Nil)
      )
      val topicEdges = hasTopic.flatMap(o =>
        genericEdge("has_topic", EdgeType.HasTopic, o, "workId", "topicId", nodes, Nil)
      )

      def edgeFile(es: Seq[Edge], props: Seq[Column], source: String): CsvFile =
        val rows = es.groupBy(_.id).toSeq.sortBy(_._1).flatMap { (id, group) =>
          if group.map(_.props.map(_.render)).distinct.size > 1 then
            reject(source, id, s"duplicate-id: ${group.size} different rows"); None
          else Some(group.head)
        }
        CsvFile(
          CsvFile.EdgeSystem ++ props,
          rows.map(e =>
            Seq(
              Cell.Text(e.id),
              Cell.Text(e.from),
              Cell.Text(e.to),
              Cell.Text(e.tpe.wire)
            ) ++ e.props
          )
        )

      import Column.Property as P
      import CsvType.*
      val files: Seq[(String, CsvFile)] = Seq(
        "nodes/researcher.csv" -> CsvFile(
          CsvFile.NodeSystem ++ Seq(
            P("displayName", Str),
            P("orcid", Str),
            P("anchorSource", Str),
            P("workCount", LongT),
            P("mentionCount", LongT),
            P("institutionIds", Str),
            P("coreContractViolation", BoolT),
            P("flaggedResearcherCount", LongT),
            P("metricsFlagScope", Str),
            P("metricsWindowStart", IntT),
            P("metricsWindowEnd", IntT),
            P("publicationCount", LongT),
            P("distinctCoauthorCount", LongT),
            P("totalCoauthorOccurrences", LongT),
            P("averageCoauthorsPerPaper", Dbl),
            P("maximumCoauthorsOnOnePaper", IntT),
            P("maximumTeamWorkCount", LongT),
            P("maximumTeamWorksUri", Str),
            P("weightedDegree", Dbl),
            P("componentId", Str),
            P("componentSize", LongT),
            P("coreness", IntT),
            P("communityId", Str),
            P("sourceRunId", Str)
          ),
          researcherRows.map(_._2)
        ),
        "nodes/work.csv" -> CsvFile(
          CsvFile.NodeSystem ++ Seq(
            P("title", Str),
            P("year", IntT),
            P("dois", Str),
            P("venueIds", Str),
            P("topicIds", Str),
            P("sourceRecordCount", LongT),
            P("yearConflict", BoolT),
            P("coreContractViolation", BoolT),
            P("sourceRunId", Str)
          ),
          workRows.map(_._2)
        ),
        "nodes/venue.csv" -> CsvFile(
          CsvFile.NodeSystem ++ (venueProps :+ "sourceRunId").map(P(_, Str)),
          venueRows.map(_._2)
        ),
        "nodes/topic.csv" -> CsvFile(
          CsvFile.NodeSystem ++ (topicProps :+ "sourceRunId").map(P(_, Str)),
          topicRows.map(_._2)
        ),
        "nodes/institution.csv" -> CsvFile(
          CsvFile.NodeSystem ++ (instProps :+ "sourceRunId").map(P(_, Str)),
          instRows.map(_._2)
        ),
        "edges/coauthored_with.csv" -> edgeFile(
          coauthorEdges,
          Seq(
            P("jointPublicationCount", LongT),
            P("firstCollaborationYear", IntT),
            P("lastCollaborationYear", IntT),
            P("windowStart", IntT),
            P("windowEnd", IntT),
            P("policyVersion", Str),
            P("weight", Dbl),
            P("representativeWorkIds", Str),
            P("supportingWorksUri", Str)
          ),
          "coauthor_edge"
        ),
        "edges/authored.csv" -> edgeFile(
          authoredEdges,
          Seq(P("year", IntT), P("mentionCount", LongT), P("minPosition", IntT)),
          "authored"
        ),
        "edges/affiliated_with.csv" -> edgeFile(
          affiliatedEdges,
          Seq(P("mentionCount", LongT)),
          "affiliated_with"
        ),
        "edges/published_in.csv" -> edgeFile(publishedEdges, Nil, "published_in"),
        "edges/has_topic.csv" -> edgeFile(topicEdges, Nil, "has_topic")
      )
      try
        Files.createDirectories(req.outputDir)
        val generated = files.map { (rel, f) =>
          val p = req.outputDir.resolve(rel)
          Files.createDirectories(p.getParent)
          val bytes = f.bytes
          Files.write(p, bytes)
          count(s"written.$rel", f.rows.size.toLong)
          GeneratedFile(rel, Sha256.ofBytes(bytes), f.rows.size.toLong)
        }
        rejections ++= reader.rejectedFiles
        // Original manifest pointers, kept as provenance only, outside nodes/ and edges/ (which are
        // the only directories uploaded to the Neptune load source).
        val provPath = req.outputDir.resolve(PointerProvenanceFile)
        Files.createDirectories(provPath.getParent)
        Files.write(
          provPath,
          pointerProvenance.toSeq
            .sortBy(o => (o("edgeId").str, o("windowStart").num))
            .map(ujson.write(_))
            .mkString("", "\n", if pointerProvenance.isEmpty then "" else "\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        )
        Files.write(
          req.outputDir.resolve(TeamPointerProvenanceFile),
          teamProvenance.toSeq
            .sortBy(o => o("researcherId").str)
            .map(ujson.write(_))
            .mkString("", "\n", if teamProvenance.isEmpty then "" else "\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        )
        val rejectedPath = RejectedRecords.write(
          req.outputDir.resolve("rejected/rejected-records.jsonl"),
          rejections.toSeq
        )
        val output = generated.map(_.rows).sum
        RejectedRecords
          .summary(rejections.toSeq)
          .foreach((k, v) => counters.update(s"reason.$k", v))
        val report = ujson.Obj(
          "stage" -> "storage-neptune-bulk-prep",
          "exportRunId" -> manifest.runId,
          "exportManifestSha256" -> manifest.sha256,
          "exportRole" -> manifest.primaryRole,
          "exportRoot" -> req.exportRoot,
          "actualExportUri" -> mapping.actualExportRoot,
          "pointerMapping" -> mapping.toJson,
          "pointerProvenanceFile" -> PointerProvenanceFile,
          "teamPointerProvenanceFile" -> TeamPointerProvenanceFile,
          "datasetId" -> req.datasetId,
          "gitCommit" -> req.gitCommit,
          "policy" -> ujson.Obj(
            "coauthorHops" -> policy.coauthorHops,
            "maxNeighboursPerResearcher" -> policy.maxNeighboursPerResearcher,
            "maxResearchers" -> policy.maxResearchers,
            "windows" -> ujson.Arr.from(
              policy.windows.map(w => ujson.Str(s"${w.startYear}-${w.endYear}"))
            ),
            "topMetric" -> ujson.Obj(
              "metric" -> policy.topMetric.metric.wire,
              "k" -> policy.topMetric.k
            )
          ),
          "seeds" -> ujson.Arr.from(
            seedReasons.toSeq
              .sortBy(_._1)
              .map((r, rs) =>
                ujson.Obj("researcherId" -> r, "reasons" -> ujson.Arr.from(rs.map(ujson.Str(_))))
              )
          ),
          "parquetCodecAllowlist" -> ujson.Arr.from(
            ParquetExportReader.AllowedCodecs.toSeq.sorted.map(ujson.Str(_))
          ),
          "inputRecordCount" -> inputRows.toDouble,
          "outputRecordCount" -> output.toDouble,
          "rejectedRecordCount" -> rejections.size.toDouble,
          "files" -> ujson.Arr.from(
            generated.map(g =>
              ujson.Obj("path" -> g.relativePath, "sha256" -> g.sha256, "rows" -> g.rows.toDouble)
            )
          ),
          "counters" -> ujson.Obj.from(counters.toSeq.map((k, v) => k -> ujson.Num(v.toDouble))),
          "notBulkLoaded" -> ujson.Obj(
            "RESOLVES_TO" -> "EntityLinkCache (DynamoDB) and S3 lineage; mentions are not exported as nodes",
            "DERIVED_FROM" -> "work_member lineage stays in S3; core DERIVED_FROM does not connect work to work",
            "SUPPORTED_BY" -> "runtime clm:/evd: records in the EvidenceBundle table"
          )
        )
        val reportPath = req.outputDir.resolve("load-report.json")
        Files.write(
          reportPath,
          ujson.write(report, indent = 2).getBytes(java.nio.charset.StandardCharsets.UTF_8)
        )
        Right(
          BulkLoadPrepResult(
            generated,
            inputRows,
            output,
            rejections.size.toLong,
            rejectedPath,
            reportPath,
            counters.toMap,
            seedReasons
          )
        )
      catch
        case scala.util.control.NonFatal(e) =>
          Left(StorageError.InputFailure(req.outputDir.toString, String.valueOf(e.getMessage)))
