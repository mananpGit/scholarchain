package scholarchain.storage.loader

import scholarchain.core.ids.*
import scholarchain.core.model.{EdgeType, TimeWindow}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{EntityLink, ResearcherMetricItem, Stores}
import scholarchain.storage.phase6.{ExportManifest, PointerMapping, TeamWorksPointer}
import scholarchain.storage.ports.{ObjectStore, PutOutcome, WriteOutcome}
import scholarchain.storage.provenance.*
import scholarchain.storage.s3.{S3Area, S3Layout}

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable

/** Builders for the export rows that go to DynamoDB and S3 instead of Neptune. Pure functions of
  * the rows: every invalid row becomes a [[Rejection]], never an exception.
  */
object Phase6Builders:
  private def id[A](
      p: String => Either[scholarchain.core.CoreError, A],
      v: Option[String],
      field: String
  ): Either[String, A] =
    v.toRight(s"missing-$field").flatMap(s => p(s).left.map(e => s"malformed-$field: $e"))

  /** RESOLVES_TO: one `resolves_to` row to an [[EntityLink]]; the edge ID is recomputed. */
  def entityLink(
      o: ujson.Obj,
      sourceRunId: RunId,
      dataVersion: Long
  ): Either[Rejection, EntityLink] =
    val key = o.getStr("mentionId").getOrElse("?")
    val r = for
      m <- id(MentionId.parse, o.getStr("mentionId"), "mentionId")
      res <- id(ResearcherId.parse, o.getStr("researcherId"), "researcherId")
      w <- id(WorkId.parse, o.getStr("workId"), "workId")
      e <- id(EdgeId.parse, o.getStr("edgeId"), "edgeId")
      expected <- StableIds
        .edgeId(EdgeType.ResolvesTo, m.asRef, res.asRef)
        .left
        .map(x => s"edge-id-invalid: $x")
      _ <- Either.cond(
        expected.value == e.value,
        (),
        s"edge-id-mismatch: expected ${expected.value}"
      )
      resolution <- o.getStr("resolution").filter(_.nonEmpty).toRight("missing-resolution")
    yield EntityLink(m, res, w, e, resolution, sourceRunId, dataVersion)
    r.left.map(reason => Rejection("resolves_to", key, Seq(reason)))

  /** DERIVED_FROM lineage: one `work_member` row (source work to canonical work) as a JSON line. */
  def workMember(o: ujson.Obj): Either[Rejection, ujson.Obj] =
    val key = o.getStr("workId").getOrElse("?")
    val r = for
      w <- id(WorkId.parse, o.getStr("workId"), "workId")
      c <- id(WorkId.parse, o.getStr("canonicalWorkId"), "canonicalWorkId")
    yield ujson.Obj(
      "workId" -> w.value,
      "canonicalWorkId" -> c.value,
      "phase5WorkClusterId" -> o
        .getStr("phase5WorkClusterId")
        .fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "relation" -> "work_member"
    )
    r.left.map(reason => Rejection("work_member", key, Seq(reason)))

  /** One `researcher_metrics` row plus the community label of the same researcher and window. */
  def metric(
      o: ujson.Obj,
      communityId: Option[String],
      sourceRunId: RunId,
      dataVersion: Long,
      mapping: PointerMapping,
      includeProbabilisticMerges: Boolean = false
  ): Either[Rejection, ResearcherMetricItem] =
    val key =
      s"${o.getStr("researcherId").getOrElse("?")}@${o.getInt("windowStart").getOrElse("?")}-${o.getInt("windowEnd").getOrElse("?")}"
    def need[A](v: Option[A], f: String) = v.toRight(s"missing-$f")
    val r = for
      rid <- id(ResearcherId.parse, o.getStr("researcherId"), "researcherId")
      ws <- need(o.getInt("windowStart"), "windowStart")
      we <- need(o.getInt("windowEnd"), "windowEnd")
      teamUri <- o.getStr("maximumTeamWorksUri") match
        case None => Right(None)
        case Some(u) =>
          for
            _ <- TeamWorksPointer.check(
              u,
              ExportManifest.PrimaryRole,
              includeProbabilisticMerges,
              ws,
              we,
              rid.value
            )
            m <- mapping.map(u).left.map(e => s"maximum-team-works-uri-unmapped: $e")
          yield Some(m)
      works <- o
        .getStrs("maximumTeamWorkIds")
        .foldLeft[Either[String, Vector[WorkId]]](Right(Vector.empty)) { (acc, s) =>
          acc.flatMap(v =>
            WorkId.parse(s).map(v :+ _).left.map(e => s"malformed-maximumTeamWorkIds: $e")
          )
        }
      item = ResearcherMetricItem(
        rid,
        TimeWindow(ws, we),
        o.getLong("publicationCount").getOrElse(-1L),
        o.getLong("distinctCoauthorCount").getOrElse(-1L),
        o.getLong("totalCoauthorOccurrences").getOrElse(-1L),
        o.getDbl("averageCoauthorsPerPaper").getOrElse(Double.NaN),
        o.getInt("maximumCoauthorsOnOnePaper").getOrElse(-1),
        o.getLong("maximumTeamWorkCount").getOrElse(-1L),
        works,
        teamUri,
        o.getDbl("weightedDegree").getOrElse(Double.NaN),
        o.getStr("componentId").getOrElse(""),
        o.getLong("componentSize").getOrElse(-1L),
        o.getInt("coreness"),
        communityId,
        o.getBool("coreContractViolation").getOrElse(false),
        o.getLong("flaggedResearcherCount").getOrElse(0L),
        sourceRunId,
        dataVersion
      )
      _ <- item.validate match
        case Nil => Right(())
        case es => Left(s"invalid-metrics: ${es.mkString("; ")}")
    yield item
    r.left.map(reason => Rejection("researcher_metrics", key, Seq(reason)))

/** Summary of one DynamoDB/S3 load. */
final case class Phase6LoadReport(
    entityLinksWritten: Int,
    metricsCreated: Int,
    metricsUpdated: Int,
    metricsUnchanged: Int,
    lineageObjects: Seq[(String, PutOutcome)],
    rejected: Seq[Rejection],
    ledger: scholarchain.core.model.RunLedgerEntry
)

/** Loads the DynamoDB tables and S3 lineage objects that come from the Phase 6 export, for the
  * researchers of the Neptune subset, with full provenance through [[LoadRecorder]]:
  *   - ResearcherMetricCache: `researcher_metrics` + `researcher_community`, every window;
  *   - EntityLinkCache: `resolves_to` (RESOLVES_TO), plus the same links as JSON Lines in S3;
  *   - S3 only: `work_member` lineage (DERIVED_FROM) as JSON Lines.
  * Idempotent: versioned conditional writes, deterministic batch items, immutable S3 objects, and a
  * run ID that is a function of the inputs (a succeeded run is not repeated).
  */
final class Phase6Loads(
    reader: ParquetExportReader,
    manifest: ExportManifest,
    stores: Stores,
    objects: ObjectStore,
    layout: S3Layout,
    recorder: LoadRecorder
):
  val Stage = "storage-phase6-dynamodb-s3"

  /** `actualExportUri` is the S3 prefix the local sync was taken from: the real Round 4 export root
    * (`s3://<phase6-bucket>/scholarchain/phase-06/stage-b/a01/round-4/export`), never the
    * manifest's `targetUri`. It is what the provenance names as input even when the rows come from
    * a local sync, so the run ID does not depend on where the sync lives.
    */
  def load(
      researchers: Set[String],
      works: Set[String],
      windows: Seq[TimeWindow],
      dataVersion: Long,
      datasetId: String,
      gitCommit: String,
      actualExportUri: String
  ): Either[StorageError, Phase6LoadReport] =
    val rejected = mutable.ArrayBuffer.empty[Rejection]
    val exportUri =
      "s3://" + actualExportUri.stripPrefix("s3a://").stripPrefix("s3://").stripSuffix("/")
    val inputUris = Phase6Loads.Tables.map(t => s"$exportUri/${manifest.primaryRole}/$t")
    def facts(
        in: Long,
        out: Long,
        rej: Long,
        rejUris: Seq[String],
        outUris: Seq[String],
        counters: Map[String, Long]
    ) =
      LoadFacts(
        Stage,
        datasetId,
        manifest.sha256,
        gitCommit,
        Map(
          "storage.load.data-version" -> dataVersion.toString,
          "storage.load.windows" -> windows.map(w => s"${w.startYear}-${w.endYear}").mkString(","),
          "storage.load.researchers" -> scholarchain.storage.Sha256.ofText(
            researchers.toSeq.sorted.mkString(",")
          ),
          "storage.load.export-run-id" -> manifest.runId
        ),
        inputUris,
        outUris,
        in,
        out,
        rej,
        rejUris,
        counters
      )
    val base = facts(0, 0, 0, Nil, Nil, Map.empty)
    for
      mapping <- PointerMapping.of(manifest.targetUri, actualExportUri)
      sourceRun <- RunId
        .parse(manifest.runId)
        .left
        .map(e => StorageError.fromCore("ExportManifest", List(e)))
      done <- recorder.succeeded(base)
      _ <- done.fold[Either[StorageError, Unit]](Right(()))(e =>
        Left(
          StorageError.Conflict("RunLedger", e.runId.value, "run already succeeded; nothing to do")
        )
      )
      started <- recorder.begin(base)
      report <- body(
        started,
        sourceRun,
        researchers,
        works,
        windows,
        dataVersion,
        facts,
        rejected,
        mapping
      ).left
        .map(e => recorder.failWith(started, e))
    yield report

  private def body(
      started: scholarchain.core.model.RunLedgerEntry,
      sourceRun: RunId,
      researchers: Set[String],
      works: Set[String],
      windows: Seq[TimeWindow],
      dataVersion: Long,
      facts: (Long, Long, Long, Seq[String], Seq[String], Map[String, Long]) => LoadFacts,
      rejected: mutable.ArrayBuffer[Rejection],
      mapping: PointerMapping
  ): Either[StorageError, Phase6LoadReport] =
    val baseline = Seq(ParquetExportReader.FilingWindow)
    val runId = started.runId
    def keep[A](r: Either[Rejection, A]): Option[A] = r.fold(x => { rejected += x; None }, Some(_))
    for
      linksRows <- reader.rows(
        "resolves_to",
        baseline,
        Some(RowFilter.AnyIn(Seq("researcherId"), researchers))
      )
      metricRows <- reader.rows(
        "researcher_metrics",
        windows,
        Some(RowFilter.AnyIn(Seq("researcherId"), researchers))
      )
      communityRows <- reader.rows(
        "researcher_community",
        windows,
        Some(RowFilter.AnyIn(Seq("researcherId"), researchers))
      )
      memberRows <- reader.rows(
        "work_member",
        baseline,
        Some(RowFilter.AnyIn(Seq("canonicalWorkId"), works))
      )
      links = linksRows.flatMap(o => keep(Phase6Builders.entityLink(o, sourceRun, dataVersion)))
      community = communityRows
        .flatMap(c =>
          for
            r <- c.getStr("researcherId"); s <- c.getInt("windowStart"); e <- c.getInt("windowEnd");
            id <- c.getStr("communityId")
          yield (r, s, e) -> id
        )
        .toMap
      items = metricRows.flatMap { o =>
        val k = (
          o.getStr("researcherId").getOrElse(""),
          o.getInt("windowStart").getOrElse(0),
          o.getInt("windowEnd").getOrElse(0)
        )
        keep(
          Phase6Builders.metric(
            o,
            community.get(k),
            sourceRun,
            dataVersion,
            mapping,
            manifest.primaryIncludesProbabilisticMerges
          )
        )
      }
      lineage = memberRows.flatMap(o => keep(Phase6Builders.workMember(o)))
      linkItems <- traverseE(links)(scholarchain.storage.dynamodb.ItemCodecs.entityLink)
      metricItems <- traverseE(items)(scholarchain.storage.dynamodb.ItemCodecs.researcherMetric)
      linkBatch <- stores.entityLinks.putAll(links)
      outcomes <- items.foldLeft[Either[StorageError, Vector[WriteOutcome]]](Right(Vector.empty)) {
        (acc, m) => acc.flatMap(v => stores.researcherMetrics.put(m).map(v :+ _))
      }
      linksKey <- layout.key(S3Area.Curated, "resolves-to", runId, "entity-links.jsonl")
      lineageKey <- layout.key(S3Area.Curated, "derived-from", runId, "work-member.jsonl")
      rejectedKey <- layout.key(
        S3Area.Reports,
        Stage,
        runId,
        "rejected-records.jsonl"
      ) // durable: cited by provenance
      linksBytes = links
        .sortBy(_.mentionId.value)
        .map(l =>
          ujson.write(
            ujson.Obj(
              "mentionId" -> l.mentionId.value,
              "researcherId" -> l.researcherId.value,
              "workId" -> l.workId.value,
              "edgeId" -> l.edgeId.value,
              "edgeType" -> EdgeType.ResolvesTo.wire,
              "resolution" -> l.resolution
            )
          )
        )
        .mkString("", "\n", "\n")
        .getBytes(UTF_8)
      lineageBytes = lineage
        .sortBy(_("workId").str)
        .map(ujson.write(_))
        .mkString("", "\n", "\n")
        .getBytes(UTF_8)
      o1 <- objects.putImmutable(linksKey, linksBytes, "application/x-ndjson")
      o2 <- objects.putImmutable(lineageKey, lineageBytes, "application/x-ndjson")
      o3 <- objects.putImmutable(
        rejectedKey,
        RejectedRecords.render(rejected.toSeq).getBytes(UTF_8),
        "application/x-ndjson"
      )
      in = (linksRows.size + metricRows.size + communityRows.size + memberRows.size).toLong
      out = (links.size + items.size + lineage.size).toLong
      counters = RejectedRecords.summary(rejected.toSeq).map((k, v) => s"rejected.$k" -> v) ++ Map(
        "read.resolves_to" -> linksRows.size.toLong,
        "read.researcher_metrics" -> metricRows.size.toLong,
        "read.researcher_community" -> communityRows.size.toLong,
        "read.work_member" -> memberRows.size.toLong
      )
      finalFacts = facts(
        in,
        out,
        rejected.size.toLong,
        if rejected.isEmpty then Nil else Seq(objects.uriOf(rejectedKey)),
        Seq(
          objects.uriOf(linksKey),
          objects.uriOf(lineageKey),
          "dynamodb://EntityLinkCache",
          "dynamodb://ResearcherMetricCache"
        ),
        counters
      )
      ledger <- recorder.succeed(
        started,
        finalFacts,
        Seq(
          ArtifactOutput.objectOutput(
            "resolves-to/entity-links",
            objects.uriOf(linksKey),
            "jsonl",
            links.size.toLong,
            linksBytes
          ),
          ArtifactOutput.objectOutput(
            "derived-from/work-member",
            objects.uriOf(lineageKey),
            "jsonl",
            lineage.size.toLong,
            lineageBytes
          ),
          ArtifactOutput.tableOutput(
            "dynamodb/researcher-metric-cache",
            "dynamodb://ResearcherMetricCache",
            metricItems
          ),
          ArtifactOutput.tableOutput(
            "dynamodb/entity-link-cache",
            "dynamodb://EntityLinkCache",
            scholarchain.storage.ports.KeyValueTable
              .dedupeByKey(scholarchain.storage.dynamodb.TableSchemas.EntityLinkCache, linkItems)
              .getOrElse(linkItems)
          )
        )
      )
    yield Phase6LoadReport(
      linkBatch.written,
      outcomes.count(_ == WriteOutcome.Created),
      outcomes.count(_ == WriteOutcome.Updated),
      outcomes.count(_ == WriteOutcome.Unchanged),
      Seq(linksKey -> o1, lineageKey -> o2, rejectedKey -> o3),
      rejected.toSeq,
      ledger
    )

  private def traverseE[A, B](
      xs: Seq[A]
  )(f: A => Either[StorageError, B]): Either[StorageError, Seq[B]] =
    xs.foldLeft[Either[StorageError, Vector[B]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => f(x).map(v :+ _))
    )

object Phase6Loads:
  /** The primary-role tables this load reads (see STORAGE-DESIGN.md, "Sync list"). */
  val Tables: Seq[String] =
    Seq("resolves_to", "researcher_metrics", "researcher_community", "work_member")
