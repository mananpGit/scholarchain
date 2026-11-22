package scholarchain.storage.collab

import scholarchain.core.model.TimeWindow
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.dynamodb.*
import scholarchain.storage.fakes.InMemoryKvTable
import scholarchain.storage.ports.*
import scholarchain.storage.ports.collab.*
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.runtime.{CollaborationStoragePorts, CollaborationTables}
import scholarchain.storage.testkit.{HangingDynamoDb, StubDynamoDb}
import scholarchain.storage.testkit.Records.runId
import scholarchain.storage.{StorageError, orThrow}
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Adapter-specific behaviour of the collaboration ports: the DynamoDB requests they send (through
  * a stub client), stale or dangling rankings, codec refusals, the table specs, and the runtime
  * bundle. No request leaves the process.
  */
class CollaborationAdapterSuite extends munit.FunSuite:
  import CollabFixtures.*
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  private val tables = CollaborationTables("t-directory", "t-aggregates", "t-audit", "t-metrics")
  private def stub() = StubDynamoDb(
    Map(
      "t-directory" -> TableSchemas.ResearcherDirectory,
      "t-aggregates" -> TableSchemas.CollaborationAggregates,
      "t-audit" -> TableSchemas.QueryAudit,
      "t-metrics" -> TableSchemas.ResearcherMetricCache
    )
  )
  private def kv(s: StubDynamoDb, name: String, spec: TableSpec) =
    DynamoKvTable(s, name, spec, RetryPolicy.NoRetry)

  test("QueryAudit spec is exactly the Phase 9 one; proposed specs are not physical tables yet") {
    assertEquals(
      TableSchemas.QueryAudit,
      TableSpec(
        "QueryAudit",
        "requestId",
        None,
        Seq(GlobalIndex("auditDay-createdAt-index", "auditDay", Some("createdAt"))),
        Some("expiresAt")
      )
    )
    assertEquals(
      TableSchemas.proposed.map(_.logicalName),
      Seq("QueryAudit", "ResearcherDirectory", "CollaborationAggregates")
    )
    assert(TableSchemas.proposed.forall(p => !TableSchemas.all.contains(p)))
  }

  test(
    "directory: one GSI query per lookup, key = normalised name, limit sent, no base-table read"
  ) {
    val s = stub()
    val d = KvResearcherDirectory(kv(s, "t-directory", TableSchemas.ResearcherDirectory))
    people.foreach(d.put(_, 1).orThrow)
    d.exact("ALICE Smith", 7).orThrow
    d.bySurname("Smith", 3).orThrow
    val Seq(q1, q2) = s.queries: @unchecked
    assertEquals(q1.indexName(), TableSchemas.DirectoryByName)
    assertEquals(q1.expressionAttributeValues().get(":p").s(), "alice smith")
    assertEquals(q1.limit().intValue, 7)
    assertEquals(q2.indexName(), TableSchemas.DirectoryBySurname)
    assertEquals(q2.expressionAttributeValues().get(":p").s(), "smith")
    assertEquals(q2.limit().intValue, 3)
    assertEquals(s.gets, Vector.empty)
    // A name that cannot match, or a bad limit, sends nothing.
    d.exact("???", 5)
    d.exact("alice smith", 0)
    assertEquals(s.queries.size, 2)
  }

  test(
    "directory: versioned writes; an older version is refused; tampered index keys are refused"
  ) {
    val t = InMemoryKvTable(TableSchemas.ResearcherDirectory)
    val d = KvResearcherDirectory(t)
    assertEquals(d.put(alice, 2), Right(WriteOutcome.Created))
    assertEquals(d.put(alice, 2), Right(WriteOutcome.Unchanged))
    assert(d.put(alice.copy(workCount = 9), 1).left.exists(_.isInstanceOf[StorageError.Conflict]))
    assertEquals(d.put(alice.copy(workCount = 9), 3), Right(WriteOutcome.Updated))
    val stored = t.all.head
    val tampered = stored + ("normalizedName" -> AttrValue.S("bob smith"))
    assert(CollaborationCodecs.directoryEntry(tampered).isLeft)
  }

  test("directory codec refuses letterless names, negative counts, blank anchors and huge lists") {
    def bad(e: DirectoryEntry) =
      CollaborationCodecs
        .directoryEntry(e, 1)
        .left
        .exists(_.isInstanceOf[StorageError.InvalidRecord])
    assert(bad(alice.copy(displayName = "1234")))
    assert(bad(alice.copy(displayName = null)))
    assert(bad(alice.copy(workCount = -1)))
    assert(bad(alice.copy(anchorKey = " ")))
    assert(bad(alice.copy(orcid = Some(""))))
    assert(bad(alice.copy(institutionNames = Seq.fill(201)("x"))))
    assert(bad(alice.copy(displayName = "a" * 1100)))
    assert(CollaborationCodecs.directoryEntry(alice, -1).isLeft)
  }

  test("community: one strongly consistent GetItem on (COMMUNITY#id, W#start-end)") {
    val s = stub()
    val c = KvCommunityReader(kv(s, "t-aggregates", TableSchemas.CollaborationAggregates))
    c.put(community(), 1).orThrow
    assertEquals(c.community("com-7", W).orThrow, Some(community().canonical))
    val g = s.gets.last
    assertEquals(g.key().get("aggregateKey").s(), "COMMUNITY#com-7")
    assertEquals(g.key().get("windowKey").s(), "W#2016-2020")
    assertEquals(g.consistentRead().booleanValue, true)
    assertEquals(s.queries, Vector.empty)
  }

  test("community codec refuses bad records") {
    def bad(r: CommunityRecord) = CollaborationCodecs.community(r, 1).isLeft
    assert(bad(community(neighbours = Seq(NeighbourCommunity("com-7", 1)))))
    assert(
      bad(
        community(neighbours = Seq(NeighbourCommunity("com-1", 1), NeighbourCommunity("com-1", 2)))
      )
    )
    assert(bad(community(neighbours = (0 to 100).map(i => NeighbourCommunity(s"n$i", 1)))))
    assert(bad(community(neighbours = Seq(NeighbourCommunity("com-1", 0)))))
    assert(bad(community().copy(size = 0)))
    assert(bad(community().copy(algorithm = "")))
    assert(bad(community().copy(internalEdgeCount = Some(-1))))
    assert(!bad(community(neighbours = (0 until 100).map(i => NeighbourCommunity(s"n$i", 1)))))
  }

  private def rankingOver(s: StubDynamoDb) =
    val metrics = ResearcherMetricCacheStore(kv(s, "t-metrics", TableSchemas.ResearcherMetricCache))
    (KvMetricRanking(kv(s, "t-aggregates", TableSchemas.CollaborationAggregates), metrics), metrics)

  test("ranking: one GetItem for the ranking (key from the allowlist), then one per researcher") {
    val s = stub()
    val (r, metrics) = rankingOver(s)
    metrics.put(ma).orThrow
    metrics.put(mc).orThrow
    r.put(MetricRankingRecord.build("publicationCount", W, Seq(ma, mc), runId).orThrow, 1).orThrow
    val before = s.gets.size
    assertEquals(r.top("publicationCount", W, 2), Right(Seq(mc, ma)))
    val gets = s.gets.drop(before)
    assertEquals(gets.size, 3)
    assertEquals(gets.head.tableName(), "t-aggregates")
    assertEquals(gets.head.key().get("aggregateKey").s(), "RANK#publicationCount")
    assertEquals(gets.tail.map(_.tableName()), Vector("t-metrics", "t-metrics"))
  }

  test("ranking: a refused field or limit sends no request at all") {
    val s = stub()
    val (r, _) = rankingOver(s)
    r.top("publicationCount) OR 1=1", W, 5)
    r.top("publicationCount", W, 500)
    assertEquals((s.gets, s.queries), (Vector.empty, Vector.empty))
  }

  test(
    "ranking: a stale ranking is a Conflict; a ranked researcher missing from the cache NotFound"
  ) {
    val s = stub()
    val (r, metrics) = rankingOver(s)
    metrics.put(ma).orThrow
    metrics.put(mc).orThrow
    r.put(MetricRankingRecord.build("publicationCount", W, Seq(ma, mc), runId).orThrow, 1).orThrow
    metrics.put(mc.copy(publicationCount = 1, dataVersion = 2)).orThrow
    assert(r.top("publicationCount", W, 2).left.exists(_.isInstanceOf[StorageError.Conflict]))
    val (r2, m2) = rankingOver(stub())
    m2.put(ma).orThrow
    r2.put(MetricRankingRecord.build("publicationCount", W, Seq(ma, mc), runId).orThrow, 1).orThrow
    assert(r2.top("publicationCount", W, 2).left.exists(_.isInstanceOf[StorageError.NotFound]))
    // mc ranks first and is the missing one, so even limit 1 fails rather than skipping it.
    assert(r2.top("publicationCount", W, 1).left.exists(_.isInstanceOf[StorageError.NotFound]))
  }

  test("ranking record: depth bounds, ranking order and allowlist are enforced") {
    assert(MetricRankingRecord.build("publicationCount", W, metrics, runId, depth = 49).isLeft)
    assert(MetricRankingRecord.build("publicationCount", W, metrics, runId, depth = 101).isLeft)
    assert(MetricRankingRecord.build("dataVersion", W, metrics, runId).isLeft)
    val many = (0 until 150).map(i => m(s"r$i", W, i.toLong, 1, 1.0, None))
    val built = MetricRankingRecord.build("publicationCount", W, many, runId).orThrow
    assertEquals(built.entries.size, MetricRankingRecord.MaxDepth)
    assertEquals(built.entries.head._2, 149.0)
    assert(CollaborationCodecs.ranking(built, 1).isRight)
    val unsorted = built.copy(entries = built.entries.reverse)
    assert(CollaborationCodecs.ranking(unsorted, 1).isLeft)
    assert(CollaborationCodecs.ranking(built.copy(field = "nope"), 1).isLeft)
  }

  test("audit: create-once PutItem with the rendered condition, on the configured table") {
    val s = stub()
    val a = KvQueryAuditStore(kv(s, "t-audit", TableSchemas.QueryAudit))
    a.put(auditItem()).orThrow
    val p = s.puts.last
    assertEquals(p.tableName(), "t-audit")
    assertEquals(p.conditionExpression(), "attribute_not_exists(#pk) OR #h = :h")
    assertEquals(p.item().get("requestId").s(), "req-0001")
  }

  test("adapters refuse a table with the wrong spec") {
    intercept[IllegalArgumentException](
      KvQueryAuditStore(InMemoryKvTable(TableSchemas.QuerySession))
    )
    intercept[IllegalArgumentException](
      KvResearcherDirectory(InMemoryKvTable(TableSchemas.QueryAudit))
    )
    intercept[IllegalArgumentException](
      KvCommunityReader(InMemoryKvTable(TableSchemas.ResearcherMetricCache))
    )
  }

  test("runtime bundle: wired over one client, ports work, close closes it once") {
    val counting = stub()
    val p = CollaborationStoragePorts.fromClient(counting, tables, RetryPolicy.NoRetry)
    assertEquals(p.directory.exact("alice smith", 5), Right(Nil))
    assertEquals(p.communities.community("com-7", W), Right(None))
    assertEquals(p.ranking.top("publicationCount", W, 5), Right(Nil))
    assertEquals(p.audit.put(auditItem()), Right(WriteOutcome.Created))
    p.close()
    p.close()
    assertEquals(counting.closed, 1)
    assertEquals(counting.puts.map(_.tableName()), Vector("t-audit"))
  }

  test("F4: every runtime port fails within the configured budget when every call times out") {
    import scholarchain.storage.testkit.RequestPathFixtures
    val ports: Seq[(String, CollaborationStoragePorts => Either[StorageError, Any])] = Seq(
      "directory.exact" -> (_.directory.exact("alice smith", 5)),
      "directory.bySurname" -> (_.directory.bySurname("smith", 5)),
      "communities.community" -> (_.communities.community("com-7", W)),
      "ranking.top" -> (_.ranking.top("publicationCount", W, 5)),
      "audit.put" -> (_.audit.put(auditItem()))
    )
    for
      rp <- Seq(RequestPathFixtures.Default, RequestPathFixtures.Custom)
      (name, call) <- ports
    do
      val hanging = HangingDynamoDb(rp.callTimeout)
      given Sleeper = d => hanging.advance(d)
      given JitterSource = JitterSource.fixed(0.999)
      val p = CollaborationStoragePorts.fromClient(
        hanging,
        tables,
        RetryPolicy.requestPath(rp).withClock(hanging.clock)
      )
      val r = call(p)
      assert(r.left.exists(_.isInstanceOf[StorageError.RetriesExhausted]), s"$name -> $r")
      assert(hanging.calls <= rp.maxAttempts, s"$name: ${hanging.calls} calls")
      assert(hanging.elapsed <= rp.totalBudget, s"$name: ${hanging.elapsed}")
  }

  test("F4: the runtime bundle carries the configured policy and client timeouts") {
    import scholarchain.storage.testkit.RequestPathFixtures.*
    val settings = AwsClients.Settings(
      "us-east-2",
      StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
      )
    )
    val p = CollaborationStoragePorts.withSettings(settings, tables, Custom).orThrow
    assertEquals(p.retry, RetryPolicy.requestPath(Custom))
    val o = p.client
      .asInstanceOf[software.amazon.awssdk.core.SdkClient]
      .serviceClientConfiguration()
      .overrideConfiguration()
    assertEquals((o.apiCallAttemptTimeout(), o.apiCallTimeout()), sdkTimeouts(Custom))
    p.close()
  }

  test("runtime bundle: builds from fake-credential settings without a call; bad names refused") {
    val settings = AwsClients.Settings(
      "us-east-2",
      StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test-access-key-not-real", "test-secret-not-real")
      )
    )
    val rp = scholarchain.storage.testkit.RequestPathFixtures.Default
    val p = CollaborationStoragePorts.withSettings(settings, tables, rp)
    assert(p.isRight, p.toString)
    p.foreach(_.close())
    val dup =
      CollaborationStoragePorts.withSettings(settings, tables.copy(queryAudit = "t-metrics"), rp)
    assert(dup.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), dup.toString)
    val bad =
      CollaborationStoragePorts.withSettings(settings, tables.copy(queryAudit = "x y"), rp)
    assert(bad.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), bad.toString)
  }
