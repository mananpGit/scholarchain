package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.Wire

/** Contract tests for the capped `ResearcherMetrics.maximumTeamWorkIds` (schema v4): the
  * deterministic cap, the pointer to the full list, and the solo-works (zero) case.
  */
class ResearcherMetricsSuite extends munit.FunSuite:
  import Fixtures.*

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  private def work(key: String): WorkId =
    StableIds.workId(WorkAnchor.Source(SourceKey.of(SourceType.Dblp, key).orFail))

  /** 150 works over 2000-2014 (10 per year), IDs deliberately unrelated to year order. */
  private val many: Seq[SupportingWork] =
    (0 until 150).map(i => SupportingWork(work(s"conf/team/W$i"), 2000 + (i % 15)))

  /** The selection rule written independently of the implementation. */
  private def spec(ws: Seq[SupportingWork], cap: Int): Seq[String] =
    ws.distinct.sortBy(w => (w.year, w.workId.value)).take(cap).map(_.workId.value).sorted

  /** A researcher whose largest team (2 coauthors) occurs on every one of `n` works. */
  private def busy(n: Int, ids: Seq[WorkId], uri: Option[String]): ResearcherMetrics =
    metrics.copy(
      publicationCount = n.toLong,
      distinctCoauthorCount = 2L,
      totalCoauthorOccurrences = 2L * n,
      averageCoauthorsPerPaper = 2.0,
      maximumCoauthorsOnOnePaper = 2,
      maximumTeamWorkCount = n.toLong,
      maximumTeamWorkIds = ids,
      maximumTeamWorksUri = uri,
      weightedDegree = 2.0,
      coreness = Some(1)
    )

  // ---- selection --------------------------------------------------------------------------

  test("the default maximum-team cap is 100") {
    assertEquals(ResearcherMetrics.DefaultMaximumTeamWorkCap, 100)
    assertEquals(ResearcherMetrics.MaxMaximumTeamWorkCap, 100)
  }

  test("selection keeps the earliest-year, then lowest-ID works up to the cap, sorted by ID") {
    val selected =
      ResearcherMetrics.selectMaximumTeamWorks(many, ResearcherMetrics.DefaultMaximumTeamWorkCap)
    assertEquals(selected.map(_.size), Right(100))
    assertEquals(selected.map(_.map(_.value)), Right(spec(many, 100)))
    // The 100 earliest are exactly the works of years 2000-2009; 2010-2014 are dropped.
    val keptYears = many.filter(w => selected.orFail.contains(w.workId)).map(_.year).toSet
    assertEquals(keptYears, (2000 to 2009).toSet)
    val ids = selected.orFail.map(_.value)
    assertEquals(ids, ids.sorted, "stored order is ascending by work ID")
  }

  test("selection breaks year ties by the lowest work ID") {
    val sameYear = many.map(_.copy(year = 2010))
    val ids = ResearcherMetrics.selectMaximumTeamWorks(sameYear, 7).orFail.map(_.value)
    assertEquals(ids, sameYear.map(_.workId.value).sorted.take(7))
  }

  test("selection does not depend on input order and collapses exact duplicates") {
    val a = ResearcherMetrics.selectMaximumTeamWorks(many, 30)
    assertEquals(ResearcherMetrics.selectMaximumTeamWorks(many.reverse, 30), a)
    assertEquals(ResearcherMetrics.selectMaximumTeamWorks(many ++ many.take(40), 30), a)
  }

  test("selection returns every work when there are fewer than the cap, and Nil for Nil") {
    assertEquals(ResearcherMetrics.selectMaximumTeamWorks(many.take(3), 100).map(_.size), Right(3))
    assertEquals(ResearcherMetrics.selectMaximumTeamWorks(Nil, 100), Right(Nil))
  }

  test("selection rejects a cap outside [1, 100] and a work listed with two years") {
    Seq(0, -1, 101).foreach { c =>
      assertRejects(ResearcherMetrics.selectMaximumTeamWorks(many, c).left.map(List(_))) {
        case CoreError.InvalidField("maximumTeamWorkCap", _) => true
      }
    }
    val clash = many :+ many.head.copy(year = many.head.year + 1)
    assertRejects(ResearcherMetrics.selectMaximumTeamWorks(clash, 5).left.map(List(_))) {
      case CoreError.InvalidField("maximumTeamWorks", _) => true
    }
  }

  // ---- record rules: the cap and the pointer ----------------------------------------------

  test("a capped list with the full count and a pointer is valid and round-trips") {
    val ids = ResearcherMetrics.selectMaximumTeamWorks(many, 100).orFail
    val m = busy(150, ids, Some(MaximumTeamWorksUri))
    assertEquals(Wire.validate(m), Right(m))
    assertEquals(ResearcherMetrics.validateWithCap(m, 100), Right(m))
    assertEquals(Wire.decode[ResearcherMetrics](Wire.encode(m)), Right(m))
  }

  test("more than 100 maximum-team work IDs is rejected by the contract") {
    val ids = many.map(_.workId).sortBy(_.value).take(101)
    assertRejects(Wire.validate(busy(150, ids, Some(MaximumTeamWorksUri)))) {
      case CoreError.InvalidField("maximumTeamWorkIds", reason) => reason.contains("100")
    }
  }

  test("validateWithCap requires exactly min(cap, maximumTeamWorkCount) IDs") {
    val ids = ResearcherMetrics.selectMaximumTeamWorks(many, 100).orFail
    val m = busy(150, ids, Some(MaximumTeamWorksUri))
    assertRejects(ResearcherMetrics.validateWithCap(m, 50)) {
      case CoreError.InvalidField("maximumTeamWorkIds", _) => true
    }
    val short = m.copy(maximumTeamWorkIds = ids.take(99))
    assert(Wire.validate(short).isRight, "the contract alone only bounds the size")
    assertRejects(ResearcherMetrics.validateWithCap(short, 100)) {
      case CoreError.InvalidField("maximumTeamWorkIds", _) => true
    }
    assertRejects(ResearcherMetrics.validateWithCap(m, 0)) {
      case CoreError.InvalidField("maximumTeamWorkCap", _) => true
    }
    // Below the cap the full list is stored.
    assert(ResearcherMetrics.validateWithCap(metrics, 100).isRight)
    assertEquals(metrics.maximumTeamWorkIds.size.toLong, metrics.maximumTeamWorkCount)
  }

  test("the pointer to the full list is required when the count is > 0 and must be a URI") {
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorksUri = None))) {
      case CoreError.InvalidField("maximumTeamWorksUri", _) => true
    }
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorksUri = Some("not a uri")))) {
      case CoreError.InvalidField("maximumTeamWorksUri", _) => true
    }
  }

  test("the count must cover the stored IDs and stay within publicationCount") {
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorkCount = 1L))) {
      case CoreError.InvalidField("maximumTeamWorkIds", reason) =>
        reason.contains("maximumTeamWorkCount")
    }
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorkCount = 3L))) {
      case CoreError.InvalidField("maximumTeamWorkCount", reason) =>
        reason.contains("publicationCount")
    }
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorkCount = -1L))) {
      case CoreError.InvalidField("maximumTeamWorkCount", _) => true
    }
  }

  // ---- the zero case: only solo works -------------------------------------------------------

  /** Three solo works: no coauthors at all, so the maximum team size is 0. */
  private val soloOnly: ResearcherMetrics = metrics.copy(
    publicationCount = 3L,
    distinctCoauthorCount = 0L,
    totalCoauthorOccurrences = 0L,
    averageCoauthorsPerPaper = 0.0,
    maximumCoauthorsOnOnePaper = 0,
    maximumTeamWorkCount = 0L,
    maximumTeamWorkIds = Nil,
    maximumTeamWorksUri = None,
    weightedDegree = 0.0,
    bridgeScore = None,
    coreness = Some(0)
  )

  test("with maximumCoauthorsOnOnePaper = 0 the list is empty, the count 0, no pointer") {
    assertEquals(Wire.validate(soloOnly), Right(soloOnly))
    assertEquals(ResearcherMetrics.validateWithCap(soloOnly, 100), Right(soloOnly))
    assertEquals(Wire.decode[ResearcherMetrics](Wire.encode(soloOnly)), Right(soloOnly))
  }

  test("with maximumCoauthorsOnOnePaper = 0, listing the solo works is rejected") {
    val solo = (1 to 3).map(i => work(s"conf/solo/W$i")).sortBy(_.value)
    // The v3 behaviour: every solo work listed as reaching the maximum of 0.
    assertRejects(Wire.validate(soloOnly.copy(maximumTeamWorkIds = solo))) {
      case CoreError.InvalidField("maximumTeamWorkIds", reason) => reason.contains("empty")
    }
    assertRejects(
      Wire.validate(
        soloOnly.copy(
          maximumTeamWorkCount = 3L,
          maximumTeamWorkIds = solo,
          maximumTeamWorksUri = Some(MaximumTeamWorksUri)
        )
      )
    ) { case CoreError.InvalidField("maximumTeamWorkCount", reason) => reason.contains("0") }
    assertRejects(Wire.validate(soloOnly.copy(maximumTeamWorksUri = Some(MaximumTeamWorksUri)))) {
      case CoreError.InvalidField("maximumTeamWorksUri", _) => true
    }
  }

  test("with maximumCoauthorsOnOnePaper > 0 the count must be at least 1") {
    assertRejects(
      Wire.validate(
        metrics.copy(
          maximumTeamWorkCount = 0L,
          maximumTeamWorkIds = Nil,
          maximumTeamWorksUri = None
        )
      )
    ) { case CoreError.InvalidField("maximumTeamWorkCount", _) => true }
  }

  test("maximumTeamWorksUri is a per-researcher pointer for one window, never a shared prefix") {
    // The fixture and the golden ResearcherMetrics point at the list of exactly this researcher
    // in exactly this window.
    val hex = metrics.researcherId.value.stripPrefix("res:")
    assert(hex.nonEmpty && hex != metrics.researcherId.value)
    assert(hex.matches("[0-9a-f]+"), hex)
    val uri = metrics.maximumTeamWorksUri.getOrElse(fail("fixture has no maximumTeamWorksUri"))
    assertEquals(uri, MaximumTeamWorksUri)
    assertEquals(uri, maximumTeamWorksUriFor(metrics))
    assert(!uri.endsWith("/"), s"a prefix, not one researcher's list: $uri")
    assert(uri.endsWith(s"/res-$hex.jsonl"), uri)
    assert(
      uri.contains(s"/window=${metrics.windowStartYear}-${metrics.windowEndYear}/"),
      uri
    )
    // The checked-in golden carries the same per-record pointer, not a window-wide prefix.
    val in = getClass.getResourceAsStream("/golden/ResearcherMetrics.json")
    assert(in != null, "missing golden/ResearcherMetrics.json")
    val goldenText =
      try new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      finally in.close()
    val goldenJson = ujson.read(goldenText).obj
    assertEquals(goldenJson("maximumTeamWorksUri").str, uri)
    assertEquals(goldenJson("researcherId").str, metrics.researcherId.value)

    // Two distinct researchers in the same window never share a pointer, and neither pointer is
    // a prefix of the other.
    val sameWindow =
      Seq(r2, StableIds.researcherId(SourceKey.of(SourceType.Dblp, "homepages/t/Turing").orFail))
        .map(id => metrics.copy(researcherId = id, maximumTeamWorksUri = None))
        .map(m => m.copy(maximumTeamWorksUri = Some(maximumTeamWorksUriFor(m))))
    // The same researcher in two other windows gets two other lists.
    val otherWindows = Seq((2019, 2021), (2018, 2019)).map { (s, e) =>
      metrics.copy(
        windowStartYear = s,
        windowEndYear = e,
        maximumTeamWorksUri = Some(maximumTeamWorksUriFor(r1, s, e))
      )
    }
    val all = metrics +: (sameWindow ++ otherWindows)
    all.foreach(m => assertEquals(Wire.validate(m), Right(m)))
    assertEquals(sameWindow.map(_.researcherId).distinct.size, 2)
    assert(!sameWindow.map(_.researcherId).contains(r1))
    assert(otherWindows.forall(_.researcherId == r1))
    val uris = all.map(_.maximumTeamWorksUri.get)
    assertEquals(uris.distinct.size, uris.size, s"pointers are shared: $uris")
    for
      a <- uris
      b <- uris
      if a != b
    do assert(!b.startsWith(a), s"$a is a prefix of $b")
    // Every pointer has the per-record shape.
    all.zip(uris).foreach { (m, u) =>
      assert(!u.endsWith("/"), u)
      assert(u.endsWith(s"/res-${m.researcherId.value.stripPrefix("res:")}.jsonl"), u)
      assert(u.contains(s"/window=${m.windowStartYear}-${m.windowEndYear}/"), u)
    }
  }

  test("the v4 wire form carries the count and the pointer") {
    val json = ujson.read(Wire.encode(metrics)).obj
    assertEquals(json("schemaVersion").num, 4.0)
    assertEquals(json("maximumTeamWorkCount").num, 2.0)
    assertEquals(json("maximumTeamWorksUri").str, MaximumTeamWorksUri)
    val keys = json.keys.toSeq
    assertEquals(
      keys.slice(keys.indexOf("maximumCoauthorsOnOnePaper"), keys.indexOf("weightedDegree")),
      Seq(
        "maximumCoauthorsOnOnePaper",
        "maximumTeamWorkCount",
        "maximumTeamWorkIds",
        "maximumTeamWorksUri"
      )
    )
  }
