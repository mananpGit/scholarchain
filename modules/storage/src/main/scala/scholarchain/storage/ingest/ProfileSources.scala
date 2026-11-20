package scholarchain.storage.ingest

import scholarchain.core.model.{TimeWindow, VectorDocumentType}
import scholarchain.storage.ingest.JsonFields.{opt, strArr}

import java.nio.charset.StandardCharsets.UTF_8

/** The five kinds of "profile source" record: the facts a document of one vector index is
  * rendered from. Each kind maps to exactly one [[VectorDocumentType]] and so to one index.
  */
enum ProfileSourceType(val wire: String, val documentType: VectorDocumentType):
  case ResearcherFacts
      extends ProfileSourceType("researcher-facts", VectorDocumentType.ResearcherProfile)
  case CommunityFacts
      extends ProfileSourceType("community-facts", VectorDocumentType.CollaborationCommunity)
  case WorkFacts extends ProfileSourceType("work-facts", VectorDocumentType.PaperAbstract)
  case CollaborationPathFacts
      extends ProfileSourceType("collaboration-path-facts", VectorDocumentType.CollaborationPath)
  case TopicInstitutionFacts
      extends ProfileSourceType(
        "topic-institution-facts",
        VectorDocumentType.TopicInstitutionSummary
      )

object ProfileSourceType:
  def fromWire(s: String): Option[ProfileSourceType] = values.find(_.wire == s)

/** An ID with its display name, if the export has one. */
final case class NamedRef(id: String, name: Option[String])

/** A coauthor of a researcher in one window, with the joint publication count of their edge. */
final case class CoauthorRef(
    researcherId: String,
    displayName: Option[String],
    jointPublicationCount: Long
)

/** An author of a work, with the smallest author position seen in the source records. */
final case class AuthorRef(researcherId: String, displayName: Option[String], position: Option[Int])

/** One hop of a benchmark collaboration path (a COAUTHORED_WITH edge in the pair's window). */
final case class PathHop(
    hopIndex: Int,
    fromResearcherId: String,
    toResearcherId: String,
    edgeId: String,
    supportingWorkCount: Option[Long],
    supportingWorkIds: Seq[String]
)

/** What the vector metadata of a document rendered from a source record carries, besides the
  * text hash, text URI, model version and run ID (which the embedding queue and the ingestion
  * driver add). `topicIds` and `institutionIds` hold at most what the source lists; the vector
  * codec applies its own 16-item and 2 KB budget.
  */
final case class VectorFacets(
    documentType: VectorDocumentType,
    entityId: String,
    researcherId: Option[String],
    communityId: Option[String],
    window: TimeWindow,
    topicIds: Seq[String],
    institutionIds: Seq[String],
    sourceDataset: String
)

/** One profile-source record. Every record states the dataset, the Phase 6 export run it was read
  * from, and its window (unwindowed facts use the baseline filing window `1000-2027`).
  */
sealed trait ProfileSource:
  def sourceType: ProfileSourceType
  def schemaVersion: Int
  def sourceDataset: String
  def exportRunId: String
  def entityId: String
  def windowStart: Int
  def windowEnd: Int
  def window: TimeWindow = TimeWindow(windowStart, windowEnd)
  def facets: VectorFacets

  /** Deterministic order inside a shard. */
  def sortKey: (String, Int, Int) = (entityId, windowStart, windowEnd)

/** A researcher in one window: metrics, community, institutions, frequent topics of the works
  * authored in the window, and the strongest coauthors in the window.
  */
final case class ResearcherFacts(
    schemaVersion: Int,
    sourceDataset: String,
    exportRunId: String,
    researcherId: String,
    windowStart: Int,
    windowEnd: Int,
    displayName: Option[String],
    orcid: Option[String],
    publicationCount: Option[Long],
    distinctCoauthorCount: Option[Long],
    totalCoauthorOccurrences: Option[Long],
    averageCoauthorsPerPaper: Option[Double],
    maximumCoauthorsOnOnePaper: Option[Int],
    weightedDegree: Option[Double],
    componentId: Option[String],
    componentSize: Option[Long],
    coreness: Option[Int],
    communityId: Option[String],
    communitySize: Option[Long],
    institutions: Seq[NamedRef],
    topics: Seq[NamedRef],
    topCoauthors: Seq[CoauthorRef],
    coreContractViolation: Boolean
) extends ProfileSource:
  def sourceType: ProfileSourceType = ProfileSourceType.ResearcherFacts
  def entityId: String = researcherId
  def facets: VectorFacets = VectorFacets(
    sourceType.documentType,
    researcherId,
    Some(researcherId),
    communityId,
    window,
    topics.map(_.id),
    institutions.map(_.id),
    sourceDataset
  )

/** An approximate (label propagation) community with at least two members in one window.
  * `communitySize` is the export's size; `membersInSlice` counts the members inside the extracted
  * slice, which the member, topic and institution lists are computed from.
  */
final case class CommunityFacts(
    schemaVersion: Int,
    sourceDataset: String,
    exportRunId: String,
    communityId: String,
    windowStart: Int,
    windowEnd: Int,
    communitySize: Long,
    componentId: Option[String],
    membersInSlice: Long,
    flaggedMembersInSlice: Long,
    topMembers: Seq[NamedRef],
    topics: Seq[NamedRef],
    institutions: Seq[NamedRef]
) extends ProfileSource:
  def sourceType: ProfileSourceType = ProfileSourceType.CommunityFacts
  def entityId: String = communityId
  def facets: VectorFacets = VectorFacets(
    sourceType.documentType,
    communityId,
    None,
    Some(communityId),
    window,
    topics.map(_.id),
    institutions.map(_.id),
    sourceDataset
  )

/** A canonical work. No abstract (the export has none). `citationCount` is always `None` today:
  * the Phase 6 export holds no citation table, and nothing here invents one.
  */
final case class WorkFacts(
    schemaVersion: Int,
    sourceDataset: String,
    exportRunId: String,
    workId: String,
    windowStart: Int,
    windowEnd: Int,
    title: Option[String],
    year: Option[Int],
    venues: Seq[NamedRef],
    topics: Seq[NamedRef],
    authors: Seq[AuthorRef],
    dois: Seq[String],
    sourceRecordCount: Option[Long],
    distinctResearcherCount: Option[Long],
    citationCount: Option[Long]
) extends ProfileSource:
  def sourceType: ProfileSourceType = ProfileSourceType.WorkFacts
  def entityId: String = workId
  def facets: VectorFacets = VectorFacets(
    sourceType.documentType,
    workId,
    None,
    None,
    window,
    topics.map(_.id),
    Nil,
    sourceDataset
  )

/** A benchmark pair and its shortest coauthor path (or why there is none) in one window. */
final case class CollaborationPathFacts(
    schemaVersion: Int,
    sourceDataset: String,
    exportRunId: String,
    pairId: String,
    windowStart: Int,
    windowEnd: Int,
    kind: Option[String],
    source: NamedRef,
    target: NamedRef,
    status: Option[String],
    length: Option[Int],
    sourceComponentId: Option[String],
    targetComponentId: Option[String],
    hops: Seq[PathHop]
) extends ProfileSource:
  def sourceType: ProfileSourceType = ProfileSourceType.CollaborationPathFacts
  def entityId: String = pairId
  def facets: VectorFacets =
    VectorFacets(sourceType.documentType, pairId, None, None, window, Nil, Nil, sourceDataset)

/** A topic or an institution (`subjectKind` is `topic` or `institution`). Counts are computed
  * over the extracted slice and say so in `countScope` (`slice:<label>` or `full`).
  */
final case class TopicInstitutionFacts(
    schemaVersion: Int,
    sourceDataset: String,
    exportRunId: String,
    subjectKind: String,
    subjectId: String,
    windowStart: Int,
    windowEnd: Int,
    name: Option[String],
    parentTopic: Option[NamedRef],
    rorId: Option[String],
    countryCode: Option[String],
    workCount: Option[Long],
    researcherCount: Long,
    firstYear: Option[Int],
    lastYear: Option[Int],
    topResearchers: Seq[NamedRef],
    relatedTopics: Seq[NamedRef],
    countScope: String
) extends ProfileSource:
  def sourceType: ProfileSourceType = ProfileSourceType.TopicInstitutionFacts
  def entityId: String = subjectId
  def facets: VectorFacets =
    val topicIds =
      if subjectKind == TopicInstitutionFacts.Topic then Seq(subjectId) else relatedTopics.map(_.id)
    val instIds = if subjectKind == TopicInstitutionFacts.Institution then Seq(subjectId) else Nil
    VectorFacets(
      sourceType.documentType,
      subjectId,
      None,
      None,
      window,
      topicIds,
      instIds,
      sourceDataset
    )

object TopicInstitutionFacts:
  val Topic = "topic"
  val Institution = "institution"

/** JSON Lines codec of profile-source records (schema version 1). One record per line; every line
  * carries `schemaVersion` and `type`. Optional values are written as `null`; lists are always
  * present (`[]` when empty). Decoding is strict: an unknown type, a missing field, or a mistyped
  * field is an error naming the field.
  */
object ProfileSourceCodec:
  val SchemaVersion: Int = 1

  private def named(n: NamedRef): ujson.Obj =
    ujson.Obj("id" -> n.id, "name" -> opt(n.name)(ujson.Str(_)))
  private def nameds(ns: Seq[NamedRef]): ujson.Arr = ujson.Arr.from(ns.map(named))
  private def num(v: Option[Long]) = opt(v)(x => ujson.Num(x.toDouble))
  private def inum(v: Option[Int]) = opt(v)(x => ujson.Num(x.toDouble))
  private def dbl(v: Option[Double]) = opt(v)(ujson.Num(_))
  private def s(v: Option[String]) = opt(v)(ujson.Str(_))

  def encode(p: ProfileSource): ujson.Obj =
    val head = ujson.Obj(
      "schemaVersion" -> p.schemaVersion,
      "type" -> p.sourceType.wire,
      "sourceDataset" -> p.sourceDataset,
      "exportRunId" -> p.exportRunId
    )
    val body: Seq[(String, ujson.Value)] = p match
      case r: ResearcherFacts =>
        Seq(
          "researcherId" -> r.researcherId,
          "windowStart" -> r.windowStart,
          "windowEnd" -> r.windowEnd,
          "displayName" -> s(r.displayName),
          "orcid" -> s(r.orcid),
          "publicationCount" -> num(r.publicationCount),
          "distinctCoauthorCount" -> num(r.distinctCoauthorCount),
          "totalCoauthorOccurrences" -> num(r.totalCoauthorOccurrences),
          "averageCoauthorsPerPaper" -> dbl(r.averageCoauthorsPerPaper),
          "maximumCoauthorsOnOnePaper" -> inum(r.maximumCoauthorsOnOnePaper),
          "weightedDegree" -> dbl(r.weightedDegree),
          "componentId" -> s(r.componentId),
          "componentSize" -> num(r.componentSize),
          "coreness" -> inum(r.coreness),
          "communityId" -> s(r.communityId),
          "communitySize" -> num(r.communitySize),
          "institutions" -> nameds(r.institutions),
          "topics" -> nameds(r.topics),
          "topCoauthors" -> ujson.Arr.from(
            r.topCoauthors.map(c =>
              ujson.Obj(
                "researcherId" -> c.researcherId,
                "displayName" -> s(c.displayName),
                "jointPublicationCount" -> c.jointPublicationCount.toDouble
              )
            )
          ),
          "coreContractViolation" -> r.coreContractViolation
        )
      case c: CommunityFacts =>
        Seq(
          "communityId" -> c.communityId,
          "windowStart" -> c.windowStart,
          "windowEnd" -> c.windowEnd,
          "communitySize" -> c.communitySize.toDouble,
          "componentId" -> s(c.componentId),
          "membersInSlice" -> c.membersInSlice.toDouble,
          "flaggedMembersInSlice" -> c.flaggedMembersInSlice.toDouble,
          "topMembers" -> nameds(c.topMembers),
          "topics" -> nameds(c.topics),
          "institutions" -> nameds(c.institutions)
        )
      case w: WorkFacts =>
        Seq(
          "workId" -> w.workId,
          "windowStart" -> w.windowStart,
          "windowEnd" -> w.windowEnd,
          "title" -> s(w.title),
          "year" -> inum(w.year),
          "venues" -> nameds(w.venues),
          "topics" -> nameds(w.topics),
          "authors" -> ujson.Arr.from(
            w.authors.map(a =>
              ujson.Obj(
                "researcherId" -> a.researcherId,
                "displayName" -> s(a.displayName),
                "position" -> inum(a.position)
              )
            )
          ),
          "dois" -> strArr(w.dois),
          "sourceRecordCount" -> num(w.sourceRecordCount),
          "distinctResearcherCount" -> num(w.distinctResearcherCount),
          "citationCount" -> num(w.citationCount)
        )
      case p: CollaborationPathFacts =>
        Seq(
          "pairId" -> p.pairId,
          "windowStart" -> p.windowStart,
          "windowEnd" -> p.windowEnd,
          "kind" -> s(p.kind),
          "source" -> named(p.source),
          "target" -> named(p.target),
          "status" -> s(p.status),
          "length" -> inum(p.length),
          "sourceComponentId" -> s(p.sourceComponentId),
          "targetComponentId" -> s(p.targetComponentId),
          "hops" -> ujson.Arr.from(
            p.hops.map(h =>
              ujson.Obj(
                "hopIndex" -> h.hopIndex,
                "fromResearcherId" -> h.fromResearcherId,
                "toResearcherId" -> h.toResearcherId,
                "edgeId" -> h.edgeId,
                "supportingWorkCount" -> num(h.supportingWorkCount),
                "supportingWorkIds" -> strArr(h.supportingWorkIds)
              )
            )
          )
        )
      case t: TopicInstitutionFacts =>
        Seq(
          "subjectKind" -> t.subjectKind,
          "subjectId" -> t.subjectId,
          "windowStart" -> t.windowStart,
          "windowEnd" -> t.windowEnd,
          "name" -> s(t.name),
          "parentTopic" -> opt(t.parentTopic)(named),
          "rorId" -> s(t.rorId),
          "countryCode" -> s(t.countryCode),
          "workCount" -> num(t.workCount),
          "researcherCount" -> t.researcherCount.toDouble,
          "firstYear" -> inum(t.firstYear),
          "lastYear" -> inum(t.lastYear),
          "topResearchers" -> nameds(t.topResearchers),
          "relatedTopics" -> nameds(t.relatedTopics),
          "countScope" -> t.countScope
        )
    body.foreach((k, v) => head(k) = v)
    head

  def line(p: ProfileSource): String = ujson.write(encode(p))

  private def namedRef(f: JsonFields): Option[NamedRef] =
    for id <- f.str("id"); n <- f.optStr("name") yield NamedRef(id, n)

  def decode(v: ujson.Value): Either[List[String], ProfileSource] = JsonFields.decode(v) { f =>
    val sv = f.version("schemaVersion", SchemaVersion)
    val tpe = f.str("type").flatMap { t =>
      val r = ProfileSourceType.fromWire(t)
      if r.isEmpty then f.errors += s"type: unknown '$t'"
      r
    }
    val ds = f.str("sourceDataset")
    val run = f.str("exportRunId")
    val ws = f.int("windowStart")
    val we = f.int("windowEnd")
    for
      v <- sv; t <- tpe; d <- ds; e <- run; a <- ws; b <- we
      rec <- t match
        case ProfileSourceType.ResearcherFacts =>
          for
            id <- f.str("researcherId")
            dn <- f.optStr("displayName")
            or <- f.optStr("orcid")
            pc <- f.optLong("publicationCount")
            dc <- f.optLong("distinctCoauthorCount")
            to <- f.optLong("totalCoauthorOccurrences")
            av <- f.optDouble("averageCoauthorsPerPaper")
            mx <- f.optInt("maximumCoauthorsOnOnePaper")
            wd <- f.optDouble("weightedDegree")
            ci <- f.optStr("componentId")
            cs <- f.optLong("componentSize")
            co <- f.optInt("coreness")
            cm <- f.optStr("communityId")
            cz <- f.optLong("communitySize")
            in <- f.objs("institutions")(namedRef)
            tp <- f.objs("topics")(namedRef)
            ca <- f.objs("topCoauthors")(g =>
              for
                r <- g.str("researcherId"); n <- g.optStr("displayName");
                j <- g.long("jointPublicationCount")
              yield CoauthorRef(r, n, j)
            )
            cv <- f.bool("coreContractViolation")
          yield ResearcherFacts(
            v,
            d,
            e,
            id,
            a,
            b,
            dn,
            or,
            pc,
            dc,
            to,
            av,
            mx,
            wd,
            ci,
            cs,
            co,
            cm,
            cz,
            in,
            tp,
            ca,
            cv
          )
        case ProfileSourceType.CommunityFacts =>
          for
            id <- f.str("communityId")
            sz <- f.long("communitySize")
            ci <- f.optStr("componentId")
            ms <- f.long("membersInSlice")
            fl <- f.long("flaggedMembersInSlice")
            tm <- f.objs("topMembers")(namedRef)
            tp <- f.objs("topics")(namedRef)
            in <- f.objs("institutions")(namedRef)
          yield CommunityFacts(v, d, e, id, a, b, sz, ci, ms, fl, tm, tp, in)
        case ProfileSourceType.WorkFacts =>
          for
            id <- f.str("workId")
            ti <- f.optStr("title")
            yr <- f.optInt("year")
            ve <- f.objs("venues")(namedRef)
            tp <- f.objs("topics")(namedRef)
            au <- f.objs("authors")(g =>
              for
                r <- g.str("researcherId"); n <- g.optStr("displayName");
                p <- g.optInt("position")
              yield AuthorRef(r, n, p)
            )
            doi <- f.strs("dois")
            sr <- f.optLong("sourceRecordCount")
            dr <- f.optLong("distinctResearcherCount")
            cc <- f.optLong("citationCount")
          yield WorkFacts(v, d, e, id, a, b, ti, yr, ve, tp, au, doi, sr, dr, cc)
        case ProfileSourceType.CollaborationPathFacts =>
          for
            id <- f.str("pairId")
            k <- f.optStr("kind")
            src <- f.obj("source")(namedRef)
            tgt <- f.obj("target")(namedRef)
            st <- f.optStr("status")
            ln <- f.optInt("length")
            sc <- f.optStr("sourceComponentId")
            tc <- f.optStr("targetComponentId")
            hs <- f.objs("hops")(g =>
              for
                i <- g.int("hopIndex"); fr <- g.str("fromResearcherId");
                to <- g.str("toResearcherId"); ed <- g.str("edgeId");
                n <- g.optLong("supportingWorkCount"); ws <- g.strs("supportingWorkIds")
              yield PathHop(i, fr, to, ed, n, ws)
            )
          yield CollaborationPathFacts(v, d, e, id, a, b, k, src, tgt, st, ln, sc, tc, hs)
        case ProfileSourceType.TopicInstitutionFacts =>
          for
            kind <- f.str("subjectKind").flatMap { k =>
              if k == TopicInstitutionFacts.Topic || k == TopicInstitutionFacts.Institution then
                Some(k)
              else
                f.errors += s"subjectKind: expected topic or institution, got '$k'"
                None
            }
            id <- f.str("subjectId")
            n <- f.optStr("name")
            parent <- f.optObj("parentTopic")(namedRef)
            ror <- f.optStr("rorId")
            cc <- f.optStr("countryCode")
            wc <- f.optLong("workCount")
            rc <- f.long("researcherCount")
            fy <- f.optInt("firstYear")
            ly <- f.optInt("lastYear")
            tr <- f.objs("topResearchers")(namedRef)
            rt <- f.objs("relatedTopics")(namedRef)
            sc <- f.str("countScope")
          yield TopicInstitutionFacts(
            v,
            d,
            e,
            kind,
            id,
            a,
            b,
            n,
            parent,
            ror,
            cc,
            wc,
            rc,
            fy,
            ly,
            tr,
            rt,
            sc
          )
    yield rec
  }

  def decodeLine(line: String): Either[List[String], ProfileSource] =
    try decode(ujson.read(line))
    catch case scala.util.control.NonFatal(e) => Left(List(s"not JSON: ${e.getMessage}"))

  /** A shard: records sorted by `sortKey`, one per line, each line ending in `\n`. */
  def renderShard(records: Seq[ProfileSource]): Array[Byte] =
    records
      .sortBy(_.sortKey)
      .map(line)
      .mkString("", "\n", if records.isEmpty then "" else "\n")
      .getBytes(UTF_8)

  /** Every record of a shard, and every malformed line by 1-based line number. */
  def parseShard(bytes: Array[Byte]): (Seq[ProfileSource], Seq[(Int, List[String])]) =
    val lines = new String(bytes, UTF_8).split('\n').toVector.zipWithIndex.filter(_._1.nonEmpty)
    val parsed = lines.map((l, i) => (i + 1, decodeLine(l)))
    (
      parsed.collect { case (_, Right(r)) => r },
      parsed.collect { case (n, Left(es)) => (n, es) }
    )
