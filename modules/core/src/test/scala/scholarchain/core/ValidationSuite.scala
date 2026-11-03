package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*
import scholarchain.core.validation.Checks
import scholarchain.core.wire.Wire

/** One rejection test per validation rule. Each test starts from a valid fixture and breaks
  * exactly one thing.
  */
class ValidationSuite extends munit.FunSuite:
  import Fixtures.*

  private def edit(json: String)(f: ujson.Value => Unit): String =
    val v = ujson.read(json)
    f(v)
    v.render()

  private def assertRejects[A](result: Either[List[CoreError], A])(
      pf: PartialFunction[CoreError, Boolean]
  )(using loc: munit.Location): Unit =
    result match
      case Right(a) => fail(s"expected rejection, got $a")
      case Left(errors) =>
        assert(errors.exists(e => pf.applyOrElse(e, _ => false)), s"unexpected errors: $errors")

  // ---- missing provenance ----------------------------------------------------------------

  test("decode rejects a data record without provenance (absent)") {
    val json = edit(Wire.encode(work))(_.obj.remove("provenance"))
    assertEquals(
      Wire.decode[WorkRecord](json),
      Left(List(CoreError.MissingProvenance("WorkRecord")))
    )
  }

  test("decode rejects a data record with null provenance") {
    val json = edit(Wire.encode(coauthorEdge))(_("provenance") = ujson.Null)
    assertEquals(
      Wire.decode[CoauthorEdge](json),
      Left(List(CoreError.MissingProvenance("CoauthorEdge")))
    )
  }

  test("decode rejects a nested evidence item with null provenance (typed, not thrown)") {
    val json = edit(Wire.encode(bundle))(_("items")(0)("provenance") = ujson.Null)
    assertEquals(
      Wire.decode[EvidenceBundle](json),
      Left(List(CoreError.MissingProvenance("EvidenceItem")))
    )
  }

  test("null in a required non-Option field is a typed DecodeFailure, not an exception") {
    val json = edit(Wire.encode(answer))(_("plan") = ujson.Null)
    assertRejects(Wire.decode[AnswerResponse](json)) {
      case CoreError.DecodeFailure("AnswerResponse", _) => true
    }
    val seqNull = edit(Wire.encode(work))(_("topicIds") = ujson.Null)
    assert(Wire.decode[WorkRecord](seqNull).isLeft)
  }

  test("every data-transformation record requires provenance; runtime records do not") {
    val requiring = RecordContracts.all.filter(_.requiresProvenance).map(_.recordType).toSet
    assertEquals(
      requiring,
      Set(
        "WorkRecord",
        "AuthorMention",
        "CanonicalResearcher",
        "AuthorshipRecord",
        "MatchDecision",
        "PublicationTeam",
        "CoauthorPairCandidate",
        "CoauthorEdge",
        "ResearcherMetrics",
        "Venue",
        "Institution",
        "Topic",
        "GraphNode",
        "GraphEdge",
        "EvidenceItem",
        "MatchCandidate",
        "BlockingKeyRecord",
        "OversizeBlock",
        "ExactIdentifierEntry",
        "ExactIdentifierMatch",
        "MentionTeamRecord",
        "AuthorPaperRecord",
        "MentionPairCandidate",
        "SourceAttributeRecord",
        "MentionInstitutionRecord",
        "AbstractTextRecord"
      )
    )
  }

  test("a provenance without manifest version and checksum is rejected") {
    val p = provenance.copy(manifestVersion = None, manifestChecksum = None)
    assertRejects(Wire.validate(work.copy(provenance = p))) {
      case CoreError.InvalidField("manifestVersion", _) => true
    }
  }

  test(
    "a provenance with a short git commit, negative count, or missing rejected files is rejected"
  ) {
    assertRejects(Wire.validate(provenance.copy(gitCommit = "c88691d"))) {
      case CoreError.InvalidField("gitCommit", _) => true
    }
    assertRejects(Wire.validate(provenance.copy(inputRecordCount = -1))) {
      case CoreError.InvalidField("inputRecordCount", _) => true
    }
    assertRejects(Wire.validate(sidecarProvenance.copy(rejectedRecordUris = Nil))) {
      case CoreError.InvalidField("rejectedRecordUris", _) => true
    }
    assertRejects(Wire.validate(provenance.copy(inputUris = Nil))) {
      case CoreError.InvalidField("inputUris", _) => true
    }
  }

  test("a provenance whose run ID does not match its fields is rejected") {
    assertRejects(Wire.validate(provenance.copy(stage = "spark-graph"))) {
      case CoreError.IdMismatch("runId", _, _) => true
    }
  }

  // ---- confidence ------------------------------------------------------------------------

  test("confidence outside [0, 1] or NaN is rejected") {
    Seq(-0.01, 1.01, Double.NaN, Double.PositiveInfinity).foreach { c =>
      assertRejects(Wire.validate(authorship.copy(confidence = c))) {
        case CoreError.ConfidenceOutOfRange("confidence", v) => v.isNaN || v == c
      }
      assertRejects(Wire.validate(claim.copy(confidence = c))) {
        case CoreError.ConfidenceOutOfRange("confidence", _) => true
      }
    }
  }

  test("confidence bounds 0 and 1 are accepted") {
    assert(Wire.validate(authorship.copy(confidence = 0.0)).isRight)
    assert(Wire.validate(authorship.copy(confidence = 1.0)).isRight)
  }

  test("decode rejects an out-of-range evidence score inside an answer") {
    val json = edit(Wire.encode(answer))(_("bundle")("items")(1)("score") = 1.5)
    assertRejects(Wire.decode[AnswerResponse](json)) {
      case CoreError.ConfidenceOutOfRange("score", 1.5) => true
    }
  }

  // ---- malformed stable IDs --------------------------------------------------------------

  test("decode rejects a malformed researcher ID") {
    val json = edit(Wire.encode(authorship))(_("researcherId") = "res:XYZ")
    assertEquals(
      Wire.decode[AuthorshipRecord](json),
      Left(List(CoreError.MalformedId("res", "res:XYZ", "expected 32 lowercase hex characters")))
    )
  }

  test("decode rejects an ID of the wrong kind") {
    val json = edit(Wire.encode(authorship))(_("workId") = r1.value)
    assertRejects(Wire.decode[AuthorshipRecord](json)) { case CoreError.MalformedId("work", v, _) =>
      v == r1.value
    }
  }

  test("decode rejects a graph node whose ID kind does not match its node type") {
    val json = edit(Wire.encode(graphNode))(_("nodeType") = "WORK")
    assertRejects(Wire.decode[GraphNode](json)) { case CoreError.MalformedId("work", _, _) => true }
  }

  test("decode rejects a well-formed but wrong stable ID (recomputation mismatch)") {
    val json = edit(Wire.encode(work))(_("workId") = citedWork.value)
    assertRejects(Wire.decode[WorkRecord](json)) {
      case CoreError.IdMismatch("workId", expected, found) =>
        expected == w1.value && found == citedWork.value
    }
  }

  test("decode rejects a coauthor edge whose edge ID belongs to another pair") {
    val json = edit(Wire.encode(coauthorEdge))(_("edgeId") = graphEdge.edgeId.value)
    assertRejects(Wire.decode[CoauthorEdge](json)) { case CoreError.IdMismatch("edgeId", _, _) =>
      true
    }
  }

  test("a malformed ORCID or a non-normalised DOI is rejected") {
    assertRejects(Wire.validate(mention.copy(orcid = Some("0000-0002-1825-0098")))) {
      case CoreError.MalformedId("orcid", _, _) => true
    }
    assertRejects(Wire.validate(work.copy(doi = Some("10.5555/SCHOLARCHAIN.0001")))) {
      case CoreError.InvalidField("doi", _) => true
    }
  }

  // ---- URIs ------------------------------------------------------------------------------

  test("Checks.uri accepts an encoded space and refuses a raw one, as RFC 3986 does") {
    assertEquals(Checks.uri("f", "file:///data/has%20space.xml"), Nil)
    assertEquals(Checks.uri("f", "s3://bucket/has%20space.xml"), Nil)
    assert(Checks.uri("f", "file:///data/has space.xml").nonEmpty)
    assert(Checks.uri("f", "file:///data/has\tspace.xml").nonEmpty)
  }

  test("Checks.uri refuses control characters") {
    Seq("\u0000", "\u0001", "\u007F", "\u0085").foreach { c =>
      assert(Checks.uri("f", s"s3://bucket/a${c}b").nonEmpty, f"U+${c.charAt(0).toInt}%04X")
    }
    assert(Wire.validate(provenance.copy(outputUris = Seq("s3://b/a\u0000b"))).isLeft)
  }

  // ---- time windows ----------------------------------------------------------------------

  test("TimeWindow.of rejects startYear > endYear and accepts equal years") {
    assertEquals(TimeWindow.of(2021, 2020), Left(CoreError.InvalidTimeWindow(2021, 2020)))
    assert(TimeWindow.of(2020, 2020).isRight)
  }

  test("decode rejects an inverted time window on a coauthor edge") {
    val json = edit(Wire.encode(coauthorEdge))(_("window")("startYear") = 2021)
    assertEquals(
      Wire.decode[CoauthorEdge](json),
      Left(List(CoreError.InvalidTimeWindow(2021, 2020)))
    )
  }

  test("an inverted time window is rejected in metrics and query plans") {
    assertRejects(Wire.validate(metrics.copy(windowStartYear = 2020, windowEndYear = 2010))) {
      case CoreError.InvalidTimeWindow(2020, 2010) => true
    }
    val step = plan.steps(1).copy(window = Some(TimeWindow(2022, 2019)))
    assertRejects(Wire.validate(plan.copy(steps = Seq(step)))) {
      case CoreError.InvalidTimeWindow(2022, 2019) => true
    }
  }

  // ---- record-specific rules -------------------------------------------------------------

  test("a claim citing evidence that is not in the bundle is rejected") {
    val stray = StableIds.evidenceId(EvidenceType.Metric, Seq(r1.asRef), "not retrieved")
    val bad = answer.copy(claims = Seq(claim.copy(evidenceIds = Seq(stray))))
    assertRejects(Wire.validate(bad)) { case CoreError.InvalidField("claims.evidenceIds", _) =>
      true
    }
  }

  test("a verified claim must cite evidence") {
    assertRejects(Wire.validate(claim.copy(evidenceIds = Nil))) {
      case CoreError.InvalidField("evidenceIds", _) => true
    }
    val unsupported =
      AnswerClaim.create(claim.text, Nil, VerificationStatus.Unsupported, 0.1, None)
    assert(unsupported.isRight, unsupported.toString)
  }

  test("PARTIALLY_SUPPORTED and CONFLICTING claims must cite evidence") {
    Seq(VerificationStatus.PartiallySupported, VerificationStatus.Conflicting).foreach { s =>
      assertRejects(AnswerClaim.create(claim.text, Nil, s, 0.5, Some("mixed evidence"))) {
        case CoreError.InvalidField("evidenceIds", reason) => reason.contains(s.wire)
      }
      assert(AnswerClaim.create(claim.text, claim.evidenceIds, s, 0.5, None).isRight)
    }
  }

  test("a coauthor edge with more representative works than joint publications is rejected") {
    assertRejects(Wire.validate(coauthorEdge.copy(jointPublicationCount = 1L))) {
      case CoreError.InvalidField("representativeWorkIds", _) => true
    }
  }

  test("a researcher with a known ORCID must be anchored on it") {
    val k = dblpAuthorKey
    val bad = researcher.copy(
      researcherId = StableIds.researcherId(k),
      anchorSource = SourceType.Dblp,
      anchorKey = k.key
    )
    assertRejects(Wire.validate(bad)) { case CoreError.InvalidField("anchorSource", _) => true }
  }

  test("graph-path evidence needs a path of at least two nodes") {
    assertRejects(Wire.validate(pathEvidence.copy(path = Seq(r1.asRef)))) {
      case CoreError.InvalidField("path.size", _) => true
    }
  }

  // ---- WorkRecord (v2 fields) --------------------------------------------------------------

  test("a normalizedTitle that is not the normalisation of title is rejected") {
    assertRejects(Wire.validate(work.copy(normalizedTitle = Title))) {
      case CoreError.InvalidField("normalizedTitle", reason) =>
        reason.contains("stable identifiers for scholarly graphs")
    }
    assertRejects(Wire.validate(work.copy(title = "?!"))) {
      case CoreError.InvalidField("title", _) => true
    }
    assertRejects(Wire.validate(work.copy(title = " "))) {
      case CoreError.InvalidField("title", _) => true
    }
  }

  test("a non-normalised or malformed arXiv ID is rejected") {
    assertRejects(Wire.validate(work.copy(arxivId = Some("arXiv:2101.00001v2")))) {
      case CoreError.InvalidField("arxivId", reason) => reason.contains("2101.00001")
    }
    assertRejects(Wire.validate(work.copy(arxivId = Some("2101.1")))) {
      case CoreError.MalformedId("arxiv", _, _) => true
    }
    assert(Wire.validate(work.copy(arxivId = None)).isRight)
  }

  test("abstractTextRef must be an absolute URI") {
    assertRejects(Wire.validate(work.copy(abstractTextRef = Some("abstracts/x.txt")))) {
      case CoreError.InvalidField("abstractTextRef", _) => true
    }
    assert(Wire.validate(work.copy(abstractTextRef = None)).isRight)
  }

  // ---- EvidenceItem (v2 fields) -------------------------------------------------------------

  test("evidence workId and chunkId must be listed in sourceRecordIds") {
    assertRejects(Wire.validate(textEvidence.copy(workId = Some(citedWork)))) {
      case CoreError.InvalidField("workId", _) => true
    }
    assertRejects(Wire.validate(textEvidence.copy(chunkId = Some(profileChunk)))) {
      case CoreError.InvalidField("chunkId", _) => true
    }
  }

  test("text-passage evidence must name its chunk; sourceUri must be absolute") {
    assertRejects(Wire.validate(textEvidence.copy(chunkId = None))) {
      case CoreError.InvalidField("chunkId", reason) => reason.contains("text-passage")
    }
    assertRejects(Wire.validate(textEvidence.copy(sourceUri = Some("doi.org/10.5555/x")))) {
      case CoreError.InvalidField("sourceUri", _) => true
    }
  }

  test("decode rejects a malformed chunk ID in evidence") {
    val json = edit(Wire.encode(textEvidence))(_("chunkId") = "chk:nothex")
    assertRejects(Wire.decode[EvidenceItem](json)) { case CoreError.MalformedId("chk", _, _) =>
      true
    }
  }

  // ---- ResearcherMetrics (v2 named fields) ---------------------------------------------------

  test("negative metric counts are rejected") {
    Seq(
      metrics.copy(publicationCount = -1) -> "publicationCount",
      metrics.copy(distinctCoauthorCount = -1) -> "distinctCoauthorCount",
      metrics.copy(totalCoauthorOccurrences = -1) -> "totalCoauthorOccurrences",
      metrics.copy(maximumCoauthorsOnOnePaper = -1) -> "maximumCoauthorsOnOnePaper",
      metrics.copy(coreness = Some(-1)) -> "coreness"
    ).foreach { (m, field) =>
      assertRejects(Wire.validate(m)) { case CoreError.InvalidField(`field`, _) => true }
    }
  }

  test("non-finite or negative metric values are rejected") {
    Seq(Double.NaN, Double.PositiveInfinity, -0.5).foreach { v =>
      assertRejects(Wire.validate(metrics.copy(weightedDegree = v))) {
        case CoreError.InvalidField("weightedDegree", _) => true
      }
      assertRejects(Wire.validate(metrics.copy(bridgeScore = Some(v)))) {
        case CoreError.InvalidField("bridgeScore", _) => true
      }
      assertRejects(Wire.validate(metrics.copy(averageCoauthorsPerPaper = v))) {
        case CoreError.InvalidField("averageCoauthorsPerPaper", _) => true
      }
    }
  }

  test("metric counts must be mutually consistent") {
    assertRejects(Wire.validate(metrics.copy(averageCoauthorsPerPaper = 1.5))) {
      case CoreError.InvalidField("averageCoauthorsPerPaper", _) => true
    }
    assertRejects(Wire.validate(metrics.copy(distinctCoauthorCount = 3))) {
      case CoreError.InvalidField("distinctCoauthorCount", _) => true
    }
    assertRejects(Wire.validate(metrics.copy(maximumCoauthorsOnOnePaper = 2))) {
      case CoreError.InvalidField("maximumCoauthorsOnOnePaper", _) => true
    }
    assertRejects(Wire.validate(metrics.copy(coreness = Some(2)))) {
      case CoreError.InvalidField("coreness", _) => true
    }
  }

  test("maximumTeamWorkIds must be distinct, sorted, and present when the count is > 0") {
    val ids = metrics.maximumTeamWorkIds
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorkIds = ids.reverse))) {
      case CoreError.InvalidField("maximumTeamWorkIds", reason) => reason.contains("sorted")
    }
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorkIds = Seq(ids.head, ids.head)))) {
      case CoreError.InvalidField("maximumTeamWorkIds", reason) => reason.contains("duplicate")
    }
    assertRejects(Wire.validate(metrics.copy(maximumTeamWorkIds = Nil))) {
      case CoreError.InvalidField("maximumTeamWorkIds", _) => true
    }
  }

  test("a researcher with no works in the window has zero metrics") {
    val empty = metrics.copy(
      publicationCount = 0,
      distinctCoauthorCount = 0,
      totalCoauthorOccurrences = 0,
      averageCoauthorsPerPaper = 0.0,
      maximumCoauthorsOnOnePaper = 0,
      maximumTeamWorkCount = 0L,
      maximumTeamWorkIds = Nil,
      maximumTeamWorksUri = None,
      weightedDegree = 0.0,
      bridgeScore = None,
      coreness = Some(0)
    )
    assertEquals(Wire.validate(empty), Right(empty))
  }

  test("metric labels must be tokens") {
    assertRejects(Wire.validate(metrics.copy(componentId = ""))) {
      case CoreError.InvalidField("componentId", _) => true
    }
    assertRejects(Wire.validate(metrics.copy(communityId = Some(" x")))) {
      case CoreError.InvalidField("communityId", _) => true
    }
  }

  // ---- AnswerClaim and AnswerResponse (v2 fields) --------------------------------------------

  test("a claim whose claimId does not match its text and evidence is rejected") {
    assertRejects(Wire.validate(claim.copy(text = claim.text + " Again."))) {
      case CoreError.IdMismatch("claimId", _, _) => true
    }
    assertRejects(Wire.validate(claim.copy(evidenceIds = Seq(authorshipEvidence.evidenceId)))) {
      case CoreError.IdMismatch("claimId", _, _) => true
    }
  }

  test("claimId ignores verification status, confidence, and uncertainty") {
    val other = AnswerClaim
      .create(claim.text, claim.evidenceIds, VerificationStatus.Conflicting, 0.2, None)
      .orFail
    assertEquals(other.claimId, claim.claimId)
  }

  test("a blank uncertainty is rejected; absent uncertainty is allowed") {
    assertRejects(Wire.validate(claim.copy(uncertainty = Some("  ")))) {
      case CoreError.InvalidField("uncertainty", _) => true
    }
    assert(Wire.validate(claim.copy(uncertainty = None)).isRight)
  }

  test("an answer may not repeat a claim ID") {
    assertRejects(Wire.validate(answer.copy(claims = Seq(claim, claim)))) {
      case CoreError.InvalidField("claims.claimId", _) => true
    }
  }

  test("malformed JSON is reported as MalformedJson, not thrown") {
    assertRejects(Wire.decode[WorkRecord]("{not json")) { case CoreError.MalformedJson(_) => true }
  }

  test("a missing required field is reported as DecodeFailure, not thrown") {
    val json = edit(Wire.encode(work))(_.obj.remove("title"))
    assertRejects(Wire.decode[WorkRecord](json)) { case CoreError.DecodeFailure("WorkRecord", _) =>
      true
    }
  }

  test("a DecodeFailure message keeps the decoder's cause, not only the JSON path") {
    // upickle wraps the reader failure in an exception whose own message is only "$"; before
    // Wire.structural joined the cause chain, that bare path was the whole message.
    val json = edit(Wire.encode(work))(_.obj.remove("title"))
    Wire.decode[WorkRecord](json) match
      case Left(List(CoreError.DecodeFailure("WorkRecord", message))) =>
        assertNotEquals(message, "$")
        assert(message.contains("missing keys in dictionary: "), message)
        assert(message.contains("title"), message)
      case other => fail(s"expected one DecodeFailure naming title, got $other")
  }

  test("validation accumulates independent errors") {
    val bad = authorship.copy(confidence = 2.0, position = -1)
    Wire.validate(bad) match
      case Left(errors) => assertEquals(errors.size, 2)
      case Right(_) => fail("expected errors")
  }
