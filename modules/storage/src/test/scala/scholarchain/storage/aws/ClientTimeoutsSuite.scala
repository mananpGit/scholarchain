package scholarchain.storage.aws

import scholarchain.core.config.NeptuneConfig
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.core.SdkClient
import software.amazon.awssdk.http.SdkHttpConfigurationOption
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.utils.AttributeMap

import java.time.Duration
import java.util.Optional

/** Every client [[AwsClients]] builds has an API call timeout and an API call attempt timeout,
  * and its url-connection HTTP client has connect and socket timeouts. Built with static fake
  * credentials; nothing is sent.
  */
class ClientTimeoutsSuite extends munit.FunSuite:
  private val settings = AwsClients.Settings(
    "us-east-2",
    StaticCredentialsProvider.create(
      AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
    )
  )
  private val neptune =
    NeptuneConfig("db.example.us-east-2.neptune.amazonaws.com", 8182, true, true, None)

  private def timeouts(c: SdkClient): (Optional[Duration], Optional[Duration]) =
    val o = c.serviceClientConfiguration().overrideConfiguration()
    (o.apiCallAttemptTimeout(), o.apiCallTimeout())

  test("the named timeout constants (reported values)") {
    import AwsClients.Timeouts.*
    assertEquals(Connect, Duration.ofSeconds(5))
    assertEquals(Socket, Duration.ofSeconds(30))
    assertEquals(ApiCallAttempt, Duration.ofSeconds(30))
    assertEquals(ApiCall, Duration.ofSeconds(60))
    assertEquals(settings.connectTimeout, Connect)
    assertEquals(settings.socketTimeout, Socket)
    assertEquals(settings.apiCallAttemptTimeout, ApiCallAttempt)
    assertEquals(settings.apiCallTimeout, ApiCall)
  }

  test("S3, DynamoDB, S3 Vectors and Neptune clients carry the call and attempt timeouts") {
    val clients: Seq[SdkClient] = Seq(
      AwsClients.s3(settings),
      AwsClients.dynamoDb(settings),
      AwsClients.s3Vectors(settings),
      AwsClients.neptuneData(settings, neptune)
    )
    clients.foreach { c =>
      assertEquals(
        timeouts(c),
        (Optional.of(Duration.ofSeconds(30)), Optional.of(Duration.ofSeconds(60))),
        c.serviceName()
      )
    }
    clients.foreach(_.close())
  }

  test("requestPath takes all four timeouts from the request-path configuration") {
    import scholarchain.storage.testkit.RequestPathFixtures.*
    for rp <- Seq(Default, Custom) do
      val r = AwsClients.requestPath(settings, rp)
      assertEquals(
        (r.connectTimeout, r.socketTimeout, r.apiCallAttemptTimeout, r.apiCallTimeout),
        (
          javaDuration(rp.connectTimeout),
          javaDuration(rp.socketTimeout),
          javaDuration(rp.attemptTimeout),
          javaDuration(rp.callTimeout)
        )
      )
      assertEquals(
        (r.region, r.credentials, r.endpointOverride),
        (settings.region, settings.credentials, settings.endpointOverride)
      )
    val custom = AwsClients.requestPath(settings, Custom)
    assertEquals(
      (
        custom.connectTimeout,
        custom.socketTimeout,
        custom.apiCallAttemptTimeout,
        custom.apiCallTimeout
      ),
      (Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3), Duration.ofSeconds(4))
    )
  }

  test("every request-path client carries the configured timeouts; batch clients do not") {
    import scholarchain.storage.testkit.RequestPathFixtures.*
    val rp = Custom
    val clients: Seq[SdkClient] = Seq(
      AwsClients.s3RequestPath(settings, rp),
      AwsClients.dynamoDbRequestPath(settings, rp),
      AwsClients.s3VectorsRequestPath(settings, rp),
      AwsClients.neptuneDataRequestPath(settings, rp, neptune),
      AwsClients.secretsManager(settings, rp)
    )
    clients.foreach(c => assertEquals(timeouts(c), sdkTimeouts(rp), c.serviceName()))
    clients.foreach(_.close())
    val http = AwsClients.httpClient(AwsClients.requestPath(settings, rp))
    val f = classOf[UrlConnectionHttpClient].getDeclaredField("options")
    f.setAccessible(true)
    val options = f.get(http).asInstanceOf[AttributeMap]
    assertEquals(options.get(SdkHttpConfigurationOption.CONNECTION_TIMEOUT), Duration.ofSeconds(1))
    assertEquals(options.get(SdkHttpConfigurationOption.READ_TIMEOUT), Duration.ofSeconds(2))
    http.close()
  }

  test("settings' own timeouts reach the data clients") {
    val s = settings.copy(
      apiCallAttemptTimeout = Duration.ofSeconds(7),
      apiCallTimeout = Duration.ofSeconds(9)
    )
    val d = AwsClients.dynamoDb(s)
    assertEquals(
      timeouts(d),
      (Optional.of(Duration.ofSeconds(7)), Optional.of(Duration.ofSeconds(9)))
    )
    d.close()
  }

  test("the url-connection HTTP client has the connect and socket timeouts") {
    val http = AwsClients.httpClient(settings)
    assert(http.isInstanceOf[UrlConnectionHttpClient])
    // The client exposes no getter; read its resolved options (test-only reflection).
    val f = classOf[UrlConnectionHttpClient].getDeclaredField("options")
    f.setAccessible(true)
    val options = f.get(http).asInstanceOf[AttributeMap]
    assertEquals(options.get(SdkHttpConfigurationOption.CONNECTION_TIMEOUT), Duration.ofSeconds(5))
    assertEquals(options.get(SdkHttpConfigurationOption.READ_TIMEOUT), Duration.ofSeconds(30))
    http.close()
  }
