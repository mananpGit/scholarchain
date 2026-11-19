package scholarchain.storage.dynamodb

import scholarchain.storage.fakes.InMemoryKvTable
import scholarchain.storage.ports.{KeyValueTable, TableSpec}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.KeyValueContract
import scholarchain.storage.testkit.Records.*
import scholarchain.storage.{StorageError, orThrow}

import scala.concurrent.duration.*

/** The conditional-write contract on the in-memory fake (the same suite runs on DynamoDB Local in
  * the DockerTest configuration), plus the fake's batch fault injection.
  */
class InMemoryKeyValueContractSuite extends KeyValueContract:
  def table(spec: TableSpec): KeyValueTable = InMemoryKvTable(spec)

  private def links(n: Int) = (0 until n).map { i =>
    val m = scholarchain.storage.testkit.FixtureIds.mnt(s"u$i")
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

  test("fake batch fault injection: unprocessed items are resent and all land") {
    var waits = Vector.empty[FiniteDuration]
    given Sleeper = d => waits :+= d
    given JitterSource = JitterSource.fixed(0.5)
    val t = InMemoryKvTable(TableSchemas.EntityLinkCache, RetryPolicy.Default)
    t.failNextBatchUnprocessed = 2
    val r = t.batchPut(links(10)).orThrow
    assertEquals(r.written, 10)
    assertEquals(r.calls, 3, "first call leaves 5, second leaves 2 or 3, third completes")
    assert(r.unprocessedRetries > 0)
    assertEquals(t.size, 10)
    assertEquals(waits.size, 2)
  }

  test("fake batch fault injection: never-processed items stop at the policy's call budget") {
    given Sleeper = _ => ()
    given JitterSource = JitterSource.fixed(0.0)
    val t = InMemoryKvTable(TableSchemas.EntityLinkCache, RetryPolicy(4, 1.milli, 2.millis, 0.0))
    t.failNextBatchUnprocessed = 100
    t.batchPut(links(3)) match
      case Left(StorageError.RetriesExhausted(_, attempts, _)) => assertEquals(attempts, 4)
      case other => fail(s"expected RetriesExhausted, got $other")
    assertEquals(t.batchCalls, 4)
  }
