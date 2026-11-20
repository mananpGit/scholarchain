package scholarchain.rag.ingest

import scholarchain.rag.chunk.TokenEstimate
import scholarchain.rag.embedding.{
  Embedder,
  EmbeddingError as RagError,
  EmbeddingModelVersion,
  InputType,
  VoyageClientConfig
}
import scholarchain.storage.ports.{EmbeddingError, TextEmbedder}

import scala.collection.mutable

/** storage's [[TextEmbedder]] port on rag's Voyage client, always with `input_type = document`.
  *
  * Limits (from [[VoyageClientConfig]], see `forConfig`): at most `maxBatchSize` texts per call,
  * and at most `(maxBatchApproxTokens - maxBatchSize) * 3` characters, so that rag's token
  * estimate of any batch storage sends stays within the client's own per-request limit and one
  * call is one HTTP request (plus the client's retries).
  *
  * Error mapping onto storage's [[EmbeddingError]]:
  *   - 429, 5xx and timeouts are retried inside the client; when its retries run out the result
  *     is `Transient` (the driver fails the shard attempt and retries it later).
  *   - 401, 403 and a missing `VOYAGE_API_KEY` are `Fatal` (the run stops without using the
  *     shard's retry budget). So is every other refusal (another 4xx, a response that does not
  *     match the request, a non-retryable transport failure): retrying cannot fix them.
  *   - 400: one canary call ([[VoyageTextEmbedder.Canary]]) decides, for any batch size, whether
  *     the refusal is request-level (canary refused too: `Fatal`) or input-level (canary
  *     accepted). Only then is the batch bisected, with at most `maxBisectCalls` probes, into
  *     `InvalidInput(indices)`; if the probes run out, the unresolved inputs are listed with the
  *     confirmed ones. At most `1 + maxBisectCalls` extra requests per refused batch.
  *   - A blank text is refused before any request, as `InvalidInput` of its positions.
  *
  * Messages come from the client's [[RagError.message]], which never contains the key, the request
  * body or input text.
  */
final class VoyageTextEmbedder(
    client: Embedder,
    val maxBatchSize: Int,
    override val maxBatchCharacters: Int,
    maxBisectCalls: Int = VoyageTextEmbedder.DefaultMaxBisectCalls
) extends TextEmbedder:
  require(maxBatchSize >= 1, "maxBatchSize must be >= 1")
  require(maxBatchCharacters >= 1, "maxBatchCharacters must be >= 1")
  require(maxBisectCalls >= 0, "maxBisectCalls must be >= 0")

  val provider: String = client.provider
  val dimension: Int = client.dimension
  val modelVersion: String =
    EmbeddingModelVersion
      .of(client.provider, client.modelId, client.dimension)
      .fold(e => throw IllegalArgumentException(s"embedding model version: $e"), _.value)

  /** Extra requests made by bisection so far (for tests and the run report). */
  @volatile var bisectCalls: Int = 0

  override def toString: String = s"VoyageTextEmbedder($modelVersion)"

  def embed(texts: Seq[String]): Either[EmbeddingError, Seq[Array[Float]]] =
    val blank = texts.indices.filter(i => texts(i) == null || texts(i).isBlank)
    if texts.isEmpty then Left(EmbeddingError.InvalidInput(Nil, "no texts"))
    else if blank.nonEmpty then Left(EmbeddingError.InvalidInput(blank, "blank text"))
    else
      call(texts) match
        case Right(vs) => Right(vs)
        case Left(RagError.Rejected(400, detail)) => bisect(texts, detail)
        case Left(e) => Left(VoyageTextEmbedder.classify(e))

  private def call(texts: Seq[String]): Either[RagError, Seq[Array[Float]]] =
    client.embed(texts, InputType.Document).map(_.vectors)

  /** After a 400: first decide whether the request itself is refused, then isolate bad inputs.
    *
    *   1. Canary: embed [[VoyageTextEmbedder.Canary]] alone (one extra call). The canary is a fixed,
    *      short, valid text, so if it is refused with 400 too, the refusal is request-level (for
    *      example an unknown model or a bad parameter) and the result is `Fatal`, whatever the
    *      batch size. Any other canary failure is classified as usual.
    *   2. Only when the canary is accepted: halve 400-refused sub-batches until single inputs are
    *      isolated or `maxBisectCalls` probes are spent. A single-text batch needs no probe.
    *
    * Bound: at most `1 + maxBisectCalls` extra requests per refused batch (each may be retried by
    * the client on 429/5xx).
    */
  private def bisect(
      texts: Seq[String],
      firstDetail: String
  ): Either[EmbeddingError, Seq[Array[Float]]] =
    bisectCalls += 1
    call(Seq(VoyageTextEmbedder.Canary)) match
      case Left(RagError.Rejected(400, _)) =>
        Left(
          EmbeddingError.Fatal(
            s"HTTP 400 for the batch of ${texts.size} text(s) and for the fixed canary text: " +
              s"a request-level refusal, not bad input: $firstDetail"
          )
        )
      case Left(e) => Left(VoyageTextEmbedder.classify(e))
      case Right(_) => isolate(texts, firstDetail)

  private def isolate(
      texts: Seq[String],
      firstDetail: String
  ): Either[EmbeddingError, Seq[Array[Float]]] =
    val pending = mutable.Queue[Seq[Int]]()
    val bad = mutable.ArrayBuffer.empty[Int]
    var calls = 0
    var stop: Option[EmbeddingError] = None
    def split(ix: Seq[Int]): Unit =
      if ix.size == 1 then bad += ix.head
      else
        val (a, b) = ix.splitAt(ix.size / 2)
        pending.enqueue(a, b)
    split(texts.indices)
    while stop.isEmpty && pending.nonEmpty && calls < maxBisectCalls do
      val ix = pending.dequeue()
      calls += 1
      call(ix.map(texts)) match
        case Right(_) => ()
        case Left(RagError.Rejected(400, _)) => split(ix)
        case Left(e) => stop = Some(VoyageTextEmbedder.classify(e))
    bisectCalls += calls
    val unresolved = pending.flatten.toSeq
    stop match
      case Some(e) => Left(e)
      case None =>
        val all = (bad ++ unresolved).distinct.sorted.toSeq
        val note =
          if unresolved.isEmpty then ""
          else s"; ${unresolved.size} not isolated within $maxBisectCalls extra calls"
        Left(
          EmbeddingError.InvalidInput(
            all,
            s"HTTP 400 for ${bad.size} input(s) after the canary was accepted and $calls " +
              s"probe call(s)$note: $firstDetail"
          )
        )

object VoyageTextEmbedder:
  /** Extra requests one refused batch may cost: enough to isolate one bad text in a batch of 128
    * (2 * log2(128) = 14) with a little room.
    */
  val DefaultMaxBisectCalls: Int = 16

  /** The fixed, short, valid text probed after a 400 to tell a request-level refusal from bad
    * input. Constant on purpose: it must be accepted by any working configuration.
    */
  val Canary: String = "ScholarChain embedding canary: collaboration graph of researchers."

  def classify(e: RagError): EmbeddingError = e match
    case RagError.RetriesExhausted(_, _) => EmbeddingError.Transient(e.message)
    case RagError.MissingApiKey => EmbeddingError.Fatal(e.message)
    case RagError.Rejected(401 | 403, _) => EmbeddingError.Fatal(e.message)
    case RagError.Rejected(_, _) => EmbeddingError.Fatal(e.message)
    case RagError.InvalidInput(_) => EmbeddingError.InvalidInput(Nil, e.message)
    case RagError.InvalidResponse(_) => EmbeddingError.Fatal(e.message)
    case RagError.Transport(_) => EmbeddingError.Fatal(e.message)

  /** The character limit that keeps a batch inside the client's approximate-token limit: the
    * estimate rounds each text up, so a batch of `n` texts can count up to `n` tokens more than
    * its characters / 3.
    */
  def characterLimit(config: VoyageClientConfig): Int =
    math.max(
      1,
      (config.maxBatchApproxTokens - config.maxBatchSize) * TokenEstimate.CodePointsPerToken
    )

  /** The adapter with batch limits taken from the client's configuration. */
  def forConfig(client: Embedder, config: VoyageClientConfig): VoyageTextEmbedder =
    new VoyageTextEmbedder(client, config.maxBatchSize, characterLimit(config))
