package scholarchain.services.app

import scholarchain.services.api.{ApiError, ErrorCode}
import scholarchain.services.http.ApiRequest
import scholarchain.storage.StorageError
import scholarchain.storage.ports.SecretSource

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/** The expected API key, held only as its SHA-256 digest: the raw key is dropped as soon as the
  * digest is computed, so it cannot reach a log, an error, or a heap dump of this object's fields
  * by string conversion. `toString` is redacted.
  */
final class ExpectedApiKey private (private val digest: Array[Byte]):
  override def toString: String = "ExpectedApiKey(<redacted>)"

  /** Constant-time comparison: both sides are 32-byte SHA-256 digests, compared with
    * [[MessageDigest.isEqual]] (time independent of where the bytes differ). Hashing first also
    * makes the time independent of the presented key's length.
    */
  def matches(presented: String): Boolean =
    presented != null && MessageDigest.isEqual(digest, ExpectedApiKey.sha256(presented))

object ExpectedApiKey:
  /** Shortest key accepted as the expected value; a shorter secret is refused (fail closed). */
  val MinLength: Int = 16

  private[app] def sha256(s: String): Array[Byte] =
    MessageDigest.getInstance("SHA-256").digest(s.getBytes(UTF_8))

  /** A usable key: at least [[MinLength]] characters, no whitespace or control characters. */
  def of(raw: String): Option[ExpectedApiKey] =
    Option(raw)
      .filter(s => s.length >= MinLength)
      .filterNot(_.exists(c => Character.isWhitespace(c) || Character.isISOControl(c)))
      .map(k => new ExpectedApiKey(sha256(k)))

/** Port: the current expected API key. `None` means no key could be resolved; every
  * authenticated route then fails closed with `AUTH_UNAVAILABLE`.
  */
trait ApiKeyProvider:
  def current: Option[ExpectedApiKey]

  /** A fixed, value-free description of the last resolution problem (readiness only). */
  def problem: Option[String]

object ApiKeyProvider:
  /** A fixed key (tests and LOCAL runs). */
  def fixed(raw: String): ApiKeyProvider = new ApiKeyProvider:
    private val k = ExpectedApiKey.of(raw)
    def current: Option[ExpectedApiKey] = k
    def problem: Option[String] = Option.when(k.isEmpty)("the configured API key is not usable")

  val unavailable: ApiKeyProvider = new ApiKeyProvider:
    def current: Option[ExpectedApiKey] = None
    def problem: Option[String] = Some("no API key source is configured")

/** The API key from AWS Secrets Manager through storage's [[SecretSource]] (never from a file or
  * the environment). [[refresh]] is called once at startup and then periodically by the runtime
  * (rotation); requests only read the cached digest, so no request waits on Secrets Manager. A
  * failed refresh keeps the last good key and records only the failure class.
  */
final class SecretApiKeyProvider(source: SecretSource, secretId: String) extends ApiKeyProvider:
  private val key = AtomicReference[Option[ExpectedApiKey]](None)
  private val lastProblem =
    AtomicReference[Option[String]](Some("the API key has not been resolved yet"))

  def current: Option[ExpectedApiKey] = key.get
  def problem: Option[String] = lastProblem.get

  /** Fetches the secret once. Returns whether a usable key is now held. */
  def refresh(): Boolean =
    val fetched =
      try source.secretString(secretId)
      catch
        case scala.util.control.NonFatal(e) =>
          Left(StorageError.ServiceFailure("secretsmanager", e.getClass.getSimpleName))
    fetched match
      case Right(secret) =>
        ExpectedApiKey.of(secret.reveal) match
          case Some(k) =>
            key.set(Some(k))
            lastProblem.set(None)
          case None =>
            lastProblem.set(Some("the API key secret is not a usable key (value not shown)"))
      case Left(e) =>
        lastProblem.set(
          Some(s"the API key secret could not be read (${SecretApiKeyProvider.kind(e)})")
        )
    key.get.isDefined

  override def toString: String = "SecretApiKeyProvider(<redacted>)"

object SecretApiKeyProvider:
  /** The failure class only: never the secret ID or a service message. */
  def kind(e: StorageError): String = e match
    case _: StorageError.NotFound => "not found"
    case _: StorageError.MissingOrForbidden => "missing or forbidden"
    case _: StorageError.InvalidRecord => "invalid secret ID or value"
    case _: StorageError.RetriesExhausted => "retries exhausted"
    case _: StorageError.ServiceFailure => "service failure"
    case _ => "store error"

/** API-key authentication of every `/v1` route and `/metrics`.
  *
  * The key is sent as `X-API-Key: <key>` or `Authorization: Bearer <key>`. Missing, malformed and
  * wrong keys get the same 401 with the same fixed message, so a caller cannot tell them apart,
  * and the presented value is never echoed, logged or stored. When no expected key is resolved,
  * every authenticated route returns 503 `AUTH_UNAVAILABLE` (fail closed).
  */
object ApiKeyAuth:
  val HeaderName: String = "X-API-Key"
  val Challenge: String = "Bearer realm=\"scholarchain\", ApiKey header=\"X-API-Key\""
  val UnauthorizedMessage: String = "a valid API key is required"

  private def presented(req: ApiRequest): Seq[String] =
    val direct = req.headers.getOrElse("x-api-key", Nil)
    val bearer = req.headers
      .getOrElse("authorization", Nil)
      .collect { case h if h.regionMatches(true, 0, "Bearer ", 0, 7) => h.drop(7).trim }
    direct ++ bearer

  def check(req: ApiRequest, provider: ApiKeyProvider): Either[ApiError, Unit] =
    provider.current match
      case None =>
        Left(
          ApiError(
            ErrorCode.AuthUnavailable,
            "authentication is temporarily unavailable",
            retryAfterSeconds = Some(5)
          )
        )
      case Some(expected) =>
        val keys = presented(req)
        // Exactly one presented key, and it matches. Several keys (for example both headers) are
        // refused, so no header can shadow another.
        if keys.size == 1 && expected.matches(keys.head) then Right(())
        else Left(ApiError(ErrorCode.Unauthorized, UnauthorizedMessage))
