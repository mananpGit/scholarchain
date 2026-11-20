package scholarchain.rag.ingest

import scholarchain.core.model.VectorDocumentType
import scholarchain.rag.chunk.{Chunker, ChunkingPolicy}
import scholarchain.rag.render.{RenderedDocument as RagDocument, Template}
import scholarchain.storage.StorageError
import scholarchain.storage.ingest.{
  ProfileSource,
  ProfileSourceManifest,
  ProfileSourceStore,
  ProfileSourceType,
  RenderedDocument,
  VectorFacets
}

/** The renderer version of an ingestion: the template tokens of the selected source types, the
  * chunker version and the abstract policy. It goes into `EnqueueRequest.rendererVersion` (and so
  * into the queue run ID and its provenance), not into the embedding model version (orchestrator
  * decision 1).
  *
  * The prefix versions the render pass itself (which records become documents), separately from
  * the template layouts: `v2` (Phase 8 review) refuses a duplicate source record for an entity and
  * window already rendered and accounts every record read; `v1` let the queue collapse it.
  */
object RendererVersion:
  val Prefix: String = "rag-render.v2"

  /** The template each source type renders with in this ingestion. */
  def templateOf(t: ProfileSourceType): Template = t match
    case ProfileSourceType.ResearcherFacts => Template.ResearcherProfile
    case ProfileSourceType.CommunityFacts => Template.CollaborationCommunity
    case ProfileSourceType.WorkFacts => Template.PaperSummary
    case ProfileSourceType.CollaborationPathFacts => Template.CollaborationPath
    case ProfileSourceType.TopicInstitutionFacts => Template.TopicInstitutionSummary

  /** Every template here is generated, so every document is a single chunk. */
  def chunkerVersion(types: Seq[ProfileSourceType], policy: ChunkingPolicy): String =
    if types.forall(t => templateOf(t).generated) then ChunkingPolicy.SingleChunkVersion
    else policy.version

  def of(types: Seq[ProfileSourceType], policy: ChunkingPolicy): String =
    val ordered = ProfileSourceType.values.toSeq.filter(types.contains)
    (Seq(Prefix) ++ ordered.map(templateOf(_).token) ++
      Seq(chunkerVersion(ordered, policy), "abstracts-disabled")).mkString("+")

/** Counts of one source type (one vector index) in a render pass.
  *
  *   - `sourceRecords`: records read from the profile-source shards;
  *   - `refused`: records that could not be mapped or rendered (with reasons in the outcome);
  *   - `notMeaningful`: records rendered but not embedded ([[ProfileSourceFacts.meaningful]]);
  *   - `units`: chunks queued for embedding (the meaningful units);
  *   - `renderedRecords`: records that produced those chunks.
  *
  * Every record read is in exactly one bucket: `sourceRecords = renderedRecords + refused +
  * notMeaningful` (a duplicate record for an entity and window already rendered is refused).
  */
final case class TypeCounts(
    sourceType: ProfileSourceType,
    documentType: VectorDocumentType,
    index: String,
    sourceRecords: Int,
    refused: Int,
    notMeaningful: Int,
    units: Int,
    renderedRecords: Int = 0
)

/** A record that produced no document, by type, entity and window. Never holds text. */
final case class RenderRefusal(
    sourceType: ProfileSourceType,
    entityId: String,
    window: String,
    reasons: List[String]
)

final case class RenderOutcome(
    documents: Seq[RenderedDocument],
    counts: Seq[TypeCounts],
    refusals: Seq[RenderRefusal]
):
  def units: Int = counts.map(_.units).sum
  def sourceRecords: Long = counts.map(_.sourceRecords.toLong).sum

  /** Refusals as storage's upstream rejections (`stage = render` in rejected-records.jsonl). The
    * window is part of the entity ID (`<entity>/<start>-<end>`, the form of a source URI
    * fragment), so each line names the exact record; reasons are bounded and hold no text.
    */
  def upstreamRejections: Seq[scholarchain.storage.ingest.UpstreamRejection] =
    refusals.map(r =>
      scholarchain.storage.ingest.UpstreamRejection(
        s"${r.entityId}/${r.window}",
        r.sourceType.wire,
        (if r.reasons.isEmpty then List("refused") else r.reasons).take(10).map(_.take(300))
      )
    )

  /** Not-meaningful counts by source type wire name, for every selected type. */
  def notMeaningfulByType: Map[String, Long] =
    counts.map(c => c.sourceType.wire -> c.notMeaningful.toLong).toMap

/** Reads the selected profile-source shards and renders them into storage's
  * [[scholarchain.storage.ingest.RenderedDocument]] (facets, chunk ordinal, text, source URI).
  * rag's own [[scholarchain.rag.render.RenderedDocument]] stays internal: its text, entity and
  * facets are copied onto storage's type, which the embedding queue accepts.
  */
object SemanticRender:

  /** `<shard uri>#<type>/<entity>/<start>-<end>`: the exact record a document was rendered from. */
  def sourceUri(shardUri: String, p: ProfileSource): String =
    s"$shardUri#${p.sourceType.wire}/${p.entityId}/${p.windowStart}-${p.windowEnd}"

  def facets(d: RagDocument): VectorFacets =
    VectorFacets(
      d.documentType,
      d.entityId,
      d.researcherId.map(_.value),
      d.communityId,
      d.window,
      d.topicIds.map(_.value),
      d.institutionIds.map(_.value),
      d.sourceDataset
    )

  /** Renders and chunks one record into storage documents. */
  def documents(
      p: ProfileSource,
      shardUri: String,
      policy: ChunkingPolicy
  ): Either[List[String], Seq[RenderedDocument]] =
    for
      doc <- ProfileSourceFacts.render(p)
      chunked <- Chunker.chunk(doc, policy).left.map(List(_))
    yield chunked.chunks.map(c =>
      RenderedDocument(facets(doc), c.ordinal, c.text, sourceUri(shardUri, p))
    )

  def run(
      store: ProfileSourceStore,
      manifest: ProfileSourceManifest,
      types: Seq[ProfileSourceType],
      indexOf: VectorDocumentType => String,
      policy: ChunkingPolicy = ChunkingPolicy.Default
  ): Either[StorageError, RenderOutcome] =
    val ordered = ProfileSourceType.values.toSeq.filter(types.contains)
    ordered
      .foldLeft[
        Either[StorageError, (Vector[RenderedDocument], Vector[TypeCounts], Vector[RenderRefusal])]
      ](
        Right((Vector.empty, Vector.empty, Vector.empty))
      ) { case (acc, t) =>
        acc.flatMap { (docs, counts, refusals) =>
          manifest
            .shardsOf(t)
            .foldLeft[Either[StorageError, Vector[(String, ProfileSource)]]](Right(Vector.empty)) {
              (a, s) => a.flatMap(v => store.shard(s).map(rs => v ++ rs.map(s.uri -> _)))
            }
            .map { records =>
              val out = Vector.newBuilder[RenderedDocument]
              val refused = Vector.newBuilder[RenderRefusal]
              var notMeaningful = 0
              var rendered = 0
              val seen = scala.collection.mutable.HashSet.empty[(String, Int, Int)]
              records.foreach { (uri, p) =>
                val window = s"${p.windowStart}-${p.windowEnd}"
                documents(p, uri, policy) match
                  case Left(reasons) => refused += RenderRefusal(t, p.entityId, window, reasons)
                  case Right(_) if !ProfileSourceFacts.meaningful(p) => notMeaningful += 1
                  case Right(_) if !seen.add((p.entityId, p.windowStart, p.windowEnd)) =>
                    // A second record for the same entity and window would become the same
                    // vector; it is accounted as a refusal, never silently merged.
                    refused += RenderRefusal(
                      t,
                      p.entityId,
                      window,
                      List(s"duplicate source record: ${t.wire} $window was already rendered")
                    )
                  case Right(ds) =>
                    rendered += 1
                    out ++= ds
              }
              val ds = out.result()
              val rs = refused.result()
              (
                docs ++ ds,
                counts :+ TypeCounts(
                  t,
                  t.documentType,
                  indexOf(t.documentType),
                  records.size,
                  rs.size,
                  notMeaningful,
                  ds.size,
                  rendered
                ),
                refusals ++ rs
              )
            }
        }
      }
      .map((d, c, r) => RenderOutcome(d, c, r))
