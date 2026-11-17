package scholarchain.spark.phase6

import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.{IntegerType, StringType}
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

class GraphAlgorithmsSuite extends munit.FunSuite:

  override def beforeAll(): Unit =
    LocalSpark.session.sparkContext.setCheckpointDir(
      LocalSpark.tempDir("graph-ckpt").toUri.toString
    )

  private def nodes(ids: String*) = df(schema("id" -> StringType), ids.map(Seq(_))*)
  private def edges(pairs: (String, String)*) =
    df(schema("src" -> StringType, "dst" -> StringType), pairs.map((a, b) => Seq(a, b))*)

  private def components(r: ConnectedComponents.Result): Map[String, (String, Long)] =
    rows(r.components.select("id", "componentId", "componentSize"))
      .map(x => x.getString(0) -> (x.getString(1), x.getLong(2)))
      .toMap

  // ---- Job 4 ----------------------------------------------------------------------------------

  private val ccNodes = Seq("a", "b", "c", "d", "e", "f", "g", "h", "i", "j")
  private val ccEdges = Seq("a" -> "b", "c" -> "d", "f" -> "g", "g" -> "h", "h" -> "i", "i" -> "j")

  test("components: two disjoint pairs, a singleton, and a 5-node chain") {
    val r = ConnectedComponents.run(nodes(ccNodes*), edges(ccEdges*), 50, 2)
    assertEquals(
      components(r),
      Map(
        "a" -> ("a", 2L),
        "b" -> ("a", 2L),
        "c" -> ("c", 2L),
        "d" -> ("c", 2L),
        "e" -> ("e", 1L),
        "f" -> ("f", 5L),
        "g" -> ("f", 5L),
        "h" -> ("f", 5L),
        "i" -> ("f", 5L),
        "j" -> ("f", 5L)
      )
    )
    // The label of f needs 4 hops to reach j, then one iteration confirms no change.
    assertEquals(r.iterations, 5)
    assert(r.converged)
    assertEquals(r.changes.last, 0L)
  }

  test("component IDs are deterministic: reversed edges, shuffled nodes, other partitioning") {
    val first = components(ConnectedComponents.run(nodes(ccNodes*), edges(ccEdges*), 50, 2))
    val again = components(
      ConnectedComponents.run(
        nodes(ccNodes.reverse*).repartition(3),
        edges(ccEdges.map(_.swap).reverse*).repartition(5),
        50,
        3
      )
    )
    assertEquals(again, first)
  }

  test("an unconverged run is reported as such") {
    val r = ConnectedComponents.run(nodes(ccNodes*), edges(ccEdges*), 2, 0)
    assertEquals(r.iterations, 2)
    assert(!r.converged)
  }

  // ---- Job 8 ----------------------------------------------------------------------------------

  private def coreness(
      ns: Seq[String],
      es: Seq[(String, String)]
  ): (Map[String, (Int, Int)], KCore.Result) =
    val r = KCore.run(nodes(ns*), edges(es*), 50, 2)
    (
      rows(r.coreness.select("id", "degree", "coreness"))
        .map(x => x.getString(0) -> (x.getInt(1), x.getInt(2)))
        .toMap,
      r
    )

  test("coreness: triangle with a tail") {
    val (c, r) =
      coreness(Seq("a", "b", "c", "d"), Seq("a" -> "b", "b" -> "c", "c" -> "a", "c" -> "d"))
    assertEquals(c.view.mapValues(_._2).toMap, Map("a" -> 2, "b" -> 2, "c" -> 2, "d" -> 1))
    assert(r.converged)
  }

  test("coreness: K4") {
    val ks = Seq("a", "b", "c", "d")
    val (c, _) = coreness(ks, for i <- ks; j <- ks if i < j yield i -> j)
    assertEquals(c.view.mapValues(_._2).toMap, ks.map(_ -> 3).toMap)
  }

  test("coreness: a star; the centre's degree 5 would wrongly put it in a 5-core") {
    val (c, _) = coreness(
      Seq("s", "l1", "l2", "l3", "l4", "l5"),
      Seq("s" -> "l1", "s" -> "l2", "s" -> "l3", "s" -> "l4", "s" -> "l5")
    )
    assertEquals(c("s"), (5, 1))
    assertEquals(c.values.map(_._2).toSet, Set(1))
  }

  test("coreness: a path and an isolated node") {
    val (c, _) =
      coreness(Seq("p1", "p2", "p3", "p4", "z"), Seq("p1" -> "p2", "p2" -> "p3", "p3" -> "p4"))
    assertEquals(
      c.view.mapValues(_._2).toMap,
      Map("p1" -> 1, "p2" -> 1, "p3" -> 1, "p4" -> 1, "z" -> 0)
    )
  }

  test("coreness vs a naive degree threshold: K4 plus a node x tied to two K4 members") {
    // a and b have degree 4 but coreness 3; x has degree 2 and coreness 2. A rule "degree >= 4 is
    // in the 4-core" would put a and b in a 4-core that does not exist.
    val ks = Seq("a", "b", "c", "d")
    val es = (for i <- ks; j <- ks if i < j yield i -> j) ++ Seq("x" -> "a", "x" -> "b")
    val (c, r) = coreness(ks :+ "x", es)
    assertEquals(c("a"), (4, 3))
    assertEquals(c("b"), (4, 3))
    assertEquals(c("c"), (3, 3))
    assertEquals(c("x"), (2, 2))
    assertEquals(KCore.violations(r.coreness, edges(es*)).count(), 0L)
  }

  test("the k-core check rejects a wrong assignment") {
    val wrong = df(
      schema("id" -> StringType, "degree" -> IntegerType, "coreness" -> IntegerType),
      Seq("s", 2, 2),
      Seq("l1", 1, 1),
      Seq("l2", 1, 1)
    )
    val v = KCore.violations(wrong, edges("s" -> "l1", "s" -> "l2"))
    assertEquals(rows(v.select("id")).map(_.getString(0)), List("s"))
  }

  test("hIndex") {
    val h = df(schema("x" -> StringType), Seq("q")).select(
      KCore
        .hIndex(
          org.apache.spark.sql.functions
            .array(Seq(3, 3, 1, 0).map(org.apache.spark.sql.functions.lit)*)
        )
        .as("h1"),
      KCore
        .hIndex(
          org.apache.spark.sql.functions
            .array(Seq(5, 5, 5).map(org.apache.spark.sql.functions.lit)*)
        )
        .as("h2")
    )
    val r = rows(h).head
    assertEquals((r.getInt(0), r.getInt(1)), (2, 3))
  }
