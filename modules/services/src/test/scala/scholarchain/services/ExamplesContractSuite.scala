package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.api.ServicesApp
import scholarchain.services.http.{ApiRequest, ApiResponse}

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** The request/response examples under `src/test/resources/examples/` and the rules that check
  * them (gate criterion 4). See modules/services/README.md.
  *
  * Layout of each `<name>.json`:
  * {{{
  * {"name": "<name>",
  *  "request":  {"method": "GET", "path": "/v1/jobs/{jobId}", "query": "a=1",
  *               "headers": {"X-API-Key": "<api-key>"}, "body": {...}},
  *  "response": {"status": 200, "body": {...}}}
  * }}}
  * `query`, `headers` and `body` are optional. `{var}` in a path or query is filled from earlier
  * steps of the scenario; `<api-key>` is the fixture API key. A response without `body` checks
  * the status only.
  *
  * Placeholders in response bodies (volatile values; the real value is normalised the same way,
  * and then the two must be equal, so every field name, every JSON type and every other value is
  * checked, and a renamed, removed or extra field fails):
  *   - `<request-id>`, `<query-id>`, `<job-id>`, `<trace-id>`: server-generated `req_`, `qry_`,
  *     `job_`, `trc_` + 32 hex IDs (also inside a longer string, for example a link);
  *   - `<res-id>`, `<evd-id>`, `<bnd-id>`, `<run-id>`, `<edge-id>`, `<work-id>`, ...: a
  *     content-addressed ID of that kind (`<kind>:` + 32 hex);
  *   - `<sha256>`: a `sha256:` digest;
  *   - `<timestamp>`: a string that `java.time.Instant.parse` accepts;
  *   - `<cursor>`: a graph cursor; `<text>`: generated prose (`answer`, `text`, `statement`);
  *   - `<number>`: a timing or token counter (`latencyMillis`, `inputTokens`, `outputTokens`).
  */
object Examples:
  val Names: Seq[String] = Seq(
    "healthz",
    "readyz",
    "query-request",
    "sync-answer",
    "async-job",
    "job-status",
    "job-result",
    "evidence",
    "graph-node",
    "graph-neighbors",
    "explain",
    "error"
  )

  private val ServerId = "\\b(req|qry|job|trc)_[0-9a-f]{32}\\b".r
  private val ServerKinds =
    Map("req" -> "request", "qry" -> "query", "job" -> "job", "trc" -> "trace")
  private val StableId =
    "\\b(res|work|edge|inst|topic|ven|run|evd|bnd|clm|mnt|chk):[0-9a-f]{32}\\b".r
  private val Sha = "sha256:[0-9a-f]{64}".r
  private val TextKeys = Set("answer", "text", "statement")
  private val VolatileNumbers = Set("latencyMillis", "inputTokens", "outputTokens")

  /** Whether `s` is a real ISO-8601 instant (parsed, not pattern-matched). */
  def isInstant(s: String): Boolean =
    s.nonEmpty && s.head.isDigit && scala.util.Try(java.time.Instant.parse(s)).isSuccess

  /** Typed ID placeholders: `<job-id>` and so on for server IDs, `<res-id>` and so on for
    * content-addressed IDs; the regexes require the prefix and the 32-hex shape.
    */
  def ids(s: String): String =
    val a = ServerId.replaceAllIn(s, m => s"<${ServerKinds(m.group(1))}-id>")
    StableId.replaceAllIn(a, m => s"<${m.group(1)}-id>")

  def normalise(v: ujson.Value, key: String = ""): ujson.Value = v match
    case ujson.Str(s) if TextKeys(key) => ujson.Str("<text>")
    case ujson.Str(s) if key == "nextCursor" => ujson.Str("<cursor>")
    case ujson.Str(s) if isInstant(s) => ujson.Str("<timestamp>")
    case ujson.Str(s) => ujson.Str(Sha.replaceAllIn(ids(s), "<sha256>"))
    case ujson.Num(_) if VolatileNumbers(key) => ujson.Str("<number>")
    case o: ujson.Obj =>
      ujson.Obj.from(o.value.toSeq.map((k, x) => normaliseKey(k) -> normalise(x, k)))
    case a: ujson.Arr => ujson.Arr.from(a.value.map(normalise(_, key)))
    case other => other

  private def normaliseKey(k: String): String =
    Sha.replaceAllIn(ids(k), "<sha256>")

  /** Differences between an example body and a normalised real body, as `path: problem`. */
  def diff(expected: ujson.Value, actual: ujson.Value, path: String = "$"): Seq[String] =
    (expected, actual) match
      case (e: ujson.Obj, a: ujson.Obj) =>
        val missing = e.value.keys
          .filterNot(a.value.contains)
          .toSeq
          .sorted
          .map(k => s"$path.$k: missing")
        val extra = a.value.keys
          .filterNot(e.value.contains)
          .toSeq
          .sorted
          .map(k => s"$path.$k: extra")
        missing ++ extra ++ e.value.keySet
          .intersect(a.value.keySet)
          .toSeq
          .sorted
          .flatMap(k => diff(e(k), a(k), s"$path.$k"))
      case (e: ujson.Arr, a: ujson.Arr) =>
        if e.value.size != a.value.size then
          Seq(s"$path: ${e.value.size} items expected, ${a.value.size} found")
        else e.value.indices.flatMap(i => diff(e(i), a(i), s"$path[$i]"))
      case (e, a) if e.getClass != a.getClass =>
        Seq(s"$path: type ${e.getClass.getSimpleName} expected, ${a.getClass.getSimpleName} found")
      case (e, a) if e != a => Seq(s"$path: ${ujson.write(e)} expected, ${ujson.write(a)} found")
      case _ => Nil

  /** One scenario step: the request to send, and what the response teaches later steps. */
  final case class Step(name: String, request: ujson.Obj)

  def req(
      method: String,
      path: String,
      query: Option[String] = None,
      auth: Boolean = true,
      body: Option[ujson.Value] = None,
      extraHeaders: Seq[(String, String)] = Nil
  ): ujson.Obj =
    val headers =
      (if auth then Seq("X-API-Key" -> "<api-key>") else Nil) ++
        body.map(_ => "Content-Type" -> "application/json").toSeq ++ extraHeaders
    val o = ujson.Obj("method" -> method, "path" -> path)
    query.foreach(q => o("query") = q)
    if headers.nonEmpty then o("headers") = ujson.Obj.from(headers.map((k, v) => k -> ujson.Str(v)))
    body.foreach(b => o("body") = b)
    o

  private val adaQ = "How many publications does Ada Graphwell have?"

  /** The scenario's requests, in order. */
  val requests: Seq[Step] = Seq(
    Step("healthz", req("GET", "/healthz", auth = false)),
    Step("readyz", req("GET", "/readyz", auth = false)),
    Step(
      "query-request",
      req(
        "POST",
        "/v1/query",
        body = Some(
          ujson.Obj(
            "question" -> adaQ,
            "mode" -> "auto",
            "includeDatasetExcerpts" -> false,
            "constraints" -> ujson.Obj()
          )
        )
      )
    ),
    Step("sync-answer", req("POST", "/v1/query", body = Some(ujson.Obj("question" -> adaQ)))),
    Step(
      "async-job",
      req("POST", "/v1/query", body = Some(ujson.Obj("question" -> adaQ, "mode" -> "async")))
    ),
    Step("job-status", req("GET", "/v1/jobs/{jobId}")),
    Step("job-result", req("GET", "/v1/jobs/{jobId}/result")),
    Step("evidence", req("GET", "/v1/evidence/{metricEvidenceId}")),
    Step("graph-node", req("GET", "/v1/graph/nodes/{adaId}")),
    Step(
      "graph-neighbors",
      req("GET", "/v1/graph/nodes/{adaId}/neighbors", Some("limit=2&cursor={cursor}"))
    ),
    Step("explain", req("GET", "/v1/explain/{queryId}")),
    Step(
      "error",
      req(
        "GET",
        s"/v1/evidence/evd:${"0" * 32}",
        extraHeaders = Seq("X-Trace-Id" -> "example-trace-0001")
      )
    )
  )

  /** Runs the scenario against a fresh application over the fixture world; returns each step's
    * request (as written in the example) and real response.
    */
  def run(): Seq[(Step, ApiResponse)] =
    val hold = AtomicReference[Option[CountDownLatch]](None)
    val wf = workflow(world())
    val runner = FixedRunner { r =>
      hold.get.foreach(_.await(10, java.util.concurrent.TimeUnit.SECONDS))
      wf.run(r)
    }
    val extra = Map(res("ada").value -> (1 to 3).map(i => res(s"x$i").value))
    // One worker, so a held blocker job makes the async example's job deterministically QUEUED.
    val a: ServicesApp = app(
      Some(runner),
      config(Map("SCHOLARCHAIN_SERVICES_JOBS_MAX_CONCURRENT" -> "1")),
      graph = FixtureGraph(extra)
    )
    val vars = scala.collection.mutable.Map[String, String]("adaId" -> res("ada").value)
    def fill(s: String) = vars.foldLeft(s)((acc, kv) => acc.replace(s"{${kv._1}}", kv._2))
    def send(r: ujson.Obj): ApiResponse =
      val headers = r.value
        .get("headers")
        .toSeq
        .flatMap(_.obj.toSeq)
        .map((k, v) => k -> v.str.replace("<api-key>", TestApiKey))
      ApiRequest.of(
        r("method").str,
        fill(r("path").str),
        r.value.get("query").map(q => fill(q.str)),
        headers,
        r.value.get("body").fold(Array.emptyByteArray)(b => ujson.write(b).getBytes(UTF_8))
      ) match
        case x => a.handle(x)
    try
      // The cursor of the first neighbour page (limit 2), for the "with cursor" example.
      vars("cursor") = java.net.URLEncoder.encode(
        a.handle(get(s"/v1/graph/nodes/${res("ada").value}/neighbors", "limit=2"))
          .obj("nextCursor")
          .str,
        "UTF-8"
      )
      requests.map { step =>
        if step.name == "async-job" then
          // A blocker job takes the only worker and waits on `hold`; the example's job queues
          // behind it, so its 202 is always QUEUED with no start time.
          hold.set(Some(CountDownLatch(1)))
          val before = runner.calls.get
          a.handle(
            post(
              query("How many publications does Ben Spectral have?", "mode" -> ujson.Str("async"))
            )
          )
          val end = System.currentTimeMillis() + 10000
          while runner.calls.get == before && System.currentTimeMillis() < end do Thread.sleep(2)
          require(runner.calls.get > before, "the blocker job did not start")
        val resp = send(step.request)
        step.name match
          case "sync-answer" =>
            val ev = resp.obj("result")("evidenceBundle")("deterministicEvidence").arr
            vars("metricEvidenceId") = ev.find(_("kind").str == "metric").get("evidenceId").str
          case "async-job" =>
            vars("jobId") = resp.obj("jobId").str
            vars("queryId") = resp.obj("queryId").str
            hold.get.foreach(_.countDown())
            // Waits on the job's own completion signal (review MAJOR-2), not on polled state.
            require(
              a.registry.get(vars("jobId")).flatMap(_.await(10000)).isDefined,
              "the async job did not finish"
            )
          case _ => ()
        step -> resp
      }
    finally a.shutdown()

  def example(step: Step, resp: ApiResponse): ujson.Obj =
    val response = ujson.Obj("status" -> resp.status)
    if step.name != "query-request" then
      response("body") = normalise(resp.json.getOrElse(ujson.Str(resp.text.getOrElse(""))))
    ujson.Obj("name" -> step.name, "request" -> step.request, "response" -> response)

  def load(name: String): ujson.Value =
    val in = getClass.getResourceAsStream(s"/examples/$name.json")
    require(in != null, s"missing example $name.json")
    try ujson.read(String(in.readAllBytes(), UTF_8))
    finally in.close()

/** Gate criterion 4: every committed example matches the real API. */
class ExamplesContractSuite extends FunSuite:
  private lazy val results = Examples.run()

  test("every example file exists and is in the documented layout") {
    Examples.Names.foreach { n =>
      val e = Examples.load(n).obj
      assertEquals(e("name").str, n)
      assert(e.value.keySet == Set("name", "request", "response"), n)
      assert(
        e("request").obj.value.keySet.subsetOf(Set("method", "path", "query", "headers", "body")),
        n
      )
      assert(e("response").obj.value.keySet.subsetOf(Set("status", "body")), n)
    }
    assertEquals(results.map(_._1.name), Examples.Names)
  }

  Examples.Names.foreach { n =>
    test(s"example $n: the real response matches status, fields, types and stable values") {
      val (step, resp) = results.find(_._1.name == n).get
      val e = Examples.load(n).obj
      assertEquals(e("request"), step.request: ujson.Value, "the example's request is the one sent")
      assertEquals(resp.status, e("response")("status").num.toInt, resp.json.toString)
      e("response").obj.value.get("body").foreach { body =>
        val actual = Examples.normalise(resp.json.getOrElse(ujson.Null))
        val problems = Examples.diff(body, actual)
        assert(problems.isEmpty, problems.take(20).mkString("\n"))
      }
    }
  }

  test("the matcher fails on a renamed, removed or extra field and on a changed type") {
    val base = ujson.Obj("a" -> 1, "b" -> ujson.Obj("c" -> "x"))
    assert(Examples.diff(base, ujson.Obj("a" -> 1, "b" -> ujson.Obj("d" -> "x"))).nonEmpty)
    assert(Examples.diff(base, ujson.Obj("a" -> 1)).nonEmpty)
    assert(
      Examples.diff(base, ujson.Obj("a" -> 1, "b" -> ujson.Obj("c" -> "x"), "z" -> 0)).nonEmpty
    )
    assert(Examples.diff(base, ujson.Obj("a" -> "1", "b" -> ujson.Obj("c" -> "x"))).nonEmpty)
    assertEquals(Examples.diff(base, base), Nil)
  }

  test("examples hold no secrets, real IDs, account IDs or ARNs") {
    Examples.Names.foreach { n =>
      val text = ujson.write(Examples.load(n))
      assert(!text.contains(TestApiKey), n)
      assert(!text.contains("arn:"), n)
      assert("\\b[0-9]{12}\\b".r.findFirstIn(text).isEmpty, s"$n: an account-ID-shaped number")
      assert(!"(?:req|qry|job|trc)_[0-9a-f]{32}".r.findFirstIn(text).isDefined, n)
      assert(!text.contains("s3://"), n)
    }
  }

  test("review MINOR-2: the real, un-normalised responses and headers hold no secrets or prompts") {
    val secretId = "scholarchain/test-placeholder-api-key"
    val accessKey = "\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b".r
    val host =
      "(?i)\\b[a-z0-9-]+\\.(?:amazonaws\\.com|compute\\.internal)\\b|localhost|127\\.0\\.0\\.1".r
    val fence = "(?i)untrusted_".r
    val prompts = Seq(
      scholarchain.rag.workflow.SystemPrompts.planner.take(40),
      scholarchain.rag.workflow.SystemPrompts.synthesis.take(40)
    )
    results.foreach { (step, resp) =>
      val text = resp.json.fold("")(ujson.write(_)) + resp.text.getOrElse("") +
        resp.headers.map((k, v) => s"$k: $v").mkString("\n")
      val n = step.name
      assert(!text.contains(TestApiKey), s"$n: the API key")
      assert(!text.contains(secretId), s"$n: the configured secret ID")
      assert(accessKey.findFirstIn(text).isEmpty, s"$n: an AWS access-key shape")
      assert(!text.contains("arn:"), s"$n: an ARN")
      assert(!text.contains("s3://"), s"$n: an s3:// URI")
      assert(host.findFirstIn(text).isEmpty, s"$n: a host name")
      assert(fence.findFirstIn(text).isEmpty, s"$n: a fence word")
      prompts.foreach(p => assert(!text.contains(p), s"$n: prompt text"))
    }
  }

  test("review MINOR-3: IDs agree across fields and links; timestamps are real instants") {
    def resp(n: String) = results.find(_._1.name == n).get._2.obj
    Seq("sync-answer", "async-job", "job-status", "job-result").foreach { n =>
      val b = resp(n)
      val jobId = b("jobId").str
      val queryId = b("queryId").str
      assert(jobId.matches("^job_[0-9a-f]{32}$"), s"$n jobId")
      assert(queryId.matches("^qry_[0-9a-f]{32}$"), s"$n queryId")
      assertEquals(b("links")("job").str, s"/v1/jobs/$jobId", n)
      assertEquals(b("links")("result").str, s"/v1/jobs/$jobId/result", n)
      assertEquals(b("links")("explain").str, s"/v1/explain/$queryId", n)
    }
    assertEquals(resp("sync-answer")("result")("requestId").str, resp("sync-answer")("queryId").str)
    val async = resp("async-job")
    Seq("job-status", "job-result").foreach { n =>
      assertEquals(resp(n)("jobId").str, async("jobId").str, n)
      assertEquals(resp(n)("queryId").str, async("queryId").str, n)
    }
    assertEquals(resp("explain")("queryId").str, async("queryId").str)
    assertEquals(resp("explain")("jobId").str, async("jobId").str)
    assert(
      resp("evidence")("provenance")("queryIds").arr
        .map(_.str)
        .contains(resp("sync-answer")("queryId").str)
    )
    val err = resp("error")("error")
    assert(err("requestId").str.matches("^req_[0-9a-f]{32}$"))
    Seq("createdAt", "startedAt", "finishedAt").foreach(k =>
      assert(Examples.isInstant(resp("job-status")(k).str), k)
    )
    assert(!Examples.isInstant("2026-13-45T99:99:99Z"), "a malformed instant is not a timestamp")
    assertEquals(Examples.ids(s"/v1/jobs/job_${"a" * 32}"), "/v1/jobs/<job-id>")
    assertEquals(Examples.ids(s"evd:${"b" * 32}"), "<evd-id>")
  }
