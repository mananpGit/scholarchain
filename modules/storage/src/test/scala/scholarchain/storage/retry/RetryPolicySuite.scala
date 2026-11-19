package scholarchain.storage.retry

import scholarchain.storage.StorageError
import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.core.exception.SdkClientException

import scala.collection.mutable
import scala.concurrent.duration.*

/** The one shared retry policy: backoff shape, classification, attempt accounting. */
class RetryPolicySuite extends munit.FunSuite:
  private def aws(status: Int, code: String = "Err"): AwsServiceException =
    AwsServiceException
      .builder()
      .statusCode(status)
      .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage(code).build())
      .message(code)
      .build()

  private final class Recorder extends Sleeper:
    val waits = mutable.ArrayBuffer.empty[FiniteDuration]
    def sleep(d: FiniteDuration): Unit = waits += d

  private val policy = RetryPolicy(4, 100.millis, 300.millis, 1.0)

  test("capped exponential backoff with full jitter") {
    assertEquals(policy.delayFor(1, 0.999999), 99.millis)
    assertEquals(policy.delayFor(2, 0.999999), 199.millis)
    assertEquals(policy.delayFor(3, 0.999999), 299.millis, "capped at maxDelay")
    assertEquals(policy.delayFor(10, 0.5), 150.millis)
    assertEquals(policy.delayFor(3, 0.0), 0.millis, "full jitter can wait zero")
    assertEquals(policy.copy(jitter = 0.0).delayFor(2, 0.3), 200.millis)
  }

  test("classification: throttling, 429 and 5xx and I/O retry; 4xx and others do not") {
    assert(RetryClassifier.isRetryable(aws(429, "TooManyRequestsException")))
    assert(RetryClassifier.isRetryable(aws(503, "ServiceUnavailableException")))
    assert(RetryClassifier.isRetryable(aws(500, "InternalServerError")))
    assert(
      RetryClassifier.isRetryable(aws(400, "ThrottlingException")),
      "SDK throttling codes at 400"
    )
    assert(
      RetryClassifier.isRetryable(
        SdkClientException.builder().cause(java.io.IOException("reset")).build()
      )
    )
    assert(RetryClassifier.isRetryable(TransientStoreFailure("x")))
    assert(!RetryClassifier.isRetryable(aws(400, "ConditionalCheckFailedException")))
    assert(
      RetryClassifier.isRetryable(aws(409, "ConditionalRequestConflict")),
      "S3 concurrent conditional write"
    )
    assert(!RetryClassifier.isRetryable(aws(409, "BucketAlreadyExists")), "other 409s are answers")
    assert(!RetryClassifier.isRetryable(aws(403, "AccessDenied")))
    assert(!RetryClassifier.isRetryable(IllegalStateException("bug")))
  }

  test("retries transient failures, then succeeds, reporting attempts") {
    given r: Recorder = Recorder()
    given JitterSource = JitterSource.fixed(0.5)
    var calls = 0
    val result = policy.runCounted("op") {
      calls += 1
      if calls < 3 then throw aws(503) else "ok"
    }
    assertEquals(result, Right(("ok", 3)))
    assertEquals(r.waits.toSeq, Seq(50.millis, 100.millis))
  }

  test("gives up after maxAttempts with RetriesExhausted; non-retryable fails at once") {
    given r: Recorder = Recorder()
    given JitterSource = JitterSource.fixed(0.0)
    var calls = 0
    policy.run("op") { calls += 1; throw aws(429) } match
      case Left(StorageError.RetriesExhausted(_, attempts, _)) => assertEquals(attempts, 4)
      case other => fail(s"unexpected $other")
    assertEquals(calls, 4)
    calls = 0
    assert(
      policy
        .run("op") { calls += 1; throw aws(400, "ValidationException") }
        .left
        .exists(_.isInstanceOf[StorageError.ServiceFailure])
    )
    assertEquals(calls, 1)
  }

  test("rate limiter spaces calls") {
    var now = 0L
    val clock: MonotonicClock = () => now
    val r = Recorder()
    val s: Sleeper = d => { r.sleep(d); now += d.toNanos }
    val limiter = RateLimiter(10.0, clock, s)
    (1 to 4).foreach(_ => limiter.acquire())
    assertEquals(r.waits.map(_.toMillis).toSeq, Seq(100L, 100L, 100L))
  }

  test("the default policy is bounded") {
    assertEquals(RetryPolicy.Default.maxAttempts, 6)
    assert(RetryPolicy.Default.maxDelay <= 5.seconds)
  }
