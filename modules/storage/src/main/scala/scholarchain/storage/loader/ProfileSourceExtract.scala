package scholarchain.storage.loader

import scholarchain.core.ids.*
import scholarchain.core.model.{RunLedgerEntry, TimeWindow}
import scholarchain.storage.ingest.*
import scholarchain.storage.phase6.{ExportManifest, PointerMapping}
import scholarchain.storage.ports.{NeptuneSubsetPolicy, ObjectStore}
import scholarchain.storage.provenance.*
import scholarchain.storage.s3.{S3Area, S3Layout}
import scholarchain.storage.{Sha256, StorageError}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** Which researchers and works to extract. */
enum ProfileSlice:
  /** Every row of the export (primary role). Memory grows with the export: see STORAGE-DESIGN.md
    * section 16 before running it.
    */
  case Full

  /** A bounded slice: these researchers (`res:` IDs) and works (`work:` IDs). */
  case Subset(label: String, researcherIds: Set[String], workIds: Set[String])

  def describe: ProfileSourceSlice = this match
    case Full => ProfileSourceSlice(ProfileSourceSlice.Full, "full", None, None, None)
    case Subset(l, r, w) =>
      ProfileSourceSlice(
        ProfileSourceSlice.Subset,
        l,
        Some(r.size),
        Some(w.size),
        Some(Sha256.ofText((r.toSeq.sorted ++ w.toSeq.sorted).mkString("\n")))
      )

  def countScope: String = this match
    case Full => "full"
    case Subset(l, _, _) => s"slice:$l"

object ProfileSlice:
  /** The Neptune subset as prepared by [[NeptunePrepMain]]: the `:ID` column of
    * `nodes/researcher.csv` and `nodes/work.csv` in its output directory (1,417 researchers and
    * 11,803 works in the Phase 7 load).
    */
  def fromNeptunePrep(dir: Path, label: String = "neptune-subset"): Either[StorageError, Subset] =
    for
      r <- idColumn(dir.resolve("nodes/researcher.csv"))
      w <- idColumn(dir.resolve("nodes/work.csv"))
      _ <- Either.cond(
        r.forall(_.startsWith("res:")) && w.forall(_.startsWith("work:")),
        (),
        StorageError.InputFailure(dir.toString, "node files hold IDs of the wrong kind")
      )
    yield Subset(label, r, w)

  /** The first field of every data row of an openCypher CSV (IDs never contain a quote). */
  private[loader] def idColumn(p: Path): Either[StorageError, Set[String]] =
    if !Files.isRegularFile(p) then Left(StorageError.InputFailure(p.toString, "missing node file"))
    else
      try
        val lines = Files.readAllLines(p, UTF_8).asScala.toVector
        if lines.isEmpty || !lines.head.startsWith(":ID") then
          Left(StorageError.InputFailure(p.toString, "first line is not an openCypher :ID header"))
        else
          Right(
            lines.tail
              .filter(_.nonEmpty)
              .map { l =>
                if l.startsWith("\"") then l.substring(1, l.indexOf('"', 1))
                else l.takeWhile(_ != ',')
              }
              .toSet
          )
      catch
        case scala.util.control.NonFatal(e) =>
          Left(StorageError.InputFailure(p.toString, String.valueOf(e.getMessage)))

/** One extraction request. `windows` defaults to every export window; `topK` bounds every ranked
  * list (topics, coauthors, members, researchers), `maxAuthors` the authors listed per work.
  */
final case class ProfileSourceRequest(
    slice: ProfileSlice,
    datasetId: String,
    gitCommit: String,
    actualExportUri: String,
    windows: Seq[TimeWindow] = NeptuneSubsetPolicy.Default.windows,
    maxRecordsPerShard: Int = 5000,
    topK: Int = 10,
    maxAuthors: Int = 25
):
  require(
    maxRecordsPerShard >= 1 && maxRecordsPerShard <= 100000,
    "maxRecordsPerShard: 1 to 100000"
  )
  require(topK >= 1 && topK <= 100, "topK: 1 to 100")
  require(maxAuthors >= 1 && maxAuthors <= 500, "maxAuthors: 1 to 500")

final case class ProfileSourceReport(
    manifest: ProfileSourceManifest,
    manifestUri: String,
    rejected: Seq[Rejection],
    alreadyExtracted: Boolean,
    ledger: RunLedgerEntry
)

/** Extracts the five kinds of profile-source records from the Phase 6 Round 4 export (a local
  * sync read by [[ParquetExportReader]], primary role only) and writes them as JSON Lines shards
  * of at most `maxRecordsPerShard` records to
  * `semantic-context/profile-source/run-<hex>/<type>/part-<5 digits>.jsonl`, with
  * `source-manifest.json` next to them. Every invalid row is a [[Rejection]] (never dropped
  * silently); the rejected-records file and the provenance go under `reports/<stage>/run-<hex>/`.
  * Idempotent: the run ID is a function of the inputs and the request, every object is immutable,
  * and a succeeded run is not repeated.
  */
final class ProfileSourceExtract(
    reader: ParquetExportReader,
    manifest: ExportManifest,
    objects: ObjectStore,
    layout: S3Layout,
    recorder: LoadRecorder
):
  import ProfileSourceExtract.*

  def facts(req: ProfileSourceRequest): LoadFacts =
    val exportUri =
      "s3://" + req.actualExportUri.stripPrefix("s3a://").stripPrefix("s3://").stripSuffix("/")
    val slice = req.slice.describe
    LoadFacts(
      Stage,
      req.datasetId,
      manifest.sha256,
      req.gitCommit,
      Map(
        "profile-source.slice.mode" -> slice.mode,
        "profile-source.slice.label" -> slice.label,
        "profile-source.slice.ids-sha256" -> slice.idsSha256.getOrElse("none"),
        "profile-source.windows" -> req.windows
          .map(w => s"${w.startYear}-${w.endYear}")
          .mkString(","),
        "profile-source.max-records-per-shard" -> req.maxRecordsPerShard.toString,
        "profile-source.top-k" -> req.topK.toString,
        "profile-source.max-authors" -> req.maxAuthors.toString,
        "profile-source.export-run-id" -> manifest.runId
      ),
      Tables.map(t => s"$exportUri/${manifest.primaryRole}/$t"),
      Nil,
      0,
      0,
      0,
      Nil,
      Map.empty
    )

  def run(req: ProfileSourceRequest): Either[StorageError, ProfileSourceReport] =
    val base = facts(req)
    for
      _ <- PointerMapping.of(manifest.targetUri, req.actualExportUri)
      runId <- base.runId
      done <- recorder.succeeded(base)
      report <- done match
        case Some(entry) =>
          for
            key <- layout.profileSourceKey(runId, ProfileSourceManifest.FileName)
            bytes <- objects.get(key).flatMap(_.toRight(StorageError.NotFound("s3", key)))
            m <- ProfileSourceManifest.parse(bytes)
          yield ProfileSourceReport(m, objects.uriOf(key), Nil, alreadyExtracted = true, entry)
        case None =>
          recorder.begin(base).flatMap { started =>
            Extraction(req, base, started).execute().left.map(e => recorder.failWith(started, e))
          }
    yield report

  private final class Extraction(
      req: ProfileSourceRequest,
      base: LoadFacts,
      started: RunLedgerEntry
  ):
    private val runId = started.runId
    private val rejected = mutable.ArrayBuffer.empty[Rejection]
    private val counters = mutable.TreeMap.empty[String, Long]
    private val ds = req.datasetId
    private val ex = manifest.runId
    private val baseline = Seq(NeptuneSubsetPolicy.BaselineWindow)
    private def bw = NeptuneSubsetPolicy.BaselineWindow

    private def read(table: String, windows: Seq[TimeWindow], filter: Option[RowFilter]) =
      reader.rows(table, windows, filter).map { rs =>
        counters(s"read.$table") = counters.getOrElse(s"read.$table", 0L) + rs.size
        rs
      }

    private def sliceFilter(cols: Seq[String], ids: => Set[String]): Option[RowFilter] =
      req.slice match
        case ProfileSlice.Full => None
        case _: ProfileSlice.Subset => Some(RowFilter.AnyIn(cols, ids))

    private def byIds(cols: Seq[String], ids: Set[String]): Option[RowFilter] =
      Some(RowFilter.AnyIn(cols, ids))

    private def reject(table: String, key: String, reason: String): None.type =
      rejected += Rejection(table, key, Seq(reason))
      None

    private def valid[A](
        table: String,
        key: String,
        field: String,
        v: Option[String],
        p: String => Either[scholarchain.core.CoreError, A]
    ): Option[A] =
      v match
        case None => reject(table, key, s"missing-$field")
        case Some(s) =>
          p(s) match
            case Right(a) => Some(a)
            case Left(e) => reject(table, key, s"malformed-$field: $e")

    private def win(o: ujson.Obj): Option[TimeWindow] =
      for s <- o.getInt("windowStart"); e <- o.getInt("windowEnd") if s <= e yield TimeWindow(s, e)

    /** Top `k` IDs by count descending, then ID ascending, with names. */
    private def top(counts: Iterable[(String, Long)], names: Map[String, String]): Seq[NamedRef] =
      counts.toSeq
        .sortBy((id, n) => (-n, id))
        .take(req.topK)
        .map((id, _) => NamedRef(id, names.get(id)))

    def execute(): Either[StorageError, ProfileSourceReport] =
      val subsetR = req.slice match
        case ProfileSlice.Subset(_, r, _) => r
        case ProfileSlice.Full => Set.empty[String]
      val subsetW = req.slice match
        case ProfileSlice.Subset(_, _, w) => w
        case ProfileSlice.Full => Set.empty[String]
      for
        metricRows <- read(
          "researcher_metrics",
          req.windows,
          sliceFilter(Seq("researcherId"), subsetR)
        )
        communityRows <- read(
          "researcher_community",
          req.windows,
          sliceFilter(Seq("researcherId"), subsetR)
        )
        coauthorRows <- read(
          "coauthor_edge",
          req.windows,
          sliceFilter(Seq("lowResearcherId", "highResearcherId"), subsetR)
        )
        authoredRows <- read(
          "authored",
          baseline,
          sliceFilter(Seq("researcherId", "workId"), subsetR ++ subsetW)
        )
        affiliatedRows <- read(
          "affiliated_with",
          baseline,
          sliceFilter(Seq("researcherId"), subsetR)
        )
        pairRows <- read(
          "benchmark_pair",
          req.windows,
          sliceFilter(Seq("source", "target"), subsetR)
        )
        hopRows <- read(
          "path_hop",
          req.windows,
          byIds(Seq("pairId"), pairRows.flatMap(_.getStr("pairId")).toSet)
        )
        // Researchers in the slice, and everyone whose name a record shows.
        sliceR = req.slice match
          case ProfileSlice.Full => metricRows.flatMap(_.getStr("researcherId")).toSet
          case _: ProfileSlice.Subset => subsetR
        sliceW = req.slice match
          case ProfileSlice.Full => authoredRows.flatMap(_.getStr("workId")).toSet
          case _: ProfileSlice.Subset =>
            subsetW ++ authoredRows
              .filter(r => r.getStr("researcherId").exists(subsetR))
              .flatMap(_.getStr("workId"))
        named = sliceR ++
          coauthorRows.flatMap(r => r.getStr("lowResearcherId") ++ r.getStr("highResearcherId")) ++
          authoredRows.flatMap(_.getStr("researcherId")) ++
          pairRows.flatMap(r => r.getStr("source") ++ r.getStr("target")) ++
          hopRows.flatMap(r => r.getStr("fromResearcherId") ++ r.getStr("toResearcherId"))
        researcherRows <- read("researcher", baseline, sliceFilter(Seq("researcherId"), named))
        workRows <- read("work", baseline, sliceFilter(Seq("workId"), sliceW))
        topicIds0 = workRows.flatMap(_.getStrs("topicIds")).toSet
        topicRows0 <- read("topic", baseline, sliceFilter(Seq("topicId"), topicIds0))
        parents = topicRows0.flatMap(_.getStr("parentTopicId")).toSet -- topicIds0
        topicRows1 <-
          if parents.isEmpty || req.slice == ProfileSlice.Full then Right(Nil)
          else read("topic", baseline, byIds(Seq("topicId"), parents))
        venueRows <- read(
          "venue",
          baseline,
          sliceFilter(Seq("venueId"), workRows.flatMap(_.getStrs("venueIds")).toSet)
        )
        instIds = researcherRows
          .filter(r => r.getStr("researcherId").exists(sliceR))
          .flatMap(_.getStrs("institutionIds"))
          .toSet ++ affiliatedRows.flatMap(_.getStr("institutionId"))
        instRows <- read("institution", baseline, sliceFilter(Seq("institutionId"), instIds))
        result <- build(
          sliceR,
          sliceW,
          metricRows,
          communityRows,
          coauthorRows,
          authoredRows,
          affiliatedRows,
          pairRows,
          hopRows,
          researcherRows,
          workRows,
          topicRows0 ++ topicRows1,
          venueRows,
          instRows
        )
      yield result

    private def build(
        sliceR: Set[String],
        sliceW: Set[String],
        metricRows: Seq[ujson.Obj],
        communityRows: Seq[ujson.Obj],
        coauthorRows: Seq[ujson.Obj],
        authoredRows: Seq[ujson.Obj],
        affiliatedRows: Seq[ujson.Obj],
        pairRows: Seq[ujson.Obj],
        hopRows: Seq[ujson.Obj],
        researcherRows: Seq[ujson.Obj],
        workRows: Seq[ujson.Obj],
        topicRows: Seq[ujson.Obj],
        venueRows: Seq[ujson.Obj],
        instRows: Seq[ujson.Obj]
    ): Either[StorageError, ProfileSourceReport] =
      // ---- reference tables
      val names: Map[String, String] = researcherRows.flatMap { r =>
        for id <- r.getStr("researcherId"); n <- r.getStr("displayName") yield id -> n
      }.toMap
      val researcherById = researcherRows.flatMap(r => r.getStr("researcherId").map(_ -> r)).toMap
      val topicNames = topicRows
        .flatMap(r => for id <- r.getStr("topicId"); n <- r.getStr("name") yield id -> n)
        .toMap
      val venueNames = venueRows
        .flatMap(r => for id <- r.getStr("venueId"); n <- r.getStr("name") yield id -> n)
        .toMap
      val instNames = instRows
        .flatMap(r => for id <- r.getStr("institutionId"); n <- r.getStr("name") yield id -> n)
        .toMap

      // ---- works
      final case class W(id: String, year: Option[Int], topics: Seq[String], row: ujson.Obj)
      val works: Map[String, W] = workRows.flatMap { r =>
        val key = r.getStr("workId").getOrElse("?")
        valid("work", key, "workId", r.getStr("workId"), WorkId.parse).flatMap { w =>
          val bad = r.getStrs("topicIds").filter(TopicId.parse(_).isLeft) ++
            r.getStrs("venueIds").filter(VenueId.parse(_).isLeft)
          if bad.nonEmpty then reject("work", key, s"malformed-reference: ${bad.mkString(",")}")
          else Some(w.value -> W(w.value, r.getInt("year"), r.getStrs("topicIds").distinct, r))
        }
      }.toMap
      // authorship (researcher -> works, work -> authors)
      final case class A(r: String, w: String, pos: Option[Int])
      val authorships = authoredRows.flatMap { r =>
        val key = r.getStr("edgeId").getOrElse("?")
        for
          rid <- valid(
            "authored",
            key,
            "researcherId",
            r.getStr("researcherId"),
            ResearcherId.parse
          )
          wid <- valid("authored", key, "workId", r.getStr("workId"), WorkId.parse)
        yield A(rid.value, wid.value, r.getInt("minPosition"))
      }.distinct
      val worksOf = authorships.groupBy(_.r).view.mapValues(_.map(_.w).distinct).toMap
      val authorsOf = authorships.groupBy(_.w)
      def topicsIn(rs: Iterable[String], w: TimeWindow): Map[String, Long] =
        rs.toSeq
          .flatMap(r => worksOf.getOrElse(r, Nil))
          .flatMap(works.get)
          .filter(x => x.year.exists(y => y >= w.startYear && y <= w.endYear))
          .flatMap(_.topics)
          .groupBy(identity)
          .map((t, xs) => t -> xs.size.toLong)
      def institutionsOf(r: String): Seq[String] =
        researcherById.get(r).toSeq.flatMap(_.getStrs("institutionIds")).distinct.sorted

      // ---- researcher facts (one per metrics row)
      val communityOf: Map[(String, Int, Int), (String, Option[Long], Option[String])] =
        communityRows.flatMap { c =>
          val key =
            s"${c.getStr("researcherId").getOrElse("?")}@${c.getInt("windowStart").getOrElse(-1)}"
          for
            r <- c.getStr("researcherId")
            w <- win(c).orElse(reject("researcher_community", key, "missing-window"))
            id <- c
              .getStr("communityId")
              .filter(_.nonEmpty)
              .orElse(
                reject("researcher_community", key, "missing-communityId")
              )
          yield (r, w.startYear, w.endYear) -> (
            id,
            c.getLong("communitySize"),
            c.getStr("componentId")
          )
        }.toMap
      val coauthorsIn: Map[(String, Int, Int), Seq[(String, Long)]] = coauthorRows
        .flatMap { e =>
          (for lo <- e.getStr("lowResearcherId"); hi <- e.getStr("highResearcherId"); w <- win(e)
          yield
            val n = e.getLong("jointPublicationCount").getOrElse(0L)
            Seq(
              (lo, w.startYear, w.endYear) -> (hi, n),
              (hi, w.startYear, w.endYear) -> (lo, n)
            )
          ).toSeq.flatten
        }
        .groupBy(_._1)
        .view
        .mapValues(_.map(_._2))
        .toMap
      val metricsByKey = mutable.Map.empty[(String, Int, Int), ujson.Obj]
      val researcherFacts = metricRows.flatMap { m =>
        val key =
          s"${m.getStr("researcherId").getOrElse("?")}@${m.getInt("windowStart").getOrElse(-1)}-${m.getInt("windowEnd").getOrElse(-1)}"
        for
          rid <- valid(
            "researcher_metrics",
            key,
            "researcherId",
            m.getStr("researcherId"),
            ResearcherId.parse
          )
          w <- win(m).orElse(reject("researcher_metrics", key, "missing-window"))
          negative = Seq(
            "publicationCount",
            "distinctCoauthorCount",
            "totalCoauthorOccurrences",
            "componentSize"
          )
            .filter(c => m.getLong(c).exists(_ < 0))
          _ <-
            if negative.nonEmpty then
              reject("researcher_metrics", key, s"negative-metric: ${negative.mkString(",")}")
            else Some(())
          r = rid.value
          _ = metricsByKey((r, w.startYear, w.endYear)) = m
          person = researcherById.get(r)
          comm = communityOf.get((r, w.startYear, w.endYear))
          insts = institutionsOf(r)
        yield ResearcherFacts(
          ProfileSourceCodec.SchemaVersion,
          ds,
          ex,
          r,
          w.startYear,
          w.endYear,
          person.flatMap(_.getStr("displayName")),
          person.flatMap(_.getStr("orcid")),
          m.getLong("publicationCount"),
          m.getLong("distinctCoauthorCount"),
          m.getLong("totalCoauthorOccurrences"),
          m.getDbl("averageCoauthorsPerPaper"),
          m.getInt("maximumCoauthorsOnOnePaper"),
          m.getDbl("weightedDegree"),
          m.getStr("componentId"),
          m.getLong("componentSize"),
          m.getInt("coreness"),
          comm.map(_._1),
          comm.flatMap(_._2),
          insts.map(i => NamedRef(i, instNames.get(i))),
          top(topicsIn(Seq(r), w), topicNames),
          coauthorsIn
            .getOrElse((r, w.startYear, w.endYear), Nil)
            .sortBy((id, n) => (-n, id))
            .take(req.topK)
            .map((id, n) => CoauthorRef(id, names.get(id), n)),
          m.getBool("coreContractViolation").getOrElse(false)
        )
      }

      // ---- community facts (communities of 2+ members, members inside the slice)
      val communityFacts = communityOf.toSeq
        .groupBy((k, v) => (v._1, k._2, k._3))
        .toSeq
        .flatMap { case ((cid, ws, we), members) =>
          val size = members.flatMap(_._2._2).maxOption.getOrElse(members.size.toLong)
          Option.when(size >= 2) {
            val w = TimeWindow(ws, we)
            val ids = members.map(_._1._1).filter(sliceR).distinct
            val metrics = ids.flatMap(r => metricsByKey.get((r, ws, we)).map(r -> _))
            CommunityFacts(
              ProfileSourceCodec.SchemaVersion,
              ds,
              ex,
              cid,
              ws,
              we,
              size,
              members.flatMap(_._2._3).headOption,
              ids.size.toLong,
              metrics.count(_._2.getBool("coreContractViolation").contains(true)).toLong,
              metrics
                .sortBy((r, m) => (-m.getDbl("weightedDegree").getOrElse(0.0), r))
                .take(req.topK)
                .map((r, _) => NamedRef(r, names.get(r))),
              top(topicsIn(ids, w), topicNames),
              top(
                ids.flatMap(institutionsOf).groupBy(identity).map((i, xs) => i -> xs.size.toLong),
                instNames
              )
            )
          }
        }

      // ---- work facts
      val workFacts = works.values.toSeq.filter(w => sliceW(w.id)).map { w =>
        val r = w.row
        WorkFacts(
          ProfileSourceCodec.SchemaVersion,
          ds,
          ex,
          w.id,
          bw.startYear,
          bw.endYear,
          r.getStr("title"),
          w.year,
          r.getStrs("venueIds").distinct.map(v => NamedRef(v, venueNames.get(v))),
          w.topics.map(t => NamedRef(t, topicNames.get(t))),
          authorsOf
            .getOrElse(w.id, Nil)
            .sortBy(a => (a.pos.getOrElse(Int.MaxValue), a.r))
            .distinctBy(_.r)
            .take(req.maxAuthors)
            .map(a => AuthorRef(a.r, names.get(a.r), a.pos)),
          r.getStrs("dois"),
          r.getLong("sourceRecordCount"),
          r.getLong("distinctResearcherCount"),
          None
        )
      }

      // ---- collaboration path facts
      val hopsOf =
        hopRows.groupBy(h => (h.getStr("pairId"), h.getInt("windowStart"), h.getInt("windowEnd")))
      val pathFacts = pairRows.flatMap { p =>
        val key = s"${p.getStr("pairId").getOrElse("?")}@${p.getInt("windowStart").getOrElse(-1)}"
        for
          id <- p
            .getStr("pairId")
            .filter(_.nonEmpty)
            .orElse(reject("benchmark_pair", key, "missing-pairId"))
          w <- win(p).orElse(reject("benchmark_pair", key, "missing-window"))
          src <- valid("benchmark_pair", key, "source", p.getStr("source"), ResearcherId.parse)
          tgt <- valid("benchmark_pair", key, "target", p.getStr("target"), ResearcherId.parse)
        yield CollaborationPathFacts(
          ProfileSourceCodec.SchemaVersion,
          ds,
          ex,
          id,
          w.startYear,
          w.endYear,
          p.getStr("kind"),
          NamedRef(src.value, names.get(src.value)),
          NamedRef(tgt.value, names.get(tgt.value)),
          p.getStr("status"),
          p.getInt("length"),
          p.getStr("sourceComponentId"),
          p.getStr("targetComponentId"),
          hopsOf
            .getOrElse((Some(id), Some(w.startYear), Some(w.endYear)), Nil)
            .flatMap { h =>
              for
                i <- h.getInt("hopIndex"); f <- h.getStr("fromResearcherId");
                t <- h.getStr("toResearcherId"); e <- h.getStr("edgeId")
              yield PathHop(
                i,
                f,
                t,
                e,
                h.getLong("supportingWorkCount"),
                h.getStrs("supportingWorkIds").take(req.topK)
              )
            }
            .sortBy(_.hopIndex)
        )
      }

      // ---- topic and institution facts (counts over the slice, baseline window)
      val sliceWorks = works.values.filter(w => sliceW(w.id)).toSeq
      val topicById = topicRows.flatMap(r => r.getStr("topicId").map(_ -> r)).toMap
      val topicFacts = sliceWorks.flatMap(_.topics).distinct.sorted.flatMap { t =>
        valid("topic", t, "topicId", Some(t), TopicId.parse).map { _ =>
          val ws = sliceWorks.filter(_.topics.contains(t))
          val authors = ws.flatMap(w => authorsOf.getOrElse(w.id, Nil)).map(_.r).filter(sliceR)
          val row = topicById.get(t)
          TopicInstitutionFacts(
            ProfileSourceCodec.SchemaVersion,
            ds,
            ex,
            TopicInstitutionFacts.Topic,
            t,
            bw.startYear,
            bw.endYear,
            topicNames.get(t),
            row.flatMap(_.getStr("parentTopicId")).map(p => NamedRef(p, topicNames.get(p))),
            None,
            None,
            Some(ws.size.toLong),
            authors.distinct.size.toLong,
            ws.flatMap(_.year).minOption,
            ws.flatMap(_.year).maxOption,
            top(authors.groupBy(identity).map((r, xs) => r -> xs.size.toLong), names),
            Nil,
            req.slice.countScope
          )
        }
      }
      val instMembers: Map[String, Seq[String]] =
        (sliceR.toSeq.flatMap(r => institutionsOf(r).map(_ -> r)) ++
          affiliatedRows.flatMap(a =>
            for i <- a.getStr("institutionId"); r <- a.getStr("researcherId") if sliceR(r)
            yield i -> r
          ))
          .groupBy(_._1)
          .map((i, xs) => i -> xs.map(_._2).distinct.sorted)
      val instById = instRows.flatMap(r => r.getStr("institutionId").map(_ -> r)).toMap
      val institutionFacts = instMembers.toSeq.sortBy(_._1).flatMap { (i, rs) =>
        valid("institution", i, "institutionId", Some(i), InstitutionId.parse).map { _ =>
          val ws = rs.flatMap(r => worksOf.getOrElse(r, Nil)).distinct.flatMap(works.get)
          val row = instById.get(i)
          TopicInstitutionFacts(
            ProfileSourceCodec.SchemaVersion,
            ds,
            ex,
            TopicInstitutionFacts.Institution,
            i,
            bw.startYear,
            bw.endYear,
            instNames.get(i),
            None,
            row.flatMap(_.getStr("rorId")),
            row.flatMap(_.getStr("countryCode")),
            Some(ws.size.toLong),
            rs.size.toLong,
            ws.flatMap(_.year).minOption,
            ws.flatMap(_.year).maxOption,
            top(
              rs.map(r =>
                r -> metricsByKey
                  .get((r, bw.startYear, bw.endYear))
                  .flatMap(_.getLong("publicationCount"))
                  .getOrElse(0L)
              ),
              names
            ),
            top(
              ws.flatMap(_.topics).groupBy(identity).map((t, xs) => t -> xs.size.toLong),
              topicNames
            ),
            req.slice.countScope
          )
        }
      }

      val all: Seq[ProfileSource] =
        researcherFacts ++ communityFacts ++ workFacts ++ pathFacts ++ topicFacts ++ institutionFacts
      write(all)

    private def write(all: Seq[ProfileSource]): Either[StorageError, ProfileSourceReport] =
      val byType = ProfileSourceType.values.toSeq.map(t =>
        t -> all.filter(_.sourceType == t).sortBy(_.sortKey)
      )
      val rejections = rejected.toSeq
      for
        shards <- byType.foldLeft[Either[StorageError, Vector[ProfileSourceShard]]](
          Right(Vector.empty)
        ) { case (acc, (t, recs)) =>
          recs.grouped(req.maxRecordsPerShard).toVector.zipWithIndex.foldLeft(acc) {
            case (acc2, (group, i)) =>
              acc2.flatMap { v =>
                val bytes = ProfileSourceCodec.renderShard(group)
                for
                  key <- layout.profileSourceKey(runId, f"${t.wire}/part-$i%05d.jsonl")
                  _ <- objects.putImmutable(key, bytes, "application/x-ndjson")
                yield v :+ ProfileSourceShard(
                  t,
                  key,
                  objects.uriOf(key),
                  group.size,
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
        counts = byType.map((t, rs) => t.wire -> rs.size).toMap
        m = ProfileSourceManifest(
          ProfileSourceManifest.Version,
          runId.value,
          Stage,
          req.gitCommit,
          req.datasetId,
          manifest.runId,
          manifest.sha256,
          base.inputUris,
          req.slice.describe,
          req.windows,
          shards,
          counts,
          rejections.size,
          Option.when(rejections.nonEmpty)(objects.uriOf(rejectedKey))
        )
        mKey <- layout.profileSourceKey(runId, ProfileSourceManifest.FileName)
        mBytes = m.render
        _ <- objects.putImmutable(mKey, mBytes, "application/json")
        input = counters.collect { case (k, v) if k.startsWith("read.") => v }.sum
        finalFacts = base.copy(
          outputUris = objects.uriOf(mKey) +: shards.map(_.uri),
          inputRecordCount = input,
          outputRecordCount = all.size.toLong,
          rejectedRecordCount = rejections.size.toLong,
          rejectedRecordUris = m.rejectedUri.toSeq,
          counters = counters.toMap ++
            RejectedRecords.summary(rejections).map((k, v) => s"rejected.$k" -> v) ++
            counts.map((t, n) => s"records.$t" -> n.toLong)
        )
        ledger <- recorder.succeed(
          started,
          finalFacts,
          Seq(
            ArtifactOutput.objectOutput(
              "profile-source/manifest",
              objects.uriOf(mKey),
              "json",
              all.size.toLong,
              mBytes
            )
          )
        )
      yield ProfileSourceReport(
        m,
        objects.uriOf(mKey),
        rejections,
        alreadyExtracted = false,
        ledger
      )

object ProfileSourceExtract:
  val Stage: String = "storage-profile-source"

  /** The primary-role tables the extraction reads (all from the Round 4 export). */
  val Tables: Seq[String] = Seq(
    "researcher_metrics",
    "researcher_community",
    "coauthor_edge",
    "authored",
    "affiliated_with",
    "benchmark_pair",
    "path_hop",
    "researcher",
    "work",
    "topic",
    "venue",
    "institution"
  )
