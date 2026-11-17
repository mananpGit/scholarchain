package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

/** Round 5b review repairs (M7 here; the other items below). */
class Round5bSuite extends munit.FunSuite:

  override def beforeAll(): Unit =
    LocalSpark.session.sparkContext.setCheckpointDir(LocalSpark.tempDir("r5b-ckpt").toUri.toString)

  /** Runs `f` with `spark.sql.ansi.enabled` set to `ansi`, then restores the previous value. */
  private def withAnsi[A](ansi: Boolean)(f: => A): A =
    val conf = LocalSpark.session.conf
    val before = conf.getOption("spark.sql.ansi.enabled")
    conf.set("spark.sql.ansi.enabled", ansi.toString)
    try f
    finally
      before.fold(conf.unset("spark.sql.ansi.enabled"))(v => conf.set("spark.sql.ansi.enabled", v))

  // ---- M7 ---------------------------------------------------------------------------------------

  private def coreness(ansi: Boolean): Map[String, Int] = withAnsi(ansi) {
    val nodes = df(schema("id" -> StringType), Seq("a"), Seq("b"), Seq("c"), Seq("iso"))
    val edges = df(schema("src" -> StringType, "dst" -> StringType), Seq("a", "b"), Seq("b", "c"))
    val r = KCore.run(nodes, edges, 20, 2)
    rows(r.coreness.select("id", "coreness")).map(x => x.getString(0) -> x.getInt(1)).toMap
  }

  test("M7: an isolated node has coreness 0 with ANSI off (size(null) = -1) and with ANSI on") {
    assertEquals(coreness(ansi = false), Map("a" -> 1, "b" -> 1, "c" -> 1, "iso" -> 0))
    assertEquals(coreness(ansi = true), Map("a" -> 1, "b" -> 1, "c" -> 1, "iso" -> 0))
  }

  test("M7: the k-core check reports a negative coreness") {
    val cores = df(
      schema("id" -> StringType, "degree" -> IntegerType, "coreness" -> IntegerType),
      Seq("iso", 0, -1),
      Seq("x", 1, 1),
      Seq("y", 1, 1)
    )
    val edges = df(schema("src" -> StringType, "dst" -> StringType), Seq("x", "y"))
    assertEquals(rows(KCore.violations(cores, edges).select("id")).map(_.getString(0)), List("iso"))
  }

  // ---- M2 ---------------------------------------------------------------------------------------

  private val commit = Seq("--git-commit", "4c5123cd9f75473965b6dea0556c691080a91650")
  private val sha = (c: Char) => c.toString * 64
  private val r1Args = Seq(
    "--er-run-uri",
    "file:///er",
    "--hadoop-export-uri",
    "file:///hx",
    "--output-uri",
    "file:///o"
  ) ++ commit
  private val r2Args =
    Seq(
      "--round1-uri",
      "file:///r1",
      "--round1-run-id",
      "run:1",
      "--round1-manifest-sha256",
      sha('a'),
      "--output-uri",
      "file:///o"
    ) ++ commit
  private val r3Args = Seq(
    "--round1-uri",
    "file:///r1",
    "--round1-run-id",
    "run:1",
    "--round1-manifest-sha256",
    sha('a'),
    "--round2-uri",
    "file:///r2",
    "--round2-run-id",
    "run:2",
    "--round2-manifest-sha256",
    sha('b'),
    "--output-uri",
    "file:///o"
  ) ++ commit
  private val r4Args = r3Args ++ Seq(
    "--round3-uri",
    "file:///r3",
    "--round3-run-id",
    "run:3",
    "--round3-manifest-sha256",
    sha('c')
  )

  test("M2: --git-dirty is required and must be true or false in every round") {
    val parsers: Seq[(String, Seq[String] => Either[String, Boolean])] = Seq(
      "round1" -> (a => Round1Config.parse(r1Args ++ a).map(_.gitDirty)),
      "round2" -> (a => Round2Config.parse(r2Args ++ a).map(_.gitDirty)),
      "round3" -> (a => Round3Config.parse(r3Args ++ a).map(_.gitDirty)),
      "round4" -> (a => Round4Config.parse(r4Args ++ a).map(_.gitDirty))
    )
    for (name, p) <- parsers do
      assert(
        p(Nil).left.exists(_.contains("--git-dirty")),
        s"$name accepted a missing --git-dirty: ${p(Nil)}"
      )
      assert(p(Seq("--git-dirty", "yes")).isLeft, s"$name accepted --git-dirty yes")
      assert(p(Seq("--git-dirty", "TRUE")).isLeft, s"$name accepted --git-dirty TRUE")
      assertEquals(p(Seq("--git-dirty", "true")), Right(true), name)
      assertEquals(p(Seq("--git-dirty", "false")), Right(false), name)
  }

  // ---- M3 ---------------------------------------------------------------------------------------

  test("M3: inputRecordCount sums the checked counts of the record inputs, skipping manifests") {
    val counts = Map("file:///r1/tables/a" -> 10L, "file:///r1/tables/b" -> 32L)
    val uris = Seq("file:///r1/run-manifest.json", "file:///r1/tables/a", "file:///r1/tables/b")
    assertEquals(ProvenanceCounts.inputRecordCount(uris, counts), Right(42L))
    assertEquals(
      ProvenanceCounts.inputRecordCount(uris :+ "file:///r1/tables/c", counts),
      Left(Seq("file:///r1/tables/c"))
    )
    val prov = scholarchain.core.model.Provenance
      .create(
        "ds",
        Some("v"),
        Some("sha256:" + "0" * 64),
        "sha256:" + "1" * 64,
        "stage",
        "4c5123cd9f75473965b6dea0556c691080a91650",
        uris,
        Seq("file:///o"),
        42L,
        7L,
        0L,
        Nil,
        Nil
      )
      .fold(e => fail(e.toString), identity)
    assertEquals(
      ProvenanceCounts.sidecarInputRecordCount(scholarchain.core.wire.Wire.encode(prov)),
      42L
    )
  }

  // ---- M4 ---------------------------------------------------------------------------------------

  test("M4: manifests carry the accepted fragment convention and the loader rules") {
    val conv = ujson.write(ExportLayout.UriConvention)
    assert(!conv.contains("FLAGGED"), conv)
    assert(!conv.contains("named after the edge ID"), conv)
    assert(conv.contains("#edgeId=<id> fragment"), conv)
    assert(conv.contains("#researcherId=<id> fragment"), conv)
    assert(conv.contains("their count equals jointPublicationCount"), conv)
    assert(conv.contains("their count equals maximumTeamWorkCount"), conv)
    val rules = ExportLayout.LoaderRules.arr.map(_.str)
    assert(
      rules.exists(r => r.startsWith("windowed=false means no window") && r.contains("window None"))
    )
    assert(
      rules.exists(
        _.startsWith(
          "Load the primary role (primary-refined) only, or load the two roles into separate stores or graphs"
        )
      )
    )
    assert(rules.exists(_.startsWith("A mode property alone is not enough")))
  }

  // ---- M6 ---------------------------------------------------------------------------------------

  test("M6: construction guards are classified apart from the invariants") {
    assert(ConstructionGuards.isGuard("export-role-matches-mode", "primary-refined/work"))
    assert(ConstructionGuards.isGuard("no-possible-same-edge", "primary-refined/coauthor_edge"))
    // The same names on tables the export does not build from coauthor_edge are real checks.
    assert(!ConstructionGuards.isGuard("no-possible-same-edge", "primary-refined/path_hop"))
    assert(!ConstructionGuards.isGuard("export-edge-is-coauthor-edge", "primary-refined/path_hop"))
    assert(
      !ConstructionGuards.isGuard(
        "export-written-no-possible-same-edge",
        "primary-refined/coauthor_edge"
      )
    )
    assert(
      !ConstructionGuards.isGuard("export-supporting-work-count", "primary-refined/coauthor_edge")
    )
    assert(ConstructionGuards.names.forall(ConstructionGuards.reason(_).nonEmpty))
  }

  test("M6: a possible-same pair planted in a WRITTEN edge file is found by re-reading the files") {
    val P = Seq(
      "includeProbabilisticMerges" -> BooleanType,
      "windowStart" -> IntegerType,
      "windowEnd" -> IntegerType
    )
    val W = Seq(false, 2011, 2015)
    val edgeSchema = schema(
      (Seq(
        "lowResearcherId" -> StringType,
        "highResearcherId" -> StringType,
        "edgeId" -> StringType
      ) ++ P)*
    )
    val coauthor = df(edgeSchema, Seq(res(1), res(2), "e12") ++ W, Seq(res(3), res(4), "e34") ++ W)
    // (1, 2) is both a coauthor pair and a possible-same pair (a real edge); (5, 6) is only
    // possible-same.
    val possibleSame = df(
      schema(
        "lowResearcherId" -> StringType,
        "highResearcherId" -> StringType,
        "includeProbabilisticMerges" -> BooleanType
      ),
      Seq(res(1), res(2), false),
      Seq(res(5), res(6), false)
    )
    def written(d: org.apache.spark.sql.DataFrame): String =
      val dir = LocalSpark.tempDir("r5b-written").toUri.toString
      TableIO.writeAndReadBack(LocalSpark.session, d, dir, ExportLayout.PartitionColumns)
      dir
    def found(uri: String) = rows(
      ExportChecks
        .writtenPossibleSameEdges(
          LocalSpark.session,
          uri,
          "lowResearcherId",
          "highResearcherId",
          possibleSame,
          coauthor
        )
        .select("lowResearcherId", "highResearcherId")
    ).map(r => r.getString(0) -> r.getString(1))
    assertEquals(found(written(coauthor)), Nil)
    val planted = coauthor.unionByName(df(edgeSchema, Seq(res(5), res(6), "planted") ++ W))
    assertEquals(found(written(planted)), List(res(5) -> res(6)))
    // Ends in either order (path hops store from/to): still found.
    val hops = df(
      schema(
        (Seq(
          "fromResearcherId" -> StringType,
          "toResearcherId" -> StringType,
          "edgeId" -> StringType
        ) ++ P)*
      ),
      Seq(res(6), res(5), "planted") ++ W
    )
    assertEquals(
      ExportChecks
        .writtenPossibleSameEdges(
          LocalSpark.session,
          written(hops),
          "fromResearcherId",
          "toResearcherId",
          possibleSame,
          coauthor
        )
        .count(),
      1L
    )
  }
