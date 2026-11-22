package scholarchain.storage.dynamodb

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.storage.StorageError
import scholarchain.storage.ports.*
import scholarchain.storage.retry.CallBound

/** Typed stores over [[KeyValueTable]]. These are the stable read and write interfaces rag and
  * services consume; they never see DynamoDB types.
  */
private def traverse[A, B](
    xs: Seq[A]
)(f: A => Either[StorageError, B]): Either[StorageError, Seq[B]] =
  xs.foldLeft[Either[StorageError, Vector[B]]](Right(Vector.empty))((acc, x) =>
    acc.flatMap(v => f(x).map(v :+ _))
  )

/** RunLedger: one current entry per run. Run IDs are deterministic, so a re-run has the same ID.
  *
  *   - `begin` creates a `started` entry; or restarts a run whose entry is `failed`; or takes over a
  *     `started` entry whose start is older than the lease (`leaseMillis`, default 6 hours): the
  *     run that wrote it died without finishing (killed process, lost instance). A `started` entry
  *     inside the lease is a live run, and `begin` refuses it. Replaying the same entry is a no-op.
  *   - `finish` moves `started` to `succeeded` or `failed`.
  *   - A `succeeded` run is never restarted.
  *
  * The lease is checked in the condition against `startedKey` (fixed-width epoch milliseconds), so
  * two racing takeovers cannot both win.
  */
final class RunLedgerStore(
    table: KeyValueTable,
    leaseMillis: Long = RunLedgerStore.DefaultLeaseMillis
):
  require(leaseMillis > 0, "leaseMillis must be > 0")

  def begin(e: RunLedgerEntry): Either[StorageError, WriteOutcome] =
    if e.status != RunStatus.Started then
      Left(StorageError.InvalidRecord("RunLedgerEntry", List("begin requires status started")))
    else
      for
        item <- ItemCodecs.runLedger(e)
        cutoff = ItemCodecs.instantKey(
          java.time.Instant.parse(e.startedAt).minusMillis(leaseMillis)
        )
        lease = StaleLease(RunStatus.Started.wire, "startedKey", cutoff)
        out <- table.put(
          item,
          WriteCondition.CreateOrReplaceWhen("status", Set(RunStatus.Failed.wire), Some(lease))
        )
      yield out

  def finish(e: RunLedgerEntry): Either[StorageError, WriteOutcome] =
    if e.status == RunStatus.Started then
      Left(
        StorageError.InvalidRecord("RunLedgerEntry", List("finish requires succeeded or failed"))
      )
    else
      // Only the run that still owns the lease may finish: its `startedKey` must be the stored one.
      // A run taken over after the lease gets LeaseLost and the new owner's entry is untouched.
      val mine = ItemCodecs.instantKey(e.startedAt)
      ItemCodecs
        .runLedger(e)
        .flatMap(
          table.put(
            _,
            WriteCondition
              .Transition("status", Set(RunStatus.Started.wire), Some("startedKey" -> mine))
          )
        )
        .left
        .map {
          case StorageError.Conflict(_, key, reason)
              if reason.startsWith(WriteCondition.LeaseLostReason) =>
            StorageError.LeaseLost(key, reason)
          case other => other
        }

  def get(runId: RunId): Either[StorageError, Option[RunLedgerEntry]] =
    table.get(ItemKey(runId.value, None)).flatMap {
      case None => Right(None)
      case Some(i) => ItemCodecs.runLedger(i).map(Some(_))
    }

  /** The most recent runs of a stage, newest first (`stage-startedKey-index`, descending). */
  def byStage(stage: String, limit: Int): Either[StorageError, Seq[RunLedgerEntry]] =
    table
      .queryIndex(TableSchemas.LedgerByStage, stage, limit, SortOrder.Descending)
      .flatMap(traverse(_)(ItemCodecs.runLedger))

object RunLedgerStore:
  val DefaultLeaseMillis: Long = 6L * 3600 * 1000

/** ArtifactRegistry: create-once per `(artifactName, runId)`, ordered by run start for "latest". */
final class ArtifactRegistryStore(table: KeyValueTable):
  /** `runStartedAt` is the start of the producing run (its ledger `startedAt`). */
  def register(
      a: ArtifactRecord,
      runStartedAt: java.time.Instant
  ): Either[StorageError, WriteOutcome] =
    ItemCodecs.artifact(a, runStartedAt).flatMap(table.put(_, WriteCondition.CreateOnce))

  def get(name: String, runId: RunId): Either[StorageError, Option[ArtifactRecord]] =
    table.get(ItemKey(name, Some(runId.value))).flatMap {
      case None => Right(None)
      case Some(i) => ItemCodecs.artifact(i).map(Some(_))
    }

  /** Versions of an artifact name, newest run first (`artifactName-runStartedKey-index`). */
  def latest(name: String, limit: Int): Either[StorageError, Seq[ArtifactRecord]] =
    table
      .queryIndex(TableSchemas.ArtifactsByName, name, limit, SortOrder.Descending)
      .flatMap(traverse(_)(ItemCodecs.artifact))

  def byRun(runId: RunId, limit: Int): Either[StorageError, Seq[ArtifactRecord]] =
    table
      .queryIndex(TableSchemas.ArtifactsByRun, runId.value, limit)
      .flatMap(traverse(_)(ItemCodecs.artifact))

/** EvidenceBundle and SUPPORTED_BY claim support. Bundles are content-addressed and create-once.
  * A claim's support is written only if the bundle exists and every evidence ID the claim cites
  * is an item of that bundle.
  */
final class EvidenceBundleStore(table: KeyValueTable, overflow: Option[BundleOverflow] = None):
  /** Writes the bundle. A bundle whose item would exceed [[EvidenceBundleStore.OverflowBytes]] is
    * written to S3 (immutable, content-addressed key) and the item holds `payloadUri` and
    * `payloadSha256`. Without an overflow store such a bundle is refused with `TooLarge`.
    */
  def putBundle(b: EvidenceBundle): Either[StorageError, WriteOutcome] =
    ItemCodecs.bundle(b).flatMap { inline =>
      if inline.sizeBound <= EvidenceBundleStore.OverflowBytes then
        table.put(inline, WriteCondition.CreateOnce)
      else
        overflow match
          case None =>
            Left(
              StorageError.TooLarge(
                "EvidenceBundle",
                b.bundleId.value,
                inline.sizeBound,
                EvidenceBundleStore.OverflowBytes
              )
            )
          case Some(o) =>
            for
              json <- ItemCodecs.encodeBundleJson(b)
              key = s"${o.prefix}/${b.bundleId.value.stripPrefix("bnd:")}.json"
              _ <- o.objects.putImmutable(
                key,
                json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "application/json"
              )
              out <- table.put(
                ItemCodecs.bundleOverflow(b, o.objects.uriOf(key), json),
                WriteCondition.CreateOnce
              )
            yield out
    }

  def getBundle(id: BundleId): Either[StorageError, Option[EvidenceBundle]] =
    table.get(ItemKey(id.value, Some(ItemCodecs.BundleRecordKey))).flatMap {
      case None => Right(None)
      case Some(i) =>
        i.string(ItemCodecs.PayloadUri) match
          case None => ItemCodecs.bundle(i).map(Some(_))
          case Some(uri) =>
            for
              o <- overflow.toRight(
                StorageError.Unsupported(s"${id.value} is in S3 overflow; no overflow store wired")
              )
              key <- o.objects.keyOf(uri).toRight(StorageError.NotFound("s3", uri))
              bytes <- o.objects.get(key).flatMap(_.toRight(StorageError.NotFound("s3", uri)))
              b <- ItemCodecs.bundleFromOverflow(
                i,
                new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
              )
            yield Some(b)
    }

  def putClaimSupport(bundleId: BundleId, claim: AnswerClaim): Either[StorageError, WriteOutcome] =
    getBundle(bundleId).flatMap {
      case None => Left(StorageError.NotFound("EvidenceBundle", bundleId.value))
      case Some(b) =>
        val inBundle = b.items.map(_.evidenceId.value).toSet
        val dangling = claim.evidenceIds.map(_.value).filterNot(inBundle)
        if dangling.nonEmpty then
          Left(
            StorageError.InvalidRecord(
              "AnswerClaim",
              List(
                s"SUPPORTED_BY cites evidence not in ${bundleId.value}: ${dangling.sorted.mkString(", ")}"
              )
            )
          )
        else
          ItemCodecs.claimSupport(bundleId, claim).flatMap(table.put(_, WriteCondition.CreateOnce))
    }

  def claims(bundleId: BundleId, limit: Int): Either[StorageError, Seq[AnswerClaim]] =
    table.query(bundleId.value, Some("CLAIM#"), limit).flatMap(traverse(_)(ItemCodecs.claimSupport))

/** QuerySession: create-once turns with a TTL of `ttlSeconds` after `createdAt`. */
object EvidenceBundleStore:
  /** Above this item size (bytes, conservative bound) a bundle goes to the S3 overflow. Leaves
    * headroom under the 400 KB DynamoDB item limit.
    */
  val OverflowBytes: Long = 350L * 1024

/** Where oversized evidence bundles go: an immutable object per bundle under `prefix` (for
  * example `curated/evidence-bundles`), named by the bundle ID.
  */
final case class BundleOverflow(objects: ObjectStore, prefix: String)

final class QuerySessionStore(table: KeyValueTable, ttlSeconds: Long):
  require(ttlSeconds > 0, "ttlSeconds must be > 0")

  def appendTurn(t: QuerySessionTurn): Either[StorageError, WriteOutcome] =
    ItemCodecs.querySessionTurn(t, ttlSeconds).flatMap(table.put(_, WriteCondition.CreateOnce))

  def turns(sessionId: String, limit: Int): Either[StorageError, Seq[QuerySessionTurn]] =
    table.query(sessionId, Some("TURN#"), limit).flatMap(traverse(_)(ItemCodecs.querySessionTurn))

object QuerySessionStore:
  /** Default session TTL: 7 days. */
  val DefaultTtlSeconds: Long = 7L * 24 * 3600

/** EntityLinkCache: RESOLVES_TO links. Single writes are versioned; bulk loads use `putAll`
  * (BatchWriteItem, unconditional), which is idempotent because each item is a pure function of its
  * export row and data version.
  *
  * With a `bound` (the request-path build `RequestPathReads.entityLinks` passes
  * `CallBound.of(RetryPolicy.requestPath(rp))`, so `B = total-budget`), every call finishes or
  * fails within `B` from its start (STORAGE-DESIGN.md section 17.1): `byResearcher` pages one GSI
  * Query under one deadline, with at most `DynamoKvTable.RequestPathMaxQueryPages` pages; `put`
  * runs its PutItem and the read that explains a refused condition under one deadline; `get` is
  * one GetItem; and `putAll` (a loader operation of many BatchWriteItem calls) is refused with
  * [[EntityLinkCacheStore.PutAllRefused]]. Without a bound (loaders, tests) nothing changes.
  */
final class EntityLinkCacheStore(table: KeyValueTable, bound: Option[CallBound] = None):
  def put(l: EntityLink): Either[StorageError, WriteOutcome] =
    ItemCodecs.entityLink(l).flatMap { i =>
      val c = WriteCondition.Versioned(l.dataVersion)
      bound.fold(table.put(i, c))(b => table.put(i, c, b.start()))
    }

  /** Identical duplicates collapse to one; two different links for one mention are refused. */
  def putAll(ls: Seq[EntityLink]): Either[StorageError, BatchWriteResult] =
    if bound.isDefined then Left(StorageError.Unsupported(EntityLinkCacheStore.PutAllRefused))
    else
      traverse(ls)(ItemCodecs.entityLink)
        .flatMap(KeyValueTable.dedupeByKey(table.spec, _))
        .flatMap(table.batchPut)

  def get(m: MentionId): Either[StorageError, Option[EntityLink]] =
    table.get(ItemKey(m.value, None)).flatMap {
      case None => Right(None)
      case Some(i) => ItemCodecs.entityLink(i).map(Some(_))
    }

  def byResearcher(r: ResearcherId, limit: Int): Either[StorageError, Seq[EntityLink]] =
    val index = TableSchemas.LinksByResearcher
    bound
      .fold(table.queryIndex(index, r.value, limit))(b =>
        table.queryIndex(index, r.value, limit, SortOrder.Ascending, b.start())
      )
      .flatMap(traverse(_)(ItemCodecs.entityLink))

object EntityLinkCacheStore:
  /** The fixed reason of `putAll` on a request-path (bounded) store. */
  val PutAllRefused: String =
    "EntityLinkCache putAll is a loader operation; not available on a request-path store"

/** ResearcherMetricCache: versioned upserts per `(researcherId, window)`.
  *
  * With a `bound` (the request-path build `RequestPathReads.metricCache`, as for
  * [[EntityLinkCacheStore]]), `put` (PutItem plus the conflict read) and `allWindows` (one Query,
  * at most `DynamoKvTable.RequestPathMaxQueryPages` pages) each share one deadline of `B` from
  * their start; `get` is one GetItem. Without a bound nothing changes.
  */
final class ResearcherMetricCacheStore(table: KeyValueTable, bound: Option[CallBound] = None):
  def put(m: ResearcherMetricItem): Either[StorageError, WriteOutcome] =
    ItemCodecs.researcherMetric(m).flatMap { i =>
      val c = WriteCondition.Versioned(m.dataVersion)
      bound.fold(table.put(i, c))(b => table.put(i, c, b.start()))
    }

  def get(r: ResearcherId, w: TimeWindow): Either[StorageError, Option[ResearcherMetricItem]] =
    decoded(table.get(key(r, w)))

  /** [[get]] as one sub-call of a port call bounded by `deadline` ([[KeyValueTable.get]]). */
  def get(
      r: ResearcherId,
      w: TimeWindow,
      deadline: scholarchain.storage.retry.CallDeadline
  ): Either[StorageError, Option[ResearcherMetricItem]] =
    decoded(table.get(key(r, w), deadline))

  private def key(r: ResearcherId, w: TimeWindow) = ItemKey(r.value, Some(ItemCodecs.windowKey(w)))

  private def decoded(read: Either[StorageError, Option[Item]]) = read.flatMap {
    case None => Right(None)
    case Some(i) => ItemCodecs.researcherMetric(i).map(Some(_))
  }

  def allWindows(r: ResearcherId): Either[StorageError, Seq[ResearcherMetricItem]] =
    bound
      .fold(table.query(r.value, Some("W#"), 100))(b =>
        table.query(r.value, Some("W#"), 100, SortOrder.Ascending, b.start())
      )
      .flatMap(traverse(_)(ItemCodecs.researcherMetric))

/** The six stores over six tables. */
final case class Stores(
    runLedger: RunLedgerStore,
    artifacts: ArtifactRegistryStore,
    evidence: EvidenceBundleStore,
    sessions: QuerySessionStore,
    entityLinks: EntityLinkCacheStore,
    researcherMetrics: ResearcherMetricCacheStore
)

object Stores:
  /** Builds the stores from one table per spec (DynamoDB adapters or in-memory fakes). */
  def from(
      tableFor: TableSpec => KeyValueTable,
      sessionTtlSeconds: Long = QuerySessionStore.DefaultTtlSeconds,
      bundleOverflow: Option[BundleOverflow] = None,
      ledgerLeaseMillis: Long = RunLedgerStore.DefaultLeaseMillis
  ): Stores =
    Stores(
      RunLedgerStore(tableFor(TableSchemas.RunLedger), ledgerLeaseMillis),
      ArtifactRegistryStore(tableFor(TableSchemas.ArtifactRegistry)),
      EvidenceBundleStore(tableFor(TableSchemas.EvidenceBundle), bundleOverflow),
      QuerySessionStore(tableFor(TableSchemas.QuerySession), sessionTtlSeconds),
      EntityLinkCacheStore(tableFor(TableSchemas.EntityLinkCache)),
      ResearcherMetricCacheStore(tableFor(TableSchemas.ResearcherMetricCache))
    )
