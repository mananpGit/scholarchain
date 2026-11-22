package scholarchain.services.app

import scholarchain.core.ids.EvidenceId
import scholarchain.rag.workflow.{Evidence, EvidenceBundleView, EvidenceKind, FactValue}
import scholarchain.services.api.{ApiError, ErrorCode}

/** Evidence items of answered queries, by evidence ID (in memory, this instance only).
  *
  * The workflow builds every evidence item from the stores while it answers and returns it in
  * its bundle; there is no evidence store on the request path. This index keeps the items of
  * succeeded jobs for `retentionMillis` (the idempotency TTL) and at most `maxItems` items
  * (oldest dropped first). An evidence ID is a content hash, so the same fact read by two
  * queries is one item that lists both bundles.
  */
final class EvidenceIndex(maxItems: Int, retentionMillis: Long, clock: ServiceClock):
  final case class Entry(evidence: Evidence, bundleIds: Vector[String], queryIds: Vector[String])
  private final case class Rec(entry: Entry, at: Long)
  private val items = scala.collection.mutable.LinkedHashMap.empty[String, Rec]

  def size: Int = synchronized(items.size)

  def add(queryId: String, bundle: EvidenceBundleView): Unit = synchronized {
    val now = clock.monotonicMillis()
    bundle.all.foreach { e =>
      val id = e.evidenceId.value
      val prev = items.remove(id).map(_.entry)
      val entry = prev match
        case Some(p) =>
          p.copy(
            bundleIds = (p.bundleIds :+ bundle.bundleId.value).distinct.takeRight(20),
            queryIds = (p.queryIds :+ queryId).distinct.takeRight(20)
          )
        case None => Entry(e, Vector(bundle.bundleId.value), Vector(queryId))
      items.update(id, Rec(entry, now))
    }
    while items.size > maxItems do items.remove(items.head._1)
  }

  def get(id: String): Option[Entry] = synchronized {
    val now = clock.monotonicMillis()
    items.filterInPlace((_, r) => now - r.at <= retentionMillis)
    items.get(id).map(_.entry)
  }

/** `GET /v1/evidence/{evidenceId}` (`scholarchain-evidence.v1`): provenance, the source record,
  * the source URI, the graph path or text pointer, and compact supporting content. Stored names
  * and titles are screened and excerpts hidden by [[DisplayPolicy]] unless opted in.
  */
final class EvidenceService(index: EvidenceIndex):
  val SchemaVersion: String = "scholarchain-evidence.v1"

  /** Facts are capped so one item cannot produce an oversized body. */
  val MaxFacts: Int = 40

  def lookup(rawId: String, requested: Boolean, enabled: Boolean): Either[ApiError, ujson.Obj] =
    EvidenceId.parse(rawId) match
      case Left(_) =>
        Left(ApiError(ErrorCode.InvalidId, "the evidence ID must have the shape evd:<32 hex>"))
      case Right(id) =>
        index.get(id.value) match
          case None =>
            Left(
              ApiError(
                ErrorCode.EvidenceNotFound,
                "no evidence with this ID is held; evidence is kept for queries answered by " +
                  "this service within the retention period"
              )
            )
          case Some(entry) => Right(render(entry, requested, enabled))

  private def render(entry: index.Entry, requested: Boolean, enabled: Boolean): ujson.Obj =
    val exposeExcerpts = requested && enabled
    val e = entry.evidence
    val r = DisplayPolicy.Report()
    val item = e.toJson
    DisplayPolicy.evidenceItem(item, exposeExcerpts, r)
    val facts = item.value.get("facts") match
      case Some(o: ujson.Obj) => ujson.Obj.from(o.value.take(MaxFacts))
      case _ => ujson.Obj()
    val pathKinds = Set(EvidenceKind.Path, EvidenceKind.PathSearch, EvidenceKind.Coauthorship)
    val graphPath =
      if !pathKinds(e.kind) then ujson.Null
      else
        def ids(k: String): ujson.Value = e.fact(k) match
          case Some(FactValue.Ids(xs)) => ujson.Arr.from(xs.map(ujson.Str(_)))
          case Some(FactValue.Txt(x)) => ujson.Arr(x)
          case _ => ujson.Null
        ujson.Obj(
          "nodeIds" -> (e.fact("nodeIds") match
            case Some(_) => ids("nodeIds")
            case None =>
              ujson.Arr.from(
                Seq("researcherId", "coauthorId", "fromId", "toId")
                  .flatMap(k => e.fact(k).collect { case FactValue.Txt(x) => x })
                  .distinct
                  .map(ujson.Str(_))
              )),
          "edgeIds" -> ids("edgeId"),
          "pathLength" -> e.fact("pathLength").fold[ujson.Value](ujson.Null)(_.toJson)
        )
    val textPointer =
      if e.kind != EvidenceKind.SemanticContext then ujson.Null
      else
        def txt(k: String): ujson.Value =
          e.fact(k).collect { case FactValue.Txt(x) => ujson.Str(x) }.getOrElse(ujson.Null)
        ujson.Obj(
          "textPath" -> e.pointer
            .flatMap(SourcePaths.logical)
            .fold[ujson.Value](ujson.Null)(ujson.Str(_)),
          "vectorIndex" -> txt("index"),
          "vectorKey" -> txt("vectorKey"),
          "documentType" -> txt("documentType"),
          "embeddingModelVersion" -> txt("embeddingModelVersion")
        )
    ujson.Obj(
      "schemaVersion" -> SchemaVersion,
      "evidenceId" -> e.evidenceId.value,
      "kind" -> e.kind.wire,
      "class" -> e.cls.wire,
      "subjects" -> ujson.Arr.from(e.subjects.map(ujson.Str(_))),
      "window" -> item("window"),
      "provenance" -> ujson.Obj(
        "sourceRunId" -> item("sourceRunId"),
        "metricVersion" -> item("metricVersion"),
        "sourceRecordIds" -> item("sourceRecordIds"),
        "bundleIds" -> ujson.Arr.from(entry.bundleIds.map(ujson.Str(_))),
        "queryIds" -> ujson.Arr.from(entry.queryIds.map(ujson.Str(_)))
      ),
      "sourceRecord" -> e.sourceRecordIds.headOption.fold[ujson.Value](ujson.Null)(ref =>
        ujson.Obj("id" -> ref.value, "kind" -> ref.value.takeWhile(_ != ':'))
      ),
      // A logical, bucket-free path (review m8): never a raw s3:// URI.
      "sourcePath" -> e.pointer
        .flatMap(SourcePaths.logical)
        .fold[ujson.Value](ujson.Null)(
          ujson.Str(_)
        ),
      "graphPath" -> graphPath,
      "textPointer" -> textPointer,
      "content" -> ujson.Obj(
        "statement" -> item("statement"),
        "facts" -> facts,
        "score" -> item("score"),
        "excerpt" -> item.value.getOrElse("excerpt", ujson.Null),
        "excerptStatus" -> item.value.getOrElse("excerptStatus", ujson.Null),
        "excerptLabel" -> item.value.getOrElse("excerptLabel", ujson.Null)
      ),
      "display" -> r.toJson(exposeExcerpts, requested, enabled)
    )
