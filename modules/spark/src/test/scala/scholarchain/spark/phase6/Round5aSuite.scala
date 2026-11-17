package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import scholarchain.core.model.EdgeType
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

import scala.jdk.CollectionConverters.*

/** Round 5a export repairs: fragment count rules, unwindowed edge identity, list sorting, plural
  * wording.
  */
class Round5aSuite extends munit.FunSuite:
  private val P = Seq(
    "includeProbabilisticMerges" -> BooleanType,
    "windowStart" -> IntegerType,
    "windowEnd" -> IntegerType
  )
  private val W = Seq(false, 2011, 2015)
  private val W2 = Seq(false, 2016, 2020)

  test("1a: supporting-work rows per edge must equal jointPublicationCount") {
    val edges = df(
      schema((Seq("edgeId" -> StringType, "jointPublicationCount" -> LongType) ++ P)*),
      Seq("e1", 2L) ++ W,
      Seq("e2", 1L) ++ W,
      Seq("e3", 1L) ++ W2
    )
    val sup = df(
      schema((Seq("edgeId" -> StringType, "workId" -> StringType) ++ P)*),
      Seq("e1", work(1)) ++ W,
      Seq("e1", work(2)) ++ W,
      Seq("e2", work(3)) ++ W,
      Seq("e2", work(4)) ++ W, // e2 has one row too many
      Seq("e3", work(5)) ++ W, // e3's row is in another window: e3 has none in its own
      Seq("e9", work(6)) ++ W2 // a list row without an edge
    )
    val bad =
      rows(ExportChecks.supportingWorkCountMismatch(edges, sup).select("edgeId", "windowStart"))
        .map(r => r.getString(0) -> r.getInt(1))
        .toSet
    assertEquals(bad, Set("e2" -> 2011, "e3" -> 2016, "e3" -> 2011, "e9" -> 2016))
    assertEquals(
      ExportChecks
        .supportingWorkCountMismatch(
          edges.where(col("edgeId") === "e1"),
          sup.where(col("edgeId") === "e1")
        )
        .count(),
      0L
    )
  }

  test("1b: max-team list rows per researcher must equal maximumTeamWorkCount") {
    val metrics = df(
      schema((Seq("researcherId" -> StringType, "maximumTeamWorkCount" -> LongType) ++ P)*),
      Seq(res(1), 2L) ++ W,
      Seq(res(2), 0L) ++ W,
      Seq(res(3), 1L) ++ W
    )
    val lists = df(
      schema((Seq("researcherId" -> StringType, "workId" -> StringType) ++ P)*),
      Seq(res(1), work(1)) ++ W,
      Seq(res(1), work(2)) ++ W
    )
    val bad = rows(ExportChecks.maximumTeamCountMismatch(metrics, lists).select("researcherId"))
      .map(_.getString(0))
    assertEquals(bad, List(res(3)))
  }

  test("1c: an unwindowed edge must carry core's no-window edge ID") {
    val good = CoreIds.graphEdgeIdNoWindow(EdgeType.Authored, res(1), work(1))
    assert(good.startsWith("edge:"), good)
    // Same value as the Round 1 builder's core call.
    assertEquals(good, CoreIds.unwindowed(EdgeType.Authored, res(1), work(1)))
    val windowed = CoreIds.coauthorEdgeId(res(1), res(2), 2011, 2015, "v1")
    val d = df(
      schema(
        (Seq(
          "researcherId" -> StringType,
          "workId" -> StringType,
          "edgeId" -> StringType,
          "windowed" -> BooleanType
        ) ++ P)*
      ),
      Seq(res(1), work(1), good, false) ++ W,
      Seq(res(2), work(1), good, false) ++ W, // wrong endpoints for this ID
      Seq(res(3), work(1), windowed, false) ++ W, // a windowed ID on an unwindowed row
      Seq(res(4), work(1), "edge:not-checked", true) ++ W // windowed rows are not this rule
    )
    val bad = rows(
      ExportChecks
        .unwindowedEdgeIdMismatch(d, EdgeType.Authored, "researcherId", "workId")
        .select("edgeId")
    )
      .map(_.getString(0))
      .toSet
    assertEquals(bad, Set(good, windowed))
    assert(
      CoreIds.graphEdgeIdNoWindow(EdgeType.Authored, "not-an-id", work(1)).startsWith("ERROR: ")
    )
  }

  /** Writes `d` like the export (sortForExport, then the partitioned Parquet writer) and returns,
    * per written Parquet file read back by path, whether its rows are in `key` order.
    */
  private def writtenFilesSorted(table: String, d: org.apache.spark.sql.DataFrame, key: String) =
    val dir = LocalSpark.tempDir(s"r5a-sort-$table")
    TableIO.writeAndReadBack(
      LocalSpark.session,
      ExportLayout.sortForExport(table, d),
      dir.toUri.toString,
      ExportLayout.PartitionColumns
    )
    val files = java.nio.file.Files
      .walk(dir)
      .iterator()
      .asScala
      .filter(_.getFileName.toString.endsWith(".parquet"))
      .toList
    files.map { f =>
      val r =
        rows(LocalSpark.session.read.parquet(f.toUri.toString).select(key)).map(_.getString(0))
      r.nonEmpty && r == r.sorted
    }

  test("export writes supporting-work and max-team list files sorted by their key") {
    // Reverse order, two windows, three Spark partitions: several files per partition directory.
    val ids = (1 to 60).map(i => f"edge:$i%032x").reverse
    val d = df(
      schema((Seq("edgeId" -> StringType) ++ P)*),
      ids.zipWithIndex.map((i, n) => Seq(i) ++ (if n % 2 == 0 then W else W2))*
    ).repartition(3)
    val sup = writtenFilesSorted("coauthor_supporting_work", d, "edgeId")
    assert(sup.size >= 4, s"files=${sup.size}")
    assert(sup.forall(identity), s"unsorted files: ${sup.count(!_)} of ${sup.size}")
    val mt = writtenFilesSorted(
      "researcher_max_team_work",
      d.withColumnRenamed("edgeId", "researcherId"),
      "researcherId"
    )
    assert(mt.forall(identity), s"unsorted files: ${mt.count(!_)} of ${mt.size}")
    // Other tables are not sorted, so a reversed input stays unsorted on disk.
    assert(!writtenFilesSorted("coauthor_edge", d, "edgeId").forall(identity))
  }

  test("summary counts use the singular for exactly one and the plural otherwise") {
    val s = LocalSpark.session
    val out = rows(
      s.range(4)
        .select(Summaries.counted(col("id"), "publication", "publications"))
    ).map(_.getString(0))
    assertEquals(out, List("0 publications", "1 publication", "2 publications", "3 publications"))
    val na = rows(s.range(1).select(Summaries.counted(lit(null).cast(LongType), "hop", "hops")))
    // A missing count reads "hops: not available", not "not available hops".
    assertEquals(na.head.getString(0), "hops: not available")
    intercept[IllegalArgumentException](Summaries.Counted("n", "work", "works"))
    intercept[IllegalArgumentException](Summaries.counted(lit(1), "work", "worx"))
  }
