package scholarchain.storage.neptune

import scholarchain.core.config.{NeptuneBulkLoadConfig, NeptuneConfig}
import scholarchain.core.model.TimeWindow
import scholarchain.storage.ports.{GraphParam, ReadQuery}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.FixtureIds
import scholarchain.storage.{StorageError, orThrow}
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.*

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Read-only graph access, the query catalogue, CSV format, and the bulk-loader request. */
class NeptuneSuite extends munit.FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  test("read guard refuses every write or load clause, in any case") {
    ReadQuery.ForbiddenClauses.foreach { c =>
      val q = s"MATCH (n) WHERE id(n) = $$id ${c.toLowerCase} n.x RETURN n"
      assert(
        ReadQuery
          .of(q, Map("id" -> GraphParam.Str("x")))
          .left
          .exists(_.isInstanceOf[StorageError.QueryRefused]),
        c
      )
    }
    assert(
      ReadQuery
        .of("LOAD CSV FROM $u AS row RETURN row", Map("u" -> GraphParam.Str("s3://x")))
        .isLeft
    )
    assert(ReadQuery.of("MATCH (n) DETACH DELETE n", Map.empty).isLeft)
  }

  test("read guard refuses inlined literals and unmatched parameters") {
    assert(ReadQuery.of("MATCH (n) WHERE id(n) = 'res:abc' RETURN n", Map.empty).isLeft)
    assert(ReadQuery.of("MATCH (n) WHERE n.name = \"x\" RETURN n", Map.empty).isLeft)
    assert(ReadQuery.of("MATCH (n:`RESEARCHER`) RETURN n", Map.empty).isLeft)
    assert(
      ReadQuery.of("MATCH (n) WHERE id(n) = $id RETURN n", Map.empty).isLeft,
      "missing parameter"
    )
    assert(
      ReadQuery.of("MATCH (n) RETURN n", Map("id" -> GraphParam.Str("x"))).isLeft,
      "unused parameter"
    )
    assert(
      ReadQuery
        .of(
          "MATCH (n) WHERE n.offset = $offset RETURN n LIMIT 5",
          Map("offset" -> GraphParam.IntP(1))
        )
        .isRight,
      "SET inside a word is fine"
    )
  }

  test(
    "read guard refuses unbounded reads: no LIMIT, LIMIT over 500, unbounded variable-length paths"
  ) {
    def q(text: String, ps: Map[String, GraphParam] = Map.empty) = ReadQuery.of(text, ps)
    def refused(text: String, ps: Map[String, GraphParam] = Map.empty) =
      assert(q(text, ps).left.exists(_.isInstanceOf[StorageError.QueryRefused]), text)
    refused("MATCH (n:RESEARCHER) RETURN n")
    refused("MATCH (n:RESEARCHER) RETURN n LIMIT 501")
    refused("MATCH (n:RESEARCHER) RETURN n LIMIT 0")
    refused("MATCH (n:RESEARCHER) RETURN n LIMIT $l", Map("l" -> GraphParam.IntP(1000)))
    refused("MATCH (n:RESEARCHER) RETURN n LIMIT $l", Map("l" -> GraphParam.Str("5")))
    refused("MATCH (n:RESEARCHER) RETURN n LIMIT 5 UNION MATCH (m) RETURN m")
    refused("MATCH p = (a)-[*]-(b) RETURN p LIMIT 5")
    refused("MATCH p = (a)-[*2..]-(b) RETURN p LIMIT 5")
    refused("MATCH p = (a)-[*..]-(b) RETURN p LIMIT 5")
    refused("MATCH p = (a)-[:COAUTHORED_WITH*1..9]-(b) RETURN p LIMIT 5")
    // N4: UNION is refused even when every branch has a LIMIT; one RETURN only.
    refused("MATCH (n:RESEARCHER) RETURN n LIMIT 5 UNION MATCH (m:WORK) RETURN m LIMIT 5")
    refused("MATCH (n:RESEARCHER) RETURN n LIMIT 5 UNION ALL MATCH (m:WORK) RETURN m LIMIT 5")
    refused("MATCH (n) WITH n RETURN n RETURN n LIMIT 5")
    refused("MATCH (a)<-[*]-(b) RETURN b LIMIT 5")
    // N4: `*` outside a relationship pattern is not a quantifier.
    assert(q("MATCH (n:RESEARCHER) RETURN count(*) AS c LIMIT 1").isRight, "count(*) is allowed")
    assert(q("MATCH (n:WORK) RETURN n.year * 2 AS y LIMIT 5").isRight, "arithmetic * is allowed")
    assert(
      q("MATCH (n:WORK) RETURN [x IN [1, 2] | x * 2] AS xs LIMIT 5").isRight,
      "list comprehension * is allowed"
    )
    assert(q("MATCH p = (a)-[:COAUTHORED_WITH*1..3]-(b) RETURN p LIMIT 5").isRight)
    assert(
      q(
        "MATCH p = (a)-[:COAUTHORED_WITH*2]-(b) RETURN p LIMIT $l",
        Map("l" -> GraphParam.IntP(500))
      ).isRight
    )
  }

  test("read guard refuses comments, which could hide a LIMIT, a pattern or a RETURN") {
    def refusedForComment(text: String) =
      ReadQuery.of(text, Map.empty) match
        case Left(StorageError.QueryRefused(reason)) => reason.contains("comments")
        case _ => false
    Seq(
      "MATCH (n) RETURN n // LIMIT 5",
      "MATCH (a)-/**/[*]-(b) RETURN a LIMIT 5",
      "MATCH (n) /* RETURN n */ RETURN n LIMIT 5",
      "MATCH (n) RETURN n LIMIT 5 // trailing"
    ).foreach(t => assert(refusedForComment(t), t))
  }

  test("every catalogue query passes the guard and bounds its result") {
    val r = FixtureIds.res("alice")
    val w = TimeWindow(2016, 2020)
    Seq(
      GraphQueries.researcher(r),
      GraphQueries.coauthors(r, w, 25),
      GraphQueries.coauthorEdge(FixtureIds.coedge("alice", "bob", 2016, 2020)),
      GraphQueries.works(r, 10),
      GraphQueries.paths(r, FixtureIds.res("carol"), w, 5)
    ).foreach(q => assert(q.isRight, q.toString))
    assert(GraphQueries.coauthors(r, w, 0).isLeft)
    assert(GraphQueries.coauthors(r, w, GraphQueries.MaxLimit + 1).isLeft)
    val q = GraphQueries.coauthors(r, w, 25).orThrow
    assertEquals(ujson.read(q.parametersJson)("researcherId").str, r.value)
  }

  /** A stub data-plane client: records requests, refuses everything but reads. No network. */
  private final class StubNeptune(results: Document) extends NeptunedataClient:
    var requests = Vector.empty[ExecuteOpenCypherQueryRequest]
    def serviceName(): String = "neptune-db"
    def close(): Unit = ()
    override def executeOpenCypherQuery(
        r: ExecuteOpenCypherQueryRequest
    ): ExecuteOpenCypherQueryResponse =
      requests :+= r
      ExecuteOpenCypherQueryResponse.builder().results(results).build()
    override def getLoaderJobStatus(r: GetLoaderJobStatusRequest): GetLoaderJobStatusResponse =
      GetLoaderJobStatusResponse
        .builder()
        .status("200 OK")
        .payload(
          Document.fromMap(
            Map(
              "overallStatus" -> Document.fromMap(
                Map(
                  "status" -> Document.fromString("LOAD_COMPLETED"),
                  "totalRecords" -> Document.fromNumber(42),
                  "insertErrors" -> Document.fromNumber(0)
                ).asJava
              )
            ).asJava
          )
        )
        .build()

  private val readOnly =
    NeptuneConfig("db.cluster.example.us-east-2.neptune.amazonaws.com", 8182, true, true, None)

  test(
    "runtime reader sends text and JSON parameters, returns rows; refuses a non-read-only config"
  ) {
    val row = Document.fromMap(
      Map(
        "coauthorId" -> Document.fromString("res:x"),
        "jointPublicationCount" -> Document.fromNumber(3)
      ).asJava
    )
    val stub = StubNeptune(Document.fromList(List(row).asJava))
    val reader = NeptuneGraphReader.runtime(stub, readOnly, RetryPolicy.NoRetry).orThrow
    val rows = reader
      .read(GraphQueries.coauthors(FixtureIds.res("alice"), TimeWindow(2016, 2020), 10).orThrow)
      .orThrow
    assertEquals(rows.head("coauthorId").str, "res:x")
    assertEquals(stub.requests.head.openCypherQuery(), GraphQueries.CoauthorsText)
    assertEquals(ujson.read(stub.requests.head.parameters())("limit").num, 10.0)
    assert(
      NeptuneGraphReader.runtime(stub, readOnly.copy(readOnly = false), RetryPolicy.NoRetry).isLeft
    )
  }

  test("CSV: headers, typed cells, quoting, and RFC 4180 read-back") {
    val f = CsvFile(
      CsvFile.NodeSystem ++ Seq(
        Column.Property("name", CsvType.Str),
        Column.Property("n", CsvType.LongT),
        Column.Property("d", CsvType.Dbl),
        Column.Property("b", CsvType.BoolT)
      ),
      Seq(
        Seq(
          Cell.Text("res:b"),
          Cell.Text("RESEARCHER"),
          Cell.Text("a, \"b\"\nc"),
          Cell.Whole(3),
          Cell.Real(0.1),
          Cell.Flag(true)
        ),
        Seq(
          Cell.Text("res:a"),
          Cell.Text("RESEARCHER"),
          Cell.Empty,
          Cell.Empty,
          Cell.Empty,
          Cell.Empty
        )
      )
    )
    val text = f.render
    assert(text.startsWith(":ID,:LABEL,name:String,n:Long,d:Double,b:Bool\n"))
    val rows = CsvFile.parse(text)
    assertEquals(rows(1), Seq("res:a", "RESEARCHER", "", "", "", ""), "rows are sorted by ID")
    assertEquals(rows(2), Seq("res:b", "RESEARCHER", "a, \"b\"\nc", "3", "0.1", "true"))
    intercept[java.lang.IllegalArgumentException](Cell.list(Seq("a,b")))
    intercept[java.lang.IllegalArgumentException](Cell.Real(Double.NaN).render)
  }

  private val bulk = NeptuneBulkLoadConfig(
    "arn:aws:iam::123456789012:role/neptune-bulk-load",
    "s3://example-runtime-bucket/graph/neptune-bulk"
  )

  test(
    "loader request: openCypher, IAM role, failOnError, parallelism, single-cardinality updates, edge IDs"
  ) {
    val src = "s3://example-runtime-bucket/graph/neptune-bulk/run-0123"
    val r = NeptuneLoaderRequest.build(src, bulk, "us-east-2").orThrow
    val j = r.toJson
    assertEquals(j("format").str, "opencypher")
    assertEquals(j("source").str, src)
    assertEquals(j("iamRoleArn").str, bulk.roleArn)
    assertEquals(j("region").str, "us-east-2")
    assertEquals(j("mode").str, "AUTO")
    assertEquals(j("failOnError").str, "TRUE")
    assertEquals(j("parallelism").str, "MEDIUM")
    assertEquals(j("updateSingleCardinalityProperties").str, "TRUE")
    assertEquals(j("userProvidedEdgeIds").str, "TRUE")
    assert(r.cliArgs.containsSlice(Seq("--format", "opencypher")))
    assert(r.cliArgs.contains("--user-provided-edge-ids"))
    assert(
      NeptuneLoaderRequest.build("s3://other-bucket/x", bulk, "us-east-2").isLeft,
      "source must be under load-source-uri"
    )
    assert(NeptuneLoaderRequest.build("https://x", bulk, "us-east-2").isLeft)
  }

  test("status poller: parses payload, waits a bounded number of polls") {
    val stub = StubNeptune(Document.fromNull())
    val poller = NeptuneLoaderStatusPoller(stub, RetryPolicy.NoRetry)
    val s = poller.awaitTerminal("load-1", 3, 1.second).orThrow
    assert(s.succeeded)
    assertEquals(s.totalRecords, 42L)
    var n = 0
    val stuck = new LoaderStatusPoller:
      def status(id: String) = {
        n += 1; Right(LoaderStatus(id, "LOAD_IN_PROGRESS", 0, 0, 0, 0, 0))
      }
    assert(
      stuck
        .awaitTerminal("x", 3, 1.second)
        .left
        .exists(_.isInstanceOf[StorageError.RetriesExhausted])
    )
    assertEquals(n, 3)
    assert(LoaderStatus.parse("x", ujson.Obj()).isLeft)
  }
