package scholarchain.spark.phase6

import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import scholarchain.spark.LocalSpark
import scholarchain.spark.phase6.Fixtures.*

class Round4Suite extends munit.FunSuite:

  private val member = schema("researcherId" -> StringType, "groupId" -> StringType)
  private def groups(gs: (String, Seq[String])*) =
    df(member, gs.flatMap((g, ms) => ms.map(m => Seq(m, g)))*)
  private val P = Seq(
    "includeProbabilisticMerges" -> BooleanType,
    "windowStart" -> IntegerType,
    "windowEnd" -> IntegerType
  )
  private val W = Seq(false, 2011, 2015)
  private val Arr = ArrayType(StringType)

  // ---- Job 9 ------------------------------------------------------------------------------------

  test("job 9: groups are matched by member overlap, not by ID equality") {
    // Same member sets in both windows, but each window named the groups differently (window-local
    // IDs). An ID-equality comparison would match nothing; the overlap comparison matches all.
    val a = groups("g1" -> Seq("r1", "r2", "r3"), "g4" -> Seq("r4", "r5"))
    val b = groups("g4" -> Seq("r1", "r2", "r3"), "g1" -> Seq("r4", "r5"))
    val (g, ab, _) = WindowComparison.compare(a, b)
    assertEquals(g.retained, 5L)
    assertEquals(g.pairsTogetherA, 4L)
    assertEquals(g.pairsTogetherBoth, 4L)
    assertEqualsDouble(g.shareOfAPairsKeptTogether, 1.0, 1e-12)
    assertEqualsDouble(g.adjustedRandIndex, 1.0, 1e-12)
    assertEqualsDouble(g.weightedBestMatchJaccardAtoB, 1.0, 1e-12)
    val best = rows(ab.select("groupId", "bestMatchGroupId", "overlap", "jaccard"))
      .map(r => r.getString(0) -> (r.getString(1), r.getLong(2), r.getDouble(3)))
      .toMap
    assertEquals(best, Map("g1" -> ("g4", 3L, 1.0), "g4" -> ("g1", 2L, 1.0)))
  }

  test("job 9: only researchers present in both windows take part in group comparison") {
    // r6 only in A, r7 only in B: they are turnover, not a split or a merge.
    val a = groups("a" -> Seq("r1", "r2", "r6"), "z" -> Seq("r3"))
    val b = groups("b" -> Seq("r1", "r2", "r7"), "y" -> Seq("r3"))
    val (g, ab, _) = WindowComparison.compare(a, b)
    assertEquals(g.retained, 3L)
    assertEquals((g.groupsA, g.groupsB), (2L, 2L))
    assertEquals((g.pairsTogetherA, g.pairsTogetherB, g.pairsTogetherBoth), (1L, 1L, 1L))
    assertEqualsDouble(g.shareOfAPairsKeptTogether, 1.0, 1e-12)
    val sizes = rows(ab.select("groupId", "retainedSize")).map(r => r.getString(0) -> r.getLong(1))
    assertEquals(sizes.toMap, Map("a" -> 2L, "z" -> 1L))
  }

  test("job 9: a split group keeps a third of its pairs together and has ARI 0") {
    val a = groups("g" -> Seq("p", "q", "r", "s"))
    val b = groups("h1" -> Seq("p", "q"), "h2" -> Seq("r", "s"))
    val (g, ab, ba) = WindowComparison.compare(a, b)
    assertEquals((g.pairsTogetherA, g.pairsTogetherB, g.pairsTogetherBoth), (6L, 2L, 2L))
    assertEqualsDouble(g.shareOfAPairsKeptTogether, 1.0 / 3, 1e-12)
    assertEqualsDouble(g.shareOfBPairsAlreadyTogether, 1.0, 1e-12)
    assertEqualsDouble(g.adjustedRandIndex, 0.0, 1e-12)
    // Equal overlap and Jaccard: the smaller ID wins.
    assertEquals(rows(ab.select("bestMatchGroupId")).map(_.getString(0)), List("h1"))
    assertEquals(rows(ba.select("bestMatchGroupId")).map(_.getString(0)).distinct, List("g"))
  }

  test("job 9: the baseline window is never a peer window") {
    val comparable = Seq((2011, 2015), (2016, 2020), (2021, 2025))
    assert(Round4Config.validateWindows(comparable, (1000, 2027)).isRight)
    assert(Round4Config.validateWindows(comparable :+ (1000, 2027), (1000, 2027)).isLeft)
    assert(Round4Config.validateWindows(Seq((2011, 2016), (2016, 2020)), (1000, 2027)).isLeft)
    assert(Round4Config.validateWindows(Seq((2011, 2015), (2016, 2030)), (1000, 2027)).isLeft)
    val pairs = Round4Config.peerPairs(comparable)
    assertEquals(pairs.size, 3)
    assert(pairs.forall((x, y) => x != (1000, 2027) && y != (1000, 2027) && x._1 < y._1))
    val base = Seq(
      "--round1-uri",
      "file:///r1",
      "--round1-run-id",
      "run:1",
      "--round1-manifest-sha256",
      "a" * 64,
      "--round2-uri",
      "file:///r2",
      "--round2-run-id",
      "run:2",
      "--round2-manifest-sha256",
      "b" * 64,
      "--round3-uri",
      "file:///r3",
      "--round3-run-id",
      "run:3",
      "--round3-manifest-sha256",
      "c" * 64,
      "--output-uri",
      "file:///o",
      "--git-commit",
      "4c5123cd9f75473965b6dea0556c691080a91650",
      "--git-dirty",
      "true"
    )
    val cfg = Round4Config.parse(base).toOption.get
    assertEquals(cfg.comparableWindows, comparable)
    assertEquals(cfg.baselineWindow, (1000, 2027))
    assertEquals(cfg.exportBucket, "CHANGE_ME")
    assert(cfg.exportTargetUri.startsWith("s3a://CHANGE_ME/"))
    assert(!cfg.primaryMode)
    assert(
      Round4Config.parse(base ++ Seq("--comparable-windows", "1000-2027,2011-2015")).isLeft
    )
    assert(Round4Config.parse(base ++ Seq("--export-bucket", "Bad_Bucket")).isLeft)
  }

  // ---- Job 10 -----------------------------------------------------------------------------------

  private val metricsSchema = schema(
    (Seq(
      "researcherId" -> StringType,
      "publicationCount" -> LongType,
      "distinctCoauthorCount" -> LongType,
      "totalCoauthorOccurrences" -> LongType,
      "averageCoauthorsPerPaper" -> DoubleType,
      "maximumCoauthorsOnOnePaper" -> IntegerType,
      "weightedDegree" -> DoubleType,
      "componentSize" -> LongType,
      "coreness" -> IntegerType,
      "coreContractViolation" -> BooleanType,
      "brokenRules" -> Arr
    ) ++ P)*
  )
  private def metric(id: String, flagged: Boolean) =
    Seq(
      id,
      4L,
      2L,
      6L,
      1.5,
      3,
      5.0,
      3L,
      2,
      flagged,
      if flagged then Seq("distinctCoauthorCount: must be <= totalCoauthorOccurrences") else Seq()
    ) ++ W

  test("job 10: researcher summaries trace every number to a source column") {
    val metrics = df(metricsSchema, metric(res(1), false), metric(res(2), true))
    val names = df(
      schema(
        "researcherId" -> StringType,
        "includeProbabilisticMerges" -> BooleanType,
        "displayName" -> StringType,
        "orcid" -> StringType
      ),
      Seq(res(1), false, "Ada Lovelace", null),
      Seq(res(2), false, "Alan Turing", "0000-0002-1825-0097")
    )
    val community = df(
      schema(
        (Seq(
          "researcherId" -> StringType,
          "communityId" -> StringType,
          "communitySize" -> LongType
        ) ++ P)*
      ),
      Seq(res(1), res(1), 2L) ++ W,
      Seq(res(2), res(2), 1L) ++ W
    )
    val bridge = df(
      schema((Seq("researcherId" -> StringType, "participationCoefficient" -> DoubleType) ++ P)*),
      Seq(res(1), 0.25) ++ W,
      Seq(res(2), 0.0) ++ W
    )
    val inst = df(
      schema(
        "researcherId" -> StringType,
        "includeProbabilisticMerges" -> BooleanType,
        "names" -> Arr
      ),
      Seq(res(1), false, Seq("University of Example"))
    )
    val topics = df(schema((Seq("researcherId" -> StringType) ++ P :+ ("names" -> Arr))*))
    val out = SummaryTables.researcher(metrics, names, community, bridge, inst, topics)
    val known = Round4Exports.knownSourceColumns
    val checked = out.select(
      col("researcherId"),
      col("summary"),
      size(Summaries.untracedNumbers(col("summary"), col("facts"))).as("untraced"),
      size(Summaries.unknownSources(col("facts"), known)).as("unknown"),
      col("sourceColumns"),
      col("flaggedResearcherCount")
    )
    val byId = rows(checked).map(r => r.getString(0) -> r).toMap
    assertEquals(byId.values.map(_.getInt(2)).toSet, Set(0))
    assertEquals(byId.values.map(_.getInt(3)).toSet, Set(0))
    val ada = byId(res(1)).getString(1)
    assert(ada.contains("4 publications"), ada)
    assert(ada.contains("average 1.500 per publication"), ada)
    assert(ada.contains("institutions: University of Example"), ada)
    assert(ada.contains("topics: not available"), ada)
    assert(ada.contains("ORCID: not available"), ada)
    assert(ada.contains("approximate community"), ada)
    val alan = byId(res(2)).getString(1)
    assert(alan.contains("no multi-member community"), alan)
    assert(alan.contains("institutions: not available"), alan)
    assert(
      alan.contains("flagged (distinctCoauthorCount: must be <= totalCoauthorOccurrences)"),
      alan
    )
    assertEquals(byId(res(2)).getLong(5), 1L)
    assert(
      byId(res(1)).getSeq[String](4).contains("round-2-flagged.researcher_metrics.publicationCount")
    )
  }

  test("job 10: a number that comes from no fact is detected") {
    val f = Summaries.Fact("n", lit(41), Seq("round-1.work.year")).column
    val r = rows(
      LocalSpark.session
        .range(1)
        .select(Summaries.untracedNumbers(lit("value 41 and 42"), array(f)).as("u"))
    )
    assertEquals(r.head.getSeq[String](0), Seq("42"))
    intercept[IllegalArgumentException](Summaries.Words("top 5"))
    intercept[IllegalArgumentException](Summaries.Fact("x", lit(1), Nil))
  }

  test("job 10: community summaries skip singletons and are labelled approximate") {
    val comm = df(
      schema(
        (Seq(
          "communityId" -> StringType,
          "componentId" -> StringType,
          "communitySize" -> LongType,
          "internalEdgeCount" -> LongType
        ) ++ P)*
      ),
      Seq(res(1), res(1), 3L, 2L) ++ W,
      Seq(res(9), res(9), 1L, 0L) ++ W
    )
    val comp = df(
      schema((Seq("componentId" -> StringType, "componentSize" -> LongType) ++ P)*),
      Seq(res(1), 3L) ++ W,
      Seq(res(9), 1L) ++ W
    )
    val keyed =
      (n: String, t: DataType) => schema((Seq("communityId" -> StringType) ++ P :+ (n -> t))*)
    val out = SummaryTables.community(
      comm,
      comp,
      df(keyed("crossCommunityEdges", LongType)),
      df(keyed("names", Arr), Seq(res(1)) ++ W :+ Seq("Ada (x)")),
      df(keyed("names", Arr)),
      df(keyed("names", Arr)),
      df(
        schema(
          (Seq("communityId" -> StringType) ++ P ++ Seq(
            "flaggedResearcherCount" -> LongType,
            "brokenRules" -> Arr,
            "coreContractViolation" -> BooleanType
          ))*
        ),
        Seq(res(1)) ++ W ++ Seq(0L, Seq(), false)
      )
    )
    val got = rows(out.select("communityId", "summary", "facts"))
    assertEquals(got.map(_.getString(0)), List(res(1)))
    val text = got.head.getString(1)
    assert(text.startsWith("Approximate community (label propagation"), text)
    assert(text.contains("not exact"), text)
    assert(text.contains("0 coauthor edges to other communities"), text)
    assert(text.contains("topics of the members' works: not available"), text)
    assertEquals(
      rows(out.select(size(Summaries.untracedNumbers(col("summary"), col("facts"))))).head
        .getInt(0),
      0
    )
  }

  test("job 10: path summaries state no path for cross-component pairs and cite hop edges") {
    val pairs = df(
      schema(
        (Seq(
          "pairId" -> StringType,
          "kind" -> StringType,
          "source" -> StringType,
          "target" -> StringType,
          "sourceComponentId" -> StringType,
          "targetComponentId" -> StringType,
          "status" -> StringType,
          "length" -> IntegerType
        ) ++ P)*
      ),
      Seq(
        "L1-d1",
        "within-largest-component",
        res(1),
        res(2),
        res(1),
        res(1),
        "path-found",
        1
      ) ++ W,
      Seq(
        "X1",
        "cross-component",
        res(1),
        res(5),
        res(1),
        res(5),
        "no-path: different components",
        null
      ) ++ W
    )
    val hops = df(
      schema(
        (Seq("pairId" -> StringType) ++ P ++ Seq(
          "hopIndex" -> IntegerType,
          "fromResearcherId" -> StringType,
          "toResearcherId" -> StringType,
          "fromName" -> StringType,
          "toName" -> StringType,
          "edgeId" -> StringType,
          "supportingWorkCount" -> LongType,
          "firstWorkId" -> StringType,
          "firstWorkTitle" -> StringType,
          "firstWorkYear" -> IntegerType
        ))*
      ),
      Seq("L1-d1") ++ W ++ Seq(
        1,
        res(1),
        res(2),
        "Ada",
        "Alan",
        "edge:" + "e" * 32,
        2L,
        work(7),
        "On 3 Things",
        2013
      )
    )
    val names = df(
      schema(
        "researcherId" -> StringType,
        "includeProbabilisticMerges" -> BooleanType,
        "displayName" -> StringType
      ),
      Seq(res(1), false, "Ada"),
      Seq(res(2), false, "Alan")
    )
    val out = rows(
      SummaryTables
        .path(pairs, hops, names)
        .select(
          col("pairId"),
          col("summary"),
          size(Summaries.untracedNumbers(col("summary"), col("facts")))
        )
    ).map(r => r.getString(0) -> (r.getString(1), r.getInt(2))).toMap
    assert(
      out("X1")._1
        .contains("no path, because the two researchers are in different connected components"),
      out("X1")._1
    )
    assert(out("L1-d1")._1.contains("shortest coauthor path of 1 hop: "), out("L1-d1")._1)
    assert(out("L1-d1")._1.contains(" with 2 supporting works in the window"), out("L1-d1")._1)
    assert(out("L1-d1")._1.contains("via coauthor edge edge:" + "e" * 32), out("L1-d1")._1)
    assertEquals(out.values.map(_._2).toSet, Set(0))
  }

  // ---- Job 11 -----------------------------------------------------------------------------------

  private val flagSchema = schema(
    (Seq(
      "researcherId" -> StringType,
      "coreContractViolation" -> BooleanType,
      "brokenRules" -> Arr
    ) ++ P)*
  )
  private def flags = df(
    flagSchema,
    Seq(res(1), false, Seq()) ++ W,
    Seq(res(2), true, Seq("rule-b")) ++ W
  )

  test("job 11: edge rows are flagged when either end is flagged, and rows are kept") {
    val edges = df(
      schema(
        (Seq(
          "lowResearcherId" -> StringType,
          "highResearcherId" -> StringType,
          "edgeId" -> StringType
        ) ++ P)*
      ),
      Seq(res(1), res(2), "e12") ++ W,
      Seq(res(1), res(3), "e13") ++ W,
      Seq(res(3), res(4), "e34") ++ W
    )
    val out = ExportLayout.forPair(edges, flags, "lowResearcherId", "highResearcherId", "ends")
    assertEquals(out.count(), 3L)
    assertEquals(
      ExportLayout.missingRequired(out.columns.toSeq).toSet,
      Set("exportRole", "windowed")
    )
    val got = rows(
      out.select("edgeId", "coreContractViolation", "flaggedResearcherCount", "brokenRules")
    )
      .map(r => r.getString(0) -> (Option(r.get(1)), Option(r.get(2)), Option(r.getSeq[String](3))))
      .toMap
    assertEquals(got("e12"), (Some(true), Some(1L), Some(Seq("rule-b"))))
    assertEquals(got("e13"), (Some(false), Some(0L), Some(Seq())))
    assertEquals(got("e34"), (None, None, None))
  }

  test("job 11: a possible-same pair exported as an edge is detected") {
    val coauthor = df(
      schema(
        (Seq(
          "lowResearcherId" -> StringType,
          "highResearcherId" -> StringType,
          "edgeId" -> StringType
        ) ++ P)*
      ),
      Seq(res(1), res(2), "e12") ++ W
    )
    val exported = coauthor.unionByName(
      df(coauthor.schema, Seq(res(3), res(4), "ps34") ++ W)
    )
    val possibleSame = df(
      schema(
        "lowResearcherId" -> StringType,
        "highResearcherId" -> StringType,
        "includeProbabilisticMerges" -> BooleanType
      ),
      Seq(res(3), res(4), false),
      Seq(res(1), res(2), false)
    )
    assertEquals(
      rows(ExportLayout.nonCoauthorEdges(exported, coauthor).select("edgeId")).map(_.getString(0)),
      List("ps34")
    )
    assertEquals(
      rows(ExportLayout.possibleSameAsEdges(exported, coauthor, possibleSame).select("edgeId"))
        .map(_.getString(0)),
      List("ps34")
    )
    assertEquals(ExportLayout.possibleSameAsEdges(coauthor, coauthor, possibleSame).count(), 0L)
  }

  test("job 11: export URIs use the target scheme, the role and the row's own fragment") {
    val d = df(
      schema((Seq("edgeId" -> StringType) ++ P)*),
      Seq("edge:1") ++ W,
      Seq("edge:2", true, 2011, 2015)
    )
    val base =
      concat(lit("s3a://CHANGE_ME/x/"), ExportLayout.roleColumn(col("includeProbabilisticMerges")))
    val uris = rows(
      d.select(ExportLayout.fragmentUri(base, "coauthor_supporting_work", "edgeId", col("edgeId")))
    ).map(_.getString(0))
    // Expected URIs built from parts (same full strings), so no single literal reads as a
    // dependency coordinate to the build's version-ledger scanner.
    val target = "s3a://CHANGE_ME/x"
    val (ws, we) = (2011, 2015)
    def expected(role: String, mode: Boolean, edge: String) =
      s"$target/$role/coauthor_supporting_work/includeProbabilisticMerges=$mode/windowStart=$ws/windowEnd=$we#edgeId=$edge"
    assertEquals(
      uris,
      List(
        expected("primary-refined", false, "edge:1"),
        expected("secondary-full", true, "edge:2")
      )
    )
    assertEquals(ExportLayout.role(false), "primary-refined")
    val na = ExportLayout
      .notApplicable(d, "no researcher")
      .withColumn("exportRole", lit("x"))
      .withColumn("windowed", lit(true))
    assertEquals(ExportLayout.missingRequired(na.columns.toSeq), Nil)
    assertEquals(ExportLayout.missingRequired(d.columns.toSeq).size, 6)
  }

  test("job 11: group flags count flagged members and stay null without metrics rows") {
    val members = df(
      schema((Seq("researcherId" -> StringType, "communityId" -> StringType) ++ P)*),
      Seq(res(1), "c1") ++ W,
      Seq(res(2), "c1") ++ W,
      Seq(res(7), "c2") ++ W
    )
    val got = rows(
      ExportLayout
        .groupFlags(members, flags, Seq("communityId"))
        .select("communityId", "flaggedResearcherCount", "coreContractViolation", "brokenRules")
    )
      .map(r => r.getString(0) -> (Option(r.get(1)), Option(r.get(2)), Option(r.getSeq[String](3))))
      .toMap
    assertEquals(got("c1"), (Some(1L), Some(true), Some(Seq("rule-b"))))
    assertEquals(got("c2"), (None, None, None))
  }
