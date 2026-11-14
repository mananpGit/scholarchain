package scholarchain.er.cluster

import scholarchain.er.policy.ClusterRules

import scala.collection.mutable

/** Per-node attributes that constrain merges, as dense codes (`-1` = none).
  *
  *   - `orcid`: the mention's ORCID.
  *   - `dblpBase` / `dblpKey`: for a DBLP mention whose person key carries a homonym suffix, the
  *     code of the base name and of the full key.
  *   - `publisherDoi` / `arxivDoi`: for a work node, its non-arXiv DOI or its arXiv DOI.
  */
final case class NodeAttributes(
    orcid: Array[Int],
    dblpBase: Array[Int],
    dblpKey: Array[Int],
    publisherDoi: Array[Int],
    arxivDoi: Array[Int]
)

object NodeAttributes:
  def empty(n: Int): NodeAttributes =
    def none = Array.fill(n)(-1)
    NodeAttributes(none, none, none, none, none)

/** An accepted edge category, for explaining clusters. */
enum EdgeCategory(val wire: String):
  case ExactId extends EdgeCategory("exact-id")
  case DblpKey extends EdgeCategory("deterministic-dblp-person-key")
  case Deterministic extends EdgeCategory("deterministic-other")
  case Probabilistic extends EdgeCategory("probabilistic")
  case Llm extends EdgeCategory("llm-adjudicated")

/** Accepted and cannot-link edges over dense node IDs, collected by one thread. Unions are applied
  * in priority order: path order, then higher confidence, then input order (several sets are
  * concatenated in a fixed order with [[appendAll]]).
  */
final class EdgeSet:
  val acceptedA = mutable.ArrayBuilder.make[Int]
  val acceptedB = mutable.ArrayBuilder.make[Int]
  val acceptedRank = mutable.ArrayBuilder.make[Int]
  val acceptedCategory = mutable.ArrayBuilder.make[Byte]
  val cannotA = mutable.ArrayBuilder.make[Int]
  val cannotB = mutable.ArrayBuilder.make[Int]

  /** Cannot-links between parts of a blocking exact-identifier conflict group (not decisions). */
  val partA = mutable.ArrayBuilder.make[Int]
  val partB = mutable.ArrayBuilder.make[Int]

  def accept(a: Int, b: Int, pathOrder: Int, confidence: Double, c: EdgeCategory): Unit =
    val conf = math.max(0.0, math.min(1.0, confidence))
    val bucket = 65535 - math.round(conf * 65535.0).toInt
    acceptedA += a
    acceptedB += b
    acceptedRank += (pathOrder << 16) | bucket
    acceptedCategory += c.ordinal.toByte

  def cannot(a: Int, b: Int): Unit =
    cannotA += a
    cannotB += b

  /** Holds two members of different parts of one blocking conflict group apart. */
  def holdApart(a: Int, b: Int): Unit =
    partA += a
    partB += b

  def appendAll(o: EdgeSet): Unit =
    acceptedA ++= o.acceptedA.result()
    acceptedB ++= o.acceptedB.result()
    acceptedRank ++= o.acceptedRank.result()
    acceptedCategory ++= o.acceptedCategory.result()
    cannotA ++= o.cannotA.result()
    cannotB ++= o.cannotB.result()
    partA ++= o.partA.result()
    partB ++= o.partB.result()

/** Why a union was refused. */
enum BlockReason(val wire: String):
  case Decision extends BlockReason("rejected-or-conflict-decision")
  case Orcid extends BlockReason("orcid-differs")
  case DblpSuffix extends BlockReason("dblp-homonym-suffix-differs")
  case PublisherDoi extends BlockReason("publisher-doi-differs")
  case ArxivDoi extends BlockReason("arxiv-doi-differs")
  case ExactConflictPart extends BlockReason("exact-conflict-parts-held-apart")

/** The clusters of one resolution kind. `root(i)` is the cluster representative of node `i`. */
final case class Clusters(
    root: Array[Int],
    size: Array[Int],
    unionsApplied: Long,
    blocked: Map[BlockReason, Long],
    unconstrainedRoot: Array[Int],
    unconstrainedSize: Array[Int],
    acceptedWithinCluster: Array[Array[Long]]
):
  def clusterCount: Int = root.indices.count(i => root(i) == i)

/** Cluster formation from accepted pairs with cannot-link constraints (er-policy-v2).
  *
  * Accepted edges are applied in priority order (exact-id first, then deterministic, probabilistic,
  * and LLM; within a path by confidence) to a union-find. Before each union the two clusters are
  * checked against every constraint the policy switches on:
  *
  *   - a REJECTED or CONFLICT decision between any member of one cluster and any member of the
  *     other (the smaller cluster's members' cannot-link lists are scanned);
  *   - different ORCIDs; DBLP person keys with one base name and different homonym suffixes;
  *   - for works, different non-arXiv DOIs or different arXiv DOIs;
  *   - members of different parts of one blocking exact-identifier conflict group (every pair of
  *     parts, not only the head part against the others), under the same switch as decisions.
  *
  * A refused union is counted by reason and leaves both clusters unchanged, so a blocked pair never
  * ends in one cluster through any chain of accepted edges. The same edges are also applied with no
  * constraint, for comparison. Pure and deterministic for a given edge order.
  */
object ConstrainedClustering:
  /** Compressed adjacency of undirected edges `(xs(i), ys(i))` over `n` nodes: offsets, targets. */
  private def csr(xs: Array[Int], ys: Array[Int], n: Int): (Array[Int], Array[Int]) =
    val deg = new Array[Int](n + 1)
    var i = 0
    while i < xs.length do
      deg(xs(i)) += 1
      deg(ys(i)) += 1
      i += 1
    val off = new Array[Int](n + 1)
    var s = 0
    i = 0
    while i < n do
      off(i) = s
      s += deg(i)
      i += 1
    off(n) = s
    val adj = new Array[Int](s)
    val fill = off.clone()
    i = 0
    while i < xs.length do
      adj(fill(xs(i))) = ys(i)
      fill(xs(i)) += 1
      adj(fill(ys(i))) = xs(i)
      fill(ys(i)) += 1
      i += 1
    (off, adj)

  def run(edges: EdgeSet, n: Int, attrs: NodeAttributes, rules: ClusterRules): Clusters =
    val aA = edges.acceptedA.result()
    val aB = edges.acceptedB.result()
    val ranks = edges.acceptedRank.result()
    val keys = Array.tabulate(ranks.length)(j => (ranks(j).toLong << 32) | j.toLong)
    val cats = edges.acceptedCategory.result()
    // Cannot-link adjacency (CSR), both directions: decisions, and exact-conflict parts.
    val (off, adj) = csr(edges.cannotA.result(), edges.cannotB.result(), n)
    val (poff, padj) = csr(edges.partA.result(), edges.partB.result(), n)
    var i = 0

    val parent = Array.tabulate(n)(identity)
    val size = Array.fill(n)(1)
    val next = Array.fill(n)(-1)
    val tail = Array.tabulate(n)(identity)
    val orcid = attrs.orcid.clone()
    val pubDoi = attrs.publisherDoi.clone()
    val arxivDoi = attrs.arxivDoi.clone()
    val dblp = new Array[Map[Int, Int]](n)
    i = 0
    while i < n do
      if attrs.dblpKey(i) >= 0 then dblp(i) = Map(attrs.dblpBase(i) -> attrs.dblpKey(i))
      i += 1

    def find(x0: Int): Int =
      var x = x0
      while parent(x) != x do
        parent(x) = parent(parent(x))
        x = parent(x)
      x

    def differs(x: Int, y: Int): Boolean = x >= 0 && y >= 0 && x != y

    def blockedBy(ra: Int, rb: Int): Option[BlockReason] =
      if rules.orcidCannotLink && differs(orcid(ra), orcid(rb)) then Some(BlockReason.Orcid)
      else if rules.publisherDoiCannotLink && differs(pubDoi(ra), pubDoi(rb)) then
        Some(BlockReason.PublisherDoi)
      else if rules.publisherDoiCannotLink && differs(arxivDoi(ra), arxivDoi(rb)) then
        Some(BlockReason.ArxivDoi)
      else if rules.dblpSuffixCannotLink && dblp(ra) != null && dblp(rb) != null &&
        dblp(ra).exists((base, key) => dblp(rb).get(base).exists(_ != key))
      then Some(BlockReason.DblpSuffix)
      // Note (code review, finding 6; documentation only, no behaviour change). The exact-conflict
      // part cannot-links (M1: the parts of a blocking exact-identifier conflict group are held
      // apart) share the `decisionCannotLink` switch with the decision cannot-links. A policy with
      // that switch off therefore also disables the M1 protection. Also, this greedy union-find is
      // not strictly monotonic under added constraints: a new cannot-link can refuse an early
      // union and so change which later unions are tried and applied, giving other clusters, not
      // only a split of the old ones. Neither occurred in the Phase 5 bounded run: er-policy-v2
      // sets `decisionCannotLink` to true, `exact-conflict-parts-held-apart` was counted 0 times,
      // and the clusters were byte-identical before and after M1 (repair-03.md).
      else if rules.decisionCannotLink then
        if linked(ra, rb, off, adj) then Some(BlockReason.Decision)
        else if linked(ra, rb, poff, padj) then Some(BlockReason.ExactConflictPart)
        else None
      else None

    // Whether any member of the smaller cluster has a cannot-link into the other cluster.
    def linked(ra: Int, rb: Int, o: Array[Int], a: Array[Int]): Boolean =
      if a.isEmpty then false
      else
        val (small, other) = if size(ra) <= size(rb) then (ra, rb) else (rb, ra)
        var m = small
        var hit = false
        while m >= 0 && !hit do
          var k = o(m)
          while k < o(m + 1) && !hit do
            if find(a(k)) == other then hit = true
            k += 1
          m = next(m)
        hit

    def link(ra: Int, rb: Int): Unit =
      val (keep, drop) = if size(ra) >= size(rb) then (ra, rb) else (rb, ra)
      parent(drop) = keep
      next(tail(keep)) = drop
      tail(keep) = tail(drop)
      size(keep) += size(drop)
      if orcid(keep) < 0 then orcid(keep) = orcid(drop)
      if pubDoi(keep) < 0 then pubDoi(keep) = pubDoi(drop)
      if arxivDoi(keep) < 0 then arxivDoi(keep) = arxivDoi(drop)
      if dblp(drop) != null then
        dblp(keep) = if dblp(keep) == null then dblp(drop) else dblp(keep) ++ dblp(drop)

    java.util.Arrays.sort(keys)
    val order = keys.map(k => (k & 0xffffffffL).toInt)
    val blocked = mutable.HashMap.empty[BlockReason, Long]
    // Clusters only grow, so a refused root pair stays refused while both roots are unchanged.
    val refused = mutable.HashMap.empty[Long, BlockReason]
    var applied = 0L
    order.foreach { j =>
      val ra = find(aA(j))
      val rb = find(aB(j))
      if ra != rb then
        val pk = (math.min(ra, rb).toLong << 32) | math.max(ra, rb).toLong
        refused.get(pk).orElse(blockedBy(ra, rb)) match
          case Some(reason) =>
            refused(pk) = reason
            blocked(reason) = blocked.getOrElse(reason, 0L) + 1
          case None =>
            link(ra, rb)
            applied += 1
    }
    val root = Array.tabulate(n)(find)

    // The same edges with no constraint.
    val up = Array.tabulate(n)(identity)
    def ufind(x0: Int): Int =
      var x = x0
      while up(x) != x do
        up(x) = up(up(x))
        x = up(x)
      x
    order.foreach { j =>
      val ra = ufind(aA(j))
      val rb = ufind(aB(j))
      if ra != rb then up(math.max(ra, rb)) = math.min(ra, rb)
    }
    val uroot = Array.tabulate(n)(ufind)
    val usize = new Array[Int](n)
    uroot.foreach(r => usize(r) += 1)
    val csize = new Array[Int](n)
    root.foreach(r => csize(r) += 1)

    // Accepted edges inside each cluster, by category (for explaining the largest clusters).
    val perRoot = mutable.HashMap.empty[Int, Array[Long]]
    var j = 0
    while j < aA.length do
      val r = root(aA(j))
      if r == root(aB(j)) then
        val counts = perRoot.getOrElseUpdate(r, new Array[Long](EdgeCategory.values.length))
        counts(cats(j)) += 1
      j += 1
    val withinByRoot = Array.tabulate(n)(r => perRoot.getOrElse(r, null))
    Clusters(root, csize, applied, blocked.toMap, uroot, usize, withinByRoot)
