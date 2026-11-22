package scholarchain.storage.testkit

import scholarchain.storage.dynamodb.{ConditionSemantics, DynamoAttrs}
import scholarchain.storage.fakes.InMemoryKvTable
import scholarchain.storage.ports.*
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import scala.jdk.CollectionConverters.*

/** A [[DynamoDbClient]] stub (no network) that serves PutItem, GetItem and Query from one
  * [[InMemoryKvTable]] per physical table name, so the real `DynamoKvTable` request building and
  * response decoding run end to end. PutItem reconstructs the [[WriteCondition]] from the rendered
  * expression (CreateOnce or Versioned, the two the collaboration stores use) and throws
  * `ConditionalCheckFailedException` when the shared semantics refuse it. Every request is
  * recorded.
  */
final class StubDynamoDb(tables: Map[String, TableSpec]) extends DynamoDbClient:
  private val backing = tables.map((n, s) => n -> InMemoryKvTable(s))
  var puts: Vector[PutItemRequest] = Vector.empty
  var gets: Vector[GetItemRequest] = Vector.empty
  var queries: Vector[QueryRequest] = Vector.empty
  var closed: Int = 0

  def serviceName(): String = "dynamodb"
  def close(): Unit = closed += 1

  private def table(name: String) =
    backing.getOrElse(name, throw ResourceNotFoundException.builder().message(name).build())

  private def item(m: java.util.Map[String, AttributeValue]): Item =
    DynamoAttrs.item(m).fold(e => throw AssertionError(e), identity)

  private def str(v: AttributeValue) = v.s()

  override def putItem(r: PutItemRequest): PutItemResponse =
    puts :+= r
    val t = table(r.tableName())
    val incoming = item(r.item())
    val values = r.expressionAttributeValues().asScala
    val candidates = Seq(WriteCondition.CreateOnce) ++
      values.get(":v").map(v => WriteCondition.Versioned(v.n().toLong))
    val condition = candidates
      .find(c =>
        ConditionSemantics.expression(t.spec.partitionKey, incoming, c).text == r
          .conditionExpression()
      )
      .getOrElse(throw UnsupportedOperationException(r.conditionExpression()))
    val key = t.spec.keyOf(incoming).fold(e => throw AssertionError(e), identity)
    val old = t.get(key).fold(e => throw AssertionError(e), identity)
    t.put(incoming, condition) match
      case Left(_: scholarchain.storage.StorageError.Conflict) =>
        throw ConditionalCheckFailedException
          .builder()
          .message("The conditional request failed")
          .build()
      case Left(e) => throw AssertionError(e)
      case Right(_) =>
        val b = PutItemResponse.builder()
        old.foreach(o => b.attributes(DynamoAttrs.sdkItem(o)))
        b.build()

  override def getItem(r: GetItemRequest): GetItemResponse =
    gets :+= r
    val t = table(r.tableName())
    val k = r.key().asScala
    val key = ItemKey(str(k(t.spec.partitionKey)), t.spec.sortKey.map(s => str(k(s))))
    val b = GetItemResponse.builder()
    t.get(key)
      .fold(e => throw AssertionError(e), identity)
      .foreach(i => b.item(DynamoAttrs.sdkItem(i)))
    b.build()

  /** With `Some(n)`, a Query page holds at most `n` items and carries a `LastEvaluatedKey` while
    * more remain, as DynamoDB does when a page reaches 1 MB. The key is a stub-only offset
    * ([[StubDynamoDb.OffsetAttr]]), which the adapter passes back without reading it.
    */
  var queryPageSize: Option[Int] = None

  override def query(r: QueryRequest): QueryResponse =
    queries :+= r
    val t = table(r.tableName())
    val values = r.expressionAttributeValues().asScala
    val p = str(values(":p"))
    val order = if r.scanIndexForward() == false then SortOrder.Descending else SortOrder.Ascending
    val limit = Option(r.limit()).map(_.intValue).getOrElse(1000)
    def read(n: Int) =
      val result = Option(r.indexName()) match
        case Some(idx) => t.queryIndex(idx, p, n, order)
        case None => t.query(p, values.get(":s").map(str), n, order)
      result.fold(e => throw AssertionError(e), identity)
    queryPageSize match
      case None =>
        QueryResponse.builder().items(read(limit).map(DynamoAttrs.sdkItem).asJava).build()
      case Some(size) =>
        val all = read(100000)
        val from =
          if r.hasExclusiveStartKey && !r.exclusiveStartKey().isEmpty then
            r.exclusiveStartKey().get(StubDynamoDb.OffsetAttr).n().toInt
          else 0
        val page = all.slice(from, from + math.min(size, limit))
        val b = QueryResponse.builder().items(page.map(DynamoAttrs.sdkItem).asJava)
        if from + page.size < all.size then
          b.lastEvaluatedKey(
            Map(StubDynamoDb.OffsetAttr -> AttributeValue.fromN((from + page.size).toString)).asJava
          )
        b.build()

object StubDynamoDb:
  /** The attribute of the stub's `LastEvaluatedKey` (an item offset). */
  val OffsetAttr: String = "stub-offset"
