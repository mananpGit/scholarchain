package scholarchain.storage.testkit

import scholarchain.storage.vectors.{S3VectorsRules, VectorMetadataCodec}
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.http.{
  AbortableInputStream,
  ExecutableHttpRequest,
  HttpExecuteRequest,
  HttpExecuteResponse,
  SdkHttpClient,
  SdkHttpResponse
}
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3vectors.S3VectorsClient

import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.mutable

/** An in-process S3 Vectors endpoint behind the real SDK client, so tests exercise the SDK's own
  * request marshalling, response unmarshalling, and error mapping (no network, fake credentials).
  *
  * Behaviour, from the API reference
  * (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_GetVectors.html,
  * .../API_S3VectorBuckets_PutVectors.html, .../API_S3VectorBuckets_GetOutputVector.html):
  *   - `PutVectors` stores each vector under its key, replacing an existing one; HTTP 200, empty body.
  *   - `GetVectors` returns the stored vectors among the requested keys; `metadata` and `data` are
  *     included only when `returnMetadata` / `returnData` is true (both default to false); both are
  *     optional in `GetOutputVector`.
  *   - The reference does not say what happens to a requested key that does not exist. By default
  *     it is omitted (`missingKeys = Omit`). `missingKeys = KeyOnly` answers it with a bare `{"key"}`
  *     entry instead, the only other shape the response model allows, so a test can show that the
  *     writer is correct under either.
  *   - `refusePutsWith` answers every `PutVectors` with that HTTP 400 error type and message (fault
  *     injection, for example a `ValidationException`). `refuseFieldList` adds a `fieldList` of
  *     `(path, message)` entries to that error body, the shape of S3 Vectors' `ValidationException`
  *     (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_ValidationExceptionField.html).
  *   - Otherwise `PutVectors` applies the record rules of
  *     [[scholarchain.storage.vectors.S3VectorsRules]] to every vector of the request, against
  *     the index configured here (`distanceMetric`, `nonFilterableKeys`, `indexMode`, defaults
  *     matching the ScholarChain index spec). Any violation refuses the whole request with HTTP 400
  *     `ValidationException`, `message` = the first violation, and a `fieldList` entry per
  *     violation. An empty array in metadata is answered exactly as the service answered the Phase
  *     7 integration run: `Invalid record for key <k>: Empty arrays are not allowed in metadata`,
  *     path `vectors[<i>].metadata`.
  *
  * The credentials are placeholders that match no AWS key format.
  */
final class CannedS3VectorsHttp extends SdkHttpClient:
  import CannedS3VectorsHttp.MissingKeys

  var missingKeys: MissingKeys = MissingKeys.Omit
  var refusePutsWith: Option[(String, String)] = None
  var refuseFieldList: Seq[(String, String)] = Nil
  var distanceMetric: String = "cosine"
  var nonFilterableKeys: Set[String] = VectorMetadataCodec.NonFilterableKeys.toSet
  var indexMode: Option[String] = Some("ENHANCED")

  /** Most vectors in one `ListVectors` page. */
  var listPageCap: Int = 1000
  val stored: mutable.LinkedHashMap[String, ujson.Value] = mutable.LinkedHashMap.empty
  val calls: mutable.ArrayBuffer[(String, ujson.Value)] = mutable.ArrayBuffer.empty

  private def float(v: ujson.Value): Float = v match
    case ujson.Num(n) => n.toFloat
    case ujson.Str(s) => s.toFloat // "NaN", "Infinity", "-Infinity"
    case other => throw IllegalArgumentException(s"not a float: $other")

  private def violations(body: ujson.Value): Seq[S3VectorsRules.Violation] =
    body("vectors").arr.toSeq.zipWithIndex.flatMap { (v, i) =>
      val data = v.obj
        .get("data")
        .flatMap(_.obj.get("float32"))
        .map(_.arr.map(float).toArray)
        .getOrElse(Array.empty[Float])
      S3VectorsRules.vectorViolations(
        i,
        v("key").str,
        data,
        v.obj.get("metadata").collect { case o: ujson.Obj => o },
        distanceMetric,
        nonFilterableKeys,
        indexMode
      )
    }

  private def validationError(
      message: String,
      fields: Seq[(String, String)]
  ): (Int, Map[String, String], String) =
    val err = ujson.Obj("message" -> message)
    if fields.nonEmpty then
      err("fieldList") =
        ujson.Arr.from(fields.map((p, m) => ujson.Obj("path" -> p, "message" -> m)))
    (400, Map("x-amzn-ErrorType" -> "ValidationException"), ujson.write(err))

  private def respond(path: String, body: ujson.Value): (Int, Map[String, String], String) =
    path match
      case "/PutVectors" =>
        refusePutsWith match
          case Some((errorType, message)) =>
            val err = ujson.Obj("message" -> message)
            if refuseFieldList.nonEmpty then
              err("fieldList") = ujson.Arr.from(
                refuseFieldList.map((p, m) => ujson.Obj("path" -> p, "message" -> m))
              )
            (400, Map("x-amzn-ErrorType" -> errorType), ujson.write(err))
          case None =>
            violations(body) match
              case Seq() =>
                body("vectors").arr.foreach(v => stored(v("key").str) = v)
                (200, Map.empty, "{}")
              case vs =>
                validationError(vs.head.message, vs.map(v => v.path -> v.message))
      case "/GetVectors" =>
        val withMetadata = body.obj.get("returnMetadata").exists(_.bool)
        val withData = body.obj.get("returnData").exists(_.bool)
        val out = body("keys").arr.toSeq.map(_.str).flatMap { k =>
          stored.get(k) match
            case Some(v) =>
              val o = ujson.Obj("key" -> k)
              if withMetadata then v.obj.get("metadata").foreach(m => o("metadata") = m)
              if withData then o("data") = v("data")
              Some(o)
            case None =>
              missingKeys match
                case MissingKeys.Omit => None
                case MissingKeys.KeyOnly => Some(ujson.Obj("key" -> k))
        }
        (200, Map.empty, ujson.write(ujson.Obj("vectors" -> ujson.Arr.from(out))))
      case "/ListVectors" =>
        // Keys only, in insertion order; the token is the offset of the next page. A page holds
        // at most `listPageCap` vectors, whatever `maxResults` asks (the service may also return
        // fewer, at 1 MB).
        val start = body.obj.get("nextToken").map(_.str.toInt).getOrElse(0)
        val size = math.min(body.obj.get("maxResults").map(_.num.toInt).getOrElse(500), listPageCap)
        val keys = stored.keys.toVector
        val page = keys.slice(start, start + size)
        val out = ujson.Obj("vectors" -> ujson.Arr.from(page.map(k => ujson.Obj("key" -> k))))
        if start + size < keys.size then out("nextToken") = (start + size).toString
        (200, Map.empty, ujson.write(out))
      case other =>
        (
          400,
          Map("x-amzn-ErrorType" -> "ValidationException"),
          s"""{"message":"no stub for $other"}"""
        )

  def prepareRequest(request: HttpExecuteRequest): ExecutableHttpRequest =
    val path = request.httpRequest().encodedPath()
    val text = scala.jdk.OptionConverters
      .RichOptional(request.contentStreamProvider())
      .toScala
      .map(p => String(p.newStream().readAllBytes(), UTF_8))
      .getOrElse("")
    val body = if text.isBlank then ujson.Obj() else ujson.read(text)
    new ExecutableHttpRequest:
      def call(): HttpExecuteResponse = CannedS3VectorsHttp.this.synchronized {
        calls += path -> body
        val (status, headers, json) = respond(path, body)
        val b =
          SdkHttpResponse.builder().statusCode(status).putHeader("Content-Type", "application/json")
        headers.foreach((k, v) => b.putHeader(k, v))
        HttpExecuteResponse
          .builder()
          .response(b.build())
          .responseBody(AbortableInputStream.create(ByteArrayInputStream(json.getBytes(UTF_8))))
          .build()
      }
      def abort(): Unit = ()

  def close(): Unit = ()

  def putCalls: Int = calls.count(_._1 == "/PutVectors")

  /** A real `S3VectorsClient` wired to this endpoint, with SDK retries off (as in `AwsClients`). */
  def client(): S3VectorsClient =
    S3VectorsClient
      .builder()
      .region(Region.US_EAST_2)
      .endpointOverride(URI.create("https://s3vectors.test.invalid"))
      .credentialsProvider(
        StaticCredentialsProvider.create(
          AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
        )
      )
      .httpClient(this)
      .overrideConfiguration(
        ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry()).build()
      )
      .build()

object CannedS3VectorsHttp:
  /** How `GetVectors` answers a requested key that does not exist. */
  enum MissingKeys:
    case Omit, KeyOnly
