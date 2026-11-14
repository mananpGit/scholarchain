package scholarchain.er.pipeline

import scholarchain.core.ids.{Normalization, StableHash}
import scholarchain.core.model.{IdentifierType, SourceType}
import scholarchain.er.cluster.*
import scholarchain.er.io.{JsonLines, Tsv}
import scholarchain.er.policy.{PolicyConfig, ResolutionKind}

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import scala.collection.mutable

/** Dense integer IDs for record IDs: the loaded side records first (sorted), then any record met
  * only in a decision, in first-seen order. Thread-safe.
  */
final class NodeIndex(base: Seq[String]):
  private val fixed: Map[String, Int] = base.iterator.zipWithIndex.toMap
  private val extra = ConcurrentHashMap[String, Integer]()
  private val extraIds = mutable.ArrayBuffer.empty[String]

  def idx(id: String): Int =
    fixed.get(id) match
      case Some(i) => i
      case None =>
        extra
          .computeIfAbsent(
            id,
            _ =>
              extraIds.synchronized {
                extraIds += id
                Integer.valueOf(base.size + extraIds.size - 1)
              }
          )
          .intValue

  /** The index of a record ID already known, without adding it. */
  def lookup(id: String): Option[Int] =
    fixed.get(id).orElse(Option(extra.get(id)).map(_.intValue))

  private val baseIds: IndexedSeq[String] = base.toIndexedSeq
  def size: Int = base.size + extraIds.synchronized(extraIds.size)
  def id(i: Int): String =
    if i < baseIds.size then baseIds(i) else extraIds.synchronized(extraIds(i - baseIds.size))
  def extraCount: Int = extraIds.synchronized(extraIds.size)

/** One CONFLICT decision, kept to report the clusters it touches. */
final case class ConflictEdge(kind: ResolutionKind, left: String, right: String, reasons: String)

/** The resolved-entity stage: clusters from accepted decisions under the policy's cannot-link
  * rules, the resolved-entity dataset, and the cluster reports. Reads decisions and side records
  * only, never labels.
  */
object ClusterStage:
  val Buckets: Seq[(String, Int, Int)] = Seq(
    ("1", 1, 1),
    ("2", 2, 2),
    ("3-5", 3, 5),
    ("6-10", 6, 10),
    ("11-20", 11, 20),
    ("21-50", 21, 50),
    ("51-100", 51, 100),
    ("101-300", 101, 300),
    ("301-1000", 301, 1000),
    ("1001+", 1001, Int.MaxValue)
  )

  final case class Output(
      summary: ujson.Obj,
      distribution: Seq[Seq[String]],
      top: Seq[Seq[String]],
      conflicts: Seq[Seq[String]],
      clusterIdOf: String => Option[String] = _ => None
  )

  val TopColumns: Seq[String] = Seq(
    "resolution_kind",
    "rank",
    "cluster_id",
    "size",
    "size_without_constraints",
    "distinct_names",
    "top_names",
    "distinct_orcids",
    "distinct_dblp_person_keys",
    "top_dblp_person_keys",
    "sources",
    "accepted_edges_inside_by_category",
    "dblp_key_edge_share",
    "flag"
  )

  val ConflictColumns: Seq[String] = Seq(
    "resolution_kind",
    "left_record_id",
    "right_record_id",
    "reason_codes",
    "left_cluster_id",
    "left_cluster_size",
    "right_cluster_id",
    "right_cluster_size",
    "same_cluster_without_constraints"
  )

  private def intern(m: mutable.HashMap[String, Int], s: String): Int =
    m.getOrElseUpdate(s, m.size)

  def attributes(
      kind: ResolutionKind,
      nodes: NodeIndex,
      side: SideIndex,
      policy: PolicyConfig
  ): NodeAttributes =
    val n = nodes.size
    val a = NodeAttributes.empty(n)
    val codes = mutable.HashMap.empty[String, Int]
    var i = 0
    while i < n do
      val id = nodes.id(i)
      kind match
        case ResolutionKind.ResearcherIdentity =>
          side.mentionById(id).foreach { m =>
            m.orcid
              .flatMap(o => Normalization.identifier(IdentifierType.Orcid, o).toOption)
              .foreach { o =>
                a.orcid(i) = intern(codes, s"orcid:$o")
              }
            if m.source == SourceType.Dblp then
              m.homonymSuffix.foreach { s =>
                val base = m.nameTokens.mkString(" ")
                a.dblpBase(i) = intern(codes, s"dblp-base:$base")
                a.dblpKey(i) = intern(codes, s"dblp-key:$base $s")
              }
          }
        case ResolutionKind.Work =>
          side.workKeysById
            .getOrElse(id, Nil)
            .flatMap(side.workByKey)
            .flatMap(_.doi)
            .headOption
            .foreach { d =>
              if d.startsWith(policy.deterministic.arxivDoiPrefix) then
                a.arxivDoi(i) = intern(codes, s"doi:$d")
              else a.publisherDoi(i) = intern(codes, s"doi:$d")
            }
      i += 1
    a

  /** Adds a cannot-link between every member of every part and every member of every other part
    * of each blocking exact-identifier conflict group. CONFLICT decisions exist only between the
    * head part's representative and the others, so without these two non-head parts that carry
    * the same identifier would have nothing holding them apart. Record IDs not in `nodes` are
    * skipped (never added). Returns the number of links added.
    */
  def holdPartsApart(
      nodes: NodeIndex,
      edges: EdgeSet,
      conflictParts: Seq[Vector[Vector[String]]]
  ): Long =
    var added = 0L
    conflictParts.foreach { parts =>
      val idx = parts.map(_.flatMap(nodes.lookup).distinct)
      for
        i <- idx.indices
        j <- (i + 1) until idx.size
        a <- idx(i)
        b <- idx(j)
        if a != b
      do
        edges.holdApart(a, b)
        added += 1
    }
    added

  def clusterId(kind: ResolutionKind, minMember: String): String =
    val prefix = if kind == ResolutionKind.Work then "wcl" else "rcl"
    s"$prefix:${StableHash.textSha256(minMember).stripPrefix("sha256:").take(24)}"

  def run(
      kind: ResolutionKind,
      nodes: NodeIndex,
      edges: EdgeSet,
      conflicts: Seq[ConflictEdge],
      side: SideIndex,
      policy: PolicyConfig,
      datasetFile: Path,
      log: String => Unit,
      conflictParts: Seq[Vector[Vector[String]]] = Nil
  ): Output =
    val n = nodes.size
    val decisionCannotLinks = edges.cannotA.length.toLong
    val partLinks = holdPartsApart(nodes, edges, conflictParts)
    val c =
      ConstrainedClustering.run(edges, n, attributes(kind, nodes, side, policy), policy.clustering)
    log(s"clusters ${kind.wire}: $n nodes, ${c.unionsApplied} unions, blocked ${c.blocked}")

    // Smallest member ID per cluster -> stable cluster ID.
    val minMember = new Array[String](n)
    var i = 0
    while i < n do
      val r = c.root(i)
      val id = nodes.id(i)
      if minMember(r) == null || id < minMember(r) then minMember(r) = id
      i += 1
    def cid(node: Int) = clusterId(kind, minMember(c.root(node)))

    // Resolved-entity dataset (gzip TSV), sorted by cluster ID then member.
    val rows = mutable.ArrayBuffer.empty[(String, String, Seq[String])]
    i = 0
    while i < n do
      val id = nodes.id(i)
      val size = c.size(c.root(i)).toString
      kind match
        case ResolutionKind.ResearcherIdentity =>
          val m = side.mentionById(id)
          rows += ((
            cid(i),
            id,
            Seq(cid(i), size, id) ++ m.fold(Seq("", "", "", "", ""))(x =>
              Seq(
                x.source.wire,
                x.sourceWorkKey,
                x.position.toString,
                x.rawName,
                x.orcid.getOrElse("")
              )
            )
          ))
        case ResolutionKind.Work =>
          val keys = side.workKeysById.getOrElse(id, Nil)
          if keys.isEmpty then rows += ((cid(i), id, Seq(cid(i), size, id, "", "", "", "")))
          keys.flatMap(side.workByKey).foreach { w =>
            rows += ((
              cid(i),
              s"$id|${w.source.wire}|${w.sourceWorkKey}",
              Seq(
                cid(i),
                size,
                id,
                w.source.wire,
                w.sourceWorkKey,
                w.doi.getOrElse(""),
                w.title
              )
            ))
          }
      i += 1
    val header = kind match
      case ResolutionKind.ResearcherIdentity =>
        Seq(
          "cluster_id",
          "cluster_size",
          "mention_id",
          "source",
          "source_work_key",
          "position",
          "raw_name",
          "orcid"
        )
      case ResolutionKind.Work =>
        Seq(
          "cluster_id",
          "cluster_size_work_ids",
          "work_id",
          "source",
          "source_work_key",
          "doi",
          "title"
        )
    JsonLines.writeLines(
      datasetFile,
      Tsv.row(header) +: rows.sortBy(r => (r._1, r._2)).map(r => Tsv.row(r._3))
    )

    // Size distribution, constrained and unconstrained.
    val sizes = (0 until n).filter(j => c.root(j) == j).map(c.size(_))
    val usizes = (0 until n).filter(j => c.unconstrainedRoot(j) == j).map(c.unconstrainedSize(_))
    val distribution = Buckets.map { (label, lo, hi) =>
      val in = sizes.filter(s => s >= lo && s <= hi)
      val uin = usizes.filter(s => s >= lo && s <= hi)
      Seq(
        kind.wire,
        label,
        in.size.toString,
        in.map(_.toLong).sum.toString,
        uin.size.toString,
        uin.map(_.toLong).sum.toString
      )
    }

    // Top 20 clusters.
    val topRoots =
      (0 until n).filter(j => c.root(j) == j).sortBy(r => (-c.size(r), minMember(r))).take(20)
    val topSet = topRoots.toSet
    val members = mutable.HashMap.empty[Int, mutable.ArrayBuffer[Int]]
    i = 0
    while i < n do
      if topSet(c.root(i)) then members.getOrElseUpdate(c.root(i), mutable.ArrayBuffer.empty) += i
      i += 1
    val giant = policy.clustering.giantClusterMentions
    val top = topRoots.zipWithIndex.map { (r, rank) =>
      val ms = members(r).toSeq
      val within =
        Option(c.acceptedWithinCluster(r)).getOrElse(new Array[Long](EdgeCategory.values.length))
      val totalWithin = within.sum
      val dblpShare = if totalWithin == 0 then 0.0
      else within(EdgeCategory.DblpKey.ordinal).toDouble / totalWithin
      val usize = ms.map(m => c.unconstrainedSize(c.unconstrainedRoot(m))).max
      val (names, orcids, keys, sources) = kind match
        case ResolutionKind.ResearcherIdentity =>
          val sides = ms.flatMap(m => side.mentionById(nodes.id(m)))
          (
            sides.map(_.rawName),
            sides.flatMap(_.orcid).distinct.size,
            sides.filter(_.source == SourceType.Dblp).flatMap(_.sourceAuthorKey),
            sides.map(_.source.wire)
          )
        case ResolutionKind.Work =>
          val ws =
            ms.flatMap(m => side.workKeysById.getOrElse(nodes.id(m), Nil).flatMap(side.workByKey))
          (ws.map(_.title), 0, Seq.empty[String], ws.map(_.source.wire))
      def topOf(xs: Seq[String], k: Int) =
        xs.groupMapReduce(identity)(_ => 1)(_ + _)
          .toSeq
          .sortBy((s, n) => (-n, s))
          .take(k)
          .map((s, n) => s"$s ($n)")
          .mkString("; ")
      val flag =
        if kind == ResolutionKind.ResearcherIdentity && ms.size > giant then
          if dblpShare >= 0.5 then
            s"GIANT (> $giant mentions): likely over-merging from DBLP person-key accepts; review"
          else s"GIANT (> $giant mentions): review"
        else if orcids > 1 then "several ORCIDs in one cluster"
        else ""
      Seq(
        kind.wire,
        (rank + 1).toString,
        clusterId(kind, minMember(r)),
        c.size(r).toString,
        usize.toString,
        names.distinct.size.toString,
        topOf(names, 3),
        orcids.toString,
        keys.distinct.size.toString,
        topOf(keys, 3),
        topOf(sources, 4),
        EdgeCategory.values.map(e => s"${e.wire}=${within(e.ordinal)}").mkString(";"),
        f"$dblpShare%.3f",
        flag
      )
    }

    // Clusters touched by a CONFLICT decision.
    val conflictRows = conflicts.filter(_.kind == kind).sortBy(e => (e.left, e.right)).map { e =>
      val a = nodes.idx(e.left)
      val b = nodes.idx(e.right)
      Seq(
        kind.wire,
        e.left,
        e.right,
        e.reasons,
        cid(a),
        c.size(c.root(a)).toString,
        cid(b),
        c.size(c.root(b)).toString,
        (c.unconstrainedRoot(a) == c.unconstrainedRoot(b)).toString
      )
    }
    val conflictClusters = conflictRows.flatMap(r => Seq(r(4), r(6))).distinct.size

    def num(x: Long) = ujson.Num(x.toDouble)
    val largest = sizes.maxOption.getOrElse(0)
    val giantCount = sizes.count(_ > giant)
    val summary = ujson.Obj(
      "nodes" -> num(n.toLong),
      "nodesSeenOnlyInDecisions" -> num(nodes.extraCount.toLong),
      "acceptedEdges" -> num(edges.acceptedA.length.toLong),
      "cannotLinkEdges" -> num(decisionCannotLinks),
      "exactConflictGroupsHeldApart" -> num(conflictParts.size.toLong),
      "exactConflictPartCannotLinks" -> num(partLinks),
      "unionsApplied" -> num(c.unionsApplied),
      "unionsBlocked" -> ujson.Obj.from(
        BlockReason.values.toSeq.map(b => b.wire -> num(c.blocked.getOrElse(b, 0L)))
      ),
      "clusters" -> num(sizes.size.toLong),
      "singletons" -> num(sizes.count(_ == 1).toLong),
      "clustersOfTwoOrMore" -> num(sizes.count(_ >= 2).toLong),
      "largestCluster" -> num(largest.toLong),
      "largestClusterWithoutConstraints" -> num(usizes.maxOption.getOrElse(0).toLong),
      "clustersAboveGiantThreshold" -> num(giantCount.toLong),
      "giantThreshold" -> num(giant.toLong),
      "conflictDecisions" -> num(conflictRows.size.toLong),
      "clustersTouchedByConflictDecisions" -> num(conflictClusters.toLong),
      "conflictPairsInOneClusterWithoutConstraints" -> num(
        conflictRows.count(_(8) == "true").toLong
      ),
      "conflictPairsInOneClusterWithConstraints" -> num(
        conflictRows.count(r => r(4) == r(6)).toLong
      )
    )
    Output(
      summary,
      distribution,
      top,
      conflictRows,
      id => nodes.lookup(id).filter(_ < n).map(cid)
    )
