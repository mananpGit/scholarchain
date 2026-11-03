package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.{
  CoauthorEdge,
  DocumentType,
  EdgeType,
  EvidenceType,
  Provenance,
  SourceType,
  SupportingWork,
  TimeWindow
}
import scholarchain.core.wire.Wire

class StableIdSuite extends munit.FunSuite:
  import Fixtures.*

  // ---- golden values -------------------------------------------------------------------
  // Every value pinned in this section was computed outside the JVM with macOS `shasum -a 256`
  // (Perl Digest::SHA) on the exact length-prefixed input written next to it (see
  // StableHash.encode: `<UTF-8 byte length>:<bytes>` per part, domain tag first). An ID is the
  // prefix plus the first 32 hex characters of the printed digest. Lengths were measured with
  // `printf '%s' '<part>' | wc -c`. None of these strings was copied from the encoder's output.

  //   printf '%s' '26:scholarchain/researcher/v15:orcid19:0000-0002-1825-0097' | shasum -a 256
  //   -> 9d92d17d3c8081576f9c015f20973c6cc5ec7c0f5e57e74883026127a78eec8e
  test("researcher ID golden value (ORCID anchor)") {
    assertEquals(r1.value, "res:9d92d17d3c8081576f9c015f20973c6c")
  }

  //   printf '%s' '26:scholarchain/researcher/v14:dblp23:homepages/l/AdaLovelace' | shasum -a 256
  //   -> 0cb283211d83f7c279aa4377267fb26fe8075114cb03e16f959603e141835020
  test("researcher ID golden value (DBLP person-key anchor)") {
    assertEquals(r2.value, "res:0cb283211d83f7c279aa4377267fb26f")
  }

  //   printf '%s' '20:scholarchain/work/v13:doi25:10.5555/scholarchain.0001' | shasum -a 256
  //   -> 536a6f14c28c27d6627f28dbd2005e468ba966ce569e73a6ef5f712a719c55fc
  test("work ID golden value (DOI anchor)") {
    assertEquals(w1.value, "work:536a6f14c28c27d6627f28dbd2005e46")
  }

  //   printf '%s' '20:scholarchain/work/v14:dblp22:journals/cacm/Turing50' | shasum -a 256
  //   -> 4dd2ea99dba6f03a7cd1844b6786c45100e642921bf0ba5d32a36a3bb8227743
  test("work ID golden value (source-key anchor)") {
    assertEquals(citedWork.value, "work:4dd2ea99dba6f03a7cd1844b6786c451")
  }

  // COAUTHORED_WITH (undirected, windowed; endpoints in canonical order r2 < r1):
  //   printf '%s' '20:scholarchain/edge/v215:COAUTHORED_WITH36:res:0cb283211d83f7c279aa4377267fb26f36:res:9d92d17d3c8081576f9c015f20973c6c4:20184:202022:coauthor-policy-2026.1' | shasum -a 256
  //   -> a34df29613d270b15d5d96c57269c387c39d100feb81d31c8b1a78c3e383924e
  // AUTHORED (directed, unwindowed; from r1 to w1, no window or policy parts):
  //   printf '%s' '20:scholarchain/edge/v28:AUTHORED36:res:9d92d17d3c8081576f9c015f20973c6c37:work:536a6f14c28c27d6627f28dbd2005e46' | shasum -a 256
  //   -> 2036a9610cdcef4a6a8b76af2fc7c3d81fddb19d15b36bbb72be27d0d6b3e0cf
  test("edge ID golden values (tag v2)") {
    assertEquals(coauthorEdge.edgeId.value, "edge:a34df29613d270b15d5d96c57269c387")
    assertEquals(graphEdge.edgeId.value, "edge:2036a9610cdcef4a6a8b76af2fc7c3d8")
  }

  // Evidence IDs: type, source count, source IDs sorted, statement. The authorship statement
  // contains single quotes, so it is double-quoted for the shell (it has no `$`, `\`, or "`").
  //   printf '%s' "24:scholarchain/evidence/v110:authorship1:236:res:9d92d17d3c8081576f9c015f20973c6c37:work:536a6f14c28c27d6627f28dbd2005e4681:Josiah Carberry is an author of 'Stable Identifiers for Scholarly Graphs' (2020)." | shasum -a 256
  //   -> eb50c7d8f47eefeeca928886b84f281db5fc7e0e272168714ce3bb57cd742e01
  //   printf '%s' '24:scholarchain/evidence/v112:text-passage1:236:chk:af7711c6d8d33d37add6c7fb82dd411737:work:536a6f14c28c27d6627f28dbd2005e4664:We define deterministic identifiers for scholarly graph records.' | shasum -a 256
  //   -> c5b4b555671edc6c713d3724700a63f3a758769314c8af791d2f3754597a44e2
  //   printf '%s' '24:scholarchain/evidence/v110:graph-path1:137:edge:a34df29613d270b15d5d96c57269c38769:Josiah Carberry and Ada Lovelace share 2 works between 2018 and 2020.' | shasum -a 256
  //   -> 4c8cbdc0e5dfdb4859dfbb40d810c4684ff1cb1983fab3e729ee888b77fe6b76
  // Bundle ID: question, evidence count, evidence IDs sorted (4c8c < c5b4 < eb50):
  //   printf '%s' '22:scholarchain/bundle/v140:Who has Josiah Carberry coauthored with?1:336:evd:4c8cbdc0e5dfdb4859dfbb40d810c46836:evd:c5b4b555671edc6c713d3724700a63f336:evd:eb50c7d8f47eefeeca928886b84f281d' | shasum -a 256
  //   -> 64e1a734988ea13c2e95d41409a336e4783fdff2c0822c45b0db0894ab19847c
  // Mention ID:
  //   printf '%s' '23:scholarchain/mention/v14:dblp20:conf/kdd/CarberryL201:0' | shasum -a 256
  //   -> 44fed180be51eaeb9bd441250367823265fd5cbeb62cd93fa8a44acc3b4d0c2c
  // Run ID: see the run/v2 worked example below.
  test("evidence, bundle, mention, and run ID golden values") {
    assertEquals(authorshipEvidence.evidenceId.value, "evd:eb50c7d8f47eefeeca928886b84f281d")
    assertEquals(textEvidence.evidenceId.value, "evd:c5b4b555671edc6c713d3724700a63f3")
    assertEquals(pathEvidence.evidenceId.value, "evd:4c8cbdc0e5dfdb4859dfbb40d810c468")
    assertEquals(bundle.bundleId.value, "bnd:64e1a734988ea13c2e95d41409a336e4")
    assertEquals(m0.value, "mnt:44fed180be51eaeb9bd4412503678232")
    assertEquals(provenance.runId.value, "run:fae4970d1b806949293956d1345cd5a2")
  }

  test("golden IDs are reproduced from literal inputs, not only from fixtures") {
    // The same pinned strings, recomputed from literal values instead of fixture objects, so a
    // fixture change cannot silently move both sides of an assertion.
    val res = ResearcherId.parse("res:9d92d17d3c8081576f9c015f20973c6c").orFail
    val wrk = WorkId.parse("work:536a6f14c28c27d6627f28dbd2005e46").orFail
    assertEquals(
      StableIds.edgeId(EdgeType.Authored, res.asRef, wrk.asRef).map(_.value),
      Right("edge:2036a9610cdcef4a6a8b76af2fc7c3d8")
    )
    assertEquals(
      StableIds
        .evidenceId(
          EvidenceType.Authorship,
          Seq(wrk.asRef, res.asRef),
          "Josiah Carberry is an author of 'Stable Identifiers for Scholarly Graphs' (2020)."
        )
        .value,
      "evd:eb50c7d8f47eefeeca928886b84f281d"
    )
    val evidence = Seq(
      "evd:eb50c7d8f47eefeeca928886b84f281d",
      "evd:4c8cbdc0e5dfdb4859dfbb40d810c468",
      "evd:c5b4b555671edc6c713d3724700a63f3"
    ).map(EvidenceId.parse(_).orFail)
    assertEquals(
      StableIds.bundleId("Who has Josiah Carberry coauthored with?", evidence).value,
      "bnd:64e1a734988ea13c2e95d41409a336e4"
    )
  }

  // Cross-checked outside the JVM. Config hash of RunConfig (keys sorted, length-prefixed):
  //   printf '%s' '26:scholarchain/run-config/v11:547:scholarchain.entity-resolution.thresholds.match4:0.8556:scholarchain.entity-resolution.thresholds.possible-match3:0.656:scholarchain.graph.coauthor-edge.representative-work-cap1:539:scholarchain.graph.time-window.end-year4:202041:scholarchain.graph.time-window.start-year4:2018' | shasum -a 256
  //   -> 570e2217a9360d1db69b106ade4e57683a519e2a913bd7e41b1ec8e33bbfeb6f
  // Run ID (tag run/v2) of the fixture provenance, first 32 hex of:
  //   printf '%s' '19:scholarchain/run/v217:hadoop-parse-dblp40:0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c11:dblp-sample10:2026-10-0171:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef71:sha256:570e2217a9360d1db69b106ade4e57683a519e2a913bd7e41b1ec8e33bbfeb6f1:153:s3://scholarchain-raw-example/dblp/dblp-sample.xml.gz' | shasum -a 256
  //   -> fae4970d1b806949293956d1345cd5a20a8035937d701eac3f4892a01168ba94
  test("run config hash and run ID worked example (tag run/v2)") {
    assertEquals(
      RunConfigHash,
      "sha256:570e2217a9360d1db69b106ade4e57683a519e2a913bd7e41b1ec8e33bbfeb6f"
    )
    assertEquals(IdKind.Run.tag, "scholarchain/run/v2")
    assertEquals(
      StableIds
        .runId(
          "hadoop-parse-dblp",
          GitCommit,
          "dblp-sample",
          Some("2026-10-01"),
          Some(ManifestChecksum),
          RunConfigHash,
          Seq("s3://scholarchain-raw-example/dblp/dblp-sample.xml.gz")
        )
        .map(_.value),
      Right("run:fae4970d1b806949293956d1345cd5a2")
    )
  }

  private def runWith(commit: String = GitCommit, configHash: String = RunConfigHash) =
    StableIds.runId("s", commit, "d", Some("v"), None, configHash, Seq("s3://b/1"))

  test("runId rejects a git commit that is not 40 lowercase hex characters") {
    assert(runWith().isRight)
    Seq(
      "",
      "0f1e2d3", // abbreviated
      GitCommit.dropRight(1), // 39
      GitCommit + "0", // 41
      GitCommit.toUpperCase,
      GitCommit.dropRight(1) + "g",
      " " + GitCommit.drop(1),
      "main",
      null
    ).foreach { c =>
      assertEquals(
        runWith(commit = c),
        Left(CoreError.InvalidField("gitCommit", "expected 40 lowercase hex characters")),
        s"'$c'"
      )
    }
  }

  test("runId rejects a config hash that is not sha256:<64 lowercase hex>") {
    val hex = RunConfigHash.stripPrefix("sha256:")
    Seq(
      "",
      hex, // missing prefix
      "SHA256:" + hex,
      "sha256:" + hex.toUpperCase,
      "sha256:" + hex.dropRight(1),
      "sha256:" + hex + "0",
      "sha1:" + hex.take(40),
      RunConfigHash + " ",
      null
    ).foreach { h =>
      assertEquals(
        runWith(configHash = h),
        Left(CoreError.InvalidField("configHash", "expected sha256:<64 lowercase hex>")),
        s"'$h'"
      )
    }
  }

  test("Provenance.create reports a bad commit and config hash together, with no run-ID error") {
    val result = Provenance.create(
      datasetId = "dblp-sample",
      manifestVersion = Some("2026-10-01"),
      manifestChecksum = Some(ManifestChecksum),
      configHash = "sha256:nope",
      stage = "hadoop-parse-dblp",
      gitCommit = "0f1e2d3",
      inputUris = sidecarProvenance.inputUris,
      outputUris = sidecarProvenance.outputUris,
      inputRecordCount = 1000L,
      outputRecordCount = 990L,
      rejectedRecordCount = 10L,
      rejectedRecordUris = sidecarProvenance.rejectedRecordUris,
      counters = sidecarProvenance.counters
    )
    val fields = result.left.toOption.getOrElse(fail("expected errors")).collect {
      case CoreError.InvalidField(f, _) => f
      case CoreError.IdMismatch(f, _, _) => f
    }
    assertEquals(fields.toSet, Set("gitCommit", "configHash"))
  }

  test("two runs identical except for configuration get different run IDs") {
    val changed = RunConfig.updated("scholarchain.entity-resolution.thresholds.match", "0.90")
    assertNotEquals(StableIds.runConfigHash(changed), RunConfigHash)
    def prov(configHash: String) = Provenance
      .create(
        datasetId = "dblp-sample",
        manifestVersion = Some("2026-10-01"),
        manifestChecksum = Some(ManifestChecksum),
        configHash = configHash,
        stage = "hadoop-parse-dblp",
        gitCommit = GitCommit,
        inputUris = sidecarProvenance.inputUris,
        outputUris = sidecarProvenance.outputUris,
        inputRecordCount = 1000L,
        outputRecordCount = 990L,
        rejectedRecordCount = 10L,
        rejectedRecordUris = sidecarProvenance.rejectedRecordUris,
        counters = sidecarProvenance.counters
      )
      .orFail
    val a = prov(RunConfigHash)
    val b = prov(StableIds.runConfigHash(changed))
    assertEquals(a, sidecarProvenance)
    assertEquals(a.runId, provenance.runId, "counts are not inputs of the run ID")
    assertNotEquals(a.runId, b.runId)
    // Adding or removing a parameter also changes the hash, and so the run ID.
    assertNotEquals(StableIds.runConfigHash(RunConfig + ("extra" -> "1")), RunConfigHash)
    assertNotEquals(StableIds.runConfigHash(RunConfig - RunConfig.keys.head), RunConfigHash)
  }

  test("the same inputs always give the same run ID, whatever the map or URI order") {
    val reordered = scala.collection.immutable.ListMap.from(RunConfig.toSeq.reverse)
    assertEquals(StableIds.runConfigHash(reordered), RunConfigHash)
    def run(uris: Seq[String]) =
      StableIds.runId("s", GitCommit, "d", Some("v"), None, RunConfigHash, uris)
    val ids = (1 to 5).map(_ => run(Seq("s3://b/1", "s3://b/2")))
    assertEquals(ids.distinct.size, 1)
    assertEquals(run(Seq("s3://b/2", "s3://b/1", "s3://b/1")), ids.head)
  }

  test("a malformed config hash is rejected") {
    Seq("", "abc", "sha256:XYZ", "sha256:" + "A" * 64).foreach { h =>
      val errors = Wire.validate(provenance.copy(configHash = h)).left.toOption.getOrElse(Nil)
      assert(
        errors.exists { case CoreError.InvalidField("configHash", _) => true; case _ => false },
        h
      )
    }
  }

  // Cross-checked outside the JVM. Text hashes of the abstract and profile texts:
  //   printf '%s' 'We define deterministic identifiers for scholarly graph records.' | shasum -a 256
  //   -> 67f40d82b54eb4098e3433064904c2bf933cd781a2a9dedb5629c00ec51b7e9e
  //   printf '%s' 'Josiah Carberry is a researcher in graph mining (ORCID 0000-0002-1825-0097).' | shasum -a 256
  //   -> 2c7e9a305eae8a1a1cca92f4106cb12ebd3bbf11e29bbee2260c9aefff1f7acc
  // Abstract chunk (entity, source version, document type, ordinal "0", text hash):
  //   printf '%s' '21:scholarchain/chunk/v137:work:536a6f14c28c27d6627f28dbd2005e4615:dblp-2026-10-0313:work-abstract1:071:sha256:67f40d82b54eb4098e3433064904c2bf933cd781a2a9dedb5629c00ec51b7e9e' | shasum -a 256
  //   -> af7711c6d8d33d37add6c7fb82dd4117f6d2a9246bd0fb7f477d1473a739ade8
  // Profile chunk (ordinal None is the empty part "0:"):
  //   printf '%s' '21:scholarchain/chunk/v136:res:9d92d17d3c8081576f9c015f20973c6c15:dblp-2026-10-0318:researcher-profile0:71:sha256:2c7e9a305eae8a1a1cca92f4106cb12ebd3bbf11e29bbee2260c9aefff1f7acc' | shasum -a 256
  //   -> 3de0ffdb3e3200cad8faf1ea1b6cf38a8b4697258fe8f13520f75a3df6341915
  test("chunk and profile ID golden values") {
    assertEquals(
      StableHash.textSha256(AbstractText),
      "sha256:67f40d82b54eb4098e3433064904c2bf933cd781a2a9dedb5629c00ec51b7e9e"
    )
    assertEquals(abstractChunk.value, "chk:af7711c6d8d33d37add6c7fb82dd4117")
    assertEquals(profileChunk.value, "chk:3de0ffdb3e3200cad8faf1ea1b6cf38a")
  }

  // Cross-checked outside the JVM. Dataset snapshot (dataset ID, snapshot key):
  //   printf '%s' '32:scholarchain/dataset-snapshot/v14:dblp15:dblp-2026-10-03' | shasum -a 256
  //   -> 8a34922bac69d19729713c6068dd4f033fdc6aae5b0c0518ba6e7bb618363629
  // Claim (text, evidence count, evidence IDs sorted):
  //   printf '%s' '21:scholarchain/claim/v145:Josiah Carberry coauthored with Ada Lovelace.1:136:evd:4c8cbdc0e5dfdb4859dfbb40d810c468' | shasum -a 256
  //   -> e1a1af66b84f2bf14bf06a070188e94637f59d6417b3381c7825ac2cdb92d316
  // The fixture ER provenance run ID (run/v2 formula, same config hash as the parse run):
  //   printf '%s' '19:scholarchain/run/v225:entity-resolution-authors40:0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c11:dblp-sample10:2026-10-0171:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef71:sha256:570e2217a9360d1db69b106ade4e57683a519e2a913bd7e41b1ec8e33bbfeb6f1:143:s3://scholarchain-curated-example/mentions/' | shasum -a 256
  //   -> 1302798513fea8dabb7d0103514cf0f99d1957d1daa6bf0d3954dea683310831
  // Match decision (source, target, policy version, run ID; decidedAt is not an input):
  //   printf '%s' '30:scholarchain/match-decision/v136:mnt:44fed180be51eaeb9bd441250367823236:res:9d92d17d3c8081576f9c015f20973c6c16:er-policy-2026.136:run:1302798513fea8dabb7d0103514cf0f9' | shasum -a 256
  //   -> 485c2471cd1a7e31ada8b35bada3c16fe066c43e23b9edec4dc062a5e7aed165
  test("dataset snapshot, claim, and match-decision ID golden values") {
    assertEquals(dblpSnapshot.value, "snap:8a34922bac69d19729713c6068dd4f03")
    assertEquals(claim.claimId.value, "clm:e1a1af66b84f2bf14bf06a070188e946")
    assertEquals(erProvenance.runId.value, "run:1302798513fea8dabb7d0103514cf0f9")
    assertEquals(matchDecision.decisionId.value, "mdec:485c2471cd1a7e31ada8b35bada3c16f")
  }

  test("length-prefixed encoding is the documented byte layout") {
    val bytes = StableHash.encode(Seq("ab", "", "é"))
    // Segments: len 2 "ab", len 0 "", len 2 (UTF-8 bytes of "é").
    val expected = Seq("2:", "ab", "0:", "2:", "é").mkString
    assertEquals(new String(bytes, "UTF-8"), expected)
  }

  // ---- determinism and normalisation ----------------------------------------------------

  test("the same input yields the same ID on repeated calls") {
    val a = StableIds.researcherId(SourceKey.of(SourceType.Dblp, "homepages/l/AdaLovelace").orFail)
    assertEquals(a, r2)
    assertEquals(StableIds.workIdFor(workKey, Some(Doi)).orFail, w1)
  }

  test("equivalent DOI spellings normalise to the same work ID") {
    val spellings = Seq(
      "10.5555/SCHOLARCHAIN.0001",
      "https://doi.org/10.5555/scholarchain.0001",
      "doi:10.5555/scholarchain.0001",
      "  http://dx.doi.org/10.5555/Scholarchain.0001  "
    )
    spellings.foreach(s => assertEquals(StableIds.workIdFor(workKey, Some(s)), Right(w1), s))
  }

  test("a work with a DOI gets the same ID whatever source it came from") {
    val crossref = SourceKey.of(SourceType.Crossref, "anything").orFail
    assertEquals(StableIds.workIdFor(crossref, Some(Doi)), Right(w1))
  }

  test("equivalent ORCID spellings normalise to the same researcher ID") {
    val url = SourceKey.of(SourceType.Orcid, "https://orcid.org/0000-0002-1825-0097").orFail
    assertEquals(StableIds.researcherId(url), r1)
  }

  test("ORCID iDs with a bad checksum or shape are rejected") {
    assert(Normalization.orcid("0000-0002-1825-0098").isLeft)
    assert(Normalization.orcid("0000-0002-1825-009").isLeft)
    assertEquals(Normalization.orcid("0000-0002-1694-233x"), Right("0000-0002-1694-233X"))
  }

  test("ROR and DOI shape checks") {
    assertEquals(Normalization.ror("https://ror.org/03YRM5C26"), Right("03yrm5c26"))
    assert(Normalization.ror("13yrm5c26").isLeft)
    assert(Normalization.doi("11.1234/x").isLeft)
    assert(Normalization.doi("10.12/x").isLeft)
  }

  test("source keys are NFC-normalised and trimmed but case is kept") {
    val decomposed = "Müller"
    val composed = "Müller"
    assertEquals(SourceKey.of(SourceType.Dblp, s" $decomposed ").orFail.key, composed)
    assertNotEquals(
      StableIds.researcherId(SourceKey.of(SourceType.Dblp, "abc").orFail),
      StableIds.researcherId(SourceKey.of(SourceType.Dblp, "ABC").orFail)
    )
  }

  test("blank keys and keys with control characters are rejected") {
    assert(SourceKey.of(SourceType.Dblp, "   ").isLeft)
    assert(SourceKey.of(SourceType.Dblp, "a\u0000b").isLeft)
  }

  test("domain separation: the same key under different kinds or sources gives different IDs") {
    val k = SourceKey.of(SourceType.Dblp, "conf/kdd").orFail
    val digests = Set(
      StableIds.venueId(k).value.dropWhile(_ != ':'),
      StableIds.topicId(k).value.dropWhile(_ != ':'),
      StableIds.institutionId(k).value.dropWhile(_ != ':'),
      StableIds.researcherId(k).value.dropWhile(_ != ':')
    )
    assertEquals(digests.size, 4)
    val openalex = SourceKey.of(SourceType.OpenAlex, "conf/kdd").orFail
    assertNotEquals(StableIds.venueId(k), StableIds.venueId(openalex))
  }

  test("'doi' is reserved and is not a SourceType wire name") {
    assert(!SourceType.wireNames.contains("doi"))
  }

  test("cluster anchor selection prefers ORCID and ignores input order") {
    val orcid = orcidAnchor
    val dblp = dblpAuthorKey
    val openalex = SourceKey.of(SourceType.OpenAlex, "A5023888391").orFail
    assertEquals(StableIds.researcherIdForCluster(Seq(dblp, openalex, orcid)), Right(r1))
    assertEquals(StableIds.researcherIdForCluster(Seq(orcid, openalex, dblp)), Right(r1))
    assertEquals(StableIds.selectResearcherAnchor(Seq(openalex, dblp)), Right(dblp))
    assertEquals(StableIds.selectResearcherAnchor(Seq(dblp, openalex)), Right(dblp))
    assert(StableIds.researcherIdForCluster(Nil).isLeft)
  }

  test("evidence, bundle, and run IDs do not depend on list order or duplicates") {
    val a = StableIds.evidenceId(EvidenceType.Authorship, Seq(r1.asRef, w1.asRef), "s")
    val b = StableIds.evidenceId(EvidenceType.Authorship, Seq(w1.asRef, r1.asRef, w1.asRef), "s")
    assertEquals(a, b)
    val e = Seq(authorshipEvidence.evidenceId, pathEvidence.evidenceId)
    assertEquals(StableIds.bundleId(question, e), StableIds.bundleId(question, e.reverse))
    val run1 =
      StableIds.runId(
        "s",
        GitCommit,
        "d",
        Some("v"),
        None,
        RunConfigHash,
        Seq("s3://b/1", "s3://b/2")
      )
    val run2 =
      StableIds.runId(
        "s",
        GitCommit,
        "d",
        Some("v"),
        None,
        RunConfigHash,
        Seq("s3://b/2", "s3://b/1")
      )
    assertEquals(run1, run2)
  }

  test("run ID changes when the commit, stage, manifest, or inputs change") {
    def run(
        stage: String = "s",
        commit: String = GitCommit,
        mv: String = "v",
        in: String = "s3://b/1"
    ) =
      StableIds.runId(stage, commit, "d", Some(mv), None, RunConfigHash, Seq(in))
    val base = run()
    assertNotEquals(run(stage = "t"), base)
    assertNotEquals(run(commit = "1" * 40), base)
    assertNotEquals(run(mv = "w"), base)
    assertNotEquals(run(in = "s3://b/2"), base)
  }

  test("mention IDs reject negative positions") {
    assert(StableIds.mentionId(workKey, -1).isLeft)
  }

  // ---- parsing ----------------------------------------------------------------------------

  test("parse accepts well-formed IDs of the right kind") {
    assertEquals(ResearcherId.parse(r1.value), Right(r1))
    assertEquals(WorkId.parse(w1.value), Right(w1))
    assertEquals(StableRef.parse(w1.value).map(_.kind), Right(IdKind.Work))
  }

  test("parse rejects malformed IDs") {
    val hex = "9d92d17d3c8081576f9c015f20973c6c"
    val bad = Seq(
      "",
      hex,
      s"res$hex",
      s"res:${hex.toUpperCase}",
      s"res:${hex.dropRight(1)}",
      s"res:${hex}0",
      s"res:${hex.dropRight(1)}g",
      s"work:$hex",
      s" res:$hex",
      s"RES:$hex"
    )
    bad.foreach { s =>
      ResearcherId.parse(s) match
        case Left(CoreError.MalformedId("res", `s`, _)) => ()
        case other => fail(s"expected MalformedId for '$s', got $other")
    }
    assert(ResearcherId.parse(null).isLeft)
    assert(StableRef.parse(s"nope:$hex").isLeft)
  }

  test("undirected edge IDs are orientation-independent, directed ones are not") {
    def coauthored(a: ResearcherId, b: ResearcherId) =
      StableIds.graphEdgeId(
        EdgeType.CoauthoredWith,
        a.asRef,
        b.asRef,
        Some(window),
        Some(CoauthorPolicy)
      )
    assertEquals(coauthored(r1, r2), coauthored(r2, r1))
    assertNotEquals(
      StableIds.edgeId(EdgeType.Cites, w1.asRef, citedWork.asRef),
      StableIds.edgeId(EdgeType.Cites, citedWork.asRef, w1.asRef)
    )
  }

  // ---- coauthor edge IDs ------------------------------------------------------------------

  private def coauthorId(a: ResearcherId, b: ResearcherId, w: TimeWindow, policy: String) =
    StableIds.coauthorEdgeId(ResearcherPair.of(a, b).orFail, w, policy)

  test("coauthor edge ID: the same pair in two windows has two IDs") {
    val w2 = TimeWindow.of(2021, 2023).orFail
    assertNotEquals(
      coauthorId(r1, r2, window, CoauthorPolicy),
      coauthorId(r1, r2, w2, CoauthorPolicy)
    )
    // Windows that share an endpoint still differ.
    val w3 = TimeWindow.of(2018, 2021).orFail
    assertNotEquals(
      coauthorId(r1, r2, window, CoauthorPolicy),
      coauthorId(r1, r2, w3, CoauthorPolicy)
    )
  }

  test("coauthor edge ID: both argument orders give the same ID") {
    assertEquals(
      coauthorId(r1, r2, window, CoauthorPolicy),
      coauthorId(r2, r1, window, CoauthorPolicy)
    )
    assertEquals(coauthorId(r2, r1, window, CoauthorPolicy), Right(coauthorEdge.edgeId))
  }

  test("coauthor edge ID: a different policy version gives a different ID") {
    assertNotEquals(
      coauthorId(r1, r2, window, CoauthorPolicy),
      coauthorId(r1, r2, window, "coauthor-policy-2026.2")
    )
  }

  test("coauthor edge ID: blank or padded policy versions and inverted windows are rejected") {
    Seq("", "   ", " coauthor-policy-2026.1", "a\u0001b").foreach { p =>
      assert(coauthorId(r1, r2, window, p).isLeft, s"'$p'")
    }
    assertEquals(
      coauthorId(r1, r2, TimeWindow(2021, 2020), CoauthorPolicy),
      Left(CoreError.InvalidTimeWindow(2021, 2020))
    )
  }

  test("the generic graph edge ID of COAUTHORED_WITH equals the CoauthorEdge ID") {
    assertEquals(coauthorGraphEdge.edgeId, coauthorEdge.edgeId)
    assertEquals(
      StableIds.graphEdgeId(
        EdgeType.CoauthoredWith,
        r1.asRef,
        r2.asRef,
        Some(coauthorEdge.window),
        Some(coauthorEdge.policyVersion)
      ),
      Right(coauthorEdge.edgeId)
    )
  }

  test("edge IDs do not depend on source evidence (documented deviation, see graphEdgeId)") {
    // Same pair, window, and policy, but different supporting works and provenance: the
    // evidence differs, so the joint count and collaboration years differ, but the ID does not.
    val other = CoauthorEdge
      .create(
        r1,
        r2,
        window,
        CoauthorPolicy,
        0.5,
        Seq(SupportingWork(w1, 2020)),
        CoauthorEdge.DefaultRepresentativeWorkCap,
        graphProvenance
      )
      .orFail
    assertNotEquals(other.representativeWorkIds, coauthorEdge.representativeWorkIds)
    assertNotEquals(other.provenance, coauthorEdge.provenance)
    assertEquals(other.edgeId, coauthorEdge.edgeId)
    assertEquals(
      CoauthorEdge
        .toGraphEdge(other, SupportingWorksUri.stripSuffix(".jsonl") + "-rerun.jsonl")
        .orFail
        .edgeId,
      coauthorGraphEdge.edgeId
    )
    // A static edge re-emitted under another run keeps its ID too.
    assertEquals(
      Wire.validate(graphEdge.copy(provenance = graphProvenance)).map(_.edgeId),
      Right(graphEdge.edgeId)
    )
  }

  test("edgeId rejects windowed types, and unwindowed types reject a window or policy") {
    assert(StableIds.edgeId(EdgeType.CoauthoredWith, r1.asRef, r2.asRef).isLeft)
    assert(
      StableIds
        .graphEdgeId(EdgeType.Authored, r1.asRef, w1.asRef, Some(window), None)
        .isLeft
    )
    assert(
      StableIds
        .graphEdgeId(EdgeType.Authored, r1.asRef, w1.asRef, None, Some(CoauthorPolicy))
        .isLeft
    )
    assert(
      StableIds
        .graphEdgeId(EdgeType.CoauthoredWith, r1.asRef, r2.asRef, Some(window), None)
        .isLeft
    )
  }

  // ---- chunk, snapshot, claim, decision IDs ------------------------------------------------

  private def chunk(
      entity: StableRef = w1.asRef,
      version: String = DblpSnapshot,
      doc: DocumentType = DocumentType.WorkAbstract,
      ordinal: Option[Int] = Some(0),
      text: String = AbstractText
  ) = StableIds.chunkId(entity, version, doc, ordinal, text)

  test("chunk ID changes with each input") {
    val base = chunk()
    assertEquals(base, Right(abstractChunk))
    assertNotEquals(chunk(entity = r1.asRef), base)
    assertNotEquals(chunk(version = "dblp-2026-11-03"), base)
    assertNotEquals(chunk(doc = DocumentType.WorkMetadata), base)
    assertNotEquals(chunk(ordinal = Some(1)), base)
    assertNotEquals(chunk(ordinal = None), base)
    assertNotEquals(chunk(text = AbstractText + " "), base)
  }

  test("chunk ID from text equals chunk ID from the text hash") {
    assertEquals(
      StableIds.chunkIdForHash(
        w1.asRef,
        DblpSnapshot,
        DocumentType.WorkAbstract,
        Some(0),
        StableHash.textSha256(AbstractText)
      ),
      Right(abstractChunk)
    )
  }

  test("chunk ID rejects empty text, negative ordinals, bad hashes, and bad source versions") {
    assert(chunk(text = "").isLeft)
    assert(chunk(ordinal = Some(-1)).isLeft)
    assert(chunk(version = " ").isLeft)
    assert(
      StableIds
        .chunkIdForHash(w1.asRef, DblpSnapshot, DocumentType.WorkAbstract, None, "sha256:ABC")
        .isLeft
    )
  }

  test("chunk IDs parse and reject other kinds") {
    assertEquals(ChunkId.parse(abstractChunk.value), Right(abstractChunk))
    assertEquals(StableRef.parse(abstractChunk.value).map(_.kind), Right(IdKind.Chunk))
    assert(ChunkId.parse(w1.value).isLeft)
    assert(ChunkId.parse("chk:" + "A" * 32).isLeft)
  }

  test("snapshot IDs normalise keys and reject blank ones") {
    assertEquals(StableIds.snapshotId(" dblp ", " dblp-2026-10-03"), Right(dblpSnapshot))
    assert(StableIds.snapshotId("dblp", "  ").isLeft)
    assertNotEquals(StableIds.snapshotId("dblp", "dblp-2026-11-03"), Right(dblpSnapshot))
  }

  test("claim IDs ignore evidence order and duplicates but not text") {
    val e = Seq(authorshipEvidence.evidenceId, pathEvidence.evidenceId)
    assertEquals(StableIds.claimId("c", e), StableIds.claimId("c", e.reverse :+ e.head))
    assertNotEquals(StableIds.claimId("c", e), StableIds.claimId("c ", e))
    assertNotEquals(StableIds.claimId("c", e), StableIds.claimId("c", e.take(1)))
  }

  test("decision IDs depend on direction, policy, and run") {
    val run = erProvenance.runId
    val base = StableIds.decisionId(m0.asRef, r1.asRef, ErPolicy, run)
    assertEquals(base, Right(matchDecision.decisionId))
    assertNotEquals(StableIds.decisionId(r1.asRef, m0.asRef, ErPolicy, run), base)
    assertNotEquals(StableIds.decisionId(m0.asRef, r1.asRef, "er-policy-2026.2", run), base)
    assertNotEquals(StableIds.decisionId(m0.asRef, r1.asRef, ErPolicy, provenance.runId), base)
    assert(StableIds.decisionId(m0.asRef, r1.asRef, "", run).isLeft)
  }

  // ---- title and arXiv normalisation -------------------------------------------------------

  test("title normalisation: case, punctuation, diacritics, ligatures, whitespace") {
    assertEquals(Normalization.title(Title), Right("stable identifiers for scholarly graphs"))
    assertEquals(
      Normalization.title("  Stable   Identifiers: for Scholarly-Graphs! "),
      Right("stable identifiers for scholarly graphs")
    )
    assertEquals(Normalization.title("Müller’s Über-Graph"), Right("muller s uber graph"))
    assertEquals(Normalization.title("Eﬃcient ＡＩ"), Right("efficient ai"))
    assertEquals(Normalization.title("İstanbul"), Right("istanbul"))
    assertEquals(Normalization.title("Graphs, 2nd ed."), Right("graphs 2nd ed"))
  }

  test("title normalisation is idempotent and rejects titles without letters or digits") {
    Seq(Title, "Müller’s Über-Graph", "  A  -- B ", "Eﬃcient ＡＩ").foreach { t =>
      val once = Normalization.title(t).orFail
      assertEquals(Normalization.title(once), Right(once), t)
    }
    assert(Normalization.title("?!  --").isLeft)
    assert(Normalization.title("").isLeft)
  }

  test("arXiv IDs: prefixes and versions are stripped, both ID schemes accepted") {
    val spellings = Seq(
      "2101.00001",
      "arXiv:2101.00001",
      "ARXIV:2101.00001v3",
      "https://arxiv.org/abs/2101.00001v1",
      " http://arxiv.org/abs/2101.00001 "
    )
    spellings.foreach(s => assertEquals(Normalization.arxiv(s), Right("2101.00001"), s))
    assertEquals(Normalization.arxiv("0704.0001"), Right("0704.0001"))
    assertEquals(Normalization.arxiv("arXiv:hep-th/9901001v2"), Right("hep-th/9901001"))
    assertEquals(Normalization.arxiv("math.GT/0309136"), Right("math.GT/0309136"))
    Seq("2101.1", "21010.0001", "hep-th/990100", "HEP-TH/9901001", "10.5555/x", "").foreach { s =>
      assert(Normalization.arxiv(s).isLeft, s)
    }
  }

  test("arxiv source keys are normalised as arXiv IDs; other new sources use the generic rule") {
    assertEquals(
      SourceKey.of(SourceType.Arxiv, "arXiv:2101.00001v2").map(_.key),
      Right("2101.00001")
    )
    assert(SourceKey.of(SourceType.Arxiv, "not-an-arxiv-id").isLeft)
    assertEquals(
      SourceKey.of(SourceType.SemanticScholar, " 215416146 ").map(_.key),
      Right("215416146")
    )
    assertEquals(
      SourceKey.of(SourceType.OpenCitations, "omid:br/0612058700").map(_.key),
      Right("omid:br/0612058700")
    )
  }
