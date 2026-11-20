package scholarchain.rag.smoke

import scholarchain.core.config.S3VectorsConfig
import scholarchain.core.ids.{StableHash, StableIds}
import scholarchain.core.model.{VectorDocumentType, VectorMetadata}
import scholarchain.rag.embedding.{Embedder, InputType}
import scholarchain.storage.StorageError
import scholarchain.storage.ports.{MetadataFilter, ObjectStore, VectorStore}
import scholarchain.storage.retry.MonotonicClock
import scholarchain.storage.vectors.{LatencySummary, QueryLatencySampler, VectorCount}

import java.nio.charset.StandardCharsets.UTF_8

enum SmokeStatus(val wire: String):
  case Passed extends SmokeStatus("passed")
  case Failed extends SmokeStatus("failed")
  case Skipped extends SmokeStatus("skipped")

/** The outcome of one live smoke query. `rank` is 1-based; `expected` lists the entity IDs that
  * count as a hit. Never holds document text.
  */
final case class SmokeQueryResult(
    id: String,
    kind: SmokeKind,
    index: String,
    anchor: Option[String],
    expected: Seq[String],
    rank: Option[Int],
    maxRank: Int,
    status: SmokeStatus,
    reason: String,
    confirmInSubset: Boolean,
    topEntities: Seq[String]
)

/** The vector count of one index. `complete = false` means paging stopped at its bound, so
  * `counted` is only a lower bound; `error` is set when the count could not be taken.
  */
final case class IndexCount(
    index: String,
    counted: Option[Long],
    pages: Option[Int],
    complete: Boolean,
    error: Option[String]
):
  def toJson: ujson.Obj = ujson.Obj(
    "index" -> index,
    "counted" -> counted.fold[ujson.Value](ujson.Null)(n => ujson.Num(n.toDouble)),
    "pages" -> pages.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
    "complete" -> complete,
    "lowerBoundOnly" -> (counted.isDefined && !complete),
    "error" -> error.fold[ujson.Value](ujson.Null)(ujson.Str(_))
  )

final case class SmokeReport(
    results: Seq[SmokeQueryResult],
    latency: Seq[LatencySummary],
    latencyErrors: Seq[String],
    indexCounts: Seq[IndexCount]
):
  def passed: Int = results.count(_.status == SmokeStatus.Passed)
  def failed: Int = results.count(_.status == SmokeStatus.Failed)
  def skipped: Int = results.count(_.status == SmokeStatus.Skipped)

  def toJson(modelVersion: String): ujson.Obj = ujson.Obj(
    "kind" -> "scholarchain-semantic-smoke-report",
    "embeddingModelVersion" -> modelVersion,
    "passed" -> passed,
    "failed" -> failed,
    "skipped" -> skipped,
    "queries" -> ujson.Arr.from(
      results.map(r =>
        ujson.Obj(
          "id" -> r.id,
          "kind" -> r.kind.wire,
          "index" -> r.index,
          "anchor" -> r.anchor.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
          "expected" -> ujson.Arr.from(r.expected.map(ujson.Str(_))),
          "rank" -> r.rank.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
          "maxRank" -> r.maxRank,
          "status" -> r.status.wire,
          "reason" -> r.reason,
          "confirmInSubset" -> r.confirmInSubset,
          "topEntities" -> ujson.Arr.from(r.topEntities.map(ujson.Str(_)))
        )
      )
    ),
    "latency" -> ujson.Arr.from(latency.map(_.toJson)),
    "latencyErrors" -> ujson.Arr.from(latencyErrors.map(ujson.Str(_))),
    "indexCounts" -> ujson.Arr.from(indexCounts.map(_.toJson)),
    "indexCountsComplete" -> indexCounts.forall(c => c.complete && c.error.isEmpty)
  )

/** Runs the live smoke queries of [[LiveSmokeSpec]] against stored vectors, and samples query
  * latency per index with storage's [[QueryLatencySampler]].
  *
  * Per query: read the anchor's chunk-0 vector (GetVectors with metadata), fetch its text through
  * `textUri` and check it against `textSha256`, embed that text with `input_type = query`, query
  * the target index restricted to the query's window, and find the first hit whose entity is
  * expected (the anchor itself, the anchor's community, or one of the anchor's topics).
  * A query whose anchor prefix is unresolved, or whose anchor has no community or topic to look
  * for, is skipped with the reason; it is never counted as passed.
  *
  * Index counts: every configured index is counted with `countVectors` (storage's bounded,
  * read-only `ListVectors` paging). An incomplete count is reported as a lower bound, and a
  * failed count as an error; neither is presented as a total.
  */
object SemanticSmoke:
  val MaxLatencySamples: Int = QueryLatencySampler.MaxQueries

  def countIndexes(
      config: S3VectorsConfig,
      countVectors: String => Either[StorageError, VectorCount]
  ): Seq[IndexCount] =
    VectorDocumentType.values.toSeq.map(config.indexFor).map { index =>
      countVectors(index) match
        case Right(c) => IndexCount(index, Some(c.counted), Some(c.pages), c.complete, None)
        case Left(e) => IndexCount(index, None, None, complete = false, Some(e.describe.take(300)))
    }

  def windowFilter(q: LiveSmokeQuery): MetadataFilter =
    MetadataFilter.And(
      Seq(
        MetadataFilter.EqNum("windowStart", q.window.startYear.toLong),
        MetadataFilter.EqNum("windowEnd", q.window.endYear.toLong)
      )
    )

  private final case class Prepared(result: SmokeQueryResult, vector: Option[Array[Float]])

  def run(
      spec: LiveSmokeSpec,
      resolutions: Map[String, String],
      objects: ObjectStore,
      vectors: VectorStore,
      config: S3VectorsConfig,
      embedder: Embedder,
      latencySamples: Int,
      countVectors: String => Either[StorageError, VectorCount],
      clock: MonotonicClock = MonotonicClock.system
  ): SmokeReport =
    val prepared =
      spec.queries.map(q => one(q, spec.topK, resolutions, objects, vectors, config, embedder))
    val byIndex = prepared
      .flatMap(p => p.vector.map(v => p.result.index -> v))
      .groupBy(_._1)
      .toSeq
      .sortBy(_._1)
    val n = math.max(1, math.min(latencySamples, MaxLatencySamples))
    val sampled = byIndex.map { (index, vs) =>
      val queries = Iterator.continually(vs.map(_._2)).flatten.take(n).toSeq
      QueryLatencySampler.sample(vectors, index, queries, spec.topK, None, clock)
    }
    SmokeReport(
      prepared.map(_.result),
      sampled.collect { case Right(s) => s },
      sampled.collect { case Left(e) => e.describe },
      countIndexes(config, countVectors)
    )

  private def one(
      q: LiveSmokeQuery,
      topK: Int,
      resolutions: Map[String, String],
      objects: ObjectStore,
      vectors: VectorStore,
      config: S3VectorsConfig,
      embedder: Embedder
  ): Prepared =
    val index = config.indexFor(q.index)
    val anchorIndex = config.indexFor(q.anchorIndex)
    def result(
        anchor: Option[String],
        expected: Seq[String],
        rank: Option[Int],
        status: SmokeStatus,
        reason: String,
        top: Seq[String] = Nil
    ) =
      SmokeQueryResult(
        q.id,
        q.kind,
        index,
        anchor,
        expected,
        rank,
        q.maxRank,
        status,
        reason,
        q.confirmInSubset,
        top
      )
    val anchor: Either[String, String] = q.anchor match
      case Anchor.Exact(id) => Right(id.value)
      case Anchor.Prefix(p) =>
        resolutions.get(p) match
          case Some(full) if full.startsWith(p) => Right(full)
          case Some(full) => Left(s"resolution $full does not start with prefix $p")
          case None => Left(s"anchor-prefix $p is not resolved (pass --resolve $p=<full id>)")
    anchor match
      case Left(why) => Prepared(result(None, Nil, None, SmokeStatus.Skipped, why), None)
      case Right(anchorId) =>
        val attempt = for
          key <- StableIds
            .vectorKey(anchorIndex, q.anchorIndex, anchorId, q.window, 0)
            .left
            .map(e => s"anchor vector key: $e")
          stored <- vectors.get(anchorIndex, Seq(key)).left.map(e => s"GetVectors: ${e.describe}")
          meta <- stored.headOption
            .toRight(
              s"anchor vector $anchorId not found in $anchorIndex for ${q.window.startYear}-${q.window.endYear}"
            )
            .flatMap(_.metadata.left.map(rs => s"anchor metadata malformed: ${rs.mkString("; ")}"))
          text <- textOf(objects, meta)
          vector <- embedder
            .embed(Seq(text), InputType.Query)
            .map(_.vectors.head)
            .left
            .map(e => s"query embedding: ${e.message}")
        yield (meta, vector)
        attempt match
          case Left(why) =>
            Prepared(result(Some(anchorId), Nil, None, SmokeStatus.Failed, why), None)
          case Right((meta, vector)) =>
            val expected: Seq[String] = (q.kind, q.resolve) match
              case (SmokeKind.SelfRetrieval, _) => Seq(anchorId)
              case (_, Some(Resolve.CommunityOfAnchor)) => meta.communityId.toSeq
              case (_, Some(Resolve.TopicOfAnchor)) => meta.topicIds.map(_.value)
              case _ => Nil
            if expected.isEmpty then
              val why =
                q.resolve.fold("nothing to expect")(r => s"anchor has no value for ${r.wire}")
              Prepared(result(Some(anchorId), Nil, None, SmokeStatus.Skipped, why), Some(vector))
            else
              vectors.query(index, vector, topK, Some(windowFilter(q))) match
                case Left(e) =>
                  Prepared(
                    result(
                      Some(anchorId),
                      expected,
                      None,
                      SmokeStatus.Failed,
                      s"query: ${e.describe}"
                    ),
                    Some(vector)
                  )
                case Right(hits) =>
                  val entities = hits.map(_.metadata.fold(_ => "<malformed>", _.entityId))
                  val rank = entities.indexWhere(expected.contains) match
                    case -1 => None
                    case i => Some(i + 1)
                  val ok = rank.exists(_ <= q.maxRank)
                  val why = rank match
                    case Some(r) if ok => s"expected entity at rank $r"
                    case Some(r) => s"expected entity at rank $r, above max-rank ${q.maxRank}"
                    case None => s"expected entity not in the top $topK"
                  Prepared(
                    result(
                      Some(anchorId),
                      expected,
                      rank,
                      if ok then SmokeStatus.Passed else SmokeStatus.Failed,
                      why,
                      entities.take(topK)
                    ),
                    Some(vector)
                  )

  /** The stored text of a vector, checked against its `textSha256`. */
  def textOf(objects: ObjectStore, m: VectorMetadata): Either[String, String] =
    for
      key <- objects
        .keyOf(m.textUri)
        .toRight(s"textUri ${m.textUri} is not in bucket ${objects.bucket}")
      bytes <- objects
        .get(key)
        .left
        .map(_.describe)
        .flatMap(_.toRight(s"text object $key is missing"))
      text = new String(bytes, UTF_8)
      _ <- Either.cond(
        StableHash.textSha256(text) == m.textSha256,
        (),
        s"text at ${m.textUri} does not match textSha256"
      )
    yield text
