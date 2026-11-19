package scholarchain.storage.fakes

import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{BatchRetry, ConditionSemantics}
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}

import scala.collection.mutable

/** In-memory [[KeyValueTable]] that behaves like the DynamoDB adapter:
  *   - the same condition semantics and outcome classification ([[ConditionSemantics]]); an
  *     accepted write stores the whole incoming item, as PutItem does;
  *   - the same pre-write checks ([[KeyValueTable.checkWritable]]: key, 400 KB size guard, and
  *     DynamoDB's number limits), 25-item batch chunking and duplicate-key refusal;
  *   - the same batch retry loop ([[BatchRetry]]); `failNextBatchUnprocessed` makes the next N
  *     batch calls leave the second half of their requests unprocessed;
  *   - sort keys and index sort keys ordered by UTF-8 bytes, and sparse indexes;
  *   - items stored and returned as DynamoDB stores them ([[Item.normalised]]: numbers
  *     canonicalised, so `1.0` reads back as `1`), so no caller or outcome can depend on the
  *     number text it wrote.
  */
final class InMemoryKvTable(
    val spec: TableSpec,
    retry: RetryPolicy = RetryPolicy.Default
)(using sleeper: Sleeper = _ => (), jitter: JitterSource = JitterSource.fixed(0.0))
    extends KeyValueTable:
  private given Ordering[(String, String)] =
    Ordering.Tuple2(KeyValueTable.Utf8Order, KeyValueTable.Utf8Order)
  private val items = mutable.TreeMap.empty[(String, String), Item]

  /** Fault injection: the next N batch calls leave half their requests unprocessed. */
  var failNextBatchUnprocessed: Int = 0
  var batchCalls: Int = 0

  private def k(key: ItemKey) = (key.partition, key.sort.getOrElse(""))

  def put(item: Item, condition: WriteCondition): Either[StorageError, WriteOutcome] =
    synchronized {
      for
        key <- KeyValueTable.checkWritable(spec, item)
        old = items.get(k(key))
        _ <- ConditionSemantics
          .evaluate(old, item, condition)
          .left
          .map(reason => StorageError.Conflict(spec.logicalName, key.render, reason))
      yield
        items.update(k(key), item.normalised)
        ConditionSemantics.classify(old, item)
    }

  def get(key: ItemKey): Either[StorageError, Option[Item]] = synchronized(Right(items.get(k(key))))

  private def ordered[A](xs: Seq[A], order: SortOrder) =
    if order == SortOrder.Ascending then xs else xs.reverse

  def query(
      partition: String,
      sortPrefix: Option[String],
      limit: Int,
      order: SortOrder
  ): Either[StorageError, Seq[Item]] =
    synchronized {
      val all = items.collect {
        case ((p, s), i) if p == partition && sortPrefix.forall(s.startsWith) => i
      }.toSeq
      Right(ordered(all, order).take(limit))
    }

  def queryIndex(
      index: String,
      partition: String,
      limit: Int,
      order: SortOrder
  ): Either[StorageError, Seq[Item]] =
    synchronized {
      spec.globalIndexes.find(_.name == index) match
        case None => Left(StorageError.NotFound(spec.logicalName, s"index $index"))
        case Some(gsi) =>
          val inIndex = items.values.toSeq
            .filter(_.string(gsi.partitionKey).contains(partition))
            .filter(i => gsi.sortKey.forall(sk => i.string(sk).isDefined)) // sparse
          val sorted = inIndex.sortBy(i => gsi.sortKey.flatMap(i.string).getOrElse(""))(using
            KeyValueTable.Utf8Order
          )
          Right(ordered(sorted, order).take(limit))
    }

  def batchPut(all: Seq[Item]): Either[StorageError, BatchWriteResult] = synchronized {
    val checked = all.foldLeft[Either[StorageError, Unit]](Right(())) { (acc, i) =>
      acc.flatMap(_ => KeyValueTable.checkWritable(spec, i).map(_ => ()))
    }
    for
      _ <- checked
      _ <- KeyValueTable.checkUniqueKeys(spec, all)
      total <- all
        .grouped(KeyValueTable.MaxBatchItems)
        .foldLeft[Either[StorageError, BatchWriteResult]](
          Right(BatchWriteResult(0, 0, 0))
        ) { (acc, chunk) =>
          acc.flatMap { t =>
            BatchRetry
              .run(s"fake:BatchWriteItem ${spec.logicalName}", chunk, retry) { pending =>
                batchCalls += 1
                val (done, left) =
                  if failNextBatchUnprocessed > 0 && pending.size > 1 then
                    failNextBatchUnprocessed -= 1
                    pending.splitAt(pending.size / 2)
                  else if failNextBatchUnprocessed > 0 then
                    failNextBatchUnprocessed -= 1
                    (Nil, pending)
                  else (pending, Nil)
                done.foreach(i => spec.keyOf(i).foreach(key => items.update(k(key), i.normalised)))
                left
              }
              .map(r =>
                BatchWriteResult(
                  t.written + chunk.size,
                  t.calls + r.calls,
                  t.unprocessedRetries + r.retriedRequests
                )
              )
          }
        }
    yield total
  }

  def size: Int = synchronized(items.size)
  def all: Seq[Item] = synchronized(items.values.toSeq)
