package scholarchain.rag.embedding

/** An embedding API key. Opaque on purpose: `toString` is redacted, there is no public accessor,
  * and equality is by reference, so the key cannot reach a log line, an exception message, a
  * report, or a fixture through ordinary string conversion. Only this package (the HTTP
  * transport) reads it.
  */
final class ApiKey private (secret: String):
  private[embedding] def reveal: String = secret
  override def toString: String = "ApiKey(<redacted>)"

object ApiKey:
  /** A key must be non-blank and contain no whitespace or control characters (it goes into an
    * HTTP header, so a newline could inject a header).
    */
  def of(raw: String): Option[ApiKey] =
    Option(raw)
      .filter(s =>
        s.nonEmpty && !s.exists(c => Character.isWhitespace(c) || Character.isISOControl(c))
      )
      .map(new ApiKey(_))

/** Where the key comes from. Looked up on every `embed` call, so a rotated value is picked up and
  * a missing key fails before any request.
  */
trait ApiKeyLookup:
  def lookup(): Option[ApiKey]

object ApiKeyLookup:
  /** The only variable the key is read from. */
  val EnvironmentVariable: String = "VOYAGE_API_KEY"

  /** Reads [[EnvironmentVariable]] through the `env` lookup the caller passes (the local batch
    * mains pass their own environment map; tests pass a fake map). This environment path is an
    * exception approved only for the local, human-run batch mains (`SemanticIngestMain`,
    * `SemanticSmokeMain`); deployed services obtain the key from AWS Secrets Manager. There is
    * deliberately no variant that reads the process environment by itself.
    */
  def fromEnvironment(env: String => Option[String]): ApiKeyLookup =
    () => env(EnvironmentVariable).flatMap(ApiKey.of)

  /** Removes every occurrence of the key from `text` (used on provider error details). */
  private[embedding] def scrub(text: String, key: Option[ApiKey]): String =
    key.map(_.reveal).filter(_.nonEmpty).fold(text)(k => text.replace(k, "<redacted>"))
