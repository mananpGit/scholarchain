package scholarchain.storage.ports

import scholarchain.storage.StorageError

/** Why an embedding call failed. The ingestion driver treats each case differently:
  *
  *   - [[Transient]]: throttling, a 5xx, a timeout. The shard attempt fails and is retried, up to
  *     the per-shard maximum; nothing is rejected.
  *   - [[InvalidInput]]: the listed inputs (0-based positions in the `texts` of that one call)
  *     cannot be embedded, for example text over the model's context. Those documents are
  *     rejected to the dead-letter list and the rest of the batch is embedded again once.
  *   - [[Fatal]]: configuration or authorization (a bad key, an unknown model). The whole run
  *     stops at once; the attempt is recorded as aborted and does not use up the shard's retries.
  */
enum EmbeddingError:
  case Transient(message: String)
  case InvalidInput(indices: Seq[Int], message: String)
  case Fatal(message: String)

  def describe: String = this match
    case Transient(m) => s"transient embedding failure: $m"
    case InvalidInput(is, m) => s"embedding refused inputs ${is.mkString(",")}: $m"
    case Fatal(m) => s"fatal embedding failure: $m"

/** Port: a text-embedding model. storage defines it and calls it from the ingestion driver; rag
  * implements it (Voyage). storage implements no HTTP embedding client; tests use
  * [[scholarchain.storage.fakes.DeterministicTextEmbedder]].
  *
  * Contract:
  *   - `embed(texts)` returns exactly one vector per text, in order, each of `dimension` finite
  *     floats. It embeds documents for storage (Voyage `input_type = document`); query embedding
  *     is the implementer's own concern.
  *   - Callers never pass more than `maxBatchSize` texts, or more than `maxBatchCharacters`
  *     characters in total, to one call.
  *   - `modelVersion` is the exact version recorded in every vector's `embeddingModelVersion`
  *     metadata (a [[scholarchain.core.ids.Normalization.token]]). A different value makes every
  *     stored vector a candidate for re-embedding.
  *   - Failures are values ([[EmbeddingError]]). An exception thrown by `embed` is treated as
  *     [[EmbeddingError.Transient]].
  */
trait TextEmbedder:
  def provider: String
  def modelVersion: String
  def dimension: Int

  /** Most texts in one `embed` call. */
  def maxBatchSize: Int

  /** Most characters (UTF-16 code units, summed over the texts) in one `embed` call. */
  def maxBatchCharacters: Int = Int.MaxValue

  def embed(texts: Seq[String]): Either[EmbeddingError, Seq[Array[Float]]]

object TextEmbedder:
  /** Upper bound storage accepts for `maxBatchSize`, whatever the embedder declares. */
  val MaxBatchSizeCap: Int = 1000

  /** Checks an embedder against the vector configuration before a run starts. */
  def check(e: TextEmbedder, expectedDimension: Int): Either[StorageError, Unit] =
    val problems = List(
      Option.when(e.dimension != expectedDimension)(
        s"embedder dimension ${e.dimension} differs from the index dimension $expectedDimension"
      ),
      Option.when(e.maxBatchSize < 1)("maxBatchSize must be >= 1"),
      Option.when(e.maxBatchCharacters < 1)("maxBatchCharacters must be >= 1"),
      scholarchain.core.ids.Normalization
        .token("embeddingModelVersion", e.modelVersion)
        .left
        .toOption
        .map(_.toString),
      scholarchain.core.ids.Normalization
        .token("embeddingProvider", e.provider)
        .left
        .toOption
        .map(_.toString)
    ).flatten
    if problems.isEmpty then Right(())
    else Left(StorageError.InvalidRecord("TextEmbedder", problems))

  /** Splits `texts` (by position) into batches that respect both limits. A single text longer
    * than `maxChars` gets a batch of its own (the embedder then refuses it as invalid input).
    */
  def batches(lengths: Seq[Int], maxSize: Int, maxChars: Int): Seq[Seq[Int]] =
    val out = Vector.newBuilder[Seq[Int]]
    var cur = Vector.empty[Int]
    var chars = 0L
    lengths.indices.foreach { i =>
      val n = lengths(i)
      if cur.nonEmpty && (cur.size >= maxSize || chars + n > maxChars) then
        out += cur
        cur = Vector.empty
        chars = 0L
      cur :+= i
      chars += n
    }
    if cur.nonEmpty then out += cur
    out.result()
