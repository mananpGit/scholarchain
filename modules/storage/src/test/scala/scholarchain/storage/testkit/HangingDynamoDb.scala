package scholarchain.storage.testkit

import scholarchain.storage.retry.MonotonicClock
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import java.net.SocketTimeoutException
import scala.concurrent.duration.FiniteDuration

/** A [[DynamoDbClient]] stub (no network) that times out on every call: each call advances a
  * virtual clock by `hang` (the time the SDK's API call timeout lets one attempt run) and then
  * throws the I/O timeout the url-connection client raises, which the shared classifier retries.
  * Calls are counted.
  */
final class HangingDynamoDb(hang: FiniteDuration) extends DynamoDbClient:
  private var now = 0L
  var calls: Int = 0
  var closed: Int = 0

  /** The virtual clock; pass it to the retry policy and advance it from the sleeper. */
  val clock: MonotonicClock = () => now
  def advance(d: FiniteDuration): Unit = now += d.toNanos
  def elapsed: FiniteDuration = FiniteDuration(now, java.util.concurrent.TimeUnit.NANOSECONDS)

  def serviceName(): String = "dynamodb"
  def close(): Unit = closed += 1

  private def timeOut(): Nothing =
    calls += 1
    advance(hang)
    throw SdkClientException
      .builder()
      .message("Unable to execute HTTP request: Read timed out")
      .cause(SocketTimeoutException("Read timed out"))
      .build()

  override def getItem(r: GetItemRequest): GetItemResponse = timeOut()
  override def query(r: QueryRequest): QueryResponse = timeOut()
  override def putItem(r: PutItemRequest): PutItemResponse = timeOut()
