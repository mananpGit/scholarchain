package scholarchain.rag.semantic

import scholarchain.core.config.EmbeddingConfig
import scholarchain.core.ids.{RunId, StableIds, VectorKey}
import scholarchain.core.model.VectorMetadata
import scholarchain.core.wire.{SchemaVersions, Wire}
import scholarchain.rag.chunk.{Chunk, ChunkedDocument, Chunker, ChunkingPolicy}
import scholarchain.rag.embedding.EmbeddingModelVersion
import scholarchain.rag.render.RenderedDocument

/** One chunk ready to embed: the document it belongs to, the chunk, the model version string that
  * goes into its metadata, and the chunker version that produced it (recorded in provenance, not
  * in the model version).
  */
final case class PreparedChunk(
    document: RenderedDocument,
    chunk: Chunk,
    modelVersion: EmbeddingModelVersion,
    chunkerVersion: String
):
  def templateVersion: String = document.templateVersion

  /** The text to embed (`input_type = document`) and to store at `textUri`. */
  def text: String = chunk.text

  def vectorKey(indexName: String): Either[String, VectorKey] =
    StableIds
      .vectorKey(
        indexName,
        document.documentType,
        document.entityId,
        document.window,
        chunk.ordinal
      )
      .left
      .map(_.toString)

  /** The compact metadata for this chunk, validated by the core contract. `textUri` is where Part B
    * stores `text` in ordinary S3; `runId` is the embedding run.
    */
  def metadata(runId: RunId, textUri: String): Either[String, VectorMetadata] =
    val m = VectorMetadata(
      SchemaVersions.VectorMetadata.current,
      document.documentType,
      document.entityId,
      chunk.ordinal,
      document.researcherId,
      document.window.startYear,
      document.window.endYear,
      document.sourceDataset,
      document.topicIds,
      document.institutionIds,
      document.communityId,
      modelVersion.value,
      chunk.textSha256,
      runId,
      textUri
    )
    Wire.validate(m).left.map(_.map(_.toString).mkString("; "))

/** Rendering output to embeddable chunks: chunk with the policy, then attach the model version
  * from `rag.embedding` and the chunker version.
  */
object SemanticDocuments:
  def prepare(
      doc: RenderedDocument,
      policy: ChunkingPolicy,
      embedding: EmbeddingConfig
  ): Either[String, Seq[PreparedChunk]] =
    Chunker.chunk(doc, policy).flatMap(prepareChunked(_, embedding))

  def prepareChunked(
      chunked: ChunkedDocument,
      embedding: EmbeddingConfig
  ): Either[String, Seq[PreparedChunk]] =
    EmbeddingModelVersion
      .forConfig(embedding)
      .map(v => chunked.chunks.map(PreparedChunk(chunked.document, _, v, chunked.chunkerVersion)))
