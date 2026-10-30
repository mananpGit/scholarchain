package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.wire.Wire

/** Contract tests for [[CoauthorEdge]], representative-work selection, and its
  * `COAUTHORED_WITH` [[GraphEdge]] projection.
  */
class CoauthorEdgeSuite extends munit.FunSuite:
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

  /** Eight works across 2018-2020, with IDs deliberately not in year order. */
  private val works: Seq[SupportingWork] =
    (1 to 8).map(i => SupportingWork(work(s"conf/x/W$i"), 2018 + (i % 3)))

  private val wide = TimeWindow.of(2010, 2025).orFail

  // ---- selection helper -------------------------------------------------------------------

  test("selection orders by year, then by work ID, and keeps the first cap works") {
    val expected = works.sortBy(w => (w.year, w.workId.value)).take(5).map(_.workId)
    assertEquals(CoauthorEdge.selectRepresentativeWorks(works, 5), Right(expected))
    // The earliest year wins over a lower work ID.
    val early = SupportingWork(work("conf/x/zzz"), 2011)
    val result = CoauthorEdge.selectRepresentativeWorks(works :+ early, 1).orFail
    assertEquals(result, Seq(early.workId))
  }

  test("selection breaks year ties by the lowest work ID") {
    val sameYear = works.map(_.copy(year = 2019))
    val ids = CoauthorEdge.selectRepresentativeWorks(sameYear, 3).orFail.map(_.value)
    assertEquals(ids, sameYear.map(_.workId.value).sorted.take(3))
  }

  test("selection does not depend on input order and collapses exact duplicates") {
    val a = CoauthorEdge.selectRepresentativeWorks(works, 4)
    assertEquals(CoauthorEdge.selectRepresentativeWorks(works.reverse, 4), a)
    assertEquals(CoauthorEdge.selectRepresentativeWorks(works ++ works.take(3), 4), a)
  }

  test("selection returns every work when there are fewer than cap") {
    assertEquals(CoauthorEdge.selectRepresentativeWorks(works.take(2), 5).map(_.size), Right(2))
  }

  test("selection rejects a cap outside [1, 100] and a work listed with two years") {
    Seq(0, -1, 101).foreach { c =>
      assertRejects(CoauthorEdge.selectRepresentativeWorks(works, c).left.map(List(_))) {
        case CoreError.InvalidField("representativeWorkCap", _) => true
      }
    }
    val clash = works :+ works.head.copy(year = works.head.year + 1)
    assertRejects(CoauthorEdge.selectRepresentativeWorks(clash, 5).left.map(List(_))) {
      case CoreError.InvalidField("supportingWorks", _) => true
    }
  }

  // ---- smart constructor ------------------------------------------------------------------

  private def create(
      ws: Seq[SupportingWork] = works,
      cap: Int = 5,
      w: TimeWindow = wide,
      policy: String = CoauthorPolicy
  ) = CoauthorEdge.create(r1, r2, w, policy, 3.0, ws, cap, provenance)

  test("create derives counts, the year range, and capped representatives") {
    val e = create().orFail
    assertEquals(e.jointPublicationCount, 8L)
    assertEquals(e.firstCollaborationYear, 2018)
    assertEquals(e.lastCollaborationYear, 2020)
    assertEquals(e.representativeWorkIds, CoauthorEdge.selectRepresentativeWorks(works, 5).orFail)
    assertEquals(e.policyVersion, CoauthorPolicy)
    assertEquals(Wire.decode[CoauthorEdge](Wire.encode(e)), Right(e))
  }

  test("create honours the configured cap") {
    assertEquals(create(cap = 2).map(_.representativeWorkIds.size), Right(2))
    assertEquals(create(cap = 100).map(_.representativeWorkIds.size), Right(8))
    assertRejects(create(cap = 0)) { case CoreError.InvalidField("representativeWorkCap", _) =>
      true
    }
  }

  test("create rejects supporting works outside the window, an empty list, and blank policies") {
    assertRejects(create(w = TimeWindow.of(2019, 2020).orFail)) {
      case CoreError.InvalidField("supportingWorks", reason) => reason.contains("2018")
    }
    assertRejects(create(ws = Nil)) { case CoreError.InvalidField("supportingWorks", _) => true }
    assertRejects(create(policy = "  ")) { case CoreError.InvalidField("policyVersion", _) =>
      true
    }
  }

  test("validateWithCap requires exactly min(cap, jointPublicationCount) representatives") {
    val e = create(cap = 5).orFail
    assert(CoauthorEdge.validateWithCap(e, 5).isRight)
    assertRejects(CoauthorEdge.validateWithCap(e, 3)) {
      case CoreError.InvalidField("representativeWorkIds", _) => true
    }
    val short = e.copy(representativeWorkIds = e.representativeWorkIds.take(4))
    assert(Wire.validate(short).isRight, "the contract alone only bounds the size")
    assertRejects(CoauthorEdge.validateWithCap(short, 5)) {
      case CoreError.InvalidField("representativeWorkIds", _) => true
    }
  }

  // ---- record rules -----------------------------------------------------------------------

  test("first collaboration year after the last is rejected") {
    assertRejects(
      Wire.validate(coauthorEdge.copy(firstCollaborationYear = 2020, lastCollaborationYear = 2019))
    ) { case CoreError.InvalidField("firstCollaborationYear", _) => true }
  }

  test("collaboration years outside the window are rejected") {
    assertRejects(Wire.validate(coauthorEdge.copy(firstCollaborationYear = 2017))) {
      case CoreError.InvalidField("firstCollaborationYear", reason) => reason.contains("outside")
    }
    assertRejects(Wire.validate(coauthorEdge.copy(lastCollaborationYear = 2021))) {
      case CoreError.InvalidField("lastCollaborationYear", reason) => reason.contains("outside")
    }
  }

  test("one joint publication must have a single collaboration year") {
    val one = coauthorEdge.copy(
      jointPublicationCount = 1L,
      representativeWorkIds = coauthorEdge.representativeWorkIds.take(1)
    )
    assertRejects(Wire.validate(one)) { case CoreError.InvalidField("lastCollaborationYear", _) =>
      true
    }
    assert(Wire.validate(one.copy(firstCollaborationYear = 2020)).isRight)
  }

  test("representative works must be non-empty and distinct") {
    assertRejects(Wire.validate(coauthorEdge.copy(representativeWorkIds = Nil))) {
      case CoreError.InvalidField("representativeWorkIds", _) => true
    }
    val dup = Seq(w1, w1)
    assertRejects(Wire.validate(coauthorEdge.copy(representativeWorkIds = dup))) {
      case CoreError.InvalidField("representativeWorkIds", reason) => reason.contains("duplicate")
    }
  }

  test("more than 100 representative works is rejected by the contract") {
    val many = (1 to 101).map(i => work(s"conf/y/W$i"))
    val e = coauthorEdge.copy(jointPublicationCount = 200L, representativeWorkIds = many)
    assertRejects(Wire.validate(e)) {
      case CoreError.InvalidField("representativeWorkIds", reason) => reason.contains("100")
    }
  }

  test("the edge ID must match pair, window, and policy version") {
    assertRejects(Wire.validate(coauthorEdge.copy(policyVersion = "coauthor-policy-2026.2"))) {
      case CoreError.IdMismatch("edgeId", _, _) => true
    }
    assertRejects(Wire.validate(coauthorEdge.copy(window = TimeWindow(2017, 2020)))) {
      case CoreError.IdMismatch("edgeId", _, _) => true
    }
  }

  test("edge ID hashes edge type, pair, window, and policy version, and no source evidence") {
    val base = create().orFail.edgeId
    // Different supporting works (the source evidence of the edge) and a different cap: same ID.
    assertEquals(create(ws = works.take(3)).orFail.edgeId, base)
    assertEquals(create(cap = 2).orFail.edgeId, base)
    // Different policy version or window: different ID.
    assertNotEquals(create(policy = "coauthor-policy-2026.2").orFail.edgeId, base)
    assertNotEquals(create(w = TimeWindow(2017, 2020)).orFail.edgeId, base)
    // The documented formula, checked against a value computed outside the JVM (not against
    // graphEdgeId itself). Endpoints in canonical order r2 < r1, window 2010-2025:
    //   printf '%s' '20:scholarchain/edge/v215:COAUTHORED_WITH36:res:0cb283211d83f7c279aa4377267fb26f36:res:9d92d17d3c8081576f9c015f20973c6c4:20104:202522:coauthor-policy-2026.1' | shasum -a 256
    //   -> 4d0f45b7b8f65eb796a94fcc71ece5c37d733d6e318ed65ad9cf6dfca088aa6c
    assertEquals(base.value, "edge:4d0f45b7b8f65eb796a94fcc71ece5c3")
  }

  test("the full workIds list is no longer part of the edge") {
    val json = ujson.read(Wire.encode(coauthorEdge)).obj
    assert(!json.contains("workIds"))
    assert(!json.contains("sharedWorkCount"))
    assert(json.contains("representativeWorkIds"))
  }

  // ---- COAUTHORED_WITH graph-edge projection ----------------------------------------------

  test("the graph-edge projection carries the required properties with canonical values") {
    val g = coauthorGraphEdge
    assertEquals(g.edgeId, coauthorEdge.edgeId)
    assertEquals(
      g.properties,
      Map(
        "jointPublicationCount" -> "2",
        "firstCollaborationYear" -> "2019",
        "lastCollaborationYear" -> "2020",
        "supportingWorksUri" -> SupportingWorksUri
      )
    )
    assertEquals(g.window, Some(coauthorEdge.window))
    assertEquals(g.policyVersion, Some(coauthorEdge.policyVersion))
  }

  test("supportingWorksUri is a per-edge pointer for one window, never a shared prefix") {
    // The fixture and the golden GraphEdge point at the list of exactly this edge ID.
    val hex = coauthorEdge.edgeId.value.stripPrefix("edge:")
    assert(hex.nonEmpty && hex != coauthorEdge.edgeId.value)
    assertEquals(SupportingWorksUri, supportingWorksUriFor(coauthorEdge))
    assert(!SupportingWorksUri.endsWith("/"), s"a prefix, not one edge's list: $SupportingWorksUri")
    assert(SupportingWorksUri.endsWith(s"/edge-$hex.jsonl"), SupportingWorksUri)
    assert(SupportingWorksUri.contains("/window=2018-2020/"), SupportingWorksUri)
    assertEquals(
      coauthorGraphEdge.properties(GraphEdge.CoauthorKeys.SupportingWorksUri),
      SupportingWorksUri
    )
    // Two distinct edges in the same window never share a pointer, and neither pointer is a
    // prefix of the other.
    val r3 = StableIds.researcherId(SourceKey.of(SourceType.Dblp, "homepages/t/Turing").orFail)
    val sibling = CoauthorEdge
      .create(
        r1,
        r3,
        window,
        CoauthorPolicy,
        1.0,
        supportingWorks,
        CoauthorEdge.DefaultRepresentativeWorkCap,
        provenance
      )
      .orFail
    assertNotEquals(sibling.edgeId, coauthorEdge.edgeId)
    assertEquals(sibling.window, coauthorEdge.window)
    val siblingUri = supportingWorksUriFor(sibling)
    assertNotEquals(siblingUri, SupportingWorksUri)
    assert(!siblingUri.startsWith(SupportingWorksUri) && !SupportingWorksUri.startsWith(siblingUri))
    // The same edge in another window gets another list.
    val later = CoauthorEdge
      .create(
        r2,
        r1,
        TimeWindow.of(2019, 2021).orFail,
        CoauthorPolicy,
        1.0,
        supportingWorks,
        CoauthorEdge.DefaultRepresentativeWorkCap,
        provenance
      )
      .orFail
    assertNotEquals(supportingWorksUriFor(later), SupportingWorksUri)
  }

  test("a COAUTHORED_WITH graph edge missing a required property is rejected") {
    GraphEdge.CoauthorKeys.all.foreach { k =>
      assertRejects(
        Wire.validate(coauthorGraphEdge.copy(properties = coauthorGraphEdge.properties - k))
      ) { case CoreError.InvalidField("properties", reason) =>
        reason.contains(k)
      }
    }
  }

  test("COAUTHORED_WITH properties must be canonical, consistent, and within the window") {
    def withProp(k: String, v: String) =
      Wire.validate(coauthorGraphEdge.copy(properties = coauthorGraphEdge.properties + (k -> v)))
    assertRejects(withProp("jointPublicationCount", "02")) {
      case CoreError.InvalidField("properties.jointPublicationCount", _) => true
    }
    assertRejects(withProp("jointPublicationCount", "0")) {
      case CoreError.InvalidField("properties.jointPublicationCount", _) => true
    }
    assertRejects(withProp("firstCollaborationYear", "2021")) {
      case CoreError.InvalidField("firstCollaborationYear", _) => true
    }
    assertRejects(withProp("lastCollaborationYear", "2025")) {
      case CoreError.InvalidField("lastCollaborationYear", _) => true
    }
    assertRejects(withProp("supportingWorksUri", "not a uri")) {
      case CoreError.InvalidField("properties.supportingWorksUri", _) => true
    }
  }

  test("a COAUTHORED_WITH graph edge needs a window and policy version") {
    assertRejects(Wire.validate(coauthorGraphEdge.copy(policyVersion = None))) {
      case CoreError.InvalidField("window", _) => true
    }
    assertRejects(Wire.validate(coauthorGraphEdge.copy(window = None))) {
      case CoreError.InvalidField("window", _) => true
    }
  }
