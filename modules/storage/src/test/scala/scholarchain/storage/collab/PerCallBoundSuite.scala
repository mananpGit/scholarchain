package scholarchain.storage.collab

import scholarchain.core.config.RequestPathConfig
import scholarchain.storage.dynamodb.*
import scholarchain.storage.fakes.InMemoryKvTable
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{CallBound, CallDeadline, JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.runtime.{CollaborationStoragePorts, CollaborationTables}
import scholarchain.storage.testkit.{RequestPathFixtures, SlowDynamoDb, StubDynamoDb}
import scholarchain.storage.testkit.Records.runId
import scholarchain.storage.{StorageError, orThrow}

import scala.concurrent.duration.*

/** Fix round 3, minor 1: one call to `MetricRanking.top` and one `QueryAuditStore.put` (its
  * conflict read included) finish or fail within one per-call bound `B` (`total-budget`) measured
  * from the start of the port call, however many DynamoDB sub-calls they make. Slow but
  * successful stubs on a virtual clock; no request leaves the process.
  */
class PerCallBoundSuite extends munit.FunSuite:
  import CollabFixtures.*

  private val tables = CollaborationTables("t-directory", "t-aggregates", "t-audit", "t-metrics")
  private def stub() = StubDynamoDb(
    Map(
      "t-directory" -> TableSchemas.ResearcherDirectory,
      "t-aggregates" -> TableSchemas.CollaborationAggregates,
      "t-audit" -> TableSchemas.QueryAudit,
      "t-metrics" -> TableSchemas.ResearcherMetricCache
    )
  )

  /** Fifty researchers in `W` and their publicationCount ranking, written through `s`. */
  private def seededRanking(s: StubDynamoDb): Seq[ResearcherMetricItem] =
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val metrics = ResearcherMetricCacheStore(
      DynamoKvTable(s, "t-metrics", TableSchemas.ResearcherMetricCache, RetryPolicy.NoRetry)
    )
    val ranking = KvMetricRanking(
      DynamoKvTable(s, "t-aggregates", TableSchemas.CollaborationAggregates, RetryPolicy.NoRetry),
      metrics
    )
    val items = (0 until 50).map(i => m(f"r$i%02d", W, 100L + i, 1, 1.0, None))
    items.foreach(metrics.put(_).orThrow)
    ranking
      .put(MetricRankingRecord.build("publicationCount", W, items, runId).orThrow, 1)
      .orThrow
    items.sortBy(-_.publicationCount)

  private def portsOver(slow: SlowDynamoDb, rp: RequestPathConfig) =
    given Sleeper = slow.sleeper
    given JitterSource = JitterSource.fixed(0.999)
    CollaborationStoragePorts.fromClient(
      slow,
      tables,
      RetryPolicy.requestPath(rp).withClock(slow.clock)
    )

  private def exceeded(r: Either[StorageError, Any]) = r match
    case Left(StorageError.RetriesExhausted(_, _, CallDeadline.Exceeded)) => true
    case _ => false

  // ---- MetricRanking.top -------------------------------------------------------------------

  test("ranking.top: 50 slow successful GetItems end within B; none starts after the deadline") {
    for rp <- Seq(RequestPathFixtures.Default, RequestPathFixtures.Custom) do
      val s = stub()
      seededRanking(s)
      val slow = SlowDynamoDb(s, getDelay = 700.millis, putDelay = 700.millis)
      val r = portsOver(slow, rp).ranking.top("publicationCount", W, 50)
      assert(exceeded(r), s"$rp -> $r")
      assert(slow.elapsed <= rp.totalBudget, s"$rp: ${slow.elapsed}")
      assert(slow.calls("GetItem") < 51, s"$rp: ${slow.calls("GetItem")} gets")
      assert(slow.started.forall(_._2 < rp.totalBudget), slow.started.toString)
      // Every attempt carries a request-level timeout of at most call-timeout and the time left.
      assert(
        slow.started.forall((_, at, t) =>
          t.exists(x => x <= rp.callTimeout && at + x <= rp.totalBudget)
        ),
        slow.started.toString
      )
  }

  test("ranking.top: an attempt running past its timeout still starts no further GetItem") {
    val rp = RequestPathFixtures.Default
    val s = stub()
    seededRanking(s)
    // The stub ignores the request timeout: each GetItem takes 4 s whatever it is given.
    val slow = SlowDynamoDb(s, 4.seconds, 4.seconds, honourOverride = false)
    val r = portsOver(slow, rp).ranking.top("publicationCount", W, 50)
    assert(exceeded(r), r.toString)
    // Starts at 0, 4, 8 and 12 s; the fourth ends at 16 s and the fifth is never started.
    assertEquals(slow.started.map(_._2), Vector(0.seconds, 4.seconds, 8.seconds, 12.seconds))
    assert(slow.elapsed <= rp.totalBudget + 4.seconds, slow.elapsed.toString)
  }

  test("ranking.top: the in-memory fake path refuses sub-calls after the deadline") {
    // A counting, delaying KeyValueTable over the in-memory fake, on a virtual clock.
    var now = 0L
    var gets = 0
    final class Delaying(inner: KeyValueTable, delay: FiniteDuration) extends KeyValueTable:
      def spec: TableSpec = inner.spec
      def put(item: Item, c: WriteCondition) = inner.put(item, c)
      def get(key: ItemKey) =
        gets += 1
        now += delay.toNanos
        inner.get(key)
      def query(p: String, sp: Option[String], l: Int, o: SortOrder) = inner.query(p, sp, l, o)
      def queryIndex(i: String, p: String, l: Int, o: SortOrder) = inner.queryIndex(i, p, l, o)
      def batchPut(items: Seq[Item]) = inner.batchPut(items)
    val aggregates = InMemoryKvTable(TableSchemas.CollaborationAggregates)
    val metricTable = InMemoryKvTable(TableSchemas.ResearcherMetricCache)
    val items = (0 until 50).map(i => m(f"r$i%02d", W, 100L + i, 1, 1.0, None))
    items.foreach(ResearcherMetricCacheStore(metricTable).put(_).orThrow)
    KvMetricRanking(aggregates, ResearcherMetricCacheStore(metricTable))
      .put(MetricRankingRecord.build("publicationCount", W, items, runId).orThrow, 1)
      .orThrow
    val bound = CallBound(15.seconds, () => now)
    val r = KvMetricRanking(
      Delaying(aggregates, 1.second),
      ResearcherMetricCacheStore(Delaying(metricTable, 1.second)),
      Some(bound)
    ).top("publicationCount", W, 50)
    assert(exceeded(r), r.toString)
    assertEquals(gets, 15) // started at 0, 1, ..., 14 s; refused at 15 s
    assertEquals(now, 15.seconds.toNanos)
  }

  test("ranking.top: the normal path is unchanged under the bound") {
    val rp = RequestPathFixtures.Default
    val s = stub()
    val expected = seededRanking(s)
    val slow = SlowDynamoDb(s, 10.millis, 10.millis)
    assertEquals(portsOver(slow, rp).ranking.top("publicationCount", W, 50), Right(expected))
    assertEquals(slow.calls("GetItem"), 51)
    assert(slow.started.forall(_._3.exists(_ <= rp.callTimeout)), slow.started.toString)
  }

  // ---- QueryAuditStore.put -----------------------------------------------------------------

  private def auditOver(rp: RequestPathConfig, getDelay: FiniteDuration, putDelay: FiniteDuration) =
    val s = stub()
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    KvQueryAuditStore(DynamoKvTable(s, "t-audit", TableSchemas.QueryAudit, RetryPolicy.NoRetry))
      .put(auditItem(outcome = "abstained"))
      .orThrow
    val slow = SlowDynamoDb(s, getDelay, putDelay)
    (portsOver(slow, rp).audit, slow)

  test("audit: a reused requestId with a slow conflict read fails within B as a Conflict") {
    val rp = RequestPathFixtures.Default
    val (audit, slow) = auditOver(rp, getDelay = 10.seconds, putDelay = 9.seconds)
    val r = audit.put(auditItem())
    r match
      case Left(StorageError.Conflict("QueryAudit", _, DynamoKvTable.ConflictUnread)) => ()
      case other => fail(s"expected the fixed conflict, got $other")
    assert(slow.elapsed <= rp.totalBudget, slow.elapsed.toString)
    assertEquals(slow.calls("PutItem"), 1)
    // The conflict read was given only the 6 s left, not the client's 10 s.
    assertEquals(slow.started.find(_._1 == "GetItem").flatMap(_._3), Some(6.seconds))
  }

  test("audit: B exhausted by the PutItem: no conflict read starts, the result is a Conflict") {
    val rp = RequestPathConfig(1.second, 10.seconds, 10.seconds, 10.seconds, 2, 10.seconds)
    val (audit, slow) = auditOver(rp, getDelay = 1.second, putDelay = 10.seconds)
    val r = audit.put(auditItem())
    assertEquals(
      r.left.toOption.collect { case c: StorageError.Conflict => c.reason },
      Some(DynamoKvTable.ConflictUnread)
    )
    assertEquals(slow.calls("GetItem"), 0)
    assertEquals(slow.elapsed, 10.seconds)
  }

  test("audit: a PutItem slower than B fails within B and is never a success") {
    val rp = RequestPathFixtures.Default
    val (audit, slow) = auditOver(rp, getDelay = 1.second, putDelay = 20.seconds)
    val r = audit.put(auditItem("req-0002"))
    assert(r.isLeft, r.toString)
    assert(slow.elapsed <= rp.totalBudget, slow.elapsed.toString)
  }

  test("audit: the normal paths (create, idempotent replay, explained conflict) are unchanged") {
    val rp = RequestPathFixtures.Default
    val (audit, slow) = auditOver(rp, getDelay = 10.millis, putDelay = 10.millis)
    assertEquals(audit.put(auditItem("req-0002")), Right(WriteOutcome.Created))
    assertEquals(audit.put(auditItem("req-0002")), Right(WriteOutcome.Unchanged))
    val r = audit.put(auditItem())
    r match
      case Left(StorageError.Conflict("QueryAudit", _, reason)) =>
        assertNotEquals(reason, DynamoKvTable.ConflictUnread)
      case other => fail(s"expected a conflict, got $other")
    assert(slow.started.forall(_._3.exists(_ <= rp.callTimeout)), slow.started.toString)
  }

  // ---- RetryPolicy.within ------------------------------------------------------------------

  test("RetryPolicy.within: budget is the time left, per-attempt capped; None once expired") {
    var now = 0L
    val bound = CallBound(15.seconds, () => now)
    val d = bound.start()
    val rp = RetryPolicy.requestPath(RequestPathFixtures.Default)
    now = 7.seconds.toNanos
    val p = rp.within(d).get
    assertEquals(p.budget.map(b => (b.total, b.perAttempt)), Some((8.seconds, 8.seconds)))
    now = 2.seconds.toNanos
    assertEquals(rp.within(d).get.budget.map(_.perAttempt), Some(10.seconds))
    assertEquals(RetryPolicy.NoRetry.within(d).get.budget.map(_.total), Some(13.seconds))
    now = 15.seconds.toNanos
    assertEquals(rp.within(d), None)
    assert(d.expired)
    assertEquals(CallBound.of(RetryPolicy.NoRetry), None)
    assertEquals(CallBound.of(rp).map(_.total), Some(15.seconds))
  }
