package scholarchain.services.app

import scholarchain.core.config.GraphExplorationConfig
import scholarchain.core.ids.{ResearcherId, WorkId}
import scholarchain.core.model.{EdgeType, TimeWindow}
import scholarchain.rag.workflow.PlanParser
import scholarchain.services.api.{ApiError, ErrorCode}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.GraphQueries
import scholarchain.storage.ports.{GraphReader, ReadQuery}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.{MessageDigest, SecureRandom}
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The position of one neighbourhood page, bound to the exploration it belongs to. */
final case class CursorState(
    nodeId: String,
    edgeType: String,
    depth: Int,
    window: String,
    offset: Int
)

/** Opaque, tamper-evident neighbourhood cursors: `base64url(payload) "." base64url(HMAC-SHA256)`.
  * The HMAC key is random per process, so a cursor is valid only on the instance that issued it
  * and until it restarts. A cursor is refused (400 `INVALID_CURSOR`, fixed message) when it is
  * too long, not decodable, its MAC does not match, its payload is not the v1 shape, its offset is
  * out of range, or it was issued for a different node, edge type, depth or window.
  */
final class CursorCodec(key: Array[Byte]):
  require(key.length >= 32, "the cursor key needs at least 256 bits")
  private val enc = Base64.getUrlEncoder.withoutPadding()
  private val dec = Base64.getUrlDecoder
  private val spec = SecretKeySpec(key.clone(), "HmacSHA256")

  private def mac(b: Array[Byte]): Array[Byte] =
    val m = Mac.getInstance("HmacSHA256")
    m.init(spec)
    m.doFinal(b)

  def encode(s: CursorState): String =
    val payload = ujson
      .write(
        ujson.Obj(
          "v" -> 1,
          "n" -> s.nodeId,
          "e" -> s.edgeType,
          "d" -> s.depth,
          "w" -> s.window,
          "o" -> s.offset
        )
      )
      .getBytes(UTF_8)
    enc.encodeToString(payload) + "." + enc.encodeToString(mac(payload))

  def decode(token: String): Option[CursorState] =
    if token == null || token.length > CursorCodec.MaxLength then None
    else
      token.split('.') match
        case Array(p, m) =>
          try
            val payload = dec.decode(p)
            if !MessageDigest.isEqual(mac(payload), dec.decode(m)) then None
            else
              ujson.read(String(payload, UTF_8)) match
                case o: ujson.Obj
                    if o.value.keySet == Set("v", "n", "e", "d", "w", "o") &&
                      o("v").numOpt.contains(1.0) =>
                  for
                    n <- o("n").strOpt
                    e <- o("e").strOpt
                    d <- o("d").numOpt.filter(_.isWhole).map(_.toInt)
                    w <- o("w").strOpt
                    off <- o("o").numOpt.filter(_.isWhole).map(_.toInt)
                  yield CursorState(n, e, d, w, off)
                case _ => None
          catch case scala.util.control.NonFatal(_) => None
        case _ => None

object CursorCodec:
  val MaxLength: Int = 512

  def random(): CursorCodec =
    val k = new Array[Byte](32)
    SecureRandom().nextBytes(k)
    CursorCodec(k)

/** Graph exploration over storage's fixed, parameterised query catalogue
  * ([[GraphQueries]]); this module writes no query text.
  *
  * Bounds, all from `services.graph` and storage's own limits:
  *   - edge types: only those in `edge-types` (else 400 `EDGE_TYPE_NOT_ALLOWED`), and of those only
  *     the ones a catalogue template can traverse: `COAUTHORED_WITH` (researcher to researcher,
  *     `coauthors`) and `AUTHORED` (researcher to work, `works`). An allowed type with no template
  *     (for example `AFFILIATED_WITH`) is 422 `GRAPH_QUERY_UNSUPPORTED`;
  *   - depth: `1..max-depth` hops; `AUTHORED` reaches works, which have no outgoing template, so it
  *     supports depth 1 only;
  *   - result count: `limit` in `1..max-page-size` per page (default `default-page-size`); at
  *     most [[MaxItems]] neighbours per exploration and [[MaxExpansions]] template calls;
  *   - time: one deadline of `call-timeout` for the whole exploration, retries included; a late
  *     call is abandoned (504 `GRAPH_TIMEOUT`);
  *   - retries: only these idempotent reads are retried, at most `retry.max-attempts` attempts,
  *     only on transient store errors, and only while the deadline has time left;
  *   - a circuit breaker (`graph`) refuses calls while Neptune keeps failing (503 `CIRCUIT_OPEN`).
  *
  * Pagination is by offset over a deterministic ordering (the template order: joint publications
  * descending then ID, or year then work ID; deeper hops after shallower ones), behind an opaque
  * [[CursorCodec]] cursor.
  */
final class GraphService(
    graph: GraphReader,
    cfg: GraphExplorationConfig,
    retryMaxAttempts: Int,
    val breaker: CircuitBreaker,
    calls: BoundedCalls,
    cursors: CursorCodec,
    clock: ServiceClock
):
  import GraphService.*

  val NodeSchema: String = "scholarchain-graph-node.v1"
  val NeighborsSchema: String = "scholarchain-graph-neighbors.v1"

  /** The allowed edge types that a template can traverse, in configured order. */
  val traversable: List[EdgeType] = cfg.edgeTypes.filter(Supported)

  private def err(code: ErrorCode, msg: String, details: ujson.Obj = ujson.Obj()) =
    Left(ApiError(code, msg, details))

  private def parseResearcher(raw: String): Either[ApiError, ResearcherId] =
    ResearcherId.parse(raw) match
      case Right(id) => Right(id)
      case Left(_) if WorkId.parse(raw).isRight =>
        err(
          ErrorCode.GraphQueryUnsupported,
          "only researcher nodes can be read in v1 (the query catalogue has no work-node template)"
        )
      case Left(_) => err(ErrorCode.InvalidId, "the node ID must have the shape res:<32 hex>")

  // ---- one bounded, retried, breaker-guarded read ----------------------------------------

  private def transient(e: StorageError): Boolean = e match
    case _: StorageError.RetriesExhausted | _: StorageError.ServiceFailure => true
    case _ => false

  private def read(
      q: Either[StorageError, ReadQuery],
      deadline: Long
  ): Either[ApiError, Seq[ujson.Obj]] =
    q match
      case Left(_) => err(ErrorCode.InternalError, "the graph query could not be built")
      case Right(query) =>
        breaker.tryAcquire() match
          case None =>
            Left(
              ApiError(
                ErrorCode.CircuitOpen,
                "the graph store is failing; graph reads are refused until the circuit closes",
                ujson.Obj("breaker" -> breaker.name),
                Some(breaker.retryAfterSeconds)
              )
            )
          case Some(permit) =>
            def attempt(n: Int): Either[ApiError, Seq[ujson.Obj]] =
              val remaining = deadline - clock.monotonicMillis()
              calls.call(remaining)(graph.read(query)) match
                case Right(Right(rows)) =>
                  permit.success()
                  Right(rows)
                case Right(Left(e))
                    if transient(e) && n < retryMaxAttempts && deadline > clock.monotonicMillis() =>
                  attempt(n + 1)
                case Right(Left(e)) if transient(e) =>
                  permit.failure()
                  err(
                    ErrorCode.DownstreamFailure,
                    "the graph store failed",
                    ujson.Obj("errorKind" -> kind(e))
                  )
                case Right(Left(e)) =>
                  // Not a dependency failure (a refused or unsupported query): the breaker is not
                  // charged, and the store's text is not repeated.
                  permit.success()
                  err(
                    ErrorCode.DownstreamFailure,
                    "the graph store refused the read",
                    ujson.Obj("errorKind" -> kind(e))
                  )
                case Left(CallFailure.Rejected) =>
                  permit.release()
                  Left(
                    ApiError(
                      ErrorCode.CapacityExhausted,
                      "too many graph reads are in progress; try again later",
                      retryAfterSeconds = Some(1)
                    )
                  )
                case Left(CallFailure.TimedOut) =>
                  permit.failure()
                  err(
                    ErrorCode.GraphTimeout,
                    s"the graph exploration did not finish within ${cfg.callTimeout.toMillis} ms"
                  )
                case Left(CallFailure.Threw(_))
                    if n < retryMaxAttempts &&
                      deadline > clock.monotonicMillis() =>
                  attempt(n + 1)
                case Left(CallFailure.Threw(_)) =>
                  permit.failure()
                  err(ErrorCode.DownstreamFailure, "the graph store failed")
            attempt(1)

  // ---- GET /v1/graph/nodes/{nodeId} --------------------------------------------------------

  def node(raw: String): Either[ApiError, ujson.Obj] =
    parseResearcher(raw).flatMap { id =>
      val deadline = clock.monotonicMillis() + cfg.callTimeout.toMillis
      read(GraphQueries.researcher(id), deadline).flatMap { rows =>
        rows.headOption match
          case None => err(ErrorCode.NodeNotFound, "no researcher node with this ID in the graph")
          case Some(row) =>
            val report = DisplayPolicy.Report()
            val props = row.value.get("properties") match
              case Some(o: ujson.Obj) => o
              case _ => ujson.Obj()
            def str(k: String) = props.value.get(k).flatMap(_.strOpt)
            val name = str("displayName").map(n =>
              if scholarchain.rag.workflow.UntrustedText.showablePersonName(n) then n
              else
                report.namesHidden += 1
                DisplayPolicy.HiddenName
            )
            Right(
              ujson.Obj(
                "schemaVersion" -> NodeSchema,
                "nodeId" -> id.value,
                "kind" -> "RESEARCHER",
                "properties" -> ujson.Obj(
                  "displayName" -> name.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
                  "communityId" -> str("communityId")
                    .filter(Token.matches)
                    .fold[ujson.Value](ujson.Null)(ujson.Str(_)),
                  "sourceRunId" -> str("sourceRunId")
                    .filter(RunShape.matches)
                    .fold[ujson.Value](ujson.Null)(ujson.Str(_))
                ),
                "edgeTypes" -> ujson.Arr.from(traversable.map(t => ujson.Str(t.wire))),
                "links" -> ujson.Obj("neighbors" -> s"/v1/graph/nodes/${id.value}/neighbors"),
                "display" -> report.toJson(false, false, false)
              )
            )
      }
    }

  // ---- GET /v1/graph/nodes/{nodeId}/neighbors ----------------------------------------------

  private def intParam(
      params: Map[String, Seq[String]],
      name: String,
      default: Int,
      lo: Int,
      hi: Int
  ): Either[ApiError, Int] =
    params.get(name).flatMap(_.headOption) match
      case None => Right(default)
      case Some(v) =>
        v.toIntOption.filter(n => n >= lo && n <= hi) match
          case Some(n) => Right(n)
          case None =>
            err(
              ErrorCode.InvalidParameter,
              s"$name must be an integer in [$lo, $hi]",
              ujson.Obj("parameter" -> name, "min" -> lo, "max" -> hi)
            )

  private val WindowShape = "^([0-9]{4})-([0-9]{4})$".r

  def neighbors(raw: String, params: Map[String, Seq[String]]): Either[ApiError, ujson.Obj] =
    val unknown = params.keySet -- Set("edgeType", "depth", "limit", "window", "cursor")
    if unknown.nonEmpty then
      return err(
        ErrorCode.InvalidParameter,
        "unknown query parameters",
        ujson.Obj(
          "unknownParameters" -> ujson.Arr.from(
            unknown.toSeq.sorted.map(k => ujson.Str(ApiError.safeName(k)))
          )
        )
      )
    if params.values.exists(_.size > 1) then
      return err(ErrorCode.InvalidParameter, "each query parameter may be given once")
    val allowedJson = ujson.Arr.from(cfg.edgeTypes.map(t => ujson.Str(t.wire)))
    for
      id <- parseResearcher(raw)
      edge <- params.get("edgeType").flatMap(_.headOption) match
        case None =>
          traversable.headOption.toRight(
            ApiError(
              ErrorCode.GraphQueryUnsupported,
              "no configured edge type can be traversed"
            )
          )
        case Some(w) =>
          EdgeType.fromWire(w).toOption.filter(cfg.edgeTypes.contains) match
            case None =>
              err(
                ErrorCode.EdgeTypeNotAllowed,
                "edgeType is not one of the allowed edge types",
                ujson.Obj("allowed" -> allowedJson)
              )
            case Some(t) if !Supported(t) =>
              err(
                ErrorCode.GraphQueryUnsupported,
                "this edge type is allowed but no graph query template traverses it",
                ujson.Obj("traversable" -> ujson.Arr.from(traversable.map(x => ujson.Str(x.wire))))
              )
            case Some(t) => Right(t)
      depth <- intParam(params, "depth", 1, 1, cfg.maxDepth)
      _ <-
        if edge == EdgeType.Authored && depth > 1 then
          err(
            ErrorCode.GraphQueryUnsupported,
            "AUTHORED reaches work nodes, which have no outgoing template; use depth 1"
          )
        else Right(())
      limit <- intParam(params, "limit", cfg.defaultPageSize, 1, cfg.maxPageSize)
      window <- params.get("window").flatMap(_.headOption) match
        case None => Right(PlanParser.BaselineWindow)
        case Some(_) if edge != EdgeType.CoauthoredWith =>
          err(ErrorCode.InvalidParameter, "window applies only to COAUTHORED_WITH")
        case Some(WindowShape(a, b)) =>
          TimeWindow
            .of(a.toInt, b.toInt)
            .left
            .map(_ =>
              ApiError(ErrorCode.InvalidParameter, "window must be a valid YYYY-YYYY range")
            )
        case Some(_) => err(ErrorCode.InvalidParameter, "window must have the shape YYYY-YYYY")
      windowText = s"${window.startYear}-${window.endYear}"
      offset <- params.get("cursor").flatMap(_.headOption) match
        case None => Right(0)
        case Some(c) =>
          cursors.decode(c) match
            case Some(s)
                if s.nodeId == id.value && s.edgeType == edge.wire && s.depth == depth &&
                  s.window == windowText && s.offset >= 1 && s.offset < MaxItems =>
              Right(s.offset)
            case _ =>
              err(
                ErrorCode.InvalidCursor,
                "the cursor is not valid for this exploration; start again without a cursor"
              )
      explored <- explore(id, edge, depth, window, offset + limit)
    yield
      val (items, exhaustive, calls) = explored
      val page = items.slice(offset, offset + limit)
      val end = offset + page.size
      val more = items.size > end && end < MaxItems
      val report = DisplayPolicy.Report()
      val rendered = page.map(_.toJson(report))
      ujson.Obj(
        "schemaVersion" -> NeighborsSchema,
        "nodeId" -> id.value,
        "edgeType" -> edge.wire,
        "depth" -> depth,
        "window" -> (if edge == EdgeType.CoauthoredWith then ujson.Str(windowText) else ujson.Null),
        "limit" -> limit,
        "items" -> ujson.Arr.from(rendered),
        "count" -> rendered.size,
        "nextCursor" -> (if more then
                           ujson.Str(
                             cursors.encode(
                               CursorState(id.value, edge.wire, depth, windowText, end)
                             )
                           )
                         else ujson.Null),
        "exhaustive" -> (exhaustive && !(items.size >= MaxItems)),
        "bounds" -> ujson.Obj(
          "maxDepth" -> cfg.maxDepth,
          "maxPageSize" -> cfg.maxPageSize,
          "maxItems" -> MaxItems,
          "maxTemplateCalls" -> MaxExpansions,
          "templateCalls" -> calls,
          "callTimeoutMillis" -> cfg.callTimeout.toMillis.toDouble
        ),
        "display" -> report.toJson(false, false, false)
      )

  /** Neighbours in deterministic order, whether the search was exhaustive, and template calls.
    * `wanted` is how many items the page needs (offset plus limit); depth-1 reads fetch one more
    * than that, so the presence of a next page is known.
    */
  private def explore(
      origin: ResearcherId,
      edge: EdgeType,
      depth: Int,
      window: TimeWindow,
      wanted: Int
  ): Either[ApiError, (Vector[Neighbor], Boolean, Int)] =
    val deadline = clock.monotonicMillis() + cfg.callTimeout.toMillis
    val firstLimit = math.min(GraphQueries.MaxLimit, if depth == 1 then wanted + 1 else MaxItems)
    edge match
      case EdgeType.Authored =>
        read(GraphQueries.works(origin, firstLimit), deadline).map { rows =>
          val items = rows.flatMap(workRow(origin, _)).toVector
          (items, rows.size < firstLimit, 1)
        }
      case _ =>
        var calls = 0
        def coauthors(of: ResearcherId, lim: Int, d: Int) =
          calls += 1
          read(GraphQueries.coauthors(of, window, lim), deadline).map { rows =>
            (rows.flatMap(coauthorRow(of, d, _)).toVector, rows.size < lim)
          }
        coauthors(origin, firstLimit, 1).flatMap { (level1, complete1) =>
          val seen = scala.collection.mutable.LinkedHashSet[String](origin.value)
          val out = scala.collection.mutable.ArrayBuffer.empty[Neighbor]
          level1.foreach(n => if seen.add(n.nodeId) then out += n)
          var exhaustive = complete1
          var frontier = out.toVector
          var d = 2
          var failure: Option[ApiError] = None
          while d <= depth && failure.isEmpty && frontier.nonEmpty do
            val next = scala.collection.mutable.ArrayBuffer.empty[Neighbor]
            val it = frontier.iterator
            while it.hasNext && failure.isEmpty do
              val f = it.next()
              if calls >= MaxExpansions || out.size >= MaxItems then exhaustive = false
              else
                ResearcherId.parse(f.nodeId).toOption.foreach { fid =>
                  coauthors(fid, PerExpansionLimit, d) match
                    case Left(e) => failure = Some(e)
                    case Right((ns, complete)) =>
                      if !complete then exhaustive = false
                      ns.foreach(n =>
                        if out.size < MaxItems && seen.add(n.nodeId) then
                          out += n
                          next += n
                        else if out.size >= MaxItems then exhaustive = false
                      )
                }
            frontier = next.toVector
            d += 1
          failure.toLeft((out.toVector, exhaustive, calls))
        }

object GraphService:
  /** Edge types a catalogue template can traverse from a researcher. */
  val Supported: Set[EdgeType] = Set(EdgeType.CoauthoredWith, EdgeType.Authored)

  /** Most neighbours collected by one exploration (all pages together). */
  val MaxItems: Int = GraphQueries.MaxLimit

  /** Most template calls of one exploration. */
  val MaxExpansions: Int = 25

  /** Neighbours read per expanded node beyond the first hop. */
  val PerExpansionLimit: Int = 50

  private val Token = "^[A-Za-z0-9_.:-]{1,128}$".r
  private val RunShape = "^run:[0-9a-f]{32}$".r
  private val EdgeShape = "^edge:[0-9a-f]{32}$".r

  def kind(e: StorageError): String = e match
    case _: StorageError.NotFound => "not found"
    case _: StorageError.MissingOrForbidden => "missing or forbidden"
    case _: StorageError.InvalidRecord => "invalid record"
    case _: StorageError.RetriesExhausted => "retries exhausted"
    case _: StorageError.ServiceFailure => "service failure"
    case _: StorageError.QueryRefused => "query refused"
    case _: StorageError.Unsupported => "unsupported request"
    case _ => "store error"

  /** One neighbour. Only IDs, numbers and (screened) titles: the templates return no names. */
  final case class Neighbor(
      nodeId: String,
      kind: String,
      depth: Int,
      edgeType: EdgeType,
      fromNodeId: String,
      edgeId: Option[String],
      numbers: Seq[(String, Double)],
      title: Option[String],
      supportingWorksPath: Option[String]
  ):
    def toJson(r: DisplayPolicy.Report): ujson.Obj =
      val t = title.map(x =>
        if scholarchain.rag.workflow.UntrustedText.looksLikeInstruction(x) then
          r.titlesHidden += 1
          DisplayPolicy.HiddenTitle
        else x
      )
      ujson.Obj(
        "nodeId" -> nodeId,
        "kind" -> kind,
        "depth" -> depth,
        "edgeType" -> edgeType.wire,
        "via" -> ujson.Obj(
          "fromNodeId" -> fromNodeId,
          "edgeId" -> edgeId.fold[ujson.Value](ujson.Null)(ujson.Str(_))
        ),
        "edge" -> ujson.Obj.from(numbers.map((k, v) => k -> ujson.Num(v))),
        "title" -> t.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "supportingWorksPath" -> supportingWorksPath.fold[ujson.Value](ujson.Null)(ujson.Str(_))
      )

  private def num(o: ujson.Obj, k: String): Option[Double] = o.value.get(k).flatMap(_.numOpt)
  private def str(o: ujson.Obj, k: String): Option[String] = o.value.get(k).flatMap(_.strOpt)

  /** A coauthor row of `GraphQueries.coauthors`; rows with a malformed ID are dropped. */
  def coauthorRow(from: ResearcherId, depth: Int, row: ujson.Obj): Option[Neighbor] =
    str(row, "coauthorId").filter(ResearcherId.parse(_).isRight).map { c =>
      Neighbor(
        c,
        "RESEARCHER",
        depth,
        EdgeType.CoauthoredWith,
        from.value,
        str(row, "edgeId").filter(EdgeShape.matches),
        Seq("jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear")
          .flatMap(k => num(row, k).map(k -> _)),
        None,
        // A logical, bucket-free path (review m8): never a raw s3:// URI.
        str(row, "supportingWorksUri").flatMap(SourcePaths.logical)
      )
    }

  /** A work row of `GraphQueries.works`; rows with a malformed ID are dropped. */
  def workRow(from: ResearcherId, row: ujson.Obj): Option[Neighbor] =
    str(row, "workId").filter(WorkId.parse(_).isRight).map { w =>
      Neighbor(
        w,
        "WORK",
        1,
        EdgeType.Authored,
        from.value,
        None,
        num(row, "year").map("year" -> _).toSeq,
        str(row, "title").map(t => scholarchain.rag.text.Text.clean(t, 300)),
        None
      )
    }
