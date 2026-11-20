package scholarchain.rag.smoke

import com.typesafe.config.{Config, ConfigFactory}
import scholarchain.core.ids.StableRef
import scholarchain.core.model.{TimeWindow, VectorDocumentType}

import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Who the query is about: a full stable ID, or a printed prefix the human resolves first. */
enum Anchor:
  case Exact(id: StableRef)
  case Prefix(prefix: String)

enum SmokeKind(val wire: String):
  case SelfRetrieval extends SmokeKind("self-retrieval")
  case AnchoredNeighbour extends SmokeKind("anchored-neighbour")

/** How the expected neighbour of an anchored query is found at run time. */
enum Resolve(val wire: String):
  case CommunityOfAnchor extends Resolve("community-of-anchor")
  case TopicOfAnchor extends Resolve("topic-of-anchor")

final case class LiveSmokeQuery(
    id: String,
    kind: SmokeKind,
    anchorIndex: VectorDocumentType,
    index: VectorDocumentType,
    window: TimeWindow,
    anchor: Anchor,
    resolve: Option[Resolve],
    maxRank: Int,
    confirmInSubset: Boolean,
    evidence: String
)

final case class LiveSmokeSpec(format: String, topK: Int, queries: Seq[LiveSmokeQuery])

/** Loads and validates the live smoke-query data (`live-smoke-queries.conf` on the classpath). */
object LiveSmokeSpec:
  val Resource: String = "scholarchain/rag/smoke/live-smoke-queries.conf"
  val Format: String = "live-smoke.v1"
  private val PrefixRule = "^(res|work|topic|inst):[0-9a-f]{8,31}$".r
  private val WindowRule = "^([0-9]{4})-([0-9]{4})$".r

  def load(): Either[List[String], LiveSmokeSpec] =
    Try(ConfigFactory.parseResources(getClass.getClassLoader, Resource).resolve()).toEither.left
      .map(e => List(s"cannot read $Resource: ${e.getClass.getSimpleName}"))
      .flatMap(from)

  def from(root: Config): Either[List[String], LiveSmokeSpec] =
    Try {
      val c = root.getConfig("live-smoke")
      val format = c.getString("format")
      val topK = c.getInt("top-k")
      val parsed =
        c.getConfigList("queries").asScala.toSeq.zipWithIndex.map((q, i) => query(q, i, topK))
      val errors =
        (if format != Format then List(s"format must be $Format") else Nil) ++
          (if topK < 1 || topK > 100 then List("top-k must be in 1..100") else Nil) ++
          parsed.flatMap(_.left.toSeq.flatten)
      val qs = parsed.flatMap(_.toOption)
      val dupes = qs.groupBy(_.id).collect { case (id, xs) if xs.size > 1 => s"duplicate id $id" }
      if errors.nonEmpty || dupes.nonEmpty then Left(errors ++ dupes.toList.sorted)
      else Right(LiveSmokeSpec(format, topK, qs))
    }.toEither.left.map(e => List(s"malformed spec: ${e.getClass.getSimpleName}")).flatten

  private def query(q: Config, i: Int, topK: Int): Either[List[String], LiveSmokeQuery] =
    def opt(path: String): Option[String] = Option.when(q.hasPath(path))(q.getString(path))
    val id = opt("id").getOrElse(s"#$i")
    def err(msg: String) = s"$id: $msg"
    val kind = opt("kind").flatMap(k => SmokeKind.values.find(_.wire == k))
    def docType(path: String) = opt(path).flatMap(w => VectorDocumentType.all.find(_.wire == w))
    val index = docType("index")
    val anchorIndex = if q.hasPath("anchor-index") then docType("anchor-index") else index
    val window = opt("window")
      .collect { case WindowRule(s, e) => TimeWindow(s.toInt, e.toInt) }
      .filter(w => TimeWindow.check(w).isEmpty)
    val anchor: Either[String, Anchor] = (opt("anchor"), opt("anchor-prefix")) match
      case (Some(a), None) => StableRef.parse(a).left.map(_.toString).map(Anchor.Exact(_))
      case (None, Some(p)) if PrefixRule.matches(p) => Right(Anchor.Prefix(p))
      case (None, Some(p)) => Left(s"anchor-prefix $p is not <kind>:<8 to 31 hex>")
      case _ => Left("exactly one of anchor and anchor-prefix is required")
    val resolve =
      opt("resolve").map(r => Resolve.values.find(_.wire == r).toRight(s"unknown resolve $r"))
    val maxRank = Try(q.getInt("max-rank")).toOption
    val evidence = opt("evidence").map(_.trim).filter(_.startsWith("docs/"))
    val errors = List(
      kind.fold(Some(err("kind must be self-retrieval or anchored-neighbour")))(_ => None),
      index.fold(Some(err("index must be a vector document type")))(_ => None),
      anchorIndex.fold(Some(err("anchor-index must be a vector document type")))(_ => None),
      window.fold(Some(err("window must be YYYY-YYYY with start <= end")))(_ => None),
      anchor.left.toOption.map(err),
      resolve.flatMap(_.left.toOption).map(err),
      maxRank
        .filter(r => r >= 1 && r <= topK)
        .fold(Some(err(s"max-rank must be in 1..$topK")))(_ => None),
      evidence.fold(Some(err("evidence must cite a repository path under docs/")))(_ => None),
      (kind, resolve) match
        case (Some(SmokeKind.AnchoredNeighbour), None) =>
          Some(err("anchored-neighbour needs resolve"))
        case (Some(SmokeKind.SelfRetrieval), Some(_)) =>
          Some(err("self-retrieval takes no resolve"))
        case (Some(SmokeKind.SelfRetrieval), _) if anchorIndex != index =>
          Some(err("self-retrieval queries its own index"))
        case _ => None
    ).flatten
    if errors.nonEmpty then Left(errors)
    else
      Right(
        LiveSmokeQuery(
          id,
          kind.get,
          anchorIndex.get,
          index.get,
          window.get,
          anchor.toOption.get,
          resolve.flatMap(_.toOption),
          maxRank.get,
          q.hasPath("confirm-in-subset") && q.getBoolean("confirm-in-subset"),
          evidence.get
        )
      )
