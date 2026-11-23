package scholarchain.services.http

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import scholarchain.services.api.{ApiError, ErrorCode}

import java.io.InputStream
import java.net.InetSocketAddress
import java.util.concurrent.{
  ArrayBlockingQueue,
  RejectedExecutionException,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeUnit
}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** The HTTP transport: the JDK's built-in `com.sun.net.httpserver.HttpServer` (module
  * `jdk.httpserver`), so no third-party HTTP stack (Netty, Apache HTTP) is on the runtime
  * classpath. It only converts exchanges to [[ApiRequest]] / [[ApiResponse]]; all behaviour is in
  * the [[Router]].
  *
  * Threads (review M2). No handler ever runs on the server's dispatcher thread:
  *   - front pool (`frontThreads`, queue `frontQueue`): the server's executor. It only looks at
  *     the method and path. Operations routes ([[inline]]: `GET /healthz`, `/readyz`,
  *     `/metrics`) are answered here; they read no body and no dependency, so they stay prompt
  *     however long queries are held. Every other exchange is handed to the API pool.
  *   - API pool (`apiThreads`, queue `apiQueue`): reads the body and runs the router. A full API
  *     pool refuses at once with 503 `CAPACITY_EXHAUSTED` (answered from the front thread through
  *     `refuse`), so held synchronous queries cannot starve liveness or readiness.
  *   - A full front queue hands the exchange to the overflow pool (`overflowThreads`, queue
  *     `overflowQueue`), which answers 503 `CAPACITY_EXHAUSTED` with `Connection: close` (review
  *     m-8). Only when the overflow pool is full as well is the exchange dropped (counted); the
  *     dispatcher is never blocked and never runs a handler.
  *
  * Body bound: a `Content-Length` above `maxBodyBytes` is not read at all, and a body without a
  * length is read up to `maxBodyBytes + 1` bytes; either way the router answers 413 and the
  * connection is closed. Pass the router the same `maxBodyBytes`.
  */
final class JdkHttpServer(
    handler: ApiRequest => ApiResponse,
    refuse: (ApiRequest, ApiError) => ApiResponse,
    host: String,
    port: Int,
    maxBodyBytes: Int,
    apiThreads: Int = 32,
    apiQueue: Int = 64,
    frontThreads: Int = 4,
    frontQueue: Int = 1024,
    overflowThreads: Int = 2,
    overflowQueue: Int = 256
):
  private val counter = AtomicInteger(0)
  private def factory(name: String): ThreadFactory = r =>
    val t = Thread(r, s"scholarchain-http-$name-${counter.incrementAndGet()}")
    t.setDaemon(true)
    t

  /** Exchanges dropped because the front queue was full. */
  val dropped: AtomicLong = AtomicLong(0)

  /** Set on overflow threads: every exchange they run is answered 503 at once (review m-8). */
  private val refusing = ThreadLocal.withInitial[java.lang.Boolean](() => false)

  /** Exchanges answered 503 because the front queue was full. */
  val refusedOverflow: AtomicLong = AtomicLong(0)

  /** A full front queue hands the exchange to a small overflow pool that only answers 503
    * `CAPACITY_EXHAUSTED` and closes the connection; only when that pool is full too is the
    * exchange dropped (counted in [[dropped]]). The dispatcher thread never runs a handler.
    */
  private val overflow = ThreadPoolExecutor(
    1,
    overflowThreads,
    30,
    TimeUnit.SECONDS,
    ArrayBlockingQueue[Runnable](overflowQueue),
    r => {
      val t = Thread(
        () => { refusing.set(true); r.run() },
        s"scholarchain-http-overflow-${counter.incrementAndGet()}"
      )
      t.setDaemon(true)
      t
    },
    (_, _) => { dropped.incrementAndGet(); () }
  )
  private val front = ThreadPoolExecutor(
    frontThreads,
    frontThreads,
    60,
    TimeUnit.SECONDS,
    ArrayBlockingQueue[Runnable](frontQueue),
    factory("front"),
    (r, _) => overflow.execute(r)
  )
  private val api = ThreadPoolExecutor(
    apiThreads,
    apiThreads,
    60,
    TimeUnit.SECONDS,
    ArrayBlockingQueue[Runnable](apiQueue),
    factory("api"),
    ThreadPoolExecutor.AbortPolicy()
  )
  private val server = HttpServer.create(InetSocketAddress(host, port), 128)
  server.setExecutor(front)
  server.createContext("/", exchange => route(exchange))

  /** Exchanges waiting for an API thread (tests and metrics). */
  def apiQueued: Int = api.getQueue.size

  /** Exchanges waiting for a front thread (tests and metrics). */
  def frontQueued: Int = front.getQueue.size

  /** The bound address (port 0 picks a free port). */
  def address: InetSocketAddress = server.getAddress

  def start(): Unit = server.start()

  def stop(delaySeconds: Int = 1): Unit =
    server.stop(delaySeconds)
    api.shutdownNow()
    overflow.shutdownNow()
    front.shutdownNow(): Unit

  private def readBounded(in: InputStream, max: Int): (Array[Byte], Boolean) =
    val buf = java.io.ByteArrayOutputStream()
    val chunk = new Array[Byte](8192)
    var total = 0
    var n = in.read(chunk)
    while n >= 0 && total <= max do
      val keep = math.min(n, max + 1 - total)
      buf.write(chunk, 0, keep)
      total += keep
      n = if total > max then -1 else in.read(chunk)
    (buf.toByteArray, total > max)

  private def request(ex: HttpExchange, body: Array[Byte]): ApiRequest =
    val headers = ex.getRequestHeaders.asScala.toSeq.flatMap((k, vs) =>
      vs.asScala.map(v => k.toLowerCase(java.util.Locale.ROOT) -> v)
    )
    val (query, malformed) =
      ApiRequest.parseQueryChecked(Option(ex.getRequestURI.getRawQuery).getOrElse(""))
    ApiRequest(
      ex.getRequestMethod.toUpperCase(java.util.Locale.ROOT),
      Option(ex.getRequestURI.getPath).getOrElse("/"),
      query,
      headers.groupMap(_._1)(_._2),
      body,
      malformed
    )

  /** On the front thread: ops routes inline, everything else to the API pool. */
  private def busy(head: ApiRequest): ApiResponse =
    refuse(
      head,
      ApiError(
        ErrorCode.CapacityExhausted,
        "the server is busy; try again later",
        retryAfterSeconds = Some(1)
      )
    )

  private def route(ex: HttpExchange): Unit =
    val head = request(ex, Array.emptyByteArray)
    if refusing.get then
      refusedOverflow.incrementAndGet()
      respond(ex, busy(head), close = true)
    else if JdkHttpServer.inline(head) then respond(ex, handler(head), close = false)
    else
      try api.execute(() => serve(ex))
      catch case _: RejectedExecutionException => respond(ex, busy(head), close = true)

  /** On an API thread: read the bounded body and run the router. */
  private def serve(ex: HttpExchange): Unit =
    val declared =
      Option(ex.getRequestHeaders.getFirst("Content-Length")).flatMap(_.trim.toLongOption)
    val (body, oversized) =
      try
        if declared.exists(_ > maxBodyBytes) then (new Array[Byte](maxBodyBytes + 1), true)
        else readBounded(ex.getRequestBody, maxBodyBytes)
      catch case NonFatal(_) => (new Array[Byte](0), true)
    respond(ex, handler(request(ex, body)), close = oversized)

  private def respond(ex: HttpExchange, resp: => ApiResponse, close: Boolean): Unit =
    try
      val r = resp
      val bytes = r.bodyBytes
      val out = ex.getResponseHeaders
      r.headers.foreach((k, v) => out.set(k, v))
      out.set("Content-Type", r.contentType)
      if close then out.set("Connection", "close")
      ex.sendResponseHeaders(r.status, if bytes.isEmpty then -1 else bytes.length.toLong)
      if bytes.nonEmpty then
        val os = ex.getResponseBody
        os.write(bytes)
        os.close()
    catch
      case NonFatal(e) =>
        org.slf4j.LoggerFactory
          .getLogger(classOf[JdkHttpServer])
          .warn(s"exchange failed with ${e.getClass.getSimpleName}")
    finally ex.close()

object JdkHttpServer:
  /** Operations routes answered on the front pool: cheap, bodiless, dependency-free. */
  val InlinePaths: Set[String] = Set("/healthz", "/readyz", "/metrics")

  def inline(req: ApiRequest): Boolean = req.method == "GET" && InlinePaths(req.path)
