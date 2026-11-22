package scholarchain.storage.dynamodb

import scholarchain.storage.StorageError
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{CallDeadline, JitterSource, RetryPolicy, Sleeper}
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue,
  BatchWriteItemRequest,
  ConditionalCheckFailedException,
  GetItemRequest,
  PutItemRequest,
  PutRequest,
  QueryRequest,
  ReturnValue,
  WriteRequest
}

import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

/** Conversion between the SDK-free item model and DynamoDB attribute values. Numbers are sent and
  * read back in [[AttrValue.canonicalNumber]] form, the form DynamoDB stores, so an item read back
  * equals the item written.
  */
object DynamoAttrs:
  def toSdk(v: AttrValue): AttributeValue = v match
    case AttrValue.S(s) => AttributeValue.builder().s(s).build()
    case AttrValue.N(n) => AttributeValue.builder().n(AttrValue.canonicalNumber(n)).build()
    case AttrValue.Bool(b) => AttributeValue.builder().bool(b).build()
    case AttrValue.L(vs) => AttributeValue.builder().l(vs.map(toSdk).asJava).build()
    case AttrValue.M(m) => AttributeValue.builder().m(m.map((k, x) => k -> toSdk(x)).asJava).build()
    case AttrValue.Null => AttributeValue.builder().nul(true).build()

  /** The item model's types only: S, N, BOOL, NULL, L and M. Sets (SS, NS, BS), binary (B) and an
    * unset or unknown type are refused with the attribute path, never mapped silently to another
    * type: this code never writes them, so reading one means the item was written by something
    * else.
    */
  def fromSdk(a: AttributeValue, path: String = "item"): Either[String, AttrValue] =
    import AttributeValue.Type
    Option(a).map(_.`type`()).orNull match
      case Type.S => Right(AttrValue.S(a.s()))
      case Type.N => Right(AttrValue.N(AttrValue.canonicalNumber(a.n())))
      case Type.BOOL => Right(AttrValue.Bool(a.bool()))
      case Type.NUL => Right(AttrValue.Null)
      case Type.L =>
        a.l()
          .asScala
          .zipWithIndex
          .foldLeft[Either[String, Vector[AttrValue]]](Right(Vector.empty)) { case (acc, (x, i)) =>
            acc.flatMap(vs => fromSdk(x, s"$path[$i]").map(vs :+ _))
          }
          .map(AttrValue.L(_))
      case Type.M =>
        a.m()
          .asScala
          .toSeq
          .sortBy(_._1)
          .foldLeft[Either[String, Map[String, AttrValue]]](Right(Map.empty)) {
            case (acc, (k, x)) => acc.flatMap(m => fromSdk(x, s"$path.$k").map(v => m + (k -> v)))
          }
          .map(AttrValue.M(_))
      case Type.SS | Type.NS | Type.BS | Type.B =>
        Left(s"$path: unsupported DynamoDB type ${a.`type`()}")
      case _ => Left(s"$path: unset or unknown DynamoDB attribute type")

  def item(m: java.util.Map[String, AttributeValue]): Either[String, Item] =
    m.asScala.toSeq
      .sortBy(_._1)
      .foldLeft[Either[String, Map[String, AttrValue]]](Right(Map.empty)) { case (acc, (k, v)) =>
        acc.flatMap(attrs => fromSdk(v, k).map(x => attrs + (k -> x)))
      }
      .map(Item(_))

  /** [[item]] for a table read: a refused type is an `InvalidRecord` of that table. */
  def item(table: String, m: java.util.Map[String, AttributeValue]): Either[StorageError, Item] =
    item(m).left.map(e => StorageError.InvalidRecord(table, List(e)))

  def sdkItem(i: Item): java.util.Map[String, AttributeValue] =
    i.attrs.map((k, v) => k -> toSdk(v)).asJava

object DynamoKvTable:
  /** The reason of a refused condition whose stored item could not be read inside the deadline. */
  val ConflictUnread: String =
    "the condition failed; the stored item could not be read within the per-call bound"

  /** Page cap of one bounded (request-path) `query` or `queryIndex` call. A DynamoDB Query page
    * ends at `Limit` items or 1 MB, so with the request-path limits (at most 50 directory
    * entries, a few dozen entity links, 100 metric windows, all small items) one page answers;
    * four pages (4 MB) is far beyond any of them. A bounded call that would need a fifth page is
    * refused with `CallDeadline.capExceeded`, never truncated. Unbounded (batch, loader) queries
    * have no cap, as before.
    */
  val RequestPathMaxQueryPages: Int = 4

/** [[KeyValueTable]] on DynamoDB. The table is created by Terraform; its name comes from
  * configuration. Writes use PutItem with the rendered [[ConditionSemantics]] expression and
  * `ReturnValues=ALL_OLD`; the outcome is [[ConditionSemantics.classify]] of the old and new item,
  * the same function the in-memory fake uses. A conditional-check failure is read back to give a
  * precise conflict reason. Reads are strongly consistent on the base table.
  */
final class DynamoKvTable(
    client: DynamoDbClient,
    tableName: String,
    val spec: TableSpec,
    retry: RetryPolicy
)(using sleeper: Sleeper, jitter: JitterSource)
    extends KeyValueTable:

  private def keyMap(key: ItemKey): java.util.Map[String, AttributeValue] =
    (Map(spec.partitionKey -> AttrValue.S(key.partition)) ++
      spec.sortKey.zip(key.sort).map((n, v) => n -> AttrValue.S(v)).toMap)
      .map((k, v) => k -> DynamoAttrs.toSdk(v))
      .asJava

  /** Runs one SDK operation with the retry policy. Without a deadline: [[retry]] and the client's
    * own timeouts. With one: not started once it has passed; [[RetryPolicy.within]] the deadline;
    * each attempt carries a request-level `apiCallTimeout` of at most the time left (and never
    * more than the policy's per-attempt allowance, the client's call timeout); and a failure that
    * ends at or after the deadline is [[CallDeadline.exceeded]] with the fixed text `fixedOp`.
    */
  private def runBounded[A](
      operation: String,
      fixedOp: String,
      deadline: Option[CallDeadline]
  )(op: Option[AwsRequestOverrideConfiguration] => A): Either[StorageError, A] =
    deadline match
      case None => retry.run(operation)(op(None))
      case Some(d) => CallDeadline.runSdk(retry, d, operation, fixedOp)(o => op(Some(o)))

  def put(item: Item, condition: WriteCondition): Either[StorageError, WriteOutcome] =
    putWith(item, condition, None)

  override def put(
      item: Item,
      condition: WriteCondition,
      deadline: CallDeadline
  ): Either[StorageError, WriteOutcome] =
    putWith(item, condition, Some(deadline))

  private def putWith(
      item: Item,
      condition: WriteCondition,
      deadline: Option[CallDeadline]
  ): Either[StorageError, WriteOutcome] =
    for
      key <- KeyValueTable.checkWritable(spec, item)
      expr = ConditionSemantics.expression(spec.partitionKey, item, condition)
      request = PutItemRequest
        .builder()
        .tableName(tableName)
        .item(DynamoAttrs.sdkItem(item))
        .conditionExpression(expr.text)
        .expressionAttributeNames(expr.names.asJava)
        .expressionAttributeValues(expr.values.map((k, v) => k -> DynamoAttrs.toSdk(v)).asJava)
        .returnValues(ReturnValue.ALL_OLD)
        .build()
      result <- runBounded(
        s"dynamodb:PutItem ${spec.logicalName} ${key.render}",
        s"dynamodb:PutItem ${spec.logicalName}",
        deadline
      ) { o =>
        try
          val r =
            client.putItem(o.fold(request)(request.toBuilder.overrideConfiguration(_).build()))
          // The write is already accepted. An old item with a type this model cannot hold (a
          // set, binary) necessarily differs from the incoming item, which has none: Updated.
          Right(
            if r.hasAttributes && !r.attributes().isEmpty then
              Some(DynamoAttrs.item(r.attributes()).toOption)
            else None
          )
        catch case _: ConditionalCheckFailedException => Left(())
      }
      outcome <- result match
        case Right(None) => Right(ConditionSemantics.classify(None, item))
        case Right(Some(Some(old))) => Right(ConditionSemantics.classify(Some(old), item))
        case Right(Some(None)) => Right(WriteOutcome.Updated)
        case Left(()) =>
          def conflict(existing: Option[Item]) =
            val reason = ConditionSemantics
              .evaluate(existing, item, condition)
              .left
              .getOrElse("condition failed")
            Left(StorageError.Conflict(spec.logicalName, key.render, reason))
          deadline match
            case None => get(key).flatMap(conflict)
            // The condition was refused, so this is a Conflict whatever the read does. The read
            // only explains it, inside the same deadline; if it cannot, the reason is fixed.
            case Some(d) =>
              getWith(key, Some(d)) match
                case Right(existing) => conflict(existing)
                case Left(_) =>
                  Left(
                    StorageError.Conflict(
                      spec.logicalName,
                      key.render,
                      DynamoKvTable.ConflictUnread
                    )
                  )
    yield outcome

  def get(key: ItemKey): Either[StorageError, Option[Item]] = getWith(key, None)

  override def get(key: ItemKey, deadline: CallDeadline): Either[StorageError, Option[Item]] =
    getWith(key, Some(deadline))

  private def getWith(
      key: ItemKey,
      deadline: Option[CallDeadline]
  ): Either[StorageError, Option[Item]] =
    val request = GetItemRequest
      .builder()
      .tableName(tableName)
      .key(keyMap(key))
      .consistentRead(true)
      .build()
    runBounded(
      s"dynamodb:GetItem ${spec.logicalName} ${key.render}",
      s"dynamodb:GetItem ${spec.logicalName}",
      deadline
    )(o => client.getItem(o.fold(request)(request.toBuilder.overrideConfiguration(_).build())))
      .flatMap { r =>
        if r.hasItem && !r.item().isEmpty then
          DynamoAttrs.item(spec.logicalName, r.item()).map(Some(_))
        else Right(None)
      }

  /** Pages a Query. Without a deadline: one [[retry]] run per page, no page cap (batch and loader
    * paths, unchanged). With one (a request-path port call): every page shares the deadline; a
    * page is not started once it has passed; each page's request is given at most the time left
    * ([[runBounded]]); and a call that would need more than
    * [[DynamoKvTable.RequestPathMaxQueryPages]] pages is refused with `CallDeadline.capExceeded`.
    */
  private def runQuery(
      base: QueryRequest.Builder,
      limit: Int,
      op: String,
      deadline: Option[CallDeadline]
  ): Either[StorageError, Seq[Item]] =
    @tailrec
    def loop(
        start: Option[java.util.Map[String, AttributeValue]],
        acc: Vector[Item],
        pages: Int
    ): Either[StorageError, Seq[Item]] =
      val req = start
        .fold(base)(s => base.exclusiveStartKey(s))
        .limit(math.max(1, limit - acc.size))
        .build()
      val refused = deadline.flatMap { d =>
        if d.expired then Some(CallDeadline.exceeded(op, 0))
        else if pages >= DynamoKvTable.RequestPathMaxQueryPages then
          Some(CallDeadline.capExceeded(op, DynamoKvTable.RequestPathMaxQueryPages))
        else None
      }
      val page = refused
        .toLeft(())
        .flatMap(_ =>
          runBounded(op, op, deadline)(o =>
            client.query(o.fold(req)(req.toBuilder.overrideConfiguration(_).build()))
          )
        )
        .flatMap { r =>
          r.items()
            .asScala
            .foldLeft[Either[StorageError, Vector[Item]]](Right(Vector.empty)) { (acc, m) =>
              acc.flatMap(is => DynamoAttrs.item(spec.logicalName, m).map(is :+ _))
            }
            .map(items => (r, items))
        }
      page match
        case Left(e) => Left(e)
        case Right((r, items)) =>
          val got = acc ++ items
          if got.size >= limit || !r.hasLastEvaluatedKey || r.lastEvaluatedKey().isEmpty then
            Right(got.take(limit))
          else loop(Some(r.lastEvaluatedKey()), got, pages + 1)
    loop(None, Vector.empty, 0)

  def query(
      partition: String,
      sortPrefix: Option[String],
      limit: Int,
      order: SortOrder
  ): Either[StorageError, Seq[Item]] = queryWith(partition, sortPrefix, limit, order, None)

  override def query(
      partition: String,
      sortPrefix: Option[String],
      limit: Int,
      order: SortOrder,
      deadline: CallDeadline
  ): Either[StorageError, Seq[Item]] =
    queryWith(partition, sortPrefix, limit, order, Some(deadline))

  private def queryWith(
      partition: String,
      sortPrefix: Option[String],
      limit: Int,
      order: SortOrder,
      deadline: Option[CallDeadline]
  ): Either[StorageError, Seq[Item]] =
    val (cond, names, values) = (spec.sortKey, sortPrefix) match
      case (Some(sk), Some(p)) =>
        (
          "#pk = :p AND begins_with(#sk, :s)",
          Map("#pk" -> spec.partitionKey, "#sk" -> sk),
          Map(":p" -> AttrValue.S(partition), ":s" -> AttrValue.S(p))
        )
      case _ => ("#pk = :p", Map("#pk" -> spec.partitionKey), Map(":p" -> AttrValue.S(partition)))
    val base = QueryRequest
      .builder()
      .tableName(tableName)
      .keyConditionExpression(cond)
      .expressionAttributeNames(names.asJava)
      .expressionAttributeValues(values.map((k, v) => k -> DynamoAttrs.toSdk(v)).asJava)
      .consistentRead(true)
      .scanIndexForward(order == SortOrder.Ascending)
    runQuery(base, limit, s"dynamodb:Query ${spec.logicalName}", deadline)

  def queryIndex(
      index: String,
      partition: String,
      limit: Int,
      order: SortOrder
  ): Either[StorageError, Seq[Item]] = queryIndexWith(index, partition, limit, order, None)

  override def queryIndex(
      index: String,
      partition: String,
      limit: Int,
      order: SortOrder,
      deadline: CallDeadline
  ): Either[StorageError, Seq[Item]] =
    queryIndexWith(index, partition, limit, order, Some(deadline))

  private def queryIndexWith(
      index: String,
      partition: String,
      limit: Int,
      order: SortOrder,
      deadline: Option[CallDeadline]
  ): Either[StorageError, Seq[Item]] =
    spec.globalIndexes.find(_.name == index) match
      case None => Left(StorageError.NotFound(spec.logicalName, s"index $index"))
      case Some(gsi) =>
        val base = QueryRequest
          .builder()
          .tableName(tableName)
          .indexName(index)
          .keyConditionExpression("#pk = :p")
          .expressionAttributeNames(Map("#pk" -> gsi.partitionKey).asJava)
          .expressionAttributeValues(Map(":p" -> DynamoAttrs.toSdk(AttrValue.S(partition))).asJava)
          .scanIndexForward(order == SortOrder.Ascending)
        runQuery(base, limit, s"dynamodb:Query ${spec.logicalName}/$index", deadline)

  def batchPut(items: Seq[Item]): Either[StorageError, BatchWriteResult] =
    val checked = items.foldLeft[Either[StorageError, Unit]](Right(())) { (acc, i) =>
      acc.flatMap(_ => KeyValueTable.checkWritable(spec, i).map(_ => ()))
    }
    for
      _ <- checked
      _ <- KeyValueTable.checkUniqueKeys(spec, items)
      total <- items
        .grouped(KeyValueTable.MaxBatchItems)
        .foldLeft[Either[StorageError, BatchWriteResult]](Right(BatchWriteResult(0, 0, 0))) {
          (acc, chunk) =>
            acc.flatMap(t =>
              writeChunk(chunk).map(r =>
                BatchWriteResult(
                  t.written + chunk.size,
                  t.calls + r.calls,
                  t.unprocessedRetries + r.retriedRequests
                )
              )
            )
        }
    yield total

  /** One chunk of at most 25 items, through [[BatchRetry]]: at most `retry.maxAttempts` calls in
    * total for the chunk, whether a call throws a retryable error or returns unprocessed items.
    */
  private[dynamodb] def writeChunk(chunk: Seq[Item]): Either[StorageError, BatchRetry.Result] =
    val requests = chunk.map(i =>
      WriteRequest
        .builder()
        .putRequest(PutRequest.builder().item(DynamoAttrs.sdkItem(i)).build())
        .build()
    )
    BatchRetry.run(s"dynamodb:BatchWriteItem ${spec.logicalName}", requests, retry) { pending =>
      val r = client.batchWriteItem(
        BatchWriteItemRequest
          .builder()
          .requestItems(Map(tableName -> pending.asJava).asJava)
          .build()
      )
      if r.hasUnprocessedItems then
        Option(r.unprocessedItems().get(tableName)).map(_.asScala.toSeq).getOrElse(Nil)
      else Nil
    }
