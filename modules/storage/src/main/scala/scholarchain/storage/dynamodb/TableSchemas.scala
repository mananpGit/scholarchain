package scholarchain.storage.dynamodb

import scholarchain.core.config.DynamoDbTables
import scholarchain.storage.ports.{GlobalIndex, TableSpec}

/** Key design of the six DynamoDB tables. Access patterns come first; each key and index exists
  * because an access pattern needs it. Full rationale: STORAGE-DESIGN.md, "DynamoDB".
  *
  * All key attributes are strings (`S`). Every item also carries `contentSha256` (SHA-256 of its
  * business attributes) for idempotent conditional writes, and loader-written items carry
  * `dataVersion` (`N`).
  */
object TableSchemas:
  val LedgerByStage = "stage-startedKey-index"
  val LinksByResearcher = "researcherId-index"
  val ArtifactsByRun = "runId-index"
  val ArtifactsByName = "artifactName-runStartedKey-index"

  /** RunLedger. Patterns: (1) current state of a run by run ID; (2) most recent runs of a stage,
    * newest first. PK `runId`. GSI `stage-startedKey-index` (PK `stage`, SK `startedKey`, the
    * 13-digit epoch milliseconds of `startedAt`, queried descending). `startedKey` also carries the
    * stale-start lease (see `RunLedgerStore`). No TTL: the ledger is the audit trail of runs.
    */
  val RunLedger: TableSpec = TableSpec(
    "RunLedger",
    "runId",
    None,
    Seq(GlobalIndex(LedgerByStage, "stage", Some("startedKey"))),
    None
  )

  /** EntityLinkCache (RESOLVES_TO lineage). Patterns: (1) researcher of a mention by mention ID;
    * (2) mentions of a researcher. PK `mentionId`. GSI `researcherId-index` (PK `researcherId`, SK
    * `mentionId`). No TTL: the cache is rebuildable from S3, but an expired link would make a
    * runtime lookup fail until the next reload, so the data is not disposable.
    */
  val EntityLinkCache: TableSpec = TableSpec(
    "EntityLinkCache",
    "mentionId",
    None,
    Seq(GlobalIndex(LinksByResearcher, "researcherId", Some("mentionId"))),
    None
  )

  /** QuerySession. Patterns: (1) all turns of a session in order; (2) one turn. PK `sessionId`, SK
    * `turnKey` (`TURN#<6-digit turn>`). TTL attribute `expiresAt` (epoch seconds): session state is
    * conversational scratch, disposable by design, and nothing else references it.
    */
  val QuerySession: TableSpec =
    TableSpec("QuerySession", "sessionId", Some("turnKey"), Nil, Some("expiresAt"))

  /** EvidenceBundle (also holds SUPPORTED_BY claim support). Patterns: (1) a bundle by bundle ID;
    * (2) the claims a bundle supports, with their evidence IDs. PK `bundleId`, SK `recordKey`
    * (`BUNDLE` for the bundle, `CLAIM#<clm:...>` for one claim's support). No TTL: answers cite
    * bundles, and a cited bundle must stay resolvable.
    */
  val EvidenceBundle: TableSpec =
    TableSpec("EvidenceBundle", "bundleId", Some("recordKey"), Nil, None)

  /** ArtifactRegistry. Patterns: (1) one artifact of one run; (2) the latest runs of an artifact
    * name, newest first; (3) all artifacts of a run. PK `artifactName`, SK `runId` (a hash, so it
    * gives no time order). GSI `artifactName-runStartedKey-index` (PK `artifactName`, SK
    * `runStartedKey`, 13-digit epoch milliseconds of the producing run's start, queried
    * descending). GSI `runId-index` (PK `runId`, SK `artifactName`). No TTL.
    */
  val ArtifactRegistry: TableSpec = TableSpec(
    "ArtifactRegistry",
    "artifactName",
    Some("runId"),
    Seq(
      GlobalIndex(ArtifactsByRun, "runId", Some("artifactName")),
      GlobalIndex(ArtifactsByName, "artifactName", Some("runStartedKey"))
    ),
    None
  )

  /** ResearcherMetricCache (human-approved). Patterns: (1) metrics of a researcher in one window;
    * (2) metrics of a researcher in every window. PK `researcherId`, SK `windowKey`
    * (`W#<start>-<end>`). No TTL: reloaded idempotently from the export.
    */
  val ResearcherMetricCache: TableSpec =
    TableSpec("ResearcherMetricCache", "researcherId", Some("windowKey"), Nil, None)

  val AuditByDay = "auditDay-createdAt-index"
  val DirectoryByName = "normalizedName-researcherId-index"
  val DirectoryBySurname = "surname-researcherId-index"

  /** QueryAudit (Phase 9, spec only: Terraform lands in Phase 12). Patterns: (1) one request's
    * audit by request ID; (2) the audits of one UTC day in creation order. PK `requestId`. GSI
    * `auditDay-createdAt-index` (PK `auditDay`, `YYYY-MM-DD`; SK `createdAt`). TTL `expiresAt`
    * (epoch seconds). Writes are create-once.
    */
  val QueryAudit: TableSpec = TableSpec(
    "QueryAudit",
    "requestId",
    None,
    Seq(GlobalIndex(AuditByDay, "auditDay", Some("createdAt"))),
    Some("expiresAt")
  )

  /** ResearcherDirectory (Phase 9, **proposed**, spec only: no Terraform and no config key yet).
    * Patterns: (1) researchers whose normalised display name equals a name; (2) researchers whose
    * normalised display name ends with a surname token; both bounded, in researcher ID order. PK
    * `researcherId`. GSI `normalizedName-researcherId-index` (PK `normalizedName`, SK
    * `researcherId`); GSI `surname-researcherId-index` (PK `surname`, SK `researcherId`). No TTL:
    * reloaded idempotently (versioned) from the Phase 6 `researcher` and `institution` tables.
    * No existing store holds a name index: Neptune holds `displayName` only for the bounded
    * subset and cannot match core's normalised form, and DynamoDB has no researcher name item.
    */
  val ResearcherDirectory: TableSpec = TableSpec(
    "ResearcherDirectory",
    "researcherId",
    None,
    Seq(
      GlobalIndex(DirectoryByName, "normalizedName", Some("researcherId")),
      GlobalIndex(DirectoryBySurname, "surname", Some("researcherId"))
    ),
    None
  )

  /** CollaborationAggregates (Phase 9, **proposed**, spec only: no Terraform and no config key
    * yet). Windowed aggregates read by exact key. Patterns: (1) one community in one window,
    * `aggregateKey = COMMUNITY#<communityId>`; (2) one precomputed metric ranking in one window,
    * `aggregateKey = RANK#<field>` (field from the ranking allowlist only). PK `aggregateKey`, SK
    * `windowKey` (`W#<start>-<end>`). No GSI, no TTL: reloaded idempotently (versioned) from the
    * Phase 6 `community` and `cross_community_edge` tables and the metric cache input.
    */
  val CollaborationAggregates: TableSpec =
    TableSpec("CollaborationAggregates", "aggregateKey", Some("windowKey"), Nil, None)

  /** Specs that have no physical table and no configuration key yet (see the Phase 9 report).
    * They are not in [[all]], and [[tableName]] does not resolve them.
    */
  val proposed: Seq[TableSpec] = Seq(QueryAudit, ResearcherDirectory, CollaborationAggregates)

  val all: Seq[TableSpec] =
    Seq(
      RunLedger,
      EntityLinkCache,
      QuerySession,
      EvidenceBundle,
      ArtifactRegistry,
      ResearcherMetricCache
    )

  /** The physical table name of each spec, from configuration (Terraform creates the tables). */
  def tableName(tables: DynamoDbTables, spec: TableSpec): String = spec.logicalName match
    case "RunLedger" => tables.runLedger
    case "EntityLinkCache" => tables.entityLinkCache
    case "QuerySession" => tables.querySession
    case "EvidenceBundle" => tables.evidenceBundle
    case "ArtifactRegistry" => tables.artifactRegistry
    case "ResearcherMetricCache" => tables.researcherMetricCache
    case other => throw IllegalArgumentException(s"unknown table spec $other")
