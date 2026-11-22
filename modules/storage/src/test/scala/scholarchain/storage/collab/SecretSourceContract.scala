package scholarchain.storage.collab

import scholarchain.storage.{StorageError, orThrow}
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.fakes.InMemorySecretSource
import scholarchain.storage.ports.{Secret, SecretSource}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.secretsmanager.SecretsManagerSecretSource
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import software.amazon.awssdk.services.secretsmanager.model.*

import scala.concurrent.duration.*

/** Placeholder secret values: never real keys. */
object SecretFixtures:
  val Name = "scholarchain/test/llm-api-key"
  val Arn = "arn:aws:secretsmanager:us-east-2:111122223333:secret:scholarchain/test/other-AbCdEf"
  val Value = "placeholder-value-not-a-real-key-7f3a"
  val OtherValue = "placeholder-other-value-91c2"
  val values: Map[String, String] = Map(Name -> Value, Arn -> OtherValue)

  /** A secret ID shaped like a pasted API key (not a real key). */
  val KeyShapedId = "sk-ant-api03-AAAA_bbbb-CCCC"

  /** A marker placed in every stubbed SDK message, so a leaked message is detectable. */
  val SdkMarker = "SDKMSG-7731"

  /** No error text holds `id`, a fixture value, or SDK message text. */
  def assertNoLeak(r: Either[StorageError, Secret], id: String)(using munit.Location): Unit =
    val text = r.toString
    for bad <- Seq(id, Value, OtherValue, SdkMarker) do
      munit.Assertions.assert(!text.contains(bad), s"leaked '$bad' in: $text")

/** The behaviour every [[SecretSource]] must have. */
abstract class SecretSourceContract extends munit.FunSuite:
  import SecretFixtures.*

  def source(values: Map[String, String]): SecretSource

  test("a secret by name or ARN; the Secret's toString is redacted") {
    val s = source(values)
    val a = s.secretString(Name)
    assertEquals(a.map(_.reveal), Right(Value))
    assertEquals(s.secretString(Arn).map(_.reveal), Right(OtherValue))
    assertEquals(a.toOption.get.toString, "Secret(<redacted>)")
    assert(!a.toString.contains(Value), a.toString)
  }

  test("an unknown secret is NotFound with a fixed label, never the ID") {
    assertEquals(
      source(values).secretString("scholarchain/test/missing"),
      Left(StorageError.NotFound("secretsmanager", SecretSource.Redacted))
    )
  }

  test("a key-shaped unknown ID is never echoed (NotFound, or refused if core rejects it)") {
    val r = source(values).secretString(KeyShapedId)
    assert(
      r == Left(StorageError.NotFound("secretsmanager", SecretSource.Redacted)) ||
        r.left.exists(_.isInstanceOf[StorageError.InvalidRecord]),
      r.toString
    )
    assertNoLeak(r, KeyShapedId)
  }

  test("an invalid secret ID is refused and never echoed (it may be a pasted key)") {
    val s = source(values)
    for bad <- Seq("sk-ant-pasted key with spaces", "", "a\nb", null) do
      val r = s.secretString(bad)
      assert(r.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), s"$bad -> $r")
      if bad != null && bad.nonEmpty then assert(!r.toString.contains(bad), r.toString)
  }

  test("an empty secret string is refused") {
    val r = source(Map(Name -> "")).secretString(Name)
    assert(r.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), r.toString)
  }

class FakeSecretSourceContractSuite extends SecretSourceContract:
  def source(values: Map[String, String]): SecretSource = InMemorySecretSource(values)

  test("the fake's toString shows no value") {
    assert(!InMemorySecretSource(SecretFixtures.values).toString.contains(SecretFixtures.Value))
  }

/** A Secrets Manager stub (no network): serves `values`, `binary` IDs as binary-only secrets, and
  * throws `failures` throttling errors first. Records every request.
  */
final class StubSecretsManager(
    values: Map[String, String],
    binary: Set[String] = Set.empty,
    var failures: Int = 0,
    failure: () => Throwable = () =>
      AwsServiceException
        .builder()
        .statusCode(400)
        .message("Rate exceeded")
        .awsErrorDetails(AwsErrorDetails.builder().errorCode("ThrottlingException").build())
        .build()
) extends SecretsManagerClient:
  var requests: Vector[GetSecretValueRequest] = Vector.empty
  var closed = 0
  def serviceName(): String = "secretsmanager"
  def close(): Unit = closed += 1
  override def getSecretValue(r: GetSecretValueRequest): GetSecretValueResponse =
    requests :+= r
    if failures > 0 then
      failures -= 1
      throw failure()
    val id = r.secretId()
    if binary(id) then
      GetSecretValueResponse.builder().name(id).secretBinary(SdkBytes.fromUtf8String("bin")).build()
    else
      values.get(id) match
        case Some(v) => GetSecretValueResponse.builder().name(id).secretString(v).build()
        case None =>
          throw ResourceNotFoundException
            .builder()
            .message(s"${SecretFixtures.SdkMarker} Secrets Manager can't find the secret $id.")
            .build()

class SecretsManagerSecretSourceContractSuite extends SecretSourceContract:
  import SecretFixtures.*
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)
  private val retry = RetryPolicy(3, 1.milli, 1.milli, 0.0)

  def source(values: Map[String, String]): SecretSource =
    SecretsManagerSecretSource(StubSecretsManager(values), retry)

  test("adapter: an invalid ID makes no call") {
    val stub = StubSecretsManager(values)
    SecretsManagerSecretSource(stub, retry).secretString("not a secret id")
    assertEquals(stub.requests, Vector.empty)
  }

  test("adapter: GetSecretValue names the ID only (current version); nothing is cached") {
    val stub = StubSecretsManager(values)
    val s = SecretsManagerSecretSource(stub, retry)
    s.secretString(Name)
    s.secretString(Name)
    assertEquals(stub.requests.map(_.secretId()), Vector(Name, Name))
    assert(stub.requests.forall(r => r.versionId() == null && r.versionStage() == null))
  }

  test("adapter: throttling is retried by the shared policy, then exhausted") {
    val ok = StubSecretsManager(values, failures = 2)
    assertEquals(
      SecretsManagerSecretSource(ok, retry).secretString(Name).map(_.reveal),
      Right(Value)
    )
    assertEquals(ok.requests.size, 3)
    val bad = StubSecretsManager(values, failures = 5)
    val r = SecretsManagerSecretSource(bad, retry).secretString(Name)
    assert(r.left.exists(_.isInstanceOf[StorageError.RetriesExhausted]), r.toString)
    assertEquals(bad.requests.size, 3)
  }

  test("adapter: a binary-only secret is refused without its bytes") {
    val r =
      SecretsManagerSecretSource(StubSecretsManager(values, Set(Name)), retry).secretString(Name)
    assert(r.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), r.toString)
  }

  test("adapter: an access-denied error is a ServiceFailure and holds no secret value") {
    val denied = () =>
      AwsServiceException
        .builder()
        .statusCode(400)
        .message("User is not authorized to perform secretsmanager:GetSecretValue")
        .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException").build())
        .build()
    val stub = StubSecretsManager(values, failures = 1, failure = denied)
    val r = SecretsManagerSecretSource(stub, retry).secretString(Name)
    assert(r.left.exists(_.isInstanceOf[StorageError.ServiceFailure]), r.toString)
    assert(!r.toString.contains(Value))
    assertEquals(stub.requests.size, 1)
  }

  // ---- F6: no error names the secret ID, a value, or SDK message text -----------------------

  /** An AWS service error whose message names `id` and carries the SDK marker. */
  private def awsError(status: Int, code: String, id: String): () => Throwable = () =>
    AwsServiceException
      .builder()
      .statusCode(status)
      .message(s"$SdkMarker $code on secret $id (arn:aws:secretsmanager:...:secret:$id)")
      .awsErrorDetails(
        AwsErrorDetails.builder().errorCode(code).errorMessage(s"$SdkMarker $id").build()
      )
      .build()

  /** Runs `scenario` for a plain name and for the key-shaped ID. With the plain name the error
    * class must be `expected`; core may refuse the key-shaped ID before any call (InvalidRecord),
    * which is also leak-free.
    */
  private def forBothIds(expected: Class[?])(
      scenario: String => Either[StorageError, Secret]
  )(using munit.Location): Unit =
    for id <- Seq("scholarchain/test/llm-key-Zq9", KeyShapedId) do
      val r = scenario(id)
      assertNoLeak(r, id)
      val ok =
        r.left.exists(e => expected.isInstance(e)) ||
          (id == KeyShapedId && r.left.exists(_.isInstanceOf[StorageError.InvalidRecord]))
      assert(ok, s"$id -> $r")

  test("adapter F6: not-found holds no ID and no SDK message") {
    forBothIds(classOf[StorageError.NotFound]) { id =>
      SecretsManagerSecretSource(StubSecretsManager(Map.empty), retry).secretString(id)
    }
  }

  test("adapter F6: access-denied is ServiceFailure(op, class) with no ID or SDK message") {
    forBothIds(classOf[StorageError.ServiceFailure]) { id =>
      val stub =
        StubSecretsManager(
          values,
          failures = 1,
          failure = awsError(400, "AccessDeniedException", id)
        )
      val r = SecretsManagerSecretSource(stub, retry).secretString(id)
      r.left.foreach {
        case StorageError.ServiceFailure(op, m) =>
          assertEquals((op, m), ("secretsmanager:GetSecretValue", "AwsServiceException"))
        case _ => ()
      }
      r
    }
  }

  test("adapter F6: throttled until exhausted holds no ID or SDK message") {
    forBothIds(classOf[StorageError.RetriesExhausted]) { id =>
      val stub =
        StubSecretsManager(
          values,
          failures = 99,
          failure = awsError(400, "ThrottlingException", id)
        )
      val r = SecretsManagerSecretSource(stub, retry).secretString(id)
      r.left.foreach {
        case StorageError.RetriesExhausted(_, n, m) =>
          assertEquals((n, m), (3, "AwsServiceException"))
        case _ => ()
      }
      r
    }
  }

  test("adapter F6: malformed responses hold no ID, value or SDK message") {
    // A response the SDK could not unmarshal (its message names the secret).
    forBothIds(classOf[StorageError.ServiceFailure]) { id =>
      val unmarshal =
        () => SdkClientException.builder().message(s"$SdkMarker Unable to unmarshall $id").build()
      SecretsManagerSecretSource(
        StubSecretsManager(values, failures = 1, failure = unmarshal),
        retry
      )
        .secretString(id)
    }
    // A binary-only secret, and an empty SecretString.
    forBothIds(classOf[StorageError.InvalidRecord]) { id =>
      SecretsManagerSecretSource(StubSecretsManager(Map(id -> Value), Set(id)), retry)
        .secretString(id)
    }
    forBothIds(classOf[StorageError.InvalidRecord]) { id =>
      SecretsManagerSecretSource(StubSecretsManager(Map(id -> "")), retry).secretString(id)
    }
  }

  // ---- F4: the request-path bound ------------------------------------------------------------

  test("adapter F4: a lookup that times out on every call fails within the configured budget") {
    import scholarchain.storage.testkit.RequestPathFixtures
    for rp <- Seq(RequestPathFixtures.Default, RequestPathFixtures.Custom) do
      var now = 0L
      val clock: scholarchain.storage.retry.MonotonicClock = () => now
      given Sleeper = d => now += d.toNanos
      given JitterSource = JitterSource.fixed(0.999)
      val hang = () =>
        // The SDK's API call timeout ends each attempt after the configured callTimeout.
        now += rp.callTimeout.toNanos
        SdkClientException
          .builder()
          .message(s"$SdkMarker Read timed out")
          .cause(java.net.SocketTimeoutException("Read timed out"))
          .build()
      val stub = StubSecretsManager(values, failures = Int.MaxValue, failure = hang)
      val r = SecretsManagerSecretSource(stub, RetryPolicy.requestPath(rp).withClock(clock))
        .secretString(Name)
      assert(r.left.exists(_.isInstanceOf[StorageError.RetriesExhausted]), r.toString)
      assertNoLeak(r, Name)
      assert(stub.requests.size <= rp.maxAttempts, stub.requests.size)
      assert(now.nanos <= rp.totalBudget, now.nanos.toString)
  }

  test("adapter F4: the runtime-built source carries the configured policy and client timeouts") {
    import scholarchain.storage.testkit.RequestPathFixtures.*
    val settings = AwsClients.Settings(
      "us-east-2",
      StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
      )
    )
    val s = SecretsManagerSecretSource.withSettings(settings, Custom).orThrow
    assertEquals(s.retry, RetryPolicy.requestPath(Custom))
    val o = s.sdkClient.serviceClientConfiguration().overrideConfiguration()
    assertEquals((o.apiCallAttemptTimeout(), o.apiCallTimeout()), sdkTimeouts(Custom))
    s.close()
  }

  test("adapter: closed sources refuse; the runtime-built source closes its client once") {
    val stub = StubSecretsManager(values)
    val owned = SecretsManagerSecretSource(stub, retry, ownsClient = true)
    owned.close()
    owned.close()
    assertEquals(stub.closed, 1)
    assert(owned.secretString(Name).left.exists(_.isInstanceOf[StorageError.Unsupported]))
    val borrowed = StubSecretsManager(values)
    SecretsManagerSecretSource(borrowed, retry).close()
    assertEquals(borrowed.closed, 0)
  }

  test("adapter: built from settings with static fake credentials, without a call") {
    val settings = AwsClients.Settings(
      "us-east-2",
      StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
      )
    )
    val s = SecretsManagerSecretSource.withSettings(
      settings,
      scholarchain.storage.testkit.RequestPathFixtures.Default
    )
    assert(s.isRight, s.toString)
    assertEquals(s.toOption.get.toString, "SecretsManagerSecretSource")
    s.foreach(_.close())
  }

class SecretScrubSuite extends munit.FunSuite:
  import SecretFixtures.Value

  test("scrub removes the value from every StorageError text, nested included") {
    val errors = Seq(
      StorageError.InvalidRecord(s"t$Value", List(s"r $Value")),
      StorageError.Conflict(Value, Value, Value),
      StorageError.TooLarge(Value, Value, 1, 2),
      StorageError.NotFound(Value, Value),
      StorageError.MissingOrForbidden(Value, Value),
      StorageError.RetriesExhausted(Value, 3, Value),
      StorageError.ServiceFailure(Value, s"x${Value}y"),
      StorageError.QueryRefused(Value),
      StorageError.Unsupported(Value),
      StorageError.InputFailure(Value, Value),
      StorageError.LeaseLost(Value, Value),
      StorageError.RecordingFailed(
        StorageError.Unsupported(Value),
        StorageError.NotFound(Value, "k")
      )
    )
    errors.foreach { e =>
      val s = SecretSource.scrub(e, Value)
      assert(!s.toString.contains(Value), s.toString)
      assert(s.toString.contains(SecretSource.Redacted), s.toString)
    }
    assertEquals(SecretSource.scrub("abc", ""), "abc")
    assertEquals(SecretSource.scrub("abc", null), "abc")
  }

  test("Secret: no structural equality, empty and null refused") {
    assertEquals(Secret.of(""), None)
    assertEquals(Secret.of(null), None)
    assertNotEquals(Secret.of("x").get, Secret.of("x").get)
  }
