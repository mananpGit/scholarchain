package scholarchain.storage.testkit

import scholarchain.storage.retry.{MonotonicClock, Sleeper}
import software.amazon.awssdk.awscore.AwsRequest
import software.amazon.awssdk.core.exception.ApiCallTimeoutException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import scala.concurrent.duration.*

/** A [[DynamoDbClient]] stub (no network) that answers slowly but correctly: each call advances a
  * virtual clock by the delay of its operation and then delegates to `inner` (a [[StubDynamoDb]]).
  *
  * With `honourOverride`, it behaves as the SDK does with a request-level `apiCallTimeout`: a call
  * whose delay exceeds that timeout advances the clock by the timeout only and throws
  * `ApiCallTimeoutException`. Without it, the request override is ignored (an attempt that runs
  * past its timeout, for example the SDK's cancel latency), so a test can see that no further
  * call starts after the deadline. The start time and the override of every call are recorded.
  */
final class SlowDynamoDb(
    inner: StubDynamoDb,
    getDelay: FiniteDuration,
    putDelay: FiniteDuration,
    honourOverride: Boolean = true
) extends DynamoDbClient:
  private var now = 0L
  val clock: MonotonicClock = () => now
  val sleeper: Sleeper = d => now += d.toNanos
  def elapsed: FiniteDuration = now.nanos

  /** (operation, start on the virtual clock, request-level apiCallTimeout if any). */
  var started: Vector[(String, FiniteDuration, Option[FiniteDuration])] = Vector.empty
  def calls(op: String): Int = started.count(_._1 == op)

  def serviceName(): String = "dynamodb"
  def close(): Unit = inner.close()

  private def timeoutOf(r: AwsRequest): Option[FiniteDuration] =
    val o = r.overrideConfiguration()
    if o.isPresent && o.get.apiCallTimeout().isPresent then
      Some(o.get.apiCallTimeout().get.toMillis.millis)
    else None

  private def slow[A](op: String, r: AwsRequest, delay: FiniteDuration)(answer: => A): A =
    val t = timeoutOf(r)
    started :+= ((op, elapsed, t))
    t match
      case Some(limit) if honourOverride && limit < delay =>
        now += limit.toNanos
        throw ApiCallTimeoutException.create(limit.toMillis)
      case _ =>
        now += delay.toNanos
        answer

  override def getItem(r: GetItemRequest): GetItemResponse =
    slow("GetItem", r, getDelay)(inner.getItem(r))

  override def putItem(r: PutItemRequest): PutItemResponse =
    slow("PutItem", r, putDelay)(inner.putItem(r))

  override def query(r: QueryRequest): QueryResponse =
    slow("Query", r, getDelay)(inner.query(r))
