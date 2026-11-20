package scholarchain.rag.embedding

/** Whether a text is embedded as a stored document or as a search query. Voyage prepends a
  * different instruction for each, so documents and queries must not be mixed up.
  */
enum InputType(val wire: String):
  case Document extends InputType("document")
  case Query extends InputType("query")

/** Embedding failures. Messages never contain the API key, request bodies, or input text. */
enum EmbeddingError:
  /** `VOYAGE_API_KEY` is unset or blank. No request was sent. */
  case MissingApiKey

  /** The caller's input was refused before any request (empty batch, blank text, ...). */
  case InvalidInput(reason: String)

  /** A non-retryable HTTP status (for example 400, 401, 403). `detail` is the provider's short
    * error text, scrubbed of the key and cut to 200 characters.
    */
  case Rejected(status: Int, detail: String)

  /** Retryable failures (429, 5xx, transport errors) on every attempt. */
  case RetriesExhausted(attempts: Int, lastFailure: String)

  /** A non-retryable transport failure (for example an interrupted thread). */
  case Transport(reason: String)

  /** The response did not match the request (count, index, dimension, non-finite values, model). */
  case InvalidResponse(reasons: List[String])

  def message: String = this match
    case MissingApiKey => "embedding API key is not set (VOYAGE_API_KEY)"
    case InvalidInput(r) => s"invalid embedding input: $r"
    case Rejected(s, d) => s"embedding request rejected with HTTP $s: $d"
    case RetriesExhausted(n, last) => s"embedding failed after $n attempts: $last"
    case Transport(r) => s"embedding transport failure: $r"
    case InvalidResponse(rs) => s"invalid embedding response: ${rs.mkString("; ")}"

/** Vectors in input order, plus request accounting for the run ledger.
  *
  *   - `httpCalls`: requests sent, including retries.
  *   - `retries`: requests that were retries of an earlier attempt.
  *   - `totalTokens`: the sum of the provider-reported token usage, when every response reported
  *     it.
  */
final case class Embeddings(
    vectors: Seq[Array[Float]],
    httpCalls: Int,
    retries: Int,
    totalTokens: Option[Long]
)

/** Port for text embedding. Part B adapts it to storage's `TextEmbedder` with a thin wrapper.
  *
  * Contract: on success, `vectors.size == texts.size`, `vectors(i)` embeds `texts(i)`, every vector
  * has exactly `dimension` finite values, and none is all zeros.
  */
trait Embedder:
  def provider: String
  def modelId: String
  def dimension: Int

  def embed(texts: Seq[String], inputType: InputType): Either[EmbeddingError, Embeddings]

  final def embedDocuments(texts: Seq[String]): Either[EmbeddingError, Embeddings] =
    embed(texts, InputType.Document)

  final def embedQuery(text: String): Either[EmbeddingError, Array[Float]] =
    embed(Seq(text), InputType.Query).map(_.vectors.head)
