package scholarchain.storage.secretsmanager

import scholarchain.core.config.{AwsConfig, RequestPathConfig}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{AwsClients, CredentialModules}
import scholarchain.storage.ports.{Secret, SecretSource}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import software.amazon.awssdk.services.secretsmanager.model.{
  GetSecretValueRequest,
  ResourceNotFoundException
}

import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal

/** [[SecretSource]] on AWS Secrets Manager (`GetSecretValue`, current version, read-only). The
  * secret ID is checked with core `AwsNames.isSecretId` before any call. Only `SecretString` is
  * supported (a binary-only secret is refused). Nothing is cached: every call reads the current
  * version, so a rotation is picked up. The value is never logged, never put in an error, and
  * scrubbed from every error built after it was received. The runtime role needs only
  * `secretsmanager:GetSecretValue` on the named secret (and `kms:Decrypt` on its key).
  *
  * The client is built by [[AwsClients.secretsManager]] (url-connection-client, SDK retries off,
  * request-path timeouts); retries go through `RetryPolicy.requestPath` in the runtime source.
  *
  * Errors never hold the secret ID, the value, or SDK message text (the SDK message can name the
  * secret): a missing secret is `NotFound("secretsmanager", "<redacted>")`, and every SDK failure
  * is described by its exception class only ([[RetryPolicy.classOnly]]).
  */
final class SecretsManagerSecretSource(
    client: SecretsManagerClient,
    private[storage] val retry: RetryPolicy,
    ownsClient: Boolean = false
)(using Sleeper, JitterSource)
    extends SecretSource
    with AutoCloseable:
  private val closed = AtomicBoolean(false)

  /** The SDK client (tests read its timeouts). */
  private[storage] def sdkClient: SecretsManagerClient = client

  def secretString(secretId: String): Either[StorageError, Secret] =
    if closed.get then Left(StorageError.Unsupported("secret source is closed"))
    else
      SecretSource.checkSecretId(secretId).flatMap { id =>
        val request = GetSecretValueRequest.builder().secretId(id).build()
        val op = "secretsmanager:GetSecretValue"
        val response: Either[StorageError, Either[StorageError, String]] =
          retry.run(op, RetryPolicy.classOnly) {
            try Right(client.getSecretValue(request).secretString())
            catch
              case _: ResourceNotFoundException =>
                Left(StorageError.NotFound("secretsmanager", SecretSource.Redacted))
          }
        response.flatten.flatMap { value =>
          val result = Option(value) match
            case None =>
              Left(
                StorageError.InvalidRecord(
                  "Secret",
                  List("secret has no SecretString (binary secrets are not supported)")
                )
              )
            case Some(v) =>
              Secret
                .of(v)
                .toRight(StorageError.InvalidRecord("Secret", List("secret string is empty")))
          result.left.map(SecretSource.scrub(_, value))
        }
      }

  /** Closes the client if this source built it; a second call does nothing. */
  def close(): Unit =
    if closed.compareAndSet(false, true) && ownsClient then client.close()

  override def toString: String = "SecretsManagerSecretSource"

object SecretsManagerSecretSource:
  /** The runtime source for `aws.region` with the default credential chain. Refuses, before
    * building anything, when the credential chain may assume a role and the SDK `sts` module is
    * missing (see [[CredentialModules]]). Building makes no network call. The caller closes it.
    */
  def runtime(
      aws: AwsConfig,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, SecretsManagerSecretSource] =
    CredentialModules
      .checkSts(env, CredentialModules.classPresent)
      .left
      .map(m => StorageError.Unsupported(m))
      .flatMap(_ => withSettings(AwsClients.Settings.runtime(aws.region), requestPath))

  private[storage] def withSettings(
      settings: AwsClients.Settings,
      requestPath: RequestPathConfig
  ): Either[StorageError, SecretsManagerSecretSource] =
    try
      given Sleeper = Sleeper.real
      given JitterSource = JitterSource.random()
      Right(
        SecretsManagerSecretSource(
          AwsClients.secretsManager(settings, requestPath),
          RetryPolicy.requestPath(requestPath),
          true
        )
      )
    catch
      case NonFatal(e) =>
        Left(StorageError.ServiceFailure("SecretsManagerSecretSource", e.getClass.getSimpleName))
