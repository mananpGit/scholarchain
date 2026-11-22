package scholarchain.storage.runtime

import scholarchain.core.config.{DynamoDbTables, RequestPathConfig}
import scholarchain.core.ids.VectorKey
import scholarchain.core.model.TimeWindow
import scholarchain.storage.collab.CollabFixtures
import scholarchain.storage.dynamodb.*
import scholarchain.storage.ports.{KeyValueTable, PutOutcome}
import scholarchain.storage.ports.collab.ResearcherDirectory
import scholarchain.storage.retry.{CallDeadline, JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.s3.S3ObjectStore
import scholarchain.storage.testkit.*
import scholarchain.storage.testkit.Records.{link, runId}
import scholarchain.storage.vectors.S3VectorStore
import scholarchain.storage.{StorageError, orThrow}

import scala.concurrent.duration.*

/** Fix round 4, major 5 (storage part): every request-path port call that makes more than one SDK
  * request (Query pages, QueryVectors pages, GetVectors batches, ListObjectsV2 pages, a write and
  * its explaining read) finishes or fails within one per-call bound `B` (`total-budget`) measured
  * from the start of the port call. Slow but successful stubs on a virtual clock; no request
  * leaves the process.
  *
  * For each call: many slow pages or batches fail within about `B`; no page or batch starts at or
  * after `B`; every request-level `apiCallTimeout` is at most `call-timeout` and the time left;
  * the page or batch cap is refused with the fixed error; the normal path is unchanged.
  */
class PagedCallBoundSuite extends munit.FunSuite:
  import CollabFixtures.{W, entry, m}

  private val rps = Seq(RequestPathFixtures.Default, RequestPathFixtures.Custom)
  private val collabTables =
    CollaborationTables("t-directory", "t-aggregates", "t-audit", "t-metrics")
  private val dynamoTables = DynamoDbTables(
    "t-ledger",
    "t-links",
    "t-sessions",
    "t-bundles",
    "t-artifacts",
    "t-metrics"
  )

  private def exceeded(r: Either[StorageError, Any]) = r match
    case Left(StorageError.RetriesExhausted(_, _, CallDeadline.Exceeded)) => true
    case _ => false

  private def capped(r: Either[StorageError, Any], op: String, cap: Int) =
    r == Left(CallDeadline.capExceeded(op, cap))

  private type Started = Vector[(String, FiniteDuration, Option[FiniteDuration])]

  /** No request starts at or after `B`, and each carries a timeout within the time left. */
  private def assertWithinB(started: Started, rp: RequestPathConfig)(using munit.Location) =
    assert(started.nonEmpty)
    assert(started.forall(_._2 < rp.totalBudget), started.toString)
    assert(
      started.forall((_, at, t) => t.exists(x => x <= rp.callTimeout && at + x <= rp.totalBudget)),
      started.toString
    )

  private def policy(rp: RequestPathConfig, clock: scholarchain.storage.retry.MonotonicClock) =
    RetryPolicy.requestPath(rp).withClock(clock)

  // ---- DynamoDB fixtures -------------------------------------------------------------------

  private def stub() = StubDynamoDb(
    Map(
      "t-directory" -> TableSchemas.ResearcherDirectory,
      "t-aggregates" -> TableSchemas.CollaborationAggregates,
      "t-audit" -> TableSchemas.QueryAudit,
      "t-metrics" -> TableSchemas.ResearcherMetricCache,
      "t-links" -> TableSchemas.EntityLinkCache
    )
  )

  private given unboundedSleeper: Sleeper = _ => ()
  private given unboundedJitter: JitterSource = JitterSource.fixed(0.0)

  /** Fifty entries that share one normalised name and one surname. */
  private val people = (0 until 50).map(i => entry(f"p$i%02d", "Alice Smith"))
  private val nameKey = people.head.normalizedName

  private def seededDirectory(): StubDynamoDb =
    val s = stub()
    val d = KvResearcherDirectory(
      DynamoKvTable(s, "t-directory", TableSchemas.ResearcherDirectory, RetryPolicy.NoRetry)
    )
    people.foreach(d.put(_, 1).orThrow)
    s

  private val alice = people.head.researcherId
  private val links = (0 until 40).map(i =>
    link().copy(
      mentionId = FixtureIds.mnt(f"m$i%02d"),
      researcherId = alice,
      edgeId = FixtureIds.edge("RESOLVES_TO", "mnt", f"m$i%02d", "res", "p00")
    )
  )

  private def seededLinks(): StubDynamoDb =
    val s = stub()
    val store =
      EntityLinkCacheStore(
        DynamoKvTable(s, "t-links", TableSchemas.EntityLinkCache, RetryPolicy.NoRetry)
      )
    links.foreach(store.put(_).orThrow)
    s

  private def directoryOver(slow: SlowDynamoDb, rp: RequestPathConfig): ResearcherDirectory =
    given Sleeper = slow.sleeper
    given JitterSource = JitterSource.fixed(0.999)
    CollaborationStoragePorts.fromClient(slow, collabTables, policy(rp, slow.clock)).directory

  private def linksOver(slow: SlowDynamoDb, rp: RequestPathConfig): EntityLinkCacheStore =
    given Sleeper = slow.sleeper
    given JitterSource = JitterSource.fixed(0.999)
    RequestPathReads.entityLinksFromClient(slow, dynamoTables, policy(rp, slow.clock)).port

  private def metricsOver(slow: SlowDynamoDb, rp: RequestPathConfig): ResearcherMetricCacheStore =
    given Sleeper = slow.sleeper
    given JitterSource = JitterSource.fixed(0.999)
    RequestPathReads.metricCacheFromClient(slow, dynamoTables, policy(rp, slow.clock)).port

  private val directoryCalls
      : Seq[(String, ResearcherDirectory => Either[StorageError, Any], String)] =
    Seq(
      (
        "exact",
        _.exact(nameKey, 50),
        s"dynamodb:Query ResearcherDirectory/${TableSchemas.DirectoryByName}"
      ),
      (
        "bySurname",
        _.bySurname("smith", 50),
        s"dynamodb:Query ResearcherDirectory/${TableSchemas.DirectoryBySurname}"
      )
    )

  // ---- ResearcherDirectory.exact and bySurname --------------------------------------------

  for (name, call, op) <- directoryCalls do
    test(s"directory.$name: many slow Query pages fail within B; none starts after B") {
      for rp <- rps do
        val s = seededDirectory()
        s.queryPageSize = Some(1)
        val slow = SlowDynamoDb(s, getDelay = 4.seconds, putDelay = 4.seconds)
        val r = call(directoryOver(slow, rp))
        assert(exceeded(r), s"$rp -> $r")
        assert(slow.elapsed <= rp.totalBudget, s"$rp: ${slow.elapsed}")
        assert(slow.calls("Query") <= DynamoKvTable.RequestPathMaxQueryPages)
        assertWithinB(slow.started, rp)
    }

    test(s"directory.$name: a page running past its timeout still starts no page after B") {
      val rp = RequestPathFixtures.Default
      val s = seededDirectory()
      s.queryPageSize = Some(1)
      // The stub ignores the request timeout: each page takes 6 s whatever it is given.
      val slow = SlowDynamoDb(s, 6.seconds, 6.seconds, honourOverride = false)
      val r = call(directoryOver(slow, rp))
      assert(exceeded(r), r.toString)
      assertEquals(slow.started.map(_._2), Vector(0.seconds, 6.seconds, 12.seconds))
      assert(slow.elapsed <= rp.totalBudget + rp.callTimeout, slow.elapsed.toString)
    }

    test(s"directory.$name: more than the page cap is refused with the fixed error") {
      val rp = RequestPathFixtures.Default
      val s = seededDirectory()
      s.queryPageSize = Some(1)
      val slow = SlowDynamoDb(s, 10.millis, 10.millis)
      val r = call(directoryOver(slow, rp))
      assert(capped(r, op, DynamoKvTable.RequestPathMaxQueryPages), r.toString)
      assertEquals(slow.calls("Query"), DynamoKvTable.RequestPathMaxQueryPages)
    }

    test(s"directory.$name: the normal path is unchanged (one page, and paging within the cap)") {
      for pageSize <- Seq(None, Some(20)) do
        val rp = RequestPathFixtures.Default
        val s = seededDirectory()
        s.queryPageSize = pageSize
        val slow = SlowDynamoDb(s, 10.millis, 10.millis)
        assertEquals(call(directoryOver(slow, rp)), Right(CollabFixtures.byId(people)))
        assertEquals(slow.calls("Query"), if pageSize.isEmpty then 1 else 3)
        assertWithinB(slow.started, rp)
    }

  // ---- EntityLinkCacheStore.byResearcher ---------------------------------------------------

  test("entityLinks.byResearcher: many slow Query pages fail within B; none starts after B") {
    for rp <- rps do
      val s = seededLinks()
      s.queryPageSize = Some(1)
      val slow = SlowDynamoDb(s, 4.seconds, 4.seconds)
      val r = linksOver(slow, rp).byResearcher(alice, 25)
      assert(exceeded(r), s"$rp -> $r")
      assert(slow.elapsed <= rp.totalBudget, s"$rp: ${slow.elapsed}")
      assertWithinB(slow.started, rp)
  }

  test("entityLinks.byResearcher: a page running past its timeout starts no page after B") {
    val rp = RequestPathFixtures.Default
    val s = seededLinks()
    s.queryPageSize = Some(1)
    val slow = SlowDynamoDb(s, 6.seconds, 6.seconds, honourOverride = false)
    assert(exceeded(linksOver(slow, rp).byResearcher(alice, 25)))
    assertEquals(slow.started.map(_._2), Vector(0.seconds, 6.seconds, 12.seconds))
  }

  test("entityLinks.byResearcher: more than the page cap is refused with the fixed error") {
    val s = seededLinks()
    s.queryPageSize = Some(1)
    val slow = SlowDynamoDb(s, 10.millis, 10.millis)
    val r = linksOver(slow, RequestPathFixtures.Default).byResearcher(alice, 25)
    val op = s"dynamodb:Query EntityLinkCache/${TableSchemas.LinksByResearcher}"
    assert(capped(r, op, DynamoKvTable.RequestPathMaxQueryPages), r.toString)
    assertEquals(slow.calls("Query"), DynamoKvTable.RequestPathMaxQueryPages)
  }

  test("entityLinks.byResearcher: the normal path is unchanged") {
    for pageSize <- Seq(None, Some(10)) do
      val rp = RequestPathFixtures.Default
      val s = seededLinks()
      s.queryPageSize = pageSize
      val slow = SlowDynamoDb(s, 10.millis, 10.millis)
      val r = linksOver(slow, rp).byResearcher(alice, 25)
      // The GSI's sort key is the mention ID: the first 25 in UTF-8 order.
      val expected = links.map(_.mentionId).sortBy(_.value)(using KeyValueTable.Utf8Order).take(25)
      assertEquals(r.map(_.map(_.mentionId)), Right(expected))
      assertEquals(slow.calls("Query"), if pageSize.isEmpty then 1 else 3)
      assertWithinB(slow.started, rp)
  }

  test("entityLinks on the request path: put shares one deadline; putAll is refused") {
    val rp = RequestPathFixtures.Default
    val s = seededLinks()
    // A stale version: the PutItem (9 s) is refused, and the explaining read gets the 6 s left.
    val slow = SlowDynamoDb(s, getDelay = 10.seconds, putDelay = 9.seconds)
    val store = linksOver(slow, rp)
    val r = store.put(links.head.copy(dataVersion = 0, resolution = "other"))
    assertEquals(
      r.left.toOption.collect { case c: StorageError.Conflict => c.reason },
      Some(DynamoKvTable.ConflictUnread)
    )
    assert(slow.elapsed <= rp.totalBudget, slow.elapsed.toString)
    assertEquals(slow.started.find(_._1 == "GetItem").flatMap(_._3), Some(6.seconds))
    assertEquals(
      store.putAll(links),
      Left(StorageError.Unsupported(EntityLinkCacheStore.PutAllRefused))
    )
    // The loader path (no bound) still writes in batches.
    val unbounded =
      EntityLinkCacheStore(
        DynamoKvTable(stub(), "t-links", TableSchemas.EntityLinkCache, RetryPolicy.NoRetry)
      )
    assertEquals(unbounded.putAll(Nil).map(_.written), Right(0))
  }

  // ---- ResearcherMetricCacheStore.allWindows -----------------------------------------------

  test("metricCache.allWindows: slow pages fail within B; normal path unchanged") {
    val windows = Seq(W, TimeWindow(2011, 2015), TimeWindow(2021, 2025), TimeWindow(1000, 2027))
    def seeded() =
      val s = stub()
      val store = ResearcherMetricCacheStore(
        DynamoKvTable(s, "t-metrics", TableSchemas.ResearcherMetricCache, RetryPolicy.NoRetry)
      )
      windows.foreach(w => store.put(m("p00", w, 3, 1, 1.0, None)).orThrow)
      s
    for rp <- rps do
      val s = seeded()
      s.queryPageSize = Some(1)
      val slow = SlowDynamoDb(s, 4.seconds, 4.seconds)
      val r = metricsOver(slow, rp).allWindows(alice)
      assert(exceeded(r), s"$rp -> $r")
      assert(slow.elapsed <= rp.totalBudget, s"$rp: ${slow.elapsed}")
      assertWithinB(slow.started, rp)
    val slow = SlowDynamoDb(seeded(), 10.millis, 10.millis)
    assertEquals(
      metricsOver(slow, RequestPathFixtures.Default).allWindows(alice).map(_.size),
      Right(4)
    )
    assertEquals(slow.calls("Query"), 1)
  }

  // ---- S3VectorStore.query -----------------------------------------------------------------

  private def vectorsOver(stub: SlowS3Vectors, rp: RequestPathConfig) =
    given Sleeper = stub.slow.sleeper
    given JitterSource = JitterSource.fixed(0.999)
    RequestPathReads
      .vectorStoreFromClient(stub, "example-vectors", policy(rp, stub.slow.clock))
      .port

  private val q = Array.fill(4)(0.1f)

  test("vectors.query: many slow QueryVectors pages fail within B; none starts after B") {
    for rp <- rps do
      // topK 1000: page cap 12; ten pages of 100 would be needed.
      val stub = SlowS3Vectors(4.seconds, hits = 1000, pageSize = 100)
      val r = vectorsOver(stub, rp).query("idx", q, 1000, None)
      assert(exceeded(r), s"$rp -> $r")
      assert(stub.slow.elapsed <= rp.totalBudget, s"$rp: ${stub.slow.elapsed}")
      assertWithinB(stub.slow.started, rp)
  }

  test("vectors.query: a page running past its timeout still starts no page after B") {
    val rp = RequestPathFixtures.Default
    val stub = SlowS3Vectors(6.seconds, hits = 1000, pageSize = 100, honourOverride = false)
    assert(exceeded(vectorsOver(stub, rp).query("idx", q, 1000, None)))
    assertEquals(stub.slow.started.map(_._2), Vector(0.seconds, 6.seconds, 12.seconds))
    assert(stub.slow.elapsed <= rp.totalBudget + rp.callTimeout)
  }

  test("vectors.query: more than the page cap is refused with the fixed error") {
    // topK 30: cap 2 pages; the stub serves 10 hits per page.
    val stub = SlowS3Vectors(10.millis, hits = 30, pageSize = 10)
    val r = vectorsOver(stub, RequestPathFixtures.Default).query("idx", q, 30, None)
    assert(capped(r, S3VectorStore.QueryVectorsOp, S3VectorStore.queryPageCap(30)), r.toString)
    assertEquals(stub.slow.calls("QueryVectors"), 2)
  }

  test(
    "vectors.query: the normal path is unchanged; the unbounded path still truncates at the cap"
  ) {
    for pageSize <- Seq(100, 15) do
      val rp = RequestPathFixtures.Default
      val stub = SlowS3Vectors(10.millis, hits = 30, pageSize = pageSize)
      val r = vectorsOver(stub, rp).query("idx", q, 30, None)
      assertEquals(r.map(_.map(_.key)), Right((0 until 30).map(i => f"k$i%05d")))
      assertEquals(stub.slow.calls("QueryVectors"), if pageSize == 100 then 1 else 2)
      assertWithinB(stub.slow.started, rp)
    val stub = SlowS3Vectors(10.millis, hits = 30, pageSize = 10)
    val batch = S3VectorStore(stub, "example-vectors", RetryPolicy.NoRetry)
    assertEquals(batch.query("idx", q, 30, None).map(_.size), Right(20))
    assert(stub.slow.started.forall(_._3.isEmpty), "no request-level override without a bound")
  }

  // ---- S3VectorStore.get -------------------------------------------------------------------

  private def keys(n: Int) =
    (0 until n).map(i => VectorKey.parse(f"vec:$i%032x").fold(e => fail(e.toString), identity))

  test("vectors.get: many slow GetVectors batches fail within B; none starts after B") {
    for rp <- rps do
      val stub = SlowS3Vectors(4.seconds, hits = 0, pageSize = 0)
      val r = vectorsOver(stub, rp).get("idx", keys(1000))
      assert(exceeded(r), s"$rp -> $r")
      assert(stub.slow.elapsed <= rp.totalBudget, s"$rp: ${stub.slow.elapsed}")
      assertWithinB(stub.slow.started, rp)
  }

  test("vectors.get: a batch running past its timeout still starts no batch after B") {
    val rp = RequestPathFixtures.Default
    val stub = SlowS3Vectors(6.seconds, hits = 0, pageSize = 0, honourOverride = false)
    assert(exceeded(vectorsOver(stub, rp).get("idx", keys(1000))))
    assertEquals(stub.slow.started.map(_._2), Vector(0.seconds, 6.seconds, 12.seconds))
  }

  test("vectors.get: more than the batch cap is refused before any call") {
    val stub = SlowS3Vectors(10.millis, hits = 0, pageSize = 0)
    val n = S3VectorStore.RequestPathMaxGetBatches * 100 + 1
    val r = vectorsOver(stub, RequestPathFixtures.Default).get("idx", keys(n))
    assert(
      capped(r, S3VectorStore.GetVectorsOp, S3VectorStore.RequestPathMaxGetBatches),
      r.toString
    )
    assertEquals(stub.slow.started, Vector.empty)
  }

  test("vectors.get: the normal path is unchanged") {
    val rp = RequestPathFixtures.Default
    val stub = SlowS3Vectors(10.millis, hits = 0, pageSize = 0)
    val r = vectorsOver(stub, rp).get("idx", keys(150))
    assertEquals(r.map(_.map(_.key)), Right(keys(150).map(_.value)))
    assertEquals(stub.slow.calls("GetVectors"), 2)
    assertWithinB(stub.slow.started, rp)
  }

  // ---- S3ObjectStore.list and putImmutable -------------------------------------------------

  private def objectsOver(stub: SlowS3, rp: RequestPathConfig) =
    given Sleeper = stub.slow.sleeper
    given JitterSource = JitterSource.fixed(0.999)
    RequestPathReads.objectsFromClient(stub, "example-bucket", policy(rp, stub.slow.clock)).port

  test("objects.list: slow pages fail within B; the cap is refused; the normal path is unchanged") {
    for rp <- rps do
      val stub = SlowS3(4.seconds, keys = 5000, pageSize = 1000, exists = false)
      val r = objectsOver(stub, rp).list("p/", 5000)
      assert(exceeded(r), s"$rp -> $r")
      assert(stub.slow.elapsed <= rp.totalBudget, s"$rp: ${stub.slow.elapsed}")
      assertWithinB(stub.slow.started, rp)
    val rp = RequestPathFixtures.Default
    val capStub = SlowS3(10.millis, keys = 20000, pageSize = 1000, exists = false)
    val r = objectsOver(capStub, rp).list("p/", 20000)
    assert(capped(r, S3ObjectStore.ListOp, S3ObjectStore.RequestPathMaxListPages), r.toString)
    assertEquals(capStub.slow.calls("ListObjectsV2"), S3ObjectStore.RequestPathMaxListPages)
    val ok = SlowS3(10.millis, keys = 1500, pageSize = 1000, exists = false)
    assertEquals(objectsOver(ok, rp).list("p/", 2000).map(_.size), Right(1500))
    assertEquals(ok.slow.calls("ListObjectsV2"), 2)
    assertWithinB(ok.slow.started, rp)
  }

  test("objects.putImmutable: the PutObject and the HeadObject after a 412 share one deadline") {
    val rp = RequestPathFixtures.Default
    val stub = SlowS3(9.seconds, keys = 0, pageSize = 0, exists = true)
    val r = objectsOver(stub, rp).putImmutable("p/x", "abc".getBytes, "text/plain")
    assert(exceeded(r), r.toString)
    assert(stub.slow.elapsed <= rp.totalBudget, stub.slow.elapsed.toString)
    assertEquals(stub.slow.started.find(_._1 == "HeadObject").flatMap(_._3), Some(6.seconds))
    val ok = SlowS3(10.millis, keys = 0, pageSize = 0, exists = false)
    assertEquals(
      objectsOver(ok, rp).putImmutable("p/x", "abc".getBytes, "text/plain"),
      Right(PutOutcome.Created)
    )
  }

  test("unbounded builds are unchanged: no bound, no request-level override") {
    val s = seededDirectory()
    val slow = SlowDynamoDb(s, 10.millis, 10.millis)
    val d = KvResearcherDirectory(
      DynamoKvTable(slow, "t-directory", TableSchemas.ResearcherDirectory, RetryPolicy.Default)
    )
    assertEquals(d.exact(nameKey, 50), Right(CollabFixtures.byId(people)))
    assert(slow.started.forall(_._3.isEmpty), slow.started.toString)
  }
