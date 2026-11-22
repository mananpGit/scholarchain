package scholarchain.storage.runtime

import scholarchain.core.config.{AwsConfig, RequestPathConfig}
import scholarchain.core.validation.AwsNames
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{AwsClients, CredentialModules}
import scholarchain.storage.dynamodb.*
import scholarchain.storage.ports.*
import scholarchain.storage.ports.collab.*
import scholarchain.storage.retry.{CallBound, JitterSource, RetryPolicy, Sleeper}
import software.amazon.awssdk.services.dynamodb.DynamoDbClient

import java.util.concurrent.atomic.AtomicBoolean
import scala.util.control.NonFatal

/** Physical table names of the Phase 9 collaboration ports. `researcherDirectory` and
  * `collaborationAggregates` have no configuration key yet (domain-engineer), and none of the
  * three new tables has Terraform yet (infra-engineer, Phase 12), so a caller of this bundle
  * passes them explicitly. `queryAudit` is the optional `storage.dynamodb.tables.query-audit`
  * (Phase 10); a runtime that needs only the audit store uses `RequestPathReads.queryAudit`
  * instead of this bundle. `researcherMetricCache` is the existing
  * `storage.dynamodb.tables.researcher-metric-cache`.
  */
final case class CollaborationTables(
    researcherDirectory: String,
    collaborationAggregates: String,
    queryAudit: String,
    researcherMetricCache: String
):
  def validate: List[String] =
    val named = List(
      "researcherDirectory" -> researcherDirectory,
      "collaborationAggregates" -> collaborationAggregates,
      "queryAudit" -> queryAudit,
      "researcherMetricCache" -> researcherMetricCache
    )
    val shape = named.collect {
      case (n, v) if v == null || !AwsNames.isDynamoDbTable(v) => s"$n: not a valid table name"
    }
    val dup = Option.when(named.map(_._2).distinct.size != named.size)("table names must differ")
    shape ++ dup.toList

/** The DynamoDB-backed collaboration ports for a runtime module. Callers receive ports, never the
  * SDK client; the client is private to this bundle and closed by [[close]]. Building makes no
  * network call.
  *
  * These ports run on the request path, so the runtime bundle uses the request-path client
  * timeouts (`AwsClients.requestPath`) and `RetryPolicy.requestPath`, both from
  * `scholarchain.storage.request-path`. See STORAGE-DESIGN.md section 17.1.
  */
final class CollaborationStoragePorts private[storage] (
    val directory: ResearcherDirectory,
    val communities: CommunityReader,
    val ranking: MetricRanking,
    val audit: QueryAuditStore,
    private[storage] val client: AutoCloseable,
    private[storage] val retry: RetryPolicy
) extends AutoCloseable:
  private val closed = AtomicBoolean(false)
  def isClosed: Boolean = closed.get
  def close(): Unit = if closed.compareAndSet(false, true) then client.close()

object CollaborationStoragePorts:
  /** Production ports: default credential chain, region from `scholarchain.aws.region`. */
  def fromParts(
      aws: AwsConfig,
      tables: CollaborationTables,
      requestPath: RequestPathConfig,
      env: Map[String, String] = sys.env
  ): Either[StorageError, CollaborationStoragePorts] =
    CredentialModules
      .checkSts(env, CredentialModules.classPresent)
      .left
      .map(m => StorageError.Unsupported(m))
      .flatMap(_ => withSettings(AwsClients.Settings.runtime(aws.region), tables, requestPath))

  private[storage] def withSettings(
      settings: AwsClients.Settings,
      tables: CollaborationTables,
      requestPath: RequestPathConfig
  ): Either[StorageError, CollaborationStoragePorts] =
    tables.validate match
      case errors if errors.nonEmpty =>
        Left(StorageError.InvalidRecord("CollaborationTables", errors))
      case _ =>
        try
          Right(
            fromClient(
              AwsClients.dynamoDbRequestPath(settings, requestPath),
              tables,
              RetryPolicy.requestPath(requestPath)
            )
          )
        catch
          case NonFatal(e) =>
            Left(StorageError.ServiceFailure("CollaborationStoragePorts", e.getClass.getSimpleName))

  /** Wires the ports over a given client (tests pass a stub). The bundle owns the client. */
  private[storage] def fromClient(
      client: DynamoDbClient,
      tables: CollaborationTables,
      retry: RetryPolicy
  )(using
      sleeper: Sleeper = Sleeper.real,
      jitter: JitterSource = JitterSource.random()
  ): CollaborationStoragePorts =
    def table(name: String, spec: TableSpec) = DynamoKvTable(client, name, spec, retry)
    val aggregates = table(tables.collaborationAggregates, TableSchemas.CollaborationAggregates)
    val metrics = ResearcherMetricCacheStore(
      table(tables.researcherMetricCache, TableSchemas.ResearcherMetricCache)
    )
    // The directory (Query pages), the ranking (GetItems) and the audit (PutItem plus conflict
    // read) can make more than one SDK request per port call; each port call shares one deadline
    // of `total-budget` (the policy's budget) across all of them (section 17.1). The community
    // read is one GetItem, bounded by the policy's budget.
    val bound = CallBound.of(retry)
    CollaborationStoragePorts(
      KvResearcherDirectory(
        table(tables.researcherDirectory, TableSchemas.ResearcherDirectory),
        bound
      ),
      KvCommunityReader(aggregates),
      KvMetricRanking(aggregates, metrics, bound),
      KvQueryAuditStore(table(tables.queryAudit, TableSchemas.QueryAudit), bound),
      client,
      retry
    )
