package scholarchain.spark.phase6

import org.apache.spark.sql.functions.col
import scholarchain.spark.phase6.Fixtures.*

class DecisionRulesSuite extends munit.FunSuite:

  private def decision(
      id: String,
      src: String,
      tgt: String,
      rules: Seq[String],
      outcome: String = "ACCEPTED"
  ) =
    Seq(
      id,
      src,
      tgt,
      outcome,
      1.0,
      rules,
      Seq.empty[String],
      "er-policy-v2",
      "run:x",
      "part-c-00000.jsonl.gz"
    )

  private val a = mnt(1)
  private val b = mnt(2)
  private val c = mnt(3)

  private lazy val classified = DecisionRules
    .classify(
      df(
        Inputs.DecisionSchema,
        decision("d-one", a, b, Seq("path:exact-id", "exact-id-orcid")),
        decision("d-zero", a, c, Seq("dblp-person-key-agree")),
        decision("d-two", b, c, Seq("path:exact-id", "path:probabilistic")),
        decision("d-unknown", b, c, Seq("path:fuzzy")),
        decision("d-kind", a, work(9), Seq("path:exact-id")),
        decision("d-prefix", res(1), res(2), Seq("path:exact-id")),
        decision("d-outcome", a, c, Seq("path:probabilistic"), "REJECTED"),
        decision("d-work", work(1), work(2), Seq("path:deterministic-bibliographic"))
      ),
      "ACCEPTED"
    )
    .select("decisionId", "pathEntryCount", "matchPath", "kind", "violation")
    .orderBy("decisionId")

  test("path rule: exactly one path: entry is valid, zero or two are violations") {
    val got = rows(classified)
      .map(r => r.getString(0) -> (r.getInt(1), Option(r.getString(2)), Option(r.getString(4))))
      .toMap
    assertEquals(got("d-one"), (1, Some("exact-id"), None))
    assertEquals(got("d-zero"), (0, None, Some("no-path-entry")))
    assertEquals(got("d-two"), (2, None, Some("multiple-path-entries")))
    assertEquals(got("d-unknown"), (1, Some("fuzzy"), Some("unknown-path")))
  }

  test("kind comes from the sourceId prefix and must match the targetId prefix") {
    val got = rows(classified)
      .map(r => r.getString(0) -> (Option(r.getString(3)), Option(r.getString(4))))
      .toMap
    assertEquals(got("d-one"), (Some("researcher"), None))
    assertEquals(got("d-work"), (Some("work"), None))
    assertEquals(got("d-kind"), (Some("researcher"), Some("kind-mismatch")))
    assertEquals(got("d-prefix"), (None, Some("unknown-kind")))
    assertEquals(got("d-outcome"), (Some("researcher"), Some("unexpected-outcome")))
  }

  test("dedupe on the unordered pair keeps the highest-priority path and counts conflicts") {
    val valid = DecisionRules
      .classify(
        df(
          Inputs.DecisionSchema,
          decision("d1", a, b, Seq("path:probabilistic")),
          decision("d2", b, a, Seq("path:exact-id")),
          decision("d3", a, c, Seq("path:deterministic-bibliographic")),
          decision("d4", c, a, Seq("path:deterministic-bibliographic")),
          decision("d5", b, c, Seq("path:probabilistic"))
        ),
        "ACCEPTED"
      )
      .where(col("violation").isNull)
    val got = rows(
      DecisionRules
        .dedupe(valid)
        .select("lowId", "highId", "matchPath", "rowCount", "pathConflict", "decisionIds")
        .orderBy("lowId", "highId")
    ).map(r =>
      (
        r.getString(0),
        r.getString(1),
        r.getString(2),
        r.getLong(3),
        r.getBoolean(4),
        r.getSeq[String](5)
      )
    )
    assertEquals(
      got,
      List(
        (a, b, "exact-id", 2L, true, Seq("d1", "d2")),
        (a, c, "deterministic-bibliographic", 2L, false, Seq("d3", "d4")),
        (b, c, "probabilistic", 1L, false, Seq("d5"))
      )
    )
  }
