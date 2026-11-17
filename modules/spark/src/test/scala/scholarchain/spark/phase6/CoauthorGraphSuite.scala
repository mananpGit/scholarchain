package scholarchain.spark.phase6

import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.{IntegerType, StringType}
import scholarchain.core.ids.{ResearcherId, ResearcherPair, StableIds, WorkId}
import scholarchain.core.model.{CoauthorEdge, SupportingWork, TimeWindow}
import scholarchain.spark.phase6.Fixtures.*

class CoauthorGraphSuite extends munit.FunSuite:

  private val A = res(1)
  private val B = res(2)
  private val C = res(3)
  private val Pv = "phase6-coauthor-v1"

  private lazy val members = df(
    schema(
      "workId" -> StringType,
      "phase5WorkClusterId" -> StringType,
      "canonicalWorkId" -> StringType
    ),
    Seq(work(11), "wcl:1", work(11)),
    Seq(work(12), "wcl:1", work(11)),
    Seq(work(20), "wcl:2", work(20)),
    Seq(work(30), "wcl:3", work(30)),
    Seq(work(40), "wcl:4", work(40)),
    Seq(work(50), "wcl:5", work(50))
  )
  // Canonical work years: the DOI work 11 is 2018 (its OpenAlex record says 2019), 40 is undated.
  private lazy val works = df(
    schema("workId" -> StringType, "year" -> IntegerType),
    Seq(work(11), 2018),
    Seq(work(20), 2020),
    Seq(work(30), 2021),
    Seq(work(40), null),
    Seq(work(50), 2015)
  )
  private lazy val mentionMap = df(
    schema("mentionId" -> StringType, "researcherId" -> StringType),
    Seq(mnt(101), A),
    Seq(mnt(102), B),
    Seq(mnt(103), A),
    Seq(mnt(104), B),
    Seq(mnt(201), B),
    Seq(mnt(202), A),
    Seq(mnt(301), A),
    Seq(mnt(302), A),
    Seq(mnt(401), A),
    Seq(mnt(402), C),
    Seq(mnt(501), C),
    Seq(mnt(502), A),
    Seq(mnt(601), A),
    Seq(mnt(602), B)
  )
  private def pair(w: String, src: String, key: String, year: Any, l: Int, r: Int) =
    Seq(w, src, key, year, 2, mnt(l), 0, mnt(r), 1, false, false, "run:x")
  private lazy val pairs = df(
    Inputs.PairSchema,
    pair(work(11), "dblp", "conf/x/1", 2018, 101, 102),
    pair(work(12), "openalex", "W1", 2019, 103, 104), // same pair, same canonical work
    pair(work(20), "dblp", "conf/x/2", 2020, 201, 202), // reversed order B, A
    pair(work(30), "dblp", "conf/x/3", 2021, 301, 302), // both resolve to A: self-pair
    pair(work(40), "crossref", "10.1/x", null, 401, 402), // undated
    pair(work(50), "dblp", "conf/x/5", 2015, 501, 502), // C, A
    pair(work(60), "dblp", "conf/x/6", 2019, 601, 602) // work 60 has no canonical work
  )
  private val Windows = Seq(TimeWindow(2015, 2018), TimeWindow(2019, 2021), TimeWindow(2016, 2020))

  private lazy val mapped = CoauthorGraph.mapPairs(pairs, mentionMap, members, works)
  private lazy val pairWork = CoauthorGraph.pairWorks(mapped.pairs.where(!col("isSelfPair")))

  test(
    "self-pairs created by identity resolution are dropped and counted; unmapped pairs are quarantined"
  ) {
    assertEquals(mapped.pairs.count(), 6L)
    assertEquals(mapped.pairs.where(col("isSelfPair")).count(), 1L)
    assertEquals(
      rows(mapped.quarantine.select("workId", "quarantineReason")).map(r =>
        (r.getString(0), r.getString(1))
      ),
      List(work(60) -> "missing-work")
    )
  }

  test(
    "pair order is canonical and duplicate source pairs of one canonical work aggregate to one row"
  ) {
    val got = rows(
      pairWork
        .select("lowResearcherId", "highResearcherId", "workId", "year", "sourcePairRows")
        .orderBy("lowResearcherId", "highResearcherId", "workId")
    )
      .map(r =>
        (
          r.getString(0),
          r.getString(1),
          r.getString(2),
          Option(r.get(3)).map(_.asInstanceOf[Int]),
          r.getLong(4)
        )
      )
    assertEquals(
      got,
      List(
        (A, B, work(11), Some(2018), 2L),
        (A, B, work(20), Some(2020), 1L),
        (A, C, work(40), None, 1L),
        (A, C, work(50), Some(2015), 1L)
      )
    )
  }

  test(
    "window boundaries are inclusive, undated works are in no window, weights are joint counts"
  ) {
    val edges = CoauthorGraph.windowEdges(pairWork, Windows, Pv, 5)
    val got = rows(
      edges
        .select(
          "windowStart",
          "windowEnd",
          "lowResearcherId",
          "highResearcherId",
          "jointPublicationCount",
          "firstCollaborationYear",
          "lastCollaborationYear",
          "weight",
          "representativeWorkIds"
        )
        .orderBy("windowStart", "windowEnd", "lowResearcherId", "highResearcherId")
    ).map(r =>
      (
        r.getInt(0),
        r.getInt(1),
        r.getString(2),
        r.getString(3),
        r.getLong(4),
        r.getInt(5),
        r.getInt(6),
        r.getDouble(7),
        r.getSeq[String](8)
      )
    )
    assertEquals(
      got,
      List(
        (2015, 2018, A, B, 1L, 2018, 2018, 1.0, Seq(work(11))),
        (2015, 2018, A, C, 1L, 2015, 2015, 1.0, Seq(work(50))),
        (2016, 2020, A, B, 2L, 2018, 2020, 2.0, Seq(work(11), work(20))),
        (2019, 2021, A, B, 1L, 2020, 2020, 1.0, Seq(work(20)))
      )
    )
  }

  test("edge IDs and capped representative works match core") {
    val edge = rows(
      CoauthorGraph
        .windowEdges(pairWork, Seq(TimeWindow(2016, 2020)), Pv, 1)
        .select("edgeId", "representativeWorkIds")
    ).head
    val pair = ResearcherPair
      .of(ResearcherId.parse(A).toOption.get, ResearcherId.parse(B).toOption.get)
      .toOption
      .get
    assertEquals(
      edge.getString(0),
      StableIds.coauthorEdgeId(pair, TimeWindow(2016, 2020), Pv).toOption.get.value
    )
    val core = CoauthorEdge.selectRepresentativeWorks(
      Seq(
        SupportingWork(WorkId.parse(work(20)).toOption.get, 2020),
        SupportingWork(WorkId.parse(work(11)).toOption.get, 2018)
      ),
      1
    )
    assertEquals(edge.getSeq[String](1), core.toOption.get.map(_.value))
  }

  test("supporting-work rows list every work of every windowed edge") {
    val edges = CoauthorGraph.windowEdges(pairWork, Windows, Pv, 5)
    val sup = CoauthorGraph.supportingWorks(pairWork, edges, Windows)
    assertEquals(sup.count(), 5L)
    assertEquals(sup.where(col("year").isNull).count(), 0L)
  }

  test(
    "AUTHORED aggregates mentions per (researcher, canonical work) and quarantines missing nodes"
  ) {
    val ap = df(
      Inputs.AuthorPaperSchema,
      Seq(mnt(101), work(11), "dblp", "conf/x/1", 0, 2018, "run:x"),
      Seq(mnt(103), work(12), "openalex", "W1", 0, 2019, "run:x"),
      Seq(mnt(999), work(11), "dblp", "conf/x/1", 5, 2018, "run:x"),
      Seq(mnt(601), work(60), "dblp", "conf/x/6", 0, 2019, "run:x")
    )
    val a = CanonicalGraph.authored(ap, mentionMap, members, works)
    val e = rows(
      a.edges
        .select("researcherId", "workId", "year", "mentionCount", "sourceRecordCount", "mentionIds")
    )
      .map(r =>
        (
          r.getString(0),
          r.getString(1),
          r.getInt(2),
          r.getLong(3),
          r.getLong(4),
          r.getSeq[String](5)
        )
      )
    assertEquals(e, List((A, work(11), 2018, 2L, 2L, Seq(mnt(101), mnt(103)))))
    val q = rows(a.quarantine.select("mentionId", "quarantineReason").orderBy("mentionId")).map(r =>
      (r.getString(0), r.getString(1))
    )
    assertEquals(q, List(mnt(601) -> "missing-work", mnt(999) -> "missing-researcher"))
  }
