package scholarchain.storage.snapshot

import scholarchain.core.ids.{InstitutionId, ResearcherId, RunId, WorkId}
import scholarchain.core.model.TimeWindow
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.ResearcherMetricItem
import scholarchain.storage.ingest.JsonFields
import scholarchain.storage.ingest.JsonFields.{opt, strArr}
import scholarchain.storage.ports.collab.{CommunityRecord, DirectoryEntry, NeighbourCommunity}

import java.nio.charset.StandardCharsets.UTF_8

/** The three record kinds of a collaboration snapshot, one kind per part file. */
enum SnapshotKind(val wire: String):
  case Directory extends SnapshotKind("directory-entry")
  case Community extends SnapshotKind("community")
  case Metric extends SnapshotKind("researcher-metric")

object SnapshotKind:
  def fromWire(s: String): Option[SnapshotKind] = values.find(_.wire == s)

/** One JSON Lines part of a snapshot: its key, record count, byte size and SHA-256. */
final case class SnapshotPart(
    kind: SnapshotKind,
    key: String,
    records: Int,
    bytes: Long,
    sha256: String
)

/** Which researchers the snapshot covers (`subset`: a bounded slice by label and ID hash). */
final case class SnapshotSlice(label: String, researcherCount: Int, idsSha256: String)

/** The manifest of one collaboration snapshot, at
  * `semantic-context/collaboration-snapshot/run-<hex>/snapshot-manifest.json`. The runtime reads
  * it, then every part it lists; each part's size and SHA-256 must match.
  */
final case class SnapshotManifest(
    schemaVersion: Int,
    runId: String,
    stage: String,
    gitCommit: String,
    sourceDataset: String,
    exportRunId: String,
    exportManifestSha256: String,
    inputUris: Seq[String],
    slice: SnapshotSlice,
    windows: Seq[TimeWindow],
    parts: Seq[SnapshotPart],
    counts: Map[String, Int],
    rejectedRecords: Int,
    rejectedUri: Option[String]
):
  def toJson: ujson.Obj = ujson.Obj(
    "schemaVersion" -> schemaVersion,
    "kind" -> SnapshotManifest.Kind,
    "runId" -> runId,
    "stage" -> stage,
    "gitCommit" -> gitCommit,
    "sourceDataset" -> sourceDataset,
    "exportRunId" -> exportRunId,
    "exportManifestSha256" -> exportManifestSha256,
    "inputUris" -> strArr(inputUris),
    "slice" -> ujson.Obj(
      "label" -> slice.label,
      "researcherCount" -> slice.researcherCount,
      "idsSha256" -> slice.idsSha256
    ),
    "windows" -> strArr(windows.map(w => s"${w.startYear}-${w.endYear}")),
    "parts" -> ujson.Arr.from(
      parts.map(p =>
        ujson.Obj(
          "kind" -> p.kind.wire,
          "key" -> p.key,
          "records" -> p.records,
          "bytes" -> ujson.Num(p.bytes.toDouble),
          "sha256" -> p.sha256
        )
      )
    ),
    "counts" -> ujson.Obj.from(counts.toSeq.sorted.map((k, v) => k -> ujson.Num(v))),
    "rejectedRecords" -> rejectedRecords,
    "rejectedUri" -> opt(rejectedUri)(ujson.Str(_))
  )

  def render: Array[Byte] = ujson.write(toJson, indent = 2).getBytes(UTF_8)

object SnapshotManifest:
  val Kind = "collaboration-snapshot-manifest"
  val FileName = "snapshot-manifest.json"

  private def windowOf(s: String): Option[TimeWindow] = s.split('-') match
    case Array(a, b) => a.toIntOption.zip(b.toIntOption).map(TimeWindow(_, _))
    case _ => None

  def parse(bytes: Array[Byte]): Either[StorageError, SnapshotManifest] =
    JsonFields
      .parse(new String(bytes, UTF_8)) { f =>
        for
          v <- f.version("schemaVersion", CollaborationSnapshot.SchemaVersion)
          k <- f.str("kind")
          _ <- if k == Kind then Some(()) else { f.errors += "kind: not a snapshot manifest"; None }
          run <- f.str("runId")
          stage <- f.str("stage")
          commit <- f.str("gitCommit")
          ds <- f.str("sourceDataset")
          ex <- f.str("exportRunId")
          exSha <- f.str("exportManifestSha256")
          in <- f.strs("inputUris")
          slice <- f.obj("slice")(s =>
            for l <- s.str("label"); n <- s.int("researcherCount"); h <- s.str("idsSha256")
            yield SnapshotSlice(l, n, h)
          )
          ws <- f.strs("windows")
          windows = ws.flatMap(windowOf)
          _ <- Option.when(windows.size == ws.size)(()).orElse {
            f.errors += "windows: expected <start>-<end>"; None
          }
          parts <- f.objs("parts")(p =>
            for
              k <- p.str("kind")
              kind <- SnapshotKind.fromWire(k).orElse { p.errors += s"parts: unknown kind"; None }
              key <- p.str("key")
              n <- p.int("records")
              b <- p.long("bytes")
              h <- p.str("sha256")
            yield SnapshotPart(kind, key, n, b, h)
          )
          counts <- f.intMap("counts")
          rej <- f.int("rejectedRecords")
          rejUri <- f.optStr("rejectedUri")
        yield SnapshotManifest(
          v,
          run,
          stage,
          commit,
          ds,
          ex,
          exSha,
          in,
          slice,
          windows,
          parts,
          counts,
          rej,
          rejUri
        )
      }
      .left
      .map(es => StorageError.InvalidRecord("SnapshotManifest", es))

/** JSON codecs of the snapshot records. Each line is one record of the part's kind. Decoding is
  * strict (every field present and typed); the decoded record is then checked with the port
  * record's own `validate`.
  */
object CollaborationSnapshot:
  val SchemaVersion: Int = 1

  def directoryJson(e: DirectoryEntry): ujson.Obj = ujson.Obj(
    "schemaVersion" -> SchemaVersion,
    "researcherId" -> e.researcherId.value,
    "displayName" -> e.displayName,
    "orcid" -> opt(e.orcid)(ujson.Str(_)),
    "anchorSource" -> e.anchorSource,
    "anchorKey" -> e.anchorKey,
    "institutionIds" -> strArr(e.institutionIds.map(_.value)),
    "institutionNames" -> strArr(e.institutionNames),
    "mentionCount" -> ujson.Num(e.mentionCount.toDouble),
    "workCount" -> ujson.Num(e.workCount.toDouble),
    "sourceRunId" -> e.sourceRunId.value
  )

  def communityJson(c: CommunityRecord): ujson.Obj = ujson.Obj(
    "schemaVersion" -> SchemaVersion,
    "communityId" -> c.communityId,
    "windowStart" -> c.window.startYear,
    "windowEnd" -> c.window.endYear,
    "algorithm" -> c.algorithm,
    "size" -> ujson.Num(c.size.toDouble),
    "componentId" -> opt(c.componentId)(ujson.Str(_)),
    "internalEdgeCount" -> opt(c.internalEdgeCount)(n => ujson.Num(n.toDouble)),
    "crossCommunityEdgeCount" -> opt(c.crossCommunityEdgeCount)(n => ujson.Num(n.toDouble)),
    "neighbours" -> ujson.Arr.from(
      c.canonical.neighbours.map(n =>
        ujson.Obj(
          "communityId" -> n.communityId,
          "crossEdgeCount" -> ujson.Num(n.crossEdgeCount.toDouble)
        )
      )
    ),
    "sourceRunId" -> c.sourceRunId.value
  )

  def metricJson(m: ResearcherMetricItem): ujson.Obj = ujson.Obj(
    "schemaVersion" -> SchemaVersion,
    "researcherId" -> m.researcherId.value,
    "windowStart" -> m.window.startYear,
    "windowEnd" -> m.window.endYear,
    "publicationCount" -> ujson.Num(m.publicationCount.toDouble),
    "distinctCoauthorCount" -> ujson.Num(m.distinctCoauthorCount.toDouble),
    "totalCoauthorOccurrences" -> ujson.Num(m.totalCoauthorOccurrences.toDouble),
    "averageCoauthorsPerPaper" -> m.averageCoauthorsPerPaper,
    "maximumCoauthorsOnOnePaper" -> m.maximumCoauthorsOnOnePaper,
    "maximumTeamWorkCount" -> ujson.Num(m.maximumTeamWorkCount.toDouble),
    "maximumTeamWorkIds" -> strArr(m.maximumTeamWorkIds.map(_.value)),
    "maximumTeamWorksUri" -> opt(m.maximumTeamWorksUri)(ujson.Str(_)),
    "weightedDegree" -> m.weightedDegree,
    "componentId" -> m.componentId,
    "componentSize" -> ujson.Num(m.componentSize.toDouble),
    "coreness" -> opt(m.coreness)(ujson.Num(_)),
    "communityId" -> opt(m.communityId)(ujson.Str(_)),
    "coreContractViolation" -> m.coreContractViolation,
    "flaggedResearcherCount" -> ujson.Num(m.flaggedResearcherCount.toDouble),
    "sourceRunId" -> m.sourceRunId.value,
    "dataVersion" -> ujson.Num(m.dataVersion.toDouble)
  )

  private def parsed[A](
      f: JsonFields,
      field: String,
      v: Option[String],
      p: String => Either[scholarchain.core.CoreError, A]
  ): Option[A] =
    v.flatMap(s =>
      p(s) match
        case Right(a) => Some(a)
        case Left(e) => f.errors += s"$field: $e"; None
    )

  private def checked[A](f: JsonFields, a: A, errors: List[String]): Option[A] =
    if errors.isEmpty then Some(a)
    else
      f.errors ++= errors
      None

  def directory(f: JsonFields): Option[DirectoryEntry] =
    for
      _ <- f.version("schemaVersion", SchemaVersion)
      r <- parsed(f, "researcherId", f.str("researcherId"), ResearcherId.parse)
      name <- f.str("displayName")
      orcid <- f.optStr("orcid")
      as <- f.str("anchorSource")
      ak <- f.str("anchorKey")
      ids <- f.strs("institutionIds")
      instIds <- ids.foldLeft(Option(Vector.empty[InstitutionId]))((acc, s) =>
        acc.flatMap(v => parsed(f, "institutionIds", Some(s), InstitutionId.parse).map(v :+ _))
      )
      names <- f.strs("institutionNames")
      mentions <- f.long("mentionCount")
      works <- f.long("workCount")
      run <- parsed(f, "sourceRunId", f.str("sourceRunId"), RunId.parse)
      e = DirectoryEntry(r, name, orcid, as, ak, instIds, names, mentions, works, run)
      ok <- checked(f, e, e.validate)
    yield ok

  def community(f: JsonFields): Option[CommunityRecord] =
    for
      _ <- f.version("schemaVersion", SchemaVersion)
      id <- f.str("communityId")
      s <- f.int("windowStart")
      e <- f.int("windowEnd")
      alg <- f.str("algorithm")
      size <- f.long("size")
      comp <- f.optStr("componentId")
      internal <- f.optLong("internalEdgeCount")
      cross <- f.optLong("crossCommunityEdgeCount")
      ns <- f.objs("neighbours")(n =>
        for c <- n.str("communityId"); k <- n.long("crossEdgeCount")
        yield NeighbourCommunity(c, k)
      )
      run <- parsed(f, "sourceRunId", f.str("sourceRunId"), RunId.parse)
      c = CommunityRecord(id, TimeWindow(s, e), alg, size, comp, internal, cross, ns, run).canonical
      ok <- checked(f, c, c.validate)
    yield ok

  def metric(f: JsonFields): Option[ResearcherMetricItem] =
    for
      _ <- f.version("schemaVersion", SchemaVersion)
      r <- parsed(f, "researcherId", f.str("researcherId"), ResearcherId.parse)
      s <- f.int("windowStart")
      e <- f.int("windowEnd")
      pubs <- f.long("publicationCount")
      distinct <- f.long("distinctCoauthorCount")
      total <- f.long("totalCoauthorOccurrences")
      avg <- f
        .optDouble("averageCoauthorsPerPaper")
        .flatMap(_.orElse {
          f.errors += "averageCoauthorsPerPaper: missing"; None
        })
      maxOn <- f.int("maximumCoauthorsOnOnePaper")
      maxTeam <- f.long("maximumTeamWorkCount")
      ids <- f.strs("maximumTeamWorkIds")
      works <- ids.foldLeft(Option(Vector.empty[WorkId]))((acc, x) =>
        acc.flatMap(v => parsed(f, "maximumTeamWorkIds", Some(x), WorkId.parse).map(v :+ _))
      )
      teamUri <- f.optStr("maximumTeamWorksUri")
      weighted <- f
        .optDouble("weightedDegree")
        .flatMap(_.orElse {
          f.errors += "weightedDegree: missing"; None
        })
      comp <- f.str("componentId")
      compSize <- f.long("componentSize")
      core <- f.optInt("coreness")
      community <- f.optStr("communityId")
      violation <- f.bool("coreContractViolation")
      flagged <- f.long("flaggedResearcherCount")
      run <- parsed(f, "sourceRunId", f.str("sourceRunId"), RunId.parse)
      dv <- f.long("dataVersion")
      m = ResearcherMetricItem(
        r,
        TimeWindow(s, e),
        pubs,
        distinct,
        total,
        avg,
        maxOn,
        maxTeam,
        works,
        teamUri,
        weighted,
        comp,
        compSize,
        core,
        community,
        violation,
        flagged,
        run,
        dv
      )
      ok <- checked(f, m, m.validate)
    yield ok

  /** One part's bytes: one compact JSON object per line, each line ending in `\n`. */
  def renderPart(lines: Seq[ujson.Obj]): Array[Byte] =
    lines.map(o => ujson.write(o) + "\n").mkString.getBytes(UTF_8)
