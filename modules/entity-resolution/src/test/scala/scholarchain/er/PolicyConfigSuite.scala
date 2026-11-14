package scholarchain.er

import scholarchain.er.features.FeatureCatalog
import scholarchain.er.policy.{PolicyConfig, Thresholds}

class PolicyConfigSuite extends munit.FunSuite:
  import ErFixtures.*

  /** Pins of the policy resources. Changing any threshold, weight, or rule switch changes a hash:
    * bump policyVersion, add a changelog entry and a calibration report (held-out precision,
    * recall, F1 before and after, or PENDING HUMAN LABELS), and only then update the pin.
    */
  val PinnedSha256: Map[String, String] = Map(
    "er-policy-v1" -> "sha256:bcb2de78dbda411844ea4c93e96c9c97ffa56c18f7abbb05756b5636bb3521d4",
    "er-policy-v2" -> "sha256:ee320bd232b8d99487b2f6ed3b9bdd2eb459dc04400e7054f59341f790d64e5e"
  )

  test("er-policy-v2 is current, loads, and carries its versions") {
    assertEquals(PolicyConfig.CurrentVersion, "er-policy-v2")
    assertEquals(loaded.config.policyVersion, "er-policy-v2")
    assertEquals(loaded.resource, "er-policy/er-policy-v2.json")
    assertEquals(loaded.config.scoringFeatureSetVersion, FeatureCatalog.SetVersion)
    assertEquals(FeatureCatalog.SetVersion, "er-scoring-features-v2")
    assertEquals(
      loaded.config.acceptedCandidateFeatureSetVersions,
      Seq("hadoop-candidate-features-v1")
    )
  }

  test("every policy resource is pinned: thresholds cannot change without a version bump") {
    PolicyConfig.Versions.foreach { v =>
      assertEquals(PolicyConfig.load(v).orFail.sha256, PinnedSha256(v), v)
    }
  }

  test("v1 still loads with every v2 rule switched off; v2 switches them on") {
    val v1 = PolicyConfig.load("er-policy-v1").orFail.config
    assert(!v1.deterministic.sameRecordCoauthorsReject && !v1.deterministic.preprintVersionAccept)
    assert(!v1.evidence.crossSourceKeysNotComparable && !v1.evidence.emptySetsAreMissing)
    assert(!v1.evidence.repositoryUrlSupporting && !v1.clustering.decisionCannotLink)
    val v2 = loaded.config
    assert(v2.deterministic.sameRecordCoauthorsReject && v2.deterministic.preprintVersionAccept)
    assert(v2.evidence.crossSourceKeysNotComparable && v2.evidence.emptySetsAreMissing)
    assert(v2.evidence.repositoryUrlSupporting)
    assert(v2.clustering.decisionCannotLink && v2.clustering.orcidCannotLink)
    assert(v2.clustering.dblpSuffixCannotLink && v2.clustering.publisherDoiCannotLink)
  }

  test("v2 keeps the v1 thresholds, band, budget, and weights; it only adds the URL weight") {
    val v1 = PolicyConfig.load("er-policy-v1").orFail.config
    val v2 = loaded.config
    assertEquals(v2.thresholds, v1.thresholds)
    assertEquals(v2.llm, v1.llm)
    assertEquals(v2.researcherWeights, v1.researcherWeights)
    assertEquals(
      v2.workWeights.terms.filterNot(_.feature == FeatureCatalog.RepositoryUrlAgreement),
      v1.workWeights.terms
    )
    val url = v2.workWeights.terms.find(_.feature == FeatureCatalog.RepositoryUrlAgreement).get
    assertEquals(url.pivot, 0.0) // a disagreement (0) adds nothing to the score
  }

  test("the changelog lists every rule change and states that no label was used") {
    val text = String(
      getClass.getClassLoader.getResourceAsStream("er-policy/POLICY-CHANGELOG.md").readAllBytes(),
      java.nio.charset.StandardCharsets.UTF_8
    )
    Seq(
      "Homonym DBLP-key rule",
      "Same-source DOI disagreement",
      "Repository-URL rule",
      "Same-record rule",
      "Exact-identifier path before blocking",
      "Preprint-version rule",
      "Cross-source source keys are not comparable",
      "Empty sets are missing",
      "Cluster cannot-link constraints",
      "No change below used labels"
    ).foreach(s => assert(text.contains(s), s))
  }

  test("accept, reject, and LLM band are separate and ordered") {
    val t = loaded.config.thresholds
    assertEquals(t.problems, Nil)
    assert(t.reject < t.llmBandLow && t.llmBandLow < t.llmBandHigh && t.llmBandHigh <= t.accept)
    assert(t.inLlmBand(t.llmBandLow))
    assert(!t.inLlmBand(t.llmBandHigh))
    assert(!t.inLlmBand(t.reject - 0.01))
  }

  test("invalid thresholds are refused") {
    assert(Thresholds(0.5, 0.6, 0.55, 0.58).problems.nonEmpty)
    assert(Thresholds(0.9, 0.4, 0.3, 0.8).problems.nonEmpty)
    assert(Thresholds(0.9, 0.4, 0.6, 0.95).problems.nonEmpty)
  }

  test("weights may only name catalogued features") {
    val bad = loaded.config.copy(workWeights =
      loaded.config.workWeights.copy(terms =
        loaded.config.workWeights.terms :+ scholarchain.er.policy.WeightTerm("label", 1.0, 0.0)
      )
    )
    assert(PolicyConfig.validate(bad).exists(_.contains("unknown features")))
  }

  test("every weighted feature is defined in the catalogue with a written definition") {
    val weighted =
      (loaded.config.researcherWeights.terms ++ loaded.config.workWeights.terms).map(_.feature)
    weighted.foreach { f =>
      val d = FeatureCatalog.definition(f)
      assert(d.exists(_.definition.length > 20), s"missing definition for $f")
    }
    assertEquals(FeatureCatalog.names.size, FeatureCatalog.all.size)
  }

  test("the run config hash depends on the policy bytes") {
    val a = loaded.configHash(Map.empty)
    val b = loaded.copy(sha256 = "sha256:" + "0" * 64).configHash(Map.empty)
    assertNotEquals(a, b)
    assert(a.startsWith("sha256:"))
  }

  test("the LLM never applies untrusted outcomes") {
    assertEquals(loaded.config.llm.applyOutcomesFromUntrustedClients, false)
    assert(loaded.config.llm.budgetPerRun > 0)
  }

  test("an unknown policy version is refused") {
    assert(PolicyConfig.load("er-policy-v999").isLeft)
  }

  test("m3: the changelog does not claim that er-policy-v1.json keeps its v1 meaning") {
    val in = getClass.getClassLoader.getResourceAsStream("er-policy/POLICY-CHANGELOG.md")
    val text =
      try String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      finally in.close()
    val flat = text.replaceAll("\\s+", " ")
    assert(!flat.contains("still loads with its v1 meaning"))
    assert(flat.contains("items 3 (source-index supplement"))
    assert(flat.contains("are unconditional code changes"))
  }
