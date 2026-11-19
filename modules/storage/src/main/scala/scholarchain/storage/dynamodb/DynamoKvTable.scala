package scholarchain.storage.dynamodb

import scholarchain.storage.StorageError
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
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

  def put(item: Item, condition: WriteCondition): Either[StorageError, WriteOutcome] =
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
      result <- retry.run(s"dynamodb:PutItem ${spec.logicalName} ${key.render}") {
        try
          val r = client.putItem(request)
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
          get(key).flatMap { existing =>
            val reason = ConditionSemantics
              .evaluate(existing, item, condition)
              .left
              .getOrElse("condition failed")
            Left(StorageError.Conflict(spec.logicalName, key.render, reason))
          }
    yield outcome

  def get(key: ItemKey): Either[StorageError, Option[Item]] =
    retry
      .run(s"dynamodb:GetItem ${spec.logicalName} ${key.render}") {
        client.getItem(
          GetItemRequest
            .builder()
            .tableName(tableName)
            .key(keyMap(key))
            .consistentRead(true)
            .build()
        )
      }
      .flatMap { r =>
        if r.hasItem && !r.item().isEmpty then
          DynamoAttrs.item(spec.logicalName, r.item()).map(Some(_))
        else Right(None)
      }

  private def runQuery(
      base: QueryRequest.Builder,
      limit: Int,
      op: String
  ): Either[StorageError, Seq[Item]] =
    @tailrec
    def loop(
        start: Option[java.util.Map[String, AttributeValue]],
        acc: Vector[Item]
    ): Either[StorageError, Seq[Item]] =
      val req = start
        .fold(base)(s => base.exclusiveStartKey(s))
        .limit(math.max(1, limit - acc.size))
        .build()
      val page = retry.run(op)(client.query(req)).flatMap { r =>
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
          else loop(Some(r.lastEvaluatedKey()), got)
    loop(None, Vector.empty)

  def query(
      partition: String,
      sortPrefix: Option[String],
      limit: Int,
      order: SortOrder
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
    runQuery(base, limit, s"dynamodb:Query ${spec.logicalName}")

  def queryIndex(
      index: String,
      partition: String,
      limit: Int,
      order: SortOrder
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
        runQuery(base, limit, s"dynamodb:Query ${spec.logicalName}/$index")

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
