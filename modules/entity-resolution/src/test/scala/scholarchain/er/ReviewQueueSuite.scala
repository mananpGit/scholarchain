package scholarchain.er

import scholarchain.core.model.{MatchOutcome, SourceType}
import scholarchain.er.io.Tsv
import scholarchain.er.policy.{MatchPath, ResolutionKind}
import scholarchain.er.review.*

class ReviewQueueSuite extends munit.FunSuite:
  import ErFixtures.*
  import ResolutionKind.{ResearcherIdentity as R, Work as W}

  def row(i: Int, kind: ResolutionKind, path: MatchPath, outcome: MatchOutcome): ReviewRow =
    val (l, r) =
      if kind == W then
        (workRef(SourceType.Dblp, s"conf/a/L$i"), workRef(SourceType.OpenAlex, s"W$i"))
      else
        (mentionRef(SourceType.Dblp, s"conf/a/L$i", 0), mentionRef(SourceType.OpenAlex, s"W$i", 0))
    ReviewRow(
      s"mdec:$i",
      Some(s"mcand:$i"),
      kind,
      path,
      outcome,
      0.5,
      0.5,
      "er-policy-v2",
      None,
      None,
      false,
      l,
      r,
      Seq("r"),
      Seq("path:x"),
      Map("score" -> 0.5)
    )

  def in(
      kind: ResolutionKind,
      path: MatchPath,
      outcome: MatchOutcome,
      reasons: Seq[String] = Nil,
      score: Double = 0.5,
      band: Boolean = false,
      common: Boolean = false
  ) = StratumInput(kind, path, outcome, reasons, score, band, common)

  test("strata partition every decision and carry the requested cells") {
    import MatchOutcome.*
    import MatchPath.*
    assertEquals(
      Strata.classify(in(R, DeterministicBibliographic, Rejected, Seq("same-record-coauthors"))),
      "r-same-record-rejected"
    )
    assertEquals(
      Strata.classify(
        in(R, DeterministicBibliographic, Accepted, Seq("dblp-person-key-agree"), common = true)
      ),
      "r-dblp-key-accepted-common-name"
    )
    assertEquals(
      Strata.classify(in(R, DeterministicBibliographic, Accepted, Seq("dblp-person-key-agree"))),
      "r-dblp-key-accepted-other"
    )
    assertEquals(
      Strata.classify(in(R, Probabilistic, Rejected, score = 0.35)),
      "r-prob-rejected-near-threshold"
    )
    assertEquals(
      Strata.classify(in(R, Probabilistic, Rejected, score = 0.1)),
      "r-prob-rejected-low"
    )
    assertEquals(
      Strata.classify(in(R, Probabilistic, Unresolved, score = 0.5)),
      "r-unresolved-below-band"
    )
    assertEquals(
      Strata.classify(in(R, LlmAdjudicated, Unresolved, score = 0.7, band = true)),
      "r-band-llm-adjudicated"
    )
    assertEquals(
      Strata.classify(
        in(R, Probabilistic, Unresolved, Seq("llm-budget-exhausted"), 0.7, band = true)
      ),
      "r-band-budget-exhausted"
    )
    assertEquals(Strata.classify(in(R, ExactId, Conflict)), "r-exact-conflict")
    assertEquals(
      Strata.classify(in(W, DeterministicBibliographic, Accepted, Seq("preprint-version"))),
      "w-preprint-version-accepted"
    )
    assertEquals(
      Strata.classify(in(W, DeterministicBibliographic, Rejected, Seq("dblp-distinct-records"))),
      "w-det-rejected-dblp-distinct"
    )
    assertEquals(Strata.classify(in(W, Probabilistic, Rejected)), "w-probabilistic")
    // Total: every combination lands in a defined stratum.
    for
      k <- ResolutionKind.values
      p <- MatchPath.values
      o <- MatchOutcome.values
      b <- Seq(true, false)
    do assert(Strata.byId.contains(Strata.classify(in(k, p, o, band = b))))
  }

  test("trivial work rejects are capped near 20 and the total quota is near 240") {
    val trivial =
      Strata.byId("w-det-rejected-dblp-distinct").quota + Strata.byId("w-probabilistic").quota
    assertEquals(trivial, 20)
    val total = Strata.all.map(_.quota).sum
    assert(total >= 220 && total <= 260, s"total quota $total")
    assert(Strata.byId("r-exact-accepted").quota <= 10)
  }

  test("bottom-k sampling per stratum is deterministic, order independent, and counts population") {
    val q: String => Int = _ => 5
    val a = StratifiedSampler("seed", q)
    val b = StratifiedSampler("seed", q)
    val keys = (0 until 100).map(i => s"k$i")
    keys.foreach(k =>
      a.offer(
        "r-prob-accepted",
        k,
        row(1, R, MatchPath.Probabilistic, MatchOutcome.Accepted).copy(decisionId = k)
      )
    )
    keys.reverse.foreach(k =>
      b.offer(
        "r-prob-accepted",
        k,
        row(1, R, MatchPath.Probabilistic, MatchOutcome.Accepted).copy(decisionId = k)
      )
    )
    assertEquals(
      a.retained("r-prob-accepted").map(_.decisionId).sorted,
      b.retained("r-prob-accepted").map(_.decisionId).sorted
    )
    assertEquals(a.retained("r-prob-accepted").size, 5)
    assertEquals(a.population("r-prob-accepted"), 100L)
  }

  test("splits are seeded, about 30% calibration per stratum, and row order hides strata") {
    val sel = Map(
      "r-prob-accepted" -> (0 until 20).map(i =>
        row(i, R, MatchPath.Probabilistic, MatchOutcome.Accepted)
      ),
      "w-exact-conflict" -> (100 until 110).map(i =>
        row(i, W, MatchPath.ExactId, MatchOutcome.Conflict)
      )
    )
    val q1 = ReviewQueue.assign(sel)
    val q2 = ReviewQueue.assign(sel)
    assertEquals(q1, q2)
    assertEquals(q1.count(q => q.stratum == "r-prob-accepted" && q.split == "calibration"), 6)
    assertEquals(q1.count(q => q.stratum == "w-exact-conflict" && q.split == "calibration"), 3)
    assertEquals(q1.map(_.rowId).toSet.size, 30)
    // Interleaved: the first ten row IDs are not all from one stratum.
    assert(q1.sortBy(_.rowId).take(10).map(_.stratum).distinct.size > 1)
    assertNotEquals(ReviewQueue.assign(sel, seed = 1L).map(_.split), q1.map(_.split))
  }

  test("the labeling template shows evidence only; the decisions file carries the outcome") {
    val sel = Map("r-exact-accepted" -> Seq(row(7, R, MatchPath.ExactId, MatchOutcome.Accepted)))
    val q = ReviewQueue.assign(sel)
    val ev = Evidence(
      "Ann Lee (author 1 of 3)",
      "A title",
      "venue",
      "2020",
      "Bo Wu",
      "",
      "orcid:0000-0002-1825-0097"
    )
    val (lh, lrows) = Tsv.parse(LabelingTemplate.render(q, _ => ev)).toOption.get
    assertEquals(lh, ReviewQueue.LabelingColumns)
    val x = lrows.head
    assertEquals(x("label"), "")
    assertEquals(x("left_name"), "Ann Lee (author 1 of 3)")
    assertEquals(x("left_record_id"), q.head.row.left.recordId.value)
    Seq("outcome", "score", "match_path", "llm_proposed_outcome", "rules_fired", "stratum").foreach(
      c => assert(!lh.contains(c), c)
    )
    val (dh, drows) = Tsv
      .parse(
        ReviewQueue.renderDecisions(q, Map("r-exact-accepted" -> 10L), Map("r-exact-accepted" -> 1))
      )
      .toOption
      .get
    assertEquals(dh, ReviewQueue.DecisionColumns)
    assertEquals(drows.head("row_id"), x("row_id"))
    assertEquals(drows.head("outcome"), "ACCEPTED")
    assertEquals(drows.head("stratum_population"), "10")
    val (sh, srows) =
      Tsv.parse(ReviewQueue.renderStrata(q, Map("r-exact-accepted" -> 10L))).toOption.get
    assertEquals(sh, ReviewQueue.StrataColumns)
    assertEquals(srows.size, Strata.all.size)
  }
