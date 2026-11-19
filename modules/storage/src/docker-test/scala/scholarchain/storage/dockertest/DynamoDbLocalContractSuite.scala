package scholarchain.storage.dockertest

import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import scholarchain.storage.aws.AwsClients
import scholarchain.storage.dynamodb.DynamoKvTable
import scholarchain.storage.ports.{KeyValueTable, TableSpec}
import scholarchain.storage.retry.{JitterSource, RetryPolicy, Sleeper}
import scholarchain.storage.testkit.KeyValueContract
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.*

import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

final class DynamoDbLocalContainer(image: DockerImageName)
    extends GenericContainer[DynamoDbLocalContainer](image)

/** The conditional-write contract ([[KeyValueContract]]) against DynamoDB Local in a container, so
  * the rendered ConditionExpressions, ReturnValues handling, queries, GSIs and BatchWriteItem are
  * checked against a real DynamoDB engine. Tables are created here only inside the throwaway
  * container (never in AWS, where Terraform owns them), one fresh set per test.
  */
class DynamoDbLocalContractSuite extends KeyValueContract with DynamoDbLocalGuards:
  given Sleeper = Sleeper.real
  given JitterSource = JitterSource.random()

  private var container: Option[DynamoDbLocalContainer] = None
  private var client: Option[DynamoDbClient] = None
  private val counter = AtomicInteger(0)

  private def connect(image: String): DynamoDbClient = synchronized {
    client.getOrElse {
      val c = DynamoDbLocalContainer(DockerImageName.parse(image))
        .withExposedPorts(Integer.valueOf(8000))
        .withCommand("-jar", "DynamoDBLocal.jar", "-inMemory", "-sharedDb")
      c.start()
      container = Some(c)
      val settings = AwsClients.Settings(
        "us-east-2",
        StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")),
        endpointOverride = Some(URI.create(s"http://${c.getHost}:${c.getMappedPort(8000)}"))
      )
      val ddb = AwsClients.dynamoDb(settings)
      client = Some(ddb)
      ddb
    }
  }

  override def afterAll(): Unit =
    client.foreach(_.close())
    container.foreach(_.stop())

  private def attr(n: String) =
    AttributeDefinition.builder().attributeName(n).attributeType(ScalarAttributeType.S).build()
  private def key(n: String, t: KeyType) =
    KeySchemaElement.builder().attributeName(n).keyType(t).build()

  def table(spec: TableSpec): KeyValueTable =
    val image = assumeDynamoDbLocal()
    val ddb = connect(image)
    val name = s"${spec.logicalName}-${counter.incrementAndGet()}"
    val keys = Seq(key(spec.partitionKey, KeyType.HASH)) ++ spec.sortKey.map(key(_, KeyType.RANGE))
    val attrNames = (Seq(spec.partitionKey) ++ spec.sortKey ++ spec.globalIndexes.flatMap(g =>
      g.partitionKey +: g.sortKey.toSeq
    )).distinct
    val b = CreateTableRequest
      .builder()
      .tableName(name)
      .billingMode(BillingMode.PAY_PER_REQUEST)
      .keySchema(keys.asJava)
      .attributeDefinitions(attrNames.map(attr).asJava)
    if spec.globalIndexes.nonEmpty then
      b.globalSecondaryIndexes(spec.globalIndexes.map { g =>
        GlobalSecondaryIndex
          .builder()
          .indexName(g.name)
          .keySchema(
            (Seq(key(g.partitionKey, KeyType.HASH)) ++ g.sortKey.map(key(_, KeyType.RANGE))).asJava
          )
          .projection(Projection.builder().projectionType(ProjectionType.ALL).build())
          .build()
      }.asJava)
    ddb.createTable(b.build())
    DynamoKvTable(ddb, name, spec, RetryPolicy.Default)
