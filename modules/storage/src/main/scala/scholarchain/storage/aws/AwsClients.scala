package scholarchain.storage.aws

import scholarchain.core.config.{NeptuneConfig, RequestPathConfig}
import software.amazon.awssdk.auth.credentials.{AwsCredentialsProvider, DefaultCredentialsProvider}
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.http.SdkHttpClient
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient

import java.net.URI
import java.time.Duration
import scala.concurrent.duration.FiniteDuration

/** Builds the AWS SDK clients used by the storage adapters. This is the only place in the
  * codebase that builds AWS clients: rag and services receive ports, never clients.
  *
  *   - HTTP: `url-connection-client` only (the build excludes the Apache and Netty clients), with
  *     explicit connect and socket timeouts.
  *   - Timeouts: every client has an API call timeout and an API call attempt timeout, so a hung
  *     call fails instead of stalling a request or a load. Batch and loader clients use
  *     [[Timeouts]] (no configuration key exists for them). Request-path clients (`*RequestPath`,
  *     [[secretsManager]]) use `scholarchain.storage.request-path` ([[requestPath]]).
  *   - Credentials: the SDK default provider chain (runtime role, SSO profile, or environment) in
  *     production. No key, secret, profile name, or endpoint is ever read or written here. Tests
  *     pass a static fake provider and never send a request.
  *   - Retries: switched off in the SDK, because [[scholarchain.storage.retry.RetryPolicy]] is the
  *     one shared retry layer.
  *   - Region: from `scholarchain.aws.region` (configuration), never hardcoded.
  *
  * Building a client performs no network call.
  */
object AwsClients:
  /** Client timeouts. With SDK retries off, one call is one attempt; the call timeout also bounds
    * request marshalling and credential resolution.
    */
  object Timeouts:
    val Connect: Duration = Duration.ofSeconds(5)
    val Socket: Duration = Duration.ofSeconds(30)
    val ApiCallAttempt: Duration = Duration.ofSeconds(30)
    val ApiCall: Duration = Duration.ofSeconds(60)

  final case class Settings(
      region: String,
      credentials: AwsCredentialsProvider,
      connectTimeout: Duration = Timeouts.Connect,
      socketTimeout: Duration = Timeouts.Socket,
      endpointOverride: Option[URI] = None,
      apiCallAttemptTimeout: Duration = Timeouts.ApiCallAttempt,
      apiCallTimeout: Duration = Timeouts.ApiCall
  )

  object Settings:
    /** Production settings: the default credential chain for the given region. */
    def runtime(region: String): Settings =
      Settings(region, DefaultCredentialsProvider.builder().build())

  /** `s` with the four timeouts of `scholarchain.storage.request-path` (region, credentials and
    * endpoint are kept). Used for every client that serves a request; batch and loader clients
    * keep [[Timeouts]].
    */
  def requestPath(s: Settings, rp: RequestPathConfig): Settings =
    def d(f: FiniteDuration) = Duration.ofMillis(f.toMillis)
    s.copy(
      connectTimeout = d(rp.connectTimeout),
      socketTimeout = d(rp.socketTimeout),
      apiCallAttemptTimeout = d(rp.attemptTimeout),
      apiCallTimeout = d(rp.callTimeout)
    )

  def httpClient(s: Settings): SdkHttpClient =
    UrlConnectionHttpClient
      .builder()
      .connectionTimeout(s.connectTimeout)
      .socketTimeout(s.socketTimeout)
      .build()

  private def overrides(attempt: Duration, call: Duration): ClientOverrideConfiguration =
    ClientOverrideConfiguration
      .builder()
      .retryStrategy(AwsRetryStrategy.doNotRetry())
      .apiCallAttemptTimeout(attempt)
      .apiCallTimeout(call)
      .build()

  private def overrides(s: Settings): ClientOverrideConfiguration =
    overrides(s.apiCallAttemptTimeout, s.apiCallTimeout)

  def s3(s: Settings): S3Client =
    val b = S3Client
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides(s))
    s.endpointOverride.foreach(b.endpointOverride)
    b.build()

  def dynamoDb(s: Settings): DynamoDbClient =
    val b = DynamoDbClient
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides(s))
    s.endpointOverride.foreach(b.endpointOverride)
    b.build()

  def s3Vectors(s: Settings): S3VectorsClient =
    val b = S3VectorsClient
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides(s))
    s.endpointOverride.foreach(b.endpointOverride)
    b.build()

  /** Request-path S3 client (runtime artifacts, excerpts). Loaders keep [[s3]]. */
  def s3RequestPath(s: Settings, rp: RequestPathConfig): S3Client = s3(requestPath(s, rp))

  /** Request-path DynamoDB client. Loaders keep [[dynamoDb]]. */
  def dynamoDbRequestPath(s: Settings, rp: RequestPathConfig): DynamoDbClient =
    dynamoDb(requestPath(s, rp))

  /** Request-path S3 Vectors client. The Phase 8 ingest writes keep [[s3Vectors]]. */
  def s3VectorsRequestPath(s: Settings, rp: RequestPathConfig): S3VectorsClient =
    s3Vectors(requestPath(s, rp))

  /** Request-path Neptune data-plane client. Bulk loading keeps [[neptuneData]]. */
  def neptuneDataRequestPath(
      s: Settings,
      rp: RequestPathConfig,
      neptune: NeptuneConfig
  ): NeptunedataClient =
    neptuneData(requestPath(s, rp), neptune)

  /** The Secrets Manager client. It is only read on the request path, so it always has the
    * request-path timeouts.
    */
  def secretsManager(settings: Settings, rp: RequestPathConfig): SecretsManagerClient =
    val s = requestPath(settings, rp)
    val b = SecretsManagerClient
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides(s))
    s.endpointOverride.foreach(b.endpointOverride)
    b.build()

  /** The Neptune data-plane client for the configured cluster endpoint. With IAM auth the SDK signs
    * every request with SigV4 for the `neptune-db` service. Reached through the SSH tunnel to the
    * bastion; see STORAGE-DESIGN.md, "Bastion and tunnel".
    */
  def neptuneData(s: Settings, neptune: NeptuneConfig): NeptunedataClient =
    val endpoint = s.endpointOverride.getOrElse(
      URI.create(s"https://${neptune.endpoint}:${neptune.port}")
    )
    NeptunedataClient
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides(s))
      .endpointOverride(endpoint)
      .build()
