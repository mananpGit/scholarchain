package scholarchain.tests.spark

import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.{IntegerType, StringType}
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*
import scholarchain.spark.phase6.{
  Bridges,
  CoauthorGraph,
  ConnectedComponents,
  Inputs,
  KCore,
  ShortestPaths
}

/** Requirements 6 and 7 against spark's graph jobs (test-engineer, LOCAL/FIXTURE): coauthor pairs
  * with unresolved endpoints, and empty or edgeless graphs through components, k-core, BFS and
  * bridge measures. Known-graph cases for degree, components, paths, bridges and k-core are
  * already in modules/spark (cited in the report, not repeated here).
  */
class GraphEdgeCasesSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(300, "s")

  override def beforeAll(): Unit =
    LocalSpark.session.sparkContext.setCheckpointDir(
      LocalSpark.tempDir("tests-graph-ckpt").toUri.toString
    )

  private def nodes(ids: String*) = df(schema("id" -> StringType), ids.map(Seq(_))*)
  private def edges(pairs: (String, String)*) =
    df(schema("src" -> StringType, "dst" -> StringType), pairs.map((a, b) => Seq(a, b))*)

  // ---- requirement 6: unresolved endpoints ----------------------------------------------------

  private lazy val members = df(
    schema(
      "workId" -> StringType,
      "phase5WorkClusterId" -> StringType,
      "canonicalWorkId" -> StringType
    ),
    Seq(work(1), "wcl:1", work(1)),
    Seq(work(2), "wcl:2", work(2)),
    Seq(work(3), "wcl:3", work(3))
  )
  private lazy val works = df(
    schema("workId" -> StringType, "year" -> IntegerType),
    Seq(work(1), 2018),
    Seq(work(2), 2019),
    Seq(work(3), 2020)
  )
  private lazy val mentionMap = df(
    schema("mentionId" -> StringType, "researcherId" -> StringType),
    Seq(mnt(11), res(1)),
    Seq(mnt(12), res(2)),
    Seq(mnt(21), res(1)),
    Seq(mnt(32), res(2))
  )
  private def pair(w: String, l: Int, r: Int) =
    Seq(w, "dblp", s"conf/x/$l-$r", 2019, 2, mnt(l), 0, mnt(r), 1, false, false, "run:x")
  private lazy val pairs = df(
    Inputs.PairSchema,
    pair(work(1), 11, 12), // both resolved
    pair(work(2), 21, 22), // right end unresolved
    pair(work(3), 31, 32), // left end unresolved
    pair(work(3), 41, 42) // neither end resolved
  )

  test(
    "6: a pair with an unresolved endpoint is quarantined as missing-researcher, never an edge"
  ) {
    val m = CoauthorGraph.mapPairs(pairs, mentionMap, members, works)
    assertEquals(m.pairs.count(), 1L)
    val q = rows(m.quarantine.select("leftMentionId", "rightMentionId", "quarantineReason"))
      .map(r => (r.getString(0), r.getString(1), r.getString(2)))
      .toSet
    assertEquals(
      q,
      Set(
        (mnt(21), mnt(22), "missing-researcher"),
        (mnt(31), mnt(32), "missing-researcher"),
        (mnt(41), mnt(42), "missing-researcher")
      )
    )
    val kept = rows(m.pairs.select("lowResearcherId", "highResearcherId"))
      .map(r => (r.getString(0), r.getString(1)))
    assertEquals(kept, List((res(1), res(2))))
    // Nothing quarantined reaches the edge stage.
    val e = CoauthorGraph.pairWorks(m.pairs.where(!col("isSelfPair")))
    assertEquals(e.count(), 1L)
  }

  // ---- requirement 7: empty and edgeless graphs -----------------------------------------------

  test("7: an empty graph gives empty components and coreness, converged, without error") {
    val cc = ConnectedComponents.run(nodes(), edges(), 10, 2)
    assertEquals(cc.components.count(), 0L)
    assert(cc.converged, s"iterations=${cc.iterations}")
    val kc = KCore.run(nodes(), edges(), 10, 2)
    assertEquals(kc.coreness.count(), 0L)
  }

  test("7: nodes with no edges are singleton components with degree and coreness 0") {
    val ids = Seq(res(1), res(2), res(3))
    val cc = ConnectedComponents.run(nodes(ids*), edges(), 10, 2)
    val comp = rows(cc.components.select("id", "componentId", "componentSize"))
      .map(r => r.getString(0) -> (r.getString(1), r.getLong(2)))
      .toMap
    assertEquals(comp, ids.map(i => i -> (i, 1L)).toMap)
    val kc = KCore.run(nodes(ids*), edges(), 10, 2)
    val core = rows(kc.coreness.select("id", "degree", "coreness"))
      .map(r => r.getString(0) -> (r.getInt(1), r.getInt(2)))
      .toMap
    assertEquals(core, ids.map(_ -> (0, 0)).toMap)
  }

  test("7: BFS over an edgeless graph reaches only its sources; paths to others are absent") {
    val sources = df(schema("source" -> StringType), Seq(res(1)), Seq(res(2)))
    val bfs = ShortestPaths.bfs(edges(), sources, 5, 0)
    val visited = rows(bfs.visited.select("source", "id", "dist"))
      .map(r => (r.getString(0), r.getString(1), r.getInt(2)))
      .toSet
    assertEquals(visited, Set((res(1), res(1), 0), (res(2), res(2), 0)))
    val pairsDf = df(
      schema("pairId" -> StringType, "source" -> StringType, "target" -> StringType),
      Seq("p1", res(1), res(2))
    )
    assertEquals(ShortestPaths.paths(bfs.visited, pairsDf, 5).count(), 0L)
  }

  test("7: disconnected two-node islands: a cross-island pair has no path; each island one ID") {
    val es = edges(res(1) -> res(2), res(3) -> res(4))
    val cc = ConnectedComponents.run(nodes(res(1), res(2), res(3), res(4)), es, 10, 2)
    val comp = rows(cc.components.select("id", "componentId"))
      .map(r => r.getString(0) -> r.getString(1))
      .toMap
    assertEquals(comp(res(1)), comp(res(2)))
    assertEquals(comp(res(3)), comp(res(4)))
    assertNotEquals(comp(res(1)), comp(res(3)))
    val sources = df(schema("source" -> StringType), Seq(res(1)))
    val bfs = ShortestPaths.bfs(es, sources, 5, 0)
    val pairsDf = df(
      schema("pairId" -> StringType, "source" -> StringType, "target" -> StringType),
      Seq("p1", res(1), res(4)),
      Seq("p2", res(1), res(2))
    )
    val got = rows(ShortestPaths.paths(bfs.visited, pairsDf, 5).select("pairId", "length"))
      .map(r => r.getString(0) -> r.getInt(1))
    assertEquals(got, List("p2" -> 1))
  }

  test("7: bridge measures over edgeless members are all zero, with no NaN") {
    val members = df(
      schema("id" -> StringType, "communityId" -> StringType),
      Seq(res(1), "c1"),
      Seq(res(2), "c2")
    )
    val m = rows(
      Bridges
        .measures(members, edges())
        .select("id", "degree", "crossCommunityDegree", "participationCoefficient")
    ).map(r => (r.getString(0), r.getLong(1), r.getLong(2), r.getDouble(3)))
    assertEquals(m.toSet, Set((res(1), 0L, 0L, 0.0), (res(2), 0L, 0L, 0.0)))
  }
