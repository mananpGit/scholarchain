package scholarchain.storage.dynamodb

import scholarchain.core.ids.{InstitutionId, ResearcherId, RunId}
import scholarchain.core.model.TimeWindow
import scholarchain.storage.StorageError
import scholarchain.storage.ports.*
import scholarchain.storage.ports.collab.*
import scholarchain.storage.retry.CallBound

/** [[KeyValueTable]]-backed adapters of the Phase 9 collaboration ports. Over a `DynamoKvTable`
  * they are the DynamoDB adapters; over an `InMemoryKvTable` they run the same codecs and
  * condition semantics locally. Every read is a bounded key lookup or a bounded index query; no
  * caller text becomes query text.
  */
private def traverseAll[A, B](
    xs: Seq[A]
)(f: A => Either[StorageError, B]): Either[StorageError, Seq[B]] =
  xs.foldLeft[Either[StorageError, Vector[B]]](Right(Vector.empty))((acc, x) =>
    acc.flatMap(v => f(x).map(v :+ _))
  )

private def requireSpec(table: KeyValueTable, spec: TableSpec): Unit =
  require(
    table.spec == spec,
    s"table spec ${table.spec.logicalName} is not ${spec.logicalName}"
  )

/** Item codecs of the collaboration records (typed attributes, content hash, `dataVersion`). */
object CollaborationCodecs:
  import AttrValue.*

  val CommunityPrefix = "COMMUNITY#"
  val RankPrefix = "RANK#"

  private def invalid(t: String, reasons: String*) = StorageError.InvalidRecord(t, reasons.toList)

  private def parsed[A](
      t: String,
      field: String,
      s: Option[String],
      p: String => Either[scholarchain.core.CoreError, A]
  ): Either[StorageError, A] =
    s.toRight(invalid(t, s"$field missing"))
      .flatMap(v => p(v).left.map(e => invalid(t, s"$field: $e")))

  private def parsedAll[A](
      t: String,
      field: String,
      xs: Seq[String],
      p: String => Either[scholarchain.core.CoreError, A]
  ): Either[StorageError, Seq[A]] =
    traverseAll(xs)(x => p(x).left.map(e => invalid(t, s"$field: $e")))

  private def versionOk(t: String, v: Long) =
    if v < 0 then Left(invalid(t, "dataVersion must be >= 0")) else Right(v)

  // ---- directory ---------------------------------------------------------------------------

  def directoryEntry(e: DirectoryEntry, dataVersion: Long): Either[StorageError, Item] =
    val t = "DirectoryEntry"
    for
      _ <- versionOk(t, dataVersion)
      _ <- e.validate match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
    yield Item.withHash(
      Map(
        "researcherId" -> S(e.researcherId.value),
        "normalizedName" -> S(e.normalizedName),
        "surname" -> S(e.surname),
        "displayName" -> S(e.displayName),
        "orcid" -> e.orcid.fold[AttrValue](Null)(S(_)),
        "anchorSource" -> S(e.anchorSource),
        "anchorKey" -> S(e.anchorKey),
        "institutionIds" -> strings(e.institutionIds.map(_.value)),
        "institutionNames" -> strings(e.institutionNames),
        "mentionCount" -> num(e.mentionCount),
        "workCount" -> num(e.workCount),
        "sourceRunId" -> S(e.sourceRunId.value),
        Item.VersionAttr -> num(dataVersion)
      )
    )

  def directoryEntry(item: Item): Either[StorageError, DirectoryEntry] =
    val t = "DirectoryEntry"
    def str(n: String) = item.string(n).toRight(invalid(t, s"$n missing"))
    def lng(n: String) = item.long(n).toRight(invalid(t, s"$n missing"))
    def strs(n: String) = item.strings(n).toRight(invalid(t, s"$n missing"))
    for
      r <- parsed(t, "researcherId", item.string("researcherId"), ResearcherId.parse)
      name <- str("displayName")
      anchorSource <- str("anchorSource")
      anchorKey <- str("anchorKey")
      instIds <- strs("institutionIds").flatMap(
        parsedAll(t, "institutionIds", _, InstitutionId.parse)
      )
      instNames <- strs("institutionNames")
      mentions <- lng("mentionCount")
      works <- lng("workCount")
      run <- parsed(t, "sourceRunId", item.string("sourceRunId"), RunId.parse)
      e = DirectoryEntry(
        r,
        name,
        item.string("orcid"),
        anchorSource,
        anchorKey,
        instIds,
        instNames,
        mentions,
        works,
        run
      )
      _ <- e.validate match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
      // The index keys must be the ones this record would be written with.
      _ <- Either.cond(
        item.string("normalizedName").contains(e.normalizedName) &&
          item.string("surname").contains(e.surname),
        (),
        invalid(t, "index keys do not match core's normalised displayName")
      )
    yield e

  // ---- community ---------------------------------------------------------------------------

  def communityKey(communityId: String): String = CommunityPrefix + communityId

  def community(c: CommunityRecord, dataVersion: Long): Either[StorageError, Item] =
    val t = "CommunityRecord"
    val r = c.canonical
    for
      _ <- versionOk(t, dataVersion)
      _ <- r.validate match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
    yield Item.withHash(
      Map(
        "aggregateKey" -> S(communityKey(r.communityId)),
        "windowKey" -> S(ItemCodecs.windowKey(r.window)),
        "kind" -> S("community"),
        "communityId" -> S(r.communityId),
        "windowStart" -> num(r.window.startYear),
        "windowEnd" -> num(r.window.endYear),
        "algorithm" -> S(r.algorithm),
        "size" -> num(r.size),
        "componentId" -> r.componentId.fold[AttrValue](Null)(S(_)),
        "internalEdgeCount" -> r.internalEdgeCount.fold[AttrValue](Null)(num(_)),
        "crossCommunityEdgeCount" -> r.crossCommunityEdgeCount.fold[AttrValue](Null)(num(_)),
        "neighbours" -> L(
          r.neighbours.map(n =>
            M(Map("communityId" -> S(n.communityId), "crossEdgeCount" -> num(n.crossEdgeCount)))
          )
        ),
        "sourceRunId" -> S(r.sourceRunId.value),
        Item.VersionAttr -> num(dataVersion)
      )
    )

  def community(item: Item): Either[StorageError, CommunityRecord] =
    val t = "CommunityRecord"
    def str(n: String) = item.string(n).toRight(invalid(t, s"$n missing"))
    def lng(n: String) = item.long(n).toRight(invalid(t, s"$n missing"))
    val neighbours = item.attrs.get("neighbours") match
      case Some(L(vs)) =>
        traverseAll(vs) {
          case M(m) =>
            (m.get("communityId"), m.get("crossEdgeCount")) match
              case (Some(S(id)), Some(N(n))) if n.toLongOption.isDefined =>
                Right(NeighbourCommunity(id, n.toLong))
              case _ => Left(invalid(t, "malformed neighbour"))
          case _ => Left(invalid(t, "malformed neighbour"))
        }
      case _ => Left(invalid(t, "neighbours missing"))
    for
      id <- str("communityId")
      ws <- lng("windowStart")
      we <- lng("windowEnd")
      alg <- str("algorithm")
      size <- lng("size")
      ns <- neighbours
      run <- parsed(t, "sourceRunId", item.string("sourceRunId"), RunId.parse)
      c = CommunityRecord(
        id,
        TimeWindow(ws.toInt, we.toInt),
        alg,
        size,
        item.string("componentId"),
        item.long("internalEdgeCount"),
        item.long("crossCommunityEdgeCount"),
        ns,
        run
      )
      _ <- c.validate match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
    yield c

  // ---- metric ranking ----------------------------------------------------------------------

  def rankKey(field: String): String = RankPrefix + field

  def ranking(r: MetricRankingRecord, dataVersion: Long): Either[StorageError, Item] =
    val t = "MetricRankingRecord"
    val numberErrors =
      r.entries.flatMap((id, v) => AttrValue.checkDouble(v).left.toSeq.map(e => s"${id.value}: $e"))
    for
      _ <- versionOk(t, dataVersion)
      _ <- r.validate ++ numberErrors match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
    yield Item.withHash(
      Map(
        "aggregateKey" -> S(rankKey(r.field)),
        "windowKey" -> S(ItemCodecs.windowKey(r.window)),
        "kind" -> S("ranking"),
        "field" -> S(r.field),
        "windowStart" -> num(r.window.startYear),
        "windowEnd" -> num(r.window.endYear),
        "researcherIds" -> strings(r.entries.map(_._1.value)),
        "values" -> L(r.entries.map((_, v) => num(v))),
        "sourceRunId" -> S(r.sourceRunId.value),
        Item.VersionAttr -> num(dataVersion)
      )
    )

  def ranking(item: Item): Either[StorageError, MetricRankingRecord] =
    val t = "MetricRankingRecord"
    def str(n: String) = item.string(n).toRight(invalid(t, s"$n missing"))
    def lng(n: String) = item.long(n).toRight(invalid(t, s"$n missing"))
    val values = item.attrs.get("values") match
      case Some(L(vs)) =>
        traverseAll(vs) {
          case N(n) => n.toDoubleOption.toRight(invalid(t, "malformed value"))
          case _ => Left(invalid(t, "malformed value"))
        }
      case _ => Left(invalid(t, "values missing"))
    for
      field <- str("field")
      ws <- lng("windowStart")
      we <- lng("windowEnd")
      ids <- item
        .strings("researcherIds")
        .toRight(invalid(t, "researcherIds missing"))
        .flatMap(parsedAll(t, "researcherIds", _, ResearcherId.parse))
      vs <- values
      _ <- Either.cond(ids.size == vs.size, (), invalid(t, "researcherIds and values differ"))
      run <- parsed(t, "sourceRunId", item.string("sourceRunId"), RunId.parse)
      r = MetricRankingRecord(field, TimeWindow(ws.toInt, we.toInt), ids.zip(vs), run)
      _ <- r.validate match
        case Nil => Right(())
        case errors => Left(invalid(t, errors*))
    yield r

/** A precomputed ranking of one window by one allowlisted field: researcher IDs and values, best
  * first ([[MetricRanking.Order]]), at most [[MetricRankingRecord.MaxDepth]] entries.
  */
final case class MetricRankingRecord(
    field: String,
    window: TimeWindow,
    entries: Seq[(ResearcherId, Double)],
    sourceRunId: RunId
):
  def validate: List[String] =
    List(
      Option.when(!MetricRanking.Fields.contains(field))("field is not a rankable metric"),
      Option.when(entries.size > MetricRankingRecord.MaxDepth)(
        s"at most ${MetricRankingRecord.MaxDepth} entries"
      ),
      Option.when(entries.map(_._1).distinct.size != entries.size)("duplicate researcher"),
      Option.when(entries != entries.sorted(using MetricRanking.Order))(
        "entries are not in ranking order"
      )
    ).flatten ++ TimeWindow.check(window).map(_.toString)

object MetricRankingRecord:
  /** Entries kept per ranking; at least [[MetricRanking.MaxLimit]]. About 9 KB per item. */
  val MaxDepth: Int = 100

  /** The ranking of `items` in `window` by `field` (pure; the loader's builder). */
  def build(
      field: String,
      window: TimeWindow,
      items: Seq[ResearcherMetricItem],
      sourceRunId: RunId,
      depth: Int = MaxDepth
  ): Either[StorageError, MetricRankingRecord] =
    if depth < MetricRanking.MaxLimit || depth > MaxDepth then
      Left(StorageError.Unsupported(s"depth must be in [${MetricRanking.MaxLimit}, $MaxDepth]"))
    else
      MetricRanking
        .check(field, window, 1)
        .map(f =>
          MetricRankingRecord(
            field,
            window,
            MetricRanking.rank(items, window, f, depth),
            sourceRunId
          )
        )

/** [[ResearcherDirectory]] over the `ResearcherDirectory` table (proposed; see
  * [[TableSchemas.ResearcherDirectory]]). Reads query one GSI partition, bounded by `limit`, in
  * researcher ID order. GSI reads are eventually consistent: an entry written moments ago may not
  * be visible yet.
  *
  * With a `bound` (as for [[KvMetricRanking]]; the request-path build passes it), one call to
  * [[exact]] or [[bySurname]] finishes or fails within `B` from its start: every Query page shares
  * one deadline, no page starts after it, each page's request is given at most the time left, and
  * a call that would need more than `DynamoKvTable.RequestPathMaxQueryPages` pages is refused with
  * `CallDeadline.capExceeded` rather than truncated. Without a bound each page keeps its own
  * policy, as before.
  */
final class KvResearcherDirectory(table: KeyValueTable, bound: Option[CallBound] = None)
    extends ResearcherDirectory:
  requireSpec(table, TableSchemas.ResearcherDirectory)

  /** Versioned upsert of one entry (the loader's write path). */
  def put(e: DirectoryEntry, dataVersion: Long): Either[StorageError, WriteOutcome] =
    CollaborationCodecs
      .directoryEntry(e, dataVersion)
      .flatMap(table.put(_, WriteCondition.Versioned(dataVersion)))

  private def lookup(index: String, key: Option[String], limit: Int) =
    ResearcherDirectory.checkLimit(limit).flatMap { l =>
      key match
        case None => Right(Nil)
        case Some(k) =>
          bound
            .fold(table.queryIndex(index, k, l))(b =>
              table.queryIndex(index, k, l, SortOrder.Ascending, b.start())
            )
            .flatMap(traverseAll(_)(CollaborationCodecs.directoryEntry))
    }

  def exact(normalizedName: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
    lookup(TableSchemas.DirectoryByName, ResearcherDirectory.exactKey(normalizedName), limit)

  def bySurname(surname: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
    lookup(TableSchemas.DirectoryBySurname, ResearcherDirectory.surnameKey(surname), limit)

/** [[CommunityReader]] over the `CollaborationAggregates` table (proposed): one strongly
  * consistent GetItem on `(COMMUNITY#<id>, W#<start>-<end>)`.
  */
final class KvCommunityReader(table: KeyValueTable) extends CommunityReader:
  requireSpec(table, TableSchemas.CollaborationAggregates)

  /** Versioned upsert of one community (the loader's write path). */
  def put(c: CommunityRecord, dataVersion: Long): Either[StorageError, WriteOutcome] =
    CollaborationCodecs
      .community(c, dataVersion)
      .flatMap(table.put(_, WriteCondition.Versioned(dataVersion)))

  def community(id: String, window: TimeWindow): Either[StorageError, Option[CommunityRecord]] =
    CommunityReader.checkQuery(id, window).flatMap {
      case None => Right(None)
      case Some(i) =>
        table
          .get(ItemKey(CollaborationCodecs.communityKey(i), Some(ItemCodecs.windowKey(window))))
          .flatMap {
            case None => Right(None)
            case Some(item) =>
              CollaborationCodecs.community(item).flatMap { c =>
                if c.communityId == i && c.window == window then Right(Some(c))
                else
                  Left(
                    StorageError.InvalidRecord(
                      "CommunityRecord",
                      List("stored record does not match its key")
                    )
                  )
              }
          }
    }

/** [[MetricRanking]] over a precomputed ranking item in `CollaborationAggregates` (proposed) and
  * the existing `ResearcherMetricCache`: one GetItem for the ranking, then one GetItem per
  * returned researcher (at most `limit`, so at most 51 reads). The ranking key is built from the
  * allowlisted field name only. A ranked researcher missing from the cache is `NotFound`; a cache
  * value that differs from the ranking's is a `Conflict` (the ranking is stale and must be
  * reloaded), so a stale ranking is never returned as current.
  *
  * With a `bound` (the request-path build passes `CallBound.of(RetryPolicy.requestPath(rp))`, so
  * `B = total-budget`), one call to [[top]] finishes or fails within `B` measured from its start:
  * every GetItem shares one deadline, none is started after it, and each is given at most the time
  * left. An overrun is `RetriesExhausted` with the fixed text `CallDeadline.Exceeded`. Without a
  * bound (local fakes, tests) each read keeps its own policy. See STORAGE-DESIGN.md section 17.1.
  */
final class KvMetricRanking(
    aggregates: KeyValueTable,
    metrics: ResearcherMetricCacheStore,
    bound: Option[CallBound] = None
) extends MetricRanking:
  requireSpec(aggregates, TableSchemas.CollaborationAggregates)

  /** Versioned upsert of one ranking (the loader's write path). */
  def put(r: MetricRankingRecord, dataVersion: Long): Either[StorageError, WriteOutcome] =
    CollaborationCodecs
      .ranking(r, dataVersion)
      .flatMap(aggregates.put(_, WriteCondition.Versioned(dataVersion)))

  def top(
      field: String,
      window: TimeWindow,
      limit: Int
  ): Either[StorageError, Seq[ResearcherMetricItem]] =
    MetricRanking.check(field, window, limit).flatMap { value =>
      val deadline = bound.map(_.start())
      def aggregate(k: ItemKey) = deadline.fold(aggregates.get(k))(aggregates.get(k, _))
      def metric(id: ResearcherId) =
        deadline.fold(metrics.get(id, window))(metrics.get(id, window, _))
      // `field` is a key of the allowlist here; use the allowlist's own string for the key.
      val allowed = MetricRanking.Fields.keys.find(_ == field).get
      val key = ItemKey(CollaborationCodecs.rankKey(allowed), Some(ItemCodecs.windowKey(window)))
      aggregate(key).flatMap {
        case None => Right(Nil)
        case Some(item) =>
          CollaborationCodecs.ranking(item).flatMap { r =>
            if r.field != allowed || r.window != window then
              Left(
                StorageError
                  .InvalidRecord(
                    "MetricRankingRecord",
                    List("stored ranking does not match its key")
                  )
              )
            else
              traverseAll(r.entries.take(limit)) { (id, ranked) =>
                metric(id).flatMap {
                  case None =>
                    Left(
                      StorageError.NotFound("ResearcherMetricCache", s"${id.value}|${key.sort.get}")
                    )
                  case Some(m) if value(m).contains(ranked) => Right(m)
                  case Some(_) =>
                    Left(
                      StorageError.Conflict(
                        "MetricRanking",
                        key.render,
                        s"ranking value of ${id.value} differs from the metric cache; reload the ranking"
                      )
                    )
                }
              }
          }
      }
    }

/** [[QueryAuditStore]] over the `QueryAudit` table: create-once PutItem.
  *
  * With a `bound` (as for [[KvMetricRanking]]), one [[put]] finishes or fails within `B` from its
  * start, the conflict read included: the PutItem and the read that explains a refused condition
  * share one deadline. A refused condition is always a `Conflict`; if the read cannot finish
  * inside the deadline the reason is the fixed `DynamoKvTable.ConflictUnread`. A PutItem that
  * fails at or after the deadline is `RetriesExhausted` with the fixed text
  * `CallDeadline.Exceeded`, never a success.
  */
final class KvQueryAuditStore(table: KeyValueTable, bound: Option[CallBound] = None)
    extends QueryAuditStore:
  requireSpec(table, TableSchemas.QueryAudit)

  def put(item: Item): Either[StorageError, WriteOutcome] =
    QueryAuditStore.prepare(table.spec, item).flatMap { prepared =>
      bound.map(_.start()) match
        case None => table.put(prepared, WriteCondition.CreateOnce)
        case Some(d) => table.put(prepared, WriteCondition.CreateOnce, d)
    }
