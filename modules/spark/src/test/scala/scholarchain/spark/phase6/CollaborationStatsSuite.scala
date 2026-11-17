package scholarchain.spark.phase6

import org.apache.spark.sql.types.{DoubleType, IntegerType, LongType, StringType}
import scholarchain.core.model.TimeWindow
import scholarchain.spark.phase6.Fixtures.*

/** Job 3 by hand. Window 2010-2020.
  *
  * Works (year, maxSourceTeamSize, distinctResearcherCount, authors):
  *   - w1 2012, team 3, 4 researchers (they differ), A B C D -> 2 coauthors per author
  *   - w2 2015, team 2, 2, A B -> 1
  *   - w3 2018, team 3, 3, A C D -> 2
  *   - w4 2016, team 1, 1, E (solo) -> 0
  *   - w5 2025, team 5, 1, A -> outside the window
  *   - w6 2019, team 4, 2, F G -> 3 (two source authors never resolved to F or G)
  * Edges in the window (weight = joint publications): A-B 2, A-C 2, A-D 2, B-C 1, B-D 1, C-D 2,
  * F-G 1.
  */
class CollaborationStatsSuite extends munit.FunSuite:
  private val A = res(1); private val B = res(2); private val C = res(3)
  private val D = res(4); private val E = res(5); private val F = res(6); private val G = res(7)
  private val W = TimeWindow(2010, 2020)

  private lazy val authored = df(
    schema("researcherId" -> StringType, "workId" -> StringType, "year" -> IntegerType),
    Seq(A, work(1), 2012),
    Seq(B, work(1), 2012),
    Seq(C, work(1), 2012),
    Seq(D, work(1), 2012),
    Seq(A, work(2), 2015),
    Seq(B, work(2), 2015),
    Seq(A, work(3), 2018),
    Seq(C, work(3), 2018),
    Seq(D, work(3), 2018),
    Seq(E, work(4), 2016),
    Seq(A, work(5), 2025),
    Seq(F, work(6), 2019),
    Seq(G, work(6), 2019)
  )
  private lazy val works = df(
    schema(
      "workId" -> StringType,
      "maxSourceTeamSize" -> IntegerType,
      "distinctResearcherCount" -> LongType
    ),
    Seq(work(1), 3, 4L),
    Seq(work(2), 2, 2L),
    Seq(work(3), 3, 3L),
    Seq(work(4), 1, 1L),
    Seq(work(5), 5, 1L),
    Seq(work(6), 4, 2L)
  )
  private lazy val edges = df(
    schema(
      "lowResearcherId" -> StringType,
      "highResearcherId" -> StringType,
      "weight" -> DoubleType
    ),
    Seq(A, B, 2.0),
    Seq(A, C, 2.0),
    Seq(A, D, 2.0),
    Seq(B, C, 1.0),
    Seq(B, D, 1.0),
    Seq(C, D, 2.0),
    Seq(F, G, 1.0)
  )

  private def run(cap: Int) =
    CollaborationStats.metrics(CollaborationStats.researcherWorks(authored, works, W), edges, cap)

  // (P, C, T, A, M, maximumTeamWorkCount, maximumTeamWorkIds, W, teamSizeDisagreementWorkCount)
  private def table(cap: Int) =
    rows(run(cap).metrics)
      .map(r =>
        r.getString(0) -> (
          r.getLong(1),
          r.getLong(2),
          r.getLong(3),
          r.getDouble(4),
          r.getInt(5),
          r.getLong(6),
          r.getSeq[String](7),
          r.getDouble(8),
          r.getLong(9)
        )
      )
      .toMap

  test(
    "all seven measures by hand, team size from maxSourceTeamSize (w1 counts 2 coauthors, not 3)"
  ) {
    val t = table(100)
    assertEquals(t(A), (3L, 3L, 5L, 5.0 / 3, 2, 2L, Seq(work(1), work(3)), 6.0, 1L))
    assertEquals(t(B), (2L, 3L, 3L, 1.5, 2, 1L, Seq(work(1)), 4.0, 1L))
    assertEquals(t(C), (2L, 3L, 4L, 2.0, 2, 2L, Seq(work(1), work(3)), 5.0, 1L))
    assertEquals(t(D), (2L, 3L, 4L, 2.0, 2, 2L, Seq(work(1), work(3)), 5.0, 1L))
    assertEquals(t(F), (1L, 1L, 3L, 3.0, 3, 1L, Seq(work(6)), 1.0, 1L))
    assertEquals(t.size, 7) // A..G; w5 (2025) is outside the window
  }

  test("a researcher with no coauthors has zeros and an empty maximum-team list") {
    assertEquals(table(100)(E), (1L, 0L, 0L, 0.0, 0, 0L, Seq.empty[String], 0.0, 0L))
  }

  test("the maximum-team list is capped by earliest year, then stored sorted by work ID") {
    // A reaches M = 2 on w1 (2012) and w3 (2018); cap 1 keeps the earlier one.
    assertEquals(table(1)(A)._7, Seq(work(1)))
    assertEquals(table(1)(A)._6, 2L)
    assertEquals(
      run(1).maxTeamWorks.where(org.apache.spark.sql.functions.col("researcherId") === A).count(),
      2L
    )
  }

  test("team-size measures and edge measures can disagree: F has M = 3 but C = 1") {
    val f = table(100)(F)
    assert(f._5 > f._2, f)
  }

  // ---- Round 3 Step 0: core-contract flags (human decision on Round 2, option (c)) -------------

  private val H = res(8); private val I = res(9); private val J = res(10)

  /** The fixture above plus w7 (2014): largest source team 2, but its two source records name
    * three researchers (H with I on one record, H with J on the other, I and J never merged), so H
    * has edges to I and J: C = 2 while T = 1.
    */
  private def flagged =
    import org.apache.spark.sql.functions.{col, concat, lit, when}
    val a2 = authored.unionByName(
      df(
        schema("researcherId" -> StringType, "workId" -> StringType, "year" -> IntegerType),
        Seq(H, work(7), 2014),
        Seq(I, work(7), 2014),
        Seq(J, work(7), 2014)
      )
    )
    val w2 = works.unionByName(
      df(
        schema(
          "workId" -> StringType,
          "maxSourceTeamSize" -> IntegerType,
          "distinctResearcherCount" -> LongType
        ),
        Seq(work(7), 2, 3L)
      )
    )
    val e2 = edges.unionByName(
      df(
        schema(
          "lowResearcherId" -> StringType,
          "highResearcherId" -> StringType,
          "weight" -> DoubleType
        ),
        Seq(H, I, 1.0),
        Seq(H, J, 1.0)
      )
    )
    val m = CollaborationStats
      .metrics(CollaborationStats.researcherWorks(a2, w2, W), e2, 100)
      .metrics
      .withColumn("componentId", col("researcherId"))
      .withColumn("coreness", when(col("distinctCoauthorCount") > 0, lit(1)).otherwise(lit(0)))
      .withColumn(
        "maximumTeamWorksUri",
        when(col("maximumTeamWorkCount") > 0, concat(lit("file:///tmp/mtw#"), col("researcherId")))
      )
    val prov = scholarchain.core.model.Provenance
      .create(
        "dblp",
        Some("2026-11-06.1"),
        None,
        scholarchain.core.ids.StableIds.runConfigHash(Map.empty),
        "test",
        "0" * 40,
        Seq("file:///in"),
        Seq("file:///out"),
        0L,
        0L,
        0L,
        Nil,
        Nil
      )
      .toOption
      .get
    rows(
      CollaborationStats
        .flagCoreContract(m, W, 100, prov)
        .select("researcherId", "coreContractViolation", "brokenRules")
    ).map(r => r.getString(0) -> (r.getBoolean(1), r.getSeq[String](2).toList)).toMap

  test("rows that break core's ResearcherMetrics rules are kept and flagged with the rule name") {
    val f = flagged
    val mAboveC = List("maximumCoauthorsOnOnePaper: must be <= distinctCoauthorCount")
    val cAboveT = List("distinctCoauthorCount: must be <= totalCoauthorOccurrences")
    // F and G: w6 has a largest source team of 4 (M = 3) but each has one coauthor edge (C = 1).
    assertEquals(f(F), (true, mAboveC))
    assertEquals(f(G), (true, mAboveC))
    // H: C = 2 edge coauthors, T = 1 from the team size.
    assertEquals(f(H), (true, cAboveT))
    // Everyone else passes, with an empty (non-null) rule list; all 10 rows are kept.
    Seq(A, B, C, D, E, I, J).foreach(r => assertEquals(f(r), (false, Nil), r))
    assertEquals(f.size, 10)
  }
