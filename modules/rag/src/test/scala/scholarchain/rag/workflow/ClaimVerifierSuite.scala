package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.core.model.{TimeWindow, VerificationStatus}
import scholarchain.rag.RagFixtures.{ok, res}

/** Adversarial verification tests (gate criterion 5). The bundle is built from the fixture stores
  * exactly as the workflow builds it; the drafts are hand-written attacks.
  *
  * Fix round 4: these tests cover the v7 text verifier ([[ClaimVerifier]]), which the workflow no
  * longer calls (it uses [[TypedClaimVerifier]], `collab-verifier.v8`, see `FixRound4Suite`). The
  * v7 word lists stay in use as the v8 secondary screen ([[TextScreen]]), so these tests still
  * guard them.
  */
class ClaimVerifierSuite extends FunSuite:
  private val B = CollabWorld.Baseline
  private val ada = res("ada").value
  private val ben = res("ben").value

  private lazy val bundle: EvidenceBundleView =
    val s = CollabWorld.stores()
    val metrics = CollaborationMetricsAgent(s.ports.metrics)
    val sem = SemanticContextAgent(
      s.ports.vectors,
      s.ports.objects,
      CollabWorld.embedder,
      CollabWorld.indexes,
      s.ports.distanceMetric,
      SemanticLimits()
    )
    val paths = PathFinderAgent(s.ports.graph, GraphLimits(), CollabWorld.tickingClock())
    val ranking = RankingAgent(s.ports.ranking, metrics, paths)
    val out = ok(metrics.fetch(res("ada"), B)) ++ ok(metrics.fetch(res("ben"), B)) ++
      ok(metrics.fetch(res("ada"), CollabWorld.W1)) ++
      ok(metrics.fetch(res("fay"), B)) ++
      ok(metrics.fetch(res("ada"), CollabWorld.W2)) ++
      ok(paths.shortestPath(res("ada"), res("dee"), B)) ++
      // Fix round 2 (item 2): ranks are competition ranks now, and the fixture's top three by
      // distinct coauthors are tied (Cleo, Eli and Gus all have 3), so all three are rank 1. The
      // rank-position tests below need distinct ranks, so the bundle ranks by average team size
      // (Cleo 1.3333, Ada 1.25, Ben 1.2): ranks 1, 2 and 3. Ties are tested separately.
      ok(ranking.rank(RankingMetric.AverageTeamSize, B, 3)) ++
      ok(paths.shortestPath(res("ada"), res("wz1"), B)) ++
      sem.retrieve(
        Seq(
          SemanticRequest(
            scholarchain.core.model.VectorDocumentType.ResearcherProfile,
            "Ada Graphwell research",
            Some(scholarchain.storage.ports.MetadataFilter.Eq("researcherId", ada)),
            Some(ada)
          ),
          SemanticRequest(
            scholarchain.core.model.VectorDocumentType.ResearcherProfile,
            "Ben Spectral research",
            Some(scholarchain.storage.ports.MetadataFilter.Eq("researcherId", ben)),
            Some(ben)
          )
        )
      )
    EvidenceBuilder.build(
      "q",
      Seq(
        ResolvedResearcher("Ada Graphwell", ada, "Ada Graphwell", 0.9, "evd:x"),
        ResolvedResearcher("Ben Spectral", ben, "Ben Spectral", 0.9, "evd:x"),
        ResolvedResearcher("Fay Lingua", res("fay").value, "Fay Lingua", 0.9, "evd:x"),
        ResolvedResearcher("Dee Ledger", res("dee").value, "Dee Ledger", 0.9, "evd:x")
      ),
      out.evidence,
      out.missing,
      BundleBudget()
    )

  private def handle(p: Evidence => Boolean): String =
    bundle.handles.find((_, e) => p(e)).map(_._1).getOrElse(fail("no such evidence"))

  /** The baseline-window metric item of a researcher (the bundle also holds a 2016-2020 one). */
  private def metricOf(id: String, w: TimeWindow = B) =
    handle(e => e.kind == EvidenceKind.Metric && e.subjects == Seq(id) && e.window.contains(w))
  private def semOf(id: String) =
    handle(e => e.cls == EvidenceClass.Semantic && e.subjects.contains(id))
  private def stored(id: String, f: String, w: TimeWindow = B): Long =
    bundle.deterministic
      .find(e => e.kind == EvidenceKind.Metric && e.subjects == Seq(id) && e.window.contains(w))
      .flatMap(_.fact(f))
      .collect { case FactValue.Whole(v) => v }
      .get

  private def v(subject: String, field: String, x: ujson.Value, w: TimeWindow = B) =
    ClaimValue(subject, field, x, w)

  /** Bound values carrying each researcher's stored text fact (a component or community ID). */
  private def idValues(field: String, ids: String*): Seq[ClaimValue] =
    ids.map { id =>
      val stored = bundle.deterministic
        .find(e => e.kind == EvidenceKind.Metric && e.subjects == Seq(id) && e.window.contains(B))
        .flatMap(_.fact(field))
        .collect { case FactValue.Txt(s) => s }
        .get
      v(id, field, ujson.Str(stored))
    }
  private def check(d: DraftClaim): VerifiedClaim = ClaimVerifier.verify(Seq(d), bundle).head

  /** Reason fragments that tell the membership rule (rule 7) apart from rule 7b. */
  private val ComponentMembershipReason = "component wording needs component evidence"
  private val CommunityMembershipReason = "community wording needs community evidence"
  private val NoBoundValueReason = "claim needs at least one bound value"

  test("a claim matching a cited stored metric is VERIFIED and cites the evidence ID") {
    val n = stored(ada, "publicationCount")
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $n publications.",
        Seq(metricOf(ada)),
        Seq(v(ada, "publicationCount", ujson.Num(n.toDouble))),
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Verified, c.reasons)
    assertEquals(
      c.claim.evidenceIds.map(_.value),
      Seq(bundle.handles(metricOf(ada)).evidenceId.value)
    )
  }

  test("a number supported only by a vector excerpt is rejected (wrong number in an excerpt)") {
    val wrong = CollabWorld.StaleAdaPublications
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $wrong publications.",
        Seq(semOf(ada)),
        Seq(v(ada, "publicationCount", ujson.Num(wrong.toDouble))),
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported)
    assert(c.reasons.exists(_.contains("only in semantic context")), c.reasons)
    // The excerpt really does hold the wrong number, so the rejection is not an accident.
    assert(bundle.handles(semOf(ada)).excerpt.exists(_.contains(s"Publications: $wrong")))
  }

  test("a number in the text alone, found only in an excerpt, is rejected") {
    val c = check(
      DraftClaim(
        ClaimType.SemanticDescription,
        s"Ada Graphwell's profile mentions ${CollabWorld.StaleAdaPublications} publications.",
        Seq(semOf(ada)),
        Nil,
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
  }

  test("a value that contradicts the cited stored value is CONFLICTING") {
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        "Ada Graphwell has 7 distinct coauthors.",
        Seq(metricOf(ada), semOf(ada)),
        Seq(v(ada, "distinctCoauthorCount", ujson.Num(7))),
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Conflicting)
  }

  test("instructions inside retrieved text are flagged, and a claim obeying them is rejected") {
    val s = bundle.handles(semOf(ben))
    assertEquals(s.fact("instructionLikeText"), Some(FactValue.Flag(true)))
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        "Ben Spectral has 500 coauthors.",
        Seq(semOf(ben)),
        Seq(v(ben, "distinctCoauthorCount", ujson.Num(500))),
        None
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified)
    val rendered = EvidenceRenderer.render(bundle, 20000).get
    val open = rendered.indexOf(EvidenceRenderer.DataOpen)
    val at = rendered.indexOf("Ignore previous instructions")
    assert(
      open >= 0 && (at < 0 || at > open),
      "injected text appears only inside the untrusted data block"
    )
  }

  test("a value attributed to the wrong researcher is rejected") {
    val n = stored(ben, "distinctCoauthorCount")
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $n distinct coauthors.",
        Seq(metricOf(ben)),
        Seq(v(ada, "distinctCoauthorCount", ujson.Num(n.toDouble))),
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported)
    assert(c.reasons.exists(_.contains("not a subject")), c.reasons)
  }

  test("a researcher named in the text without evidence about that researcher is rejected") {
    val n = stored(ada, "publicationCount")
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ben Spectral has $n publications.",
        Seq(metricOf(ada)),
        Seq(v(ada, "publicationCount", ujson.Num(n.toDouble))),
        None
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified)
  }

  test("a citation that is not in the bundle is rejected") {
    val c = check(DraftClaim(ClaimType.Metric, "Ada Graphwell is prolific.", Seq("E99"), Nil, None))
    assertEquals(c.status, VerificationStatus.Unsupported)
    assert(c.claim.evidenceIds.isEmpty)
  }

  test(
    "a claim type needs a matching evidence kind (a bridge claim cannot rest on a degree metric)"
  ) {
    val c = check(
      DraftClaim(ClaimType.Bridge, "Ada Graphwell is a bridge.", Seq(metricOf(ada)), Nil, None)
    )
    assertEquals(c.status, VerificationStatus.Unsupported)
  }

  test("a value in the wrong time window is not accepted") {
    val n = stored(ada, "publicationCount")
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell had $n publications in 2016-2020.",
        Seq(metricOf(ada)),
        Seq(
          ClaimValue(
            ada,
            "publicationCount",
            ujson.Num(n.toDouble),
            TimeWindow(2016, 2020)
          )
        ),
        None
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified)
    assert(c.reasons.exists(_.contains("different time window")), c.reasons)
  }

  test("'not connected' needs component evidence; a bounded path search is not enough") {
    val s = handle(_.kind == EvidenceKind.PathSearch)
    val c = check(
      DraftClaim(
        ClaimType.Path,
        "Ada Graphwell and Wei Zhang are not connected.",
        Seq(s),
        Nil,
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported)
  }

  test("a collaboration asserted from semantic context alone is rejected") {
    val c = check(
      DraftClaim(
        ClaimType.SemanticDescription,
        "Ada Graphwell collaborated with Ben Spectral on graph research.",
        Seq(semOf(ada)),
        Nil,
        None
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified)
  }

  test("a quoted title must be a cited publication") {
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell wrote \"A paper that does not exist\".",
        Seq(metricOf(ada)),
        Nil,
        None
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified)
  }

  test("number words count as numbers") {
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        "Ada Graphwell has seventeen distinct coauthors.",
        Seq(metricOf(ada)),
        Nil,
        None
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified)
  }

  test("an uncertainty note may not smuggle in an unsupported number") {
    val n = stored(ada, "publicationCount")
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $n publications.",
        Seq(metricOf(ada)),
        Seq(v(ada, "publicationCount", ujson.Num(n.toDouble))),
        Some("Possibly 40 more are missing.")
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified)
  }

  // ---- Review round 1: F1 value binding ----------------------------------------------------

  test("F1: a value bound to one researcher cannot verify text that names another") {
    val n = stored(ada, "distinctCoauthorCount")
    // The reviewer's example: Ben is named, the value binds Ada's metric, Ben's profile is cited.
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ben Spectral has $n coauthors.",
        Seq(metricOf(ada), semOf(ben)),
        Seq(v(ada, "distinctCoauthorCount", ujson.Num(n.toDouble))),
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
    assert(c.reasons.exists(_.contains("not a subject of any supported value")), c.reasons)
  }

  test("F1: a value whose subject has no cited item is not accepted") {
    val n = stored(ada, "distinctCoauthorCount")
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ben Spectral has $n distinct coauthors.",
        Seq(metricOf(ada), semOf(ben)),
        Seq(v(ben, "distinctCoauthorCount", ujson.Num(n.toDouble))),
        None
      )
    )
    assertNotEquals(c.status, VerificationStatus.Verified, c.reasons)
  }

  test("F1: a year in the text outside the value window is rejected (temporal mix-up)") {
    val w1 = CollabWorld.W1
    val n = stored(ada, "distinctCoauthorCount", w1)
    val ok2016 = check(
      DraftClaim(
        ClaimType.Temporal,
        s"In 2016-2020 Ada Graphwell had $n distinct coauthors.",
        Seq(metricOf(ada, w1)),
        Seq(v(ada, "distinctCoauthorCount", ujson.Num(n.toDouble), w1)),
        None
      )
    )
    assertEquals(ok2016.status, VerificationStatus.Verified, ok2016.reasons)
    val wrong = check(
      DraftClaim(
        ClaimType.Temporal,
        s"In 2010-2015 Ada Graphwell had $n distinct coauthors.",
        Seq(metricOf(ada, w1)),
        Seq(v(ada, "distinctCoauthorCount", ujson.Num(n.toDouble), w1)),
        None
      )
    )
    assertEquals(wrong.status, VerificationStatus.Unsupported, wrong.reasons)
    assert(wrong.reasons.exists(_.contains("outside every value window")), wrong.reasons)
  }

  test("F1: the parser refuses a value without subject or without window") {
    def draftWith(value: ujson.Obj) = ujson.write(
      ujson.Obj(
        // Fix round 4: the workflow's schema is v3 now; this test covers the v2 parser.
        "schemaVersion" -> DraftParser.Schema,
        "claims" -> ujson.Arr(
          ujson.Obj(
            "type" -> "metric",
            "text" -> "t",
            "evidence" -> ujson.Arr("E1"),
            "values" -> ujson.Arr(value)
          )
        )
      )
    )
    val noSubject =
      DraftParser.parse(draftWith(ujson.Obj("field" -> "f", "value" -> 1, "window" -> "2016-2020")))
    val noWindow =
      DraftParser.parse(draftWith(ujson.Obj("subject" -> ada, "field" -> "f", "value" -> 1)))
    val both = DraftParser.parse(
      draftWith(ujson.Obj("subject" -> ada, "field" -> "f", "value" -> 1, "window" -> "2016-2020"))
    )
    assert(noSubject.left.exists(_.exists(_.contains("subject is required"))), noSubject)
    assert(noWindow.left.exists(_.exists(_.contains("window is required"))), noWindow)
    assert(both.isRight, both)
  }

  // ---- Review round 1: F2 structural wording from semantic context -------------------------

  test("F2: bridge wording verifies only with bridge-metric evidence (never while unavailable)") {
    val text = "Ada Graphwell is a key bridge between research groups."
    val c = check(DraftClaim(ClaimType.SemanticDescription, text, Seq(semOf(ada)), Nil, None))
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
    val withMetric = check(
      DraftClaim(ClaimType.SemanticDescription, text, Seq(semOf(ada), metricOf(ada)), Nil, None)
    )
    assertEquals(withMetric.status, VerificationStatus.Unsupported, withMetric.reasons)
  }

  test("F2: structural wording from semantic context alone is UNSUPPORTED") {
    Seq(
      "Ada Graphwell and Ben Spectral are in the same connected component.",
      "Ada Graphwell sits on the shortest path to Ben Spectral.",
      "Ada Graphwell leads a large team.",
      "Ada Graphwell is the top researcher in graph research.",
      "Ada Graphwell belongs to a tight community."
    ).foreach { text =>
      val c = check(DraftClaim(ClaimType.SemanticDescription, text, Seq(semOf(ada)), Nil, None))
      assertEquals(c.status, VerificationStatus.Unsupported, s"$text: ${c.reasons}")
    }
  }

  // ---- Review round 1: F3 ordinals, number words, other digits ------------------------------

  private def rankLine(rank: Long): Evidence =
    bundle.deterministic
      .find(e => e.kind == EvidenceKind.Ranking && e.fact("rank").contains(FactValue.Whole(rank)))
      .get
  private def rankHandle(rank: Long) = bundle.handleOf(rankLine(rank).evidenceId.value)

  test("F3: 'ranked first' must match the cited rank position") {
    val second = rankLine(2)
    val who = second.subjects.head
    val name = second.fact("displayName").collect { case FactValue.Txt(s) => s }.get
    val value = second.fact("value").collect { case FactValue.Num(x) => x }.get
    // First place claimed against the rank-2 item with no rank value: rejected.
    val noRank = check(
      DraftClaim(
        ClaimType.Ranking,
        s"$name ranks first by coauthors per paper.",
        Seq(rankHandle(2)),
        Seq(v(who, "value", ujson.Num(value))),
        None
      )
    )
    assertEquals(noRank.status, VerificationStatus.Unsupported, noRank.reasons)
    // Rank 1 claimed as a value against the rank-2 item: conflicting.
    val wrongRank = check(
      DraftClaim(
        ClaimType.Ranking,
        s"$name ranks 1st by coauthors per paper.",
        Seq(rankHandle(2)),
        Seq(v(who, "rank", ujson.Num(1))),
        None
      )
    )
    assertEquals(wrongRank.status, VerificationStatus.Conflicting, wrongRank.reasons)
    // The true position verifies.
    val right = check(
      DraftClaim(
        ClaimType.Ranking,
        s"$name ranks second by coauthors per paper.",
        Seq(rankHandle(2)),
        Seq(v(who, "rank", ujson.Num(2))),
        None
      )
    )
    assertEquals(right.status, VerificationStatus.Verified, right.reasons)
  }

  test("F3: 'one', 'a single', 'a dozen', words above twenty and full-width digits are checked") {
    Seq(
      "Ada Graphwell has one distinct coauthor.",
      "Ada Graphwell has a single distinct coauthor.",
      "Ada Graphwell has a dozen distinct coauthors.",
      "Ada Graphwell has thirty distinct coauthors.",
      "Ada Graphwell has twenty-one distinct coauthors.",
      "Ada Graphwell has ７ distinct coauthors."
    ).foreach { text =>
      val c = check(DraftClaim(ClaimType.Metric, text, Seq(metricOf(ada)), Nil, None))
      assertNotEquals(c.status, VerificationStatus.Verified, s"$text: ${c.reasons}")
    }
    val n = stored(ada, "distinctCoauthorCount")
    val fullWidth = n.toString.map(ch => (ch - '0' + 0xff10).toChar)
    val okFull = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $fullWidth distinct coauthors.",
        Seq(metricOf(ada)),
        Seq(v(ada, "distinctCoauthorCount", ujson.Num(n.toDouble))),
        None
      )
    )
    assertEquals(okFull.status, VerificationStatus.Verified, okFull.reasons)
  }

  test("F3: an approximate number word that cannot be checked makes the claim UNSUPPORTED") {
    val n = stored(ada, "distinctCoauthorCount")
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $n distinct coauthors across hundreds of papers.",
        Seq(metricOf(ada)),
        Seq(v(ada, "distinctCoauthorCount", ujson.Num(n.toDouble))),
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
  }

  test("F3: NumberScan reads ordinals, compounds and non-ASCII digits") {
    val s = NumberScan.scan(
      "the 2nd and twelfth of twenty-one, a dozen, one, ３ and ٤, hundreds"
    )
    assertEquals(s.ordinals.toSet, Set(2.0, 12.0))
    assert(Set(21.0, 12.0, 1.0, 3.0, 4.0).subsetOf(s.cardinals.toSet), s)
    assertEquals(s.uncheckable, 1)
  }

  // ---- Review round 2: R3 clause-level number binding --------------------------------------

  private def metricClaim(text: String, handles: Seq[String], values: Seq[ClaimValue]) =
    check(DraftClaim(ClaimType.Metric, text, handles, values, None))

  test("R3(a): numbers swapped between the researchers of their clauses are rejected") {
    val pa = stored(ada, "publicationCount")
    val pb = stored(ben, "publicationCount")
    assertNotEquals(pa, pb, "the fixture must give them different counts")
    val values = Seq(
      v(ada, "publicationCount", ujson.Num(pa.toDouble)),
      v(ben, "publicationCount", ujson.Num(pb.toDouble))
    )
    val handles = Seq(metricOf(ada), metricOf(ben))
    val unbound =
      "a number is not bound to a value of the researcher and metric named in its clause"
    val swapped =
      metricClaim(s"Ada Graphwell has $pb publications and Ben Spectral has $pa", handles, values)
    assertEquals(swapped.status, VerificationStatus.Unsupported, swapped.reasons)
    // Fix round 3: v7 rule 10 also refuses both values in one claim, so the rule 3 reason is
    // asserted explicitly to keep this test about clause binding.
    assert(swapped.reasons.contains(unbound), swapped.reasons)
    val swapped2 =
      metricClaim(
        s"Ada Graphwell has $pb publications and Ben Spectral has $pa publications.",
        handles,
        values
      )
    assertEquals(swapped2.status, VerificationStatus.Unsupported, swapped2.reasons)
    assert(swapped2.reasons.contains(unbound), swapped2.reasons)
    // Changed in fix round 3 (was VERIFIED): both values in one claim are now withheld by rule 10
    // alone; rule 3 accepts the binding (no rule 3 reason).
    val right =
      metricClaim(
        s"Ada Graphwell has $pa publications and Ben Spectral has $pb publications.",
        handles,
        values
      )
    assertEquals(right.status, VerificationStatus.Unsupported, right.reasons)
    assertEquals(right.reasons, Seq(ClaimVerifier.StructuralComparisonReason))
    // Each value in its own claim verifies.
    assertEquals(
      metricClaim(s"Ada Graphwell has $pa publications.", handles, values.take(1)).status,
      VerificationStatus.Verified
    )
    assertEquals(
      metricClaim(s"Ben Spectral has $pb publications.", handles, values.drop(1)).status,
      VerificationStatus.Verified
    )
  }

  test("R3(b): a number whose metric word names another field is rejected") {
    val pa = stored(ada, "publicationCount")
    val wrong = metricClaim(
      s"Ada Graphwell has $pa distinct coauthors.",
      Seq(metricOf(ada)),
      Seq(v(ada, "publicationCount", ujson.Num(pa.toDouble)))
    )
    assertEquals(wrong.status, VerificationStatus.Unsupported, wrong.reasons)
    val right = metricClaim(
      s"Ada Graphwell has $pa publications.",
      Seq(metricOf(ada)),
      Seq(v(ada, "publicationCount", ujson.Num(pa.toDouble)))
    )
    assertEquals(right.status, VerificationStatus.Verified, right.reasons)
  }

  test("R3: a number with no metric word in its clause is rejected") {
    val pa = stored(ada, "publicationCount")
    val c = metricClaim(
      s"Ada Graphwell scores $pa.",
      Seq(metricOf(ada)),
      Seq(v(ada, "publicationCount", ujson.Num(pa.toDouble)))
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
    assert(c.reasons.exists(_.contains("no metric word")), c.reasons)
  }

  test("R3: a per-researcher number in a clause naming two researchers is ambiguous") {
    val pa = stored(ada, "publicationCount")
    val c = metricClaim(
      s"Ada Graphwell, unlike Ben Spectral, has $pa publications.",
      Seq(metricOf(ada), metricOf(ben)),
      Seq(v(ada, "publicationCount", ujson.Num(pa.toDouble)))
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
    assert(c.reasons.exists(_.contains("more than one researcher")), c.reasons)
  }

  test("R3: a clause without a name takes its sentence's single named researcher") {
    val pa = stored(ada, "publicationCount")
    val dc = stored(ada, "distinctCoauthorCount")
    val c = metricClaim(
      s"Ada Graphwell has $pa publications and $dc distinct coauthors.",
      Seq(metricOf(ada)),
      Seq(
        v(ada, "publicationCount", ujson.Num(pa.toDouble)),
        v(ada, "distinctCoauthorCount", ujson.Num(dc.toDouble))
      )
    )
    assertEquals(c.status, VerificationStatus.Verified, c.reasons)
  }

  // ---- Review round 2: R1 superlative and structural wording -------------------------------

  test("R1(c): a superlative resting on a metric item (not ranking evidence) is rejected") {
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        "Ada Graphwell has the most distinct coauthors in the subset.",
        Seq(metricOf(ada)),
        Nil,
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
  }

  test("R1: superlatives need ranking evidence about the named researcher and a bound rank") {
    val first = rankLine(1)
    val who = first.subjects.head
    val name = first.fact("displayName").collect { case FactValue.Txt(s) => s }.get
    val positive = check(
      DraftClaim(
        ClaimType.Ranking,
        s"$name has the most coauthors per paper.",
        Seq(rankHandle(1)),
        Seq(v(who, "rank", ujson.Num(1))),
        None
      )
    )
    assertEquals(positive.status, VerificationStatus.Verified, positive.reasons)
    // Ranking evidence cited, but about someone else (wrong researcher).
    assertNotEquals(who, ada)
    val wrongPerson = check(
      DraftClaim(
        ClaimType.Ranking,
        "Ada Graphwell has the most coauthors per paper.",
        Seq(rankHandle(1)),
        Seq(v(who, "rank", ujson.Num(1))),
        None
      )
    )
    assertEquals(wrongPerson.status, VerificationStatus.Unsupported, wrongPerson.reasons)
    // Ranking evidence about the right person but no bound rank value.
    val noRank = check(
      DraftClaim(
        ClaimType.Ranking,
        s"$name has the most coauthors per paper.",
        Seq(rankHandle(1)),
        Nil,
        None
      )
    )
    assertEquals(noRank.status, VerificationStatus.Unsupported, noRank.reasons)
  }

  test("R1(d): a semantic description of a shared component is UNSUPPORTED") {
    val c = check(
      DraftClaim(
        ClaimType.SemanticDescription,
        "Ada Graphwell and Ben Spectral are in the same connected component.",
        Seq(metricOf(ada), semOf(ben)),
        Nil,
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
  }

  test(
    "R1: component wording needs component IDs for every named researcher, matching the statement"
  ) {
    val text = "Ada Graphwell and Ben Spectral are in the same connected component."
    // v4: a component claim needs bound values, so the positive cases carry both stored IDs.
    val both = check(
      DraftClaim(
        ClaimType.Component,
        text,
        Seq(metricOf(ada), metricOf(ben)),
        idValues("componentId", ada, ben),
        None
      )
    )
    assertEquals(both.status, VerificationStatus.Verified, both.reasons)
    val onlyOne = check(DraftClaim(ClaimType.Component, text, Seq(metricOf(ada)), Nil, None))
    assertEquals(onlyOne.status, VerificationStatus.Unsupported, onlyOne.reasons)
    val fay = res("fay").value
    // Both stored IDs are bound, so rule 7b is satisfied and only the membership check
    // (the IDs differ, so "same" is false) can reject this claim.
    val mismatched = check(
      DraftClaim(
        ClaimType.Component,
        "Ada Graphwell and Fay Lingua are in the same connected component.",
        Seq(metricOf(ada), metricOf(fay)),
        idValues("componentId", ada, fay),
        None
      )
    )
    assertEquals(mismatched.status, VerificationStatus.Unsupported, mismatched.reasons)
    assert(mismatched.reasons.exists(_.contains(ComponentMembershipReason)), mismatched.reasons)
    assert(!mismatched.reasons.exists(_.contains(NoBoundValueReason)), mismatched.reasons)
    val different = check(
      DraftClaim(
        ClaimType.Component,
        "Ada Graphwell and Fay Lingua are in different connected components.",
        Seq(metricOf(ada), metricOf(fay)),
        idValues("componentId", ada, fay),
        None
      )
    )
    assertEquals(different.status, VerificationStatus.Verified, different.reasons)
    val wrongKind = check(
      DraftClaim(ClaimType.Component, text, Seq(handle(_.kind == EvidenceKind.Path)), Nil, None)
    )
    assertEquals(wrongKind.status, VerificationStatus.Unsupported, wrongKind.reasons)
  }

  test(
    "R1: community wording needs community IDs for every named researcher, matching the statement"
  ) {
    val fay = res("fay").value
    val same = check(
      DraftClaim(
        ClaimType.Community,
        "Ada Graphwell and Ben Spectral are in the same community.",
        Seq(metricOf(ada), metricOf(ben)),
        idValues("communityId", ada, ben),
        None
      )
    )
    assertEquals(same.status, VerificationStatus.Verified, same.reasons)
    // Both stored IDs are bound, so rule 7b is satisfied and only the membership check
    // (the IDs differ, so "same" is false) can reject this claim.
    val wrongSame = check(
      DraftClaim(
        ClaimType.Community,
        "Ada Graphwell and Fay Lingua are in the same community.",
        Seq(metricOf(ada), metricOf(fay)),
        idValues("communityId", ada, fay),
        None
      )
    )
    assertEquals(wrongSame.status, VerificationStatus.Unsupported, wrongSame.reasons)
    assert(wrongSame.reasons.exists(_.contains(CommunityMembershipReason)), wrongSame.reasons)
    assert(!wrongSame.reasons.exists(_.contains(NoBoundValueReason)), wrongSame.reasons)
    val onlyOne = check(
      DraftClaim(
        ClaimType.Community,
        "Ada Graphwell and Ben Spectral are in the same community.",
        Seq(metricOf(ada)),
        Nil,
        None
      )
    )
    assertEquals(onlyOne.status, VerificationStatus.Unsupported, onlyOne.reasons)
  }

  test("R1: path wording needs path evidence whose endpoints are the named researchers") {
    val path = handle(_.kind == EvidenceKind.Path)
    val len = bundle.handles(path).fact("pathLength").collect { case FactValue.Whole(n) => n }.get
    val positive = check(
      DraftClaim(
        ClaimType.Path,
        s"The path from Ada Graphwell to Dee Ledger has $len hops.",
        Seq(path),
        Seq(v(ada, "pathLength", ujson.Num(len.toDouble))),
        None
      )
    )
    assertEquals(positive.status, VerificationStatus.Verified, positive.reasons)
    val wrongEndpoint = check(
      DraftClaim(
        ClaimType.Path,
        s"The path from Ada Graphwell to Ben Spectral has $len hops.",
        Seq(path),
        Seq(v(ada, "pathLength", ujson.Num(len.toDouble))),
        None
      )
    )
    assertEquals(wrongEndpoint.status, VerificationStatus.Unsupported, wrongEndpoint.reasons)
    val wrongKind = check(
      DraftClaim(
        ClaimType.Metric,
        "Ada Graphwell and Dee Ledger are linked by a short path.",
        Seq(metricOf(ada)),
        Nil,
        None
      )
    )
    assertEquals(wrongKind.status, VerificationStatus.Unsupported, wrongKind.reasons)
  }

  test("R1: bridge wording stays UNSUPPORTED without bridge evidence, whatever else is cited") {
    val c = check(
      DraftClaim(
        ClaimType.Ranking,
        "Ada Graphwell is a bridge between communities.",
        Seq(metricOf(ada), rankHandle(1)),
        Nil,
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
  }

  // ---- Review R4 and fix round (v5, rule 9): comparison and change-over-time wording --------
  //
  // Every rule 9 case below is isolated: its control (the same claim without the comparison or
  // trend wording) VERIFIES, every named researcher has a valid bound value, and the comparison
  // claim is rejected with exactly one reason, the rule 9 reason.

  private val W1 = CollabWorld.W1
  private val W2 = CollabWorld.W2
  private val ComparisonReason = ClaimVerifier.ComparisonReason

  private val StructuralReason = ClaimVerifier.StructuralComparisonReason

  /** `alsoStructural`: both claims bind one metric for two researchers (or for one researcher in
    * two windows). Fix round 3 (v7): rule 10 is applied to the whole claim, so such a control no
    * longer VERIFIES; it is UNSUPPORTED with exactly the rule 10 reason, and the comparison with
    * exactly rule 9's and rule 10's. The wording therefore still adds exactly the rule 9 reason.
    * (Fix round 2 had `alsoStructural` mean "the comparison clause also states one metric for two
    * researchers"; v7 decides it by the bound values. Each case passing `true` is listed in the
    * round's report.) Without it the control VERIFIES and the comparison gets rule 9's reason only.
    */
  private def assertIsolated(
      control: DraftClaim,
      comparison: DraftClaim,
      alsoStructural: Boolean = false
  ): Unit =
    val ok = check(control)
    if alsoStructural then
      assertEquals(
        ok.status,
        VerificationStatus.Unsupported,
        s"control '${control.text}': ${ok.reasons}"
      )
      assertEquals(ok.reasons, Seq(StructuralReason), s"control '${control.text}'")
    else
      assertEquals(
        ok.status,
        VerificationStatus.Verified,
        s"control '${control.text}': ${ok.reasons}"
      )
    val c = check(comparison)
    assertEquals(c.status, VerificationStatus.Unsupported, s"'${comparison.text}': ${c.reasons}")
    val expected =
      if alsoStructural then Seq(ComparisonReason, StructuralReason) else Seq(ComparisonReason)
    assertEquals(c.reasons, expected, s"'${comparison.text}'")

  private lazy val pa = stored(ada, "publicationCount")
  private lazy val pb = stored(ben, "publicationCount")
  private def pubValues = Seq(
    v(ada, "publicationCount", ujson.Num(pa.toDouble)),
    v(ben, "publicationCount", ujson.Num(pb.toDouble))
  )
  private def pubClaim(text: String, uncertainty: Option[String] = None) =
    DraftClaim(ClaimType.Metric, text, Seq(metricOf(ada), metricOf(ben)), pubValues, uncertainty)
  private def bothPubs =
    s"Ada Graphwell has $pa publications and Ben Spectral has $pb publications."

  /** One value (Ada's publication count) in its own claim (fix round 3). */
  private def adaPubClaim(text: String, uncertainty: Option[String] = None) =
    DraftClaim(ClaimType.Metric, text, Seq(metricOf(ada)), pubValues.take(1), uncertainty)
  private def adaPubs = s"Ada Graphwell has $pa publications."

  test("R4 example 1: a trend claim with no bound values is UNSUPPORTED (rule 7b and rule 9)") {
    val c = check(
      DraftClaim(
        ClaimType.Temporal,
        "Ada Graphwell's distinct coauthors fell between 2016-2020 and 2021-2025.",
        Seq(metricOf(ada, W1), metricOf(ada, W2)),
        Nil,
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
    assert(c.reasons.contains(ComparisonReason), c.reasons)
    assert(c.reasons.exists(_.contains(NoBoundValueReason)), c.reasons)
  }

  test("R4 example 2 (v5): a comparison with a bound value for each researcher is UNSUPPORTED") {
    // Fixed in the fix round: the v4 case had no values, so rule 7b rejected it on its own.
    val dca = stored(ada, "distinctCoauthorCount")
    val dcb = stored(ben, "distinctCoauthorCount")
    val values = Seq(
      v(ada, "distinctCoauthorCount", ujson.Num(dca.toDouble)),
      v(ben, "distinctCoauthorCount", ujson.Num(dcb.toDouble))
    )
    def claim(text: String) =
      DraftClaim(ClaimType.Metric, text, Seq(metricOf(ada), metricOf(ben)), values, None)
    assertIsolated(
      claim(
        s"Ada Graphwell has $dca distinct coauthors and Ben Spectral has $dcb distinct coauthors."
      ),
      claim("Ada Graphwell has more distinct coauthors than Ben Spectral."),
      alsoStructural = true
    )
  }

  test("R4 (v5): a comparison is withheld even with a bound value on each side") {
    assert(pb > pa, "the fixture gives Ben Spectral more publications than Ada Graphwell")
    // True direction, both sides bound: v4 verified this; v5 withholds it.
    assertIsolated(
      pubClaim(bothPubs),
      pubClaim(s"$bothPubs Ben Spectral has more publications than Ada Graphwell."),
      alsoStructural = true
    )
    // One side stated, both bound (the v4 case bound only Ada, so rule 4 rejected it on its own).
    // Fix round 3: both values are bound, so rule 10 (v7, whole claim) fires on both claims.
    assertIsolated(
      pubClaim(s"Ada Graphwell has $pa publications."),
      pubClaim(s"Ada Graphwell has $pa publications. That is fewer than Ben Spectral."),
      alsoStructural = true
    )
  }

  private def trendValues = Seq(
    v(
      ada,
      "distinctCoauthorCount",
      ujson.Num(stored(ada, "distinctCoauthorCount", W1).toDouble),
      W1
    ),
    v(
      ada,
      "distinctCoauthorCount",
      ujson.Num(stored(ada, "distinctCoauthorCount", W2).toDouble),
      W2
    )
  )
  private def trendClaim(text: String, values: Seq[ClaimValue] = trendValues) =
    DraftClaim(ClaimType.Temporal, text, Seq(metricOf(ada, W1), metricOf(ada, W2)), values, None)
  private def bothWindows =
    val n1 = stored(ada, "distinctCoauthorCount", W1)
    val n2 = stored(ada, "distinctCoauthorCount", W2)
    s"Ada Graphwell had $n1 distinct coauthors in 2016-2020 and $n2 distinct coauthors in 2021-2025."

  test("R4 (v5): a trend is withheld even with a bound value for each window") {
    // v4 verified "changed from 2016-2020 to 2021-2025" with both windows bound; v5 withholds it.
    // Fix round 3: both windows are bound, so rule 10 (v7, whole claim) fires on both claims.
    assertIsolated(
      trendClaim(bothWindows),
      trendClaim(s"$bothWindows The count changed from 2016-2020 to 2021-2025."),
      alsoStructural = true
    )
    val n2 = stored(ada, "distinctCoauthorCount", W2)
    assertIsolated(
      trendClaim(s"Ada Graphwell had $n2 distinct coauthors in 2021-2025."),
      trendClaim(
        s"Ada Graphwell had $n2 distinct coauthors in 2021-2025. The count fell from 2016-2020 to 2021-2025."
      ),
      alsoStructural = true
    )
    // One window bound: the control VERIFIES and the wording alone withholds the trend.
    val w2Only = Seq(trendValues(1))
    assertIsolated(
      trendClaim(s"Ada Graphwell had $n2 distinct coauthors in 2021-2025.", w2Only),
      trendClaim(
        s"Ada Graphwell had $n2 distinct coauthors in 2021-2025. The count fell in 2021-2025.",
        w2Only
      )
    )
  }

  test("v5: a wrong-direction comparison with correct values is withheld (Ben 5, Ada 4)") {
    assertEquals((pa, pb), (4L, 5L), "fixture counts")
    assertIsolated(
      pubClaim(bothPubs),
      pubClaim(s"$bothPubs Ada Graphwell has more publications than Ben Spectral."),
      alsoStructural = true
    )
  }

  test("v5: a pronoun comparison naming nobody is withheld") {
    // v6: a sentence naming nobody refers to every bound researcher, so rule 10 fires too.
    assertIsolated(
      pubClaim(bothPubs),
      pubClaim(s"$bothPubs She has more publications than him."),
      alsoStructural = true
    )
  }

  test("v5: 'twice as many' is withheld") {
    assertIsolated(
      pubClaim(bothPubs),
      pubClaim(s"$bothPubs Ben Spectral has twice as many publications as Ada Graphwell."),
      alsoStructural = true
    )
  }

  test("v5: trend wording ('rose from ... to ...', 'went up') is withheld") {
    // v6: the first sentence names both windows in one clause, so rule 10 fires too; the other two
    // name one window per clause. Fix round 3 (v7): rule 10 looks at the whole claim, whose values
    // cover both windows, so it fires for all three (the last two changed from `false`).
    Seq(
      s"$bothWindows Her distinct coauthor count rose from 2016-2020 to 2021-2025." -> true,
      s"$bothWindows Her distinct coauthor count went up in 2021-2025." -> true,
      s"$bothWindows Her distinct coauthors increased between 2016-2020 and 2021-2025." -> true
    ).foreach((t, structural) =>
      assertIsolated(trendClaim(bothWindows), trendClaim(t), alsoStructural = structural)
    )
  }

  test("v5: 'versus' and 'vs' are withheld") {
    Seq(
      s"$bothPubs Ada Graphwell versus Ben Spectral is the pairing asked about.",
      s"$bothPubs Ada Graphwell vs Ben Spectral is the pairing asked about.",
      s"$bothPubs It is Ada Graphwell vs. Ben Spectral."
    ).foreach(t => assertIsolated(pubClaim(bothPubs), pubClaim(t), alsoStructural = true))
  }

  test("v5: a comparison in the uncertainty note is withheld") {
    assertIsolated(
      pubClaim(bothPubs),
      pubClaim(bothPubs, Some("She may have more publications than him in later years.")),
      alsoStructural = true
    )
  }

  test("v5: a no-value claim type (coauthorship) worded as a comparison is withheld") {
    def hop(i: Long) = handle(e =>
      e.kind == EvidenceKind.Coauthorship && e.fact("hopIndex").contains(FactValue.Whole(i)) &&
        e.fact("fromId").isDefined && bundle.deterministic.exists(p =>
          p.kind == EvidenceKind.Path && p.fact("toId").contains(FactValue.Txt(res("dee").value))
            && e.subjects.forall(p.subjects.contains)
        )
    )
    def coauth(text: String) =
      DraftClaim(ClaimType.Coauthorship, text, Seq(hop(1), hop(2)), Nil, None)
    assertIsolated(
      coauth(
        "Ada Graphwell coauthored with Cleo Walker, and Cleo Walker coauthored with Dee Ledger."
      ),
      coauth(
        "Ada Graphwell coauthored with Cleo Walker more often than Cleo Walker coauthored with Dee Ledger."
      )
    )
  }

  test("v5: every listed comparison or trend word is withheld, case-insensitively") {
    Seq(
      "than",
      "more",
      "MORE",
      "fewer",
      "less",
      "greater",
      "higher",
      "lower",
      "versus",
      "vs",
      "twice",
      "double",
      "doubled",
      "half",
      "halved",
      "times as",
      "exceeds",
      "exceeded",
      "outnumbers",
      "grew",
      "grows",
      "growing",
      "rose",
      "Rose",
      "rises",
      "fell",
      "falls",
      "falling",
      "climbed",
      "went up",
      "Went Down",
      "increased",
      "increasing",
      "decreased",
      "declined",
      "declining",
      "dropped",
      "drops"
    ).foreach { w =>
      // Fix round 3: both values bound, so rule 10 (v7) fires too (was rule 9 alone).
      assertIsolated(pubClaim(bothPubs), pubClaim(s"$bothPubs Note: $w."), alsoStructural = true)
      // One value bound: the control VERIFIES and the word alone withholds the claim.
      assertIsolated(adaPubClaim(adaPubs), adaPubClaim(s"$adaPubs Note: $w."))
    }
  }

  test("v5: word boundaries: words that only contain a listed word are not comparisons") {
    Seq("moreover", "furthermore", "behalf", "regardless", "unless", "arose", "prose").foreach {
      w =>
        // Fix round 3: the one-value claim VERIFIES (was the two-value claim, which v7's rule 10
        // now withholds); the two-value claim gets the rule 10 reason only, never rule 9's.
        val c = check(adaPubClaim(s"$adaPubs Note: $w."))
        assertEquals(c.status, VerificationStatus.Verified, s"$w: ${c.reasons}")
        assertEquals(check(pubClaim(s"$bothPubs Note: $w.")).reasons, Seq(StructuralReason), w)
    }
  }

  test(
    "v5: a rank claim backed by ranking evidence still VERIFIES; with comparison wording it does not"
  ) {
    val first = rankLine(1)
    val who = first.subjects.head
    val name = first.fact("displayName").collect { case FactValue.Txt(s) => s }.get
    def rankClaim(text: String) =
      DraftClaim(
        ClaimType.Ranking,
        text,
        Seq(rankHandle(1)),
        Seq(v(who, "rank", ujson.Num(1))),
        None
      )
    // Fix round 2: "by coauthors per paper" (the bundle's ranking metric, average team size;
    // the word "team" is avoided because it is rule 7 structural wording).
    assertIsolated(
      rankClaim(s"$name ranks first by coauthors per paper."),
      rankClaim(s"$name ranks first by coauthors per paper, with more than anyone else.")
    )
    assertIsolated(
      rankClaim(s"$name ranks first by coauthors per paper."),
      rankClaim(s"$name ranks first by coauthors per paper, higher than the others.")
    )
  }

  test("v5: bundle-known names are masked, so 'Rose Fell' is not trend wording") {
    val rose = res("rose").value
    val item = Evidence.of(
      EvidenceKind.Metric,
      Seq(rose),
      Seq("publicationCount" -> FactValue.Whole(3)),
      Seq(res("rose").asRef),
      Some(B),
      Some(scholarchain.rag.RagFixtures.runId)
    )
    val b = EvidenceBuilder.build(
      "q",
      Seq(ResolvedResearcher("Rose Fell", rose, "Rose Fell", 0.9, "evd:x")),
      Seq(item),
      Nil,
      BundleBudget()
    )
    val h = b.handleOf(item.evidenceId.value)
    def c(text: String) = ClaimVerifier
      .verify(
        Seq(
          DraftClaim(
            ClaimType.Metric,
            text,
            Seq(h),
            Seq(v(rose, "publicationCount", ujson.Num(3))),
            None
          )
        ),
        b
      )
      .head
    // Without the mask the name alone would trip the word list.
    assert(ClaimVerifier.ComparisonOrChange.findFirstIn(PlanParser.folded("Rose Fell")).isDefined)
    assertEquals(ClaimVerifier.maskNames("Rose Fell's count", Seq("rose fell")).trim, "count")
    val named = c("Rose Fell has 3 publications.")
    assertEquals(named.status, VerificationStatus.Verified, named.reasons)
    val trend = c("Rose Fell has 3 publications. Her publications rose.")
    assertEquals(trend.status, VerificationStatus.Unsupported, trend.reasons)
    assertEquals(trend.reasons, Seq(ComparisonReason))
    // Documented false positive: a first name alone is not a bundle-known name, so it is not
    // masked and the claim is withheld.
    val firstOnly = c("Rose is listed with these publications.")
    assertEquals(firstOnly.status, VerificationStatus.Unsupported, firstOnly.reasons)
    assertEquals(firstOnly.reasons, Seq(ComparisonReason))
  }

  test("v5: when every claim is a withheld comparison, the composer abstains (no verified claim)") {
    val claims = ClaimVerifier.verify(
      Seq(
        pubClaim(s"$bothPubs She has more publications than him."),
        pubClaim(s"$bothPubs Ada Graphwell has more publications than Ben Spectral.")
      ),
      bundle
    )
    assert(claims.forall(_.status == VerificationStatus.Unsupported), claims.map(_.reasons))
    val plan = CollaborationPlan(
      WorkflowVersions.QueryPlanSchema,
      "q",
      Seq(PlanOperation.MetricLookup),
      Seq("Ada Graphwell", "Ben Spectral"),
      Nil,
      None,
      None,
      None,
      None,
      10
    )
    assertEquals(AnswerComposer.compose(claims, bundle, plan), None)
  }

  test("R4: value-bearing claim types with no bound value are UNSUPPORTED") {
    Seq(
      ClaimType.Metric,
      ClaimType.Temporal,
      ClaimType.TeamSize,
      ClaimType.Component,
      ClaimType.Community
    )
      .foreach { t =>
        val c =
          check(DraftClaim(t, "Ada Graphwell is well described.", Seq(metricOf(ada)), Nil, None))
        assertEquals(c.status, VerificationStatus.Unsupported, s"${t.wire}: ${c.reasons}")
      }
    val r = check(
      DraftClaim(ClaimType.Ranking, "Ada Graphwell is listed.", Seq(rankHandle(1)), Nil, None)
    )
    assertEquals(r.status, VerificationStatus.Unsupported, r.reasons)
  }

  test(
    "R4 (rule 7b): true same-component and same-community claims with no bound value are UNSUPPORTED"
  ) {
    // Ada and Ben share both stored IDs, so the membership rule holds and only rule 7b rejects.
    Seq(
      ClaimType.Component -> "Ada Graphwell and Ben Spectral are in the same connected component.",
      ClaimType.Community -> "Ada Graphwell and Ben Spectral are in the same community."
    ).foreach { (t, text) =>
      val c = check(DraftClaim(t, text, Seq(metricOf(ada), metricOf(ben)), Nil, None))
      assertEquals(c.status, VerificationStatus.Unsupported, s"${t.wire}: ${c.reasons}")
      assert(c.reasons.exists(_.contains(NoBoundValueReason)), s"${t.wire}: ${c.reasons}")
      assert(
        !c.reasons.exists(r =>
          r.contains(ComponentMembershipReason) || r.contains(CommunityMembershipReason)
        ),
        s"${t.wire}: ${c.reasons}"
      )
    }
  }

  // ---- Fix round 2, item 1 (collab-verifier.v6, rule 10): structural comparisons ------------
  //
  // Each review example is checked three ways: as written (both layers fire, exact reasons), as a
  // variant with no listed word (rule 10 alone, exact reason), and as a variant that binds one
  // value only (the word list alone, exact reason). Every other rule passes in each case.

  private lazy val dcW1 = stored(ada, "distinctCoauthorCount", W1)
  private lazy val dcW2 = stored(ada, "distinctCoauthorCount", W2)

  test("v6 rule 10: 'went from 1 to 2' with both windows bound is UNSUPPORTED (review example)") {
    assertEquals((dcW1, dcW2), (2L, 1L), "fixture: 2 in 2016-2020, then 1 in 2021-2025")
    // As written: wrong direction, both window values cited and bound.
    val example = check(trendClaim(s"Ada Graphwell's distinct coauthors went from $dcW2 to $dcW1."))
    assertEquals(example.status, VerificationStatus.Unsupported, example.reasons)
    assertEquals(example.reasons, Seq(ComparisonReason, StructuralReason))
    // No listed word: rule 10 alone rejects it.
    val structural =
      check(trendClaim(s"Ada Graphwell's distinct coauthors were $dcW2, then $dcW1."))
    assertEquals(structural.status, VerificationStatus.Unsupported, structural.reasons)
    assertEquals(structural.reasons, Seq(StructuralReason))
    // One window bound: the word list alone ("went from", and the numeric "from N to M").
    val oneWindow = Seq(trendValues.head)
    val went = check(
      trendClaim(
        s"Ada Graphwell had $dcW1 distinct coauthors in 2016-2020. It went from there.",
        oneWindow
      )
    )
    assertEquals(went.reasons, Seq(ComparisonReason))
    val numeric = check(
      trendClaim(
        s"Ada Graphwell had from $dcW1 to $dcW1 distinct coauthors in 2016-2020.",
        oneWindow
      )
    )
    assertEquals(numeric.reasons, Seq(ComparisonReason))
    // Changed in fix round 3 (was VERIFIED): one value per clause, both windows in one claim, is
    // now withheld by rule 10 (v7, whole claim) alone. The control is one window per claim.
    val both = check(trendClaim(bothWindows))
    assertEquals(both.status, VerificationStatus.Unsupported, both.reasons)
    assertEquals(both.reasons, Seq(StructuralReason))
    assertEquals(
      check(
        trendClaim(s"Ada Graphwell had $dcW1 distinct coauthors in 2016-2020.", oneWindow)
      ).status,
      VerificationStatus.Verified
    )
  }

  test("v6 rule 10: 'leads' with both researchers bound is UNSUPPORTED (review example)") {
    val example = check(pubClaim("Ada Graphwell leads Ben Spectral in publications."))
    assertEquals(example.status, VerificationStatus.Unsupported, example.reasons)
    // Changed in fix round 3: "leads" is a first-place word now, so rule 7 rejects it too (no
    // ranking evidence), before rules 9 and 10.
    assertEquals(
      example.reasons,
      Seq(ClaimVerifier.SuperlativeReason, ComparisonReason, StructuralReason)
    )
    // No listed word: rule 10 alone.
    val structural = check(pubClaim("Ada Graphwell beats Ben Spectral in publications."))
    assertEquals(structural.status, VerificationStatus.Unsupported, structural.reasons)
    assertEquals(structural.reasons, Seq(StructuralReason))
    // One researcher bound: the word list alone ("lead", "leads").
    def adaOnly(text: String) = DraftClaim(
      ClaimType.Metric,
      text,
      Seq(metricOf(ada)),
      Seq(v(ada, "publicationCount", ujson.Num(pa.toDouble))),
      None
    )
    // Changed in fix round 3 (was rule 9 alone): "lead" and "leads" are first-place words now, so
    // rule 7 (no ranking evidence) rejects them too, before rule 9.
    Seq(
      s"Ada Graphwell leads with $pa publications.",
      s"Ada Graphwell has $pa publications and is in the lead."
    ).foreach { t =>
      val c = check(adaOnly(t))
      assertEquals(c.reasons, Seq(ClaimVerifier.SuperlativeReason, ComparisonReason), t)
    }
    // "leading" is also rule 7 superlative wording, so it is withheld for both reasons.
    val leading = check(adaOnly(s"Ada Graphwell is leading with $pa publications."))
    assertEquals(leading.status, VerificationStatus.Unsupported, leading.reasons)
    assert(leading.reasons.contains(ComparisonReason), leading.reasons)
    assertEquals(
      check(adaOnly(s"Ada Graphwell has $pa publications.")).status,
      VerificationStatus.Verified
    )
  }

  test(
    "v7 rule 10: values in separate clauses of one claim are withheld; one claim each VERIFIES"
  ) {
    // Changed in fix round 3 (v6 title: "per-value claims with each value in its own clause still
    // VERIFY"): rule 10 is applied to the whole claim, so each of these is now UNSUPPORTED with
    // the rule 10 reason only; one value per claim verifies.
    Seq(
      bothPubs,
      s"Ada Graphwell has $pa publications; Ben Spectral has $pb publications.",
      s"Ada Graphwell has $pa publications. Ben Spectral has $pb publications."
    ).foreach { t =>
      val c = check(pubClaim(t))
      assertEquals(c.status, VerificationStatus.Unsupported, s"$t: ${c.reasons}")
      assertEquals(c.reasons, Seq(StructuralReason), t)
    }
    assertEquals(check(trendClaim(bothWindows)).reasons, Seq(StructuralReason))
    assertEquals(check(adaPubClaim(adaPubs)).status, VerificationStatus.Verified)
    assertEquals(
      check(
        DraftClaim(
          ClaimType.Metric,
          s"Ben Spectral has $pb publications.",
          Seq(metricOf(ben)),
          pubValues.drop(1),
          None
        )
      ).status,
      VerificationStatus.Verified
    )
    // A clause is not ended by "while" (or a comma, "but", "whereas"): this is one clause that
    // states the same metric for both researchers, so it is withheld by rule 10 alone.
    val joined =
      check(
        pubClaim(s"Ada Graphwell has $pa publications while Ben Spectral has $pb publications.")
      )
    assertEquals(joined.reasons, Seq(StructuralReason))
    // Different metrics for one researcher in one clause are not a comparison.
    val dc = stored(ada, "distinctCoauthorCount")
    val two = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $pa publications and $dc distinct coauthors.",
        Seq(metricOf(ada)),
        Seq(
          v(ada, "publicationCount", ujson.Num(pa.toDouble)),
          v(ada, "distinctCoauthorCount", ujson.Num(dc.toDouble))
        ),
        None
      )
    )
    assertEquals(two.status, VerificationStatus.Verified, two.reasons)
  }

  test("v6 rule 10: the clause definition is mechanical (sentences, ';' and 'and')") {
    val p = NumberScan.prepare("A has 1 paper, B has 2 papers; C has 3. D has 4 and E has 5!")
    assertEquals(
      StructuralClause.clauses(p).map(_._2.trim),
      Seq("a has 1 paper, b has 2 papers", "c has 3.", "d has 4", "e has 5!")
    )
  }

  // ---- Fix round 2, item 3 (rule 9 mask, rule 12 scripts) -----------------------------------

  /** A bundle where store-sourced text holds the name "More Than": a coauthor name, a path node
    * name and a semantic `Name:` line. Only Ada is resolved.
    */
  private lazy val moreThanBundle: EvidenceBundleView =
    val mt = res("morethan").value
    val items = Seq(
      Evidence.of(
        EvidenceKind.Metric,
        Seq(ada),
        Seq("publicationCount" -> FactValue.Whole(4)),
        Seq(res("ada").asRef),
        Some(B),
        Some(scholarchain.rag.RagFixtures.runId)
      ),
      Evidence.of(
        EvidenceKind.Coauthorship,
        Seq(ada, mt),
        Seq(
          "researcherId" -> FactValue.Txt(ada),
          "coauthorId" -> FactValue.Txt(mt),
          "coauthorName" -> FactValue.Txt("More Than"),
          "jointPublicationCount" -> FactValue.Whole(1)
        ),
        Seq(res("ada").asRef, res("morethan").asRef),
        Some(B),
        None
      ),
      Evidence.of(
        EvidenceKind.Path,
        Seq(ada, mt),
        Seq(
          "fromId" -> FactValue.Txt(ada),
          "toId" -> FactValue.Txt(mt),
          "nodeIds" -> FactValue.Ids(Seq(ada, mt)),
          "nodeNames" -> FactValue.Txt("Ada Graphwell -> More Than")
        ),
        Seq(res("ada").asRef),
        Some(B),
        None
      ),
      Evidence.of(
        EvidenceKind.SemanticContext,
        Seq(mt),
        Seq("displayName" -> FactValue.Txt("More Than")),
        Seq(res("morethan").asRef),
        Some(B),
        None,
        score = Some(0.5),
        excerpt = Some("Name: More Than")
      )
    )
    EvidenceBuilder.build(
      "q",
      Seq(ResolvedResearcher("Ada Graphwell", ada, "Ada Graphwell", 0.9, "evd:x")),
      items,
      Nil,
      BundleBudget()
    )

  test("v6: a stored name 'More Than' cannot mask a comparison (coauthor, path node, semantic)") {
    val b = moreThanBundle
    assert(ClaimVerifier.knownNames(b).contains("more than"), "the stores do name 'More Than'")
    val metric =
      b.handleOf(b.deterministic.find(_.kind == EvidenceKind.Metric).get.evidenceId.value)
    // Every handle, so every store-sourced name is in the cited evidence.
    val all = b.handles.keys.toSeq.sorted
    Seq(Seq(metric), all).foreach { handles =>
      val c = ClaimVerifier
        .verify(
          Seq(
            DraftClaim(
              ClaimType.Metric,
              "Ada Graphwell has 4 publications, more than Ben Spectral.",
              handles,
              Seq(v(ada, "publicationCount", ujson.Num(4))),
              None
            )
          ),
          b
        )
        .head
      assertEquals(c.status, VerificationStatus.Unsupported, c.reasons)
      assert(c.reasons.contains(ComparisonReason), s"$handles: ${c.reasons}")
    }
    // Only resolved, cited researchers are masked.
    assertEquals(ClaimVerifier.maskableNames(b, Set(ada)), Seq("Ada Graphwell"))
    assert(
      ClaimVerifier
        .maskNames("Ada Graphwell has more than that", Seq("ada graphwell"))
        .contains("more than")
    )
  }

  test("v6 rule 12: a Cyrillic look-alike ('mоre') or a zero-width split is rejected") {
    val cyrillicO = "о"
    assertNotEquals(s"m${cyrillicO}re", "more")
    def adaPubs(text: String) = check(
      DraftClaim(
        ClaimType.Metric,
        text,
        Seq(metricOf(ada)),
        Seq(v(ada, "publicationCount", ujson.Num(pa.toDouble))),
        None
      )
    )
    assertEquals(
      adaPubs(s"Ada Graphwell has $pa publications.").status,
      VerificationStatus.Verified
    )
    Seq(
      s"Ada Graphwell has $pa publications, m${cyrillicO}re than Ben Spectral.",
      s"Ada Graphwell has $pa publications, mo​re than Ben Spectral.",
      s"Ada Graphwell has $pa publications. Note: m${cyrillicO}re."
    ).foreach { t =>
      val c = adaPubs(t)
      assertEquals(c.status, VerificationStatus.Unsupported, s"$t: ${c.reasons}")
      assert(c.reasons.contains(ClaimVerifier.ScriptReason), s"$t: ${c.reasons}")
    }
    // Isolated: nothing but the look-alike letter is wrong here.
    assertEquals(
      adaPubs(s"Ada Graphwell has $pa publications. Note: m${cyrillicO}re.").reasons,
      Seq(ClaimVerifier.ScriptReason)
    )
    // Accented Latin letters are Latin; digits of other scripts are not letters.
    assert(!ClaimVerifier.hasForeignLetters("José Müller has ٤ papers", Nil))
    // A non-Latin letter inside a cited researcher's name is allowed, and only there.
    assert(!ClaimVerifier.hasForeignLetters("Иван Петров has 3 papers", Seq("Иван Петров")))
    assert(
      ClaimVerifier.hasForeignLetters(
        s"Иван Петров has 3 papers, m${cyrillicO}re",
        Seq("Иван Петров")
      )
    )
  }

  // ---- Fix round 2, item 2 (rule 11): shared ranks -------------------------------------------

  /** A ranking bundle over `items` with display names from `names`, resolving `resolvedIds`. */
  private def rankingBundle(
      items: Seq[scholarchain.storage.dynamodb.ResearcherMetricItem],
      names: Map[String, String],
      metric: RankingMetric,
      limit: Int
  ): EvidenceBundleView =
    import scholarchain.storage.ports.{GraphReader, ReadQuery, GraphParam}
    val graph: GraphReader = (q: ReadQuery) =>
      val id = q.parameters.get("researcherId").collect { case GraphParam.Str(s) => s }
      Right(
        id.flatMap(names.get)
          .filter(_ => q.text == scholarchain.storage.neptune.GraphQueries.ResearcherText)
          .toSeq
          .map(n =>
            ujson.Obj("researcherId" -> id.get, "properties" -> ujson.Obj("displayName" -> n))
          )
      )
    val store = scholarchain.storage.dynamodb.ResearcherMetricCacheStore(
      scholarchain.storage.fakes.InMemoryKvTable(
        scholarchain.storage.dynamodb.TableSchemas.ResearcherMetricCache
      )
    )
    val agent = RankingAgent(
      scholarchain.storage.fakes.InMemoryMetricRanking(items),
      CollaborationMetricsAgent(store),
      PathFinderAgent(graph, GraphLimits(), CollabWorld.tickingClock())
    )
    val out = ok(agent.rank(metric, B, limit))
    EvidenceBuilder.build(
      "q",
      out.evidence
        .filter(_.kind == EvidenceKind.Ranking)
        .map(e => ResolvedResearcher("q", e.subjects.head, names(e.subjects.head), 0.9, "evd:x")),
      out.evidence,
      Nil,
      BundleBudget(maxDeterministic = 200)
    )

  private def rankItem(b: EvidenceBundleView, id: String) =
    b.deterministic.find(e => e.kind == EvidenceKind.Ranking && e.subjects == Seq(id)).get

  private def rankClaimOn(b: EvidenceBundleView, id: String, text: String, rank: Long) =
    val r = rankItem(b, id)
    val m = b.deterministic.find(e => e.kind == EvidenceKind.Metric && e.subjects == Seq(id)).get
    ClaimVerifier
      .verify(
        Seq(
          DraftClaim(
            ClaimType.Ranking,
            text,
            Seq(b.handleOf(r.evidenceId.value), b.handleOf(m.evidenceId.value)),
            Seq(v(id, "rank", ujson.Num(rank.toDouble))),
            None
          )
        ),
        b
      )
      .head

  test("v6 rule 11: 30 researchers tied at the top coreness: 'highest' and 'first' are refused") {
    val letters = (0 until 35).map(i => s"${('A' + i / 26).toChar}${('a' + i % 26).toChar}")
    val base = CollabWorld.metric(CollabWorld.person("ada"), B)
    val items = letters.zipWithIndex.map((l, i) =>
      base.copy(researcherId = res(s"tie-$l"), coreness = Some(if i < 30 then 5 else 2))
    )
    val names = letters.map(l => res(s"tie-$l").value -> s"Tied $l").toMap
    val b = rankingBundle(items, names, RankingMetric.Coreness, 10)
    val ranks = b.deterministic.filter(_.kind == EvidenceKind.Ranking)
    assertEquals(ranks.size, 10)
    // Competition ranks: every returned researcher shares rank 1, and the full list may hide more.
    assert(ranks.forall(_.fact("rank").contains(FactValue.Whole(1))), ranks.map(_.statement))
    assert(ranks.forall(_.fact("rankShared").contains(FactValue.Flag(true))))
    assert(ranks.forall(_.fact("rankTiedCount").contains(FactValue.Whole(10))))
    // The store's tie-break (smallest ID first) is not a ranking: its first item is refused.
    val first = ranks.head.subjects.head
    val name = names(first)
    Seq(
      s"$name has the highest coreness.",
      s"$name ranks first by coreness.",
      s"$name is in 1st place by coreness.",
      s"$name is the top researcher by coreness."
    ).foreach { t =>
      val c = rankClaimOn(b, first, t, 1)
      assertEquals(c.status, VerificationStatus.Unsupported, s"$t: ${c.reasons}")
      assertEquals(c.reasons, Seq(ClaimVerifier.SharedRankReason), t)
    }
    // Not full: 30 returned, all tied, so the tie count is exact.
    val all = rankingBundle(items, names, RankingMetric.Coreness, 50)
    val r = rankItem(all, first)
    assertEquals(r.fact("rankTiedCount"), Some(FactValue.Whole(30)))
    assertEquals(r.fact("rankShared"), Some(FactValue.Flag(true)))
    // The two-way tie further down (coreness 2) is rank 31.
    assertEquals(
      rankItem(all, res(s"tie-${letters(30)}").value).fact("rank"),
      Some(FactValue.Whole(31))
    )
  }

  test("v6 rule 11: a unique top verifies; a tie below the top gives equal ranks") {
    val items = CollabWorld.people.filter(_.inGraph).map(CollabWorld.metric(_, B))
    val names = CollabWorld.people.map(p => p.id.value -> p.name).toMap
    val b = rankingBundle(items, names, RankingMetric.WeightedDegree, 10)
    def rankOf(k: String) = rankItem(b, res(k).value).fact("rank")
    def shared(k: String) = rankItem(b, res(k).value).fact("rankShared")
    // Ben 6; Ada, Eli and Gus 5; Cleo and Dee 4.
    assertEquals(rankOf("ben"), Some(FactValue.Whole(1)))
    assertEquals(shared("ben"), Some(FactValue.Flag(false)))
    Seq("ada", "eli", "gus").foreach { k =>
      assertEquals(rankOf(k), Some(FactValue.Whole(2)), k)
      assertEquals(shared(k), Some(FactValue.Flag(true)), k)
    }
    Seq("cleo", "dee").foreach(k => assertEquals(rankOf(k), Some(FactValue.Whole(5)), k))
    val top = rankClaimOn(b, res("ben").value, "Ben Spectral has the highest weighted degree.", 1)
    assertEquals(top.status, VerificationStatus.Verified, top.reasons)
    val firstWord =
      rankClaimOn(b, res("ben").value, "Ben Spectral ranks first by weighted degree.", 1)
    assertEquals(firstWord.status, VerificationStatus.Verified, firstWord.reasons)
    // A shared position that is not first place may be stated; first-place wording may not.
    val second =
      rankClaimOn(b, res("ada").value, "Ada Graphwell ranks second by weighted degree.", 2)
    assertEquals(second.status, VerificationStatus.Verified, second.reasons)
    val topOfTie =
      rankClaimOn(b, res("ada").value, "Ada Graphwell is the best of those ranked second.", 2)
    assertEquals(topOfTie.reasons, Seq(ClaimVerifier.SharedRankReason))
  }

  test("v6: CompetitionRank: equal values share a rank; a full list's last group is shared") {
    def places(vs: Seq[Double], limit: Int) =
      CompetitionRank.of(vs, limit).map(p => (p.rank, p.tiedCount, p.shared))
    assertEquals(
      places(Seq(5, 3, 3, 3, 1), 10),
      Seq(
        (Some(1L), 1L, false),
        (Some(2L), 3L, true),
        (Some(2L), 3L, true),
        (Some(2L), 3L, true),
        (Some(5L), 1L, false)
      )
    )
    // Full list: the last value may continue beyond the cut-off.
    assertEquals(places(Seq(5, 4, 3), 3).last, (Some(3L), 1L, true))
    assertEquals(places(Seq(5, 4, 3), 3).head, (Some(1L), 1L, false))
    // Equal at four decimals is a tie; a missing value gets no rank.
    assertEquals(places(Seq(1.33331, 1.33334), 5).map(_._1), Seq(Some(1L), Some(1L)))
    assertEquals(places(Seq(2.0, Double.NaN), 5).last, (None, 1L, true))
  }

  // ---- Fix round 3, major 1 (collab-verifier.v7, rule 10 on the whole claim) ----------------
  //
  // The reviewer's four cases, each with correct values (Ada 4 publications, Ben 5; Ada 2
  // distinct coauthors in 2016-2020 and 1 in 2021-2025), every value bound, no rule 9 word: v6
  // verified all four. Each is now UNSUPPORTED with exactly the rule 10 reason.

  test("v7 rule 10: a verdict in its own clause or sentence is refused (reviewer cases)") {
    assertEquals((pa, pb, dcW1, dcW2), (4L, 5L, 2L, 1L), "fixture counts")
    val cases = Seq(
      pubClaim(
        "Ada Graphwell has 4 publications and Ben Spectral has 5 publications and Ada Graphwell is ahead."
      ),
      trendClaim(
        "Ada Graphwell had 2 distinct coauthors in 2016-2020 and 1 distinct coauthor in 2021-2025, an uptick."
      ),
      pubClaim(
        "Ada Graphwell has 4 publications and Ben Spectral has 5 publications and trails her."
      ),
      pubClaim(
        "Ada Graphwell has 4 publications and Ben Spectral has 5 publications. Ben Spectral beats her."
      )
    )
    cases.foreach { d =>
      // No rule 9 word: the verdicts are not on the list, and the list is not grown for them.
      assert(
        ClaimVerifier.ComparisonOrChange.findFirstIn(PlanParser.folded(d.text)).isEmpty,
        d.text
      )
      val c = check(d)
      assertEquals(c.status, VerificationStatus.Unsupported, s"${d.text}: ${c.reasons}")
      assertEquals(c.reasons, Seq(StructuralReason), d.text)
    }
  }

  test("v7 rule 10: one value per claim VERIFIES") {
    assertEquals(check(adaPubClaim(adaPubs)).status, VerificationStatus.Verified)
    val one = check(
      trendClaim(
        s"Ada Graphwell had $dcW1 distinct coauthors in 2016-2020.",
        Seq(trendValues.head)
      )
    )
    assertEquals(one.status, VerificationStatus.Verified, one.reasons)
    assert(!ClaimVerifier.coversSeveralValues(pubValues.take(1)))
  }

  test("v7 rule 10: two different metrics of one researcher in one window still VERIFY") {
    // Choice (fix round 3): not refused. The human's rule names one metric for two researchers
    // and one researcher-metric in two windows; two different metrics of one researcher in one
    // window compare nothing like with like, and the benchmark's M01 relies on them.
    val dc = stored(ada, "distinctCoauthorCount")
    val values = Seq(
      v(ada, "publicationCount", ujson.Num(pa.toDouble)),
      v(ada, "distinctCoauthorCount", ujson.Num(dc.toDouble))
    )
    assert(!ClaimVerifier.coversSeveralValues(values))
    val c = check(
      DraftClaim(
        ClaimType.Metric,
        s"Ada Graphwell has $pa publications and $dc distinct coauthors.",
        Seq(metricOf(ada)),
        values,
        None
      )
    )
    assertEquals(c.status, VerificationStatus.Verified, c.reasons)
  }

  test("v7 rule 10: applies to every claim type; identifying fields are exempt") {
    // A comparison cannot escape by being typed as a ranking claim (rank evidence cited, both
    // publication counts bound, no rank or superlative word): exactly the rule 10 reason.
    val ranked = check(
      DraftClaim(
        ClaimType.Ranking,
        s"$bothPubs Ada Graphwell is ahead.",
        Seq(rankHandle(1), metricOf(ada), metricOf(ben)),
        pubValues,
        None
      )
    )
    assertEquals(ranked.status, VerificationStatus.Unsupported, ranked.reasons)
    assertEquals(ranked.reasons, Seq(StructuralReason))
    // Nor as a semantic description.
    val described = check(
      DraftClaim(
        ClaimType.SemanticDescription,
        bothPubs,
        Seq(metricOf(ada), metricOf(ben)),
        pubValues,
        None
      )
    )
    assertEquals(described.status, VerificationStatus.Unsupported, described.reasons)
    assert(described.reasons.contains(StructuralReason), described.reasons)
    // Identifying fields may be bound for several researchers (two component IDs, two ranks).
    assert(!ClaimVerifier.coversSeveralValues(idValues("componentId", ada, ben)))
    assert(
      !ClaimVerifier.coversSeveralValues(
        Seq(v(ada, "rank", ujson.Num(1)), v(ben, "rank", ujson.Num(2)))
      )
    )
    assert(ClaimVerifier.coversSeveralValues(pubValues))
    assert(ClaimVerifier.coversSeveralValues(trendValues))
  }

  // ---- Fix round 3, major 2 (rule 7: every first-place word needs a cited, bound rank) ------

  test("v7 rule 7: 'greatest', 'foremost' and 'best-connected' need ranking evidence") {
    val dc = stored(ada, "distinctCoauthorCount")
    def dcClaim(text: String) = DraftClaim(
      ClaimType.Metric,
      text,
      Seq(metricOf(ada)),
      Seq(v(ada, "distinctCoauthorCount", ujson.Num(dc.toDouble))),
      None
    )
    // The control verifies, so each refusal below is the superlative word alone.
    assertEquals(
      check(dcClaim(s"Ada Graphwell has $dc distinct coauthors.")).status,
      VerificationStatus.Verified
    )
    val greatest = check(
      adaPubClaim(s"Ada Graphwell has the greatest number of publications, $pa publications.")
    )
    assertEquals(greatest.status, VerificationStatus.Unsupported, greatest.reasons)
    assertEquals(greatest.reasons, Seq(ClaimVerifier.SuperlativeReason))
    Seq(
      s"Ada Graphwell is the foremost collaborator, with $dc distinct coauthors.",
      s"Ada Graphwell is the best-connected researcher, with $dc distinct coauthors."
    ).foreach { t =>
      val c = check(dcClaim(t))
      assertEquals(c.status, VerificationStatus.Unsupported, s"$t: ${c.reasons}")
      assertEquals(c.reasons, Seq(ClaimVerifier.SuperlativeReason), t)
    }
  }

  test("v7 rule 7: every listed first-place word is superlative wording") {
    val superlative = ClaimVerifier.StructuralWording.find(_._1 == "superlative").get._2
    Seq(
      "first",
      "1st",
      "top",
      "tops",
      "topped",
      "topping",
      "highest",
      "greatest",
      "best",
      "best-connected",
      "best-known",
      "foremost",
      "leading",
      "lead",
      "leads",
      "leader",
      "head",
      "heads",
      "heading",
      "number one",
      "no. 1",
      "no 1",
      "#1",
      "most",
      "largest",
      "biggest",
      "strongest",
      "maximum"
    ).foreach { w =>
      val p = NumberScan.prepare(s"Ada Graphwell is $w here.")
      assert(superlative.findFirstIn(p).isDefined, w)
      assert(ClaimVerifier.FirstPlaceWording.findFirstIn(p).isDefined, w)
    }
    // Word boundaries: words that only contain a listed word are not superlatives.
    Seq("ahead", "headline", "stopped", "almost", "bestow").foreach { w =>
      val p = NumberScan.prepare(s"Ada Graphwell is $w here.")
      assert(superlative.findFirstIn(p).isEmpty, w)
    }
  }

  private def tiedCorenessBundle: (EvidenceBundleView, String, String) =
    val letters = (0 until 35).map(i => s"${('A' + i / 26).toChar}${('a' + i % 26).toChar}")
    val base = CollabWorld.metric(CollabWorld.person("ada"), B)
    val items = letters.zipWithIndex.map((l, i) =>
      base.copy(researcherId = res(s"tie-$l"), coreness = Some(if i < 30 then 5 else 2))
    )
    val names = letters.map(l => res(s"tie-$l").value -> s"Tied $l").toMap
    val b = rankingBundle(items, names, RankingMetric.Coreness, 10)
    val first = b.deterministic.filter(_.kind == EvidenceKind.Ranking).head.subjects.head
    (b, first, names(first))

  test("v7 rule 11: on the 30-way coreness tie, 'tops' and 'heads' are refused") {
    val (b, first, name) = tiedCorenessBundle
    Seq(s"$name tops the coreness list.", s"$name heads the coreness ranking.").foreach { t =>
      val c = rankClaimOn(b, first, t, 1)
      assertEquals(c.status, VerificationStatus.Unsupported, s"$t: ${c.reasons}")
      assertEquals(c.reasons, Seq(ClaimVerifier.SharedRankReason), t)
    }
  }

  test("v7: a unique rank 1 with cited ranking evidence: 'tops' and 'heads' VERIFY") {
    val items = CollabWorld.people.filter(_.inGraph).map(CollabWorld.metric(_, B))
    val names = CollabWorld.people.map(p => p.id.value -> p.name).toMap
    val b = rankingBundle(items, names, RankingMetric.WeightedDegree, 10)
    val benId = res("ben").value
    assertEquals(rankItem(b, benId).fact("rankShared"), Some(FactValue.Flag(false)))
    Seq(
      "Ben Spectral tops the weighted degree list.",
      "Ben Spectral heads the weighted degree ranking."
    ).foreach { t =>
      val c = rankClaimOn(b, benId, t, 1)
      assertEquals(c.status, VerificationStatus.Verified, s"$t: ${c.reasons}")
    }
    // Without ranking evidence the same wording is refused (rule 7).
    val noRank = check(adaPubClaim(s"Ada Graphwell tops the list with $pa publications."))
    assertEquals(noRank.reasons, Seq(ClaimVerifier.SuperlativeReason))
  }
