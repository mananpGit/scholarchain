package scholarchain.storage.aws

import scholarchain.core.config.NeptuneConfig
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

import java.net.URI
import java.time.Duration

/** Builds the AWS SDK clients used by the storage adapters. This is the only place in the
  * codebase that builds AWS clients: rag and services receive ports, never clients.
  *
  *   - HTTP: `url-connection-client` only (the build excludes the Apache and Netty clients).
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
  final case class Settings(
      region: String,
      credentials: AwsCredentialsProvider,
      connectTimeout: Duration = Duration.ofSeconds(5),
      socketTimeout: Duration = Duration.ofSeconds(30),
      endpointOverride: Option[URI] = None
  )

  object Settings:
    /** Production settings: the default credential chain for the given region. */
    def runtime(region: String): Settings =
      Settings(region, DefaultCredentialsProvider.builder().build())

  def httpClient(s: Settings): SdkHttpClient =
    UrlConnectionHttpClient
      .builder()
      .connectionTimeout(s.connectTimeout)
      .socketTimeout(s.socketTimeout)
      .build()

  private def overrides: ClientOverrideConfiguration =
    ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry()).build()

  def s3(s: Settings): S3Client =
    val b = S3Client
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides)
    s.endpointOverride.foreach(b.endpointOverride)
    b.build()

  def dynamoDb(s: Settings): DynamoDbClient =
    val b = DynamoDbClient
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides)
    s.endpointOverride.foreach(b.endpointOverride)
    b.build()

  def s3Vectors(s: Settings): S3VectorsClient =
    val b = S3VectorsClient
      .builder()
      .region(Region.of(s.region))
      .credentialsProvider(s.credentials)
      .httpClient(httpClient(s))
      .overrideConfiguration(overrides)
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
      .overrideConfiguration(overrides)
      .endpointOverride(endpoint)
      .build()
