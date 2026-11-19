package scholarchain.storage.dynamodb

import scholarchain.storage.ports.{
  AttrValue,
  Item,
  KeyValueTable,
  SortOrder,
  WriteCondition,
  WriteOutcome
}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.FixtureIds
import scholarchain.storage.testkit.Records.*
import scholarchain.storage.{StorageError, orThrow}
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** The DynamoDB adapter against a stub client (no network): BatchWriteItem unprocessed-item retry
  * with one explicit call budget, outcome classification from `ALL_OLD`, and query ordering.
  */
class DynamoKvTableSuite extends munit.FunSuite:
  given Sleeper = _ => ()
  given JitterSource = JitterSource.fixed(0.0)

  /** Leaves the last `leaveOut` requests unprocessed on each of the next `failures` calls, and can
    * throw a throttling error instead.
    */
  private final class Stub(var failures: Int, leaveOut: Int, var throttles: Int = 0)
      extends DynamoDbClient:
    var calls = 0
    var written = Vector.empty[java.util.Map[String, AttributeValue]]
    var lastPutReturn: Option[java.util.Map[String, AttributeValue]] = None
    var queries = Vector.empty[QueryRequest]
    def serviceName(): String = "dynamodb"
    def close(): Unit = ()
    override def batchWriteItem(r: BatchWriteItemRequest): BatchWriteItemResponse =
      calls += 1
      if throttles > 0 then
        throttles -= 1
        throw AwsServiceException
          .builder()
          .statusCode(400)
          .message("ThrottlingException")
          .awsErrorDetails(
            software.amazon.awssdk.awscore.exception.AwsErrorDetails
              .builder()
              .errorCode("ThrottlingException")
              .build()
          )
          .build()
      val (table, reqs) = r.requestItems().asScala.head
      val all = reqs.asScala.toSeq
      val (done, left) =
        if failures > 0 then
          failures -= 1
          all.splitAt(math.max(0, all.size - leaveOut))
        else (all, Nil)
      written ++= done.map(_.putRequest().item())
      val b = BatchWriteItemResponse.builder()
      if left.nonEmpty then b.unprocessedItems(Map(table -> left.asJava).asJava)
      b.build()
    var puts = 0
    var stored: Option[java.util.Map[String, AttributeValue]] = None
    override def putItem(r: PutItemRequest): PutItemResponse =
      puts += 1
      val b = PutItemResponse.builder()
      lastPutReturn.foreach(b.attributes)
      b.build()
    override def getItem(r: GetItemRequest): GetItemResponse =
      val b = GetItemResponse.builder()
      stored.foreach(b.item)
      b.build()
    override def query(r: QueryRequest): QueryResponse =
      queries :+= r
      QueryResponse.builder().items(stored.toList.asJava).build()

  private def items(n: Int): Seq[Item] = (0 until n).map { i =>
    val m = FixtureIds.mnt(s"d$i")
    ItemCodecs
      .entityLink(
        link().copy(
          mentionId = m,
          edgeId = scholarchain.core.ids.StableIds
            .edgeId(scholarchain.core.model.EdgeType.ResolvesTo, m.asRef, link().researcherId.asRef)
            .fold(e => throw AssertionError(e), identity)
        )
      )
      .orThrow
  }

  private def table(stub: Stub, policy: RetryPolicy = RetryPolicy.Default) =
    DynamoKvTable(stub, "links", TableSchemas.EntityLinkCache, policy)

  test("writeChunk resends UnprocessedItems until all land") {
    val stub = Stub(failures = 2, leaveOut = 3)
    val r = table(stub).writeChunk(items(10)).orThrow
    assertEquals(r.calls, 3)
    assertEquals(r.retriedRequests, 6)
    assertEquals(stub.written.size, 10)
  }

  test("writeChunk: one budget for unprocessed items and throttling, at most maxAttempts calls") {
    val stub = Stub(failures = 100, leaveOut = 1, throttles = 2)
    table(stub, RetryPolicy(6, 1.milli, 2.millis, 0.0)).writeChunk(items(5)) match
      case Left(StorageError.RetriesExhausted(_, attempts, why)) =>
        assertEquals(attempts, 6)
        assert(why.contains("unprocessed"), why)
      case other => fail(s"expected RetriesExhausted, got $other")
    assertEquals(stub.calls, 6, "never attempts x attempts")
  }

  test("batchPut chunks by 25 and refuses duplicate keys before any call") {
    val stub = Stub(failures = 0, leaveOut = 0)
    val r = table(stub).batchPut(items(60)).orThrow
    assertEquals((r.written, r.calls), (60, 3))
    val dup = items(1)
    val stub2 = Stub(0, 0)
    assert(table(stub2).batchPut(dup ++ dup).isLeft)
    assertEquals(stub2.calls, 0)
  }

  test("put classifies from ALL_OLD with the same rule as the fake") {
    val stub = Stub(0, 0)
    val t = table(stub)
    val v1 = ItemCodecs.entityLink(link(version = 1)).orThrow
    val v2 = ItemCodecs.entityLink(link(version = 2)).orThrow
    assertEquals(t.put(v1, WriteCondition.Versioned(1)), Right(WriteOutcome.Created))
    stub.lastPutReturn = Some(DynamoAttrs.sdkItem(v1))
    assertEquals(t.put(v1, WriteCondition.Versioned(1)), Right(WriteOutcome.Unchanged))
    assertEquals(
      t.put(v2, WriteCondition.Versioned(2)),
      Right(WriteOutcome.Updated),
      "same content, new version"
    )
  }

  test("a number DynamoDB cannot store is refused as InvalidRecord before any call (put, batch)") {
    val v1 = ItemCodecs.entityLink(link()).orThrow
    Seq("1E+126", "1E-131", "123456789012345678901234567890123456789", "1E+999999999", "x")
      .foreach { n =>
        val stub = Stub(0, 0)
        val t = table(stub)
        val bad = v1 + ("extra" -> AttrValue.L(Seq(AttrValue.N(n))))
        def invalid[A](r: Either[StorageError, A]) =
          r.left.exists(_.isInstanceOf[StorageError.InvalidRecord])
        assert(invalid(t.put(bad, WriteCondition.Versioned(1))), n)
        assert(invalid(t.batchPut(Seq(bad))), n)
        assertEquals((stub.puts, stub.calls), (0, 0), s"no call for $n")
      }
  }

  test("get and query refuse a stored set or binary type; an ALL_OLD with one is Updated") {
    val stub = Stub(0, 0)
    val t = table(stub)
    val v1 = ItemCodecs.entityLink(link()).orThrow
    val withSet = new java.util.HashMap(DynamoAttrs.sdkItem(v1))
    withSet.put("tags", AttributeValue.builder().ss("a").build())
    stub.stored = Some(withSet)
    val key = TableSchemas.EntityLinkCache.keyOf(v1).orThrow
    assert(t.get(key).left.exists(_.isInstanceOf[StorageError.InvalidRecord]), t.get(key).toString)
    val q = t.query(key.partition, None, 5, SortOrder.Ascending)
    assert(q.left.exists(_.isInstanceOf[StorageError.InvalidRecord]), q.toString)
    stub.lastPutReturn = Some(withSet)
    assertEquals(t.put(v1, WriteCondition.Versioned(1)), Right(WriteOutcome.Updated))
  }

  test("query ordering is sent as ScanIndexForward") {
    val stub = Stub(0, 0)
    val t = DynamoKvTable(stub, "ledger", TableSchemas.RunLedger, RetryPolicy.NoRetry)
    t.queryIndex(TableSchemas.LedgerByStage, "s", 5, SortOrder.Descending).orThrow
    t.queryIndex(TableSchemas.LedgerByStage, "s", 5).orThrow
    assertEquals(stub.queries.map(_.scanIndexForward().booleanValue), Vector(false, true))
    assertEquals(stub.queries.head.indexName(), "stage-startedKey-index")
  }

  test("the default policy bounds a chunk at 6 calls") {
    assertEquals(RetryPolicy.Default.maxAttempts, 6)
    assertEquals(KeyValueTable.MaxBatchItems, 25)
  }
