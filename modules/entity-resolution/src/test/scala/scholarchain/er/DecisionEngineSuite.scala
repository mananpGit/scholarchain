package scholarchain.er

import scholarchain.core.model.{MatchOutcome, SourceType}
import scholarchain.er.decision.{DecisionEngine, ExactView, LlmTrace}
import scholarchain.er.features.FeatureCatalog as F
import scholarchain.er.llm.AdjudicationOutcome
import scholarchain.er.policy.{MatchPath, PolicyConfig}

class DecisionEngineSuite extends munit.FunSuite:
  import ErFixtures.*

  val a = mentionRef(SourceType.Dblp, "conf/x/A20", 0)
  val b = mentionRef(SourceType.Dblp, "conf/y/B21", 1)
  val o = mentionRef(SourceType.OpenAlex, "W7", 2)

  def engine(side: ErFixtures.MapSide = sideOf(), exact: ExactView = ExactView.empty) =
    DecisionEngine(policy, side, exact)

  val sameName = sideOf(
    Seq(
      mentionSide(a, "Ann Lee", authorKey = Some("Ann Lee")),
      mentionSide(b, "Ann Lee", authorKey = Some("Ann Lee"))
    )
  )

  test("an exact cluster decides before any other rule (resolved first)") {
    val exact = new ExactView:
      def sameCluster(x: String, y: String) = Some("orcid")
      def conflictBetween(x: String, y: String) = None
    val v =
      engine(sameName, exact).decide(researcherPair(a, b, categorical = Map("orcid" -> "disagree")))
    assertEquals(v.outcome, MatchOutcome.Accepted)
    assertEquals(v.path, MatchPath.ExactId)
    assertEquals(v.rulesFired.head, "path:exact-id")
    assert(v.reasonCodes.contains("shared-orcid"))
  }

  test("a pair separated by an exact-group conflict is a CONFLICT") {
    val exact = new ExactView:
      def sameCluster(x: String, y: String) = None
      def conflictBetween(x: String, y: String) = Some("g")
    val v = engine(sameName, exact).decide(researcherPair(a, b))
    assertEquals(v.outcome, MatchOutcome.Conflict)
    assert(v.reasonCodes.nonEmpty)
  }

  test("M3: a pair across a conflict that transitivity bypasses is a CONFLICT, not ACCEPTED") {
    import scholarchain.core.model.{
      ExactIdentifierMatch,
      IdentifierClaim,
      IdentifierType,
      MatchEntityKind
    }
    import scholarchain.er.exact.ExactIdResolution
    val prov = provenance("J04b-ExactIdentifierJoin", "dblp+openalex")
    val o1 = mentionRef(SourceType.OpenAlex, "W1", 0)
    val o2 = mentionRef(SourceType.OpenAlex, "W2", 0)
    val orcid = "0000-0002-1825-0097"
    // Kind B: one ORCID, two OpenAlex author IDs: the two parts are held apart ...
    val conflict = ExactIdentifierMatch
      .create(
        MatchEntityKind.Researcher,
        IdentifierType.Orcid,
        orcid,
        Seq(o1, o2),
        Seq(
          IdentifierClaim(IdentifierType.OpenAlex, "A1", o1),
          IdentifierClaim(IdentifierType.OpenAlex, "A2", o2)
        ),
        prov
      )
      .orFail
    // ... and a second group links them anyway (the bypass).
    val link = ExactIdentifierMatch
      .create(MatchEntityKind.Researcher, IdentifierType.OpenAlex, "A9", Seq(o1, o2), Nil, prov)
      .orFail
    val r = ExactIdResolution(Seq(conflict, link), "er-policy-v2")
    assert(r.conflicts.head.bypassedByTransitivity)
    assert(r.view.sameCluster(o1.recordId.value, o2.recordId.value).isDefined)
    assert(r.view.conflictBetween(o1.recordId.value, o2.recordId.value).isDefined)
    val side = sideOf(Seq(mentionSide(o1, "Ann Lee"), mentionSide(o2, "Ann Lee")))
    val v = engine(side, r.view).decide(researcherPair(o1, o2))
    assertEquals((v.outcome, v.path), (MatchOutcome.Conflict, MatchPath.ExactId))
    assertEquals(v.reasonCodes, Vector("exact-group-identifier-disagreement"))
  }

  test("ORCID agreement accepts; disagreement blocks the merge") {
    val acc = engine(sameName).decide(researcherPair(a, b, categorical = Map("orcid" -> "agree")))
    assertEquals((acc.outcome, acc.path), (MatchOutcome.Accepted, MatchPath.ExactId))
    val side = sideOf(
      Seq(
        mentionSide(a, "Ann Lee", authorKey = Some("Ann Lee")),
        mentionSide(b, "Ann Lee", authorKey = Some("Ann Leee"))
      )
    )
    val rej = engine(side).decide(
      researcherPair(
        a,
        b,
        categorical = Map("orcid" -> "disagree", "source_author_key" -> "disagree")
      )
    )
    assertEquals((rej.outcome, rej.path), (MatchOutcome.Rejected, MatchPath.ExactId))
    assert(rej.reasonCodes.contains("orcid-disagree"))
  }

  test("ORCID disagreement contradicted by an agreeing DBLP person key is a CONFLICT") {
    val v = engine(sameName).decide(
      researcherPair(a, b, categorical = Map("orcid" -> "disagree", "source_author_key" -> "agree"))
    )
    assertEquals(v.outcome, MatchOutcome.Conflict)
    assertEquals(v.reasonCodes, Vector("orcid-disagree", "dblp-person-key-agree"))
  }

  test("deterministic: different DBLP homonym suffixes reject; an unambiguous DBLP key accepts") {
    val sfx = sideOf(Seq(mentionSide(a, "Wei Wang 0001"), mentionSide(b, "Wei Wang 0002")))
    val r = engine(sfx).decide(researcherPair(a, b))
    assertEquals((r.outcome, r.path), (MatchOutcome.Rejected, MatchPath.DeterministicBibliographic))
    val unamb = sideOf(
      Seq(
        mentionSide(a, "Rare Name", dblpKeys = Some(1)),
        mentionSide(b, "Rare Name", dblpKeys = Some(1))
      )
    )
    val acc =
      engine(unamb).decide(researcherPair(a, b, categorical = Map("source_author_key" -> "agree")))
    assertEquals(
      (acc.outcome, acc.path),
      (MatchOutcome.Accepted, MatchPath.DeterministicBibliographic)
    )
  }

  test("an agreeing but unsuffixed key of an ambiguous DBLP name goes to the score") {
    val amb = sideOf(
      Seq(
        mentionSide(a, "Wei Wang", dblpKeys = Some(9)),
        mentionSide(b, "Wei Wang", dblpKeys = Some(9))
      )
    )
    val v =
      engine(amb).decide(researcherPair(a, b, categorical = Map("source_author_key" -> "agree")))
    assertNotEquals(v.path, MatchPath.DeterministicBibliographic)
    assertEquals(v.path, MatchPath.Probabilistic)
  }

  test("probabilistic bands: strong evidence accepts, different given names reject") {
    val strong =
      sideOf(Seq(mentionSide(a, "Ann Lee", team = 3), mentionSide(o, "Ann Lee", team = 3)))
    val v = engine(strong).decide(
      researcherPair(
        a,
        o,
        numeric = Map("peer_surname_jaccard" -> 0.5),
        categorical = Map("surname" -> "agree", "initials" -> "agree")
      )
    )
    assertEquals((v.outcome, v.path), (MatchOutcome.Accepted, MatchPath.Probabilistic))
    assert(v.score >= policy.thresholds.accept)
    val weak = sideOf(Seq(mentionSide(a, "Hsin Lin"), mentionSide(o, "Huang Lin")))
    val w = engine(weak).decide(
      researcherPair(
        a,
        o,
        numeric = Map("peer_surname_jaccard" -> 0.0),
        categorical = Map("surname" -> "agree", "initials" -> "agree")
      )
    )
    assertEquals(w.outcome, MatchOutcome.Rejected)
    assert(w.score < policy.thresholds.reject)
  }

  test("the same name with no other evidence is unresolved and may go to the LLM band") {
    val side = sideOf(
      Seq(
        mentionSide(a, "Ann Lee", team = 3, year = Some(2000)),
        mentionSide(o, "Ann Lee", team = 3, year = Some(2018))
      )
    )
    val v = engine(side).decide(
      researcherPair(
        a,
        o,
        numeric = Map("peer_surname_jaccard" -> 0.0),
        categorical = Map("surname" -> "agree", "initials" -> "agree")
      )
    )
    assertEquals(v.outcome, MatchOutcome.Unresolved)
    assertEquals(v.llmEligible, policy.thresholds.inLlmBand(v.score))
    assert(v.features.contains(F.Score))
  }

  val w1 = workRef(SourceType.Dblp, "conf/a/X20", Some("10.1000/a"))
  val w2 = workRef(SourceType.OpenAlex, "W99", Some("10.1000/b"))
  val w3 = workRef(SourceType.Dblp, "journals/a/Y21")

  test("works: DOI disagreement blocks; with a strong bibliographic match it is a CONFLICT") {
    val diff =
      sideOf(ws = Seq(workSide(w1, "A study of things"), workSide(w2, "Completely other topic")))
    val r = engine(diff).decide(workPair(w1, w2, categorical = Map("doi" -> "disagree")))
    assertEquals((r.outcome, r.path), (MatchOutcome.Rejected, MatchPath.ExactId))
    val same =
      sideOf(ws = Seq(workSide(w1, "A study of things"), workSide(w2, "A Study of Things")))
    val c = engine(same).decide(
      workPair(w1, w2, numeric = Map("year_gap" -> 0.0), categorical = Map("doi" -> "disagree"))
    )
    assertEquals(c.outcome, MatchOutcome.Conflict)
    assert(c.reasonCodes.contains("bibliographic-match"))
  }

  test(
    "works: two same-source records with different DOIs and one title are REJECTED, not CONFLICT"
  ) {
    val w5 = workRef(SourceType.Dblp, "journals/b/Z20", Some("10.1000/c"))
    val same =
      sideOf(ws = Seq(workSide(w1, "A study of things"), workSide(w5, "A Study of Things")))
    val v = engine(same).decide(
      workPair(w1, w5, numeric = Map("year_gap" -> 0.0), categorical = Map("doi" -> "disagree"))
    )
    assertEquals((v.outcome, v.path), (MatchOutcome.Rejected, MatchPath.ExactId))
  }

  test("works: DOI agreement with arXiv disagreement is a CONFLICT") {
    val v =
      engine().decide(workPair(w1, w2, categorical = Map("doi" -> "agree", "arxiv" -> "disagree")))
    assertEquals(v.outcome, MatchOutcome.Conflict)
  }

  test(
    "works: two DBLP records are distinct publications; cross-source title+year+authors accepts"
  ) {
    val side = sideOf(ws = Seq(workSide(w1, "Same Title"), workSide(w3, "Same Title")))
    val v = engine(side).decide(
      workPair(w1, w3, numeric = Map("year_gap" -> 0.0, "author_surname_jaccard" -> 1.0))
    )
    assertEquals((v.outcome, v.path), (MatchOutcome.Rejected, MatchPath.DeterministicBibliographic))
    val w4 = workRef(SourceType.OpenAlex, "W100")
    val side2 = sideOf(ws = Seq(workSide(w3, "Same Title"), workSide(w4, "Same title.")))
    val v2 = engine(side2).decide(
      workPair(w3, w4, numeric = Map("year_gap" -> 1.0, "author_surname_jaccard" -> 1.0))
    )
    assertEquals(
      (v2.outcome, v2.path),
      (MatchOutcome.Accepted, MatchPath.DeterministicBibliographic)
    )
  }

  def trace(p: Option[AdjudicationOutcome], valid: Boolean) =
    LlmTrace("m", "p", p, valid, if valid then Nil else Seq("x"), cacheHit = false, applied = false)

  test("LLM: an untrusted client's proposal is recorded but leaves the pair UNRESOLVED") {
    val e = engine()
    val base = e.decide(researcherPair(a, o))
    val v =
      e.applyLlm(base, trace(Some(AdjudicationOutcome.Accept), valid = true), clientTrusted = false)
    assertEquals(v.outcome, MatchOutcome.Unresolved)
    assertEquals(v.path, MatchPath.LlmAdjudicated)
    assert(v.reasonCodes.contains("llm-proposed-accept"))
    assert(v.reasonCodes.contains("llm-client-untrusted"))
    assertEquals(v.modelVersion, Some("m"))
  }

  test("LLM: a trusted client's valid proposal applies; abstain stays unresolved") {
    val e = engine()
    val base = e.decide(researcherPair(a, o))
    assertEquals(
      e.applyLlm(base, trace(Some(AdjudicationOutcome.Accept), valid = true), clientTrusted = true)
        .outcome,
      MatchOutcome.Accepted
    )
    assertEquals(
      e.applyLlm(base, trace(Some(AdjudicationOutcome.Reject), valid = true), clientTrusted = true)
        .outcome,
      MatchOutcome.Rejected
    )
    assertEquals(
      e.applyLlm(base, trace(Some(AdjudicationOutcome.Abstain), valid = true), clientTrusted = true)
        .outcome,
      MatchOutcome.Unresolved
    )
  }

  test("LLM: invalid output falls back to UNRESOLVED even from a trusted client") {
    val e = engine()
    val v =
      e.applyLlm(e.decide(researcherPair(a, o)), trace(None, valid = false), clientTrusted = true)
    assertEquals(v.outcome, MatchOutcome.Unresolved)
    assert(v.reasonCodes.contains("llm-output-invalid"))
  }

  test("every verdict carries its features and its path as the first fired rule") {
    val v = engine(sameName).decide(researcherPair(a, b))
    assert(v.features.nonEmpty)
    assert(v.rulesFired.head.startsWith("path:"))
  }

  // ---- er-policy-v2 rules ----

  val c0 = mentionRef(SourceType.Dblp, "conf/icchp/CkoCCGLL06", 1)
  val c1 = mentionRef(SourceType.Dblp, "conf/icchp/CkoCCGLL06", 2)

  test("same-record rule: two mentions on one work record are REJECTED before scoring") {
    // Strong name evidence that v1 accepted or sent to the band (like rq-0087 / rq-0104 / rq-0153).
    val side = sideOf(
      Seq(
        mentionSide(c0, "Ming-Chung Chen", position = 1, team = 6),
        mentionSide(c1, "Ming-Chung Chen", position = 2, team = 6)
      )
    )
    val p = researcherPair(
      c0,
      c1,
      numeric = Map("peer_surname_jaccard" -> 0.8),
      categorical = Map("surname" -> "agree", "initials" -> "agree")
    )
    val v = engine(side).decide(p)
    assertEquals((v.outcome, v.path), (MatchOutcome.Rejected, MatchPath.DeterministicBibliographic))
    assertEquals(v.reasonCodes, Vector(DecisionEngine.SameRecordRule))
    assert(!v.llmEligible)
    val (p0, o0) = v.counterfactuals(DecisionEngine.SameRecordRule)
    assertNotEquals(o0, MatchOutcome.Rejected)
    // Without the rule (v1) the same pair is decided by score.
    val v1 = DecisionEngine(PolicyConfig.load("er-policy-v1").orFail.config, side, ExactView.empty)
      .decide(p)
    assertEquals((v1.path, v1.outcome), (p0, o0))
  }

  test("same-record rule overrides an exact cluster and records the identifier anomaly") {
    val exact = new ExactView:
      def sameCluster(x: String, y: String) = Some("orcid")
      def conflictBetween(x: String, y: String) = None
    val v = engine(sameName, exact).decide(researcherPair(c0, c1))
    assertEquals(v.outcome, MatchOutcome.Rejected)
    assert(v.reasonCodes.contains("identifier-shared-within-record"))
    assertEquals(
      v.counterfactuals(DecisionEngine.SameRecordRule),
      (MatchPath.ExactId, MatchOutcome.Accepted)
    )
  }

  test(
    "preprint-version: arXiv DOI against publisher DOI with matching title and authors accepts"
  ) {
    val pre =
      workRef(SourceType.Dblp, "journals/corr/abs-2007-06334", Some("10.48550/arxiv.2007.06334"))
    val pub = workRef(SourceType.OpenAlex, "W3108659450", Some("10.1007/978-3-030-58565-5_34"))
    val side = sideOf(ws =
      Seq(
        workSide(
          pre,
          "Active Crowd Counting with Limited Supervision.",
          doi = Some("10.48550/arxiv.2007.06334")
        ),
        workSide(
          pub,
          "Active Crowd Counting with Limited Supervision",
          doi = Some("10.1007/978-3-030-58565-5_34")
        )
      )
    )
    val p = workPair(
      pre,
      pub,
      numeric = Map("year_gap" -> 0.0, "author_surname_jaccard" -> 1.0),
      categorical = Map("doi" -> "disagree")
    )
    val v = engine(side).decide(p)
    assertEquals((v.outcome, v.path), (MatchOutcome.Accepted, MatchPath.DeterministicBibliographic))
    assert(v.reasonCodes.contains(DecisionEngine.PreprintVersionRule))
    assertEquals(v.features(F.PreprintVersion), 1.0)
    assertEquals(
      v.counterfactuals(DecisionEngine.PreprintVersionRule),
      (MatchPath.ExactId, MatchOutcome.Conflict)
    )
    // Authors that do not match keep the v1 CONFLICT.
    val weak =
      engine(side).decide(p.copy(numeric = Map("year_gap" -> 0.0, "author_surname_jaccard" -> 0.2)))
    assertEquals(weak.outcome, MatchOutcome.Conflict)
    // Two publisher DOIs are not a preprint pair.
    val two = sideOf(ws =
      Seq(
        workSide(w1, "A study of things", doi = Some("10.1000/a")),
        workSide(w2, "A Study of Things", doi = Some("10.1000/b"))
      )
    )
    val c = engine(two).decide(
      workPair(
        w1,
        w2,
        numeric = Map("year_gap" -> 0.0, "author_surname_jaccard" -> 1.0),
        categorical = Map("doi" -> "disagree")
      )
    )
    assertEquals(c.outcome, MatchOutcome.Conflict)
  }

  // m2: negative cases of the preprint-version rule. The rule has no year parameter of its own: it
  // sits under the strong-bibliographic check, so it inherits identifierConflictYearGapMax (1).
  val preDoi = "10.48550/arxiv.2007.06334"
  val pubDoi = "10.1007/978-3-030-58565-5_34"
  val title = "Active Crowd Counting with Limited Supervision"
  val pre = workRef(SourceType.Dblp, "journals/corr/abs-2007-06334", Some(preDoi))
  val pub = workRef(SourceType.OpenAlex, "W3108659450", Some(pubDoi))
  def preprintSide(preYear: Option[Int], pubYear: Option[Int]) = sideOf(ws =
    Seq(
      workSide(pre, title + ".", year = preYear, doi = Some(preDoi)),
      workSide(pub, title, year = pubYear, doi = Some(pubDoi))
    )
  )
  val strongAuthors = Map("author_surname_jaccard" -> 1.0)

  test("m2: preprint-version with a year gap of 2 is REJECTED, not accepted") {
    assertEquals(policy.deterministic.identifierConflictYearGapMax, 1)
    val v = engine(preprintSide(Some(2020), Some(2022))).decide(
      workPair(pre, pub, numeric = strongAuthors, categorical = Map("doi" -> "disagree"))
    )
    assertEquals(v.features(F.PreprintVersion), 1.0)
    assertEquals(v.features(F.YearGap), 2.0)
    assertEquals((v.outcome, v.path), (MatchOutcome.Rejected, MatchPath.ExactId))
    assert(!v.reasonCodes.contains(DecisionEngine.PreprintVersionRule))
    // The same pair one year apart is accepted (control).
    val ok = engine(preprintSide(Some(2020), Some(2021))).decide(
      workPair(pre, pub, numeric = strongAuthors, categorical = Map("doi" -> "disagree"))
    )
    assertEquals(ok.outcome, MatchOutcome.Accepted)
  }

  test("m2: preprint-version with a missing year is REJECTED, not accepted") {
    val v = engine(preprintSide(None, Some(2021))).decide(
      workPair(pre, pub, numeric = strongAuthors, categorical = Map("doi" -> "disagree"))
    )
    assertEquals(v.features(F.PreprintVersion), 1.0)
    assert(!v.features.contains(F.YearGap))
    assertEquals(v.features.get(F.YearMissing), Some(1.0))
    assertEquals((v.outcome, v.path), (MatchOutcome.Rejected, MatchPath.ExactId))
    assert(!v.reasonCodes.contains(DecisionEngine.PreprintVersionRule))
  }

  test("m2: a same-source arXiv/publisher pair is not accepted as preprint-version") {
    val pubDblp = workRef(SourceType.Dblp, "conf/eccv/ActiveCrowd20", Some(pubDoi))
    val side = sideOf(ws =
      Seq(
        workSide(pre, title + ".", doi = Some(preDoi)),
        workSide(pubDblp, title, doi = Some(pubDoi))
      )
    )
    val v = engine(side).decide(
      workPair(
        pre,
        pubDblp,
        numeric = strongAuthors + ("year_gap" -> 0.0),
        categorical = Map("doi" -> "disagree")
      )
    )
    assertEquals(v.features(F.PreprintVersion), 1.0)
    assertNotEquals(v.outcome, MatchOutcome.Accepted)
    assert(!v.reasonCodes.contains(DecisionEngine.PreprintVersionRule))
  }

  test("m2: arXiv-ID disagreement together with DOI disagreement is not preprint-version") {
    val v = engine(preprintSide(Some(2020), Some(2020))).decide(
      workPair(
        pre,
        pub,
        numeric = strongAuthors,
        categorical = Map("doi" -> "disagree", "arxiv" -> "disagree")
      )
    )
    assertEquals(v.features(F.PreprintVersion), 1.0)
    assertEquals(v.features(F.ArxivAgreement), 0.0)
    assertNotEquals(v.outcome, MatchOutcome.Accepted)
    assertEquals(v.outcome, MatchOutcome.Conflict)
    assert(!v.reasonCodes.contains(DecisionEngine.PreprintVersionRule))
  }

  test("repository URL agreement is supporting evidence; a disagreement never blocks") {
    val x = workRef(SourceType.Dblp, "conf/a/U1")
    val y = workRef(SourceType.OpenAlex, "W501")
    def side(u: String) = sideOf(ws =
      Seq(
        workSide(x, "Graph learning at scale")
          .copy(repositoryUrls = Set("https://example.org/p/1")),
        workSide(y, "Graph learning at scale, revisited").copy(repositoryUrls = Set(u))
      )
    )
    val p = workPair(x, y, numeric = Map("year_gap" -> 0.0, "author_surname_jaccard" -> 0.6))
    val agree = engine(side("https://example.org/p/1")).decide(p)
    val disagree = engine(side("https://other.example.com/x")).decide(p)
    assertEquals(agree.features(F.RepositoryUrlAgreement), 1.0)
    assertEquals(disagree.features(F.RepositoryUrlAgreement), 0.0)
    assert(agree.score > disagree.score)
    assertNotEquals(disagree.outcome, MatchOutcome.Conflict)
    val none = engine(
      sideOf(ws =
        Seq(
          workSide(x, "Graph learning at scale"),
          workSide(y, "Graph learning at scale, revisited")
        )
      )
    ).decide(p)
    assertEqualsDouble(disagree.score, none.score, 1e-12) // pivot 0: disagreement adds nothing
  }
