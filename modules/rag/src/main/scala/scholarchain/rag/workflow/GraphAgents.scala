package scholarchain.rag.workflow

import scholarchain.core.ids.{EdgeId, ResearcherId, RunId, StableRef, WorkId}
import scholarchain.core.model.TimeWindow
import scholarchain.rag.text.Fmt
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{ResearcherMetricCacheStore, ResearcherMetricItem}
import scholarchain.storage.neptune.GraphQueries
import scholarchain.storage.ports.GraphReader
import scholarchain.storage.ports.collab.{CommunityReader, CommunityRecord, MetricRanking}

/** Monotonic milliseconds (tests pass a fake). */
trait Clock:
  def millis(): Long

object Clock:
  val system: Clock = () => System.nanoTime() / 1000000L

/** A wall-clock budget checked between store calls. A call already running is not interrupted
  * (the adapters have their own timeouts); the next one is not started.
  */
final class Deadline(clock: Clock, budgetMillis: Long):
  private val start = clock.millis()
  def expired: Boolean = clock.millis() - start > budgetMillis
  def elapsed: Long = clock.millis() - start

  /** Milliseconds left, negative once expired. */
  def remaining: Long = budgetMillis - elapsed

/** The per-request gate in front of every store call (Phase 9 fix round 2, item 6). Once the
  * request's stage deadline has expired no further store call is started: the call is refused
  * with a fixed [[StorageError.Unsupported]] and the caller treats it like any other store failure.
  * A call already running is not interrupted; the storage adapters bound it themselves (the
  * request-path `total-budget`, see [[WorkflowSettings]]).
  *
  * A class rather than a function value, so the resolver's constructor can be checked
  * reflectively for function-typed dependencies (GraphAgentsSuite).
  */
final class StoreGate private (deadline: Option[Deadline]):
  def open: Boolean = !deadline.exists(_.expired)

  def apply[A](call: => Either[StorageError, A]): Either[StorageError, A] =
    if open then call else Left(StoreGate.Refused)

object StoreGate:
  /** The fixed refusal. It names no store, key or value. */
  val Refused: StorageError =
    StorageError.Unsupported("request deadline reached; the store call was not started")

  /** No deadline (tests and tools outside the request path). */
  val Open: StoreGate = new StoreGate(None)

  def of(deadline: Deadline): StoreGate = new StoreGate(Some(deadline))

/** Port wrappers that pass every read through a [[StoreGate]]. Writes are not wrapped: the
  * workflow writes only the audit, which runs after the stage deadline inside the audit reserve.
  */
object GatedPorts:
  import scholarchain.storage.ports.{
    MetadataFilter,
    ObjectInfo,
    ObjectStore,
    PutOutcome,
    ReadQuery,
    VectorHit,
    VectorRecord,
    VectorStore
  }
  import scholarchain.core.ids.VectorKey
  import scholarchain.storage.ports.collab.{DirectoryEntry, ResearcherDirectory}

  def graph(g: GraphReader, gate: StoreGate): GraphReader =
    (q: ReadQuery) => gate(g.read(q))

  def communities(c: CommunityReader, gate: StoreGate): CommunityReader =
    (id: String, w: TimeWindow) => gate(c.community(id, w))

  def ranking(r: MetricRanking, gate: StoreGate): MetricRanking =
    (field: String, w: TimeWindow, limit: Int) => gate(r.top(field, w, limit))

  def bridges(b: BridgeReader, gate: StoreGate): BridgeReader = new BridgeReader:
    def bridge(r: ResearcherId, w: TimeWindow) = gate(b.bridge(r, w))
    def top(w: TimeWindow, limit: Int) = gate(b.top(w, limit))

  def directory(d: ResearcherDirectory, gate: StoreGate): ResearcherDirectory =
    new ResearcherDirectory:
      def exact(n: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
        gate(d.exact(n, limit))
      def bySurname(s: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
        gate(d.bySurname(s, limit))

  def vectors(v: VectorStore, gate: StoreGate): VectorStore = new VectorStore:
    def put(index: String, vs: Seq[VectorRecord]) = v.put(index, vs)
    def get(index: String, keys: Seq[VectorKey]) = gate(v.get(index, keys))
    def query(index: String, q: Array[Float], topK: Int, f: Option[MetadataFilter]) =
      gate(v.query(index, q, topK, f))
    def describe(index: String) = gate(v.describe(index))

  def objects(o: ObjectStore, gate: StoreGate): ObjectStore = new ObjectStore:
    def bucket: String = o.bucket
    def head(key: String): Either[StorageError, Option[ObjectInfo]] = gate(o.head(key))
    def get(key: String): Either[StorageError, Option[Array[Byte]]] = gate(o.get(key))
    // Fix round 5, m1: delegated, so the underlying store's own capped read is used.
    override def getAtMost(key: String, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
      gate(o.getAtMost(key, maxBytes))
    def putImmutable(
        key: String,
        bytes: Array[Byte],
        ct: String
    ): Either[StorageError, PutOutcome] =
      o.putImmutable(key, bytes, ct)
    def list(prefix: String, maxKeys: Int): Either[StorageError, Seq[String]] =
      gate(o.list(prefix, maxKeys))

  /** Every read port of `s` behind `gate`. The metric and entity-link stores are concrete classes,
    * so their agents apply the gate themselves ([[CollaborationMetricsAgent]],
    * [[ResearcherResolver]]).
    */
  def all(s: WorkflowStores, gate: StoreGate): WorkflowStores =
    s.copy(
      graph = graph(s.graph, gate),
      vectors = vectors(s.vectors, gate),
      objects = objects(s.objects, gate),
      directory = directory(s.directory, gate),
      communities = communities(s.communities, gate),
      ranking = ranking(s.ranking, gate),
      bridges = s.bridges.map(bridges(_, gate))
    )

/** Standard competition ranking ("1224") of values, best (largest) first, computed in rag from the
  * returned values only (Phase 9 fix round 2, item 2). Two values are tied when they are equal at
  * four decimal places (the precision evidence is rendered at), so a tie a reader would see is a
  * tie here.
  *
  * What the returned list can and cannot tell (the stores return a top-N, best first):
  *   - Every value above the last returned value is returned, so every returned item's rank is
  *     exact: `1 + (number of returned values strictly above it)`.
  *   - Ties inside the returned list are exact.
  *   - When the list is full (`size == limit`), values equal to the last returned value may
  *     continue beyond the cut-off, so the tie count of the last value group is a lower bound and
  *     the group is marked `shared` even when it holds one returned item.
  *   - A missing value (NaN) gets no rank and is marked `shared`.
  */
object CompetitionRank:
  final case class Place(rank: Option[Long], tiedCount: Long, shared: Boolean)

  def tied(a: Double, b: Double): Boolean =
    a == b || Fmt.decimal(a, 4) == Fmt.decimal(b, 4)

  def of(values: Seq[Double], limit: Int): Seq[Place] =
    val defined = values.filterNot(_.isNaN)
    val full = values.size >= limit
    val last = defined.minOption
    values.map { v =>
      if v.isNaN then Place(None, 1, shared = true)
      else
        val above = defined.count(x => x > v && !tied(x, v))
        val ties = defined.count(tied(_, v)).toLong
        val atCut = full && last.exists(tied(_, v))
        Place(Some(above + 1L), ties, shared = ties > 1 || atCut)
    }

/** Result of one agent: evidence items and notes about what is missing. */
final case class AgentOutput(evidence: Seq[Evidence], missing: Seq[MissingEvidence]):
  def ++(o: AgentOutput): AgentOutput = AgentOutput(evidence ++ o.evidence, missing ++ o.missing)

object AgentOutput:
  val empty: AgentOutput = AgentOutput(Nil, Nil)
  def missing(code: String, detail: String): AgentOutput =
    AgentOutput(Nil, Seq(MissingEvidence(code, detail)))

private[workflow] object Json:
  def str(o: ujson.Obj, k: String): Option[String] =
    o.value.get(k).collect { case ujson.Str(s) if s.nonEmpty => s }
  def long(o: ujson.Obj, k: String): Option[Long] =
    o.value.get(k).collect { case ujson.Num(n) if n.isWhole => n.toLong }
  def num(o: ujson.Obj, k: String): Option[Double] =
    o.value.get(k).collect { case ujson.Num(n) => n }
  def obj(o: ujson.Obj, k: String): Option[ujson.Obj] =
    o.value.get(k).collect { case x: ujson.Obj => x }
  def strs(o: ujson.Obj, k: String): Seq[String] =
    o.value.get(k) match
      case Some(ujson.Arr(xs)) => xs.toSeq.collect { case ujson.Str(s) => s }
      case Some(ujson.Str(s)) => s.split(',').toSeq.map(_.strip()).filter(_.nonEmpty)
      case _ => Nil

private[workflow] def traverseE[A, B](
    xs: Seq[A]
)(f: A => Either[StorageError, B]): Either[StorageError, Seq[B]] =
  xs.foldLeft[Either[StorageError, Vector[B]]](Right(Vector.empty))((acc, x) =>
    acc.flatMap(v => f(x).map(v :+ _))
  )

/** CollaborationMetricsAgent: exact stored metrics from the ResearcherMetricCache (DynamoDB),
  * never recomputed and never read from vector text. Each item carries the metric run ID
  * (`sourceRunId`) and data version (`metricVersion`).
  */
final class CollaborationMetricsAgent(
    metrics: ResearcherMetricCacheStore,
    gate: StoreGate = StoreGate.Open
):
  def metricEvidence(m: ResearcherMetricItem, label: String = ""): Evidence =
    val facts = Seq(
      "publicationCount" -> FactValue.Whole(m.publicationCount),
      "distinctCoauthorCount" -> FactValue.Whole(m.distinctCoauthorCount),
      "totalCoauthorOccurrences" -> FactValue.Whole(m.totalCoauthorOccurrences),
      "averageCoauthorsPerPaper" -> FactValue.Num(m.averageCoauthorsPerPaper),
      "maximumCoauthorsOnOnePaper" -> FactValue.Whole(m.maximumCoauthorsOnOnePaper.toLong),
      "maximumTeamSize" -> FactValue.Whole(m.maximumCoauthorsOnOnePaper.toLong + 1L),
      "maximumTeamWorkCount" -> FactValue.Whole(m.maximumTeamWorkCount),
      "weightedDegree" -> FactValue.Num(m.weightedDegree),
      "componentId" -> FactValue.Txt(m.componentId),
      "componentSize" -> FactValue.Whole(m.componentSize)
    ) ++ m.coreness.map(c => "coreness" -> FactValue.Whole(c.toLong)) ++
      m.communityId.map(c => "communityId" -> FactValue.Txt(c)) ++
      Option.when(m.coreContractViolation)("coreContractViolation" -> FactValue.Flag(true))
    Evidence.of(
      EvidenceKind.Metric,
      Seq(m.researcherId.value),
      facts,
      Seq(m.researcherId.asRef),
      Some(m.window),
      Some(m.sourceRunId),
      metricVersion = Some(m.dataVersion),
      pointer = m.maximumTeamWorksUri,
      label = label
    )

  def fetch(id: ResearcherId, window: TimeWindow): Either[StorageError, AgentOutput] =
    gate(metrics.get(id, window)).map {
      case Some(m) => AgentOutput(Seq(metricEvidence(m)), Nil)
      case None =>
        AgentOutput.missing(
          MissingCodes.MetricsNotFound,
          s"no stored metrics for ${id.value} in ${Fmt.window(window.startYear, window.endYear)}"
        )
    }

  def item(
      id: ResearcherId,
      window: TimeWindow
  ): Either[StorageError, Option[ResearcherMetricItem]] =
    gate(metrics.get(id, window))

/** Bounds of the graph agents. `maxHops` is at most the template bound (3). */
final case class GraphLimits(
    maxHops: Int = 3,
    neighbourLimit: Int = 200,
    maxQueries: Int = 40,
    coauthorResults: Int = 25,
    worksPerResearcher: Int = 500,
    timeoutMillis: Long = 5000
):
  require(maxHops >= 1 && maxHops <= 3, "maxHops must be in [1, 3]")
  require(neighbourLimit >= 1 && neighbourLimit <= GraphQueries.MaxLimit, "bad neighbourLimit")
  require(coauthorResults >= 1 && coauthorResults <= GraphQueries.MaxLimit, "bad coauthorResults")
  require(maxQueries >= 2, "maxQueries must be >= 2")

/** One coauthor row of the `coauthors` template. */
final case class CoauthorRow(
    coauthorId: String,
    edgeId: String,
    jointPublicationCount: Long,
    firstYear: Option[Long],
    lastYear: Option[Long],
    supportingWorksUri: Option[String]
)

/** PathFinderAgent: direct collaborators and shortest coauthorship paths, only through storage's
  * fixed parameterised templates ([[GraphQueries.coauthors]], [[GraphQueries.coauthorEdge]],
  * [[GraphQueries.works]], [[GraphQueries.researcher]]) and the [[GraphReader]] port.
  *
  * Shortest path: a bounded bidirectional breadth-first search over the `coauthors` template in one
  * window. Length 1 and 2 need two template calls; length 3 expands the source's neighbours in a
  * deterministic order (joint publications descending, then ID). The search stops at `maxHops`,
  * `maxQueries` calls, or `timeoutMillis`. A neighbour list that reaches `neighbourLimit`, a call
  * cap, or a timeout makes the result non-exhaustive, and the evidence says so: "no path found" is
  * then never stated as "no path exists".
  */
final class PathFinderAgent(graph: GraphReader, limits: GraphLimits, clock: Clock):
  private def coauthors(
      id: String,
      window: TimeWindow,
      n: Int
  ): Either[StorageError, Seq[CoauthorRow]] =
    ResearcherId.parse(id) match
      case Left(_) => Right(Nil)
      case Right(r) =>
        GraphQueries.coauthors(r, window, n).flatMap(graph.read).map { rows =>
          rows.flatMap { o =>
            for
              c <- Json.str(o, "coauthorId")
              e <- Json.str(o, "edgeId")
            yield CoauthorRow(
              c,
              e,
              Json.long(o, "jointPublicationCount").getOrElse(0L),
              Json.long(o, "firstCollaborationYear"),
              Json.long(o, "lastCollaborationYear"),
              Json.str(o, "supportingWorksUri")
            )
          }
        }

  private def name(id: String): Either[StorageError, Option[String]] =
    ResearcherId.parse(id) match
      case Left(_) => Right(None)
      case Right(r) =>
        GraphQueries
          .researcher(r)
          .flatMap(graph.read)
          .map(_.headOption.flatMap(Json.obj(_, "properties")).flatMap(Json.str(_, "displayName")))

  private def refs(ids: Seq[String]): Seq[StableRef] = ids.flatMap(StableRef.parse(_).toOption)

  /** Works of a researcher (template `works`), keyed by work ID: (title, year). */
  private def works(id: String): Either[StorageError, Map[String, (Option[String], Option[Long])]] =
    ResearcherId.parse(id) match
      case Left(_) => Right(Map.empty)
      case Right(r) =>
        GraphQueries.works(r, limits.worksPerResearcher).flatMap(graph.read).map { rows =>
          rows
            .flatMap(o =>
              Json.str(o, "workId").map(_ -> (Json.str(o, "title"), Json.long(o, "year")))
            )
            .toMap
        }

  def directCoauthors(id: ResearcherId, window: TimeWindow): Either[StorageError, AgentOutput] =
    for
      rows <- coauthors(id.value, window, limits.coauthorResults)
      names <- traverseE(rows)(r => name(r.coauthorId))
    yield
      // Competition ranks by joint publications (fix round 2, item 2): equal counts share a rank,
      // and the count group at a full list's cut-off is marked shared.
      val places =
        CompetitionRank.of(rows.map(_.jointPublicationCount.toDouble), limits.coauthorResults)
      val items = rows.zip(names).zip(places).map { case ((r, n), p) =>
        Evidence.of(
          EvidenceKind.Coauthorship,
          Seq(id.value, r.coauthorId),
          Seq(
            "researcherId" -> FactValue.Txt(id.value),
            "coauthorId" -> FactValue.Txt(r.coauthorId),
            "coauthorName" -> FactValue.Txt(n.getOrElse(r.coauthorId))
          ) ++ RankingAgent.rankFacts(p) ++ Seq(
            "jointPublicationCount" -> FactValue.Whole(r.jointPublicationCount)
          ) ++ r.firstYear.map("firstCollaborationYear" -> FactValue.Whole(_)) ++
            r.lastYear.map("lastCollaborationYear" -> FactValue.Whole(_)),
          refs(Seq(id.value, r.coauthorId, r.edgeId)),
          Some(window),
          None,
          pointer = r.supportingWorksUri
        )
      }
      val summary = Evidence.of(
        EvidenceKind.Coauthorship,
        Seq(id.value),
        Seq(
          "researcherId" -> FactValue.Txt(id.value),
          "coauthorsReturned" -> FactValue.Whole(rows.size.toLong),
          "resultLimit" -> FactValue.Whole(limits.coauthorResults.toLong),
          "complete" -> FactValue.Flag(rows.size < limits.coauthorResults)
        ),
        refs(Seq(id.value)),
        Some(window),
        None,
        label = "coauthor-list"
      )
      AgentOutput(summary +: items, Nil)

  def shortestPath(
      a: ResearcherId,
      b: ResearcherId,
      window: TimeWindow
  ): Either[StorageError, AgentOutput] =
    val deadline = Deadline(clock, limits.timeoutMillis)
    var queries = 0
    var exhaustive = true
    var timedOut = false
    def expand(id: String): Either[StorageError, Seq[CoauthorRow]] =
      if queries >= limits.maxQueries then
        exhaustive = false; Right(Nil)
      else if deadline.expired then
        exhaustive = false; timedOut = true; Right(Nil)
      else
        queries += 1
        coauthors(id, window, limits.neighbourLimit).map { rs =>
          if rs.size >= limits.neighbourLimit then exhaustive = false
          rs
        }
    val order: Ordering[CoauthorRow] = Ordering.by(r => (-r.jointPublicationCount, r.coauthorId))

    val found: Either[StorageError, Option[Seq[CoauthorRow]]] =
      if a == b then Right(Some(Nil))
      else
        for
          na <- expand(a.value)
          direct = na.find(_.coauthorId == b.value)
          res <- direct match
            case Some(r) => Right(Some(Seq(r)))
            case None if limits.maxHops < 2 => Right(None)
            case None =>
              expand(b.value).flatMap { nb =>
                val nbById = nb.map(r => r.coauthorId -> r).toMap
                val mids = na.filter(r => nbById.contains(r.coauthorId)).sorted(using order)
                mids.headOption match
                  case Some(m) =>
                    val back = nbById(m.coauthorId)
                    Right(Some(Seq(m, back.copy(coauthorId = b.value))))
                  case None if limits.maxHops < 3 => Right(None)
                  case None =>
                    // Length 3: a - x - y - b with y a neighbour of b.
                    val sortedNa = na.sorted(using order)
                    def loop(
                        rest: List[CoauthorRow]
                    ): Either[StorageError, Option[Seq[CoauthorRow]]] =
                      rest match
                        case Nil => Right(None)
                        case x :: tail =>
                          expand(x.coauthorId).flatMap { nx =>
                            nx.filter(y => nbById.contains(y.coauthorId) && y.coauthorId != a.value)
                              .sorted(using order)
                              .headOption match
                              case Some(y) =>
                                Right(
                                  Some(Seq(x, y, nbById(y.coauthorId).copy(coauthorId = b.value)))
                                )
                              case None => loop(tail)
                          }
                    loop(sortedNa.toList)
              }
        yield res

    found.flatMap {
      case Some(hops) if hops.nonEmpty => pathEvidence(a, b, hops, window, queries, exhaustive)
      case Some(_) => Right(AgentOutput.empty)
      case None =>
        val e = Evidence.of(
          EvidenceKind.PathSearch,
          Seq(a.value, b.value),
          Seq(
            "fromId" -> FactValue.Txt(a.value),
            "toId" -> FactValue.Txt(b.value),
            "pathFound" -> FactValue.Flag(false),
            "maxHopsSearched" -> FactValue.Whole(limits.maxHops.toLong),
            "exhaustive" -> FactValue.Flag(exhaustive),
            "graphQueries" -> FactValue.Whole(queries.toLong)
          ),
          refs(Seq(a.value, b.value)),
          Some(window),
          None
        )
        val note =
          if exhaustive then
            MissingEvidence(
              MissingCodes.PathNotFound,
              s"no coauthorship path of at most ${limits.maxHops} hops in ${Fmt.window(window.startYear, window.endYear)}"
            )
          else
            MissingEvidence(
              MissingCodes.PathSearchTruncated,
              s"search stopped (queries=$queries, timeout=$timedOut) before it was exhaustive"
            )
        Right(AgentOutput(Seq(e), Seq(note)))
    }

  /** Hop rows are `(edge into next node)`: hop i goes from node i to node i + 1. */
  private def pathEvidence(
      a: ResearcherId,
      b: ResearcherId,
      hops: Seq[CoauthorRow],
      window: TimeWindow,
      queries: Int,
      exhaustive: Boolean
  ): Either[StorageError, AgentOutput] =
    val nodes = a.value +: hops.dropRight(1).map(_.coauthorId) :+ b.value
    val pairs = nodes.zip(nodes.tail)
    for
      names <- traverseE(nodes)(name)
      edges <- traverseE(hops)(h =>
        EdgeId.parse(h.edgeId) match
          case Left(_) => Right(None)
          case Right(e) => GraphQueries.coauthorEdge(e).flatMap(graph.read).map(_.headOption)
      )
      worksByFrom <- traverseE(pairs.map(_._1))(works)
    yield
      val hopItems = hops.zip(pairs).zip(edges).zip(worksByFrom).zipWithIndex.map {
        case ((((h, (from, to)), edgeRow), fromWorks), i) =>
          val props = edgeRow.flatMap(Json.obj(_, "properties"))
          val workIds = props.map(Json.strs(_, "representativeWorkIds")).getOrElse(Nil)
          val years = workIds.flatMap(w => fromWorks.get(w).flatMap(_._2)).distinct.sorted
          val joint =
            props.flatMap(Json.long(_, "jointPublicationCount")).getOrElse(h.jointPublicationCount)
          val runId = props.flatMap(Json.str(_, "sourceRunId")).flatMap(RunId.parse(_).toOption)
          Evidence.of(
            EvidenceKind.Coauthorship,
            Seq(from, to),
            Seq(
              "hopIndex" -> FactValue.Whole(i.toLong + 1),
              "fromId" -> FactValue.Txt(from),
              "toId" -> FactValue.Txt(to),
              "edgeId" -> FactValue.Txt(h.edgeId),
              "jointPublicationCount" -> FactValue.Whole(joint),
              "edgeWeight" -> FactValue.Num(
                props.flatMap(Json.num(_, "weight")).getOrElse(joint.toDouble)
              ),
              "supportingWorkIds" -> FactValue.Ids(workIds),
              "supportingWorkYears" -> FactValue.Ids(years.map(_.toString))
            ) ++ h.firstYear.map("firstCollaborationYear" -> FactValue.Whole(_)) ++
              h.lastYear.map("lastCollaborationYear" -> FactValue.Whole(_)),
            refs(Seq(from, to, h.edgeId) ++ workIds),
            Some(window),
            runId,
            pointer = props.flatMap(Json.str(_, "supportingWorksUri")).orElse(h.supportingWorksUri),
            label = "path-hop"
          )
      }
      val pubs =
        hops.zip(pairs).zip(edges).zip(worksByFrom).flatMap { case (((_, _), edgeRow), fromWorks) =>
          val ids = edgeRow
            .flatMap(Json.obj(_, "properties"))
            .map(Json.strs(_, "representativeWorkIds"))
            .getOrElse(Nil)
          ids.flatMap(w => fromWorks.get(w).map(t => publication(w, t._1, t._2)))
        }
      val path = Evidence.of(
        EvidenceKind.Path,
        nodes,
        Seq(
          "fromId" -> FactValue.Txt(a.value),
          "toId" -> FactValue.Txt(b.value),
          "pathFound" -> FactValue.Flag(true),
          "pathLength" -> FactValue.Whole(hops.size.toLong),
          "nodeIds" -> FactValue.Ids(nodes),
          "nodeNames" -> FactValue.Txt(
            nodes.zip(names).map((id, n) => n.getOrElse(id)).mkString(" -> ")
          ),
          "shortestWithinSearch" -> FactValue.Flag(true),
          "exhaustive" -> FactValue.Flag(exhaustive),
          "graphQueries" -> FactValue.Whole(queries.toLong)
        ),
        refs(nodes ++ hops.map(_.edgeId)),
        Some(window),
        None
      )
      AgentOutput(path +: (hopItems ++ pubs), Nil)

  def publication(workId: String, title: Option[String], year: Option[Long]): Evidence =
    // Subject: the work; window: its publication year, so a claimed value binds to this work.
    Evidence.of(
      EvidenceKind.Publication,
      Seq(workId),
      Seq("workId" -> FactValue.Txt(workId)) ++ title.map("title" -> FactValue.Txt(_)) ++
        year.map("year" -> FactValue.Whole(_)),
      refs(Seq(workId)),
      year.map(y => TimeWindow(y.toInt, y.toInt)),
      None
    )

  /** Publications behind a maximum team (the metric's capped work sample), with titles and years. */
  def teamPublications(id: ResearcherId, workIds: Seq[WorkId]): Either[StorageError, AgentOutput] =
    works(id.value).map { ws =>
      AgentOutput(
        workIds.take(10).flatMap(w => ws.get(w.value).map(t => publication(w.value, t._1, t._2))),
        Nil
      )
    }

  def displayName(id: String): Either[StorageError, Option[String]] = name(id)

/** CommunityAnalystAgent: community membership (from the metric cache), community records, and
  * bridge measures. High direct degree (distinct coauthors) and structural bridge importance
  * (participation coefficient across communities) are reported as separate facts and never merged.
  */
final class CommunityAnalystAgent(
    communities: CommunityReader,
    bridges: Option[BridgeReader],
    metrics: CollaborationMetricsAgent
):
  def communityEvidence(c: CommunityRecord): Evidence =
    val neighbours = c.neighbours.sortBy(n => (-n.crossEdgeCount, n.communityId)).take(5)
    Evidence.of(
      EvidenceKind.Community,
      // Subject: the community, so a claimed community value binds to this record.
      Seq(c.communityId),
      Seq(
        "communityId" -> FactValue.Txt(c.communityId),
        "communitySize" -> FactValue.Whole(c.size),
        "algorithm" -> FactValue.Txt(c.algorithm)
      ) ++ c.componentId.map("componentId" -> FactValue.Txt(_)) ++
        c.internalEdgeCount.map("internalEdgeCount" -> FactValue.Whole(_)) ++
        c.crossCommunityEdgeCount.map("crossCommunityEdgeCount" -> FactValue.Whole(_)) ++
        Seq(
          "neighbourCommunities" -> FactValue.Ids(neighbours.map(_.communityId)),
          "neighbourCrossEdges" -> FactValue.Ids(neighbours.map(_.crossEdgeCount.toString))
        ),
      Seq(c.sourceRunId.asRef),
      Some(c.window),
      Some(c.sourceRunId),
      label = c.communityId
    )

  def bridgeEvidence(b: BridgeRecord): Evidence =
    Evidence.of(
      EvidenceKind.Bridge,
      Seq(b.researcherId.value),
      Seq(
        "participationCoefficient" -> FactValue.Num(b.participationCoefficient),
        "degree" -> FactValue.Whole(b.degree),
        "crossCommunityDegree" -> FactValue.Whole(b.crossCommunityDegree),
        "distinctOtherCommunities" -> FactValue.Whole(b.distinctOtherCommunities),
        "communityId" -> FactValue.Txt(b.communityId),
        "selected" -> FactValue.Flag(b.selected),
        "algorithm" -> FactValue.Txt(b.algorithm)
      ) ++ b.bridgeRank.map(r => "bridgeRank" -> FactValue.Whole(r.toLong)),
      Seq(b.researcherId.asRef),
      Some(b.window),
      Some(b.sourceRunId)
    )

  def bridgeUnavailable: AgentOutput =
    AgentOutput.missing(
      MissingCodes.BridgeNotAvailable,
      "no bridge measure is loaded in the runtime stores (Phase 6 researcher_bridge is not " +
        "served); bridge importance cannot be stated"
    )

  /** Community records for each `(researcher, window)` and a pairwise comparison when two or more
    * researchers are given.
    */
  def compare(ids: Seq[ResearcherId], window: TimeWindow): Either[StorageError, AgentOutput] =
    for
      items <- traverseE(ids)(id => metrics.item(id, window))
      recs <- traverseE(items.flatten.flatMap(_.communityId).distinct)(c =>
        communities.community(c, window)
      )
    yield
      val found = recs.flatten
      val missing = items.zip(ids).collect { case (None, id) =>
        MissingEvidence(MissingCodes.MetricsNotFound, s"no community membership for ${id.value}")
      } ++ items.zip(ids).collect {
        // Named by researcher ID, not by the stored community text, because missing-evidence
        // details reach the answer's "Not available" note.
        case (Some(m), id) if m.communityId.exists(c => !found.exists(_.communityId == c)) =>
          MissingEvidence(
            MissingCodes.CommunityNotFound,
            s"the stored community of ${id.value} has no community record"
          )
      }
      val present = items.flatten
      // Fix round 5, M2: no community membership stored means no community comparison. The
      // comparison item carries `sameCommunity` (and `bothCommunitiesKnown = true`) only when
      // both community IDs are stored; otherwise it carries `bothCommunitiesKnown = false` and a
      // missing-evidence note states that community data is missing.
      val noCommunity = present.collect {
        case m if m.communityId.forall(_.trim.isEmpty) =>
          MissingEvidence(
            MissingCodes.CommunityMembershipMissing,
            s"no stored community membership for ${m.researcherId.value}"
          )
      }
      val comparison =
        if present.size >= 2 then
          val pairs = present.combinations(2).toSeq
          pairs.collect { case Seq(x, y) =>
            val known = (for a <- x.communityId; b <- y.communityId yield (a, b))
              .filter((a, b) => a.trim.nonEmpty && b.trim.nonEmpty)
            Evidence.of(
              EvidenceKind.Comparison,
              Seq(x.researcherId.value, y.researcherId.value),
              known.map((a, b) => "sameCommunity" -> FactValue.Flag(a == b)).toSeq ++ Seq(
                "bothCommunitiesKnown" -> FactValue.Flag(known.isDefined),
                "sameComponent" -> FactValue.Flag(x.componentId == y.componentId)
              ),
              Seq(x.researcherId.asRef, y.researcherId.asRef),
              Some(window),
              Some(x.sourceRunId),
              metricVersion = Some(math.max(x.dataVersion, y.dataVersion))
            )
          }
        else Nil
      AgentOutput(
        present.map(metrics.metricEvidence(_)) ++ found.map(communityEvidence) ++ comparison,
        missing ++ (if present.size >= 2 then noCommunity else Nil)
      )

  def bridgesOf(ids: Seq[ResearcherId], window: TimeWindow): Either[StorageError, AgentOutput] =
    bridges match
      case None => Right(bridgeUnavailable)
      case Some(r) =>
        traverseE(ids)(id => r.bridge(id, window).map(id -> _)).map { rs =>
          AgentOutput(
            rs.flatMap(_._2).map(bridgeEvidence),
            rs.collect { case (id, None) =>
              MissingEvidence(MissingCodes.BridgeNotAvailable, s"no bridge row for ${id.value}")
            }
          )
        }

  def topBridges(window: TimeWindow, limit: Int): Either[StorageError, AgentOutput] =
    bridges match
      case None => Right(bridgeUnavailable)
      case Some(r) => r.top(window, limit).map(bs => AgentOutput(bs.map(bridgeEvidence), Nil))

/** Researcher ranking by one exact stored metric.
  *
  * The rank is the standard competition rank of the returned values ([[CompetitionRank]]), not the
  * list position: the store breaks ties by researcher ID, so the list position of a tied researcher
  * says nothing about the metric (fix round 2, item 2). Each item carries `rank`, `rankTiedCount`
  * (returned researchers sharing the value, a lower bound at a full list's cut-off) and
  * `rankShared` (tied, or possibly tied beyond the cut-off); the verifier refuses first-place and
  * superlative wording on a shared rank.
  */
final class RankingAgent(
    ranking: MetricRanking,
    metrics: CollaborationMetricsAgent,
    paths: PathFinderAgent
):
  def rank(
      metric: RankingMetric,
      window: TimeWindow,
      limit: Int
  ): Either[StorageError, AgentOutput] =
    for
      field <- RankingFields
        .of(metric)
        .toRight(StorageError.Unsupported(s"${metric.wire} has no stored ranking field"))
      items <- ranking.top(field, window, limit)
      names <- traverseE(items)(i => paths.displayName(i.researcherId.value))
    yield
      val values = items.map(m => RankingFields.value(metric, m).getOrElse(Double.NaN))
      val places = CompetitionRank.of(values, limit)
      val ranked = items.zip(names).zip(values.zip(places)).map { case ((m, n), (value, p)) =>
        Evidence.of(
          EvidenceKind.Ranking,
          Seq(m.researcherId.value),
          RankingAgent.rankFacts(p) ++ Seq(
            "metric" -> FactValue.Txt(metric.wire),
            "displayName" -> FactValue.Txt(n.getOrElse(m.researcherId.value)),
            "value" -> FactValue.Num(value)
          ),
          Seq(m.researcherId.asRef),
          Some(window),
          Some(m.sourceRunId),
          metricVersion = Some(m.dataVersion)
        )
      }
      AgentOutput(ranked ++ items.map(metrics.metricEvidence(_)), Nil)

object RankingAgent:
  /** The rank facts of one place: `rank` (absent for a missing value), `rankTiedCount`,
    * `rankShared`.
    */
  def rankFacts(p: CompetitionRank.Place): Seq[(String, FactValue)] =
    p.rank.map(r => "rank" -> FactValue.Whole(r)).toSeq ++ Seq(
      "rankTiedCount" -> FactValue.Whole(p.tiedCount),
      "rankShared" -> FactValue.Flag(p.shared)
    )
