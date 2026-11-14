package scholarchain.er

import scholarchain.er.cluster.*
import scholarchain.er.policy.ClusterRules

/** Cluster formation under cannot-link constraints. Synthetic graphs; nothing here is gold. */
class ConstrainedClusteringSuite extends munit.FunSuite:
  val on = ClusterRules(true, true, true, true, 300)
  val off = ClusterRules()

  def edges(accepted: Seq[(Int, Int, Int)], cannot: Seq[(Int, Int)]): EdgeSet =
    val e = EdgeSet()
    accepted.foreach((a, b, path) => e.accept(a, b, path, 0.9, EdgeCategory.Probabilistic))
    cannot.foreach((a, b) => e.cannot(a, b))
    e

  test("a rejected pair is never merged through a chain of accepted edges") {
    // 0-1 accepted, 1-2 accepted, but 0-2 rejected: the second union must be refused.
    val e = edges(Seq((0, 1, 3), (1, 2, 3)), Seq((0, 2)))
    val c = ConstrainedClustering.run(e, 3, NodeAttributes.empty(3), on)
    assertNotEquals(c.root(0), c.root(2))
    assertEquals(c.root(0), c.root(1))
    assertEquals(c.blocked(BlockReason.Decision), 1L)
    // Without constraints the chain merges all three.
    assertEquals(c.unconstrainedRoot(0), c.unconstrainedRoot(2))
    val free = ConstrainedClustering.run(
      edges(Seq((0, 1, 3), (1, 2, 3)), Seq((0, 2))),
      3,
      NodeAttributes.empty(3),
      off
    )
    assertEquals(free.root(0), free.root(2))
  }

  test("exact-id edges are applied first, so a weaker edge cannot pre-empt them") {
    // 1-2 probabilistic and 0-1 exact; 0-2 rejected. Exact first: {0,1}, then 1-2 is refused.
    val e = edges(Seq((1, 2, 3), (0, 1, 1)), Seq((0, 2)))
    val c = ConstrainedClustering.run(e, 3, NodeAttributes.empty(3), on)
    assertEquals(c.root(0), c.root(1))
    assertNotEquals(c.root(1), c.root(2))
  }

  test("clusters with different ORCIDs are never merged") {
    val a = NodeAttributes.empty(4)
    a.orcid(0) = 1
    a.orcid(3) = 2
    val c = ConstrainedClustering.run(edges(Seq((0, 1, 3), (1, 2, 3), (2, 3, 3)), Nil), 4, a, on)
    assertNotEquals(c.root(0), c.root(3))
    assertEquals(c.blocked(BlockReason.Orcid), 1L)
  }

  test("DBLP keys with one base name and different homonym suffixes are never merged") {
    val a = NodeAttributes.empty(3)
    a.dblpBase(0) = 7; a.dblpKey(0) = 70
    a.dblpBase(2) = 7; a.dblpKey(2) = 71
    val c = ConstrainedClustering.run(edges(Seq((0, 1, 2), (1, 2, 2)), Nil), 3, a, on)
    assertNotEquals(c.root(0), c.root(2))
    assertEquals(c.blocked(BlockReason.DblpSuffix), 1L)
  }

  test("works with different publisher DOIs are never merged; an arXiv DOI may join one") {
    val a = NodeAttributes.empty(3)
    a.publisherDoi(0) = 1
    a.arxivDoi(1) = 2
    a.publisherDoi(2) = 3
    val c = ConstrainedClustering.run(edges(Seq((0, 1, 2), (1, 2, 2)), Nil), 3, a, on)
    assertEquals(c.root(0), c.root(1))
    assertNotEquals(c.root(1), c.root(2))
    assertEquals(c.blocked(BlockReason.PublisherDoi), 1L)
  }

  test("sizes, edge categories inside clusters, and determinism") {
    val e = EdgeSet()
    e.accept(0, 1, 2, 0.97, EdgeCategory.DblpKey)
    e.accept(1, 2, 2, 0.97, EdgeCategory.DblpKey)
    e.accept(3, 4, 1, 1.0, EdgeCategory.ExactId)
    val c = ConstrainedClustering.run(e, 6, NodeAttributes.empty(6), on)
    assertEquals(c.size(c.root(0)), 3)
    assertEquals(c.clusterCount, 3)
    assertEquals(c.acceptedWithinCluster(c.root(0))(EdgeCategory.DblpKey.ordinal), 2L)
    val again = ConstrainedClustering.run(e, 6, NodeAttributes.empty(6), on)
    assertEquals(again.root.toSeq, c.root.toSeq)
  }

  test("concatenated edge sets keep priority order across workers") {
    val w1 = edges(Seq((1, 2, 3)), Seq((0, 2)))
    val w2 = edges(Seq((0, 1, 1)), Nil)
    val all = EdgeSet()
    all.appendAll(w1)
    all.appendAll(w2)
    val c = ConstrainedClustering.run(all, 3, NodeAttributes.empty(3), on)
    assertEquals(c.root(0), c.root(1))
    assertNotEquals(c.root(1), c.root(2))
  }

  test("M1: every pair of parts of a three-part blocking group is held apart in clustering") {
    import scholarchain.core.model.*
    import scholarchain.er.exact.ExactIdResolution
    import scholarchain.er.pipeline.{ClusterStage, NodeIndex}
    import ErFixtures.*
    val prov = provenance("J04b-ExactIdentifierJoin", "dblp+openalex")
    val orcid = "0000-0002-9781-948X"
    val d1 = mentionRef(SourceType.Dblp, "conf/sigir/A20", 0)
    val d2 = mentionRef(SourceType.Dblp, "conf/sigir/B21", 0)
    val o1 = mentionRef(SourceType.OpenAlex, "W4292718557", 0)
    val o2 = mentionRef(SourceType.OpenAlex, "W7133816629", 0)
    // Kind B: core {d1, d2} plus two OpenAlex parts with different author IDs (three parts).
    val g = ExactIdentifierMatch
      .create(
        MatchEntityKind.Researcher,
        IdentifierType.Orcid,
        orcid,
        Seq(d1, d2, o1, o2),
        Seq(
          IdentifierClaim(IdentifierType.OpenAlex, "A5010558184", o1),
          IdentifierClaim(IdentifierType.OpenAlex, "A5140884227", o2)
        ),
        prov
      )
      .orFail
    val r = ExactIdResolution(Seq(g), "er-policy-v2", sameRecordRule = true)
    assertEquals(r.blockingParts.size, 1)
    assertEquals(r.blockingParts.head._2.size, 3)
    // CONFLICT decisions exist only from the head part's representative: none between o1 and o2.
    val conflictPairs = r.pairs
      .filter(_.outcome == scholarchain.core.model.MatchOutcome.Conflict)
      .map(p => Set(p.left.recordId.value, p.right.recordId.value))
    assertEquals(conflictPairs.size, 2)
    assert(!conflictPairs.contains(Set(o1.recordId.value, o2.recordId.value)))
    def build(holdParts: Boolean) =
      val nodes = NodeIndex(Seq(d1, d2, o1, o2).map(_.recordId.value).sorted)
      def ix(x: RecordRef) = nodes.idx(x.recordId.value)
      val e = EdgeSet()
      r.pairs.foreach { p =>
        p.outcome match
          case MatchOutcome.Accepted =>
            e.accept(ix(p.left), ix(p.right), 1, 1.0, EdgeCategory.ExactId)
          case MatchOutcome.Rejected | MatchOutcome.Conflict => e.cannot(ix(p.left), ix(p.right))
          case MatchOutcome.Unresolved => ()
      }
      // A later probabilistic accept between the two non-head parts (same ORCID on both, so the
      // ORCID constraint cannot hold them apart).
      e.accept(ix(o1), ix(o2), 3, 0.95, EdgeCategory.Probabilistic)
      val added =
        if holdParts then ClusterStage.holdPartsApart(nodes, e, r.blockingParts.map(_._2)) else 0L
      val a = NodeAttributes.empty(nodes.size)
      (0 until nodes.size).foreach(i => a.orcid(i) = 1)
      (ConstrainedClustering.run(e, nodes.size, a, on), ix(o1), ix(o2), ix(d1), added)
    val (c, i1, i2, id1, added) = build(holdParts = true)
    assertEquals(added, 5L) // core (2) x o1, core (2) x o2, o1 x o2
    assertNotEquals(c.root(i1), c.root(i2))
    assertNotEquals(c.root(i1), c.root(id1))
    assertEquals(c.blocked(BlockReason.ExactConflictPart), 1L)
    // Without the part constraints the two non-head parts merge.
    val (u, u1, u2, _, _) = build(holdParts = false)
    assertEquals(u.root(u1), u.root(u2))
  }
