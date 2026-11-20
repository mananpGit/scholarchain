package scholarchain.rag.embedding

import scholarchain.core.config.{EmbeddingConfig, EmbeddingProvider}
import scholarchain.rag.chunk.TokenEstimate

import java.net.URI
import java.time.Duration
import scala.util.Try

/** Retry with capped exponential backoff for 429, 5xx, and retryable transport failures.
  *
  * The delay before attempt `n + 1` is `min(maxDelay, baseDelay * 2^(n-1))`, passed through
  * `jitter` (default: uniform in [delay/2, delay]). A `Retry-After` header in seconds raises the
  * delay to at least that value, still capped by `maxDelay`.
  */
final case class RetrySettings(maxAttempts: Int, baseDelayMillis: Long, maxDelayMillis: Long):
  require(maxAttempts >= 1, "maxAttempts must be >= 1")
  require(baseDelayMillis >= 0 && maxDelayMillis >= baseDelayMillis, "invalid delays")

  def backoffMillis(attempt: Int): Long =
    val shift = math.min(attempt - 1, 30)
    math.min(maxDelayMillis, baseDelayMillis * (1L << shift))

object RetrySettings:
  val Default: RetrySettings =
    RetrySettings(maxAttempts = 6, baseDelayMillis = 500, maxDelayMillis = 30000)

/** Sleeps between attempts; tests record instead of sleeping. */
trait Sleeper:
  def sleep(millis: Long): Unit

object Sleeper:
  val Thread: Sleeper = millis => if millis > 0 then java.lang.Thread.sleep(millis)

/** Voyage AI embeddings client settings.
  *
  *   - `endpoint`: the embeddings endpoint.
  *   - `maxBatchSize` texts and at most `maxBatchApproxTokens` ([[TokenEstimate]]) per request.
  *     Both defaults (128 and 100,000) are set well below the per-request limits Voyage
  *     documents for its lite models (ASSUMPTION: 1,000 texts and 1,000,000 tokens; not verified
  *     in this run).
  *   - `requestTimeout`: per request.
  */
final case class VoyageClientConfig(
    modelId: String,
    dimension: Int,
    endpoint: URI = VoyageClientConfig.DefaultEndpoint,
    maxBatchSize: Int = 128,
    maxBatchApproxTokens: Int = 100000,
    requestTimeout: Duration = Duration.ofSeconds(60),
    retry: RetrySettings = RetrySettings.Default
):
  require(maxBatchSize >= 1, "maxBatchSize must be >= 1")
  require(maxBatchApproxTokens >= 1, "maxBatchApproxTokens must be >= 1")
  require(dimension > 0, "dimension must be > 0")

object VoyageClientConfig:
  val DefaultEndpoint: URI = URI.create("https://api.voyageai.com/v1/embeddings")

  /** Builds the settings from core's `rag.embedding` section. Only the `voyage` provider is
    * accepted.
    */
  def from(c: EmbeddingConfig): Either[String, VoyageClientConfig] =
    c.provider match
      case EmbeddingProvider.Voyage => Right(VoyageClientConfig(c.modelId, c.dimension))

/** Voyage AI embeddings over HTTPS.
  *
  * Request body (ASSUMPTION, field names as in Voyage's public API reference at
  * https://docs.voyageai.com/reference/embeddings-api, not re-verified in this run):
  * `{"input": [...], "model": m, "input_type": "document"|"query", "output_dimension": d,
  * "output_dtype": "float", "truncation": false}` with `Authorization: Bearer <key>`.
  *
  * Response: `{"data": [{"embedding": [...], "index": i}, ...], "model": m, "usage":
  * {"total_tokens": n}}`. Validation: exactly one entry per input, indices a permutation of
  * `0..n-1`, every embedding of length `dimension` with finite float32 values and not all zero,
  * and `model` (when present) equal to the requested model.
  *
  * `truncation = false` makes the provider refuse an over-long input instead of embedding a
  * prefix, so the stored hash always describes exactly what was embedded.
  *
  * The key is looked up on every call through `apiKeys` (only `VOYAGE_API_KEY` in production) and
  * is never written to a message, log, or exception.
  */
final class VoyageClient(
    config: VoyageClientConfig,
    apiKeys: ApiKeyLookup,
    transport: HttpTransport,
    sleeper: Sleeper = Sleeper.Thread,
    jitter: Long => Long = VoyageClient.equalJitter
) extends Embedder:
  val provider: String = EmbeddingProvider.Voyage.wire
  def modelId: String = config.modelId
  def dimension: Int = config.dimension

  override def toString: String = s"VoyageClient(${config.modelId}, ${config.dimension})"

  def embed(texts: Seq[String], inputType: InputType): Either[EmbeddingError, Embeddings] =
    if texts.isEmpty then Left(EmbeddingError.InvalidInput("no texts"))
    else
      texts.indexWhere(t => t == null || t.isBlank) match
        case i if i >= 0 => Left(EmbeddingError.InvalidInput(s"text $i is blank"))
        case _ =>
          apiKeys.lookup() match
            case None => Left(EmbeddingError.MissingApiKey)
            case Some(key) => embedAll(texts, inputType, key)

  /** Splits into batches by count and approximate tokens, keeping input order. */
  def batches(texts: Seq[String]): Seq[Seq[String]] =
    val out = Vector.newBuilder[Seq[String]]
    var cur = Vector.empty[String]
    var tokens = 0
    texts.foreach { t =>
      val n = TokenEstimate.approx(t)
      if cur.nonEmpty && (cur.size >= config.maxBatchSize || tokens + n > config.maxBatchApproxTokens)
      then
        out += cur
        cur = Vector.empty
        tokens = 0
      cur = cur :+ t
      tokens += n
    }
    if cur.nonEmpty then out += cur
    out.result()

  private def embedAll(
      texts: Seq[String],
      inputType: InputType,
      key: ApiKey
  ): Either[EmbeddingError, Embeddings] =
    val acc = Vector.newBuilder[Array[Float]]
    var calls = 0
    var retries = 0
    var tokens: Option[Long] = Some(0L)
    val it = batches(texts).iterator
    var failure: Option[EmbeddingError] = None
    while failure.isEmpty && it.hasNext do
      val batch = it.next()
      val (result, attempts) = sendWithRetry(batch, inputType, key)
      calls += attempts
      retries += attempts - 1
      result match
        case Left(e) => failure = Some(e)
        case Right((vs, used)) =>
          acc ++= vs
          tokens = for t <- tokens; u <- used yield t + u
    failure.toLeft(Embeddings(acc.result(), calls, retries, tokens))

  private[embedding] def requestBody(batch: Seq[String], inputType: InputType): String =
    ujson.write(
      ujson.Obj(
        "input" -> ujson.Arr.from(batch.map(ujson.Str(_))),
        "model" -> config.modelId,
        "input_type" -> inputType.wire,
        "output_dimension" -> config.dimension,
        "output_dtype" -> "float",
        "truncation" -> false
      )
    )

  /** Returns the result and the number of attempts made. */
  private def sendWithRetry(
      batch: Seq[String],
      inputType: InputType,
      key: ApiKey
  ): (Either[EmbeddingError, (Seq[Array[Float]], Option[Long])], Int) =
    val body = requestBody(batch, inputType)
    var attempt = 0
    var outcome: Option[Either[EmbeddingError, (Seq[Array[Float]], Option[Long])]] = None
    while outcome.isEmpty do
      attempt += 1
      val (retryable, retryAfter) =
        transport.postJson(config.endpoint, key, body, config.requestTimeout) match
          case Left(f) if !f.retryable =>
            outcome = Some(Left(EmbeddingError.Transport(f.reason)))
            (None, None)
          case Left(f) => (Some(s"transport ${f.reason}"), None)
          case Right(r) if r.status == 200 =>
            outcome = Some(
              VoyageClient
                .parse(r.body, batch.size, config)
                .left
                .map(EmbeddingError.InvalidResponse(_))
            )
            (None, None)
          case Right(r) if r.status == 429 || (r.status >= 500 && r.status <= 599) =>
            (Some(s"HTTP ${r.status}"), r.header("retry-after").flatMap(_.trim.toLongOption))
          case Right(r) =>
            val detail = ApiKeyLookup.scrub(VoyageClient.detail(r.body), Some(key))
            outcome = Some(Left(EmbeddingError.Rejected(r.status, detail)))
            (None, None)
      retryable.foreach { reason =>
        if attempt >= config.retry.maxAttempts then
          outcome = Some(Left(EmbeddingError.RetriesExhausted(attempt, reason)))
        else
          val backoff = jitter(config.retry.backoffMillis(attempt))
          val floor = retryAfter.filter(_ >= 0).map(_ * 1000L).getOrElse(0L)
          sleeper.sleep(math.min(config.retry.maxDelayMillis, math.max(backoff, floor)))
      }
    (outcome.get, attempt)

object VoyageClient:
  /** Uniform in `[delay/2, delay]`. */
  def equalJitter(delay: Long): Long =
    if delay <= 1 then delay
    else delay / 2 + java.util.concurrent.ThreadLocalRandom.current().nextLong(delay / 2 + 1)

  val MaxDetailLength: Int = 200

  /** The provider's short error text (`detail` or `message` field), one line, at most 200
    * characters. Never the raw body when it is not JSON.
    */
  private[embedding] def detail(body: String): String =
    val text = Try(ujson.read(body)).toOption.flatMap { v =>
      v.objOpt.flatMap(o => o.get("detail").orElse(o.get("message")).orElse(o.get("error")))
    } match
      case Some(ujson.Str(s)) => s
      case Some(other) => ujson.write(other)
      case None => "no error detail"
    val oneLine = text.replaceAll("[\\p{Cntrl}\\s]+", " ").trim
    if oneLine.length <= MaxDetailLength then oneLine
    else oneLine.substring(0, MaxDetailLength) + "..."

  /** Parses and validates a 200 response for a batch of `expected` inputs. */
  private[embedding] def parse(
      body: String,
      expected: Int,
      config: VoyageClientConfig
  ): Either[List[String], (Seq[Array[Float]], Option[Long])] =
    Try(ujson.read(body)).toOption.flatMap(_.objOpt) match
      case None => Left(List("response is not a JSON object"))
      case Some(o) =>
        val modelErr = o.get("model") match
          case Some(ujson.Str(m)) if m != config.modelId =>
            List(s"model is $m, requested ${config.modelId}")
          case _ => Nil
        val usage = o
          .get("usage")
          .flatMap(_.objOpt)
          .flatMap(_.get("total_tokens"))
          .flatMap(_.numOpt)
          .map(_.toLong)
        o.get("data").flatMap(_.arrOpt) match
          case None => Left(modelErr :+ "data is missing or not an array")
          case Some(data) =>
            val countErr =
              if data.size != expected then List(s"expected $expected embeddings, got ${data.size}")
              else Nil
            val entries = data.toSeq.zipWithIndex.map { (v, pos) =>
              val idx = v.objOpt.flatMap(_.get("index")).flatMap(_.numOpt)
              val emb = v.objOpt.flatMap(_.get("embedding")).flatMap(_.arrOpt)
              (pos, idx, emb)
            }
            val shapeErr = entries.flatMap {
              case (pos, None, _) => List(s"data[$pos].index is missing")
              case (pos, Some(i), _) if i != i.floor || i < 0 || i >= expected =>
                List(s"data[$pos].index $i is out of range")
              case (pos, _, None) => List(s"data[$pos].embedding is missing")
              case _ => Nil
            }
            val dupErr =
              val idxs = entries.flatMap(_._2).map(_.toInt)
              if idxs.distinct.size != idxs.size then List("duplicate index") else Nil
            val vectors = entries.collect { case (pos, Some(i), Some(arr)) =>
              val values = arr.toSeq.map(_.numOpt.map(_.toFloat))
              (pos, i.toInt, values)
            }
            val valueErr = vectors.flatMap { (pos, _, values) =>
              val dimErr =
                if values.size != config.dimension then
                  List(s"data[$pos] has dimension ${values.size}, expected ${config.dimension}")
                else Nil
              val nonNumeric =
                if values.exists(_.isEmpty) then List(s"data[$pos] has a non-numeric value")
                else Nil
              val nonFinite =
                if values.flatten.exists(f => f.isNaN || f.isInfinite) then
                  List(s"data[$pos] has a non-finite value")
                else Nil
              val zero =
                if values.nonEmpty && values.flatten.size == values.size && values.flatten.forall(
                    _ == 0f
                  )
                then List(s"data[$pos] is all zeros")
                else Nil
              dimErr ++ nonNumeric ++ nonFinite ++ zero
            }
            val errors = modelErr ++ countErr ++ shapeErr ++ dupErr ++ valueErr
            if errors.nonEmpty then Left(errors.toList)
            else
              val ordered = vectors.sortBy(_._2).map(_._3.flatten.toArray)
              Right((ordered, usage))
