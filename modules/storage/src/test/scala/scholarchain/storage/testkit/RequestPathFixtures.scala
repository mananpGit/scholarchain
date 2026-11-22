package scholarchain.storage.testkit

import scholarchain.core.config.RequestPathConfig
import scholarchain.storage.retry.{MonotonicClock, Sleeper}
import software.amazon.awssdk.core.exception.SdkClientException

import java.net.SocketTimeoutException
import java.time.Duration
import java.util.Optional
import scala.concurrent.duration.*

/** Request-path configurations for tests. `Custom` differs from the reference defaults in every
  * field, so a test that sees its values knows they came from configuration. Its budget (11 s)
  * stops a third 4 s attempt although `maxAttempts` is 3.
  */
object RequestPathFixtures:
  val Default: RequestPathConfig = RequestPathConfig.Default
  val Custom: RequestPathConfig =
    RequestPathConfig(1.second, 2.seconds, 3.seconds, 4.seconds, 3, 11.seconds)

  def javaDuration(d: FiniteDuration): Duration = Duration.ofMillis(d.toMillis)

  /** The (attempt, call) override timeouts a request-path client built from `rp` carries. */
  def sdkTimeouts(rp: RequestPathConfig): (Optional[Duration], Optional[Duration]) =
    (Optional.of(javaDuration(rp.attemptTimeout)), Optional.of(javaDuration(rp.callTimeout)))

/** A virtual clock and a call counter for hanging stubs. Each [[timeOut]] advances the clock by
  * `hang` (how long the SDK's API call timeout lets one attempt run) and throws the url-connection
  * read timeout, which the shared classifier retries.
  */
final class VirtualTimeouts(hang: FiniteDuration):
  private var now = 0L
  var calls: Int = 0
  val clock: MonotonicClock = () => now
  val sleeper: Sleeper = d => now += d.toNanos
  def elapsed: FiniteDuration = now.nanos
  def timeOut(): Nothing =
    calls += 1
    now += hang.toNanos
    throw SdkClientException
      .builder()
      .message("Unable to execute HTTP request: Read timed out")
      .cause(SocketTimeoutException("Read timed out"))
      .build()
