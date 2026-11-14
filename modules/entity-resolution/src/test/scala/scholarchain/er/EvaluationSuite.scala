package scholarchain.er

import scholarchain.er.eval.*
import scholarchain.er.review.ReviewQueue

import java.nio.charset.StandardCharsets.UTF_8

/** Harness checks on the `synthetic-not-gold` fixture (labeling template, decisions file, strata
  * table). These numbers test arithmetic only and are never results.
  */
class EvaluationSuite extends munit.FunSuite:
  val dir = "synthetic-not-gold"
  def res(name: String): String =
    String(
      getClass.getClassLoader
        .getResourceAsStream(s"$dir/review-queue-v1-$name-synthetic-not-gold.tsv")
        .readAllBytes(),
      UTF_8
    )
  lazy val labeling: String = res("labeling")
  lazy val decisions: String = res("decisions")
  lazy val strata: String = res("strata")
  lazy val queue: LabeledQueue =
    LabelLoader.parse(labeling, decisions, strata).fold(e => fail(e.mkString("; ")), identity)
  lazy val report: ujson.Value = Evaluation.evaluate(queue, dir, synthetic = true)

  test("the fixture uses the frozen queue format and is marked synthetic") {
    assertEquals(labeling.linesIterator.next().split("\t", -1).toSeq, ReviewQueue.LabelingColumns)
    assertEquals(decisions.linesIterator.next().split("\t", -1).toSeq, ReviewQueue.DecisionColumns)
    assertEquals(strata.linesIterator.next().split("\t", -1).toSeq, ReviewQueue.StrataColumns)
    labeling.linesIterator.foreach(l => assertEquals(l.split("\t", -1).length, 25, l))
    decisions.linesIterator.foreach(l => assertEquals(l.split("\t", -1).length, 20, l))
    assertEquals(queue.rows.size, 14)
    assert(dir.contains(Evaluation.SyntheticMarker))
    assert(report("dataStatus").str.startsWith("SYNTHETIC-NOT-GOLD"))
  }

  test("the labeling template has no outcome, score, path, rule, or proposal column") {
    val header = labeling.linesIterator.next().split("\t").toSet
    Seq(
      "outcome",
      "score",
      "confidence",
      "match_path",
      "reason_codes",
      "rules_fired",
      "llm_proposed_outcome",
      "features_json",
      "stratum",
      "decision_id"
    ).foreach { c =>
      assert(!header(c), s"labeling template exposes $c")
    }
  }

  test("held-out researcher identity: unweighted confusion, precision, recall, F1") {
    val o = report("heldOutResults")("researcher-identity")("overall")("unweighted")
    assertEqualsDouble(o("labelled").num, 6, 0)
    assertEqualsDouble(o("precision").num, 2.0 / 3.0, 1e-9)
    assertEqualsDouble(o("recall").num, 2.0 / 3.0, 1e-9)
    assertEqualsDouble(o("f1").num, 2.0 / 3.0, 1e-9)
    assertEqualsDouble(o("coverage").num, 1.0, 1e-9)
    assertEqualsDouble(o("confusion")("same")("REJECTED").num, 1, 0)
  }

  test("held-out researcher identity: stratum-weighted estimates with intervals") {
    val w = report("heldOutResults")("researcher-identity")("overall")("stratumWeighted")
    assertEqualsDouble(w("precision")("value").num, 100.0 / 150.0, 1e-9)
    assertEqualsDouble(w("recall")("value").num, 3.0 / 13.0, 1e-9)
    assertEqualsDouble(w("f1")("value").num, 12.0 / 35.0, 1e-9)
    val p = w("precision")
    assert(p("ci95Low").num <= p("value").num && p("value").num <= p("ci95High").num)
    assertEqualsDouble(w("populationShareWithLabelledRows").num, 1.0, 1e-9)
  }

  test("work is evaluated separately, weighted and unweighted") {
    val o = report("heldOutResults")("work")("overall")
    assertEqualsDouble(o("unweighted")("precision").num, 1.0, 1e-9)
    assertEqualsDouble(o("unweighted")("recall").num, 0.5, 1e-9)
    assertEqualsDouble(o("stratumWeighted")("recall")("value").num, 10.0 / 110.0, 1e-9)
  }

  test("by match path, error analysis, per-stratum rates, and LLM proposals") {
    val r = report("heldOutResults")("researcher-identity")
    assertEqualsDouble(r("byMatchPath")("exact-id")("unweighted")("precision").num, 1.0, 1e-9)
    assertEqualsDouble(r("byMatchPath")("probabilistic")("unweighted")("labelled").num, 5, 0)
    assertEquals(r("errorAnalysis")("falsePositivesTotal").num.toInt, 1)
    assertEquals(r("errorAnalysis")("falsePositives").arr.head("rowId").str, "s02")
    assertEquals(r("errorAnalysis")("falseNegativesTotal").num.toInt, 1)
    val rate = r("sameRateByStratum")("r-prob-rejected-near-threshold")("sameRate")
    assertEqualsDouble(rate("value").num, 1.0 / 3.0, 1e-9)
    assert(rate("ci95Low").num < 1.0 / 3.0 && rate("ci95High").num > 1.0 / 3.0)
    assertEquals(r("llmProposalsVsLabels")("same/reject").num.toInt, 1)
  }

  test("the split column decides use: calibration rows feed only threshold sensitivity") {
    val grid = report("calibrationOnly")("thresholdSensitivity")("researcher-identity").arr
    val a = grid.find(g => g("accept").num == 0.8 && g("reject").num == 0.3).get
    assertEqualsDouble(a("precision").num, 1.0, 1e-9)
    assertEqualsDouble(a("recall").num, 0.5, 1e-9)
    assertEqualsDouble(a("coverage").num, 1.0 / 3.0, 1e-9)
    val b = grid.find(g => g("accept").num == 0.9 && g("reject").num == 0.4).get
    assertEqualsDouble(b("coverage").num, 1.0, 1e-9)
    // s11..s13 are calibration and do not appear in the held-out counts.
    assertEqualsDouble(
      report("heldOutResults")("researcher-identity")("overall")("unweighted")("labelled").num,
      6,
      0
    )
  }

  test("unsure and blank labels are counted and excluded") {
    assertEquals(report("unsure").num.toInt, 1)
    assertEquals(report("unlabelled").num.toInt, 1)
    assertEquals(report("labelledSameOrDifferent").num.toInt, 12)
  }

  test("an unlabelled queue reports PENDING HUMAN LABELS and computes nothing") {
    val blank = queue.copy(rows = queue.rows.map(_.copy(label = None)))
    val r = Evaluation.evaluate(blank, "real-queue", synthetic = false)
    assertEquals(r("dataStatus").str, "PENDING HUMAN LABELS")
    assert(!r.obj.contains("heldOutResults"))
  }

  test("unknown labels, bad splits, unknown rows, and missing columns are refused") {
    assert(
      LabelLoader
        .parse(labeling.replace("\tdifferent\t", "\tnon-match\t"), decisions, strata)
        .isLeft
    )
    assert(
      LabelLoader
        .parse(labeling.replace("\tcalibration\t", "\ttraining\t"), decisions, strata)
        .isLeft
    )
    assert(LabelLoader.parse(labeling.replace("s01\t", "s99\t"), decisions, strata).isLeft)
    assert(LabelLoader.parse("a\tb\n1\t2\n", decisions, strata).isLeft)
  }
