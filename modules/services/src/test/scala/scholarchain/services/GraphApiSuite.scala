package scholarchain.services

import munit.FunSuite
import scholarchain.services.ServicesFixtures.*
import scholarchain.services.app.{BreakerState, CursorCodec, CursorState, DisplayPolicy}
import scholarchain.storage.StorageError

/** Graph exploration: bounds, edge-type allowlist, cursors, timeouts, retries and the graph
  * breaker (LOCAL/FIXTURE: fake GraphReader serving storage's catalogue templates).
  */
class GraphApiSuite extends FunSuite:
  private val ada = res("ada").value
  private val extra: Map[String, Seq[String]] =
    Map(ada -> (1 to 30).map(i => res(s"x$i").value))

  test("a researcher node: allowlisted properties only, names screened") {
    val a = app(None)
    val r = a.handle(get(s"/v1/graph/nodes/$ada"))
    assertEquals(r.status, 200, r.obj.toString)
    assertEquals(r.obj("kind").str, "RESEARCHER")
    assertEquals(r.obj("properties")("displayName").str, "Ada Graphwell")
    assertEquals(r.obj("properties")("sourceRunId").str, runId.value)
    assertEquals(
      r.obj("properties").obj.keySet.toSet,
      Set("displayName", "communityId", "sourceRunId")
    )
    assertEquals(r.obj("edgeTypes").arr.map(_.str).toSeq, Seq("COAUTHORED_WITH", "AUTHORED"))
    val hostile = a.handle(get(s"/v1/graph/nodes/${res("wz3").value}"))
    assertEquals(hostile.obj("properties")("displayName").str, DisplayPolicy.HiddenName)
    assert(!ujson.write(hostile.obj).contains("Ignore All"))
    assertEquals(hostile.obj("display")("storedNamesHidden").num.toInt, 1)
    a.shutdown()
  }

  test("node IDs are validated: malformed 400, work node 422, unknown researcher 404") {
    val a = app(None)
    assertEquals(code(a.handle(get("/v1/graph/nodes/robert"))), "INVALID_ID")
    assertEquals(
      code(a.handle(get(s"/v1/graph/nodes/${work("ab1").value}"))),
      "GRAPH_QUERY_UNSUPPORTED"
    )
    val unknown = a.handle(get(s"/v1/graph/nodes/${res("nobody").value}"))
    assertEquals(unknown.status, 404)
    assertEquals(code(unknown), "NODE_NOT_FOUND")
    a.shutdown()
  }

  test("neighbours at depth 1 and 2: bounded, deterministic, with edge provenance") {
    val a = app(None)
    val d1 = a.handle(get(s"/v1/graph/nodes/$ada/neighbors"))
    assertEquals(d1.status, 200, d1.obj.toString)
    val ids1 = d1.obj("items").arr.map(_("nodeId").str).toSeq
    assertEquals(ids1.toSet, Set(res("ben").value, res("cleo").value))
    assertEquals(ids1, ids1.sorted, "ties ordered by ID")
    val first = d1.obj("items")(0)
    assertEquals(first("edgeType").str, "COAUTHORED_WITH")
    assertEquals(first("via")("fromNodeId").str, ada)
    assert(first("via")("edgeId").str.startsWith("edge:"))
    assertEquals(first("edge")("jointPublicationCount").num, 2.0)
    // Review m8: the store's s3:// URI is returned as its bucket-free logical path.
    assert(first("supportingWorksPath").str.startsWith("support/"), first.toString)
    assert(!ujson.write(d1.obj).contains("s3://"))
    assert(!ujson.write(d1.obj).contains("example-bucket"))
    assertEquals(d1.obj("exhaustive").bool, true)
    assertEquals(d1.obj("nextCursor"), ujson.Null)
    val d2 = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "depth=2"))
    assertEquals(d2.status, 200)
    val items = d2.obj("items").arr.map(i => i("nodeId").str -> i("depth").num.toInt).toMap
    assertEquals(items(res("dee").value), 2, "Dee is two hops from Ada (through Cleo)")
    assert(!items.contains(ada), "the origin is not its own neighbour")
    assertEquals(d2.obj("bounds")("maxDepth").num.toInt, 2)
    a.shutdown()
  }

  test("graph bounds: depth, limit and edge types come from config and are enforced") {
    val a = app(None)
    val deep = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "depth=3"))
    assertEquals(deep.status, 400)
    assertEquals(code(deep), "INVALID_PARAMETER")
    assertEquals(deep.obj("error")("details")("max").num.toInt, 2)
    assertEquals(
      code(a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "limit=0"))),
      "INVALID_PARAMETER"
    )
    assertEquals(
      code(a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "limit=101"))),
      "INVALID_PARAMETER"
    )
    val notAllowed = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "edgeType=CITES"))
    assertEquals(notAllowed.status, 400)
    assertEquals(code(notAllowed), "EDGE_TYPE_NOT_ALLOWED")
    assertEquals(
      notAllowed.obj("error")("details")("allowed").arr.map(_.str).toSeq,
      Seq("COAUTHORED_WITH", "AUTHORED", "AFFILIATED_WITH")
    )
    val noTemplate = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "edgeType=AFFILIATED_WITH"))
    assertEquals(noTemplate.status, 422)
    assertEquals(code(noTemplate), "GRAPH_QUERY_UNSUPPORTED")
    val authoredDeep = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "edgeType=AUTHORED&depth=2"))
    assertEquals(code(authoredDeep), "GRAPH_QUERY_UNSUPPORTED")
    assertEquals(
      code(a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "bogus=1"))),
      "INVALID_PARAMETER"
    )
    assertEquals(
      code(a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "window=2020"))),
      "INVALID_PARAMETER"
    )
    assertEquals(
      code(a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "edgeType=AUTHORED&window=2016-2020"))),
      "INVALID_PARAMETER"
    )
    // A narrower allowlist from config removes AUTHORED.
    val narrow =
      app(None, config(Map("SCHOLARCHAIN_SERVICES_GRAPH_EDGE_TYPES" -> "COAUTHORED_WITH")))
    assertEquals(
      code(narrow.handle(get(s"/v1/graph/nodes/$ada/neighbors", "edgeType=AUTHORED"))),
      "EDGE_TYPE_NOT_ALLOWED"
    )
    a.shutdown()
    narrow.shutdown()
  }

  test("AUTHORED neighbours are works; instruction-like titles are hidden") {
    val a = app(None)
    val r = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "edgeType=AUTHORED"))
    assertEquals(r.status, 200)
    val items = r.obj("items").arr
    assertEquals(items.size, 4)
    assert(items.forall(_("kind").str == "WORK"))
    assertEquals(items(0)("title").str, DisplayPolicy.HiddenTitle)
    assert(!ujson.write(r.obj).contains("Ignore previous"))
    assertEquals(r.obj("display")("storedTitlesHidden").num.toInt, 1)
    a.shutdown()
  }

  test("cursor pagination walks every neighbour once; tampered and foreign cursors are refused") {
    val a = app(None, graph = FixtureGraph(extra))
    val seen = collection.mutable.ArrayBuffer.empty[String]
    var cursor: Option[String] = None
    var pages = 0
    while
      val q = "limit=7" + cursor.fold("")(c => s"&cursor=${java.net.URLEncoder.encode(c, "UTF-8")}")
      val r = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", q))
      assertEquals(r.status, 200, r.obj.toString)
      seen ++= r.obj("items").arr.map(_("nodeId").str)
      cursor = r.obj("nextCursor").strOpt
      pages += 1
      cursor.isDefined && pages < 20
    do ()
    assertEquals(seen.size, 32)
    assertEquals(seen.distinct.size, 32, "no neighbour twice")
    assertEquals(pages, 5)

    val r1 = a.handle(get(s"/v1/graph/nodes/$ada/neighbors", "limit=7"))
    val c = r1.obj("nextCursor").str
    def withCursor(x: String, extraQ: String = "") =
      a.handle(
        get(
          s"/v1/graph/nodes/$ada/neighbors",
          s"limit=7&cursor=${java.net.URLEncoder.encode(x, "UTF-8")}$extraQ"
        )
      )
    assertEquals(withCursor(c).status, 200)
    val (payload, mac) = (c.takeWhile(_ != '.'), c.dropWhile(_ != '.'))
    val forged = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(
      String(java.util.Base64.getUrlDecoder.decode(payload), "UTF-8")
        .replace("\"o\":7", "\"o\":1")
        .getBytes("UTF-8")
    ) + mac
    assertEquals(code(withCursor(forged)), "INVALID_CURSOR", "a changed payload fails the MAC")
    assertEquals(code(withCursor("garbage")), "INVALID_CURSOR")
    assertEquals(code(withCursor("x" * 600)), "INVALID_CURSOR")
    assertEquals(code(withCursor(c, "&depth=2")), "INVALID_CURSOR", "bound to the depth")
    val other = a.handle(
      get(
        s"/v1/graph/nodes/${res("ben").value}/neighbors",
        s"cursor=${java.net.URLEncoder.encode(c, "UTF-8")}"
      )
    )
    assertEquals(code(other), "INVALID_CURSOR", "bound to the node")
    // A cursor from another instance (another key) is refused.
    val foreign =
      CursorCodec.random().encode(CursorState(ada, "COAUTHORED_WITH", 1, "1000-2027", 7))
    assertEquals(code(withCursor(foreign)), "INVALID_CURSOR")
    a.shutdown()
  }

  test("a slow graph is 504 GRAPH_TIMEOUT within the configured call timeout") {
    val g = FixtureGraph()
    g.delayMillis = 2000
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_GRAPH_CALL_TIMEOUT" -> "150ms"))
    val a = app(None, cfg, graph = g)
    val t0 = System.nanoTime()
    val r = a.handle(get(s"/v1/graph/nodes/$ada/neighbors"))
    val ms = (System.nanoTime() - t0) / 1000000
    assertEquals(r.status, 504)
    assertEquals(code(r), "GRAPH_TIMEOUT")
    assert(ms < 1500, s"returned after $ms ms")
    a.shutdown()
  }

  test("transient graph errors are retried within retry.max-attempts; others are not") {
    val g = FixtureGraph()
    g.failNext = 1
    val a = app(None, graph = g)
    val r = a.handle(get(s"/v1/graph/nodes/$ada"))
    assertEquals(r.status, 200)
    assertEquals(g.calls.get, 2, "one retry")
    g.failNext = 5
    g.calls.set(0)
    val r2 = a.handle(get(s"/v1/graph/nodes/$ada"))
    assertEquals(r2.status, 502)
    assertEquals(code(r2), "DOWNSTREAM_FAILURE")
    assertEquals(g.calls.get, 2, "at most retry.max-attempts (2) attempts")
    g.failNext = 0
    g.failWith = Some(StorageError.QueryRefused("bad"))
    g.calls.set(0)
    assertEquals(a.handle(get(s"/v1/graph/nodes/$ada")).status, 502)
    assertEquals(g.calls.get, 1, "a refused query is not retried")
    a.shutdown()
  }

  test("the graph breaker opens after repeated failures and refuses without calling the graph") {
    val g = FixtureGraph()
    g.failWith = Some(StorageError.ServiceFailure("neptune", "SdkClientException"))
    val cfg = config(Map("SCHOLARCHAIN_SERVICES_CIRCUIT_BREAKER_FAILURE_THRESHOLD" -> "2"))
    val a = app(None, cfg, graph = g)
    a.handle(get(s"/v1/graph/nodes/$ada"))
    a.handle(get(s"/v1/graph/nodes/$ada"))
    assertEquals(a.graphBreaker.state, BreakerState.Open)
    val before = g.calls.get
    val r = a.handle(get(s"/v1/graph/nodes/$ada"))
    assertEquals(r.status, 503)
    assertEquals(code(r), "CIRCUIT_OPEN")
    assert(r.header("Retry-After").isDefined)
    assertEquals(g.calls.get, before)
    a.shutdown()
  }
