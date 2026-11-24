package scholarchain.rag.llm

import com.typesafe.config.Config
import scholarchain.core.config.{ConfigKeys, LlmConfig, RagConfig}
import scholarchain.core.validation.AwsNames
import scholarchain.rag.embedding.{HttpReply, Sleeper, TransportFailure}
import scholarchain.rag.workflow.{LlmClient, LlmError, LlmReply, LlmRequest}
import scholarchain.storage.StorageError
import scholarchain.storage.ports.SecretSource

import java.io.IOException
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.concurrent.{ExecutionException, TimeUnit, TimeoutException}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** An LLM API key. `toString` is redacted and there is no public accessor, so the key cannot
  * reach a log, an exception, the audit, or a fixture through string conversion.
  */
final class LlmApiKey private (secret: String):
  private[llm] def reveal: String = secret
  override def toString: String = "LlmApiKey(<redacted>)"

object LlmApiKey:
  /** Non-blank, no whitespace or control characters (it becomes an HTTP header). */
  def of(raw: String): Option[LlmApiKey] =
    Option(raw)
      .filter(s =>
        s.nonEmpty && !s.exists(c => Character.isWhitespace(c) || Character.isISOControl(c))
      )
      .map(new LlmApiKey(_))

/** Port: where the key comes from, by Secrets Manager secret ID. Error text never holds the key or
  * the secret ID (an ID may be a pasted key).
  */
trait LlmKeySource:
  def apiKey(secretId: String): Either[String, LlmApiKey]

object LlmKeySource:
  /** The key source over storage's [[SecretSource]] (Secrets Manager at runtime through
    * `SecretsManagerSecretSource`, `InMemorySecretSource` in tests). rag builds no AWS client.
    * Each call is one `GetSecretValue`; [[AnthropicMessagesClient]] caches the result.
    */
  def fromSecretSource(source: SecretSource): LlmKeySource = secretId =>
    source.secretString(secretId) match
      case Left(e) => Left(s"secret lookup failed (${errorKind(e)})")
      case Right(secret) =>
        LlmApiKey
          .of(secret.reveal)
          .toRight("the secret is not a usable API key (value not shown)")

  /** The failure class only: storage errors are scrubbed by storage, and naming the class keeps
    * any identifier out of the message.
    */
  private def errorKind(e: StorageError): String = e match
    case _: StorageError.NotFound => "not found"
    case _: StorageError.MissingOrForbidden => "missing or forbidden"
    case _: StorageError.InvalidRecord => "invalid secret ID or value"
    case _: StorageError.RetriesExhausted => "retries exhausted"
    case _: StorageError.ServiceFailure => "service failure"
    case _ => "store error"

/** Anthropic Messages API settings. `apiKeySecretId` is the Secrets Manager secret ID from
  * `scholarchain.rag.llm.api-key-secret-id` (never the key); `None` when it is unset, in which case
  * every call fails with [[LlmError.CredentialsUnavailable]] before any network or secret access.
  * `maxAttempts` covers 429, 5xx and 529 (overloaded) and retryable transport failures.
  */
final case class AnthropicSettings(
    modelId: String,
    apiKeySecretId: Option[String],
    endpoint: URI = AnthropicSettings.DefaultEndpoint,
    apiVersion: String = "2023-06-01",
    requestTimeout: Duration = Duration.ofSeconds(60),
    maxAttempts: Int = 3,
    baseDelayMillis: Long = 1000,
    maxDelayMillis: Long = 20000,
    minAttemptMillis: Long = 1000,
    maxResponseBytes: Int = AnthropicSettings.DefaultMaxResponseBytes
):
  def validate: List[String] =
    List(
      Option.when(modelId == null || modelId.isBlank || modelId == "CHANGE_ME")(
        "modelId is not set"
      ),
      Option.when(endpoint.getScheme != "https")("endpoint must be https"),
      Option.when(maxAttempts < 1 || maxAttempts > 6)("maxAttempts must be in [1, 6]"),
      Option.when(maxResponseBytes < 1024)("maxResponseBytes must be at least 1024")
    ).flatten

  /** Why no key can be fetched, checked before any secret access. */
  def secretIdProblem: Option[String] = apiKeySecretId match
    case None => Some("scholarchain.rag.llm.api-key-secret-id is not set")
    case Some(id) if id == null || !AwsNames.isSecretId(id) =>
      Some("scholarchain.rag.llm.api-key-secret-id is not a secret name or ARN (value not shown)")
    case Some(_) => None

object AnthropicSettings:
  val DefaultEndpoint: URI = URI.create("https://api.anthropic.com/v1/messages")

  /** 256 KiB: far above a reply of the workflow's output caps (at most 1,500 tokens of JSON). */
  val DefaultMaxResponseBytes: Int = 256 * 1024

  /** Settings from core's `rag` section: the generation model and `rag.llm.api-key-secret-id`. */
  def from(rag: RagConfig): AnthropicSettings =
    AnthropicSettings(rag.generationModelId, rag.llm.apiKeySecretId)

  /** Settings from the merged configuration: the model ID from `rag.generation-model-id` (read
    * as is) and the optional secret ID through core's [[LlmConfig]].
    */
  def fromConfig(c: Config): Either[List[String], AnthropicSettings] =
    LlmConfig.from(c) match
      case Left(errs) => Left(errs.map(_.toString))
      case Right(llm) =>
        val model = ConfigKeys.GenerationModelId.path
        if !c.hasPath(model) then Left(List(s"$model is missing"))
        else Right(AnthropicSettings(c.getString(model), llm.apiKeySecretId))

/** The one HTTP operation the adapter needs: a JSON POST with extra headers. `timeout` bounds the
  * whole exchange (connect, headers and body), not only the wait for the headers.
  */
trait LlmTransport:
  def post(
      uri: URI,
      headers: Seq[(String, String)],
      body: String,
      timeout: Duration
  ): Either[TransportFailure, HttpReply]

/** [[LlmTransport]] on the JDK HTTP client (no added dependency). Redirects are never followed, so
  * the key never reaches another host.
  *
  * Bounds (fix round 2, item 7): `HttpRequest.timeout` covers only the wait for the response
  * headers, so the exchange is sent asynchronously and waited on for at most `timeout` in total;
  * on expiry the future is cancelled and the attempt fails (`ResponseDeadlineExceeded`,
  * retryable like a timeout). The body is read through [[JdkLlmTransport.LimitedBody]], which
  * refuses (`ResponseBodyTooLarge`, not retryable) and cancels the stream as soon as more than
  * `maxBodyBytes` arrive.
  */
final class JdkLlmTransport(
    client: HttpClient,
    maxBodyBytes: Int = AnthropicSettings.DefaultMaxResponseBytes
) extends LlmTransport:
  def post(
      uri: URI,
      headers: Seq[(String, String)],
      body: String,
      timeout: Duration
  ): Either[TransportFailure, HttpReply] =
    try
      val b = HttpRequest
        .newBuilder(uri)
        .timeout(timeout)
        .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8))
      headers.foreach((k, v) => b.header(k, v))
      val future = client.sendAsync(b.build(), JdkLlmTransport.limitedHandler(maxBodyBytes))
      val r =
        try future.get(math.max(1L, timeout.toMillis), TimeUnit.MILLISECONDS)
        catch
          case e: TimeoutException =>
            future.cancel(true)
            throw e
      val hs = r
        .headers()
        .map()
        .asScala
        .map((k, v) => k.toLowerCase(java.util.Locale.ROOT) -> v.asScala.toSeq)
        .toMap
      Right(HttpReply(r.statusCode(), hs, new String(r.body(), UTF_8)))
    catch
      case _: TimeoutException =>
        Left(TransportFailure("ResponseDeadlineExceeded", retryable = true))
      case e: ExecutionException => Left(JdkLlmTransport.failureOf(e.getCause))
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        Left(TransportFailure("InterruptedException", retryable = false))
      case e: IOException => Left(TransportFailure(e.getClass.getSimpleName, retryable = true))
      case e: IllegalArgumentException =>
        Left(TransportFailure(e.getClass.getSimpleName, retryable = false))

object JdkLlmTransport:
  def default(connectTimeout: Duration = Duration.ofSeconds(10)): JdkLlmTransport =
    JdkLlmTransport(
      HttpClient
        .newBuilder()
        .connectTimeout(connectTimeout)
        .followRedirects(HttpClient.Redirect.NEVER)
        .version(HttpClient.Version.HTTP_1_1)
        .build()
    )

  /** Raised by [[LimitedBody]] when the body exceeds its cap. */
  final class BodyTooLarge(val limit: Int)
      extends IOException(s"response body exceeds $limit bytes")

  /** The failure of an asynchronous exchange, by class name only (messages can hold URLs). */
  def failureOf(cause: Throwable): TransportFailure =
    val chain = Iterator.iterate(cause)(_.getCause).takeWhile(_ != null).take(10).toSeq
    if chain.exists(_.isInstanceOf[BodyTooLarge]) then
      TransportFailure("ResponseBodyTooLarge", retryable = false)
    else
      chain.headOption match
        case Some(e: IOException) => TransportFailure(e.getClass.getSimpleName, retryable = true)
        case Some(e) => TransportFailure(e.getClass.getSimpleName, retryable = false)
        case None => TransportFailure("ExecutionException", retryable = false)

  /** A body handler that reads at most `max` bytes: a larger declared `content-length` is refused
    * before any byte is read, and a stream that grows past `max` is cancelled.
    */
  def limitedHandler(max: Int): HttpResponse.BodyHandler[Array[Byte]] = info =>
    val declared = info.headers().firstValueAsLong("content-length")
    val sub = LimitedBody(max)
    if declared.isPresent && declared.getAsLong > max then sub.refuse()
    sub

  /** A body subscriber with a byte cap. Completes with the bytes, or exceptionally with
    * [[BodyTooLarge]] (and cancels the subscription) once more than `max` bytes have arrived.
    */
  final class LimitedBody(max: Int) extends HttpResponse.BodySubscriber[Array[Byte]]:
    private val result = java.util.concurrent.CompletableFuture[Array[Byte]]()
    private val out = java.io.ByteArrayOutputStream()
    private var subscription: Option[java.util.concurrent.Flow.Subscription] = None
    private var refused = false

    def getBody: java.util.concurrent.CompletionStage[Array[Byte]] = result

    /** Fails the body before any byte is read. */
    def refuse(): Unit = synchronized {
      refused = true
      result.completeExceptionally(BodyTooLarge(max))
      subscription.foreach(_.cancel())
    }

    def onSubscribe(s: java.util.concurrent.Flow.Subscription): Unit = synchronized {
      subscription = Some(s)
      if refused then s.cancel() else s.request(Long.MaxValue)
    }

    def onNext(items: java.util.List[java.nio.ByteBuffer]): Unit = synchronized {
      if !refused then
        items.asScala.foreach { buf =>
          if !refused then
            val n = buf.remaining()
            if out.size().toLong + n > max then refuse()
            else
              val bytes = new Array[Byte](n)
              buf.get(bytes)
              out.write(bytes)
        }
    }

    def onError(t: Throwable): Unit = synchronized {
      if !refused then result.completeExceptionally(t)
    }

    def onComplete(): Unit = synchronized {
      if !refused then result.complete(out.toByteArray)
    }

/** [[LlmClient]] on the Anthropic Messages API.
  *
  * Request: `POST /v1/messages` with headers `x-api-key`, `anthropic-version`, `content-type`, and
  * body `{"model", "max_tokens", "system", "messages": [{"role": "user", "content": ...}]}`. No
  * sampling parameter is sent: `temperature` is not sent because the Messages API rejects it for
  * the generation model (HTTP 400 "`temperature` is deprecated for this model", seen in the dev
  * smoke run), so the provider's default sampling applies. Model output is therefore not
  * guaranteed to be deterministic; reproducibility rests on the recorded prompt template label,
  * the model ID and the audit, and every claim is checked by the verifier whatever the model
  * wrote. No extended-thinking parameter is sent, so no reasoning is requested.
  * Response: the concatenated `text` blocks of `content` (any other block type is ignored and
  * never returned), `usage.input_tokens`, `usage.output_tokens`, `stop_reason`, `model`.
  *
  * Rejections: every non-retryable rejection carries the provider's known `error.type` only (else
  * `unknown_error`), so the provider's message never reaches the error, its summary, an
  * abstention, the response or the audit. Every rejection is logged at WARN through `warn` with
  * the model ID; for an HTTP 400 that log line, and only it, adds the provider's `error.message`
  * ([[AnthropicMessagesClient.badRequestLogDetail]]): sanitized, with the key and `sk-ant-`
  * shaped text redacted, and bounded to [[LlmError.MaxDetailChars]] characters. The adapter
  * itself puts no request body, header or key into the log line, but the message is
  * provider-authored and may quote request content, so the log is for operators only.
  *
  * ASSUMPTION: field names and the version header as documented in Anthropic's public API
  * reference; not exercised against the live API in Phase 9 (no spend). The live check is
  * human-run later.
  */
final class AnthropicMessagesClient(
    settings: AnthropicSettings,
    keys: LlmKeySource,
    transport: LlmTransport,
    sleeper: Sleeper = Sleeper.Thread,
    clock: () => Long = () => System.nanoTime() / 1000000L,
    keyCalls: scholarchain.rag.workflow.BoundedCall =
      scholarchain.rag.workflow.BoundedCall(2, threadName = "scholarchain-key-lookup"),
    warn: String => Unit = AnthropicMessagesClient.logWarn
) extends LlmClient:
  def modelId: String = settings.modelId
  override def toString: String = s"AnthropicMessagesClient(${settings.modelId})"

  def requestBody(r: LlmRequest): String =
    ujson.write(
      ujson.Obj(
        "model" -> settings.modelId,
        "max_tokens" -> r.maxOutputTokens,
        "system" -> r.system,
        "messages" -> ujson.Arr(ujson.Obj("role" -> "user", "content" -> r.user))
      )
    )

  /** The key, fetched at most once per instance on success and kept in memory only. A failed
    * lookup is not cached, so the next call tries again. Two calls that both find no cached key
    * may both look it up; the lookup is not serialised, so one slow lookup cannot hold another
    * call past its deadline.
    */
  private val cachedKey = java.util.concurrent.atomic.AtomicReference[Option[LlmApiKey]](None)
  private val lookups = java.util.concurrent.atomic.AtomicInteger(0)

  /** Secret lookups started so far, successful or not (for tests and the audit of spend). */
  def keyLookups: Int = lookups.get

  /** Fix round 3, minor 6: the first-call key lookup counts against the model call's deadline. It
    * is not started unless at least `minAttemptMillis` remain, and it is waited on for at most the
    * remaining time on the bounded pool `keyCalls`; a lookup that overruns fails the call with
    * [[LlmError.Timeout]] (it is abandoned, and a late success is cached for the next call).
    */
  private def key(remaining: () => Long): Either[LlmError, LlmApiKey] =
    cachedKey.get match
      case Some(k) => Right(k)
      case None =>
        settings.secretIdProblem match
          case Some(p) => Left(LlmError.CredentialsUnavailable(p))
          case None =>
            val left = remaining()
            if left < settings.minAttemptMillis then
              Left(LlmError.Timeout("the time budget is exhausted before the key lookup"))
            else
              val id = settings.apiKeySecretId.get
              keyCalls.attempt(left) {
                lookups.incrementAndGet()
                val got = keys.apiKey(id)
                got.foreach(k => cachedKey.set(Some(k)))
                got
              } match
                case Right(Right(k)) => Right(k)
                case Right(Left(e)) => Left(LlmError.CredentialsUnavailable(e.take(160)))
                case Left(scholarchain.rag.workflow.BoundedCall.Failure.TimedOut) =>
                  Left(LlmError.Timeout("the key lookup did not finish within the time budget"))
                case Left(scholarchain.rag.workflow.BoundedCall.Failure.Busy) =>
                  Left(LlmError.Timeout("the key lookup could not start: too many in flight"))
                case Left(_) =>
                  Left(LlmError.CredentialsUnavailable("secret lookup failed (lookup error)"))

  /** Runs the call within `r.timeBudgetMillis` (when set), the key lookup included (minor 6): each
    * attempt's HTTP timeout is `min(requestTimeout, remaining)`, and no lookup, attempt or retry
    * starts unless at least `minAttemptMillis` remain after any backoff.
    */
  def complete(r: LlmRequest): Either[LlmError, LlmReply] =
    settings.validate match
      case errs if errs.nonEmpty => Left(LlmError.Unavailable(errs.mkString("; ")))
      case _ =>
        val start = clock()
        val budget = r.timeBudgetMillis.getOrElse(Long.MaxValue / 4)
        def remaining() = budget - (clock() - start)
        key(() => remaining()) match
          case Left(e) => Left(e)
          case Right(k) => send(r, k, 1, () => remaining())

  private def send(
      r: LlmRequest,
      key: LlmApiKey,
      attempt: Int,
      remaining: () => Long
  ): Either[LlmError, LlmReply] =
    val headers = Seq(
      "content-type" -> "application/json",
      "accept" -> "application/json",
      "anthropic-version" -> settings.apiVersion,
      "x-api-key" -> key.reveal
    )
    def retry(reason: String, retryAfter: Option[Long]): Either[LlmError, LlmReply] =
      if attempt >= settings.maxAttempts then
        Left(LlmError.Transport(s"$reason after $attempt attempts"))
      else
        val backoff = math.min(
          settings.maxDelayMillis,
          settings.baseDelayMillis * (1L << math.min(attempt - 1, 20))
        )
        val delay =
          math.min(settings.maxDelayMillis, math.max(backoff, retryAfter.getOrElse(0L) * 1000))
        if remaining() - delay < settings.minAttemptMillis then
          Left(LlmError.Timeout(s"$reason; the time budget cannot cover another attempt"))
        else
          sleeper.sleep(delay)
          send(r, key, attempt + 1, remaining)
    val left = remaining()
    if left < settings.minAttemptMillis then
      return Left(LlmError.Timeout("the time budget is exhausted before the attempt"))
    val timeout = Duration.ofMillis(math.min(settings.requestTimeout.toMillis, left))
    val t0 = clock()
    val sent = transport.post(settings.endpoint, headers, requestBody(r), timeout)
    val took = clock() - t0
    sent match
      // Fix round 2, item 7: a reply that arrives after the attempt's deadline is discarded (a
      // transport that ignored the deadline cannot extend the call), and an oversized body is
      // refused before it is parsed, whatever the transport did.
      case Right(_) if took > timeout.toMillis => retry("response deadline exceeded", None)
      case Right(reply) if reply.body.getBytes(UTF_8).length > settings.maxResponseBytes =>
        Left(
          LlmError.InvalidResponse(s"response body exceeds ${settings.maxResponseBytes} bytes")
        )
      case Left(f) if f.retryable => retry(f.reason, None)
      case Left(f) => Left(LlmError.Transport(f.reason))
      case Right(reply) if reply.status == 429 || reply.status >= 500 =>
        retry(s"HTTP ${reply.status}", reply.header("retry-after").flatMap(_.toLongOption))
      case Right(reply) if reply.status != 200 =>
        // A rejected key (for example after rotation) is dropped, so the next call re-fetches it.
        if reply.status == 401 then cachedKey.set(None)
        // The error carries the known error type only, so `describe` (and through it
        // StructuredFailure.reasons) never holds the provider's message.
        val err = LlmError.Rejected(reply.status, AnthropicMessagesClient.errorType(reply.body))
        // The provider's message goes to this local log line only (HTTP 400).
        val logged =
          if reply.status == 400 then
            s"${err.summary}: " +
              AnthropicMessagesClient.badRequestLogDetail(reply.body, Seq(key.reveal))
          else err.describe
        warn(s"${settings.modelId}: $logged")
        Left(err)
      case Right(reply) => AnthropicMessagesClient.parse(reply.body)

object AnthropicMessagesClient:
  private val log = org.slf4j.LoggerFactory.getLogger(classOf[AnthropicMessagesClient])

  /** The default rejection log: an slf4j WARN line (see the class doc for what it holds). */
  val logWarn: String => Unit = m => log.warn(m)

  /** Key-shaped text, never repeated in a detail even if a provider echoes it. */
  private val KeyShaped = "sk-ant-[A-Za-z0-9_-]+".r

  /** The fixed log text of a 400 whose body is not the documented error JSON. No body text. */
  val MalformedBadRequest: String =
    "unknown_error: the provider error body is not the documented JSON (body not shown)"

  /** Error types of the Messages API that may be reported. */
  val KnownErrorTypes: Set[String] = Set(
    "invalid_request_error",
    "authentication_error",
    "permission_error",
    "not_found_error",
    "request_too_large",
    "rate_limit_error",
    "api_error",
    "overloaded_error"
  )

  /** The detail of a rejected request (fix round 2, item 4): the provider's `error.type` when it
    * is one of [[KnownErrorTypes]], else `unknown_error`. The provider's free-text message is never
    * kept, so it cannot reach an error or an answer (an HTTP 400 message is logged only, through
    * [[badRequestLogDetail]]).
    */
  def errorType(body: String): String =
    Try(ujson.read(body)("error")("type").str).toOption
      .filter(KnownErrorTypes)
      .getOrElse("unknown_error")

  /** The WARN-log text of an HTTP 400 (operator-only log; never put into an [[LlmError]]):
    * `"<type>: <message>"` from the body's `error.type` (a known type, else `unknown_error`) and
    * `error.message`, or the type alone when there is no message. The message is provider-authored
    * text and may quote request content (for example part of the prompt); it is not filtered for
    * that. It is processed in this order: [[LlmError.sanitize]] (whitespace to spaces, other
    * control characters and Unicode format and bidi characters such as U+200B, U+202E and U+FEFF
    * removed); redaction (every occurrence of `secrets`, the API key, and any `sk-ant-` shaped
    * text becomes `<redacted>`); and [[LlmError.bounded]] (at most [[LlmError.MaxDetailChars]]
    * characters in total). This method adds no request body, header or key of its own. A body
    * that is not a JSON object with an `error` object gives [[MalformedBadRequest]] and no body
    * text at all.
    */
  def badRequestLogDetail(body: String, secrets: Seq[String] = Nil): String =
    Try(ujson.read(body)).toOption
      .flatMap(_.objOpt)
      .flatMap(_.get("error"))
      .flatMap(_.objOpt) match
      case None => MalformedBadRequest
      case Some(err) =>
        val tpe = err
          .get("type")
          .flatMap(_.strOpt)
          .filter(KnownErrorTypes)
          .getOrElse("unknown_error")
        err.get("message").flatMap(_.strOpt).map(redact(_, secrets)).filter(_.nonEmpty) match
          case None => tpe
          case Some(m) => LlmError.bounded(s"$tpe: $m")

  /** Sanitize first, then redact, so a control or format character cannot split a key. */
  private def redact(message: String, secrets: Seq[String]): String =
    val clean = LlmError.sanitize(message)
    val unkeyed = secrets.filter(_.nonEmpty).foldLeft(clean)(_.replace(_, "<redacted>"))
    KeyShaped.replaceAllIn(unkeyed, "<redacted>")

  def parse(body: String): Either[LlmError, LlmReply] =
    Try(ujson.read(body)).toOption match
      case Some(o: ujson.Obj) =>
        val texts = o.value.get("content") match
          case Some(ujson.Arr(blocks)) =>
            blocks.toSeq.collect {
              case b: ujson.Obj if b.value.get("type").contains(ujson.Str("text")) =>
                b.value.get("text").collect { case ujson.Str(t) => t }
            }.flatten
          case _ => Nil
        if texts.isEmpty then Left(LlmError.InvalidResponse("no text content block"))
        else
          val usage = o.value.get("usage").collect { case u: ujson.Obj => u }
          def tok(k: String) =
            usage.flatMap(_.value.get(k)).collect { case ujson.Num(n) if n >= 0 => n.toLong }
          Right(
            LlmReply(
              texts.mkString,
              o.value.get("model").collect { case ujson.Str(m) => m }.getOrElse("unknown"),
              tok("input_tokens"),
              tok("output_tokens"),
              o.value.get("stop_reason").collect { case ujson.Str(s) => s }
            )
          )
      case _ => Left(LlmError.InvalidResponse("response is not a JSON object"))
