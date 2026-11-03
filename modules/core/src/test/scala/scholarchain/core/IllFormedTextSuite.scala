package scholarchain.core

import scholarchain.core.ids.*
import scholarchain.core.model.*

/** Stable IDs hash UTF-8, and Java encodes an unpaired surrogate as `?`, so ill-formed text can make
  * two different strings hash alike. These tests run through the real hashing path.
  */
class IllFormedTextSuite extends munit.FunSuite:
  import Fixtures.*

  private val High = "a\uD800"
  private val Low = "a\uDC00"
  private val Replaced = "a?"

  test("the hash encoding gives one byte sequence for two lone surrogates and a question mark") {
    val encoded = Seq(High, Low, Replaced).map(s => StableHash.encode(Seq(s)).toSeq)
    assertEquals(encoded.distinct.size, 1)
  }

  // ---- gates: both return Either, so ill-formed text stops here ---------------------------------

  test("source keys holding a lone surrogate are refused, so they cannot share a stable ID") {
    val ids = Seq(High, Low, "\uDC00a", "a\uD800b", "\uDC00\uD800").map { k =>
      k -> SourceKey.of(SourceType.Dblp, k).map(StableIds.researcherId(_).value)
    }
    ids.foreach {
      case (_, Left(CoreError.MalformedId("source-key", _, reason))) =>
        assert(reason.contains("surrogate"), reason)
      case (k, other) => fail(s"${k.map(_.toInt.toHexString)} gave $other; all: ${ids.map(_._2)}")
    }
  }

  test("every ID built from a source key refuses a lone surrogate") {
    assert(SourceKey.of(SourceType.OpenAlex, High).isLeft)
    assert(StableIds.snapshotId(High, "s").isLeft)
    assert(StableIds.snapshotId("d", High).isLeft)
  }

  test("tokens holding a lone surrogate are refused, so they cannot share a stable ID") {
    val run = erProvenance.runId
    val decisions = Seq(High, Low).map(StableIds.decisionId(m0.asRef, r1.asRef, _, run))
    decisions.foreach(d => assert(d.isLeft, decisions.toString))
    assert(Normalization.token("f", High).isLeft)
    assert(
      StableIds
        .candidateId(MatchEntityKind.Researcher, dblpMentionRef, openAlexMentionRef, Low)
        .isLeft
    )
    assert(StableIds.coauthorEdgeId(pair, window, High).isLeft)
    assert(
      StableIds.chunkId(w1.asRef, High, DocumentType.WorkAbstract, None, AbstractText).isLeft
    )
  }

  // ---- valid input is untouched ------------------------------------------------------------------

  // Cross-checked outside the JVM. The key is one supplementary character, four UTF-8 bytes:
  //   printf '%s' '26:scholarchain/researcher/v14:dblp4:𠮷' | shasum -a 256
  //   -> a985636d48049d6eba75a0fe33e1931b3be95178988fb77c0a50464b95a07ea3
  test("a well-formed surrogate pair stays valid and its ID is pinned") {
    val key = SourceKey.of(SourceType.Dblp, "𠮷").orFail
    assertEquals(key.key, "𠮷")
    assertEquals(StableIds.researcherId(key).value, "res:a985636d48049d6eba75a0fe33e1931b")
    assert(Normalization.token("f", "v𠮷").isRight)
  }

  test("a question mark is an ordinary key character") {
    assertEquals(SourceKey.of(SourceType.Dblp, Replaced).map(_.key), Right(Replaced))
    assert(Normalization.token("f", Replaced).isRight)
  }

  // ---- the length limit counts UTF-16 code units --------------------------------------------------

  test("the key limit counts UTF-16 code units, and two long keys never collide by truncation") {
    val pair = "𠮷"
    assert(SourceKey.of(SourceType.Dblp, pair * 512).isRight, "512 characters, 1024 units")
    assert(SourceKey.of(SourceType.Dblp, pair * 513).isLeft, "513 characters, 1026 units")
    assert(SourceKey.of(SourceType.Dblp, "x" * 1024).isRight)
    assert(SourceKey.of(SourceType.Dblp, "x" * 1025).isLeft)
    val a = SourceKey.of(SourceType.Dblp, "x" * 1023 + "a").orFail
    val b = SourceKey.of(SourceType.Dblp, "x" * 1023 + "b").orFail
    assertNotEquals(StableIds.researcherId(a), StableIds.researcherId(b))
  }

  // ---- record-level checks: a record holding ill-formed hashed text is refused ---------------------

  private val Pair = "𠮷"

  private def assertSurrogateRefused[A](field: String, result: Either[List[CoreError], A])(using
      munit.Location
  ): Unit =
    result match
      case Right(a) => fail(s"$field: expected rejection, got $a")
      case Left(errors) =>
        assert(
          errors.contains(CoreError.InvalidField(field, "must not contain a lone surrogate")),
          s"$field: unexpected errors: $errors"
        )

  test("claim text with a lone surrogate is refused; a valid pair stays accepted") {
    assertSurrogateRefused(
      "text",
      AnswerClaim.create(High, claim.evidenceIds, VerificationStatus.Verified, 0.9, None)
    )
    assert(
      AnswerClaim.create(Pair, claim.evidenceIds, VerificationStatus.Verified, 0.9, None).isRight
    )
  }

  private def evidenceWith(statement: String): EvidenceItem =
    pathEvidence.copy(
      evidenceId =
        StableIds.evidenceId(pathEvidence.evidenceType, pathEvidence.sourceRecordIds, statement),
      statement = statement
    )

  test("an evidence statement with a lone surrogate is refused; a valid pair stays accepted") {
    assertSurrogateRefused("statement", scholarchain.core.wire.Wire.validate(evidenceWith(High)))
    assert(scholarchain.core.wire.Wire.validate(evidenceWith(Pair)).isRight)
  }

  test("a question with a lone surrogate is refused on each record that holds one") {
    import scholarchain.core.wire.Wire
    def bundleWith(q: String) =
      bundle.copy(bundleId = StableIds.bundleId(q, bundle.items.map(_.evidenceId)), question = q)
    assertSurrogateRefused("question", Wire.validate(bundleWith(High)))
    assert(Wire.validate(bundleWith(Pair)).isRight)
    assertSurrogateRefused("question", Wire.validate(plan.copy(question = High)))
    assert(Wire.validate(plan.copy(question = Pair)).isRight)
    def answerWith(q: String) =
      answer.copy(question = q, plan = plan.copy(question = q), bundle = bundleWith(q))
    assertSurrogateRefused("question", Wire.validate(answerWith(High)))
    assert(Wire.validate(answerWith(Pair)).isRight)
  }

  private def provenanceWith(
      stage: String = "hadoop-parse-dblp",
      dataset: String = "dblp-sample",
      version: String = "2026-10-01"
  ) = Provenance.create(
    dataset,
    Some(version),
    None,
    RunConfigHash,
    stage,
    GitCommit,
    Seq("s3://b/in"),
    Seq("s3://b/out"),
    1L,
    1L,
    0L,
    Nil,
    Nil
  )

  test("Provenance refuses a lone surrogate in stage, dataset ID, and manifest version") {
    assertSurrogateRefused("stage", provenanceWith(stage = High))
    assertSurrogateRefused("datasetId", provenanceWith(dataset = Low))
    assertSurrogateRefused("manifestVersion", provenanceWith(version = High))
    assert(provenanceWith(stage = Pair).isRight)
    assert(provenanceWith(dataset = Pair).isRight)
    assert(provenanceWith(version = Pair).isRight)
    assert(provenanceWith().isRight)
  }

  test("Checks.uri refuses a lone surrogate; a valid pair stays accepted") {
    import scholarchain.core.validation.Checks
    Seq("s3://b/" + High, "s3://b/" + Low, "s3://b/\uDC00x").foreach { u =>
      assert(Checks.uri("f", u).nonEmpty, u.map(_.toInt.toHexString).mkString(" "))
    }
    assertEquals(Checks.uri("f", s"s3://b/$Pair"), Nil)
    assertEquals(Checks.uri("f", "s3://b/has%20space.xml"), Nil)
    val p = provenanceWith().orFail
    assert(scholarchain.core.wire.Wire.validate(p.copy(outputUris = Seq("s3://b/" + High))).isLeft)
  }

  // ---- known limitation: hashing itself does not refuse ill-formed text ----------------------------
  // Decided by the human: record-level checks now, hashing-level refusal deferred. It must be settled
  // before RAG work starts (see `StableHash.encode`). Each assertion states the present behaviour of
  // an ID or hash function called directly, or an input with no record-level check. When hashing
  // refuses ill-formed text, these assertions must change.

  test("known gap: ID and hash functions called directly still collide on lone surrogates") {
    assertEquals(StableIds.claimId(High, Nil), StableIds.claimId(Low, Nil))
    assertEquals(
      StableIds.evidenceId(EvidenceType.Metric, Seq(r1.asRef), High),
      StableIds.evidenceId(EvidenceType.Metric, Seq(r1.asRef), Low)
    )
    assertEquals(StableIds.bundleId(High, Nil), StableIds.bundleId(Low, Nil))
    assertEquals(StableHash.textSha256(High), StableHash.textSha256(Low))
    assertEquals(
      StableIds.chunkId(w1.asRef, DblpSnapshot, DocumentType.WorkAbstract, None, High),
      StableIds.chunkId(w1.asRef, DblpSnapshot, DocumentType.WorkAbstract, None, Low)
    )
    assertEquals(
      StableIds.runConfigHash(Map("k" -> High)),
      StableIds.runConfigHash(Map("k" -> Low))
    )
    assertEquals(
      StableIds.runConfigHash(Map(High -> "v")),
      StableIds.runConfigHash(Map(Low -> "v"))
    )
    def run(
        stage: String = "s",
        dataset: String = "d",
        version: String = "v",
        uri: String = "s3://b/k"
    ) =
      StableIds.runId(stage, GitCommit, dataset, Some(version), None, RunConfigHash, Seq(uri))
    assertEquals(run(stage = High), run(stage = Low))
    assertEquals(run(dataset = High), run(dataset = Low))
    assertEquals(run(version = High), run(version = Low))
    assertEquals(run(uri = "s3://b/" + High), run(uri = "s3://b/" + Low))
  }
