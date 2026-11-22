package scholarchain.storage.ports

import scholarchain.core.validation.AwsNames
import scholarchain.storage.StorageError

/** A secret value. `toString` is redacted and the class has no structural equality, so the value
  * cannot reach a log, an exception, or a report through string conversion. The holder calls
  * [[reveal]] exactly where the value is used (for example to build an HTTP header).
  */
final class Secret private (value: String):
  def reveal: String = value
  override def toString: String = "Secret(<redacted>)"

object Secret:
  /** A non-empty value; `None` for null or empty text. */
  def of(raw: String): Option[Secret] = Option(raw).filter(_.nonEmpty).map(new Secret(_))

/** Port: a secret string by AWS Secrets Manager secret ID (name or ARN). Looked up on every call,
  * so a rotated secret is picked up. An ID that is not a secret name or ARN is refused before any
  * call, and the refusal never echoes the ID (it may be a pasted key). No error ever holds the
  * secret ID, a secret value, or service message text: errors carry the failure class and at most
  * a fixed label (a missing secret is `NotFound("secretsmanager", "<redacted>")`).
  */
trait SecretSource:
  def secretString(secretId: String): Either[StorageError, Secret]

object SecretSource:
  val Redacted: String = "<redacted>"

  def checkSecretId(secretId: String): Either[StorageError, String] =
    if secretId != null && AwsNames.isSecretId(secretId) then Right(secretId)
    else
      Left(
        StorageError.InvalidRecord(
          "SecretId",
          List("not a Secrets Manager secret name or ARN (value not shown)")
        )
      )

  /** `text` with every occurrence of `secret` replaced by [[Redacted]]. */
  def scrub(text: String, secret: String): String =
    if text == null then text
    else if secret == null || secret.isEmpty then text
    else text.replace(secret, Redacted)

  /** `e` with `secret` scrubbed from every text it holds. */
  def scrub(e: StorageError, secret: String): StorageError =
    def s(t: String) = scrub(t, secret)
    e match
      case StorageError.InvalidRecord(t, rs) => StorageError.InvalidRecord(s(t), rs.map(s))
      case StorageError.Conflict(st, k, r) => StorageError.Conflict(s(st), s(k), s(r))
      case StorageError.TooLarge(st, k, b, l) => StorageError.TooLarge(s(st), s(k), b, l)
      case StorageError.NotFound(st, k) => StorageError.NotFound(s(st), s(k))
      case StorageError.MissingOrForbidden(st, k) => StorageError.MissingOrForbidden(s(st), s(k))
      case StorageError.RetriesExhausted(o, n, m) => StorageError.RetriesExhausted(s(o), n, s(m))
      case StorageError.ServiceFailure(o, m) => StorageError.ServiceFailure(s(o), s(m))
      case StorageError.QueryRefused(r) => StorageError.QueryRefused(s(r))
      case StorageError.Unsupported(r) => StorageError.Unsupported(s(r))
      case StorageError.InputFailure(l, m) => StorageError.InputFailure(s(l), s(m))
      case StorageError.LeaseLost(k, r) => StorageError.LeaseLost(s(k), s(r))
      case StorageError.RecordingFailed(o, l) =>
        StorageError.RecordingFailed(scrub(o, secret), scrub(l, secret))
