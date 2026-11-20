package scholarchain.rag.embedding

import scholarchain.core.config.EmbeddingConfig
import scholarchain.core.ids.Normalization

/** The embedding model version stored in `VectorMetadata.embeddingModelVersion`.
  *
  * Wire form: `provider:modelId:dimension`, for example `voyage:voyage-4-lite:1024`. It names only
  * the model that produced the vector, so one embedder serves every index of a run (Phase 8
  * orchestrator decision 1). Storage skips a vector only when its text hash, this string and its
  * facets are all unchanged, so changing the provider, model or output dimension forces a re-embed.
  *
  * Template and chunker versions are not part of it: a layout or chunking change changes the text
  * and therefore `textSha256`, which already forces a re-embed. They are recorded as the queue's
  * renderer version and in provenance instead ([[scholarchain.rag.ingest.RendererVersion]]).
  *
  * Provider, model and dimension come from core [[EmbeddingConfig]] (`rag.embedding.*`).
  */
final case class EmbeddingModelVersion private (provider: String, modelId: String, dimension: Int):
  def value: String = Seq(provider, modelId, dimension.toString).mkString(":")

  override def toString: String = value

object EmbeddingModelVersion:
  private val PartRule = "^[A-Za-z0-9._-]+$".r

  def of(provider: String, modelId: String, dimension: Int): Either[String, EmbeddingModelVersion] =
    val bad = Seq("provider" -> provider, "modelId" -> modelId).collect {
      case (f, v) if v == null || !PartRule.matches(v) =>
        s"$f must match ${PartRule.regex} (no ':' or spaces)"
    }
    val dim = if dimension > 0 then Nil else List(s"dimension must be > 0, was $dimension")
    val problems = bad ++ dim
    if problems.nonEmpty then Left(problems.mkString("; "))
    else
      val v = EmbeddingModelVersion(provider, modelId, dimension)
      Normalization.token("embeddingModelVersion", v.value).left.map(_.toString).map(_ => v)

  def forConfig(config: EmbeddingConfig): Either[String, EmbeddingModelVersion] =
    of(config.provider.wire, config.modelId, config.dimension)

  /** Splits a stored wire value back into its parts. */
  def parse(s: String): Either[String, EmbeddingModelVersion] =
    s.split(":", -1).toSeq match
      case Seq(p, m, d) =>
        d.toIntOption.toRight(s"dimension is not an integer: $d").flatMap(of(p, m, _))
      case _ => Left("expected provider:model:dimension")
