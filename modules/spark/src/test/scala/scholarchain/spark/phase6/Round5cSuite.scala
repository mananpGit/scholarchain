package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import scholarchain.core.model.Provenance
import scholarchain.core.wire.Wire
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

import java.nio.charset.StandardCharsets
import java.nio.file.Files

/** Round 5c review repairs: R1 guard reasons, R2 on-disk readback, R4 independent recount, R6
  * declared versus read inputs.
  */
class Round5cSuite extends munit.FunSuite:
  private val spark = LocalSpark.session
  private val P = Seq(
    "includeProbabilisticMerges" -> BooleanType,
    "windowStart" -> IntegerType,
    "windowEnd" -> IntegerType
  )
  private val W = Seq(false, 2011, 2015)

  private def writeParquet(d: org.apache.spark.sql.DataFrame, partitioned: Boolean = true): String =
    val dir = LocalSpark.tempDir("r5c").toUri.toString
    TableIO.writeAndReadBack(
      spark,
      d,
      dir,
      if partitioned then ExportLayout.PartitionColumns else Nil
    )
    dir

  // ---- R2 ---------------------------------------------------------------------------------------

  test("R2: the written-edge readback reports null ends when a column is missing or renamed") {
    val good = df(
      schema(
        (Seq(
          "fromResearcherId" -> StringType,
          "toResearcherId" -> StringType,
          "edgeId" -> StringType
        ) ++ P)*
      ),
      Seq(res(1), res(2), "e12") ++ W,
      Seq(res(3), res(4), "e34") ++ W
    )
    val okUri = writeParquet(good)
    assertEquals(
      ExportChecks.writtenEdgeReadback(spark, okUri, "fromResearcherId", "toResearcherId"),
      ExportChecks.Readback(2L, 0L)
    )
    // The same rows written with a renamed column: an explicit-schema read gives nulls.
    val renamed = writeParquet(good.withColumnRenamed("toResearcherId", "toId"))
    assertEquals(
      ExportChecks.writtenEdgeReadback(spark, renamed, "fromResearcherId", "toResearcherId"),
      ExportChecks.Readback(2L, 2L)
    )
    // Without the readback, the possible-same check passes vacuously on that folder.
    val possibleSame = df(
      schema(
        "lowResearcherId" -> StringType,
        "highResearcherId" -> StringType,
        "includeProbabilisticMerges" -> BooleanType
      ),
      Seq(res(1), res(2), false)
    )
    val coauthor = df(
      schema(
        (Seq(
          "lowResearcherId" -> StringType,
          "highResearcherId" -> StringType,
          "edgeId" -> StringType
        ) ++ P)*
      )
    )
    assertEquals(
      ExportChecks
        .writtenPossibleSameEdges(
          spark,
          renamed,
          "fromResearcherId",
          "toResearcherId",
          possibleSame,
          coauthor
        )
        .count(),
      0L
    )
  }

  // ---- R4 and R6 --------------------------------------------------------------------------------

  private def sidecar(inputs: Seq[String], count: Long): String =
    Wire.encode(
      Provenance
        .create(
          "ds",
          Some("v"),
          Some("sha256:" + "0" * 64),
          "sha256:" + "1" * 64,
          "stage",
          "4c5123cd9f75473965b6dea0556c691080a91650",
          inputs,
          Seq("file:///o"),
          count,
          1L,
          0L,
          Nil,
          Nil
        )
        .fold(e => fail(e.toString), identity)
    )

  private def audit(
      ledger: InputLedger,
      declared: Seq[String],
      sidecars: Map[String, String]
  ): Map[String, Long] =
    val (results, _) = ProvenanceCounts.audit(
      spark,
      ledger,
      declared,
      sidecars.keys.toSeq.map(k => k -> k),
      sidecars
    )
    results.map(a => a.name -> a.violations).toMap

  test("R4: sidecar inputRecordCount is compared with an independent recount from storage") {
    val t =
      writeParquet(df(schema("x" -> StringType), Seq("a"), Seq("b"), Seq("c")), partitioned = false)
    val manifest = "file:///up/run-manifest.json"
    val declared = Seq(manifest, t)
    // In-run count right (3): no violation.
    val good = InputLedger()
    good.read(manifest, InputKind.Identity)
    good.read(t, InputKind.Parquet)
    good.checkedCount(t, 3L)
    val ok = audit(good, declared, Map("s1" -> sidecar(declared, 3L)))
    assertEquals(ok.values.sum, 0L, ok.toString)
    // In-run count wrong (5) and written into the sidecar: both the run's count and the written
    // value disagree with the recount from storage (3).
    val bad = InputLedger()
    bad.read(manifest, InputKind.Identity)
    bad.read(t, InputKind.Parquet)
    bad.checkedCount(t, 5L)
    val got = audit(bad, declared, Map("s1" -> sidecar(declared, 5L)))
    assertEquals(got("provenance-checked-equals-recount"), 1L)
    assertEquals(got("provenance-input-record-count"), 1L)
  }

  test("R6: an input that was read but not declared, or declared but not read, fails the audit") {
    val a = writeParquet(df(schema("x" -> StringType), Seq("a")), partitioned = false)
    val b = writeParquet(df(schema("x" -> StringType), Seq("b"), Seq("c")), partitioned = false)
    val l = InputLedger()
    Seq(a -> 1L, b -> 2L).foreach { (u, n) =>
      l.read(u, InputKind.Parquet)
      l.checkedCount(u, n)
    }
    val missingB = audit(l, Seq(a), Map("s" -> sidecar(Seq(a), 1L)))
    assertEquals(missingB("provenance-inputs-declared"), 1L)
    val extra = "file:///never/read"
    val withExtra = audit(l, Seq(a, b, extra), Map("s" -> sidecar(Seq(a, b, extra), 3L)))
    assertEquals(withExtra("provenance-inputs-read"), 1L)
    // A sidecar that lists fewer inputs than declared is reported too.
    val short = audit(l, Seq(a, b), Map("s" -> sidecar(Seq(a), 3L)))
    assertEquals(short("provenance-input-record-count"), 1L)
    assertEquals(audit(l, Seq(a, b), Map("s" -> sidecar(Seq(a, b), 3L))).values.sum, 0L)
  }

  test("R4: JSON-line and TSV inputs are recounted from the files (TSV header excluded)") {
    val dir = LocalSpark.tempDir("r5c-lines")
    Files.write(dir.resolve("part-r-00000"), "{}\n{}\n{}\n".getBytes(StandardCharsets.UTF_8))
    Files.write(dir.resolve("other.txt"), "{}\n".getBytes(StandardCharsets.UTF_8))
    val tsv = Files.createTempFile("r5c", ".tsv")
    Files.write(tsv, "a\tb\n1\t2\n3\t4\n".getBytes(StandardCharsets.UTF_8))
    val l = InputLedger()
    l.read(dir.toUri.toString, InputKind.Lines("part-r-*"))
    l.read(tsv.toUri.toString, InputKind.TsvWithHeader)
    l.read("file:///up/_provenance.json", InputKind.Identity)
    assertEquals(l.recount(spark), Map(dir.toUri.toString -> 3L, tsv.toUri.toString -> 2L))
  }

  // ---- R1 ---------------------------------------------------------------------------------------

  test("R1: guards that read the whole output folder say they depend on a fresh folder") {
    Seq(
      "export-edge-is-coauthor-edge",
      "no-possible-same-edge",
      "export-role-matches-mode",
      "peer-comparison-excludes-baseline",
      "peer-comparison-windows-are-comparable"
    ).foreach(n => assert(ConstructionGuards.reason(n).contains("fresh output folder"), n))
    val s = ConstructionGuards.reason("summary-number-has-source")
    assert(
      s.contains("Computed") && s.contains("hop text") && !s.contains(
        "every other text part is a fact value"
      ),
      s
    )
  }
