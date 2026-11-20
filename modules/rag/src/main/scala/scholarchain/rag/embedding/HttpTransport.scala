package scholarchain.rag.embedding

import java.io.IOException
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import scala.jdk.CollectionConverters.*

/** One HTTP response. Header names are lower-case. */
final case class HttpReply(status: Int, headers: Map[String, Seq[String]], body: String):
  def header(name: String): Option[String] =
    headers.get(name.toLowerCase(java.util.Locale.ROOT)).flatMap(_.headOption)

/** A transport-level failure (no HTTP status). `reason` names the exception class only, never its
  * message, so nothing from the request can leak through it.
  */
final case class TransportFailure(reason: String, retryable: Boolean)

/** The single HTTP operation the embedding client needs: a JSON POST with a bearer key. Tests
  * substitute a canned stub; production uses [[JdkHttpTransport]].
  */
trait HttpTransport:
  def postJson(
      uri: URI,
      apiKey: ApiKey,
      jsonBody: String,
      timeout: Duration
  ): Either[TransportFailure, HttpReply]

/** [[HttpTransport]] on the JDK's `java.net.http.HttpClient` (no extra dependency). Redirects are
  * not followed, so the key is never sent to another host.
  */
final class JdkHttpTransport(client: HttpClient) extends HttpTransport:
  def postJson(
      uri: URI,
      apiKey: ApiKey,
      jsonBody: String,
      timeout: Duration
  ): Either[TransportFailure, HttpReply] =
    try
      val request = HttpRequest
        .newBuilder(uri)
        .timeout(timeout)
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Authorization", "Bearer " + apiKey.reveal)
        .POST(HttpRequest.BodyPublishers.ofString(jsonBody, UTF_8))
        .build()
      val response = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8))
      val headers = response
        .headers()
        .map()
        .asScala
        .map((k, v) => k.toLowerCase(java.util.Locale.ROOT) -> v.asScala.toSeq)
        .toMap
      Right(HttpReply(response.statusCode(), headers, response.body()))
    catch
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        Left(TransportFailure("InterruptedException", retryable = false))
      case e: IOException =>
        Left(TransportFailure(e.getClass.getSimpleName, retryable = true))
      case e: IllegalArgumentException =>
        Left(TransportFailure(e.getClass.getSimpleName, retryable = false))
      case e: SecurityException =>
        Left(TransportFailure(e.getClass.getSimpleName, retryable = false))

object JdkHttpTransport:
  def default(connectTimeout: Duration = Duration.ofSeconds(10)): JdkHttpTransport =
    JdkHttpTransport(
      HttpClient
        .newBuilder()
        .connectTimeout(connectTimeout)
        .followRedirects(HttpClient.Redirect.NEVER)
        .version(HttpClient.Version.HTTP_1_1)
        .build()
    )
