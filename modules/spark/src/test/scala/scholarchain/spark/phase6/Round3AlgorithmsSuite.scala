package scholarchain.spark.phase6

import org.apache.spark.sql.functions.{col, lit}
import org.apache.spark.sql.types.{DoubleType, StringType}
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

class Round3AlgorithmsSuite extends munit.FunSuite:

  override def beforeAll(): Unit =
    LocalSpark.session.sparkContext.setCheckpointDir(LocalSpark.tempDir("r3-ckpt").toUri.toString)

  private def nodes(ids: String*) = df(schema("id" -> StringType), ids.map(Seq(_))*)
  private def edges(pairs: (String, String)*) =
    df(
      schema("src" -> StringType, "dst" -> StringType, "weight" -> DoubleType),
      pairs.map((a, b) => Seq(a, b, 1.0))*
    )
  private def k4(ns: String*) = for i <- ns; j <- ns if i < j yield i -> j

  private def communities(r: Communities.Result): Map[String, String] =
    rows(r.communities.select("id", "communityId")).map(x => x.getString(0) -> x.getString(1)).toMap

  // ---- Job 6 ------------------------------------------------------------------------------------

  test("communities: two K4s joined by one edge give two communities; a singleton is its own") {
    val es = k4("a", "b", "c", "d") ++ k4("e", "f", "g", "h") :+ ("d" -> "e")
    val r =
      Communities.run(nodes("a", "b", "c", "d", "e", "f", "g", "h", "z"), edges(es*), 1.0, 30, 2)
    assertEquals(
      communities(r),
      Map(
        "a" -> "a",
        "b" -> "a",
        "c" -> "a",
        "d" -> "a",
        "e" -> "e",
        "f" -> "e",
        "g" -> "e",
        "h" -> "e",
        "z" -> "z"
      )
    )
    assert(r.converged)
    // Iteration 1 moves 7 labels (e goes to d), iteration 2 moves e back to e, iteration 3 none.
    assertEquals(r.changes, Seq(7L, 1L, 0L))
  }

  test("communities: ties go to the smallest label, and reruns are identical") {
    val r = Communities.run(nodes("y", "x"), edges("x" -> "y"), 1.0, 30, 2)
    assertEquals(communities(r), Map("x" -> "x", "y" -> "x"))
    val es = k4("a", "b", "c", "d") ++ k4("e", "f", "g", "h") :+ ("d" -> "e")
    val once = communities(
      Communities.run(nodes("a", "b", "c", "d", "e", "f", "g", "h"), edges(es*), 1.0, 30, 2)
    )
    val again = communities(
      Communities.run(
        nodes("h", "g", "f", "e", "d", "c", "b", "a").repartition(3),
        edges(es.reverse*).repartition(4),
        1.0,
        30,
        3
      )
    )
    assertEquals(again, once)
  }

  test("communities: a heavy edge does not make two nodes swap labels forever") {
    // x - y with weight 3. A fixed self vote of 1 lets each adopt the other's label every
    // iteration; the self vote scaled by the largest incident weight (3) ties, and ties go to x.
    val e = df(
      schema("src" -> StringType, "dst" -> StringType, "weight" -> DoubleType),
      Seq("x", "y", 3.0)
    )
    val r = Communities.run(nodes("x", "y"), e, 1.0, 10, 2)
    assertEquals(communities(r), Map("x" -> "x", "y" -> "x"))
    assert(r.converged)
    assertEquals(r.changes, Seq(1L, 0L))
  }

  test("iterations with repeated self-joins do not overflow Spark's size estimate") {
    // Each step joins the state with itself three times; size-only statistics multiply per join,
    // and without GraphIteration.truncate they compound across checkpoints until BigInteger
    // overflows (Round 3 full run 1 failed at iteration 26).
    import org.apache.spark.sql.functions.when
    val init = df(schema("id" -> StringType), Seq("a"), Seq("b")).withColumn("n", lit(0))
    val step: org.apache.spark.sql.DataFrame => org.apache.spark.sql.DataFrame = s =>
      s.join(s.select(col("id"), col("n").as("n2")), "id")
        .join(s.select(col("id"), col("n").as("n3")), "id")
        .join(s.select(col("id"), col("n").as("n4")), "id")
        .select(col("id"), (col("n") + 1).as("n"), (col("n") + 1 < 40).as("changed"))
    val r = GraphIteration.run(init, step, 60, 5, (_, _) => ())
    assertEquals(r.iterations, 40)
    assert(r.converged)
    assertEquals(rows(r.state.select("n")).map(_.getInt(0)).distinct, List(40))
  }

  // ---- Job 7 ------------------------------------------------------------------------------------

  private val barbell =
    k4("a", "b", "c", "d") ++ k4("e", "f", "g", "h") ++ Seq("d" -> "x", "e" -> "x")

  test("bridges by hand: x joins two K4s; participation and cross-community degree") {
    val members = df(
      schema("id" -> StringType, "communityId" -> StringType),
      Seq("a", "a"),
      Seq("b", "a"),
      Seq("c", "a"),
      Seq("d", "a"),
      Seq("x", "a"),
      Seq("e", "e"),
      Seq("f", "e"),
      Seq("g", "e"),
      Seq("h", "e")
    )
    val m = rows(
      Bridges
        .measures(members, edges(barbell*))
        .select(
          "id",
          "degree",
          "crossCommunityDegree",
          "distinctOtherCommunities",
          "participationCoefficient"
        )
    )
      .map(r => r.getString(0) -> (r.getLong(1), r.getLong(2), r.getLong(3), r.getDouble(4)))
      .toMap
    // x: k = 2, one edge to each community: P = 1 - (1/2)^2 - (1/2)^2 = 0.5.
    assertEquals(m("x"), (2L, 1L, 1L, 0.5))
    // e: k = 4 (f, g, h in e; x in a): P = 1 - (3/4)^2 - (1/4)^2 = 0.375.
    assertEquals(m("e"), (4L, 1L, 1L, 0.375))
    // d: k = 4, all neighbours (a, b, c, x) in a: P = 0.
    assertEquals(m("d"), (4L, 0L, 0L, 0.0))
    assertEquals(m("a"), (3L, 0L, 0L, 0.0))
  }

  test("bridges end to end: on the barbell the bridge node ranks first") {
    val c = Communities.run(
      nodes("a", "b", "c", "d", "e", "f", "g", "h", "x"),
      edges(barbell*),
      1.0,
      30,
      2
    )
    val members = c.communities.select("id", "communityId")
    val top = rows(
      Bridges
        .select(Bridges.measures(members, edges(barbell*)), 2, 3)
        .where(col("selected"))
        .orderBy("bridgeRank")
        .select("id")
    )
    assertEquals(top.head.getString(0), "x")
  }

  // ---- Job 5 ------------------------------------------------------------------------------------

  // s - a - t and s - b - t (two equal paths), t - u, plus a separate component p - q.
  private val pathEdges =
    Seq("s" -> "a", "a" -> "t", "s" -> "b", "b" -> "t", "t" -> "u", "p" -> "q")

  private def bfsAndPaths(es: Seq[(String, String)], pairs: Seq[(String, String, String)]) =
    val b = ShortestPaths.bfs(
      edges(es*),
      df(schema("source" -> StringType), pairs.map(p => Seq(p._2)).distinct*),
      20,
      2
    )
    val ps = df(
      schema("pairId" -> StringType, "source" -> StringType, "target" -> StringType),
      pairs.map(p => Seq(p._1, p._2, p._3))*
    )
    rows(ShortestPaths.paths(b.visited, ps, 20).select("pairId", "length", "nodes"))
      .map(r => r.getString(0) -> (r.getInt(1), r.getSeq[String](2).toList))
      .toMap

  test(
    "shortest path: known length, equal-length alternatives resolved to the smallest predecessor"
  ) {
    val got = bfsAndPaths(pathEdges, Seq(("p1", "s", "u"), ("p2", "u", "s")))
    // s-a-t-u and s-b-t-u have length 3; t's parent is min(a, b) = a.
    assertEquals(got("p1"), (3, List("s", "a", "t", "u")))
    assertEquals(got("p2"), (3, List("u", "t", "a", "s")))
  }

  test("shortest path: a cross-component pair is never reached") {
    val got = bfsAndPaths(pathEdges, Seq(("p3", "s", "q")))
    assertEquals(got.get("p3"), None)
  }

  test("a possible-same pair used as an edge is detected as a hop that is not a coauthor edge") {
    // (s, u) is a possible-same pair: not a coauthor edge. Planted into the BFS input it becomes a
    // one-hop path, and the hop check (the join the Round 3 runner uses) must flag it.
    val possibleSame = "s" -> "u"
    val coauthor = df(
      schema("src" -> StringType, "dst" -> StringType, "edgeId" -> StringType),
      // coauthor_edge stores each pair in canonical order (low < high).
      pathEdges.map((a, b) => Seq(Seq(a, b).min, Seq(a, b).max, s"e-$a-$b"))*
    )
    def nonEdgeHops(bfsEdges: Seq[(String, String)]) =
      val got = bfsAndPaths(bfsEdges, Seq(("p1", "s", "u")))
      val hops = ShortestPaths.hops(
        df(schema("pairId" -> StringType), Seq("p1"))
          .withColumn("nodes", org.apache.spark.sql.functions.array(got("p1")._2.map(lit)*))
      )
      (
        got("p1")._1,
        rows(
          ShortestPaths
            .hopEdgeIds(hops, coauthor)
            .where(org.apache.spark.sql.functions.col("edgeId").isNull)
            .select("lowResearcherId", "highResearcherId")
        ).map(r => r.getString(0) -> r.getString(1))
      )
    // Coauthor edges only: length 3 and every hop is a coauthor edge.
    assertEquals(nonEdgeHops(pathEdges), (3, Nil))
    // Possible-same pair planted as an edge: length 1, and the hop is flagged.
    assertEquals(nonEdgeHops(pathEdges :+ possibleSame), (1, List("s" -> "u")))
  }

  test("path-length estimate: mean, standard error, interpolated 90th percentile") {
    // Source x: 2 at distance 1, 2 at distance 2. Source y: 4 at distance 1.
    val e = ShortestPaths.estimate(Seq(("x", 1, 2L), ("x", 2, 2L), ("y", 1, 4L)))
    assertEqualsDouble(e.averagePathLength, 10.0 / 8, 1e-12)
    // per-source means 1.5 and 1.0: sd = 0.353553..., se = sd / sqrt(2) = 0.25
    assertEqualsDouble(e.standardError, 0.25, 1e-12)
    // F(1) = 6/8 = 0.75, F(2) = 1.0: 90th percentile = 1 + (0.9 - 0.75) / 0.25 = 1.6
    assertEqualsDouble(e.effectiveDiameter, 1.6, 1e-12)
    assertEquals(e.maxObserved, 2)
  }
