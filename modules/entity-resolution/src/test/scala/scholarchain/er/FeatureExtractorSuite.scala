package scholarchain.er

import scholarchain.core.model.SourceType
import scholarchain.er.features.{FeatureExtractor, PairInputs, VenueSide}
import scholarchain.er.policy.PolicyConfig
import scholarchain.er.features.FeatureCatalog as F

class FeatureExtractorSuite extends munit.FunSuite:
  import ErFixtures.*

  val a = mentionRef(SourceType.Dblp, "conf/x/A20", 0)
  val b = mentionRef(SourceType.Dblp, "conf/y/B21", 1)
  val o1 = mentionRef(SourceType.OpenAlex, "W1", 0)
  val o2 = mentionRef(SourceType.OpenAlex, "W2", 0)

  def extract(side: ErFixtures.MapSide, p: scholarchain.er.features.PairInputs) =
    FeatureExtractor(policy, side).extract(p)

  test("given-name similarity: full names use Jaro-Winkler, initials use compatibility") {
    val side = sideOf(Seq(mentionSide(a, "Josiah S. Carberry"), mentionSide(b, "J. S. Carberry")))
    val f = extract(side, researcherPair(a, b))
    assertEqualsDouble(f(F.GivenNameSimilarity), 0.75, 1e-9)
    val side2 = sideOf(Seq(mentionSide(a, "Josiah Carberry"), mentionSide(b, "Josiah Carberry")))
    assertEqualsDouble(extract(side2, researcherPair(a, b))(F.GivenNameSimilarity), 1.0, 1e-9)
    val side3 = sideOf(Seq(mentionSide(a, "K. Carberry"), mentionSide(b, "Josiah Carberry")))
    assertEqualsDouble(extract(side3, researcherPair(a, b))(F.GivenNameSimilarity), 0.0, 1e-9)
  }

  test("name order: a swapped name is flagged and still scores as similar") {
    val side = sideOf(Seq(mentionSide(a, "Wang Wei"), mentionSide(b, "Wei Wang")))
    val f = extract(side, researcherPair(a, b))
    assertEqualsDouble(f(F.NameOrderSwapped), 1.0, 0.0)
    assertEqualsDouble(f(F.NameSimilarity), 1.0, 1e-9)
  }

  test("homonym suffixes are left out of name comparison and checked separately") {
    val side = sideOf(
      Seq(
        mentionSide(a, "Wei Wang 0001", authorKey = Some("Wei Wang 0001")),
        mentionSide(b, "Wei Wang 0002", authorKey = Some("Wei Wang 0002"))
      )
    )
    val f =
      extract(side, researcherPair(a, b, categorical = Map("source_author_key" -> "disagree")))
    assertEqualsDouble(f(F.NameSimilarity), 1.0, 1e-9)
    assertEqualsDouble(f(F.HomonymSuffixConflict), 1.0, 0.0)
    assertEqualsDouble(f(F.DblpPersonKeyAgreement), 0.0, 0.0)
    assertEqualsDouble(f(F.DblpPersonKeySuffixed), 1.0, 0.0)
  }

  test("coauthor overlap is absent for a solo author, not zero") {
    val side = sideOf(Seq(mentionSide(a, "Ann Lee", team = 1), mentionSide(b, "Ann Lee", team = 4)))
    val f = extract(side, researcherPair(a, b, numeric = Map("peer_surname_jaccard" -> 0.0)))
    assert(!f.contains(F.CoauthorOverlap))
    val side2 =
      sideOf(Seq(mentionSide(a, "Ann Lee", team = 3), mentionSide(b, "Ann Lee", team = 4)))
    val f2 = extract(side2, researcherPair(a, b, numeric = Map("peer_surname_jaccard" -> 0.9)))
    assertEqualsDouble(f2(F.CoauthorOverlap), policy.featureCaps(F.CoauthorOverlap), 1e-9)
  }

  test("affiliation compatibility needs affiliations on both sides") {
    val side =
      sideOf(Seq(mentionSide(a, "Ann Lee"), mentionSide(b, "Ann Lee", affiliations = true)))
    val f = extract(side, researcherPair(a, b, numeric = Map("affiliation_token_jaccard" -> 0.0)))
    assert(!f.contains(F.AffiliationCompatibility))
  }

  test("carry-over 1: a missing year yields no year distance and no guessed value") {
    val side = sideOf(Seq(mentionSide(a, "Ann Lee", year = None), mentionSide(b, "Ann Lee")))
    val f = extract(side, researcherPair(a, b))
    assert(!f.contains(F.YearProximity))
    assert(!f.contains(F.YearGap))
    assertEqualsDouble(f(F.YearMissing), 1.0, 0.0)
    val side2 = sideOf(
      Seq(
        mentionSide(a, "Ann Lee", year = Some(2000)),
        mentionSide(b, "Ann Lee", year = Some(2010))
      )
    )
    val f2 = extract(side2, researcherPair(a, b))
    assertEqualsDouble(f2(F.YearProximity), 0.5, 1e-9)
    assertEqualsDouble(f2(F.YearMissing), 0.0, 0.0)
  }

  test("author order: both first authors are compatible") {
    val side = sideOf(
      Seq(
        mentionSide(a, "Ann Lee", position = 0, team = 3),
        mentionSide(b, "Ann Lee", position = 0, team = 5)
      )
    )
    assertEqualsDouble(extract(side, researcherPair(a, b))(F.AuthorOrderCompatibility), 1.0, 0.0)
    val side2 = sideOf(
      Seq(
        mentionSide(a, "Ann Lee", position = 0, team = 3),
        mentionSide(b, "Ann Lee", position = 2, team = 5)
      )
    )
    assertEqualsDouble(extract(side2, researcherPair(a, b))(F.AuthorOrderCompatibility), 0.5, 1e-9)
  }

  test("source author keys are compared only within one source") {
    val d = mentionRef(SourceType.Dblp, "conf/z/C22", 0)
    val side = sideOf(
      Seq(
        mentionSide(d, "Ann Lee", authorKey = Some("Ann Lee")),
        mentionSide(o1, "Ann Lee", authorKey = Some("A123"))
      )
    )
    val f =
      extract(side, researcherPair(d, o1, categorical = Map("source_author_key" -> "disagree")))
    assert(!f.contains(F.DblpPersonKeyAgreement))
    assert(!f.contains(F.OpenAlexAuthorIdDisagree))
    val side2 = sideOf(
      Seq(
        mentionSide(o1, "Ann Lee", authorKey = Some("A1")),
        mentionSide(o2, "Ann Lee", authorKey = Some("A2"))
      )
    )
    val f2 =
      extract(side2, researcherPair(o1, o2, categorical = Map("source_author_key" -> "disagree")))
    assertEqualsDouble(f2(F.OpenAlexAuthorIdDisagree), 1.0, 0.0)
  }

  test("name ambiguity comes from DBLP's curated homonyms") {
    val side = sideOf(
      Seq(
        mentionSide(a, "Wei Wang", dblpKeys = Some(7)),
        mentionSide(b, "Wei Wang", dblpKeys = Some(7))
      )
    )
    assertEqualsDouble(extract(side, researcherPair(a, b))(F.NameAmbiguity), 1.0, 0.0)
    val side2 = sideOf(
      Seq(
        mentionSide(a, "Rare Name", dblpKeys = Some(1)),
        mentionSide(b, "Rare Name", dblpKeys = Some(1))
      )
    )
    assertEqualsDouble(extract(side2, researcherPair(a, b))(F.NameAmbiguity), 0.0, 0.0)
  }

  test("ORCID agreement is read from the candidate, or from both sides for a bare pair") {
    val side = sideOf(
      Seq(
        mentionSide(a, "Ann Lee", orcid = Some("0000-0002-1825-0097")),
        mentionSide(b, "Ann Lee", orcid = Some("0000-0002-1825-0097"))
      )
    )
    assertEqualsDouble(extract(side, researcherPair(a, b))(F.OrcidAgreement), 1.0, 0.0)
    assertEqualsDouble(
      extract(sideOf(), researcherPair(a, b, categorical = Map("orcid" -> "disagree")))(
        F.OrcidAgreement
      ),
      0.0,
      0.0
    )
    assert(
      !extract(sideOf(), researcherPair(a, b, categorical = Map("orcid" -> "missing")))
        .contains(F.OrcidAgreement)
    )
  }

  val w1 = workRef(SourceType.Dblp, "conf/a/X20")
  val w2 = workRef(SourceType.OpenAlex, "W99")

  test("title similarity uses core-normalised titles") {
    val side = sideOf(ws =
      Seq(workSide(w1, "Deep Learning: A Survey."), workSide(w2, "Deep learning - a survey"))
    )
    val f = extract(side, workPair(w1, w2))
    assertEqualsDouble(f(F.TitleSimilarity), 1.0, 1e-9)
    assertEqualsDouble(f(F.TitleExact), 1.0, 0.0)
  }

  test("carry-over 2: a missing citation join is absent evidence, not negative evidence") {
    val side = sideOf(ws =
      Seq(workSide(w1, "T", citations = Set.empty), workSide(w2, "T", citations = Set("c>work:x")))
    )
    val f = extract(side, workPair(w1, w2))
    assert(!f.contains(F.CitationOverlap))
    assertEqualsDouble(f(F.CitationEvidenceAvailable), 0.0, 0.0)
    val side2 = sideOf(ws =
      Seq(
        workSide(w1, "T", citations = Set("c>work:x", "c>work:y")),
        workSide(w2, "T", citations = Set("c>work:x"))
      )
    )
    val f2 = extract(side2, workPair(w1, w2))
    assertEqualsDouble(f2(F.CitationOverlap), 0.5, 1e-9)
    assertEqualsDouble(f2(F.CitationEvidenceAvailable), 1.0, 0.0)
  }

  test("absent citation evidence does not move the score") {
    val scorer = scholarchain.er.scoring.Scorer(policy)
    val base = Map(F.TitleSimilarity -> 0.9)
    assertEqualsDouble(
      scorer.score(scholarchain.core.model.MatchEntityKind.Work, base),
      scorer.score(
        scholarchain.core.model.MatchEntityKind.Work,
        base + (F.CitationEvidenceAvailable -> 0.0)
      ),
      1e-12
    )
  }

  test("venue compatibility: same ID, acronym, or name tokens") {
    val v1 = VenueSide("ven:1", Some("international conference on data engineering"), Some("ICDE"))
    val v2 = VenueSide("ven:2", Some("ieee icde"), Some("icde"))
    val side = sideOf(
      ws = Seq(workSide(w1, "T", venue = Some("ven:1")), workSide(w2, "T", venue = Some("ven:2"))),
      vs = Seq(v1, v2)
    )
    assertEqualsDouble(extract(side, workPair(w1, w2))(F.VenueCompatibility), 1.0, 0.0)
    val side2 = sideOf(
      ws = Seq(workSide(w1, "T", venue = None), workSide(w2, "T", venue = Some("ven:2"))),
      vs = Seq(v2)
    )
    assert(!extract(side2, workPair(w1, w2)).contains(F.VenueCompatibility))
  }

  test("author sequence similarity keeps order; source reliability is the lower of the two") {
    val side = sideOf(ws =
      Seq(
        workSide(w1, "T", authors = IndexedSeq("a", "b", "c")),
        workSide(w2, "T", authors = IndexedSeq("c", "b", "a"))
      )
    )
    val f = extract(side, workPair(w1, w2))
    assertEqualsDouble(f(F.AuthorSequenceSimilarity), 1.0 / 3.0, 1e-9)
    assertEqualsDouble(f(F.SourceReliability), policy.sourceReliability("openalex"), 1e-9)
  }

  // ---- er-policy-v2 evidence rules (each checked against v1, which lacks the fix) ----

  lazy val v1 = PolicyConfig.load("er-policy-v1").orFail.config
  def noted(pc: PolicyConfig, side: ErFixtures.MapSide, p: PairInputs) =
    FeatureExtractor(pc, side).extractNoted(p)

  test(
    "empty sets: no coauthor surnames on a multi-author work means coauthor overlap is missing"
  ) {
    val side = sideOf(
      Seq(
        mentionSide(a, "Ann Lee", team = 3).copy(peerSurnames = Some(0)),
        mentionSide(b, "Ann Lee", team = 3).copy(peerSurnames = Some(2))
      )
    )
    val p = researcherPair(a, b, numeric = Map("peer_surname_jaccard" -> 0.0))
    val (f, notes) = noted(policy, side, p)
    assert(!f.contains(F.CoauthorOverlap))
    assert(notes.contains(s"guard:${F.CoauthorOverlap}"))
    assertEqualsDouble(noted(v1, side, p)._1(F.CoauthorOverlap), 0.0, 0.0)
  }

  test("empty sets: a source name with no letters does not fall back to hadoop's 0 Jaccard") {
    val side = sideOf(Seq(mentionSide(a, "---"), mentionSide(b, "Ann Lee")))
    val p = researcherPair(a, b, numeric = Map("name_token_jaccard" -> 0.0))
    assert(!noted(policy, side, p)._1.contains(F.NameSimilarity))
    assertEqualsDouble(noted(v1, side, p)._1(F.NameSimilarity), 0.0, 0.0)
    // A missing source record still uses the candidate value.
    assertEqualsDouble(noted(policy, sideOf(), p)._1(F.NameSimilarity), 0.0, 0.0)
  }

  test("empty sets: venues with neither names nor acronyms are not comparable") {
    val side = sideOf(
      ws = Seq(workSide(w1, "T", venue = Some("ven:1")), workSide(w2, "T", venue = Some("ven:2"))),
      vs = Seq(VenueSide("ven:1", None, None), VenueSide("ven:2", None, None))
    )
    assert(!noted(policy, side, workPair(w1, w2))._1.contains(F.VenueCompatibility))
    assertEqualsDouble(noted(v1, side, workPair(w1, w2))._1(F.VenueCompatibility), 0.0, 0.0)
  }

  test("cross-source source keys are not comparable and are counted") {
    val d = mentionRef(SourceType.Dblp, "conf/z/C22", 0)
    val p = researcherPair(
      d,
      o1,
      categorical = Map("source_author_key" -> "disagree", "homonym_suffix" -> "disagree")
    )
    assertEquals(p.comparableAgreement("source_author_key", crossSourceNotComparable = true), None)
    assertEquals(
      p.comparableAgreement("source_author_key", crossSourceNotComparable = false),
      Some(false)
    )
    assertEquals(p.comparableAgreement("surname", crossSourceNotComparable = true), None)
    val (_, notes) = noted(policy, sideOf(), p)
    assert(notes.contains("not-comparable:source_author_key"))
    assert(notes.contains("not-comparable:homonym_suffix"))
    val same = researcherPair(a, b, categorical = Map("source_author_key" -> "agree"))
    assertEquals(
      same.comparableAgreement("source_author_key", crossSourceNotComparable = true),
      Some(true)
    )
  }

  test("repository URL agreement is present only when both works carry a repository URL") {
    val one = sideOf(ws =
      Seq(workSide(w1, "T").copy(repositoryUrls = Set("https://example.org/a")), workSide(w2, "T"))
    )
    assert(!noted(policy, one, workPair(w1, w2))._1.contains(F.RepositoryUrlAgreement))
    val both = sideOf(ws =
      Seq(
        workSide(w1, "T").copy(repositoryUrls = Set("https://example.org/a")),
        workSide(w2, "T").copy(repositoryUrls = Set("https://example.org/a", "https://b.org/x"))
      )
    )
    assertEquals(noted(policy, both, workPair(w1, w2))._1(F.RepositoryUrlAgreement), 1.0)
    assert(!noted(v1, both, workPair(w1, w2))._1.contains(F.RepositoryUrlAgreement))
  }

  test("same source record: mentions of one work record are flagged; other pairs are not") {
    val x = mentionRef(SourceType.Dblp, "conf/x/A20", 3)
    assert(researcherPair(a, x).sameSourceRecord)
    assert(!researcherPair(a, b).sameSourceRecord)
    assert(!workPair(w1, w2).sameSourceRecord)
  }
