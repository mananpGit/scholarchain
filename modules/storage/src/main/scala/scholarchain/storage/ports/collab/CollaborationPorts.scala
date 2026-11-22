package scholarchain.storage.ports.collab

import scholarchain.core.ids.{InstitutionId, Normalization, ResearcherId, RunId}
import scholarchain.core.model.TimeWindow
import scholarchain.core.validation.Checks
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.ResearcherMetricItem
import scholarchain.storage.ports.{Item, KeyValueTable, TableSpec, WriteOutcome}

import java.nio.charset.StandardCharsets.UTF_8
import scala.collection.immutable.ListMap

/** Read and write ports of the Phase 9 collaboration workflow (rag). Each port has an in-memory
  * fake in `scholarchain.storage.fakes` and a [[KeyValueTable]]-backed adapter in
  * `scholarchain.storage.dynamodb`; one contract suite runs against both. Callers never see an
  * SDK type.
  *
  * They live in this sub-package (not `scholarchain.storage.ports`) so that a wildcard import of
  * `scholarchain.storage.ports.*` does not shadow the same-named placeholder types rag declared
  * before these existed.
  */

// ---- ResearcherDirectory -------------------------------------------------------------------

/** One canonical researcher, as the Phase 6 `researcher` export table describes it, with the
  * names of the researcher's institutions (`institution.name`) in `institutionIds` order. The
  * name index key is core's [[Normalization.personName]] of `displayName`.
  */
final case class DirectoryEntry(
    researcherId: ResearcherId,
    displayName: String,
    orcid: Option[String],
    anchorSource: String,
    anchorKey: String,
    institutionIds: Seq[InstitutionId],
    institutionNames: Seq[String],
    mentionCount: Long,
    workCount: Long,
    sourceRunId: RunId
):
  /** Core's normalised form of `displayName`, or "" when the name has no letters. */
  def normalizedName: String = Normalization.personName(displayName).getOrElse("")

  /** The last token of [[normalizedName]] (the surname index key), or "". */
  def surname: String = ResearcherDirectory.lastToken(normalizedName)

  /** Every rule a directory item must satisfy before it is written. */
  def validate: List[String] =
    val name = Option(displayName) match
      case None => List("displayName must not be null")
      case Some(d) =>
        Normalization.personName(d) match
          case Left(e) => List(s"displayName: $e")
          case Right(n) if n.getBytes(UTF_8).length > ResearcherDirectory.MaxKeyBytes =>
            List(s"normalised displayName is longer than ${ResearcherDirectory.MaxKeyBytes} bytes")
          case Right(_) => Nil
    val anchors = Checks.nonBlank("anchorSource", anchorSource).map(_.toString) ++
      Checks.nonBlank("anchorKey", anchorKey).map(_.toString)
    val counts = List("mentionCount" -> mentionCount, "workCount" -> workCount).collect {
      case (n, v) if v < 0 => s"$n must be >= 0"
    }
    val lists = List(
      Option.when(institutionIds.size > ResearcherDirectory.MaxInstitutions)(
        s"at most ${ResearcherDirectory.MaxInstitutions} institutionIds"
      ),
      Option.when(institutionNames.size > ResearcherDirectory.MaxInstitutions)(
        s"at most ${ResearcherDirectory.MaxInstitutions} institutionNames"
      ),
      Option.when(orcid.exists(o => o == null || o.isBlank))("orcid must not be blank when set")
    ).flatten
    name ++ anchors ++ counts ++ lists

/** Port: canonical researchers by name. Both methods normalise their argument with core's
  * [[Normalization.personName]] (it is idempotent, so an already normalised name is unchanged),
  * return entries in researcher ID order (UTF-8 byte order), and are bounded by `limit`, which
  * must be in `[1, MaxLimit]` (else `Unsupported`). A name that cannot be normalised (no letters)
  * or is too long to be an index key matches nothing.
  *
  *   - `exact`: entries whose normalised display name equals the normalised argument.
  *   - `bySurname`: entries whose normalised display name ends with the token `surname`. A
  *     multi-token argument matches nothing (the index holds the last token only).
  */
trait ResearcherDirectory:
  def exact(normalizedName: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]]
  def bySurname(surname: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]]

object ResearcherDirectory:
  val MaxLimit: Int = 50

  /** Largest index key (bytes): a DynamoDB GSI key attribute is at most 1,024 bytes as a sort key
    * and 2,048 as a partition key; the smaller bound keeps both index layouts possible.
    */
  val MaxKeyBytes: Int = 1024

  /** Largest institution list per entry (keeps the item well under 400 KB). */
  val MaxInstitutions: Int = 200

  def checkLimit(limit: Int): Either[StorageError, Int] =
    if limit < 1 || limit > MaxLimit then
      Left(StorageError.Unsupported(s"limit must be in [1, $MaxLimit]"))
    else Right(limit)

  def lastToken(normalized: String): String =
    if normalized.isEmpty then "" else normalized.split(' ').last

  /** The exact-name index key of a query argument, or `None` when nothing can match. */
  def exactKey(raw: String): Option[String] =
    Option(raw)
      .flatMap(r => Normalization.personName(r).toOption)
      .filter(n => n.getBytes(UTF_8).length <= MaxKeyBytes)

  /** The surname index key of a query argument: a single normalised token, or `None`. */
  def surnameKey(raw: String): Option[String] = exactKey(raw).filterNot(_.contains(' '))

// ---- CommunityReader -----------------------------------------------------------------------

/** A neighbouring community and the number of coauthor edges between it and the subject. */
final case class NeighbourCommunity(communityId: String, crossEdgeCount: Long)

/** One community in one window: the Phase 6 `community` table row (size, algorithm, component,
  * internal edge count) plus its `cross_community_edge` aggregates (cross edge count and
  * neighbouring communities, at most [[CommunityReader.MaxNeighbours]], by cross edge count
  * descending then community ID).
  */
final case class CommunityRecord(
    communityId: String,
    window: TimeWindow,
    algorithm: String,
    size: Long,
    componentId: Option[String],
    internalEdgeCount: Option[Long],
    crossCommunityEdgeCount: Option[Long],
    neighbours: Seq[NeighbourCommunity],
    sourceRunId: RunId
):
  /** The same record with neighbours in canonical order (count descending, then ID). */
  def canonical: CommunityRecord =
    copy(neighbours =
      neighbours.sortBy(n => (-n.crossEdgeCount, n.communityId))(using
        Ordering.Tuple2(Ordering.Long, KeyValueTable.Utf8Order)
      )
    )

  def validate: List[String] =
    val ids = Checks.token("communityId", communityId).map(_.toString) ++
      Checks.token("algorithm", algorithm).map(_.toString) ++
      componentId.toList.flatMap(c => Checks.token("componentId", c).map(_.toString))
    val counts = List(
      Option.when(size < 1)("size must be >= 1"),
      Option.when(internalEdgeCount.exists(_ < 0))("internalEdgeCount must be >= 0"),
      Option.when(crossCommunityEdgeCount.exists(_ < 0))("crossCommunityEdgeCount must be >= 0")
    ).flatten
    val ns = neighbours
    val neighbourErrors = List(
      Option.when(ns.size > CommunityReader.MaxNeighbours)(
        s"at most ${CommunityReader.MaxNeighbours} neighbours"
      ),
      Option.when(ns.map(_.communityId).distinct.size != ns.size)("duplicate neighbour"),
      Option.when(ns.exists(_.communityId == communityId))("a community is not its own neighbour"),
      Option.when(ns.exists(_.crossEdgeCount < 1))("neighbour crossEdgeCount must be >= 1")
    ).flatten ++ ns.flatMap(n => Checks.token("neighbour", n.communityId).map(_.toString))
    ids ++ TimeWindow.check(window).map(_.toString) ++ counts ++ neighbourErrors

/** Port: one community by ID and window. An ID that is not a valid token matches nothing
  * (`Right(None)`); an invalid window is `InvalidRecord`.
  */
trait CommunityReader:
  def community(id: String, window: TimeWindow): Either[StorageError, Option[CommunityRecord]]

object CommunityReader:
  val MaxNeighbours: Int = 100

  /** `Right(Some(id))` to look up, `Right(None)` when nothing can match, `Left` for a bad window. */
  def checkQuery(id: String, window: TimeWindow): Either[StorageError, Option[String]] =
    val w = TimeWindow.check(window)
    if w.nonEmpty then Left(StorageError.InvalidRecord("TimeWindow", w.map(_.toString)))
    else Right(Option(id).filter(i => Checks.token("communityId", i).isEmpty))

// ---- MetricRanking -------------------------------------------------------------------------

/** Port: the top researchers of one window by one [[ResearcherMetricItem]] field, descending,
  * ties broken by researcher ID ascending. `field` must be a key of [[MetricRanking.Fields]]
  * (anything else is `Unsupported`, and the text never reaches a query or a key); `limit` must be
  * in `[1, MaxLimit]`. A researcher whose field has no value (coreness absent) is not ranked.
  */
trait MetricRanking:
  def top(
      field: String,
      window: TimeWindow,
      limit: Int
  ): Either[StorageError, Seq[ResearcherMetricItem]]

object MetricRanking:
  val MaxLimit: Int = 50

  /** The rankable fields of [[ResearcherMetricItem]] and their numeric values. */
  val Fields: ListMap[String, ResearcherMetricItem => Option[Double]] = ListMap(
    "publicationCount" -> (i => Some(i.publicationCount.toDouble)),
    "distinctCoauthorCount" -> (i => Some(i.distinctCoauthorCount.toDouble)),
    "totalCoauthorOccurrences" -> (i => Some(i.totalCoauthorOccurrences.toDouble)),
    "averageCoauthorsPerPaper" -> (i => Some(i.averageCoauthorsPerPaper)),
    "maximumCoauthorsOnOnePaper" -> (i => Some(i.maximumCoauthorsOnOnePaper.toDouble)),
    "maximumTeamWorkCount" -> (i => Some(i.maximumTeamWorkCount.toDouble)),
    "weightedDegree" -> (i => Some(i.weightedDegree)),
    "componentSize" -> (i => Some(i.componentSize.toDouble)),
    "coreness" -> (i => i.coreness.map(_.toDouble))
  )

  /** Checks a request; returns the field's value function. The refusal never echoes `field`. */
  def check(
      field: String,
      window: TimeWindow,
      limit: Int
  ): Either[StorageError, ResearcherMetricItem => Option[Double]] =
    val w = TimeWindow.check(window)
    if w.nonEmpty then Left(StorageError.InvalidRecord("TimeWindow", w.map(_.toString)))
    else if limit < 1 || limit > MaxLimit then
      Left(StorageError.Unsupported(s"limit must be in [1, $MaxLimit]"))
    else
      Option(field)
        .flatMap(Fields.get)
        .toRight(
          StorageError.Unsupported(
            s"field is not a rankable metric; allowed: ${Fields.keys.mkString(", ")}"
          )
        )

  /** The canonical ranking order: value descending, then researcher ID (UTF-8 byte order). */
  val Order: Ordering[(ResearcherId, Double)] =
    Ordering
      .Tuple2(Ordering.Double.TotalOrdering.reverse, KeyValueTable.Utf8Order)
      .on(r => (r._2, r._1.value))

  /** The ranking of `items` in `window` by `value`, best first, at most `depth` entries. */
  def rank(
      items: Seq[ResearcherMetricItem],
      window: TimeWindow,
      value: ResearcherMetricItem => Option[Double],
      depth: Int
  ): Seq[(ResearcherId, Double)] =
    items
      .filter(_.window == window)
      .flatMap(i => value(i).map(i.researcherId -> _))
      .distinctBy(_._1)
      .sorted(using Order)
      .take(depth)

// ---- QueryAuditStore -----------------------------------------------------------------------

/** Port: the query audit table (`QueryAudit`). Each request is written once (`CreateOnce`): an
  * identical replay is `Unchanged`, different content under the same `requestId` is a
  * `Conflict`. The item must hold `requestId`, `auditDay` (`YYYY-MM-DD`), `createdAt` (strings)
  * and `expiresAt` (whole epoch seconds, the TTL), and pass [[KeyValueTable.checkWritable]]
  * (key, numbers, 400 KB). The content hash is recomputed by the store.
  */
trait QueryAuditStore:
  def put(item: Item): Either[StorageError, WriteOutcome]

object QueryAuditStore:
  private val Day = "^[0-9]{4}-[0-9]{2}-[0-9]{2}$".r

  /** The item as it is written (hash recomputed), or the reasons it is refused. */
  def prepare(spec: TableSpec, item: Item): Either[StorageError, Item] =
    val a = item.attrs
    val errors = List(
      Option.when(!item.string("requestId").exists(s => !s.isBlank))(
        "requestId must be a non-blank string"
      ),
      Option.when(!item.string("auditDay").exists(Day.matches))(
        "auditDay must be a YYYY-MM-DD string"
      ),
      Option.when(!item.string("createdAt").exists(s => !s.isBlank))(
        "createdAt must be a non-blank string"
      ),
      Option.when(!item.long("expiresAt").exists(_ > 0))(
        "expiresAt must be a positive whole number of epoch seconds"
      )
    ).flatten
    if errors.nonEmpty then Left(StorageError.InvalidRecord(spec.logicalName, errors))
    else
      val hashed = Item.withHash(a - Item.ContentHashAttr)
      KeyValueTable.checkWritable(spec, hashed).map(_ => hashed)
