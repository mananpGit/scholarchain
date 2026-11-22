package scholarchain.rag.workflow

import munit.FunSuite
import scholarchain.core.ids.StableHash
import scholarchain.core.model.{TimeWindow, VerificationStatus}
import scholarchain.rag.RagFixtures
import scholarchain.rag.RagFixtures.{ok, res}
import scholarchain.rag.workflow.Scripted.*
import scholarchain.storage.StorageError
import scholarchain.storage.ports.collab.{DirectoryEntry, QueryAuditStore, ResearcherDirectory}

/** Phase 9 fix round 4: typed claims by construction (option (a): `collab-answer-draft.v3`,
  * `collab-verifier.v8`, `collab-claim-templates.v1`, `collab-synthesis.v5`), the audit without
  * names (minor 2, `collab-audit.v2`) and the worst case driven through a slow paging port
  * (major 5, rag part). Offline: in-memory stores, scripted models, short real sleeps.
  */
class FixRound4Suite extends FunSuite:
  private val B = CollabWorld.Baseline
  private val W1 = CollabWorld.W1
  private val W2 = CollabWorld.W2
  private val ada = res("ada").value
  private val ben = res("ben").value
  private val cleo = res("cleo").value
  private val dee = res("dee").value

  private lazy val bundle: EvidenceBundleView =
    val s = CollabWorld.stores()
    val metrics = CollaborationMetricsAgent(s.ports.metrics)
    val paths = PathFinderAgent(s.ports.graph, GraphLimits(), CollabWorld.tickingClock())
    val ranking = RankingAgent(s.ports.ranking, metrics, paths)
    val communities = CommunityAnalystAgent(s.ports.communities, None, metrics)
    val sem = SemanticContextAgent(
      s.ports.vectors,
      s.ports.objects,
      CollabWorld.embedder,
      CollabWorld.indexes,
      s.ports.distanceMetric,
      SemanticLimits()
    )
    val out = ok(metrics.fetch(res("ada"), B)) ++ ok(metrics.fetch(res("ben"), B)) ++
      ok(metrics.fetch(res("ada"), W1)) ++ ok(metrics.fetch(res("ada"), W2)) ++
      ok(paths.shortestPath(res("ada"), res("dee"), B)) ++
      ok(paths.shortestPath(res("ada"), res("wz1"), B)) ++
      ok(paths.directCoauthors(res("ada"), B)) ++
      ok(communities.compare(Seq(res("ada"), res("dee")), B)) ++
      // Minor 1: two ranking items for one researcher, in two windows.
      ok(ranking.rank(RankingMetric.WeightedDegree, B, 3)) ++
      ok(ranking.rank(RankingMetric.WeightedDegree, W1, 3)) ++
      ok(ranking.rank(RankingMetric.DistinctCoauthorCount, B, 3)) ++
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
        ResolvedResearcher("Dee Ledger", dee, "Dee Ledger", 0.8, "evd:x")
      ),
      out.evidence,
      out.missing,
      BundleBudget(maxDeterministic = 200)
    )

  private def handleOf(p: Evidence => Boolean): String =
    bundle.handles.toSeq.sortBy(_._1).find((_, e) => p(e)).map(_._1).getOrElse(fail("no item"))
  private def metricOf(id: String, w: TimeWindow = B) =
    handleOf(e => e.kind == EvidenceKind.Metric && e.subjects == Seq(id) && e.window.contains(w))
  private def stored(h: String, f: String): ujson.Value = bundle.handles(h).fact(f).get.toJson
  private def rankingOf(id: String, metric: String, w: TimeWindow) =
    handleOf(e =>
      e.kind == EvidenceKind.Ranking && e.subjects == Seq(id) && e.window.contains(w) &&
        e.fact("metric").contains(FactValue.Txt(metric))
    )
  private def v(subject: String, field: String, x: ujson.Value, w: TimeWindow = B) =
    ClaimValue(subject, field, x, w)
  private def check(c: TypedClaim): VerifiedClaim = TypedClaimVerifier.verify(Seq(c), bundle).head
  private def metric(h: String, value: ClaimValue, t: ClaimType = ClaimType.Metric) =
    check(TypedClaim(t, Seq(h), Seq(value)))

  // ---- Versions ------------------------------------------------------------------------------

  // Fix round 5 moved the current labels on (checked in FixRound5Suite); this test keeps the
  // round-4 labels that did not change and the current ones of those that did.
  test("versions: synthesis v5, answer draft v3, verifier v9, templates v2, audit v3") {
    assertEquals(WorkflowVersions.SynthesisPrompt, "collab-synthesis.v5")
    assertEquals(WorkflowVersions.AnswerDraftSchema, "collab-answer-draft.v3")
    assertEquals(WorkflowVersions.VerifierRules, "collab-verifier.v9")
    assertEquals(WorkflowVersions.ClaimTemplateVersion, "collab-claim-templates.v2")
    assertEquals(WorkflowVersions.AuditSchema, "collab-audit.v3")
    assertEquals(WorkflowVersions.ResponseSchema, "collab-workflow-response.v2")
    assertEquals(WorkflowVersions.EvidenceRendering, "collab-evidence-render.v3")
    assertEquals(WorkflowVersions.EvidenceBundleSchema, "collab-evidence-bundle.v3")
    assertEquals(WorkflowVersions.all("claimTemplates"), "collab-claim-templates.v2")
    assertEquals(CollaborationBenchmark.Version, "collab-benchmark.v6")
    Seq(1, 2, 3, 4, 5).foreach { n =>
      val l = s"collab-synthesis.v$n"
      assert(Prompts.load(l).toOption.exists(_.text.startsWith(s"Prompt $l.")), l)
    }
    assertEquals(SystemPrompts.synthesisFor("collab-synthesis.v5"), Some(SystemPrompts.synthesis))
    val t = Prompts.synthesis.toOption.get.text
    Seq("You write no sentences", "no text, uncertainty, narrative", "There is no comparison")
      .foreach(s => assert(t.contains(s), s))
  }

  // ---- The strict v3 parser ------------------------------------------------------------------

  private val Marker = "ZQX_FR4_MARKER"
  private def okClaim = fact("metric", "E3", value(ada, "publicationCount", ujson.Num(4)))
  private def errs(claims: ujson.Obj*): List[String] =
    TypedDraftParser.parse(draft(claims*)).left.getOrElse(fail("the parser accepted it"))

  test("parser: a valid typed draft is accepted") {
    val parsed = TypedDraftParser.parse(draft(okClaim, describe("S1"))).toOption.get
    assertEquals(parsed.map(_.claimType), Seq(ClaimType.Metric, ClaimType.SemanticDescription))
    assertEquals(parsed.head.values, Seq(v(ada, "publicationCount", ujson.Num(4))))
  }

  test("parser: prose or any extra key, at claim, value or top level, is refused") {
    Seq("text", "uncertainty", "narrative", "reasoning", "note", s"x_$Marker").foreach { k =>
      assert(errs(withKey(okClaim, k, ujson.Str(Marker))).exists(_.contains("outside")), k)
    }
    val top = ujson.read(draft(okClaim)).obj
    top("narrative") = s"Ada Graphwell beats everyone $Marker"
    assert(TypedDraftParser.parse(ujson.write(top)).isLeft)
    val extraValueKey = rawClaim(
      "type" -> "metric",
      "evidence" -> ujson.Arr("E3"),
      "values" -> ujson.Arr(
        ujson.Obj(
          "subject" -> ada,
          "field" -> "publicationCount",
          "value" -> 4,
          "window" -> "1000-2027",
          "text" -> Marker
        )
      )
    )
    assert(errs(extraValueKey).nonEmpty)
    // A missing key is refused too.
    assert(errs(rawClaim("type" -> "metric", "evidence" -> ujson.Arr("E3"))).nonEmpty)
    // A plain-prose reply is not JSON.
    assert(TypedDraftParser.parse("Ben Spectral beats Ada Graphwell.").isLeft)
  }

  test("parser: one handle and one value per claim (none for a semantic description)") {
    val two = rawClaim(
      "type" -> "coauthorship",
      "evidence" -> ujson.Arr("E1"),
      "values" -> ujson.Arr(
        value(ada, "jointPublicationCount", ujson.Num(4)),
        value(ada, "jointPublicationCount", ujson.Num(1))
      )
    )
    assert(errs(two).exists(_.contains("exactly one value")), errs(two))
    val none = rawClaim("type" -> "metric", "evidence" -> ujson.Arr("E1"), "values" -> ujson.Arr())
    assert(errs(none).exists(_.contains("exactly one value")))
    val twoHandles = rawClaim(
      "type" -> "metric",
      "evidence" -> ujson.Arr("E1", "E2"),
      "values" -> ujson.Arr(value(ada, "publicationCount", ujson.Num(4)))
    )
    assert(errs(twoHandles).exists(_.contains("exactly one handle")))
    val semWithValue = rawClaim(
      "type" -> "semantic-description",
      "evidence" -> ujson.Arr("S1"),
      "values" -> ujson.Arr(value(ada, "publicationCount", ujson.Num(99)))
    )
    assert(errs(semWithValue).exists(_.contains("must be empty")))
    // S handles only for semantic descriptions, E handles only for the rest.
    assert(errs(fact("metric", "S1", value(ada, "publicationCount", ujson.Num(4)))).nonEmpty)
    assert(errs(describe("E1")).nonEmpty)
  }

  test("parser: only the allowlisted claim types and fields; no sentence in a slot") {
    Seq("identity", "bridge", "publication", "comparison", "trend", "verdict").foreach { t =>
      val c = fact(t, "E1", value(ada, "publicationCount", ujson.Num(4)))
      assert(errs(c).exists(_.contains("not an allowed claim type")), t)
    }
    // Unknown field, field of another type.
    assert(errs(fact("metric", "E1", value(ada, "comesLastByCoreness", ujson.Num(2)))).nonEmpty)
    assert(
      errs(fact("metric", "E1", value(ada, "maximumTeamSize", ujson.Num(3))))
        .exists(_.contains("not allowed for this claim type"))
    )
    // A verdict in the subject or value slot (not an identifier token).
    assert(
      errs(fact("metric", "E1", value("Ada Graphwell beats Ben", "publicationCount", ujson.Num(4))))
        .exists(_.contains("subject"))
    )
    assert(
      errs(fact("metric", "E1", value(ada, "publicationCount", ujson.Str("more than Ben"))))
        .exists(_.contains("value"))
    )
  }

  test("parser: error messages never carry model text") {
    val evil = ujson.write(
      ujson.Obj(
        "schemaVersion" -> WorkflowVersions.AnswerDraftSchema,
        "claims" -> ujson.Arr(
          ujson.Obj(
            "type" -> s"type-$Marker",
            "evidence" -> ujson.Arr(s"E$Marker"),
            "values" -> ujson.Arr(
              ujson.Obj("subject" -> s"$Marker x", "field" -> Marker, "value" -> s"$Marker y")
            ),
            s"k_$Marker" -> 1
          )
        ),
        s"top_$Marker" -> 1
      )
    )
    val e = TypedDraftParser.parse(evil).left.toOption.get
    assert(e.nonEmpty && e.forall(!_.contains(Marker)), e)
  }

  // ---- The v8 verifier -----------------------------------------------------------------------

  test("v8: a bound metric value VERIFIES and its text is the template's, not the model's") {
    val h = metricOf(ada)
    val c = metric(h, v(ada, "publicationCount", stored(h, "publicationCount")))
    assertEquals(c.status, VerificationStatus.Verified, c.reasons)
    assertEquals(c.claim.text, "Ada Graphwell has 4 publications in the baseline window 1000-2027.")
    assertEquals(c.claim.evidenceIds, Seq(bundle.handles(h).evidenceId))
    assertEquals(c.claim.uncertainty, None)
    assertEquals(c.claim.confidence, 0.9)
    val t = metric(
      metricOf(ada, W1),
      v(ada, "distinctCoauthorCount", stored(metricOf(ada, W1), "distinctCoauthorCount"), W1),
      ClaimType.Temporal
    )
    assertEquals(t.claim.text, "In 2016-2020, Ada Graphwell has 2 distinct coauthors.")
  }

  test("v8: wrong value, subject, window, kind or field is withheld with a fixed text") {
    val h = metricOf(ada)
    val wrong = metric(h, v(ada, "publicationCount", ujson.Num(99)))
    assertEquals(wrong.status, VerificationStatus.Conflicting)
    assertEquals(wrong.reasons, Seq(TypedClaimVerifier.ConflictReason))
    assertEquals(wrong.claim.text, TypedClaimVerifier.withheldText(ClaimType.Metric))
    val subject = metric(h, v(ben, "publicationCount", stored(h, "publicationCount")))
    assertEquals(subject.status, VerificationStatus.Unsupported)
    assert(subject.reasons.contains(TypedClaimVerifier.SubjectReason), subject.reasons)
    val window = metric(h, v(ada, "publicationCount", stored(h, "publicationCount"), W1))
    assert(window.reasons.contains(TypedClaimVerifier.WindowReason), window.reasons)
    val kind =
      metric(rankingOf(ben, "weighted-degree", B), v(ben, "publicationCount", ujson.Num(5)))
    assert(kind.reasons.contains(TypedClaimVerifier.KindReason), kind.reasons)
    val field = metric(h, v(ada, "maximumTeamSize", ujson.Num(3)))
    assert(field.reasons.contains(TypedClaimVerifier.FieldReason), field.reasons)
    val missing = metric("E999", v(ada, "publicationCount", ujson.Num(4)))
    assert(missing.reasons.contains(TypedClaimVerifier.CitationReason), missing.reasons)
    Seq(wrong, subject, window, kind, field, missing).foreach { c =>
      assertNotEquals(c.status, VerificationStatus.Verified)
      assertEquals(c.claim.text, TypedClaimVerifier.withheldText(ClaimType.Metric))
    }
  }

  test("v8: the shape is checked again (two values, two handles, a type v3 does not offer)") {
    val h = metricOf(ada)
    val two = check(
      TypedClaim(
        ClaimType.Metric,
        Seq(h),
        Seq(
          v(ada, "publicationCount", stored(h, "publicationCount")),
          v(ada, "distinctCoauthorCount", stored(h, "distinctCoauthorCount"))
        )
      )
    )
    assertEquals(two.reasons, Seq(TypedClaimVerifier.ShapeReason))
    val handles = check(
      TypedClaim(
        ClaimType.Metric,
        Seq(h, metricOf(ben)),
        Seq(v(ada, "publicationCount", stored(h, "publicationCount")))
      )
    )
    assertEquals(handles.reasons, Seq(TypedClaimVerifier.ShapeReason))
    // M1: a value-free identity claim citing both identity-like items.
    val identity = check(TypedClaim(ClaimType.Identity, Seq(h), Nil))
    assert(identity.reasons.contains(TypedClaimVerifier.TypeReason), identity.reasons)
    val semOnDet = check(TypedClaim(ClaimType.SemanticDescription, Seq(h), Nil))
    assert(semOnDet.reasons.contains(TypedClaimVerifier.ClassReason), semOnDet.reasons)
    Seq(two, handles, identity, semOnDet).foreach(c =>
      assertNotEquals(c.status, VerificationStatus.Verified)
    )
  }

  test(
    "M2: a pair value binds one pair; a shared subject cannot carry two pairs or a hop's count"
  ) {
    val pair = (k: String) =>
      handleOf(e =>
        e.kind == EvidenceKind.Coauthorship && e
          .fact("coauthorId")
          .contains(FactValue.Txt(res(k).value))
      )
    val withBen = check(
      TypedClaim(
        ClaimType.Coauthorship,
        Seq(pair("ben")),
        Seq(v(ada, "jointPublicationCount", stored(pair("ben"), "jointPublicationCount")))
      )
    )
    assertEquals(
      withBen.claim.text,
      "Ada Graphwell and Ben Spectral have 4 joint publications in the baseline window 1000-2027."
    )
    // Ben's count on Cleo's pair item: CONFLICTING; Cleo's pair item for Ben as subject: subject.
    val swapped = check(
      TypedClaim(
        ClaimType.Coauthorship,
        Seq(pair("cleo")),
        Seq(v(ada, "jointPublicationCount", ujson.Num(4)))
      )
    )
    assertEquals(swapped.status, VerificationStatus.Conflicting)
    val other = check(
      TypedClaim(
        ClaimType.Coauthorship,
        Seq(pair("cleo")),
        Seq(v(ben, "jointPublicationCount", ujson.Num(1)))
      )
    )
    assert(other.reasons.contains(TypedClaimVerifier.SubjectReason), other.reasons)
    // Path hops: a hop's count binds its own two endpoints only.
    val hop = handleOf(e =>
      e.kind == EvidenceKind.Coauthorship && e.fact("hopIndex").contains(FactValue.Whole(2))
    )
    val hopItem = bundle.handles(hop)
    val outsider = check(
      TypedClaim(
        ClaimType.Coauthorship,
        Seq(hop),
        Seq(v(ada, "jointPublicationCount", stored(hop, "jointPublicationCount")))
      )
    )
    assert(!hopItem.subjects.contains(ada))
    assert(outsider.reasons.contains(TypedClaimVerifier.SubjectReason), outsider.reasons)
  }

  test("ranking: rank and tie text come from the ranking item (unique, tied, cut-off)") {
    val top = rankingOf(ben, "weighted-degree", B)
    val unique = check(TypedClaim(ClaimType.Ranking, Seq(top), Seq(v(ben, "rank", ujson.Num(1)))))
    assertEquals(
      unique.claim.text,
      "Ben Spectral ranks 1st by weighted degree among the returned researchers in the baseline window 1000-2027 (unique; value 6)."
    )
    val tiedItem = bundle.deterministic
      .find(e =>
        e.kind == EvidenceKind.Ranking && e
          .fact("metric")
          .contains(FactValue.Txt("distinct-coauthor-count"))
      )
      .get
    val tied = check(
      TypedClaim(
        ClaimType.Ranking,
        Seq(bundle.handleOf(tiedItem.evidenceId.value)),
        Seq(v(tiedItem.subjects.head, "rank", ujson.Num(1)))
      )
    )
    assertEquals(tied.status, VerificationStatus.Verified, tied.reasons)
    assert(tied.claim.text.contains("ranks 1st by distinct coauthor count"), tied.claim.text)
    assert(
      tied.claim.text.contains("(tied with at least 2 other returned researchers; value 3)"),
      tied.claim.text
    )
    assert(!tied.claim.text.contains("unique"))
    // A wrong rank is CONFLICTING; a rank on a metric item is the wrong kind.
    assertEquals(
      check(TypedClaim(ClaimType.Ranking, Seq(top), Seq(v(ben, "rank", ujson.Num(2))))).status,
      VerificationStatus.Conflicting
    )
    val onMetric =
      check(TypedClaim(ClaimType.Ranking, Seq(metricOf(ada)), Seq(v(ada, "rank", ujson.Num(1)))))
    assert(onMetric.reasons.contains(TypedClaimVerifier.KindReason), onMetric.reasons)
    // A shared rank at a full list's cut-off with no visible tie.
    val cut = Evidence.of(
      EvidenceKind.Ranking,
      Seq(cleo),
      RankingAgent.rankFacts(CompetitionRank.Place(Some(3), 1, true)) ++ Seq(
        "metric" -> FactValue.Txt("coreness"),
        "displayName" -> FactValue.Txt("Cleo Walker"),
        "value" -> FactValue.Num(2)
      ),
      Seq(res("cleo").asRef),
      Some(B),
      Some(RagFixtures.runId)
    )
    val b2 = EvidenceBuilder.build("q", Nil, Seq(cut), Nil, BundleBudget())
    val c = TypedClaimVerifier
      .verify(Seq(TypedClaim(ClaimType.Ranking, Seq("E1"), Seq(v(cleo, "rank", ujson.Num(3))))), b2)
      .head
    assertEquals(
      c.claim.text,
      "Cleo Walker ranks 3rd by coreness among the returned researchers in the baseline window 1000-2027 (possibly tied with researchers beyond the returned list; value 2)."
    )
  }

  test("minor 1: two ranking items give two separate claims, never a change between them") {
    val inB = rankingOf(ben, "weighted-degree", B)
    val inW1 = rankingOf(ben, "weighted-degree", W1)
    assertNotEquals(inB, inW1)
    val rankW1 = bundle.handles(inW1).fact("rank").get.toJson
    val both = TypedClaimVerifier.verify(
      Seq(
        TypedClaim(ClaimType.Ranking, Seq(inB), Seq(v(ben, "rank", ujson.Num(1)))),
        TypedClaim(ClaimType.Ranking, Seq(inW1), Seq(v(ben, "rank", rankW1, W1)))
      ),
      bundle
    )
    assert(both.forall(_.status == VerificationStatus.Verified), both.map(_.reasons))
    assert(both(0).claim.text.contains("in the baseline window 1000-2027"))
    assert(both(1).claim.text.contains("in 2016-2020"))
    // One claim cannot carry both ranks, and one item's rank cannot be stated for the other window.
    val joined = check(
      TypedClaim(
        ClaimType.Ranking,
        Seq(inB),
        Seq(v(ben, "rank", ujson.Num(1)), v(ben, "rank", rankW1, W1))
      )
    )
    assertEquals(joined.reasons, Seq(TypedClaimVerifier.ShapeReason))
    val crossed = check(TypedClaim(ClaimType.Ranking, Seq(inB), Seq(v(ben, "rank", rankW1, W1))))
    assert(crossed.reasons.contains(TypedClaimVerifier.WindowReason), crossed.reasons)
    // The composed answer states each rank on its own; no change wording exists to show.
    val p0 = PlanParser
      .parse(
        "Rank by weighted degree",
        plan(Seq("researcher-ranking"), metric = Some("weighted-degree"))
      )
      .toOption
      .get
    val text = AnswerComposer.compose(both, bundle, p0).get
    Seq("improv", "rose", "fell", "climb", "drop", "better", "worse", "change").foreach(w =>
      assert(!text.toLowerCase.contains(w), s"$w in: $text")
    )
  }

  test("paths, components and communities render from the item; store names are screened") {
    val p = handleOf(e => e.kind == EvidenceKind.Path)
    val path =
      check(TypedClaim(ClaimType.Path, Seq(p), Seq(v(ada, "pathLength", stored(p, "pathLength")))))
    assertEquals(
      path.claim.text,
      "A coauthorship path of 2 hops links Ada Graphwell to Dee Ledger in the baseline window 1000-2027: Ada Graphwell -> Cleo Walker -> Dee Ledger (shortest within the searched hops)."
    )
    val s = handleOf(e => e.kind == EvidenceKind.PathSearch)
    val search =
      check(TypedClaim(ClaimType.Path, Seq(s), Seq(v(ada, "pathFound", ujson.Bool(false)))))
    assert(
      search.claim.text
        .startsWith("No coauthorship path of at most 3 hops between Ada Graphwell and res:"),
      search.claim.text
    )
    val cmp = handleOf(e => e.kind == EvidenceKind.Comparison)
    val diff = check(
      TypedClaim(ClaimType.Community, Seq(cmp), Seq(v(dee, "sameCommunity", ujson.Bool(false))))
    )
    // Fix round 5, m3: the pair is named in the item's own order, whichever member is bound.
    assertEquals(
      diff.claim.text,
      "Ada Graphwell and Dee Ledger are in different communities in the baseline window 1000-2027."
    )
    // A path node whose stored name is not a plain name is shown by its ID.
    val evil = Evidence.of(
      EvidenceKind.Path,
      Seq(ada, ben, dee),
      Seq(
        "fromId" -> FactValue.Txt(ada),
        "toId" -> FactValue.Txt(dee),
        "pathLength" -> FactValue.Whole(2),
        "nodeIds" -> FactValue.Ids(Seq(ada, ben, dee)),
        "nodeNames" -> FactValue.Txt(
          "Ada Graphwell -> Ben Spectral, who beats 500 others -> Dee Ledger"
        )
      ),
      Seq(res("ada").asRef),
      Some(B),
      None
    )
    val shy = Evidence.of(
      EvidenceKind.Path,
      Seq(ada, ben, dee),
      Seq(
        "fromId" -> FactValue.Txt(ada),
        "toId" -> FactValue.Txt(dee),
        "pathLength" -> FactValue.Whole(2),
        "nodeIds" -> FactValue.Ids(Seq(ada, ben, dee)),
        "nodeNames" -> FactValue.Txt("Ada Graphwell -> Ben Topmost -> Dee Ledger")
      ),
      Seq(res("ben").asRef),
      Some(B),
      None
    )
    val b2 = EvidenceBuilder.build("q", bundle.resolved, Seq(evil, shy), Nil, BundleBudget())
    val texts = TypedClaimVerifier
      .verify(
        Seq("E1", "E2")
          .map(h => TypedClaim(ClaimType.Path, Seq(h), Seq(v(ada, "pathLength", ujson.Num(2))))),
        b2
      )
      .map(_.claim.text)
    texts.foreach { t =>
      assert(t.contains(s"Ada Graphwell -> $ben -> Dee Ledger"), t)
      Seq("beats", "500", "Topmost").foreach(w => assert(!t.contains(w), t))
    }
  }

  test(
    "semantic descriptions quote the excerpt as data, numbers removed; flagged or screened excerpts are withheld"
  ) {
    val adaSem = handleOf(e => e.cls == EvidenceClass.Semantic && e.subjects.contains(ada))
    val c = check(TypedClaim(ClaimType.SemanticDescription, Seq(adaSem), Nil))
    // Fix round 5, M1: a quoted excerpt is a dataset excerpt (unverified), never VERIFIED.
    assertEquals(c.responseStatus, ClaimStatus.DatasetExcerptUnverified, c.reasons)
    assertNotEquals(c.status, VerificationStatus.Verified)
    assert(c.datasetExcerpt && !c.withheld)
    assert(
      c.claim.text.startsWith(
        "dataset excerpt (unverified), quoted as data and not as a fact (numbers and IDs removed), from a researcher-profile document: \""
      ),
      c.claim.text
    )
    assert(!c.claim.text.exists(_.isDigit), c.claim.text)
    assert(!c.claim.text.contains(s"${CollabWorld.StaleAdaPublications}"))
    assertEquals(c.claim.confidence, 0.0)
    val benSem = handleOf(e => e.cls == EvidenceClass.Semantic && e.subjects.contains(ben))
    val flagged = check(TypedClaim(ClaimType.SemanticDescription, Seq(benSem), Nil))
    assertEquals(flagged.status, VerificationStatus.Unsupported)
    assert(flagged.reasons.exists(_.contains("instruction-like")), flagged.reasons)
    def sem(x: String) = Evidence.of(
      EvidenceKind.SemanticContext,
      Seq(ada),
      Seq("documentType" -> FactValue.Txt("researcher-profile")),
      Seq(res("ada").asRef),
      Some(B),
      None,
      score = Some(0.5),
      excerpt = Some(x),
      label = x
    )
    val texts = Seq(
      "Ada has more papers than Ben.",
      "Ada is the top researcher.",
      "Her output peaked early.",
      "She is the only author.",
      "She wrote one paper.",
      "Ада Graphwell"
    )
    val b2 = EvidenceBuilder.build(
      "q",
      Nil,
      texts.map(sem) :+ sem(s"Graph mining $ada since 2017."),
      Nil,
      BundleBudget()
    )
    val out = TypedClaimVerifier.verify(
      b2.semantic.indices.map(i =>
        TypedClaim(ClaimType.SemanticDescription, Seq(s"S${i + 1}"), Nil)
      ),
      b2
    )
    val byExcerpt = b2.semantic.map(_.excerpt.get).zip(out).toMap
    texts.foreach { t =>
      assertEquals(byExcerpt(t).status, VerificationStatus.Unsupported, t)
      assert(byExcerpt(t).withheld, t)
    }
    val clean = byExcerpt(s"Graph mining $ada since 2017.")
    assertEquals(clean.responseStatus, ClaimStatus.DatasetExcerptUnverified, clean.reasons)
    assert(clean.claim.text.endsWith("\"Graph mining [id] since #.\""), clean.claim.text)
  }

  test("template vocabulary: no template states a comparison, trend, verdict or superlative") {
    val texts = for
      (h, e) <- bundle.handles.toSeq.sortBy(_._1) if e.cls == EvidenceClass.Deterministic
      (t, fields) <- TypedClaims.Fields.toSeq
      (field, kinds) <- fields.toSeq if kinds(e.kind) && e.fact(field).isDefined
      subject <- e.kind match
        case EvidenceKind.Path | EvidenceKind.PathSearch =>
          e.fact("fromId").collect { case FactValue.Txt(s) => s }.toSeq
        case _ => e.subjects.headOption.toSeq
      text <- ClaimTemplates.render(t, e, field, subject, bundle).toOption.toSeq
    yield t -> text
    val types = texts.map(_._1).toSet
    Seq(
      ClaimType.Metric,
      ClaimType.Temporal,
      ClaimType.TeamSize,
      ClaimType.Coauthorship,
      ClaimType.Path,
      ClaimType.Component,
      ClaimType.Community,
      ClaimType.Ranking
    ).foreach(t => assert(types(t), s"no ${t.wire} rendering"))
    // Fixed metric names and the ranking template's own position words, removed before the check.
    val allowed = Seq(
      "a maximum team size of",
      "a maximum of",
      "with the maximum team size",
      "shortest within the searched hops",
      "at most"
    )
    val RankWords = "ranks [0-9]+(st|nd|rd|th)".r
    texts.foreach { (t, text) =>
      val stripped =
        RankWords.replaceAllIn(allowed.foldLeft(text)((s, a) => s.replace(a, " ")), " ")
      val words = TextScreen.reasons(stripped).filterNot(_ == "a number or number word")
      assertEquals(words, Nil, s"${t.wire}: $text")
      if t != ClaimType.Ranking then assert(!RankWords.findFirstIn(text).isDefined, text)
    }
  }

  // ---- Workflow level ------------------------------------------------------------------------

  private def run(
      question: String,
      planReply: String,
      synth: Seq[PromptView => String],
      ports: Option[WorkflowStores] = None,
      settings: WorkflowSettings = WorkflowSettings(),
      clock: Clock = CollabWorld.tickingClock(),
      id: String = "fix-round-4-1"
  ) =
    val s = CollabWorld.stores()
    val c = Scripted.client(Seq(planReply), synth)
    val wf = CollaborationWorkflow(
      ports.getOrElse(s.ports),
      c,
      CollabWorld.embedder,
      settings,
      clock,
      () => CollabWorld.Now
    )
    (wf.run(WorkflowRequest(id, question)), c, s)

  private def adaPubs(v: PromptView): String =
    val l = v.find("metric", Some(ada), Some("1000-2027")).get
    draft(
      fact("metric", l.handle, value(ada, "publicationCount", num(l.facts("publicationCount"))))
    )

  test("workflow: a prose reply is refused and retried; the answer holds only template text") {
    val prose: PromptView => String = v =>
      val o = ujson.read(adaPubs(v))
      o("claims")(0)("text") = "Ada Graphwell beats Ben Spectral."
      ujson.write(o)
    val (r, c, _) = run(
      "How many publications does Ada Graphwell have?",
      plan(Seq("metric-lookup"), Seq("Ada Graphwell")),
      Seq(prose, adaPubs)
    )
    assertEquals(r.status, "ANSWERED", r.answer)
    assertEquals(r.audit.attempts(WorkflowVersions.SynthesisPrompt), 2)
    assert(!ujson.write(r.toJson).contains("beats"), "no model prose in the response")
    assertEquals(
      r.claims.map(_.claim.text),
      Seq("Ada Graphwell has 4 publications in the baseline window 1000-2027.")
    )
  }

  test("workflow: a fact bound twice is shown once") {
    val twice: PromptView => String = v =>
      val o = ujson.read(adaPubs(v))
      o("claims") = ujson.Arr(o("claims")(0), o("claims")(0))
      ujson.write(o)
    val (r, _, _) = run(
      "How many publications does Ada Graphwell have?",
      plan(Seq("metric-lookup"), Seq("Ada Graphwell")),
      Seq(twice)
    )
    // Fix round 5, m3: the verifier merges the duplicate into one claim (it was two claims with
    // one sentence shown); the answer still shows the fact once.
    assertEquals(r.verified.size, 1)
    assertEquals(r.claims.size, 1)
    assertEquals("Ada Graphwell has 4 publications".r.findAllIn(r.answer).size, 1, r.answer)
  }

  // Fix round 5, m6: the response is collab-workflow-response.v2 now; this test checks the v2
  // keys (the v1 claim keys plus `statusLabel`).
  test(
    "response schema v2: claim keys with statusLabel, uncertainty null, versions add claimTemplates"
  ) {
    val (r, _, _) = run(
      "How many publications does Ada Graphwell have?",
      plan(Seq("metric-lookup"), Seq("Ada Graphwell")),
      Seq(adaPubs)
    )
    val j = r.toJson
    assertEquals(j("schemaVersion").str, "collab-workflow-response.v2")
    assertEquals(
      j.obj.keySet.toSet,
      Set(
        "schemaVersion",
        "requestId",
        "question",
        "status",
        "answer",
        "abstention",
        "plan",
        "resolutions",
        "evidenceBundle",
        "claims",
        "verificationSummary",
        "limitations",
        "modelId",
        "versions",
        "usage",
        "latencyMillis",
        "auditWritten"
      )
    )
    val claim = j("claims")(0).obj
    assertEquals(
      claim.keySet.toSet,
      Set(
        "claimId",
        "type",
        "text",
        "evidenceIds",
        "verificationStatus",
        "statusLabel",
        "confidence",
        "uncertainty",
        "reasons"
      )
    )
    assertEquals(claim("uncertainty"), ujson.Null)
    assertEquals(claim("statusLabel").str, "verified")
    assertEquals(j("versions")("claimTemplates").str, "collab-claim-templates.v2")
    assertEquals(
      j("verificationSummary").obj.keySet.toSet,
      Set(
        "VERIFIED",
        "PARTIALLY_SUPPORTED",
        "UNSUPPORTED",
        "CONFLICTING",
        "DATASET_EXCERPT_UNVERIFIED"
      )
    )
  }

  // ---- Minor 2: the audit holds no names, topics or institutions ----------------------------

  test("minor 2: planJson and resolution keys hold hashes of the normalised text, never the text") {
    val q =
      "How many publications does Ada Graphwell at Institute of Network Science have in Graph Mining?"
    val (r, _, s) = run(
      q,
      plan(
        Seq("metric-lookup", "topic-filter", "institution-filter"),
        Seq("Ada Graphwell"),
        topic = Some("Graph Mining"),
        institution = Some("Institute of Network Science")
      ),
      Seq(adaPubs),
      id = "audit-v2-1"
    )
    assertEquals(r.status, "ANSWERED", r.answer)
    val a = r.audit
    // collab-audit.v3 (fix round 5) keeps the v2 redaction; only `verification` changed meaning.
    assertEquals(a.schemaVersion, "collab-audit.v3")
    val item = s.audit.items.head
    val dumps = Seq(ujson.write(a.toJson), item.attrs.toString)
    Seq("ada graphwell", "graph mining", "institute of network science", "network science")
      .foreach { t =>
        dumps.foreach(d => assert(!d.toLowerCase.contains(t), s"'$t' in the audit: $d"))
      }
    val planJson = ujson.read(item.string("planJson").get).obj
    assertEquals(
      planJson.keySet.toSet,
      Set(
        "schemaVersion",
        "operations",
        "researcherNameSha256",
        "windows",
        "topicSha256",
        "venueSha256",
        "institutionSha256",
        "rankingMetric",
        "limit"
      )
    )
    val nameHash = StableHash.textSha256("ada graphwell")
    assertEquals(AuditRecord.textSha256("  ADA   Graphwell "), nameHash)
    assertEquals(planJson("researcherNameSha256").arr.map(_.str).toSeq, Seq(nameHash))
    assertEquals(planJson("topicSha256").str, AuditRecord.textSha256("Graph Mining"))
    assertEquals(
      planJson("institutionSha256").str,
      AuditRecord.textSha256("Institute of Network Science")
    )
    assertEquals(planJson("venueSha256"), ujson.Null)
    assertEquals(a.resolutionStatuses, Seq(nameHash -> "RESOLVED"))
    // The exact audit content (collab-audit.v2).
    assertEquals(
      a.toJson.obj.keySet.toSet,
      Set(
        "schemaVersion",
        "requestId",
        "createdAt",
        "questionSha256",
        "plan",
        "resolvedResearcherIds",
        "resolutionStatuses",
        "bundleId",
        "evidenceIds",
        "metricVersions",
        "graphRunIds",
        "prompts",
        "schemaVersions",
        "modelId",
        "inputTokens",
        "outputTokens",
        "tokensProviderReported",
        "attempts",
        "latencyMillis",
        "stageLatencyMillis",
        "verification",
        "outcome",
        "abstentionReason",
        "answerSha256"
      )
    )
    assertEquals(
      item.attrs.keySet,
      Set(
        "requestId",
        "schemaVersion",
        "createdAt",
        "auditDay",
        "expiresAt",
        "questionSha256",
        "planJson",
        "resolvedResearcherIds",
        "resolutionStatuses",
        "bundleId",
        "evidenceIds",
        "metricVersions",
        "graphRunIds",
        "prompts",
        "schemaVersions",
        "modelId",
        "inputTokens",
        "outputTokens",
        "tokensProviderReported",
        "attempts",
        "latencyMillis",
        "stageLatencyMillis",
        "verification",
        "outcome",
        "abstentionReason",
        "answerSha256",
        "contentSha256"
      )
    )
    assertEquals(a.resolvedResearcherIds, Seq(ada))
    // The response itself still echoes the caller's plan (it is the caller's own question).
    assertEquals(r.plan.get.researcherNames, Seq("Ada Graphwell"))
  }

  // ---- Major 5: the worst case through a slow paging port ------------------------------------

  /** A rag-side directory that pages slowly and honours storage's per-call contract: each call
    * reads `pagesNeeded` pages of `pageMillis`, deadline-checks every page against `boundMillis`
    * measured from the start of the call, stops at `pageCap`, and so finishes or fails within
    * `boundMillis`. Each call's start, end and page count are recorded (nanoseconds).
    */
  private final class SlowPagingDirectory(
      base: ResearcherDirectory,
      pageMillis: Long,
      pagesNeeded: Int,
      boundMillis: Long,
      pageCap: Int
  ) extends ResearcherDirectory:
    val calls: collection.mutable.ArrayBuffer[(Long, Long, Int)] =
      collection.mutable.ArrayBuffer.empty
    private def paged[A](result: => Either[StorageError, A]): Either[StorageError, A] =
      val t0 = System.nanoTime()
      var pages = 0
      var out: Option[Either[StorageError, A]] = None
      while out.isEmpty do
        val elapsed = (System.nanoTime() - t0) / 1000000L
        if pages >= pageCap then
          out = Some(Left(StorageError.ServiceFailure("dynamodb:Query", "page cap reached")))
        else if elapsed + pageMillis > boundMillis then
          out = Some(
            Left(StorageError.ServiceFailure("dynamodb:Query", "per-call deadline reached"))
          )
        else
          Thread.sleep(pageMillis)
          pages += 1
          if pages >= pagesNeeded then out = Some(result)
      synchronized(calls += ((t0, System.nanoTime(), pages)))
      out.get
    def exact(n: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] = paged(
      base.exact(n, limit)
    )
    def bySurname(s: String, limit: Int): Either[StorageError, Seq[DirectoryEntry]] =
      paged(base.bySurname(s, limit))

  private def slowAudit(base: QueryAuditStore, millis: Long): QueryAuditStore = item =>
    Thread.sleep(millis)
    base.put(item)

  private val SmallSettings = WorkflowSettings(
    timeoutMillis = 600,
    auditReserveMillis = 200,
    minLlmCallMillis = 20,
    storeCallBoundMillis = 200,
    postDeadlineAllowanceMillis = 50
  )

  test(
    "major 5: a multi-page directory call in flight at the stage deadline; the response is within worstCaseMillis"
  ) {
    val settings = SmallSettings
    // derived = 400 + 200 + 50 + 200 = 850; requested = 600 + 200 + 200 = 1000.
    assertEquals(settings.derivedWorstCaseMillis, 850L)
    assertEquals(settings.worstCaseMillis, 1000L)
    val s = CollabWorld.stores()
    // Four 40 ms pages per call (about 165 ms with sleep overshoot, inside B = 200 ms). Two
    // names: Ada's exact lookup, the other-name lookup while enriching Ada, then Ben's exact
    // lookup, which is in flight at S = 400 ms (call boundaries near 165, 330 and 495 ms).
    val dir = SlowPagingDirectory(s.ports.directory, 40, 4, settings.storeCallBoundMillis, 10)
    val ports = s.ports.copy(directory = dir, audit = slowAudit(s.ports.audit, 150))
    val t0 = System.nanoTime()
    val (r, _, _) = run(
      "How many publications do Ada Graphwell and Ben Spectral have?",
      plan(Seq("metric-lookup"), Seq("Ada Graphwell", "Ben Spectral")),
      Seq(adaPubs),
      Some(ports),
      settings,
      Clock.system,
      "slow-paging-1"
    )
    val elapsed = (System.nanoTime() - t0) / 1000000L
    val stage = settings.stageBudgetMillis
    val spans = dir.calls.toSeq.map((a, b, p) => ((a - t0) / 1000000L, (b - t0) / 1000000L, p))
    println(
      s"MAJOR5 slow-paging: S=$stage ms, directory calls (start,end,pages)=$spans, " +
        s"returned after $elapsed ms, worstCaseMillis=${settings.worstCaseMillis}"
    )
    assert(spans.size >= 2, spans)
    // Every paging call honoured the per-call bound and read several pages.
    spans.foreach((a, b, p) => assert(b - a <= settings.storeCallBoundMillis + 40 && p >= 1, spans))
    assert(spans.exists(_._3 >= 4), spans)
    // One call was in flight at S (so the in-flight term is exercised, not vacuous) ...
    assert(
      spans.exists((a, b, _) => a < stage && b > stage),
      s"no call straddles $stage ms: $spans"
    )
    // ... and none started after it (30 ms of slack for the clock readings).
    assert(spans.forall(_._1 <= stage + 30), spans)
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.DeadlineExceeded))
    assert(r.auditWritten)
    assert(
      elapsed <= settings.worstCaseMillis,
      s"returned after $elapsed ms > ${settings.worstCaseMillis} ms"
    )
  }

  test(
    "major 5: storage's page-cap and per-call-deadline errors map to fixed text, never raw text"
  ) {
    val capText =
      "dynamodb:Query ResearcherDirectory: more than 4 pages or batches in one request-path call"
    val overrun = "per-call deadline exceeded"
    val errors = Seq(
      StorageError.Unsupported(capText) -> "unsupported request",
      StorageError.RetriesExhausted("dynamodb:Query", 4, overrun) -> "retries exhausted"
    )
    errors.foreach { (err, kind) =>
      assertEquals(CollaborationWorkflow.errorKind(err), kind)
      val s = CollabWorld.stores()
      val failing: ResearcherDirectory = new ResearcherDirectory:
        def exact(n: String, limit: Int) = Left(err)
        def bySurname(x: String, limit: Int) = Left(err)
      val (r, _, _) = run(
        "How many publications does Ada Graphwell have?",
        plan(Seq("metric-lookup"), Seq("Ada Graphwell")),
        Seq(adaPubs),
        Some(s.ports.copy(directory = failing)),
        id = s"cap-dir-${kind.replace(' ', '-')}"
      )
      assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.StoreFailure))
      assert(r.abstention.get.detail.endsWith(s"($kind)"), r.abstention.get.detail)
      val all = r.answer + ujson.write(r.toJson) + ujson.write(r.audit.toJson)
      Seq("more than 4 pages", "ResearcherDirectory", overrun).foreach(t =>
        assert(!all.contains(t), t)
      )
    }
    // A vector query past its page cap: a fixed missing-evidence note, the answer still served.
    val s = CollabWorld.stores()
    val base = s.ports.vectors
    val capped: scholarchain.storage.ports.VectorStore = new scholarchain.storage.ports.VectorStore:
      def put(i: String, v: Seq[scholarchain.storage.ports.VectorRecord]) = base.put(i, v)
      def get(i: String, k: Seq[scholarchain.core.ids.VectorKey]) = base.get(i, k)
      def query(
          i: String,
          v: Array[Float],
          k: Int,
          f: Option[scholarchain.storage.ports.MetadataFilter]
      ) =
        Left(
          StorageError.Unsupported(
            s"s3vectors:QueryVectors $i: more than 2 pages or batches in one request-path call"
          )
        )
      def describe(i: String) = base.describe(i)
    val (r, _, _) = run(
      "Describe Ada Graphwell and say how many publications Ada Graphwell has.",
      plan(Seq("metric-lookup", "semantic-explanation"), Seq("Ada Graphwell")),
      Seq(adaPubs),
      Some(s.ports.copy(vectors = capped)),
      id = "cap-vectors-1"
    )
    assertEquals(r.status, "ANSWERED", r.answer)
    assert(r.bundle.get.missing.exists(_.code == MissingCodes.SemanticUnavailable))
    assert(!(r.answer + ujson.write(r.toJson)).contains("more than 2 pages"))
  }

  test(
    "major 5: a paging call that needs more pages than its bound allows fails within the bound"
  ) {
    val settings = SmallSettings
    val s = CollabWorld.stores()
    val dir = SlowPagingDirectory(s.ports.directory, 45, 9, settings.storeCallBoundMillis, 20)
    val t0 = System.nanoTime()
    val (r, _, _) = run(
      "How many publications does Ada Graphwell have?",
      plan(Seq("metric-lookup"), Seq("Ada Graphwell")),
      Seq(adaPubs),
      Some(s.ports.copy(directory = dir)),
      settings,
      Clock.system,
      "slow-paging-2"
    )
    val elapsed = (System.nanoTime() - t0) / 1000000L
    val (a, b, pages) = dir.calls.head
    assert((b - a) / 1000000L <= settings.storeCallBoundMillis + 40, (b - a) / 1000000L)
    assert(pages < 9, pages)
    assertEquals(r.abstention.map(_.reason), Some(AbstentionReason.StoreFailure))
    assert(r.auditWritten)
    assert(elapsed <= settings.worstCaseMillis, elapsed)
  }
